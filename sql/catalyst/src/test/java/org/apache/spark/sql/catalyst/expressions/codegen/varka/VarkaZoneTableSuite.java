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
import static org.junit.jupiter.api.Assertions.fail;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link VarkaZoneTable} and the two {@link VarkaZoneData}s that write one, against
 * {@code java.time}, over every zone of the running JVM and the made-up rules of
 * {@link VarkaChronoZoneFixtures}. The cases are those of {@code TableTest} in the library
 * {@code vechrono}, on the scalar lookup that defines what a kernel answers. Every zone asked keeps
 * its table, about 60 MB in all, so the suite runs in a JVM of its own.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaZoneTableSuite {

  private static final long MICROS = 1_000_000L;
  private static final long ORIGIN = VarkaZoneTable.ORIGIN;
  private static final long LIMIT = VarkaZoneTable.LIMIT;
  private static final int LONGS = VarkaZoneTable.LONGS;

  /** A bucket's width, written out apart from the code under test. */
  private static final long WIDTH = 549_755_813_888L;

  private static VarkaChronoZone zone(ZoneRules rules) {
    var data = VarkaChronoZoneChanges.build(rules);
    assertTrue(data.served(), () -> data.check().failure());
    return new VarkaChronoZone("made-up", data);
  }

  /** From UTC to an hour ahead of it at one epoch second, and to two hours at another. */
  private static ZoneRules rules(long first, long second) {
    ZoneOffset one = ZoneOffset.ofHours(1);
    ZoneOffset two = ZoneOffset.ofHours(2);
    return ZoneRules.of(ZoneOffset.UTC, ZoneOffset.UTC, List.of(), List.of(
        ZoneOffsetTransition.of(
            LocalDateTime.ofEpochSecond(first, 0, ZoneOffset.UTC), ZoneOffset.UTC, one),
        ZoneOffsetTransition.of(LocalDateTime.ofEpochSecond(second, 0, one), one, two)),
        List.of());
  }

  @Test
  @DisplayName("a table is 11482 buckets of 2^39 microseconds from 1900, and the last instant "
      + "before 2100 is in the last bucket but one")
  void constants() {
    assertEquals(-2_208_988_800L * MICROS, ORIGIN);
    assertEquals(4_102_444_800L * MICROS, LIMIT);
    assertEquals(WIDTH, 1L << VarkaZoneTable.SHIFT);
    assertEquals(11_482, VarkaZoneTable.BUCKETS);
    assertEquals(22_964, LONGS);
    assertEquals(0, VarkaZoneTable.index(ORIGIN));
    assertEquals(11_480, VarkaZoneTable.index(LIMIT - 1));
    assertEquals(MICROS, (long) VarkaZoneTable.UNITS_A_SECOND << VarkaZoneTable.UNIT_SHIFT);
  }

  @Test
  @DisplayName("a word gives back both of its offsets, for every offset within 18 hours")
  void wordGivesItsOffsetsBack() {
    int[] others = {-64_800, -28_800, -1, 0, 1, 20_700, 64_800};
    for (int s = -64_800; s <= 64_800; s++) {
      for (int other : others) {
        long before = VarkaZoneTable.word(s, other);
        long after = VarkaZoneTable.word(other, s);
        if (VarkaZoneTable.offsetMicros(before, false) != s * MICROS
            || VarkaZoneTable.offsetMicros(before, true) != other * MICROS
            || VarkaZoneTable.offsetMicros(after, false) != other * MICROS
            || VarkaZoneTable.offsetMicros(after, true) != s * MICROS) {
          fail("the offsets " + s + " and " + other);
        }
      }
    }
    for (int s : new int[] {-64_801, 64_801, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
      assertThrows(IllegalArgumentException.class, () -> VarkaZoneTable.word(s, 0));
      assertThrows(IllegalArgumentException.class, () -> VarkaZoneTable.word(0, s));
    }
  }

  @Test
  @DisplayName("the bucket of any long is inside the table, and inside the range it is the "
      + "quotient by the width")
  void indexStaysInside() {
    var random = new SplittableRandom(VarkaChronoZoneFixtures.seed());
    // The third is the least long whose distance from the origin wraps.
    LongStream ends = LongStream.of(Long.MIN_VALUE, -1, Long.MAX_VALUE + ORIGIN + 1, Long.MAX_VALUE,
        0, ORIGIN - 1, ORIGIN, ORIGIN + WIDTH - 1, ORIGIN + WIDTH, LIMIT - 1, LIMIT,
        LIMIT + 3 * WIDTH);
    long[] instants = LongStream.concat(ends, LongStream.concat(random.longs(100_000),
        random.longs(100_000, ORIGIN, LIMIT))).toArray();
    for (long x : instants) {
      int bucket = VarkaZoneTable.index(x);
      assertTrue(bucket >= 0 && bucket < VarkaZoneTable.BUCKETS, () -> bucket + " for " + x);
      if (x >= ORIGIN && x < LIMIT) {
        assertEquals(Math.floorDiv(x - ORIGIN, WIDTH), bucket);
      }
    }
  }

  @Test
  @DisplayName("a table covers 1900 to 2099, and nothing before or after")
  void covers() {
    assertTrue(VarkaZoneTable.covers(ORIGIN, LIMIT - 1));
    assertFalse(VarkaZoneTable.covers(ORIGIN - 1, 0));
    assertFalse(VarkaZoneTable.covers(0, LIMIT));
  }

  @Test
  @DisplayName("a zone has a table where no bucket holds two changes, and it answers as java.time "
      + "does around every change, at both ends of every bucket and at random instants")
  void everyZone() {
    var changes = new AtomicInteger();
    var without = new AtomicInteger();
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZone zone = zone(set.rules());
      long[] at = zone.data().changesAt(ORIGIN, LIMIT);
      boolean oneEach = Arrays.stream(at).map(t -> (t - ORIGIN) / WIDTH).distinct().count()
          == at.length;
      long[] table = new long[LONGS];
      boolean has = zone.toLocalTable(table, 0);
      if (has != oneEach) {
        wrong.add("has a table is " + has);
      }
      if (!has) {
        without.incrementAndGet();
        return;
      }
      changes.addAndGet(at.length);
      var random = new SplittableRandom(VarkaChronoZoneFixtures.seed() + set.index());
      Stream.of(
          Arrays.stream(at).flatMap(t -> LongStream.of(t - 1, t, t + 1)),
          LongStream.iterate(ORIGIN, x -> x < LIMIT, x -> x + WIDTH)
              .flatMap(x -> LongStream.of(x, x + WIDTH - 1)),
          LongStream.of(LIMIT - 1),
          random.longs(500, ORIGIN, LIMIT))
          .flatMapToLong(x -> x)
          .filter(x -> x >= ORIGIN && x < LIMIT)
          .forEach(x -> {
            long expected = x + VarkaChronoZoneFixtures.javaOffset(set.rules(), x) * MICROS;
            if (VarkaZoneTable.toLocal(table, 0, x) != expected) {
              wrong.add("the instant " + x);
            }
          });
    });
    assertTrue(changes.get() > 0);
    assertTrue(without.get() > 0, "no rules with two changes in a bucket were tried");
  }

  @Test
  @DisplayName("the zone data that kernels run with writes the reference's table for every zone id")
  void productionWritesTheReferencesTable() {
    for (var set : VarkaChronoZoneFixtures.sets()) {
      long[] expected = new long[LONGS];
      boolean has = new VarkaJavaTimeZoneData(set.id()).toLocalTable(expected, 0);
      for (String id : set.ids()) {
        long[] table = new long[LONGS];
        assertEquals(has, VarkaChronoZone.of(id).toLocalTable(table, 0), id);
        if (has) {
          assertArrayEquals(expected, table, id);
        }
      }
    }
  }

  @Test
  @DisplayName("a bucket holds its change and the offsets before and after it, in units of 64 "
      + "microseconds, and a table fills its own run of the array")
  void layout() {
    long change = 1_741_514_400L * MICROS; // 2025-03-09T10:00Z, from -08:00 to -07:00
    int first = 3;
    long[] args = new long[first + LONGS + 2];
    Arrays.fill(args, 42);
    var zone = VarkaChronoZone.of("America/Los_Angeles");
    assertTrue(zone.toLocalTable(args, first));
    int i = first + 2 * (int) ((change - ORIGIN) / WIDTH);
    assertEquals(change, args[i]);
    assertEquals(((-28_800L * 15_625) << 32) | (0xFFFF_FFFFL & (-25_200 * 15_625)), args[i + 1]);
    assertEquals(Long.MAX_VALUE, args[i + 2]);
    assertEquals(change - 1 - 28_800 * MICROS, VarkaZoneTable.toLocal(args, first, change - 1));
    assertEquals(change - 25_200 * MICROS, VarkaZoneTable.toLocal(args, first, change));
    assertArrayEquals(new long[] {42, 42, 42}, Arrays.copyOf(args, first));
    assertArrayEquals(new long[] {42, 42}, Arrays.copyOfRange(args, first + LONGS, args.length));
    // The entry keeps the table: a builder that comes later is not asked.
    assertEquals(LONGS, zone.data().memo(data -> new long[0]).length);
  }

  /**
   * No change of a zone is at the first instant of a bucket but the origin's, since no other one
   * starts at a whole second. So the second change here is given to {@code pack} itself.
   */
  @Test
  @DisplayName("a change at the first instant of a bucket, or of the table, counts from it on")
  void changeAtTheFirstInstantOfABucket() {
    long start = ORIGIN + 1000 * WIDTH;
    long[] packed = new long[LONGS];
    assertTrue(VarkaZoneTable.pack(new long[] {ORIGIN, start}, new int[] {0, 3600, 7200}, packed,
        0));
    long[] built = new long[LONGS];
    assertTrue(zone(rules(ORIGIN / MICROS, 0)).toLocalTable(built, 0));
    for (long[] table : List.of(packed, built)) {
      assertEquals(ORIGIN, table[0]);
      assertEquals(ORIGIN + 3600 * MICROS, VarkaZoneTable.toLocal(table, 0, ORIGIN));
    }
    assertEquals(start - 1 + 3600 * MICROS, VarkaZoneTable.toLocal(packed, 0, start - 1));
    assertEquals(start + 7200 * MICROS, VarkaZoneTable.toLocal(packed, 0, start));
  }

  @Test
  @DisplayName("two changes in one bucket leave a zone with no table, and nothing is written")
  void twoChangesInABucket() {
    long[] args = {42};
    assertFalse(zone(rules(946_684_800L, 946_688_400L)).toLocalTable(args, 0));
    // 530,000 s apart in the first bucket, and 555,000 s apart in the first two.
    assertFalse(zone(rules(-2_208_988_700L, -2_208_458_700L)).toLocalTable(args, 0));
    assertArrayEquals(new long[] {42}, args);
    assertTrue(zone(rules(-2_208_988_700L, -2_208_433_800L)).toLocalTable(new long[LONGS], 0));

    long start = ORIGIN + 7 * WIDTH;
    int[] offsets = {0, 3600, 7200};
    long[] table = new long[LONGS];
    assertFalse(
        VarkaZoneTable.pack(new long[] {start, start + WIDTH - 1}, offsets, table, 0));
    assertTrue(VarkaZoneTable.pack(new long[] {start, start + WIDTH}, offsets, table, 0));
  }

  @Test
  @DisplayName("pack refuses changes out of order or out of the range, and a wrong count of "
      + "offsets")
  void packRefuses() {
    long[] table = new long[LONGS];
    int[] offsets = {0, 3600, 7200};
    for (long[] at : new long[][] {{WIDTH, 0}, {0, 0}, {0, LIMIT}, {ORIGIN - 1, 0}, {0}, {}}) {
      assertThrows(IllegalArgumentException.class,
          () -> VarkaZoneTable.pack(at, offsets, table, 0), Arrays.toString(at));
    }
  }

  @Test
  @DisplayName("without a change every bucket holds the one offset twice")
  void noChange() {
    long[] table = new long[LONGS];
    assertTrue(VarkaZoneTable.pack(new long[0], new int[] {20_700}, table, 0));
    for (int i = 0; i < LONGS; i += 2) {
      assertEquals(Long.MAX_VALUE, table[i]);
      assertEquals(((20_700L * 15_625) << 32) | (20_700 * 15_625), table[i + 1]);
    }
    assertEquals(20_700 * MICROS, VarkaZoneTable.offsetMicros(table[1], true));
    long[] fixed = new long[LONGS];
    assertTrue(VarkaChronoZone.of("+05:45").toLocalTable(fixed, 0));
    assertArrayEquals(table, fixed);
  }
}
