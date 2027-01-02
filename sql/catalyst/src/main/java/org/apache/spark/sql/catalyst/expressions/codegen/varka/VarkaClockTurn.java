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

import org.apache.spark.sql.catalyst.util.DateTimeConstants;

/**
 * A field of the clock read as a fraction of a turn: the day for an hour, the hour for a minute,
 * the minute for a second. {@link VarkaDivisionNodes.ClockField} is the node, and
 * {@link VarkaClockLowering} emits it. It needs no division, no mask and no conversion between a
 * {@code long} and a {@code double}, so C2 compiles every step of it at two long lanes on x86 too.
 *
 * <p>A count {@code x} turns once in {@code 2^shift * turn}. Over every {@code long}:
 *
 * <pre>
 *   u = x + 2^63                                         read as unsigned
 *   v = (u >>> shift) - (u >>> high) * whole + ahead     congruent to x >> shift modulo turn
 *   f = bits((2^52 + v) * scale + back)                  the turns, scaled by 2^bits
 *   field = ((f and (2^bits - 1)) * parts) >>> bits
 * </pre>
 *
 * <p>{@code whole} is a multiple of the turn, so the second step takes whole turns away and leaves
 * {@code v} under {@code 2^49}; {@code ahead} undoes the {@code 2^63}. The bits of {@code 2^52 + v}
 * are those of {@code 2^52} plus {@code v}, so an addition of longs makes the double. Its product
 * with {@code scale}, {@code 2^bits / turn}, is rounded, and {@code back} takes the {@code 2^52}
 * away with {@code least} units kept: that many that no count falls below its field's first value,
 * and so few that none reaches the next field's. Both factors of each long product are under
 * {@code 2^32}, one {@code vpmuludq}. {@code clock_turns.smt2} proves all of it for every count,
 * from the numbers here.
 *
 * <p>The fields of a {@code TIME} start from a count that its type keeps within one day, so they
 * have no second step: {@code v} is {@code x >>> shift}.
 */
public enum VarkaClockTurn {
  /** The hour of a count of microseconds, any {@code long}. */
  HOUR(24, 10, 41, 84_375_000, 30, 0x1p30 / 84_375_000, 8),
  /** The minute of a count of microseconds, any {@code long}. */
  MINUTE(60, 8, 36, 14_062_500, 26, Math.nextUp(0x1p26 / 14_062_500), 2),
  /** The second of a count of microseconds, any {@code long}. */
  SECOND(60, 6, 38, 937_500, 23, 0x1p23 / 937_500, 4),
  /** The minute of a {@code TIME}, its nanoseconds of the day. */
  MINUTE_OF_TIME(60, 11, 0, 1_757_812_500, 32, 0x1p32 / 1_757_812_500, 1),
  /** The second of a {@code TIME}, its nanoseconds of the day. */
  SECOND_OF_TIME(60, 9, 0, 117_187_500, 29, 0x1p29 / 117_187_500, 2);

  private static final double TWO_52 = 0x1p52;

  /** How many of the field there are in a turn: it is from 0 to one less. */
  final int parts;
  /** The low bits of the count that no field depends on. */
  final int shift;
  /** The shift to the count's high part, or 0 for a count that is within a day. */
  final int high;
  /** A turn, in units of {@code 2^shift}. */
  final int turn;
  /** The bits of a turn's fraction. */
  final int bits;
  final double scale;
  /** The units of the fraction added against the product's rounding. */
  final int least;
  /** The whole turns in a unit of the high part, in units of {@code 2^shift}. */
  final long whole;
  /** What brings the count, moved up by {@code 2^63}, back to its place in the turn. */
  final long ahead;
  /** Added to the product: {@code 2^52 - 2^52 * scale + least}, each step exact. */
  final double back;

  VarkaClockTurn(int parts, int shift, int high, int turn, int bits, double scale, int least) {
    this.parts = parts;
    this.shift = shift;
    this.high = high;
    this.turn = turn;
    this.bits = bits;
    this.scale = scale;
    this.least = least;
    this.whole = high == 0 ? 0 : (1L << (high - shift)) / turn * turn;
    this.ahead = high == 0 ? 0 : Math.floorMod(Long.MIN_VALUE, (long) turn << shift) >> shift;
    this.back = TWO_52 - TWO_52 * scale + least;
  }

  /** Whether the count is any {@code long}, and not one within a day. */
  boolean anyLong() {
    return high != 0;
  }

  /** The greatest {@code v} of the class comment. */
  long most() {
    return anyLong()
        ? ahead + ((1L << (64 - high)) - 1) * ((1L << (high - shift)) - whole)
            + (1L << (high - shift)) - 1
        : (DateTimeConstants.NANOS_PER_DAY - 1) >>> shift;
  }
}
