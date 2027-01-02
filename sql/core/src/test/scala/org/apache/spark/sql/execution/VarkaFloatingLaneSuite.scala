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

import scala.jdk.CollectionConverters._

import org.apache.spark.sql.{DataFrame, QueryTest, Row, SparkSession}
import org.apache.spark.sql.catalyst.{CatalystTypeConverters, InternalRow}
import org.apache.spark.sql.catalyst.expressions.{Add, Alias, Attribute, AttributeReference,
  BindReferences, Cast, Coalesce, Expression, GreaterThan, Greatest, IsNotNull, Literal}
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaEmitOptions, VarkaHostIsa,
  VarkaMatrixRuns, VarkaSameAnswer, VarkaTestWatchdog}
import org.apache.spark.sql.catalyst.plans.logical.Project
import org.apache.spark.sql.catalyst.util.DateTimeConstants
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{DataType, DateType, DayTimeIntervalType, DoubleType,
  FloatType, LongType, ShortType, StringType, StructField, StructType, YearMonthIntervalType}

/**
 * The floating lanes' first nodes, end to end: a `DOUBLE` or `FLOAT` column read from Varka's
 * Arrow cache, chosen by a null test or picked by `coalesce`, and written back - checked against
 * the row engine over three null patterns.
 *
 * These nodes move a value's bits and never read its meaning, so the check is on the bits:
 * `checkAnswer` compares doubles with `equals`, which takes every NaN as one value, and so it
 * cannot see a store that loses a NaN's payload. Each answer is therefore also compared by
 * `doubleToRawLongBits` and `floatToRawIntBits`, row by row. The fixtures carry both zeros, both
 * infinities, NaN, the smallest subnormal and the extremes, so a lowering that converted a value
 * instead of moving it would change at least one of them, and one fixture carries NaNs of
 * several payloads, so a pick that returned the wrong one of two NaNs would show.
 *
 * The comparisons, `<=>`, `greatest`, `least`, `IN`, `isnan` and `nanvl` are lowered in
 * Spark's order and checked over every pair of the special values. The arithmetic (VARKA-342)
 * is checked over the same pairs, in every mode, a NaN whose payload is open by its provenance
 * compared by being NaN (`VarkaSameAnswer`'s row level). What still declines - the casts, the
 * remainder, a floating value beside an integral one in a kernel - is pinned at the end, with the
 * query still answering as the row engine does.
 */
class VarkaFloatingLaneSuite extends QueryTest with VarkaSharedSessions with VarkaTestWatchdog {

  /**
   * The three fixtures - nulls mixed in, none, all - each a cached view of `d`, `d2` (dates, for
   * the shapes that mix lanes), `x1`, `x2` (`DOUBLE`) and `f1`, `f2` (`FLOAT`).
   */
  private val fixtures: Seq[(String, String)] = {
    def dbl(v: String) = s"CAST('$v' AS DOUBLE)"
    def flt(v: String) = s"CAST('$v' AS FLOAT)"
    val pairs = Seq(
      ("0.0", "-0.0"), ("-0.0", "0.0"), ("NaN", "1.5"), ("Infinity", "-Infinity"),
      ("-Infinity", "NaN"), ("4.9E-324", "-2.5"), ("1.7976931348623157E308", "-0.0"),
      ("-1.7976931348623157E308", "3.0"))
    val floatPairs = Seq(
      ("-0.0", "0.0"), ("NaN", "NaN"), ("1.5", "-1.5"), ("1.4E-45", "Infinity"),
      ("-Infinity", "-0.0"), ("3.4028235E38", "NaN"), ("0.0", "2.5"), ("-3.4028235E38", "1.0"))
    val dates = Seq(("2024-01-31", "2024-02-29"), ("2024-02-29", "2024-02-29"),
      ("2023-12-27", "2024-01-02"), ("2021-01-01", "2020-12-31"), ("2021-06-01", "2021-06-01"),
      ("2021-03-15", "2021-03-14"), ("1969-12-31", "1970-01-01"), ("2000-02-29", "1999-12-31"))
    val dense = dates.zip(pairs).zip(floatPairs).map { case (((d, d2), (x1, x2)), (f1, f2)) =>
      Seq(s"DATE'$d'", s"DATE'$d2'", dbl(x1), dbl(x2), flt(f1), flt(f2))
    }
    val mixed = dense.zipWithIndex.map { case (cells, k) =>
      // A different column is null on each row, so every column meets a null somewhere.
      cells.updated(k % cells.size, "NULL")
    }
    val allNull = Seq.fill(8)(Seq("CAST(NULL AS DATE)", "CAST(NULL AS DATE)",
      "CAST(NULL AS DOUBLE)", "CAST(NULL AS DOUBLE)", "CAST(NULL AS FLOAT)",
      "CAST(NULL AS FLOAT)"))
    def view(rows: Seq[Seq[String]], where: String = ""): String =
      s"""SELECT * FROM VALUES ${rows.map(_.mkString("(", ", ", ")")).mkString(",\n  ")}
         |AS v(d, d2, x1, x2, f1, f2)$where""".stripMargin
    // As in the long lane's fixtures: the dense view carries an all-null row and filters it out,
    // so its columns stay nullable and the optimizer leaves the null tests to Varka.
    // Every ordered pair of the special values, so each operator meets NaN against NaN and
    // against every other value, the two zeros both ways round, the infinities, the smallest
    // subnormal and the extremes; and a null on each side.
    val specials = Seq("NaN", "-0.0", "0.0", "Infinity", "-Infinity", "1.5", "-2.5")
    val doubleSpecials = specials ++ Seq("4.9E-324", "1.7976931348623157E308")
    val floatSpecials = specials ++ Seq("1.4E-45", "3.4028235E38")
    val table = doubleSpecials.indices.flatMap { i =>
      doubleSpecials.indices.map { j =>
        Seq("DATE'2024-01-01'", "DATE'2024-01-02'", dbl(doubleSpecials(i)),
          dbl(doubleSpecials(j)), flt(floatSpecials(i)), flt(floatSpecials(j)))
      }
    } ++ Seq(
      Seq("DATE'2024-01-01'", "DATE'2024-01-02'", "NULL", dbl("NaN"), "NULL", flt("NaN")),
      Seq("DATE'2024-01-01'", "DATE'2024-01-02'", dbl("0.0"), "NULL", flt("0.0"), "NULL"))
    Seq("varka_float_pairs" -> view(table),
      "varka_float_mixed" -> view(mixed),
      "varka_float_dense" -> view(dense :+ allNull.head,
        "\nWHERE x1 IS NOT NULL AND x2 IS NOT NULL AND f1 IS NOT NULL AND f2 IS NOT NULL"),
      "varka_float_nulls" -> view(allNull))
  }

  /**
   * NaNs of three payloads and both signs beside each other, a zero, a value and a null, in both
   * kinds: `CAST('NaN' ...)` gives only the canonical NaN, so this is the fixture on which a pick
   * that returned the wrong one of two NaNs, or a store that quieted a payload, would show. The
   * rows are built from their bits, which the cache keeps as they are. They are handed to Spark
   * as a local list, never as an RDD of rows: `parallelize` ships the boxed values through Java
   * serialization, whose `writeDouble` and `writeFloat` store `doubleToLongBits` and
   * `floatToIntBits`, and so turn every NaN into the canonical one before Spark sees it.
   */
  private val payloads = "varka_float_payloads"

  private def payloadRows: Seq[Row] = {
    def dbl(bits: Long): java.lang.Double = java.lang.Double.longBitsToDouble(bits)
    def flt(bits: Int): java.lang.Float = java.lang.Float.intBitsToFloat(bits)
    val (na, nb, nn) = (dbl(0x7ff8000000000001L), dbl(0x7ff8000000000002L),
      dbl(0xfff8000000000000L))
    val (fa, fb, fn) = (flt(0x7fc00001), flt(0x7fc00002), flt(0xffc00000))
    val day = java.sql.Date.valueOf("2024-01-01")
    Seq[(java.lang.Double, java.lang.Double, java.lang.Float, java.lang.Float)](
      (na, nb, fa, fb), (nb, na, fb, fa), (nn, na, fn, fa), (na, nn, fa, fn), (na, null, fa, null),
      (null, nb, null, fb), (na, -0.0, fa, -0.0f), (0.0, nb, 0.0f, fb), (1.5, na, 1.5f, fa)
    ).map { case (x1, x2, f1, f2) => Row(day, day, x1, x2, f1, f2) }
  }

