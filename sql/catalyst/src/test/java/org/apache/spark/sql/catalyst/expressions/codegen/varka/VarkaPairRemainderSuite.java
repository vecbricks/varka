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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalStoreTables.label;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.DecimalVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.VarkaDecimalRemainderSpikeBenchmark;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalWordSuite.Answer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalWordSuite.Column;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalWord;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;
import org.apache.spark.sql.util.ArrowUtils;

/**
 * The remainder of two 128-bit decimal pairs ({@link PairRemainder}, `m8/VARKA-577.md` 577b): its
 * two words as two long outputs over two {@code DECIMAL(38, s)} columns of sixteen-byte slots,
 * held to Spark's decimal {@code Remainder} and {@code Pmod} over the unscaled values, which at
 * one scale are {@link BigInteger#remainder} and, for {@code pmod}, {@code (r + y) % y} where
 * {@code r < 0} ({@code arithmetic.scala}'s {@code pmod}).
 *
 * <p>The rows are the remainder spike's ({@code VarkaDecimalRemainderSpikeBenchmark.row}): the
 * edges of `VARKA-577.md` 3.2 and a seeded draw. Each kernel runs at one (unbaked), two, four and
 * eight long lanes, in the dense body and the masked one. In a JVM of its own: the widths are
 * several species of the long lane, which the shared JVM refuses (VARKA-246).
 */
@VarkaSuite(ownJvm = true)
public final class VarkaPairRemainderSuite {

  private static final int[] WIDTHS = {1, 2, 4, 8};
  /**
   * Shorter than a lane group at the wider widths, one whose last row is in the epilogue at every
   * baked width, and one with no epilogue.
   */
  private static final int[] LENGTHS = {3, 37, 64};
  private static final int PRECISION = 38;
  /** The rows of each table: 128 of each of the spike's 32 kinds of row. */
  private static final int ROWS = 4096;

  /** Spark's answer for a valid pair with a non-zero divisor. */
  static BigInteger spark(DivKind kind, BigInteger x, BigInteger y) {
    BigInteger r = x.remainder(y);
    return kind == DivKind.PMOD && r.signum() < 0 ? r.add(y).remainder(y) : r;
  }

  /**
   * The pairs: the remainder spike's rows, which among every 32 hold its edges (`VARKA-577.md`
   * 3.2) and otherwise two values of any digit count, as its own suite checks its forms over.
   */
  static List<BigInteger[]> pairs(long seed) {
    var random = new Random(seed);
    return IntStream.range(0, ROWS).mapToObj(i -> VarkaDecimalRemainderSpikeBenchmark.row(i,
        random)).toList();
  }

  private static DecimalWord lo(int ordinal) {
    return new DecimalWord(ordinal, Word.LOW, PRECISION);
  }

  private static DecimalWord hi(int ordinal) {
    return new DecimalWord(ordinal, Word.HIGH, PRECISION);
  }

  /** The two words of {@code kind} over columns 0 and 1, low first. */
  static List<VarkaVectorIR> roots(DivKind kind, Overflow mode) {
    return List.of(new PairRemainder(kind, mode, lo(0), hi(0), lo(1), hi(1), Word.LOW),
        new PairRemainder(kind, mode, lo(0), hi(0), lo(1), hi(1), Word.HIGH));
  }

  static VarkaFusedKernel kernel(List<VarkaVectorIR> roots, int lanes,
      List<VarkaEmitterFixtures.Loaded> loaded) {
    var emitted = VarkaEmitterFixtures.emit(roots, 2, 0,
        VarkaMatrixRuns.BASE.withLanesOverride(lanes));
    List<String> errors = VarkaEmitterTestSupport.verify(emitted.bytes());
    assertTrue(errors.isEmpty(), () -> "the class does not verify: " + errors);
    VarkaEmitterFixtures.Loaded l = VarkaEmitterFixtures.load(emitted);
    loaded.add(l);
    return l.kernel();
  }

