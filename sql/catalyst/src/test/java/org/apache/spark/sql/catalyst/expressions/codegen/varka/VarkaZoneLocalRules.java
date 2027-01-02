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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.zone.ZoneOffsetTransition;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Filler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Mismatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Points;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Report;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;

/**
 * The way back for the sweep of {@link VarkaZoneKernels}: a local time to its instant, under each
 * rule for a time that a change of offset skips, a gap, or repeats, an overlap. Those times are the
 * change's window. Here too are the kernels of the rules, and the two checks that read no answer of
 * {@code java.time}, which take their {@link Filler} so that a test can break it.
 */
final class VarkaZoneLocalRules {

  private static final long MICROS = VarkaZoneKernels.MICROS;

  /** Seconds: before every change, and the first second of 2100. */
  static final long FROM = Math.floorDiv(VarkaZoneKernels.LEAST, MICROS);
  static final long YEAR_2100 = LocalDate.of(2100, 1, 1).toEpochDay() * 86_400L;

  private VarkaZoneLocalRules() {
  }

  /** A rule, and for the one that keeps an offset, which offset the rows of a change keep. */
  enum Case {
    EARLIER, GAP_END, KEPT_BEFORE, KEPT_AFTER, KEPT_NEITHER;

    boolean keeps() {
      return switch (this) {
        case EARLIER, GAP_END -> false;
        case KEPT_BEFORE, KEPT_AFTER, KEPT_NEITHER -> true;
      };
    }

    Zoned root() {
      var local = new ColumnRef(0, LaneType.LONG);
      return switch (this) {
        case EARLIER -> new ToInstant(local, 0, Resolve.EARLIER);
        case GAP_END -> new ToInstant(local, 0, Resolve.GAP_END);
        case KEPT_BEFORE, KEPT_AFTER, KEPT_NEITHER ->
            new ToInstantKept(local, new ColumnRef(1, LaneType.LONG), 0);
      };
    }

    /** The conversion with the answers of {@code java.time}. */
    LocalToInstant rule() {
      return new LocalToInstant(this, 0);
    }
  }

  /** The first local time of the window of {@code change}. */
  static long start(ZoneOffsetTransition change) {
    return (change.toEpochSecond() + Math.min(change.getOffsetBefore().getTotalSeconds(),
        change.getOffsetAfter().getTotalSeconds())) * MICROS;
  }

  /** The first local time past the window of {@code change}. */
  static long end(ZoneOffsetTransition change) {
    return (change.toEpochSecond() + Math.max(change.getOffsetBefore().getTotalSeconds(),
        change.getOffsetAfter().getTotalSeconds())) * MICROS;
  }

  /** Its answers are {@code error} microseconds late: 0, or a fault that a test plants. */
  record LocalToInstant(Case of, long error) implements VarkaZoneKernels.Rule {

    @Override
    public VarkaVectorIR root() {
      return of.root();
    }

    @Override
    public int inputs() {
      return of.keeps() ? 2 : 1;
    }

    @Override
    public long[] points(ZoneOffsetTransition change, Points which) {
      long lo = start(change);
      long hi = end(change);
      long[] edges = {lo - 1, lo, lo + 1, lo + (hi - lo) / 2, hi - 1, hi, hi + 1};
      long[] points = switch (which) {
        case BESIDE -> new long[] {lo - 1, lo, hi - 1, hi};
        case EDGES -> edges;
        case SECONDS -> withWindow(new long[0], lo, hi, 1);
        case MINUTES -> withWindow(edges, lo, hi, 60);
        case BOTH -> withWindow(edges, lo, hi, 1);
      };
      Arrays.sort(points);
      return points;
    }

    /**
     * {@code first}, then every {@code step} seconds from two hours before the window to two hours
     * after it. Every other one is the last microsecond of its second, as in vechrono's sweep.
     */
    private static long[] withWindow(long[] first, long lo, long hi, int step) {
      long from = lo - VarkaZoneKernels.WINDOW * MICROS;
      long until = hi + VarkaZoneKernels.WINDOW * MICROS;
      int count = Math.toIntExact(Math.ceilDiv(until - from, step * MICROS));
      long[] points = Arrays.copyOf(first, first.length + count);
      for (int i = 0; i < count; i++) {
        points[first.length + i] = from + i * (step * MICROS) + i % 2 * (MICROS - 1);
      }
      return points;
    }

    @Override
    public long[] cuts(ZoneOffsetTransition change) {
      return new long[] {start(change), end(change)};
    }

    @Override
    public boolean declinesBetweenCuts() {
      return true;
    }

