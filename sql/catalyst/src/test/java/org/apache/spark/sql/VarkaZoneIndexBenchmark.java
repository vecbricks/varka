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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;

import jdk.incubator.vector.LongVector;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAllocationSampler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZone;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneIndex;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneIndexMap;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneTable;

/**
 * Whether a kernel that reads a zone's table should write the indices of its gathers for the whole
 * batch before its loops or beside each gather (VARKA-686, part f): the two values of the emit
 * option {@code zoneIndex}.
 *
 * <p>Each kernel is the local time in {@code America/Los_Angeles} of a dense column in no order,
 * in batches of {@link #CHUNK} rows, so the pass and the loops are all it does: a kernel with more
 * work a row gains or loses less by the choice. The instants span ten years, whose part of the
 * table is about 9 KB, or the whole table's two hundred. A second shape has two outputs, the local
 * times in two zones, which share one index map and spill twice.
 *
 * <p>Before timing, each kernel's rows are compared with {@link VarkaZoneTable#toLocal}. The
 * reading is the median of a sweep of stack depths, as {@link VarkaZoneStepBenchmark} explains, and
 * the last section gives the map's median over the spill's: under 1, the map wins.
 *
 * <p>A host where C2 compiles no gather is refused. A dry run ({@code -Dvarka.bench.dryRun=true})
 * emits, checks and settles every kernel and sweeps four depths. A timed run needs {@link
 * VarkaStackSweepBenchmark#EXCLUDE_FLAG}. For 256 bits, and for 512 bits on a host with AVX-512:
 * <pre>
 *   EXCLUDE="-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaZoneIndexBenchmark -f expected-cpu="AMD EPYC 7763" \
 *     -f extra-java-options="$EXCLUDE"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaZoneIndexBenchmark -f expected-cpu="AMD EPYC 9V45" \
 *     -f extra-java-options="$EXCLUDE"
 * </pre>
 */
public class VarkaZoneIndexBenchmark extends VarkaBenchmarkBase {

  /** The rows of a batch, Spark's {@code COLUMN_BATCH_SIZE}. */
  static final int CHUNK = VarkaHyperbolicPortBenchmark.CHUNK;

  /** The rows of a drive, which the sweep divides a timing by. */
  private static final int ROWS = VarkaHyperbolicPortBenchmark.BUFFER_ROWS;

  private static final int WARM_CALLS = 20_000;
  private static final int ALLOCATION_PASSES = 8;

  private static final String[] ZONES = {"America/Los_Angeles", "Europe/Paris"};

  /** The instants of a column, uniform from {@code from} to before {@code until}. */
  private enum Span {
    TEN_YEARS("ten years", micros("2015-01-01T00:00:00Z"), micros("2025-01-01T00:00:00Z")),
    WHOLE_TABLE("1900 to 2100", VarkaZoneTable.ORIGIN, VarkaZoneTable.LIMIT);

    private final String label;
    private final long from;
    private final long until;

    Span(String label, long from, long until) {
      this.label = label;
      this.from = from;
      this.until = until;
    }

    private static long micros(String instant) {
      return Instant.parse(instant).getEpochSecond() * 1_000_000L;
    }
  }

  /** The local times of one column in the first {@code outputs} zones, over one batch. */
  private static final class Drive implements Runnable {
    private final String label;
    private final VarkaFusedKernel kernel;
    private final long[] tables;
    private final int[] ints;
    private final MemorySegment in;
    private final MemorySegment[] out;
    private final long[] src;
    private final long[] srcValidity = new long[1];
    private final int[] nulls = new int[1];
    private final long[] dst;
    private final long[] dstValidity;
    private final long scratch;

    Drive(String label, int outputs, Span span, VarkaFusedKernel kernel, Arena arena) {
      this.label = label;
      this.kernel = kernel;
      this.tables = new long[outputs * VarkaZoneTable.LONGS];
      this.ints = VarkaZoneIndexMap.fit(kernel, new int[0], CHUNK);
      this.in = arena.allocate(CHUNK * 8L, 64);
      this.src = new long[] {in.address()};
      this.out = new MemorySegment[outputs];
      this.dst = new long[outputs];
      this.dstValidity = new long[outputs];
      this.scratch = VarkaEmitterTestSupport.scratch(kernel, CHUNK);
      for (int o = 0; o < outputs; o++) {
        require(VarkaChronoZone.of(ZONES[o]).toLocalTable(tables, o * VarkaZoneTable.LONGS),
            ZONES[o] + " has no table");
        out[o] = arena.allocate(CHUNK * 8L, 64);
        dst[o] = out[o].address();
        // A word-writing kernel owns the whole last word of its validity.
        dstValidity[o] = arena.allocate(CHUNK / 8 + 8, 64).address();
      }
      var rnd = new SplittableRandom(0x686L);
      for (int i = 0; i < CHUNK; i++) {
        in.set(ValueLayout.JAVA_LONG, i * 8L, rnd.nextLong(span.from, span.until));
      }
    }

