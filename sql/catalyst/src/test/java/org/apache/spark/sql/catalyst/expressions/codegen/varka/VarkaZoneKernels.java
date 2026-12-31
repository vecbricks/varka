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

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.time.Instant;
import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.IntStream;
import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneFixtures.RuleSet;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.ValidityFill;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;

/**
 * Runs the kernels of a time zone conversion around the changes of offset of every zone of the
 * JVM, and compares each row with {@code java.time}'s answer.
 *
 * <p>What varies is a value given to a check: the conversion ({@link Rule}), the kernels
 * ({@link Kernel}), and how a batch's arguments are written ({@link Filler}). So a test can run a
 * check on a broken one and see that the check fails. A check returns a {@link Report} and throws
 * nothing for a wrong answer.
 */
final class VarkaZoneKernels {

  static final long MICROS = VarkaChronoZoneChanges.MICROS;

  /** The least and the greatest instant a batch may hold: 18 hours inside the ends of a long. */
  static final long LEAST = Long.MIN_VALUE + VarkaBatchArgs.MAX_OFFSET_MICROS;
  static final long GREATEST = Long.MAX_VALUE - VarkaBatchArgs.MAX_OFFSET_MICROS;

  /** The forms the checks run, each a fixed count of steps. */
  static final List<ZoneForm> FORMS =
      List.of(ZoneForm.ONE, ZoneForm.STEPS_2, ZoneForm.STEPS_8);

  /** The changes whose rows are made at once: as many as the widest form has steps. */
  static final int RUN = 8;

  /** The seconds either side of a change that {@link Points#SECONDS} reads. */
  static final int WINDOW = 7200;

  private static final String DECLINED = "declined";

  /** What {@link Mismatch#got} holds for a batch that had to be declined and was not. */
  static final String ANSWERED = "answered";

  /** What an argument holds before anything is written to it: one left so gives wrong rows. */
  private static final long UNWRITTEN = 0x5555_5555_5555L;

  /** Offsets, of the spellings that Spark accepts and the JVM's list of ids does not hold. */
  private static final List<String> OFFSETS = List.of("UTC", "Z", "+00:00", "+01:00", "-08",
      "-08:00", "+05:45", "-13:33:33", "+14:00", "-12:00", "+18:00", "-18:00", "UTC+01:30",
      "GMT-03:00");

  private VarkaZoneKernels() {
  }

  /**
   * The operands to read around a change, as a rule of one cut has them. A rule of two, the ends of
   * a gap or an overlap, reads both sides of each cut for {@link #BESIDE}, a microsecond more and
   * the middle for {@link #EDGES}, and for the others two hours either side of the two.
   */
  enum Points {
    /** The change, and a microsecond either side of it. */
    BESIDE,
    /** The change, and where its gap or overlap starts and ends, with their neighbours. */
    EDGES,
    /** Two hours either side, a second apart. */
    SECONDS,
    /** {@link #EDGES}, and two hours either side a minute apart. */
    MINUTES,
    /** {@link #EDGES} and {@link #SECONDS}. */
    BOTH
  }

  /** One conversion: a kernel's tree, the operands to try it on, and the answers. */
  interface Rule {
    /** The tree, over long column 0 and zone 0. */
    VarkaVectorIR root();

    /** The operands to read around {@code change}, ascending, some on each side of each cut. */
    long[] points(ZoneOffsetTransition change, Points which);

    /** The operands from which on another offset holds, ascending. */
    long[] cuts(ZoneOffsetTransition change);

    /** {@code java.time}'s answer. */
    long expected(ZoneId zone, long operand);

    /** The long columns of the tree: 2 for one that reads an offset to keep in column 1. */
    default int inputs() {
      return 1;
    }

    /** What column 1 holds in the rows around {@code change}. */
    default long kept(ZoneOffsetTransition change) {
      return 0;
    }

    /** {@code java.time}'s answer to a row that holds {@code kept} in column 1. */
    default long expected(ZoneId zone, long operand, long kept) {
      return expected(zone, operand);
    }

    /**
     * Whether a change has two cuts, and a kernel with no step must decline a batch between them:
     * local times that the change skips or repeats.
     */
    default boolean declinesBetweenCuts() {
      return false;
    }
  }

