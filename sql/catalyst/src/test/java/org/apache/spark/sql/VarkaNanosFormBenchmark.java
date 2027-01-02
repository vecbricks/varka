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
import java.util.List;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.NanosForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;

/**
 * The cast of a nanosecond timestamp to microseconds under each form of its kernel,
 * {@code VarkaEmitOptions.nanosForm} ({@code VARKA-699.md} 5.19). The kernel is a copy of a long
 * column, a fraction of a nanosecond a row, which a query's own 8 ns a row would hide, so it is
 * called here directly.
 *
 * <p>The arms: the kernel by vectors, {@code PARTS}; the kernel a row at a time, {@code SCALAR};
 * the same plain loop over two {@code long[]}, which is the loop that the choice of a scalar body
 * rests on; and {@code MemorySegment.copy}. The last two are references, not kernels. C2 makes
 * vectors of the loop over arrays. It can do so for the kernel's loop only if it proves that the
 * two addresses do not overlap.
 *
 * <p>The rungs: 512 rows, all in the first cache, and 4096 rows, a batch of the engine's default
 * size. A kernel's call has a cost of its own, which weighs eight times more on the first rung. The
 * second decides the default.
 *
 * <pre>
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=NUMBER \
 *     -f class=VarkaNanosFormBenchmark
 * </pre>
 */
public class VarkaNanosFormBenchmark extends VarkaBenchmarkBase {

  private static final int[] ROWS = {512, 4096};

  /** Rows a timed iteration covers. */
  private static final long ROWS_PER_ITERATION = 1L << 28;

  /** How long an arm is driven before it is timed, for C2 to have compiled it. */
  private static final long WARM_NANOS = 5_000_000_000L;

  private interface Arm {
    void batch();
  }

  /** The kernel of one form, emitted as case {@code id}. */
  private VarkaFusedKernel kernel(int id, NanosForm form, VarkaGeneratedClassLoader loader) {
    claimCaseId(id);
    String name = "org.apache.spark.sql.varka.execution.VarkaNanosFormBench" + id;
    List<VarkaVectorIR> roots = List.of(new ColumnRef(0, LaneType.LONG));
    return defineKernel(loader, name, VarkaLoopEmitter.emit(name, roots, 1, 0, null, null,
        VarkaEmitOptions.DEFAULTS.withNanosForm(form)));
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try {
      VarkaFusedKernel parts = kernel(0, NanosForm.PARTS, loader);
      VarkaFusedKernel scalar = kernel(1, NanosForm.SCALAR, loader);
      reportCaseIds();
      if (dryRun()) {
        return;
      }
      section("the cast of a nanosecond timestamp to microseconds, its kernel alone", () -> {
        for (int rows : ROWS) {
          runRung(rows, parts, scalar);
        }
      });
    } finally {
      loader.release();
    }
  }

  private void runRung(int rows, VarkaFusedKernel parts, VarkaFusedKernel scalar) {
    int reps = (int) (ROWS_PER_ITERATION / rows);
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment in = arena.allocate(rows * 8L, 64);
      MemorySegment out = arena.allocate(rows * 8L, 64);
      long validity = arena.allocate((rows + 63) / 64 * 8L, 64).address();
      var inArray = new long[rows];
      var outArray = new long[rows];
      for (int i = 0; i < rows; i++) {
        inArray[i] = i * 0x9E3779B97F4A7C15L;
        in.setAtIndex(ValueLayout.JAVA_LONG, i, inArray[i]);
      }
      var benchmark = benchmark("nanoseconds to microseconds over " + rows + " rows",
          (long) rows * reps).timed().build();
      add(benchmark, "kernel, PARTS: by vectors", reps, in, out,
          () -> run(parts, in, out, validity, rows));
      add(benchmark, "kernel, SCALAR: a row at a time", reps, in, out,
          () -> run(scalar, in, out, validity, rows));
      add(benchmark, "reference: a loop over two long[]", reps, null, null,
          () -> copy(inArray, outArray));
      add(benchmark, "reference: MemorySegment.copy", reps, in, out,
          () -> MemorySegment.copy(in, 0, out, 0, rows * 8L));
      runCases(benchmark);
      require(java.util.Arrays.equals(inArray, outArray) || only().isPresent(),
          "the loop over arrays copied wrongly");
    }
  }

  /** Adds {@code arm}, driven for {@link #WARM_NANOS} and then checked before its first timing. */
  private static void add(VarkaBenchmark benchmark, String label, int reps, MemorySegment in,
      MemorySegment out, Arm arm) {
    boolean[] warm = new boolean[1];
    benchmark.addTimerCase(label, timer -> {
      if (!warm[0]) {
        warm[0] = true;
        if (out != null) {
          out.fill((byte) 0xA5);
        }
        long start = System.nanoTime();
        while (System.nanoTime() - start < WARM_NANOS) {
          drive(arm, 1000);
        }
        if (out != null) {
          require(in.mismatch(out) < 0, label + " copied wrongly");
        }
      }
      timer.startTiming();
      drive(arm, reps);
      timer.stopTiming();
    });
  }

  private static void drive(Arm arm, int reps) {
    for (int r = 0; r < reps; r++) {
      arm.batch();
    }
  }

  private static final long[] NO_LONGS = {};
  private static final int[] NO_INTS = {};

  private static void run(VarkaFusedKernel kernel, MemorySegment in, MemorySegment out,
      long validity, int rows) {
    int status = kernel.run(new long[] {in.address()}, new long[1], new int[1],
        new long[] {out.address()}, new long[] {validity}, NO_INTS, NO_LONGS, rows);
    if (status != 0) {
      throw requirementFailed("the kernel declined a batch: status " + status);
    }
  }

  private static void copy(long[] in, long[] out) {
    for (int i = 0; i < in.length; i++) {
      out[i] = in[i];
    }
  }
}