  private val payloadSchema = StructType(Seq(StructField("d", DateType),
    StructField("d2", DateType), StructField("x1", DoubleType), StructField("x2", DoubleType),
    StructField("f1", FloatType), StructField("f2", FloatType)))

  /**
   * Three columns of each kind whose sums and products round differently by grouping: 0.1, 0.2,
   * 0.3 sums to 0.6000000000000001 as (a + b) + c and to 0.6 as a + (b + c). For the operators
   * Spark's subexpression elimination groups by a re-associated form (VARKA-341).
   */
  private val association = "varka_float_assoc"

  private val associationSchema = StructType(Seq("x1", "x2", "x3").map(StructField(_, DoubleType))
    ++ Seq("f1", "f2", "f3").map(StructField(_, FloatType)))

  private def associationRows: Seq[Row] = Seq(
    Row(0.1, 0.2, 0.3, 0.1f, 0.2f, 0.3f), Row(1.0, 1e-16, 1e-16, 1.0f, 6e-8f, 6e-8f),
    Row(0.7, 0.1, 0.3, 0.7f, 0.1f, 0.3f), Row(1.1, 1.3, 1.7, 1.1f, 1.3f, 1.7f),
    Row(1e16, 1.0, -1e16, 1e8f, 1.0f, -1e8f))

  /** Every fixture's name, the payload one included. */
  private val names: Seq[String] = fixtures.map(_._1) :+ payloads

  private def cacheFixtures(session: SparkSession): Unit = {
    fixtures.foreach { case (name, sql) =>
      session.sql(sql).createOrReplaceTempView(name)
      session.catalog.cacheTable(name)
    }
    session.createDataFrame(payloadRows.asJava, payloadSchema)
      .createOrReplaceTempView(payloads)
    session.catalog.cacheTable(payloads)
    session.createDataFrame(associationRows.asJava, associationSchema)
      .createOrReplaceTempView(association)
    session.catalog.cacheTable(association)
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    cacheFixtures(spark)
    cacheFixtures(varkaSpark)
    cacheIntervals(spark)
    cacheIntervals(varkaSpark)
    cacheQuotients(spark)
    cacheQuotients(varkaSpark)
  }

  /** The answer's cells, floating ones as their raw bits, so a NaN's payload and a sign count. */
  private def bits(df: DataFrame): Seq[Seq[Any]] = df.collect().toSeq.map(_.toSeq.map {
    case d: Double => ("double", java.lang.Double.doubleToRawLongBits(d))
    case f: Float => ("float", java.lang.Float.floatToRawIntBits(f))
    case other => other
  })

  /**
   * One query on every fixture: fused, the same answer bit for bit, and a kernel ran. A filter
   * is run with the cache's batch pruning off: Spark's batch statistics leave NaN out, so a
   * filter that matches NaN rows could prune their batches on both sides (SPARK-58482), and the
   * kernel would never see the rows it is tested on. The test below that names SPARK-58482 pins
   * the pruning, so this wrap retires with it.
   */
  private def checkFused(query: String, on: Seq[String] = names): Unit = on.foreach { fixture =>
    val q = query.replace("$t", fixture)
    withBothConf(SQLConf.IN_MEMORY_PARTITION_PRUNING.key, "false") {
      val actual = varkaSpark.sql(q)
      val expected = expectedSql(q, actual)
      val plan = actual.queryExecution.executedPlan
      withClue(s"$fixture: $q") {
        assertFused(plan)
        checkAnswer(actual, expected)
        assert(bits(actual).sortBy(_.toString) === bits(expected).sortBy(_.toString))
        // After the answer: the metric counts the batches the action above ran. With pruning
        // off the scan hands every batch on, so a kernel runs even where nothing is selected.
        assertKernelsRan(plan)
      }
    }
  }

  /**
   * Varka's rows against the row engine's at `VarkaSameAnswer`'s row level: bit for bit, but for
   * two NaNs where the row engine's is open by its provenance on that row - an add or a multiply
   * over two NaNs of different bits, whose payload Java does not fix (it depends on the tier and
   * on how C2 ordered the operands, `VARKA-342.md` 0.6 and 5.1), or a node that passes one on.
   * The provenance is read off the row engine's optimized projection, bound to the rows its
   * child reads; both sides read one cached fixture through one projection, in one order.
   */
  private def checkRowLevel(actual: DataFrame, expected: DataFrame): Unit = {
    val (projection, child) = expected.queryExecution.optimizedPlan match {
      case Project(list, c) => (list, c)
      case other => fail(s"not a projection:\n$other")
    }
    val bound = projection.map(e => BindReferences.bindReference(e: Expression, child.output))
    val inputs = org.apache.spark.sql.classic.Dataset.ofRows(spark, child)
      .queryExecution.toRdd.map(_.copy()).collect()
    val toRow = CatalystTypeConverters.createToCatalystConverter(actual.schema)
    val types = actual.schema.map(_.dataType).toArray
    val (want, got) = (expected.collect(), actual.collect())
    assert(want.length === got.length && inputs.length === want.length)
    for (i <- want.indices) {
      val difference = VarkaSameAnswer.sameRow(toRow(want(i)).asInstanceOf[InternalRow],
        toRow(got(i)).asInstanceOf[InternalRow], types,
        o => VarkaSameAnswer.openNaN(bound(o), inputs(i)))
      assert(difference === null, s"row $i of ${inputs(i)}: $difference")
    }
  }

  /** [[checkFused]] for an arithmetic form, under `ansi`, at the row level ([[checkRowLevel]]). */
  private def checkFusedArith(query: String, ansi: Boolean): Unit =
      names.foreach { fixture =>
    val q = query.replace("$t", fixture)
    withAnsi(ansi) {
      val actual = varkaSpark.sql(q)
      val expected = expectedSql(q, actual)
      val plan = actual.queryExecution.executedPlan
      withClue(s"$fixture (ansi=$ansi): $q") {
        assertFused(plan)
        checkAnswer(actual, expected)
        checkRowLevel(actual, expected)
        assertKernelsRan(plan)
      }
    }
  }

  /**
   * One query on every fixture, or on `on`: no Varka node, and the row engine's answer bit for
   * bit (VARKA-341, where Varka leaves an operator to Spark for Spark's shared value).
   */
  private def checkLeftToSpark(query: String, on: Seq[String] = names): Unit =
      on.foreach { fixture =>
    val q = query.replace("$t", fixture)
    withBothConf(SQLConf.IN_MEMORY_PARTITION_PRUNING.key, "false") {
      val actual = varkaSpark.sql(q)
      val expected = expectedSql(q, actual)
      withClue(s"$fixture: $q") {
        // The answer first, so that a kernel left in place fails on the bits it gets wrong.
        assert(bits(actual).sortBy(_.toString) === bits(expected).sortBy(_.toString))
        assertNotFused(actual.queryExecution.executedPlan)
      }
    }
  }

  /** One query on every fixture: no Varka node, and the row engine's answer. */
  private def checkDeclined(query: String): Unit = names.foreach { fixture =>
    val q = query.replace("$t", fixture)
    val actual = varkaSpark.sql(q)
    withClue(s"$fixture: $q") {
      assertNotFused(actual.queryExecution.executedPlan)
      checkAnswer(actual, expectedSql(q, actual))
    }
  }

  /**
   * [[checkFused]] where the session's emit level is a named one (the base options' or an
   * option matrix useAVX configuration's), [[checkDeclined]] at the unknown one.
   */
  private def checkAtTheSessionLevel(query: String): Unit = {
    // A D2L on the scalar lanes fuses at the unknown level too (two baked long lanes, VARKA-796).
    val o = VarkaColumnarToRowExec.currentEmitOptions
    if (o.useAVX == VarkaEmitOptions.USE_AVX_UNKNOWN && !VarkaMatrixRuns.scalarToLong(o)) {
      checkDeclined(query)
    } else {
      checkFused(query)
    }
  }

  // -----------------------------------------------------------------------------------------
  // The nodes that move bits. A literal is its bits in the table of its width, reinterpreted
  // where the kernel broadcasts it, so `-0.0D` keeps its sign and the NaN literal stays NaN.
  // -----------------------------------------------------------------------------------------

  Seq(
    "coalesce(x1, x2)",
    "coalesce(x1, -0.0D)",
    "coalesce(x2, CAST('NaN' AS DOUBLE))",
    "if(x1 IS NULL, x2, x1)",
    "CASE WHEN x1 IS NULL THEN 1.5D WHEN x2 IS NULL THEN x1 ELSE x2 END",
    "nvl(x2, CAST('-Infinity' AS DOUBLE))"
  ).foreach { expr =>
    test(s"DOUBLE: SELECT $expr fuses and matches the row engine bit for bit") {
      checkFused(s"SELECT $expr AS v FROM $$t")
    }
  }

