/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.spark.sql.execution

import java.util.Locale

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.util.Try

import org.apache.spark.sql.{DataFrame, QueryTest, SparkSession}
import org.apache.spark.sql.catalyst.expressions.codegen.PartialVarkaProjection
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaKernelWarmup,
  VarkaLoopEmitter, VarkaMatrixRuns, VarkaTestWatchdog, VarkaVectorIR}
import org.apache.spark.sql.internal.SQLConf

/** Which of Spark's two engines a disagreement belongs to (VARKA-545). */
private[execution] final case class Label(name: String) {
  override def toString: String = name
}

/** The labels `labelOf` gives, each in the wording the row's plan uses (VARKA-545.md 3.1). */
private[execution] object Label {
  /** Varka differs from Spark's interpreted evaluator, and Spark's two engines agree. */
  val Varka = Label("varka")
  /** Varka matches the interpreter; Spark's codegen disagrees with it. */
  val SparkCodegen = Label("spark-codegen")
  /** Varka differs from the interpreter, and Spark's two engines differ too. */
  val VarkaAndSparkPaths = Label("varka, spark paths differ too")
  /** The disagreement did not show again under the rerun. */
  val Unrepeated = Label("unrepeated")
}

/**
 * The check the random differential and its replay share (VARKA-262): a fixture registered and
 * cached in both sessions, a query run in both, the outcomes compared, and the ternary partition
 * of a filter. `fused` counts the plans that took a Varka node, so that a run can say how much
 * of what it compared the kernels could have answered.
 */
trait VarkaSparkDifferential extends QueryTest with VarkaSharedSessions with VarkaTestWatchdog {
  import VarkaSparkFuzz._

  /** A reference to one of the fixture's floating columns, `x`, `x2`, `f` or `f2`. */
  private val floatingColumn = """\b(x|x2|f|f2)\b""".r

  /** The confs that turn `spark`'s whole-stage codegen and codegen factory off. */
  private val codegenOff = Seq(
    SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key -> "false",
    SQLConf.CODEGEN_FACTORY_MODE.key -> "NO_CODEGEN")

  /**
   * Whether rerun A says anything about Varka for a finding of `kind`: a kind a check of `spark`
   * alone raised - the row side's partition check, or a raise the expected-errors list does not
   * allow from the row engine - says nothing about Varka, so its label reads rerun B alone.
   */
  protected def labelReadsVarka(kind: String): Boolean =
    !(kind.contains("unexpected error condition") && kind.contains("from the row engine"))

  /**
   * A query the failing check sent to Spark, with the view it ran over, for rerun B. `whole` is
   * true for the view as the fixture is cached - two partitions - and false for a one-partition
   * or one-row view.
   */
  private case class RecordedQuery(
      fixture: Option[String], view: DataFrame => DataFrame, whole: Boolean, query: String,
      ansi: Boolean, zone: String)

  /** Where [[labelOf]] collects what the check sends to Spark, or None. */
  private var labelRecords: Option[scala.collection.mutable.ArrayBuffer[RecordedQuery]] = None

  private def recordSparkQuery(fixture: Option[String], view: DataFrame => DataFrame,
      whole: Boolean, query: String, ansi: Boolean): Unit =
    labelRecords.foreach(_ += RecordedQuery(fixture, view, whole, query, ansi,
      spark.conf.get(SQLConf.SESSION_LOCAL_TIMEZONE.key)))

  /**
   * The label of a disagreement (VARKA-545): rerun A asks whether `recheck` - the very check that
   * found the case, with everything it ran under - still disagrees with `spark`'s whole-stage
   * codegen and codegen factory off, `varkaSpark` unchanged; rerun B asks whether Spark's two
   * engines disagree over any query the check sent to `spark`, each over the view it ran over. A
   * case with no rerun difference is `unrepeated`. A kind the rerun attributes to the row engine
   * alone says nothing about Varka, so A does not read it ([[labelReadsVarka]]). Both reruns run
   * [[withoutCounting]], so the census does not move, and both codegen confs are restored. A
   * passing run never calls this.
   */
  protected def labelOf(recheck: () => Option[String]): Label = {
    val records = scala.collection.mutable.ArrayBuffer.empty[RecordedQuery]
    val aKind = withoutCounting {
      val previous = labelRecords
      labelRecords = Some(records)
      try withSessionConf(spark, codegenOff: _*)(recheck())
      finally labelRecords = previous
    }
    val aDiffers = aKind.exists(labelReadsVarka)
    val bDiffers = withoutCounting(sparkPathsDiffer(records.toSeq))
    (aDiffers, bDiffers) match {
      case (true, false) => Label.Varka
      case (false, true) => Label.SparkCodegen
      case (true, true) => Label.VarkaAndSparkPaths
      case (false, false) => Label.Unrepeated
    }
  }

