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

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.stream.IntStream;

import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAllocationSampler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneTable;

/**
 * What it costs to order the rows of a batch: experiment 1 of {@code
 * sql/varka/plans/m10/SPIKE_ROW_ORDER.md}, which has the question, the reason for each algorithm
 * and a prediction for each arm.
 *
 * <p>A section is a key, an order its rows arrive in and a number of rows a batch. Its arms read
 * the key column and write the positions of the rows in key order: a radix sort of key and
 * position, {@code Arrays.sort} as the control, and a split into buckets of the key's range with
 * no order inside one. Two arms only ask whether the batch is in order already. The sections after
 * those move 1, 4 and 16 other columns by the positions, and put a result column back.
 *
 * <p>Nothing sorts its own answer: the keys are packed anew each time. The pass that packs them
 * into longs is an arm of its own. Every arm is checked, cold and once it is compiled, against
 * positions that an object sort of the JDK gives. The loops allocate nothing, and the tables have a
 * column that shows it: only the control may. A drive goes over {@link #batches} batches of rows
 * of their own, so that the CPU does not learn the branches of one. The reading is the median of a
 * sweep of stack depths, as {@link VarkaStackSweepBenchmark} explains.
 *
 * <p>A dry run ({@code -Dvarka.bench.dryRun=true}) sweeps four depths, once. The workflow cannot
 * dispatch one, since it writes a results file: {@code VarkaRowOrderBenchmarkSuite} makes the
 * checks in every build. A timed run needs {@link VarkaStackSweepBenchmark#EXCLUDE_FLAG}:
 * <pre>
 *   EXCLUDE="-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaRowOrderBenchmark -f extra-java-options="$EXCLUDE"
 * </pre>
 * and again with {@code -XX:MaxVectorSize=16} added, and with {@code -f runner=ubuntu-24.04-arm}.
 */
public class VarkaRowOrderBenchmark extends VarkaBenchmarkBase {

  /** The low bits of a packed key, which hold the row's position. */
  private static final int POSITION_BITS = 14;
  static final int MAX_ROWS = 1 << POSITION_BITS;

  /** The bits a key may take above its position in a long that stays positive. */
  private static final int KEY_BITS = Long.SIZE - 1 - POSITION_BITS;

  /** The bits of a pass of the radix sort, and of the split into buckets. */
  private static final int DIGIT_BITS = 8;
  private static final int DIGITS = 1 << DIGIT_BITS;

  /** The rows of the table that the batches in order are cut from, experiment 2's. */
  private static final int TABLE_ROWS = 2_000_000;

  private static final int[] BATCH_ROWS = {4_096, 10_000};
  private static final int[] COLUMNS = {1, 4, 16};

  private static final int WARM_CALLS = 3_000;
  private static final int ALLOCATION_PASSES = 8;

  private static final VectorSpecies<Long> S = LongVector.SPECIES_PREFERRED;
  private static final VectorSpecies<Integer> I = IntVector.SPECIES_PREFERRED;

  /** Where every drive leaves its checksum, so that no loop is dead code. */
  private static long sink;

  /** The batches of a drive, whose rows are 65,536 or 80,000. */
  private static int batches(int rows) {
    return rows <= 4_096 ? 16 : 8;
  }

  // ---------------------------------------------------------------------------------------
  // The data
  // ---------------------------------------------------------------------------------------

  /** A key column: its values start at {@code least} and span {@code span}. */
  enum Keys {
    INT("INT, 100,000 values", 0L, 100_000L),
    BIGINT("BIGINT, ten years of microseconds", 1_577_836_800_000_000L, 315_619_200_000_000L);

    private final String label;
    private final long least;
    private final long span;

    Keys(String label, long least, long span) {
      this.label = label;
      this.least = least;
      this.span = span;
    }

    /** The key of row {@code row} of the table in order. */
    private long inOrder(long row, SplittableRandom random) {
      long step = span / TABLE_ROWS;
      return least + (step == 0 ? row / (TABLE_ROWS / span) : row * step + random.nextLong(step));
    }

