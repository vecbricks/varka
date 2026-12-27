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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.TreeMap;
import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Least;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.NullValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Chrono;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * The range of one operand in one batch: interval arithmetic over the ranges of the batch's
 * columns, one rule a node, built once and evaluated with no allocation. {@link #range} is sound:
 * {@code LIVE} has an interval that holds every value of the operand that is not null, {@code
 * EMPTY} means it is null at every row, and {@code UNKNOWN} that a value on the way could leave
 * its lane or a rule cannot answer. So a {@code LIVE} answer was reached by lanes that never
 * wrapped. A wider interval than the values costs speed, never an answer. A rule is the
 * operation of the same name of {@link VarkaValueRange}; the shift right and the sign mask have
 * their own. An instance owns its stacks, so it belongs to one task.
 */
public final class VarkaOperandRange {

  /** What {@link #range} answers. */
  public enum State {
    LIVE, EMPTY, UNKNOWN
  }

  /** The most operations of a program; a shared subtree counts once for each path to it. */
  public static final int MAX_OPS = 256;

  private static final long MAX_OFFSET = VarkaBatchArgs.MAX_OFFSET_MICROS;

  private enum Op {
    COLUMN, CONST, NONE, ADD, SUB, MUL, NEG, DIV, SHR, SIGN_AND, HULL, SHIFT, FIT_INT
  }

  /** The operand's tree in postfix order. */
  private final Op[] ops;
  /** For each operation its column's slot, its count, or its first index in {@link #consts}. */
  private final int[] arg;
  private final long[] consts;
  /** The kernel input slots the program reads, ascending, and each one's lane. */
  private final int[] slots;
  private final LaneType[] lanes;
  /** The two stacks of the evaluation; an entry with {@code lo > hi} is empty. */
  private final long[] lo;
  private final long[] hi;
  private boolean unknown;

  private VarkaOperandRange(Walk walk) {
    this.ops = walk.ops.toArray(Op[]::new);
    this.arg = walk.args.stream().mapToInt(Integer::intValue).toArray();
    this.consts = walk.consts.stream().mapToLong(Long::longValue).toArray();
    this.slots = walk.slots.keySet().stream().mapToInt(Integer::intValue).toArray();
    this.lanes = walk.slots.values().toArray(LaneType[]::new);
    this.lo = new long[walk.deepest];
    this.hi = new long[walk.deepest];
  }

  /**
   * The name of the first node of {@code operand} that has no rule, as {@code Year/INT}, or what
   * else keeps a program from being built; null where {@link #compile} can build one. It reads
   * the shape alone and no literal's value, so every caller of a shape gets one answer.
   */
  public static @Nullable String unsupported(VarkaVectorIR operand) {
    return walk(operand, new Walk(null));
  }

  public static boolean supports(VarkaVectorIR operand) {
    return unsupported(operand) == null;
  }

  /** The program of {@code operand}, with the values of its literals. */
  public static VarkaOperandRange compile(VarkaVectorIR operand,
      VarkaRangeAnalysis.Literals literals) {
    var walk = new Walk(Objects.requireNonNull(literals));
    String name = walk(operand, walk);
    if (name != null) {
      throw VarkaErrors.illegalArgument("no range program for the operand: " + name);
    }
    return new VarkaOperandRange(walk);
  }

  /** How many columns the operand reads; column {@code k} is a kernel input slot and a lane. */
  public int columns() {
    return slots.length;
  }

  public int column(int k) {
    return slots[k];
  }

  public LaneType lane(int k) {
    return lanes[k];
  }

  /**
   * The interval of the operand in a batch: for each slot {@link #column} names, {@code live[s]}
   * says whether the column has a value, and {@code least[s]} and {@code greatest[s]} hold its
   * range. On {@code LIVE} the two ends go to {@code out}; otherwise it is left as it was.
   */
  public State range(boolean[] live, long[] least, long[] greatest, long[] out) {
    unknown = false;
    int top = 0;
    for (int i = 0; i < ops.length; i++) {
      int a = arg[i];
      switch (ops[i]) {
        case COLUMN -> {
          lo[top] = live[a] ? least[a] : Long.MAX_VALUE;
          hi[top++] = live[a] ? greatest[a] : Long.MIN_VALUE;
        }
        case CONST -> {
          lo[top] = consts[a];
          hi[top++] = consts[a];
        }
        case NONE -> empty(top++);
        case ADD -> add(--top);
        case SUB -> subtract(--top);
        case MUL -> multiply(--top);
        case SIGN_AND -> signAnd(--top);
        // The empty entry is the identity of both.
        case HULL -> {
          top--;
          lo[top - 1] = Math.min(lo[top - 1], lo[top]);
          hi[top - 1] = Math.max(hi[top - 1], hi[top]);
        }
        case NEG -> negate(top - 1);
        case DIV -> divide(top - 1, consts[a], consts[a + 1]);
        case SHR -> shiftRight(top - 1, a);
        case SHIFT -> widen(top - 1);
        case FIT_INT -> fitInt(top - 1);
      }
    }
    if (unknown) {
      return State.UNKNOWN;
    }
    if (lo[0] > hi[0]) {
      return State.EMPTY;
    }
    out[0] = lo[0];
    out[1] = hi[0];
    return State.LIVE;
  }

  private boolean isEmpty(int at) {
    return lo[at] > hi[at];
  }
  private void empty(int at) {
    lo[at] = Long.MAX_VALUE;
    hi[at] = Long.MIN_VALUE;
  }

  /** Whether the operation over {@code r - 1} and {@code r} is over an empty one, and so empty. */
  private boolean strict(int r) {
    boolean none = isEmpty(r - 1) || isEmpty(r);
    if (none) {
      empty(r - 1);
    }
    return none;
  }

  /** A sum overflows where both operands' signs differ from the wrapped sum's. */
  private void add(int r) {
    int l = r - 1;
    if (strict(r)) {
      return;
    }
    long low = lo[l] + lo[r];
    long high = hi[l] + hi[r];
    unknown |= (((lo[l] ^ low) & (lo[r] ^ low)) | ((hi[l] ^ high) & (hi[r] ^ high))) < 0;
    lo[l] = low;
    hi[l] = high;
  }

  private void subtract(int r) {
    int l = r - 1;
    if (strict(r)) {
      return;
    }
    long low = lo[l] - hi[r];
    long high = hi[l] - lo[r];
    // A difference overflows where the operands' signs differ and the result's is not the first's.
    unknown |= (((lo[l] ^ hi[r]) & (lo[l] ^ low)) | ((hi[l] ^ lo[r]) & (hi[l] ^ high))) < 0;
    lo[l] = low;
    hi[l] = high;
  }

  /** The least and the greatest of the four corner products. */
  private void multiply(int r) {
    int l = r - 1;
    if (strict(r)) {
      return;
    }
    long p1 = product(lo[l], lo[r]);
    long p2 = product(lo[l], hi[r]);
    long p3 = product(hi[l], lo[r]);
    long p4 = product(hi[l], hi[r]);
    lo[l] = Math.min(Math.min(p1, p2), Math.min(p3, p4));
    hi[l] = Math.max(Math.max(p1, p2), Math.max(p3, p4));
  }

  private long product(long a, long b) {
    long wrapped = a * b;
    // The full product is a long exactly where its high word is the low word's sign.
    unknown |= Math.multiplyHigh(a, b) != (wrapped >> 63);
    return wrapped;
  }

  private void negate(int at) {
    if (isEmpty(at)) {
      return;
    }
    unknown |= lo[at] == Long.MIN_VALUE;
    long low = -hi[at];
    hi[at] = -lo[at];
    lo[at] = low;
  }

  /**
   * The quotient truncates toward zero, which keeps the order of the dividends, reversed by a
   * negative divisor. It is exact only for a dividend whose magnitude is under {@code bound}.
   */
  private void divide(int at, long divisor, long bound) {
    if (isEmpty(at)) {
      return;
    }
    if (lo[at] <= -bound || hi[at] >= bound) {
      unknown = true;
      return;
    }
    long a = lo[at] / divisor;
    long b = hi[at] / divisor;
    lo[at] = Math.min(a, b);
    hi[at] = Math.max(a, b);
  }

  private void shiftRight(int at, int count) {
    if (isEmpty(at)) {
      return;
    }
    lo[at] >>= count;
    hi[at] >>= count;
  }

  /**
   * {@code s & v} where {@code s} is a shift's result and {@code v} any value: {@code -1 & v} is
   * {@code v} and {@code 0 & v} is 0, so where {@code s} is one of the two the answer is 0 or
   * {@code v}. For any other {@code s} there is no rule.
   */
  private void signAnd(int r) {
    int l = r - 1;
    if (strict(r)) {
      return;
    }
    long x = lo[l];
    long y = hi[l];
    if (x == 0 && y == 0) {
      lo[l] = 0;
      hi[l] = 0;
    } else if (x == -1 && y == -1) {
      lo[l] = lo[r];
      hi[l] = hi[r];
    } else if (x >= -1 && y <= 0) {
      lo[l] = Math.min(0, lo[r]);
      hi[l] = Math.max(0, hi[r]);
    } else {
      unknown = true;
    }
  }

  /** A zone node's answer is its operand moved by an offset of at most 18 hours either way. */
  private void widen(int at) {
    if (isEmpty(at)) {
      return;
    }
    unknown |= lo[at] < Long.MIN_VALUE + MAX_OFFSET || hi[at] > Long.MAX_VALUE - MAX_OFFSET;
    lo[at] -= MAX_OFFSET;
    hi[at] += MAX_OFFSET;
  }

  /** A lane of 32 bits past int32 has wrapped, and a later node could bring it back inside. */
  private void fitInt(int at) {
    if (isEmpty(at)) {
      return;
    }
    unknown |= lo[at] < Integer.MIN_VALUE || hi[at] > Integer.MAX_VALUE;
  }

  /**
   * One walk of a tree, which counts the operations and, where it has the literals' values, builds
   * the program. The same walk answers whether a tree has a program, so the two agree.
   */
  private static final class Walk {
    private final @Nullable VarkaRangeAnalysis.Literals literals;
    private final List<Op> ops = new ArrayList<>();
    private final List<Integer> args = new ArrayList<>();
    private final List<Long> consts = new ArrayList<>();
    private final Map<Integer, LaneType> slots = new TreeMap<>();
    private int count;
    private int depth;
    private int deepest;

    Walk(@Nullable VarkaRangeAnalysis.Literals literals) { this.literals = literals; }

    /** Appends an operation that leaves {@code pushed} entries more on the stacks. */
    @Nullable String emit(Op op, int argument, int pushed) {
      if (++count > MAX_OPS) {
        return "more than " + MAX_OPS + " range operations";
      }
      ops.add(op);
      args.add(argument);
      depth += pushed;
      deepest = Math.max(deepest, depth);
      return null;
    }

    long value(LiteralSlot slot) {
      if (slot.laneType() == LaneType.INT) {
        return literals.ints().applyAsInt(slot.index());
      }
      OptionalLong v = literals.longs().apply(slot.index());
      if (v.isEmpty()) {
        throw VarkaErrors.illegalArgument("no long literal in slot " + slot.index());
      }
      return v.getAsLong();
    }

    @Nullable String constant(long value) {
      consts.add(value);
      return emit(Op.CONST, consts.size() - 1, 1);
    }
  }

  private static String nameOf(VarkaVectorIR node) {
    return node.getClass().getSimpleName() + "/" + node.laneType();
  }

  /** Appends the operations of {@code node}, or names what has no rule. */
  private static @Nullable String walk(VarkaVectorIR node, Walk out) {
    LaneType lane = node.laneType();
    if (lane != LaneType.LONG && lane != LaneType.INT) {
      return nameOf(node);
    }
    return switch (node) {
      case ColumnRef c -> {
        if (lane != LaneType.LONG) {
          yield nameOf(node);
        }
        out.slots.put(c.ordinal(), lane);
        yield out.emit(Op.COLUMN, c.ordinal(), 1);
      }
      case LiteralSlot s -> out.literals == null
          ? out.emit(Op.CONST, 0, 1) : out.constant(out.value(s));
      case NullValue _ -> out.emit(Op.NONE, 0, 1);
      // A sign extension keeps every value.
      case WidenLane w -> lane == LaneType.LONG && w.child().laneType() == LaneType.INT
          ? walk(w.child(), out) : nameOf(node);
      case NarrowLane n -> lane == LaneType.INT && n.child().laneType() == LaneType.LONG
          ? then(walk(n.child(), out), out, Op.FIT_INT) : nameOf(node);
      // The child's interval holds the value whatever the guard does with a value outside.
      case GuardedRange g -> walk(g.child(), out);
      case IntArith n -> {
        Op op = switch (n.op()) {
          case ADD -> Op.ADD;
          case SUB -> Op.SUB;
          case MUL -> Op.MUL;
          case DIV -> null;
        };
        if (op == null) {
          yield nameOf(node);
        }
        yield fitted(binary(n.left(), n.right(), op, out), lane, out);
      }
      case IntNeg n -> {
        if (n.abs()) {
          yield nameOf(node);
        }
        yield fitted(then(walk(n.child(), out), out, Op.NEG), lane, out);
      }
      case ConstDivide n -> lane == LaneType.LONG ? divided(n, out) : nameOf(node);
      case BitOp n -> {
        if (lane == LaneType.LONG && n.op() == BitOpKind.SHR
            && n.right() instanceof LiteralSlot count) {
          String name = walk(n.left(), out);
          if (name != null) {
            yield name;
          }
          // A long lane's shift count is taken in its low six bits.
          yield out.emit(Op.SHR, out.literals == null ? 0 : (int) (out.value(count) & 63), 0);
        }
        if (lane == LaneType.LONG && n.op() == BitOpKind.AND
            && n.left() instanceof BitOp l && l.op() == BitOpKind.SHR) {
          yield binary(n.left(), n.right(), Op.SIGN_AND, out);
        }
        yield nameOf(node);
      }
      // A hull: each of these answers a value of one of its operands, or a null.
      case Greatest n -> binary(n.left(), n.right(), Op.HULL, out);
      case Least n -> binary(n.left(), n.right(), Op.HULL, out);
      case IfElse n -> binary(n.thenNode(), n.elseNode(), Op.HULL, out);
      case ToLocal n -> then(walk(n.instant(), out), out, Op.SHIFT);
      case ToInstant n -> then(walk(n.local(), out), out, Op.SHIFT);
      // The kept offset only chooses between two instants, both within 18 hours of the local time.
      case ToInstantKept n -> then(walk(n.local(), out), out, Op.SHIFT);
      // No rule, by the file that holds the record.
      case VarkaLeafNodes.DecimalColumn _, VarkaLeafNodes.DecimalWord _,
          VarkaLeafNodes.DecimalPair _, VarkaLeafNodes.WordConst _ -> nameOf(node);
      case VarkaDateNodes.AddDays _, VarkaDateNodes.SubDays _, VarkaDateNodes.DateDiff _,
          VarkaDateNodes.DayOfWeek _, VarkaDateNodes.WeekDay _, VarkaDateNodes.DayOfWeekIso _,
          VarkaDateNodes.NextDay _, VarkaDateNodes.ThursdayOf _, VarkaDateNodes.GuardedDay _ ->
          nameOf(node);
      case VarkaChronoNodes.AddMonths _, VarkaChronoNodes.MakeDate _, Chrono _,
          VarkaConversionNodes.ConvertLane _, VarkaConversionNodes.ReinterpretLane _ ->
          nameOf(node);
      case VarkaDecimalNodes.WidenDecimal _, VarkaDecimalNodes.InterleaveDecimal _,
          VarkaDecimalNodes.WideMul _, VarkaDecimalNodes.ScaleDown _,
          VarkaDecimalNodes.PairMul _ -> nameOf(node);
      case VarkaDivisionNodes.BoundedDivide _, VarkaDivisionNodes.FloatRemainder _,
          VarkaIntNodes.BitCount _, VarkaHashNodes.HashStep _, VarkaHashNodes.CanonicalBits _ ->
          nameOf(node);
      case VarkaMathNodes.MathUnary _, VarkaMathNodes.Fma _, VarkaMathNodes.TableLookup _,
          VarkaMathNodes.MathBinary _, VarkaMathNodes.MathFinish _ -> nameOf(node);
      case VarkaRoundingNodes.RoundToIntegral _, VarkaRoundingNodes.RoundToScale _,
          VarkaRoundingNodes.CanonicalFloat _ -> nameOf(node);
      case VarkaChoiceNodes.CondValue _, VarkaChoiceNodes.BoolOutput _, Cond _ -> nameOf(node);
    };
  }

  /** {@code op}, which changes the entry on top, after a walk that answered {@code name}. */
  private static @Nullable String then(@Nullable String name, Walk out, Op op) {
    return name != null ? name : out.emit(op, 0, 0);
  }

  /** The two operands' operations and then {@code op}, which replaces the two by one. */
  private static @Nullable String binary(VarkaVectorIR left, VarkaVectorIR right, Op op,
      Walk out) {
    String name = walk(left, out);
    if (name == null) {
      name = walk(right, out);
    }
    return name != null ? name : out.emit(op, 0, -1);
  }

  private static @Nullable String fitted(@Nullable String name, LaneType lane, Walk out) {
    return lane == LaneType.INT ? then(name, out, Op.FIT_INT) : name;
  }

  private static @Nullable String divided(ConstDivide n, Walk out) {
    String name = walk(n.child(), out);
    if (name != null) {
      return name;
    }
    int at = out.consts.size();
    out.consts.add(n.divisor());
    out.consts.add(n.dividendBound());
    return out.emit(Op.DIV, at, 0);
  }
}