  /**
   * [[labelOf]]'s label for a finding of `kind`, read from rerun B alone where the kind is one a
   * check of `spark` alone raised ([[labelReadsVarka]]): `spark-codegen` when Spark's two engines
   * disagree and `unrepeated` when they agree.
   */
  protected def labelOf(recheck: () => Option[String], kind: String): Label = {
    val label = labelOf(recheck)
    if (labelReadsVarka(kind)) label
    else if (label == Label.SparkCodegen || label == Label.VarkaAndSparkPaths) Label.SparkCodegen
    else Label.Unrepeated
  }

  /**
   * Whether Spark's two engines disagree over any query the failing check sent to `spark`
   * (rerun B): each query runs over its view cached again, once under the session's settings and
   * once with codegen off, as `disagreement` caches it, uncaches it and turns the cache's batch
   * pruning off for a floating query. A check that raised compared again over one partition
   * (VARKA-381), because the whole view's two partitions can raise different conditions whichever
   * task fails first; where such a one-partition record of the same query exists, it is the one
   * compared, since comparing the two partitions' answers would read a race as a Spark path
   * difference.
   */
  private def sparkPathsDiffer(records: Seq[RecordedQuery]): Boolean = {
    val compared = records.filter(r => !r.whole || !records.exists(o =>
      !o.whole && o.query == r.query && o.fixture == r.fixture && o.ansi == r.ansi))
    compared.exists { r =>
      def run(): Boolean = {
        val on = withAnsi(r.ansi)(outcome(spark, r.query))
        val off = withSessionConf(spark, codegenOff: _*) {
          withAnsi(r.ansi)(outcome(spark, r.query))
        }
        difference(on, off).isDefined
      }
      withSessionZone(Some(r.zone))(withFloatingPruningOff(Seq(r.query)) {
        r.fixture match {
          case Some(fixture) =>
            cacheFixture(fixture, r.view)
            try run() finally uncacheFixture()
          case None => run()
        }
      })
    }
  }

  /**
   * Runs `body` with both sessions reading the cached fixture without the batch pruning of its
   * column statistics when `sqls` read a floating column, and as they are otherwise. The
   * statistics leave NaN out (SPARK-58482), so a filter that a NaN row passes, `NOT (x < 1.5D)`,
   * prunes that row's batch on both sides: the two engines agree, and the check that the pivot
   * row is selected fails on Spark's answer, not Varka's. Every other case keeps the pruning, so
   * a stored reproducer replays under the settings it was found under. `VarkaFloatingLaneSuite`
   * pins the pruning (its SPARK-58482 test), and `VarkaSparkFuzzSuite` shows the pivot check
   * failing on it ("a NaN pivot row ...").
   */
  private def withFloatingPruningOff[T](sqls: Seq[String])(body: => T): T =
    if (!sqls.exists(floatingColumn.findFirstIn(_).isDefined)) body
    else withBothConf(SQLConf.IN_MEMORY_PARTITION_PRUNING.key, "false")(body)

  /** Plans of the Varka session, over the checks run, that took a Varka node. */
  protected var fused = 0
  protected var compared = 0
  protected var bothErrored = 0

  /**
   * What the two engines raised over the checks run (VARKA-319): per condition, engine and mode,
   * how many checks raised it. `unusedExpectedErrors` reads it against the list.
   */
  protected val errorsSeen =
    scala.collection.mutable.TreeMap.empty[(String, String, String), Int]

  private def noteRaises(off: Outcome, on: Outcome, ansi: Boolean): Unit = {
    val mode = if (ansi) "ANSI" else "LEGACY"
    for ((side, o) <- Seq("row" -> off, "varka" -> on); raised <- o.left.toOption) {
      val key = (raised, side, mode)
      errorsSeen(key) = errorsSeen.getOrElse(key, 0) + 1
    }
  }

  /** The census, one line per condition, engine and mode. */
  protected def errorCensus: Seq[String] =
    errorsSeen.toSeq.map { case ((raised, side, mode), n) => s"$n x $raised, $side, $mode" }

