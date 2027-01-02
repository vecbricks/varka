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

import org.apache.arrow.vector.{BaseFixedWidthVector, DateDayVector, TimeStampMicroTZVector,
  VectorSchemaRoot}
import org.apache.arrow.vector.util.TransferPair

import org.apache.spark.TaskContext
import org.apache.spark.rdd.RDD
import org.apache.spark.sql.QueryTest
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.expressions.{AttributeReference, GenericInternalRow}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaMemoryViolation, VarkaTestWatchdog}
import org.apache.spark.sql.columnar.CachedBatch
import org.apache.spark.sql.execution.columnar.{ArrowCachedBatch, ArrowCachedBatchSerializer}
import org.apache.spark.sql.execution.varka.{VarkaColumnRange, VarkaRangedArrowColumnVector}
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.test.SharedSparkSession
import org.apache.spark.sql.types._
import org.apache.spark.sql.util.ArrowUtils
import org.apache.spark.sql.vectorized.{ArrowColumnVector, ColumnarBatch, ColumnVector}
import org.apache.spark.storage.StorageLevel

/**
 * One column of one batch the scan of the Arrow cache handed out: what the vector claims about
 * its range, and the range of its live rows read one at a time. The live fields are 0 for a
 * column that is neither a timestamp nor a date.
 */
private case class ColumnRangeSeen(
    ranged: Boolean,
    plain: Boolean,
    least: Long,
    greatest: Long,
    live: Int,
    liveLeast: Long,
    liveGreatest: Long)

private object VarkaCachedRangeSuite {

  def see(column: ColumnVector, rows: Int): ColumnRangeSeen = {
    val (ranged, least, greatest) = column match {
      case r: VarkaRangedArrowColumnVector => (true, r.least(), r.greatest())
      case _ => (false, 0L, 0L)
    }
    var live = 0
    var liveLeast = 0L
    var liveGreatest = 0L
    val days = column.dataType == DateType
    if (days || column.dataType == TimestampType || column.dataType == TimestampNTZType) {
      var i = 0
      while (i < rows) {
        if (!column.isNullAt(i)) {
          val value = if (days) column.getInt(i).toLong else column.getLong(i)
          liveLeast = if (live == 0) value else math.min(liveLeast, value)
          liveGreatest = if (live == 0) value else math.max(liveGreatest, value)
          live += 1
        }
        i += 1
      }
    }
    ColumnRangeSeen(ranged, column.getClass == classOf[ArrowColumnVector], least, greatest, live,
      liveLeast, liveGreatest)
  }
}

/**
 * The range the Arrow cache's scan attaches to a timestamp or date column vector, and its reader.
 * A range may be wider than the rows of its vector but never narrower, so each check of the scan
 * reads the rows back and compares them with what the vector claims.
 */
class VarkaCachedRangeSuite extends QueryTest with SharedSparkSession with VarkaTestWatchdog {

  private val serializer = new ArrowCachedBatchSerializer

  private def attr(name: String, dataType: DataType) =
    AttributeReference(name, dataType, nullable = true)()

  private val tsColumn = Seq(attr("ts", TimestampType))

  private def conf(settings: (String, String)*): SQLConf = {
    val conf = spark.sessionState.conf.clone()
    conf.setConfString(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH.key, "10")
    conf.setConfString(SQLConf.VARKA_CACHED_RANGE_ENABLED.key, "true")
    settings.foreach { case (key, value) => conf.setConfString(key, value) }
    conf
  }

  /** Each row's values, null for a null, written into the cache from rows, in one partition. */
  private def writtenFromRows(
      attrs: Seq[AttributeReference],
      rows: Seq[Seq[Any]],
      conf: SQLConf): RDD[CachedBatch] = {
    val input = spark.sparkContext.parallelize(
      rows.map(values => new GenericInternalRow(values.toArray): InternalRow), 1)
    serializer.convertInternalRowToCachedBatch(input, attrs, StorageLevel.MEMORY_ONLY, conf)
  }

