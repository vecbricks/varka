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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.TimeBucket;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDecline;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.SparkAnswers;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.YearMonthIntervalType;

/**
 * The month forms of a {@code TIMESTAMP_NTZ} value (VARKA-339, `VARKA-339.md` 2.3 and 3.5):
 * {@code ntz +/- ym} and {@code timestampadd} by MONTH, QUARTER and YEAR move the date of the count
 * by {@code AddMonths} under the date guard and add the change of day, in microseconds, to the
 * count. The first test holds that composition to Spark's {@code timestampAddMonths} and to
 * {@code LocalDateTime.plusMonths} over the days the guard admits, for the twelve counts
 * {@code VarkaRangeRulesSuite} sweeps {@code add_months} with; the second runs the emitted kernel
 * over the same days and counts. At pull-request time both walk a sample of the days, a day in
 * seven for the scalar form and in 2003 for the kernel, beside every day within 400 of the guard's
 * ends; {@code -Dvarka.sweep=true} walks every day at three times of day. The bucket tests below
 * only take a finer sample under the sweep.
 *
 * <p>{@code time_bucket} by a year-month width (VARKA-664) is built from the same
 * {@code AddMonths}: it is held, in scalar form and emitted, to Spark's
 * {@code timeBucketYMInterval} at origins on month ends and ordinary days, over the ends of the
 * buckets, of the guards and of the long, a seeded draw, and the walk of the guard's days. A
 * width past one month is emitted under a raised chain cap, and declines at the default one.
 *
 * <p>In its own JVM: the kernels hold both lanes, whose int species is the long species' width.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaTimestampNtzMonthSuite {

  private static final long DAY = DateTimeConstants.MICROS_PER_DAY;

  /** The first and last day the date guard admits. */
  private static final int FIRST = VarkaRangeAnalysis.NTZ_MIN_DAYS;
  private static final int LAST = VarkaChrono.NARROW_MAX_DAYS;

  /** The counts at the month range's ends and around zero, as the range rules sweep them. */
  private static final int[] COUNTS = {VarkaChrono.MONTH_ARITH_MIN_MONTHS,
      VarkaChrono.MONTH_ARITH_MIN_MONTHS + 1, -13, -12, -1, 0, 1, 11, 12, 13,
      VarkaChrono.MONTH_ARITH_MAX_MONTHS - 1, VarkaChrono.MONTH_ARITH_MAX_MONTHS};

  private static final boolean WHOLE = "true".equals(System.getProperty("varka.sweep"));

  /** A time of day drawn from the day, so that the walk meets every part of a day. */
  private static long drawnTime(long day) {
    return Math.floorMod(day * 7_919_003_001L, DAY);
  }

  /**
   * The counts the walk visits: every {@code stride}-th admitted day and every day within 400 of
   * the guard's ends, each at its drawn time of day, or under {@code -Dvarka.sweep=true} every
   * admitted day at its first and last microsecond and its drawn time.
   */
  private static long[] walk(int stride) {
    if (!WHOLE) {
      return sample(stride);
    }
    return LongStream.rangeClosed(FIRST, LAST)
        .flatMap(d -> LongStream.of(d * DAY, d * DAY + drawnTime(d), d * DAY + DAY - 1))
        .toArray();
  }

  /**
   * Every {@code stride}-th admitted day and every day within 400 of the guard's ends, each at its
   * drawn time of day. The bucket tests walk this under the sweep too, at a finer stride: they
   * run 63 width and origin pairs, too many for every day.
   */
  private static long[] sample(int stride) {
    LongStream days = LongStream.concat(
        LongStream.iterate(FIRST, d -> d <= LAST, d -> d + stride),
        LongStream.concat(LongStream.rangeClosed(FIRST, FIRST + 400),
            LongStream.rangeClosed(LAST - 400, LAST)));
    return days.map(d -> d * DAY + drawnTime(d)).toArray();
  }

  private static LocalDateTime dateTime(long micros) {
    return LocalDateTime.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
        (int) Math.floorMod(micros, 1_000_000L) * 1000, ZoneOffset.UTC);
  }

  /** {@code LocalDateTime.plusMonths} of the count, as a count again. */
  private static long javaTime(long t, int months) {
    LocalDateTime moved = dateTime(t).plusMonths(months);
    return ChronoUnit.MICROS.between(LocalDateTime.of(1970, 1, 1, 0, 0), moved);
  }

  /** The kernel's composition, in scalar form: the change of the date, as a day count, added. */
  private static long composed(long t, int months) {
    int day = (int) Math.floorDiv(t, DAY);
    return t + (DateTimeUtils.dateAddMonths(day, months) - (long) day) * DAY;
  }

  @Test
  @DisplayName("the month shift of an NTZ count is its date's add_months plus the time of day, "
      + "as Spark's timestampAddMonths and java.time's plusMonths answer, over the guard's days")
  void scalarSweep() {
    long[] counts = walk(7);
    long failures = Arrays.stream(counts).parallel().filter(t -> {
      for (int m : COUNTS) {
        long ours = composed(t, m);
        if (ours != DateTimeUtils.timestampAddMonths(t, m, ZoneOffset.UTC)
            || ours != javaTime(t, m)) {
          return true;
        }
      }
      return false;
    }).count();
    assertEquals(0, failures, failures + " of " + counts.length + " counts differ");
    assertTrue(counts.length > (WHOLE ? 3 * (LAST - FIRST) : (LAST - FIRST) / 7),
        "walked " + counts.length);
  }

  private static final AtomicInteger CLASS_COUNTER = new AtomicInteger();

  private final Attribute ntz = VarkaSqlResolve.column("ntz", DataTypes.TimestampNTZType);

  /** {@code sql} over the NTZ column, compiled and emitted at the default width. */
  private record Kernel(String sql, CompiledVarkaProjection plan, String className,
      byte[] bytes) {

    /** Whether the kernel answers every row of {@code values} as {@code spark} does. */
    boolean answers(long[] values, SparkAnswers spark) {
      int n = values.length * 2;
      var data = new long[1][n];
      var nulls = new boolean[1][n];
      for (int i = 0; i < n; i++) {
        data[0][i] = values[i / 2];
        nulls[0][i] = i % 2 == 1;
      }
      return VarkaKernelChecks.runAndCompareLong(className + " " + sql, className, bytes,
          plan.outputs(), 1, plan.longLiterals().stream().mapToLong(Long::longValue).toArray(),
          plan.literals().stream().mapToInt(Integer::intValue).toArray(),
          new LongBatch(n, nulls, data, false), true, spark);
    }
  }

  private Kernel kernel(String sql) {
    var cols = CollectionConverters.asScala(List.of(ntz)).toSeq();
    Expression e = VarkaSqlResolve.parse(sql, cols);
    CompiledVarkaProjection plan = VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq(), cols,
        VarkaMatrixRuns.BASE).orElseThrow(() -> new AssertionError(sql + " declines"));
    String className = "org.apache.spark.sql.varka.execution.VarkaNtzMonths"
        + CLASS_COUNTER.incrementAndGet();
    return new Kernel(sql, plan, className, VarkaLoopEmitter.emit(className, plan.outputs(),
        plan.inputOrdinals().size(), plan.numLiterals(), null, null, VarkaMatrixRuns.BASE));
  }

  /** {@code plusMonths} by {@code months}, the answer each row is held to. */
  private static SparkAnswers plusMonths(String sql, int months) {
    return new SparkAnswers() {
      @Override
      public VarkaKernelChecks.Answer answer(int output, long[] row, boolean[] isNull) {
        return isNull[0] ? new VarkaKernelChecks.Answer.Null()
            : new VarkaKernelChecks.Answer.Value(javaTime(row[0], months));
      }

      @Override
      public String sql(int output) {
        return sql;
      }
    };
  }

  @Test
  @DisplayName("the emitted month shift answers the guard's days as java.time's plusMonths does, "
      + "for the twelve counts, and declines a batch with a count one past the guard")
  void emittedSweep() {
    long[] counts = walk(2003);
    long below = (long) FIRST * DAY - 1;
    long above = ((long) LAST + 1) * DAY;
    for (int m : COUNTS) {
      String sql = "timestampadd(MONTH, " + m + ", ntz)";
      Kernel k = kernel(sql);
      SparkAnswers oracle = plusMonths(sql, m);
      for (int from = 0; from < counts.length; from += 4096) {
        long[] batch = Arrays.copyOfRange(counts, from,
            Math.min(counts.length, from + 4096));
        assertTrue(k.answers(batch, oracle), sql + " declined a batch inside the guard, from "
            + dateTime(batch[0]));
      }
      for (long past : new long[] {below, above}) {
        assertFalse(k.answers(new long[] {0, past, 1}, oracle),
            sql + " answered a batch holding " + past);
      }
    }
    // The other spellings build the same kernel with the count scaled or negated.
    List<String> spellings = new ArrayList<>(List.of("ntz + INTERVAL '13' MONTH",
        "ntz - INTERVAL '2-1' YEAR TO MONTH", "timestampadd(QUARTER, -5, ntz)",
        "timestampadd(YEAR, 2047, ntz)", "timestampadd(year, -2048, ntz)"));
    int[] months = {13, -25, -15, 2047 * 12, -2048 * 12};
    for (int i = 0; i < spellings.size(); i++) {
      Kernel k = kernel(spellings.get(i));
      long[] sample = LongStream.iterate(FIRST, d -> d <= LAST, d -> d + 7919)
          .map(d -> d * DAY + drawnTime(d)).toArray();
      assertTrue(k.answers(sample, plusMonths(spellings.get(i), months[i])), spellings.get(i));
    }
  }

  private static final long MICROS_PER_HOUR = DateTimeConstants.MICROS_PER_HOUR;

  /** The widths in months: one, a quarter, a year, odd ones, and the widest the kernel takes. */
  private static final int[] WIDTHS = {1, 2, 3, 5, 7, 12, 13, 100,
      VarkaChrono.MONTH_ARITH_MAX_MONTHS};

  private static long at(int year, int month, int day, long ofDay) {
    return LocalDate.of(year, month, day).toEpochDay() * DAY + ofDay;
  }

  /**
   * The origins: the epoch, a leap day at noon, the last microsecond of a 31st, a 30th before the
   * epoch, the first microsecond of a month, and days near both ends of the date guard.
   */
  private static final long[] BUCKET_ORIGINS = {0, at(2000, 2, 29, 12 * MICROS_PER_HOUR),
      at(2021, 1, 31, DAY - 1), at(1969, 11, 30, 6 * MICROS_PER_HOUR), at(2024, 7, 1, 0),
      (long) FIRST * DAY + 1, (long) LAST * DAY + 1};

  /** Spark's start of the bucket. */
  private static long sparkBucket(int n, long t, long o) {
    return DateTimeUtils.timeBucketYMInterval(n, t, o, ZoneOffset.UTC);
  }

  private static boolean inMonthRange(long months) {
    return months >= VarkaChrono.MONTH_ARITH_MIN_MONTHS
        && months <= VarkaChrono.MONTH_ARITH_MAX_MONTHS;
  }

  private static long originMovedBy(long o, int months) {
    long day = Math.floorDiv(o, DAY);
    return DateTimeUtils.dateAddMonths((int) day, months) * DAY + (o - day * DAY);
  }

  /**
   * The kernel's start in scalar form, or empty where it declines: the date of {@code t} outside
   * the date guard, or an {@code AddMonths} count outside the month range. The count one bucket
   * back is under an arm, so it is checked only where taken, unless {@code guardUnderArm} is off.
   */
  private static OptionalLong bucketStart(int n, long t, long o) {
    long day = Math.floorDiv(t, DAY);
    if (day < FIRST || day > LAST) {
      return OptionalLong.empty();
    }
    LocalDate date = LocalDate.ofEpochDay(day);
    LocalDate origin = LocalDate.ofEpochDay(Math.floorDiv(o, DAY));
    int months = date.getYear() * 12 + date.getMonthValue()
        - (origin.getYear() * 12 + origin.getMonthValue());
    int whole = Math.floorDiv(months, n) * n;
    if (!inMonthRange(whole)) {
      return OptionalLong.empty();
    }
    if (!VarkaMatrixRuns.BASE.guardUnderArm() && !inMonthRange(whole - n)) {
      return OptionalLong.empty();
    }
    int count = originMovedBy(o, whole) > t ? whole - n : whole;
    return inMonthRange(count)
        ? OptionalLong.of(originMovedBy(o, count)) : OptionalLong.empty();
  }

  /**
   * The counts a width and an origin are checked at: the starts of the buckets around the origin
   * and at the ends of the month range, each with its neighbours and the ends of its month, the
   * ends of the date guard and of the long, and a seeded draw.
   */
  private static long[] bucketValues(int n, long o, int draws) {
    var out = new ArrayList<Long>(List.of(Long.MIN_VALUE, Long.MAX_VALUE, 0L, -1L,
        (long) FIRST * DAY - 1, (long) FIRST * DAY, (long) LAST * DAY + DAY - 1,
        ((long) LAST + 1) * DAY));
    var ks = new ArrayList<Integer>(List.of(-3, -2, -1, 0, 1, 2, 3, 12));
    ks.add(Math.ceilDiv(VarkaChrono.MONTH_ARITH_MIN_MONTHS, n));
    ks.add(Math.floorDiv(VarkaChrono.MONTH_ARITH_MAX_MONTHS, n));
    long originDay = Math.floorDiv(o, DAY);
    for (int k : ks) {
      int months = k * n;
      long start = originMovedBy(o, months);
      LocalDate date = LocalDate.ofEpochDay(Math.floorDiv(start, DAY));
      long first = date.withDayOfMonth(1).toEpochDay() * DAY;
      long next = date.withDayOfMonth(1).plusMonths(1).toEpochDay() * DAY;
      for (long v : new long[] {start - 1, start, start + 1, first - 1, first, next - 1, next,
          start - (o - originDay * DAY), start + DAY}) {
        out.add(v);
      }
    }
    var random = new SplittableRandom(20261226L ^ n ^ (o * 31));
    for (int i = 0; i < draws; i++) {
      out.add(random.nextLong());
      out.add(o + random.nextLong(-2100L * 366 * DAY, 2100L * 366 * DAY));
      out.add(o + random.nextLong(-1000 * DAY, 1000 * DAY));
    }
    return out.stream().mapToLong(Long::longValue).toArray();
  }

  @Test
  @DisplayName("the month bucket's composition is Spark's timeBucketYMInterval wherever the "
      + "kernel answers")
  void scalarMonthBuckets() {
    long compared = 0;
    for (int n : WIDTHS) {
      for (long o : BUCKET_ORIGINS) {
        long[] values = LongStream.concat(LongStream.of(bucketValues(n, o, 2000)),
            LongStream.of(sample(WHOLE ? 101 : 2003))).toArray();
        for (long t : values) {
          OptionalLong ours = bucketStart(n, t, o);
          if (ours.isPresent()) {
            assertEquals(sparkBucket(n, t, o), ours.getAsLong(),
                "time_bucket(" + n + " months, " + t + ", " + o + ")");
            compared++;
          }
        }
      }
    }
    assertTrue(compared > 100_000, "compared " + compared);
  }

  /**
   * The options a width is emitted under: past one month the tree stands over the default cap of
   * a mixed-lane kernel at 128 bits, so the cap is raised to one that admits it at every width.
   */
  private static VarkaEmitOptions optionsOf(int n) {
    return n == 1 ? VarkaMatrixRuns.BASE
        : VarkaMatrixRuns.BASE.withMaxChainDepth(VarkaEmitBudget.INT_LANE_MAX_CHAIN_DEPTH);
  }

  private Kernel kernelOf(Expression e, String sql, VarkaEmitOptions options) {
    var cols = CollectionConverters.asScala(List.of(ntz)).toSeq();
    CompiledVarkaProjection plan = VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq(), cols,
        options).orElseThrow(() -> new AssertionError(sql + " declines"));
    String className = "org.apache.spark.sql.varka.execution.VarkaNtzMonthBucket"
        + CLASS_COUNTER.incrementAndGet();
    return new Kernel(sql, plan, className, VarkaLoopEmitter.emit(className, plan.outputs(),
        plan.inputOrdinals().size(), plan.numLiterals(), null, null, options));
  }

  private Expression bucket(Integer n, Long o) {
    return new TimeBucket(new Literal(n, YearMonthIntervalType.apply()), ntz,
        new Literal(o, DataTypes.TimestampNTZType), Option.empty());
  }

  @Test
  @DisplayName("the emitted month bucket answers as Spark's timeBucketYMInterval does, and "
      + "declines a batch holding a count past either of its guards")
  void emittedMonthBuckets() {
    for (int n : WIDTHS) {
      for (long o : BUCKET_ORIGINS) {
        String sql = "time_bucket(" + n + " months, ntz, " + o + ")";
        Kernel k = kernelOf(bucket(n, o), sql, optionsOf(n));
        SparkAnswers oracle = new SparkAnswers() {
          @Override
          public VarkaKernelChecks.Answer answer(int output, long[] row, boolean[] isNull) {
            return isNull[0] ? new VarkaKernelChecks.Answer.Null()
                : new VarkaKernelChecks.Answer.Value(sparkBucket(n, row[0], o));
          }

          @Override
          public String sql(int output) {
            return sql;
          }
        };
        long[] values = LongStream.concat(LongStream.of(bucketValues(n, o, 100)),
            LongStream.of(sample(WHOLE ? 1009 : 20011))).toArray();
        long[] served = LongStream.of(values)
            .filter(t -> bucketStart(n, t, o).isPresent()).toArray();
        assertTrue(served.length >= 2, sql + " serves no pair");
        assertTrue(k.answers(served, oracle), sql + " declined a batch inside its guards");
        for (long t : values) {
          if (bucketStart(n, t, o).isEmpty()) {
            assertFalse(k.answers(new long[] {served[0], t, served[1]}, oracle),
                sql + " answered a batch holding " + t);
          }
        }
      }
    }
  }

  private String declineOf(Expression e) {
    return declineOf(e, VarkaMatrixRuns.BASE);
  }

  private String declineOf(Expression e, VarkaEmitOptions options) {
    var entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toList();
    var cols = CollectionConverters.asScala(List.of(ntz)).toSeq();
    return VarkaExpressionCompiler.declines(entry, cols, options).values()
        .stream().findFirst().map(VarkaDecline::reason).orElse("nothing declined");
  }

  @Test
  @DisplayName("the month bucket of every width fuses at the default chain cap of a mixed-lane "
      + "kernel from 256 bits up, and at 128 bits one wider than a month declines")
  void monthBucketDepth() {
    VarkaEmitOptions auto =
        VarkaMatrixRuns.BASE.withMaxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH);
    for (long o : BUCKET_ORIGINS) {
      for (int n : new int[] {1, 2, 3, 12}) {
        String context = n + " months from " + o;
        for (int bits : new int[] {256, 512}) {
          assertEquals("nothing declined",
              declineOf(bucket(n, o), auto.withChainCapLongBits(bits)), context + " at " + bits);
        }
        String narrow = declineOf(bucket(n, o), auto.withChainCapLongBits(128));
        assertTrue(n == 1 ? narrow.equals("nothing declined") : narrow.contains("fused budget"),
            context + " at 128: " + narrow);
      }
    }
  }

  @Test
  @DisplayName("the month bucket declines a null width or origin, a width that is not positive "
      + "or past the month range, and an origin outside the calendar range")
  void monthBucketDeclines() {
    assertTrue(declineOf(bucket(null, 0L)).contains("folds to null"));
    assertTrue(declineOf(bucket(1, null)).contains("folds to null"));
    assertTrue(declineOf(bucket(0, 0L)).contains("not positive"));
    assertTrue(declineOf(bucket(VarkaChrono.MONTH_ARITH_MAX_MONTHS + 1, 0L))
        .contains("month arithmetic's range"));
    long low = (long) VarkaChrono.NARROW_MIN_DAYS * DAY;
    long high = (long) VarkaChrono.NARROW_MAX_DAYS * DAY + DAY - 1;
    assertTrue(declineOf(bucket(1, low - 1)).contains("origin outside"));
    assertTrue(declineOf(bucket(1, high + 1)).contains("origin outside"));
    assertTrue(declineOf(bucket(1, Long.MIN_VALUE)).contains("origin outside"));
    assertEquals("nothing declined", declineOf(bucket(1, low)));
    assertEquals("nothing declined", declineOf(bucket(1, high)));
  }

  @Test
  @DisplayName("the month bucket from an origin with a time of day, which divides by a day twice, "
      + "declines on a two-lane host whose conversions fall back, and from midnight by the reason "
      + "of the forms timed slower there")
  void monthBucketTwoLanes() {
    var twoLane = new VarkaAdmission(java.util.Set.of(), true);
    VarkaEmitOptions unknown = VarkaEmitOptions.DEFAULTS;
    VarkaEmitOptions avx2 = unknown.withUseAVX(2);
    VarkaEmitOptions avx512 = unknown.withUseAVX(VarkaEmitOptions.AVX512_LEVEL);
    Expression timed = bucket(1, at(1969, 11, 30, 6 * MICROS_PER_HOUR));
    Expression midnight = bucket(1, at(2024, 7, 1, 0));
    String reason = VarkaKernelPlan.TWO_LANE_TIME_BUCKET_REASON;
    assertEquals(reason, declineOf(timed, unknown, twoLane));
    assertEquals(reason, declineOf(timed, avx2, twoLane));
    assertEquals("nothing declined", declineOf(timed, avx512, twoLane));
    assertEquals("nothing declined",
        declineOf(timed, avx2, VarkaAdmission.NO_HOST_REFUSAL));
    String slower = VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON;
    assertEquals(slower, declineOf(midnight, unknown, twoLane));
    assertEquals(slower, declineOf(midnight, avx2, twoLane));
    assertEquals("nothing declined", declineOf(midnight, avx512, twoLane));
    assertEquals("nothing declined",
        declineOf(midnight, avx2, VarkaAdmission.NO_HOST_REFUSAL));
  }

  private String declineOf(Expression e, VarkaEmitOptions options, VarkaAdmission admission) {
    var entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toList();
    var cols = CollectionConverters.asScala(List.of(ntz)).toSeq();
    return VarkaExpressionCompiler.declines(entry, cols, options, admission).values()
        .stream().findFirst().map(VarkaDecline::reason).orElse("nothing declined");
  }
}
