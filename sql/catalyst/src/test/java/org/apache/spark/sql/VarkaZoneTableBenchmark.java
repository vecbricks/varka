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

package org.apache.spark.sql;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.management.ManagementFactory;
import java.nio.ByteOrder;
import java.time.Instant;
import java.time.ZoneId;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;

import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAllocationSampler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZone;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneIndexMap;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneLadder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneTable;

/**
 * What the packed table of a time zone costs (VARKA-686, part d): 16 bytes a bucket and two
 * gathers, against the same table in three arrays and three gathers, and against the steps that a
 * batch of few changes takes.
 *
 * <p>Every arm turns the same instants into local times in {@code America/Los_Angeles}, in batches
 * of {@link #CHUNK} rows in no order with no null, and the first case of each section is {@code
 * java.time} a row, which Spark's row path calls. The loops written by hand price the layout and
 * where the gathers' indices are written: beside the gathers, or for the whole batch in a pass
 * before them. The kernels are the emitter's, so they price the table against the steps:
 *
 * <ul>
 *   <li>ten years, whose part of the table is about 9 KB, and 1900 to 2100, all 184 KB of it: the
 *       three loops and the table's kernel;</li>
 *   <li>297 days with two changes: the kernel of two steps and the table's;</li>
 *   <li>1389 days with eight: the kernel of eight steps and the table's.</li>
 * </ul>
 *
 * <p>Before a section is timed, the rows of each of its arms are compared with {@code java.time}.
 * The reading is the median of a sweep of stack depths, as {@link VarkaZoneStepBenchmark} explains:
 * at one depth a ratio near 1 says nothing on an AVX2 host. A kernel that no batch reaches on the
 * host is not timed: the table's where C2 compiles no gather of longs, and that of eight steps
 * where it compiles no mask of two long lanes. There the kernel of two steps is timed as a session
 * emits it, with no mask, and is named so. The loops still are, for what they lose. A form that
 * reads the table with no gather would be timed beside them.
 *
 * <p>A dry run ({@code -Dvarka.bench.dryRun=true}) emits and checks every arm and sweeps four
 * depths. A timed run needs {@link VarkaStackSweepBenchmark#EXCLUDE_FLAG}. On whatever CPU the run
 * draws, at its own width and at two lanes:
 * <pre>
 *   EXCLUDE="-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f create-commit=false -f class=VarkaZoneTableBenchmark -f extra-java-options="$EXCLUDE"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f create-commit=false -f class=VarkaZoneTableBenchmark \
 *     -f extra-java-options="$EXCLUDE -XX:MaxVectorSize=16"
 * </pre>
 */
public class VarkaZoneTableBenchmark extends VarkaBenchmarkBase {

  /** The rows of a batch, Spark's {@code COLUMN_BATCH_SIZE}. */
  private static final int CHUNK = VarkaHyperbolicPortBenchmark.CHUNK;

  /**
   * The rows of a drive, which the sweep divides a timing by: four batches of their own rows, whose
   * instants reach nearly every cache line of the whole table.
   */
  private static final int ROWS = VarkaHyperbolicPortBenchmark.BUFFER_ROWS;

  private static final int WARM_CALLS = 20_000;
  private static final int ALLOCATION_PASSES = 8;

  private static final long MICROS = 1_000_000L;
  private static final String ZONE = "America/Los_Angeles";
  private static final ZoneRules RULES = ZoneId.of(ZONE).getRules();

  private static final VectorSpecies<Long> S = LongVector.SPECIES_PREFERRED;

  /**
   * As wide as {@link #S}, as the emitter and {@link VarkaZoneIndexMap} have it: a second species
   * of ints in the JVM would leave the vectors of both boxed.
   */
  private static final VectorSpecies<Integer> INDEX = IntVector.SPECIES_PREFERRED;

  private static final ByteOrder ORDER = ByteOrder.nativeOrder();

  private static final ToLocal ROOT = new ToLocal(new ColumnRef(0, LaneType.LONG), 0);

  /** The packed table: a bucket's change, then its two offsets in one long. */
  private static final long[] PACKED = packed();

  // The same table as three arrays: the offset before the change, the change, the offset after.
  private static final long[] BEFORE = new long[VarkaZoneTable.BUCKETS];
  private static final long[] CHANGE = new long[VarkaZoneTable.BUCKETS];
  private static final long[] AFTER = new long[VarkaZoneTable.BUCKETS];

  static {
    for (int b = 0; b < VarkaZoneTable.BUCKETS; b++) {
      CHANGE[b] = PACKED[2 * b];
      BEFORE[b] = VarkaZoneTable.offsetMicros(PACKED[2 * b + 1], false);
      AFTER[b] = VarkaZoneTable.offsetMicros(PACKED[2 * b + 1], true);
    }
  }

