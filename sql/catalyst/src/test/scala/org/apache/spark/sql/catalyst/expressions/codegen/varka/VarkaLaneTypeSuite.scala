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

import java.lang.classfile.{ClassBuilder, ClassFile, CodeBuilder, TypeKind}
import java.lang.constant.{ClassDesc, ConstantDescs, MethodTypeDesc}
import java.util.Locale

import scala.jdk.CollectionConverters._

import org.apache.spark.SparkFunSuite
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.{
  BoolOutput, CondValue, Greatest, IfElse, Least}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.{
  AddMonths, DayOfMonth, DayOfYear, LastDay, MakeDate, Month, Quarter, TruncDate,
  TruncDateDynamic, WeekOfYear, Year}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.{
  And, BoolColumn, BoolCompare, BoolNullSafeEq, Compare, CondConst, CondIf, CrossLane, InRanges,
  IsNotNull, IsNull, Not, NullSafeEqual, Or}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.{
  ConvertLane, GuardedRange, NarrowLane, ReinterpretLane, WidenLane}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.{
  AddDays, DateDiff, DayOfWeek, DayOfWeekIso, GuardedDay, NextDay, SubDays, ThursdayOf, WeekDay}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.{
  PairMul, ScaleDown, WideMul, WidenDecimal}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.{
  BoundedDivide, ClockField, ConstDivide, FloatRemainder, IntDivide, PairRemainder}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.{
  CanonicalBits, HashStep}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.{
  BitCount, BitOp, IntArith, IntNeg}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.{
  ColumnRef, DecimalColumn, DecimalWord, LiteralSlot, WordConst}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.{
  Fma, MathBinary, MathFinish, MathUnary, TableLookup}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.{
  CanonicalFloat, RoundToIntegral, RoundToScale}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR._
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.{
  Resolve, ToInstant, ToInstantKept, ToLocal}
import org.apache.spark.sql.varka.vector.VarkaVectorSupport

/**
 * The lane a node's value occupies: that the leaves carry it, that every other node derives it,
 * and that a tree whose lanes do not fit cannot be built.
 *
 * The lane is the width of the vector a node is emitted into, not the Spark type above it - a
 * date, an int and a year-month interval are all the same 32-bit lane. Until the emitter is
 * parameterised on it (VARKA-85, steps 3 and 4) the int lane is the only one it can emit, so a
 * well-formed 64-bit tree is built here and refused there, which is what the last test pins.
 */
class VarkaLaneTypeSuite extends SparkFunSuite with VarkaTestWatchdog {

  private val intCol = new ColumnRef(0)
  private val intLit = new LiteralSlot(0)
  private val longCol = new ColumnRef(0, LaneType.LONG)
  private val longLit = new LiteralSlot(0, LaneType.LONG)

  /** One node of every type in the sealed hierarchy, over int leaves. */
  private val everyIntNode: Seq[VarkaVectorIR] = Seq(
    intCol,
    intLit,
    new GuardedDay(intCol),
    new GuardedRange(intCol, -10, 10),
    new InRanges(intCol, java.util.List.of(Integer.valueOf(-10), Integer.valueOf(-5),
      Integer.valueOf(3), Integer.valueOf(8))),
    // An int by value over a long child: the one node whose own lane is not its child's.
    new NarrowLane(longCol),
    new AddDays(intCol, intLit),
    new SubDays(intCol, intLit),
    new DateDiff(intCol, intCol),
    new IntArith(IntOp.ADD, Overflow.WRAP, intCol, intLit),
    new IntNeg(Overflow.WRAP, intCol),
    new ConstDivide(intCol, 12),
    new IntDivide(DivKind.REM, Overflow.NULL, intCol, intCol),
    BoundedDivide.of(intCol, 60, 3600),
    new BitOp(BitOpKind.SHL, intCol, intLit),
    new BitCount(intCol),
    new HashStep(HashMix.MURMUR3_INT, intLit, intCol),
    new CanonicalBits(CanonicalFloat.of(new ColumnRef(0, LaneType.FLOAT))),
    new Compare(CompareOp.LT, intCol, intLit),
    new NullSafeEqual(intCol, intLit),
    new BoolColumn(0),
    new CondConst(Truth.TRUE),
    new BoolCompare(CompareOp.LE, new BoolColumn(0), new BoolColumn(1)),
    new CondIf(new BoolColumn(0), new BoolColumn(1), new BoolColumn(2)),
    new BoolNullSafeEq(new BoolColumn(0), new BoolColumn(1)),
    new CondValue(new BoolColumn(0), LaneType.INT),
    new VarkaLeafNodes.NullValue(LaneType.INT),
    new BoolOutput(new BoolColumn(0)),
    new And(new IsNotNull(intCol), new IsNotNull(intCol)),
    new Or(new IsNotNull(intCol), new IsNotNull(intCol)),
    new Not(new IsNotNull(intCol)),
    new IsNotNull(intCol),
    new IsNull(intCol),
    new IfElse(new IsNotNull(intCol), intCol, intLit),
    new Greatest(intCol, intLit),
    new Least(intCol, intLit),
    new DayOfWeek(intCol),
    new WeekDay(intCol),
    new DayOfWeekIso(intCol),
    new NextDay(intCol, intLit),
    new ThursdayOf(intCol),
    new AddMonths(intCol, intLit),
    new MakeDate(intCol, intLit, intLit, true),
    new Year(intCol),
    new Month(intCol),
    new DayOfMonth(intCol),
    new Quarter(intCol),
    new DayOfYear(intCol),
    new LastDay(intCol),
    new TruncDate(intCol, TruncLevel.YEAR),
    new TruncDateDynamic(intCol, intCol),
    new WeekOfYear(intCol))

  /** The node types whose lane is their operands' rather than INT by construction. */
  private val derivesItsLane: Set[Class[_]] = Set(
    classOf[IntArith], classOf[IntNeg], classOf[Greatest], classOf[Least], classOf[IfElse],
    classOf[Compare], classOf[NullSafeEqual], classOf[And], classOf[Or], classOf[Not],
    classOf[IsNotNull], classOf[IsNull], classOf[BoolCompare], classOf[CondIf],
    classOf[BoolNullSafeEq],
    classOf[ConstDivide], classOf[GuardedRange], classOf[BitOp], classOf[BitCount],
    classOf[CondValue], classOf[BoolOutput],
    // The division by a value answers at its dividend's lane (VARKA-30).
    classOf[IntDivide],
    // A hash step's lane is its primitive's, and a floating value's bits are at its width.
    classOf[HashStep], classOf[CanonicalBits])

  /** Every concrete node type the sealed hierarchy permits, nested interfaces expanded. */
  private def concreteNodeTypes(root: Class[_]): Set[Class[_]] =
    root.getPermittedSubclasses.toSeq.flatMap { c =>
      if (c.isRecord) Seq(c) else concreteNodeTypes(c)
    }.toSet

