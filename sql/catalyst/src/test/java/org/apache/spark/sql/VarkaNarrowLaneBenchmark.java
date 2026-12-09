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

package org.apache.spark.sql;

import java.io.Serializable;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.SerializedLambda;
import java.lang.management.ManagementFactory;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.ShortVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorShape;
import jdk.incubator.vector.VectorSpecies;
import jdk.jfr.FlightRecorder;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.Settle;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.TierState;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;

/**
 * What a {@code TINYINT} or {@code SMALLINT} column costs to compare in a Vector API loop under
 * the two ways a narrow lane can be carried, written by hand with no emitter (VARKA-329's
 * spike, which chooses the emitter's shape on a measurement before the emitter is touched).
 *
 * <p>The two arms of {@code b1 < b2}, written to a selection word, one bit a row, 64 rows to a
 * {@code long}:
 * <ul>
 *   <li>WIDENED: the column is read through a byte (short) species a quarter (half) as wide as
 *       the int species and converted to the int species, and the compare is an int compare. At
 *       128 bits the matching byte species would be 32 bits, which the Vector API does not have,
 *       so the load is 64 bits wide and converted in two parts; a second arm, WIDENED128, reads
 *       128 bits and converts in four.</li>
 *   <li>NATIVE: the column is read at the preferred byte (short) species, the compare is a byte
 *       (short) compare, and the mask is one {@code toLong} per group of rows.</li>
 * </ul>
 * Beside them an INT arm of the same predicate over {@code INT} columns (what a narrow column
 * costs against the int the engine has) and a SCALAR loop that packs the same word. Every arm's
 * words are checked against the scalar loop's before it is timed.
 *
 * <p>Two mixed shapes are int-driven, a narrow column against an int column. For {@code b < i}
 * the two arms are the same operations by construction (the column is widened at its load or at
 * the compare, and nothing is computed in the byte lane between), so only WIDENED is timed, and
 * the shape stands for both. For {@code greatest(b1, b2) < i} the byte maximum is computed in the
 * part-width byte species before the widening under NATIVE and after it under WIDENED, which is
 * where the two differ.
 *
 * <p>Every arm is driven to compiled code at its own turn, just before it is timed, through
 * {@link VarkaEmitterTestSupport.Settle}: at least eight drives, then two consecutive drives within
 * 30 percent, C2 idle after each, and the loop confirmed at C2 by the tier witness, which tells a
 * loop's own C2 compile from an on-stack-replacement version and sees a loop C2 inlined into its
 * caller. An arm that does not settle in 30 seconds says so on the console, with the reason, and
 * is timed as it is. Row counts are multiples of 64, so no loop has a tail: this measures the
 * loops, not the epilogue.
 *
 * <p>Run it with {@code -XX:CompileCommand=dontinline,<this class>::loop*} so that each loop is
 * a compile unit of its own, at {@code -XX:MaxVectorSize=64}, {@code 32} and {@code 16} for the
 * three widths. The run refuses to start without that command, and it accepts only that
 * spelling: {@code -XX:CompileCommand=dontinline,} and this class's loops, the class dotted or
 * slashed and the method after {@code ::} or a dot; a {@code dontinline} of another pattern is
 * refused. {@code -Dvarka.narrow.arms=widened,native,int,scalar} (a subset)
 * keeps the second byte species of one arm out of the JVM of the other, and
 * {@code -Dvarka.narrow.pastL3=true} adds the 33554432-row rung, the only one past the
 * last-level cache for bytes (about 600 MB of columns, so a default run leaves it out).
 *
 * <pre>
 *   build/sbt catalyst/Test/runMain org.apache.spark.sql.VarkaNarrowLaneBenchmark
 * </pre>
 */
public class VarkaNarrowLaneBenchmark extends VarkaBenchmarkBase {

  /**
   * A rung of the ladder: a row count and the bytes of a pair of columns it reads, which is what
   * a cache level holds. An {@code optIn} rung is timed only under {@code
   * -Dvarka.narrow.pastL3=true}: its columns are about 600 MB and a default run need not pay.
   */
  private record Rung(int numRows, String level, boolean optIn) {
    Rung(int numRows, String level) {
      this(numRows, level, false);
    }
  }

