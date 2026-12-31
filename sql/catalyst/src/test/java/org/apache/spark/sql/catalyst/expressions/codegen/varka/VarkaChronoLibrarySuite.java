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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.TreeSet;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import io.github.vecbricks.vechrono.LocalSteps;
import io.github.vecbricks.vechrono.VChrono;
import io.github.vecbricks.vechrono.ZoneData;
import io.github.vecbricks.vechrono.ZoneSteps;
import io.github.vecbricks.vechrono.ZoneTable;
import io.github.vecbricks.vechrono.Zones;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorSpecies;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLocalLineKernels.Window;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLocalLineKernels.ZoneYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;

/**
 * Varka's time zone kernels and zone data against {@code vechrono}, the vectorized {@code
 * java.time} library that their algorithms come from: the same answers row for row, the same
 * batches refused for spanning too many changes of the offset, and the same changes of every zone
 * of the JVM. The library is a test dependency alone. The other zone suites compare with {@code
 * java.time} itself; here a port that drifted from its original fails, whichever of the two is
 * wrong.
 *
 * <p>The library's data of a zone is in seconds and Varka's in microseconds, so what they hold is
 * compared by what it means and not by the arrays.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaChronoLibrarySuite {

  private static final long MICROS = VarkaLocalLineKernels.MICROS;
  private static final long HOUR = 3600 * MICROS;

  private static final VectorSpecies<Long> SPECIES = LongVector.SPECIES_PREFERRED;

  private static final ColumnRef COLUMN = new ColumnRef(0, LaneType.LONG);

  private static final List<ZoneForm> FORMS =
      List.of(ZoneForm.ONE, ZoneForm.STEPS_2, ZoneForm.STEPS_8);

  /** What the library makes of the vector of rows that starts at a row. */
  private interface Lanes {
    LongVector of(LongVector x, int row);
  }

  /** What it makes of one row. */
  private interface One {
    long of(long x, int row);
  }

  /** The library's answers to {@code x}: vectors of the preferred width, and its scalar form. */
  private static long[] answers(long[] x, Lanes lanes, One one) {
    long[] out = new long[x.length];
    int row = 0;
    for (; row < SPECIES.loopBound(x.length); row += SPECIES.length()) {
      lanes.of(LongVector.fromArray(SPECIES, x, row), row).intoArray(out, row);
    }
    for (; row < x.length; row++) {
      out[row] = one.of(x[row], row);
    }
    return out;
  }

  private static ZoneData library(String zone) {
    return Zones.of(DateTimeUtils.getZoneId(zone).getRules());
  }

  /** {@code values} in no order of time, the same in every run. */
  private static long[] shuffled(long[] values) {
    long[] out = values.clone();
    var random = new SplittableRandom(679);
    for (int i = out.length - 1; i > 0; i--) {
      int j = random.nextInt(i + 1);
      long held = out[i];
      out[i] = out[j];
      out[j] = held;
    }
    return out;
  }

  /** Instants of the year: every sixth hour, and around each change of the zone's offset. */
  private static long[] instants(ZoneYear year) {
    var values = new TreeSet<Long>();
    for (int i = 0; i < 4 * 365; i++) {
      values.add(year.first() + i * 6 * HOUR + i);
    }
    for (Window w : year.windows()) {
      long change = w.lo() - Math.min(w.before(), w.after());
      for (long by : new long[] {0, 1, MICROS, HOUR, 3 * HOUR}) {
        values.addAll(List.of(change - by, change + by));
      }
    }
    return gapped(shuffled(values.stream().mapToLong(Long::longValue).toArray()));
  }

  /** Whether {@link #column} makes row {@code i} null. */
  private static boolean isNull(int i) {
    return i % 10 == 3;
  }

  /**
   * {@code values} with a copy of the next one at each row that {@link #column} makes null, so that
   * every value is in a live row too and the ends of the live rows are those of the array.
   */
  private static long[] gapped(long[] values) {
    long[] out = new long[2 * values.length];
    int n = 0;
    for (long value : values) {
      if (isNull(n)) {
        out[n++] = value;
      }
      out[n++] = value;
    }
    return Arrays.copyOf(out, n);
  }

  /** {@code x}, of {@link #gapped}, as a column whose every tenth row is null. */
  private static Long[] column(long[] x) {
    return IntStream.range(0, x.length)
        .mapToObj(i -> isNull(i) ? null : (Long) x[i]).toArray(Long[]::new);
  }

  /** How many changes, by the library, a batch between two ends in seconds spans. */
  private interface Count {
    int of(long least, long greatest);
  }

  /**
   * Runs the kernel of {@code root} in {@code form} over {@code x}, and over a second column where
   * one is given, and holds it to {@code library}, which takes the numbers of a batch for a count
   * of steps and then gives its answers to every row. It throws where the range of the rows spans
   * more changes than that, by {@code count}, and the kernel's batch must be refused then and only
   * then.
   *
   * @return whether the two answered
   */
  private static boolean equal(Zoned root, ZoneForm form, String zone, long[] x, Long[] second,
      Count count, IntFunction<Supplier<long[]>> library) {
    String context = root + ", " + form + ", " + zone;
    Long[] rows = column(x);
    boolean refused = count.of(Math.floorDiv(least(x), MICROS), Math.floorDiv(greatest(x), MICROS))
        > form.steps();
    long[] args = VarkaLocalLineKernels.filled(root, form, VarkaChronoZone.of(zone), rows);
    assertEquals(refused, args == null, context + ": one of the two refuses the batch");
    if (refused) {
      assertThrows(IllegalArgumentException.class, () -> library.apply(form.steps()), context);
      return false;
    }
    long[] want = library.apply(form.steps()).get();
    VarkaEmitOptions options = VarkaMatrixRuns.BASE.withZoneForm(form);
    Long[] got = second == null ? VarkaLocalLineKernels.run(root, options, args, rows)
        : VarkaLocalLineKernels.run(root, options, args, rows, second);
    for (int i = 0; i < x.length; i++) {
      assertEquals(rows[i] == null ? null : (Long) want[i], got[i],
          context + ", row " + i + " of " + x.length + ": " + x[i]);
    }
    return true;
  }

  private static long least(long[] x) {
    return Arrays.stream(x).min().getAsLong();
  }

  private static long greatest(long[] x) {
    return Arrays.stream(x).max().getAsLong();
  }

  @Test
  @DisplayName("the local times of a kernel are VChrono.toLocalMicros's in each form of steps, and "
      + "the two refuse the same batches")
  void localTimes() {
    int answered = 0;
    int refused = 0;
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      ZoneData zone = library(year.zone());
      long[] x = instants(year);
      for (ZoneForm form : FORMS) {
        var root = new ToLocal(COLUMN, 0);
        boolean both = equal(root, form, year.zone(), x, null, zone::changes, steps -> {
          ZoneSteps numbers = ZoneSteps.ofMicros(zone, least(x), greatest(x), steps);
          return () -> answers(x, (v, _) -> VChrono.toLocalMicros(v, numbers),
              (v, _) -> VChrono.toLocalMicros(v, zone));
        });
        answered += both ? 1 : 0;
        refused += both ? 0 : 1;
      }
    }
    assertTrue(answered >= 20 && refused >= 10, answered + " answered, " + refused + " refused");
  }

  @Test
  @DisplayName("the instants of a kernel are VChrono.toInstantMicros's by the earlier offset and "
      + "toInstantGapEndMicros's by the gap's end")
  void instantsOfLocalTimes() {
    int answered = 0;
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      ZoneData zone = library(year.zone());
      long[] x = gapped(shuffled(year.localTimes()));
      for (Resolve rule : Resolve.values()) {
        var theirs = io.github.vecbricks.vechrono.Resolve.valueOf(rule.name());
        for (ZoneForm form : FORMS) {
          var root = new ToInstant(COLUMN, 0, rule);
          boolean both = equal(root, form, year.zone(), x, null, zone::localChanges, steps -> {
            LocalSteps numbers =
                LocalSteps.ofMicros(zone, theirs, least(x), greatest(x), steps);
            Lanes lanes = switch (rule) {
              case EARLIER -> (v, _) -> VChrono.toInstantMicros(v, numbers);
              case GAP_END -> (v, _) -> VChrono.toInstantGapEndMicros(v, numbers);
            };
            return () -> answers(x, lanes, (v, _) -> VChrono.toInstantMicros(v, zone, theirs));
          });
          answered += both ? 1 : 0;
        }
      }
    }
    assertTrue(answered >= 40, answered + " answered");
  }

  @Test
  @DisplayName("the instants of a kernel that keeps an offset are VChrono.toInstantKeptMicros's, "
      + "for the offset before a change, the one after it and one of neither")
  void instantsByTheKeptOffset() {
    var root = new ToInstantKept(COLUMN, new ColumnRef(1, LaneType.LONG), 0);
    int answered = 0;
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      ZoneData zone = library(year.zone());
      var offsets = new ArrayList<Long>(List.of(0L));
      year.windows().forEach(w -> offsets.addAll(List.of(w.before(), w.after())));
      long[] times = year.localTimes();
      // Each local time with each offset.
      long[] each = new long[times.length * offsets.size()];
      long[] with = new long[each.length];
      for (int i = 0; i < each.length; i++) {
        each[i] = times[i / offsets.size()];
        with[i] = offsets.get(i % offsets.size());
      }
      long[] x = gapped(each);
      long[] kept = gapped(with);
      Long[] second = Arrays.stream(kept).boxed().toArray(Long[]::new);
      for (ZoneForm form : FORMS) {
        boolean both = equal(root, form, year.zone(), x, second, zone::localChanges, steps -> {
          LocalSteps numbers = LocalSteps.ofMicros(zone,
              io.github.vecbricks.vechrono.Resolve.KEPT, least(x), greatest(x), steps);
          return () -> answers(x,
              (v, row) -> VChrono.toInstantKeptMicros(
                  v, LongVector.fromArray(SPECIES, kept, row), numbers),
              (v, row) -> VChrono.toInstantKeptMicros(v, kept[row], zone));
        });
        answered += both ? 1 : 0;
      }
    }
    assertTrue(answered >= 20, answered + " answered");
  }

  @Test
  @DisplayName("the local times of a kernel that reads the zone's table are those of the library's "
      + "table")
  void localTimesByTheTable() {
    int answered = 0;
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      long[] x = instants(year);
      if (!VarkaZoneTable.covers(least(x), greatest(x))) {
        continue;
      }
      ZoneTable table = ZoneTable.ofMicros(library(year.zone()));
      int[] scratch = new int[2 * SPECIES.length()];
      long[] args = new long[VarkaZoneTable.LONGS];
      assertTrue(VarkaChronoZone.of(year.zone()).toLocalTable(args, 0), year.zone());
      long[] want = answers(x, (v, _) -> VChrono.toLocalMicros(v, table, scratch),
          (v, _) -> VChrono.toLocalMicros(v, library(year.zone())));
      long[] got = VarkaZoneTableSuite.run(VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.TABLE),
          List.of(new ToLocal(COLUMN, 0)), 0, new int[0], args, i -> false, x).getFirst();
      assertArrayEquals(want, got, year.toString());
      answered++;
    }
    assertTrue(answered >= 13, answered + " years inside the table");
  }

  /** 1800-01-01 and 2500-01-01, in seconds. */
  private static final long FROM = -5_364_662_400L;
  private static final long UNTIL = 16_725_225_600L;

  /**
   * Where a count of the zone's changes can move, in seconds and in order: each change as an
   * instant, and the two ends of its window of local times.
   */
  private static long[] edges(ZoneData zone) {
    long[] at = zone.changesAt(FROM, UNTIL);
    int[] offsets = zone.changeOffsets(FROM, UNTIL);
    return IntStream.range(0, at.length).boxed()
        .flatMapToLong(i -> LongStream.of(at[i], at[i] + offsets[i], at[i] + offsets[i + 1]))
        .sorted().toArray();
  }

  @Test
  @DisplayName("the changes of every zone are the library's, and so are the counts over a range of "
      + "instants and of local times and whether the zone has a table")
  void changesOfEveryZone() {
    VarkaChronoZoneFixtures.eachSet(VarkaChronoZoneFixtures.sets(), (set, wrong) -> {
      VarkaChronoZoneChanges ours = VarkaChronoZoneChanges.build(set.rules());
      ZoneData theirs = ZoneData.build(set.rules());
      if (ours.served() != theirs.served() || ours.fixed() != theirs.fixed()
          || ours.size() != theirs.size()) {
        wrong.add("served " + ours.served() + " and " + theirs.served() + ", " + ours.size()
            + " changes and " + theirs.size());
        return;
      }
      if (!ours.served()) {
        return;
      }
      long[] at = Arrays.stream(theirs.changesAt(FROM, UNTIL)).map(s -> s * MICROS).toArray();
      if (!Arrays.equals(at, ours.changesAt(FROM * MICROS, UNTIL * MICROS))) {
        wrong.add("the changes differ");
      }
      if (!Arrays.equals(theirs.changeOffsets(FROM, UNTIL),
          ours.changeOffsets(FROM * MICROS, UNTIL * MICROS))) {
        wrong.add("the offsets differ");
      }
      long[] edges = edges(theirs);
      var random = new SplittableRandom(VarkaChronoZoneFixtures.seed() + set.index());
      for (int i = 0; i < 400; i++) {
        long least = random.nextLong(FROM, UNTIL);
        long greatest = least + random.nextLong(i % 8 < 4 ? 86_400L * 400 : 86_400L * 40_000);
        // One end, the other or both at an edge or a second beside it, where a zone has one.
        if (i % 4 != 3 && edges.length > 0) {
          int from = random.nextInt(edges.length);
          int to = Math.min(edges.length - 1, from + random.nextInt(24));
          long length = greatest - least;
          long low = edges[from] + random.nextInt(-1, 2);
          long high = edges[to] + random.nextInt(-1, 2);
          least = i % 4 == 1 ? high - length : low;
          greatest = i % 4 == 0 ? low + length : high;
        }
        if (ours.changes(least * MICROS, greatest * MICROS) != theirs.changes(least, greatest)
            || ours.localChanges(least * MICROS, greatest * MICROS)
                != theirs.localChanges(least, greatest)) {
          wrong.add("the counts differ from second " + least + " to " + greatest);
        }
      }
      if (new VarkaChronoZone(set.id(), ours).toLocalTable(new long[VarkaZoneTable.LONGS], 0)
          != ZoneTable.hasMicros(theirs)) {
        wrong.add("one of the two has a table");
      }
    });
  }
}
