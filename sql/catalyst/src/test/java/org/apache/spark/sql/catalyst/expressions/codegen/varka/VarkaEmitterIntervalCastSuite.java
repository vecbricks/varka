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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Enumeration;
import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.DateAddYMInterval;
import org.apache.spark.sql.catalyst.expressions.DivideDTInterval;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalDays;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.InterpretedUnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.MakeYMInterval;
import org.apache.spark.sql.catalyst.expressions.Month;
import org.apache.spark.sql.catalyst.expressions.MultiplyDTInterval;
import org.apache.spark.sql.catalyst.expressions.MultiplyYMInterval;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext$;
import org.apache.spark.sql.catalyst.expressions.Subtract;
import org.apache.spark.sql.catalyst.expressions.UnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.Year;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.GenerateUnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaIntervalCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.Batch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.SparkAnswers;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.YearMonthIntervalType;

/**
 * The two interval casts with an integral type that move numbers (VARKA-332,
 * `VARKA-332.md` 10.3): {@code CAST(i AS INTERVAL YEAR)}, a checked multiply by twelve, and
 * {@code CAST(dt AS BIGINT)}, the truncating division by the end field's unit.
 *
 * <p>Both go through {@link VarkaExpressionCompiler} and the emitted class, every row held to
 * {@link VarkaSparkOracle}, Spark's own {@code Cast.eval}. Spark raises the year cast's overflow
 * in every mode, so a batch holding an overflowing count declines under LEGACY and ANSI and the
 * row engine raises, and under {@code TRY} the kernel answers null. The division cannot fail; a
 * batch declines only for the {@code 2^52} microsecond guard of the HOUR, MINUTE and SECOND ends
 * (the DAY end is exact over every long), whatever the mode, and the row engine then divides.
 *
 * <p>Beside them, forms over the same nodes (VARKA-103): {@code extract(DAY FROM dt)}, the
 * DAY end's division narrowed to an int; {@code ym * k} for an integral literal, the year
 * cast's guard for any factor; and {@code dt / k} by a divisor of a day and the decimal literal
 * products and quotients, the day division's split with a {@code HALF_UP} step, where Spark's
 * interpreted and generated code are both held to the same answers.
 *
 * <p>In its own JVM: the year cast runs at the int lane and the division at the long lane.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterIntervalCastSuite {

  private static final AtomicInteger CLASS_COUNTER = new AtomicInteger();

  /** Spark's bound on a year count: {@code Int.MaxValue / 12}, either sign. */
  private static final long MAX_YEARS = Integer.MAX_VALUE / 12;

  /** The guard of a sub-day division: {@code |v| < 2^52} microseconds. */
  private static final long GUARD = 1L << 52;

  private static final List<Enumeration.Value> MODES =
      List.of(EvalMode.LEGACY(), EvalMode.ANSI(), EvalMode.TRY());

  private static final YearMonthIntervalType YEAR_INTERVAL = new YearMonthIntervalType(
      YearMonthIntervalType.YEAR(), YearMonthIntervalType.YEAR());

  private static Expression cast(Attribute child, DataType to, Enumeration.Value mode) {
    return new Cast(child, to, Option.empty(), mode);
  }

  // -------------------------------------------------------------------------------------------
  // CAST(i AS INTERVAL YEAR)
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("the guard of INT to INTERVAL YEAR is multiplyExact's, over every int")
  void yearGuardExhausted() {
    Attribute i = VarkaSqlResolve.column("i", DataTypes.IntegerType);
    for (Enumeration.Value mode : MODES) {
      Expression e = cast(i, YEAR_INTERVAL, mode);
      CompiledVarkaProjection plan = compile(e, List.of(i)).orElseThrow(() ->
          new AssertionError(e.sql() + " declines under " + mode));
      if (!(plan.outputs().get(0) instanceof IntArith mul) || mul.op() != IntOp.MUL
          || mul.mode() != Overflow.WRAP || !(mul.left() instanceof GuardedRange guard)
          || !(mul.right() instanceof LiteralSlot slot)) {
        fail(e.sql() + " compiles to " + plan.outputs().get(0)
            + ", not a wrapping multiply of a guarded count");
        return;
      }
      assertEquals(mode == EvalMode.TRY() ? Overflow.NULL : Overflow.FAIL, guard.mode(),
          e.sql() + ": the guard's mode");
      int factor = plan.literals().get(slot.index());
      assertEquals(12, factor);
      long lo = guard.lo();
      long hi = guard.hi();
      var bad = new AtomicLong();
      var first = new AtomicLong();
      int chunks = 256;
      long span = (1L << 32) / chunks;
      IntStream.range(0, chunks).parallel().forEach(c -> {
        long from = Integer.MIN_VALUE + c * span;
        for (long v = from; v < from + span; v++) {
          boolean admitted = lo <= v && v <= hi;
          boolean overflows = v * factor != (int) (v * factor);
          if (admitted == overflows && bad.getAndIncrement() == 0) {
            first.set(v);
          }
        }
      });
      assertEquals(0, bad.get(), e.sql() + ": the guard [" + lo + ", " + hi + "] differs from "
          + "multiplyExact at " + bad.get() + " counts, first " + first.get());
    }
  }

  @Test
  @DisplayName("INT to INTERVAL YEAR answers as Spark does around the guard's ends: LEGACY and "
      + "ANSI decline a batch Spark raises on, TRY answers null")
  void yearAtTheEdges() {
    long[] inside = {0, 1, -1, 12, MAX_YEARS - 1, MAX_YEARS, -MAX_YEARS + 1, -MAX_YEARS};
    long[] past = {MAX_YEARS + 1, -MAX_YEARS - 1, Integer.MAX_VALUE, Integer.MIN_VALUE,
        Integer.MAX_VALUE - 1, Integer.MIN_VALUE + 1};
    Attribute i = VarkaSqlResolve.column("i", DataTypes.IntegerType);
    for (Enumeration.Value mode : MODES) {
      Kernel k = kernel(cast(i, YEAR_INTERVAL, mode), List.of(i));
      assertTrue(k.answers(inside), mode + " declined the counts inside the guard");
      for (long v : past) {
        long[] values = {0, 1, v, -1};
        if (mode == EvalMode.TRY()) {
          assertTrue(k.answers(values), mode + " declined a batch holding " + v);
        } else {
          assertNotEquals(0, k.status(values), mode + " answered a batch holding " + v
              + ", which Spark raises on");
        }
      }
      // A spread of counts of every bit length, with the ends of the range.
      var rnd = new Random(332);
      var spread = new ArrayList<Long>();
      for (int n = 0; n < 4000; n++) {
        int bits = 1 + rnd.nextInt(31);
        long v = rnd.nextLong() >> (64 - bits);
        spread.add(mode == EvalMode.TRY() ? v : Math.max(-MAX_YEARS, Math.min(MAX_YEARS, v)));
      }
      assertTrue(k.answers(spread.stream().mapToLong(Long::longValue).toArray()),
          mode + " declined a spread of counts");
    }
  }

  // -------------------------------------------------------------------------------------------
  // CAST(dt AS BIGINT)
  // -------------------------------------------------------------------------------------------

  /** Microseconds of one unit of an end field: DAY, HOUR, MINUTE, SECOND. */
  private static long unit(int endField) {
    return switch (endField) {
      case 0 -> DateTimeConstants.MICROS_PER_DAY;
      case 1 -> DateTimeConstants.MICROS_PER_HOUR;
      case 2 -> DateTimeConstants.MICROS_PER_MINUTE;
      default -> DateTimeConstants.MICROS_PER_SECOND;
    };
  }

  /** Values around the unit's multiples and the guard, both signs, and the long's ends. */
  private static long[] dayTimeValues(long unit) {
    var out = new ArrayList<Long>();
    for (long v : new long[] {0, 1, 2, unit - 1, unit, unit + 1, 2 * unit - 1, 2 * unit,
        3 * unit + 17, 1_234_567_890_123L, GUARD - 1, GUARD - unit, GUARD - unit - 1,
        GUARD - unit + 1}) {
      out.add(v);
      out.add(-v);
    }
    return out.stream().mapToLong(Long::longValue).toArray();
  }

  @Test
  @DisplayName("a day-time interval of each field range casts to BIGINT as Spark does in the "
      + "three modes: exact over every long for a DAY end, to 2^52 microseconds below it")
  void dayTimeToBigint() {
    var rnd = new Random(332);
    for (int start = 0; start <= 3; start++) {
      for (int end = start; end <= 3; end++) {
        var type = new DayTimeIntervalType((byte) start, (byte) end);
        Attribute dt = VarkaSqlResolve.column("dt", type);
        long unit = unit(end);
        long[] edges = dayTimeValues(unit);
        // The guard's own ends, and values of every bit length below it.
        var spread = new ArrayList<Long>();
        for (int n = 0; n < 3000; n++) {
          spread.add(rnd.nextLong() >> (12 + rnd.nextInt(52)));
        }
        long[] inside = LongStream.concat(Arrays.stream(edges),
            spread.stream().mapToLong(Long::longValue)).toArray();
        long[] wide = {Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE, Long.MAX_VALUE - 1,
            -GUARD, GUARD, GUARD + unit, -GUARD - unit, GUARD - 1, -GUARD + 1, -unit * 3 + 1};
        for (Enumeration.Value mode : MODES) {
          Kernel k = kernel(cast(dt, DataTypes.LongType, mode), List.of(dt));
          String where = type.simpleString() + " " + mode;
          assertTrue(k.answers(inside), where + " declined values inside the guard");
          if (end == 0) {
            assertTrue(k.answers(wide), where + " declined values past 2^52: the DAY end is "
                + "exact over every long");
            for (long v : new long[] {Long.MIN_VALUE, Long.MAX_VALUE, -1, 1, -unit + 1}) {
              assertTrue(k.answers(new long[] {0, v, 5}), where + " at " + v);
            }
          } else {
            for (long v : new long[] {GUARD, -GUARD, Long.MIN_VALUE, Long.MAX_VALUE,
                GUARD + 12345, -GUARD - 12345}) {
              assertNotEquals(0, k.status(new long[] {0, 1, v, -1}), where
                  + " answered a batch holding " + v + ", past the 2^52 guard");
            }
            assertTrue(k.answers(new long[] {GUARD - 1, -GUARD + 1}), where
                + " declined the guard's own ends");
          }
        }
      }
    }
  }

  @Test
  @DisplayName("a day-time interval casts to every other field range as Spark does over every "
      + "long, in the three modes: whole units of the target's end field, toward zero")
  void dayTimeToDayTime() {
    var rnd = new Random(1034);
    var types = new ArrayList<DayTimeIntervalType>();
    for (int start = 0; start <= 3; start++) {
      for (int end = start; end <= 3; end++) {
        types.add(new DayTimeIntervalType((byte) start, (byte) end));
      }
    }
    for (DayTimeIntervalType from : types) {
      Attribute dt = VarkaSqlResolve.column("dt", from);
      for (DayTimeIntervalType to : types) {
        long unit = unit(to.endField());
        long[] values = LongStream.concat(LongStream.concat(LongStream.of(namedCells()),
            LongStream.of(dayTimeValues(unit))), LongStream.concat(
            LongStream.of(aboutMultiples(unit, rnd)), LongStream.of(drawn(rnd, 1000)))).toArray();
        // The mode cannot change the answer, so one source runs under all three.
        for (Enumeration.Value mode : from.equals(DT) ? MODES : List.of(EvalMode.ANSI())) {
          assertTrue(kernel(cast(dt, to, mode), List.of(dt)).answers(values),
              from.simpleString() + " to " + to.simpleString() + " " + mode);
        }
      }
    }
  }

  @Test
  @DisplayName("an overflowing value that sits only in a NULL row never makes the kernel answer "
      + "differently from Spark, which does not evaluate the cast on a null input; the kernel "
      + "may decline such a batch, and the row engine then answers it")
  void overflowingValueInANullRowOnly() {
    Attribute i = VarkaSqlResolve.column("i", DataTypes.IntegerType);
    long[] counts = {Integer.MAX_VALUE, 3, Integer.MIN_VALUE, -4};
    boolean[] nulls = {true, false, true, false};
    for (Enumeration.Value mode : MODES) {
      assertTrue(kernel(cast(i, YEAR_INTERVAL, mode), List.of(i))
          .answersOrDeclines(counts, nulls), mode + " answered differently from Spark");
    }
    for (int end = 1; end <= 3; end++) {
      var type = new DayTimeIntervalType((byte) 0, (byte) end);
      Attribute dt = VarkaSqlResolve.column("dt", type);
      long[] values = {Long.MAX_VALUE, 7, Long.MIN_VALUE, -9};
      for (Enumeration.Value mode : MODES) {
        assertTrue(kernel(cast(dt, DataTypes.LongType, mode), List.of(dt))
            .answersOrDeclines(values, nulls), type.simpleString() + " " + mode
            + " answered differently from Spark");
      }
    }
  }

  @Test
  @DisplayName("a year-interval count in add_months' month-count position, when it fuses, "
      + "answers as Spark does inside the guard and never differently past it")
  void tryCastCountInAddMonths() {
    Attribute i = VarkaSqlResolve.column("i", DataTypes.IntegerType);
    long[] counts = {0, 1, -1, 12, MAX_YEARS, -MAX_YEARS, MAX_YEARS + 1, -MAX_YEARS - 1,
        Integer.MAX_VALUE, Integer.MIN_VALUE};
    for (Enumeration.Value mode : MODES) {
      Expression shifted = new DateAddYMInterval(new Literal(19_000, DataTypes.DateType),
          cast(i, YEAR_INTERVAL, mode), false);
      Optional<CompiledVarkaProjection> plan = compile(shifted, List.of(i));
      if (plan.isEmpty()) {
        continue;
      }
      Kernel k = new Kernel(shifted, List.of(i), plan.get());
      boolean[] none = new boolean[counts.length];
      // Counts whose month total keeps the date in Spark's range; the guard's own ends do not.
      assertTrue(k.answers(new long[] {0, 1, -1, 12, 100, -100}),
          mode + ": date + CAST(i AS INTERVAL YEAR) differs from Spark");
      if (mode == EvalMode.TRY()) {
        // The nulled count's stored value is the wrapped product, which the month-count guard may
        // decline; the row engine then answers null. What the kernel must never do is answer
        // something else.
        assertTrue(k.answersOrDeclines(counts, none),
            "TRY: date + try_cast(i AS INTERVAL YEAR) answered differently from Spark");
      } else {
        assertNotEquals(0, k.status(new long[] {0, MAX_YEARS + 1}),
            mode + " answered a batch Spark raises on");
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // extract(DAY FROM dt) and ym * k (VARKA-103 2.2, 2.3)
  // -------------------------------------------------------------------------------------------

  /** The named cells of `VARKA-103.md` 3.3 for the day extract, both signs. */
  private static final long[] DAY_CELLS = {Long.MIN_VALUE, Long.MAX_VALUE,
      DateTimeConstants.MICROS_PER_DAY, -DateTimeConstants.MICROS_PER_DAY,
      DateTimeConstants.MICROS_PER_DAY - 1, -DateTimeConstants.MICROS_PER_DAY + 1, 1, -1, 0};

  private static Kernel dayExtractKernel() {
    return dayExtractKernel(VarkaMatrixRuns.BASE);
  }

  private static Kernel dayExtractKernel(VarkaEmitOptions options) {
    Attribute dt = VarkaSqlResolve.column("dt", new DayTimeIntervalType((byte) 0, (byte) 3));
    return kernel(new ExtractANSIIntervalDays(dt), List.of(dt), options);
  }

  @Test
  @DisplayName("extract(DAY FROM dt) answers as Spark does over every long: the named cells, "
      + "the long's ends among them, and drawn values of every bit length")
  void dayExtract() {
    var rnd = new Random(103);
    long[] drawn = LongStream.generate(() -> rnd.nextLong() >> rnd.nextInt(64)).limit(4000)
        .toArray();
    Kernel k = dayExtractKernel();
    assertTrue(k.answers(DAY_CELLS), "the named cells");
    assertTrue(k.answers(drawn), "the drawn values");
  }

  @Test
  @DisplayName("the day extract built as the floor of an arithmetic-shift magnitude fails the "
      + "cell at Long.MIN_VALUE")
  void dayByMagnitudeFails() {
    // Compiled under the fault's own options, never through the class cache, so no faulty class
    // outlives the test (VARKA-548).
    var faulty = VarkaMatrixRuns.BASE
        .withIntervalFault(VarkaEmitOptions.IntervalFault.DAY_BY_MAGNITUDE);
    Kernel k = dayExtractKernel(faulty);
    assertTrue(k.answers(new long[] {Long.MIN_VALUE + 1, -1, 0, Long.MAX_VALUE}),
        "the fault is wrong only at Long.MIN_VALUE");
    // A failed comparison with Spark throws, naming the row (VarkaKernelChecks).
    var failure = assertThrows(IllegalStateException.class,
        () -> k.answers(new long[] {Long.MIN_VALUE}), "the planted fault passes at MIN");
    assertTrue(failure.getMessage().contains("disagree"), failure.getMessage());
  }

  @Test
  @DisplayName("ym * k for an integral literal answers as Spark does at the guard's ends and "
      + "declines one past each, for an int, a bigint past the int and the int's least")
  void yearMonthTimesLiteral() {
    Attribute ym = VarkaSqlResolve.column("ym", new YearMonthIntervalType(
        YearMonthIntervalType.YEAR(), YearMonthIntervalType.MONTH()));
    for (long k : new long[] {2, -2, 3, Integer.MIN_VALUE, 1L << 31, (1L << 32) + 3}) {
      Literal factor = k == (int) k ? new Literal((int) k, DataTypes.IntegerType)
          : new Literal(k, DataTypes.LongType);
      Kernel kernel = kernel(new MultiplyYMInterval(ym, factor, false), List.of(ym));
      long[] b = VarkaIntervalCompiler.yearMonthProductBounds(k);
      assertTrue(kernel.answers(new long[] {b[0], b[1], 0}), "k = " + k);
      for (long past : new long[] {b[0] - 1, b[1] + 1}) {
        if (past >= Integer.MIN_VALUE && past <= Integer.MAX_VALUE) {
          assertNotEquals(0, kernel.status(new long[] {0, past}),
              "k = " + k + " answered " + past + ", whose product leaves the int");
        }
      }
      // try_multiply nulls those lanes and answers the batch.
      Kernel nulling = kernel(new MultiplyYMInterval(ym, factor, true), List.of(ym));
      long[] ends = LongStream.of(b[0] - 1, b[0], 0, b[1], b[1] + 1)
          .filter(x -> x >= Integer.MIN_VALUE && x <= Integer.MAX_VALUE).toArray();
      assertTrue(nulling.answers(ends), "try_multiply, k = " + k);
    }
  }

  @Test
  @DisplayName("ym * (2^32 + 3) over a bounded operand keeps the guard, though its low bits are 3")
  void factorWithSmallLowBitsKeepsTheGuard() {
    Attribute d = VarkaSqlResolve.column("d", DataTypes.DateType);
    var ym = new MakeYMInterval(new Year(d), new Month(d));
    long k = (1L << 32) + 3;
    Kernel kernel = kernel(new MultiplyYMInterval(ym, new Literal(k, DataTypes.LongType), false),
        List.of(d));
    assertNotEquals(0, kernel.status(new long[] {0}), "1970-01 is 23641 months, which times "
        + k + " leaves the int");
  }

  @Test
  @DisplayName("a checked subtract over ym * 2^31 declines where the difference leaves the int")
  void checkedParentOfTheLargestYearMonthFactor() {
    Attribute ym = VarkaSqlResolve.column("ym", new YearMonthIntervalType(
        YearMonthIntervalType.YEAR(), YearMonthIntervalType.MONTH()));
    // At -1 the product is Integer.MIN_VALUE, and a month less leaves the int, which Spark
    // raises on, so the batch declines.
    Kernel less = kernel(new Subtract(new MultiplyYMInterval(ym, new Literal(1L << 31,
        DataTypes.LongType), false), new Literal(1, ym.dataType()),
        NumericEvalContext$.MODULE$.apply(EvalMode.ANSI(), false)), List.of(ym));
    assertTrue(less.answers(new long[] {0}), "0 * 2^31 - 1 month");
    assertNotEquals(0, less.status(new long[] {0, -1}), "-1 * 2^31 - 1 month leaves the int");
  }

  // -------------------------------------------------------------------------------------------
  // dt / k by a divisor of a day, and the decimal literal forms (VARKA-103 2.4)
  // -------------------------------------------------------------------------------------------

  private static final long DAY = DateTimeConstants.MICROS_PER_DAY;

  private static final DayTimeIntervalType DT = new DayTimeIntervalType((byte) 0, (byte) 3);

  /**
   * The cells every quotient and product runs on: the long's ends and one in, the day and one
   * either side of it, both signs, the ties of 3.3 ({@code +-5 / 2}, {@code +-1}, {@code +-3}),
   * {@code 2^53} and its neighbours, and the double factor's long edges ({@code MAX - 511},
   * {@code MAX - 512}).
   */
  private static long[] namedCells() {
    var out = new ArrayList<Long>();
    for (long v : new long[] {0, 1, 3, 5, 7, DAY - 1, DAY, DAY + 1, (1L << 53) - 1, 1L << 53,
        (1L << 53) + 1, Long.MAX_VALUE - 512, Long.MAX_VALUE - 511, Long.MAX_VALUE - 1,
        Long.MAX_VALUE}) {
      out.add(v);
      out.add(-v);
    }
    out.add(Long.MIN_VALUE);
    return out.stream().mapToLong(Long::longValue).toArray();
  }

  /** Values about the multiples of {@code m}: each tie {@code j * m + m / 2}, one either side. */
  private static long[] aboutMultiples(long m, Random rnd) {
    var out = new ArrayList<Long>();
    for (int i = 0; i < 200; i++) {
      // At most 2^62 in magnitude, so a multiple plus less than m stays a long.
      long base = (rnd.nextLong() >> (1 + rnd.nextInt(63))) / m * m;
      for (long off : new long[] {0, m / 2 - 1, m / 2, m / 2 + 1, m - 1}) {
        out.add(base + off);
        out.add(-(base + off));
      }
    }
    return out.stream().mapToLong(Long::longValue).toArray();
  }

  private static long[] drawn(Random rnd, int n) {
    return LongStream.generate(() -> rnd.nextLong() >> rnd.nextInt(64)).limit(n).toArray();
  }

  private static Literal decimal(String v) {
    var bd = new BigDecimal(v);
    return new Literal(Decimal.apply(bd),
        DataTypes.createDecimalType(Math.max(bd.precision(), bd.scale()), bd.scale()));
  }

  /**
   * Spark's generated and interpreted projections of {@code form} over one day-time input
   * agree on every value: the same long, or the same error class and message. The kernel is
   * held to the interpreted {@code eval}, so this holds the generated code, which a whole-stage
   * query runs, to the same answers.
   */
  private static void sparkPathsAgree(Function<Expression, Expression> form, long[] values) {
    Expression bound = form.apply(new BoundReference(0, DT, true));
    scala.collection.immutable.Seq<Expression> exprs =
        CollectionConverters.asScala(List.of(bound)).toSeq();
    UnsafeProjection generated = GenerateUnsafeProjection.generate(exprs, false);
    UnsafeProjection interpreted = InterpretedUnsafeProjection.createProjection(exprs);
    for (long v : values) {
      InternalRow row = new GenericInternalRow(new Object[] {v});
      assertEquals(evaluated(interpreted, row), evaluated(generated, row),
          bound.sql() + " at " + v);
    }
  }

  private static String evaluated(UnsafeProjection p, InternalRow row) {
    try {
      return Long.toString(p.apply(row).getLong(0));
    } catch (RuntimeException e) {
      if (e instanceof ArithmeticException || e instanceof org.apache.spark.SparkThrowable) {
        return e.getClass().getName() + ": " + e.getMessage();
      }
      throw e;
    }
  }

  @Test
  @DisplayName("dt / k by a divisor of a day answers as Spark does over every long: the ties, "
      + "the long's ends, values about the multiples of k and drawn values, both signs")
  void dayTimeByDivisorOfADay() {
    var rnd = new Random(1032);
    Attribute dt = VarkaSqlResolve.column("dt", DT);
    for (long k : new long[] {2, -2, 3, 5, 24, -24, 1000, 8192, DAY, -DAY}) {
      Literal divisor = k == (int) k && k != 3 ? new Literal((int) k, DataTypes.IntegerType)
          : new Literal(k, DataTypes.LongType);
      Function<Expression, Expression> form = x -> new DivideDTInterval(x, divisor, false);
      Kernel kernel = kernel(form.apply(dt), List.of(dt));
      long[] values = LongStream.concat(LongStream.concat(LongStream.of(namedCells()),
          LongStream.of(aboutMultiples(Math.abs(k), rnd))), LongStream.of(drawn(rnd, 2000)))
          .toArray();
      assertTrue(kernel.answers(values), "dt / " + k);
      sparkPathsAgree(form, values);
    }
  }

  @Test
  @DisplayName("the day split with the non-negative bias for a negative value too fails the "
      + "negative tie of dt / 2")
  void halfUpBiasUnsignedFails() {
    // Compiled and emitted under the fault's own options, never through the class cache.
    var faulty = VarkaMatrixRuns.BASE
        .withIntervalFault(VarkaEmitOptions.IntervalFault.HALF_UP_BIAS_UNSIGNED);
    Attribute dt = VarkaSqlResolve.column("dt", DT);
    Kernel k = kernel(new DivideDTInterval(dt, new Literal(2, DataTypes.IntegerType), false),
        List.of(dt), faulty);
    assertTrue(k.answers(new long[] {0, 3, -2, -4, 5, Long.MAX_VALUE}),
        "the fault is wrong only at a negative tie");
    // A failed comparison with Spark throws, naming the row (VarkaKernelChecks).
    var failure = assertThrows(IllegalStateException.class,
        () -> k.answers(new long[] {-3}), "the planted fault passes at -3 / 2");
    assertTrue(failure.getMessage().contains("disagree"), failure.getMessage());
  }

  @Test
  @DisplayName("dt times or divided by a decimal literal answers as Spark's Decimal arithmetic "
      + "wherever its guard admits, and declines where the product by the reduced numerator "
      + "leaves the long")
  void dayTimeByDecimalLiteral() {
    var rnd = new Random(1033);
    Attribute dt = VarkaSqlResolve.column("dt", DT);
    String[][] cases = {{"0.5", "*"}, {"-0.5", "*"}, {"1.5", "*"}, {"-1.5", "*"}, {"0.70", "*"},
        {"1.0", "*"}, {"-1.0", "*"}, {"2.0", "*"}, {"0.0", "*"}, {"2.0", "/"}, {"1.5", "/"},
        {"-1.5", "/"}, {"24.0", "/"}, {"2.5", "/"}, {"1.00", "/"}, {"-1.0", "/"}, {"0.5", "/"},
        {"-0.5", "/"}, {"-0.4", "/"}, {"0.3", "/"}};
    long[] values = LongStream.concat(LongStream.of(namedCells()), LongStream.of(drawn(rnd,
        2000))).toArray();
    for (String[] c : cases) {
      Literal lit = decimal(c[0]);
      boolean product = c[1].equals("*");
      Function<Expression, Expression> form = x -> product ? new MultiplyDTInterval(x, lit, false)
          : new DivideDTInterval(x, lit, false);
      Kernel kernel = kernel(form.apply(dt), List.of(dt));
      BigInteger u = new BigDecimal(c[0]).unscaledValue();
      BigInteger p = BigInteger.TEN.pow(new BigDecimal(c[0]).scale());
      long[] f = VarkaIntervalCompiler.dayTimeFraction(product ? u : p.multiply(
          BigInteger.valueOf(u.signum())), product ? p : u.abs());
      long n = f[1] == 1 ? f[0] : Math.abs(f[0]);
      long[] b = n == 0 || n == 1 ? new long[] {Long.MIN_VALUE, Long.MAX_VALUE}
          : VarkaIntervalCompiler.dayTimeProductBounds(n);
      long[] inside = LongStream.of(values).filter(v -> b[0] <= v && v <= b[1]).toArray();
      assertTrue(kernel.answers(inside), "dt " + c[1] + " " + c[0]);
      for (long v : LongStream.of(values).filter(v -> v < b[0] || v > b[1]).limit(40)
          .toArray()) {
        assertNotEquals(0, kernel.status(new long[] {0, v}),
            "dt " + c[1] + " " + c[0] + " answered " + v + ", outside its guard");
      }
      sparkPathsAgree(form, values);
    }
  }

  // -------------------------------------------------------------------------------------------
  // Running a kernel
  // -------------------------------------------------------------------------------------------

  private static Optional<CompiledVarkaProjection> compile(Expression e, List<Attribute> cols) {
    return compile(e, cols, VarkaMatrixRuns.BASE);
  }

  private static Optional<CompiledVarkaProjection> compile(Expression e, List<Attribute> cols,
      VarkaEmitOptions options) {
    return VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq(),
        CollectionConverters.asScala(cols).toSeq(), options);
  }

  private static Kernel kernel(Expression e, List<Attribute> cols) {
    return kernel(e, cols, VarkaMatrixRuns.BASE);
  }

  private static Kernel kernel(Expression e, List<Attribute> cols, VarkaEmitOptions options) {
    return new Kernel(e, cols, compile(e, cols, options).orElseThrow(() ->
        new AssertionError(e.sql() + " declines")), options);
  }

  /** One compiled cast, emitted, with Spark's evaluation of it for the answers. */
  private static final class Kernel {
    final Expression expr;
    final CompiledVarkaProjection plan;
    final String className;
    final byte[] bytes;
    final VarkaSparkOracle oracle;
    final boolean longLane;

    Kernel(Expression expr, List<Attribute> cols, CompiledVarkaProjection plan) {
      this(expr, cols, plan, VarkaMatrixRuns.BASE);
    }

    /**
     * Emitted under the options the plan was compiled with, so a fault the emitter reads reaches
     * the emitter as well as the compiler.
     */
    Kernel(Expression expr, List<Attribute> cols, CompiledVarkaProjection plan,
        VarkaEmitOptions options) {
      this.expr = expr;
      this.plan = plan;
      this.className = "org.apache.spark.sql.varka.execution.VarkaIntervalCast"
          + CLASS_COUNTER.incrementAndGet();
      this.bytes = VarkaLoopEmitter.emit(className, plan.outputs(), plan.inputOrdinals().size(),
          plan.numLiterals(), null, null, options);
      this.oracle = new VarkaSparkOracle(CollectionConverters.asScala(List.of(expr)).toSeq(),
          CollectionConverters.asScala(List.of(cols.get(plan.inputOrdinals().get(0)))).toSeq());
      this.longLane = plan.lane(options).bits() == Long.SIZE;
    }

    /** Each value once valid and once null, so both bodies and a null lane run. */
    private LongBatch batch(long[] values) {
      int n = values.length * 2;
      var data = new long[1][n];
      var nulls = new boolean[1][n];
      for (int i = 0; i < n; i++) {
        data[0][i] = values[i / 2];
        nulls[0][i] = i % 2 == 1;
      }
      return new LongBatch(n, nulls, data, false);
    }

    private Batch intBatch(long[] values) {
      LongBatch b = batch(values);
      var data = new int[1][b.length()];
      for (int i = 0; i < b.length(); i++) {
        data[0][i] = (int) b.data()[0][i];
      }
      return new Batch(b.length(), b.nulls(), data, false);
    }

    private long[] longLits() {
      return plan.longLiterals().stream().mapToLong(Long::longValue).toArray();
    }

    private int[] intLits() {
      return plan.literals().stream().mapToInt(Integer::intValue).toArray();
    }

    /**
     * The kernel's status over rows whose {@code nulls} are given: non-zero when it declines the
     * batch.
     */
    int statusWithNulls(long[] values, boolean[] nulls) {
      String ctx = className + " " + expr.sql();
      int n = values.length;
      var nullMask = new boolean[][] {nulls};
      if (longLane) {
        return VarkaKernelChecks.runAndCompareLongStatus(ctx, className, bytes, plan.outputs(), 1,
            longLits(), new LongBatch(n, nullMask, new long[][] {values}, false), true);
      }
      var ints = new int[1][n];
      for (int i = 0; i < n; i++) {
        ints[0][i] = (int) values[i];
      }
      return VarkaKernelChecks.runAndCompareStatus(ctx, className, bytes, plan.outputs(), 1,
          intLits(), new Batch(n, nullMask, ints, false), true);
    }

    /**
     * Whether the kernel either declines the batch, which leaves the answer to the row engine, or
     * answers it as Spark does. Never an answer that differs from Spark's.
     */
    boolean answersOrDeclines(long[] values, boolean[] nulls) {
      return statusWithNulls(values, nulls) != 0 || answersWithNulls(values, nulls);
    }

    /** Whether the kernel answers rows whose {@code nulls} are given, each compared with Spark. */
    boolean answersWithNulls(long[] values, boolean[] nulls) {
      String ctx = className + " " + expr.sql();
      int n = values.length;
      var data = new long[][] {values};
      var nullMask = new boolean[][] {nulls};
      if (longLane) {
        return VarkaKernelChecks.runAndCompareLong(ctx, className, bytes, plan.outputs(), 1,
            longLits(), intLits(), new LongBatch(n, nullMask, data, false), false,
            sparkAnswers(oracle));
      }
      var ints = new int[1][n];
      for (int i = 0; i < n; i++) {
        ints[0][i] = (int) values[i];
      }
      return VarkaKernelChecks.runAndCompare(ctx, className, bytes, plan.outputs(), 1,
          intLits(), new Batch(n, nullMask, ints, false), false, sparkAnswers(oracle));
    }

    /** Whether the kernel answers {@code values}, every row compared with Spark. */
    boolean answers(long[] values) {
      String ctx = className + " " + expr.sql();
      return longLane
          ? VarkaKernelChecks.runAndCompareLong(ctx, className, bytes, plan.outputs(), 1,
              longLits(), intLits(), batch(values), false, sparkAnswers(oracle))
          : VarkaKernelChecks.runAndCompare(ctx, className, bytes, plan.outputs(), 1,
              intLits(), intBatch(values), false, sparkAnswers(oracle));
    }

    /** The kernel's status over {@code values}: non-zero when it declines the batch. */
    int status(long[] values) {
      String ctx = className + " " + expr.sql();
      return longLane
          ? VarkaKernelChecks.runAndCompareLongStatus(ctx, className, bytes, plan.outputs(), 1,
              longLits(), batch(values), true)
          : VarkaKernelChecks.runAndCompareStatus(ctx, className, bytes, plan.outputs(), 1,
              intLits(), intBatch(values), true);
    }
  }

  private static SparkAnswers sparkAnswers(VarkaSparkOracle oracle) {
    return new SparkAnswers() {
      @Override
      public VarkaKernelChecks.Answer answer(int output, long[] values, boolean[] isNull) {
        var row = new ArrayList<Option<Object>>();
        for (int c = 0; c < values.length; c++) {
          row.add(isNull[c] ? Option.empty() : Option.apply((Object) values[c]));
        }
        VarkaSparkOracle.Answer a = oracle.answer(output,
            CollectionConverters.asScala(row).toList());
        if (a instanceof VarkaSparkOracle.Value v) {
          return new VarkaKernelChecks.Answer.Value(v.v());
        } else if (a instanceof VarkaSparkOracle.Raised r) {
          return new VarkaKernelChecks.Answer.Raised(r.e());
        }
        return new VarkaKernelChecks.Answer.Null();
      }

      @Override
      public String sql(int output) {
        return oracle.sql(output);
      }
    };
  }
}
