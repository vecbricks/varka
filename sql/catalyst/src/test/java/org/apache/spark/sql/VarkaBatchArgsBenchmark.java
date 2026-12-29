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
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneRules;
import java.time.zone.ZoneRulesProvider;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import jdk.incubator.vector.LongVector;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.LongRangeOps;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAllocationSampler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZone;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneChanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaJavaTimeZoneData;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneData;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * What a time zone costs a batch (VARKA-682): the fill, which finds the least and the greatest
 * instant and writes the offsets between them for the kernel to read, and the kernel, which adds
 * them. A kernel is {@code (toLocal:0 col:0:long)} in one form of the emit option
 * {@code zoneForm}: one offset for the whole batch, or up to two or eight changes of it.
 *
 * <p>A batch is {@link #ROWS} instants in no order. The two shapes in {@code Europe/Podgorica}
 * are the plan's. The three in {@code America/New_York} hold the instants of {@code vechrono}'s
 * {@code ToLocalBenchmark}, of the same generator and seed, so its rows {@code javaTimeOffset},
 * {@code stepsPreferred} and {@code stepsOf8Preferred} are this file's {@code java.time}, the
 * kernel of the fewest steps and the one of eight, over arrays and in seconds.
 *
 * <p>The fill is made of the calls that a query's runner makes, without the few reads of an Arrow
 * vector's addresses. It is timed with the production zone data and with the {@code java.time}
 * reference of the tests. A row "one row in ten null" reads the validity of the batch.
 *
 * <p><b>Before timing</b> every kernel's every row is compared with {@code java.time}, in a dry
 * run too. The bytes a call allocates are noted after each shape, since a mask that C2 makes no
 * instruction of, as at two long lanes on x86, is an object there and most of the time.
 *
 * <p>Each kernel is read at one stack depth. On an AVX2 host the same machine code can run up to
 * twice as slowly at a few depths ({@code VARKA-715.md}), so a ratio of two kernels is checked
 * against {@link VarkaZoneStepBenchmark}, which reads the median over many.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -R vecbricks/varka -f jdk=25 \
 *     -f class=VarkaBatchArgsBenchmark -f expected-cpu="AMD EPYC 7763"
 *   (and again with -f extra-java-options="-XX:MaxVectorSize=16" for the 128-bit companion)
 * </pre>
 */
public class VarkaBatchArgsBenchmark extends VarkaBenchmarkBase {

  /** The rows of a batch, Spark's {@code COLUMN_BATCH_SIZE}. */
  static final int ROWS = 4096;

  /** The batches of an iteration. */
  private static final int CALLS = 2000;

  private static final long MICROS = VarkaChronoZoneChanges.MICROS;

  private static final ToLocal ROOT = new ToLocal(new ColumnRef(0, LaneType.LONG), 0);

  private static final List<ZoneForm> FORMS =
      List.of(ZoneForm.ONE, ZoneForm.STEPS_2, ZoneForm.STEPS_8);

  /** Instants of {@code zone} from the first day up to the last, which span {@code changes}. */
  private record Shape(String title, String zone, LocalDate from, LocalDate until, int changes) {}

  private static final List<Shape> SHAPES = List.of(
      new Shape("a month", "Europe/Podgorica",
          LocalDate.of(2025, 7, 1), LocalDate.of(2025, 8, 1), 0),
      new Shape("half a year", "Europe/Podgorica",
          LocalDate.of(2025, 1, 1), LocalDate.of(2025, 7, 1), 1),
      new Shape("a week", "America/New_York",
          LocalDate.of(2025, 7, 7), LocalDate.of(2025, 7, 14), 0),
      new Shape("a year", "America/New_York",
          LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1), 2),
      new Shape("four years", "America/New_York",
          LocalDate.of(2022, 1, 1), LocalDate.of(2026, 1, 1), 8));

  private final Map<ZoneForm, VarkaFusedKernel> kernels = new EnumMap<>(ZoneForm.class);

  /** One batch of a shape, with what a kernel is given for it. */
  private final class Batch {
    private final Shape shape;
    private final ZoneRules rules;
    private final VarkaZoneData zone;
    private final VarkaZoneData reference;
    private final MemorySegment in;
    private final MemorySegment out;
    private final MemorySegment outValidity;
    private final long validity;
    private final long[] src;
    private final long[] dst;
    private final long[] dstValidity;
    private final long[] noNulls = new long[1];
    private final long[] someNulls;
    private final int[] nullCount = new int[1];
    private final int[] noInts = new int[0];
    private final long[] range = new long[2];
    private final Map<ZoneForm, long[]> args = new EnumMap<>(ZoneForm.class);
    private final long scratch;
    private final int nulls;

    Batch(Shape shape, Arena arena) {
      this.shape = shape;
      this.rules = ZoneId.of(shape.zone()).getRules();
      this.zone = VarkaChronoZone.of(shape.zone());
      this.reference = new VarkaJavaTimeZoneData(shape.zone());
      this.in = arena.allocate(ROWS * 8L, 64);
      this.out = arena.allocate(ROWS * 8L, 64);
      // A word-writing kernel owns the whole last word of its validity.
      this.outValidity = arena.allocate(ROWS / 8 + 8, 64);
      MemorySegment live = arena.allocate(ROWS / 8 + 8, 64);
      long[] seconds = new SplittableRandom(679)
          .longs(ROWS, second(shape.from()), second(shape.until())).toArray();
      int nullRows = 0;
      for (int i = 0; i < ROWS; i++) {
        in.set(ValueLayout.JAVA_LONG, i * 8L, seconds[i] * MICROS);
        if (isNull(i)) {
          nullRows++;
        } else {
          byte old = live.get(ValueLayout.JAVA_BYTE, i / 8);
          live.set(ValueLayout.JAVA_BYTE, i / 8, (byte) (old | 1 << i % 8));
        }
      }
      this.nulls = nullRows;
      this.validity = live.address();
      this.src = new long[] {in.address()};
      this.someNulls = new long[] {validity};
      this.dst = new long[] {out.address()};
      this.dstValidity = new long[] {outValidity.address()};
      this.scratch = VarkaEmitterTestSupport.scratch(kernels.get(ZoneForm.ONE), ROWS);
      for (ZoneForm form : FORMS) {
        args.put(form, new long[VarkaBatchArgs.count(ROOT, form)]);
      }
      LongRangeOps.leastAndGreatest(src[0], 0L, 0, ROWS, range);
      int found = zone.changes(range[0], range[1]);
      require(found == shape.changes(), shape + " spans " + found + " changes");
    }

    /** The least and the greatest live instant of the batch. */
    void range(boolean withNulls) {
      if (!LongRangeOps.leastAndGreatest(
          src[0], withNulls ? validity : 0L, withNulls ? nulls : 0, ROWS, range)) {
        throw requirementFailed("a batch with no live row");
      }
    }

    /** Writes the arguments of {@code form} from the batch's range and {@code data}. */
    void fill(VarkaZoneData data, ZoneForm form, boolean withNulls) {
      range(withNulls);
      if (data.changes(range[0], range[1]) > form.steps()) {
        throw requirementFailed(form + " has too few steps for " + shape);
      }
      data.toLocalArgs(range[0], range[1], form.steps(), args.get(form), 0);
    }

    void run(ZoneForm form, boolean withNulls) {
      nullCount[0] = withNulls ? nulls : 0;
      int status = kernels.get(form).run(src, withNulls ? someNulls : noNulls, nullCount, dst,
          dstValidity, noInts, args.get(form), ROWS, scratch);
      if (status != 0) {
        throw requirementFailed(form + " declined a batch: status " + status);
      }
    }

    /** {@code java.time}'s local time of row {@code i}. */
    long local(int i) {
      long instant = in.get(ValueLayout.JAVA_LONG, i * 8L);
      var at = Instant.ofEpochSecond(
          Math.floorDiv(instant, MICROS), Math.floorMod(instant, MICROS) * 1000);
      return instant + rules.getOffset(at).getTotalSeconds() * MICROS;
    }

    void javaTime() {
      for (int i = 0; i < ROWS; i++) {
        out.set(ValueLayout.JAVA_LONG, i * 8L, local(i));
      }
    }

    /** Fails the run unless {@code form} gives every row as {@code java.time} does. */
    void check(VarkaZoneData data, ZoneForm form, boolean withNulls) {
      out.fill((byte) 0);
      outValidity.fill((byte) 0);
      fill(data, form, withNulls);
      run(form, withNulls);
      for (int i = 0; i < ROWS; i++) {
        boolean live = (outValidity.get(ValueLayout.JAVA_BYTE, i / 8) >> i % 8 & 1) != 0;
        require(live == !(withNulls && isNull(i)), form + ", the validity of row " + i);
        long got = out.get(ValueLayout.JAVA_LONG, i * 8L);
        require(!live || got == local(i), form + " over " + shape + ", row " + i + ": " + got);
      }
    }
  }

  private static boolean isNull(int row) {
    return row % 10 == 0;
  }

  private static long second(LocalDate day) {
    return day.atStartOfDay().toEpochSecond(ZoneOffset.UTC);
  }

  private static void repeat(Runnable body) {
    for (int k = 0; k < CALLS; k++) {
      body.run();
    }
  }

  /** What one call allocates, the least of eight readings. */
  private static long bytesPerCall(Runnable body) {
    long least = Long.MAX_VALUE;
    for (int i = 0; i < 8; i++) {
      long before = VarkaAllocationSampler.allocatedBytes();
      repeat(body);
      least = Math.min(least, (VarkaAllocationSampler.allocatedBytes() - before) / CALLS);
    }
    return least;
  }

  /** Times {@code calls}, each over a whole batch, then notes what they allocate. */
  private void table(String title, Map<String, Runnable> calls) {
    VarkaBenchmark table = benchmark(title, (long) ROWS * CALLS).timed().build();
    calls.forEach((name, body) -> table.addCase(name, iteration -> repeat(body)));
    runCases(table);
    if (!dryRun() && VarkaAllocationSampler.supported()) {
      calls.forEach((name, body) -> note("bytes a batch: " + name + " " + bytesPerCall(body)));
    }
  }

  private void time(Batch batch) {
    int changes = batch.shape.changes();
    List<ZoneForm> covering = FORMS.stream().filter(f -> f.steps() >= changes).toList();
    ZoneForm least = covering.getFirst();
    var fills = new LinkedHashMap<String, Runnable>();
    fills.put("the java.time reference", () -> batch.fill(batch.reference, least, false));
    fills.put("the zone data", () -> batch.fill(batch.zone, least, false));
    fills.put("the zone data, one row in ten null", () -> batch.fill(batch.zone, least, true));
    fills.put("the range of the batch alone", () -> batch.range(false));
    table(batch.shape.title() + ": the fill for " + least, fills);
    var kernelCalls = new LinkedHashMap<String, Runnable>();
    kernelCalls.put("java.time per row", batch::javaTime);
    for (ZoneForm form : covering) {
      batch.fill(batch.zone, form, false);
      kernelCalls.put("kernel " + form, () -> batch.run(form, false));
    }
    kernelCalls.put("kernel " + least + ", one row in ten null", () -> batch.run(least, true));
    kernelCalls.put("the fill and kernel " + least, () -> {
      batch.fill(batch.zone, least, false);
      batch.run(least, false);
    });
    table(batch.shape.title() + ": the local time", kernelCalls);
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try (Arena arena = Arena.ofConfined()) {
      for (ZoneForm form : FORMS) {
        int id = kernels.size();
        claimCaseId(id);
        String name = "org.apache.spark.sql.varka.execution.VarkaBatchArgsBench" + id;
        kernels.put(form, defineKernel(loader, name, VarkaLoopEmitter.emit(name, List.of(ROOT), 1,
            0, null, null, VarkaEmitOptions.DEFAULTS.withZoneForm(form))));
      }
      reportCaseIds();
      var batches = SHAPES.stream().map(shape -> new Batch(shape, arena)).toList();
      int checked = 0;
      for (Batch batch : batches) {
        for (ZoneForm form : FORMS) {
          for (VarkaZoneData data : List.of(batch.zone, batch.reference)) {
            if (form.steps() >= batch.shape.changes()) {
              batch.check(data, form, false);
              batch.check(data, form, true);
              checked += 2;
            }
          }
        }
      }
      note(LongVector.SPECIES_PREFERRED.length() + " longs a vector, " + ROWS
          + " rows a batch, tzdata "
          + ZoneRulesProvider.getVersions("America/New_York").lastEntry().getKey());
      note("checked: " + checked + " batches, every row equals java.time's");
      for (Batch batch : batches) {
        Shape s = batch.shape;
        section(s.title() + " in " + s.zone() + ", changes of the offset: " + s.changes(),
            () -> time(batch));
      }
    } finally {
      loader.release();
    }
  }
}
