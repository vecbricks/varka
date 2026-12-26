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

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorSpecies;

import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.VarkaBenchmarkBase;

/**
 * What a row costs {@link LongRangeOps#leastAndGreatest}, the pass for the least and greatest
 * live value of a long column, alone: no kernel calls it in this benchmark. Three tables over one
 * batch of instants of 2025 in no order, in native memory:
 * <ul>
 *   <li>no nulls: a scalar loop (the control), the pass as called by default, and each
 *       {@link LongRangeOps.Dense} form by name;
 *   <li>one row in ten null: a scalar loop (the control) and each {@link LongRangeOps.Nulls}
 *       form by name;
 *   <li>one row in a thousand null: the same arms, on a column where nearly every 64-row word of
 *       the bitmap has all its rows live.
 * </ul>
 * Before a table is timed, every arm's answer is checked against its control's. A dry run,
 * {@code -Dvarka.bench.dryRun=true}, checks and times nothing.
 *
 * <pre>
 *   build/sbt "catalyst/Test/runMain \
 *     org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLongRangeBenchmark"
 * </pre>
 *
 * <p>The committed runner files are dispatched on a pull request, at the runner's width and then
 * at 128 bits with {@code -f extra-java-options="-XX:MaxVectorSize=16"} added:
 *
 * <pre>
 *   gh workflow run benchmark.yml --repo vecbricks/varka --ref master -f pr=N \
 *     -f class=VarkaLongRangeBenchmark -f jdk=25 -f scala=2.13 -f num-splits=1 \
 *     -f create-commit=false -f expected-cpu="AMD EPYC 7763"
 * </pre>
 */
public class VarkaLongRangeBenchmark extends VarkaBenchmarkBase {

