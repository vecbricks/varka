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

import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.BoolOutput;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Least;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.AddMonths;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.MakeDate;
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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WidenDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.BoundedDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ClockField;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.FloatRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.CanonicalBits;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.HashStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitCount;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.Fma;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.TableLookup;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.CanonicalFloat;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToIntegral;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToScale;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.*;

/**
 * Which batches a kernel must decline, may decline, or must answer, decided from the inputs and
 * the guards' bounds before the kernel runs (VARKA-279). A kernel may refuse a batch - set a
 * status bit, and Spark's row engine answers it instead - and the guards that refuse are where a
 * lowering's correctness has a boundary: inside the range a guard admits the kernel is exact,
 * outside it the batch must go to Spark. The reference evaluator has no notion of a declined
 * batch; this is its counterpart, and the suites hold a kernel's status to it.
 *
 * <p>Per row, for every node the emitter guards ({@code VarkaLoopEmitter.guardsForTest}, under the
 * options the kernel is emitted with), the guard fires when the node's operands are valid and its
 * checked value is outside the bound. A fired guard is then read by the rule {@code Analysis}
 * applies:
 *
 * <ul>
 *   <li>qualified by arm chains (non-empty): it condemns the row only where some chain selects
 *       it, and then the row <b>must</b> be declined; elsewhere the arms mask it and the row must
 *       be answered;</li>
 *   <li>unqualified: where the row reaches the node through arms it takes, it <b>must</b> be
 *       declined; where only through arms it does not take, it <b>may</b> be declined, by that
 *       guard's bit.</li>
 * </ul>
 *
 * <p>A {@code NULL} range guard is not a guard here: it registers no refusal, so it is never
 * read, and a lane it nulls is a null to {@link VarkaReference} as to the kernel, which a guard
 * above it reads as any other null.
 *
 * <p>The masked driver's all-null shortcut answers a batch before any guard runs, and the verdict
 * does not take the emitter's word that it may: it also joins the rows, and a row that fails a
 * check Spark raises on ({@link #SPARK_ERRORS}) is a decline whatever the shortcut's column sets
 * say. A NULL output does not excuse such a row, since Spark evaluates {@code a + b} in
 * {@code (a + b) + c} even where {@code c} is null.
 *
 * <p>A null is never a reason a batch must decline. One guard reads a null row all the same: an
 * int-lane {@code GuardedRange} over a bare column checks the column's stored values, null rows
 * included ({@code Analysis.guardsStoredValues}, VARKA-379 11), and the reference has no value for
 * a null row: a null row whose stored day is outside the bound <b>may</b> decline by its bit. The
 * stored day is the caller's value for the null cell: {@code 0} from the Scala face, as Spark's
 * Arrow writer leaves it, and inside the bound wherever the kernel harness filled the batch
 * ({@code VarkaKernelChecks.storedUnderNull}). A guard above a
 * FAIL-mode node that overflowed on the row <b>may</b> fire: the kernel condemns the batch for the
 * overflow and leaves the wrapped value in a lane that stays valid, which the guard above then
 * reads, where the reference evaluator has no value for the lane at all (found by the coverage
 * rows' partitions, VARKA-279 9.2). A batch's verdict joins its rows'. The bounds are the
 * constants the emitter reads ({@code VarkaChrono}'s narrow range, month-arithmetic and
 * {@code make_date} limits, the lane's own range for a checked overflow, a {@code GuardedRange}'s
 * own {@code lo} and {@code hi}), not copies, so the verdict cannot drift from the code by someone
 * editing one side. The values are
 * {@link VarkaReference}'s, which shares no lowering with the emitter.
 *
 * <p>The plan's fourth verdict, an input outside the column contract, is not computed: the IR does
 * not say which columns are dates, so the edge suite keeps every input inside the contract by
 * construction instead. {@code VarkaGuardSpec} is the Scala face of this class (VARKA-311).
 */
public final class VarkaGuardSpecs {

  private VarkaGuardSpecs() {
  }

  /**
   * The status bits of the guards that decline for something Spark raises an error on: all but
   * the decimal slot check, whose slots no well-formed data holds, and the two floating bands,
   * which only the kernel cannot compute. Stated here rather than read from the emitter, so that
   * a guard the shortcut wrongly skips is still a decline in the verdict.
   */
  static final int SPARK_ERRORS = VarkaFusedKernel.STATUS_DAY_PRODUCER
      | VarkaFusedKernel.STATUS_MONTH_COUNT | VarkaFusedKernel.STATUS_MAKE_DATE
      | VarkaFusedKernel.STATUS_INT_OVERFLOW | VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO
      | VarkaFusedKernel.STATUS_DAY_RANGE | VarkaFusedKernel.STATUS_VALUE_RANGE;

  /**
   * The bits a batch must decline with and the further bits it may; both zero for a batch the
   * kernel must answer. {@code shortcut} marks the answer the masked driver's all-null shortcut
   * gives before any guard runs ({@link #SHORTCUT}), which a caller holding a batch to its guards
   * needs to tell from one the guards admit. Record equality includes it, so {@link #SHORTCUT}
   * does not equal {@link #ANSWER}: a test that asks only whether a batch is answered reads
   * {@link #answers}, and one that asks about the bits reads {@link #must} and {@link #may}.
   */
  public record Verdict(int must, int may, boolean shortcut) {
    public static final Verdict ANSWER = new Verdict(0, 0);

