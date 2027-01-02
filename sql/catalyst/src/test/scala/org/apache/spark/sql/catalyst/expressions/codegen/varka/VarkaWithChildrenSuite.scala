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

package org.apache.spark.sql.catalyst.expressions.codegen.varka

import scala.jdk.CollectionConverters._

import org.apache.spark.SparkFunSuite
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.{
  BoolOutput, CondValue}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Year
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.{
  And, BoolColumn, BoolCompare, BoolNullSafeEq, Compare, CondConst, CondIf, IsNotNull, IsNull,
  NullSafeEqual}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.{
  ConvertLane, GuardedRange, NarrowLane, ReinterpretLane, WidenLane}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.{
  ClockField, IntDivide, PairRemainder}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.{
  CanonicalBits, HashStep}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIrGrammar._
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.{
  ColumnRef, DecimalColumn, LiteralSlot}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.{
  Fma, MathBinary, MathFinish, MathUnary}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.CanonicalFloat
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR._
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.{
  Resolve, ToInstant, ToInstantKept, ToLocal}

/**
 * `VarkaVectorIR.withChildren` is the inverse of `childrenOf` (VARKA-277): rebuilding a node over
 * its own children gives the node back, for every node type any grammar can draw - the narrow
 * conversion draw included, whose target-carrying conversions a one-argument rebuild would
 * silently change (VARKA-329), and the nulling draw, whose guards a three-argument rebuild would
 * make failing ones (VARKA-481) - and a replacement that does not type is refused by the
 * constructor and not accepted silently.
 */
class VarkaWithChildrenSuite extends SparkFunSuite {

  private def nodes(root: VarkaVectorIR): Seq[VarkaVectorIR] =
    root +: VarkaVectorIR.childrenOf(root).toSeq.flatMap(nodes)

  test("rebuilding a node over its own children gives the node, for every drawn node type") {
    val seen = scala.collection.mutable.Set.empty[String]
    for (k <- 0 until 4000) {
      val int = drawShape(shapeRandom(FUZZ_SEED, k))
      val long = drawLongShape(shapeRandom(LONG_FUZZ_SEED, k))
      val mixed = drawMixedShape(shapeRandom(MIXED_FUZZ_SEED, k))
      val narrow = drawNarrowShape(shapeRandom(NARROW_FUZZ_SEED, k))
      val nulling = drawNullingShape(shapeRandom(NULLING_FUZZ_SEED, k))
      val nullingLong = drawNullingLongShape(shapeRandom(NULLING_FUZZ_SEED, k))
      val decimal = drawDecimalShape(shapeRandom(DECIMAL_FUZZ_SEED, k))
      val wide = drawWideProductShape(shapeRandom(WIDE_PRODUCT_FUZZ_SEED, k))
      val scaleDown = drawScaleDownShape(shapeRandom(SCALE_DOWN_FUZZ_SEED, k))
      val zone = drawZoneShape(shapeRandom(ZONE_FUZZ_SEED, k))
      val drawn = int.roots.asScala ++ long.roots.asScala ++ mixed.roots.asScala ++
        narrow.roots.asScala ++ nulling.roots.asScala ++ nullingLong.roots.asScala ++
        decimal.roots.asScala ++ wide.roots.asScala ++ scaleDown.roots.asScala ++
        zone.roots.asScala
      for (root <- drawn; node <- nodes(root)) {
        val rebuilt = VarkaVectorIR.withChildren(node, VarkaVectorIR.childrenOf(node): _*)
        assert(rebuilt == node, s"${VarkaVectorIR.canonical(node)} rebuilt as " +
          VarkaVectorIR.canonical(rebuilt))
        seen += node.getClass.getSimpleName
      }
    }
    val permitted = classOf[VarkaVectorIR].getPermittedSubclasses.toSeq.flatMap { c =>
      Option(c.getPermittedSubclasses).map(_.toSeq).getOrElse(Seq(c))
    }.filter(_.isRecord).map(_.getSimpleName).toSet
    // The null-safe equality is in no grammar yet (VARKA-336 6): it is rebuilt directly below.
    // The boolean-column nodes (VARKA-331), the condition as a value (VARKA-460) and the
    // boolean output (VARKA-27) are rebuilt directly below.
    // The decimal column (VARKA-347) is in no grammar yet either, and on purpose: a draw of it in
    // a committed sequence would move every shape after it and the corpora the cost model is
    // fitted on, so its sequence comes on a seed of its own (`VARKA-347.md` 3 item 5) and its
    // fold into the corpora with row 352's refit. It is rebuilt directly below.
    // The floating square root and the FMA (VARKA-342) are drawn only by the floating
    // arithmetic sequences, which this test's grammars do not include: their values have no
    // integer bound. Each is rebuilt directly below.
    // No grammar draws the floating conversion (VARKA-343) yet, for the same reason; it is
    // rebuilt directly below. The canonicalisation (VARKA-337) is drawn by a side sequence of its
    // own, which these grammars are not, and is rebuilt directly below.
    // The hash step and a canonical value's bits (VARKA-337) have no production yet
    // (`VARKA-337.md` 10), and are rebuilt directly below. Nor the reinterpretation (VARKA-345),
    // which the fdlibm ports build.
    // The unknownness node (VARKA-726) is in no grammar for the same reason as the null-safe
    // equality: a production moves every seeded shape after it, the cost corpus and
    // `emitted_bytes.json`. It is rebuilt directly below.
    val undrawn = permitted -- seen - "NullSafeEqual" - "BoolColumn" - "CondConst" -
      "BoolCompare" - "CondIf" - "BoolNullSafeEq" - "CondValue" - "BoolOutput" - "DecimalColumn" -
      "DecimalWord" - "DecimalPair" - "MathUnary" - "MathBinary" - "MathFinish" - "Fma" -
      "FloatRemainder" - "IntDivide" - "PairRemainder" - "ClockField" - "TableLookup" -
      "RoundToIntegral" - "RoundToScale" - "CanonicalFloat" - "ConvertLane" -
      "HashStep" - "CanonicalBits" - "ReinterpretLane" - "InterleaveDecimal" -
      "CrossLane" - // the crossing is drawn from 343a5
      "IsNull"
    assert(undrawn.isEmpty, s"the grammars never drew: ${undrawn.toSeq.sorted.mkString(", ")}")
  }