  Seq(
    "coalesce(f1, f2)",
    "coalesce(f1, -0.0F)",
    "if(f2 IS NOT NULL, f2, 2.5F)",
    "CASE WHEN f1 IS NULL THEN f2 ELSE f1 END"
  ).foreach { expr =>
    test(s"FLOAT: SELECT $expr fuses and matches the row engine bit for bit") {
      checkFused(s"SELECT $expr AS v FROM $$t")
    }
  }

  test("a date filter forwards unread DOUBLE and FLOAT columns") {
    // The filter reads only the dates. This plan ends in rows, so the selected rows of the floating
    // columns are read out of their Arrow vectors; `VarkaFilterExecSuite` tests the compaction of a
    // DOUBLE column. A FLOAT one takes the copy of four bytes that an INT one does.
    checkFused("SELECT x1, x2, f1, f2 FROM $t WHERE d > d2")
  }

  test("a DOUBLE and a FLOAT root beside a date root each take a kernel of their own") {
    checkFused("SELECT coalesce(x1, x2) AS a, greatest(d, d2) AS b, coalesce(f1, f2) AS c " +
      "FROM $t")
  }

  // -----------------------------------------------------------------------------------------
  // The nodes that order values, in Spark's order: NaN equals NaN and is greater than every
  // other value, and -0.0 equals 0.0. The pairs fixture is the table of every operator over the
  // special values; the bits of each answer are compared, so `greatest(-0.0, 0.0)` must be
  // -0.0 and two NaNs must give the first one's bits.
  // -----------------------------------------------------------------------------------------

  for ((kind, a, b, nan, zero, one) <- Seq(
      ("DOUBLE", "x1", "x2", "CAST('NaN' AS DOUBLE)", "0.0D", "1.5D"),
      ("FLOAT", "f1", "f2", "CAST('NaN' AS FLOAT)", "0.0F", "1.5F"))) {
    val minusZero = s"CAST('-0.0' AS $kind)"
    // Every condition as a filter and as a choice: the filter fuses whole, the null tests the
    // optimizer infers beside a comparison included, and the choice shows the condition's own
    // three-valued answer, which a filter folds unknown into false and hides - a value of its
    // own for each of true, false and unknown. (A `BOOLEAN` output is no lane's yet; a CASE
    // with no ELSE is the floating lane's null, whose rows are the coverage suite's, VARKA-578.)
    Seq(s"$a < $b", s"$a <= $b", s"$a > $b", s"$a >= $b", s"$a = $b", s"$a <> $b",
      s"$a <=> $b", s"NOT ($a < $b)", s"isnan($a)", s"NOT isnan($a)", s"$a = $zero",
      s"$a < $nan", s"$a >= $nan", s"$a = $nan", s"$a <=> $nan", s"$a IS NULL OR $a > $b",
      s"$one < $a", s"$nan = $a", s"$nan <= $a", s"$minusZero = $a",
      s"$a IN ($zero, $nan, $one)", s"$a IN ($minusZero, $one)",
      // Past the optimizer's threshold of ten the list arrives as an InSet; this one holds a
      // zero, which both zeros of the column must match.
      s"$a IN (${(0 to 10).map(k => s"CAST($k AS $kind)").mkString(", ")}, $nan)"
    ).foreach { cond =>
      test(s"$kind: WHERE $cond fuses and matches the row engine") {
        checkFused(s"SELECT $a, $b FROM $$t WHERE $cond")
      }
      test(s"$kind: a choice on $cond fuses and matches the row engine bit for bit") {
        checkFused(s"SELECT CASE WHEN $cond THEN $one WHEN NOT ($cond) THEN $zero " +
          s"ELSE CAST(-2.5 AS $kind) END AS c FROM $$t")
      }
    }
    Seq(s"greatest($a, $b)", s"least($a, $b)", s"greatest($a, $b, $zero)",
      s"least($b, $nan, $a)", s"nanvl($a, $b)", s"nanvl($a, $one)",
      s"CASE WHEN $a < $b THEN $a ELSE $b END", s"if($a <=> $b, $one, $zero)",
      s"if(isnan($a), $zero, $a)", s"CASE WHEN $a IN ($zero, $nan) THEN $b ELSE $a END",
      s"greatest($b, $a)", s"least($b, $a)", s"nanvl($b, $a)"
    ).foreach { expr =>
      test(s"$kind: SELECT $expr fuses and matches the row engine bit for bit") {
        checkFused(s"SELECT $expr AS v FROM $$t")
      }
    }
    // Both orders of an order-dependent expression in one operator (VARKA-341). Spark's
    // subexpression elimination, on by default, groups expressions by their canonical forms,
    // which sort greatest's and least's children and flatten and sort a chain of + or *, and
    // gives every member the first one's value, whole-stage codegen on or off. The members differ
    // on -0.0 against 0.0, on two NaN payloads and, for + and *, on ordinary values, so Varka
    // leaves such an operator to Spark (`VarkaSharedOrderDecline`); with the elimination off,
    // Spark evaluates each member and Varka fuses them.
    val c = if (kind == "DOUBLE") "x3" else "f3"
    val bothOrders = s"SELECT greatest($a, $b) AS g, greatest($b, $a) AS gs, " +
      s"least($a, $b) AS l, least($b, $a) AS ls FROM $$t"
    val associations = s"SELECT ($a + $b) + $c AS s1, $a + ($b + $c) AS s2, " +
      s"($a * $b) * $c AS p1, $a * ($b * $c) AS p2 FROM $$t"
    // varka-session-lint: allow the subexpression elimination of Spark's projection, seen
    // only through a session's plan, whole-stage codegen on and off
    test(s"$kind: greatest and least with both operand orders in one projection are left to " +
        "Spark and answer as Spark does bit for bit, whole-stage codegen on and off") {
      for (wholeStage <- Seq("true", "false")) {
        withBothConf(SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key, wholeStage) {
          withClue(s"wholeStage=$wholeStage: ") {
            checkLeftToSpark(bothOrders)
            checkLeftToSpark(s"SELECT greatest($a, $b) + 1 AS g1, greatest($b, $a) * 2 AS gs2 " +
              "FROM $t")
          }
        }
      }
    }
    // varka-session-lint: allow the subexpression elimination of Spark's projection, seen
    // only through a session's plan, whole-stage codegen on and off
    test(s"$kind: (a + b) + c beside a + (b + c), and the same for *, are left to Spark and " +
        "answer Spark's shared value on ordinary values, whole-stage codegen on and off") {
      for (wholeStage <- Seq("true", "false")) {
        withBothConf(SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key, wholeStage) {
          withClue(s"wholeStage=$wholeStage: ") {
            checkLeftToSpark(associations, Seq(association))
          }
        }
      }
      // Spark gives both sums the first one's value, which is not the second association's
      // own: on 0.1, 0.2, 0.3 for DOUBLE, and on 1.1, 1.3, 1.7 for FLOAT, whose sums of 0.1,
      // 0.2, 0.3 round alike.
      val (lo, hi) = if (kind == "DOUBLE") (0.05, 0.15) else (1.05, 1.15)
      val row = spark.sql(associations.replace("$t", association) +
        s" WHERE $a BETWEEN $lo AND $hi").collect().toSeq
      assert(row.size === 1)
      val Seq(s1, s2) = Seq(0, 1).map(i => row.head.get(i))
      assert(s1 === s2)
      if (kind == "DOUBLE") {
        assert(s1 === (0.1 + 0.2) + 0.3)
        assert(s1 != 0.1 + (0.2 + 0.3))
      } else {
        assert(s1 === (1.1f + 1.3f) + 1.7f)
        assert(s1 != 1.1f + (1.3f + 1.7f))
      }
    }
    // A filter whose conjuncts read both associations: Spark's filter gives the two sums one
    // value too, so on the row whose associations round apart (0.1, 0.2, 0.3 for DOUBLE; 1.1,
    // 1.3, 1.7 for FLOAT) it drops a row a kernel computing each sum would keep. The bound is
    // the second association's own sum there. The second conjunct subtracts it, so that the
    // optimizer, which takes the two sums for one, cannot read the pair as a contradiction and
    // fold the filter away.
    val bound = if (kind == "DOUBLE") "0.6D" else "CAST(4.1 AS FLOAT)"
    val associationFilter = s"SELECT $a FROM $$t " +
      s"WHERE ($a + $b) + $c > $bound AND $a + ($b + $c) - $bound <= 0"
    // varka-session-lint: allow a filter's subexpression elimination, seen only through a
    // session's plan, whole-stage codegen on and off
    test(s"$kind: a filter reading both associations of + is left to Spark and keeps Spark's " +
        "rows, whole-stage codegen on and off") {
      for (wholeStage <- Seq("true", "false")) {
        withBothConf(SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key, wholeStage) {
          withClue(s"wholeStage=$wholeStage: ") {
            checkLeftToSpark(associationFilter, Seq(association))
          }
        }
      }
    }
    // varka-session-lint: allow the subexpression elimination setting, seen only through a
    // session's plan
    test(s"$kind: with subexpression elimination off, both orders and both associations fuse " +
        "and match Spark bit for bit") {
      withBothConf(SQLConf.SUBEXPRESSION_ELIMINATION_ENABLED.key, "false") {
        checkFused(bothOrders)
        checkFused(associations, Seq(association))
        checkFused(associationFilter, Seq(association))
      }
    }
    // varka-session-lint: allow the decline's reach, read in the plan
    test(s"$kind: one operand order, used more than once, still fuses") {
      checkFused(s"SELECT greatest($a, $b) AS g, greatest($a, $b) * 2 AS g2, " +
        s"least($b, $a) AS l, least($b, $a) + 1 AS l1 FROM $$t")
      checkFused(s"SELECT ($a + $b) + $c AS s1, (($a + $b) + $c) * 2 AS s2, " +
        s"$a * ($b * $c) AS p FROM $$t", Seq(association))
    }
  }