    /** A batch the all-null shortcut answers: every output null, no guard run. */
    public static final Verdict SHORTCUT = new Verdict(0, 0, true);

    public Verdict {
      if (shortcut && (must != 0 || may != 0)) {
        throw new IllegalArgumentException("a shortcut answer declines nothing: " + must + ", "
            + may);
      }
    }

    public Verdict(int must, int may) {
      this(must, may, false);
    }

    /** The join of two rows' verdicts, which the shortcut, a batch's alone, is never part of. */
    public Verdict or(Verdict other) {
      return new Verdict(must | other.must, may | other.may);
    }

    public boolean answers() {
      return must == 0 && may == 0;
    }

    /**
     * Whether a kernel status, read under {@code exactRefusalStatus}, agrees: every must bit and
     * nothing outside must and may; any subset of may where there is no must; 0 for an answer.
     */
    public boolean admits(int status) {
      return must != 0 ? (status & must) == must && (status & ~(must | may)) == 0
          : (status & ~may) == 0;
    }
  }

  /**
   * One end of one guard's bound moved, for the test that the edge suite cannot pass vacuously:
   * {@code lo} and {@code hi} are added to the bound the guard has.
   */
  public record Shift(Analysis.Refusal reason, long lo, long hi) { }

  /**
   * One guarded node: the reason its guard refuses for and the arm chains that qualify it, ORed;
   * none for an unqualified guard.
   */
  record Guarded(VarkaVectorIR node, Analysis.Refusal reason,
      List<List<Analysis.ArmStep>> chains) { }

  /**
   * A kernel's guards, read once: {@code roots} emitted under {@code options}, at the long lane
   * where {@code isLong}, each guarded node's reason and arm chain, and the column sets of the
   * masked driver's all-null shortcut (bit {@code c} for input {@code c}), one per root and then
   * the emitter's further ones, empty where the driver emits none. {@code zones} are the zone ids
   * that the roots' time zone nodes name by index, none unless {@link #in} gives them.
   */
  public record Guards(List<VarkaVectorIR> roots, boolean isLong, List<Guarded> guards,
      List<Long> shortcut, List<String> zones) {
    public Guards {
      zones = List.copyOf(zones);
      roots = List.copyOf(roots);
      guards = List.copyOf(guards);
      shortcut = List.copyOf(shortcut);
      if (!shortcut.isEmpty() && shortcut.size() < roots.size()) {
        throw new IllegalArgumentException(shortcut.size() + " shortcut column sets for "
            + roots.size() + " roots");
      }
    }

    /** The guards {@code roots} carry when emitted under {@code options}. */
    public Guards(List<VarkaVectorIR> roots, int numInputs, int numLiterals,
        VarkaEmitOptions options, boolean isLong) {
      // Lowered once and kept: the guards are read from a lowered graph, where a guard above a
      // lowered composite is a new node, so `reached` must walk the same lowering. The two
      // lowerings are deterministic, and the nodes compare by value, so a guard the walk meets
      // is the one the reader named; a guard's liveness would otherwise be lost and its verdict
      // a `may` that never becomes the `must` an outside batch needs (VARKA-362b2).
      this(VarkaDecimalLowering.lowerAll(roots, options, Set.of()), isLong,
          read(roots, numInputs, numLiterals, options),
          shortcutSets(roots, numInputs, numLiterals, options), List.of());
    }

    /** These guards of a kernel whose zones are {@code ids}, for a guard above a zone node. */
    public Guards in(List<String> ids) {
      return new Guards(roots, isLong, guards, shortcut, ids);
    }

    /**
     * The shortcut's column sets, from the emitter's own ({@code VarkaLoopEmitter
     * .shortcutColumnSetsForTest}): a bit a column, so at most {@code Long.SIZE} inputs, which is
     * {@link VarkaEmitBudget#MAX_INPUTS}; a wider kernel is refused here rather than read with a
     * shift that wraps.
     */
    private static List<Long> shortcutSets(List<VarkaVectorIR> roots, int numInputs,
        int numLiterals, VarkaEmitOptions options) {
      if (numInputs > Long.SIZE) {
        throw new IllegalArgumentException(numInputs + " inputs, past the " + Long.SIZE
            + " a column set holds (VarkaEmitBudget.MAX_INPUTS is "
            + VarkaEmitBudget.MAX_INPUTS + ")");
      }
      long[] sets =
          VarkaLoopEmitter.shortcutColumnSetsForTest(roots, numInputs, numLiterals, options);
      var out = new ArrayList<Long>();
      if (sets != null) {
        for (long set : sets) {
          out.add(set);
        }
      }
      return out;
    }

    private static List<Guarded> read(List<VarkaVectorIR> roots, int numInputs, int numLiterals,
        VarkaEmitOptions options) {
      var read = new ArrayList<Guarded>();
      for (Map.Entry<VarkaVectorIR, VarkaLoopEmitter.GuardForTest> e
          : VarkaLoopEmitter.guardsForTest(roots, numInputs, numLiterals, options).entrySet()) {
        read.add(new Guarded(e.getKey(), e.getValue().reason(), e.getValue().arms()));
      }
      return read;
    }
  }