    /** Batch {@code b} of {@code n} rows. */
    long[] batch(Order order, int b, int n, SplittableRandom random) {
      long[] keys = new long[n];
      for (int i = 0; i < n; i++) {
        keys[i] = order == Order.NONE
            ? least + random.nextLong(span) : inOrder((long) b * n + i, random);
      }
      if (order == Order.NEARLY) {
        for (int i = 0; i < n; i++) {
          if (random.nextInt(100) == 0) {
            int later = Math.min(n - 1, i + 1 + random.nextInt(100));
            long key = keys[i];
            keys[i] = keys[later];
            keys[later] = key;
          }
        }
      }
      return keys;
    }
  }

  /** The order that the rows of a batch arrive in. */
  enum Order {
    NONE("in no order"),
    NEARLY("nearly in order"),
    IN_ORDER("in order");

    private final String label;

    Order(String label) {
      this.label = label;
    }
  }

  /**
   * The rows of {@code keys} in the order of {@code keys >>> shift}, rows of one key as they came:
   * what every arm is checked against. The keys are not negative.
   */
  private static int[] reference(long[] keys, int shift) {
    return IntStream.range(0, keys.length).boxed()
        .sorted(Comparator.comparingLong(i -> keys[i] >>> shift))
        .mapToInt(Integer::intValue).toArray();
  }

  // ---------------------------------------------------------------------------------------
  // The loops
  // ---------------------------------------------------------------------------------------

  /** The buffers of the loops that order, made once for all batches of a section. */
  private static final class Scratch {
    private final long[] packed;
    private final long[] other;
    private final int[] narrow;
    private final int[] counts = new int[DIGITS];
    private final int[] positions;

    Scratch(int n) {
      packed = new long[n];
      other = new long[n];
      narrow = new int[n];
      positions = new int[n];
    }
  }

  /** The bits of the range of a batch's keys; fails where a key and its position fill no long. */
  private static int bits(long least, long greatest) {
    int bits = Long.SIZE - Long.numberOfLeadingZeros(greatest - least);
    if (bits > KEY_BITS) {
      throw requirementFailed("the keys of a batch span more bits than fit beside a position");
    }
    return bits;
  }

  private static int pack(long[] keys, long[] packed) {
    long least = Long.MAX_VALUE;
    long greatest = Long.MIN_VALUE;
    for (long key : keys) {
      least = Math.min(least, key);
      greatest = Math.max(greatest, key);
    }
    for (int i = 0; i < keys.length; i++) {
      packed[i] = ((keys[i] - least) << POSITION_BITS) | i;
    }
    return bits(least, greatest);
  }

  private static int pack(int[] keys, long[] packed) {
    int least = Integer.MAX_VALUE;
    int greatest = Integer.MIN_VALUE;
    for (int key : keys) {
      least = Math.min(least, key);
      greatest = Math.max(greatest, key);
    }
    for (int i = 0; i < keys.length; i++) {
      packed[i] = (((long) keys[i] - least) << POSITION_BITS) | i;
    }
    return bits(least, greatest);
  }

  /** As {@link #pack(int[], long[])} into ints, for keys that span at most 17 bits. */
  private static void packNarrow(int[] keys, int[] packed) {
    int least = Integer.MAX_VALUE;
    int greatest = Integer.MIN_VALUE;
    for (int key : keys) {
      least = Math.min(least, key);
      greatest = Math.max(greatest, key);
    }
    if (bits(least, greatest) > Integer.SIZE - 1 - POSITION_BITS) {
      throw requirementFailed("a key and its position do not fit in an int");
    }
    for (int i = 0; i < keys.length; i++) {
      packed[i] = ((keys[i] - least) << POSITION_BITS) | i;
    }
  }

  /** Turns the counts of a pass into the place where each digit's first row goes. */
  private static void starts(int[] counts) {
    int sum = 0;
    for (int d = 0; d < DIGITS; d++) {
      int count = counts[d];
      counts[d] = sum;
      sum += count;
    }
  }