  // -----------------------------------------------------------------------------------------
  // The arithmetic (VARKA-342): one answer in every mode, the division's zero divisor apart.
  // -----------------------------------------------------------------------------------------

  // One projection of every form, so that the session runs the path once a mode: the forms'
  // answers, cell by cell and bit by bit, are the harness's and VarkaEmitterFloatingArithSuite's.
  // The forms over two columns come first; the rest move a NaN's bits or take them from one NaN
  // operand. Every form is held at the row level, a subtraction's and a division's NaN of two
  // NaNs to its left operand's bits.
  private val twoColumnForms = Seq("x1 + x2", "x1 - x2", "x1 * x2", "try_divide(x1, x2)",
    "try_add(x1, x2)", "(x1 + x2) * x2 - x1", "f1 + f2", "f1 * f2", "f2 - f1")
  private val arithmetic = (twoColumnForms ++ Seq("x2 / 3.0D", "sqrt(x1)", "degrees(x2)",
    "radians(x1)", "-x1", "abs(x2)", "signum(x1)", "-f1", "abs(f2)"))
    .zipWithIndex.map { case (e, k) => s"$e AS v$k" }.mkString(", ")

  test("the floating arithmetic fuses and matches the row engine in both modes, x1 / x2 null " +
      "on a zero divisor in the legacy one") {
    for (ansi <- Seq(false, true)) {
      checkFusedArith(s"SELECT $arithmetic FROM $$t", ansi)
    }
    checkFusedArith("SELECT x1 / x2 AS v FROM $t", ansi = false)
  }

  test("a division whose divisor a choice guards fuses under ANSI over batches holding zeros") {
    for (q <- Seq("SELECT IF(x2 = 0.0D, 0.0D, x1 / x2) AS v FROM $t",
        "SELECT CASE WHEN x2 <> 0.0D THEN x1 / x2 ELSE x1 END AS v FROM $t")) {
      checkFusedArith(q, ansi = true)
    }
  }

  test("one division shared by two outputs under arms of different conditions fuses under ANSI " +
      "over batches holding zeros") {
    // Both outputs read the one `x1 / x2`, each under its own arm. Its guard is qualified by the
    // OR of the two arms, so a zero divisor that every arm reading it sends elsewhere condemns no
    // batch; with the arms collapsed to none, every batch holding a zero divisor declined.
    val q = "SELECT IF(x2 = 0.0D, 0.0D, x1 / x2) AS a, " +
      "CASE WHEN x2 <> 0.0D THEN x1 / x2 ELSE x1 END AS b FROM $t"
    checkFusedArith(q, ansi = true)
    // The pairs fixture divides by both zeros, in every batch: none declines.
    withAnsi(true) {
      val actual = varkaSpark.sql(q.replace("$t", "varka_float_pairs"))
      actual.collect()
      val node = collectFirst(actual.queryExecution.executedPlan) { case v if isVarkaNode(v) => v }
        .getOrElse(fail("no Varka node"))
      assert(node.metrics("numFallbackBatchesDeclined").value === 0L)
    }
  }

  test("x1 / x2 under ANSI raises DIVIDE_BY_ZERO through the row engine on a zero divisor") {
    // The pairs fixture divides by both zeros; the batch declines and the row engine raises.
    withAnsi(true) {
      val q = "SELECT x1 / x2 AS v FROM varka_float_pairs"
      val actual = varkaSpark.sql(q)
      assertFused(actual.queryExecution.executedPlan)
      val e = intercept[org.apache.spark.SparkArithmeticException](actual.collect())
      assert(e.getCondition === "DIVIDE_BY_ZERO", e.getMessage)
      // A fixture with no live zero divisor answers, fused.
      checkFusedArith("SELECT x1 / x2 AS v FROM $t WHERE x2 IS NULL OR x2 <> 0.0D", ansi = true)
    }
  }

  // -----------------------------------------------------------------------------------------
  // Signum over the interval types, the year-month product by a floating factor (VARKA-342
  // 5.6) and over a floating divisor (part 342q), the day-time product (part 342e) and the
  // day-time quotient, which still declines.
  // -----------------------------------------------------------------------------------------

  private val intervals = "varka_float_intervals"

  /** Each interval type's ends, -1, 0 and 1, and nulls in each column, beside a factor. */
  private def cacheIntervals(session: SparkSession): Unit = {
    def ym(months: Int): java.time.Period = java.time.Period.ofMonths(months)
    def dt(micros: Long): java.time.Duration =
      java.time.Duration.of(micros, java.time.temporal.ChronoUnit.MICROS)
    val rows = Seq(Row(ym(Int.MinValue), dt(Long.MinValue), 0.5), Row(ym(-1), dt(-1L), -1.0),
      Row(ym(0), dt(0L), 1.5), Row(ym(1), dt(1L), 2.5),
      Row(ym(Int.MaxValue), dt(Long.MaxValue), 0.25), Row(null, dt(0L), 1.0),
      Row(ym(0), null, null), Row(null, null, null))
    val schema = StructType(Seq(StructField("ym", YearMonthIntervalType()),
      StructField("dt", DayTimeIntervalType()), StructField("x", DoubleType)))
    session.createDataFrame(spark.sparkContext.parallelize(rows, 1), schema)
      .createOrReplaceTempView(intervals)
    session.catalog.cacheTable(intervals)
    // 3.7's cells for ym * x: the ties at +-0.5 and +-2.5, the int's ends at a factor of one,
    // the greatest month's half a tie, a FLOAT factor beside each.
    val scaled = Seq[(Integer, java.lang.Double)]((1, 0.5), (-1, 0.5), (5, 0.5), (-5, 0.5),
      (1, 2.5), (-1, 2.5), (3, 0.3), (7, -1.5), (Int.MaxValue, 1.0), (Int.MinValue, 1.0),
      (Int.MaxValue, -1.0), (Int.MaxValue, 0.5), (Int.MinValue, 0.5), (0, -0.0),
      (1000, 1e-9), (null, 2.0), (4, null), (null, null))
    session.createDataFrame(spark.sparkContext.parallelize(scaled.map { case (m, x) =>
      Row(if (m == null) null else ym(m), x, if (x == null) null else x.floatValue())
    }, 1), StructType(Seq(StructField("ym", YearMonthIntervalType()),
      StructField("x", DoubleType), StructField("f", FloatType))))
      .createOrReplaceTempView(scaledIntervals)
    session.catalog.cacheTable(scaledIntervals)
  }

  private val scaledIntervals = "varka_float_scaled_intervals"

