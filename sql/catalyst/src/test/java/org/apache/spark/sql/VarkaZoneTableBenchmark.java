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
import java.time.Instant;
import java.time.ZoneId;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;

import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorShape;
import jdk.incubator.vector.VectorSpecies;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZone;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneIndexMap;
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
 * Where C2 compiles no gather of longs, as on an x86 host of two long lanes, the table's kernel is
 * not timed, since no batch reaches it there; the loops still are, for what they lose. A form that
 * reads the table with no gather would be timed beside them.
 *
 * <p>Each run is measured on the CPU it draws, at that CPU's own width and at two lanes:
 * <pre>
 *   gh workflow run benchmark.yml --repo vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f create-commit=false -f class=VarkaZoneTableBenchmark
 *   gh workflow run benchmark.yml --repo vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f create-commit=false -f class=VarkaZoneTableBenchmark \
 *     -f extra-java-options=-XX:MaxVectorSize=16
 * </pre>
 * On an AVX2 host the same machine code can run up to twice as slowly at a few stack depths ({@code
 * VARKA-715.md}), so a ratio under 1.3 is read from two runs. {@link VarkaZoneIndexBenchmark}
 * sweeps the depths for the one choice that the emitter has an option for.
 */
public class VarkaZoneTableBenchmark extends VarkaBenchmarkBase {

  /** The rows of a batch, Spark's {@code COLUMN_BATCH_SIZE}. */
  private static final int CHUNK = 4096;

  /** The batches of an iteration, all of them the same rows. */
  private static final int BATCHES = 256;

  private static final long MICROS = 1_000_000L;
  private static final String ZONE = "America/Los_Angeles";
  private static final ZoneRules RULES = ZoneId.of(ZONE).getRules();

  private static final VectorSpecies<Long> S = LongVector.SPECIES_PREFERRED;
  private static final VectorSpecies<Integer> INDEX =
      VectorSpecies.of(int.class, VectorShape.forBitSize(S.vectorBitSize() / 2));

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

