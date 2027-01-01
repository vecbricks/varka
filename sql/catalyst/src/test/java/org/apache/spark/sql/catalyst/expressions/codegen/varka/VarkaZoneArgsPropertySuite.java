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
import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.IntFunction;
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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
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
 * lays out around them; this suite draws the batches the sweep has no pattern for, and for the form
 * that reads its offsets from a zone's table ({@link VarkaZoneTable}) batches of up to 200 years.
 * It does so on both time lines, for instants and for local times under each rule for a gap and an
 * overlap ({@link VarkaZoneLocalRules}).
 *
 * <p>Case {@code k} of a seed depends on the two numbers alone, and a failure names them.
 * {@code -Dvarka.zone.seed}, {@code -Dvarka.zone.cases} and {@code -Dvarka.zone.only=<k>} replace
 * the seed, the number of cases and all cases but one. Every zone keeps its two tables, about
 * 120 MB in all, so the suite runs in a JVM of its own.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaZoneArgsPropertySuite {

  private static final long COMMITTED_SEED = 20261126L;
  private static final long SEED = Long.getLong("varka.zone.seed", COMMITTED_SEED);
  private static final int CASES = Integer.getInteger("varka.zone.cases", 20_000);
  private static final @Nullable Integer ONLY = Integer.getInteger("varka.zone.only");

  private static final long MICROS = VarkaZoneKernels.MICROS;
  private static final long LEAST = VarkaZoneKernels.LEAST;
  private static final long GREATEST = VarkaZoneKernels.GREATEST;
  private static final long TWO_HOURS = 7200 * MICROS;

  /** The least and the greatest local time a batch may hold: 36 hours inside the ends of a long. */
  private static final long LOCAL_LEAST = Long.MIN_VALUE + 2 * VarkaBatchArgs.MAX_OFFSET_MICROS;
  private static final long LOCAL_GREATEST = Long.MAX_VALUE - 2 * VarkaBatchArgs.MAX_OFFSET_MICROS;

  /** Spark's timestamps, the years 1 to 9999. Outside them a batch may decline at any time. */
  private static final long SPARK_LEAST = second(1) * MICROS;
  private static final long SPARK_GREATEST = second(10_000) * MICROS - 1;

  /** The first and the last instant of a table, and the same two local times: 1900 to 2099. */
  private static final long TABLE_LEAST = second(1900) * MICROS;
  private static final long TABLE_GREATEST = second(2100) * MICROS - 1;

  /** The forms of steps, then the table. */
  private static final List<ZoneForm> FORMS = VarkaZoneLadder.RUNGS;

  /** From this year on every change of offset follows a zone's yearly rules. */
  private static final int RULE_ERA = 2100;

  /** How many changes of a range its rows are drawn around. */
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
  private static final LongAdder LOCAL_DECLINED = new LongAdder();

  /** How far the seeds of the local cases lie from those of the others, past any count of cases. */
  private static final long LOCAL_DRAWS = 1L << 40;

  /** The batches with a live row that each kernel of {@link #kernels} ran, node by node. */
  private static final AtomicLongArray RUN =
      new AtomicLongArray(NODES.size() * FORMS.size());

  /** The batches of local times that each form answered, rule by rule. */
  private static final AtomicLongArray FILLED =
      new AtomicLongArray(VarkaZoneLocalRules.Case.values().length * FORMS.size());

  /** From this many cases on, each kernel must have run one. */
  private static final int ENOUGH = 10_000;

  private static long started;

  private static long second(int year) {
    return LocalDate.of(year, 1, 1).toEpochDay() * 86_400L;
  }

  // Its tests run in a JVM of their own, and the hooks in the parent too, which needs no kernel.
  @BeforeAll
  static void emitKernels() {
    if (!VarkaChildJvm.inChild()) {
      return;
    }
    started = System.nanoTime();
    kernels = NODES.stream().map(node -> FORMS.stream()
        .map(form -> Kernel.of(node, 2, form, VarkaMatrixRuns.BASE)).toList()).toList();
  }

  @AfterAll
  static void releaseKernels() {
    if (!VarkaChildJvm.inChild()) {
      return;
    }
    kernels.forEach(forms -> forms.forEach(kernel -> kernel.loader().release()));
    System.out.printf("VarkaZoneArgsPropertySuite: seed %d, %d cases, %d declined, and as many of "
        + "local times, %d declined, %.1f s%n", SEED, CASES, DECLINED.sum(), LOCAL_DECLINED.sum(),
        (System.nanoTime() - started) / 1e9);
  }

  /** A drawn batch, which a failure names. */
  private interface Drawn {
    String zoneId();

    ZoneForm zoneForm();
  }

  /** One batch of instants, null where {@code nulls} says, for a zone, a form and a node. */
  private record Case(String zoneId, ZoneRules rules, int form, int node, long[] x,
      boolean[] nulls) implements Drawn {

    static Case draw(long seed, int k) {
      // The seeds lie far apart, so that two nights, whose seeds are two dates, share no case.
      var rnd = new Random(seed * 0x9E3779B97F4A7C15L + k);
      String zoneId = IDS.get(rnd.nextInt(IDS.size()));
      ZoneRules rules = DateTimeUtils.getZoneId(zoneId).getRules();
      int form = rnd.nextInt(FORMS.size());
      boolean table = FORMS.get(form) == ZoneForm.TABLE;
      int node = rnd.nextInt(NODES.size());
      // A table's ranges are from 38 hours long to longer than its years, and centred about them.
      // Held to its years, as three in four are, one is shorter, down to one instant.
      long centre = table ? rnd.nextLong(second(1890), second(2110)) * MICROS
          : centre(rnd, rules);
      long half = 1L << (table ? 36 + rnd.nextInt(17) : rnd.nextInt(62));
      long lo = centre < LEAST + half ? LEAST : centre - half;
      long hi = centre > GREATEST - half ? GREATEST : centre + half;
      if (table && rnd.nextInt(4) != 0) {
        lo = Math.clamp(lo, TABLE_LEAST, TABLE_GREATEST);
        hi = Math.clamp(hi, TABLE_LEAST, TABLE_GREATEST);
      }
      long[] changes = table ? changesAnywhere(rnd, rules, lo, hi)
          : changes(rules, lo, hi, CHANGES);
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
        var change = someChange(rnd, rules);
        if (change != null) {
          return change.toEpochSecond() * MICROS;
        }
      }
      return rnd.nextLong(LEAST, GREATEST + 1);
    }

    /** Some changes of the range, each the next one after a random instant of it. */
    private static long[] changesAnywhere(Random rnd, ZoneRules rules, long lo, long hi) {
      return IntStream.range(0, CHANGES)
          .mapToObj(_ -> rules.nextTransition(
              Instant.ofEpochSecond(Math.floorDiv(rnd.nextLong(lo, hi + 1), MICROS))))
          .filter(change -> change != null && change.toEpochSecond() * MICROS <= hi)
          .mapToLong(change -> change.toEpochSecond() * MICROS).toArray();
    }

    /** The live instants, ascending. */
    long[] live() {
      return IntStream.range(0, x.length).filter(i -> !nulls[i]).mapToLong(i -> x[i]).sorted()
          .toArray();
    }

    @Override
    public ZoneForm zoneForm() {
      return FORMS.get(form);
    }

    /** Whether the form answers a batch of these ends, by java.time and the years of a table. */
    boolean covers(long least, long greatest) {
      if (zoneForm() == ZoneForm.TABLE) {
        return least >= TABLE_LEAST && greatest <= TABLE_GREATEST;
      }
      int steps = zoneForm().steps();
      return changes(rules, least, greatest, steps + 1).length <= steps;
    }

    /** The zone's offset at {@code instant}, in microseconds. */
    long offset(long instant) {
      return rules.getOffset(Instant.ofEpochSecond(Math.floorDiv(instant, MICROS)))
          .getTotalSeconds() * MICROS;
    }
  }

  /** One batch of local times, with an offset for each to keep, for a zone, a form and a rule. */
  private record LocalCase(String zoneId, ZoneRules rules, int form, VarkaZoneLocalRules.Case rule,
      long[] x, long[] kept) implements Drawn {

    static LocalCase draw(long seed, int k) {
      // Apart from the seeds of a batch of instants too, which are drawn alike.
      var rnd = new Random(seed * 0x9E3779B97F4A7C15L + LOCAL_DRAWS + k);
      String zoneId = IDS.get(rnd.nextInt(IDS.size()));
      ZoneRules rules = DateTimeUtils.getZoneId(zoneId).getRules();
      int form = rnd.nextInt(FORMS.size());
      boolean table = FORMS.get(form) == ZoneForm.TABLE;
      var rule = VarkaZoneLocalRules.Case.values()[
          rnd.nextInt(VarkaZoneLocalRules.Case.values().length)];
      long centre = table ? rnd.nextLong(second(1890), second(2110)) * MICROS
          : centre(rnd, rules);
      long half = 1L << (table ? 36 + rnd.nextInt(17) : rnd.nextInt(62));
      long lo = centre < LOCAL_LEAST + half ? LOCAL_LEAST : centre - half;
      long hi = centre > LOCAL_GREATEST - half ? LOCAL_GREATEST : centre + half;
      if (table && rnd.nextInt(4) != 0) {
        lo = Math.clamp(lo, TABLE_LEAST, TABLE_GREATEST);
        hi = Math.clamp(hi, TABLE_LEAST, TABLE_GREATEST);
      }
      var windows = new ArrayList<ZoneOffsetTransition>();
      if (table) {
        for (int i = 0; i < CHANGES; i++) {
          windows.addAll(windows(rules, rnd.nextLong(lo, hi + 1), hi, 1));
        }
      } else {
        windows.addAll(windows(rules, lo, hi, CHANGES));
      }
      int n = VarkaEmitterFixtures.LENGTHS[rnd.nextInt(VarkaEmitterFixtures.LENGTHS.length)];
      long[] x = new long[n];
      long[] kept = new long[n];
      for (int i = 0; i < n; i++) {
        if (windows.isEmpty()) {
          x[i] = rnd.nextLong(lo, hi + 1);
          continue;
        }
        ZoneOffsetTransition window = windows.get(rnd.nextInt(windows.size()));
        long at = rnd.nextBoolean() ? VarkaZoneLocalRules.start(window)
            : VarkaZoneLocalRules.end(window);
        long drawn = switch (rnd.nextInt(4)) {
          case 0 -> at;
          case 1 -> rnd.nextBoolean() ? at + 1 : at - 1;
          case 2 -> at + rnd.nextLong(-TWO_HOURS, TWO_HOURS + 1);
          default -> rnd.nextLong(lo, hi + 1);
        };
        x[i] = Math.clamp(drawn, lo, hi);
        kept[i] = rule.rule().kept(window);
      }
      return new LocalCase(zoneId, rules, form, rule, x, kept);
    }

    /** Where the window of a change starts, or any local time. */
    private static long centre(Random rnd, ZoneRules rules) {
      if (rnd.nextInt(4) != 0) {
        var change = someChange(rnd, rules);
        if (change != null) {
          return VarkaZoneLocalRules.start(change);
        }
      }
      return rnd.nextLong(LOCAL_LEAST, LOCAL_GREATEST + 1);
    }

    @Override
    public ZoneForm zoneForm() {
      return FORMS.get(form);
    }

    /** Whether the form answers a batch of these ends, by java.time and the years of a table. */
    boolean covers(long least, long greatest) {
      if (zoneForm() == ZoneForm.TABLE) {
        return least >= TABLE_LEAST && greatest <= TABLE_GREATEST;
      }
      int steps = zoneForm().steps();
      return windows(rules, least, greatest, steps + 1).size() <= steps;
    }
  }

  /** A change up to the year 9999, half of them of the years with a history; null if none is. */
  private static @Nullable ZoneOffsetTransition someChange(Random rnd, ZoneRules rules) {
    Instant from = Instant.ofEpochSecond(rnd.nextBoolean()
        ? rnd.nextLong(second(1880), second(2040)) : rnd.nextLong(second(1880), second(9999)));
    ZoneOffsetTransition change = rules.nextTransition(from);
    return change != null ? change : rules.previousTransition(from);
  }

  /**
   * The first {@code limit} changes whose window, the local times the change skips or repeats,
   * meets the local times from {@code least} to {@code greatest}. A window is within 18 hours of
   * its change.
   */
  private static List<ZoneOffsetTransition> windows(
      ZoneRules rules, long least, long greatest, int limit) {
    long reach = VarkaBatchArgs.MAX_OFFSET_MICROS / MICROS;
    long last = Math.floorDiv(greatest, MICROS) + reach;
    var found = new ArrayList<ZoneOffsetTransition>();
    var next = rules.nextTransition(
        Instant.ofEpochSecond(Math.floorDiv(least, MICROS) - reach - 1));
    while (next != null && found.size() < limit && next.toEpochSecond() <= last) {
      if (VarkaZoneLocalRules.end(next) > least && VarkaZoneLocalRules.start(next) <= greatest) {
        found.add(next);
      }
      next = rules.nextTransition(next.getInstant());
    }
    return found;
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

  /** Fails with the first case of {@code draw} for which {@code check} says what is wrong. */
  private static <C extends Drawn> void eachCase(IntFunction<C> draw, Function<C, String> check) {
    IntStream ks = ONLY == null ? IntStream.range(0, CASES) : IntStream.of(ONLY);
    ks.parallel().mapToObj(k -> {
      C c = draw.apply(k);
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
    eachCase(k -> Case.draw(SEED, k), c -> {
      long[] live = c.live();
      if (live.length == 0) {
        return null;
      }
      long least = live[0];
      long greatest = live[live.length - 1];
      Program program = kernels.getFirst().get(c.form()).programs().getFirst();
      long[] args = new long[program.count()];
      boolean covered = c.covers(least, greatest);
      boolean filled = VarkaZoneKernels.fill(program, VarkaZoneKernels.data(c.zoneId()),
          c.zoneForm(), least, greatest, args);
      if (!filled) {
        DECLINED.increment();
        boolean mayDecline = least < SPARK_LEAST || greatest > SPARK_GREATEST;
        return covered && !mayDecline ? "declined from " + least + " to " + greatest : null;
      }
      if (!covered) {
        return "answered from " + least + " to " + greatest + ", which the form does not cover";
      }
      for (long x : live) {
        long got = c.zoneForm() == ZoneForm.TABLE ? VarkaZoneTable.toLocal(args, 0, x)
            : bySteps(args, x);
        if (got != x + c.offset(x)) {
          return "instant " + x + " gives " + got + ", not " + (x + c.offset(x));
        }
      }
      return null;
    });
  }

  private static long bySteps(long[] args, long x) {
    long local = x + args[0];
    for (int step = 1; step < args.length; step += 2) {
      local += x >= args[step] ? args[step + 1] : 0;
    }
    return local;
  }

  @Test
  @DisplayName("a random zone, rule and local range: the fill answers exactly when the form covers "
      + "the windows the range touches, and its arguments give java.time's instant on every row")
  void localFillAgainstJavaTime() {
    eachCase(k -> LocalCase.draw(SEED, k), c -> {
      if (c.x().length == 0) {
        return null;
      }
      long least = LongStream.of(c.x()).min().getAsLong();
      long greatest = LongStream.of(c.x()).max().getAsLong();
      Zoned node = c.rule().root();
      Program program = kernels.get(NODES.indexOf(node)).get(c.form()).programs().getFirst();
      long[] args = new long[program.count()];
      boolean covered = c.covers(least, greatest);
      boolean filled = VarkaZoneKernels.fill(program, VarkaZoneKernels.data(c.zoneId()),
          c.zoneForm(), least, greatest, args);
      String batch = c.rule() + " from " + least + " to " + greatest;
      if (!filled) {
        LOCAL_DECLINED.increment();
        boolean mayDecline = least < SPARK_LEAST || greatest > SPARK_GREATEST;
        return covered && !mayDecline ? "declined " + batch : null;
      }
      if (!covered) {
        return "answered " + batch + ", which the form does not cover";
      }
      ZoneId zone = DateTimeUtils.getZoneId(c.zoneId());
      for (int i = 0; i < c.x().length; i++) {
        long x = c.x()[i];
        long kept = c.kept()[i];
        long want = c.rule().rule().expected(zone, x, kept);
        long got = c.zoneForm() == ZoneForm.TABLE ? byTable(node, args, x, kept)
            : byLocalSteps(node, args, x, kept);
        if (got != want) {
          return batch + ": local time " + x + " keeping " + kept + " gives " + got + ", not "
              + want;
        }
      }
      FILLED.incrementAndGet(c.rule().ordinal() * FORMS.size() + c.form());
      return null;
    });
    if (ONLY == null && CASES >= ENOUGH) {
      for (int k = 0; k < FILLED.length(); k++) {
        assertTrue(FILLED.get(k) > 0, "a form answered no batch under some rule; batches answered, "
            + "rule by rule and form by form: " + FILLED);
      }
    }
  }

  private static long byTable(Zoned node, long[] args, long x, long kept) {
    return switch (node) {
      case ToInstant n -> VarkaZoneTable.toInstant(n.rule(), args, 0, x);
      case ToInstantKept _ -> VarkaZoneTable.toInstantKept(args, 0, x, kept);
      case ToLocal n -> throw new IllegalArgumentException(n + " reads no local time");
    };
  }

  /**
   * What the steps in {@code args} make of the local time {@code x}. A step holds first the end of
   * its change's window and last the difference of the offsets. Between them is the start of the
   * window for the two rules that look into one, then the offset after the change for the kept one.
   */
  private static long byLocalSteps(Zoned node, long[] args, long x, long kept) {
    int width = VarkaBatchArgs.stepWidth(node);
    long local = x;
    if (node instanceof ToInstant n && n.rule() == Resolve.GAP_END) {
      for (int step = 1; step < args.length; step += width) {
        local = x >= args[step + 1] && x < args[step] ? args[step] : local;
      }
    }
    long instant = local - args[0];
    for (int step = 1; step < args.length; step += width) {
      boolean after = local >= args[step] || (node instanceof ToInstantKept
          && local >= args[step + 1] && kept == args[step + 2]);
      instant -= after ? args[step + width - 1] : 0;
    }
    return instant;
  }

  @Test
  @DisplayName("the same zones, ranges and instants through the kernel of the drawn form")
  void kernelsAgainstJavaTime() {
    eachCase(k -> Case.draw(SEED, k), c -> {
      boolean ran = runKernel(c, NODES.get(c.node()), kernels.get(c.node()).get(c.form()));
      if (ran && c.live().length > 0) {
        RUN.incrementAndGet(c.node() * FORMS.size() + c.form());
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
   * times that a gap skips. The offset it keeps is the other of the two. A table serves every
   * batch inside its years, on either time line, so a decline of one fails: every zone here has a
   * table on both.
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
        kernel.programs(), kernel.form(), zones, new long[0], batch);
    if (args != null) {
      VarkaKernelChecks.runLoadedZoned(node.toString(), kernel.kernel(), List.of(node), 2, zones,
          args, batch);
    } else if (kernel.form() == ZoneForm.TABLE) {
      long[] live = IntStream.range(0, n).filter(i -> !c.nulls()[i]).mapToLong(i -> data[0][i])
          .toArray();
      if (LongStream.of(live).allMatch(x -> x >= TABLE_LEAST && x <= TABLE_GREATEST)) {
        throw new IllegalStateException(node + " declined values inside the table's years, in "
            + c.zoneId() + ": a wrong decline, or a zone with no table under this JVM's "
            + "rules");
      }
    }
    return args != null;
  }

  @Test
  @DisplayName("the draws reach every form, a range with no change, a range that ends on a change, "
      + "a range in the rule era and a range that declines, and for a table more changes than any "
      + "form of steps takes and a row on each side of its years")
  void reach() {
    var missing = new ArrayList<String>();
    FORMS.forEach(form -> missing.add(form.name()));
    missing.addAll(List.of("no change", "ends on a change", "the rule era", "declines",
        "a table of many changes", "before a table", "past a table"));
    for (int k = 0; k < 2000; k++) {
      Case c = Case.draw(COMMITTED_SEED, k);
      long[] live = c.live();
      if (live.length == 0) {
        continue;
      }
      long greatest = live[live.length - 1];
      if (c.zoneForm() == ZoneForm.TABLE) {
        if (c.covers(live[0], greatest)) {
          missing.remove(ZoneForm.TABLE.name());
          int most = ZoneForm.STEPS_8.steps();
          if (changes(c.rules(), live[0], greatest, most + 1).length > most) {
            missing.remove("a table of many changes");
          }
        } else {
          missing.remove(live[0] < TABLE_LEAST ? "before a table" : "past a table");
        }
        continue;
      }
      int steps = c.zoneForm().steps();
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

  @Test
  @DisplayName("the local draws reach a gap and an overlap of an answered batch under each rule, a "
      + "batch that steps decline, and for a table a row on each side of its years")
  void localReach() {
    var missing = new ArrayList<String>();
    for (var rule : VarkaZoneLocalRules.Case.values()) {
      missing.add(rule + " in a gap");
      missing.add(rule + " in an overlap");
    }
    missing.addAll(List.of("declines", "before a table", "past a table"));
    for (int k = 0; k < 2000; k++) {
      LocalCase c = LocalCase.draw(COMMITTED_SEED, k);
      if (c.x().length == 0) {
        continue;
      }
      long least = LongStream.of(c.x()).min().getAsLong();
      long greatest = LongStream.of(c.x()).max().getAsLong();
      if (!c.covers(least, greatest)) {
        missing.remove(c.zoneForm() != ZoneForm.TABLE ? "declines"
            : least < TABLE_LEAST ? "before a table" : "past a table");
        continue;
      }
      for (long x : c.x()) {
        // The one window that a range of a single local time touches is the one it is inside.
        for (ZoneOffsetTransition change : windows(c.rules(), x, x, 1)) {
          missing.remove(c.rule() + (change.isGap() ? " in a gap" : " in an overlap"));
        }
      }
    }
    assertTrue(missing.isEmpty(), () -> "never drawn: " + missing);
  }
}
