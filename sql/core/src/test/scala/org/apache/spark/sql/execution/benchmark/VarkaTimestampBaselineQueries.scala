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

package org.apache.spark.sql.execution.benchmark

import java.time.{Instant, ZoneId}

import scala.jdk.CollectionConverters._

import org.apache.spark.sql.QueryTest
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrix.PinsDefaults
import org.apache.spark.sql.execution.{VarkaSessionEmit, VarkaSharedSessions}
import org.apache.spark.sql.execution.benchmark.VarkaTimestampBaselineBase.Data
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{TimestampLTZNanosType, TimestampNTZNanosType}

/**
 * The tests of a timestamp baseline's queries suite (VARKA-655): the benchmark's
 * sections run at a small scale on both sessions in every build, under each of its
 * zones, so a section that no longer parses, that raises, that answers a null over the
 * columns with none, that the two sessions answer differently or that fuses unlisted
 * fails a pull request rather than the runner dispatch that times it. The fuse check
 * is the benchmark's own, made with the two-lane condition refusal off and on. The
 * third test holds the table's data sets to what the base class says of them, and a
 * fourth, of the nanosecond baselines alone, holds their columns to their type.
 */
trait VarkaTimestampBaselineQueries extends QueryTest with VarkaSharedSessions {

  /** The benchmark whose sections the suite runs. */
  protected def newBenchmark: VarkaTimestampBaselineBase

  /** How many sections the benchmark times at one width. */
  protected def sectionCount: Int

  /** The keys the benchmark's `settings()` must hold, each set to `true`. */
  protected def settingKeys: Set[String] = Set.empty

  /** Whether the view's `ts` and `nt` columns are nanosecond timestamps. */
  protected def nanos: Boolean = false

  /** What the benchmark's `settings()` must hold, for a class that sets one to another value. */
  protected def settings: Map[String, String] = settingKeys.map(_ -> "true").toMap

  private lazy val bench = newBenchmark
  private lazy val family = bench.getClass.getSimpleName
  private lazy val view = bench.view()
  private val zones = VarkaTimestampBaselineBase.ZONES.asScala.toSeq
  private val rows = 2000

  /** The emit settings the Varka session resolves now, which the benchmark lists its classes by. */
  private def emit: VarkaSessionEmit = VarkaSessionEmit.of(varkaSpark.sessionState.conf)

  /** Runs `body` under `zone`, the table at `count` rows cached on both sessions. */
  private def withZone(zone: String, count: Int)(body: => Unit): Unit = {
    def under(left: Seq[(String, String)]): Unit = left match {
      case (key, value) +: rest => withBothConf(key, value)(under(rest))
      case _ =>
        val sessions = Seq(spark, varkaSpark)
        try {
          for (session <- sessions) {
            session.sql(bench.table(count)).createOrReplaceTempView(view)
            session.catalog.cacheTable(view)
          }
          body
        } finally {
          for (session <- sessions if session.catalog.tableExists(view)) {
            session.catalog.uncacheTable(view)
            session.catalog.dropTempView(view)
          }
        }
    }
    under(bench.settings().asScala.toSeq :+ (SQLConf.SESSION_LOCAL_TIMEZONE.key -> zone))
  }

  /** The changes of offset of the zone with changes inside `data`, from `java.time`. */
  private def changesIn(data: Data): Int = {
    val rules = ZoneId.of(VarkaTimestampBaselineBase.DST).getRules
    val end = Instant.ofEpochSecond(data.startSeconds + data.spanSeconds)
    val first = rules.nextTransition(Instant.ofEpochSecond(data.startSeconds))
    Iterator.iterate(first)(t => rules.nextTransition(t.getInstant))
      .takeWhile(t => t != null && t.getInstant.isBefore(end)).size
  }

