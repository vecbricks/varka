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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import java.util.function.IntToLongFunction;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneChanges.Rule;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneIndex;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;

/**
 * The table of local times ({@link VarkaZoneTable#packLocal}) and the two {@link VarkaZoneData}s
 * that write one, against {@code java.time}, over every zone of the running JVM and the made-up
 * rules of {@link VarkaChronoZoneFixtures}. It is held by the scalar lookups that define what a
 * kernel answers, and the kernels that read a table are then held to those. Every zone asked by its
 * id keeps its table, about 60 MB in all, so the suite runs in a JVM of its own.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaZoneLocalTableSuite {

  private static final long MICROS = 1_000_000L;
  private static final long HOUR = 3600 * MICROS;
  private static final long ORIGIN = VarkaZoneTable.ORIGIN;
  private static final long LIMIT = VarkaZoneTable.LIMIT;
  private static final int LONGS = VarkaZoneTable.LONGS;

  /** A bucket's width, written out apart from the code under test. */
  private static final long WIDTH = 549_755_813_888L;

  /** The first local time of a bucket far from both ends of the table. */
  private static final long EDGE = ORIGIN + 1000 * WIDTH;

  /** What the table at the front of {@code table} answers for one local time. */
  private static long lookup(Rule rule, long[] table, long local, long kept) {
    return switch (rule) {
      case EARLIER -> VarkaZoneTable.toInstant(Resolve.EARLIER, table, 0, local);
      case GAP_END -> VarkaZoneTable.toInstant(Resolve.GAP_END, table, 0, local);
      case KEPT -> VarkaZoneTable.toInstantKept(table, 0, local, kept);
    };
  }

  private static long bucket(long local) {
    return Math.floorDiv(local - ORIGIN, WIDTH);
  }

  private static long[] packed(long[] at, int... offsets) {
    long[] table = new long[LONGS];
    assertTrue(VarkaZoneTable.packLocal(at, offsets, table, 0));
    return table;
  }

  /** Asserts what bucket {@code bucket} of {@code table} holds, the offsets in seconds. */
  private static void assertBucket(long[] table, long bucket, long end, int before, int after) {
    int i = 2 * (int) bucket;
    assertEquals(end, table[i], "the end in bucket " + bucket);
    assertEquals(before * MICROS, VarkaZoneTable.offsetMicros(table[i + 1], false));
    assertEquals(after * MICROS, VarkaZoneTable.offsetMicros(table[i + 1], true));
  }

  /** The changes of a zone near the years of a table, and the local times of each. */
  private record Windows(long[] start, long[] end, int[] offsets) {

    static Windows of(VarkaChronoZoneChanges data) {
      // Three days more than any local time is from its instant.
      long[] at = data.changesAt(ORIGIN - 96 * HOUR, LIMIT + 96 * HOUR);
      int[] offsets = data.changeOffsets(ORIGIN - 96 * HOUR, LIMIT + 96 * HOUR);
      long[] start = new long[at.length];
      long[] end = new long[at.length];
      for (int i = 0; i < at.length; i++) {
        start[i] = at[i] + Math.min(offsets[i], offsets[i + 1]) * MICROS;
        end[i] = at[i] + Math.max(offsets[i], offsets[i + 1]) * MICROS;
      }
      return new Windows(start, end, offsets);
    }

    boolean inTable(int i) {
      return end[i] > ORIGIN && start[i] < LIMIT;
    }

    long firstBucket(int i) {
      return bucket(Math.max(start[i], ORIGIN));
    }

    long lastBucket(int i) {
      return bucket(Math.max(end[i] - 1, start[i]));
    }

    /** Whether some bucket meets two windows. They are in order, so two neighbours. */
    boolean shareABucket() {
      for (int i = 1; i < start.length; i++) {
        if (inTable(i - 1) && inTable(i) && firstBucket(i) <= lastBucket(i - 1)) {
          return true;
        }
      }
      return false;
    }
  }

  @Test
  @DisplayName("a zone has a table of local times where no bucket meets two windows, and by each "
      + "rule it answers as java.time does around every window, at both ends of every bucket and "
      + "at random")
  void everyZone() {
    var gaps = new AtomicInteger();
    var overlaps = new AtomicInteger();
    var without = new AtomicInteger();
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      var data = VarkaChronoZoneChanges.build(set.rules());
      var windows = Windows.of(data);
      long[] table = new long[LONGS];
      boolean has = new VarkaChronoZone(set.id(), data).toInstantTable(table, 0);
      if (has == windows.shareABucket()) {
        wrong.add("has a table is " + has);
      }
      if (!has) {
        without.incrementAndGet();
        return;
      }
      for (int i = 0; i < windows.start().length; i++) {
        long start = windows.start()[i];
        long end = windows.end()[i];
        long before = windows.offsets()[i] * MICROS;
        long after = windows.offsets()[i + 1] * MICROS;
        long[] locals = LongStream.of(start - MICROS, start - 1, start, start + 1,
            start + (end - start) / 2, end - 1, end, end + 1, end + MICROS,
            // Both sides of the first edge of a bucket after the start, which may be inside.
            ORIGIN + (bucket(start) + 1) * WIDTH - 1, ORIGIN + (bucket(start) + 1) * WIDTH)
            .toArray();
        // The two offsets, one that is neither, and two values that are no offset of java.time.
        long other = before + (before > 16 * HOUR ? -HOUR : HOUR);
        if (other == after) {
          other += before > 16 * HOUR ? -HOUR : HOUR;
        }
        compare(set, table, locals, new long[] {before, after, other, after + 1, 19 * HOUR},
            wrong);
        if (windows.inTable(i) && windows.firstBucket(i) < windows.lastBucket(i)) {
          (after > before ? gaps : overlaps).incrementAndGet();
        }
      }
      var random = new SplittableRandom(VarkaChronoZoneFixtures.seed() + set.index());
      long[] locals = LongStream.concat(
          LongStream.iterate(ORIGIN, x -> x < LIMIT, x -> x + WIDTH)
              .flatMap(x -> LongStream.of(x, x + WIDTH - 1)),
          LongStream.concat(LongStream.of(LIMIT - 1), random.longs(500, ORIGIN, LIMIT))).toArray();
      compare(set, table, locals, new long[] {windows.offsets()[0] * MICROS}, wrong);
    });
    System.out.println("windows across an edge of a bucket: " + gaps + " gaps and " + overlaps
        + " overlaps; sets of rules with no table of local times: " + without);
    assertTrue(gaps.get() > 0 && overlaps.get() > 0, "no window was across an edge of a bucket");
    assertTrue(without.get() > 0, "no rules with two windows in a bucket were tried");
  }

  /** Compares the local times that are in the table, by each rule and each offset to keep. */
  private static void compare(VarkaChronoZoneFixtures.RuleSet set, long[] table, long[] locals,
      long[] kept, List<String> wrong) {
    for (Rule rule : Rule.values()) {
      for (long keep : rule == Rule.KEPT ? kept : new long[] {0}) {
        for (long local : locals) {
          if (local >= ORIGIN && local < LIMIT && lookup(rule, table, local, keep)
              != VarkaChronoZoneFixtures.javaInstant(set, rule, local, keep)) {
            wrong.add(rule + " at " + local + " kept " + keep);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("the zone data that kernels run with writes the reference's table of local times "
      + "for every zone id")
  void productionWritesTheReferencesTable() {
    for (var set : VarkaChronoZoneFixtures.sets()) {
      long[] expected = new long[LONGS];
      boolean has = new VarkaJavaTimeZoneData(set.id()).toInstantTable(expected, 0);
      for (String id : set.ids()) {
        long[] table = new long[LONGS];
        assertEquals(has, VarkaChronoZone.of(id).toInstantTable(table, 0), id);
        if (has) {
          assertArrayEquals(expected, table, id);
        }
      }
    }
  }

  @Test
  @DisplayName("a zone keeps its tables of instants and of local times apart, whichever is asked "
      + "first")
  void twoTablesOfOneZone() {
    var rules = ZoneId.of("America/Los_Angeles").getRules();
    var one = new VarkaChronoZone("one", VarkaChronoZoneChanges.build(rules));
    var other = new VarkaChronoZone("other", VarkaChronoZoneChanges.build(rules));
    long[] instants = new long[LONGS];
    long[] locals = new long[LONGS];
    assertTrue(one.toLocalTable(instants, 0));
    assertTrue(one.toInstantTable(locals, 0));
    assertFalse(Arrays.equals(instants, locals));
    long[] again = new long[LONGS];
    assertTrue(other.toInstantTable(again, 0));
    assertArrayEquals(locals, again);
    assertTrue(other.toLocalTable(again, 0));
    assertArrayEquals(instants, again);
  }

  @Test
  @DisplayName("a bucket holds the end of its window and the offsets around it, and a table fills "
      + "its own run of the array")
  void layout() {
    long gapEnd = 1_741_489_200L * MICROS; // 2025-03-09T03:00, from -08:00 to -07:00
    int first = 3;
    long[] args = new long[first + LONGS + 2];
    Arrays.fill(args, 42);
    assertTrue(VarkaChronoZone.of("America/Los_Angeles").toInstantTable(args, first));
    long[] table = Arrays.copyOfRange(args, first, first + LONGS);
    assertBucket(table, bucket(gapEnd) - 1, Long.MAX_VALUE, -28_800, -28_800);
    assertBucket(table, bucket(gapEnd), gapEnd, -28_800, -25_200);
    assertBucket(table, bucket(gapEnd) + 1, Long.MAX_VALUE, -25_200, -25_200);
    long inGap = gapEnd - HOUR / 2;
    assertEquals(inGap + 8 * HOUR, VarkaZoneTable.toInstant(Resolve.EARLIER, args, first, inGap));
    assertEquals(gapEnd + 7 * HOUR, VarkaZoneTable.toInstant(Resolve.GAP_END, args, first, inGap));
    assertEquals(inGap + 8 * HOUR, VarkaZoneTable.toInstantKept(args, first, inGap, -7 * HOUR));
    assertArrayEquals(new long[] {42, 42, 42}, Arrays.copyOf(args, first));
    assertArrayEquals(new long[] {42, 42}, Arrays.copyOfRange(args, first + LONGS, args.length));
  }

  @Test
  @DisplayName("a gap and an overlap across the edge of a bucket are in both buckets, and one that "
      + "ends or starts at the edge is in one")
  void windowAcrossAnEdge() {
    // Between UTC and an hour ahead of it, so a window starts at the UTC time of its change.
    long start = EDGE - 1000;
    long end = start + HOUR;
    long[] gap = packed(new long[] {start}, 0, 3600);
    long[] overlap = packed(new long[] {start}, 3600, 0);
    for (long bucket : new long[] {999, 1000}) {
      assertBucket(gap, bucket, end, 0, 3600);
      assertBucket(overlap, bucket, end, 3600, 0);
    }
    for (long x : new long[] {start, EDGE - 1, EDGE, end - 1}) {
      assertEquals(x, lookup(Rule.EARLIER, gap, x, 0));
      assertEquals(start, lookup(Rule.GAP_END, gap, x, 0));
      assertEquals(x, lookup(Rule.KEPT, gap, x, HOUR));
      assertEquals(x - HOUR, lookup(Rule.EARLIER, overlap, x, 0));
      assertEquals(x - HOUR, lookup(Rule.GAP_END, overlap, x, 0));
      assertEquals(x, lookup(Rule.KEPT, overlap, x, 0));
      assertEquals(x - HOUR, lookup(Rule.KEPT, overlap, x, HOUR));
    }
    for (Rule rule : Rule.values()) {
      assertEquals(start - 1, lookup(rule, gap, start - 1, HOUR));
      assertEquals(end - HOUR, lookup(rule, gap, end, 0));
      assertEquals(start - 1 - HOUR, lookup(rule, overlap, start - 1, 0));
      assertEquals(end, lookup(rule, overlap, end, HOUR));
    }

    long[] ends = packed(new long[] {EDGE - HOUR}, 0, 3600);
    assertBucket(ends, 999, EDGE, 0, 3600);
    assertBucket(ends, 1000, Long.MAX_VALUE, 3600, 3600);
    long[] starts = packed(new long[] {EDGE}, 0, 3600);
    assertBucket(starts, 999, Long.MAX_VALUE, 0, 0);
    assertBucket(starts, 1000, EDGE + HOUR, 0, 3600);
  }

  @Test
  @DisplayName("a window across an end of the table counts, though its change is outside, and one "
      + "that only touches an end does not")
  void windowAcrossAnEndOfTheTable() {
    // Ten hours ahead of UTC, then eleven: a window starts ten hours after its change.
    long[] first = packed(new long[] {ORIGIN - 10 * HOUR - 1}, 36_000, 39_600);
    assertBucket(first, 0, ORIGIN + HOUR - 1, 36_000, 39_600);
    assertBucket(first, 1, Long.MAX_VALUE, 39_600, 39_600);
    assertEquals(ORIGIN - 10 * HOUR - 1, lookup(Rule.GAP_END, first, ORIGIN, 0));
    long[] before = packed(new long[] {ORIGIN - 11 * HOUR}, 36_000, 39_600);
    assertBucket(before, 0, Long.MAX_VALUE, 39_600, 39_600);

    // Ten hours behind, then nine: a window starts ten hours before its change.
    long[] last = packed(new long[] {LIMIT + 10 * HOUR - 1}, -36_000, -32_400);
    assertBucket(last, bucket(LIMIT - 1), LIMIT + HOUR - 1, -36_000, -32_400);
    assertEquals(LIMIT + 10 * HOUR - 1, lookup(Rule.GAP_END, last, LIMIT - 1, 0));
    long[] after = packed(new long[] {LIMIT + 10 * HOUR}, -36_000, -32_400);
    assertBucket(after, bucket(LIMIT - 1), Long.MAX_VALUE, -36_000, -36_000);
  }

  @Test
  @DisplayName("two windows that meet one bucket leave a zone with no table of local times")
  void twoWindowsInABucket() {
    long[] table = new long[LONGS];
    int[] offsets = {0, 3600, 0};
    // A gap that ends inside bucket 1000 or at its first local time, then an overlap at its end.
    long second = EDGE + WIDTH - 1;
    assertFalse(VarkaZoneTable.packLocal(
        new long[] {EDGE - HOUR + 1, second}, offsets, table, 0));
    assertTrue(VarkaZoneTable.packLocal(new long[] {EDGE - HOUR, second}, offsets, table, 0));
    assertBucket(table, 999, EDGE, 0, 3600);
    assertBucket(table, 1000, second + HOUR, 3600, 0);
    assertBucket(table, 1001, second + HOUR, 3600, 0);
    // The first inside bucket 1000, the second from the first local time of the next.
    assertTrue(VarkaZoneTable.packLocal(new long[] {EDGE + 100, EDGE + WIDTH}, offsets, table, 0));
    assertBucket(table, 1000, EDGE + 100 + HOUR, 0, 3600);
    assertBucket(table, 1001, EDGE + WIDTH + HOUR, 3600, 0);

    long[] args = {42};
    var touching = VarkaChronoZoneChanges.build(VarkaChronoZoneFixtures.touchingWindows());
    assertTrue(touching.served());
    assertFalse(new VarkaChronoZone("touching", touching).toInstantTable(args, 0));
    assertArrayEquals(new long[] {42}, args);
  }

  @Test
  @DisplayName("packLocal refuses changes out of range, windows out of order, and a wrong count of "
      + "offsets")
  void packLocalRefuses() {
    long[] table = new long[LONGS];
    int[] offsets = {0, 3600, 0};
    for (long[] at : new long[][] {{0}, {WIDTH, 0}, {0, HOUR - 1},
        {VarkaZoneTable.LOCAL_CHANGES_FROM - 1, 0}, {0, VarkaZoneTable.LOCAL_CHANGES_UNTIL}}) {
      assertThrows(IllegalArgumentException.class,
          () -> VarkaZoneTable.packLocal(at, offsets, table, 0), Arrays.toString(at));
    }
  }

  @Test
  @DisplayName("without a change every rule takes the one offset, up to the last local time")
  void noChange() {
    for (int offset : new int[] {-28_800, 0, 20_700}) {
      long[] table = packed(new long[0], offset);
      for (int bucket = 0; bucket < VarkaZoneTable.BUCKETS; bucket++) {
        assertBucket(table, bucket, Long.MAX_VALUE, offset, offset);
      }
      for (Rule rule : Rule.values()) {
        for (long x : new long[] {ORIGIN, 0, LIMIT - 1}) {
          for (long kept : new long[] {offset * MICROS, HOUR}) {
            assertEquals(x - offset * MICROS, lookup(rule, table, x, kept), rule + " at " + x);
          }
        }
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The kernels that read a table of local times

  private static final ColumnRef COL = new ColumnRef(0, LaneType.LONG);
  private static final ColumnRef OTHER = new ColumnRef(1, LaneType.LONG);
  private static final Zoned EARLIER = new ToInstant(COL, 0, Resolve.EARLIER);
  private static final Zoned GAP_END = new ToInstant(COL, 0, Resolve.GAP_END);
  private static final Zoned KEPT = new ToInstantKept(COL, OTHER, 0);
  private static final List<Zoned> NODES = List.of(EARLIER, GAP_END, KEPT);

  /** The offsets around the windows of a hand table, in seconds. */
  private static final int[] OFFSETS = {-28_378, 3600, -7200, 20_700};

  /** A gap and an overlap across an edge of a bucket each, then a gap inside one. */
  private static final long[] STARTS =
      {EDGE - 1000, EDGE + 1000 * WIDTH - 5, LIMIT - 3 * WIDTH + 777};

  /** The local times beside which the rows lie: each window's ends and middle, and the edges. */
  private static final long[] NEAR = IntStream.range(0, STARTS.length).boxed()
      .flatMapToLong(i -> {
        long end = STARTS[i] + Math.abs(OFFSETS[i + 1] - OFFSETS[i]) * MICROS;
        return LongStream.of(STARTS[i], (STARTS[i] + end) / 2, end,
            ORIGIN + (bucket(STARTS[i]) + 1) * WIDTH);
      }).toArray();

  private static long[] handTable() {
    long[] at = IntStream.range(0, STARTS.length)
        .mapToLong(i -> STARTS[i] - Math.min(OFFSETS[i], OFFSETS[i + 1]) * MICROS).toArray();
    return packed(at, OFFSETS);
  }

  /** A local time beside one of {@link #NEAR}, or a bucket's width from it, by the row. */
  private static long local(int row) {
    long[] by = {-1, 0, 1, -WIDTH, WIDTH};
    return NEAR[row / by.length % NEAR.length] + by[row % by.length];
  }

  /** An offset of the hand table, or a value that is none of them, by the row. */
  private static long keep(int row) {
    // The rows of local() repeat after 60, and take the next value then.
    int i = (row + row / 60) % (OFFSETS.length + 2);
    return i < OFFSETS.length ? OFFSETS[i] * MICROS : i == OFFSETS.length ? 1 : Long.MIN_VALUE;
  }

  private static Long[] boxed(int n, IntPredicate isNull, IntToLongFunction value) {
    return IntStream.range(0, n).mapToObj(i -> isNull.test(i) ? null : (Long) value.applyAsLong(i))
        .toArray(Long[]::new);
  }

  /** What the table at the front of {@code table} answers for a row of {@code node}. */
  private static long lookup(Zoned node, long[] table, long local, long kept) {
    return lookup(node == EARLIER ? Rule.EARLIER : node == GAP_END ? Rule.GAP_END : Rule.KEPT,
        table, local, kept);
  }

  /**
   * The kernel of each rule under {@code options}, at every length, with no null, some and all. The
   * nulls of the offset to keep are in rows of their own too.
   */
  static void answersBesideEachWindow(VarkaEmitOptions options) {
    long[] table = handTable();
    for (Zoned node : NODES) {
      var loaded = VarkaEmitterFixtures.load(
          VarkaEmitterFixtures.emit(List.of(node), node == KEPT ? 2 : 1, 0, options));
      try {
        for (int n : VarkaEmitterFixtures.LENGTHS) {
          for (IntPredicate isNull : VarkaZoneTableSuite.NULLS) {
            Long[] local = boxed(n, isNull, VarkaZoneLocalTableSuite::local);
            Long[] kept = boxed(n, i -> isNull.test(i + 1), VarkaZoneLocalTableSuite::keep);
            Long[] got = VarkaLocalLineKernels.run(loaded.kernel(), table,
                node == KEPT ? new Long[][] {local, kept} : new Long[][] {local});
            for (int i = 0; i < n; i++) {
              boolean live = local[i] != null && (node != KEPT || kept[i] != null);
              assertEquals(live ? (Long) lookup(node, table, local(i), keep(i)) : null, got[i],
                  node + ", lanes " + options.lanesOverride() + ", row " + i + " of " + n);
            }
          }
        }
      } finally {
        loaded.loader().release();
      }
    }
  }

  @Test
  @DisplayName("a kernel of each rule answers as the lookup does beside each window of its table, "
      + "at every length and pattern of nulls")
  void kernelBesideEachWindow() {
    answersBesideEachWindow(VarkaZoneTableSuite.TABLE);
  }

  @Test
  @DisplayName("what a null local time holds reads nothing past a table at the end of the "
      + "arguments")
  void nullRowsOutsideTheTable() {
    long[] outside =
        {Long.MIN_VALUE, Long.MAX_VALUE, ORIGIN - 1, LIMIT + 3 * WIDTH, -1};
    long[] table = handTable();
    IntPredicate isNull = i -> i % 2 == 1;
    for (Zoned node : NODES) {
      for (int n : new int[] {3, 1001}) {
        long[] local = VarkaZoneTableSuite.rows(n,
            i -> isNull.test(i) ? outside[i / 2 % outside.length] : local(i));
        long[] kept = VarkaZoneTableSuite.rows(n, VarkaZoneLocalTableSuite::keep);
        long[] got = VarkaZoneTableSuite.run(VarkaZoneTableSuite.TABLE, List.of(node), 0,
            new int[0], table, isNull,
            node == KEPT ? new long[][] {local, kept} : new long[][] {local}).get(0);
        VarkaZoneTableSuite.assertRows(i -> lookup(node, table, local[i], kept[i]), got, isNull,
            node.toString());
      }
    }
  }

  @Test
  @DisplayName("over the table of every zone, a kernel of each rule answers as java.time does "
      + "around every window, and as the lookup does in every bucket")
  void kernelInEveryZone() {
    var tables = new AtomicInteger();
    for (Rule rule : Rule.values()) {
      Zoned node = NODES.get(rule.ordinal());
      var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(
          List.of(node), node == KEPT ? 2 : 1, 0, VarkaZoneTableSuite.TABLE));
      try {
        VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.sets(), (set, wrong) -> {
          var data = VarkaChronoZoneChanges.build(set.rules());
          long[] table = new long[LONGS];
          if (!new VarkaChronoZone(set.id(), data).toInstantTable(table, 0)) {
            return;
          }
          tables.incrementAndGet();
          var windows = Windows.of(data);
          var random = new SplittableRandom(VarkaChronoZoneFixtures.seed() + set.index());
          long[] around = IntStream.range(0, windows.start().length).boxed()
              .flatMapToLong(i -> LongStream.of(windows.start()[i] - 1, windows.start()[i],
                  windows.start()[i] / 2 + windows.end()[i] / 2, windows.end()[i] - 1,
                  windows.end()[i]))
              .filter(x -> x >= ORIGIN && x < LIMIT).toArray();
          int buckets = VarkaZoneTable.BUCKETS - 1;
          // The stride is a prime that does not divide the count, so each bucket is met once.
          Long[] local = LongStream.concat(Arrays.stream(around), IntStream.range(0, buckets)
              .mapToLong(b -> Math.min(LIMIT - 1,
                  ORIGIN + b * 7919L % buckets * WIDTH + random.nextLong(WIDTH))))
              .boxed().toArray(Long[]::new);
          // By turns the offsets of the instants a day before and after, which are a window's two.
          Long[] kept = new Long[local.length];
          for (int i = 0; i < kept.length; i++) {
            kept[i] = VarkaChronoZoneFixtures.javaOffset(
                set.rules(), local[i] + (i % 2 == 0 ? -48 : 48) * HOUR) * MICROS;
          }
          Long[] got = VarkaLocalLineKernels.run(loaded.kernel(), table,
              node == KEPT ? new Long[][] {local, kept} : new Long[][] {local});
          for (int i = 0; i < local.length; i++) {
            long want = i < around.length
                ? VarkaChronoZoneFixtures.javaInstant(set, rule, local[i], kept[i])
                : lookup(rule, table, local[i], kept[i]);
            if (got[i] == null || got[i] != want) {
              wrong.add(rule + " at " + local[i] + " kept " + kept[i]);
            }
          }
        });
      } finally {
        loaded.loader().release();
      }
    }
    assertTrue(tables.get() > 300, tables + " tables read");
  }

  @Test
  @DisplayName("ts plus a day reads its zone's two tables, beside a cast in another zone, over ten "
      + "years in no order")
  void threeTablesOfTwoZones() {
    long day = 24 * HOUR;
    var there = new ToLocal(COL, 0);
    var literal = new LiteralSlot(0, LaneType.LONG);
    var sum = new ToInstantKept(new IntArith(IntOp.ADD, Overflow.WRAP, there, literal),
        new IntArith(IntOp.SUB, Overflow.WRAP, there, COL), 0);
    List<VarkaVectorIR> roots = List.of(sum, new ToInstant(COL, 1, Resolve.EARLIER));
    var zones = List.of("America/Los_Angeles", "Europe/Paris");
    var layout = VarkaBatchArgs.layout(roots, 1, VarkaZoneTableSuite.TABLE);
    assertEquals(3, layout.size());
    long[] args = VarkaBatchArgs.argsLength(new long[] {day}, 1, layout);
    assertEquals(1 + 3 * LONGS, args.length);
    // As the evaluator writes them: each node's own view of its zone.
    for (var program : layout) {
      var zone = VarkaChronoZone.of(zones.get(program.node().zone()));
      assertTrue(VarkaBatchArgs.dataOf(program.node(), zone).toLocalTable(args, program.first()));
    }
    long from = 1_420_070_400L * MICROS; // 2015-01-01
    int hours = 87_672; // ten years and three leap days
    long[] instants = VarkaZoneTableSuite.rows(hours, i -> from + i * 7919L % hours * HOUR);
    ZoneId losAngeles = ZoneId.of(zones.get(0));
    ZoneId paris = ZoneId.of(zones.get(1));
    for (IntPredicate isNull : VarkaZoneTableSuite.NULLS) {
      List<long[]> got = VarkaZoneTableSuite.run(VarkaZoneTableSuite.TABLE, roots, 1, new int[0],
          args, isNull, instants);
      VarkaZoneTableSuite.assertRows(
          i -> DateTimeUtils.timestampAddDayTime(instants[i], day, losAngeles), got.get(0), isNull,
          "ts plus a day");
      VarkaZoneTableSuite.assertRows(
          i -> DateTimeUtils.convertTz(instants[i], paris, ZoneOffset.UTC), got.get(1), isNull,
          "the cast in Paris");
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ZoneIndex.class)
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("once compiled, the kernel of each rule allocates under a byte a row")
  void allocatesNoVector(ZoneIndex index) {
    long[] table = handTable();
    var options = VarkaZoneTableSuite.TABLE.withZoneIndex(index);
    for (Zoned node : NODES) {
      IntToLongFunction local = VarkaZoneLocalTableSuite::local;
      IntToLongFunction keep = VarkaZoneLocalTableSuite::keep;
      VarkaZoneTableSuite.assertAllocatesNoVector(options, node, table, node == KEPT
          ? new IntToLongFunction[] {local, keep} : new IntToLongFunction[] {local});
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("the loops of the three rules have 14, 20 and 20 lane calls and a spill, six calls "
      + "fewer and no spill with an index map, and two gathers in both")
  void theLoopsSizes() {
    for (ZoneIndex index : ZoneIndex.values()) {
      int indices = index == ZoneIndex.SPILL ? 6 : 0;
      VarkaZoneTableSuite.assertTableLoop(EARLIER, 1, index, indices + 8);
      VarkaZoneTableSuite.assertTableLoop(GAP_END, 1, index, indices + 14);
      VarkaZoneTableSuite.assertTableLoop(KEPT, 2, index, indices + 14);
    }
    assertEquals(246, VarkaZoneTableSuite.tableLoopBytes(EARLIER, ZoneIndex.SPILL));
    assertEquals(210, VarkaZoneTableSuite.tableLoopBytes(EARLIER, ZoneIndex.MAP));
    assertEquals(290, VarkaZoneTableSuite.tableLoopBytes(GAP_END, ZoneIndex.SPILL));
    assertEquals(254, VarkaZoneTableSuite.tableLoopBytes(GAP_END, ZoneIndex.MAP));
  }
}
