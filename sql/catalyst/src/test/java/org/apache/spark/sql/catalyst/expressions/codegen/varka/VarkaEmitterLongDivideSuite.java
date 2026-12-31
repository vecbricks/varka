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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;

import scala.Enumeration;
import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.IntegralDivide;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext;
import org.apache.spark.sql.catalyst.expressions.Pmod;
import org.apache.spark.sql.catalyst.expressions.Remainder;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.SparkAnswers;
import org.apache.spark.sql.types.DataTypes;

/**
 * {@code div}, {@code %} and {@code pmod} of a {@code BIGINT} by a literal (VARKA-30, part 30b1),
 * compiled, emitted and run, each row held to {@link VarkaReference} and to Spark's own
 * {@code eval}, ANSI on and off, with every other row null.
 *
 * <p>The long constant division is exact for a dividend below {@code 2^52} in magnitude. A form
 * that divides guards its dividend there and must decline a batch with a live value past it, for
 * the row engine to answer; a form by {@code +-1}, by a power of two or by {@code Long.MIN_VALUE}
 * divides nothing and must answer every long. The one row that raises is ANSI's
 * {@code Long.MIN_VALUE div -1}.
 *
 * <p>In its own JVM: it emits at several lane counts.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterLongDivideSuite {

  private static final Attribute L = VarkaSqlResolve.column("l", DataTypes.LongType);

  private static final long BOUND = VarkaDivisionNodes.ConstDivide.EXACT_DIVIDEND_BOUND;

  /**
   * The literal divisors: {@code +-1}, powers of two and their neighbours, odd ones, both sides
   * of {@code 2^52}, past which the quotient is 0, and of {@code -2^62}, below which
   * {@code pmod}'s sum wraps, and the ends of the range.
   */
  private static final long[] DIVISORS = {1, -1, 2, -2, 3, 7, -7, 8, -8, 10, 1_000_000,
      1L << 40, -(1L << 40) + 1, BOUND - 1, BOUND, BOUND + 1, -BOUND - 1, 1L << 62, -(1L << 62),
      -(1L << 62) - 1, (1L << 62) + 1, Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE};

  /** Dividends past the bound, one to a batch. */
  private static final long[] PAST = {BOUND, -BOUND, BOUND + 1, 1L << 62, -(1L << 62) - 1,
      Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE};

  private enum Op {
    DIV, REM, PMOD;

    Expression by(Expression dividend, Expression divisor, Enumeration.Value mode) {
      NumericEvalContext context = NumericEvalContext.apply(mode, false);
      return switch (this) {
        case DIV -> new IntegralDivide(dividend, divisor, context);
        case REM -> new Remainder(dividend, divisor, context);
        case PMOD -> new Pmod(dividend, divisor, context);
      };
    }
  }

  /** The modes a query can ask {@code op} for: {@code try_mod} is the one TRY form. */
  private static List<Enumeration.Value> modes(Op op) {
    return op == Op.REM ? List.of(EvalMode.LEGACY(), EvalMode.ANSI(), EvalMode.TRY())
        : List.of(EvalMode.LEGACY(), EvalMode.ANSI());
  }

  /** The default emit, both lowerings of the long division, and four int lanes. */
  private static final List<VarkaEmitOptions> OPTIONS = List.of(VarkaMatrixRuns.BASE,
      VarkaMatrixRuns.BASE.withUseAVX(2),
      VarkaMatrixRuns.BASE.withUseAVX(VarkaEmitOptions.AVX512_LEVEL),
      VarkaMatrixRuns.BASE.withLanesOverride(4));

  private static Seq<Attribute> columns(Attribute... columns) {
    return CollectionConverters.asScala(List.of(columns)).toSeq();
  }

  private static Seq<NamedExpression> entry(Expression e) {
    return CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq();
  }

  private static Expression literal(long c) {
    return Literal.create(c, DataTypes.LongType);
  }

  /** Whether a division by {@code c} reads its dividend through the bounded quotient. */
  private static boolean guarded(long c) {
    return Long.bitCount(Math.abs(c)) != 1;
  }

  /** Dividends below the bound: its ends, small ones, multiples of {@code c} and a draw. */
  private static long[] inRange(long c, SplittableRandom random) {
    var out = new ArrayList<Long>(List.of(0L, 1L, -1L, 5L, -5L, 7L, -7L, 8L, -8L, 1L << 40,
        -(1L << 40), BOUND - 1, -BOUND + 1));
    for (long k : new long[] {1, -1, 2, -2, 1000, -1000}) {
      for (long near = -1; near <= 1; near++) {
        long v = c * k + near;
        if (v > -BOUND && v < BOUND) {
          out.add(v);
        }
      }
    }
    for (int i = 0; i < 64; i++) {
      out.add(random.nextLong() >> 11 + random.nextInt(52));
    }
    return out.stream().filter(v -> v > -BOUND && v < BOUND).mapToLong(Long::longValue).toArray();
  }

  /** One division compiled and emitted, and Spark's {@code eval} of it. */
  private record Kernel(String name, Expression e, CompiledVarkaProjection plan,
      VarkaEmitterFixtures.Emitted emitted, VarkaSparkOracle oracle) {

    static Kernel of(Expression e, VarkaEmitOptions options) {
      CompiledVarkaProjection plan = VarkaExpressionCompiler.compile(entry(e), columns(L), options)
          .orElseThrow(() -> new AssertionError(e + " declines"));
      return new Kernel(e + " useAVX=" + options.useAVX() + " lanes=" + options.lanesOverride(),
          e, plan, VarkaEmitterFixtures.emit(plan.outputs(), 1, plan.numLiterals(), options),
          new VarkaSparkOracle(CollectionConverters.asScala(List.of(e)).toSeq(), columns(L)));
    }

    /**
     * Whether the kernel answers a batch of {@code values}, each followed by a null row whose
     * lane holds {@code underNull}; every answered row is held to the reference and to Spark.
     */
    boolean answers(long[] values, long underNull) {
      int n = values.length * 2;
      var data = new long[1][n];
      var nulls = new boolean[1][n];
      for (int r = 0; r < n; r++) {
        nulls[0][r] = r % 2 == 1;
        data[0][r] = nulls[0][r] ? underNull : values[r / 2];
      }
      return VarkaKernelChecks.runAndCompareLong(name, emitted.className(), emitted.bytes(),
          plan.outputs(), 1, plan.longLiterals().stream().mapToLong(Long::longValue).toArray(),
          plan.literals().stream().mapToInt(Integer::intValue).toArray(),
          new LongBatch(n, nulls, data, false), true, spark());
    }

    private SparkAnswers spark() {
      return new SparkAnswers() {
        @Override
        public VarkaKernelChecks.Answer answer(int output, long[] values, boolean[] isNull) {
          Option<Object> value = isNull[0] ? Option.empty() : Option.apply((Object) values[0]);
          VarkaSparkOracle.Answer a = oracle.answer(output,
              CollectionConverters.asScala(List.of(value)).toSeq());
          if (a instanceof VarkaSparkOracle.Value v) {
            return new VarkaKernelChecks.Answer.Value(v.v());
          } else if (a instanceof VarkaSparkOracle.Raised r) {
            return new VarkaKernelChecks.Answer.Raised(r.e());
          }
          return new VarkaKernelChecks.Answer.Null();
        }

        @Override
        public String sql(int output) {
          return e.toString();
        }
      };
    }
  }

  /** {@code op} by every literal, in every mode, under {@code options}. */
  private static void check(Op op, VarkaEmitOptions options) {
    var random = new SplittableRandom(3001);
    for (long c : DIVISORS) {
      long[] inside = inRange(c, random);
      for (Enumeration.Value mode : modes(op)) {
        Kernel k = Kernel.of(op.by(L, literal(c), mode), options);
        // A null row's value past the bound, or Long.MIN_VALUE under a negation, condemns nothing.
        assertTrue(k.answers(inside, Long.MIN_VALUE), k.name() + ": declined below 2^52");
        for (long v : PAST) {
          if (!raises(op, c, v, mode)) {
            assertEquals(!guarded(c), k.answers(new long[] {5, v, -7}, 0),
                k.name() + " with " + v);
          }
        }
      }
    }
  }

  /** The one row of these divisions that raises, which has a test of its own. */
  private static boolean raises(Op op, long c, long v, Enumeration.Value mode) {
    return op == Op.DIV && c == -1 && v == Long.MIN_VALUE && mode.equals(EvalMode.ANSI());
  }

  @Test
  @DisplayName("BIGINT div -1 under ANSI declines a batch with a live Long.MIN_VALUE")
  public void divByMinusOneOverflows() {
    for (VarkaEmitOptions options : OPTIONS) {
      Kernel k = Kernel.of(Op.DIV.by(L, literal(-1), EvalMode.ANSI()), options);
      assertFalse(k.answers(new long[] {5, Long.MIN_VALUE, -7}, 0), k.name());
    }
  }

  @Test
  @DisplayName("BIGINT div by each literal answers as Spark does, and declines past its guard")
  public void divByALiteral() {
    OPTIONS.forEach(options -> check(Op.DIV, options));
  }

  @Test
  @DisplayName("BIGINT % and try_mod by each literal answer as Spark does, and decline past "
      + "their guard")
  public void remainderByALiteral() {
    OPTIONS.forEach(options -> check(Op.REM, options));
  }

  @Test
  @DisplayName("BIGINT pmod by each literal answers MathUtils.pmod, its wrap at r + n below "
      + "-2^62 included, and declines past its guard")
  public void pmodByALiteral() {
    OPTIONS.forEach(options -> check(Op.PMOD, options));
  }

  private static List<String> reasons(Expression e, Seq<Attribute> columns, boolean twoLane) {
    return reasons(e, columns, twoLane, VarkaMatrixRuns.BASE);
  }

  private static List<String> reasons(Expression e, Seq<Attribute> columns, boolean twoLane,
      VarkaEmitOptions options) {
    var out = new ArrayList<String>();
    VarkaExpressionCompiler.declines(entry(e), columns, options,
        new VarkaAdmission(Set.of(), twoLane)).values().forEach(d -> out.add(d.reason()));
    return out;
  }

  @Test
  @DisplayName("a literal zero and a column divisor decline by name in every mode")
  public void otherDivisorsDeclineByName() {
    Attribute l2 = VarkaSqlResolve.column("l2", DataTypes.LongType);
    for (Op op : Op.values()) {
      for (Enumeration.Value mode : modes(op)) {
        assertEquals(List.of("an integral division by a literal zero"),
            reasons(op.by(L, literal(0), mode), columns(L), false), op + " " + mode);
        List<String> column = reasons(op.by(L, l2, mode), columns(L, l2), false);
        assertTrue(column.size() == 1 && column.get(0).startsWith("a BIGINT division by a value"),
            op + " " + mode + ": " + column);
      }
    }
  }

  @Test
  @DisplayName("where two-lane masks fall back a guarded division declines, a bounded dividend's "
      + "fuses where the conversions are instructions, and a power of two always does")
  public void twoLaneHostDeclinesTheGuard() {
    Attribute i = VarkaSqlResolve.column("i", DataTypes.IntegerType);
    Expression widened = new Cast(i, DataTypes.LongType, Option.empty(), EvalMode.LEGACY());
    for (Op op : Op.values()) {
      for (long c : new long[] {7, -7, BOUND + 1}) {
        Expression e = op.by(L, literal(c), EvalMode.LEGACY());
        assertEquals(List.of(VarkaKernelPlan.TWO_LANE_BIGINT_DIVIDE_REASON),
            reasons(e, columns(L), true), e + "");
        assertEquals(List.of(), reasons(e, columns(L), false), e + "");
        // A divisor past the int range keeps `div` of a widened int at the long lane.
        Expression bounded = op.by(widened, literal(c == 7 ? 1L << 33 | 1 : c), EvalMode.LEGACY());
        assertEquals(List.of(), reasons(bounded, columns(i), true,
            VarkaMatrixRuns.BASE.withUseAVX(VarkaEmitOptions.AVX512_LEVEL)), bounded + "");
        // div by -7 is the int lane's, and a quotient past 2^52 converts nothing.
        boolean converts = c != BOUND + 1 && !(op == Op.DIV && c == -7);
        assertEquals(converts ? List.of(VarkaKernelPlan.TWO_LANE_BIGINT_DIVIDE_REASON) : List.of(),
            reasons(bounded, columns(i), true, VarkaMatrixRuns.BASE.withUseAVX(2)), bounded + "");
      }
      for (long c : new long[] {1, 8, -8}) {
        Expression e = op.by(L, literal(c), EvalMode.LEGACY());
        assertEquals(List.of(), reasons(e, columns(L), true), e + "");
      }
    }
    Expression negation = Op.DIV.by(L, literal(-1), EvalMode.ANSI());
    assertEquals(List.of(VarkaKernelPlan.TWO_LANE_CHECK_REASON),
        reasons(negation, columns(L), true));
  }
}
