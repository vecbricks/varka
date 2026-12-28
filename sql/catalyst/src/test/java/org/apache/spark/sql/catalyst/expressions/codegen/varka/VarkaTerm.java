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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * A formula over bit-vectors and truth values, for proving an emitted kernel from its bytecode
 * (VARKA-684 part 4): a constant, an unknown, or an operator over terms. A term prints as SMT-LIB
 * through a {@link Script} and computes its own value for given unknowns, and the two agree:
 * {@code VarkaTermSuite} holds the value to the JVM's and writes the file that holds the text to
 * the value under the solvers.
 *
 * <p>{@link VarkaSmtTerm} is a different thing: its longs are integers, which prove a division but
 * have no {@code &} or {@code |} of two unknowns, and a kernel is mostly those.
 *
 * <p>Terms are immutable and share their operands, so a term is a graph, and the tree it stands
 * for can be exponentially larger. Every walk here therefore visits a shared operand once, and an
 * operator's term is equal only to itself, since a record's own {@code equals} would walk the tree.
 *
 * <p>A term's width is its number of bits, any number, or 0 for a truth value. A value is signed,
 * as Java's are, and a truth value is 0 or 1.
 */
sealed interface VarkaTerm {

  VarkaTerm TRUE = new Const(0, BigInteger.ONE);
  VarkaTerm FALSE = new Const(0, BigInteger.ZERO);

  int width();

  record Const(int width, BigInteger value) implements VarkaTerm {
    public Const {
      value = width == 0 ? value : VarkaSmtTerm.wrap(value, width);
    }
  }

  /** An unknown. Its name has no {@code !}, which the names a {@link Script} makes up have. */
  record Var(String name, int width) implements VarkaTerm {
    public Var {
      if (!name.matches("[A-Za-z][A-Za-z0-9_.]*")) {
        throw new IllegalArgumentException("not a name for an unknown: " + name);
      }
    }
  }

  /** An operator over terms; {@code low} is the lowest bit an {@code EXTRACT} takes, else 0. */
  record App(Op op, int width, int low, List<VarkaTerm> args) implements VarkaTerm {
    public App {
      args = List.copyOf(args);
    }

    @Override
    public boolean equals(Object o) {
      return this == o;
    }

    @Override
    public int hashCode() {
      return System.identityHashCode(this);
    }

    @Override
    public String toString() {
      return op + " of " + args.size() + " terms";
    }
  }

  /**
   * The operators, by their SMT-LIB names. {@code DIV} truncates as Java's {@code /} does, and a
   * shift takes its count modulo the width, as Java's does and SMT-LIB's does not.
   */
  enum Op {
    ADD("bvadd"), SUB("bvsub"), MUL("bvmul"), DIV("bvsdiv"), AND("bvand"), OR("bvor"),
    XOR("bvxor"), SHL("bvshl"), LSHR("bvlshr"), CONCAT("concat"), EXTRACT("extract"),
    SIGN_EXTEND("sign_extend"), ZERO_EXTEND("zero_extend"), EQ("="), LT("bvslt"), LE("bvsle"),
    ALL("and"), ANY("or"), NOT("not"), ITE("ite");

    final String smt;

    Op(String smt) {
      this.smt = smt;
    }
  }

  // -------------------------------------------------------------------------------------------
  // Building terms. An operator over constants alone is computed at once, and a truth value that
  // decides or drops out of its operator is folded away.
  // -------------------------------------------------------------------------------------------

  static VarkaTerm of(int width, long value) {
    return new Const(width, BigInteger.valueOf(value));
  }

  static VarkaTerm of(boolean value) {
    return value ? TRUE : FALSE;
  }

  static VarkaTerm add(VarkaTerm a, VarkaTerm b) {
    return binary(Op.ADD, a, b);
  }

  static VarkaTerm sub(VarkaTerm a, VarkaTerm b) {
    return binary(Op.SUB, a, b);
  }

  static VarkaTerm mul(VarkaTerm a, VarkaTerm b) {
    return binary(Op.MUL, a, b);
  }