  /**
   * Batches of one column, a timestamp or a date, written into the cache from columnar input. The
   * batches are slices of one parent vector, and a null row keeps its type's least value in its
   * storage.
   */
  private def writtenFromColumns(
      batches: Seq[Seq[Option[Long]]],
      conf: SQLConf,
      attrs: Seq[AttributeReference] = tsColumn): RDD[CachedBatch] = {
    val zone = conf.sessionLocalTimeZone
    val input = spark.sparkContext.parallelize(Seq(0), 1).mapPartitions { _ =>
      val allocator = ArrowUtils.rootAllocator.newChildAllocator(
        "cached-range-input", 0, Long.MaxValue)
      val schema = StructType(attrs.map(a => StructField(a.name, a.dataType)))
      val root = VectorSchemaRoot.create(
        ArrowUtils.toArrowSchema(schema, zone, false, false, losslessInternalTypes = true),
        allocator)
      val parent = root.getVector(0).asInstanceOf[BaseFixedWidthVector]
      def set(i: Int, value: Option[Long]): Unit = parent match {
        case dates: DateDayVector => dates.set(i, value.map(_.toInt).getOrElse(Int.MinValue))
        case times: TimeStampMicroTZVector => times.set(i, value.getOrElse(Long.MinValue))
      }
      val values = batches.flatten
      parent.allocateNew(values.length)
      values.zipWithIndex.foreach {
        case (value, i) =>
          set(i, value)
          if (value.isEmpty) parent.setNull(i)
      }
      parent.setValueCount(values.length)
      val starts = batches.scanLeft(0)(_ + _.length)
      val slices = batches.indices.map { b =>
        val pair: TransferPair = parent.getTransferPair(allocator)
        pair.splitAndTransfer(starts(b), batches(b).length)
        val column: ColumnVector = new ArrowColumnVector(pair.getTo)
        new ColumnarBatch(Array(column), batches(b).length)
      }
      root.close()
      Option(TaskContext.get()).foreach(
        _.addTaskCompletionListener[Unit](_ => allocator.close()))
      slices.iterator
    }
    serializer.convertColumnarBatchToCachedBatch(input, attrs, StorageLevel.MEMORY_ONLY, conf)
  }

  /** Every batch the scan hands out, one entry a selected column. */
  private def scanned(
      cached: RDD[CachedBatch],
      cacheAttrs: Seq[AttributeReference],
      conf: SQLConf,
      selected: Option[Seq[AttributeReference]] = None): Seq[Seq[ColumnRangeSeen]] = {
    serializer.convertCachedBatchToColumnarBatch(
      cached, cacheAttrs, selected.getOrElse(cacheAttrs), conf).mapPartitions { batches =>
      batches.map { batch =>
        (0 until batch.numCols()).map { i =>
          VarkaCachedRangeSuite.see(batch.column(i), batch.numRows())
        }
      }
    }.collect().toSeq
  }

  /** The vector claims the range of its live rows, and no live row is left outside it. */
  private def assertRange(seen: ColumnRangeSeen): Unit = {
    assert(seen.ranged, seen)
    assert(seen.live > 0, seen)
    assert(seen.least <= seen.liveLeast && seen.greatest >= seen.liveGreatest,
      s"a live row lies outside the claimed range: $seen")
    assert(seen.least == seen.liveLeast && seen.greatest == seen.liveGreatest,
      s"the claimed range is wider than the rows the cache was written from: $seen")
  }

  /** 95 values in no order, both signs, each seventh null: ten batches of ten. */
  private val shuffled: Seq[Seq[Any]] = (0 until 95).map { i =>
    Seq[Any](if (i % 7 == 6) null else ((i * 37L) % 95L - 40L) * 1000000L)
  }

  test("a column written from rows carries each batch's own range") {
    val c = conf()
    val batches = scanned(writtenFromRows(tsColumn, shuffled, c), tsColumn, c)
    assert(batches.length === 10)
    batches.foreach(batch => assertRange(batch.head))
  }

  test("a column written from columnar batches carries each batch's own range") {
    val c = conf()
    val input = Seq(
      Seq(Some(10L), None, Some(30L), Some(20L)),
      Seq(None, Some(-500L), Some(-100L)),
      Seq(Some(1000L)))
    val batches = scanned(writtenFromColumns(input, c), tsColumn, c)
    assert(batches.map(b => (b.head.least, b.head.greatest)) ===
      Seq((10L, 30L), (-500L, -100L), (1000L, 1000L)))
    batches.foreach(batch => assertRange(batch.head))
  }

  test("a batch with no live row carries no range, from either writer") {
    val c = conf()
    val fromRows = writtenFromRows(tsColumn, Seq.fill(5)(Seq[Any](null)), c)
    val fromColumns = writtenFromColumns(Seq(Seq.fill(5)(None)), c)
    Seq(fromRows, fromColumns).foreach { cached =>
      val batches = scanned(cached, tsColumn, c)
      assert(batches.nonEmpty)
      batches.foreach(batch => assert(batch.head.plain, batch))
    }
  }

