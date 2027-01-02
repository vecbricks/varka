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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import java.util.function.IntToLongFunction;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneIndex;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * {@link VarkaZoneTable} and the two {@link VarkaZoneData}s that write one, against
 * {@code java.time}, over every zone of the running JVM and the made-up rules of
 * {@link VarkaChronoZoneFixtures}. The cases are those of {@code TableTest} in the library
 * {@code vechrono}, on the scalar lookup that defines what a kernel answers. The kernels that read
 * a table are then held to that lookup. Every zone asked keeps its table, about 60 MB in all, so
 * the suite runs in a JVM of its own.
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

  // ---------------------------------------------------------------------------------------------
  // The kernel that reads a table
  // ---------------------------------------------------------------------------------------------

  static final VarkaEmitOptions TABLE = VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.TABLE);
  private static final ColumnRef COL = new ColumnRef(0, LaneType.LONG);
  private static final ColumnRef OTHER = new ColumnRef(1, LaneType.LONG);
  private static final LiteralSlot LITERAL = new LiteralSlot(0, LaneType.LONG);

  /** The rows of a batch that are null: none, some, all. */
  static final List<IntPredicate> NULLS = List.of(i -> false, i -> i % 3 == 1, i -> true);

  /** Changes of a hand table: at the first instant of a bucket, inside the next one, and late. */
  private static final long[] CHANGES =
      {ORIGIN + 5 * WIDTH, ORIGIN + 6 * WIDTH + 1_234_567, LIMIT - 2 * WIDTH + 777};

  /** The offsets before, between and after {@link #CHANGES}; each has the seconds of its own. */
  private static final int[] OFFSETS = {-28_378, 3600, -64_800, 64_800};

  /** An instant beside a change, or a bucket's width from it, by the row. */
  private static long beside(int row) {
    long by = switch (row % 5) {
      case 0 -> -1;
      case 1 -> 0;
      case 2 -> 1;
      case 3 -> -WIDTH;
      default -> WIDTH;
    };
    return CHANGES[row / 5 % CHANGES.length] + by;
  }

  /**
   * Runs the kernel of {@code roots} over {@code columns}, whose null rows keep the values they are
   * given, and returns each output's rows, an int output's widened. A row is asserted valid exactly
   * where it is not null. The kernel runs in each form of {@link ZoneIndex}, whose rows are
   * asserted to be the same.
   */
  static List<long[]> run(VarkaEmitOptions options, List<VarkaVectorIR> roots,
      int numLiterals, int[] ints, long[] args, IntPredicate isNull, long[]... columns) {
    List<long[]> spilled = runForm(options.withZoneIndex(ZoneIndex.SPILL), roots, numLiterals,
        ints, args, isNull, columns);
    List<long[]> mapped = runForm(options.withZoneIndex(ZoneIndex.MAP), roots, numLiterals, ints,
        args, isNull, columns);
    for (int o = 0; o < roots.size(); o++) {
      assertRows(row(spilled.get(o)), mapped.get(o), isNull, "the map against the spill");
    }
    return mapped;
  }

  private static IntToLongFunction row(long[] rows) {
    return i -> rows[i];
  }

  private static List<long[]> runForm(VarkaEmitOptions options, List<VarkaVectorIR> roots,
      int numLiterals, int[] ints, long[] args, IntPredicate isNull, long[]... columns) {
    int n = columns[0].length;
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(roots, columns.length, numLiterals, options));
    try (Arena arena = Arena.ofConfined()) {
      var ins = Arrays.stream(columns).map(column ->
          VarkaEmitterFixtures.makeLongInput(arena, n, isNull, i -> column[i], false)).toList();
      var outs = roots.stream().map(root -> root.laneType() == LaneType.LONG
          ? VarkaEmitterFixtures.makeLongOutput(arena, n)
          : VarkaEmitterFixtures.makeOutput(arena, n, -1)).toList();
      int status = loaded.kernel().run(
          ins.stream().mapToLong(in -> in.data().address()).toArray(),
          ins.stream().mapToLong(in -> in.validityAddress(n)).toArray(),
          ins.stream().mapToInt(in -> in.nullCount()).toArray(),
          outs.stream().mapToLong(out -> out.data().address()).toArray(),
          outs.stream().mapToLong(out -> out.validity().address()).toArray(),
          VarkaZoneIndexMap.fit(loaded.kernel(), ints, n), args, n,
          VarkaEmitterTestSupport.scratch(loaded.kernel(), n));
      assertEquals(0, status, "the kernel declined a batch it computes");
      var rows = new ArrayList<long[]>();
      for (int o = 0; o < outs.size(); o++) {
        var out = outs.get(o);
        boolean wide = roots.get(o).laneType() == LaneType.LONG;
        long[] got = new long[n];
        for (int i = 0; i < n; i++) {
          boolean valid = (out.validity().get(ValueLayout.JAVA_BYTE, i / 8L) >> (i % 8) & 1) != 0;
          assertEquals(!isNull.test(i), valid, "validity of output " + o + ", row " + i);
          got[i] = wide ? out.data().get(ValueLayout.JAVA_LONG, i * 8L)
              : out.data().get(ValueLayout.JAVA_INT, i * 4L);
        }
        rows.add(got);
      }
      return rows;
    } finally {
      loaded.loader().release();
    }
  }

  /** Asserts that {@code got}'s live rows are {@code want}'s. */
  static void assertRows(IntToLongFunction want, long[] got, IntPredicate isNull,
      String context) {
    for (int i = 0; i < got.length; i++) {
      if (!isNull.test(i)) {
        assertEquals(want.applyAsLong(i), got[i], context + ", row " + i + " of " + got.length);
      }
    }
  }

  static long[] rows(int n, IntToLongFunction value) {
    return IntStream.range(0, n).mapToLong(value::applyAsLong).toArray();
  }

  /** A table of {@link #CHANGES}, at {@code first} of {@code args}. */
  private static void packChanges(long[] args, int first) {
    assertTrue(VarkaZoneTable.pack(CHANGES, OFFSETS, args, first));
  }

  /** The kernel of one local time under {@code options}, at every length and pattern of nulls. */
  static void answersBesideEachChange(VarkaEmitOptions options) {
    long[] args = new long[LONGS];
    packChanges(args, 0);
    for (int n : VarkaEmitterFixtures.LENGTHS) {
      for (IntPredicate isNull : NULLS) {
        long[] instants = rows(n, VarkaZoneTableSuite::beside);
        long[] got = run(options, List.of(new ToLocal(COL, 0)), 0, new int[0], args, isNull,
            instants).get(0);
        assertRows(i -> VarkaZoneTable.toLocal(args, 0, instants[i]), got, isNull,
            "lanes " + options.lanesOverride());
      }
    }
  }

  @Test
  @DisplayName("a kernel answers before, at and after each change of its table, at every length")
  void kernelBesideEachChange() {
    // What the kernel is compared with has the offsets the table was made of.
    long[] args = new long[LONGS];
    packChanges(args, 0);
    for (int c = 0; c < CHANGES.length; c++) {
      assertEquals(CHANGES[c] - 1 + OFFSETS[c] * MICROS,
          VarkaZoneTable.toLocal(args, 0, CHANGES[c] - 1));
      assertEquals(CHANGES[c] + OFFSETS[c + 1] * MICROS,
          VarkaZoneTable.toLocal(args, 0, CHANGES[c]));
    }
    answersBesideEachChange(TABLE);
  }

  @Test
  @DisplayName("over the table of every zone, a kernel answers as java.time does for an instant of "
      + "every bucket and around every change")
  void kernelInEveryZone() {
    int buckets = VarkaZoneTable.BUCKETS - 1;
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(List.of(new ToLocal(COL, 0)), 1, 0, TABLE));
    var tables = new AtomicInteger();
    try {
      VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.sets(), (set, wrong) -> {
        VarkaChronoZone zone = zone(set.rules());
        long[] args = new long[LONGS];
        if (!zone.toLocalTable(args, 0)) {
          return;
        }
        tables.incrementAndGet();
        var random = new SplittableRandom(VarkaChronoZoneFixtures.seed() + set.index());
        // The stride is a prime that does not divide the count, so each bucket is met once.
        long[] instants = LongStream.concat(
            IntStream.range(0, buckets).mapToLong(b -> Math.min(LIMIT - 1,
                ORIGIN + b * 7919L % buckets * WIDTH + random.nextLong(WIDTH))),
            Arrays.stream(zone.data().changesAt(ORIGIN, LIMIT))
                .flatMap(t -> LongStream.of(t - 1, t, t + 1))
                .filter(t -> t >= ORIGIN && t < LIMIT)).toArray();
        int n = instants.length;
        try (Arena arena = Arena.ofConfined()) {
          var in = VarkaEmitterFixtures.makeLongInput(arena, n, i -> false, i -> instants[i],
              false);
          var out = VarkaEmitterFixtures.makeLongOutput(arena, n);
          int status = loaded.kernel().run(new long[] {in.data().address()}, new long[] {0L},
              new int[] {0}, new long[] {out.data().address()},
              new long[] {out.validity().address()},
              VarkaZoneIndexMap.fit(loaded.kernel(), new int[0], n), args, n,
              VarkaEmitterTestSupport.scratch(loaded.kernel(), n));
          if (status != 0) {
            wrong.add("status " + status);
            return;
          }
          for (int i = 0; i < n; i++) {
            long expected = instants[i]
                + VarkaChronoZoneFixtures.javaOffset(set.rules(), instants[i]) * MICROS;
            if (out.data().get(ValueLayout.JAVA_LONG, i * 8L) != expected) {
              wrong.add("the instant " + instants[i]);
            }
          }
        }
      });
    } finally {
      loaded.loader().release();
    }
    assertTrue(tables.get() > 100, tables + " sets of rules with a table");
  }

  @Test
  @DisplayName("what a null row holds reads nothing past a table at the end of the arguments")
  void nullRowsOutsideTheTable() {
    long[] outside =
        {Long.MIN_VALUE, Long.MAX_VALUE, ORIGIN - 1, LIMIT + 3 * WIDTH, -1};
    long[] args = new long[LONGS];
    packChanges(args, 0);
    for (IntPredicate isNull : List.<IntPredicate>of(i -> i % 2 == 1, i -> true)) {
      for (int n : new int[] {3, 1001}) {
        long[] instants =
            rows(n, i -> isNull.test(i) ? outside[i / 2 % outside.length] : beside(i));
        long[] got = run(TABLE, List.of(new ToLocal(COL, 0)), 0, new int[0], args, isNull,
            instants).get(0);
        assertRows(i -> VarkaZoneTable.toLocal(args, 0, instants[i]), got, isNull, "beside nulls");
      }
    }
  }

  @Test
  @DisplayName("after a literal, two local times over two columns each read their own table")
  void twoTablesAfterALiteral() {
    long mask = 0xFFFF_FFFF_FFFFL;
    var first = new ToLocal(OTHER, 1);
    var second = new ToLocal(COL, 0);
    List<VarkaVectorIR> roots = List.of(new BitOp(BitOpKind.AND, first, LITERAL), second);
    var layout = VarkaBatchArgs.layout(roots, 1, TABLE);
    assertEquals(List.of(new VarkaBatchArgs.Program(first, 1, LONGS),
        new VarkaBatchArgs.Program(second, 1 + LONGS, LONGS)), layout);
    long[] args = VarkaBatchArgs.argsLength(new long[] {mask}, 1, layout);
    packChanges(args, 1);
    assertTrue(VarkaZoneTable.pack(new long[] {0}, new int[] {7200, -10_800}, args, 1 + LONGS));
    for (IntPredicate isNull : NULLS) {
      long[] col = rows(1001, i -> (i - 500) * 86_399_999_983L);
      long[] other = rows(1001, VarkaZoneTableSuite::beside);
      List<long[]> got = run(TABLE, roots, 1, new int[0], args, isNull, col, other);
      assertRows(i -> VarkaZoneTable.toLocal(args, 1, other[i]) & mask, got.get(0), isNull,
          "the first program");
      assertRows(i -> col[i] + (col[i] >= 0 ? -10_800 : 7200) * MICROS, got.get(1), isNull,
          "the second program");
    }
  }

  @Test
  @DisplayName("nodes that read one table have one place: a zone's local times, and its instants")
  void nodesOfOneTableShareIt() {
    var other = new ToLocal(OTHER, 0);
    var local = new ToLocal(COL, 0);
    var elsewhere = new ToLocal(COL, 1);
    var earlier = new ToInstant(OTHER, 0, Resolve.EARLIER);
    var gapEnd = new ToInstant(COL, 0, Resolve.GAP_END);
    var kept = new ToInstantKept(COL, OTHER, 0);
    List<VarkaVectorIR> roots = List.of(other, earlier, elsewhere, local, gapEnd, kept);
    var layout = VarkaBatchArgs.layout(roots, 1, TABLE);
    assertEquals(List.of(new VarkaBatchArgs.Program(other, 1, LONGS),
        new VarkaBatchArgs.Program(earlier, 1 + LONGS, LONGS),
        new VarkaBatchArgs.Program(elsewhere, 1 + 2 * LONGS, LONGS),
        new VarkaBatchArgs.Program(local, 1, LONGS),
        new VarkaBatchArgs.Program(gapEnd, 1 + LONGS, LONGS),
        new VarkaBatchArgs.Program(kept, 1 + LONGS, LONGS)), layout);
    // The last program is not the one that ends last.
    assertEquals(1 + 3 * LONGS, VarkaBatchArgs.argsLength(new long[0], 1, layout).length);
    // Steps depend on the range of a node's operand, so each node has its own.
    var steps = VarkaBatchArgs.layout(List.of(other, local), 1,
        VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.STEPS_2));
    assertEquals(List.of(1, 6), steps.stream().map(VarkaBatchArgs.Program::first).toList());
  }

  @Test
  @DisplayName("a narrowed local time beside an int sum: the table follows both literal tables")
  void kernelOfTwoLanes() {
    List<VarkaVectorIR> roots = List.of(new NarrowLane(new ToLocal(COL, 0)),
        new IntArith(IntOp.ADD, Overflow.WRAP, new NarrowLane(COL), new LiteralSlot(0)));
    long[] args =
        VarkaBatchArgs.argsLength(new long[0], 1, VarkaBatchArgs.layout(roots, 1, TABLE));
    packChanges(args, 1);
    for (IntPredicate isNull : NULLS) {
      long[] instants = rows(1001, VarkaZoneTableSuite::beside);
      List<long[]> got = run(TABLE, roots, 1, new int[] {9}, args, isNull, instants);
      assertRows(i -> (int) VarkaZoneTable.toLocal(args, 1, instants[i]), got.get(0), isNull,
          "a narrowed local time");
      assertRows(i -> (int) instants[i] + 9, got.get(1), isNull, "the int output beside it");
    }
  }

  @Test
  @DisplayName("a local time of a sum and of the greatest of two columns takes the value's bucket, "
      + "both in one table")
  void computedOperands() {
    long by = 3 * WIDTH + 5;
    List<VarkaVectorIR> roots = List.of(
        new ToLocal(new IntArith(IntOp.ADD, Overflow.WRAP, COL, LITERAL), 0),
        new ToLocal(new Greatest(COL, OTHER), 0));
    long[] args =
        VarkaBatchArgs.argsLength(new long[] {by}, 1, VarkaBatchArgs.layout(roots, 1, TABLE));
    assertEquals(1 + LONGS, args.length);
    packChanges(args, 1);
    for (IntPredicate isNull : NULLS) {
      long[] col = rows(1001, i -> beside(i) - by);
      // On either side of the first column by turns, and beside a change where it is the greater.
      long[] other = rows(1001, i -> i % 2 == 0 ? beside(i) : col[i] - WIDTH);
      List<long[]> got = run(TABLE, roots, 1, new int[0], args, isNull, col, other);
      assertRows(i -> VarkaZoneTable.toLocal(args, 1, col[i] + by), got.get(0), isNull, "a sum");
      assertRows(i -> VarkaZoneTable.toLocal(args, 1, Math.max(col[i], other[i])), got.get(1),
          isNull, "the greatest");
    }
  }

  @Test
  @DisplayName("a table has no steps and no neutral batch")
  void noStepsAndNoNeutralBatch() {
    var node = new ToLocal(COL, 0);
    assertEquals(LONGS, VarkaBatchArgs.count(node, ZoneForm.TABLE));
    var noSteps = assertThrows(IllegalStateException.class, ZoneForm.TABLE::steps);
    assertTrue(noSteps.getMessage().contains(VarkaZoneTable.NO_STEPS_REASON), noSteps::getMessage);
    var program = new VarkaBatchArgs.Program(node, 0, LONGS);
    assertThrows(IllegalArgumentException.class,
        () -> VarkaBatchArgs.neutral(program, new long[LONGS]));
  }

  @Test
  @DisplayName("the view that fills a node of instants gives its zone's table, and says so where "
      + "the zone has none")
  void theViewOfInstantsGivesTheTable() {
    var node = new ToLocal(COL, 0);
    var zone = VarkaChronoZone.of("America/Los_Angeles");
    var want = new long[LONGS + 1];
    assertTrue(zone.toLocalTable(want, 1));
    var got = new long[LONGS + 1];
    assertTrue(VarkaBatchArgs.dataOf(node, zone).toLocalTable(got, 1));
    assertArrayEquals(want, got);
    var none = VarkaBatchArgs.dataOf(node, zone(rules(946_684_800L, 946_688_400L)));
    assertFalse(none.toLocalTable(got, 1));
  }

  /** The rows of a batch of the allocation test: an object a vector is over what is allowed. */
  private static final int ROWS = 1024;

  @ParameterizedTest(name = "{0}")
  @EnumSource(ZoneIndex.class)
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("once compiled, a kernel allocates under a byte a row")
  void allocatesNoVector(ZoneIndex index) {
    long[] args = new long[LONGS];
    packChanges(args, 0);
    assertAllocatesNoVector(
        TABLE.withZoneIndex(index), new ToLocal(COL, 0), args, VarkaZoneTableSuite::beside);
  }

  /**
   * Asserts that the kernel of {@code root}, which reads the table {@code args}, makes no object a
   * vector once C2 has compiled it. The JVM must have run no kernel at another count of lanes.
   */
  static void assertAllocatesNoVector(VarkaEmitOptions options, VarkaVectorIR root, long[] args,
      IntToLongFunction... columns) {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    var host = VarkaHostIsa.host();
    // The lanes of the kernel, which lanesOverride may set below the host's. A session has no
    // such kernel: its lanes are the host's, and its ladder takes no table where they are two.
    int emitted = Lane.emitLanes(options, Lane.LONG);
    assumeFalse(VarkaKernelPlan.twoLaneMasksFallBack(host)
        || (emitted != 0 && VarkaKernelPlan.twoLaneMasksFallBack(host, emitted)),
        "C2 compiles no gather of two lanes on x86");
    assumeFalse(VarkaHostIsa.AARCH64.equals(host.arch()) && host.readable()
        && !VarkaHostIsa.hasFeature(host.features(), "sve"), "C2 compiles no gather without SVE");
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(List.of(root), columns.length, 0, options));
    try (Arena arena = Arena.ofConfined()) {
      long[] src = Arrays.stream(columns).mapToLong(column -> VarkaEmitterFixtures.makeLongInput(
          arena, ROWS, i -> false, column, false).data().address()).toArray();
      var out = VarkaEmitterFixtures.makeLongOutput(arena, ROWS);
      long[] srcValidity = new long[columns.length];
      int[] nullCount = new int[columns.length];
      long[] dst = {out.data().address()};
      long[] dstValidity = {out.validity().address()};
      int[] ints = VarkaZoneIndexMap.fit(loaded.kernel(), new int[0], ROWS);
      long scratch = VarkaEmitterTestSupport.scratch(loaded.kernel(), ROWS);
      int calls = 1000;
      long least = Long.MAX_VALUE;
      long start = System.nanoTime();
      // C2 has half a minute at the most to compile the kernel; the least round is read.
      while (least >= (long) calls * ROWS && System.nanoTime() - start < 30_000_000_000L) {
        long before = VarkaAllocationSampler.allocatedBytes();
        for (int i = 0; i < calls; i++) {
          assertEquals(0, loaded.kernel().run(src, srcValidity, nullCount, dst, dstValidity, ints,
              args, ROWS, scratch));
        }
        least = Math.min(least, VarkaAllocationSampler.allocatedBytes() - before);
      }
      assertTrue(least < (long) calls * ROWS,
          root + ": " + calls + " batches of " + ROWS + " rows allocated " + least
              + " bytes at the least");
    } finally {
      loaded.loader().release();
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("the loop of a table is this long: 14 lane calls with one spill, 8 with an index "
      + "map, and two gathers in both")
  void theTableLoopsSize() {
    assertTableLoop(new ToLocal(COL, 0), 1, ZoneIndex.SPILL, 14);
    assertTableLoop(new ToLocal(COL, 0), 1, ZoneIndex.MAP, 8);
    assertEquals(246, tableLoopBytes(new ToLocal(COL, 0), ZoneIndex.SPILL));
    assertEquals(210, tableLoopBytes(new ToLocal(COL, 0), ZoneIndex.MAP));
  }

  private static byte[] atEightLanes(VarkaVectorIR root, int inputs, ZoneIndex index) {
    return VarkaEmitterFixtures.emit(List.of(root), inputs, 0,
        TABLE.withLanesOverride(8).withZoneIndex(index)).bytes();
  }

  /** The code length of the dense loop of {@code root}, which reads one column. */
  static int tableLoopBytes(VarkaVectorIR root, ZoneIndex index) {
    return VarkaEmitterTestSupport.codeSize(atEightLanes(root, 1, index), "loopDense0");
  }

  /**
   * Asserts that the dense loop of {@code root}, which reads one table by a column, has so many
   * lane calls, two gathers, and a spill where it has no index map.
   */
  static void assertTableLoop(VarkaVectorIR root, int inputs, ZoneIndex index, int laneCalls) {
    byte[] bytes = atEightLanes(root, inputs, index);
    String context = root + ", " + index;
    String longs = "jdk.incubator.vector.LongVector";
    String ints = "jdk.incubator.vector.IntVector";
    // Beside the node's calls there are the columns' loads and the output's store.
    int ofLongs = VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0", longs);
    int ofInts = VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0", ints);
    int conversions = VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
        "jdk.incubator.vector.Vector");
    assertEquals(laneCalls, ofLongs - inputs - 1 + ofInts + conversions, context);
    assertEquals(2, ofLongs - VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0", longs,
        List.of("fromArray")), context);
    assertEquals(index == ZoneIndex.SPILL ? 1 : 0, ofInts - VarkaEmitterTestSupport.invocationCount(
        bytes, "loopDense0", ints, List.of("intoArray")), context);
  }

  // ---------------------------------------------------------------------------------------------
  // The index maps
  // ---------------------------------------------------------------------------------------------

  @Test
  @DisplayName("an index map holds twice the bucket of every row at every length, then zeros, and "
      + "nothing before its start is written")
  void mapHoldsEachRowsBucket() {
    long[] ends = {Long.MIN_VALUE, Long.MAX_VALUE, ORIGIN - 1, ORIGIN, LIMIT - 1, LIMIT, -1};
    var random = new SplittableRandom(VarkaChronoZoneFixtures.seed());
    try (Arena arena = Arena.ofConfined()) {
      for (int n : VarkaEmitterFixtures.LENGTHS) {
        long[] column = rows(n, i -> i % 3 == 0 ? ends[i / 3 % ends.length]
            : random.nextLong(ORIGIN, LIMIT));
        var in = VarkaEmitterFixtures.makeLongInput(arena, n, i -> false, i -> column[i], false);
        int start = VarkaZoneIndexMap.start(3, 1, n);
        int[] map = new int[VarkaZoneIndexMap.start(3, 2, n)];
        Arrays.fill(map, 42);
        VarkaZoneIndexMap.write(in.data().address(), n, map, start);
        for (int i = 0; i < map.length; i++) {
          int row = i - start;
          int want = row < 0 ? 42 : row < n ? 2 * VarkaZoneTable.index(column[row]) : 0;
          assertEquals(want, map[i], "entry " + row + " of " + n);
        }
      }
    }
  }

  /** How many index maps the null-free driver of a kernel writes. */
  private static int mapsWritten(List<VarkaVectorIR> roots, int inputs) {
    byte[] bytes = VarkaEmitterFixtures.emit(roots, inputs, 1,
        TABLE.withZoneIndex(ZoneIndex.MAP)).bytes();
    return VarkaEmitterTestSupport.invocationCount(
        bytes, "runDense", VarkaZoneIndexMap.class.getName(), List.of("start"));
  }

  @Test
  @DisplayName("a column read in two zones has one index map, two columns have two, and a computed "
      + "instant beside a column spills")
  void oneMapAColumn() {
    var sum = new ToLocal(new IntArith(IntOp.ADD, Overflow.WRAP, OTHER, LITERAL), 0);
    List<VarkaVectorIR> twoZones = List.of(new ToLocal(COL, 0), new ToLocal(COL, 1));
    // Two columns in one zone read one table, from one loop and from two.
    List<VarkaVectorIR> oneTable = List.of(new ToLocal(OTHER, 0), new ToLocal(COL, 0));
    // Each in two zones, so that a body which reads the other's table shows.
    List<VarkaVectorIR> twoColumns = List.of(new ToLocal(OTHER, 0), new ToLocal(COL, 1));
    List<VarkaVectorIR> mixed = List.of(sum, new ToLocal(COL, 1));
    assertEquals(1, mapsWritten(twoZones, 1));
    assertEquals(2, mapsWritten(twoColumns, 2));
    assertEquals(1, mapsWritten(mixed, 2));
    assertEquals(0, mapsWritten(List.of(sum), 2));
    // An instant and a local time are looked up by the same index, and an offset to keep by none.
    assertEquals(1, mapsWritten(
        List.of(new ToLocal(COL, 0), new ToInstant(COL, 0, Resolve.GAP_END)), 1));
    assertEquals(1, mapsWritten(List.of(new ToInstantKept(COL, OTHER, 0)), 2));

    long[] args = new long[1 + 2 * LONGS];
    args[0] = 11 * WIDTH;
    packChanges(args, 1);
    assertTrue(VarkaZoneTable.pack(new long[] {0}, new int[] {7200, -10_800}, args, 1 + LONGS));
    long[] col = rows(1001, VarkaZoneTableSuite::beside);
    long[] other = rows(1001, i -> beside(i + 7) - 11 * WIDTH);
    long[] shifted = rows(1001, i -> other[i] + 11 * WIDTH);
    // Each output in a loop of its own too, so that every body finds the maps by itself.
    for (var options : List.of(TABLE, TABLE.withGroupBudget(1))) {
      for (IntPredicate isNull : NULLS) {
        List<long[]> got = run(options, twoZones, 1, new int[1], args, isNull, col);
        assertRows(i -> VarkaZoneTable.toLocal(args, 1, col[i]), got.get(0), isNull, "zone 0");
        assertRows(
            i -> VarkaZoneTable.toLocal(args, 1 + LONGS, col[i]), got.get(1), isNull, "zone 1");
        got = run(options, twoColumns, 1, new int[1], args, isNull, col, shifted);
        assertRows(i -> VarkaZoneTable.toLocal(args, 1, shifted[i]), got.get(0), isNull, "other");
        assertRows(
            i -> VarkaZoneTable.toLocal(args, 1 + LONGS, col[i]), got.get(1), isNull, "column");
        got = run(options, oneTable, 1, new int[1], args, isNull, col, shifted);
        assertRows(i -> VarkaZoneTable.toLocal(args, 1, shifted[i]), got.get(0), isNull,
            "other, one table");
        assertRows(i -> VarkaZoneTable.toLocal(args, 1, col[i]), got.get(1), isNull,
            "column, one table");
        got = run(options, mixed, 1, new int[1], args, isNull, col, other);
        assertRows(i -> VarkaZoneTable.toLocal(args, 1, shifted[i]), got.get(0), isNull, "a sum");
        assertRows(i -> VarkaZoneTable.toLocal(args, 1 + LONGS, col[i]), got.get(1), isNull,
            "beside a sum");
      }
    }
  }

  @Test
  @DisplayName("an array is made longer only for a batch that needs it, and keeps its literals")
  void fitGrowsOnce() {
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(
        List.of(new ToLocal(COL, 0)), 1, 2, TABLE.withZoneIndex(ZoneIndex.MAP)));
    try {
      int[] literals = {5, 6};
      int[] made = VarkaZoneIndexMap.fit(loaded.kernel(), literals, 1000);
      assertEquals(VarkaZoneIndexMap.start(2, 1, 1000), made.length);
      assertArrayEquals(literals, Arrays.copyOf(made, 2));
      assertSame(made, VarkaZoneIndexMap.fit(loaded.kernel(), made, 10));
    } finally {
      loaded.loader().release();
    }
    var spilling = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(
        List.of(new ToLocal(COL, 0)), 1, 2, TABLE.withZoneIndex(ZoneIndex.SPILL)));
    try {
      assertEquals(0, spilling.kernel().scalarArgsLength(1000));
    } finally {
      spilling.loader().release();
    }
  }
}
