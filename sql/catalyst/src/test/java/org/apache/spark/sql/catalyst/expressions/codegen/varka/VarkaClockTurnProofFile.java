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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaProofFiles.LICENSE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaProofFiles.rendered;

import java.math.BigDecimal;

/**
 * {@code clock_turns.smt2}: a field of the clock as {@link VarkaClockLowering} computes it from
 * {@link VarkaClockTurn}'s constants, for every count (VARKA-879).
 */
final class VarkaClockTurnProofFile {

  private VarkaClockTurnProofFile() {
  }

  static String render() {
    var out = new StringBuilder(LICENSE).append("""
        ; The hour, the minute and the second of a count x, as VarkaClockLowering computes them with
        ; the constants of VarkaClockTurn (VARKA-879). A turn is N units of 2^s, and the field is
        ; one of its P equal parts, N = P * U:
        ;
        ;   u = x + 2^63, unsigned;  v = (u >>> s) - (u >>> b) * c + ahead
        ;   p = the double nearest to (2^52 + v) * scale;  f = p + back - 2^52
        ;   field = ((f mod 2^j) * P) >>> j
        ;
        ; Four checks a turn. In the first u = 2^b * h + 2^s * m + k, the digits that the shifts
        ; read. The scale is the double's own value, a / d, and p = q * M, with M the product's
        ; significand: the second check shows that q is the product's last place for every v. In the
        ; third v = N * t + U * g + e, so g is the part that v is in. The sum p + back is a whole
        ; number from 2^52 to 2^53, and so a double. The fourth is the third with no units added
        ; against the rounding, which then is wrong for some count.
        ;
        ; A TIME's count is within a day: v is x >>> s, and it has no first check.
        """).append(rendered("QF_NIA"));
    for (VarkaClockTurn turn : VarkaClockTurn.values()) {
      if (turn.anyLong()) {
        out.append(lessTurns(turn));
      }
      out.append(field(turn, "the field is the part of the turn that v is in", 0, "unsat"));
      out.append(field(turn, "with no units added some count gets another field", turn.least,
          "sat"));
    }
    return out.toString();
  }

  /** {@code v} is in range and as far into the turn as the count, and the factors are halves. */
  private static String lessTurns(VarkaClockTurn turn) {
    long step = 1L << (turn.high - turn.shift);
    long whole = turn.whole / turn.turn;
    long period = (long) turn.turn << turn.shift;
    // 2^63 + 2^s * ahead is whole turns too.
    long back = Math.floorDiv(Long.MIN_VALUE, period);
    return """

        (echo "%s: v is in range, and x - 2^s * v is whole turns and the low bits: expect unsat")
        (push 1)
        (declare-const h Int) (declare-const m Int) (declare-const k Int)
        (assert (and (<= 0 h) (< h %d) (<= 0 m) (< m %d) (<= 0 k) (< k %d)))
        (define-fun x () Int (- (+ (* %d h) (* %d m) k) 9223372036854775808))
        (define-fun v () Int (+ (- (+ (* %d h) m) (* %d h)) %d))
        (assert (not (and (<= 0 v) (<= v %d) (< h 4294967296) (< %d 4294967296)
          (= x (+ (* %d (+ (* %d h) %s)) (* %d v) k)))))
        (check-sat)
        (pop 1)
        """.formatted(turn, 1L << (64 - turn.high), step, 1L << turn.shift,
        1L << turn.high, 1L << turn.shift, step, turn.whole, turn.ahead, turn.most(), turn.whole,
        period, whole, integer(back), 1L << turn.shift);
  }

  private static String field(VarkaClockTurn turn, String claim, int dropped, String verdict) {
    long fraction = 1L << turn.bits;
    int part = turn.turn / turn.parts;
    // The scale as a / d, d a power of two, and the last place of the product's binade.
    int exponent = Math.getExponent(turn.scale) - 52;
    long numerator = Math.round(Math.scalb(turn.scale, -exponent));
    long denominator = 1L << -exponent;
    while ((numerator & 1) == 0) {
      numerator /= 2;
      denominator /= 2;
    }
    long place = 1L << Math.getExponent(turn.scale);
    String binade = dropped != 0 ? "" : """

        (echo "%s: %d is the last place of the product: expect unsat")
        (push 1)
        (declare-const v Int)
        (assert (and (<= 0 v) (<= v %d)))
        (define-fun n () Int (* %d (+ 4503599627370496 v)))
        (assert (not (and (<= (* %d 4503599627370496) n)
          (<= n (* %d 9007199254740991)))))
        (check-sat)
        (pop 1)
        """.formatted(turn, place, turn.most(), numerator, denominator * place,
        denominator * place);
    return binade + """

        (echo "%s: %s: expect %s")
        (push 1)
        (declare-const v Int) (declare-const t Int) (declare-const g Int) (declare-const e Int)
        (declare-const M Int)
        (assert (and (<= 0 v) (<= v %d) (<= 0 t) (= v (+ (* %d t) (* %d g) e))))
        (assert (and (<= 0 g) (< g %d) (<= 0 e) (< e %d)))
        (define-fun f () Int (- (+ (* %d M) %s) 4503599627370496))
        (define-fun low () Int (- f (* %d t)))
        (assert (jdouble.rne (* %d (+ 4503599627370496 v)) %d M %d 1))
        (assert (not (and (<= 0 f) (< f 4503599627370496) (<= 0 low) (< low %d)
          (<= (* %d g) (* %d low)) (< (* %d low) (* %d (+ g 1))))))
        (check-sat)
        (pop 1)
        """.formatted(turn, claim, verdict, turn.most(), turn.turn, part, turn.parts, part, place,
        integer(new BigDecimal(turn.back).longValueExact() - dropped), fraction,
        numerator, denominator, place, fraction, fraction, turn.parts, turn.parts, fraction);
  }

  /** An integer as SMT-LIB writes it, which has no negative literals. */
  private static String integer(long v) {
    return v < 0 ? "(- " + -v + ")" : Long.toString(v);
  }
}
