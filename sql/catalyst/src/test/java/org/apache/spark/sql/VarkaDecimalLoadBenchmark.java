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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.DecimalVector;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.DecimalLoad;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.Settle;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.TierState;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSegments;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.util.ArrowUtils;

/**
 * What the decimal load costs, apart from what is computed on its values ({@code VARKA-347.md}
 * 4): every form of the load of a {@code DECIMAL(9, 2)} column from Arrow's sixteen-byte slots,
 * against the same values in a {@code BIGINT} column, which is the cache layout's kernel side
 * (2.6 of the plan) and the threshold of its question 1.
 *
 * <p><b>The arms.</b> Each is its own kernel class, emitted from the IR as
 * {@code VarkaLaneConversionBenchmark}'s are:
 * <ul>
 *   <li><b>load only</b>: the leaf as the root, stored as a {@code BIGINT}, the cheapest consumer;
 *   <li><b>a chain of {@code k} adds</b>, {@code k} = 1, 4 and 16, over the leaf: compute with the
 *     load under it, whose slope in {@code k} is the compute cost;
 * </ul>
 * each under the six forms of the load: {@code decimalLoad} {@code REARRANGE} (the default),
 * {@code COMPRESS} and {@code SELECT_FROM}, each with the shuffled high-word check and with
 * {@code decimalCheckShuffleFree}. Beside them, at the defaults: the same four kernels over the
 * {@code BIGINT} column, an eight-byte load; the same four on the int arm (2.3), the leaf on the
 * int lane with int adds and an int output; and a scalar pre-pass that de-interleaves the slots
 * into a long column with the same check, the load with no vector code and no compute at all.
 * The load's cost is a form's load-only kernel less the {@code BIGINT} one.
 *
 * <p><b>The column</b> holds every row valid, its unscaled values spread over
 * {@code [-(10^9 - 1), 10^9 - 1]} by a multiplicative hash, the bounds at the first and last rows,
 * so the slot check passes and no batch declines; each kernel's output is checked against the
 * values on every row, on its first call and again once it is compiled.
 *
 * <p><b>The rungs</b> are in L2, in L3 and past L3. The widest arm reads sixteen bytes a row and
 * writes eight: 24 bytes a row, 196,608 at 8192 rows, inside the EPYC 7763's 512 KB of L2 a core.
 *
 * <p><b>Compiled code first.</b> Every arm is driven at its own turn until two drives take the same
 * time and every dense loop method of its kernel is C2 code (row 407's rule, {@code VARKA-347.md}
 * 0, item 13), read through {@link VarkaTierWitness}, as {@code VarkaDecimalStoreBenchmark}
 * drives its arms; each arm's tier state is written as one line after its table.
 *
 * <p>The results are committed from {@code benchmark.yml} on the EPYC 7763 at 256 bits and at 128
 * ({@code MaxVectorSize=16}), and at 512 bits on a full-width runner when the pool gives one.
 *
 * <pre>
 *   build/sbt "catalyst/Test/runMain org.apache.spark.sql.VarkaDecimalLoadBenchmark"
 *   dev/varka_bench_regen.sh catalyst VarkaDecimalLoadBenchmark
 * </pre>
 */
public class VarkaDecimalLoadBenchmark extends VarkaBenchmarkBase {

  /** A rung of the ladder: a row count and what it is for. */
  private record Rung(int numRows, String level) { }

  /** What an arm reads: the decimal slots on either lane, the {@code BIGINT} column, or none. */
  private enum Source { DECIMAL, DECIMAL_INT, BIGINT, PRE_PASS }

  /** One timed arm: its label, what it reads, its chain length and its kernel, or none. */
  private record Arm(String label, Source source, int adds, VarkaFusedKernel kernel) { }

  private static final List<Rung> LADDER = List.of(
      new Rung(8192, "every arm in L2"),
      new Rung(262144, "every arm in L3"),
      new Rung(8388608, "every arm past L3"));

  /** Rows a timed iteration covers, so that the L2 rung's iteration is long enough to time. */
  private static final long ROWS_PER_ITERATION = 1L << 24;

  private static final int[] CHAINS = {0, 1, 4, 16};
  private static final int PRECISION = 9;
  private static final int SCALE = 2;
  private static final long BOUND = 999_999_999L;

