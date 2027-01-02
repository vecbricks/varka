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

package org.apache.spark.sql.catalyst.expressions.codegen.varka;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.Analysis.ArmStep;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.*;

import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.BoolOutput;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Least;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.AddMonths;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.DayOfMonth;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.DayOfYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.LastDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.MakeDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Month;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Quarter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDateDynamic;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.WeekOfYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Year;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolCompare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolNullSafeEq;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondIf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CrossLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.InRanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.NullSafeEqual;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ReinterpretLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.AddDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DateDiff;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DayOfWeek;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DayOfWeekIso;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.GuardedDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.NextDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.SubDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.ThursdayOf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.WeekDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.InterleaveDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WidenDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.BoundedDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ClockField;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.FloatRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitCount;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalWord;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.Fma;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.TableLookup;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.CanonicalFloat;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToIntegral;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToScale;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Truth;

/**
 * The walk over one output's DAG: {@link #emitValue} leaves a node's vector on the operand
 * stack and its validity word in the slot the planner gave it, {@link #emitCond} leaves a
 * condition's known-true and known-false words.
 *
 * <p>{@code emitValue} is the dispatch over the IR. The leaves, the day and int arithmetic
 * with its overflow masks, the null-skipping picks, the range guards and the {@code IfElse}
 * blend are lowered here; the calendar family goes to {@link VarkaChronoLowering} and the
 * constant divisions to {@link VarkaDivisionLowering}, which call back in for their children.
 * A node used more than once is emitted once and reloaded from its CSE slot. Also here, because
 * every consumer goes through them: {@link #line}, which attributes the next instructions to
 * the node for the telemetry, and {@link #loadWord} and {@link #storeWord}, the one path a
 * validity word is read or written through, which is what lets the body check its word
 * invariant at the end.
 */
final class VarkaVectorWalk {

  private VarkaVectorWalk() {
  }

  /**
   * Attributes the instructions emitted next to the node's own line of the notional source
   * file - its 1-based topological index. Called immediately before each node's
   * defining instruction, so a stack trace through the generated loop names the IR node that
   * threw rather than only the method; {@link VarkaDebugInfo} carries the decoding key.
   */
  static void line(CodeBuilder cb, Analysis analysis, VarkaVectorIR node) {
    Integer number = analysis.lineNumbers.get(node);
    if (number != null) {
      cb.lineNumber(number);
    }
  }

  /** The word-reference value meaning "constant all-true": a literal-only subtree has no nulls. */
  static final int WORD_ALL_TRUE = -1;

  /**
   * The word-reference value meaning "this word is dead in this body": no consumer
   * left in the method reads it, so it is neither allocated nor computed. Only an own word
   * takes this value - an input's word keeps its slot for parity with the dense body's layout
   * and is marked dead in {@link Slots#deadRefs} instead. {@code loadWord} refuses both.
   */
  static final int WORD_DEAD = -2;

  /**
   * Pushes a validity word: a long local, or the all-true constant. The one call every consumer
   * of a word goes through, which is what makes {@link Slots#wordUses} a complete count.
   */
  static void loadWord(CodeBuilder cb, Slots s, int ref) {
    if (ref == WORD_ALL_TRUE) {
      cb.loadConstant(-1L);
    } else if (ref == WORD_DEAD || s.deadRefs.contains(ref)) {
      throw VarkaErrors.illegalState("a word the liveness pass declared dead is loaded: slot "
          + ref + " - a consumer the inventory in liveWords does not list");
    } else {
      cb.lload(ref);
      s.wordUses.merge(ref, 1, Integer::sum);
    }
  }

  /** Stores the word on the stack into its slot, recording the definition. */
  static void storeWord(CodeBuilder cb, Slots s, int ref) {
    cb.lstore(ref);
    s.wordDefs.add(ref);
  }

  /**
   * Post-order walk leaving the node's {@code IntVector} on the operand stack. A node used
   * more than once is computed at its first (textual) use, duplicated into its local, and
   * later uses load the local - across outputs too, since the loop body is one straight line.
   * In the masked body the node's validity word is stored as a side effect of the first visit.
   */
  static void emitValue(CodeBuilder cb, VarkaVectorIR node, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    Integer shared = s.sharedSlot.get(node);
    if (shared != null && computed.contains(node)) {
      analysis.reach(VarkaEmitMechanism.SHARED_LOCAL);
      cb.aload(shared);
      return;
    }
    // Under CSE a node visited twice has a shared slot, decided by the body's use count
    // (Slots.bodyUses). A second visit without one means the count ran low, and the walk would
    // quietly emit the node's subtree again; that is a planning error, refused here, as the
    // word check refuses a word the liveness pass got wrong. A literal, a word constant and the
    // null of a lane are never shared (Slots), and are emitted again at each use; nor is a
    // decimal word, whose later visits read its parked local (emitDecimalWord).
    if (shared == null && analysis.options.cse() && !(node instanceof LiteralSlot)
        && !(node instanceof VarkaLeafNodes.WordConst)
        && !(node instanceof VarkaLeafNodes.NullValue) && !(node instanceof DecimalWord)
        && !s.emittedUnshared.add(node)) {
      throw VarkaErrors.illegalState("the body visits " + VarkaVectorIR.canonicalBrief(node)
          + " twice without a shared slot: its use count (Slots.bodyUses) is too low");
    }
    // The lane this node's instructions name: the emission's own in a single-lane kernel, the
    // node's in one that converts between lanes (Analysis.laneOf).
    Lane lane = analysis.laneOf(node);
    switch (node) {
      case ColumnRef c -> {
        line(cb, analysis, node);
        // The lane the column is stored at, which is not the lane its value is computed in for
        // an int column of a long-driven kernel (low half) or a narrow column of an int-driven
        // one (widening load). Under NATIVE the two agree and the plain load below runs.
        Lane stored = analysis.inputLane(c.ordinal());
        if (stored.isNarrow() && stored != lane) {
          emitNarrowLoad(cb, c, stored, analysis, s);
          break;
        }
        if (!analysis.sameCount(lane)) {
          emitLowHalfLoad(cb, c, lane, s);
          break;
        }
        if (lane.isNarrow() && narrowRowsInEpilogue(analysis, s)) {
          // A narrow-driven kernel's own column in its epilogue: its rows one at a time into
          // the drive's species, as a widened column's are into the int species.
          emitNarrowRowsLoad(cb, c, lane, lane, analysis, s, true);
          break;
        }
        cb.aload(s.species(lane));
        cb.aload(s.srcSeg(c.ordinal()));
        cb.lload(s.byteOffset);
        cb.getstatic(BYTE_ORDER, "LITTLE_ENDIAN", BYTE_ORDER);
        if (s.epilogue) {
          cb.aload(s.epilogueMask());
          emitMaskToLane(cb, lane, analysis);
          cb.invokestatic(lane.vector, "fromMemorySegment",
              lane.fromMemorySegmentMasked);
        } else {
          cb.invokestatic(lane.vector, "fromMemorySegment",
              lane.fromMemorySegmentDense);
        }
      }
      case DecimalColumn c -> emitDecimalLoad(cb, c, dense, analysis, s);
      case DecimalWord w -> emitDecimalWord(cb, w, dense, analysis, s);
      case VarkaLeafNodes.DecimalPair p -> throw Analysis.pairNotWalked(p);
      case VarkaLeafNodes.NullValue n -> {
        // A broadcast zero, null on every lane: its word is all clear. Only the masked bodies
        // reach it, since a kernel holding one has no dense body (nullsFromValidInputs).
        line(cb, analysis, node);
        cb.aload(s.species(lane));
        lane.pushZero(cb);
        cb.invokestatic(lane.vector, "broadcast", lane.broadcast);
        if (!dense && s.ownWord.contains(node)) {
          cb.loadConstant(0L);
          storeWord(cb, s, s.wordRef.get(node));
        }
      }
      case LiteralSlot l -> {
        line(cb, analysis, node);
        int[] broadcast = s.broadcastSlots(lane);
        if (broadcast != null) {
          cb.aload(broadcast[l.index()]);
        } else {
          cb.aload(s.species(lane));
          lane.loadScalar(cb, s.scalarArgs(lane)[l.index()]);
          lane.literalScalar(cb);
          cb.invokestatic(lane.vector, "broadcast", lane.broadcast);
        }
      }
      case AddDays n -> {
        lane.requireInt(n);
        // The misdescribe hook: whichever body executes first must fail naming the call.
        MethodTypeDesc desc =
            analysis.options.misdescribeAdd()
                ? lane.lanewiseVVWrong : lane.lanewiseVV;
        emitAndValidatedOp(cb, node, n.days(), n.offset(), "add", desc, dense, analysis, s,
            computed);
      }
      case SubDays n -> {
        lane.requireInt(n);
        emitAndValidatedOp(cb, node, n.days(), n.offset(), "sub", LANEWISE_VV,
            dense, analysis, s, computed);
      }
      case VarkaLeafNodes.WordConst w -> {
        // A constant in the code, so C2 sees a replicated constant (VarkaDecimalLowering). Its
        // word is all true, as a literal's is.
        line(cb, analysis, node);
        cb.aload(s.species(lane));
        cb.loadConstant(w.value());
        cb.invokestatic(lane.vector, "broadcast", lane.broadcast);
      }
      case IntArith n -> emitIntArith(cb, n, dense, analysis, s, computed);
      case IntNeg n -> emitIntNeg(cb, n, dense, analysis, s, computed);
      case IntDivide n -> emitIntDivide(cb, n, dense, analysis, s, computed);
      case PairRemainder n -> emitPairRemainder(cb, n, dense, analysis, s, computed);
      case VarkaDecimalNodes.WideMul n -> throw VarkaErrors.illegalState(
          "a wide product reaches the walk unlowered (VarkaDecimalLowering.lowerAll): " + n);
      case VarkaDecimalNodes.ScaleDown n -> throw VarkaErrors.illegalState(
          "a scale-down reaches the walk unlowered (VarkaDecimalLowering.lowerAll): " + n);
      case VarkaDecimalNodes.PairMul n -> throw VarkaErrors.illegalState(
          "a pair product reaches the walk unlowered (VarkaDecimalLowering.lowerAll): " + n);
      case ConstDivide n ->
          VarkaDivisionLowering.emitConstDivide(cb, n, dense, analysis, s, computed);
      case BoundedDivide n -> {
        // `(x * M) >>> k`: the product is under 2^32 for every dividend under the bound, so
        // the int multiply's wrap is the unsigned product the logical shift reads, and the
        // constructor proved the quotient exact there. Two lane operations, no correction.
        emitValue(cb, n.child(), dense, analysis, s, computed);
        line(cb, analysis, node);
        cb.loadConstant(n.multiplier());
        cb.invokevirtual(INT_VECTOR, "mul", LANEWISE_VI);
        emitShift(cb, "LSHR", n.shift());
      }
      case ClockField n -> {
        emitValue(cb, n.child(), dense, analysis, s, computed);
        line(cb, analysis, node);
        VarkaClockLowering.emit(cb, n.turn());
      }
      case BitOp n -> emitBitOp(cb, n, dense, analysis, s, computed);
      case BitCount n -> emitBitCount(cb, n, dense, analysis, s, computed);
      case MathUnary n -> emitMathUnary(cb, n, dense, analysis, s, computed);
      case Fma n -> emitFma(cb, n, dense, analysis, s, computed);
      case FloatRemainder n ->
          VarkaFloatRemainderLowering.emit(cb, n, dense, analysis, s, computed);
      case TableLookup n -> emitTableLookup(cb, n, dense, analysis, s, computed);
      case MathBinary n -> emitMathBinary(cb, n, dense, analysis, s, computed);
      case MathFinish n -> emitMathFinish(cb, n, dense, analysis, s, computed);
      case RoundToIntegral n ->
          VarkaRoundingLowering.emit(cb, n, dense, analysis, s, computed);
      case RoundToScale n ->
          VarkaScaleRoundingLowering.emit(cb, n, dense, analysis, s, computed);
      case CanonicalFloat n -> emitCanonicalFloat(cb, n, dense, analysis, s, computed);
      case VarkaHashNodes.CanonicalBits n ->
          VarkaHashLowering.emitCanonicalBits(cb, n, dense, analysis, s, computed);
      case VarkaHashNodes.HashStep n ->
          VarkaHashLowering.emitHashStep(cb, n, dense, analysis, s, computed);
      case VarkaZoneNodes.ToLocal n ->
          VarkaZoneLowering.emitToLocal(cb, n, dense, analysis, s, computed);
      case VarkaZoneNodes.ToInstant n ->
          VarkaZoneLowering.emitToInstant(cb, n, dense, analysis, s, computed);
      case VarkaZoneNodes.ToInstantKept n ->
          VarkaZoneLowering.emitToInstantKept(cb, n, dense, analysis, s, computed);
      case DateDiff n -> {
        lane.requireInt(n);
        emitAndValidatedOp(cb, node, n.end(), n.start(), "sub", LANEWISE_VV,
            dense, analysis, s, computed);
      }
      case DayOfWeek n -> {
        lane.requireInt(n);
        emitValue(cb, n.days(), dense, analysis, s, computed);
        line(cb, analysis, node);
        VarkaChronoLowering.emitFloorMod7(cb, node, analysis, s);
        VarkaChronoLowering.emitModOffset(cb, s, 4);
        cb.loadConstant(1);
        cb.invokevirtual(INT_VECTOR, "add", LANEWISE_VI);
      }
      case WeekDay n -> {
        lane.requireInt(n);
        emitValue(cb, n.days(), dense, analysis, s, computed);
        line(cb, analysis, node);
        VarkaChronoLowering.emitFloorMod7(cb, node, analysis, s);
        VarkaChronoLowering.emitModOffset(cb, s, 3);
      }
      case GuardedDay n -> {
        lane.requireInt(n);
        // The value passes through untouched; what this node adds is two compares beside it.
        // The word is the child's, because a range check does not change validity -
        // it decides whether the batch is answered at all, not which lanes are null.
        emitValue(cb, n.days(), dense, analysis, s, computed);
        line(cb, analysis, node);
        Integer guardTmp = s.guardTmp.get(node);
        if (guardTmp != null) {
          emitRangeGuard(cb, node, dense ? null : s.wordRef.get(n.days()), guardTmp, dense,
              analysis, s, VarkaChrono.NARROW_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS);
        }
      }
      case WidenLane n -> {
        // Sign extension of the lanes that hold the group's rows into the target's species: one
        // `I2L` for the int-to-long cast, part 0. A conversion whose two sides are emitted at
        // one lane - an int-driven kernel's narrow-to-int widening, whose child the load already
        // widened - is no instruction at all. The word is the child's.
        emitValue(cb, n.child(), dense, analysis, s, computed);
        line(cb, analysis, node);
        emitShapeConversion(cb, analysis.laneOf(n.child()), analysis.laneOf(node), analysis);
      }
      case ReinterpretLane n -> {
        // The child's bits at the other kind of its width, a view of the same vector: the
        // species of the target's lane has the child's lane count at the child's width, in a
        // kernel of either width. The word is the child's.
        emitValue(cb, n.child(), dense, analysis, s, computed);
        line(cb, analysis, node);
        Lane.of(n.target()).emitReinterpret(cb);
      }
      case ConvertLane n -> {
        // Java's primitive cast as one conversion, part 0, into the target's species of the
        // kernel's width (`VARKA-343.md` 2.1): a 32-bit source is read from the low half of its
        // species in a 64-bit kernel, and a 32-bit target fills the low half of its. Below level
        // 3 a long converts by its AVX2 form instead, which has the same answer. The word is the
        // child's.
        emitValue(cb, n.child(), dense, analysis, s, computed);
        line(cb, analysis, node);
        if (VarkaConversionLowering.takesWideForm(analysis, n)) {
          VarkaConversionLowering.emit(cb, n, dense, analysis, s);
        } else if (VarkaConversionLowering.takesIntForm(analysis, n)) {
          emitShapeConversion(cb, Lane.DOUBLE, Lane.INT, analysis);
          emitShapeConversion(cb, Lane.INT, Lane.LONG, analysis);
        } else {
          emitShapeConversion(cb, analysis.laneOf(n.child()), analysis.laneOf(node), analysis);
        }
      }
      case NarrowLane n -> {
        // At a root nothing else reads, the value stays in the wider lane and narrows at the
        // store (`emitNarrowStore`). Anywhere else its consumer computes at the target's lane,
        // so it narrows here: one `L2I`, part 0, the low 32 bits of each long lane into the low
        // half of the int species, whose upper half is then zero. The word is the child's.
        emitValue(cb, n.child(), dense, analysis, s, computed);
        line(cb, analysis, node);
        if (!analysis.narrowsAtStore(node)) {
          Lane target = Lane.of(n.target());
          if (target.isNarrow() && analysis.laneOf(n.child()) == Lane.INT) {
            // An int value wrapped to TINYINT or SMALLINT away from a store: it stays in the int
            // lane, reduced to the narrow width and sign-extended back by the shift pair a
            // wrapping narrow node reduces with.
            emitWrapToNarrow(cb, Lane.INT, n.target());
          } else if (target.isNarrow()) {
            // A long value narrowed to TINYINT or SMALLINT away from a store (VARKA-332): `L2I`
            // into the low half of the int species, then the same shift pair.
            emitShapeConversion(cb, analysis.laneOf(n.child()), Lane.INT, analysis);
            emitWrapToNarrow(cb, Lane.INT, n.target());
          } else {
            emitShapeConversion(cb, analysis.laneOf(n.child()), analysis.laneOf(node), analysis);
          }
        }
      }
      case WidenDecimal n -> {
        // The value is the child's; the root's store widens it into the slots
        // (VarkaBodyEmitter.emitDecimalStore). The word is the child's.
        emitValue(cb, n.child(), dense, analysis, s, computed);
        line(cb, analysis, node);
      }
      case InterleaveDecimal n -> {
        // The high words are parked for the root's store, and the low words are left on the
        // stack as a value root's are (VarkaBodyEmitter.emitDecimalPairStore). The word is the
        // low word's.
        int[] tmp = s.decimalStoreTmp.get(node);
        if (tmp == null) {
          throw VarkaErrors.illegalState("a decimal pair output with no store planned: "
              + VarkaVectorIR.canonical(node));
        }
        emitValue(cb, n.hi(), dense, analysis, s, computed);
        cb.astore(tmp[1]);
        emitValue(cb, n.lo(), dense, analysis, s, computed);
        line(cb, analysis, node);
      }
      case GuardedRange n -> {
        // The day guard's twin at whichever lane the child is on, with the bounds the node
        // carries. The value passes through. A FAIL guard's word is the child's, and over a
        // column's stored values a null row's lane is checked too (Analysis.guardsStoredValues);
        // a NULL guard's word is a copy of the child's, narrowed by the check.
        emitValue(cb, n.child(), dense, analysis, s, computed);
        line(cb, analysis, node);
        Integer guardTmp = s.guardTmp.get(node);
        if (n.mode() == Overflow.NULL) {
          // The nulling guard: its own word is the child's, copied, with the lanes outside the
          // bounds cleared by emitOverflowMask's NULL arm, which narrows the node's word in place.
          if (guardTmp == null) {
            // Refused by name: without its scratch the check would be dropped silently.
            throw VarkaErrors.illegalState("a nulling range guard with no scratch planned: "
                + node);
          }
          if (!dense && s.ownWord.contains(node)) {
            loadWord(cb, s, s.wordRef.get(n.child()));
            storeWord(cb, s, s.wordRef.get(node));
          }
          emitRangeMask(cb, node, guardTmp, analysis, n.lo(), n.hi());
          emitOverflowMask(cb, Overflow.NULL, node, dense, analysis, s);
        } else if (analysis.accumulatesRange(node, !s.epilogue)) {
          Integer acc = s.rangeAcc.get(new Slots.Bounds(n.lo(), n.hi()));
          if (acc == null) {
            // Refused by name: without its accumulators the guard would be dropped silently.
            throw VarkaErrors.illegalState("a min-and-max guard with no accumulators planned: "
                + node);
          }
          emitRangeAccumulate(cb, node, acc, analysis);
        } else if (guardTmp != null) {
          Integer word = dense || Analysis.guardsStoredValues(node)
              ? null : s.wordRef.get(n.child());
          emitRangeGuard(cb, node, word, guardTmp, dense, analysis, s, n.lo(), n.hi());
        }
      }
      case ThursdayOf n -> {
        lane.requireInt(n);
        // t = d + 3 - weekday0(d), the Thursday of d's Monday-based week, on
        // NextDay's pattern: the date's second copy rides the operand stack across
        // emitFloorMod7, whose two dowTmp slots it would otherwise have to share.
        emitValue(cb, n.days(), dense, analysis, s, computed);   // [d]
        cb.dup();                                                // [d, d]
        line(cb, analysis, node);
        // [d, floorMod(d, 7)]
        VarkaChronoLowering.emitFloorMod7(cb, node, analysis, s);
        // [d, weekday0]
        VarkaChronoLowering.emitModOffset(cb, s, 3);
        cb.swap();                                               // [weekday0, d]
        cb.loadConstant(3);
        cb.invokevirtual(INT_VECTOR, "add", LANEWISE_VI);        // [weekday0, d + 3]
        cb.swap();                                               // [d + 3, weekday0]
        cb.invokevirtual(INT_VECTOR, "sub", LANEWISE_VV);        // [d + 3 - weekday0]
      }
      case DayOfWeekIso n -> {
        lane.requireInt(n);
        // WeekDay's tail plus one: Monday 1 to Sunday 7.
        emitValue(cb, n.days(), dense, analysis, s, computed);
        line(cb, analysis, node);
        VarkaChronoLowering.emitFloorMod7(cb, node, analysis, s);
        VarkaChronoLowering.emitModOffset(cb, s, 3);
        cb.loadConstant(1);
        cb.invokevirtual(INT_VECTOR, "add", LANEWISE_VI);
      }
      case NextDay n -> {
        lane.requireInt(n);
        // date is needed twice - once inside w = k - d, once again for the final d + r - and
        // both children must be emitted before line() re-tags the node's own instructions
        // (matching AddDays/SubDays/DateDiff), so it rides the operand stack via dup/swap
        // rather than a dedicated local: [date] -dup-> [date, date] -offset-> [date, date, k]
        // -swap-> [date, k, date], leaving exactly k.sub(date)'s [receiver, arg] shape on top
        // with the reserved date copy underneath for the later d.add(r).
        emitValue(cb, n.days(), dense, analysis, s, computed);
        cb.dup();
        emitValue(cb, n.offset(), dense, analysis, s, computed);
        cb.swap();
        line(cb, analysis, node);
        // w = k - d in int32. Spark computes it in long (SPARK-60929), so this is Spark's
        // value only while k - d stays an int32, which the compiler's admission of the operand
        // guarantees (VarkaChronoCompiler.admitNextDayOperand).
        cb.invokevirtual(INT_VECTOR, "sub", LANEWISE_VV);
        VarkaChronoLowering.emitFloorMod7(cb, node, analysis, s);
        // result = d + r + 1, an int32 for the same admitted days.
        cb.invokevirtual(INT_VECTOR, "add", LANEWISE_VV);
        cb.loadConstant(1);
        cb.invokevirtual(INT_VECTOR, "add", LANEWISE_VI);
        // A column weekday can be null on its own, so the node's word is the AND of
        // both inputs' words, stored here as AddMonths does by hand; a literal weekday is the
        // all-true word and planWordRef aliases the date's, so nothing is stored.
        if (!dense && s.ownWord.contains(node)) {
          emitAndWord(cb, s, s.wordRef.get(node), s.wordRef.get(n.days()),
              s.wordRef.get(n.offset()));
        }
      }
      case Year n -> VarkaChronoLowering.emitChrono(cb, node, dense, analysis, s, computed);
      case Month n -> VarkaChronoLowering.emitChrono(cb, node, dense, analysis, s, computed);
      case DayOfMonth n -> VarkaChronoLowering.emitChrono(cb, node, dense, analysis, s, computed);
      case Quarter n -> VarkaChronoLowering.emitChrono(cb, node, dense, analysis, s, computed);
      case DayOfYear n -> VarkaChronoLowering.emitChrono(cb, node, dense, analysis, s, computed);
      case AddMonths n -> VarkaChronoLowering.emitAddMonths(cb, n, dense, analysis, s, computed);
      case LastDay n -> VarkaChronoLowering.emitChrono(cb, node, dense, analysis, s, computed);
      case TruncDate n -> VarkaChronoLowering.emitChrono(cb, node, dense, analysis, s, computed);
      case TruncDateDynamic n -> {
        VarkaChronoLowering.emitChrono(cb, node, dense, analysis, s, computed);
        // A column level can be null on its own, so the node's word is the AND of
        // both inputs' words - NextDay's rule for its column weekday.
        if (!dense && s.ownWord.contains(node)) {
          emitAndWord(cb, s, s.wordRef.get(node), s.wordRef.get(n.days()),
              s.wordRef.get(n.level()));
        }
      }
      case MakeDate n -> VarkaChronoLowering.emitMakeDate(cb, n, dense, analysis, s, computed);
      case WeekOfYear n -> VarkaChronoLowering.emitChrono(cb, node, dense, analysis, s, computed);
      case Greatest n -> emitPick(cb, n, n.left(), n.right(), "max", dense, analysis, s,
          computed);
      case Least n -> emitPick(cb, n, n.left(), n.right(), "min", dense, analysis, s,
          computed);
      case IfElse n -> {
        emitCond(cb, n.cond(), dense, analysis, s, computed);
        emitValue(cb, n.elseNode(), dense, analysis, s, computed);
        emitValue(cb, n.thenNode(), dense, analysis, s, computed);
        line(cb, analysis, node);
        if (dense) {
          cb.aload(s.condMask.get(n.cond()));
        } else {
          cb.aload(s.species(lane));
          cb.lload(s.kt.get(n.cond()));
          emitMaskOfWord(cb, lane, analysis);
        }
        cb.invokevirtual(lane.vector, "blend", lane.blend);
        // A narrow pick passes its arms' unreduced int values through - a blend commutes with
        // the reduction - and reduces once here where its reader is not a ring node.
        if (n.laneType().isNarrow() && analysis.wrapAt.contains(n)) {
          emitWrapToNarrow(cb, lane, n.laneType());
        }
        if (!dense && s.ownWord.contains(node)) {
          // valid = (kT & validThen) | (~kT & validElse), the chosen branch's validity.
          cb.lload(s.kt.get(n.cond()));
          loadWord(cb, s, s.wordRef.get(n.thenNode()));
          cb.land();
          cb.lload(s.kt.get(n.cond()));
          cb.loadConstant(-1L);
          cb.lxor();
          loadWord(cb, s, s.wordRef.get(n.elseNode()));
          cb.land();
          cb.lor();
          storeWord(cb, s, s.wordRef.get(node));
        }
      }
      case CondValue n -> {
        emitCond(cb, n.cond(), dense, analysis, s, computed);
        line(cb, analysis, node);
        // zero.add(1, kT): 1 where the condition is known true, 0 elsewhere. An unknown lane
        // holds 0 and is null by the word below, so only the known-false lanes read the 0.
        cb.aload(s.species(lane));
        lane.pushScalar(cb, 0);
        cb.invokestatic(lane.vector, "broadcast", lane.broadcast);
        lane.pushScalar(cb, 1);
        if (dense) {
          cb.aload(s.condMask.get(n.cond()));
        } else {
          cb.aload(s.species(lane));
          cb.lload(s.kt.get(n.cond()));
          emitMaskOfWord(cb, lane, analysis);
        }
        cb.invokevirtual(lane.vector, "add", lane.lanewiseVIMasked);
        if (!dense && s.ownWord.contains(node)) {
          // valid = kT | kF: known either way. The dense body has no unknown lane (a condition
          // that makes one from valid inputs keeps the kernel masked-only).
          emitOr(cb, s.kt.get(n.cond()), s.kf.get(n.cond()));
          storeWord(cb, s, s.wordRef.get(node));
        }
      }
      // A root only, written by VarkaBodyEmitter.emitBoolOutput; Analysis refuses it below one.
      case BoolOutput b -> throw VarkaErrors.illegalState(
          "boolean output in a value position survived validation: " + b);
      case Cond c -> throw VarkaErrors.illegalState(
          "condition node in a value position survived validation: " + c);
    }
    if (shared != null) {
      cb.dup();
      cb.astore(shared);
      computed.add(node);
    }
  }