  test("an empty batch is plain, and the batch after it keeps its own range") {
    val c = conf()
    val input = Seq(Seq(Some(10L), Some(20L)), Seq.empty[Option[Long]], Seq(Some(-7L), Some(-3L)))
    val batches = scanned(writtenFromColumns(input, c), tsColumn, c)
    assert(batches.length === 3)
    assert(batches(1).head.plain, batches(1))
    Seq(0, 2).foreach(i => assertRange(batches(i).head))
    assert((batches(2).head.least, batches(2).head.greatest) === ((-7L, -3L)))
  }

  test("the range follows its column through a selection, and only timestamps and dates have one") {
    val attrs = Seq(attr("i", IntegerType), attr("d", DateType), attr("x", DoubleType),
      attr("ts", TimestampType), attr("l", LongType), attr("n", TimestampNTZType))
    val doubles = Seq(Double.NaN, -0.0d, 0.0d, Double.PositiveInfinity, -1.0d)
    val rows = (0 until 25).map { i =>
      Seq[Any](i, i + 100, doubles(i % doubles.length), 1000L + i, 2000L + i,
        if (i % 4 == 3) null else -3000L - i)
    }
    val c = conf()
    val cached = writtenFromRows(attrs, rows, c)
    val reversed = scanned(cached, attrs, c, Some(Seq(attrs(5), attrs(3), attrs(1))))
    assert(reversed.length === 3)
    reversed.foreach(_.foreach(assertRange))
    scanned(cached, attrs, c, Some(Seq(attrs(2), attrs(0), attrs(4))))
      .foreach(_.foreach(column => assert(column.plain, column)))
    val all = scanned(cached, attrs, c)
    all.foreach { batch =>
      assert(batch.map(_.ranged) === Seq(false, true, false, true, false, true))
      Seq(1, 3, 5).foreach(i => assertRange(batch(i)))
    }
  }

  test("a DATE column carries each batch's own range, from either writer") {
    val c = conf()
    val dates = Seq(attr("d", DateType))
    val input = Seq(
      Seq(Some(10L), None, Some(-30L), Some(20L)),
      Seq(None, None),
      // Both ends of an int, which a bound read as a long or narrowed would not give.
      Seq(Some(Int.MaxValue.toLong), None, Some(Int.MinValue.toLong)))
    val fromColumns = scanned(writtenFromColumns(input, c, dates), dates, c).map(_.head)
    // The writer of rows cuts its batches by count, so each batch of the input is cached alone.
    val fromRows = input.flatMap { batch =>
      val rows = batch.map(day => Seq[Any](day.map(d => Int.box(d.toInt)).orNull))
      scanned(writtenFromRows(dates, rows, c), dates, c).map(_.head)
    }
    for (seen <- Seq(fromColumns, fromRows)) {
      assert(seen.map(_.plain) === Seq(false, true, false))
      Seq(0, 2).foreach(i => assertRange(seen(i)))
      assert((seen(0).least, seen(0).greatest) === ((-30L, 20L)))
      assert((seen(2).least, seen(2).greatest) ===
        ((Int.MinValue.toLong, Int.MaxValue.toLong)))
    }
  }

  test("with prefetch each batch carries its own range") {
    val c = conf(SQLConf.ARROW_CACHE_PREFETCH_ENABLED.key -> "true")
    val attrs = Seq(attr("ts", TimestampType), attr("n", TimestampNTZType))
    // Disjoint ranges from batch to batch, so another batch's statistics cannot pass.
    val rows = (0 until 50).map(i => Seq[Any]((i / 10) * 1000L + i % 10, -(i / 10) * 1000L - i))
    val batches = scanned(writtenFromRows(attrs, rows, c), attrs, c)
    assert(batches.length === 5)
    batches.foreach(_.foreach(assertRange))
  }

  test("with the conf off the scan hands plain vectors") {
    val off = conf(SQLConf.VARKA_CACHED_RANGE_ENABLED.key -> "false")
    scanned(writtenFromRows(tsColumn, shuffled, off), tsColumn, off)
      .foreach(batch => assert(batch.head.plain, batch))
  }