  /** A batch of dividends and divisors. */
  record Batch(Column xs, Column ys) {
    /**
     * The {@code n} pairs from {@code from}; when {@code masked} the dividend is null on one row
     * in five and the divisor on another, each null over a value.
     */
    static Batch of(List<BigInteger[]> pairs, int from, int n, boolean masked) {
      var xs = new Column(new BigInteger[n], new boolean[n], PRECISION);
      var ys = new Column(new BigInteger[n], new boolean[n], PRECISION);
      for (int i = 0; i < n; i++) {
        xs.values()[i] = pairs.get(from + i)[0];
        ys.values()[i] = pairs.get(from + i)[1];
        xs.nulls()[i] = masked && (from + i) % 5 == 1;
        ys.nulls()[i] = masked && (from + i) % 5 == 3;
      }
      return new Batch(xs, ys);
    }

    boolean valid(int i) {
      return !xs.nulls()[i] && !ys.nulls()[i];
    }

    boolean zeroDivisor() {
      return IntStream.range(0, ys.length())
          .anyMatch(i -> valid(i) && ys.values()[i].signum() == 0);
    }

    Answer run(VarkaFusedKernel k, int outputs) {
      try (BufferAllocator allocator =
          ArrowUtils.rootAllocator().newChildAllocator("varka-pair-remainder", 0, Long.MAX_VALUE);
          DecimalVector x = VarkaDecimalWordSuite.vector(xs, allocator);
          DecimalVector y = VarkaDecimalWordSuite.vector(ys, allocator)) {
        return VarkaDecimalWordSuite.run(k, List.of(x, y), outputs, new long[0]);
      }
    }
  }

  /**
   * Runs {@code kind} under {@code mode} over {@code pairs} cut into batches of {@code length}
   * rows and returns the first mismatch or null. A valid zero divisor is null under {@code NULL};
   * under {@code FAIL} a batch holding one must decline and every other batch answer.
   */
  private static String check(DivKind kind, Overflow mode, VarkaFusedKernel k,
      List<BigInteger[]> pairs, int length, boolean masked, String where) {
    for (int from = 0; from < pairs.size(); from += length) {
      int n = Math.min(length, pairs.size() - from);
      Batch batch = Batch.of(pairs, from, n, masked);
      Answer got = batch.run(k, 2);
      String at = where + ", rows " + from + " to " + (from + n - 1);
      if (mode == Overflow.FAIL && batch.zeroDivisor()) {
        // The status names every reason the body holds, the columns' slot check among them.
        if ((got.status() & VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO) == 0) {
          return at + ": a valid zero divisor under FAIL, yet the status is " + got.status();
        }
        continue;
      }
      if (got.status() != 0) {
        return at + ": declined with status " + got.status();
      }
      for (int i = 0; i < n; i++) {
        BigInteger x = batch.xs().values()[i];
        BigInteger y = batch.ys().values()[i];
        boolean valid = batch.valid(i) && y.signum() != 0;
        if (got.valid()[0][i] != valid || got.valid()[1][i] != valid) {
          return at + ": row " + (from + i) + " (" + x + " by " + y + ") has a word that is "
              + (valid ? "null" : "valid");
        }
        if (valid) {
          BigInteger expected = spark(kind, x, y);
          var answer = new DecimalWords(got.values()[0][i], got.values()[1][i]);
          if (!answer.value().equals(expected)) {
            return at + ": " + kind + " of " + x + " by " + y + " is " + expected
                + ", the kernel answers " + answer.value();
          }
        }
      }
    }
    return null;
  }

