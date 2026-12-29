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

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.zone.ZoneRules;
import java.time.zone.ZoneRulesProvider;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.function.LongSupplier;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAllocationSampler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneChanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneChanges.Rule;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZones;

/**
 * What a time zone costs before a kernel runs (VARKA-678): the time to build a zone's entry with
 * its check against {@code java.time}, which a JVM pays once for each set of rules, and the time
 * to fill the arguments of one batch, which it pays for every batch of a kernel with a zone. The
 * notes give the size of the entries, and the bytes a fill allocates.
 *
 * <p>Nothing here has a vector operation, so the results are one file for every vector width.
 * Every case is compared with {@code java.time} before the first one is timed, in a dry run too.
 *
 * <p>To run this benchmark:
 * <pre>
 *   dev/varka_bench_regen.sh catalyst VarkaChronoZoneBenchmark
 * </pre>
 */
public class VarkaChronoZoneBenchmark extends VarkaBenchmarkBase {

  private static final int CALLS = 1000;

  private static final String LOS_ANGELES = "America/Los_Angeles";
  private static final List<String> BUILT =
      List.of(LOS_ANGELES, "Europe/Belgrade", "Africa/Casablanca", "Asia/Kathmandu");

  /** A range of instants, or of local times, in microseconds. */
  private record Range(long least, long greatest) {
    Range plusCycles(int cycles) {
      long by = cycles * VarkaChronoZoneChanges.CYCLE_MICROS;
      return new Range(least + by, greatest + by);
    }
  }

  private static final Range YEAR = new Range(1_735_689_600_000_000L, 1_767_225_599_999_999L);
  private static final Range FOUR_YEARS =
      new Range(1_735_689_600_000_000L, 1_861_919_999_999_999L);
  /** 2825, past the 400 years that an entry writes out. */
  private static final Range FAR_YEAR = YEAR.plusCycles(2);
  private static final Range LOCAL_YEAR =
      new Range(1_735_689_600_000_000L, 1_767_139_200_000_000L);

  /** A case of the second table: one call, whose result keeps its work live. */
  private record Call(String name, boolean control, LongSupplier body) {}

  /** Keeps the results live. */
  private volatile long blackhole;
  private long sink;

  // ---------------------------------------------------------------------------------------------
  // java.time's answers

  private static Instant instant(long micros) {
    return Instant.ofEpochSecond(Math.floorDiv(micros, VarkaChronoZoneChanges.MICROS),
        Math.floorMod(micros, VarkaChronoZoneChanges.MICROS) * 1000);
  }

  private static long offset(ZoneRules rules, long micros) {
    return rules.getOffset(instant(micros)).getTotalSeconds() * VarkaChronoZoneChanges.MICROS;
  }

  /** How many changes a walk of {@code nextTransition} finds after the least instant. */
  private static int walk(ZoneRules rules, Range range) {
    int found = 0;
    long last = Math.floorDiv(range.greatest(), VarkaChronoZoneChanges.MICROS);
    var next = rules.nextTransition(instant(range.least()));
    while (next != null && next.toEpochSecond() <= last) {
      found++;
      next = rules.nextTransition(next.getInstant());
    }
    return found;
  }

  /** The instant of a local time, {@code kept} the offset it had, by {@code java.time}. */
  private static long ofLocal(ZoneId zone, long local, long kept) {
    var time = LocalDateTime.ofInstant(instant(local), ZoneOffset.UTC);
    var preferred = ZoneOffset.ofTotalSeconds((int) (kept / VarkaChronoZoneChanges.MICROS));
    var at = ZonedDateTime.ofLocal(time, zone, preferred).toInstant();
    return at.getEpochSecond() * VarkaChronoZoneChanges.MICROS + at.getNano() / 1000;
  }

  // ---------------------------------------------------------------------------------------------
  // The checks