  /** Sorts {@code packed} by {@code bits} bits of key, and gives the buffer the answer is in. */
  private static long[] radixSort(long[] packed, long[] other, int[] counts, int bits) {
    long[] from = packed;
    long[] to = other;
    for (int shift = POSITION_BITS; shift < POSITION_BITS + bits; shift += DIGIT_BITS) {
      Arrays.fill(counts, 0);
      for (long row : from) {
        counts[(int) (row >>> shift) & (DIGITS - 1)]++;
      }
      if (counts[(int) (from[0] >>> shift) & (DIGITS - 1)] == from.length) {
        continue;
      }
      starts(counts);
      for (long row : from) {
        to[counts[(int) (row >>> shift) & (DIGITS - 1)]++] = row;
      }
      long[] sorted = to;
      to = from;
      from = sorted;
    }
    return from;
  }

  private static void positions(long[] sorted, int[] positions) {
    for (int i = 0; i < positions.length; i++) {
      positions[i] = (int) sorted[i] & (MAX_ROWS - 1);
    }
  }

  private static void positions(int[] sorted, int[] positions) {
    for (int i = 0; i < positions.length; i++) {
      positions[i] = sorted[i] & (MAX_ROWS - 1);
    }
  }

  /** How far to shift a key less the least one, so that its bucket is one of 256. */
  private static int bucketShift(int bits) {
    return Math.max(0, bits - DIGIT_BITS);
  }

  private static void split(long[] keys, int[] counts, int[] positions) {
    long least = Long.MAX_VALUE;
    long greatest = Long.MIN_VALUE;
    for (long key : keys) {
      least = Math.min(least, key);
      greatest = Math.max(greatest, key);
    }
    int shift = bucketShift(bits(least, greatest));
    Arrays.fill(counts, 0);
    for (long key : keys) {
      counts[(int) ((key - least) >>> shift)]++;
    }
    starts(counts);
    for (int i = 0; i < keys.length; i++) {
      positions[counts[(int) ((keys[i] - least) >>> shift)]++] = i;
    }
  }

  private static void split(int[] keys, int[] counts, int[] positions) {
    int least = Integer.MAX_VALUE;
    int greatest = Integer.MIN_VALUE;
    for (int key : keys) {
      least = Math.min(least, key);
      greatest = Math.max(greatest, key);
    }
    int shift = bucketShift(bits(least, greatest));
    Arrays.fill(counts, 0);
    for (int key : keys) {
      counts[(key - least) >>> shift]++;
    }
    starts(counts);
    for (int i = 0; i < keys.length; i++) {
      positions[counts[(keys[i] - least) >>> shift]++] = i;
    }
  }

  static boolean inOrderByRow(long[] keys) {
    for (int i = 1; i < keys.length; i++) {
      if (keys[i - 1] > keys[i]) {
        return false;
      }
    }
    return true;
  }

  static boolean inOrderByRow(int[] keys) {
    for (int i = 1; i < keys.length; i++) {
      if (keys[i - 1] > keys[i]) {
        return false;
      }
    }
    return true;
  }

  static boolean inOrderByVector(long[] keys) {
    int i = 1;
    for (; i + S.length() <= keys.length; i += S.length()) {
      LongVector before = LongVector.fromArray(S, keys, i - 1);
      if (before.compare(VectorOperators.GT, LongVector.fromArray(S, keys, i)).anyTrue()) {
        return false;
      }
    }
    for (; i < keys.length; i++) {
      if (keys[i - 1] > keys[i]) {
        return false;
      }
    }
    return true;
  }

  static boolean inOrderByVector(int[] keys) {
    int i = 1;
    for (; i + I.length() <= keys.length; i += I.length()) {
      IntVector before = IntVector.fromArray(I, keys, i - 1);
      if (before.compare(VectorOperators.GT, IntVector.fromArray(I, keys, i)).anyTrue()) {
        return false;
      }
    }
    for (; i < keys.length; i++) {
      if (keys[i - 1] > keys[i]) {
        return false;
      }
    }
    return true;
  }

