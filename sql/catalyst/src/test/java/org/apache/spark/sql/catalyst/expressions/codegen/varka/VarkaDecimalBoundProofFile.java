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
import java.util.List;

import org.apache.spark.sql.types.DecimalType;

/**
 * {@code sql/varka/proofs/decimal_bound.smt2}: the floor and the ceiling of a decimal by
 * {@code 10^k}, which compare two decimals exactly ({@code VarkaDecimalCompiler.flooredPair} and
 * {@code VarkaDecimalCastCompiler.flooredQuotient}, `VARKA-810.md` 3.1), over integers under
 * {@code java.smt2}'s operators. For every {@code (p, k)} the compiler builds it proves that the
 * dividend stays inside its words and its bound, behind the guard where there is one, and that the
 * quotient is the floor or the ceiling.
 * {@code decimal_scale.smt2} proves the 128-bit division itself, {@code decimal_divide.smt2} and
 * {@code long_divide.smt2} the 64-bit one, and {@code decimal128.smt2} the words' carry.
 */
public final class VarkaDecimalBoundProofFile {

  private VarkaDecimalBoundProofFile() {
  }

  /** The widest precision on the long lane. */
  private static final int LONG_MAX = VarkaLeafNodes.DecimalColumn.MAX_LONG_PRECISION;

  /** The exclusive bound on a long-lane constant division's dividend magnitude. */
  private static final BigInteger BOUND =
      BigInteger.valueOf(VarkaDivisionNodes.ConstDivide.EXACT_DIVIDEND_BOUND);

  private static final BigInteger TWO_128 = BigInteger.ONE.shiftLeft(128);

  private static final String V = "(declare-const v Int)";

  private static BigInteger pow(int base, int n) {
    return BigInteger.valueOf(base).pow(n);
  }

  /** What the ceiling adds to the value before the floor; 0 for the floor. */
  private static BigInteger lift(int k, boolean ceiling) {
    return ceiling ? pow(10, k).subtract(BigInteger.ONE) : BigInteger.ZERO;
  }

  /** The exclusive bound on the long form's dividend with no guard. */
  private static BigInteger dividendBound(int p, int k, boolean ceiling) {
    BigInteger most = pow(10, p).subtract(BigInteger.ONE).add(lift(k, ceiling));
    return most.shiftRight(k).add(pow(5, k)).add(BigInteger.ONE);
  }

  /** Whether the long form guards its value, the dividend reaching {@link #BOUND} without. */
  private static boolean guarded(int p, int k, boolean ceiling) {
    return dividendBound(p, k, ceiling).compareTo(BOUND) > 0;
  }

  /** The guard's lower bound; its upper one is {@code 2^(52 + k) - 1}. */
  private static BigInteger guardLow(int k) {
    return pow(5, k).subtract(BOUND).shiftLeft(k);
  }

  /** An SMT-LIB numeral, which has no sign. */
  private static String num(BigInteger v) {
    return v.signum() < 0 ? "(- " + v.negate() + ")" : v.toString();
  }

  private static void check(StringBuilder out, String what, String expect, String... body) {
    VarkaProofFiles.check(out, "decimal_bound: " + what, expect, List.of(body));
  }

  private static String in(int p) {
    return "(assert (< (abs v) " + pow(10, p) + "))";
  }

  /** The floor or the ceiling of {@code v / 10^k}, by {@code java.smt2}'s flooring division. */
  private static String exact(int k, boolean ceiling) {
    return ceiling ? "(- (floor.div (- v) " + pow(10, k) + "))"
        : "(floor.div v " + pow(10, k) + ")";
  }

  static String render() {
    var out = new StringBuilder(VarkaProofFiles.LICENSE);
    out.append("""
        ; The floor and the ceiling of a decimal's unscaled value v, |v| <= 10^p - 1, by 10^k, with
        ; which Spark compares two decimals exactly where their common type drops k fraction digits
        ; (ExactDecimalBound; VARKA-810). With c = 0 for the floor and 10^k - 1 for the ceiling:
        ;
        ;   two words:  m = v + 10^p + c           modulo 2^128, read unsigned
        ;               floor(floor(m / 2^k) / 5^k) - 10^(p - k)
        ;   one long:   y = (v + c) >> k           arithmetic
        ;               ConstDivide(y + ((y >> 63) & (1 - 5^k)), 5^k)
        ;
        ; One long holds a value of up to 18 digits, two words any other. Where the long dividend
        ; can reach 2^52 - the twelve (p, k) at precision 16 to 18 and k up to 7 - v + c is behind
        ; GuardedRange((5^k - 2^52) * 2^k, 2^(52 + k) - 1, FAIL), whose failing batch the row
        ; engine computes. Per (p, k): m wraps nothing and is within the bound stated to the
        ; 128-bit division, whose constants decimal_scale.smt2 proves; the long dividend is within
        ; the bound stated to ConstDivide, exact there by long_divide.smt2 and
        ; decimal_divide.smt2; and the answer is the floor or the ceiling, within 10^(p - k), so it
        ; fits DECIMAL(38, s - k). The sat checks are each guard one wider on either side, a step
        ; left out and a constant one off.
        """);
    out.append(VarkaProofFiles.rendered("QF_NIA"));
    for (int p = 1; p <= DecimalType.MAX_PRECISION(); p++) {
      out.append("\n; p = ").append(p).append("\n");
      for (int k = 1; k <= p; k++) {
        for (boolean ceiling : new boolean[] {false, true}) {
          if (p <= LONG_MAX) {
            oneLong(out, p, k, ceiling);
          } else {
            twoWords(out, p, k, ceiling);
          }
        }
      }
    }
    neighbours(out);
    return out.toString();
  }

