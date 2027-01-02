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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.Hour;
import org.apache.spark.sql.catalyst.expressions.Minute;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.Second;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.types.DataTypes;

/**
 * The {@link ToLocal} kernels over real time zones: their arguments come from {@link
 * VarkaJavaTimeZoneData}, as a caller fills them batch by batch, and every row is compared with
 * {@code java.time}'s answer. The first tests hold the data itself: which changes a range spans,
 * and how they are written.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterZoneSuite {

  /** Two fixed zones; daylight saving north and south; half an hour of it; a day skipped. */
  private static final List<String> ZONES = List.of("UTC", "+05:30", "Europe/Podgorica",
      "America/Los_Angeles", "Australia/Lord_Howe", "Asia/Kathmandu", "Pacific/Apia");

  private static final String PODGORICA = "Europe/Podgorica";

  private static final long SECOND = VarkaChronoZoneChanges.MICROS;
  private static final long DAY = 86_400L * SECOND;
  private static final long YEAR = 365 * DAY;

  private static final ToLocal NODE = new ToLocal(new ColumnRef(0, LaneType.LONG), 0);

  /** The rows of a batch that are null: none, some, all. */
  private static final List<IntPredicate> NULLS = List.of(i -> false, i -> i % 3 == 1, i -> true);

  /** The first instant of a year in UTC. */
  private static long year(int year) {
    return LocalDate.of(year, 1, 1).toEpochDay() * DAY;
  }

  /** The instants of the first {@code limit} changes of {@code zone} after {@code from}. */
  private static List<Long> changesAfter(String zone, long from, int limit) {
    var rules = ZoneId.of(zone).getRules();
    var found = new ArrayList<Long>();
    var next = rules.nextTransition(Instant.ofEpochSecond(Math.floorDiv(from, SECOND)));
    while (next != null && found.size() < limit) {
      found.add(next.toEpochSecond() * SECOND);
      next = rules.nextTransition(next.getInstant());
    }
    return found;
  }

  /** The last instant of the year from {@code from} that {@code steps} steps still reach. */
  private static long lastServed(String zone, long from, int steps) {
    List<Long> changes = changesAfter(zone, from, steps + 1);
    long last = from + YEAR;
    return changes.size() > steps ? Math.min(last, changes.getLast() - 1) : last;
  }

  /** Every form of a kernel: each count of steps, and each way to write one, a mask or none. */
  private static List<VarkaEmitOptions> forms() {
    var forms = new ArrayList<VarkaEmitOptions>();
    for (ZoneForm form : VarkaZoneLadderSuite.STEP_FORMS) {
      for (ZoneStep step : ZoneStep.values()) {
        if (form != ZoneForm.ONE || step == ZoneStep.BLEND) {
          forms.add(VarkaMatrixRuns.BASE.withZoneForm(form).withZoneStep(step)
              .withZoneStepMask(true));
        }
      }
      if (form != ZoneForm.ONE) {
        forms.add(VarkaMatrixRuns.BASE.withZoneForm(form).withZoneStepMask(false));
      }
    }
    return forms;
  }

  /**
   * Runs the kernel of {@link #NODE} in {@code options} over {@code instants}, as one batch whose
   * arguments are filled from the range of its live rows, and compares each row with the
   * reference. A null row holds a value near the least long, so a range that counts it fails.
   */
  private static void check(VarkaEmitOptions options, String zone, long[] instants,
      IntPredicate isNull) {
    List<VarkaVectorIR> roots = List.of(NODE);
    Program program = VarkaBatchArgs.layout(roots, 0, options).getFirst();
    long[] args = new long[program.count()];
    // What an earlier batch left: an argument that is not written gives wrong rows.
    Arrays.fill(args, 0x5555_5555_5555L);
    int n = instants.length;
    String context = zone + ", " + options.zoneForm() + ", "
        + (options.zoneStepMask() ? options.zoneStep() : "no mask") + ", " + n + " rows, row ";
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(roots, 1, 0, options));
    try (Arena arena = Arena.ofConfined()) {
      var in = VarkaEmitterFixtures.makeLongInput(arena, n, isNull, i -> instants[i], true);
      var out = VarkaEmitterFixtures.makeLongOutput(arena, n);
      long[] range = new long[2];
      if (LongRangeOps.leastAndGreatest(in.data().address(), in.validityAddress(n),
          in.nullCount(), n, range)) {
        new VarkaJavaTimeZoneData(zone).toLocalArgs(range[0], range[1],
            options.zoneForm().steps(), args, program.first());
      } else {
        VarkaBatchArgs.neutral(program, args);
      }
      int status = loaded.kernel().run(new long[] {in.data().address()},
          new long[] {in.validityAddress(n)}, new int[] {in.nullCount()},
          new long[] {out.data().address()}, new long[] {out.validity().address()}, new int[0],
          args, n, VarkaEmitterTestSupport.scratch(loaded.kernel(), n));
      assertEquals(0, status, context);
      for (int i = 0; i < n; i++) {
        var want = VarkaReference.mixedValue(NODE, new long[] {instants[i]},
            new boolean[] {isNull.test(i)}, new int[0], new long[0], null, List.of(zone));
        boolean valid = (out.validity().get(ValueLayout.JAVA_BYTE, i / 8L) >> (i % 8) & 1) != 0;
        assertEquals(want.isPresent(), valid, context + i);
        if (valid) {
          assertEquals(want.getAsLong(), out.data().get(ValueLayout.JAVA_LONG, i * 8L),
              context + i + ", instant " + instants[i]);
        }
      }
    } finally {
      loaded.loader().release();
    }
  }

  /** {@code n} random instants from {@code least} to {@code greatest}, both of them among them. */
  private static long[] randomly(Random random, int n, long least, long greatest) {
    long[] instants = new long[n];
    for (int i = 0; i < n; i++) {
      instants[i] = switch (i) {
        case 0 -> greatest;
        case 2 -> least;
        default -> least + (long) (random.nextDouble() * (greatest - least));
      };
    }
    return instants;
  }

  /** Rows just before, at and just after each of {@code changes}, in an order that mixes them. */
  private static long[] around(List<Long> changes, int n) {
    long[] instants = new long[n];
    for (int i = 0; i < n; i++) {
      instants[i] = changes.get(i / 3 % changes.size()) + i % 3 - 1;
    }
    return instants;
  }

  // ---------------------------------------------------------------------------------------------
  // The data

  @Test
  @DisplayName("a range spans the changes after its least instant, up to its greatest one")
  void changesOfRange() {
    var data = new VarkaJavaTimeZoneData(PODGORICA);
    List<Long> at = changesAfter(PODGORICA, year(2024), 9);
    assertEquals(9, at.size());
    long first = at.getFirst();
    assertEquals(0, data.changes(first - DAY, first - 1), "up to the microsecond before a change");
    assertEquals(1, data.changes(first - 1, first), "a change at the greatest instant");
    assertEquals(0, data.changes(first, first + DAY), "a change at the least instant");
    assertEquals(0, data.changes(first, first));
    assertEquals(0, data.changes(first + DAY, first - DAY), "a range with no instant");
    assertEquals(2, data.changes(first - 1, at.get(1)));
    assertEquals(9, data.changes(first - 1, at.get(8)));
    assertEquals(8, data.changes(first, at.get(8)));
    assertEquals(8, data.changes(first - 1, at.get(8) - 1));
  }

  @Test
  @DisplayName("the arguments are the first offset, each change in order, then steps to spare")
  void argumentsOfRange() {
    var data = new VarkaJavaTimeZoneData(PODGORICA);
    List<Long> at = changesAfter(PODGORICA, year(2024), 3);
    long hour = 3600 * SECOND;
    long never = VarkaBatchArgs.NEVER;
    long[] args = new long[7];
    Arrays.fill(args, 77L);
    data.toLocalArgs(at.get(0) - 1, at.get(1), 2, args, 1);
    assertArrayEquals(new long[] {77, hour, at.get(0), hour, at.get(1), -hour, 77}, args);
    data.toLocalArgs(at.get(0), at.get(1) - 1, 2, args, 1);
    assertArrayEquals(new long[] {77, 2 * hour, never, 0, never, 0, 77}, args,
        "a change at the least instant is in the first offset");
    long[] eight = new long[17];
    Arrays.fill(eight, 77L);
    data.toLocalArgs(at.get(0) - 1, at.get(0), 8, eight, 0);
    assertArrayEquals(new long[] {hour, at.get(0), hour, never, 0, never, 0, never, 0, never, 0,
        never, 0, never, 0, never, 0}, eight);
    assertThrows(IllegalArgumentException.class,
        () -> data.toLocalArgs(at.get(0) - 1, at.get(2), 2, args, 1));
    assertThrows(IllegalArgumentException.class,
        () -> data.toLocalArgs(at.get(0) - 1, at.get(0), 0, args, 1));
    assertThrows(IllegalArgumentException.class,
        () -> data.toInstantArgs(NODE, 0, 1, 2, args, 1));
  }

  @Test
  @DisplayName("a range at the ends of a long neither throws nor wraps")
  void rangesAtTheEnds() {
    int many = VarkaChronoZoneChanges.MANY;
    for (String zone : ZONES) {
      var data = new VarkaJavaTimeZoneData(zone);
      long[] args = new long[5];
      // Before the first change a zone has its first offset, and no change.
      assertEquals(0, data.changes(Long.MIN_VALUE, Long.MIN_VALUE + DAY), zone);
      data.toLocalArgs(Long.MIN_VALUE, Long.MIN_VALUE, 2, args, 0);
      assertEquals(ZoneId.of(zone).getRules().getOffset(Instant.MIN).getTotalSeconds() * SECOND,
          args[0], zone);
      data.toLocalArgs(Long.MAX_VALUE, Long.MAX_VALUE, 2, args, 0);
      assertTrue(Math.abs(args[0]) <= VarkaBatchArgs.MAX_OFFSET_MICROS, zone);
      assertArrayEquals(new long[] {VarkaBatchArgs.NEVER, 0, VarkaBatchArgs.NEVER, 0},
          Arrays.copyOfRange(args, 1, 5), zone);
      assertTrue(data.changes(Long.MAX_VALUE - YEAR, Long.MAX_VALUE) <= 2, zone);
      assertEquals(many, data.localChanges(Long.MIN_VALUE, 0), zone);
      assertEquals(many, data.localChanges(0, Long.MAX_VALUE), zone);
    }
    // Daylight saving goes on for ever, so the count stops at the cap.
    assertEquals(many,
        new VarkaJavaTimeZoneData(PODGORICA).changes(Long.MIN_VALUE, Long.MAX_VALUE));
  }

  @Test
  @DisplayName("a zone of one offset spans no change anywhere")
  void fixedZones() {
    for (String zone : ZONES) {
      var data = new VarkaJavaTimeZoneData(zone);
      assertEquals(zone, data.id());
      boolean fixed = zone.equals("UTC") || zone.equals("+05:30");
      assertEquals(fixed, data.fixed(), zone);
      assertEquals(fixed, data.changes(Long.MIN_VALUE, Long.MAX_VALUE) == 0, zone);
    }
    long[] args = new long[1];
    new VarkaJavaTimeZoneData("+05:30").toLocalArgs(Long.MIN_VALUE, Long.MAX_VALUE, 0, args, 0);
    assertEquals(19_800 * SECOND, args[0]);
  }

  @Test
  @DisplayName("the provider reads a zone id as Spark does, and has null for one Spark refuses")
  void providerReadsIdsAsSpark() {
    long[] want = new long[5];
    long[] got = new long[5];
    for (String[] same : new String[][] {{"PST", "America/Los_Angeles"}, {"+1:00", "+01:00"}}) {
      var data = VarkaJavaTimeZoneData.PROVIDER.of(same[0]);
      assertEquals(same[0], data.id());
      new VarkaJavaTimeZoneData(same[1]).toLocalArgs(year(2024), year(2025), 2, want, 0);
      data.toLocalArgs(year(2024), year(2025), 2, got, 0);
      assertArrayEquals(want, got, same[0]);
    }
    for (String unknown : List.of("Mars/Olympus_Mons", "", "+25:00")) {
      assertNull(VarkaJavaTimeZoneData.PROVIDER.of(unknown), unknown);
    }
    assertNull(VarkaZoneData.Provider.NONE.of("UTC"));
  }

  @Test
  @DisplayName("a count that stopped at its cap fits the steps of no kernel")
  void cappedCountFitsNoKernel() {
    for (ZoneForm form : VarkaZoneLadderSuite.STEP_FORMS) {
      assertTrue(VarkaChronoZoneChanges.MANY > form.steps(), form.toString());
    }
  }

  @Test
  @DisplayName("the reference and the changes laid out for a zone give the same arguments")
  void sameAsTheLayout() {
    var random = new Random(VarkaChronoZoneFixtures.seed());
    for (var set : VarkaChronoZoneFixtures.sets()) {
      var layout = VarkaChronoZoneChanges.build(set.rules());
      assertTrue(layout.served(), set.id());
      var data = new VarkaJavaTimeZoneData(set.id());
      assertEquals(layout.fixed(), data.fixed(), set.id());
      List<Long> at = changesAfter(set.id(), year(1800), 40);
      for (int i = 0; i < 60; i++) {
        // Half the ranges start or end at a change or a microsecond from one.
        long least = year(1840 + random.nextInt(400)) + random.nextLong(YEAR);
        if (i % 2 == 0 && !at.isEmpty()) {
          least = at.get(random.nextInt(at.size())) + random.nextInt(3) - 1;
        }
        long greatest = least + random.nextLong(3 * YEAR);
        String context = set.id() + " from " + least + " to " + greatest;
        int changes = layout.changes(least, greatest);
        assertEquals(changes, data.changes(least, greatest), context);
        long[] want = new long[1 + 2 * (changes + 1)];
        long[] got = new long[want.length];
        layout.toLocalArgs(least, greatest, changes + 1, want, 0);
        data.toLocalArgs(least, greatest, changes + 1, got, 0);
        assertArrayEquals(want, got, context);
        // The reference counts every change near the range, the layout those whose window meets it.
        assertTrue(layout.localChanges(least, greatest) <= data.localChanges(least, greatest),
            context);
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The kernels

  @Test
  @DisplayName("random instants of a year are the reference's local times, in each zone and form")
  void randomInstants() {
    var random = new Random(VarkaChronoZoneFixtures.seed());
    for (VarkaEmitOptions options : forms()) {
      for (String zone : ZONES) {
        for (IntPredicate isNull : NULLS) {
          long least = year(1970 + random.nextInt(100)) + random.nextLong(YEAR);
          long greatest = lastServed(zone, least, options.zoneForm().steps());
          for (int n : new int[] {1, 17, 1001}) {
            check(options, zone, randomly(random, n, least, greatest), isNull);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("instants of year 1, before 1900, before 1970 and past 2100 are right too")
  void farInstants() {
    var random = new Random(VarkaChronoZoneFixtures.seed());
    for (VarkaEmitOptions options : forms()) {
      for (String zone : ZONES) {
        for (int year : new int[] {1, 1883, 1892, 1945, 1969, 2101, 2437, 9999}) {
          // Off a whole second: before 1970 such an instant is in the second below it.
          long least = year(year) + 1 + random.nextLong(SECOND - 1);
          long greatest = lastServed(zone, least, options.zoneForm().steps());
          check(options, zone, randomly(random, 257, least, greatest), i -> i % 5 == 4);
        }
      }
    }
  }

  @Test
  @DisplayName("the microsecond before a change has the old offset, the change itself the new one")
  void rowsAtChange() {
    for (VarkaEmitOptions options : forms()) {
      if (options.zoneForm() == ZoneForm.ONE) {
        continue;
      }
      for (String zone : ZONES) {
        // The end of local mean time, before 1970; Kathmandu's last change, of a quarter of an
        // hour; and the day that Apia skipped, the last but one of 2011.
        List<Long> changes = new ArrayList<>(changesAfter(zone, year(1800), 1));
        changes.addAll(changesAfter(zone, year(1985), 1));
        changes.addAll(changesAfter(zone, year(2012) - 30 * DAY, 1));
        for (long change : changes) {
          for (int n : new int[] {3, 64, 1001}) {
            check(options, zone, around(List.of(change), n), i -> false);
            check(options, zone, around(List.of(change), n), i -> i % 5 == 4);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("a batch across one to eight changes adds up every step")
  void severalChanges() {
    for (VarkaEmitOptions options : forms()) {
      for (String zone : List.of(PODGORICA, "America/Los_Angeles", "Australia/Lord_Howe")) {
        for (int count = 1; count <= options.zoneForm().steps(); count++) {
          List<Long> changes = changesAfter(zone, year(2020), count);
          assertEquals(count, changes.size(), zone);
          check(options, zone, around(changes, 1001), i -> false);
          check(options, zone, around(changes, 1001), i -> i % 7 == 2);
        }
      }
    }
  }

  @Test
  @DisplayName("a batch at a change needs no step where the change is its least instant")
  void changeAtTheLeastInstant() {
    long change = changesAfter(PODGORICA, year(2024), 1).getFirst();
    var one = VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.ONE);
    long[] from = {change + DAY, change, change + 1};
    check(one, PODGORICA, from, i -> false);
    // A null row before the change does not bring the change into the range.
    check(one, PODGORICA, new long[] {change, change - 1, change + 1}, i -> i == 1);
    assertThrows(IllegalArgumentException.class,
        () -> check(one, PODGORICA, new long[] {change, change - 1}, i -> false));
  }

  @Test
  @DisplayName("the fields and the date at two, four and eight lanes are Spark's, stored as ints")
  void fieldsAtEachWidth() {
    Attribute ts = VarkaSqlResolve.column("ts", DataTypes.TimestampType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(ts)).toSeq();
    var random = new Random(VarkaChronoZoneFixtures.seed());
    int n = 203;
    for (String zone : List.of("UTC", "+05:30", "America/Los_Angeles", "Asia/Kathmandu",
        "Australia/Lord_Howe", "Africa/Monrovia", "Pacific/Apia")) {
      Option<String> id = Option.apply(zone);
      List<Expression> fields =
          List.of(new Hour(ts, id), new Minute(ts, id), new Second(ts, id),
              new Cast(ts, DataTypes.DateType, id, EvalMode.ANSI()));
      for (int year : new int[] {1883, 1972, 2011, 2021}) {
        long least = year(year) + random.nextLong(SECOND);
        long[] instants = randomly(random, n, least, lastServed(zone, least, 2));
        for (int lanes : new int[] {2, 4, 8}) {
          var options = VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.STEPS_2)
              .withLanesOverride(lanes);
          for (IntPredicate isNull : NULLS) {
            for (boolean mask : new boolean[] {true, false}) {
              checkFields(options.withZoneStepMask(mask), zone, fields, columns, instants, isNull);
            }
          }
        }
      }
    }
  }

  @Test
  @DisplayName("a fixed offset is served 18 hours from the ends of a long, and declined nearer, in "
      + "a vector and in the tail; a field of the clock that is a fraction of a turn is served to "
      + "the ends")
  void endsOfTheGuard() {
    Attribute ts = VarkaSqlResolve.column("ts", DataTypes.TimestampType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(ts)).toSeq();
    List<Expression> hour = List.of(new Hour(ts, Option.apply("+05:30")));
    long room = 18 * 3600 * SECOND;
    for (int lanes : new int[] {2, 4, 8}) {
      var turns = VarkaMatrixRuns.BASE.withLanesOverride(lanes).withClockTurns(true);
      for (String zone : List.of("+05:30", "-08:00", "+18:00", "-18:00")) {
        var id = Option.apply(zone);
        List<Expression> fields = List.of(new Hour(ts, id), new Minute(ts, id), new Second(ts, id));
        checkFields(turns, zone, fields, columns, new long[] {Long.MIN_VALUE, Long.MIN_VALUE + 1,
            Long.MIN_VALUE + room, -86400 * SECOND, -1, 0, 1, 86400 * SECOND - 1, 86400 * SECOND,
            Long.MAX_VALUE - room, Long.MAX_VALUE - 1, Long.MAX_VALUE}, i -> i == 5);
      }
      var options = turns.withClockTurns(false);
      for (int row : new int[] {0, 7, 16}) {
        for (long end : new long[] {Long.MIN_VALUE + room, Long.MAX_VALUE - room}) {
          long[] instants = new long[17];
          instants[row] = end;
          checkFields(options, "+05:30", hour, columns, instants, i -> false);
          instants[row] = end < 0 ? end - 1 : end + 1;
          checkFields(options, "+05:30", hour, columns, instants, i -> false,
              VarkaFusedKernel.STATUS_VALUE_RANGE);
        }
      }
    }
  }

  private static void checkFields(VarkaEmitOptions options, String zone, List<Expression> fields,
      Seq<Attribute> columns, long[] instants, IntPredicate isNull) {
    checkFields(options, zone, fields, columns, instants, isNull, 0);
  }

  /**
   * Runs {@code fields} as one kernel, which must return {@code status}, and compares each row of a
   * batch it serves with Spark's interpreted answer.
   */
  private static void checkFields(VarkaEmitOptions options, String zone, List<Expression> fields,
      Seq<Attribute> columns, long[] instants, IntPredicate isNull, int status) {
    var named = new ArrayList<NamedExpression>();
    fields.forEach(e -> named.add(VarkaSqlResolve.named(e, "o" + named.size())));
    var fused = VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(named).toSeq(), columns, options).orElseThrow();
    List<Program> programs =
        VarkaBatchArgs.layout(fused.outputs(), fused.numLiterals(), options);
    long[] args = VarkaBatchArgs.argsLength(
        fused.longLiterals().stream().mapToLong(Long::longValue).toArray(), fused.numLiterals(),
        programs);
    int n = instants.length;
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(fused.outputs(), 1, fused.numLiterals(), options));
    try (Arena arena = Arena.ofConfined()) {
      var in = VarkaEmitterFixtures.makeLongInput(arena, n, isNull, i -> instants[i], true);
      var outs = new ArrayList<VarkaEmitterFixtures.Output>();
      fields.forEach(f -> outs.add(VarkaEmitterFixtures.makeOutput(arena, n, -1)));
      long[] range = new long[2];
      boolean live = LongRangeOps.leastAndGreatest(in.data().address(), in.validityAddress(n),
          in.nullCount(), n, range);
      for (Program program : programs) {
        if (live) {
          VarkaChronoZone.of(fused.zones().get(program.node().zone())).toLocalArgs(range[0],
              range[1], options.zoneForm().steps(), args, program.first());
        } else {
          VarkaBatchArgs.neutral(program, args);
        }
      }
      String context = zone + ", " + options.lanesOverride() + " lanes, ";
      assertEquals(status, loaded.kernel().run(new long[] {in.data().address()},
          new long[] {in.validityAddress(n)}, new int[] {in.nullCount()},
          outs.stream().mapToLong(o -> o.data().address()).toArray(),
          outs.stream().mapToLong(o -> o.validity().address()).toArray(), new int[0], args, n,
          VarkaEmitterTestSupport.scratch(loaded.kernel(), n)), context);
      for (int o = 0; status == 0 && o < fields.size(); o++) {
        Expression spark = VarkaSqlResolve.bind(fields.get(o), columns);
        for (int i = 0; i < n; i++) {
          Object want = spark.eval(
              new GenericInternalRow(new Object[] {isNull.test(i) ? null : instants[i]}));
          boolean valid = (outs.get(o).validity().get(ValueLayout.JAVA_BYTE, i / 8L)
              >> (i % 8) & 1) != 0;
          Object got = valid ? outs.get(o).data().get(ValueLayout.JAVA_INT, i * 4L) : null;
          assertEquals(want, got, context + fields.get(o).sql() + " of " + instants[i]);
        }
      }
    } finally {
      loaded.loader().release();
    }
  }

  @Test
  @DisplayName("kernels of two, four and eight lanes of longs give the same rows")
  void laneCounts() {
    var random = new Random(VarkaChronoZoneFixtures.seed());
    long least = year(2024);
    for (int lanes : new int[] {2, 4, 8}) {
      for (VarkaEmitOptions options : forms()) {
        long greatest = lastServed(PODGORICA, least, options.zoneForm().steps());
        for (IntPredicate isNull : NULLS) {
          check(options.withLanesOverride(lanes), PODGORICA,
              randomly(random, 67, least, greatest), isNull);
        }
      }
    }
  }
}