  private static final int MIN_WARM_DRIVES = 8;
  private static final double STEADY_FRACTION = 0.3;
  private static final long WARM_WAIT_MILLIS = 60_000;

  /** The one literal every chain adds, in the table of its lane. */
  private static final long[] LONG_LITS = {1L};
  private static final int[] INT_LITS = {1};
  private static final long[] NO_LONG_LITS = new long[0];
  private static final int[] NO_INT_LITS = new int[0];

  /** The six forms of the load, the defaults first. */
  private static List<VarkaEmitOptions> forms() {
    var forms = new ArrayList<VarkaEmitOptions>();
    for (boolean shuffleFree : new boolean[] {false, true}) {
      for (DecimalLoad form : DecimalLoad.values()) {
        forms.add(VarkaEmitOptions.DEFAULTS.toBuilder().decimalLoad(form)
            .decimalCheckShuffleFree(shuffleFree).build());
      }
    }
    return forms;
  }

  private static String formName(VarkaEmitOptions o) {
    return o.decimalLoad() + (o.decimalCheckShuffleFree() ? " with the shuffle-free check" : "");
  }

  /** {@code leaf + 1 + 1 + ...}, {@code adds} times, on the leaf's lane. */
  private static VarkaVectorIR chain(VarkaVectorIR leaf, int adds) {
    VarkaVectorIR c = leaf;
    for (int k = 0; k < adds; k++) {
      c = new IntArith(IntOp.ADD, Overflow.WRAP, c, new LiteralSlot(0, leaf.laneType()));
    }
    return c;
  }

  /** The unscaled value of row {@code i} of {@code numRows}: hashed over the precision. */
  static long valueOfRow(int i, int numRows) {
    if (i == 0) {
      return -BOUND;
    }
    if (i == numRows - 1) {
      return BOUND;
    }
    return Long.remainderUnsigned(i * 0x9E3779B97F4A7C15L, 2 * BOUND + 1) - BOUND;
  }

  // ---------------------------------------------------------------------------------------
  // Emitting the kernels
  // ---------------------------------------------------------------------------------------

  private int nextId = 0;

  /** Emits {@code root} under {@code options} as the next case id, claimed so a reuse fails. */
  private VarkaFusedKernel emit(VarkaVectorIR root, int literals, VarkaEmitOptions options,
      VarkaGeneratedClassLoader loader) {
    int n = nextId;
    nextId += 1;
    claimCaseId(n);
    String name = "org.apache.spark.sql.varka.execution.VarkaDecimalLoadBench" + n;
    return defineKernel(loader, name,
        VarkaLoopEmitter.emit(name, List.of(root), 1, literals, null, null, options));
  }

  private List<Arm> arms(VarkaGeneratedClassLoader loader) {
    var arms = new ArrayList<Arm>();
    var decimal = new DecimalColumn(0, LaneType.LONG, PRECISION);
    for (VarkaEmitOptions form : forms()) {
      for (int adds : CHAINS) {
        arms.add(new Arm(label("DECIMAL slots, " + formName(form), adds), Source.DECIMAL, adds,
            emit(chain(decimal, adds), adds == 0 ? 0 : 1, form, loader)));
      }
    }
    var bigint = new ColumnRef(0, LaneType.LONG);
    var intArm = new DecimalColumn(0, LaneType.INT, PRECISION);
    for (int adds : CHAINS) {
      arms.add(new Arm(label("BIGINT column (the cache layout's kernel)", adds), Source.BIGINT,
          adds, emit(chain(bigint, adds), adds == 0 ? 0 : 1, VarkaEmitOptions.DEFAULTS, loader)));
      arms.add(new Arm(label("DECIMAL slots on the int lane (the int arm)", adds),
          Source.DECIMAL_INT, adds,
          emit(chain(intArm, adds), adds == 0 ? 0 : 1, VarkaEmitOptions.DEFAULTS, loader)));
    }
    arms.add(new Arm("scalar pre-pass: the slots de-interleaved and checked into a long column",
        Source.PRE_PASS, 0, null));
    return arms;
  }