  test("the lane of an int tree is INT at every node type") {
    // The list above is the specification of what "derived" means per node, so it has to name
    // every type: a node type added without a lane rule would otherwise go unchecked here even
    // though the emitter walks it.
    // The widening is absent: its value is on the long lane by definition, over an int child
    // (VARKA-28). So are the math functions and the FMA, which exist at a floating lane only
    // (VARKA-342), the
    // decimal column, an unscaled long, on the int lane only up to 9 digits
    // (VARKA-347 2.3), the decimal output, which widens a long value into a decimal
    // slot and refuses an int child (VARKA-157), and the conversion, one side of which is
    // floating (VARKA-343), as is the reinterpretation's (VARKA-345). The wide product and the
    // word constant are on the long lane by their records (VARKA-360).
    assert(everyIntNode.map(_.getClass).toSet + classOf[WidenLane] + classOf[MathUnary] +
      classOf[MathBinary] + classOf[MathFinish] + classOf[Fma] + classOf[FloatRemainder] +
      classOf[TableLookup] +
      classOf[RoundToIntegral] + classOf[RoundToScale] +
      classOf[CanonicalFloat] +
      classOf[DecimalColumn] + classOf[DecimalWord] + classOf[VarkaLeafNodes.DecimalPair] +
      classOf[WidenDecimal] +
      classOf[VarkaDecimalNodes.InterleaveDecimal] + classOf[ConvertLane] +
          classOf[ReinterpretLane] +
      classOf[WideMul] + classOf[WordConst] + classOf[ScaleDown] +
      classOf[PairMul] + // long-lane only (362a)
      classOf[PairRemainder] + // the same (VARKA-577)
      classOf[ClockField] + // the same (VARKA-879)
      // An instant, a local time and an offset are longs.
      classOf[ToLocal] + classOf[ToInstant] + classOf[ToInstantKept] ===
      concreteNodeTypes(classOf[VarkaVectorIR]) - classOf[CrossLane]) // its child: another lane
    val doubleCol = new ColumnRef(0, LaneType.DOUBLE)
    assert(new MathUnary(MathFn.SQRT, doubleCol).laneType() === LaneType.DOUBLE)
    assert(new Fma(doubleCol, doubleCol, doubleCol).laneType() === LaneType.DOUBLE)
    everyIntNode.foreach { node =>
      assert(node.laneType() === LaneType.INT, s"${VarkaVectorIR.canonical(node)}")
    }
    assert(new WidenLane(intCol).laneType() === LaneType.LONG)
    assert(new DecimalColumn(0, LaneType.LONG, 9).laneType() === LaneType.LONG)
  }

  test("a leaf carries its lane, and the short form is the int lane") {
    assert(new ColumnRef(3) === new ColumnRef(3, LaneType.INT))
    assert(new LiteralSlot(2) === new LiteralSlot(2, LaneType.INT))
    assert(longCol.lane() === LaneType.LONG)
    assert(longLit.lane() === LaneType.LONG)
    assert(new ColumnRef(3) !== new ColumnRef(3, LaneType.LONG))
  }

  test("a value node over long leaves is on the long lane") {
    // The lane-generic nodes: the ones VARKA-85 ships at 64 bits. Each derives from its
    // operands, so a whole subtree answers LONG without anything below it being asked twice.
    val nodes = Seq(
      new IntArith(IntOp.MUL, Overflow.WRAP, longCol, longLit),
      new IntNeg(Overflow.FAIL, longCol),
      new BitOp(BitOpKind.XOR, longCol, longLit),
      new BitCount(longCol),
      new Greatest(longCol, longLit),
      new Least(longCol, longLit),
      new IfElse(new Compare(CompareOp.GT, longCol, longLit), longCol, longLit),
      new Compare(CompareOp.EQ, longCol, longLit),
      new NullSafeEqual(longCol, longLit),
      new BoolColumn(0, LaneType.LONG),
      new CondConst(Truth.FALSE, LaneType.LONG),
      new BoolCompare(CompareOp.GE, new BoolColumn(0, LaneType.LONG),
        new BoolColumn(1, LaneType.LONG)),
      new IsNotNull(longCol),
      new Not(new IsNotNull(longCol)),
      new And(new IsNotNull(longCol), new Compare(CompareOp.LT, longCol, longLit)),
      new Or(new IsNotNull(longCol), new Compare(CompareOp.LT, longCol, longLit)))
    nodes.foreach { node =>
      assert(node.laneType() === LaneType.LONG, s"${VarkaVectorIR.canonical(node)}")
    }
    // Nesting: a long subtree under a long node stays long.
    val nested = new IntArith(IntOp.ADD, Overflow.WRAP,
      new IntArith(IntOp.SUB, Overflow.WRAP, longCol, longLit), longCol)
    assert(nested.laneType() === LaneType.LONG)
  }