  /** {@code java.time}'s answers to {@code x}. */
  static long[] answers(Rule rule, ZoneId zone, long[] x) {
    return Arrays.stream(x).map(at -> rule.expected(zone, at)).toArray();
  }

  /** {@code java.time}'s answers to the rows of {@code x} and {@code kept}, null for no column. */
  static long[] answers(Rule rule, ZoneId zone, long[] x, @Nullable long[] kept) {
    if (kept == null) {
      return answers(rule, zone, x);
    }
    long[] answers = new long[x.length];
    for (int i = 0; i < x.length; i++) {
      answers[i] = rule.expected(zone, x[i], kept[i]);
    }
    return answers;
  }

  /** The local time of an instant. */
  static final Rule TO_LOCAL = new InstantToLocal(0);

  /** Its answers are {@code error} microseconds late: 0, or a fault that a test plants. */
  record InstantToLocal(long error) implements Rule {

    @Override
    public VarkaVectorIR root() {
      return new ToLocal(new ColumnRef(0, LaneType.LONG), 0);
    }

    @Override
    public long[] points(ZoneOffsetTransition change, Points which) {
      long at = change.toEpochSecond();
      long size = Math.abs(change.getDuration().getSeconds());
      long[] beside = {at * MICROS - 1, at * MICROS, at * MICROS + 1};
      long[] edges = {(at - size) * MICROS - 1, (at - size) * MICROS, at * MICROS - 1,
          at * MICROS, at * MICROS + 1, (at + size) * MICROS - 1, (at + size) * MICROS};
      long[] points = switch (which) {
        case BESIDE -> beside;
        case EDGES -> edges;
        case SECONDS -> withWindow(new long[0], at, 1);
        case MINUTES -> withWindow(edges, at, 60);
        case BOTH -> withWindow(edges, at, 1);
      };
      Arrays.sort(points);
      return points;
    }

    @Override
    public long[] cuts(ZoneOffsetTransition change) {
      return new long[] {change.toEpochSecond() * MICROS};
    }

    @Override
    public long expected(ZoneId zone, long operand) {
      Instant second = Instant.ofEpochSecond(Math.floorDiv(operand, MICROS));
      return operand + zone.getRules().getOffset(second).getTotalSeconds() * MICROS + error;
    }

    /** {@code first}, then every {@code step} seconds of the window around second {@code at}. */
    private static long[] withWindow(long[] first, long at, int step) {
      long[] points = Arrays.copyOf(first, first.length + 2 * WINDOW / step);
      for (int i = first.length; i < points.length; i++) {
        points[i] = (at - WINDOW + (long) (i - first.length) * step) * MICROS;
      }
      return points;
    }
  }

  /** Every zone id of the JVM, Spark's short names and a sample of offsets. */
  static List<String> allIds() {
    var ids = new ArrayList<String>(ZoneId.getAvailableZoneIds().stream().sorted().toList());
    ZoneId.SHORT_IDS.keySet().stream().sorted().forEach(ids::add);
    ids.addAll(OFFSETS);
    return ids.stream().distinct().toList();
  }

  /** {@code ids} as Spark reads them, grouped by their rules, in the order of each first id. */
  static List<RuleSet> sets(List<String> ids) {
    var byRules = new LinkedHashMap<ZoneRules, List<String>>();
    for (String id : ids) {
      byRules.computeIfAbsent(DateTimeUtils.getZoneId(id).getRules(), _ -> new ArrayList<>())
          .add(id);
    }
    var sets = new ArrayList<RuleSet>();
    byRules.forEach((rules, same) ->
        sets.add(new RuleSet(sets.size(), same.getFirst(), rules, List.copyOf(same))));
    return sets;
  }

  /** The changes from second {@code from} to before second {@code to}, by java.time's own walk. */
  static List<ZoneOffsetTransition> changes(ZoneRules rules, long from, long to) {
    var found = new ArrayList<ZoneOffsetTransition>();
    var next = rules.nextTransition(Instant.ofEpochSecond(from - 1));
    while (next != null && next.toEpochSecond() < to) {
      found.add(next);
      next = rules.nextTransition(next.getInstant());
    }
    return found;
  }

  /**
   * The rows of some consecutive changes, ascending: those of change {@code c} are from {@code
   * starts[c]} to before {@code starts[c + 1]}.
   */
  record Run(List<ZoneOffsetTransition> changes, long[] x, int[] starts) {

