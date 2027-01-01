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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.time.LocalDate;
import java.time.zone.ZoneOffsetTransition;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiFunction;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneFixtures.RuleSet;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Mismatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Points;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Report;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Rule;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Run;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Spec;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;

/**
 * The emitted {@code ToLocal} kernels, with the arguments that the zone data of production writes,
 * against {@code java.time} around every change of offset of every zone of the running JVM. Zones
 * with equal rules are read once. The checks that compare a kernel with itself or with another
 * kernel use no answer of {@code java.time}, so they hold where kernel and oracle might be wrong
 * alike.
 *
 * <p>Around each change a Build reads the edges and one row a minute, and the weekly sweeps ({@code
 * -Dvarka.sweep=true}) one row a second. {@code VarkaZoneLocalSweepSuite} is the way back.
 *
 * <p>No count and no date of the time-zone data is pinned, since each JDK build has its own. The
 * suite prints what it read and how long it took.
 */
@VarkaSuite
public final class VarkaZoneSweepSuite {

  private static final long MICROS = VarkaZoneKernels.MICROS;
  private static final long LEAST = VarkaZoneKernels.LEAST;
  private static final long GREATEST = VarkaZoneKernels.GREATEST;
  private static final long DAY = 86_400L * MICROS;

  /** Seconds: before every change, and the first second of some years. */
  private static final long FROM = Math.floorDiv(LEAST, MICROS);
  private static final long YEAR_2100 = year(2100);
  private static final long YEAR_10000 = year(10_000);

  /** The rows of the two hours either side of a change: those of the weekly sweeps, or a Build. */
  private static final Points WINDOWS =
      Boolean.getBoolean("varka.sweep") ? Points.BOTH : Points.MINUTES;

  /** Every zone id the sweep reads. */
  private static final List<String> IDS = VarkaZoneKernels.allIds();

  /**
   * The zones a broken conversion is tried on: changes stored for decades ahead, yearly rules, two
   * changes and no rule, and a day skipped.
   */
  private static final List<String> FAULT_ZONES =
      List.of("Africa/Casablanca", "America/Los_Angeles", "Asia/Kathmandu", "Pacific/Apia");

  /** {@code ToLocal}'s kernels, one a form, which every test and every worker shares. */
  private static List<Kernel> kernels = List.of();

  private static final LongAdder ROWS = new LongAdder();
  private static long started;
  private static long changesTo2100;
  private static long changesTo10000;

  private static long year(int year) {
    return LocalDate.of(year, 1, 1).toEpochDay() * 86_400L;
  }

  @BeforeAll
  static void emitKernels() {
    started = System.nanoTime();
    kernels = VarkaZoneKernels.FORMS.stream()
        .map(form -> Kernel.of(VarkaZoneKernels.TO_LOCAL, form, VarkaMatrixRuns.BASE)).toList();
  }

  @AfterAll
  static void releaseKernels() {
    kernels.forEach(kernel -> kernel.loader().release());
    System.out.printf("VarkaZoneSweepSuite: tzdata %s, %d ids, %d sets of rules, %d changes before "
        + "2100, %d changes from then to 9999, %d rows, %.1f s%n", VarkaChronoZoneFixtures.tzdata(),
        IDS.size(), VarkaZoneKernels.sets(IDS).size(), changesTo2100, changesTo10000, ROWS.sum(),
        (System.nanoTime() - started) / 1e9);
  }

  /** The kernel of the most steps, which takes a whole run as one batch. */
  private static Kernel widest() {
    return kernels.getLast();
  }

  /** Fails for a wrong row, and for a check that read none. */
  private static Report passes(Report report) {
    ROWS.add(report.rows());
    if (report.first().isPresent()) {
      fail("with tzdata " + VarkaChronoZoneFixtures.tzdata() + ": " + report.first().get());
    }
    assertTrue(report.rows() > 0, "no row was read");
    return report;
  }

  /** Two hours either side of each change before 2100, and the change's edges. */
  private static Report windows(Rule rule, List<String> ids) {
    return VarkaZoneKernels.sweep(new Spec(rule, ids, VarkaZoneKernels.PRODUCTION, kernels,
        WINDOWS, false), FROM, YEAR_2100);
  }

  /** The edges of each change before 2100, each batch with a null row, in the masked body. */
  private static Report withNullRow(Rule rule, List<String> ids) {
    return VarkaZoneKernels.sweep(new Spec(rule, ids, VarkaZoneKernels.PRODUCTION, kernels,
        Points.EDGES, true), FROM, YEAR_2100);
  }