  test("a field of the clock keeps its turn when rebuilt over its own child") {
    val column = new ColumnRef(0, LaneType.LONG)
    val nodes = VarkaClockTurn.values().toSeq.map(new ClockField(column, _))
    for (node <- nodes) {
      assert(VarkaVectorIR.withChildren(node, VarkaVectorIR.childrenOf(node): _*) == node)
    }
    assert(nodes.map(VarkaVectorIR.canonical(_)).distinct.size === nodes.size)
  }

  test("an integral division keeps its kind and mode when rebuilt over its own children") {
    val nodes = for {
      kind <- DivKind.values().toSeq
      mode <- Seq(Overflow.WRAP, Overflow.NULL, Overflow.FAIL)
      lane <- Seq(LaneType.INT, LaneType.LONG)
    } yield new IntDivide(kind, mode, new ColumnRef(0, lane), new ColumnRef(1, lane))
    for (node <- nodes) {
      val rebuilt = VarkaVectorIR.withChildren(node, VarkaVectorIR.childrenOf(node): _*)
      assert(rebuilt == node, s"${VarkaVectorIR.canonical(node)} rebuilt as " +
        VarkaVectorIR.canonical(rebuilt))
    }
    assert(nodes.map(VarkaVectorIR.canonical(_)).distinct.size === nodes.size,
      "each kind, mode and lane renders apart")
  }

  test("a pair remainder keeps its kind, mode and word when rebuilt over its own children") {
    val words = (0 until 4).map(new ColumnRef(_, LaneType.LONG))
    val nodes = for {
      kind <- Seq(DivKind.REM, DivKind.PMOD)
      mode <- Seq(Overflow.WRAP, Overflow.NULL, Overflow.FAIL)
      word <- Word.values().toSeq
    } yield new PairRemainder(kind, mode, words(0), words(1), words(2), words(3), word)
    for (node <- nodes) {
      val rebuilt = VarkaVectorIR.withChildren(node, VarkaVectorIR.childrenOf(node): _*)
      assert(rebuilt == node, s"${VarkaVectorIR.canonical(node)} rebuilt as " +
        VarkaVectorIR.canonical(rebuilt))
    }
    assert(nodes.map(VarkaVectorIR.canonical(_)).distinct.size === nodes.size,
      "each kind, mode and word renders apart")
  }