  /** Java's {@code a / b}. The divisor is a constant other than 0, for which Java throws. */
  static VarkaTerm div(VarkaTerm a, VarkaTerm b) {
    if (!(b instanceof Const c) || c.value().signum() == 0) {
      throw new IllegalArgumentException("a division by " + b + ", not by a constant other than 0");
    }
    return binary(Op.DIV, a, b);
  }

  static VarkaTerm and(VarkaTerm a, VarkaTerm b) {
    return binary(Op.AND, a, b);
  }

  static VarkaTerm or(VarkaTerm a, VarkaTerm b) {
    return binary(Op.OR, a, b);
  }

  static VarkaTerm xor(VarkaTerm a, VarkaTerm b) {
    return binary(Op.XOR, a, b);
  }

  /** Java's {@code a << count}, for a count of any width. */
  static VarkaTerm shl(VarkaTerm a, VarkaTerm count) {
    return shift(Op.SHL, a, count);
  }

  /** Java's {@code a >>> count}, for a count of any width. */
  static VarkaTerm lshr(VarkaTerm a, VarkaTerm count) {
    return shift(Op.LSHR, a, count);
  }

  /** The bits of {@code parts}, the first of them the highest. */
  static VarkaTerm concat(List<VarkaTerm> parts) {
    return parts.size() == 1 ? parts.get(0)
        : app(Op.CONCAT, parts.stream().mapToInt(VarkaTerm::width).sum(), 0, parts);
  }

  /** {@code width} bits of {@code a} from bit {@code low} up. */
  static VarkaTerm extract(VarkaTerm a, int low, int width) {
    if (low < 0 || width < 1 || low + width > a.width()) {
      throw new IllegalArgumentException(
          width + " bits from bit " + low + " of a term of " + a.width());
    }
    return width == a.width() ? a : app(Op.EXTRACT, width, low, List.of(a));
  }

  /** Whether bit {@code k} of {@code a} is set. */
  static VarkaTerm bit(VarkaTerm a, int k) {
    return eq(extract(a, k, 1), of(1, 1));
  }

  static VarkaTerm signExtend(VarkaTerm a, int width) {
    return extend(Op.SIGN_EXTEND, a, width);
  }

  static VarkaTerm zeroExtend(VarkaTerm a, int width) {
    return extend(Op.ZERO_EXTEND, a, width);
  }

  static VarkaTerm eq(VarkaTerm a, VarkaTerm b) {
    return app(Op.EQ, 0, 0, List.of(a, same(a, b)));
  }

  /** The signed {@code a < b}. */
  static VarkaTerm lt(VarkaTerm a, VarkaTerm b) {
    return app(Op.LT, 0, 0, List.of(bits(a), same(a, b)));
  }

  /** The signed {@code a <= b}. */
  static VarkaTerm le(VarkaTerm a, VarkaTerm b) {
    return app(Op.LE, 0, 0, List.of(bits(a), same(a, b)));
  }

  static VarkaTerm all(List<VarkaTerm> of) {
    return junction(Op.ALL, of, TRUE);
  }

  static VarkaTerm all(VarkaTerm... of) {
    return all(List.of(of));
  }

  static VarkaTerm any(List<VarkaTerm> of) {
    return junction(Op.ANY, of, FALSE);
  }

  static VarkaTerm any(VarkaTerm... of) {
    return any(List.of(of));
  }

  static VarkaTerm not(VarkaTerm a) {
    return app(Op.NOT, 0, 0, List.of(truth(a)));
  }

  static VarkaTerm ite(VarkaTerm condition, VarkaTerm then, VarkaTerm otherwise) {
    if (truth(condition) instanceof Const c) {
      return c.value().signum() != 0 ? then : otherwise;
    }
    return then == otherwise ? then
        : app(Op.ITE, then.width(), 0, List.of(condition, then, same(then, otherwise)));
  }

  private static VarkaTerm binary(Op op, VarkaTerm a, VarkaTerm b) {
    return app(op, a.width(), 0, List.of(bits(a), same(a, b)));
  }

  private static VarkaTerm shift(Op op, VarkaTerm a, VarkaTerm count) {
    if (Integer.bitCount(a.width()) != 1) {
      throw new IllegalArgumentException("a shift of " + a.width() + " bits, not a power of two");
    }
    // The count's low bits are all a shift reads, so widening or cutting it changes nothing.
    VarkaTerm c = count.width() < a.width() ? zeroExtend(count, a.width())
        : extract(count, 0, a.width());
    return app(op, a.width(), 0, List.of(a, c));
  }

