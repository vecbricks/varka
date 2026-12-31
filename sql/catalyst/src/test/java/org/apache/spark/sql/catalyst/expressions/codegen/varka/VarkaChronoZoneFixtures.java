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

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Month;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneOffsetTransitionRule;
import java.time.zone.ZoneOffsetTransitionRule.TimeDefinition;
import java.time.zone.ZoneRules;
import java.time.zone.ZoneRulesProvider;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.fail;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneChanges.Rule;

/**
 * The rules the zone suites test with: those of every zone of the running JVM, and made-up ones
 * for what no JDK's data holds. The expected answers are {@code java.time}'s.
 */
final class VarkaChronoZoneFixtures {

  private static final ZoneOffset STD = ZoneOffset.ofHoursMinutes(5, 45);
  private static final ZoneOffset DST = ZoneOffset.ofHoursMinutes(6, 45);
  private static final ZoneOffset DOUBLE = ZoneOffset.ofHoursMinutes(7, 45);

  private static final ZoneOffsetTransitionRule MARCH =
      rule(Month.MARCH, -1, DayOfWeek.SUNDAY, 2, STD, DST);
  private static final ZoneOffsetTransitionRule JUNE =
      rule(Month.JUNE, 1, DayOfWeek.SUNDAY, 2, DST, DOUBLE);
  private static final ZoneOffsetTransitionRule OCTOBER =
      rule(Month.OCTOBER, -1, DayOfWeek.SUNDAY, 3, DOUBLE, STD);

  private VarkaChronoZoneFixtures() {}

  /** The zone ids that share one set of rules; {@code id} is the first of them. */
  record RuleSet(int index, String id, ZoneRules rules, List<String> ids) {}

  private static final List<RuleSet> SETS = readSets();

  /** Every distinct set of rules of the running JVM, in the order of its first id. */
  static List<RuleSet> sets() {
    return SETS;
  }

  private static List<RuleSet> readSets() {
    var byRules = new LinkedHashMap<ZoneRules, List<String>>();
    ZoneId.getAvailableZoneIds().stream().sorted().forEach(id ->
        byRules.computeIfAbsent(ZoneId.of(id).getRules(), rules -> new ArrayList<>()).add(id));
    var sets = new ArrayList<RuleSet>();
    byRules.forEach((rules, ids) ->
        sets.add(new RuleSet(sets.size(), ids.getFirst(), rules, List.copyOf(ids))));
    return List.copyOf(sets);
  }

  /** The JVM's sets of rules, and the made-up ones that are served. */
  static List<RuleSet> withMadeUp() {
    var sets = new ArrayList<>(sets());
    sets.add(new RuleSet(sets.size(), "made-up/three-rules", threeRules(), List.of()));
    sets.add(new RuleSet(sets.size(), "made-up/new-year-rules", newYearRules(), List.of()));
    sets.add(new RuleSet(sets.size(), "made-up/stored-to-new-year", storedToNewYear(), List.of()));
    sets.add(new RuleSet(sets.size(), "made-up/standard-only", standardOnly(), List.of()));
    sets.add(new RuleSet(sets.size(), "made-up/touching-windows", touchingWindows(), List.of()));
    sets.add(new RuleSet(sets.size(), "made-up/changes-of-one-day", changesOfOneDay(), List.of()));
    sets.add(new RuleSet(sets.size(), "made-up/odd-rules", oddRules(), List.of()));
    return sets;
  }

  /** A yearly rule at a wall-clock hour, of a day of the month or a day of the week from it. */
  private static ZoneOffsetTransitionRule rule(Month month, int day, DayOfWeek dayOfWeek,
      int hour, ZoneOffset before, ZoneOffset after) {
    return ZoneOffsetTransitionRule.of(month, day, dayOfWeek, LocalTime.of(hour, 0), false,
        TimeDefinition.WALL, STD, before, after);
  }

  /** Rules read after one stored change, in October of {@code storedYear}. */
  private static ZoneRules yearly(int storedYear, ZoneOffsetTransitionRule... rules) {
    var stored = ZoneOffsetTransition.of(LocalDateTime.of(storedYear, 10, 28, 3, 0), DST, STD);
    return ZoneRules.of(STD, DST, List.of(), List.of(stored), List.of(rules));
  }

  // Rules the layout holds.

  /** Three changes a year, by day of week. */
  static ZoneRules threeRules() {
    return threeRulesAfter(1990);
  }

  /** The same three, after a stored change in October of {@code year}. */
  static ZoneRules threeRulesAfter(int year) {
    return yearly(year, MARCH, JUNE, OCTOBER);
  }