  test("signum over both interval types fuses and answers the row engine's doubles bit for bit "
      + "at each type's ends, at zero and on nulls, generated and interpreted alike") {
    val q = s"SELECT signum(ym) AS a, signum(dt) AS b FROM $intervals"
    def d(v: Double): (String, Long) = ("double", java.lang.Double.doubleToRawLongBits(v))
    // A zero count answers +0.0, never -0.0, and a null count null.
    val want = Seq(Seq(d(-1.0), d(-1.0)), Seq(d(-1.0), d(-1.0)), Seq(d(0.0), d(0.0)),
      Seq(d(1.0), d(1.0)), Seq(d(1.0), d(1.0)), Seq(null, d(0.0)), Seq(d(0.0), null),
      Seq(null, null))
    val actual = varkaSpark.sql(q)
    assertFused(actual.queryExecution.executedPlan)
    assert(bits(actual) === want)
    assertKernelsRan(actual.queryExecution.executedPlan)
    // Spark's generated code calls Math.signum on the int or long count, which resolves to the
    // float overload, and its interpreted path Math.signum of the count's double: the two agree
    // because each answer is -1, +0.0 or 1, and the kernel holds to both.
    for (interpreted <- Seq(false, true)) {
      val confs = if (!interpreted) Nil else Seq(SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key -> "false",
        SQLConf.CODEGEN_FACTORY_MODE.key -> "NO_CODEGEN")
      withSQLConf(confs: _*) {
        assert(bits(spark.sql(q)) === want, s"interpreted=$interpreted")
      }
    }
  }

  // varka-session-lint: allow the interval product's one path test, through the cached scan
  test("ym * x and ym * f fuse and round to the months as the row engine does, a tie away "
      + "from zero") {
    // One projection of the five spellings, so the answers are one check through the path; the
    // cells themselves are VarkaEmitterIntervalScaleSuite's. The literal factors are at most one
    // in magnitude, since the fixture holds the int's ends, past which Spark raises.
    val q = "SELECT ym * x AS a, ym * f AS b, x * ym AS c, ym * 0.5D AS d, ym * -0.5F AS e " +
      s"FROM $scaledIntervals"
    val actual = varkaSpark.sql(q)
    assertFused(actual.queryExecution.executedPlan)
    checkAnswer(actual, spark.sql(q))
    assertKernelsRan(actual.queryExecution.executedPlan)
  }

  // varka-session-lint: allow the error the fallback raises, as the user sees it
  test("ym * x past the int, or by a NaN or an infinite factor, declines its batch and raises "
      + "the row engine's error") {
    // The fixture's ends overflow the product at a factor of two, -1.5 at the least month and
    // NaN; Guava's roundToInt raises a bare ArithmeticException, so both engines raise the same.
    for (e <- Seq("ym * 2.0D", "ym * -1.5D", "ym * CAST('NaN' AS DOUBLE)",
        "ym * CAST('Infinity' AS DOUBLE)")) {
      val q = s"SELECT $e AS v FROM $intervals"
      withClue(q) {
        val actual = varkaSpark.sql(q)
        assertFused(actual.queryExecution.executedPlan)
        val got = intercept[Exception](actual.collect())
        val want = intercept[Exception](spark.sql(q).collect())
        assert(rootCause(got).getClass === rootCause(want).getClass)
        assert(rootCause(got).getMessage === rootCause(want).getMessage)
      }
    }
  }

  private val quotients = "varka_float_quotients"

  /** The quotients' cells: both zero divisors, a divisor that takes the count past the type, one
   *  that fits, and nulls (VARKA-342, parts 342q and 342f). */
  private def cacheQuotients(session: SparkSession): Unit = {
    def ym(months: Int): java.time.Period = java.time.Period.ofMonths(months)
    def dt(micros: Long): java.time.Duration =
      java.time.Duration.of(micros, java.time.temporal.ChronoUnit.MICROS)
    val rows = Seq(Row(ym(1), dt(1L), 0.0), Row(ym(1), dt(1L), -0.0),
      Row(ym(Int.MaxValue), dt(Long.MaxValue), 1.0E-30), Row(ym(7), dt(7L), 2.0),
      Row(ym(3), dt(3L), -2.0), Row(ym(3), dt(3L), Double.NaN),
      Row(null, null, 0.0), Row(ym(5), dt(5L), null))
    val schema = StructType(Seq(StructField("ym", YearMonthIntervalType()),
      StructField("dt", DayTimeIntervalType()), StructField("x", DoubleType)))
    session.createDataFrame(spark.sparkContext.parallelize(rows, 1), schema)
      .createOrReplaceTempView(quotients)
    session.catalog.cacheTable(quotients)
  }

  // varka-session-lint: allow the errors a declined quotient's batch raises, as the user sees
  // them
  test("ym / x by a zero divisor raises INTERVAL_DIVIDED_BY_ZERO with the query's context, and "
      + "past the int Guava's error, as the row engine does") {
    for (ansi <- Seq(false, true)) withAnsi(ansi) {
      val zero = s"SELECT ym / x AS v FROM $quotients WHERE x = 0.0D"
      withClue(s"$zero, ansi $ansi") {
        val actual = varkaSpark.sql(zero)
        assertFused(actual.queryExecution.executedPlan)
        val got = intercept[org.apache.spark.SparkArithmeticException](actual.collect())
        val want =
          intercept[org.apache.spark.SparkArithmeticException](spark.sql(zero).collect())
        assert(got.getCondition === "INTERVAL_DIVIDED_BY_ZERO", got.getMessage)
        assert(got.getCondition === want.getCondition)
        assert(got.getMessage === want.getMessage)
        assert(got.getMessage.contains("== SQL"), got.getMessage)
      }
      val past = s"SELECT ym / x AS v FROM $quotients WHERE x = 1.0E-30D"
      withClue(s"$past, ansi $ansi") {
        val actual = varkaSpark.sql(past)
        assertFused(actual.queryExecution.executedPlan)
        val got = intercept[Exception](actual.collect())
        val want = intercept[Exception](spark.sql(past).collect())
        assert(rootCause(got).getClass === rootCause(want).getClass)
        assert(rootCause(got).getMessage === rootCause(want).getMessage)
      }
      val fits = s"SELECT ym / x AS v, ym / CAST(x AS FLOAT) AS w FROM $quotients " +
        "WHERE x IS NULL OR x = 2.0D"
      val actual = varkaSpark.sql(fits)
      assertFused(actual.queryExecution.executedPlan)
      checkAnswer(actual, spark.sql(fits))
    }
  }

  // varka-session-lint: allow the errors a declined quotient's batch raises, as the user sees
  // them
  test("dt / x by a zero divisor raises INTERVAL_DIVIDED_BY_ZERO with the query's context, and "
      + "past the long INTERVAL_ARITHMETIC_OVERFLOW, as the row engine does (VARKA-342, 342f)") {
    // The day-time forms fuse from emit level 2, where the conversions to and from the long are
    // exact AVX2 forms; the sessions' unknown level declines them.
    withBothConf(SQLConf.VARKA_EMIT_USE_AVX.key, "2") {
      for (ansi <- Seq(false, true)) withAnsi(ansi) {
        val zero = s"SELECT dt / x AS v FROM $quotients WHERE x = 0.0D"
        withClue(s"$zero, ansi $ansi") {
          val actual = varkaSpark.sql(zero)
          assertFused(actual.queryExecution.executedPlan)
          val got = intercept[org.apache.spark.SparkArithmeticException](actual.collect())
          val want =
            intercept[org.apache.spark.SparkArithmeticException](spark.sql(zero).collect())
          assert(got.getCondition === "INTERVAL_DIVIDED_BY_ZERO", got.getMessage)
          assert(got.getCondition === want.getCondition)
          assert(got.getMessage === want.getMessage)
          assert(got.getMessage.contains("== SQL"), got.getMessage)
        }
        val past = s"SELECT dt / x AS v FROM $quotients WHERE x = 1.0E-30D"
        withClue(s"$past, ansi $ansi") {
          val actual = varkaSpark.sql(past)
          assertFused(actual.queryExecution.executedPlan)
          val got = intercept[Exception](actual.collect())
          val want = intercept[Exception](spark.sql(past).collect())
          assert(rootCause(got).getClass === rootCause(want).getClass)
          assert(rootCause(got).getMessage === rootCause(want).getMessage)
        }
        val nan = s"SELECT dt / x AS v FROM $quotients WHERE isnan(x)"
        withClue(s"$nan, ansi $ansi") {
          val actual = varkaSpark.sql(nan)
          assertFused(actual.queryExecution.executedPlan)
          val got = intercept[Exception](actual.collect())
          val want = intercept[Exception](spark.sql(nan).collect())
          assert(rootCause(got).getClass === rootCause(want).getClass)
          assert(rootCause(got).getMessage === rootCause(want).getMessage)
        }
        // 3 / -2.0 is a tie, which HALF_UP moves away from zero.
        val fits = s"SELECT dt / x AS v, dt / CAST(x AS FLOAT) AS w, dt / 2.5D AS u " +
          s"FROM $quotients WHERE x IS NULL OR x = 2.0D OR x = -2.0D"
        val actual = varkaSpark.sql(fits)
        assertFused(actual.queryExecution.executedPlan)
        checkAnswer(actual, spark.sql(fits))
        assertKernelsRan(actual.queryExecution.executedPlan)
      }
    }
  }