  private static String table(DivKind kind, Overflow mode) {
    List<BigInteger[]> pairs = pairs(17L + kind.ordinal());
    if (mode == Overflow.WRAP) {
      pairs = pairs.stream().filter(p -> p[1].signum() != 0).toList();
    }
    var loaded = new ArrayList<VarkaEmitterFixtures.Loaded>();
    try {
      for (int lanes : WIDTHS) {
        VarkaFusedKernel k = kernel(roots(kind, mode), lanes, loaded);
        for (int length : LENGTHS) {
          for (boolean masked : new boolean[] {false, true}) {
            String m = check(kind, mode, k, pairs, length, masked, kind + " " + mode + " at "
                + label(lanes) + ", batches of " + length + (masked ? ", with nulls" : ""));
            if (m != null) {
              return m;
            }
          }
        }
      }
    } finally {
      loaded.forEach(l -> l.loader().release());
    }
    return null;
  }

  @Test
  @DisplayName("x % y over two 38-digit decimals is Spark's remainder at every edge, a zero "
      + "divisor null")
  void remainderNull() {
    assertNull(table(DivKind.REM, Overflow.NULL));
  }

  @Test
  @DisplayName("pmod(x, y) over two 38-digit decimals is Spark's pmod at every edge, a zero "
      + "divisor null")
  void pmodNull() {
    assertNull(table(DivKind.PMOD, Overflow.NULL));
  }

  @Test
  @DisplayName("under FAIL a batch with a valid zero divisor declines, and a null one does not")
  void zeroDivisorFails() {
    assertNull(table(DivKind.REM, Overflow.FAIL));
    assertNull(table(DivKind.PMOD, Overflow.FAIL));
  }

  @Test
  @DisplayName("under WRAP the remainder tests no divisor and answers every non-zero one")
  void wrapTestsNothing() {
    assertNull(table(DivKind.REM, Overflow.WRAP));
  }

  @Test
  @DisplayName("a body holding both words computes the remainder once: one reciprocal a body")
  void bothWordsShareOneComputation() {
    for (int lanes : WIDTHS) {
      var emitted = VarkaEmitterFixtures.emit(roots(DivKind.PMOD, Overflow.NULL), 2, 0,
          VarkaMatrixRuns.BASE.withLanesOverride(lanes));
      List<String> bodies = VarkaEmitterTestSupport.methodNames(emitted.bytes()).stream()
          .filter(m -> m.startsWith("loop") || m.startsWith("epilogue")).toList();
      assertTrue(bodies.stream().anyMatch(m -> m.startsWith("loop")), () -> "bodies " + bodies);
      for (String body : bodies) {
        assertEquals(1, VarkaDecimalWordSuite.count(emitted.bytes(), body, "div"),
            () -> body + " at " + label(lanes) + " divides once");
      }
    }
  }