  test("a conversion keeps its target when rebuilt, and its rendering names it") {
    val col = new ColumnRef(0)
    val longCol = new ColumnRef(1, LaneType.LONG)
    val byte = new NarrowLane(col, LaneType.BYTE)
    val short = new NarrowLane(col, LaneType.SHORT)
    val nodes = Seq[VarkaVectorIR](byte, short, new WidenLane(byte, LaneType.INT),
      new NarrowLane(longCol, LaneType.INT), new NarrowLane(longCol, LaneType.BYTE),
      new ReinterpretLane(longCol, LaneType.DOUBLE),
      new ReinterpretLane(new ColumnRef(2, LaneType.FLOAT), LaneType.INT))
    for (node <- nodes) {
      val rebuilt = VarkaVectorIR.withChildren(node, VarkaVectorIR.childrenOf(node): _*)
      assert(rebuilt == node, s"${VarkaVectorIR.canonical(node)} rebuilt as " +
        VarkaVectorIR.canonical(rebuilt))
    }
    // Two targets over one child are two conversions, and their renderings say so: the shape
    // hash, the class name and the executions identity all read the rendering (VARKA-329).
    assert(VarkaVectorIR.canonical(new WidenLane(byte, LaneType.INT)) !=
      VarkaVectorIR.canonical(new WidenLane(byte, LaneType.LONG)))
    assert(VarkaVectorIR.canonical(new NarrowLane(longCol, LaneType.INT)) !=
      VarkaVectorIR.canonical(new NarrowLane(longCol, LaneType.BYTE)))
    // A view of a long's bits is not its conversion, L2D.
    assert(VarkaVectorIR.canonical(new ReinterpretLane(longCol, LaneType.DOUBLE)) !=
      VarkaVectorIR.canonical(new ConvertLane(longCol, LaneType.DOUBLE)))
  }

  test("a local time keeps its zone when rebuilt, and refuses an int child") {
    val col = new ColumnRef(0, LaneType.LONG)
    val other = new ColumnRef(1, LaneType.LONG)
    val node = new ToLocal(col, 3)
    assert(VarkaVectorIR.withChildren(node, VarkaVectorIR.childrenOf(node): _*) == node)
    assert(VarkaVectorIR.withChildren(node, other) == new ToLocal(other, 3))
    intercept[IllegalArgumentException](VarkaVectorIR.withChildren(node, new ColumnRef(0)))
  }

  test("the instant of a local time keeps its zone and its rule when rebuilt") {
    val col = new ColumnRef(0, LaneType.LONG)
    val other = new ColumnRef(1, LaneType.LONG)
    for (rule <- Resolve.values) {
      val node = new ToInstant(col, 3, rule)
      assert(VarkaVectorIR.withChildren(node, VarkaVectorIR.childrenOf(node): _*) == node)
      assert(VarkaVectorIR.withChildren(node, other) == new ToInstant(other, 3, rule))
    }
    // The local time is the first child and the kept offset the second.
    val kept = new ToInstantKept(col, other, 3)
    assert(VarkaVectorIR.withChildren(kept, VarkaVectorIR.childrenOf(kept): _*) == kept)
    assert(VarkaVectorIR.withChildren(kept, other, col) == new ToInstantKept(other, col, 3))
  }

  test("a null-safe equality is rebuilt over its own children, and refuses a mixed pair") {
    val col = new ColumnRef(0)
    val other = new ColumnRef(1)
    val node = new NullSafeEqual(col, other)
    assert(VarkaVectorIR.withChildren(node, VarkaVectorIR.childrenOf(node): _*) == node)
    assert(VarkaVectorIR.withChildren(node, other, col) == new NullSafeEqual(other, col))
    intercept[Exception](VarkaVectorIR.withChildren(node, col, new ColumnRef(1, LaneType.LONG)))
  }

  test("the boolean-column nodes are rebuilt over their own children, and refuse a mixed pair") {
    val a = new BoolColumn(0)
    val b = new BoolColumn(1)
    val c = new BoolColumn(2)
    val nodes = Seq[VarkaVectorIR](a, new CondConst(Truth.NULL),
      new BoolCompare(CompareOp.LE, a, b), new CondIf(a, b, c), new BoolNullSafeEq(a, b),
      new CondValue(new CondIf(a, b, c), LaneType.INT), new BoolOutput(new CondIf(a, b, c)),
      new IsNull(new CondIf(a, b, c)))
    for (node <- nodes) {
      assert(VarkaVectorIR.withChildren(node, VarkaVectorIR.childrenOf(node): _*) == node)
    }
    assert(VarkaVectorIR.withChildren(nodes(2), b, a) == new BoolCompare(CompareOp.LE, b, a))
    intercept[Exception](VarkaVectorIR.withChildren(nodes(4), a, new BoolColumn(1, LaneType.LONG)))
  }

