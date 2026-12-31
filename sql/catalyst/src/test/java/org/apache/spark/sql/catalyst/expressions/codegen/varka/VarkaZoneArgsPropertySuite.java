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

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.time.Instant;
import java.time.LocalDate;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import javax.annotation.Nullable;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;

/**
 * The batch arguments of the time zone kernels over random zones, ranges and instants, against
 * {@code java.time}: first the arguments alone, added up by a loop over scalars, then through the
 * kernels. The sweep ({@code VarkaZoneSweepSuite}) reads every change of every zone with batches it
 * lays out around them; this suite draws the batches the sweep has no pattern for.
 *
 * <p>Case {@code k} of a seed depends on the two numbers alone, and a failure names them.
 * {@code -Dvarka.zone.seed}, {@code -Dvarka.zone.cases} and {@code -Dvarka.zone.only=<k>} replace
 * the seed, the number of cases and all cases but one.
 */
@VarkaSuite
public final class VarkaZoneArgsPropertySuite {

  private static final long COMMITTED_SEED = 20261126L;
  private static final long SEED = Long.getLong("varka.zone.seed", COMMITTED_SEED);
  private static final int CASES = Integer.getInteger("varka.zone.cases", 20_000);
  private static final @Nullable Integer ONLY = Integer.getInteger("varka.zone.only");

  private static final long MICROS = VarkaZoneKernels.MICROS;
  private static final long LEAST = VarkaZoneKernels.LEAST;
  private static final long GREATEST = VarkaZoneKernels.GREATEST;
  private static final long TWO_HOURS = 7200 * MICROS;

  /** Spark's timestamps, the years 1 to 9999. Outside them a batch may decline at any time. */
  private static final long SPARK_LEAST = second(1) * MICROS;
  private static final long SPARK_GREATEST = second(10_000) * MICROS - 1;

  /** From this year on every change of offset follows a zone's yearly rules. */
  private static final int RULE_ERA = 2100;

  /** How many changes at the start of a range its rows are drawn around. */
  private static final int CHANGES = 16;

  private static final List<String> IDS = VarkaZoneKernels.allIds();

  private static final ColumnRef VALUE = new ColumnRef(0, LaneType.LONG);
  private static final ColumnRef KEPT = new ColumnRef(1, LaneType.LONG);

  /** The conversions, over the value of column 0 and the offset to keep of column 1. */
  private static final List<VarkaVectorIR> NODES = List.of(new ToLocal(VALUE, 0),
      new ToInstant(VALUE, 0, Resolve.EARLIER), new ToInstant(VALUE, 0, Resolve.GAP_END),
      new ToInstantKept(VALUE, KEPT, 0));

  /** The kernels of {@link #NODES}, one a form, which all cases share. */
  private static List<List<Kernel>> kernels = List.of();

  private static final LongAdder DECLINED = new LongAdder();

  /** The batches with a live row that each kernel of {@link #kernels} ran, node by node. */
  private static final AtomicLongArray RUN =
      new AtomicLongArray(NODES.size() * VarkaZoneKernels.FORMS.size());

  /** From this many cases on, each kernel must have run one. */
  private static final int ENOUGH = 10_000;

  private static long started;

  private static long second(int year) {
    return LocalDate.of(year, 1, 1).toEpochDay() * 86_400L;
  }

  @BeforeAll
  static void emitKernels() {
    started = System.nanoTime();
    kernels = NODES.stream().map(node -> VarkaZoneKernels.FORMS.stream()
        .map(form -> Kernel.of(node, 2, form, VarkaMatrixRuns.BASE)).toList()).toList();
  }

  @AfterAll
  static void releaseKernels() {
    kernels.forEach(forms -> forms.forEach(kernel -> kernel.loader().release()));
    System.out.printf("VarkaZoneArgsPropertySuite: seed %d, %d cases, %d declined, %.1f s%n", SEED,
        CASES, DECLINED.sum(), (System.nanoTime() - started) / 1e9);
  }