  private static long[] packed() {
    long[] table = new long[VarkaZoneTable.LONGS];
    require(VarkaChronoZone.of(ZONE).toLocalTable(table, 0), ZONE + " has no table");
    return table;
  }

  /** The instants of a column, uniform from {@code from} to before {@code until}. */
  private enum Span {
    DAYS_297("297 days, 2 changes", "2021-02-01T00:00:00Z", 297, 2),
    DAYS_1389("1389 days, 8 changes", "2021-02-01T00:00:00Z", 1389, 8),
    TEN_YEARS("ten years, 20 changes", "2015-01-01T00:00:00Z", 3653, 20),
    WHOLE_TABLE("1900 to 2100", "1900-01-01T00:00:00Z", 73049, -1);

    private final String label;
    private final long from;
    private final long until;

    /** The changes between the ends, or -1 where no arm counts them. */
    private final int changes;

    Span(String label, String from, int days, int changes) {
      this.label = label;
      this.from = Instant.parse(from).getEpochSecond() * MICROS;
      this.until = this.from + days * 86_400L * MICROS;
      this.changes = changes;
    }

    /** The instants of a drive in memory aligned as a column's is. */
    private MemorySegment instants(Arena arena) {
      long[] x = new SplittableRandom(0x686L).longs(ROWS, from, until).toArray();
      if (changes >= 0) {
        // Both ends, so that every run of the class has the range of the label.
        x[CHUNK / 3] = from;
        x[CHUNK / 2] = until - 1;
        int spanned = VarkaChronoZone.of(ZONE).changes(from, until - 1);
        require(spanned == changes, label + " spans " + spanned);
      }
      MemorySegment in = arena.allocate(ROWS * 8L, 64);
      MemorySegment.copy(x, 0, in, ValueLayout.JAVA_LONG, 0, ROWS);
      return in;
    }
  }

  /** One way to turn the batch of instants at byte {@code at} of {@code in} into local times. */
  private interface Loop {
    void run(MemorySegment in, long at, MemorySegment out);
  }

  private static void javaTime(MemorySegment in, long at, MemorySegment out) {
    for (long i = 0; i < CHUNK * 8L; i += 8) {
      long instant = in.get(ValueLayout.JAVA_LONG, at + i);
      Instant second = Instant.ofEpochSecond(Math.floorDiv(instant, MICROS));
      out.set(ValueLayout.JAVA_LONG, i,
          instant + RULES.getOffset(second).getTotalSeconds() * MICROS);
    }
  }

  /** The bucket of each instant, clamped to the last, in the low half of the ints. */
  private static IntVector buckets(LongVector x) {
    return ((IntVector) x.sub(VarkaZoneTable.ORIGIN)
        .lanewise(VectorOperators.LSHR, VarkaZoneTable.SHIFT)
        .convertShape(VectorOperators.L2I, INDEX, 0)).min(VarkaZoneTable.BUCKETS - 1);
  }

  /** The local times from the instants and the two longs of their buckets. */
  private static LongVector local(LongVector x, LongVector change, LongVector word) {
    VectorMask<Long> after = x.compare(VectorOperators.GE, change);
    return word.lanewise(VectorOperators.LSHR, 32).blend(word, after)
        .lanewise(VectorOperators.LSHL, 32)
        .lanewise(VectorOperators.ASHR, 32 - VarkaZoneTable.UNIT_SHIFT).add(x);
  }

  // Every batch is a whole number of vectors, so no loop below has a tail.

  private static LongVector load(MemorySegment in, long at, int row) {
    return LongVector.fromMemorySegment(S, in, at + row * 8L, ORDER);
  }

  private static void store(LongVector local, MemorySegment out, int row) {
    local.intoMemorySegment(out, row * 8L, ORDER);
  }

  private static void threeGathers(MemorySegment in, long at, MemorySegment out, int[] index) {
    for (int i = 0; i < CHUNK; i += S.length()) {
      LongVector x = load(in, at, i);
      buckets(x).intoArray(index, 0);
      LongVector before = LongVector.fromArray(S, BEFORE, 0, index, 0);
      LongVector change = LongVector.fromArray(S, CHANGE, 0, index, 0);
      LongVector after = LongVector.fromArray(S, AFTER, 0, index, 0);
      store(x.add(before.blend(after, x.compare(VectorOperators.GE, change))), out, i);
    }
  }

  private static void indicesBeside(MemorySegment in, long at, MemorySegment out, int[] index) {
    for (int i = 0; i < CHUNK; i += S.length()) {
      LongVector x = load(in, at, i);
      buckets(x).lanewise(VectorOperators.LSHL, 1).intoArray(index, 0);
      LongVector word = LongVector.fromArray(S, PACKED, 1, index, 0);
      LongVector change = LongVector.fromArray(S, PACKED, 0, index, 0);
      store(local(x, change, word), out, i);
    }
  }