  test("a calendar node over a wider child is refused when it is built") {
    // The calendar lowerings decompose a 32-bit epoch day. A 64-bit child would be
    // reinterpreted rather than converted, so the constructor refuses it and names the lane.
    //
    // Every node that takes epoch days appears here, and every operand position of each: the
    // twenty checks are near-identical lines, which is exactly the shape a copy-paste slip
    // survives in, and a node left unchecked would report the int lane over a 64-bit subtree.
    // The completeness assertion below is what keeps the list honest as nodes are added.
    val refusals: Seq[(String, Int, () => Any)] = Seq(
      ("guardedDay", 0, () => new GuardedDay(longCol)),
      ("boundedDivide", 0, () => BoundedDivide.of(longCol, 60, 3600)),
      ("addDays", 0, () => new AddDays(longCol, intLit)),
      ("addDays", 1, () => new AddDays(intCol, longLit)),
      ("subDays", 0, () => new SubDays(longCol, intLit)),
      ("subDays", 1, () => new SubDays(intCol, longLit)),
      ("dateDiff", 0, () => new DateDiff(longCol, intCol)),
      ("dateDiff", 1, () => new DateDiff(intCol, longCol)),
      ("dayOfWeek", 0, () => new DayOfWeek(longCol)),
      ("weekDay", 0, () => new WeekDay(longCol)),
      ("dayOfWeekIso", 0, () => new DayOfWeekIso(longCol)),
      ("nextDay", 0, () => new NextDay(longCol, intLit)),
      ("nextDay", 1, () => new NextDay(intCol, longLit)),
      ("thursdayOf", 0, () => new ThursdayOf(longCol)),
      ("addMonths", 0, () => new AddMonths(longCol, intLit)),
      ("addMonths", 1, () => new AddMonths(intCol, longLit)),
      ("makeDate", 0, () => new MakeDate(longCol, intLit, intLit, true)),
      ("makeDate", 1, () => new MakeDate(intCol, longLit, intLit, false)),
      ("makeDate", 2, () => new MakeDate(intCol, intLit, longLit, true)),
      ("year", 0, () => new Year(longCol)),
      ("month", 0, () => new Month(longCol)),
      ("dayOfMonth", 0, () => new DayOfMonth(longCol)),
      ("quarter", 0, () => new Quarter(longCol)),
      ("dayOfYear", 0, () => new DayOfYear(longCol)),
      ("lastDay", 0, () => new LastDay(longCol)),
      ("truncDate", 0, () => new TruncDate(longCol, TruncLevel.MONTH)),
      ("truncDateDynamic", 0, () => new TruncDateDynamic(longCol, intCol)),
      ("truncDateDynamic", 1, () => new TruncDateDynamic(intCol, longCol)),
      ("weekOfYear", 0, () => new WeekOfYear(longCol)),
      ("inRanges", 0,
        () => new InRanges(longCol, java.util.List.of(Integer.valueOf(1), Integer.valueOf(2)))))
    refusals.foreach { case (what, position, build) =>
      val e = intercept[IllegalArgumentException](build())
      assert(e.getMessage.contains(what), s"$what operand $position: ${e.getMessage}")
      assert(e.getMessage.contains("LONG"), s"$what operand $position: ${e.getMessage}")
    }
    // Every node whose lane is INT by construction rather than derived from its operands takes
    // epoch days, so every one of them has to appear above.
    val covered = refusals.map(_._1.toLowerCase(Locale.ROOT)).toSet
    val calendarNodes = everyIntNode
      .filterNot(n => n.isInstanceOf[ColumnRef] || n.isInstanceOf[LiteralSlot] ||
        n.isInstanceOf[BoolColumn] || n.isInstanceOf[CondConst] ||
        n.isInstanceOf[VarkaLeafNodes.NullValue])
      .filterNot(n => derivesItsLane.contains(n.getClass))
      // The narrowing is INT by construction too, but over a long child rather than over epoch
      // days; what it refuses is an int child, which the narrowing test below pins.
      .filterNot(_.isInstanceOf[NarrowLane])
      .map(_.getClass.getSimpleName.toLowerCase(Locale.ROOT))
      .toSet
    assert(calendarNodes -- covered === Set.empty[String],
      "a node that takes epoch days has no refusal case")
  }

  test("a node whose operands disagree on their lane is refused when it is built") {
    // One node is emitted over one species: an add whose operands are different widths, or a
    // blend whose mask and values are, has no lowering. Widening is a conversion node's job.
    val refusals: Seq[(String, () => Any)] = Seq(
      "int arithmetic" -> (() => new IntArith(IntOp.ADD, Overflow.WRAP, intCol, longLit)),
      "int arithmetic" -> (() => new IntArith(IntOp.MUL, Overflow.NULL, longCol, intLit)),
      "a comparison" -> (() => new Compare(CompareOp.LT, longCol, intLit)),
      "a null-safe equality" -> (() => new NullSafeEqual(longCol, intLit)),
      "greatest" -> (() => new Greatest(longCol, intCol)),
      "least" -> (() => new Least(intCol, longLit)),
      "and" -> (() => new And(new IsNotNull(intCol), new IsNotNull(longCol))),
      "or" -> (() => new Or(new IsNotNull(longCol), new IsNotNull(intCol))),
      "if" -> (() => new IfElse(new IsNotNull(intCol), longCol, longLit)),
      "if" -> (() => new IfElse(new IsNotNull(longCol), longCol, intLit)))
    refusals.foreach { case (what, build) =>
      val e = intercept[IllegalArgumentException](build())
      assert(e.getMessage.contains(what), e.getMessage)
      assert(e.getMessage.contains("mixes lanes"), e.getMessage)
    }
  }

  test("a range set over a narrow child refuses a bound the child's lane cannot hold") {
    val byteCol = new ColumnRef(0, LaneType.BYTE)
    val shortCol = new ColumnRef(0, LaneType.SHORT)
    // The emitter narrows each bound into the child's lane; a bound outside it would be
    // compared truncated, a wrong answer rather than a decline, so the node refuses it.
    val tooSmall = intercept[IllegalArgumentException] {
      new InRanges(byteCol, java.util.List.of(Integer.valueOf(-129), Integer.valueOf(5)))
    }
    assert(tooSmall.getMessage.contains("byte bounds"), tooSmall.getMessage)
    val tooLarge = intercept[IllegalArgumentException] {
      new InRanges(byteCol, java.util.List.of(Integer.valueOf(-5), Integer.valueOf(128)))
    }
    assert(tooLarge.getMessage.contains("byte bounds"), tooLarge.getMessage)
    intercept[IllegalArgumentException] {
      new InRanges(shortCol, java.util.List.of(Integer.valueOf(-32769), Integer.valueOf(0)))
    }
    // The lane's own extremes and every int bound are what the lanes can hold.
    new InRanges(byteCol, java.util.List.of(Integer.valueOf(-128), Integer.valueOf(127)))
    new InRanges(shortCol, java.util.List.of(Integer.valueOf(-32768), Integer.valueOf(32767)))
    new InRanges(intCol,
      java.util.List.of(Integer.valueOf(Integer.MIN_VALUE), Integer.valueOf(5)))
  }

  test("the int lane renders as nothing, so no shape hash committed before it moved") {
    // The rendering drives the emitted class's name and the committed hashes in
    // VarkaShapeCacheSuite, so the int lane has to be invisible in it - the same elision
    // VarkaEmitOptions makes for its defaults. A wider lane renders, and so gets its own name.
    assert(VarkaVectorIR.canonical(intCol) === "col:0")
    assert(VarkaVectorIR.canonical(intLit) === "lit:0")
    assert(VarkaVectorIR.canonical(longCol) === "col:0:long")
    assert(VarkaVectorIR.canonical(longLit) === "lit:0:long")
    val intKey = new VarkaShapeKey(Seq[VarkaVectorIR](intCol).asJava, 1, 0)
    val longKey = new VarkaShapeKey(Seq[VarkaVectorIR](longCol).asJava, 1, 0)
    assert(intKey !== longKey, "the lane is part of a shape's identity")
    assert(VarkaShapeCacheImpl.shapeHash(intKey) !== VarkaShapeCacheImpl.shapeHash(longKey))
  }

  test("every lane type has exactly one lane, and the lane names it back") {
    // Lane.of is a switch with no default, so a missing entry is a compile error; this checks
    // the entries the switch holds point at the right constants (VARKA-474 2.1).
    for (laneType <- VarkaVectorIR.LaneType.values()) {
      assert(Lane.of(laneType).laneType === laneType)
    }
    for (lane <- Lane.values()) {
      assert(Lane.of(lane.laneType) === lane)
    }
  }