  /**
   * {@code lane}'s species as the constant its class declares, for a conversion's target. Not
   * the species local: {@code convertShape} intrinsifies only where C2 sees the target's lane
   * count as a constant, which it does through the static field and not through a local holding
   * it ("missing constant ... vlen_to=LoadI" under {@code PrintIntrinsics}, and the conversion
   * then runs as Java, `VARKA-28.md` 9.2).
   */
  static void emitConstantSpecies(CodeBuilder cb, Lane lane, Analysis analysis) {
    cb.getstatic(lane.vector, lane.speciesField(analysis.lanesOf(lane)), VECTOR_SPECIES);
  }

  /**
   * A 32-bit column, int or float, in a kernel driven at 64 bits: the group's rows into the low
   * lanes of the column's species of the same width. In a loop body the load is whole, so the
   * upper lanes hold the next group's rows, which that group reads again; in the epilogue it is
   * under the mask of the species' first lanes, as many as the remainder, and the upper lanes
   * read zero, as an epilogue's padding lanes do. Either way only the low lanes are the group's.
   * The offset is {@code (long) i * 4}, a linear function of the induction variable that C2
   * folds into the load's address, as {@code VarkaBodyEmitter.emitNarrowStore} derives its own.
   */
  private static void emitLowHalfLoad(CodeBuilder cb, ColumnRef c, Lane lane, Slots s) {
    int species = s.species(lane);
    cb.aload(species);
    cb.aload(s.srcSeg(c.ordinal()));
    cb.iload(s.iVar);
    cb.i2l();
    cb.loadConstant(lane.byteStride);
    cb.lmul();
    cb.getstatic(BYTE_ORDER, "LITTLE_ENDIAN", BYTE_ORDER);
    if (!s.epilogue) {
      // In the loop, whole: the loop stops while a whole 32-bit vector still fits
      // (`VarkaBodyEmitter.emitSpecies`), and the upper lanes are the next group's rows.
      cb.invokestatic(lane.vector, "fromMemorySegment", lane.fromMemorySegmentDense);
      return;
    }
    cb.aload(species);
    cb.loadConstant(0);
    cb.iload(s.lanes);
    cb.invokeinterface(VECTOR_SPECIES, "indexInRange", INDEX_IN_RANGE);
    cb.invokestatic(lane.vector, "fromMemorySegment", lane.fromMemorySegmentMasked);
  }

  /**
   * {@code [drive mask] -> [mask]} at {@code lane}, which has the drive's lane count: the
   * epilogue's bounds mask, or any mask of the drive's species, as one of {@code lane}'s species
   * by {@code VectorMask.cast}, whose target is the species constant for the reason a
   * conversion's is ({@link #emitConstantSpecies}). Nothing at the drive's own lane.
   */
  static void emitMaskToLane(CodeBuilder cb, Lane lane, Analysis analysis) {
    if (lane == analysis.lane) {
      return;
    }
    emitConstantSpecies(cb, lane, analysis);
    cb.invokevirtual(VECTOR_MASK, "cast", MASK_CAST);
  }

  /** The bytes of one Arrow decimal slot: the low word, then the high word. */
  static final long DECIMAL_SLOT_BYTES = 16L;

  /**
   * A {@link DecimalColumn}: the group's low words, left on the operand stack, with its slots
   * checked.
   *
   * <p>A lane group of {@code n} rows is {@code 2n} longs of slots, laid out
   * {@code (lo0, hi0, lo1, hi1, ...)}, so it is two vectors: {@code a} at the group's first slot
   * and {@code b} one vector further on, each holding half the rows. The two-vector
   * {@code rearrange} under the prologue's even-lane shuffle takes lanes {@code 0, 2, 4, ...} of
   * {@code a} and then of {@code b} - the low words, in row order - and the odd-lane shuffle the
   * high words the same way ({@code Slots#decimalShuffle}). In the epilogue both loads are masked
   * to the {@code 2 * lanes} longs of the remaining rows, so neither reads past the batch
   * ({@link #emitDecimalSlotHalf}).
   *
   * <p>The check condemns a lane whose high word is not {@code lo >> 63} or whose low word is
   * outside {@code [-(10^p - 1), 10^p - 1]}: the odd shuffle, a shift, an add and two compares,
   * the second unsigned, ORed into one mask, which {@link #emitGuardCollect} qualifies by the
   * column's validity word in a masked body, so a null slot never declines, and folds into the
   * body's accumulator, tested once the body is done.
   *
   * <p>That is the default form. {@code decimalLoad} takes the words by {@code compress} or the
   * two-vector {@code selectFrom} instead ({@link #emitDecimalWords}), and
   * {@code decimalCheckShuffleFree} checks the high words with no shuffle at all
   * ({@link #emitShuffleFreeCheck}); every form declines the same batches.
   */
  private static void emitDecimalLoad(CodeBuilder cb, DecimalColumn c, boolean dense,
      Analysis analysis, Slots s) {
    if (c.lane() == VarkaVectorIR.LaneType.INT) {
      emitDecimalIntLoad(cb, c, dense, analysis, s);
      return;
    }
    Lane lane = Lane.LONG;
    int[] halves = s.decimalTmp.get(c);
    Integer low = s.guardTmp.get(c);
    if (analysis.laneOf(c) != lane || analysis.lane != lane) {
      throw VarkaErrors.illegalState("a decimal column read in a " + analysis.lane
          + " emission: " + VarkaVectorIR.canonicalBrief(c));
    }
    if (halves == null || low == null || s.decimalShuffle == null) {
      // Refused by name: without its locals the check would be dropped silently.
      throw VarkaErrors.illegalState("a decimal column with no locals planned: "
          + VarkaVectorIR.canonicalBrief(c));
    }
    VarkaEmitOptions.DecimalLoad form = analysis.options.decimalLoad();
    boolean shuffleFree = analysis.options.decimalCheckShuffleFree();
    if (((form == VarkaEmitOptions.DecimalLoad.COMPRESS || shuffleFree)
        && s.decimalLaneMasks == null)
        || (form == VarkaEmitOptions.DecimalLoad.SELECT_FROM && s.decimalIndex == null)) {
      throw VarkaErrors.illegalState("a decimal column's load form with no constants planned: "
          + VarkaVectorIR.canonical(c));
    }
    line(cb, analysis, c);
    emitDecimalSlotLoads(cb, s, c.ordinal(), halves);
    // lo, by the load's form, parked for the check and left on the stack for the parent.
    emitDecimalWords(cb, s, halves, form, true);
    cb.dup();
    cb.astore(low);
    if (shuffleFree) {
      emitDecimalBound(cb, c, low, analysis, s);
      emitGuardCollect(cb, c, dense ? null : s.wordRef.get(c), dense, analysis, s);
      emitShuffleFreeCheck(cb, c, halves, dense, analysis, s);
      return;
    }
    // hi.compare(NE, lo >> 63)
    emitDecimalWords(cb, s, halves, form, false);
    cb.getstatic(VECTOR_OPERATORS, "NE", VO_COMPARISON);
    emitSignOf(cb, low);
    cb.invokevirtual(Lane.LONG.vector, "compare", Lane.LONG.compareVV);
    // The fault injector dropDecimalBound leaves the digit check out (VARKA-348 3 item 1).
    if (!analysis.options.dropDecimalBound()) {
      emitDecimalBound(cb, c, low, analysis, s);
      cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
    }
    emitGuardCollect(cb, c, dense ? null : s.wordRef.get(c), dense, analysis, s);
  }

  /**
   * {@code [] -> [species]}: the long species of the int species' width, as its class's constant -
   * half the baked int lanes, or the preferred species where none is baked - which the int arm's
   * loads, shuffles and checks run at in a kernel driven at the int lane.
   */
  static void emitIntArmSpecies(CodeBuilder cb, Analysis analysis) {
    int longLanes = analysis.lanesOf(Lane.INT) / 2;
    cb.getstatic(Lane.LONG.vector, Lane.LONG.speciesField(longLanes), VECTOR_SPECIES);
  }

  /**
   * The int arm of a {@link DecimalColumn} (VARKA-347 2.3), in a kernel driven at the int lane:
   * the group's unscaled values as one int vector, left on the operand stack, with its slots
   * checked. A group of {@code n} int rows is {@code 2n} longs of slots, four long vectors of
   * {@code m = n / 2} lanes at the int species' width: the first two hold rows {@code 0} to
   * {@code m - 1}, the last two rows {@code m} to {@code n - 1}. Each pair de-interleaves as the
   * long leaf's two vectors do, by the prologue's even and odd shuffles (of the long species
   * here), and is checked as the long leaf is: a high word that is not the low word's sign, or a
   * low word outside the precision. The two halves' masks become one mask of the group's rows,
   * {@code mA.toLong() | mB.toLong() << m} through {@link #emitMaskOfWord}, which
   * {@link #emitGuardCollect} qualifies by the column's validity word and the epilogue's bounds.
   * The value is {@code L2I} of the first half's low words into the low half of the int species
   * and of the second's into the high half, ORed: exact, since the check bounds every valid row
   * within 9 digits, and a row the check condemns declines the batch. In the epilogue the four
   * loads are masked to the remaining rows' longs, so none reads past the batch, and an unloaded
   * lane is zero in both words and never condemns.
   */
  private static void emitDecimalIntLoad(CodeBuilder cb, DecimalColumn c, boolean dense,
      Analysis analysis, Slots s) {
    Lane lane = Lane.LONG;
    int[] t = s.decimalTmp.get(c);
    if (analysis.lane != Lane.INT) {
      throw VarkaErrors.illegalState("a decimal column on the int lane read in a "
          + analysis.lane + " emission: " + VarkaVectorIR.canonical(c));
    }
    if (t == null || t.length != 6 || s.decimalShuffle == null) {
      // Refused by name: without its locals the check would be dropped silently.
      throw VarkaErrors.illegalState("a decimal column with no locals planned: "
          + VarkaVectorIR.canonical(c));
    }
    line(cb, analysis, c);
    for (int k = 0; k < 4; k++) {
      emitIntArmSpecies(cb, analysis);
      cb.aload(s.srcSeg(c.ordinal()));
      cb.iload(s.iVar);
      cb.i2l();
      cb.loadConstant(DECIMAL_SLOT_BYTES);
      cb.lmul();
      if (k > 0) {
        cb.aload(s.species);
        cb.invokeinterface(VECTOR_SPECIES, "vectorByteSize", SPECIES_LENGTH);
        cb.i2l();
        cb.loadConstant((long) k);
        cb.lmul();
        cb.ladd();
      }
      cb.getstatic(BYTE_ORDER, "LITTLE_ENDIAN", BYTE_ORDER);
      if (s.epilogue) {
        // indexInRange(k * m, 2 * remaining): the remaining rows' longs this vector holds.
        emitIntArmSpecies(cb, analysis);
        emitIntArmSpecies(cb, analysis);
        cb.invokeinterface(VECTOR_SPECIES, "length", SPECIES_LENGTH);
        cb.loadConstant(k);
        cb.imul();
        cb.iload(s.lanes);
        cb.iconst_1();
        cb.ishl();
        cb.invokeinterface(VECTOR_SPECIES, "indexInRange", INDEX_IN_RANGE);
      }
      cb.invokestatic(lane.vector, "fromMemorySegment",
          s.epilogue ? lane.fromMemorySegmentMasked : lane.fromMemorySegmentDense);
      cb.astore(t[k]);
    }
    for (int h = 0; h < 2; h++) {
      emitRearrange(cb, new int[] {t[2 * h], t[2 * h + 1]}, s.decimalShuffle[0]);
      cb.astore(t[4 + h]);
    }
    // The check: [int species, mA.toLong() | mB.toLong() << m] -> one mask of the group's rows.
    cb.aload(s.species);
    for (int h = 0; h < 2; h++) {
      emitRearrange(cb, new int[] {t[2 * h], t[2 * h + 1]}, s.decimalShuffle[1]);
      cb.getstatic(VECTOR_OPERATORS, "NE", VO_COMPARISON);
      emitSignOf(cb, t[4 + h]);
      cb.invokevirtual(lane.vector, "compare", lane.compareVV);
      // The fault injector dropDecimalBound leaves the digit check out (VARKA-348 3 item 1).
      if (!analysis.options.dropDecimalBound()) {
        emitDecimalBound(cb, c, t[4 + h], analysis, s);
        cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
      }
      cb.invokevirtual(VECTOR_MASK, "toLong", TO_LONG);
      if (h == 1) {
        emitIntArmSpecies(cb, analysis);
        cb.invokeinterface(VECTOR_SPECIES, "length", SPECIES_LENGTH);
        cb.lshl();
        cb.lor();
      }
    }
    emitMaskOfWord(cb, Lane.INT, analysis);
    emitGuardCollect(cb, c, dense ? null : s.wordRef.get(c), dense, analysis, s);
    // The value: L2I of each half's low words, into the int species' low and high halves.
    for (int h = 0; h < 2; h++) {
      cb.aload(t[4 + h]);
      cb.getstatic(VECTOR_OPERATORS, "L2I", VO_CONVERSION);
      emitConstantSpecies(cb, Lane.INT, analysis);
      cb.loadConstant(-h);
      cb.invokevirtual(VECTOR, "convertShape", CONVERT_SHAPE);
      cb.checkcast(Lane.INT.vector);
    }
    cb.invokevirtual(Lane.INT.vector, "or", LANEWISE_VV);
  }

  /** {@code [] -> [lo >> 63]}: the sign of each low word parked in {@code low}. */
  private static void emitSignOf(CodeBuilder cb, int low) {
    cb.aload(low);
    cb.getstatic(VECTOR_OPERATORS, "ASHR", VO_BINARY);
    cb.loadConstant((long) (Long.SIZE - 1));
    cb.invokevirtual(Lane.LONG.vector, "lanewise", Lane.LONG.integral().lanewiseBinaryI());
  }

  /**
   * {@code [] -> [mask]}: the lanes whose low word, parked in {@code low}, lies outside the
   * column's precision, as {@code (lo + B) UGT 2B} with {@code B = 10^p - 1}. A lo inside moves to
   * {@code [0, 2B]}; one above B lands past 2B, wrapping or not, and one below -B wraps to at
   * least {@code 2^63 + B}, past 2B too. It holds for any bound that is a non-negative long
   * (decimal_slot.smt2), and 2B fits one at precision 18 or less. Under the fault injector
   * {@code dropDecimalBound} (VARKA-348 3 item 1) the mask no lane sets, in a body whose check
   * would otherwise be the bound alone.
   */
  private static void emitDecimalBound(CodeBuilder cb, DecimalColumn c, int low,
      Analysis analysis, Slots s) {
    if (analysis.options.dropDecimalBound()) {
      cb.aload(s.species);
      cb.loadConstant(0L);
      emitFromLong(cb, Lane.LONG, analysis);
      return;
    }
    long bound = c.bound();
    cb.aload(low);
    cb.getstatic(VECTOR_OPERATORS, "ADD", VO_ASSOCIATIVE);
    cb.loadConstant(bound);
    cb.invokevirtual(Lane.LONG.vector, "lanewise", Lane.LONG.integral().lanewiseBinaryI());
    cb.getstatic(VECTOR_OPERATORS, "UGT", VO_COMPARISON);
    cb.loadConstant(2 * bound);
    cb.invokevirtual(Lane.LONG.vector, "compare", Lane.LONG.compareVI);
  }

  /**
   * {@code [] -> [words]}: the group's low words ({@code low}) or high words of the two parked
   * halves {@code a} and {@code b}, in row order, by the load's form
   * ({@link VarkaEmitOptions.DecimalLoad}). {@code REARRANGE} is {@code a.rearrange(S, b)} under
   * the prologue's even or odd shuffle; {@code SELECT_FROM} is {@code I.selectFrom(a, b)} under
   * its index vector; {@code COMPRESS} packs {@code a}'s words to the bottom and places
   * {@code b}'s after them, {@code a.compress(Ma).or(b.compress(Mb).unslice(k))}, with {@code k}
   * the number of {@code a}'s lanes {@code Ma} selects: for the low words the even mask in both
   * and {@code k = n - n / 2}, for the high words the odd mask, the second vector's high lanes
   * and {@code k = n / 2}. At one long lane {@code a} is the row's low word and {@code b} its high
   * word, which those masks and origins select.
   */
  private static void emitDecimalWords(CodeBuilder cb, Slots s, int[] halves,
      VarkaEmitOptions.DecimalLoad form, boolean low) {
    switch (form) {
      case REARRANGE -> emitRearrange(cb, halves, s.decimalShuffle[low ? 0 : 1]);
      case SELECT_FROM -> {
        cb.aload(s.decimalIndex[low ? 0 : 1]);
        cb.aload(halves[0]);
        cb.aload(halves[1]);
        cb.invokevirtual(LONG_VECTOR, "selectFrom", SELECT_FROM_TWO);
      }
      case COMPRESS -> {
        cb.aload(halves[0]);
        cb.aload(s.decimalLaneMasks[low ? 0 : 1]);
        cb.invokevirtual(LONG_VECTOR, "compress", LONG_COMPRESS);
        cb.aload(halves[1]);
        cb.aload(s.decimalLaneMasks[low ? 0 : 2]);
        cb.invokevirtual(LONG_VECTOR, "compress", LONG_COMPRESS);
        cb.aload(s.species);
        cb.invokeinterface(VECTOR_SPECIES, "length", SPECIES_LENGTH);
        if (low) {
          cb.dup();
          cb.iconst_1();
          cb.ishr();
          cb.isub();
        } else {
          cb.iconst_1();
          cb.ishr();
        }
        cb.invokevirtual(LONG_VECTOR, "unslice", LONG_UNSLICE);
        cb.invokevirtual(LONG_VECTOR, "or", LONG_VV);
      }
    }
  }