  /** {@code map} has a vector of ints past the batch, whose upper half each store leaves zero. */
  private static void indicesFirst(MemorySegment in, long at, MemorySegment out, int[] map) {
    for (int i = 0; i < CHUNK; i += S.length()) {
      buckets(load(in, at, i)).lanewise(VectorOperators.LSHL, 1).intoArray(map, i);
    }
    for (int i = 0; i < CHUNK; i += S.length()) {
      LongVector x = load(in, at, i);
      LongVector word = LongVector.fromArray(S, PACKED, 1, map, i);
      LongVector change = LongVector.fromArray(S, PACKED, 0, map, i);
      store(local(x, change, word), out, i);
    }
  }

  /** One case of a section: a loop, or an emitted kernel, over the batches of a drive. */
  private static final class Arm implements Runnable {
    private final String name;
    private final Loop loop;
    private final MemorySegment in;
    private final MemorySegment out;

    /** The kernel that {@code loop} calls, or null. */
    private final VarkaFusedKernel kernel;

    Arm(String name, Loop loop, MemorySegment in, MemorySegment out, VarkaFusedKernel kernel) {
      this.name = name;
      this.loop = loop;
      this.in = in;
      this.out = out;
      this.kernel = kernel;
    }

    @Override
    public void run() {
      for (long at = 0; at < ROWS * 8L; at += CHUNK * 8L) {
        loop.run(in, at, out);
      }
    }

    /**
     * Fails the run unless every row is {@code java.time}'s, asked here and not by {@link
     * #javaTime}, whose compiled code is to see the segments of a drive alone.
     */
    void check() {
      for (long at = 0; at < ROWS * 8L; at += CHUNK * 8L) {
        long[] want = in.asSlice(at, CHUNK * 8L).toArray(ValueLayout.JAVA_LONG);
        for (int i = 0; i < CHUNK; i++) {
          Instant second = Instant.ofEpochSecond(Math.floorDiv(want[i], MICROS));
          want[i] += RULES.getOffset(second).getTotalSeconds() * MICROS;
        }
        out.fill((byte) 0);
        loop.run(in, at, out);
        int row = Arrays.mismatch(want, out.toArray(ValueLayout.JAVA_LONG));
        if (row >= 0) {
          throw requirementFailed(name + " is wrong at the instant "
              + in.get(ValueLayout.JAVA_LONG, at + row * 8L));
        }
      }
    }

    /** The fewest bytes one drive allocates on this thread. */
    long allocated() {
      long least = Long.MAX_VALUE;
      for (int pass = 0; pass < ALLOCATION_PASSES; pass++) {
        long before = VarkaAllocationSampler.allocatedBytes();
        run();
        least = Math.min(least, VarkaAllocationSampler.allocatedBytes() - before);
      }
      return least;
    }
  }