  /** A change at the first second of each year, which is where a cycle of the rules starts. */
  static ZoneRules newYearRules() {
    return yearly(1990, rule(Month.JANUARY, 1, null, 0, STD, DST),
        rule(Month.OCTOBER, -1, DayOfWeek.SUNDAY, 3, DST, STD));
  }

  /**
   * The last stored change ends at the first second of 2000 on the local line, so the rules are
   * read from 2000 on, where the first of them is that change again.
   */
  static ZoneRules storedToNewYear() {
    var stored = ZoneOffsetTransition.of(LocalDateTime.of(2000, 1, 1, 1, 0), DST, STD);
    return ZoneRules.of(STD, DST, List.of(), List.of(stored), List.of(
        rule(Month.JANUARY, 1, null, 1, DST, STD), rule(Month.JULY, 1, null, 2, STD, DST)));
  }

  /** The standard offset changes and the wall offset does not: not fixed, and no change. */
  static ZoneRules standardOnly() {
    ZoneOffset two = ZoneOffset.ofHours(2);
    var standard =
        ZoneOffsetTransition.of(LocalDateTime.of(2000, 1, 1, 0, 0), two, ZoneOffset.ofHours(3));
    return ZoneRules.of(two, two, List.of(standard), List.of(), List.of());
  }

  /** Yearly rules and no stored change, which java.time answers with the base offset alone. */
  static ZoneRules rulesOnly() {
    return ZoneRules.of(STD, STD, List.of(), List.of(), List.of(MARCH, JUNE, OCTOBER));
  }

  /**
   * A change at each New Year to an offset of one second more than an hour, and one back to whole
   * hours each July, which is the last of a cycle.
   */
  static ZoneRules oddRules() {
    ZoneOffset odd = ZoneOffset.ofTotalSeconds(3601);
    ZoneOffset two = ZoneOffset.ofHours(2);
    var stored = ZoneOffsetTransition.of(LocalDateTime.of(2000, 7, 1, 3, 0), odd, two);
    return ZoneRules.of(two, odd, List.of(), List.of(stored), List.of(
        rule(Month.JANUARY, 1, null, 5, two, odd), rule(Month.JULY, 1, null, 3, odd, two)));
  }

  /** A gap from 02:00 to 03:00, and an overlap from 03:00 to 04:00 of the same day. */
  static ZoneRules touchingWindows() {
    ZoneOffset utc = ZoneOffset.UTC;
    ZoneOffset one = ZoneOffset.ofHours(1);
    var gap = ZoneOffsetTransition.of(LocalDateTime.of(2000, 3, 26, 2, 0), utc, one);
    var back = ZoneOffsetTransition.of(LocalDateTime.of(2000, 3, 26, 4, 0), one, utc);
    return ZoneRules.of(utc, utc, List.of(), List.of(gap, back), List.of());
  }

  /** Two gaps and an overlap within a day, three times, two days apart. */
  static ZoneRules changesOfOneDay() {
    var changes = new ArrayList<ZoneOffsetTransition>();
    for (int i = 0; i < 3; i++) {
      ZoneOffset two = ZoneOffset.ofHours(2 - i);
      ZoneOffset three = ZoneOffset.ofHours(3 - i);
      LocalDateTime day = LocalDateTime.of(2000, 6, 1 + 2 * i, 0, 0);
      changes.add(ZoneOffsetTransition.of(day, ZoneOffset.ofHours(-i), two));
      changes.add(ZoneOffsetTransition.of(day.plusHours(3), two, three));
      changes.add(ZoneOffsetTransition.of(day.plusHours(20), three, ZoneOffset.ofHours(-1 - i)));
    }
    return ZoneRules.of(ZoneOffset.UTC, ZoneOffset.UTC, List.of(), changes, List.of());
  }

  /**
   * A gap from an hour to two hours after UTC, so many hours before the greatest long of
   * microseconds, and one from UTC to an hour a year before it.
   */
  static ZoneRules gapBeforeTheEnd(int hours) {
    ZoneOffset utc = ZoneOffset.UTC;
    ZoneOffset one = ZoneOffset.ofHours(1);
    LocalDateTime at =
        LocalDateTime.ofEpochSecond(Long.MAX_VALUE / 1_000_000L - hours * 3600L, 0, one);
    return ZoneRules.of(utc, utc, List.of(), List.of(
        ZoneOffsetTransition.of(at.minusYears(1), utc, one),
        ZoneOffsetTransition.of(at, one, ZoneOffset.ofHours(2))), List.of());
  }

  // Rules the layout must refuse.