  /** The entries of the expected-errors list that no check run raised. */
  protected def unusedExpectedErrors: Seq[String] =
    VarkaExpectedErrors.entries().asScala.toSeq.filterNot { e =>
      errorsSeen.keys.exists { case (raised, side, mode) =>
        raised == e.condition() && e.modes().contains(VarkaExpectedErrors.Mode.valueOf(mode)) &&
          e.side().covers(VarkaExpectedErrors.Side.valueOf(side.toUpperCase(Locale.ROOT)))
      }
    }.map { e =>
      s"${e.condition()} (${e.side().toString.toLowerCase(Locale.ROOT)}, ${e.modes()})"
    }

  /** Filtered queries the row engine answered, and those that returned a row (VARKA-297). */
  protected var filtered = 0
  protected var filteredNonEmpty = 0
  protected var pivotFiltered = 0
  protected var pivotFilteredNonEmpty = 0

  /**
   * Forced runs (VARKA-296): outputs forced to decline, and those whose executed plan reported
   * exactly one more residual entry than the unforced run's, the only ones compared.
   */
  protected var forcedRuns = 0
  protected var forcedApplied = 0

  /**
   * Checks in which a query raised and that were therefore compared again where no task races
   * another (VARKA-381), and those of them whose two-partition run showed a difference the rerun
   * did not, reported as such.
   */
  protected var comparedAgain = 0
  protected var twoPartitionsOnly = 0

  /** Batches that kernels served and that they declined, over the checks' runs on Varka. */
  protected var servedBatches = 0L
  protected var declinedBatches = 0L

  /** The outputs, by name, that a projection of the checks' runs on Varka gave to its kernels. */
  protected val kernelOutputNames = scala.collection.mutable.Set.empty[String]

  /** How a check that met a raise is compared again, `-Dvarka.sparkfuzz.errorRerun`. */
  protected val errorRerun: VarkaErrorRerun =
    VarkaErrorRerun.fromProperty(sys.props.get(VarkaErrorRerun.PROPERTY).orNull)

  /** The counters a check adds to, as they stood at one moment, to be put back. */
  private case class Counters(compared: Int, fused: Int, bothErrored: Int, filtered: Int,
      filteredNonEmpty: Int, pivotFiltered: Int, pivotFilteredNonEmpty: Int, forcedRuns: Int,
      forcedApplied: Int, comparedAgain: Int, twoPartitionsOnly: Int,
      servedBatches: Long, declinedBatches: Long,
      errorsSeen: Map[(String, String, String), Int])

  private def counters: Counters = Counters(compared, fused, bothErrored, filtered,
    filteredNonEmpty, pivotFiltered, pivotFilteredNonEmpty, forcedRuns, forcedApplied,
    comparedAgain, twoPartitionsOnly, servedBatches, declinedBatches, errorsSeen.toMap)

  /**
   * Runs `body` with every counter of the census put back afterwards, so that the checks a
   * failure's shrink and replay run are not counted as compositions.
   */
  protected def withoutCounting[T](body: => T): T = {
    val saved = counters
    try body finally restore(saved)
  }

  /** The conditions, sides and modes `errorsSeen` counts more of than `before` did. */
  private def raisedSince(
      before: Map[(String, String, String), Int]): Set[(String, String, String)] =
    errorsSeen.collect { case (key, n) if n > before.getOrElse(key, 0) => key }.toSet

  private def restore(c: Counters): Unit = {
    compared = c.compared
    fused = c.fused
    bothErrored = c.bothErrored
    filtered = c.filtered
    filteredNonEmpty = c.filteredNonEmpty
    pivotFiltered = c.pivotFiltered
    pivotFilteredNonEmpty = c.pivotFilteredNonEmpty
    forcedRuns = c.forcedRuns
    forcedApplied = c.forcedApplied
    comparedAgain = c.comparedAgain
    twoPartitionsOnly = c.twoPartitionsOnly
    servedBatches = c.servedBatches
    declinedBatches = c.declinedBatches
    errorsSeen.clear()
    errorsSeen ++= c.errorsSeen
  }

  /** Whether a query of the check in progress raised, which `observed` records. */
  private var raisedInCheck = false

  private def observed(o: Outcome): Outcome = {
    if (o.isLeft) raisedInCheck = true
    o
  }

