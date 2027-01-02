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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.function.IntBinaryOperator;
import java.util.function.IntUnaryOperator;
import java.util.function.LongBinaryOperator;

import com.google.common.math.IntMath;

import org.apache.spark.sql.catalyst.expressions.BitmapExpressionUtils;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaIntervalCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaRoundingCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionLowering.MulHiMagic;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaValueRange.Range;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.Decimal;

/**
 * The rendered files under {@code sql/varka/proofs/} (VARKA-240, VARKA-241): the proofs whose
 * constants come from the code, and the check of the prelude against the JVM.
 * {@code VarkaProofFilesSuite} fails when a committed file differs from what this renders, so a
 * proof cannot go on proving a constant the code no longer has. {@code java.smt2}, the prelude, is
 * written by hand and is not here.
 *
 * <p>Every check is an {@code (echo "<what it shows>: expect sat|unsat")} followed by its
 * {@code (check-sat)} between {@code push} and {@code pop}; {@code dev/varka_prove.sh} pairs each
 * verdict with the expectation before it.
 */
final class VarkaProofFiles {

  private VarkaProofFiles() {
  }

  /**
   * The int-lane constant divisors the multiply-high proof and {@code VarkaEmitterDivisionSuite}'s
   * sweep and matrix cover: {@code extract(YEAR FROM ym)}'s 12, the fuzz grammar's list
   * ({@code VarkaIrGrammar.Shapes.CONST_DIVIDE_DIVISORS}), 60 and 3600, the integral rounding's
   * {@code 10^k} for {@code k} from 1 to 9 (VARKA-344), and two edges of
   * {@link VarkaDivisionLowering#signedMagic}: 196611, the first divisor whose shift Theorem 5.1
   * raises past the book's, and {@code Integer.MIN_VALUE}, the magnitude 2^31.
   *
   * <p>No compiler site builds an int-lane division by 60 or 3600 (checked 27 October 2026,
   * VARKA-496): the only int-lane {@code ConstDivide}s are the interval compiler's, by 12 and by
   * {@code ym / d}'s literal, and {@code TIME}'s divisions by 60 are on the long lane. They were
   * put here for the {@code TIME} split form ({@code m10/SCOPE.md}'s catalogue row of a
   * {@code TIME} as seconds and nanoseconds), which is not built and would divide through
   * {@code BoundedDivide}, a lowering this proof does not state. They stay as two of the open set
   * {@code ym / d} can divide by, as every divisor here is, and because the rendered range proofs
   * and {@code VarkaEmitterDivisionSuite}'s sweep iterate this list; proving that set whole is
   * {@code m10/SCOPE.md} item 116.
   */
  static final List<Integer> INT_DIVISORS =
      List.of(12, 2, 3, 7, 100, -3, -12, 60, 3600, 196611, Integer.MIN_VALUE, 10, 1000, 10000,
          100000, 1000000, 10000000, 100000000, 1000000000);

  /** Each rendered file's name under {@code sql/varka/proofs/}, and its text. */
  static Map<String, String> render() {
    var files = new LinkedHashMap<String, String>();
    files.put("java_check.smt2", javaCheck());
    files.put("int_mulhi_divide.smt2", intMulHiDivide());
    files.put("long_divide.smt2", longDivide());
    files.put("long_literal_divide.smt2", VarkaLiteralDivideProofFile.render());
    files.put("long_column_divide.smt2", VarkaColumnDivideProofFile.render());
    files.put("pair_remainder.smt2", VarkaPairRemainderProofFile.render());
    files.put("clock_turns.smt2", VarkaClockTurnProofFile.render());
    files.put("round_divide.smt2", roundDivide());
    files.put("chrono_divide.smt2", chronoDivide());
    files.put("floor_mod7.smt2", floorMod7());
    files.put("leap_hash.smt2", leapHash());
    files.put("value_range.smt2", valueRange());
    files.put("range_analysis.smt2", rangeAnalysis());
    files.put("range_calendar.smt2", rangeCalendar());
    files.put("time_bounds.smt2", timeBounds());
    files.put("zone_fold.smt2", zoneFold());
    files.put("zone_step.smt2", zoneStep());
    files.put("zone_bucket.smt2", zoneBucket());
    files.put("zone_local_bucket.smt2", zoneLocalBucket());
    files.put("nanos_representations.smt2", nanosRepresentations());
    files.put("nanos_guards.smt2", nanosGuards());
    files.put("nanos_less.smt2", nanosLess());
    files.put("bitmap.smt2", bitmap());
    files.put("narrow_wrap.smt2", narrowWrap());
    files.put("narrow_overflow.smt2", narrowOverflow());
    files.put("narrow_range.smt2", narrowRange());
    files.put("narrow_deferred.smt2", narrowDeferred());
    files.put("ym_divide.smt2", ymDivide());
    files.put("dt_arith.smt2", dtArith());
    files.put("dt_quotient.smt2", dtQuotient());
    files.put("int_checked_multiply.smt2", intCheckedMultiply());
    files.put("decimal_interval.smt2", decimalInterval());
    files.put("decimal_slot.smt2", decimalSlot());
    files.put("decimal64.smt2", decimal64());
    files.put("decimal_scale.smt2", decimalScale());
    files.put("casts.smt2", casts());
    files.put("decimal_casts.smt2", VarkaDecimalCastProofFile.render());
    files.put("decimal_divide.smt2", VarkaDecimalCastProofFile.renderDivide());
    files.put("decimal_bound.smt2", VarkaDecimalBoundProofFile.render());
    files.put("round_to_odd.smt2", roundToOdd());
    files.put("fp_half_up.smt2", fpHalfUp());
    files.put("decimal128.smt2", decimal128());
    files.put("fp_round.smt2", fpRound());
    files.put("fp_remainder.smt2", fpRemainder());
    files.put("int_round.smt2", intRound());
    files.put("long_round.smt2", longRound());
    files.put("refinement.smt2", VarkaRefinementFile.render());
    files.put("smt_print_check.smt2", smtPrintCheck());
    files.put("smt_nodes_check.smt2", smtNodesCheck());
    files.put("decimal_spec_check.smt2", VarkaDecimalSpecFile.render());
    files.put("decimal_refinement.smt2", VarkaDecimalRefinementFile.render());
    return files;
  }

  static final String LICENSE = """
      ; Licensed to the Apache Software Foundation (ASF) under one or more
      ; contributor license agreements.  See the NOTICE file distributed with
      ; this work for additional information regarding copyright ownership.
      ; The ASF licenses this file to You under the Apache License, Version 2.0
      ; (the "License"); you may not use this file except in compliance with
      ; the License.  You may obtain a copy of the License at
      ;
      ;    http://www.apache.org/licenses/LICENSE-2.0
      ;
      ; Unless required by applicable law or agreed to in writing, software
      ; distributed under the License is distributed on an "AS IS" BASIS,
      ; WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
      ; See the License for the specific language governing permissions and
      ; limitations under the License.

      """;

  private static final String RENDERED = rendered("QF_NIA");

  /**
   * The lines every rendered file shares after its own header, ending in its logic. A file
   * declares {@code ALL} where cvc5 decides its checks only under it (VARKA-242.md 2.2) or where
   * it reasons over bit-vectors, which {@code QF_NIA} does not admit.
   */
  static String rendered(String logic) {
    return """
        ;
        ; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
        ; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
        ; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

        (set-logic %s)
        """.formatted(logic);
  }

  // -----------------------------------------------------------------------------------------
  // The multiply-high division (VARKA-149), proven per divisor.
  // -----------------------------------------------------------------------------------------

  /**
   * {@code int_mulhi_divide.smt2}: for every divisor in {@link #INT_DIVISORS}, the form
   * {@code emitMulHiDivide} emits, with the pair {@code signedMagic} derives, is Java's
   * {@code n / d} for every int {@code n} - and is not with the multiplier lowered by one or the
   * shift raised by one, which shows the statement tells the real constants from their
   * neighbours.
   */
  static String intMulHiDivide() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The int lane's multiply-high division (VARKA-149) is exact: for each divisor d below and
        ; every int n, what the lanes of VarkaDivisionLowering.emitMulHiDivide compute is Java's
        ; n / d. Per lane, with (Mu, shift) = VarkaDivisionLowering.signedMagic(|d|):
        ;
        ;   long p = (long) n * Mu;        I2L, then LongVector.mul by the multiplier
        ;   int q = (int) (p >> shift);    ASHR by the shift, then L2I
        ;   q = q + (n >>> 31);            the dividend's sign bit, LSHR 31, added
        ;   if (d < 0) q = q * -1;         IntVector.mul(-1) for a negative divisor
        ;
        ; Each divisor has three checks: the form is n / d for every int n (unsat: no n where it
        ; is not), and it is not with the multiplier lowered by one, or with the shift raised by
        ; one (sat: a counterexample exists), which shows the statement can tell the derived
        ; constants from their neighbours.
        """);
    out.append(RENDERED);
    out.append("""

        (define-fun mulhi.divide ((n Int) (mu Int) (shift Int) (negate Bool)) Int
          (let ((q (jint.add (l2i (jlong.shr (jlong.mul (i2l n) mu) shift)) (jint.ushr n 31))))
            (ite negate (jint.mul q (- 1)) q)))

        (declare-const n Int)
        (assert (jint.in n))
        """);
    check(out, "the dividend's domain admits Integer.MIN_VALUE", "sat",
        List.of("(assert (= n jint.MIN))"));
    check(out, "the dividend's domain admits Integer.MAX_VALUE", "sat",
        List.of("(assert (= n jint.MAX))"));
    for (int d : INT_DIVISORS) {
      MulHiMagic magic = VarkaDivisionLowering.signedMagicForTest(Math.abs((long) d));
      String negate = d < 0 ? "true" : "false";
      out.append("\n; d = ").append(d).append(": signedMagic(").append(magic.divisor())
          .append(") = (").append(magic.multiplier()).append(", ").append(magic.shift())
          .append(")\n");
      check(out, "d = " + d + ": the form is n / d for every int n", "unsat",
          List.of(notDivides(magic.multiplier(), magic.shift(), negate, d)));
      check(out, "d = " + d + ": with the multiplier lowered by one it is not", "sat",
          List.of(notDivides(magic.multiplier() - 1, magic.shift(), negate, d)));
      check(out, "d = " + d + ": with the shift raised by one it is not", "sat",
          List.of(notDivides(magic.multiplier(), magic.shift() + 1, negate, d)));
    }
    return out.toString();
  }

  private static String notDivides(long mu, int shift, String negate, int d) {
    return "(assert (not (= (mulhi.divide n " + mu + " " + shift + " " + negate + ") (jint.div n "
        + lit(d) + "))))";
  }

  // -----------------------------------------------------------------------------------------
  // The long lane's two division forms (VARKA-241), proven per divisor.
  // -----------------------------------------------------------------------------------------

  /**
   * The odd part of a day's microseconds, {@code 86,400,000,000 = 2^13 * 10,546,875}: the
   * divisor of the {@code ConstDivide} under {@code CAST(ntz AS DATE)}'s floor division
   * ({@code VarkaNodeCompiler.floorDivLong}, VARKA-338).
   */
  static final long NTZ_DAY_ODD = DateTimeConstants.MICROS_PER_DAY
      >> Long.numberOfTrailingZeros(DateTimeConstants.MICROS_PER_DAY);

  /**
   * The odd part of a week's microseconds, {@code 2^13 * 73,828,125}: the divisor under {@code
   * timestampdiff(WEEK, ...)}'s truncating division (VARKA-671).
   */
  static final long WEEK_ODD = DateTimeConstants.DAYS_PER_WEEK * NTZ_DAY_ODD;

  /**
   * The long-lane constant divisors: every one the {@code TIME} compiler divides by
   * ({@code VarkaTimeCompiler}'s {@code subtractTimes}, {@code timeDiff}, {@code timeTrunc}, the
   * conversions to milliseconds and microseconds, the field extracts and
   * {@code remainderOfSixty}), which are all a long-lane {@code ConstDivide} the compiler builds,
   * -60, which takes the sign branch a positive divisor does not, {@link #NTZ_DAY_ODD} and
   * {@link #WEEK_ODD}.
   * {@code VarkaDivisorProofSuite} holds the list to the compiler (VARKA-496): it fails on a
   * long-lane divisor the coverage rows or the cast matrix compile that is missing here, and on
   * one here that none compiles, -60 apart.
   */
  static final List<Long> LONG_DIVISORS = List.of(
      DateTimeConstants.NANOS_PER_MICROS,
      DateTimeConstants.NANOS_PER_MILLIS,
      DateTimeConstants.NANOS_PER_SECOND,
      DateTimeConstants.NANOS_PER_SECOND * DateTimeConstants.SECONDS_PER_MINUTE,
      DateTimeConstants.NANOS_PER_SECOND * DateTimeConstants.SECONDS_PER_MINUTE
          * DateTimeConstants.MINUTES_PER_HOUR,
      (long) DateTimeConstants.SECONDS_PER_MINUTE,
      -60L,
      NTZ_DAY_ODD,
      WEEK_ODD,
      // CAST(dt AS BIGINT) of a day-time interval ending in MINUTE or HOUR divides microseconds
      // by these under a 2^52 guard (VARKA-332); the SECOND end's 10^6 is above, the DAY end's is
      // the odd part of a day.
      DateTimeConstants.MICROS_PER_MINUTE,
      DateTimeConstants.MICROS_PER_HOUR,
      // extract(SECOND FROM t)'s fraction over TIME(p), the remainder of a second divided by
      // 10^(9 - p) for p from 1 to 8 (VARKA-157 2.3); 10^3 and 10^6 are above.
      100_000_000L,
      10_000_000L,
      100_000L,
      10_000L,
      100L,
      10L,
      // The day split's second division, of a biased remainder in [0, 2D), by the coverage
      // rows' divisors of a day that are not powers of two, which shift: dt / 24, and
      // dt / 1.5's denominator (VARKA-103).
      24L,
      3L,
      // A decimal cast's division by 10^k past 2^52, of the magnitude shifted right by k, by
      // 5^k (VARKA-350): the coverage rows' k = 2, 7 and 9.
      25L,
      78_125L,
      1_953_125L,
      // time_bucket's divisions (VARKA-339): a 15-minute width's remainder of the time of day,
      // 30 days' division of the day, and a seven-hour width's under its window.
      15 * DateTimeConstants.MICROS_PER_MINUTE,
      30L,
      7 * DateTimeConstants.MICROS_PER_HOUR,
      // A BIGINT by a literal (VARKA-30, part 30b1): the coverage rows' divisors. The "any width"
      // statements prove the positive ones a query may name, and a negative one mirrors them.
      7L,
      -7L,
      // A decimal remainder by a literal (VARKA-577), as an integer at the common scale: the
      // coverage rows' 7.5 against a scale of 2 and 7.125.
      750L,
      7_125L);

  /**
   * The divisors of the integral rounding's pre-shift over a {@code BIGINT}
   * ({@code VarkaRoundingCompiler.preShiftForm}, VARKA-344): {@code 5^k} for each scale
   * {@code -k} from -1 to -18, proven in {@code round_divide.smt2} under
   * {@link #dividendBound}. Their dividend is {@code |x| >>> k}, which the guard keeps under
   * 2^52, so the conversion form's behaviour past 2^53 is no fact about them and is not stated.
   */
  static final List<Long> ROUNDING_DIVISORS = roundingDivisors();

  private static List<Long> roundingDivisors() {
    var out = new ArrayList<Long>();
    long five = 1;
    for (int k = 1; k <= 18; k++) {
      five *= 5;
      out.add(five);
    }
    return List.copyOf(out);
  }

  /**
   * The exclusive bound on the dividend's magnitude under which the proofs state the long-lane
   * division by {@code d}: {@code ConstDivide.EXACT_DIVIDEND_BOUND} for the other divisors, and
   * for {@code 5^k} the bound the rounding states to it under the widest guard it builds,
   * {@code preShiftBound(k)} over {@code preShiftGuard(k)}: 2^52 to {@code k = 11},
   * {@code 2^(63 - k) + 1} from {@code k = 12}, where every long is inside the guard. ANSI's
   * tails only narrow the guard, and so the bound.
   */
  static long dividendBound(long d) {
    int k = ROUNDING_DIVISORS.indexOf(d) + 1;
    if (k == 0) {
      return VarkaDivisionNodes.ConstDivide.EXACT_DIVIDEND_BOUND;
    }
    long[] g = VarkaRoundingCompiler.preShiftGuard(k);
    return VarkaRoundingCompiler.preShiftBound(k, g[0], g[1]);
  }

  /**
   * The divisors of {@link #LONG_DIVISORS} that only the day split divides by: their dividend is
   * under twice a day, so where the conversion form first fails past {@code 2^53} is no fact
   * about them, and the rule that finds it does not hold for them.
   */
  private static final List<Long> DAY_SPLIT_DIVISORS = List.of(24L, 3L);

  /**
   * The divisors of {@link #LONG_DIVISORS} that only a decimal cast's magnitude form divides by:
   * their dividend is a magnitude shifted below {@code 2^52}, never near {@code 2^53}, and the
   * rule's first failure past it does not hold for {@code 5^7} and {@code 5^9}.
   */
  private static final List<Long> DECIMAL_SHIFT_DIVISORS = List.of(25L, 78_125L, 1_953_125L);

  /**
   * The divisors of {@link #LONG_DIVISORS} that only a query's literal divides by (VARKA-30 and
   * VARKA-577): their dividend stays below {@code 2^52}, and the rule's first failure past
   * {@code 2^53} does not hold for 7 and 7125, whose division is still exact there.
   */
  private static final List<Long> LITERAL_DIVISORS = List.of(7L, -7L, 7_125L);

  private static final long P52 = 1L << 52;
  private static final long P53 = 1L << 53;

  /**
   * {@code long_divide.smt2}: for every divisor in {@link #LONG_DIVISORS}, both corrected forms
   * {@code VarkaDivisionLowering.emitConstDivide} takes at the long lane are Java's {@code v / d}
   * for every dividend under {@code ConstDivide.EXACT_DIVIDEND_BOUND}; the conversion form is
   * exact to one below the first multiple of {@code d} past 2^53 and wrong there. The form that
   * takes the half first is proven for every divisor it is emitted for ({@link #halfFirst}).
   *
   * <p>Every rounding is the prelude's {@code jdouble.rne} in a named binade, so each check is
   * linear: one check per binade the quotient can fall in, and a check that those binades cover
   * every quotient the dividend's range gives, without which the checks could pass by leaving a
   * quotient out.
   */
  static String longDivide() {
    if (VarkaDivisionNodes.ConstDivide.EXACT_DIVIDEND_BOUND != P52
        || VarkaDivisionLowering.MANTISSA_52 != P52 - 1
        || VarkaDivisionLowering.TWO_52_BITS != 0x433L << 52) {
      throw new IllegalStateException("long_divide.smt2 is stated for a dividend bound of 2^52 "
          + "and the magic form's constants 0x4330000000000000 and 2^52 - 1; restate it");
    }
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The long lane's constant division (VarkaDivisionNodes.ConstDivide) is exact under its
        ; dividend bound, ConstDivide.EXACT_DIVIDEND_BOUND = 2^52, in each of the forms
        ; VarkaDivisionLowering.emitConstDivide emits (VARKA-241). Per lane:
        ;
        ;   the conversion form, emitDoubleDivide:
        ;     double x = (double) v;          L2D
        ;     double q = x / d;               DoubleVector.div
        ;     long r = (long) q;              D2L
        ;
        ;   the magic form, emitMagicDivide, where L2D and D2L do not intrinsify:
        ;     long a = v < 0 ? -v : v;                                masked NEG
        ;     double x = longBitsToDouble(a | 0x4330000000000000L);   or, reinterpretAsDoubles
        ;     double q = (x - 2^52) / |d|;                            sub, div
        ;     double r1 = (q + 2^52) - 2^52;                          add, sub: q to nearest
        ;     double fl = r1 > q ? r1 - 1 : r1;                       compare, masked SUB
        ;     long y = doubleToRawLongBits(fl + 2^52) & (2^52 - 1);   add, reinterpretAsLongs, and
        ;     long r = (v < 0) != (d < 0) ? -y : y;                   masked NEG
        ;
        ;   and under VarkaEmitOptions.longDivide = HALF_FIRST, which the default is at two long
        ;   lanes where L2D does not intrinsify, emitHalfFirstDivide, stated and proven for every
        ;   divisor at the end of this file ("half first").
        ;
        ; Every rounding is jdouble.rne in a named binade, so each check is linear: one check per
        ; binade a quotient can fall in, and one that the binades listed cover every quotient the
        ; dividend's range gives. The conversion form is also exact past the bound, to one below
        ; the first multiple of d above 2^53, and wrong there: the solver confirms the bound both
        ; ways, so the rule that renders it is checked too.
        """);
    out.append(RENDERED);
    divideLemmas(out);
    for (long d : LONG_DIVISORS) {
      long m = Math.abs(d);
      out.append("\n; d = ").append(d).append("\n");
      conversionExact(out, d, m);
      // Where the conversion form first goes wrong past 2^53 is a fact about the TIME divisors,
      // whose dividends reach the bound. The day's odd part is still exact at the dividend the
      // rule renders - both solvers say so - and its caller states a bound near 2^50, as the
      // week's does.
      if (d != NTZ_DAY_ODD && d != WEEK_ODD && !DAY_SPLIT_DIVISORS.contains(d)
          && !DECIMAL_SHIFT_DIVISORS.contains(d) && !LITERAL_DIVISORS.contains(d)) {
        conversionBound(out, d, m);
      }
      magicExact(out, d, m);
    }
    floorDivDay(out);
    truncDivDay(out);
    wholeUnits(out, "the whole days of ts + dt and of timestampdiff", NTZ_DAY_ODD << 13);
    wholeUnits(out, "timestampdiff(WEEK, ...)", WEEK_ODD << 13);
    truncatedTo(out, "HOUR", DateTimeConstants.MICROS_PER_HOUR);
    truncatedTo(out, "MINUTE", DateTimeConstants.MICROS_PER_MINUTE);
    floorDivUnit(out, "unix_millis(ts)", DateTimeConstants.MICROS_PER_MILLIS);
    floorDivUnit(out, "unix_seconds(ts) and CAST(ts AS BIGINT)",
        DateTimeConstants.MICROS_PER_SECOND);
    timeBucket(out);
    anyWidth(out);
    halfFirst(out);
    return out.toString();
  }

  /**
   * {@code VarkaDivisionLowering.emitHalfFirstDivide} for every divisor it is emitted for, the
   * divisor left free (VARKA-699): each step of the lane's arithmetic, and two planted faults the
   * solver must find a model of.
   */
  private static void halfFirst(StringBuilder out) {
    long middle = P52 + P52 / 2;
    long bits = VarkaConversionLowering.MAGIC_BITS;
    out.append("""

        ; Half first: the form with no mask and no conversion, emitHalfFirstDivide (VARKA-699), for
        ; every divisor with 2 <= D = |d| < 2^52. Per lane:
        ;
        ;     long s = v >> 63;                                       ASHR
        ;     long u = (v ^ s) - s;                                   XOR, sub: |v|
        ;     double x = longBitsToDouble(u | 0x4330000000000000L);   or, reinterpretAsDoubles
        ;     double q = ((x - 2^52) - (D - 1) / 2) / D;              sub, sub, div
        ;     double t = q + 1.5 * 2^52;                              add
        ;     long k = doubleToRawLongBits(t) - bits(1.5 * 2^52);     reinterpretAsLongs, sub
        ;     long r = d > 0 ? (k ^ s) - s : s - (k ^ s);             XOR, sub
        ;
        ; Write u = k D + r with 0 <= r < D, and n = 2 u - (D - 1). The magic form's lemma above
        ; gives x - 2^52 = u, and the dividend of the divide is n / 2.
        """);
    check(out, "half first: n is an integer under 2^53 in magnitude, so n / 2 is a double, and k "
        + "is under 2^51", "unsat", List.of(
        "(declare-const u Int) (declare-const D Int) (declare-const k Int) (declare-const kD Int)",
        "(assert (and (<= 0 u) (< u " + P52 + ") (<= 2 D) (< D " + P52 + ")))",
        "; kD is the product k * D, of which D >= 2 is all that is used.",
        "(assert (and (<= 0 k) (<= (* 2 k) kD) (<= kD u)))",
        "(assert (not (and (< (abs (- (* 2 u) (- D 1))) " + P53 + ") (< k " + P52 / 2 + "))))"));
    out.append("""

        ; The quotient q is the double nearest n / 2D. By the first lemma of "any width", with
        ; a = |n| and d = 2D, |q - n / 2D| <= (|n| / 2D) / (2^53 - 1): a negative n mirrors the
        ; positive one, and for n = 0 q is 0. Let q be Q / sd, Q signed. Multiplied
        ; by 2D sd the claim |q - k| < 1/2 is |T - 2C| < W over the products T = 2D Q, C = k D sd,
        ; R = r sd and W = D sd, so it is linear, and it holds for every divisor and binade at
        ; once. It needs D < 2^52: a small dividend of a larger divisor leaves n near -D.
        """);
    check(out, "half first: the rounded quotient is less than a half from k", "unsat", List.of(
        "(declare-const T Int) (declare-const C Int) (declare-const R Int) (declare-const W Int)",
        "(declare-const sd Int) (assert (and (< 0 sd) (<= 0 C)))",
        "(assert (and (<= (* 2 sd) W) (<= W (* " + (P52 - 1) + " sd))))",
        "(assert (and (<= 0 R) (<= R (- W sd)) (<= (+ C R) (* " + (P52 - 1) + " sd))))",
        "(define-fun n () Int (+ (- (* 2 (+ C R)) W) sd))",
        "(assert (<= (* (abs (- T n)) " + (P53 - 1) + ") (abs n)))",
        "(assert (not (< (abs (- T (* 2 C))) W)))"));
    check(out, "half first: with the half left out the rounded quotient can be a half or more "
        + "from k", "sat", List.of(
        "(declare-const T Int) (declare-const C Int) (declare-const R Int) (declare-const W Int)",
        "(declare-const sd Int) (assert (and (< 0 sd) (<= 0 C)))",
        "(assert (and (<= (* 2 sd) W) (<= W (* " + (P52 - 1) + " sd))))",
        "(assert (and (<= 0 R) (<= R (- W sd)) (<= (+ C R) (* " + (P52 - 1) + " sd))))",
        "(define-fun n () Int (* 2 (+ C R)))",
        "(assert (<= (* (abs (- T n)) " + (P53 - 1) + ") (abs n)))",
        "(assert (not (< (abs (- T (* 2 C))) W)))"));
    check(out, "half first: for a dividend up to 2^53 the divide's rounding can use up the "
        + "distance", "sat", List.of(
        "(declare-const T Int) (declare-const C Int) (declare-const R Int) (declare-const W Int)",
        "(declare-const sd Int) (assert (and (< 0 sd) (<= 0 C)))",
        "(assert (and (<= (* 2 sd) W) (<= W (* " + (P52 - 1) + " sd))))",
        "(assert (and (<= 0 R) (<= R (- W sd)) (<= (+ C R) (* " + P53 + " sd))))",
        "(define-fun n () Int (+ (- (* 2 (+ C R)) W) sd))",
        "(assert (<= (* (abs (- T n)) " + (P53 - 1) + ") (abs n)))",
        "(assert (not (< (abs (- T (* 2 C))) W)))"));
    out.append("""

        ; The sum q + 1.5 * 2^52 lies in [2^52, 2^53), where a double is an integer. Its rounding is
        ; M = 1.5 * 2^52 + k + j; ksd and jsd stand for the products k sd and j sd.
        """);
    check(out, "half first: a quotient Q / sd less than a half from k rounds to 1.5 * 2^52 + k",
        "unsat", List.of(
        "(declare-const Q Int) (declare-const sd Int) (declare-const k Int) (declare-const M Int)",
        "(declare-const ksd Int) (declare-const j Int) (declare-const jsd Int)",
        "(assert (and (< 0 sd) (<= 0 k) (< k " + P52 / 2 + ") (<= 0 ksd)))",
        "(assert (<= ksd (* " + (P52 / 2 - 1) + " sd)))",
        "(assert (< (abs (- (* 2 Q) (* 2 ksd))) sd))",
        "; The sum is a / sd.",
        "(define-fun a () Int (+ (* " + middle + " sd) Q))",
        "(assert (= M (+ " + middle + " k j)))",
        "(assert (and (=> (<= 1 j) (<= sd jsd)) (=> (<= j (- 1)) (<= jsd (- sd)))))",
        "; jdouble.rne at sn = sd = 1 with M sd written as its product, as weak as at an even M.",
        "(define-fun Msd () Int (+ (* " + middle + " sd) ksd jsd))",
        "(assert (and (<= (- (* 4 Msd) (* 2 sd)) (* 4 a)) (<= (* 4 a) (+ (* 4 Msd) (* 2 sd)))))",
        "(assert (not (and (= j 0) (<= (* " + P52 + " sd) a) (< a (* " + P53 + " sd)))))"));
    check(out, "half first: the bits of 1.5 * 2^52 + k less those of 1.5 * 2^52 are k", "unsat",
        List.of("(declare-const k Int) (assert (and (<= 0 k) (< k " + P52 / 2 + ")))",
        "(assert (not (and (= (jdouble.bits " + middle + " 0) " + bits + ")",
        "  (= (jlong.sub (jdouble.bits (+ " + middle + " k) 0) " + bits + ") k))))"));
    check(out, "half first: the sign word gives |v|, and puts the sign of v / d on k, for either "
        + "sign of d", "unsat", List.of(
        "(declare-const v Int) (declare-const k Int) (declare-const negative Bool)",
        "(assert (and (< (abs v) " + P52 + ") (<= 0 k) (<= k (abs v))))",
        "(define-fun s () Int (jlong.shr v 63))",
        "(define-fun xor.s ((x Int)) Int (ite (= s 0) x (jlong.not x)))",
        "(define-fun r () Int (ite negative (jlong.sub s (xor.s k)) (jlong.sub (xor.s k) s)))",
        "(assert (not (and (or (= s 0) (= s (- 1))) (= (jlong.sub (xor.s v) s) (abs v))",
        "  (= r (ite (= (< v 0) negative) k (- k))))))"));
  }

  /**
   * The bounded divisions of {@code VarkaTimeCompiler.bucketStart} for every width, the divisor
   * {@code d} left free: the double nearest {@code a / d} floors to the integer quotient, in both
   * forms, and {@code floorDivBounded}'s moved dividend stays under the bound its node states.
   */
  private static void anyWidth(StringBuilder out) {
    out.append("""

        ; Any width. jdouble.rne uses b and sn only as the product S = d * sn, so one check with S
        ; and sd free covers every divisor and binade. A negative dividend mirrors the positive one
        ; in both forms, and 0 gives 0.0.
        """);
    var rounded = List.of("(declare-const a Int) (declare-const S Int) (declare-const sd Int)",
        "(declare-const M Int)", "(assert (and (< 0 a) (< 0 S) (< 0 sd)))",
        "(assert (jdouble.rne a S M 1 sd))");
    for (long[] half : new long[][] {{P53 - 1, 0}, {2 * P53, 1}}) {
      var error = new ArrayList<>(rounded);
      error.add("(assert (not (<= (* (abs (- (* M S) (* a sd))) " + half[0] + ") (* a sd))))");
      check(out, "any width: the double nearest a / d is within (a / d) / " + half[0] + " of it",
          half[1] == 0 ? "unsat" : "sat", error);
    }
    // N / sd is the rounded quotient, N = M * sn, so the bound above reads |N d - a sd|.
    String error = "(<= (* (abs (- (* N d) (* a sd))) " + (P53 - 1) + ") (* a sd))";
    for (long under : new long[] {P52, 2 * P53}) {
      var steps = new ArrayList<>(List.of(
          "(declare-const a Int) (declare-const d Int) (declare-const q Int)",
          "(declare-const r Int) (declare-const N Int) (declare-const sd Int)",
          "(assert (and (< a " + under + ") (<= 0 q) (< 0 r) (< r d) (< 0 sd)))",
          "(assert (= a (+ (* q d) r)))", "(assert " + error + ")",
          "(assert (not (and (<= (* q sd) N) (< N (* (+ q 1) sd)))))"));
      if (under > P52) {
        // Given rather than searched for: cvc5 does not find the model.
        steps.add("(assert (and (= d 2) (= r 1) (= q " + (P53 - 1) + ")))");
      }
      check(out, "any width: for a = q d + r < " + under + " with 0 < r < d, a double that close "
          + "to a / d floors to q", under == P52 ? "unsat" : "sat", steps);
    }
    check(out, "any width: where d divides a, a / d rounds as the integer q does, which the lemma "
        + "above keeps: jdouble.rne compares products that both carry d > 0", "unsat", List.of(
        "(declare-const x Int) (declare-const y Int) (declare-const d Int) (assert (< 0 d))",
        "(assert (not (and (= (<= (* x d) (* y d)) (<= x y)) (= (< (* x d) (* y d)) (< x y)))))"));
    // A quotient below 2^52 of a / d with a, d < 2^52 is Mq * 2^-k for a k in [1, 104].
    for (int k = 1; k <= 104; k++) {
      BigInteger p = BigInteger.ONE.shiftLeft(k);
      check(out, "any width: the magic form floors a quotient in binade 2^-" + k, "unsat", List.of(
          "(declare-const Mq Int) (declare-const Ms Int) (declare-const s Int)",
          "(assert (jdouble.M.in Mq))", magicFloor(p),
          "(assert (not (and (= y fl) (<= (* fl " + p + ") Mq) (< Mq (* (+ fl 1) " + p + ")))))"));
    }
    // floorDivBounded: x moved down by d - 1 where negative, then divided truncating.
    for (int past : new int[] {0, 1}) {
      check(out, "any width: floorDivBounded over |x| <= bound - d" + (past == 0 ? "" : " + 1")
          + " keeps the moved dividend under the bound, and its truncating quotient is k = "
          + "floorDiv(x, d)", past == 0 ? "unsat" : "sat", List.of(
          "(declare-const x Int) (declare-const d Int) (declare-const bound Int)",
          "(declare-const k Int) (declare-const m Int)",
          "(assert (and (< 0 d) (<= bound " + P52 + ")))",
          "(assert (and (<= (- d (+ bound " + past + ")) x) (<= x (- (+ bound " + past + ") d))))",
          "(assert (and (= x (+ (* k d) m)) (<= 0 m) (< m d)))",
          "(define-fun v () Int (jlong.add x (ite (= (jlong.shr x 63) (- 1)) (- 1 d) 0)))",
          "(assert (not (and (< (abs v) bound) (ite (>= v 0)",
          "  (and (<= (* k d) v) (< v (* (+ k 1) d)))",
          "  (and (< (* (- k 1) d) v) (<= v (* k d)))))))"));
    }
    long day = DateTimeConstants.MICROS_PER_DAY;
    long magnitude = -Math.floorDiv(Long.MIN_VALUE, day) + 1;
    check(out, "any width: a width of n whole days divides a day count within the bound it "
        + "states, " + magnitude + " + n - 1, itself within 2^52", "unsat", List.of(
        "(declare-const x Int) (declare-const n Int)",
        "(assert (and (jlong.in x) (<= 2 n) (<= n " + Long.MAX_VALUE / day + ")))",
        "(define-fun bound () Int (+ " + magnitude + " n (- 1)))",
        "(assert (not (and (<= bound " + P52 + ") (<= (abs (jlong.floorDiv x " + day + ")) "
            + "(- bound n)))))"));
  }

  /**
   * The constants both division files are stated for, the prelude, and their two lemmas: an
   * integer up to 2^53 rounds to itself, and the magic form's OR is disjoint below 2^52.
   */
  private static void divideLemmas(StringBuilder out) {
    out.append("""

        ; Lemma: an integer n with 0 < n <= 2^53 rounds to itself - L2D of it, and any sum or
        ; difference whose exact value it is. The checks below write such a value without its
        ; rounding.
        """);
    for (int j = 0; j <= 53; j++) {
      long[] s = {j >= 52 ? 1L << (j - 52) : 1, j >= 52 ? 1 : 1L << (52 - j)};
      check(out, "an integer in [2^" + j + ", 2^" + (j + 1) + ") rounds to itself", "unsat",
          List.of("(declare-const n Int)", "(declare-const M Int)",
              "(assert (and (<= " + (1L << j) + " n) (<= n " + Math.min((1L << (j + 1)) - 1, P53)
                  + ")))",
              "(assert (jdouble.rne n 1 M " + s[0] + " " + s[1] + "))",
              "(assert (not (= (* M " + s[0] + ") (* n " + s[1] + "))))"));
    }
    out.append("""

        ; Lemma: the magic form's OR is disjoint below 2^52, so the bits read back are 2^52 + a
        ; in 2^52's binade.
        """);
    check(out, "a | 0x4330000000000000L read as a double is 2^52 + a for 0 <= a < 2^52", "unsat",
        List.of("(declare-const a Int)", "(assert (and (<= 0 a) (< a " + P52 + ")))",
            "(define-fun xb () Int (jlong.or.disjoint a " + VarkaDivisionLowering.TWO_52_BITS
                + "))",
            "(assert (not (and (= (jdouble.fromBits.E xb) 0) (= (jdouble.fromBits.M xb) (+ "
                + P52 + " a)))))"));
  }

  /**
   * {@code round_divide.smt2}: for each of the {@link #ROUNDING_DIVISORS} {@code 5^k}, both forms
   * of {@code long_divide.smt2} are Java's {@code v / 5^k} for every {@code |v|} under
   * {@link #dividendBound}, the bound the rounding states to the division (VARKA-344). A file of
   * its own so that {@code dev/varka_prove.sh --lint} runs it beside the others.
   */
  static String roundDivide() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The long lane's constant division by 5^k, the integral rounding's pre-shift
        ; (VarkaRoundingCompiler.preShiftForm, VARKA-344): Q = t / 5^k over t = |x| >>> k, a
        ; ConstDivide told t < preShiftBound(k, lo, hi). Over the widest guard the rounding
        ; builds, preShiftGuard(k), that bound is 2^52 to k = 11 and 2^(63 - k) + 1 from k = 12;
        ; ANSI's tails only narrow the guard. Per divisor both forms of long_divide.smt2, whose
        ; header shows them, are v / 5^k for every 0 < |v| under that bound, one check per
        ; binade the quotient can fall in there, and one that the binades listed cover every
        ; quotient. long_round.smt2 proves the guard keeps t under the bound the compiler states.
        """);
    out.append(RENDERED);
    divideLemmas(out);
    for (long d : ROUNDING_DIVISORS) {
      long bound = dividendBound(d);
      out.append("\n; d = ").append(d).append(", |v| < ").append(bound).append("\n");
      conversionExact(out, d, d, bound);
      magicExact(out, d, d, bound);
    }
    return out.toString();
  }

  /**
   * {@code CAST(ntz AS DATE)}'s floor division by a day's microseconds, as
   * {@code VarkaNodeCompiler.floorDivLong} builds it (VARKA-338): {@code y = x >> 13}, then
   * {@code y' = y + ((y >> 63) & (1 - m))} with {@code m} the odd part, then the truncating
   * {@code y' / m}. Over every long {@code x} it is {@code Math.floorDiv(x, 86.4e9)}, its dividend
   * {@code y'} is under the bound the compiler states to {@code ConstDivide}, which the checks
   * above prove the division exact under, and its quotient fits an int, so the narrowing to a
   * {@code DATE} is exact. The integer identity only: the shift and the AND are the prelude's
   * Java operators. The time of day of an NTZ count, {@code x - q * day} with a wrapping product,
   * is {@code Math.floorMod(x, day)} for every long (VARKA-340).
   */
  private static void floorDivDay(StringBuilder out) {
    long day = DateTimeConstants.MICROS_PER_DAY;
    int k = Long.numberOfTrailingZeros(day);
    long m = NTZ_DAY_ODD;
    long bound = (1L << (63 - k)) + m;
    out.append("\n; CAST(ntz AS DATE): floorDiv(x, ").append(day).append(") = (y' / ").append(m)
        .append("), y = x >> ").append(k).append(", y' = y + ((y >> 63) & ").append(1 - m)
        .append(")\n");
    check(out, "a long shifted right by 63 is -1 where it is negative and 0 elsewhere", "unsat",
        List.of("(declare-const y Int)", "(assert (jlong.in y))",
            "(assert (not (= (jlong.shr y 63) (ite (< y 0) (- 1) 0))))"));
    // The AND of -1 or 0 with a constant is the constant or 0: the product below.
    var steps = List.of("(declare-const x Int)", "(assert (jlong.in x))",
        "(define-fun y () Int (jlong.shr x " + k + "))",
        "(define-fun y1 () Int (jlong.add y (* (- (jlong.shr y 63)) " + lit(1 - m) + ")))",
        "(define-fun q () Int (jlong.div y1 " + m + "))");
    var identity = new ArrayList<>(steps);
    identity.add("(assert (not (= q (jlong.floorDiv x " + day + "))))");
    check(out, "it is Math.floorDiv(x, " + day + ") for every long x", "unsat", identity);
    var bounded = new ArrayList<>(steps);
    bounded.add("(assert (not (< (abs y1) " + bound + ")))");
    check(out, "its dividend y' is under " + bound + ", the bound the compiler states, which is "
        + "at most 2^52", "unsat", bounded);
    var fits = new ArrayList<>(steps);
    fits.add("(assert (not (and (<= " + lit(Long.MIN_VALUE / day - 1) + " q) (<= q "
        + Long.MAX_VALUE / day + "))))");
    check(out, "its quotient is a day in [" + (Long.MIN_VALUE / day - 1) + ", "
        + Long.MAX_VALUE / day + "], which an int holds", "unsat", fits);
    // The remainder (VARKA-340): the time of day of an NTZ count, x - q * day in the long's
    // wrapping arithmetic, as VarkaNodeCompiler.microsOfDay builds it. The quotient is the floor
    // division the identity above proves it is, so the claim is stated over it, which is linear.
    var floorQuotient = List.of("(declare-const x Int)", "(assert (jlong.in x))",
        "(define-fun q () Int (jlong.floorDiv x " + day + "))");
    var remainder = new ArrayList<>(floorQuotient);
    remainder.add("(define-fun r () Int (jlong.sub x (jlong.mul q " + day + ")))");
    var floorMod = new ArrayList<>(remainder);
    floorMod.add("(assert (not (= r (jlong.floorMod x " + day + "))))");
    check(out, "the count less its day times " + day + ", in the long's wrapping arithmetic, is "
        + "Math.floorMod(x, " + day + ") for every long x", "unsat", floorMod);
    var inDay = new ArrayList<>(remainder);
    inDay.add("(assert (not (and (<= 0 r) (< r " + day + "))))");
    check(out, "and it lies in [0, " + day + ")", "unsat", inDay);
    var unwrapped = new ArrayList<>(floorQuotient);
    unwrapped.add("(assert (not (= (* q " + day + ") (jlong.mul q " + day + "))))");
    check(out, "the product q * " + day + " wraps for some long, at the lowest day", "sat",
        unwrapped);
    if (bound > P52) {
      throw new IllegalStateException("the floor division's dividend bound " + bound
          + " is past ConstDivide's 2^52");
    }
  }

  /**
   * {@code CAST(dt AS BIGINT)} of a DAY-ended interval: Java's truncating {@code x / day} as
   * {@code VarkaNodeCompiler.truncDivLong} builds it (VARKA-332), the floor division of the
   * previous section over {@code x + ((x >> 63) & (day - 1))}. The bias cannot overflow, and the
   * floor division of the biased dividend is the truncating quotient of {@code x} for every long.
   * The floor division's own exactness is the previous section's.
   */
  private static void truncDivDay(StringBuilder out) {
    long day = DateTimeConstants.MICROS_PER_DAY;
    out.append("\n; CAST(dt AS BIGINT), DAY end: x / ").append(day)
        .append(" = floorDiv(x + ((x >> 63) & ").append(day - 1).append("), ").append(day)
        .append(")\n");
    var steps = List.of("(declare-const x Int)", "(assert (jlong.in x))",
        "(define-fun b () Int (* (- (jlong.shr x 63)) " + lit(day - 1) + "))");
    var fits = new ArrayList<>(steps);
    fits.add("(assert (not (jlong.in (+ x b))))");
    check(out, "the bias leaves x + b a long", "unsat", fits);
    var identity = new ArrayList<>(steps);
    identity.add("(assert (not (= (jlong.floorDiv (+ x b) " + day + ") (jlong.div x " + day
        + "))))");
    check(out, "it is Java's x / " + day + " for every long x", "unsat", identity);
    var wrong = new ArrayList<>(steps);
    wrong.add("(assert (not (= (jlong.floorDiv x " + day + ") (jlong.div x " + day + "))))");
    check(out, "without the bias the floor division is not the truncating one", "sat", wrong);
    // The planted fault of VARKA-103 3.7 (VarkaEmitOptions.IntervalFault.DAY_BY_MAGNITUDE): the
    // floor of the magnitude (x ^ s) - s, s = x >> 63, with the sign put back the same way. The
    // magnitude wraps at Long.MIN_VALUE, the one long where the form is wrong.
    var magnitude = new ArrayList<>(steps);
    magnitude.add("(define-fun s () Int (jlong.shr x 63))");
    magnitude.add("(define-fun q () Int (jlong.floorDiv (jlong.sub (ite (= s 0) x (jlong.not x)) "
        + "s) " + day + "))");
    magnitude.add("(assert (not (= (jlong.sub (ite (= s 0) q (jlong.not q)) s) (jlong.div x "
        + day + "))))");
    check(out, "the magnitude form by an arithmetic shift is not the truncating one", "sat",
        magnitude);
    magnitude.add("(assert (not (= x " + lit(Long.MIN_VALUE) + ")))");
    check(out, "and Long.MIN_VALUE is the only long where it differs", "unsat", magnitude);
  }

  /**
   * The whole days or weeks of an interval as {@code VarkaNodeCompiler.wholeUnitsOf} builds them:
   * {@code ((x + ((x >> 63) & (2^k - 1))) >> k) / m} for a {@code unit} of {@code 2^k * m}
   * microseconds. That the division by {@code m} is exact under its bound is stated above.
   */
  private static void wholeUnits(StringBuilder out, String sql, long unit) {
    int k = Long.numberOfTrailingZeros(unit);
    long m = unit >> k;
    long low = (1L << k) - 1;
    long bound = (1L << (63 - k)) + 1;
    out.append("\n; ").append(sql).append(": x / ").append(unit)
        .append(" = ((x + ((x >> 63) & ").append(low).append(")) >> ").append(k).append(") / ")
        .append(m).append("\n");
    var steps = List.of("(declare-const x Int)", "(assert (jlong.in x))",
        "(define-fun b () Int (* (- (jlong.shr x 63)) " + low + "))",
        "(define-fun y () Int (jlong.shr (+ x b) " + k + "))");
    var fits = new ArrayList<>(steps);
    fits.add("(assert (not (jlong.in (+ x b))))");
    check(out, "the small bias of a unit of " + unit + " leaves x + b a long", "unsat", fits);
    var identity = new ArrayList<>(steps);
    identity.add("(assert (not (= (jlong.div y " + m + ") (jlong.div x " + unit
        + "))))");
    check(out, "the shift and the division are Java's x / " + unit + " for every long x", "unsat",
        identity);
    var bounded = new ArrayList<>(steps);
    bounded.add("(assert (not (< (abs y) " + bound + ")))");
    check(out, "the shifted dividend of x / " + unit + " is under " + bound
        + ", the bound the compiler states", "unsat", bounded);
    var wrong = List.of("(declare-const x Int)", "(assert (jlong.in x))",
        "(assert (not (= (jlong.div (jlong.shr x " + k + ") " + m + ") (jlong.div x "
            + unit + "))))");
    check(out, "without the small bias they are not x / " + unit, "sat", wrong);
  }

  /**
   * The cast of a day-time interval to an HOUR or a MINUTE end, {@code x - x % unit} by Java's
   * remainder, as {@code VarkaTimeCompiler.truncatedTo} builds it: the whole days {@code q},
   * whose quotient the section before states, then the whole units {@code p} of the rest. A DAY
   * end is the first product alone. The identity is stated on the quotients, since a day is
   * {@code k} units, and the wrapping operations apart from it: the two in one check are past
   * cvc5, which the linters' job runs on this file.
   */
  private static void truncatedTo(StringBuilder out, String field, long unit) {
    long day = DateTimeConstants.MICROS_PER_DAY;
    long k = day / unit;
    out.append("\n; CAST(dt AS INTERVAL ").append(field).append("): x - x % ").append(unit)
        .append(" = q * ").append(day).append(" + p * ").append(unit).append(", q = x / ")
        .append(day).append(", p = (x - q * ").append(day).append(") / ").append(unit)
        .append(";\n; a day is ").append(k).append(" units, so it is q * ").append(k)
        .append(" + p = x / ").append(unit).append(" where nothing wraps\n");
    var steps = List.of("(declare-const x Int)", "(assert (jlong.in x))",
        "(define-fun q () Int (jlong.div x " + day + "))",
        "(define-fun r () Int (- x (* q " + day + ")))",
        "(define-fun p () Int (jlong.div r " + unit + "))");
    var bounded = new ArrayList<>(steps);
    bounded.add("(assert (not (and (jlong.in (* q " + day + ")) (< (abs r) " + day + "))))");
    check(out, field + ": the days are a long and the rest is under a day, the bound the "
        + "compiler states", "unsat", bounded);
    var identity = new ArrayList<>(steps);
    identity.add("(assert (not (= (+ (* q " + k + ") p) (jlong.div x " + unit + "))))");
    check(out, field + ": the units of the days and of the rest are x / " + unit
        + " for every long x", "unsat", identity);
    var inRange = new ArrayList<>(steps);
    inRange.add("(assert (not (and (jlong.in (* p " + unit + ")) (jlong.in (+ (* q " + day
        + ") (* p " + unit + "))))))");
    check(out, field + ": neither the product of the rest nor the sum wraps", "unsat", inRange);
    var floored = List.of("(declare-const x Int)", "(assert (jlong.in x))",
        "(assert (not (= (- x (jlong.floorMod x " + unit + ")) (- x (jlong.rem x " + unit
            + ")))))");
    check(out, field + ": rounding down is not the cast, which rounds toward zero", "sat",
        floored);
  }

  /**
   * {@code Math.floorDiv(x, unit)} as {@code VarkaNodeCompiler.floorDivUnit} builds it, for the
   * expression {@code sql}. The shifted count {@code x >> k} is past {@code ConstDivide}'s range,
   * so it is cut into a high part {@code h} and 32 low bits {@code l}, and only
   * {@code s = h * B + l + K * m} is divided, which is non-negative and under the bound the
   * compiler states. The steps are the wrapping operators of the prelude, so that nothing wraps is
   * part of each claim. That both forms of the division by the odd part {@code m} are exact there
   * is {@code decimal_divide.smt2}'s, a power of five.
   */
  private static void floorDivUnit(StringBuilder out, String sql, long unit) {
    int k = Long.numberOfTrailingZeros(unit);
    long m = unit >> k;
    long low = 1L << 32;
    long a = low / m;
    long b = low % m;
    long bias = 1L << (31 - k);
    long bound = bias * (b + m) + low;
    out.append("\n; ").append(sql).append(": floorDiv(x, ").append(unit).append(") = h * ")
        .append(a).append(" + s / ").append(m).append(" - ").append(bias).append(", h = x >> ")
        .append(k + 32).append(", s = h * ").append(b).append(" + l + ").append(bias * m)
        .append(", l the low 32 bits of x >> ").append(k).append("\n");
    var parts = List.of("(declare-const x Int)", "(assert (jlong.in x))",
        "(define-fun h () Int (jlong.shr x " + (k + 32) + "))",
        "(define-fun l () Int (jlong.and.low (jlong.shr x " + k + ") " + low + "))");
    var cut = new ArrayList<>(parts);
    cut.add("(assert (not (and (= (jlong.shr x " + k + ") (+ (* h " + low + ") l)) (<= 0 l) (< l "
        + low + ") (<= " + lit(-bias) + " h) (< h " + bias + "))))");
    check(out, "the high part and the low 32 bits are the shifted count, the high part in ["
        + -bias + ", " + bias + ")", "unsat", cut);
    var steps = new ArrayList<>(parts);
    steps.add("(define-fun s () Int (jlong.add (jlong.add (jlong.mul h " + b + ") l) " + bias * m
        + "))");
    steps.add("(assert (not (and (<= 0 s) (< s " + bound + "))))");
    check(out, "the dividend s lies in [0, " + bound + "), the bound the compiler states",
        "unsat", steps);
    // The identity in two linear steps, which cvc5 does not find in one.
    check(out, "the units are the shifted count floor-divided by " + m + ", for every long x",
        "unsat", List.of("(declare-const x Int)", "(assert (jlong.in x))",
            "(assert (not (= (jlong.floorDiv (jlong.shr x " + k + ") " + m + ") (jlong.floorDiv x "
                + unit + "))))"));
    check(out, "and h * " + a + " + s / " + m + " - " + bias + " is that quotient, for every high "
        + "part and low bits", "unsat",
        List.of("(declare-const h Int)", "(declare-const l Int)",
            "(assert (and (<= " + lit(-bias) + " h) (< h " + bias + ")))",
            "(assert (and (<= 0 l) (< l " + low + ")))",
            "(define-fun s () Int (jlong.add (jlong.add (jlong.mul h " + b + ") l) " + bias * m
                + "))",
            "(define-fun q () Int (jlong.add (jlong.mul h " + a + ") (jlong.sub (jlong.div s "
                + m + ") " + bias + ")))",
            "(assert (not (= q (jlong.floorDiv (+ (* h " + low + ") l) " + m + "))))"));
    var unbiased = new ArrayList<>(parts);
    unbiased.add("(define-fun q () Int (jlong.add (jlong.mul h " + a + ") (jlong.div (jlong.add "
        + "(jlong.mul h " + b + ") l) " + m + ")))");
    unbiased.add("(assert (not (= q (jlong.floorDiv x " + unit + "))))");
    check(out, "without the bias the truncating division is not the floor", "sat", unbiased);
  }

  /**
   * {@code time_bucket}'s remainder {@code r = floorMod(x, b)} of the difference {@code x} of an
   * NTZ count and the origin, in the three forms {@code VarkaTimeCompiler.bucketStart} builds
   * (VARKA-339, {@code VARKA-339.md} 2.5), each at sample widths (15 minutes, seven hours, and
   * 7, 30 and 365 days) and the integer identity only; the divisions are exact by the sections'
   * above where the width's divisor is in {@code LONG_DIVISORS}, and by {@code ConstDivide}'s
   * bound otherwise. A width that divides a day: the time of day
   * {@code r1 = floorMod(x, D)} (proven above) less its truncating quotient by {@code b} times
   * {@code b}. Whole days {@code n}: the day {@code q1 = floorDiv(x, D)} moved down by
   * {@code n - 1} when negative, so the truncating division by {@code n} is
   * {@code floorDiv(x, n * D)}, its dividend under the bound the compiler states, and the
   * remainder {@code x - k * n * D} in wrapping arithmetic. Any other width: the difference inside
   * the window {@code +-(2^52 - b)}, moved down by {@code b - 1} when negative and so still under
   * {@code 2^52}, which one past the window is not. The start's checked {@code x - r} is then
   * {@code floorDiv(x, b) * b} as an integer, so it overflows where Spark's {@code multiplyExact}
   * does.
   */
  private static void timeBucket(StringBuilder out) {
    long day = DateTimeConstants.MICROS_PER_DAY;
    out.append("\n; time_bucket: r = floorMod(x, b), x = t - o, in the three forms of "
        + "VarkaTimeCompiler.bucketStart\n");
    long quarter = 15 * DateTimeConstants.MICROS_PER_MINUTE;
    // Two lemmas, each linear: the steps over the time of day, a value in [0, D) as proven
    // above, wrap nowhere; and floorMod(floorMod(x, D), b) = floorMod(x, b) where b divides D.
    check(out, "a width of " + quarter + " dividing a day: over a time of day r1 in [0, " + day
        + "), r1 - (r1 / " + quarter + ") * " + quarter + " in the long's arithmetic is "
        + "floorMod(r1, " + quarter + ")", "unsat",
        List.of("(declare-const r1 Int)", "(assert (and (<= 0 r1) (< r1 " + day + ")))",
            "(define-fun r () Int (jlong.sub r1 (jlong.mul (jlong.div r1 " + quarter + ") "
                + quarter + ")))",
            "(assert (not (= r (jlong.floorMod r1 " + quarter + "))))"));
    check(out, "and floorMod(floorMod(x, " + day + "), " + quarter + ") is floorMod(x, "
        + quarter + ") for every long x", "unsat",
        List.of("(declare-const x Int)", "(assert (jlong.in x))",
            "(assert (not (= (jlong.floorMod (jlong.floorMod x " + day + ") " + quarter + ") "
                + "(jlong.floorMod x " + quarter + "))))"));
    long magnitude = -Math.floorDiv(Long.MIN_VALUE, day) + 1;
    for (long n : List.of(7L, 30L, 365L)) {
      var steps = List.of("(declare-const x Int)", "(assert (jlong.in x))",
          "(define-fun q1 () Int (jlong.floorDiv x " + day + "))",
          "(define-fun y () Int (jlong.add q1 (* (- (jlong.shr q1 63)) " + lit(1 - n) + ")))",
          "(define-fun k () Int (jlong.div y " + n + "))");
      var quotient = new ArrayList<>(steps);
      quotient.add("(assert (not (= k (floor.div x " + n * day + "))))");
      check(out, n + " whole days: the day's truncating quotient by " + n + ", moved down when "
          + "negative, is floorDiv(x, " + n * day + ") for every long x", "unsat", quotient);
      var bounded = new ArrayList<>(steps);
      bounded.add("(assert (not (< (abs y) " + (magnitude + n - 1) + ")))");
      check(out, "its dividend is under " + (magnitude + n - 1) + ", the bound the compiler "
          + "states", "unsat", bounded);
      // Over the floor quotient the first check proves k is, which keeps the claim linear.
      var remainder = new ArrayList<>(List.of("(declare-const x Int)", "(assert (jlong.in x))",
          "(define-fun k () Int (jlong.floorDiv x " + n * day + "))"));
      remainder.add("(assert (not (= (jlong.sub x (jlong.mul k " + n * day + ")) "
          + "(jlong.floorMod x " + n * day + "))))");
      check(out, "and x - k * " + n * day + ", in the long's wrapping arithmetic, is floorMod(x, "
          + n * day + ")", "unsat", remainder);
    }
    long b = 7 * DateTimeConstants.MICROS_PER_HOUR;
    long window = VarkaDivisionNodes.ConstDivide.EXACT_DIVIDEND_BOUND - b;
    var steps = List.of("(declare-const x Int)", "(assert (jlong.in x))",
        "(define-fun y () Int (jlong.add x (* (- (jlong.shr x 63)) " + lit(1 - b) + ")))",
        "(define-fun k () Int (jlong.div y " + b + "))",
        "(define-fun r () Int (jlong.sub x (jlong.mul k " + b + ")))");
    var inWindow = new ArrayList<>(steps);
    inWindow.add("(assert (<= (abs x) " + window + "))");
    var under = new ArrayList<>(inWindow);
    under.add("(assert (not (< (abs y) " + P52 + ")))");
    check(out, "a width of " + b + ": inside the window +-" + window + " the moved difference "
        + "is under 2^52", "unsat", under);
    var floorMod = new ArrayList<>(inWindow);
    floorMod.add("(assert (not (and (= k (floor.div x " + b + ")) (= r (jlong.floorMod x " + b
        + ")))))");
    check(out, "and its quotient and remainder are floorDiv and floorMod by " + b, "unsat",
        floorMod);
    var past = new ArrayList<>(steps);
    past.add("(assert (= x " + lit(-window - 1) + "))");
    past.add("(assert (not (< (abs y) " + P52 + ")))");
    check(out, "one past the window the moved difference reaches 2^52", "sat", past);
  }

  /** The conversion form, for every {@code 0 < |v| < 2^53}: one check per quotient binade. */
  static void conversionExact(StringBuilder out, long d, long m) {
    conversionExact(out, d, m, P53);
  }

  /**
   * The conversion form, for every {@code 0 < |v| < bound}, {@code bound <= 2^53}: one check per
   * quotient binade.
   */
  static void conversionExact(StringBuilder out, long d, long m, long bound) {
    int kLo = binade(BigInteger.valueOf(bound - 1), BigInteger.valueOf(m)) - 1;
    int kHi = binade(BigInteger.ONE, BigInteger.valueOf(m));
    String under = bounded(bound);
    check(out, "d = " + d + ": the conversion form's quotients for 0 < v < " + under
        + " lie in binades 2^-" + (kLo + 1) + " to 2^-" + kHi, "unsat", List.of(
        "(declare-const v Int)", "(assert (and (<= 1 v) (< v " + bound + ")))",
        "(assert (not " + inBinades("v", m, kLo + 1, kHi) + "))"));
    for (int k = kLo; k <= kHi; k++) {
      String[] s = scale(-k);
      check(out, "d = " + d + ": the conversion form is v / d for 0 < |v| < " + under
          + ", quotient in binade 2^-" + k, "unsat", List.of(
          "(declare-const v Int)", "(declare-const M Int)", "(declare-const r Int)",
          "(assert (and (< 0 (abs v)) (< (abs v) " + bound + ")))",
          "; L2D leaves v as it is (the lemma); |v| / |d| rounds to M * 2^-" + k
              + "; D2L truncates it",
          "(assert (jdouble.rne (abs v) " + m + " M " + s[0] + " " + s[1] + "))",
          "(assert (jdouble.d2l.mag r M " + s[0] + " " + s[1] + "))",
          "(assert (not (= " + signed("r", d) + " (jlong.div v " + lit(d) + "))))"));
    }
    check(out, "d = " + d + ": both forms take 0 to 0", "unsat",
        List.of("(assert (not (= 0 (jlong.div 0 " + lit(d) + "))))"));
  }

  /** A dividend bound as the checks name it: 2^52 or 2^53 by its power, any other in full. */
  private static String bounded(long bound) {
    return bound == P52 ? "2^52" : bound == P53 ? "2^53" : Long.toString(bound);
  }

  /**
   * The conversion form past the bound: exact for {@code 2^53 <= |v| < B} and wrong at
   * {@code |v| = B}, where B is one less than the first multiple of {@code |d|} above 2^53. L2D
   * rounds there, into 2^53's binade or onto 2^54.
   */
  private static void conversionBound(StringBuilder out, long d, long m) {
    long b = (P53 / m + 1) * m - 1;
    int kLo = binade(BigInteger.valueOf(P53).shiftLeft(1), BigInteger.valueOf(m)) - 1;
    int kHi = binade(BigInteger.valueOf(P53), BigInteger.valueOf(m));
    String l2d = "(assert (or (and (jdouble.rne (abs v) 1 Mx 2 1) (= X (* 2 Mx))) "
        + "(and (jdouble.rne (abs v) 1 Mx 4 1) (= X (* 4 Mx)))))";
    var branches = new ArrayList<String>();
    for (int k = kLo; k <= kHi; k++) {
      String[] s = scale(-k);
      branches.add("(and (jdouble.rne X " + m + " M " + s[0] + " " + s[1]
          + ") (jdouble.d2l.mag r M " + s[0] + " " + s[1] + "))");
    }
    String rounds = "(assert (or " + String.join("\n  ", branches) + "))";
    var decl = List.of("(declare-const v Int)", "(declare-const Mx Int)", "(declare-const X Int)",
        "(declare-const M Int)", "(declare-const r Int)");
    check(out, "d = " + d + ": the conversion form's quotients for 2^53 <= |v| <= 2^54 lie in "
        + "binades 2^-" + (kLo + 1) + " to 2^-" + kHi, "unsat", List.of("(declare-const X Int)",
        "(assert (and (<= " + P53 + " X) (<= X " + 2 * P53 + ")))",
        "(assert (not " + inBinades("X", m, kLo + 1, kHi) + "))"));
    var exact = new ArrayList<>(decl);
    exact.add("(assert (and (<= " + P53 + " (abs v)) (< (abs v) " + b + ")))");
    exact.add(l2d);
    exact.add(rounds);
    exact.add("(assert (not (= " + signed("r", d) + " (jlong.div v " + lit(d) + "))))");
    check(out, "d = " + d + ": the conversion form is v / d for 2^53 <= |v| < " + b
        + ", one less than the first multiple of |d| past 2^53", "unsat", exact);
    for (long v : new long[] {b, -b}) {
      var wrong = new ArrayList<>(decl);
      wrong.add("(assert (= v " + lit(v) + "))");
      wrong.add(l2d);
      wrong.add(rounds);
      wrong.add("(assert (not (= " + signed("r", d) + " (jlong.div v " + lit(d) + "))))");
      check(out, "d = " + d + ": and it is not at v = " + v, "sat", wrong);
    }
  }

  /** The magic form, for every {@code 0 < |v| < 2^52}: one check per quotient binade. */
  static void magicExact(StringBuilder out, long d, long m) {
    magicExact(out, d, m, P52);
  }

  /**
   * The magic form, for every {@code 0 < |v| < bound}, {@code bound <= 2^52}: one check per
   * quotient binade.
   */
  static void magicExact(StringBuilder out, long d, long m, long bound) {
    int kLo = binade(BigInteger.valueOf(bound - 1), BigInteger.valueOf(m)) - 1;
    int kHi = binade(BigInteger.ONE, BigInteger.valueOf(m));
    String under = bounded(bound);
    check(out, "d = " + d + ": the magic form's quotients for 0 < a < " + under
        + " lie in binades 2^-" + (kLo + 1) + " to 2^-" + kHi, "unsat", List.of(
        "(declare-const a Int)", "(assert (and (<= 1 a) (< a " + bound + ")))",
        "(assert (not " + inBinades("a", m, kLo + 1, kHi) + "))"));
    String flip = d < 0 ? "(not (< v 0))" : "(< v 0)";
    for (int k = kLo; k <= kHi; k++) {
      String[] s = scale(-k);
      BigInteger p = BigInteger.ONE.shiftLeft(k);
      check(out, "d = " + d + ": the magic form is v / d for 0 < |v| < " + under
          + ", quotient in binade 2^-" + k, "unsat", List.of(
          "(declare-const v Int)", "(declare-const Mq Int)", "(declare-const Ms Int)",
          "(declare-const s Int)",
          "(assert (and (< 0 (abs v)) (< (abs v) " + bound + ")))",
          "; a = |v|; x = 2^52 + a (the second lemma); x - 2^52 = a (the first); a / |d| rounds to "
              + "Mq * 2^-" + k,
          "(define-fun a () Int (ite (< v 0) (jlong.neg v) v))",
          "(assert (jdouble.rne a " + m + " Mq " + s[0] + " " + s[1] + "))",
          magicFloor(p),
          "(define-fun r () Int (ite " + flip + " (jlong.neg y) y))",
          "(assert (not (and (<= 0 r1) (<= r1 " + P52 + ") (<= 0 fl) (< fl " + P52 + ")",
          "  (= r (jlong.div v " + lit(d) + ")))))"));
    }
  }

  /** The magic form's floor of the quotient {@code Mq / p}, ending in the bits {@code y}. */
  private static String magicFloor(BigInteger p) {
    String sum = "(+ Mq " + BigInteger.valueOf(P52).multiply(p) + ")";
    return String.join("\n",
        "; q + 2^52 rounds into 2^52's binade or onto 2^53",
        "(assert (or (and (jdouble.rne " + sum + " " + p + " Ms 1 1) (= s Ms))",
        "            (and (jdouble.rne " + sum + " " + p + " Ms 2 1) (= s (* 2 Ms)))))",
        "; - 2^52 is exact, as are r1 - 1 and fl + 2^52 (the first lemma); y is fl + 2^52's bits",
        "; masked to the low 52",
        "(define-fun r1 () Int (- s " + P52 + "))",
        "(define-fun fl () Int (ite (> (* r1 " + p + ") Mq) (- r1 1) r1))",
        "(define-fun y () Int (jlong.and.low (jdouble.bits (+ fl " + P52 + ") 0) "
            + (VarkaDivisionLowering.MANTISSA_52 + 1) + "))");
  }

  /** {@code |r|} with the quotient's sign: negative where exactly one of v and d is. */
  private static String signed(String r, long d) {
    return "(ite (= (< v 0) " + (d < 0) + ") " + r + " (- " + r + "))";
  }

  /** {@code 2^e} as the prelude's {@code sn} and {@code sd}. */
  private static String[] scale(int e) {
    return e >= 0 ? new String[] {BigInteger.ONE.shiftLeft(e).toString(), "1"}
        : new String[] {"1", BigInteger.ONE.shiftLeft(-e).toString()};
  }

  /** The binade k of {@code a / b > 0}: {@code 2^52 <= (a / b) * 2^k < 2^53}. */
  static int binade(BigInteger a, BigInteger b) {
    int k = 52 - (a.bitLength() - b.bitLength());
    // Now 2^51 < (a / b) * 2^k < 2^54; step k until the scaled quotient is in [2^52, 2^53).
    while (scaledBelow(a, b, k, 52)) {
      k++;
    }
    while (!scaledBelow(a, b, k, 53)) {
      k--;
    }
    return k;
  }

  /** Whether {@code (a / b) * 2^k < 2^e}. */
  private static boolean scaledBelow(BigInteger a, BigInteger b, int k, int e) {
    BigInteger left = k >= 0 ? a.shiftLeft(k) : a;
    BigInteger right = k >= 0 ? b.shiftLeft(e) : b.shiftLeft(e - k);
    return left.compareTo(right) < 0;
  }

  /** That {@code x / m} lies in binades {@code kLo..kHi}: {@code [2^(52-kHi), 2^(53-kLo))}. */
  private static String inBinades(String x, long m, int kLo, int kHi) {
    return "(and " + scaledAtLeast(x, m, kHi, 52) + " (not " + scaledAtLeast(x, m, kLo, 53) + "))";
  }

  /** {@code (x / m) * 2^k >= 2^e}, as a linear inequality. */
  private static String scaledAtLeast(String x, long m, int k, int e) {
    BigInteger left = BigInteger.ONE.shiftLeft(Math.max(k, 0));
    BigInteger right = BigInteger.valueOf(m).shiftLeft(k >= 0 ? e : e - k);
    return "(>= (* " + x + " " + left + ") " + right + ")";
  }

  // -----------------------------------------------------------------------------------------
  // The calendar's constant divisions (VARKA-242), proven per site.
  // -----------------------------------------------------------------------------------------

  /**
   * {@code chrono_divide.smt2}: for every {@link VarkaChronoLowering.ChronoDivide} site, the
   * magic form with its carry where the table says so is {@code v / d} over the site's dividends
   * up to one below the first that fails, and fails there; without its carry it fails inside the
   * site's range; and the two double forms, {@code DOUBLE_DIV} and {@code DOUBLE_RECIP}, are exact
   * over the range, or for a reciprocal the table marks inexact, wrong inside it.
   */
  static String chronoDivide() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The calendar's constant divisions (VarkaChronoLowering.ChronoDivide) are exact over the
        ; dividends each site sees (VARKA-242). Per lane, at the int lane, with (m, k) the site's
        ; magic pair and d its divisor:
        ;
        ;   the magic form, emitDivide and emitCarry:
        ;     int q = (v * m) >>> k;           IntVector.mul, LSHR
        ;     if (v - q * d >= d) q = q + 1;   the carry, at the sites the table marks carried
        ;
        ;   the double forms, emitDoubleDivide under DOUBLE_DIV and DOUBLE_RECIP:
        ;     int q = (int) ((double) v / d);           I2D, DoubleVector.div, D2I
        ;     int q = (int) ((double) v * (1.0 / d));   I2D, DoubleVector.mul, D2I
        ;
        ; A site's dividends are stride * x + residue, non-negative, up to its maxDividend: the
        ; Julian sites divide 4 * dayOfEra + 3 and what the map adds to it in fours, every other
        ; site an interval from 0. For each site the magic form is shown exact to one below the
        ; first dividend of that shape where it fails, which VarkaProofFiles found by scanning
        ; while rendering, and wrong there, so the solver confirms the scan; the rendering refuses
        ; a maxDividend at or past it. A carried site is shown wrong without its carry inside its
        ; range, so no site is marked carried for nothing. The double forms are stated per
        ; quotient binade, as in long_divide.smt2, with a check that the binades cover the range.
        """);
    out.append(RENDERED);
    out.append("""

        ; Lemma: an integer n with 0 < n < 2^31 rounds to itself, so I2D of a dividend is exact and
        ; the checks below write it without its rounding.
        """);
    for (int j = 0; j <= 30; j++) {
      long[] s = {1, 1L << (52 - j)};
      check(out, "an integer in [2^" + j + ", 2^" + (j + 1) + ") rounds to itself", "unsat",
          List.of("(declare-const n Int)", "(declare-const M Int)",
              "(assert (and (<= " + (1L << j) + " n) (< n " + (1L << (j + 1)) + ")))",
              "(assert (jdouble.rne n 1 M " + s[0] + " " + s[1] + "))",
              "(assert (not (= (* M " + s[0] + ") (* n " + s[1] + "))))"));
    }
    out.append("""

        (define-fun chrono.magic ((v Int) (m Int) (k Int) (d Int) (carry Bool)) Int
          (let ((q (jint.ushr (jint.mul v m) k)))
            (ite (and carry (>= (jint.sub v (jint.mul q d)) d)) (jint.add q 1) q)))
        """);
    for (VarkaChronoLowering.ChronoDivide site : VarkaChronoLowering.ChronoDivide.values()) {
      chronoMagic(out, site);
      chronoDouble(out, site, false);
      chronoDouble(out, site, true);
    }
    return out.toString();
  }

  /**
   * The first dividend of the site's shape where the scalar magic form, with its carry where the
   * table says so, is not {@code v / d}: {@code (v * m) >>> k} in Java's own int arithmetic.
   */
  static int chronoFirstWrong(VarkaChronoLowering.ChronoDivide site) {
    for (int v = site.residue; v >= 0; v += site.stride) {
      if (chronoMagicScalar(site, v, site.carried) != v / site.divisor) {
        return v;
      }
    }
    throw new IllegalStateException(site + "'s magic form is exact over every int of its shape");
  }

  private static int chronoMagicScalar(VarkaChronoLowering.ChronoDivide site, int v,
      boolean carry) {
    int q = (v * site.m) >>> site.k;
    if (carry && v - q * site.divisor >= site.divisor) {
      q++;
    }
    return q;
  }

  /** The first dividend of the site's shape where the reciprocal form is wrong, or -1. */
  private static int chronoRecipFirstWrong(VarkaChronoLowering.ChronoDivide site) {
    double recip = 1.0 / site.divisor;
    for (int v = site.residue; v >= 0 && v <= site.maxDividend; v += site.stride) {
      if ((int) ((double) v * recip) != v / site.divisor) {
        return v;
      }
    }
    return -1;
  }

  /** That {@code v} is of the site's shape: {@code stride * x + residue}, from 0 to {@code max}. */
  private static String chronoShape(VarkaChronoLowering.ChronoDivide site, long lo, long max) {
    String range = "(<= " + lo + " v) (<= v " + max + ")";
    return site.stride == 1 ? "(assert (and " + range + "))"
        : "(assert (and " + range + " (= (mod v " + site.stride + ") " + site.residue + ")))";
  }

  private static void chronoMagic(StringBuilder out, VarkaChronoLowering.ChronoDivide site) {
    int d = site.divisor;
    int first = chronoFirstWrong(site);
    if (site.maxDividend > first - site.stride) {
      throw new IllegalStateException(site + "'s dividends reach " + site.maxDividend
          + ", and its magic form first fails at " + first);
    }
    out.append("\n; ").append(site).append(": d = ").append(d).append(", (m, k) = (")
        .append(site.m).append(", ").append(site.k).append(")")
        .append(site.carried ? " and a carry" : "").append(", dividends ")
        .append(site.stride == 1 ? "0" : site.stride + "x + " + site.residue).append(" to ")
        .append(site.maxDividend).append(", first wrong ").append(first).append("\n");
    String form = "(chrono.magic v " + site.m + " " + site.k + " " + d + " " + site.carried + ")";
    check(out, site + ": the magic form is v / " + d + " for every dividend of its shape to "
        + (first - site.stride) + ", past its " + site.maxDividend, "unsat", List.of(
        "(declare-const v Int)", chronoShape(site, 0, first - site.stride),
        "(assert (not (= " + form + " (div v " + d + "))))"));
    check(out, site + ": and it is not at " + first, "sat", List.of("(declare-const v Int)",
        "(assert (= v " + first + "))", "(assert (not (= " + form + " (div v " + d + "))))"));
    if (site.carried) {
      check(out, site + ": without the carry it is not, inside the range", "sat", List.of(
          "(declare-const v Int)", chronoShape(site, 0, site.maxDividend),
          "(assert (not (= (chrono.magic v " + site.m + " " + site.k + " " + d + " false) (div v "
              + d + "))))"));
    }
  }

  /**
   * {@code DOUBLE_DIV} or {@code DOUBLE_RECIP} over the site's range: the exact quotient is
   * {@code (v * num) / den}, with {@code num / den} either {@code 1 / d} or the double nearest
   * {@code 1 / d}, and it rounds in a named binade.
   */
  private static void chronoDouble(StringBuilder out, VarkaChronoLowering.ChronoDivide site,
      boolean recip) {
    int d = site.divisor;
    String name = recip ? "DOUBLE_RECIP" : "DOUBLE_DIV";
    BigInteger num = BigInteger.ONE;
    BigInteger den = BigInteger.valueOf(d);
    String a = "v";
    if (recip) {
      double r = 1.0 / d;
      long raw = Double.doubleToRawLongBits(r);
      num = BigInteger.valueOf((raw & VarkaDivisionLowering.MANTISSA_52) | P52);
      den = BigInteger.ONE.shiftLeft(52 - Math.getExponent(r));
      a = "(* v " + num + ")";
      out.append("; ").append(site).append(": 1.0 / ").append(d).append(" is ").append(num)
          .append(" * 2^-").append(52 - Math.getExponent(r)).append("\n");
    }
    BigInteger lowest = BigInteger.valueOf(site.residue == 0 ? site.stride : site.residue);
    BigInteger max = BigInteger.valueOf(site.maxDividend);
    // The exact quotients lie in binades kLo to kHi; a rounding at the top of one lands on the
    // bottom of the next one up, so the rounded quotient can also be in kLo - 1.
    int kLo = binade(max.multiply(num), den);
    int kHi = binade(lowest.multiply(num), den);
    if (!recip || site.recipExact) {
      check(out, site + ": " + name + "'s quotients over its range lie in binades 2^-" + kLo
          + " to 2^-" + kHi, "unsat", List.of("(declare-const v Int)",
          chronoShape(site, lowest.longValue(), site.maxDividend),
          "(assert (not (and " + scaledAtLeast(a, den, kHi, 52) + " (not "
              + scaledAtLeast(a, den, kLo, 53) + "))))"));
      for (int k = kLo - 1; k <= kHi; k++) {
        String[] s = scale(-k);
        check(out, site + ": " + name + " is v / " + d + " over its range, quotient in binade 2^-"
            + k, "unsat", List.of("(declare-const v Int)", "(declare-const M Int)",
            "(declare-const r Int)", chronoShape(site, lowest.longValue(), site.maxDividend),
            "(assert (jdouble.rne " + a + " " + den + " M " + s[0] + " " + s[1] + "))",
            "(assert (jdouble.d2l.mag r M " + s[0] + " " + s[1] + "))",
            "(assert (not (= r (div v " + d + "))))"));
      }
      if (site.residue == 0) {
        check(out, site + ": " + name + " takes 0 to 0", "unsat",
            List.of("(assert (not (= 0 (div 0 " + d + "))))"));
      }
      return;
    }
    int wrong = chronoRecipFirstWrong(site);
    if (wrong < 0) {
      throw new IllegalStateException(site + " is marked recipExact = false, and the reciprocal "
          + "is exact over its range");
    }
    // The product rounds in the exact quotient's binade or, at its top, onto the next one up.
    int k = binade(BigInteger.valueOf(wrong).multiply(num), den);
    String[] s = scale(-k);
    String[] up = scale(-(k - 1));
    check(out, site + ": recipExact is false: " + name + " is not v / " + d + " at " + wrong
        + ", inside the range", "sat", List.of("(declare-const v Int)", "(declare-const M Int)",
        "(declare-const r Int)", "(assert (= v " + wrong + "))",
        "(assert (or (and (jdouble.rne " + a + " " + den + " M " + s[0] + " " + s[1]
            + ") (jdouble.d2l.mag r M " + s[0] + " " + s[1] + "))",
        "            (and (jdouble.rne " + a + " " + den + " M " + up[0] + " " + up[1]
            + ") (jdouble.d2l.mag r M " + up[0] + " " + up[1] + "))))",
        "(assert (not (= r (div v " + d + "))))"));
  }

  /** {@code (a / b) * 2^k >= 2^e} for an expression {@code a}, as a linear inequality. */
  private static String scaledAtLeast(String a, BigInteger b, int k, int e) {
    BigInteger left = BigInteger.ONE.shiftLeft(Math.max(k, 0));
    BigInteger right = b.shiftLeft(k >= 0 ? e : e - k);
    return "(>= (* " + a + " " + left + ") " + right + ")";
  }

  // -----------------------------------------------------------------------------------------
  // floorMod(v, 7) (VARKA-242, VARKA-826), its four forms.
  // -----------------------------------------------------------------------------------------

  private static final long P32 = 1L << 32;

  /**
   * {@code floor_mod7.smt2}: each of {@code emitFloorMod7}'s four forms is
   * {@code Math.floorMod(v, 7)} for every int {@code v}, stated as lemmas over the digits each
   * fold splits its input into (VARKA-242.md 2.2), and a check per form that the lemmas compose.
   */
  static String floorMod7() {
    var folds = new ArrayList<VarkaChronoLowering.Fold>(VarkaChronoLowering.FLOOR_MOD7_FOLDS);
    folds.addAll(VarkaChronoLowering.DIGIT_SUM_FOLDS);
    folds.addAll(VarkaChronoLowering.LOW_PRODUCT_FOLDS);
    for (VarkaChronoLowering.Fold f : folds) {
      if (f.mask() != (1 << f.shift()) - 1) {
        throw new IllegalStateException("floor_mod7.smt2 states a fold whose mask is its shift's "
            + "low bits, and " + f + " is not one");
      }
    }
    int fix = VarkaChronoLowering.FLOOR_MOD7_SIGN_FIX;
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; floorMod(v, 7) is what VarkaChronoLowering.emitFloorMod7 computes, in each of its four
        ; forms, for every int v (VARKA-242, VARKA-826). Per lane:
        ;
        ;   a fold, VarkaChronoLowering.Fold:     y = (x & (2^k - 1)) + (x >>> k)
        ;   the shipped form (FloorMod7.MAGIC):   two folds of 15 bits; + 3 where v < 0;
        ;                                         r = g - ((g * 37450) >>> 18) * 7
        ;   FloorMod7.DIGIT_SUM:                  folds of 15, 15, 6, 3, 3 and 3 bits; + 3 where
        ;                                         v < 0; - 7 where that is at least 7
        ;   FloorMod7.DIV:                        r = v - (v / 7) * 7; + 7 where r < 0
        ;   FloorMod7.LOW_PRODUCT:                one fold of 15 bits; + 3 where v < 0;
        ;                                         r = (g * 0x24924925) >>> 29
        ;
        ; The folds read v unsigned, as u = v or v + 2^32. Each is stated by the digits of its
        ; input, u = 2^k * a + b with 0 <= b < 2^k, so every check is linear arithmetic over a few
        ; small variables: a lemma that the prelude's & and >>> give b and a, at both signs; a
        ; lemma per fold that a + b keeps the residue mod 7, since 2^k is 1 mod 7 for k = 15, 6
        ; and 3, and is at most the bound written; that + 3 restores a negative v's residue, since
        ; 2^32 is 4 mod 7; and the last step over the small value the folds leave. A check per
        ; form then takes the lemmas' conclusions as its premises and shows the result is v's
        ; residue. A residue kept is written as a difference that is a multiple of 7, and in the
        ; composition as 7 times a declared integer, with no mod at all: cvc5 decides each of
        ; these checks alone in milliseconds, but within the file its earlier checks left the mod
        ; forms of two of them unknown. The file declares ALL: under QF_NIA cvc5 leaves six of
        ; these checks unknown, under ALL it decides every one (VARKA-242.md 2.2).
        ;
        ; LOW_PRODUCT's multiply wraps. With g = 7 * q + s and M = 0x24924925, 7 * M = 2^32 + 3, so
        ; the product is q * 2^32 + 3 * q + s * M. One lemma drops the multiple of 2^32, a second
        ; reads s from the top three bits of the rest; stated as one check, both solvers left it
        ; unknown.
        """);
    out.append(rendered("ALL"));
    out.append("""

        (define-fun fm7.unsigned ((x Int)) Int (ite (< x 0) (+ x 4294967296) x))
        """);
    out.append("\n; The prelude's & and >>> give a fold's digits.\n");
    var seen = new java.util.LinkedHashSet<VarkaChronoLowering.Fold>(folds);
    for (VarkaChronoLowering.Fold f : seen) {
      long base = 1L << f.shift();
      for (boolean negative : new boolean[] {false, true}) {
        String sign = negative ? "(< x 0)" : "(>= x 0)";
        String digits = "(assert (and (= (fm7.unsigned x) (+ (* " + base + " a) b)) (<= 0 b) (< b "
            + base + ")))";
        var decl = List.of("(declare-const x Int)", "(declare-const a Int)",
            "(declare-const b Int)", "(assert (and (jint.in x) " + sign + "))", digits);
        String which = negative ? "a negative" : "a non-negative";
        var mask = new ArrayList<>(decl);
        mask.add("(assert (not (= (jint.and.low x " + base + ") b)))");
        check(out, "x & " + f.mask() + " is the low digit b of " + which + " int's unsigned "
            + "reading", "unsat", mask);
        var shift = new ArrayList<>(decl);
        shift.add("(assert (not (= (jint.ushr x " + f.shift() + ") a)))");
        check(out, "x >>> " + f.shift() + " is the high digit a of " + which + " int's unsigned "
            + "reading", "unsat", shift);
      }
    }
    long shippedMax = foldResidues(out, "the shipped form", VarkaChronoLowering.FLOOR_MOD7_FOLDS);
    long digitMax = foldResidues(out, "DIGIT_SUM", VarkaChronoLowering.DIGIT_SUM_FOLDS);
    long lowMax = foldResidues(out, "LOW_PRODUCT", VarkaChronoLowering.LOW_PRODUCT_FOLDS);
    out.append("\n; The sign fixup, and the last steps.\n");
    check(out, "+ " + fix + " restores a negative int's residue from its unsigned reading", "unsat",
        List.of("(declare-const x Int)", "(assert (and (jint.in x) (< x 0)))",
            "(assert (not (= (mod (- (+ (fm7.unsigned x) " + fix + ") x) 7) 0)))"));
    for (long max : new long[] {shippedMax, digitMax, lowMax}) {
      check(out, "+ " + fix + " does not wrap over [0, " + max + "]", "unsat",
          List.of("(declare-const y Int)", "(assert (and (<= 0 y) (<= y " + max + ")))",
              "(assert (not (= (jint.add y " + fix + ") (+ y " + fix + "))))"));
    }
    long g = shippedMax + fix;
    int m = VarkaChronoLowering.FLOOR_MOD7_M;
    int k = VarkaChronoLowering.FLOOR_MOD7_K;
    check(out, "the shipped form: (g * " + m + ") >>> " + k + " is g / 7 over [0, " + g + "]",
        "unsat", List.of("(declare-const g Int)", "(assert (and (<= 0 g) (<= g " + g + ")))",
            "(assert (not (= (jint.ushr (jint.mul g " + m + ") " + k + ") (div g 7))))"));
    check(out, "the shipped form: g - (g / 7) * 7 is g's residue over [0, " + g + "]", "unsat",
        List.of("(declare-const g Int)", "(assert (and (<= 0 g) (<= g " + g + ")))",
            "(assert (not (= (jint.sub g (jint.mul (div g 7) 7)) (mod g 7))))"));
    long h = digitMax + fix;
    check(out, "DIGIT_SUM: one subtract of 7 where at least 7 is the residue over [0, " + h + "]",
        "unsat", List.of("(declare-const g Int)", "(assert (and (<= 0 g) (<= g " + h + ")))",
            "(assert (not (= (ite (>= g 7) (jint.sub g 7) g) (mod g 7))))"));
    lowProductStep(out, lowMax + fix);
    out.append("\n; Each form composed: the lemmas' conclusions as premises.\n");
    foldComposition(out, "the shipped form", VarkaChronoLowering.FLOOR_MOD7_FOLDS, fix);
    foldComposition(out, "DIGIT_SUM", VarkaChronoLowering.DIGIT_SUM_FOLDS, fix);
    foldComposition(out, "LOW_PRODUCT", VarkaChronoLowering.LOW_PRODUCT_FOLDS, fix);
    // DIV through the truncated quotient q, named: stated in one check, cvc5 cannot decide it.
    for (boolean negative : new boolean[] {false, true}) {
      String which = negative ? "a negative" : "a non-negative";
      var decl = List.of("(declare-const x Int) (declare-const q Int) (declare-const t Int)",
          "(assert (and (jint.in x) " + (negative ? "(< x 0)" : "(>= x 0)") + "))",
          "(assert (and (= x (+ (* 7 q) t)) "
              + (negative ? "(< (- 7) t) (<= t 0)" : "(<= 0 t) (< t 7)") + "))");
      var quotient = new ArrayList<>(decl);
      quotient.add("(assert (not (= (jint.div x 7) q)))");
      check(out, "DIV: v / 7 is the quotient truncated toward zero, for " + which + " int",
          "unsat", quotient);
      var rem = new ArrayList<>(decl);
      rem.add("(assert (not (= (jint.sub x (jint.mul q 7)) t)))");
      check(out, "DIV: v - (v / 7) * 7 is the remainder t, without wrapping, for " + which
          + " int", "unsat", rem);
      var rest = new ArrayList<>(decl);
      rest.add(RESIDUE_OF_X);
      rest.add("(assert (not (= (ite (< t 0) (jint.add t 7) t) sx)))");
      check(out, "DIV: t, + 7 where negative, is the residue, for " + which + " int", "unsat",
          rest);
    }
    check(out, "Math.floorMod(v, 7) is v's non-negative residue for every int", "unsat",
        List.of("(declare-const x Int)", "(assert (jint.in x))", RESIDUE_OF_X,
            "(assert (not (= (jint.floorMod x 7) sx)))"));
    return out.toString();
  }

  /**
   * {@code LOW_PRODUCT}'s last step over {@code [0, max]}, as two lemmas over {@code g = 7 q + s};
   * then that {@code -1} reaches {@code max} and that a multiplier one less is wrong inside it.
   */
  private static void lowProductStep(StringBuilder out, long max) {
    long m = VarkaChronoLowering.LOW_PRODUCT_M;
    int k = VarkaChronoLowering.LOW_PRODUCT_K;
    String rest = "(jint.wrap (+ (* " + (7 * m - P32) + " q) (* " + m + " s)))";
    check(out, "LOW_PRODUCT: g * " + m + " wraps to " + (7 * m - P32) + " * q + " + m
        + " * s for g = 7 * q + s over [0, " + max + "]", "unsat",
        List.of("(declare-const g Int) (declare-const q Int) (declare-const s Int)",
            "(assert (and (<= 0 g) (<= g " + max + ") (= g (+ (* 7 q) s)) (<= 0 s) (< s 7)))",
            "(assert (not (= (jint.mul g " + m + ") " + rest + ")))"));
    check(out, "LOW_PRODUCT: that >>> " + k + " is s, g's residue, for q in [0, " + max / 7 + "]",
        "unsat", List.of("(declare-const q Int) (declare-const s Int)",
            "(assert (and (<= 0 q) (<= q " + max / 7 + ") (<= 0 s) (< s 7)))",
            "(assert (not (= (jint.ushr " + rest + " " + k + ") s)))"));
    var fold = VarkaChronoLowering.LOW_PRODUCT_FOLDS.getFirst();
    check(out, "LOW_PRODUCT: v = -1 reaches g = " + max, "sat", List.of("(declare-const x Int)",
        "(assert (= x (- 1)))",
        "(assert (= (jint.add (jint.add (jint.and.low x " + (1L << fold.shift())
            + ") (jint.ushr x " + fold.shift() + ")) " + VarkaChronoLowering.FLOOR_MOD7_SIGN_FIX
            + ") " + max + "))"));
    check(out, "LOW_PRODUCT: a multiplier one less is wrong at g = 7", "sat",
        List.of("(declare-const g Int)", "(assert (= g 7))",
            "(assert (not (= (jint.ushr (jint.mul g " + (m - 1) + ") " + k + ") (mod g 7))))"));
  }

  /** {@code sx}, the residue of {@code x} mod 7, by its own quotient rather than by {@code mod}. */
  private static final String RESIDUE_OF_X = "(declare-const qx Int) (declare-const sx Int)\n"
      + "(assert (and (= x (+ (* 7 qx) sx)) (<= 0 sx) (< sx 7)))";

  /** The largest {@code (y >>> shift) + (y & (2^shift - 1))} over {@code 0 <= y <= max}. */
  private static long foldMax(long max, int shift) {
    long mask = (1L << shift) - 1;
    long q = max >>> shift;
    return Math.max(q + (max & mask), q >= 1 ? q - 1 + mask : 0);
  }

  /** A lemma per fold of the chain: the residue kept, the sum bounded. Returns the last bound. */
  private static long foldResidues(StringBuilder out, String form,
      List<VarkaChronoLowering.Fold> chain) {
    out.append("\n; ").append(form).append("'s folds keep the residue mod 7.\n");
    long max = P32 - 1;
    for (VarkaChronoLowering.Fold f : chain) {
      long next = foldMax(max, f.shift());
      long base = 1L << f.shift();
      check(out, form + ": a fold of " + f.shift() + " bits over [0, " + max + "] is at most "
          + next + " and keeps the residue", "unsat", List.of("(declare-const y Int)",
          "(declare-const a Int)", "(declare-const b Int)",
          "(assert (and (<= 0 y) (<= y " + max + ") (= y (+ (* " + base + " a) b)) (<= 0 b) (< b "
              + base + ")))",
          "(assert (not (and (<= (+ a b) " + next + ") (= (mod (- y (+ a b)) 7) 0))))"));
      max = next;
    }
    return max;
  }

  /**
   * That the lemmas compose: from each fold's residue and bound, the sign fixup and the last
   * step's equation, the form's result is {@code mod(v, 7)}.
   */
  private static void foldComposition(StringBuilder out, String form,
      List<VarkaChronoLowering.Fold> chain, int fix) {
    var body = new ArrayList<String>();
    body.add("(declare-const x Int)");
    body.add("(assert (jint.in x))");
    String prev = "(fm7.unsigned x)";
    long max = P32 - 1;
    for (int i = 0; i < chain.size(); i++) {
      max = foldMax(max, chain.get(i).shift());
      body.add("(declare-const y" + i + " Int) (declare-const c" + i + " Int)");
      body.add("(assert (and (<= 0 y" + i + ") (<= y" + i + " " + max + ") (= (- " + prev + " y"
          + i + ") (* 7 c" + i + "))))");
      prev = "y" + i;
    }
    body.add("(define-fun g () Int (ite (< x 0) (+ " + prev + " " + fix + ") " + prev + "))");
    body.add("(declare-const cf Int)");
    body.add("(assert (=> (< x 0) (= (- (+ (fm7.unsigned x) " + fix + ") x) (* 7 cf))))");
    body.add("; mod g 7 and mod x 7, as the residues sg and sx of their own quotients");
    body.add("(declare-const qg Int) (declare-const sg Int)");
    body.add("(assert (and (= g (+ (* 7 qg) sg)) (<= 0 sg) (< sg 7)))");
    body.add(RESIDUE_OF_X);
    body.add("(assert (not (= sg sx)))");
    check(out, form + ": the folds, the fixup and the last step give v's residue", "unsat", body);
  }

  // -----------------------------------------------------------------------------------------
  // The leap hash's unsigned compare (VARKA-242).
  // -----------------------------------------------------------------------------------------

  /**
   * {@code leap_hash.smt2}: {@link VarkaChrono#isLeapYear}'s hash, which
   * {@code VarkaChronoLowering}'s leap flag emits, is the Gregorian rule over every biased year to
   * {@link VarkaChrono#LEAP_HASH_MAX_BIASED_YEAR}, is not one year past it, and would not be with a
   * signed compare.
   */
  static String leapHash() {
    int max = VarkaChrono.LEAP_HASH_MAX_BIASED_YEAR;
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The leap flag's perfect hash (VarkaChrono.isLeapYear, VarkaChronoLowering's leap flag) is
        ; the Gregorian rule over its whole domain (VARKA-242). Per lane, y the year biased by
        ; YEAR_BIAS, a multiple of 400, so leapness is unchanged and y is non-negative:
        ;
        ;   leap = Integer.compareUnsigned((y * LEAP_HASH_M) & LEAP_HASH_MASK, LEAP_HASH_MAX) <= 0
        ;                                   IntVector.mul, and, compare ULE
        ;
        ; Over 32-bit vectors, whose bvmul, bvand and bvule are Java's int *, & and the unsigned
        ; compare exactly: the hash is the rule (y % 4 == 0 and (y % 100 != 0 or y % 400 == 0)) for
        ; every biased year up to LEAP_HASH_MAX_BIASED_YEAR, is not one year past it, so the bound
        ; is exact, and a signed compare would be wrong inside the range. Over integers this ran
        ; past ten minutes under Z3 (VARKA-240); over bit-vectors it takes under a second. The file
        ; declares ALL so that the prelude, which it does not use, can be inserted.
        """);
    out.append(rendered("ALL"));
    out.append("\n(define-fun leap.hash ((y (_ BitVec 32))) (_ BitVec 32)\n  (bvand (bvmul y ")
        .append(bv(VarkaChrono.LEAP_HASH_M)).append(") ").append(bv(VarkaChrono.LEAP_HASH_MASK))
        .append("))\n");
    out.append("""
        (define-fun leap.gregorian ((y (_ BitVec 32))) Bool
          (and (= (bvurem y #x00000004) #x00000000)
               (or (not (= (bvurem y #x00000064) #x00000000))
                   (= (bvurem y #x00000190) #x00000000))))
        """);
    String unsigned = "(bvule (leap.hash y) " + bv(VarkaChrono.LEAP_HASH_MAX) + ")";
    String signed = "(bvsle (leap.hash y) " + bv(VarkaChrono.LEAP_HASH_MAX) + ")";
    check(out, "the hash, compared unsigned, is the Gregorian rule for every biased year to " + max,
        "unsat", List.of("(declare-const y (_ BitVec 32))", "(assert (bvule y " + bv(max) + "))",
            "(assert (not (= " + unsigned + " (leap.gregorian y))))"));
    check(out, "and it is not at " + (max + 1), "sat", List.of("(declare-const y (_ BitVec 32))",
        "(assert (= y " + bv(max + 1) + "))",
        "(assert (not (= " + unsigned + " (leap.gregorian y))))"));
    check(out, "compared signed, it is not the rule inside the range", "sat", List.of(
        "(declare-const y (_ BitVec 32))", "(assert (bvule y " + bv(max) + "))",
        "(assert (not (= " + signed + " (leap.gregorian y))))"));
    return out.toString();
  }

  /** An int as a 32-bit SMT-LIB bit-vector literal. */
  private static String bv(int v) {
    return String.format("#x%08x", v);
  }

  // -----------------------------------------------------------------------------------------
  // The range analyses (VARKA-281): the lattice, the analysis's arms, the calendar rules and
  // the TIME compiler's bounds.
  // -----------------------------------------------------------------------------------------

  /**
   * The intervals each stated lattice rule is pinned to the code at: both signs, a point, the
   * int32 extremes and the fuzz grammar's two bounds.
   */
  private static final long[][] SAMPLE_INTERVALS = {{-3, 5}, {2, 3}, {-7, -2}, {0, 0}, {-1, 1},
      {5, 9}, {-4000, 4000}, {-2500000, 2500000}, {Integer.MIN_VALUE, Integer.MAX_VALUE}};

  /** A member {@code x} of {@code [a, b]}, declared. */
  private static final String MEMBER =
      "(declare-const a Int) (declare-const b Int) (declare-const x Int)\n"
          + "(assert (and (<= a x) (<= x b)))";

  /** Members {@code x} of {@code [a, b]} and {@code y} of {@code [c, d]}, declared. */
  private static final String MEMBERS = MEMBER
      + "\n(declare-const c Int) (declare-const d Int) (declare-const y Int)\n"
      + "(assert (and (<= c y) (<= y d)))";

  /** A child's witness {@code m} in {@code [lo, hi]}, and its lane value {@code jc}. */
  private static final String DAY_CHILD =
      "(declare-const lo Int) (declare-const hi Int) (declare-const m Int)\n"
          + "(assert (and (<= lo m) (<= m hi)))\n"
          + "(define-fun jc () Int (jint.wrap m))";

  /** An {@code INT} child's witness {@code mx} in a general {@code [a, b]}, and its lane value. */
  private static final String INT_ONE =
      "(declare-const a Int) (declare-const b Int) (declare-const mx Int)\n"
          + "(assert (and (<= a mx) (<= mx b)))\n"
          + "(define-fun jx () Int (jint.wrap mx))";

  /** Two {@code INT} children's witnesses, {@code mx} in {@code [a, b]} and {@code my} in
   * {@code [c, d]}, and their lane values. */
  private static final String INT_GENERAL = INT_ONE
      + "\n(declare-const c Int) (declare-const d Int) (declare-const my Int)\n"
      + "(assert (and (<= c my) (<= my d)))\n"
      + "(define-fun jy () Int (jint.wrap my))";

  /**
   * A rule's three checks: {@code value} lies in {@code [lo, hi]} under the premises (unsat: no
   * member escapes), and does not with the low end raised by one, or the high end lowered by one
   * (sat), so the statement tells the rule from its neighbours. A rule in the witness form passes
   * the congruence of its witness with the lane value as {@code also}, which the neighbours keep.
   */
  private static void rule(StringBuilder out, String what, List<String> premises, String value,
      String lo, String hi, String also) {
    var body = new ArrayList<>(premises);
    body.add("(assert (not (and (<= " + lo + " " + value + ") (<= " + value + " " + hi + ")"
        + also + ")))");
    check(out, what, "unsat", body);
    var low = new ArrayList<>(premises);
    low.add("(assert (not (and (<= (+ " + lo + " 1) " + value + ") (<= " + value + " " + hi + ")"
        + also + ")))");
    check(out, what + ": with the low end raised by one it is not", "sat", low);
    var high = new ArrayList<>(premises);
    high.add("(assert (not (and (<= " + lo + " " + value + ") (<= " + value + " (- " + hi
        + " 1))" + also + ")))");
    check(out, what + ": with the high end lowered by one it is not", "sat", high);
  }

  private static void rule(StringBuilder out, String what, List<String> premises, String value,
      String lo, String hi) {
    rule(out, what, premises, value, lo, hi, "");
  }

  /** The witness form: {@code witness} in {@code [lo, hi]} and congruent to {@code lane}. */
  private static void witnessRule(StringBuilder out, String what, List<String> premises,
      String witness, String lane, String lo, String hi) {
    rule(out, what, premises, witness, lo, hi, " (= (jint.wrap " + witness + ") " + lane + ")");
  }

  /**
   * {@code (= (fn args) expected)} for both ends of {@code result}, which the samples are chosen
   * to keep bounded: a sample the code saturates at would lose its pin without a trace, so it is
   * refused instead.
   */
  private static void pinEnds(List<String> eqs, String fn, String args, Range result) {
    if (!(result instanceof VarkaValueRange.Bounded b)) {
      throw new IllegalStateException(fn + " answers UNKNOWN at the sample " + args
          + "; the pins' samples are chosen bounded, so choose another");
    }
    eqs.add("(= (" + fn + ".lo " + args + ") " + lit(b.lo()) + ")");
    eqs.add("(= (" + fn + ".hi " + args + ") " + lit(b.hi()) + ")");
  }

  /** An SMT-LIB real literal. */
  private static String rlit(long v) {
    return v >= 0 ? v + ".0" : "(- " + (-v) + ".0)";
  }

  private static String ends(long[] p) {
    return lit(p[0]) + " " + lit(p[1]);
  }

  private static String rends(long[] p) {
    return rlit(p[0]) + " " + rlit(p[1]);
  }

  /**
   * {@code value_range.smt2}: {@code VarkaValueRange.Bounded}'s eleven operations sound over
   * symbolic ends, each pinned to the code at the sample intervals; {@code mul} over the reals.
   */
  static String valueRange() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The value-range lattice (VarkaValueRange.Bounded) is sound (VARKA-281): for every member
        ; x of an interval [a, b], and y of [c, d], each operation's result lies in the interval
        ; the operation returns, stated over symbolic ends. The lattice is long arithmetic that
        ; saturates to UNKNOWN through Math.*Exact, so an end it returns is exact: the claims here
        ; are over mathematical integers, and Java's wrapping enters in range_analysis.smt2, where
        ; the lanes do.
        ;
        ; Each rule is a pair of functions of the ends, vr.<op>.lo and vr.<op>.hi, shared by its
        ; claim (unsat: no member escapes), by two neighbours (sat: the rule narrowed by one at
        ; either end admits a counterexample, so the statement can tell the rule from its
        ; neighbours), and by a pin: the ends Bounded computes for sample intervals, rendered from
        ; the code, equal the stated rule's, so a rule restated differently from the code fails
        ; before a proof rests on it. mul's two claims - a product lies within the four corner
        ; products, and |x| <= m1, |y| <= m2 give |x * y| <= m1 * m2 - are stated over the reals,
        ; which both solvers decide in a fraction of a second, where over the integers each
        ; decides one and leaves the other unknown (VARKA-281.md 2.3); every integer instance is
        ; a real one, so the integer claims follow. divideBy is Java's truncating /, stated per
        ; divisor the int lane divides by (VarkaProofFiles.INT_DIVISORS): with the divisor
        ; symbolic Z3 proves it and cvc5 does not. The file declares ALL for the reals.
        """);
    out.append(rendered("ALL"));
    out.append("""

        (define-fun vr.min ((p Int) (q Int)) Int (ite (<= p q) p q))
        (define-fun vr.max ((p Int) (q Int)) Int (ite (>= p q) p q))
        (define-fun vr.shift.lo ((a Int) (b Int) (s1 Int) (s2 Int)) Int (+ a s1))
        (define-fun vr.shift.hi ((a Int) (b Int) (s1 Int) (s2 Int)) Int (+ b s2))
        (define-fun vr.hull.lo ((a Int) (b Int) (c Int) (d Int)) Int (vr.min a c))
        (define-fun vr.hull.hi ((a Int) (b Int) (c Int) (d Int)) Int (vr.max b d))
        (define-fun vr.add.lo ((a Int) (b Int) (c Int) (d Int)) Int (+ a c))
        (define-fun vr.add.hi ((a Int) (b Int) (c Int) (d Int)) Int (+ b d))
        (define-fun vr.sub.lo ((a Int) (b Int) (c Int) (d Int)) Int (- a d))
        (define-fun vr.sub.hi ((a Int) (b Int) (c Int) (d Int)) Int (- b c))
        (define-fun vr.neg.lo ((a Int) (b Int)) Int (- b))
        (define-fun vr.neg.hi ((a Int) (b Int)) Int (- a))
        (define-fun vr.magnitude ((a Int) (b Int)) Int (vr.max (abs a) (abs b)))
        (define-fun vr.abs.lo ((a Int) (b Int)) Int (ite (>= a 0) a (ite (<= b 0) (- b) 0)))
        (define-fun vr.abs.hi ((a Int) (b Int)) Int
          (ite (>= a 0) b (ite (<= b 0) (- a) (vr.magnitude a b))))
        (define-fun vr.divideBy.lo ((a Int) (b Int) (d Int)) Int
          (vr.min (trunc.div a d) (trunc.div b d)))
        (define-fun vr.divideBy.hi ((a Int) (b Int) (d Int)) Int
          (vr.max (trunc.div a d) (trunc.div b d)))
        (define-fun vr.within ((a Int) (b Int) (L Int) (H Int)) Bool (and (>= a L) (<= b H)))
        ; Over the reals, for mul.
        (define-fun vr.rmin ((p Real) (q Real)) Real (ite (<= p q) p q))
        (define-fun vr.rmax ((p Real) (q Real)) Real (ite (>= p q) p q))
        (define-fun vr.mul.lo ((a Real) (b Real) (c Real) (d Real)) Real
          (vr.rmin (vr.rmin (* a c) (* a d)) (vr.rmin (* b c) (* b d))))
        (define-fun vr.mul.hi ((a Real) (b Real) (c Real) (d Real)) Real
          (vr.rmax (vr.rmax (* a c) (* a d)) (vr.rmax (* b c) (* b d))))
        """);
    rule(out, "shift: x in [a, b] and s in [s1, s2] give x + s in [a + s1, b + s2]",
        List.of(MEMBER, "(declare-const s1 Int) (declare-const s2 Int) (declare-const s Int)",
            "(assert (and (<= s1 s) (<= s s2)))"),
        "(+ x s)", "(vr.shift.lo a b s1 s2)", "(vr.shift.hi a b s1 s2)");
    rule(out, "hull: a member of either interval is in [min(a, c), max(b, d)]",
        List.of("(declare-const a Int) (declare-const b Int) (declare-const c Int)",
            "(declare-const d Int) (declare-const x Int)",
            "(assert (or (and (<= a x) (<= x b)) (and (<= c x) (<= x d))))"),
        "x", "(vr.hull.lo a b c d)", "(vr.hull.hi a b c d)");
    rule(out, "add: x + y in [a + c, b + d]", List.of(MEMBERS), "(+ x y)",
        "(vr.add.lo a b c d)", "(vr.add.hi a b c d)");
    rule(out, "sub: x - y in [a - d, b - c]", List.of(MEMBERS), "(- x y)",
        "(vr.sub.lo a b c d)", "(vr.sub.hi a b c d)");
    rule(out, "neg: -x in [-b, -a]", List.of(MEMBER), "(- x)", "(vr.neg.lo a b)",
        "(vr.neg.hi a b)");
    rule(out, "magnitude: |x| in [0, max(|a|, |b|)]", List.of(MEMBER), "(abs x)", "0",
        "(vr.magnitude a b)");
    rule(out, "abs: |x| in the interval the three arms give", List.of(MEMBER), "(abs x)",
        "(vr.abs.lo a b)", "(vr.abs.hi a b)");
    check(out, "within: an interval inside [L, H] has every member inside it", "unsat",
        List.of(MEMBER, "(declare-const L Int) (declare-const H Int)",
            "(assert (vr.within a b L H))", "(assert (not (and (<= L x) (<= x H))))"));
    check(out, "within: and one that reaches past H by one has a member outside", "sat",
        List.of(MEMBER, "(declare-const L Int) (declare-const H Int)",
            "(assert (vr.within a b L (+ H 1)))", "(assert (not (and (<= L x) (<= x H))))"));
    check(out, "fitsInt: an interval within the int range has every member an int", "unsat",
        List.of(MEMBER, "(assert (vr.within a b jint.MIN jint.MAX))",
            "(assert (not (jint.in x)))"));
    for (int d : INT_DIVISORS) {
      rule(out, "divideBy " + d + ": x / d, truncating, in [min(a / d, b / d), max(a / d, b / d)]",
          List.of(MEMBER), "(trunc.div x " + lit(d) + ")",
          "(vr.divideBy.lo a b " + lit(d) + ")", "(vr.divideBy.hi a b " + lit(d) + ")");
    }
    String reals = "(declare-const a Real) (declare-const b Real) (declare-const c Real)\n"
        + "(declare-const d Real) (declare-const x Real) (declare-const y Real)\n"
        + "(assert (and (<= a x) (<= x b) (<= c y) (<= y d)))";
    check(out, "mul, over the reals: x * y lies within the four corner products", "unsat",
        List.of(reals,
            "(assert (not (and (<= (vr.mul.lo a b c d) (* x y))",
            "  (<= (* x y) (vr.mul.hi a b c d)))))"));
    check(out, "mul, over the reals: with the corner b * d dropped it does not", "sat",
        List.of(reals,
            "(define-fun lo3 () Real (vr.rmin (vr.rmin (* a c) (* a d)) (* b c)))",
            "(define-fun hi3 () Real (vr.rmax (vr.rmax (* a c) (* a d)) (* b c)))",
            "(assert (not (and (<= lo3 (* x y)) (<= (* x y) hi3))))"));
    String symmetric = "(declare-const m1 Real) (declare-const m2 Real)\n"
        + "(declare-const x Real) (declare-const y Real)\n"
        + "(assert (and (<= (- m1) x) (<= x m1) (<= (- m2) y) (<= y m2)))";
    check(out, "mul, symmetric, over the reals: |x| <= m1 and |y| <= m2 give |x * y| <= m1 * m2",
        "unsat", List.of(symmetric, "(assert (not (<= (abs (* x y)) (* m1 m2))))"));
    check(out, "mul, symmetric, over the reals: and not m1 * m2 - 1", "sat",
        List.of(symmetric, "(assert (not (<= (abs (* x y)) (- (* m1 m2) 1))))"));
    out.append("\n; The stated rules against the code, at the sample intervals.\n");
    var shifts = new ArrayList<String>();
    var hulls = new ArrayList<String>();
    var adds = new ArrayList<String>();
    var subs = new ArrayList<String>();
    var muls = new ArrayList<String>();
    var unary = new ArrayList<String>();
    var divides = new ArrayList<String>();
    for (long[] p : SAMPLE_INTERVALS) {
      Range r = VarkaValueRange.of(p[0], p[1]);
      pinEnds(shifts, "vr.shift", ends(p) + " (- 5) 7", r.shift(-5, 7));
      pinEnds(unary, "vr.neg", ends(p), r.neg());
      pinEnds(unary, "vr.abs", ends(p), r.abs());
      unary.add("(= (vr.magnitude " + ends(p) + ") " + lit(r.magnitude().getAsLong()) + ")");
      unary.add("(= (vr.within " + ends(p) + " jint.MIN jint.MAX) " + r.fitsInt() + ")");
      for (int d : INT_DIVISORS) {
        pinEnds(divides, "vr.divideBy", ends(p) + " " + lit(d), r.divideBy(d));
      }
      for (long[] q : SAMPLE_INTERVALS) {
        Range s = VarkaValueRange.of(q[0], q[1]);
        pinEnds(hulls, "vr.hull", ends(p) + " " + ends(q), r.hull(s));
        pinEnds(adds, "vr.add", ends(p) + " " + ends(q), r.add(s));
        pinEnds(subs, "vr.sub", ends(p) + " " + ends(q), r.sub(s));
        if (!(r.mul(s) instanceof VarkaValueRange.Bounded m)) {
          throw new IllegalStateException("mul saturates at the samples " + ends(p) + " and "
              + ends(q) + "; the pins' samples are chosen bounded, so choose another");
        }
        muls.add("(= (vr.mul.lo " + rends(p) + " " + rends(q) + ") " + rlit(m.lo()) + ")");
        muls.add("(= (vr.mul.hi " + rends(p) + " " + rends(q) + ") " + rlit(m.hi()) + ")");
      }
    }
    equations(out, "shift as stated is Bounded.shift", shifts);
    equations(out, "hull as stated is Bounded.hull", hulls);
    equations(out, "add as stated is Bounded.add", adds);
    equations(out, "sub as stated is Bounded.sub", subs);
    equations(out, "mul as stated is Bounded.mul", muls);
    equations(out, "neg, abs, magnitude and fitsInt as stated are Bounded's", unary);
    equations(out, "divideBy as stated is Bounded.divideBy, for every int-lane divisor", divides);
    return out.toString();
  }

  /**
   * {@code range_analysis.smt2}: the arms of {@code VarkaRangeAnalysis}, over Java's wrapping and,
   * where an arm rests on a premise, under it, each pinned to the analysis's own answer on a
   * sample tree. {@code VarkaRangeProofsSuite} names the check each arm rests on.
   */
  static String rangeAnalysis() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The compile-time range analysis (VarkaRangeAnalysis) is sound over Java's wrapping
        ; arithmetic (VARKA-281), in the form that is true: for every value of each child's
        ; interval there is a member of the node's interval congruent, modulo 2^32, to the lane
        ; value the node computes from the children's lane values. "The interval contains the
        ; lane value" is false past int32 - a literal shift of 2^31 - 1 carries the contract's
        ; interval past it while the lanes wrap - and two checks below keep that edge visible. The
        ; compiler reads an interval only when it lies within int32 (decomposesExactly, fitsInt, a
        ; magnitude at most Integer.MAX_VALUE), where the member is the lane value itself.
        ; A division keeps no residue, so ConstDivide is the exception to the form above: its
        ; interval contains the lane quotient, and over an int child past int32 it divides the
        ; int range rather than the child's ends.
        ; Overflow depends on the operands' lanes, not on the node's: to remove a checked int
        ; operation's check the compiler reads an operand past int32 as the int range too
        ; (ra.lane), and asks the magnitude of the operation over those.
        ;
        ; A child with witness m in [lo, hi] has the lane value (jint.wrap m); the node's lane value
        ; is written with the prelude's operators as the lanes compute it, and its witness is
        ; written out, so every check is quantifier-free. Under DAY a shift moves both ends; under
        ; INT a literal and a calendar field answer symmetric intervals, [-m, m], but a
        ; BoundedDivide, an int-lane GuardedRange, a BitCount or a CondValue answers an asymmetric
        ; one, so the arithmetic arms are stated over two general intervals [a, b] and [c, d] -
        ; which is what found SUB answering the sum's interval (VARKA-281.md 9.4). Each rule's
        ; functions ra.<node>.* are shared by its claim, its two neighbours narrowed by one (sat),
        ; and a pin to VarkaRangeAnalysis.range's own answer on a sample tree. MUL's congruence goes
        ; in Fiat's two layers - the ring identity as a polynomial both solvers normalise, then the
        ; wrap's periodicity, which is linear - and its corners over the reals, since over the
        ; integers each solver leaves one of the two unknown (VARKA-281.md 2.3). The constants of
        ; the day rules are VarkaRangeAnalysis's own; the divisors are the int lane's
        ; (VarkaProofFiles.INT_DIVISORS); a divisor of -1 is refused by Analysis before any
        ; emission. The file declares ALL for the reals.
        """);
    out.append(rendered("ALL"));
    VarkaRangeAnalysis.Shift next = VarkaRangeAnalysis.NEXT_DAY_SHIFT;
    VarkaRangeAnalysis.Shift thursday = VarkaRangeAnalysis.THURSDAY_SHIFT;
    out.append("""

        (define-fun ra.lit.m ((v Int)) Int (abs v))
        (define-fun ra.dayshift.lo ((lo Int) (hi Int) (v Int)) Int (+ lo v))
        (define-fun ra.dayshift.hi ((lo Int) (hi Int) (v Int)) Int (+ hi v))
        """);
    out.append("(define-fun ra.nextday.lo ((lo Int) (hi Int)) Int (+ lo ").append(lit(next.lo()))
        .append("))\n(define-fun ra.nextday.hi ((lo Int) (hi Int)) Int (+ hi ")
        .append(lit(next.hi())).append("))\n");
    out.append("(define-fun ra.thursday.lo ((lo Int) (hi Int)) Int (+ lo ")
        .append(lit(thursday.lo())).append("))\n(define-fun ra.thursday.hi ((lo Int) (hi Int)) Int"
        + " (+ hi ").append(lit(thursday.hi())).append("))\n");
    out.append("""
        (define-fun ra.hull.lo ((a Int) (b Int) (c Int) (d Int)) Int (ite (<= a c) a c))
        (define-fun ra.hull.hi ((a Int) (b Int) (c Int) (d Int)) Int (ite (>= b d) b d))
        (define-fun ra.datediff.m ((elo Int) (ehi Int) (slo Int) (shi Int)) Int
          (ite (>= (abs (- ehi slo)) (abs (- elo shi))) (abs (- ehi slo)) (abs (- elo shi))))
        ; The int arithmetic, over two intervals [a, b] and [c, d]: the lattice's add, sub, neg,
        ; mul and divideBy.
        (define-fun ra.add.lo ((a Int) (b Int) (c Int) (d Int)) Int (+ a c))
        (define-fun ra.add.hi ((a Int) (b Int) (c Int) (d Int)) Int (+ b d))
        (define-fun ra.sub.lo ((a Int) (b Int) (c Int) (d Int)) Int (- a d))
        (define-fun ra.sub.hi ((a Int) (b Int) (c Int) (d Int)) Int (- b c))
        (define-fun ra.zone.lo ((a Int) (b Int)) Int (- a 64800000000))
        (define-fun ra.zone.hi ((a Int) (b Int)) Int (+ b 64800000000))
        ; VarkaOperandRange's shift right by s, and its s & v for a sign word s in [x, y].
        (define-fun ra.shr.lo ((a Int) (b Int) (s Int)) Int (jlong.shr a s))
        (define-fun ra.shr.hi ((a Int) (b Int) (s Int)) Int (jlong.shr b s))
        (define-fun ra.sign.lo ((x Int) (y Int) (c Int) (d Int)) Int
          (ite (= x y) (ite (= x 0) 0 c) (ite (<= c 0) c 0)))
        (define-fun ra.sign.hi ((x Int) (y Int) (c Int) (d Int)) Int
          (ite (= x y) (ite (= x 0) 0 d) (ite (>= d 0) d 0)))
        (define-fun ra.neg.lo ((a Int) (b Int)) Int (- b))
        (define-fun ra.neg.hi ((a Int) (b Int)) Int (- a))
        (define-fun ra.min ((p Int) (q Int)) Int (ite (<= p q) p q))
        (define-fun ra.max ((p Int) (q Int)) Int (ite (>= p q) p q))
        (define-fun ra.mag ((a Int) (b Int)) Int (ra.max (abs a) (abs b)))
        ; q and r are the truncating quotient and remainder of x by d.
        (define-fun ra.quo ((x Int) (d Int) (q Int) (r Int)) Bool
          (and (= x (+ (* q d) r)) (< (abs r) (abs d))
            (=> (>= x 0) (>= r 0)) (=> (<= x 0) (<= r 0))))
        (define-fun ra.mul.lo ((a Int) (b Int) (c Int) (d Int)) Int
          (ra.min (ra.min (* a c) (* a d)) (ra.min (* b c) (* b d))))
        (define-fun ra.mul.hi ((a Int) (b Int) (c Int) (d Int)) Int
          (ra.max (ra.max (* a c) (* a d)) (ra.max (* b c) (* b d))))
        (define-fun ra.rmin ((p Real) (q Real)) Real (ite (<= p q) p q))
        (define-fun ra.rmax ((p Real) (q Real)) Real (ite (>= p q) p q))
        (define-fun ra.rmul.lo ((a Real) (b Real) (c Real) (d Real)) Real
          (ra.rmin (ra.rmin (* a c) (* a d)) (ra.rmin (* b c) (* b d))))
        (define-fun ra.rmul.hi ((a Real) (b Real) (c Real) (d Real)) Real
          (ra.rmax (ra.rmax (* a c) (* a d)) (ra.rmax (* b c) (* b d))))
        (define-fun ra.constdiv.lo ((a Int) (b Int) (d Int)) Int
          (ra.min (trunc.div a d) (trunc.div b d)))
        (define-fun ra.constdiv.hi ((a Int) (b Int) (d Int)) Int
          (ra.max (trunc.div a d) (trunc.div b d)))
        (define-fun ra.boundeddiv.hi ((bound Int) (d Int)) Int (div (- bound 1) d))
        ; A day moved by a shift [s0, s1], and the larger of two ends' magnitudes.
        (define-fun ra.shift.lo ((a Int) (b Int) (s0 Int) (s1 Int)) Int (+ a s0))
        (define-fun ra.shift.hi ((a Int) (b Int) (s0 Int) (s1 Int)) Int (+ b s1))
        ; What an int lane can hold of an operand whose interval is [a, b].
        (define-fun ra.lane.lo ((a Int) (b Int)) Int
          (ite (and (jint.in a) (jint.in b)) a jint.MIN))
        (define-fun ra.lane.hi ((a Int) (b Int)) Int
          (ite (and (jint.in a) (jint.in b)) b jint.MAX))
        """);
    // The literal.
    witnessRule(out, "LiteralSlot under INT: a literal v lies in [-|v|, |v|]",
        List.of("(declare-const v Int)", "(assert (jint.in v))"), "v", "v",
        "(- (ra.lit.m v))", "(ra.lit.m v)");
    check(out, "LiteralSlot under DAY: a literal is the point [v, v]", "unsat",
        List.of("(declare-const v Int)", "(assert (jint.in v))",
            "(assert (not (and (<= v v) (<= v v) (= (jint.wrap v) v))))"));
    // The literal day shifts.
    witnessRule(out, "AddDays by a literal v: the lane's d + v is congruent to m + v in "
        + "[lo + v, hi + v]", List.of(DAY_CHILD, "(declare-const v Int)", "(assert (jint.in v))"),
        "(+ m v)", "(jint.add jc v)", "(ra.dayshift.lo lo hi v)", "(ra.dayshift.hi lo hi v)");
    witnessRule(out, "SubDays by a literal v: the lane's d - v is congruent to m - v in "
        + "[lo - v, hi - v]", List.of(DAY_CHILD, "(declare-const v Int)", "(assert (jint.in v))"),
        "(- m v)", "(jint.sub jc v)", "(ra.dayshift.lo lo hi (- v))",
        "(ra.dayshift.hi lo hi (- v))");
    // next_day: d + 1 + floorMod(k - d, 7), k = dayOfWeek - 1 in [-1, 5].
    var nextDay = List.of(DAY_CHILD, "(declare-const k Int)",
        "(assert (and (<= (- 1) k) (<= k 5)))",
        "(define-fun r () Int (jint.floorMod (jint.sub k jc) 7))",
        "(define-fun jn () Int (jint.add (jint.add jc 1) r))");
    witnessRule(out, "NextDay: the lane's d + 1 + floorMod(k - d, 7) is congruent to m + 1 + r "
        + "in [lo + " + next.lo() + ", hi + " + next.hi() + "], whatever the child's wrap", nextDay,
        "(+ m 1 r)", "jn", "(ra.nextday.lo lo hi)", "(ra.nextday.hi lo hi)");
    check(out, "NextDay: the lane value itself can lie outside the interval, past int32", "sat",
        List.of(DAY_CHILD, "(declare-const k Int)", "(assert (and (<= (- 1) k) (<= k 5)))",
            "(define-fun r () Int (jint.floorMod (jint.sub k jc) 7))",
            "(define-fun jn () Int (jint.add (jint.add jc 1) r))",
            "(assert (not (and (<= (ra.nextday.lo lo hi) jn) (<= jn (ra.nextday.hi lo hi)))))"));
    check(out, "NextDay: and lies inside it whenever the interval lies within int32, which is "
        + "when the compiler reads it", "unsat",
        List.of(DAY_CHILD, "(declare-const k Int)", "(assert (and (<= (- 1) k) (<= k 5)))",
            "(assert (and (jint.in (ra.nextday.lo lo hi)) (jint.in (ra.nextday.hi lo hi))))",
            "(define-fun r () Int (jint.floorMod (jint.sub k jc) 7))",
            "(define-fun jn () Int (jint.add (jint.add jc 1) r))",
            "(assert (not (and (<= (ra.nextday.lo lo hi) jn) (<= jn (ra.nextday.hi lo hi)))))"));
    // The Thursday: d + 3 - floorMod(d + 3, 7).
    witnessRule(out, "ThursdayOf: the lane's d + 3 - floorMod(d + 3, 7) is congruent to m + 3 - w "
        + "in [lo " + thursday.lo() + ", hi + " + thursday.hi() + "]",
        List.of(DAY_CHILD, "(define-fun w () Int (jint.floorMod (jint.add jc 3) 7))",
            "(define-fun jn () Int (jint.sub (jint.add jc 3) w))"),
        "(- (+ m 3) w)", "jn", "(ra.thursday.lo lo hi)", "(ra.thursday.hi lo hi)");
    // The hull nodes: the lane takes one branch's value, whose witness is in the hull.
    String twoDays = "(declare-const a Int) (declare-const b Int) (declare-const m1 Int)\n"
        + "(declare-const c Int) (declare-const d Int) (declare-const m2 Int)\n"
        + "(assert (and (<= a m1) (<= m1 b) (<= c m2) (<= m2 d)))\n"
        + "(define-fun j1 () Int (jint.wrap m1)) (define-fun j2 () Int (jint.wrap m2))";
    // One check per branch taken, rather than an ite over the wrapped lanes: stated with the
    // ite, cvc5 decided Greatest and left Least unknown after ten seconds when run alone.
    witnessRule(out, "Greatest under DAY, the left lane at least the right: Math.max is the left "
        + "lane, congruent to the left witness, in the hull",
        List.of(twoDays, "(assert (>= j1 j2))"), "m1", "j1", "(ra.hull.lo a b c d)",
        "(ra.hull.hi a b c d)");
    witnessRule(out, "Greatest under DAY, the right lane above the left: Math.max is the right "
        + "lane, congruent to the right witness, in the hull",
        List.of(twoDays, "(assert (< j1 j2))"), "m2", "j2", "(ra.hull.lo a b c d)",
        "(ra.hull.hi a b c d)");
    witnessRule(out, "Least under DAY, the left lane at most the right: Math.min is the left lane, "
        + "congruent to the left witness, in the hull",
        List.of(twoDays, "(assert (<= j1 j2))"), "m1", "j1", "(ra.hull.lo a b c d)",
        "(ra.hull.hi a b c d)");
    witnessRule(out, "Least under DAY, the right lane below the left: Math.min is the right lane, "
        + "congruent to the right witness, in the hull",
        List.of(twoDays, "(assert (> j1 j2))"), "m2", "j2", "(ra.hull.lo a b c d)",
        "(ra.hull.hi a b c d)");
    witnessRule(out, "IfElse under DAY, the condition true: the then branch's lane, congruent to "
        + "its witness, in the hull", List.of(twoDays), "m1", "j1", "(ra.hull.lo a b c d)",
        "(ra.hull.hi a b c d)");
    witnessRule(out, "IfElse under DAY, the condition false or unknown: the else branch's lane, "
        + "congruent to its witness, in the hull", List.of(twoDays), "m2", "j2",
        "(ra.hull.lo a b c d)", "(ra.hull.hi a b c d)");
    // datediff: both operands' intervals within int32, the difference symmetric.
    witnessRule(out, "DateDiff: with both operands' intervals within int32, the lane's end - start "
        + "is congruent to the witnesses' difference in [-m, m]", List.of(
            "(declare-const elo Int) (declare-const ehi Int) (declare-const me Int)",
            "(declare-const slo Int) (declare-const shi Int) (declare-const ms Int)",
            "(assert (and (<= elo me) (<= me ehi) (<= slo ms) (<= ms shi)))",
            "(assert (and (jint.in elo) (jint.in ehi) (jint.in slo) (jint.in shi)))",
            "(define-fun jn () Int (jint.sub (jint.wrap me) (jint.wrap ms)))"),
        "(- me ms)", "jn", "(- (ra.datediff.m elo ehi slo shi))",
        "(ra.datediff.m elo ehi slo shi)");
    // Int arithmetic, over two general intervals.
    witnessRule(out, "IntArith ADD: the lane's x + y is congruent to mx + my in [a + c, b + d]",
        List.of(INT_GENERAL), "(+ mx my)", "(jint.add jx jy)", "(ra.add.lo a b c d)",
        "(ra.add.hi a b c d)");
    witnessRule(out, "IntArith SUB: the lane's x - y is congruent to mx - my in [a - d, b - c]",
        List.of(INT_GENERAL), "(- mx my)", "(jint.sub jx jy)", "(ra.sub.lo a b c d)",
        "(ra.sub.hi a b c d)");
    check(out, "IntArith SUB: the sum's interval, which the analysis answered until VARKA-281, "
        + "misses differences of asymmetric operands", "sat",
        List.of(INT_GENERAL, "(assert (and (<= 0 a) (<= 0 c)))",
            "(assert (not (and (<= (ra.add.lo a b c d) (- mx my)) (<= (- mx my) "
                + "(ra.add.hi a b c d)))))"));
    check(out, "IntArith SUB: and is the difference's over symmetric ones", "unsat",
        List.of(INT_GENERAL, "(assert (and (= a (- b)) (= c (- d))))",
            "(assert (not (and (= (ra.add.lo a b c d) (ra.sub.lo a b c d)) "
                + "(= (ra.add.hi a b c d) (ra.sub.hi a b c d)))))"));
    out.append("\n; IntArith MUL, in two layers: the congruence as a ring identity and the wrap's\n"
        + "; periodicity, and the corners over the reals.\n");
    check(out, "IntArith MUL, layer A: with jx = mx - 2^32 q1 and jy = my - 2^32 q2, "
        + "jx * jy - mx * my is 2^32 times Q = 2^32 q1 q2 - q1 my - q2 mx", "unsat",
        List.of("(declare-const mx Int) (declare-const my Int)",
            "(declare-const q1 Int) (declare-const q2 Int)",
            "(define-fun jx () Int (- mx (* 4294967296 q1)))",
            "(define-fun jy () Int (- my (* 4294967296 q2)))",
            "(define-fun Q () Int (- (* 4294967296 q1 q2) (* q1 my) (* q2 mx)))",
            "(assert (not (= (- (* jx jy) (* mx my)) (* 4294967296 Q))))"));
    check(out, "IntArith MUL, layer B: a lane value is its witness less 2^32 times an integer, and "
        + "jint.wrap(v + 2^32 Q) = jint.wrap(v)", "unsat",
        List.of("(declare-const m Int) (declare-const v Int) (declare-const Q Int)",
            "(assert (not (and (= (jint.wrap m) (- m (* 4294967296 (div (+ m 2147483648) "
                + "4294967296))))",
            "  (= (jint.wrap (+ v (* 4294967296 Q))) (jint.wrap v)))))"));
    check(out, "IntArith MUL, the layers composed: a product P of the lanes and M of the witnesses "
        + "with P - M = 2^32 Q and |M| <= K wrap alike, and M lies in [-K, K]", "unsat",
        List.of("(declare-const P Int) (declare-const M Int) (declare-const Q Int)",
            "(declare-const K Int)", "(assert (and (= (- P M) (* 4294967296 Q)) (<= (abs M) K)))",
            "(assert (not (and (= (jint.wrap P) (jint.wrap M)) (<= (- K) M) (<= M K))))"));
    String reals = "(declare-const a Real) (declare-const b Real) (declare-const c Real)\n"
        + "(declare-const d Real) (declare-const x Real) (declare-const y Real)\n"
        + "(assert (and (<= a x) (<= x b) (<= c y) (<= y d)))";
    check(out, "IntArith MUL, the corners over the reals: the witnesses' product lies within "
        + "the four corner products", "unsat",
        List.of(reals, "(assert (not (and (<= (ra.rmul.lo a b c d) (* x y))",
            "  (<= (* x y) (ra.rmul.hi a b c d)))))"));
    check(out, "IntArith MUL, the corners: with b * d dropped it does not", "sat",
        List.of(reals,
            "(define-fun lo3 () Real (ra.rmin (ra.rmin (* a c) (* a d)) (* b c)))",
            "(define-fun hi3 () Real (ra.rmax (ra.rmax (* a c) (* a d)) (* b c)))",
            "(assert (not (and (<= lo3 (* x y)) (<= (* x y) hi3))))"));
    witnessRule(out, "IntNeg: the lane's -x is congruent to -mx in [-b, -a], Integer.MIN_VALUE "
        + "included", List.of(INT_ONE), "(- mx)", "(jint.neg jx)", "(ra.neg.lo a b)",
        "(ra.neg.hi a b)");
    removedChecks(out);
    for (int d : INT_DIVISORS) {
      String ints = "jint.MIN jint.MAX " + lit(d);
      rule(out, "ConstDivide by " + d + ", over a child interval past int32: whatever the lane "
          + "wrapped to, x / d lies in the int range divided",
          List.of("(declare-const mx Int)", "(define-fun jx () Int (jint.wrap mx))"),
          "(jint.div jx " + lit(d) + ")", "(ra.constdiv.lo " + ints + ")",
          "(ra.constdiv.hi " + ints + ")");
      check(out, "ConstDivide by " + d + ": the child's own ends, one-sided and one past int32, "
          + "need not hold x / d, since division does not keep the residue", "sat",
          List.of(INT_ONE, "(assert (and (= a 0) (= b (+ jint.MAX 1))))",
              "(assert (not (and (<= (ra.constdiv.lo a b " + lit(d) + ") (jint.div jx " + lit(d)
                  + ")) (<= (jint.div jx " + lit(d) + ") (ra.constdiv.hi a b " + lit(d)
                  + ")))))"));
      check(out, "ConstDivide by " + d + ": a symmetric interval past int32 holds the int range, "
          + "so the int range divided lies inside its own quotient", "unsat",
          List.of("(declare-const m1 Int)", "(assert (> m1 jint.MAX))",
              "(assert (not (and (<= (ra.constdiv.lo (- m1) m1 " + lit(d) + ") (ra.constdiv.lo "
                  + ints + ")) (<= (ra.constdiv.hi " + ints + ") (ra.constdiv.hi (- m1) m1 "
                  + lit(d) + ")))))"));
      rule(out, "ConstDivide by " + d + ", over an interval within int32, where the lane value is "
          + "the witness: x / d lies in divideBy's interval",
          List.of(INT_ONE, "(assert (and (jint.in a) (jint.in b)))"),
          "(jint.div jx " + lit(d) + ")", "(ra.constdiv.lo a b " + lit(d) + ")",
          "(ra.constdiv.hi a b " + lit(d) + ")");
    }
    for (int d : INT_DIVISORS) {
      if (d < 2) {
        continue;
      }
      rule(out, "BoundedDivide by " + d + ": x in [0, bound) gives x / d in [0, (bound - 1) / d]",
          List.of("(declare-const x Int) (declare-const bound Int)",
              "(assert (and (<= 0 x) (< x bound) (<= 2 bound) (jint.in bound)))"),
          "(jint.div x " + d + ")", "0", "(ra.boundeddiv.hi bound " + d + ")");
    }
    longLane(out);
    leavesAndPremises(out);
    out.append("\n; The stated rules against VarkaRangeAnalysis.range, on sample trees.\n");
    equations(out, "each rule as stated is the analysis's own answer", analysisPins());
    return out.toString();
  }

  /**
   * What the compiler acts on when it removes a checked int operation's check: with the magnitude
   * of the operation over the operands' lane ranges within int32, the operation on the lane values
   * does not overflow. The sum and the difference need the lane ranges, shown by the refutation
   * over the operands' own intervals; the product and the negation are safe either way, since a
   * magnitude within int32 already puts a negated operand, and each factor beside a non-zero one,
   * within int32.
   */
  private static void removedChecks(StringBuilder out) {
    check(out, "Lane range: an operand's lane value lies in the lane range of its interval",
        "unsat", List.of(INT_ONE,
            "(assert (not (and (<= (ra.lane.lo a b) jx) (<= jx (ra.lane.hi a b)))))"));
    check(out, "Lane range: its interval's own ends, one past int32, need not hold it", "sat",
        List.of(INT_ONE, "(assert (= b (+ jint.MAX 1)))",
            "(assert (not (and (<= a jx) (<= jx b))))"));
    String lanes = "(ra.lane.lo a b) (ra.lane.hi a b) (ra.lane.lo c d) (ra.lane.hi c d)";
    String own = "a b c d";
    for (String[] op : new String[][] {{"ADD", "add", "+"}, {"SUB", "sub", "-"}}) {
      String exact = "(" + op[2] + " jx jy)";
      check(out, "Removed check, IntArith " + op[0] + ": within int32 over the lane ranges, the "
          + "lanes' operation does not overflow", "unsat",
          List.of(INT_GENERAL, withinInt("ra." + op[1], lanes),
              "(assert (not (jint.in " + exact + ")))"));
      check(out, "Removed check, IntArith " + op[0] + ": within int32 over the operands' own "
          + "intervals, it can overflow", "sat",
          List.of(INT_GENERAL, withinInt("ra." + op[1], own),
              "(assert (not (jint.in " + exact + ")))"));
    }
    check(out, "Removed check, IntNeg: within int32, over the operand's own interval too, the "
        + "lane's negation does not overflow", "unsat",
        List.of(INT_ONE, withinInt("ra.neg", "a b"), "(assert (not (jint.in (- jx))))"));
    // The product over the reals, as its corners are: the lanes' values lie in the lane ranges,
    // by the first check above.
    check(out, "Removed check, IntArith MUL: factors in ranges whose corner products are within "
        + "m multiply to within m", "unsat",
        List.of("(declare-const a Real) (declare-const b Real) (declare-const c Real)",
            "(declare-const d Real) (declare-const x Real) (declare-const y Real)",
            "(declare-const m Real)",
            "(assert (and (<= a x) (<= x b) (<= c y) (<= y d)))",
            "(assert (and (<= (- m) (ra.rmul.lo a b c d)) (<= (ra.rmul.hi a b c d) m)))",
            "(assert (not (and (<= (- m) (* x y)) (<= (* x y) m))))"));
  }

  /** The premise that {@code fn}'s interval over {@code args} is within int32 in magnitude. */
  private static String withinInt(String fn, String args) {
    return "(assert (and (<= (- jint.MAX) (" + fn + ".lo " + args + ")) (<= (" + fn + ".hi "
        + args + ") jint.MAX)))";
  }

  /**
   * The long lane's half of the analysis (VARKA-104), in the form the compiler reads it: a long
   * node's interval is bounded only where the lattice's exact arithmetic kept it within the long,
   * so every child's lane value is its witness, and the node's lane value is then the exact
   * value, inside its interval. The cases past the long show the bound is what makes it so: a
   * check comes off a checked long operation only where its candidate's interval is bounded.
   */
  private static void longLane(StringBuilder out) {
    out.append("\n; The long lane (VARKA-104): with every child's interval and the node's own\n"
        + "; within the long, the lane value is the exact value, in the interval. A literal is\n"
        + "; its point, and an int widened to the long lane is in the int range.\n");
    String two = "(declare-const a Int) (declare-const b Int) (declare-const x Int)\n"
        + "(declare-const c Int) (declare-const d Int) (declare-const y Int)\n"
        + "(assert (and (<= a x) (<= x b) (<= c y) (<= y d)))\n"
        + "(assert (and (jlong.in a) (jlong.in b) (jlong.in c) (jlong.in d)))";
    rule(out, "Long IntArith ADD: within the long, the lane's x + y is the exact sum, in "
        + "[a + c, b + d]", List.of(two,
            "(assert (and (jlong.in (ra.add.lo a b c d)) (jlong.in (ra.add.hi a b c d))))"),
        "(jlong.add x y)", "(ra.add.lo a b c d)", "(ra.add.hi a b c d)",
        " (= (jlong.add x y) (+ x y))");
    check(out, "Long IntArith ADD: past the long the lane's sum wraps out of the interval", "sat",
        List.of(two, "(assert (not (and (<= (ra.add.lo a b c d) (jlong.add x y)) "
            + "(<= (jlong.add x y) (ra.add.hi a b c d)))))"));
    rule(out, "Long IntArith SUB: within the long, the lane's x - y is the exact difference, in "
        + "[a - d, b - c]", List.of(two,
            "(assert (and (jlong.in (ra.sub.lo a b c d)) (jlong.in (ra.sub.hi a b c d))))"),
        "(jlong.sub x y)", "(ra.sub.lo a b c d)", "(ra.sub.hi a b c d)",
        " (= (jlong.sub x y) (- x y))");
    // The product's corners are proven over the reals above; what is left is linear: an exact
    // product inside corners within the long is its own wrap.
    check(out, "Long IntArith MUL: an exact product P in [lo, hi] within the long is the lane's "
        + "product", "unsat",
        List.of("(declare-const P Int) (declare-const lo Int) (declare-const hi Int)",
            "(assert (and (<= lo P) (<= P hi) (jlong.in lo) (jlong.in hi)))",
            "(assert (not (= (jlong.wrap P) P)))"));
    check(out, "Long IntArith MUL: with the high corner one past the long it need not be", "sat",
        List.of("(declare-const P Int) (declare-const lo Int) (declare-const hi Int)",
            "(assert (and (<= lo P) (<= P hi) (jlong.in lo) (= hi (+ jlong.MAX 1))))",
            "(assert (not (= (jlong.wrap P) P)))"));
    String one = "(declare-const a Int) (declare-const b Int) (declare-const x Int)\n"
        + "(assert (and (<= a x) (<= x b) (jlong.in a) (jlong.in b)))";
    rule(out, "Long IntNeg: with -a within the long, the lane's -x is the exact negation, in "
        + "[-b, -a]", List.of(one, "(assert (jlong.in (ra.neg.hi a b)))"), "(jlong.neg x)",
        "(ra.neg.lo a b)", "(ra.neg.hi a b)", " (= (jlong.neg x) (- x))");
    check(out, "Long IntNeg: with Long.MIN_VALUE in the interval, -a leaves the long and the "
        + "negation wraps", "sat",
        List.of(one, "(assert (= a jlong.MIN))",
            "(assert (not (= (jlong.neg x) (- x))))"));
    // The offset is the batch's own: the premise is that it is a zone's, 18 hours at most.
    String zone = "(declare-const x Int) (declare-const o Int)\n"
        + "(assert (and (<= (- 64800000000) o) (<= o 64800000000)))";
    rule(out, "ToLocal: the lane's x + o, for an offset o of at most 18 hours, is the exact sum, "
        + "in [a - 18 h, b + 18 h]",
        List.of("(declare-const a Int) (declare-const b Int) " + zone,
            "(assert (and (<= a x) (<= x b)))",
            "(assert (and (jlong.in (ra.zone.lo a b)) (jlong.in (ra.zone.hi a b))))"),
        "(jlong.add x o)", "(ra.zone.lo a b)", "(ra.zone.hi a b)",
        " (= (jlong.add x o) (+ x o))");
    rule(out, "ToInstant: the lane's x - o, for an offset o of at most 18 hours, is the exact "
        + "difference, in [a - 18 h, b + 18 h]",
        List.of("(declare-const a Int) (declare-const b Int) " + zone,
            "(assert (and (<= a x) (<= x b)))",
            "(assert (and (jlong.in (ra.zone.lo a b)) (jlong.in (ra.zone.hi a b))))"),
        "(jlong.sub x o)", "(ra.zone.lo a b)", "(ra.zone.hi a b)",
        " (= (jlong.sub x o) (- x o))");
    // Under GAP_END the lane is the later of x and the end e of the last gap it has reached, less
    // the offset o after that gap. Inside the gap, e - o and s - p are both the change's instant,
    // for the gap's start s and the offset p before it.
    rule(out, "ToInstant under GAP_END: the lane's max(x, e) - o, for the end e of a gap that x is "
        + "in or past and the offset o after it, is the exact difference, in [a - 18 h, b + 18 h]",
        List.of("(declare-const a Int) (declare-const b Int) " + zone,
            "(declare-const e Int) (declare-const s Int) (declare-const p Int)",
            "(assert (and (<= a x) (<= x b) (jlong.in e)))",
            "(assert (and (<= (- 64800000000) p) (<= p 64800000000)))",
            "(assert (=> (< x e) (and (<= s x) (= (- e o) (- s p)))))",
            "(assert (and (jlong.in (ra.zone.lo a b)) (jlong.in (ra.zone.hi a b))))",
            "(define-fun m () Int (ite (< x e) e x))"),
        "(jlong.sub m o)", "(ra.zone.lo a b)", "(ra.zone.hi a b)",
        " (= (jlong.sub m o) (- m o))");
    operandRangeRules(out);
    check(out, "WidenLane to the long lane: a widened int lane value is in the int range, and in "
        + "its child's interval where that lies within int32", "unsat",
        List.of("(declare-const lo Int) (declare-const hi Int) (declare-const m Int)",
            "(assert (and (<= lo m) (<= m hi) (jint.in lo) (jint.in hi)))",
            "(define-fun v () Int (i2l (jint.wrap m)))",
            "(assert (not (and (jint.in v) (<= lo v) (<= v hi))))"));
    check(out, "WidenLane to the long lane: a child interval past int32 need not hold the lane "
        + "value, which is why the analysis answers the int range there", "sat",
        List.of("(declare-const lo Int) (declare-const hi Int) (declare-const m Int)",
            "(assert (and (<= lo m) (<= m hi) (= hi (+ jint.MAX 1))))",
            "(define-fun v () Int (i2l (jint.wrap m)))",
            "(assert (not (and (<= lo v) (<= v hi))))"));
  }

  /**
   * The tests that drop the check of {@code date_add}, {@code date_sub} and {@code next_day}. Each
   * takes the operand's lane to be its exact day.
   */
  private static void dayShiftTests(StringBuilder out) {
    out.append("\n; The day shifts' tests (shiftNeedsNoCheck, clearOfDateEnds).\n");
    long reach = 1L << 30;
    for (String[] op : new String[][] {{"add", "+"}, {"sub", "-"}}) {
      String exact = "(" + op[1] + " d v)";
      String lane = "(define-fun j () Int (jint." + op[0] + " d v))";
      check(out, "shiftNeedsNoCheck, literal " + op[0] + ": where the moved interval lies in "
          + "int32, the lane is the exact day", "unsat", List.of(
          "(declare-const lo Int) (declare-const hi Int) (declare-const d Int)",
          "(declare-const v Int)", "(assert (and (jint.in d) (jint.in v) (<= lo d) (<= d hi)))",
          "(assert (and (jint.in (" + op[1] + " lo v)) (jint.in (" + op[1] + " hi v))))", lane,
          "(assert (not (= j " + exact + ")))"));
      for (long within : new long[] {reach, Integer.MAX_VALUE}) {
        check(out, "shiftNeedsNoCheck, runtime " + op[0] + " of a day within " + within
            + ": a lane the calendar's guard passes is the exact day",
            within == reach ? "unsat" : "sat", List.of(
            "(declare-const d Int) (declare-const v Int)",
            "(assert (and (jint.in v) (<= (- " + within + ") d) (<= d " + within + ")))", lane,
            "(assert (and (<= " + lit(VarkaChrono.NARROW_MIN_DAYS) + " j) (<= j "
                + lit(VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS) + ")))",
            "(assert (not (= j " + exact + ")))"));
      }
    }
    // next_day over d with k = dayOfWeek - 1, and trunc to a week: next_day, Monday, over d - 7.
    long min = Integer.MIN_VALUE;
    long max = Integer.MAX_VALUE;
    String admitted = "(<= (+ " + lit(min) + " 11) d) (<= d (- " + max + " 7)) ";
    nextDay(out, "next_day's shift is exact over an admitted day", "unsat", 0,
        admitted + "(<= (- 1) k) (<= k 5)");
    nextDay(out, "trunc to a week is exact over an admitted day", "unsat", 7,
        admitted + "(= k 3)");
    nextDay(out, "next_day's shift is not exact 5 days clear of the lower end", "sat", 0,
        "(= d " + lit(min + 5) + ") (= k 5)");
    nextDay(out, "nor 6 days clear of the upper end", "sat", 0,
        "(= d " + lit(max - 6) + ") (= k 1)");
    nextDay(out, "trunc to a week is not exact 10 days clear of the lower end", "sat", 7,
        "(= d " + lit(min + 10) + ") (= k 3)");
  }

  /**
   * One check of next_day's lane over {@code d - back} under {@code given}: its value is the exact
   * {@code d - back + 1 + floorMod(k - (d - back), 7)}.
   */
  private static void nextDay(
      StringBuilder out, String what, String expect, int back, String given) {
    check(out, "clearOfDateEnds: " + what, expect, List.of(
        "(declare-const d Int) (declare-const k Int)", "(assert (and " + given + "))",
        "(define-fun b () Int (jint.sub d " + back + "))",
        "(define-fun j () Int (jint.add (jint.add b 1) (jint.floorMod (jint.sub k b) 7)))",
        "(assert (not (and (= b (- d " + back + ")) (= j (+ b 1 (mod (- k b) 7))))))"));
  }

  /**
   * The arms over leaves and over premises: what a lane holds where the analysis answers from the
   * node alone, or from a runtime check or from the compiler's admission of a calendar node. The
   * premise is written into each check, so that the claim cannot be read without it.
   */
  private static void leavesAndPremises(StringBuilder out) {
    dayShiftTests(out);
    out.append("\n; The leaves, and the arms that rest on a premise: a runtime check the emitter\n"
        + "; writes, or the compiler's admission of a calendar node's day. A premise is stated as\n"
        + "; an assertion, and the test that enforces it is named in VarkaRangeProofsSuite.\n");
    for (int bits : new int[] {Byte.SIZE, Short.SIZE}) {
      long max = (1L << (bits - 1)) - 1;
      rule(out, "ColumnRef on a " + bits + "-bit lane: any bit pattern, sign-extended, lies in "
          + "the type's range", List.of("(declare-const u Int)",
              "(assert (and (<= 0 u) (< u " + (1L << bits) + ")))",
              "(define-fun v () Int (ite (<= u " + max + ") u (- u " + (1L << bits) + ")))"),
          "v", lit(-max - 1), lit(max));
      rule(out, "WidenLane over a " + bits + "-bit lane: the sign extension keeps the value",
          List.of("(declare-const x Int)",
              "(assert (and (<= " + lit(-max - 1) + " x) (<= x " + max + ")))"),
          "(i2l x)", lit(-max - 1), lit(max));
    }
    rule(out, "LiteralSlot on the long lane: a long literal is the point [v, v]",
        List.of("(declare-const v Int)", "(assert (jlong.in v))"), "v", "v", "v");
    rule(out, "CondValue: a condition read as a value is 0 or 1",
        List.of("(declare-const c Bool)"), "(ite c 1 0)", "0", "1");
    rule(out, "NullValue: the vector under a typed null is zero", List.of(), "0", "0", "0");
    var bits = new ArrayList<String>();
    var sum = new StringBuilder("(+");
    for (int i = 0; i < Long.SIZE; i++) {
      bits.add("(declare-const b" + i + " Int) (assert (and (<= 0 b" + i + ") (<= b" + i
          + " 1)))");
      sum.append(" b").append(i);
    }
    rule(out, "BitCount: a count of " + Long.SIZE + " bits is 0 to " + Long.SIZE, bits,
        sum.append(')').toString(), "0", lit(Long.SIZE));
    rule(out, "NarrowLane over BitCount: truncation to int keeps a count",
        List.of("(declare-const v Int)", "(assert (and (<= 0 v) (<= v " + Long.SIZE + ")))"),
        "(l2i v)", "0", lit(Long.SIZE));
    rule(out, "GuardedRange: a lane that neither compare of the guard reports lies in its bounds",
        List.of("(declare-const x Int) (declare-const lo Int) (declare-const hi Int)",
            "(assert (<= lo hi))", "(assert (not (or (< x lo) (> x hi))))"),
        "x", "lo", "hi");
    String narrow = lit(((VarkaValueRange.Bounded) VarkaRangeAnalysis.NARROW).lo());
    String narrowMax = lit(((VarkaValueRange.Bounded) VarkaRangeAnalysis.NARROW).hi());
    rule(out, "GuardedDay: a day the guard does not report lies in NARROW",
        List.of("(declare-const x Int)",
            "(assert (not (or (< x " + narrow + ") (> x " + narrowMax + "))))"),
        "x", narrow, narrowMax);
    for (String op : new String[] {"add", "sub"}) {
      rule(out, (op.equals("add") ? "AddDays" : "SubDays") + " by a column under ARMED: a lane "
          + "the producer guard does not report lies in NARROW, however the day or the offset "
          + "wrapped", List.of("(declare-const d Int) (declare-const o Int)",
              "(define-fun jn () Int (jint." + op + " (jint.wrap d) (jint.wrap o)))",
              "(assert (not (or (< jn " + narrow + ") (> jn " + narrowMax + "))))"),
          "jn", narrow, narrowMax);
    }
    // The calendar consumers' shifts. Unlike next_day's, these hold of a day the compiler has
    // admitted, so its lane is its witness; range_calendar.smt2 proves each shift's bounds.
    String admitted = "(declare-const lo Int) (declare-const hi Int) (declare-const m Int)\n"
        + "(assert (and (<= " + lit(VarkaChrono.NARROW_MIN_DAYS) + " lo) (<= lo m) (<= m hi) "
        + "(<= hi " + lit(VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS) + ")))";
    VarkaRangeAnalysis.Shift lastDay = VarkaRangeAnalysis.LAST_DAY_SHIFT;
    VarkaRangeAnalysis.Shift trunc = VarkaRangeAnalysis.TRUNC_SHIFT;
    String[][] shifts = {
        {"LastDay", lit(lastDay.lo()), lit(lastDay.hi())},
        {"TruncDate and TruncDateDynamic", lit(trunc.lo()), lit(trunc.hi())}};
    for (String[] shift : shifts) {
      rule(out, shift[0] + " over an admitted day: the lane's d + s with s in the calendar's "
          + "shift is in [lo + s0, hi + s1]", List.of(admitted, "(declare-const s Int)",
              "(assert (and (<= " + shift[1] + " s) (<= s " + shift[2] + ")))"),
          "(jint.add (jint.wrap m) s)",
          "(ra.shift.lo lo hi " + shift[1] + " " + shift[2] + ")",
          "(ra.shift.hi lo hi " + shift[1] + " " + shift[2] + ")");
    }
    String months = "(declare-const k Int) (declare-const s Int)\n"
        + "(assert (and (<= " + lit(VarkaChrono.MONTH_ARITH_MIN_MONTHS) + " k) (<= k "
        + lit(VarkaChrono.MONTH_ARITH_MAX_MONTHS) + ")))";
    String s0 = "(ra.min (* " + VarkaRangeAnalysis.MONTH_DAYS_MIN + " k) (* "
        + VarkaRangeAnalysis.MONTH_DAYS_MAX + " k))";
    String s1 = "(ra.max (* " + VarkaRangeAnalysis.MONTH_DAYS_MIN + " k) (* "
        + VarkaRangeAnalysis.MONTH_DAYS_MAX + " k))";
    rule(out, "AddMonths by a literal k over an admitted day: the lane's d + s is in "
        + "[lo + s0(k), hi + s1(k)]",
        List.of(admitted, months, "(assert (and (<= " + s0 + " s) (<= s " + s1 + ")))"),
        "(jint.add (jint.wrap m) s)", "(+ lo " + s0 + ")", "(+ hi " + s1 + ")");
    String cMin =
        lit((long) VarkaRangeAnalysis.MONTH_DAYS_MAX * VarkaChrono.MONTH_ARITH_MIN_MONTHS);
    String cMax =
        lit((long) VarkaRangeAnalysis.MONTH_DAYS_MAX * VarkaChrono.MONTH_ARITH_MAX_MONTHS);
    rule(out, "AddMonths by a column over an admitted day: the lane's d + s is in the guard's "
        + "extremes of the longest month", List.of(admitted, "(declare-const s Int)",
            "(assert (and (<= " + cMin + " s) (<= s " + cMax + ")))"),
        "(jint.add (jint.wrap m) s)", "(ra.shift.lo lo hi " + cMin + " " + cMax + ")",
        "(ra.shift.hi lo hi " + cMin + " " + cMax + ")");
    rule(out, "boundedByIntMax: an interval of magnitude within int32 holds the lane value, "
        + "within that magnitude", List.of("(declare-const a Int) (declare-const b Int) "
            + "(declare-const m Int)", "(assert (and (<= a m) (<= m b)))",
            "(assert (<= (ra.mag a b) jint.MAX))"),
        "(jint.wrap m)", "(- (ra.mag a b))", "(ra.mag a b)");
    anyDivisor(out);
  }

  /**
   * The quotient's interval for every divisor, symbolic: what {@code divideBy} answers for a
   * {@code ConstDivide} on either lane, whatever constant the query or a lowering divides by, and
   * for a {@code BoundedDivide}.
   */
  private static void anyDivisor(StringBuilder out) {
    out.append("\n; Division by any constant: q = x / d truncating is the q with x = q d + r, |r| "
        + "< |d|,\n; and r zero or of x's sign. It is monotone in x, and only MIN / -1, which the "
        + "plan refuses,\n; leaves the lane.\n");
    String declare = "(declare-const d Int) (declare-const x Int)";
    check(out, "Any divisor: the prelude's trunc.div is that quotient", "unsat",
        List.of(declare, "(assert (not (= d 0)))",
            "(assert (not (ra.quo x d (trunc.div x d) (- x (* (trunc.div x d) d)))))"));
    check(out, "Any divisor: the floor quotient is not", "sat",
        List.of(declare, "(assert (> d 0))",
            "(assert (not (ra.quo x d (div x d) (- x (* (div x d) d)))))"));
    var three = new ArrayList<String>();
    three.add("(declare-const d Int)");
    for (String v : new String[] {"a", "x", "b"}) {
      three.add("(declare-const " + v + " Int) (declare-const q" + v + " Int) (declare-const r"
          + v + " Int)");
      three.add("(assert (ra.quo " + v + " d q" + v + " r" + v + "))");
    }
    three.add("(assert (and (<= a x) (<= x b)))");
    var up = new ArrayList<>(three);
    up.add("(assert (> d 0))");
    rule(out, "Any divisor above zero: a <= x <= b gives a / d <= x / d <= b / d", up, "qx", "qa",
        "qb");
    var down = new ArrayList<>(three);
    down.add("(assert (< d 0))");
    rule(out, "Any divisor below zero: a <= x <= b gives b / d <= x / d <= a / d", down, "qx",
        "qb", "qa");
    for (String type : new String[] {"jint", "jlong"}) {
      check(out, "Any divisor but -1: the quotient of " + type + " values stays in " + type,
          "unsat", List.of(declare + " (declare-const q Int) (declare-const r Int)",
              "(assert (and (not (= d 0)) (not (= d (- 1))) (" + type + ".in x) (" + type
                  + ".in d) (ra.quo x d q r)))",
              "(assert (not (" + type + ".in q)))"));
    }
  }

  /** The analysis's answers on sample trees, as equations over the stated rules. */
  private static List<String> analysisPins() {
    int[] lits = {10, -3, 7};
    IntUnaryOperator table = i -> lits[i];
    var c0 = new VarkaLeafNodes.ColumnRef(0);
    var c1 = new VarkaLeafNodes.ColumnRef(1);
    var slot0 = new VarkaLeafNodes.LiteralSlot(0);
    var slot1 = new VarkaLeafNodes.LiteralSlot(1);
    var slot2 = new VarkaLeafNodes.LiteralSlot(2);
    var eqs = new ArrayList<String>();
    Range contract = day(c0, table);
    String c = ends(contract);
    pinEnds(eqs, "ra.nextday", c, day(new VarkaDateNodes.NextDay(c0, c1), table));
    pinEnds(eqs, "ra.thursday", c, day(new VarkaDateNodes.ThursdayOf(c0), table));
    var added = new VarkaDateNodes.AddDays(c0, slot0);
    pinEnds(eqs, "ra.dayshift", c + " " + lits[0], day(added, table));
    pinEnds(eqs, "ra.dayshift", c + " " + lit(-lits[0]),
        day(new VarkaDateNodes.SubDays(c0, slot0), table));
    pinEnds(eqs, "ra.hull", c + " " + ends(day(added, table)),
        day(new VarkaChoiceNodes.Greatest(c0, added), table));
    eqs.add("(= (ra.lit.m " + lit(lits[1]) + ") " + magnitude(slot1, table) + ")");
    eqs.add("(= (ra.datediff.m " + c + " " + c + ") "
        + magnitude(new VarkaDateNodes.DateDiff(c0, c1), table) + ")");
    // The arithmetic, on symmetric operands (two literals) and on asymmetric ones (two bounded
    // divisions, [0, 52] and [0, 3]), which is where SUB's old answer was the sum's.
    var weeks = VarkaDivisionNodes.BoundedDivide.of(new VarkaChronoNodes.DayOfYear(c0), 7, 367);
    var quarters = VarkaDivisionNodes.BoundedDivide.of(new VarkaChronoNodes.Month(c0), 4, 13);
    for (VarkaVectorIR[] operands : new VarkaVectorIR[][] {{slot0, slot2}, {weeks, quarters}}) {
      String ab = ends(intRange(operands[0], table));
      String cd = ends(intRange(operands[1], table));
      for (VarkaVectorIR.IntOp op : VarkaVectorIR.IntOp.values()) {
        // A lanewise divide is a floating lane's only (VARKA-342): the IR refuses it over these
        // int operands, and an integral division is the ConstDivide pinned below.
        if (op == VarkaVectorIR.IntOp.DIV) {
          continue;
        }
        var node = new VarkaIntNodes.IntArith(op, VarkaVectorIR.Overflow.WRAP, operands[0],
            operands[1]);
        pinEnds(eqs, "ra." + op.name().toLowerCase(Locale.ROOT), ab + " " + cd,
            intRange(node, table));
      }
      pinEnds(eqs, "ra.neg", ab,
          intRange(new VarkaIntNodes.IntNeg(VarkaVectorIR.Overflow.FAIL, operands[0]), table));
    }
    var product = new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.MUL, VarkaVectorIR.Overflow.WRAP,
        new VarkaChronoNodes.Year(c0), slot2);
    VarkaVectorIR count = new VarkaIntNodes.BitCount(c0);
    VarkaVectorIR power = count;
    for (int i = 0; i < 4; i++) {
      power = new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.MUL, VarkaVectorIR.Overflow.WRAP,
          power, count);
    }
    // [0, 2^31], one past int32.
    var past = new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.ADD, VarkaVectorIR.Overflow.WRAP,
        power, power);
    for (long[] ends : new long[][] {{-3, 7}, {0, 1L << 31}}) {
      pinEnds(eqs, "ra.lane", ends(ends),
          VarkaRangeAnalysis.onIntLane(VarkaValueRange.of(ends[0], ends[1])));
    }
    for (int d : INT_DIVISORS) {
      pinEnds(eqs, "ra.constdiv", ends(VarkaRangeAnalysis.INT_RANGE) + " " + lit(d),
          intRange(new VarkaDivisionNodes.ConstDivide(past, d), table));
      pinEnds(eqs, "ra.constdiv", ends(intRange(product, table)) + " " + lit(d),
          intRange(new VarkaDivisionNodes.ConstDivide(product, d), table));
      pinEnds(eqs, "ra.constdiv", ends(intRange(weeks, table)) + " " + lit(d),
          intRange(new VarkaDivisionNodes.ConstDivide(weeks, d), table));
    }
    eqs.add("(= (ra.boundeddiv.hi 367 7) " + lit(((VarkaValueRange.Bounded) intRange(weeks,
        table)).hi()) + ")");
    leafAndPremisePins(eqs, table);
    return eqs;
  }

  /** The pins of the arms {@link #leavesAndPremises} states, and of the pinless ones beside. */
  private static void leafAndPremisePins(List<String> eqs, IntUnaryOperator table) {
    var c0 = new VarkaLeafNodes.ColumnRef(0);
    var c1 = new VarkaLeafNodes.ColumnRef(1);
    var slot0 = new VarkaLeafNodes.LiteralSlot(0);
    var slot1 = new VarkaLeafNodes.LiteralSlot(1);
    Range contract = day(c0, table);
    String c = ends(contract);
    // The leaves.
    pin(eqs, intRange(new VarkaLeafNodes.ColumnRef(0, VarkaVectorIR.LaneType.BYTE), table),
        Byte.MIN_VALUE, Byte.MAX_VALUE);
    pin(eqs, intRange(new VarkaLeafNodes.ColumnRef(0, VarkaVectorIR.LaneType.SHORT), table),
        Short.MIN_VALUE, Short.MAX_VALUE);
    pin(eqs, intRange(new VarkaConversionNodes.WidenLane(new VarkaLeafNodes.ColumnRef(0,
        VarkaVectorIR.LaneType.BYTE), VarkaVectorIR.LaneType.INT), table),
        Byte.MIN_VALUE, Byte.MAX_VALUE);
    pin(eqs, intRange(new VarkaConversionNodes.WidenLane(new VarkaLeafNodes.ColumnRef(0,
        VarkaVectorIR.LaneType.SHORT), VarkaVectorIR.LaneType.LONG), table),
        Short.MIN_VALUE, Short.MAX_VALUE);
    pin(eqs, day(slot1, table), table.applyAsInt(1), table.applyAsInt(1));
    pin(eqs, intRange(new VarkaChoiceNodes.CondValue(new VarkaCondNodes.IsNotNull(c0),
        VarkaVectorIR.LaneType.INT), table), 0, 1);
    pin(eqs, intRange(new VarkaLeafNodes.NullValue(VarkaVectorIR.LaneType.INT), table), 0, 0);
    pin(eqs, intRange(new VarkaIntNodes.BitCount(c0), table), 0, Long.SIZE);
    pin(eqs, intRange(new VarkaConversionNodes.NarrowLane(new VarkaIntNodes.BitCount(
        new VarkaLeafNodes.ColumnRef(0, VarkaVectorIR.LaneType.LONG))), table), 0, Long.SIZE);
    // The guards, and the column day shift that rests on the producer guard.
    pin(eqs, intRange(new VarkaConversionNodes.GuardedRange(c0, -12, 7), table), -12, 7);
    pin(eqs, day(new VarkaDateNodes.GuardedDay(c0), table), VarkaChrono.NARROW_MIN_DAYS,
        VarkaChrono.NARROW_MAX_DAYS);
    for (VarkaVectorIR shifted : new VarkaVectorIR[] {new VarkaDateNodes.AddDays(c0, c1),
        new VarkaDateNodes.SubDays(c0, c1)}) {
      pin(eqs, VarkaRangeAnalysis.range(shifted, VarkaRangeAnalysis.Kind.DAY,
          VarkaRangeAnalysis.GuardPolicy.ARMED, table), VarkaChrono.NARROW_MIN_DAYS,
          VarkaChrono.NARROW_MAX_DAYS);
    }
    // The hulls not pinned above.
    var added = new VarkaDateNodes.AddDays(c0, slot0);
    String hull = c + " " + ends(day(added, table));
    pinEnds(eqs, "ra.hull", hull, day(new VarkaChoiceNodes.Least(c0, added), table));
    pinEnds(eqs, "ra.hull", hull, day(new VarkaChoiceNodes.IfElse(
        new VarkaCondNodes.IsNotNull(c0), c0, added), table));
    // The calendar consumers' shifts, and the dates and fields they publish.
    VarkaRangeAnalysis.Shift lastDay = VarkaRangeAnalysis.LAST_DAY_SHIFT;
    VarkaRangeAnalysis.Shift trunc = VarkaRangeAnalysis.TRUNC_SHIFT;
    pinEnds(eqs, "ra.shift", c + " " + lit(lastDay.lo()) + " " + lit(lastDay.hi()),
        day(new VarkaChronoNodes.LastDay(c0), table));
    String truncArgs = c + " " + lit(trunc.lo()) + " " + lit(trunc.hi());
    pinEnds(eqs, "ra.shift", truncArgs, day(new VarkaChronoNodes.TruncDate(c0,
        VarkaVectorIR.TruncLevel.YEAR), table));
    pinEnds(eqs, "ra.shift", truncArgs, day(new VarkaChronoNodes.TruncDateDynamic(c0, c1), table));
    for (int slot : new int[] {0, 1}) {
      long k = table.applyAsInt(slot);
      long a = VarkaRangeAnalysis.MONTH_DAYS_MIN * k;
      long b = VarkaRangeAnalysis.MONTH_DAYS_MAX * k;
      pinEnds(eqs, "ra.shift", c + " " + lit(Math.min(a, b)) + " " + lit(Math.max(a, b)),
          day(new VarkaChronoNodes.AddMonths(c0, new VarkaLeafNodes.LiteralSlot(slot)), table));
    }
    pinEnds(eqs, "ra.shift", c + " "
        + lit((long) VarkaRangeAnalysis.MONTH_DAYS_MAX * VarkaChrono.MONTH_ARITH_MIN_MONTHS) + " "
        + lit((long) VarkaRangeAnalysis.MONTH_DAYS_MAX * VarkaChrono.MONTH_ARITH_MAX_MONTHS),
        day(new VarkaChronoNodes.AddMonths(c0, c1), table));
    var made = (VarkaValueRange.Bounded) VarkaRangeAnalysis.MAKE_DATE;
    pin(eqs, day(new VarkaChronoNodes.MakeDate(c0, c1, c1, false), table), made.lo(), made.hi());
    VarkaVectorIR[] fields = {new VarkaChronoNodes.Year(c0), new VarkaChronoNodes.Month(c0),
        new VarkaChronoNodes.DayOfMonth(c0), new VarkaChronoNodes.Quarter(c0),
        new VarkaChronoNodes.DayOfYear(c0), new VarkaChronoNodes.WeekOfYear(
            new VarkaDateNodes.ThursdayOf(c0)), new VarkaDateNodes.DayOfWeek(c0),
        new VarkaDateNodes.DayOfWeekIso(c0), new VarkaDateNodes.WeekDay(c0)};
    int[] magnitudes = {VarkaChrono.YEAR_FIELD_MAGNITUDE, VarkaRangeAnalysis.MONTH_MAGNITUDE,
        VarkaRangeAnalysis.DAY_OF_MONTH_MAGNITUDE, VarkaRangeAnalysis.QUARTER_MAGNITUDE,
        VarkaRangeAnalysis.DAY_OF_YEAR_MAGNITUDE, VarkaRangeAnalysis.WEEK_OF_YEAR_MAGNITUDE,
        VarkaRangeAnalysis.DAY_OF_WEEK_MAGNITUDE, VarkaRangeAnalysis.DAY_OF_WEEK_MAGNITUDE,
        VarkaRangeAnalysis.WEEK_DAY_MAGNITUDE};
    for (int i = 0; i < fields.length; i++) {
      pin(eqs, intRange(fields[i], table), -magnitudes[i], magnitudes[i]);
    }
    // The long lane: its literals, arithmetic, widening and division.
    long[] longLits = {1_000_000L, -7L};
    var longs = new VarkaRangeAnalysis.Literals(table,
        slot -> OptionalLong.of(longLits[slot]));
    Function<VarkaVectorIR, Range> onLong = node -> VarkaRangeAnalysis.range(node,
        VarkaRangeAnalysis.Kind.INT, VarkaRangeAnalysis.GuardPolicy.NONE, longs,
        VarkaRangeAnalysis.NO_COLUMNS);
    var l0 = new VarkaLeafNodes.LiteralSlot(0, VarkaVectorIR.LaneType.LONG);
    var l1 = new VarkaLeafNodes.LiteralSlot(1, VarkaVectorIR.LaneType.LONG);
    pin(eqs, onLong.apply(l1), longLits[1], longLits[1]);
    String args = ends(onLong.apply(l0)) + " " + ends(onLong.apply(l1));
    for (VarkaVectorIR.IntOp op : new VarkaVectorIR.IntOp[] {VarkaVectorIR.IntOp.ADD,
        VarkaVectorIR.IntOp.SUB, VarkaVectorIR.IntOp.MUL}) {
      pinEnds(eqs, "ra." + op.name().toLowerCase(Locale.ROOT), args, onLong.apply(
          new VarkaIntNodes.IntArith(op, VarkaVectorIR.Overflow.WRAP, l0, l1)));
    }
    pinEnds(eqs, "ra.neg", ends(onLong.apply(l0)),
        onLong.apply(new VarkaIntNodes.IntNeg(VarkaVectorIR.Overflow.FAIL, l0)));
    pinEnds(eqs, "ra.zone", ends(onLong.apply(l0)),
        onLong.apply(new VarkaZoneNodes.ToLocal(l0, 0)));
    for (VarkaZoneNodes.Resolve rule : VarkaZoneNodes.Resolve.values()) {
      pinEnds(eqs, "ra.zone", ends(onLong.apply(l0)),
          onLong.apply(new VarkaZoneNodes.ToInstant(l0, 0, rule)));
    }
    pinEnds(eqs, "ra.zone", ends(onLong.apply(l0)),
        onLong.apply(new VarkaZoneNodes.ToInstantKept(l0, l1, 0)));
    pinOperandRange(eqs);
    pin(eqs, onLong.apply(new VarkaConversionNodes.WidenLane(new VarkaConversionNodes.GuardedRange(
        c0, -12, 7))), -12, 7);
    pinEnds(eqs, "ra.constdiv", ends(onLong.apply(l0)) + " " + lit(LONG_DIVISORS.get(0)),
        onLong.apply(new VarkaDivisionNodes.ConstDivide(l0, LONG_DIVISORS.get(0),
            VarkaDivisionNodes.ConstDivide.EXACT_DIVIDEND_BOUND)));
  }

  /**
   * The two rules of {@link VarkaOperandRange} that are no operation of the lattice: a shift
   * right, one statement a count, and the mask of a value by a sign word.
   */
  private static void operandRangeRules(StringBuilder out) {
    String ab = "(declare-const a Int) (declare-const b Int) (declare-const x Int)";
    String in = "(assert (and (jlong.in a) (<= a x) (<= x b) (jlong.in b)))";
    var escapes = new StringBuilder("(assert (or");
    for (int s = 0; s < 64; s++) {
      escapes.append("\n  (not (<= (ra.shr.lo a b ").append(s).append(") (jlong.shr x ").append(s)
          .append(") (ra.shr.hi a b ").append(s).append(")))");
    }
    check(out, "VarkaOperandRange's shift right: x >> s is in [a >> s, b >> s] for every count s",
        "unsat", List.of(ab, in, escapes.append("))").toString()));
    rule(out, "VarkaOperandRange's shift right by 13, a day's", List.of(ab, in),
        "(jlong.shr x 13)", "(ra.shr.lo a b 13)", "(ra.shr.hi a b 13)");
    rule(out, "VarkaOperandRange's sign mask: s & v for a sign word s in [x, y] and v in [c, d] "
        + "is v, 0 or either", List.of("(declare-const x Int) (declare-const y Int) "
            + "(declare-const c Int) (declare-const d Int) (declare-const s Int) "
            + "(declare-const v Int)",
            "(assert (and (<= (- 1) x) (<= x s) (<= s y) (<= y 0)))",
            "(assert (and (jlong.in c) (<= c v) (<= v d) (jlong.in d)))"),
        "(jlong.and.sign s v)", "(ra.sign.lo x y c d)", "(ra.sign.hi x y c d)");
  }

  /** The code's ends of those two rules at sample intervals are the proven functions'. */
  private static void pinOperandRange(List<String> eqs) {
    var a = new VarkaLeafNodes.ColumnRef(0, VarkaVectorIR.LaneType.LONG);
    var b = new VarkaLeafNodes.ColumnRef(1, VarkaVectorIR.LaneType.LONG);
    var count = new VarkaLeafNodes.LiteralSlot(0, VarkaVectorIR.LaneType.LONG);
    var shift = new VarkaIntNodes.BitOp(VarkaVectorIR.BitOpKind.SHR, a, count);
    var mask = new VarkaIntNodes.BitOp(VarkaVectorIR.BitOpKind.AND, shift, b);
    long[] v = {-70, 900};
    for (long[] x : new long[][] {{-86_400_000_001L, 5}, {3, 1L << 40}, {-9, -2}}) {
      for (int s : new int[] {0, 13, 63}) {
        pinEnds(eqs, "ra.shr", ends(x) + " " + s, VarkaOperandRangeSuite.rangeOf(shift, s, x));
      }
      pinEnds(eqs, "ra.sign", ends(new long[] {x[0] >> 63, x[1] >> 63}) + " " + ends(v),
          VarkaOperandRangeSuite.rangeOf(mask, 63, x, v));
    }
  }

  /** {@code result}'s ends are the proven rule's ({@code lo}, {@code hi}). */
  private static void pin(List<String> eqs, Range result, long lo, long hi) {
    if (!(result instanceof VarkaValueRange.Bounded b)) {
      throw new IllegalStateException("the analysis answers UNKNOWN at a sample stated as ["
          + lo + ", " + hi + "]");
    }
    eqs.add("(= " + lit(lo) + " " + lit(b.lo()) + ")");
    eqs.add("(= " + lit(hi) + " " + lit(b.hi()) + ")");
  }

  private static Range day(VarkaVectorIR node, IntUnaryOperator table) {
    return VarkaRangeAnalysis.range(node, VarkaRangeAnalysis.Kind.DAY,
        VarkaRangeAnalysis.GuardPolicy.NONE, table);
  }

  private static Range intRange(VarkaVectorIR node, IntUnaryOperator table) {
    return VarkaRangeAnalysis.range(node, VarkaRangeAnalysis.Kind.INT,
        VarkaRangeAnalysis.GuardPolicy.NONE, table);
  }

  private static long magnitude(VarkaVectorIR node, IntUnaryOperator table) {
    return VarkaRangeAnalysis.magnitude(node, table).getAsLong();
  }

  private static String ends(Range r) {
    VarkaValueRange.Bounded b = (VarkaValueRange.Bounded) r;
    return lit(b.lo()) + " " + lit(b.hi());
  }

  /** The years the calendar's closed forms are pinned to the JVM at: the sign, century and era
   * edges, the epoch, and the admitted and published ranges' ends. */
  private static List<Integer> pinYears() {
    var years = new LinkedHashSet<Integer>();
    for (int y : new int[] {LocalDate.ofEpochDay(VarkaChrono.NARROW_MIN_DAYS).getYear(),
        LocalDate.ofEpochDay(VarkaChrono.NARROW_MIN_DAYS).getYear() + 1, -401, -400, -399, -101,
        -100, -99, -5, -4, -1, 0, 1, 3, 4, 99, 100, 101, 399, 400, 401, 1969, 1970, 1972, 2000,
        2024, 9999, VarkaChrono.MAKE_DATE_MIN_YEAR, VarkaChrono.MAKE_DATE_MAX_YEAR,
        LocalDate.ofEpochDay(VarkaChrono.NARROW_MAX_DAYS).getYear(),
        LocalDate.ofEpochDay(VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS).getYear() - 1,
        LocalDate.ofEpochDay(VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS).getYear()}) {
      years.add(y);
    }
    return new ArrayList<>(years);
  }

  /**
   * {@code range_calendar.smt2}: the calendar rules of {@code VarkaRangeAnalysis} over
   * {@code java.time}'s own closed forms, which are pinned to the JVM.
   */
  static String rangeCalendar() {
    int yMin = LocalDate.ofEpochDay(VarkaChrono.NARROW_MIN_DAYS).getYear();
    int yMax = LocalDate.ofEpochDay(VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS).getYear();
    int kMin = VarkaChrono.MONTH_ARITH_MIN_MONTHS;
    int kMax = VarkaChrono.MONTH_ARITH_MAX_MONTHS;
    int dMin = VarkaRangeAnalysis.MONTH_DAYS_MIN;
    int dMax = VarkaRangeAnalysis.MONTH_DAYS_MAX;
    VarkaRangeAnalysis.Shift lastDay = VarkaRangeAnalysis.LAST_DAY_SHIFT;
    VarkaRangeAnalysis.Shift trunc = VarkaRangeAnalysis.TRUNC_SHIFT;
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The calendar rules of VarkaRangeAnalysis (VARKA-281), over java.time's own closed forms:
        ; LocalDate.isLeapYear, Month.length, LocalDate.toEpochDay with both of its sign branches
        ; and plusMonths's floorDiv and resolvePreviousValid, transcribed from the JDK's source and
        ; pinned to the JVM below at the sign, century and era edges and the ranges' ends. The
        ; day rules each move a child's interval by a shift whose ends are the analysis's own
        ; constants, the field rules answer a magnitude; the claims are over every valid date of
        ; the admitted years, which cover the days the compiler admits a calendar node for,
        ; [NARROW_MIN_DAYS, NARROW_DECOMPOSE_MAX_DAYS]. A rule narrowed by one is refuted beside
        ; each claim. add_months with the month count symbolic is one check split by the signs of
        ; the count, the year and the target year: as one check it takes Z3 12 s and cvc5 cannot
        ; decide it under QF_NIA (VARKA-281.md 2.3); the file declares ALL. The weekday fields and
        ; weekofyear are stated over the forms the lanes compute; that each form is java.time's
        ; field, like every rule here, is VarkaRangeRulesSuite's sweep of the admitted range.
        """);
    out.append(rendered("ALL"));
    out.append("""

        (define-fun cal.leap ((y Int)) Bool
          (and (= (mod y 4) 0) (or (not (= (mod y 100) 0)) (= (mod y 400) 0))))
        (define-fun cal.mlen ((y Int) (m Int)) Int
          (ite (= m 2) (ite (cal.leap y) 29 28)
               (ite (or (= m 4) (= m 6) (= m 9) (= m 11)) 30 31)))
        ; LocalDate.toEpochDay: 365 y plus the leap days, by floor for a non-negative year and by
        ; Java's truncating / of the negative year for a negative one; the month's days by
        ; (367 m - 362) / 12 less one or two past February; less DAYS_0000_TO_1970.
        (define-fun cal.epoch ((y Int) (m Int) (d Int)) Int
          (let ((yt (ite (>= y 0)
                         (+ (* 365 y) (- (div (+ y 3) 4) (div (+ y 99) 100)) (div (+ y 399) 400))
                         (- (* 365 y) (+ (- (trunc.div y (- 4)) (trunc.div y (- 100)))
                                         (trunc.div y (- 400)))))))
            (- (+ yt (div (- (* 367 m) 362) 12) (- d 1)
                  (ite (> m 2) (ite (cal.leap y) (- 1) (- 2)) 0))
               719528)))
        ; The Monday on or before an epoch day: 1970-01-01 is a Thursday.
        (define-fun cal.monday ((e Int)) Int (- e (jint.floorMod (jint.add e 3) 7)))
        """);
    var pins = new ArrayList<String>();
    for (int y : pinYears()) {
      for (int m = 1; m <= 12; m++) {
        int len = LocalDate.of(y, m, 1).lengthOfMonth();
        pins.add("(= (cal.mlen " + lit(y) + " " + m + ") " + len + ")");
        for (int d : new int[] {1, 28, len}) {
          pins.add("(= (cal.epoch " + lit(y) + " " + m + " " + d + ") "
              + lit(LocalDate.of(y, m, d).toEpochDay()) + ")");
        }
      }
    }
    equations(out, "cal.epoch and cal.mlen are LocalDate.toEpochDay and lengthOfMonth", pins);
    String date = "(declare-const y Int) (declare-const m Int) (declare-const d Int)\n"
        + "(assert (and (<= " + lit(yMin) + " y) (<= y " + yMax + ") (<= 1 m) (<= m 12) (<= 1 d) "
        + "(<= d (cal.mlen y m))))";
    String target = "(define-fun t () Int (+ (* 12 y) (- m 1) k))\n"
        + "(define-fun ty () Int (div t 12))\n"
        + "(define-fun tm () Int (+ (- t (* 12 ty)) 1))\n"
        + "(define-fun td () Int (ite (<= d (cal.mlen ty tm)) d (cal.mlen ty tm)))\n"
        + "(define-fun shift () Int (- (cal.epoch ty tm td) (cal.epoch y m d)))";
    String months = "(declare-const k Int)\n(assert (and (<= " + lit(kMin) + " k) (<= k " + kMax
        + ")))";
    out.append("\n; add_months by a literal k in [MONTH_ARITH_MIN_MONTHS, MONTH_ARITH_MAX_MONTHS]:"
        + " plusMonths moves a day by\n; " + dMin + "k to " + dMax + "k days, in the order the "
        + "sign puts them.\n");
    for (String[] ks : new String[][] {{"k >= 0", "(>= k 0)"}, {"k < 0", "(< k 0)"}}) {
      for (String[] ys : new String[][] {{"y >= 0", "(>= y 0)"}, {"y < 0", "(< y 0)"}}) {
        for (String[] ts : new String[][] {{"ty >= 0", "(>= ty 0)"}, {"ty < 0", "(< ty 0)"}}) {
          check(out, "add_months, " + ks[0] + ", " + ys[0] + ", " + ts[0] + ": the shift lies in ["
              + "min(" + dMin + "k, " + dMax + "k), max(" + dMin + "k, " + dMax + "k)]", "unsat",
              List.of(date, months, "(assert (and " + ks[1] + " " + ys[1] + "))", target,
                  "(assert " + ts[1] + ")",
                  "(define-fun lo () Int (ite (<= (* " + dMin + " k) (* " + dMax + " k)) (* " + dMin
                      + " k) (* " + dMax + " k)))",
                  "(define-fun hi () Int (ite (<= (* " + dMin + " k) (* " + dMax + " k)) (* " + dMax
                      + " k) (* " + dMin + " k)))",
                  "(assert (not (and (<= lo shift) (<= shift hi))))"));
        }
      }
    }
    // The neighbours name their witnesses - 31 January 2001 plus one month is 28 February, 1
    // January 2001 plus one month 1 February - because a satisfiable search over the closed
    // forms is what Z3 does not finish: left to find them it ran past 20 s alone, where cvc5
    // took a third of a second.
    check(out, "add_months: with " + (dMin + 1) + "k as the lower bound it does not, at 31 January "
        + "2001 plus one month", "sat",
        List.of(date, months, "(assert (and (= y 2001) (= m 1) (= d 31) (= k 1)))", target,
            "(assert (not (<= (* " + (dMin + 1) + " k) shift)))"));
    check(out, "add_months: with " + (dMax - 1) + "k as the upper bound it does not, at 1 January "
        + "2001 plus one month", "sat",
        List.of(date, months, "(assert (and (= y 2001) (= m 1) (= d 1) (= k 1)))", target,
            "(assert (not (<= shift (* " + (dMax - 1) + " k))))"));
    check(out, "add_months by a column count: the literal rule's interval over every count the "
        + "guard admits lies in [" + dMax + " * MONTH_ARITH_MIN_MONTHS, " + dMax
        + " * MONTH_ARITH_MAX_MONTHS]", "unsat",
        List.of(months, "(declare-const s Int)",
            "(assert (and (<= (ite (<= (* " + dMin + " k) (* " + dMax + " k)) (* " + dMin
                + " k) (* " + dMax + " k)) s)",
            "  (<= s (ite (<= (* " + dMin + " k) (* " + dMax + " k)) (* " + dMax + " k) (* "
                + dMin + " k)))))",
            "(assert (not (and (<= " + lit((long) dMax * kMin) + " s) (<= s "
                + lit((long) dMax * kMax) + "))))"));
    rule(out, "last_day: the last day of the month is " + lastDay.lo() + " to " + lastDay.hi()
        + " days on", List.of(date), "(- (cal.epoch y m (cal.mlen y m)) (cal.epoch y m d))",
        lit(lastDay.lo()), lit(lastDay.hi()));
    rule(out, "trunc to the year: 1 January is " + (-trunc.lo()) + " to " + (-trunc.hi())
        + " days back", List.of(date), "(- (cal.epoch y 1 1) (cal.epoch y m d))",
        lit(trunc.lo()), lit(trunc.hi()));
    check(out, "trunc to the quarter: its first day is inside the same bound", "unsat",
        List.of(date, "(define-fun q1 () Int (+ (* 3 (div (- m 1) 3)) 1))",
            "(define-fun shift () Int (- (cal.epoch y q1 1) (cal.epoch y m d)))",
            "(assert (not (and (<= " + lit(trunc.lo()) + " shift) (<= shift " + lit(trunc.hi())
                + "))))"));
    check(out, "trunc to the month: its first day is inside the same bound", "unsat",
        List.of(date, "(define-fun shift () Int (- (cal.epoch y m 1) (cal.epoch y m d)))",
            "(assert (not (and (<= " + lit(trunc.lo()) + " shift) (<= shift " + lit(trunc.hi())
                + "))))"));
    check(out, "trunc to the week: the Monday on or before any int epoch day is inside the same "
        + "bound", "unsat", List.of("(declare-const e Int)", "(assert (jint.in e))",
            "(define-fun shift () Int (- (cal.monday e) e))",
            "(assert (not (and (<= " + lit(trunc.lo()) + " shift) (<= shift " + lit(trunc.hi())
                + "))))"));
    VarkaValueRange.Bounded made = (VarkaValueRange.Bounded) VarkaRangeAnalysis.MAKE_DATE;
    check(out, "make_date: MAKE_DATE's ends are 1 January of MAKE_DATE_MIN_YEAR and 31 December "
        + "of MAKE_DATE_MAX_YEAR", "unsat", List.of(
            "(assert (not (and (= (cal.epoch " + lit(VarkaChrono.MAKE_DATE_MIN_YEAR) + " 1 1) "
                + lit(made.lo()) + ")",
            "  (= (cal.epoch " + VarkaChrono.MAKE_DATE_MAX_YEAR + " 12 31) " + lit(made.hi())
                + "))))"));
    rule(out, "make_date: a valid date of a year the kernel's guard admits lies in MAKE_DATE",
        List.of("(declare-const y Int) (declare-const m Int) (declare-const d Int)",
            "(assert (and (<= " + lit(VarkaChrono.MAKE_DATE_MIN_YEAR) + " y) (<= y "
                + VarkaChrono.MAKE_DATE_MAX_YEAR + ") (<= 1 m) (<= m 12) (<= 1 d) "
                + "(<= d (cal.mlen y m))))"),
        "(cal.epoch y m d)", lit(made.lo()), lit(made.hi()));
    out.append("\n; The fields, over a day in the admitted range.\n");
    String admitted = "(declare-const y Int) (declare-const m Int) (declare-const d Int)\n"
        + "(assert (and (<= " + lit(yMin - 1) + " y) (<= y " + (yMax + 1) + ") (<= 1 m) (<= m 12) "
        + "(<= 1 d) (<= d (cal.mlen y m))))\n"
        + "(assert (and (<= " + lit(VarkaChrono.NARROW_MIN_DAYS) + " (cal.epoch y m d)) "
        + "(<= (cal.epoch y m d) " + VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS + ")))";
    // The year's interval is symmetric, as every INT answer is, and the admitted years are not:
    // the magnitude is exact at the top and slack at the bottom (m10/SCOPE.md item 86), so the
    // neighbours are the top end's and the bottom's slack is recorded as it is.
    int yearMagnitude = VarkaChrono.YEAR_FIELD_MAGNITUDE;
    check(out, "year: the year of an admitted day has magnitude at most YEAR_FIELD_MAGNITUDE",
        "unsat", List.of(admitted,
            "(assert (not (and (<= " + lit(-yearMagnitude) + " y) (<= y " + yearMagnitude
                + "))))"));
    check(out, "year: with the magnitude lowered by one it does not", "sat",
        List.of(admitted, "(assert (not (<= y " + (yearMagnitude - 1) + ")))"));
    check(out, "year: the low end is slack, since the admitted years start at " + yMin
        + ": raising it to that year still holds", "unsat",
        List.of(admitted, "(assert (not (<= " + lit(yMin) + " y)))"));
    rule(out, "day_of_month: the day of the month lies in [1, "
        + VarkaRangeAnalysis.DAY_OF_MONTH_MAGNITUDE + "]", List.of(admitted), "d", "1",
        lit(VarkaRangeAnalysis.DAY_OF_MONTH_MAGNITUDE));
    rule(out, "quarter: (m + 2) / 3 lies in [1, " + VarkaRangeAnalysis.QUARTER_MAGNITUDE + "]",
        List.of(admitted), "(div (+ m 2) 3)", "1", lit(VarkaRangeAnalysis.QUARTER_MAGNITUDE));
    rule(out, "day_of_year: the days since 1 January, plus one, lie in [1, "
        + VarkaRangeAnalysis.DAY_OF_YEAR_MAGNITUDE + "]", List.of(admitted),
        "(+ (- (cal.epoch y m d) (cal.epoch y 1 1)) 1)", "1",
        lit(VarkaRangeAnalysis.DAY_OF_YEAR_MAGNITUDE));
    rule(out, "month: the month lies in [1, " + VarkaRangeAnalysis.MONTH_MAGNITUDE + "]",
        List.of(admitted), "m", "1", lit(VarkaRangeAnalysis.MONTH_MAGNITUDE));
    out.append("\n; The weekday fields and the week, over the forms the lanes compute, for every"
        + " int epoch day e;\n; that each form is java.time's field is VarkaRangeRulesSuite's"
        + " sweep.\n");
    String anyDay = "(declare-const e Int)\n(assert (jint.in e))";
    rule(out, "dayofweek: (floorMod(e, 7) + 4) % 7 + 1, Sunday 1 to Saturday 7, lies in [1, "
        + VarkaRangeAnalysis.DAY_OF_WEEK_MAGNITUDE + "]", List.of(anyDay),
        "(+ (mod (+ (jint.floorMod e 7) 4) 7) 1)", "1",
        lit(VarkaRangeAnalysis.DAY_OF_WEEK_MAGNITUDE));
    rule(out, "the ISO weekday: floorMod(e + 3, 7) + 1, Monday 1 to Sunday 7, lies in [1, "
        + VarkaRangeAnalysis.DAY_OF_WEEK_MAGNITUDE + "]", List.of(anyDay),
        "(+ (jint.floorMod (jint.add e 3) 7) 1)", "1",
        lit(VarkaRangeAnalysis.DAY_OF_WEEK_MAGNITUDE));
    rule(out, "weekday: (floorMod(e, 7) + 3) % 7, Monday 0 to Sunday 6, lies in [0, "
        + VarkaRangeAnalysis.WEEK_DAY_MAGNITUDE + "]", List.of(anyDay),
        "(mod (+ (jint.floorMod e 7) 3) 7)", "0", lit(VarkaRangeAnalysis.WEEK_DAY_MAGNITUDE));
    rule(out, "weekofyear: (doy - 1) / 7 + 1 over the Thursday's day of the year, in [1, "
        + VarkaRangeAnalysis.DAY_OF_YEAR_MAGNITUDE + "], lies in [1, "
        + VarkaRangeAnalysis.WEEK_OF_YEAR_MAGNITUDE + "]",
        List.of("(declare-const doy Int)", "(assert (and (<= 1 doy) (<= doy "
            + VarkaRangeAnalysis.DAY_OF_YEAR_MAGNITUDE + ")))"),
        "(+ (div (- doy 1) 7) 1)", "1", lit(VarkaRangeAnalysis.WEEK_OF_YEAR_MAGNITUDE));
    return out.toString();
  }

  /** A unit the {@code TIME} compiler divides or multiplies by, and its nanoseconds. */
  private record TimeUnit(String name, long nanos) {
  }

  private static final List<TimeUnit> TIME_UNITS = List.of(
      new TimeUnit("a microsecond", DateTimeConstants.NANOS_PER_MICROS),
      new TimeUnit("a millisecond", DateTimeConstants.NANOS_PER_MILLIS),
      new TimeUnit("a second", DateTimeConstants.NANOS_PER_SECOND),
      new TimeUnit("a minute",
          DateTimeConstants.NANOS_PER_SECOND * DateTimeConstants.SECONDS_PER_MINUTE),
      new TimeUnit("an hour", DateTimeConstants.NANOS_PER_SECOND
          * DateTimeConstants.SECONDS_PER_MINUTE * DateTimeConstants.MINUTES_PER_HOUR));

  /**
   * {@code ConstDivide.quotientBound()} as the {@code TIME} compiler's {@code remainderOfSixty}
   * reads it: the bound of a day's quotient by {@code d}.
   */
  private static long quotientBound(long day, long d) {
    var dividend = new VarkaLeafNodes.ColumnRef(0, VarkaVectorIR.LaneType.LONG);
    return new VarkaDivisionNodes.ConstDivide(dividend, d, day).quotientBound();
  }

  /**
   * {@code zone_fold.smt2}: the sum {@code VarkaZoneCompiler.plusOffset} emits for a time zone of
   * one offset cannot leave a long under its guard, whose bounds are the greatest offset's. And
   * the sums {@code VarkaZoneCompiler.clockOperand} emits for a field of the clock cannot for any
   * instant, and differ from the local time by whole days.
   */
  static String zoneFold() {
    long most = ZoneOffset.MAX.getTotalSeconds() * DateTimeConstants.MICROS_PER_SECOND;
    long lo = Long.MIN_VALUE + VarkaBatchArgs.MAX_OFFSET_MICROS;
    long hi = Long.MAX_VALUE - VarkaBatchArgs.MAX_OFFSET_MICROS;
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The local time of an instant x in a zone of one offset o (VARKA-657), both in
        ; microseconds: VarkaZoneCompiler.plusOffset emits x + o in wrapping long arithmetic under
        ; a guard on x alone, the same for every offset. An offset is at most 18 hours either way
        ; (ZoneOffset.MAX). Beside each claim its neighbour, one microsecond outside the guard.
        ;
        ; A field of the clock reads the local time up to whole days (VARKA-879):
        ; VarkaZoneCompiler.clockOperand emits x + (((x >> 63) & day) + (o mod day - day)), with no
        ; guard. The and with the sign's word is the day before 1970 and 0 after it. Below c is
        ; o mod day - day, stated by its quotient: o = c + day * q.
        """);
    out.append(RENDERED);
    String offset = "(declare-const o Int)\n(assert (and (<= " + lit(-most) + " o) (<= o " + most
        + ")))";
    String instant = "(declare-const x Int)";
    String wraps = "(assert (not (= (jlong.add x o) (+ x o))))";
    check(out, "x + o does not wrap for a guarded x and any offset", "unsat", List.of(offset,
        instant, "(assert (and (<= " + lit(lo) + " x) (<= x " + lit(hi) + ")))", wraps));
    check(out, "x + o wraps for some offset one microsecond over the guard", "sat",
        List.of(offset, instant, "(assert (= x " + lit(hi + 1) + "))", wraps));
    check(out, "x + o wraps for some offset one microsecond under the guard", "sat",
        List.of(offset, instant, "(assert (= x " + lit(lo - 1) + "))", wraps));
    long day = DateTimeConstants.MICROS_PER_DAY;
    String any = "(assert (and (<= " + lit(Long.MIN_VALUE) + " x) (<= x " + Long.MAX_VALUE + ")))";
    String down = "(declare-const c Int) (declare-const q Int)\n(assert (and (= o (+ c (* " + day
        + " q))) (<= " + lit(-day) + " c) (< c 0)))";
    String up = "(define-fun up () Int (jlong.add (ite (< x 0) " + day + " 0) c))";
    check(out, "the clock's count does not wrap, and is the local time less whole days", "unsat",
        List.of(offset, instant, any, down, up, "(assert (not (and (= (jlong.add x up) (+ x up))\n"
            + "  (= (- (+ x up) (+ x o)) (* " + day + " (- (ite (< x 0) 1 0) q))))))"));
    check(out, "with no day added before 1970 the clock's count wraps for some instant", "sat",
        List.of(offset, instant, any, down, "(assert (not (= (jlong.add x c) (+ x c))))"));
    return out.toString();
  }

  /**
   * {@code zone_step.smt2}: one step of {@code VarkaZoneLowering}'s {@code ToLocal} adds the
   * offset in force, in either form of {@code ZoneStep}, and the step with no mask is that step
   * under {@link VarkaZoneLowering#STEP_NO_MASK_MAX_SPAN}.
   */
  static String zoneStep() {
    long most = VarkaBatchArgs.MAX_OFFSET_MICROS;
    long span = VarkaZoneLowering.STEP_NO_MASK_MAX_SPAN;
    if (most != ZoneOffset.MAX.getTotalSeconds() * DateTimeConstants.MICROS_PER_SECOND) {
      throw new IllegalStateException("the greatest offset is not 18 hours: " + most);
    }
    if (span != Long.MAX_VALUE) {
      throw new IllegalStateException("the checks past the bound name 2^63, not one past " + span);
    }
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; One step of the local time of an instant x (VARKA-684), all in microseconds: from the
        ; instant at on, a zone's offset is greater by delta. VarkaZoneLowering compares, x >= at,
        ; and adds delta under the mask (ZoneStep.MASKED_ADD) or blends in the offset after the
        ; change (BLEND). Where two long lanes have no cheap mask the step can be the sign word
        ; (at - 1 - x) >> 63, and delta. That is the compare exactly where at - 1 - x is a long.
        ;
        ; Two instants 18 hours inside the ends of a long do not give that. The span of the batch
        ; does: a change of the batch has least < at <= greatest, and a row least <= x <= greatest,
        ; so at - 1 - x is a long while greatest - least is one (STEP_NO_MASK_MAX_SPAN). A step to
        ; spare, at = Long.MAX_VALUE and delta = 0, adds 0 for every long.
        ;
        ; Five checks are of the faults VarkaZonePlantedFaultSuite plants in a batch's
        ; arguments: a threshold a microsecond later is > for >=, a negated delta is the delta
        ; subtracted, a step with either moved threshold differs from the step, and the sum with
        ; a negated delta differs from the sum.
        ;
        ; The last checks are of the steps of a local time with no mask (VARKA-689). A threshold is
        ; there an end of a window of a change, at most 36 hours long, which may start before the
        ; batch or end after it, so a batch is held to VarkaBatchArgs.LOCAL_MAX_SPAN. The end of the
        ; last gap reached and the choice of a kept offset are sums of differences under sign words.
        """);
    out.append(RENDERED);
    out.append("\n(define-fun signs ((at Int) (x Int)) Int\n"
        + "  (jlong.shr (jlong.sub (jlong.sub at 1) x) 63))\n"
        + "(define-fun unmasked ((at Int) (delta Int) (x Int)) Int\n"
        + "  (jlong.and.sign (signs at x) delta))\n"
        + "(define-fun masked ((at Int) (delta Int) (x Int)) Int (ite (>= x at) delta 0))\n"
        + "(define-fun inside ((v Int)) Bool\n"
        + "  (and (<= (+ jlong.MIN " + most + ") v) (<= v (- jlong.MAX " + most + "))))\n"
        + "(define-fun offset ((v Int)) Bool (and (<= " + lit(-most) + " v) (<= v " + most
        + ")))\n");
    String longs = "(declare-const x Int) (declare-const at Int) (declare-const delta Int)\n"
        + "(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))";
    String batch = "(declare-const least Int) (declare-const greatest Int)\n"
        + "(assert (and (jlong.in least) (jlong.in greatest)))\n"
        + "(assert (and (<= least x) (<= x greatest) (< least at) (<= at greatest)))";
    String served = "(assert (<= (- greatest least) " + span + "))";
    String differs = "(assert (not (= (unmasked at delta x) (masked at delta x))))";
    check(out, "the shift of at - 1 - x by 63 is a sign word, 0 or -1, for every pair of longs",
        "unsat", List.of(longs, "(assert (not (or (= (signs at x) 0) (= (signs at x) (- 1)))))"));
    check(out, "where at - 1 - x is a long, the step with no mask is the compare and select",
        "unsat", List.of(longs, "(assert (jlong.in (- (- at 1) x)))", differs));
    check(out, "a batch whose span is at most STEP_NO_MASK_MAX_SPAN: for an instant and a change "
        + "of it, at - 1 and at - 1 - x are longs", "unsat", List.of(longs, batch, served,
        "(assert (not (and (jlong.in (- at 1)) (jlong.in (- (- at 1) x)))))"));
    check(out, "a batch whose span is at most STEP_NO_MASK_MAX_SPAN: the step with no mask is the "
        + "compare and select", "unsat", List.of(longs, batch, served, differs));
    check(out, "a span one past the bound, 2^63: at - 1 - x is still a long", "unsat",
        List.of(longs, batch, "(assert (= (- greatest least) 9223372036854775808))",
            "(assert (not (jlong.in (- (- at 1) x))))"));
    check(out, "a span two past the bound, 2^63 + 1: at - 1 - x leaves a long and the step differs",
        "sat", List.of(longs, batch, "(assert (= (- greatest least) 9223372036854775809))",
            "(assert (not (jlong.in (- (- at 1) x))))", differs));
    check(out, "the bounds of the sums alone do not give the step: an instant and a change 18 "
        + "hours inside a long's ends", "sat",
        List.of(longs, "(assert (and (inside x) (inside at)))", differs));
    check(out, "the witness, x = Long.MIN_VALUE + 18 h, at = 18 h + 1 us, delta = 1 h: the step "
        + "adds the delta where the select adds 0", "unsat",
        List.of("(define-fun x () Int (+ jlong.MIN " + most + "))",
            "(define-fun at () Int " + (most + 1) + ")", "(define-fun delta () Int 3600000000)",
            "(assert (not (and (= (unmasked at delta x) delta) (= (masked at delta x) 0))))"));
    check(out, "a step that never comes, at = Long.MAX_VALUE and delta = 0, adds 0 for every long",
        "unsat", List.of("(declare-const x Int)", "(assert (jlong.in x))",
            "(assert (not (and (= (unmasked " + VarkaBatchArgs.NEVER + " 0 x) 0) (= (masked "
            + VarkaBatchArgs.NEVER + " 0 x) 0))))"));
    String sum = "(declare-const x Int) (declare-const o Int)";
    String wraps = "(assert (not (= (jlong.add x o) (+ x o))))";
    check(out, "an instant 18 hours inside a long's ends plus an offset within 18 hours does not "
        + "wrap", "unsat", List.of(sum, "(assert (and (inside x) (offset o)))", wraps));
    check(out, "one microsecond nearer the high end the sum wraps", "sat", List.of(sum,
        "(assert (= x (+ (- jlong.MAX " + most + ") 1)))", "(assert (offset o))", wraps));
    check(out, "one microsecond nearer the low end the sum wraps", "sat", List.of(sum,
        "(assert (= x (- (+ jlong.MIN " + most + ") 1)))", "(assert (offset o))", wraps));
    check(out, "two wrapping adds are the wrap of the whole sum, so the order of the adds does not "
        + "matter", "unsat",
        List.of("(declare-const a Int) (declare-const b Int) (declare-const c Int)",
            "(assert (and (jlong.in a) (jlong.in b) (jlong.in c)))",
            "(assert (not (= (jlong.add (jlong.add a b) c) (jlong.wrap (+ a b c)))))"));
    String change = "(declare-const x Int) (declare-const at Int)\n"
        + "(declare-const before Int) (declare-const after Int)\n"
        + "(assert (and (inside x) (jlong.in at) (offset before) (offset after)))\n"
        + "(define-fun delta () Int (jlong.sub after before))\n"
        + "(define-fun local () Int (+ x (ite (>= x at) after before)))";
    check(out, "MASKED_ADD: the instant plus the offset before, plus the delta where x >= at, is "
        + "the instant plus the offset in force", "unsat", List.of(change,
        "(assert (not (= (jlong.add (jlong.add x before) (masked at delta x)) local)))"));
    check(out, "BLEND: the instant plus the offset before, or the offset before plus the delta "
        + "where x >= at, is the instant plus the offset in force", "unsat", List.of(change,
        "(assert (not (= (jlong.add x (ite (>= x at) (jlong.add before delta) before)) local)))"));
    check(out, "> for >= is the threshold one microsecond later", "unsat", List.of(longs,
        "(assert (< at jlong.MAX))",
        "(assert (not (= (ite (> x at) delta 0) (masked (+ at 1) delta x))))"));
    check(out, "with > for >= the step differs at the change itself", "sat", List.of(longs,
        "(assert (= x at))", "(assert (not (= (ite (> x at) delta 0) (masked at delta x))))"));
    check(out, "with the threshold one microsecond earlier the step differs one microsecond before "
        + "the change", "sat", List.of(longs, "(assert (= x (- at 1)))",
        "(assert (not (= (masked (- at 1) delta x) (masked at delta x))))"));
    check(out, "the step of a negated delta is the step subtracted, for a delta within 36 hours",
        "unsat", List.of(longs, "(assert (and (<= (- " + 2 * most + ") delta) (<= delta "
            + 2 * most + ")))",
            "(assert (not (= (masked at (- delta) x) (jlong.neg (masked at delta x)))))"));
    check(out, "with the delta's sign flipped the sum differs where the step fires", "sat",
        List.of(longs, "(assert (and (inside x) (<= (- " + 2 * most + ") delta) (<= delta "
            + 2 * most + ")))", "(assert (>= x at))",
            "(assert (not (= (jlong.add x (jlong.neg (masked at delta x)))\n"
            + "  (jlong.add x (masked at delta x)))))"));
    check(out, "~x + at, what VarkaZoneLowering.emitSign emits (VARKA-689), is the "
        + "wrapped at - 1 - x for every pair of longs", "unsat", List.of(longs,
        "(assert (not (= (jlong.add (jlong.not x) at) (jlong.sub (jlong.sub at 1) x))))"));
    check(out, "for least <= greatest the wrapped greatest - least, which VarkaBatchArgs.dataOf "
        + "tests, is negative exactly where the span is over STEP_NO_MASK_MAX_SPAN", "unsat",
        List.of("(declare-const least Int) (declare-const greatest Int)",
            "(assert (and (jlong.in least) (jlong.in greatest) (<= least greatest)))",
            "(assert (not (= (< (jlong.sub greatest least) 0) (> (- greatest least) " + span
                + "))))"));
    check(out, "a step to spare with a delta of 1 in place of 0 changes some long", "sat",
        List.of("(declare-const x Int)", "(assert (jlong.in x))",
            "(assert (not (= (unmasked " + VarkaBatchArgs.NEVER + " 1 x) 0)))"));
    localSteps(out, longs, differs);
    return out.toString();
  }

  /** The checks of {@link #zoneStep} on the steps of a local time with no mask. */
  private static void localSteps(StringBuilder out, String longs, String differs) {
    long window = 2 * VarkaBatchArgs.MAX_OFFSET_MICROS;
    long span = VarkaBatchArgs.LOCAL_MAX_SPAN;
    String batch = "(declare-const least Int) (declare-const greatest Int)\n"
        + "(assert (and (jlong.in least) (jlong.in greatest)))\n"
        + "(assert (and (<= least x) (<= x greatest)))\n"
        + "(assert (and (< (- least " + window + ") at) (<= at (+ greatest " + window + "))))";
    check(out, "local times whose span is at most LOCAL_MAX_SPAN, and an end of a window that they "
        + "touch: the step with no mask is the compare and select", "unsat",
        List.of(longs, batch, "(assert (<= (- greatest least) " + span + "))", differs));
    check(out, "a span one past LOCAL_MAX_SPAN: it still is", "unsat",
        List.of(longs, batch, "(assert (= (- greatest least) " + (span + 1) + "))", differs));
    check(out, "a span two past LOCAL_MAX_SPAN: it is not", "sat",
        List.of(longs, batch, "(assert (= (- greatest least) " + (span + 2) + "))", differs));
    String ends = "(declare-const e0 Int) (declare-const e1 Int)\n"
        + "(declare-const s0 Int) (declare-const s1 Int)\n"
        + "(assert (and (jlong.in e0) (jlong.in e1)))\n"
        + "(assert (and (or (= s0 0) (= s0 (- 1))) (or (= s1 0) (= s1 (- 1)))))\n"
        + "(define-fun end0 () Int\n"
        + "  (jlong.add jlong.MIN (jlong.and.sign s0 (jlong.sub e0 jlong.MIN))))\n"
        + "(define-fun end1 () Int (jlong.add end0 (jlong.and.sign s1 (jlong.sub e1 e0))))";
    String last = "(assert (not (= end1 (ite (= s1 (- 1)) e1 (ite (= s0 (- 1)) e0 jlong.MIN)))))";
    check(out, "the wrapped differences between two ends, each under the sign word of its step, "
        + "add up to the last end reached, where no step is reached before the one before it",
        "unsat", List.of(ends, "(assert (>= s1 s0))", last));
    check(out, "and not where the second step is reached alone", "sat",
        List.of(ends, "(assert (< s1 s0))", last));
    check(out, "from any end the wrapped difference to the next one gives the next one, so that "
        + "holds for any number of steps", "unsat",
        List.of("(declare-const e0 Int) (declare-const e1 Int)",
            "(assert (and (jlong.in e0) (jlong.in e1)))",
            "(assert (not (= (jlong.add e0 (jlong.sub e1 e0)) e1)))"));
    check(out, "a local time of -2 or less has the sign word -1 at the threshold of a step to "
        + "spare, so the difference between ends has to be 0 there", "unsat",
        List.of("(declare-const x Int)", "(assert (and (jlong.in x) (<= x (- 2))))",
            "(assert (not (= (signs " + VarkaBatchArgs.NEVER + " x) (- 1))))"));
    check(out, "the sign of a or -a is negative exactly where a, the exclusive or of the two "
        + "offsets compared, is not 0", "unsat", List.of("(declare-const a Int)",
            "(assert (jlong.in a))",
            "(assert (not (= (or (< a 0) (< (jlong.neg a) 0)) (not (= a 0)))))"));
    check(out, "one offset plus the wrapped difference to the other under a sign word is the other "
        + "where the word is -1, and the one where it is 0", "unsat",
        List.of("(declare-const past Int) (declare-const later Int) (declare-const s Int)",
            "(assert (and (jlong.in past) (jlong.in later) (or (= s 0) (= s (- 1)))))",
            "(assert (not (= (jlong.add later (jlong.and.sign s (jlong.sub past later)))\n"
                + "  (ite (= s (- 1)) past later))))"));
  }

  /**
   * {@code zone_bucket.smt2}: the bucket table of a time zone ({@link VarkaZoneTable}). Any long
   * reads a bucket of the table and an instant of its range reads its own, a word gives back the
   * two offsets it was packed from, and two changes as far apart as every zone's are in two
   * buckets.
   */
  static String zoneBucket() {
    String origin = lit(VarkaZoneTable.ORIGIN);
    String limit = lit(VarkaZoneTable.LIMIT);
    String shift = lit(VarkaZoneTable.SHIFT);
    String width = lit(1L << VarkaZoneTable.SHIFT);
    String last = lit(VarkaZoneTable.BUCKETS - 1);
    String units = lit(VarkaZoneTable.UNITS_A_SECOND);
    String unit = lit(1L << VarkaZoneTable.UNIT_SHIFT);
    String down = lit(32 - VarkaZoneTable.UNIT_SHIFT);
    String most = lit(64_800L * VarkaZoneTable.UNITS_A_SECOND);
    String least = lit(-64_800L * VarkaZoneTable.UNITS_A_SECOND);
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The bucket table of a time zone's offsets, VarkaZoneTable (VARKA-686). Per row, for an
        ; instant x in microseconds, over a table that starts at index first of a long array:
        ;
        ;   int b = min((int) ((x - ORIGIN) >>> SHIFT), BUCKETS - 1);
        ;   long at = args[first + (b << 1)], w = args[first + (b << 1) + 1];
        ;   long half = x >= at ? w : w >>> 32;
        ;   return x + ((half << 32) >> (32 - UNIT_SHIFT));
        ;
        ; w = (before << 32) | (after & 0xFFFFFFFF), the offset before the bucket's change and the
        ; one from it on, each at most 18 hours either way in units of 64 microseconds. A bucket
        ; with no change has the same offset in both halves, so there the compare decides nothing.
        ; That a table holds the offsets of java.time is not claimed here: VarkaZoneTableSuite
        ; tests it.
        ;
        ; The logic is ALL, since cvc5 does not decide the shifts of a word under QF_NIA.
        """);
    out.append(rendered("ALL"));
    out.append("\n(define-fun raw ((x Int)) Int (jlong.ushr (jlong.sub x " + origin + ") " + shift
        + "))\n");
    out.append("(define-fun bucket ((x Int)) Int (ite (< (l2i (raw x)) " + last + ") (l2i (raw x)) "
        + last + "))\n");
    out.append("; An int as the low half of a long holds it, and the int such a half holds.\n");
    out.append("(define-fun low ((a Int)) Int (ite (>= a 0) a (+ a 4294967296)))\n");
    out.append("(define-fun signed ((l Int)) Int (ite (>= l 2147483648) (- l 4294967296) l))\n");
    out.append("(define-fun micros ((half Int)) Int (jlong.shr (jlong.shl half 32) " + down
        + "))\n");
    String any = "(declare-const x Int)\n(assert (jlong.in x))";
    String live = "(declare-const x Int)\n(assert (and (<= " + origin + " x) (< x " + limit + ")))";
    String quotient = "(div (- x " + origin + ") " + width + ")";
    String before = "(declare-const b Int)\n(assert (and (<= " + least + " b) (<= b " + most
        + ")))";
    String after = "(declare-const a Int)\n(assert (and (<= " + least + " a) (<= a " + most
        + ")))";
    String word = "(declare-const h Int)\n(declare-const l Int)\n"
        + "(assert (and (jint.in h) (<= 0 l) (< l 4294967296)))\n"
        + "(define-fun w () Int (+ (* h 4294967296) l))";
    check(out, "the bucket of an instant from 1900 to 2100 is its floor quotient by the bucket's "
        + "width from the origin, and is not the spare one", "unsat", List.of(live,
        "(assert (not (and (= (bucket x) " + quotient + ") (<= 0 (bucket x)) (< (bucket x) " + last
            + "))))"));
    check(out, "the bucket of every long is inside the table", "unsat", List.of(any,
        "(assert (not (and (<= 0 (bucket x)) (<= (bucket x) " + last + "))))"));
    check(out, "before the clamp the shifted difference of every long is below 2^25, so the cast "
        + "to an int keeps it", "unsat", List.of(any,
        "(assert (not (and (<= 0 (raw x)) (< (raw x) 33554432) (= (l2i (raw x)) (raw x)))))"));
    check(out, "twice the bucket of every long does not wrap an int, and it and the next index are "
        + "inside the table", "unsat", List.of(any,
        "(assert (not (and (= (jint.shl (bucket x) 1) (* 2 (bucket x)))\n"
            + "  (<= (+ (* 2 (bucket x)) 1) (+ (* 2 " + last + ") 1)))))"));
    check(out, "with no clamp some long leaves the table", "sat", List.of(any,
        "(assert (> (l2i (raw x)) " + last + "))"));
    check(out, "the last bucket but the spare one is read by an instant before 2100, so a table "
        + "two buckets shorter is wrong", "sat", List.of(live,
        "(assert (= " + quotient + " (- " + last + " 1)))"));
    check(out, "an offset of whole seconds within 18 hours fits half a word in units of 64 "
        + "microseconds, and is its microseconds", "unsat", List.of("(declare-const s Int)",
        "(assert (and (<= (- 64800) s) (<= s 64800)))",
        "(assert (not (and (= (* " + unit + " (* s " + units + ")) (* s 1000000))\n"
            + "  (jint.in (* s " + units + ")) (<= " + least + " (* s " + units + ")) (<= (* s "
            + units + ") " + most + "))))"));
    check(out, "the parts of a word do not overlap and their sum is a long: the offset before is a "
        + "multiple of 2^32, and the masked one after is below it", "unsat", List.of(before, after,
        "(assert (not (and (= (jlong.shl b 32) (* b 4294967296))\n"
            + "  (= (jlong.and.low a 4294967296) (low a)) (<= 0 (low a)) (< (low a) 4294967296)\n"
            + "  (jlong.in (+ (* b 4294967296) (low a))))))"));
    check(out, "the low half read as an int is the offset after", "unsat", List.of(after,
        "(assert (not (= (signed (low a)) a)))"));
    check(out, "the low half of a word, shifted to the top and down, is 64 times its int", "unsat",
        List.of(word, "(assert (not (= (micros w) (* " + unit + " (signed l)))))"));
    check(out, "a word shifted right by 32 has the high half as its low one", "unsat", List.of(word,
        "(assert (not (= (jlong.ushr w 32) (low h))))"));
    check(out, "a row from the bucket's change on has the offset after it, and one before the "
        + "change the offset before it", "unsat", List.of(any, before, after,
        "(declare-const at Int)\n(assert (jlong.in at))",
        "(define-fun w () Int (+ (* b 4294967296) (low a)))",
        "(define-fun half () Int (ite (>= x at) w (jlong.ushr w 32)))",
        "(assert (not (= (micros half) (* " + unit + " (ite (>= x at) a b)))))"));
    check(out, "a half one past an int is not given back", "sat", List.of("(declare-const a Int)",
        "(assert (= a 2147483648))",
        "(assert (not (= (signed (jlong.and.low a 4294967296)) a)))"));
    String two = "(declare-const t Int)\n(declare-const u Int)\n(assert (and (<= " + origin
        + " t) (< t u) (< u " + limit + ")))";
    String together = "(assert (= (bucket t) (bucket u)))";
    check(out, "two changes 601200 s apart, the closest of any zone, are in two buckets", "unsat",
        List.of(two, "(assert (>= (- u t) 601200000000))", together));
    check(out, "two changes one microsecond less than a bucket's width apart can share one", "sat",
        List.of(two, "(assert (= (- u t) (- " + width + " 1)))", together));
    check(out, "an instant from 1900 to 2100 plus an offset does not wrap", "unsat",
        List.of(live, after, "(assert (not (= (jlong.add x (* " + unit + " a)) (+ x (* " + unit
            + " a)))))"));
    return out.toString();
  }

  /**
   * {@code zone_local_bucket.smt2}: the buckets of local times ({@link VarkaZoneTable#packLocal}).
   * The end of a change's window and its two offsets give {@code java.time}'s instant under each
   * rule, a window meets two buckets at the most, and which buckets must hold it.
   */
  static String zoneLocalBucket() {
    String origin = lit(VarkaZoneTable.ORIGIN);
    String limit = lit(VarkaZoneTable.LIMIT);
    String shift = lit(VarkaZoneTable.SHIFT);
    String width = lit(1L << VarkaZoneTable.SHIFT);
    String last = lit(VarkaZoneTable.BUCKETS - 1);
    String most = lit(VarkaBatchArgs.MAX_OFFSET_MICROS);
    String least = lit(-VarkaBatchArgs.MAX_OFFSET_MICROS);
    String widest = lit(2 * VarkaBatchArgs.MAX_OFFSET_MICROS);
    String never = lit(VarkaBatchArgs.NEVER);
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The bucket table of a time zone on the line of local times (VARKA-693),
        ; VarkaZoneTable.packLocal. A change at the instant t, from the offset p to q, has a window
        ; of local times, from lo = t + min(p, q) to before hi = t + max(p, q): those it skips, a
        ; gap, where p < q, and those it repeats, an overlap, where p > q. A bucket that meets the
        ; window holds hi and the two offsets. Per row, for a local time x of that bucket:
        ;
        ;   EARLIER  x - (x >= hi ? q : p)
        ;   GAP_END  x >= hi ? x - q : min(x, hi - max(q - p, 0)) - p
        ;   KEPT     x - (x >= (k == q ? hi - max(p - q, 0) : hi) ? q : p), k the offset to keep
        ;
        ; All are microseconds. The bucket of x and the word that packs the offsets are those of
        ; the table of instants, and zone_bucket.smt2 has their proofs: any long reads inside the
        ; table, and a word gives both offsets back. That a table holds the changes of java.time is
        ; not claimed here: VarkaZoneLocalTableSuite tests it.
        """);
    out.append(rendered("ALL"));
    out.append("\n(define-fun raw ((x Int)) Int (jlong.ushr (jlong.sub x " + origin + ") " + shift
        + "))\n");
    out.append("(define-fun bucket ((x Int)) Int (ite (< (l2i (raw x)) " + last + ") (l2i (raw x)) "
        + last + "))\n");
    out.append("; The three reads of a bucket.\n");
    out.append("(define-fun atLeast0 ((d Int)) Int (ite (>= d 0) d 0))\n");
    out.append("(define-fun earlier ((hi Int) (p Int) (q Int) (x Int)) Int\n"
        + "  (jlong.sub x (ite (>= x hi) q p)))\n");
    out.append("(define-fun least ((a Int) (b Int)) Int (ite (< a b) a b))\n");
    out.append("(define-fun gapEnd ((hi Int) (p Int) (q Int) (x Int)) Int\n"
        + "  (ite (>= x hi) (jlong.sub x q)\n"
        + "    (jlong.sub (least x (jlong.sub hi (atLeast0 (jlong.sub q p)))) p)))\n");
    out.append("(define-fun kept ((hi Int) (p Int) (q Int) (x Int) (k Int)) Int (jlong.sub x\n"
        + "  (ite (>= x (ite (= k q) (jlong.sub hi (atLeast0 (jlong.sub p q))) hi)) q p)))\n");
    String live = "(declare-const x Int)\n(assert (and (<= " + origin + " x) (< x " + limit + ")))";
    String keep = "(declare-const k Int)\n(assert (jlong.in k))";
    String offsets = "(declare-const p Int)\n(declare-const q Int)\n(assert (and (<= " + least
        + " p) (<= p " + most + ") (<= " + least + " q) (<= q " + most + ")))";
    String change = "(declare-const t Int)\n(assert (and (<= (- " + origin + " " + most
        + ") t) (<= t (+ " + limit + " " + most + "))))\n"
        + "(define-fun lo () Int (+ t (ite (< p q) p q)))\n"
        + "(define-fun hi () Int (+ t (ite (< p q) q p)))\n"
        + "(define-fun inside () Bool (and (<= lo x) (< x hi)))\n"
        + "(define-fun plain () Int (- x (ite (>= x hi) q p)))";
    check(out, "EARLIER is the local time less the offset before the change up to its window's "
        + "end, and less the one after it from there on", "unsat", List.of(live, offsets, change,
        "(assert (not (= (earlier hi p q x) plain)))"));
    check(out, "GAP_END is the change's instant in a gap, and EARLIER anywhere else", "unsat",
        List.of(live, offsets, change,
            "(assert (not (= (gapEnd hi p q x) (ite (and (< p q) inside) t plain))))"));
    check(out, "KEPT takes the offset after the change in an overlap where that is the one to "
        + "keep, and is EARLIER anywhere else, for any long to keep", "unsat",
        List.of(live, offsets, change, keep, "(assert (not (= (kept hi p q x k)\n"
            + "  (ite (and (> p q) inside (= k q)) (- x q) plain))))"));
    check(out, "KEPT from the window's start on in a gap too is wrong there", "sat",
        List.of(live, offsets, change, "(assert (and (< p q) inside))",
            "(assert (not (= (jlong.sub x (ite (>= x lo) q p)) plain)))"));
    check(out, "a bucket that no window meets holds one offset twice and the greatest long, and "
        + "every rule takes that offset", "unsat", List.of(live, offsets, keep, "(assert (= p q))",
        "(assert (not (and (= (earlier " + never + " p q x) (- x p))\n"
            + "  (= (gapEnd " + never + " p q x) (- x p)) (= (kept " + never
            + " p q x k) (- x p)))))"));
    check(out, "the instant of a change, hi less the greater offset, wraps in such a bucket, so "
        + "GAP_END does not take the lesser of it and x - p", "sat", List.of(offsets,
        "(assert (= p q))",
        "(assert (not (= (jlong.sub " + never + " p) (- " + never + " p))))"));
    String window = "(declare-const lo Int)\n(declare-const hi Int)\n(assert (and (<= " + origin
        + " lo) (< lo hi) (< lo " + limit + ") (<= (- hi lo) " + widest + ")))";
    check(out, "a window, 36 hours at the widest, meets one bucket or two next to each other, and "
        + "never the spare one", "unsat", List.of(window,
        "(assert (not (and (<= (bucket lo) (bucket (- hi 1)))\n"
            + "  (<= (bucket (- hi 1)) (+ (bucket lo) 1)) (< (bucket (- hi 1)) " + last + "))))"));
    check(out, "a window that starts before the table and ends inside it meets the first bucket "
        + "alone, and a local time of a later bucket is past it", "unsat", List.of(live,
        "(declare-const lo Int)\n(declare-const hi Int)\n(assert (and (< lo " + origin + ") (< "
            + origin + " hi) (<= (- hi lo) " + widest + ")))",
        "(assert (not (and (= (bucket (- hi 1)) 0) (=> (> (bucket x) 0) (>= x hi)))))"));
    check(out, "a local time inside a window can be in the bucket before that of the window's end, "
        + "so both hold the change", "sat", List.of(live, window,
        "(assert (and (<= lo x) (< x hi) (< (bucket x) (bucket (- hi 1)))))"));
    check(out, "a local time in a bucket after those a window meets is past it, and one in a "
        + "bucket before them is before it", "unsat", List.of(live, window,
        "(assert (or (and (> (bucket x) (bucket (- hi 1))) (< x hi))\n"
            + "  (and (< (bucket x) (bucket lo)) (>= x lo))))"));
    String two = "(declare-const end Int)\n(declare-const start Int)\n(assert (and (< " + origin
        + " end) (<= end start) (< start " + limit + ")))";
    String together = "(assert (= (bucket (- end 1)) (bucket start)))";
    check(out, "two windows with a bucket's width less a microsecond or more from the end of one "
        + "to the start of the other meet no bucket together", "unsat",
        List.of(two, "(assert (>= (- start end) (- " + width + " 1)))", together));
    check(out, "with one microsecond less between them they can", "sat",
        List.of(two, "(assert (= (- start end) (- " + width + " 2)))", together));
    return out.toString();
  }

  /**
   * {@code time_bounds.smt2}: the six bounds {@code VarkaTimeCompiler} states on the long lane,
   * under the {@code TIME} type's range.
   */
  static String timeBounds() {
    long day = DateTimeConstants.NANOS_PER_DAY;
    long minute = DateTimeConstants.SECONDS_PER_MINUTE;
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The bounds VarkaTimeCompiler states on the long lane hold (VARKA-281), under the premise
        ; that a TIME is a count of nanoseconds of day in [0, NANOS_PER_DAY), which is the type's
        ; range (LocalTime.toNanoOfDay). The compiler's sites, restated with DateTimeConstants:
        ;
        ;   subtractTimes, timeDiff:  (end - start) / unit, bound DAY_OF_NANOS on the difference
        ;   timeTrunc:                (t / unit) * unit, both in wrapping long arithmetic
        ;   the field extracts:       t / HOUR, t / MINUTE, t / SECOND, each under its field's
        ;                             limit, the latter two then x - (x / 60) * 60 under
        ;                             quotientBound(x) = max(1, ceil(bound / divisor))
        ;   timeToUnit:               t / unit, bound DAY_OF_NANOS on t
        ;   timeFromUnits:            a count guarded to [0, (NANOS_PER_DAY - 1) / unit], times
        ;                             the unit
        ;
        ; Each claim is linear: every divisor and unit is a constant, and quotientBound's bound is
        ; symbolic. Beside each, its neighbour: the floor in place of the ceiling, a count one
        ; past the guard, a bound one too narrow.
        """);
    out.append(RENDERED);
    String time = "(declare-const t Int)\n(assert (and (<= 0 t) (< t " + day + ")))";
    String times = "(declare-const e Int) (declare-const s Int)\n(assert (and (<= 0 e) (< e " + day
        + ") (<= 0 s) (< s " + day + ")))";
    check(out, "the dividend bound is one the long lane's forms honour: DAY_OF_NANOS is at most "
        + "ConstDivide.EXACT_DIVIDEND_BOUND", "unsat",
        List.of("(assert (not (<= " + day + " "
            + VarkaDivisionNodes.ConstDivide.EXACT_DIVIDEND_BOUND
            + ")))"));
    check(out, "subtractTimes, timeDiff: a difference of two times does not wrap and is under "
        + "DAY_OF_NANOS in magnitude", "unsat",
        List.of(times, "(assert (not (and (= (jlong.sub e s) (- e s)) (< (abs (- e s)) " + day
            + "))))"));
    check(out, "subtractTimes, timeDiff: and the difference reaches DAY_OF_NANOS - 1", "sat",
        List.of(times, "(assert (= (- e s) " + (day - 1) + "))"));
    for (TimeUnit u : TIME_UNITS) {
      long unit = u.nanos();
      check(out, "timeTrunc to " + u.name() + ": (t / unit) * unit does not wrap and is at most t",
          "unsat", List.of(time,
              "(define-fun q () Int (jlong.div t " + unit + "))",
              "(assert (not (and (= (jlong.mul q " + unit + ") (* q " + unit + ")) (<= (* q " + unit
                  + ") t) (<= 0 q))))"));
    }
    long hour = TIME_UNITS.get(4).nanos();
    long min = TIME_UNITS.get(3).nanos();
    long sec = TIME_UNITS.get(2).nanos();
    rule(out, "hour: t / HOUR lies in [0, " + (day / hour - 1) + "]", List.of(time),
        "(jlong.div t " + hour + ")", "0", lit(day / hour - 1));
    rule(out, "minute: t / MINUTE lies in [0, " + (day / min - 1) + "]", List.of(time),
        "(jlong.div t " + min + ")", "0", lit(day / min - 1));
    rule(out, "second: t / SECOND lies in [0, " + (day / sec - 1) + "]", List.of(time),
        "(jlong.div t " + sec + ")", "0", lit(day / sec - 1));
    for (long d : new long[] {min, sec}) {
      long qb = quotientBound(day, d);
      check(out, "quotientBound: |x| < b gives |x / " + d + "| < max(1, ceil(b / " + d + ")), with "
          + "b symbolic", "unsat", List.of("(declare-const x Int) (declare-const b Int)",
              "(assert (and (>= b 1) (< (abs x) b) (jlong.in x)))",
              "(define-fun c () Int (div (+ b " + (d - 1) + ") " + d + "))",
              "(assert (not (< (abs (jlong.div x " + d + ")) (ite (>= c 1) c 1))))"));
      check(out, "quotientBound: with the floor in place of the ceiling it does not", "sat",
          List.of("(declare-const x Int) (declare-const b Int)",
              "(assert (and (>= b 1) (< (abs x) b) (jlong.in x)))",
              "(define-fun c () Int (div b " + d + "))",
              "(assert (not (< (abs (jlong.div x " + d + ")) (ite (>= c 1) c 1))))"));
      check(out, "quotientBound(DAY_OF_NANOS, " + d + ") is " + qb
          + ", as ConstDivide.quotientBound computes it", "unsat",
          List.of("(assert (not (= (div (+ " + day + " " + (d - 1) + ") " + d + ") " + qb
              + ")))"));
      rule(out, "remainderOfSixty: for x in [0, " + qb + "), x - (x / " + minute + ") * " + minute
          + " in wrapping arithmetic is x mod " + minute + ", in [0, " + (minute - 1) + "]",
          List.of("(declare-const x Int)", "(assert (and (<= 0 x) (< x " + qb + ")))",
              "(define-fun r () Int (jlong.sub x (jlong.mul (jlong.div x " + minute + ") " + minute
                  + ")))"),
          "r", "0", lit(minute - 1), " (= r (mod x " + minute + "))");
    }
    for (TimeUnit u : TIME_UNITS) {
      long unit = u.nanos();
      check(out, "timeToUnit by " + u.name() + ": a time's quotient lies in [0, "
          + ((day - 1) / unit) + "]", "unsat", List.of(time,
              "(assert (not (and (<= 0 (jlong.div t " + unit + ")) (<= (jlong.div t " + unit + ") "
                  + ((day - 1) / unit) + "))))"));
    }
    for (TimeUnit u : TIME_UNITS.subList(0, 3)) {
      long unit = u.nanos();
      long top = (day - 1) / unit;
      check(out, "timeFromUnits by " + u.name() + ": a count in [0, " + top + "] times the unit "
          + "does not wrap and is a time of day", "unsat",
          List.of("(declare-const n Int)", "(assert (and (<= 0 n) (<= n " + top + ")))",
              "(define-fun p () Int (* n " + unit + "))",
              "(assert (not (and (= (jlong.mul n " + unit + ") p) (<= 0 p) (< p " + day
                  + "))))"));
      check(out, "timeFromUnits by " + u.name() + ": one count past the guard is not a time of "
          + "day", "sat", List.of("(declare-const n Int)",
              "(assert (= n " + (top + 1) + "))",
              "(assert (not (< (* n " + unit + ") " + day + ")))"));
    }
    return out.toString();
  }

  // -----------------------------------------------------------------------------------------
  // The nanosecond timestamps (VARKA-662): the forms' conversions, their guards and the compare.
  // -----------------------------------------------------------------------------------------

  /** The values {@code lo} to {@code hi} of a form's first word, a long. */
  private record Words(long lo, long hi) {

    /**
     * The words that count units of {@code unit}, whose product with it leaves room in a long for
     * every rest from 0 to {@code unit - 1}.
     */
    static Words of(long unit) {
      return new Words(Long.MIN_VALUE / unit, (Long.MAX_VALUE - unit + 1) / unit);
    }

    String holds(String word) {
      return "(and (<= " + lit(lo) + " " + word + ") (<= " + word + " " + lit(hi) + "))";
    }

    String leavesOut(String word) {
      return "(or (< " + word + " " + lit(lo) + ") (> " + word + " " + lit(hi) + "))";
    }
  }

  /**
   * The range condition of each conversion that has one, on the first word of the form it reads
   * (`VARKA-662.md` 4.9). R1 is Spark's epoch microseconds and the nanoseconds within one, R2 is
   * epoch nanoseconds, R3 epoch seconds and the nanoseconds of the second, R4 epoch days and the
   * nanoseconds of the day. No kernel converts yet: when row 699 builds the conversions, its nodes
   * state these ranges, and this file is to read them from there.
   */
  private static final Words R1_TO_R2 = Words.of(DateTimeConstants.NANOS_PER_MICROS);
  private static final Words R3_TO_R1 = Words.of(DateTimeConstants.MICROS_PER_SECOND);
  private static final Words R4_TO_R1 = Words.of(DateTimeConstants.MICROS_PER_DAY);
  private static final Words R3_TO_R2 = Words.of(DateTimeConstants.NANOS_PER_SECOND);
  private static final Words R4_TO_R2 = Words.of(DateTimeConstants.NANOS_PER_DAY);

  /** The seconds whose day is an int, which R4's first word is. */
  private static final Words R3_TO_R4 =
      new Words(Integer.MIN_VALUE * DateTimeConstants.SECONDS_PER_DAY,
          (Integer.MAX_VALUE + 1L) * DateTimeConstants.SECONDS_PER_DAY - 1);

  /** The days of every long of microseconds. */
  private static final Words R1_DAYS =
      new Words(Math.floorDiv(Long.MIN_VALUE, DateTimeConstants.MICROS_PER_DAY),
          Long.MAX_VALUE / DateTimeConstants.MICROS_PER_DAY);

  /**
   * {@code nanos_representations.smt2}: each conversion between the four forms of a nanosecond
   * timestamp is exact under its range condition and not one step outside it.
   */
  static String nanosRepresentations() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The representations of a nanosecond timestamp and the conversions between them
        ; (VARKA-662). R1 is (m, n): epoch microseconds and the nanoseconds within one, 0 to 999.
        ; R2 is x: epoch nanoseconds. R3 is (s, f): epoch seconds and the nanoseconds of the
        ; second. R4 is (d, t): epoch days, an int, and the nanoseconds of the day. Each conversion
        ; below is written with Java's wrapping long operators and is the exact value under its
        ; range condition; one step outside the condition it is not. The quotient and the rest
        ; of a second word are the exception: written with exact operators, they are Java's only
        ; because f and t are never negative and are far inside a long. The order of the first
        ; words and then the second is the order of the values. No kernel converts yet (row
        ; 699).
        """);
    out.append(rendered("ALL"));
    out.append("(define-fun DAYNS () Int ").append(DateTimeConstants.NANOS_PER_DAY).append(")\n");
    out.append("(define-fun DAYUS () Int ").append(DateTimeConstants.MICROS_PER_DAY)
        .append(")\n");
    out.append("""
        (declare-const m Int)
        (declare-const nn Int)
        (declare-const x Int)
        (declare-const s Int)
        (declare-const f Int)
        (declare-const d Int)
        (declare-const t Int)
        (assert (and (jlong.in m) (jlong.in x) (jlong.in s) (jint.in d)))
        (assert (and (<= 0 nn) (<= nn 999) (<= 0 f) (< f 1000000000) (<= 0 t) (< t DAYNS)))
        ; The exact count of nanoseconds of each form.
        (define-fun v1 () Int (+ (* m 1000) nn))
        (define-fun v3 () Int (+ (* s 1000000000) f))
        (define-fun v4 () Int (+ (* d DAYNS) t))
        """);
    exactInRange(out, "E12", "R1 to R2", "m", R1_TO_R2, "n", """
        (define-fun x12 () Int (jlong.add (jlong.mul m 1000) nn))
        """, "(= x12 v1)");
    exactAlways(out, "E21", "R2 to R1", """
        (define-fun m21 () Int (jlong.floorDiv x 1000))
        (define-fun n21 () Int (jlong.sub x (jlong.mul m21 1000)))
        """, "(and (<= 0 n21) (<= n21 999) (= (+ (* m21 1000) n21) x))");
    long perMicro = DateTimeConstants.NANOS_PER_MICROS;
    var back = new Words(R1_TO_R2.lo() * perMicro, R1_TO_R2.hi() * perMicro + perMicro - 1);
    String declined = "(assert (not " + R1_TO_R2.holds("m21") + "))";
    check(out, "E21 then E12: the first word is in E12's range for x from " + back.lo() + " to "
        + back.hi(), "unsat", List.of("(assert " + back.holds("x") + ")", declined));
    check(out, "E21 then E12: at " + (back.hi() + 1) + " the first word is past E12's range",
        "sat", List.of("(assert (= x " + lit(back.hi() + 1) + "))", declined));
    check(out, "E21 then E12: at " + (back.lo() - 1) + " the first word is under E12's range",
        "sat", List.of("(assert (= x " + lit(back.lo() - 1) + "))", declined));
    exactAlways(out, "E13", "R1 to R3", """
        (define-fun s13 () Int (jlong.floorDiv m 1000000))
        (define-fun f13 () Int
          (jlong.add (jlong.mul (jlong.sub m (jlong.mul s13 1000000)) 1000) nn))
        """, "(and (<= 0 f13) (< f13 1000000000) (= (+ (* s13 1000000000) f13) v1))");
    exactInRange(out, "E31", "R3 to R1", "s", R3_TO_R1, "f", """
        (define-fun q31 () Int (div f 1000))
        (define-fun m31 () Int (jlong.add (jlong.mul s 1000000) q31))
        (define-fun n31 () Int (- f (* q31 1000)))
        """, "(and (<= 0 n31) (<= n31 999) (= (+ (* m31 1000) n31) v3))");
    exactAlways(out, "E14", "R1 to R4", """
        (define-fun d14 () Int (jlong.floorDiv m DAYUS))
        (define-fun t14 () Int
          (jlong.add (jlong.mul (jlong.sub m (jlong.mul d14 DAYUS)) 1000) nn))
        """, "(and (<= 0 t14) (< t14 DAYNS) (= (+ (* d14 DAYNS) t14) v1) " + R1_DAYS.holds("d14")
        + ")");
    exactInRange(out, "E41", "R4 to R1", "d", R4_TO_R1, "t", """
        (define-fun q41 () Int (div t 1000))
        (define-fun m41 () Int (jlong.add (jlong.mul d DAYUS) q41))
        (define-fun n41 () Int (- t (* q41 1000)))
        """, "(and (<= 0 n41) (<= n41 999) (= (+ (* m41 1000) n41) v4))");
    exactAlways(out, "E23", "R2 to R3", """
        (define-fun s23 () Int (jlong.floorDiv x 1000000000))
        (define-fun f23 () Int (jlong.sub x (jlong.mul s23 1000000000)))
        """, "(and (<= 0 f23) (< f23 1000000000) (= (+ (* s23 1000000000) f23) x))");
    exactInRange(out, "E32", "R3 to R2", "s", R3_TO_R2, "f", """
        (define-fun x32 () Int (jlong.add (jlong.mul s 1000000000) f))
        """, "(= x32 v3)");
    exactAlways(out, "E24", "R2 to R4", """
        (define-fun d24 () Int (jlong.floorDiv x DAYNS))
        (define-fun t24 () Int (jlong.sub x (jlong.mul d24 DAYNS)))
        """, "(and (<= 0 t24) (< t24 DAYNS) (jint.in d24) (= (+ (* d24 DAYNS) t24) x))");
    exactInRange(out, "E42", "R4 to R2", "d", R4_TO_R2, "t", """
        (define-fun x42 () Int (jlong.add (jlong.mul d DAYNS) t))
        """, "(= x42 v4)");
    exactAlways(out, "E34", "R3 to R4", """
        (define-fun d34 () Int (jlong.floorDiv s 86400))
        (define-fun t34 () Int
          (jlong.add (jlong.mul (jlong.sub s (jlong.mul d34 86400)) 1000000000) f))
        """, "(and (<= 0 t34) (< t34 DAYNS) (= (+ (* d34 DAYNS) t34) v3) (=> "
        + R3_TO_R4.holds("s") + " (jint.in d34)))");
    check(out, "E34: one second over the range the day is no int", "sat",
        List.of("(assert (= s " + lit(R3_TO_R4.hi() + 1) + "))", "(assert (not (jint.in d34)))"));
    check(out, "E34: one second under the range the day is no int", "sat",
        List.of("(assert (= s " + lit(R3_TO_R4.lo() - 1) + "))", "(assert (not (jint.in d34)))"));
    exactAlways(out, "E43", "R4 to R3", """
        (define-fun q43 () Int (div t 1000000000))
        (define-fun s43 () Int (jlong.add (jlong.mul d 86400) q43))
        (define-fun f43 () Int (- t (* q43 1000000000)))
        """, "(and (<= 0 f43) (< f43 1000000000) (= (+ (* s43 1000000000) f43) v4))");
    out.append("""

        ; A second value of each form, for the orders.
        (declare-const m2 Int)
        (declare-const nn2 Int)
        (declare-const s2 Int)
        (declare-const f2 Int)
        (declare-const d2 Int)
        (declare-const t2 Int)
        (assert (and (jlong.in m2) (jlong.in s2) (jint.in d2)))
        (assert (and (<= 0 nn2) (<= nn2 999) (<= 0 f2) (< f2 1000000000) (<= 0 t2) (< t2 DAYNS)))
        """);
    sameOrder(out, "R1", "m", "nn", "v1", "(+ (* m2 1000) nn2)");
    sameOrder(out, "R3", "s", "f", "v3", "(+ (* s2 1000000000) f2)");
    sameOrder(out, "R4", "d", "t", "v4", "(+ (* d2 DAYNS) t2)");
    check(out, "cast to microseconds: the first word of R1 is the floor of the exact value by 1000",
        "unsat", List.of("(assert (not (= m (div v1 1000))))"));
    check(out, "cast to microseconds: the truncating quotient differs for some value", "sat",
        List.of("(assert (not (= m (trunc.div v1 1000))))"));
    return out.toString();
  }

  /** The conversion {@code define}: {@code exact} for every value of its form. */
  private static void exactAlways(StringBuilder out, String tag, String forms, String define,
      String exact) {
    out.append('\n').append(define);
    check(out, tag + ", " + forms + ": exact for every value", "unsat",
        List.of("(assert (not " + exact + "))"));
  }

  /**
   * The conversion {@code define}: {@code exact} where {@code word} is in {@code range}, and one
   * step outside, at either end, not for some value of the second word {@code rest}.
   */
  private static void exactInRange(StringBuilder out, String tag, String forms, String word,
      Words range, String rest, String define, String exact) {
    String wrong = "(assert (not " + exact + "))";
    out.append('\n').append(define);
    check(out, tag + ", " + forms + ": exact for " + word + " in the range", "unsat",
        List.of("(assert " + range.holds(word) + ")", wrong));
    check(out, tag + ": one step under the range it wraps for some " + rest, "sat",
        List.of("(assert (= " + word + " " + lit(range.lo() - 1) + "))", wrong));
    check(out, tag + ": one step over the range it wraps for some " + rest, "sat",
        List.of("(assert (= " + word + " " + lit(range.hi() + 1) + "))", wrong));
  }

  /**
   * The order and the equality of a two-word form are those of the values {@code a} and {@code b},
   * the second value's words being named as the first's with a 2.
   */
  private static void sameOrder(StringBuilder out, String form, String word, String rest, String a,
      String b) {
    String ties = "(= " + word + " " + word + "2)";
    check(out, "order of " + form
        + ": the first word, then the second, is the order of the exact values", "unsat",
        List.of("(assert (not (= (or (< " + word + " " + word + "2) (and " + ties + " (< " + rest
            + " " + rest + "2))) (< " + a + " " + b + "))))"));
    check(out, "equality of " + form + ": equal words are equal values and the reverse", "unsat",
        List.of("(assert (not (= (and " + ties + " (= " + rest + " " + rest + "2)) (= " + a + " "
            + b + "))))"));
  }

  /**
   * {@code nanos_guards.smt2}: the sign bit of each guard's lane formula is set exactly where the
   * value is outside the guard's range (`VARKA-662.md` 4.3).
   */
  static String nanosGuards() {
    // The interval 1:00:01.5 and the zone eight hours behind UTC are the study's own.
    long literal = 3_601_500_000L;
    long offset = -8 * DateTimeConstants.MICROS_PER_HOUR;
    long perMicro = DateTimeConstants.NANOS_PER_MICROS;
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The guards of a nanosecond timestamp's conversions and sums (VARKA-662). A guard is one
        ; lane formula whose sign bit is set where a value is outside its range; a loop ORs it
        ; into one accumulator and reads the sign once. Three forms: the window,
        ; (v - lo) | (hi - v); the sum, (x ^ r) & (y ^ r) for r = x + y; and the floor, x & ~r for
        ; r the floor of x to a multiple. Each is stated over the signs of its wrapping terms: the
        ; sign of a | b is set where either's is, of a & b where both are, of a ^ b where the two
        ; differ, and of ~a where a's is not. The literal is 1:00:01.5 and the zone's offset eight
        ; hours behind UTC, those of the row's study. No kernel holds these guards yet (row 699).
        """);
    out.append(rendered("ALL"));
    out.append("""
        (declare-const v Int)
        (declare-const x Int)
        (declare-const y Int)
        (declare-const lo Int)
        (declare-const hi Int)
        (declare-const w Int)
        (assert (and (jlong.in v) (jlong.in x) (jlong.in y) (jlong.in lo) (jlong.in hi)
          (jint.in w)))
        ; The window's sign in long lanes and in int lanes; the sum's; the floor's.
        (define-fun win ((a Int) (l Int) (h Int)) Bool
          (or (< (jlong.sub a l) 0) (< (jlong.sub h a) 0)))
        (define-fun wini ((a Int) (l Int) (h Int)) Bool
          (or (< (jint.sub a l) 0) (< (jint.sub h a) 0)))
        (define-fun ovf ((a Int) (b Int)) Bool
          (and (distinct (< a 0) (< (jlong.add a b) 0))
            (distinct (< b 0) (< (jlong.add a b) 0))))
        (define-fun flr ((a Int) (h Int)) Int (jlong.mul (jlong.floorDiv a h) h))
        (define-fun wrapped ((a Int) (h Int)) Bool (and (< a 0) (>= (flr a h) 0)))
        """);
    String inexact = "(assert (not (= (win v lo hi) (or (< v lo) (> v hi)))))";
    check(out, "window: exact for every long, whatever the window, where hi - lo is under 2^63",
        "unsat", List.of("(assert (and (<= lo hi) (<= (- hi lo) jlong.MAX)))", inexact));
    check(out, "window: a window of 2^63 or more is not exact, so a bound at an end of a long "
        + "takes another form", "sat", List.of("(assert (= lo jlong.MIN))",
            "(assert (= hi " + lit(Long.MAX_VALUE - literal) + "))", inexact));
    check(out, "window of int lanes: exact for every int where hi - lo is under 2^31", "unsat",
        List.of("(assert (and (jint.in lo) (jint.in hi) (<= lo hi) (<= (- hi lo) jint.MAX)))",
            "(assert (not (= (wini w lo hi) (or (< w lo) (> w hi)))))"));
    window(out, "R1 to R2, m", R1_TO_R2);
    window(out, "R3 to R1, s", R3_TO_R1);
    window(out, "R3 to R2, s", R3_TO_R2);
    window(out, "R3 to R4, s", R3_TO_R4);
    window(out, "R4 to R1, d", R4_TO_R1);
    window(out, "R4 to R2, d", R4_TO_R2);
    window(out, "the interval of a sum in R2, q", R1_TO_R2);
    intWindow(out, "R4 to R1, d", R4_TO_R1);
    intWindow(out, "R4 to R2, d", R4_TO_R2);
    check(out, "sum: the sign is set exactly where x + y is no long", "unsat",
        List.of("(assert (not (= (ovf x y) (not (jlong.in (+ x y))))))"));
    constantSum(out, "the literal in R1", literal);
    constantSum(out, "the literal in R2", literal * perMicro);
    constantSum(out, "the zone's offset in R1", offset);
    constantSum(out, "the zone's offset in R2", offset * perMicro);
    floorToHour(out, "R1", DateTimeConstants.MICROS_PER_HOUR, literal);
    floorToHour(out, "R2", DateTimeConstants.MICROS_PER_HOUR * perMicro, literal * perMicro);
    return out.toString();
  }

  /** The window over {@code range} in long lanes: for every long, and at its two ends. */
  private static void window(StringBuilder out, String what, Words range) {
    String of = " " + lit(range.lo()) + " " + lit(range.hi()) + ")";
    check(out, "window " + what + " in " + range.lo() + " to " + range.hi()
        + ": exact for every long", "unsat",
        List.of("(assert (not (= (win v" + of + " " + range.leavesOut("v") + ")))"));
    check(out, "window " + what + ": one under and one over decline, the two ends do not", "unsat",
        List.of("(assert (not (and (win " + lit(range.lo() - 1) + of + " (win "
            + lit(range.hi() + 1) + of + "\n  (not (win " + lit(range.lo()) + of + ") (not (win "
            + lit(range.hi()) + of + "))))"));
  }

  private static void intWindow(StringBuilder out, String what, Words range) {
    check(out, "window " + what + " in int lanes: exact for every int", "unsat",
        List.of("(assert (not (= (wini w " + lit(range.lo()) + " " + lit(range.hi()) + ") "
            + range.leavesOut("w") + ")))"));
  }

  /** The sum of a long and the constant {@code c} declines exactly the longs it wraps for. */
  private static void constantSum(StringBuilder out, String what, long c) {
    long last = c < 0 ? Long.MIN_VALUE - c : Long.MAX_VALUE - c;
    String outside = "(" + (c < 0 ? "<" : ">") + " x " + lit(last) + ")";
    check(out, "sum of " + what + ": declines exactly " + (c < 0 ? "under " : "above ") + last,
        "unsat", List.of("(assert (not (= (ovf x " + lit(c) + ") " + outside + ")))"));
  }

  /** The floor to a multiple of {@code hour}, guarded, and unguarded after {@code literal}. */
  private static void floorToHour(StringBuilder out, String form, long hour, long literal) {
    long least = Long.MIN_VALUE / hour * hour;
    String what = "floor to an hour in " + form;
    check(out, what + ": the sign is set exactly under " + least, "unsat",
        List.of("(assert (not (= (wrapped x " + hour + ") (< x " + lit(least) + "))))"));
    check(out, what + ": from " + least + " on the lanes' floor is the exact one", "unsat",
        List.of("(assert (>= x " + lit(least) + "))", "(assert (not (= (flr x " + hour
            + ") (* (div x " + hour + ") " + hour + "))))"));
    check(out, what + ": after the literal's sum it needs no guard", "unsat",
        List.of("(assert (jlong.in (+ x " + literal + ")))",
            "(assert (< (+ x " + literal + ") " + lit(least) + "))"));
  }

  /**
   * {@code nanos_less.smt2}: the comparison of two nanosecond timestamps with no mask, which two
   * long lanes need, since C2 has no instructions for their masks on x86.
   */
  static String nanosLess() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; Whether one nanosecond timestamp is before another, as a sign and with no mask
        ; (VARKA-662), for two long lanes, whose masks C2 has no instructions for on x86. A value is
        ; a first word a and a second word b, from 0 to under a day of nanoseconds, which holds the
        ; second words of R1, R3 and R4; R2 is one word.
        ;
        ;   borrow = (b - b2) >> 63
        ;   sign   = (a & ~a2) | (~(a ^ a2) & (a - a2 + borrow))      negative where before
        ;
        ; Over 64-bit vectors, whose operators here are Java's long operators exactly: the shift's
        ; count is the constant 63. The prelude is inserted and not used.
        """);
    out.append(rendered("ALL"));
    out.append("""
        (declare-const a (_ BitVec 64))
        (declare-const a2 (_ BitVec 64))
        (declare-const b (_ BitVec 64))
        (declare-const b2 (_ BitVec 64))
        """);
    out.append("(define-fun day () (_ BitVec 64) ").append(bv64(DateTimeConstants.NANOS_PER_DAY))
        .append(")\n");
    out.append("""
        (define-fun zero () (_ BitVec 64) #x0000000000000000)
        (define-fun before () Bool (or (bvslt a a2) (and (= a a2) (bvslt b b2))))
        (define-fun borrow () (_ BitVec 64) (bvashr (bvsub b b2) #x000000000000003f))
        (define-fun sign.of ((difference (_ BitVec 64))) (_ BitVec 64)
          (bvor (bvand a (bvnot a2)) (bvand (bvnot (bvxor a a2)) difference)))
        (define-fun sign () (_ BitVec 64) (sign.of (bvadd (bvsub a a2) borrow)))
        """);
    String rests = "(assert (and (bvsge b zero) (bvslt b day) (bvsge b2 zero) (bvslt b2 day)))";
    String wrong = "(assert (not (= (bvslt sign zero) before)))";
    check(out, "the sign is set exactly where the pair is before the other", "unsat",
        List.of(rests, wrong));
    check(out, "with any second words it is not", "sat", List.of(wrong));
    check(out, "with the second words' difference in place of its sign it is not", "sat",
        List.of(rests, "(assert (not (= (bvslt (sign.of (bvadd (bvsub a a2) (bvsub b b2))) zero) "
            + "before)))"));
    check(out, "of one word, with no borrow, the sign is set exactly where a is before a2",
        "unsat", List.of("(assert (not (= (bvslt (sign.of (bvsub a a2)) zero) (bvslt a a2))))"));
    return out.toString();
  }

  // -----------------------------------------------------------------------------------------
  // The bitmap functions (VARKA-335).
  // -----------------------------------------------------------------------------------------

  /**
   * {@code bitmap.smt2}: {@code VarkaNodeCompiler.bitmap}'s lowering of
   * {@code bitmap_bucket_number} and {@code bitmap_bit_position} is
   * {@code BitmapExpressionUtils}' for every long, with the shift and the mask rendered from
   * Spark's {@code NUM_BITS} as the compiler derives them.
   */
  static String bitmap() {
    long n = BitmapExpressionUtils.NUM_BITS;
    int shift = Long.numberOfTrailingZeros(n);
    if (1L << shift != n) {
      throw new IllegalStateException("bitmap.smt2 states a shift and a mask for a power of two, "
          + "and NUM_BITS is " + n);
    }
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The bitmap functions' lowering (VARKA-335) is Spark's for every long. Spark's
        ; BitmapExpressionUtils, with N = NUM_BITS:
        ;
        ;   bitmapBucketNumber(v) = v > 0 ? 1 + (v - 1) / N : v / N
        ;   bitmapBitPosition(v)  = v > 0 ? (v - 1) % N : (-v) % N
        ;
        ; VarkaNodeCompiler.bitmap, over the long lane, with N = 2^shift:
        ;
        ;   w = v > 0 ? v - 1 : -v           a blend of a wrapping subtract and negate
        ;   position = w & (N - 1)
        ;   q = w >>> shift
        ;   bucket = v > 0 ? q + 1 : -q      a second blend on the same comparison
        ;
        ; w is never negative but at Long.MIN_VALUE, where -v wraps to itself, Spark's (-v) % N
        ; is 0 and so is the mask, and w >>> shift is 2^(63 - shift), whose negation is
        ; Long.MIN_VALUE / N. Every operation is by a constant, so each claim is linear. Beside
        ; them, that the domain admits Long.MIN_VALUE, and the neighbours: the shift one less, the
        ; mask one bit narrower, and the arithmetic shift in place of the logical one. The logic
        ; is ALL because cvc5 answers the position's claim unknown under QF_NIA and proves it in a
        ; fraction of a second under ALL.
        """);
    out.append(rendered("ALL"));
    String v = "(declare-const v Int)\n(assert (jlong.in v))";
    String w = "(define-fun w () Int (ite (> v 0) (jlong.sub v 1) (jlong.neg v)))";
    String bucketSpec = "(ite (> v 0) (jlong.add 1 (jlong.div (jlong.sub v 1) " + n
        + ")) (jlong.div v " + n + "))";
    String positionSpec = "(ite (> v 0) (jlong.rem (jlong.sub v 1) " + n
        + ") (jlong.rem (jlong.neg v) " + n + "))";
    check(out, "bitmap_bucket_number: the lowering is BitmapExpressionUtils.bitmapBucketNumber "
        + "for every long", "unsat",
        List.of(v, w, "(assert (not (= " + bitmapBucket("jlong.ushr", shift) + " " + bucketSpec
            + ")))"));
    check(out, "bitmap_bit_position: the lowering is BitmapExpressionUtils.bitmapBitPosition "
        + "for every long", "unsat",
        List.of(v, w, "(assert (not (= (jlong.and.low w " + n + ") " + positionSpec + ")))"));
    check(out, "the domain admits Long.MIN_VALUE, where -v wraps", "sat",
        List.of(v, w, "(assert (= v jlong.MIN))", "(assert (= w jlong.MIN))"));
    check(out, "bitmap_bucket_number: with the shift one less it is not", "sat",
        List.of(v, w, "(assert (not (= " + bitmapBucket("jlong.ushr", shift - 1) + " "
            + bucketSpec + ")))"));
    check(out, "bitmap_bucket_number: with the arithmetic shift it is not, at Long.MIN_VALUE",
        "sat", List.of(v, w, "(assert (not (= " + bitmapBucket("jlong.shr", shift) + " "
            + bucketSpec + ")))"));
    check(out, "bitmap_bit_position: with the mask a bit narrower it is not", "sat",
        List.of(v, w, "(assert (not (= (jlong.and.low w " + (n / 2) + ") " + positionSpec
            + ")))"));
    return out.toString();
  }

  /** The lowering's bucket over {@code w}, with {@code op} its shift by {@code k}. */
  private static String bitmapBucket(String op, int k) {
    return "(ite (> v 0) (jlong.add (" + op + " w " + k + ") 1) (jlong.neg (" + op + " w " + k
        + ")))";
  }

  // -----------------------------------------------------------------------------------------
  // The year-month interval division, HALF_UP on the int lane (VARKA-89).
  // -----------------------------------------------------------------------------------------

  /**
   * Every literal divisor {@code VarkaEmitterYmDivideSuite} sweeps over all 2^32 dividends:
   * small ones, powers of two and their neighbours up to 2^30, the extremes, and every
   * {@code Byte} divisor, in both signs, none of them 0, 1 or -1. The suite asserts its own list
   * is this one.
   */
  static final List<Integer> YM_DIVISORS = ymDivisors();

  private static List<Integer> ymDivisors() {
    var positive = new LinkedHashSet<Integer>();
    for (int d = 2; d <= 20; d++) {
      positive.add(d);
    }
    for (int d : new int[] {60, 100, 360, 1000, 3600, 12345, 32767, 65537, 12345679}) {
      positive.add(d);
    }
    for (int k = 1; k <= 30; k++) {
      positive.add((1 << k) - 1);
      positive.add(1 << k);
      positive.add((1 << k) + 1);
    }
    positive.add(Integer.MAX_VALUE);
    positive.add(Integer.MAX_VALUE - 1);
    positive.removeIf(d -> d < 2);
    var all = new LinkedHashSet<Integer>(positive);
    for (int d : positive) {
      all.add(-d);
    }
    all.add(Integer.MIN_VALUE);
    all.add(Integer.MIN_VALUE + 1);
    for (int d = -128; d <= 127; d++) {
      if (d != 0 && d != 1 && d != -1) {
        all.add(d);
      }
    }
    return List.copyOf(all);
  }

  /**
   * {@code ym_divide.smt2}: the quotient {@code VarkaIntervalCompiler.divide} emits for
   * {@code ym / d}, {@code d} an int-family literal with {@code |d| >= 2}, is
   * {@code IntMath.divide(months, d, RoundingMode.HALF_UP)} for every int dividend, with every
   * wrap of the lane's int arithmetic in place. The specification is stated in unbounded
   * integers, as Guava states HALF_UP: the magnitude of the quotient rounded up when twice the
   * remainder reaches the divisor's magnitude, with the sign of the product of the signs. It is
   * pinned to {@code IntMath} at sample pairs while rendering.
   */
  static String ymDivide() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The year-month interval division (VARKA-89), ym / d for an int-family literal d with
        ; |d| >= 2, is IntMath.divide(months, d, HALF_UP) for every int dividend. What
        ; VarkaIntervalCompiler.divide emits, per lane, with the int lane's wrapping arithmetic:
        ;
        ;   q = m / d                      truncating, ConstDivide
        ;   r = m - q * d                  wrapping multiply and subtract
        ;   magnitude = m < 0 ? -r : r     wrapping negate
        ;   bump = magnitude >= (|d| + 1) / 2 ? (m < 0 ? -away : away) : 0, away = d > 0 ? 1 : -1
        ;   result = q + bump              wrapping add
        ;
        ; The specification is Guava's HALF_UP in unbounded integers: with a = |m| and b = |d|,
        ; the quotient a / b is raised by one when 2 * (a mod b) >= b, and takes the sign of
        ; m * d. The form's one non-obvious step, that the wrapping q * d is exact because the
        ; true remainder fits an int, is not assumed: every wrap is the prelude's own, so the
        ; claim is over what the lane computes.
        ;
        ; The solver proves it for each divisor in VarkaProofFiles.YM_DIVISORS, the list
        ; VarkaEmitterYmDivideSuite sweeps over all 2^32 dividends, with the dividend symbolic.
        ; The divisor symbolic as well, with |d| >= 2, is out of reach: Z3 5.1.0 answers neither
        ; the whole claim in 100 seconds nor any of the four sign cases in 50. Beside them, for
        ; a few divisors, that neighbouring forms are wrong (a threshold one lower or one higher,
        ; the bump's direction not reversed for a negative dividend, and not reversed for a
        ; negative divisor), and that the specification equals IntMath at sample pairs.
        """);
    out.append(rendered("QF_NIA"));
    out.append("""

        (define-fun ym.half.up ((m Int) (d Int)) Int
          (let ((mag (+ (div (abs m) (abs d)) (ite (>= (* 2 (mod (abs m) (abs d))) (abs d)) 1 0))))
            (ite (= (>= m 0) (> d 0)) mag (- mag))))

        ; The emitted form. lo is the bump's threshold, up the bump for a positive dividend, dn
        ; the bump for a negative one.
        (define-fun ym.lowered ((m Int) (d Int) (lo Int) (up Int) (dn Int)) Int
          (let ((q (jint.div m d)))
            (let ((r (jint.sub m (jint.mul q d))))
              (let ((neg (< m 0)))
                (let ((mag (ite neg (jint.neg r) r)))
                  (jint.add q (ite (>= mag lo) (ite neg dn up) 0)))))))

        (declare-const m Int)
        (assert (jint.in m))
        """);
    for (int d : YM_DIVISORS) {
      int half = (int) ((Math.abs((long) d) + 1) / 2);
      int away = d > 0 ? 1 : -1;
      check(out, "d = " + d + ": the emitted form is HALF_UP for every int dividend", "unsat",
          List.of("(assert (not (= " + ymLowered(d, half, away, -away) + " (ym.half.up m "
              + lit(d) + "))))"));
    }
    for (int d : new int[] {2, 7, -7, 12, Integer.MIN_VALUE}) {
      int half = (int) ((Math.abs((long) d) + 1) / 2);
      int away = d > 0 ? 1 : -1;
      check(out, "d = " + d + ": with the threshold one lower it is not", "sat",
          List.of("(assert (not (= " + ymLowered(d, half - 1, away, -away) + " (ym.half.up m "
              + lit(d) + "))))"));
      check(out, "d = " + d + ": with the threshold one higher it is not", "sat",
          List.of("(assert (not (= " + ymLowered(d, half + 1, away, -away) + " (ym.half.up m "
              + lit(d) + "))))"));
      check(out, "d = " + d + ": with the bump's direction not reversed for a negative "
          + "dividend it is not", "sat",
          List.of("(assert (not (= " + ymLowered(d, half, away, away) + " (ym.half.up m "
              + lit(d) + "))))"));
      if (d < 0) {
        check(out, "d = " + d + ": with the bump's direction ignoring the divisor's sign it is "
            + "not", "sat",
            List.of("(assert (not (= " + ymLowered(d, half, 1, -1) + " (ym.half.up m " + lit(d)
                + "))))"));
      }
    }
    int[][] pairs = {{7, 2}, {-7, 2}, {5, -2}, {-5, -2}, {Integer.MIN_VALUE, 2},
        {Integer.MAX_VALUE, 2}, {Integer.MIN_VALUE, Integer.MIN_VALUE}, {Integer.MAX_VALUE, -3},
        {Integer.MIN_VALUE, 7}, {17, 12}, {-18, 12}, {6, 12}, {-6, 12}, {0, 5}};
    for (int[] p : pairs) {
      int expected = IntMath.divide(p[0], p[1], RoundingMode.HALF_UP);
      check(out, "the specification at m = " + p[0] + ", d = " + p[1] + " is IntMath's "
          + expected, "unsat",
          List.of("(assert (not (= (ym.half.up " + lit(p[0]) + " " + lit(p[1]) + ") "
              + lit(expected) + ")))"));
    }
    return out.toString();
  }

  private static String ymLowered(int d, int lo, int up, int dn) {
    return "(ym.lowered m " + lit(d) + " " + lit(lo) + " " + lit(up) + " " + lit(dn) + ")";
  }

  // -----------------------------------------------------------------------------------------
  // The interval products by an integral literal, a range guard and a wrapping multiply
  // (VARKA-103).
  // -----------------------------------------------------------------------------------------

  /**
   * {@code int_checked_multiply.smt2}: the overflow test of each form of a checked int multiply
   * ({@code VarkaEmitOptions.CheckedIntMultiply}, VARKA-95 2.2) is exact, and its value is the
   * product.
   */
  static String intCheckedMultiply() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The checked int multiply (VARKA-95 2.2). Math.multiplyExact raises where the product of
        ; two ints is no int. Both forms read the product at 64 bits, where the first check shows
        ; it is exact; the rest are over any p in the products' range. Per lane,
        ;
        ;   HALVES      hi = L2I(p >>> 32), lo = x * y on the int lane, overflow: hi != lo >> 31
        ;   LONG_TREE   the guard MIN <= p <= MAX on the long lane, then L2I(p)
        """);
    // ALL rather than QF_NIA: every claim but the first is linear in p.
    out.append(rendered("ALL"));
    out.append("""

        (declare-const x Int)
        (declare-const y Int)
        (declare-const p Int)
        (define-fun mul.lo () Int (jint.wrap p))
        (define-fun mul.hi () Int (l2i (jlong.ushr p 32)))
        """);
    check(out, "the product of two ints is within 2^62, so a long holds it", "unsat",
        List.of("(assert (and (jint.in x) (jint.in y)))",
            "(assert (not (and (<= (- 4611686018427387904) (* x y))"
                + " (<= (* x y) 4611686018427387904))))"));
    out.append("""

        (push 1)
        (assert (and (<= (- 4611686018427387904) p) (<= p 4611686018427387904)))
        """);
    check(out, "HALVES: the high word differs from the low word's sign exactly where p is no int",
        "unsat", List.of("(assert (= (= mul.hi (jint.shr mul.lo 31)) (not (jint.in p))))"));
    check(out, "HALVES: with a logical shift of the low word a product that fits is refused",
        "sat", List.of("(assert (jint.in p))",
            "(assert (not (= mul.hi (jint.ushr mul.lo 31))))"));
    check(out, "HALVES: the high word against zero refuses a product that fits", "sat",
        List.of("(assert (jint.in p))", "(assert (not (= mul.hi 0)))"));
    check(out, "both forms give p where it is an int", "unsat",
        List.of("(assert (jint.in p))", "(assert (not (and (= mul.lo p) (= (l2i p) p))))"));
    check(out, "with no guard the narrowed product is wrong", "sat",
        List.of("(assert (not (= (l2i p) p)))"));
    out.append("(pop 1)\n");
    return out.toString();
  }

  /**
   * The literal factors {@code dt_arith.smt2} proves the day-time product's guard for: those the
   * coverage rows and the tests use, and an illustrative spread beside them - both signs, small
   * values well inside the lane, and the int's and the long's ends.
   */
  static final List<Long> DT_FACTORS = List.of(2L, -2L, 3L, -3L, 7L, 24L, 1000L, -1L,
      (long) Integer.MIN_VALUE, (long) Integer.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE);

  /**
   * The literal factors of {@code ym * k} it proves the month count's guard for, the int lane's
   * twin: the coverage row's and the tests', {@code BIGINT} ones past the int among them, one of
   * them with the low bits of 3.
   */
  static final List<Long> YM_FACTORS = List.of(2L, -2L, 3L, -1L, (long) Integer.MIN_VALUE,
      (long) Integer.MAX_VALUE, 1L << 31, (1L << 32) + 3, Long.MIN_VALUE);

  /**
   * {@code dt_arith.smt2}: the range guard {@code VarkaIntervalCompiler.dayTimeMultiply} puts
   * ahead of the wrapping multiply in {@code dt * k} is exact - it admits a long {@code x}
   * exactly when {@code x * k} is a long, which is where {@code Math.multiplyExact} does not
   * raise - and under it the wrapping product is the true one (VARKA-103 2.2, 3.1); and the same
   * of {@code ym * k}'s guard at the int lane, where the wrapping product multiplies by the
   * factor's low 32 bits. The bounds are {@code VarkaIntervalCompiler}'s own, pinned to
   * {@code Math.multiplyExact} at both ends and one past each while rendering.
   */
  static String dtArith() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The interval products by an integral literal (VARKA-103 2.2). Spark computes dt * k as
        ; Math.multiplyExact(micros, k) and ym * k as Math.multiplyExact(months, k), or for a
        ; bigint k toIntExact(multiplyExact(months, k)), in every mode, and VarkaIntervalCompiler
        ; emits, per lane,
        ;
        ;   GuardedRange(x, lo, hi)        the batch declines where a lane leaves [lo, hi]
        ;   x * k                          wrapping multiply, by (int) k at the int lane
        ;
        ; with [lo, hi] = [ceil(MIN / k), floor(MAX / k)] for k > 0, the two swapped for k < 0,
        ; clamped to the lane (dayTimeProductBounds, yearMonthProductBounds). For each factor in
        ; VarkaProofFiles.DT_FACTORS at the long lane and YM_FACTORS at the int lane the solver
        ; shows that the guard admits x exactly when the true product is in the lane, and that
        ; under the guard the wrapping product is the true one; and, beside them, that a bound
        ; moved one further out admits a product past the lane, and that the symmetric bound
        ; +-(MAX / |k|) refuses one inside it - rendered only for k = 2, -2, Integer.MIN_VALUE,
        ; 2^31 at the int lane and Long.MIN_VALUE at the long lane, the factors whose product
        ; that reaches the lane's least value exactly lies outside the symmetric bound. Last, the
        ; quotients by a divisor of a day and the decimal literal forms (VARKA-103 2.4), below.
        """);
    // ALL rather than QF_NIA: every claim is linear, multiplies and divides by constants, and
    // under QF_NIA cvc5 answers unknown on the day split's checks in the 10 s limit, where under
    // ALL it proves the file in about 2 s.
    out.append(rendered("ALL"));
    out.append("""

        (declare-const x Int)
        """);
    out.append("(push 1)\n(assert (jlong.in x))\n");
    for (long k : DT_FACTORS) {
      long[] b = VarkaIntervalCompiler.dayTimeProductBounds(k);
      pinProduct(k, b[0], b[1]);
      productGuard(out, "jlong", Long.MIN_VALUE, Long.MAX_VALUE, k, lit(k), b);
    }
    out.append("(pop 1)\n\n; ym * k at the int lane\n(push 1)\n(assert (jint.in x))\n");
    for (long k : YM_FACTORS) {
      long[] b = VarkaIntervalCompiler.yearMonthProductBounds(k);
      pinYearMonthProduct(k, b[0], b[1]);
      productGuard(out, "jint", Integer.MIN_VALUE, Integer.MAX_VALUE, k, lit((int) k), b);
    }
    out.append("(pop 1)\n");
    dtDivide(out);
    makeDt(out);
    return out.toString();
  }

  /**
   * {@code make_dt_interval}'s products (VARKA-103 2.6): the days' under the guard its lowering
   * puts on them, and the hours' and the minutes', which fit a long for every int, so that each
   * wrapping product is the one {@code Math.multiplyExact} returns. Then the sum: the guard and
   * the three checked adds decline exactly where Spark's exact methods raise, in its order, and
   * the value is Spark's elsewhere; with the days added last a row is answered that Spark raises
   * on ({@code IntervalFault.DAYS_ADDED_LAST}).
   */
  private static void makeDt(StringBuilder out) {
    long day = DateTimeConstants.MICROS_PER_DAY;
    long most = Long.MAX_VALUE / day;
    pinProduct(day, -most, most);
    out.append("""

        ; make_dt_interval (VARKA-103 2.6): the days in microseconds under their guard, and the
        ; hours and the minutes in microseconds, which no int takes past the long.
        (push 1)
        (assert (jint.in x))
        """);
    productGuard(out, "jlong", Long.MIN_VALUE, Long.MAX_VALUE, day, lit(day),
        new long[] {-most, most});
    for (long unit : List.of(DateTimeConstants.MICROS_PER_HOUR,
        DateTimeConstants.MICROS_PER_MINUTE)) {
      check(out, "jlong k = " + unit + ": for every int the wrapping product is the true one",
          "unsat",
          List.of("(assert (not (= (jlong.mul x " + lit(unit) + ") (* x " + lit(unit) + "))))"));
    }
    out.append("""

        ; The sum over days x, hours, mins and the unscaled seconds secs. make.exact is an add that
        ; does not overflow; make.sN are the kernel's wrapping partial sums, make.tN the true ones.
        (declare-const hours Int)
        (declare-const mins Int)
        (declare-const secs Int)
        (assert (and (jint.in hours) (jint.in mins)))
        (assert (and (<= (- 999999999999999999) secs) (<= secs 999999999999999999)))
        (define-fun make.exact ((a Int) (b Int)) Bool (= (jlong.add a b) (+ a b)))
        (define-fun make.d () Int (jlong.mul x 86400000000))
        (define-fun make.h () Int (jlong.mul hours 3600000000))
        (define-fun make.m () Int (jlong.mul mins 60000000))
        (define-fun make.guard () Bool (and (<= (- 106751991) x) (<= x 106751991)))
        (define-fun make.s1 () Int (jlong.add secs make.d))
        (define-fun make.s2 () Int (jlong.add make.s1 make.h))
        (define-fun make.answers () Bool (and make.guard (make.exact secs make.d)
          (make.exact make.s1 make.h) (make.exact make.s2 make.m)))
        (define-fun make.t1 () Int (+ secs (* x 86400000000)))
        (define-fun make.t2 () Int (+ make.t1 (* hours 3600000000)))
        (define-fun make.t3 () Int (+ make.t2 (* mins 60000000)))
        (define-fun make.spark () Bool (and (jlong.in (* x 86400000000)) (jlong.in make.t1)
          (jlong.in make.t2) (jlong.in make.t3)))
        """);
    check(out, "make_dt_interval answers exactly where Spark does not raise", "unsat",
        List.of("(assert (not (= make.answers make.spark)))"));
    check(out, "make_dt_interval is Spark's sum where it answers", "unsat",
        List.of("(assert make.answers)",
            "(assert (not (= (jlong.add make.s2 make.m) make.t3)))"));
    check(out, "make_dt_interval with the days added last answers where Spark raises", "sat",
        List.of("(assert (and make.guard (make.exact secs make.h)))",
            "(assert (make.exact (+ secs make.h) make.m))",
            "(assert (make.exact (+ secs make.h make.m) make.d))",
            "(assert (not make.spark))"));
    out.append("(pop 1)\n");
  }

  /**
   * The {@code {n, d}} of {@code dt_quotient.smt2}, {@code n / d} in lowest terms with {@code d}
   * no divisor of a day: the coverage row's and the tests', and the least numerator and
   * denominators near the ends of what fuses.
   */
  static final List<long[]> DT_GUARDED = List.of(new long[] {1, 7}, new long[] {1, 14},
      new long[] {1, 365}, new long[] {10, 13}, new long[] {4, 1461},
      new long[] {1, 1_000_000_007L}, new long[] {52_124, 7}, new long[] {1, 1L << 50 | 1});

  /**
   * {@code dt_quotient.smt2}: {@code dt} over a literal that does not divide a day
   * ({@code VarkaIntervalCompiler.halfUpGuarded}) and over a column ({@code halfUpQuotient}), both
   * Guava's {@code HALF_UP} (VARKA-103 2.4, 2.5).
   */
  static String dtQuotient() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The day-time interval's quotients that round half away from zero (VARKA-103 2.4, 2.5).
        ;
        ; By n / d in lowest terms, d no divisor of a day: under the guard |x| <= most,
        ;
        ;   m = n * x + h where x >= 0, n * x - h elsewhere     h = d >> 1
        ;   q = m / d truncated                                 ConstDivide, exact for |m| < 2^52
        ;
        ; By a column y, q = x / y and r = x - q * y as Java computes them, and q moves one from
        ; zero where |r| - (|y| - |r|) >= 0 in wrapping arithmetic. JLS 15.17.3 gives |r| < |y|.
        ;
        ; By a decimal column u / 10^s, the form of a column y = u over 10^s * x, under the guard
        ; that keeps 10^s * x a long. Spark cuts the quotient at 39 digits before it rounds.
        """);
    // ALL rather than QF_NIA, as in dt_arith.smt2: every claim is linear.
    out.append(rendered("ALL"));
    out.append("""

        (declare-const x Int)
        (declare-const y Int)
        (declare-const r Int)
        (define-fun abs2 ((v Int)) Int (ite (>= v 0) v (- v)))
        """);
    for (long[] f : DT_GUARDED) {
      long n = f[0];
      long d = f[1];
      long most = VarkaIntervalCompiler.halfUpLimit(BigInteger.valueOf(n), BigInteger.valueOf(d));
      String by = n + "/" + d;
      out.append("\n(push 1)\n(assert (and (<= " + lit(-most) + " x) (<= x " + most + ")))\n");
      out.append("(define-fun m () Int (ite (>= x 0) (+ (* " + n + " x) " + (d >> 1) + ") (- (* "
          + n + " x) " + (d >> 1) + ")))\n");
      // HALF_UP of a magnitude: the floor of itself plus a half.
      out.append("(define-fun up () Int (div (+ (* 2 (abs2 (* " + n + " x))) " + d + ") "
          + (2 * d) + "))\n");
      check(out, "x * " + by + ": the moved product is inside the division's bound", "unsat",
          List.of("(assert (not (< (abs2 m) 4503599627370496)))"));
      check(out, "x * " + by + ": the truncated quotient is HALF_UP", "unsat",
          List.of("(assert (not (= (trunc.div m " + d + ") (ite (>= x 0) up (- up)))))"));
      check(out, "x * " + by + ": half added to a negative x too is wrong", "sat",
          List.of("(assert (not (= (trunc.div (+ (* " + n + " x) " + (d >> 1) + ") " + d
              + ") (ite (>= x 0) up (- up)))))"));
      out.append("(pop 1)\n");
    }
    out.append("""

        (push 1)
        (assert (and (jlong.in y) (not (= y 0)) (jlong.in r) (< (abs2 r) (abs2 y))))
        (define-fun jabs ((v Int)) Int (ite (>= v 0) v (jlong.neg v)))
        (define-fun past () Int (jlong.sub (jabs r) (jlong.sub (jabs y) (jabs r))))
        """);
    check(out, "x / y: the wrapping test is |r| >= |y| / 2, for the least y too", "unsat",
        List.of("(assert (not (= (>= past 0) (>= (* 2 (abs2 r)) (abs2 y)))))"));
    check(out, "x / y: an exact quotient does not move", "unsat",
        List.of("(assert (and (= r 0) (>= past 0)))"));
    check(out, "x / y: the doubled remainder against |y| wraps", "sat",
        List.of("(assert (not (= (>= (jlong.mul 2 (jabs r)) (jabs y)) "
            + "(>= (* 2 (abs2 r)) (abs2 y)))))"));
    // The planted fault IntervalFault.HALF_BY_WRAPPING_SUM.
    String half = "(>= (jlong.sub (jabs r) (jlong.shr (jlong.add (jabs y) 1) 1)) 0)";
    check(out, "x / y: the remainder against (|y| + 1) >> 1 is wrong at the greatest y", "sat",
        List.of("(assert (= y 9223372036854775807))",
            "(assert (not (= " + half + " (>= (* 2 (abs2 r)) (abs2 y)))))"));
    check(out, "x / y: and right at every y whose magnitude is less", "unsat",
        List.of("(assert (< (abs2 y) 9223372036854775807))",
            "(assert (not (= " + half + " (>= (* 2 (abs2 r)) (abs2 y)))))"));
    out.append("(pop 1)\n");
    for (int scale = 0; scale <= VarkaIntervalCompiler.MOST_DIVISOR_SCALE; scale++) {
      long most = VarkaIntervalCompiler.decimalDivisorLimit(scale);
      BigInteger power = BigInteger.TEN.pow(scale);
      String by = "x / a decimal of scale " + scale;
      check(out, by + ": the dividend is a long inside the bound", "unsat",
          List.of("(assert (and (<= " + lit(-most) + " x) (<= x " + most + ")))",
              "(assert (not (jlong.in (* " + power + " x))))"));
      check(out, by + ": one past the bound it is none", "sat",
          List.of("(assert (= x " + BigInteger.valueOf(most).add(BigInteger.ONE) + "))",
              "(assert (not (jlong.in (* " + power + " x))))"));
    }
    String halfUnit = BigInteger.TEN.pow(39).shiftRight(1).toString();
    String one = BigInteger.TEN.pow(39).toString();
    out.append("""

        ; w is a quotient's magnitude times 10^39 and t its whole part, where Spark cuts it; n is
        ; the long that t's digits round to.
        (push 1)
        (declare-const w Real)
        (declare-const t Int)
        (declare-const n Int)
        (assert (and (<= 0.0 w) (<= (to_real t) w) (< w (to_real (+ t 1)))))
        """);
    String rounded = "(<= (* %s n) (+ t %s)) (< (+ t %s) (* %s (+ n 1)))".formatted(
        one, halfUnit, halfUnit, one);
    String exact = "(<= (to_real (* %s n)) (+ w %s.0)) (< (+ w %s.0) (to_real (* %s (+ n 1))))"
        .formatted(one, halfUnit, halfUnit, one);
    check(out, "cut at 39 digits, then rounded HALF_UP, is HALF_UP of the quotient", "unsat",
        List.of("(assert (and " + rounded + "))", "(assert (not (and " + exact + ")))"));
    check(out, "rounded up at 39 digits first, it is not", "sat",
        List.of("(assert (and " + rounded.replace("(+ t ", "(+ t 1 ") + "))",
            "(assert (not (and " + exact + ")))"));
    out.append("(pop 1)\n");
    return out.toString();
  }

  /**
   * The divisors of a day {@code dt_arith.smt2} proves {@code VarkaNodeCompiler.halfUpDivLong}
   * for: the coverage rows' and the tests', both signs, powers of two (which shift), a day itself
   * (which skips the multiply by {@code D / m}) and the fractions' denominators of
   * {@link #DT_FRACTIONS}.
   */
  static final List<Long> DT_DIVISORS = List.of(2L, -2L, 3L, 4L, 5L, 10L, 24L, -24L, 1000L,
      8192L, 86_400_000_000L, -86_400_000_000L);

  /**
   * The decimal literals {@code dt_arith.smt2} proves {@code dt * c} or {@code dt / c} for, as
   * {@code {literal, "*" or "/"}}: the coverage rows', the named cells of `VARKA-103.md` 3.3
   * spelled as decimals, and a fraction of each sign whose reduction moves both terms.
   */
  static final List<String[]> DT_FRACTIONS = List.of(new String[] {"0.5", "*"},
      new String[] {"-0.5", "*"}, new String[] {"1.5", "*"}, new String[] {"-1.5", "*"},
      new String[] {"0.70", "*"}, new String[] {"2.0", "/"}, new String[] {"1.5", "/"},
      new String[] {"-1.5", "/"}, new String[] {"24.0", "/"}, new String[] {"2.5", "/"});

  /**
   * {@code dt / k} by a divisor of a day and the decimal literal forms (VARKA-103 2.4): the day
   * split's quotient {@code HALF_UP} for every long, per divisor, with neighbouring forms
   * refuted; and per decimal literal, under the guard, Spark's {@code HALF_UP(x * u / 10^s)} or
   * {@code HALF_UP(x * 10^s / u)} with Spark's own {@code u} and {@code s}, the compiler's
   * reduced fraction on the lowered side.
   */
  private static void dtDivide(StringBuilder out) {
    long day = DateTimeConstants.MICROS_PER_DAY;
    out.append("""

        ; dt / k for a k dividing a day D, VarkaNodeCompiler.halfUpDivLong, every step the lane's
        ; wrapping arithmetic, with m = |k| and h = m >> 1:
        ;
        ;   qF = floorDiv(x, D)            floorDivLong, which long_divide.smt2 proves Math's
        ;   rF = x - qF * D                in [0, D)
        ;   y  = rF + b                    b = h, or (x >> 63) + h for an even m
        ;   q  = qF * (D / m) + y / m      y in [0, 2D): a ConstDivide far inside its 2^52
        ;                                  bound (long_divide.smt2 states the coverage rows'
        ;                                  divisors, 24 and 3), or a shift for a power of two;
        ;                                  for m = D, qF + y / m
        ;   negated for k < 0
        ;
        ; against Guava's HALF_UP in unbounded integers, the quotient of the magnitudes raised by
        ; one when twice the remainder reaches the divisor, signed by x * k. The products and
        ; quotients by a decimal literal are the same form after a guard and a wrapping multiply
        ; by the reduced fraction's numerator, against Spark's Decimal arithmetic on the literal's
        ; own unscaled value and scale.

        (define-fun dt.half.up ((a Int) (b Int)) Int
          (let ((mag (+ (div (abs a) (abs b)) (ite (>= (* 2 (mod (abs a) (abs b))) (abs b)) 1 0))))
            (ite (= (>= a 0) (> b 0)) mag (- mag))))

        (declare-const y Int)
        """);
    out.append("(push 1)\n(assert (jlong.in y))\n");
    for (long k : DT_DIVISORS) {
      long m = Math.abs(k);
      long h = m >> 1;
      String spec = "(assert (not (= dt.h (dt.half.up y " + lit(k) + "))))";
      check(out, "k = " + k + ": the biased remainder lies in [0, 2D)", "unsat",
          List.of(daySplit("y", m, h, k > 0, day), "(assert (not (and (<= 0 dt.y) (< dt.y "
              + 2 * day + "))))"));
      check(out, "k = " + k + ": the day split is HALF_UP(y / k) for every long y", "unsat",
          List.of(daySplit("y", m, h, k > 0, day), spec));
      // The refuted biases are stated as a choice on the sign: cvc5 answers unknown on some
      // of them with the shift inside the limit.
      check(out, "k = " + k + ": with the bias one lower it is not", "sat",
          List.of(daySplit("y", m, h - 1, negativeBias(m, h - 1), k > 0, day), spec));
      check(out, "k = " + k + ": with the bias one higher it is not", "sat",
          List.of(daySplit("y", m, h + 1, negativeBias(m, h + 1), k > 0, day), spec));
      if (k == 2) {
        // The planted fault IntervalFault.HALF_UP_BIAS_UNSIGNED: h for a negative y too.
        check(out, "k = 2: with the non-negative bias for a negative y too it is not", "sat",
            List.of(daySplit("y", 2, 1, 1, true, day), spec));
      }
      if (k < 0) {
        check(out, "k = " + k + ": without the negation it is not", "sat",
            List.of(daySplit("y", m, h, true, day), spec));
      }
    }
    out.append("(pop 1)\n\n; the decimal literal forms\n(push 1)\n(assert (jlong.in x))\n");
    for (String[] c : DT_FRACTIONS) {
      var literal = new BigDecimal(c[0]);
      BigInteger u = literal.unscaledValue();
      BigInteger p = BigInteger.TEN.pow(literal.scale());
      boolean product = c[1].equals("*");
      // Spark's quotient x * num / den with the literal's own digits, den positive.
      BigInteger num = product ? u : p.multiply(BigInteger.valueOf(u.signum()));
      BigInteger den = product ? p : u.abs();
      long[] f = VarkaIntervalCompiler.dayTimeFraction(num, den);
      if (f == null || f[1] == 1) {
        throw new IllegalStateException("dt " + c[1] + " " + c[0] + " is not a day split");
      }
      long n = Math.abs(f[0]);
      long d = f[1];
      long[] b = VarkaIntervalCompiler.dayTimeProductBounds(n);
      String guard = n == 1 ? "true"
          : "(and (<= " + lit(b[0]) + " x) (<= x " + lit(b[1]) + "))";
      String scaled = n == 1 ? "x" : "(jlong.mul x " + lit(n) + ")";
      String spec = "(dt.half.up (* x " + lit(num) + ") " + lit(den) + ")";
      check(out, "dt " + c[1] + " " + c[0] + ": under the guard of x * " + n + ", HALF_UP of "
          + "the scaled value by " + (f[0] < 0 ? -d : d) + " is Spark's HALF_UP(x * " + num
          + " / " + den + ")", "unsat", List.of("(assert " + guard + ")",
              daySplit(scaled, d, d >> 1, f[0] > 0, day),
              "(assert (not (= dt.h " + spec + ")))"));
    }
    out.append("(pop 1)\n");
  }

  /**
   * The casts {@code decimal_interval.smt2} proves, {@code {unit, p, s}}: the unit in months where
   * it is 1 or 12 and in microseconds elsewhere, from {@code DECIMAL(p, s)}. Each unit has its
   * product, its one division and its day split at the greatest scale; each split is of a type with
   * halves, which its refuted bias needs.
   */
  static final List<long[]> DECIMAL_UNITS = List.of(new long[] {86_400_000_000L, 9, 2},
      new long[] {86_400_000_000L, 18, 2}, new long[] {86_400_000_000L, 10, 10},
      new long[] {86_400_000_000L, 18, 14}, new long[] {86_400_000_000L, 18, 16},
      new long[] {3_600_000_000L, 18, 8}, new long[] {3_600_000_000L, 12, 11},
      new long[] {3_600_000_000L, 18, 16}, new long[] {60_000_000L, 18, 2},
      new long[] {60_000_000L, 14, 9}, new long[] {60_000_000L, 18, 15},
      new long[] {1_000_000L, 18, 2}, new long[] {1_000_000L, 18, 6},
      new long[] {1_000_000L, 15, 9}, new long[] {1_000_000L, 18, 14}, new long[] {12, 18, 0},
      new long[] {12, 9, 4}, new long[] {12, 18, 5}, new long[] {12, 18, 8},
      new long[] {1, 18, 0}, new long[] {1, 9, 4}, new long[] {1, 18, 5}, new long[] {1, 18, 8});

  /**
   * {@code decimal_interval.smt2}: the casts of a decimal to an interval,
   * {@code VarkaDecimalCastCompiler.toInterval} (VARKA-103 2.7).
   */
  static String decimalInterval() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The casts of a DECIMAL(p, s) to an interval (VARKA-103 2.7). Spark's answer is HALF_UP of
        ; v * unit / 10^s, v the unscaled value, and it raises past the int for months and past
        ; the long for microseconds. With a / b the unit over 10^s less the zeros they share, the
        ; kernel guards v to the values Spark does not raise on, and then computes
        ;
        ;   b = 1:                             v * a
        ;   |v| * a + b / 2 < 2^52:            ConstDivide(v * a +- b / 2, b)
        ;   b <= 10^8, a divisor of a day D:   the day split, wrapping, with the product inside it:
        ;     qF = floorDiv(v, D), rF = v - qF * D
        ;     y  = rF * a + (v >> 63) + b / 2           in [0, 2^52)
        ;     q  = qF * (D / b * a) + y / b
        """);
    out.append(rendered("ALL"));
    out.append("""

        (declare-const v Int)
        (define-fun half.up ((n Int) (d Int)) Int
          (let ((m (div (+ (* 2 (abs n)) d) (* 2 d)))) (ite (>= n 0) m (- m))))
        """);
    long day = DateTimeConstants.MICROS_PER_DAY;
    for (long[] c : DECIMAL_UNITS) {
      boolean months = c[0] <= 12;
      var ratio = VarkaIntervalCompiler.UnitRatio.of(c[0], months, (int) c[1], (int) c[2]);
      long a = ratio.a();
      long b = ratio.b();
      long h = b >> 1;
      String what = "DECIMAL(" + c[1] + ", " + c[2] + ") by " + c[0] + ": ";
      String spec = "(half.up (* v " + c[0] + ") " + Decimal.POW_10()[(int) c[2]] + ")";
      String guard = "(and (<= " + lit(ratio.least()) + " v) (<= v " + ratio.greatest() + "))";
      out.append("\n(push 1)\n(assert (<= (abs v) " + (Decimal.POW_10()[(int) c[1]] - 1)
          + "))\n");
      check(out, what + "the guard admits v exactly where the interval is in the target", "unsat",
          List.of("(assert (not (= " + guard + " (and (<= " + lit(months ? Integer.MIN_VALUE
              : Long.MIN_VALUE) + " " + spec + ") (<= " + spec + " "
              + (months ? Integer.MAX_VALUE : Long.MAX_VALUE) + ")))))"));
      out.append("(assert " + guard + ")\n");
      if (b == 1) {
        check(out, what + "the product is Spark's", "unsat",
            List.of("(assert (not (= (* v " + a + ") " + spec + ")))"));
      } else if (ratio.oneDivision()) {
        String moved = "(ite (< v 0) (- (* v " + a + ") " + h + ") (+ (* v " + a + ") " + h + "))";
        check(out, what + "the moved product is inside the division's bound", "unsat",
            List.of("(assert (not (< (abs " + moved + ") 4503599627370496)))"));
        check(out, what + "one division is HALF_UP", "unsat",
            List.of("(assert (not (= (trunc.div " + moved + " " + b + ") " + spec + ")))"));
        check(out, what + "without the half it is not", "sat",
            List.of("(assert (not (= (trunc.div (* v " + a + ") " + b + ") " + spec + ")))"));
      } else {
        out.append("(define-fun qF () Int (jlong.floorDiv v " + day + "))\n");
        out.append("(define-fun y ((bias Int)) Int (jlong.add (jlong.mul (jlong.sub v "
            + "(jlong.mul qF " + day + ")) " + a + ") bias))\n");
        out.append("(define-fun q ((bias Int)) Int (jlong.add (jlong.mul qF " + day / b * a
            + ") (jlong.div (y bias) " + b + ")))\n");
        String bias = "(jlong.add (jlong.shr v 63) " + h + ")";
        check(out, what + "the day split's dividend is in [0, 2^52)", "unsat", List.of(
            "(assert (not (and (<= 0 (y " + bias + ")) (< (y " + bias + ") 4503599627370496))))"));
        check(out, what + "the day split is HALF_UP", "unsat",
            List.of("(assert (not (= (q " + bias + ") " + spec + ")))"));
        check(out, what + "with half of b for a negative v too it is not", "sat",
            List.of("(assert (not (= (q " + h + ") " + spec + ")))"));
      }
      out.append("(pop 1)\n");
    }
    return out.toString();
  }

  /**
   * The definitions of {@code halfUpDivLong}'s steps over the long term {@code y}, divisor
   * magnitude {@code m} and bias {@code h} (less one for a negative {@code y} and an even
   * {@code m}), negated unless {@code positive}.
   */
  private static String daySplit(String y, long m, long h, boolean positive, long day) {
    // The compiler's bias as it builds it: h alone for an odd m, (y >> 63) + h for an even one.
    String bias = (m & 1) == 1 ? lit(h) : "(jlong.add (jlong.shr " + y + " 63) " + lit(h) + ")";
    return daySplit(y, m, bias, positive, day);
  }

  /** The bias a negative {@code y} takes beside {@code h}: {@code h - 1} for an even {@code m}. */
  private static long negativeBias(long m, long h) {
    return (m & 1) == 1 ? h : h - 1;
  }

  /**
   * {@link #daySplit} with a negative {@code y}'s bias given as {@code negative}, stated as a
   * choice on the sign: the refuted alternatives and the planted fault.
   */
  private static String daySplit(String y, long m, long h, long negative, boolean positive,
      long day) {
    return daySplit(y, m, "(ite (< " + y + " 0) " + lit(negative) + " " + lit(h) + ")", positive,
        day);
  }

  /** {@link #daySplit} with the bias term given whole. */
  private static String daySplit(String y, long m, String bias, boolean positive, long day) {
    String part = Long.bitCount(m) == 1 ? "(jlong.shr dt.y " + Long.numberOfTrailingZeros(m)
        + ")" : "(jlong.div dt.y " + m + ")";
    String q = m == day ? "(jlong.add dt.qF " + part + ")"
        : "(jlong.add (jlong.mul dt.qF " + day / m + ") " + part + ")";
    return "(define-fun dt.qF () Int (jlong.floorDiv " + y + " " + day + "))\n"
        + "(define-fun dt.rF () Int (jlong.sub " + y + " (jlong.mul dt.qF " + day + ")))\n"
        + "(define-fun dt.y () Int (jlong.add dt.rF " + bias + "))\n"
        + "(define-fun dt.h () Int " + (positive ? q : "(jlong.neg " + q + ")") + ")";
  }

  /**
   * The checks of one factor's guard at a lane: {@code lane} the prelude's prefix,
   * {@code [least, greatest]} its range, {@code low} the factor's bits the wrapping multiply
   * takes.
   */
  private static void productGuard(StringBuilder out, String lane, long least, long greatest,
      long k, String low, long[] b) {
    long lo = b[0];
    long hi = b[1];
    String guard = "(and (<= " + lit(lo) + " x) (<= x " + lit(hi) + "))";
    String product = "(* x " + lit(k) + ")";
    String in = "(" + lane + ".in " + product + ")";
    check(out, lane + " k = " + k + ": the guard [" + lo + ", " + hi + "] admits x exactly "
        + "where x * k is in the lane", "unsat",
        List.of("(assert (not (= " + guard + " " + in + ")))"));
    check(out, lane + " k = " + k + ": under the guard the wrapping product is the true one",
        "unsat", List.of("(assert " + guard + ")",
            "(assert (not (= (" + lane + ".mul x " + low + ") " + product + ")))"));
    if (lo > least) {
      check(out, lane + " k = " + k + ": with the lower bound one lower it admits an overflow",
          "sat", List.of("(assert (and (<= " + lit(lo - 1) + " x) (<= x " + lit(hi) + ")))",
              "(assert (not " + in + "))"));
    }
    if (hi < greatest) {
      check(out, lane + " k = " + k + ": with the upper bound one higher it admits an overflow",
          "sat", List.of("(assert (and (<= " + lit(lo) + " x) (<= x " + lit(hi + 1) + ")))",
              "(assert (not " + in + "))"));
    }
    // Long.MIN_VALUE only at the long lane: at the int lane its product stays in the lane only
    // at x = 0, which the symmetric bound +-0 admits.
    if (k == 2 || k == -2 || k == Integer.MIN_VALUE
        || (k == 1L << 31 && least == Integer.MIN_VALUE)
        || (k == Long.MIN_VALUE && least == Long.MIN_VALUE)) {
      long m = greatest / Math.abs(k);
      check(out, lane + " k = " + k + ": the symmetric bound +-" + m + " refuses a product "
          + "inside the lane", "sat",
          List.of("(assert (not (and (<= " + lit(-m) + " x) (<= x " + lit(m) + "))))",
              "(assert " + in + ")"));
    }
  }

  /** Fails the rendering unless {@code Math.multiplyExact} admits {@code [lo, hi]} exactly. */
  private static void pinProduct(long k, long lo, long hi) {
    Math.multiplyExact(lo, k);
    Math.multiplyExact(hi, k);
    if (lo > Long.MIN_VALUE) {
      requireRaises(lo - 1, k, lo, hi);
    }
    if (hi < Long.MAX_VALUE) {
      requireRaises(hi + 1, k, lo, hi);
    }
  }

  /** {@link #pinProduct} for the month count: Spark's int product, or its long one narrowed. */
  private static void pinYearMonthProduct(long k, long lo, long hi) {
    for (long x : new long[] {lo - 1, lo, hi, hi + 1}) {
      boolean inside = lo <= x && x <= hi;
      if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE) {
        continue;
      }
      boolean raises;
      try {
        Math.toIntExact(Math.multiplyExact(x, k));
        raises = false;
      } catch (ArithmeticException e) {
        raises = true;
      }
      if (raises == inside) {
        throw new IllegalStateException("ym * " + k + " at " + x + (raises ? " raises inside"
            : " does not raise outside") + " the guard [" + lo + ", " + hi + "]");
      }
    }
  }

  private static void requireRaises(long x, long k, long lo, long hi) {
    try {
      Math.multiplyExact(x, k);
    } catch (ArithmeticException expected) {
      return;
    }
    throw new IllegalStateException("multiplyExact(" + x + ", " + k + ") does not raise, "
        + "outside the guard [" + lo + ", " + hi + "]");
  }

  // -----------------------------------------------------------------------------------------
  // The prelude against the JVM.
  // -----------------------------------------------------------------------------------------

  private static final int[] INTS =
      {Integer.MIN_VALUE, Integer.MIN_VALUE + 1, -7, -1, 0, 1, 7, Integer.MAX_VALUE};

  private static final int[] INT_DIVISORS_CHECKED =
      {Integer.MIN_VALUE, Integer.MIN_VALUE + 1, -7, -1, 1, 7, Integer.MAX_VALUE};

  private static final long[] LONGS = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -(1L << 32), -7, -1, 0,
      1, 7, 1L << 32, Long.MAX_VALUE};

  private static final long[] LONG_DIVISORS_CHECKED = {Long.MIN_VALUE, Long.MIN_VALUE + 1,
      -(1L << 32), -7, -1, 1, 7, 1L << 32, Long.MAX_VALUE};

  /** Shift counts: in range, at and past the mask, and negative, whose low bits are all set. */
  private static final int[] COUNTS = {-1, 0, 1, 31, 32, 33, 63, 64};

  private static final long[] LONG_COUNTS = {-1, 0, 1, 31, 32, 33, 63, 64};

  /**
   * {@code java_check.smt2}: each of the prelude's definitions gives what the JVM gives, over
   * boundary operands - each type's extremes and the values next to them, small values of both
   * signs, and shift counts whose masked-off bits are set. The expected values are computed here,
   * by Java's own operators, while rendering. One check per operator, which names it when it
   * fails.
   */
  static String javaCheck() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The prelude, java.smt2, against the JVM: for each operator it defines, a check that its
        ; definition gives what Java gives over boundary operands - each type's extremes and the
        ; values next to them, small values of both signs, and shift counts whose masked-off bits
        ; are set. The expected values were computed by Java's own operators while rendering, so a
        ; definition with the right name and the wrong meaning fails here before a proof can rest
        ; on it. Each check is unsat when every equation in it holds.
        """);
    out.append(RENDERED);
    range(out, "jint.in", "int", Integer.MIN_VALUE, Integer.MAX_VALUE);
    range(out, "jlong.in", "long", Long.MIN_VALUE, Long.MAX_VALUE);
    ints(out, "jint.add", "int +", INTS, (a, b) -> a + b);
    ints(out, "jint.sub", "int -", INTS, (a, b) -> a - b);
    ints(out, "jint.mul", "int *", INTS, (a, b) -> a * b);
    ints(out, "jint.div", "int /", INT_DIVISORS_CHECKED, (a, b) -> a / b);
    ints(out, "jint.rem", "int %", INT_DIVISORS_CHECKED, (a, b) -> a % b);
    ints(out, "jint.floorDiv", "Math.floorDiv on ints", INT_DIVISORS_CHECKED, Math::floorDiv);
    ints(out, "jint.floorMod", "Math.floorMod on ints", INT_DIVISORS_CHECKED, Math::floorMod);
    ints(out, "jint.shl", "int <<, its count masked", COUNTS, (a, s) -> a << s);
    ints(out, "jint.shr", "int >>, its count masked", COUNTS, (a, s) -> a >> s);
    ints(out, "jint.ushr", "int >>>, its count masked", COUNTS, (a, s) -> a >>> s);
    var intUnary = new ArrayList<String>();
    for (int a : INTS) {
      intUnary.add(eq("jint.neg", lit(a), lit(-a)));
      intUnary.add(eq("jint.not", lit(a), lit(~a)));
      intUnary.add(eq("i2l", lit(a), lit((long) a)));
    }
    equations(out, "jint.neg, jint.not and i2l are Java's int -, int ~ and (long)", intUnary);
    var intMask = new ArrayList<String>();
    for (int a : INTS) {
      for (int k : new int[] {3, 6, 15, 16}) {
        intMask.add(eq("jint.and.low", lit(a) + " " + (1 << k), lit(a & ((1 << k) - 1))));
      }
    }
    equations(out, "jint.and.low is Java's int & with a low mask, at both signs", intMask);
    longs(out, "jlong.add", "long +", LONGS, (a, b) -> a + b);
    longs(out, "jlong.sub", "long -", LONGS, (a, b) -> a - b);
    longs(out, "jlong.mul", "long *", LONGS, (a, b) -> a * b);
    longs(out, "jlong.div", "long /", LONG_DIVISORS_CHECKED, (a, b) -> a / b);
    longs(out, "jlong.rem", "long %", LONG_DIVISORS_CHECKED, (a, b) -> a % b);
    longs(out, "jlong.floorDiv", "Math.floorDiv on longs", LONG_DIVISORS_CHECKED, Math::floorDiv);
    longs(out, "jlong.floorMod", "Math.floorMod on longs", LONG_DIVISORS_CHECKED, Math::floorMod);
    longs(out, "jlong.shl", "long <<, its count masked", LONG_COUNTS, (a, s) -> a << s);
    longs(out, "jlong.shr", "long >>, its count masked", LONG_COUNTS, (a, s) -> a >> s);
    longs(out, "jlong.ushr", "long >>>, its count masked", LONG_COUNTS, (a, s) -> a >>> s);
    var longUnary = new ArrayList<String>();
    for (long a : LONGS) {
      longUnary.add(eq("jlong.neg", lit(a), lit(-a)));
      longUnary.add(eq("jlong.not", lit(a), lit(~a)));
    }
    for (long a : new long[] {Long.MIN_VALUE, -(1L << 32) - 5, -(1L << 31) - 1, -(1L << 31), -1,
        0, (1L << 31) - 1, 1L << 31, (1L << 32) + 5, Long.MAX_VALUE}) {
      longUnary.add(eq("l2i", lit(a), lit((int) a)));
    }
    equations(out, "jlong.neg, jlong.not and l2i are Java's long -, long ~ and (int)", longUnary);
    doubles(out);
    // VARKA-506: the unsigned compares, and & with a sign word.
    var unsigned = new ArrayList<String>();
    for (long a : LONGS) {
      for (long b : LONGS) {
        int c = Long.compareUnsigned(a, b);
        String args = lit(a) + " " + lit(b);
        for (String[] op : new String[][] {{"jlong.ult", c < 0 ? "true" : "false"},
            {"jlong.ule", c <= 0 ? "true" : "false"}, {"jlong.ugt", c > 0 ? "true" : "false"},
            {"jlong.uge", c >= 0 ? "true" : "false"}}) {
          unsigned.add(eq(op[0], args, op[1]));
        }
      }
    }
    equations(out, "jlong.ult, jlong.ule, jlong.ugt and jlong.uge are Long.compareUnsigned's "
        + "order", unsigned);
    var sign = new ArrayList<String>();
    for (long m : new long[] {0, -1}) {
      for (long y : LONGS) {
        sign.add(eq("jlong.and.sign", lit(m) + " " + lit(y), lit(m & y)));
      }
    }
    equations(out, "jlong.and.sign is Java's & with a sign word, 0 or -1", sign);
    return out.toString();
  }

  /**
   * The doubles (VARKA-241): {@code jdouble.rne} against Java's {@code (double)} of a long and
   * {@code /} of two exact doubles, and against the sum the magic form rounds at its ties; then
   * {@code jdouble.d2l.mag}, the bit layout, and the two bitwise operations the magic form uses.
   * Each rounding is checked both ways: the double Java computed satisfies the definition, and its
   * two neighbours in the same binade do not, so the definition pins one double rather than
   * admitting several.
   */
  private static void doubles(StringBuilder out) {
    var l2d = new ArrayList<String>();
    // 2^54 - 2 is a double, the last of its binade, and 2^54 - 1 is the tie between it and 2^54:
    // the two points where the bottom of 2^54's binade decides.
    for (long v : new long[] {1, 7, P52 - 1, P52, P52 + 1, P53 - 1, P53, P53 + 1, P53 + 2,
        P53 + 3, P53 + 5, 2 * P53 - 2, 2 * P53 - 1, 2 * P53 + 2, 2 * P53 + 6, 2 * P53 + 7,
        3 * P53 + 1, Long.MAX_VALUE}) {
      rounded(l2d, BigInteger.valueOf(v), BigInteger.ONE, (double) v);
    }
    equations(out, "jdouble.rne is Java's (double) of a long, ties included", l2d);
    var div = new ArrayList<String>();
    for (long b : new long[] {3, 49, 60, 1000, 1_000_000, 1_000_000_000, 60_000_000_000L,
        3_600_000_000_000L, 146097}) {
      for (long a : new long[] {1, 2, 7, b - 1, b + 1, 12_345_678_901L, P52 - 1, P52, P52 + 1,
          P53 - 1, P53}) {
        rounded(div, BigInteger.valueOf(a), BigInteger.valueOf(b), (double) a / (double) b);
      }
    }
    equations(out, "jdouble.rne is Java's / of two exact doubles", div);
    // The calendar's reciprocal form (VARKA-242): an int dividend times the double nearest 1 / d.
    var mul = new ArrayList<String>();
    for (long d : new long[] {3, 7, 12, 100, 365, 1461, 146097}) {
      double r = 1.0 / d;
      long raw = Double.doubleToRawLongBits(r);
      BigInteger mr = BigInteger.valueOf((raw & VarkaDivisionLowering.MANTISSA_52) | P52);
      BigInteger den = BigInteger.ONE.shiftLeft(52 - Math.getExponent(r));
      for (long v : new long[] {1, d - 1, d, d + 1, 3 * d, 584399, 20161385}) {
        rounded(mul, BigInteger.valueOf(v).multiply(mr), den, (double) v * r);
      }
    }
    equations(out, "jdouble.rne is Java's * of an int and the double nearest 1 / d", mul);
    // The magic form's q + 2^52 at a quotient ending in a half: the sum is a tie, and Java rounds
    // it to the even neighbour. As a rational, (2n + 1 + 2^53) / 2.
    var ties = new ArrayList<String>();
    for (long n : new long[] {0, 1, 2, 3, 1_000_000, (1L << 51) - 1}) {
      double sum = (n + 0.5) + 4503599627370496.0;
      rounded(ties, BigInteger.valueOf(2 * n + 1 + P53), BigInteger.TWO, sum);
    }
    equations(out, "jdouble.rne is Java's + at a tie, to the even neighbour", ties);
    var d2l = new ArrayList<String>();
    for (double q : new double[] {0.25, 0.5, 1.0, 1.5, 2.5, 7.999999999999999, 12345.678,
        4503599627370495.5, 4503599627370496.0, 9007199254740991.0, 9.2e18}) {
      long bits = Double.doubleToRawLongBits(q);
      int e = Math.getExponent(q) - 52;
      long mant = (bits & VarkaDivisionLowering.MANTISSA_52) | P52;
      String[] sc = scale(e);
      d2l.add("(jdouble.d2l.mag " + (long) q + " " + mant + " " + sc[0] + " " + sc[1] + ")");
      for (long wrong : new long[] {(long) q - 1, (long) q + 1}) {
        d2l.add("(not (jdouble.d2l.mag " + wrong + " " + mant + " " + sc[0] + " " + sc[1] + "))");
      }
    }
    equations(out, "jdouble.d2l.mag is Java's (long) of a double, toward zero", d2l);
    var bits = new ArrayList<String>();
    for (double q : new double[] {Double.MIN_NORMAL, 0.1, 1.0, 1.5, 4503599627370496.0,
        4503599627370497.0, 9007199254740991.0, 1e300}) {
      long raw = Double.doubleToRawLongBits(q);
      int e = Math.getExponent(q) - 52;
      long mant = (raw & VarkaDivisionLowering.MANTISSA_52) | P52;
      bits.add("(= (jdouble.bits " + mant + " " + lit(e) + ") " + raw + ")");
      bits.add("(= (jdouble.fromBits.M " + raw + ") " + mant + ")");
      bits.add("(= (jdouble.fromBits.E " + raw + ") " + lit(e) + ")");
    }
    equations(out, "jdouble.bits and jdouble.fromBits are Double.doubleToRawLongBits and "
        + "longBitsToDouble", bits);
    var bitwise = new ArrayList<String>();
    for (long x : LONGS) {
      bitwise.add("(= (jlong.and.low " + lit(x) + " " + P52 + ") "
          + lit(x & VarkaDivisionLowering.MANTISSA_52) + ")");
    }
    for (long a : new long[] {0, 1, 12_345_678_901L, P52 - 1}) {
      bitwise.add("(= (jlong.or.disjoint " + a + " " + VarkaDivisionLowering.TWO_52_BITS + ") "
          + (a | VarkaDivisionLowering.TWO_52_BITS) + ")");
    }
    equations(out, "jlong.and.low and jlong.or.disjoint are Java's & and |, where the magic form "
        + "uses them", bitwise);
  }

  /**
   * That {@code jdouble.rne} takes {@code a / b} to {@code q}, which Java computed, and to neither
   * neighbour of {@code q}: the next double up and the next down, each written in its own binade,
   * so a neighbour across a binade's edge is refused as well as one inside it.
   */
  private static void rounded(List<String> eqs, BigInteger a, BigInteger b, double q) {
    eqs.add(rne(a, b, q));
    eqs.add("(not " + rne(a, b, Math.nextUp(q)) + ")");
    eqs.add("(not " + rne(a, b, Math.nextDown(q)) + ")");
  }

  /** {@code (jdouble.rne a b M sn sd)} with the positive normal {@code q} as M and its binade. */
  private static String rne(BigInteger a, BigInteger b, double q) {
    long raw = Double.doubleToRawLongBits(q);
    long mant = (raw & VarkaDivisionLowering.MANTISSA_52) | P52;
    String[] sc = scale(Math.getExponent(q) - 52);
    return "(jdouble.rne " + a + " " + b + " " + mant + " " + sc[0] + " " + sc[1] + ")";
  }

  private static void range(StringBuilder out, String in, String type, long min, long max) {
    BigInteger below = BigInteger.valueOf(min).subtract(BigInteger.ONE);
    BigInteger above = BigInteger.valueOf(max).add(BigInteger.ONE);
    var eqs = List.of("(" + in + " " + lit(min) + ")", "(" + in + " " + lit(max) + ")",
        "(not (" + in + " " + lit(below) + "))", "(not (" + in + " " + lit(above) + "))");
    equations(out, in + " holds at the " + type + " range's ends and not one past them", eqs);
  }

  private static void ints(StringBuilder out, String name, String java, int[] rights,
      IntBinaryOperator op) {
    var eqs = new ArrayList<String>();
    for (int a : INTS) {
      for (int b : rights) {
        eqs.add(eq(name, lit(a) + " " + lit(b), lit(op.applyAsInt(a, b))));
      }
    }
    equations(out, name + " is Java's " + java, eqs);
  }

  private static void longs(StringBuilder out, String name, String java, long[] rights,
      LongBinaryOperator op) {
    var eqs = new ArrayList<String>();
    for (long a : LONGS) {
      for (long b : rights) {
        eqs.add(eq(name, lit(a) + " " + lit(b), lit(op.applyAsLong(a, b))));
      }
    }
    equations(out, name + " is Java's " + java, eqs);
  }

  private static String eq(String name, String args, String expected) {
    return "(= (" + name + " " + args + ") " + expected + ")";
  }

  /** One check that every equation holds: unsat for the negation of their conjunction. */
  private static void equations(StringBuilder out, String what, List<String> eqs) {
    var lines = new ArrayList<String>();
    lines.add("(assert (not (and");
    for (String e : eqs) {
      lines.add("  " + e);
    }
    lines.add(")))");
    check(out, what + ", on " + eqs.size() + " operand sets", "unsat", lines);
  }

  // -----------------------------------------------------------------------------------------
  // The narrow lanes' arithmetic (VARKA-330).
  // -----------------------------------------------------------------------------------------

  /** The two lanes a narrow value is stored in, whose wrap and checks this section states. */
  private static final List<Lane> NARROW_LANES = List.of(Lane.BYTE, Lane.SHORT);

  /**
   * {@code narrow_wrap.smt2}: the emitter's reduction of an int-lane value to a narrow lane, a
   * shift left by the lane's spare bits and an arithmetic shift right by the same count
   * ({@code VarkaVectorWalk.emitWrapToNarrow}), is Spark's wrap - sign extension of the int's
   * low {@code w} bits - for every int. And adding, subtracting or multiplying two widened
   * operands and then reducing is computing the operation at the narrow width, which is what
   * lets the widened arm leave an interior result unreduced. The shift is read off the lane as
   * the emitter derives it.
   */
  static String narrowWrap() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The narrow lanes' wrap (VARKA-330). A byte or short result is signExtend(r mod 2^w) of
        ; the exact result r, which is what Spark's ByteExactNumeric and ShortExactNumeric
        ; answer (VARKA-329.md 4.1). The widened arm computes at the int lane and reduces here
        ; where a consumer that is not a ring operation reads the value:
        ;
        ;   wrap(x) = (x << s) >>a s,   s = 32 - w        VarkaVectorWalk.emitWrapToNarrow
        ;
        ; w is the lane's width, 8 or 16, and s is read from the lane here. The first claim is
        ; that the pair is the sign extension of the low w bits for every int; the next three
        ; that the ring operations commute with it, so reducing once at the end of a chain of
        ; adds, subtracts and multiplies agrees with reducing at every node. Beside them, that
        ; the domain admits the lane's two ends, and the neighbours: the logical shift and the
        ; shift one less are not the wrap.
        ;
        ; The logic is ALL because the file reasons over bit-vectors.
        """);
    out.append(rendered("ALL"));
    for (Lane lane : NARROW_LANES) {
      int w = lane.bits;
      String kind = lane.laneType.name().toLowerCase(Locale.ROOT);
      String wide = "(declare-const x (_ BitVec 32))";
      String a = "(declare-const a (_ BitVec " + w + "))";
      String b = "(declare-const b (_ BitVec " + w + "))";
      check(out, "narrow_wrap: the shift pair is sign extension of the low " + w
          + " bits for every int", "unsat", List.of(wide,
          "(assert (not (= " + shiftPair("x", lane) + " " + narrowWrap("x", lane) + ")))"));
      for (String op : List.of("bvadd", "bvsub", "bvmul")) {
        String name = op.substring(2).toLowerCase(Locale.ROOT);
        String at32 = "(" + op + " ((_ sign_extend " + (32 - w) + ") a) ((_ sign_extend "
            + (32 - w) + ") b))";
        check(out, "narrow_wrap: the int lane's " + name + ", reduced, is the " + kind + "'s "
            + name, "unsat", List.of(a, b,
            "(assert (not (= " + shiftPair(at32, lane) + " "
                + narrowWrap("(" + op + " a b)", lane) + ")))"));
      }
      String min = bvLiteral(lane.mostNegative(), w);
      String max = bvLiteral(lane.mostPositive(), w);
      check(out, "narrow_wrap: the domain admits both ends of the " + kind
          + ", whose sum wraps to -1", "sat", List.of(a, b,
          "(assert (= a " + min + "))", "(assert (= b " + max + "))",
          "(assert (= (bvadd a b) " + bvLiteral(-1, w) + "))"));
      String s = bvLiteral(32 - w, 32);
      check(out, "narrow_wrap: with the logical shift it is not", "sat", List.of(wide,
          "(assert (not (= (bvlshr (bvshl x " + s + ") " + s + ") " + narrowWrap("x", lane)
              + ")))"));
      check(out, "narrow_wrap: with the shift one less it is not", "sat", List.of(wide,
          "(assert (not (= " + shiftPair("x", lane, 32 - w - 1) + " " + narrowWrap("x", lane)
              + ")))"));
      check(out, "narrow_wrap: with the shift one more it is not", "sat", List.of(wide,
          "(assert (not (= " + shiftPair("x", lane, 32 - w + 1) + " " + narrowWrap("x", lane)
              + ")))"));
    }
    return out.toString();
  }

  /**
   * {@code narrow_overflow.smt2}: the native arm's checked add and subtract, whose mask is
   * {@code add != sadd} ({@code sub != ssub}) on the narrow lane, holds at exactly the lanes
   * where the exact result leaves the type's range. The exact result is formed one bit wider,
   * where the sum of two narrow values cannot wind. Each operator's saturating form is the
   * Vector API's {@code SADD}/{@code SSUB}, modelled by its own overflow predicate; the claim
   * is the comparison of the wrapping and saturating results against the exact one, not the
   * modellings against each other. Beside them the domain's ends, and the neighbours: the
   * result's sign alone is not the test, nor is the other operator's saturating form.
   */
  static String narrowOverflow() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The checked narrow add and subtract on the native arm (VARKA-330, VARKA-329.md 4.3).
        ; The lanes are the narrow ones, so the wrapping operator is the lane's own add or
        ; subtract, and the mask is one more lanewise - the saturating form - and a compare:
        ;
        ;   overflow(a, b) = bvadd(a, b) != sadd(a, b)          subtract with ssub
        ;
        ; The claims: that mask is set at exactly the lanes where the exact result leaves
        ; [-2^(w-1), 2^(w-1) - 1]. The exact result is formed in a lane one bit wider, where
        ; the sum of two w-bit values cannot wrap, so "outside the range" there is a comparison
        ; and not another way of stating the overflow. The saturating forms are SMT-LIB's
        ; signed-overflow predicate and the saturated constant, which is what the Vector API's
        ; SADD and SSUB compute. Beside the claims, the domain's ends, and the neighbours: the
        ; result's sign alone is not the mask, and the other operator's saturating form is not
        ; the mask either.
        ;
        ; The logic is ALL because the file reasons over bit-vectors.
        """);
    out.append(rendered("ALL"));
    for (Lane lane : NARROW_LANES) {
      int w = lane.bits;
      String kind = lane.laneType.name().toLowerCase(Locale.ROOT);
      List<String> decl = List.of("(declare-const a (_ BitVec " + w + "))",
          "(declare-const b (_ BitVec " + w + "))");
      String min = bvLiteral(lane.mostNegative(), w);
      String max = bvLiteral(lane.mostPositive(), w);
      String zero = bvLiteral(0, w);
      String exactSum = "(bvadd " + signExtendWider("a", w) + " " + signExtendWider("b", w) + ")";
      String exactDiff = "(bvsub " + signExtendWider("a", w) + " " + signExtendWider("b", w) + ")";
      String outsideSum = "(or (bvslt " + exactSum + " " + bvLiteral(lane.mostNegative(), w + 1)
          + ") (bvsgt " + exactSum + " " + bvLiteral(lane.mostPositive(), w + 1) + "))";
      String outsideDiff = "(or (bvslt " + exactDiff + " " + bvLiteral(lane.mostNegative(), w + 1)
          + ") (bvsgt " + exactDiff + " " + bvLiteral(lane.mostPositive(), w + 1) + "))";
      String sadd = "(ite (bvsaddo a b) (ite (bvslt a " + zero + ") " + min + " " + max
          + ") (bvadd a b))";
      String ssub = "(ite (bvssubo a b) (ite (bvslt a " + zero + ") " + min + " " + max
          + ") (bvsub a b))";
      check(out, "narrow_overflow: the " + kind + " sum's mask is the exact sum leaving the range",
          "unsat", append(decl, "(assert (not (= (not (= (bvadd a b) " + sadd + ")) "
              + outsideSum + ")))"));
      check(out, "narrow_overflow: the " + kind
          + " difference's mask is the exact one leaving the range", "unsat",
          append(decl, "(assert (not (= (not (= (bvsub a b) " + ssub + ")) " + outsideDiff
              + ")))"));
      check(out, "narrow_overflow: the domain admits the top of the " + kind + " range, where "
          + "nothing overflows", "sat", append(decl, List.of("(assert (= a " + max + "))",
              "(assert (= b " + zero + "))",
              "(assert (= (bvadd a b) " + sadd + "))")));
      check(out, "narrow_overflow: one past the top is outside the range, and the " + kind
          + "'s add and sadd differ", "sat", append(decl, List.of("(assert (= a " + max + "))",
              "(assert (= b " + bvLiteral(1, w) + "))",
              "(assert (not (= (bvadd a b) " + sadd + ")))",
              "(assert (= " + exactSum + " " + bvLiteral(lane.mostPositive() + 1, w + 1) + "))")));
      check(out, "narrow_overflow: one past the bottom of the " + kind + " range is outside it, "
          + "and subtract differs", "sat", append(decl, List.of(
              "(assert (= a " + min + "))", "(assert (= b " + bvLiteral(1, w) + "))",
              "(assert (not (= (bvsub a b) " + ssub + ")))")));
      check(out, "narrow_overflow: the result's sign alone is not the sum's mask", "sat",
          append(decl, List.of("(assert (not " + outsideSum + "))",
              "(assert (bvslt (bvadd a b) " + zero + "))")));
      check(out, "narrow_overflow: the other operator's saturating form is not the sum's mask",
          "sat", append(decl, List.of("(assert (not " + outsideSum + "))",
              "(assert (not (= (bvadd a b) " + ssub + ")))")));
    }
    return out.toString();
  }

  // -----------------------------------------------------------------------------------------
  // The integral casts from a 64-bit source (VARKA-332).
  // -----------------------------------------------------------------------------------------

  /** The targets a {@code BIGINT} narrows to, whose wrap and guard {@code casts.smt2} states. */
  private static final List<VarkaVectorIR.LaneType> CAST_TARGETS = List.of(
      VarkaVectorIR.LaneType.BYTE, VarkaVectorIR.LaneType.SHORT, VarkaVectorIR.LaneType.INT);

  /** The day-time units a bigint casts to, whose guards {@code casts.smt2} states. */
  private static final List<Map.Entry<String, Long>> DAY_TIME_UNITS = List.of(
      Map.entry("day", DateTimeConstants.MICROS_PER_DAY),
      Map.entry("hour", DateTimeConstants.MICROS_PER_HOUR),
      Map.entry("minute", DateTimeConstants.MICROS_PER_MINUTE),
      Map.entry("second", DateTimeConstants.MICROS_PER_SECOND));

  /** {@code x} outside {@code [-b, b]}: an interval cast's guard on its bigint operand. */
  private static String outside(long b) {
    return "(or (< x " + lit(-b) + ") (> x " + lit(b) + "))";
  }

  /** {@code v} reduced to the low {@code w} bits and sign-extended, over the integers. */
  private static String wrapTo(String v, int w) {
    long half = 1L << (w - 1);
    return "(- (mod (+ " + v + " " + half + ") " + (2 * half) + ") " + half + ")";
  }

  /**
   * {@code casts.smt2}: the narrowings of a {@code BIGINT} (`VARKA-332.md` 3.3), over the
   * integers as the proofs' README prescribes. Under {@code LEGACY} the kernel converts with
   * {@code L2I} and, for a narrow target, truncates the int with {@code I2B} or {@code I2S} at the
   * store ({@code VarkaBodyEmitter.emitNarrowTypeStore}); the claim is that this is the reduction
   * of the long mod {@code 2^w}, Spark's {@code (byte) (int) x}. Under {@code ANSI} the range
   * guard's two compares against the target's range ({@link VarkaTypes#integralRange}) hold at
   * exactly the longs that differ from their narrowing, which is where Spark's
   * {@code longToByteExact} and its kin raise. The 32-bit sources are exhausted instead, and the
   * int lane's guard is {@code narrow_range.smt2}'s.
   */
  static String casts() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The narrowings of a bigint (VARKA-332). For a target of w bits, 8, 16 or 32:
        ;
        ;   LEGACY  kernel(x) = narrow_w(l2i(x))      L2I, then I2B or I2S at the store
        ;   ANSI    declines where x < min_w || x > max_w     the range guard's two compares
        ;
        ; where narrow_w(v) is the sign extension of v's low w bits, Java's (byte), (short) and
        ; (int) narrowing, and min_w and max_w are the target's range (VarkaTypes.integralRange,
        ; read here). Spark answers (byte) (int) x under LEGACY (Cast.castToByte) and raises
        ; CAST_OVERFLOW under ANSI exactly where x != (byte) x (CastUtils.longToByteExact and its
        ; kin, LongExactNumeric.toInt). The claims, for every long: the kernel's wrap is the
        ; reduction of x mod 2^w, and the guard holds exactly where x differs from it. The sat
        ; checks place both ends of the range inside it and one past each, and the long's ends,
        ; outside; the neighbours move a compare's end by one, which is wrong there.
        ;
        ; The interval casts of a bigint (VARKA-332.md 10.4, VarkaIntervalCastCompiler): Spark
        ; raises CAST_OVERFLOW where toIntExact or multiplyExact overflows
        ; (IntervalUtils.longToYearMonthInterval, longToDayTimeInterval), in every mode. The
        ; kernel guards the operand to [-b, b] and multiplies with wrapping: b is MAX_YEARS
        ; (VarkaIntervalCompiler) for a YEAR end, and Long.MAX_VALUE / unit for a day-time end.
        ; The claims: the guard holds exactly where Spark raises, the wrapped product is exact
        ; inside it, and either bound moved by one is wrong. A MONTH end's guard is the int range,
        ; which the int guard above proves.
        """);
    out.append(RENDERED);
    for (VarkaVectorIR.LaneType target : CAST_TARGETS) {
      VarkaTypes.IntegralRange range = VarkaTypes.integralRange(target);
      int w = Lane.of(target).bits;
      String kind = target.name().toLowerCase(Locale.ROOT);
      String decl = "(declare-const x Int)";
      String in = "(assert (jlong.in x))";
      String kernel = w == Integer.SIZE ? "(l2i x)" : wrapTo("(l2i x)", w);
      String guard = "(or (< x " + lit(range.min()) + ") (> x " + lit(range.max()) + "))";
      check(out, "casts: a bigint narrowed to " + kind + " is its reduction mod 2^" + w,
          "unsat", List.of(decl, in, "(assert (not (= " + kernel + " " + wrapTo("x", w) + ")))"));
      check(out, "casts: the " + kind + " guard holds exactly where the bigint is not its "
          + "narrowing", "unsat", List.of(decl, in,
          "(assert (not (= " + guard + " (not (= x " + wrapTo("x", w) + ")))))"));
      check(out, "casts: both ends of the " + kind + " range are inside the guard", "sat",
          List.of("(declare-const lo Int)", "(declare-const hi Int)",
              "(assert (= lo " + lit(range.min()) + "))", "(assert (= hi " + lit(range.max())
                  + "))",
              "(assert (= lo " + wrapTo("lo", w) + "))", "(assert (= hi " + wrapTo("hi", w)
                  + "))"));
      check(out, "casts: one past each end of the " + kind + " range, and the long's ends, are "
          + "outside it", "sat", List.of("(declare-const a Int)", "(declare-const b Int)",
          "(assert (= a " + lit(range.min() - 1) + "))", "(assert (= b " + lit(range.max() + 1)
              + "))",
          "(assert (not (= a " + wrapTo("a", w) + ")))",
          "(assert (not (= b " + wrapTo("b", w) + ")))",
          "(assert (not (= jlong.MIN " + wrapTo("jlong.MIN", w) + ")))",
          "(assert (not (= jlong.MAX " + wrapTo("jlong.MAX", w) + ")))"));
      check(out, "casts: with the bottom compare one higher the " + kind + " guard is wrong",
          "sat", List.of(decl, in, "(assert (not (= (or (< x " + lit(range.min() + 1)
              + ") (> x " + lit(range.max()) + ")) (not (= x " + wrapTo("x", w) + ")))))"));
      check(out, "casts: with the top compare one lower the " + kind + " guard is wrong",
          "sat", List.of(decl, in, "(assert (not (= (or (< x " + lit(range.min())
              + ") (> x " + lit(range.max() - 1) + ")) (not (= x " + wrapTo("x", w) + ")))))"));
    }
    String decl = "(declare-const x Int)";
    String in = "(assert (jlong.in x))";
    long years = VarkaIntervalCompiler.MAX_YEARS;
    String yearRaise = "(or (not (jint.in x)) (not (jint.in (* 12 x))))";
    check(out, "casts: a bigint's INTERVAL YEAR guard holds exactly where Spark raises", "unsat",
        List.of(decl, in, "(assert (not (= " + outside(years) + " " + yearRaise + ")))"));
    check(out, "casts: inside the guard the wrapped int product by 12 is the exact month count",
        "unsat", List.of(decl, in, "(assert (not " + outside(years) + "))",
            "(assert (not (= (jint.wrap (* 12 (l2i x))) (* 12 x))))"));
    check(out, "casts: with the year bound one higher the guard is wrong", "sat",
        List.of(decl, in, "(assert (not (= " + outside(years + 1) + " " + yearRaise + ")))"));
    check(out, "casts: with the year bound one lower the guard is wrong", "sat",
        List.of(decl, in, "(assert (not (= " + outside(years - 1) + " " + yearRaise + ")))"));
    for (Map.Entry<String, Long> e : DAY_TIME_UNITS) {
      long unit = e.getValue();
      long b = Long.MAX_VALUE / unit;
      String raise = "(not (jlong.in (* x " + unit + ")))";
      check(out, "casts: a bigint's day-time " + e.getKey() + " guard holds exactly where Spark "
          + "raises", "unsat",
          List.of(decl, in, "(assert (not (= " + outside(b) + " " + raise + ")))"));
      check(out, "casts: inside the " + e.getKey() + " guard the wrapped long product is the "
          + "exact one", "unsat", List.of(decl, in, "(assert (not " + outside(b) + "))",
              "(assert (not (= (jlong.wrap (* x " + unit + ")) (* x " + unit + "))))"));
      check(out, "casts: with the " + e.getKey() + " bound one higher the guard is wrong", "sat",
          List.of(decl, in, "(assert (not (= " + outside(b + 1) + " " + raise + ")))"));
      check(out, "casts: with the " + e.getKey() + " bound one lower the guard is wrong", "sat",
          List.of(decl, in, "(assert (not (= " + outside(b - 1) + " " + raise + ")))"));
    }
    return out.toString();
  }

  /**
   * {@code narrow_range.smt2}: the widened arm's checked forms compare the exact int result
   * against the type's range - {@code LT} the minimum and {@code GT} the maximum - and that
   * mask holds at exactly the ints that are not values of the narrow type. The ends are tested
   * inclusive, so the claims cover a mask made non-strict at either end being wrong there. A
   * checked narrow multiply is formed in the int lane on either arm
   * ({@code VarkaVectorIR.holdsCheckedNarrowMultiply}), so these checks are its proof too; the
   * lane width is read from {@link Lane#INT}, the lane the emitter forms it in.
   *
   * <p>A {@code NULL} range guard disposes of the same mask by clearing it from its word,
   * {@code word & ~mask.toLong()}, and the file's last claim is that this keeps a lane valid
   * exactly when it was valid and in range, over {@link #NULL_GUARD_LANES} lanes at once, with
   * the word's bits past them unchanged. Its neighbours clear by the mask itself, and drop the
   * word.
   */
  static String narrowRange() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The checked narrow forms on the widened arm (VARKA-330, VARKA-329.md 4.2). The int
        ; lane's result of two narrow operands is exact, so the node's own check is two compares
        ; against the type's range, whose ends are the lane's (Lane.mostNegative and
        ; mostPositive, read here):
        ;
        ;   outside(r) = r < min || r > max
        ;
        ; The claim: outside(r) holds at exactly the ints that are not values of the narrow
        ; type, which is r differing from the sign extension of its low w bits. The sat checks
        ; place both ends inside and one past each end outside, and the neighbours narrow the
        ; compares to <= and >=, which is wrong at the end each names. A checked narrow multiply
        ; is formed in the int lane on either arm (VarkaVectorIR.holdsCheckedNarrowMultiply), so
        ; these checks cover it too.
        ;
        ; A NULL range guard clears the same mask from its validity word instead of declining
        ; the batch, the word being one bit a lane:
        ;
        ;   word' = word & ~toLong(outside(r))
        ;
        ; The last claims: a lane is valid in word' exactly when it was valid in word and in
        ; range, so an in-range lane stays valid, an out-of-range one becomes null and a null
        ; stays null, and the bits past the lanes are the word's. The neighbours clear by the
        ; mask itself, and drop the word.
        ;
        ; The logic is ALL because the file reasons over bit-vectors.
        """);
    out.append(rendered("ALL"));
    for (Lane lane : NARROW_LANES) {
      int bits = Lane.INT.bits;
      String kind = lane.laneType.name().toLowerCase(Locale.ROOT);
      String decl = "(declare-const r (_ BitVec " + bits + "))";
      String lo = bvLiteral(lane.mostNegative(), bits);
      String hi = bvLiteral(lane.mostPositive(), bits);
      String outside = outside("r", lane.mostNegative(), lane.mostPositive(), bits);
      check(out, "narrow_range: the widened arm's mask is the ints that are not " + kind
          + " values", "unsat", List.of(decl,
          "(assert (not (= " + outside + " (not (= r " + narrowWrap("r", lane) + ")))))"));
      check(out, "narrow_range: the " + kind + " range admits both of its ends", "sat", List.of(
          "(declare-const bottom (_ BitVec " + bits + "))",
          "(declare-const top (_ BitVec " + bits + "))",
          "(assert (= bottom " + lo + "))", "(assert (= top " + hi + "))",
          "(assert (not " + outside("bottom", lane.mostNegative(), lane.mostPositive(), bits)
              + "))",
          "(assert (not " + outside("top", lane.mostNegative(), lane.mostPositive(), bits)
              + "))"));
      check(out, "narrow_range: one past each end of the " + kind + " is outside it", "sat",
          List.of("(declare-const below (_ BitVec " + bits + "))",
              "(declare-const above (_ BitVec " + bits + "))",
              "(assert (= below " + bvLiteral(lane.mostNegative() - 1, bits) + "))",
              "(assert (= above " + bvLiteral(lane.mostPositive() + 1, bits) + "))",
              "(assert " + outside("below", lane.mostNegative(), lane.mostPositive(), bits)
                  + ")",
              "(assert " + outside("above", lane.mostNegative(), lane.mostPositive(), bits)
                  + ")"));
      check(out, "narrow_range: with <= at the bottom the mask is not the " + kind
          + "'s values", "sat", List.of(decl, "(assert (= r " + lo + "))",
          "(assert (not (= (or (bvsle r " + lo + ") (bvsgt r " + hi + ")) " + outside + ")))"));
      check(out, "narrow_range: with >= at the top the mask is not the " + kind + "'s values",
          "sat", List.of(decl, "(assert (= r " + hi + "))",
              "(assert (not (= (or (bvslt r " + lo + ") (bvsge r " + hi + ")) " + outside
                  + ")))"));
    }
    for (Lane lane : NARROW_LANES) {
      String kind = lane.laneType.name().toLowerCase(Locale.ROOT);
      List<String> decl = nullGuardDecl(lane);
      check(out, "narrow_range: a NULL guard keeps a lane valid exactly when it was valid and in "
          + "the " + kind + " range", "unsat", append(decl, "(assert (not "
              + nullGuardClaim(lane, "(bvand word (bvnot mask))") + "))"));
      check(out, "narrow_range: clearing by the mask itself is not the " + kind + " NULL guard",
          "sat", append(decl, "(assert (not " + nullGuardClaim(lane, "(bvand word mask)") + "))"));
      check(out, "narrow_range: the " + kind + " NULL guard without the word revives a null lane",
          "sat", append(decl, "(assert (not " + nullGuardClaim(lane, "(bvnot mask)") + "))"));
    }
    return out.toString();
  }

  /**
   * The lanes {@code narrow_range.smt2}'s {@code NULL} guard claims cover at once: the int lanes
   * of a 512-bit vector, the widest species, whose mask's {@code toLong} fills the low 16 bits
   * of the word. The claim is per lane, so a narrower species is a prefix of it.
   */
  static final int NULL_GUARD_LANES = 16;

  /**
   * One lane value {@code r<i>} a lane, the word, and the mask {@code toLong} makes of the lanes
   * outside {@code lane}'s range: bit {@code i} set where {@code r<i>} is outside, the bits past
   * the lanes zero.
   */
  private static List<String> nullGuardDecl(Lane lane) {
    int bits = Lane.INT.bits;
    var decl = new ArrayList<String>();
    decl.add("(declare-const word (_ BitVec 64))");
    var mask = new StringBuilder();
    for (int i = NULL_GUARD_LANES - 1; i >= 0; i--) {
      decl.add("(declare-const r" + i + " (_ BitVec " + bits + "))");
      mask.append(" (ite ").append(outside("r" + i, lane.mostNegative(), lane.mostPositive(), bits))
          .append(" #b1 #b0)");
    }
    decl.add("(define-fun mask () (_ BitVec 64) ((_ zero_extend " + (64 - NULL_GUARD_LANES)
        + ") (concat" + mask + ")))");
    return decl;
  }

  /**
   * The claim that {@code narrowed} keeps lane {@code i} valid exactly where {@code word} has it
   * valid and {@code r<i>} is inside {@code lane}'s range, and leaves the bits past the lanes as
   * {@code word} has them.
   */
  private static String nullGuardClaim(Lane lane, String narrowed) {
    var claim = new StringBuilder("(and");
    for (int i = 0; i < NULL_GUARD_LANES; i++) {
      String bit = "((_ extract " + i + " " + i + ") ";
      claim.append(" (= (= ").append(bit).append(narrowed).append(") #b1) (and (= ").append(bit)
          .append("word) #b1) (not ")
          .append(outside("r" + i, lane.mostNegative(), lane.mostPositive(), Lane.INT.bits))
          .append(")))");
    }
    claim.append(" (= ((_ extract 63 ").append(NULL_GUARD_LANES).append(") ").append(narrowed)
        .append(") ((_ extract 63 ").append(NULL_GUARD_LANES).append(") word)))");
    return claim.toString();
  }

  /**
   * {@code narrow_deferred.smt2}: under LEGACY an interior ring node of the widened arm keeps
   * its int result unreduced, and the first consumer that is not a ring operation reduces it.
   * The claim is the law that makes the deferral sound - reducing after an add, a subtract or a
   * multiply equals reducing the operands first and then reducing, for every int pair - so a
   * chain of ring operations and a chain that reduces at every node answer the same. The sat
   * checks show the edges are ints the law covers, and that a compare is not in the ring: its
   * result on an unreduced operand differs from its result on the reduced one.
   */
  static String narrowDeferred() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The deferred wrap of the widened arm under LEGACY (VARKA-330, VARKA-329.md 4.2). Only
        ; +, -, *, the bitwise operations and a left shift commute with reduction mod 2^w; every
        ; other consumer - a compare, abs, a greatest, a widening, an IfElse's condition, the
        ; store - reads the reduced value, so the wrap happens there and not at the interior
        ; node:
        ;
        ;   wrap(u op v) = wrap(wrap(u) op wrap(v))        op in { +, -, * }
        ;
        ; for every int u and v: the wrap is a ring homomorphism onto the w-bit values, and the
        ; int lane's own wraparound is a second reduction that does not change the residue.
        ; Induction over a tree of ring nodes follows. The sat checks place the law at the int
        ; lane's ends and show the set is not larger: a compare of an unreduced value differs
        ; from the compare of its reduction, which is why it forces the wrap.
        ;
        ; The logic is ALL because the file reasons over bit-vectors.
        """);
    out.append(rendered("ALL"));
    for (Lane lane : NARROW_LANES) {
      int w = lane.bits;
      String kind = lane.laneType.name().toLowerCase(Locale.ROOT);
      List<String> decl = List.of("(declare-const u (_ BitVec 32))",
          "(declare-const v (_ BitVec 32))");
      for (String op : List.of("bvadd", "bvsub", "bvmul")) {
        String name = op.substring(2).toLowerCase(Locale.ROOT);
        String deferred = "(" + op + " u v)";
        String perNode = "(" + op + " " + narrowWrap("u", lane) + " " + narrowWrap("v", lane)
            + ")";
        check(out, "narrow_deferred: reducing after the int lane's " + name + " is reducing "
            + "the operands first, at " + w + " bits", "unsat", append(decl,
            "(assert (not (= " + narrowWrap(deferred, lane) + " " + narrowWrap(perNode, lane)
                + ")))"));
      }
      String max = bvLiteral(lane.mostPositive(), 32);
      String min = bvLiteral(lane.mostNegative(), 32);
      String intMin = bvLiteral(Integer.MIN_VALUE, 32);
      String intMax = bvLiteral(Integer.MAX_VALUE, 32);
      check(out, "narrow_deferred: the law holds at the int lane's two ends, over " + kind
          + " bounds", "sat", append(decl, List.of("(assert (= u " + intMin + "))",
              "(assert (= v " + intMax + "))",
              "(assert (= " + narrowWrap("(bvmul u v)", lane) + " "
                  + narrowWrap("(bvmul " + narrowWrap("u", lane) + " " + narrowWrap("v", lane)
                      + ")", lane) + "))")));
      check(out, "narrow_deferred: a compare is not in the ring, and an unreduced value "
          + "changes it", "sat", append(decl, List.of("(declare-const c (_ BitVec 32))",
              "(assert (= u " + bvLiteral(lane.mostPositive() + 1, 32) + "))",
              "(assert (= c " + bvLiteral(0, 32) + "))",
              "(assert (not (= (bvslt u c) (bvslt " + narrowWrap("u", lane) + " c))))")));
      check(out, "narrow_deferred: the " + kind + " bounds are ints the law leaves alone", "sat",
          List.of("(declare-const s (_ BitVec 32))", "(declare-const t (_ BitVec 32))",
              "(assert (= s " + min + "))", "(assert (= t " + max + "))",
              "(assert (= " + narrowWrap("s", lane) + " s))",
              "(assert (= " + narrowWrap("t", lane) + " t))"));
    }
    return out.toString();
  }

  /** {@code x}'s low {@code from} bits, sign-extended to a {@code to}-bit lane. */
  private static String signExtendLow(String x, int from, int to) {
    return "((_ sign_extend " + (to - from) + ") ((_ extract " + (from - 1) + " 0) " + x + "))";
  }

  /** The narrow wrap: {@code x}'s low {@code w} bits, sign-extended to the int lane. */
  private static String narrowWrap(String x, Lane lane) {
    return signExtendLow(x, lane.bits, 32);
  }

  /** {@code x} as a w-bit operand widened into the lane one bit wider than {@code w}. */
  private static String signExtendWider(String x, int w) {
    return "((_ sign_extend 1) " + x + ")";
  }

  /** The emitter's wrap of {@code x}: left by {@code s}, then arithmetically right by it. */
  private static String shiftPair(String x, Lane lane, int shift) {
    String s = bvLiteral(shift, 32);
    return "(bvashr (bvshl " + x + " " + s + ") " + s + ")";
  }

  /** {@link #shiftPair} with the lane's own count, {@code 32 - w}. */
  private static String shiftPair(String x, Lane lane) {
    return shiftPair(x, lane, 32 - lane.bits);
  }

  /** {@code x} outside {@code [min, max]}, two {@code bits}-wide compares. */
  private static String outside(String x, long min, long max, int bits) {
    String lo = bvLiteral(min, bits);
    String hi = bvLiteral(max, bits);
    return "(or (bvslt " + x + " " + lo + ") (bvsgt " + x + " " + hi + "))";
  }

  /**
   * A {@code bits}-wide SMT-LIB bit-vector literal holding {@code v} in two's complement:
   * hexadecimal where the width is a whole number of hex digits, binary otherwise, as the
   * exact results one bit wider than a lane need.
   */
  private static String bvLiteral(long v, int bits) {
    long masked = v & ((1L << bits) - 1);
    if (bits % 4 == 0) {
      return String.format("#x%0" + (bits / 4) + "x", masked);
    }
    String binary = Long.toBinaryString(masked);
    return "#b" + "0".repeat(bits - binary.length()) + binary;
  }

  /** The declarations followed by one assertion. */
  private static List<String> append(List<String> decl, String assertion) {
    return append(decl, List.of(assertion));
  }

  /** The declarations followed by the assertions. */
  private static List<String> append(List<String> decl, List<String> assertions) {
    var all = new ArrayList<>(decl);
    all.addAll(assertions);
    return all;
  }

  // -----------------------------------------------------------------------------------------
  // The AVX2 conversions from a long to a double and a float (VARKA-343).
  // -----------------------------------------------------------------------------------------

  /** The constants of {@code VARKA-343.md} 2.3's AVX2 forms, as the emitter reads them. */
  private static final double RTO_MAGIC = VarkaConversionLowering.MAGIC;
  private static final double RTO_P52 = VarkaConversionLowering.TWO_52;
  private static final double RTO_P32 = VarkaConversionLowering.TWO_32;
  /** The bits {@code L2F} drops into its sticky bit above {@code 2^52}. */
  private static final int RTO_SHIFT = VarkaConversionLowering.ODD_SHIFT;
  /** The xor split's high word's magic, as bits, and what it subtracts (VARKA-583). */
  private static final long RTO_HI_MAGIC = VarkaConversionLowering.HI_MAGIC_BITS;
  private static final double RTO_XOR_BIAS = VarkaConversionLowering.XOR_SPLIT_BIAS;
  /** {@code L2F} rounds to odd where {@code m >>> RTO_SMALL_BITS != 0}. */
  private static final int RTO_SMALL_BITS = VarkaConversionLowering.SMALL_BITS;
  /** The bounded magic's window, {@code |v| <= 2^51}. */
  private static final long RTO_MAGIC_WINDOW = VarkaConversionLowering.MAGIC_WINDOW;
  /** The truncated magic's {@code M} as bits: {@code l = bits(r + M) - RTO_MAGIC_BITS}. */
  private static final long RTO_MAGIC_BITS = VarkaConversionLowering.MAGIC_BITS;
  /** The windowed L2F's test, {@code (v + 2^51) >>> RTO_WINDOW_SHIFT} (VARKA-600). */
  private static final int RTO_WINDOW_SHIFT = VarkaConversionLowering.WINDOW_SHIFT;
  /** The forms' double constants and the reinterpretation, restated after each reset. */
  private static final String RTO_DEFS = "(define-fun rto.M () Float64 ((_ to_fp 11 53) "
      + bv64(Double.doubleToRawLongBits(RTO_MAGIC)) + "))\n"
      + "(define-fun rto.P52 () Float64 ((_ to_fp 11 53) "
      + bv64(Double.doubleToRawLongBits(RTO_P52)) + "))\n"
      + "(define-fun rto.P32 () Float64 ((_ to_fp 11 53) "
      + bv64(Double.doubleToRawLongBits(RTO_P32)) + "))\n"
      + "(define-fun rto.bitsToDouble ((x (_ BitVec 64))) Float64 ((_ to_fp 11 53) x))";

  /**
   * {@code fp_round.smt2}: the construction of {@code RoundToIntegral} with mode {@code RINT}
   * ({@code VarkaRoundingLowering}) rounds every double as {@code Math.rint} does, over SMT-LIB's
   * floating-point theory, which both solvers decide completely: {@code fp.roundToIntegral RNE}
   * is IEEE 754's round to an integral value, nearest with a tie to even, and SMT-LIB's {@code =}
   * separates the two zeros and equates every NaN, so the signed zero is checked and a NaN is
   * checked by being one. The claim is stated at binary64, the lowering's, and at binary32, the
   * same construction at {@code float}'s precision, which a test also exhausts; cvc5 admits no
   * other precision in its default mode.
   *
   * <p>The same file carries claims A and D of {@code VARKA-346.md} part 346p1, which rest on the
   * same {@code 2^52} construction: the cast's conversion
   * {@code bits(t + 2^52) - bits(2^52) = t} for every integral {@code t} in {@code [-0, 2^52)},
   * wrong at {@code 2^52 + 1}; and the stepped floor both of 346's lowerings build,
   * {@code rint(Q)} stepped down where it passed {@code Q} below {@code 2^52} and {@code Q}
   * itself above, is {@code fp.roundToIntegral RTN} for every non-negative binary64 {@code Q},
   * and wrong without the step. C is {@link VarkaScaleRoundingLowering#TWO_52_BITS}, the
   * conversion form's own constant.
   */
  static String fpRound() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; RoundToIntegral(RINT), the 2^(p-1) construction of VarkaRoundingLowering, over the
        ; floating-point theory. With C = 2^(p-1) (2^52 for a double), a = |x| and the operations
        ; correctly rounded to nearest, ties to even:
        ;
        ;   r   = (a + C) - C
        ;   out = a < C ? (x is negative ? -r : r) : x
        ;
        ; The claim: out = fp.roundToIntegral RNE x for every x, NaN and both infinities and both
        ; zeros included. The sign is restored by the negation of r, which for r = +0.0 gives
        ; -0.0, as the lowering's OR of the sign bit does. SMT-LIB has one NaN, so the blend
        ; that follows the construction, the canonical NaN into every NaN lane, is a test's
        ; (VarkaEmitterRoundingSuite), not this file's.
        ;
        ; The sat checks show the statement tells the real constant and the real sign handling
        ; from their neighbours: C a binade lower, or no sign restored (rint(-0.3) = -0.0 is the
        ; witness), is not rint.
        ;
        ; At binary64 C is the lowering's own constant, VarkaRoundingLowering.TWO_52, rendered
        ; from its bits; binary32's 2^23 is the format's, since no lowering runs at that width.
        ;
        ; Two lowerings of VARKA-346 build on the same 2^52 construction (part 346p1):
        ;
        ; Claim A, the cast's conversion. VarkaScaleRoundingLowering.emitToLong converts an
        ; integral 0 <= t <= 2^52 to a long by bits(t + 2^52) - bits(2^52), where the sum is
        ; exact and the mantissa field of its double counts the units. The claim: for every
        ; integral double t in [-0, 2^52] it is t; and it is wrong at 2^52 + 1, the first integer
        ; past the bound, where the sum rounds and the field no longer counts t.
        ;
        ; Claim D, the stepped floor. The rounding lowering's floor(y) and the remainder's
        ; floor(RN(ax / ay)) are both r = rint(Q) = (Q + 2^52) - 2^52, stepped down by one where
        ; r > Q, and Q itself from 2^52 up. The claim: that is fp.roundToIntegral RTN Q, the
        ; floor, for every positive or +0 Q, -0 excluded (the lowerings see magnitudes only);
        ; and without the step it is not.
        ;
        ; Both claims are at binary64, the lowerings' width. Claim A's C is
        ; VarkaScaleRoundingLowering.TWO_52_BITS, the conversion form's own constant; claim D's
        ; is VarkaRoundingLowering.TWO_52, the rint construction's.
        ;
        ; The logic is ALL and each check runs after a (reset), as round_to_odd.smt2 runs its
        ; own: nothing here uses java.smt2.
        """);
    out.append(rendered("ALL"));
    for (int[] f : new int[][] {{8, 24}, {11, 53}}) {
      String format = f[1] == 24 ? "binary32" : "binary64";
      fpRoundCheck(out, format + ": the construction is rint for every x", "unsat", f, 1, true);
      fpRoundCheck(out, format + ": with C a binade lower it is not rint", "sat", f, 2, true);
      fpRoundCheck(out, format + ": without the sign restored it is not rint", "sat", f, 1,
          false);
    }
    fpConv52(out);
    fpFloor52(out);
    return out.toString();
  }

  /**
   * Claim A of {@code VARKA-346.md} part 346p1, in {@link #fpRound}'s file: the cast's
   * conversion {@code bits(t + 2^52) - bits(2^52)} is {@code t} for every integral double in
   * {@code [-0, 2^52]}, and wrong at {@code 2^52 + 1}. C is
   * {@link VarkaScaleRoundingLowering#TWO_52_BITS}, so the claim follows the constant the
   * lowering emits.
   */
  private static void fpConv52(StringBuilder out) {
    String c = bv64(VarkaScaleRoundingLowering.TWO_52_BITS);
    out.append("\n(echo \"conv52: the form is the long of every integral t in [-0, 2^52]: ")
        .append("expect unsat\")\n");
    out.append("(reset)\n(set-logic ALL)\n");
    out.append("(declare-const t (_ FloatingPoint 11 53))\n");
    out.append("(declare-const b (_ BitVec 64))\n");
    out.append("(define-fun C () (_ FloatingPoint 11 53) ((_ to_fp 11 53) ").append(c)
        .append("))\n");
    out.append("(assert (fp.isZero (fp.sub RNE t (fp.roundToIntegral RTZ t))))\n");
    out.append("(assert (fp.leq (_ +zero 11 53) t))\n");
    out.append("(assert (fp.leq t C))\n");
    out.append("(assert (= ((_ to_fp 11 53) b) (fp.add RNE t C)))\n");
    out.append("(assert (not (= (bvsub b ").append(c)
        .append(") ((_ fp.to_ubv 64) RTZ t))))\n");
    out.append("(check-sat)\n");
    out.append("\n(echo \"conv52: it fails at 2^52 + 1, the first integer past the bound: ")
        .append("expect sat\")\n");
    out.append("(reset)\n(set-logic ALL)\n");
    out.append("(declare-const t (_ FloatingPoint 11 53))\n");
    out.append("(declare-const b (_ BitVec 64))\n");
    out.append("(define-fun C () (_ FloatingPoint 11 53) ((_ to_fp 11 53) ").append(c)
        .append("))\n");
    out.append("(assert (= t ((_ to_fp 11 53) #x4330000000000001)))\n");
    out.append("(assert (= ((_ to_fp 11 53) b) (fp.add RNE t C)))\n");
    out.append("(assert (not (= (bvsub b ").append(c)
        .append(") ((_ fp.to_ubv 64) RTZ t))))\n");
    out.append("(check-sat)\n");
  }

  /**
   * Claim D of {@code VARKA-346.md} part 346p1, in {@link #fpRound}'s file: the stepped floor
   * both of 346's lowerings build is {@code fp.roundToIntegral RTN} for every positive or
   * {@code +0} binary64 {@code Q}, {@code -0} excluded since the lowerings see magnitudes only,
   * and wrong without the step. {@code r} is the {@code 2^52} construction's round to nearest,
   * {@link VarkaRoundingLowering#TWO_52}'s form, which the lowerings call; the step takes it
   * down where it passed {@code Q}, and {@code Q} itself answers from {@code 2^52} up.
   */
  private static void fpFloor52(StringBuilder out) {
    String c = bv64(Double.doubleToRawLongBits(VarkaRoundingLowering.TWO_52));
    String sort = "(_ FloatingPoint 11 53)";
    out.append("\n(echo \"floor52: rint stepped down where it passed Q is floor, for ");
    out.append("positive or +0 Q below 2^52, and Q itself above: expect unsat\")\n");
    out.append("(reset)\n(set-logic ALL)\n");
    fpFloor52Defs(out, c, sort);
    out.append("(define-fun qf () ").append(sort)
        .append(" (ite (fp.lt Q C) stepped Q))\n");
    out.append("(assert (not (= qf (fp.roundToIntegral RTN Q))))\n(check-sat)\n");
    out.append("\n(echo \"floor52: without the step it is not floor: expect sat\")\n");
    out.append("(reset)\n(set-logic ALL)\n");
    fpFloor52Defs(out, c, sort);
    out.append("(define-fun qf () ").append(sort)
        .append(" (ite (fp.lt Q C) r Q))\n");
    out.append("(assert (not (= qf (fp.roundToIntegral RTN Q))))\n(check-sat)\n");
  }

  /**
   * The declarations and definitions {@link #fpFloor52}'s two checks share, each check defining
   * its own {@code qf} after them: {@code r = (Q + C) - C} is the lowerings' round to nearest,
   * and {@code stepped} is {@code r} one down where it passed {@code Q}.
   */
  private static void fpFloor52Defs(StringBuilder out, String c, String sort) {
    out.append("(declare-const Q ").append(sort).append(")\n");
    out.append("(define-fun C () ").append(sort).append(" ((_ to_fp 11 53) ").append(c)
        .append("))\n");
    out.append("(define-fun r () ").append(sort)
        .append(" (fp.sub RNE (fp.add RNE Q C) C))\n");
    out.append("(define-fun stepped () ").append(sort)
        .append(" (ite (fp.gt r Q) (fp.sub RNE r ((_ to_fp 11 53) RNE 1.0)) r))\n");
    out.append("(assert (fp.isPositive Q))\n");
  }

  /**
   * One check of {@link #fpRound}: the claim negated, at exponent and significand widths
   * {@code f}, with C = 2^(p - lower) and the sign restored or not. At binary64 C is
   * {@code VarkaRoundingLowering.TWO_52} (halved for a binade lower), read as its bits.
   */
  private static void fpRoundCheck(StringBuilder out, String what, String expect, int[] f,
      int lower, boolean sign) {
    String sort = "(_ FloatingPoint " + f[0] + " " + f[1] + ")";
    out.append("\n(echo \"").append(what).append(": expect ").append(expect).append("\")\n");
    out.append("(reset)\n(set-logic ALL)\n");
    out.append("(declare-const x ").append(sort).append(")\n");
    String c = f[1] == 53
        ? bv64(Double.doubleToRawLongBits(VarkaRoundingLowering.TWO_52 / (1 << (lower - 1))))
        : "RNE " + BigInteger.TWO.pow(f[1] - lower) + ".0";
    out.append("(define-fun C () ").append(sort).append(" ((_ to_fp ").append(f[0]).append(' ')
        .append(f[1]).append(") ").append(c).append("))\n");
    out.append("(define-fun a () ").append(sort).append(" (fp.abs x))\n");
    out.append("(define-fun r () ").append(sort).append(" (fp.sub RNE (fp.add RNE a C) C))\n");
    out.append("(define-fun out () ").append(sort).append(" (ite (fp.lt a C) ")
        .append(sign ? "(ite (fp.isNegative x) (fp.neg r) r)" : "r").append(" x))\n");
    out.append("(assert (not (= out (fp.roundToIntegral RNE x))))\n(check-sat)\n");
  }

  // -----------------------------------------------------------------------------------------
  // The floating remainder's float sum (VARKA-346 part 346p1).
  // -----------------------------------------------------------------------------------------

  /**
   * {@code fp_remainder.smt2}: claim B of {@code VARKA-346.md} part 346p1, the float sum of
   * {@code pmod} over {@code FLOAT} (2.5). The remainder lowering widens the two float operands
   * exactly to binary64 and adds them there; the claim is that the one narrowing of that double
   * sum is the binary32 sum, {@code RN32(RN64(a + b)) = RN32(a + b)} for every binary32
   * {@code a} and {@code b}, which is Figueroa's condition {@code 53 >= 2 * 24 + 2}. The unsat
   * check takes the operands in the order {@code |a| <= |b|} when neither is NaN, which loses
   * nothing since addition and both roundings commute in their operands; a NaN operand keeps
   * the assumption explicit. With that order cvc5 proves it in about 7 s, under the runner's
   * 10 s per-check limit, while Z3 does not decide it. So the file is in {@code CVC5_IN_LINT}.
   * Its second check refutes the narrowing toward zero. Claim C, the remainder's construction,
   * is part 346p2's (January 2027).
   */
  static String fpRemainder() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; Claim B of VARKA-346 part 346p1: the float sum of pmod over FLOAT (2.5). The
        ; remainder lowering widens the two float operands exactly to binary64, and pmod's
        ; "r < 0 ? (r + n) % n : r" adds the float remainder and divisor there and narrows the
        ; sum to binary32. The claim: RN32(RN64(a + b)) = RN32(a + b) for every binary32 a and
        ; b, which is Figueroa's condition 53 >= 2 * 24 + 2: a binary32 addition rounds once
        ; through binary64, and Spark's float sum is that one rounding.
        ;
        ; The unsat check takes the operands in the order |a| <= |b| when neither is NaN, which
        ; loses nothing: addition and both roundings commute in their operands, so a pair with
        ; |a| > |b| is the swapped pair's case. A NaN operand satisfies the assumption
        ; explicitly, so that check covers the NaN pairs too.
        ;
        ; Decided by cvc5 alone. With that order cvc5 proves it in about 7 s, under the runner's
        ; 10 s per-check limit, while Z3 does not decide it. So dev/varka_prove.sh's
        ; CVC5_IN_LINT names this file, and --lint runs it under cvc5.
        ;
        ; The second check refutes the narrowing toward zero: the double sum narrowed to
        ; binary32 with RTZ in place of RNE is not the binary32 sum.
        ;
        ; Claim C, the remainder's construction, is part 346p2 of VARKA-346, January 2027 (the
        ; owner's E1 of 28 November 2026); until then 346a's tests hold it.
        ;
        ; The logic is ALL and each check runs after a (reset), as fp_round.smt2 runs its own:
        ; nothing here uses java.smt2.
        """);
    out.append(rendered("ALL"));
    String sum = "(fp.add RNE ((_ to_fp 11 53) RNE a) ((_ to_fp 11 53) RNE b))";
    fpRemainderCheck(out, "sum32: the double sum narrowed is the float sum", "unsat", sum,
        "RNE", true);
    fpRemainderCheck(out, "sum32: narrowed toward zero it is not the float sum", "sat", sum,
        "RTZ", false);
    return out.toString();
  }

  /**
   * One check of {@link #fpRemainder}: the double sum narrowed under {@code round}, with the
   * operands ordered by {@code |a| <= |b|} where {@code order} is set (a NaN operand kept
   * explicit), the WLOG case split the unsat check's decision rests on.
   */
  private static void fpRemainderCheck(StringBuilder out, String what, String expect,
      String sum, String round, boolean order) {
    out.append("\n(echo \"").append(what).append(": expect ").append(expect).append("\")\n");
    out.append("(reset)\n(set-logic ALL)\n");
    out.append("(declare-const a (_ FloatingPoint 8 24))\n");
    out.append("(declare-const b (_ FloatingPoint 8 24))\n");
    out.append("(define-fun s64 () (_ FloatingPoint 11 53) ").append(sum).append(")\n");
    if (order) {
      out.append("(assert (or (fp.isNaN a) (fp.isNaN b) ")
          .append("(fp.leq (fp.abs a) (fp.abs b))))\n");
    }
    out.append("(assert (not (= ((_ to_fp 8 24) ").append(round)
        .append(" s64) (fp.add RNE a b))))\n(check-sat)\n");
  }

  /**
   * {@code round_to_odd.smt2}: the AVX2 forms of {@code L2D} and {@code L2F}
   * ({@code VARKA-343.md} 2.3) are Java's {@code (double) v} and {@code (float) v} for every long,
   * over SMT-LIB's floating-point theory, whose conversions are IEEE 754's: {@code to_fp} from a
   * bit-vector under {@code RNE} is JLS 5.1.2's widening, and a {@code Float64} to
   * {@code Float32} under {@code RNE} is {@code D2F}. The {@code L2F} form rests on Boldo and
   * Melquiond's Theorem 3, quoted in the file's header; its instance is checked per binade.
   */
  static String roundToOdd() {
    long mb = Double.doubleToRawLongBits(RTO_MAGIC);
    long p52 = Double.doubleToRawLongBits(RTO_P52);
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The AVX2 forms of L2D and L2F (VARKA-343.md 2.3), where the host has no 64-bit
        ; integer conversion (convertsFallBack()). With M = 0x1.8p52, MB its bits and
        ; bits(x) = Double.doubleToRawLongBits(x), over the long lane:
        ;
        ;   L2D, split    hi = v >> 32, lo = v & 0xFFFFFFFF
        ;                 dh = (bitsToDouble(hi + MB) - M) * 0x1p32
        ;                 dl = bitsToDouble(lo | bits(0x1p52)) - 0x1p52
        ;                 d = dh + dl
        ;   L2D, xor      dh = bitsToDouble((v >>> 32) ^ bits(0x1p84 + 0x1p63))
        ;     split            - (0x1p84 + 0x1p63 + 0x1p52), which is hi * 2^32 - 2^52
        ;                 dl = bitsToDouble((v & 0xFFFFFFFF) | bits(0x1p52)), which is 2^52 + lo
        ;                 d = dh + dl (VARKA-583, the default)
        ;   L2D, magic    bitsToDouble(v + MB) - M, under a guard of |v| <= 2^51
        ;   D2L, magic    (long) x for |x| <= 2^51, F2L as D2L of the exact (double) f (below)
        ;   L2F           s = v >> 63, m = (v ^ s) - s read unsigned (2^63 at Long.MIN_VALUE)
        ;                 sel = -(((m >>> 52) + Long.MAX_VALUE) >>> 63), all ones where
        ;                   m >>> 52 != 0 (big)
        ;                 by default (VARKA-583) s = -(v >>> 63) and
        ;                   sel = ((m - 2^52) >>> 63) - 1, each shown equal to the above,
        ;                   sel for every m up to 2^63, which every m is
        ;                 t12 = (m >>> 12) | (((m & 0xFFF) + 0xFFF) >>> 12)
        ;                 t = m ^ ((m ^ t12) & sel), t12 where big and m elsewhere
        ;                 p = (bits(0x1p52) | (v & Long.MIN_VALUE)) + (sel & (12 << 52))
        ;                 d = bitsToDouble(t | p) - bitsToDouble(p), f = (float) d
        ;   L2F, windowed w = (v + 2^51) >>> 52, OR-ed over the group's lanes; where it is 0,
        ;     (VARKA-600) f = (float) (bitsToDouble(v + MB) - M), and the L2F form above
        ;                 elsewhere. The scalar L2F form is Java's own l2f per lane and needs
        ;                 no check.
        ;
        ; These are the operations VarkaConversionLowering emits, from its constants; the L2F form
        ; has no mask, since C2 on x86 lowers none at two 64-bit lanes. p is 2^52 below 2^52, where
        ; d is m exactly, and 2^64 on the big arm, whose ulp 2^12 scales t as it converts, so that
        ; d is t * 2^12 exactly; p's sign bit is v's, which negates both operands of the
        ; subtraction.
        ;
        ; The claims: both splits are (double) v and the magic is (double) v inside its window, and
        ; the L2F form is (float) v, for every long. The xor split is proven as the split is: its
        ; two parts exact, by the same pair of directed conversions, and their exact sum v.
        ;
        ; The split is proven in three lemmas, since stated whole it is past the per-check limit
        ; (Z3 past 30 s, cvc5 about 17 s): dh and dl are exact, the doubles of hi * 2^32 and of lo,
        ; and hi * 2^32 + lo = v over 66 bits. dh is shown equal to both the conversion of
        ; hi * 2^32 toward -infinity and toward +infinity, which differ on every inexact value
        ; of either sign; dl to both lo's conversion toward zero and toward +infinity, which for
        ; lo, unsigned and so never negative, are the conversions toward -infinity and +infinity
        ; again.
        ; Then d = dh + dl is IEEE 754's addition of two exact values, the rounding to nearest
        ; of their exact sum v, which is (double) v: that last step is the definition of the
        ; addition, not a check.
        ;
        ; L2F rests on Boldo and Melquiond, "Emulation of a FMA and correctly-rounded sums:
        ; proved algorithms using rounding to odd", IEEE Transactions on Computers 57(4), 2008,
        ; Theorem 3 (To_Odd_Even_is_Even), read from the authors' HAL deposit inria-00080427v2
        ; (sql/varka/plans/m8/READING_ROUNDING_TO_ODD.md):
        ;
        ;   Assuming p >= 2, k >= 2, and E_e >= 2 + E_w,
        ;   for all x in R, round_p(odd_{p+k}(x)) = round_p(x).
        ;
        ; For m in [2^j, 2^(j+1)), j from 52 to 63, t << 12 is m rounded to odd at j - 11 bits
        ; (truncated, the sticky bit or-ed into the last kept bit), and p = 24, so k = j - 35 >=
        ; 17. Since k moves with the binade, the instance is checked per binade, beside the form
        ; itself per binade, over the magnitude, with its sticky bit shown to be the theorem's
        ; rounding to odd. The sign: m is |v| read unsigned and (float) v is m's rounding negated
        ; where v < 0; v & Long.MIN_VALUE is set exactly there; with the sign bit set in both
        ; operands each arm's subtraction is the negated magnitude, for every t from 1 (t = 0
        ; would give +0.0 either way, and t >= 1 where v < 0); and D2F of a negated double is the
        ; negated float, all by the symmetry of rounding to nearest. That k >= 2 is the theorem's
        ; bound, and not slack in it, is shown on the top binade: rounding to odd at 26 bits then
        ; to nearest at 24 is one rounding, at 25 bits it is not.
        ;
        ; The windowed form's two claims: a lane's test is 0 exactly where -2^51 <= v < 2^51, and
        ; there the magic's double, exact, rounded once to a float is (float) v. An OR over the
        ; lanes is 0 exactly where every lane's is, so a group takes the magic only when every
        ; lane is inside. Its sat check: with the test one bit wider, (v + 2^52) >>> 53, it
        ; admits a v whose float the magic gets wrong.
        ;
        ; The truncated magic of D2L and F2L is the last section, under its own marker line.
        ;
        ; The sat checks: the domain admits Long.MIN_VALUE; the split with MB or the low word's
        ; magic one higher, or a shift of 31, is wrong; the magic is wrong one past its window at
        ; either end; the sign with m = v ^ s, without the - s, is wrong; L2F without the sticky
        ; bit, or as two roundings to nearest, or with a shift of 11 (t reaches 2^52) or the small
        ; arm up to 2^53 (m meets the magic's exponent), is wrong. A shift of 13 is still right
        ; (k = 16 at 2^52): the theorem's slack, kept as an unsat check so that the bound the code
        ; sits at is not mistaken for the only one.
        ;
        ; The logic is ALL because the file reasons over bit-vectors and floating point. Each
        ; check runs in a context of its own, after a (reset) that restates the logic and the
        ; rto definitions, rather than between push and pop: once a file pushes, Z3 answers from
        ; its incremental core, where a single 64-bit fp.sub costs seconds and four of these
        ; checks pass the per-check limit, while a context that never pushed bit-blasts each in
        ; a fraction of a second. Nothing here uses java.smt2, which the reset discards.
        """);
    out.append(rendered("ALL"));

    String v = "(declare-const v (_ BitVec 64))";
    String toDouble = "((_ to_fp 11 53) RNE v)";
    String hiDecl = "(declare-const hi (_ BitVec 32))";
    String dh = "(fp.mul RNE (fp.sub RNE (rto.bitsToDouble (bvadd ((_ sign_extend 32) hi) "
        + bv64(mb) + ")) rto.M) rto.P32)";
    String hiShifted = "(concat hi #x00000000)";
    fresh(out, "l2d split: dh is exact, the double of hi * 2^32, for every int hi", "unsat",
        List.of(hiDecl, "(assert (not (and (= " + dh + " ((_ to_fp 11 53) RTN " + hiShifted
            + ")) (= " + dh + " ((_ to_fp 11 53) RTP " + hiShifted + ")))))"));
    String loDecl = "(declare-const lo (_ BitVec 32))";
    String lo64 = "((_ zero_extend 32) lo)";
    String dl = "(fp.sub RNE (rto.bitsToDouble (bvor " + lo64 + " " + bv64(p52) + ")) rto.P52)";
    fresh(out, "l2d split: dl is exact, the double of lo, for every unsigned int lo", "unsat",
        List.of(loDecl, "(assert (not (and (= " + dl + " ((_ to_fp_unsigned 11 53) RTZ " + lo64
            + ")) (= " + dl + " ((_ to_fp_unsigned 11 53) RTP " + lo64 + ")))))"));
    fresh(out, "l2d split: hi * 2^32 + lo is v for every long, over 66 bits", "unsat",
        List.of(v, "(assert (not (= ((_ sign_extend 2) v) " + splitSum(32) + ")))"));
    fresh(out, "l2d split: the domain admits Long.MIN_VALUE, whose hi is -2^31", "sat",
        List.of(v, "(assert (= v " + bv64(Long.MIN_VALUE) + "))",
            "(assert (= (bvashr v " + bv64(32) + ") " + bv64(-(1L << 31)) + "))"));
    fresh(out, "l2d split: with MB one higher it is not (double) v", "sat",
        List.of(v, "(assert (not (= " + split(mb + 1, p52) + " " + toDouble + ")))"));
    fresh(out, "l2d split: with the low word's magic one higher it is not (double) v", "sat",
        List.of(v, "(assert (not (= " + split(mb, p52 + 1) + " " + toDouble + ")))"));
    fresh(out, "l2d split: with a shift of 31 the parts do not sum to v", "sat",
        List.of(v, "(assert (not (= ((_ sign_extend 2) v) " + splitSum(31) + ")))"));

    String hiWord = "((_ zero_extend 32) hi)";
    String hiPart = "(fp.sub RNE (rto.bitsToDouble (bvxor " + hiWord + " " + bv64(RTO_HI_MAGIC)
        + ")) " + toFp(RTO_XOR_BIAS) + ")";
    // hi * 2^32 - 2^52 over 66 bits, which reaches below -2^63 at hi = -2^31.
    String hiExact = "(bvsub (concat ((_ sign_extend 2) hi) #x00000000) ((_ zero_extend 2) "
        + bv64(p52Int()) + "))";
    fresh(out, "l2d xor split: the high part is exact, the double of hi * 2^32 - 2^52, for "
        + "every int hi", "unsat", List.of(hiDecl, "(assert (not (and (= " + hiPart
            + " ((_ to_fp 11 53) RTN " + hiExact + ")) (= " + hiPart + " ((_ to_fp 11 53) RTP "
            + hiExact + ")))))"));
    String loPart = "(rto.bitsToDouble (bvor " + lo64 + " " + bv64(p52) + "))";
    String loExact = "(bvadd " + lo64 + " " + bv64(p52Int()) + ")";
    fresh(out, "l2d xor split: the low part is exact, the double of 2^52 + lo, for every "
        + "unsigned int lo", "unsat", List.of(loDecl, "(assert (not (and (= " + loPart
            + " ((_ to_fp_unsigned 11 53) RTZ " + loExact + ")) (= " + loPart
            + " ((_ to_fp_unsigned 11 53) RTP " + loExact + ")))))"));
    String high = "((_ extract 63 32) v)";
    fresh(out, "l2d xor split: v >>> 32 is v's high word and the parts' exact values sum to v, "
        + "for every long, over 66 bits", "unsat", List.of(v, "(assert (not (and (= (bvlshr v "
            + bv64(32) + ") ((_ zero_extend 32) " + high + ")) (= ((_ sign_extend 2) v) (bvadd "
            + "(bvsub (concat ((_ sign_extend 2) " + high + ") #x00000000) ((_ zero_extend 2) "
            + bv64(p52Int()) + ")) ((_ zero_extend 2) (bvadd (bvand v " + bv64(0xFFFFFFFFL)
            + ") " + bv64(p52Int()) + ")))))))"));
    fresh(out, "l2d xor split: without 2^63 in the high word's magic it is not (double) v",
        "sat", List.of(v, "(assert (not (= " + xorSplit(RTO_HI_MAGIC ^ (1L << 31),
            RTO_XOR_BIAS) + " " + toDouble + ")))"));
    fresh(out, "l2d xor split: without 2^52 in the bias it is not (double) v", "sat",
        List.of(v, "(assert (not (= " + xorSplit(RTO_HI_MAGIC, RTO_XOR_BIAS - RTO_P52) + " "
            + toDouble + ")))"));

    String magic = "(fp.sub RNE (rto.bitsToDouble (bvadd v " + bv64(mb) + ")) rto.M)";
    fresh(out, "l2d magic: bitsToDouble(v + MB) - M is (double) v for every |v| <= 2^51",
        "unsat", List.of(v, "(assert (bvsle v " + bv64(RTO_MAGIC_WINDOW) + "))",
            "(assert (bvsge v " + bv64(-RTO_MAGIC_WINDOW) + "))",
            "(assert (not (= " + magic + " " + toDouble + ")))"));
    fresh(out, "l2d magic: at 2^51 + 1 it is not", "sat", List.of(v,
        "(assert (= v " + bv64(RTO_MAGIC_WINDOW + 1) + "))",
        "(assert (not (= " + magic + " " + toDouble + ")))"));
    fresh(out, "l2d magic: at -(2^51 + 1) it is not", "sat", List.of(v,
        "(assert (= v " + bv64(-RTO_MAGIC_WINDOW - 1) + "))",
        "(assert (not (= " + magic + " " + toDouble + ")))"));

    String toFloat = "((_ to_fp 8 24) RNE v)";
    fresh(out, "l2f windowed: (v + 2^51) >>> " + RTO_WINDOW_SHIFT + " is 0 exactly where -2^51"
        + " <= v < 2^51, for every long", "unsat", List.of(v, "(assert (not (= (= "
            + windowTest(RTO_MAGIC_WINDOW, RTO_WINDOW_SHIFT) + " " + bv64(0) + ") (and (bvsge v "
            + bv64(-RTO_MAGIC_WINDOW) + ") (bvslt v " + bv64(RTO_MAGIC_WINDOW) + ")))))"));
    fresh(out, "l2f windowed: where the test is 0 the magic rounded to a float is (float) v",
        "unsat", List.of(v, "(assert (= " + windowTest(RTO_MAGIC_WINDOW, RTO_WINDOW_SHIFT) + " "
            + bv64(0) + "))", "(assert (not (= ((_ to_fp 8 24) RNE " + magic + ") " + toFloat
            + ")))"));
    fresh(out, "l2f windowed: with the test one bit wider the magic's float is not (float) v",
        "sat", List.of(v, "(assert (= " + windowTest(2 * RTO_MAGIC_WINDOW, RTO_WINDOW_SHIFT + 1)
            + " " + bv64(0) + "))", "(assert (not (= ((_ to_fp 8 24) RNE " + magic + ") "
            + toFloat + ")))"));

    String s = "(bvashr v " + bv64(63) + ")";
    String mOfV = "(bvsub (bvxor v " + s + ") " + s + ")";
    String rounded = "((_ to_fp_unsigned 8 24) RNE " + mOfV + ")";
    fresh(out, "l2f: (float) v is the rounding of m = |v| read unsigned, negated where v < 0, "
        + "for every long", "unsat", List.of(v, "(assert (not (= ((_ to_fp 8 24) RNE v) (ite (= "
            + s + " " + bv64(0) + ") " + rounded + " (fp.neg " + rounded + ")))))"));
    String onesRounded = "((_ to_fp_unsigned 8 24) RNE (bvxor v " + s + "))";
    fresh(out, "l2f: with m = v ^ s, without the - s, it is not (float) v", "sat",
        List.of(v, "(assert (not (= ((_ to_fp 8 24) RNE v) (ite (= " + s + " " + bv64(0) + ") "
            + onesRounded + " (fp.neg " + onesRounded + ")))))"));
    String minBits = bv64(Long.MIN_VALUE);
    fresh(out, "l2f: the default's sign -(v >>> 63) is v >> 63, for every long", "unsat",
        List.of(v, "(assert (not (= (bvneg (bvlshr v " + bv64(63) + ")) " + s + ")))"));
    fresh(out, "l2f: m is at most 2^63 read unsigned, for every long", "unsat",
        List.of(v, "(assert (not (bvule " + mOfV + " " + minBits + ")))"));
    String mDecl0 = "(declare-const m (_ BitVec 64))";
    fresh(out, "l2f: the default's sel ((m - 2^52) >>> 63) - 1 is the shifts' sel, for every m up"
        + " to 2^63", "unsat", List.of(mDecl0, "(assert (bvule m " + minBits + "))",
            "(assert (not (= " + subSel("m") + " " + shiftsSel("m", RTO_SMALL_BITS) + ")))"));
    fresh(out, "l2f: and it is not at m = 2^63 + 2^52, past every m", "sat", List.of(mDecl0,
        "(assert (= m " + bv64(Long.MIN_VALUE + p52Int()) + "))",
        "(assert (not (= " + subSel("m") + " " + shiftsSel("m", RTO_SMALL_BITS) + ")))"));
    fresh(out, "l2f: v & Long.MIN_VALUE is set exactly where v >> 63 is, for every long", "unsat",
        List.of(v, "(assert (not (= (= (bvand v " + minBits + ") " + minBits + ") (not (= " + s
            + " " + bv64(0) + ")))))"));
    // The sign: each arm's magic with v's sign bit set gives the negated difference, for every
    // t of the arm from 1 up; where v < 0, m and so t are at least 1.
    String tDecl = "(declare-const t (_ BitVec 64))";
    for (int shift : new int[] {0, RTO_SHIFT}) {
      String p0 = bv64(p52 + ((long) shift << 52));
      String magnitude = "(fp.sub RNE (rto.bitsToDouble (bvor t " + p0 + ")) (rto.bitsToDouble "
          + p0 + "))";
      String signed = "(fp.sub RNE (rto.bitsToDouble (bvor t (bvor " + p0 + " " + minBits
          + "))) (rto.bitsToDouble (bvor " + p0 + " " + minBits + ")))";
      fresh(out, "l2f: with v's sign bit the magic of 2^" + (52 + shift) + " gives the negated "
          + "double, for every t in [1, 2^52)", "unsat", List.of(tDecl,
              "(assert (= " + highBits("t", 52) + " " + zeros(12) + "))",
              "(assert (not (= t " + bv64(0) + ")))",
              "(assert (not (= " + signed + " (fp.neg " + magnitude + "))))"));
    }
    fresh(out, "l2f: D2F of a negated double is the negated float", "unsat",
        List.of("(declare-const x Float64)", "(assert (not (= ((_ to_fp 8 24) RNE (fp.neg x)) "
            + "(fp.neg ((_ to_fp 8 24) RNE x)))))"));
    String mDecl = "(declare-const m (_ BitVec 64))";
    fresh(out, "l2f: the sticky bit (((m & 0xFFF) + 0xFFF) >>> 12) is m rounded to odd at 2^12, "
        + "for every m", "unsat", List.of(mDecl, "(assert (not (= " + emittedToOdd(RTO_SHIFT)
            + " " + toOdd("m", RTO_SHIFT, true) + ")))"));
    String formIsRounding = "(assert (not (= " + l2fForm(RTO_SHIFT, RTO_SMALL_BITS, true, p52)
        + " ((_ to_fp_unsigned 8 24) RNE m))))";
    fresh(out, "l2f: below 2^" + RTO_SMALL_BITS + " the form is the rounding of m", "unsat",
        List.of(mDecl, "(assert (= " + highBits("m", RTO_SMALL_BITS) + " " + zeros(64
            - RTO_SMALL_BITS) + "))", formIsRounding));
    for (int j = RTO_SMALL_BITS; j < 64; j++) {
      fresh(out, "l2f: for m in [2^" + j + ", 2^" + (j + 1) + ") the form is the rounding of m",
          "unsat", List.of(mDecl, inBinade("m", j), formIsRounding));
    }
    for (int j = RTO_SMALL_BITS; j < 64; j++) {
      fresh(out, "l2f: Theorem 3 at k = " + (j - RTO_SHIFT + 1 - Float.PRECISION) + ": for m in"
          + " [2^" + j + ", 2^" + (j + 1) + ") rounding t << " + RTO_SHIFT + " to 24 bits is "
          + "rounding m", "unsat", List.of(mDecl, inBinade("m", j),
              "(assert (not (= ((_ to_fp_unsigned 8 24) RNE (bvshl " + toOdd("m", RTO_SHIFT, true)
                  + " " + bv64(RTO_SHIFT) + ")) ((_ to_fp_unsigned 8 24) RNE m))))"));
    }
    fresh(out, "l2f: the domain admits Long.MIN_VALUE, read unsigned as 2^63", "sat",
        List.of(v, "(assert (= v " + bv64(Long.MIN_VALUE) + "))",
            "(assert (= " + mOfV + " " + bv64(Long.MIN_VALUE) + "))"));
    for (int bits : new int[] {Float.PRECISION + 2, Float.PRECISION + 1}) {
      int shift = 64 - bits;
      boolean holds = bits >= Float.PRECISION + 2;
      fresh(out, "l2f: Theorem 3's bound, on [2^63, 2^64): rounding to odd at " + bits
          + " bits then to nearest at 24 is " + (holds ? "" : "not ") + "one rounding (k = "
          + (bits - Float.PRECISION) + ")", holds ? "unsat" : "sat",
          List.of(mDecl, inBinade("m", 63),
              "(assert (not (= ((_ to_fp_unsigned 8 24) RNE (bvshl " + toOdd("m", shift, true)
                  + " " + bv64(shift) + ")) ((_ to_fp_unsigned 8 24) RNE m))))"));
    }
    fresh(out, "l2f: without the sticky bit the form is not the rounding of m", "sat",
        List.of(mDecl, inBinade("m", 63), "(assert (not (= " + l2fForm(RTO_SHIFT,
            RTO_SMALL_BITS, false, p52) + " ((_ to_fp_unsigned 8 24) RNE m))))"));
    fresh(out, "l2f: two roundings to nearest, to a double then to a float, are not the "
        + "rounding of m", "sat", List.of(mDecl, inBinade("m", 63),
            "(assert (not (= ((_ to_fp 8 24) RNE ((_ to_fp_unsigned 11 53) RNE m)) "
                + "((_ to_fp_unsigned 8 24) RNE m))))"));
    fresh(out, "l2f: with a shift of " + (RTO_SHIFT - 1) + " the form is wrong on the top "
        + "binade, where t reaches 2^52", "sat", List.of(mDecl, inBinade("m", 63),
            "(assert (not (= " + l2fForm(RTO_SHIFT - 1, RTO_SMALL_BITS, true, p52)
                + " ((_ to_fp_unsigned 8 24) RNE m))))"));
    fresh(out, "l2f: with the small arm up to 2^" + (RTO_SMALL_BITS + 1) + " the form is wrong "
        + "there", "sat", List.of(mDecl, "(assert (= " + highBits("m", RTO_SMALL_BITS + 1) + " "
            + zeros(64 - RTO_SMALL_BITS - 1) + "))", "(assert (not (= " + l2fForm(RTO_SHIFT,
                RTO_SMALL_BITS + 1, true, p52) + " ((_ to_fp_unsigned 8 24) RNE m))))"));
    fresh(out, "l2f: the theorem's slack: with a shift of " + (RTO_SHIFT + 1) + " the form is "
        + "still right on [2^" + RTO_SMALL_BITS + ", 2^" + (RTO_SMALL_BITS + 1) + ")", "unsat",
        List.of(mDecl, inBinade("m", RTO_SMALL_BITS), "(assert (not (= " + l2fForm(RTO_SHIFT + 1,
            RTO_SMALL_BITS, true, p52) + " ((_ to_fp_unsigned 8 24) RNE m))))"));
    d2lMagic(out);
    return out.toString();
  }

  /** The marker line of {@link #d2lMagic}'s section; 343b2m's premises grep for it. */
  static final String D2L_MAGIC_MARKER =
      "; D2L's truncated magic inside |x| <= 2^51 (VARKA-343, part 343b2p)";

  /**
   * The section of {@code round_to_odd.smt2} that proves the truncated magic {@code D2L} of
   * {@code VarkaConversionLowering.emitTruncatedMagic}: for every double {@code x} the guard
   * {@code |x| <= 2^51} admits, the integer ops give {@code fp.to_sbv 64 RTZ x}, Java's
   * {@code (long) x}. Stated per binade of {@code |x|}, as {@code fp_half_up.smt2} states its
   * claims, over the bits of {@code x}, of {@code r + M} and of {@code x - r}, each declared as
   * the bit-vector its non-NaN double equals, which is unique ({@code =} tells the zeros apart).
   */
  private static void d2lMagic(StringBuilder out) {
    out.append("\n").append(D2L_MAGIC_MARKER).append('\n');
    out.append("""
        ;
        ; The emitted sequence, per lane, with M = 0x1.8p52, bits(y) the raw bits of y, the
        ; double ops under RNE and the integer ops the long lane's, under a guard of
        ; |x| <= 2^51 on the child (VarkaVectorWalk.emitValueRangeGuard: inclusive, false at a
        ; NaN, so a NaN or an infinity declines the batch):
        ;
        ;   r      = (x + M) - M                        rint(x), by the magic number
        ;   l      = bits(r + M) - bits(M)              r as a long
        ;   d      = bits(x - r)
        ;   nz     = -(((d & MAX) + MAX) >>> 63)        all ones where x - r is not zero
        ;   differ = -((d ^ bits(x)) >>> 63)            all ones where its sign is not x's
        ;   s      = -(bits(x) >>> 63)                  all ones where x is negative
        ;   answer = l - ((s | 1) & (nz & differ))      one step toward zero where r rounded away
        ;
        ; F2L is the same on (double) f, which is exact, under the guard read on the float.
        ;
        ; The sequence is transcribed here by hand; only M, bits(M) and the window are read from
        ; VarkaConversionLowering, so a change to them changes this file and fails
        ; VarkaProofFilesSuite, while a change to the sequence itself is caught by the emitted
        ; kernel's cells and the scalar twin of VarkaEmitterFloatToIntegralSuite, not here.
        ;
        ; The claims: for every x with |x| <= 2^51 the answer is (long) x, which SMT-LIB writes
        ; fp.to_sbv 64 RTZ, in range here. It is stated per binade of |x| from 1 to 2^52 (the
        ; guard's end 2^51 is the first of the last) and below 1, where the answer is 0, since
        ; the whole range in one check takes about 40 s under either solver. The binades cover
        ; the guard: it admits no |x| whose bits reach 2^52's. The window is tight: at
        ; 0x1.0000000000002p+51 and -0x1.0000000000001p+51 the form is off by one from (long) x
        ; (one short above zero, one beyond below it), and at 0x1.0000000000001p+51 it is still
        ; right, so the guard sits one double inside the form's end above zero. The guard
        ; declines NaN and both infinities. F2L is shown to reduce to D2L: the guard read on a
        ; float is the guard on its double, and the double has the float's truncation (the
        ; float guard's bounds are restated here, not read from the emitter). Each
        ; step is needed: without the step toward zero, with 0 for the 1 of s | 1, without the
        ; zero test and without the sign test, the answer is wrong. Last, the form at sample
        ; doubles (signed zeros, subnormals, ties) is the JVM's (long) x as Java computes it.
        """);
    String guardBits = toFp((double) RTO_MAGIC_WINDOW);
    String absBits = "(bvand bx " + bv64(Long.MAX_VALUE) + ")";
    String differsFromCast = "(assert (not (= " + d2lForm(true, true, 1L, true)
        + " ((_ fp.to_sbv 64) RTZ x))))";
    String below = "(assert (bvult " + absBits + " " + bv64(Double.doubleToRawLongBits(1.0))
        + "))";
    fresh(out, "d2l magic: for |x| < 1 the form is (long) x", "unsat",
        d2lBody(true, below, differsFromCast));
    for (int j = 0; j <= 51; j++) {
      fresh(out, "d2l magic: for |x| in [2^" + j + ", 2^" + (j + 1) + ") the form is (long) x",
          "unsat", d2lBody(true, binade(absBits, j), differsFromCast));
    }
    String declareX = "(declare-const bx (_ BitVec 64))";
    String defineX = "(define-fun x () Float64 ((_ to_fp 11 53) bx))";
    String guard = "(assert (and (not (fp.isNaN x)) (fp.leq (fp.abs x) " + guardBits + ")))";
    fresh(out, "d2l magic: the guard admits no |x| whose bits reach 2^52's, so the binades "
        + "cover it", "unsat", List.of(declareX, defineX, guard, "(assert (bvuge " + absBits
            + " " + bv64(Double.doubleToRawLongBits(Math.scalb(1.0, 52))) + "))"));
    fresh(out, "d2l magic: the guard admits -0.0, 2^51 and -2^51", "sat",
        List.of(declareX, defineX, guard, "(assert (or (= bx "
            + bv64(Double.doubleToRawLongBits(-0.0)) + ") (= bx "
            + bv64(Double.doubleToRawLongBits(0x1p51)) + ") (= bx "
            + bv64(Double.doubleToRawLongBits(-0x1p51)) + ")))"));
    fresh(out, "d2l magic: the guard declines NaN and both infinities", "unsat",
        List.of("(declare-const x Float64)", "(assert (fp.leq (fp.abs x) " + guardBits + "))",
            "(assert (or (fp.isNaN x) (fp.isInfinite x)))"));
    // Past the window the form is wrong, with no guard; one double inside the failure it is not.
    for (double past : new double[] {0x1.0000000000002p+51, -0x1.0000000000001p+51,
        0x1.0000000000001p+51}) {
      boolean wrong = past != 0x1.0000000000001p+51;
      fresh(out, "d2l magic: at " + Double.toHexString(past) + " the form is "
          + (wrong ? "not" : "still") + " (long) x", wrong ? "sat" : "unsat",
          d2lBody(false, "(assert (= bx " + bv64(Double.doubleToRawLongBits(past)) + "))",
              differsFromCast));
    }
    // Each step is needed, shown on [1, 2), which holds a witness for each.
    String[] mutations = {"without the step toward zero", "with 0 for the 1 of s | 1",
        "without the zero test", "without the sign test"};
    boolean[] steps = {false, true, true, true};
    long[] ones = {1L, 0L, 1L, 1L};
    boolean[] zeroTests = {true, true, false, true};
    boolean[] signTests = {true, true, true, false};
    for (int i = 0; i < mutations.length; i++) {
      fresh(out, "d2l magic: " + mutations[i] + " it is not (long) x", "sat", d2lBody(true,
          binade(absBits, 0), "(assert (not (= " + d2lForm(zeroTests[i], signTests[i], ones[i],
              steps[i]) + " ((_ fp.to_sbv 64) RTZ x))))"));
    }
    // F2L: the guard on a float is the guard on its double, and the double has its truncation.
    String widen = "((_ to_fp 11 53) RNE f)";
    String floatGuard = "(and (fp.geq f ((_ to_fp 8 24) " + bv32(Float.floatToRawIntBits(
        (float) -RTO_MAGIC_WINDOW)) + ")) (fp.leq f ((_ to_fp 8 24) " + bv32(
            Float.floatToRawIntBits((float) RTO_MAGIC_WINDOW)) + ")))";
    String doubleGuard = "(and (fp.geq " + widen + " " + toFp((double) -RTO_MAGIC_WINDOW)
        + ") (fp.leq " + widen + " " + guardBits + "))";
    fresh(out, "f2l magic: the guard on a float is the guard on its double, for every float",
        "unsat", List.of("(declare-const f Float32)", "(assert (not (= " + floatGuard + " "
            + doubleGuard + ")))"));
    fresh(out, "f2l magic: inside the guard (long) f is (long) of the double of f", "unsat",
        List.of("(declare-const f Float32)", "(assert " + floatGuard + ")", "(assert (not (= "
            + "((_ fp.to_sbv 64) RTZ f) ((_ fp.to_sbv 64) RTZ " + widen + "))))"));
    // The sequence at sample doubles against what the JVM computes, so the encoding of bits is
    // pinned to Java's own cast.
    var pins = new StringBuilder();
    for (double sample : new double[] {0.0, -0.0, 0.7, -0.7, 1.0, -1.0, 1.5, -1.5, 2.5, -2.5,
        4.9E-324, -4.9E-324, 0x1.fffffffffffffp-1, -0x1.fffffffffffffp-1, 123456.789,
        -123456.789, 0x1.fffffffffffffp+50, -0x1.fffffffffffffp+50, 0x1p51, -0x1p51}) {
      pins.append("(and (= bx ").append(bv64(Double.doubleToRawLongBits(sample)))
          .append(") (not (= ").append(d2lForm(true, true, 1L, true)).append(' ')
          .append(bv64((long) sample)).append(")))\n");
    }
    fresh(out, "d2l magic: at sample doubles, the signed zeros, a subnormal and ties among "
        + "them, the form is the JVM's (long) x", "unsat",
        d2lBody(false, "(assert (or " + pins + "))"));
  }

  /** {@code |x|}'s bits in {@code [2^j, 2^(j+1))}, for {@code absBits} the bits of {@code |x|}. */
  private static String binade(String absBits, int j) {
    return "(assert (and (bvuge " + absBits + " "
        + bv64(Double.doubleToRawLongBits(Math.scalb(1.0, j))) + ") (bvult " + absBits + " "
        + bv64(Double.doubleToRawLongBits(Math.scalb(1.0, j + 1))) + ")))";
  }

  /** A bit-vector literal of 32 bits. */
  private static String bv32(int v) {
    return String.format("#x%08X", v);
  }

  /**
   * The lines of a check over {@code x}: {@code bx} its bits, {@code br} those of {@code r + M}
   * and {@code bd} those of {@code x - r}, each equal to its double, {@code x} no NaN and, with
   * {@code guard}, {@code |x| <= 2^51}; then {@code extra}.
   */
  private static List<String> d2lBody(boolean guard, String... extra) {
    var lines = new ArrayList<String>();
    lines.add("(declare-const bx (_ BitVec 64))");
    lines.add("(declare-const br (_ BitVec 64))");
    lines.add("(declare-const bd (_ BitVec 64))");
    lines.add("(define-fun x () Float64 ((_ to_fp 11 53) bx))");
    lines.add("(assert (not (fp.isNaN x)))");
    if (guard) {
      lines.add("(assert (fp.leq (fp.abs x) " + toFp((double) RTO_MAGIC_WINDOW) + "))");
    }
    lines.add("(define-fun r () Float64 (fp.sub RNE (fp.add RNE x rto.M) rto.M))");
    lines.add("(assert (= (rto.bitsToDouble br) (fp.add RNE r rto.M)))");
    lines.add("(assert (= (rto.bitsToDouble bd) (fp.sub RNE x r)))");
    lines.addAll(List.of(extra));
    return lines;
  }

  /**
   * {@code emitTruncatedMagic}'s answer over the lines of {@link #d2lBody}, each of its steps
   * optional and the {@code 1} of {@code s | 1} a parameter, so that a check can refute a step
   * left out.
   */
  private static String d2lForm(boolean zeroTest, boolean signTest, long one, boolean step) {
    String max = bv64(Long.MAX_VALUE);
    String top = bv64(Long.SIZE - 1);
    String l = "(bvsub br " + bv64(RTO_MAGIC_BITS) + ")";
    String nz = "(bvneg (bvlshr (bvadd (bvand bd " + max + ") " + max + ") " + top + "))";
    String differ = "(bvneg (bvlshr (bvxor bd bx) " + top + "))";
    String mask = zeroTest && signTest ? "(bvand " + nz + " " + differ + ")"
        : zeroTest ? nz : signTest ? differ : bv64(-1);
    String s = "(bvor (bvneg (bvlshr bx " + top + ")) " + bv64(one) + ")";
    return step ? "(bvsub " + l + " (bvand " + s + " " + mask + "))" : l;
  }

  /**
   * A check in a context of its own: {@code (reset)}, the logic and {@link #RTO_DEFS}, then the
   * body, in place of {@link #check}'s {@code push} and {@code pop}. Z3 takes its incremental core
   * once a file pushes, where one 64-bit {@code fp.sub} costs it seconds; a context that never
   * pushed bit-blasts the same check in a fraction of one (VARKA-343.md 3.3).
   */
  private static void fresh(StringBuilder out, String what, String expect, List<String> body) {
    fresh(out, what, expect, RTO_DEFS, body);
  }

  /** {@link #fresh} with {@code defs} restated after the reset in place of {@link #RTO_DEFS}. */
  private static void fresh(StringBuilder out, String what, String expect, String defs,
      List<String> body) {
    out.append("\n(echo \"").append(what).append(": expect ").append(expect).append("\")\n");
    out.append("(reset)\n(set-logic ALL)\n").append(defs).append('\n');
    for (String line : body) {
      out.append(line).append('\n');
    }
    out.append("(check-sat)\n");
  }

  /** A double constant as an SMT-LIB {@code Float64}, from its bits. */
  private static String toFp(double x) {
    return "((_ to_fp 11 53) " + bv64(Double.doubleToRawLongBits(x)) + ")";
  }

  /** The windowed L2F's test over {@code v}: {@code (v + bias) >>> shift}. */
  private static String windowTest(long bias, int shift) {
    return "(bvlshr (bvadd v " + bv64(bias) + ") " + bv64(shift) + ")";
  }

  /** {@code 2^52} as an integer, the small arm's bound and the low part's offset. */
  private static long p52Int() {
    return 1L << RTO_SMALL_BITS;
  }

  /** The xor split's {@code d} over {@code v}, with its high word's magic bits and its bias. */
  private static String xorSplit(long hiMagicBits, double bias) {
    return "(fp.add RNE (fp.sub RNE (rto.bitsToDouble (bvxor (bvlshr v " + bv64(32) + ") "
        + bv64(hiMagicBits) + ")) " + toFp(bias) + ") (rto.bitsToDouble (bvor (bvand v "
        + bv64(0xFFFFFFFFL) + ") " + bv64(Double.doubleToRawLongBits(RTO_P52)) + ")))";
  }

  /** Part 343b1's {@code sel}: all ones where {@code m >>> small != 0}, for every {@code m}. */
  private static String shiftsSel(String m, int small) {
    return "(bvneg (bvlshr (bvadd (bvlshr " + m + " " + bv64(small) + ") "
        + bv64(Long.MAX_VALUE) + ") " + bv64(63) + "))";
  }

  /** The default {@code sel}, {@code ((m - 2^52) >>> 63) - 1}. */
  private static String subSel(String m) {
    return "(bvsub (bvlshr (bvsub " + m + " " + bv64(p52Int()) + ") " + bv64(63) + ") "
        + bv64(1) + ")";
  }

  /** The split's {@code d = dh + dl} over {@code v}, with its two magic constants' bits. */
  private static String split(long mb, long loMagic) {
    return "(fp.add RNE (fp.mul RNE (fp.sub RNE (rto.bitsToDouble (bvadd (bvashr v " + bv64(32)
        + ") " + bv64(mb) + ")) rto.M) rto.P32) (fp.sub RNE (rto.bitsToDouble (bvor (bvand v "
        + bv64(0xFFFFFFFFL) + ") " + bv64(loMagic) + ")) rto.P52))";
  }

  /** {@code (v >> shift) * 2^32 + (v & 0xFFFFFFFF)} over 66 bits, which cannot wrap. */
  private static String splitSum(int shift) {
    return "(bvadd (bvshl ((_ sign_extend 2) (bvashr v " + bv64(shift) + ")) (_ bv32 66)) "
        + "((_ zero_extend 2) (bvand v " + bv64(0xFFFFFFFFL) + ")))";
  }

  /** {@code m}'s bits from {@code 2^bits} up. */
  private static String highBits(String m, int bits) {
    return "((_ extract 63 " + bits + ") " + m + ")";
  }

  /** A bit-vector literal of {@code n} zero bits. */
  private static String zeros(int n) {
    return "#b" + "0".repeat(n);
  }

  /** {@code m} in {@code [2^j, 2^(j+1))}, by its bits from {@code 2^j} up. */
  private static String inBinade(String m, int j) {
    return "(assert (= " + highBits(m, j) + " #b" + "0".repeat(63 - j) + "1))";
  }

  /** {@code (m >>> shift) | sticky}: {@code m} rounded to odd at the bit {@code 2^shift}. */
  private static String toOdd(String m, int shift, boolean sticky) {
    String bit = sticky ? "(ite (= ((_ extract " + (shift - 1) + " 0) " + m + ") " + zeros(shift)
        + ") " + bv64(0) + " " + bv64(1) + ")" : bv64(0);
    return "(bvor (bvlshr " + m + " " + bv64(shift) + ") " + bit + ")";
  }

  /** The emitted {@code (m >>> k) | (((m & low) + low) >>> k)}, {@code low} the bits cut. */
  private static String emittedToOdd(int k) {
    String low = bv64((1L << k) - 1);
    return "(bvor (bvlshr m " + bv64(k) + ") (bvlshr (bvadd (bvand m " + low + ") " + low
        + ") " + bv64(k) + "))";
  }

  /**
   * The {@code L2F} form's float of the magnitude {@code m}, as the emitter computes it
   * ({@code VarkaConversionLowering}): {@code sel} all ones where {@code m >>> small != 0}, there
   * {@code m} rounded to odd at {@code 2^shift} (truncated alone without {@code sticky}), and the
   * magic number whose ulp is {@code 2^shift} there and 1 elsewhere, then {@code D2F}.
   */
  private static String l2fForm(int shift, int small, boolean sticky, long p52) {
    String sel = shiftsSel("m", small);
    String odd = sticky ? emittedToOdd(shift) : "(bvlshr m " + bv64(shift) + ")";
    String t = "(bvxor m (bvand (bvxor m " + odd + ") " + sel + "))";
    String p = "(bvadd " + bv64(p52) + " (bvand " + sel + " " + bv64((long) shift << 52) + "))";
    return "((_ to_fp 8 24) RNE (fp.sub RNE (rto.bitsToDouble (bvor " + t + " " + p + ")) "
        + "(rto.bitsToDouble " + p + ")))";
  }

  // -----------------------------------------------------------------------------------------
  // The interval products and quotients' HALF_UP by a floating factor (VARKA-342).
  // -----------------------------------------------------------------------------------------

  /** A double literal, by its bits. */
  private static String f64(double d) {
    return "((_ to_fp 11 53) " + bv64(Double.doubleToRawLongBits(d)) + ")";
  }

  /**
   * Guava 33.6.0's {@code DoubleMath.roundIntermediate(p, HALF_UP)}, the value whose truncation
   * is the answer, and the two forms of the plan at {@code w} bits: {@code t} the truncation,
   * {@code f = p - (double) t}, the bump of the tie away from zero.
   */
  private static String halfUpDefs(int w) {
    String one = "(_ bv1 " + w + ")";
    String minusOne = "(bvneg " + one + ")";
    return "(define-fun hu.guava ((p Float64)) Float64 (let ((z (fp.roundToIntegral RNE p)))\n"
        + "  (ite (fp.eq (fp.abs (fp.sub RNE p z)) " + f64(0.5) + ")\n"
        + "    (fp.add RNE p (ite (fp.isNegative p) " + f64(-0.5) + " " + f64(0.5) + ")) z)))\n"
        + "(define-fun hu.t ((p Float64)) (_ BitVec " + w + ") ((_ fp.to_sbv " + w + ") RTZ p))\n"
        + "(define-fun hu.f ((p Float64)) Float64 (fp.sub RNE p ((_ to_fp 11 53) RNE (hu.t p))))\n"
        + "(define-fun hu.form ((p Float64) (strict Bool)) (_ BitVec " + w + ") (bvadd (hu.t p)\n"
        + "  (ite (ite strict (fp.gt (hu.f p) " + f64(0.5) + ") (fp.geq (hu.f p) " + f64(0.5)
        + ")) " + one + "\n"
        + "    (ite (ite strict (fp.lt (hu.f p) " + f64(-0.5) + ") (fp.leq (hu.f p) "
        + f64(-0.5) + ")) " + minusOne + " (_ bv0 " + w + ")))))\n"
        + "(define-fun hu.answer ((p Float64)) (_ BitVec " + w + ") ((_ fp.to_sbv " + w
        + ") RTZ (hu.guava p)))\n"
        + "(define-fun hu.finite ((p Float64)) Bool (not (or (fp.isNaN p) (fp.isInfinite p))))";
  }

  /** The guard {@code [lo, hi]}: false at a NaN, as every IEEE compare is. */
  private static String inGuard(String p, double lo, double hi) {
    return "(and (fp.geq " + p + " " + f64(lo) + ") (fp.leq " + p + " " + f64(hi) + "))";
  }

  /**
   * A pinned cell of the long: Spark's answer to the micros {@code m} times {@code x}, or null
   * where Spark raises.
   */
  private record LongCell(long m, double x, Long answer) {
  }

  /**
   * {@code fp_half_up.smt2}: the HALF_UP rounding of {@code VARKA-342.md} 2.4, by which
   * {@code ym * x}, {@code ym / x}, {@code dt * x} and {@code dt / x} round the double product or
   * quotient {@code p} to the interval's int or long, is Guava's {@code roundToInt} and
   * {@code roundToLong} for every double inside each guard, and the guard holds exactly the
   * doubles Guava answers rather than raises on, over SMT-LIB's floating-point theory.
   */
  static String fpHalfUp() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The HALF_UP rounding of the interval products and quotients by a floating factor
        ; (VARKA-342.md 2.4). Spark answers ym * x as DoubleMath.roundToInt(m * (double) x, HALF_UP)
        ; and dt * x as roundToLong, the quotients the same over m / (double) x. Guava 33.6.0's
        ; roundIntermediate raises on NaN and the infinities, takes z = rint(p) and, where
        ; |p - z| = 0.5, p + copySign(0.5, p) instead; roundToInt then raises unless
        ; z > -2^31 - 1 and z < 2^31, roundToLong unless -2^63 - z < 1 and z < 2^63, and each
        ; answers z truncated. The plan's form, over the double p as the kernel computes it:
        ;
        ;   g = GuardedRange(p, lo, hi)          the batch declined where a lane is outside
        ;   t = (int) g  or  (long) g             D2I or D2L, the truncation
        ;   f = g - (double) t                    the fractional part
        ;   r = t + (f >= 0.5 ? 1 : f <= -0.5 ? -1 : 0)
        ;
        ; with [lo, hi] inclusive: for the int nextUp(-2^31 - 0.5) to nextDown(2^31 - 0.5), for
        ; the long -2^63 to nextDown(2^63). The claims, per type: the guard holds exactly the
        ; doubles Guava answers, so a lane it raises on, a NaN and the infinities among them,
        ; declines its batch; inside the guard r is Guava's answer; and f is zero wherever
        ; |p| >= 2^52, where a double has no fraction. The sat checks: each guard one double wider
        ; at either end, and the tie taken by > 0.5 rather than >= 0.5, are wrong. The pinned
        ; cells are the ties and the products row 103's admission check ran against Spark
        ; (results/VARKA-103-admission.txt, item 7): the long rounded to a double before the
        ; multiply, and the long's ends, where MAX - 511 rounds to 2^63 and raises.
        ;
        ; Each check runs after a (reset), as in round_to_odd.smt2, for the same reason: Z3's
        ; incremental core is slow on 64-bit floating point. Nothing here uses java.smt2.
        """);
    out.append(rendered("ALL"));
    String p = "(declare-const p Float64)";
    // The guards' bounds are the lowering's own, from the class that builds it (scaledHalfUp).
    double longLo = VarkaIntervalCompiler.HALF_UP_LONG_LO;
    double longHi = VarkaIntervalCompiler.HALF_UP_LONG_HI;
    halfUpChecks(out, "ym", 32, VarkaIntervalCompiler.HALF_UP_INT_LO,
        VarkaIntervalCompiler.HALF_UP_INT_HI,
        "(and (fp.gt z " + f64(-0x1p31 - 1.0) + ") (fp.lt z " + f64(0x1p31) + "))");
    halfUpChecks(out, "dt", 64, longLo, longHi,
        "(and (fp.lt (fp.sub RNE " + f64(-0x1p63) + " z) " + f64(1.0) + ") (fp.lt z "
            + f64(0x1p63) + "))");
    String defs = halfUpDefs(32);
    // The ties and an end of the int, as values of r.
    double[][] intCells = {{0.5, 1}, {-0.5, -1}, {2.5, 3}, {-2.5, -3},
        {0x1p31 - 1.5, 0x1p31 - 1}, {-0x1p31 - 0.25, -0x1p31}, {0.49999999999999994, 0}};
    for (double[] c : intCells) {
      fresh(out, "ym: at p = " + c[0] + " the form answers " + (long) c[1], "unsat", defs,
          List.of(p, "(assert (= p " + f64(c[0]) + "))",
              "(assert (not (= (hu.form p false) " + bv((int) c[1]) + ")))"));
    }
    defs = halfUpDefs(64);
    // Row 103's cells: the micros as Spark converts them, times the factor; a null answer is
    // Guava's raise, so p is outside the guard.
    long max = Long.MAX_VALUE;
    long min = Long.MIN_VALUE;
    long p53 = 1L << 53;
    var longCells = List.of(new LongCell(p53 + 1, 0.5, p53 >> 1),
        new LongCell(p53 - 1, 0.5, p53 >> 1), new LongCell(-(p53 - 1), 0.5, -(p53 >> 1)),
        new LongCell(p53 + 1, 1.0, p53), new LongCell(5L, 0.5, 3L), new LongCell(-5L, 0.5, -3L),
        new LongCell(min, 1.0, min), new LongCell(max, -1.0, min),
        new LongCell(max - 512, 1.0, max - 1023), new LongCell(min, 0.5, min / 2),
        new LongCell(max, 1.0, null), new LongCell(min, -1.0, null),
        new LongCell(max - 511, 1.0, null));
    String inLongGuard = inGuard("p", longLo, longHi);
    for (LongCell c : longCells) {
      String product = "(fp.mul RNE ((_ to_fp 11 53) RNE " + bv64(c.m()) + ") " + f64(c.x())
          + ")";
      String claim = c.answer() == null
          ? "(assert " + inLongGuard + ")"
          : "(assert (not (and " + inLongGuard + " (= (hu.form p false) " + bv64(c.answer())
              + "))))";
      fresh(out, "dt: " + c.m() + " * " + c.x() + (c.answer() == null ? " is outside the "
          + "guard, where Spark raises" : " answers " + c.answer()), "unsat", defs,
          List.of(p, "(assert (= p " + product + "))", claim));
    }
    return out.toString();
  }

  /** The guard and the form at {@code w} bits against Guava, {@code rangeOk} its check of z. */
  private static void halfUpChecks(StringBuilder out, String type, int w, double lo, double hi,
      String rangeOk) {
    String defs = halfUpDefs(w);
    String p = "(declare-const p Float64)";
    String guavaAnswers = "(and (hu.finite p) (let ((z (hu.guava p))) " + rangeOk + "))";
    fresh(out, type + ": the guard [" + lo + ", " + hi + "] holds exactly the doubles Guava "
        + "answers rather than raises on", "unsat", defs,
        List.of(p, "(assert (not (= " + inGuard("p", lo, hi) + " " + guavaAnswers + ")))"));
    // Stated whole, the claim is past the per-check limit under both solvers, and so is the
    // range past 2^52 in one check under cvc5; per binade of |p| Z3's checks take seconds, and
    // cvc5's slowest the nightly's longer limit (VARKA-342.md 5.2).
    String same = "(assert (not (= (hu.form p false) (hu.answer p))))";
    String guarded = "(assert " + inGuard("p", lo, hi) + ")";
    fresh(out, type + ": inside the guard t + bump is Guava's HALF_UP where |p| < 0.5", "unsat",
        defs, List.of(p, guarded, "(assert (fp.lt (fp.abs p) " + f64(0.5) + "))", same));
    for (int k = -1; k <= Math.getExponent(Math.max(-lo, hi)); k++) {
      fresh(out, type + ": inside the guard t + bump is Guava's HALF_UP where |p| is in [2^" + k
          + ", 2^" + (k + 1) + ")", "unsat", defs, List.of(p, guarded,
              "(assert (fp.geq (fp.abs p) " + f64(Math.scalb(1.0, k)) + "))",
              "(assert (fp.lt (fp.abs p) " + f64(Math.scalb(1.0, k + 1)) + "))", same));
    }
    // The int's guard ends below 2^52, where the check would hold vacuously.
    if (Math.getExponent(Math.max(-lo, hi)) >= 52) {
      fresh(out, type + ": inside the guard f is zero wherever |p| >= 2^52", "unsat", defs,
          List.of(p, guarded,
              "(assert (fp.geq (fp.abs p) " + f64(0x1p52) + "))",
              "(assert (not (fp.isZero (hu.f p))))"));
    }
    fresh(out, type + ": the guard one double lower at its low end admits a double Guava raises "
        + "on", "sat", defs, List.of(p,
            "(assert (not (= " + inGuard("p", Math.nextDown(lo), hi) + " " + guavaAnswers
                + ")))"));
    fresh(out, type + ": the guard one double higher at its high end admits a double Guava "
        + "raises on", "sat", defs, List.of(p,
            "(assert (not (= " + inGuard("p", lo, Math.nextUp(hi)) + " " + guavaAnswers + ")))"));
    // Over [2, 4), which holds the tie 2.5: cvc5 finds no witness over the whole guard of the
    // long within the per-check limit.
    fresh(out, type + ": with the tie taken by f > 0.5 rather than f >= 0.5 the form is wrong "
        + "on [2, 4)", "sat", defs, List.of(p, "(assert (fp.geq p " + f64(2.0) + "))",
            "(assert (fp.lt p " + f64(4.0) + "))",
            "(assert (not (= (hu.form p true) (hu.answer p))))"));
  }

  // -----------------------------------------------------------------------------------------
  // The integral rounding on the int lane (VARKA-344).
  // -----------------------------------------------------------------------------------------

  /** A mode of the integral rounding, with its specification's name and Spark's function. */
  private record Rounding(RoundingMode mode, String spec, String fn) {}

  private static final List<Rounding> ROUNDINGS = List.of(
      new Rounding(RoundingMode.HALF_UP, "rnd.half.up", "round"),
      new Rounding(RoundingMode.HALF_EVEN, "rnd.half.even", "bround"),
      new Rounding(RoundingMode.DOWN, "rnd.down", "truncate"));

  /**
   * {@code int_round.smt2}: {@code VarkaRoundingCompiler}'s rounding at scale {@code -k} on the
   * int lane is Spark's {@code BigDecimal.setScale(-k, mode).intValue()} for every int, every
   * value is 0 past {@link VarkaRoundingCompiler#digits}, and the ANSI guard of each type, scale
   * and mode, rendered from {@link VarkaRoundingCompiler#window}, holds exactly the operands
   * whose rounding fits the type.
   */
  static String intRound() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The integral rounding at scale -k on the int lane (VARKA-344), round, bround and
        ; truncate over TINYINT, SMALLINT and INT, is Spark's
        ; BigDecimal.setScale(-k, HALF_UP | HALF_EVEN | DOWN).intValue() for every int. What
        ; VarkaRoundingCompiler.remainderForm emits, per lane, for 1 <= k <= 9, d = 10^k,
        ; h = d / 2, every operation the int lane's wrapping one:
        ;
        ;   q0 = x / d                     ConstDivide, Java's truncating division
        ;   r  = x - q0 * d                x's sign, |r| < d
        ;   q  = q0 + [up] - [down]        HALF_UP:   up = r >= h, down = r <= -h
        ;                                  HALF_EVEN: up = r + (q0 & 1) > h,
        ;                                             down = r - (q0 & 1) < -h
        ;   out = q * d                    DOWN:      out = q0 * d
        ;
        ; A TINYINT or SMALLINT operand is widened to the int lane first and the answer narrowed
        ; back to its low 8 or 16 bits; 2^8 and 2^16 divide 2^32, so the low bits of the int
        ; answer are those of the exact rounding, byteValue()'s and shortValue()'s. Past the
        ; type's digits (k > 2, 4 and 9) every value rounds to 0 and the answer is x * 0.
        ;
        ; The specification is the rounding in unbounded integers: |x| divided by d, raised by
        ; one past the half (HALF_UP at it too, HALF_EVEN at it for an odd quotient), the sign
        ; put back, times d; intValue() is its low 32 bits, jint.wrap. It is pinned to BigDecimal
        ; at sample values. The division by each 10^k, Java's x / d here, is proven exact for
        ; the multiply-high form in int_mulhi_divide.smt2; the conversion form, the option's
        ; reference arm, is exact for every int whatever the divisor.
        ;
        ; Under ANSI the kernel guards the operand to the window VarkaRoundingCompiler.window
        ; bisects over BigDecimal: inside it the rounding fits the type, one past either end it
        ; does not, and where no window is rendered every operand of the type fits. The sat
        ; checks show the statement tells the forms apart: bround's steps are not round, and
        ; bround without the odd test is not bround. Every product is by a constant, so the file
        ; is linear; under QF_NIA cvc5 answers unknown on bround's checks, and under ALL it
        ; decides them in milliseconds.
        """);
    out.append(rendered("ALL"));
    out.append("""

        (define-fun rnd.half.up ((x Int) (d Int)) Int
          (let ((m (+ (div (abs x) d) (ite (>= (* 2 (mod (abs x) d)) d) 1 0))))
            (ite (< x 0) (- (* m d)) (* m d))))
        (define-fun rnd.half.even ((x Int) (d Int)) Int
          (let ((q (div (abs x) d)) (r2 (* 2 (mod (abs x) d))))
            (let ((m (+ q (ite (or (> r2 d) (and (= r2 d) (= (mod q 2) 1))) 1 0))))
              (ite (< x 0) (- (* m d)) (* m d)))))
        (define-fun rnd.down ((x Int) (d Int)) Int
          (let ((m (div (abs x) d)))
            (ite (< x 0) (- (* m d)) (* m d))))

        (define-fun form.half.up ((x Int) (d Int) (h Int)) Int
          (let ((q0 (jint.div x d)))
            (let ((r (jint.sub x (jint.mul q0 d))))
              (jint.mul (jint.sub (jint.add q0 (ite (>= r h) 1 0)) (ite (<= r (- h)) 1 0)) d))))
        (define-fun form.half.even ((x Int) (d Int) (h Int)) Int
          (let ((q0 (jint.div x d)))
            (let ((r (jint.sub x (jint.mul q0 d))) (odd (jint.and.low q0 2)))
              (jint.mul (jint.sub (jint.add q0 (ite (> (jint.add r odd) h) 1 0))
                  (ite (< (jint.sub r odd) (- h)) 1 0)) d))))
        (define-fun form.down ((x Int) (d Int) (h Int)) Int
          (jint.mul (jint.div x d) d))
        ; bround without the odd test, for a sat check.
        (define-fun form.no.odd ((x Int) (d Int) (h Int)) Int
          (let ((q0 (jint.div x d)))
            (let ((r (jint.sub x (jint.mul q0 d))))
              (jint.mul (jint.sub (jint.add q0 (ite (> r h) 1 0)) (ite (< r (- h)) 1 0)) d))))
        """);
    String x = "(declare-const x Int)\n(assert (jint.in x))";
    for (int k = 1; k <= 9; k++) {
      int d = BigInteger.TEN.pow(k).intValueExact();
      for (Rounding m : ROUNDINGS) {
        String form = m.spec().replace("rnd.", "form.");
        check(out, "k = " + k + ": " + m.fn() + "'s steps are the rounding wrapped, "
            + "for every int", "unsat", List.of(x, "(assert (not (= (" + form + " x " + d + " "
                + d / 2 + ") (jint.wrap (" + m.spec() + " x " + d + ")))))"));
      }
    }
    check(out, "k = 1: bround's steps in round's place are not round", "sat", List.of(x,
        "(assert (not (= (form.half.even x 10 5) (jint.wrap (rnd.half.up x 10)))))"));
    check(out, "k = 1: bround without the odd test is not bround", "sat", List.of(x,
        "(assert (not (= (form.no.odd x 10 5) (jint.wrap (rnd.half.even x 10)))))"));
    for (VarkaVectorIR.LaneType lane : List.of(VarkaVectorIR.LaneType.BYTE,
        VarkaVectorIR.LaneType.SHORT, VarkaVectorIR.LaneType.INT)) {
      VarkaTypes.IntegralRange type = VarkaTypes.integralRange(lane);
      String in = "(declare-const x Int)\n(assert (and (<= " + lit(type.min()) + " x) (<= x "
          + type.max() + ")))";
      int digits = VarkaRoundingCompiler.digits(lane);
      for (Rounding m : ROUNDINGS) {
        String zero = "(" + m.spec() + " x " + BigInteger.TEN.pow(digits + 1) + ")";
        check(out, lane + ", k = " + (digits + 1) + ": " + m.fn() + " is 0 for every "
            + "value, as at every larger k", "unsat", List.of(in, "(assert (not (= " + zero
                + " 0)))"));
        for (int k = 1; k <= digits; k++) {
          ansiWindow(out, lane, type, k, m);
        }
      }
    }
    int[] pins = {15, -15, 25, -25, 35, 1234567895, -1234567895, 2147483645, Integer.MAX_VALUE,
        Integer.MIN_VALUE};
    for (Rounding m : ROUNDINGS) {
      for (int k : new int[] {1, 3, 9}) {
        var v = new StringBuilder();
        for (int p : pins) {
          int want = BigDecimal.valueOf(p).setScale(-k, m.mode()).intValue();
          v.append("\n  (= (jint.wrap (").append(m.spec()).append(' ').append(lit(p))
              .append(' ').append(BigInteger.TEN.pow(k)).append(")) ").append(lit(want))
              .append(')');
        }
        check(out, "the specification of " + m.fn() + " at k = " + k + " is "
            + "BigDecimal's at sample values", "unsat",
            List.of("(assert (not (and" + v + ")))"));
      }
    }
    return out.toString();
  }

  /**
   * {@code long_round.smt2}: {@code VarkaRoundingCompiler}'s rounding of a {@code BIGINT} at a
   * negative scale is Spark's {@code BigDecimal.setScale(-k, mode).longValue()} for every long
   * its guard admits, with the guard's ends, the division's stated bound and ANSI's windows
   * rendered from the compiler's own methods (VARKA-344, part 344a3).
   */
  static String longRound() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The integral rounding of a BIGINT at scale -k (VARKA-344, part 344a3), round, bround
        ; and truncate, is Spark's BigDecimal.setScale(-k, HALF_UP | HALF_EVEN | DOWN).longValue()
        ; for every long its guard admits. What VarkaRoundingCompiler.preShiftForm emits, per
        ; lane, for 1 <= k <= 18, d = 10^k, h = d / 2, every operation the long lane's wrapping
        ; one:
        ;
        ;   guard  x in [lo, hi]           GuardedRange: the pre-shift's window, narrowed by
        ;                                  ANSI's tails; a batch with a lane outside declines
        ;   s  = x >> 63                   0 or -1
        ;   a  = (x ^ s) - s               |x|, Long.MIN_VALUE giving itself
        ;   t  = a >>> k                   floor(|x| / 2^k), a read unsigned
        ;   Q  = t / 5^k                   ConstDivide, told t < preShiftBound(k, lo, hi)
        ;   r  = a - Q * d                 the magnitude's remainder, in [0, d)
        ;   M  = (Q + [up]) * d            HALF_UP:   up = r >= h
        ;                                  HALF_EVEN: up = r + (Q & 1) > h
        ;                                  DOWN:      M = Q * d
        ;   out = M * (s | 1)              the sign put back, s | 1 being 1 or -1
        ;
        ; At k = 19, 10^19 is past the long range: q0 = 0, r = x, and out is q times 10^19
        ; wrapped, q = [x >= h] - [x <= -h] (or > and <), h = 5 * 10^18; DOWN is x * 0, and so is
        ; every mode from k = 20.
        ;
        ; The specification is the rounding in unbounded integers: the magnitude |x| divided by
        ; d, raised by one past the half (HALF_UP at it too, HALF_EVEN at it for an odd
        ; quotient), the sign put back, times d; longValue() is its low 64 bits, jlong.wrap. It
        ; is pinned to BigDecimal at sample values. The division itself is not proven here:
        ; round_divide.smt2 proves the ConstDivide exact by each 5^k for every dividend under
        ; the bound the pre-shift's own guard gives, and these checks take Q as the exact floor
        ; of a non-negative t, beside a check per scale that the guard keeps t under the bound
        ; the compiler states, which ANSI's narrower guard only lowers. So the claims split at
        ; the quotient: over the guard the pre-shift gives floor(|x| / d), and the steps after it
        ; give the rounding from that Q, over every long, Long.MIN_VALUE's wrapped magnitude
        ; included. x ^ s is written as an ite on s, which is Java's XOR for s in {0, -1}, as
        ; s | 1 is, and a first check shows s is one of them. Beside the claims: each guard's end
        ; is tight (one past it reaches the bound, or overflows ANSI's long), and the arithmetic
        ; shift in place of the logical one is wrong at Long.MIN_VALUE.
        """);
    out.append(rendered("ALL"));
    out.append("""

        (define-fun xor.sign ((v Int) (s Int)) Int (ite (= s (- 1)) (jlong.not v) v))
        (define-fun or.one ((s Int)) Int (ite (= s (- 1)) (- 1) 1))
        ; m * (s | 1) for s in {0, -1}, as the case split a check below shows it equal to.
        (define-fun times.sign ((m Int) (s Int)) Int (ite (= s (- 1)) (jlong.neg m) m))

        (define-fun rnd.half.up ((x Int) (d Int)) Int
          (let ((m (+ (div (abs x) d) (ite (>= (* 2 (mod (abs x) d)) d) 1 0))))
            (ite (< x 0) (- (* m d)) (* m d))))
        (define-fun rnd.half.even ((x Int) (d Int)) Int
          (let ((q (div (abs x) d)) (r2 (* 2 (mod (abs x) d))))
            (let ((m (+ q (ite (or (> r2 d) (and (= r2 d) (= (mod q 2) 1))) 1 0))))
              (ite (< x 0) (- (* m d)) (* m d)))))
        (define-fun rnd.down ((x Int) (d Int)) Int
          (let ((m (div (abs x) d)))
            (ite (< x 0) (- (* m d)) (* m d))))

        ; The steps after the quotient, per mode, from the magnitude a, its quotient Q and the
        ; sign s.
        (define-fun form.half.up ((a Int) (Q Int) (s Int) (d Int) (h Int)) Int
          (let ((r (jlong.sub a (jlong.mul Q d))))
            (let ((m (jlong.mul (jlong.add Q (ite (>= r h) 1 0)) d)))
              (times.sign m s))))
        (define-fun form.half.even ((a Int) (Q Int) (s Int) (d Int) (h Int)) Int
          (let ((r (jlong.sub a (jlong.mul Q d))))
            (let ((up (> (jlong.add r (jlong.and.low Q 2)) h)))
              (let ((m (jlong.mul (jlong.add Q (ite up 1 0)) d)))
                (times.sign m s)))))
        (define-fun form.down ((a Int) (Q Int) (s Int) (d Int) (h Int)) Int
          (times.sign (jlong.mul Q d) s))
        """);
    String x = "(declare-const x Int)\n(assert (jlong.in x))";
    check(out, "s = x >> 63 is 0 or -1 for every long", "unsat",
        List.of(x, "(assert (not (or (= (jlong.shr x 63) 0) (= (jlong.shr x 63) (- 1)))))"));
    check(out, "m * (s | 1) is times.sign for every long m and s in {0, -1}", "unsat",
        List.of("(declare-const m Int) (declare-const s Int)",
            "(assert (and (jlong.in m) (or (= s 0) (= s (- 1)))))",
            "(assert (not (= (jlong.mul m (or.one s)) (times.sign m s))))"));
    for (int k = 1; k <= 18; k++) {
      long[] g = VarkaRoundingCompiler.preShiftGuard(k);
      long bound = VarkaRoundingCompiler.preShiftBound(k, g[0], g[1]);
      long five = BigInteger.valueOf(5).pow(k).longValueExact();
      long d = BigInteger.TEN.pow(k).longValueExact();
      String in = "(assert (and (<= " + lit(g[0]) + " x) (<= x " + lit(g[1]) + ")))";
      String shift = preShift("jlong.ushr", k);
      String window = k >= 12 ? "every long" : "[" + g[0] + ", " + g[1] + "]";
      check(out, "k = " + k + ": over " + window + " the dividend a >>> k lies in [0, " + bound
          + "), the bound the division is told, at most 2^52", "unsat",
          List.of(x, in, shift, "(assert (not (and (<= 0 t) (< t " + bound + ") (<= " + bound
              + " " + VarkaDivisionNodes.ConstDivide.EXACT_DIVIDEND_BOUND + "))))"));
      check(out, "k = " + k + ": over " + window + " Q = (a >>> k) / " + five
          + " is |x| / 10^" + k, "unsat",
          List.of(x, in, shift, "(declare-const Q Int)", "(assert (= Q (div t " + five + ")))",
              "(assert (not (= Q (div (abs x) " + d + "))))"));
      if (k < 12) {
        long past = k == 11 ? Long.MIN_VALUE : g[1] + 1;
        check(out, "k = " + k + ": and at x = " + past + ", one past the guard, the dividend "
            + "reaches 2^52", "sat", List.of(x, "(assert (= x " + lit(past) + "))", shift,
                "(assert (>= t " + VarkaDivisionNodes.ConstDivide.EXACT_DIVIDEND_BOUND + "))"));
      }
      for (Rounding m : ROUNDINGS) {
        // Under ANSI the guard is the pre-shift's narrowed by the mode's window, and the bound
        // the division is told is derived from the narrower range.
        Optional<VarkaTypes.IntegralRange> w =
            VarkaRoundingCompiler.window(VarkaVectorIR.LaneType.LONG, k, m.mode());
        if (w.isPresent() && (w.get().min() > g[0] || w.get().max() < g[1])) {
          long lo = Math.max(g[0], w.get().min());
          long hi = Math.min(g[1], w.get().max());
          long b = VarkaRoundingCompiler.preShiftBound(k, lo, hi);
          check(out, "k = " + k + ", ANSI " + m.fn() + ": over [" + lo + ", " + hi
              + "] the dividend lies in [0, " + b + "), the bound the division is told", "unsat",
              List.of(x, "(assert (and (<= " + lit(lo) + " x) (<= x " + lit(hi) + ")))", shift,
                  "(assert (not (and (<= 0 t) (< t " + b + "))))"));
        }
        String form = m.spec().replace("rnd.", "form.");
        check(out, "k = " + k + ": " + m.fn() + "'s steps from Q = |x| / 10^" + k
            + " are the rounding wrapped, for every long", "unsat",
            List.of(x, shift, "(declare-const Q Int)", "(assert (= Q (div (abs x) " + d + ")))",
                "(assert (not (= (" + form + " a Q s " + d + " " + (d / 2) + ") (jlong.wrap ("
                    + m.spec() + " x " + d + ")))))"));
      }
    }
    check(out, "k = 1: bround's steps in round's place are not round", "sat",
        List.of(x, preShift("jlong.ushr", 1), "(declare-const Q Int)",
            "(assert (= Q (div (abs x) 10)))",
            "(assert (not (= (form.half.even a Q s 10 5) (jlong.wrap (rnd.half.up x 10)))))"));
    check(out, "k = 12: with the arithmetic shift in place of the logical one the dividend is "
        + "negative at Long.MIN_VALUE", "sat", List.of(x, "(assert (= x jlong.MIN))",
            preShift("jlong.shr", 12), "(assert (< t 0))"));
    long h19 = VarkaRoundingCompiler.HALF_AT_19;
    long d19 = BigInteger.TEN.pow(19).longValue();
    String ten19 = BigInteger.TEN.pow(19).toString();
    check(out, "k = 19: round's sign test is the rounding wrapped, for every long", "unsat",
        List.of(x, "(assert (not (= (jlong.mul (jlong.sub (ite (>= x " + h19 + ") 1 0) (ite (<= x "
            + lit(-h19) + ") 1 0)) " + lit(d19) + ") (jlong.wrap (rnd.half.up x " + ten19
            + ")))))"));
    check(out, "k = 19: bround's sign test is the rounding wrapped, for every long", "unsat",
        List.of(x, "(assert (not (= (jlong.mul (jlong.sub (ite (> x " + h19 + ") 1 0) (ite (< x "
            + lit(-h19) + ") 1 0)) " + lit(d19) + ") (jlong.wrap (rnd.half.even x " + ten19
            + ")))))"));
    for (int k : new int[] {19, 20}) {
      for (Rounding m : ROUNDINGS) {
        if (k == 19 && m.mode() != RoundingMode.DOWN) {
          continue;
        }
        check(out, "k = " + k + ": " + m.fn() + " is x * 0 for every long", "unsat",
            List.of(x, "(assert (not (= (jlong.mul x 0) (jlong.wrap (" + m.spec() + " x "
                + BigInteger.TEN.pow(k) + ")))))"));
      }
    }
    for (int k = 1; k <= 19; k++) {
      String dk = BigInteger.TEN.pow(k).toString();
      for (Rounding m : ROUNDINGS) {
        Optional<VarkaTypes.IntegralRange> w =
            VarkaRoundingCompiler.window(VarkaVectorIR.LaneType.LONG, k, m.mode());
        if (w.isEmpty()) {
          continue;
        }
        String spec = "(" + m.spec() + " x " + dk + ")";
        check(out, "ANSI, k = " + k + ": " + m.fn() + " over [" + w.get().min() + ", "
            + w.get().max() + "] stays a long", "unsat", List.of(x, "(assert (and (<= "
                + lit(w.get().min()) + " x) (<= x " + lit(w.get().max()) + ")))",
                "(assert (not (jlong.in " + spec + ")))"));
        if (w.get().max() < Long.MAX_VALUE) {
          check(out, "ANSI, k = " + k + ": and at " + (w.get().max() + 1) + " it overflows",
              "unsat", List.of(x, "(assert (= x " + lit(w.get().max() + 1) + "))",
                  "(assert (jlong.in " + spec + "))"));
        }
        if (w.get().min() > Long.MIN_VALUE) {
          check(out, "ANSI, k = " + k + ": and at " + (w.get().min() - 1) + " it overflows",
              "unsat", List.of(x, "(assert (= x " + lit(w.get().min() - 1) + "))",
                  "(assert (jlong.in " + spec + "))"));
        }
      }
    }
    long[] pins = {15, -15, 25, -25, 35, 1234567895, -1234567895, 4999999999999999999L,
        5000000000000000000L, -5000000000000000000L, Long.MAX_VALUE, Long.MIN_VALUE};
    for (Rounding m : ROUNDINGS) {
      for (int k : new int[] {1, 3, 18, 19}) {
        var v = new StringBuilder();
        for (long p : pins) {
          long want = BigDecimal.valueOf(p).setScale(-k, m.mode()).longValue();
          v.append("\n  (= (jlong.wrap (").append(m.spec()).append(' ').append(lit(p))
              .append(' ').append(BigInteger.TEN.pow(k)).append(")) ").append(lit(want))
              .append(')');
        }
        check(out, "the specification of " + m.fn() + " at k = " + k + " is "
            + "BigDecimal's at sample values", "unsat",
            List.of("(assert (not (and" + v + ")))"));
      }
    }
    return out.toString();
  }

  /** The pre-shift over {@code x} as declared constants s, a and t, shifting with {@code op}. */
  private static String preShift(String op, int k) {
    return "(declare-const s Int) (declare-const a Int) (declare-const t Int)\n"
        + "(assert (= s (jlong.shr x 63)))\n"
        + "(assert (= a (jlong.sub (xor.sign x s) s)))\n"
        + "(assert (= t (" + op + " a " + k + ")))";
  }

  /**
   * The ANSI guard of {@code lane} at scale {@code -k}: inside the compiler's window the rounding
   * fits the type and one past each end it does not, or with no window it fits everywhere.
   */
  private static void ansiWindow(StringBuilder out, VarkaVectorIR.LaneType lane,
      VarkaTypes.IntegralRange type, int k, Rounding m) {
    String spec = "(" + m.spec() + " x " + BigInteger.TEN.pow(k) + ")";
    String fits = "(and (<= " + lit(type.min()) + " " + spec + ") (<= " + spec + " "
        + type.max() + "))";
    String what = "ANSI, " + lane + ", k = " + k + ": " + m.fn();
    Optional<VarkaTypes.IntegralRange> w = VarkaRoundingCompiler.window(lane, k, m.mode());
    long lo = w.map(VarkaTypes.IntegralRange::min).orElse(type.min());
    long hi = w.map(VarkaTypes.IntegralRange::max).orElse(type.max());
    check(out, what + " over [" + lo + ", " + hi + "] fits the type", "unsat", List.of(
        "(declare-const x Int)", "(assert (and (<= " + lit(lo) + " x) (<= x " + hi + ")))",
        "(assert (not " + fits + "))"));
    for (long past : new long[] {lo - 1, hi + 1}) {
      if (past >= type.min() && past <= type.max()) {
        check(out, what + " at " + past + ", one past the window, leaves the type", "unsat",
            List.of("(declare-const x Int)", "(assert (= x " + lit(past) + "))",
                "(assert " + fits + ")"));
      }
    }
  }

  // -----------------------------------------------------------------------------------------
  // The decimal leaf's digit check (VARKA-347).
  // -----------------------------------------------------------------------------------------

  /**
   * {@code decimal_slot.smt2}: the digit check of a {@code DecimalColumn}'s load, one unsigned
   * compare, condemns exactly the low words outside {@code [-B, B]} with {@code B = 10^p - 1},
   * the leaf's {@link VarkaLeafNodes.DecimalColumn#bound}, at every precision the leaf admits; a
   * comparand one off either way is refuted. The identity needs no more of the bound than that
   * it is a non-negative long, which the last check shows over a symbolic bound.
   */
  static String decimalSlot() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The decimal leaf's digit check (VarkaVectorWalk.emitDecimalLoad, VARKA-347). Per lane,
        ; lo the slot's low word as a long and B = 10^p - 1 the precision's largest unscaled value
        ; (DecimalColumn.bound), the walk condemns the lane where
        ;
        ;   Long.compareUnsigned(lo + B, 2 * B) > 0        LongVector.lanewise ADD, compare UGT
        ;
        ; in place of the two signed compares lo > B || lo < -B. Over 64-bit vectors, whose bvadd
        ; and bvugt are Java's long + and the unsigned compare exactly: the two agree for every
        ; long at every precision from 1 to MAX_LONG_PRECISION, and a comparand one off either way
        ; disagrees somewhere. A lo inside [-B, B] moves to [0, 2B] without wrapping; one above B
        ; lands past 2B, wrapping or not; one below -B wraps to at least 2^63 + B, past 2B. So the
        ; identity holds for any bound from 0 to 2^63 - 1, which the last check states over a
        ; symbolic B. The file declares ALL so that the prelude, which it does not use, can be
        ; inserted.
        """);
    out.append(rendered("ALL"));
    out.append("""

        (define-fun dec.signed ((lo (_ BitVec 64)) (b (_ BitVec 64))) Bool
          (or (bvsgt lo b) (bvslt lo (bvneg b))))
        (define-fun dec.unsigned ((lo (_ BitVec 64)) (b (_ BitVec 64)) (c (_ BitVec 64))) Bool
          (bvugt (bvadd lo b) c))
        """);
    String lo = "(declare-const lo (_ BitVec 64))";
    for (int p = 1; p <= VarkaLeafNodes.DecimalColumn.MAX_LONG_PRECISION; p++) {
      long b = new VarkaLeafNodes.DecimalColumn(0, VarkaVectorIR.LaneType.LONG, p).bound();
      for (long off : new long[] {0, -1, 1}) {
        String what = off == 0
            ? "precision " + p + ": (lo + " + b + ") UGT " + 2 * b + " is lo outside [-" + b
                + ", " + b + "] for every long"
            : "and with the comparand " + (2 * b + off) + " it is not";
        check(out, what, off == 0 ? "unsat" : "sat", List.of(lo,
            "(assert (not (= (dec.unsigned lo " + bv64(b) + " " + bv64(2 * b + off) + ") "
                + "(dec.signed lo " + bv64(b) + "))))"));
      }
    }
    check(out, "and for every bound B from 0 to 2^63 - 1, with 2B wrapped as the code's long "
        + "multiply wraps it", "unsat", List.of(lo, "(declare-const b (_ BitVec 64))",
            "(assert (bvsge b #x0000000000000000))",
            "(assert (not (= (dec.unsigned lo b (bvmul b #x0000000000000002)) "
                + "(dec.signed lo b))))"));
    return out.toString();
  }

  // -----------------------------------------------------------------------------------------
  // The 64-bit decimal's rescale, comparison, negation and abs (VARKA-348).
  // -----------------------------------------------------------------------------------------

  /**
   * {@code decimal64.smt2}: the lemmas the long lane's decimal forms rest on, over integers, every
   * multiplier a constant rendered from Spark's {@code Decimal.POW_10} up to
   * {@link VarkaLeafNodes.DecimalColumn#MAX_LONG_PRECISION}. The rescale by {@code 10^k} of a value
   * within {@code p} digits does not wrap and stays within {@code p + k} digits wherever
   * {@code p + k <= 18}, and at {@code p + k = 19} the file says per pair whether it can wrap; a
   * comparison of the rescaled long is the comparison of the two rationals; and within 18 digits
   * the negation does not wrap and both forms of {@code abs} are the magnitude. Those claims are
   * linear; {@link #decimal64Arithmetic}'s product bound multiplies two unknowns.
   */
  static String decimal64() {
    int max = VarkaLeafNodes.DecimalColumn.MAX_LONG_PRECISION;
    long[] pow = org.apache.spark.sql.types.Decimal.POW_10();
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The 64-bit decimal (VarkaDecimalCompiler, VARKA-348). A DECIMAL(p, s) value on the long
        ; lane is an unscaled long u, the value u / 10^s, with |u| <= 10^p - 1 on every valid lane
        ; (the leaf's slot check for a column, decimal_slot.smt2). The compiler builds:
        ;
        ;   rescale by k digits:  IntArith(MUL, WRAP, u, 10^k), when p + k <= 18     jlong.mul
        ;   a comparison:         Compare(op, u1 * 10^k, u2), s2 = s1 + k            <, <=, =
        ;   negation:             IntNeg(WRAP, u)                                   jlong.neg
        ;   abs, the blend:       IfElse(u < 0, IntNeg(WRAP, u), u)
        ;   abs, lanewise ABS:    Math.abs's definition, u < 0 ? -u : u, wrapping
        ;
        ; Every claim up to the arithmetic below is linear, since every multiplier is a constant;
        ; the product's bound there multiplies two unknowns. The rescale is proven at every (p, k)
        ; with p + k <= 18; a narrower operand's range is inside the widest one's, so the
        ; comparison lemma is stated at the widest left operand each k allows.
        """);
    out.append(rendered("QF_NIA"));
    out.append("""

        (define-fun dec.in ((u Int) (b Int)) Bool (and (<= (- b) u) (<= u b)))
        (define-fun dec.absBlend ((u Int)) Int (ite (< u 0) (jlong.neg u) u))
        (define-fun dec.absLanewise ((u Int)) Int (jlong.wrap (ite (< u 0) (- u) u)))
        """);
    String u = "(declare-const u Int)";
    for (int p = 1; p <= max; p++) {
      long b = pow[p] - 1;
      for (int k = 1; p + k <= max; k++) {
        long nb = pow[p + k] - 1;
        check(out, "p = " + p + ", k = " + k + ": |u| <= " + b + " gives u * " + pow[k]
            + " with no wrap, within " + (p + k) + " digits", "unsat", List.of(u,
                "(assert (dec.in u " + b + "))",
                "(assert (not (and (= (jlong.mul u " + pow[k] + ") (* u " + pow[k] + ")) "
                    + "(dec.in (* u " + pow[k] + ") " + nb + "))))"));
      }
      int k = max + 1 - p;
      BigInteger top = BigInteger.valueOf(b).multiply(BigInteger.TEN.pow(k));
      boolean wraps = top.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0;
      check(out, "p = " + p + ", k = " + k + ", one digit past the lane: "
          + (wraps ? "some u within the precision wraps"
              : "no u wraps yet, but the product is past 18 digits, which the type rule "
                  + "declines"), "sat", List.of(u,
              "(assert (dec.in u " + b + "))",
              wraps ? "(assert (not (= (jlong.mul u " + BigInteger.TEN.pow(k) + ") (* u "
                  + BigInteger.TEN.pow(k) + "))))"
                  : "(assert (not (dec.in (* u " + BigInteger.TEN.pow(k) + ") "
                      + (pow[max] - 1) + ")))"));
    }
    String u12 = "(declare-const u1 Int) (declare-const u2 Int)";
    for (int k = 1; k < max; k++) {
      long b1 = pow[max - k] - 1;
      long b2 = pow[max] - 1;
      for (int s1 = 0; s1 + k <= max; s1++) {
        long d1 = pow[s1];
        long d2 = pow[s1 + k];
        // u1 / d1 op u2 / d2, both denominators positive, is u1 * d2 op u2 * d1.
        String lhs = "(* u1 " + d2 + ")";
        String rhs = "(* u2 " + d1 + ")";
        String code = "(jlong.mul u1 " + pow[k] + ")";
        check(out, "k = " + k + ", scales " + s1 + " and " + (s1 + k) + ": <, <= and = of u1 * "
            + pow[k] + " and u2 are those of u1 / 10^" + s1 + " and u2 / 10^" + (s1 + k),
            "unsat", List.of(u12,
                "(assert (and (dec.in u1 " + b1 + ") (dec.in u2 " + b2 + ")))",
                "(assert (not (and (= (< " + code + " u2) (< " + lhs + " " + rhs + ")) "
                    + "(= (<= " + code + " u2) (<= " + lhs + " " + rhs + ")) "
                    + "(= (= " + code + " u2) (= " + lhs + " " + rhs + ")))))"));
      }
    }
    long b = pow[max] - 1;
    check(out, "|u| <= " + b + " gives a negation with no wrap", "unsat", List.of(u,
        "(assert (dec.in u " + b + "))", "(assert (not (= (jlong.neg u) (- u))))"));
    check(out, "and the long lane's minimum, outside the bound, negates to itself", "sat",
        List.of(u, "(assert (= u jlong.MIN))", "(assert (= (jlong.neg u) u))"));
    check(out, "|u| <= " + b + " gives abs as the blend u < 0 ? -u : u equal to |u|, within the "
        + "precision", "unsat", List.of(u, "(assert (dec.in u " + b + "))",
            "(assert (not (and (= (dec.absBlend u) (abs u)) (dec.in (dec.absBlend u) " + b
                + "))))"));
    check(out, "and as the lanewise ABS", "unsat", List.of(u, "(assert (dec.in u " + b + "))",
        "(assert (not (= (dec.absLanewise u) (abs u))))"));
    check(out, "the two abs forms agree on every long", "unsat", List.of(u,
        "(assert (jlong.in u))", "(assert (not (= (dec.absLanewise u) (dec.absBlend u))))"));
    decimal64Arithmetic(out, pow, max);
    return out.toString();
  }

  /**
   * {@code decimal64.smt2}'s arithmetic (VARKA-349): {@code +} and {@code -} of two operands
   * rescaled to the result's scale, and {@code *} of the unscaled values, each one wrapping long
   * operation that is exact and within the result's precision wherever that precision is at most
   * 18. {@code VarkaDecimalArithmeticSuite}'s sweep holds the reduction to every precision pair:
   * each fused pair's rescaled operands have at most {@code P - 1} digits for {@code +} and
   * {@code -}, and its operands at most {@code P - 1} digits between them for {@code *}.
   */
  private static void decimal64Arithmetic(StringBuilder out, long[] pow, int max) {
    out.append("""

        ; The arithmetic (VARKA-349). A sum or difference typed DECIMAL(P, S) is
        ;
        ;   IntArith(ADD | SUB, WRAP, rescale(a, S - s1), rescale(b, S - s2))   jlong.add, jlong.sub
        ;
        ; whose rescaled operands each have at most P - 1 digits, and a product typed
        ; DECIMAL(p1 + p2 + 1, s1 + s2) is IntArith(MUL, WRAP, a, b), jlong.mul, with no rescale.
        ; The sum is linear. The product is in two layers, so that no check both multiplies two
        ; unknowns and wraps: a bound on the exact product per operand precision pair, then the
        ; wrap's identity on any integer within that bound, a free z. Within 18 digits the exact
        ; result always fits the type, so Spark's precision check never fires in any mode.
        """);
    String ab = "(declare-const a Int) (declare-const b Int)";
    for (int p = 2; p <= max; p++) {
      long in = pow[p - 1] - 1;
      long res = pow[p] - 1;
      for (String[] op : new String[][] {{"+", "jlong.add", "+"}, {"-", "jlong.sub", "-"}}) {
        check(out, "P = " + p + ": |a|, |b| <= " + in + " give a " + op[0] + " b with no wrap, "
            + "within " + p + " digits", "unsat", List.of(ab,
                "(assert (and (dec.in a " + in + ") (dec.in b " + in + ")))",
                "(assert (not (and (= (" + op[1] + " a b) (" + op[2] + " a b)) "
                    + "(dec.in (" + op[2] + " a b) " + res + "))))"));
      }
      check(out, "and with the operands one digit wider, " + p + " digits each, a + b leaves "
          + "the type", "sat", List.of(ab,
              "(assert (and (dec.in a " + res + ") (dec.in b " + res + ")))",
              "(assert (not (dec.in (+ a b) " + res + ")))"));
      if (p == max) {
        check(out, "and a - b too", "sat", List.of(ab,
            "(assert (and (dec.in a " + res + ") (dec.in b " + res + ")))",
            "(assert (not (dec.in (- a b) " + res + ")))"));
      }
    }
    String xy = "(declare-const x Int) (declare-const y Int)";
    for (int p1 = 1; p1 < max; p1++) {
      for (int p2 = 1; p1 + p2 < max; p2++) {
        long m1 = pow[p1] - 1;
        long m2 = pow[p2] - 1;
        long n = pow[p1 + p2] - 1;
        check(out, "p1 = " + p1 + ", p2 = " + p2 + ": |x| <= " + m1 + " and |y| <= " + m2
            + " give |x * y| <= " + n, "unsat", List.of(xy,
                "(assert (and (dec.in x " + m1 + ") (dec.in y " + m2 + ")))",
                "(assert (not (dec.in (* x y) " + n + ")))"));
      }
    }
    // The bound is reached: one below the largest product, at the widest pair, is refuted.
    BigInteger reached = BigInteger.valueOf(pow[8] - 1).multiply(BigInteger.valueOf(pow[9] - 1));
    check(out, "p1 = 8, p2 = 9: |x * y| reaches " + reached + ", so one less is refuted", "sat",
        List.of(xy, "(assert (and (dec.in x " + (pow[8] - 1) + ") (dec.in y " + (pow[9] - 1)
            + ")))", "(assert (not (dec.in (* x y) " + reached.subtract(BigInteger.ONE) + ")))"));
    String z = "(declare-const z Int)";
    for (int n = 2; n < max; n++) {
      long bound = pow[n] - 1;
      long res = pow[n + 1] - 1;
      check(out, "P = " + (n + 1) + ": any product of operands of " + n + " digits between them, "
          + "|z| <= " + bound + ", is its own wrap, within " + (n + 1) + " digits", "unsat",
          List.of(z, "(assert (dec.in z " + bound + "))",
              "(assert (not (and (= (jlong.wrap z) z) (dec.in z " + res + "))))"));
    }
    BigInteger wide = BigInteger.TEN.pow(10).subtract(BigInteger.ONE).pow(2);
    check(out, "and two operands of ten digits each, a product typed past the lane, can wrap",
        "sat", List.of(z, "(assert (dec.in z " + wide + "))",
            "(assert (not (= (jlong.wrap z) z)))"));
    String longMax = BigInteger.ONE.shiftLeft(63).subtract(BigInteger.ONE).toString();
    check(out, "the wrap's identity holds on every integer within Long.MAX_VALUE", "unsat",
        List.of(z, "(assert (dec.in z " + longMax + "))", "(assert (not (= (jlong.wrap z) z)))"));
    check(out, "and first fails one past it", "sat",
        List.of(z, "(assert (dec.in z " + BigInteger.ONE.shiftLeft(63) + "))",
            "(assert (not (= (jlong.wrap z) z)))"));
  }

  // -----------------------------------------------------------------------------------------
  // The 128-bit decimal's word lowerings (VARKA-359).
  // -----------------------------------------------------------------------------------------

  /** {@code 2^64}, the low word's range and the high word's weight. */
  private static final BigInteger WORD = BigInteger.ONE.shiftLeft(64);

  /** Form C's 32-bit limb base, its mask, its sign bit and the largest limb product. */
  private static final BigInteger LIMB_BASE = BigInteger.ONE.shiftLeft(32);
  private static final BigInteger LIMB_MASK = LIMB_BASE.subtract(BigInteger.ONE);
  private static final BigInteger LIMB_HALF = BigInteger.ONE.shiftLeft(31);
  private static final BigInteger LIMB_PRODUCT = LIMB_MASK.multiply(LIMB_MASK);

  /** {@code 2^64 - 1}, a 64-bit word complemented, and {@code Long.MAX_VALUE}. */
  private static final BigInteger WORD_MASK = WORD.subtract(BigInteger.ONE);
  private static final BigInteger LONG_MAX = BigInteger.ONE.shiftLeft(63).subtract(BigInteger.ONE);

  /** The low word of {@code w} as SMT-LIB's unsigned integer, {@code [0, 2^64)}. */
  private static String unsignedLo(DecimalWords w) {
    BigInteger lo = BigInteger.valueOf(w.lo());
    return lit(lo.signum() < 0 ? lo.add(WORD) : lo);
  }

  /**
   * {@code decimal128.smt2}'s ring layer: a 128-bit decimal value as its two words,
   * {@code v = hi * 2^64 + lo} with {@code hi} signed and {@code lo} read unsigned, and the
   * lowerings over the words equal to the comparisons of the values: {@code <}, {@code <=},
   * {@code =}, {@code >}, {@code >=}, and {@code <=>} with one validity bit for both words. Then
   * for each precision of the pair, the load's check over the constant pairs of
   * {@link DecimalWords#bound}, two {@code gt128} compares, holds exactly where
   * {@code |v| > 10^p - 1}, and with a bound one off it does not. Value semantics only: the
   * words as integers, so it holds whatever layout carries them; the carry layer
   * ({@link #decimal128Carry}), the words as Java's wrapping longs, joins it with the emitted
   * forms.
   */
  static String decimal128() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The 128-bit decimal's word lowerings (VARKA-359), the ring layer. A value of precision 19
        ; to 38 is two long words, v = hi * 2^64 + lo, hi signed in [-2^63, 2^63) and lo read
        ; unsigned in [0, 2^64) (DecimalWords). The comparisons over the words are
        ;
        ;   x < y    LT(x.hi, y.hi) | (EQ(x.hi, y.hi) & ULT(x.lo, y.lo))
        ;   x <= y   LT(x.hi, y.hi) | (EQ(x.hi, y.hi) & ULE(x.lo, y.lo))
        ;   x = y    EQ(x.hi, y.hi) & EQ(x.lo, y.lo)
        ;   x <=> y  NullSafeEqual on each word, ANDed, the words sharing one validity bit
        ;
        ; and > and >= the first two with the operands swapped. The load's check declines a valid
        ; slot where gt128(u, B) | gt128(-B, u), gt128(u, c) = GT(u.hi, c.hi) | (EQ(u.hi, c.hi) &
        ; UGT(u.lo, c.lo)), with B = 10^p - 1 as its constant pair. Each is proven equal to the
        ; integer statement; a bound one off is refuted at every precision. The carry layer, last,
        ; proves the comparisons over the words as the kernel holds them, Java longs, and the
        ; sign extension that widens a value within 18 digits to its words.
        """);
    out.append(RENDERED);
    String two63 = BigInteger.ONE.shiftLeft(63).toString();
    String two64 = WORD.toString();
    out.append("""

        (define-fun w.hi ((h Int)) Bool (and (<= (- %1$s) h) (< h %1$s)))
        (define-fun w.lo ((l Int)) Bool (and (<= 0 l) (< l %2$s)))
        (define-fun w.val ((h Int) (l Int)) Int (+ (* %2$s h) l))
        (define-fun w.lt ((xh Int) (xl Int) (yh Int) (yl Int)) Bool
          (or (< xh yh) (and (= xh yh) (< xl yl))))
        (define-fun w.le ((xh Int) (xl Int) (yh Int) (yl Int)) Bool
          (or (< xh yh) (and (= xh yh) (<= xl yl))))
        (define-fun w.eq ((xh Int) (xl Int) (yh Int) (yl Int)) Bool
          (and (= xh yh) (= xl yl)))
        (define-fun w.gt128 ((uh Int) (ul Int) (ch Int) (cl Int)) Bool
          (or (> uh ch) (and (= uh ch) (> ul cl))))
        """.formatted(two63, two64));
    List<String> words = List.of("(declare-const xh Int)", "(declare-const xl Int)",
        "(declare-const yh Int)", "(declare-const yl Int)",
        "(assert (and (w.hi xh) (w.lo xl) (w.hi yh) (w.lo yl)))");
    String vx = "(w.val xh xl)";
    String vy = "(w.val yh yl)";
    String[][] forms = {
        {"<", "(w.lt xh xl yh yl)", "(< " + vx + " " + vy + ")"},
        {"<=", "(w.le xh xl yh yl)", "(<= " + vx + " " + vy + ")"},
        {"=", "(w.eq xh xl yh yl)", "(= " + vx + " " + vy + ")"},
        {">", "(w.lt yh yl xh xl)", "(> " + vx + " " + vy + ")"},
        {">=", "(w.le yh yl xh xl)", "(>= " + vx + " " + vy + ")"},
    };
    for (String[] f : forms) {
      var body = new ArrayList<>(words);
      body.add("(assert (not (= " + f[1] + " " + f[2] + ")))");
      check(out, "x " + f[0] + " y over the words is the comparison of the values", "unsat",
          body);
    }
    // The signed low compare a fault would plant: wrong where a low word has its top bit set.
    var signedLo = new ArrayList<>(words);
    signedLo.add("(assert (not (= (or (< xh yh) (and (= xh yh) (< (- xl (ite (>= xl " + two63
        + ") " + two64 + " 0)) (- yl (ite (>= yl " + two63 + ") " + two64 + " 0))))) (< " + vx
        + " " + vy + "))))");
    check(out, "and with the low words compared signed, x < y over the words is not", "sat",
        signedLo);
    var nullSafe = new ArrayList<>(words);
    nullSafe.add("(declare-const va Bool)");
    nullSafe.add("(declare-const vb Bool)");
    String wordEq = "(or (and %s va vb) (and (not va) (not vb)))";
    nullSafe.add("(assert (not (= (and " + wordEq.formatted("(= xh yh)") + " "
        + wordEq.formatted("(= xl yl)") + ") (or (and va vb (= " + vx + " " + vy + ")) "
        + "(and (not va) (not vb))))))");
    check(out, "x <=> y, each word's null-safe equality ANDed, is the null-safe equality of the "
        + "values", "unsat", nullSafe);
    List<String> u = List.of("(declare-const uh Int)", "(declare-const ul Int)",
        "(assert (and (w.hi uh) (w.lo ul)))");
    for (int p = VarkaLeafNodes.DecimalColumn.MAX_LONG_PRECISION + 1;
        p <= org.apache.spark.sql.types.DecimalType.MAX_PRECISION(); p++) {
      DecimalWords b = DecimalWords.bound(p);
      BigInteger bound = b.value();
      for (int off : new int[] {0, 1, -1}) {
        DecimalWords up = DecimalWords.of(bound.add(BigInteger.valueOf(off)));
        DecimalWords down = up.negate();
        String decline = "(or (w.gt128 uh ul " + lit(up.hi()) + " " + unsignedLo(up) + ") "
            + "(w.gt128 " + lit(down.hi()) + " " + unsignedLo(down) + " uh ul))";
        String outside = "(or (> (w.val uh ul) " + lit(bound) + ") (< (w.val uh ul) "
            + lit(bound.negate()) + "))";
        var body = new ArrayList<>(u);
        body.add("(assert (not (= " + decline + " " + outside + ")))");
        String what = off == 0
            ? "precision " + p + ": the check over the pairs of +-(10^" + p + " - 1) declines "
                + "exactly where |v| > 10^" + p + " - 1"
            : "and over the pairs of +-(10^" + p + " - 1 " + (off > 0 ? "+" : "-") + " 1) it "
                + "does not";
        check(out, what, off == 0 ? "unsat" : "sat", body);
      }
    }
    decimal128Carry(out, two64);
    decimal128Sum(out, two64);
    decimal128Product(out, two64);
    decimal128Column(out);
    decimal128Rescale(out, two64);
    decimal128Check(out, two64);
    decimal128Shortcut(out, two64);
    decimal128Guard(out);
    decimal128FormC(out);
    return out.toString();
  }

  /** The multipliers the product layer proves {@code WideMul} at: {@code 10^0} to {@code 10^18},
   *  a limb of exactly {@code 2^32 - 1}, and {@code Long.MAX_VALUE}, two large limbs. */
  private static List<Long> wideMulConstants() {
    var out = new ArrayList<Long>();
    for (int k = 0; k <= 18; k++) {
      out.add(BigInteger.TEN.pow(k).longValueExact());
    }
    out.add(0xFFFFFFFFL);
    out.add(Long.MAX_VALUE);
    return out;
  }

  /**
   * {@code decimal128.smt2}'s product layer (VARKA-360b): {@code WideMul} by a non-negative
   * constant {@code c} as {@code VarkaDecimalLowering} lowers it, in the word form: the limbs and
   * the shifts by 32 as named quotients and remainders, every product of a limb and a constant
   * limb linear, and each operation's no-wrap claim an obligation beside the identity. Per
   * constant, the two-limb network, and where {@code c < 2^32} the one-limb one, give the exact
   * product {@code x * c} as the signed high word and the unsigned low word for every long
   * {@code x}; the planted middle column has a wrapping sum at {@code Long.MAX_VALUE}.
   */
  private static void decimal128Product(StringBuilder out, String two64) {
    String two32 = BigInteger.ONE.shiftLeft(32).toString();
    out.append("""

        ; The product layer (VARKA-360b): WideMul(x, c) for a constant c >= 0, with M = 2^32 - 1,
        ; xl = x & M and xh = x >>> 32 (the long read mod 2^64 as xh * 2^32 + xl), cl and ch the
        ; constant's limbs, p0 = xl * cl = q0 * 2^32 + r0, t = xh * cl + q0 = qt * 2^32 + rt,
        ; u = xl * ch + rt = qu * 2^32 + ru; then hi = xh * ch + qt + qu - (x < 0 ? c : 0) and
        ; lo = ru * 2^32 + r0. One limb (ch = 0): hi = qt - (x < 0 ? c : 0), lo = rt * 2^32 + r0.
        ; Each sum below 2^64 is an obligation: the kernel's wrapping longs hold the integers.
        (define-fun limb ((v Int)) Bool (and (<= 0 v) (< v %1$s)))
        (define-fun nowrap ((v Int)) Bool (and (<= 0 v) (< v %2$s)))
        """.formatted(two32, two64));
    List<String> limbs = List.of("(declare-const x Int)", "(assert (jlong.in x))",
        "(declare-const xl Int)", "(declare-const xh Int)",
        "(assert (and (limb xl) (limb xh) (= (+ (* xh " + two32 + ") xl) (c.lo x))))",
        "(declare-const q0 Int)", "(declare-const r0 Int)",
        "(declare-const qt Int)", "(declare-const rt Int)",
        "(declare-const qu Int)", "(declare-const ru Int)");
    for (long c : wideMulConstants()) {
      long cl = c & 0xFFFFFFFFL;
      long ch = c >>> 32;
      for (boolean oneLimb : c < 1L << 32 ? new boolean[] {false, true} : new boolean[] {false}) {
        var body = new ArrayList<>(limbs);
        String p0 = "(* xl " + cl + ")";
        String t = "(+ (* xh " + cl + ") q0)";
        body.add("(assert (and (limb r0) (= " + p0 + " (+ (* q0 " + two32 + ") r0))))");
        body.add("(assert (and (limb rt) (= " + t + " (+ (* qt " + two32 + ") rt))))");
        String claim;
        String sign = "(ite (< x 0) " + c + " 0)";
        if (oneLimb) {
          String hi = "(- qt " + sign + ")";
          String lo = "(+ (* rt " + two32 + ") r0)";
          claim = "(and (nowrap " + p0 + ") (nowrap " + t + ") (jlong.in " + hi + ") (= (+ (* "
              + hi + " " + two64 + ") " + lo + ") (* x " + c + ")))";
        } else {
          String u = "(+ (* xl " + ch + ") rt)";
          body.add("(assert (and (limb ru) (= " + u + " (+ (* qu " + two32 + ") ru))))");
          String hiu = "(+ (* xh " + ch + ") qt qu)";
          String hi = "(- " + hiu + " " + sign + ")";
          String lo = "(+ (* ru " + two32 + ") r0)";
          claim = "(and (nowrap " + p0 + ") (nowrap " + t + ") (nowrap " + u + ") (nowrap " + hiu
              + ") (jlong.in " + hi + ") (= (+ (* " + hi + " " + two64 + ") " + lo + ") (* x "
              + c + ")))";
        }
        body.add("(assert (not " + claim + "))");
        check(out, "WideMul by " + c + (oneLimb ? ", one limb," : ", two limbs,") + " is the "
            + "exact product of every long, no sum wrapping", "unsat", body);
      }
    }
    // The planted middle column (VarkaDecimalLowering.PlantedFault): xh * cl + xl * ch + q0 in one
    // word passes 2^64 at two large limbs, so its carry is lost.
    long c = Long.MAX_VALUE;
    var planted = new ArrayList<>(limbs);
    planted.add("(assert (and (limb r0) (= (* xl " + (c & 0xFFFFFFFFL) + ") (+ (* q0 " + two32
        + ") r0))))");
    planted.add("(assert (not (nowrap (+ (* xh " + (c & 0xFFFFFFFFL) + ") (* xl " + (c >>> 32)
        + ") q0))))");
    check(out, "and with the middle column in one word, at " + c + " the sum wraps", "sat",
        planted);
  }

  /**
   * {@code decimal128.smt2}'s shortcut layer (VARKA-362a): the product of two pairs as
   * {@code VarkaDecimalCompiler.pairProduct} builds it, a {@code PairMul} of two words that
   * {@code VarkaDecimalLowering} lowers to form N (VARKA-362 11.4.2), in four steps. A pair's
   * value is {@code H * 2^64 + l}, {@code l} its low word read signed and
   * {@code H = hi + [l < 0]}, which the kernel computes as {@code hi + (lo >>> 63)} modulo
   * {@code 2^64}; the ring identity
   * {@code x * y = lx * ly + 2^64 (Hx * ly + Hy * lx) + 2^128 Hx Hy}, the one polynomial step; the
   * words, {@code WideMul}'s of the low words with the cross terms' low words added to its high
   * word, are the product modulo {@code 2^128}, the products free integers and each long multiply
   * Java's, its operands' product modulo {@code 2^64}, and with a cross term dropped they are
   * not; and words congruent to a value in {@code [-2^127, 2^127)} are that value. The
   * shortcut's bound closes it: {@code |x| <= 10^p1 - 1} and {@code |y| <= 10^p2 - 1} give
   * {@code |x * y| <= (10^p1 - 1)(10^p2 - 1)}, stated by sign case, which is at most
   * {@code 10^38 - 1} for every {@code p1 + p2 <= 38}, and past {@code 2^127} at
   * {@code p1 + p2 = 39}. Velox's {@code P < 38} and the row's {@code P <= 38} are the bound at
   * {@code p1 + p2} of 36 and 37, weaker lines the sharp one contains. The bound is checked
   * ground over every pair the shortcut admits, not only the balanced sums, and
   * {@code 10^38 - 1} is checked below {@code 2^127}. {@code WideMul}'s own words are the
   * product layer's claim, taken here as given.
   */
  private static void decimal128Shortcut(StringBuilder out, String two64) {
    String two128 = BigInteger.ONE.shiftLeft(128).toString();
    String two127 = BigInteger.ONE.shiftLeft(127).toString();
    out.append("""

        ; The shortcut layer (VARKA-362a): PairMul's form N, x * y over two pairs whose
        ; operands' digits sum to at most 38, lo = WideMul(lx, ly).lo and
        ; hi = WideMul(lx, ly).hi + (Hx * ly) + (Hy * lx), every operation a wrapping Java
        ; long one, H = hi + (lo >>> 63) per operand; a 64-bit operand's H is zero and its
        ; term dropped.
        """);
    List<String> longs = List.of("(declare-const xh Int)", "(declare-const xl Int)",
        "(assert (and (jlong.in xh) (jlong.in xl)))");
    var split = new ArrayList<>(longs);
    split.add("(assert (not (= (w.val xh (c.lo xl)) (+ (* (+ xh (ite (< xl 0) 1 0)) " + two64
        + ") xl))))");
    check(out, "a pair's value is (hi + [lo < 0]) * 2^64 + lo, its low word read signed", "unsat",
        split);
    var high = new ArrayList<>(longs);
    high.add("(assert (not (= (mod (- (jlong.add xh (jlong.ushr xl 63)) (+ xh (ite (< xl 0) 1 "
        + "0))) " + two64 + ") 0)))");
    check(out, "and the kernel's hi + (lo >>> 63) is that high part modulo 2^64", "unsat", high);
    String x = "(+ (* hx " + two64 + ") lx)";
    String y = "(+ (* hy " + two64 + ") ly)";
    check(out, "the ring identity: x * y = lx * ly + 2^64 (Hx * ly + Hy * lx) + 2^128 Hx Hy",
        "unsat", List.of("(declare-const hx Int)", "(declare-const lx Int)",
            "(declare-const hy Int)", "(declare-const ly Int)",
            "(assert (not (= (* " + x + " " + y + ") (+ (* lx ly) (* " + two64 + " (+ (* hx ly) "
                + "(* hy lx))) (* " + two128 + " (* hx hy))))))"));
    // P, A, B and Q stand for lx * ly, Hx * ly, Hy * lx and Hx * Hy; H and L are WideMul's
    // words of P; a and b the long multiplies' words of A and B, Java's product modulo 2^64,
    // A - 2^64 ka and B - 2^64 kb; and hi the wrapping sum's long, its carry out k. Each wrap is
    // its quotient named, so these checks are linear.
    String unsignedL = "(+ L (ite (< L 0) " + two64 + " 0))";
    List<String> words = List.of("(declare-const P Int)", "(declare-const A Int)",
        "(declare-const B Int)", "(declare-const Q Int)", "(declare-const H Int)",
        "(declare-const L Int)", "(declare-const a Int)", "(declare-const b Int)",
        "(declare-const ka Int)", "(declare-const kb Int)", "(declare-const k Int)",
        "(declare-const hi Int)",
        "(assert (and (jlong.in H) (jlong.in L) (jlong.in a) (jlong.in b) (jlong.in hi)))",
        "(assert (= (+ (* H " + two64 + ") " + unsignedL + ") P))",
        "(assert (= a (- A (* " + two64 + " ka))))",
        "(assert (= b (- B (* " + two64 + " kb))))");
    String exact = "(+ P (* " + two64 + " (+ A B)) (* " + two128 + " Q))";
    var modulo = new ArrayList<>(words);
    modulo.add("(assert (= hi (- (+ H a b) (* " + two64 + " k))))");
    modulo.add("(assert (not (= (w.val hi " + unsignedL + ") (- " + exact + " (* " + two128
        + " (+ ka kb k Q))))))");
    check(out, "the words, WideMul's with both cross terms added to its high word, are the "
        + "product less a multiple of 2^128", "unsat", modulo);
    // A witness: the cross term B = 1 dropped from the words of a zero P, A and Q.
    var dropped = new ArrayList<>(words);
    dropped.add("(assert (= hi (- (+ H a) (* " + two64 + " k))))");
    dropped.add("(assert (and (= P 0) (= A 0) (= B 1) (= Q 0)))");
    dropped.add("(assert (not (= (mod (- (w.val hi " + unsignedL + ") " + exact + ") " + two128
        + ") 0)))");
    check(out, "and with a cross term dropped they are not the product modulo 2^128", "sat",
        dropped);
    List<String> congruent = List.of("(declare-const v Int)", "(declare-const h Int)",
        "(declare-const l Int)", "(declare-const m Int)",
        "(assert (and (jlong.in h) (jlong.in l)))",
        "(assert (= (w.val h (+ l (ite (< l 0) " + two64 + " 0))) (+ v (* " + two128 + " m))))",
        "(assert (not (= m 0)))");
    var below = new ArrayList<>(congruent);
    below.add("(assert (and (<= (- " + two127 + ") v) (< v " + two127 + ")))");
    check(out, "words congruent to a value in [-2^127, 2^127) are the value", "unsat",
        below);
    var at = new ArrayList<>(congruent);
    at.add("(assert (= v " + two127 + "))");
    check(out, "and at 2^127 they are not", "sat", at);
    String[][] signs = {{"<=", ">= 0"}, {">", "< 0"}};
    for (String[] sx : signs) {
      for (String[] sy : signs) {
        check(out, "|x| <= A and |y| <= B give |x * y| <= A * B, x " + sx[1] + " and y " + sy[1],
            "unsat", List.of("(declare-const x Int)", "(declare-const y Int)",
                "(declare-const A Int)", "(declare-const B Int)",
                "(assert (and (<= 0 A) (<= 0 B) (<= (abs x) A) (<= (abs y) B) (" + sx[0]
                    + " 0 x) (" + sy[0] + " 0 y)))",
                "(assert (not (<= (abs (* x y)) (* A B))))"));
      }
    }
    BigInteger max38 = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    // The widest bound at each sum of digits is the balanced pair's, 10^n - 10^p1 - 10^p2 + 1.
    for (int n : new int[] {36, 37, 38, 39}) {
      int p1 = n / 2;
      BigInteger bound = BigInteger.TEN.pow(p1).subtract(BigInteger.ONE)
          .multiply(BigInteger.TEN.pow(n - p1).subtract(BigInteger.ONE));
      String line = switch (n) {
        case 36 -> "Velox's P < 38";
        case 37 -> "the row's P <= 38";
        case 38 -> "the sharp P <= 39";
        default -> "one digit past the sharp line";
      };
      if (n <= 38) {
        check(out, line + ": (10^" + p1 + " - 1)(10^" + (n - p1) + " - 1), the widest bound at p1 "
            + "+ p2 = " + n + ", is at most 10^38 - 1", "unsat",
            List.of("(assert (not (<= " + bound + " " + max38 + ")))"));
      } else {
        check(out, line + ": (10^" + p1 + " - 1)(10^" + (n - p1) + " - 1) passes 2^127", "sat",
            List.of("(assert (> " + bound + " " + two127 + "))"));
      }
    }
    // The shortcut admits every pair whose digit counts sum to 38 or fewer, so the two facts
    // the exactness chain needs are checked ground over all of them, not only the balanced
    // sums: the constant below 2^127, and every partition's bound at most 10^38 - 1.
    check(out, "10^38 - 1 is below 2^127", "unsat",
        List.of("(assert (>= " + max38 + " " + two127 + "))"));
    for (int n = 2; n <= 38; n++) {
      StringBuilder bounds = new StringBuilder();
      for (int p1 = 1; p1 < n; p1++) {
        if (bounds.length() > 0) {
          bounds.append(" ");
        }
        bounds.append("(> ")
            .append(BigInteger.TEN.pow(p1).subtract(BigInteger.ONE)
                .multiply(BigInteger.TEN.pow(n - p1).subtract(BigInteger.ONE)))
            .append(" ").append(max38).append(")");
      }
      check(out, "p1 + p2 = " + n + ": every partition's (10^p1 - 1)(10^p2 - 1) is at most "
          + "10^38 - 1", "unsat", List.of("(assert (or " + bounds + "))"));
    }
  }

  /**
   * {@code decimal128.smt2}'s column layer (VARKA-361a, the proof part 361p): {@code WideMul} of
   * two longs as {@code VarkaDecimalLowering} lowers it, `VARKA-361.md` 3 item 6, in four claims
   * over the integers, rendered as six checks per width (the ring; the carry; the planted sum's
   * wrap; the bound; the corrections; the wrapped words), each at 32-bit limbs and again at
   * 16-bit limbs, the reduced width a cross-check only. The ring identity: the four limb products'
   * weighted sum is the unsigned
   * product, a polynomial identity. The carry network, linear: with the four products free in
   * {@code [0, (2^32 - 1)^2]} and every shift a named quotient and remainder, no sum wraps and
   * the words are that weighted sum. The sign: the signed product is the unsigned one less
   * {@code 2^64} times each operand's correction, {@code ite(x < 0, y_u, 0)}, plus {@code 2^128}
   * where both are negative, and with {@code |x * y| <= 2^126} the high word wrapped as the kernel
   * wraps it gives the signed product exactly; the bound is a claim of its own. The planted middle
   * column's one-word sum wraps ({@code sat}).
   */
  private static void decimal128Column(StringBuilder out) {
    out.append("""

        ; The column layer (VARKA-361a): WideMul(x, y) of two longs, both corrections live. With
        ; B the limb base and W = B^2 the word: p0 = xl * yl = q0 * B + r0, t = p1 + q0 =
        ; qt * B + rt, u = p2 + rt = qu * B + ru, hiu = p3 + qt + qu, lo = ru * B + r0, and
        ; hi = hiu - ite(x < 0, y_u, 0) - ite(y < 0, x_u, 0) wrapped to a word. At B = 2^32 the
        ; network as emitted; at B = 2^16 the same claims as a reduced-width cross-check.
        """);
    for (int bits : new int[] {32, 16}) {
      String b = BigInteger.ONE.shiftLeft(bits).toString();
      String w = BigInteger.ONE.shiftLeft(2 * bits).toString();
      String half = BigInteger.ONE.shiftLeft(2 * bits - 1).toString();
      String quarter = BigInteger.ONE.shiftLeft(4 * bits - 2).toString();
      String maxProduct = BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE).pow(2)
          .toString();
      String in = bits + "-bit limbs: ";
      String limb = "(and (<= 0 %1$s) (< %1$s " + b + "))";
      String word = "(and (<= 0 %1$s) (< %1$s " + w + "))";
      String signed = "(and (<= (- " + half + ") %1$s) (< %1$s " + half + "))";
      var ring = new ArrayList<String>();
      for (String v : List.of("xl", "xh", "yl", "yh")) {
        ring.add("(declare-const " + v + " Int)");
        ring.add("(assert " + limb.formatted(v) + ")");
      }
      ring.add("(assert (not (= (+ (* xh yh " + w + ") (* (+ (* xh yl) (* xl yh)) " + b
          + ") (* xl yl)) (* (+ (* xh " + b + ") xl) (+ (* yh " + b + ") yl)))))");
      check(out, in + "the four limb products, weighted, are the unsigned product", "unsat", ring);

      var carry = new ArrayList<String>();
      for (String v : List.of("p0", "p1", "p2", "p3")) {
        carry.add("(declare-const " + v + " Int)");
        carry.add("(assert (and (<= 0 " + v + ") (<= " + v + " " + maxProduct + ")))");
      }
      for (String v : List.of("q0", "r0", "qt", "rt", "qu", "ru")) {
        carry.add("(declare-const " + v + " Int)");
      }
      carry.add("(assert (and " + limb.formatted("r0") + " (= p0 (+ (* q0 " + b + ") r0))))");
      carry.add("(assert (and " + limb.formatted("rt") + " (= (+ p1 q0) (+ (* qt " + b
          + ") rt))))");
      var planted = new ArrayList<>(carry);
      carry.add("(assert (and " + limb.formatted("ru") + " (= (+ p2 rt) (+ (* qu " + b
          + ") ru))))");
      carry.add("(assert (not (and " + word.formatted("(+ p1 q0)") + " "
          + word.formatted("(+ p2 rt)") + " " + word.formatted("(+ p3 qt qu)") + " (= (+ (* (+ p3"
          + " qt qu) " + w + ") (* ru " + b + ") r0) (+ (* p3 " + w + ") (* (+ p1 p2) " + b
          + ") p0)))))");
      check(out, in + "the carry network wraps no sum and its words are the weighted sum",
          "unsat", carry);
      planted.add("(assert (not " + word.formatted("(+ p1 p2 q0)") + "))");
      check(out, in + "and with the middle column in one word the sum wraps", "sat", planted);

      var sign = new ArrayList<>(List.of("(declare-const x Int)", "(declare-const y Int)",
          "(assert " + signed.formatted("x") + ")", "(assert " + signed.formatted("y") + ")",
          "(define-fun xu () Int (+ x (ite (< x 0) " + w + " 0)))",
          "(define-fun yu () Int (+ y (ite (< y 0) " + w + " 0)))"));
      var bound = new ArrayList<>(sign);
      bound.add("(assert (not (<= (abs (* x y)) " + quarter + ")))");
      check(out, in + "the signed product of two words is within 2^" + (4 * bits - 2), "unsat",
          bound);
      var correction = new ArrayList<>(sign);
      correction.add("(assert (not (= (* x y) (+ (* xu yu) (- (* " + w + " (+ (ite (< x 0) yu 0)"
          + " (ite (< y 0) xu 0)))) (* " + w + " " + w + " (ite (and (< x 0) (< y 0)) 1 0))))))");
      check(out, in + "the signed product is the unsigned one less each operand's correction",
          "unsat", correction);
      var words = new ArrayList<>(sign);
      for (String v : List.of("hiu", "lo", "xy", "hi", "k")) {
        words.add("(declare-const " + v + " Int)");
      }
      words.add("(assert (and " + word.formatted("hiu") + " " + word.formatted("lo") + "))");
      words.add("(assert (= xy (+ (* hiu " + w + ") lo (- (* " + w + " (+ (ite (< x 0) yu 0)"
          + " (ite (< y 0) xu 0)))) (* " + w + " " + w + " (ite (and (< x 0) (< y 0)) 1 0)))))");
      words.add("(assert (<= (abs xy) " + quarter + "))");
      words.add("(assert (and " + signed.formatted("hi") + " (= hi (+ hiu (- (ite (< x 0) yu 0))"
          + " (- (ite (< y 0) xu 0)) (* k " + w + ")))))");
      words.add("(assert (not (= (+ (* hi " + w + ") lo) xy)))");
      check(out, in + "the corrected high word, wrapped, and the low word are the signed "
          + "product", "unsat", words);
    }
  }

  /**
   * {@code decimal128.smt2}'s rescale layer (VARKA-360b2): the rescales up into a pair built over
   * a {@code WideMul}'s two words, {@code H} and {@code L} with {@code H * 2^64 + L} the signed
   * product, which the product layer proves. Per {@code k} from 1 to 18 the pair's rescale
   * ({@code VarkaDecimalCompiler.pairTimesWord}) gives {@code v * 10^k} exactly for
   * {@code |v| <= 10^(38 - k) - 1}: a sum's operand has {@code p + k <= 37} and a rescaling
   * cast's {@code p + k <= 38}. Per {@code k} from 19 to 37 a long's rescale by the constant's
   * two words ({@code longTimesTwoWords}) gives {@code x * 10^k} exactly for
   * {@code |x| <= 10^(38 - k) - 1}.
   */
  private static void decimal128Rescale(StringBuilder out, String two64) {
    out.append("""

        ; The rescale layer (VARKA-360b2): H and L are a WideMul's words, H * 2^64 + L the signed
        ; product of its operands. A pair times c = 10^k, k <= 18: lo' = L of xl * c, hi' = H +
        ; (xl < 0 ? c : 0) + xh * c. A long times 10^k = ch * 2^64 + cl, k >= 19: lo' = L of
        ; x * cl, cl read signed, hi' = H + (cl < 0 ? x : 0) + x * ch. Each word a wrapping long.
        """);
    for (int k = 1; k <= 18; k++) {
      long ck = BigInteger.TEN.pow(k).longValueExact();
      BigInteger bound = BigInteger.TEN.pow(38 - k).subtract(BigInteger.ONE);
      var body = new ArrayList<>(List.of("(declare-const xh Int)", "(declare-const xl Int)",
          "(declare-const H Int)", "(declare-const L Int)",
          "(assert (and (jlong.in xh) (jlong.in xl) (jlong.in H) (jlong.in L)))",
          "(assert (= (+ (* H " + two64 + ") (c.lo L)) (* xl " + ck + ")))",
          "(assert (<= (abs (w.val xh (c.lo xl))) " + lit(bound) + "))"));
      String hi = "(jlong.add (jlong.add H (ite (< xl 0) " + ck + " 0)) (jlong.mul xh " + ck
          + "))";
      body.add("(assert (not (= (w.val " + hi + " (c.lo L)) (* (w.val xh (c.lo xl)) " + ck
          + "))))");
      check(out, "k = " + k + ": a pair within 10^" + (38 - k) + " - 1 times 10^" + k + " is "
          + "its words' rescale, exact", "unsat", body);
    }
    for (int k = 19; k <= 37; k++) {
      DecimalWords c = DecimalWords.of(BigInteger.TEN.pow(k));
      BigInteger bound = BigInteger.TEN.pow(38 - k).subtract(BigInteger.ONE);
      var body = new ArrayList<>(List.of("(declare-const x Int)", "(declare-const H Int)",
          "(declare-const L Int)", "(assert (and (jlong.in x) (jlong.in H) (jlong.in L)))",
          "(assert (= (+ (* H " + two64 + ") (c.lo L)) (* x " + lit(c.lo()) + ")))",
          "(assert (<= (abs x) " + lit(bound) + "))"));
      String hi = "(jlong.add (jlong.add H " + (c.lo() < 0 ? "x" : "0") + ") (jlong.mul x "
          + lit(c.hi()) + "))";
      body.add("(assert (not (= (w.val " + hi + " (c.lo L)) (* x " + lit(BigInteger.TEN.pow(k))
          + "))))");
      check(out, "k = " + k + ": a long within 10^" + (38 - k) + " - 1 times 10^" + k + " is its "
          + "rescale by the constant's two words, exact", "unsat", body);
    }
  }

  /**
   * {@code decimal128.smt2}'s check layer (VARKA-360c1): a sum Spark caps at 38 digits with its
   * scale kept, over operands within {@code 10^38 - 1}, is checked on its words wrapped into
   * {@code [-2^127, 2^127)}: the wrapped value is within {@code 10^38 - 1} exactly where the exact
   * one is, for the sum and the difference (`VARKA-360.md` 0 item 5), and the check over the
   * words as Java longs, {@code compare(GT)} against the bound's pair or {@code compare(LT)}
   * against its negation, holds exactly where the value is outside {@code [-(10^38 - 1),
   * 10^38 - 1]}; with {@code GE} for {@code GT} it fires on the bound itself.
   */
  private static void decimal128Check(StringBuilder out, String two64) {
    BigInteger c = BigInteger.TEN.pow(DecimalWords.MAX_PRECISION).subtract(BigInteger.ONE);
    String two127 = BigInteger.ONE.shiftLeft(127).toString();
    String two128 = BigInteger.ONE.shiftLeft(128).toString();
    out.append("""

        ; The check layer (VARKA-360c1): w is a + b or a - b reduced into [-2^127, 2^127), the
        ; value the wrapped words hold, and C = 10^38 - 1.
        (define-fun k.wrap ((v Int)) Int (- (mod (+ v %1$s) %2$s) %1$s))
        """.formatted(two127, two128));
    for (String[] f : new String[][] {{"a + b", "(+ a b)"}, {"a - b", "(- a b)"}}) {
      check(out, f[0] + " over operands within 10^38 - 1: the wrapped value is within 10^38 - 1 "
          + "exactly where the exact one is", "unsat", List.of("(declare-const a Int)",
              "(declare-const b Int)", "(assert (and (<= (abs a) " + lit(c) + ") (<= (abs b) "
                  + lit(c) + ")))",
              "(assert (not (= (<= (abs (k.wrap " + f[1] + ")) " + lit(c) + ") (<= (abs " + f[1]
                  + ") " + lit(c) + "))))"));
    }
    DecimalWords top = DecimalWords.of(c);
    DecimalWords bottom = top.negate();
    String flip = "(< (c.flip %s) (c.flip %s))";
    String gt = "(or (> xh " + lit(top.hi()) + ") (and (= xh " + lit(top.hi()) + ") "
        + flip.formatted(lit(top.lo()), "xl") + "))";
    String ge = "(or (> xh " + lit(top.hi()) + ") (and (= xh " + lit(top.hi()) + ") "
        + "(<= (c.flip " + lit(top.lo()) + ") (c.flip xl))))";
    String lt = "(or (< xh " + lit(bottom.hi()) + ") (and (= xh " + lit(bottom.hi()) + ") "
        + flip.formatted("xl", lit(bottom.lo())) + "))";
    List<String> words = List.of("(declare-const xh Int)", "(declare-const xl Int)",
        "(assert (and (jlong.in xh) (jlong.in xl)))");
    String outside = "(> (abs (w.val xh (c.lo xl))) " + lit(c) + ")";
    var exact = new ArrayList<>(words);
    exact.add("(assert (not (= (or " + gt + " " + lt + ") " + outside + ")))");
    check(out, "the check over the words as Java longs fires exactly outside +-(10^38 - 1)",
        "unsat", exact);
    var planted = new ArrayList<>(words);
    planted.add("(assert (not (= (or " + ge + " " + lt + ") " + outside + ")))");
    check(out, "and with GE for GT it fires on 10^38 - 1 itself", "sat", planted);
  }

  /**
   * {@code decimal128.smt2}'s guard layer (VARKA-360's part 360c2): a rescale by {@code 10^k}
   * into 38 digits is behind the guard {@code |x| <= 10^(38 - k) - 1}, which holds exactly where
   * {@code |x * 10^k| <= 10^38 - 1}, for every {@code k} from 1 to 38; and the planted order, the
   * rescale first and the check on the wrapped product, admits the witness at {@code k = 1} whose
   * exact product leaves 38 digits.
   */
  private static void decimal128Guard(StringBuilder out) {
    BigInteger c = BigInteger.TEN.pow(DecimalWords.MAX_PRECISION).subtract(BigInteger.ONE);
    out.append("""

        ; The guard layer (VARKA-360c2): the operand's bound 10^(38 - k) - 1 is exact for a
        ; rescale by 10^k into 38 digits, and the planted order - the rescale first, the check on
        ; the wrapped product - passes a witness the guard rejects.
        """);
    for (int k = 1; k <= 38; k++) {
      BigInteger bound = BigInteger.TEN.pow(38 - k).subtract(BigInteger.ONE);
      check(out, "k = " + k + ": |x| <= 10^" + (38 - k) + " - 1 exactly where |x * 10^" + k
          + "| <= 10^38 - 1", "unsat", List.of("(declare-const x Int)",
              "(assert (not (= (<= (abs x) " + lit(bound) + ") (<= (abs (* x "
                  + lit(BigInteger.TEN.pow(k)) + ")) " + lit(c) + "))))"));
    }
    BigInteger witness = new BigInteger("94967449697919733291807668211216319782");
    check(out, "the planted order passes the witness: its product wrapped by 10 is inside 10^38 "
        + "- 1 though the guard rejects it", "sat",
        List.of("(assert (> (abs " + lit(witness) + ") "
                + lit(BigInteger.TEN.pow(37).subtract(BigInteger.ONE)) + "))",
            "(assert (<= (abs (k.wrap (* " + lit(witness) + " 10))) " + lit(c) + "))"));
  }

  /**
   * {@code decimal128.smt2}'s form C layers (VARKA-362b3): the 256-bit product of two 128-bit
   * values, {@code VarkaDecimalLowering.columnSum}'s {@code PairMul} with {@code words = 4} and
   * sign {@code TWOS}, and the guard of 'VARKA-362.md' 11.4.4. The direct statement over the
   * sixteen products, the folds and the carries does not decide under either pinned solver, so
   * the layers are separate lemmas the human proof composes: the ring sums the products to
   * {@code Xu * Yu}; the carry turns the columns and one pass into the words; the fold algebra
   * turns {@code Xu * Yu} into {@code X * Y}; the congruence lemma turns the words into the
   * product; and the check reads the words alone. These layers prove the four-limb pair network
   * ({@code rightLong = false}); the long-right arm the checked product also builds is not
   * covered here. Every product whose halves a carry reads is a named low and high half, so a
   * layer never writes a product through {@code mod} or {@code div}.
   */
  private static void decimal128FormC(StringBuilder out) {
    out.append("""

        ; Form C's layers (VARKA-362b3): PairMul with words = 4, the 256-bit product of two
        ; 128-bit values, and the guard of VARKA-362.md 11.4.4. x0..x3 and y0..y3 are the
        ; operands' 32-bit limbs, least significant first; Xu and Yu their unsigned values, sx
        ; and sy their sign words, X and Y their signed values. The direct claim does not decide
        ; under either solver, so the layers are separate lemmas: the carry and folds are linear
        ; in the products' named halves, the ring is one polynomial identity, and no product is
        ; written through mod or div.
        """);
    decimal128FormCRing(out);
    decimal128FormCCarry(out);
    decimal128FormCFolds(out);
    decimal128FormCComposition(out);
    decimal128FormCCheck(out);
    decimal128FormCPlant(out);
    decimal128FormCGrounds(out);
  }

  /** Form C's unsigned 128-bit value from a prefix and its four 32-bit limbs: {@code Xu}, {@code
   *  Yu}. */
  private static String formCValue(String prefix, String limb) {
    return "(+ " + prefix + "0 (* " + limb + " " + prefix + "1) (* " + lit(LIMB_BASE.pow(2)) + " "
        + prefix + "2) (* " + lit(LIMB_BASE.pow(3)) + " " + prefix + "3))";
  }

  /** Form C's eight limbs, each in {@code [0, 2^32)}. */
  private static List<String> formCLimbDecls() {
    var body = new ArrayList<String>();
    String limb = lit(LIMB_BASE);
    for (String v : List.of("x0", "x1", "x2", "x3", "y0", "y1", "y2", "y3")) {
      body.add("(declare-const " + v + " Int)");
      body.add("(assert (and (<= 0 " + v + ") (< " + v + " " + limb + ")))");
    }
    return body;
  }

  /** An SMT-LIB sum of the terms; a single term stays bare. */
  private static String formCSum(List<String> terms) {
    if (terms.size() == 1) {
      return terms.get(0);
    }
    return "(+ " + String.join(" ", terms) + ")";
  }

  /** The four 32-bit limbs of a 128-bit value, least significant first. */
  private static BigInteger[] formCLimbsOf(BigInteger value) {
    var limbs = new BigInteger[4];
    BigInteger rest = value;
    for (int i = 0; i < 4; i++) {
      limbs[i] = rest.and(LIMB_MASK);
      rest = rest.shiftRight(32);
    }
    return limbs;
  }

  /** The words of a form C column network at concrete limbs, and the carry out of the top
   *  column; {@code planted} sums column 1's two products in one 64-bit word before its halves. */
  private static FormCWords formCWords(BigInteger[] x, BigInteger[] y, boolean planted) {
    var cols = new BigInteger[8];
    for (int k = 0; k < 8; k++) {
      cols[k] = BigInteger.ZERO;
    }
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 4; j++) {
        if (planted && i + j == 1) {
          continue;
        }
        BigInteger p = x[i].multiply(y[j]);
        cols[i + j] = cols[i + j].add(p.and(LIMB_MASK));
        cols[i + j + 1] = cols[i + j + 1].add(p.shiftRight(32));
      }
    }
    if (planted) {
      BigInteger wrapped = x[0].multiply(y[1]).add(x[1].multiply(y[0])).and(WORD_MASK);
      cols[1] = cols[1].add(wrapped.and(LIMB_MASK));
      cols[2] = cols[2].add(wrapped.shiftRight(32));
    }
    boolean xNegative = x[3].compareTo(LIMB_HALF) >= 0;
    boolean yNegative = y[3].compareTo(LIMB_HALF) >= 0;
    BigInteger xLo = x[0].add(LIMB_BASE.multiply(x[1]));
    BigInteger xHi = x[2].add(LIMB_BASE.multiply(x[3]));
    BigInteger yLo = y[0].add(LIMB_BASE.multiply(y[1]));
    BigInteger yHi = y[2].add(LIMB_BASE.multiply(y[3]));
    BigInteger nxl = yNegative ? WORD_MASK.subtract(xLo) : BigInteger.ZERO;
    BigInteger nxh = yNegative ? WORD_MASK.subtract(xHi) : BigInteger.ZERO;
    BigInteger nyl = xNegative ? WORD_MASK.subtract(yLo) : BigInteger.ZERO;
    BigInteger nyh = xNegative ? WORD_MASK.subtract(yHi) : BigInteger.ZERO;
    cols[4] = cols[4].add(nyl.and(LIMB_MASK)).add(nxl.and(LIMB_MASK))
        .add(xNegative ? BigInteger.ONE : BigInteger.ZERO)
        .add(yNegative ? BigInteger.ONE : BigInteger.ZERO);
    cols[5] = cols[5].add(nyl.shiftRight(32)).add(nxl.shiftRight(32));
    cols[6] = cols[6].add(nyh.and(LIMB_MASK)).add(nxh.and(LIMB_MASK));
    cols[7] = cols[7].add(nyh.shiftRight(32)).add(nxh.shiftRight(32));
    for (int k = 1; k < 8; k++) {
      cols[k] = cols[k].add(cols[k - 1].shiftRight(32));
    }
    BigInteger value = BigInteger.ZERO;
    for (int k = 0; k < 8; k++) {
      value = value.add(cols[k].and(LIMB_MASK).multiply(LIMB_BASE.pow(k)));
    }
    return new FormCWords(value, cols[7].shiftRight(32));
  }

  /** A form C network's words' value and the carry out of its top column. */
  private record FormCWords(BigInteger value, BigInteger carry) {
  }

  /** A boundary ground of the check layer: a word value and whether the check passes there. */
  private record FormCGround(String label, BigInteger value, boolean passes) {
  }

  /** A concrete product the whole column network is checked at. */
  private record FormCProduct(String label, BigInteger x, BigInteger y) {
  }

  /**
   * Form C's ring layer: the sixteen limb products' weighted sum is {@code Xu * Yu}, stated whole
   * and row by row. A polynomial identity, not a carry network: no product is split here.
   */
  private static void decimal128FormCRing(StringBuilder out) {
    String limb = lit(LIMB_BASE);
    String xu = formCValue("x", limb);
    String yu = formCValue("y", limb);
    var whole = formCLimbDecls();
    var terms = new ArrayList<String>();
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 4; j++) {
        terms.add("(* " + lit(LIMB_BASE.pow(i + j)) + " x" + i + " y" + j + ")");
      }
    }
    whole.add("(assert (not (= (* " + xu + " " + yu + ") " + formCSum(terms) + ")))");
    check(out, "form C ring: the sixteen products' weighted sum is Xu * Yu", "unsat", whole);
    for (int i = 0; i < 4; i++) {
      var row = formCLimbDecls();
      var rowTerms = new ArrayList<String>();
      for (int j = 0; j < 4; j++) {
        rowTerms.add("(* " + lit(LIMB_BASE.pow(j)) + " x" + i + " y" + j + ")");
      }
      row.add("(assert (not (= (* x" + i + " " + yu + ") " + formCSum(rowTerms) + ")))");
      check(out, "form C ring row " + i + ": x" + i + " * Yu is its four products", "unsat", row);
    }
  }

  /**
   * Form C's carry layer: each product free in {@code [0, (2^32 - 1)^2]}, split into named low
   * and high halves; the columns and one carry pass give the words, no column passing
   * {@code Long.MAX_VALUE}, and the kept limbs plus the top carry are the products' weighted sum.
   * The ground runs every cell at {@code (2^32 - 1)^2}.
   */
  private static void decimal128FormCCarry(StringBuilder out) {
    String limb = lit(LIMB_BASE);
    var body = new ArrayList<String>();
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 4; j++) {
        String p = "p" + i + j;
        String l = "l" + i + j;
        String h = "h" + i + j;
        body.add("(declare-const " + p + " Int)");
        body.add("(assert (and (<= 0 " + p + ") (< " + p + " "
            + lit(LIMB_PRODUCT.add(BigInteger.ONE)) + ")))");
        body.add("(declare-const " + l + " Int) (declare-const " + h + " Int)");
        body.add("(assert (= " + p + " (+ " + l + " (* " + limb + " " + h + "))))");
        body.add("(assert (and (<= 0 " + l + ") (< " + l + " " + limb + ")))");
        body.add("(assert (<= 0 " + h + "))");
      }
    }
    for (int k = 0; k < 8; k++) {
      body.add("(declare-const r" + k + " Int) (declare-const q" + k + " Int)");
    }
    for (int k = 0; k < 8; k++) {
      var terms = new ArrayList<String>();
      for (int i = 0; i < 4; i++) {
        for (int j = 0; j < 4; j++) {
          if (i + j == k) {
            terms.add("l" + i + j);
          }
          if (i + j + 1 == k) {
            terms.add("h" + i + j);
          }
        }
      }
      String col = formCSum(terms);
      String carried = k == 0 ? col : "(+ " + col + " q" + (k - 1) + ")";
      body.add("(assert (<= " + carried + " " + lit(LONG_MAX) + "))");
      body.add("(assert (= " + carried + " (+ r" + k + " (* " + limb + " q" + k + "))))");
      body.add("(assert (and (<= 0 r" + k + ") (< r" + k + " " + limb + ")))");
    }
    var digits = new ArrayList<String>();
    for (int k = 0; k < 8; k++) {
      digits.add("(* " + lit(LIMB_BASE.pow(k)) + " r" + k + ")");
    }
    var product = new ArrayList<String>();
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 4; j++) {
        product.add("(* " + lit(LIMB_BASE.pow(i + j)) + " p" + i + j + ")");
      }
    }
    body.add("(assert (not (= (+ " + formCSum(digits) + " (* " + lit(LIMB_BASE.pow(8)) + " q7)) "
        + formCSum(product) + ")))");
    check(out, "form C carry: free products, one carry pass, no column wraps, words are the sum",
        "unsat", body);
    BigInteger square = LIMB_PRODUCT;
    var cols = new BigInteger[8];
    for (int k = 0; k < 8; k++) {
      cols[k] = BigInteger.ZERO;
    }
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 4; j++) {
        cols[i + j] = cols[i + j].add(square.and(LIMB_MASK));
        cols[i + j + 1] = cols[i + j + 1].add(square.shiftRight(32));
      }
    }
    BigInteger carry = BigInteger.ZERO;
    BigInteger digitsValue = BigInteger.ZERO;
    for (int k = 0; k < 8; k++) {
      BigInteger column = cols[k].add(carry);
      digitsValue = digitsValue.add(column.and(LIMB_MASK).multiply(LIMB_BASE.pow(k)));
      carry = column.shiftRight(32);
    }
    BigInteger total = BigInteger.ZERO;
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 4; j++) {
        total = total.add(square.multiply(LIMB_BASE.pow(i + j)));
      }
    }
    check(out, "form C carry ground: every product (2^32 - 1)^2 still carries to the sum", "unsat",
        List.of("(assert (not (= (+ " + lit(digitsValue) + " (* " + lit(LIMB_BASE.pow(8)) + " "
            + lit(carry) + ")) " + lit(total) + ")))"));
  }

  /**
   * Form C's TWOS folds: the complements' halves are named, so the words' value plus the last
   * carry is the free products' weighted sum plus the fold value (the embed); the fold value is
   * {@code -2^128 (sxf Yu + syf Xu)} modulo {@code 2^256} (the algebra); and that identity turns
   * {@code Xu * Yu} into {@code X * Y} modulo {@code 2^256}.
   */
  private static void decimal128FormCFolds(StringBuilder out) {
    String limb = lit(LIMB_BASE);
    String w128 = lit(LIMB_BASE.pow(4));
    String w160 = lit(LIMB_BASE.pow(5));
    String w192 = lit(LIMB_BASE.pow(6));
    String w224 = lit(LIMB_BASE.pow(7));
    String w256 = lit(LIMB_BASE.pow(8));
    String xLo = "(+ x0 (* " + limb + " x1))";
    String xHi = "(+ x2 (* " + limb + " x3))";
    String yLo = "(+ y0 (* " + limb + " y1))";
    String yHi = "(+ y2 (* " + limb + " y3))";
    String sx = "(ite (>= x3 " + lit(LIMB_HALF) + ") (- 1) 0)";
    String sy = "(ite (>= y3 " + lit(LIMB_HALF) + ") (- 1) 0)";
    String sxf = "(ite (>= x3 " + lit(LIMB_HALF) + ") 1 0)";
    String syf = "(ite (>= y3 " + lit(LIMB_HALF) + ") 1 0)";
    String xu = formCValue("x", limb);
    String yu = formCValue("y", limb);
    var body = formCLimbDecls();
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 4; j++) {
        String p = "p" + i + j;
        String l = "l" + i + j;
        String h = "h" + i + j;
        body.add("(declare-const " + p + " Int)");
        body.add("(assert (and (<= 0 " + p + ") (< " + p + " "
            + lit(LIMB_PRODUCT.add(BigInteger.ONE)) + ")))");
        body.add("(declare-const " + l + " Int) (declare-const " + h + " Int)");
        body.add("(assert (= " + p + " (+ " + l + " (* " + limb + " " + h + "))))");
        body.add("(assert (and (<= 0 " + l + ") (< " + l + " " + limb + ")))");
        body.add("(assert (and (<= 0 " + h + ") (< " + h + " " + limb + ")))");
      }
    }
    String[][] complements = {{"nxl", xLo, sy}, {"nxh", xHi, sy}, {"nyl", yLo, sx},
        {"nyh", yHi, sx}};
    for (String[] c : complements) {
      body.add("(declare-const " + c[0] + " Int) (declare-const " + c[0] + "Lo Int) "
          + "(declare-const " + c[0] + "Hi Int)");
      body.add("(assert (= " + c[0] + " (+ " + c[0] + "Lo (* " + limb + " " + c[0] + "Hi))))");
      body.add("(assert (and (<= 0 " + c[0] + "Lo) (< " + c[0] + "Lo " + limb + ") (<= 0 " + c[0]
          + "Hi) (< " + c[0] + "Hi " + limb + ")))");
      body.add("(assert (= " + c[0] + " (ite (= " + c[2] + " (- 1)) (- " + lit(WORD_MASK) + " "
          + c[1] + ") 0)))");
    }
    var cols = new ArrayList<List<String>>();
    for (int k = 0; k < 8; k++) {
      cols.add(new ArrayList<String>());
    }
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 4; j++) {
        cols.get(i + j).add("l" + i + j);
        cols.get(i + j + 1).add("h" + i + j);
      }
    }
    cols.get(4).addAll(List.of("nylLo", "nxlLo", sxf, syf));
    cols.get(5).addAll(List.of("nylHi", "nxlHi"));
    cols.get(6).addAll(List.of("nyhLo", "nxhLo"));
    cols.get(7).addAll(List.of("nyhHi", "nxhHi"));
    for (int k = 0; k < 8; k++) {
      String col = formCSum(cols.get(k));
      String carried = k == 0 ? col : "(+ " + col + " q" + (k - 1) + ")";
      body.add("(declare-const r" + k + " Int) (declare-const q" + k + " Int)");
      body.add("(assert (= " + carried + " (+ r" + k + " (* " + limb + " q" + k + "))))");
      body.add("(assert (and (<= 0 r" + k + ") (< r" + k + " " + limb + ")))");
      body.add("(assert (< " + carried + " " + lit(LONG_MAX) + "))");
    }
    var vTerms = new ArrayList<String>();
    for (int k = 0; k < 8; k++) {
      vTerms.add("(* " + lit(LIMB_BASE.pow(k)) + " r" + k + ")");
    }
    String v = formCSum(vTerms);
    String foldValue = "(+ (* " + w128 + " (+ nylLo nxlLo " + sxf + " " + syf + ")) (* " + w160
        + " (+ nylHi nxlHi)) (* " + w192 + " (+ nyhLo nxhLo)) (* " + w224
        + " (+ nyhHi nxhHi)))";
    var total = new ArrayList<String>();
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 4; j++) {
        total.add("(* " + lit(LIMB_BASE.pow(i + j)) + " p" + i + j + ")");
      }
    }
    total.add(foldValue);
    body.add("(assert (not (= " + formCSum(total) + " (+ " + v + " (* " + w256 + " q7)))))");
    check(out, "form C fold embed: free products and the folds give the words modulo 2^256",
        "unsat", body);
    var algebra = formCLimbDecls();
    algebra.add("(assert (not (= (mod (+ " + formCFoldValue(limb, w128, w160, w192, w224) + " (* "
        + w128 + " (+ (* " + sxf + " " + yu + ") (* " + syf + " " + xu + ")))) " + w256
        + ") 0)))");
    check(out, "form C fold algebra: the folds subtract 2^128 (sxf Yu + syf Xu) modulo 2^256",
        "unsat", algebra);
    var identity = formCLimbDecls();
    identity.add("(assert (not (= (mod (- (* (- " + xu + " (* " + w128 + " " + sxf + ")) (- " + yu
        + " (* " + w128 + " " + syf + "))) (- (* " + xu + " " + yu + ") (* " + w128 + " (+ (* "
        + sxf + " " + yu + ") (* " + syf + " " + xu + "))))) " + w256 + ") 0)))");
    check(out, "form C fold identity: X * Y is Xu * Yu - 2^128 (sxf Yu + syf Xu) mod 2^256",
        "unsat", identity);
  }

  /** The fold value as an exact integer: each complemented 64-bit limb split by {@code mod} and
   *  {@code div} of the complement, which is linear in the limbs, never a product. */
  private static String formCFoldValue(String limb, String w128, String w160, String w192,
      String w224) {
    String xLo = "(+ x0 (* " + limb + " x1))";
    String xHi = "(+ x2 (* " + limb + " x3))";
    String yLo = "(+ y0 (* " + limb + " y1))";
    String yHi = "(+ y2 (* " + limb + " y3))";
    String sx = "(ite (>= x3 " + lit(LIMB_HALF) + ") (- 1) 0)";
    String sy = "(ite (>= y3 " + lit(LIMB_HALF) + ") (- 1) 0)";
    String sxf = "(ite (>= x3 " + lit(LIMB_HALF) + ") 1 0)";
    String syf = "(ite (>= y3 " + lit(LIMB_HALF) + ") 1 0)";
    String nxl = "(ite (= " + sy + " (- 1)) (- " + lit(WORD_MASK) + " " + xLo + ") 0)";
    String nxh = "(ite (= " + sy + " (- 1)) (- " + lit(WORD_MASK) + " " + xHi + ") 0)";
    String nyl = "(ite (= " + sx + " (- 1)) (- " + lit(WORD_MASK) + " " + yLo + ") 0)";
    String nyh = "(ite (= " + sx + " (- 1)) (- " + lit(WORD_MASK) + " " + yHi + ") 0)";
    String lo = "(mod %s " + limb + ")";
    String hi = "(div %s " + limb + ")";
    return "(+ (* " + w128 + " (+ " + lo.formatted(nyl) + " " + lo.formatted(nxl) + " " + sxf
        + " " + syf + ")) (* " + w160 + " (+ " + hi.formatted(nyl) + " " + hi.formatted(nxl)
        + ")) (* " + w192 + " (+ " + lo.formatted(nyh) + " " + lo.formatted(nxh) + ")) (* "
        + w224 + " (+ " + hi.formatted(nyh) + " " + hi.formatted(nxh) + ")))";
  }

  /**
   * Form C's composition lemmas: a 256-bit word value in {@code [-2^255, 2^255)} congruent to a
   * {@code P} with {@code |P| < 2^255} is {@code P}; and two operands within {@code 2^127} give a
   * product within {@code 2^254}, hence below {@code 2^255}.
   */
  private static void decimal128FormCComposition(StringBuilder out) {
    String two255 = lit(BigInteger.ONE.shiftLeft(255));
    String two254 = lit(BigInteger.ONE.shiftLeft(254));
    String two127 = lit(BigInteger.ONE.shiftLeft(127));
    check(out, "form C compose: a 256-bit word value congruent to P with |P| < 2^255 is P",
        "unsat", List.of("(declare-const V Int)",
            "(assert (and (<= (- " + two255 + ") V) (< V " + two255 + ")))",
            "(declare-const P Int)", "(declare-const m Int)",
            "(assert (< (abs P) " + two255 + "))",
            "(assert (= V (+ P (* " + lit(LIMB_BASE.pow(8)) + " m))))",
            "(assert (not (= m 0)))"));
    check(out, "form C compose: 128-bit operands' product is below 2^254, hence below 2^255",
        "unsat", List.of("(declare-const X Int)", "(declare-const Y Int)",
            "(assert (<= (abs X) " + two127 + "))",
            "(assert (<= (abs Y) " + two127 + "))",
            "(assert (not (<= (abs (* X Y)) " + two254 + ")))"));
  }

  /**
   * The check layer of 'VARKA-362.md' 11.4.4: the words {@code w0, w1} read unsigned and
   * {@code w2, w3} signed, the sign word {@code s}, the upper words a sign extension, the low
   * 128-bit value {@code vlo} outside its bound, and the 256-bit value {@code V}; from the words
   * alone, {@code upper and not outside} holds exactly where {@code |V| <= 10^38 - 1}. The eight
   * grounds are the bound and one past it at each end, and the four 128-bit corner values.
   */
  private static void decimal128FormCCheck(StringBuilder out) {
    BigInteger b = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    String two63 = lit(BigInteger.ONE.shiftLeft(63));
    String two64 = lit(WORD);
    String two128 = lit(LIMB_BASE.pow(4));
    String two192 = lit(LIMB_BASE.pow(6));
    String two256 = lit(LIMB_BASE.pow(8));
    String s = "(ite (>= w1 " + two63 + ") (- 1) 0)";
    String upper = "(or (and (= " + s + " 0) (= w2 0) (= w3 0)) (and (= " + s
        + " (- 1)) (= w2 (- 1)) (= w3 (- 1))))";
    String w1s = "(ite (>= w1 " + two63 + ") (- w1 " + two64 + ") w1)";
    String vlo = "(+ w0 (* " + two64 + " " + w1s + "))";
    String outside = "(or (> " + vlo + " " + lit(b) + ") (< " + vlo + " (- " + lit(b) + ")))";
    String w2u = "(ite (< w2 0) (+ w2 " + two64 + ") w2)";
    String w3u = "(ite (< w3 0) (+ w3 " + two64 + ") w3)";
    String v = "(- (+ w0 (* " + two64 + " w1) (* " + two128 + " " + w2u + ") (* " + two192 + " "
        + w3u + ")) (* " + two256 + " (ite (< w3 0) 1 0)))";
    String pass = "(and " + upper + " (not " + outside + "))";
    var header = List.of(
        "(declare-const w0 Int)", "(assert (and (<= 0 w0) (< w0 " + two64 + ")))",
        "(declare-const w1 Int)", "(assert (and (<= 0 w1) (< w1 " + two64 + ")))",
        "(declare-const w2 Int)",
        "(assert (and (<= (- " + two63 + ") w2) (< w2 " + two63 + ")))",
        "(declare-const w3 Int)",
        "(assert (and (<= (- " + two63 + ") w3) (< w3 " + two63 + ")))");
    var main = new ArrayList<>(header);
    main.add("(assert (not (= " + pass + " (<= (abs " + v + ") " + lit(b) + "))))");
    check(out, "form C check: upper | outside is 0 exactly where |V| <= 10^38 - 1", "unsat", main);
    BigInteger two127 = BigInteger.ONE.shiftLeft(127);
    var grounds = List.of(
        new FormCGround("B itself", b, true),
        new FormCGround("B + 1", b.add(BigInteger.ONE), false),
        new FormCGround("-B", b.negate(), true),
        new FormCGround("-B - 1", b.negate().subtract(BigInteger.ONE), false),
        new FormCGround("2^127", two127, false),
        new FormCGround("-2^127", two127.negate(), false),
        new FormCGround("2^127 - 1", two127.subtract(BigInteger.ONE), false),
        new FormCGround("-2^127 - 1", two127.negate().subtract(BigInteger.ONE), false));
    for (FormCGround g : grounds) {
      var body = new ArrayList<>(header);
      body.add("(assert (= " + v + " " + lit(g.value()) + "))");
      body.add("(assert (not (= " + pass + " " + g.passes() + ")))");
      check(out, "form C check ground at " + g.label() + ": the check "
          + (g.passes() ? "passes" : "fires"), "unsat", body);
    }
  }

  /**
   * The plant, {@code PlantedFault.COLUMN_ONE_ONE_WORD}, at the plan's witness
   * {@code (2^64 - 1)(2^34 - 1)}: the two column-1 products summed in one wrapping long lose the
   * carry, so the planted words are not the product ({@code sat}); the unplanted network at the
   * same operands is the product (the control, {@code unsat}). Both are concrete, so the claim is
   * a constant comparison and needs no {@code mod} or {@code div}.
   */
  private static void decimal128FormCPlant(StringBuilder out) {
    BigInteger[] x = {LIMB_MASK, LIMB_MASK, BigInteger.ZERO, BigInteger.ZERO};
    BigInteger[] y = {LIMB_MASK, BigInteger.valueOf(3), BigInteger.ZERO, BigInteger.ZERO};
    BigInteger xv = x[0].add(LIMB_BASE.multiply(x[1]));
    BigInteger yv = y[0].add(LIMB_BASE.multiply(y[1]));
    BigInteger product = xv.multiply(yv).mod(LIMB_BASE.pow(8));
    FormCWords planted = formCWords(x, y, true);
    FormCWords control = formCWords(x, y, false);
    check(out, "form C plant COLUMN_ONE_ONE_WORD at (2^64 - 1)(2^34 - 1): the words are wrong",
        "sat", List.of("(assert (not (= " + lit(planted.value()) + " " + lit(product) + ")))"));
    check(out, "form C control: the unplanted network at the same operands is the product",
        "unsat", List.of("(assert (not (= " + lit(control.value()) + " " + lit(product) + ")))"));
  }

  /**
   * The product grounds: the whole column network at the bound's edges, concretely, asserting the
   * words' value is the product and the top carry is zero; and the ring at every limb
   * {@code 2^32 - 1}. The constants are computed by the generator, so a ground catches the
   * generator's model disagreeing with itself; the network's form is stated symbolically by the
   * layers above. The two sign orders at the negative bound swap which operand is negative, and
   * because the network is symmetric their word value and product are the same constant.
   */
  private static void decimal128FormCGrounds(StringBuilder out) {
    BigInteger b = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    BigInteger nineteen = BigInteger.TEN.pow(19).subtract(BigInteger.ONE);
    var cases = List.of(
        new FormCProduct("1 * B", BigInteger.ONE, b),
        new FormCProduct("1 * (B + 1)", BigInteger.ONE, b.add(BigInteger.ONE)),
        new FormCProduct("-1 * (B + 1)", BigInteger.ONE.negate(), b.add(BigInteger.ONE)),
        new FormCProduct("1 * (-B - 1)", BigInteger.ONE, b.add(BigInteger.ONE).negate()),
        new FormCProduct("(10^19 - 1)^2", nineteen, nineteen));
    for (FormCProduct c : cases) {
      FormCWords words = formCWords(formCLimbsOf(c.x().mod(LIMB_BASE.pow(4))),
          formCLimbsOf(c.y().mod(LIMB_BASE.pow(4))), false);
      BigInteger product = c.x().multiply(c.y()).mod(LIMB_BASE.pow(8));
      check(out, "form C product ground at " + c.label() + ": the words are the product", "unsat",
          List.of("(assert (not (and (= " + lit(words.value()) + " " + lit(product) + ") (= "
              + lit(words.carry()) + " 0))))"));
    }
    BigInteger max = BigInteger.ZERO;
    BigInteger total = BigInteger.ZERO;
    for (int i = 0; i < 4; i++) {
      max = max.add(LIMB_MASK.multiply(LIMB_BASE.pow(i)));
      for (int j = 0; j < 4; j++) {
        total = total.add(LIMB_PRODUCT.multiply(LIMB_BASE.pow(i + j)));
      }
    }
    check(out, "form C ring ground: all limbs 2^32 - 1, the products sum to Xu * Yu", "unsat",
        List.of("(assert (not (= " + lit(total) + " " + lit(max.multiply(max)) + ")))"));
  }

  /**
   * {@code decimal128.smt2}'s sum layer (VARKA-360): the uncapped sum and difference over the words
   * as the kernel computes them, Java's wrapping longs, the carry the unsigned compare
   * {@code ULT(s.lo, x.lo)} and the borrow {@code ULT(x.lo, y.lo)} as 1 or 0
   * ({@code VarkaDecimalCompiler.carry} and {@code borrow}). The words are first proven to hold
   * {@code x + y} and {@code x - y} modulo {@code 2^128} for every pair of 128-bit values, the
   * ring layer of the add; then for each result precision {@code P} from 19 to 38, operands
   * within {@code 10^(P - 1) - 1}, which Spark's type rule gives each operand of a sum typed
   * {@code (P, S)} at scale {@code S}, give words holding the exact result, within
   * {@code 10^P - 1}; and one digit wider, operands within {@code 10^P - 1}, the words have a
   * witness past {@code 10^P - 1}, and at 38 digits one where they wrap, so the operands' bound
   * is what keeps the words exact and within the type.
   */
  private static void decimal128Sum(StringBuilder out, String two64) {
    String two128 = BigInteger.ONE.shiftLeft(128).toString();
    out.append("""

        ; The sum layer (VARKA-360): s.lo = x.lo + y.lo and s.hi = x.hi + y.hi + ULT(s.lo, x.lo),
        ; d.lo = x.lo - y.lo and d.hi = x.hi - y.hi - ULT(x.lo, y.lo), every operation a wrapping
        ; Java long one and each unsigned compare 1 or 0.
        (define-fun s.lo ((xl Int) (yl Int)) Int (jlong.add xl yl))
        (define-fun s.hi ((xh Int) (xl Int) (yh Int) (yl Int)) Int
          (jlong.add (jlong.add xh yh) (ite (< (c.flip (s.lo xl yl)) (c.flip xl)) 1 0)))
        (define-fun d.lo ((xl Int) (yl Int)) Int (jlong.sub xl yl))
        (define-fun d.hi ((xh Int) (xl Int) (yh Int) (yl Int)) Int
          (jlong.sub (jlong.sub xh yh) (ite (< (c.flip xl) (c.flip yl)) 1 0)))
        """);
    List<String> longs = List.of("(declare-const xh Int)", "(declare-const xl Int)",
        "(declare-const yh Int)", "(declare-const yl Int)",
        "(assert (and (jlong.in xh) (jlong.in xl) (jlong.in yh) (jlong.in yl)))");
    String vx = "(w.val xh (c.lo xl))";
    String vy = "(w.val yh (c.lo yl))";
    String sum = "(w.val (s.hi xh xl yh yl) (c.lo (s.lo xl yl)))";
    String diff = "(w.val (d.hi xh xl yh yl) (c.lo (d.lo xl yl)))";
    String[][] forms = {{"x + y", sum, "(+ " + vx + " " + vy + ")"},
        {"x - y", diff, "(- " + vx + " " + vy + ")"}};
    for (String[] f : forms) {
      var ring = new ArrayList<>(longs);
      ring.add("(assert (not (= (mod (- " + f[1] + " " + f[2] + ") " + two128 + ") 0)))");
      check(out, f[0] + " over the words, the carry an unsigned compare, is the value's modulo "
          + "2^128", "unsat", ring);
    }
    for (int p = VarkaLeafNodes.DecimalColumn.MAX_LONG_PRECISION + 1;
        p <= org.apache.spark.sql.types.DecimalType.MAX_PRECISION(); p++) {
      String operand = lit(BigInteger.TEN.pow(p - 1).subtract(BigInteger.ONE));
      String wider = lit(BigInteger.TEN.pow(p).subtract(BigInteger.ONE));
      for (String[] f : forms) {
        var exact = new ArrayList<>(longs);
        exact.add("(assert (and (<= (abs " + vx + ") " + operand + ") (<= (abs " + vy + ") "
            + operand + ")))");
        exact.add("(assert (not (and (= " + f[1] + " " + f[2] + ") (<= (abs " + f[1] + ") "
            + wider + "))))");
        check(out, "precision " + p + ": " + f[0] + " over operands within 10^" + (p - 1)
            + " - 1 is exact and within 10^" + p + " - 1", "unsat", exact);
        var past = new ArrayList<>(longs);
        past.add("(assert (and (<= (abs " + vx + ") " + wider + ") (<= (abs " + vy + ") " + wider
            + ")))");
        // The kernel's words, not the integers, leave the type's bound, and at 38 digits they
        // wrap: the operands' bound is what keeps the words exact and within the type.
        past.add(p == org.apache.spark.sql.types.DecimalType.MAX_PRECISION()
            ? "(assert (not (= " + f[1] + " " + f[2] + ")))"
            : "(assert (> (abs " + f[1] + ") " + wider + "))");
        check(out, "and over operands one digit wider, " + f[0] + " over the words "
            + (p == org.apache.spark.sql.types.DecimalType.MAX_PRECISION() ? "wraps"
                : "passes 10^" + p + " - 1"), "sat", past);
      }
    }
  }

  /**
   * {@code decimal128.smt2}'s carry layer for the comparisons: the words as the kernel holds
   * them, Java longs in {@code [-2^63, 2^63)}, the low word's value being the long read
   * {@code mod 2^64}. An unsigned compare is {@code Long.compareUnsigned}'s, the signed compare
   * with both sign bits flipped, which is {@code jlong.add x jlong.MIN}; each lowering over the
   * longs then equals the comparison of the values. A value within 18 digits joins a pair as its
   * long and the sign extension {@code x >> 63}, and those words hold {@code x}. The negation's
   * words ({@code DecimalWords.negatedLow} and {@code negatedHigh}) hold {@code -v}, the borrow
   * stated as {@code ite(lo = 0, 1, 0)}, for every value within 38 digits, and with the borrow
   * left out they do not; {@code abs}'s blend on the high word's sign holds {@code |v|}.
   */
  private static void decimal128Carry(StringBuilder out, String two64) {
    out.append("""

        ; The carry layer: each word a Java long, the low one's value the long mod 2^64, and
        ; ULT(a, b) the signed compare of a and b with their sign bits flipped.
        (define-fun c.lo ((l Int)) Int (mod l %1$s))
        (define-fun c.flip ((l Int)) Int (jlong.add l jlong.MIN))
        """.formatted(two64));
    List<String> longs = List.of("(declare-const xh Int)", "(declare-const xl Int)",
        "(declare-const yh Int)", "(declare-const yl Int)",
        "(assert (and (jlong.in xh) (jlong.in xl) (jlong.in yh) (jlong.in yl)))");
    String vx = "(w.val xh (c.lo xl))";
    String vy = "(w.val yh (c.lo yl))";
    String ult = "(< (c.flip %s) (c.flip %s))";
    String ule = "(<= (c.flip %s) (c.flip %s))";
    String[][] forms = {
        {"<", "(or (< xh yh) (and (= xh yh) " + ult.formatted("xl", "yl") + "))",
            "(< " + vx + " " + vy + ")"},
        {"<=", "(or (< xh yh) (and (= xh yh) " + ule.formatted("xl", "yl") + "))",
            "(<= " + vx + " " + vy + ")"},
        {"=", "(and (= xh yh) (= xl yl))", "(= " + vx + " " + vy + ")"},
        {">", "(or (< yh xh) (and (= yh xh) " + ult.formatted("yl", "xl") + "))",
            "(> " + vx + " " + vy + ")"},
        {">=", "(or (< yh xh) (and (= yh xh) " + ule.formatted("yl", "xl") + "))",
            "(>= " + vx + " " + vy + ")"},
    };
    for (String[] f : forms) {
      var body = new ArrayList<>(longs);
      body.add("(assert (not (= " + f[1] + " " + f[2] + ")))");
      check(out, "x " + f[0] + " y over the words as Java longs is the comparison of the values",
          "unsat", body);
    }
    check(out, "a long and its sign extension x >> 63 are the words of the long's value",
        "unsat", List.of("(declare-const x Int)", "(assert (jlong.in x))",
            "(assert (not (= (w.val (jlong.shr x 63) (c.lo x)) x)))"));
    decimal128Negation(out, longs, vx);
  }

  /**
   * The negation and {@code abs} of {@code decimal128.smt2}'s carry layer: over the words of a
   * value {@code |v| <= 10^38 - 1} as Java longs, {@code lo' = -lo} and
   * {@code hi' = ~hi + ite(lo = 0, 1, 0)}, both wrapping, are the words of {@code -v}, so the
   * high word never wraps; the same without the borrow is refuted; and {@code abs}, each word
   * the negation's where {@code hi < 0} and its own elsewhere, is {@code |v|}.
   */
  private static void decimal128Negation(StringBuilder out, List<String> longs, String vx) {
    BigInteger bound = BigInteger.TEN.pow(DecimalWords.MAX_PRECISION).subtract(BigInteger.ONE);
    String within = "(assert (<= (abs " + vx + ") " + bound + "))";
    String lo = "(jlong.neg xl)";
    String hi = "(jlong.add (jlong.not xh) (ite (= xl 0) 1 0))";
    String negated = "(w.val " + hi + " (c.lo " + lo + "))";
    out.append("""

        ; The negation over the words: -v = ~v + 1, so lo' = -lo and hi' = ~hi + borrow, the
        ; borrow 1 exactly where lo = 0, both wrapping as Java's longs do. abs(v) takes each word
        ; of -v where hi < 0 and its own word elsewhere.
        """);
    var body = new ArrayList<>(longs);
    body.add(within);
    body.add("(assert (not (= " + negated + " (- " + vx + "))))");
    check(out, "lo' = -lo and hi' = ~hi + (lo = 0) are the words of -v for |v| <= 10^38 - 1",
        "unsat", body);
    var noBorrow = new ArrayList<>(longs);
    noBorrow.add(within);
    noBorrow.add("(assert (not (= (w.val (jlong.not xh) (c.lo " + lo + ")) (- " + vx + "))))");
    check(out, "and without the borrow they are not", "sat", noBorrow);
    var abs = new ArrayList<>(longs);
    abs.add(within);
    abs.add("(assert (not (= (w.val (ite (< xh 0) " + hi + " xh) (c.lo (ite (< xh 0) " + lo
        + " xl))) (abs " + vx + "))))");
    check(out, "abs over the words, blended on hi < 0, is |v| for |v| <= 10^38 - 1", "unsat",
        abs);
  }

  // -----------------------------------------------------------------------------------------
  // The HALF_UP rescale down by 10^k (VARKA-363).
  // -----------------------------------------------------------------------------------------

  /**
   * {@code decimal_scale.smt2}: the table of {@link VarkaDecimalScale} and the identities it rests
   * on, over integers at full width. Every multiplier and divisor is a constant, so each claim is
   * linear in its unknowns, though the file declares {@code QF_NIA} as the other integer files do.
   * Per table entry, the constant's claim to the entry's first failure, which lies past the
   * pre-shifted bound, and the failure itself; per {@code k}, the two identities of VARKA-363 2.3,
   * which compose with the claim into the whole division. As one check the nested divisions are
   * beyond cvc5 at 256 bits, where each step alone is instant, so the suite holds the composition
   * to {@code BigDecimal}; per digit count and {@code k}, the
   * precision-loss lemma of 2.4; per quotient digit count and {@code k}, the bounds of 0.7; per
   * two-word table entry, the {@code HALF_UP} carry network of {@code N * c + 2^L} (2.3); per
   * four-word table entry, the same network at the four-word cap; per two-word table entry, the
   * {@code DOWN} network of {@code N * c}, which rows 351 and 364 call (11.4.2, 12); the concrete
   * grounds of the four-word {@code HALF_UP} and two-word {@code DOWN} layers at {@code Nmax}; the
   * planted column-1 sum (2.7) at the two- and four-word rungs; and the {@code 10^38} check of
   * 11.4.5 and its boundary grounds.
   */
  static String decimalScale() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The HALF_UP division of a decimal's unscaled value by 10^k (VARKA-363 2.3), as
        ; VarkaDecimalScale tabulates it. For a magnitude n >= 0:
        ;
        ;   N = floor(n / 2^(k-1))                          the pre-shift
        ;   floor(N / 5^k) = floor(2n / 10^k)               identity (1)
        ;   HALF_UP(n / 10^k) = floor((floor(2n / 10^k) + 1) / 2) = floor((2n + 10^k) / 2*10^k)
        ;                                                   identity (2)
        ;   floor(N / 5^k) = floor(N * c / 2^L)             the constant, for N <= Nmax
        ;
        ; Per table entry (k, bound): the constant's claim over [0, F - 1], F the entry's first
        ; failure, which is past Nmax and so covers [0, Nmax], and the failure at F itself (so the
        ; table finds where the constant stops, not only that it holds). Every multiplier and
        ; divisor is a constant, so each claim is linear. The three steps compose: the claim,
        ; then (1) and (2), give the division over [0, bound]; as one check the nested divisions
        ; are out of cvc5's reach at 256 bits, and VarkaDecimalScaleSuite holds the composition
        ; to BigDecimal. The precision-loss lemma (2.4) and the bounds of the 10^38 check (0.7)
        ; follow. A refuted neighbour of each identity shows the statement is not vacuous.
        ;
        ; Per two-word table entry, the HALF_UP carry network of N * c + 2^L (2.3): no limb
        ; column's sum reaches 2^63, the last carry is 0, and the kept limbs are the product's
        ; digits. Per four-word table entry the same network at the lane's four-word cap, and per
        ; two-word table entry the DOWN network of N * c that rows 351 and 364 call (11.4.2, 12).
        ; Then the concrete grounds of both layers at Nmax, the 10^38 check of 11.4.5, and the
        ; planted column-1 sum (2.7): refuted where it cannot fire and witnessed where it can.
        ;
        ; The split form of two scales (11.4.6), per k from 1 to 32: T1 and T0, the rescaled
        ; coarser operand beside the finer one's magnitude rounded HALF_UP and one less, are
        ; HALF_UP of the exact sum; the plant that always takes T1 is refuted at k = 1.
        ;
        ; The digit form of two scales (11.4.7), per j from 1 to 31: the four HALF_UP divisions
        ; of a magnitude plus a constant give the last digit of each operand, the count of half
        ; points below the exact value and the tie's direction, and the picked answer is HALF_UP
        ; of the exact sum; each division is stated as its floor identity, which the table part
        ; proves the node's network computes; the plant that always takes Tg is refuted at j = 1.
        """);
    out.append(RENDERED);
    String n = "(declare-const n Int)";
    String big = "(declare-const e Int) (declare-const f Int)";
    for (int k = VarkaDecimalScale.MIN_K; k <= VarkaDecimalScale.MAX_K; k++) {
      BigInteger two = BigInteger.ONE.shiftLeft(k - 1);
      BigInteger five = BigInteger.valueOf(5).pow(k);
      BigInteger ten = BigInteger.TEN.pow(k);
      String nn = "(div n " + two + ")";
      check(out, "k = " + k + ": floor(floor(n / 2^" + (k - 1) + ") / 5^" + k + ") is floor(2n / "
          + "10^" + k + ") for every n >= 0 (1)", "unsat", List.of(n, "(assert (>= n 0))",
              "(assert (not (= (div " + nn + " " + five + ") (div (* 2 n) " + ten + "))))"));
      check(out, "and one more than 5^" + k + " as the divisor is not (1)", "sat", List.of(n,
          "(assert (>= n 0))", "(assert (not (= (div " + nn + " " + five.add(BigInteger.ONE)
              + ") (div (* 2 n) " + ten + "))))"));
      check(out, "k = " + k + ": floor((floor(2n / 10^" + k + ") + 1) / 2) is the half-up "
          + "quotient floor((2n + 10^" + k + ") / 2 * 10^" + k + ") (2)", "unsat", List.of(n,
              "(assert (>= n 0))", "(assert (not (= (div (+ (div (* 2 n) " + ten + ") 1) 2) "
                  + halfUp("n", ten) + ")))"));
      check(out, "and without the + 1 it is not (2)", "sat", List.of(n, "(assert (>= n 0))",
          "(assert (not (= (div (div (* 2 n) " + ten + ") 2) " + halfUp("n", ten) + ")))"));
    }
    for (VarkaDecimalScale.Entry entry : VarkaDecimalScale.TABLE) {
      int k = entry.k();
      BigInteger five = entry.divisor();
      BigInteger power = BigInteger.ONE.shiftLeft(entry.shift());
      BigInteger first = entry.firstFailure();
      String claim = "(not (= (div (* n " + entry.multiplier() + ") " + power + ") (div n "
          + five + ")))";
      String shape = "k = " + k + ", bound " + entry.bound().bitLength() + " bits (" + entry.bound()
          + ")";
      if (first.compareTo(entry.maxPreShifted()) <= 0) {
        throw new IllegalStateException("the first failure is inside the bound: " + entry);
      }
      check(out, shape + ": floor(N * " + entry.multiplier() + " / 2^" + entry.shift() + ") is "
          + "floor(N / 5^" + k + ") for N <= " + first.subtract(BigInteger.ONE) + ", past Nmax = "
          + entry.maxPreShifted(), "unsat", List.of(n,
              "(assert (and (<= 0 n) (<= n " + first.subtract(BigInteger.ONE) + ")))",
              "(assert " + claim + ")"));
      check(out, "and N = " + first + ", the first failure, is not", "sat", List.of(n,
          "(assert (= n " + first + "))", "(assert " + claim + ")"));
    }
    carryNetwork(out);
    cutCheck(out);
    splitClaim(out);
    digitClaim(out);
    precisionLossLemma(out, big);
    checkBounds(out, n);
    return out.toString();
  }

  /** The limb width, {@code 2^32}, as an SMT-LIB literal. */
  private static final String LIMB = "4294967296";

  /** The lane's two-word and four-word dividend widths, in bits. */
  private static final int TWO_WORD_BITS = 128;
  private static final int FOUR_WORD_BITS = 256;

  /**
   * VARKA-363 2.3, 2.7 and 11.4.5: {@code VarkaDecimalLowering}'s network for {@code N * c + 2^L}
   * (the {@code HALF_UP} layer) and {@code N * c} (the {@code DOWN} layer), transcribed from the
   * lowering: the pre-shifted dividend's 32-bit limbs within {@code Nmax}, each nonzero constant
   * limb's product split into a low and a high half by a named quotient, the halves and
   * {@code 2^L} summed into their columns, and one carry pass, each column's sum split into its
   * kept limb and its carry. The claim: no column's sum reaches {@code 2^63}, so no long wraps,
   * the last carry is 0, and the kept limbs are the digits of the product, so the word the
   * lowering reads from them is the quotient's.
   *
   * <p>The {@code HALF_UP} layer is rendered per entry of a two-word rung (363a2's callers) and
   * then per entry of a four-word rung (11.4.5's cut product), the four-word cap being the
   * lane's. The {@code DOWN} layer is rendered at the two-word rungs alone: rows 351 and 364
   * call {@code ScaleDown(..., DOWN)} over two-word magnitudes (12), and no caller reaches a
   * four-word {@code DOWN}, so that layer was measured and left out (363b3's record).
   *
   * <p>The planted column-1 sum of 2.7, two products in one wrapping word, then: it cannot
   * change the limbs at the class C sum's entry, whose two low constant limbs sum below
   * {@code 2^32}; it does at {@code k = 1} under {@code 2^128 - 1} at {@code N = 2^64 - 1}, the
   * witness {@code VarkaScaleDownSuite} holds, and at the four-word {@code 2^160 - 1}, with the
   * unplanted network at the same operands as its control.
   */
  private static void carryNetwork(StringBuilder out) {
    out.append("""

        ; The carry network of N * c + 2^L, as VarkaDecimalLowering lowers it, per entry of a
        ; two-word rung and then a four-word rung: the limbs n_i of N, each product's halves, the
        ; columns and one carry pass. No column wraps a long, and the kept limbs are N * c + 2^L.
        ; The DOWN network of N * c follows at the two-word rungs, which rows 351 and 364 call.
        ; Then the concrete grounds of the four-word HALF_UP and two-word DOWN layers at Nmax,
        ; the planted column-1 sum (2.7) refuted where it cannot fire and witnessed where it can
        ; with the unplanted network as its control, and the 10^38 check of 11.4.5.
        """);
    for (VarkaDecimalScale.Entry entry : VarkaDecimalScale.TABLE) {
      if (entry.bound().bitLength() > 128) {
        continue;
      }
      check(out, "k = " + entry.k() + ", bound " + entry.bound().bitLength() + " bits ("
          + entry.bound() + "): the limb columns of N * c + 2^" + entry.shift() + " wrap no long "
          + "and are its digits", "unsat",
          carryBody(entry, TWO_WORD_BITS, false, false, null));
    }
    for (VarkaDecimalScale.Entry entry : VarkaDecimalScale.TABLE) {
      if (entry.bound().bitLength() <= 128) {
        continue;
      }
      check(out, "k = " + entry.k() + ", bound " + entry.bound().bitLength() + " bits ("
          + entry.bound() + "): the limb columns of N * c + 2^" + entry.shift() + " at four "
          + "words wrap no long and are its digits", "unsat",
          carryBody(entry, FOUR_WORD_BITS, false, false, null));
    }
    for (VarkaDecimalScale.Entry entry : VarkaDecimalScale.TABLE) {
      if (entry.bound().bitLength() > 128) {
        continue;
      }
      check(out, "DOWN k = " + entry.k() + ", bound " + entry.bound().bitLength() + " bits ("
          + entry.bound() + "): the limb columns of N * c wrap no long and are its digits",
          "unsat", carryBody(entry, TWO_WORD_BITS, true, false, null));
    }
    for (int rung = 5; rung <= 9; rung++) {
      carryGrounds(out, rung, FOUR_WORD_BITS, false);
    }
    for (int rung = 0; rung <= 4; rung++) {
      carryGrounds(out, rung, TWO_WORD_BITS, true);
    }
    BigInteger sum = VarkaDecimalScale.BOUNDS.get(3);
    check(out, "k = 1, bound " + sum + ": the planted column-1 sum never changes the limbs",
        "unsat", carryBody(VarkaDecimalScale.of(1, sum), TWO_WORD_BITS, false, true, null));
    // Pinned to the suite's witness: left free, the search for one takes z3 minutes.
    BigInteger word = VarkaDecimalScale.BOUNDS.get(4);
    BigInteger witness = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    check(out, "k = 1, bound " + word + ": and there N = " + witness + " changes them", "sat",
        carryBody(VarkaDecimalScale.of(1, word), TWO_WORD_BITS, false, true, witness));
    BigInteger fourWord = VarkaDecimalScale.BOUNDS.get(5);
    check(out, "k = 1, bound " + fourWord + ": at four words N = " + witness + " changes them",
        "sat",
        carryBody(VarkaDecimalScale.of(1, fourWord), FOUR_WORD_BITS, false, true, witness));
    check(out, "k = 1, bound " + fourWord + ": and the unplanted network at N = " + witness
        + " is the product", "unsat",
        carryBody(VarkaDecimalScale.of(1, fourWord), FOUR_WORD_BITS, false, false, witness));
  }

  /**
   * The two concrete grounds of a rung's carry layer, at {@code k = 1} and {@code 39}, with
   * {@code N} at its pre-shifted bound: the columns and the carry a constant computation, so the
   * check is unsat exactly when the network's kept limbs are the product.
   */
  private static void carryGrounds(StringBuilder out, int rung, int wordBits, boolean down) {
    for (int k : new int[] {VarkaDecimalScale.MIN_K, VarkaDecimalScale.MAX_K}) {
      carryGround(out, VarkaDecimalScale.of(k, VarkaDecimalScale.BOUNDS.get(rung)), wordBits,
          down, rung);
    }
  }

  /**
   * The body of one carry-network check: the claim negated, or, {@code planted}, the limbs'
   * failure to be the product with column 1's two products summed in one wrapping word, at
   * {@code witness} where one is given. {@code wordBits} is the lane's dividend width (128 for
   * the two-word callers, 256 for the four-word ones) and {@code down} selects the pre-shift
   * {@code k} with no {@code 2^L}, the product being {@code N * c}.
   */
  private static List<String> carryBody(VarkaDecimalScale.Entry entry, int wordBits,
      boolean down, boolean planted, BigInteger witness) {
    var body = new ArrayList<String>();
    int k = entry.k();
    long[] c = entry.limbs();
    int preShift = down ? k : k - 1;
    BigInteger pre = entry.maxPreShifted();
    if (down) {
      pre = pre.shiftRight(1);
    }
    int limbs = Math.min(VarkaDecimalScale.limbsOf(pre).length,
        (wordBits - preShift + 31) / 32);
    int shift = entry.shift();
    int columns = Math.max(limbs + c.length, shift / 32 + 1) + 1;
    var n = new StringBuilder("(+ 0");
    for (int i = 0; i < limbs; i++) {
      body.add("(declare-const n" + i + " Int)");
      body.add("(assert (and (<= 0 n" + i + ") (< n" + i + " " + LIMB + ")))");
      n.append(" (* ").append(BigInteger.ONE.shiftLeft(32 * i)).append(" n").append(i).append(')');
    }
    n.append(')');
    body.add("(assert (<= " + n + " " + pre + "))");
    if (witness != null) {
      body.add("(assert (= " + n + " " + witness + "))");
    }
    var terms = new ArrayList<List<String>>();
    for (int t = 0; t < columns; t++) {
      terms.add(new ArrayList<>());
    }
    for (int i = 0; i < limbs; i++) {
      for (int j = 0; j < c.length; j++) {
        if (c[j] == 0 || planted && i + j == 1) {
          continue;
        }
        String p = "p" + i + "_" + j;
        halves(body, p, "(* " + c[j] + " n" + i + ")");
        terms.get(i + j).add(p + "l");
        terms.get(i + j + 1).add(p + "h");
      }
    }
    if (planted) {
      // Two products in one long: their sum less 2^64 where it wraps, a named quotient.
      String two = "(+ (* " + c[1] + " n0) (* " + c[0] + " n1))";
      body.add("(declare-const w Int)");
      body.add("(assert (or (= w 0) (= w 1)))");
      String wrapped = "(- " + two + " (* " + BigInteger.ONE.shiftLeft(64) + " w))";
      body.add("(assert (and (<= 0 " + wrapped + ") (< " + wrapped + " "
          + BigInteger.ONE.shiftLeft(64) + ")))");
      halves(body, "s", wrapped);
      terms.get(1).add("sl");
      terms.get(2).add("sh");
    }
    if (!down) {
      terms.get(shift / 32).add(Long.toString(1L << (shift % 32)));
    }
    var digits = new StringBuilder("(+ 0");
    var wraps = new StringBuilder("(or false");
    for (int t = 0; t < columns; t++) {
      List<String> in = terms.get(t);
      if (t > 0) {
        in.add("q" + (t - 1));
      }
      String column = in.isEmpty() ? "0" : in.size() == 1 ? in.get(0)
          : "(+ " + String.join(" ", in) + ")";
      body.add("(declare-const r" + t + " Int) (declare-const q" + t + " Int)");
      body.add("(assert (= " + column + " (+ r" + t + " (* " + LIMB + " q" + t + "))))");
      body.add("(assert (and (<= 0 r" + t + ") (< r" + t + " " + LIMB + ")))");
      wraps.append(" (>= ").append(column).append(' ').append(BigInteger.ONE.shiftLeft(63))
          .append(')');
      digits.append(" (* ").append(BigInteger.ONE.shiftLeft(32 * t)).append(" r").append(t)
          .append(')');
    }
    String value = down ? "(* " + n + " " + entry.multiplier() + ")"
        : "(+ (* " + n + " " + entry.multiplier() + ") " + BigInteger.ONE.shiftLeft(shift) + ")";
    String product = "(and (= " + digits + ") " + value + ") (= q" + (columns - 1) + " 0))";
    body.add(planted ? "(assert (not " + product + "))"
        : "(assert (not (and " + product + " (not " + wraps + ")))))");
    return body;
  }

  /**
   * One concrete ground of a carry layer: {@code N} at its pre-shifted bound, the columns and
   * the carry a constant computation. The check is unsat exactly when the network's kept limbs
   * are the product with its last carry zero, so it holds the concrete edge case the abstract
   * check states symbolically.
   */
  private static void carryGround(StringBuilder out, VarkaDecimalScale.Entry entry, int wordBits,
      boolean down, int rung) {
    int k = entry.k();
    long[] c = entry.limbs();
    int preShift = down ? k : k - 1;
    BigInteger pre = entry.maxPreShifted();
    if (down) {
      pre = pre.shiftRight(1);
    }
    int limbs = Math.min(VarkaDecimalScale.limbsOf(pre).length,
        (wordBits - preShift + 31) / 32);
    int shift = entry.shift();
    int columns = Math.max(limbs + c.length, shift / 32 + 1) + 1;
    long[] ns = new long[limbs];
    long[] from = VarkaDecimalScale.limbsOf(pre);
    System.arraycopy(from, 0, ns, 0, Math.min(from.length, limbs));
    long[] terms = new long[columns];
    for (int i = 0; i < limbs; i++) {
      for (int j = 0; j < c.length; j++) {
        long p = c[j] * ns[i];
        terms[i + j] += p & 0xFFFFFFFFL;
        terms[i + j + 1] += p >>> 32;
      }
    }
    if (!down) {
      terms[shift / 32] += 1L << (shift % 32);
    }
    long carry = 0;
    BigInteger digits = BigInteger.ZERO;
    for (int t = 0; t < columns; t++) {
      long column = terms[t] + carry;
      long r = column & 0xFFFFFFFFL;
      carry = column >>> 32;
      digits = digits.add(BigInteger.valueOf(r).shiftLeft(32 * t));
    }
    BigInteger product = pre.multiply(entry.multiplier());
    if (!down) {
      product = product.add(BigInteger.ONE.shiftLeft(shift));
    }
    check(out, (down ? "DOWN " : "") + "carry ground: rung " + rung + ", k = " + k
        + ", N at Nmax", "unsat", List.of("(assert (not (and (= " + digits + " " + product
            + ") (= " + carry + " 0))))"));
  }

  /**
   * VARKA-363 11.4.5: the {@code 10^38} check on the quotient's magnitude, {@code q0 + 2^64 q1}
   * with each word unsigned in {@code [0, 2^64)}, fires exactly where the value passes
   * {@code 10^38 - 1}. The grounds reach the boundary from both sides and at the high word alone.
   */
  private static void cutCheck(StringBuilder out) {
    BigInteger b = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    BigInteger two64 = BigInteger.ONE.shiftLeft(64);
    BigInteger bhi = b.shiftRight(64);
    BigInteger blo = b.and(two64.subtract(BigInteger.ONE));
    String words = "(declare-const q0 Int) (declare-const q1 Int)";
    String range = "(assert (and (<= 0 q0) (< q0 " + two64 + ") (<= 0 q1) (< q1 " + two64
        + ")))";
    String outside = "(or (> q1 " + bhi + ") (and (= q1 " + bhi + ") (> q0 " + blo + ")))";
    String value = "(+ q0 (* " + two64 + " q1))";
    out.append("""

        ; The 10^38 check of VARKA-363 11.4.5 over the quotient's magnitude words q0 and q1,
        ; each unsigned in [0, 2^64): outside, the pair above the words of 10^38 - 1, is exactly
        ; the value q0 + 2^64 q1 passing 10^38 - 1. The grounds reach the boundary from both
        ; sides and at the high word alone.
        """);
    check(out, "the 10^38 check fires exactly where q0 + 2^64 q1 > 10^38 - 1", "unsat",
        List.of(words, range, "(assert (not (= " + outside + " (> " + value + " " + b + "))))"));
    check(out, "ground at 10^38 - 1: the check passes", "unsat",
        List.of(words, range, "(assert (= " + value + " " + b + "))",
            "(assert (not (= " + outside + " false)))"));
    check(out, "ground at 10^38: the check fires", "unsat",
        List.of(words, range, "(assert (= " + value + " " + b.add(BigInteger.ONE) + "))",
            "(assert (not (= " + outside + " true)))"));
    check(out, "ground at 10^38 - 2: the check passes", "unsat",
        List.of(words, range, "(assert (= " + value + " " + b.subtract(BigInteger.ONE) + "))",
            "(assert (not (= " + outside + " false)))"));
    check(out, "ground at 2^64 times the high word of 10^38 - 1 alone: the check passes", "unsat",
        List.of(words, range, "(assert (= " + value + " "
            + bhi.multiply(two64) + "))", "(assert (not (= " + outside + " false)))"));
  }

  /**
   * VARKA-363 11.4.6: the split form's rounding of two scales, per {@code k} from 1 to 32. With
   * {@code A = a * 10^i} the rescaled coarser operand, {@code b} the finer one's value and
   * {@code E = A * 10^k + b} the exact sum, {@code r1 = HALF_UP(|b| / 10^k)} and
   * {@code r0 = HALF_UP((|b| - [b != 0]) / 10^k)}, the answers {@code T1 = A +- r1} and
   * {@code T0 = A +- r0} round as Spark does: {@code T0} where {@code T1} is of {@code b}'s
   * sign or zero, {@code T1} elsewhere. The first check is the claim for every {@code A} within
   * {@code +-(2 * 10^38 - 2)} and every {@code b} within {@code +-(10^38 - 1)}, the bounds the
   * part's type pairs give; the plant that always takes {@code T1} is a witness at {@code k = 1}.
   */
  private static void splitClaim(StringBuilder out) {
    BigInteger b = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    out.append("""

        ; The split form of two scales (VARKA-363 11.4.6), per k from 1 to 32: A is the coarser
        ; operand rescaled by i = j - k digits, b the finer one's value, E = A * 10^k + b the
        ; exact sum; T1 and T0 round the finer magnitude HALF_UP and one less, and the sign test
        ; picks T0 where T1 is b's sign or zero. The claim is that pick is HALF_UP of E; the
        ; plant that always takes T1 is a witness at k = 1.
        """);
    for (int k = 1; k <= 32; k++) {
      BigInteger t = BigInteger.TEN.pow(k);
      BigInteger h = t.shiftRight(1);
      List<String> body = new ArrayList<>(List.of(
          "(declare-const A Int) (declare-const b Int)",
          "(define-fun absv ((v Int)) Int (ite (< v 0) (- v) v))",
          "(define-fun hup ((n Int)) Int (div (+ n " + h + ") " + t + "))",
          "(define-fun exact ((e Int)) Int (ite (< e 0) (- (hup (- e))) (hup e)))",
          "(define-fun beta () Int (absv b))",
          "(define-fun r1 () Int (hup beta))",
          "(define-fun r0 () Int (hup (- beta (ite (= beta 0) 0 1))))",
          "(define-fun t1 () Int (ite (< b 0) (- A r1) (+ A r1)))",
          "(define-fun t0 () Int (ite (< b 0) (- A r0) (+ A r0)))",
          "(define-fun w () Bool (ite (< b 0) (>= t1 0) (<= t1 0)))",
          "(assert (and (<= (- " + b + ") b) (<= b " + b + ")))",
          "(assert (and (<= (- (* 2 " + b + ")) A) (<= A (* 2 " + b + "))))"));
      check(out, "k = " + k + ": the split form is HALF_UP of A * 10^k + b (11.4.6)", "unsat",
          append(body, "(assert (not (= (ite w t0 t1) (exact (+ (* A " + t + ") b)))))"));
      if (k == 1) {
        check(out, "k = 1: the plant that always takes T1 is not HALF_UP of the exact sum", "sat",
            append(body, "(assert (not (= t1 (exact (+ (* A " + t + ") b)))))"));
      }
    }
  }

  /**
   * VARKA-363 11.4.7: the digit form's rounding of two scales at {@code k = j + 1}, per
   * {@code j} from 1 to 31. With {@code a} and {@code b'} within {@code +-(10^38 - 1)} and
   * {@code E = a * 10^j + b'}, the four {@code HALF_UP} divisions of a magnitude plus a constant
   * give the last digit of {@code |a|}, the digit of {@code |b'|} at {@code 10^j} and whether
   * {@code 10^j} divides {@code |b'|}; the halves and the exact halves are counted from them and
   * the sign of {@code Tt} picks between the two answers. The claim is that pick is
   * {@code HALF_UP} of {@code E / 10^(j + 1)}; the plant that always takes {@code Tg} is a
   * witness at {@code j = 1}. The digit bounds in the premise hold by the rule's construction and
   * are asserted so a wrapped word cannot pass. Each division appears as its quotient under the
   * floor identity {@code d q <= n < d (q + 1)}, which the file's table part proves the node's
   * network computes: as {@code div} over the symbolic magnitudes the composition is past
   * cvc5's per-check limit, and the quotient form is the same statement in linear arithmetic.
   */
  private static void digitClaim(StringBuilder out) {
    BigInteger bound = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    out.append("""

        ; The digit form of two scales (VARKA-363 11.4.7), per j from 1 to 31: a and b' are
        ; within +-(10^38 - 1), E = a * 10^j + b' the exact sum, and the four HALF_UP divisions
        ; of a magnitude plus a constant give the digits a0 and d1 and the inexactness st. y
        ; folds the fraction to its sign, the count of half points below it corrects the two
        ; digits' wholes, and the sign of Tt picks the tie's direction. The claim is that pick is
        ; HALF_UP of E; the plant that always takes Tg is a witness at j = 1.
        """);
    for (int j = 1; j <= 31; j++) {
      BigInteger five = BigInteger.valueOf(5);
      BigInteger hj = five.multiply(BigInteger.TEN.pow(j - 1));
      BigInteger hj1 = five.multiply(BigInteger.TEN.pow(j));
      BigInteger tenJ = BigInteger.TEN.pow(j);
      BigInteger tenJ1 = BigInteger.TEN.pow(j + 1);
      // The four HALF_UP divisions are declared as their quotients under the floor identity
      // d q <= n < d (q + 1), which the file's table part proves ScaleDown's network computes,
      // and the reference H of the exact sum as its own: as `div` over the symbolic magnitudes
      // this composition is past cvc5's per-check limit, and the identities are the same
      // statement in linear arithmetic.
      List<String> body = new ArrayList<>(List.of(
          "(declare-const a Int) (declare-const b Int)",
          "(declare-const A1p Int) (declare-const Qc Int) (declare-const Q1 Int)",
          "(declare-const B1p Int) (declare-const H Int)",
          "(define-fun absv ((v Int)) Int (ite (< v 0) (- v) v))",
          "(define-fun na () Bool (< a 0))",
          "(define-fun nb () Bool (< b 0))",
          "(define-fun ma () Int (absv a))",
          "(define-fun mb () Int (absv b))",
          "(assert (and (<= (* 10 A1p) (+ ma 10)) (< (+ ma 10) (* 10 (+ A1p 1)))))",
          "(assert (and (<= (* " + tenJ + " Qc) (+ mb " + hj.add(hj).subtract(BigInteger.ONE)
              + ")) (< (+ mb " + hj.add(hj).subtract(BigInteger.ONE) + ") (* " + tenJ
              + " (+ Qc 1)))))",
          "(assert (and (<= (* " + tenJ + " Q1) (+ mb " + hj.add(hj) + ")) (< (+ mb "
              + hj.add(hj) + ") (* " + tenJ + " (+ Q1 1)))))",
          "(assert (and (<= (* " + tenJ1 + " B1p) (+ mb " + hj1.add(hj1) + ")) (< (+ mb "
              + hj1.add(hj1) + ") (* " + tenJ1 + " (+ B1p 1)))))",
          "(define-fun a0 () Int (+ (- ma (* 10 A1p)) 10))",
          "(define-fun d1 () Int (+ (- Q1 (* 10 B1p)) 9))",
          "(define-fun st () Int (+ (- Qc Q1) 1))",
          "(define-fun sgnv ((v Int) (neg Bool)) Int (ite neg (- v) v))",
          "(define-fun y () Int (+ (* 2 (+ (sgnv a0 na) (sgnv d1 nb))) (sgnv st nb)))",
          "(define-fun cgt () Int (+ (ite (> y " + lit(-30) + ") 1 0) (ite (> y " + lit(-10)
              + ") 1 0) (ite (> y " + lit(10) + ") 1 0) (ite (> y " + lit(30) + ") 1 0)))",
          "(define-fun cge () Int (+ (ite (>= y " + lit(-30) + ") 1 0) (ite (>= y " + lit(-10)
              + ") 1 0) (ite (>= y " + lit(10) + ") 1 0) (ite (>= y " + lit(30) + ") 1 0)))",
          "(define-fun Ip () Int (+ (sgnv A1p na) (sgnv B1p nb)))",
          "(define-fun e () Int (+ -4 (ite na 2 0) (ite nb 2 0)))",
          "(define-fun Tt () Int (+ Ip cgt e))",
          "(define-fun Tg () Int (+ Ip cge e))",
          "(define-fun digits () Bool (and (<= 0 a0) (<= a0 9) (<= 0 d1) (<= d1 9) "
              + "(<= 0 st) (<= st 1)))",
          "(define-fun E () Int (+ (* a " + tenJ + ") b))",
          "(define-fun absE () Int (ite (< E 0) (- E) E))",
          "(assert (and (<= (* " + tenJ1 + " H) (+ absE " + hj1 + ")) (< (+ absE " + hj1
              + ") (* " + tenJ1 + " (+ H 1)))))",
          "(define-fun exact () Int (ite (< E 0) (- H) H))",
          "(assert (and (<= (- " + bound + ") a) (<= a " + bound + ") "
              + "(<= (- " + bound + ") b) (<= b " + bound + ")))"));
      check(out, "j = " + j + ": the digit form is HALF_UP of (a * 10^j + b) / 10^(j + 1) "
          + "(11.4.7)", "unsat",
          append(body, "(assert (or (not digits) (not (= (ite (< Tt 0) Tt Tg) exact))))"));
      if (j == 1) {
        check(out, "j = 1: the plant that always takes Tg is not HALF_UP of the exact sum", "sat",
            append(body, "(assert (or (not digits) (not (= Tg exact))))"));
      }
    }
  }

  /** {@code name}'s halves: {@code value = name_l + 2^32 name_h}, the low half a limb. */
  private static void halves(List<String> body, String name, String value) {
    body.add("(declare-const " + name + "l Int) (declare-const " + name + "h Int)");
    body.add("(assert (= " + value + " (+ " + name + "l (* " + LIMB + " " + name + "h))))");
    body.add("(assert (and (<= 0 " + name + "l) (< " + name + "l " + LIMB + ") (<= 0 " + name
        + "h)))");
  }

  /** {@code floor((2x + t) / 2t)} for {@code t = 10^k}: x / t rounded half up, for x >= 0. */
  private static String halfUp(String x, BigInteger ten) {
    return "(div (+ (* 2 " + x + ") " + ten + ") " + ten.shiftLeft(1) + ")";
  }

  /**
   * VARKA-363 2.4: Spark's product is the half-up quotient of the exact product cut to its first
   * 39 significant digits, toward zero. For an exact value {@code e} of {@code D} digits, the cut
   * is {@code 10^j * floor(e / 10^j)} with {@code j = D - 39}, and the claim, per {@code D} and
   * {@code k}, is that the cut and the exact value give the same quotient where it fits 38 digits
   * and both leave 38 digits where it does not.
   */
  private static void precisionLossLemma(StringBuilder out, String decls) {
    BigInteger limit = BigInteger.TEN.pow(38);
    out.append("""

        ; The precision-loss lemma (VARKA-363 2.4), per digit count D of the exact value e, from
        ; 40, and per k: f = floor(e / 10^(D-39)) is the 39 digits Spark keeps, and the half-up
        ; quotient of e and of the cut 10^(D-39) * f agree below 10^38 and both reach it above.
        """);
    for (int digits = 40; digits <= 76; digits++) {
      BigInteger cut = BigInteger.TEN.pow(digits - 39);
      String bounds = "(assert (and (<= " + BigInteger.TEN.pow(digits - 1) + " e) (< e "
          + BigInteger.TEN.pow(digits) + ") (<= (* " + cut + " f) e) (< e (* " + cut
          + " (+ f 1)))))";
      check(out, "D = " + digits + ": the first 39 digits are cut, e is not the cut", "sat",
          List.of(decls, bounds, "(assert (not (= e (* " + cut + " f))))"));
      for (int k = VarkaDecimalScale.MIN_K; k <= VarkaDecimalScale.MAX_K; k++) {
        BigInteger ten = BigInteger.TEN.pow(k);
        String exact = halfUp("e", ten);
        String kept = halfUp("(* " + cut + " f)", ten);
        check(out, "D = " + digits + ", k = " + k + ": the rounded cut equals the rounded exact "
            + "value below 10^38, and both reach 10^38 above", "unsat", List.of(decls, bounds,
                "(assert (not (or (and (< " + exact + " " + limit + ") (= " + exact + " " + kept
                    + ")) (and (>= " + exact + " " + limit + ") (>= " + kept + " " + limit
                    + ")))))"));
      }
    }
  }

  /**
   * VARKA-363 0.7: a magnitude below {@code 10^(d + k)} divided half-up by {@code 10^k} is at most
   * {@code 10^d}, the rounding carry included, so the quotient has no more than {@code d + 1}
   * digits and a cast to a type of precision above {@code d} cannot overflow; at {@code d = 38}
   * the bound is reached, and the {@code 10^38} check is live.
   */
  private static void checkBounds(StringBuilder out, String n) {
    out.append("""

        ; The bounds of the 10^38 check (VARKA-363 0.7), per quotient digit count d and k: a
        ; dividend of d + k digits rounds half-up to at most 10^d. The check is dead wherever the
        ; type holds d + 1 digits, and live where it does not.
        """);
    for (int k = VarkaDecimalScale.MIN_K; k <= VarkaDecimalScale.MAX_K; k++) {
      BigInteger ten = BigInteger.TEN.pow(k);
      for (int d = 1; d <= 38 && d + k <= 76; d++) {
        BigInteger top = BigInteger.TEN.pow(d + k).subtract(BigInteger.ONE);
        check(out, "k = " + k + ", d = " + d + ": n <= 10^" + (d + k) + " - 1 rounds half-up to at "
            + "most 10^" + d, "unsat", List.of(n, "(assert (and (<= 0 n) (<= n " + top + ")))",
                "(assert (> " + halfUp("n", ten) + " " + BigInteger.TEN.pow(d) + "))"));
      }
      if (38 + k <= 76) {
        BigInteger top = BigInteger.TEN.pow(38 + k).subtract(BigInteger.ONE);
        check(out, "k = " + k + ", d = 38: and 10^38 itself is reached, so the check can fire",
            "sat", List.of(n, "(assert (and (<= 0 n) (<= n " + top + ")))",
                "(assert (= " + halfUp("n", ten) + " " + BigInteger.TEN.pow(38) + "))"));
      }
    }
  }

  /** A long as a 64-bit SMT-LIB bit-vector literal. */
  private static String bv64(long v) {
    return String.format("#x%016x", v);
  }

  // -----------------------------------------------------------------------------------------
  // The proof printer's word form against the prelude (VARKA-506).
  // -----------------------------------------------------------------------------------------

  /**
   * {@code smt_print_check.smt2}: the text row 506's proof printer prints for a long, held to the
   * prelude under the solvers, as {@code java_check.smt2} holds the prelude to the JVM. For each
   * long operator the word form has a rule for, at the constants its rules branch on, the word
   * form's unsigned reading equal to {@code (mod t 2^64)} of the prelude form for every pair of
   * longs (a compare's word form equal to the compare), and each obligation the rule makes
   * proven for every input.
   */
  static String smtPrintCheck() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The proof printer's word form (VARKA-506 2.3) against the prelude. The printer renders a
        ; long by its unsigned reading in [0, 2^64), with an interval computed from its operands':
        ; a step that cannot wrap is exact and its no-wrap claim an obligation, one that can wrap
        ; keeps one reduction by a named quotient, and a shift right or a low mask is a quotient
        ; by 2^k pinned by its remainder's range (VarkaSmtTerm.WordForm). Each check below is a
        ; law of that form: an operator's word form is the unsigned reading of its java.smt2
        ; form, (mod t 2^64), and a compare's the compare, for every pair of longs, at each shift
        ; count and constant the rules branch on (unsat), and each obligation a rule makes holds
        ; for every input (unsat). VarkaSmtTermSuite holds the same terms to the JVM's answers
        ; over BigInteger. The logic is ALL: under QF_NIA cvc5
        ; leaves the exact sum of a mask and a shift unknown at the limit, where under ALL both
        ; solvers decide the file in a fraction of a second.
        """);
    out.append(rendered("ALL"));
    var x = new VarkaSmtTerm.Var("x", VarkaSmtTerm.Sort.LONG);
    var y = new VarkaSmtTerm.Var("y", VarkaSmtTerm.Sort.LONG);
    Map<String, VarkaSmtTerm> facts = Map.of("x", VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_IN, x),
        "y", VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_IN, y));
    for (VarkaSmtTerm t : wordLaws(x, y)) {
      var words = new VarkaSmtTerm.WordForm();
      VarkaSmtTerm law = t.sort() == VarkaSmtTerm.Sort.BOOL
          ? VarkaSmtTerm.app(VarkaSmtTerm.Op.EQ, words.term(t), t)
          : VarkaSmtTerm.app(VarkaSmtTerm.Op.EQ, words.word(t).u(),
              VarkaSmtTerm.app(VarkaSmtTerm.Op.MOD, t, VarkaSmtTerm.num(VarkaSmtTerm.WORD)));
      check(out, "the word form of " + t.render() + " is its prelude form", "unsat",
          declared(facts, "(assert (not " + law.render() + "))", law));
      for (var ob : words.obligations) {
        check(out, "the word form of " + t.render() + ": " + ob.what(), "unsat",
            declared(facts, "(assert (not " + ob.claim().render() + "))", ob.claim()));
      }
    }
    // The term tree's div and mod are evaluated as SMT-LIB's, Euclidean, negative divisors too.
    var divisions = new ArrayList<String>();
    for (BigInteger a : divisionOperands(false)) {
      for (BigInteger b : divisionOperands(true)) {
        for (VarkaSmtTerm.Op op : List.of(VarkaSmtTerm.Op.DIV, VarkaSmtTerm.Op.MOD)) {
          VarkaSmtTerm t = VarkaSmtTerm.app(op, VarkaSmtTerm.num(a), VarkaSmtTerm.num(b));
          divisions.add("(= " + t.render() + " "
              + VarkaSmtTerm.num((BigInteger) t.eval(Map.of())).render() + ")");
        }
      }
    }
    equations(out, "div and mod are the term tree's evaluation of them", divisions);
    return out.toString();
  }

  /** Dividends, or divisors without 0, on both sides of 0 and past the long range. */
  static List<BigInteger> divisionOperands(boolean divisors) {
    var out = new ArrayList<BigInteger>();
    for (long v : new long[] {0, 1, 2, 7, 1L << 32}) {
      if (v != 0 || !divisors) {
        out.add(BigInteger.valueOf(v));
        out.add(BigInteger.valueOf(-v));
      }
    }
    out.add(VarkaSmtTerm.WORD.add(BigInteger.valueOf(3)));
    out.add(VarkaSmtTerm.WORD.negate());
    return out.stream().distinct().toList();
  }

  /**
   * The terms the word form's laws are stated at, over two longs: each long operator it has a
   * rule for at the shift counts and constants the rules branch on, nested where one rule feeds
   * another (a sign word into a masked AND, a mask into a shift, a subtract and a multiply), so
   * each branch of the intervals is taken, and the four unsigned compares with a signed one
   * beside them.
   */
  static List<VarkaSmtTerm> wordLaws(VarkaSmtTerm x, VarkaSmtTerm y) {
    var laws = new ArrayList<VarkaSmtTerm>();
    laws.add(VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_SUB, x, y));
    for (VarkaSmtTerm.Op op : List.of(VarkaSmtTerm.Op.JLONG_ADD, VarkaSmtTerm.Op.JLONG_ULT,
        VarkaSmtTerm.Op.JLONG_ULE, VarkaSmtTerm.Op.JLONG_UGT, VarkaSmtTerm.Op.JLONG_UGE,
        VarkaSmtTerm.Op.LT, VarkaSmtTerm.Op.EQ)) {
      laws.add(VarkaSmtTerm.app(op, VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_ADD, x, y), y));
    }
    VarkaSmtTerm low = VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_AND_LOW, x,
        VarkaSmtTerm.num(1L << 32));
    laws.addAll(List.of(VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_NEG, x), low,
        VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_AND_LOW, x, VarkaSmtTerm.num(2)),
        VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_AND_SIGN, VarkaSmtTerm.app(
            VarkaSmtTerm.Op.JLONG_SHR, x, VarkaSmtTerm.num(63)), y),
        VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_ADD, low, VarkaSmtTerm.app(
            VarkaSmtTerm.Op.JLONG_USHR, y, VarkaSmtTerm.num(32))),
        VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_SHL, low, VarkaSmtTerm.num(32)),
        VarkaSmtTerm.ite(VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_ULT, x, y), x, y)));
    // A shift right of a word below 2^63, a quotient with no sign to read; a subtract whose
    // interval goes below 0, reduced; and a multiply whose interval stays in range, exact.
    laws.addAll(List.of(VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_SHR, low, VarkaSmtTerm.num(1)),
        VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_SUB, low, VarkaSmtTerm.app(
            VarkaSmtTerm.Op.JLONG_USHR, y, VarkaSmtTerm.num(32))),
        VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_MUL, low, VarkaSmtTerm.num(1L << 31))));
    for (long c : new long[] {1_000_000_000L, 1L << 32, -1}) {
      laws.add(VarkaSmtTerm.app(VarkaSmtTerm.Op.JLONG_MUL, x, VarkaSmtTerm.num(c)));
    }
    for (long n : new long[] {0, 1, 32, 62, 63, 64, 65}) {
      for (VarkaSmtTerm.Op op : List.of(VarkaSmtTerm.Op.JLONG_SHL, VarkaSmtTerm.Op.JLONG_SHR,
          VarkaSmtTerm.Op.JLONG_USHR)) {
        laws.add(VarkaSmtTerm.app(op, x, VarkaSmtTerm.num(n)));
      }
    }
    return laws;
  }

  /**
   * {@code smt_nodes_check.smt2}: the text row 506's printer prints for each sampled tree
   * ({@link VarkaSmtSamples}), held to the reference evaluator under the solvers: the word form's
   * obligations, proven for every input, and the printed outcome pinned at the sample's rows,
   * where it must equal {@link VarkaReference}'s answer, computed while rendering.
   */
  static String smtNodesCheck() {
    var out = new StringBuilder(LICENSE);
    out.append("""
        ; The proof printer's meanings (VARKA-506 2.2) against the reference evaluator.
        ; VarkaSmtNodes states each IR node's lane outcome, (decline, valid, data), in java.smt2's
        ; operators; the printer prints the int lane in them and every long in the word form,
        ; whose laws smt_print_check.smt2 proves. Per tree of VarkaSmtSamples' hand set and the IR
        ; fuzzer's unsigned and decimal sequences: the word form's obligations for every input
        ; (unsat), and the printed outcome pinned at the sample's rows equal to VarkaReference's
        ; answer, computed while rendering (unsat when every row agrees). VarkaSmtNodesSuite
        ; holds the same terms to the same answers over BigInteger, on more rows.
        """);
    out.append(RENDERED);
    int k = 0;
    for (VarkaSmtSamples.Sample s : VarkaSmtSamples.samples(12, 6)) {
      var printer = new VarkaSmtNodes(s.intLits(), s.longLits());
      VarkaSmtNodes.Outcome o;
      try {
        o = printer.outcome(s.root());
      } catch (VarkaSmtNodes.Refused r) {
        continue;
      }
      var words = new VarkaSmtTerm.WordForm();
      VarkaSmtNodes.Outcome p = VarkaSmtSamples.printed(o, s.root(), words);
      String name = "tree " + k++ + " (" + s.family() + ")";
      out.append("\n; tree ").append(k - 1).append(": ")
          .append(VarkaVectorIR.canonical(s.root())).append('\n');
      var seen = new LinkedHashSet<String>();
      for (var ob : words.obligations) {
        if (seen.add(ob.claim().render())) {
          check(out, name + ": " + ob.what(), "unsat",
              declared(printer.facts, "(assert (not " + ob.claim().render() + "))", ob.claim()));
        }
      }
      var eqs = new ArrayList<VarkaSmtTerm>();
      for (int r = 0; r < s.rows().size(); r++) {
        VarkaSmtSamples.Row row = s.rows().get(r);
        var by = new LinkedHashMap<String, VarkaSmtTerm>();
        VarkaSmtSamples.env(row).forEach((v, x) -> by.put(v, x instanceof Boolean b
            ? new VarkaSmtTerm.Flag(b) : VarkaSmtTerm.num((BigInteger) x)));
        var a = VarkaSmtSamples.answer(s, s.root(), row);
        String suffix = "_r" + r;
        eqs.add(VarkaSmtTerm.app(VarkaSmtTerm.Op.EQ, p.decline().subst(by, suffix),
            new VarkaSmtTerm.Flag(a.decline())));
        if (!a.decline()) {
          eqs.add(VarkaSmtTerm.app(VarkaSmtTerm.Op.EQ, p.valid().subst(by, suffix),
              new VarkaSmtTerm.Flag(a.valid())));
        }
        if (!a.decline() && a.valid()) {
          VarkaSmtTerm want = a.data() instanceof Boolean b ? new VarkaSmtTerm.Flag(b)
              : VarkaSmtTerm.num(VarkaSmtSamples.readsWord(s.root())
                  ? ((BigInteger) a.data()).mod(VarkaSmtTerm.WORD) : (BigInteger) a.data());
          eqs.add(VarkaSmtTerm.app(VarkaSmtTerm.Op.EQ, p.data().subst(by, suffix), want));
        }
      }
      var all = new VarkaSmtTerm.App(VarkaSmtTerm.Op.AND, eqs);
      check(out, name + ": the printed outcome is VarkaReference's on " + s.rows().size()
          + " rows", "unsat", declared(Map.of(), "(assert (not " + all.render() + "))", all));
    }
    return out.toString();
  }

  /** {@code claim}'s variables declared with their facts and its quotients pinned, then it. */
  private static List<String> declared(Map<String, VarkaSmtTerm> facts, String claim,
      VarkaSmtTerm term) {
    var vars = new LinkedHashMap<String, VarkaSmtTerm.Var>();
    var quots = new LinkedHashMap<String, VarkaSmtTerm.Quot>();
    VarkaSmtTerm.collect(term, vars, quots);
    var lines = new ArrayList<String>();
    for (var v : vars.values()) {
      lines.add("(declare-const " + v.name() + " " + (v.sort() == VarkaSmtTerm.Sort.BOOL
          ? "Bool" : "Int") + ")");
      if (facts.containsKey(v.name())) {
        lines.add("(assert " + facts.get(v.name()).render() + ")");
      }
    }
    for (var q : quots.values()) {
      lines.add("(declare-const " + q.name() + " Int)");
      lines.add(VarkaSmtTerm.pin(q));
    }
    lines.add(claim);
    return lines;
  }

  // -----------------------------------------------------------------------------------------
  // Shared.
  // -----------------------------------------------------------------------------------------

  static void check(StringBuilder out, String what, String expect, List<String> body) {
    out.append("\n(echo \"").append(what).append(": expect ").append(expect).append("\")\n");
    out.append("(push 1)\n");
    for (String line : body) {
      out.append(line).append('\n');
    }
    out.append("(check-sat)\n(pop 1)\n");
  }

  /** An SMT-LIB integer literal: a negative one is {@code (- n)}. */
  static String lit(long v) {
    return v >= 0 ? Long.toString(v) : "(- " + Long.toString(v).substring(1) + ")";
  }

  private static String lit(BigInteger v) {
    return v.signum() >= 0 ? v.toString() : "(- " + v.negate() + ")";
  }
}