  /**
   * The verdict on a batch for the kernel {@code g}: row {@code r}'s column {@code c} holds
   * {@code values[r][c]} where {@code isNull[r][c]} is false; where it is true,
   * {@code values[r][c]} is what the column stores under the null, which only the column bound
   * reads.
   */
  public static Verdict verdict(Guards g, long[] lits, long[][] values, boolean[][] isNull,
      List<Shift> shifts) {
    return verdict(g, lits, new int[0], values, isNull, shifts);
  }

  /**
   * {@link #verdict} for a long-lane kernel that also reads the int literal table (VARKA-28):
   * {@code intLits} is that table, and the values are the reference's over both lanes.
   *
   * <p>The rows are one batch, and the verdict is the batch's: an empty batch is answered by
   * the driver's empty return. Otherwise the rows' verdicts are joined, and a batch the masked
   * driver's all-null shortcut answers - every one of its column sets holds a column null on every
   * row - is {@link Verdict#SHORTCUT}, its guards never run, unless a row fails a check Spark
   * raises on. A per-row verdict cannot see the shortcut: a guard the kernel cannot compute past,
   * on one operand beside a null in the other, condemns a batch where that column also holds a
   * valid row, and is never reached where every row of the batch is null there, as at one row a
   * batch. A caller that joins one-row verdicts itself must pass rows with no nulls.
   */
  public static Verdict verdict(Guards g, long[] lits, int[] intLits, long[][] values,
      boolean[][] isNull, List<Shift> shifts) {
    return verdict(g, lits, intLits, values, null, isNull, shifts);
  }

  /**
   * {@link #verdict} for a batch one of whose columns is a 128-bit decimal (VARKA-719):
   * {@code values[r][c]} holds column {@code c}'s low word and {@code highs[r][c]} its high
   * word, which no long holds, exactly as the kernel's pair reads the two. {@code highs} is
   * null where the batch holds no such column.
   */
  public static Verdict verdict(Guards g, long[] lits, int[] intLits, long[][] values,
      long[][] highs, boolean[][] isNull, List<Shift> shifts) {
    if (values.length == 0) {
      return Verdict.ANSWER;
    }
    if (highs != null) {
      if (highs.length != values.length) {
        throw new IllegalArgumentException(highs.length + " high-word rows for "
            + values.length + " value rows");
      }
      for (int r = 0; r < values.length; r++) {
        if (highs[r] == null || highs[r].length != values[r].length) {
          throw new IllegalArgumentException("row " + r + " has "
              + (highs[r] == null ? "no high words" : highs[r].length + " high words")
              + " for " + values[r].length + " values");
        }
      }
    }
    var v = Verdict.ANSWER;
    for (int r = 0; r < values.length; r++) {
      v = v.or(rowVerdict(g,
          Values.of(values[r], highs == null ? null : highs[r], isNull[r], lits, intLits,
              g.isLong(), g.zones()), shifts));
    }
    if ((v.must() & SPARK_ERRORS) == 0 && allNullShortcut(g, isNull)) {
      return Verdict.SHORTCUT;
    }
    return v;
  }

  /** {@link #verdict} for a kernel whose guards are read for this one call. */
  public static Verdict verdict(List<VarkaVectorIR> roots, int numInputs, long[] lits,
      VarkaEmitOptions options, boolean isLong, long[][] values, boolean[][] isNull,
      List<Shift> shifts) {
    return verdict(roots, numInputs, lits, new int[0], options, isLong, values, isNull, shifts);
  }

  /** {@link #verdict} with the int literal table of a kernel of both lanes. */
  public static Verdict verdict(List<VarkaVectorIR> roots, int numInputs, long[] lits,
      int[] intLits, VarkaEmitOptions options, boolean isLong, long[][] values,
      boolean[][] isNull, List<Shift> shifts) {
    return verdict(new Guards(roots, numInputs, lits.length + intLits.length, options, isLong),
        lits, intLits, values, isNull, shifts);
  }

  /**
   * Whether the masked driver's all-null shortcut answers a batch whose nulls are
   * {@code isNull[r][c]}: the kernel emits it ({@code g.shortcut()} is not empty), and each of
   * its column sets holds a column null on every row of the batch.
   */
  private static boolean allNullShortcut(Guards g, boolean[][] isNull) {
    if (g.shortcut().isEmpty()) {
      return false;
    }
    for (long set : g.shortcut()) {
      boolean any = false;
      for (long rest = set; rest != 0L && !any; rest &= rest - 1) {
        int c = Long.numberOfTrailingZeros(rest);
        boolean every = true;
        for (boolean[] row : isNull) {
          every &= row[c];
        }
        any = every;
      }
      if (!any) {
        return false;
      }
    }
    return true;
  }