  test("a decimal column, a leaf, is rebuilt as itself, and its parent over it") {
    val dec = new DecimalColumn(0, LaneType.LONG, 9)
    assert(VarkaVectorIR.withChildren(dec) == dec)
    intercept[Exception](VarkaVectorIR.withChildren(dec, new ColumnRef(0, LaneType.LONG)))
    val sum = new IntArith(IntOp.ADD, Overflow.WRAP, dec, new DecimalColumn(1, LaneType.LONG, 18))
    assert(VarkaVectorIR.withChildren(sum, VarkaVectorIR.childrenOf(sum): _*) == sum)
  }

  test("a floating square root is rebuilt over its own child, and refuses an integral one") {
    val x = new ColumnRef(0, LaneType.DOUBLE)
    val quotient = new IntArith(IntOp.DIV, Overflow.NULL, x, new ColumnRef(1, LaneType.DOUBLE))
    for (node <- Seq(new MathUnary(MathFn.SQRT, x), new MathUnary(MathFn.SQRT, quotient))) {
      assert(VarkaVectorIR.withChildren(node, VarkaVectorIR.childrenOf(node): _*) == node)
    }
    assert(VarkaVectorIR.withChildren(new MathUnary(MathFn.SQRT, x), quotient) ==
      new MathUnary(MathFn.SQRT, quotient))
    intercept[Exception](
      VarkaVectorIR.withChildren(new MathUnary(MathFn.SQRT, x), new ColumnRef(0)))
  }

  test("a canonicalisation is rebuilt over its own child, and one over another collapses") {
    val x = new ColumnRef(0, LaneType.FLOAT)
    val sum = new IntArith(IntOp.ADD, Overflow.WRAP, x, new ColumnRef(1, LaneType.FLOAT))
    val canon = CanonicalFloat.of(x)
    assert(VarkaVectorIR.withChildren(canon, VarkaVectorIR.childrenOf(canon): _*) == canon)
    assert(VarkaVectorIR.withChildren(canon, sum) == CanonicalFloat.of(sum))
    // A child that is itself a canonicalisation: the rebuilt node is that child, one node.
    assert(VarkaVectorIR.withChildren(canon, canon) eq canon)
    assert(CanonicalFloat.of(canon) eq canon)
    intercept[IllegalArgumentException](new CanonicalFloat(canon))
    intercept[IllegalArgumentException](CanonicalFloat.of(new ColumnRef(0)))
  }

  test("a hash step is rebuilt over its seed and word and keeps its mix") {
    val seed = new LiteralSlot(0, LaneType.LONG)
    val canon = CanonicalFloat.of(new ColumnRef(0, LaneType.DOUBLE))
    val bits = new CanonicalBits(canon)
    val step = new HashStep(HashMix.XXH64_LONG, seed, bits)
    assert(VarkaVectorIR.withChildren(step, VarkaVectorIR.childrenOf(step): _*) == step)
    val other = new ColumnRef(1, LaneType.LONG)
    assert(VarkaVectorIR.withChildren(step, seed, other) ==
      new HashStep(HashMix.XXH64_LONG, seed, other))
    assert(VarkaVectorIR.withChildren(bits, canon) == bits)
    intercept[IllegalArgumentException](VarkaVectorIR.withChildren(bits, other))
  }

  test("an FMA is rebuilt over its own three operands, in order, and refuses integral ones") {
    val x = new ColumnRef(0, LaneType.DOUBLE)
    val y = new ColumnRef(1, LaneType.DOUBLE)
    val fma = new Fma(x, y, x)
    assert(VarkaVectorIR.withChildren(fma, VarkaVectorIR.childrenOf(fma): _*) == fma)
    assert(VarkaVectorIR.withChildren(fma, y, x, y) == new Fma(y, x, y))
    intercept[Exception](VarkaVectorIR.withChildren(fma, x, y))
    intercept[Exception](
      VarkaVectorIR.withChildren(fma, new ColumnRef(0), new ColumnRef(1), new ColumnRef(2)))
  }