  /**
   * The shuffle-free high-word check ({@code decimalCheckShuffleFree}, VARKA-347 2.2), folded into
   * the body's accumulator. A second load of the first half eight bytes on, {@code a8}, holds at
   * each even lane the high word of the low word {@code a} holds there, and a second load of the
   * second half eight bytes back, {@code b8}, holds at each of {@code b}'s high-word lanes that
   * row's low word. So {@code a8 != a >> 63} under the even mask and {@code b != b8 >> 63} under
   * the second vector's high lanes check every row's high word with no cross-lane operation. Both
   * loads stay inside the group's slots, so neither reads past the batch, and in the epilogue each
   * is masked to the remaining rows' longs, where an unloaded lane is zero in both operands and
   * never condemns. The masks are in slot positions, not row positions, so they are qualified here
   * rather than by {@link #emitGuardCollect}: in a masked body by the column's validity word with
   * each row's bit spread to its lane, {@code Long.expand(word, EVEN)} for the first half and
   * {@code Long.expand(word >>> n / 2, ODD)} for the second, through {@link #emitMaskOfWord}. The
   * column sits under no arm ({@code Analysis#armChainsOf}), so no arm qualifies it.
   */
  private static void emitShuffleFreeCheck(CodeBuilder cb, DecimalColumn c, int[] halves,
      boolean dense, Analysis analysis, Slots s) {
    Lane lane = Lane.LONG;
    Integer word = dense ? null : s.wordRef.get(c);
    boolean qualify = word != null && word != WORD_ALL_TRUE;
    for (int half = 0; half < 2; half++) {
      int shift = half == 0 ? 1 : -1;
      // The two operands in slot positions: a8 against a's sign, b against b8's.
      if (half == 0) {
        emitDecimalSlotShifted(cb, s, c.ordinal(), half, shift);
        cb.getstatic(VECTOR_OPERATORS, "NE", VO_COMPARISON);
        emitSignOf(cb, halves[0]);
      } else {
        cb.aload(halves[1]);
        cb.getstatic(VECTOR_OPERATORS, "NE", VO_COMPARISON);
        emitDecimalSlotShifted(cb, s, c.ordinal(), half, shift);
        cb.getstatic(VECTOR_OPERATORS, "ASHR", VO_BINARY);
        cb.loadConstant((long) (Long.SIZE - 1));
        cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryI());
      }
      cb.invokevirtual(lane.vector, "compare", lane.compareVV);
      cb.aload(s.decimalLaneMasks[half == 0 ? 0 : 2]);
      cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
      if (qualify) {
        cb.aload(s.species);
        loadWord(cb, s, word);
        if (half == 1) {
          cb.aload(s.species);
          cb.invokeinterface(VECTOR_SPECIES, "length", SPECIES_LENGTH);
          cb.iconst_1();
          cb.ishr();
          cb.lushr();
        }
        cb.loadConstant(half == 0 ? VarkaBodyEmitter.EVEN_LANE_BITS
            : ~VarkaBodyEmitter.EVEN_LANE_BITS);
        cb.invokestatic(BOXED_LONG, "expand", LONG_EXPAND);
        emitMaskOfWord(cb, Lane.LONG, analysis);
        cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
      }
      int acc = guardAcc(c, analysis, s);
      cb.aload(acc);
      cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
      cb.astore(acc);
    }
  }

  /**
   * A {@link DecimalWord}: the group's low or high words of a 128-bit decimal column, left on the
   * operand stack, the column's slots loaded and checked once a body.
   *
   * <p>The first visit of either word in a body loads the group's two vectors of slots as
   * {@link #emitDecimalLoad} does, takes both rearranges - the even lanes are the low words, the
   * odd ones the high words - parks both words, and checks them; every later visit, of either
   * word, reads its parked local. So a column costs one load and one check a lane group however
   * many of its words' nodes the body holds, and a body the budget splits off loads its own
   * ({@link Slots#pairLoaded}).
   *
   * <p>The check condemns a valid lane whose value {@code v = hi * 2^64 + lo} lies outside
   * {@code [-B, B]}, {@code B = 10^p - 1}, with the bound's words {@code (bhi, blo)} and its
   * negation's {@code (nhi, nlo)}: {@code v > B} is
   * {@code hi > bhi | (hi == bhi & lo >u blo)} and {@code v < -B} is
   * {@code hi < nhi | (hi == nhi & lo <u nlo)}, the words ordering as the value does when the
   * high words compare signed and the low ones unsigned ({@code decimal128.smt2}). Ten lane
   * calls - the two slot loads, the two rearranges and the six compares - of which the budget
   * charges the nine past the first load, a group paying that one as every column's
   * ({@code VarkaEmitBudget.DECIMAL_PAIR_LOAD_WEIGHT}). Five mask calls join the compares into
   * one mask that {@link #emitGuardCollect} qualifies by the column's validity word in a masked
   * body, so a null slot never declines.
   */
  private static void emitDecimalWord(CodeBuilder cb, DecimalWord w, boolean dense,
      Analysis analysis, Slots s) {
    Lane lane = Lane.LONG;
    VarkaLeafNodes.DecimalPair key = w.pair();
    int[] tmp = s.decimalTmp.get(key);
    if (analysis.laneOf(w) != lane || analysis.lane != lane) {
      throw VarkaErrors.illegalState("a decimal word read in a " + analysis.lane
          + " emission: " + VarkaVectorIR.canonicalBrief(w));
    }
    if (tmp == null || tmp.length != 4 || s.decimalShuffle == null) {
      // Refused by name: without its locals the check would be dropped silently.
      throw VarkaErrors.illegalState("a decimal word with no locals planned: "
          + VarkaVectorIR.canonicalBrief(w));
    }
    line(cb, analysis, w);
    int lo = tmp[2];
    int hi = tmp[3];
    if (s.pairLoaded.add(key)) {
      emitDecimalSlotLoads(cb, s, w.ordinal(), tmp);
      emitRearrange(cb, tmp, s.decimalShuffle[0]);
      cb.astore(lo);
      // A test plants the high word taken from the low word's rearrange (VarkaPairFaults).
      emitRearrange(cb, tmp, s.decimalShuffle[
          VarkaPairFaults.planted(VarkaPairFaults.Fault.HIGH_FROM_LOW_REARRANGE) ? 0 : 1]);
      cb.astore(hi);
      if (analysis.options.dropDecimalBound()) {
        // The fault injector dropDecimalBound leaves the digit check out (VARKA-348 3 item 1):
        // hi < Long.MIN_VALUE, a mask no lane sets, is collected in its place, so the guard's
        // accumulator and its inventories are those of the sound kernel.
        emitWordCompare(cb, hi, "LT", Long.MIN_VALUE);
      } else {
        DecimalWords bound = VarkaPairFaults.checkBound(w.bound());
        DecimalWords negated = bound.negate();
        // v > B
        emitWordCompare(cb, hi, "GT", bound.hi());
        emitWordCompare(cb, hi, "EQ", bound.hi());
        emitWordCompare(cb, lo, "UGT", bound.lo());
        cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
        cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
        // | v < -B
        emitWordCompare(cb, hi, "LT", negated.hi());
        emitWordCompare(cb, hi, "EQ", negated.hi());
        emitWordCompare(cb, lo, "ULT", negated.lo());
        cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
        cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
        cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
      }
      emitGuardCollect(cb, w, dense ? null : s.wordRef.get(w), dense, analysis, s);
    }
    cb.aload(w.word() == VarkaVectorIR.Word.LOW ? lo : hi);
  }

  /**
   * Loads a lane group's two vectors of sixteen-byte slots from column {@code ordinal} into
   * {@code locals[0]} and {@code locals[1]}: the vector at the group's first slot and the one
   * after it, masked in the epilogue ({@link #emitDecimalSlotHalf}). The 64-bit decimal's load
   * and the 128-bit pair's shared load both start here.
   */
  private static void emitDecimalSlotLoads(CodeBuilder cb, Slots s, int ordinal, int[] locals) {
    Lane lane = Lane.LONG;
    for (int half = 0; half < 2; half++) {
      cb.aload(s.species);
      emitDecimalSlotHalf(cb, s, s.srcSeg(ordinal), half);
      cb.invokestatic(lane.vector, "fromMemorySegment",
          s.epilogue ? lane.fromMemorySegmentMasked : lane.fromMemorySegmentDense);
      cb.astore(locals[half]);
    }
  }

  /** {@code v.compare(op, c)} over the long vector parked in {@code local}: a mask. */
  private static void emitWordCompare(CodeBuilder cb, int local, String op, long c) {
    cb.aload(local);
    cb.getstatic(VECTOR_OPERATORS, op, VO_COMPARISON);
    cb.loadConstant(c);
    cb.invokevirtual(Lane.LONG.vector, "compare", Lane.LONG.compareVI);
  }

  /**
   * Where half {@code half} of a lane group's sixteen-byte slots lies, the operands a long
   * vector's {@code fromMemorySegment} or {@code intoMemorySegment} takes after its species or
   * its vector: {@code [] -> [segment, offset, LITTLE_ENDIAN]}, and in the epilogue the mask too.
   * A group of {@code n} rows is {@code 2n} longs, so half 0 is the vector at the group's first
   * slot, {@code i * 16}, and half 1 the vector one {@code vectorByteSize} further on; at one long
   * lane that is the row's low word and then its high word. The epilogue's masks cover the longs
   * of the remaining rows' slots each half holds: from 0 in half 0, from the vector's length in
   * half 1, up to {@code 2 * lanes}, so neither half reads or writes past the batch. The decimal
   * load and the decimal store ({@code VarkaBodyEmitter.emitInterleavedStore}) both address their
   * slots here.
   */
  static void emitDecimalSlotHalf(CodeBuilder cb, Slots s, int segment, int half) {
    emitDecimalSlotAt(cb, s, segment, half, 0);
  }

  /**
   * {@code [] -> [long vector]}: half {@code half} of a lane group's slots of column
   * {@code ordinal} loaded {@code shift} longs off, for the shuffle-free check: masked in the
   * epilogue to the remaining rows' longs, as {@link #emitDecimalSlotHalf} masks each half.
   */
  private static void emitDecimalSlotShifted(CodeBuilder cb, Slots s, int ordinal, int half,
      int shift) {
    Lane lane = Lane.LONG;
    cb.aload(s.species);
    emitDecimalSlotAt(cb, s, s.srcSeg(ordinal), half, shift);
    cb.invokestatic(lane.vector, "fromMemorySegment",
        s.epilogue ? lane.fromMemorySegmentMasked : lane.fromMemorySegmentDense);
  }

  /**
   * {@link #emitDecimalSlotHalf}'s operands for the vector {@code shift} longs off half
   * {@code half}: its byte offset moved by {@code 8 * shift} and its epilogue mask's first lane by
   * {@code shift}, so the mask still covers exactly the remaining rows' longs. A shift of zero is
   * {@code emitDecimalSlotHalf} itself, byte for byte.
   */
  private static void emitDecimalSlotAt(CodeBuilder cb, Slots s, int segment, int half,
      int shift) {
    cb.aload(segment);
    cb.iload(s.iVar);
    cb.i2l();
    cb.loadConstant(DECIMAL_SLOT_BYTES);
    cb.lmul();
    if (half == 1) {
      cb.aload(s.species);
      cb.invokeinterface(VECTOR_SPECIES, "vectorByteSize", SPECIES_LENGTH);
      cb.i2l();
      cb.ladd();
    }
    if (shift != 0) {
      cb.loadConstant((long) shift * Long.BYTES);
      cb.ladd();
    }
    cb.getstatic(BYTE_ORDER, "LITTLE_ENDIAN", BYTE_ORDER);
    if (!s.epilogue) {
      return;
    }
    cb.aload(s.species);
    if (half == 0) {
      cb.loadConstant(shift);
    } else {
      cb.aload(s.species);
      cb.invokeinterface(VECTOR_SPECIES, "length", SPECIES_LENGTH);
      if (shift != 0) {
        cb.loadConstant(shift);
        cb.iadd();
      }
    }
    cb.iload(s.lanes);
    cb.iconst_1();
    cb.ishl();
    cb.invokeinterface(VECTOR_SPECIES, "indexInRange", INDEX_IN_RANGE);
  }

  /** {@code a.rearrange(shuffle, b)} over the two parked halves of a decimal lane group. */
  private static void emitRearrange(CodeBuilder cb, int[] halves, int shuffle) {
    cb.aload(halves[0]);
    cb.aload(shuffle);
    cb.aload(halves[1]);
    cb.invokevirtual(LONG_VECTOR, "rearrange", REARRANGE_TWO);
  }

  /**
   * The value on the stack, of lane {@code from}, as lane {@code to}: {@code I2L} and
   * {@code L2I}, and the ten conversions with a floating side, part 0, each into the target
   * species of the width the emission bakes. A narrow value is widened once at its load and
   * narrowed once at its store, so a conversion node over one names the lane it is already
   * emitted at and emits nothing, and any other pair is a lowering this emitter has not built.
   * {@code L2F} and {@code L2D} come here at level 3 alone, where x86 has AVX512DQ, the level an
   * aarch64 host resolves to as well; below it they take {@link VarkaConversionLowering}'s
   * forms. {@code F2L} and {@code D2L} have the same rule on x86: here at level 3, and below it
   * the assembly or the truncated magic of {@link VarkaConversionLowering}; {@code F2I} and
   * {@code D2I} are intrinsic from AVX2 up, NaN to 0 and saturating as Java's cast.
   * The one form of the conversion: a long kernel's narrowing store converts through it too
   * ({@code VarkaBodyEmitter.emitNarrowStore}), into the low half of the int species.
   */
  static void emitShapeConversion(
      CodeBuilder cb, Lane from, Lane to, Analysis analysis) {
    if (from == to) {
      return;
    }
    cb.getstatic(VECTOR_OPERATORS, Lane.conversionName(from, to), VO_CONVERSION);
    emitConstantSpecies(cb, to, analysis);
    cb.loadConstant(0);
    cb.invokevirtual(VECTOR, "convertShape", CONVERT_SHAPE);
    cb.checkcast(to.vector);
  }

  /**
   * A narrow column in a kernel driven at the int lane: the group's rows loaded from their own
   * stride into a narrow species and sign-extended into the int species, part 0. The species is
   * the narrow one of the int species' width wherever it exists - as many narrow lanes as the
   * int species has, which is the width {@code convertShape} reads a part from. Where it does
   * not - a byte column at four int lanes would need a 32-bit species - the load reads the next
   * width up, and each of its parts is one int group: the loop computes as many groups an
   * iteration as the load has parts, every group reads the same whole load starting at the
   * iteration's first row, and its own part selects its rows ({@link Slots#rowGroup}). In a loop
   * body the load is whole, like {@link #emitLowHalfLoad}'s; in the epilogue it is under the mask
   * of the species' first {@code lanes} lanes and reads part 0. The offset is
   * {@code (long) i * stride}, a linear function of the induction variable that C2 folds into the
   * address. An epilogue with a baked lane count reads its rows one at a time instead
   * ({@link #emitNarrowRowsLoad}).
   */
  private static void emitNarrowLoad(
      CodeBuilder cb, ColumnRef c, Lane stored, Analysis analysis, Slots s) {
    if (narrowRowsInEpilogue(analysis, s)) {
      emitNarrowRowsLoad(cb, c, stored, Lane.INT, analysis, s, true);
      return;
    }
    if (narrowRowsInBody(analysis, s, stored)) {
      emitNarrowRowsLoad(cb, c, stored, Lane.INT, analysis, s, false);
      return;
    }
    int groups = analysis.narrowGroups();
    // One whole iteration's rows in one species wherever the load has to span more than a
    // group: every narrow lane of the body reads the same rows and each group takes its part.
    int loadLanes =
        groups > 1 ? groups * analysis.lanesOf(Lane.INT) : analysis.widenLanes(stored);
    // A load with more parts than one int group: the loop's every group of an iteration loads
    // the same rows and takes its own part; the epilogue's one group takes part 0.
    boolean parts = groups > 1 && !s.epilogue;
    String species = stored.speciesField(loadLanes);
    cb.getstatic(stored.vector, species, VECTOR_SPECIES);
    cb.aload(s.srcSeg(c.ordinal()));
    cb.iload(s.iVar);
    if (parts) {
      // The iteration's first row, from this group's own: every part is a block of the
      // destination species' lanes, so part 0 of one load is the iteration's first group.
      cb.loadConstant(s.rowGroup * analysis.lanes);
      cb.isub();
    }
    cb.i2l();
    cb.loadConstant(stored.byteStride);
    cb.lmul();
    cb.getstatic(BYTE_ORDER, "LITTLE_ENDIAN", BYTE_ORDER);
    if (s.epilogue) {
      cb.getstatic(stored.vector, species, VECTOR_SPECIES);
      cb.loadConstant(0);
      cb.iload(s.lanes);
      cb.invokeinterface(VECTOR_SPECIES, "indexInRange", INDEX_IN_RANGE);
      cb.invokestatic(stored.vector, "fromMemorySegment", stored.fromMemorySegmentMasked);
    } else {
      cb.invokestatic(stored.vector, "fromMemorySegment", stored.fromMemorySegmentDense);
    }
    cb.getstatic(VECTOR_OPERATORS, stored == Lane.BYTE ? "B2I" : "S2I", VO_CONVERSION);
    emitConstantSpecies(cb, Lane.INT, analysis);
    cb.loadConstant(parts ? s.rowGroup : 0);
    cb.invokevirtual(VECTOR, "convertShape", CONVERT_SHAPE);
    cb.checkcast(Lane.INT.vector);
  }

  /**
   * Whether this body moves a narrow value's rows one at a time rather than as a masked vector:
   * the epilogue of a kernel with a baked lane count, whatever lane drives it. A masked byte or
   * short store, and a masked one's load past a segment's end, have no C2 lowering on x86
   * without AVX512BW ({@code x86.ad} refuses {@code LoadVectorMasked} and
   * {@code StoreVectorMasked} for a subword type there): on AVX2 they run as the Vector API's
   * Java loop, once for every batch the lane count does not divide, and on every batch in a
   * long kernel that converts between lanes, whose loop stops a long lane group early. The width
   * audit's ragged phase reads both (VARKA-550). An epilogue's group holds at most the drive's
   * lane count of rows ({@code emitMixedEpilogue}), so the rows unroll to that count, at most 16
   * since only 2 to 16 lanes are baked: a long lane's or an int lane's, whose values are int
   * vectors, or a narrow lane's, whose values are its own narrow vectors. Without a baked count
   * there is none to unroll to, and the masked form stays: that is every narrow lane at 32 or 64
   * lanes, a byte kernel at 256 and 512 bits and a short one at 512 ({@code VARKA-550.md} 11).
   */
  static boolean narrowRowsInEpilogue(Analysis analysis, Slots s) {
    return s.epilogue && analysis.lanes != 0;
  }

  /**
   * Whether a narrow value in the loop body of a kernel driven at the long lane moves one row at
   * a time as the epilogue moves it: the lane count is baked and the narrow species of twice the
   * long lanes does not exist, as a byte at two long lanes would need a 32-bit one. A column is
   * read so (VARKA-575), and a root stored so, where the masked store it would otherwise take has
   * no lowering without AVX512BW (VARKA-550). The loop stops while a whole group fits, so no row
   * is past the batch and no bound is tested.
   */
  static boolean narrowRowsInBody(Analysis analysis, Slots s, Lane stored) {
    return !s.epilogue
        && analysis.lane.bits == Long.SIZE
        && analysis.lanes != 0
        && Lane.widenLanes(2 * analysis.lanes, stored) != 2 * analysis.lanes;
  }

  /**
   * A narrow column read one row at a time ({@link #narrowRowsInEpilogue},
   * {@link #narrowRowsInBody}): {@code [] -> [vector of into]}, the species of {@code into} this
   * emission bakes, zero, with lane {@code k} replaced by row {@code i + k} for each {@code k}
   * below the drive's lane count, read by {@code VarkaVectorSupport.byteAt} or {@code shortAt},
   * and, when {@code bounded}, zero past the remainder {@code lanes}, as a masked load's inactive
   * lanes read; the loop body's form reads every row. {@code into} is the int lane where the
   * column is widened - in a long kernel the int species of the long width, whose low lanes are
   * the group's - and the column's own lane in a kernel driven at it, whose {@code withLane}
   * takes the {@code int} the read returns as its {@code byte} or {@code short}. The test is on
   * scalars and every path pushes the same vector, so no vector value meets another at a join.
   * {@code withLane} at a constant index is an insert, which C2 lowers on every x86 with SSE4.1.
   */
  private static void emitNarrowRowsLoad(CodeBuilder cb, ColumnRef c, Lane stored, Lane into,
      Analysis analysis, Slots s, boolean bounded) {
    MethodTypeDesc zero = MethodTypeDesc.of(into.vector, VECTOR_SPECIES);
    MethodTypeDesc withLane = MethodTypeDesc.of(into.vector, ConstantDescs.CD_int, into.scalar);
    emitConstantSpecies(cb, into, analysis);
    cb.invokestatic(into.vector, "zero", zero);
    for (int k = 0; k < analysis.lanes; k++) {
      Label read = cb.newLabel();
      Label join = cb.newLabel();
      cb.loadConstant(k);                                       // [v, k]
      if (bounded) {
        cb.iload(s.lanes);
        cb.loadConstant(k);
        cb.if_icmpgt(read);
        cb.loadConstant(0);                                     // [v, k, 0] past the remainder
        cb.goto_(join);
        cb.labelBinding(read);
      }
      cb.aload(s.srcSeg(c.ordinal()));
      cb.iload(s.iVar);
      cb.loadConstant(k);
      cb.iadd();
      cb.i2l();
      cb.loadConstant(stored.byteStride);
      cb.lmul();                                                // (long) (i + k) * stride
      cb.invokestatic(SUPPORT, stored == Lane.BYTE ? "byteAt" : "shortAt", NARROW_AT);
      if (bounded) {
        cb.labelBinding(join);                                  // [v, k, row]
      }
      cb.invokevirtual(into.vector, "withLane", withLane);
    }
  }

  /**
   * {@code IntArith}: the lanewise op, then - in `FAIL` and `NULL` - the overflow check. The check
   * is the standard sign-based test, which needs both operands and the result, and the lanewise
   * call has consumed the operands off the stack by the time the result exists, so all three are
   * parked in {@link Slots#intArithTmp} first. `emitRangeGuard` parks its one value for the same
   * reason.
   *
   * <p>{@code ADD} overflows exactly where the operands share a sign that the result does not:
   * {@code ((a ^ r) & (b ^ r)) < 0}. {@code SUB} overflows where the operands differ in sign
   * and the result differs from the left: {@code ((a ^ b) & (a ^ r)) < 0}. Both are four
   * lanewise ops and a compare, and neither branches.
   *
   * <p>{@code MUL} has no such test: the honest check needs the 64-bit product. At the int lane
   * {@link #emitIntMultiplyOverflowMask} takes its high word from long lanes and compares it with
   * the low word's sign (VARKA-95). At the long lane there is no wider lane, so the compiler
   * declines a checked bigint multiply and only {@code WRAP} reaches here from it. A checked
   * narrow multiply is emitted at the int lane on either arm, where its exact product fits and is
   * range-checked against the narrow lane (below).
   *
   * <p>The narrow lanes check differently, because they overflow at their own width
   * ({@code VARKA-329.md} 4.2, 4.3). A checked narrow node at the int lane - the widened arm,
   * and the arm a tree holding a checked narrow multiply is driven at under either option - has
   * the exact int result of two narrow operands and tests it against the node lane's own range:
   * one compare at each end, then the mode's disposal. On the narrow lane the check is
   * `add != sadd` (`sub != ssub`), the saturating operation being the one the wrap differs from
   * exactly where the exact result leaves the range. A wrapping narrow node on the int lane
   * leaves its int result unreduced where a ring consumer can take it, and reduces it with the
   * shift pair where it cannot ({@link Analysis#wrapAt}).
   *
   * <p>Where the mask goes is what separates the two checked modes. {@code FAIL} folds it into
   * the batch's condemning accumulator through {@link #emitGuardCollect}, so the batch declines
   * and the row engine raises Spark's own error. {@code NULL} clears those lanes from the
   * node's own validity word instead, so the row is null and the batch runs on - which is why
   * `analyze` marks a `NULL` node as one that nulls valid inputs.
   *
   * <p>The {@code FAIL} route inherits {@link #emitGuardCollect}'s untaken-arm cliff, which is the
   * untaken-arm case: the mask is ANDed with the node's word and the epilogue mask but not with an
   * enclosing {@code IfElse}'s condition, and a vector body computes both arms, so a checked node
   * under a {@code CASE} arm condemns the batch from a lane the condition would have sent the other
   * way. Answers stay right - the row engine recomputes the batch - and only the fusion is lost, on
   * exactly the data the check exists for.
   */
  private static void emitIntArith(CodeBuilder cb, IntArith n, boolean dense, Analysis analysis,
      Slots s, Set<VarkaVectorIR> computed) {
    Lane lane = analysis.laneOf(n);
    String op = switch (n.op()) {
      case ADD -> "add";
      case SUB -> "sub";
      case MUL -> "mul";
      case DIV -> "div";
    };
    if (n.laneType().isFloating()) {
      emitFloatingArith(cb, n, op, dense, analysis, s, computed);
      return;
    }
    boolean narrow = n.laneType().isNarrow();
    // Before the scratch-slot test, because the refusal is about the node and not about how
    // this body was configured: with `checkIntOverflow` off there is no scratch, and a checked
    // long multiply would otherwise slip through as a plain wrapping one. The long lane has no
    // correct checked emission for it at all, its test needing a 128-bit product, so "off"
    // cannot mean "the same node, cheaper" there. At the int lane it can: the high word's test
    // (emitIntMultiplyOverflowMask) is the check, and with the switch off a checked int
    // multiply wraps as a checked add does, which is what makes the switch a reference arm.
    if (n.op() == IntOp.MUL && n.mode() != Overflow.WRAP && lane == Lane.LONG) {
      throw VarkaErrors.illegalArgument("a checked multiply has no long-lane overflow test: " + n);
    }
    int[] tmp = s.intArithTmp.get(n);
    if (tmp == null) {
      // WRAP, or the check switched off for the A/B: the plain lanewise op, whose word is the
      // operands' AND like every other null-intolerant binary node. A wrapping narrow node on
      // the int lane leaves its int result unreduced for a ring consumer, and reduces it here
      // where the first consumer that is not one reads it.
      emitAndValidatedOp(cb, n, n.left(), n.right(), op, lane.lanewiseVV, dense,
          analysis, s, computed);
      if (narrow && analysis.wrapAt.contains(n)) {
        emitWrapToNarrow(cb, lane, n.laneType());
      }
      return;
    }
    int a = tmp[0];
    int b = tmp[1];
    int r = tmp[2];
    emitValue(cb, n.left(), dense, analysis, s, computed);
    emitValue(cb, n.right(), dense, analysis, s, computed);
    line(cb, analysis, n);
    cb.dup2();
    cb.invokevirtual(lane.vector, op, lane.lanewiseVV);
    cb.astore(r);
    cb.astore(b);
    cb.astore(a);
    if (!dense && s.ownWord.contains(n)) {
      emitAndWord(cb, s, s.wordRef.get(n), s.wordRef.get(n.left()), s.wordRef.get(n.right()));
    }
    if (narrow) {
      emitNarrowOverflowMask(cb, n, lane, a, b, r, dense, analysis, s);
      cb.aload(r);
      return;
    }
    if (n.op() == IntOp.MUL) {
      emitIntMultiplyOverflowMask(cb, n, a, b, r, dense, analysis, s);
      cb.aload(r);
      return;
    }
    // The two XORs, whose operands differ between ADD and SUB, then the AND and the sign test.
    cb.aload(a);
    cb.getstatic(VECTOR_OPERATORS, "XOR", VO_ASSOCIATIVE);
    cb.aload(n.op() == IntOp.ADD ? r : b);
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryV());
    cb.getstatic(VECTOR_OPERATORS, "AND", VO_ASSOCIATIVE);
    cb.aload(n.op() == IntOp.ADD ? b : a);
    cb.getstatic(VECTOR_OPERATORS, "XOR", VO_ASSOCIATIVE);
    cb.aload(r);
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryV());
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryV());
    cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
    lane.pushScalar(cb, 0);
    cb.invokevirtual(lane.vector, "compare", lane.compareVI);
    emitOverflowMask(cb, n.mode(), n, dense, analysis, s);
    cb.aload(r);
  }

  /**
   * The overflow mask of a checked int multiply, left on the operand stack for
   * {@link #emitOverflowMask}: the operands and the wrapped product are in {@code a}, {@code b}
   * and {@code r} (VARKA-95, the {@code HALVES} form of {@code VARKA-95.md} 2.2).
   *
   * <p>The product overflows exactly where its 64-bit value is not the sign extension of its low
   * word, that is where the high word differs from {@code r >> 31}. The int lanes have no
   * multiply-high, so the high word comes from long lanes: each half of the operands widens with
   * {@code I2L}, the halves multiply in long lanes, exactly, since two ints' product is at most
   * {@code 2^62} in magnitude, a logical shift by 32 keeps the high word in each long's low half,
   * and {@code L2I} narrows it back into the lanes that half came from, the other half's left at
   * zero, so an {@code or} rejoins them, as {@link VarkaDivisionLowering}'s multiply-high division
   * does. C2 emits each long multiply of two sign-extended ints as one {@code vpmuldq}. The shift
   * is logical because only the low 32 bits survive the narrowing, and AVX2 has it for longs. In
   * a kernel driven at a 64-bit lane an int node's live rows are the low half of its species, so
   * part 1 is skipped there; its lanes of the high word are then zero, and the upper lanes of the
   * mask never reach the drive lane or a row's validity bit.
   */
  private static void emitIntMultiplyOverflowMask(CodeBuilder cb, IntArith n, int a, int b,
      int r, boolean dense, Analysis analysis, Slots s) {
    String species = analysis.divider.species();
    int parts = analysis.lane.bits == 64 ? 1 : 2;
    for (int part = 0; part < parts; part++) {
      for (int operand : new int[] {a, b}) {
        cb.aload(operand);
        cb.getstatic(VECTOR_OPERATORS, "I2L", VO_CONVERSION);
        cb.getstatic(LONG_VECTOR, species, VECTOR_SPECIES);
        cb.loadConstant(part);
        cb.invokevirtual(VECTOR, "convertShape", CONVERT_SHAPE);
        cb.checkcast(LONG_VECTOR);
      }
      cb.invokevirtual(LONG_VECTOR, "mul", Lane.LONG.lanewiseVV);
      cb.getstatic(VECTOR_OPERATORS, "LSHR", VO_BINARY);
      cb.loadConstant(32L);
      cb.invokevirtual(LONG_VECTOR, "lanewise", Lane.LONG.integral().lanewiseBinaryI());
      cb.getstatic(VECTOR_OPERATORS, "L2I", VO_CONVERSION);
      cb.getstatic(INT_VECTOR, species, VECTOR_SPECIES);
      cb.loadConstant(-part);
      cb.invokevirtual(VECTOR, "convertShape", CONVERT_SHAPE);
      cb.checkcast(INT_VECTOR);
    }
    if (parts == 2) {
      cb.invokevirtual(INT_VECTOR, "or", Lane.INT.lanewiseVV);
    }
    cb.getstatic(VECTOR_OPERATORS, "NE", VO_COMPARISON);
    cb.aload(r);
    emitShift(cb, "ASHR", 31);
    cb.invokevirtual(INT_VECTOR, "compare", Lane.INT.compareVV);
    emitOverflowMask(cb, n.mode(), n, dense, analysis, s);
  }

  /**
   * {@code IntDivide}: the quotient of two int vectors through the double route, or of two long
   * ones through {@link VarkaLongDivideLowering}, for {@code QUOT} as it stands, and else the
   * remainder from it and {@code pmod}'s correction for {@code PMOD}; then the zero divisor's
   * disposal.
   *
   * <p>For an int remainder the divisor is first moved off {@code -1} to {@code 1} ({@code b + 2}
   * where {@code b == -1}), the one divisor whose quotient can leave the int range; both divide
   * every dividend with remainder 0, and a remainder of 0 passes {@code pmod}'s correction
   * unchanged whatever the divisor's sign. A long quotient by {@code -1} wraps, and its remainder
   * is 0 without the move. A zero divisor is left as it is: its lane's quotient is whatever
   * {@code D2I} makes of an infinity or a NaN, and the lane is nulled or condemns the batch
   * below, so its value is never read. The quotient is
   * {@link VarkaDivisionLowering#emitIntColumnDivide}'s, exact for every other pair, or for two
   * widened narrow operands {@link VarkaDivisionLowering#emitIntFloatDivide}'s, and the remainder
   * {@code a - q * b} wraps as Java's {@code %} does.
   *
   * <p>{@code PMOD} is {@code MathUtils.pmod} without a second division. With {@code t = r + n}
   * and {@code u = t + n}, both wrapping: where {@code r < 0} and {@code t >= 0} the answer is
   * {@code t}, which is {@code r + n} for a positive {@code n} and the wrapped {@code r + n} for
   * a negative one; and where, beyond that, {@code n < 0} and {@code u >= 0}, it is {@code u}, the
   * second division's one subtraction of {@code |n|}; everywhere else it is {@code r}. Each test
   * of two signs is one {@code AND_NOT} and one compare: {@code r < 0 && t >= 0} is
   * {@code (r & ~t) < 0}. {@code VARKA-30.md}'s decisions record the derivation, and
   * {@code int_divide.smt2} is owed the proof.
   *
   * <p>Four locals hold the operands, the remainder and the sum, so no value is computed twice;
   * the long quotient has more of its own.
   */
  private static void emitIntDivide(CodeBuilder cb, IntDivide n, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    Lane lane = analysis.laneOf(n);
    int[] tmp = s.intDivideTmp.get(n);
    int a = tmp[0];
    int b = tmp[1];
    int r = tmp[2];
    int t = tmp[3];
    emitValue(cb, n.dividend(), dense, analysis, s, computed);
    emitValue(cb, n.divisor(), dense, analysis, s, computed);
    line(cb, analysis, n);
    if (n.kind() != DivKind.QUOT && lane == Lane.INT) {
      // b + 2 where b == -1: the masked broadcast add. A quotient keeps its -1, whose one
      // out-of-range pair saturates (DivKind).
      cb.dup();                                                 // [a, b, b]
      cb.getstatic(VECTOR_OPERATORS, "EQ", VO_COMPARISON);
      lane.pushScalar(cb, -1);
      cb.invokevirtual(lane.vector, "compare", lane.compareVI); // [a, b, b == -1]
      lane.pushScalar(cb, 2);
      cb.swap();
      cb.invokevirtual(lane.vector, "add", lane.lanewiseVIMasked);
    }
    cb.astore(b);
    cb.astore(a);
    if (!dense && s.ownWord.contains(n)) {
      emitAndWord(cb, s, s.wordRef.get(n), s.wordRef.get(n.dividend()),
          s.wordRef.get(n.divisor()));
    }
    if (lane == Lane.LONG) {
      analysis.reach(VarkaEmitMechanism.DIVIDE_VALUE_LONG);
      VarkaLongDivideLowering.emit(cb, analysis.divider.species(), tmp);
    } else if (n.floatRoute()) {
      analysis.reach(VarkaEmitMechanism.DIVIDE_VALUE_FLOAT);
      // One divide at the int species' own count, whatever lane drives the kernel.
      VarkaDivisionLowering.emitIntFloatDivide(cb, lane, analysis.divider.species(), a, b);
    } else {
      analysis.reach(VarkaEmitMechanism.DIVIDE_VALUE_DOUBLE);
      // A kernel driven at a 64-bit lane holds its rows in the int vector's low half, so only that
      // half is divided. The zero test below still reads the whole of the divisor's vector, and
      // misses no live row and takes no row above the group: the accumulator keeps the low half of
      // an int-lane mask (emitGuardCollect), and a NULL division's word holds the group's bits.
      int parts = analysis.lane.bits == Long.SIZE ? 1 : 2;
      VarkaDivisionLowering.emitIntColumnDivide(cb, lane, analysis.divider.species(), a, b, parts);
    }
    if (n.kind() == DivKind.QUOT) {
      emitIntDivideZero(cb, n, b, dense, analysis, s);
      return;
    }
    cb.aload(b);
    cb.invokevirtual(lane.vector, "mul", lane.lanewiseVV);      // [q * b]
    cb.aload(a);
    cb.swap();
    cb.invokevirtual(lane.vector, "sub", lane.lanewiseVV);      // [r]
    if (n.kind() == DivKind.PMOD) {
      cb.astore(r);
      cb.aload(r);
      cb.aload(b);
      cb.invokevirtual(lane.vector, "add", lane.lanewiseVV);
      cb.astore(t);                                             // t = r + n
      cb.aload(r);
      cb.getstatic(VECTOR_OPERATORS, "AND_NOT", VO_BINARY);
      cb.aload(t);
      cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryV());
      cb.astore(a);                                             // a = r & ~t
      cb.aload(r);
      cb.aload(t);
      cb.aload(a);
      cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
      lane.pushScalar(cb, 0);
      cb.invokevirtual(lane.vector, "compare", lane.compareVI);
      cb.invokevirtual(lane.vector, "blend", lane.blend);      // [r < 0 && t >= 0 ? t : r]
      cb.aload(t);
      cb.aload(b);
      cb.invokevirtual(lane.vector, "add", lane.lanewiseVV);
      cb.astore(t);                                             // t = u = r + n + n
      cb.aload(t);                                              // [res, u]
      cb.aload(b);
      cb.getstatic(VECTOR_OPERATORS, "AND_NOT", VO_BINARY);
      cb.aload(t);
      cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryV());
      cb.aload(a);
      cb.invokevirtual(lane.vector, "and", lane.lanewiseVV);   // [res, u, n & ~u & r & ~t]
      cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
      lane.pushScalar(cb, 0);
      cb.invokevirtual(lane.vector, "compare", lane.compareVI);
      cb.invokevirtual(lane.vector, "blend", lane.blend);      // [pmod(a, b)]
    }
    emitIntDivideZero(cb, n, b, dense, analysis, s);
  }

  /**
   * {@code [v] -> [v]}, an {@link IntDivide}'s zero divisor disposed of by its mode: the local
   * {@code b}, the divisor moved off {@code -1} or not, is 0 exactly where the divisor is.
   */
  private static void emitIntDivideZero(CodeBuilder cb, IntDivide n, int b, boolean dense,
      Analysis analysis, Slots s) {
    if (n.mode() == Overflow.WRAP) {
      return;
    }
    Lane lane = analysis.laneOf(n);
    cb.aload(b);
    cb.getstatic(VECTOR_OPERATORS, "EQ", VO_COMPARISON);
    lane.pushScalar(cb, 0);
    cb.invokevirtual(lane.vector, "compare", lane.compareVI);
    if (n.checksOverflow()) {
      // Or Long.MIN_VALUE by -1, whose quotient is no long.
      cb.aload(s.intDivideTmp.get(n)[0]);
      cb.getstatic(VECTOR_OPERATORS, "EQ", VO_COMPARISON);
      cb.loadConstant(Long.MIN_VALUE);
      cb.invokevirtual(lane.vector, "compare", lane.compareVI);
      cb.aload(b);
      cb.getstatic(VECTOR_OPERATORS, "EQ", VO_COMPARISON);
      cb.loadConstant(-1L);
      cb.invokevirtual(lane.vector, "compare", lane.compareVI);
      cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
      cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
    }
    emitOverflowMask(cb, n.mode(), n, dense, analysis, s);
  }

  /**
   * A {@link PairRemainder}: one word of the remainder of two 128-bit lane pairs, left on the
   * operand stack.
   *
   * <p>The first visit of either word in a body emits and parks the four operand words and runs
   * {@link VarkaPairRemainderLowering}, which parks both answer words and the zero divisors'
   * mask; every later visit reads its parked word ({@link Slots#remainderComputed}). Each word
   * takes its own validity: the AND of the operands' words, which the mode's zero test narrows
   * or condemns the batch by, so a zero divisor nulls both words.
   */
  // A RemainderLocal's ordinal is its place in the block of locals.
  @SuppressWarnings("EnumOrdinal")
  private static void emitPairRemainder(CodeBuilder cb, PairRemainder n, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    if (analysis.laneOf(n) != Lane.LONG || analysis.lane != Lane.LONG) {
      throw VarkaErrors.illegalState("a pair remainder in a " + analysis.lane + " emission: "
          + VarkaVectorIR.canonicalBrief(n));
    }
    int[] tmp = s.remainderTmp.get(n.low());
    if (tmp == null) {
      throw VarkaErrors.illegalState("a pair remainder with no locals planned: "
          + VarkaVectorIR.canonicalBrief(n));
    }
    if (s.remainderComputed.add(n.low())) {
      // The operands go to the block's first four locals, XL to YH.
      VarkaVectorIR[] operands = VarkaVectorIR.childrenOf(n);
      for (int k = 0; k < operands.length; k++) {
        emitValue(cb, operands[k], dense, analysis, s, computed);
        cb.astore(tmp[k]);
      }
      line(cb, analysis, n);
      VarkaPairRemainderLowering.emit(cb, n.kind(), tmp);
    } else {
      line(cb, analysis, n);
    }
    if (!dense && s.ownWord.contains(n)) {
      loadWord(cb, s, s.wordRef.get(n.xLo()));
      for (VarkaVectorIR operand : List.of(n.xHi(), n.yLo(), n.yHi())) {
        loadWord(cb, s, s.wordRef.get(operand));
        cb.land();
      }
      storeWord(cb, s, s.wordRef.get(n));
    }
    if (n.mode() != Overflow.WRAP) {
      cb.aload(tmp[RemainderLocal.ZEROS.ordinal()]);
      emitOverflowMask(cb, n.mode(), n, dense, analysis, s);
    }
    cb.aload(tmp[(n.word() == VarkaVectorIR.Word.LOW ? RemainderLocal.RL
        : RemainderLocal.RH).ordinal()]);
  }

  /**
   * {@code IntArith} at a floating lane: the lanewise IEEE operation, the operands in Spark's
   * order and no rewrite, so the answer is Java's operator's bits on every lane. Only a division
   * in {@code FAIL} or {@code NULL} tests anything: its divisor's {@code y == 0.0}, the IEEE
   * compare that holds at both zeros and never at NaN, which is Spark's {@code DivModLike}
   * test. The divisor is kept under the quotient by a {@code dup_x1} rather than parked in a
   * local: {@code [x, y] -> [y, x, y] -> [y, q] -> [q, y]}, and the compare consumes the copy.
   * The mask then goes to the mode's disposal as an overflow's does, {@code FAIL} into the
   * batch's condemning accumulator ANDed with the node's word, so a null dividend over a zero
   * divisor does not condemn, and {@code NULL} out of the node's own word. The test is
   * unconditional: {@code checkIntOverflow} is about integer overflow and reaches no floating
   * node.
   */
  private static void emitFloatingArith(CodeBuilder cb, IntArith n, String op, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    Lane lane = analysis.laneOf(n);
    if (n.mode() == Overflow.WRAP) {
      emitAndValidatedOp(cb, n, n.left(), n.right(), op, lane.lanewiseVV, dense, analysis, s,
          computed);
      return;
    }
    if (n.op() != IntOp.DIV) {
      throw VarkaErrors.illegalArgument("a floating " + n.op() + " has no checked form: " + n);
    }
    emitValue(cb, n.left(), dense, analysis, s, computed);
    emitValue(cb, n.right(), dense, analysis, s, computed);
    line(cb, analysis, n);
    cb.dup_x1();
    cb.invokevirtual(lane.vector, op, lane.lanewiseVV);
    cb.swap();
    if (!dense && s.ownWord.contains(n)) {
      emitAndWord(cb, s, s.wordRef.get(n), s.wordRef.get(n.left()), s.wordRef.get(n.right()));
    }
    boolean faulty = analysis.options.floatingFault()
        == VarkaEmitOptions.FloatingFault.DIVISOR_POSITIVE_ZERO_ONLY;
    if (faulty) {
      cb.dup();                                           // [q, y, y]
    }
    cb.getstatic(VECTOR_OPERATORS, "EQ", VO_COMPARISON);
    if (lane == Lane.DOUBLE) {
      cb.loadConstant(0.0d);
    } else {
      cb.loadConstant(0.0f);
    }
    cb.invokevirtual(lane.vector, "compare", lane.compareVI);
    if (faulty) {
      // The planted fault: the zero test without -0.0, its sign bit's lanes taken out.
      cb.swap();                                          // [q, eq, y]
      cb.getstatic(VECTOR_OPERATORS, "IS_NEGATIVE", VO_TEST);
      cb.invokevirtual(lane.vector, "test", VECTOR_TEST);
      cb.invokevirtual(VECTOR_MASK, "andNot", MASK_BINARY);
    }
    emitOverflowMask(cb, n.mode(), n, dense, analysis, s);
  }

  /**
   * {@code MathUnary}: the function's lanewise operator, whose bits are {@code Math}'s on every
   * input, or for a per-lane call ({@link MathFn#laneCall}) {@link #emitMathLaneCall}. The word
   * is the operand's, since nothing here nulls a lane.
   */
  private static void emitMathUnary(CodeBuilder cb, MathUnary n, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    if (s.strip && analysis.stripPlan().containsKey(n)) {
      // The scalar strip's result, which an earlier stage of the chunk wrote to the call's plane.
      line(cb, analysis, n);
      VarkaStripEmitter.emitResultLoad(cb, analysis.stripPlan().get(n), analysis, s);
      return;
    }
    emitValue(cb, n.child(), dense, analysis, s, computed);
    line(cb, analysis, n);
    Lane lane = analysis.laneOf(n);
    if (n.fn().laneCall()) {
      emitMathLaneCall(cb, n.fn(), lane, analysis);
      return;
    }
    String operator = switch (n.fn()) {
      case SQRT -> "SQRT";
      case SIN, COS, TAN, ASIN, ACOS, ATAN, EXP, EXPM1, LOG, LOG10, LOG1P, CBRT, SINH, COSH,
           TANH, POW, ATAN2 ->
          throw VarkaErrors.illegalState(n.fn() + " is a per-lane call");
    };
    cb.getstatic(VECTOR_OPERATORS, operator, VO_UNARY);
    cb.invokevirtual(lane.vector, "lanewise", MethodTypeDesc.of(lane.vector, VO_UNARY));
  }

  /**
   * {@code Fma}: {@code a.fma(b, c)}, the operands pushed in their order, one rounding. In the
   * masked body a node that owns its word stores the three operands' AND.
   */
  private static void emitFma(CodeBuilder cb, Fma n, boolean dense, Analysis analysis, Slots s,
      Set<VarkaVectorIR> computed) {
    emitValue(cb, n.a(), dense, analysis, s, computed);
    emitValue(cb, n.b(), dense, analysis, s, computed);
    emitValue(cb, n.c(), dense, analysis, s, computed);
    line(cb, analysis, n);
    Lane lane = analysis.laneOf(n);
    cb.invokevirtual(lane.vector, "fma", MethodTypeDesc.of(lane.vector, VECTOR, VECTOR));
    if (!dense && s.ownWord.contains(n)) {
      loadWord(cb, s, s.wordRef.get(n.a()));
      loadWord(cb, s, s.wordRef.get(n.b()));
      cb.land();
      loadWord(cb, s, s.wordRef.get(n.c()));
      cb.land();
      storeWord(cb, s, s.wordRef.get(n));
    }
  }

  /**
   * {@code TableLookup}: lane {@code k} is {@code table[index[k]]}, the table the class's static
   * {@code double[]}. The index is first clamped into the table unless the node's index is in
   * range on every lane ({@link TableLookup#indexIsTotal}): a guard checks live lanes only, and
   * a dead lane's index, a null row's or an epilogue's padding, is anything, which both forms
   * would read. The gather spills the clamped vector to the thread's {@code int[]} and loads
   * through it, {@code DoubleVector.fromArray(species, table, 0, spill, 0)}; the per-lane form
   * keeps the vector in a local and loads {@code table[index.lane(k)]} into lane {@code k} of a
   * zero vector, unrolled over the baked lane count the kernel plan requires of it. The word is
   * the index's: nothing here nulls a lane.
   */
  private static void emitTableLookup(CodeBuilder cb, TableLookup n, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    emitValue(cb, n.index(), dense, analysis, s, computed);
    line(cb, analysis, n);
    if (!n.indexIsTotal()) {
      cb.loadConstant(0);
      cb.invokevirtual(INT_VECTOR, "max", Lane.INT.lanewiseVI);
      cb.loadConstant(n.table().size() - 1);
      cb.invokevirtual(INT_VECTOR, "min", Lane.INT.lanewiseVI);
    }
    ClassDesc doubleArray = ConstantDescs.CD_double.arrayType();
    ClassDesc intArray = ConstantDescs.CD_int.arrayType();
    String table = analysis.lookupTables.get(n.table());
    if (analysis.lookupGathers()) {
      cb.aload(s.lookupSpill);
      cb.iconst_0();
      cb.invokevirtual(INT_VECTOR, "intoArray",
          MethodTypeDesc.of(ConstantDescs.CD_void, intArray, ConstantDescs.CD_int));
      emitConstantSpecies(cb, Lane.DOUBLE, analysis);
      cb.getstatic(analysis.owner, table, doubleArray);
      cb.iconst_0();
      cb.aload(s.lookupSpill);
      cb.iconst_0();
      cb.invokestatic(DOUBLE_VECTOR, "fromArray", MethodTypeDesc.of(DOUBLE_VECTOR,
          VECTOR_SPECIES, doubleArray, ConstantDescs.CD_int, intArray, ConstantDescs.CD_int));
      return;
    }
    if (analysis.lanes == 0) {
      throw VarkaErrors.illegalState("a per-lane table lookup needs a baked lane count");
    }
    cb.astore(s.lookupIndex);
    emitConstantSpecies(cb, Lane.DOUBLE, analysis);
    cb.invokestatic(DOUBLE_VECTOR, "zero",
        MethodTypeDesc.of(DOUBLE_VECTOR, VECTOR_SPECIES));
    for (int k = 0; k < analysis.lanes; k++) {
      cb.loadConstant(k);
      cb.getstatic(analysis.owner, table, doubleArray);
      cb.aload(s.lookupIndex);
      cb.loadConstant(k);
      cb.invokevirtual(INT_VECTOR, "lane",
          MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_int));
      cb.daload();
      cb.invokevirtual(DOUBLE_VECTOR, "withLane", DOUBLE_WITH_LANE);
    }
  }

  /**
   * A per-lane call: {@code [v] -> [r]}, each lane {@code k} of the double vector {@code r} being
   * {@code fn(v.lane(k))}, the scalar method Spark's code calls, so the bits are that method's on
   * every input. The loop is unrolled over the baked lane count, which the kernel plan requires
   * of a kernel holding a call ({@code VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL}): {@code lane}
   * and {@code withLane} at a constant index are an extract and an insert. Every lane is read
   * from {@code v}, which is never written: the result {@code r} starts as the same reference
   * and is the only vector {@code withLane} replaces, so no call's argument waits on another
   * call's result and the core can overlap the calls, as it does stock Spark's. Per lane, from
   * {@code [v, r]}: both copied, the copy of {@code r} dropped, {@code v[k]} read, the call, then
   * {@code r.withLane(k, result)} with the double moved under its index by {@code dup_x2} and
   * {@code pop}. No local is taken.
   *
   * <p>Every lane is called, a null lane's or a padding lane's too; the call is pure and the
   * validity word discards what such a lane answers, so the answer is unchanged, and a lane's
   * time is the call's whatever it holds.
   */
  private static void emitMathLaneCall(CodeBuilder cb, MathFn fn, Lane lane, Analysis analysis) {
    if (lane != Lane.DOUBLE || analysis.lanes == 0 || analysis.lane.bits != Long.SIZE) {
      throw VarkaErrors.illegalState("a per-lane " + fn + " needs a double vector at a baked "
          + "lane count of a 64-bit drive lane, not " + lane + " at " + analysis.lanes);
    }
    String called =
        analysis.options.floatingFault() == VarkaEmitOptions.FloatingFault.MATH_OTHER_CLASS
            ? otherClass(fn.owner()) : fn.owner();
    ClassDesc owner = ClassDesc.ofInternalName(called);
    cb.dup();                                                   // [v, r]
    for (int k = 0; k < analysis.lanes; k++) {
      cb.dup2();                                                // [v, r, v, r]
      cb.pop();                                                 // [v, r, v]
      cb.loadConstant(k);
      cb.invokevirtual(lane.vector, "lane", DOUBLE_LANE);       // [v, r, v[k]]
      cb.invokestatic(owner, fn.method(), DOUBLE_FN);           // [v, r, fn(v[k])]
      cb.loadConstant(k);                                       // [v, r, x, k]
      cb.dup_x2();                                              // [v, r, k, x, k]
      cb.pop();                                                 // [v, r, k, x]
      cb.invokevirtual(lane.vector, "withLane", DOUBLE_WITH_LANE);  // [v, r']
    }
    cb.swap();                                                  // [r, v]
    cb.pop();                                                   // [r]
  }

  /**
   * {@code MathBinary}: {@code [] -> [r]}, each lane {@code k} of {@code r} the scalar
   * {@code fn(a.lane(k), b.lane(k))} Spark's code calls, unrolled over the baked lane count as
   * {@link #emitMathLaneCall} is. Both operands go to scratch locals and every lane is read from
   * them untouched, the result starting as {@code a}'s reference and being the only vector
   * {@code withLane} replaces, so the calls do not wait on one another. Null-intolerant, so a
   * node that owns its word stores the operands' AND; a null lane is called too, the call being
   * pure.
   */
  private static void emitMathBinary(CodeBuilder cb, MathBinary n, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    if (s.strip && analysis.stripPlan().containsKey(n)) {
      line(cb, analysis, n);
      VarkaStripEmitter.emitResultLoad(cb, analysis.stripPlan().get(n), analysis, s);
      return;
    }
    int[] tmp = Objects.requireNonNull(s.binaryTmp.get(n), "the call's operand locals");
    emitValue(cb, n.left(), dense, analysis, s, computed);
    cb.astore(tmp[0]);
    emitValue(cb, n.right(), dense, analysis, s, computed);
    cb.astore(tmp[1]);
    line(cb, analysis, n);
    Lane lane = analysis.laneOf(n);
    if (lane != Lane.DOUBLE || analysis.lanes == 0 || analysis.lane.bits != Long.SIZE) {
      throw VarkaErrors.illegalState("a per-lane " + n.fn() + " needs a double vector at a "
          + "baked lane count of a 64-bit drive lane, not " + lane + " at " + analysis.lanes);
    }
    String called =
        analysis.options.floatingFault() == VarkaEmitOptions.FloatingFault.MATH_OTHER_CLASS
            ? otherClass(n.fn().owner()) : n.fn().owner();
    ClassDesc owner = ClassDesc.ofInternalName(called);
    cb.aload(tmp[0]);                                           // [r]
    for (int k = 0; k < analysis.lanes; k++) {
      cb.aload(tmp[0]);
      cb.loadConstant(k);
      cb.invokevirtual(lane.vector, "lane", DOUBLE_LANE);       // [r, x]
      cb.aload(tmp[1]);
      cb.loadConstant(k);
      cb.invokevirtual(lane.vector, "lane", DOUBLE_LANE);       // [r, x, y]
      cb.invokestatic(owner, n.fn().method(), DOUBLE_FN2);      // [r, z]
      cb.loadConstant(k);                                       // [r, z, k]
      cb.dup_x2();                                              // [r, k, z, k]
      cb.pop();                                                 // [r, k, z]
      cb.invokevirtual(lane.vector, "withLane", DOUBLE_WITH_LANE);  // [r']
    }
    if (!dense && s.ownWord.contains(n)) {
      emitAndWord(cb, s, s.wordRef.get(n), s.wordRef.get(n.left()), s.wordRef.get(n.right()));
    }
  }

  /**
   * {@code MathFinish}: {@code [] -> [r]}, the vector {@code r} whose lane {@code k} is the scalar
   * {@code fn(left.lane(k), right.lane(k))}, or {@code fn(left.lane(k))} for a one-operand
   * {@code fn}, where the finish's condition is known true and the
   * vector is valid, and the vector's own lane elsewhere. The operands go to scratch locals, so
   * the vector rides on the stack as the accumulator the calls rebuild, and every lane index is a
   * constant (a finish at a variable index boxes in the library). The calling lanes are one
   * {@code long}: the dense body's condition mask (every lane is valid there), the masked body's
   * known-true word ANDed with the vector's word, so a lane whose vector is null is never
   * called. A batch with no such lane pays one compare and one branch. No word is stored: the
   * node's word is the vector's.
   */
  private static void emitMathFinish(CodeBuilder cb, MathFinish n, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    int[] tmp = Objects.requireNonNull(s.finishTmp.get(n), "the finish's scratch locals");
    emitCond(cb, n.rare(), dense, analysis, s, computed);
    emitValue(cb, n.left(), dense, analysis, s, computed);
    cb.astore(tmp[1]);                                          // []
    if (n.fn().binary()) {
      emitValue(cb, n.right(), dense, analysis, s, computed);
      cb.astore(tmp[2]);                                        // []
    }
    emitValue(cb, n.vector(), dense, analysis, s, computed);    // [acc]
    line(cb, analysis, n);
    Lane lane = analysis.laneOf(n);
    if (lane != Lane.DOUBLE || analysis.lanes == 0 || analysis.lane.bits != Long.SIZE) {
      throw VarkaErrors.illegalState("a finish of " + n.fn() + " needs a double vector at a "
          + "baked lane count of a 64-bit drive lane, not " + lane + " at " + analysis.lanes);
    }
    String called =
        analysis.options.floatingFault() == VarkaEmitOptions.FloatingFault.MATH_OTHER_CLASS
            ? otherClass(n.fn().owner()) : n.fn().owner();
    ClassDesc owner = ClassDesc.ofInternalName(called);
    if (dense) {
      cb.aload(s.condMask.get(n.rare()));
      cb.invokevirtual(VECTOR_MASK, "toLong", TO_LONG);
    } else {
      cb.lload(s.kt.get(n.rare()));                             // known true
      loadWord(cb, s, s.wordRef.get(n.vector()));               // and the vector valid
      cb.land();
    }
    cb.lstore(tmp[0]);                                          // [acc]
    Label done = cb.newLabel();
    cb.lload(tmp[0]);
    cb.lconst_0();
    cb.lcmp();
    cb.ifeq(done);                                              // no rare lane: one branch
    for (int k = 0; k < analysis.lanes; k++) {
      Label skip = cb.newLabel();
      cb.lload(tmp[0]);
      cb.loadConstant(1L << k);
      cb.land();
      cb.lconst_0();
      cb.lcmp();
      cb.ifeq(skip);                                            // [acc]
      cb.aload(tmp[1]);
      cb.loadConstant(k);
      cb.invokevirtual(lane.vector, "lane", DOUBLE_LANE);       // [acc, x]
      if (n.fn().binary()) {
        cb.aload(tmp[2]);
        cb.loadConstant(k);
        cb.invokevirtual(lane.vector, "lane", DOUBLE_LANE);     // [acc, x, y]
        cb.invokestatic(owner, n.fn().method(), DOUBLE_FN2);    // [acc, r]
      } else {
        cb.invokestatic(owner, n.fn().method(), DOUBLE_FN);     // [acc, r]
      }
      cb.loadConstant(k);                                       // [acc, r, k]
      cb.dup_x2();                                              // [acc, k, r, k]
      cb.pop();                                                 // [acc, k, r]
      cb.invokevirtual(lane.vector, "withLane", DOUBLE_WITH_LANE);  // [acc']
      cb.labelBinding(skip);
    }
    cb.labelBinding(done);                                      // [r]
  }

  /** The other of {@code java.lang.Math} and {@code StrictMath}, for the planted fault. */
  static String otherClass(String owner) {
    return owner.equals("java/lang/Math") ? "java/lang/StrictMath" : "java/lang/Math";
  }

  /**
   * {@code CanonicalFloat}: {@code blend(x + 0.0, NaN, isNaN(x))}, the lane's canonical NaN a
   * scalar the blend broadcasts. The class file writes a float or double constant through
   * {@code floatToIntBits} or {@code doubleToLongBits}, so the pushed NaN is the canonical one.
   * The word is the operand's, since nothing here nulls a lane. Under the planted fault
   * {@link VarkaEmitOptions.FloatingFault#CANONICAL_ZERO_DROPPED} the add is left out, so
   * {@code -0.0} keeps its sign.
   */
  private static void emitCanonicalFloat(CodeBuilder cb, CanonicalFloat n, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    int x = Objects.requireNonNull(s.canonTmp.get(n), "the node's scratch local")[0];
    emitValue(cb, n.child(), dense, analysis, s, computed);
    line(cb, analysis, n);
    Lane lane = analysis.laneOf(n);
    cb.astore(x);                                               // []
    cb.aload(x);
    if (analysis.options.floatingFault()
        != VarkaEmitOptions.FloatingFault.CANONICAL_ZERO_DROPPED) {
      lane.pushZero(cb);
      cb.invokevirtual(lane.vector, "add", lane.lanewiseVI);   // [x + 0.0]
    }
    lane.pushNaN(cb, n);
    emitIsNaN(cb, lane, x);                                     // [x + 0.0, NaN, isNaN(x)]
    cb.invokevirtual(lane.vector, "blend", lane.lanewiseVIMasked);
  }

  /**
   * The overflow mask of a checked narrow arithmetic node, left on the operand stack for
   * {@link #emitOverflowMask}: the operands and the result are in {@code a}, {@code b} and
   * {@code r}.
   *
   * <p>At the int lane the result is exact, so the mask is the two compares against the node
   * lane's own range. On the narrow lane it is the saturating difference - {@code add != sadd},
   * {@code sub != ssub} - one lanewise op, one compare. {@code MUL} never takes the second form:
   * its tree is driven at the int lane for exactly this reason
   * ({@code VarkaVectorIR#holdsCheckedNarrowMultiply}), so reaching there is a bug in the lane
   * decision rather than a node to lower.
   */
  private static void emitNarrowOverflowMask(CodeBuilder cb, IntArith n, Lane lane, int a, int b,
      int r, boolean dense, Analysis analysis, Slots s) {
    if (!lane.isNarrow()) {
      Lane of = Lane.of(n.laneType());
      cb.aload(r);
      cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
      lane.pushScalar(cb, of.mostNegative());
      cb.invokevirtual(lane.vector, "compare", lane.compareVI);
      cb.aload(r);
      cb.getstatic(VECTOR_OPERATORS, "GT", VO_COMPARISON);
      lane.pushScalar(cb, of.mostPositive());
      cb.invokevirtual(lane.vector, "compare", lane.compareVI);
      cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
    } else {
      if (n.op() == IntOp.MUL) {
        throw VarkaErrors.illegalArgument(
            "a checked narrow multiply is emitted at the int lane: " + n);
      }
      cb.aload(a);
      cb.aload(b);
      cb.getstatic(VECTOR_OPERATORS, n.op() == IntOp.ADD ? "SADD" : "SSUB", VO_BINARY);
      cb.swap();
      cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryV());
      cb.aload(r);
      cb.getstatic(VECTOR_OPERATORS, "NE", VO_COMPARISON);
      cb.swap();
      cb.invokevirtual(lane.vector, "compare", lane.compareVV);
    }
    emitOverflowMask(cb, n.mode(), n, dense, analysis, s);
  }

  /**
   * Reduces the value on the stack from the lane it is emitted at to {@code type}'s width and
   * sign-extends it back: a shift left by the spare bits of that lane and an arithmetic shift
   * right by the same count. From the int lane that pair is Spark's wrap at the narrow width
   * ({@code signExtend(r mod 2^w)}, which {@code narrow_wrap.smt2} checks over every pair of
   * narrow values); the int lane's own 32-bit wraparound cannot change the answer, because
   * reducing mod 2^8 or 2^16 and then reducing mod 2^32 first agree. From the narrow lane itself
   * there is nothing to do - the lane operation already wrapped - so the pair is skipped rather
   * than emitted with a zero count.
   */
  private static void emitWrapToNarrow(CodeBuilder cb, Lane lane, VarkaVectorIR.LaneType type) {
    int shift = lane.bits - Lane.of(type).bits;
    if (shift == 0) {
      return;
    }
    cb.getstatic(VECTOR_OPERATORS, "LSHL", VO_BINARY);
    cb.loadConstant(shift);
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryI());
    cb.getstatic(VECTOR_OPERATORS, "ASHR", VO_BINARY);
    cb.loadConstant(shift);
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryI());
  }

  /**
   * {@code IntNeg}, emitted as the lanewise {@code NEG}, one subtract from zero, on every lane: a
   * multiply by -1 agrees with it on every lane, the lane's minimum ({@link Integer#MIN_VALUE},
   * {@link Long#MIN_VALUE}) included, where both return the input, but costs a multiply - eight
   * instructions on x86's byte lanes, which have no byte multiply, and an emulated sequence on an
   * AVX2 host's long lane, which has no 64-bit multiply. The overflowing value, the lane's minimum,
   * is the whole of the overflow test, so the check is one compare rather than the four ops
   * {@link #emitIntArith} needs, and it reads the operand rather than the result - no scratch slot
   * at all.
   *
   * <p>A narrow negation tests its operand against its own lane's minimum, which is the node's
   * and not the emitted lane's: under the widened arm the value is an int in the int lane, but
   * {@code -(-128Y)} is the value that overflows, not {@code -Integer.MIN_VALUE}. A wrapping
   * narrow negation on the int lane is the int negate of the exact operand, which for
   * {@code -128} is 128 rather than -128, so it reduces where a consumer cannot take the
   * unreduced value. A narrow {@code abs} is the same node with the lanewise {@code ABS}: the
   * same check on the same operand, and at the int lane a reduction of its own result wherever
   * it is read ({@link Analysis#wrapAt}). A long-lane {@code abs} is a decimal's, which wraps, or
   * a bigint's, checked under ANSI by the negation's compare: by default a compare with zero, a
   * negation and a blend, and the lanewise {@code ABS} under {@code decimalAbsLanewise}. An int
   * {@code abs} is the lanewise {@code ABS}, checked the same way.
   */
  private static void emitIntNeg(CodeBuilder cb, IntNeg n, boolean dense, Analysis analysis,
      Slots s, Set<VarkaVectorIR> computed) {
    Lane lane = analysis.laneOf(n);
    emitValue(cb, n.child(), dense, analysis, s, computed);
    line(cb, analysis, n);
    // The refusal map decides, so the emitted check and the planner's accumulator cannot disagree.
    boolean checked = analysis.refusals.get(n) == Analysis.Refusal.INT_OVERFLOW;
    if (checked) {
      cb.dup();
      cb.getstatic(VECTOR_OPERATORS, "EQ", VO_COMPARISON);
      lane.pushScalar(cb, Lane.of(n.laneType()).mostNegative());
      cb.invokevirtual(lane.vector, "compare", lane.compareVI);
      emitOverflowMask(cb, n.mode(), n, dense, analysis, s);
    }
    // An int abs is the lanewise ABS, intrinsic on an AVX2 host (vpabsd): its wrap of the
    // minimum is Math.abs's, so it falls through to the lanewise form below, after the check.
    if (n.abs() && n.laneType() == VarkaVectorIR.LaneType.INT && n.mode() == Overflow.NULL) {
      throw VarkaErrors.illegalArgument("an int abs is wrapping or checked: " + n);
    }
    if (n.abs() && n.laneType() == VarkaVectorIR.LaneType.LONG) {
      // A long abs is a decimal's, which wraps, or a bigint's (VARKA-104), checked under ANSI
      // by the negation's compare above. try_abs guards its operand, so NULL never reaches here.
      if (n.mode() == Overflow.NULL) {
        throw VarkaErrors.illegalArgument("a long abs is wrapping or checked: " + n);
      }
      if (!analysis.options.decimalAbsLanewise()) {
        // x < 0 ? -x : x as x.blend(x.neg(), x.compare(LT, 0)): the compare and the blend are
        // intrinsic at 256 and 512 bits on every x86 host, where the lanewise ABS needs AVX-512.
        cb.dup();
        cb.dup();
        cb.getstatic(VECTOR_OPERATORS, "NEG", VO_UNARY);
        cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseUnary());
        cb.swap();
        cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
        lane.pushScalar(cb, 0L);
        cb.invokevirtual(lane.vector, "compare", lane.compareVI);
        cb.invokevirtual(lane.vector, "blend", lane.blend);
        return;
      }
    }
    cb.getstatic(VECTOR_OPERATORS, n.abs() ? "ABS" : "NEG", VO_UNARY);
    // A floating lane's NEG and ABS flip and clear the sign bit, NaN included.
    cb.invokevirtual(lane.vector, "lanewise", n.laneType().isFloating()
        ? MethodTypeDesc.of(lane.vector, VO_UNARY) : lane.integral().lanewiseUnary());
    if (n.laneType().isNarrow() && analysis.wrapAt.contains(n)) {
      emitWrapToNarrow(cb, lane, n.laneType());
    }
  }

  /**
   * {@code BitOp}: one {@code lanewise} by the operator, the right operand a vector whether it is
   * a column or a broadcast literal, so a shift by a literal count and by a column count are one
   * emission. The Vector API's shifts mask their count to the lane's width as Java's operators
   * do. Null-intolerant, so the word is the operands' AND, as {@link #emitAndValidatedOp} stores
   * it.
   */
  private static void emitBitOp(CodeBuilder cb, BitOp n, boolean dense, Analysis analysis,
      Slots s, Set<VarkaVectorIR> computed) {
    emitValue(cb, n.left(), dense, analysis, s, computed);
    if (n.right() instanceof VarkaLeafNodes.WordConst w) {
      emitBitOpByConstant(cb, n, w, dense, analysis, s);
      return;
    }
    emitValue(cb, n.right(), dense, analysis, s, computed);
    line(cb, analysis, n);
    // The logical operators are declared Associative and the shifts Binary, and a getstatic
    // names the field's declared type.
    switch (n.op()) {
      case AND -> cb.getstatic(VECTOR_OPERATORS, "AND", VO_ASSOCIATIVE);
      case OR -> cb.getstatic(VECTOR_OPERATORS, "OR", VO_ASSOCIATIVE);
      case XOR -> cb.getstatic(VECTOR_OPERATORS, "XOR", VO_ASSOCIATIVE);
      case SHL -> cb.getstatic(VECTOR_OPERATORS, "LSHL", VO_BINARY);
      case SHR -> cb.getstatic(VECTOR_OPERATORS, "ASHR", VO_BINARY);
      case USHR -> cb.getstatic(VECTOR_OPERATORS, "LSHR", VO_BINARY);
    }
    // [left, right, op] -> [left, op, right], the receiver's argument order.
    cb.swap();
    Lane lane = analysis.laneOf(n);
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryV());
    if (!dense && s.ownWord.contains(n)) {
      emitAndWord(cb, s, s.wordRef.get(n), s.wordRef.get(n.left()), s.wordRef.get(n.right()));
    }
  }

  /**
   * A {@link BitOp} whose right operand is a {@link VarkaLeafNodes.WordConst}, a lowering's mask
   * or count, as {@code lanewise(op, long)}: the Vector API takes a shift to its scalar-count
   * form and a logical operator to a broadcast of the constant. Both leave the constant a
   * constant in C2's graph, a shift's count an {@code RShiftCntV} of a constant and a mask a
   * replicated one, the two forms {@code MulVLNode::has_uint_inputs} reads (`VARKA-361.md` 0.7).
   * The constant's word is all true, so the node's is the left operand's.
   */
  private static void emitBitOpByConstant(CodeBuilder cb, BitOp n, VarkaLeafNodes.WordConst w,
      boolean dense, Analysis analysis, Slots s) {
    line(cb, analysis, n);
    Lane lane = analysis.laneOf(n);
    switch (n.op()) {
      case AND -> cb.getstatic(VECTOR_OPERATORS, "AND", VO_ASSOCIATIVE);
      case OR -> cb.getstatic(VECTOR_OPERATORS, "OR", VO_ASSOCIATIVE);
      case XOR -> cb.getstatic(VECTOR_OPERATORS, "XOR", VO_ASSOCIATIVE);
      case SHL -> cb.getstatic(VECTOR_OPERATORS, "LSHL", VO_BINARY);
      case SHR -> cb.getstatic(VECTOR_OPERATORS, "ASHR", VO_BINARY);
      case USHR -> cb.getstatic(VECTOR_OPERATORS, "LSHR", VO_BINARY);
    }
    cb.loadConstant(w.value());
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryI());
    if (!dense && s.ownWord.contains(n)) {
      emitAndWord(cb, s, s.wordRef.get(n), s.wordRef.get(n.left()), s.wordRef.get(n.right()));
    }
  }

  /**
   * {@code BitCount}: the popcount of the value widened to 64 bits. The long lane's is the
   * popcount itself. A lane of {@code w} bits adds the {@code 64 - w} one bits a negative value
   * gains in the widening: {@code bitCount(x) + ((x >> (w - 1)) & (64 - w))}, the operand's
   * second copy riding the stack under the popcount. That is 32 at the int lane, and 48 and 56
   * at the short and byte lanes, whose popcount counts their own 16 and 8 bits. The word is the
   * operand's, since nothing here nulls a lane.
   */
  private static void emitBitCount(CodeBuilder cb, BitCount n, boolean dense, Analysis analysis,
      Slots s, Set<VarkaVectorIR> computed) {
    emitValue(cb, n.child(), dense, analysis, s, computed);
    line(cb, analysis, n);
    // The node's own lane, which in a kernel of both lanes need not be the kernel's.
    Lane lane = analysis.laneOf(n);
    if (lane == Lane.LONG) {
      cb.getstatic(VECTOR_OPERATORS, "BIT_COUNT", VO_UNARY);
      cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseUnary());
      return;
    }
    cb.dup();                                                       // [x, x]
    cb.getstatic(VECTOR_OPERATORS, "BIT_COUNT", VO_UNARY);
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseUnary());  // [x, pop(x)]
    cb.swap();                                                      // [pop(x), x]
    cb.getstatic(VECTOR_OPERATORS, "ASHR", VO_BINARY);
    lane.pushScalar(cb, lane.bits - 1);
    // [pop(x), x >> (w - 1)]: all ones exactly where x is negative
    cb.invokevirtual(lane.vector, "lanewise", lane.integral().lanewiseBinaryI());
    lane.pushScalar(cb, Long.SIZE - lane.bits);
    cb.invokevirtual(lane.vector, "and", lane.lanewiseVI);          // [pop(x), high]
    cb.invokevirtual(lane.vector, "add", lane.lanewiseVV);
  }

  /**
   * Consumes a {@code VectorMask} of overflowing lanes and disposes of it as the mode says:
   * {@code FAIL} condemns the batch through the shared accumulator, {@code NULL} clears those
   * lanes from the node's own validity word. Narrowing a word after it was stored is what makes
   * such a node able to null a lane whose inputs were both valid, and there is one sibling that
   * does the same thing: {@code make_date}'s non-ANSI tail in {@code emitMakeDate}, which ANDs
   * the node's word with its validity mask so an invalid date is a null rather than an error.
   * The two are deliberately not one helper. They narrow by opposite polarities - this arm by
   * the complement of its mask, {@code emitMakeDate} by the mask itself - and take the mask from
   * different places, this one off the operand stack and that one out of a local, so a shared
   * helper would have to reorder the {@code land} operands at one of the two sites. That is a
   * bytecode change to a shape whose committed benchmark numbers and pinned op counts describe
   * the bytes as they are, which is a real cost for three lines. What the pair does need is to
   * stay findable from each other, which is what this paragraph and its twin there are for.
   */
  private static void emitOverflowMask(CodeBuilder cb, Overflow mode, VarkaVectorIR node,
      boolean dense, Analysis analysis, Slots s) {
    if (mode == Overflow.FAIL) {
      // A collect the refusal map does not declare would find no accumulator planned for it;
      // refused here by name rather than met as a null slot.
      Analysis.Refusal refusal = analysis.refusals.get(node);
      if (refusal != Analysis.Refusal.INT_OVERFLOW
          && refusal != Analysis.Refusal.DIVIDE_BY_ZERO) {
        throw VarkaErrors.illegalState("an overflow collect with no refusal declared: " + node);
      }
      emitGuardCollect(cb, node, dense ? null : s.wordRef.get(node), dense, analysis, s);
      return;
    }
    // NULL: word &= ~overflow. A dense body has no word to narrow, and `emit` builds none at
    // all for a kernel whose analysis set nullsFromValidInputs - which every NULL node does -
    // so reaching here dense means that invariant broke. Refused rather than papered over with
    // a pop, which would silently drop the check and answer where Spark returns null.
    //
    // The two sibling impossibilities are refused earlier, not by a throw at this same site: a
    // NULL IntNeg never reaches emission at all, because analyze() throws on it while walking
    // every root (try_negative guards its operand, so this can only mean a bug upstream); a checked
    // long MUL is declined by the compiler and, failing that, throws inside emitIntArith itself
    // before this method would ever see it. A checked int MUL arrives here through
    // emitIntMultiplyOverflowMask (VARKA-95), and a checked narrow MUL, driven at the int lane
    // on either arm, through emitNarrowOverflowMask (VARKA-330), so op == MUL cannot be
    // asserted at this site; nor can the node's type, since
    // a NULL GuardedRange hands this arm the mask of its two range compares. A future refactor
    // that unifies the overflow dispatch across IntArith, IntNeg and GuardedRange has to keep
    // all of these in view, not assume the shape of one implies the others.
    //
    // "Refused" is a claim about this class, not about a running query: `VarkaKernelEvaluator`
    // catches an IllegalArgumentException out of `emit` as an emission failure and drops the
    // whole task to the row path, so in production a broken invariant is a warned
    // de-optimisation and not a crash. What makes these refusals load-bearing is that the
    // emitter suite asserts each of them; the throw is how the assertion has something to
    // catch, not a runtime guarantee.
    if (dense) {
      throw VarkaErrors.illegalArgument(
          "a NULL-mode overflow mask reached a dense body, which has no word to narrow: " + node);
    }
    // Not ANDed with the epilogue mask, unlike the FAIL arm's collect: a tail lane above the
    // row count can test as overflowing (a literal operand is broadcast to every lane while a
    // column's is zero-filled by the masked load), and clearing its validity bit is harmless
    // because no consumer reads a bit past the row count - the store is masked too. The FAIL
    // arm cannot be so relaxed: its mask leaves the lane group in the accumulator and would
    // condemn the whole batch from a row that does not exist.
    cb.invokevirtual(VECTOR_MASK, "toLong", TO_LONG);
    cb.loadConstant(-1L);
    cb.lxor();
    loadWord(cb, s, s.wordRef.get(node));
    cb.land();
    storeWord(cb, s, s.wordRef.get(node));
  }

  /** {@code lstore(own, ref(a) & ref(b))} - the null-intolerant word rule. */
  static void emitAndWord(CodeBuilder cb, Slots s, int own, int a, int b) {
    loadWord(cb, s, a);
    loadWord(cb, s, b);
    cb.land();
    storeWord(cb, s, own);
  }

  /**
   * The shape shared by {@code AddDays}, {@code SubDays} and {@code DateDiff}: two children,
   * one lanewise binary op, and - in the masked body, when the node needs its own word - the
   * null-intolerant AND-of-validity-words rule ({@link #emitAndWord}). Factored so the AND
   * cannot be dropped on one arm and not another the way it was once, silently, before a
   * dedicated test caught it.
   */
  private static void emitAndValidatedOp(CodeBuilder cb, VarkaVectorIR node, VarkaVectorIR left,
      VarkaVectorIR right, String op, MethodTypeDesc desc, boolean dense, Analysis analysis,
      Slots s, Set<VarkaVectorIR> computed) {
    Lane lane = analysis.laneOf(node);
    emitValue(cb, left, dense, analysis, s, computed);
    emitValue(cb, right, dense, analysis, s, computed);
    line(cb, analysis, node);
    cb.invokevirtual(lane.vector, op, desc);
    if (!dense && s.ownWord.contains(node)) {
      emitAndWord(cb, s, s.wordRef.get(node), s.wordRef.get(left), s.wordRef.get(right));
    }
    Integer guardTmp = s.guardTmp.get(node);
    if (guardTmp != null) {
      // The producer guard covers this node's own result, so the word that qualifies it is this
      // node's.
      emitRangeGuard(cb, node, dense ? null : s.wordRef.get(node), guardTmp, dense, analysis, s,
          VarkaChrono.NARROW_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS);
    }
  }

  /**
   * The lane a guard on {@code node} compares at: the node's own, but a conversion's child's,
   * the long the bounded {@code L2D} checks before it converts, and a rounding to a scale's
   * child's, the double whose band it tests.
   */
  private static Lane guardLane(VarkaVectorIR node, Analysis analysis) {
    return analysis.laneOf(node instanceof ConvertLane c ? c.child()
        : node instanceof RoundToIntegral r ? r.child()
        : node instanceof RoundToScale r ? r.child() : node);
  }

  /**
   * The runtime range guard on a column-driven producer's own result: lanes outside
   * {@code [lo, hi]} are ORed into {@link Slots#guardAcc}, and {@code emitStatusReturn} turns a
   * non-empty accumulator into the guard's refusal bit, which the evaluator answers by
   * recomputing the batch on the row engine. The producer guard calls this on the result of a
   * column-offset {@code AddDays} / {@code SubDays} some calendar node reads, with {@code lo} /
   * {@code hi} = {@link VarkaChrono#NARROW_MIN_DAYS} / {@link VarkaChrono#NARROW_MAX_DAYS}; task
   * 60 calls it on {@code AddMonths} ' own month count, with {@code lo} / {@code hi} =
   * {@link VarkaChrono#MONTH_ARITH_MIN_MONTHS} / {@link VarkaChrono#MONTH_ARITH_MAX_MONTHS} - two
   * compares are two compares regardless of what they bound. The guarded value stays on the operand
   * stack for the caller; it is parked in {@code guardTmp} only for the compares.
   *
   * <p>{@code word} is the validity word to AND the out-of-range mask with in a masked body, or
   * null in a dense one. The caller passes it rather than this method looking it up from a node,
   * because the value being guarded and the word that qualifies it are not always the same node's:
   * a producer guard covers a node's own result under that node's own word, while the month-count
   * guard covers an operand under the {@code AddMonths} node's word. Resolving it here from one
   * node reference would make those two cases indistinguishable, and reading the word slot before
   * the arm that fills it fails verification; making the caller state it keeps the two
   * facts together at the site that knows both.
   *
   * <p>The guard checks a producer's output rather than each extraction's input - so it runs
   * once per distinct producer rather than once per calendar node reading it, and not at all for
   * the shapes the compiler bounds. The set is keyed on the guarded node, not on the operand it
   * checks, so two {@code AddMonths} over one count column each emit their own guard over that
   * column - redundant, not wrong, and the price of keying on the node that owns the validity word
   * the guard has to AND with. Two ANDs carry over unchanged and for the same reasons: with the
   * node's validity word in the masked body, because a null row's lanes are undefined and must not
   * condemn the batch (the node's word is the AND of every input, so a null offset or a null count
   * is covered), and with the epilogue's bounds mask, because a partial group's padding lanes hold
   * whatever the masked load left. The dense body skips the word AND: every lane is valid there.
   * So does a guard over a column's stored values in every body
   * ({@link Analysis#guardsStoredValues}); in a loop it is not emitted here at all but as a min
   * and a max ({@link #emitRangeAccumulate}). A producer used more than once is emitted once per
   * lane group under CSE, guard included; with CSE off it is re-emitted per use, which repeats the
   * guard - correct, merely redundant, and not a shape production emits.
   */
  static void emitRangeGuard(CodeBuilder cb, VarkaVectorIR node, Integer word,
      int guardTmp, boolean dense, Analysis analysis, Slots s, long lo, long hi) {
    emitRangeMask(cb, node, guardTmp, analysis, lo, hi);
    emitGuardCollect(cb, node, word, dense, analysis, s);
  }

  /**
   * {@code [v] -> [v, mask]}: the lanes of the value on the stack outside {@code [lo, hi]}, two
   * compares and an OR over the value parked in {@code guardTmp}, the value left beneath the mask
   * for the caller. {@link #emitRangeGuard} folds the mask into the batch's accumulator, and a
   * {@code NULL} range guard clears those lanes from its own word instead.
   */
  private static void emitRangeMask(CodeBuilder cb, VarkaVectorIR node, int guardTmp,
      Analysis analysis, long lo, long hi) {
    Lane lane = guardLane(node, analysis);
    if (lane.laneType.isFloating()) {
      emitFloatingRangeMask(cb, (GuardedRange) node, guardTmp, lane);
      return;
    }
    cb.dup();
    cb.astore(guardTmp);
    cb.aload(guardTmp);
    cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
    lane.pushScalar(cb, lo);
    cb.invokevirtual(lane.vector, "compare", lane.compareVI);
    cb.aload(guardTmp);
    cb.getstatic(VECTOR_OPERATORS, "GT", VO_COMPARISON);
    lane.pushScalar(cb, hi);
    cb.invokevirtual(lane.vector, "compare", lane.compareVI);
    cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
  }

  /**
   * {@link #emitRangeGuard} of the floating value on the stack against {@code [lo, hi]}: the
   * bounded {@code D2L}'s window, NaN outside it.
   */
  static void emitValueRangeGuard(CodeBuilder cb, VarkaVectorIR node, Integer word,
      int guardTmp, boolean dense, Analysis analysis, Slots s, double lo, double hi) {
    emitFloatingRangeMask(cb, guardTmp, guardLane(node, analysis), lo, hi);
    emitGuardCollect(cb, node, word, dense, analysis, s);
  }

  /**
   * {@link #emitRangeMask} at a floating lane: the lanes not inside {@code [lo, hi]}, as the
   * complement of {@code v >= lo & v <= hi} under IEEE, so that a NaN, which compares false to
   * either bound, is outside, where {@code v < lo | v > hi} would let it through. The bounds are
   * the lane's own values ({@link GuardedRange#floating}). The complement also sets the lanes past
   * the group's rows that a 32-bit value has in a 64-bit kernel; every reader takes the group's
   * lanes alone - the collect crosses to the drive through the mask's word, and the word the
   * nulling arm narrows is read as a mask of the drive's lanes, its higher bits unread.
   */
  private static void emitFloatingRangeMask(CodeBuilder cb, GuardedRange node, int guardTmp,
      Lane lane) {
    emitFloatingRangeMask(cb, guardTmp, lane, node.loValue(), node.hiValue());
  }

  private static void emitFloatingRangeMask(CodeBuilder cb, int guardTmp, Lane lane, double lo,
      double hi) {
    cb.dup();
    cb.astore(guardTmp);
    for (int k = 0; k < 2; k++) {
      cb.aload(guardTmp);
      cb.getstatic(VECTOR_OPERATORS, k == 0 ? "GE" : "LE", VO_COMPARISON);
      double bound = k == 0 ? lo : hi;
      if (lane.laneType == VarkaVectorIR.LaneType.FLOAT) {
        cb.loadConstant((float) bound);
      } else {
        cb.loadConstant(bound);
      }
      cb.invokevirtual(lane.vector, "compare", lane.compareVI);
    }
    cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
    cb.invokevirtual(VECTOR_MASK, "not", MASK_UNARY);
  }

  /**
   * A column's range guard in a loop body ({@link Analysis#accumulatesRange}): the guarded vector,
   * left on the operand stack for the caller, goes into the lane-wise min at {@code acc} and the
   * lane-wise max at {@code acc + 1} ({@link Slots#rangeAcc}), two ops a lane group with no mask
   * and no branch, where {@link #emitRangeGuard} takes two compares and two ORs and a masked body
   * also turned the validity word into a mask. The bounds are compared once, after the loop
   * ({@code VarkaBodyEmitter.emitRangeFold}), so a far day anywhere in the loop still declines the
   * batch, from the same status bit (VARKA-379 11). The min and the max are called on the guarded
   * vector, with the accumulator as the argument, so that no accumulator is an object on the heap:
   * {@link LongRangeOps} says why.
   */
  static void emitRangeAccumulate(CodeBuilder cb, VarkaVectorIR node, int acc,
      Analysis analysis) {
    Lane lane = analysis.laneOf(node);
    for (int k = 0; k < 2; k++) {
      cb.dup();
      cb.aload(acc + k);
      cb.invokevirtual(lane.vector, k == 0 ? "min" : "max", lane.lanewiseVV);
      cb.astore(acc + k);
    }
    analysis.reach(VarkaEmitMechanism.guard(analysis.refusals.get(node)));
    analysis.reach(VarkaEmitMechanism.GUARD_MIN_MAX);
  }

  /**
   * Consumes a {@code VectorMask} of lanes that condemn the batch and folds it into the body's
   * accumulator: ANDed with {@code word}, the lanes' validity, in a masked body (a null lane is not
   * out of range; {@code null} or the all-true constant skips the AND), ANDed with the epilogue's
   * bounds mask when there is one, ORed into {@code guardAcc}. The tail of the producer guard,
   * shared with the self-guarding nodes.
   *
   * <p>It is also ANDed with the enclosing {@code IfElse} arms' condition, where {@code node}'s
   * uses all sit under the same chain of them ({@link #emitArmContext}). A vector body computes
   * both arms and a guard condemns rather than producing a value the blend can discard, so without
   * that a lane the condition sends to the other arm declines the batch it is in. The batch fell
   * back and the answers stayed right; the fusion was what was lost.
   */
  static void emitGuardCollect(CodeBuilder cb, VarkaVectorIR node, Integer word,
      boolean dense, Analysis analysis, Slots s) {
    // In a kernel that converts between lanes, an int-lane guard's mask has the int species'
    // lanes, the low half of them the group's rows; the accumulator, the words' masks, the arms'
    // and the epilogue's are the driving lane's. Its low lanes, through a word, are that mask.
    if (guardLane(node, analysis) != analysis.lane) {
      emitToDrivingLane(cb, guardLane(node, analysis), analysis, s);
    }
    // WORD_DEAD is deliberately not screened here beside the all-true constant. A guarded node
    // whose word the liveness pass killed is a bug in that pass, not a case to emit around: the AND
    // is what keeps a null lane from condemning the batch, so skipping it quietly would turn a
    // liveness error into spurious batch declines on nullable data. `loadWord` refuses instead, and
    // that refusal is what {@code misdescribeWordLiveness} arms in the "loaded" direction. What
    // makes the case unreachable is {@link #guardedWord}, which the liveness pass reads and which
    // contains {@link #guardScratch}, the slot planner's predicate, by construction - so the
    // planner cannot decide this node is guarded while the liveness pass decides its word is dead.
    // It was one predicate, but its two readers ask different questions; the containment is what
    // preserves the property. One guard sits outside it on purpose: the column bound
    // (Analysis.guardsStoredValues) takes a scratch slot in the epilogue and under arms while
    // demanding no word, and is safe because its callers pass a null word, so it never reaches
    // `loadWord` (VARKA-379 11).
    if (!dense && word != null && word != WORD_ALL_TRUE) {
      cb.aload(s.species);
      loadWord(cb, s, word);
      emitMaskOfWord(cb, analysis.lane, analysis);
      cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
    }
    emitArmContext(cb, node, dense, analysis, s);
    if (s.epilogue) {
      cb.aload(s.epilogueMask());
      cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
    }
    int acc = guardAcc(node, analysis, s);
    cb.aload(acc);
    cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
    cb.astore(acc);
    // What this guard reached (VARKA-280): its reason, the arms that qualify it, and the masks of
    // their own the reasons of an exact status fold into.
    Analysis.Refusal reason = analysis.refusals.get(node);
    if (reason != null) {
      analysis.reach(VarkaEmitMechanism.guard(reason));
    }
    if (!s.armChains(node, analysis).isEmpty()) {
      analysis.reach(VarkaEmitMechanism.GUARD_UNDER_ARM);
    }
    if (s.guardAccByReason != null) {
      analysis.reach(VarkaEmitMechanism.GUARD_EXACT_STATUS);
    }
  }

  /**
   * The mask {@code node}'s guard folds into: the body's one mask, or under
   * {@code exactRefusalStatus} its reason's own (VARKA-304).
   */
  private static int guardAcc(VarkaVectorIR node, Analysis analysis, Slots s) {
    if (s.guardAccByReason == null) {
      return s.guardAcc;
    }
    Integer acc = s.guardAccByReason.get(analysis.refusals.get(node));
    if (acc == null) {
      // The planner gives a mask to every reason among the body's nodes, so a guard with none is
      // a node the planner did not count as this body's; refused by name, not met as a null slot.
      throw VarkaErrors.illegalState("a guard collect with no mask planned for its reason: "
          + node);
    }
    return acc;
  }

  /**
   * ANDs the condemning mask on the stack with the arms {@code node} sits under: one chain's
   * conditions ANDed, or, where its uses sit under several chains, each chain's AND ORed, so that
   * the guard condemns only where some arm that uses the node is live. Nothing is emitted for no
   * chain, which is what {@link VarkaEmitOptions#guardUnderArm} off gives every shape. A chain
   * through arms this body does not emit is left to the body that does ({@link
   * Analysis#armChainsIn}); the conditions of the chains kept are emitted before the body's first
   * output ({@code VarkaBodyEmitter}), since a shared node is computed at its first use, which may
   * precede another output's condition.
   *
   * <p>Polarity follows SQL's {@code CASE}, in which an <em>unknown</em> condition falls to
   * {@code ELSE}: the then arm's mask is the condition's known-true set and the else arm's is
   * its complement - known-false <em>plus unknown</em> - never the known-false word. Taking
   * {@code kF} there would drop the unknown-condition lanes from the else arm's guard and stop
   * it condemning a batch it must condemn.
   *
   * <p>The condition is read from the slot it already owns, per body: a word in the masked body
   * ({@code kt}, complemented by XOR), a {@code VectorMask} in the dense one ({@code condMask},
   * complemented by {@code not()}). Both are per-condition-node maps, so a nested arm reads its own
   * and cannot clobber the enclosing one, and both are set by {@code emitCond} before either arm's
   * values are emitted. Neither goes through {@link #loadWord}, so the liveness bookkeeping is
   * untouched.
   */
  private static void emitArmContext(CodeBuilder cb, VarkaVectorIR node, boolean dense,
      Analysis analysis, Slots s) {
    List<List<ArmStep>> chains = s.armChains(node, analysis);
    if (chains.size() == 1) {
      // One chain: each condition ANDed straight into the condemning mask.
      for (ArmStep step : chains.get(0)) {
        emitArmStep(cb, step, dense, analysis, s);
        cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
      }
      return;
    }
    if (chains.isEmpty()) {
      return;
    }
    for (int k = 0; k < chains.size(); k++) {
      List<ArmStep> chain = chains.get(k);
      for (int i = 0; i < chain.size(); i++) {
        emitArmStep(cb, chain.get(i), dense, analysis, s);
        if (i > 0) {
          cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
        }
      }
      if (k > 0) {
        cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
      }
    }
    cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
  }

  /** {@code [] -> [mask]}: the lanes one arm step selects, at the driving lane. */
  private static void emitArmStep(CodeBuilder cb, ArmStep step, boolean dense, Analysis analysis,
      Slots s) {
    VarkaVectorIR cond = step.node().cond();
    if (dense) {
      cb.aload(s.condMask.get(cond));
      if (analysis.laneOf(cond) != analysis.lane) {
        emitToDrivingLane(cb, analysis.laneOf(cond), analysis, s);
      }
      if (!step.thenBranch()) {
        cb.invokevirtual(VECTOR_MASK, "not", MASK_UNARY);
      }
    } else {
      cb.aload(s.species);
      cb.lload(s.kt.get(cond));
      if (!step.thenBranch()) {
        cb.loadConstant(-1L);
        cb.lxor();
      }
      emitMaskOfWord(cb, analysis.lane, analysis);
    }
  }

  /**
   * {@code [int mask] -> [mask]} at the driving lane, in a kernel that converts between lanes:
   * the int mask's low lanes, which are the lane group's rows, as a mask of the long species,
   * through the word they spell. The int mask's upper lanes are not the group's rows, and
   * {@code fromLong} reads only as many bits as the long species has lanes, so they drop out.
   * This is a {@code fromLong} of a {@code toLong} that {@link #emitMaskOfWord} does not guard:
   * C2's rule that miscompiles the pair (VARKA-396) applies only where both masks have the same
   * lane count, and the int mask has twice the long species' lanes.
   */
  private static void emitToDrivingLane(CodeBuilder cb, Lane from, Analysis analysis, Slots s) {
    if (analysis.sameCount(from)) {
      // A mask of the drive's lane count - a double one in a long kernel, a float one in an int
      // kernel, or the reverse - crosses by `VectorMask.cast`: a `fromLong` of its `toLong` is
      // the pair JDK 25's C2 miscompiles at one lane count (VARKA-396, `VARKA-341.md` 2.4).
      // The target is the drive's species constant, as emitMaskToLane's is.
      emitConstantSpecies(cb, analysis.lane, analysis);
      cb.invokevirtual(VECTOR_MASK, "cast", MASK_CAST);
      return;
    }
    cb.invokevirtual(VECTOR_MASK, "toLong", TO_LONG);   // [word]
    cb.aload(s.species);                                // [word, species]
    cb.dup_x2();                                        // [species, word, species]
    cb.pop();                                           // [species, word]
    emitFromLong(cb, analysis.lane, analysis);
  }

  /**
   * {@code [mask] -> [mask]} from lane {@code from} to lane {@code to} of this kernel, for a
   * {@link CrossLane}: between two lanes of one width, which have one lane count, by
   * {@code VectorMask.cast} to {@code to}'s species constant, the crossing
   * {@link #emitToDrivingLane} makes at one count; between the widths through the mask's word,
   * {@code toLong} then {@code fromLong} at {@code to}'s species. A 32-bit mask of a 64-bit kernel
   * holds the group's rows in its low lanes, and {@code fromLong} at the 64-bit species reads only
   * those bits; a 64-bit mask's word read at the 32-bit species sets only the low half, the lanes
   * the kernel's 32-bit values occupy. The pair C2 miscompiles is {@code fromLong} of
   * {@code toLong} at one lane count (VARKA-396), which the cast keeps out.
   */
  private static void emitMaskAcross(CodeBuilder cb, Lane from, Lane to, Analysis analysis,
      Slots s) {
    if (from.bits == to.bits) {
      emitConstantSpecies(cb, to, analysis);
      cb.invokevirtual(VECTOR_MASK, "cast", MASK_CAST);
      return;
    }
    cb.invokevirtual(VECTOR_MASK, "toLong", TO_LONG);   // [word]
    cb.aload(s.species(to));                            // [word, species]
    cb.dup_x2();                                        // [species, word, species]
    cb.pop();                                           // [species, word]
    emitFromLong(cb, to, analysis);
  }

  /**
   * {@code [species, word] -> [mask]}: a condition or validity word of the masked body as a mask of
   * the species, lane {@code i} set where bit {@code i} is, by {@code VectorMask.fromLong} of
   * {@code word & (VarkaMaskGuard.ones | VarkaMaskGuard.OPEN)}. JDK 25's C2 miscompiles
   * {@code fromLong} of a mask's {@code toLong} on x86 without AVX-512 mask registers (VARKA-396),
   * and a masked body's known-true word is that round trip once its columns have no nulls, which
   * C2 learns from the profile. On such a host {@code OPEN} is zero and the AND with a field C2
   * cannot fold keeps the pair from forming; elsewhere it is all ones and C2 folds the guard away
   * (VARKA-491). Every word-to-mask conversion of the masked body goes through here, whether or not
   * its word can carry a {@code toLong}, so each has the same bytes; words made with {@code toLong}
   * that never become a mask, such as a filter's, pay nothing. Under {@code fromLongMasks} the
   * word goes to {@code fromLong} as it is, and under {@code maskFromWord}, which emits no
   * {@code fromLong}, to {@link VarkaMaskFromWord} as it is.
   */
  static void emitMaskOfWord(CodeBuilder cb, Lane lane, Analysis analysis) {
    if (!analysis.options.fromLongMasks() && !analysis.options.maskFromWord()) {
      cb.getstatic(MASK_GUARD, "ones", ConstantDescs.CD_long);
      cb.getstatic(MASK_GUARD, "OPEN", ConstantDescs.CD_long);
      cb.lor();
      cb.land();
    }
    emitFromLong(cb, lane, analysis);
  }

  /**
   * {@code [species, word] -> [mask]} at {@code lane}'s species: {@code VectorMask.fromLong}, or
   * under {@code maskFromWord} the same mask built without the mask-from-bits instruction an
   * aarch64 core has only with SVE2's bit permute (VARKA-375). Every word-to-mask conversion an
   * emitted kernel makes comes here.
   *
   * <p>The construction is emitted in the kernel, operator by operator: the word broadcast at the
   * integral lane of the lane's width, an {@code AND} with {@link VarkaMaskFromWord}'s table of
   * each lane's bit, a compare with zero, and for a floating lane a cast to its species. Each of
   * those is a Vector API method C2 force-inlines, where a call to a helper of Varka's is an
   * ordinary call that C2 stops inlining once a wide kernel's method reaches
   * {@code DesiredMethodLimit} or {@code NodeCountInliningCutoff}, which a warm-up probe under
   * {@code -XX:+PrintInlining} showed, the kernel then allocating a mask a call. A byte species
   * past 8 lanes or a short one past 16 has lanes whose bits are in another element of the word;
   * there each lane first picks its element with {@code selectFrom}, as
   * {@link VarkaMaskFromWord} does.
   */
  static void emitFromLong(CodeBuilder cb, Lane lane, Analysis analysis) {
    if (!analysis.options.maskFromWord()) {
      cb.invokestatic(VECTOR_MASK, "fromLong", FROM_LONG);
      return;
    }
    Lane integral = Lane.of(lane.laneType.integralTwin());
    var species = integral.speciesField(analysis.lanesOf(lane));
    int lanes = analysis.lanesOf(lane) == 0 ? lane.preferredLanes : analysis.lanesOf(lane);
    boolean narrow = integral == Lane.BYTE || integral == Lane.SHORT;
    // At SPECIES_PREFERRED the lane count is the running JVM's, which may be wider than this
    // one's (a reproduction file replayed on another host), so a narrow lane takes the element
    // select, which is right at any count.
    if (narrow && (lanes > integral.bits || analysis.lanesOf(lane) == 0)) {
      // A byte or short lane past one element's bits: the word broadcast as longs at the same
      // width, viewed at the lane, and each lane's element picked by selectFrom by the table of
      // lane i's element, i / bits. [species, word] -> [vector]; the species is the constant's.
      cb.getstatic(Lane.LONG.vector, Lane.LONG.speciesField(analysis.lanesOf(lane) == 0 ? 0
          : lanes * integral.bits / Long.SIZE), VECTOR_SPECIES);
      cb.dup_x2();
      cb.pop();
      cb.invokestatic(Lane.LONG.vector, "broadcast", Lane.LONG.broadcast);
      cb.invokevirtual(Lane.LONG.vector, integral == Lane.BYTE ? "reinterpretAsBytes"
          : "reinterpretAsShorts", MethodTypeDesc.of(integral.vector));
      cb.swap();
      var elements = integral.scalar.arrayType();
      cb.getstatic(MASK_FROM_WORD, integral == Lane.BYTE ? "BYTE_ELEMENT" : "SHORT_ELEMENT",
          elements);
      cb.iconst_0();
      cb.invokestatic(integral.vector, "fromArray",
          MethodTypeDesc.of(integral.vector, VECTOR_SPECIES, elements, ConstantDescs.CD_int));
      cb.swap();
      cb.invokevirtual(integral.vector, "selectFrom", integral.lanewiseVV);
      emitLaneBitsTest(cb, integral, species);
      return;
    }
    if (lanes > integral.bits) {
      // An int species past 32 lanes, wider than 1024 bits, which no host the milestone measures
      // has: the helper's element select.
      cb.invokestatic(MASK_FROM_WORD, lane == Lane.INT ? "ofInt" : "ofFloat", FROM_LONG);
      return;
    }
    if (integral != lane) {
      // [species, word] -> [species, intSpecies, word]: the floating species stays for the cast.
      cb.getstatic(integral.vector, species, VECTOR_SPECIES);
      cb.dup_x2();
      cb.pop();
    }
    if (integral != Lane.LONG) {
      cb.l2i();
      integral.narrowScalar(cb);
    }
    cb.invokestatic(integral.vector, "broadcast", integral.broadcast);
    emitLaneBitsTest(cb, integral, species);
    if (integral != lane) {
      cb.swap();
      cb.invokevirtual(VECTOR_MASK, "cast", MASK_CAST);
    }
  }

  /**
   * {@code [vector] -> [mask]} at an integral lane: lane {@code i} set where the vector's lane
   * holds lane {@code i}'s bit, by an {@code AND} with {@link VarkaMaskFromWord}'s table of each
   * lane's bit at the lane's constant {@code species} and a compare with zero.
   */
  private static void emitLaneBitsTest(CodeBuilder cb, Lane integral, String species) {
    cb.getstatic(integral.vector, species, VECTOR_SPECIES);
    var table = integral.scalar.arrayType();
    cb.getstatic(MASK_FROM_WORD, integral.bitsTable(), table);
    cb.iconst_0();
    cb.invokestatic(integral.vector, "fromArray",
        MethodTypeDesc.of(integral.vector, VECTOR_SPECIES, table, ConstantDescs.CD_int));
    cb.invokevirtual(integral.vector, "and", integral.lanewiseVV);
    cb.getstatic(VECTOR_OPERATORS, "NE", VO_COMPARISON);
    if (integral == Lane.LONG) {
      cb.loadConstant(0L);
    } else {
      cb.iconst_0();
    }
    cb.invokevirtual(integral.vector, "compare", integral.compareVI);
  }

  /**
   * The null-skipping {@code greatest}/{@code least}: in the dense body a plain lanewise
   * {@code max}/{@code min}; in the masked body each operand substitutes the other where it is
   * null - {@code aSel = a.blend(b, ~validA)} - which reduces every case (both valid, only A,
   * only B) to the plain op, and {@code valid = validA | validB}.
   */
  private static void emitPick(CodeBuilder cb, VarkaVectorIR node, VarkaVectorIR left,
      VarkaVectorIR right, String op, boolean dense, Analysis analysis, Slots s,
      Set<VarkaVectorIR> computed) {
    Lane lane = analysis.laneOf(node);
    int[] tmp = s.pairTmp.get(node);
    if (dense) {
      emitValue(cb, left, dense, analysis, s, computed);
      emitValue(cb, right, dense, analysis, s, computed);
      line(cb, analysis, node);
      emitPickOp(cb, lane, op, tmp);
      return;
    }
    emitValue(cb, left, dense, analysis, s, computed);
    cb.astore(tmp[0]);
    emitValue(cb, right, dense, analysis, s, computed);
    cb.astore(tmp[1]);
    line(cb, analysis, node);
    cb.aload(tmp[0]);
    cb.aload(tmp[1]);
    cb.aload(s.species(lane));
    loadWord(cb, s, s.wordRef.get(left));
    cb.loadConstant(-1L);
    cb.lxor();
    emitMaskOfWord(cb, lane, analysis);
    cb.invokevirtual(lane.vector, "blend", lane.blend);
    cb.aload(tmp[1]);
    cb.aload(tmp[0]);
    cb.aload(s.species(lane));
    loadWord(cb, s, s.wordRef.get(right));
    cb.loadConstant(-1L);
    cb.lxor();
    emitMaskOfWord(cb, lane, analysis);
    cb.invokevirtual(lane.vector, "blend", lane.blend);
    emitPickOp(cb, lane, op, tmp);
    if (s.ownWord.contains(node)) {
      loadWord(cb, s, s.wordRef.get(left));
      loadWord(cb, s, s.wordRef.get(right));
      cb.lor();
      storeWord(cb, s, s.wordRef.get(node));
    }
  }

  /** {@code [v] -> [v shifted]} by a constant, for either shift direction. */
  static void emitShift(CodeBuilder cb, String op, int bits) {
    cb.getstatic(VECTOR_OPERATORS, op, VO_BINARY);
    cb.loadConstant(bits);
    cb.invokevirtual(INT_VECTOR, "lanewise", LANEWISE_BINARY_I);
  }


  /**
   * Emits an {@link InRanges} node: a loop over the class's table of bounds that ORs, range by
   * range, the lanes with {@code lo <= v && v <= hi} into one mask. The loop is emitted once
   * whatever the number of ranges, so the method's size does not grow with them; each iteration
   * reads two bounds from the table and compares the lanes against them as scalars. In the masked
   * body a null lane is unknown, like a comparison's: known-true and known-false are the mask and
   * its complement, each ANDed with the value's validity. An epilogue's padding lanes hold
   * whatever the masked load left, which any bound compares against harmlessly.
   */
  private static void emitInRanges(CodeBuilder cb, InRanges n, boolean dense,
      Analysis analysis, Slots s, Set<VarkaVectorIR> computed) {
    Lane lane = analysis.laneOf(n);
    emitValue(cb, n.child(), dense, analysis, s, computed);
    int[] tmp = s.rangeTmp.get(n);
    int value = tmp[0];
    int index = tmp[1];
    int mask = tmp[2];
    java.lang.constant.ClassDesc intArray = ConstantDescs.CD_int.arrayType();
    String table = analysis.rangeTables.get(n);
    line(cb, analysis, n);
    cb.astore(value);
    // An all-false mask to start from: no lane is below its own lane's minimum.
    cb.aload(value);
    cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
    lane.pushScalar(cb, lane.mostNegative());
    cb.invokevirtual(lane.vector, "compare", lane.compareVI);
    cb.astore(mask);
    cb.loadConstant(0);
    cb.istore(index);
    Label head = cb.newLabel();
    Label done = cb.newLabel();
    cb.labelBinding(head);
    cb.iload(index);
    cb.getstatic(analysis.owner, table, intArray);
    cb.arraylength();
    cb.if_icmpge(done);
    // mask = mask | (v >= table[index] & v <= table[index + 1])
    cb.aload(mask);
    cb.aload(value);
    cb.getstatic(VECTOR_OPERATORS, "GE", VO_COMPARISON);
    cb.getstatic(analysis.owner, table, intArray);
    cb.iload(index);
    cb.iaload();
    lane.narrowScalar(cb);
    cb.invokevirtual(lane.vector, "compare", lane.compareVI);
    cb.aload(value);
    cb.getstatic(VECTOR_OPERATORS, "LE", VO_COMPARISON);
    cb.getstatic(analysis.owner, table, intArray);
    cb.iload(index);
    cb.loadConstant(1);
    cb.iadd();
    cb.iaload();
    lane.narrowScalar(cb);
    cb.invokevirtual(lane.vector, "compare", lane.compareVI);
    cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
    cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
    cb.astore(mask);
    cb.iinc(index, 2);
    cb.goto_(head);
    cb.labelBinding(done);
    cb.aload(mask);
    if (dense) {
      cb.astore(s.condMask.get(n));
    } else {
      // kT = in & valid; kF = ~in & valid.
      cb.invokevirtual(VECTOR_MASK, "toLong", TO_LONG);
      cb.lstore(s.cmpTmp);
      cb.lload(s.cmpTmp);
      loadWord(cb, s, s.wordRef.get(n.child()));
      cb.land();
      cb.lstore(s.kt.get(n));
      cb.lload(s.cmpTmp);
      cb.loadConstant(-1L);
      cb.lxor();
      loadWord(cb, s, s.wordRef.get(n.child()));
      cb.land();
      cb.lstore(s.kf.get(n));
    }
  }

  /**
   * The comparison both {@link Compare} and {@link NullSafeEqual} are built on: emits the two
   * operands and leaves on the stack the lane's {@code VectorMask} of {@code left op right}. The
   * one place a lane's equality mask is made, so that a change to it reaches every equality.
   */
  private static void emitLaneCompare(CodeBuilder cb, CompareOp op, VarkaVectorIR left,
      VarkaVectorIR right, Cond node, boolean dense, Analysis analysis, Slots s,
      Set<VarkaVectorIR> computed) {
    Lane lane = analysis.laneOf(node);
    if (lane.laneType.isFloating() && !op.isIeee()) {
      int[] tmp = s.pairTmp.get(node);
      emitValue(cb, left, dense, analysis, s, computed);
      cb.astore(tmp[0]);
      emitValue(cb, right, dense, analysis, s, computed);
      cb.astore(tmp[1]);
      line(cb, analysis, node);
      emitFloatingCompare(cb, lane, op.name(), tmp[0], tmp[1]);
      return;
    }
    emitValue(cb, left, dense, analysis, s, computed);
    cb.getstatic(VECTOR_OPERATORS, vectorOperator(op), VO_COMPARISON);
    emitValue(cb, right, dense, analysis, s, computed);
    line(cb, analysis, node);
    cb.invokevirtual(lane.vector, "compare", lane.compareVV);
  }

  /**
   * The {@code VectorOperators} comparison {@code op} lowers to: its own name, and for an IEEE
   * member the IEEE operator it names, which is what the floating species' compare already is.
   */
  private static String vectorOperator(CompareOp op) {
    return switch (op) {
      case LT, LE, GT, GE, EQ, ULT, ULE, UGT, UGE -> op.name();
      case IEEE_EQ -> "EQ";
      case IEEE_LT -> "LT";
      case IEEE_LE -> "LE";
    };
  }

  /**
   * Leaves the mask of {@code l op r} in Spark's floating order, the operands in the locals
   * {@code l} and {@code r}. Spark's order is IEEE's compare with NaN placed
   * ({@code SQLOrderingUtil.compareDoubles}): NaN equals NaN and is greater than every other
   * value, and {@code -0.0} equals {@code 0.0}, which IEEE's {@code ==} already says. So each
   * operator is the IEEE compare corrected for NaN alone:
   * <ul>
   *   <li>{@code l = r} is {@code (isNaN(l) & isNaN(r)) | l == r};
   *   <li>{@code l < r} is {@code !(isNaN(l) | l >= r)}: a NaN {@code l} is less than nothing,
   *       and a NaN {@code r} with an ordinary {@code l} fails {@code l >= r}, so it is true;
   *   <li>{@code l <= r} is {@code isNaN(r) | l <= r};
   *   <li>{@code >} and {@code >=} are {@code <} and {@code <=} with the operands swapped, and
   *       {@code <>} is the negation of {@code =}.
   * </ul>
   * The comparison stays one null-intolerant node: its validity is both operands', as at every
   * lane, which composing it from null tests and connectives would not keep.
   */
  private static void emitFloatingCompare(CodeBuilder cb, Lane lane, String op, int l, int r) {
    switch (op) {
      case "EQ", "NE" -> {
        emitIsNaN(cb, lane, l);
        emitIsNaN(cb, lane, r);
        cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
        emitIeeeCompare(cb, lane, "EQ", l, r);
        cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
        if (op.equals("NE")) {
          cb.invokevirtual(VECTOR_MASK, "not", MASK_UNARY);
        }
      }
      case "LT" -> emitFloatingLess(cb, lane, l, r);
      case "GT" -> emitFloatingLess(cb, lane, r, l);
      case "LE" -> emitFloatingLessOrEqual(cb, lane, l, r);
      case "GE" -> emitFloatingLessOrEqual(cb, lane, r, l);
      default -> throw VarkaErrors.illegalArgument("no floating comparison " + op);
    }
  }

  /** {@code !(isNaN(l) | l >= r)}: Spark's {@code l < r}. */
  private static void emitFloatingLess(CodeBuilder cb, Lane lane, int l, int r) {
    emitIsNaN(cb, lane, l);
    emitIeeeCompare(cb, lane, "GE", l, r);
    cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
    cb.invokevirtual(VECTOR_MASK, "not", MASK_UNARY);
  }

  /** {@code isNaN(r) | l <= r}: Spark's {@code l <= r}. */
  private static void emitFloatingLessOrEqual(CodeBuilder cb, Lane lane, int l, int r) {
    emitIsNaN(cb, lane, r);
    emitIeeeCompare(cb, lane, "LE", l, r);
    cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
  }

  /** The IEEE compare {@code l op r} of two vector locals, NaN unordered. */
  private static void emitIeeeCompare(CodeBuilder cb, Lane lane, String op, int l, int r) {
    cb.aload(l);
    cb.getstatic(VECTOR_OPERATORS, op, VO_COMPARISON);
    cb.aload(r);
    cb.invokevirtual(lane.vector, "compare", lane.compareVV);
  }

  /** The lanes of a vector local that hold a NaN. */
  private static void emitIsNaN(CodeBuilder cb, Lane lane, int v) {
    cb.aload(v);
    cb.getstatic(VECTOR_OPERATORS, "IS_NAN", VO_TEST);
    cb.invokevirtual(lane.vector, "test", VECTOR_TEST);
  }

  /**
   * The pick of the two values on the stack: the vector {@code max} or {@code min} at an integral
   * lane, and at a floating lane Spark's order through {@link #emitFloatingPick}, which parks
   * the values in the node's two temporary locals ({@code tmp}, free again by then).
   */
  private static void emitPickOp(CodeBuilder cb, Lane lane, String op, int[] tmp) {
    if (lane.laneType.isFloating()) {
      emitFloatingPick(cb, lane, op.equals("max"), tmp[0], tmp[1]);
    } else {
      cb.invokevirtual(lane.vector, op, lane.lanewiseVV);
    }
  }

  /**
   * Replaces the two values on the stack, {@code x} under {@code y}, with Spark's
   * {@code greatest(x, y)} or {@code least(x, y)} at a floating lane: {@code y} where it is
   * greater (or less) than {@code x} in Spark's order, and {@code x} otherwise, so the first of
   * two equal operands is kept, as {@code Greatest.eval} keeps it. The vector {@code max} and
   * {@code min} answer IEEE's question instead, which differs on NaN and on the two zeros.
   */
  private static void emitFloatingPick(CodeBuilder cb, Lane lane, boolean greatest, int x,
      int y) {
    cb.astore(y);
    cb.astore(x);
    cb.aload(x);
    cb.aload(y);
    if (greatest) {
      emitFloatingLess(cb, lane, x, y);
    } else {
      emitFloatingLess(cb, lane, y, x);
    }
    cb.invokevirtual(lane.vector, "blend", lane.blend);
  }

  /** Leaves this lane group's data bits of a boolean column: one long, lane 0 in bit 0. */
  private static void loadDataBits(CodeBuilder cb, BoolColumn n, Analysis analysis, Slots s) {
    cb.aload(s.srcSeg(n.ordinal()));
    cb.iload(s.iVar);
    cb.i2l();
    VarkaBodyEmitter.emitValidityRead(cb, analysis, s);
  }

  /** {@code a & b} of two long locals. */
  private static void emitAnd(CodeBuilder cb, int a, int b) {
    cb.lload(a);
    cb.lload(b);
    cb.land();
  }

  /** {@code a | b} of two long locals. */
  static void emitOr(CodeBuilder cb, int a, int b) {
    cb.lload(a);
    cb.lload(b);
    cb.lor();
  }

  /** {@code ~x} of the long on the stack. */
  private static void emitNot(CodeBuilder cb) {
    cb.loadConstant(-1L);
    cb.lxor();
  }

  /** {@code ~x} of a long local. */
  private static void emitNot(CodeBuilder cb, int local) {
    cb.lload(local);
    emitNot(cb);
  }

  /** {@code (c & a) | (~c & b)} of three long locals. */
  private static void emitChoice(CodeBuilder cb, int c, int a, int b) {
    emitAnd(cb, c, a);
    emitNot(cb, c);
    cb.lload(b);
    cb.land();
    cb.lor();
  }

  /** A dense boolean comparison of two masks: nothing is unknown, so it is plain logic. */
  private static void emitDenseBoolCompare(CodeBuilder cb, CompareOp op, int l, int r) {
    switch (op) {
      case EQ -> {
        cb.aload(l);
        cb.aload(r);
        cb.invokevirtual(VECTOR_MASK, "xor", MASK_BINARY);
        cb.invokevirtual(VECTOR_MASK, "not", MASK_UNARY);
      }
      case LT -> {
        cb.aload(l);
        cb.invokevirtual(VECTOR_MASK, "not", MASK_UNARY);
        cb.aload(r);
        cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
      }
      case LE -> {
        cb.aload(l);
        cb.invokevirtual(VECTOR_MASK, "not", MASK_UNARY);
        cb.aload(r);
        cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
      }
      case GT -> {
        cb.aload(l);
        cb.aload(r);
        cb.invokevirtual(VECTOR_MASK, "not", MASK_UNARY);
        cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
      }
      case GE -> {
        cb.aload(l);
        cb.aload(r);
        cb.invokevirtual(VECTOR_MASK, "not", MASK_UNARY);
        cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
      }
      case ULT, ULE, UGT, UGE, IEEE_EQ, IEEE_LT, IEEE_LE ->
          throw VarkaErrors.illegalState("an unsigned or IEEE ordering reaches a boolean "
              + "comparison: " + op);
    }
  }

  /** A masked boolean comparison: the formulas of {@link BoolCompare}, on the pairs' words. */
  private static void emitBoolCompare(CodeBuilder cb, BoolCompare n, Slots s) {
    int t1 = s.kt.get(n.left());
    int f1 = s.kf.get(n.left());
    int t2 = s.kt.get(n.right());
    int f2 = s.kf.get(n.right());
    int kt = s.kt.get(n);
    int kf = s.kf.get(n);
    if (n.op() == CompareOp.EQ) {
      emitAnd(cb, t1, t2);
      emitAnd(cb, f1, f2);
      cb.lor();
      cb.lstore(kt);
      emitAnd(cb, t1, f2);
      emitAnd(cb, f1, t2);
      cb.lor();
      cb.lstore(kf);
      return;
    }
    // k: the lanes where both sides are known; kF = k & ~kT for the four orderings.
    emitOr(cb, t1, f1);
    emitOr(cb, t2, f2);
    cb.land();
    cb.lstore(s.cmpTmp);
    switch (n.op()) {
      case LT -> emitAnd(cb, f1, t2);
      case GT -> emitAnd(cb, t1, f2);
      case LE -> {
        emitOr(cb, f1, t2);
        cb.lload(s.cmpTmp);
        cb.land();
      }
      case GE -> {
        emitOr(cb, t1, f2);
        cb.lload(s.cmpTmp);
        cb.land();
      }
      case EQ -> throw VarkaErrors.illegalState("EQ is emitted above");
      case ULT, ULE, UGT, UGE, IEEE_EQ, IEEE_LT, IEEE_LE ->
          throw VarkaErrors.illegalState("an unsigned or IEEE ordering reaches a boolean "
              + "comparison: " + n.op());
    }
    cb.lstore(kt);
    cb.lload(s.cmpTmp);
    emitNot(cb, kt);
    cb.land();
    cb.lstore(kf);
  }

  /**
   * Emits a condition node: in the dense body a single {@code VectorMask} local (every input
   * lane is valid, so known-true is the comparison itself and known-false its complement); in
   * the masked body the known-true / known-false word pair of plan 2.6.
   */
  static void emitCond(CodeBuilder cb, Cond node, boolean dense, Analysis analysis,
      Slots s, Set<VarkaVectorIR> computed) {
    if (computed.contains(node)) {
      return;
    }
    computed.add(node);
    switch (node) {
      case Compare n -> {
        emitLaneCompare(cb, n.op(), n.left(), n.right(), node, dense, analysis, s,
            computed);
        if (dense) {
          cb.astore(s.condMask.get(node));
        } else {
          cb.invokevirtual(VECTOR_MASK, "toLong", TO_LONG);
          cb.lstore(s.cmpTmp);
          // kT = cmp & validL & validR; kF = ~cmp & validL & validR.
          cb.lload(s.cmpTmp);
          loadWord(cb, s, s.wordRef.get(n.left()));
          cb.land();
          loadWord(cb, s, s.wordRef.get(n.right()));
          cb.land();
          cb.lstore(s.kt.get(node));
          cb.lload(s.cmpTmp);
          cb.loadConstant(-1L);
          cb.lxor();
          loadWord(cb, s, s.wordRef.get(n.left()));
          cb.land();
          loadWord(cb, s, s.wordRef.get(n.right()));
          cb.land();
          cb.lstore(s.kf.get(node));
        }
      }
      case NullSafeEqual n -> {
        // The lane's equality mask, as Compare's EQ; the dense body (no null lane) is that mask.
        emitLaneCompare(cb, CompareOp.EQ, n.left(), n.right(), node, dense, analysis, s,
            computed);
        if (dense) {
          cb.astore(s.condMask.get(node));
        } else {
          cb.invokevirtual(VECTOR_MASK, "toLong", TO_LONG);
          cb.lstore(s.cmpTmp);
          // kT = (E & vA & vB) | ~(vA | vB): both valid and equal, or both null. E on a null lane
          // is a comparison of undefined values and is masked off by the validity words.
          cb.lload(s.cmpTmp);
          loadWord(cb, s, s.wordRef.get(n.left()));
          cb.land();
          loadWord(cb, s, s.wordRef.get(n.right()));
          cb.land();
          loadWord(cb, s, s.wordRef.get(n.left()));
          loadWord(cb, s, s.wordRef.get(n.right()));
          cb.lor();
          cb.loadConstant(-1L);
          cb.lxor();
          cb.lor();
          cb.lstore(s.kt.get(node));
          // kF = ~kT: a lane is never unknown. The ~ sets the bits above the lane count, which
          // every consumer truncates, as for IsNotNull's.
          cb.lload(s.kt.get(node));
          cb.loadConstant(-1L);
          cb.lxor();
          cb.lstore(s.kf.get(node));
        }
      }
      case BoolColumn n -> {
        line(cb, analysis, node);
        // The data word of this lane group: the column's data buffer is a bitmap in the layout
        // of a validity bitmap, so it is read by the same helper, from the data segment.
        if (dense) {
          cb.aload(s.species(analysis.laneOf(node)));
          loadDataBits(cb, n, analysis, s);
          emitFromLong(cb, analysis.laneOf(node), analysis);
          cb.astore(s.condMask.get(node));
        } else {
          // kT = d & v; kF = ~d & v. The data bit under a null slot is arbitrary and v clears it.
          // The ~ sets the bits above the lane count, which every consumer truncates.
          loadDataBits(cb, n, analysis, s);
          cb.lstore(s.cmpTmp);
          cb.lload(s.cmpTmp);
          loadWord(cb, s, s.word[n.ordinal()]);
          cb.land();
          cb.lstore(s.kt.get(node));
          emitNot(cb, s.cmpTmp);
          loadWord(cb, s, s.word[n.ordinal()]);
          cb.land();
          cb.lstore(s.kf.get(node));
        }
      }
      case CondConst n -> {
        boolean isTrue = n.value() == Truth.TRUE;
        if (dense) {
          cb.aload(s.species(analysis.laneOf(node)));
          cb.loadConstant(isTrue ? -1L : 0L);
          emitFromLong(cb, analysis.laneOf(node), analysis);
          cb.astore(s.condMask.get(node));
        } else {
          cb.loadConstant(isTrue ? -1L : 0L);
          cb.lstore(s.kt.get(node));
          cb.loadConstant(n.value() == Truth.FALSE ? -1L : 0L);
          cb.lstore(s.kf.get(node));
        }
      }
      case BoolCompare n -> {
        emitCond(cb, n.left(), dense, analysis, s, computed);
        emitCond(cb, n.right(), dense, analysis, s, computed);
        line(cb, analysis, node);
        if (dense) {
          emitDenseBoolCompare(cb, n.op(), s.condMask.get(n.left()), s.condMask.get(n.right()));
          cb.astore(s.condMask.get(node));
        } else {
          emitBoolCompare(cb, n, s);
        }
      }
      case BoolNullSafeEq n -> {
        emitCond(cb, n.left(), dense, analysis, s, computed);
        emitCond(cb, n.right(), dense, analysis, s, computed);
        line(cb, analysis, node);
        if (dense) {
          emitDenseBoolCompare(cb, CompareOp.EQ, s.condMask.get(n.left()),
              s.condMask.get(n.right()));
          cb.astore(s.condMask.get(node));
        } else {
          int t1 = s.kt.get(n.left());
          int f1 = s.kf.get(n.left());
          int t2 = s.kt.get(n.right());
          int f2 = s.kf.get(n.right());
          // k = known words; kT = (t1 & t2) | (f1 & f2) | (~k1 & ~k2).
          emitAnd(cb, t1, t2);
          emitAnd(cb, f1, f2);
          cb.lor();
          emitOr(cb, t1, f1);
          emitNot(cb);
          emitOr(cb, t2, f2);
          emitNot(cb);
          cb.land();
          cb.lor();
          cb.lstore(s.kt.get(node));
          // kF = (t1 & f2) | (f1 & t2) | (k1 ^ k2): one known and the other not, or opposite.
          emitAnd(cb, t1, f2);
          emitAnd(cb, f1, t2);
          cb.lor();
          emitOr(cb, t1, f1);
          emitOr(cb, t2, f2);
          cb.lxor();
          cb.lor();
          cb.lstore(s.kf.get(node));
        }
      }
      case CondIf n -> {
        emitCond(cb, n.cond(), dense, analysis, s, computed);
        emitCond(cb, n.thenCond(), dense, analysis, s, computed);
        emitCond(cb, n.elseCond(), dense, analysis, s, computed);
        line(cb, analysis, node);
        if (dense) {
          // (c & t) | (~c & e): an unknown condition takes ELSE, and a dense body has none.
          cb.aload(s.condMask.get(n.cond()));
          cb.aload(s.condMask.get(n.thenCond()));
          cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
          cb.aload(s.condMask.get(n.cond()));
          cb.invokevirtual(VECTOR_MASK, "not", MASK_UNARY);
          cb.aload(s.condMask.get(n.elseCond()));
          cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
          cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
          cb.astore(s.condMask.get(node));
        } else {
          // The condition's known-true word picks THEN, everything else takes ELSE; kF likewise.
          emitChoice(cb, s.kt.get(n.cond()), s.kt.get(n.thenCond()), s.kt.get(n.elseCond()));
          cb.lstore(s.kt.get(node));
          emitChoice(cb, s.kt.get(n.cond()), s.kf.get(n.thenCond()), s.kf.get(n.elseCond()));
          cb.lstore(s.kf.get(node));
        }
      }
      case And n -> {
        emitCond(cb, n.left(), dense, analysis, s, computed);
        emitCond(cb, n.right(), dense, analysis, s, computed);
        line(cb, analysis, node);
        if (dense) {
          cb.aload(s.condMask.get(n.left()));
          cb.aload(s.condMask.get(n.right()));
          cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
          cb.astore(s.condMask.get(node));
        } else {
          cb.lload(s.kt.get(n.left()));
          cb.lload(s.kt.get(n.right()));
          cb.land();
          cb.lstore(s.kt.get(node));
          cb.lload(s.kf.get(n.left()));
          cb.lload(s.kf.get(n.right()));
          cb.lor();
          cb.lstore(s.kf.get(node));
        }
      }
      case Or n -> {
        emitCond(cb, n.left(), dense, analysis, s, computed);
        emitCond(cb, n.right(), dense, analysis, s, computed);
        line(cb, analysis, node);
        if (dense) {
          cb.aload(s.condMask.get(n.left()));
          cb.aload(s.condMask.get(n.right()));
          cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
          cb.astore(s.condMask.get(node));
        } else {
          cb.lload(s.kt.get(n.left()));
          cb.lload(s.kt.get(n.right()));
          cb.lor();
          cb.lstore(s.kt.get(node));
          cb.lload(s.kf.get(n.left()));
          cb.lload(s.kf.get(n.right()));
          cb.land();
          cb.lstore(s.kf.get(node));
        }
      }
      case Not n -> {
        emitCond(cb, n.child(), dense, analysis, s, computed);
        line(cb, analysis, node);
        if (dense) {
          cb.aload(s.condMask.get(n.child()));
          cb.invokevirtual(VECTOR_MASK, "not", MASK_UNARY);
          cb.astore(s.condMask.get(node));
        }
        // Masked: kT/kF are the child's, swapped - pure slot aliasing, planned, no code.
      }
      case CrossLane n -> {
        emitCond(cb, n.child(), dense, analysis, s, computed);
        line(cb, analysis, node);
        if (dense) {
          cb.aload(s.condMask.get(n.child()));
          emitMaskAcross(cb, analysis.laneOf(n.child()), analysis.laneOf(node), analysis, s);
          cb.astore(s.condMask.get(node));
        }
        // Masked: kT/kF are the child's, a bit a row at every lane - aliased, planned, no code.
      }
      case InRanges n -> emitInRanges(cb, n, dense, analysis, s, computed);
      case IsNotNull n when !dense && n.overCondition() -> {
        Cond c = (Cond) n.child();
        // Over a condition: known where it is known true or known false. kT = kT(c) | kF(c),
        // kF = ~kT - total, like the column form, and with the same truncation argument for
        // the ~ (VARKA-334). A dense body takes the arm below: no lane is unknown there.
        emitCond(cb, c, false, analysis, s, computed);
        line(cb, analysis, node);
        emitOr(cb, s.kt.get(c), s.kf.get(c));
        cb.lstore(s.kt.get(node));
        emitNot(cb, s.kt.get(node));
        cb.lstore(s.kf.get(node));
      }
      case IsNotNull n -> {
        if (n.child() instanceof DecimalColumn || n.child() instanceof DecimalWord) {
          // The decimal leaf's load and slot check, its value dropped: Spark's IS NULL reads a
          // valid row's value and raises on a slot outside the precision (VARKA-347), so the test
          // checks the slots in both bodies, the dense one included, where every row is valid.
          emitValue(cb, n.child(), dense, analysis, s, computed);
          cb.pop();
        }
        line(cb, analysis, node);
        if (dense) {
          // The dense body ran because every referenced input is null-free and no node makes
          // a null of valid inputs, so the predicate is constant true, over a column or a
          // condition alike.
          cb.aload(s.species(analysis.laneOf(node)));
          cb.loadConstant(-1L);
          emitFromLong(cb, analysis.laneOf(node), analysis);
          cb.astore(s.condMask.get(node));
        } else {
          // kT = word(child); kF = ~word(child) - total: both masks cover every lane. The
          // ~ also inverts a word's undefined bits above `lanes`; that is safe because
          // every consumer truncates (`fromLong` reads species-length bits,
          // `orValidityBitsAt` applies its lane mask) - the same invariant IfElse's ~kT
          // already relies on.
          int ref = n.child() instanceof BoolColumn b ? s.word[b.ordinal()]
              : s.wordRef.get(n.child());
          loadWord(cb, s, ref);
          cb.lstore(s.kt.get(node));
          loadWord(cb, s, ref);
          cb.loadConstant(-1L);
          cb.lxor();
          cb.lstore(s.kf.get(node));
        }
      }
      case IsNull n when !dense && n.overCondition() -> {
        Cond c = (Cond) n.child();
        // Over a condition: unknown where it is neither known true nor known false.
        // kF = kT(c) | kF(c), kT = ~kF - total, as IsNotNull's condition form with its two
        // halves swapped. A dense body takes the arm below: no lane is unknown there.
        emitCond(cb, c, false, analysis, s, computed);
        line(cb, analysis, node);
        emitOr(cb, s.kt.get(c), s.kf.get(c));
        cb.lstore(s.kf.get(node));
        emitNot(cb, s.kf.get(node));
        cb.lstore(s.kt.get(node));
      }
      case IsNull n -> {
        if (n.child() instanceof DecimalColumn || n.child() instanceof DecimalWord) {
          // The decimal leaf's load and slot check, as IsNotNull's above (VARKA-347).
          emitValue(cb, n.child(), dense, analysis, s, computed);
          cb.pop();
        }
        line(cb, analysis, node);
        if (dense) {
          // The dense body ran because every referenced input is null-free and no node makes
          // a null of valid inputs, so IS NULL is constant false, over a column or a
          // condition alike.
          cb.aload(s.species(analysis.laneOf(node)));
          cb.loadConstant(0L);
          emitFromLong(cb, analysis.laneOf(node), analysis);
          cb.astore(s.condMask.get(node));
        } else {
          // kT = ~word(child); kF = word(child) - total, IsNotNull's column form with its two
          // masks swapped. The ~ inverts a word's undefined bits above `lanes`; every consumer
          // truncates, as the comment on IsNotNull's arm records.
          int ref = n.child() instanceof BoolColumn b ? s.word[b.ordinal()]
              : s.wordRef.get(n.child());
          loadWord(cb, s, ref);
          cb.loadConstant(-1L);
          cb.lxor();
          cb.lstore(s.kt.get(node));
          loadWord(cb, s, ref);
          cb.lstore(s.kf.get(node));
        }
      }
    }
  }
}
