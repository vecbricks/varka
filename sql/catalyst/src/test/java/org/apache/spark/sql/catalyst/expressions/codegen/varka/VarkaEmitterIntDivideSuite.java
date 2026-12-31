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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeSet;
import java.util.function.IntUnaryOperator;
import java.util.stream.IntStream;

import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.SparkArithmeticException;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.IntegralDivide;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext;
import org.apache.spark.sql.catalyst.expressions.Pmod;
import org.apache.spark.sql.catalyst.expressions.Remainder;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCompiledCheck.History;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Col;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Output;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.util.MathUtils;
import org.apache.spark.sql.types.DataTypes;

/**
 * The integral division over {@code INT} operands (VARKA-30): {@code %}, {@code pmod} and
 * the int quotient of {@code div} over two {@code INT} columns through the double route, held to
 * Java's own {@code %} and {@code /} and Spark's {@code MathUtils.pmod}, the definitions the row
 * engine evaluates, at several lane counts.
 *
 * <p>{@code rowPathAgrees} compiles Spark's own {@code Remainder} and {@code Pmod}, and
 * {@code divRowPathAgrees} its {@code IntegralDivide}, and holds each kernel to their
 * {@code eval}, the row path, in the modes a query can ask for. A literal divisor compiles to the
 * constant forms rather than to the node; {@code divRowPathAgrees} holds {@code div}'s.
 *
 * <p>The pairs are the plan's corners ({@code VARKA-30.md} 3.2): 0, {@code +-1},
 * {@code Integer.MIN_VALUE} and {@code Integer.MAX_VALUE}, every {@code +-2^k},
 * {@code +-(2^k - 1)} and {@code +-(2^k + 1)} that fits, and {@code +-3} and {@code +-7}, each
 * against each, then a seeded draw. A zero divisor's lane is null under {@code NULL} and
 * declines the batch under {@code FAIL}, unless its dividend is null. The sweeps of every
 * dividend against the corner divisors, and of every divisor against the corner dividends, run
 * under {@code -Dvarka.sweep=true}, as the other 2^32 sweeps do.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterIntDivideSuite {

  private static final ColumnRef A = new ColumnRef(0);
  private static final ColumnRef B = new ColumnRef(1);

  /** The lane counts each kernel is emitted at: the preferred width's, then 4 and 8. */
  private static final int[] LANES = {0, 4, 8};

  /** The corner values of {@code VARKA-30.md} 3.2, each once. */
  static final int[] CORNERS = corners();

  private static int[] corners() {
    var out = new ArrayList<Integer>(List.of(0, 1, -1, 3, -3, 7, -7, Integer.MIN_VALUE,
        Integer.MAX_VALUE, Integer.MIN_VALUE + 1, Integer.MAX_VALUE - 1));
    for (int k = 1; k < 31; k++) {
      int p = 1 << k;
      for (int v : new int[] {p, -p, p - 1, -(p - 1), p + 1, -(p + 1)}) {
        if (!out.contains(v)) {
          out.add(v);
        }
      }
    }
    return out.stream().mapToInt(Integer::intValue).toArray();
  }

  /**
   * What Spark answers for a valid pair with a non-zero divisor; for {@code QUOT}, the int
   * quotient the node answers, {@code Integer.MIN_VALUE / -1} saturated, which the compiler
   * corrects to {@code div}'s {@code 2^31} after widening.
   */
  private static int spark(DivKind kind, int a, int b) {
    return switch (kind) {
      case QUOT -> a == Integer.MIN_VALUE && b == -1 ? Integer.MAX_VALUE : a / b;
      case REM -> a % b;
      case PMOD -> MathUtils.pmod(a, b);
    };
  }

  /** One kernel's run: its status and its rows, a null row as null. */
  private record Ran(int status, Object[] values) {}

  /** {@code root} over the two columns, a null element a null row. */
  private static Ran run(VarkaVectorIR root, Integer[] as, Integer[] bs, int lanes) {
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(List.of(root), 2, 0,
        VarkaMatrixRuns.BASE.withLanesOverride(lanes)));
    var rows = new ArrayList<Integer[]>();
    for (int i = 0; i < as.length; i++) {
      rows.add(new Integer[] {as[i], bs[i]});
    }
    try {
      return run(loaded, rows, new int[0], true, false);
    } finally {
      loaded.loader().release();
    }
  }

  /**
   * A loaded kernel over rows of {@code (a, b)}; a null's lane holds 0 unless {@code poison}, and
   * {@code longOutput} says that the output column is {@code BIGINT}.
   */
  private static Ran run(VarkaEmitterFixtures.Loaded loaded, List<Integer[]> rows, int[] lits,
      boolean poison, boolean longOutput) {
    int n = rows.size();
    try (Arena arena = Arena.ofConfined()) {
      Col a = VarkaEmitterFixtures.makeInputData(arena, n, i -> rows.get(i)[0] == null,
          i -> rows.get(i)[0] == null ? 0 : rows.get(i)[0], poison);
      Col b = VarkaEmitterFixtures.makeInputData(arena, n, i -> rows.get(i)[1] == null,
          i -> rows.get(i)[1] == null ? 0 : rows.get(i)[1], poison);
      Output out = longOutput ? VarkaEmitterFixtures.makeLongOutput(arena, n)
          : VarkaEmitterFixtures.makeOutput(arena, n, -1);
      var src = new long[] {a.data().address(), b.data().address()};
      var srcValidity = new long[] {a.validityAddress(n), b.validityAddress(n)};
      var srcNulls = new int[] {a.nullCount(), b.nullCount()};
      var dst = new long[] {out.data().address()};
      var dstValidity = new long[] {out.validity().address()};
      long scratch = VarkaEmitterTestSupport.scratch(loaded.kernel(), n);
      // A BIGINT output's kernel is driven at the long lane, whose entry point takes the long
      // literals too; these shapes have none.
      int status = longOutput
          ? loaded.kernel().run(src, srcValidity, srcNulls, dst, dstValidity, lits, new long[0],
              n, scratch)
          : loaded.kernel().run(src, srcValidity, srcNulls, dst, dstValidity, lits, n, scratch);
      var values = new Object[n];
      for (int i = 0; i < n; i++) {
        if (validBit(out.validity(), i)) {
          values[i] = longOutput ? (Object) out.data().get(ValueLayout.JAVA_LONG, i * 8L)
              : (Object) out.data().get(ValueLayout.JAVA_INT, i * 4L);
        }
      }
      return new Ran(status, values);
    }
  }

  private static boolean validBit(MemorySegment validity, int i) {
    return (validity.get(ValueLayout.JAVA_BYTE, i / 8L) & (1 << (i % 8))) != 0;
  }

  /**
   * Runs {@code kind} over the pairs in both modes that test a zero divisor, at every lane count,
   * and checks each row against Spark's answer, a zero divisor's row null under {@code NULL}.
   * The pairs hold no zero divisor under {@code FAIL}, which would decline.
   */
  private static void checkPairs(DivKind kind, int[] as, int[] bs) {
    int n = as.length;
    var xs = new Integer[n];
    var ys = new Integer[n];
    for (int i = 0; i < n; i++) {
      xs[i] = as[i];
      ys[i] = bs[i];
    }
    for (Overflow mode : new Overflow[] {Overflow.NULL, Overflow.FAIL}) {
      for (int lanes : LANES) {
        Integer[] ysMode = ys;
        if (mode == Overflow.FAIL) {
          ysMode = ys.clone();
          for (int i = 0; i < n; i++) {
            if (ysMode[i] == 0) {
              ysMode[i] = 1;
            }
          }
        }
        Ran ran = run(new IntDivide(kind, mode, A, B), xs, ysMode, lanes);
        String where = kind + " " + mode + " lanes=" + lanes;
        assertEquals(0, ran.status(), where);
        for (int i = 0; i < n; i++) {
          int b = ysMode[i];
          Integer want = b == 0 ? null : spark(kind, as[i], b);
          assertEquals(want, ran.values()[i], where + ": " + as[i] + ", " + b);
        }
      }
    }
  }

  /** Every pair of {@code dividends} and {@code divisors}, as two parallel arrays. */
  private static int[][] cross(int[] dividends, int[] divisors) {
    int n = dividends.length * divisors.length;
    var as = new int[n];
    var bs = new int[n];
    int k = 0;
    for (int a : dividends) {
      for (int b : divisors) {
        as[k] = a;
        bs[k] = b;
        k++;
      }
    }
    return new int[][] {as, bs};
  }

  @Test
  @DisplayName("% and pmod by a column answer Java's remainder and MathUtils.pmod at every corner")
  public void cornersAgreeWithSpark() {
    int[][] pairs = cross(CORNERS, CORNERS);
    for (DivKind kind : DivKind.values()) {
      checkPairs(kind, pairs[0], pairs[1]);
    }
  }

  @Test
  @DisplayName("compiled %, try_mod and pmod, ANSI on and off, over a column and a literal "
      + "divisor, answer as Spark's eval does: nulls, a zero, -1 and Integer.MIN_VALUE")
  public void rowPathAgrees() {
    Attribute x = VarkaSqlResolve.column("x", DataTypes.IntegerType);
    Attribute y = VarkaSqlResolve.column("y", DataTypes.IntegerType);
    for (scala.Enumeration.Value m : List.of(EvalMode.LEGACY(), EvalMode.TRY(), EvalMode.ANSI())) {
      var forms = new ArrayList<Expression>();
      for (Expression divisor : List.of(y, Literal.create(-1, DataTypes.IntegerType),
          Literal.create(Integer.MIN_VALUE, DataTypes.IntegerType),
          Literal.create(7, DataTypes.IntegerType))) {
        forms.add(new Remainder(x, divisor, NumericEvalContext.apply(m, false)));
        // No query builds a TRY pmod, so it is left out.
        if (!m.equals(EvalMode.TRY())) {
          forms.add(new Pmod(x, divisor, NumericEvalContext.apply(m, false)));
        }
      }
      for (Expression e : forms) {
        checkAgainstRowPath(e, x, y, VarkaMatrixRuns.BASE, "REMAINDER_BY_ZERO");
      }
    }
  }

  @Test
  @DisplayName("% and pmod by a literal zero decline by name in every mode")
  public void literalZeroDivisorDeclinesByName() {
    Attribute x = VarkaSqlResolve.column("x", DataTypes.IntegerType);
    Expression zero = Literal.create(0, DataTypes.IntegerType);
    var cols = CollectionConverters.asScala(List.of(x)).toSeq();
    for (scala.Enumeration.Value m : List.of(EvalMode.LEGACY(), EvalMode.TRY(), EvalMode.ANSI())) {
      NumericEvalContext context = NumericEvalContext.apply(m, false);
      for (Expression e : List.of(new Remainder(x, zero, context), new Pmod(x, zero, context))) {
        var entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq();
        assertTrue(VarkaExpressionCompiler.compile(entry, cols, VarkaMatrixRuns.BASE).isEmpty(),
            e + " compiles");
        var reasons = new ArrayList<String>();
        VarkaExpressionCompiler.declines(entry, cols, VarkaMatrixRuns.BASE).values()
            .forEach(d -> reasons.add(d.reason()));
        assertTrue(reasons.stream()
            .anyMatch(r -> r.contains("an integral division by a literal zero")),
            e + ": " + reasons);
      }
    }
  }

  /**
   * Runs {@code e}'s kernel over every corner pair, and nulls on either side, and compares each
   * row with {@code eval}. Where {@code eval} raises, those rows leave the batch, and the kernel
   * must decline the batch that holds one of them.
   */
  private static void checkAgainstRowPath(Expression e, Attribute x, Attribute y,
      VarkaEmitOptions options, String zeroError) {
    var cols = CollectionConverters.asScala(List.of(x, y)).toSeq();
    var entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq();
    Optional<CompiledVarkaProjection> plan =
        VarkaExpressionCompiler.compile(entry, cols, options);
    assertTrue(plan.isPresent(), e + " does not compile");
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(plan.get().outputs(), 2,
        plan.get().numLiterals(), options));
    int[] lits = plan.get().literals().stream().mapToInt(Integer::intValue).toArray();
    Expression bound = VarkaSqlResolve.bind(e, cols);

    var rows = new ArrayList<Integer[]>();
    var raising = new ArrayList<Integer[]>();
    var expected = new ArrayList<Object>();
    Integer[] values = {null, 0, 1, -1, 7, -7, Integer.MIN_VALUE, Integer.MAX_VALUE};
    for (Integer a : values) {
      for (Integer b : values) {
        var row = new Integer[] {a, b};
        try {
          expected.add(bound.eval(new GenericInternalRow(new Object[] {a, b})));
          rows.add(row);
        } catch (SparkArithmeticException ex) {
          assertEquals(zeroError, ex.getCondition(), e + ": " + a + ", " + b);
          raising.add(row);
        }
      }
    }
    try {
      boolean longOutput = bound.dataType().equals(DataTypes.LongType);
      // A null row's lane holds an extreme, then 0: a zero under a null divisor raises nothing.
      for (boolean poison : new boolean[] {true, false}) {
        Ran ran = run(loaded, rows, lits, poison, longOutput);
        assertEquals(0, ran.status(), e + " poison=" + poison);
        for (int i = 0; i < rows.size(); i++) {
          assertEquals(expected.get(i), ran.values()[i],
              e + ": " + rows.get(i)[0] + ", " + rows.get(i)[1] + " poison=" + poison);
        }
      }
      for (Integer[] row : raising) {
        var batch = new ArrayList<>(rows);
        batch.add(row);
        assertEquals(VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO,
            run(loaded, batch, lits, true, longOutput).status(),
            e + ": " + row[0] + ", " + row[1]);
      }
    } finally {
      loaded.loader().release();
    }
  }

  @Test
  @DisplayName("compiled div, ANSI on and off, over a column and literal divisors, answers as "
      + "Spark's eval does: nulls, a zero, -1 and Integer.MIN_VALUE, whose quotient by -1 is 2^31")
  public void divRowPathAgrees() {
    Attribute x = VarkaSqlResolve.column("x", DataTypes.IntegerType);
    Attribute y = VarkaSqlResolve.column("y", DataTypes.IntegerType);
    Expression dividend = new Cast(x, DataTypes.LongType, Option.empty(), EvalMode.LEGACY());
    for (scala.Enumeration.Value m : List.of(EvalMode.LEGACY(), EvalMode.ANSI())) {
      var divisors = new ArrayList<Expression>();
      divisors.add(new Cast(y, DataTypes.LongType, Option.empty(), EvalMode.LEGACY()));
      // Each constant form: 1, -1, a general divisor of either sign and Integer.MIN_VALUE.
      for (long c : new long[] {1, -1, 7, -7, 8, Integer.MIN_VALUE}) {
        divisors.add(Literal.create(c, DataTypes.LongType));
      }
      for (Expression divisor : divisors) {
        for (int lanes : LANES) {
          checkAgainstRowPath(
              new IntegralDivide(dividend, divisor, NumericEvalContext.apply(m, false)),
              x, y, VarkaMatrixRuns.BASE.withLanesOverride(lanes), "DIVIDE_BY_ZERO");
        }
      }
    }
  }

  @Test
  @DisplayName("pmod(-1, Integer.MIN_VALUE) is Integer.MAX_VALUE, MathUtils.pmod's wrap at r + n")
  public void pmodWrapsAsSparkDoes() {
    Ran ran = run(new IntDivide(DivKind.PMOD, Overflow.NULL, A, B),
        new Integer[] {-1, -10, 10, Integer.MIN_VALUE, -2},
        new Integer[] {Integer.MIN_VALUE, -3, -3, -1, Integer.MIN_VALUE + 1}, 0);
    assertEquals(0, ran.status());
    assertEquals(List.of(Integer.MAX_VALUE, -1, 1, 0, 0), List.of(ran.values()));
  }

  @Test
  @DisplayName("a seeded draw of int pairs agrees with Spark, its divisors of every bit length")
  public void randomPairsAgreeWithSpark() {
    var random = new SplittableRandom(30);
    int n = 1 << 16;
    var as = new int[n];
    var bs = new int[n];
    for (int i = 0; i < n; i++) {
      as[i] = random.nextInt();
      // A divisor shifted right by up to 31 bits, so small divisors are as common as large.
      bs[i] = random.nextInt() >> random.nextInt(32);
    }
    for (DivKind kind : DivKind.values()) {
      checkPairs(kind, as, bs);
    }
  }

  @Test
  @DisplayName("a zero divisor nulls its row under NULL and declines under FAIL, and a null "
      + "dividend over it does neither")
  public void zeroDivisorNullsOrDeclines() {
    for (DivKind kind : DivKind.values()) {
      for (int lanes : LANES) {
        // A zero divisor on a live row, at the end of a batch longer than a vector.
        var xs = new Integer[17];
        var ys = new Integer[17];
        for (int i = 0; i < 17; i++) {
          xs[i] = 7 - i;
          ys[i] = 3;
        }
        ys[16] = 0;
        String where = kind + " lanes=" + lanes;
        Ran nulled = run(new IntDivide(kind, Overflow.NULL, A, B), xs, ys, lanes);
        assertEquals(0, nulled.status(), where);
        assertEquals(null, nulled.values()[16], where);
        assertEquals(spark(kind, xs[3], 3), nulled.values()[3], where);
        assertEquals(VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO,
            run(new IntDivide(kind, Overflow.FAIL, A, B), xs, ys, lanes).status(), where);
        // The same zero under a null dividend: null, and no decline, as Spark's DivModLike.
        xs[16] = null;
        Ran ran = run(new IntDivide(kind, Overflow.FAIL, A, B), xs, ys, lanes);
        assertEquals(0, ran.status(), where);
        assertEquals(null, ran.values()[16], where);
      }
    }
  }

  /**
   * One division as a case of the compiled check, over the edge pairs in turn, its first row plain
   * and nulls in both columns. A zero divisor is among the pairs except under {@code FAIL}, where
   * the check itself adds one.
   */
  private static VarkaFuzzCase compiledCase(DivKind kind, Overflow mode) {
    int[] as = {7, Integer.MIN_VALUE, Integer.MIN_VALUE, 5, 0, Integer.MAX_VALUE,
        Integer.MIN_VALUE, -7};
    int[] bs = {3, -1, 0, 0, 0, -1, Integer.MIN_VALUE, -4};
    int rows = 43;
    var data = new long[2][rows];
    var nulls = new boolean[2][rows];
    for (int i = 0; i < rows; i++) {
      data[0][i] = as[i % as.length];
      int b = bs[i % bs.length];
      data[1][i] = b == 0 && mode == Overflow.FAIL ? 1 : b;
      nulls[0][i] = i % 5 == 4;
      nulls[1][i] = i % 7 == 6;
    }
    return new VarkaFuzzCase(LaneType.INT, List.of(new IntDivide(kind, mode, A, B)), 2,
        new long[0], rows, nulls, data, false, VarkaMatrixRuns.BASE.withLanesOverride(0), -1, -1,
        kind + " " + mode);
  }

  /** {@code c} in history {@code h}, on the kernel of {@code emitted}, which must not skip it. */
  private static void runCompiled(VarkaFuzzCase c, VarkaVectorIR emitted, History h,
      VarkaCompiledCheck.Settings settings) {
    var result = VarkaCompiledCheck.run(c,
        name -> VarkaLoopEmitter.emit(name, List.of(emitted), 2, 0, null, null, c.options()),
        settings.withOnly(h), c.label());
    assertNull(result.runs().getFirst().skipped(), c.label() + " " + h.label);
  }

  @Test
  @DisplayName("C2 code warmed without the edges answers Integer.MIN_VALUE by -1 and nulls or "
      + "declines a zero divisor")
  public void compiledCodeMeetsTheEdges() {
    assumeTrue(VarkaKernelCompileDirective.readyForWarmup(), "this JVM cannot warm a kernel");
    var settings = VarkaCompiledCheck.Settings.fromProperties();
    try {
      for (DivKind kind : DivKind.values()) {
        for (Overflow mode : List.of(Overflow.NULL, Overflow.FAIL)) {
          // Warmed on another draw of the columns, which holds neither edge but by chance.
          var c = compiledCase(kind, mode);
          runCompiled(c, c.roots().getFirst(), History.WARM_OTHER, settings);
        }
        var c = compiledCase(kind, Overflow.FAIL);
        runCompiled(c, c.roots().getFirst(), History.QUIET_GUARD, settings);
      }
    } finally {
      VarkaTierWitness.close();
    }
  }

  @Test
  @DisplayName("the compiled check fails a kernel that answers a zero divisor FAIL must decline")
  public void compiledCheckCatchesAMissedZero() {
    assumeTrue(VarkaKernelCompileDirective.readyForWarmup(), "this JVM cannot warm a kernel");
    var c = compiledCase(DivKind.REM, Overflow.FAIL);
    var untested = new IntDivide(DivKind.REM, Overflow.WRAP, A, B);
    // The tier is not the subject, so the warm-up is cut short.
    var settings = VarkaCompiledCheck.Settings.fromProperties().withSettleMillis(1L);
    try {
      var failure = assertThrows(VarkaCompiledCheck.HistoryFailure.class,
          () -> runCompiled(c, untested, History.QUIET_GUARD, settings));
      assertTrue(failure.getMessage().contains("column 1 at 0, past its guard"),
          failure.getMessage());
    } finally {
      VarkaTierWitness.close();
    }
  }

  @Test
  @DisplayName("the reach report names the division's route and its zero-divisor guard")
  public void reachNamesTheRoute() {
    var narrow = new IntDivide(DivKind.QUOT, Overflow.NULL,
        new WidenLane(new ColumnRef(0, LaneType.SHORT), LaneType.INT),
        new WidenLane(new ColumnRef(1, LaneType.SHORT), LaneType.INT));
    var options = VarkaMatrixRuns.BASE.withLanesOverride(8).withValidityByWidth(true);
    for (IntDivide root : List.of(new IntDivide(DivKind.REM, Overflow.FAIL, A, B), narrow)) {
      var trace = new VarkaEmitTrace();
      var reach = VarkaEmitReach.attach(trace, "one division");
      try {
        VarkaLoopEmitter.emitTraced("org.apache.spark.sql.varka.execution.VarkaIntDivideReach",
            List.of(root), 2, 0, options, trace);
      } finally {
        VarkaEmitReach.detach(trace);
      }
      boolean floats = root.floatRoute();
      assertEquals(floats, reach.firstAt(VarkaEmitMechanism.DIVIDE_VALUE_FLOAT) > 0);
      assertEquals(!floats, reach.firstAt(VarkaEmitMechanism.DIVIDE_VALUE_DOUBLE) > 0);
      assertEquals(root.mode() == Overflow.FAIL,
          reach.firstAt(VarkaEmitMechanism.GUARD_DIVIDE_BY_ZERO) > 0);
    }
  }

  @Test
  @DisplayName("the quotient keeps a -1 divisor and saturates only Integer.MIN_VALUE / -1")
  public void quotientSaturatesOnce() {
    Ran ran = run(new IntDivide(DivKind.QUOT, Overflow.NULL, A, B),
        new Integer[] {Integer.MIN_VALUE, Integer.MIN_VALUE, 7, -7, Integer.MAX_VALUE},
        new Integer[] {-1, 1, -1, 2, -1}, 0);
    assertEquals(0, ran.status());
    assertEquals(List.of(Integer.MAX_VALUE, Integer.MIN_VALUE, -7, -3, -Integer.MAX_VALUE),
        List.of(ran.values()));
  }

  @Test
  @DisplayName("a WRAP remainder tests no zero, and Integer.MIN_VALUE % -1 is 0")
  public void wrapDividesWithoutTest() {
    Ran ran = run(new IntDivide(DivKind.REM, Overflow.WRAP, A, B),
        new Integer[] {Integer.MIN_VALUE, 7, -7, 5},
        new Integer[] {-1, -1, 2, 7}, 0);
    assertEquals(0, ran.status());
    assertEquals(List.of(0, 0, -1, 5), List.of(ran.values()));
  }

  @Test
  @DisplayName("an ANSI division in a kernel driven at the long lane is refused where the host's "
      + "two-lane masks fall back, and nowhere else")
  public void twoLaneHostRefusal() {
    var options = VarkaMatrixRuns.BASE;
    for (Overflow mode : List.of(Overflow.FAIL, Overflow.NULL)) {
      var div = new IntDivide(DivKind.REM, mode, A, B);
      var wide = new IntArith(IntOp.ADD, Overflow.WRAP,
          new WidenLane(div, LaneType.LONG), new ColumnRef(2, LaneType.LONG));
      boolean refused = VarkaKernelPlan.admit(List.of(wide), options, true).isPresent();
      assertEquals(mode == Overflow.FAIL, refused, mode + " in a long-driven kernel");
      assertTrue(VarkaKernelPlan.admit(List.of(wide), options, false).isEmpty(), mode + "");
      assertTrue(VarkaKernelPlan.admit(List.of(div), options, true).isEmpty(),
          mode + " in an int-driven kernel");
    }
  }

  @Test
  @DisplayName("only two narrow operands widened to the int lane take the float route")
  public void floatRouteNeedsTwoWidenedNarrowOperands() {
    var s = new WidenLane(new ColumnRef(0, LaneType.SHORT), LaneType.INT);
    var y = new WidenLane(new ColumnRef(1, LaneType.BYTE), LaneType.INT);
    assertTrue(new IntDivide(DivKind.REM, Overflow.NULL, s, y).floatRoute());
    assertFalse(new IntDivide(DivKind.REM, Overflow.NULL, s, B).floatRoute());
    assertFalse(new IntDivide(DivKind.QUOT, Overflow.NULL, A, B).floatRoute());
  }

  @Test
  @DisplayName("an int-driven kernel divides both halves of its int vectors, and a kernel driven "
      + "at the long lane the low half alone")
  public void longDrivenKernelDividesOneHalf() {
    for (DivKind kind : DivKind.values()) {
      var narrow = new IntDivide(kind, Overflow.NULL, A, B);
      var wide = new IntArith(IntOp.ADD, Overflow.WRAP,
          new WidenLane(narrow, LaneType.LONG), new ColumnRef(2, LaneType.LONG));
      for (int lanes : LANES) {
        var options = VarkaMatrixRuns.BASE.withLanesOverride(lanes);
        assertEquals(Set.of(2), doubleDivides(
            VarkaEmitterFixtures.emit(List.of(narrow), 2, 0, options).bytes()), kind + "");
        assertEquals(Set.of(1), doubleDivides(
            VarkaEmitterFixtures.emit(List.of(wide), 3, 0, options).bytes()), kind + "");
      }
    }
  }

  /** The counts of {@code DoubleVector} invocations, the divides, of the methods that have any. */
  private static Set<Integer> doubleDivides(byte[] bytes) {
    var counts = new TreeSet<Integer>();
    for (String method : VarkaEmitterTestSupport.methodNames(bytes)) {
      int n = VarkaEmitterTestSupport.invocationCount(bytes, method,
          "jdk.incubator.vector.DoubleVector");
      if (n > 0) {
        counts.add(n);
      }
    }
    return counts;
  }

  @Test
  @DisplayName("every int dividend against the corner divisors, and every divisor against the "
      + "corner dividends (opt-in: -Dvarka.sweep=true; VARKA-30)")
  public void sweepEveryInt() {
    assumeTrue("true".equals(System.getProperty("varka.sweep")),
        "the 2^32 sweeps run under -Dvarka.sweep=true");
    for (DivKind kind : DivKind.values()) {
      var emitted = VarkaEmitterFixtures.emit(
          List.of(new IntDivide(kind, Overflow.NULL, A, B)), 2, 0, VarkaMatrixRuns.BASE);
      // One kernel and one arena per chunk of 2^20 dividends, the corner column refilled.
      int chunk = 1 << 20;
      int chunks = (int) ((1L << 32) / chunk);
      long bad = IntStream.range(0, chunks).parallel().mapToLong(c -> {
        var loaded = VarkaEmitterFixtures.load(emitted);
        try (Arena arena = Arena.ofConfined()) {
          int base = (int) ((long) c * chunk + Integer.MIN_VALUE);
          Output out = VarkaEmitterFixtures.makeOutput(arena, chunk, -1);
          Col every = VarkaEmitterFixtures.makeInputData(arena, chunk, i -> false,
              i -> base + i, false);
          Col fixed = VarkaEmitterFixtures.makeInputData(arena, chunk, i -> false, i -> 0,
              false);
          long wrong = 0;
          for (int corner : CORNERS) {
            for (int i = 0; i < chunk; i++) {
              fixed.data().set(ValueLayout.JAVA_INT, i * 4L, corner);
            }
            wrong += mismatches(loaded, kind, every, fixed, out, chunk, i -> base + i,
                i -> corner);
            wrong += mismatches(loaded, kind, fixed, every, out, chunk, i -> corner,
                i -> base + i);
          }
          return wrong;
        } finally {
          loaded.loader().release();
        }
      }).sum();
      assertEquals(0, bad, kind + ": rows that differ from Spark");
    }
  }

  /** The rows of one run of a NULL kernel that differ from Spark's answer. */
  private static long mismatches(VarkaEmitterFixtures.Loaded loaded, DivKind kind, Col a, Col b,
      Output out, int n, IntUnaryOperator as, IntUnaryOperator bs) {
    int status = VarkaEmitterFixtures.runKernel2(loaded.kernel(), a, b, out, n);
    assertEquals(0, status, "a NULL division declined");
    long wrong = 0;
    for (int i = 0; i < n; i++) {
      int x = as.applyAsInt(i);
      int y = bs.applyAsInt(i);
      boolean valid = validBit(out.validity(), i);
      if (y == 0) {
        wrong += valid ? 1 : 0;
      } else if (!valid || out.data().get(ValueLayout.JAVA_INT, i * 4L) != spark(kind, x, y)) {
        wrong++;
      }
    }
    return wrong;
  }
}