  test("a two-operand math call is rebuilt over its own children, in order") {
    val x = new ColumnRef(0, LaneType.DOUBLE)
    val y = new ColumnRef(1, LaneType.DOUBLE)
    val pow = new MathBinary(MathFn.POW, x, y)
    assert(VarkaVectorIR.withChildren(pow, VarkaVectorIR.childrenOf(pow): _*) == pow)
    assert(VarkaVectorIR.withChildren(pow, y, x) == new MathBinary(MathFn.POW, y, x))
    intercept[Exception](VarkaVectorIR.withChildren(pow, x, new ColumnRef(0)))
  }

  test("a finish is rebuilt over its own children, in order, its condition a condition") {
    val x = new ColumnRef(0, LaneType.DOUBLE)
    val y = new ColumnRef(1, LaneType.DOUBLE)
    val rare = new Compare(CompareOp.IEEE_LT, x, y)
    val vector = new MathBinary(MathFn.POW, x, y)
    val finish = new MathFinish(MathFn.POW, rare, vector, x, y)
    assert(VarkaVectorIR.withChildren(finish, VarkaVectorIR.childrenOf(finish): _*) == finish)
    assert(VarkaVectorIR.withChildren(finish, vector, rare, y, x) ==
      new MathFinish(MathFn.POW, rare, vector, y, x))
    intercept[Exception](VarkaVectorIR.withChildren(finish, vector, x, x, y))
  }

  test("a floating conversion is rebuilt over its own child and keeps its target") {
    val i = new ColumnRef(0)
    val l = new ColumnRef(1, LaneType.LONG)
    for (node <- Seq(new ConvertLane(i, LaneType.DOUBLE), new ConvertLane(l, LaneType.FLOAT))) {
      assert(VarkaVectorIR.withChildren(node, VarkaVectorIR.childrenOf(node): _*) == node)
    }
    assert(VarkaVectorIR.withChildren(new ConvertLane(i, LaneType.DOUBLE), l) ==
      new ConvertLane(l, LaneType.DOUBLE))
    assert(VarkaVectorIR.canonical(new ConvertLane(i, LaneType.FLOAT)).startsWith("(convert:FLOAT"))
    intercept[Exception](VarkaVectorIR.withChildren(new ConvertLane(i, LaneType.DOUBLE),
      new ColumnRef(2, LaneType.DOUBLE)))
  }

  test("a replacement is rebuilt in place, the node's other fields kept") {
    val col = new ColumnRef(0)
    val other = new ColumnRef(1)
    val guarded = new GuardedRange(col, -5L, 9L)
    val swapped = VarkaVectorIR.withChildren(guarded, other)
    assert(swapped == new GuardedRange(other, -5L, 9L))
    // A nulling guard stays one: a rebuild through the three-argument form would make it fail.
    val nulling = new GuardedRange(col, -5L, 9L, Overflow.NULL)
    assert(VarkaVectorIR.withChildren(nulling, other) ==
      new GuardedRange(other, -5L, 9L, Overflow.NULL))
    // And the two render apart, so they never share a kernel, a failing guard's rendering
    // carrying no mode.
    assert(VarkaVectorIR.canonical(guarded) === "(guardedRange col:0 -5 9)")
    assert(VarkaVectorIR.canonical(nulling) === "(guardedRange:NULL col:0 -5 9)")
    // The reproduction's parser reads each rendering back as the node it came from.
    for (node <- Seq(guarded, nulling)) {
      assert(VarkaCanonicalIr.parse(VarkaVectorIR.canonical(node)) == node)
    }
    val compare = new Compare(CompareOp.LT, col, other)
    assert(VarkaVectorIR.withChildren(compare, other, col) ==
      new Compare(CompareOp.LT, other, col))
  }

  test("a replacement that does not type, or does not fit the node, is refused") {
    val int = new ColumnRef(0)
    val long = new ColumnRef(1, LaneType.LONG)
    intercept[IllegalArgumentException](VarkaVectorIR.withChildren(new Year(int), long))
    intercept[IllegalArgumentException](
      VarkaVectorIR.withChildren(new And(new IsNotNull(int), new IsNotNull(int)), int, int))
    intercept[IllegalArgumentException](VarkaVectorIR.withChildren(new Year(int)))
    intercept[IllegalArgumentException](VarkaVectorIR.withChildren(int, int))
    intercept[IllegalArgumentException](
      VarkaVectorIR.withChildren(new Compare(CompareOp.LT, int, int), int, long))
  }
}
