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
import java.time.zone.ZoneOffsetTransition;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Mismatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Points;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Report;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Rule;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Spec;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneLocalRules.Case;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneLocalRules.Kernels;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneLocalRules.LocalToInstant;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;

/**
 * The emitted {@code ToInstant} and {@code ToInstantKept} kernels of each form of steps, with the
 * arguments that the zone data of production writes, against {@code java.time} around every gap and
 * every overlap of every zone of the running JVM. {@link VarkaZoneSweepSuite} is the other
 * direction, and {@link VarkaZoneLocalTableSuite} has the kernels that read a table.
 *
 * <p>Around each window a Build reads its edges and one row a minute. The weekly sweeps ({@code
 * -Dvarka.sweep=true}) read one row a second there, and every window of the years 2100 to 9999,
 * where a Build reads those of the first and of the last century.
 */
@VarkaSuite
public final class VarkaZoneLocalSweepSuite {

  private static final long MICROS = VarkaZoneKernels.MICROS;
  private static final long DAY = 86_400L * MICROS;
  private static final long FROM = VarkaZoneLocalRules.FROM;
  private static final long YEAR_2100 = VarkaZoneLocalRules.YEAR_2100;

  /** The least and the greatest local time a batch may hold: 36 hours inside the ends of a long. */
  private static final long LEAST = Long.MIN_VALUE + 2 * VarkaBatchArgs.MAX_OFFSET_MICROS;
  private static final long GREATEST = Long.MAX_VALUE - 2 * VarkaBatchArgs.MAX_OFFSET_MICROS;

  /** Whether this is a run of the weekly sweeps. */
  private static final boolean SWEEP = Boolean.getBoolean("varka.sweep");

  /** The rows from two hours before a window to two hours after it. */
  private static final Points WINDOWS = SWEEP ? Points.BOTH : Points.MINUTES;

  /** Every zone id the sweep reads. */
  private static final List<String> IDS = VarkaZoneKernels.allIds();

  /** As in {@link VarkaZoneSweepSuite}: the zones a broken conversion is tried on. */
  private static final List<String> FAULT_ZONES =
      List.of("Africa/Casablanca", "America/Los_Angeles", "Asia/Kathmandu", "Pacific/Apia");

  private static Kernels kernels = new Kernels(Map.of());
  private static List<Kernel> toLocal = List.of();

  private static final LongAdder ROWS = new LongAdder();
  private static long started;

  @BeforeAll
  static void emitKernels() {
    started = System.nanoTime();
    kernels = Kernels.emit();
    toLocal = List.of(
        Kernel.of(VarkaZoneKernels.TO_LOCAL, ZoneForm.STEPS_8, VarkaMatrixRuns.BASE));
  }

  @AfterAll
  static void releaseKernels() {
    kernels.release();
    toLocal.forEach(kernel -> kernel.loader().release());
    System.out.printf("VarkaZoneLocalSweepSuite: tzdata %s, %d ids, rows of %s, %d local rows, "
        + "%.1f s for the rules%n", VarkaChronoZoneFixtures.tzdata(), IDS.size(), WINDOWS,
        ROWS.sum(), (System.nanoTime() - started) / 1e9);
  }

  /** Fails for a wrong row, and for a check that read none. */
  private static void passes(Report report) {
    ROWS.add(report.rows());
    if (report.first().isPresent()) {
      fail("with tzdata " + VarkaChronoZoneFixtures.tzdata() + ": " + report.first().get());
    }
    assertTrue(report.rows() > 0, "no row was read");
  }

  /** A comparison with {@code java.time} over some zones, by some kernels of one rule. */
  private interface Check {
    Report run(Rule rule, List<String> ids, List<Kernel> of);
  }

  private static Report sweep(Rule rule, List<String> ids, List<Kernel> of, Points points,
      boolean nullFirst, long from, long to) {
    return VarkaZoneKernels.sweep(
        new Spec(rule, ids, VarkaZoneKernels.PRODUCTION, of, points, nullFirst), from, to);
  }

  /** Two hours either side of each window before 2100, and the window's edges. */
  private static Report windows(Rule rule, List<String> ids, List<Kernel> of) {
    return sweep(rule, ids, of, WINDOWS, false, FROM, YEAR_2100);
  }

