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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneChanges.Rule;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneFixtures.RuleSet;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneFaults.StepEdit;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneFaults.TableEdit;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Filler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Mismatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Points;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Report;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Run;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Spec;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * The checks of {@link VarkaZoneSweepSuite} over four zones, each run on a broken input of
 * {@link VarkaZoneFaults}. A test asserts where its fault shows first and what the row there holds,
 * so that no check passes, and none fails, for another reason. What to expect is worked out from
 * {@code java.time}'s changes, as each JDK build has its own zone data.
 *
 * <p>A zone's table ({@link VarkaZoneTable}) does not depend on the batch, so its faults are edits
 * of a filled table. The kernel of each conversion then reads the rows beside one change. That an
 * instant outside the table is clamped into it no edit can break: {@code zone_bucket.smt2} proves
 * that the clamp is needed, and here such a row gets the offset of a bucket that is not its own.
 */
// A lane count forced by the option matrix puts two vector species into one kernel here.
@VarkaSuite(ownJvm = true)
public final class VarkaZonePlantedFaultSuite {

  private static final long MICROS = VarkaZoneKernels.MICROS;
  private static final long FROM = Math.floorDiv(VarkaZoneKernels.LEAST, MICROS);
  private static final long TO = LocalDate.of(2100, 1, 1).toEpochDay() * 86_400L;

  /** Changes stored for decades ahead; yearly rules; two changes and no rule; a day skipped. */
  private static final List<String> ZONES =
      List.of("Africa/Casablanca", "America/Los_Angeles", "Asia/Kathmandu", "Pacific/Apia");

  /** The zone whose rows are read first, so where a fault of every zone shows. */
  private static final String FIRST = ZONES.getFirst();

  private static List<Kernel> kernels = List.of();

  private static final ColumnRef VALUE = new ColumnRef(0, LaneType.LONG);
  private static final Zoned TO_LOCAL = new ToLocal(VALUE, 0);
  private static final Zoned EARLIER = new ToInstant(VALUE, 0, Resolve.EARLIER);
  private static final Zoned GAP_END = new ToInstant(VALUE, 0, Resolve.GAP_END);
  private static final Zoned KEPT =
      new ToInstantKept(VALUE, new ColumnRef(1, LaneType.LONG), 0);

  /** The kernels that read a table. */
  private static Map<Zoned, Kernel> tableKernels = Map.of();

  /** Daylight saving from 1918 on: its first change after 1900 is a gap, the next an overlap. */
  private static final RuleSet LOS_ANGELES = ruleSet("America/Los_Angeles");

  // Its tests run in a JVM of their own, and the hooks in the parent too, which needs no kernel.
  @BeforeAll
  static void emitKernels() {
    if (!VarkaChildJvm.inChild()) {
      return;
    }
    kernels = VarkaZoneKernels.FORMS.stream()
        .map(form -> Kernel.of(VarkaZoneKernels.TO_LOCAL, form, VarkaMatrixRuns.BASE)).toList();
    tableKernels = List.of(TO_LOCAL, EARLIER, GAP_END, KEPT).stream()
        .collect(Collectors.toMap(Function.identity(),
            node -> Kernel.of(node, 2, ZoneForm.TABLE, VarkaMatrixRuns.BASE)));
  }

  @AfterAll
  static void releaseKernels() {
    if (!VarkaChildJvm.inChild()) {
      return;
    }
    kernels.forEach(kernel -> kernel.loader().release());
    tableKernels.values().forEach(kernel -> kernel.loader().release());
  }

  private static Report sweep(Filler filler, Points points, List<Kernel> of) {
    Report report = VarkaZoneKernels.sweep(
        new Spec(VarkaZoneKernels.TO_LOCAL, ZONES, filler, of, points, false), FROM, TO);
    assertEquals(ZONES.size(), report.sets());
    return report;
  }

  /** The sweep of one kernel, since a sweep stops at the first kernel with a wrong row. */
  private static Report sweep(StepEdit edit, Points points, Kernel kernel) {
    return sweep(VarkaZoneKernels.production(VarkaZoneFaults.edited(edit)), points,
        List.of(kernel));
  }

  /** The kernels whose form has steps. */
  private static List<Kernel> stepped() {
    return kernels.stream().filter(k -> k.form().steps() > 0).toList();
  }

  private static Kernel kernel(ZoneForm form) {
    return kernels.stream().filter(k -> k.form() == form).findFirst().orElseThrow();
  }

  private static List<ZoneOffsetTransition> changes(String zone) {
    return VarkaZoneKernels.changes(ZoneId.of(zone).getRules(), FROM, TO);
  }

