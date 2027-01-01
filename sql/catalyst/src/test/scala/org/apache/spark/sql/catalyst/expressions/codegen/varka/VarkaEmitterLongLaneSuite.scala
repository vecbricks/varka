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

import java.lang.foreign.{Arena, ValueLayout}

import scala.jdk.CollectionConverters._

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.{
  Greatest, IfElse, Least}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.{
  And, Compare, IsNotNull, Not, Or}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.{
  ConvertLane, GuardedRange, NarrowLane, WidenLane}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.{IntArith, IntNeg}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.{
  ColumnRef, LiteralSlot}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMethodNames.{isEpilogue, isLoop}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR._

/**
 * The 64-bit lane: the long matrix against the reference evaluator at both widths, the narrowing
 * root that stores four bytes a row, and the range guard that makes an out-of-range lane a decline
 * rather than a wrap.
 */
class VarkaEmitterLongLaneSuite extends VarkaEmitterTestBase with VarkaOwnJvm {

  test("the long lane computes what the reference says, at both its widths") {
    // VARKA-85 step 4's proof: the lane-generic subset of the IR emitted against LongVector and
    // run over 64-bit buffers, at the long lane's own 2 and 8 counts - 128 and 512 bits, the
    // same two widths the int matrix uses at 4 and 16. The values straddle the int range on
    // purpose: `1L << 40` and its neighbours are numbers a 32-bit lane cannot hold, so a
    // kernel that had silently kept int descriptors would differ on the first row rather than
    // agreeing by accident.
    val col = new ColumnRef(0, LaneType.LONG)
    val col1 = new ColumnRef(1, LaneType.LONG)
    val lit = new LiteralSlot(0, LaneType.LONG)
    val lits = Array(3L << 32)
    def values(c: Int, i: Int): Long = (1L << 40) + i.toLong * (c + 1) * (1L << 20) - (i % 5)
    val cases: Seq[(String, Seq[VarkaVectorIR])] = Seq(
      "a column, copied" -> Seq(col),
      "a literal, broadcast" -> Seq(lit),
      "wrapping add, subtract and multiply" -> Seq(
        new IntArith(IntOp.ADD, Overflow.WRAP, col, col1),
        new IntArith(IntOp.SUB, Overflow.WRAP, col, lit),
        new IntArith(IntOp.MUL, Overflow.WRAP, col, col1)),
      "checked add and subtract" -> Seq(
        new IntArith(IntOp.ADD, Overflow.FAIL, col, lit),
        new IntArith(IntOp.SUB, Overflow.FAIL, col1, lit)),
      "try_add and try_subtract" -> Seq(
        new IntArith(IntOp.ADD, Overflow.NULL, col, col1),
        new IntArith(IntOp.SUB, Overflow.NULL, col, col1)),
      "negate, wrapping and checked" -> Seq(
        new IntNeg(Overflow.WRAP, col), new IntNeg(Overflow.FAIL, col1)),
      "the hull ops" -> Seq(new Greatest(col, col1), new Least(col, lit)),
      "a conditional over a comparison" -> Seq(
        new IfElse(new Compare(CompareOp.LT, col, col1), col, lit)),
      "every comparison as a selection root" -> Seq(
        new Compare(CompareOp.LT, col, col1), new Compare(CompareOp.GE, col, lit)),
      "three-valued logic over the comparisons" -> Seq(
        new And(new Compare(CompareOp.GT, col, lit), new IsNotNull(col1)),
        new Or(new Not(new Compare(CompareOp.EQ, col, col1)), new IsNotNull(col))))
    for (lanes <- Seq(2, 8); (name, roots) <- cases) {
      checkLongMatrix(roots, 2, lits, Seq(1, 7, 64, 129), combos(2), values, name, Some(lanes))
    }
  }