  test("the floating lanes are a kind of their own: no widening, no integral operation") {
    // VARKA-341 2.1: FLOAT and DOUBLE are 32 and 64 bits wide like INT and LONG, but no lane
    // widens into or out of them, so WidenLane and NarrowLane refuse a floating operand, and a
    // floating lane has no shift, bitwise operation, popcount or integer range to give.
    import VarkaVectorIR.LaneType._
    assert(Seq(BYTE, SHORT, INT, LONG).forall(!_.isFloating))
    assert(Seq(FLOAT, DOUBLE).forall(_.isFloating))
    assert(Seq(BYTE, SHORT, INT, LONG, FLOAT, DOUBLE).map(_.bits) === Seq(8, 16, 32, 64, 32, 64))
    for (a <- VarkaVectorIR.LaneType.values(); b <- VarkaVectorIR.LaneType.values()
         if a.isFloating || b.isFloating) {
      assert(!a.isWiderThan(b), s"$a is wider than $b")
    }
    assert(LONG.isWiderThan(INT) && INT.isWiderThan(SHORT) && SHORT.isWiderThan(BYTE))
    val col = new VarkaLeafNodes.ColumnRef(0, INT)
    intercept[Exception](new VarkaConversionNodes.WidenLane(col, DOUBLE))
    intercept[Exception](
      new VarkaConversionNodes.NarrowLane(new VarkaLeafNodes.ColumnRef(0, DOUBLE), INT))
    for (lane <- Seq(Lane.FLOAT, Lane.DOUBLE)) {
      val e = intercept[Exception](lane.integral())
      assert(e.getMessage.contains("floating"), e.getMessage)
    }
    assert(Lane.FLOAT.vector === ClassDesc.of("jdk.incubator.vector.FloatVector"))
    assert(Lane.DOUBLE.vector === ClassDesc.of("jdk.incubator.vector.DoubleVector"))
  }

  test("a lane's range, integral twin and floating bits are the hand-written ones") {
    import VarkaVectorIR.LaneType._
    // VARKA-803: the facts the compiler and the emitter once wrote out at each use. The table
    // names every lane, so a derived number that is wrong on a lane no kernel reaches fails here.
    val ranges = Map(
      BYTE -> ((Byte.MinValue.toLong, Byte.MaxValue.toLong)),
      SHORT -> ((Short.MinValue.toLong, Short.MaxValue.toLong)),
      INT -> ((Int.MinValue.toLong, Int.MaxValue.toLong)),
      LONG -> ((Long.MinValue, Long.MaxValue)))
    val twins = Map(BYTE -> BYTE, SHORT -> SHORT, INT -> INT, LONG -> LONG,
      FLOAT -> INT, DOUBLE -> LONG)
    assert(twins.keySet === VarkaVectorIR.LaneType.values().toSet)
    for (lane <- VarkaVectorIR.LaneType.values()) {
      assert(lane.integralTwin() === twins(lane), s"$lane")
      ranges.get(lane) match {
        case Some((min, max)) =>
          assert(lane.minValue() === min && lane.maxValue() === max, s"$lane")
          intercept[IllegalArgumentException](lane.floatingBits(1.0))
          intercept[IllegalArgumentException](lane.floatingValue(0L))
        case None =>
          assert(lane.isFloating, s"$lane")
          intercept[IllegalArgumentException](lane.minValue())
          intercept[IllegalArgumentException](lane.maxValue())
      }
    }
    // The NaN is the one the literal tables hold: a float's from the int bits, sign-extended.
    assert(FLOAT.floatingBits(Double.NaN) === java.lang.Float.floatToRawIntBits(Float.NaN).toLong)
    assert(DOUBLE.floatingBits(Double.NaN) ===
      java.lang.Double.doubleToRawLongBits(Double.NaN))
    assert(FLOAT.floatingBits(-0.0d) === java.lang.Float.floatToRawIntBits(-0.0f).toLong)
    assert(DOUBLE.floatingBits(-0.0d) === Long.MinValue)
    for (lane <- Seq(FLOAT, DOUBLE);
         v <- Seq(0.0d, -0.0d, 1.5d, -2.0d, Double.PositiveInfinity, Double.NaN)) {
      val back = lane.floatingValue(lane.floatingBits(v))
      assert(java.lang.Double.compare(back, v) === 0, s"$lane $v gave $back")
    }
  }

  test("a lane's literal table and local width follow its width, not its scalar") {
    // A double literal is its bits in the long table and a float literal its bits in the int one
    // (VARKA-341 2.3), so the 64-bit lanes share one `run` descriptor and the 32-bit lanes the
    // other, and no existing kernel's descriptor moves.
    assert(Lane.DOUBLE.runDesc === Lane.LONG.runDesc)
    assert(Lane.FLOAT.runDesc === Lane.INT.runDesc)
    assert(Lane.DOUBLE.localWidth === 2 && Lane.FLOAT.localWidth === 1)
    assert(Lane.DOUBLE.byteStride === 8L && Lane.FLOAT.byteStride === 4L)
    assert(Lane.DOUBLE.speciesField(8) === "SPECIES_512")
    assert(Lane.FLOAT.speciesField(16) === "SPECIES_512")
  }

  test("a lane's zero is its scalar type's zero, and a floating lane's is positive") {
    // The broadcast of a typed null pushes it (VARKA-578): an integral lane's is the constant
    // pushScalar writes, so no integral kernel's bytes move, and a floating lane's is +0.0 of its
    // own type, since pushScalar is integral by contract. Each is returned from a method of the
    // lane's scalar type: the verifier checks the type, and the boxed equality the bits.
    val expected = Map[Lane, AnyRef](Lane.BYTE -> java.lang.Byte.valueOf(0.toByte),
      Lane.SHORT -> java.lang.Short.valueOf(0.toShort), Lane.INT -> Integer.valueOf(0),
      Lane.LONG -> java.lang.Long.valueOf(0L), Lane.FLOAT -> java.lang.Float.valueOf(0.0f),
      Lane.DOUBLE -> java.lang.Double.valueOf(0.0d))
    assert(expected.keySet === Lane.values().toSet)
    val loader = new VarkaGeneratedClassLoader(getClass.getClassLoader)
    try {
      for (lane <- Lane.values()) {
        val name = s"org.apache.spark.sql.varka.execution.VarkaLaneZero$lane"
        val bytes = ClassFile.of().build(ClassDesc.of(name), (clb: ClassBuilder) => {
          clb.withMethodBody("zero", MethodTypeDesc.of(lane.scalar),
            ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, (cb: CodeBuilder) => {
              lane.pushZero(cb)
              cb.return_(TypeKind.from(lane.scalar))
              ()
            })
          ()
        })
        loader.defineGeneratedClass(name, bytes)
        val zero = loader.loadClass(name).getMethod("zero").invoke(null)
        assert(zero.equals(expected(lane)), s"$lane pushes $zero")
      }
    } finally {
      loader.release()
    }
  }