  private def rootCause(t: Throwable): Throwable =
    if (t.getCause == null || (t.getCause eq t)) t else rootCause(t.getCause)

  test("a day-time product or quotient by a floating factor plans no Varka node at the " +
      "unknown emit level") {
    // Planned only, not run: the fixture's ends overflow the quotients, which the row engine
    // raises on. The compiler suite pins the reason each declines with. The year-month forms
    // fuse (the tests above hold them), and so do the day-time ones at a named emit level (the
    // tests above and below); this session keeps the unknown one. A matrix configuration that
    // names a level (useAVX=2, 3) is a named level, where both fuse: the claim is the unknown
    // level's alone.
    assume(VarkaMatrixRuns.BASE.levelUnknown(), "the configuration names an emit level")
    for (e <- Seq("dt * x", "dt / x")) {
      val q = s"SELECT $e AS v FROM $intervals"
      withClue(q) {
        assertNotFused(varkaSpark.sql(q).queryExecution.executedPlan)
      }
    }
  }

  // varka-session-lint: allow the day-time product's one path test, through the cached scan
  test("dt * x and dt * f fuse at emit level 2 and round to the microseconds as the row " +
      "engine does") {
    // The factors at most one in magnitude, since the fixture holds the long's ends, past
    // which Spark raises; the cells themselves are VarkaEmitterIntervalScaleSuite's. An
    // x86 session's level: these sessions keep the unknown one (VARKA-343, part 343L). Under
    // wideConversionForm resolving to MAGIC, as the default does at every long lane count but
    // two since row 343's rule 4.4, the bounded conversions
    // decline every batch of this fixture, which holds the long's ends past their 2^51 window,
    // so that arm's claim is the fusion of the plan and the answer; VarkaCoverageHarnessSuite
    // holds that window row by row, and XOR_SPLIT, the whole-range arm the matrix still runs,
    // also claims that a kernel ran.
    val magic = VarkaMatrixRuns.boundedForms(VarkaMatrixRuns.BASE.withUseAVX(2))
    withBothConf(SQLConf.VARKA_EMIT_USE_AVX.key, "2") {
      val q = "SELECT dt * x AS a, x * dt AS b, dt * CAST(x AS FLOAT) AS c, " +
        s"dt * 0.5D AS d FROM $intervals WHERE x BETWEEN -1.0D AND 1.0D"
      val actual = varkaSpark.sql(q)
      assertFused(actual.queryExecution.executedPlan)
      checkAnswer(actual, spark.sql(q))
      if (!magic) {
        assertKernelsRan(actual.queryExecution.executedPlan)
      }
    }
  }

  // varka-session-lint: allow the day-time try_ forms' one path test, through the cached scan
  test("try_multiply and try_divide of a day-time interval by a floating factor are NULL where "
      + "Spark raises, at emit level 2 (VARKA-665)") {
    // The fixture holds the long's ends, a zero divisor, a NaN and a quotient past the long, each
    // of which the plain form raises on. Under MAGIC the bounded conversions decline the batch,
    // as in the product's test above, so that arm claims the plan and the answer alone.
    val magic = VarkaMatrixRuns.boundedForms(VarkaMatrixRuns.BASE.withUseAVX(2))
    withBothConf(SQLConf.VARKA_EMIT_USE_AVX.key, "2") {
      for (table <- Seq(intervals, quotients)) {
        val q = "SELECT try_multiply(dt, x) AS a, try_multiply(x, dt) AS b, " +
          s"try_divide(dt, x) AS c FROM $table"
        withClue(q) {
          val actual = varkaSpark.sql(q)
          assertFused(actual.queryExecution.executedPlan)
          checkAnswer(actual, spark.sql(q))
          if (!magic) {
            assertKernelsRan(actual.queryExecution.executedPlan)
          }
        }
      }
    }
  }

  private val floatSeconds = "varka_float_seconds"

  // varka-session-lint: allow time_from_seconds' path test over its own cached fixture, and the
  // errors a declined batch raises, as the user sees them
  test("time_from_seconds over a DOUBLE and a FLOAT fuses at the edges of the day, and a value " +
      "outside it declines its batch and raises the row engine's error") {
    def raisesAlike(label: String, q: String): Unit = withClue(q) {
      val actual = varkaSpark.sql(q)
      assertFused(actual.queryExecution.executedPlan)
      val got = intercept[Exception](actual.collect())
      val want = intercept[Exception](spark.sql(q).collect())
      assert(rootCause(got).getClass === rootCause(want).getClass, label)
      assert(rootCause(got).getMessage === rootCause(want).getMessage, label)
    }
    // A DOUBLE converts to BIGINT in a kernel at a named level; the shared sessions keep the
    // unknown one.
    withBothConf(SQLConf.VARKA_EMIT_USE_AVX.key, "2") {
      withBothConf(SQLConf.TIME_TYPE_ENABLED.key, "true") {
        // Both zeros; a value that rounds to zero from below; the last microsecond of the day,
        // and a value above it that rounds to it; a half of a microsecond, which rounds up; the
        // float below 86400; and nulls.
        val rows = Seq(Row(0.0, 86399.99f), Row(-0.0, 0.25f), Row(-4.0E-7, null),
          Row(86399.999999, 0.0f), Row(86399.9999994, -0.0f), Row(0.0000005, 0.1f),
          Row(12345.6789, 1.0f), Row(null, null))
        val schema = StructType(Seq(StructField("s", DoubleType), StructField("f", FloatType)))
        for (session <- Seq(spark, varkaSpark)) {
          session.createDataFrame(spark.sparkContext.parallelize(rows, 1), schema)
            .createOrReplaceTempView(floatSeconds)
          session.catalog.cacheTable(floatSeconds)
        }
        for (ansi <- Seq(false, true)) withAnsi(ansi) {
          for (c <- Seq("s", "f")) {
            val q = s"SELECT time_from_seconds($c) AS a FROM $floatSeconds"
            withClue(s"$q, ansi $ansi") {
              val actual = varkaSpark.sql(q)
              assertFused(actual.queryExecution.executedPlan)
              checkAnswer(actual, spark.sql(q))
            }
          }
          // Each raises in every mode; a column operand, so the optimizer folds nothing. The
          // filter keeps the one row whose value the expression moves out of the day.
          for (e <- Seq("s - 5.0E-7D", "s + 86400.0D", "s + 86399.9999995D",
              "s + CAST('NaN' AS DOUBLE)", "s + CAST('Infinity' AS DOUBLE)")) {
            raisesAlike(s"ansi $ansi",
              s"SELECT time_from_seconds($e) AS a FROM $floatSeconds WHERE s = 0.0D")
          }
          raisesAlike(s"ansi $ansi",
            s"SELECT time_from_seconds(f + 86399.75F) AS a FROM $floatSeconds WHERE f = 0.25F")
        }
      }
    }
  }