  /** Beside each change from {@code from} to before {@code to}, both the first day of a year. */
  private static Report beside(Rule rule, List<String> ids, List<Kernel> of, int from, int to) {
    return VarkaZoneKernels.sweep(new Spec(rule, ids, VarkaZoneKernels.PRODUCTION, of,
        Points.BESIDE, false), year(from), year(to));
  }

  /** Every year of the yearly rules, 2100 to 9999, in the widest form. */
  private static Report ruleYears(Rule rule, List<String> ids) {
    return beside(rule, ids, List.of(widest()), 2100, 10_000);
  }

  /** The first and the last century of those years in the other forms. */
  private static Report ruleCenturies(Rule rule, List<String> ids) {
    List<Kernel> others = kernels.subList(0, kernels.size() - 1);
    return beside(rule, ids, others, 2100, 2200).plus(beside(rule, ids, others, 9900, 10_000));
  }

  /** One row a batch: far from any change, and at the ends of Spark's range and of a long. */
  private static Report ends(Rule rule, List<String> ids) {
    return VarkaZoneKernels.eachSet(ids, VarkaZoneKernels.PRODUCTION, (set, batch) -> {
      var x = LongStream.builder().add(LEAST).add(LEAST + 1).add(year(1) * MICROS).add(-1).add(0)
          .add(1).add(YEAR_10000 * MICROS - 1).add(GREATEST - 1).add(GREATEST);
      List<ZoneOffsetTransition> changes = VarkaZoneKernels.changes(set.rules(), FROM, YEAR_2100);
      if (!changes.isEmpty()) {
        long first = changes.getFirst().toEpochSecond() * MICROS;
        x.add(first - DAY).add(first - 1).add(changes.getLast().toEpochSecond() * MICROS + DAY);
      }
      long[] sorted = x.build().sorted().toArray();
      int[] each = IntStream.rangeClosed(0, sorted.length).toArray();
      return batch.compare(kernels, sorted, answers(rule, set, sorted), _ -> each, false);
    });
  }

  /**
   * The widest batch across every change, for the zones whose changes end and are no more than the
   * steps of {@code kernel}: from the least instant to the greatest where there is no change, and
   * as wide as a step with no mask is exact for ({@link VarkaZoneLowering#STEP_NO_MASK_MAX_SPAN})
   * where there is one. There the least and the greatest instant are a batch each.
   */
  private static Report wholeLine(Rule rule, List<String> ids, Kernel kernel) {
    return VarkaZoneKernels.eachSet(ids, VarkaZoneKernels.PRODUCTION, (set, batch) -> {
      List<ZoneOffsetTransition> changes = VarkaZoneKernels.changes(set.rules(), FROM, YEAR_10000);
      if (!set.rules().getTransitionRules().isEmpty() || changes.size() > kernel.form().steps()) {
        return null;
      }
      if (changes.isEmpty()) {
        long[] ends = {LEAST, GREATEST};
        return batch.compare(List.of(kernel), ends, answers(rule, set, ends),
            _ -> new int[] {0, 2}, false);
      }
      long[] edges = Run.of(rule, Points.EDGES, changes).x();
      long least = -(1L << 62);
      long[] widest = {LEAST, least, least + VarkaZoneLowering.STEP_NO_MASK_MAX_SPAN, GREATEST};
      long[] x = LongStream.concat(LongStream.of(widest), LongStream.of(edges)).sorted().toArray();
      return batch.compare(List.of(kernel), x, answers(rule, set, x),
          _ -> new int[] {0, 1, x.length - 1, x.length}, false);
    });
  }

  private static long[] answers(Rule rule, RuleSet set, long[] x) {
    return VarkaZoneKernels.answers(rule, DateTimeUtils.getZoneId(set.id()), x);
  }