  /** Writes rows {@code from} on of {@code column} to {@code to}, in the order of the positions. */
  private static void move(long[] column, int from, int[] positions, long[] to) {
    for (int i = 0; i < to.length; i++) {
      to[i] = column[from + positions[i]];
    }
  }

  /** As {@link #move}; {@code positions} has a vector of ints past the batch. */
  private static void moveByGathers(long[] column, int from, int[] positions, long[] to) {
    int i = 0;
    for (; i + S.length() <= to.length; i += S.length()) {
      LongVector.fromArray(S, column, from, positions, i).intoArray(to, i);
    }
    for (; i < to.length; i++) {
      to[i] = column[from + positions[i]];
    }
  }

  private static void putBack(long[] ordered, int[] positions, long[] to) {
    for (int i = 0; i < to.length; i++) {
      to[positions[i]] = ordered[i];
    }
  }

  // ---------------------------------------------------------------------------------------
  // The arms
  // ---------------------------------------------------------------------------------------

  /** What an arm does to batch {@code b}; the answer goes into the drive's checksum. */
  private interface Step {
    long run(int b);
  }

  /** Fails unless a step's answer for batch {@code b}, and what it wrote, are right. */
  private interface Check {
    void check(int b, long answer);
  }

  /** One row of a section's table: {@code untimed} says why it is not timed here, or is null. */
  record Arm(String name, int batches, int rows, Step step, Check check, String untimed)
      implements Runnable {

    @Override
    public void run() {
      long sum = 0;
      for (int b = 0; b < batches; b++) {
        sum = sum * 31 + step.run(b);
      }
      sink += sum;
    }

    void verify() {
      for (int b = 0; b < batches; b++) {
        check.check(b, step.run(b));
      }
    }

    /** The fewest bytes one drive allocates on this thread. */
    long allocated() {
      long least = Long.MAX_VALUE;
      for (int pass = 0; pass < ALLOCATION_PASSES; pass++) {
        long before = VarkaAllocationSampler.allocatedBytes();
        run();
        least = Math.min(least, VarkaAllocationSampler.allocatedBytes() - before);
      }
      return least;
    }
  }

  /** An order-sensitive sum of two of the positions, which keeps the loops that wrote them. */
  private static long ends(int[] positions) {
    return positions[positions.length >> 1] * 31L + positions[positions.length - 1];
  }

  /** Fails unless {@code got} is {@code want}, then wipes it, so the next arm has to write it. */
  private static void same(String what, int[] want, int[] got) {
    int row = Arrays.mismatch(want, got);
    require(row < 0, what + ": the positions are wrong from row " + row);
    Arrays.fill(got, -1);
  }