  test("the ends of a long are a range") {
    val c = conf()
    val rows = Seq(Seq[Any](Long.MaxValue), Seq[Any](null), Seq[Any](Long.MinValue))
    val both = scanned(writtenFromRows(tsColumn, rows, c), tsColumn, c)
    both.foreach(batch => assertRange(batch.head))
    assert(both.head.head.least === Long.MinValue)
    assert(both.head.head.greatest === Long.MaxValue)
    val top = scanned(writtenFromRows(tsColumn, rows.take(2), c), tsColumn, c)
    assert((top.head.head.least, top.head.head.greatest) === ((Long.MaxValue, Long.MaxValue)))
  }

  test("the range survives a cached batch stored on disk") {
    val c = conf()
    val cached = writtenFromRows(tsColumn, shuffled, c).persist(StorageLevel.DISK_ONLY)
    try {
      cached.count()
      val batches = scanned(cached, tsColumn, c)
      assert(batches.length === 10)
      batches.foreach(batch => assertRange(batch.head))
    } finally {
      cached.unpersist()
    }
  }

  test("a cached batch without statistics is scanned with plain vectors") {
    val c = conf()
    val bare: RDD[CachedBatch] = writtenFromRows(tsColumn, shuffled, c).map {
      case batch: ArrowCachedBatch => batch.copy(stats = null)
      case other => throw new IllegalStateException(s"not an Arrow cached batch: $other")
    }
    val batches = scanned(bare, tsColumn, c)
    assert(batches.length === 10)
    batches.foreach { batch =>
      assert(batch.head.plain, batch)
      assert(batch.head.live > 0, batch)
    }
  }

  private def withVector(length: Int)(body: TimeStampMicroTZVector => Unit): Unit = {
    val allocator = ArrowUtils.rootAllocator.newChildAllocator(
      "cached-range-suite", 0, Long.MaxValue)
    try {
      val vector = new TimeStampMicroTZVector("ts", allocator, "UTC")
      try {
        vector.allocateNew(length)
        (0 until length).foreach(i => vector.set(i, i + 1L))
        vector.setValueCount(length)
        body(vector)
      } finally {
        vector.close()
      }
    } finally {
      allocator.close()
    }
  }

  /** A statistics row of one or two columns, each five fields. */
  private def stats(values: Any*): InternalRow = new GenericInternalRow(values.toArray)

  test("a statistics row that gives no range for the vector's rows makes a plain vector") {
    withVector(4) { vector =>
      def column(row: InternalRow, ordinal: Int = 0): ArrowColumnVector =
        VarkaRangedArrowColumnVector.of(vector, row, ordinal)

      def isPlain(row: InternalRow, ordinal: Int = 0): Unit =
        assert(column(row, ordinal).getClass === classOf[ArrowColumnVector], s"$row")

      isPlain(null)
      isPlain(stats(1L, 4L, 0))
      isPlain(stats(1L, 4L, 0, 4, 32L), ordinal = 1)
      isPlain(stats(null, 4L, 0, 4, 32L))
      isPlain(stats(1L, null, 0, 4, 32L))
      isPlain(stats(1L, 4L, 0, null, 32L))
      // Statistics of fewer rows than the vector holds bound only those.
      isPlain(stats(1L, 3L, 0, 3, 32L))
      isPlain(stats(Long.MaxValue, Long.MinValue, 4, 4, 32L))
      column(stats(2L, 2L, 0, 4, 32L)) match {
        case r: VarkaRangedArrowColumnVector => assert((r.least(), r.greatest()) === ((2L, 2L)))
        case other => fail(s"equal bounds are a range: $other")
      }
      column(stats(0L, 0L, 0, 4, 0L, 1L, 4L, 0, 4, 32L), ordinal = 1) match {
        case r: VarkaRangedArrowColumnVector => assert((r.least(), r.greatest()) === ((1L, 4L)))
        case other => fail(s"the second column's fields: $other")
      }
    }
  }

  test("a ranged vector refuses least above greatest") {
    withVector(1) { vector =>
      val e = intercept[IllegalArgumentException] {
        new VarkaRangedArrowColumnVector(vector, 7L, 6L)
      }
      assert(e.getMessage.contains("7") && e.getMessage.contains("6"), e.getMessage)
    }
  }

  test("the range check refuses a range one too narrow at either end") {
    withVector(4) { vector =>
      def seen(least: Long, greatest: Long): ColumnRangeSeen = VarkaCachedRangeSuite.see(
        new VarkaRangedArrowColumnVector(vector, least, greatest), 4)

      assertRange(seen(1L, 4L))
      Seq(seen(2L, 4L), seen(1L, 3L)).foreach { narrow =>
        val e = intercept[org.scalatest.exceptions.TestFailedException](assertRange(narrow))
        assert(e.getMessage.contains("outside the claimed range"), e.getMessage)
      }
    }
  }