  @Test
  @DisplayName("every zone id, short name and sampled offset resolves as Spark resolves it, and "
      + "every id of a set of rules fills the arguments of the set's first id")
  void idsOfOneSetFillAlike() {
    int steps = VarkaZoneKernels.RUN;
    var arguments = new LongAdder();
    VarkaChronoZoneFixtures.eachSet(VarkaZoneKernels.sets(IDS), (set, wrong) -> {
      List<ZoneOffsetTransition> changes = VarkaZoneKernels.changes(set.rules(), FROM, YEAR_2100);
      List<ZoneOffsetTransition> stored = set.rules().getTransitions();
      // The sweep walks from change to change, and must meet each one that the rules store.
      if (Collections.indexOfSubList(changes, stored) != 0) {
        wrong.add("the walk to 2100 misses a stored change");
        return;
      }
      int last = Math.max(0, changes.size() - steps);
      for (int c : new int[] {0, last / 2, last}) {
        var run = changes.subList(c, Math.min(c + steps, changes.size()));
        long least = run.isEmpty() ? 0 : run.getFirst().toEpochSecond() * MICROS - 1;
        long greatest = run.isEmpty() ? DAY : run.getLast().toEpochSecond() * MICROS;
        long[] want = null;
        for (String id : set.ids()) {
          VarkaZoneData data = VarkaChronoZone.PROVIDER.of(id);
          assertNotNull(data, id);
          assertEquals(DateTimeUtils.getZoneId(id).getId(), data.id(), id);
          assertEquals(set.rules().isFixedOffset(), data.fixed(), id);
          long[] args = new long[1 + 2 * steps];
          data.toLocalArgs(least, greatest, steps, args, 0);
          want = want == null ? args : want;
          assertArrayEquals(want, args, id + " and " + set.id());
          arguments.increment();
        }
      }
    });
    assertTrue(arguments.sum() >= 3L * IDS.size(), arguments + " fills");
  }

  @Test
  @DisplayName("ToLocal equals java.time two hours either side of every change before 2100, at one "
      + "minute or with -Dvarka.sweep=true at one second, and at the change's edges, in each form")
  void windowAroundEachChange() {
    changesTo2100 = passes(windows(VarkaZoneKernels.TO_LOCAL, IDS)).changes();
  }

  @Test
  @DisplayName("ToLocal equals java.time at the edges of every change before 2100 in the body that "
      + "reads a null row, in each form")
  void edgesBesideNullRow() {
    passes(withNullRow(VarkaZoneKernels.TO_LOCAL, IDS));
  }

  @Test
  @DisplayName("ToLocal equals java.time beside every change from 2100 to 9999")
  void yearsOfTheRules() {
    changesTo10000 = passes(ruleYears(VarkaZoneKernels.TO_LOCAL, IDS)).changes();
    passes(ruleCenturies(VarkaZoneKernels.TO_LOCAL, IDS));
  }

  @Test
  @DisplayName("ToLocal equals java.time before the first change, after the last, at both ends of "
      + "Spark's range, and at the least and the greatest instant a batch may hold")
  void endsOfTheLine() {
    passes(ends(VarkaZoneKernels.TO_LOCAL, IDS));
  }

  @Test
  @DisplayName("a conversion with an answer a microsecond off fails each check against java.time")
  void wrongAnswerIsFound() {
    Rule off = new VarkaZoneKernels.InstantToLocal(1);
    var checks = List.<BiFunction<Rule, List<String>, Report>>of(VarkaZoneSweepSuite::windows,
        VarkaZoneSweepSuite::withNullRow, VarkaZoneSweepSuite::ruleYears,
        VarkaZoneSweepSuite::ruleCenturies, VarkaZoneSweepSuite::ends,
        (rule, ids) -> wholeLine(rule, ids, widest()));
    for (int i = 0; i < checks.size(); i++) {
      String check = "check " + i;
      passes(checks.get(i).apply(VarkaZoneKernels.TO_LOCAL, FAULT_ZONES));
      Report report = checks.get(i).apply(off, FAULT_ZONES);
      Mismatch first = report.first().orElseGet(() -> fail(check + " passed: " + report));
      assertEquals(Long.toString(first.want() - 1), first.got(), check);
      assertTrue(FAULT_ZONES.contains(first.zoneId()), check + ", " + first);
    }
  }