  /**
   * The reference evaluator's values and conditions on one row, at one lane: the row at 64 bits,
   * and at 32 for the int lane's reference. At the long lane both tables are read, a kernel of
   * both lanes indexing each lane's own, and a node of either lane is answered
   * ({@link VarkaReference#mixedValue}). {@code highs} holds a 128-bit decimal column's high
   * words, which no long in {@code row} carries, or is null where the row has none (VARKA-719).
   */
  private static final class Values {
    private final long[] row;
    private final long[] highs;
    private final boolean[] isNull;
    private final long[] lits;
    private final boolean isLong;
    private final int[] ints;
    private final int[] intLits;
    private final List<String> zones;
    // One row's evaluation reads a graph whose shared subexpressions a guard's walk reaches many
    // times; each value and condition is a pure function of the node and the row, so it is
    // answered once. Identity keys: a value-equal node the lowering did not share is a miss.
    private final Map<VarkaVectorIR, Optional<BigInteger>> values = new IdentityHashMap<>();
    private final Map<Cond, Optional<Boolean>> holds = new IdentityHashMap<>();
    private final Map<VarkaVectorIR, Boolean> overflows = new IdentityHashMap<>();
    private final Map<VarkaVectorIR, Boolean> overflowedBelow = new IdentityHashMap<>();
    private final Map<VarkaVectorIR, Boolean> refusedBelow = new IdentityHashMap<>();

    private Values(long[] row, long[] highs, boolean[] isNull, long[] lits, boolean isLong,
        int[] ints, int[] intLits, List<String> zones) {
      this.row = row;
      this.highs = highs;
      this.isNull = isNull;
      this.lits = lits;
      this.isLong = isLong;
      this.ints = ints;
      this.intLits = intLits;
      this.zones = zones;
    }

    static Values of(long[] row, long[] highs, boolean[] isNull, long[] lits, int[] mixedIntLits,
        boolean isLong, List<String> zones) {
      int[] ints = new int[row.length];
      for (int c = 0; c < row.length; c++) {
        ints[c] = (int) row[c];
      }
      int[] intLits = isLong ? mixedIntLits : new int[lits.length];
      if (!isLong) {
        for (int l = 0; l < lits.length; l++) {
          intLits[l] = (int) lits[l];
        }
      }
      return new Values(row, highs, isNull, lits, isLong, ints, intLits, zones);
    }

    long[] row() {
      return row;
    }

    /** The node's value, or null where it is null. */
    BigInteger value(VarkaVectorIR node) {
      Optional<BigInteger> cached = values.get(node);
      if (cached == null) {
        if (isLong) {
          var v = VarkaReference.mixedValue(node, row, isNull, intLits, lits, highs, zones);
          cached = v.isPresent() ? Optional.of(BigInteger.valueOf(v.getAsLong()))
              : Optional.empty();
        } else {
          var v = VarkaReference.value(node, ints, isNull, intLits);
          cached = v.isPresent() ? Optional.of(BigInteger.valueOf(v.getAsInt()))
              : Optional.empty();
        }
        values.put(node, cached);
      }
      return cached.orElse(null);
    }

    boolean holds(Cond cond) {
      Optional<Boolean> cached = holds.get(cond);
      if (cached == null) {
        cached = Optional.of(isLong
            ? VarkaReference.mixedCond(cond, row, isNull, intLits, lits, highs, zones).isTrue()
            : VarkaReference.cond(cond, ints, isNull, intLits).isTrue());
        holds.put(cond, cached);
      }
      return cached.get();
    }

    /** {@code overflows(node)} on this row, read once. */
    boolean overflows(VarkaVectorIR node) {
      Boolean cached = overflows.get(node);
      if (cached == null) {
        cached = VarkaGuardSpecs.overflows(node, this);
        overflows.put(node, cached);
      }
      return cached;
    }

    /** {@code overflowedBelow(node, this, isLong)} on this row, read once. */
    boolean overflowedBelow(VarkaVectorIR node) {
      Boolean cached = overflowedBelow.get(node);
      if (cached == null) {
        cached = VarkaGuardSpecs.overflowedBelow(node, this, isLong);
        overflowedBelow.put(node, cached);
      }
      return cached;
    }

    /**
     * {@code refusedBelow(node, refused, this)} on this row, read once. Valid because the walk
     * runs after {@code rowVerdict}'s first loop has completed {@code refused}; a call made while
     * the set is still growing would need its own key.
     */
    boolean refusedBelow(VarkaVectorIR node, Set<VarkaVectorIR> refused) {
      Boolean cached = refusedBelow.get(node);
      if (cached == null) {
        cached = VarkaGuardSpecs.refusedBelow(node, refused, this);
        refusedBelow.put(node, cached);
      }
      return cached;
    }
  }

