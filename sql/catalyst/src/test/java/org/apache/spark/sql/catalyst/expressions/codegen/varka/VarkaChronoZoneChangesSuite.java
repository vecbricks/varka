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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneFixtures.RuleSet;

/**
 * {@link VarkaChronoZoneChanges} on the instant line against {@code java.time}, over every zone of
 * the running JVM and the made-up rules of {@link VarkaChronoZoneFixtures}.
 */
@VarkaSuite
public final class VarkaChronoZoneChangesSuite {

  private static final long MICROS = 1_000_000L;
  private static final long YEAR_1800 = -5_364_662_400L * MICROS;
  private static final long YEAR_2500 = 16_725_225_600L * MICROS;
  private static final long TEN_YEARS = 315_360_000L * MICROS;

  /** The set's own draws, the same in any order of the parallel walk. */
  private static SplittableRandom random(RuleSet set) {
    return new SplittableRandom(VarkaChronoZoneFixtures.seed() + set.index());
  }

  /** From before the zone's first change; random instants are drawn from here to 2500. */
  private static long domainStart(VarkaChronoZoneChanges data) {
    return data.size() == 0 ? YEAR_1800 : Math.min(YEAR_1800, data.atOf(0) - TEN_YEARS);
  }

  /** The set's entry. A refused one still answers lookups, so each sweep looks at served(). */
  private static VarkaChronoZoneChanges entry(RuleSet set, List<String> wrong) {
    var data = VarkaChronoZoneChanges.build(set.rules());
    if (!data.served()) {
      wrong.add(data.check().failure());
    }
    return data;
  }

  /** Adds a line to {@code wrong} if the entry's offset is not java.time's. */
  private static void compare(
      RuleSet set, VarkaChronoZoneChanges data, long instant, List<String> wrong) {
    int expected = VarkaChronoZoneFixtures.javaOffset(set.rules(), instant);
    int got = data.offsetSecondsAt(instant);
    if (got != expected) {
      wrong.add("at " + instant + " expected " + expected + " got " + got);
    }
  }

  @Test
  @DisplayName("every set of rules of this JVM builds and equals java.time")
  void everyZoneIsServed() {
    var changes = new AtomicLong();
    var compared = new AtomicLong();
    var equal = new AtomicLong();
    var closest = new ConcurrentSkipListMap<Long, String>();
    List<RuleSet> sets = VarkaChronoZoneFixtures.sets();
    VarkaChronoZoneFixtures.eachSet(sets, (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      VarkaChronoZoneChanges.Check check = data.check();
      if (check.stored() + check.ruleChanges() != data.size()) {
        wrong.add(check.toString());
      }
      changes.addAndGet(data.size());
      compared.addAndGet(check.compared());
      closest.put(check.closestWindowsSeconds(), set.id());
      equal.addAndGet(set.rules().getTransitions().stream()
          .filter(change -> change.getOffsetBefore().equals(change.getOffsetAfter())).count());
    });
    int ids = sets.stream().mapToInt(set -> set.ids().size()).sum();
    assertEquals(ZoneId.getAvailableZoneIds().size(), ids);
    System.out.println("checked: " + sets.size() + " sets of rules for " + ids + " zone ids, "
        + "tzdata " + VarkaChronoZoneFixtures.tzdata() + ", " + changes + " changes held, " + equal
        + " stored changes with equal offsets, " + compared + " lookups, closest windows "
        + closest.firstKey() + " s (" + closest.firstEntry().getValue() + ")");
  }

