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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Filler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Mismatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Points;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Report;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Rule;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Spec;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneLocalFaults.StepEdit;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneLocalRules.Case;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneLocalRules.Kernels;

/**
 * The sweep of {@link VarkaZoneLocalSweepSuite} over four zones, and its two checks that read no
 * answer of {@code java.time}, each run on the broken arguments of {@link VarkaZoneLocalFaults}.
 * One kernel is swept at a time, since a sweep of several stops at the first that is wrong and
 * would show nothing of the others. Each step of each form is broken alone, so that no step can go
 * unread. {@code ToLocal}'s kernels are swept in the same way.
 *
 * <p>A test asserts the first wrong row, worked out from {@code java.time}'s changes, and what the
 * kernel gives there.
 */
@VarkaSuite
public final class VarkaZoneLocalFaultSuite {

  private static final long MICROS = VarkaZoneKernels.MICROS;
  private static final long FROM = VarkaZoneLocalRules.FROM;
  private static final long TO = VarkaZoneLocalRules.YEAR_2100;

  /**
   * As in {@link VarkaZonePlantedFaultSuite}. In the last, two gaps come one after the other, so
   * between them the four have a gap and an overlap in each step of a batch of eight changes.
   */
  private static final List<String> ZONES =
      List.of("Africa/Casablanca", "America/Los_Angeles", "Asia/Kathmandu", "Pacific/Apia");
  private static final String FIRST = ZONES.getFirst();
  private static final String LOS_ANGELES = "America/Los_Angeles";
  private static final String KATHMANDU = "Asia/Kathmandu";

  private static Kernels kernels = new Kernels(Map.of());
  private static List<Kernel> toLocal = List.of();

  @BeforeAll
  static void emitKernels() {
    kernels = Kernels.emit();
    toLocal = VarkaZoneKernels.FORMS.stream()
        .map(form -> Kernel.of(VarkaZoneKernels.TO_LOCAL, form, VarkaMatrixRuns.BASE)).toList();
  }

  @AfterAll
  static void releaseKernels() {
    kernels.release();
    toLocal.forEach(kernel -> kernel.loader().release());
  }

  /** A conversion and its kernels, one a form. */
  private record Conversion(Rule rule, List<Kernel> kernels) {}

  /** The five cases of the way back, and {@code ToLocal}. */
  private static List<Conversion> conversions() {
    var all = new ArrayList<Conversion>();
    for (Case of : Case.values()) {
      all.add(new Conversion(of.rule(), kernels.of(of)));
    }
    all.add(new Conversion(VarkaZoneKernels.TO_LOCAL, toLocal));
    return all;
  }

  private static Report sweep(
      Rule rule, Kernel kernel, Filler filler, List<String> zones, Points points) {
    Report report = VarkaZoneKernels.sweep(
        new Spec(rule, zones, filler, List.of(kernel), points, false), FROM, TO);
    assertEquals(zones.size(), report.sets());
    return report;
  }

  /** The sweep of the edges with {@code edit} made to one step of each batch. */
  private static Report sweep(Rule rule, Kernel kernel, int step, StepEdit edit) {
    return sweep(rule, kernel,
        VarkaZoneLocalFaults.edited(VarkaZoneLocalFaults.oneStep(step, edit)), ZONES, Points.EDGES);
  }

  private static List<ZoneOffsetTransition> changes(String zone) {
    return VarkaZoneKernels.changes(ZoneId.of(zone).getRules(), FROM, TO);
  }

  private static long at(ZoneOffsetTransition change) {
    return change.toEpochSecond() * MICROS;
  }

  private static long delta(ZoneOffsetTransition change) {
    return change.getDuration().getSeconds() * MICROS;
  }

  /** A change of one of {@link #ZONES}. */
  private record Change(String zone, ZoneOffsetTransition change) {}

  /**
   * The first change, in the order a sweep reads them, that is {@code wanted} and that step {@code
   * step} of a kernel of {@code steps} steps stands for.
   */
  private static Change first(int steps, int step, Predicate<ZoneOffsetTransition> wanted) {
    for (String zone : ZONES) {
      List<ZoneOffsetTransition> changes = changes(zone);
      for (int c = step; c < changes.size(); c += steps) {
        if (wanted.test(changes.get(c))) {
          return new Change(zone, changes.get(c));
        }
      }
    }
    return fail("no zone has such a change in step " + step + " of " + steps);
  }