  test("every descriptor the lane derives is the one the Vector API declares") {
    // The emitter builds its descriptors from two facts - the vector class and the scalar type -
    // instead of writing one table per lane, so nothing but this test stands between a wrong
    // derivation and a class that fails verification at a lane the oracle cannot reach. The
    // expectations are written out by hand from the Vector API's own signatures, which is the
    // point: a derivation checked against itself would check nothing.
    val v = ClassDesc.of("jdk.incubator.vector.IntVector")
    val vector = ClassDesc.of("jdk.incubator.vector.Vector")
    val mask = ClassDesc.of("jdk.incubator.vector.VectorMask")
    val species = ClassDesc.of("jdk.incubator.vector.VectorSpecies")
    val segment = ClassDesc.of("java.lang.foreign.MemorySegment")
    val order = ClassDesc.of("java.nio.ByteOrder")
    val binary = ClassDesc.of("jdk.incubator.vector.VectorOperators$Binary")
    val comparison = ClassDesc.of("jdk.incubator.vector.VectorOperators$Comparison")
    val int = ConstantDescs.CD_int
    val lane = Lane.INT

    assert(lane.vector === v)
    assert(lane.bits === 32)
    assert(lane.byteStride === 4L, "the int lane is four bytes wide")
    assert(lane.broadcast === MethodTypeDesc.of(v, species, int))
    assert(lane.fromMemorySegmentDense ===
      MethodTypeDesc.of(v, species, segment, ConstantDescs.CD_long, order))
    assert(lane.fromMemorySegmentMasked ===
      MethodTypeDesc.of(v, species, segment, ConstantDescs.CD_long, order, mask))
    assert(lane.intoMemorySegmentDense ===
      MethodTypeDesc.of(ConstantDescs.CD_void, segment, ConstantDescs.CD_long, order))
    assert(lane.intoMemorySegmentMasked ===
      MethodTypeDesc.of(ConstantDescs.CD_void, segment, ConstantDescs.CD_long, order, mask))
    assert(lane.lanewiseVV === MethodTypeDesc.of(v, vector), "the parameter is the erased Vector")
    assert(lane.lanewiseVVWrong === MethodTypeDesc.of(v, v), "the misdescribe hook's wrong shape")
    assert(lane.lanewiseVI === MethodTypeDesc.of(v, int))
    assert(lane.lanewiseVIMasked === MethodTypeDesc.of(v, int, mask))
    assert(lane.integral().lanewiseBinaryV === MethodTypeDesc.of(v, binary, vector))
    assert(lane.integral().lanewiseBinaryI === MethodTypeDesc.of(v, binary, int))
    assert(lane.compareVV === MethodTypeDesc.of(mask, comparison, vector))
    assert(lane.compareVI === MethodTypeDesc.of(mask, comparison, int))
    assert(lane.blend === MethodTypeDesc.of(v, vector, mask))
  }

  test("the species constant a lane names follows its own width") {
    // Sixteen int lanes is 512 bits; the same count at a wider lane would name a wider species,
    // which is why the name is the lane's business and not a shared helper's.
    val lane = Lane.INT
    assert(lane.speciesField(0) === "SPECIES_PREFERRED")
    assert(lane.speciesField(2) === "SPECIES_64")
    assert(lane.speciesField(4) === "SPECIES_128")
    assert(lane.speciesField(8) === "SPECIES_256")
    assert(lane.speciesField(16) === "SPECIES_512")
  }