  /** The arms that order {@code batches} batches of {@code n} keys, or ask if they are in order. */
  static List<Arm> ordering(Keys keys, Order order, int n, int batches) {
    require(n > 0 && n <= MAX_ROWS, "a batch has 1 to " + MAX_ROWS + " rows, not " + n);
    var random = new SplittableRandom(0x178L);
    long[][] wide = new long[batches][];
    int[][] narrow = new int[batches][];
    int[][] sorted = new int[batches][];
    int[][] bucketed = new int[batches][];
    boolean[] inOrder = new boolean[batches];
    for (int b = 0; b < batches; b++) {
      long[] batch = keys.batch(order, b, n, random);
      long least = Arrays.stream(batch).min().getAsLong();
      long[] offsets = Arrays.stream(batch).map(key -> key - least).toArray();
      wide[b] = batch;
      narrow[b] = keys == Keys.INT ? Arrays.stream(batch).mapToInt(Math::toIntExact).toArray()
          : null;
      sorted[b] = reference(offsets, 0);
      bucketed[b] = reference(offsets,
          bucketShift(bits(0, Arrays.stream(offsets).max().getAsLong())));
      inOrder[b] = Arrays.equals(sorted[b], IntStream.range(0, n).toArray());
    }
    boolean ints = keys == Keys.INT;
    var s = new Scratch(n);
    Step pack = b -> ints ? pack(narrow[b], s.packed) : pack(wide[b], s.packed);
    Check asked = (b, answer) ->
        require(answer == (inOrder[b] ? 1 : 0), "the wrong answer for batch " + b);
    Check full = (b, _) -> same("batch " + b, sorted[b], s.positions);
    boolean noMask = VarkaKernelPlan.twoLaneMasksFallBack(VarkaHostIsa.host());

    var arms = new ArrayList<Arm>();
    arms.add(new Arm("in order? a row at a time", batches, n,
        b -> (ints ? inOrderByRow(narrow[b]) : inOrderByRow(wide[b])) ? 1 : 0, asked, null));
    arms.add(new Arm("in order? a vector at a time", batches, n,
        b -> (ints ? inOrderByVector(narrow[b]) : inOrderByVector(wide[b])) ? 1 : 0,
        asked, noMask && !ints ? "C2 compiles no mask of two longs" : null));
    arms.add(new Arm("pack the key and the row", batches, n,
        b -> pack.run(b) + s.packed[n >> 1],
        (b, _) -> {
          for (int i = 0; i < n; i++) {
            long key = wide[b][i] - wide[b][sorted[b][0]];
            if (s.packed[i] != key * MAX_ROWS + i) {
              throw requirementFailed("row " + i + " of batch " + b + " is packed wrong");
            }
          }
        }, null));
    arms.add(new Arm("radix sort", batches, n, b -> {
      int bits = (int) pack.run(b);
      positions(radixSort(s.packed, s.other, s.counts, bits), s.positions);
      return ends(s.positions);
    }, full, null));
    arms.add(new Arm("Arrays.sort of longs", batches, n, b -> {
      pack.run(b);
      Arrays.sort(s.packed);
      positions(s.packed, s.positions);
      return ends(s.positions);
    }, full, null));
    if (ints) {
      arms.add(new Arm("Arrays.sort of ints", batches, n, b -> {
        packNarrow(narrow[b], s.narrow);
        Arrays.sort(s.narrow);
        positions(s.narrow, s.positions);
        return ends(s.positions);
      }, full, null));
    }
    arms.add(new Arm("split into 256 buckets", batches, n, b -> {
      if (ints) {
        split(narrow[b], s.counts, s.positions);
      } else {
        split(wide[b], s.counts, s.positions);
      }
      return ends(s.positions);
    }, (b, _) -> same("batch " + b, bucketed[b], s.positions), null));
    return arms;
  }

  /** The arms that move columns by the positions of the {@code BIGINT} key, and put one back. */
  static List<Arm> moving(Order order, int n, int batches) {
    require(n > 0 && n <= MAX_ROWS, "a batch has 1 to " + MAX_ROWS + " rows, not " + n);
    var random = new SplittableRandom(0x178L);
    int most = COLUMNS[COLUMNS.length - 1];
    long[][] columns = new long[most][];
    for (int c = 0; c < most; c++) {
      columns[c] = random.longs((long) batches * n).toArray();
    }
    int[][] positions = new int[batches][];
    long[][] moved = new long[batches][n];
    for (int b = 0; b < batches; b++) {
      positions[b] = Arrays.copyOf(
          reference(Keys.BIGINT.batch(order, b, n, random), 0), n + I.length());
      for (int i = 0; i < n; i++) {
        moved[b][i] = columns[0][b * n + positions[b][i]];
      }
    }
    long[][] to = new long[most][n];
    var arms = new ArrayList<Arm>();
    for (int count : COLUMNS) {
      arms.add(new Arm("move " + count + (count == 1 ? " column" : " columns"), batches, n, b -> {
        long sum = 0;
        for (int c = 0; c < count; c++) {
          move(columns[c], b * n, positions[b], to[c]);
          sum += to[c][n >> 1];
        }
        return sum;
      }, (b, _) -> movedRight(columns, count, b * n, positions[b], to), null));
    }
    boolean noGather = VarkaZoneTable.gatherFallsBack(VarkaHostIsa.host());
    arms.add(new Arm("move 4 columns by gathers", batches, n, b -> {
      long sum = 0;
      for (int c = 0; c < 4; c++) {
        moveByGathers(columns[c], b * n, positions[b], to[c]);
        sum += to[c][n >> 1];
      }
      return sum;
    }, (b, _) -> movedRight(columns, 4, b * n, positions[b], to),
        noGather ? "C2 compiles no gather of longs" : null));
    arms.add(new Arm("put 1 column back", batches, n, b -> {
      putBack(moved[b], positions[b], to[0]);
      return to[0][n >> 1];
    }, (b, _) -> {
      require(Arrays.equals(to[0], 0, n, columns[0], b * n, (b + 1) * n),
          "batch " + b + " is not put back as it was");
      Arrays.fill(to[0], 0);
    }, null));
    return arms;
  }