  /** The instant of {@code change}. */
  private static long at(ZoneOffsetTransition change) {
    return change.toEpochSecond() * MICROS;
  }

  private static long delta(ZoneOffsetTransition change) {
    return change.getDuration().getSeconds() * MICROS;
  }

  private static long expected(String zone, long instant) {
    return VarkaZoneKernels.TO_LOCAL.expected(ZoneId.of(zone), instant);
  }

  private static Mismatch found(Report report) {
    return report.first().orElseGet(() -> fail("the fault passed the check: " + report));
  }

  /** Asserts that the first wrong row is {@code operand}'s, {@code error} from the right answer. */
  private static void assertWrong(Report report, ZoneForm form, long operand, long error) {
    long want = expected(FIRST, operand);
    assertEquals(new Mismatch(FIRST, form, operand, Long.toString(want + error), want),
        found(report));
  }

  @Test
  @DisplayName("with no fault the sweep of the four zones finds no mismatch, and reads rows in "
      + "each form")
  void noFault() {
    for (Kernel kernel : kernels) {
      for (Points points : List.of(Points.SECONDS, Points.EDGES)) {
        Report report = sweep(VarkaZoneKernels.PRODUCTION, points, List.of(kernel));
        assertEquals(Optional.empty(), report.first());
        assertTrue(report.rows() > 0, kernel.form() + ", " + points);
      }
    }
  }

  @Test
  @DisplayName("a threshold one microsecond early fails the edges one microsecond before a change, "
      + "and passes the one-second windows without them")
  void earlyThreshold() {
    ZoneOffsetTransition change = changes(FIRST).getFirst();
    for (Kernel kernel : stepped()) {
      assertWrong(sweep(VarkaZoneFaults.EARLY, Points.EDGES, kernel), kernel.form(),
          at(change) - 1, delta(change));
      Report seconds = sweep(VarkaZoneFaults.EARLY, Points.SECONDS, kernel);
      assertEquals(Optional.empty(), seconds.first());
      assertTrue(seconds.rows() > 0);
    }
  }

  @Test
  @DisplayName("a threshold one microsecond late, which is > for >=, fails at the change itself")
  void lateThreshold() {
    ZoneOffsetTransition change = changes(FIRST).getFirst();
    for (Kernel kernel : stepped()) {
      for (Points points : List.of(Points.EDGES, Points.SECONDS)) {
        assertWrong(sweep(VarkaZoneFaults.LATE, points, kernel), kernel.form(), at(change),
            -delta(change));
      }
    }
  }

  @Test
  @DisplayName("a delta with its sign flipped fails from the change on")
  void negatedDelta() {
    ZoneOffsetTransition change = changes(FIRST).getFirst();
    for (Kernel kernel : stepped()) {
      assertWrong(sweep(VarkaZoneFaults.NEGATED, Points.EDGES, kernel), kernel.form(), at(change),
          -2 * delta(change));
    }
  }

  @Test
  @DisplayName("arguments not refilled for a later batch fail that batch, and a fill that leaves "
      + "the padding unwritten fails the batch after a fuller one")
  void staleArguments() {
    // The arguments of a zone's first batch hold up to the first change that it does not span.
    List<ZoneOffsetTransition> changes = changes(FIRST);
    for (Kernel kernel : kernels) {
      ZoneOffsetTransition change = changes.get(kernel.form().steps());
      assertWrong(sweep(VarkaZoneFaults.firstBatchOnly(), Points.EDGES, List.of(kernel)),
          kernel.form(), at(change), -delta(change));
    }

    // Two changes in the first batch, and in the second the next one alone, beside a stale step.
    Run run = Run.of(VarkaZoneKernels.TO_LOCAL, Points.EDGES, changes.subList(0, 3));
    int[] bounds = {0, run.starts()[2], run.starts()[3]};
    long[] want = VarkaZoneKernels.answers(VarkaZoneKernels.TO_LOCAL, ZoneId.of(FIRST), run.x());
    Kernel two = kernel(ZoneForm.STEPS_2);
    Report right = VarkaZoneKernels.eachSet(List.of(FIRST), VarkaZoneKernels.PRODUCTION,
        (_, batch) -> batch.compare(List.of(two), run.x(), want, _ -> bounds, false));
    assertEquals(Optional.empty(), right.first());
    assertEquals(run.x().length, right.rows());
    Report stale = VarkaZoneKernels.eachSet(List.of(FIRST),
        VarkaZoneKernels.production(VarkaZoneFaults.edited(VarkaZoneFaults.STALE_PADDING)),
        (_, batch) -> batch.compare(List.of(two), run.x(), want, _ -> bounds, false));
    // The stale step is the second change's, which every row of the batch has reached. A masked add
    // adds its delta again, and so does a step with no mask. A blend puts in the sum of both
    // deltas, whatever the first step did.
    long again = delta(changes.get(1));
    long error = VarkaMatrixRuns.BASE.zoneStep() == ZoneStep.BLEND
        && VarkaMatrixRuns.BASE.zoneStepMask()
        ? again + delta(changes.get(2)) : again;
    long firstOfSecond = run.x()[bounds[1]];
    if (error != 0) {
      assertWrong(stale, ZoneForm.STEPS_2, firstOfSecond, error);
    } else {
      assertWrong(stale, ZoneForm.STEPS_2, at(changes.get(2)), -delta(changes.get(2)));
    }
  }

