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

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneFaults.StepEdit;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Filler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Mismatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Points;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Report;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Run;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Spec;

/**
 * The checks of {@link VarkaZoneSweepSuite} over four zones, each run on a broken input of
 * {@link VarkaZoneFaults}. A test asserts where its fault shows first and what the row there holds,
 * so that no check passes, and none fails, for another reason. What to expect is worked out from
 * {@code java.time}'s changes, as each JDK build has its own zone data.
 */
@VarkaSuite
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

  @BeforeAll
  static void emitKernels() {
    kernels = VarkaZoneKernels.FORMS.stream()
        .map(form -> Kernel.of(VarkaZoneKernels.TO_LOCAL, form, VarkaMatrixRuns.BASE)).toList();
  }

  @AfterAll
  static void releaseKernels() {
    kernels.forEach(kernel -> kernel.loader().release());
  }

  private static Report sweep(Filler filler, Points points, List<Kernel> of) {
    Report report = VarkaZoneKernels.sweep(
        new Spec(VarkaZoneKernels.TO_LOCAL, ZONES, filler, of, points, false), FROM, TO);
    assertEquals(ZONES.size(), report.sets());
    return report;
  }

  private static Report sweep(StepEdit edit, Points points) {
    return sweep(VarkaZoneKernels.production(VarkaZoneFaults.edited(edit)), points, kernels);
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
    assertWrong(sweep(VarkaZoneFaults.EARLY, Points.EDGES), ZoneForm.STEPS_2, at(change) - 1,
        delta(change));
    Report seconds = sweep(VarkaZoneFaults.EARLY, Points.SECONDS);
    assertEquals(Optional.empty(), seconds.first());
    assertTrue(seconds.rows() > 0);
  }

  @Test
  @DisplayName("a threshold one microsecond late, which is > for >=, fails at the change itself")
  void lateThreshold() {
    ZoneOffsetTransition change = changes(FIRST).getFirst();
    for (Points points : List.of(Points.EDGES, Points.SECONDS)) {
      assertWrong(sweep(VarkaZoneFaults.LATE, points), ZoneForm.STEPS_2, at(change),
          -delta(change));
    }
  }

  @Test
  @DisplayName("a delta with its sign flipped fails from the change on")
  void negatedDelta() {
    ZoneOffsetTransition change = changes(FIRST).getFirst();
    assertWrong(sweep(VarkaZoneFaults.NEGATED, Points.EDGES), ZoneForm.STEPS_2, at(change),
        -2 * delta(change));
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
    // adds its delta again. A blend puts in the sum of both deltas, whatever the first step did.
    long again = delta(changes.get(1));
    long error = VarkaMatrixRuns.BASE.zoneStep() == ZoneStep.BLEND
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
}
