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

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneChanges.Rule;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneFixtures.RuleSet;

/**
 * {@link VarkaChronoZoneChanges} on the local time line against {@code java.time}, over every zone
 * of the running JVM and the made-up rules of {@link VarkaChronoZoneFixtures}.
 */
@VarkaSuite
public final class VarkaChronoZoneLocalSuite {

  private static final long MICROS = 1_000_000L;
  private static final long HOUR = 3600 * MICROS;
  private static final long DAY = 24 * HOUR;
  private static final long YEAR_1800 = -5_364_662_400L * MICROS;
  private static final long YEAR_1900 = -2_208_988_800L * MICROS;
  private static final long YEAR_2100 = 4_102_444_800L * MICROS;
  private static final long YEAR_2500 = 16_725_225_600L * MICROS;

  /** The local times that an entry answers for, 36 hours from the ends of a long. */
  private static final long START =
      Long.MIN_VALUE + 2 * VarkaChronoZoneChanges.MAX_OFFSET_MICROS;
  private static final long END = Long.MAX_VALUE - 2 * VarkaChronoZoneChanges.MAX_OFFSET_MICROS;

  private static final int STEPS = 8;

  /** The set's entry. A refused one still answers lookups, so each sweep looks at served(). */
  private static VarkaChronoZoneChanges entry(RuleSet set, List<String> wrong) {
    var data = VarkaChronoZoneChanges.build(set.rules());
    if (!data.served()) {
      wrong.add(data.check().failure());
    }
    return data;
  }

  private static SplittableRandom random(RuleSet set) {
    return new SplittableRandom(VarkaChronoZoneFixtures.seed() + set.index());
  }

  // ---------------------------------------------------------------------------------------------
  // The two sides of each comparison

  /** The instant of one local time by the arguments, as toInstantArgs says to read them. */
  private static long instant(Rule rule, long[] args, long local, long kept) {
    int width = switch (rule) {
      case EARLIER -> 2;
      case GAP_END -> 3;
      case KEPT -> 4;
    };
    long x = local;
    if (rule == Rule.GAP_END) {
      for (int i = 1; i < 1 + STEPS * width; i += width) {
        x = local >= args[i + 1] && local < args[i] ? args[i] : x;
      }
    }
    long offset = args[0];
    for (int i = 1; i < 1 + STEPS * width; i += width) {
      boolean fires =
          x >= args[i] || rule == Rule.KEPT && x >= args[i + 1] && kept == args[i + 2];
      offset += fires ? args[i + width - 1] : 0;
    }
    return x - offset;
  }

  /** An offset of microseconds as java.time's, or null for a value that is none. */
  private static ZoneOffset offset(long micros) {
    return micros % MICROS == 0 && Math.abs(micros) <= VarkaChronoZoneChanges.MAX_OFFSET_MICROS
        ? ZoneOffset.ofTotalSeconds((int) (micros / MICROS)) : null;
  }

  /** java.time's instant of one local time. */
  private static long expected(RuleSet set, Rule rule, long local, long kept) {
    LocalDateTime time = VarkaChronoZoneFixtures.local(local);
    ZoneOffsetTransition change = set.rules().getTransition(time);
    if (rule == Rule.GAP_END && change != null && change.isGap()) {
      return change.toEpochSecond() * MICROS;
    }
    if (set.ids().isEmpty()) {
      // Made-up rules have no zone id to call the methods below with.
      boolean keeps = rule == Rule.KEPT && change != null && change.isOverlap()
          && change.getOffsetAfter().equals(offset(kept));
      ZoneOffset offset = change == null ? set.rules().getOffset(time)
          : keeps ? change.getOffsetAfter() : change.getOffsetBefore();
      return local - offset.getTotalSeconds() * MICROS;
    }
    ZoneId zone = ZoneId.of(set.id());
    ZonedDateTime zoned = rule == Rule.KEPT
        ? ZonedDateTime.ofLocal(time, zone, offset(kept)) : time.atZone(zone);
    return VarkaChronoZoneFixtures.micros(zoned.toInstant());
  }