  test(s"every section of $family runs, and both sessions answer it alike") {
    // A test JVM enables every preview type by default, so a section cannot show that
    // the benchmark sets its type's flag: the settings are held to the suite's list.
    assert(bench.settings().asScala.toMap === settings)
    val all = bench.timed(emit).asScala.toSeq
    assert(all.size === sectionCount)
    assert(all.map(_.title).distinct.size === all.size)
    assert(all.map(_.zone).toSet.subsetOf(zones.toSet))
    for (zone <- zones) {
      withZone(zone, rows) {
        for (t <- all if t.zone == zone) {
          withClue(t.title) {
            val answer = spark.sql(t.query).collect().toSeq
            checkAnswer(varkaSpark.sql(t.query), answer)
            if (t.query.contains(" WHERE ")) {
              // A filter over two columns keeps some rows and not all of them.
              assert(answer.nonEmpty && answer.size < rows)
            } else if (t.title.endsWith(VarkaTimestampBaselineBase.NO_NULLS)) {
              assert(answer.count(_.isNullAt(0)) === 0)
            } else if (Seq("greatest(", "least(", "hash(", "xxhash64(")
                .exists(t.title.contains)) {
              // greatest and least skip a null, the two columns of a row are never both null,
              // and a hash is never null.
              assert(answer.count(_.isNullAt(0)) === 0)
            } else {
              // One to three of the form's columns are null on one row in ten each.
              val nulls = answer.count(_.isNullAt(0))
              assert(nulls >= rows / 10 && nulls <= 3 * rows / 10)
            }
          }
        }
      }
    }
  }

  test(s"each section of $family fuses as its class lists it", PinsDefaults) {
    // The benchmark plans under the emitter's default options, so the classes pin the
    // defaults, and an option matrix configuration cancels the test; so does the run
    // that lifts the benchmark's check.
    assume(VarkaSqlBenchmarkBase.fuseCheck(),
      s"-D${VarkaSqlBenchmarkBase.FUSE_CHECK_PROPERTY}=false times the sections fused")
    forEachTwoLaneRefusal { declines =>
      for (zone <- zones) {
        // Enough rows that the sums of every partition span more changes of offset than a form of
        // steps covers, as a batch of the timed table does, so that the check of a wide form holds.
        withZone(zone, 1000) {
          // The twin cast to DATE fuses, so a check that found no Varka node anywhere,
          // over a plan it could not see into, fails here rather than passing all.
          assert(VarkaSqlBenchmarkBase.fusedPlan(varkaSpark,
            s"SELECT CAST(ntz_y AS DATE) AS v FROM $view").isPresent)
          for (t <- bench.timed(emit).asScala if t.zone == zone) {
            withClue(s"${t.title}, refusal $declines") {
              VarkaSqlBenchmarkBase.requireSection(
                varkaSpark, t.title, t.query, t.fusion, t.check)
            }
          }
        }
      }
    }
  }

  test(s"the data of $family is what its class says") {
    // What the base class says of each data set: its changes of offset in the zone
    // with changes, and whether its instants are in time order.
    val changes =
      Map(Data.WEEK -> 0, Data.YEAR_ORDERED -> 2, Data.YEAR -> 2, Data.TEN_YEARS -> 20)
    val ordered = Set(Data.YEAR_ORDERED)
    withZone(VarkaTimestampBaselineBase.UTC, rows) {
      for (data <- bench.dataSets().asScala) {
        withClue(data.label) {
          assert(changesIn(data) === changes(data))
          val ts = s"ts_${data.suffix}"
          val r = spark.sql(
            s"""select min(m) as lo, max(m) as hi, count_if(prev > m) as descents,
               |       count_if(n is null) as nulls
               |from (select unix_micros($ts) as m, ${ts}n as n,
               |             lag(unix_micros($ts)) over (order by id) as prev
               |      from $view)""".stripMargin).head()
          val start = data.startSeconds * 1000000L
          val span = data.spanSeconds * 1000000L
          assert(r.getAs[Long]("lo") >= start && r.getAs[Long]("hi") < start + span)
          assert(r.getAs[Long]("hi") - r.getAs[Long]("lo") > span / 2)
          assert(r.getAs[Long]("nulls") === rows / 10)
          if (ordered(data)) {
            assert(r.getAs[Long]("descents") === 0)
          } else {
            assert(r.getAs[Long]("descents") > rows / 3)
          }
        }
      }
    }
  }

  if (nanos) {
    test(s"the nanosecond columns of $family hold nanoseconds") {
      withZone(VarkaTimestampBaselineBase.UTC, rows) {
        val schema = spark.table(view).schema
        assert(schema("ts_y").dataType === TimestampLTZNanosType(9))
        assert(schema("nt_y").dataType === TimestampNTZNanosType(9))
        for (column <- Seq("ts_y", "nt_y")) {
          // Of the 1000 counts of nanoseconds within a microsecond, 2000 rows hold most.
          val counts = spark.sql(
            s"select count(distinct unix_nanos($column) % 1000) as counts from $view").head()
          assert(counts.getAs[Long]("counts") > 500, column)
        }
      }
    }
  }
}