  /** One batch of instants, null where {@code nulls} says, for a zone, a form and a node. */
  private record Case(String zoneId, ZoneRules rules, int form, int node, long[] x,
      boolean[] nulls) {

    static Case draw(long seed, int k) {
      // The seeds lie far apart, so that two nights, whose seeds are two dates, share no case.
      var rnd = new Random(seed * 0x9E3779B97F4A7C15L + k);
      String zoneId = IDS.get(rnd.nextInt(IDS.size()));
      ZoneRules rules = DateTimeUtils.getZoneId(zoneId).getRules();
      int form = rnd.nextInt(VarkaZoneKernels.FORMS.size());
      int node = rnd.nextInt(NODES.size());
      long centre = centre(rnd, rules);
      long half = 1L << rnd.nextInt(62);
      long lo = centre < LEAST + half ? LEAST : centre - half;
      long hi = centre > GREATEST - half ? GREATEST : centre + half;
      long[] changes = changes(rules, lo, hi, CHANGES);
      int n = VarkaEmitterFixtures.LENGTHS[rnd.nextInt(VarkaEmitterFixtures.LENGTHS.length)];
      long[] x = new long[n];
      boolean[] nulls = new boolean[n];
      for (int i = 0; i < n; i++) {
        int kind = changes.length == 0 ? 3 : rnd.nextInt(4);
        long at = kind == 3 ? 0 : changes[rnd.nextInt(changes.length)];
        long drawn = switch (kind) {
          case 0 -> at;
          case 1 -> rnd.nextBoolean() ? at + 1 : at - 1;
          case 2 -> at + rnd.nextLong(-TWO_HOURS, TWO_HOURS + 1);
          default -> rnd.nextLong(lo, hi + 1);
        };
        x[i] = Math.clamp(drawn, lo, hi);
        nulls[i] = rnd.nextInt(10) == 0;
      }
      return new Case(zoneId, rules, form, node, x, nulls);
    }

    /** A change up to the year 9999, half of them of the years with a history, or any instant. */
    private static long centre(Random rnd, ZoneRules rules) {
      if (rnd.nextInt(4) != 0) {
        long from = rnd.nextBoolean() ? rnd.nextLong(second(1880), second(2040))
            : rnd.nextLong(second(1880), second(9999));
        var change = rules.nextTransition(Instant.ofEpochSecond(from));
        if (change == null) {
          change = rules.previousTransition(Instant.ofEpochSecond(from));
        }
        if (change != null) {
          return change.toEpochSecond() * MICROS;
        }
      }
      return rnd.nextLong(LEAST, GREATEST + 1);
    }

    /** The live instants, ascending. */
    long[] live() {
      return IntStream.range(0, x.length).filter(i -> !nulls[i]).mapToLong(i -> x[i]).sorted()
          .toArray();
    }

    ZoneForm zoneForm() {
      return VarkaZoneKernels.FORMS.get(form);
    }

    /** The zone's offset at {@code instant}, in microseconds. */
    long offset(long instant) {
      return rules.getOffset(Instant.ofEpochSecond(Math.floorDiv(instant, MICROS)))
          .getTotalSeconds() * MICROS;
    }
  }

  /** The first {@code limit} changes after {@code least} and at or before {@code greatest}. */
  private static long[] changes(ZoneRules rules, long least, long greatest, int limit) {
    var found = LongStream.builder();
    var next = rules.nextTransition(Instant.ofEpochSecond(Math.floorDiv(least, MICROS)));
    for (int i = 0; i < limit && next != null
        && next.toEpochSecond() <= Math.floorDiv(greatest, MICROS); i++) {
      found.add(next.toEpochSecond() * MICROS);
      next = rules.nextTransition(next.getInstant());
    }
    return found.build().toArray();
  }

  /** Fails with the first case for which {@code check} says what is wrong. */
  private static void eachCase(Function<Case, String> check) {
    IntStream ks = ONLY == null ? IntStream.range(0, CASES) : IntStream.of(ONLY);
    ks.parallel().mapToObj(k -> {
      Case c = Case.draw(SEED, k);
      String wrong;
      try {
        wrong = check.apply(c);
      } catch (RuntimeException e) {
        wrong = e.toString();
      }
      return wrong == null ? null : wrong + "\n  in " + c.zoneId() + " under " + c.zoneForm()
          + ", replay with -Dvarka.zone.seed=" + SEED + " -Dvarka.zone.only=" + k;
    }).filter(Objects::nonNull).findFirst().ifPresent(wrong -> fail(wrong));
  }