  test("every node type is emittable at exactly the lanes the table admits") {
    // The reachability claim VARKA-85 owes, as a table rather than as a random walk: for every
    // concrete node type, at every lane, either the IR refuses to build it or the emitter
    // produces a class that verifies. A lane arriving without an arm fails here in
    // milliseconds, which is what the claim is for.
    //
    // It is checked by enumeration rather than by making the fuzz generator lane-parametric.
    // The long lane's subset is twelve node types, which enumeration covers exhaustively where
    // a generator covers it by chance; and a lane-parametric `Shapes` is what VARKA-104 needs
    // for SQL-level shapes, not what this task needs for twelve.
    def instance(cls: Class[_], lane: LaneType): Option[VarkaVectorIR] = {
      val c = new ColumnRef(0, lane)
      val c1 = new ColumnRef(1, lane)
      val l = new LiteralSlot(0, lane)
      try Some(cls.getSimpleName match {
        case "ColumnRef" => c
        // Refused off the long and the int lane by its constructor, and on the int lane past 9
        // digits (VARKA-347 2.3).
        case "DecimalColumn" => new DecimalColumn(0, lane, 9)
        // A long-lane leaf by its record (VARKA-359), so refused at every other lane here.
        case "DecimalWord" =>
          require(lane == LaneType.LONG, "a decimal word is on the long lane")
          new DecimalWord(0, Word.LOW, 38)
        // The pair is no operand and no root, so it is emitted through the word that projects it.
        case "DecimalPair" =>
          require(lane == LaneType.LONG, "a decimal pair is on the long lane")
          new DecimalWord(0, Word.LOW, 38)
        case "LiteralSlot" => l
        case "IntArith" => new IntArith(IntOp.ADD, Overflow.WRAP, c, c1)
        case "IntNeg" => new IntNeg(Overflow.WRAP, c)
        case "InRanges" =>
          new InRanges(c, java.util.List.of(Integer.valueOf(-10), Integer.valueOf(10)))
        case "ConstDivide" => new ConstDivide(c, 12, ConstDivide.EXACT_DIVIDEND_BOUND)
        case "BoundedDivide" => BoundedDivide.of(c, 60, 3600)
        case "BitOp" => new BitOp(BitOpKind.USHR, c, c1)
        case "BitCount" => new BitCount(c)
        case "Greatest" => new Greatest(c, c1)
        case "Least" => new Least(c, c1)
        case "Compare" => new Compare(CompareOp.LT, c, c1)
        case "NullSafeEqual" => new NullSafeEqual(c, c1)
        case "BoolColumn" => new BoolColumn(0, lane)
        case "CondConst" => new CondConst(Truth.TRUE, lane)
        case "BoolCompare" => new BoolCompare(CompareOp.EQ, new BoolColumn(0, lane),
          new BoolColumn(1, lane))
        case "CondIf" => new CondIf(new BoolColumn(0, lane), new BoolColumn(1, lane),
          new BoolColumn(0, lane))
        case "BoolNullSafeEq" => new BoolNullSafeEq(new BoolColumn(0, lane),
          new BoolColumn(1, lane))
        case "CondValue" => new CondValue(new BoolColumn(0, lane), lane)
        case "NullValue" => new VarkaLeafNodes.NullValue(lane)
        case "BoolOutput" => new BoolOutput(new BoolColumn(0, lane))
        case "And" => new And(new IsNotNull(c), new IsNotNull(c1))
        case "Or" => new Or(new IsNotNull(c), new IsNotNull(c1))
        case "Not" => new Not(new IsNotNull(c))
        case "IsNotNull" => new IsNotNull(c)
        case "IsNull" => new IsNull(c)
        case "IfElse" => new IfElse(new IsNotNull(c), c, c1)
        case "GuardedDay" => new GuardedDay(c)
        case "GuardedRange" => new GuardedRange(c, -10, 10)
        // Always over a long child, whatever `lane` says: the node is an int value computed in
        // the long lane, so it is the one type that reaches the emitter from both rows below
        // and is emitted at the long species either way.
        case "NarrowLane" => new NarrowLane(new ColumnRef(0, LaneType.LONG))
        // Its mirror: always over an int child, a long value, emitted at the long species.
        case "WidenLane" => new WidenLane(new ColumnRef(0, LaneType.INT))
        // A decimal output is a long value's store whatever the row, emitted at the long lane.
        case "WidenDecimal" => new WidenDecimal(new ColumnRef(0, LaneType.LONG))
        // The pair's store: two long words, emitted at the long lane (VARKA-359).
        case "InterleaveDecimal" => new VarkaDecimalNodes.InterleaveDecimal(
          new ColumnRef(0, LaneType.LONG), new ColumnRef(1, LaneType.LONG))
        case "AddDays" => new AddDays(c, l)
        case "SubDays" => new SubDays(c, l)
        case "DateDiff" => new DateDiff(c, c1)
        case "DayOfWeek" => new DayOfWeek(c)
        case "WeekDay" => new WeekDay(c)
        case "DayOfWeekIso" => new DayOfWeekIso(c)
        case "NextDay" => new NextDay(c, l)
        case "ThursdayOf" => new ThursdayOf(c)
        case "AddMonths" => new AddMonths(c, l)
        case "MakeDate" => new MakeDate(c, l, l, true)
        case "Year" => new Year(c)
        case "Month" => new Month(c)
        case "DayOfMonth" => new DayOfMonth(c)
        case "Quarter" => new Quarter(c)
        case "DayOfYear" => new DayOfYear(c)
        case "LastDay" => new LastDay(c)
        case "TruncDate" => new TruncDate(c, TruncLevel.YEAR)
        case "TruncDateDynamic" => new TruncDateDynamic(c, c1)
        case "WeekOfYear" => new WeekOfYear(new ThursdayOf(c))
        // A floating lane's only: refused at both integral lanes, and emitted at DOUBLE below.
        case "MathUnary" => new MathUnary(MathFn.SQRT, c)
        case "Fma" => new Fma(c, l, c)
        case "FloatRemainder" => new FloatRemainder(c, c)
        // The plan refuses the long lane's at the unknown level these options carry (VARKA-30);
        // it is emitted at level 3 below.
        case "IntDivide" if lane == LaneType.LONG => return None
        case "IntDivide" => new IntDivide(DivKind.REM, Overflow.NULL, c, c1)
        // A field of the clock is the long lane's, refused at INT, and so is the remainder of two
        // 128-bit decimals.
        case "ClockField" => new ClockField(c, VarkaClockTurn.MINUTE)
        case "PairRemainder" =>
          new PairRemainder(DivKind.PMOD, Overflow.NULL, c, c1, c1, c, Word.LOW)
        case "TableLookup" => new TableLookup(new NarrowLane(new BitOp(BitOpKind.AND, c,
          new WordConst(1, LaneType.LONG))), java.util.List.of(0L, 1L))
        case "MathBinary" => new MathBinary(MathFn.POW, c, c)
        case "MathFinish" =>
          new MathFinish(MathFn.POW, new Compare(CompareOp.IEEE_LT, c, c), c, c, c)
        case "RoundToIntegral" => new RoundToIntegral(RoundMode.RINT, c)
        case "RoundToScale" => new RoundToScale(ScaleMode.HALF_UP, 2, c, ScaleOut.DOUBLE)
        case "CanonicalFloat" => CanonicalFloat.of(c)
        // A hash step on the lane's own primitive, and a canonical floating value's bits at the
        // integral lane of its width (VARKA-337).
        case "ToLocal" => new ToLocal(c, 0)
        case "ToInstant" => new ToInstant(c, 0, Resolve.EARLIER)
        case "ToInstantKept" => new ToInstantKept(c, c1, 0)
        case "HashStep" => new HashStep(if (lane == LaneType.INT) HashMix.MURMUR3_INT
          else HashMix.XXH64_LONG, c, c1)
        case "CanonicalBits" => new CanonicalBits(CanonicalFloat.of(new ColumnRef(0,
          if (lane == LaneType.INT) LaneType.FLOAT else LaneType.DOUBLE)))
        // An int converted to a floating lane (VARKA-343): a column to FLOAT in an int kernel,
        // and a bigint narrowed to INT, then to DOUBLE, in one driven at the long lane. A bigint's
        // own conversion is refused by the plan at the unknown level these options carry.
        case "ConvertLane" => if (lane == LaneType.INT) new ConvertLane(c, LaneType.FLOAT)
          else new ConvertLane(new NarrowLane(c), LaneType.DOUBLE)
        // A view of the column's bits at the floating lane of its width (VARKA-345).
        case "ReinterpretLane" => new ReinterpretLane(c,
          if (lane == LaneType.INT) LaneType.FLOAT else LaneType.DOUBLE)
        case "CrossLane" => new CrossLane(new IsNotNull(c), LaneType.DOUBLE)
        // Long-lane only by their records (VARKA-360); the product is lowered at emission.
        case "WordConst" => new BitOp(BitOpKind.SHR, c, new WordConst(63, lane))
        case "WideMul" => new WideMul(c, c1, Word.HIGH, false)
        // A bound of one word and k = 6, whose network is within the height budget (363a).
        case "ScaleDown" => new ScaleDown(java.util.List.of(c, c1), 6,
          java.math.BigInteger.ONE.shiftLeft(64).subtract(java.math.BigInteger.ONE),
          ScaleRound.HALF_UP, 0)
        case "PairMul" => new PairMul(c, c1, c1, c, 2, 1, false)
        case other => fail(s"no instance recipe for $other; a node type was added")
      }) catch {
        // The IR's own refusal: a calendar node over a wider child cannot be built at all.
        case _: IllegalArgumentException => None
      }
    }
    val types = concreteNodeTypes(classOf[VarkaVectorIR]).toSeq.sortBy(_.getSimpleName)
    val buildable = for {
      lane <- Seq(LaneType.INT, LaneType.LONG)
      cls <- types
      node <- instance(cls, lane)
    } yield {
      // Its validity's and overflow check's shapes, for the records no grammar draws (VARKA-489).
      VarkaNodePropsSuite.assertValidityShape(node)
      VarkaNodePropsSuite.assertOverflowCheckShape(node)
      // A `WeekOfYear` needs its `ThursdayOf`; both are int-only, and the guarded day's range
      // check means a bare column root would decline rather than emit, so it is wrapped.
      val roots = Seq[VarkaVectorIR](node)
      val bytes = VarkaLoopEmitter.emit(s"VarkaReach${cls.getSimpleName}$lane",
        roots.asJava, 2, 1, null, null, VarkaMatrix.base)
      val problems = VarkaEmitterTestSupport.verify(bytes).asScala
      assert(problems.isEmpty, s"${cls.getSimpleName} at $lane: ${problems.mkString("; ")}")
      (lane, cls.getSimpleName)
    }
    val atLong = buildable.filter(_._1 == LaneType.LONG).map(_._2).toSet
    val atInt = buildable.filter(_._1 == LaneType.INT).map(_._2).toSet
    assert(atInt + "MathUnary" + "MathBinary" + "MathFinish" + "Fma" + "FloatRemainder" +
      "TableLookup" +
      "RoundToIntegral" + "RoundToScale" +
      "CanonicalFloat" ===
      types.map(_.getSimpleName).toSet - "DecimalWord" - "DecimalPair" - "WideMul" -
        "WordConst" - "ScaleDown" - "PairMul" - "PairRemainder" - "ClockField" - "ToLocal" -
        "ToInstant" - "ToInstantKept",
      "every integral node type is emittable at INT but the decimal word and its pair, the " +
        "wide product, the word constant, the scale-down, the pair product, the pair " +
        "remainder, the field of the clock and the zone nodes")
    val longDivide = new IntDivide(DivKind.QUOT, Overflow.FAIL, longCol,
      new ColumnRef(1, LaneType.LONG))
    VarkaNodePropsSuite.assertValidityShape(longDivide)
    VarkaNodePropsSuite.assertOverflowCheckShape(longDivide)
    val longDivideBytes = VarkaLoopEmitter.emit("VarkaReachIntDivideAtLevel3",
      java.util.List.of[VarkaVectorIR](longDivide), 2, 0, null, null,
      VarkaMatrix.base.withUseAVX(VarkaEmitOptions.AVX512_LEVEL))
    assert(VarkaEmitterTestSupport.verify(longDivideBytes).isEmpty, "IntDivide at LONG verifies")
    val sqrt = new MathUnary(MathFn.SQRT, new ColumnRef(0, LaneType.DOUBLE))
    val sqrtBytes = VarkaLoopEmitter.emit("VarkaReachMathUnaryDOUBLE",
      java.util.List.of[VarkaVectorIR](sqrt), 1, 0, null, null, VarkaMatrix.base)
    assert(VarkaEmitterTestSupport.verify(sqrtBytes).isEmpty, "MathUnary at DOUBLE verifies")
    val fd = new ColumnRef(0, LaneType.DOUBLE)
    val fmaBytes = VarkaLoopEmitter.emit("VarkaReachFmaDOUBLE",
      java.util.List.of[VarkaVectorIR](new Fma(fd, fd, new ColumnRef(1, LaneType.DOUBLE))), 2, 0,
      null, null, VarkaMatrix.base)
    assert(VarkaEmitterTestSupport.verify(fmaBytes).isEmpty, "Fma at DOUBLE verifies")
    // A two-operand call unrolls over a baked lane count, so it is emitted at eight lanes; under
    // an option that bakes none (validityByWidth=false) the plan refuses the call, as
    // `VarkaMathExactSuite`'s emitting tests assume, and only the emission is passed over.
    val pow = new MathBinary(MathFn.POW, fd, new ColumnRef(1, LaneType.DOUBLE))
    val finish = new MathFinish(MathFn.POW,
      new Compare(CompareOp.IEEE_LT, fd, new ColumnRef(1, LaneType.DOUBLE)), pow, fd,
      new ColumnRef(1, LaneType.DOUBLE))
    val powOptions = VarkaMatrix.base.withLanesOverride(8)
    if (Lane.emitLanes(powOptions, Lane.DOUBLE) != 0) {
      val powBytes = VarkaLoopEmitter.emit("VarkaReachMathBinaryDOUBLE",
        java.util.List.of[VarkaVectorIR](pow), 2, 0, null, null, powOptions)
      assert(VarkaEmitterTestSupport.verify(powBytes).isEmpty, "MathBinary at DOUBLE verifies")
      val finishBytes = VarkaLoopEmitter.emit("VarkaReachMathFinishDOUBLE",
        java.util.List.of[VarkaVectorIR](finish), 2, 0, null, null, powOptions)
      assert(VarkaEmitterTestSupport.verify(finishBytes).isEmpty, "MathFinish at DOUBLE verifies")
    }
    // The floating records, which the loop cannot build at an integral lane: their validity's
    // and overflow check's shapes at DOUBLE (VARKA-489).
    Seq[VarkaVectorIR](sqrt, new Fma(fd, fd, new ColumnRef(1, LaneType.DOUBLE)), pow, finish,
      new RoundToIntegral(RoundMode.RINT, fd), CanonicalFloat.of(fd),
      new RoundToScale(ScaleMode.HALF_UP, 2, fd, ScaleOut.DOUBLE),
      new FloatRemainder(fd, new ColumnRef(1, LaneType.DOUBLE)))
      .foreach { n =>
        VarkaNodePropsSuite.assertValidityShape(n)
        VarkaNodePropsSuite.assertOverflowCheckShape(n)
      }
    // The subset VARKA-85.md 3.1 names, and nothing else: a calendar node at the long lane
    // is refused by its constructor, which is why it never reaches the emitter.
    assert(atLong === Set("ColumnRef", "LiteralSlot", "IntArith", "IntNeg", "Greatest", "Least",
      "Compare", "NullSafeEqual", "And", "Or", "Not", "IsNotNull", "IsNull", "IfElse",
      "ConstDivide",
      "BoolColumn", "CondConst", "BoolCompare", "CondIf", "BoolNullSafeEq", "CondValue",
      "BoolOutput", "GuardedRange", "NarrowLane", "WidenLane", "BitOp", "BitCount",
      "DecimalColumn", "DecimalWord", "DecimalPair", "NullValue", "WidenDecimal",
      "InterleaveDecimal", "ConvertLane", "CrossLane",
      "HashStep", "CanonicalBits", "ReinterpretLane", "WideMul", "WordConst", "ScaleDown",
      "PairMul", "PairRemainder", "ClockField", "TableLookup", "ToLocal", "ToInstant",
      "ToInstantKept"),
      "the long lane serves the lane-generic subset, VARKA-88's division, VARKA-102's guard, " +
        "the two conversions, which build over the other lane's child whatever the row, " +
        "VARKA-335's bitwise operations, VARKA-336's null-safe equality, VARKA-460's " +
        "condition as a value, VARKA-27's boolean output, VARKA-347's decimal column, " +
        "VARKA-157's decimal output, VARKA-343's conversion to the double lane and VARKA-333's " +
        "null leaf, VARKA-337's hash step and floating bits, VARKA-345's reinterpretation, " +
        "VARKA-360's wide product and word constant, VARKA-682's local time " +
        "and VARKA-690's way back, and VARKA-879's field of the clock")
  }

