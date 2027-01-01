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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;
import java.util.stream.IntStream;

import scala.jdk.javaapi.CollectionConverters;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.SparkArithmeticException;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.Multiply;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext;
import org.apache.spark.sql.catalyst.expressions.Pmod;
import org.apache.spark.sql.catalyst.expressions.Remainder;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.CheckedIntMultiply;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Col;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Output;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.util.MathUtils;
import org.apache.spark.sql.types.DataTypes;

/**
 * Spark's int {@code *} with its overflow check, and {@code %} and {@code pmod} by a literal power
 * of two, each compiled from Spark's expression and run over the kernel's buffers
 * ({@code VARKA-95.md} 3).
 *
 * <p>The checked product is held to a property across its modes, under both forms of
 * {@link CheckedIntMultiply}: over two non-null factors {@code try_multiply} is null exactly where
 * the ANSI kernel declines its batch, and that is exactly where Spark's ANSI {@code *} raises.
 *
 * <p>Two sweeps of every int run under {@code -Dvarka.sweep=true}: the checked product by a list
 * of factors, and the remainders by every power of two of either sign. A build runs the remainders
 * over {@link VarkaEmitterIntDivideSuite#CORNERS}. {@link VarkaEmitterIntDivideSuite} sweeps the
 * remainder by a divisor column, which is another kernel.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaIntArithmeticSweepSuite {

  private static final Attribute X = VarkaSqlResolve.column("x", DataTypes.IntegerType);
  private static final Attribute Y = VarkaSqlResolve.column("y", DataTypes.IntegerType);

  /** The rows of one batch of a sweep, and the batches that hold every int. */
  private static final int CHUNK = 1 << 16;
  private static final int CHUNKS = 1 << 16;

  /**
   * The factors every int is multiplied by: the identities, small ones of both signs, either side
   * of the square root of {@code 2^31} and of the half word, and the ends of the int.
   */
  private static final int[] FACTORS = {0, 1, -1, 3, -3, 1000, 46341, -46341, 65536, -65537,
      Integer.MAX_VALUE, Integer.MIN_VALUE};

  /** A compiled expression's loaded kernel, with what its {@code run} takes beside the columns. */
  private record Kernel(String name, VarkaEmitterFixtures.Loaded loaded, int[] ints, long[] longs,
      boolean longLane) implements AutoCloseable {

    /** Compiles {@code e}, which reads {@code columns} in their order, and loads its kernel. */
    static Kernel of(String name, Expression e, List<Attribute> columns,
        VarkaEmitOptions options) {
      var cols = CollectionConverters.asScala(columns).toSeq();
      var entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq();
      CompiledVarkaProjection plan = VarkaExpressionCompiler.compile(entry, cols, options)
          .orElseThrow(() -> new AssertionError(name + " does not compile"));
      var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(plan.outputs(),
          columns.size(), plan.numLiterals(), options));
      return new Kernel(name, loaded,
          plan.literals().stream().mapToInt(Integer::intValue).toArray(),
          plan.longLiterals().stream().mapToLong(Long::longValue).toArray(),
          plan.lane(options) == LaneType.LONG);
    }

    /**
     * Runs the kernel over {@code n} rows of {@code in} and returns the batch's status. What an
     * earlier run left in {@code out} is overwritten first, so that a row this one does not store
     * shows.
     */
    int run(List<Col> in, Output out, int n) {
      out.data().fill((byte) 0xA5);
      out.validity().fill((byte) -1);
      var data = in.stream().mapToLong(c -> c.data().address()).toArray();
      var validity = in.stream().mapToLong(c -> c.validityAddress(n)).toArray();
      var nulls = in.stream().mapToInt(Col::nullCount).toArray();
      var dst = new long[] {out.data().address()};
      var dstValidity = new long[] {out.validity().address()};
      VarkaFusedKernel kernel = loaded.kernel();
      long scratch = VarkaEmitterTestSupport.scratch(kernel, n);
      // A kernel driven at the long lane takes the long literals too, whatever its output is.
      return longLane
          ? kernel.run(data, validity, nulls, dst, dstValidity, ints, longs, n, scratch)
          : kernel.run(data, validity, nulls, dst, dstValidity, ints, n, scratch);
    }

    @Override
    public void close() {
      loaded.loader().release();
    }
  }

  private static NumericEvalContext context(scala.Enumeration.Value mode) {
    return NumericEvalContext.apply(mode, false);
  }

  /** {@code x * y} in {@code mode} under {@code form}, its overflow check on. */
  private static Kernel product(CheckedIntMultiply form, scala.Enumeration.Value mode) {
    return Kernel.of("x * y, " + form + ", " + mode, new Multiply(X, Y, context(mode)),
        List.of(X, Y),
        VarkaMatrixRuns.BASE.withCheckIntOverflow(true).withCheckedIntMultiply(form));
  }

  private static boolean fits(int x, int y) {
    long exact = (long) x * y;
    return exact == (int) exact;
  }

  private static boolean isValid(Output out, int i) {
    return (out.validity().get(ValueLayout.JAVA_BYTE, i / 8L) & (1 << (i % 8))) != 0;
  }

  private static int value(Output out, int i) {
    return out.data().get(ValueLayout.JAVA_INT, i * 4L);
  }

  /** The rows of {@code out} that are not {@code want}, or not null where {@code valid} fails. */
  private static long wrong(Output out, int n, IntPredicate valid, IntUnaryOperator want) {
    long count = 0;
    for (int i = 0; i < n; i++) {
      boolean live = valid.test(i);
      if (live != isValid(out, i) || (live && value(out, i) != want.applyAsInt(i))) {
        count++;
      }
    }
    return count;
  }

  /** Every pair of the factors, then seeded pairs of every magnitude, then some with a null. */
  private static List<Integer[]> pairs() {
    var rows = new ArrayList<Integer[]>();
    for (int x : FACTORS) {
      for (int y : FACTORS) {
        rows.add(new Integer[] {x, y});
      }
    }
    var random = new SplittableRandom(352);
    for (int i = 0; i < 4000; i++) {
      rows.add(new Integer[] {random.nextInt() >> random.nextInt(32),
          random.nextInt() >> random.nextInt(32)});
    }
    for (int x : FACTORS) {
      rows.add(new Integer[] {x, null});
      rows.add(new Integer[] {null, x});
    }
    return rows;
  }

  /** Column {@code c} of {@code rows}, an extreme of the int under each null. */
  private static Col column(Arena arena, List<Integer[]> rows, int c) {
    return VarkaEmitterFixtures.makeInputData(arena, rows.size(), i -> rows.get(i)[c] == null,
        i -> rows.get(i)[c] == null ? 0 : rows.get(i)[c], true);
  }

  @Test
  @DisplayName("over two non-null ints try_multiply is null exactly where ANSI raises: Spark's "
      + "own, and the kernels of both forms")
  public void tryIsNullExactlyWhereAnsiRaises() {
    var cols = CollectionConverters.asScala(List.of(X, Y)).toSeq();
    Expression ansi = VarkaSqlResolve.bind(new Multiply(X, Y, context(EvalMode.ANSI())), cols);
    Expression lenient = VarkaSqlResolve.bind(new Multiply(X, Y, context(EvalMode.TRY())), cols);
    List<Integer[]> rows = pairs();
    int n = rows.size();
    var raises = new boolean[n];
    var answers = new Object[n];
    int raising = 0;
    for (int i = 0; i < n; i++) {
      var row = new GenericInternalRow(new Object[] {rows.get(i)[0], rows.get(i)[1]});
      answers[i] = lenient.eval(row);
      try {
        assertEquals(answers[i], ansi.eval(row), where(rows.get(i)));
      } catch (SparkArithmeticException e) {
        raises[i] = true;
        raising++;
      }
      boolean noNull = rows.get(i)[0] != null && rows.get(i)[1] != null;
      assertEquals(raises[i], noNull && answers[i] == null, where(rows.get(i)));
    }
    assertTrue(raising > n / 10 && raising < n - n / 10, raising + " of " + n + " rows raise");

    // The row under test moves through the lanes of the loop and its tail, among products of 1.
    int batch = 33;
    for (CheckedIntMultiply form : CheckedIntMultiply.values()) {
      try (Kernel nulling = product(form, EvalMode.TRY());
          Kernel failing = product(form, EvalMode.ANSI())) {
        try (Arena arena = Arena.ofConfined()) {
          Output out = VarkaEmitterFixtures.makeOutput(arena, n, -1);
          assertEquals(0, nulling.run(List.of(column(arena, rows, 0), column(arena, rows, 1)),
              out, n), nulling.name());
          for (int i = 0; i < n; i++) {
            assertEquals(answers[i], isValid(out, i) ? (Object) value(out, i) : null,
                nulling.name() + ": " + where(rows.get(i)));
          }
        }
        for (int i = 0; i < n; i++) {
          var one = new ArrayList<Integer[]>();
          for (int k = 0; k < batch; k++) {
            one.add(k == i % batch ? rows.get(i) : new Integer[] {1, 1});
          }
          try (Arena arena = Arena.ofConfined()) {
            int status = failing.run(List.of(column(arena, one, 0), column(arena, one, 1)),
                VarkaEmitterFixtures.makeOutput(arena, batch, -1), batch);
            assertEquals(raises[i], status != 0,
                failing.name() + ": " + where(rows.get(i)) + ", status " + status);
          }
        }
      }
    }
  }

  private static String where(Integer[] row) {
    return row[0] + " * " + row[1];
  }

  @Test
  @DisplayName("every int by each factor: both forms of the checked product null the row, or "
      + "decline the batch, exactly where the product is no int "
      + "(opt-in: -Dvarka.sweep=true; VARKA-95)")
  public void sweepEveryIntByEachFactor() {
    assumeTrue("true".equals(System.getProperty("varka.sweep")),
        "the 2^32 sweeps run under -Dvarka.sweep=true");
    for (CheckedIntMultiply form : CheckedIntMultiply.values()) {
      try (Kernel nulling = product(form, EvalMode.TRY());
          Kernel failing = product(form, EvalMode.ANSI())) {
        long bad = IntStream.range(0, CHUNKS).parallel().mapToLong(c -> {
          int base = Integer.MIN_VALUE + c * CHUNK;
          try (Arena arena = Arena.ofConfined()) {
            Col every = VarkaEmitterFixtures.makeInputData(arena, CHUNK, i -> false,
                i -> base + i, false);
            Output out = VarkaEmitterFixtures.makeOutput(arena, CHUNK, -1);
            long count = 0;
            for (int y : FACTORS) {
              Col factor = VarkaEmitterFixtures.makeInputData(arena, CHUNK, i -> false, i -> y,
                  false);
              IntPredicate fits = i -> fits(base + i, y);
              IntUnaryOperator exact = i -> (base + i) * y;
              int status = nulling.run(List.of(every, factor), out, CHUNK);
              count += status == 0 ? wrong(out, CHUNK, fits, exact) : CHUNK;
              boolean all = IntStream.range(0, CHUNK).allMatch(fits);
              status = failing.run(List.of(every, factor), out, CHUNK);
              if (all != (status == 0)) {
                count += CHUNK;
              } else if (all) {
                count += wrong(out, CHUNK, fits, exact);
              }
            }
            return count;
          }
        }).sum();
        assertEquals(0, bad, form + ": rows that differ from the exact product");
      }
    }
  }

  /** {@code x % c} and {@code pmod(x, c)}, each with the answer Spark defines. */
  private record ByLiteral(Kernel kernel, IntUnaryOperator answer) {}

  /** {@code %} and {@code pmod} by each power of two of either sign but 1 and -1. */
  private static List<ByLiteral> byPowersOfTwo() {
    var out = new ArrayList<ByLiteral>();
    for (int j = 1; j <= 31; j++) {
      // At 31 the shift is Integer.MIN_VALUE, whose negation is itself.
      int p = 1 << j;
      for (int c : j == 31 ? new int[] {p} : new int[] {p, -p}) {
        Expression divisor = Literal.create(c, DataTypes.IntegerType);
        NumericEvalContext legacy = context(EvalMode.LEGACY());
        out.add(new ByLiteral(Kernel.of("x % " + c, new Remainder(X, divisor, legacy),
            List.of(X), VarkaMatrixRuns.BASE), x -> x % c));
        out.add(new ByLiteral(Kernel.of("pmod(x, " + c + ")", new Pmod(X, divisor, legacy),
            List.of(X), VarkaMatrixRuns.BASE), x -> MathUtils.pmod(x, c)));
      }
    }
    return out;
  }

  /** The rows of each of {@code forms} over {@code values} that are not its answer. */
  private static long wrongRemainders(List<ByLiteral> forms, int n, IntUnaryOperator values) {
    try (Arena arena = Arena.ofConfined()) {
      Col in = VarkaEmitterFixtures.makeInputData(arena, n, i -> false, values, false);
      Output out = VarkaEmitterFixtures.makeOutput(arena, n, -1);
      long count = 0;
      for (ByLiteral form : forms) {
        int status = form.kernel().run(List.of(in), out, n);
        long bad = status == 0
            ? wrong(out, n, i -> true, i -> form.answer().applyAsInt(values.applyAsInt(i))) : n;
        if (bad > 0) {
          System.out.println(form.kernel().name() + ": " + bad + " rows of the " + n + " from "
              + values.applyAsInt(0) + " differ, status " + status);
        }
        count += bad;
      }
      return count;
    }
  }

  @Test
  @DisplayName("% and pmod by every literal power of two, of either sign, answer Java's remainder "
      + "and MathUtils.pmod at every corner")
  public void powersOfTwoAtTheCorners() {
    int[] corners = VarkaEmitterIntDivideSuite.CORNERS;
    List<ByLiteral> forms = byPowersOfTwo();
    try {
      assertEquals(0, wrongRemainders(forms, corners.length, i -> corners[i]));
    } finally {
      forms.forEach(f -> f.kernel().close());
    }
  }

  @Test
  @DisplayName("every int by every literal power of two, of either sign: % and pmod answer as "
      + "Spark does (opt-in: -Dvarka.sweep=true; VARKA-95)")
  public void sweepEveryIntByPowersOfTwo() {
    assumeTrue("true".equals(System.getProperty("varka.sweep")),
        "the 2^32 sweeps run under -Dvarka.sweep=true");
    List<ByLiteral> forms = byPowersOfTwo();
    try {
      assertEquals(0, IntStream.range(0, CHUNKS).parallel().mapToLong(c -> {
        int base = Integer.MIN_VALUE + c * CHUNK;
        return wrongRemainders(forms, CHUNK, i -> base + i);
      }).sum());
    } finally {
      forms.forEach(f -> f.kernel().close());
    }
  }
}
