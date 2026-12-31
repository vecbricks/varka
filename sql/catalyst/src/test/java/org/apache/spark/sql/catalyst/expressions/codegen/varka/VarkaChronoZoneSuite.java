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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.NotSerializableException;
import java.io.ObjectOutputStream;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneFixtures.RuleSet;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;

/**
 * {@link VarkaChronoZone}, the zone data that kernels run with: it reads a zone id as Spark does,
 * and answers as {@link VarkaJavaTimeZoneData} does, the reference that kernels are tested with.
 */
@VarkaSuite
public final class VarkaChronoZoneSuite {

  /** Ids that name no zone of the JVM's list and that Spark accepts. */
  private static final List<String> SPELLINGS = List.of("UTC", "Z", "GMT", "UT", "UTC+1",
      "GMT-08:00", "UT+05:30", "+1:00", "-9:30", "+01:5", "+05:30", "-18:00", "+18:00",
      "+00:00:01");

  /** 1800-01-01 and 2500-01-01, in microseconds. */
  private static final long FROM = -5_364_662_400_000_000L;
  private static final long TO = 16_725_225_600_000_000L;

  private static final int STEPS = 8;

  @Test
  @DisplayName("every zone id of the JVM, each short id and each spelling Spark accepts is served")
  void servesWhatSparkAccepts() {
    var ids = new ArrayList<>(ZoneId.getAvailableZoneIds());
    ids.addAll(ZoneId.SHORT_IDS.keySet());
    ids.addAll(SPELLINGS);
    for (String id : ids) {
      ZoneId zone = DateTimeUtils.getZoneId(id);
      VarkaZoneData data = VarkaChronoZone.PROVIDER.of(id);
      assertNotNull(data, id);
      assertEquals(zone.getId(), data.id(), id);
      assertEquals(zone.getRules().isFixedOffset(), data.fixed(), id);
    }
  }

  @Test
  @DisplayName("two spellings of one zone have one id and one entry")
  void spellingsShareAnEntry() {
    var pst = VarkaChronoZone.of("PST");
    assertEquals("America/Los_Angeles", pst.id());
    assertSame(VarkaChronoZone.of("America/Los_Angeles").data(), pst.data());
    var short1 = VarkaChronoZone.of("+1:00");
    assertEquals("+01:00", short1.id());
    assertEquals(VarkaChronoZone.of("+01:00").id(), short1.id());
    assertTrue(short1.fixed());
    assertEquals(3600, short1.data().offsetSecondsAt(0));
  }

  @Test
  @DisplayName("an id that Spark refuses is not served, and throws nothing")
  void refusesWhatSparkRefuses() {
    for (String id : List.of("Mars/Phobos", "", "+25:00")) {
      assertNull(VarkaChronoZone.PROVIDER.of(id), id);
    }
  }

  /** Ranges at random, and those of 0, 1, 2 and 8 changes at random changes of the zone. */
  private static List<long[]> ranges(VarkaChronoZoneChanges data, SplittableRandom random) {
    var ranges = new ArrayList<long[]>();
    for (int i = 0; i < 50; i++) {
      ranges.add(new long[] {random.nextLong(FROM, TO), random.nextLong(FROM, TO)});
    }
    for (int i = 0; i < 5 && data.size() > 0; i++) {
      int r = random.nextInt(data.size());
      ranges.add(new long[] {data.atOf(r), data.atOf(r) + 1});
      for (int k : new int[] {1, 2, STEPS}) {
        if (data.block() > 0 || r + k <= data.size()) {
          ranges.add(new long[] {data.atOf(r) - 1, data.atOf(r + k - 1)});
        }
      }
    }
    return ranges;
  }

  private static SplittableRandom random(RuleSet set) {
    return new SplittableRandom(VarkaChronoZoneFixtures.seed() + set.index());
  }

  @Test
  @DisplayName("changes and toLocalArgs are the java.time reference's, long for long")
  void sameAsTheReference() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.sets(), (set, wrong) -> {
      var zone = VarkaChronoZone.of(set.id());
      var reference = VarkaJavaTimeZoneData.PROVIDER.of(set.id());
      for (long[] range : ranges(zone.data(), random(set))) {
        int changes = zone.changes(range[0], range[1]);
        int want = reference.changes(range[0], range[1]);
        if (changes != want) {
          wrong.add(Arrays.toString(range) + " expected " + want + " got " + changes);
        } else if (changes <= STEPS && range[0] <= range[1]) {
          long[] got = new long[1 + 2 * STEPS];
          long[] args = new long[1 + 2 * STEPS];
          zone.toLocalArgs(range[0], range[1], STEPS, got, 0);
          reference.toLocalArgs(range[0], range[1], STEPS, args, 0);
          if (!Arrays.equals(args, got)) {
            wrong.add(Arrays.toString(range) + " expected " + Arrays.toString(args) + " got "
                + Arrays.toString(got));
          }
        }
      }
    });
  }

  @Test
  @DisplayName("localChanges is the zone data's count, never over the reference's wider one")
  void localChangesWithinTheReference() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.sets(), (set, wrong) -> {
      var zone = VarkaChronoZone.of(set.id());
      var reference = VarkaJavaTimeZoneData.PROVIDER.of(set.id());
      for (long[] range : ranges(zone.data(), random(set))) {
        if (range[0] <= range[1]) {
          int most = reference.localChanges(range[0], range[1]);
          int got = zone.localChanges(range[0], range[1]);
          if (got > most) {
            wrong.add(Arrays.toString(range) + " expected at most " + most + " got " + got);
          }
          // Too low a count would take too few steps. VarkaChronoZoneLocalSuite checks this one.
          int exact = zone.data().localChanges(range[0], range[1]);
          if (got != exact) {
            wrong.add(Arrays.toString(range) + " expected " + exact + " got " + got);
          }
        }
      }
    });
  }

  @Test
  @DisplayName("toInstantArgs refuses a node that reads instants")
  void refusesToLocalNode() {
    var node = new ToLocal(new ColumnRef(0, LaneType.LONG), 0);
    var zone = VarkaChronoZone.of("Europe/Podgorica");
    assertThrows(IllegalArgumentException.class,
        () -> zone.toInstantArgs(node, 0, 1, 2, new long[9], 0));
  }

  @Test
  @DisplayName("a count stops at the reference's cap, which is over the steps of any kernel")
  void sameCapAsTheReference() {
    String id = "America/Los_Angeles";
    int cap = VarkaChronoZone.PROVIDER.of(id).changes(Long.MIN_VALUE, Long.MAX_VALUE);
    assertEquals(VarkaChronoZoneChanges.MANY, cap);
    assertEquals(cap,
        VarkaJavaTimeZoneData.PROVIDER.of(id).changes(Long.MIN_VALUE, Long.MAX_VALUE));
    for (ZoneForm form : VarkaZoneLadderSuite.STEP_FORMS) {
      assertTrue(cap > form.steps(), form.toString());
    }
  }

  @Test
  @DisplayName("a zone's data does not serialize, so no executor reads the driver's rules")
  void doesNotSerialize() throws IOException {
    try (var out = new ObjectOutputStream(new ByteArrayOutputStream())) {
      assertThrows(NotSerializableException.class,
          () -> out.writeObject(VarkaChronoZone.of("Europe/Podgorica")));
    }
  }
}
