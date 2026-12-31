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
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneChanges.Rule;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;

/**
 * The table of local times ({@link VarkaZoneTable#packLocal}) and the two {@link VarkaZoneData}s
 * that write one, against {@code java.time}, over every zone of the running JVM and the made-up
 * rules of {@link VarkaChronoZoneFixtures}. It is held by the scalar lookups that define what a
 * kernel answers. Every zone asked by its id keeps its table, about 60 MB in all, so the suite runs
 * in a JVM of its own.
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
        long other = before + (before > 17 * HOUR ? -HOUR : HOUR);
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
}