    /** @throws IllegalStateException if the rows of two changes meet, so that a batch around one
     *     change would span the other too */
    static Run of(Rule rule, Points which, List<ZoneOffsetTransition> changes) {
      long[][] points = new long[changes.size()][];
      int[] starts = new int[changes.size() + 1];
      for (int c = 0; c < points.length; c++) {
        points[c] = rule.points(changes.get(c), which);
        starts[c + 1] = starts[c] + points[c].length;
        if (c > 0 && points[c][0] <= points[c - 1][points[c - 1].length - 1]) {
          throw new IllegalStateException("the rows around " + changes.get(c - 1) + " and "
              + changes.get(c) + " meet");
        }
      }
      long[] x = new long[starts[points.length]];
      for (int c = 0; c < points.length; c++) {
        System.arraycopy(points[c], 0, x, starts[c], points[c].length);
      }
      return new Run(changes, x, starts);
    }

    /** Column 1 of {@code rule} over these rows, or null for a rule that has none. */
    @Nullable long[] kept(Rule rule) {
      if (rule.inputs() == 1) {
        return null;
      }
      long[] kept = new long[x.length];
      for (int c = 0; c < changes.size(); c++) {
        Arrays.fill(kept, starts[c], starts[c + 1], rule.kept(changes.get(c)));
      }
      return kept;
    }

    /**
     * Where the batches of a kernel of {@code steps} steps start and end: {@code steps} changes a
     * batch, or with no step the rows between one cut and the next.
     */
    int[] batches(Rule rule, int steps) {
      var bounds = IntStream.builder().add(0);
      for (int c = 0; c < changes.size(); c++) {
        int row = starts[c];
        for (long cut : steps == 0 ? rule.cuts(changes.get(c)) : new long[0]) {
          while (x[row] < cut) {
            row++;
          }
          bounds.add(row);
        }
        if (steps == 0 || (c + 1) % steps == 0 || c + 1 == changes.size()) {
          bounds.add(starts[c + 1]);
        }
      }
      return bounds.build().toArray();
    }
  }