  /** Compares one local time, with the arguments of the day before it to the day after. */
  private static void compare(RuleSet set, VarkaChronoZoneChanges data, Rule rule, long local,
      long kept, long[] args, List<String> wrong) {
    data.toInstantArgs(rule, local - DAY, local + DAY, STEPS, args, 0);
    long got = instant(rule, args, local, kept);
    long expected = expected(set, rule, local, kept);
    if (got != expected) {
      wrong.add(rule + " at " + local + (rule == Rule.KEPT ? " kept " + kept : "")
          + " expected " + expected + " got " + got);
    }
  }

  /**
   * The offsets worth keeping at change {@code r}: its two, one that is neither, and two values
   * that are no offset of java.time, one of them next to the offset after.
   */
  private static long[] keptAt(VarkaChronoZoneChanges data, long r, Rule rule) {
    long before = data.secondsOf(r) * MICROS;
    if (rule != Rule.KEPT) {
      return new long[] {before};
    }
    long after = data.secondsOf(r + 1) * MICROS;
    return new long[] {before, after, before + (before > 17 * HOUR ? -HOUR : HOUR), after + 1,
        19 * HOUR};
  }

  /** Every edge of the window of change {@code r}, and its middle. */
  private static void aroundWindow(RuleSet set, VarkaChronoZoneChanges data, Rule rule, long r,
      long[] args, List<String> wrong) {
    long lo = data.loOf(r);
    long hi = data.hiOf(r);
    for (long kept : keptAt(data, r, rule)) {
      for (long local : new long[] {lo - MICROS, lo - 1, lo, lo + 1, lo + (hi - lo) / 2, hi - 1,
          hi, hi + 1, hi + MICROS}) {
        compare(set, data, rule, local, kept, args, wrong);
      }
    }
  }