  @Test
  @DisplayName("another zone's rules, as a driver's would be, fail the sweep")
  void anotherZonesRules() {
    Mismatch first = found(sweep(
        VarkaZoneKernels.production(VarkaZoneFaults.nextOnesRules(ZONES)), Points.EDGES, kernels));
    assertEquals(FIRST, first.zoneId());
    assertEquals(Long.toString(expected(ZONES.get(1), first.operand())), first.got());
    assertEquals(expected(FIRST, first.operand()), first.want());
  }

  /** The first wrong row of a kernel that reads a table: its operand, and its error. */
  private record Wrong(long operand, long error) {}

  private static RuleSet ruleSet(String zone) {
    return new RuleSet(0, zone, ZoneId.of(zone).getRules(), List.of(zone));
  }

  /** The changes of {@code set} from 1900 to 2100, the gaps alone or the overlaps alone. */
  private static List<ZoneOffsetTransition> tableChanges(RuleSet set, boolean gaps) {
    return VarkaZoneKernels.changes(set.rules(), Math.floorDiv(VarkaZoneTable.ORIGIN, MICROS), TO)
        .stream().filter(change -> change.isGap() == gaps).toList();
  }

  /** The first local time that {@code change} skips or repeats. */
  private static long start(ZoneOffsetTransition change) {
    return at(change) + MICROS * Math.min(change.getOffsetBefore().getTotalSeconds(),
        change.getOffsetAfter().getTotalSeconds());
  }

  /** The first local time past those that {@code change} skips or repeats. */
  private static long end(ZoneOffsetTransition change) {
    return start(change) + Math.abs(delta(change));
  }

  /** The operands of {@code node} beside a change, ascending. */
  private static long[] beside(Zoned node, ZoneOffsetTransition change) {
    return node instanceof ToLocal ? new long[] {at(change) - 1, at(change)}
        : new long[] {start(change) - 1, start(change), end(change) - 1, end(change)};
  }

  private static VarkaZoneData tableData(Zoned node, RuleSet set) {
    return VarkaBatchArgs.dataOf(node,
        new VarkaChronoZone(set.id(), VarkaChronoZoneChanges.build(set.rules())));
  }

  /** The table that {@code node} reads, as production writes it. */
  private static long[] table(Zoned node, RuleSet set) {
    long[] table = new long[VarkaZoneTable.LONGS];
    assertTrue(tableData(node, set).toLocalTable(table, 0), set.id() + " has no table");
    return table;
  }

  /** The offset that a row of {@link #KEPT} keeps, the one in force two days after it. */
  private static long kept(RuleSet set, long x) {
    return VarkaChronoZoneFixtures.javaOffset(set.rules(), x + 48 * 3_600 * MICROS) * MICROS;
  }

  /** {@code java.time}'s answer of {@code node}. */
  private static long javaTime(Zoned node, RuleSet set, long x) {
    return switch (node) {
      case ToLocal _ ->
          x + VarkaChronoZoneFixtures.javaOffset(set.rules(), x) * MICROS;
      case ToInstant toInstant -> VarkaChronoZoneFixtures.javaInstant(set,
          switch (toInstant.rule()) {
            case EARLIER -> Rule.EARLIER;
            case GAP_END -> Rule.GAP_END;
          }, x, 0);
      case ToInstantKept _ ->
          VarkaChronoZoneFixtures.javaInstant(set, Rule.KEPT, x, kept(set, x));
    };
  }