  @Test
  @DisplayName("a random zone, range and instants: the fill answers exactly when the form covers "
      + "the range, and its arguments give java.time's local time on every row")
  void fillAgainstJavaTime() {
    eachCase(c -> {
      long[] live = c.live();
      if (live.length == 0) {
        return null;
      }
      long least = live[0];
      long greatest = live[live.length - 1];
      int steps = c.zoneForm().steps();
      Program program = kernels.getFirst().get(c.form()).programs().getFirst();
      long[] args = new long[program.count()];
      boolean covered = changes(c.rules(), least, greatest, steps + 1).length <= steps;
      boolean filled = VarkaZoneKernels.fill(program, VarkaZoneKernels.data(c.zoneId()), steps,
          least, greatest, args);
      if (!filled) {
        DECLINED.increment();
        boolean mayDecline = least < SPARK_LEAST || greatest > SPARK_GREATEST;
        return covered && !mayDecline ? "declined from " + least + " to " + greatest : null;
      }
      if (!covered) {
        return "answered from " + least + " to " + greatest + ", which has too many changes";
      }
      for (long x : live) {
        long got = x + args[0];
        for (int step = 1; step < args.length; step += 2) {
          got += x >= args[step] ? args[step + 1] : 0;
        }
        if (got != x + c.offset(x)) {
          return "instant " + x + " gives " + got + ", not " + (x + c.offset(x));
        }
      }
      return null;
    });
  }

  @Test
  @DisplayName("the same zones, ranges and instants through the kernel of the drawn form")
  void kernelsAgainstJavaTime() {
    eachCase(c -> {
      boolean ran = runKernel(c, NODES.get(c.node()), kernels.get(c.node()).get(c.form()));
      if (ran && c.live().length > 0) {
        RUN.incrementAndGet(c.node() * VarkaZoneKernels.FORMS.size() + c.form());
      }
      return null;
    });
    if (ONLY == null && CASES >= ENOUGH) {
      for (int k = 0; k < RUN.length(); k++) {
        assertTrue(RUN.get(k) > 0, "a kernel declined every batch; batches run, node by node and "
            + "form by form: " + RUN);
      }
    }
  }

  /**
   * Runs {@code kernel} over the case, unless its arguments decline it. A conversion to an instant
   * reads local times: a row's by the offset at it or by the one two hours before, which gives the
   * times that a gap skips. The offset it keeps is the other of the two.
   *
   * @return whether the kernel ran
   */
  private static boolean runKernel(Case c, VarkaVectorIR node, Kernel kernel) {
    int n = c.x().length;
    long[][] data = {c.x().clone(), new long[n]};
    if (!(node instanceof ToLocal)) {
      for (int i = 0; i < n; i++) {
        long now = c.offset(c.x()[i]);
        long before = c.offset(c.x()[i] - TWO_HOURS);
        data[0][i] += i % 2 == 0 ? now : before;
        data[1][i] = i % 2 == 0 ? before : now;
      }
    }
    var batch = new LongBatch(n, new boolean[][] {c.nulls(), c.nulls()}, data, false);
    List<String> zones = List.of(c.zoneId());
    long[] args = VarkaZoneKernels.batchArgs(
        kernel.programs(), kernel.form().steps(), zones, new long[0], batch);
    if (args != null) {
      VarkaKernelChecks.runLoadedZoned(node.toString(), kernel.kernel(), List.of(node), 2, zones,
          args, batch);
    }
    return args != null;
  }

  @Test
  @DisplayName("the draws reach every form, a range with no change, a range that ends on a change, "
      + "a range in the rule era and a range that declines")
  void reach() {
    var missing = new ArrayList<String>();
    VarkaZoneKernels.FORMS.forEach(form -> missing.add(form.name()));
    missing.addAll(List.of("no change", "ends on a change", "the rule era", "declines"));
    for (int k = 0; k < 2000; k++) {
      Case c = Case.draw(COMMITTED_SEED, k);
      long[] live = c.live();
      if (live.length == 0) {
        continue;
      }
      int steps = c.zoneForm().steps();
      long greatest = live[live.length - 1];
      long[] changes = changes(c.rules(), live[0], greatest, steps + 1);
      if (changes.length > steps) {
        missing.remove("declines");
        continue;
      }
      missing.remove(c.zoneForm().name());
      if (changes.length == 0) {
        missing.remove("no change");
      } else {
        if (changes[changes.length - 1] == greatest) {
          missing.remove("ends on a change");
        }
        if (live[0] >= second(RULE_ERA) * MICROS) {
          missing.remove("the rule era");
        }
      }
    }
    assertTrue(missing.isEmpty(), () -> "never drawn: " + missing);
  }
}