  /**
   * `sql`'s outcome on `session`, as [[VarkaSparkFuzz.outcome]] gives it, and the residual
   * entries the Varka nodes of the plan it ran with reported. Their batches are counted, and the
   * outputs their kernels hold are noted.
   */
  private def outcomeAndResidual(session: SparkSession, sql: String): (Outcome, Long) = {
    val df = session.sql(sql)
    val out = observed(outcomeOf(df))
    val nodes = Try(collect(df.queryExecution.executedPlan) { case v if isVarkaNode(v) => v })
      .getOrElse(Nil)
    def total(name: String): Long = nodes.flatMap(_.metrics.get(name)).map(_.value).sum
    servedBatches += total("numVarkaBatches")
    declinedBatches += total("numFallbackBatchesDeclined")
    kernelOutputNames ++= nodes.flatMap(fusedNames)
    (out, total("numResidualEntries"))
  }

  /** The names of the outputs that a Varka projection does not leave to the row engine. */
  private def fusedNames(node: SparkPlan): Seq[String] = {
    def fused(c: java.util.Optional[PartialVarkaProjection]): Seq[String] =
      c.toScala.toSeq.flatMap(p => node.output.zipWithIndex.collect {
        case (a, k) if !p.declines.containsKey(k) => a.name
      })
    node match {
      case p: VarkaColumnarToRowExec => fused(p.classification)
      case p: VarkaProjectExec => fused(p.classification)
      case _ => Nil
    }
  }