  /** Asserts that the first wrong row is {@code operand}'s, {@code error} from the right answer. */
  private static void assertWrong(Report report, Kernel kernel, String zone, long operand,
      long want, long error) {
    assertEquals(Optional.of(
        new Mismatch(zone, kernel.form(), operand, Long.toString(want + error), want)),
        report.first());
  }

  private static void assertPasses(Report report) {
    assertEquals(Optional.empty(), report.first());
    assertTrue(report.rows() > 0, "no row was read");
  }

  @Test
  @DisplayName("with no fault the sweep of the four zones passes for each conversion, in each form "
      + "alone")
  void noFault() {
    for (Conversion conversion : conversions()) {
      for (Kernel kernel : conversion.kernels()) {
        for (Points points : List.of(Points.EDGES, Points.MINUTES)) {
          assertPasses(sweep(
              conversion.rule(), kernel, VarkaZoneKernels.PRODUCTION, ZONES, points));
        }
      }
    }
  }

  @Test
  @DisplayName("a batch's first offset a microsecond off fails the first row of each conversion, "
      + "in each form alone")
  void firstOffset() {
    ZoneOffsetTransition change = changes(FIRST).getFirst();
    Filler broken = VarkaZoneLocalFaults.edited(VarkaZoneLocalFaults.FIRST_OFFSET);
    for (Conversion conversion : conversions()) {
      Rule rule = conversion.rule();
      long row = rule.points(change, Points.EDGES)[0];
      long want = rule.expected(ZoneId.of(FIRST), row, rule.kept(change));
      for (Kernel kernel : conversion.kernels()) {
        assertWrong(sweep(rule, kernel, broken, ZONES, Points.EDGES), kernel, FIRST, row, want,
            rule == VarkaZoneKernels.TO_LOCAL ? 1 : -1);
      }
    }
  }

  @Test
  @DisplayName("another zone's rules, as a driver's would be, fail each conversion, in each form "
      + "alone")
  void anotherZonesRules() {
    // Kathmandu has two changes, so no form with steps declines the batches of the other zone.
    Filler broken = VarkaZoneKernels.production(_ -> VarkaChronoZone.PROVIDER.of(KATHMANDU));
    ZoneOffsetTransition change = changes(LOS_ANGELES).getFirst();
    for (Conversion conversion : conversions()) {
      Rule rule = conversion.rule();
      long row = rule.points(change, Points.EDGES)[0];
      long want = rule.expected(ZoneId.of(LOS_ANGELES), row, rule.kept(change));
      long got = rule.expected(ZoneId.of(KATHMANDU), row, rule.kept(change));
      for (Kernel kernel : conversion.kernels()) {
        assertWrong(sweep(rule, kernel, broken, List.of(LOS_ANGELES), Points.EDGES), kernel,
            LOS_ANGELES, row, want, got - want);
      }
    }
  }

  @Test
  @DisplayName("the start of a window in the place of its end fails at the start, and a change "
      + "that comes early to ToLocal where it comes, in each step of each form alone")
  void startForEnd() {
    for (Kernel kernel : kernels.withSteps(Case.EARLIER)) {
      int steps = kernel.form().steps();
      for (int step = 0; step < steps; step++) {
        Change c = first(steps, step, _ -> true);
        long start = VarkaZoneLocalRules.start(c.change());
        assertWrong(sweep(Case.EARLIER.rule(), kernel, step, VarkaZoneLocalFaults.START_FOR_END),
            kernel, c.zone(), start, Case.EARLIER.rule().expected(ZoneId.of(c.zone()), start),
            -delta(c.change()));
      }
    }
    for (Kernel kernel : toLocal) {
      int steps = kernel.form().steps();
      for (int step = 0; step < steps; step++) {
        Change c = first(steps, step, _ -> true);
        long early = at(c.change()) - Math.abs(delta(c.change()));
        assertWrong(
            sweep(VarkaZoneKernels.TO_LOCAL, kernel, step, VarkaZoneLocalFaults.START_FOR_END),
            kernel, c.zone(), early,
            VarkaZoneKernels.TO_LOCAL.expected(ZoneId.of(c.zone()), early), delta(c.change()));
      }
    }
  }