  private static Verdict rowVerdict(Guards g, Values values, List<Shift> shifts) {
    var v = Verdict.ANSWER;
    Set<VarkaVectorIR> live = null;
    // The guards the row fires, read first: a guard above one of them reads a value the
    // reference has none for and may fire itself (VARKA-339).
    var fired = new boolean[g.guards().size()];
    var refused = new HashSet<VarkaVectorIR>();
    for (int i = 0; i < g.guards().size(); i++) {
      var guarded = g.guards().get(i);
      fired[i] = fires(guarded.node(), guarded.reason(), values, g.isLong(), shifts);
      if (fired[i]) {
        refused.add(guarded.node());
      }
    }
    for (int i = 0; i < g.guards().size(); i++) {
      var guarded = g.guards().get(i);
      if (guarded.node() instanceof GuardedRange range && Analysis.guardsStoredValues(range)
          && values.value(range.child()) == null) {
        // The column bound reads the day stored under a null row, which the reference has no
        // value for: the caller's value for the null cell. Outside, the batch may decline.
        long stored = (int) values.row()[((ColumnRef) range.child()).ordinal()];
        if (outside(BigInteger.valueOf(stored), bound(range, guarded.reason(), false, shifts))) {
          v = v.or(new Verdict(0, guarded.reason().status));
        }
        continue;
      }
      // Below a FAIL node that overflowed, or a guard that fired, the kernel's lane holds a
      // value the reference has none for - a guard refuses the row but leaves the lane the
      // child's value - and the batch is condemned by that guard or overflow anyway, so a guard
      // above it may fire where the reference has no value and fires() sees a null.
      boolean below = !fired[i] && (values.overflowedBelow(guarded.node())
          || values.refusedBelow(guarded.node(), refused));
      if (!fired[i] && !below) {
        continue;
      }
      int bit = guarded.reason().status;
      Verdict must = new Verdict(bit, 0);
      Verdict may = new Verdict(0, bit);
      if (!guarded.chains().isEmpty()) {
        boolean selected = false;
        for (var chain : guarded.chains()) {
          boolean all = true;
          for (var step : chain) {
            all &= values.holds(step.node().cond()) == step.thenBranch();
          }
          selected |= all;
        }
        if (selected) {
          v = v.or(fired[i] ? must : may);
        }
      } else {
        if (live == null) {
          live = reached(g.roots(), values);
        }
        v = v.or(fired[i] && live.contains(guarded.node()) ? must : may);
      }
    }
    return v;
  }