  private static VarkaTerm extend(Op op, VarkaTerm a, int width) {
    if (width < bits(a).width()) {
      throw new IllegalArgumentException(a.width() + " bits do not extend to " + width);
    }
    return width == a.width() ? a : app(op, width, 0, List.of(a));
  }

  private static VarkaTerm junction(Op op, List<VarkaTerm> of, VarkaTerm unit) {
    var left = new ArrayList<VarkaTerm>();
    for (VarkaTerm t : of) {
      if (!(truth(t) instanceof Const c)) {
        left.add(t);
      } else if (!c.equals(unit)) {
        return t;
      }
    }
    return left.isEmpty() ? unit : left.size() == 1 ? left.get(0) : app(op, 0, 0, left);
  }

  private static VarkaTerm app(Op op, int width, int low, List<VarkaTerm> args) {
    var app = new App(op, width, low, args);
    return args.stream().allMatch(Const.class::isInstance)
        ? new Const(width, app.value(Map.of())) : app;
  }

  private static VarkaTerm same(VarkaTerm a, VarkaTerm b) {
    if (a.width() != b.width()) {
      throw new IllegalArgumentException("widths " + a.width() + " and " + b.width());
    }
    return b;
  }

  private static VarkaTerm truth(VarkaTerm a) {
    if (a.width() != 0) {
      throw new IllegalArgumentException("a truth value was expected, not " + a.width() + " bits");
    }
    return a;
  }

  private static VarkaTerm bits(VarkaTerm a) {
    if (a.width() == 0) {
      throw new IllegalArgumentException("bits were expected, not a truth value");
    }
    return a;
  }

  // -------------------------------------------------------------------------------------------
  // The value.
  // -------------------------------------------------------------------------------------------

  /** The value where each unknown has the value {@code unknowns} gives its name. */
  default BigInteger value(Map<String, BigInteger> unknowns) {
    return value(this, unknowns, new IdentityHashMap<>());
  }

  private static BigInteger value(VarkaTerm t, Map<String, BigInteger> unknowns,
      IdentityHashMap<VarkaTerm, BigInteger> done) {
    return switch (t) {
      case Const c -> c.value();
      case Var v -> {
        BigInteger x = unknowns.get(v.name());
        if (x == null) {
          throw new IllegalArgumentException("no value for " + v.name());
        }
        yield new Const(v.width(), x).value();
      }
      case App a -> {
        BigInteger known = done.get(a);
        if (known == null) {
          known = apply(a, a.args().stream().map(x -> value(x, unknowns, done)).toList());
          done.put(a, known);
        }
        yield known;
      }
    };
  }

  private static BigInteger apply(App t, List<BigInteger> v) {
    BigInteger a = v.get(0);
    BigInteger result = switch (t.op()) {
      case ADD -> a.add(v.get(1));
      case SUB -> a.subtract(v.get(1));
      case MUL -> a.multiply(v.get(1));
      case DIV -> a.divide(v.get(1));
      case AND -> a.and(v.get(1));
      case OR -> a.or(v.get(1));
      case XOR -> a.xor(v.get(1));
      case SHL -> a.shiftLeft(count(t, v.get(1)));
      case LSHR -> unsigned(a, t.width()).shiftRight(count(t, v.get(1)));
      case CONCAT -> {
        BigInteger all = BigInteger.ZERO;
        for (int k = 0; k < v.size(); k++) {
          int w = t.args().get(k).width();
          all = all.shiftLeft(w).or(unsigned(v.get(k), w));
        }
        yield all;
      }
      case EXTRACT -> a.shiftRight(t.low());
      case SIGN_EXTEND -> a;
      case ZERO_EXTEND -> unsigned(a, t.args().get(0).width());
      case EQ -> truth(a.equals(v.get(1)));
      case LT -> truth(a.compareTo(v.get(1)) < 0);
      case LE -> truth(a.compareTo(v.get(1)) <= 0);
      case ALL -> truth(v.stream().allMatch(x -> x.signum() != 0));
      case ANY -> truth(v.stream().anyMatch(x -> x.signum() != 0));
      case NOT -> truth(a.signum() == 0);
      case ITE -> a.signum() != 0 ? v.get(1) : v.get(2);
    };
    return new Const(t.width(), result).value();
  }

