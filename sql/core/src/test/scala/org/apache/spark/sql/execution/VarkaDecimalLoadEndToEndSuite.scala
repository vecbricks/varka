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

import org.apache.arrow.vector.{DateDayVector, DecimalVector}
import org.apache.arrow.vector.types.pojo.{ArrowType, Field, FieldType}

import org.apache.spark.{Partition, SparkThrowable, TaskContext}
import org.apache.spark.rdd.RDD
import org.apache.spark.sql.QueryTest
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.expressions.{Alias, Attribute, AttributeReference, DateAdd,
  LessThan, Literal, NamedExpression}
import org.apache.spark.sql.types.{DateType, Decimal, DecimalType}
import org.apache.spark.sql.util.ArrowUtils
import org.apache.spark.sql.vectorized.{ArrowColumnVector, ColumnarBatch}

/**
 * The decimal load end to end (`VARKA-347.md` 3 item 2): a columnar child that is not the Arrow
 * cache hands a `DECIMAL(9, 2)` column's batch to a projection of `d < 5.00`, Varka off and on.
 * Vanilla's plan reads each value through `ArrowColumnVector`'s accessor, which raises
 * `NUMERIC_VALUE_OUT_OF_RANGE` on a valid slot outside the precision or with a wrong high word;
 * the kernel declines such a batch, and the row path it falls back to answers as vanilla does.
 * Spark's own writers never write such a slot, so the batch is written here slot by slot.
 *
 * A field the kernel must not read - one declared 64 bits wide, as another writer may, or at a
 * scale other than the Spark type's - is refused by `VarkaLaneArrow.decimalFieldMatches` and
 * answered by the row path. A `Decimal256Vector` never reaches a columnar batch:
 * `ArrowColumnVector` refuses one when it is built.
 *
 * This suite's sessions leave `spark.sql.codegen.varka.declineTwoLaneConditions` false
 * (`VarkaSharedSessions`), so the decimal readers do not decline here, on a two-lane x86 host
 * either, and the kernel serves the batch: the suite checks the kernel's answers beside
 * vanilla's.
 */
class VarkaDecimalLoadEndToEndSuite extends QueryTest with VarkaSharedSessions {
  import VarkaDecimalLoadEndToEndSuite._

  private val Rows = 37
  private val Precision = 9
  private val Scale = 2

  /** That the kernel served the batch: the suite's sessions leave the refusal off. */
  private def assertServed(batches: Long, clue: String): Unit =
    assert(batches > 0, s"$clue: the kernel served no batch")

  private def slotOf(unscaled: Long): Slot = Slot(unscaled, unscaled >> 63)

  /** In-precision values on every row, both signs, with every third row null when `nulls`. */
  private def column(nulls: Boolean): Seq[Option[Slot]] = (0 until Rows).map { i =>
    if (nulls && i % 3 == 1) None else Some(slotOf((i * 7919L) % 999999999L - 499999999L))
  }

  private def answer(node: => SparkPlan): String =
    try {
      val plan = node
      val first = plan.output.head.dataType
      plan.executeCollect().map(r => if (r.isNullAt(0)) "null" else r.get(0, first).toString)
        .mkString(",")
    } catch {
      case e: Exception =>
        Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null).collectFirst {
          case t: SparkThrowable if t.getCondition != null => t.getCondition
        }.getOrElse(throw e)
    }

  private val lessThan =
    Seq(Alias(LessThan(DecimalAttr, Literal(Decimal(500L, Precision, Scale), DecimalAttr.dataType)),
      "r")())

  /**
   * Vanilla's answer and Varka's over `child`, and the batches Varka's kernel served, which a
   * task that raises does not report.
   */
  private def bothAnswers(
      newChild: => DecimalBatchPlan,
      projectList: Seq[NamedExpression] = lessThan): (String, String, Long) = {
    // A plan node takes its session when it is built, so each session builds its own child.
    val vanilla = spark.withActive(answer(CollapseCodegenStages().apply(
      ProjectExec(projectList, ColumnarToRowExec(newChild)))))
    val node = varkaSpark.withActive(VarkaColumnarToRowExec(projectList, newChild))
    val varka = varkaSpark.withActive(answer(node))
    (vanilla, varka, node.metrics("numVarkaBatches").value)
  }

  test("a well-formed column is fused and answers as vanilla does, with nulls and without") {
    for (nulls <- Seq(false, true)) {
      val (vanilla, varka, batches) = bothAnswers(DecimalBatchPlan(column(nulls), 128, Scale))
      assert(varka === vanilla, s"nulls = $nulls")
      assertServed(batches, s"nulls = $nulls")
    }
  }

  test("a valid slot outside the precision or with a wrong high word raises as vanilla's read " +
      "does, and the same slot under a null is never read") {
    val bad = Seq(slotOf(1000000000L), slotOf(-1000000000L), Slot(-5L, 0L), Slot(5L, -1L),
      Slot(5L, 1L))
    for (slot <- bad; row <- Seq(0, Rows / 2, Rows - 1)) {
      val planted = column(nulls = false).updated(row, Some(slot))
      val (vanilla, varka, _) = bothAnswers(DecimalBatchPlan(planted, 128, Scale))
      // Spark names the condition with a sub-class (`.WITH_ROUND_ATTEMPT`); Varka's must equal it.
      assert(vanilla.startsWith("NUMERIC_VALUE_OUT_OF_RANGE"), s"$slot at row $row: $vanilla")
      assert(varka === vanilla, s"$slot at row $row")
      // Under a null the slot's bytes stay, and neither reader reads them.
      val (vanillaNull, varkaNull, batches) =
        bothAnswers(DecimalBatchPlan(planted, 128, Scale, nullRows = Set(row)))
      assert(varkaNull === vanillaNull, s"$slot under a null at row $row")
      assertServed(batches, s"$slot under a null at row $row")
    }
  }

  test("a plain decimal beside a computed date: a bad slot raises as vanilla's read does") {
    val entries = Seq(DecimalAttr, Alias(DateAdd(DateAttr, Literal(3)), "v2")())
    val good = column(nulls = true)
    val (vanilla, varka, batches) = bothAnswers(DecimalBatchPlan(good, 128, Scale), entries)
    assert(varka === vanilla)
    assertServed(batches, "the date's kernel")
    for (slot <- Seq(slotOf(1000000000L), Slot(5L, 1L))) {
      val planted = good.updated(0, Some(slot))
      val (vanillaBad, varkaBad, _) = bothAnswers(DecimalBatchPlan(planted, 128, Scale), entries)
      assert(vanillaBad.startsWith("NUMERIC_VALUE_OUT_OF_RANGE"), s"$slot: $vanillaBad")
      assert(varkaBad === vanillaBad, s"$slot")
    }
  }

  test("a field declared 64 bits wide or at another scale is not read by the kernel, and the " +
      "row path answers as vanilla does") {
    // Small values, so that the read at scale 1 rescaled to scale 2 fits and vanilla answers.
    val small = column(nulls = true).map(_.map(s => slotOf(s.lo % 1000000L)))
    for ((bitWidth, fieldScale) <- Seq((64, Scale), (128, Scale - 1))) {
      val (vanilla, varka, batches) =
        bothAnswers(DecimalBatchPlan(small, bitWidth, fieldScale))
      assert(varka === vanilla, s"Decimal($Precision, $fieldScale, $bitWidth)")
      assert(batches === 0, s"Decimal($Precision, $fieldScale, $bitWidth): the kernel read it")
    }
  }
}