  /** A change at UTC midnight of a year that java.time reads in the year before. */
  static ZoneRules outOfYear() {
    ZoneOffset std = ZoneOffset.ofHours(-1);
    ZoneOffset dst = ZoneOffset.UTC;
    var stored = ZoneOffsetTransition.of(LocalDateTime.of(2000, 7, 1, 0, 0), dst, std);
    return ZoneRules.of(std, dst, List.of(), List.of(stored), List.of(
        ZoneOffsetTransitionRule.of(Month.JANUARY, 1, null, LocalTime.MIDNIGHT, false,
            TimeDefinition.UTC, std, std, dst),
        ZoneOffsetTransitionRule.of(Month.JULY, 1, null, LocalTime.MIDNIGHT, false,
            TimeDefinition.UTC, std, dst, std)));
  }

  /** The three rules of {@link #threeRules}, latest in the year first. */
  static ZoneRules outOfOrder() {
    return yearly(1990, OCTOBER, JUNE, MARCH);
  }

  /** Two stored changes at one instant. */
  static ZoneRules twiceAtOnce() {
    ZoneOffset one = ZoneOffset.ofHours(1);
    var first = LocalDateTime.of(2000, 1, 1, 0, 0);
    return ZoneRules.of(ZoneOffset.UTC, ZoneOffset.UTC, List.of(), List.of(
        ZoneOffsetTransition.of(first, ZoneOffset.UTC, one),
        ZoneOffsetTransition.of(first.plusHours(1), one, ZoneOffset.ofHours(2))), List.of());
  }

  /** A rule that starts from another offset than the one before it left. */
  static ZoneRules brokenChain() {
    return yearly(1990, rule(Month.MARCH, -1, DayOfWeek.SUNDAY, 2, DOUBLE, DST), JUNE, OCTOBER);
  }

  /** Two rules in a row that end at the same offset, and only the first of them starts right. */
  static ZoneRules repeatedChange() {
    return yearly(1990, MARCH, rule(Month.JUNE, 1, DayOfWeek.SUNDAY, 2, STD, DST),
        rule(Month.OCTOBER, -1, DayOfWeek.SUNDAY, 3, DST, STD));
  }

  /** One change in the year 900,000, past a long of microseconds. */
  static ZoneRules tooFar() {
    var far = ZoneOffsetTransition.of(LocalDateTime.of(900_000, 1, 1, 0, 0), STD, DST);
    return ZoneRules.of(STD, STD, List.of(), List.of(far), List.of());
  }

  /** Yearly rules with a gap in the last night of the year, by a rule of 31 December. */
  private static ZoneRules yearEndGap(LocalTime time, boolean endOfDay) {
    var stored = ZoneOffsetTransition.of(LocalDateTime.of(2000, 6, 1, 3, 0), DST, STD);
    return ZoneRules.of(STD, DST, List.of(), List.of(stored), List.of(
        rule(Month.JUNE, 1, null, 3, DST, STD),
        ZoneOffsetTransitionRule.of(Month.DECEMBER, 31, null, time, endOfDay,
            TimeDefinition.WALL, STD, STD, DST)));
  }

  /** A gap from 24:00, whose change is the first second of the next cycle's year. */
  static ZoneRules gapAtTheEndOfTheYear() {
    return yearEndGap(LocalTime.MIDNIGHT, true);
  }

  /** A rule of 29 February, a day most years lack: java.time throws for them. */
  static ZoneRules leapDayRule() {
    return yearly(1990, rule(Month.FEBRUARY, 29, null, 2, STD, DST), JUNE, OCTOBER);
  }

  // Rules the layout could hold for instants, and refuses since it cannot for local times.

  /**
   * A gap from 23:30 to 00:30. For a local time after midnight java.time reads the rules of the
   * new year, so it sees no gap there.
   */
  static ZoneRules gapOverNewYear() {
    return yearEndGap(LocalTime.of(23, 30), false);
  }

  /** A gap to 03:00, and an overlap from 02:30 to 03:30 of the same day. */
  static ZoneRules meetingWindows() {
    ZoneOffset one = ZoneOffset.ofHours(1);
    ZoneOffset two = ZoneOffset.ofHours(2);
    var gap = ZoneOffsetTransition.of(LocalDateTime.of(2000, 3, 26, 2, 0), one, two);
    var back = ZoneOffsetTransition.of(LocalDateTime.of(2000, 3, 26, 3, 30), two, one);
    return ZoneRules.of(one, one, List.of(), List.of(gap, back), List.of());
  }

  /** An overlap from 08:15 to 19:15:49, and one from 07:45 to 09:45 of the same day. */
  static ZoneRules overlapsThatShareTimes() {
    ZoneOffset first = ZoneOffset.ofHoursMinutesSeconds(17, 0, 49);
    ZoneOffset six = ZoneOffset.ofHours(6);
    LocalDateTime day = LocalDateTime.of(2020, 12, 11, 0, 0);
    return ZoneRules.of(first, first, List.of(), List.of(
        ZoneOffsetTransition.of(day.plusHours(19).plusMinutes(15).plusSeconds(49), first, six),
        ZoneOffsetTransition.of(day.plusHours(9).plusMinutes(45), six, ZoneOffset.ofHours(4))),
        List.of());
  }

