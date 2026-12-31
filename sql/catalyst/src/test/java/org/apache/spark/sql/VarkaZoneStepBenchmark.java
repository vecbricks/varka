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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import jdk.incubator.vector.LongVector;

import org.apache.spark.sql.VarkaStackSweepBenchmark.Reading;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * Which way of writing a step of a time zone kernel is faster (VARKA-682, part b, and VARKA-689):
 * the blend of the offset after a change or the masked add of the difference it makes, the two
 * values of the emit option {@code zoneStep}, or the add of that difference under a sign word, with
 * no mask ({@code zoneStepMask=false}); with two and with eight steps ({@code zoneForm}). The
 * kernel of one offset, which has no step, is timed beside them for scale.
 *
 * <p>Each kernel is {@code (toLocal:0 col:0:long)} over a dense column, in batches of
 * {@link #CHUNK} rows, its batch arguments written here. Every step stands for a change, half a
 * year apart and an hour each way, and the instants are uniform over the range that holds them.
 * No step branches on a value, so a batch with fewer changes takes the same time. The three rules
 * that turn a local time into an instant are timed after it, each as a blend and with no mask; of
 * the kept offsets every other one is the offset after an overlap.
 *
 * <p><b>Before timing</b> each kernel's answers are compared with a Java loop over the same
 * arguments. Then it is swept over the stack depths of {@link VarkaStackSweepBenchmark}, since on
 * an AVX2 host the same machine code can run up to twice as slowly at a few depths
 * ({@code VARKA-715.md}): the reading is the median of the sweep. The last section gives, for each
 * count of steps, the masked add's median over the blend's, and the median with no mask over the
 * lower of those two, which {@code VARKA-689.md} 0.6 reads; a rule's is the median with no mask
 * over the blend's. The bytes a warmed pass allocates are
 * printed too, as a mask that C2 makes no instruction of shows there first.
 *
 * <p>At two lanes on x86 C2 lowers no mask, so there the masked kernels run the Vector API's Java
 * code and allocate: they are slower by far, and the run takes some minutes more.
 *
 * <p>A dry run ({@code -Dvarka.bench.dryRun=true}) emits, checks and settles every kernel and
 * sweeps four depths. A timed run needs {@link VarkaStackSweepBenchmark#EXCLUDE_FLAG}. The arms are
 * compared inside one run, so any CPU serves. At 256 bits, at 128 bits, and on Arm; with no
 * {@code MaxVectorSize} an x86 run is as wide as its CPU, 512 bits on one with AVX-512:
 * <pre>
 *   EXCLUDE="-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaZoneStepBenchmark -f extra-java-options="$EXCLUDE -XX:MaxVectorSize=32"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaZoneStepBenchmark -f extra-java-options="$EXCLUDE -XX:MaxVectorSize=16"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaZoneStepBenchmark -f runner=ubuntu-24.04-arm \
 *     -f extra-java-options="$EXCLUDE"
 * </pre>
 * The files are named for the CPU the run drew and for its {@code MaxVectorSize}.
 */
public class VarkaZoneStepBenchmark extends VarkaBenchmarkBase {

  /** The rows of a batch, Spark's {@code COLUMN_BATCH_SIZE}. */
  static final int CHUNK = VarkaHyperbolicPortBenchmark.CHUNK;

  /** The rows of a drive, which the sweep divides a timing by. */
  private static final int ROWS = VarkaHyperbolicPortBenchmark.BUFFER_ROWS;

  private static final long HOUR = 3600L * 1_000_000L;
  private static final long HALF_YEAR = 182 * 24 * HOUR;
  private static final long FIRST_OFFSET = -5 * HOUR;
  private static final int WARM_CALLS = 20_000;
  private static final int ALLOCATION_PASSES = 8;

  private static final ColumnRef COL = new ColumnRef(0, LaneType.LONG);
  private static final ToLocal TO_LOCAL = new ToLocal(COL, 0);
  private static final List<Zoned> RULES = List.of(new ToInstant(COL, 0, Resolve.EARLIER),
      new ToInstant(COL, 0, Resolve.GAP_END),
      new ToInstantKept(COL, new ColumnRef(1, LaneType.LONG), 0));

  /**
   * One kernel's root and options, under which it is emitted from
   * {@link VarkaEmitOptions#DEFAULTS}.
   */
  private record Form(Zoned root, ZoneForm form, ZoneStep step, boolean mask) {
    Form(ZoneForm form, ZoneStep step, boolean mask) {
      this(TO_LOCAL, form, step, mask);
    }

    String label() {
      String how = form == ZoneForm.ONE ? "ONE" : form + ", " + (mask ? step : "no mask");
      return switch (root) {
        case ToLocal _ -> how;
        case ToInstant n -> n.rule() + ", " + how;
        case ToInstantKept _ -> "KEPT, " + how;
      };
    }

    VarkaEmitOptions options() {
      return VarkaEmitOptions.DEFAULTS.withZoneForm(form).withZoneStep(step)
          .withZoneStepMask(mask);
    }
  }

  private static final List<Form> LOCAL_FORMS = List.of(
      new Form(ZoneForm.ONE, ZoneStep.BLEND, true),
      new Form(ZoneForm.STEPS_2, ZoneStep.BLEND, true),
      new Form(ZoneForm.STEPS_2, ZoneStep.MASKED_ADD, true),
      new Form(ZoneForm.STEPS_2, ZoneStep.BLEND, false),
      new Form(ZoneForm.STEPS_8, ZoneStep.BLEND, true),
      new Form(ZoneForm.STEPS_8, ZoneStep.MASKED_ADD, true),
      new Form(ZoneForm.STEPS_8, ZoneStep.BLEND, false));

  /**
   * {@link #LOCAL_FORMS}, and after them each rule's four: for each count of steps a blend, then
   * no mask.
   */
  private static final List<Form> FORMS = Stream.concat(LOCAL_FORMS.stream(),
      RULES.stream().flatMap(root -> Stream.of(ZoneForm.STEPS_2, ZoneForm.STEPS_8)
          .flatMap(form -> Stream.of(true, false)
              .map(mask -> new Form(root, form, ZoneStep.BLEND, mask))))).toList();

  /**
   * The batch arguments of {@code form}: a first offset, and every step a change, a gap of an hour
   * and an overlap of one in turn. A rule's change has a window, of which it reads the end, then
   * its start where its lanes may have to be there, and the offset after it.
   */
  private static long[] args(Form f) {
    ZoneForm form = f.form();
    long[] args = new long[VarkaBatchArgs.count(f.root(), form)];
    args[0] = FIRST_OFFSET;
    int at = 1;
    for (int i = 0; i < form.steps(); i++) {
      long hi = (i + 1) * HALF_YEAR;
      boolean gap = i % 2 == 0;
      args[at++] = hi;
      switch (f.root()) {
        case ToInstantKept _ -> {
          args[at++] = gap ? hi : hi - HOUR;
          args[at++] = gap ? FIRST_OFFSET + HOUR : FIRST_OFFSET;
        }
        case ToInstant n when n.rule() == Resolve.GAP_END -> args[at++] = gap ? hi - HOUR : hi;
        case ToInstant _, ToLocal _ -> {}
      }
      args[at++] = gap ? HOUR : -HOUR;
    }
    return args;
  }

  /** The value of {@code root} over one row, by its arguments read a step at a time. */
  private static long answer(Zoned root, long[] args, long x, long kept) {
    int width = switch (root) {
      case ToLocal _ -> 2;
      case ToInstant n -> n.rule() == Resolve.GAP_END ? 3 : 2;
      case ToInstantKept _ -> 4;
    };
    long offset = args[0];
    for (int at = 1; at < args.length; at += width) {
      long hi = args[at];
      long delta = args[at + width - 1];
      boolean before = x < hi && width > 2 && x >= args[at + 1];
      if (before && root instanceof ToInstant) {
        return hi - offset - delta;
      }
      if (x >= hi || before && kept == args[at + 2]) {
        offset += delta;
      }
    }
    return root instanceof ToLocal ? x + offset : x - offset;
  }

  /** A kernel over one batch, driven as often as makes {@link #ROWS} rows. */
  private static final class Drive implements Runnable {
    private final String label;
    private final Zoned root;
    private final VarkaFusedKernel kernel;
    private final long[] args;
    private final MemorySegment in;
    private final MemorySegment kept;
    private final MemorySegment out;
    private final long[] src;
    private final long[] srcValidity;
    private final int[] nulls;
    private final long[] dst;
    private final long[] dstValidity;
    private final int[] noInts = new int[0];
    private final long scratch;

    Drive(Form form, VarkaFusedKernel kernel, Arena arena) {
      this.label = form.label();
      this.root = form.root();
      this.kernel = kernel;
      this.args = args(form);
      this.in = arena.allocate(CHUNK * 8L, 64);
      this.kept = arena.allocate(CHUNK * 8L, 64);
      this.out = arena.allocate(CHUNK * 8L, 64);
      this.src = root instanceof ToInstantKept
          ? new long[] {in.address(), kept.address()} : new long[] {in.address()};
      this.srcValidity = new long[src.length];
      this.nulls = new int[src.length];
      this.dst = new long[] {out.address()};
      // A word-writing kernel owns the whole last word of its validity.
      this.dstValidity = new long[] {arena.allocate(CHUNK / 8 + 8, 64).address()};
      this.scratch = VarkaEmitterTestSupport.scratch(kernel, CHUNK);
      var rnd = new SplittableRandom(0x682L);
      long end = (form.form().steps() + 1) * HALF_YEAR;
      for (int i = 0; i < CHUNK; i++) {
        in.set(ValueLayout.JAVA_LONG, i * 8L, rnd.nextLong(end));
        kept.set(ValueLayout.JAVA_LONG, i * 8L, i % 2 == 0 ? FIRST_OFFSET : FIRST_OFFSET + HOUR);
      }
    }

    @Override
    public void run() {
      int status = 0;
      for (int row = 0; row < ROWS; row += CHUNK) {
        status |= kernel.run(src, srcValidity, nulls, dst, dstValidity, noInts, args, CHUNK,
            scratch);
      }
      if (status != 0) {
        throw requirementFailed(label + " declined a batch: status " + status);
      }
    }

    /** Fails the run unless every row is {@link #answer}'s. */
    void check() {
      out.fill((byte) 0);
      run();
      for (int i = 0; i < CHUNK; i++) {
        long x = in.get(ValueLayout.JAVA_LONG, i * 8L);
        long want = answer(root, args, x, kept.get(ValueLayout.JAVA_LONG, i * 8L));
        long got = out.get(ValueLayout.JAVA_LONG, i * 8L);
        if (got != want) {
          throw requirementFailed(label + ", value " + x + ": " + got + ", not " + want);
        }
      }
    }

    /** The fewest bytes one drive allocates on this thread. */
    long allocated() {
      var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
      long least = Long.MAX_VALUE;
      for (int pass = 0; pass < ALLOCATION_PASSES; pass++) {
        long before = threads.getCurrentThreadAllocatedBytes();
        run();
        least = Math.min(least, threads.getCurrentThreadAllocatedBytes() - before);
      }
      return least;
    }
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    String exclude = VarkaStackSweepBenchmark.EXCLUDE_FLAG;
    require(dryRun() || ManagementFactory.getRuntimeMXBean().getInputArguments().contains(exclude),
        "a timed run needs " + exclude + " on the JVM, or the depths move as the helpers compile");
    int lanes = LongVector.SPECIES_PREFERRED.length();
    require(lanes >= 2, "a vector of one long has no lanes to choose between");
    int depths = dryRun() ? 4 : VarkaStackSweepBenchmark.DEPTHS;
    int passes = dryRun() ? 1 : VarkaStackSweepBenchmark.PASSES;
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try (Arena arena = Arena.ofConfined()) {
      var witness = VarkaTierWitness.get();
      var drives = new ArrayList<Drive>();
      for (int id = 0; id < FORMS.size(); id++) {
        claimCaseId(id);
        String name = "org.apache.spark.sql.varka.execution.VarkaZoneStepBench" + id;
        Zoned root = FORMS.get(id).root();
        var kernel = defineKernel(loader, name, VarkaLoopEmitter.emit(name, List.of(root),
            root instanceof ToInstantKept ? 2 : 1, 0, null, null, FORMS.get(id).options()));
        // Watched before it first runs, so that the witness sees its every compile.
        witness.watch(name);
        drives.add(new Drive(FORMS.get(id), kernel, arena));
      }
      reportCaseIds();
      section("check, settle and warm-up", () -> {
        note(lanes + " longs a vector (" + lanes * 64 + "-bit), " + CHUNK + " rows a batch, "
            + depths + " depths of each helper, " + passes + " passes");
        for (Drive drive : drives) {
          drive.check();
          note(drive.label + ": " + VarkaStackSweepBenchmark.settle(drive.kernel.getClass(),
              drive));
          drive.check();
        }
        VarkaStackSweepBenchmark.warmTimingPath(List.copyOf(drives), dryRun() ? 50 : WARM_CALLS);
        VarkaStackSweepBenchmark.sleepQuietly(dryRun() ? 0 : 2_000);
        for (Drive drive : drives) {
          note(drive.label + ": every row equals the Java loop's, " + drive.allocated()
              + " bytes allocated in " + ROWS + " rows");
        }
      });
      var medians = new ArrayList<Double>();
      section("each conversion by the form of a step", () -> {
        note("| kernel | median ns/row | least | greatest | slow depths |");
        for (Drive drive : drives) {
          double[] timings = VarkaStackSweepBenchmark.sweep(drive, depths, passes);
          VarkaStackSweepBenchmark.checkTier(drive.label, drive.kernel, "the instants");
          Reading r = VarkaStackSweepBenchmark.read(depths, timings);
          medians.add(r.median());
          String slow = r.slow().stream()
              .map(s -> String.format(Locale.ROOT, " %s %.2f", s.index(), s.ratio()))
              .collect(Collectors.joining(","));
          note(String.format(Locale.ROOT, "| %s | %.4f | %.4f | %.4f | %d%s |", drive.label,
              r.median(), r.least(), r.greatest(), r.slow().size(), slow));
        }
      });
      section("a step's median over another's", () -> {
        note("| steps | masked add over blend | no mask over the lower of the two |");
        for (int blend : new int[] {1, 4}) {
          double masked = Math.min(medians.get(blend), medians.get(blend + 1));
          note(String.format(Locale.ROOT, "| %s | %.3f | %.3f |", FORMS.get(blend).form(),
              medians.get(blend + 1) / medians.get(blend), medians.get(blend + 2) / masked));
        }
        note("| rule and steps | no mask over blend |");
        for (int blend = LOCAL_FORMS.size(); blend < FORMS.size(); blend += 2) {
          note(String.format(Locale.ROOT, "| %s | %.3f |", FORMS.get(blend + 1).label(),
              medians.get(blend + 1) / medians.get(blend)));
        }
      });
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }
}
