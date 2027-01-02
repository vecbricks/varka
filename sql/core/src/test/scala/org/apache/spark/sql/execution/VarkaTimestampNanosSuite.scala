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

import scala.jdk.OptionConverters._

import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.vector.{BigIntVector, SmallIntVector}
import org.apache.arrow.vector.complex.StructVector

import org.apache.spark.TaskContext
import org.apache.spark.sql.{QueryTest, Row, SparkSession}
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.expressions._
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaDerivedKind, VarkaKernelPlan, VarkaMatrix, VarkaMatrixRuns, VarkaTestWatchdog}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrix.PinsDefaults
import org.apache.spark.sql.execution.benchmark.VarkaSqlBenchmarkBase
import org.apache.spark.sql.execution.benchmark.VarkaSqlBenchmarkBase.Fusion
import org.apache.spark.sql.execution.columnar.InMemoryTableScanExec
import org.apache.spark.sql.execution.varka.VarkaInputVectors
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types._
import org.apache.spark.sql.util.ArrowUtils
import org.apache.spark.sql.vectorized.{ArrowColumnVector, ColumnarBatch, ColumnVector}
import org.apache.spark.unsafe.types.TimestampNanosVal

/**
 * The nanosecond timestamps read by a kernel from the struct Spark's cache keeps them in, against
 * the row engine: through a query over the cache, and over structs built here, whose inner vectors
 * hold a value and call it valid under a null row too, which the cache's writer does not do.
 */
class VarkaTimestampNanosSuite extends QueryTest with VarkaSharedSessions with VarkaTestWatchdog {

  // The queries over the cache.

  /**
   * Four rows a cached batch: one with no null and both ends of the types' range; one of values on
   * each side of the epoch, with a null; one around the change of America/Los_Angeles in March
   * 2021, with a null; and one of nulls. A cast to 7 or 8 digits drops the digits past them.
   */
  private val texts: Seq[String] = Seq(
    "0001-01-01 00:00:00", "9999-12-31 23:59:59.999999999", "1582-10-04 23:59:59.999999999",
    "1677-09-21 00:12:43.145224192",
    "1969-12-31 23:59:59.999999999", "1969-12-31 23:59:59.999999", null,
    "1970-01-01 00:00:00.000000001",
    "2021-03-14 09:59:59.999999999", "2021-03-14 10:00:00", null, "2021-03-14 10:00:00.000000999",
    null, null, null, null)

  private val precisions = Seq(7, 8, 9)

  private def cache(session: SparkSession): Unit = {
    // The second text is the first of the row before, so a null meets a value and a null.
    val rows = texts.zip(texts.last +: texts.init).zipWithIndex.map { case ((s, w), i) =>
      Row(i, i * 10L, s, w)
    }
    val schema = StructType(Seq(StructField("i", IntegerType), StructField("l", LongType),
      StructField("s", StringType), StructField("w", StringType)))
    val columns = Seq("i", "l", "CAST(w AS TIMESTAMP_NTZ(9)) AS nw",
      "CAST(concat(w, 'Z') AS TIMESTAMP_LTZ(9)) AS zw") ++ precisions.flatMap(p => Seq(
      s"CAST(s AS TIMESTAMP_NTZ($p)) AS n$p", s"CAST(concat(s, 'Z') AS TIMESTAMP_LTZ($p)) AS z$p"))
    session.createDataFrame(session.sparkContext.parallelize(rows, 1), schema)
      .selectExpr(columns: _*).createOrReplaceTempView("varka_nanos")
    session.catalog.cacheTable("varka_nanos")
    assert(session.table("varka_nanos").count() === texts.length)
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    withBothConf(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED.key, "true") {
      withBothConf(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH.key, "4") {
        Seq(spark, varkaSpark).foreach(cache)
      }
    }
  }

  /**
   * Runs `body` under each ANSI mode with the session zone `zone` on both sessions, and with
   * `java.time` values in the collected rows, since `java.sql.Timestamp` does not hold every
   * instant here. A DataFrame picks its row encoder from the active session's settings, and the
   * shared sessions leave none active.
   */
  private def inZone(zone: String)(body: => Unit): Unit = {
    val before = SparkSession.getActiveSession
    SparkSession.setActiveSession(varkaSpark)
    try {
      for (ansi <- Seq("true", "false")) {
        withBothConf(SQLConf.ANSI_ENABLED.key, ansi) {
          withBothConf(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED.key, "true") {
            withBothConf(SQLConf.DATETIME_JAVA8API_ENABLED.key, "true") {
              withBothConf(SQLConf.SESSION_LOCAL_TIMEZONE.key, zone)(body)
            }
          }
        }
      }
    } finally {
      before match {
        case Some(active) => SparkSession.setActiveSession(active)
        case None => SparkSession.clearActiveSession()
      }
    }
  }