  private static void checkEntry(String name, ZoneRules rules) {
    var entry = VarkaChronoZoneChanges.build(rules);
    require(entry.served(), name + " is not served: " + entry.check().failure());
    var random = new SplittableRandom(678);
    for (int i = 0; i < 1000; i++) {
      long at = random.nextLong(YEAR.least(), YEAR.greatest());
      require(entry.offsetSecondsAt(at) * VarkaChronoZoneChanges.MICROS == offset(rules, at),
          name + " has another offset at " + at);
    }
  }

  private static void checkToLocal(
      VarkaChronoZoneChanges entry, ZoneRules rules, Range range, int steps) {
    long[] args = new long[1 + 2 * steps];
    entry.toLocalArgs(range.least(), range.greatest(), steps, args, 0);
    for (long x : new long[] {range.least(), range.greatest()}) {
      long got = args[0];
      for (int i = 0; i < steps; i++) {
        got += x >= args[1 + 2 * i] ? args[2 + 2 * i] : 0;
      }
      require(got == offset(rules, x), "toLocalArgs gives another offset at " + x);
    }
  }

  private static void checkToInstantKept(VarkaChronoZoneChanges entry, ZoneId zone, Range range) {
    int steps = 2;
    long[] args = new long[1 + 4 * steps];
    entry.toInstantArgs(Rule.KEPT, range.least(), range.greatest(), steps, args, 0);
    long kept = args[0];
    for (long x : new long[] {range.least(), range.greatest()}) {
      long offset = args[0];
      for (int i = 0; i < steps; i++) {
        int at = 1 + 4 * i;
        boolean fires = x >= args[at] || x >= args[at + 1] && kept == args[at + 2];
        offset += fires ? args[at + 3] : 0;
      }
      require(x - offset == ofLocal(zone, x, kept), "toInstantArgs gives another instant at " + x);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The cases

  /** The rules of every zone of this JVM, each set once, under the first id that has it. */
  private static Map<ZoneRules, String> ruleSets() {
    var sets = new LinkedHashMap<ZoneRules, String>();
    ZoneId.getAvailableZoneIds().stream().sorted()
        .forEach(id -> sets.putIfAbsent(ZoneId.of(id).getRules(), id));
    return sets;
  }

  private static Call toLocal(
      String name, VarkaChronoZoneChanges entry, Range range, int steps) {
    long[] args = new long[1 + 2 * steps];
    return new Call(name, false, () -> {
      int changes = entry.changes(range.least(), range.greatest());
      entry.toLocalArgs(range.least(), range.greatest(), steps, args, 0);
      return changes + args[1];
    });
  }

  private static List<Call> batchCalls(VarkaChronoZoneChanges entry, ZoneRules rules) {
    long[] locals = new long[9];
    var calls = new ArrayList<Call>();
    calls.add(new Call("java.time: a walk of nextTransition over a year, as the reference does",
        true, () -> walk(rules, YEAR)));
    calls.add(new Call("changes over a year", false,
        () -> entry.changes(YEAR.least(), YEAR.greatest())));
    calls.add(toLocal("changes and toLocalArgs, 2 steps, a year", entry, YEAR, 2));
    calls.add(toLocal("changes and toLocalArgs, 8 steps, four years", entry, FOUR_YEARS, 8));
    calls.add(toLocal("changes and toLocalArgs, 2 steps, the year 2825", entry, FAR_YEAR, 2));
    calls.add(new Call("localChanges and toInstantArgs KEPT, 2 steps, a year", false, () -> {
      int changes = entry.localChanges(LOCAL_YEAR.least(), LOCAL_YEAR.greatest());
      entry.toInstantArgs(
          Rule.KEPT, LOCAL_YEAR.least(), LOCAL_YEAR.greatest(), 2, locals, 0);
      return changes + locals[1];
    }));
    calls.add(new Call("the cache: of(rules)", false,
        () -> VarkaChronoZones.of(rules).size()));
    return calls;
  }

  private void run(Call call, int times) {
    for (int k = 0; k < times; k++) {
      sink += call.body().getAsLong();
    }
  }

  /** The least of eight readings of what one call allocates, once it is warm. */
  private String bytesPerCall(Call call) {
    if (!VarkaAllocationSampler.supported()) {
      return "not supported";
    }
    run(call, 20 * CALLS);
    long least = Long.MAX_VALUE;
    for (int i = 0; i < 8; i++) {
      long before = VarkaAllocationSampler.allocatedBytes();
      run(call, CALLS);
      least = Math.min(least, (VarkaAllocationSampler.allocatedBytes() - before) / CALLS);
    }
    return Long.toString(least);
  }

  private void sizesNote(Map<ZoneRules, String> sets) {
    long changes = 0;
    long bytes = 0;
    long most = -1;
    String largest = "";
    for (var set : sets.entrySet()) {
      var entry = VarkaChronoZoneChanges.build(set.getKey());
      changes += entry.size();
      bytes += entry.bytes();
      if (entry.bytes() > most) {
        most = entry.bytes();
        largest = set.getValue() + ", " + size(entry);
      }
    }
    note("sizes: " + sets.size() + " entries, " + changes + " changes, " + bytes
        + " bytes; the largest " + largest + "; " + LOS_ANGELES + " "
        + size(VarkaChronoZoneChanges.build(ZoneId.of(LOS_ANGELES).getRules())));
  }

  private static String size(VarkaChronoZoneChanges entry) {
    return entry.size() + " changes, " + entry.bytes() + " bytes";
  }

  private VarkaBenchmark table(String name, long valuesPerIteration) {
    return benchmark(name, valuesPerIteration).minIterations(5).warmup(Duration.ofSeconds(2))
        .minTime(Duration.ofSeconds(2)).build();
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    Map<ZoneRules, String> sets = ruleSets();
    ZoneId zone = ZoneId.of(LOS_ANGELES);
    ZoneRules rules = zone.getRules();
    VarkaChronoZoneChanges entry = VarkaChronoZones.of(rules);

    BUILT.forEach(id -> checkEntry(id, ZoneId.of(id).getRules()));
    sets.forEach((set, id) -> require(VarkaChronoZoneChanges.build(set).served(), id));
    require(entry.changes(YEAR.least(), YEAR.greatest()) == walk(rules, YEAR),
        "changes counts another number than the walk");
    checkToLocal(entry, rules, YEAR, 2);
    checkToLocal(entry, rules, FOUR_YEARS, 8);
    checkToLocal(entry, rules, FAR_YEAR, 2);
    checkToInstantKept(entry, zone, LOCAL_YEAR);
    require(VarkaChronoZones.of(rules) == entry, "the cache gave two entries of one zone");
    System.out.println("checked: every case equals java.time");

    List<Call> calls = batchCalls(entry, rules);
    note("tzdata " + ZoneRulesProvider.getVersions(LOS_ANGELES).lastEntry().getKey() + ", "
        + sets.size() + " sets of rules for " + ZoneId.getAvailableZoneIds().size()
        + " zone ids");
    note("no vector code: one file, no 128-bit companion");
    sizesNote(sets);
    for (Call call : calls) {
      if (!call.control()) {
        note("bytes a call: " + call.name() + " " + bytesPerCall(call));
      }
    }

    section("building a zone's entry", () -> {
      var one = table("one entry", 1);
      one.addCase("java.time: getTransitions and getTransitionRules, read and dropped",
          iteration -> sink += rules.getTransitions().size() + rules.getTransitionRules().size());
      for (String id : BUILT) {
        ZoneRules built = ZoneId.of(id).getRules();
        one.addCase(id, iteration -> sink += VarkaChronoZoneChanges.build(built).size());
      }
      runCases(one);
      var all = table("every set of rules of this JVM", sets.size());
      all.addCase("build, with its check", iteration ->
          sets.keySet().forEach(set -> sink += VarkaChronoZoneChanges.build(set).size()));
      runCases(all);
    });
    section("a batch's arguments", () -> {
      var batch = table("one batch", CALLS);
      calls.forEach(call -> batch.addCase(call.name(), iteration -> run(call, CALLS)));
      runCases(batch);
    });
    blackhole = sink;
  }
}