  /** Whether a guard on a node below {@code node} fired on the row: the lanes it reads hold a
   * value the reference has none for. Through an {@code IfElse}, only the taken arm counts, as
   * in {@link #overflowedBelow}: the blend hands the guard above the taken arm's value, and a
   * guard the row never reaches has not condemned it. */
  private static boolean refusedBelow(VarkaVectorIR node, Set<VarkaVectorIR> refused,
      Values values) {
    VarkaVectorIR[] below = node instanceof IfElse n
        ? new VarkaVectorIR[] {n.cond(), values.holds(n.cond()) ? n.thenNode() : n.elseNode()}
        : VarkaVectorIR.childrenOf(node);
    for (var child : below) {
      if (refused.contains(child) || values.refusedBelow(child, refused)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether a FAIL-mode node below {@code node} overflows on the row - its operands valid and its
   * exact result outside the lane - so that the lanes {@code node}'s guard reads hold a wrapped
   * value the reference evaluator does not have. Through an {@code IfElse} only the taken arm
   * counts, as in {@link #mark}: the blend hands the guard above the taken arm's value.
   */
  private static boolean overflowedBelow(VarkaVectorIR node, Values values, boolean isLong) {
    VarkaVectorIR[] below = node instanceof IfElse n
        ? new VarkaVectorIR[] {n.cond(), values.holds(n.cond()) ? n.thenNode() : n.elseNode()}
        : VarkaVectorIR.childrenOf(node);
    for (var child : below) {
      if (values.overflows(child) || values.overflowedBelow(child)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The inclusive range of a node's own lane: the one its check compares an exact result
   * against. A narrow node's check is its own lane's range on both arms (VARKA-330): the widened
   * arm compares the int-lane result against it and the native arm compares the lane operation
   * against its saturating form, and the same rows leave the same range either way. Every node
   * carries its lane, so no switch over node kinds decides it - one that defaulted to the
   * kernel's lane would bound a future checked node of another lane wrongly.
   */
  private static BigInteger[] laneBounds(LaneType lane) {
    return switch (lane) {
      case BYTE -> pair(Byte.MIN_VALUE, Byte.MAX_VALUE);
      case SHORT -> pair(Short.MIN_VALUE, Short.MAX_VALUE);
      case INT -> pair(Integer.MIN_VALUE, Integer.MAX_VALUE);
      case LONG -> pair(Long.MIN_VALUE, Long.MAX_VALUE);
      // A floating node overflows to an infinity, not past a range, and no checked floating
      // node exists before VARKA-342.
      case FLOAT, DOUBLE -> throw new IllegalArgumentException(
          "an integer range at a floating lane (" + lane + ")");
    };
  }

  /** Whether {@code node} is FAIL-mode arithmetic whose exact result on the row leaves the lane. */
  private static boolean overflows(VarkaVectorIR node, Values values) {
    // A floating node overflows to an infinity, which is an answer; the FAIL division's zero
    // divisor is its own guard's, and leaves no wrapped value above it.
    if (node.laneType().isFloating()) {
      return false;
    }
    BigInteger[] lane = laneBounds(node.laneType());
    if (node instanceof IntArith n && n.mode() == Overflow.FAIL) {
      BigInteger l = values.value(n.left());
      BigInteger r = l == null ? null : values.value(n.right());
      return r != null && outside(switch (n.op()) {
        case ADD -> l.add(r);
        case SUB -> l.subtract(r);
        case MUL -> l.multiply(r);
        case DIV -> throw new IllegalArgumentException("no integral division: " + n);
      }, lane);
    }
    if (node instanceof IntNeg n && n.mode() == Overflow.FAIL) {
      BigInteger c = values.value(n.child());
      return c != null && outside(c.negate(), lane);
    }
    return false;
  }

  /**
   * The nodes the row computes for an output it answers: those reached from a root through arms
   * the row takes. A condition is always reached where its {@code IfElse} is; an unknown condition
   * takes the else arm, as the reference evaluator and the emitter both read it.
   */
  private static Set<VarkaVectorIR> reached(List<VarkaVectorIR> roots, Values values) {
    var seen = new HashSet<VarkaVectorIR>();
    for (var root : roots) {
      mark(root, values, seen);
    }
    return seen;
  }

  private static void mark(VarkaVectorIR node, Values values, Set<VarkaVectorIR> seen) {
    if (!seen.add(node)) {
      return;
    }
    if (node instanceof IfElse n) {
      mark(n.cond(), values, seen);
      mark(values.holds(n.cond()) ? n.thenNode() : n.elseNode(), values, seen);
    } else {
      for (var child : VarkaVectorIR.childrenOf(node)) {
        mark(child, values, seen);
      }
    }
  }

  /** Whether {@code node} is an {@code L2D} of a long lane, whose MAGIC form guards its operand. */
  private static boolean isBoundedL2d(VarkaVectorIR node) {
    return node instanceof ConvertLane c && c.child().laneType() == LaneType.LONG
        && c.target() == LaneType.DOUBLE;
  }

  /** The first {@link GuardedRange} at or under {@code node}, or null where there is none. */
  private static GuardedRange rangeUnder(VarkaVectorIR node) {
    if (node instanceof GuardedRange g) {
      return g;
    }
    for (var child : VarkaVectorIR.childrenOf(node)) {
      GuardedRange found = rangeUnder(child);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  /** The bound {@code reason}'s guard on {@code node} admits, inclusive, with any shift applied. */
  private static BigInteger[] bound(VarkaVectorIR node, Analysis.Refusal reason, boolean isLong,
      List<Shift> shifts) {
    BigInteger[] b = switch (reason) {
      case DAY_PRODUCER, DAY_RANGE ->
          pair(VarkaChrono.NARROW_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS);
      case MONTH_COUNT ->
          pair(VarkaChrono.MONTH_ARITH_MIN_MONTHS, VarkaChrono.MONTH_ARITH_MAX_MONTHS);
      case MAKE_DATE -> pair(VarkaChrono.MAKE_DATE_MIN_YEAR, VarkaChrono.MAKE_DATE_MAX_YEAR);
      case INT_OVERFLOW -> laneBounds(node.laneType());
      // The zero divisor is a test of two bit patterns, not a range: fires() reads it first.
      case DIVIDE_BY_ZERO -> throw new IllegalArgumentException(
          "a zero divisor has no bound: " + node);
      case VALUE_RANGE -> {
        // A conversion may carry the guard of the range beneath it: the emitted conversion of a
        // decimal to a float under wideConversionForm=MAGIC is a ConvertLane over the
        // GuardedRange, and the range's own bound is the one the batch declines past
        // (VARKA-350's row, the FLOAT cast). The nearest GuardedRange answers for the node.
        if (isBoundedL2d(node)) {
          // The bounded L2D guards its own long operand to the window |v| <= 2^51 (VARKA-342's
          // day-time product converts the microseconds under wideConversionForm=MAGIC), whatever
          // range guard sits deeper in the operand.
          yield pair(-(1L << 51), 1L << 51);
        }
        GuardedRange g = node instanceof GuardedRange r ? r : rangeUnder(node);
        if (g == null) {
          throw new IllegalArgumentException("a value range on " + node);
        }
        yield pair(g.lo(), g.hi());
      }
      // The check reads the slots' high words, which a lane value does not carry: fires()
      // answers it first, and the slot table of VarkaDecimalLoadSuite is its oracle.
      case DECIMAL_SLOT ->
          throw new IllegalArgumentException("no guard spec for a decimal slot on " + node);
      // The band is a set of doubles, not a range of integers: fires() reads it first.
      case ROUNDING_BAND -> throw new IllegalArgumentException(
          "a rounding band has no integer bound: " + node);
      case REMAINDER_BAND -> throw new IllegalArgumentException(
          "a remainder band has no integer bound: " + node);
    };
    BigInteger lo = b[0];
    BigInteger hi = b[1];
    for (var s : shifts) {
      if (s.reason() == reason) {
        lo = lo.add(BigInteger.valueOf(s.lo()));
        hi = hi.add(BigInteger.valueOf(s.hi()));
      }
    }
    return new BigInteger[] {lo, hi};
  }

  private static BigInteger[] pair(long lo, long hi) {
    return new BigInteger[] {BigInteger.valueOf(lo), BigInteger.valueOf(hi)};
  }

  /**
   * Whether {@code reason}'s guard on {@code node} fires on the row: its operands valid, and its
   * checked value - the producer's result, the month count, the year (and under ANSI the date),
   * the exact sum or negation, the guarded child - outside the bound.
   */
  private static boolean fires(VarkaVectorIR node, Analysis.Refusal reason, Values values,
      boolean isLong, List<Shift> shifts) {
    if (reason == Analysis.Refusal.ROUNDING_BAND) {
      BigInteger v = values.value(((RoundToScale) node).child());
      return v != null && VarkaScaleRoundingLowering.inBand((RoundToScale) node,
          Math.abs(Double.longBitsToDouble(v.longValue())));
    }
    if (reason == Analysis.Refusal.REMAINDER_BAND) {
      FloatRemainder r = (FloatRemainder) node;
      BigInteger x = values.value(r.dividend());
      BigInteger y = values.value(r.divisor());
      return x != null && y != null && VarkaFloatRemainderLowering.inBand(
          Double.longBitsToDouble(x.longValue()), Double.longBitsToDouble(y.longValue()));
    }
    if (reason == Analysis.Refusal.DIVIDE_BY_ZERO) {
      if (node instanceof IntDivide n) {
        return integralZeroDivisor(n, values);
      }
      if (node instanceof PairRemainder n) {
        return pairZeroDivisor(n, values);
      }
      return zeroDivisor((IntArith) node, values);
    }
    if (reason == Analysis.Refusal.DECIMAL_SLOT) {
      // A row's lane value is a decimal Spark holds, within its precision and so in a slot
      // whose high word is its sign, which the check passes; a malformed slot, which a lane
      // value cannot carry, is VarkaDecimalLoadSuite's.
      return false;
    }
    BigInteger[] b = bound(node, reason, isLong, shifts);
    return switch (node) {
      case AddDays n -> outside(sum(values, n.days(), n.offset(), false), b);
      case SubDays n -> outside(sum(values, n.days(), n.offset(), true), b);
      case AddMonths n -> values.value(n.days()) != null && outside(values.value(n.months()), b);
      case MakeDate n -> {
        BigInteger y = values.value(n.year());
        if (y == null) {
          yield false;
        }
        BigInteger m = values.value(n.month());
        if (m == null) {
          yield false;
        }
        BigInteger d = values.value(n.day());
        yield d != null && (outside(y, b) || (n.failOnError() && !isDate(y, m, d)));
      }
      case IntArith n -> {
        BigInteger l = values.value(n.left());
        if (l == null) {
          yield false;
        }
        BigInteger r = values.value(n.right());
        yield r != null && outside(switch (n.op()) {
          case ADD -> l.add(r);
          case SUB -> l.subtract(r);
          case MUL -> l.multiply(r);
          case DIV -> throw new IllegalArgumentException("no integral division: " + n);
        }, b);
      }
      case IntNeg n -> {
        BigInteger c = values.value(n.child());
        yield c != null && outside(c.negate(), b);
      }
      case GuardedDay n -> outside(values.value(n.days()), b);
      // A floating guard's bounds are IEEE values, which the child's bits do not order: compare
      // the values, as the reference does (VARKA-343).
      case GuardedRange n when n.laneType().isFloating() -> {
        BigInteger v = values.value(n.child());
        yield v != null && VarkaReference.outside(n, v.longValue());
      }
      case GuardedRange n -> outside(values.value(n.child()), b);
      case ConvertLane n -> {
        // The conversion carries the range's guard under wideConversionForm=MAGIC: the range
        // beneath it binds the lane value, so its child is what the bound is tested on
        // (VARKA-350's FLOAT cast, whose domain the harness holds either form to).
        if (reason == Analysis.Refusal.VALUE_RANGE && isBoundedL2d(n)) {
          yield outside(values.value(n.child()), b);
        }
        GuardedRange g = rangeUnder(n);
        if (g == null || reason != Analysis.Refusal.VALUE_RANGE) {
          throw new IllegalArgumentException("no guard spec for " + reason + " on " + node);
        }
        BigInteger v = values.value(g.child());
        if (v != null && g.laneType().isFloating()) {
          // IEEE bounds (VARKA-343) and the MAGIC D2L's window |x| <= 2^51; NaN is inside it.
          double d = g.laneType() == LaneType.FLOAT
              ? Float.intBitsToFloat(v.intValue()) : Double.longBitsToDouble(v.longValue());
          boolean pastWindow = d < -0x1.0p51 || d > 0x1.0p51;
          // A nulling guard (TRY) clears a lane past the IEEE bounds before the window is
          // tested, and the window binds live lanes only: such a lane answers with its null.
          if (g.mode() == Overflow.NULL) {
            yield !VarkaReference.outside(g, v.longValue()) && pastWindow;
          }
          yield VarkaReference.outside(g, v.longValue()) || pastWindow;
        }
        yield outside(v, b);
      }
      // A floor or a ceiling to the long refuses a batch under wideConversionForm=MAGIC, where
      // the emission adds the bounded arm's window |x| < 2^51 to the operand. The emission
      // blends a NaN to 0.0 before the window, so a NaN lane is inside it, as 0.0 is
      // (VarkaRoundingLowering, VARKA-344 2.4).
      case RoundToIntegral n -> {
        if (reason != Analysis.Refusal.VALUE_RANGE || n.result() != LaneType.LONG) {
          throw new IllegalArgumentException("no guard spec for " + reason + " on " + node);
        }
        BigInteger v = values.value(n.child());
        if (v == null) {
          yield false;
        }
        double d = Double.longBitsToDouble(v.longValue());
        yield !Double.isNaN(d) && (d <= -0x1.0p51 || d >= 0x1.0p51);
      }
      // No guard is placed on any other node; reaching one means the emitter placed a guard this
      // class does not know, which is the case to add.
      case ColumnRef _, DecimalColumn _, VarkaLeafNodes.DecimalWord _,
          VarkaLeafNodes.DecimalPair _, LiteralSlot _, DateDiff _,
          IfElse _, Greatest _, Least _,
          DayOfWeek _, WeekDay _, DayOfWeekIso _, NextDay _, ThursdayOf _, Chrono _, ConstDivide _,
          BoundedDivide _, BitOp _, BitCount _, MathUnary _, Fma _, FloatRemainder _, TableLookup _,
          MathBinary _, IntDivide _, PairRemainder _, ClockField _,
          MathFinish _, RoundToScale _, Cond _, CondValue _,
          VarkaLeafNodes.NullValue _, BoolOutput _, WidenLane _, NarrowLane _,
          ReinterpretLane _,
          WidenDecimal _, VarkaDecimalNodes.InterleaveDecimal _, CanonicalFloat _, CanonicalBits _,
          HashStep _, VarkaLeafNodes.WordConst _, VarkaDecimalNodes.WideMul _,
          VarkaDecimalNodes.ScaleDown _, VarkaDecimalNodes.PairMul _,
          VarkaZoneNodes.ToLocal _, VarkaZoneNodes.ToInstant _, VarkaZoneNodes.ToInstantKept _ ->
          throw new IllegalArgumentException("no guard spec for " + reason + " on " + node);
    };
  }

  /**
   * Whether a FAIL division's guard fires on the row: both operands valid and the divisor
   * {@code 0.0} or {@code -0.0}, Spark's {@code x == 0}, which no NaN meets. The values are the
   * lane's bits, a {@code FLOAT}'s sign-extended, so the two zeros are {@code 0} and the lane's
   * sign bit.
   */
  private static boolean zeroDivisor(IntArith n, Values values) {
    BigInteger l = values.value(n.left());
    BigInteger r = l == null ? null : values.value(n.right());
    if (r == null) {
      return false;
    }
    long bits = r.longValue();
    long negativeZero = n.laneType() == LaneType.DOUBLE ? Long.MIN_VALUE : Integer.MIN_VALUE;
    return bits == 0L || bits == negativeZero;
  }

  /**
   * Whether a FAIL integral division's guard fires on the row: both operands valid and the
   * divisor 0, Spark's {@code DivModLike} test, or for a {@code BIGINT} quotient
   * {@code Long.MIN_VALUE} by {@code -1}, its {@code checkDivideOverflow} one (VARKA-30).
   */
  private static boolean integralZeroDivisor(IntDivide n, Values values) {
    BigInteger l = values.value(n.dividend());
    BigInteger r = l == null ? null : values.value(n.divisor());
    return r != null && (r.signum() == 0 || n.checksOverflow()
        && l.longValue() == Long.MIN_VALUE && r.longValue() == -1);
  }

  /** The same for a FAIL pair remainder: all four operand words valid, both divisor words 0. */
  private static boolean pairZeroDivisor(PairRemainder n, Values values) {
    BigInteger lo = values.value(n.yLo());
    BigInteger hi = values.value(n.yHi());
    return values.value(n.xLo()) != null && values.value(n.xHi()) != null
        && lo != null && hi != null && lo.signum() == 0 && hi.signum() == 0;
  }

  /** The two operands' sum, or difference where {@code subtract}; null where either is null. */
  private static BigInteger sum(Values values, VarkaVectorIR left, VarkaVectorIR right,
      boolean subtract) {
    BigInteger l = values.value(left);
    if (l == null) {
      return null;
    }
    BigInteger r = values.value(right);
    if (r == null) {
      return null;
    }
    return subtract ? l.subtract(r) : l.add(r);
  }

  /** Whether {@code v} is outside the bound {@code b}; a null is never outside. */
  private static boolean outside(BigInteger v, BigInteger[] b) {
    return v != null && (v.compareTo(b[0]) < 0 || v.compareTo(b[1]) > 0);
  }

  /** Whether {@code (y, m, d)} names a day of the calendar, as {@code LocalDate.of} decides it. */
  private static boolean isDate(BigInteger y, BigInteger m, BigInteger d) {
    if (y.bitLength() > 31 || m.bitLength() > 31 || d.bitLength() > 31) {
      return false;
    }
    try {
      LocalDate.of(y.intValue(), m.intValue(), d.intValue());
      return true;
    } catch (DateTimeException e) {
      return false;
    }
  }
}