  /** The edges of each window before 2100, each batch with a null row, in the masked body. */
  private static Report withNullRow(Rule rule, List<String> ids, List<Kernel> of) {
    return sweep(rule, ids, of, Points.EDGES, true, FROM, YEAR_2100);
  }

  /** Beside each window of the first and of the last century of the years 2100 to 9999. */
  private static Report ruleCenturies(Rule rule, List<String> ids, List<Kernel> of) {
    return sweep(rule, ids, of, Points.BESIDE, false, YEAR_2100, year(2200))
        .plus(sweep(rule, ids, of, Points.BESIDE, false, year(9900), year(10_000)));
  }

  /** One row a batch: far from any window, and at the ends of Spark's range and of a long. */
  private static Report ends(Rule rule, List<String> ids, List<Kernel> of) {
    return VarkaZoneKernels.eachSet(ids, VarkaZoneKernels.PRODUCTION, (set, batch) -> {
      var x = LongStream.builder().add(LEAST).add(LEAST + 1).add(year(1) * MICROS)
          .add(year(10_000) * MICROS - 1).add(GREATEST - 1).add(GREATEST);
      List<ZoneOffsetTransition> changes = VarkaZoneKernels.changes(set.rules(), FROM, YEAR_2100);
      if (!changes.isEmpty()) {
        x.add(VarkaZoneLocalRules.start(changes.getFirst()) - DAY)
            .add(VarkaZoneLocalRules.end(changes.getLast()) + DAY);
      }
      long[] sorted = x.build().sorted().toArray();
      // Far from a window no kernel looks at the offset to keep, so UTC's will do.
      long[] kept = rule.inputs() == 1 ? null : new long[sorted.length];
      long[] want =
          VarkaZoneKernels.answers(rule, DateTimeUtils.getZoneId(set.id()), sorted, kept);
      int[] each = IntStream.rangeClosed(0, sorted.length).toArray();
      return batch.compare(of, sorted, kept, want, _ -> each, false, false);
    });
  }