  private static void movedRight(
      long[][] columns, int count, int from, int[] positions, long[][] to) {
    for (int c = 0; c < count; c++) {
      for (int i = 0; i < to[c].length; i++) {
        if (to[c][i] != columns[c][from + positions[i]]) {
          throw requirementFailed("row " + i + " of column " + c + " is moved wrong");
        }
      }
      Arrays.fill(to[c], 0);
    }
  }

  // ---------------------------------------------------------------------------------------
  // The run
  // ---------------------------------------------------------------------------------------

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    String exclude = VarkaStackSweepBenchmark.EXCLUDE_FLAG;
    require(dryRun() || ManagementFactory.getRuntimeMXBean().getInputArguments().contains(exclude),
        "a timed run needs " + exclude + " on the JVM, or the depths move as the helpers compile");
    for (int n : BATCH_ROWS) {
      for (Keys keys : Keys.values()) {
        for (Order order : Order.values()) {
          section("order a batch by " + keys.label + ", " + order.label + ", " + n + " rows",
              () -> measure(ordering(keys, order, n, batches(n))));
        }
      }
      for (Order order : Order.values()) {
        section("move other columns, " + order.label + ", " + n + " rows",
            () -> measure(moving(order, n, batches(n))));
      }
    }
    note("checksum " + sink);
  }

  /** Checks every arm, then warms and sweeps those that are timed on this host. */
  private void measure(List<Arm> all) {
    int depths = dryRun() ? 4 : VarkaStackSweepBenchmark.DEPTHS;
    int passes = dryRun() ? 1 : VarkaStackSweepBenchmark.PASSES;
    int rows = all.getFirst().batches * all.getFirst().rows;
    note(S.vectorBitSize() + "-bit vectors, " + rows + " rows a drive, " + depths
        + " depths of each helper, " + passes + " passes");
    all.forEach(Arm::verify);
    var arms = new ArrayList<Arm>();
    for (Arm arm : all) {
      if (arm.untimed == null) {
        arms.add(arm);
      } else {
        note(arm.name + " is not timed: " + arm.untimed);
      }
    }
    VarkaStackSweepBenchmark.warmTimingPath(List.copyOf(arms), dryRun() ? 50 : WARM_CALLS);
    VarkaStackSweepBenchmark.sleepQuietly(dryRun() ? 0 : 2_000);
    note("| arm | median ns/row | least | greatest | slow depths | bytes allocated |");
    for (Arm arm : arms) {
      // Compiled code answers now.
      arm.verify();
      long bytes = arm.allocated();
      double[] timings = VarkaStackSweepBenchmark.sweep(arm, depths, passes);
      // The sweep divides by the rows of its own classes' drives.
      for (int i = 0; i < timings.length; i++) {
        timings[i] *= (double) VarkaHyperbolicPortBenchmark.BUFFER_ROWS / rows;
      }
      var r = VarkaStackSweepBenchmark.read(depths, timings);
      note(String.format(Locale.ROOT, "| %s | %.4f | %.4f | %.4f | %d | %d |", arm.name,
          r.median(), r.least(), r.greatest(), r.slow().size(), bytes));
    }
  }
}