  /** The kernel of a rule in one form. Every worker of a check calls the same one. */
  record Kernel(ZoneForm form, VarkaFusedKernel kernel, VarkaGeneratedClassLoader loader,
      List<Program> programs, int longArgs) {

    static Kernel of(Rule rule, ZoneForm form, VarkaEmitOptions base) {
      return of(rule.root(), rule.inputs(), form, base);
    }

    static Kernel of(VarkaVectorIR root, int numInputs, ZoneForm form, VarkaEmitOptions base) {
      VarkaEmitOptions options = base.withZoneForm(form);
      List<VarkaVectorIR> roots = List.of(root);
      List<Program> programs = VarkaBatchArgs.layout(roots, 0, options);
      Program last = programs.getLast();
      var loaded =
          VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(roots, numInputs, 0, options));
      return new Kernel(form, loaded.kernel(), loaded.loader(), programs,
          last.first() + last.count());
    }
  }

  /** Writes the arguments of a batch from its least and greatest live operand. */
  interface Filler {
    /** False for a batch that the kernel does not cover, which declines. */
    boolean fill(Kernel kernel, String zoneId, long least, long greatest, long[] longArgs);
  }

  /**
   * Fills from {@code provider}'s zone data, under the conditions of {@code VarkaKernelRunner} in
   * sql/core, which this module cannot call. {@code VarkaBatchArgRunnerSuite} holds the runner to
   * them.
   */
  static Filler production(VarkaZoneData.Provider provider) {
    // Looking a zone up hashes its rules, so each is looked up once, as a task does.
    var zones = new ConcurrentHashMap<String, VarkaZoneData>();
    return (kernel, zoneId, least, greatest, longArgs) -> {
      VarkaZoneData zone = zones.computeIfAbsent(zoneId, provider::of);
      if (zone == null) {
        throw new IllegalStateException("no zone data serves " + zoneId);
      }
      return kernel.programs().stream().allMatch(
          p -> fill(p, zone, kernel.form(), least, greatest, longArgs));
    };
  }

  /**
   * Writes one program's arguments for the operands from {@code least} to {@code greatest}. False
   * for a range that {@code form} does not cover: too many changes for its steps, or for a table a
   * value outside its years.
   */
  static boolean fill(Program program, VarkaZoneData zone, ZoneForm form, long least,
      long greatest, long[] longArgs) {
    if (least < LEAST || greatest > GREATEST) {
      return false;
    }
    VarkaZoneData data = VarkaBatchArgs.dataOf(program.node(), zone);
    if (form == ZoneForm.TABLE) {
      return VarkaZoneTable.covers(least, greatest)
          && data.toLocalTable(longArgs, program.first());
    }
    if (data.changes(least, greatest) > form.steps()) {
      return false;
    }
    data.toLocalArgs(least, greatest, form.steps(), longArgs, program.first());
    return true;
  }

  private static final Map<String, VarkaZoneData> DATA = new ConcurrentHashMap<>();

  /** Production's data of {@code zoneId}. */
  static VarkaZoneData data(String zoneId) {
    return DATA.computeIfAbsent(zoneId, id ->
        Objects.requireNonNull(VarkaChronoZone.PROVIDER.of(id), "no zone data serves " + id));
  }

  /**
   * The {@code longArgs} of {@code batch}: {@code literals}, then the arguments of each program
   * from the range of its operand over the live rows, as {@code VarkaBatchRanges} in sql/core works
   * it out. Null if {@code form} does not cover some program's range, or if a range is unknown.
   */
  static @Nullable long[] batchArgs(List<Program> programs, ZoneForm form, List<String> zoneIds,
      long[] literals, LongBatch batch) {
    long[] args = VarkaBatchArgs.argsLength(literals, literals.length, programs);
    Arrays.fill(args, literals.length, args.length, UNWRITTEN);
    int columns = batch.data().length;
    boolean[] live = new boolean[columns];
    boolean[] nulls = new boolean[columns];
    long[] least = new long[columns];
    long[] greatest = new long[columns];
    Arrays.fill(least, Long.MAX_VALUE);
    Arrays.fill(greatest, Long.MIN_VALUE);
    for (int c = 0; c < columns; c++) {
      for (int i = 0; i < batch.length(); i++) {
        if (batch.nulls()[c][i]) {
          nulls[c] = true;
        } else {
          live[c] = true;
          least[c] = Math.min(least[c], batch.data()[c][i]);
          greatest[c] = Math.max(greatest[c], batch.data()[c][i]);
        }
      }
    }
    var values = new VarkaRangeAnalysis.Literals(slot -> {
      throw new IllegalArgumentException("an int literal in a kernel of longs: " + slot);
    }, slot -> OptionalLong.of(literals[slot]));
    long[] range = new long[2];
    for (Program p : programs) {
      VarkaZoneData zone = data(zoneIds.get(p.node().zone()));
      boolean covered = switch (VarkaOperandRange.compile(p.node().operand(), values)
          .range(live, nulls, least, greatest, range)) {
        case LIVE -> fill(p, zone, form, range[0], range[1], args);
        case UNKNOWN -> false;
        case EMPTY -> {
          if (form == ZoneForm.TABLE) {
            // A table is there whatever the batch holds, so any range inside it will do.
            yield fill(p, zone, form, 0, 0, args);
          }
          VarkaBatchArgs.neutral(p, args);
          yield true;
        }
      };
      if (!covered) {
        return null;
      }
    }
    return args;
  }

  static final Filler PRODUCTION = production(VarkaChronoZone.PROVIDER);

  /**
   * A wrong row: {@code got} is a value, {@code null}, why its batch has no answer, or {@link
   * #ANSWERED}.
   */
  record Mismatch(String zoneId, ZoneForm form, long operand, String got, long want) {}

  /** What was read, and the first wrong row in the order of the sets of rules. */
  record Report(long sets, long changes, long batches, long rows, Optional<Mismatch> first) {

    static final Report NONE = new Report(0, 0, 0, 0, Optional.empty());

    Report plus(Report next) {
      return new Report(sets + next.sets, changes + next.changes, batches + next.batches,
          rows + next.rows, first.or(next::first));
    }
  }

  /**
   * The buffers of one worker, for one zone. The arguments of a kernel are one array that every
   * batch reuses and nothing clears, as the runner's is, so an entry that a fill leaves unwritten
   * gives a wrong row in a later batch.
   */
  static final class Batch implements AutoCloseable {

    private static final long[] STRIDE = {Long.BYTES};
    private static final long[] STRIDES = {Long.BYTES, Long.BYTES};

    private final RuleSet set;
    private final Filler filler;
    private final Arena arena = Arena.ofConfined();
    private final Map<Kernel, long[]> longArgs = new IdentityHashMap<>();
    private long[] got = new long[0];
    private int calls;
    private int capacity;
    private MemorySegment in = MemorySegment.NULL;
    private MemorySegment inKept = MemorySegment.NULL;
    private MemorySegment inValidity = MemorySegment.NULL;
    private MemorySegment out = MemorySegment.NULL;
    private MemorySegment outValidity = MemorySegment.NULL;
    private long changes;
    private long batches;
    private long rows;

    Batch(RuleSet set, Filler filler) {
      this.set = set;
      this.filler = filler;
    }

    /** A batch with no right answer: the row where that shows, and what is there. */
    private record Wrong(int row, String got) {}

    /**
     * Runs each kernel over the rows of {@code x} in the batches that {@code batches} gives it,
     * and returns the first row that is not {@code want}'s. A kernel after the first wrong one is
     * not run. Under {@code nullFirst} each batch has one row more, its first: a null over the
     * least long.
     */
    @Nullable Mismatch compare(List<Kernel> kernels, long[] x, long[] want,
        Function<Kernel, int[]> batches, boolean nullFirst) {
      return compare(kernels, x, null, want, batches, nullFirst, false);
    }

    /**
     * As above, with {@code kept} in column 1 unless it is null. Under {@code betweenCuts} the
     * batches of a kernel with no step come in threes, before, inside and after a window, and the
     * one inside must be declined.
     */
    @Nullable Mismatch compare(List<Kernel> kernels, long[] x, @Nullable long[] kept, long[] want,
        Function<Kernel, int[]> batches, boolean nullFirst, boolean betweenCuts) {
      for (Kernel kernel : kernels) {
        Mismatch wrong = compare(kernel, x, kept, want, batches.apply(kernel), nullFirst,
            betweenCuts && kernel.form().steps() == 0);
        if (wrong != null) {
          return wrong;
        }
      }
      return null;
    }

    private @Nullable Mismatch compare(Kernel kernel, long[] x, @Nullable long[] kept, long[] want,
        int[] bounds, boolean nullFirst, boolean secondOfThreeDeclines) {
      if (got.length < x.length) {
        got = new long[x.length];
      }
      for (int b = 1; b < bounds.length; b++) {
        int from = bounds[b - 1];
        int to = bounds[b];
        if (secondOfThreeDeclines && b % 3 == 2) {
          String answer;
          try {
            answer = fill(kernel, x, from, to) ? ANSWERED : DECLINED;
          } catch (RuntimeException e) {
            answer = e.toString();
          }
          if (!answer.equals(DECLINED)) {
            return new Mismatch(set.id(), kernel.form(), x[from], answer, want[from]);
          }
          continue;
        }
        Wrong wrong = run(kernel, x, kept, from, to, nullFirst, got);
        if (wrong == null) {
          int row = Arrays.mismatch(got, from, to, want, from, to);
          if (row >= 0) {
            wrong = new Wrong(from + row, Long.toString(got[from + row]));
          }
        }
        if (wrong != null) {
          return new Mismatch(set.id(), kernel.form(), x[wrong.row()], wrong.got(),
              want[wrong.row()]);
        }
      }
      return null;
    }

    /** The answers of {@code kernel} to {@code x} as one batch, which it must have. */
    long[] answers(Kernel kernel, long[] x) {
      return answers(kernel, x, null);
    }

    /** As above, with {@code kept} in column 1 unless it is null. */
    long[] answers(Kernel kernel, long[] x, @Nullable long[] kept) {
      long[] answers = new long[x.length];
      Wrong wrong = run(kernel, x, kept, 0, x.length, false, answers);
      if (wrong != null) {
        throw new IllegalStateException(set.id() + ", " + kernel.form() + ", from " + x[0]
            + " to " + x[x.length - 1] + ": " + wrong);
      }
      return answers;
    }

    /**
     * Runs {@code kernel} over {@code n} rows, all of them null over the two ends of a long, with
     * arguments that nobody has written, and returns what is wrong with its answer.
     */
    @Nullable String nulls(Kernel kernel, int n) {
      reserve(n);
      for (int i = 0; i < n; i++) {
        in.setAtIndex(ValueLayout.JAVA_LONG, i, i % 2 == 0 ? Long.MIN_VALUE : Long.MAX_VALUE);
      }
      long[] args = new long[kernel.longArgs()];
      Arrays.fill(args, UNWRITTEN);
      for (ValidityFill fill : ValidityFill.BOTH) {
        int status = call(kernel, args, n, n, false, fill);
        int row = wrongValidity(n, n);
        if (status != 0 || row >= 0) {
          return "status " + status + ", and the first row with a value is " + row;
        }
      }
      return null;
    }

    /** The arguments of {@code kernel}, which every batch of it reuses. */
    private long[] args(Kernel kernel) {
      return longArgs.computeIfAbsent(kernel, k -> {
        long[] unwritten = new long[k.longArgs()];
        Arrays.fill(unwritten, UNWRITTEN);
        return unwritten;
      });
    }

    /**
     * Writes the arguments of a batch of rows {@code from} to before {@code to}, or returns false
     * for one that is declined. The rows need not ascend: the local times of ascending instants go
     * back at an overlap.
     */
    private boolean fill(Kernel kernel, long[] x, int from, int to) {
      long least = Long.MAX_VALUE;
      long greatest = Long.MIN_VALUE;
      for (int i = from; i < to; i++) {
        least = Math.min(least, x[i]);
        greatest = Math.max(greatest, x[i]);
      }
      return filler.fill(kernel, set.id(), least, greatest, args(kernel));
    }

    /** Runs rows {@code from} to before {@code to} as one batch, and copies its answers out. */
    private @Nullable Wrong run(Kernel kernel, long[] x, @Nullable long[] kept, int from, int to,
        boolean nullFirst, long[] answers) {
      int nulls = nullFirst ? 1 : 0;
      int n = to - from + nulls;
      reserve(n);
      int status;
      try {
        if (!fill(kernel, x, from, to)) {
          return new Wrong(from, DECLINED);
        }
        if (nullFirst) {
          in.setAtIndex(ValueLayout.JAVA_LONG, 0, Long.MIN_VALUE);
          inKept.setAtIndex(ValueLayout.JAVA_LONG, 0, Long.MIN_VALUE);
        }
        MemorySegment.copy(x, from, in, ValueLayout.JAVA_LONG, nulls * 8L, to - from);
        if (kept != null) {
          MemorySegment.copy(kept, from, inKept, ValueLayout.JAVA_LONG, nulls * 8L, to - from);
        }
        status = call(kernel, args(kernel), n, nulls, kept != null,
            ValidityFill.BOTH.get(calls++ % 2));
      } catch (RuntimeException e) {
        return new Wrong(from, e.toString());
      }
      if (status != 0) {
        return new Wrong(from, "status " + status);
      }
      int row = wrongValidity(n, nulls);
      if (row >= 0) {
        return row < nulls ? new Wrong(from, "a value for the null row before it")
            : new Wrong(from + row - nulls, "null");
      }
      MemorySegment.copy(out, ValueLayout.JAVA_LONG, nulls * 8L, answers, from,
          to - from);
      batches++;
      rows += to - from;
      return null;
    }

    /**
     * Calls {@code kernel} over {@code n} rows, the first {@code nulls} of them null in each of its
     * columns, which are two under {@code withKept}.
     */
    private int call(Kernel kernel, long[] args, int n, int nulls, boolean withKept,
        ValidityFill fill) {
      for (int w = 0; w < words(n); w++) {
        inValidity.setAtIndex(ValueLayout.JAVA_LONG, w, word(w, nulls, n));
      }
      // Neither an earlier kernel's rows nor its validity may pass for this one's.
      out.asSlice(0, n * 8L).fill((byte) 0x5A);
      outValidity.asSlice(0, words(n) * 8L).fill(fill.value());
      long bitmap = nulls == 0 || nulls == n ? 0L : inValidity.address();
      long[] src = withKept ? new long[] {in.address(), inKept.address()}
          : new long[] {in.address()};
      long[] srcValidity = withKept ? new long[] {bitmap, bitmap} : new long[] {bitmap};
      int[] nullCount = withKept ? new int[] {nulls, nulls} : new int[] {nulls};
      long[] dst = {out.address()};
      long[] dstValidity = {outValidity.address()};
      VarkaFusedKernel k = kernel.kernel();
      return VarkaKernelChecks.sanitized(k, n, withKept ? STRIDES : STRIDE, STRIDE, src,
          srcValidity, dst, dstValidity, scratch -> k.run(src, srcValidity, nullCount, dst,
              dstValidity, new int[0], args, n, scratch));
    }

    /** The first row that is null and must not be, or the other way round; -1 for none. */
    private int wrongValidity(int n, int nulls) {
      for (int w = 0; w < words(n); w++) {
        long got = outValidity.getAtIndex(ValueLayout.JAVA_LONG, w);
        // What the kernel leaves past the last row counts for nothing.
        long wrong = (got ^ word(w, nulls, n)) & word(w, 0, n);
        if (wrong != 0) {
          return w * 64 + Long.numberOfTrailingZeros(wrong);
        }
      }
      return -1;
    }

    /** Word {@code w} of a bitmap whose bits {@code from} to before {@code to} are set. */
    private static long word(int w, int from, int to) {
      int low = Math.clamp(from - w * 64L, 0, 64);
      int high = Math.clamp(to - w * 64L, 0, 64);
      return low >= high ? 0L : (-1L << low) & (-1L >>> (64 - high));
    }

    private static int words(int n) {
      return (n + 63) / 64;
    }

    /** Buffers for {@code n} rows, their bitmaps in whole words as Arrow allocates them. */
    private void reserve(int n) {
      if (n > capacity) {
        capacity = Math.max(n, 64);
        in = arena.allocate(capacity * 8L, 64);
        inKept = arena.allocate(capacity * 8L, 64);
        out = arena.allocate(capacity * 8L, 64);
        inValidity = arena.allocate(words(capacity) * 8L, 64);
        outValidity = arena.allocate(words(capacity) * 8L, 64);
      }
    }

    private Report report(@Nullable Mismatch first) {
      return new Report(1, changes, batches, rows, Optional.ofNullable(first));
    }

    @Override
    public void close() {
      arena.close();
    }
  }

  /**
   * Runs {@code check} over the sets of rules of {@code zoneIds}, in parallel. It returns the
   * set's first wrong row, or null for none.
   */
  static Report eachSet(List<String> zoneIds, Filler filler,
      BiFunction<RuleSet, Batch, Mismatch> check) {
    return sets(zoneIds).parallelStream().map(set -> {
      try (var batch = new Batch(set, filler)) {
        return batch.report(check.apply(set, batch));
      }
    }).reduce(Report.NONE, Report::plus);
  }

  /**
   * Runs {@code check} over the changes of {@code set} from second {@code from} to before second
   * {@code to}, {@link #RUN} at a time, up to the first wrong row.
   */
  static @Nullable Mismatch eachRun(RuleSet set, Batch batch, Rule rule, Points points, long from,
      long to, Function<Run, Mismatch> check) {
    List<ZoneOffsetTransition> changes = changes(set.rules(), from, to);
    for (int c = 0; c < changes.size(); c += RUN) {
      Run run = Run.of(rule, points, changes.subList(c, Math.min(c + RUN, changes.size())));
      batch.changes += run.changes().size();
      Mismatch wrong = check.apply(run);
      if (wrong != null) {
        return wrong;
      }
    }
    return null;
  }

  /** What a sweep reads: the conversion, the zones, the kernels, and the rows around a change. */
  record Spec(Rule rule, List<String> zoneIds, Filler filler, List<Kernel> kernels, Points points,
      boolean nullFirst) {}

  /**
   * Compares every kernel with {@code java.time} around each change from second {@code from} to
   * before second {@code to}. The expected answers of a run are worked out once for all kernels.
   */
  static Report sweep(Spec spec, long from, long to) {
    return eachSet(spec.zoneIds(), spec.filler(), (set, batch) -> {
      ZoneId zone = DateTimeUtils.getZoneId(set.id());
      return eachRun(set, batch, spec.rule(), spec.points(), from, to, run -> {
        long[] kept = run.kept(spec.rule());
        long[] want = answers(spec.rule(), zone, run.x(), kept);
        return batch.compare(spec.kernels(), run.x(), kept, want,
            kernel -> run.batches(spec.rule(), kernel.form().steps()), spec.nullFirst(),
            spec.rule().declinesBetweenCuts());
      });
    });
  }
}
