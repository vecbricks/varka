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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.{
  DecimalStore, ZoneForm, ZoneIndex, ZoneStep}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.{
  CanonicalBits, HashStep}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.{
  BitCount, BitOp, IntArith, IntNeg}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.{
  ColumnRef, DecimalColumn, DecimalWord, LiteralSlot, WordConst}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.{
  Fma, MathBinary, MathFinish, MathUnary}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrix.PinsDefaults
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMethodNames.{isEpilogue, isLoop}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.{
  CanonicalFloat, RoundToIntegral, RoundToScale}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR._
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.{
  Resolve, ToInstant, ToInstantKept, ToLocal}

/**
 * Output grouping and the method budgets: `fitsBudgets` against the analysis caps, which shapes a
 * budget change regroups, the calendar weights against what the emitter emits, and the emitted
 * methods against `HugeMethodLimit`.
 */
class VarkaEmitterBudgetSuite extends VarkaEmitterTestBase with VarkaOwnJvm {

  test("fitsBudgets mirrors the analysis caps, distinct ops across outputs") {
    def chain(base: Int, depth: Int): VarkaVectorIR =
      (0 until depth).foldLeft[VarkaVectorIR](new ColumnRef(base)) { (n, _) =>
        new AddDays(n, new LiteralSlot(0))
      }
    // The op cap bounds only the form without a byte budget (VARKA-190); the depth and column
    // caps bound every form.
    val reference = VarkaMatrix.base.withMethodByteBudget(0)
    def fits(roots: Seq[VarkaVectorIR], inputs: Int,
        options: VarkaEmitOptions = reference): Boolean =
      VarkaLoopEmitter.fitsBudgets(java.util.List.of[VarkaVectorIR](roots: _*), inputs, options)
    // The chain is on the int lane, whose auto cap is 64 (VARKA-629); an explicit cap is the cap
    // on every lane, so 16 refuses the 17th level there too.
    val sixteen = reference.withMaxChainDepth(VarkaEmitBudget.MAX_CHAIN_DEPTH)
    assert(fits(Seq(chain(0, 16)), 1, sixteen))
    assert(!fits(Seq(chain(0, 17)), 1, sixteen))
    assert(!fits(Seq(chain(0, 17)), 1, VarkaMatrix.base.withMaxChainDepth(16)))
    val intCap = VarkaEmitBudget.INT_LANE_MAX_CHAIN_DEPTH
    assert(fits(Seq(chain(0, intCap)), 1, VarkaMatrix.base))
    assert(!fits(Seq(chain(0, intCap + 1)), 1, VarkaMatrix.base))
    // The tree, not the root, decides: a chain of long-lane XORs narrowed to an int root holds
    // the long lane beside the int one, and such a tree is capped at 32 where the long vector is
    // 256 bits or wider and at 16 at 128 (VARKA-671), where 33 int levels fit under 64 at any
    // width. The width is pinned, so the verdicts are the same on any host.
    val lit = new LiteralSlot(0, LaneType.LONG)
    def narrowed(depth: Int): VarkaVectorIR = new NarrowLane(
      (1 until depth).foldLeft[VarkaVectorIR](new DecimalColumn(0, LaneType.LONG, 9))(
        (n, _) => new BitOp(BitOpKind.XOR, n, lit)), LaneType.INT)
    assert(narrowed(2).laneType() == LaneType.INT)
    val auto = VarkaMatrix.base.withMaxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH)
      .withValidityByWidth(true).withChainCapLongBits(0)
    for ((lanes, cap) <- Seq(2 -> 16, 4 -> 32, 8 -> 32)) {
      val options = auto.withLanesOverride(lanes)
      assert(fits(Seq(narrowed(cap)), 1, options), lanes)
      assert(!fits(Seq(narrowed(cap + 1)), 1, options), lanes)
      assert(fits(Seq(chain(0, 33)), 1, options), lanes)
    }
    // Five disjoint depth-13 chains are 65 distinct ops - the same shape the emitter's own
    // rejection test uses against MAX_FUSED_NODES - and under the byte budget they fit.
    val five: Seq[VarkaVectorIR] = (0 until 5).map(k => chain(k, 13))
    assert(!fits(five, 5))
    assert(fits(five, 5, VarkaMatrix.base))
    // A shared subtree is one node, exactly as Analysis counts it.
    val shared = chain(0, 13)
    assert(fits(Seq.fill(5)(shared), 1))
    // The input-column cap is mirrored too (the review found it missing): the emitter's
    // emit() rejects numInputs > 64, so the compiler must never accept such a projection.
    assert(fits(Seq(chain(0, 1)), 64, VarkaMatrix.base))
    assert(!fits(Seq(chain(0, 1)), 65, VarkaMatrix.base))
    // The depth cap is the option's value (VARKA-620), read here as Analysis reads it.
    assert(fits(Seq(chain(0, 24)), 1, VarkaMatrix.base.withMaxChainDepth(24)))
    assert(!fits(Seq(chain(0, 25)), 1, VarkaMatrix.base.withMaxChainDepth(24)))
  }

  test("a tree of the int, long and double lanes may be 32 deep at 256 bits alone, and a double " +
      "tree without both other lanes 16 at every width (VARKA-670)") {
    val long = new ColumnRef(0, LaneType.LONG)
    val widened = new WidenLane(new ColumnRef(0), LaneType.LONG)
    val auto = VarkaMatrix.base.withMaxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH)
    def caps(root: VarkaVectorIR): Seq[Int] = Seq(128, 256, 512).map { bits =>
      VarkaEmitBudget.chainDepthCap(auto.withChainCapLongBits(bits), root)
    }
    // months_between's lanes. Only 256 bits has a reading of them (VARKA-670.md 9, part e).
    val three = new ConvertLane(widened, LaneType.DOUBLE)
    assert(caps(three) === Seq(16, 32, 16))
    // The neighbours that the rule must not reach.
    assert(caps(new ColumnRef(0, LaneType.DOUBLE)) === Seq(16, 16, 16))
    assert(caps(new ConvertLane(long, LaneType.DOUBLE)) === Seq(16, 16, 16))
    assert(caps(new ConvertLane(new ColumnRef(0), LaneType.DOUBLE)) === Seq(16, 16, 16))
    assert(caps(new ConvertLane(widened, LaneType.FLOAT)) === Seq(16, 16, 16))
    assert(caps(widened) === Seq(16, 32, 32))
    // A set cap is the cap at every width.
    for (bits <- Seq(128, 256, 512)) {
      assert(VarkaEmitBudget.chainDepthCap(
        auto.withMaxChainDepth(16).withChainCapLongBits(bits), three) === 16, bits)
    }
  }

  test("fitsBudgets counts a decimal leaf as Analysis does: height 0, no op") {
    // A chain of 64-bit XORs over a decimal column or one word of a decimal pair. Analysis
    // registers both leaves as inputs of height 0, so the chain's height is its XOR count and
    // the emitter accepts exactly the cap of them; fitsBudgets must agree at the cap and
    // one past it, or the compiler declines a shape the emitter would serve. The cap is set to
    // 16: the chain is a tree of the long lane alone, whose default cap follows the host's long
    // vector (64 at 256 bits or wider, 16 at 128, VARKA-697), and the subject here is the leaf's
    // height, not that default, which VarkaEmitterLongLaneSuite pins at each width.
    val lit = new LiteralSlot(0, LaneType.LONG)
    def xors(leaf: VarkaVectorIR, depth: Int): VarkaVectorIR =
      (0 until depth).foldLeft(leaf)((n, _) => new BitOp(BitOpKind.XOR, n, lit))
    val cap = VarkaEmitBudget.MAX_CHAIN_DEPTH
    val sixteen = VarkaMatrix.base.withMaxChainDepth(cap)
    for (leaf <- Seq[VarkaVectorIR](new DecimalColumn(0, LaneType.LONG, 9),
        new DecimalWord(0, Word.LOW, 38))) {
      val atCap = java.util.List.of[VarkaVectorIR](xors(leaf, cap))
      val past = java.util.List.of[VarkaVectorIR](xors(leaf, cap + 1))
      assert(VarkaLoopEmitter.fitsBudgets(atCap, 1, sixteen), leaf)
      assert(emitMulti(atCap.asScala.toSeq, 1, 1, sixteen)._2.nonEmpty, leaf)
      assert(!VarkaLoopEmitter.fitsBudgets(past, 1, sixteen), leaf)
      val e = intercept[IllegalArgumentException](emitMulti(past.asScala.toSeq, 1, 1, sixteen))
      assert(e.getMessage.contains("MAX_CHAIN_DEPTH=16"), e.getMessage)
    }
  }

  test("calendar siblings over one date share a loop method; plain chains, other " +
      "dates and the ceiling keep them apart", PinsDefaults) {
    // The budget's rule, which is what this pins: the prediction bounds groups by default
    // (VARKA-254), and the budget binds where it cannot and under groupBudgetUnderPrediction.
    // VARKA-32.md 10.2's table, pinned by loop-method count. The four fields share one method:
    // a method of ~180 ops is not a compile cliff (VARKA-32.md 7.5), and clause 2 of
    // groupOutputs admits an output that reuses a prefix the group already computes, up to
    // FUSED_CEILING. Everything clause 2 does not admit keeps the budget's grouping, and that
    // half is the guard: whether a merely-shared subchain pays to merge is GROUP_BUDGET's own
    // question (VARKA-17 measured a loss, the parity file has shown a win since VARKA-46;
    // VARKA-43 owns it), and B2 deliberately does not answer it.
    val col = new ColumnRef(0)
    val fields = Seq[VarkaVectorIR](
      new Year(col), new Month(col), new DayOfMonth(col), new Quarter(col))
    def loops(roots: Seq[VarkaVectorIR], inputs: Int, lits: Int,
        options: VarkaEmitOptions = VarkaMatrix.base.withGroupBudgetUnderPrediction(true)): Int =
      methodNames(emitMulti(roots, inputs, lits, options)).count(isLoop(_, true))
    // Four fields over one date: one prefix, four tails, 50 ops in one method.
    assert(loops(fields, 1, 0) === 1)
    // With sharing off there is no prefix to reuse, clause 2 never fires, and each field
    // outweighs GROUP_BUDGET on its own: the four methods of before B2, kept as the reference
    // variant the parity benchmark's "separate" rows are emitted with.
    assert(loops(fields, 1, 0, unshared.withGroupBudgetUnderPrediction(true)) === 4)
    // Two dates: the second year reuses nothing (saved = 0) and 34 + 34 > 16.
    assert(loops(Seq(new Year(col), new Year(new ColumnRef(1))), 2, 0) === 2)
    // A plain chain is untouched: add_days and sub_days fit the budget together as they did.
    assert(loops(Seq(new AddDays(col, new LiteralSlot(0)), new SubDays(col, new LiteralSlot(0))),
      1, 1) === 1)
    // A plain output ahead of the siblings: year reuses nothing against [x + 1] and 1 + 34 > 16,
    // so it opens a group of its own, which month then joins.
    assert(loops(Seq(new AddDays(col, new LiteralSlot(0)), new Year(col), new Month(col)),
      1, 1) === 2)
    // The ceiling bounds clause 2: at the prefix and the two widest tails the third sibling opens
    // a new group, which the fourth joins - two methods of two.
    val tight = VarkaMatrix.base.withGroupBudgetUnderPrediction(true)
      .withFusedCeiling(VarkaEmitBudget.CHRONO_PREFIX_WEIGHT
      + VarkaEmitBudget.DAY_OF_MONTH_TAIL_WEIGHT + VarkaEmitBudget.QUARTER_TAIL_WEIGHT)
    assert(loops(fields, 1, 0, tight) === 2)
    // Greedy in output order, pinned as the limitation 10.2 names rather than fixed: month(d)
    // is offered to the group holding year(d2), whose prefix it cannot reuse, so it forms a
    // third group instead of rejoining year(d). Adjacent, the same three outputs take two.
    assert(loops(Seq(new Year(col), new Year(new ColumnRef(1)), new Month(col)), 2, 0) === 3)
    assert(loops(Seq(new Year(col), new Month(col), new Year(new ColumnRef(1))), 2, 0) === 2)
    // weekofyear and yearofweek decompose the same shifted day, so they share a method rather
    // than only the epilogue (VARKA-58's debt).
    val shift = new ThursdayOf(col)
    assert(loops(Seq(new WeekOfYear(shift), new Year(shift)), 1, 0) === 1)
  }

  test("whole-node reuse groups what a wider budget would, and nothing else", PinsDefaults) {
    // The budget's rule, which is what this pins: the prediction bounds groups by default
    // (VARKA-254), and the budget binds where it cannot and under groupBudgetUnderPrediction.
    // Clause 2 lets an output join a group past the budget when joining lets it skip work the
    // group already does. B2 wrote that for a civil-from-days prefix; `shareWholeNodes`
    // generalises it to any node the group holds, which is the same argument - a reused prefix
    // is reused nodes. The point is that it needs no wider budget: `groupBudget` bounds the
    // method, and it is what keeps compile time in hand (C1 refuses a loop method past about
    // 1900 bytes), so buying the CSE by raising it would loosen the wrong bound.
    //
    // The claim asserted here is method-for-method identity, in both directions: at the
    // shipped budget the rule emits exactly what a budget of 24 emits for the shapes that
    // share nodes, and exactly what the shipped budget emits for every shape that does not.
    // Method-level rather than whole-class, because `emitMulti` gives each class a fresh name
    // and the name is in the bytes.
    val c0 = new ColumnRef(0)
    val c1 = new ColumnRef(1)
    def over(base: VarkaVectorIR, depth: Int, slotBase: Int): VarkaVectorIR = {
      var node = base
      for (level <- 0 until depth) {
        node = if (level % 2 == 0) new AddDays(node, new LiteralSlot(slotBase + level))
        else new SubDays(node, new LiteralSlot(slotBase + level))
      }
      node
    }
    val shared8 = chain(8)
    val da1 = new AddDays(c0, new LiteralSlot(0))
    val rule = VarkaMatrix.base.withGroupBudgetUnderPrediction(true).withShareWholeNodes(true)
    val wider = VarkaMatrix.base.withGroupBudgetUnderPrediction(true).withGroupBudget(24)
    val shipped = VarkaMatrix.base.withGroupBudgetUnderPrediction(true).withShareWholeNodes(false)

    // Shapes that share nodes but no prefix, and whose merged weight straddles the budget:
    // the rule must emit what the wider budget emits.
    val sharing = Seq[(String, Seq[VarkaVectorIR], Int, Int)](
      ("VARKA-17's two outputs over a shared chain",
        Seq(over(shared8, 6, 8), over(shared8, 6, 14)), 1, 20),
      ("three outputs over a shared chain",
        Seq(over(shared8, 4, 8), over(shared8, 4, 12), over(shared8, 4, 16)), 1, 20))
    // The loop methods of one emitted class, as (name -> code size) - what a grouping change
    // moves and a class name does not.
    def layout(bytes: (String, Array[Byte])): Seq[(String, Int)] =
      methodNames(bytes).filter(n => isLoop(n))
        .sorted.map(m => m -> VarkaEmitterTestSupport.codeSize(bytes._2, m))

    for ((name, roots, inputs, lits) <- sharing) {
      assert(layout(emitMulti(roots, inputs, lits, rule))
        === layout(emitMulti(roots, inputs, lits, wider)),
        s"$name: the rule at the shipped budget should emit what a budget of 24 emits")
      assert(layout(emitMulti(roots, inputs, lits, rule))
        !== layout(emitMulti(roots, inputs, lits, shipped)),
        s"$name: the rule should change this shape, or the corpus has stopped exercising it")
    }

    // And everything else is untouched: nothing shared, sharing already served by clause 2,
    // sharing that fits the budget anyway, and outputs too heavy to join at any bound.
    val untouched = Seq[(String, Seq[VarkaVectorIR], Int, Int)](
      ("two plain chains over different columns", Seq(chain(6), over(c1, 6, 6)), 2, 12),
      ("year and month over one date, clause 2's own case",
        Seq[VarkaVectorIR](new Year(c0), new Month(c0)), 1, 0),
      ("year over two dates, nothing to share",
        Seq[VarkaVectorIR](new Year(c0), new Year(c1)), 2, 0),
      ("add_months over two dates, heavier than any bound",
        Seq[VarkaVectorIR](new AddMonths(c0, new LiteralSlot(0)),
          new AddMonths(c1, new LiteralSlot(0))), 2, 1),
      ("date_add and datediff over it, already one group", Seq(da1, new DateDiff(da1, c1)), 2, 1))
    for ((name, roots, inputs, lits) <- untouched) {
      assert(layout(emitMulti(roots, inputs, lits, rule))
        === layout(emitMulti(roots, inputs, lits, shipped)),
        s"$name: the rule reached a shape it has no reuse to act on")
    }
  }

  test("a budget change reaches only the shapes whose grouping it decides") {
    // The guard section 2.35 believed already existed and did not. B2's byte-identity test
    // above compares `shareChronoPrefix` off against on at ONE budget; nothing asserted that
    // moving the budget itself touches only what it should. VARKA-71 measured the cost of a
    // default change by moving it and running the suites - one assertion failed, at 64, and it
    // was the one that spells out "1 + 38 > 16" - which is the right cost and the wrong way to
    // learn it. This is the assertion.
    //
    // The corpus is shapes whose grouping no budget in the ladder can change: one output is
    // always one group whatever the budget, and outputs whose combined weight exceeds every
    // rung stay apart at all of them. A shape that legitimately regroups - two small disjoint
    // outputs, which a wider budget should merge - is deliberately not here, because it is
    // what the budget is for.
    val col = new ColumnRef(0)
    val corpus = Seq[(String, Seq[VarkaVectorIR], Int, Int)](
      ("one depth-8 chain, one output", Seq(chain(8)), 1, 8),
      // 38 ops against the shipped 16: a single output wider than the budget gets its own
      // group untouched, and stays one method when the budget grows past it.
      ("one calendar output, wider than the shipped budget", Seq[VarkaVectorIR](new Year(col)),
        1, 0),
      // add_months weighs 112 - wider than every rung, so it is its own group at all of them.
      ("one add_months, wider than every rung",
        Seq[VarkaVectorIR](new AddMonths(col, new LiteralSlot(0))), 1, 1),
      // Two calendar outputs over different dates: 38 + 38 against a top rung of 64, and no
      // prefix to reuse, so clause 1 splits them and clause 2 never opens.
      ("two calendar outputs over different dates",
        Seq[VarkaVectorIR](new Year(col), new Year(new ColumnRef(1))), 2, 0))
    val rungs = Seq(16, 24, 32, 48, 64)
    for ((name, roots, inputs, lits) <- corpus) {
      val emitted = rungs.map { budget =>
        budget -> emitMulti(roots, inputs, lits, VarkaMatrix.base.withGroupBudget(budget))
      }
      val (baseBudget, base) = emitted.head
      val loops = methodNames(base)
        .filter(n => isLoop(n)).sorted
      for ((budget, bytes) <- emitted.tail) {
        assert(methodNames(bytes)
          .filter(n => isLoop(n)).sorted === loops,
          s"$name: budget $budget grouped differently from $baseBudget, and this shape's " +
            "grouping is not the budget's to decide")
        for (method <- loops) {
          assert(VarkaEmitterTestSupport.codeSize(bytes._2, method)
            === VarkaEmitterTestSupport.codeSize(base._2, method),
            s"$name: $method changed size between budgets $baseBudget and $budget")
        }
      }
    }
  }

  test("with no prefix to reuse, sharing changes no loop method - the guard that " +
      "clause 2 admits fragment reuse and nothing else") {
    // Before B2 this test asserted every calendar loop method byte for byte unchanged under
    // sharing, which was the proof that no committed number could move; its own comment said
    // B2 would fail it and that the parity file then needs regenerating, which is what
    // happened. What B2 promises instead is that clause 2 reaches nothing but fragment reuse:
    // for shapes with no calendar prefix - the task-17 pair, a deep chain, the CASE WHEN and
    // greatest cases the parity file names, the mod-7 family - every loop method is byte for
    // byte identical with sharing on and off, method names and sizes alike. Asserted by
    // construction, so it holds whichever way VARKA-17's split-versus-merged rows read.
    val col = new ColumnRef(0)
    def chainOver(base: VarkaVectorIR, depth: Int, slotBase: Int): VarkaVectorIR = {
      var node = base
      for (level <- 0 until depth) {
        node = if (level % 2 == 0) new AddDays(node, new LiteralSlot(slotBase + level))
        else new SubDays(node, new LiteralSlot(slotBase + level))
      }
      node
    }
    val shared8 = chain(8)
    val corpus = Seq[(String, Seq[VarkaVectorIR], Int, Int)](
      ("VARKA-17's two outputs over a shared chain",
        Seq(chainOver(shared8, 6, 8), chainOver(shared8, 6, 14)), 1, 20),
      ("depth-8 chain", Seq(chain(8)), 1, 8),
      ("CASE WHEN", Seq(new IfElse(new Compare(CompareOp.LT, col, new LiteralSlot(0)),
        new AddDays(col, new LiteralSlot(1)), new SubDays(col, new LiteralSlot(1)))), 1, 2),
      ("greatest and least", Seq(new Greatest(col, new ColumnRef(1)),
        new Least(col, new ColumnRef(1))), 2, 0),
      ("dayofweek and weekday", Seq(new DayOfWeek(col), new WeekDay(col)), 1, 0),
      ("next_day", Seq(new NextDay(col, new LiteralSlot(0))), 1, 1),
      ("datediff", Seq(new DateDiff(col, new ColumnRef(1))), 2, 0))
    for ((name, roots, inputs, lits) <- corpus) {
      val plain = emitMulti(roots, inputs, lits, unshared)
      val withSharing = emitMulti(roots, inputs, lits, sharing)
      val loops = methodNames(plain)
        .filter(n => isLoop(n)).sorted
      assert(methodNames(withSharing)
        .filter(n => isLoop(n)).sorted === loops,
        s"$name: sharing changed the loop-method layout of a shape with no prefix to share")
      for (method <- loops) {
        assert(VarkaEmitterTestSupport.codeSize(withSharing._2, method)
          === VarkaEmitterTestSupport.codeSize(plain._2, method),
          s"$name: $method changed size under sharing, so clause 2 reached a shape with no " +
            "prefix to reuse")
      }
    }
  }

  /**
   * The lane calls a shape's loop body makes - `IntVector`, `LongVector`, `FloatVector`,
   * `DoubleVector` and `Vector`, not `VectorMask` - which is what a weight counts. The dense body
   * where there is one; a shape that builds only a masked body (an output that can null a lane)
   * is read there.
   */
  private def laneCalls(bytes: Array[Byte]): Int =
    vectorOps(bytes, if (VarkaEmitterTestSupport.methodNames(bytes).contains("loopDense0")) {
      "loopDense0"
    } else {
      "loopMasked0"
    })

  test("every weight is what its node emits alone, over every node the IR permits (VARKA-254)",
      PinsDefaults) {
    // The register: each row is a shape emitted alone, and its lane calls, less the columns'
    // loads, the literals' broadcasts and the output's store, equal the summed weights of its
    // nodes. Three kinds of node are read differently:
    //  - a calendar node whose own tail does not read the month emits its prefix without the
    //    month step (VARKA-48), so it emits its weight less that step;
    //  - a connective emits only mask calls, so it emits nothing a weight counts, and its weight
    //    is the floor of 1, asserted as such;
    //  - a leaf weighs 0, its load or broadcast being the overhead;
    //  - each word of a 128-bit column weighs the column's shared load, which a shape holding
    //    both words emits once, so the second word emits its weight less that load.
    // Every record the sealed IR permits needs a row, so a node added to the IR without one fails
    // here, and a lowering change that moves a count fails here naming the node to recount.
    val c = new ColumnRef(0)
    val c1 = new ColumnRef(1)
    val c2 = new ColumnRef(2)
    val l = new LiteralSlot(0)
    val lc = new ColumnRef(0, LaneType.LONG)
    val lc1 = new ColumnRef(1, LaneType.LONG)
    val dc = new ColumnRef(0, LaneType.DOUBLE)
    val dc1 = new ColumnRef(1, LaneType.DOUBLE)
    val lt = new Compare(CompareOp.LT, c, c1)
    val monthStep = monthStepOps(VarkaMatrix.base)
    // The long lane's division weighs its larger form, the magic one AVX2 hosts emit.
    val avx2 = VarkaMatrix.base.withUseAVX(2)
      .withLongDivide(VarkaEmitOptions.LongDivide.CORRECTED)
    val avx512 = VarkaMatrix.base.withUseAVX(VarkaEmitOptions.AVX512_LEVEL)
    // The weight of a per-lane call is its lane form's extracts and inserts, which the scalar strip
    // (on by default, VARKA-784c) does not emit; the strip's re-walks are priced apart.
    val laneForm8 = VarkaMatrix.base.withLanesOverride(8).withStripCalls(false)
    // (node, inputs, literals, options); every input and literal the shape takes is read.
    val rows = Seq[(VarkaVectorIR, Int, Int, VarkaEmitOptions)](
      (new AddDays(c, l), 1, 1, VarkaMatrix.base),
      (new SubDays(c, l), 1, 1, VarkaMatrix.base),
      (new DateDiff(c, c1), 2, 0, VarkaMatrix.base),
      (new IntArith(IntOp.ADD, Overflow.WRAP, c, c1), 2, 0, VarkaMatrix.base),
      (new IntArith(IntOp.SUB, Overflow.FAIL, c, c1), 2, 0, VarkaMatrix.base),
      (new IntArith(IntOp.ADD, Overflow.NULL, c, c1), 2, 0, VarkaMatrix.base),
      (new IntArith(IntOp.ADD, Overflow.FAIL, lc, lc1), 2, 0, VarkaMatrix.base),
      (new IntNeg(Overflow.WRAP, c), 1, 0, VarkaMatrix.base),
      (new IntNeg(Overflow.FAIL, lc), 1, 0, VarkaMatrix.base),
      // A decimal's abs, the long lane's only: the blend the defaults emit.
      (new IntNeg(Overflow.WRAP, lc, true), 1, 0, VarkaMatrix.base),
      (new ConstDivide(c, 7), 1, 0, VarkaMatrix.base),
      (new ConstDivide(lc, 60, ConstDivide.EXACT_DIVIDEND_BOUND), 1, 0, avx2),
      (BoundedDivide.of(c, 3600, 86400), 1, 0, VarkaMatrix.base),
      (new BitOp(BitOpKind.SHL, c, c1), 2, 0, VarkaMatrix.base),
      (new BitOp(BitOpKind.AND, lc, lc1), 2, 0, VarkaMatrix.base),
      (new BitCount(c), 1, 0, VarkaMatrix.base),
      (new BitCount(lc), 1, 0, VarkaMatrix.base),
      (new MathUnary(MathFn.SQRT, dc), 1, 0, VarkaMatrix.base),
      // A per-lane call weighs its larger form, an extract and an insert of each of eight lanes.
      (new MathUnary(MathFn.SIN, dc), 1, 0, laneForm8),
      (new Fma(dc, dc, dc), 1, 0, VarkaMatrix.base),
      (new FloatRemainder(dc, dc), 1, 0, VarkaMatrix.base),
      // The int division by a value through doubles (VARKA-30), with and without a zero test.
      (new IntDivide(DivKind.REM, Overflow.WRAP, c, c1), 2, 0, VarkaMatrix.base),
      (new IntDivide(DivKind.REM, Overflow.NULL, c, c1), 2, 0, VarkaMatrix.base),
      (new IntDivide(DivKind.PMOD, Overflow.FAIL, c, c1), 2, 0, VarkaMatrix.base),
      // The long lane's, through two reciprocals, at the one level that admits it.
      (new IntDivide(DivKind.REM, Overflow.WRAP, lc, lc1), 2, 0, avx512),
      (new IntDivide(DivKind.PMOD, Overflow.NULL, lc, lc1), 2, 0, avx512),
      (new IntDivide(DivKind.QUOT, Overflow.FAIL, lc, lc1), 2, 0, avx512),
      // A field of the clock, with its whole turns taken away and without (VARKA-879).
      (new ClockField(lc, VarkaClockTurn.HOUR), 1, 0, VarkaMatrix.base),
      (new ClockField(lc, VarkaClockTurn.MINUTE_OF_TIME), 1, 0, VarkaMatrix.base),
      // One word of a pair remainder emits the whole computation (VARKA-577).
      (new PairRemainder(DivKind.REM, Overflow.WRAP, lc, lc1, lc1, lc, Word.LOW), 2, 0,
        VarkaMatrix.base),
      (new PairRemainder(DivKind.PMOD, Overflow.NULL, lc, lc1, lc1, lc, Word.HIGH), 2, 0,
        VarkaMatrix.base),
      // A lookup gathers at four lanes or more: the spill and the load, and a clamp of a guarded
      // index (VARKA-772).
      (VarkaMathNodes.TableLookup.of(new NarrowLane(new BitOp(BitOpKind.AND, lc,
        new WordConst(1))), 1.0, 2.0), 1, 0, VarkaMatrix.base.withLanesOverride(4)),
      (VarkaMathNodes.TableLookup.of(new GuardedRange(new NarrowLane(lc), 0, 1), 1.0, 2.0), 1, 0,
        VarkaMatrix.base.withLanesOverride(4)),
      // A two-operand call extracts both operands' lanes and inserts the result's: 24 at eight.
      (new MathBinary(MathFn.POW, dc, dc1), 2, 0, laneForm8),
      // A finish weighs a call's lanes (the tests of each lane's bit are scalar ops): 24 at eight.
      (new MathFinish(MathFn.POW, new Compare(CompareOp.IEEE_LT, dc, dc1),
        new MathBinary(MathFn.POW, dc, dc1), dc, dc1), 2, 0, laneForm8),
      (new RoundToIntegral(RoundMode.RINT, dc), 1, 0, VarkaMatrix.base),
      // An operand that is never a NaN, or already the canonical one, takes no NaN blend.
      (new RoundToIntegral(RoundMode.RINT, new ConvertLane(c, LaneType.DOUBLE)), 1, 0,
        VarkaMatrix.base),
      (new RoundToIntegral(RoundMode.RINT, new RoundToIntegral(RoundMode.RINT, dc)), 1, 0,
        VarkaMatrix.base),
      (CanonicalFloat.of(dc), 1, 0, VarkaMatrix.base),
      (CanonicalFloat.of(new ColumnRef(0, LaneType.FLOAT)), 1, 0, VarkaMatrix.base),
      (new CanonicalBits(CanonicalFloat.of(dc)), 1, 0, VarkaMatrix.base),
      (new HashStep(HashMix.MURMUR3_INT, l, c), 1, 1, VarkaMatrix.base),
      (new HashStep(HashMix.MURMUR3_LOW, l, c), 1, 1, VarkaMatrix.base),
      (new HashStep(HashMix.MURMUR3_HIGH, l, c), 1, 1, VarkaMatrix.base),
      (new HashStep(HashMix.XXH64_INT, lc1, lc), 2, 0, VarkaMatrix.base),
      (new HashStep(HashMix.XXH64_LONG, lc1, lc), 2, 0, VarkaMatrix.base),
      // Each mode's tie test, with the band's guard at scale 2 and without one at scale 0.
      (new RoundToScale(ScaleMode.HALF_UP, 2, dc, ScaleOut.DOUBLE), 1, 0, VarkaMatrix.base),
      (new RoundToScale(ScaleMode.HALF_EVEN, 2, dc, ScaleOut.DOUBLE), 1, 0, VarkaMatrix.base),
      (new RoundToScale(ScaleMode.DOWN, 2, dc, ScaleOut.DOUBLE), 1, 0, VarkaMatrix.base),
      (new RoundToScale(ScaleMode.HALF_UP, 0, dc, ScaleOut.DOUBLE), 1, 0, VarkaMatrix.base),
      // The cast's unscaled output, without a band at (10, 2) and with one at (18, 2), whose
      // overflow bound (10^16) is above 2^52, and at (15, 1), whose (10^14) is below it: the
      // band's second compare is emitted only in the first.
      (new RoundToScale(ScaleMode.HALF_UP, 2, dc, ScaleOut.UNSCALED, 10), 1, 0,
        VarkaMatrix.base),
      (new RoundToScale(ScaleMode.HALF_UP, 2, dc, ScaleOut.UNSCALED, 18), 1, 0,
        VarkaMatrix.base),
      (new RoundToScale(ScaleMode.HALF_UP, 1, dc, ScaleOut.UNSCALED, 15), 1, 0,
        VarkaMatrix.base),
      (new IntArith(IntOp.DIV, Overflow.WRAP, dc, dc1), 2, 0, VarkaMatrix.base),
      (new IntArith(IntOp.DIV, Overflow.NULL, dc, dc1), 2, 0, VarkaMatrix.base),
      (new IntArith(IntOp.DIV, Overflow.FAIL, dc, dc1), 2, 0, VarkaMatrix.base),
      (lt, 2, 0, VarkaMatrix.base),
      (new NullSafeEqual(c, c1), 2, 0, VarkaMatrix.base),
      (new BoolColumn(0), 1, 0, VarkaMatrix.base),
      (new And(new BoolColumn(0), new CondConst(Truth.NULL)), 1, 0, VarkaMatrix.base),
      (new BoolCompare(CompareOp.LE, new BoolColumn(0), new BoolColumn(1)), 2, 0,
        VarkaMatrix.base),
      (new CondIf(new BoolColumn(0), new BoolColumn(1), new BoolColumn(2)), 3, 0,
        VarkaMatrix.base),
      (new BoolNullSafeEq(new BoolColumn(0), new BoolColumn(1)), 2, 0, VarkaMatrix.base),
      (new CondValue(new BoolColumn(0), LaneType.INT), 1, 0, VarkaMatrix.base),
      (new IfElse(lt, c, new VarkaLeafNodes.NullValue(LaneType.INT)), 2, 0, VarkaMatrix.base),
      (new BoolOutput(new BoolColumn(0)), 1, 0, VarkaMatrix.base),
      (new And(lt, new Compare(CompareOp.GT, c, l)), 2, 1, VarkaMatrix.base),
      (new Or(lt, new Compare(CompareOp.GT, c, l)), 2, 1, VarkaMatrix.base),
      (new Not(lt), 2, 0, VarkaMatrix.base),
      (new IsNotNull(c), 1, 0, VarkaMatrix.base),
      (new IsNull(c), 1, 0, VarkaMatrix.base),
      (new InRanges(c, java.util.List.of[Integer](1, 5, 9, 12)), 1, 0, VarkaMatrix.base),
      (new IfElse(lt, c, c1), 2, 0, VarkaMatrix.base),
      (new Greatest(c, c1), 2, 0, VarkaMatrix.base),
      (new Least(c, c1), 2, 0, VarkaMatrix.base),
      (new DayOfWeek(c), 1, 0, VarkaMatrix.base),
      (new WeekDay(c), 1, 0, VarkaMatrix.base),
      (new DayOfWeekIso(c), 1, 0, VarkaMatrix.base),
      (new NextDay(c, l), 1, 1, VarkaMatrix.base),
      (new ThursdayOf(c), 1, 0, VarkaMatrix.base),
      (new Year(c), 1, 0, VarkaMatrix.base),
      (new Month(c), 1, 0, VarkaMatrix.base),
      (new DayOfMonth(c), 1, 0, VarkaMatrix.base),
      (new Quarter(c), 1, 0, VarkaMatrix.base),
      (new DayOfYear(c), 1, 0, VarkaMatrix.base),
      (new LastDay(c), 1, 0, VarkaMatrix.base),
      (new WeekOfYear(new ThursdayOf(c)), 1, 0, VarkaMatrix.base),
      (new TruncDate(c, TruncLevel.YEAR), 1, 0, VarkaMatrix.base),
      (new TruncDate(c, TruncLevel.MONTH), 1, 0, VarkaMatrix.base),
      (new TruncDate(c, TruncLevel.QUARTER), 1, 0, VarkaMatrix.base),
      (new TruncDateDynamic(c, c1), 2, 0, VarkaMatrix.base),
      (new AddMonths(c, l), 1, 1, VarkaMatrix.base),
      (new MakeDate(c, c1, c2, true), 3, 0, VarkaMatrix.base),
      // The null form builds only a masked body, read there; one weight serves both forms.
      (new MakeDate(c, c1, c2, false), 3, 0, VarkaMatrix.base),
      (new GuardedDay(new IntArith(IntOp.ADD, Overflow.WRAP, c, c1)), 2, 0, VarkaMatrix.base),
      (new ConstDivide(new GuardedRange(c, -999L, 999L), 60, 1000L), 1, 0, VarkaMatrix.base),
      (new NarrowLane(new IntNeg(Overflow.WRAP, lc)), 1, 0, VarkaMatrix.base),
      (new WidenLane(new IntNeg(Overflow.WRAP, c)), 1, 0, VarkaMatrix.base),
      (new ConvertLane(new IntNeg(Overflow.WRAP, c), LaneType.FLOAT), 1, 0, VarkaMatrix.base),
      (new ReinterpretLane(new IntNeg(Overflow.WRAP, lc), LaneType.DOUBLE), 1, 0,
        VarkaMatrix.base),
      (new CrossLane(new Compare(CompareOp.LT, c, c1), LaneType.LONG), 2, 0, VarkaMatrix.base),
      // A local time under each count of steps, under the other forms of a step (VARKA-682,
      // VARKA-689), and by its zone's table (VARKA-686).
      (new ToLocal(lc, 0), 1, 0, VarkaMatrix.base),
      (new ToLocal(lc, 0), 1, 0, VarkaMatrix.base.withZoneForm(ZoneForm.ONE)),
      (new ToLocal(lc, 0), 1, 0, VarkaMatrix.base.withZoneForm(ZoneForm.STEPS_8)),
      (new ToLocal(lc, 0), 1, 0, VarkaMatrix.base.withZoneStep(ZoneStep.MASKED_ADD)),
      (new ToLocal(lc, 0), 1, 0,
        VarkaMatrix.base.withZoneForm(ZoneForm.STEPS_2).withZoneStepMask(false)),
      (new ToLocal(lc, 0), 1, 0,
        VarkaMatrix.base.withZoneForm(ZoneForm.STEPS_8).withZoneStepMask(false)),
      (new ToLocal(lc, 0), 1, 0, VarkaMatrix.base.withZoneForm(ZoneForm.TABLE)
        .withZoneIndex(ZoneIndex.MAP)),
      (new ToLocal(lc, 0), 1, 0, VarkaMatrix.base.withZoneForm(ZoneForm.TABLE)
        .withZoneIndex(ZoneIndex.SPILL)),
      (new DecimalColumn(0, LaneType.LONG, 9), 1, 0, VarkaMatrix.base),
      // The int arm, in a kernel driven at the int lane (VARKA-347 2.3).
      (new DecimalColumn(0, LaneType.INT, 9), 1, 0, VarkaMatrix.base),
      // A 128-bit column's two words, which share one load and check a body (VARKA-359).
      (new IntArith(IntOp.ADD, Overflow.WRAP, new DecimalWord(0, Word.LOW, 38),
        new DecimalWord(0, Word.HIGH, 38)), 1, 0, VarkaMatrix.base),
      // A body holding one word alone pays the whole load, the low word (Spark's inferred
      // isnotnull reads only it) or the high one.
      (new IntNeg(Overflow.WRAP, new DecimalWord(0, Word.LOW, 38)), 1, 0, VarkaMatrix.base),
      (new IntNeg(Overflow.WRAP, new DecimalWord(0, Word.HIGH, 38)), 1, 0, VarkaMatrix.base),
      (new WidenDecimal(new IntNeg(Overflow.WRAP, lc)), 1, 0, VarkaMatrix.base),
      // A shift by a word constant, written into the code (VARKA-360), and the wide product's
      // two words by a constant, one limb and two, which emit their lowered networks.
      (new BitOp(BitOpKind.SHR, lc, new WordConst(63)), 1, 0, VarkaMatrix.base),
      (new WideMul(lc, new LiteralSlot(0, LaneType.LONG), Word.HIGH, false), 1, 1,
        VarkaMatrix.base),
      (new WideMul(lc, new LiteralSlot(0, LaneType.LONG), Word.LOW, true), 1, 1,
        VarkaMatrix.base),
      // A scale-down's word emits its lowered network (VARKA-363); k = 6 over the first rung
      // keeps it inside the 16-deep budget every host has.
      (new ScaleDown(java.util.List.of(lc, lc1), 6,
        java.math.BigInteger.ONE.shiftLeft(64).subtract(java.math.BigInteger.ONE),
        ScaleRound.HALF_UP, 0), 2, 0, VarkaMatrix.base),
      // A pair product's two words (VARKA-362a): the lowered network, the cross terms and, for
      // word 0, the null rule's AND and OR for the two high words it does not read.
      (new PairMul(lc, new BitOp(BitOpKind.SHR, lc, new WordConst(63)), lc,
        new LiteralSlot(0, LaneType.LONG), 2, 1, false), 1, 1, VarkaMatrix.base),
      (new PairMul(lc, lc1, lc, new LiteralSlot(0, LaneType.LONG), 2, 0, false), 2, 1,
        VarkaMatrix.base),
      // A 128-bit output stored from its two words (VARKA-359).
      (new VarkaDecimalNodes.InterleaveDecimal(new DecimalWord(0, Word.LOW, 38),
        new DecimalWord(0, Word.HIGH, 38)), 1, 0, VarkaMatrix.base)) ++
      // A local time to an instant by each rule, under each count of steps and form of a step
      // (VARKA-690, VARKA-689), and by its zone's table (VARKA-693).
      (for {
        options <- VarkaZoneLadderSuite.STEP_FORMS.asScala.toSeq
            .map(VarkaMatrix.base.withZoneForm) :+
          VarkaMatrix.base.withZoneForm(ZoneForm.TABLE) :+
          VarkaMatrix.base.withZoneForm(ZoneForm.STEPS_2).withZoneStep(ZoneStep.MASKED_ADD) :+
          VarkaMatrix.base.withZoneForm(ZoneForm.STEPS_2).withZoneStepMask(false) :+
          VarkaMatrix.base.withZoneForm(ZoneForm.STEPS_8).withZoneStepMask(false)
        (node, inputs) <- Resolve.values.toSeq.map(r => (new ToInstant(lc, 0, r), 1)) :+
          ((new ToInstantKept(lc, lc1, 0), 2))
      } yield (node, inputs, 0, options))
    // The calendar nodes whose own tail reads no month, so their prefix elides the month step.
    def elidesMonthStep(n: VarkaVectorIR): Boolean =
      VarkaEmitBudget.isChrono(n) && !VarkaChronoLowering.tailReadsMarchMonth(n)
    def isConnective(n: VarkaVectorIR): Boolean = n match {
      case _: And | _: Or | _: Not | _: IsNotNull | _: IsNull | _: BoolCompare | _: CondIf |
          _: BoolNullSafeEq | _: CrossLane => true
      case _ => false
    }
    // What a node is expected to emit of a shape's lane calls.
    def emits(n: VarkaVectorIR, options: VarkaEmitOptions): Int = n match {
      case _: ColumnRef | _: LiteralSlot | _: BoolColumn | _: CondConst => 0
      case _ if isConnective(n) => 0
      // Its writes are a mask's toLong and two bitmap stores, none of them a lane call.
      case _: BoolOutput => 0
      case _ if elidesMonthStep(n) => VarkaEmitBudget.weightOf(n) - monthStep
      case _: Zoned => VarkaEmitBudget.weightOf(n, options, options.narrowConversionForm())
      case _ => VarkaEmitBudget.weightOf(n)
    }
    def nodes(n: VarkaVectorIR): Set[VarkaVectorIR] =
      Set(n) ++ VarkaVectorIR.childrenOf(n).toSeq.flatMap(nodes)
    val covered = scala.collection.mutable.Set.empty[Class[_]]
    for ((root, inputs, lits, options) <- rows) {
      val all = nodes(root)
      all.foreach { n =>
        covered += n.getClass
        // A word's pair, which owns its shared load and is no child of the tree, is covered by
        // the row of the word that projects it.
        n match {
          case w: DecimalWord =>
            covered += new VarkaLeafNodes.DecimalPair(w.ordinal, w.precision).getClass
          case _ =>
        }
      }
      // A condition's store is a mask call, and a null test over a column reads its column's
      // validity, never its values, so neither pays a lane call there.
      val store = if (root.isInstanceOf[Cond] || root.isInstanceOf[BoolOutput]) 0 else 1
      // A null test over a column reads the validity word rather than the values; over a
      // condition it lowers the condition and pays its loads. A boolean column reads its data
      // word as bits, not as a vector load.
      val onColumnWord = root match {
        case n: IsNotNull => !n.overCondition()
        case n: IsNull => !n.overCondition()
        case _ => false
      }
      val loads = if (onColumnWord) 0
        else inputs - all.collect { case b: BoolColumn => b.ordinal }.size
      // The decimal store's two interleaves are built once a body, in its prologue, and are paid
      // as a leaf's load is, by no weight: per part an iota (zero, addIndex), the second part's
      // offset, its half, its parity times the lane count and their sum, and under
      // REARRANGE the conversion to a shuffle (VarkaBodyEmitter.emitDecimalZip).
      val zipsDecimal = all.exists(n => n.isInstanceOf[WidenDecimal] ||
        n.isInstanceOf[VarkaDecimalNodes.InterleaveDecimal])
      val zip = if (!zipsDecimal) 0
        else 2 * 6 + 1 + (if (options.decimalStore() == DecimalStore.REARRANGE) 2 else 0)
      val overhead = loads + lits + store + zip
      val pairedColumns = all.toSeq.collect { case w: DecimalWord => w }
        .groupBy(_.pair()).count(_._2.size == 2)
      val expected =
        all.toSeq.map(emits(_, options)).sum -
          pairedColumns * VarkaEmitBudget.DECIMAL_PAIR_LOAD_WEIGHT
      val emitted = laneCalls(emitMulti(Seq(root), inputs, lits, options)._2) - overhead
      assert(emitted === expected,
        s"${VarkaVectorIR.canonical(root)} emits $emitted lane calls past its loads and store, " +
          s"and its nodes weigh $expected: recount " +
          all.filterNot(n => n.isInstanceOf[ColumnRef] || n.isInstanceOf[LiteralSlot])
            .map(n => s"${n.getClass.getSimpleName}=${VarkaEmitBudget.weightOf(n)}")
            .mkString(", "))
    }
    for (n <- rows.flatMap(r => nodes(r._1)).filter(isConnective)) {
      assert(VarkaEmitBudget.weightOf(n) === 1, s"$n is a connective, whose weight is the floor 1")
    }
    assert(VarkaEmitBudget.weightOf(c) === 0 && VarkaEmitBudget.weightOf(l) === 0)
    // Every record the IR permits, through its sealed sub-interfaces, has a row.
    def leaves(k: Class[_]): Seq[Class[_]] =
      Option(k.getPermittedSubclasses).map(_.toSeq.flatMap(leaves)).getOrElse(Seq(k))
    val missing = leaves(classOf[VarkaVectorIR]).filterNot(covered.contains)
    assert(missing.isEmpty, s"no register row for ${missing.map(_.getSimpleName).mkString(", ")}")
  }

  test("each calendar tail is what its node adds beside month(d) in one method", PinsDefaults) {
    // The other half of the calendar register: beside month(d), whose prefix keeps the month
    // step, a node adds exactly its tail, which is the arithmetic clause 2 of groupOutputs sums
    // against FUSED_CEILING. Wide enough that clause 1 alone puts the two in one method.
    val col = new ColumnRef(0)
    def ops(roots: Seq[VarkaVectorIR], inputs: Int, lits: Int, options: VarkaEmitOptions): Int =
      laneOps(emitMulti(roots, inputs, lits, options)._2, "loopDense0")
    val wide = VarkaMatrix.base.withGroupBudget(400)
    val month = new Month(col)
    val monthAlone = ops(Seq(month), 1, 0, VarkaMatrix.base)
    val tails = Seq[(String, VarkaVectorIR, Int, Int, Int)](
      ("year", new Year(col), VarkaEmitBudget.YEAR_TAIL_WEIGHT, 0, 1),
      ("dayofmonth", new DayOfMonth(col), VarkaEmitBudget.DAY_OF_MONTH_TAIL_WEIGHT, 0, 1),
      ("quarter", new Quarter(col), VarkaEmitBudget.QUARTER_TAIL_WEIGHT, 0, 1),
      ("dayofyear", new DayOfYear(col), VarkaEmitBudget.DAY_OF_YEAR_TAIL_WEIGHT, 0, 1),
      ("last_day", new LastDay(col), VarkaEmitBudget.LAST_DAY_TAIL_WEIGHT, 0, 1),
      ("trunc YEAR", new TruncDate(col, TruncLevel.YEAR), VarkaEmitBudget.TRUNC_YEAR_TAIL_WEIGHT,
        0, 1),
      ("trunc MONTH", new TruncDate(col, TruncLevel.MONTH),
        VarkaEmitBudget.TRUNC_MONTH_TAIL_WEIGHT, 0, 1),
      ("trunc QUARTER", new TruncDate(col, TruncLevel.QUARTER),
        VarkaEmitBudget.TRUNC_QUARTER_TAIL_WEIGHT, 0, 1))
    for ((name, node, tail, lits, inputs) <- tails) {
      val paired = ops(Seq(month, node), inputs, lits, wide)
      assert(paired === monthAlone + tail,
        s"month(d) beside $name emits $paired lane ops, not month's $monthAlone + tail $tail")
    }
    // The tails beside month(d) whose operands add a column or a literal of their own: the pair
    // reads that operand once more than month(d) alone, which the tail does not count.
    val addMonths = ops(Seq(month, new AddMonths(col, new LiteralSlot(0))), 1, 1, wide)
    assert(addMonths === monthAlone + 1 + VarkaEmitBudget.ADD_MONTHS_TAIL_WEIGHT,
      s"month(d) beside add_months emits $addMonths lane ops")
    val dynamic = ops(Seq(month, new TruncDateDynamic(col, new ColumnRef(1))), 2, 0, wide)
    assert(dynamic === monthAlone + 1 + VarkaEmitBudget.TRUNC_DYNAMIC_TAIL_WEIGHT,
      s"month(d) beside a dynamic trunc emits $dynamic lane ops")
  }

  test("with the prediction bounding groups, heavy outputs that share nothing stay within the " +
      "call-site budget, and the budget binds wherever the prediction cannot (VARKA-254)",
      PinsDefaults) {
    // Arm B lifts the group budget to the fused ceiling while the prediction runs with the plan's
    // margins and a call-site budget. Heavy outputs over separate columns share no prefix, so the
    // heavy-group exemption from the call-site check was never meant for them; a group B widens is
    // checked on predicted call sites whatever its width, so B packs none of them together. One
    // add_months alone is already past the budget (112 sites), which no grouping can help, so the
    // assertion is that B builds arm A's groups here, and that a group of several fits.
    val b = VarkaMatrix.base.withGroupBudgetUnderPrediction(false)
    val budget = VarkaEmitBudget.CALL_SITE_BUDGET
    def loops(roots: Seq[VarkaVectorIR], inputs: Int, lits: Int, o: VarkaEmitOptions): Int =
      methodNames(emitMulti(roots, inputs, lits, o)).count(isLoop(_, true))
    val makeDates: Seq[VarkaVectorIR] = (0 until 6).map { k =>
      val col = new ColumnRef(k)
      new MakeDate(new Year(col), new Month(col), new LiteralSlot(k), true)
    }
    val addMonths: Seq[VarkaVectorIR] =
      (0 until 3).map(k => new AddMonths(new ColumnRef(k), new LiteralSlot(k)))
    for ((name, roots, inputs) <- Seq(("six make_date", makeDates, 6),
        ("three add_months", addMonths, 3))) {
      assert(loops(roots, inputs, roots.size, b) === loops(roots, inputs, roots.size,
        VarkaMatrix.base.withGroupBudgetUnderPrediction(true)),
        s"$name: arm B packed outputs arm A keeps apart")
    }
    // A widened group stays checked when a later output joins it by reuse: year(d) and two cheap
    // outputs join by the prediction, and add_months(d) reuses year's prefix but alone is past
    // the budget, so it may not join them. Every method that holds more than one output fits.
    val d = new ColumnRef(0)
    val mixedHeavy: Seq[VarkaVectorIR] = Seq(new Year(d), new AddDays(d, new LiteralSlot(0)),
      new AddDays(d, new LiteralSlot(1)), new AddMonths(d, new LiteralSlot(2)))
    val planned = VarkaLoopEmitter.groupsForTest(mixedHeavy.asJava, b).asScala.map(_.size)
    val sites = groupSites(emitMulti(mixedHeavy, 1, 3, b)._2)
    assert(sites.size === 4 * planned.size, s"the build regrouped the plan: $planned, $sites")
    for ((size, g) <- planned.zipWithIndex if size > 1) {
      val over = sites.filter { case (m, n) => VarkaMethodNames.groupOf(m) == g && n > budget }
      assert(over.isEmpty, s"group $g of $size outputs is over the call-site budget: $over")
    }
    // Where the prediction cannot bound a group the budget binds as in arm A, byte for byte:
    // without the plan's margins, and without a call-site budget. The day of week twice over
    // two dates beside four cheap outputs: dayofweek and weekday weigh 16 and 15, so arm A gives
    // each its own group, while their call sites are few enough that the prediction admits them
    // together. (Cheap outputs alone would not show it: the prediction prices one at about 4.6
    // call sites against the 3 it emits, so with its margin it closes at sixteen, where the budget
    // does.)
    val d0 = new ColumnRef(0)
    val d1 = new ColumnRef(1)
    val cheap: Seq[VarkaVectorIR] = Seq(new DayOfWeek(d0), new WeekDay(d0), new DayOfWeek(d1),
      new WeekDay(d1)) ++ (0 until 4).map(k => new AddDays(d0, new LiteralSlot(k)))
    val a = VarkaMatrix.base.withGroupBudgetUnderPrediction(true)
    assert(loops(cheap, 2, 4, b) < loops(cheap, 2, 4, a),
      "arm B should widen the cheap group where it applies")
    for ((label, f) <- Seq[(String, VarkaEmitOptions => VarkaEmitOptions)](
        ("without the plan's margins", _.withPlanSize(false)),
        ("without a call-site budget", _.withCallSiteBudget(0)),
        ("without the prediction", _.withPredictGrouping(false)))) {
      assert(bodies(emitMulti(cheap, 2, 4, f(b))._2) === bodies(emitMulti(cheap, 2, 4, f(a))._2),
        s"$label, arm B must emit arm A's class")
    }
  }

  test("the shared-prefix ladder's groups at each fused ceiling are the ones its built class " +
      "keeps (VARKA-254)", PinsDefaults) {
    // m10/SCOPE.md item 63's second clause: the weights' first grouping of the ladder
    // VarkaSharedPrefixBenchmark measures - 64 cheap tails year(d) + k, and 60 make_date over
    // year(d) and month(d) - is the grouping the built class keeps, at every ceiling the benchmark
    // sweeps and with the prefix recomputed or materialized: one build, no reaction to a
    // measurement. The counts are pinned, so a weight that moves them is seen here.
    val col = new ColumnRef(0)
    val tails: Seq[VarkaVectorIR] = (0 until 64).map { k =>
      new IntArith(IntOp.ADD, Overflow.WRAP, new Year(col), new LiteralSlot(k))
    }
    val makeDates = VarkaHugeMethodProbe.ladder(60)
    val counts = for {
      (name, roots) <- Seq(("tails", tails), ("make_date", makeDates))
      ceiling <- Seq(400, 200, 100, 50)
      materialized <- Seq(false, true)
    } yield {
      val options = VarkaMatrix.base.withFusedCeiling(ceiling)
        .withMaterializeChronoPrefix(materialized)
      val trace = new VarkaEmitTrace
      val bytes = VarkaLoopEmitter.emitTraced(s"org.apache.spark.sql.varka.execution.Ladder" +
        s"$name$ceiling$materialized", roots.asJava, 1, roots.size, options, trace)
      assert(trace.builds === 1, s"$name at ceiling $ceiling, materialized $materialized: " +
        s"${trace.builds} builds, ${trace.reactions()}")
      (name, ceiling, materialized) ->
        VarkaEmitterTestSupport.methodNames(bytes).asScala.count(isLoop(_, true))
    }
    // Under the defaults the ceilings below 400 do not move the cheap tails: their groups are the
    // call-site budget's, the prefix recomputed taking eight and materialized five. The make_date
    // rungs are heavy enough that the ceiling decides, down to one a method at 100. The tails took
    // six and four until VARKA-335 refitted the prices on the bitwise grammar, whose larger
    // sites margin closes their groups earlier (`VARKA-335.md` 9).
    for (((name, ceiling, materialized), loops) <- counts) {
      val want = (name, ceiling, materialized) match {
        case ("tails", _, false) => 8
        case ("tails", _, true) => 5
        case (_, 400, _) => 10
        case (_, 200, _) => 20
        case _ => 60
      }
      assert(loops === want, s"$name at ceiling $ceiling, materialized $materialized")
    }
  }

  /** Every lane op `loopDense0` runs, on whichever vector type it runs it: what a weight counts. */
  private def vectorOps(bytes: Array[Byte], method: String = "loopDense0"): Int =
    Seq("IntVector", "LongVector", "FloatVector", "DoubleVector", "Vector").map { owner =>
      VarkaEmitterTestSupport.invocationCount(bytes, method, s"jdk.incubator.vector.$owner")
    }.sum

  test("a constant division weighs the larger of its two forms, counted over every vector type",
      PinsDefaults) {
    // The division's register, asserted off the class file as the calendar register above is.
    // Each lane has two forms and a body picks one after the groups are formed, so the weight is
    // the larger. The count takes in every vector type: the int lane's multiply-high form runs
    // eight of its eleven operations on LongVector and on Vector itself, which a count of
    // IntVector calls alone would miss. A division by one emits nothing of its own, so a
    // division's count is its body's less that body's, which takes out the load and the store.
    def division(lane: LaneType, d: Long): ConstDivide =
      if (lane == LaneType.INT) new ConstDivide(new ColumnRef(0, lane), d)
      else new ConstDivide(new ColumnRef(0, lane), d, ConstDivide.EXACT_DIVIDEND_BOUND)
    def ops(lane: LaneType, d: Long, options: VarkaEmitOptions): Int = {
      def body(divisor: Long): Int =
        vectorOps(emitMulti(Seq(division(lane, divisor)), 1, 0, options)._2)
      body(d) - body(1)
    }
    // The int lane, at every divisor the IR grammar draws: the multiply-high form by default,
    // the conversion through double lanes as the reference arm.
    for (d <- Seq(2L, 3L, 7L, 12L, 100L, -3L, -12L)) {
      val mulHi = ops(LaneType.INT, d, VarkaMatrix.base)
      val converting = ops(LaneType.INT, d, VarkaMatrix.base.withMulHiDivide(false))
      assert(mulHi > converting, s"/$d: the multiply-high form should be the larger")
      val weight = VarkaEmitBudget.weightOf(division(LaneType.INT, d))
      assert(weight === mulHi,
        s"/$d weighs $weight and emits $mulHi lane ops - recount INT_CONST_DIVIDE_WEIGHT")
    }
    // The long lane: the conversion form where the host's conversions intrinsify, as at
    // AVX-512, and the magic-number form where they do not, as at AVX2.
    for (d <- Seq(60L, 1000L, -7L)) {
      val converting = ops(LaneType.LONG, d, VarkaMatrix.base.withUseAVX(3))
      // The form is named: by default a JVM of two long lanes takes the one of thirteen.
      val magic = ops(LaneType.LONG, d, VarkaMatrix.base.withUseAVX(2)
        .withLongDivide(VarkaEmitOptions.LongDivide.CORRECTED))
      assert(magic > converting, s"/$d: the magic form should be the larger")
      val weight = VarkaEmitBudget.weightOf(division(LaneType.LONG, d))
      assert(weight === magic,
        s"/$d weighs $weight and emits $magic lane ops - recount LONG_CONST_DIVIDE_WEIGHT")
    }
  }

  test("a bigint conversion to a floating lane weighs its AVX2 form: the largest for a double, " +
      "the emitted one for a float", PinsDefaults) {
    // One convertShape at level 3, and below it VarkaConversionLowering's form, whose calls the
    // weight counts. For L2D that is the largest of its forms, part 343b1's split, since the
    // budget does not ask which emits; the XOR split and the bounded L2D, three calls and its
    // guard's two compares, are smaller. For L2F it is the form the emission takes: the default,
    // the rounding to odd, at its 24 calls, so that a kernel's grouping does not move without an
    // option set, and the windowed form at its 31, since its method holds both its arms. Both
    // steps of the rounding to odd emit the same count, and the scalar form two calls a lane and
    // its zero vector.
    import VarkaEmitOptions.NarrowConversionForm
    import VarkaEmitOptions.WideConversionForm._
    def ops(target: LaneType, options: VarkaEmitOptions): Int = vectorOps(emitMulti(
      Seq(new ConvertLane(new ColumnRef(0, LaneType.LONG), target)), 1, 0, options)._2)
    def form(target: LaneType, options: VarkaEmitOptions): Int =
      ops(target, options) - ops(target, VarkaMatrix.base.withUseAVX(3)) + 1
    val avx2 = VarkaMatrix.base.withUseAVX(2).withRoundToOddByShifts(false)
      .withNarrowConversionForm(NarrowConversionForm.ROUND_TO_ODD)
    val windowed = avx2.withNarrowConversionForm(NarrowConversionForm.WINDOWED)
    for ((target, options) <- Seq(LaneType.DOUBLE -> avx2.withWideConversionForm(SPLIT),
        LaneType.FLOAT -> windowed, LaneType.FLOAT -> windowed.withRoundToOddByShifts(true),
        LaneType.FLOAT -> avx2, LaneType.FLOAT -> avx2.withRoundToOddByShifts(true))) {
      val weight = VarkaEmitBudget.weightOf(new ConvertLane(new ColumnRef(0, LaneType.LONG),
        target), options, options.narrowConversionForm())
      val emits = form(target, options)
      assert(weight === emits, s"$target weighs $weight and its AVX2 form emits $emits lane ops")
    }
    val xorSplit = form(LaneType.DOUBLE, avx2.withWideConversionForm(XOR_SPLIT))
    assert(xorSplit === VarkaConversionLowering.XOR_SPLIT_CALLS, s"the XOR split emits $xorSplit")
    val magic = form(LaneType.DOUBLE, avx2.withWideConversionForm(MAGIC))
    assert(magic === 5 && magic < xorSplit, s"the magic emits $magic")
    for (shifts <- Seq(false, true)) {
      val odd = form(LaneType.FLOAT, avx2.withRoundToOddByShifts(shifts))
      assert(odd === VarkaConversionLowering.ODD_CALLS, s"the rounding to odd emits $odd")
    }
    val longConversion = new ConvertLane(new ColumnRef(0, LaneType.LONG), LaneType.FLOAT)
    assert(VarkaEmitBudget.weightOf(longConversion) === VarkaConversionLowering.ODD_CALLS)
    val defaults = VarkaEmitOptions.DEFAULTS.withUseAVX(2)
    assert(VarkaEmitBudget.weightOf(longConversion, defaults, defaults.narrowConversionForm()) ===
      VarkaConversionLowering.ODD_CALLS, "the default options weigh the rounding to odd's calls")
    for (lanes <- Seq(2, 4, 8)) {
      val scalar = form(LaneType.FLOAT, avx2.withNarrowConversionForm(NarrowConversionForm.SCALAR)
        .withLanesOverride(lanes)) - form(LaneType.FLOAT, avx2.withLanesOverride(lanes)) +
        VarkaConversionLowering.ODD_CALLS
      assert(scalar === VarkaConversionLowering.scalarCalls(lanes),
        s"the scalar form emits $scalar at $lanes long lanes")
    }
  }

  test("a floating conversion to bigint weighs the form the options choose: the assembly, or " +
      "under MAGIC the truncated magic (VARKA-343)", PinsDefaults) {
    // ConvertLane.props() holds the assembly's weight, the default's; weightOf under the options
    // reads wideConversionForm, so a kernel's grouping sees the truncated magic's calls where the
    // arm is taken and the assembly's where it is not: under XOR_SPLIT and SPLIT. A math port's
    // reduction k never takes the magic: it weighs its int form or the assembly. An F2L adds
    // its F2D. The last loop holds both counts to what the emitter writes, counted as the L2D
    // forms above are: the level-2 kernel's lane calls less the level-3 kernel's, plus that
    // kernel's one conversion.
    import VarkaEmitOptions.WideConversionForm._
    val avx2 = VarkaMatrix.base.withUseAVX(2)
    val d2l = new ConvertLane(new ColumnRef(0, LaneType.DOUBLE), LaneType.LONG)
    val f2l = new ConvertLane(new ColumnRef(0, LaneType.FLOAT), LaneType.LONG)
    val k = new ConvertLane(new ColumnRef(0, LaneType.DOUBLE), LaneType.LONG, true)
    def weight(n: ConvertLane, options: VarkaEmitOptions): Int =
      VarkaEmitBudget.weightOf(n, options, options.narrowConversionForm())
    val magic = avx2.withWideConversionForm(MAGIC)
    assert(weight(d2l, magic) === VarkaConversionLowering.TRUNCATED_MAGIC_CALLS)
    assert(weight(f2l, magic) === VarkaConversionLowering.TRUNCATED_MAGIC_CALLS + 1)
    // A math port's k takes the int form (D2I then I2L, VARKA-761c) where the kernel bakes two
    // or four long lanes, and the assembly otherwise, MAGIC or not.
    assert(weight(k, magic) === (if (VarkaConversionLowering.takesIntForm(magic, k)) {
      VarkaConversionLowering.INT_FORM_CALLS
    } else {
      VarkaConversionLowering.ASSEMBLY_CALLS
    }), "k weighs the form it takes")
    assert(weight(k, magic.withLanesOverride(8)) === VarkaConversionLowering.ASSEMBLY_CALLS,
      "k keeps the assembly at eight long lanes")
    for (form <- Seq(SPLIT, XOR_SPLIT)) {
      assert(weight(d2l, avx2.withWideConversionForm(form)) ===
        VarkaConversionLowering.ASSEMBLY_CALLS)
      assert(weight(f2l, avx2.withWideConversionForm(form)) ===
        VarkaConversionLowering.ASSEMBLY_CALLS + 1)
    }
    // The defaults' form at four long lanes, where AUTO is the magic and the unknown level has no
    // scalar lanes to take: the props() weight, the assembly's.
    val four = VarkaEmitOptions.DEFAULTS.withLanesOverride(4)
    assert(VarkaEmitBudget.weightOf(d2l, four, four.narrowConversionForm()) ===
      VarkaConversionLowering.ASSEMBLY_CALLS)
    def ops(n: ConvertLane, options: VarkaEmitOptions): Int =
      vectorOps(emitMulti(Seq(n), 1, 0, options)._2)
    val rows = Seq(d2l -> magic, d2l -> avx2.withWideConversionForm(XOR_SPLIT),
      f2l -> magic, f2l -> avx2.withWideConversionForm(XOR_SPLIT), k -> magic)
    val off = rows.flatMap { case (n, options) =>
      val emits = ops(n, options) - ops(n, options.withUseAVX(3)) + 1
      Option.when(weight(n, options) != emits)(
        s"${n.child.laneType}->LONG k=${n.portK} ${options.wideConversionForm}: weighs " +
          s"${weight(n, options)}, emits $emits")
    }
    assert(off.isEmpty, off.mkString("; "))
  }

  test("a scalar bigint conversion to float with no baked long lane count weighs the rounding " +
      "to odd it emits", PinsDefaults) {
    // The scalar form reads each long lane at a constant index, so with no baked long lane count
    // the lowering emits the rounding to odd instead (VarkaConversionLowering.narrowForm). The
    // grouping must weigh that form's 24 calls, not the scalar form's 17 at eight lanes, or a
    // group goes over its budget unseen. Both routes to no baked count are taken: validity by
    // width off, and a lane override with no long species.
    val scalar = VarkaMatrix.base.withUseAVX(2)
      .withNarrowConversionForm(VarkaEmitOptions.NarrowConversionForm.SCALAR)
    val conversion = new ConvertLane(new ColumnRef(0, LaneType.LONG), LaneType.FLOAT)
    def ops(options: VarkaEmitOptions): Int =
      vectorOps(emitMulti(Seq(conversion), 1, 0, options)._2)
    for (options <- Seq(scalar.withValidityByWidth(false), scalar.withLanesOverride(16))) {
      val emits = ops(options) - ops(options.withUseAVX(3)) + 1
      assert(emits === VarkaConversionLowering.ODD_CALLS, s"the unbaked scalar form emits $emits")
      val weight = VarkaLoopEmitter.runsForTest(java.util.List.of(conversion), options)
        .get(0).get(0).ops()
      assert(weight === emits, s"the conversion weighs $weight and emits $emits lane ops")
    }
  }

  test("a floating conversion to bigint by scalar lanes weighs its calls at the baked lane " +
      "count, and the assembly it emits without one (VARKA-796)", PinsDefaults) {
    // wideConversionForm=SCALAR casts each lane: two calls a lane and the zero vector, as the
    // L2F scalar form does, for a D2L and, after its F2D, an F2L. With no baked long lane count
    // there is no constant index to name, so the lowering emits the assembly and the grouping
    // must weigh that (VarkaConversionLowering.weighedOptions), not the scalar form's 17 calls
    // at eight lanes. Both routes to no baked count are taken, as for the L2F form above.
    import VarkaEmitOptions.WideConversionForm.SCALAR
    val scalar = VarkaMatrix.base.withUseAVX(2).withWideConversionForm(SCALAR)
    val d2l = new ConvertLane(new ColumnRef(0, LaneType.DOUBLE), LaneType.LONG)
    val f2l = new ConvertLane(new ColumnRef(0, LaneType.FLOAT), LaneType.LONG)
    def ops(n: ConvertLane, options: VarkaEmitOptions): Int =
      vectorOps(emitMulti(Seq(n), 1, 0, options)._2)
    def emits(n: ConvertLane, options: VarkaEmitOptions): Int =
      ops(n, options) - ops(n, options.withUseAVX(3)) + 1
    for (lanes <- Seq(2, 4, 8)) {
      val options = scalar.withLanesOverride(lanes)
      assert(emits(d2l, options) === VarkaConversionLowering.scalarCalls(lanes),
        s"the scalar D2L emits ${emits(d2l, options)} lane ops at $lanes long lanes")
      assert(emits(f2l, options) === VarkaConversionLowering.scalarCalls(lanes) + 1,
        s"the scalar F2L emits ${emits(f2l, options)} lane ops at $lanes long lanes")
    }
    assert(VarkaEmitBudget.weightOf(d2l, scalar, scalar.narrowConversionForm()) ===
      VarkaConversionLowering.scalarCalls(VarkaEmitBudget.SCALAR_WEIGHT_LANES))
    assert(VarkaEmitBudget.weightOf(f2l, scalar, scalar.narrowConversionForm()) ===
      VarkaConversionLowering.scalarCalls(VarkaEmitBudget.SCALAR_WEIGHT_LANES) + 1)
    for (n <- Seq(d2l, f2l);
        options <- Seq(scalar.withValidityByWidth(false), scalar.withLanesOverride(16))) {
      val emitted = emits(n, options)
      val assembly = VarkaConversionLowering.ASSEMBLY_CALLS +
        (if (n.child.laneType == LaneType.FLOAT) 1 else 0)
      assert(emitted === assembly, s"the unbaked scalar form emits $emitted")
      val weight = VarkaLoopEmitter.runsForTest(java.util.List.of(n), options).get(0).get(0).ops()
      assert(weight === emitted, s"the conversion weighs $weight and emits $emitted lane ops")
    }
  }

  test("AUTO is the scalar lanes at two long lanes and the magic at four, for a D2L, an F2L " +
      "and the last step of a floor and a ceiling to bigint (VARKA-796)", PinsDefaults) {
    import VarkaEmitOptions.WideConversionForm._
    val auto = VarkaMatrix.base.withUseAVX(2).withWideConversionForm(AUTO)
    val unknown = VarkaEmitOptions.DEFAULTS.withLanesOverride(2)
    val d2l = new ConvertLane(new ColumnRef(0, LaneType.DOUBLE), LaneType.LONG)
    val f2l = new ConvertLane(new ColumnRef(0, LaneType.FLOAT), LaneType.LONG)
    def ops(n: VarkaVectorIR, options: VarkaEmitOptions): Int =
      vectorOps(emitMulti(Seq(n), 1, 0, options)._2)
    // The lane calls a level adds over level 3, where the one conversion is one call.
    def emits(n: VarkaVectorIR, options: VarkaEmitOptions): Int =
      ops(n, options) - ops(n, options.withUseAVX(3)) + 1
    def weight(n: VarkaVectorIR, options: VarkaEmitOptions): Int =
      VarkaEmitBudget.weightOf(n, options, options.narrowConversionForm())
    for ((n, extra) <- Seq(d2l -> 0, f2l -> 1)) {
      for (options <- Seq(auto.withLanesOverride(2), unknown)) {
        assert(emits(n, options) === VarkaConversionLowering.scalarCalls(2) + extra,
          s"${n.child.laneType} at two lanes, level ${options.useAVX}: ${emits(n, options)}")
      }
      for (lanes <- Seq(4, 8)) {
        val options = auto.withLanesOverride(lanes)
        assert(emits(n, options) === VarkaConversionLowering.TRUNCATED_MAGIC_CALLS + extra,
          s"${n.child.laneType} at $lanes lanes: ${emits(n, options)}")
        assert(weight(n, options) === emits(n, options), s"the weight at $lanes lanes")
      }
      // The grouping weighs the scalar lanes at SCALAR_WEIGHT_LANES, whatever the two lanes emit.
      assert(weight(n, auto.withLanesOverride(2)) ===
        VarkaConversionLowering.scalarCalls(VarkaEmitBudget.SCALAR_WEIGHT_LANES) + extra)
    }
    // A floor and a ceiling: the default arm's last step is one conversion call, and the scalar
    // lanes' calls where the form is SCALAR, which an explicit one takes at every width, weighed
    // at SCALAR_WEIGHT_LANES; where no long lane count is baked it is still the one call.
    val x = new ColumnRef(0, LaneType.DOUBLE)
    for (mode <- Seq(RoundMode.FLOOR, RoundMode.CEIL)) {
      val r = new RoundToIntegral(mode, x, LaneType.LONG)
      val scalar = auto.withWideConversionForm(SCALAR)
      val level3 = scalar.withUseAVX(3)
      for (lanes <- Seq(2, 4, 8)) {
        // The default arm's last step is one conversion call, which the scalar lanes replace.
        val xor = scalar.withWideConversionForm(XOR_SPLIT)
        assert(ops(r, scalar.withLanesOverride(lanes)) - ops(r, xor.withLanesOverride(lanes)) ===
          VarkaConversionLowering.scalarCalls(lanes) - 1, s"$mode at $lanes lanes")
        // AUTO is the scalar arm at two lanes and the magic arm at four and eight.
        val resolved = auto.withWideConversionForm(if (lanes == 2) SCALAR else MAGIC)
        assert(ops(r, auto.withLanesOverride(lanes)) === ops(r, resolved.withLanesOverride(lanes)),
          s"$mode under AUTO at $lanes lanes")
      }
      assert(weight(r, scalar.withLanesOverride(8)) - weight(r, level3.withLanesOverride(8)) ===
        VarkaConversionLowering.scalarCalls(VarkaEmitBudget.SCALAR_WEIGHT_LANES) - 1)
      assert(weight(r, auto.withLanesOverride(4)) ===
        weight(r, auto.withWideConversionForm(MAGIC).withLanesOverride(4)),
        s"$mode takes the magic arm at four")
      for (options <- Seq(scalar.withValidityByWidth(false), scalar.withLanesOverride(16))) {
        assert(ops(r, options) === ops(r, options.withWideConversionForm(XOR_SPLIT)),
          s"the unbaked $mode keeps the one conversion call")
      }
    }
  }

  test("int-lane divisions over four columns take a loop method each, and a subtraction from " +
      "one joins its division", PinsDefaults) {
    // The budget's rule, which is what this pins: the prediction bounds groups by default
    // (VARKA-254), and the budget binds where it cannot and under groupBudgetUnderPrediction.
    // extract(YEAR FROM ym) over four year-month interval columns: the shape a single output
    // cannot show, since one division alone forms one group whatever it weighs. Two divisions
    // weigh 22 against GROUP_BUDGET's 16, so no two share a loop method.
    def years(c: Int): VarkaVectorIR = new ConstDivide(new ColumnRef(c, LaneType.INT), 12)
    val four = (0 until 4).map(years)
    def loops(bytes: Array[Byte]): Seq[String] =
      VarkaEmitterTestSupport.methodNames(bytes).asScala.toSeq.filter(isLoop(_, true))
    val budget = VarkaMatrix.base.withGroupBudgetUnderPrediction(true)
    assert(loops(emitMulti(four, 4, 0, budget)._2) === (0 until 4).map(g => s"loopDense$g"))
    // extract(YEAR FROM ym) - 1 beside extract(YEAR FROM ym): only the checked subtraction is
    // new to the division's group, and 11 + 5 is the budget exactly.
    val minusOne = new IntArith(IntOp.SUB, Overflow.FAIL, years(0), new LiteralSlot(0))
    assert(loops(emitMulti(Seq(years(0), minusOne), 1, 1, budget)._2) === Seq("loopDense0"))
    // The four answer as the reference evaluator does at both widths, over dividends of both
    // signs and on either side of the multiples of twelve.
    val data = (c: Int, i: Int) => (i - 500) * (c + 7) + i % 12
    val patterns = Seq(
      Seq.fill(4)((_: Int) => false),
      Seq.tabulate(4)(c => (i: Int) => (i + c) % 5 == 0))
    for (lanes <- Seq(4, 16)) {
      checkMatrix(four, 4, Array.empty[Int], Seq(1, 17, 1031), patterns, data = data,
        ctx = s"four divisions at $lanes lanes",
        options = VarkaMatrix.base.withGroupBudgetUnderPrediction(true).withLanesOverride(lanes))
    }
  }

  test("sharing the prefix moves the epilogue's HugeMethodLimit crossing, and the bitmap " +
    "pass and the elided locals move " +
      "it again: unshared 21 to 24, shared 45 to 57", PinsDefaults) {
    // This is what step B1 was for, measured in the single-epilogue form (budget 0) that VARKA-24
    // chose: one epilogue over *every* output, whose size grows with the whole projection rather
    // than with a group. VARKA-87 split it per group; the crossing stays pinned here as the fact
    // that split answers (singleEpilogueSize measures that form). Four fields over one date
    // repeat the decomposition four times; sharing it is most of the method.
    //
    // The outputs must be distinct nodes to count: the IR's records compare by value, so
    // year(d) twice is one node and the emitter already emits it once. Four fields per date
    // over as many dates as the width needs is the shape VARKA-44 measured.
    //
    // The boundary moves whenever a calendar prefix changes - VARKA-44, 51, 48, 54, 223 and 239
    // each moved it, and their plans hold the numbers - which is why it is measured here rather
    // than reasoned about. The limit itself is HotSpot's HugeMethodLimit, past which it gives up
    // on compiling the method at all (interpreted, boxed vectors, on every batch whose length is
    // not a lane multiple).
    def fields(dates: Int): Seq[VarkaVectorIR] = (0 until dates).flatMap { c =>
      val col = new ColumnRef(c)
      Seq[VarkaVectorIR](new Year(col), new Month(col), new DayOfMonth(col), new Quarter(col))
    }
    val limit = VarkaEmitBudget.HUGE_METHOD_LIMIT
    // With the bitmap pass on by default (VARKA-70), every word in these methods is dead, so
    // epilogueMasked is epilogueDense's bytes and the crossing is the dense epilogue's; and
    // that epilogue does not build the validity segments the pass writes for it (VARKA-239).
    // Unshared, 23 fit (7948) and 24 cross (8416); shared, 56 fit (7570) and 57 cross (8122).
    // A shared prefix visits its date once and keeps no slot for it (VARKA-223); an unshared
    // one visits it for every field, so the slot is read there. The per-group arm, which
    // builds and writes the segments, crosses earlier, asserted beside.
    assert(singleEpilogueSize(fields(6).take(23), 12, unshared) < limit)
    assert(singleEpilogueSize(fields(6), 12, unshared) > limit)
    assert(singleEpilogueSize(fields(12), 12, sharing) < limit,
      "forty-eight shared outputs fit under the pass; the boundary is further out")
    assert(singleEpilogueSize(fields((57 + 3) / 4).take(57 - 1), 15,
      sharing) < limit)
    val past = singleEpilogueSize(fields((57 + 3) / 4).take(57), 15,
      sharing)
    assert(past > limit,
      s"57 shared calendar outputs now fit in $past bytes - the pass reaches " +
        "further than this test records, so the crossings above are stale")
    // The reference variant: 20 fit and 21 cross unshared, 44 fit and 45 cross shared.
    val perGroupUnshared = unshared.withValidityByBitmap(false)
    val perGroupShared = sharing.withValidityByBitmap(false)
    assert(singleEpilogueSize(fields(5), 12, perGroupUnshared) < limit)
    assert(singleEpilogueSize(fields(6).take(21), 12, perGroupUnshared) > limit)
    assert(singleEpilogueSize(fields(11), 12, perGroupShared) < limit)
    assert(singleEpilogueSize(fields(12).take(45), 12, perGroupShared) > limit)
  }

  test("the driver stays under HugeMethodLimit on the output ladder, with the pass " +
      "on and off, and the pass costs the 48-output driver what prediction 6 said", PinsDefaults) {
    // The driver is one method for every output and the one method every batch runs. When the
    // pass was designed it measured 2409 bytes at 44 outputs against the epilogue's 8058 of
    // that time, and 2624 at 48 (VARKA-70.md 6.1). The pass adds about ten bytes
    // per served single-input output - one call with its operand pushes, less the zero it
    // replaces - so the 48-output driver was predicted under 500 bytes larger. These are the
    // unrolled driver's sizes; the driver from a table (the default, VARKA-190) is its
    // calls alone and passes nothing per output.
    def fields(dates: Int): Seq[VarkaVectorIR] = (0 until dates).flatMap { c =>
      val col = new ColumnRef(c)
      Seq[VarkaVectorIR](new Year(col), new Month(col), new DayOfMonth(col), new Quarter(col))
    }
    for (dates <- Seq(5, 11, 12); (base, layout) <- Seq((sharing, "shared"),
        (unshared, "unshared")); on <- Seq(true, false)) {
      val bytes = emitMulti(fields(dates), dates, 0,
        base.withValidityByBitmap(on).withDriverOutputTable(false))._2
      val driver = VarkaEmitterTestSupport.codeSize(bytes, "runMasked")
      assert(driver < VarkaEmitBudget.HUGE_METHOD_LIMIT,
        s"$layout, $dates dates, pass=$on: runMasked is $driver bytes")
    }
    val off = VarkaEmitterTestSupport.codeSize(
      emitMulti(fields(12), 12, 0,
        sharing.withValidityByBitmap(false).withDriverOutputTable(false))._2, "runMasked")
    val on = VarkaEmitterTestSupport.codeSize(
      emitMulti(fields(12), 12, 0,
        sharing.withValidityByBitmap(true).withDriverOutputTable(false))._2, "runMasked")
    assert(on > off && on - off < 600,
      s"48 outputs: the driver went from $off to $on bytes; prediction 6 said under 500 more")
  }

  test("the emitted class is measured in the JVM's own units, and the reader agrees with " +
      "the one the suites use") {
    // Weight is the emitter's proxy for size; this is the size. The two class-file readers -
    // VarkaEmittedClass in main, which the emitter and the tools use, and the test support's
    // codeSize - must agree method for method, or a size a test pins is not the size a tool
    // prints. The run method's parameter slots are the int lane's signature: six arrays and
    // an int, plus `this`.
    val (_, bytes) = emitMulti(Seq(new Year(new ColumnRef(0))), 1, 0)
    val measured = VarkaEmittedClass.measure(bytes)
    VarkaEmitterTestSupport.methodNames(bytes).asScala.filter(_ != "<init>").foreach { m =>
      assert(measured.codeLength.get(m) === VarkaEmitterTestSupport.codeSize(bytes, m),
        s"$m: the two readers disagree")
      // The fourth measure, the Vector API call sites the call-site budget bounds (VARKA-209):
      // the vector classes' invocations as the suites count them, and none of the masks'.
      val vectors = Seq("IntVector", "LongVector", "DoubleVector", "Vector").map(c =>
        VarkaEmitterTestSupport.invocationCount(bytes, m, s"jdk.incubator.vector.$c")).sum
      assert(measured.vectorCallSites.get(m) === vectors, s"$m: the call-site readers disagree")
    }
    assert(measured.vectorCallSites.get("loopDense0") > 30,
      "a year decomposition is thirty-odd lane operations")
    assert(measured.parameterSlots.get("run") === 8)
    assert(measured.constantPoolCount > 0 && measured.constantPoolCount < 1000,
      s"one-output kernel: ${measured.constantPoolCount} constant pool entries")
    assert(VarkaEmitBudget.overLimits(measured).isEmpty)
  }

  test("a make_date ladder crosses HugeMethodLimit in the masked epilogue at 13 outputs and " +
      "the dense one at 15, with every loop method under it (VARKA-87)", PinsDefaults) {
    // VARKA-87.md 2.2 and 2.3: the epilogue holds every output while the loop is grouped,
    // so on this family the epilogue is the first method over 8000 bytes, and past it HotSpot
    // never compiles it - PrintCompilation shows the 16-output dense epilogue absent at every
    // tier and present under -XX:-DontCompileHugeMethods. The rungs are pinned rather than the
    // sizes, because a lowering change moves the bytes and this test should say when it moved
    // the crossing. The overLimits reader has to name exactly the two epilogues at 16 outputs
    // and nothing else, since the loop methods are grouped under the budget.
    def ladder(n: Int): Seq[VarkaVectorIR] = (0 until n).map { k =>
      val col = new ColumnRef(0)
      new MakeDate(new Year(col), new Month(col), new LiteralSlot(k), true)
    }
    val limit = VarkaEmitBudget.HUGE_METHOD_LIMIT
    // The single-epilogue reference form, which is what crosses: the default splits the
    // epilogue (VARKA-87).
    val single = VarkaMatrix.base.withMethodByteBudget(0)
    def size(n: Int, method: String): Int =
      VarkaEmitterTestSupport.codeSize(emitMulti(ladder(n), 1, n, single)._2, method)
    assert(size(12, "epilogueMasked") < limit && size(13, "epilogueMasked") > limit)
    // The dense epilogue does not build the validity segments it never writes (VARKA-239): 14
    // outputs fit (7923) and 15 cross (8564).
    assert(size(14, "epilogueDense") < limit && size(15, "epilogueDense") > limit)
    val at16 = VarkaEmittedClass.measure(emitMulti(ladder(16), 1, 16, single)._2)
    at16.codeLength.asScala.filter(e => isLoop(e._1)).foreach { case (m, bytes) =>
      assert(bytes < limit, s"$m is $bytes bytes: a loop method over HugeMethodLimit")
    }
    val over = VarkaEmitBudget.overLimits(at16).asScala
    assert(over.size === 2 && over.forall(_.contains("HugeMethodLimit")), over.mkString("\n"))
    assert(over.exists(_.startsWith("epilogueDense ")) &&
      over.exists(_.startsWith("epilogueMasked ")), over.mkString("\n"))
  }

  test("under the byte budget a loop method sets up only its group's outputs and literals, " +
      "and answers the same (VARKA-87, step 3a)", PinsDefaults) {
    // VARKA-87.md 2.6.2: a loop method that materialized the destination segments of every
    // output in the kernel and loaded every literal would grow with the whole kernel - the term
    // a regroup could never shrink - and past 255 locals every load would take a wide prefix.
    // Under the switch the group sets up what it writes and reads. The op count
    // is untouched by construction, the driver is untouched, and a kernel of one group has
    // nothing to drop, so its loop methods' bytes are identical. The epilogue is step 4's.
    def ladder(n: Int): Seq[VarkaVectorIR] = (0 until n).map { k =>
      val col = new ColumnRef(0)
      new MakeDate(new Year(col), new Month(col), new LiteralSlot(k), true)
    }
    // The recomputing arm: the materialized prefix (VARKA-198) needs the budget's per-group
    // methods, so the legacy form cannot carry it, and the switch this test reads would
    // otherwise move the producer's op count by its stores.
    val recompute = VarkaMatrix.base.withMaterializeChronoPrefix(false)
    val on = recompute.withMethodByteBudget(VarkaEmitBudget.HUGE_METHOD_LIMIT)
    val legacy = recompute.withMethodByteBudget(0)
    def sizes(n: Int, options: VarkaEmitOptions): Map[String, Int] = {
      val bytes = emitMulti(ladder(n), 1, n, options)._2
      VarkaEmitterTestSupport.methodNames(bytes).asScala.filter(_ != "<init>")
        .map(m => m -> VarkaEmitterTestSupport.codeSize(bytes, m)).toMap
    }
    def ops(n: Int, options: VarkaEmitOptions, method: String): Int =
      VarkaEmitterTestSupport.invocationCount(
        emitMulti(ladder(n), 1, n, options)._2, method, "jdk.incubator.vector.IntVector")

    val (off60, on60) = (sizes(60, legacy), sizes(60, on))
    for (m <- off60.keys if isLoop(m)) {
      assert(on60(m) < off60(m), s"$m: ${off60(m)} -> ${on60(m)} bytes, expected smaller")
      assert(ops(60, on, m) === ops(60, legacy, m), s"$m: the op count moved")
    }
    // The driver sets up every output either way; what it gains is one call per epilogue the
    // switch splits off (step 4), a few bytes each, never a setup term.
    val groups = off60.keys.count(isLoop(_, false))
    for (m <- VarkaMethodNames.DRIVERS.asScala) {
      val grew = on60(m) - off60(m)
      assert(grew > 0 && grew <= 32 * (groups - 1),
        s"$m: ${off60(m)} -> ${on60(m)} bytes for ${groups - 1} more epilogue calls")
    }
    val loopsAndDrivers = (m: Map[String, Int]) => m.filter(e => isLoop(e._1))
    assert(loopsAndDrivers(sizes(4, on)) === loopsAndDrivers(sizes(4, legacy)),
      "one group: nothing to drop")

    // The same answers as the reference evaluator, on both bodies, at ragged and even lengths.
    // `forceMasked` reports one null over a full-set bitmap to reach the masked body, and at
    // length 1 that one null is the whole batch: the kernel marks the input dead and nulls every
    // output, which is right for what it was told. So the forced arm starts at 7; the null
    // pattern covers the masked body at length 1 honestly, with a null the reference also sees.
    val lits = (1 to 16).toArray
    val patterns = Seq(Seq((_: Int) => false), Seq((i: Int) => i % 3 == 0))
    val lengths = Seq(1, 7, 16, 17, 100)
    checkMatrix(ladder(16), 1, lits, lengths, patterns, options = on,
      ctx = "per-group prologue")
    checkMatrix(ladder(16), 1, lits, lengths.filter(_ > 1), patterns, options = on,
      forceMasked = true, ctx = "per-group prologue, masked")
  }

  test("under the byte budget the epilogue is one method per group with its loop method's op " +
      "count, every method fits HugeMethodLimit up the ladder at both widths, and the answers " +
      "hold (VARKA-87, step 4)", PinsDefaults) {
    // VARKA-87.md 3.1 step 1 and 3.3: the single epilogue carried every output's tail and
    // crossed HugeMethodLimit at thirteen make_date outputs, past which the JVM never compiles
    // it. Split by the loop's groups, each epilogue<g> is one lane group of the same outputs as
    // loop<g>, so it carries exactly that method's IntVector count, and the loop methods' counts
    // do not move. The ladder runs at the JVM's own width and at 128 bits, where the two-lane
    // long species makes a partial group of one row possible and a batch of one row is shorter
    // than any group.
    val rungs = Seq(4, 8, 12, 13, 14, 16, 32, 60)
    for (lanes <- Seq(0, 4)) {
      // The recomputing arm, for the reason step 3a's test gives.
      val off = VarkaMatrix.base.withMaterializeChronoPrefix(false)
        .withLanesOverride(lanes).withMethodByteBudget(0)
      val on = off.withMethodByteBudget(VarkaEmitBudget.HUGE_METHOD_LIMIT)
      for (n <- rungs) {
        val roots = VarkaHugeMethodProbe.ladder(n)
        val (bytesOn, bytesOff) = (emitMulti(roots, 1, n, on)._2, emitMulti(roots, 1, n, off)._2)
        val ctx = s"lanes=$lanes outputs=$n"
        val names = VarkaEmitterTestSupport.methodNames(bytesOn).asScala.filter(_ != "<init>")
        for (dense <- Seq(true, false)) {
          val groups = names.count(isLoop(_, dense))
          val epilogues = names.filter(isEpilogue(_, dense))
            .sortBy(VarkaMethodNames.groupOf)
          assert(epilogues === (0 until groups).map(VarkaMethodNames.epilogue(dense, _)),
            s"$ctx: one epilogue per group")
          for (g <- 0 until groups) {
            val loop = VarkaMethodNames.loop(dense, g)
            val epilogue = VarkaMethodNames.epilogue(dense, g)
            assert(laneOps(bytesOn, epilogue) === laneOps(bytesOn, loop),
              s"$ctx: $epilogue is one lane group of $loop's outputs")
            assert(laneOps(bytesOn, loop) === laneOps(bytesOff, loop),
              s"$ctx: the switch moved $loop's op count")
          }
        }
        for (m <- names) {
          val size = VarkaEmitterTestSupport.codeSize(bytesOn, m)
          assert(size <= VarkaEmitBudget.HUGE_METHOD_LIMIT, s"$ctx: $m is $size bytes")
        }
      }
      // The reference evaluator agrees at an even batch, a ragged one and one shorter than any
      // lane group - the last through the null pattern alone, since a forced null over a
      // one-row batch is the whole batch (step 3a).
      val lits = (1 to 16).toArray
      val patterns = Seq(Seq((_: Int) => false), Seq((i: Int) => i % 3 == 0))
      checkMatrix(VarkaHugeMethodProbe.ladder(16), 1, lits, Seq(1, 1024, 1031), patterns,
        options = on, ctx = s"per-group epilogue, lanes=$lanes")
      checkMatrix(VarkaHugeMethodProbe.ladder(16), 1, lits, Seq(1024, 1031), patterns,
        options = on, forceMasked = true, ctx = s"per-group epilogue, masked, lanes=$lanes")
    }
  }

  test("a group whose methods are over the byte budget is split until they fit, and the " +
      "split kernel answers the same (VARKA-87, step 5)", PinsDefaults) {
    // VARKA-87.md 3.1 step 2: weight groups first, bytes decide. Under a budget no
    // make_date group of two fits (a single output's methods read about 1200 bytes, a pair's
    // about 1700, the driver about 1400), the sixteen-output ladder regroups past the weights'
    // three groups until every method reads under the budget - down to single outputs at this
    // one. The regroup is inside emit, so emitting twice is byte-identical, and the shape
    // cache sees one emission like any other.
    val roots = VarkaHugeMethodProbe.ladder(16)
    // The recomputing arm, so the weights alone decide the first grouping: with make_date at 53
    // and the field tails counted (VARKA-254), five rungs fit under the fused ceiling.
    val recompute = VarkaMatrix.base.withMaterializeChronoPrefix(false)
    val atLimit = recompute.withMethodByteBudget(VarkaEmitBudget.HUGE_METHOD_LIMIT)
    val split = recompute.withMethodByteBudget(1500)
    val bytes = emitMulti(roots, 1, 16, split)._2
    val names = VarkaEmitterTestSupport.methodNames(bytes).asScala.filter(_ != "<init>")
    val loops = names.count(isLoop(_, false))
    assert(loops > 3 && names.count(isEpilogue(_, false)) === loops,
      names.sorted.mkString(", "))
    for (m <- names) {
      val size = VarkaEmitterTestSupport.codeSize(bytes, m)
      assert(size <= 1500, s"$m is $size bytes over a budget of 1500 ($loops groups)")
    }
    assert(VarkaEmitterTestSupport.methodNames(emitMulti(roots, 1, 16, atLimit)._2).asScala
      .count(isLoop(_, false)) === 3, "at HugeMethodLimit the weights' three groups stand")
    // Method by method with the class name normalised: each emission carries its own name,
    // and the drivers call their siblings through it.
    def bodies(b: Array[Byte]): Map[String, String] = VarkaEmitterTestSupport.methodBodies(b)
      .asScala.toMap.map { case (m, body) => m -> body.replaceAll("VarkaFusedTest\\d+", "K") }
    assert(bodies(bytes) === bodies(emitMulti(roots, 1, 16, split)._2),
      "the regroup is deterministic")
    val lits = (1 to 16).toArray
    val patterns = Seq(Seq((_: Int) => false), Seq((i: Int) => i % 3 == 0))
    checkMatrix(roots, 1, lits, Seq(1, 1024, 1031), patterns, options = split,
      ctx = "regrouped to single outputs")
  }

  test("a shape still over the byte budget when no split is left declines with a reason that " +
      "names the method, the bytes, the budget and the outputs (VARKA-87, step 5)") {
    // Three shapes at three limits. One make_date output under a budget its own method
    // exceeds: the group is one output and cannot be regrouped, so the decline names it. The
    // whole ladder under that budget: every output is stuck, so every output is named, in
    // order. And a heavy single output at the production limit - a balanced greatest over
    // thirty-two add_months, one group of some twenty-five thousand bytes - is what a real
    // projection can bring: the legacy form emits it into a method HotSpot never compiles,
    // and the budget declines it. A VarkaEmitDeclined is an IllegalArgumentException, so
    // every caller's fallback contract holds.
    val roots = VarkaHugeMethodProbe.ladder(16)
    val tiny = VarkaMatrix.base.withMethodByteBudget(300)
    val one = intercept[VarkaEmitDeclined] { emitMulti(roots.take(1), 1, 1, tiny) }
    assert(one.outputs.asScala === Seq(0), one.getMessage)
    assert(one.getMessage.contains("loopMasked0 is ") && one.getMessage.contains(" bytes") &&
      one.getMessage.contains("budget of 300") && one.getMessage.contains("output [0]"),
      one.getMessage)
    val all = intercept[VarkaEmitDeclined] { emitMulti(roots, 1, 16, tiny) }
    assert(all.outputs.asScala === (0 until 16), all.getMessage)

    def tree(lo: Int, hi: Int): VarkaVectorIR =
      if (lo == hi) new AddMonths(new ColumnRef(0), new LiteralSlot(lo - 1))
      else new Greatest(tree(lo, (lo + hi) / 2), tree((lo + hi) / 2 + 1, hi))
    val heavy = Seq(tree(1, 32))
    val legacy = VarkaEmitterTestSupport.codeSize(
      emitMulti(heavy, 1, 32, VarkaMatrix.base.withMethodByteBudget(0))._2, "loopMasked0")
    assert(legacy > VarkaEmitBudget.HUGE_METHOD_LIMIT, s"the legacy loop method is $legacy bytes")
    val production =
      VarkaMatrix.base.withMethodByteBudget(VarkaEmitBudget.HUGE_METHOD_LIMIT)
    val declined = intercept[VarkaEmitDeclined] { emitMulti(heavy, 1, 32, production) }
    assert(declined.outputs.asScala === Seq(0) &&
      declined.getMessage.contains("HugeMethodLimit"), declined.getMessage)
    assert(declined.isInstanceOf[IllegalArgumentException])
  }

  test("a driver over the byte budget declines naming it and no output, and the class-file " +
      "caps are read from the measurement (VARKA-87, step 5)") {
    // The driver sets up every output and gains a call per group, so no regroup can shrink it
    // (VARKA-87.md 2.7 item 9): under a budget the single-output groups fit but the
    // sixty-output driver does not, the decline names the driver and blames no output. The
    // class-file caps - 65535 bytes of code in one method, 65535 constant pool entries - are
    // out of any shape the IR caps admit, so the reading is pinned on a measurement built by
    // hand rather than claimed covered by a shape.
    val roots = VarkaHugeMethodProbe.ladder(60)
    // The unrolled driver, which grows with the outputs; a driver from a table would fit.
    val budget = VarkaMatrix.base.withMethodByteBudget(2000).withDriverOutputTable(false)
    val driver = intercept[VarkaEmitDeclined] { emitMulti(roots, 1, 60, budget) }
    assert(driver.outputs.isEmpty && driver.getMessage.startsWith("runDense is ") &&
      !driver.getMessage.contains("loop"), driver.getMessage)

    def measured(code: (String, Int)*): VarkaEmittedClass = {
      val lengths = new java.util.LinkedHashMap[String, Integer]()
      code.foreach { case (m, n) => lengths.put(m, n) }
      val slots = new java.util.LinkedHashMap[String, Integer]()
      code.foreach { case (m, _) => slots.put(m, 8) }
      new VarkaEmittedClass(lengths, slots, 300, new java.util.LinkedHashMap[String, Integer]())
    }
    val cap = VarkaEmitBudget.overLimits(measured("run" -> 38, "epilogueMasked" -> 70000)).asScala
    assert(cap === Seq("epilogueMasked is 70000 bytes, over the class-file cap of 65535: the " +
      "class cannot be built"))
    val pool = new VarkaEmittedClass(new java.util.LinkedHashMap[String, Integer](),
      new java.util.LinkedHashMap[String, Integer](), 70000,
      new java.util.LinkedHashMap[String, Integer]())
    assert(VarkaEmitBudget.overLimits(pool).asScala ===
      Seq("the constant pool has 70000 entries, over the cap of 65535"))
    assert(VarkaMethodNames.groupOf("loopMasked12") === 12 &&
      VarkaMethodNames.groupOf("epilogueDense0") === 0 &&
      VarkaMethodNames.groupOf("epilogueMasked") === -1 && VarkaMethodNames.groupOf("run") === -1)
  }

  test("a hundred four-op outputs fuse in one kernel under the byte budget, every method fits, " +
      "and the answers hold (VARKA-190)") {
    // VARKA-190.md: the op cap admitted fifteen of these; the byte budget bounds every
    // method, so all hundred fuse, and the driver - the one method that grows with the
    // outputs - is the only one near the limit. The reference form keeps the op cap.
    def entry(k: Int): VarkaVectorIR = {
      val col = new ColumnRef(0)
      new Greatest(new Greatest(new AddMonths(col, new LiteralSlot(k)),
        new AddDays(col, new LiteralSlot(k))), new LastDay(col))
    }
    val roots = (0 until 100).map(entry)
    val bytes = emitMulti(roots, 1, 100)._2
    for (m <- VarkaEmitterTestSupport.methodNames(bytes).asScala if m != "<init>") {
      val size = VarkaEmitterTestSupport.codeSize(bytes, m)
      assert(size <= VarkaEmitBudget.HUGE_METHOD_LIMIT, s"$m is $size bytes")
    }
    intercept[IllegalArgumentException] {
      emitMulti(roots, 1, 100, VarkaMatrix.base.withMethodByteBudget(0))
    }
    val lits = (1 to 100).toArray
    val patterns = Seq(Seq((_: Int) => false), Seq((i: Int) => i % 3 == 0))
    checkMatrix(roots, 1, lits, Seq(1, 1031), patterns, ctx = "a hundred wide outputs")
  }

  /**
   * The night fuzz run's family (VARKA-219.md 1): make_date nested so that each level's
   * three fields read a copy of the level below, built fresh per occurrence as the fuzzer builds
   * them, ANSI below a NULL-mode root so that the kernel has masked methods only, as the failing
   * trees had. Each level triples the copies once the sharing options are off.
   */
  private def nestedMakeDates(depth: Int, top: Int): VarkaVectorIR = {
    if (depth == 0) {
      new ColumnRef(0)
    } else {
      def below = nestedMakeDates(depth - 1, top)
      new MakeDate(new Year(below), new Month(below), new DayOfMonth(below), depth != top)
    }
  }

  /** The base's `unshared` turns the prefix sharing off; with CSE off too, every copy emits. */
  private val perCopy = unshared.withCse(false)

  test("a method the class-file format cannot hold declines like a method over the budget, " +
      "budget or not, naming the method, the bytes and the cap (VARKA-219)", PinsDefaults) {
    // Depth four builds a loop method under the cap; depth five builds one the Class-File API
    // refuses while the class is assembled, before the byte budget can measure it. The emitter
    // reads the refusal as the measurement, so the shape declines exactly as a method over the
    // budget does, under the production budget and under none, since the cap is the JVM's.
    // Under the budget the refused method is the loop method - the first one assembled - whose
    // group is the one output, so the decline names it; without a budget the legacy form's
    // single epilogue, one method over every output and assembled before the loops, is refused
    // first, and the decline is class-wide and names no output, as a driver's is. Before task
    // 219 both were the JDK's IllegalArgumentException, which no caller could tell from a bug,
    // and the compiler read as a shape that fits.
    val four = emitMulti(Seq(nestedMakeDates(4, 4)), 1, 0, perCopy.withMethodByteBudget(0))
    val under = VarkaEmitterTestSupport.codeSize(four._2, "loopMasked0")
    assert(under > VarkaEmitBudget.HUGE_METHOD_LIMIT && under <= VarkaEmitBudget.METHOD_CODE_CAP,
      s"depth four is $under bytes")
    val Loop = ("loopMasked0 is (\\d+) bytes, over the class-file cap of 65535: the class " +
      "cannot be built; output \\[0\\] cannot be regrouped smaller").r
    val Epilogue = ("epilogueMasked is (\\d+) bytes, over the class-file cap of 65535: the class " +
      "cannot be built").r
    Seq(VarkaEmitBudget.HUGE_METHOD_LIMIT, 0).foreach { budget =>
      val declined = intercept[VarkaEmitDeclined] {
        emitMulti(Seq(nestedMakeDates(5, 5)), 1, 0, perCopy.withMethodByteBudget(budget))
      }
      val bytes = (budget, declined.getMessage) match {
        case (VarkaEmitBudget.HUGE_METHOD_LIMIT, Loop(n)) =>
          assert(declined.outputs.asScala === Seq(0), declined.getMessage)
          n.toInt
        case (0, Epilogue(n)) =>
          assert(declined.outputs.isEmpty, declined.getMessage)
          n.toInt
        case (_, other) => fail(s"budget $budget: $other")
      }
      assert(bytes > VarkaEmitBudget.METHOD_CODE_CAP, declined.getMessage)
    }
  }

  test("a refused method regroups before it declines: a group the class-file format cannot " +
      "hold in one method builds once split (VARKA-219)", PinsDefaults) {
    // Four depth-three trees of the family, each under the cap alone, in one group by a group
    // budget past their weight: their one loop method is refused, the group is split, and the
    // class builds with two loop methods each under the cap. A fix that declined on the refusal
    // without regrouping would fail here, as would reading the JDK's exception as a fit. The
    // byte budget is the cap itself, so that the form is the per-group one - the legacy form's
    // single epilogue would be refused too, and no regroup shrinks it - and the split is the
    // refusal's alone: under the production budget the halves would decline on it as any
    // method over 8000 bytes does.
    val roots = Seq.fill(4)(nestedMakeDates(3, 3))
    val built = emitMulti(roots, 1, 0, perCopy.withGroupBudget(4000).withFusedCeiling(4000)
      .withMethodByteBudget(VarkaEmitBudget.METHOD_CODE_CAP))
    val loops = methodNames(built).filter(isLoop(_, false)).sorted
    assert(loops === Seq("loopMasked0", "loopMasked1"), loops)
    val sizes = loops.map(VarkaEmitterTestSupport.codeSize(built._2, _))
    info(s"the split loop methods: ${sizes.mkString(" and ")} bytes")
    assert(sizes.forall(_ <= VarkaEmitBudget.METHOD_CODE_CAP), sizes)
    assert(sizes.sum > VarkaEmitBudget.METHOD_CODE_CAP, s"together only ${sizes.sum} bytes")
  }

  test("the refusals the emitter reads are the JDK's own, in the JDK's words (VARKA-219)") {
    // The emitter depends on two messages the Class-File API is not bound to keep. Each is
    // produced here by the API itself, on a class built for the purpose, and read back: a JDK
    // that changes the words fails this test at once, with the new words in the report, instead
    // of leaving a refusal to escape as an IllegalArgumentException until a fuzz run finds it.
    // The cap is inclusive - 65535 bytes of code build - and a length within it, or a message
    // that is not a refusal, is left alone.
    val method = VarkaEmitterTestSupport.refusalOfMethod(65536)
    assert(method != null, "a 65536-byte method built")
    val read = VarkaEmittedClass.refused(method)
    assert(read.isPresent, method.getMessage)
    assert(read.get.codeLength.asScala === Map("m" -> 65536) && read.get.constantPoolCount === 0,
      method.getMessage)
    assert(VarkaEmitterTestSupport.refusalOfMethod(65535) == null, "a 65535-byte method refused")
    assert(!VarkaEmittedClass.refusedConstantPool(method), method.getMessage)
    val pool = VarkaEmitterTestSupport.refusalOfConstantPool(70000)
    assert(pool != null, "a class of 70000 names built")
    assert(VarkaEmittedClass.refusedConstantPool(pool), pool.getMessage)
    assert(VarkaEmittedClass.refused(pool).isEmpty, pool.getMessage)
    // The pool's other refusal, thrown when the pool is written with entries no method
    // referenced, which no class built here can produce: pinned on the JDK's words.
    val tooLarge = new IllegalArgumentException("Constant pool is too large 70000")
    assert(VarkaEmittedClass.refusedConstantPool(tooLarge))
    assert(!VarkaEmittedClass.refusedConstantPool(
      new IllegalArgumentException("Constant pool is too large 300")))
    val within =
      new IllegalArgumentException("Code length 100 is outside the allowed range in m()void")
    assert(VarkaEmittedClass.refused(within).isEmpty &&
      !VarkaEmittedClass.refusedConstantPool(within))
    val unrelated = new IllegalArgumentException("no output chains to emit")
    assert(VarkaEmittedClass.refused(unrelated).isEmpty)
  }

  test("a prefix two loop-method groups decompose is materialized, and no other", PinsDefaults) {
    // VARKA-198: under `materializeChronoPrefix` the first group to decompose a date computes
    // its prefix into the caller's scratch, and the later groups load it. Read off the class -
    // the scratch it asks for per row, six int vectors per date the groups share - and off the
    // loop methods' IntVector call sites, since a consumer drops the decomposition's
    // thirty-eight and the date's load for five or six loads.
    val on = VarkaMatrix.base.withMaterializeChronoPrefix(true)
    val off = VarkaMatrix.base.withMaterializeChronoPrefix(false)
    // Every output its own group, so a producer and its consumers are one output apart and
    // their methods differ by the prefix and their tails alone.
    val split = on.withGroupBudget(1).withFusedCeiling(1)
    val col = new ColumnRef(0)
    val region = 6 * 4
    def emitted(roots: Seq[VarkaVectorIR], inputs: Int, lits: Int,
        options: VarkaEmitOptions): (Array[Byte], Int) = {
      val named = emitMulti(roots, inputs, lits, options)
      val (kernel, loader) = load(named)
      try {
        (named._2, kernel.scratchBytesPerRow())
      } finally {
        loader.release()
      }
    }
    def sites(bytes: Array[Byte], method: String): Int =
      VarkaEmitterTestSupport.invocationCount(bytes, method, "jdk.incubator.vector.IntVector")
    def consumersLighter(bytes: Array[Byte], consumers: Range): Unit = {
      for (g <- consumers; dense <- Seq(true, false)) {
        val (loop, producer) = (VarkaMethodNames.loop(dense, g), VarkaMethodNames.loop(dense, 0))
        assert(sites(bytes, loop) <= sites(bytes, producer) - 25,
          s"$loop: ${sites(bytes, loop)} IntVector call sites against the producer's " +
            s"${sites(bytes, producer)}")
      }
    }
    def ladder(n: Int): Seq[VarkaVectorIR] = (0 until n).map { k =>
      new MakeDate(new Year(col), new Month(col), new LiteralSlot(k), true)
    }
    // One group: nothing crosses and nothing is materialized, whatever the option says.
    assert(emitted(Seq(new Year(col), new Month(col)), 1, 0, on)._2 === 0)
    // Off, no kernel asks for scratch.
    assert(emitted(ladder(60), 1, 60, off)._2 === 0)
    // Sixty make_date at the default grouping: one date, so one region; and no more groups
    // than before, since the consumers weigh their loads rather than a prefix.
    val (sixty, sixtyScratch) = emitted(ladder(60), 1, 60, on)
    assert(sixtyScratch === region)
    val loopsOn = VarkaEmitterTestSupport.methodNames(sixty).asScala
      .count(isLoop(_, true))
    val loopsOff = methodNames(emitMulti(ladder(60), 1, 60, off)).count(isLoop(_, true))
    assert(loopsOn <= loopsOff, s"$loopsOn groups with the option on, $loopsOff off")
    // year(d), year(d2), month(d) in three groups: d's prefix crosses from group 0 to group 2
    // and is materialized; d2's is group 1's alone and is not.
    val (three, threeScratch) =
      emitted(Seq(new Year(col), new Year(new ColumnRef(1)), new Month(col)), 2, 0, split)
    assert(threeScratch === region)
    assert(sites(three, "loopDense2") <= sites(three, "loopDense0") - 25)
    assert(sites(three, "loopDense1") >= sites(three, "loopDense0") - 8,
      "the group over the other date still decomposes it")
    // The four fields one per group: three consumers, each with the loads for the prefix.
    val (fields, fieldsScratch) = emitted(
      Seq(new Year(col), new Month(col), new DayOfMonth(col), new Quarter(col)), 1, 0, split)
    assert(fieldsScratch === region)
    consumersLighter(fields, 1 to 3)
    // A computed date: the consumer emits neither the decomposition nor the date_add.
    val shifted = new AddDays(col, new LiteralSlot(0))
    val (computed, computedScratch) =
      emitted(Seq(new Year(shifted), new Month(shifted)), 1, 1, split)
    assert(computedScratch === region)
    consumersLighter(computed, 1 to 1)
    // A date whose validity word is owned under it - two columns' arithmetic, bare or under the
    // guard the compiler wraps it in - is still visited by the masked consumer for that word,
    // and its vector dropped; the dense consumer skips it entirely.
    for (twoColumns <- Seq[VarkaVectorIR](new AddDays(col, new ColumnRef(1)),
        new GuardedDay(new AddDays(col, new ColumnRef(1))))) {
      val (ownWord, ownWordScratch) =
        emitted(Seq(new Year(twoColumns), new Month(twoColumns)), 2, 0, split)
      assert(ownWordScratch === region)
      consumersLighter(ownWord, 1 to 1)
    }
  }

  test("with the prefix materialized by default, no corpus shape takes more loop-method groups") {
    // Prediction 5 of VARKA-198.md 8.7 over the fuzzer's own shapes: a consumer weighs six
    // loads where a prefix weighed thirty-one, so a grouping can only tighten. Read as the
    // count of loop methods per shape, on against off, over a prefix of the corpus's sequence
    // (VarkaIrGrammar's draw and seed, as VarkaEmittedBytesSuite reads them); a shape either
    // arm declines is left out, since it has no grouping to count.
    val on = VarkaMatrix.base
    val off = on.withMaterializeChronoPrefix(false)
    def loops(drawn: VarkaIrGrammar.Drawn, options: VarkaEmitOptions): Option[Int] = {
      try {
        val names = methodNames(emitMulti(drawn.roots.asScala.toSeq, drawn.numInputs,
          drawn.numLiterals, options))
        Some(math.max(names.count(isLoop(_, true)),
          names.count(isLoop(_, false))))
      } catch {
        case _: VarkaEmitDeclined | _: IllegalArgumentException => None
      }
    }
    var counted = 0
    var fewer = 0
    for (k <- 0 until 400) {
      val drawn = VarkaIrGrammar.drawShape(VarkaIrGrammar.shapeRandom(VarkaIrGrammar.FUZZ_SEED, k))
      (loops(drawn, on), loops(drawn, off)) match {
        case (Some(a), Some(b)) =>
          counted += 1
          assert(a <= b, s"shape $k takes $a loop-method groups with the prefix materialized " +
            s"and $b without: ${drawn.roots}")
          if (a < b) fewer += 1
        case _ =>
      }
    }
    assert(counted >= 200, s"only $counted of 400 shapes emitted under both arms")
    logInfo(s"$fewer of $counted corpus shapes take fewer groups with the prefix materialized")
  }

  /** A group method's vector call sites, by name: every loop and epilogue method of a group. */
  private def groupSites(bytes: Array[Byte]): Map[String, Int] =
    VarkaEmittedClass.measure(bytes).vectorCallSites.asScala
      .collect { case (m, n) if VarkaMethodNames.groupOf(m) >= 0 => m -> n.toInt }.toMap

  /** The dense loop methods' call sites, in group order: the counts the plan's tables pin. */
  private def loopSites(bytes: Array[Byte]): Seq[(String, Int)] =
    groupSites(bytes).toSeq.filter(e => isLoop(e._1, true)).sortBy(_._1)

  /** Method bodies with the class name normalised, since each emission carries its own. */
  private def bodies(b: Array[Byte]): Map[String, String] = VarkaEmitterTestSupport.methodBodies(b)
    .asScala.toMap.map { case (m, body) => m -> body.replaceAll("VarkaFusedTest\\d+", "K") }

  /** `n` cheap tails `year(d) + k` over one date: the census's shape. */
  private def tails(n: Int): Seq[VarkaVectorIR] = (1 to n).map { k =>
    new IntArith(IntOp.ADD, Overflow.WRAP, new Year(new ColumnRef(0)), new LiteralSlot(k - 1))
  }

  test("a group whose loop or epilogue is over the call-site budget is split while it holds " +
      "more outputs than a heavy group, and every narrower group stands (VARKA-209)",
      PinsDefaults) {
    // VARKA-209.md 10.1: C1 compiles a loop method of 93 vector call sites and refuses one
    // of 99, and past its refusal the method runs interpreted until C2 compiles it. Twenty
    // cheap tails on their shared prefix are 93 sites and twenty-two are 99. The counts are
    // pinned exactly: they are the register the budget's value was read against, so a
    // lowering change that moves them fails here rather than moving the boundary unseen.
    // The split this test pins is the measurement's: the prediction (with the plan's margins,
    // VARKA-236) would close the group before the build, so both are off here.
    val measured = VarkaMatrix.base.withPredictGrouping(false).withPlanSize(false)
    val budget = VarkaEmitBudget.CALL_SITE_BUDGET
    val off = measured.withCallSiteBudget(0)
    assert(budget === 93 && VarkaEmitBudget.HEAVY_GROUP_OUTPUTS === 6)
    assert(loopSites(emitMulti(tails(20), 1, 20, measured)._2) === Seq("loopDense0" -> 93),
      "twenty tails are one group at the budget")
    assert(loopSites(emitMulti(tails(22), 1, 22, off)._2) === Seq("loopDense0" -> 99),
      "with the budget off, twenty-two tails are one group past C1")
    // Split at the middle: the first group computes the prefix and stores it for the second
    // (VARKA-198), the second loads it in place of the decomposition.
    val split = emitMulti(tails(22), 1, 22, measured)._2
    // The second group reloads only the prefix vectors its tails read (VARKA-239.md 9.4).
    assert(loopSites(split) === Seq("loopDense0" -> 71, "loopDense1" -> 40), loopSites(split))
    // Forty-eight tails: one group of 177 halves to 24 and 24; the first, with its stores, is
    // still over and halves again; the second loads the prefix and fits.
    val wide = groupSites(emitMulti(tails(48), 1, 48, measured)._2)
    assert(wide.count(e => isLoop(e._1, true)) === 3 && wide.values.forall(_ <= budget),
      wide)
    // The budget reads the epilogues too, since an epilogue C1 refuses reaches C2 only by
    // invocation count. On these shapes each group's epilogue carries its loop's count, so
    // reading both moves no split the loops alone decide.
    for (b <- Seq(split, emitMulti(tails(22), 1, 22, off)._2,
        emitMulti(VarkaHugeMethodProbe.ladder(1), 1, 1, measured)._2)) {
      val g = groupSites(b)
      for ((m, n) <- g if isLoop(m)) {
        val epilogue =
          VarkaMethodNames.epilogue(isLoop(m, true), VarkaMethodNames.groupOf(m))
        assert(g(epilogue) === n, s"$epilogue carries ${g(epilogue)} sites against $m's $n")
      }
    }
    // A split on call sites is byte-identical from one emission to the next, as a split on
    // bytes is, since the shape cache treats either as one emission; and the answers hold.
    assert(bodies(split) === bodies(emitMulti(tails(22), 1, 22, measured)._2))
    val lits = (1 to 22).toArray
    val patterns = Seq(Seq((_: Int) => false), Seq((i: Int) => i % 3 == 0))
    checkMatrix(tails(22), 1, lits, Seq(1, 1024, 1031), patterns, ctx = "split on call sites")
    // The heavy groups. One make_date output with its prefix is at the budget alone, so a
    // group of two is over it and, at two outputs, stands: no split brings it under C1, and
    // one output a method costs a call and the prefix's loads per method per batch for good
    // (VarkaSharedPrefixBenchmark's sixty-group arms). The ladder of twelve, in groups of four
    // and five, emits byte for byte what it emits with the budget off. With the exemption off
    // the pair splits into one output a method: the producer over the budget by the six
    // stores of the prefix it materializes, the consumer under it by the loads. And a greatest
    // over four add_months is past the budget alone and emits regardless, where a method over
    // the byte budget would decline: this budget bounds a delay before C2, not whether C2
    // compiles at all.
    val ladder = VarkaHugeMethodProbe.ladder _
    assert(loopSites(emitMulti(ladder(1), 1, 1, measured)._2) === Seq("loopDense0" -> 93))
    assert(loopSites(emitMulti(ladder(2), 1, 2, measured)._2) === Seq("loopDense0" -> 148))
    assert(bodies(emitMulti(ladder(12), 1, 12, measured)._2) ===
      bodies(emitMulti(ladder(12), 1, 12, off)._2), "the ladder is left as it was")
    val pair = loopSites(emitMulti(ladder(2), 1, 2,
      measured.withHeavyGroupOutputs(0))._2)
    // The consumer reloads only what it reads (VARKA-239).
    assert(pair === Seq("loopDense0" -> (93 + Analysis.SCRATCH_VECTORS), "loopDense1" -> 66),
      pair)
    def tree(lo: Int, hi: Int): VarkaVectorIR =
      if (lo == hi) new AddMonths(new ColumnRef(0), new LiteralSlot(lo - 1))
      else new Greatest(tree(lo, (lo + hi) / 2), tree((lo + hi) / 2 + 1, hi))
    val heavy = loopSites(emitMulti(Seq(tree(1, 4)), 1, 4, measured)._2)
    assert(heavy.size === 1 && heavy.head._2 > budget, heavy)
    // Under a budget of one with no heavy groups every group is a single output, nothing
    // declines, and the answers hold; and the legacy form has no measurement, so the budget
    // does not apply to it.
    val one = measured.withCallSiteBudget(1).withHeavyGroupOutputs(0)
    assert(loopSites(emitMulti(tails(22), 1, 22, one)._2).size === 22)
    checkMatrix(tails(22), 1, lits, Seq(1, 1024, 1031), patterns, options = one,
      ctx = "one output a group")
    assert(loopSites(emitMulti(tails(22), 1, 22,
      measured.withMethodByteBudget(0))._2) === Seq("loopDense0" -> 99))
  }

  test("a class the call-site splits would make decline is built again without them, so the " +
      "budget never costs a kernel (VARKA-209)", PinsDefaults) {
    // Each split gives the driver a call more in each of its forms, so the splits can push the
    // driver past the byte budget where the grouping without them fits. A byte budget between
    // the one-group form's widest method and the one-output-a-group driver forces the case on
    // the census's shape: with the budget off the shape emits in one group; with it splitting
    // every group, the class would decline on its driver, and the emitter builds it again
    // without the budget instead - the budget-off emission, byte for byte.
    // Read on the unrolled driver, whose per-output work puts it past the one-group form's widest
    // method; a driver from a table is its calls alone.
    val unrolled = VarkaMatrix.base.withDriverOutputTable(false)
      .withPredictGrouping(false).withPlanSize(false)
    val oneGroup = VarkaEmittedClass.measure(
      emitMulti(tails(22), 1, 22, unrolled.withCallSiteBudget(0))._2)
    val widest: Int = oneGroup.largestMethod().getValue
    val everyGroup = unrolled.withCallSiteBudget(1).withHeavyGroupOutputs(0)
    val split = VarkaEmittedClass.measure(emitMulti(tails(22), 1, 22, everyGroup)._2)
    val driver: Int = math.max(split.codeLength.get("runDense"), split.codeLength.get("runMasked"))
    assert(driver > widest, s"the one-output-a-group driver is $driver bytes and the one-group " +
      s"form's widest method $widest: no byte budget separates them")
    val reference =
      emitMulti(tails(22), 1, 22, unrolled.withCallSiteBudget(0)
        .withMethodByteBudget(widest))._2
    val atLimit = everyGroup.withMethodByteBudget(widest)
    val built = emitMulti(tails(22), 1, 22, atLimit)._2
    assert(bodies(built) === bodies(reference), "the class is the budget-off emission")
    val lits = (1 to 22).toArray
    val patterns = Seq(Seq((_: Int) => false), Seq((i: Int) => i % 3 == 0))
    checkMatrix(tails(22), 1, lits, Seq(1, 1024, 1031), patterns, options = atLimit,
      ctx = "built again without the call-site budget")
    // A decline the budget-off emitter makes is still made, naming the same outputs. Under this
    // byte budget only the group that computes the shared prefix is stuck: the others load it,
    // and read no column, so their methods fit (VARKA-234.md 9).
    val tiny = everyGroup.withMethodByteBudget(300)
    val on = intercept[VarkaEmitDeclined] { emitMulti(tails(22), 1, 22, tiny) }
    val offDecline = intercept[VarkaEmitDeclined] {
      emitMulti(tails(22), 1, 22, tiny.withCallSiteBudget(0))
    }
    assert(on.outputs.asScala === offDecline.outputs.asScala, on.getMessage)
    assert(on.outputs.asScala === Seq(0), on.getMessage)
  }

  test("on the long lane a wide group over the call-site budget is split too, and answers the " +
      "same (VARKA-209)", PinsDefaults) {
    // The budget reads the vector classes whatever the lane, and the split is by outputs, so
    // the long lane takes the same path; nothing materializes there, so each half recomputes
    // the shared node. Forty `t / 3600000000000 + k` outputs share the division by whole-node
    // reuse and fuse in one group past the budget with it off. Answers at two and eight lanes,
    // over lengths that leave a remainder for the epilogue.
    val col = new ColumnRef(0, LaneType.LONG)
    val hours = new ConstDivide(col, 3_600_000_000_000L, ConstDivide.EXACT_DIVIDEND_BOUND)
    val roots: Seq[VarkaVectorIR] = (0 until 40).map { k =>
      new IntArith(IntOp.ADD, Overflow.WRAP, hours, new LiteralSlot(k, LaneType.LONG))
    }
    val budget = VarkaEmitBudget.CALL_SITE_BUDGET
    val whole = groupSites(emitMulti(roots, 1, 40,
      VarkaMatrix.base.withCallSiteBudget(0))._2)
    assert(whole.count(e => isLoop(e._1, true)) === 1 && whole.values.max > budget, whole)
    val split = groupSites(emitMulti(roots, 1, 40)._2)
    assert(split.count(e => isLoop(e._1, true)) > 1 && split.values.forall(_ <= budget),
      split)
    val lits = (0 until 40).map(k => k * 1_000_003L - 17L).toArray
    val bound = ConstDivide.EXACT_DIVIDEND_BOUND - 1
    val data = (_: Int, i: Int) => ((i * 7_919_000_003L) % bound) * (if (i % 2 == 0) 1 else -1)
    for (lanes <- Seq(2, 8)) {
      checkLongMatrix(roots, 1, lits, Seq(1, 7, 17, 64, 129), combos(1), data,
        "long lane split on call sites", Some(lanes))
    }
  }

  test("the call-site budget regroups only the corpus shapes with a wide group method over it, " +
      "and leaves every other shape's bytes unchanged, at both lanes (VARKA-209)", PinsDefaults) {
    // The budget's rule, which is what this pins: the prediction bounds groups by default
    // (VARKA-254), and the budget binds where it cannot and under groupBudgetUnderPrediction.
    // Prediction 2 of VARKA-209.md 6.1, read as bytes rather than time: a shape whose group
    // methods are all under the budget with it off emits byte for byte the same with it on,
    // since the budget only ever adds a forced start once a method measures over it - and so
    // does a shape whose methods over the budget are heavy groups, of at most
    // HEAVY_GROUP_OUTPUTS outputs. A shape with a wider method over the budget takes more
    // groups, and every method it still has over the budget is a heavy group's. A method's
    // outputs are read as its stores, one `intoMemorySegment` per value output at either lane
    // plus the six of a prefix it materializes. Over the fuzzer's own shapes at both lanes,
    // as the VARKA-198 test above and the bytes oracle read them.
    val on = VarkaMatrix.base.withGroupBudgetUnderPrediction(true)
    val off = on.withCallSiteBudget(0)
    val budget = on.callSiteBudget()
    val mostStores = VarkaEmitBudget.HEAVY_GROUP_OUTPUTS + Analysis.SCRATCH_VECTORS
    def stores(b: Array[Byte], m: String): Int =
      Seq("IntVector", "LongVector").map("jdk.incubator.vector." + _).map { owner =>
        VarkaEmitterTestSupport.invocationCount(b, m, owner) -
          VarkaEmitterTestSupport.invocationCount(b, m, owner, Seq("intoMemorySegment").asJava)
      }.sum
    def emitted(roots: Seq[VarkaVectorIR], inputs: Int, lits: Int,
        options: VarkaEmitOptions): Option[Array[Byte]] = {
      try {
        Some(emitMulti(roots, inputs, lits, options)._2)
      } catch {
        case _: VarkaEmitDeclined | _: IllegalArgumentException => None
      }
    }
    val shapes = (0 until 400).map { k =>
      val d = VarkaIrGrammar.drawShape(VarkaIrGrammar.shapeRandom(VarkaIrGrammar.FUZZ_SEED, k))
      ("int", k, d.roots.asScala.toSeq, d.numInputs, d.numLiterals)
    } ++ (0 until 400).map { k =>
      val d = VarkaIrGrammar.drawLongShape(
        VarkaIrGrammar.shapeRandom(VarkaIrGrammar.LONG_FUZZ_SEED, k))
      ("long", k, d.roots.asScala.toSeq, d.numInputs, d.numLiterals)
    }
    val counted = scala.collection.mutable.Map("int" -> 0, "long" -> 0)
    var regrouped = 0
    var heavy = 0
    for ((lane, k, roots, inputs, lits) <- shapes) {
      emitted(roots, inputs, lits, off).foreach { offBytes =>
        val where = s"$lane shape $k"
        val onBytes = emitted(roots, inputs, lits, on).getOrElse(
          fail(s"$where emits with the budget off and declines with it on: $roots"))
        counted(lane) += 1
        val offSites = groupSites(offBytes)
        val wideOver =
          offSites.filter { case (m, n) => n > budget && stores(offBytes, m) > mostStores }
        if (wideOver.isEmpty) {
          if (offSites.values.max > budget) heavy += 1
          assert(bodies(onBytes) === bodies(offBytes),
            s"$where has no wide method over the budget and still changed: $roots")
        } else {
          regrouped += 1
          val onSites = groupSites(onBytes)
          assert(onSites.size > offSites.size, s"$where has a wide method of " +
            s"${wideOver.values.max} sites and did not regroup: $roots")
          onSites.filter(_._2 > budget).foreach { case (m, sites) =>
            assert(stores(onBytes, m) <= mostStores, s"$where: $m carries $sites sites over " +
              s"${stores(onBytes, m)} stores, a wide group the budget left: $roots")
          }
        }
      }
    }
    assert(counted("int") >= 200 && counted("long") >= 200, s"emitted of 400 each: $counted")
    logInfo(s"$regrouped of ${counted.values.sum} corpus shapes regroup under the call-site " +
      s"budget, and $heavy more have a heavy group over it")
  }
}