  private static long year(int year) {
    return LocalDate.of(year, 1, 1).toEpochDay() * 86_400L;
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Case.class)
  @DisplayName("each rule equals java.time from two hours before every window before 2100 to two "
      + "hours after it, at one minute or with -Dvarka.sweep=true at one second, and at its edges, "
      + "in each form; with no step a batch inside a window is declined")
  void aroundEachWindow(Case of) {
    passes(windows(of.rule(), IDS, kernels.of(of)));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Case.class)
  @DisplayName("each rule equals java.time at the edges of every window before 2100 in the body "
      + "that reads a null row, in each form")
  void edgesBesideNullRow(Case of) {
    passes(withNullRow(of.rule(), IDS, kernels.of(of)));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Case.class)
  @DisplayName("each rule equals java.time beside every window of 2100 to 2199 and 9900 to 9999 in "
      + "each form, and with -Dvarka.sweep=true of every year between in the widest")
  void yearsOfTheRules(Case of) {
    passes(ruleCenturies(of.rule(), IDS, kernels.of(of)));
    if (SWEEP) {
      passes(sweep(of.rule(), IDS, List.of(kernels.widest(of)), Points.BESIDE, false, YEAR_2100,
          year(10_000)));
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Case.class)
  @DisplayName("each rule equals java.time before the first window, after the last, at both ends "
      + "of Spark's range, and at the least and the greatest local time a batch may hold")
  void endsOfTheLine(Case of) {
    passes(ends(of.rule(), IDS, kernels.of(of)));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Case.class)
  @DisplayName("an answer a microsecond off fails each check against java.time, in each form alone")
  void wrongAnswerIsFound(Case of) {
    var off = new LocalToInstant(of, 1);
    var checks = List.<Check>of(VarkaZoneLocalSweepSuite::windows,
        VarkaZoneLocalSweepSuite::withNullRow, VarkaZoneLocalSweepSuite::ruleCenturies,
        VarkaZoneLocalSweepSuite::ends);
    for (int i = 0; i < checks.size(); i++) {
      // One kernel at a time: a check stops at its first wrong row, so of several only the first
      // would be shown to fail.
      for (Kernel kernel : kernels.of(of)) {
        String check = "check " + i + ", " + kernel.form();
        passes(checks.get(i).run(of.rule(), FAULT_ZONES, List.of(kernel)));
        Report report = checks.get(i).run(off, FAULT_ZONES, List.of(kernel));
        Mismatch first = report.first().orElseGet(() -> fail(check + " passed: " + report));
        assertEquals(kernel.form(), first.form(), check);
        assertEquals(Long.toString(first.want() - 1), first.got(), check);
      }
    }
  }

  @Test
  @DisplayName("outside every window each rule gives the same instant")
  void sameOutsideWindows() {
    passes(VarkaZoneLocalRules.sameOutsideWindows(
        IDS, VarkaZoneKernels.PRODUCTION, kernels, WINDOWS));
  }

  @Test
  @DisplayName("there and back: the local time of an instant, with the offset of that instant to "
      + "keep, is the instant")
  void thereAndBack() {
    passes(VarkaZoneLocalRules.thereAndBack(IDS, VarkaZoneKernels.PRODUCTION, toLocal.getFirst(),
        kernels.withSteps(Case.KEPT_AFTER), WINDOWS));
  }

  private static boolean fills(Kernel kernel, String zoneId, long least, long greatest) {
    return VarkaZoneKernels.PRODUCTION.fill(
        kernel, zoneId, least, greatest, new long[kernel.longArgs()]);
  }

  @Test
  @DisplayName("a local batch that touches one window more than its form's steps is declined, and "
      + "one that touches as many is answered")
  void oneWindowTooMany() {
    var declined = new LongAdder();
    VarkaChronoZoneFixtures.eachSet(VarkaZoneKernels.sets(IDS), (set, wrong) -> {
      List<ZoneOffsetTransition> changes = VarkaZoneKernels.changes(set.rules(), FROM, YEAR_2100);
      long[] lo = changes.stream().mapToLong(VarkaZoneLocalRules::start).toArray();
      long[] hi = changes.stream().mapToLong(VarkaZoneLocalRules::end).toArray();
      for (List<Kernel> ofRoot : kernels.byRoot().values()) {
        for (Kernel kernel : ofRoot) {
          int steps = kernel.form().steps();
          for (int c = 0; c + steps < lo.length; c++) {
            // The narrowest range that touches windows c to c + steps: from the last local time of
            // the first of them to the first of the last, or with no step one local time.
            long greatest = lo[c + steps];
            long least = Math.min(hi[c] - 1, greatest);
            if (fills(kernel, set.id(), least, greatest)) {
              wrong.add(kernel.form() + " answers from " + least + " to " + greatest);
            }
            declined.increment();
            // The widest that touches as many as the steps: from the end of the window before c.
            long widest = c == 0 ? lo[0] - DAY : hi[c - 1];
            if (!fills(kernel, set.id(), widest, greatest - 1)) {
              wrong.add(kernel.form() + " declines from " + widest + " to " + (greatest - 1));
            }
          }
        }
      }
    });
    assertTrue(declined.sum() > 0, "no zone has more windows than the steps");
  }

  @Test
  @DisplayName("a local batch within 36 hours of an end of a long is declined, and so is one wider "
      + "than LOCAL_MAX_SPAN")
  void tooFarOrTooWide() {
    long half = VarkaBatchArgs.LOCAL_MAX_SPAN / 2 + 1;
    VarkaChronoZoneFixtures.eachSet(VarkaZoneKernels.sets(IDS), (set, wrong) -> {
      for (List<Kernel> ofRoot : kernels.byRoot().values()) {
        for (Kernel kernel : ofRoot) {
          if (!fills(kernel, set.id(), LEAST, LEAST)
              || !fills(kernel, set.id(), GREATEST, GREATEST)) {
            wrong.add(kernel.form() + " declines the least or the greatest local time");
          }
          if (fills(kernel, set.id(), LEAST - 1, LEAST - 1)
              || fills(kernel, set.id(), GREATEST + 1, GREATEST + 1)) {
            wrong.add(kernel.form() + " answers a microsecond past an end");
          }
          if (fills(kernel, set.id(), -half, half)) {
            wrong.add(kernel.form() + " answers a batch that is too wide");
          }
        }
      }
    });
  }
}