  @Test
  @DisplayName("the kept offset ignored fails at the start of an overlap whose later offset is "
      + "kept, in each step of each form alone, and passes where another is")
  void keptOffsetIgnored() {
    StepEdit ignored = VarkaZoneLocalFaults.WINDOW_IGNORED;
    for (Kernel kernel : kernels.withSteps(Case.KEPT_AFTER)) {
      int steps = kernel.form().steps();
      for (int step = 0; step < steps; step++) {
        Change c = first(steps, step, ZoneOffsetTransition::isOverlap);
        // The first local time of an overlap, under the later offset, is the change's instant.
        assertWrong(sweep(Case.KEPT_AFTER.rule(), kernel, step, ignored), kernel, c.zone(),
            VarkaZoneLocalRules.start(c.change()), at(c.change()), delta(c.change()));
        assertPasses(sweep(Case.KEPT_BEFORE.rule(), kernel, step, ignored));
        assertPasses(sweep(Case.KEPT_NEITHER.rule(), kernel, step, ignored));
      }
    }
  }

  @Test
  @DisplayName("the gap's end not taken fails a microsecond into a gap, in each step of each form "
      + "alone")
  void gapEndNotTaken() {
    for (Kernel kernel : kernels.withSteps(Case.GAP_END)) {
      int steps = kernel.form().steps();
      for (int step = 0; step < steps; step++) {
        Change c = first(steps, step, ZoneOffsetTransition::isGap);
        // The first local time of a gap is the change's instant under the offset before it too.
        assertWrong(sweep(Case.GAP_END.rule(), kernel, step, VarkaZoneLocalFaults.WINDOW_IGNORED),
            kernel, c.zone(), VarkaZoneLocalRules.start(c.change()) + 1, at(c.change()), 1);
      }
    }
  }

  @Test
  @DisplayName("local times taken for instants fail at the end of a window with steps, and with no "
      + "step answer a batch inside it")
  void instantLine() {
    // Behind UTC a change's instant is a later number than its window. Where the greater of the two
    // offsets is UTC, as in the first change of Casablanca, it is the window's end, and is right.
    ZoneOffsetTransition change = changes(LOS_ANGELES).getFirst();
    Rule rule = Case.EARLIER.rule();
    ZoneId zone = ZoneId.of(LOS_ANGELES);
    for (Kernel kernel : kernels.of(Case.EARLIER)) {
      Report report = sweep(rule, kernel, VarkaZoneLocalFaults.INSTANT_LINE, List.of(LOS_ANGELES),
          Points.EDGES);
      if (kernel.form() == ZoneForm.ONE) {
        long start = VarkaZoneLocalRules.start(change);
        assertEquals(Optional.of(new Mismatch(LOS_ANGELES, kernel.form(), start,
            VarkaZoneKernels.ANSWERED, rule.expected(zone, start))), report.first());
      } else {
        long end = VarkaZoneLocalRules.end(change);
        assertWrong(report, kernel, LOS_ANGELES, end, rule.expected(zone, end), delta(change));
      }
    }
  }

  @Test
  @DisplayName("the check outside the windows fails at the end of an overlap that one rule finds "
      + "late")
  void rulesThatDiffer() {
    Kernel widest = kernels.widest(Case.GAP_END);
    assertPasses(VarkaZoneLocalRules.sameOutsideWindows(
        ZONES, VarkaZoneKernels.PRODUCTION, kernels, Points.EDGES));
    Change c = first(1, 0, ZoneOffsetTransition::isOverlap);
    long end = VarkaZoneLocalRules.end(c.change());
    Filler broken = VarkaZoneLocalFaults.edited(
        VarkaZoneLocalFaults.everyStep(VarkaZoneLocalFaults.GAP_END_LATE));
    assertWrong(VarkaZoneLocalRules.sameOutsideWindows(ZONES, broken, kernels, Points.EDGES),
        widest, c.zone(), end, Case.EARLIER.rule().expected(ZoneId.of(c.zone()), end),
        delta(c.change()));
  }

  @Test
  @DisplayName("the check there and back fails at the start of an overlap where the kept offset is "
      + "ignored, in each form alone")
  void notBack() {
    Kernel widest = toLocal.getLast();
    Change c = first(1, 0, ZoneOffsetTransition::isOverlap);
    Filler broken = VarkaZoneLocalFaults.edited(
        VarkaZoneLocalFaults.everyStep(VarkaZoneLocalFaults.WINDOW_IGNORED));
    for (Kernel kernel : kernels.withSteps(Case.KEPT_AFTER)) {
      assertPasses(VarkaZoneLocalRules.thereAndBack(ZONES, VarkaZoneKernels.PRODUCTION, widest,
          List.of(kernel), Points.EDGES));
      assertWrong(VarkaZoneLocalRules.thereAndBack(
          ZONES, broken, widest, List.of(kernel), Points.EDGES), kernel, c.zone(),
          VarkaZoneLocalRules.start(c.change()), at(c.change()), delta(c.change()));
    }
  }
}