    private long[] instants() {
      var random = new SplittableRandom(0x686L);
      long[] x = random.longs(CHUNK, from, until).toArray();
      if (changes >= 0) {
        // Both ends, so that every run of the class has the batch of the label.
        x[CHUNK / 3] = from;
        x[CHUNK / 2] = until - 1;
        int spanned = VarkaChronoZone.of(ZONE).changes(from, until - 1);
        require(spanned == changes, label + " spans " + spanned);
      }
      return x;
    }
  }

  /** One way to turn {@code in} into the local times {@code out}, one batch a call. */
  private interface Loop {
    void run(long[] in, long[] out);
  }

  private static void javaTime(long[] in, long[] out) {
    for (int i = 0; i < in.length; i++) {
      Instant second = Instant.ofEpochSecond(Math.floorDiv(in[i], MICROS));
      out[i] = in[i] + RULES.getOffset(second).getTotalSeconds() * MICROS;
    }
  }

  /** The bucket of each instant, clamped to the last. */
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

  private static void threeGathers(long[] in, long[] out, int[] index) {
    for (int i = 0; i < CHUNK; i += S.length()) {
      LongVector x = LongVector.fromArray(S, in, i);
      buckets(x).intoArray(index, 0);
      LongVector before = LongVector.fromArray(S, BEFORE, 0, index, 0);
      LongVector change = LongVector.fromArray(S, CHANGE, 0, index, 0);
      LongVector after = LongVector.fromArray(S, AFTER, 0, index, 0);
      x.add(before.blend(after, x.compare(VectorOperators.GE, change))).intoArray(out, i);
    }
  }

  private static void indicesBeside(long[] in, long[] out, int[] index) {
    for (int i = 0; i < CHUNK; i += S.length()) {
      LongVector x = LongVector.fromArray(S, in, i);
      buckets(x).lanewise(VectorOperators.LSHL, 1).intoArray(index, 0);
      LongVector word = LongVector.fromArray(S, PACKED, 1, index, 0);
      LongVector change = LongVector.fromArray(S, PACKED, 0, index, 0);
      local(x, change, word).intoArray(out, i);
    }
  }

  private static void indicesFirst(long[] in, long[] out, int[] map) {
    for (int i = 0; i < CHUNK; i += S.length()) {
      buckets(LongVector.fromArray(S, in, i)).lanewise(VectorOperators.LSHL, 1).intoArray(map, i);
    }
    for (int i = 0; i < CHUNK; i += S.length()) {
      LongVector x = LongVector.fromArray(S, in, i);
      LongVector word = LongVector.fromArray(S, PACKED, 1, map, i);
      LongVector change = LongVector.fromArray(S, PACKED, 0, map, i);
      local(x, change, word).intoArray(out, i);
    }
  }

  /** One case of a section: what an iteration runs, and its answers after a run. */
  private record Arm(String name, Runnable batch, Runnable check) {}

  private static Arm loop(String name, long[] in, Loop loop) {
    long[] out = new long[CHUNK];
    return new Arm(name, () -> loop.run(in, out), () -> {
      Arrays.fill(out, 0);
      loop.run(in, out);
      checkRows(name, in, out);
    });
  }

  /** Fails the run unless {@code got} is {@code java.time}'s answer to every row. */
  private static void checkRows(String name, long[] in, long[] got) {
    long[] want = new long[CHUNK];
    javaTime(in, want);
    int row = Arrays.mismatch(want, got);
    if (row >= 0) {
      throw requirementFailed(name + " is wrong at the instant " + in[row]);
    }
  }

  /** The emitted kernel of {@code form} over {@code in}, its batch arguments filled once. */
  private Arm kernel(int id, ZoneForm form, long[] in, VarkaGeneratedClassLoader loader,
      Arena arena) {
    claimCaseId(id);
    String className = "org.apache.spark.sql.varka.execution.VarkaZoneTableBench" + id;
    VarkaFusedKernel kernel = defineKernel(loader, className, VarkaLoopEmitter.emit(className,
        List.of(ROOT), 1, 0, null, null, VarkaEmitOptions.DEFAULTS.withZoneForm(form)));
    long[] args = new long[VarkaBatchArgs.count(ROOT, form)];
    if (form == ZoneForm.TABLE) {
      System.arraycopy(PACKED, 0, args, 0, args.length);
    } else {
      VarkaChronoZone.of(ZONE).toLocalArgs(Arrays.stream(in).min().getAsLong(),
          Arrays.stream(in).max().getAsLong(), form.steps(), args, 0);
    }
    MemorySegment data = arena.allocate(CHUNK * 8L, 64);
    MemorySegment.copy(in, 0, data, ValueLayout.JAVA_LONG, 0, CHUNK);
    MemorySegment rows = arena.allocate(CHUNK * 8L, 64);
    long[] src = {data.address()};
    long[] srcValidity = {0L};
    int[] nulls = {0};
    long[] dst = {rows.address()};
    // A word-writing kernel owns the whole last word of its validity.
    long[] dstValidity = {arena.allocate(CHUNK / 8 + 8, 64).address()};
    int[] ints = VarkaZoneIndexMap.fit(kernel, new int[0], CHUNK);
    long scratch = VarkaEmitterTestSupport.scratch(kernel, CHUNK);
    String name = "kernel " + form;
    Runnable batch = () -> {
      int status = kernel.run(
          src, srcValidity, nulls, dst, dstValidity, ints, args, CHUNK, scratch);
      if (status != 0) {
        throw requirementFailed(name + " declined a batch: status " + status);
      }
    };
    return new Arm(name, batch, () -> {
      rows.fill((byte) 0);
      batch.run();
      checkRows(name, in, rows.toArray(ValueLayout.JAVA_LONG));
    });
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    require(CHUNK % S.length() == 0, "a batch is no whole number of vectors");
    boolean noGather = VarkaZoneTable.gatherFallsBack(VarkaHostIsa.host());
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try (Arena arena = Arena.ofConfined()) {
      int id = 0;
      for (Span span : Span.values()) {
        long[] in = span.instants();
        var arms = new ArrayList<Arm>();
        arms.add(loop("java.time a row", in, VarkaZoneTableBenchmark::javaTime));
        switch (span) {
          case DAYS_297 -> arms.add(kernel(id++, ZoneForm.STEPS_2, in, loader, arena));
          case DAYS_1389 -> arms.add(kernel(id++, ZoneForm.STEPS_8, in, loader, arena));
          case TEN_YEARS, WHOLE_TABLE -> {
            int[] index = new int[INDEX.length()];
            int[] map = new int[CHUNK];
            arms.add(loop("three arrays, three gathers", in,
                (x, out) -> threeGathers(x, out, index)));
            arms.add(loop("packed, indices beside the gather", in,
                (x, out) -> indicesBeside(x, out, index)));
            arms.add(loop("packed, indices of the whole batch", in,
                (x, out) -> indicesFirst(x, out, map)));
          }
        }
        Arm table = kernel(id++, ZoneForm.TABLE, in, loader, arena);
        // Checked on every host: the answers are right with no gather too.
        table.check().run();
        if (!noGather) {
          arms.add(table);
        }
        arms.forEach(arm -> arm.check().run());
        section("local time in " + ZONE + ", " + span.label, () -> {
          note(S.length() + " longs a vector (" + S.vectorBitSize() + "-bit), " + CHUNK
              + " rows a batch");
          if (noGather) {
            note("C2 compiles no gather of longs on this host: kernel TABLE is not timed");
          }
          VarkaBenchmark benchmark =
              benchmark(span.label, (long) CHUNK * BATCHES).timed().build();
          for (Arm arm : arms) {
            benchmark.addCase(arm.name(), _ -> {
              for (int batch = 0; batch < BATCHES; batch++) {
                arm.batch().run();
              }
            });
          }
          runCases(benchmark);
        });
      }
      reportCaseIds();
    } finally {
      loader.release();
    }
  }
}
