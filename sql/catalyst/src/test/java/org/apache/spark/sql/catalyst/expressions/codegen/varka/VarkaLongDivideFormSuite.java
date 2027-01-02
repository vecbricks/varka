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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.LongDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.SparkAnswers;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataTypes;

/**
 * The long division with no mask and no conversion, {@link LongDivide#HALF_FIRST} (VARKA-699):
 * Java's {@code /} for each divisor the compiler divides a long by, at two, four and eight lanes;
 * the calls it is made of; the divisors it leaves to the other forms; and Spark's answers for the
 * functions of a timestamp built on it, over the whole long. {@code long_divide.smt2} proves the
 * arithmetic for every divisor and dividend; this suite holds the emitted code to it.
 *
 * <p>In its own JVM: a time of day has values of both lanes, and the suite runs three widths.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaLongDivideFormSuite {

  private static final long BOUND = ConstDivide.EXACT_DIVIDEND_BOUND;

  private static final int[] LANES = {2, 4, 8};

  private static final String CLASS_NAME =
      "org.apache.spark.sql.varka.execution.VarkaLongDivideForm";

  private static VarkaEmitOptions form(VarkaEmitOptions base, LongDivide form) {
    return base.withLongDivide(form);
  }

  /** The divisors the compiler builds, the smallest ones, and the ends of what the form takes. */
  private static List<Long> divisors() {
    var out = new TreeSet<Long>(VarkaProofFiles.LONG_DIVISORS);
    out.addAll(VarkaDecimalCastProofFile.DIVISORS);
    for (long d : new long[] {2, 3, 7, 10, DateTimeConstants.MICROS_PER_DAY, BOUND / 2,
        BOUND - 2, BOUND - 1}) {
      out.add(d);
      out.add(-d);
    }
    return List.copyOf(out);
  }

  /** Where a wrong rounding shows: the neighbours of multiples, and the ends of the range. */
  private static List<Long> edges(long divisor) {
    long d = Math.abs(divisor);
    long most = (BOUND - 1) / d;
    var out = new TreeSet<Long>();
    for (long multiple : new long[] {0, 1, 2, 3, most / 2, most - 1, most, most + 1}) {
      for (long by = -2; by <= 2; by++) {
        long v = multiple * d + by;
        for (long signed : new long[] {v, -v}) {
          if (Math.abs(signed) < BOUND) {
            out.add(signed);
          }
        }
      }
    }
    for (long v = BOUND - 3; v < BOUND; v++) {
      out.add(v);
      out.add(-v);
    }
    return List.copyOf(out);
  }

  private static List<VarkaVectorIR> divide(long divisor) {
    return List.of(new ConstDivide(new ColumnRef(0, LaneType.LONG), divisor, BOUND));
  }

  private static byte[] emit(List<VarkaVectorIR> roots, VarkaEmitOptions options) {
    return VarkaLoopEmitter.emit(CLASS_NAME, roots, 1, 0, null, null, options);
  }

  @Test
  @DisplayName("the quotient is Java's for each divisor in use, both signs, at 2, 4 and 8 lanes")
  void quotients() {
    var random = new Random(699);
    for (long d : divisors()) {
      var values = new ArrayList<Long>(edges(d));
      for (int i = 0; i < 1000; i++) {
        // Under the bound, 2^52, with each number of bits as likely as another.
        values.add(random.nextLong() >> (12 + random.nextInt(48)));
      }
      int rows = values.size() + values.size() / 6;
      var data = new long[1][rows];
      var nulls = new boolean[1][rows];
      for (int i = 0, next = 0; i < rows; i++) {
        nulls[0][i] = i % 7 == 6;
        // Under a null too, a value the node's bound admits: the check runs the dense body over the
        // same data, and there every row is live.
        data[0][i] = nulls[0][i] ? 1 - BOUND : values.get(Math.min(next++, values.size() - 1));
      }
      for (int lanes : LANES) {
        var options = form(VarkaMatrixRuns.BASE, LongDivide.HALF_FIRST).withLanesOverride(lanes);
        assertTrue(VarkaKernelChecks.runAndCompareLong("v / " + d + " at " + lanes + " lanes",
            CLASS_NAME, emit(divide(d), options), divide(d), 1, new long[0],
            new LongBatch(rows, nulls, data, false), false, null), "declined v / " + d);
      }
    }
  }

  /** The form in scalar Java, with the half and the constant it rounds by as parameters. */
  private static long model(long v, long divisor, double half, double middle) {
    long d = Math.abs(divisor);
    long s = v >> 63;
    double x = Double.longBitsToDouble(((v ^ s) - s) | 0x4330000000000000L) - 0x1p52;
    long k = Double.doubleToRawLongBits((x - half) / d + middle)
        - Double.doubleToRawLongBits(middle);
    return divisor > 0 ? (k ^ s) - s : s - (k ^ s);
  }

  @Test
  @DisplayName("the form in scalar Java is exact over a million dividends, and the dividends above "
      + "catch it without its half, and with 2^52 in place of 1.5 * 2^52")
  void modelAndItsFaults() {
    var random = new Random(52);
    var divisors = divisors();
    for (int i = 0; i < 1_000_000; i++) {
      long d = divisors.get(i % divisors.size());
      long v = random.nextLong() >> (12 + random.nextInt(48));
      assertEquals(v / d, model(v, d, (Math.abs(d) - 1) / 2.0, 0x1.8p52), v + " / " + d);
    }
    for (long d : divisors) {
      double half = (Math.abs(d) - 1) / 2.0;
      for (long v : edges(d)) {
        assertEquals(v / d, model(v, d, half, 0x1.8p52), v + " / " + d);
      }
      assertTrue(edges(d).stream().anyMatch(v -> v / d != model(v, d, 0, 0x1.8p52)),
          "no dividend of the edges needs the half at a division by " + d);
      // Dividing by 2, the least quotient is -1/4, which rounds to 0 below 2^52 too.
      assertEquals(Math.abs(d) > 2,
          edges(d).stream().anyMatch(v -> v / d != model(v, d, half, 0x1p52)),
          "whether a dividend of the edges needs 1.5 * 2^52 at a division by " + d);
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("the loop has 13 lane calls at every level, none on a mask and none a conversion")
  void structure() {
    for (int level : new int[] {VarkaEmitOptions.USE_AVX_UNKNOWN, 0, 1, 2, 3}) {
      for (long d : new long[] {1000, -1000}) {
        byte[] bytes = emit(divide(d),
            form(VarkaEmitOptions.DEFAULTS, LongDivide.HALF_FIRST).withUseAVX(level));
        String where = "v / " + d + " at useAVX " + level;
        int longs = calls(bytes, "LongVector");
        int doubles = calls(bytes, "DoubleVector");
        int reinterprets = calls(bytes, "Vector");
        assertEquals(0, calls(bytes, "VectorMask"), where);
        assertEquals(7, longs, where + ": a shift, two XORs, an OR and three subtractions");
        assertEquals(4, doubles, where + ": two subtractions, the divide and an add");
        assertEquals(2, reinterprets, where + ": to double and back");
        assertTrue(longs + doubles + reinterprets <= VarkaEmitBudget.LONG_CONST_DIVIDE_WEIGHT,
            where + " weighs less than it emits");
      }
    }
  }

  /** The lane calls of the dense loop on {@code owner}, its loads and stores left out. */
  private static int calls(byte[] bytes, String owner) {
    return VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
        "jdk.incubator.vector." + owner,
        List.of("fromMemorySegment", "intoMemorySegment", "broadcast"));
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("no loop of a day, an hour or an epoch compares longs or doubles, which the masked "
      + "form's loops do")
  void functionsWithNoCompare() {
    for (String sql : List.of("CAST(v AS DATE)", "hour(v)", "unix_seconds(v)", "unix_millis(v)")) {
      for (LongDivide form : List.of(LongDivide.CORRECTED, LongDivide.HALF_FIRST)) {
        var options =
            form(VarkaEmitOptions.DEFAULTS, form).withClockTurns(false).withUseAVX(2);
        byte[] bytes = emit(compiled(sql, options), options);
        boolean compares = List.of("LongVector", "DoubleVector").stream().anyMatch(
            owner -> VarkaEmitterTestSupport.invokedNames(bytes, "jdk.incubator.vector." + owner)
                .contains("compare"));
        assertEquals(form == LongDivide.CORRECTED, compares, sql + " under " + form);
      }
    }
  }

  @Test
  @DisplayName("a divisor of one, one of 2^52 or more, and the int lane keep the default's bytes")
  void outsideTheForm() {
    var kept = new ArrayList<List<VarkaVectorIR>>();
    for (long d : new long[] {1, BOUND, -BOUND, BOUND + 1, Long.MAX_VALUE, Long.MIN_VALUE + 1}) {
      kept.add(divide(d));
    }
    kept.add(List.of(new ConstDivide(new ColumnRef(0), 7)));
    for (int level : new int[] {VarkaEmitOptions.USE_AVX_UNKNOWN, 2, 3}) {
      var base = VarkaMatrixRuns.BASE.withUseAVX(level);
      for (var roots : kept) {
        assertArrayEquals(emit(roots, form(base, LongDivide.CORRECTED)),
            emit(roots, form(base, LongDivide.HALF_FIRST)), roots + " at useAVX " + level);
      }
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("by default the form is half first at two long lanes where no instruction converts "
      + "a long, and corrected at any other level or lane count; a named form is itself")
  void theDefaultFollowsTheLevelAndTheLanes() {
    assertEquals(LongDivide.AUTO, VarkaEmitOptions.DEFAULTS.longDivide());
    for (int level : new int[] {VarkaEmitOptions.USE_AVX_UNKNOWN, 0, 1, 2, 3}) {
      // Sixteen long lanes are no species, so the kernel bakes no count.
      for (int lanes : new int[] {2, 4, 8, 16}) {
        var options = VarkaEmitOptions.DEFAULTS.withUseAVX(level).withLanesOverride(lanes);
        var expected = lanes == 2 && level < VarkaEmitOptions.AVX512_LEVEL
            ? LongDivide.HALF_FIRST : LongDivide.CORRECTED;
        String where = "useAVX " + level + " at " + lanes + " lanes";
        assertEquals(expected, VarkaDivisionLowering.longDivideForm(options), where);
        assertArrayEquals(emit(divide(1000), form(options, expected)), emit(divide(1000), options),
            where);
        for (LongDivide named : List.of(LongDivide.CORRECTED, LongDivide.HALF_FIRST)) {
          assertEquals(named, VarkaDivisionLowering.longDivideForm(form(options, named)), where);
        }
      }
    }
    var unbaked = VarkaEmitOptions.DEFAULTS.withLanesOverride(2).withValidityByWidth(false);
    assertEquals(LongDivide.CORRECTED, VarkaDivisionLowering.longDivideForm(unbaked));
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("what a two-lane host's compiler reads is the form at the width the plan carries, "
      + "or at two lanes where it carries none, and never at this JVM's")
  void theFormOfTheHostThatPlans() {
    for (int level : new int[] {VarkaEmitOptions.USE_AVX_UNKNOWN, 2}) {
      var options = VarkaEmitOptions.DEFAULTS.withUseAVX(level);
      assertTrue(options.halfFirstAtTwoLanes());
      assertTrue(options.withChainCapLongBits(128).halfFirstAtTwoLanes());
      // One long lane bakes no count, as a host of -XX:MaxVectorSize=8 has.
      var oneLane = options.withChainCapLongBits(64);
      assertFalse(oneLane.halfFirstAtTwoLanes());
      assertTrue(form(oneLane, LongDivide.HALF_FIRST).halfFirstAtTwoLanes());
      assertFalse(form(options, LongDivide.CORRECTED).halfFirstAtTwoLanes());
      assertFalse(options.withValidityByWidth(false).halfFirstAtTwoLanes());
    }
  }

  /** The one column: resolving and compiling name it by its expression id, so it is one object. */
  private static final Attribute COLUMN =
      VarkaSqlResolve.column("v", DataTypes.TimestampNTZType);

  private static scala.collection.immutable.Seq<Attribute> columns() {
    return CollectionConverters.asScala(List.of(COLUMN)).toSeq();
  }

  private static Expression parse(String sql) {
    return VarkaSqlResolve.parse(sql, columns());
  }

  private static CompiledVarkaProjection compiled(String sql, VarkaEmitOptions options) {
    return VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(parse(sql), "c"))).toSeq(),
        columns(), options).orElseThrow(() -> new AssertionError(sql + " declines"));
  }

  private static byte[] emit(CompiledVarkaProjection plan, VarkaEmitOptions options) {
    return VarkaLoopEmitter.emit(CLASS_NAME, plan.outputs(), 1, plan.numLiterals(), null, null,
        options);
  }

  /**
   * Functions of a timestamp that answer every long and divide by a constant, those of its clock
   * with {@link VarkaEmitOptions#clockTurns} off.
   */
  private static final List<String> OVER_EVERY_LONG = List.of("CAST(v AS DATE)", "hour(v)",
      "minute(v)", "second(v)", "unix_seconds(v)", "unix_millis(v)", "dayofweek(v)");

  /** The long range's ends, zero, whole units and their neighbours, and a spread of magnitudes. */
  private static long[] instants() {
    var out = new TreeSet<Long>(List.of(Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE,
        Long.MAX_VALUE - 1, -1L, 0L, 1L));
    for (long unit : new long[] {1000, DateTimeConstants.MICROS_PER_SECOND,
        DateTimeConstants.MICROS_PER_MINUTE, DateTimeConstants.MICROS_PER_HOUR,
        DateTimeConstants.MICROS_PER_DAY}) {
      for (long n : new long[] {Long.MIN_VALUE / unit, -3, -1, 1, 2, Long.MAX_VALUE / unit}) {
        // The product is within the range, and so is a neighbour on zero's side of it.
        out.add(n * unit);
        out.add(n * unit - Long.signum(n));
      }
    }
    var random = new Random(338);
    for (int i = 0; i < 500; i++) {
      out.add(random.nextLong() >> random.nextInt(Long.SIZE));
    }
    return out.stream().mapToLong(Long::longValue).toArray();
  }

  @Test
  @DisplayName("the day, the time of day and the epoch of a TIMESTAMP_NTZ are Spark's over the "
      + "whole long, Long.MIN_VALUE and MAX_VALUE included")
  void sparkAnswers() {
    long[] instants = instants();
    int rows = instants.length * 2;
    var data = new long[1][rows];
    var nulls = new boolean[1][rows];
    for (int i = 0; i < rows; i++) {
      data[0][i] = instants[i / 2];
      nulls[0][i] = i % 2 == 1;
    }
    for (String sql : OVER_EVERY_LONG) {
      var oracle = new VarkaSparkOracle(
          CollectionConverters.asScala(List.of(parse(sql))).toSeq(), columns());
      for (int lanes : LANES) {
        var options = form(VarkaMatrixRuns.BASE, LongDivide.HALF_FIRST).withClockTurns(false)
            .withLanesOverride(lanes);
        CompiledVarkaProjection plan = compiled(sql, options);
        assertTrue(VarkaKernelChecks.runAndCompareLong(sql + " at " + lanes + " lanes",
            CLASS_NAME, emit(plan, options), plan.outputs(), 1,
            plan.longLiterals().stream().mapToLong(Long::longValue).toArray(),
            plan.literals().stream().mapToInt(Integer::intValue).toArray(),
            new LongBatch(rows, nulls, data, false), false, answersOf(oracle)),
            sql + " declined a batch at " + lanes + " lanes; it cannot fail");
      }
    }
  }

  private static SparkAnswers answersOf(VarkaSparkOracle oracle) {
    return new SparkAnswers() {
      @Override
      public VarkaKernelChecks.Answer answer(int output, long[] values, boolean[] isNull) {
        Option<Object> value = isNull[0] ? Option.empty() : Option.apply((Object) values[0]);
        return switch (oracle.answer(output,
            CollectionConverters.asScala(List.of(value)).toList())) {
          case VarkaSparkOracle.Value v -> new VarkaKernelChecks.Answer.Value(v.v());
          case VarkaSparkOracle.Raised r -> new VarkaKernelChecks.Answer.Raised(r.e());
          default -> new VarkaKernelChecks.Answer.Null();
        };
      }

      @Override
      public String sql(int output) {
        return oracle.sql(output);
      }
    };
  }
}