  /** A rule's change four hours after the stored one on the local line, and before it in time. */
  static ZoneRules ruleBeforeTheStoredChange() {
    return ruleBeforeTheStoredChange(LocalTime.NOON);
  }

  /**
   * The stored change is an overlap that ends at 08:00 on 1 March of 2000. That day's rule makes
   * an overlap of five hours that ends at {@code time}, at an instant before the stored one.
   */
  static ZoneRules ruleBeforeTheStoredChange(LocalTime time) {
    ZoneOffset utc = ZoneOffset.UTC;
    ZoneOffset one = ZoneOffset.ofHours(1);
    ZoneOffset five = ZoneOffset.ofHours(5);
    var stored = ZoneOffsetTransition.of(LocalDateTime.of(2000, 3, 1, 8, 0), one, utc);
    return ZoneRules.of(utc, one, List.of(), List.of(stored), List.of(
        ZoneOffsetTransitionRule.of(Month.MARCH, 1, null, time, false,
            TimeDefinition.WALL, utc, five, utc),
        ZoneOffsetTransitionRule.of(Month.OCTOBER, 1, null, LocalTime.NOON, false,
            TimeDefinition.WALL, utc, utc, five)));
  }

  // ---------------------------------------------------------------------------------------------

  /** The seed of every random draw; a failure prints it. */
  static long seed() {
    return Long.getLong("varka.zone.seed", 678L);
  }

  /** The version of the time-zone data the running JVM answers from. */
  static String tzdata() {
    return ZoneRulesProvider.getVersions("UTC").lastKey();
  }

  /** The offset in force at an instant of microseconds, in seconds. */
  static int javaOffset(ZoneRules rules, long micros) {
    return rules.getOffset(Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L)))
        .getTotalSeconds();
  }

  /** A local time of microseconds as java.time holds it, with the microsecond of its second. */
  static LocalDateTime local(long micros) {
    return LocalDateTime.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
        (int) Math.floorMod(micros, 1_000_000L) * 1000, ZoneOffset.UTC);
  }

  /** An offset of microseconds as java.time's, or null for a value that is none. */
  private static ZoneOffset offset(long micros) {
    return micros % 1_000_000L == 0 && Math.abs(micros) <= VarkaChronoZoneChanges.MAX_OFFSET_MICROS
        ? ZoneOffset.ofTotalSeconds((int) (micros / 1_000_000L)) : null;
  }

  /** java.time's instant of one local time, both in microseconds, as {@code kept} an offset. */
  static long javaInstant(RuleSet set, Rule rule, long local, long kept) {
    LocalDateTime time = local(local);
    ZoneOffsetTransition change = set.rules().getTransition(time);
    if (rule == Rule.GAP_END && change != null && change.isGap()) {
      return change.toEpochSecond() * 1_000_000L;
    }
    if (set.ids().isEmpty()) {
      // Made-up rules have no zone id to call the methods below with.
      boolean keeps = rule == Rule.KEPT && change != null && change.isOverlap()
          && change.getOffsetAfter().equals(offset(kept));
      ZoneOffset offset = change == null ? set.rules().getOffset(time)
          : keeps ? change.getOffsetAfter() : change.getOffsetBefore();
      return local - offset.getTotalSeconds() * 1_000_000L;
    }
    ZoneId zone = ZoneId.of(set.id());
    ZonedDateTime zoned = rule == Rule.KEPT
        ? ZonedDateTime.ofLocal(time, zone, offset(kept)) : time.atZone(zone);
    return micros(zoned.toInstant());
  }

  /** An instant of java.time in microseconds. */
  static long micros(Instant instant) {
    return Math.addExact(
        Math.multiplyExact(instant.getEpochSecond(), 1_000_000L), instant.getNano() / 1000);
  }

  /** Runs {@code body} over the sets in parallel; it adds a line for each wrong answer. */
  static void eachSet(List<RuleSet> sets, BiConsumer<RuleSet, List<String>> body) {
    List<String> wrong = Collections.synchronizedList(new ArrayList<>());
    sets.parallelStream().forEach(set -> {
      var lines = new ArrayList<String>();
      body.accept(set, lines);
      lines.stream().limit(3).forEach(line -> wrong.add(set.id() + ": " + line));
    });
    if (!wrong.isEmpty()) {
      fail(wrong.size() + " wrong answers with tzdata " + tzdata() + " and -Dvarka.zone.seed="
          + seed() + ", the first of them:\n"
          + String.join("\n", wrong.subList(0, Math.min(10, wrong.size()))));
    }
  }
}