  /** What the reader answers for `column`, and how many ranges and passes it counted. */
  private case class Read(live: Boolean, least: Long, greatest: Long, carried: Long, passes: Long)

  private def read(
      column: ArrowColumnVector,
      check: Boolean,
      length: Option[Int] = None): Read = {
    val vector = column.getValueVector.asInstanceOf[BaseFixedWidthVector]
    val out = Array(-1L, -1L)
    val (carried, passes) = (VarkaColumnRange.fromStatistics(), VarkaColumnRange.passes())
    val live = VarkaColumnRange.of(column, !vector.isInstanceOf[DateDayVector],
      vector.getDataBuffer.memoryAddress(),
      vector.getValidityBuffer.memoryAddress(), vector.getNullCount,
      length.getOrElse(vector.getValueCount), out, check)
    Read(live, out(0), out(1), VarkaColumnRange.fromStatistics() - carried,
      VarkaColumnRange.passes() - passes)
  }

  test("a ranged column answers from its range and reads no row, and a plain one by the pass") {
    withVector(4) { vector =>
      // A range that is not the rows' own, so the answer says which source it came from.
      val ranged = new VarkaRangedArrowColumnVector(vector, 5L, 9L)
      assert(read(ranged, check = false) === Read(true, 5L, 9L, carried = 1, passes = 0))
      for (check <- Seq(false, true)) {
        assert(read(new ArrowColumnVector(vector), check) ===
          Read(true, 1L, 4L, carried = 0, passes = 1))
      }
    }
  }

  test("a DATE column is read as ints, from its range or by the pass, and the check holds it") {
    val allocator = ArrowUtils.rootAllocator.newChildAllocator(
      "cached-range-suite", 0, Long.MaxValue)
    try {
      val vector = new DateDayVector("d", allocator)
      try {
        vector.allocateNew(4)
        Seq(-3, 1, 4, 2).zipWithIndex.foreach { case (day, i) => vector.set(i, day) }
        vector.setValueCount(4)
        for (check <- Seq(false, true)) {
          assert(read(new ArrowColumnVector(vector), check) ===
            Read(true, -3L, 4L, carried = 0, passes = 1))
          assert(read(new VarkaRangedArrowColumnVector(vector, -5L, 9L), check) ===
            Read(true, -5L, 9L, carried = 1, passes = 0))
        }
        for ((least, greatest) <- Seq((-2L, 4L), (-3L, 3L))) {
          val e = intercept[VarkaMemoryViolation] {
            read(new VarkaRangedArrowColumnVector(vector, least, greatest), check = true)
          }
          assert(e.getMessage.contains("[-3, 4]"), e.getMessage)
        }
      } finally {
        vector.close()
      }
    } finally {
      allocator.close()
    }
  }

  test("no live row is no range, whatever the vector carries") {
    withVector(4) { vector =>
      val none = Read(false, Long.MaxValue, Long.MinValue, carried = 0, passes = 0)
      val ranged = new VarkaRangedArrowColumnVector(vector, 1L, 4L)
      assert(read(ranged, check = false, length = Some(0)) === none)
      (0 until 4).foreach(i => vector.setNull(i))
      for (check <- Seq(false, true)) assert(read(ranged, check) === none)
    }
  }

  test("the check passes a range that holds every live row, a null row's storage left out") {
    withVector(4) { vector =>
      vector.set(0, Long.MinValue)
      vector.setNull(0)
      for ((least, greatest) <- Seq((2L, 4L), (0L, 4L), (2L, 9L))) {
        val ranged = new VarkaRangedArrowColumnVector(vector, least, greatest)
        assert(read(ranged, check = true) === Read(true, least, greatest, carried = 1, passes = 0))
      }
    }
  }

  test("the check fails a range too narrow by one at either end, with an error no fallback " +
      "catches") {
    withVector(4) { vector =>
      for ((least, greatest) <- Seq((2L, 4L), (1L, 3L))) {
        val e = intercept[VarkaMemoryViolation] {
          read(new VarkaRangedArrowColumnVector(vector, least, greatest), check = true)
        }
        assert(e.getMessage.contains(s"[$least, $greatest]"), e.getMessage)
        assert(e.getMessage.contains("[1, 4]"), e.getMessage)
      }
    }
  }
}