  /** `query` runs in kernels and answers as the row engine; with `all`, no batch declined. */
  private def checkServed(query: String, all: Boolean = true): Unit = {
    val actual = varkaSpark.sql(query)
    val plan = actual.queryExecution.executedPlan
    assertFused(plan)
    checkAnswer(actual, expectedSql(query, actual))
    assertKernelsRan(plan)
    if (all) {
      val node = collectFirst(plan) { case v if isVarkaNode(v) => v }.get
      assert(node.metrics("numFallbackBatchesDeclined").value === 0L, query)
    }
  }

  test("the null tests and the casts of each precision fuse and answer as the row engine does") {
    inZone("UTC") {
      for (p <- precisions; (c, micros) <- Seq(s"n$p" -> "TIMESTAMP_NTZ", s"z$p" -> "TIMESTAMP")) {
        checkServed(s"SELECT i, CAST($c AS $micros) AS m, CAST($c AS DATE) AS d, " +
          s"$c IS NULL AS a, $c IS NOT NULL AS b, l + 1 AS s, hour($c) AS h, year($c) AS y " +
          "FROM varka_nanos")
        checkServed(s"SELECT i FROM varka_nanos WHERE $c IS NULL")
        checkServed(s"SELECT i FROM varka_nanos WHERE dayofweek($c) = 5")
      }
    }
  }

  test("the date and the clock fields of an instant are read in the session time zone") {
    val fields = "SELECT i, CAST(z9 AS DATE) AS d, hour(z9) AS h, year(z9) AS y, " +
      (precisions.map(p => s"extract(SECOND FROM z$p)") :+ "extract(SECOND FROM n9)")
        .mkString(", ") + " FROM varka_nanos"
    // One offset for ever, with seconds in it, so that it moves the seconds too.
    inZone("-07:52:58")(checkServed(fields))
    // The batch of ten thousand years has more changes of offset than a kernel takes, and is left
    // to the row engine.
    inZone("America/Los_Angeles")(checkServed(fields, all = false))
  }

  test("a nanosecond column is forwarded, and read by a residual entry, beside a fused one") {
    inZone("UTC") {
      for (c <- Seq("n9", "z9")) {
        checkServed(s"SELECT $c, CAST($c AS STRING) AS s, CAST($c AS DATE) AS d FROM varka_nanos")
      }
    }
  }

  test("a filter that drops some rows hands the projection above it a struct it reads") {
    inZone("UTC") {
      for (c <- Seq("n9", "z9")) {
        // Two rows of the first batch, three of the second with its null, and all of the others.
        val query = s"SELECT $c, CAST($c AS DATE) AS d, $c IS NULL AS a FROM varka_nanos " +
          "WHERE i > 1 AND i <> 4"
        val actual = varkaSpark.sql(query)
        val plan = actual.queryExecution.executedPlan
        checkAnswer(actual, expectedSql(query, actual))
        val nodes = collect(plan) { case v if isVarkaNode(v) => v }
        assert(nodes.size === 2, s"a filter and a projection:\n$plan")
        for (node <- nodes; m <- Seq("NonArrow", "Declined", "Kernel", "RowPath")) {
          assert(node.metrics(s"numFallbackBatches$m").value === 0L, s"$m of $node")
        }
      }
    }
  }

  /**
   * Whether the configuration under test counts the long lanes. One that does not leaves an entry
   * of a nanosecond type to the row engine, for the reason `VarkaNanosCompilerSuite` holds.
   */
  private val pairsFuse: Boolean =
    !VarkaMatrixRuns.isUnbakedWidthDecline(VarkaMatrix.base, VarkaKernelPlan.NO_BAKED_LONG_LANES)

  /** [[checkServed]] of a query that reads both words of a value, or its answer alone. */
  private def checkPair(query: String): Unit = {
    if (pairsFuse) {
      checkServed(query)
    } else {
      val actual = varkaSpark.sql(query)
      checkAnswer(actual, expectedSql(query, actual))
    }
  }