  @Test
  @DisplayName("the offset around each change is java.time's, and the row path's")
  void offsetAroundEachChange() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      for (int r = 0; r < data.size(); r++) {
        long at = data.atOf(r);
        for (long x : new long[] {at - MICROS, at - 1, at, at + 1, at + MICROS}) {
          compare(set, data, x, wrong);
          // The call Spark's row path makes; made-up rules have no zone id to make it with.
          if (!set.ids().isEmpty()) {
            int row = Instant.ofEpochSecond(Math.floorDiv(x, MICROS)).atZone(ZoneId.of(set.id()))
                .getOffset().getTotalSeconds();
            if (data.offsetSecondsAt(x) != row) {
              wrong.add("at " + x + " the row path has " + row);
            }
          }
        }
      }
    });
  }

  @Test
  @DisplayName("the offset in the far past and at both ends of a long is java.time's")
  void offsetAtTheEnds() {
    // 0001-01-01, 1582-10-15, the end of the year 9999, and 18 hours from the greatest long.
    long[] instants = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -62_135_596_800_000_000L,
        -12_219_292_800_000_000L, 253_402_300_799_999_999L, 253_402_300_800_000_000L,
        Long.MAX_VALUE - 64_800 * MICROS, Long.MAX_VALUE};
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      for (long instant : instants) {
        compare(set, data, instant, wrong);
      }
      compare(set, data, data.size() == 0 ? 0 : data.atOf(0) - 1, wrong);
    });
  }

  @Test
  @DisplayName("the offset at a rule's change, up to the last cycle of a long, is java.time's")
  void offsetInLaterCycles() {
    var withRules = new AtomicInteger();
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      if (data.block() > 0 && !set.ids().isEmpty()) {
        withRules.incrementAndGet();
      }
      for (int r = data.size() - data.block(); r < data.size(); r++) {
        long last = (Long.MAX_VALUE - data.atOf(r)) / VarkaChronoZoneChanges.CYCLE_MICROS;
        for (long cycles : new long[] {1, 2, 10, 100, 700, last}) {
          long at = data.atOf(r) + cycles * VarkaChronoZoneChanges.CYCLE_MICROS;
          compare(set, data, at - 1, wrong);
          compare(set, data, at, wrong);
          if (data.atOf(r + cycles * data.block()) != at) {
            wrong.add("change " + r + ", " + cycles + " cycles on");
          }
        }
      }
    });
    assertTrue(withRules.get() > 0, "no zone of this JVM has yearly rules");
  }

  @Test
  @DisplayName("the offset at 25000 random instants a set is java.time's")
  void offsetAtRandomInstants() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      SplittableRandom random = random(set);
      long start = domainStart(data);
      for (int i = 0; i < 25_000; i++) {
        compare(set, data,
            i < 20_000 ? random.nextLong(start, YEAR_2500) : random.nextLong(), wrong);
      }
    });
  }

  @Test
  @DisplayName("every second for two hours either side of each change of 2026 to 2040 agrees")
  void everySecondAroundTheNextYears() {
    long from = Instant.parse("2026-01-01T00:00:00Z").getEpochSecond() * MICROS;
    long until = Instant.parse("2041-01-01T00:00:00Z").getEpochSecond() * MICROS;
    var byRule = new AtomicInteger();
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.sets(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      for (long r = data.rank(from - 1); r < data.rank(until - 1); r++) {
        byRule.addAndGet(data.block() > 0 ? 1 : 0);
        for (long s = -7200; s <= 7200; s++) {
          compare(set, data, data.atOf(r) + s * MICROS, wrong);
        }
      }
    });
    assertTrue(byRule.get() > 0, "no zone changes by a rule");
  }

  /** The changes after {@code least} and to {@code greatest} by java.time's own walk. */
  private static int walk(ZoneRules rules, long least, long greatest) {
    int count = 0;
    var next = rules.nextTransition(Instant.ofEpochSecond(Math.floorDiv(least, MICROS)));
    while (next != null && next.toEpochSecond() <= Math.floorDiv(greatest, MICROS)
        && count < VarkaChronoZoneChanges.MANY) {
      count++;
      next = rules.nextTransition(next.getInstant());
    }
    return count;
  }

  @Test
  @DisplayName("changes counts a change at the greatest instant and not one at the least")
  void changesCountsTheRange() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      SplittableRandom random = random(set);
      long start = domainStart(data);
      var ranges = new ArrayList<long[]>();
      ranges.add(new long[] {Long.MIN_VALUE, Long.MAX_VALUE});
      for (int i = 0; i < 200; i++) {
        ranges.add(new long[] {
            random.nextLong(start, YEAR_2500), random.nextLong(start, YEAR_2500)});
      }
      for (int i = 0; i < 20; i++) {
        long t = data.size() == 0 ? 0 : data.atOf(random.nextInt(data.size()));
        ranges.addAll(List.of(new long[] {t, t}, new long[] {t - 1, t}, new long[] {t, t + 1},
            new long[] {t + 1, t}));
      }
      for (long[] range : ranges) {
        int expected = range[1] <= range[0] ? 0 : walk(set.rules(), range[0], range[1]);
        int got = data.changes(range[0], range[1]);
        if (got != expected) {
          wrong.add(Arrays.toString(range) + " expected " + expected + " got " + got);
        }
      }
    });
  }

  /** The local time of {@code x} by the arguments, as a kernel works it out. */
  private static long local(long[] args, int first, int steps, long x) {
    long local = x + args[first];
    for (int i = 0; i < steps; i++) {
      local += x >= args[first + 1 + 2 * i] ? args[first + 2 + 2 * i] : 0;
    }
    return local;
  }

  @Test
  @DisplayName("toLocalArgs writes the steps and the padding, and they give java.time's local time")
  void argsGiveTheLocalTime() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.withMadeUp(), (set, wrong) -> {
      VarkaChronoZoneChanges data = entry(set, wrong);
      SplittableRandom random = random(set);
      for (int draw = 0; draw < 20 && data.size() > 0; draw++) {
        int r = random.nextInt(data.size());
        long at = data.atOf(r);
        argsOfRange(set, data, at, at + 1, 0, wrong);
        for (int k : new int[] {1, 2, 8}) {
          if (data.block() > 0 || r + k <= data.size()) {
            argsOfRange(set, data, at - 1, data.atOf(r + k - 1), k, wrong);
          }
        }
        // An inverted range is an empty one.
        argsOfRange(set, data, at + 5, at - 5, 0, wrong);
      }
    });
  }

  /** Checks the arguments of a range that holds exactly {@code k} changes. */
  private static void argsOfRange(RuleSet set, VarkaChronoZoneChanges data, long least,
      long greatest, int k, List<String> wrong) {
    int first = 3;
    int steps = 8;
    long[] args = new long[first + 1 + 2 * steps + 3];
    Arrays.fill(args, -1);
    data.toLocalArgs(least, greatest, steps, args, first);
    var points = new ArrayList<Long>(List.of(least, Math.max(least, greatest)));
    for (int i = 0; i < k; i++) {
      long at = args[first + 1 + 2 * i];
      points.addAll(List.of(at - 1, at, Math.min(at + 1, greatest)));
    }
    for (long x : points) {
      long expected = x + VarkaChronoZoneFixtures.javaOffset(set.rules(), x) * MICROS;
      if (local(args, first, steps, x) != expected) {
        wrong.add("local time at " + x + " of " + k + " changes from " + least);
      }
    }
    for (int i = 0; i < args.length; i++) {
      boolean outside = i < first || i > first + 2 * steps;
      boolean padding = i > first + 2 * k && !outside;
      long expected = outside ? -1 : (i - first) % 2 == 1 ? Long.MAX_VALUE : 0;
      if ((outside || padding) && args[i] != expected) {
        wrong.add("argument " + i + " of " + k + " changes is " + args[i]);
      }
    }
    if (k > 0) {
      assertThrows(IllegalArgumentException.class,
          () -> data.toLocalArgs(least, greatest, k - 1, args, first));
    }
  }

  @Test
  @DisplayName("toLocalArgs refuses a range of more changes than the cap of changes")
  void argsRefuseMoreChangesThanMany() {
    var data = VarkaChronoZoneChanges.build(VarkaChronoZoneFixtures.threeRules());
    int many = VarkaChronoZoneChanges.MANY;
    assertEquals(many, data.changes(0, Long.MAX_VALUE));
    assertThrows(IllegalArgumentException.class,
        () -> data.toLocalArgs(0, Long.MAX_VALUE, many, new long[1 + 2 * many], 0));
  }

  @Test
  @DisplayName("the check counts the gaps, the overlaps and the lookups")
  void theCheckCounts() {
    // One stored change, none left of its year, and 400 years of three: two gaps and an overlap.
    VarkaChronoZoneChanges.Check check =
        VarkaChronoZoneChanges.build(VarkaChronoZoneFixtures.threeRules()).check();
    // The closest two windows are June's, a gap to 03:00 on the first Sunday, and March's before
    // it, a gap to 03:00 on the last: nine weeks less an hour in the years that have no tenth.
    long closest = (9 * 7 * 24 - 1) * 3600;
    // Looked up twice each: on the instant line the changes, the next cycle's first and 401 years'
    // starts; on the local line both ends of each window, a year more, and the three rules' own
    // changes of 1990, which the entry leaves out.
    int lookups = 2 * (1202 + 401) + 2 * (2 * 1202 + 402 + 2 * 3);
    assertEquals(new VarkaChronoZoneChanges.Check(
        1, 1200, 800, 401, closest, lookups, null), check);

    // A change to the offset already in force is neither, and only a refused entry has one.
    VarkaChronoZoneChanges.Check repeated =
        VarkaChronoZoneChanges.build(VarkaChronoZoneFixtures.repeatedChange()).check();
    assertEquals(400, repeated.gaps());
    assertEquals(401, repeated.overlaps());
  }

  /** The build throws nothing, and gives {@code reason} for not serving the rules. */
  private static void assertRefused(ZoneRules rules, String reason) {
    var data = VarkaChronoZoneChanges.build(rules);
    assertFalse(data.served(), reason);
    assertTrue(data.check().failure().startsWith(reason), data.check().failure());
  }

  @Test
  @DisplayName("rules that the layout cannot hold are not served, each with its reason")
  void refusesWhatItCannotHold() {
    // The premise: java.time reads this instant in the year before, so not the rule's change.
    assertEquals(-3600, VarkaChronoZoneFixtures.javaOffset(VarkaChronoZoneFixtures.outOfYear(),
        Instant.parse("2001-01-01T00:00:00Z").getEpochSecond() * MICROS));
    assertRefused(VarkaChronoZoneFixtures.outOfYear(), "java.time differs at instant");
    assertRefused(VarkaChronoZoneFixtures.outOfOrder(), "changes out of order");
    assertRefused(VarkaChronoZoneFixtures.twiceAtOnce(), "changes out of order");
    String chain = "a change's offset before is not the offset in force";
    assertRefused(VarkaChronoZoneFixtures.brokenChain(), chain);
    assertRefused(VarkaChronoZoneFixtures.repeatedChange(), chain);
    assertRefused(VarkaChronoZoneFixtures.gapAtTheEndOfTheYear(),
        "a rule change outside its cycle at");
    assertRefused(VarkaChronoZoneFixtures.leapDayRule(), "java.time threw DateTimeException");
    assertEquals("rules", assertThrows(NullPointerException.class,
        () -> VarkaChronoZoneChanges.build(null)).getMessage());
  }

  @Test
  @DisplayName("rules whose changes or first cycle pass the end of a long are not served")
  void refusesWhatALongCannotHold() {
    String reason = "a change outside a long of microseconds";
    assertRefused(VarkaChronoZoneFixtures.tooFar(), reason);
    assertRefused(VarkaChronoZoneFixtures.threeRulesAfter(294_000), reason);
    // The greatest long is in January of 294247. The cycle of the first rules ends as that year
    // starts, and the change after it, which the build compares too, is past the long.
    assertRefused(VarkaChronoZoneFixtures.threeRulesAfter(293_846), reason);
    // A year earlier all fit. After the rules of year -1000 the greatest long is more than 2^63
    // microseconds past the cycle.
    for (int year : new int[] {293_845, -1000}) {
      ZoneRules rules = VarkaChronoZoneFixtures.threeRulesAfter(year);
      var data = VarkaChronoZoneChanges.build(rules);
      assertTrue(data.served(), data.check().failure());
      assertEquals(VarkaChronoZoneFixtures.javaOffset(rules, Long.MAX_VALUE),
          data.offsetSecondsAt(Long.MAX_VALUE));
    }
  }

  @Test
  @DisplayName("a zone with no change is served, and is fixed only if java.time says so")
  void zonesWithNoChange() {
    long[] instants = {Long.MIN_VALUE, 0, 1_751_328_000_000_000L, 1_893_456_000_000_000L,
        Long.MAX_VALUE};
    // The premise: java.time does not read rules that follow no stored change.
    assertEquals(20_700, VarkaChronoZoneFixtures.javaOffset(VarkaChronoZoneFixtures.rulesOnly(),
        Instant.parse("2030-07-01T00:00:00Z").getEpochSecond() * MICROS));
    for (ZoneRules rules : List.of(
        VarkaChronoZoneFixtures.standardOnly(), VarkaChronoZoneFixtures.rulesOnly())) {
      var data = VarkaChronoZoneChanges.build(rules);
      assertTrue(data.served() && !data.fixed());
      assertEquals(0, data.size() + data.block());
      for (long instant : instants) {
        assertEquals(
            VarkaChronoZoneFixtures.javaOffset(rules, instant), data.offsetSecondsAt(instant));
      }
    }
    var fixed = VarkaChronoZoneChanges.build(ZoneOffset.ofHoursMinutes(5, 30).getRules());
    assertTrue(fixed.fixed() && fixed.served());
    assertEquals(0, fixed.changes(Long.MIN_VALUE, Long.MAX_VALUE));
    long[] args = new long[5];
    fixed.toLocalArgs(0, 1, 2, args, 0);
    assertArrayEquals(
        new long[] {19_800_000_000L, Long.MAX_VALUE, 0, Long.MAX_VALUE, 0}, args);
  }

  @Test
  @DisplayName("400 years are 146097 days, a whole number of weeks, and an entry holds one cycle")
  void cycleIsWholeWeeks() {
    assertEquals(146_097L * 86_400 * 1_000_000, VarkaChronoZoneChanges.CYCLE_MICROS);
    assertEquals(0, 146_097 % 7);
    assertEquals(146_097,
        LocalDate.of(2400, 1, 1).toEpochDay() - LocalDate.of(2000, 1, 1).toEpochDay());
    var data = VarkaChronoZoneChanges.build(VarkaChronoZoneFixtures.threeRules());
    assertEquals(1201, data.size());
    assertEquals(12 * 1201 + 4, data.bytes());
    // The stored change, July of 2000, and 400 years of two.
    assertEquals(802,
        VarkaChronoZoneChanges.build(VarkaChronoZoneFixtures.storedToNewYear()).size());
  }

  @Test
  @DisplayName("rules whose local times the layout cannot hold are not served, with the reason")
  void refusesWhatItCannotHoldForLocalTimes() {
    String shared = "two windows share a local time at ";
    assertRefused(VarkaChronoZoneFixtures.meetingWindows(), shared + "2000-03-26T01:00:00Z");
    assertRefused(VarkaChronoZoneFixtures.gapOverNewYear(),
        "java.time differs at local time 2001-01-01T00:");
    assertRefused(VarkaChronoZoneFixtures.ruleBeforeTheStoredChange(),
        "java.time differs at local time 2000-03-01T");

    // The premise: at the end of the first overlap java.time answers by the microsecond.
    ZoneRules overlaps = VarkaChronoZoneFixtures.overlapsThatShareTimes();
    LocalDateTime end = LocalDateTime.of(2020, 12, 11, 19, 15, 49);
    assertNotEquals(overlaps.getOffset(end), overlaps.getOffset(end.plusNanos(1000)));
    assertRefused(overlaps, shared + "2020-12-11T02:15:00Z");
  }

  @Test
  @DisplayName("rules that java.time reads for a part of a second alone are not served")
  void refusesARuleReadInsideASecond() {
    // The stored overlap ends at 08:00 and the rule's a second later. At both whole seconds
    // java.time has one offset, and between them two.
    ZoneRules rules = VarkaChronoZoneFixtures.ruleBeforeTheStoredChange(LocalTime.of(8, 0, 1));
    LocalDateTime end = LocalDateTime.of(2000, 3, 1, 8, 0);
    assertEquals(1, rules.getValidOffsets(end).size());
    assertEquals(2, rules.getValidOffsets(end.plusNanos(1000)).size());
    assertEquals(1, rules.getValidOffsets(end.plusSeconds(1)).size());
    assertRefused(rules, "java.time differs at local time 2000-03-01T08:00:00.999999");
  }
}
