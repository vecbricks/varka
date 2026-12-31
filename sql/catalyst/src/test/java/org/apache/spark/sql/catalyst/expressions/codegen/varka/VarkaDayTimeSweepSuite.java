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

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.LongStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.SparkThrowable;
import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.DivideDTInterval;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalDays;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.IntegralDivide;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.MakeDTInterval;
import org.apache.spark.sql.catalyst.expressions.MultiplyDTInterval;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaIntervalCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.IntervalFault;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;

/**
 * The day-time interval's products, quotients, day extract and {@code make_dt_interval}
 * ({@code VARKA-103.md} 3.4) against Spark's own expressions, over drawn longs: 2^28 rows a form
 * in the weekly sweeps ({@code -Dvarka.sweep=true}), and 2^15 in a Build.
 *
 * <p>A form's draw stays among the rows its kernel must answer, half of it beside the halves where
 * a quotient's rounding turns. Every combination of a form's edges, the ends of the long among
 * them, runs besides alone and in a longer batch, in its loop and in its tail: the kernel must
 * decline a row Spark raises on, and answer or decline the others. The faults planted in these
 * lowerings must each fail the Build's part.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaDayTimeSweepSuite {

  /** The rows of a form and of one of its batches, whose last vector is a short one. */
  private static final long ROWS = Boolean.getBoolean("varka.sweep") ? 1L << 28 : 1L << 15;
  private static final int BATCH = (1 << 13) - 3;

  private static final long MAX = Long.MAX_VALUE;
  private static final long MIN = Long.MIN_VALUE;
  private static final long DAY = DateTimeConstants.MICROS_PER_DAY;

  /** {@code make_dt_interval}'s most days, and the microseconds the long has left past them. */
  private static final long MOST_DAYS = MAX / DAY;
  private static final long ROOM = MAX % DAY;

  private static final DataType DT = new DayTimeIntervalType((byte) 0, (byte) 3);

  /**
   * The long conversions' level, at which every form compiles; the answers do not depend on it.
   * The overflow check is on under every configuration, since {@code make_dt_interval}'s sums wrap
   * without it.
   */
  private static final VarkaEmitOptions OPTIONS = VarkaMatrixRuns.BASE
      .withUseAVX(VarkaEmitOptions.AVX512_LEVEL).withCheckIntOverflow(true);

  /** The batch an edge row sits in: two groups of 64 rows, a loop at any width, and three more. */
  private static final int EDGE_BATCH = 131;

  /** Fills a row's inputs, a decimal's as its unscaled value. */
  private interface Draw {
    void fill(SplittableRandom rnd, long[] row);
  }

  /**
   * A form over columns of {@code types}: its expression over them, the edges of each, the rows
   * its kernel must answer, and a draw of such rows.
   */
  private record Form(String name, List<DataType> types, Function<List<Expression>, Expression> of,
      long[][] edges, Predicate<long[]> admitted, Draw draw) { }

  private static final long[] DT_EDGES = {MIN, MIN + 1, -DAY, -DAY + 1, -36, -12, -3, -1, 0, 1, 3,
      12, 36, DAY - 1, DAY, MAX - 1, MAX};

  private static final Form EXTRACT_DAY = new Form("extract(DAY FROM dt)", List.of(DT),
      in -> new ExtractANSIIntervalDays(in.get(0)), new long[][] {DT_EDGES}, row -> true,
      (rnd, row) -> row[0] = near(rnd, DAY, 0, MAX));

  private static final Form BY_24 = byLiteral("dt / 24", new Literal(24, DataTypes.IntegerType),
      false, 24, new long[] {12}, MIN, MAX);

  private static final List<Form> FORMS = List.of(EXTRACT_DAY, BY_24,
      byLiteral("dt * 3", new Literal(3, DataTypes.IntegerType), true, 1, new long[] {0},
          VarkaIntervalCompiler.dayTimeProductBounds(3)),
      byLiteral("dt * 1.5", decimal("1.5"), true, 2, new long[] {1},
          VarkaIntervalCompiler.dayTimeProductBounds(3)),
      byLiteral("dt / 1.5", decimal("1.5"), false, 3, new long[] {1},
          VarkaIntervalCompiler.dayTimeProductBounds(2)),
      byLiteral("dt / 7", new Literal(7, DataTypes.IntegerType), false, 7, new long[] {3},
          -halfUpLimit(1, 7), halfUpLimit(1, 7)),
      // 10 * x leaves 6 and 7 of 13, either side of the half, where x leaves 11 and 2.
      byLiteral("dt / 1.3", decimal("1.3"), false, 13, new long[] {2, 11}, -halfUpLimit(10, 13),
          halfUpLimit(10, 13)),
      byColumn(), byDecimalColumn(18, 2), byDecimalColumn(18, 6), quotient(), makeInterval());

  /**
   * {@code dt * k}, or {@code dt / k}, whose kernel answers from {@code bounds[0]} to
   * {@code bounds[1]}, and which rounds the other way beside the multiples of {@code step} plus one
   * of {@code pasts}.
   */
  private static Form byLiteral(String name, Literal k, boolean product, long step, long[] pasts,
      long... bounds) {
    long most = bounds[1];
    long[] edges = LongStream.concat(LongStream.of(DT_EDGES), LongStream.of(bounds[0], bounds[1],
        bounds[0] == MIN ? MIN : bounds[0] - 1, bounds[1] == MAX ? MAX : bounds[1] + 1))
        .distinct().toArray();
    return new Form(name, List.of(DT),
        in -> product ? new MultiplyDTInterval(in.get(0), k, false)
            : new DivideDTInterval(in.get(0), k, false),
        new long[][] {edges}, row -> bounds[0] <= row[0] && row[0] <= bounds[1],
        (rnd, row) -> row[0] = near(rnd, step, pasts[rnd.nextInt(pasts.length)], most));
  }

  private static Form byColumn() {
    // Half the magnitude of the greatest divisors and of the least one is 2^62 or beside it.
    long half = 1L << 62;
    long[] edges = LongStream.concat(LongStream.of(DT_EDGES), LongStream.of(-half - 1, -half,
        -half + 1, half - 1, half, half + 1)).toArray();
    return new Form("dt / l", List.of(DT, DataTypes.LongType),
        in -> new DivideDTInterval(in.get(0), in.get(1), false),
        new long[][] {edges, {MIN, MIN + 1, -7, -2, -1, 0, 1, 2, 7, MAX - 1, MAX}},
        row -> row[1] != 0 && !(row[0] == MIN && row[1] == -1),
        (rnd, row) -> {
          row[1] = nonZero(rnd, MAX);
          row[0] = near(rnd, Math.abs(row[1]), Math.abs(row[1]) >> 1, MAX);
        });
  }

  /** {@code dt} over a decimal column, a tie where {@code 2 * dt * 10^s} is an odd {@code u}. */
  private static Form byDecimalColumn(int precision, int scale) {
    long widest = BigInteger.TEN.pow(precision).longValueExact() - 1;
    long one = BigInteger.TEN.pow(scale).longValueExact();
    long most = VarkaIntervalCompiler.decimalDivisorLimit(scale);
    return new Form("dt / c of scale " + scale,
        List.of(DT, DataTypes.createDecimalType(precision, scale)),
        in -> new DivideDTInterval(in.get(0), in.get(1), false),
        new long[][] {{MIN, -most - 1, -most, -1, 0, 1, 3, most, most + 1, MAX},
            {-widest, -one, -1, 0, 1, 3, one, 2 * one, widest}},
        row -> row[1] != 0 && -most <= row[0] && row[0] <= most,
        (rnd, row) -> {
          row[0] = bounded(rnd, most);
          row[1] = nonZero(rnd, widest);
          // Half the time u within one of 2 * dt * 10^s over an odd number, a tie's divisor.
          long odd = 2L * rnd.nextInt(8) + 1;
          long x = row[0] / (2 * one) / odd * odd;
          long u = 2 * x * one / odd + rnd.nextInt(3) - 1;
          if (rnd.nextBoolean() && x != 0 && Math.abs(u) <= widest) {
            row[0] = x;
            row[1] = u;
          }
        });
  }

  private static Form quotient() {
    return new Form("dt div dt2", List.of(DT, DT),
        in -> new IntegralDivide(in.get(0), in.get(1),
            NumericEvalContext.apply(EvalMode.ANSI(), false)),
        new long[][] {DT_EDGES, DT_EDGES},
        row -> row[1] != 0 && !(row[0] == MIN && row[1] == -1),
        (rnd, row) -> {
          row[1] = nonZero(rnd, MAX);
          row[0] = near(rnd, Math.abs(row[1]), 0, MAX);
        });
  }

  private static Form makeInterval() {
    long widest = BigInteger.TEN.pow(18).longValueExact() - 1;
    long[] counts = {Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE};
    return new Form("make_dt_interval(i, i2, i3, c)", List.of(DataTypes.IntegerType,
        DataTypes.IntegerType, DataTypes.IntegerType, DataTypes.createDecimalType(18, 6)),
        in -> new MakeDTInterval(in.get(0), in.get(1), in.get(2), in.get(3)),
        new long[][] {{Integer.MIN_VALUE, -MOST_DAYS - 1, -MOST_DAYS, 0, MOST_DAYS, MOST_DAYS + 1},
            counts, counts, {-widest, -ROOM - 2, -ROOM - 1, 0, ROOM, ROOM + 1, widest}},
        VarkaDayTimeSweepSuite::sumsFit,
        (rnd, row) -> {
          do {
            row[0] = bounded(rnd, MOST_DAYS);
            row[1] = rnd.nextInt() >> rnd.nextInt(32);
            row[2] = rnd.nextInt() >> rnd.nextInt(32);
            row[3] = bounded(rnd, widest);
          } while (!sumsFit(row));
        });
  }

  /** Whether no product and no partial sum leaves the long, the seconds first as Spark adds. */
  private static boolean sumsFit(long[] row) {
    if (Math.abs(row[0]) > MOST_DAYS) {
      return false;
    }
    long[] terms = {row[0] * DAY, row[1] * DateTimeConstants.MICROS_PER_HOUR,
        row[2] * DateTimeConstants.MICROS_PER_MINUTE};
    long sum = row[3];
    for (long term : terms) {
      long next = sum + term;
      if (((sum ^ next) & (term ^ next)) < 0) {
        return false;
      }
      sum = next;
    }
    return true;
  }

  private static long halfUpLimit(long n, long d) {
    return VarkaIntervalCompiler.halfUpLimit(BigInteger.valueOf(n), BigInteger.valueOf(d));
  }

  private static Literal decimal(String value) {
    return new Literal(Decimal.apply(new BigDecimal(value)), DataTypes.createDecimalType(2, 1));
  }

  /** A value of any bit length and either sign, at most {@code most} in magnitude. */
  private static long bounded(SplittableRandom rnd, long most) {
    long v = rnd.nextLong() >> rnd.nextInt(Long.SIZE);
    return -most <= v && v <= most ? v : most == MAX ? MAX : v % (most + 1);
  }

  private static long nonZero(SplittableRandom rnd, long most) {
    long v = bounded(rnd, most);
    return v == 0 ? 1 : v;
  }

  /**
   * At most {@code most} in magnitude, half the time within one of a multiple of {@code step}
   * plus {@code past}, {@code 0 <= past < step}.
   */
  private static long near(SplittableRandom rnd, long step, long past, long most) {
    if (past >= most || rnd.nextBoolean()) {
      return bounded(rnd, most);
    }
    long count = (most - past - 1) / step + 1;
    long v = (rnd.nextLong(count) >> rnd.nextInt(Long.SIZE - 1)) * step + past
        + rnd.nextInt(3) - 1;
    return rnd.nextBoolean() ? v : -v;
  }

  @Test
  @DisplayName("each day-time interval form answers as Spark does over drawn longs, and at every "
      + "combination of its edges answers so or declines")
  void sweeps() {
    for (Form form : FORMS) {
      long started = System.nanoTime();
      try (var kernel = new Kernel(form, IntervalFault.NONE)) {
        assertEquals(Optional.empty(), kernel.edges(), form.name());
        assertEquals(Optional.empty(), kernel.drawn(ROWS), form.name());
      }
      System.out.printf("VarkaDayTimeSweepSuite: %s, %d rows, %.1f s%n", form.name(), ROWS,
          (System.nanoTime() - started) / 1e9);
    }
  }

  @Test
  @DisplayName("each fault planted in the day-time lowerings fails the check of a form it reaches")
  void plantedFaultsFail() {
    for (IntervalFault fault : IntervalFault.values()) {
      Form form = switch (fault) {
        case NONE -> null;
        case DAY_BY_MAGNITUDE -> EXTRACT_DAY;
        case HALF_UP_BIAS_UNSIGNED -> BY_24;
        case HALF_BY_WRAPPING_SUM -> byColumn();
        case DAYS_ADDED_LAST -> makeInterval();
      };
      if (form != null) {
        // The wrong answer the fault gives, and not a declined batch, which any fault may cause.
        String wrong = switch (fault) {
          case NONE -> "";
          case DAY_BY_MAGNITUDE -> "valid true, for -106751991";
          case HALF_UP_BIAS_UNSIGNED -> "[-36]: -1, valid true, for -2";
          case HALF_BY_WRAPPING_SUM -> "[" + MIN + ", " + MIN + "]: 2, valid true, for 1";
          case DAYS_ADDED_LAST -> "where Spark raises";
        };
        try (var kernel = new Kernel(form, fault)) {
          String found = kernel.edges().orElse("no wrong row");
          assertTrue(found.contains(wrong), fault + " in " + form.name() + ": " + found);
        }
      }
    }
  }

  /** What Spark answers for a row: a long, or that it raises. */
  private record Answer(boolean raises, long value) { }

  private static final class Kernel implements AutoCloseable {
    private final Form form;
    private final CompiledVarkaProjection plan;
    private final VarkaEmitterFixtures.Loaded loaded;
    private final int[] ints;
    private final long[] longs;
    private final VarkaEmitOptions options;

    Kernel(Form form, IntervalFault fault) {
      this.form = form;
      this.options = OPTIONS.withIntervalFault(fault);
      var columns = new ArrayList<Attribute>();
      for (int c = 0; c < form.types().size(); c++) {
        columns.add(VarkaSqlResolve.column("c" + c, form.types().get(c)));
      }
      Expression e = form.of().apply(List.copyOf(columns));
      this.plan = VarkaExpressionCompiler.compile(
          CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "v"))).toSeq(),
          CollectionConverters.asScala(columns).toSeq(), options).orElseThrow(
              () -> new AssertionError(form.name() + " declines"));
      this.loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(plan.outputs(),
          plan.inputOrdinals().size(), plan.numLiterals(), options));
      this.ints = plan.literals().stream().mapToInt(Integer::intValue).toArray();
      this.longs = plan.longLiterals().stream().mapToLong(Long::longValue).toArray();
    }

    @Override
    public void close() {
      loaded.loader().release();
    }

    /**
     * The first wrong row among the combinations of the edges: each alone, then in a batch of
     * drawn rows in the loop, in the loop beside a null row, and in the tail.
     */
    Optional<String> edges() {
      var rows = new ArrayList<long[]>(List.of(new long[form.types().size()]));
      for (int c = 0; c < form.types().size(); c++) {
        var longer = new ArrayList<long[]>();
        for (long[] row : rows) {
          for (long edge : form.edges()[c]) {
            long[] next = row.clone();
            next[c] = edge;
            longer.add(next);
          }
        }
        rows = longer;
      }
      Expression spark = spark();
      var rnd = new SplittableRandom(103);
      for (long[] row : rows) {
        Answer expected = answer(spark, row);
        Optional<String> wrong = edge(row, expected, 1, 0, -1, rnd)
            .or(() -> edge(row, expected, EDGE_BATCH, 70, -1, rnd))
            .or(() -> edge(row, expected, EDGE_BATCH, 70, 3, rnd))
            .or(() -> edge(row, expected, EDGE_BATCH, EDGE_BATCH - 1, -1, rnd));
        if (wrong.isPresent()) {
          return wrong;
        }
      }
      return Optional.empty();
    }

    /** What is wrong with {@code row} at {@code at} among drawn rows, one of them null if any. */
    private Optional<String> edge(long[] row, Answer expected, int length, int at, int nullRow,
        SplittableRandom rnd) {
      try (Arena arena = Arena.ofConfined()) {
        var batch = new Batch(arena, length);
        var drawn = new long[row.length];
        for (int i = 0; i < length; i++) {
          form.draw().fill(rnd, drawn);
          batch.set(i, i == at ? row : drawn, i == nullRow ? 0 : -1);
        }
        int status = batch.run();
        String where = form.name() + ", row " + at + " of " + length + " at "
            + Arrays.toString(row) + ": ";
        if (status != 0) {
          return form.admitted().test(row)
              ? Optional.of(where + "declined with status " + status) : Optional.empty();
        }
        if (expected.raises()) {
          return Optional.of(where + batch.value(at) + " where Spark raises");
        }
        return batch.valid(at) && batch.value(at) == expected.value() ? Optional.empty()
            : Optional.of(where + batch.value(at) + ", valid " + batch.valid(at) + ", for "
                + expected.value());
      }
    }

    /** The first wrong row of {@code count} drawn ones, every other batch with null rows. */
    Optional<String> drawn(long count) {
      return LongStream.range(0, Math.ceilDiv(count, (long) BATCH)).parallel()
          .mapToObj(k -> drawnBatch(k)).flatMap(Optional::stream).findAny();
    }

    private Optional<String> drawnBatch(long k) {
      // Consecutive seeds: a stream steps by the generator's own odd constant and mixes each
      // state, so only seeds a multiple of that constant apart would repeat each other's rows.
      var rnd = new SplittableRandom(103 + k);
      int columns = form.types().size();
      var rows = new long[BATCH][columns];
      var nulls = new int[BATCH];
      Expression spark = spark();
      try (Arena arena = Arena.ofConfined()) {
        var batch = new Batch(arena, BATCH);
        for (int i = 0; i < BATCH; i++) {
          form.draw().fill(rnd, rows[i]);
          nulls[i] = k % 2 == 1 && rnd.nextInt(8) == 0 ? rnd.nextInt(columns) : -1;
          batch.set(i, rows[i], nulls[i]);
        }
        int status = batch.run();
        if (status != 0) {
          return Optional.of(form.name() + ", batch " + k + ": declined with status " + status);
        }
        for (int i = 0; i < BATCH; i++) {
          boolean isNull = nulls[i] >= 0;
          Answer expected = isNull ? null : answer(spark, rows[i]);
          if (batch.valid(i) == isNull || (!isNull
              && (expected.raises() || batch.value(i) != expected.value()))) {
            return Optional.of(form.name() + ", batch " + k + " at " + Arrays.toString(rows[i])
                + ", null column " + nulls[i] + ": " + batch.value(i) + ", valid "
                + batch.valid(i) + ", for " + expected);
          }
        }
        return Optional.empty();
      }
    }

    /** The form over a row of its columns, for one thread's evaluation. */
    private Expression spark() {
      var bound = new ArrayList<Expression>();
      for (int c = 0; c < form.types().size(); c++) {
        bound.add(new BoundReference(c, form.types().get(c), true));
      }
      return form.of().apply(bound);
    }

    private Answer answer(Expression spark, long[] row) {
      var cells = new Object[row.length];
      for (int c = 0; c < row.length; c++) {
        DataType type = form.types().get(c);
        if (type instanceof DecimalType d) {
          cells[c] = Decimal.apply(row[c], d.precision(), d.scale());
        } else if (DataTypes.IntegerType.equals(type)) {
          cells[c] = (int) row[c];
        } else {
          cells[c] = row[c];
        }
      }
      InternalRow input = new GenericInternalRow(cells);
      try {
        return new Answer(false, ((Number) spark.eval(input)).longValue());
      } catch (ArithmeticException e) {
        return new Answer(true, 0);
      } catch (RuntimeException e) {
        if (e instanceof SparkThrowable) {
          return new Answer(true, 0);
        }
        throw e;
      }
    }

    /** One batch's buffers, at each column's Arrow width. */
    private final class Batch {
      private final int length;
      private final MemorySegment[] data;
      private final MemorySegment[] validity;
      private final int[] nullCounts;
      private final MemorySegment out;
      private final MemorySegment outValidity;
      private final boolean intOutput = DataTypes.IntegerType.equals(plan.outputTypes().get(0));

      Batch(Arena arena, int length) {
        int columns = form.types().size();
        this.length = length;
        this.data = new MemorySegment[columns];
        this.validity = new MemorySegment[columns];
        this.nullCounts = new int[columns];
        for (int c = 0; c < columns; c++) {
          data[c] = arena.allocate((long) length * width(c), 16);
          validity[c] = arena.allocate((length + 7) / 8L, 8);
        }
        this.out = arena.allocate(length * 8L, 8);
        this.outValidity = arena.allocate(
            VarkaEmitterFixtures.outputValidityBytes(options, length), 8);
      }

      private int width(int c) {
        DataType type = form.types().get(c);
        return type instanceof DecimalType ? 16
            : DataTypes.IntegerType.equals(type) ? Integer.BYTES : Long.BYTES;
      }

      /** Writes a row, whose column {@code nullColumn} is null if it is one. */
      void set(int i, long[] row, int nullColumn) {
        for (int c = 0; c < row.length; c++) {
          // Under a null lies a value that no form with a guard admits.
          long v = c == nullColumn ? MIN : row[c];
          long at = (long) i * width(c);
          if (width(c) == Integer.BYTES) {
            data[c].set(ValueLayout.JAVA_INT, at, c == nullColumn ? Integer.MIN_VALUE : (int) v);
          } else {
            data[c].set(ValueLayout.JAVA_LONG, at, v);
            if (width(c) == 16) {
              data[c].set(ValueLayout.JAVA_LONG, at + 8, v >> 63);
            }
          }
          if (c == nullColumn) {
            nullCounts[c]++;
          } else {
            byte bits = validity[c].get(ValueLayout.JAVA_BYTE, i >> 3);
            validity[c].set(ValueLayout.JAVA_BYTE, i >> 3, (byte) (bits | 1 << (i & 7)));
          }
        }
      }

      int run() {
        int inputs = plan.inputOrdinals().size();
        var addresses = new long[inputs];
        var validities = new long[inputs];
        var counts = new int[inputs];
        for (int s = 0; s < inputs; s++) {
          int c = plan.inputOrdinals().get(s);
          addresses[s] = data[c].address();
          validities[s] = nullCounts[c] == 0 ? 0L : validity[c].address();
          counts[s] = nullCounts[c];
        }
        return loaded.kernel().run(addresses, validities, counts, new long[] {out.address()},
            new long[] {outValidity.address()}, ints, longs, length,
            VarkaEmitterTestSupport.scratch(loaded.kernel(), length));
      }

      long value(int i) {
        return intOutput ? out.get(ValueLayout.JAVA_INT, i * 4L)
            : out.get(ValueLayout.JAVA_LONG, i * 8L);
      }

      boolean valid(int i) {
        return (outValidity.get(ValueLayout.JAVA_BYTE, i >> 3) >> (i & 7) & 1) == 1;
      }
    }
  }
}