  // varka-session-lint: allow the half microseconds' one path test, which reads the batch counts
  // of the cached scan
  test("time_from_seconds one ulp each side of a half microsecond is Spark's, and no batch of " +
      "them goes to the row engine (VARKA-911)") {
    val halves = "varka_half_micros"
    val day = DateTimeConstants.MICROS_PER_DAY
    def around(x: Double): Seq[Double] = Seq(Math.nextDown(x), x, Math.nextUp(x))
    // The double nearest to the half above each of these counts of microseconds: one division of
    // two exact doubles. The first counts of the day, its last ones and a walk across it.
    val counts = (0L until 200L) ++ (day - 200 until day) ++ (0L until 400L).map(_ * 215999947L)
    // Halves that a double, and a float, holds exactly: an odd count of 128ths of a second.
    val exact = for (s <- Seq(0, 1, 59, 4095, 65535, 86399); j <- 1 until 128 by 2)
      yield s + j / 128.0
    val doubles = (counts.map(k => (2.0 * k + 1.0) / 2.0E6) ++ exact).flatMap(around)
      .filter(_ < 86399.9999995) ++ Seq(Math.nextUp(-5.0E-7), -1.0E-7, -java.lang.Double.MIN_VALUE)
    val floats = exact.map(_.toFloat).flatMap(f => Seq(Math.nextDown(f), f, Math.nextUp(f)))
      .filter(_ < 86400.0f)
    // What the table can tell apart: the product rounded half up, with no look at the decimal, is
    // wrong on some of its rows.
    assert(doubles.exists { x =>
      val want = java.math.BigDecimal.valueOf(x).setScale(6, java.math.RoundingMode.HALF_UP)
      Math.floor(x * 1.0E6 + 0.5).toLong != want.unscaledValue.longValueExact
    })
    val rows = doubles.indices.map(i => Row(doubles(i), floats(i % floats.size)))
    val schema = StructType(Seq(StructField("s", DoubleType), StructField("f", FloatType)))
    withBothConf(SQLConf.VARKA_EMIT_USE_AVX.key, "2") {
      withBothConf(SQLConf.TIME_TYPE_ENABLED.key, "true") {
        for (session <- Seq(spark, varkaSpark)) {
          session.createDataFrame(spark.sparkContext.parallelize(rows, 1), schema)
            .createOrReplaceTempView(halves)
          session.catalog.cacheTable(halves)
        }
        for (ansi <- Seq(false, true); c <- Seq("s", "f")) withAnsi(ansi) {
          val q = s"SELECT $c, time_from_seconds($c) AS a FROM $halves"
          withClue(s"$q, ansi $ansi") {
            val actual = varkaSpark.sql(q)
            checkAnswer(actual, spark.sql(q))
            val plan = actual.queryExecution.executedPlan
            assertKernelsRan(plan)
            val node = collectFirst(plan) { case v if isVarkaNode(v) => v }.get
            assert(node.metrics("numFallbackBatchesDeclined").value === 0L)
          }
        }
      }
    }
  }

  // -----------------------------------------------------------------------------------------
  // What still declines, by name: the casts, and a floating value beside an
  // integral one in a kernel.
  // -----------------------------------------------------------------------------------------

  private val x1 = AttributeReference("x1", DoubleType)()
  private val x2 = AttributeReference("x2", DoubleType)()
  private val f1 = AttributeReference("f1", FloatType)()
  private val d = AttributeReference("d", DateType)()
  private val output: Seq[Attribute] = Seq(d, x1, x2, f1)

  test("EXPLAIN names why a floating cast declines, and fuses the picks, the remainder and " +
    "the sum") {
    val lines = VarkaFusionReport.lines(Seq(
      Alias(Coalesce(Seq(x1, x2)), "a")(),
      Alias(Greatest(Seq(x1, x2)), "b")(),
      Alias(org.apache.spark.sql.catalyst.expressions.Cast(f1, StringType), "c")(),
      Alias(org.apache.spark.sql.catalyst.expressions.Remainder(x1, x2), "e")(),
      Alias(org.apache.spark.sql.catalyst.expressions.Add(x1, x2), "g")()), output)
    assert(lines.size == 5, lines)
    assert(lines.head.endsWith(": fused"), lines)
    assert(lines(1).endsWith(": fused"), lines)
    assert(lines(2).contains("a cast from a floating type to string, which no floating "
      + "lowering serves"), lines)
    assert(lines(3).endsWith(": fused"), lines)
    assert(lines(4).endsWith(": fused"), lines)
  }

  test("the casts between FLOAT and DOUBLE fuse and keep a NaN's payload, both zeros and the "
      + "rounding to an infinity") {
    // The sum of two NaNs has no fixed payload (`VARKA-342.md` 0.6), so that first column is
    // compared at the row level; the conversions' columns bit for bit, in both modes.
    for (ansi <- Seq(false, true)) {
      checkFusedArith("SELECT x2 + CAST(f2 AS DOUBLE) AS b, CAST(f1 AS DOUBLE) AS a, "
        + "CAST(x1 AS FLOAT) AS c, CAST(f1 AS DOUBLE) / 2.0D AS e FROM $t", ansi)
    }
  }

  private val l = AttributeReference("l", LongType)()
  private val y = AttributeReference("y", ShortType)()

  /** Why `CAST(child AS to)` alone, over `l` and `y`, declines, or None where it fuses. */
  private def castDecline(
      child: Expression, to: DataType, options: VarkaEmitOptions): Option[String] = {
    val declines = VarkaExpressionCompiler.declines(Seq(Alias(Cast(child, to), "c")()),
      Seq(l, y), options)
    Option(declines.get(0)).map(_.toString)
  }