    @Override
    public long kept(ZoneOffsetTransition change) {
      int before = change.getOffsetBefore().getTotalSeconds();
      int after = change.getOffsetAfter().getTotalSeconds();
      return MICROS * switch (of) {
        case EARLIER, GAP_END -> 0;
        case KEPT_BEFORE -> before;
        case KEPT_AFTER -> after;
        case KEPT_NEITHER -> {
          int greater = Math.max(before, after) + 900;
          yield greater <= ZoneOffset.MAX.getTotalSeconds() ? greater
              : Math.min(before, after) - 900;
        }
      };
    }

    @Override
    public long expected(ZoneId zone, long operand) {
      return expected(zone, operand, 0);
    }

    @Override
    public long expected(ZoneId zone, long operand, long kept) {
      LocalDateTime local = VarkaChronoZoneFixtures.local(operand);
      ZonedDateTime answer = switch (of) {
        case EARLIER -> local.atZone(zone);
        case GAP_END -> {
          // Spark converts a date as its midnight, so at a midnight the answer is the date's.
          if (local.toLocalTime().equals(LocalTime.MIDNIGHT)) {
            yield local.toLocalDate().atStartOfDay(zone);
          }
          ZoneOffsetTransition change = zone.getRules().getTransition(local);
          yield change != null && change.isGap() ? change.getInstant().atZone(zone)
              : local.atZone(zone);
        }
        case KEPT_BEFORE, KEPT_AFTER, KEPT_NEITHER -> ZonedDateTime.ofLocal(
            local, zone, ZoneOffset.ofTotalSeconds(Math.toIntExact(kept / MICROS)));
      };
      return VarkaChronoZoneFixtures.micros(answer.toInstant()) + error;
    }
  }

  /** The kernels of the three nodes, one a form, which every check and every worker shares. */
  record Kernels(Map<Zoned, List<Kernel>> byRoot) {

    static Kernels emit() {
      return new Kernels(Arrays.stream(Case.values()).map(Case::root).distinct()
          .collect(Collectors.toMap(Function.identity(), root -> VarkaZoneKernels.FORMS.stream()
              .map(form -> Kernel.of(
                  root, root instanceof ToInstantKept ? 2 : 1, form, VarkaMatrixRuns.BASE))
              .toList())));
    }

    /** The kernels of {@code of}, in the order of {@link VarkaZoneKernels#FORMS}. */
    List<Kernel> of(Case of) {
      return byRoot.get(of.root());
    }

    /** Those that have steps, and so answer a batch across a window. */
    List<Kernel> withSteps(Case of) {
      return of(of).stream().filter(kernel -> kernel.form() != ZoneForm.ONE).toList();
    }

    /** The kernel of the most steps, which takes a whole run as one batch. */
    Kernel widest(Case of) {
      return of(of).getLast();
    }

    void release() {
      byRoot.values().forEach(all -> all.forEach(kernel -> kernel.loader().release()));
    }
  }

  /** Outside every window, the widest kernel of each rule gives the instant that EARLIER's does. */
  static Report sameOutsideWindows(
      List<String> ids, Filler filler, Kernels kernels, Points points) {
    return VarkaZoneKernels.eachSet(ids, filler, (set, batch) ->
        VarkaZoneKernels.eachRun(set, batch, Case.EARLIER.rule(), points, FROM, YEAR_2100, run -> {
          long[] x = run.x();
          long[] want = batch.answers(kernels.widest(Case.EARLIER), x);
          for (Case of : Case.values()) {
            Kernel kernel = kernels.widest(of);
            long[] got = batch.answers(kernel, x, run.kept(of.rule()));
            for (int c = 0; c < run.changes().size(); c++) {
              long lo = start(run.changes().get(c));
              long hi = end(run.changes().get(c));
              for (int i = run.starts()[c]; i < run.starts()[c + 1]; i++) {
                if (got[i] != want[i] && (x[i] < lo || x[i] >= hi)) {
                  return new Mismatch(
                      set.id(), kernel.form(), x[i], Long.toString(got[i]), want[i]);
                }
              }
            }
          }
          return null;
        }));
  }

  /**
   * An instant, to its local time by {@code toLocal} and back by each of {@code back}, which are
   * kernels of {@link ToInstantKept} with steps, is itself where the way back keeps the instant's
   * own offset. Without that offset the later of an overlap's two instants would not come back.
   */
  static Report thereAndBack(
      List<String> ids, Filler filler, Kernel toLocal, List<Kernel> back, Points points) {
    return VarkaZoneKernels.eachSet(ids, filler, (set, batch) -> VarkaZoneKernels.eachRun(
        set, batch, VarkaZoneKernels.TO_LOCAL, points, FROM, YEAR_2100, run -> {
          long[] x = run.x();
          long[] local = batch.answers(toLocal, x);
          long[] offset = new long[x.length];
          Arrays.setAll(offset, i -> local[i] - x[i]);
          return batch.compare(back, local, offset, x,
              kernel -> run.batches(VarkaZoneKernels.TO_LOCAL, kernel.form().steps()), false,
              false);
        }));
  }
}