  private static String at(int p, int k, boolean ceiling) {
    return "p = " + p + ", k = " + k + ", " + (ceiling ? "ceiling" : "floor");
  }

  private static String answer(String q, int p, int k, boolean ceiling) {
    return "(= " + q + " " + exact(k, ceiling) + ") (<= (abs " + q + ") " + pow(10, p - k) + ")";
  }

  private static void twoWords(StringBuilder out, int p, int k, boolean ceiling) {
    BigInteger offset = pow(10, p).add(lift(k, ceiling));
    BigInteger signed = offset.bitLength() < 128 ? offset : offset.subtract(TWO_128);
    BigInteger bound = offset.add(pow(10, p)).subtract(BigInteger.ONE);
    check(out, at(p, k, ceiling) + ": the two words' dividend is within its bound and their "
        + "quotient exact", "unsat", V, in(p),
        "(define-fun m () Int (mod (+ v " + num(signed) + ") " + TWO_128 + "))",
        "(define-fun q () Int (- (div (div m " + pow(2, k) + ") " + pow(5, k) + ") "
            + pow(10, p - k) + "))",
        "(assert (not (and (= m (+ v " + offset + ")) (<= m " + bound + ") "
            + answer("q", p, k, ceiling) + ")))");
  }

  /** The long form's value, shifted value and dividend, {@code down} the bias below zero. */
  private static String dividend(int k, boolean ceiling, BigInteger down) {
    String x = ceiling ? "(jlong.add v " + lift(k, true) + ")" : "v";
    return "(define-fun x () Int " + x + ")\n(define-fun y () Int (jlong.shr x " + k + "))\n"
        + "(define-fun t () Int (jlong.add y (ite (< y 0) " + num(down) + " 0)))";
  }

  private static BigInteger down(int k) {
    return BigInteger.ONE.subtract(pow(5, k));
  }

  private static void oneLong(StringBuilder out, int p, int k, boolean ceiling) {
    boolean guarded = guarded(p, k, ceiling);
    BigInteger low = guardLow(k);
    BigInteger high = BOUND.shiftLeft(k).subtract(BigInteger.ONE);
    BigInteger bound = guarded ? BOUND : dividendBound(p, k, ceiling);
    String guard = guarded ? "(assert (and (<= " + num(low) + " x) (<= x " + high + ")))\n" : "";
    check(out, at(p, k, ceiling) + ": the long dividend" + (guarded ? " under the guard" : "")
        + " is within its bound and its quotient exact", "unsat", V, in(p),
        dividend(k, ceiling, down(k)),
        guard + "(define-fun q () Int (jlong.div t " + pow(5, k) + "))",
        "(assert (not (and (< (abs t) " + bound + ") " + answer("q", p, k, ceiling) + ")))");
    if (guarded) {
      check(out, at(p, k, ceiling) + ": one wider below, the guard lets the dividend reach 2^52",
          "sat", V, in(p), dividend(k, ceiling, down(k)), "(assert (= x "
              + num(low.subtract(BigInteger.ONE)) + "))", "(assert (<= t " + num(BOUND.negate())
              + "))");
      check(out, at(p, k, ceiling) + ": and one wider above", "sat", V, in(p),
          dividend(k, ceiling, down(k)), "(assert (= x " + high.add(BigInteger.ONE) + "))",
          "(assert (>= t " + BOUND + "))");
    }
  }

  private static void neighbours(StringBuilder out) {
    out.append("\n; The neighbours: a step left out, or a constant one off, is wrong.\n");
    for (int k : new int[] {8, LONG_MAX}) {
      check(out, "p = 18, k = " + k + ": the truncation with no bias is not the floor", "sat", V,
          in(LONG_MAX), dividend(k, false, BigInteger.ZERO),
          "(assert (not (= (jlong.div t " + pow(5, k) + ") " + exact(k, false) + ")))");
      check(out, "p = 18, k = " + k + ": the bias one further is not the floor", "sat", V,
          in(LONG_MAX), dividend(k, false, down(k).subtract(BigInteger.ONE)),
          "(assert (not (= (jlong.div t " + pow(5, k) + ") " + exact(k, false) + ")))");
    }
    for (int k : new int[] {1, 19, 38}) {
      BigInteger d = pow(10, k);
      check(out, "p = 38, k = " + k + ": 10^k added in place of 10^k - 1 is not the ceiling",
          "sat", V, in(38), "(assert (not (= (- (div (+ v " + pow(10, 38).add(d) + ") " + d + ") "
              + pow(10, 38 - k) + ") " + exact(k, true) + ")))");
    }
    check(out, "p = 38, k = 38: the ceiling's dividend passes 2^127, so its words are read "
        + "unsigned", "sat", V, in(38), "(assert (>= (+ v " + pow(10, 38).add(lift(38, true))
        + ") " + TWO_128.shiftRight(1) + "))");
  }
}
