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

import java.util.ArrayList;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorWalk.WORD_ALL_TRUE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorWalk.WORD_DEAD;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.childrenOf;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoLowering.chronoChild;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoLowering.tailReadsMarchMonth;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBodyEmitter.BodyMode;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitBudget.*;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.Analysis.WordExpr;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.Analysis.WordOwner;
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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.NarrowGroupStore;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.CanonicalBits;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.HashStep;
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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.CanonicalFloat;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToIntegral;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToScale;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * The local-variable slots one emitted body uses, and the planner that assigns them.
 *
 * <p>A body - a loop method, the epilogue or a driver - is emitted against a fixed frame layout:
 * the segment addresses and the per-input validity words first, then the loop's own counters,
 * then one slot per node that needs one (its validity word, its condition masks, the temporaries
 * a lowering parks values in). {@link #plan} assigns them in one pass over the analysis, in the
 * order the emitters expect, and the emitters read them through the fields here rather than
 * numbering locals themselves. Two facts shape the layout. Slot numbers are part of the pinned
 * bytes: a slot allocated for a node that never reads it shifts every later local and moves the
 * oracle, so a slot is allocated on exactly the condition the emission uses it under. And a
 * validity word is planned by aliasing before allocation: a node whose word equals a child's
 * shares that child's reference, and only the words the body still reads once the bitmap pass
 * has taken over the roots' writes get a slot at all ({@link #liveWords}).
 */
final class Slots {
  /**
   * The inputs this body sets up, as a column mask: the kernel's referenced columns, or under
   * {@link VarkaEmitOptions#groupLocalSlots} a group's loop or epilogue method's own - the columns
   * its outputs read. An input outside it has no segment, null state or word in this frame.
   */
  long inputs;

  /** The nominal data / validity segment sizes in bytes (long slots). */
  int dataBytes;
  int validityBytes;
  final int[] srcSeg;
  final int[] srcValSeg;
  final int[] dead;
  final int[] hasNulls;
  final int[] word;
  final int[] dstSeg;
  final int[] dstValSeg;
  int ncTmp;
  /** The species local of the lane the loop is driven at. */
  int species;
  /**
   * In a kernel of several lanes, the species local of each lane other than the drive's - the
   * species of the driving species' width - keyed by lane; empty in a kernel of one lane.
   */
  final Map<Lane, Integer> otherSpecies = new java.util.LinkedHashMap<>();
  /** The lane the loop is driven at, which {@link #species} holds. */
  Lane drive;
  int lanes;
  int loopBound;
  int[] scalarArg;
  int[] broadcastSlot;
  /**
   * In a kernel of several lanes, each other lane's literal locals and their hoisted broadcasts,
   * beside {@link #scalarArg} and {@link #broadcastSlot}, which are the drive's; empty in a
   * kernel of one lane. A lane's slots index the literal table of its width, the int table for a
   * 32-bit lane and the long table for a 64-bit one. Two lanes of one width share that table,
   * so each lane has a local and a broadcast only for the slots its own nodes read, and -1 for
   * the slots of the other lane.
   */
  final Map<Lane, int[]> otherScalarArg = new java.util.LinkedHashMap<>();
  final Map<Lane, int[]> otherBroadcastSlot = new java.util.LinkedHashMap<>();
  int iVar;
  /**
   * Which of a loop iteration's int lane groups this body emission is emitting: 0, or the
   * group's index where a widening load spans more than one group. It selects the part a
   * narrow load converts from one whole load of the iteration's rows ({@link #iVar} is the
   * group's own first row); an epilogue emits one group an iteration and leaves it at 0.
   */
  int rowGroup;
  int byteOffset;
  int cmpTmp;
  int maskTmp;
  /** Per distinct value node: its validity-word reference (a long slot, an input's word
   * slot, or {@code WORD_ALL_TRUE}); aliased where the algebra makes it a copy. */
  final Map<VarkaVectorIR, Integer> wordRef = new HashMap<>();
  /** The value nodes whose word is computed into their own slot (not an alias). */
  final Set<VarkaVectorIR> ownWord = new HashSet<>();
  /** Per condition node, masked body: the known-true / known-false word slots. */
  final Map<VarkaVectorIR, Integer> kt = new HashMap<>();
  final Map<VarkaVectorIR, Integer> kf = new HashMap<>();
  /** The conditions whose kt/kf are computed (Not aliases its child's, swapped). */
  final Set<VarkaVectorIR> ownCond = new HashSet<>();
  /** Per condition node, dense body: the single mask local. */
  final Map<VarkaVectorIR, Integer> condMask = new HashMap<>();
  /**
   * The body's planned emitted set ({@link #emittedBody}), installed by {@code VarkaBodyEmitter}
   * before it emits the body ({@link #setReach}): which arm chains of a guard this body can
   * qualify it by ({@link Analysis#armChainsIn}). Not the outputs' full subtrees, since a guard
   * under a date whose materialized prefix the body loads is not emitted here.
   */
  private Set<VarkaVectorIR> reach;
  /**
   * {@link Analysis#armChainsIn} in this body of each node asked for ({@link #armChains}), kept
   * once computed so that the arm conditions emitted first, the guard's arm context and the
   * mechanism a guard reached read one list rather than filtering the chains again each.
   * {@link #setReach} empties it when it installs a different set, since the lists depend on
   * {@link #reach}.
   */
  private final Map<VarkaVectorIR, List<List<Analysis.ArmStep>>> armChainsByNode =
      new HashMap<>();
  /** Per node this body uses more than once: the local its first vector lands in (DAG-CSE). */
  final Map<VarkaVectorIR, Integer> sharedSlot = new HashMap<>();
  /** Per Greatest/Least (masked): the two operand temporaries the substitution needs. */
  final Map<VarkaVectorIR, int[]> pairTmp = new HashMap<>();
  /** the left operand, the right operand and the result of a checked
   *  {@link IntArith}, parked so the overflow mask can read all three. */
  final Map<VarkaVectorIR, int[]> intArithTmp = new HashMap<>();
  /**
   * The locals of an {@link IntDivide}: its dividend, its divisor (moved off {@code -1}
   * for an int remainder), its remainder and {@code pmod}'s running sum, planned in both
   * bodies; at the long lane {@link VarkaLongDivideLowering#LOCALS} in all.
   */
  final Map<VarkaVectorIR, int[]> intDivideTmp = new HashMap<>();
  /**
   * The vector locals of a long-lane {@link ConstDivide}: four for {@code emitMagicDivide}, one
   * for {@code emitHalfFirstDivide}, none for the conversion form; and the multiply-high form's
   * one at the int lane.
   */
  final Map<VarkaVectorIR, int[]> constDivideTmp = new HashMap<>();
  /** The locals of a conversion's AVX2 form ({@link VarkaConversionLowering#scratch}). */
  final Map<VarkaVectorIR, int[]> convertTmp = new HashMap<>();

  /**
   * The scratch local of a {@link RoundToIntegral}: its operand, read three times by the 2^52
   * construction and twice more by the NaN's compare where it is emitted. A {@link RoundToScale}
   * parks four here ({@code VarkaScaleRoundingLowering#emit}).
   */
  final Map<VarkaVectorIR, int[]> roundTmp = new HashMap<>();

  /** The scratch local of a {@link CanonicalFloat}: its operand, read by the add and the test. */
  final Map<VarkaVectorIR, int[]> canonTmp = new HashMap<>();
  /**
   * The long locals of a node's batch arguments ({@link VarkaBatchArgs}), one an argument; none
   * for a table, which the body gathers from.
   */
  final Map<VarkaVectorIR, int[]> batchArgLocal = new HashMap<>();
  /**
   * The vector locals of a zone node with steps or a table, as many as {@code
   * VarkaZoneLowering.vectorLocalCount} says: its operand first, or the operand's complement.
   */
  final Map<VarkaVectorIR, int[]> zoneTmp = new HashMap<>();
  /** The scratch locals of a {@link MathFinish}: its calling lanes, then its two operands. */
  final Map<VarkaVectorIR, int[]> finishTmp = new HashMap<>();
  /** The two operand locals of a {@link MathBinary}, so both are read untouched at every lane. */
  final Map<VarkaVectorIR, int[]> binaryTmp = new HashMap<>();
  /** Per DayOfWeek/WeekDay/NextDay: {@code emitFloorMod7}'s own original-value and fold
   * temporaries. NextDay needs no third slot for the date it reuses after the mod - its
   * emitValue arm keeps that copy on the operand stack instead (dup/swap). */
  final Map<VarkaVectorIR, int[]> dowTmp = new HashMap<>();
  /** Per calendar node: the civil-from-days temporaries, six vectors and two
   * masks - the decomposition is too long to keep on the operand stack. The first
   * {@code CHRONO_PREFIX_SLOTS} are the prefix fragment's and may be shared with a sibling
   * (see {@link #chronoPrefixTmp}); anything past them is the node's own, which is where
   * the leap-flag tail for {@code DayOfYear} keeps its two extra locals. */
  final Map<VarkaVectorIR, int[]> chronoTmp = new HashMap<>();
  /** Per prefix fragment: the {@code CHRONO_PREFIX_SLOTS} locals its run leaves its results
   * in. Two nodes with the same {@link FragmentKey} name the same locals, which is what lets
   * the second one skip the run - so this is planned even when
   * {@link VarkaEmitOptions#shareChronoPrefix} is off, it is simply never hit twice. */
  final Map<FragmentKey, int[]> chronoPrefixTmp = new HashMap<>();
  /**
   * The prefix fragments some tail of the lane group being emitted now reads the March-based
   * month out of. Filled by {@code planFragmentsReadingMonth} at the top of
   * {@code emitLaneGroup}, from that group's outputs and no others.
   *
   * <p>The lane group is the right scope precisely because {@link #emittedFragments} has it:
   * a fragment is re-earned in each lane group, so what has to be true is that every reader
   * of {@code t[5]} <i>in this group</i> is preceded by a write of it in this group, and
   * that is what this set decides. A wider scope - the body's whole output list, which is
   * every output of the kernel, since {@link #plan} walks them all - would keep the
   * month step in a {@code year(d)} loop method merely because {@code month(d)} is another
   * output emitted by a different method, which is the elision this set exists for.
   *
   * <p>Reading the map rather than the node being emitted is what makes the decision
   * order-independent under sharing: whichever sibling emits the prefix first, it emits the
   * month if any sibling in the group will read it.
   *
   * <p>The other bits, {@code t[0..4]}, are filled only under
   * {@link VarkaEmitOptions#elideUnreadLocals} ({@code VarkaChronoLowering.prefixReads}), where
   * a group that loads a materialized prefix loads only the vectors some tail reads; without the
   * switch only month readers are entered, and a fragment absent from the map reads no month.
   */
  final Map<FragmentKey, Integer> fragmentReads = new HashMap<>();
  /** The bit of {@link #fragmentReads} for the March-based month in {@code t[5]}. */
  static final int READS_MONTH = 1 << (Analysis.SCRATCH_VECTORS - 1);
  /**
   * The prefix fragments already emitted in the lane group being emitted now. Emit-time
   * state rather than plan-time, cleared at the top of {@code emitLaneGroup} for exactly the
   * reason its {@code computed} set is a fresh local there: a local's value does not survive
   * from one lane group to the next, so each one re-earns every fragment it uses. A body
   * emits one lane group per {@code Analysis.narrowGroups()}, so this is also per lane group
   * and never per body - which is what makes a fragment shared in the epilogue independent of
   * one shared in a loop method.
   */
  final Set<FragmentKey> emittedFragments = new HashSet<>();
  /**
   * Whether this body is an epilogue: the signal that loads and stores take their masked
   * overloads and the validity helpers their partial-group forms.
   */
  boolean epilogue;
  /**
   * The epilogue's bounds mask, a {@code VectorMask} local live for the whole single pass, or null
   * in every other body role - and, under {@link VarkaEmitOptions#elideUnreadLocals}, in an
   * epilogue nothing in which loads or stores under it ({@link #epilogueReadsMask}).
   */
  Integer epilogueMask;
  /** The driver's status accumulator (an int slot), where its callees' returns are ORed. */
  int status;
  /**
   * The guard's accumulated out-of-range mask, or null when nothing in this body sets one.
   * Non-null is exactly the signal that the method returns something other than a constant zero.
   * It is non-null exactly when this body emits a node in {@link Analysis#refusals}.
   */
  Integer guardAcc;
  /**
   * The status the method returns when {@link #guardAcc} is non-empty: the bits of every refusal
   * reason this body's nodes hold (VARKA-304). Exact when they hold one reason; otherwise the
   * candidates the one mask cannot tell apart. Zero when {@link #guardAcc} is null.
   */
  int guardStatus;
  /**
   * Under {@link VarkaEmitOptions#exactRefusalStatus}, in a body of more than one reason, each
   * reason's own mask, in enum order, the first in {@link #guardAcc}'s slot and the rest after
   * it; null otherwise, which is what keeps every other body's slot numbering the one mask's.
   */
  EnumMap<Analysis.Refusal, Integer> guardAccByReason;
  /**
   * Per pair of bounds the loop body's min-and-max guards check
   * ({@link Analysis#accumulatesRange}), the first of two vector locals: the lane-wise min of every
   * vector guarded against those bounds, started at {@code broadcast(lo)}, and after it the
   * lane-wise max, started at {@code broadcast(hi)}. Once after the loop, a min below {@code lo}
   * or a max above {@code hi} becomes the lanes that fold into {@link #guardAcc}
   * ({@code VarkaBodyEmitter.emitRangeFold}). Ordered by the bounds, so the slots do not depend on
   * a hash order. Empty in every other body.
   */
  final SortedMap<Bounds, Integer> rangeAcc = new TreeMap<>();

  /** A guard's inclusive bounds, as {@link #rangeAcc} keys its accumulators. */
  record Bounds(long lo, long hi) implements Comparable<Bounds> {
    @Override
    public int compareTo(Bounds o) {
      int c = Long.compare(lo, o.lo);
      return c != 0 ? c : Long.compare(hi, o.hi);
    }
  }

  /**
   * one {@code long} accumulator per output whose validity this body writes a word at a time, or
   * {@code -1} for an output that keeps the per-lane-group read-modify-write. Null in every body
   * that does not word-write at all, which is what keeps such a body's slot numbering - and so
   * its bytes - the same as if word writes did not exist.
   */
  int[] validityAcc;

  /**
   * The data bitmap's accumulator of each {@link BoolOutput} root this body writes a word at a
   * time, beside its {@link #validityAcc}, or {@code -1} for every other output. Null in every
   * body with no such root, and numbered after every validity accumulator, so a body without a
   * boolean output takes no slot for it and keeps the numbering, and so the bytes, its other
   * locals give it (`VARKA-27.md` 2.2).
   */
  int[] dataAcc;

  /**
   * The combined narrow store's accumulator of each output whose store species spans more than
   * one int lane group (`VarkaBodyEmitter.emitCombinedNarrowStore`), or {@code -1} for every
   * other output. Null in every body that writes no such store - every body under the masked
   * form - so the masked form's slots, and so its bytes, stay as they were.
   */
  int[] narrowStoreAcc;

  /**
   * The one local a combined narrow store converts its group's part into before ORing it into
   * the accumulator, shared by every such root of the body; {@code -1} where the body has none.
   */
  int narrowStoreTmp = -1;

  /**
   * Per guarded node: the local the guarded vector is parked in while the guard compares it,
   * since that vector has to stay on the operand stack for the parent. What is guarded differs
   * by node. For {@code AddDays}/{@code SubDays} it is the node's own result, checked
   * against the range the calendar lowering is exact over. For {@code AddMonths} it
   * is the month count operand, checked against the range the magic multiply is exact over,
   * and so parked before the node's own value exists at all.
   */
  final Map<VarkaVectorIR, Integer> guardTmp = new HashMap<>();

  /**
   * Per {@link DecimalColumn}: the two vectors of sixteen-byte slots a lane group loads, each
   * holding half the group's rows as low and high words, parked because both shuffles read both.
   * The low words the shuffle takes are parked in {@link #guardTmp}. Per 128-bit column, keyed
   * by its {@link VarkaLeafNodes.DecimalPair}: the same two vectors, then the low and the high
   * words
   * the two shuffles take, which the check and every visit of either word read. On the int lane
   * the entry is instead the four long vectors of slots a group of int rows loads, then the low
   * words of its two halves, which are parked here and not in {@code guardTmp}.
   */
  final Map<VarkaVectorIR, int[]> decimalTmp = new HashMap<>();

  /**
   * In a body that loads a {@link DecimalColumn}, the two shuffles built once in its prologue: the
   * even lanes of two vectors, which are the slots' low words, and the odd lanes, their high
   * words. Null in every other body, which keeps its locals numbered as they were.
   */
  int[] decimalShuffle;

  /**
   * In a body that loads a {@link DecimalColumn} under a non-default form of
   * {@code VarkaEmitOptions#decimalLoad} or under {@code decimalCheckShuffleFree}, three lane
   * masks built once in its prologue, which {@code compress} and the shuffle-free check read: the
   * even lanes, the odd lanes, and the lanes of a group's second vector that hold high words -
   * the odd ones, and at one long lane its one lane. Null otherwise, so the default form's locals
   * are numbered as they were.
   */
  int[] decimalLaneMasks;

  /**
   * In a body that loads a {@link DecimalColumn} under {@code decimalLoad=SELECT_FROM}, the two
   * index vectors built once in its prologue: {@code 0, 2, 4, ...}, which picks the slots' low
   * words out of two vectors, and {@code 1, 3, 5, ...}, their high words. Null otherwise.
   */
  int[] decimalIndex;

  /**
   * In a body that stores a {@link WidenDecimal} or an {@link InterleaveDecimal} root, the
   * decimal store's two interleaves built once in its
   * prologue: the shuffles {@code Z0} and {@code Z1}, or under
   * {@code decimalStore=SELECT_FROM} the index vectors {@code I0} and {@code I1}
   * ({@code VarkaBodyEmitter.emitDecimalStore}). Null in every other body, which keeps its locals
   * numbered as they were.
   */
  int[] decimalZip;

  /**
   * Per {@link WidenDecimal} root: its words {@code lo} and their sign extensions {@code hi},
   * parked because each of the two interleaves reads both; per {@link InterleaveDecimal} root,
   * its low and its high words.
   */
  final Map<VarkaVectorIR, int[]> decimalStoreTmp = new HashMap<>();

  /**
   * {@link InRanges}' three locals: the value it tests (a vector), the loop's range index (an
   * int) and the mask it accumulates (a {@code VectorMask}).
   */
  final Map<VarkaVectorIR, int[]> rangeTmp = new HashMap<>();

  /** {@code MakeDate}'s {@code MAKE_DATE_TMP_COUNT} locals. */
  final Map<VarkaVectorIR, int[]> makeDateTmp = new HashMap<>();

  /**
   * the word slots this body stored ( {@code storeWord} ) and how often it loaded each (
   * {@code loadWord} ). {@code assertWordsLive} reads them at the end of a loop or epilogue
   * body: every word the body defines must be read at least once, and every word it reads must be
   * one it defined. The inventory of word consumers in {@code VARKA-70.md} 2.2 is how the
   * liveness rule was designed; these counters are what keep a consumer that inventory missed
   * from being missed silently, since {@code loadWord} is the one call every consumer reads a
   * word through.
   */
  final Map<Integer, Integer> wordUses = new HashMap<>();
  final Set<Integer> wordDefs = new HashSet<>();
  /**
   * the input word slots this body never reads. Allocated all the same, so the masked layout
   * stays the dense one's and a method whose every word is dead comes out byte-identical to its
   * dense twin; never stored, and {@code loadWord} refuses them. Empty when
   * {@link VarkaEmitOptions#validityByBitmap} is off.
   */
  final Set<Integer> deadRefs = new HashSet<>();

  /**
   * The loop-method group this body is planned for, or -1 for the driver and for the single
   * epilogue of the form without a byte budget. A calendar node reads it to tell whether its
   * group produces a materialized prefix or consumes one (VARKA-198).
   */
  int group = -1;
  /**
   * Under a materialized prefix (VARKA-198): the one {@code MemorySegment} local over the whole
   * scratch, which a body that stores or loads a region addresses at
   * {@code byteOffset + (region * SCRATCH_VECTORS + k) * dataBytes}; -1 in a body that touches
   * no region. One segment rather than one per vector: every segment object a loop method
   * keeps live is a set of session and bounds checks C2 hoists before the loop once it stops
   * scalar-replacing them, and six per region were enough to tip the producer's loop into the
   * profiled-predicate deoptimization cycle (`VARKA-198.md` 12). Allocated after every
   * other slot, so no other local moves.
   */
  int scratchSeg = -1;
  /**
   * Whether this body runs its per-lane calls as a scalar strip (VARKA-784.md 3.1): a dense loop
   * body of a kernel with strip calls ({@link Analysis#stripPlan}), at least one of which the
   * body emits (not every node its outputs' subtrees hold, {@link #emittedBody}). A call node
   * then emits the load of its result plane in every stage, and the loop is the chunk loop of
   * {@code VarkaBodyEmitter.emitStripLoop}. False in the masked body and the epilogue, which keep
   * the per-lane form.
   */
  boolean strip;
  /** The strip's chunk start, chunk end and scalar loops' row, ints; -1 unless {@link #strip}. */
  int stripStart = -1;
  int stripEnd = -1;
  int stripRow = -1;
  /**
   * The chunk's origin in the scratch and the bytes between its planes, longs; -1 unless
   * {@link #strip}. A chunk of {@code n} rows holds its planes together, {@code n * 8} bytes
   * apart (VARKA-784.md 3.3); see {@code VarkaStripEmitter.emitChunkLayout}.
   */
  int stripOrigin = -1;
  int stripPlane = -1;
  /** The strip calls this body's outputs reach, by level: element {@code L - 1} is level L. */
  final List<List<Analysis.StripCall>> stripLevels = new ArrayList<>();
  /** The rows of one chunk; see {@code Analysis.stripChunk}. */
  int stripChunk;
  /**
   * The {@code int[]} a gathering {@link TableLookup}, or a zone node under {@link
   * ZoneForm#TABLE}, spills its index vector into: the thread's own ({@code
   * VarkaScratch.lookupSpill}), shared by every such node, and -1 where the body has none.
   * Allocated after every other slot, so no other local moves.
   */
  int lookupSpill = -1;
  /**
   * Where the index map of an input starts in {@code scalarArgs}, by the input, for each one that a
   * zone node of the body reads ({@link Analysis#indexMaps}). Numbered with the spill, at the end.
   */
  final Map<Integer, Integer> indexMapStart = new HashMap<>();
  /**
   * The index vector a per-lane {@link TableLookup} reads its lanes from, one local shared by
   * every lookup of the body; -1 where the body has none. After {@link #lookupSpill}.
   */
  int lookupIndex = -1;
  /** The dates whose materialized prefix this body has already stored for the lane group being
   * emitted; see the producer's side of {@code VarkaChronoLowering.emitChronoPrefixOnce}. */
  final Set<VarkaVectorIR> storedPrefixes = new HashSet<>();
  /** As {@link #storedPrefixes}, for the local times of {@link Analysis#storedLocals}. */
  final Set<VarkaVectorIR> storedLocals = new HashSet<>();
  /**
   * The dates whose materialized prefix this body loads (see {@code VARKA-198.md}) and which it
   * visits all the same, for a validity word that is their own and read by something it emits.
   * Decided with the word liveness in {@link #liveWords} and read by
   * {@code VarkaChronoLowering.emitChronoPrefixOnce}, so the walk that decides which words are
   * live and the emission that loads them answer the question once.
   * Empty in a dense body, which has no words. The instant under a local time that the body loads
   * ({@link Analysis#storedLocals}) is held to the same rule and is here too.
   */
  final Set<VarkaVectorIR> visitedMaterializedDates = new HashSet<>();
  /**
   * The inputs only a skipped date's subtree reads: columns this body's trees reference and its
   * emission does not (see {@link #visitedMaterializedDates}). They keep their slots, since the
   * word algebra tells inputs apart by slot, but a body sets up no segment for one whose word it
   * does not read.
   */
  long skippedColumns;
  /**
   * The words this body still reads, or null for all of them ({@link #liveWords}): what
   * {@link #fragmentKey} tells a dead word by, so that a fragment's key is known before any word
   * slot is numbered and the use count of {@link #bodyUses} asks it as the lowering does.
   */
  Set<WordOwner> liveWordOwners;
  /**
   * The nodes this body emits, decided in {@link #plan} before any slot is numbered: its
   * outputs' subtrees less the date whose materialized prefix it loads and does not visit, and
   * less a dense body's null test's condition. This, not the outputs' full subtrees, is the
   * arm-chain reach {@code VarkaBodyEmitter.emitLaneGroup} gives the emission: a guard under a
   * date the body loads is not emitted here, so its arm conditions must not be either - a
   * column they read has no data segment planned (the duplicated variant the nightly fuzz found,
   * VARKA-616). Null in a driver body, which runs only the shared prologue and emits no lane
   * group.
   */
  Set<VarkaVectorIR> emittedBody;
  /**
   * The nodes without a shared slot this lane group has emitted, cleared with the walk's
   * {@code computed} set: a second visit of one means {@link #bodyUses} counted it too low, which
   * {@code VarkaVectorWalk.emitValue} refuses rather than recompute the node's subtree.
   */
  final Set<VarkaVectorIR> emittedUnshared = new HashSet<>();

  /**
   * The 128-bit decimal columns, by their {@link VarkaLeafNodes.DecimalPair}, whose slots the body
   * being emitted has loaded and checked: the first visit of either word loads and parks both,
   * and every later one reads its parked word. Cleared with {@link #emittedUnshared}, at the
   * start of each body, so a group split by the budget loads its own.
   */
  final Set<VarkaLeafNodes.DecimalPair> pairLoaded = new HashSet<>();

  /**
   * Per {@link PairRemainder}, by its {@link PairRemainder#low()}: the
   * {@link VarkaPairRemainderLowering#LOCALS} locals its computation parks its operands, its
   * temporaries, both words of the answer and its zero divisors' mask in.
   */
  final Map<PairRemainder, int[]> remainderTmp = new HashMap<>();

  /**
   * The pair remainders, by their low word, the body being emitted has computed: the first visit
   * of either word computes and parks both. Cleared with {@link #pairLoaded}.
   */
  final Set<PairRemainder> remainderComputed = new HashSet<>();

  Slots(int numInputs, int numOutputs) {
    srcSeg = new int[numInputs];
    srcValSeg = new int[numInputs];
    dead = new int[numInputs];
    hasNulls = new int[numInputs];
    word = new int[numInputs];
    dstSeg = new int[numOutputs];
    dstValSeg = new int[numOutputs];
  }

  // Under elideUnreadLocals a body builds a segment or the epilogue's mask only where a predicate
  // says something reads it. A reader the predicate missed reads a local never built; these
  // accessors make that fail at the first emission naming the predicate, rather than as an
  // unboxing NullPointerException or a CodeBuilder's complaint about local -1.

  /** The species local of {@code lane}: the driving lane's, or another lane's of the kernel. */
  int species(Lane lane) {
    if (lane == drive) {
      return species;
    }
    Integer other = otherSpecies.get(lane);
    if (other == null) {
      throw VarkaErrors.illegalState("the " + lane + " species is read in a kernel driven at the "
          + drive + " lane that holds no value of it");
    }
    return other;
  }

  /** The literal locals of {@code lane}'s table; see {@link #otherScalarArg}. */
  int[] scalarArgs(Lane lane) {
    return lane == drive ? scalarArg : otherScalarArg.get(lane);
  }

  /** The hoisted broadcasts of {@code lane}'s literals, or null where none are hoisted. */
  int[] broadcastSlots(Lane lane) {
    return lane == drive ? broadcastSlot : otherBroadcastSlot.get(lane);
  }

  /** The epilogue's bounds mask local; see {@link #epilogueReadsMask}. */
  int epilogueMask() {
    if (epilogueMask == null) {
      throw VarkaErrors.illegalState(
          "the epilogue's mask is read but not built: Slots.epilogueReadsMask missed a reader");
    }
    return epilogueMask;
  }

  /** Input {@code i}'s data segment local; see the value columns in {@link #plan}. */
  int srcSeg(int i) {
    if (srcSeg[i] < 0) {
      throw VarkaErrors.illegalState("input " + i + "'s data segment is read but not built: "
          + "Slots.plan's value columns missed a reader");
    }
    return srcSeg[i];
  }

  /** Output {@code o}'s validity segment local; see {@code buildsValiditySegment}. */
  int dstValSeg(int o) {
    if (dstValSeg[o] < 0) {
      throw VarkaErrors.illegalState("output " + o + "'s validity segment is read but not "
          + "built: VarkaBodyEmitter.buildsValiditySegment missed a writer");
    }
    return dstValSeg[o];
  }

  // The nodes a body emits, and the arm chains its guards are qualified by there.

  /**
   * Installs the nodes this body emits, which the arm chains of its guards are filtered by. Every
   * lane group of one body installs the same planned set, so a set equal to the one installed is
   * left alone and its arm chains stay computed; {@link java.util.AbstractSet#equals} answers an
   * identical instance at once, so the repeated installs stay cheap.
   */
  void setReach(Set<VarkaVectorIR> reached) {
    if (reached.equals(reach)) {
      return;
    }
    reach = reached;
    armChainsByNode.clear();
  }

  /**
   * Whether this body's planned emitted set contains {@code node}; see {@link #setReach}. A body
   * emitted without it fails here rather than answering that it emits nothing, which would skip
   * its guards' arm conditions silently.
   */
  boolean reaches(VarkaVectorIR node) {
    if (reach == null) {
      throw VarkaErrors.illegalState("a body asked which nodes it reaches before "
          + "Slots.setReach was called: VarkaBodyEmitter sets it before it emits a body");
    }
    return reach.contains(node);
  }

  /**
   * The arm chains {@code node}'s guard is qualified by in this body, {@link
   * Analysis#armChainsIn} over {@link #reach}, computed the first time a node is asked for.
   */
  List<List<Analysis.ArmStep>> armChains(VarkaVectorIR node, Analysis analysis) {
    return armChainsByNode.computeIfAbsent(node, n -> analysis.armChainsIn(n, reach));
  }

  /**
   * Assigns every local slot the body needs, including the per-node word and condition slots,
   * with word aliasing: a node whose validity equals one child's (a literal offset, a unary
   * op) shares that child's reference instead of recomputing it. Per-node slots are planned
   * only for the body roles that emit them - the vector-walk slots for a loop or epilogue
   * method, neither for the driver, which runs only the shared prologue.
   *
   * <p>With {@code perGroup} the body gets slots only for the outputs in {@code outputIdx}
   * and the literals their trees reference, and every other output or literal slot is {@code -1}
   * so that an emission which reaches for one fails to build rather than reading a stale local.
   * A group's loop and epilogue methods plan this way (VARKA-87): setting up every output of the
   * kernel in every group was the term that grew each group's methods with the whole kernel
   * ({@code VARKA-87.md} 2.6.2). The driver keeps planning for every output, since it
   * zeroes and serves them all. {@code group} is the loop-method group whose loop or epilogue
   * method this plans, or {@code -1} for the driver and for the single epilogue of the form
   * without a byte budget.
   */
  static Slots plan(boolean dense, BodyMode mode, List<VarkaVectorIR> outputs,
      List<Integer> outputIdx, Analysis analysis, int numLiterals, boolean perGroup,
      int group) {
    int numInputs = analysis.numInputs;
    Slots s = new Slots(numInputs, outputs.size());
    s.group = group;
    // What this body emits, decided before any slot is numbered: its outputs' subtrees, less the
    // subtree of a date whose materialized prefix it loads and does not visit (see liveWords).
    // Everything planned below - the guard accumulator, the per-node scratch locals, the literals,
    // the input segments - follows the emitted set, so a node the emission skips costs nothing.
    Set<VarkaVectorIR> tree = new HashSet<>();
    for (int o : outputIdx) {
      Analysis.collectReached(outputs.get(o), tree);
    }
    // Which words this body still reads, or null for "all of them" - the pass off, or a dense
    // body, which has no words.
    Set<WordOwner> live = !dense && mode != BodyMode.DRIVER && analysis.options.validityByBitmap()
        ? liveWords(outputs, outputIdx, analysis, group, s.visitedMaterializedDates)
        : null;
    Set<VarkaVectorIR> emitted = tree;
    if (mode != BodyMode.DRIVER) {
      // The walk runs for every lane-group body, so every skip the emission makes is the body's
      // emitted set here without a second rule to extend: the body emits less than the tree where
      // a group loads a materialized prefix, or where a dense body skips the condition under a
      // null test (emittedNodes).
      // Without the liveness pass every own word is live, so a loaded date is visited exactly
      // when its word is its own: the rule liveWords states, with nothing dead. A dense body has
      // no words and visits none.
      java.util.function.Predicate<VarkaVectorIR> visits = dense ? date -> false
          : live == null ? date -> analysis.wordOwner.get(date) instanceof WordOwner.Own
          : s.visitedMaterializedDates::contains;
      emitted = emittedNodes(outputs, outputIdx, analysis, group, visits, dense);
      if (live == null && !dense) {
        for (VarkaVectorIR node : emitted) {
          VarkaVectorIR date = skippedOperand(analysis, group, node);
          if (date != null && visits.test(date)) {
            s.visitedMaterializedDates.add(date);
          }
        }
      }
    }
    final Set<VarkaVectorIR> body = emitted;
    if (mode != BodyMode.DRIVER) {
      s.emittedBody = body;
    }
    s.liveWordOwners = live;
    // How often this body visits each node; see bodyUses. Only a loop or epilogue body walks
    // vectors, and the count decides two things there: its shared slots under CSE (VARKA-223) or
    // for a composite's words by construction (Analysis.sharedWords), and under
    // elideUnreadLocals which columns it reads for their values (VARKA-239). No other plan pays
    // for it.
    boolean elide = analysis.options.elideUnreadLocals();
    final Map<VarkaVectorIR, Integer> bodyUses =
        (mode == BodyMode.LOOP || mode == BodyMode.EPILOGUE)
            && (analysis.options.cse() || elide || !analysis.sharedWords.isEmpty())
            ? analysis.bodyUses.computeIfAbsent(List.of(List.copyOf(outputIdx), group, dense),
                k -> bodyUses(body, outputs, outputIdx, analysis, group, dense, s))
            : Map.of();
    // The columns this body reads for their values, under elideUnreadLocals: those the walk visits.
    // A column only an isNotNull reads, for its validity word, is not one of them, and maps no
    // data segment (VarkaBodyEmitter.emitInputState).
    long valueColumns = ~0L;
    if (elide && (mode == BodyMode.LOOP || mode == BodyMode.EPILOGUE)) {
      valueColumns = 0L;
      for (Map.Entry<VarkaVectorIR, Integer> e : bodyUses.entrySet()) {
        int ordinal = VarkaVectorIR.inputOrdinal(e.getKey());
        if (ordinal >= 0 && e.getValue() > 0) {
          valueColumns |= 1L << ordinal;
        }
      }
    }
    long treeColumns = 0L;
    long bodyColumns = 0L;
    for (VarkaVectorIR node : tree) {
      int ordinal = VarkaVectorIR.inputOrdinal(node);
      if (ordinal >= 0) {
        treeColumns |= 1L << ordinal;
        if (body.contains(node)) {
          bodyColumns |= 1L << ordinal;
        }
      }
    }
    s.skippedColumns = treeColumns & ~bodyColumns;
    int slot = analysis.firstLocal();
    s.dataBytes = slot;
    slot += 2;
    s.validityBytes = slot;
    slot += 2;
    java.util.BitSet planned = new java.util.BitSet(outputs.size());
    for (int o : outputIdx) {
      planned.set(o);
    }
    // Group-local frames (VARKA-191): see the body node set below. Decided here because it
    // decides which inputs get slots, and the input slots come before the nodes'. A one-group
    // kernel's columns are the kernel's, so its input slots are numbered exactly as before.
    boolean groupLocal = perGroup && analysis.options.groupLocalSlots();
    s.inputs = analysis.referencedColumns;
    // A driver from a table reads no input (VarkaBodyEmitter.emitTableDriver), so it plans
    // none; see the output segments and literals below.
    boolean strippedDriver = mode == VarkaBodyEmitter.BodyMode.DRIVER
        && analysis.options.driverOutputTable();
    if (strippedDriver) {
      s.inputs = 0L;
    }
    if (groupLocal) {
      s.inputs = 0L;
      for (int o : outputIdx) {
        s.inputs |= analysis.columns.get(outputs.get(o));
      }
    }
    // Under `driverOutputTable` the driver maps no output segment
    // (VarkaBodyEmitter.emitTableDriver).
    for (int o = 0; o < outputs.size(); o++) {
      if ((perGroup && !planned.get(o)) || strippedDriver) {
        s.dstSeg[o] = -1;
        s.dstValSeg[o] = -1;
        continue;
      }
      s.dstSeg[o] = slot++;
      s.dstValSeg[o] = VarkaBodyEmitter.buildsValiditySegment(analysis, dense, mode, outputs, o)
          ? slot++ : -1;
    }
    for (int i = 0; i < numInputs; i++) {
      if ((s.inputs >>> i & 1L) != 0) {
        s.srcSeg[i] = (valueColumns >>> i & 1L) != 0 ? slot++ : -1;
        s.srcValSeg[i] = slot++;
        s.dead[i] = slot++;
        s.hasNulls[i] = slot++;
        s.word[i] = slot;
        slot += 2;
      }
    }
    s.ncTmp = slot++;
    s.drive = analysis.lane;
    s.species = slot++;
    s.lanes = slot++;
    s.loopBound = slot++;
    // The literal locals: the drive lane's here, and in a kernel of several lanes each other
    // lane's after the drive's broadcasts below, in the enum's order, so that the numbering
    // follows from which lanes a kernel holds and not from the order the plan met them. A lane's
    // slots index the table of its width, the int table at 32 bits and the long table at 64.
    // Two lanes of one width share that table, which only a kernel holding a floating lane has
    // (an int and a float lane, or a long and a double one), so such a kernel plans each lane's
    // locals and broadcasts only for the slots its own nodes read (`perLane`). A long kernel of
    // int values has a table per lane, so each lane numbers every slot below its highest, read
    // or not. A single-lane kernel's one table is `numLiterals` long.
    List<Lane> others = new ArrayList<>();
    for (VarkaVectorIR.LaneType type : VarkaVectorIR.LaneType.values()) {
      if (analysis.otherLanes().contains(type)) {
        others.add(Lane.of(type));
      }
    }
    boolean otherLanes = !others.isEmpty();
    boolean perLane = otherLanes && (analysis.lane.laneType.isFloating()
        || others.stream().anyMatch(o -> o.laneType.isFloating()));
    int driveLiterals = otherLanes ? analysis.literalsOf(analysis.lane) : numLiterals;
    s.scalarArg = new int[driveLiterals];
    java.util.BitSet usedLiterals =
        perGroup || perLane ? new java.util.BitSet(numLiterals) : null;
    Map<VarkaVectorIR.LaneType, java.util.BitSet> usedOtherLiterals = new HashMap<>();
    if (usedLiterals != null) {
      for (VarkaVectorIR node : body) {
        if (node instanceof VarkaLeafNodes.LiteralSlot l) {
          // By the lane the literal is emitted at: a narrow literal of a 32-bit kernel is the
          // int drive's, widened as its column is.
          Lane at = analysis.laneOf(l);
          if (otherLanes && at != analysis.lane) {
            usedOtherLiterals.computeIfAbsent(at.laneType, k -> new java.util.BitSet())
                .set(l.index());
          } else {
            usedLiterals.set(l.index());
          }
        }
      }
    }
    for (int j = 0; j < driveLiterals; j++) {
      // A driver reads no literal - only the loops and epilogues do - so under
      // `driverOutputTable`, which strips the driver to what it reads, none is hoisted there.
      if ((usedLiterals != null && !usedLiterals.get(j)) || strippedDriver) {
        s.scalarArg[j] = -1;
        continue;
      }
      s.scalarArg[j] = slot;
      // A long occupies two JVM locals; an int one. Stepping by the lane's own width is what
      // keeps two long literals from overlapping in the frame.
      slot += analysis.lane.localWidth;
    }
    // Broadcasts are hoisted into vector locals only where they are used - the loop methods - and
    // only in the regime where the hoist measures as a win (see `VARKA-9.md`): one output, at
    // most HOIST_LITERALS (16) literals. Any wider body inlines them at each use and lets C2
    // rematerialize under register pressure (VARKA-10.md).
    boolean hoist = mode == BodyMode.LOOP && outputs.size() == 1
        && numLiterals <= HOIST_LITERALS;
    s.broadcastSlot = hoist ? new int[driveLiterals] : null;
    if (s.broadcastSlot != null) {
      for (int j = 0; j < driveLiterals; j++) {
        // In a kernel whose lanes share a table a slot the drive does not read gets no vector
        // local; every other kernel numbers one for every slot.
        s.broadcastSlot[j] = perLane && s.scalarArg[j] < 0 ? -1 : slot++;
      }
    }
    for (Lane other : others) {
      // Each other lane's species and literal table, in a kernel of several lanes.
      s.otherSpecies.put(other, slot++);
      int otherLiterals = analysis.literalsOf(other);
      int[] scalarArgs = new int[otherLiterals];
      java.util.BitSet used = usedOtherLiterals.get(other.laneType);
      for (int j = 0; j < otherLiterals; j++) {
        boolean unused = usedLiterals != null && (used == null || !used.get(j));
        if (unused || strippedDriver) {
          scalarArgs[j] = -1;
          continue;
        }
        // A long or a double occupies two JVM locals, as the drive's own table steps.
        scalarArgs[j] = slot;
        slot += other.localWidth;
      }
      s.otherScalarArg.put(other, scalarArgs);
      if (hoist) {
        int[] broadcasts = new int[otherLiterals];
        for (int j = 0; j < otherLiterals; j++) {
          broadcasts[j] = perLane && scalarArgs[j] < 0 ? -1 : slot++;
        }
        s.otherBroadcastSlot.put(other, broadcasts);
      }
    }
    s.iVar = slot++;
    s.byteOffset = slot;
    slot += 2;
    s.cmpTmp = slot;
    slot += 2;
    s.maskTmp = slot++;
    s.status = slot++;
    // Group-local frames (VARKA-191): a group's loop and epilogue methods plan over the nodes they
    // emit - their own outputs' subtrees - and no others, so a frame and the planning of it are
    // the group's size and not the kernel's. The driver keeps the kernel: it zeroes every output
    // and runs the bitmap pass. The body's nodes are visited in the kernel's topological order,
    // sorted by their line numbers rather than filtered out of the whole order, so children still
    // precede parents where the word aliasing below depends on it, and a one-group kernel's
    // slots are numbered exactly as before - the byte identity the switch's tests pin. A node
    // outside the set gets no slot, so a body that reached for one fails to build rather than
    // read a stale local, the discipline the -1 output and literal slots above keep. With the
    // byte budget off there are no per-group frames to plan (perGroup is false), and the option
    // changes nothing.
    Set<VarkaVectorIR> bodyNodes = null;
    List<VarkaVectorIR> order = analysis.topoOrder;
    if (groupLocal) {
      bodyNodes = tree;
      List<VarkaVectorIR> sorted = new ArrayList<>(bodyNodes);
      sorted.sort(java.util.Comparator.comparingInt(analysis.lineNumbers::get));
      order = sorted;
    }
    // One accumulator per body, and only in a loop or epilogue body that emits a refusing node:
    // the caller acts on the batch, not the lane, and a body with nothing to guard keeps the slot
    // numbering - and so the bytes - unchanged, whichever way the options are set. The driver
    // guards nothing.
    var reasons = EnumSet.noneOf(Analysis.Refusal.class);
    if (mode != BodyMode.DRIVER && !analysis.refusals.isEmpty()) {
      for (VarkaVectorIR node : body) {
        Analysis.Refusal reason = analysis.refusals.get(node);
        if (reason != null) {
          reasons.add(reason);
        }
      }
    }
    if (!reasons.isEmpty()) {
      s.guardAcc = slot;
      // A body of one reason reports it exactly with one mask, so it emits what the default does.
      if (analysis.options.exactRefusalStatus() && reasons.size() > 1) {
        s.guardAccByReason = new EnumMap<>(Analysis.Refusal.class);
        for (Analysis.Refusal reason : reasons) {
          s.guardAccByReason.put(reason, slot++);
        }
      } else {
        slot++;
      }
      for (Analysis.Refusal reason : reasons) {
        s.guardStatus |= reason.status;
      }
      // The min-and-max accumulators, two per pair of bounds, after the masks: a body without a
      // stored-value guard in a loop numbers every later local as it did before VARKA-379 11.
      for (VarkaVectorIR node : body) {
        if (analysis.accumulatesRange(node, mode == BodyMode.LOOP)) {
          GuardedRange g = (GuardedRange) node;
          s.rangeAcc.putIfAbsent(new Bounds(g.lo(), g.hi()), -1);
        }
      }
      for (Map.Entry<Bounds, Integer> e : s.rangeAcc.entrySet()) {
        e.setValue(slot);
        slot += 2;
      }
      if (reasons.contains(Analysis.Refusal.DECIMAL_SLOT)) {
        s.decimalShuffle = new int[] {slot++, slot++};
        // The decimal load's other forms take their constants after the shuffles, so that a body
        // under the default form numbers every later local as it did (VARKA-347 2.2).
        boolean leaf = false;
        for (VarkaVectorIR node : body) {
          leaf |= node instanceof DecimalColumn d && d.lane() == VarkaVectorIR.LaneType.LONG;
        }
        VarkaEmitOptions.DecimalLoad form = analysis.options.decimalLoad();
        if (leaf && (form == VarkaEmitOptions.DecimalLoad.COMPRESS
            || analysis.options.decimalCheckShuffleFree())) {
          s.decimalLaneMasks = new int[] {slot++, slot++, slot++};
        }
        if (leaf && form == VarkaEmitOptions.DecimalLoad.SELECT_FROM) {
          s.decimalIndex = new int[] {slot++, slot++};
        }
      }
    }
    var families = EnumSet.noneOf(Analysis.Refusal.Family.class);
    for (Analysis.Refusal reason : reasons) {
      families.add(reason.family);
    }
    // one accumulator per output this body writes a word at a time. Allocated after guardAcc and
    // before epilogueMask, and only in a loop body that word-writes at all, so every other emission
    // keeps the slot numbering it had - the byte-identity the option's off arm is asserted on.
    if (mode == BodyMode.LOOP && VarkaBodyEmitter.wordWrites(analysis)) {
      for (int o : outputIdx) {
        if (VarkaBodyEmitter.keepsPerGroupWrite(analysis, dense, outputs, o)) {
          if (s.validityAcc == null) {
            s.validityAcc = new int[outputs.size()];
            Arrays.fill(s.validityAcc, -1);
          }
          s.validityAcc[o] = slot;
          slot += 2;
        }
      }
      // After every validity accumulator, so those keep the numbers they had.
      for (int o : outputIdx) {
        if (outputs.get(o) instanceof BoolOutput) {
          if (s.dataAcc == null) {
            s.dataAcc = new int[outputs.size()];
            Arrays.fill(s.dataAcc, -1);
          }
          s.dataAcc[o] = slot;
          slot += 2;
        }
      }
    }
    // The combined narrow store's locals: one accumulator per root whose species spans more than
    // one int lane group, then one conversion temporary shared by them. A loop body only - the
    // epilogue keeps the masked store - and allocated only where the form is taken, so the masked
    // form's slot numbering, and so its bytes, do not move.
    if (mode == BodyMode.LOOP && analysis.lane == Lane.INT && analysis.lanes != 0
        && analysis.options.narrowGroupStore() == NarrowGroupStore.COMBINED) {
      for (int o : outputIdx) {
        if (analysis.narrowStoreParts(outputs.get(o)) > 1) {
          if (s.narrowStoreAcc == null) {
            s.narrowStoreAcc = new int[outputs.size()];
            Arrays.fill(s.narrowStoreAcc, -1);
          }
          s.narrowStoreAcc[o] = slot++;
        }
      }
      if (s.narrowStoreAcc != null) {
        s.narrowStoreTmp = slot++;
      }
    }
    if (live != null) {
      for (int i = 0; i < numInputs; i++) {
        if ((s.inputs >>> i & 1L) != 0 && !live.contains(new WordOwner.Input(i))) {
          s.deadRefs.add(s.word[i]);
        }
      }
    }

    if (mode == BodyMode.EPILOGUE) {
      s.epilogue = true;
      if (!elide || epilogueReadsMask(outputs, outputIdx, bodyUses, s, analysis, group)) {
        s.epilogueMask = slot++;
      }
    }

    // The epilogue is the loop body run once over a partial lane group, so it needs exactly
    // the loop's slots - the word, condition, CSE and temporary locals - and none of its own.
    boolean vectorWalk = mode == BodyMode.LOOP || mode == BodyMode.EPILOGUE;
    boolean cse = analysis.options.cse();
    boolean shareChronoPrefix = analysis.options.shareChronoPrefix();
    for (VarkaVectorIR node : order) {
      if (vectorWalk) {
        if (node instanceof Cond && tree.contains(node) && !body.contains(node)) {
          continue;
        }
        // Vector-walk slots. Children precede parents in the topo order, so a word reference
        // computed here always sees concrete child references - the aliasing depends on it.
        if (!(node instanceof Cond)) {
          if (!dense) {
            int ref = planWordRef(node, s);
            if (ref == Integer.MIN_VALUE) {
              if (live == null || live.contains(new WordOwner.Own(node))) {
                ref = slot;
                slot += 2;
                s.ownWord.add(node);
              } else {
                // Dead: no slot, no computation, and every alias of it inherits the sentinel
                // through planWordRef - a parent of a dead word is dead, by the closure the
                // liveness pass keeps (a live word demands its operands' words).
                ref = WORD_DEAD;
              }
            }
            s.wordRef.put(node, ref);
            if (ref != WORD_DEAD) {
              assertWordAlgebraAgrees(node, ref, s, analysis);
            }
          }
          // A node under a date this body loads and does not visit is never emitted. Its word
          // reference is planned above all the same, since the calendar node over the date
          // aliases it; nothing else is.
          if (tree.contains(node) && !body.contains(node)) {
            continue;
          }
          // A leaf the walk re-emits at each use is never shared: a literal, a lowering's word
          // constant, and the null of a lane, a broadcast zero and an all-clear word a local
          // would only hold across the body. Nor is a decimal word, whose every later visit
          // reads the local its pair's load parks it in (decimalTmp), so a shared slot would
          // hold the same vector twice. A shared word of a composite is shared whatever
          // `cse`: the words are one network by construction (Analysis.sharedWords).
          if ((cse || analysis.sharedWords.contains(node))
              && bodyUses.getOrDefault(node, 0) > 1 && !(node instanceof LiteralSlot)
              && !(node instanceof VarkaLeafNodes.WordConst)
              && !(node instanceof VarkaLeafNodes.NullValue) && !(node instanceof DecimalWord)) {
            s.sharedSlot.put(node, slot++);
          }
          // A floating pick reads each operand twice, so it parks both in either body, where an
          // integral pick needs them only to null-skip in the masked one.
          if ((!dense || node.laneType().isFloating())
              && (node instanceof Greatest || node instanceof Least)) {
            s.pairTmp.put(node, new int[] {slot++, slot++});
          }
          // The overflow check reads both operands and the result after the lanewise op has
          // consumed the operands off the stack, so all three are parked. Allocated in both bodies,
          // unlike pairTmp: a dense batch overflows exactly as a masked one does, and the check is
          // what the mode asks for, not what the null state asks for. That reads as true of both
          // modes and is true of FAIL: a NULL node has no dense body at all, because `analyze` sets
          // nullsFromValidInputs for it and `emit` then builds none, so its dense slots are planned
          // and never used. Harmless, and worth knowing before counting dense locals against a
          // method budget.
          // A floating division's zero test reads its divisor off the stack and parks nothing:
          // checksIntOverflow leaves a floating node out.
          if (node instanceof IntArith && analysis.checksIntOverflow(node)) {
            s.intArithTmp.put(node, new int[] {slot++, slot++, slot++});
          }
          // An integral division by a value holds its two operands, its remainder and pmod's
          // sum in both bodies: the double route reads each operand twice, once per half.
          if (node instanceof IntDivide d) {
            int[] tmp = new int[d.laneType() == VarkaVectorIR.LaneType.LONG
                ? VarkaLongDivideLowering.LOCALS : 4];
            for (int k = 0; k < tmp.length; k++) {
              tmp[k] = slot++;
            }
            s.intDivideTmp.put(node, tmp);
          }
          if (node instanceof PairRemainder r && !s.remainderTmp.containsKey(r.low())) {
            int[] tmp = new int[VarkaPairRemainderLowering.LOCALS];
            for (int k = 0; k < tmp.length; k++) {
              tmp[k] = slot++;
            }
            s.remainderTmp.put(r.low(), tmp);
          }
          // The magic-number division builds its floor by hand, which needs the quotient, its
          // rounding and the mask saying where the rounding went up held at once. The
          // conversion form needs none, so the slots follow the form rather than the node, and
          // the predicate is shared with the emission so the two cannot disagree about it.
          if (node instanceof ConstDivide n
              && VarkaDivisionLowering.takesMagicDivide(analysis, n)) {
            s.constDivideTmp.put(node, new int[] {slot++, slot++, slot++, slot++});
          }
          // The form that takes the half first holds the dividend's sign and nothing else.
          if (node instanceof ConstDivide n
              && VarkaDivisionLowering.takesHalfFirst(analysis, n)) {
            s.constDivideTmp.put(node, new int[] {slot++});
          }
          if (node instanceof RoundToIntegral n) {
            int[] tmp = new int[VarkaRoundingLowering.scratch(n)];
            for (int k = 0; k < tmp.length; k++) {
              tmp[k] = slot++;
            }
            s.roundTmp.put(node, tmp);
          }
          if (node instanceof FloatRemainder) {
            int[] tmp = new int[VarkaFloatRemainderLowering.SCRATCH];
            for (int k = 0; k < tmp.length; k++) {
              tmp[k] = slot++;
            }
            s.roundTmp.put(node, tmp);
          }
          if (node instanceof RoundToScale) {
            int[] tmp = new int[VarkaScaleRoundingLowering.SCRATCH];
            for (int k = 0; k < tmp.length; k++) {
              tmp[k] = slot++;
            }
            s.roundTmp.put(node, tmp);
          }
          if (node instanceof CanonicalFloat) {
            s.canonTmp.put(node, new int[] {slot++});
          }
          VarkaBatchArgs.Program program = analysis.programOf.get(node);
          if (program != null && !loadsLocal(analysis, group, node)) {
            ZoneForm form = VarkaZoneLadder.emitted(analysis.options);
            boolean table = form == ZoneForm.TABLE;
            int[] locals = new int[table ? 0 : program.count()];
            for (int k = 0; k < locals.length; k++) {
              locals[k] = slot;
              slot += 2;
            }
            s.batchArgLocal.put(node, locals);
            int[] tmp = new int[
                VarkaZoneLowering.vectorLocalCount(program.node(), analysis.options)];
            for (int k = 0; k < tmp.length; k++) {
              tmp[k] = slot++;
            }
            if (tmp.length > 0) {
              s.zoneTmp.put(node, tmp);
            }
          }
          // A finish keeps its calling lanes (a long, two slots) and its two operands (two
          // references); its vector rides on the stack.
          if (node instanceof MathFinish) {
            s.finishTmp.put(node, new int[] {slot, slot + 2, slot + 3});
            slot += 4;
          }
          // A two-operand call keeps both operands, so every lane reads them as they came and no
          // call's argument waits on the previous call's result.
          if (node instanceof MathBinary) {
            s.binaryTmp.put(node, new int[] {slot++, slot++});
          }
          // The multiply-high form reads its dividend three times - two halves and the sign
          // bit - so it parks the vector in one slot rather than juggling the stack.
          if (node instanceof ConstDivide n
              && VarkaDivisionLowering.takesMulHiDivide(analysis, n)) {
            s.constDivideTmp.put(node, new int[] {slot++});
          }
          // A conversion's AVX2 form parks its long and the values it reads more than once; only
          // a conversion to or from the long lane below level 3 takes any, so no other numbering
          // moves.
          if (node instanceof ConvertLane n && VarkaConversionLowering.scratch(analysis, n) > 0) {
            int[] tmp = new int[VarkaConversionLowering.scratch(analysis, n)];
            for (int k = 0; k < tmp.length; k++) {
              tmp[k] = slot++;
            }
            s.convertTmp.put(node, tmp);
          }
          if (node instanceof DayOfWeek || node instanceof WeekDay || node instanceof NextDay
              || node instanceof TruncDateDynamic || node instanceof ThursdayOf
              || node instanceof DayOfWeekIso) {
            // emitFloorMod7's own two scratch slots; NextDay's second copy of the date rides
            // the operand stack (dup/swap in its emitValue arm) rather than needing a third,
            // and TruncDateDynamic's week result reloads the date from the prefix's
            // own local.
            s.dowTmp.put(node, new int[] {slot++, slot++});
          }
          // Only a reason that parks its value takes one (see Analysis.Refusal): MakeDate guards
          // out of makeDateTmp, and allocating one for it would shift every later local and
          // move the pinned bytes.
          // A floor or a ceiling to the long refuses its MAGIC window's lanes from the mask its
          // own roundTmp already holds, so it takes no guardTmp; allocating one would shift
          // every later local of that emission for a slot nothing reads.
          if (guardScratch(analysis, node, families, mode == BodyMode.LOOP)
              && !(node instanceof RoundToIntegral)) {
            s.guardTmp.put(node, slot++);
          }
          // A NULL range guard registers no refusal, so guardScratch does not see it, and parks
          // its value for the two compares all the same. Only such a node takes this slot, so no
          // other emission's local numbering depends on it.
          if (node instanceof GuardedRange g && g.mode() == Overflow.NULL) {
            s.guardTmp.put(node, slot++);
          }
          if (node instanceof DecimalColumn d && d.lane() == VarkaVectorIR.LaneType.INT) {
            // The int arm's four long vectors of slots and its two halves' low words.
            s.decimalTmp.put(node, new int[] {slot++, slot++, slot++, slot++, slot++, slot++});
          } else if (node instanceof DecimalColumn) {
            s.decimalTmp.put(node, new int[] {slot++, slot++});
          }
          if (node instanceof DecimalWord w && !s.decimalTmp.containsKey(w.pair())) {
            s.decimalTmp.put(w.pair(), new int[] {slot++, slot++, slot++, slot++});
          }
          if (node instanceof WidenDecimal || node instanceof InterleaveDecimal) {
            if (s.decimalZip == null) {
              s.decimalZip = new int[] {slot++, slot++};
            }
            s.decimalStoreTmp.put(node, new int[] {slot++, slot++});
          }
          if (node instanceof MakeDate) {
            int[] tmp = new int[MAKE_DATE_TMP_COUNT];
            for (int k = 0; k < MAKE_DATE_TMP_COUNT; k++) {
              tmp[k] = slot++;
            }
            s.makeDateTmp.put(node, tmp);
          }
          if (isChrono(node)) {
            // Six int-vector temporaries and two masks for a plain extraction (see emitChrono
            // for what stays live); AddMonths needs the same eight plus the rest of
            // emitAddMonths's own locals, since it decomposes and recomposes in one node;
            // DayOfYear needs one more, for the plain year its leap flag is computed
            // from - t[6] and t[7] are the prefix's carry scratch and are dead by the time its
            // tail runs, so only t[8] is genuinely extra; and LastDay needs the same
            // eight plus emitChronoLastDay's own month-length and leap-flag scratch.
            // The first eight are the prefix fragment's and are allocated once per fragment
            // when sharing is on, so siblings over one date name the same locals; the rest are
            // the node's own, because emitAddMonths/emitChronoLastDay write them and their
            // siblings must not see that. (Their one write into a shared slot is the prefix's
            // carry mask, which no field's tail reads - see emitChronoPrefixOnce.)
            int count = node instanceof AddMonths ? ADD_MONTHS_TMP_COUNT
                : node instanceof LastDay ? LAST_DAY_TMP_COUNT
                : node instanceof TruncDate ? TRUNC_DATE_TMP_COUNT
                : node instanceof TruncDateDynamic ? TRUNC_DYNAMIC_TMP_COUNT
                : node instanceof DayOfYear || node instanceof WeekOfYear ? CHRONO_PREFIX_SLOTS + 1
                : CHRONO_PREFIX_SLOTS;
            FragmentKey key = fragmentKey(node, dense, s, analysis);
            int[] prefix = shareChronoPrefix ? s.chronoPrefixTmp.get(key) : null;
            if (prefix == null) {
              prefix = new int[CHRONO_PREFIX_SLOTS];
              for (int i = 0; i < CHRONO_PREFIX_SLOTS; i++) {
                prefix[i] = slot++;
              }
              s.chronoPrefixTmp.put(key, prefix);
            }
            int[] tmp = Arrays.copyOf(prefix, count);
            for (int i = CHRONO_PREFIX_SLOTS; i < count; i++) {
              tmp[i] = slot++;
            }
            s.chronoTmp.put(node, tmp);
          }
        } else if (dense) {
          if (node instanceof InRanges) {
            s.rangeTmp.put(node, new int[] {slot++, slot++, slot++});
          }
          if (isFloatingCompare(node)) {
            s.pairTmp.put(node, new int[] {slot++, slot++});
          }
          s.condMask.put(node, slot++);
        } else {
          if (node instanceof Not n) {
            // NOT swaps the pair: pure slot aliasing, no code emitted for it.
            s.kt.put(node, s.kf.get(n.child()));
            s.kf.put(node, s.kt.get(n.child()));
          } else if (node instanceof CrossLane c) {
            // A word holds a bit a row at every lane, so a crossing is the child's pair as it is.
            s.kt.put(node, s.kt.get(c.child()));
            s.kf.put(node, s.kf.get(c.child()));
          } else {
            if (node instanceof InRanges) {
              s.rangeTmp.put(node, new int[] {slot++, slot++, slot++});
            }
            if (isFloatingCompare(node)) {
              s.pairTmp.put(node, new int[] {slot++, slot++});
            }
            s.kt.put(node, slot);
            slot += 2;
            s.kf.put(node, slot);
            slot += 2;
            s.ownCond.add(node);
          }
        }
      }
    }
    // The scratch segment, in a body that stores into or loads from a materialized prefix's region
    // (VARKA-198) or a stored local time's plane (VARKA-692). Last, so that every slot above keeps
    // its number, and only in the loop and epilogue methods, which are the bodies that run the
    // vector walk.
    if (dense && mode == BodyMode.LOOP) {
      // The calls this body emits, not its outputs' full subtrees: a dense body answers a null
      // test over a condition constant and enters nothing under it, so a call there has no stage
      // and no result load (its operand's column may have no data segment here, under
      // elideUnreadLocals). A call reached by no output's dense body at all makes the plan decline
      // the strip (Analysis.callsReachedDense); the plan still counts the plane of a call another
      // output's group reaches (shareWholeNodes=false): scratch left unused, not a wrong answer.
      for (Analysis.StripCall call : analysis.stripPlan().values()) {
        if (body.contains(call.node())) {
          while (s.stripLevels.size() < call.level()) {
            s.stripLevels.add(new ArrayList<>());
          }
          s.stripLevels.get(call.level() - 1).add(call);
        }
      }
      s.strip = !s.stripLevels.isEmpty();
    }
    if (analysis.hasScratch() && vectorWalk
        && (s.strip
            || touchesScratch(analysis, group))) {
      s.scratchSeg = slot++;
    }
    if (s.strip) {
      s.stripStart = slot++;
      s.stripEnd = slot++;
      s.stripRow = slot++;
      s.stripOrigin = slot;
      slot += 2;
      s.stripPlane = slot;
      slot += 2;
      s.stripChunk = analysis.stripChunk();
    }
    // The lookups' locals, last, so that a kernel without a lookup keeps every number.
    if (vectorWalk) {
      boolean lookups = !analysis.lookupTables.isEmpty();
      boolean zoneSpill = analysis.options.zoneForm() == ZoneForm.TABLE
          && s.zoneTmp.keySet().stream().anyMatch(
              n -> !VarkaZoneLowering.readsIndexMap((Zoned) n, analysis.options));
      for (int input : analysis.indexMaps) {
        if (s.zoneTmp.keySet().stream().anyMatch(
            n -> VarkaBatchArgs.operandColumn((Zoned) n) == input)) {
          s.indexMapStart.put(input, slot++);
        }
      }
      if (zoneSpill || (lookups && analysis.lookupGathers())) {
        s.lookupSpill = slot++;
      }
      if (lookups && !analysis.lookupGathers()) {
        s.lookupIndex = slot++;
      }
    }
    return s;
  }

  /**
   * The validity-word reference for a value node, or {@code Integer.MIN_VALUE} when the node
   * needs its own slot (assigned in a second pass). AND-nodes over a single non-constant
   * child alias that child; literal-only subtrees are the all-true constant.
   */
  private static int planWordRef(VarkaVectorIR node, Slots s) {
    return switch (node.props().validity()) {
      case Validity.Input in -> s.word[in.ordinal()];
      case Validity.AllTrue _ -> WORD_ALL_TRUE;
      case Validity.Strict _ -> {
        VarkaVectorIR[] operands = childrenOf(node);
        int ref = s.wordRef.get(operands[0]);
        for (int i = 1; i < operands.length; i++) {
          ref = andRef(ref, s.wordRef.get(operands[i]));
        }
        yield ref;
      }
      // A null-skipping pick ORs its operands' words, and every other own word is computed from
      // values: each needs a slot of its own.
      case Validity.SkipsNull _, Validity.Own _, Validity.NoWord _ -> Integer.MIN_VALUE;
      // One operand's word, aliased: a hash step's is its seed's, a pair store's its low word's.
      case Validity.Operand op -> s.wordRef.get(childrenOf(node)[op.index()]);
    };
  }

  /**
   * the slot reference {@link #planWordRef} assigned and the symbolic owner
   * {@link Analysis#planWordAlgebra()} derived must name the same word, and the algebra
   * {@link Analysis#pureWord} states must not contradict what the emission computes.
   *
   * <p>Two checks. The mirror is exact: an owner of input {@code i} is that input's slot, the
   * constant is {@code WORD_ALL_TRUE}, and an own word is the slot of the node that owns it -
   * which may be a descendant, since every unary node and every AND over one non-constant
   * operand aliases downward. The algebra check runs only in the direction that can be wrong.
   * The two views fold differently on purpose: {@code greatest}/{@code least} always compute
   * their own word, so over two literals or over one input twice the emitter owns a slot it
   * writes with {@code -1 | -1} where the algebra says the constant or the input, and that
   * slack propagates upward through every parent that ANDs with the pick's slot. So an owner
   * that is a node's own word constrains the algebra not at all - not even by operator: two
   * operands with different owners can have equal expressions, and then a pick's {@code l | r}
   * folds to an AND, which the fuzzer found a check by operator refusing -
   * while an owner that is an input or the constant must be exactly what the algebra says, and
   * a computed word can never be either. Both views fold the same
   * {@link VarkaNodeProps#validity()}, so a wrong descriptor passes here; its wrong bitmap is
   * what {@code checkMatrix}'s byte-for-byte validity comparison and the fuzzer catch at run
   * time. An {@code IllegalStateException} here means the two folds' code diverged, which is
   * the drift the bitmap pass cannot be allowed to inherit.
   */
  private static void assertWordAlgebraAgrees(VarkaVectorIR node, int ref, Slots s,
      Analysis analysis) {
    WordOwner owner = analysis.wordOwner.get(node);
    WordExpr pure = analysis.pureWord.get(node);
    String problem = switch (owner) {
      case WordOwner.Input in -> ref != s.word[in.ordinal()]
          ? "the owner is input " + in.ordinal() + " but the slot is " + ref
          : !(pure instanceof WordExpr.Input pi && pi.ordinal() == in.ordinal())
              ? "the owner is input " + in.ordinal() + " but the algebra says " + pure : null;
      case WordOwner.Const c -> ref != WORD_ALL_TRUE
          ? "the owner is the constant but the slot is " + ref
          : pure != WordExpr.Const.ALL_TRUE
              ? "the owner is the constant but the algebra says " + pure : null;
      case WordOwner.Own o -> {
        VarkaVectorIR n = o.node();
        Integer ownRef = s.wordRef.get(n);
        yield !s.ownWord.contains(n) || ownRef == null || ownRef != ref
            ? "the owner is " + VarkaVectorIR.canonicalBrief(n) + "'s own word but the slot is "
                + ref + " and that node's is " + ownRef
            : null;
      }
    };
    if (problem != null) {
      throw VarkaErrors.illegalState("validity-word algebra disagrees with planWordRef on "
          + VarkaVectorIR.canonicalBrief(node) + ": " + problem + " (pure=" + pure + ", owner="
          + owner + ")");
    }
  }

  private static int andRef(int a, int b) {
    if (a == WORD_DEAD || b == WORD_DEAD) {
      return WORD_DEAD;
    }
    if (a == WORD_ALL_TRUE) {
      return b;
    }
    if (b == WORD_ALL_TRUE || a == b) {
      return a;
    }
    return Integer.MIN_VALUE;
  }

  /**
   * Whether {@code node} condemns the batch, and so needs its own validity word kept alive for
   * {@code emitGuardCollect} to qualify the condemning mask with. Read by {@link #liveWords}: a
   * node that collects into the accumulator without its word surviving the liveness pass would
   * fail loudly in {@code loadWord}. A guard over a column's stored values
   * ({@link Analysis#guardsStoredValues}) qualifies by no word, so it demands none, and a masked
   * loop whose only reader of a column's word was that guard reads no word (VARKA-379 11).
   */
  private static boolean guardedWord(Analysis analysis, VarkaVectorIR node) {
    return analysis.refusals.containsKey(node) && !Analysis.guardsStoredValues(node);
  }

  /**
   * Whether {@code node} needs {@link Slots#guardTmp}, the scratch local a guard parks its value in
   * before testing it: a refusing node whose reason {@link Analysis.Refusal#parksValue parks}, in a
   * body its {@link Analysis.Refusal.Family family} allows - every body for a re-armed range
   * check, otherwise one whose emitted nodes, {@code families}, include the family - except a
   * guard kept as a min and a max in a loop ({@link Analysis#accumulatesRange}), which reads its
   * value back with {@code dup}. Deliberately not the same question as {@link #guardedWord}: a
   * guarded day producer's value is on the stack when the guard runs, and {@code AddMonths} guards
   * its count the same way, but the checked int arithmetic already parks its operands and result in
   * {@link Slots#intArithTmp}, and {@code emitIntNeg} reads its operand back with {@code dup}, so
   * neither ever loads this slot; and a stored-value guard parks its value for the compares in the
   * epilogue and under arms while demanding no word.
   */
  private static boolean guardScratch(Analysis analysis, VarkaVectorIR node,
      Set<Analysis.Refusal.Family> families, boolean loop) {
    Analysis.Refusal reason = analysis.refusals.get(node);
    // A decimal word parks its words in the pair's own locals (decimalTmp), not in a guard's.
    return reason != null && reason.parksValue && !(node instanceof DecimalWord)
        && (reason.family == Analysis.Refusal.Family.REARMED || families.contains(reason.family))
        && !analysis.accumulatesRange(node, loop);
  }

  /**
   * Word liveness for one loop or epilogue body: the set of words some consumer in the body still
   * reads once the bitmap pass has taken over the served roots' writes. A word is <i>demanded</i>
   * by a consumer and then <i>propagated</i> to the operands its computation reads, to a fixpoint.
   * The consumers, from VARKA-70.md 2.2 plus the one that inventory missed - the null-skipping
   * pick's value substitution, which blends by the operands' words whether or not its own word is
   * wanted: <ul> <li>a value root the pass does not serve: its own word, for the per-group
   * write (a pair store's high word is not demanded: its validity is the low word's, and only
   * with the pass off, when every own word is computed, does the write read both);</li>
   * <li>a node in {@link Analysis#refusals}: its own word, which
   * {@code emitGuardCollect} ANDs with the condemning mask;</li> <li>{@code MakeDate}: its own
   * word, always - it stores it unconditionally and its guard reads it - and so, by propagation,
   * its three inputs';</li> <li>{@code Greatest}/{@code Least}, emitted at all: both operands'
   * words, for the value;</li> <li>{@code HashStep}, emitted at all: its word's, for the null
   * skip's blend;</li> <li>every {@code Compare} and {@code NullSafeEqual}, and every null test
   * ({@code IsNotNull} or {@code IsNull}) over a column, reached, whether under an
   * {@code IfElse} or a {@code Cond}
   * root: its operands' words,
   * for the known-true/false pair (a null test over a condition reads the condition's
   * pair, whose own arm demands its words).</li> </ul> Propagation: a demanded own word demands
   * what its arm loads - both operands for the AND family and the picks, the two branches for
   * {@code IfElse} (its condition's leaves are demanded by the walk already), the three inputs
   * for {@code MakeDate}. Nothing is demanded
   * for a served root's own write, which is the point. A date whose materialized prefix the body
   * loads is walked only when the lowering visits it, which the method decides at its end and
   * records in {@link #visitedMaterializedDates}. {@code assertWordsLive} then checks the result
   * against what the emission actually loaded, in both directions.
   *
   * <p>With {@link VarkaEmitOptions#misdescribeWordLiveness} the verdict is inverted word by
   * word, so a test can watch each half of that invariant fail.
   */
  private static Set<WordOwner> liveWords(List<VarkaVectorIR> outputs, List<Integer> outputIdx,
      Analysis analysis, int group, Set<VarkaVectorIR> visitedDates) {
    WordWalk w = new WordWalk(analysis, group);
    // The walk: every node this body emits, roots and conditions included.
    for (int o : outputIdx) {
      VarkaVectorIR root = outputs.get(o);
      w.walk.add(root);
      if (!(root instanceof Cond) && analysis.served[o] == null) {
        w.demand(analysis.wordOwner.get(root));
      }
    }
    w.run();
    // A date whose materialized prefix this body loads (see VARKA-198.md) is not emitted by
    // the calendar node that reaches it: the producing group ran it, and its range checks with
    // it. The lowering visits such a date only when its validity word is its own and something
    // this body emits reads that word - a tail's root write, a comparison above the tails - since
    // the word is stored as a side effect of the visit. So the walk enters a deferred date only
    // once its word is live without it, and repeats until no date turns live, since an entered
    // date can make another's word live. A date never entered demands nothing, and a guard over
    // a bare column keeps no word alive for a check the body never emits.
    boolean entered = true;
    while (entered) {
      entered = false;
      for (VarkaVectorIR date : w.deferred) {
        if (!w.reached.contains(date) && analysis.wordOwner.get(date) instanceof WordOwner.Own own
            && w.live.contains(own)) {
          w.walk.add(date);
          entered = true;
        }
      }
      w.run();
    }
    Set<WordOwner> live = w.live;
    if (analysis.options.misdescribeWordLiveness()) {
      Set<WordOwner> inverted = new HashSet<>();
      for (WordOwner owner : analysis.wordOwner.values()) {
        if (owner != WordOwner.Const.ALL_TRUE && !live.contains(owner)) {
          inverted.add(owner);
        }
      }
      live = inverted;
    }
    // The dates the lowering visits, by the rule above, on the verdict the slots are planned
    // from, so the lowering never asks for a word the plan left without a slot. A date some other
    // node reaches is emitted there anyway, and is visited on the same terms.
    for (VarkaVectorIR date : w.deferred) {
      if (analysis.wordOwner.get(date) instanceof WordOwner.Own own && live.contains(own)) {
        visitedDates.add(date);
      }
    }
    return live;
  }

  /**
   * Whether {@code child} is the very node object {@code skipped}, not merely an equal one. The
   * walks below skip one edge, to the child object an emission skips; an equal node reached by
   * another edge is still followed.
   */
  // Identity is the point: equals() would also skip edges to equal nodes elsewhere in the tree.
  @SuppressWarnings("ReferenceEquality")
  private static boolean sameNode(VarkaVectorIR child, VarkaVectorIR skipped) {
    return child == skipped;
  }

  /**
   * How often a body visits each node it emits, which decides the node's shared slot (VARKA-223):
   * a node visited twice is computed once into its slot and loaded after, and a node visited once
   * is computed in place, where a slot would cost a {@code dup} and a store nothing reads. Once per
   * output root the body serves, and once per edge from a node it emits: a node is emitted once,
   * into its slot when it has one, so each of its edges is followed once. Three kinds of edge
   * are not followed. A null test ({@link IsNotNull} or {@link IsNull}) reads its column's
   * validity word and never its vector
   * ({@code VarkaVectorWalk}'s condition lowering), and over a condition in a dense body it is
   * constant (true for IS NOT NULL, false for IS NULL) and does not lower the condition at all.
   * And by the rule
   * {@code VarkaChronoLowering.emitChronoPrefixOnce} emits by, only the first calendar node of a
   * prefix fragment visits the date, since the others find the prefix in the fragment's locals,
   * and none visits a date whose materialized prefix the body loads, unless
   * {@link #visitsLoadedDate} says the body visits it all the same. Nor does a local time the body
   * loads visit its instant, on the same terms.
   *
   * <p>This owns how often the body visits each node and edge; which nodes it emits at all is
   * {@link #emittedNodes}' walk. The two state the emission's skipped edges side by side, each
   * kept in step with the emission by hand.
   */
  private static Map<VarkaVectorIR, Integer> bodyUses(Set<VarkaVectorIR> body,
      List<VarkaVectorIR> outputs, List<Integer> outputIdx, Analysis analysis, int group,
      boolean dense, Slots s) {
    Map<VarkaVectorIR, Integer> uses = new HashMap<>();
    boolean share = analysis.options.shareChronoPrefix();
    Set<FragmentKey> fragments = new HashSet<>();
    for (VarkaVectorIR node : body) {
      // The one edge of this node the emission does not follow, or null.
      VarkaVectorIR skipped = null;
      VarkaVectorIR nullTested = nullTestedChild(node, dense);
      if (nullTested != null) {
        // Over a column, widened or not, the test reads the word, and over a condition in a
        // dense body it is constant (true for IS NOT NULL, false for IS NULL); only a masked
        // body lowers a condition child, to read its masks. A decimal column is visited all the
        // same, in both bodies, for its slot check.
        skipped = nullTested;
      } else if (isChrono(node)) {
        VarkaVectorIR date = chronoChild(node);
        boolean first = !share || fragments.add(fragmentKey(node, dense, s, analysis));
        boolean loaded = loadedPrefixDate(analysis, group, node) != null;
        if (!first || (loaded && !visitsLoadedDate(dense, s, date))) {
          skipped = date;
        }
      } else if (loadsLocal(analysis, group, node)) {
        VarkaVectorIR instant = skippedOperand(analysis, group, node);
        skipped = visitsLoadedDate(dense, s, instant) ? null : instant;
      }
      for (VarkaVectorIR child : childrenOf(node)) {
        if (sameNode(child, skipped)) {
          skipped = null;
        } else {
          uses.merge(child, 1, Integer::sum);
        }
      }
    }
    for (int o : outputIdx) {
      uses.merge(outputs.get(o), 1, Integer::sum);
    }
    return uses;
  }

  /**
   * The child edge a null test does not follow, or null when it follows its one child. Over a
   * column, widened or not, the test reads the word and the value is not emitted; in a dense
   * body, over a condition, the test is constant and the condition is not lowered. A decimal
   * leaf is followed in both bodies for its slot check.
   */
  private static VarkaVectorIR nullTestedChild(VarkaVectorIR node, boolean dense) {
    if (node instanceof IsNotNull n) {
      return (!n.overCondition() || dense)
          && !(n.child() instanceof DecimalColumn) && !(n.child() instanceof DecimalWord)
          ? n.child() : null;
    }
    if (node instanceof IsNull n) {
      return (!n.overCondition() || dense)
          && !(n.child() instanceof DecimalColumn) && !(n.child() instanceof DecimalWord)
          ? n.child() : null;
    }
    return null;
  }

  /**
   * Whether an epilogue reads its bounds mask: something in it loads or stores under the mask. Four
   * things do - a column's masked load, a value root's masked store, a guard's condemnation and a
   * prefix transfer - so the epilogue reads it where it reads a column for its value, serves a
   * root that is neither a condition (whose bitmap is written by the validity helpers) nor a
   * narrowing (whose store builds its own mask), folds a guard into the accumulator, or stores or
   * loads a materialized prefix or a local time.
   *
   * <p>The mask is the driving lane's, so in a kernel of both lanes only that lane's columns and
   * roots read it: an int column is loaded, and an int root stored, under a mask of its own over
   * the low half ({@code emitLowHalfLoad}, {@code emitLowHalfStore}). A reader this misses fails at
   * the first emission in {@link #epilogueMask()}, rather than quietly taking the unmasked form.
   */
  private static boolean epilogueReadsMask(List<VarkaVectorIR> outputs, List<Integer> outputIdx,
      Map<VarkaVectorIR, Integer> bodyUses, Slots s, Analysis analysis, int group) {
    if (s.guardAcc != null) {
      return true;
    }
    for (Map.Entry<VarkaVectorIR, Integer> e : bodyUses.entrySet()) {
      // Only a ColumnRef: it is loaded under the epilogue's mask. A BoolColumn reads its data bits
      // as a word by the lane count, as a validity word is read, and never touches the mask.
      if (e.getKey() instanceof ColumnRef c && e.getValue() > 0
          && analysis.sameCount(analysis.laneOf(c))) {
        return true;
      }
    }
    for (int o : outputIdx) {
      VarkaVectorIR root = outputs.get(o);
      // A root that writes bitmaps stores nothing under the mask: the lane count truncates them.
      // Nor does a decimal store, which masks its two halves by the slots' longs.
      if (!VarkaVectorIR.writesBitmaps(root) && !(root instanceof NarrowLane)
          && !(root instanceof WidenDecimal) && !(root instanceof InterleaveDecimal)
          && analysis.sameCount(analysis.laneOf(root))) {
        return true;
      }
    }
    return touchesScratch(analysis, group);
  }

  /** Whether {@code group} stores or loads a materialized prefix or a local time. */
  private static boolean touchesScratch(Analysis analysis, int group) {
    return analysis.materialized.values().stream().anyMatch(m -> m.groups().contains(group))
        || analysis.storedLocals.values().stream().anyMatch(l -> l.groups().contains(group));
  }

  /**
   * Whether a body that loads {@code date}'s materialized prefix visits the date all the same: in
   * a masked body, for a validity word that is the date's own and read by something the body
   * emits ({@link #visitedMaterializedDates}). Asked by {@link #bodyUses} and by
   * {@code VarkaChronoLowering.emitChronoPrefixOnce}, so that the count and the emission agree.
   */
  static boolean visitsLoadedDate(boolean dense, Slots s, VarkaVectorIR date) {
    return !dense && s.visitedMaterializedDates.contains(date);
  }

  /**
   * The date whose materialized prefix a body of {@code group} loads when it emits {@code node}:
   * the date a calendar node decomposes, when another group computes its prefix (see
   * {@code VARKA-198.md}). Null for every other node. The planning walks and
   * {@code VarkaChronoLowering.emitChronoPrefixOnce} all ask this, and the lowering emits such a
   * date only when {@link #visitedMaterializedDates} names it.
   */
  static VarkaVectorIR loadedPrefixDate(Analysis analysis, int group, VarkaVectorIR node) {
    if (!isChrono(node)) {
      return null;
    }
    VarkaVectorIR date = chronoChild(node);
    Analysis.Materialized mat = analysis.materialized.get(date);
    return mat != null && mat.producer() != group ? date : null;
  }

  /**
   * Whether a body of {@code group} loads {@code node}, a local time that an earlier group stored
   * ({@link Analysis#storedLocals}). Never in the driver, whose group is -1.
   */
  static boolean loadsLocal(Analysis analysis, int group, VarkaVectorIR node) {
    Analysis.StoredLocal stored = analysis.storedLocals.get(node);
    return stored != null && group >= 0 && stored.producer() != group;
  }

  /**
   * The operand of {@code node} that a body of {@code group} need not compute, since it loads what
   * an earlier group made of it: the date of {@link #loadedPrefixDate}, or the instant of a local
   * time that {@link #loadsLocal} names. Null for every other node.
   */
  private static VarkaVectorIR skippedOperand(Analysis analysis, int group, VarkaVectorIR node) {
    return loadsLocal(analysis, group, node) ? ((ToLocal) node).instant()
        : loadedPrefixDate(analysis, group, node);
  }

  /**
   * The nodes a body of {@code group} emits: its outputs' subtrees, except that the date of a
   * calendar node whose materialized prefix the group loads, or the instant of a local time it
   * loads, is entered only when {@code visits} says the lowering visits it, and that a dense body
   * does not enter the condition under a null test, which it answers constant. Only the skipped
   * position is skipped, and another path into the same node still reaches it, as the emission
   * does.
   *
   * <p>This owns which nodes the body emits; how often it visits each is {@link #bodyUses}'
   * count. The two state the emission's skipped edges side by side, each kept in step with the
   * emission by hand.
   */
  private static Set<VarkaVectorIR> emittedNodes(List<VarkaVectorIR> outputs,
      List<Integer> outputIdx, Analysis analysis, int group,
      java.util.function.Predicate<VarkaVectorIR> visits, boolean dense) {
    Set<VarkaVectorIR> nodes = new HashSet<>();
    java.util.ArrayDeque<VarkaVectorIR> walk = new java.util.ArrayDeque<>();
    for (int o : outputIdx) {
      walk.add(outputs.get(o));
    }
    while (!walk.isEmpty()) {
      VarkaVectorIR n = walk.poll();
      if (!nodes.add(n)) {
        continue;
      }
      if (dense && ((n instanceof IsNotNull isNotNull && isNotNull.overCondition())
          || (n instanceof IsNull isNull && isNull.overCondition()))) {
        continue;
      }
      VarkaVectorIR loaded = skippedOperand(analysis, group, n);
      if (loaded != null && visits.test(loaded)) {
        loaded = null;
      }
      for (VarkaVectorIR child : childrenOf(n)) {
        if (sameNode(child, loaded)) {
          loaded = null;
        } else {
          walk.add(child);
        }
      }
    }
    return nodes;
  }

  /**
   * One body's word-liveness walk, for {@link #liveWords}: the words live so far, the nodes walked,
   * the two work queues, and the dates a calendar node reached whose materialized prefix the body
   * loads, which are not walked from there until their word is live.
   */
  private static final class WordWalk {
    final Analysis analysis;
    final int group;
    final Set<WordOwner> live = new HashSet<>();
    final Set<VarkaVectorIR> reached = new HashSet<>();
    final java.util.ArrayDeque<VarkaVectorIR> walk = new java.util.ArrayDeque<>();
    final java.util.ArrayDeque<VarkaVectorIR> work = new java.util.ArrayDeque<>();
    final Set<VarkaVectorIR> deferred = new java.util.LinkedHashSet<>();

    WordWalk(Analysis analysis, int group) {
      this.analysis = analysis;
      this.group = group;
    }

    /** Marks {@code owner} live, queueing an own word for the propagation to its operands. */
    void demand(WordOwner owner) {
      if (owner instanceof WordOwner.Own own) {
        if (live.add(owner)) {
          work.add(own.node());
        }
      } else if (owner instanceof WordOwner.Input) {
        live.add(owner);
      }
    }

    /** Drains both queues, walking before propagating, until neither has anything left. */
    void run() {
      while (!walk.isEmpty() || !work.isEmpty()) {
        while (!walk.isEmpty()) {
          visit(walk.poll());
        }
        while (!work.isEmpty()) {
          propagate(work.poll());
        }
      }
    }

    private void visit(VarkaVectorIR n) {
      if (!reached.add(n)) {
        return;
      }
      // Only the date's own position is deferred: an operand that is the same node - an
      // add_months whose count is its date - is emitted by the lowering, so it is walked.
      VarkaVectorIR loaded = skippedOperand(analysis, group, n);
      for (VarkaVectorIR child : childrenOf(n)) {
        if (sameNode(child, loaded)) {
          deferred.add(child);
          loaded = null;
        } else {
          walk.add(child);
        }
      }
      // Exhaustive over the sealed IR, like `childrenOf` and `Analysis.analyze`, and for the
      // same reason: a node type added without an arm here is a word the emission loads and
      // the liveness pass killed, which `loadWord` turns into an `IllegalStateException` that
      // the evaluator can only report as a per-batch fallback. A compile error instead.
      switch (n) {
        // The consumers: nodes that read a word other than for their own root write.
        case Compare c -> {
          demand(analysis.wordOwner.get(c.left()));
          demand(analysis.wordOwner.get(c.right()));
        }
        case NullSafeEqual c -> {
          demand(analysis.wordOwner.get(c.left()));
          demand(analysis.wordOwner.get(c.right()));
        }
        // The leaf reads its column's validity word beside the data word.
        case BoolColumn c -> demand(analysis.wordOwner.get(c));
        case CondConst c -> { }
        case BoolCompare c -> { }
        case CondIf c -> { }
        case BoolNullSafeEq c -> { }
        // A condition child has no word: it computes its masks from its own operands' words,
        // which its own arm demands.
        case IsNotNull c -> {
          if (!c.overCondition()) {
            demand(analysis.wordOwner.get(c.child()));
          }
        }
        case IsNull c -> {
          if (!c.overCondition()) {
            demand(analysis.wordOwner.get(c.child()));
          }
        }
        case InRanges c -> demand(analysis.wordOwner.get(c.child()));
        case Greatest g -> {
          demand(analysis.wordOwner.get(g.left()));
          demand(analysis.wordOwner.get(g.right()));
        }
        case Least l -> {
          demand(analysis.wordOwner.get(l.left()));
          demand(analysis.wordOwner.get(l.right()));
        }
        case MakeDate m -> demand(new WordOwner.Own(m));
        // The range check masks the lanes the word says are null before reporting one out of
        // range, so that word has to survive the liveness pass. It is the child's: this node
        // checks a value without changing its validity, so it forwards rather than owning one.
        // A guard over a column's stored values masks nothing, so it demands no word
        // (Analysis.guardsStoredValues).
        case GuardedDay g -> demand(analysis.wordOwner.get(g.days()));
        // A NULL guard stores its own word - the child's with the out-of-range lanes cleared -
        // so it is demanded whatever reads it, as a NULL IntArith's is.
        case GuardedRange g -> {
          if (g.mode() == Overflow.NULL) {
            demand(new WordOwner.Own(g));
          } else if (!Analysis.guardsStoredValues(g)) {
            demand(analysis.wordOwner.get(g.child()));
          }
        }
        // The conversions read no word: the validity is the child's, demanded by whatever reads
        // it - a root write, a guard, or a consumer above.
        case WidenLane g -> { }
        case ConvertLane g -> { }
        case ReinterpretLane g -> { }
        case NarrowLane g -> { }
        case WidenDecimal g -> { }
        case InterleaveDecimal g -> { }
        // The rest read no word here. A value node's own word, where it needs one, is
        // demanded by its root write, by a guard below, or by a consumer above it; a leaf
        // owns no word at all; and `IfElse`'s blend reads its branches' words through the
        // propagation loop, which is where the demand for its own word arrives.
        case ColumnRef c -> { }
        case DecimalColumn c -> { }
        case DecimalWord c -> { }
        case VarkaLeafNodes.DecimalPair c -> { }
        case LiteralSlot l -> { }
        case VarkaLeafNodes.WordConst l -> { }
        // Writes its all-clear word itself and reads none.
        case VarkaLeafNodes.NullValue x -> { }
        case AddDays x -> { }
        case SubDays x -> { }
        case DateDiff x -> { }
        case DayOfWeek x -> { }
        case WeekDay x -> { }
        case DayOfWeekIso x -> { }
        case NextDay x -> { }
        case ThursdayOf x -> { }
        case Year x -> { }
        case Month x -> { }
        case DayOfMonth x -> { }
        case Quarter x -> { }
        case DayOfYear x -> { }
        case LastDay x -> { }
        case TruncDate x -> { }
        case TruncDateDynamic x -> { }
        case WeekOfYear x -> { }
        case AddMonths x -> { }
        // Under NULL the node stores its own word - the operands' AND with the overflowing
        // lanes cleared - so that word is demanded whether or not anything above wants it,
        // exactly as MakeDate's arm demands its own. Under WRAP and FAIL nothing is read
        // here: the word is the plain AND, demanded by a root write or by the guard.
        case IntArith x -> {
          if (x.mode() == Overflow.NULL) {
            demand(new WordOwner.Own(x));
          }
        }
        // The same rule for a division: under NULL the node stores its own word.
        case IntDivide x -> {
          if (x.mode() == Overflow.NULL) {
            demand(new WordOwner.Own(x));
          }
        }
        case PairRemainder x -> {
          if (x.mode() == Overflow.NULL) {
            demand(new WordOwner.Own(x));
          }
        }
        case IntNeg x -> { }
        case ConstDivide x -> { }
        case BoundedDivide x -> { }
        case ClockField x -> { }
        case BitOp x -> { }
        case BitCount x -> { }
        case MathUnary x -> { }
        case Fma x -> { }
        case FloatRemainder x -> { }
        case TableLookup x -> { }
        case MathBinary x -> { }
        // The finish ANDs the vector's word with the known-true word of its condition to pick
        // the lanes it calls, so the vector's word has to survive.
        case MathFinish x -> demand(analysis.wordOwner.get(x.vector()));
        case RoundToIntegral x -> { }
        case RoundToScale x -> { }
        case CanonicalFloat x -> { }
        case CanonicalBits x -> { }
        case ToLocal x -> { }
        case ToInstant x -> { }
        case ToInstantKept x -> { }
        // The null skip blends by the word's validity, so that word has to survive.
        case HashStep x -> demand(analysis.wordOwner.get(x.word()));
        case VarkaDecimalNodes.WideMul x ->
            throw VarkaErrors.illegalState("WideMul is lowered before the analysis");
        case VarkaDecimalNodes.ScaleDown x ->
            throw VarkaErrors.illegalState("ScaleDown is lowered before the analysis");
        case VarkaDecimalNodes.PairMul x ->
            throw VarkaErrors.illegalState("PairMul is lowered before the analysis");
        case IfElse x -> { }
        // Its word is the condition's two known words ORed, and the condition demands its
        // operands' words in its own arms; its own word is demanded like any value node's.
        case CondValue x -> { }
        // The same word as CondValue's, kt | kf, demanded by the root write (liveWords).
        case BoolOutput x -> { }
        case And x -> { }
        case Or x -> { }
        case Not x -> { }
        case CrossLane x -> { }
      }
      if (guardedWord(analysis, n)) {
        demand(analysis.wordOwner.get(n));
      }
    }

    /** Propagation to the operands each own word's computation loads. */
    private void propagate(VarkaVectorIR n) {
      // Only a node whose owner is its own word reaches this queue, and its word is computed
      // from its value operands' words, so it demands each of them. A condition operand has no
      // word: its masks load the words its own leaves demand already. So an own or null-skipping
      // node's word reads every value operand's word and never a condition's, not even the word
      // of a boolean column.
      for (VarkaVectorIR operand : childrenOf(n)) {
        if (!(operand instanceof Cond)) {
          demand(analysis.wordOwner.get(operand));
        }
      }
    }
  }

  /**
   * A run of emitted lane ops that several nodes need, that depends on one shared child, and that
   * leaves its results in scratch locals rather than on the operand stack. It is the sub-node
   * counterpart of the CSE {@code emitValue} already does between whole nodes: what is worth
   * sharing between {@code year(d)} and {@code month(d)} is not a node - the IR has none for it -
   * but the forty-odd ops in the middle of both their emissions.
   *
   * <p>One kind so far. The key carries it so that a second one is additive rather than a
   * rewrite of everything keyed on it.
   */
  enum FragmentKind { CHRONO_PREFIX }

  /**
   * What makes two emissions of a fragment interchangeable: the kind, the child they decompose,
   * and the validity word the node's resolves to - its owner in the kernel's word algebra, or
   * {@link #DEAD_WORD} for every word this body does not read. That is the word slot the node is
   * planned, told apart the way the slots tell words apart ({@code assertWordAlgebraAgrees} holds
   * them to it), but known before any slot is numbered, which is what lets {@link #bodyUses} count
   * a fragment's visits with the key the lowering shares it by.
   *
   * <p>The word's presence in the key is conservative rather than load-bearing: the prefix reads
   * no validity word at all, so keying on the word cannot make a shared fragment wrong - it can
   * only miss a share that would be sound. It would be load-bearing for a prefix that read the
   * node's word, as a range guard inside the prefix would.
   *
   * <p>It costs one, and that starts to show where {@code planWordRef} aliases every {@link Chrono}
   * extraction's word to its child's, so {@code year(d)} and {@code month(d)} agree and share, but
   * {@link AddMonths} 's word is the AND of the date's and the month count's, so a column-count
   * {@code add_months(d, m)} is the first chrono node whose word is its own - and it does not
   * share the forty-odd-op decomposition of {@code d} with {@code month(d)}. Only a masked body
   * pays: in a dense body no word is planned at all and the child alone decides. Dropping
   * {@code word} from the key would recover the share, and is safe as far as this analysis goes,
   * but it changes emitted bytes and so wants its own measurement.
   *
   * @param word the node's word owner, {@link #DEAD_WORD}, or null in a dense body.
   */
  record FragmentKey(FragmentKind kind, VarkaVectorIR child, Object word) {}

  /** The word of a {@link FragmentKey} whose node's validity word this body never reads. */
  private static final Object DEAD_WORD = new Object();

  /**
   * Which of this lane group's prefix fragments a tail in it reads the March-based month out
   * of - and, under {@link VarkaEmitOptions#elideUnreadLocals}, which of the prefix's other
   * vectors - over the union of the group's outputs' subtrees, less what the body does not emit.
   * The walk is the group's own
   * because {@link Slots#fragmentReads} is the group's own - see its doc for why the
   * body's whole output list would be too wide - and it precedes every emission in the group,
   * so no sibling's order can change what it decides.
   */
  static void planFragmentsReadingMonth(List<VarkaVectorIR> outputs,
      List<Integer> outputIdx, boolean dense, Slots s, Analysis analysis) {
    s.fragmentReads.clear();
    boolean elide = analysis.options.elideUnreadLocals();
    Set<VarkaVectorIR> seen = new HashSet<>();
    List<VarkaVectorIR> pending = new ArrayList<>();
    for (int o : outputIdx) {
      pending.add(outputs.get(o));
    }
    while (!pending.isEmpty()) {
      VarkaVectorIR node = pending.remove(pending.size() - 1);
      if (!seen.add(node)) {
        continue;
      }
      // Without the switch the key is computed for month readers alone (VARKA-239's reference).
      if (isChrono(node) && (elide || tailReadsMarchMonth(node))) {
        int reads = (tailReadsMarchMonth(node) ? READS_MONTH : 0)
            | (elide ? VarkaChronoLowering.prefixReads(node, analysis.options) : 0);
        s.fragmentReads.merge(fragmentKey(node, dense, s, analysis), reads, (a, b) -> a | b);
      }
      // The walk follows the emission, as emittedNodes does: a dense body does not enter the
      // condition under a null test. And under elideUnreadLocals a date whose materialized
      // prefix the group loads and does not visit is never emitted, so a tail under it reads no
      // month and no vector of any prefix here.
      if (dense && ((node instanceof IsNotNull isNotNull && isNotNull.overCondition())
          || (node instanceof IsNull isNull && isNull.overCondition()))) {
        continue;
      }
      VarkaVectorIR skipped = elide ? skippedOperand(analysis, s.group, node) : null;
      if (skipped != null && visitsLoadedDate(dense, s, skipped)) {
        skipped = null;
      }
      for (VarkaVectorIR child : childrenOf(node)) {
        if (sameNode(child, skipped)) {
          skipped = null;
        } else {
          pending.add(child);
        }
      }
    }
  }

  /** {@link FragmentKey} for {@code node}'s civil-from-days prefix; see that record's doc. */
  static FragmentKey fragmentKey(VarkaVectorIR node, boolean dense, Slots s,
      Analysis analysis) {
    Object word = null;
    if (!dense) {
      WordOwner owner = analysis.wordOwner.get(node);
      word = owner instanceof WordOwner.Own own && s.liveWordOwners != null
          && !s.liveWordOwners.contains(own) ? DEAD_WORD : owner;
    }
    return new FragmentKey(FragmentKind.CHRONO_PREFIX, chronoChild(node), word);
  }

  /**
   * Whether {@code node} compares at a floating lane in Spark's order, whose lowering reads each
   * operand twice ({@code VarkaVectorWalk.emitFloatingCompare}) and so parks both in a pair of
   * locals. An IEEE compare reads each once, as an integral one does.
   */
  private static boolean isFloatingCompare(VarkaVectorIR node) {
    return ((node instanceof VarkaCondNodes.Compare c && !c.op().isIeee())
        || node instanceof VarkaCondNodes.NullSafeEqual)
        && node.laneType().isFloating();
  }
}