    @Override
    public void run() {
      int status = 0;
      for (int row = 0; row < ROWS; row += CHUNK) {
        status |= kernel.run(src, srcValidity, nulls, dst, dstValidity, ints, tables, CHUNK,
            scratch);
      }
      if (status != 0) {
        throw requirementFailed(label + " declined a batch: status " + status);
      }
    }

    /** Fails the run unless every row of every output is what its table says. */
    void check() {
      for (MemorySegment o : out) {
        o.fill((byte) 0);
      }
      run();
      for (int o = 0; o < out.length; o++) {
        for (int i = 0; i < CHUNK; i++) {
          long instant = in.get(ValueLayout.JAVA_LONG, i * 8L);
          long want = VarkaZoneTable.toLocal(tables, o * VarkaZoneTable.LONGS, instant);
          if (out[o].get(ValueLayout.JAVA_LONG, i * 8L) != want) {
            throw requirementFailed(label + " is wrong at the instant " + instant);
          }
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

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    String exclude = VarkaStackSweepBenchmark.EXCLUDE_FLAG;
    require(dryRun() || ManagementFactory.getRuntimeMXBean().getInputArguments().contains(exclude),
        "a timed run needs " + exclude + " on the JVM, or the depths move as the helpers compile");
    require(!VarkaZoneTable.gatherFallsBack(VarkaHostIsa.host()),
        "C2 compiles no gather of longs on this host");
    int lanes = LongVector.SPECIES_PREFERRED.length();
    int depths = dryRun() ? 4 : VarkaStackSweepBenchmark.DEPTHS;
    int passes = dryRun() ? 1 : VarkaStackSweepBenchmark.PASSES;
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try (Arena arena = Arena.ofConfined()) {
      var witness = VarkaTierWitness.get();
      // The spill and the map of a shape and a span side by side.
      var drives = new ArrayList<Drive>();
      for (int outputs = 1; outputs <= ZONES.length; outputs++) {
        var roots = new ArrayList<VarkaVectorIR>();
        for (int zone = 0; zone < outputs; zone++) {
          roots.add(new ToLocal(new ColumnRef(0, LaneType.LONG), zone));
        }
        for (Span span : Span.values()) {
          for (ZoneIndex index : ZoneIndex.values()) {
            int id = drives.size();
            claimCaseId(id);
            String name = "org.apache.spark.sql.varka.execution.VarkaZoneIndexBench" + id;
            var options =
                VarkaEmitOptions.DEFAULTS.withZoneForm(ZoneForm.TABLE).withZoneIndex(index);
            var kernel = defineKernel(loader, name,
                VarkaLoopEmitter.emit(name, roots, 1, 0, null, null, options));
            // Watched before it first runs, so that the witness sees its every compile.
            witness.watch(name);
            drives.add(new Drive((outputs == 1 ? "one zone, " : "two zones, ") + span.label
                + ", " + index, outputs, span, kernel, arena));
          }
        }
      }
      reportCaseIds();
      section("check, settle and warm-up", () -> {
        note(lanes + " longs a vector (" + lanes * 64 + "-bit), " + CHUNK + " rows a batch, "
            + depths + " depths of each helper, " + passes + " passes");
        for (Drive drive : drives) {
          drive.check();
          note(drive.label + ": "
              + VarkaStackSweepBenchmark.settle(drive.kernel.getClass(), drive));
          drive.check();
        }
        VarkaStackSweepBenchmark.warmTimingPath(List.copyOf(drives), dryRun() ? 50 : WARM_CALLS);
        VarkaStackSweepBenchmark.sleepQuietly(dryRun() ? 0 : 2_000);
        for (Drive drive : drives) {
          note(drive.label + ": every row equals the table's, " + drive.allocated()
              + " bytes allocated in " + ROWS + " rows");
        }
      });
      var medians = new ArrayList<Double>();
      section("local time by where the gathers' indices are written", () -> {
        note("| kernel | median ns/row | least | greatest | slow depths |");
        for (Drive drive : drives) {
          double[] timings = VarkaStackSweepBenchmark.sweep(drive, depths, passes);
          VarkaStackSweepBenchmark.checkTier(drive.label, drive.kernel, "the instants");
          var r = VarkaStackSweepBenchmark.read(depths, timings);
          medians.add(r.median());
          note(String.format(Locale.ROOT, "| %s | %.4f | %.4f | %.4f | %d |", drive.label,
              r.median(), r.least(), r.greatest(), r.slow().size()));
        }
      });
      section("the map's median over the spill's", () -> {
        for (int spill = 0; spill < drives.size(); spill += 2) {
          note(String.format(Locale.ROOT, "%s: %.3f",
              drives.get(spill).label.replace(", SPILL", ""),
              medians.get(spill + 1) / medians.get(spill)));
        }
      });
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }
}
