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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import jdk.incubator.vector.LongVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * What a time zone kernel and the work of preparing a batch for it allocate once compiled, over
 * batches of all kinds one after the other: long and short, with nulls and without, and with every
 * number of offset changes that the kernel has steps for.
 *
 * <p>Preparing a batch allocates nothing. The kernel allocates nothing per vector of rows, where a
 * step is a mask and a masked operation, each an object if C2 made a call of it. It is allowed the
 * segments it maps, once a batch: C2 removes those objects in some JVMs and not in others, by
 * what it inlines of the JDK's code, for a kernel of any expression (VARKA-795).
 *
 * <p>Batches with no change come alone at first, so that C2 compiles the fill for them, and then
 * all kinds are mixed. The kernel runs at four long lanes, in a JVM of its own: C2 on x86 lowers
 * no mask at two, where a kernel with steps allocates.
 */
@VarkaSuite(ownJvm = true, jvmFlags = {"-XX:+IgnoreUnrecognizedVMOptions", "-XX:UseAVX=2",
    "-XX:MaxVectorSize=32", "-Dvarka.warmup.vectorTemplates=true"})
public final class VarkaZoneBatchAllocationSuite {

  /** How often a round serves each batch, so that an object for one kind alone is seen. */
  private static final int TIMES = 300;

  /**
   * The rounds and the time that C2 has at the least to compile what the mix runs, before a round
   * that allocates fails the test. A round of a kernel that does allocate is slow, so the rounds
   * have no higher count of their own.
   */
  private static final int ROUNDS = 10;
  private static final long SETTLE_NANOS = 30_000_000_000L;

  /** The rows of a long batch: 256 vectors, so an object for each is over what is allowed. */
  private static final int ROWS = 1024;

  /** The rounds over batches of one kind, enough calls for C2 to compile the fill. */
  private static final int ONE_KIND_ROUNDS = 60;

  /**
   * The bytes of the segments that the kernel maps for a batch, 80 each at most: the values and
   * the validity of its column, and of its output.
   */
  private static final long SEGMENT_BYTES = 4 * 80;

  private static final long MICROS = VarkaChronoZoneChanges.MICROS;
  private static final String ZONE = "America/New_York";
  private static final ToLocal ROOT = new ToLocal(new ColumnRef(0, LaneType.LONG), 0);

  /** One batch, whose instants are spread evenly from the first day to the second. */
  private record Batch(int rows, int nulls, int changes, long[] src, long[] srcValidity,
      MemorySegment data) {

    /** Every tenth row of a batch with nulls is null, the first and the last never. */
    static Batch of(Arena arena, int rows, boolean withNulls, int changes) {
      long from = LocalDate.of(2021, 7, 1).toEpochDay() * 86_400 * MICROS;
      // New York changes its offset in March and in November.
      long to = LocalDate.of(2021, 7, 1).plusMonths(6L * changes).toEpochDay() * 86_400 * MICROS;
      MemorySegment data = arena.allocate(rows * 8L, 64);
      MemorySegment validity = arena.allocate((rows + 63) / 64 * 8L, 64);
      int nulls = 0;
      for (int i = 0; i < rows; i++) {
        data.set(ValueLayout.JAVA_LONG, i * 8L,
            i == rows - 1 ? to : from + (to - from) / (rows - 1) * i);
        if (withNulls && i % 10 == 1 && i != rows - 1) {
          // Near an end of a long, where no batch may have a live row.
          data.set(ValueLayout.JAVA_LONG, i * 8L, Long.MAX_VALUE - i);
          nulls++;
        } else {
          byte old = validity.get(ValueLayout.JAVA_BYTE, i / 8);
          validity.set(ValueLayout.JAVA_BYTE, i / 8, (byte) (old | 1 << i % 8));
        }
      }
      return new Batch(rows, nulls, changes, new long[] {data.address()},
          new long[] {nulls == 0 ? 0L : validity.address()}, data);
    }

    boolean isNull(int row) {
      return nulls > 0 && row % 10 == 1 && row != rows - 1;
    }
  }

  /** A kernel of one form and what a task keeps for its calls. */
  private static final class Task {
    private final ZoneForm form;
    private final VarkaFusedKernel kernel;
    private final VarkaZoneData zone = VarkaChronoZone.of(ZONE);
    private final MemorySegment out;
    private final long[] dst;
    private final long[] dstValidity;
    private final int[] nullCount = new int[1];
    private final int[] noInts = new int[0];
    private final long[] range = new long[2];
    private final long[] args;
    private final long scratch;
    private long fillBytes;
    private long kernelBytes;