  test("a narrowing is an int over a long child, and a kernel that holds one is driven at the " +
      "long lane, at a root or under another node") {
    // `VARKA-102.md` 8.3 and VARKA-28: the node answers INT for its value and LONG for the
    // lane its kernel is driven at, and refuses an int child where it is built (there is nothing
    // to narrow). At a root nothing else reads it narrows at the store; under another node it
    // converts where it is, and the kernel holds both lanes.
    val narrowed = new NarrowLane(longCol)
    assert(narrowed.laneType() === LaneType.INT)
    assert(VarkaKernelPlan.emissionLane(narrowed, VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    assert(VarkaKernelPlan.emissionLane(longCol, VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    assert(VarkaKernelPlan.emissionLane(intCol, VarkaEmitOptions.DEFAULTS) === LaneType.INT)
    assert(VarkaVectorIR.canonical(narrowed) ===
      s"(narrow:INT ${VarkaVectorIR.canonical(longCol)})")
    val overInt = intercept[IllegalArgumentException](new NarrowLane(intCol))
    assert(overInt.getMessage.contains("narrowLane takes a child on a lane wider than INT"),
      overInt.getMessage)
    val interior = new IntArith(IntOp.ADD, Overflow.WRAP, narrowed, intLit)
    assert(VarkaKernelPlan.emissionLane(interior, VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    VarkaLoopEmitter.emit("VarkaInteriorNarrowKernel", Seq[VarkaVectorIR](interior).asJava,
      1, 1, null, null, VarkaMatrix.base)
  }

  test("a baked lane count has both a species constant and a validity helper pair") {
    // The two facts a baked width needs, checked together because they are different
    // questions: `SPECIES_<bits>` is a field the Vector API declares, and `validityBitsAt<n>`
    // is a method VarkaVectorSupport declares. At the int lane the two sets coincide at 2, 4,
    // 8 and 16; at the long lane they do not - one 64-bit lane is `SPECIES_64`, which exists,
    // while `validityBitsAt1` does not. Baking that width produced a class that verified and
    // threw NoSuchMethodError on its first masked batch, so this test is the one that has to
    // fail when the two are confused again.
    val helperCounts = Set(2, 4, 8, 16)
    val supportMethods = classOf[VarkaVectorSupport].getDeclaredMethods.map(_.getName).toSet
    for (n <- helperCounts) {
      assert(supportMethods.contains(s"validityBitsAt$n") &&
        supportMethods.contains(s"orValidityBitsAt$n"),
        s"VarkaVectorSupport is missing the pair this test assumes for $n lanes")
    }
    // Every width the options accept - 0, meaning no override, and the powers of two.
    for (lane <- Seq(Lane.INT, Lane.LONG);
         n <- Seq(0, 1, 2, 4, 8, 16, 32)) {
      val baked = VarkaLoopEmitter.emitLanesForTest(
        VarkaMatrix.base.withLanesOverride(n), lane)
      assert(baked == 0 || (lane.hasSpecies(baked) && helperCounts.contains(baked)),
        s"$lane baked $baked lanes for an override of $n, without both a species constant " +
          "and a validity pair")
    }
    // The case that shipped broken, named rather than left to the loop: one 64-bit lane has a
    // species and no helpers, so it must not be baked.
    assert(VarkaLoopEmitter.emitLanesForTest(
      VarkaMatrix.base.withLanesOverride(1), Lane.LONG) === 0)
    assert(Lane.LONG.hasSpecies(1), "SPECIES_64 is one long lane")
  }

  test("a long-lane shape emits a class that verifies") {
    // Step 3 gave the emitter a lane descriptor and left it pinned to the int lane; step 4
    // reads the lane from the roots, so this shape is emitted against LongVector. The bytes
    // are put through the Class-File API's own verifier rather than merely produced: a wrong
    // descriptor - the int form of `broadcast`, a species constant the class does not have -
    // is a class that loads and then fails, which a test that only called emit would miss.
    for (lanes <- Seq(2, 8)) {
      val options = VarkaMatrix.base.withLanesOverride(lanes)
      val bytes = VarkaLoopEmitter.emit("VarkaLongLaneKernel", Seq[VarkaVectorIR](longCol).asJava,
        1, 0, null, null, options)
      val problems = VarkaEmitterTestSupport.verify(bytes).asScala
      assert(problems.isEmpty, s"$lanes long lanes: ${problems.mkString("; ")}")
    }
  }

  test("a kernel called through the other lane's entry point says so") {
    // One emitted class is one species, so the two `run` forms are not interchangeable: the
    // wide one carries the second scalar array a 64-bit literal needs, and the narrow one does
    // not. Both are interface defaults that throw, so a caller that picks the wrong one gets a
    // sentence naming the lane rather than an AbstractMethodError from the verifier.
    val loader = new VarkaGeneratedClassLoader(getClass.getClassLoader)
    try {
      def kernel(root: VarkaVectorIR, name: String): VarkaFusedKernel = {
        val bytes = VarkaLoopEmitter.emit(name, Seq(root).asJava, 1, 0, null, null,
          VarkaMatrix.base)
        loader.defineGeneratedClass(name, bytes)
        loader.loadClass(name).getConstructor().newInstance().asInstanceOf[VarkaFusedKernel]
      }
      val wide = intercept[UnsupportedOperationException] {
        kernel(longCol, "VarkaWrongOverloadLong").run(Array(0L), Array(0L), Array(0),
          Array(0L), Array(0L), Array.empty[Int], 0)
      }
      assert(wide.getMessage.contains("64-bit-lane kernel"), wide.getMessage)
      val narrow = intercept[UnsupportedOperationException] {
        kernel(intCol, "VarkaWrongOverloadInt").run(Array(0L), Array(0L), Array(0),
          Array(0L), Array(0L), Array.empty[Int], Array.empty[Long], 0)
      }
      assert(narrow.getMessage.contains("32-bit-lane kernel"), narrow.getMessage)
    } finally {
      loader.release()
    }
  }

  test("an emission whose roots disagree on their lane is refused") {
    // One emitted class is one species: its loop, its epilogue and its stores are all that
    // width, so two roots on different lanes are two kernels rather than one. The IR's own
    // constructors stop a mixed *tree*; this is the other door, two well-formed trees handed
    // to one emission.
    val e = intercept[IllegalArgumentException] {
      VarkaLoopEmitter.emit("VarkaMixedLaneKernel",
        Seq[VarkaVectorIR](intCol, longCol).asJava, 1, 0, null, null, VarkaMatrix.base)
    }
    // An invariant of the emitter's: Spark's INTERNAL_ERROR around the site's text (VARKA-314).
    assert(VarkaErrors.siteText(e) === "outputs mix lanes: INT and LONG", e.getMessage)
  }
}
