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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.Serializable;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneFixtures.RuleSet;

/**
 * {@link VarkaChronoZones}, the one entry of a set of rules in a JVM, with the size of every
 * entry, and what a batch pays once it has the entry. The kept entries are the JVM's, so the suite
 * runs in one of its own.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaChronoZonesSuite {

  private static final int THREADS = 16;

  @BeforeEach
  void clear() {
    VarkaChronoZones.clearForTesting();
  }

  private static List<RuleSet> changing() {
    return VarkaChronoZoneFixtures.sets().stream()
        .filter(set -> !set.rules().isFixedOffset()).toList();
  }

  @Test
  @DisplayName("zone ids with equal rules share one entry, and different rules never do")
  void idsWithEqualRulesShareAnEntry() {
    Set<VarkaChronoZoneChanges> entries = Collections.newSetFromMap(new IdentityHashMap<>());
    for (RuleSet set : VarkaChronoZoneFixtures.sets()) {
      var entry = VarkaChronoZones.of(set.rules());
      assertTrue(entries.add(entry), set.id());
      for (String id : set.ids()) {
        var again = VarkaChronoZones.of(ZoneId.of(id).getRules());
        if (set.rules().isFixedOffset()) {
          assertTrue(again.fixed(), id);
        } else {
          assertSame(entry, again, id);
        }
      }
    }
    assertEquals(changing().size(), VarkaChronoZones.cached());
  }

  @Test
  @DisplayName("a fixed offset is answered, and no entry is kept for it")
  void keepsNoFixedOffset() {
    for (int seconds = 0; seconds < 1000; seconds++) {
      var entry = VarkaChronoZones.of(ZoneOffset.ofTotalSeconds(seconds).getRules());
      assertTrue(entry.fixed());
      assertEquals(seconds, entry.offsetSecondsAt(0));
    }
    assertEquals(0, VarkaChronoZones.cached());
  }

  @Test
  @DisplayName("sixteen threads that ask for every zone at once get the same entries")
  void threadsShareTheEntries() throws InterruptedException, ExecutionException {
    var start = new CountDownLatch(1);
    var results = new ArrayList<Future<Map<String, VarkaChronoZoneChanges>>>();
    try (var pool = Executors.newFixedThreadPool(THREADS)) {
      for (int thread = 0; thread < THREADS; thread++) {
        var ids = new ArrayList<>(ZoneId.getAvailableZoneIds());
        Collections.shuffle(ids, new Random(VarkaChronoZoneFixtures.seed() + thread));
        Callable<Map<String, VarkaChronoZoneChanges>> ask = () -> {
          start.await();
          var entries = new HashMap<String, VarkaChronoZoneChanges>();
          ids.forEach(id -> entries.put(id, VarkaChronoZones.of(ZoneId.of(id).getRules())));
          return entries;
        };
        results.add(pool.submit(ask));
      }
      start.countDown();
    }
    Map<String, VarkaChronoZoneChanges> first = results.getFirst().get();
    for (var result : results) {
      result.get().forEach((id, entry) -> {
        if (!entry.fixed()) {
          assertSame(first.get(id), entry, id);
        }
      });
    }
    assertEquals(changing().size(), VarkaChronoZones.cached());
  }

  @Test
  @DisplayName("the entry of rules that are not served is kept, so they are checked once")
  void keepsRefusedEntry() {
    ZoneRules rules = VarkaChronoZoneFixtures.outOfYear();
    var entry = VarkaChronoZones.of(rules);
    assertFalse(entry.served());
    assertSame(entry, VarkaChronoZones.of(rules));
    assertEquals(1, VarkaChronoZones.cached());
  }

  @Test
  @DisplayName("an entry does not serialize: each JVM builds its own from its own rules")
  void entriesDoNotSerialize() {
    assertFalse(Serializable.class.isAssignableFrom(VarkaChronoZoneChanges.class));
    assertFalse(Serializable.class.isAssignableFrom(VarkaChronoZones.class));
  }

  @Test
  @DisplayName("an entry takes 12 bytes a change and 4 more")
  void sizes() {
    long changes = 0;
    long bytes = 0;
    String largest = "";
    String losAngeles = null;
    long most = -1;
    for (RuleSet set : VarkaChronoZoneFixtures.sets()) {
      var entry = VarkaChronoZoneChanges.build(set.rules());
      assertEquals(12L * entry.size() + 4, entry.bytes(), set.id());
      changes += entry.size();
      bytes += entry.bytes();
      String size = entry.size() + " changes, " + entry.bytes() + " bytes";
      if (entry.bytes() > most) {
        most = entry.bytes();
        largest = set.id() + ", " + size;
      }
      if (set.ids().contains("America/Los_Angeles")) {
        losAngeles = size;
      }
    }
    assertNotNull(losAngeles);
    System.out.println("sizes: " + VarkaChronoZoneFixtures.sets().size() + " entries, " + changes
        + " changes, " + bytes + " bytes; the largest " + largest + "; America/Los_Angeles "
        + losAngeles);
  }

  /** What a batch asks of its entry, for a year whose changes are held and one 800 years on. */
  private static long oneBatch(VarkaChronoZoneChanges entry, long[] instants, long[] locals) {
    long sum = 0;
    for (long cycles = 0; cycles <= 2; cycles += 2) {
      long least = 1_735_689_600_000_000L + cycles * VarkaChronoZoneChanges.CYCLE_MICROS;
      long greatest = 1_767_139_200_000_000L + cycles * VarkaChronoZoneChanges.CYCLE_MICROS;
      sum += entry.changes(least, greatest);
      entry.toLocalArgs(least, greatest, 8, instants, 0);
      sum += instants[2] + entry.localChanges(least, greatest);
      entry.toInstantArgs(VarkaChronoZoneChanges.Rule.KEPT, least, greatest, 8, locals, 0);
      sum += locals[4];
    }
    return sum;
  }

  @Test
  @DisplayName("filling the arguments of a batch allocates nothing after warm-up")
  void fillsAllocateNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    var entry = VarkaChronoZones.of(ZoneId.of("America/Los_Angeles").getRules());
    long[] instants = new long[33];
    long[] locals = new long[33];
    long expected = oneBatch(entry, instants, locals);
    long wrong = 0;
    for (int i = 0; i < 20_000; i++) {
      wrong += oneBatch(entry, instants, locals) == expected ? 0 : 1;
    }
    long before = VarkaAllocationSampler.allocatedBytes();
    for (int i = 0; i < 1000; i++) {
      wrong += oneBatch(entry, instants, locals) == expected ? 0 : 1;
    }
    long allocated = VarkaAllocationSampler.allocatedBytes() - before;
    assertEquals(0, wrong);
    // A reading itself may allocate a little; a batch that allocates adds 16 bytes or more.
    assertTrue(allocated <= VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES,
        "1000 batches allocated " + allocated + " bytes");
  }
}