  /**
   * The outcome of `query` with output `k` forced to decline (`forceResidualAt`), compared with
   * the row engine's `off` when the plan proves the force moved execution: exactly one more
   * residual entry than `residualOn`. A run whose plan did not change is counted, never passed.
   */
  private def forcedDifference(
      query: String, k: Int, off: Outcome, residualOn: Long, ansi: Boolean): Option[String] = {
    val previous = VarkaColumnarToRowExec.currentEmitOptions
    VarkaColumnarToRowExec.setEmitOptionsForTesting(previous.withForceResidualAt(k + 1))
    val (forced, residualForced) = try outcomeAndResidual(varkaSpark, query) finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(previous)
    }
    forcedRuns += 1
    if (residualForced == residualOn + 1) {
      forcedApplied += 1
      unexpectedRaise(forced, VarkaExpectedErrors.Side.VARKA, ansi)
        .orElse(difference(off, forced)).map(why => s"with an output forced to decline, $why")
    } else {
      None
    }
  }

  /**
   * `c` with its conjuncts rectified against its pivot row (VARKA-297), as Pivoted Query
   * Synthesis does: each conjunct is evaluated on the pivot alone by the row engine, kept as it is
   * if TRUE, negated if FALSE and tested `IS NULL` if NULL, so that the filter selects the pivot
   * whatever the other rows are. A conjunct the row engine raises on is dropped. A case without
   * a pivot is returned as it is.
   */
  protected def rectify(c: Case): Case = c.pivot match {
    case Some(row) if c.conjuncts.nonEmpty => withSessionZone(c.zone) {
      spark.sql(fixtureRows(Seq(rowText(row)))).createOrReplaceTempView("fzp")
      try withAnsi(c.ansi) {
        c.copy(conjuncts = c.conjuncts.flatMap { cj =>
          Try(spark.sql(s"SELECT (${cj.sql}) FROM fzp").collect().head.get(0)).toOption.map {
            case b: java.lang.Boolean => Conjunct(cj.sql, negated = !b.booleanValue())
            case _ => Conjunct(cj.sql, negated = false, isNull = true)
          }
        })
      } finally {
        spark.catalog.dropTempView("fzp")
      }
    }
    case _ => c
  }

  /**
   * The kind of disagreement `select` over `where` shows on `fixture` under `ansi`, or None.
   * `partitions` also checks the ternary partition of the filter on both engines, and each of
   * `forces` is an output run once more on Varka forced to decline (VARKA-296).
   *
   * The view has two partitions (the sessions run on `local[2]`), so a query whose rows raise in
   * both raises whichever condition the first task to fail met. A check in which any query raised
   * is therefore run again as `rerun` says (VARKA-381), and that run's verdict and counts are the
   * check's: what is compared never depends on which task failed first. A difference the first
   * run showed that the rerun does not show is reported too, without a condition a race may have
   * chosen and prefixed "at two partitions only", since the rerun changes the batches both
   * engines see (`VarkaErrorRerun.withoutConditions`).
   */
  protected def disagreement(
      fixture: String,
      select: String,
      where: Option[String],
      ansi: Boolean,
      partitions: Boolean,
      pivot: Option[String] = None,
      forces: Seq[Int] = Nil,
      rerun: VarkaErrorRerun = errorRerun): Option[String] = {
    def check(view: DataFrame => DataFrame, pivotHere: Option[String],
        whole: Boolean): Option[String] =
      withFloatingPruningOff(select +: where.toSeq) {
        cacheFixture(fixture, view)
        try checkOnce(fixture, view, whole, select, where, ansi, partitions, pivotHere, forces)
        finally uncacheFixture()
      }
    val before = counters
    raisedInCheck = false
    val first = check(identity, pivot, whole = true)
    if (!raisedInCheck) {
      first
    } else {
      // The census counts what the rerun counts, except that a condition, side and mode any run
      // of the check raised is counted once: one partition raises only the first raising row's
      // condition, and the first run may have met another, which some row does raise.
      val raised = scala.collection.mutable.Set.empty[(String, String, String)]
      raised ++= raisedSince(before.errorsSeen)
      restore(before.copy(comparedAgain = before.comparedAgain + 1))
      val again = check(_.coalesce(1), pivot, whole = false).orElse {
        if (rerun == VarkaErrorRerun.ONE_PARTITION) None
        else {
          // Each row alone, its own one-row view, up to the first that disagrees; the pivot was
          // checked over the whole rows, and a filter rectified to select it says nothing about
          // another row alone. These checks add to the census only the conditions they raise.
          val afterOne = counters
          val rows = spark.sql(fixture).count().toInt
          val found = (0 until rows).iterator.map { k =>
            val seenBefore = errorsSeen.toMap
            val kind = check(_.offset(k).limit(1), None, whole = false)
            raised ++= raisedSince(seenBefore)
            kind
          }.collectFirst { case Some(kind) => kind }
          restore(afterOne)
          found
        }
      }
      raised ++= raisedSince(before.errorsSeen)
      errorsSeen.clear()
      errorsSeen ++= before.errorsSeen
      raised.foreach(key => errorsSeen(key) = errorsSeen.getOrElse(key, 0) + 1)
      again.orElse(first.flatMap(VarkaErrorRerun.withoutConditions(_).toScala).map { kind =>
        twoPartitionsOnly += 1
        s"at two partitions only, $kind"
      })
    }
  }

  /**
   * One run of [[disagreement]]'s comparison over the view `fz` as it is cached now, adding to the
   * counters, and recording in `raisedInCheck` whether any query over the view raised.
   */
  private def checkOnce(
      fixture: String,
      view: DataFrame => DataFrame,
      whole: Boolean,
      select: String,
      where: Option[String],
      ansi: Boolean,
      partitions: Boolean,
      pivot: Option[String],
      forces: Seq[Int]): Option[String] = {
    withAnsi(ansi) {
      val query = querySql(select, where)
      recordSparkQuery(Some(fixture), view, whole, query, ansi)
      val off = observed(outcome(spark, query))
      val (on, residualOn) = outcomeAndResidual(varkaSpark, query)
      compared += 1
      if (scala.util.Try(varkaSpark.sql(query).queryExecution.executedPlan).toOption
          .exists(p => find(p)(isVarkaNode).isDefined)) {
        fused += 1
      }
      if (off.isLeft && on.isLeft) bothErrored += 1
      noteRaises(off, on, ansi)
      if (where.isDefined) off.foreach { rows =>
        filtered += 1
        if (rows.nonEmpty) filteredNonEmpty += 1
        if (pivot.isDefined) {
          pivotFiltered += 1
          if (rows.nonEmpty) pivotFilteredNonEmpty += 1
        }
      }
      unexpectedError(off, on, ansi).orElse(difference(off, on)).orElse {
        forces.iterator.flatMap(k => forcedDifference(query, k, off, residualOn, ansi)).nextOption()
      }.orElse {
        pivot.filter(_ => where.isDefined).flatMap { row =>
          // The outputs over the pivot row alone, by the row engine.
          val aloneQuery = s"SELECT $select FROM (${fixtureRows(Seq(row))}) AS fz"
          recordSparkQuery(None, identity, false, aloneQuery, ansi)
          val alone = outcome(spark, aloneQuery)
          pivotMissing(off, on, alone)
        }
      }.orElse {
        if (partitions && where.isDefined) {
          Seq(spark -> VarkaExpectedErrors.Side.ROW, varkaSpark -> VarkaExpectedErrors.Side.VARKA)
            .iterator.flatMap { case (s, side) =>
              partitionBroken(select, where.get, q => {
                if (s eq spark) recordSparkQuery(Some(fixture), view, whole, q, ansi)
                observed(outcome(s, q))
              }, unexpectedRaise(_, side, ansi))
            }.toSeq.headOption
        } else {
          None
        }
      }
    }
  }

  /**
   * Registers `fixture`, shaped by `view`, as the view `fz` in both sessions, and caches it. The
   * fixture alone is cached as two partitions, one per core of `local[2]`; `_.coalesce(1)` makes
   * them one, and `_.offset(k).limit(1)` keeps the `k`th row alone (VARKA-381).
   */
  protected def cacheFixture(fixture: String, view: DataFrame => DataFrame = identity): Unit =
    for (session <- Seq(spark, varkaSpark)) {
      view(session.sql(fixture)).createOrReplaceTempView("fz")
      session.catalog.cacheTable("fz")
    }

  protected def uncacheFixture(): Unit =
    for (session <- Seq(spark, varkaSpark)) session.catalog.uncacheTable("fz")

  // ---- the int overflow check, pinned per composition (VARKA-339) ---------------------------

  /** Runs `body` with `options`, as `name=value[,name=value]`, laid over the run's own. */
  protected def withEmitOptions[T](options: Option[String])(body: => T): T = options match {
    case None => body
    case Some(spec) =>
      val previous = VarkaColumnarToRowExec.currentEmitOptions
      VarkaColumnarToRowExec.setEmitOptionsForTesting(VarkaMatrixRuns.parseOver(previous, spec))
      try body finally VarkaColumnarToRowExec.setEmitOptionsForTesting(previous)
  }

  /**
   * The options a check of `select` over `where` runs under, laid over the run's own: none, or
   * `checkIntOverflow=true` where the run turns the check off and a kernel of the check reads it
   * ([[readsCheckIntOverflow]]). With the check off such a kernel wraps an overflowing lane where
   * the row engine raises or nulls, by design, so the check runs with it on and is compared as
   * strictly as any other; every other check runs under the configuration's own options.
   */
  protected def pinnedOptions(
      fixture: String, select: String, where: Option[String], ansi: Boolean): Option[String] =
    if (VarkaColumnarToRowExec.currentEmitOptions.checkIntOverflow) None
    else if (readsCheckIntOverflow(fixture, select, where, ansi)) Some("checkIntOverflow=true")
    else None

  /**
   * Whether a kernel that a check of `select` over `where` compiles under the run's options reads
   * `checkIntOverflow` (`VarkaLoopEmitter.readsCheckIntOverflowForTest`, the emitter's own test).
   * The queries are the check's on Varka: the composition, and with a filter the outputs alone and
   * the filter's other two partitions; a forced run declines an output of the first. Each is
   * planned, not run, over the fixture registered as the check registers it, under `ansi`, which
   * decides whether an arithmetic node is checked at all.
   */
  private def readsCheckIntOverflow(
      fixture: String, select: String, where: Option[String], ansi: Boolean): Boolean = {
    val queries = querySql(select, where) +: where.toSeq.flatMap { w =>
      Seq(None, Some(s"NOT ($w)"), Some(s"($w) IS NULL")).map(querySql(select, _))
    }
    withFloatingPruningOff(select +: where.toSeq)(withAnsi(ansi) {
      cacheFixture(fixture)
      try queries.exists { query =>
        Try(varkaSpark.sql(query).queryExecution.executedPlan).toOption.exists { plan =>
          collect(plan) { case v if v.nodeName.startsWith("Varka") => v }.exists { node =>
            VarkaLoopEmitter.readsCheckIntOverflowForTest(kernelOutputs(node).asJava)
          }
        }
      } finally uncacheFixture()
    })
  }

  /**
   * The output trees of every kernel a Varka node runs, read from the compile the node itself holds
   * (its `classification`), so they are the plan's own and not a compile that could drift from it.
   * A filter's absorbed `narrowing` is a row projection, not a kernel. A Varka node this does not
   * name fails the check rather than reading as one with no kernels.
   */
  private def kernelOutputs(node: SparkPlan): Seq[VarkaVectorIR] = {
    def project(c: java.util.Optional[PartialVarkaProjection]) =
      c.toScala.toSeq.flatMap(_.kernels().asScala.flatMap(_.outputs().asScala))
    node match {
      case p: VarkaColumnarToRowExec => project(p.classification)
      case p: VarkaProjectExec => project(p.classification)
      case f: VarkaFilterExecBase =>
        f.classification.toScala.toSeq.flatMap(_.fused().outputs().asScala)
      case other => fail(s"the overflow pin cannot read the kernels of ${other.nodeName}")
    }
  }

  // ---- the warmed arm (VARKA-327) ---------------------------------------------------------

  /** `VarkaKernelWarmup.DEADLINE_PROPERTY`, which is package-private to the warm-up. */
  private val warmupDeadlineProperty = "varka.warmup.deadlineSeconds"

  /** How long the warmed arm waits for the warm-up between runs: the deadline and a margin. */
  private def warmupWaitMillis: Long = {
    val deadline = sys.props.get(warmupDeadlineProperty).flatMap(_.toIntOption)
      .filter(_ > 0).getOrElse(60)
    (deadline + 30) * 1000L
  }

  /**
   * One run on `varkaSpark`: its outcome, how many Varka nodes its plan has, and their input,
   * warm-up, kernel and declined batches.
   */
  private case class WarmedRun(outcome: Outcome, nodes: Int, inputBatches: Long,
      warmupBatches: Long, kernelBatches: Long, declined: Long)

  private def warmedRun(sql: String): WarmedRun = {
    val df = varkaSpark.sql(sql)
    val out = outcomeOf(df)
    val nodes = Try(collect(df.queryExecution.executedPlan) { case v if isVarkaNode(v) => v })
      .getOrElse(Nil)
    def total(name: String): Long = nodes.flatMap(_.metrics.get(name)).map(_.value).sum
    WarmedRun(out, nodes.size, total("numInputBatches"), total("numWarmupBatches"),
      total("numVarkaBatches"), total("numFallbackBatchesDeclined"))
  }

  /**
   * The kind of disagreement `c` shows with the kernel warm-up on (VARKA-327), or None: the path
   * production takes, where a new shape's batches take the row path while a background thread
   * gets its kernel compiled, and later ones the kernel. The same query runs on `varkaSpark` until
   * no Varka node of it waited on a warm-up, waiting for the warm-ups between runs, at most four
   * runs: a filter's warm-up comes first, and a projection over it claims its own only once the
   * filter serves Arrow batches. Every run is compared with the row engine. Then a shape that
   * reached its kernel runs once more over `later`, data with the same nulls and new values, so
   * that code compiled from one batch's profile meets a batch it was not compiled from, as
   * production's later batches do. Nothing here reads the warm-up's verdict or its timing: a
   * kernel released at the deadline serves batches as a compiled one does, and either way the
   * answers must agree. How the runs went is added to `counts`.
   */
  protected def warmedDisagreement(
      c: Case, later: Vector[Vector[String]], counts: WarmedCounts): Option[String] =
      withSessionZone(c.zone) {
    val query = c.query
    // The outputs over the pivot row alone, by the row engine, asked once for every run.
    lazy val pivotAlone = c.pivot.filter(_ => c.where.isDefined).map { row =>
      val sql = s"SELECT ${c.select} FROM (${fixtureRows(Seq(rowText(row)))}) AS fz"
      recordSparkQuery(None, identity, false, sql, c.ansi)
      outcome(spark, sql)
    }
    def compare(off: Outcome, run: WarmedRun, side: String, pivot: Boolean): Option[String] =
      unexpectedError(off, run.outcome, c.ansi).orElse(difference(off, run.outcome)).orElse {
        if (pivot) pivotAlone.flatMap(pivotMissing(off, run.outcome, _)) else None
      }.map(why => s"$side, $why")
    def await(): Unit = if (!VarkaKernelWarmup.awaitIdle(warmupWaitMillis)) counts.notIdle += 1
    // `fixture` cached as `fz` and the row engine's outcome over it. An outcome that raised is
    // asked again over the rows as one partition, which Varka's runs then read too, so that the
    // condition compared is the first raising row's and not the first failing task's (VARKA-381).
    // Where only Varka raises, its condition may still be a race's, but that is a disagreement
    // whichever condition it names.
    def cacheAndAsk(fixture: String): Outcome = {
      cacheFixture(fixture)
      recordSparkQuery(Some(fixture), identity, true, query, c.ansi)
      val first = outcome(spark, query)
      if (first.isRight) first
      else {
        uncacheFixture()
        cacheFixture(fixture, _.coalesce(1))
        recordSparkQuery(Some(fixture), _.coalesce(1), false, query, c.ansi)
        outcome(spark, query)
      }
    }
    counts.compositions += 1
    try withFloatingPruningOff(c.select +: c.where.toSeq)(withAnsi(c.ansi) {
      withVarkaWarmup(counts) {
        val off = cacheAndAsk(c.fixture)
        var found: Option[String] = None
        var runs = 0
        var waited = true
        var sawRowPath = false
        var sawKernel = false
        var last: WarmedRun = null
        while (found.isEmpty && waited && runs < 4) {
          val run = warmedRun(query)
          last = run
          runs += 1
          noteRaises(off, run.outcome, c.ansi)
          waited = run.warmupBatches > 0
          found = compare(off, run, sideOf(run), pivot = true)
          if (waited) counts.rowPathRuns += 1
          if (run.kernelBatches > 0) counts.kernelRuns += 1
          sawRowPath ||= waited
          sawKernel ||= run.kernelBatches > 0
          if (waited) await()
        }
        if (sawRowPath && sawKernel) counts.handedOver += 1
        if (!sawKernel && found.isEmpty) {
          if (last.nodes == 0) counts.unfused += 1
          else if (last.outcome.isLeft) counts.raised += 1
          else if (last.inputBatches == 0) counts.noBatches += 1
          else if (last.declined > 0) counts.declined += 1
          else counts.stillWarming += 1
        }
        // A shape that never reached a kernel has nothing compiled to meet other data.
        found.orElse(if (!sawKernel) None else {
          uncacheFixture()
          val laterOff = cacheAndAsk(fixtureSql(later))
          val run = warmedRun(query)
          counts.laterRuns += 1
          if (run.warmupBatches > 0) {
            counts.laterNewShape += 1
            await()
          }
          compare(laterOff, run, s"over other data after the handover, ${sideOf(run)}",
            pivot = false)
        })
      }
    }) finally {
      uncacheFixture()
    }
  }

  /**
   * Which side of the handover served a run, as a disagreement's kind names it: the row path while
   * every warming node waited, the kernel once none did, and a run with both - one node on its
   * kernel while another warms, a filter's below a projection's - or with neither, every batch
   * declined or pruned, named as such.
   */
  private def sideOf(run: WarmedRun): String =
    (run.warmupBatches > 0, run.kernelBatches > 0) match {
      case (true, false) => "on the row path while the kernel warms"
      case (false, true) => "after the handover to the kernel"
      case (true, true) => "with one node on its kernel while another warms"
      case (false, false) => "with no batch on a kernel"
    }

  /**
   * Waits for the warm-ups the checks queued, at the deadline the rerun runs under, so that a
   * label rerun of the warmed arm can start from the cold shape the fuzz loop's call started from.
   */
  protected def awaitWarmups(): Unit = VarkaKernelWarmup.awaitIdle(warmupWaitMillis)

  /**
   * Runs `body` with the kernel warm-up on, which the shared sessions turn off (it matters only
   * to `varkaSpark`), and restores the setting after waiting for the warm-ups `body` queued, so
   * that none outlives it; a wait that times out is counted in `counts`.
   */
  protected def withVarkaWarmup[T](counts: WarmedCounts)(body: => T): T =
    withBothConf(SQLConf.VARKA_WARMUP_ENABLED.key, "true") {
      try body finally {
        if (!VarkaKernelWarmup.awaitIdle(warmupWaitMillis)) counts.notIdle += 1
      }
    }

  /**
   * Runs `body` with the warm-up's deadline at `seconds`, restoring what was set before. The
   * warmed arm shortens it: about one small kernel in fifteen never gets its verdict and waits
   * out the whole deadline, a minute in production, and a release at any deadline hands the
   * shape to the kernel just as a verdict does, so the answers compared are the same.
   */
  protected def withWarmupDeadline[T](seconds: Int)(body: => T): T = {
    val previous = sys.props.get(warmupDeadlineProperty)
    sys.props(warmupDeadlineProperty) = seconds.toString
    try body finally previous match {
      case Some(value) => sys.props(warmupDeadlineProperty) = value
      case None => sys.props.remove(warmupDeadlineProperty)
    }
  }
}