private object VarkaDecimalLoadEndToEndSuite {

  /** The decimal every plan node of the suite outputs, so both sessions' plans share it. */
  val DecimalAttr: AttributeReference = AttributeReference("d", DecimalType(9, 2))()

  /** A date beside it, the row's number, which a kernel can read where the decimal is plain. */
  val DateAttr: AttributeReference = AttributeReference("day", DateType)()

  /** One slot as Arrow holds it: the low word, then the high word. */
  case class Slot(lo: Long, hi: Long)

  /**
   * A columnar leaf that is not the Arrow cache: one batch of a `DECIMAL(9, 2)` column and a date.
   * The decimal's Arrow field is `Decimal(9, fieldScale, bitWidth)`, its slots written word by
   * word, a `None` row null with zero bytes and a row of `nullRows` null over the slot it holds.
   */
  case class DecimalBatchPlan(
      slots: Seq[Option[Slot]],
      bitWidth: Int,
      fieldScale: Int,
      nullRows: Set[Int] = Set.empty) extends LeafExecNode {
    override val output: Seq[Attribute] = Seq(DecimalAttr, DateAttr)
    override def supportsColumnar: Boolean = true
    override protected def doExecute(): RDD[InternalRow] =
      throw new UnsupportedOperationException("columnar only")
    override protected def doExecuteColumnar(): RDD[ColumnarBatch] = {
      val rows = slots
      val (width, scale, nulls) = (bitWidth, fieldScale, nullRows)
      new RDD[ColumnarBatch](sparkContext, Nil) {
        override protected def getPartitions: Array[Partition] =
          Array(new Partition { override def index: Int = 0 })
        override def compute(split: Partition, context: TaskContext): Iterator[ColumnarBatch] = {
          val allocator =
            ArrowUtils.rootAllocator.newChildAllocator("varka-347-e2e", 0, Long.MaxValue)
          val vector = new DecimalVector(new Field("d",
            FieldType.nullable(new ArrowType.Decimal(9, scale, width)), null), allocator)
          vector.allocateNew(rows.length)
          rows.zipWithIndex.foreach {
            case (Some(Slot(lo, hi)), i) =>
              vector.getDataBuffer.setLong(i * 16L, lo)
              vector.getDataBuffer.setLong(i * 16L + 8, hi)
              if (nulls(i)) vector.setNull(i) else vector.setIndexDefined(i)
            case (None, i) => vector.setNull(i)
          }
          vector.setValueCount(rows.length)
          val days = new DateDayVector("day", allocator)
          days.allocateNew(rows.length)
          rows.indices.foreach(i => days.set(i, i))
          days.setValueCount(rows.length)
          val batch = new ColumnarBatch(
            Array(new ArrowColumnVector(vector), new ArrowColumnVector(days)), rows.length)
          context.addTaskCompletionListener[Unit] { _ =>
            batch.close()
            allocator.close()
          }
          Iterator.single(batch)
        }
      }
    }
  }
}