  /** The first row where {@code node}'s kernel, reading {@code table}, is not {@code asked}. */
  private static Optional<Wrong> firstWrong(Zoned node, Zoned asked, RuleSet set, long[] table,
      long... x) {
    Long[] operands = new Long[x.length];
    Long[] offsets = new Long[x.length];
    for (int i = 0; i < x.length; i++) {
      operands[i] = x[i];
      offsets[i] = kept(set, x[i]);
    }
    Long[] got = VarkaLocalLineKernels.run(
        tableKernels.get(node).kernel(), table, operands, offsets);
    for (int i = 0; i < x.length; i++) {
      long error = got[i] - javaTime(asked, set, x[i]);
      if (error != 0) {
        return Optional.of(new Wrong(x[i], error));
      }
    }
    return Optional.empty();
  }

  /**
   * Asserts that {@code node}'s kernel is right on {@code x} with the zone's table, and with the
   * table that {@code edit} breaks is first wrong at {@code operand}, by {@code error}.
   */
  private static void assertFault(TableEdit edit, Zoned node, RuleSet set, long[] x, long operand,
      long error) {
    long[] table = table(node, set);
    assertEquals(Optional.empty(), firstWrong(node, node, set, table, x));
    edit.edit(table);
    assertEquals(Optional.of(new Wrong(operand, error)), firstWrong(node, node, set, table, x));
  }

  /** As above, on the rows beside {@code change}, a change of Los Angeles. */
  private static void assertFault(TableEdit edit, Zoned node, ZoneOffsetTransition change,
      long operand, long error) {
    assertFault(edit, node, LOS_ANGELES, beside(node, change), operand, error);
  }

  @Test
  @DisplayName("with no fault each kernel that reads a table is right beside every change of the "
      + "four zones from 1900 to 2100")
  void noTableFault() {
    for (String zone : ZONES) {
      RuleSet set = ruleSet(zone);
      for (Zoned node : tableKernels.keySet()) {
        long[] table = table(node, set);
        for (boolean gaps : new boolean[] {true, false}) {
          List<ZoneOffsetTransition> changes = tableChanges(set, gaps);
          assertTrue(!changes.isEmpty(), zone + " has no " + (gaps ? "gap" : "overlap"));
          long[] x = changes.stream()
              .flatMapToLong(change -> LongStream.of(beside(node, change))).toArray();
          assertEquals(Optional.empty(), firstWrong(node, node, set, table, x), zone);
        }
      }
    }
  }

  @Test
  @DisplayName("a table read one bucket off, and one with the two offsets of its words swapped, "
      + "fail beside a change")
  void wrongBucketOrHalf() {
    for (boolean gaps : new boolean[] {true, false}) {
      ZoneOffsetTransition change = tableChanges(LOS_ANGELES, gaps).getFirst();
      long delta = delta(change);
      assertFault(VarkaZoneFaults.BUCKET_LATE, TO_LOCAL, change, at(change), -delta);
      assertFault(VarkaZoneFaults.BUCKET_LATE, EARLIER, change, end(change), delta);
      assertFault(VarkaZoneFaults.HALVES_SWAPPED, TO_LOCAL, change, at(change) - 1, delta);
      assertFault(VarkaZoneFaults.HALVES_SWAPPED, EARLIER, change, start(change) - 1, -delta);
    }
  }

  @Test
  @DisplayName("an instant or a window's end one microsecond off in a table, either way, fails the "
      + "row beside it under each rule, and so does the window's start in its end's place")
  void movedWindow() {
    ZoneOffsetTransition gap = tableChanges(LOS_ANGELES, true).getFirst();
    ZoneOffsetTransition overlap = tableChanges(LOS_ANGELES, false).getFirst();
    TableEdit early = VarkaZoneFaults.moved(-1);
    TableEdit late = VarkaZoneFaults.moved(1);
    for (ZoneOffsetTransition change : List.of(gap, overlap)) {
      long delta = delta(change);
      assertFault(early, TO_LOCAL, change, at(change) - 1, delta);
      assertFault(late, TO_LOCAL, change, at(change), -delta);
      assertFault(early, EARLIER, change, end(change) - 1, -delta);
      assertFault(late, EARLIER, change, end(change), delta);
      assertFault(VarkaZoneFaults.START_FOR_END, EARLIER, change, start(change), -delta);
    }
    assertFault(early, GAP_END, gap, start(gap), -1);
    assertFault(late, GAP_END, gap, end(gap) - 1, 1);
    assertFault(early, KEPT, overlap, start(overlap) - 1, -delta(overlap));
    assertFault(late, KEPT, overlap, start(overlap), delta(overlap));
  }