  test("coalesce, ifnull and nvl write a struct that Spark reads, beside every kind of entry") {
    val literal = "'1969-12-31 23:59:59.999999999Z'"
    inZone("UTC") {
      for ((c, c7, w, t) <- Seq(("n9", "n7", "nw", "TIMESTAMP_NTZ(9)"),
          ("z9", "z7", "zw", "TIMESTAMP_LTZ(9)"))) {
        // Alone; last and first beside another kernel column; between an int and a decimal one.
        checkPair(s"SELECT coalesce($c, $w) AS v FROM varka_nanos")
        checkPair(s"SELECT l + 1 AS a, ifnull($c, $w) AS v FROM varka_nanos")
        checkPair(s"SELECT nvl($c, $w) AS v, l + 1 AS a FROM varka_nanos")
        checkPair(s"SELECT hour($c) AS h, coalesce($c, $w) AS v, " +
          "CAST(l AS DECIMAL(12, 2)) AS d FROM varka_nanos")
        // Values of two precisions, a literal, and a date of the choice.
        checkPair(s"SELECT coalesce($c7, $w) AS v, coalesce($c, CAST($literal AS $t)) AS k, " +
          s"CAST(coalesce($c, $w) AS DATE) AS d FROM varka_nanos")
        // A forwarded entry and one evaluated a row at a time.
        checkPair(s"SELECT $c, coalesce($c, $w) AS v, CAST($c AS STRING) AS s, " +
          s"$w IS NULL AS a FROM varka_nanos")
      }
    }
  }

  private def twoTimes(t: String): String =
    s"$t '1969-12-31 23:59:59.999999999', $t '1970-01-01 00:00:00.000000001'"

  /** The comparisons a kernel takes. A value and its 7 digits differ in the second word alone. */
  private val compared: Seq[String] =
    for {
      (c, c7, w, t) <- Seq(("n9", "n7", "nw", "TIMESTAMP_NTZ"), ("z9", "z7", "zw", "TIMESTAMP_LTZ"))
      entry <- Seq("<", "<=", ">", ">=", "=", "<>", "<=>").flatMap(op =>
        Seq(s"$c $op $w", s"$c7 $op $c")) ++ Seq(
        s"$c BETWEEN ${twoTimes(t).replace(",", " AND")}", s"$c IN (${twoTimes(t)})")
    } yield entry

  private val seconds: Seq[String] = Seq("extract(SECOND FROM n9)", "extract(SECOND FROM z9)",
    "extract(SECOND FROM n9) > 30.5", "extract(SECOND FROM z9) + 1",
    "extract(SECOND FROM coalesce(n9, nw))")

  private val hashed: Seq[String] = Seq("hash(n9)", "hash(z7, l, z9)", "xxhash64(z9)",
    "xxhash64(n7, l, nw)", "hash(coalesce(n9, nw))", "xxhash64(coalesce(z9, zw))",
    "hash(l, TIMESTAMP_NTZ '1969-12-31 23:59:59.999999999', n9)")

  private val comparingFilter = "SELECT i FROM varka_nanos WHERE " +
    s"(n7 < n9 OR n9 = nw OR z9 <=> zw) AND z9 NOT IN (${twoTimes("TIMESTAMP_LTZ")})"

  test("the comparisons, IN, the seconds and the hashes read both words, in a projection and in " +
    "a filter") {
    // Left to the row engine beside them: a null in the list, and more values than a kernel takes.
    val many = (0 to 11).map(k => s"TIMESTAMP_NTZ '2021-03-14 09:59:59.9999999${k + 88}'")
    val left = Seq(s"n9 NOT IN (${twoTimes("TIMESTAMP_NTZ")}, NULL)",
      s"n9 IN (${many.mkString(", ")})")
    inZone("UTC") {
      checkPair((compared ++ seconds ++ hashed ++ left)
        .mkString("SELECT i, ", ", ", " FROM varka_nanos"))
      checkPair(comparingFilter)
    }
  }