  private static final VectorSpecies<Long> SPECIES = LongVector.SPECIES_PREFERRED;
  private static final int LANES = SPECIES.length();
  private static final ByteOrder ORDER = ByteOrder.LITTLE_ENDIAN;
  private static final ValueLayout.OfLong WORD =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ORDER);

  /** Rows a call covers, and calls an iteration makes. */
  private static final int ROWS = 4096;
  private static final int CALLS = 32768;

  /** One arm's call: writes the range to {@code out} and says whether any row is live. */
  @FunctionalInterface
  private interface Pass {
    boolean run(long[] out);
  }

  private record Arm(String label, Pass pass) { }

  private long sink;
  private volatile long blackhole;

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    section("the least and greatest live value of a long column", () -> {
      try (Arena arena = Arena.ofConfined()) {
        MemorySegment data = arena.allocate(ROWS * 8L, 64);
        MemorySegment validity = arena.allocate((ROWS + 7) / 8L, 64);
        MemorySegment sparse = arena.allocate((ROWS + 7) / 8L, 64);
        var random = new Random(42);
        fill(data, random);
        int nulls = fillValidity(validity, random, 10);
        int sparseNulls = fillValidity(sparse, random, 1000);
        long src = data.address();
        note("lanes of 64 bits: " + LANES + "; default forms: " + LongRangeOps.DEFAULT_DENSE
            + " with no nulls, " + LongRangeOps.DEFAULT_NULLS + " with nulls");
        table("no nulls, " + ROWS + " rows a call", List.of(
            new Arm("a scalar loop (the control)", out -> scalar(data, out)),
            new Arm("LongRangeOps.leastAndGreatest",
                out -> LongRangeOps.leastAndGreatest(src, 0L, 0, ROWS, out)),
            dense("the scalar form", src, LongRangeOps.Dense.SCALAR),
            dense("one pair of accumulators", src, LongRangeOps.Dense.ONE_PAIR),
            dense("two pairs of accumulators", src, LongRangeOps.Dense.TWO_PAIRS)));
        nullTable("one row in ten null", data, validity, nulls);
        nullTable("one row in a thousand null", data, sparse, sparseNulls);
      }
    });
  }

  private static Arm dense(String label, long src, LongRangeOps.Dense form) {
    return new Arm(label, out -> LongRangeOps.leastAndGreatest(
        src, 0L, 0, ROWS, out, form, LongRangeOps.DEFAULT_NULLS));
  }

  private void nullTable(String title, MemorySegment data, MemorySegment validity, int nulls) {
    long src = data.address();
    long bits = validity.address();
    var arms = new ArrayList<Arm>();
    arms.add(new Arm("a scalar loop (the control)", out -> scalarNulls(data, validity, out)));
    for (LongRangeOps.Nulls form : LongRangeOps.Nulls.values()) {
      arms.add(new Arm(label(form), out -> LongRangeOps.leastAndGreatest(
          src, bits, nulls, ROWS, out, LongRangeOps.DEFAULT_DENSE, form)));
    }
    table(title + ", " + ROWS + " rows a call", arms);
  }

  private static String label(LongRangeOps.Nulls form) {
    return switch (form) {
      case SCALAR -> "the scalar form";
      case MASK -> "nulls skipped with a mask";
      case NO_MASK -> "nulls skipped with no mask";
      case TWO_PAIRS -> "two pairs of accumulators, no mask";
      case WORDS -> "a validity word for each 64 rows";
    };
  }

  /** Instants of 2025 in no order. */
  private static void fill(MemorySegment data, Random random) {
    long from = micros(2025);
    long until = micros(2026);
    for (int i = 0; i < ROWS; i++) {
      data.set(WORD, i * 8L, from + (long) (random.nextDouble() * (until - from)));
    }
  }

  /** Marks one row in {@code oneIn} null, at random; returns the null count. */
  private static int fillValidity(MemorySegment validity, Random random, int oneIn) {
    int nulls = 0;
    for (int i = 0; i < ROWS; i++) {
      if (random.nextInt(oneIn) == 0) {
        nulls++;
      } else {
        long at = i / 8;
        int old = validity.get(ValueLayout.JAVA_BYTE, at);
        validity.set(ValueLayout.JAVA_BYTE, at, (byte) (old | (1 << (i % 8))));
      }
    }
    return nulls;
  }

  /** The first instant of {@code year}, in microseconds since the epoch. */
  private static long micros(int year) {
    return LocalDate.of(year, 1, 1).toEpochDay() * 86_400_000_000L;
  }

  /** Checks every arm against the first, times them, and notes what a call of each allocates. */
  private void table(String title, List<Arm> arms) {
    long[] expected = new long[2];
    boolean any = arms.get(0).pass().run(expected);
    for (Arm arm : arms) {
      long[] out = new long[2];
      boolean got = arm.pass().run(out);
      require(got == any && out[0] == expected[0] && out[1] == expected[1],
          title + ", " + arm.label() + ": (" + got + ", " + out[0] + ", " + out[1]
              + "), the scalar loop's (" + any + ", " + expected[0] + ", " + expected[1] + ")");
    }
    note("checked: every arm's range equals the scalar loop's, " + title);
    VarkaBenchmark benchmark = benchmark(title, (long) ROWS * CALLS).timed().build();
    for (Arm arm : arms) {
      benchmark.addCase(arm.label(), iteration -> {
        long[] out = new long[2];
        long folded = 0L;
        for (int c = 0; c < CALLS; c++) {
          arm.pass().run(out);
          folded ^= out[0] ^ out[1];
        }
        sink ^= folded;
      });
    }
    runCases(benchmark);
    blackhole = sink;
    if (!dryRun() && VarkaAllocationSampler.supported()) {
      for (Arm arm : arms) {
        note("bytes allocated by one call, " + title + ", " + arm.label() + ": "
            + leastAllocated(arm.pass()));
      }
    }
  }

  /** The least bytes this thread allocated across one of eight calls. */
  private long leastAllocated(Pass pass) {
    long[] out = new long[2];
    long least = Long.MAX_VALUE;
    for (int s = 0; s < 8; s++) {
      long before = VarkaAllocationSampler.allocatedBytes();
      pass.run(out);
      long bytes = VarkaAllocationSampler.allocatedBytes() - before;
      least = Math.min(least, bytes);
    }
    blackhole = out[0] ^ out[1];
    return least;
  }

  // ---------------------------------------------------------------------------------------
  // The controls
  // ---------------------------------------------------------------------------------------

  private static boolean scalar(MemorySegment data, long[] out) {
    long least = Long.MAX_VALUE;
    long greatest = Long.MIN_VALUE;
    for (int i = 0; i < ROWS; i++) {
      long v = data.get(WORD, i * 8L);
      least = Math.min(least, v);
      greatest = Math.max(greatest, v);
    }
    out[0] = least;
    out[1] = greatest;
    return least <= greatest;
  }

  private static boolean scalarNulls(MemorySegment data, MemorySegment validity, long[] out) {
    long least = Long.MAX_VALUE;
    long greatest = Long.MIN_VALUE;
    for (int i = 0; i < ROWS; i++) {
      int bits = validity.get(ValueLayout.JAVA_BYTE, i >>> 3);
      if (((bits >>> (i & 7)) & 1) != 0) {
        long v = data.get(WORD, i * 8L);
        least = Math.min(least, v);
        greatest = Math.max(greatest, v);
      }
    }
    out[0] = least;
    out[1] = greatest;
    return least <= greatest;
  }
}