  @Test
  @DisplayName("a window across the edge of two buckets that is entered in one of them fails in "
      + "the other")
  void windowInOneBucket() {
    // The tz database has few such windows, so the rules are made up: an hour, half in each bucket.
    long edge = VarkaZoneTable.ORIGIN + (1_000L << VarkaZoneTable.SHIFT);
    RuleSet gapped = oneChange(edge, ZoneOffset.UTC, ZoneOffset.ofHours(1));
    RuleSet overlapped = oneChange(edge, ZoneOffset.ofHours(1), ZoneOffset.UTC);
    for (RuleSet set : List.of(gapped, overlapped)) {
      ZoneOffsetTransition change = set.rules().getTransitions().getFirst();
      long[] x = {start(change) - 1, start(change), edge - 1, edge, end(change) - 1, end(change)};
      assertFault(VarkaZoneFaults.oneBucket(true), EARLIER, set, x, edge, -delta(change));
      if (change.isGap()) {
        assertFault(VarkaZoneFaults.oneBucket(false), GAP_END, set, x, edge - 1,
            edge - 1 - start(change));
      } else {
        assertFault(VarkaZoneFaults.oneBucket(false), KEPT, set, x, start(change), delta(change));
      }
    }
  }

  /** Rules of one change, half an hour before {@code edge} in UTC. */
  private static RuleSet oneChange(long edge, ZoneOffset before, ZoneOffset after) {
    long at = Math.floorDiv(edge, MICROS) - 1_800;
    ZoneRules rules = ZoneRules.of(before, before, List.of(), List.of(ZoneOffsetTransition.of(
        LocalDateTime.ofEpochSecond(at, 0, before), before, after)), List.of());
    return new RuleSet(0, "made-up/one-change", rules, List.of());
  }

  @Test
  @DisplayName("the wrong choice in a gap or an overlap, and the table of instants read for local "
      + "times, fail inside the window or at its end")
  void wrongChoice() {
    ZoneOffsetTransition gap = tableChanges(LOS_ANGELES, true).getFirst();
    ZoneOffsetTransition overlap = tableChanges(LOS_ANGELES, false).getFirst();
    long[] table = table(EARLIER, LOS_ANGELES);
    assertEquals(Optional.of(new Wrong(end(gap) - 1, end(gap) - 1 - start(gap))),
        firstWrong(EARLIER, GAP_END, LOS_ANGELES, table, beside(GAP_END, gap)));
    assertEquals(Optional.of(new Wrong(start(overlap), delta(overlap))),
        firstWrong(EARLIER, KEPT, LOS_ANGELES, table, beside(KEPT, overlap)));
    // Los Angeles is behind UTC, so a change's instant is a later number than its window's end.
    assertEquals(Optional.of(new Wrong(end(gap), delta(gap))),
        firstWrong(EARLIER, EARLIER, LOS_ANGELES, table(TO_LOCAL, LOS_ANGELES),
            beside(EARLIER, gap)));
  }

  @Test
  @DisplayName("the harness, as the runner, declines a batch with a row outside 1900 to 2100, and "
      + "the table's answer for that row would be wrong")
  void outsideTheYears() {
    long origin = VarkaZoneTable.ORIGIN;
    long limit = VarkaZoneTable.LIMIT;
    long lastOffset =
        VarkaChronoZoneFixtures.javaOffset(LOS_ANGELES.rules(), limit - 1) * MICROS;
    for (Zoned node : List.of(TO_LOCAL, EARLIER)) {
      assertTrue(fills(node, origin, limit - 1), "the years of the table");
      assertFalse(fills(node, origin - 1, 0), "a microsecond before them");
      assertFalse(fills(node, 0, limit), "a microsecond after them");
      long[] table = table(node, LOS_ANGELES);
      for (LocalDate day : List.of(LocalDate.of(1880, 1, 1), LocalDate.of(2100, 7, 1))) {
        long x = day.toEpochDay() * 86_400L * MICROS;
        long off = VarkaChronoZoneFixtures.javaOffset(LOS_ANGELES.rules(), x) * MICROS;
        long error = node instanceof ToLocal ? lastOffset - off : off - lastOffset;
        assertEquals(Optional.of(new Wrong(x, error)),
            firstWrong(node, node, LOS_ANGELES, table, x), day.toString());
      }
    }
  }

  private static boolean fills(Zoned node, long least, long greatest) {
    return VarkaZoneKernels.fill(new Program(node, 0, VarkaZoneTable.LONGS),
        VarkaZoneKernels.data(LOS_ANGELES.id()), ZoneForm.TABLE, least, greatest,
        new long[VarkaZoneTable.LONGS]);
  }
}