  test("each comparison, hash and extract(SECOND) fuse under the defaults", PinsDefaults) {
    inZone("UTC") {
      val entries = compared ++ seconds ++ hashed
      for (query <- entries.map(e => s"SELECT $e AS v FROM varka_nanos") :+ comparingFilter) {
        val plan = varkaSpark.sql(query).queryExecution.executedPlan
        assert(VarkaSqlBenchmarkBase.fusion(plan).toScala === Some(Fusion.WHOLE), query)
      }
    }
  }

  test("a cached Varka projection of a nanosecond choice reads back as the row engine's") {
    val query = "SELECT i, coalesce(n9, nw) AS n, coalesce(z7, zw) AS z FROM varka_nanos"
    inZone("UTC") {
      // Collected before anything is cached, so that both sides read `varka_nanos` alone.
      val expected = expectedRows(query)
      val df = varkaSpark.sql(query)
      df.cache()
      try {
        checkAnswer(df, expected)
        val built = collectFirst(df.queryExecution.executedPlan) {
          case scan: InMemoryTableScanExec => scan.relation.cachedPlan
        }.getOrElse(fail("the query does not read the projection's cache"))
        if (pairsFuse) {
          assertFused(built)
          assertKernelsRan(built)
        }
      } finally {
        df.unpersist()
      }
    }
  }

  // The structs built here.

  private val zone = Some("America/Los_Angeles")
  private val l = AttributeReference("l", LongType)()

  /** The entries over `ts`: a sum of `l` first, so that no input has its column's number. */
  private def entries(ts: AttributeReference): Seq[Expression] = {
    val micros = if (ts.dataType.isInstanceOf[TimestampNTZNanosType]) TimestampNTZType
      else TimestampType
    Seq(Add(l, Literal(1L)), IsNull(ts), Cast(ts, micros, zone), Cast(ts, DateType, zone),
      IsNotNull(ts), choice(ts, 0), Add(l, Literal(2L)))
  }

  /** The value of `ts`, or where it is null a literal, another for each `k`. */
  private def choice(ts: AttributeReference, k: Int): Expression =
    Coalesce(Seq(ts, Literal(TimestampNanosVal.fromParts(-1L - k, 999.toShort), ts.dataType)))

  private def evaluator(ts: AttributeReference): VarkaKernelEvaluator = evaluator(ts, entries(ts))

  private def evaluator(ts: AttributeReference, of: Seq[Expression]): VarkaKernelEvaluator = {
    val list: Seq[NamedExpression] = of.zipWithIndex.map { case (e, i) =>
      Alias(e, s"o$i")()
    }
    new VarkaKernelEvaluator(list, Seq(l, ts), false, "Test", None, VarkaExecMetrics.NONE,
      VarkaSessionEmit.DEFAULTS, false, false)
  }