  /**
   * The rungs. The 8388608-row rung is at the edge of a 16 MB last-level cache for bytes (a byte
   * pair is 16 MB) and past it for shorts and ints; the 33554432-row rung is past it for all
   * three (a byte pair is 64 MB).
   */
  private static final List<Rung> LADDER = List.of(
      new Rung(16384, "pairs of 32 KB to 128 KB"),
      new Rung(262144, "pairs of 512 KB to 2 MB"),
      new Rung(1000000, "pairs of 2 MB to 8 MB"),
      new Rung(8388608, "pairs of 16 MB to 64 MB"),
      new Rung(33554432, "pairs of 64 MB to 256 MB", true));

  private static final String PAST_L3_PROPERTY = "varka.narrow.pastL3";

  /** The rungs this run times: the opt-in ones only when {@code varka.narrow.pastL3} is true. */
  private static List<Rung> ladder() {
    boolean pastL3 = Boolean.getBoolean(PAST_L3_PROPERTY);
    return LADDER.stream().filter(r -> pastL3 || !r.optIn()).toList();
  }

  /** Rows a timed iteration covers, so that one is long enough for a millisecond clock. */
  private static final long ROWS_PER_ITERATION = 1L << 27;

  private static final int MIN_WARM_DRIVES = 8;
  private static final double STEADY_FRACTION = 0.3;
  private static final long WARM_WAIT_MILLIS = 30_000;
  private static final Settle.Bounds SETTLE_BOUNDS =
      new Settle.Bounds(MIN_WARM_DRIVES, STEADY_FRACTION, WARM_WAIT_MILLIS);

  private static final String ARMS_PROPERTY = "varka.narrow.arms";

  private static final ByteOrder ORDER = ByteOrder.nativeOrder();

  private static final VectorSpecies<Integer> IS = IntVector.SPECIES_PREFERRED;
  private static final int IL = IS.length();

  // ---------------------------------------------------------------------------------------
  // The species each arm uses. Each sits in a holder so that a JVM that runs only some arms
  // defines only their species.
  // ---------------------------------------------------------------------------------------

  /** NATIVE: the preferred byte and short species. */
  private static final class Nat {
    static final VectorSpecies<Byte> B = ByteVector.SPECIES_PREFERRED;
    static final VectorSpecies<Short> S = ShortVector.SPECIES_PREFERRED;
    static final int LB = B.length();
    static final int LS = S.length();
    static final int GB = 64 / LB;
    static final int GS = 64 / LS;
  }

  /** WIDENED: a byte (short) species a quarter (half) of the int species' width, 64 bits least. */
  private static final class Wid {
    static final VectorSpecies<Byte> B = VectorSpecies.of(byte.class,
        VectorShape.forBitSize(Math.max(64, IS.vectorBitSize() / 4)));
    static final VectorSpecies<Short> S = VectorSpecies.of(short.class,
        VectorShape.forBitSize(Math.max(64, IS.vectorBitSize() / 2)));
    static final int RB = B.length();
    static final int RS = S.length();
    static final int PB = RB / IL;
    static final int PS = RS / IL;
    static final int GB = 64 / RB;
    static final int GS = 64 / RS;
  }

  /** WIDENED128: a 128-bit byte species converted in {@code 16 / IL} parts. */
  private static final class Wid128 {
    static final VectorSpecies<Byte> B = ByteVector.SPECIES_128;
    static final int RB = B.length();
    static final int PB = RB / IL;
    static final int GB = 64 / RB;
  }

  private static final int GI = 64 / IL;

  // ---------------------------------------------------------------------------------------
  // The loops. Each has the signature of Loop: a column, a second column, a third, the output
  // words, and the row count (a multiple of 64).
  // ---------------------------------------------------------------------------------------

  /** A loop over columns {@code a}, {@code b} and {@code c} into {@code out}. */
  @FunctionalInterface
  private interface Loop extends Serializable {
    void apply(MemorySegment a, MemorySegment b, MemorySegment c, long[] out, int n);
  }

