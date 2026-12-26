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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import jdk.incubator.vector.DoubleVector;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.TableLookupForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.Settle;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.TierState;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.WordConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.TableLookup;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * What a {@code TableLookup} costs in each of its two lowerings (VARKA-772): the Vector API's
 * gather, {@code DoubleVector.fromArray} with an index map after the index vector is spilled to an
 * {@code int[]}, and one scalar load a lane, set into a zero vector. It is the measurement behind
 * {@code VarkaTableLookup.gatherPays} (VARKA-772 section 9), and it times both forms at the host's
 * preferred width so that the rule reads a result, not a guess.
 *
 * <p>A kernel does {@code n} lookups a lane, for {@code n} of 2, 3, 4 and 20, one section a
 * count. Lookup {@code j} reads its own table, of 64, 128, 256 or 32 entries in turn (a few dozen
 * to a few hundred, the size of the Intel libm's tables; 32 each at 20 lookups, since the class
 * initialiser holds about 1000 entries), at the index in bit field {@code (j * 13) mod 57} of the
 * row's {@code long}, masked to the table. The answer is the sum of the {@code n} entries added
 * pairwise, so every lookup is live and none is hoisted. The kernel is the same IR in both forms:
 * only the emit option {@code tableLookup} differs, forced to {@code GATHER} or {@code LANES},
 * with the lane count baked to the host's preferred one, which the per-lane form needs. A scalar
 * Java loop over the same tables is the third arm, for scale. The 32-entry tables of the 20-lookup
 * kernel sit in L1, where a real {@code tan}'s larger tables may not: that section reads the
 * gather's cost at many lookups, not a cache miss.
 *
 * <p>The inputs are two classes of one {@link #BUFFER_ROWS}-row buffer, 128 KB, re-driven
 * {@link #numRows} rows an iteration: {@code uniform}, every row a seeded random word, so the
 * indices spread over the tables; and {@code clustered}, where each run of {@link #RUN} rows
 * shares one word, so the lanes of a vector read the same entries and a table read stays on one
 * cache line.
 *
 * <p><b>Before timing, once both kernels have settled</b>, each form's answer is compared bit for
 * bit with the Java table read ({@link Shape#expected}) over every row of every class; any
 * difference, or a kernel that declines a batch, fails the run. A form that compiled to the
 * other's lowering fails at setup: the gather's class must call {@code fromArray} and the
 * per-lane form's must not. Notes then record the bytes each arm allocated in a warmed pass and
 * each kernel's tier state as {@link VarkaTierWitness} read it after the settle.
 *
 * <p>The width is the JVM's: {@code -XX:MaxVectorSize=16}, {@code 32} or {@code 64} gives 128, 256
 * or 512 bits, and the note of every section says which ran. The EPYC 7763 runner has AVX2 only,
 * so it gives 128 and 256 bits; a 512-bit file needs an AVX-512 host.
 *
 * <p>A dry run ({@code -Dvarka.bench.dryRun=true}) builds every kernel, settles it, runs the bit
 * check and times nothing:
 * <pre>
 *   build/sbt "project catalyst" \
 *     'set Test/javaOptions += "-Dvarka.bench.dryRun=true"' \
 *     "Test/runMain org.apache.spark.sql.VarkaTableLookupBenchmark"
 * </pre>
 *
 * <p>To time it, one dispatch a width (the second is the 128-bit file):
 * <pre>
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaTableLookupBenchmark -f expected-cpu="AMD EPYC 7763"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaTableLookupBenchmark -f expected-cpu="AMD EPYC 7763" \
 *     -f extra-java-options="-XX:MaxVectorSize=16"
 * </pre>
 */
public class VarkaTableLookupBenchmark extends VarkaBenchmarkBase {

  /** The lookups a lane of each section's kernel. */
  static final int[] LOOKUP_COUNTS = {2, 3, 4, 20};

  /** The entries of lookup {@code j}'s table: {@code TABLE_SIZES[j % 4]}, powers of two. */
  static final int[] TABLE_SIZES = {64, 128, 256, 32};

  /** The entries of each table in the kernel of 20 lookups. */
  static final int WIDE_TABLE = 32;

  /** The rows a kernel call takes, Spark's {@code COLUMN_BATCH_SIZE}. */
  static final int CHUNK = 4096;

  /** The buffer every arm re-drives: four chunks of 8-byte rows. */
  static final int BUFFER_ROWS = 4 * CHUNK;

  /** The rows that share one word in the clustered class. */
  static final int RUN = 32;

  /** The rows of a timed iteration; read at run time, never folded into a timed loop. */
  private static int numRows = 1 << 22;

  private static final int MIN_WARM_DRIVES = 8;
  private static final double STEADY_FRACTION = 0.3;
  private static final long WARM_WAIT_MILLIS = 30_000;
  private static final int ALLOCATION_PASSES = 8;

  private static final ColumnRef BITS = new ColumnRef(0, LaneType.LONG);

  /**
   * A kernel's lookups: the IR over one {@code long} column, and the tables and shifts that
   * make it, so that {@link #expected} reads the same entries in Java.
   */
  record Shape(int lookups, VarkaVectorIR root, double[][] tables, int[] shifts) {

    /** The kernel's answer for the row {@code word}: the lookups summed pairwise, as the IR. */
    double expected(long word) {
      return expected(word, new double[lookups]);
    }

    /** As {@link #expected(long)}, over {@code level}, {@code lookups} doubles of scratch. */
    double expected(long word, double[] level) {
      for (int j = 0; j < lookups; j++) {
        double[] t = tables[j];
        level[j] = t[(int) ((word >>> shifts[j]) & (t.length - 1))];
      }
      for (int n = lookups; n > 1; n = (n + 1) / 2) {
        for (int i = 0; i < n / 2; i++) {
          level[i] = level[2 * i] + level[2 * i + 1];
        }
        if (n % 2 == 1) {
          level[n / 2] = level[n - 1];
        }
      }
      return level[0];
    }

    /** What a section's note says about the tables. */
    String describe() {
      var sizes = new ArrayList<Integer>();
      for (double[] t : tables) {
        sizes.add(t.length);
      }
      return lookups + " lookups a lane, tables of " + sizes + " entries";
    }

    /** The section's title: the lookups a lane and the largest table; sizes are in the note. */
    String title() {
      int max = 0;
      for (double[] t : tables) {
        max = Math.max(max, t.length);
      }
      return lookups + " lookups a lane, tables up to " + max + " entries";
    }
  }

  /**
   * The entries of lookup {@code j}'s table in a kernel of {@code lookups}: {@link #TABLE_SIZES}
   * in turn, or {@link #WIDE_TABLE} each in the kernel of many lookups, whose class initialiser
   * has to fit the 8000-byte budget HotSpot compiles a method under (about seven bytes an entry,
   * so about 1000 entries a class, which 20 tables of 128 or more would pass).
   */
  static int tableSize(int lookups, int j) {
    return lookups > TABLE_SIZES.length ? WIDE_TABLE : TABLE_SIZES[j % TABLE_SIZES.length];
  }

  /** The kernel of {@code lookups} lookups; tables are seeded, so equal on every run. */
  static Shape shape(int lookups) {
    var rnd = new SplittableRandom(0x772L);
    double[][] tables = new double[lookups][];
    int[] shifts = new int[lookups];
    var level = new ArrayList<VarkaVectorIR>();
    for (int j = 0; j < lookups; j++) {
      double[] t = new double[tableSize(lookups, j)];
      for (int i = 0; i < t.length; i++) {
        t[i] = rnd.nextDouble(-1.0, 1.0);
      }
      t[1] = -0.0;
      tables[j] = t;
      shifts[j] = j * 13 % 57;
      VarkaVectorIR field = shifts[j] == 0 ? BITS
          : new BitOp(BitOpKind.USHR, BITS, new WordConst(shifts[j]));
      var index = new NarrowLane(new BitOp(BitOpKind.AND, field, new WordConst(t.length - 1)));
      level.add(TableLookup.of(index, t));
    }
    // A pairwise tree, not a chain: 20 chained lookups are deeper than the chain-depth limit.
    while (level.size() > 1) {
      var next = new ArrayList<VarkaVectorIR>();
      for (int i = 0; i + 1 < level.size(); i += 2) {
        next.add(new IntArith(IntOp.ADD, Overflow.WRAP, level.get(i), level.get(i + 1)));
      }
      if (level.size() % 2 == 1) {
        next.add(level.get(level.size() - 1));
      }
      level = next;
    }
    return new Shape(lookups, level.get(0), tables, shifts);
  }

  /** The emit options of one form at {@code lanes} 64-bit lanes, over {@code base}. */
  static VarkaEmitOptions options(VarkaEmitOptions base, TableLookupForm form, int lanes) {
    return base.withTableLookup(form).withLanesOverride(lanes);
  }

  /** A class of input rows: its label and one {@code long} word a row. */
  record Inputs(String label, long[] words) {}

  /** The two classes, seeded: uniform words, and words shared by runs of {@link #RUN} rows. */
  static List<Inputs> inputs(int rows) {
    var rnd = new SplittableRandom(0x7720L);
    long[] uniform = new long[rows];
    long[] clustered = new long[rows];
    long word = 0;
    for (int i = 0; i < rows; i++) {
      uniform[i] = rnd.nextLong();
      if (i % RUN == 0) {
        word = rnd.nextLong();
      }
      clustered[i] = word;
    }
    return List.of(new Inputs("uniform seeded indices", uniform),
        new Inputs("clustered, runs of " + RUN + " rows share one word", clustered));
  }

  /** Emits and loads {@code shape}'s kernel under {@code options}, as {@code name}. */
  static byte[] emit(String name, Shape shape, VarkaEmitOptions options) {
    return VarkaLoopEmitter.emit(name, List.of(shape.root()), 1, 0, null, null, options);
  }

  /** A kernel over {@code rows} rows of {@code in} in chunks of {@link #CHUNK}. */
  static final class Drive {
    private final VarkaFusedKernel kernel;
    private final MemorySegment in;
    private final MemorySegment out;
    private final MemorySegment validity;
    private final int rows;
    private final long scratch;
    private final long[] src = new long[1];
    private final long[] srcValidity = new long[1];
    private final int[] nulls = new int[1];
    private final long[] dst = new long[1];
    private final long[] dstValidity = new long[1];
    private final int[] noIntLits = new int[0];
    private final long[] noLongLits = new long[0];

    Drive(VarkaFusedKernel kernel, MemorySegment in, MemorySegment out, MemorySegment validity,
        int rows) {
      this.kernel = kernel;
      this.in = in;
      this.out = out;
      this.validity = validity;
      this.rows = rows;
      this.scratch = VarkaEmitterTestSupport.scratch(kernel, CHUNK);
    }

    /** The status of every call, ORed; 0 when no batch was declined. */
    int drive() {
      int status = 0;
      for (int off = 0; off < rows; off += CHUNK) {
        src[0] = in.address() + off * 8L;
        dst[0] = out.address() + off * 8L;
        dstValidity[0] = validity.address() + off / 8;
        status |= kernel.run(src, srcValidity, nulls, dst, dstValidity, noIntLits, noLongLits,
            Math.min(CHUNK, rows - off), scratch);
      }
      return status;
    }

    void driveChecked() {
      int status = drive();
      if (status != 0) {
        throw requirementFailed("the kernel declined a batch: status " + status);
      }
    }
  }

  /** The rows of {@code words} that differ from the Java table read, bit for bit. */
  static int differing(Shape shape, long[] words, MemorySegment out) {
    int differ = 0;
    for (int i = 0; i < words.length; i++) {
      long want = Double.doubleToRawLongBits(shape.expected(words[i]));
      differ += out.get(ValueLayout.JAVA_LONG, i * 8L) == want ? 0 : 1;
    }
    return differ;
  }

  /** One form of one shape, loaded, with the buffers it runs over. */
  private record Arm(String form, Drive drive, byte[] bytes) {}

  private int nextId = 0;

  private Arm arm(VarkaGeneratedClassLoader loader, Shape shape, TableLookupForm form, int lanes,
      Buffers b) {
    int id = nextId++;
    claimCaseId(id);
    String name = "org.apache.spark.sql.varka.execution.VarkaTableLookupBench" + id;
    byte[] bytes = emit(name, shape, options(VarkaEmitOptions.DEFAULTS, form, lanes));
    // The option is a request; the class must show the form that was asked for.
    boolean gathers = new String(bytes, StandardCharsets.ISO_8859_1).contains("fromArray");
    require(gathers == (form == TableLookupForm.GATHER), shape.describe() + ": the " + form
        + " kernel " + (gathers ? "gathers" : "does not gather"));
    var kernel = defineKernel(loader, name, bytes);
    return new Arm(form.name(), new Drive(kernel, b.in(), b.out(), b.validity(), BUFFER_ROWS),
        bytes);
  }

  private record Buffers(MemorySegment in, MemorySegment out, MemorySegment validity) {
    static Buffers of(Arena arena) {
      // A word-writing kernel owns the whole last word of its validity.
      return new Buffers(arena.allocate(BUFFER_ROWS * 8L, 64),
          arena.allocate(BUFFER_ROWS * 8L, 64), arena.allocate(BUFFER_ROWS / 8 + 8, 64));
    }

    void fill(Inputs in) {
      for (int i = 0; i < BUFFER_ROWS; i++) {
        this.in.set(ValueLayout.JAVA_LONG, i * 8L, in.words()[i]);
      }
    }
  }

  /** The scalar arm: the Java table read over the buffer, the sum the kernel computes. */
  private static void scalar(Shape shape, double[] scratch, Buffers b) {
    for (int i = 0; i < BUFFER_ROWS; i++) {
      b.out().set(ValueLayout.JAVA_DOUBLE, i * 8L,
          shape.expected(b.in().get(ValueLayout.JAVA_LONG, i * 8L), scratch));
    }
  }

  private record SettleResult(boolean settled, String text) {}

  /** Drives the kernel until the tier witness reads every dense loop as C2 code. */
  private static SettleResult settle(Drive drive, int passes) {
    Class<?> kernelClass = drive.kernel.getClass();
    var s = new Settle(kernelClass, VarkaEmitterTestSupport.loopLevels(kernelClass).keySet(),
        Map.of(), () -> {
          for (int p = 0; p < passes; p++) {
            drive.driveChecked();
          }
        },
        new Settle.Bounds(MIN_WARM_DRIVES, STEADY_FRACTION, WARM_WAIT_MILLIS), true);
    TierState t = Settle.drive(s);
    return new SettleResult(t.settled(), (t.settled() ? "settled" : "not settled" + t.why())
        + " after " + t.drives() + " drives, loops C2 " + t.loopsC2() + ", kernel code "
        + t.kernelLevels());
  }

  /** The fewest bytes the current thread allocates in one run of {@code body}. */
  private static long allocated(Runnable body) {
    var mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long least = Long.MAX_VALUE;
    // The least of several passes: a pass that runs while C2 swaps in new code can allocate once,
    // on the thread, where the steady loop allocates nothing.
    for (int pass = 0; pass < ALLOCATION_PASSES; pass++) {
      long before = mx.getCurrentThreadAllocatedBytes();
      body.run();
      least = Math.min(least, mx.getCurrentThreadAllocatedBytes() - before);
    }
    return least;
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    int lanes = DoubleVector.SPECIES_PREFERRED.length();
    require(lanes >= 2, "the host's preferred double vector has " + lanes + " lane");
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try (Arena arena = Arena.ofConfined()) {
      var witness = VarkaTierWitness.get();
      Buffers b = Buffers.of(arena);
      var shapes = new ArrayList<Shape>();
      var gathers = new ArrayList<Arm>();
      var loads = new ArrayList<Arm>();
      for (int n : LOOKUP_COUNTS) {
        var shape = shape(n);
        shapes.add(shape);
        gathers.add(arm(loader, shape, TableLookupForm.GATHER, lanes, b));
        loads.add(arm(loader, shape, TableLookupForm.LANES, lanes, b));
      }
      // The witness records from before any kernel runs, so it sees every compile of each.
      for (var arm : concat(gathers, loads)) {
        witness.watch(arm.drive().kernel.getClass().getName());
      }
      var classes = inputs(BUFFER_ROWS);
      int passes = numRows / BUFFER_ROWS;
      for (int s = 0; s < shapes.size(); s++) {
        var shape = shapes.get(s);
        var gather = gathers.get(s);
        var load = loads.get(s);
        Runnable body = () -> {
          if (dryRun()) {
            for (Inputs in : classes) {
              b.fill(in);
              prove(shape, gather, load, b, in, passes);
            }
          } else {
            for (Inputs in : classes) {
              runClass(shape, gather, load, b, in, passes);
            }
          }
        };
        if (dryRun()) {
          System.out.println("dry run, " + shape.describe() + ", " + lanes + " lanes ("
              + lanes * 64 + "-bit)");
          body.run();
        } else {
          section(shape.title(), () -> {
            note(shape.describe() + "; " + lanes + " doubles a vector (" + lanes * 64
                + "-bit); GATHER spills the index vector to an int[] and reads the table "
                + "with DoubleVector.fromArray, LANES "
                + "reads table[index.lane(k)] a lane into a zero vector; the kernel is the "
                + "same IR, only the tableLookup option differs");
            body.run();
          });
        }
      }
      reportCaseIds();
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }

  private static List<Arm> concat(List<Arm> a, List<Arm> b) {
    var all = new ArrayList<>(a);
    all.addAll(b);
    return all;
  }

  /** The settle and the bit check of both forms over one class; returns the settle notes. */
  private static String prove(Shape shape, Arm gather, Arm load, Buffers b, Inputs in,
      int passes) {
    var gatherSettle = settle(gather.drive(), passes);
    var loadSettle = settle(load.drive(), passes);
    int[] differ = new int[2];
    var arms = List.of(gather, load);
    for (int k = 0; k < 2; k++) {
      b.out().fill((byte) 0);
      arms.get(k).drive().driveChecked();
      differ[k] = differing(shape, in.words(), b.out());
    }
    String what = shape.describe() + ", " + in.label();
    require(differ[0] == 0 && differ[1] == 0, what + ": rows differ from the Java table read, "
        + "GATHER " + differ[0] + ", LANES " + differ[1] + " of " + in.words().length);
    String tiers = "tier, " + in.label() + ": GATHER " + gatherSettle.text() + "; LANES "
        + loadSettle.text();
    if (dryRun()) {
      System.out.println("dry run, " + what + ": both forms equal the Java table read on all "
          + in.words().length + " rows; " + tiers + "; allocated in one pass, GATHER "
          + allocated(gather.drive()::driveChecked) + " B, LANES "
          + allocated(load.drive()::driveChecked) + " B");
    }
    require(gatherSettle.settled() && loadSettle.settled(), what + ": a kernel did not settle: "
        + tiers);
    return tiers;
  }

  /** One class of one section: the check, the three arms timed, and the notes. */
  private void runClass(Shape shape, Arm gather, Arm load, Buffers b, Inputs in, int passes) {
    b.fill(in);
    String tiers = prove(shape, gather, load, b, in, passes);
    var benchmark = benchmark(shape.lookups() + " lookups a lane, " + in.label() + ", " + passes
        + " passes over " + BUFFER_ROWS + " rows", (long) passes * BUFFER_ROWS).timed().build();
    for (Arm arm : List.of(gather, load)) {
      benchmark.addTimerCase("Varka kernel, " + arm.form(), timer -> {
        int status = 0;
        timer.startTiming();
        for (int p = 0; p < passes; p++) {
          status |= arm.drive().drive();
        }
        timer.stopTiming();
        require(status == 0, "the kernel declined a batch while timed: status " + status);
      });
    }
    double[] scratch = new double[shape.lookups()];
    benchmark.addCase("scalar Java loop, the table read", iteration -> {
      for (int p = 0; p < passes; p++) {
        scalar(shape, scratch, b);
      }
    });
    runCases(benchmark);
    note("check, " + in.label() + ": GATHER and LANES equal the Java table read on all "
        + in.words().length + " rows, bit for bit");
    b.fill(in);
    note("allocated in one pass, " + in.label() + ": GATHER "
        + allocated(gather.drive()::driveChecked) + " B, LANES "
        + allocated(load.drive()::driveChecked) + " B");
    note(tiers);
  }
}