    Task(ZoneForm form, VarkaFusedKernel kernel, int rows, Arena arena) {
      this.form = form;
      this.kernel = kernel;
      this.out = arena.allocate(rows * 8L, 64);
      this.dst = new long[] {out.address()};
      this.dstValidity = new long[] {arena.allocate(rows / 8 + 8, 64).address()};
      this.args = new long[VarkaBatchArgs.count(ROOT, form)];
      this.scratch = VarkaEmitterTestSupport.scratch(kernel, rows);
    }

    /** One batch, as a query's runner serves it: the range, the arguments, the kernel. */
    void serve(Batch batch) {
      long start = VarkaAllocationSampler.allocatedBytes();
      LongRangeOps.leastAndGreatest(
          batch.src()[0], batch.srcValidity()[0], batch.nulls(), batch.rows(), range);
      int changes = zone.changes(range[0], range[1]);
      if (changes != batch.changes()) {
        fail(batch + " spans " + changes + " changes");
      }
      zone.toLocalArgs(range[0], range[1], form.steps(), args, 0);
      long filled = VarkaAllocationSampler.allocatedBytes();
      nullCount[0] = batch.nulls();
      int status = kernel.run(batch.src(), batch.srcValidity(), nullCount, dst, dstValidity,
          noInts, args, batch.rows(), scratch);
      kernelBytes += VarkaAllocationSampler.allocatedBytes() - filled;
      fillBytes += filled - start;
      if (status != 0) {
        fail("status " + status + " for " + batch);
      }
    }

    void round(List<Batch> batches) {
      fillBytes = 0;
      kernelBytes = 0;
      for (int i = 0; i < TIMES * batches.size(); i++) {
        serve(batches.get(i % batches.size()));
      }
    }
  }

  private static void allocatesNoVector(ZoneForm form) {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    assumeTrue(VarkaHostIsa.isX86(System.getProperty("os.arch", "")), "UseAVX is an x86 flag");
    assumeTrue(LongVector.SPECIES_PREFERRED.length() == 4,
        "the preferred species is not of four long lanes; the JVM flags did not take");
    // At the JVM's own four lanes, whatever count the matrix gives a kernel.
    var options = VarkaMatrixRuns.BASE.withZoneForm(form).withLanesOverride(0);
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(List.of(ROOT), 1, 0, options));
    try (Arena arena = Arena.ofConfined()) {
      var batches = new ArrayList<Batch>();
      for (int changes = 0; changes <= form.steps(); changes++) {
        for (int rows : new int[] {ROWS, 3, 700, 5}) {
          batches.add(Batch.of(arena, rows, changes % 2 == 1, changes));
          batches.add(Batch.of(arena, rows, changes % 2 == 0, changes));
        }
      }
      var task = new Task(form, loaded.kernel(), ROWS, arena);
      for (int round = 0; round < ONE_KIND_ROUNDS; round++) {
        task.round(batches.subList(0, 1));
      }
      int calls = TIMES * batches.size();
      long fill = Long.MAX_VALUE;
      long run = Long.MAX_VALUE;
      long start = System.nanoTime();
      for (int round = 0; (round < ROUNDS || System.nanoTime() - start < SETTLE_NANOS)
          && (fill > VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES
              || run > calls * SEGMENT_BYTES); round++) {
        task.round(batches);
        fill = Math.min(fill, task.fillBytes);
        run = Math.min(run, task.kernelBytes);
      }
      // Under 14 bytes for each time a batch is served: a reading itself may allocate, and no
      // object is so small.
      assertTrue(fill <= VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES,
          "preparing " + calls + " batches allocated " + fill + " bytes at the least");
      assertTrue(run <= calls * SEGMENT_BYTES,
          "the kernel allocated " + run + " bytes at the least over " + calls + " batches");
      batches.forEach(batch -> check(task, batch));
    } finally {
      loaded.loader().release();
    }
  }

  /** The compiled code's answers, against {@code java.time}'s. */
  private static void check(Task task, Batch batch) {
    task.serve(batch);
    var rules = ZoneId.of(ZONE).getRules();
    for (int i = 0; i < batch.rows(); i++) {
      if (!batch.isNull(i)) {
        long instant = batch.data().get(ValueLayout.JAVA_LONG, i * 8L);
        var at = Instant.ofEpochSecond(Math.floorDiv(instant, MICROS));
        assertEquals(instant + rules.getOffset(at).getTotalSeconds() * MICROS,
            task.out.get(ValueLayout.JAVA_LONG, i * 8L), "row " + i + " of " + batch);
      }
    }
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("a kernel of two steps allocates no vector over batches of no change to two")
  void twoSteps() {
    allocatesNoVector(ZoneForm.STEPS_2);
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("a kernel of eight steps allocates no vector over batches of no change to eight")
  void eightSteps() {
    allocatesNoVector(ZoneForm.STEPS_8);
  }
}