  /**
   * The remainder's words used both inside a conditional arm and outside it, in the body's one
   * straight line: roots {@code (c ? rem.lo : y.lo)}, {@code rem.lo}, {@code rem.hi} with
   * {@code c = x.lo > y.lo}, and the arrangements of it. A conditional evaluates both arms and
   * blends, so the first visit dominates every later one wherever it sits.
   */
  private static String sharedAcrossArms(int arrangement, DivKind kind, int lanes,
      List<VarkaEmitterFixtures.Loaded> loaded) {
    Compare c = new Compare(CompareOp.GT, lo(0), lo(1));
    var rem = roots(kind, Overflow.NULL);
    VarkaVectorIR remLo = rem.get(0);
    VarkaVectorIR remHi = rem.get(1);
    List<VarkaVectorIR> roots = switch (arrangement) {
      case 0 -> List.of(new IfElse(c, remLo, lo(1)), remLo, remHi);
      case 1 -> List.of(remLo, remHi, new IfElse(c, remLo, lo(1)));
      case 2 -> List.of(new IfElse(c, lo(1), remHi), remLo, remHi);
      default -> List.of(remLo, new IfElse(c, remLo, remHi), remHi);
    };
    VarkaFusedKernel k = kernel(roots, lanes, loaded);
    List<BigInteger[]> pairs = pairs(99L + arrangement).stream()
        .filter(p -> p[1].signum() != 0).toList();
    for (int length : LENGTHS) {
      for (boolean masked : new boolean[] {false, true}) {
        for (int from = 0; from < pairs.size(); from += length) {
          int n = Math.min(length, pairs.size() - from);
          Batch batch = Batch.of(pairs, from, n, masked);
          Answer got = batch.run(k, 3);
          String at = "arrangement " + arrangement + " " + kind + " at " + label(lanes)
              + ", batches of " + length + (masked ? ", with nulls" : "") + ", rows " + from;
          if (got.status() != 0) {
            return at + ": declined with status " + got.status();
          }
          for (int i = 0; i < n; i++) {
            if (!batch.valid(i)) {
              continue;
            }
            BigInteger x = batch.xs().values()[i];
            BigInteger y = batch.ys().values()[i];
            DecimalWords w = DecimalWords.of(spark(kind, x, y));
            long yLo = DecimalWords.of(y).lo();
            boolean cv = DecimalWords.of(x).lo() > yLo;
            long[] want = switch (arrangement) {
              case 0 -> new long[] {cv ? w.lo() : yLo, w.lo(), w.hi()};
              case 1 -> new long[] {w.lo(), w.hi(), cv ? w.lo() : yLo};
              case 2 -> new long[] {cv ? yLo : w.hi(), w.lo(), w.hi()};
              default -> new long[] {w.lo(), cv ? w.lo() : w.hi(), w.hi()};
            };
            for (int o = 0; o < 3; o++) {
              if (!got.valid()[o][i] || got.values()[o][i] != want[o]) {
                return at + ": row " + (from + i) + " (" + x + " by " + y + ") output " + o
                    + " is " + got.values()[o][i] + ", expected " + want[o];
              }
            }
          }
        }
      }
    }
    return null;
  }

  @Test
  @DisplayName("a remainder visited first inside a conditional arm and again outside it, or the "
      + "reverse, reads a computed value in both")
  void sharedAcrossConditionalArms() {
    var loaded = new ArrayList<VarkaEmitterFixtures.Loaded>();
    try {
      for (DivKind kind : List.of(DivKind.REM, DivKind.PMOD)) {
        for (int arrangement = 0; arrangement < 4; arrangement++) {
          for (int lanes : WIDTHS) {
            assertNull(sharedAcrossArms(arrangement, kind, lanes, loaded));
          }
        }
      }
    } finally {
      loaded.forEach(l -> l.loader().release());
    }
  }

  @Test
  @DisplayName("a pair remainder renders by kind, mode and word, and takes only long values")
  void rendersApartAndRefusesOtherLanes() {
    List<VarkaVectorIR> rem = roots(DivKind.REM, Overflow.NULL);
    List<VarkaVectorIR> pmod = roots(DivKind.PMOD, Overflow.NULL);
    List<VarkaVectorIR> fail = roots(DivKind.REM, Overflow.FAIL);
    assertNotEquals(VarkaVectorIR.canonical(rem.get(0)), VarkaVectorIR.canonical(rem.get(1)));
    assertNotEquals(VarkaVectorIR.canonical(rem.get(0)), VarkaVectorIR.canonical(pmod.get(0)));
    assertNotEquals(VarkaVectorIR.canonical(rem.get(0)), VarkaVectorIR.canonical(fail.get(0)));
    var low = (PairRemainder) rem.get(0);
    assertEquals(rem.get(1), low.sibling());
    assertEquals(low, ((PairRemainder) rem.get(1)).low());
    assertThrows(IllegalArgumentException.class, () -> new PairRemainder(DivKind.REM,
        Overflow.NULL, new ColumnRef(0), hi(0), lo(1), hi(1), Word.LOW));
    assertThrows(IllegalArgumentException.class, () -> new PairRemainder(DivKind.REM,
        Overflow.NULL, lo(0), hi(0), lo(1), new ColumnRef(1, LaneType.DOUBLE), Word.HIGH));
    assertThrows(IllegalArgumentException.class, () -> new PairRemainder(DivKind.QUOT,
        Overflow.NULL, lo(0), hi(0), lo(1), hi(1), Word.LOW));
  }
}
