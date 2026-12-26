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
    sets.add(new RuleSet(sets.size(), "made-up/standard-only", standardOnly(), List.of()));
    return sets;
  }

  private static ZoneOffsetTransitionRule rule(Month month, int day, DayOfWeek dayOfWeek, int hour,
      ZoneOffset before, ZoneOffset after) {
    return ZoneOffsetTransitionRule.of(month, day, dayOfWeek, LocalTime.of(hour, 0), false,
        TimeDefinition.WALL, STD, before, after);
  }

  /** Three changes a year, by day of week. */
  static ZoneRules threeRules() {
    var stored = ZoneOffsetTransition.of(LocalDateTime.of(1990, 10, 28, 3, 0), DST, STD);
    return ZoneRules.of(STD, DST, List.of(), List.of(stored), List.of(MARCH, JUNE, OCTOBER));
  }

  /** The standard offset changes and the wall offset does not: not fixed, and no change. */
  static ZoneRules standardOnly() {
    ZoneOffset two = ZoneOffset.ofHours(2);
    var standard =
        ZoneOffsetTransition.of(LocalDateTime.of(2000, 1, 1, 0, 0), two, ZoneOffset.ofHours(3));
    return ZoneRules.of(two, two, List.of(standard), List.of(), List.of());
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