  private static String label(String what, int adds) {
    return what + (adds == 0 ? ", load only" : ", " + adds + (adds == 1 ? " add" : " adds"));
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try {
      // Every kernel once, before the ladder: a kernel does not depend on the row count.
      List<Arm> arms = arms(loader);
      reportCaseIds();
      if (dryRun()) {
        return;
      }
      var witness = VarkaTierWitness.get();
      for (Arm arm : arms) {
        if (arm.kernel() != null) {
          witness.watch(arm.kernel().getClass().getName());
        }
      }
      witness.watch(Buffers.class.getName());
      section("the decimal load, apart from its compute", () -> {
        for (Rung rung : LADDER) {
          runRung(rung, arms);
        }
      });
    } finally {
      if (!dryRun()) {
        VarkaTierWitness.close();
      }
      loader.release();
    }
  }

  // ---------------------------------------------------------------------------------------
  // One rung
  // ---------------------------------------------------------------------------------------

  /**
   * A rung's buffers for one arm and the call that runs it: the input column's address (the
   * decimal slots or the {@code BIGINT} column), the output's, its validity bitmap's, and the
   * slots and the long output as segments for the pre-pass and the checks.
   */
  record Buffers(Arm arm, long[] src, long[] dsts, long[] validity, MemorySegment slots,
      MemorySegment out, int numRows) {

    private static final long[] NO_VALIDITY = {0L};
    private static final int[] NO_NULLS = {0};

    void runOnce() {
      if (arm.source() == Source.PRE_PASS) {
        deinterleave(slots, out, numRows);
        return;
      }
      VarkaFusedKernel k = arm.kernel();
      int status = arm.source() == Source.DECIMAL_INT
          ? k.run(src, NO_VALIDITY, NO_NULLS, dsts, validity,
              arm.adds() == 0 ? NO_INT_LITS : INT_LITS, numRows)
          : k.run(src, NO_VALIDITY, NO_NULLS, dsts, validity, NO_INT_LITS,
              arm.adds() == 0 ? NO_LONG_LITS : LONG_LITS, numRows);
      if (status != 0) {
        throw requirementFailed("the kernel declined a batch: status " + status);
      }
    }

    /**
     * The scalar pre-pass: each of {@code numRows} slots' low word into {@code out}, with the
     * leaf's check of its high word and its digits, which throws as Spark's reader raises. A
     * member of this class, the class of its callers, because the tier witness credits a method
     * C2 inlined into a caller only when the two are of the same class.
     */
    static void deinterleave(MemorySegment slots, MemorySegment out, int numRows) {
      for (int i = 0; i < numRows; i++) {
        long lo = slots.get(ValueLayout.JAVA_LONG_UNALIGNED, i * 16L);
        long hi = slots.get(ValueLayout.JAVA_LONG_UNALIGNED, i * 16L + 8);
        if (hi != lo >> 63 || Long.compareUnsigned(lo + BOUND, 2 * BOUND) > 0) {
          throw requirementFailed("slot " + i + " holds no DECIMAL(9, 2)");
        }
        out.set(ValueLayout.JAVA_LONG_UNALIGNED, i * 8L, lo);
      }
    }

    void drive(int reps) {
      for (int r = 0; r < reps; r++) {
        runOnce();
      }
    }

    /** A pattern no answer is, over the output, before an arm's first call. */
    void poison() {
      out.fill((byte) 0xA5);
      if (validity[0] != 0L) {
        VarkaSegments.map(validity[0], (numRows + 7) / 8L).fill((byte) 0);
      }
    }
  }