  test("on a planted host without AVX512DQ a bigint cast to DOUBLE fuses by its AVX2 form, and " +
      "a bigint condition as a DOUBLE or FLOAT fuses through the int lane") {
    // An AVX-512 host without DQ, which no AMD host makes the JVM report, beside one with it.
    val knights = new VarkaHostIsa.Reading("amd64",
      "avx, avx2, avx512f, avx512cd, avx512er, avx512pf", null, 512)
    val withDq = new VarkaHostIsa.Reading("amd64", "avx, avx2, avx512f, avx512dq", null, 512)
    val conf = new SQLConf
    conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, VarkaSessionEmit.USE_AVX_FROM_HOST)
    def options(host: VarkaHostIsa.Reading): VarkaEmitOptions =
      VarkaColumnarToRowExec.emitOptions(VarkaSessionEmit.of(conf, host))
    assert(options(knights).convertsFallBack())
    val positive = GreaterThan(l, Literal(0L))
    for (to <- Seq(DoubleType, FloatType)) {
      assert(castDecline(l, to, options(knights)).isEmpty, to)
      assert(castDecline(positive, to, options(knights)).isEmpty, to)
      assert(castDecline(l, to, options(withDq)).isEmpty, to)
      // The default level names no host, so it declines the cast: an AVX2 host there would run
      // L2D and L2F as the Vector API's Java loop, and the AVX2 form would slow every other.
      val unknown = castDecline(l, to, VarkaEmitOptions.DEFAULTS)
      assert(unknown.exists(_.contains("unknown emit level")), unknown)
    }
    // Beside a double literal, which goes to the long table: the projection checks its kernel
    // drives at 64 bits under the defaults' plan, which declines the conversion, and must not
    // take that refusal for an int drive.
    val withLiteral = VarkaExpressionCompiler.compile(Seq(Alias(
      Add(Cast(l, DoubleType), Literal(1.5d)), "c")()), Seq(l, y), options(withDq))
    assert(withLiteral.isPresent, "CAST(l AS DOUBLE) + 1.5D did not compile at level 3")
    // VarkaDifferentialHarnessSuite runs it at level 3 against the row engine, beside the casts.
  }

  test("an aarch64 host fuses a bigint cast to DOUBLE and to FLOAT, and no other host's level " +
      "moves") {
    // VARKA-584. aarch64's matcher lowers L2D and L2F with no feature predicate, so a session
    // asking for the host's level names level 3 there, NEON or SVE, and both casts fuse as one
    // convertShape each. Catches: an aarch64 host left at the unknown level, where both decline;
    // an aarch64 answer that asks for a feature; an unread list, which may be a JVM that is not
    // HotSpot, or another architecture moved off the unknown level; an x86 level moved; and an
    // explicit level the aarch64 host overrides.
    val conf = new SQLConf
    // The two-lane refusal is resolved from the same reading; set off, it reads no JVM lanes.
    conf.setConfString(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, "false")
    conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, VarkaSessionEmit.USE_AVX_FROM_HOST)
    def reading(arch: String, features: String, failure: String, bits: Int): VarkaHostIsa.Reading =
      new VarkaHostIsa.Reading(arch, features, failure, bits)
    val three = VarkaEmitOptions.AVX512_LEVEL
    val unknown = VarkaEmitOptions.USE_AVX_UNKNOWN
    val neon = reading("aarch64", "fp, asimd", null, 128)
    val hosts = Seq(
      neon -> three,
      reading("aarch64", "fp, asimd, sve, sve2", null, 256) -> three,
      reading("aarch64", "", "no such method", 128) -> unknown,
      reading("riscv64", "rv64, v", null, 128) -> unknown,
      reading("ppc64le", "", null, 128) -> unknown,
      reading("amd64", "", "IllegalAccessException: no export", 256) -> unknown,
      reading("amd64", "avx, avx2, fma", null, 128) -> unknown,
      reading("amd64", "avx, avx2, fma", null, 256) -> 2,
      reading("amd64", "avx2, avx512f, avx512dq", null, 512) -> three)
    // A session at the unknown level keeps the base options' level, and the option matrix's
    // useAVX configurations put a level there, so the cast is checked twice: over the defaults,
    // where the session's level alone decides, and over the base, at the level it composes to.
    def checkCasts(session: VarkaSessionEmit, clue: String): Unit = {
      val base = VarkaColumnarToRowExec.currentEmitOptions
      val options = VarkaColumnarToRowExec.emitOptions(session)
      val expected = if (session.useAVX == unknown) base.useAVX else session.useAVX
      assert(options.useAVX === expected, clue)
      val overDefaults = session.apply(VarkaEmitOptions.DEFAULTS)
      for (to <- Seq(DoubleType, FloatType); opts <- Seq(overDefaults, options)) {
        val decline = castDecline(l, to, opts)
        if (opts.useAVX == unknown) {
          assert(decline.exists(_.contains("unknown emit level")), s"$clue to $to: $decline")
        } else {
          assert(decline.isEmpty, s"$clue to $to at level ${opts.useAVX}")
        }
      }
    }
    // An unread x86 reading would write the once-per-JVM warning, which another test watches.
    val loggedBefore = VarkaSessionEmit.setUnreadableLoggedForTesting(true)
    try {
      for ((host, level) <- hosts) {
        val session = VarkaSessionEmit.of(conf, host)
        assert(session.useAVX === level, host)
        checkCasts(session, host.toString)
      }
    } finally {
      VarkaSessionEmit.setUnreadableLoggedForTesting(loggedBefore)
    }
    for (level <- Seq(unknown, 2, three)) {
      conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, level)
      val session = VarkaSessionEmit.of(conf, neon)
      assert(session.useAVX === level, s"level $level")
      checkCasts(session, s"aarch64 at level $level")
    }
  }

  // varka-session-lint: allow a path: the planner resolving a planted host's level, which no
  // harness has, to a kernel; the level-3 answers are VarkaDifferentialHarnessSuite's.
  test("on a planted aarch64 host a session at the host's level fuses CAST(l AS DOUBLE) and " +
      "CAST(l AS FLOAT), and this JVM's kernel matches the row engine bit for bit") {
    // VARKA-584 end to end: the planner resolves the planted host, as the driver of an aarch64
    // cluster would, and the kernel converts on this JVM - an x86 one in the Build, so this holds
    // the plan and level 3's bytes to Spark, while aarch64's own scvtf lowering is checked by
    // VarkaEmitterFloatingCastSuite on the Arm runner (varka-sweeps). The cells are the casts'
    // traps: the extremes, 2^53 + 2^29 + 1, which rounds to 2^53 through DOUBLE and to
    // 2^53 + 2^30 in one rounding to FLOAT, 2^53 + 1 and 2^24 + 1, the first values each type
    // cannot hold, and 4275361147, which a split-and-add form misrounds, on ids 1 to 10; then
    // 64-bit hashes, one row in 17 null.
    val view = "varka_bigint_casts"
    val cells = Seq("-9223372036854775808", "9223372036854775807", "9007199791611905",
      "-9007199791611905", "9007199254740993", "16777217", "4275361147", "4503599627370497",
      "-1", "0").map(v => s"CAST('$v' AS BIGINT)").mkString(", ")
    val table =
      s"""SELECT CASE WHEN id % 17 = 0 THEN NULL
         |            WHEN id <= 10 THEN element_at(array($cells), CAST(id AS INT))
         |            ELSE hash(id) * 4294967296L + (hash(id, 1) & 4294967295L) END AS l
         |FROM range(0, 2000, 1, 2)""".stripMargin
    val sessions = Seq(spark, varkaSpark)
    VarkaSessionEmit.setHostForTesting(new VarkaHostIsa.Reading("aarch64", "fp, asimd", null,
      128))
    try {
      for (session <- sessions) {
        session.sql(table).createOrReplaceTempView(view)
        session.catalog.cacheTable(view)
      }
      withBothConf(SQLConf.VARKA_EMIT_USE_AVX.key, VarkaSessionEmit.USE_AVX_FROM_HOST.toString) {
        val q = s"SELECT CAST(l AS DOUBLE) AS a, CAST(l AS FLOAT) AS b FROM $view"
        val actual = varkaSpark.sql(q)
        val expected = expectedSql(q, actual)
        val plan = actual.queryExecution.executedPlan
        assertFused(plan)
        checkAnswer(actual, expected)
        assert(bits(actual).sortBy(_.toString) === bits(expected).sortBy(_.toString))
        assertKernelsRan(plan)
      }
    } finally {
      VarkaSessionEmit.setHostForTesting(null)
      for (session <- sessions if session.catalog.tableExists(view)) {
        session.catalog.uncacheTable(view)
        session.catalog.dropTempView(view)
      }
    }
  }

  test("a smallint read for its validity alone fuses as a DOUBLE and as a FLOAT") {
    // The double kernel has no narrow value but a column, and a null test reads only the
    // column's validity word, a bit per row at every lane (VARKA-343.md 10, 343a5).
    val base = VarkaEmitOptions.DEFAULTS
    assert(castDecline(IsNotNull(y), DoubleType, base).isEmpty)
    assert(castDecline(IsNotNull(y), FloatType, base).isEmpty)
  }

  // The divisors are literals: the fixtures' zero divisors raise under ANSI on both sides. The
  // cast from a floating type is TRY's, since the fixtures' NaNs raise under ANSI. To BIGINT it
  // fuses at every named emit level and declines at the unknown one (VARKA-343).
  test("SELECT try_cast(f1 AS INT) fuses and answers as the row engine does") {
    // F2I fuses at every level, its NaN and its values past the int nulled (VARKA-343).
    checkFused("SELECT try_cast(f1 AS INT) AS v FROM $t")
  }

  // The divisors are literals: the fixtures' zero divisors raise under ANSI on both sides.
  Seq("x1 % 2.5D", "pmod(f1, 2.5F)").foreach { expr =>
    test(s"SELECT $expr fuses and answers as the row engine does (VARKA-346)") {
      // A non-zero literal divisor has no zero test, so no mode changes the answer; the two
      // modes of the zero test are VarkaFloatRemainderQuerySuite's.
      checkFusedArith(s"SELECT $expr AS v FROM $$t", ansi = false)
    }
  }

  test("SELECT try_cast(x1 AS BIGINT) declines at the unknown level, fuses at a named one") {
    checkAtTheSessionLevel("SELECT try_cast(x1 AS BIGINT) AS v FROM $t")
  }

  test("a choice between floating values under a date condition fuses, its condition crossed") {
    checkFused("SELECT CASE WHEN d > d2 THEN x1 ELSE x2 END AS v FROM $t")
  }

  test("beside a date conjunct, a floating one shares the kernel") {
    // The conjuncts meet across the kinds, each off the meeting lane crossed (VARKA-343 2.2.1).
    fixtures.foreach { case (fixture, _) =>
      for (q <- Seq(s"SELECT d FROM $fixture WHERE x1 IS NOT NULL AND d > d2",
          s"SELECT d FROM $fixture WHERE d < d2 AND x1 < 1.5D",
          s"SELECT d FROM $fixture WHERE f1 = f2 AND d <= d2",
          // A FLOAT and a DOUBLE conjunct meet at the double lane.
          s"SELECT d FROM $fixture WHERE x1 > 0.0D AND f1 < 1.5F")) {
        val actual = varkaSpark.sql(q)
        withClue(q) {
          // No row filter above the Varka node: the kernel takes both conjuncts.
          val plan = actual.queryExecution.executedPlan
          assertFused(plan)
          assert(collect(plan) { case f: FilterExec => f }.isEmpty, plan.treeString)
          checkAnswer(actual, expectedSql(q, actual))
        }
      }
    }
  }

  test("Spark's cache still prunes a batch of NaN from a filter NaN passes (SPARK-58482), the " +
      "behaviour the floating suites turn the cache's pruning off for") {
    // The batch statistics leave NaN out, so a batch whose only value is NaN records an empty
    // range and `NOT (x < 1.5D)`, which Spark answers true on NaN, prunes it. The workarounds in
    // this suite, VarkaSparkDifferential and VarkaCoverageDifferentialSuite read the rows with
    // the pruning off. If Spark fixes the statistics this test fails, and they retire with it.
    val nan = spark.range(1).selectExpr("CAST('NaN' AS DOUBLE) AS x")
    nan.cache()
    try {
      assert(nan.count() == 1)
      def passing(prune: Boolean): Long =
        withBothConf(SQLConf.IN_MEMORY_PARTITION_PRUNING.key, prune.toString) {
          nan.where("NOT (x < 1.5D)").count()
        }
      assert(passing(prune = false) == 1, "the NaN row does not pass the filter at all")
      assert(passing(prune = true) == 0, "SPARK-58482 looks fixed: the cache no longer prunes " +
        "the NaN batch, so the pruning-off workarounds can be retired")
    } finally {
      nan.unpersist()
    }
  }
}