  private static void atEveryWindow(Rule rule) {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      long[] args = new long[1 + 4 * STEPS];
      for (int r = 0; r < data.size(); r++) {
        aroundWindow(set, data, rule, r, args, wrong);
      }
    });
  }

  // ---------------------------------------------------------------------------------------------

  @Test
  @DisplayName("each window is a gap or an overlap as java.time has it")
  void windowsAreGapsAndOverlaps() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      ZoneRules rules = set.rules();
      VarkaChronoZoneChanges data = entry(set, wrong);
      for (int r = 0; r < data.size(); r++) {
        long delta = (data.secondsOf(r + 1) - data.secondsOf(r)) * MICROS;
        long lo = data.loOf(r);
        long hi = data.hiOf(r);
        if (hi - lo != Math.abs(delta)) {
          wrong.add("change " + r + " has the window " + lo + " to " + hi);
        }
        if (delta == 0) {
          continue;
        }
        for (long inside : new long[] {lo, hi - 1}) {
          LocalDateTime local = VarkaChronoZoneFixtures.local(inside);
          if (rules.getValidOffsets(local).size() != (delta > 0 ? 0 : 2)
              || rules.getTransition(local).toEpochSecond() * MICROS != data.atOf(r)) {
            wrong.add("inside the window of change " + r + " at " + local);
          }
        }
        // One window may start where another ends, and then that side is not outside both.
        boolean outsideBefore = r == 0 || data.hiOf(r - 1) < lo;
        boolean outsideAfter = r + 1 == data.size() || data.loOf(r + 1) > hi;
        if (outsideBefore
                && rules.getValidOffsets(VarkaChronoZoneFixtures.local(lo - 1)).size() != 1
            || outsideAfter
                && rules.getValidOffsets(VarkaChronoZoneFixtures.local(hi)).size() != 1) {
          wrong.add("beside the window of change " + r + ", " + lo + " to " + hi);
        }
      }
    });
  }

  @Test
  @DisplayName("the earlier offset at the edges of every window is LocalDateTime.atZone")
  void earlierIsAtZone() {
    atEveryWindow(Rule.EARLIER);
  }

  @Test
  @DisplayName("the kept offset at the edges of every window is ZonedDateTime.ofLocal")
  void keptIsOfLocal() {
    atEveryWindow(Rule.KEPT);
  }

  @Test
  @DisplayName("the gap's end is the change's instant in a gap, and LocalDate.atStartOfDay")
  void gapEndIsTheChange() {
    atEveryWindow(Rule.GAP_END);
    // The two midnights nearest to each window.
    var insideAGap = new AtomicInteger();
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.sets(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      ZoneId zone = ZoneId.of(set.id());
      long[] args = new long[1 + 3 * STEPS];
      for (int r = 0; r < data.size(); r++) {
        for (long near : new long[] {data.loOf(r), data.hiOf(r)}) {
          long midnight = Math.floorDiv(near, DAY) * DAY;
          data.toInstantArgs(Rule.GAP_END, midnight, midnight, STEPS, args, 0);
          long expected = VarkaChronoZoneFixtures.micros(VarkaChronoZoneFixtures.local(midnight)
              .toLocalDate().atStartOfDay(zone).toInstant());
          if (instant(Rule.GAP_END, args, midnight, 0) != expected) {
            wrong.add("the day that starts at " + midnight);
          }
          boolean gap = data.secondsOf(r + 1) > data.secondsOf(r);
          insideAGap.addAndGet(
              gap && data.loOf(r) < midnight && midnight < data.hiOf(r) ? 1 : 0);
        }
      }
    });
    System.out.println("midnights strictly inside a gap: " + insideAGap);
    assertTrue(insideAGap.get() > 0, "no midnight is strictly inside a gap");
  }

  @Test
  @DisplayName("the three rules in later cycles and in far years are java.time's")
  void laterCyclesAndFarTimes() {
    // 0001-01-01, 1582-10-15 and the end of the year 9999.
    long[] far = {-62_135_596_800_000_000L, -12_219_292_800_000_000L, 253_402_300_799_999_999L};
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      long[] args = new long[1 + 4 * STEPS];
      for (Rule rule : Rule.values()) {
        for (long r = data.size() - data.block(); r < data.size(); r++) {
          for (long cycles : new long[] {1, 10, 700}) {
            aroundWindow(set, data, rule, r + cycles * data.block(), args, wrong);
          }
        }
        for (long local : far) {
          compare(set, data, rule, local, 0, args, wrong);
        }
      }
    });
  }

  @Test
  @DisplayName("20000 random local times a set under the three rules are java.time's")
  void randomLocalTimes() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      SplittableRandom random = random(set);
      long[] args = new long[1 + 4 * STEPS];
      for (int i = 0; i < 20_000; i++) {
        long local = random.nextLong(YEAR_1800, YEAR_2500);
        long kept = data.offsetSecondsAt(local) * MICROS;
        if (i % 2 == 0 && data.size() > 0) {
          int r = random.nextInt(data.size());
          local = random.nextLong(data.loOf(r) - 3 * HOUR, data.hiOf(r) + 3 * HOUR);
          kept = data.secondsOf(r + random.nextInt(2)) * MICROS;
        }
        compare(set, data, Rule.values()[i / 2 % 3], local, kept, args, wrong);
      }
    });
  }

  @Test
  @DisplayName("a local range within 36 hours of an end of a long has no arguments")
  void endsOfALong() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      long[] args = new long[1 + 2 * STEPS];
      for (long[] range : new long[][] {{0, END + 1}, {START - 1, 0}, {END + 1, END + 1},
          {Long.MIN_VALUE, Long.MAX_VALUE}}) {
        assertEquals(VarkaChronoZoneChanges.MANY, data.localChanges(range[0], range[1]));
        String refusal = assertThrows(IllegalArgumentException.class, () -> data.toInstantArgs(
            Rule.EARLIER, range[0], range[1], STEPS, args, 0)).getMessage();
        assertTrue(refusal.contains("a local range within 36 hours of an end of a long"), refusal);
      }
      for (long local : new long[] {START, END}) {
        data.toInstantArgs(Rule.EARLIER, local, local, STEPS, args, 0);
        if (data.localChanges(local, local) > 1
            || instant(Rule.EARLIER, args, local, 0) != expected(set, Rule.EARLIER, local, 0)) {
          wrong.add("at the local time " + local);
        }
      }
    });
  }

  @Test
  @DisplayName("a zone with a window within 36 hours of the end of a long is not served")
  void windowsNearTheEnd() {
    // A gap of an hour that ends 36 hours before the greatest long, and one an hour later.
    ZoneRules rules = VarkaChronoZoneFixtures.gapBeforeTheEnd(38);
    var data = VarkaChronoZoneChanges.build(rules);
    assertTrue(data.served(), data.check().failure());
    var set = new RuleSet(0, "made-up/gap-before-the-end", rules, List.of());
    long[] args = new long[1 + 2 * STEPS];
    for (long local = data.hiOf(1) - 2; local <= data.hiOf(1); local++) {
      data.toInstantArgs(Rule.EARLIER, local, local, STEPS, args, 0);
      assertEquals(
          expected(set, Rule.EARLIER, local, 0), instant(Rule.EARLIER, args, local, 0));
    }
    for (int hours : new int[] {37, 1, 0}) {
      var near = VarkaChronoZoneChanges.build(VarkaChronoZoneFixtures.gapBeforeTheEnd(hours));
      assertFalse(near.served());
      assertEquals("a change outside a long of microseconds", near.check().failure());
    }
  }

  /** The changes whose windows meet the range, by java.time's own walk. */
  private static int walk(ZoneRules rules, long least, long greatest) {
    int count = 0;
    long until = greatest + 2 * VarkaChronoZoneChanges.MAX_OFFSET_MICROS;
    var next = rules.nextTransition(Instant.ofEpochSecond(
        Math.floorDiv(least, MICROS) - 2 * VarkaChronoZoneChanges.MAX_OFFSET_MICROS / MICROS));
    while (next != null && next.toEpochSecond() <= Math.floorDiv(until, MICROS)
        && count < VarkaChronoZoneChanges.MANY) {
      long one = next.getDateTimeBefore().toEpochSecond(ZoneOffset.UTC) * MICROS;
      long other = next.getDateTimeAfter().toEpochSecond(ZoneOffset.UTC) * MICROS;
      count += Math.max(one, other) > least && Math.min(one, other) <= greatest ? 1 : 0;
      next = rules.nextTransition(next.getInstant());
    }
    return greatest < least ? 0 : count;
  }

  @Test
  @DisplayName("localChanges counts the windows that a range touches")
  void localChangesCountsTheWindows() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      SplittableRandom random = random(set);
      var ranges = new ArrayList<long[]>();
      for (int i = 0; i < 200; i++) {
        ranges.add(new long[] {
            random.nextLong(YEAR_1800, YEAR_2500), random.nextLong(YEAR_1800, YEAR_2500)});
      }
      for (int i = 0; i < 20 && data.size() > 0; i++) {
        int r = random.nextInt(data.size());
        long lo = data.loOf(r);
        long hi = data.hiOf(r);
        ranges.addAll(List.of(new long[] {lo, lo}, new long[] {lo - 1, lo - 1},
            new long[] {hi, hi}, new long[] {hi - 1, hi - 1}, new long[] {hi, lo}));
      }
      for (long[] range : ranges) {
        int expected = walk(set.rules(), range[0], range[1]);
        int got = data.localChanges(range[0], range[1]);
        if (got != expected) {
          wrong.add(Arrays.toString(range) + " expected " + expected + " got " + got);
        }
      }
    });
  }

  @Test
  @DisplayName("toInstantArgs writes its numbers in their order, pads, and refuses too few steps")
  void argumentsInTheirOrder() {
    var data = VarkaChronoZoneChanges.build(ZoneId.of("America/Los_Angeles").getRules());
    // The local year 2025: a gap from 02:00 on 9 March and an overlap from 01:00 on 2 November.
    long least = 1_735_689_600_000_000L;
    long greatest = 1_767_139_200_000_000L;
    long none = Long.MAX_VALUE;
    long march2 = 1_741_485_600_000_000L;
    long march3 = march2 + HOUR;
    long november1 = 1_762_045_200_000_000L;
    long november2 = november1 + HOUR;
    assertEquals(2, data.localChanges(least, greatest));
    Map<Rule, long[]> expected = Map.of(
        Rule.EARLIER, new long[] {-8 * HOUR, march3, HOUR, november2, -HOUR, none, 0},
        Rule.GAP_END, new long[] {-8 * HOUR, march3, march2, HOUR,
            november2, november2, -HOUR, none, none, 0},
        Rule.KEPT, new long[] {-8 * HOUR, march3, march3, -7 * HOUR, HOUR,
            november2, november1, -8 * HOUR, -HOUR, none, none, 0, 0});
    expected.forEach((rule, numbers) -> {
      long[] framed = new long[numbers.length + 3];
      Arrays.fill(framed, -1);
      System.arraycopy(numbers, 0, framed, 2, numbers.length);
      long[] args = new long[framed.length];
      Arrays.fill(args, -1);
      data.toInstantArgs(rule, least, greatest, 3, args, 2);
      assertArrayEquals(framed, args, rule.name());
      assertThrows(IllegalArgumentException.class,
          () -> data.toInstantArgs(rule, least, greatest, 1, args, 2));
    });
  }

  @Test
  @DisplayName("toInstantArgs refuses a range of more changes than the cap of localChanges")
  void argsRefuseMoreChangesThanMany() {
    var data = VarkaChronoZoneChanges.build(VarkaChronoZoneFixtures.threeRules());
    int many = VarkaChronoZoneChanges.MANY;
    assertEquals(many, data.localChanges(0, END));
    assertThrows(IllegalArgumentException.class,
        () -> data.toInstantArgs(Rule.EARLIER, 0, END, many, new long[1 + 2 * many], 0));
  }

  /** The instant from which every offset is a multiple of {@code grain}, by java.time alone. */
  private static long wholeFrom(ZoneRules rules, int grain) {
    List<ZoneOffsetTransition> stored = rules.getTransitions();
    if (stored.isEmpty()) {
      boolean whole = rules.getOffset(Instant.EPOCH).getTotalSeconds() % grain == 0;
      return whole ? Long.MIN_VALUE : Long.MAX_VALUE;
    }
    boolean wholeRules = rules.getTransitionRules().stream()
        .flatMap(rule -> Stream.of(rule.getOffsetBefore(), rule.getOffsetAfter()))
        .allMatch(offset -> offset.getTotalSeconds() % grain == 0);
    if (!wholeRules || stored.getLast().getOffsetAfter().getTotalSeconds() % grain != 0) {
      return Long.MAX_VALUE;
    }
    for (ZoneOffsetTransition change : stored.reversed()) {
      if (change.getOffsetBefore().getTotalSeconds() % grain != 0) {
        return change.toEpochSecond() * MICROS;
      }
    }
    return Long.MIN_VALUE;
  }

  @Test
  @DisplayName("offsets are whole minutes and hours from the change that ends the last odd one")
  void wholeMinutesAndHours() {
    var last = new ConcurrentSkipListMap<Long, String>();
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      long minutes = wholeFrom(set.rules(), 60);
      if (data.wholeMinutesFrom() != minutes) {
        wrong.add("whole minutes from " + data.wholeMinutesFrom() + " expected " + minutes);
      }
      long hours = wholeFrom(set.rules(), 3600);
      if (data.wholeHoursFrom() != hours) {
        wrong.add("whole hours from " + data.wholeHoursFrom() + " expected " + hours);
      }
      last.put(minutes, set.id());
    });
    // The rules of odd-rules are odd in every year, though the last offset held is whole.
    assertEquals("made-up/odd-rules", last.get(Long.MAX_VALUE));
    var latest = last.lowerEntry(Long.MAX_VALUE);
    System.out.println("whole minutes from: " + latest.getKey() + " (" + latest.getValue() + ")");
  }

  @Test
  @DisplayName("changesAt and changeOffsets give the changes of 1900 to 2100, and of any range")
  void changesOfTheTable() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      var changes = new ArrayList<Long>();
      var offsets = new ArrayList<Integer>();
      offsets.add(VarkaChronoZoneFixtures.javaOffset(set.rules(), YEAR_1900 - 1));
      var next = set.rules().nextTransition(Instant.ofEpochSecond(YEAR_1900 / MICROS - 1));
      while (next != null && next.toEpochSecond() < YEAR_2100 / MICROS) {
        changes.add(next.toEpochSecond() * MICROS);
        offsets.add(next.getOffsetAfter().getTotalSeconds());
        next = set.rules().nextTransition(next.getInstant());
      }
      if (!Arrays.equals(data.changesAt(YEAR_1900, YEAR_2100),
          changes.stream().mapToLong(Long::longValue).toArray())) {
        wrong.add("the changes of 1900 to 2100");
      }
      if (!Arrays.equals(data.changeOffsets(YEAR_1900, YEAR_2100),
          offsets.stream().mapToInt(Integer::intValue).toArray())) {
        wrong.add("the offsets of 1900 to 2100");
      }
      long least = Long.MIN_VALUE;
      int first = VarkaChronoZoneFixtures.javaOffset(set.rules(), least);
      if (data.changesAt(least, least + 1).length != 0
          || !Arrays.equals(data.changeOffsets(least, least + 1), new int[] {first})
          || data.changesAt(YEAR_2100, YEAR_1900).length != 0) {
        wrong.add("a range with no change");
      }
      for (int r = 0; r < data.size(); r++) {
        long at = data.atOf(r);
        if (!Arrays.equals(data.changesAt(at, at + 1), new long[] {at})
            || data.changesAt(at - 1, at).length != 0) {
          wrong.add("a range that starts or ends at the change of " + at);
        }
      }
    });
  }

  @Test
  @DisplayName("memo builds its array once, for eight threads that ask together too")
  void memoBuildsOnce() throws Exception {
    ZoneRules rules = ZoneId.of("Europe/Podgorica").getRules();
    var shared = VarkaChronoZoneChanges.build(rules);
    var built = new AtomicInteger();
    var start = new CountDownLatch(1);
    Callable<long[]> ask = () -> {
      start.await();
      return shared.memo(data -> {
        built.incrementAndGet();
        try {
          // Long enough for the other threads to ask before the array is there.
          Thread.sleep(50);
        } catch (InterruptedException e) {
          throw new IllegalStateException(e);
        }
        return new long[] {data.size()};
      });
    };
    try (var threads = Executors.newFixedThreadPool(8)) {
      var asked = new ArrayList<Future<long[]>>();
      for (int i = 0; i < 8; i++) {
        asked.add(threads.submit(ask));
      }
      start.countDown();
      for (Future<long[]> one : asked) {
        assertSame(asked.getFirst().get(), one.get());
      }
    }
    assertEquals(1, built.get());
    assertArrayEquals(new long[] {shared.size()}, shared.memo(data -> new long[0]));

    // An empty array is kept as any other: it says that the zone has none.
    var other = VarkaChronoZoneChanges.build(rules);
    Function<VarkaChronoZoneChanges, long[]> none = data -> new long[0];
    long[] empty = other.memo(none);
    assertEquals(0, empty.length);
    assertSame(empty, other.memo(none));
    assertEquals("memo", assertThrows(NullPointerException.class,
        () -> VarkaChronoZoneChanges.build(rules).memo(data -> null)).getMessage());
  }
}