  /**
   * The emitted kernel of {@code form} over {@code in}, its batch arguments filled once; its steps
   * take a mask, as a session's do, unless {@code noMask}.
   */
  private Arm kernel(
      int id, ZoneForm form, boolean noMask, Span span, MemorySegment in, MemorySegment rows,
      VarkaGeneratedClassLoader loader, VarkaTierWitness witness, Arena arena) {
    claimCaseId(id);
    String className = "org.apache.spark.sql.varka.execution.VarkaZoneTableBench" + id;
    VarkaFusedKernel kernel = defineKernel(loader, className, VarkaLoopEmitter.emit(className,
        List.of(ROOT), 1, 0, null, null,
        VarkaEmitOptions.DEFAULTS.withZoneForm(form).withZoneStepMask(!noMask)));
    // Watched before it first runs, so that the witness sees its every compile.
    witness.watch(className);
    long[] args = new long[VarkaBatchArgs.count(ROOT, form)];
    if (form == ZoneForm.TABLE) {
      System.arraycopy(PACKED, 0, args, 0, args.length);
    } else {
      VarkaChronoZone.of(ZONE).toLocalArgs(span.from, span.until - 1, form.steps(), args, 0);
    }
    long[] src = new long[1];
    long[] srcValidity = {0L};
    int[] nulls = {0};
    long[] dst = {rows.address()};
    // A word-writing kernel owns the whole last word of its validity.
    long[] dstValidity = {arena.allocate(CHUNK / 8 + 8, 64).address()};
    int[] ints = VarkaZoneIndexMap.fit(kernel, new int[0], CHUNK);
    long scratch = VarkaEmitterTestSupport.scratch(kernel, CHUNK);
    String name = "kernel " + form + (noMask && form != ZoneForm.TABLE ? ", no mask" : "");
    return new Arm(name, (column, at, _) -> {
      src[0] = column.address() + at;
      int status = kernel.run(
          src, srcValidity, nulls, dst, dstValidity, ints, args, CHUNK, scratch);
      if (status != 0) {
        throw requirementFailed(name + " declined a batch: status " + status);
      }
    }, in, rows, kernel);
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    String exclude = VarkaStackSweepBenchmark.EXCLUDE_FLAG;
    require(dryRun() || ManagementFactory.getRuntimeMXBean().getInputArguments().contains(exclude),
        "a timed run needs " + exclude + " on the JVM, or the depths move as the helpers compile");
    require(CHUNK % S.length() == 0, "a batch is no whole number of vectors");
    boolean noGather = VarkaZoneTable.gatherFallsBack(VarkaHostIsa.host());
    boolean noMask = VarkaKernelPlan.twoLaneMasksFallBack(VarkaHostIsa.host());
    boolean eightSteps = VarkaZoneLadder.rung(8, VarkaZoneLadder.widest(noMask)) >= 0;
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try (Arena arena = Arena.ofConfined()) {
      var witness = VarkaTierWitness.get();
      MemorySegment rows = arena.allocate(CHUNK * 8L, 64);
      int id = 0;
      for (Span span : Span.values()) {
        MemorySegment in = span.instants(arena);
        var arms = new ArrayList<Arm>();
        var untimed = new ArrayList<Arm>();
        arms.add(new Arm("java.time a row", VarkaZoneTableBenchmark::javaTime, in, rows, null));
        switch (span) {
          case DAYS_297 -> arms.add(
              kernel(id++, ZoneForm.STEPS_2, noMask, span, in, rows, loader, witness, arena));
          case DAYS_1389 -> (eightSteps ? arms : untimed).add(
              kernel(id++, ZoneForm.STEPS_8, noMask, span, in, rows, loader, witness, arena));
          case TEN_YEARS, WHOLE_TABLE -> {
            int[] index = new int[INDEX.length()];
            int[] map = new int[CHUNK + INDEX.length()];
            arms.add(new Arm("three arrays, three gathers",
                (x, at, out) -> threeGathers(x, at, out, index), in, rows, null));
            arms.add(new Arm("packed, indices beside the gather",
                (x, at, out) -> indicesBeside(x, at, out, index), in, rows, null));
            arms.add(new Arm("packed, indices of the whole batch",
                (x, at, out) -> indicesFirst(x, at, out, map), in, rows, null));
          }
        }
        (noGather ? untimed : arms).add(
            kernel(id++, ZoneForm.TABLE, noMask, span, in, rows, loader, witness, arena));
        section("local time in " + ZONE + ", " + span.label, () -> measure(arms, untimed));
      }
      reportCaseIds();
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }

  /** Checks every arm, then settles, warms and sweeps those of {@code arms}. */
  private void measure(List<Arm> arms, List<Arm> untimed) {
    int depths = dryRun() ? 4 : VarkaStackSweepBenchmark.DEPTHS;
    int passes = dryRun() ? 1 : VarkaStackSweepBenchmark.PASSES;
    note(S.length() + " longs a vector (" + S.vectorBitSize() + "-bit), " + CHUNK
        + " rows a batch, " + depths + " depths of each helper, " + passes + " passes");
    for (Arm arm : untimed) {
      // The answers are right on every host.
      arm.check();
      note(arm.name + " is not timed: no batch reaches it on this host");
    }
    for (Arm arm : arms) {
      arm.check();
      if (arm.kernel != null) {
        note(arm.name + ": " + VarkaStackSweepBenchmark.settle(arm.kernel.getClass(), arm));
      }
    }
    VarkaStackSweepBenchmark.warmTimingPath(List.copyOf(arms), dryRun() ? 50 : WARM_CALLS);
    VarkaStackSweepBenchmark.sleepQuietly(dryRun() ? 0 : 2_000);
    for (Arm arm : arms) {
      // Compiled code answers now.
      arm.check();
      note(arm.name + ": every row is java.time's, " + arm.allocated() + " bytes allocated in "
          + ROWS + " rows");
    }
    note("| arm | median ns/row | of java.time | least | greatest | slow depths |");
    double control = 0;
    for (Arm arm : arms) {
      double[] timings = VarkaStackSweepBenchmark.sweep(arm, depths, passes);
      if (arm.kernel != null) {
        VarkaStackSweepBenchmark.checkTier(arm.name, arm.kernel, "the instants");
      }
      var r = VarkaStackSweepBenchmark.read(depths, timings);
      control = control == 0 ? r.median() : control;
      note(String.format(Locale.ROOT, "| %s | %.4f | %.3f | %.4f | %.4f | %d |", arm.name,
          r.median(), r.median() / control, r.least(), r.greatest(), r.slow().size()));
    }
  }
}