  /**
   * Runs `body` inside an empty task with an allocator that must be empty at the end, as must the
   * task's own, a child of the root allocator that the evaluator's vectors come from.
   */
  private def withTask(body: BufferAllocator => Unit): Unit = {
    val before = ArrowUtils.rootAllocator.getAllocatedMemory
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-nanos", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    try {
      try body(allocator) finally context.markTaskCompleted(None)
      assert(ArrowUtils.rootAllocator.getAllocatedMemory === before,
        "the task left Arrow memory allocated")
    } finally {
      TaskContext.unset()
      allocator.close()
    }
  }

  /** Spark's own field for the type, as the cache writes it, or a user's struct of its shape. */
  private def struct(dt: DataType, allocator: BufferAllocator, tagged: Boolean = true)
      : StructVector = {
    val shape = if (tagged) dt else {
      StructType(Seq(StructField("epochMicros", LongType, nullable = false),
        StructField("nanosWithinMicro", ShortType, nullable = false)))
    }
    ArrowUtils.toArrowField("ts", shape, nullable = true, timeZoneId = "UTC",
      losslessInternalTypes = true).createVector(allocator).asInstanceOf[StructVector]
  }

  /**
   * A batch of `l` and `ts`. A null row of `ts` is null in the struct's bitmap alone: under it the
   * first inner vector holds the largest long, the second 999, and both say the row is valid.
   */
  private def batch(ts: StructVector, values: Seq[Option[TimestampNanosVal]],
      allocator: BufferAllocator): ColumnarBatch = {
    val micros = ts.getChildByOrdinal(0).asInstanceOf[BigIntVector]
    val nanos = ts.getChildByOrdinal(1).asInstanceOf[SmallIntVector]
    val longs = new BigIntVector("l", allocator)
    ts.setInitialCapacity(values.length)
    ts.allocateNew()
    longs.allocateNew(values.length)
    values.zipWithIndex.foreach { case (v, i) =>
      longs.setSafe(i, i * 10L)
      micros.setSafe(i, v.fold(Long.MaxValue)(_.epochMicros))
      nanos.setSafe(i, v.fold(999)(_.nanosWithinMicro.toInt))
      if (v.isDefined) ts.setIndexDefined(i) else ts.setNull(i)
    }
    longs.setValueCount(values.length)
    ts.setValueCount(values.length)
    new ColumnarBatch(Array[ColumnVector](new ArrowColumnVector(longs), new ArrowColumnVector(ts)),
      values.length)
  }

  /** Instants a minute and a microsecond apart from just before the change of March 2021. */
  private def value(i: Int): TimestampNanosVal =
    TimestampNanosVal.fromParts(1615715999999999L + i * 60000001L, (i * 37 % 1000).toShort)

  /** Holds the kernels' answers over `input` to those of `bound` over `rows`, the same rows. */
  private def checkProjected(kernels: VarkaKernelEvaluator, bound: Seq[Expression],
      input: ColumnarBatch, rows: Seq[InternalRow], clue: String): Unit = {
    assert(kernels.canRun(input), clue)
    val out = kernels.project(input)
    for ((row, r) <- rows.zipWithIndex) {
      val actual = bound.zipWithIndex.map { case (e, c) =>
        if (out.column(c).isNullAt(r)) null else out.getRow(r).get(c, e.dataType)
      }
      assert(actual === bound.map(_.eval(row)), s"$clue, row $r")
    }
    kernels.release(out)
  }

  test("the struct's own bitmap says which rows are null, at every length and null pattern") {
    val patterns = Seq[(String, Int => Boolean)](
      "no null" -> (_ => false), "a null in three" -> (_ % 3 == 1), "all null" -> (_ => true),
      "the last null" -> (i => i % 65 == 64 || i == 6))
    for (dt <- Seq(TimestampNTZNanosType(9), TimestampLTZNanosType(9))) {
      val ts = AttributeReference("ts", dt)()
      val bound = entries(ts).map(e => BindReferences.bindReference(e, Seq(l, ts)))
      withTask { allocator =>
        val kernels = evaluator(ts)
        for (length <- Seq(1, 7, 8, 9, 63, 64, 65, 130); (name, isNull) <- patterns) {
          val values = (0 until length).map(i => if (isNull(i)) None else Some(value(i)))
          val input = batch(struct(dt, allocator), values, allocator)
          try {
            val rows = values.zipWithIndex.map { case (v, r) => InternalRow(r * 10L, v.orNull) }
            checkProjected(kernels, bound, input, rows, s"$dt, $name, $length rows")
          } finally {
            input.close()
          }
        }
      }
    }
  }

  test("a filter copies the kept rows of the struct under the struct's own bitmap") {
    val length = 130
    // Each condition with the rows it keeps: none, one, every other, all but the first, and all,
    // whose columns are handed on as they are.
    val kept = Seq[(Expression, Int => Boolean)](
      LessThan(l, Literal(0L)) -> (_ => false),
      EqualTo(l, Literal(640L)) -> (_ == 64),
      EqualTo(BitwiseAnd(l, Literal(2L)), Literal(2L)) -> (_ % 2 == 1),
      GreaterThan(l, Literal(0L)) -> (_ > 0),
      GreaterThanOrEqual(l, Literal(0L)) -> (_ => true))
    val patterns = Seq[Int => Boolean](_ => false, _ % 3 == 1, _ => true)
    for (dt <- Seq(TimestampNTZNanosType(9), TimestampLTZNanosType(9)); isNull <- patterns) {
      val ts = AttributeReference("ts", dt)()
      val bound = entries(ts).map(e => BindReferences.bindReference(e, Seq(l, ts)))
      withTask { allocator =>
        val above = evaluator(ts)
        val values = (0 until length).map(i => if (isNull(i)) None else Some(value(i)))
        for ((condition, keeps) <- kept) {
          val input = batch(struct(dt, allocator), values, allocator)
          val filter = new VarkaFilterEvaluator(condition, Seq(l, ts), false, "Test")
          try {
            assert(filter.canRun(input))
            val out = filter.filterCompact(input)
            val left = (0 until length).filter(keeps)
            assert(out.numRows() === left.length)
            val vector = out.column(1).asInstanceOf[ArrowColumnVector].getValueVector
              .asInstanceOf[StructVector]
            assert(VarkaInputVectors.isNanosStruct(vector, left.length))
            if (left.length < length) {
              // The inner vectors say what the struct says, which the source's do not.
              for (r <- left.indices; inner <- Seq(0, 1)) {
                assert(vector.getChildByOrdinal(inner).isNull(r) === values(left(r)).isEmpty)
              }
            }
            if (left.nonEmpty) {
              checkProjected(above, bound, out,
                left.map(i => InternalRow(i * 10L, values(i).orNull)), s"$dt, $condition")
            }
            // Without `l`, which the condition alone reads, the struct is the batch's one column.
            val narrow = filter.filterCompact(input, Array(1))
            assert((narrow.numCols(), narrow.numRows()) === ((1, left.length)))
            val alone = narrow.column(0).asInstanceOf[ArrowColumnVector].getValueVector
              .asInstanceOf[StructVector]
            assert(VarkaInputVectors.isNanosStruct(alone, left.length))
            for (r <- left.indices) {
              assert(alone.getObject(r) === vector.getObject(r), s"$dt, $condition, row $r")
            }
            filter.release(narrow)
            filter.release(out)
          } finally {
            input.close()
          }
        }
      }
    }
  }

  test("entries past one kernel keep both words of each in one kernel, and a task that ends " +
      "without releasing a batch leaks no struct") {
    val dt = TimestampLTZNanosType(9)
    val ts = AttributeReference("ts", dt)()
    val list = (0 until 150).map(choice(ts, _))
    val values = (0 until 70).map(i => if (i % 3 == 1) None else Some(value(i)))
    // The lane count is set too, since an entry of the type declines without one.
    VarkaColumnarToRowExec.setEmitOptionsForTesting(
      VarkaMatrix.base.withDriverOutputTable(false).withSeveralKernels(true)
        .withValidityByWidth(true).withLanesOverride(0))
    try {
      withTask { allocator =>
        val input = batch(struct(dt, allocator), values, allocator)
        try {
          val kernels = evaluator(ts, list)
          assert(kernels.partialPlan.get.kernels.size > 1)
          assert(kernels.canRun(input))
          val out = kernels.project(input)
          assert(out.numCols() === list.length)
          for (c <- list.indices; (v, r) <- values.zipWithIndex) {
            val want = v.getOrElse(TimestampNanosVal.fromParts(-1L - c, 999.toShort))
            assert(out.getRow(r).get(c, dt) === want, s"entry $c, row $r")
          }
          // Not released: the task's end closes what the batch holds.
        } finally {
          input.close()
        }
      }
    } finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(VarkaMatrix.base)
    }
  }

  test("a struct without the type's tag, and one longer than the batch, are left to the row path") {
    val dt = TimestampNTZNanosType(9)
    val ts = AttributeReference("ts", dt)()
    withTask { allocator =>
      val kernels = evaluator(ts)
      for ((tagged, rows, admitted) <- Seq((true, 4, true), (false, 4, false), (true, 3, false))) {
        val input = batch(struct(dt, allocator, tagged), (0 until 4).map(i => Some(value(i))),
          allocator)
        // The bigint column has the batch's rows, so that the timestamp alone decides.
        input.column(0).asInstanceOf[ArrowColumnVector].getValueVector.setValueCount(rows)
        input.setNumRows(rows)
        try {
          assert(kernels.canRun(input) === admitted, s"tagged $tagged, $rows rows")
        } finally {
          input.close()
        }
      }
    }
  }

  test("each word of the struct is its own inner vector") {
    withTask { allocator =>
      val vector = struct(TimestampLTZNanosType(9), allocator)
      try {
        assert(VarkaInputVectors.values(vector, VarkaDerivedKind.NANOS_MICROS)
          .isInstanceOf[BigIntVector])
        assert(VarkaInputVectors.values(vector, VarkaDerivedKind.NANOS_WITHIN_MICRO)
          .isInstanceOf[SmallIntVector])
        intercept[IllegalArgumentException](
          VarkaInputVectors.values(vector, VarkaDerivedKind.WEEKDAY))
      } finally {
        vector.close()
      }
    }
  }
}