  private static int count(App shift, BigInteger count) {
    return count.mod(BigInteger.valueOf(shift.width())).intValueExact();
  }

  private static BigInteger unsigned(BigInteger v, int width) {
    return v.mod(BigInteger.ONE.shiftLeft(width));
  }

  private static BigInteger truth(boolean b) {
    return b ? BigInteger.ONE : BigInteger.ZERO;
  }

  // -------------------------------------------------------------------------------------------
  // The text.
  // -------------------------------------------------------------------------------------------

  /**
   * A proof file for {@code dev/varka_prove.sh}. Each operator's term is defined once, by a name of
   * its own, the first time a check reads it, so the text grows with the terms and not with the
   * trees they stand for. The definitions stay outside the checks' {@code push} and {@code pop},
   * where every later check can read them.
   */
  final class Script {
    private final StringBuilder text = new StringBuilder("(set-logic ALL)\n");
    private final Map<VarkaTerm, String> names = new IdentityHashMap<>();
    private final Map<String, Integer> unknowns = new HashMap<>();

    /** Adds the check whether {@code asserted} can all be true, and the verdict expected. */
    void check(String what, String verdict, List<VarkaTerm> asserted) {
      if (what.contains("\"") || what.contains("\n")) {
        throw new IllegalArgumentException("not a line to echo: " + what);
      }
      List<String> refs = asserted.stream().map(t -> ref(truth(t))).toList();
      text.append("(echo \"").append(what).append(": expect ").append(verdict).append("\")\n")
          .append("(push 1)\n");
      refs.forEach(r -> text.append("(assert ").append(r).append(")\n"));
      text.append("(check-sat)\n(pop 1)\n");
    }

    @Override
    public String toString() {
      return text.toString();
    }

    private static String sort(int width) {
      return width == 0 ? "Bool" : "(_ BitVec " + width + ")";
    }

    private String ref(VarkaTerm t) {
      return switch (t) {
        case Const c -> c.width() == 0 ? Boolean.toString(c.value().signum() != 0)
            : "(_ bv" + unsigned(c.value(), c.width()) + " " + c.width() + ")";
        case Var v -> {
          Integer width = unknowns.putIfAbsent(v.name(), v.width());
          if (width == null) {
            text.append("(declare-const ").append(v.name()).append(' ').append(sort(v.width()))
                .append(")\n");
          } else if (width != v.width()) {
            throw new IllegalArgumentException(v.name() + " at " + width + " and " + v.width());
          }
          yield v.name();
        }
        case App a -> {
          String name = names.get(a);
          if (name == null) {
            String body = body(a);
            name = "t!" + names.size();
            names.put(a, name);
            text.append("(define-fun ").append(name).append(" () ").append(sort(a.width()))
                .append(' ').append(body).append(")\n");
          }
          yield name;
        }
      };
    }

    private String body(App a) {
      var refs = new ArrayList<String>();
      a.args().forEach(x -> refs.add(ref(x)));
      String op = switch (a.op()) {
        case EXTRACT ->
            "(_ extract " + (a.low() + a.width() - 1) + " " + a.low() + ")";
        case SIGN_EXTEND, ZERO_EXTEND ->
            "(_ " + a.op().smt + " " + (a.width() - a.args().get(0).width()) + ")";
        case SHL, LSHR -> {
          refs.set(1, "(bvand " + refs.get(1) + " " + ref(of(a.width(), a.width() - 1)) + ")");
          yield a.op().smt;
        }
        case ADD, SUB, MUL, DIV, AND, OR, XOR, CONCAT, EQ, LT, LE, ALL, ANY, NOT, ITE ->
            a.op().smt;
      };
      return "(" + op + " " + String.join(" ", refs) + ")";
    }
  }

  /** {@code of} in the opposite order: lane 0 is a word's lowest bit, and a concat's last part. */
  static List<VarkaTerm> reversed(List<VarkaTerm> of) {
    var out = new ArrayList<>(of);
    Collections.reverse(out);
    return out;
  }
}