  private void runRung(Rung rung, List<Arm> arms) {
    int n = rung.numRows();
    int reps = (int) Math.max(1, ROWS_PER_ITERATION / n);
    try (Arena arena = Arena.ofConfined();
         BufferAllocator allocator = ArrowUtils.rootAllocator()
             .newChildAllocator("varka-decimal-load-bench", 0, Long.MAX_VALUE);
         DecimalVector vector = new DecimalVector("d", allocator, PRECISION, SCALE)) {
      vector.allocateNew(n);
      require(vector.getDataBuffer().capacity() >= n * 16L,
          "the decimal vector holds fewer than " + n + " slots");
      MemorySegment slots = VarkaSegments.map(vector.getDataBuffer().memoryAddress(), n * 16L);
      MemorySegment bigint = arena.allocate(n * 8L, 64);
      for (int i = 0; i < n; i++) {
        long u = valueOfRow(i, n);
        slots.set(ValueLayout.JAVA_LONG_UNALIGNED, i * 16L, u);
        slots.set(ValueLayout.JAVA_LONG_UNALIGNED, i * 16L + 8, u >> 63);
        bigint.set(ValueLayout.JAVA_LONG, i * 8L, u);
      }
      // The rung's outputs, which every arm reuses: eight bytes a row, an int arm writing half.
      MemorySegment out = arena.allocate(n * 8L, 64);
      long validity = arena.allocate((n + 63) / 64 * 8L, 64).address();
      var benchmark = benchmark("the decimal load over " + n + " rows - " + rung.level(),
          (long) n * reps).timed().build();
      var states = new ArrayList<String[]>();
      for (Arm arm : arms) {
        long input = arm.source() == Source.BIGINT ? bigint.address() : slots.address();
        var buffers = new Buffers(arm, new long[] {input}, new long[] {out.address()},
            new long[] {arm.source() == Source.PRE_PASS ? 0L : validity}, slots, out, n);
        String[] state = {arm.label(), null};
        states.add(state);
        boolean[] settled = new boolean[1];
        benchmark.addTimerCase(arm.label(), timer -> {
          if (!settled[0]) {
            settled[0] = true;
            state[1] = prepare(arm.label(), buffers, reps);
          }
          timer.startTiming();
          buffers.drive(reps);
          timer.stopTiming();
        });
      }
      runCases(benchmark);
      for (String[] state : states) {
        if (state[1] != null) {
          note("tier at " + n + " rows, " + state[0] + ": " + state[1]);
        }
      }
    }
  }

  /**
   * An arm's turn before it is timed: its output poisoned, its first call checked, the drives to
   * C2 code, and the check of the compiled code. Returns its tier state.
   */
  private String prepare(String label, Buffers b, int reps) {
    b.poison();
    b.runOnce();
    check(label + " (first call)", b);
    TierState t = driveToCompiledCode(b, reps);
    check(label + " (compiled)", b);
    return describe(t, b.arm().source() == Source.PRE_PASS);
  }

  /** Checks every row of an arm's output: the value plus its chain, at its lane's width. */
  private static void check(String label, Buffers b) {
    int n = b.numRows();
    boolean ints = b.arm().source() == Source.DECIMAL_INT;
    for (int i = 0; i < n; i++) {
      long want = valueOfRow(i, n) + b.arm().adds();
      long got = ints ? b.out().get(ValueLayout.JAVA_INT, i * 4L)
          : b.out().get(ValueLayout.JAVA_LONG, i * 8L);
      if (got != (ints ? (int) want : want)) {
        throw requirementFailed(label + ": row " + i + " is " + got + ", not " + want);
      }
    }
  }

  // ---------------------------------------------------------------------------------------
  // Driving an arm to compiled code
  // ---------------------------------------------------------------------------------------

  /**
   * Drives an arm until the timed run will measure C2's code, as
   * {@code VarkaDecimalStoreBenchmark} does: at least {@link #MIN_WARM_DRIVES} drives, C2 idle
   * after the last, the last two within {@link #STEADY_FRACTION} of each other, and every dense
   * loop method of the kernel, or the pre-pass, C2 code; bounded by {@link #WARM_WAIT_MILLIS}.
   */
  private TierState driveToCompiledCode(Buffers b, int reps) {
    boolean prePass = b.arm().source() == Source.PRE_PASS;
    Class<?> kernelClass = prePass ? Buffers.class : b.arm().kernel().getClass();
    var settle = new Settle(
        kernelClass,
        prePass ? Set.of() : VarkaEmitterTestSupport.loopLevels(kernelClass).keySet(),
        prePass ? Map.of(Buffers.class, Set.of("deinterleave")) : Map.of(),
        () -> b.drive(reps),
        new Settle.Bounds(MIN_WARM_DRIVES, STEADY_FRACTION, WARM_WAIT_MILLIS),
        true);
    return Settle.drive(settle);
  }

  private static String describe(TierState t, boolean prePass) {
    return (t.settled() ? "settled" : "not settled" + t.why()) + " after " + t.drives()
        + " drives, " + (prePass ? "deinterleave C2 " + (t.alsoC2().containsKey("deinterleave")
            ? t.alsoC2().get("deinterleave") : "unread")
        : "loops C2 " + t.loopsC2() + ", kernel code " + t.kernelLevels());
  }
}