  static void loopNativeByte(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int p = 0; p < Nat.GB; p++) {
        int at = i + p * Nat.LB;
        word |= ByteVector.fromMemorySegment(Nat.B, a, at, ORDER)
            .compare(VectorOperators.LT, ByteVector.fromMemorySegment(Nat.B, b, at, ORDER))
            .toLong() << (p * Nat.LB);
      }
      out[w] = word;
    }
  }

  static void loopNativeShort(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int p = 0; p < Nat.GS; p++) {
        int at = i + p * Nat.LS;
        word |= ShortVector.fromMemorySegment(Nat.S, a, at * 2L, ORDER)
            .compare(VectorOperators.LT, ShortVector.fromMemorySegment(Nat.S, b, at * 2L, ORDER))
            .toLong() << (p * Nat.LS);
      }
      out[w] = word;
    }
  }

  static void loopWidenedByte(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int g = 0; g < Wid.GB; g++) {
        int at = i + g * Wid.RB;
        var x = ByteVector.fromMemorySegment(Wid.B, a, at, ORDER);
        var y = ByteVector.fromMemorySegment(Wid.B, b, at, ORDER);
        for (int p = 0; p < Wid.PB; p++) {
          var xi = (IntVector) x.convertShape(VectorOperators.B2I, IS, p);
          var yi = (IntVector) y.convertShape(VectorOperators.B2I, IS, p);
          word |= xi.compare(VectorOperators.LT, yi).toLong() << (g * Wid.RB + p * IL);
        }
      }
      out[w] = word;
    }
  }

  static void loopWidenedByte128(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int g = 0; g < Wid128.GB; g++) {
        int at = i + g * Wid128.RB;
        var x = ByteVector.fromMemorySegment(Wid128.B, a, at, ORDER);
        var y = ByteVector.fromMemorySegment(Wid128.B, b, at, ORDER);
        for (int p = 0; p < Wid128.PB; p++) {
          var xi = (IntVector) x.convertShape(VectorOperators.B2I, IS, p);
          var yi = (IntVector) y.convertShape(VectorOperators.B2I, IS, p);
          word |= xi.compare(VectorOperators.LT, yi).toLong() << (g * Wid128.RB + p * IL);
        }
      }
      out[w] = word;
    }
  }

  static void loopWidenedShort(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int g = 0; g < Wid.GS; g++) {
        int at = i + g * Wid.RS;
        var x = ShortVector.fromMemorySegment(Wid.S, a, at * 2L, ORDER);
        var y = ShortVector.fromMemorySegment(Wid.S, b, at * 2L, ORDER);
        for (int p = 0; p < Wid.PS; p++) {
          var xi = (IntVector) x.convertShape(VectorOperators.S2I, IS, p);
          var yi = (IntVector) y.convertShape(VectorOperators.S2I, IS, p);
          word |= xi.compare(VectorOperators.LT, yi).toLong() << (g * Wid.RS + p * IL);
        }
      }
      out[w] = word;
    }
  }

  static void loopInt(MemorySegment a, MemorySegment b, MemorySegment c, long[] out, int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int g = 0; g < GI; g++) {
        long at = (long) (i + g * IL) * 4L;
        word |= IntVector.fromMemorySegment(IS, a, at, ORDER)
            .compare(VectorOperators.LT, IntVector.fromMemorySegment(IS, b, at, ORDER))
            .toLong() << (g * IL);
      }
      out[w] = word;
    }
  }

  /** {@code b < i}: the byte column widened by the part-width species, compared to the int one. */
  static void loopMixedByte(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int g = 0; g < Wid.GB; g++) {
        int at = i + g * Wid.RB;
        var x = ByteVector.fromMemorySegment(Wid.B, a, at, ORDER);
        for (int p = 0; p < Wid.PB; p++) {
          var xi = (IntVector) x.convertShape(VectorOperators.B2I, IS, p);
          var iv = IntVector.fromMemorySegment(IS, c, (long) (at + p * IL) * 4L, ORDER);
          word |= xi.compare(VectorOperators.LT, iv).toLong() << (g * Wid.RB + p * IL);
        }
      }
      out[w] = word;
    }
  }

  static void loopMixedShort(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int g = 0; g < Wid.GS; g++) {
        int at = i + g * Wid.RS;
        var x = ShortVector.fromMemorySegment(Wid.S, a, at * 2L, ORDER);
        for (int p = 0; p < Wid.PS; p++) {
          var xi = (IntVector) x.convertShape(VectorOperators.S2I, IS, p);
          var iv = IntVector.fromMemorySegment(IS, c, (long) (at + p * IL) * 4L, ORDER);
          word |= xi.compare(VectorOperators.LT, iv).toLong() << (g * Wid.RS + p * IL);
        }
      }
      out[w] = word;
    }
  }

  /** {@code greatest(b1, b2) < i}, widened first and the maximum taken on ints. */
  static void loopMaxWidenedByte(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int g = 0; g < Wid.GB; g++) {
        int at = i + g * Wid.RB;
        var x = ByteVector.fromMemorySegment(Wid.B, a, at, ORDER);
        var y = ByteVector.fromMemorySegment(Wid.B, b, at, ORDER);
        for (int p = 0; p < Wid.PB; p++) {
          var xi = (IntVector) x.convertShape(VectorOperators.B2I, IS, p);
          var yi = (IntVector) y.convertShape(VectorOperators.B2I, IS, p);
          var iv = IntVector.fromMemorySegment(IS, c, (long) (at + p * IL) * 4L, ORDER);
          word |= xi.lanewise(VectorOperators.MAX, yi).compare(VectorOperators.LT, iv).toLong()
              << (g * Wid.RB + p * IL);
        }
      }
      out[w] = word;
    }
  }

  /** {@code greatest(b1, b2) < i}, the maximum taken in the byte species, then widened. */
  static void loopMaxNativeByte(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int g = 0; g < Wid.GB; g++) {
        int at = i + g * Wid.RB;
        var m = ByteVector.fromMemorySegment(Wid.B, a, at, ORDER).lanewise(VectorOperators.MAX,
            ByteVector.fromMemorySegment(Wid.B, b, at, ORDER));
        for (int p = 0; p < Wid.PB; p++) {
          var mi = (IntVector) m.convertShape(VectorOperators.B2I, IS, p);
          var iv = IntVector.fromMemorySegment(IS, c, (long) (at + p * IL) * 4L, ORDER);
          word |= mi.compare(VectorOperators.LT, iv).toLong() << (g * Wid.RB + p * IL);
        }
      }
      out[w] = word;
    }
  }

  static void loopMaxWidenedShort(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int g = 0; g < Wid.GS; g++) {
        int at = i + g * Wid.RS;
        var x = ShortVector.fromMemorySegment(Wid.S, a, at * 2L, ORDER);
        var y = ShortVector.fromMemorySegment(Wid.S, b, at * 2L, ORDER);
        for (int p = 0; p < Wid.PS; p++) {
          var xi = (IntVector) x.convertShape(VectorOperators.S2I, IS, p);
          var yi = (IntVector) y.convertShape(VectorOperators.S2I, IS, p);
          var iv = IntVector.fromMemorySegment(IS, c, (long) (at + p * IL) * 4L, ORDER);
          word |= xi.lanewise(VectorOperators.MAX, yi).compare(VectorOperators.LT, iv).toLong()
              << (g * Wid.RS + p * IL);
        }
      }
      out[w] = word;
    }
  }

  static void loopMaxNativeShort(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int g = 0; g < Wid.GS; g++) {
        int at = i + g * Wid.RS;
        var m = ShortVector.fromMemorySegment(Wid.S, a, at * 2L, ORDER).lanewise(
            VectorOperators.MAX, ShortVector.fromMemorySegment(Wid.S, b, at * 2L, ORDER));
        for (int p = 0; p < Wid.PS; p++) {
          var mi = (IntVector) m.convertShape(VectorOperators.S2I, IS, p);
          var iv = IntVector.fromMemorySegment(IS, c, (long) (at + p * IL) * 4L, ORDER);
          word |= mi.compare(VectorOperators.LT, iv).toLong() << (g * Wid.RS + p * IL);
        }
      }
      out[w] = word;
    }
  }

  // The scalar loops: what a row engine does per row, packing the same word.

  static void loopScalarByte(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int k = 0; k < 64; k++) {
        word |= (a.get(ValueLayout.JAVA_BYTE, i + k) < b.get(ValueLayout.JAVA_BYTE, i + k)
            ? 1L : 0L) << k;
      }
      out[w] = word;
    }
  }

  static void loopScalarShort(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int k = 0; k < 64; k++) {
        long at = (i + k) * 2L;
        word |= (a.get(ValueLayout.JAVA_SHORT, at) < b.get(ValueLayout.JAVA_SHORT, at)
            ? 1L : 0L) << k;
      }
      out[w] = word;
    }
  }

  static void loopScalarInt(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int k = 0; k < 64; k++) {
        long at = (i + k) * 4L;
        word |= (a.get(ValueLayout.JAVA_INT, at) < b.get(ValueLayout.JAVA_INT, at)
            ? 1L : 0L) << k;
      }
      out[w] = word;
    }
  }

  static void loopScalarMixedByte(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int k = 0; k < 64; k++) {
        word |= (a.get(ValueLayout.JAVA_BYTE, i + k) < c.get(ValueLayout.JAVA_INT, (i + k) * 4L)
            ? 1L : 0L) << k;
      }
      out[w] = word;
    }
  }

  static void loopScalarMixedShort(MemorySegment a, MemorySegment b, MemorySegment c,
      long[] out, int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int k = 0; k < 64; k++) {
        word |= (a.get(ValueLayout.JAVA_SHORT, (i + k) * 2L)
            < c.get(ValueLayout.JAVA_INT, (i + k) * 4L) ? 1L : 0L) << k;
      }
      out[w] = word;
    }
  }

  static void loopScalarMaxByte(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int k = 0; k < 64; k++) {
        int m = Math.max(a.get(ValueLayout.JAVA_BYTE, i + k), b.get(ValueLayout.JAVA_BYTE, i + k));
        word |= (m < c.get(ValueLayout.JAVA_INT, (i + k) * 4L) ? 1L : 0L) << k;
      }
      out[w] = word;
    }
  }

  static void loopScalarMaxShort(MemorySegment a, MemorySegment b, MemorySegment c, long[] out,
      int n) {
    for (int i = 0, w = 0; i < n; i += 64, w++) {
      long word = 0;
      for (int k = 0; k < 64; k++) {
        long at = (i + k) * 2L;
        int m = Math.max(a.get(ValueLayout.JAVA_SHORT, at), b.get(ValueLayout.JAVA_SHORT, at));
        word |= (m < c.get(ValueLayout.JAVA_INT, (i + k) * 4L) ? 1L : 0L) << k;
      }
      out[w] = word;
    }
  }

  // ---------------------------------------------------------------------------------------
  // The arms and the data
  // ---------------------------------------------------------------------------------------

  /** Which columns of the rung an arm reads. */
  private enum Columns { BYTES, SHORTS, INTS }

  /** The groups of arms {@code -Dvarka.narrow.arms} selects among, by lower-case name. */
  private enum Group {
    WIDENED, NATIVE, INT, SCALAR;

    String token() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * One arm: the group it is selected by, its case name, the loop's method name (for the code
   * list), the loop, the columns it reads, and the scalar loop of the same shape that checks it.
   */
  private record Arm(Group group, String label, String method, Loop loop, Columns columns,
      Loop reference) {

    /** An arm whose method name is the one the loop's method reference names. */
    Arm(Group group, String label, Loop loop, Columns columns, Loop reference) {
      this(group, label, methodOf(loop), loop, columns, reference);
    }
  }

  /** The name of the static method a method reference to one of this class's loops names. */
  private static String methodOf(Loop loop) {
    try {
      var writeReplace = loop.getClass().getDeclaredMethod("writeReplace");
      writeReplace.setAccessible(true);
      return ((SerializedLambda) writeReplace.invoke(loop)).getImplMethodName();
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("cannot read the method a loop reference names", e);
    }
  }

  /** The columns of one rung. */
  private record Data(int numRows, MemorySegment bytes1, MemorySegment bytes2,
      MemorySegment shorts1, MemorySegment shorts2, MemorySegment ints1, MemorySegment ints2,
      MemorySegment smallInts) {

    MemorySegment[] of(Columns c) {
      return switch (c) {
        case BYTES -> new MemorySegment[] {bytes1, bytes2, smallInts};
        case SHORTS -> new MemorySegment[] {shorts1, shorts2, smallInts};
        case INTS -> new MemorySegment[] {ints1, ints2, smallInts};
      };
    }
  }

  private static MemorySegment random(Arena arena, long bytes, long seed) {
    MemorySegment seg = arena.allocate(bytes, 64);
    var r = new SplittableRandom(seed);
    for (long off = 0; off < bytes; off += 8) {
      seg.set(ValueLayout.JAVA_LONG, off, r.nextLong());
    }
    return seg;
  }

  private static MemorySegment smallInts(Arena arena, int n, long seed) {
    MemorySegment seg = arena.allocate(n * 4L, 64);
    var r = new SplittableRandom(seed);
    for (int i = 0; i < n; i++) {
      seg.set(ValueLayout.JAVA_INT, i * 4L, r.nextInt(-200, 200));
    }
    return seg;
  }

  private static Data data(Arena arena, int n) {
    return new Data(n, random(arena, n, 1), random(arena, n, 2), random(arena, n * 2L, 3),
        random(arena, n * 2L, 4), random(arena, n * 4L, 5), random(arena, n * 4L, 6),
        smallInts(arena, n, 7));
  }

  /** The scalar loops that check each shape's arms. */
  private static final Loop SCALAR_BYTE = VarkaNarrowLaneBenchmark::loopScalarByte;
  private static final Loop SCALAR_SHORT = VarkaNarrowLaneBenchmark::loopScalarShort;
  private static final Loop SCALAR_INT = VarkaNarrowLaneBenchmark::loopScalarInt;
  private static final Loop SCALAR_MIXED_BYTE = VarkaNarrowLaneBenchmark::loopScalarMixedByte;
  private static final Loop SCALAR_MIXED_SHORT = VarkaNarrowLaneBenchmark::loopScalarMixedShort;
  private static final Loop SCALAR_MAX_BYTE = VarkaNarrowLaneBenchmark::loopScalarMaxByte;
  private static final Loop SCALAR_MAX_SHORT = VarkaNarrowLaneBenchmark::loopScalarMaxShort;

  private static List<Arm> arms() {
    var arms = new ArrayList<Arm>();
    // Shape 1: b1 < b2.
    arms.add(new Arm(Group.WIDENED, "TINYINT b1 < b2, WIDENED",
        VarkaNarrowLaneBenchmark::loopWidenedByte, Columns.BYTES, SCALAR_BYTE));
    if (Math.max(64, IS.vectorBitSize() / 4) != 128) {
      arms.add(new Arm(Group.WIDENED, "TINYINT b1 < b2, WIDENED 128-bit loads",
          VarkaNarrowLaneBenchmark::loopWidenedByte128, Columns.BYTES, SCALAR_BYTE));
    }
    arms.add(new Arm(Group.NATIVE, "TINYINT b1 < b2, NATIVE",
        VarkaNarrowLaneBenchmark::loopNativeByte, Columns.BYTES, SCALAR_BYTE));
    arms.add(new Arm(Group.SCALAR, "TINYINT b1 < b2, scalar",
        VarkaNarrowLaneBenchmark::loopScalarByte, Columns.BYTES, SCALAR_BYTE));
    arms.add(new Arm(Group.WIDENED, "SMALLINT s1 < s2, WIDENED",
        VarkaNarrowLaneBenchmark::loopWidenedShort, Columns.SHORTS, SCALAR_SHORT));
    arms.add(new Arm(Group.NATIVE, "SMALLINT s1 < s2, NATIVE",
        VarkaNarrowLaneBenchmark::loopNativeShort, Columns.SHORTS, SCALAR_SHORT));
    arms.add(new Arm(Group.SCALAR, "SMALLINT s1 < s2, scalar",
        VarkaNarrowLaneBenchmark::loopScalarShort, Columns.SHORTS, SCALAR_SHORT));
    arms.add(new Arm(Group.INT, "INT i1 < i2",
        VarkaNarrowLaneBenchmark::loopInt, Columns.INTS, SCALAR_INT));
    arms.add(new Arm(Group.SCALAR, "INT i1 < i2, scalar",
        VarkaNarrowLaneBenchmark::loopScalarInt, Columns.INTS, SCALAR_INT));
    // Shape 2: b < i, int-driven; both arms are these operations.
    arms.add(new Arm(Group.WIDENED, "TINYINT b < i (WIDENED, and NATIVE: the same operations)",
        VarkaNarrowLaneBenchmark::loopMixedByte, Columns.BYTES, SCALAR_MIXED_BYTE));
    arms.add(new Arm(Group.SCALAR, "TINYINT b < i, scalar",
        VarkaNarrowLaneBenchmark::loopScalarMixedByte, Columns.BYTES, SCALAR_MIXED_BYTE));
    arms.add(new Arm(Group.WIDENED, "SMALLINT s < i (WIDENED, and NATIVE: the same operations)",
        VarkaNarrowLaneBenchmark::loopMixedShort, Columns.SHORTS, SCALAR_MIXED_SHORT));
    arms.add(new Arm(Group.SCALAR, "SMALLINT s < i, scalar",
        VarkaNarrowLaneBenchmark::loopScalarMixedShort, Columns.SHORTS, SCALAR_MIXED_SHORT));
    // Shape 3: greatest(b1, b2) < i.
    arms.add(new Arm(Group.WIDENED, "TINYINT greatest(b1, b2) < i, WIDENED",
        VarkaNarrowLaneBenchmark::loopMaxWidenedByte, Columns.BYTES, SCALAR_MAX_BYTE));
    arms.add(new Arm(Group.NATIVE, "TINYINT greatest(b1, b2) < i, NATIVE",
        VarkaNarrowLaneBenchmark::loopMaxNativeByte, Columns.BYTES, SCALAR_MAX_BYTE));
    arms.add(new Arm(Group.SCALAR, "TINYINT greatest(b1, b2) < i, scalar",
        VarkaNarrowLaneBenchmark::loopScalarMaxByte, Columns.BYTES, SCALAR_MAX_BYTE));
    arms.add(new Arm(Group.WIDENED, "SMALLINT greatest(s1, s2) < i, WIDENED",
        VarkaNarrowLaneBenchmark::loopMaxWidenedShort, Columns.SHORTS, SCALAR_MAX_SHORT));
    arms.add(new Arm(Group.NATIVE, "SMALLINT greatest(s1, s2) < i, NATIVE",
        VarkaNarrowLaneBenchmark::loopMaxNativeShort, Columns.SHORTS, SCALAR_MAX_SHORT));
    arms.add(new Arm(Group.SCALAR, "SMALLINT greatest(s1, s2) < i, scalar",
        VarkaNarrowLaneBenchmark::loopScalarMaxShort, Columns.SHORTS, SCALAR_MAX_SHORT));
    return arms;
  }

  /**
   * The groups {@code -Dvarka.narrow.arms} names, comma separated, white space around a name
   * ignored; an unknown name or a name given twice is refused.
   */
  private static Set<Group> selectedGroups() {
    String value = System.getProperty(ARMS_PROPERTY, "widened,native,int,scalar");
    var groups = EnumSet.noneOf(Group.class);
    for (String token : value.split(",", -1)) {
      String name = token.strip();
      Group group = Arrays.stream(Group.values()).filter(g -> g.token().equals(name))
          .findFirst().orElseThrow(() -> new IllegalArgumentException("-D" + ARMS_PROPERTY
              + " names \"" + name + "\", which is none of "
              + Arrays.stream(Group.values()).map(Group::token).toList()));
      if (!groups.add(group)) {
        throw new IllegalArgumentException("-D" + ARMS_PROPERTY + " names " + name + " twice");
      }
    }
    return groups;
  }

  // ---------------------------------------------------------------------------------------
  // Driving an arm to compiled code
  // ---------------------------------------------------------------------------------------

  /**
   * Refuses a run that cannot tell whether a loop is compiled: one where {@code
   * Compiler.codelist} is unreadable, JFR is off so the tier witness cannot record, or no
   * {@code dontinline} compile command for this class's loops is set, so that a loop method is
   * inlined into its caller and has no code of its own to find in the list.
   */
  private static void requireHarness() {
    try {
      VarkaTierWitness.readCodeList();
    } catch (IllegalStateException | LinkageError e) {
      throw new IllegalStateException("Compiler.codelist cannot be read (" + e + "), so no loop"
          + " can be shown compiled; run on a HotSpot JVM with the DiagnosticCommand MBean", e);
    }
    requireJfr();
    boolean dontInline = ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
        .anyMatch(VarkaNarrowLaneBenchmark::keepsTheLoopsOutOfLine);
    require(dontInline, "no -XX:CompileCommand=dontinline,"
        + VarkaNarrowLaneBenchmark.class.getName().replace('.', '/') + "::loop* is set, so a"
        + " loop may be inlined into the drive and show no code of its own in the code list");
  }

  /** Refuses a JVM where JFR is off, before the tier witness would throw its own error. */
  private static void requireJfr() {
    require(FlightRecorder.isAvailable(), "FlightRecorder is unavailable (a JVM run with"
        + " -XX:-FlightRecorder), so the tier witness cannot say what C2 compiled; run on a"
        + " HotSpot JVM with JFR enabled");
  }

  /**
   * Whether the JVM argument {@code arg} is this class's {@code dontinline loop*} command, with
   * the class named in HotSpot's slash form or its dotted one and the method after {@code ::} or a
   * dot. The comparison is the pair spike's, shared so that a command of some other pattern is
   * never mistaken for this class's.
   */
  static boolean keepsTheLoopsOutOfLine(String arg) {
    return VarkaDecimalPairSpikeBenchmark.isCommand(arg,
        VarkaNarrowLaneBenchmark.class.getName(), "dontinline", "loop*");
  }

  private static void drive(Arm arm, MemorySegment[] cols, long[] out, int numRows, int reps) {
    for (int r = 0; r < reps; r++) {
      arm.loop().apply(cols[0], cols[1], cols[2], out, numRows);
    }
  }

  /**
   * Drives {@code arm} until its loop method is C2 code as the tier witness confirms it and the
   * drive time is steady, through {@link VarkaEmitterTestSupport.Settle}.
   */
  private static void driveToCompiledCode(Arm arm, MemorySegment[] cols, long[] out,
      int numRows, int reps) {
    var settle = new Settle(VarkaNarrowLaneBenchmark.class, Set.of(arm.method()), Map.of(),
        () -> drive(arm, cols, out, numRows, reps), SETTLE_BOUNDS, true);
    TierState state = Settle.drive(settle);
    if (state.settled()) {
      System.out.println("VarkaNarrowLaneBenchmark: " + arm.label() + " at " + numRows
          + " rows settled after " + state.drives() + " drives, the loop confirmed at C2");
      return;
    }
    System.out.println("VarkaNarrowLaneBenchmark: " + arm.label() + " at " + numRows
        + " rows did not settle in " + WARM_WAIT_MILLIS + " ms (" + state.drives() + " drives,"
        + " the last " + TimeUnit.NANOSECONDS.toMicros(state.lastDriveNanos()) + " us after "
        + TimeUnit.NANOSECONDS.toMicros(state.previousDriveNanos()) + " us, C2 "
        + (state.c2Idle() ? "idle" : "busy")
        + (state.reason().isEmpty() ? "" : ", " + state.reason())
        + ", loops C2 " + state.loopsC2() + ", kernel code " + state.kernelLevels()
        + "); it is timed as it is");
  }

  // ---------------------------------------------------------------------------------------
  // The benchmark
  // ---------------------------------------------------------------------------------------

  /**
   * Refuses a results-file run on a JVM without JFR before Spark's main opens the results file,
   * which it empties: {@link #requireHarness}'s check would run too late.
   */
  @Override
  public void main(String[] args) {
    if ("1".equals(System.getenv("SPARK_GENERATE_BENCHMARK_FILES"))) {
      requireJfr();
    }
    super.main(args);
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    var groups = selectedGroups();
    // The arms to time: only those a -Dvarka.bench.only names, and none in a dry run, which still
    // builds every arm (so that a loop reference that names no method fails there).
    var arms = arms().stream()
        .filter(a -> groups.contains(a.group()))
        .filter(a -> only().map(a.label()::contains).orElse(true)).toList();
    if (dryRun()) {
      return;
    }
    require(!arms.isEmpty(), "no arm is in groups "
        + groups.stream().map(Group::token).sorted().toList()
        + only().map(o -> " with a label holding \"" + o + "\"").orElse("")
        + ", so the run would time nothing");
    requireHarness();
    // The witness records from before any loop runs, so it knows every compile of the class:
    // which are on-stack replacements, and which loops C2 inlined into a caller.
    var witness = VarkaTierWitness.get();
    witness.watch(VarkaNarrowLaneBenchmark.class.getName());
    try {
      section("narrow-lane hand loops at " + IS.vectorBitSize() + " bits, arms "
          + groups.stream().map(Group::token).sorted().toList(), () -> {
            for (Rung rung : ladder()) {
              runRung(rung, arms);
            }
          });
    } finally {
      VarkaTierWitness.close();
    }
  }

  private void runRung(Rung rung, List<Arm> arms) {
    int n = rung.numRows();
    require(n % 64 == 0, n + " rows is not a multiple of 64");
    int reps = (int) Math.max(1, ROWS_PER_ITERATION / n);
    try (Arena arena = Arena.ofConfined()) {
      Data d = data(arena, n);
      var benchmark = benchmark(n + " rows - " + rung.level(), (long) n * reps)
          .minIterations(3).warmup(Duration.ofSeconds(1)).minTime(Duration.ofSeconds(1)).build();
      for (Arm arm : arms) {
        MemorySegment[] cols = d.of(arm.columns());
        long[] out = new long[n / 64];
        long[] expected = new long[n / 64];
        arm.reference().apply(cols[0], cols[1], cols[2], expected, n);
        arm.loop().apply(cols[0], cols[1], cols[2], out, n);
        require(Arrays.equals(out, expected), arm.label() + " disagrees with the scalar loop");
        var settled = new AtomicBoolean();
        benchmark.addTimerCase(arm.label(), timer -> {
          if (settled.compareAndSet(false, true)) {
            driveToCompiledCode(arm, cols, out, n, reps);
            // The words the compiled code wrote, not the first call's: the check before the
            // timing ran the loop in the interpreter, where the Vector API is its Java code.
            require(Arrays.equals(out, expected),
                arm.label() + " disagrees with the scalar loop in compiled code");
          }
          timer.startTiming();
          drive(arm, cols, out, n, reps);
          timer.stopTiming();
        });
      }
      runCases(benchmark);
    }
  }
}