  test("a long-lane chain past 16 levels emits to 64 by default where the long vector is 256 " +
      "bits or wider, and stops at 16 at 128 bits (VARKA-697)") {
    // The auto cap of a tree of the long lane alone follows the long vector's width
    // (VarkaEmitBudget.chainDepthCap): a fused BIGINT chain was measured 4.4 to 7.6 times faster
    // than Spark's row path to depth 64 at 256 bits and slower than it at 128 bits at depth 16
    // already (VARKA-620.md 9). The lane count is pinned, so the verdicts are the same on any
    // host: four and eight long lanes are 256 and 512 bits, two are 128. The cap is pinned to
    // auto and the baked width to on, since a matrix configuration that sets a cap or bakes no
    // lane count (the kernel then runs at the host's width) decides the verdicts itself. So is
    // the byte budget, to its default: without one (methodByteBudget 0) a kernel is capped at
    // MAX_FUSED_NODES ops, a size bound and not the depth cap, and it refuses the 65-level chain
    // first, under its own name (VarkaEmitterContractSuite states that cap).
    val col = new ColumnRef(0, LaneType.LONG)
    val col1 = new ColumnRef(1, LaneType.LONG)
    val lit = new LiteralSlot(0, LaneType.LONG)
    // An odd multiplier: every level keeps all 64 bits of the wrapped value, so a level lost or
    // computed at 32 bits changes the answer.
    val lits = Array(1000003L)
    def values(c: Int, i: Int): Long = (1L << 40) + i.toLong * (c + 1) * (1L << 20) - (i % 5)
    def chain(depth: Int): VarkaVectorIR =
      (0 until depth).foldLeft[VarkaVectorIR](col) { (n, k) =>
        k % 3 match {
          case 0 => new IntArith(IntOp.ADD, Overflow.WRAP, n, col1)
          case 1 => new IntArith(IntOp.MUL, Overflow.WRAP, n, lit)
          case _ => new IntArith(IntOp.SUB, Overflow.WRAP, n, col1)
        }
      }
    val auto = VarkaMatrix.base.withMaxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH)
      .withValidityByWidth(true).withChainCapLongBits(0)
      .withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
    def fits(root: VarkaVectorIR, options: VarkaEmitOptions): Boolean =
      VarkaLoopEmitter.fitsBudgets(java.util.List.of[VarkaVectorIR](root), 2, options)
    // The emitter and the compiler's mirror both refuse the chain, the emitter naming the cap.
    def refused(depth: Int, options: VarkaEmitOptions, cap: Int): Unit = {
      assert(!fits(chain(depth), options), s"depth $depth")
      val e = intercept[IllegalArgumentException](emitMulti(Seq(chain(depth)), 2, 1, options))
      assert(e.getMessage.contains(s"MAX_CHAIN_DEPTH=$cap"), e.getMessage)
    }
    // Both accept it, and the kernel answers what the reference says.
    def served(depth: Int, lanes: Int, options: VarkaEmitOptions): Unit = {
      assert(fits(chain(depth), options.withLanesOverride(lanes)), s"depth $depth")
      checkLongMatrix(Seq(chain(depth)), 2, lits, Seq(1, 7, 64, 129), combos(2), values,
        s"a long chain $depth deep at $lanes lanes", Some(lanes), options)
    }
    for (lanes <- Seq(4, 8)) {
      val wide = auto.withLanesOverride(lanes)
      assert(VarkaEmitBudget.longVectorBits(wide) === lanes * 64)
      served(17, lanes, auto)
      served(VarkaEmitBudget.LONG_LANE_MAX_CHAIN_DEPTH, lanes, auto)
      refused(VarkaEmitBudget.LONG_LANE_MAX_CHAIN_DEPTH + 1, wide, 64)
      // An explicit cap is the cap at this width too: 16 refuses the 17th level.
      served(16, lanes, auto.withMaxChainDepth(16))
      refused(17, wide.withMaxChainDepth(16), 16)
    }
    val narrow = auto.withLanesOverride(2)
    assert(VarkaEmitBudget.longVectorBits(narrow) === 128)
    served(16, 2, auto)
    refused(17, narrow, 16)
    // And an explicit cap past 16 is honoured at 128 bits, where auto gives 16.
    served(20, 2, auto.withMaxChainDepth(20))
    refused(21, narrow.withMaxChainDepth(20), 20)
  }

  test("a fold of conjuncts is held to the chain cap conjunct by conjunct, the emitter and " +
      "the compiler's mirror alike (VARKA-697)") {
    // VarkaEmitBudget.chainDepthExcess: each conjunct under a condition root's And nodes is held
    // to the cap of its own values at its own height, a lifted one (every compared value a
    // widening) read below the widenings, and the fold's And levels to 16. Catches: the cap
    // taken of the whole fold, a tree of two lanes; the widening or an And level counted
    // against a conjunct; a mixed comparison read as a lifted one; and the analysis and
    // fitsBudgets drifting apart. The byte budget is pinned to its default: the folds here hold
    // over 130 ops, and without a byte budget a kernel is capped at MAX_FUSED_NODES of them,
    // whatever its depth.
    val auto = VarkaMatrix.base.withMaxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH)
      .withValidityByWidth(true).withChainCapLongBits(0)
      .withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
    val lit = new LiteralSlot(0, LaneType.LONG)
    val intLit = new LiteralSlot(1, LaneType.INT)
    def chain(lane: LaneType, column: Int, levels: Int): VarkaVectorIR =
      (0 until levels).foldLeft[VarkaVectorIR](new ColumnRef(column, lane))((n, _) =>
        new IntArith(IntOp.ADD, Overflow.WRAP, n, new ColumnRef(column + 1, lane)))
    // A conjunct `levels` high on the long lane: a BIGINT one, and an int one lifted to it.
    def long(levels: Int): Cond =
      new Compare(CompareOp.GT, chain(LaneType.LONG, 0, levels - 1), lit)
    def lifted(levels: Int): Cond = new Compare(CompareOp.GT,
      new WidenLane(chain(LaneType.INT, 2, levels - 1), LaneType.LONG),
      new WidenLane(intLit, LaneType.LONG))
    def verdict(root: VarkaVectorIR, options: VarkaEmitOptions): Option[String] = {
      val fits = VarkaLoopEmitter.fitsBudgets(java.util.List.of[VarkaVectorIR](root), 4, options)
      val refusal = try {
        emitMulti(Seq(root), 4, 2, options)
        None
      } catch {
        case e: IllegalArgumentException => Some(e.getMessage)
      }
      assert(fits === refusal.isEmpty, s"the mirror says $fits, the emitter $refusal")
      refusal
    }
    def refused(root: VarkaVectorIR, options: VarkaEmitOptions, cap: Int): Unit =
      assert(verdict(root, options).exists(_.contains(s"MAX_CHAIN_DEPTH=$cap")), s"cap $cap")
    for (lanes <- Seq(2, 4)) {
      val options = auto.withLanesOverride(lanes)
      val longCap = if (lanes == 2) 16 else 64
      assert(verdict(new And(long(longCap), lifted(64)), options).isEmpty, lanes)
      assert(verdict(new And(lifted(64), new And(long(longCap), long(2))), options).isEmpty)
      refused(new And(long(longCap + 1), lifted(2)), options, longCap)
      refused(new And(long(2), lifted(65)), options, 64)
      // A comparison of a BIGINT value with a widened int one is a tree of two lanes, as it is
      // alone: 16 at two lanes, 32 at four (VARKA-671).
      val mixedCap = if (lanes == 2) 16 else 32
      def mixed(levels: Int): Cond = new Compare(CompareOp.GT,
        chain(LaneType.LONG, 0, levels - 1), new WidenLane(intLit, LaneType.LONG))
      assert(verdict(new And(mixed(mixedCap), long(2)), options).isEmpty, lanes)
      assert(verdict(mixed(mixedCap), options).isEmpty, lanes)
      refused(new And(mixed(mixedCap + 1), long(2)), options, mixedCap)
      refused(mixed(mixedCap + 1), options, mixedCap)
      // An explicit cap is every conjunct's.
      refused(new And(long(18), lifted(2)), options.withMaxChainDepth(17), 17)
      assert(verdict(new And(long(17), lifted(17)), options.withMaxChainDepth(17)).isEmpty)
      // The fold's own levels: 16 Ands over a conjunct fit, 17 do not.
      def fold(levels: Int): Cond =
        (0 until levels).foldLeft[Cond](long(2))((c, _) => new And(c, long(3)))
      assert(verdict(fold(16), options).isEmpty, lanes)
      refused(fold(17), options, 16)
    }
  }

  test("the default chain cap follows the width for a tree of the long lane, alone, beside the " +
      "int one or beside the int and the double one, and for no other (VARKA-697, VARKA-671, " +
      "VARKA-670)") {
    // The int lane keeps 64 at every width (VARKA-629). The narrow lanes, FLOAT and DOUBLE keep
    // 16: no depth benchmark measured them, and DOUBLE's vector being as wide as the long one
    // does not make the BIGINT reading its own. A tree of the int and the long lane has 32 from
    // 256 bits up, whichever lane its root is on. One of those two and DOUBLE, months_between's
    // lanes, has 32 at 256 bits alone, the one width with a reading of it. A tree with any other
    // lane in it, or with DOUBLE and only one of the two, keeps 16.
    // Catches: a rule that reads the root's lane, or that asks only whether the long lane is
    // there, which would admit a chain of DOUBLEs beside a BIGINT.
    val auto = VarkaMatrix.base.withMaxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH)
      .withValidityByWidth(true).withChainCapLongBits(0)
    def greatests(lane: LaneType): VarkaVectorIR =
      (0 until 3).foldLeft[VarkaVectorIR](new ColumnRef(0, lane))(
        (n, _) => new Greatest(n, new ColumnRef(1, lane)))
    val long = greatests(LaneType.LONG)
    val widened = new Greatest(long, new WidenLane(new ColumnRef(2, LaneType.INT), LaneType.LONG))
    val narrowed = new NarrowLane(long, LaneType.INT)
    val unmeasured = Seq[VarkaVectorIR](
      new Greatest(long, new WidenLane(new ColumnRef(2, LaneType.SHORT), LaneType.LONG)),
      new Greatest(widened, new WidenLane(new ColumnRef(3, LaneType.SHORT), LaneType.LONG)),
      new ConvertLane(widened, LaneType.FLOAT), new ConvertLane(long, LaneType.DOUBLE),
      new ConvertLane(new ColumnRef(0), LaneType.DOUBLE))
    val three = new ConvertLane(widened, LaneType.DOUBLE)
    assert(widened.laneType() == LaneType.LONG && narrowed.laneType() == LaneType.INT)
    for (lanes <- Seq(2, 4, 8)) {
      val options = auto.withLanesOverride(lanes)
      def cap(root: VarkaVectorIR): Int = VarkaEmitBudget.chainDepthCap(options, root)
      assert(cap(greatests(LaneType.INT)) === VarkaEmitBudget.INT_LANE_MAX_CHAIN_DEPTH, lanes)
      for (lane <- Seq(LaneType.BYTE, LaneType.SHORT, LaneType.FLOAT, LaneType.DOUBLE)) {
        assert(cap(greatests(lane)) === VarkaEmitBudget.MAX_CHAIN_DEPTH, s"$lane at $lanes lanes")
      }
      for (root <- unmeasured) {
        assert(cap(root) === VarkaEmitBudget.MAX_CHAIN_DEPTH, s"$root at $lanes lanes")
      }
      assert(cap(widened) === (if (lanes == 2) 16 else 32), lanes)
      assert(cap(narrowed) === (if (lanes == 2) 16 else 32), lanes)
      assert(cap(three) === (if (lanes == 4) 32 else 16), lanes)
      assert(cap(long) === (if (lanes == 2) 16 else 64), lanes)
      // An explicit cap is every tree's, at every width.
      for (root <- Seq(long, widened, three, greatests(LaneType.INT),
          greatests(LaneType.DOUBLE))) {
        assert(VarkaEmitBudget.chainDepthCap(options.withMaxChainDepth(24), root) === 24)
      }
    }
    // With no lane count baked the kernel runs at this JVM's own width, and the cap reads that.
    val unbaked = auto.withValidityByWidth(false).withLanesOverride(2)
    assert(VarkaEmitBudget.longVectorBits(unbaked) === Lane.LONG.preferredLanes * 64)
  }

  /**
   * Values that put the 64-bit sign test under load: both extremes, their neighbours, zero,
   * and magnitudes an int lane cannot hold - so a lowering that had kept 32-bit descriptors
   * disagrees on value as well as on overflow.
   */
  private def extremeLong(col: Int, i: Int): Long = {
    val vs = Array(Long.MaxValue, Long.MinValue, Long.MaxValue - 1, Long.MinValue + 1, 0L, 1L,
      -1L, 1L << 40, -(1L << 40), Int.MaxValue.toLong + 1L, Long.MaxValue / 2,
      Long.MinValue / 2)
    vs((i + col * 5) % vs.length)
  }

  /** The same spread, kept small enough that no add or subtract over two of them overflows. */
  private def smallLong(col: Int, i: Int): Long = {
    val vs = Array(0L, 1L, -1L, 7L, -7L, 1L << 20, -(1L << 20), 1L << 40, -(1L << 40))
    vs((i + col * 3) % vs.length)
  }

  test("long WRAP and NULL arithmetic match the reference over the extremes, and long FAIL " +
      "matches wherever it does not have to decline") {
    // The int lane's overflow matrix, re-run at 64 bits. Until this existed the long matrix
    // drove the checked and nulling modes over values far from either extreme, so the sign
    // test they exist for never fired once: every row took the non-overflowing path, and a
    // lowering that tested the wrong half of a 64-bit operand would have passed.
    val a = new ColumnRef(0, LaneType.LONG)
    val b = new ColumnRef(1, LaneType.LONG)
    val lengths = Seq(0, 1, 7, 17, 64, 129)
    val noLits = Array.empty[Long]
    for (lanes <- Seq(2, 8)) {
      // WRAP and NULL are total over any input - one wraps, the other nulls the overflowing
      // lane - so both leave the batch computed and the extremes are fair game.
      for (mode <- Seq(Overflow.WRAP, Overflow.NULL); op <- Seq(IntOp.ADD, IntOp.SUB)) {
        checkLongMatrix(Seq(new IntArith(op, mode, a, b)), 2, noLits, lengths, combos(2),
          extremeLong, s"$op $mode over the long extremes", Some(lanes))
      }
      checkLongMatrix(Seq(new IntArith(IntOp.MUL, Overflow.WRAP, a, b)), 2, noLits, lengths,
        combos(2), extremeLong, "MUL WRAP over the long extremes", Some(lanes))
      // Negation's own extreme: `-Long.MinValue` is `Long.MinValue`, which WRAP publishes and
      // the checked form refuses.
      checkLongMatrix(Seq[VarkaVectorIR](new IntNeg(Overflow.WRAP, a)), 1, noLits, lengths,
        combos(1), extremeLong, "neg WRAP over the long extremes", Some(lanes))
      // A bigint's `abs` (VARKA-104): `abs(Long.MinValue)` is itself in the legacy mode.
      checkLongMatrix(Seq[VarkaVectorIR](new IntNeg(Overflow.WRAP, a, true)), 1, noLits,
        lengths, combos(1), extremeLong, "abs WRAP over the long extremes", Some(lanes))
      // FAIL condemns the batch instead of answering it, so its matrix arm runs over operands
      // no add or subtract can push out of range; the status assertion inside the matrix is
      // then the claim that it did not condemn one anyway.
      for (op <- Seq(IntOp.ADD, IntOp.SUB)) {
        checkLongMatrix(Seq(new IntArith(op, Overflow.FAIL, a, b)), 2, noLits, lengths,
          combos(2), smallLong, s"$op FAIL inside the long range", Some(lanes))
      }
      checkLongMatrix(Seq[VarkaVectorIR](new IntNeg(Overflow.FAIL, a)), 1, noLits, lengths,
        combos(1), smallLong, "neg FAIL inside the long range", Some(lanes))
      checkLongMatrix(Seq[VarkaVectorIR](new IntNeg(Overflow.FAIL, a, true)), 1, noLits,
        lengths, combos(1), smallLong, "abs FAIL inside the long range", Some(lanes))
    }
    // Two refusals at this lane: a checked multiply has no correct emission here - the 128-bit
    // product VARKA-104 needs is missing - and `try_negative` guards its operand rather than
    // negating in a NULL mode, so a NULL negate is a shape nothing produces and is refused
    // rather than lowered into a plain one.
    for (mode <- Seq(Overflow.FAIL, Overflow.NULL)) {
      val refused = intercept[IllegalArgumentException] {
        emitMulti(Seq[VarkaVectorIR](new IntArith(IntOp.MUL, mode, a, b)), 2, 0)
      }
      assert(refused.getMessage.contains("checked multiply"), s"$mode: ${refused.getMessage}")
    }
    val refusedNeg = intercept[IllegalArgumentException] {
      emitMulti(Seq[VarkaVectorIR](new IntNeg(Overflow.NULL, a)), 1, 0)
    }
    assert(refusedNeg.getMessage.contains("IntNeg has no NULL mode"), refusedNeg.getMessage)
  }

  test("a long FAIL lane that overflows condemns the batch - in a loop lane, in an " +
      "epilogue lane, not under a null, and not with the check off") {
    val root = new IntArith(IntOp.ADD, Overflow.FAIL,
      new ColumnRef(0, LaneType.LONG), new ColumnRef(1, LaneType.LONG))
    val (kernel, loader) = load(emitMulti(Seq[VarkaVectorIR](root), 2, 0))
    val (kernelOff, loaderOff) = load(emitMulti(Seq[VarkaVectorIR](root), 2, 0, checkOff))
    try {
      val arena = Arena.ofConfined()
      try {
        // Lane `at` overflows on the sum and every other lane is a small pair. The overflow is
        // one an int lane would not see: `Long.MaxValue + 1` is in range for the narrower type
        // and out of range here, so a kernel left testing 32-bit signs reports nothing.
        def left(at: Int)(i: Int): Long = if (i == at) Long.MaxValue else i % 5
        def right(at: Int)(i: Int): Long = if (i == at) 1L else i % 3
        def status(k: VarkaFusedKernel, length: Int, at: Int,
            nullL: Int => Boolean, nullR: Int => Boolean): Int = {
          val l = makeLongInput(arena, length, nullL, left(at), poisonNulls = false)
          val r = makeLongInput(arena, length, nullR, right(at), poisonNulls = false)
          val out = makeLongOutput(arena, length)
          k.run(Array(l.data.address(), r.data.address()),
            Array(l.validityAddress(length), r.validityAddress(length)),
            Array(l.nullCount, r.nullCount),
            Array(out._1.address()), Array(out._2.address()),
            Array.empty[Int], Array.empty[Long], length)
        }
        val none = (_: Int) => false
        assert(status(kernel, 64, -1, none, none) === 0, "nothing overflows")
        // A loop lane, the same lane in the masked body, then a lane only the epilogue covers
        // whatever this host's long lane count turns out to be.
        assert(status(kernel, 64, 3, none, none) === VarkaFusedKernel.STATUS_INT_OVERFLOW)
        assert(status(kernel, 64, 3, _ == 40, none) === VarkaFusedKernel.STATUS_INT_OVERFLOW)
        assert(status(kernel, 17, 16, none, none) === VarkaFusedKernel.STATUS_INT_OVERFLOW)
        assert(status(kernel, 17, 16, _ == 2, none) === VarkaFusedKernel.STATUS_INT_OVERFLOW)
        // The overflowing lane under a null operand: the row is null, its data lane is
        // undefined, and a batch must not be condemned for arithmetic nobody asked for.
        assert(status(kernel, 64, 3, none, _ == 3) === 0)
        assert(status(kernel, 64, 3, _ == 3, none) === 0)
        assert(status(kernel, 17, 16, none, _ == 16) === 0)
        // With the check off the same batch is computed, wrapping where ANSI says raise -
        // which is why that flag is a benchmark arm and not a config.
        assert(status(kernelOff, 64, 3, none, none) === 0)
        assert(status(kernelOff, 17, 16, none, none) === 0)
      } finally {
        arena.close()
      }
    } finally {
      loader.release()
      loaderOff.release()
    }
  }

  test("a checked long negation and abs condemn the batch on Long.MinValue alone, not under a " +
      "null (VARKA-104)") {
    val col = new ColumnRef(0, LaneType.LONG)
    for (abs <- Seq(false, true)) {
      val (kernel, loader) = load(emitMulti(Seq[VarkaVectorIR](
        new IntNeg(Overflow.FAIL, col, abs)), 1, 0))
      try {
        val arena = Arena.ofConfined()
        try {
          // Long.MinValue + 1 negates to Long.MaxValue, the last value that does not overflow.
          def status(length: Int, at: Int, value: Long, nulled: Int => Boolean): Int = {
            val in = makeLongInput(arena, length, nulled,
              i => if (i == at) value else i % 7 - 3, poisonNulls = false)
            val out = makeLongOutput(arena, length)
            kernel.run(Array(in.data.address()), Array(in.validityAddress(length)),
              Array(in.nullCount), Array(out._1.address()), Array(out._2.address()),
              Array.empty[Int], Array.empty[Long], length)
          }
          val none = (_: Int) => false
          withClue(s"abs=$abs") {
            assert(status(64, 3, Long.MinValue + 1, none) === 0)
            assert(status(64, 3, Long.MinValue, none) === VarkaFusedKernel.STATUS_INT_OVERFLOW)
            assert(status(17, 16, Long.MinValue, none) === VarkaFusedKernel.STATUS_INT_OVERFLOW)
            assert(status(64, 3, Long.MinValue, _ == 3) === 0)
          }
        } finally {
          arena.close()
        }
      } finally {
        loader.release()
      }
    }
  }

  test("a narrowing root stores four bytes a row of what the long lane computed, at both widths") {
    // Route A of `VARKA-102.md` 8.3: the extracts of a TIME are 64-bit divisions whose
    // results are ints, and a `NarrowLane` root stores the low half of each lane at `i * 4`
    // where a wide root stores the whole lane at `i * 8`. A narrowed root shares its kernel
    // with a wide one here on purpose, since the offset is per root; the rows reach both ends
    // of the day and the sub-second edges; and the values are the long reference's narrowed
    // the way the store narrows them. Validity is the child's, which the store leaves alone,
    // so the nulls and the tail are asserted as for any long root.
    val t = new ColumnRef(0, LaneType.LONG)
    val sixty = new LiteralSlot(0, LaneType.LONG)
    // Every dividend here is a time of day or a quotient of one, which is the bound each
    // division states; a quotient's is derived from its own node so that two equal subtrees
    // carry equal bounds and stay one common subexpression.
    val nanosPerDay = 86400000000000L
    def remainderOfSixty(x: ConstDivide): VarkaVectorIR =
      new IntArith(IntOp.SUB, Overflow.WRAP, x,
        new IntArith(IntOp.MUL, Overflow.WRAP,
          new ConstDivide(x, 60L, x.dividendBound() / math.abs(x.divisor())), sixty))
    val hour = new NarrowLane(new ConstDivide(t, 3600000000000L, nanosPerDay))
    val minute = new NarrowLane(remainderOfSixty(new ConstDivide(t, 60000000000L, nanosPerDay)))
    val second = new NarrowLane(remainderOfSixty(new ConstDivide(t, 1000000000L, nanosPerDay)))
    val roots = Seq[VarkaVectorIR](hour, minute, t, second)
    val edges = Seq(0L, 999999999L, 1000000000L, 3599999999999L, 3600000000000L,
      43200000000000L, 86399999999999L)
    def value(i: Int): Long = if (i < edges.length) edges(i) else {
      java.lang.Long.remainderUnsigned(i.toLong * 0x9E3779B97F4A7C15L, 86400000000000L)
    }
    // Both store forms (`VarkaEmitOptions.narrowHalfSpecies`): the masked store into the
    // lane's own width, and the whole store into the half-width species, which at a baked
    // count the option selects; the values and the validity must not depend on the choice.
    for (lanes <- Seq(2, 8); half <- Seq(false, true)) {
      val (name, bytes) = emitMulti(roots, 1, 1,
        VarkaMatrix.base.withLanesOverride(lanes).withNarrowHalfSpecies(half))
      // The store, counted from the bytes: one int store per narrowed root across the dense
      // bodies, the same across the masked epilogues (one per group, like the loop methods),
      // and nothing else on the int species - no int arithmetic, so the narrowing is the store
      // and only the store.
      def intVectorCalls(method: String): Int =
        VarkaEmitterTestSupport.invocationCount(bytes, method, "jdk.incubator.vector.IntVector")
      val methods = VarkaEmitterTestSupport.methodNames(bytes).asScala
      assert(methods.filter(isLoop(_, true)).map(intVectorCalls).sum === 3,
        s"at $lanes lanes, half=$half: three narrowed stores")
      assert(methods.filter(isEpilogue(_, false)).map(intVectorCalls).sum === 3,
        s"at $lanes lanes, half=$half: three in the epilogues")
      val (kernel, loader) = load((name, bytes))
      try {
        for (length <- Seq(1, 7, 17, 64, 129); (patternName, isNull) <- nullPatterns) {
          val arena = Arena.ofConfined()
          try {
            val in = makeLongInput(arena, length, isNull, value)
            val outs = roots.map {
              case _: NarrowLane => makeOutput(arena, length)
              case _ => makeLongOutput(arena, length)
            }
            val status = kernel.run(Array(in.data.address()), Array(in.validityAddress(length)),
              Array(in.nullCount), outs.map(_._1.address()).toArray,
              outs.map(_._2.address()).toArray, Array.empty[Int], Array(60L), length)
            assert(status === 0,
              s"lanes=$lanes half=$half len=$length $patternName: status $status")
            for (i <- 0 until length; (root, o) <- roots.zipWithIndex) {
              val row = Seq(if (isNull(i)) None else Some(value(i)))
              val expected = evalLong(root, row, Array(60L))
              val bit = (outs(o)._2.get(ValueLayout.JAVA_BYTE, i / 8L) & (1 << (i % 8))) != 0
              val where = s"lanes=$lanes half=$half len=$length $patternName out=$o row=$i"
              assert(bit === expected.isDefined, s"$where: validity (want $expected)")
              expected.foreach { v =>
                root match {
                  case _: NarrowLane =>
                    assert(outs(o)._1.get(ValueLayout.JAVA_INT, i * 4L) === v.toInt,
                      s"$where: the narrowed value")
                  case _ =>
                    assert(outs(o)._1.get(ValueLayout.JAVA_LONG, i * 8L) === v,
                      s"$where: the wide value beside it")
                }
              }
            }
          } finally {
            arena.close()
          }
        }
      } finally {
        loader.release()
      }
    }
  }

  test("a long-lane range guard passes the value through and declines the batch on a lane " +
      "outside its bounds, in the loop and in the epilogue") {
    // GuardedDay's twin at 64 bits, with bounds the node carries. Three things are checked
    // and fail differently: the value is unchanged where the guard holds; a single lane out of
    // range reports STATUS_VALUE_RANGE, in a full lane group and in the masked tail; and a
    // null lane outside the bounds does not fire, since a null has no value to be out of range.
    val root = Seq[VarkaVectorIR](new GuardedRange(new ColumnRef(0, LaneType.LONG), 0L,
      86399999999999L))
    for (lanes <- Seq(2, 8)) {
      val (kernel, loader) = load(emitMulti(root, 1, 0,
        VarkaMatrix.base.withLanesOverride(lanes)))
      try {
        def status(length: Int, value: Int => Long, isNull: Int => Boolean): Int = {
          val arena = Arena.ofConfined()
          try {
            val in = makeLongInput(arena, length, isNull, value)
            val (data, validity) = makeLongOutput(arena, length)
            val st = kernel.run(Array(in.data.address()), Array(in.validityAddress(length)),
              Array(in.nullCount), Array(data.address()), Array(validity.address()),
              Array.empty[Int], Array.empty[Long], length)
            if (st == 0) {
              for (i <- 0 until length if !isNull(i)) {
                assert(data.get(ValueLayout.JAVA_LONG, i * 8L) === value(i),
                  s"lanes=$lanes row $i passed through unchanged")
              }
            }
            st
          } finally {
            arena.close()
          }
        }
        val none = (_: Int) => false
        assert(status(64, i => i.toLong * 1000000007L % 86400000000000L, none) === 0)
        // One lane at the top of the day plus one nanosecond: the loop body's guard.
        assert(status(64, i => if (i == 5) 86400000000000L else 1L, none) ===
          VarkaFusedKernel.STATUS_VALUE_RANGE, "a loop lane")
        // The same lane in the masked tail of a 17-row batch.
        assert(status(17, i => if (i == 16) -1L else 1L, none) ===
          VarkaFusedKernel.STATUS_VALUE_RANGE, "an epilogue lane")
        // A null lane holding an out-of-range payload does not fire the guard.
        assert(status(64, i => if (i == 5) -1L else 1L, i => i == 5) === 0, "a null lane")
      } finally {
        loader.release()
      }
    }
  }

  test("a guarded long-lane division declines the batch on a dividend past the bound its " +
      "caller stated, under every lowering") {
    // VARKA-147's acceptance line. A caller with no structural bound discharges `ConstDivide`'s
    // dividend obligation by guarding, and the guard is what makes the claim true at run time:
    // a lane past it condemns the batch and the row engine answers it. Every lowering is run,
    // because they fail differently above the bound - the conversion form by one, the magic
    // form and the one with no mask by reading the dividend modulo 2^52 - and none may be reached.
    val bound = 1L << 40
    val root = Seq[VarkaVectorIR](
      new ConstDivide(new GuardedRange(new ColumnRef(0, LaneType.LONG), -(bound - 1), bound - 1),
        1000L, bound))
    val corrected = VarkaMatrix.base.withLongDivide(VarkaEmitOptions.LongDivide.CORRECTED)
    val lowerings = Seq(
      ("conversion", corrected),
      ("magic", corrected.withUseAVX(2)),
      ("half first", VarkaMatrix.base.withLongDivide(VarkaEmitOptions.LongDivide.HALF_FIRST)))
    for ((name, options) <- lowerings; lanes <- Seq(2, 8)) {
      val (kernel, loader) = load(emitMulti(root, 1, 0, options.withLanesOverride(lanes)))
      try {
        def status(length: Int, value: Int => Long): Int = {
          val arena = Arena.ofConfined()
          try {
            val in = makeLongInput(arena, length, _ => false, value)
            val (data, validity) = makeLongOutput(arena, length)
            val st = kernel.run(Array(in.data.address()), Array(in.validityAddress(length)),
              Array(in.nullCount), Array(data.address()), Array(validity.address()),
              Array.empty[Int], Array.empty[Long], length)
            if (st == 0) {
              for (i <- 0 until length) {
                assert(data.get(ValueLayout.JAVA_LONG, i * 8L) === value(i) / 1000L,
                  s"$name lanes=$lanes row $i")
              }
            }
            st
          } finally {
            arena.close()
          }
        }
        // Inside the bound the quotient is Java's, at both signs.
        assert(status(64, i => (if (i % 2 == 0) 1L else -1L) * (i.toLong * 7919L)) === 0,
          s"$name lanes=$lanes in range")
        // One lane past it, in a full lane group and in the masked tail.
        assert(status(64, i => if (i == 5) bound else 1L) ===
          VarkaFusedKernel.STATUS_VALUE_RANGE, s"$name lanes=$lanes a loop lane")
        assert(status(17, i => if (i == 16) -bound else 1L) ===
          VarkaFusedKernel.STATUS_VALUE_RANGE, s"$name lanes=$lanes an epilogue lane")
      } finally {
        loader.release()
      }
    }
  }

  test("a NULL long-lane range guard nulls the lanes outside its bounds and answers the batch, " +
      "at both widths") {
    // The decline above, as a null: the same compares, the lanes they flag cleared from the
    // guard's own word. The values put both ends, one past each and both extremes on lanes of
    // every group and tail; a sum over the guard is null where the guard nulled its lane.
    val col = new ColumnRef(0, LaneType.LONG)
    val col1 = new ColumnRef(1, LaneType.LONG)
    val bound = 1L << 40
    val guard = new GuardedRange(col, -bound, bound, Overflow.NULL)
    val vs = Array(-bound - 1, -bound, 0L, bound, bound + 1, Long.MinValue, Long.MaxValue, 7L, -3L)
    def values(c: Int, i: Int): Long = if (c == 0) vs((i * 5 + 1) % vs.length) else i.toLong
    val roots = Seq[VarkaVectorIR](guard, new IntArith(IntOp.ADD, Overflow.WRAP, guard, col1))
    for (lanes <- Seq(2, 8)) {
      checkLongMatrix(roots, 2, Array.empty[Long], Seq(1, 7, 9, 17, 64, 129), combos(2), values,
        "a NULL long guard", Some(lanes))
    }
  }

  test("a range guard at the int lane refuses bounds an int cannot hold, and an empty range " +
      "and a wrapping guard are refused where they are built") {
    val col = new ColumnRef(0, LaneType.INT)
    val wide = intercept[IllegalArgumentException](
      emitMulti(Seq(new GuardedRange(col, 0L, 1L << 40)), 1, 0))
    assert(wide.getMessage.contains("needs int bounds"), wide.getMessage)
    // The lower bound as well: one under Integer.MIN_VALUE is refused as one over MAX_VALUE is.
    val low = intercept[IllegalArgumentException](
      emitMulti(Seq(new GuardedRange(col, -(1L << 40), 0L)), 1, 0))
    assert(low.getMessage.contains("needs int bounds"), low.getMessage)
    val empty = intercept[IllegalArgumentException](new GuardedRange(col, 5L, 4L))
    assert(empty.getMessage.contains("empty range"), empty.getMessage)
    // A guard fails or nulls: one that wrapped would let every value through.
    val wrap = intercept[IllegalArgumentException](new GuardedRange(col, 0L, 4L, Overflow.WRAP))
    assert(wrap.getMessage.contains("WRAP guards nothing"), wrap.getMessage)
  }

  test("a checked int multiply nulls or condemns exactly where multiplyExact throws, over " +
      "every pair of the edge values") {
    // VARKA-95.md 3.2: every pair of the edge values in one batch, so each lane position of a
    // vector meets products that fit and products that do not. The reference answers a checked
    // MUL from the exact product; it is first held to Math.multiplyExact itself, so the oracle
    // does not rest on the reference alone.
    val powers = (0 to 31).flatMap { j =>
      val p = 1L << j
      Seq(p - 1, p, p + 1, -p - 1, -p, -p + 1)
    }
    val edges = (powers ++ Seq(0L, 3L, -3L, 46340L, -46340L, 46341L, -46341L, 65535L, 65536L,
      -65536L, Int.MaxValue.toLong, Int.MinValue.toLong))
      .filter(v => v >= Int.MinValue && v <= Int.MaxValue).map(_.toInt).distinct.toArray
    val pairs = for (x <- edges; y <- edges) yield (x, y)
    def fits(x: Int, y: Int): Boolean = scala.util.Try(Math.multiplyExact(x, y)).isSuccess
    val a = new ColumnRef(0)
    val b = new ColumnRef(1)
    val tryMul = new IntArith(IntOp.MUL, Overflow.NULL, a, b)
    for ((x, y) <- pairs) {
      val expected =
        if (fits(x, y)) java.util.OptionalInt.of(x * y) else java.util.OptionalInt.empty
      assert(VarkaReference.value(tryMul, Array(x, y), Array(false, false), Array.empty[Int]) ===
        expected, s"$x * $y")
    }
    assert(pairs.count(p => !fits(p._1, p._2)) > pairs.length / 4)
    def column(of: Array[(Int, Int)])(c: Int, i: Int): Int = if (c == 0) of(i)._1 else of(i)._2
    val someNulls = Seq(Seq(nullPatterns(0)._2, nullPatterns(0)._2),
      Seq(nullPatterns(1)._2, nullPatterns(0)._2), Seq(nullPatterns(0)._2, nullPatterns(3)._2))
    // TRY: an overflowing lane is null and the batch runs on.
    checkMatrix(Seq(tryMul), 2, Array.empty[Int], Seq(pairs.length), someNulls,
      data = column(pairs), ctx = "MUL NULL over every edge pair")
    // ANSI: over the pairs whose product fits the batch is answered whole...
    val fitting = pairs.filter(p => fits(p._1, p._2))
    checkMatrix(Seq(new IntArith(IntOp.MUL, Overflow.FAIL, a, b)), 2, Array.empty[Int],
      Seq(fitting.length), someNulls, data = column(fitting),
      ctx = "MUL FAIL over the fitting edge pairs")
    // ...and one overflowing valid lane anywhere condemns it, where a null one does not.
    val root = new IntArith(IntOp.MUL, Overflow.FAIL, a, b)
    val (kernel, loader) = load(emitMulti(Seq[VarkaVectorIR](root), 2, 0))
    val (kernelOff, loaderOff) = load(emitMulti(Seq[VarkaVectorIR](root), 2, 0, checkOff))
    try {
      val arena = Arena.ofConfined()
      try {
        // Nulls are not poisoned here, because poison would replace the very product under test.
        def status(k: VarkaFusedKernel, length: Int, at: Int, x: Int, y: Int,
            nullL: Int => Boolean): Int = {
          val l = makeInputData(arena, length, nullL, i => if (i == at) x else i % 5,
            poisonNulls = false)
          val r = makeInputData(arena, length, _ => false, i => if (i == at) y else i % 3,
            poisonNulls = false)
          runKernel2(k, l, r, makeOutput(arena, length), length)
        }
        val none = (_: Int) => false
        for (length <- Seq(1, 7, 8, 17, 33, 64, 65); at <- Seq(0, length / 2, length - 1);
             (x, y) <- Seq((46341, 46341), (Int.MinValue, -1), (65536, -32769))) {
          val where = s"$x * $y at $at of $length"
          assert(status(kernel, length, at, x, y, none) === VarkaFusedKernel.STATUS_INT_OVERFLOW,
            where)
          assert(status(kernel, length, at, x, y, _ == at) === 0, s"$where, null")
          // With the check off the same batch is computed, wrapping, as a checked add's is.
          assert(status(kernelOff, length, at, x, y, none) === 0, s"$where, check off")
        }
      } finally {
        arena.close()
      }
    } finally {
      loader.release()
      loaderOff.release()
    }
  }
}