  @Test
  @DisplayName("a batch that spans one change more than its form's steps is declined, and one that "
      + "spans as many is answered")
  void oneChangeTooMany() {
    var declined = new LongAdder();
    VarkaChronoZoneFixtures.eachSet(VarkaZoneKernels.sets(IDS), (set, wrong) -> {
      long[] at = VarkaZoneKernels.changes(set.rules(), FROM, YEAR_2100).stream()
          .mapToLong(change -> change.toEpochSecond() * MICROS).toArray();
      for (Kernel kernel : kernels) {
        int steps = kernel.form().steps();
        long[] args = new long[kernel.longArgs()];
        for (int c = 0; c + steps < at.length; c++) {
          // From just before change c to the instant of change c + steps: the narrowest range of
          // one change too many.
          long least = at[c] - 1;
          long greatest = at[c + steps];
          if (VarkaZoneKernels.PRODUCTION.fill(kernel, set.id(), least, greatest, args)) {
            wrong.add(kernel.form() + " answers from " + least + " to " + greatest);
          }
          declined.increment();
          // The widest range that holds as many as the steps: it starts at the change before c,
          // which a range from its own instant does not span.
          long widest = c == 0 ? at[0] - DAY : at[c - 1];
          if (!VarkaZoneKernels.PRODUCTION.fill(kernel, set.id(), widest, greatest - 1, args)) {
            wrong.add(kernel.form() + " declines from " + widest + " to " + (greatest - 1));
          }
        }
      }
    });
    assertTrue(declined.sum() > 0, "no zone has more changes than the steps");
  }

  @Test
  @DisplayName("a batch of null rows alone answers nulls whatever its storage and its arguments "
      + "hold")
  void nullRowsAlone() {
    RuleSet utc = VarkaZoneKernels.sets(List.of("UTC")).getFirst();
    try (var batch = new VarkaZoneKernels.Batch(utc, VarkaZoneKernels.PRODUCTION)) {
      for (Kernel kernel : kernels) {
        for (int n : new int[] {1, 7, 4097}) {
          assertNull(batch.nulls(kernel, n), kernel.form() + ", " + n + " rows");
        }
      }
    }
  }

  @Test
  @DisplayName("the widest batch a kernel takes, across every change of a zone, is answered as "
      + "java.time answers, and one from the least instant to the greatest only with no change")
  void theWholeLineInOneBatch() {
    for (Kernel kernel : kernels) {
      passes(wholeLine(VarkaZoneKernels.TO_LOCAL, IDS, kernel));
    }
    VarkaChronoZoneFixtures.eachSet(VarkaZoneKernels.sets(IDS), (set, wrong) -> {
      boolean fixed = VarkaZoneKernels.changes(set.rules(), FROM, YEAR_2100).isEmpty();
      for (Kernel kernel : kernels) {
        long[] args = new long[kernel.longArgs()];
        if (VarkaZoneKernels.PRODUCTION.fill(kernel, set.id(), LEAST, GREATEST, args) != fixed) {
          wrong.add(kernel.form() + (fixed ? " declines" : " answers") + " the whole line");
        }
      }
    });
  }

  @Test
  @DisplayName("ToLocal rises strictly inside a segment: a second later is a second later")
  void risesInsideEachSegment() {
    passes(VarkaZoneKernels.eachSet(IDS, VarkaZoneKernels.PRODUCTION, (set, batch) ->
        VarkaZoneKernels.eachRun(set, batch, VarkaZoneKernels.TO_LOCAL, Points.MINUTES, FROM,
            YEAR_2100, run -> {
              long[] x = run.x();
              long[] local = batch.answers(widest(), x);
              int next = 0;
              for (int i = 0; i < x.length; i++) {
                if (next < run.changes().size()
                    && x[i] >= run.changes().get(next).toEpochSecond() * MICROS) {
                  // A change lies between this row and the one before it.
                  next++;
                } else if (i > 0 && local[i] - local[i - 1] != x[i] - x[i - 1]) {
                  return new Mismatch(set.id(), widest().form(), x[i], Long.toString(local[i]),
                      local[i - 1] + x[i] - x[i - 1]);
                }
              }
              return null;
            })));
  }

  @Test
  @DisplayName("every form that covers a batch gives the same rows, and a batch split in two gives "
      + "the rows of the whole")
  void formsAndHalvesAgree() {
    passes(VarkaZoneKernels.eachSet(IDS, VarkaZoneKernels.PRODUCTION, (set, batch) ->
        VarkaZoneKernels.eachRun(set, batch, VarkaZoneKernels.TO_LOCAL, Points.MINUTES, FROM,
            YEAR_2100, run -> {
              long[] x = run.x();
              long[] whole = batch.answers(widest(), x);
              int[] halves = {0, x.length / 2, x.length};
              return batch.compare(kernels, x, whole, kernel -> kernel == widest() ? halves
                  : run.batches(VarkaZoneKernels.TO_LOCAL, kernel.form().steps()), false);
            })));
  }
}
