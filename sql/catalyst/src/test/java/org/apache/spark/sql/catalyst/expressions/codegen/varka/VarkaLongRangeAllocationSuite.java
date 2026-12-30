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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Random;

import jdk.incubator.vector.LongVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * That {@link LongRangeOps#leastAndGreatest}, in each of its forms, is vector code where no
 * answer test can tell: a
 * loop that is right and runs as the Vector API's Java fallback allocates a vector object for
 * every operation of every lane group. A warmed call, with and without nulls, stays within the
 * allowance the kernel warm-up's sampler grants ({@link VarkaAllocationSampler#suspect}). The one
 * exception is the form that makes a mask where {@link LongRangeOps#NO_MASK} holds, on x86 at two
 * long lanes and on every other architecture: C2 is not known to lower it there, the pass never
 * takes it there by itself, and it is not held to the allowance. Off x86 its allocation is
 * printed, on a line that starts with {@code VARKA-ALLOCATION-READING}.
 *
 * <p>The allowance is no reading of one machine: it is production's own, 4096 bytes a call and
 * one a row, 8192 for the 4096 rows here. One heap vector a lane group is over it at any width
 * the suites run: an array of {@code n} longs is more than {@code 8 * n} bytes for {@code n} rows,
 * so more than 8 a row. The mixed batches are held to a bound that no width moves either. So both
 * tests ask the same on every architecture, and an Arm host runs them at its own two long lanes.
 *
 * <p>The public entry is held to more: it runs once a batch, so it allocates nothing at all.
 *
 * <p>Batches of different kinds, one after the other, come first: C2 may leave a call, and an
 * object with it, in the path of a batch unlike the ones it compiled the pass for, and the other
 * test then reads the forms of a JVM that has had such a mix.
 *
 * <p>Its own JVM at 128 bits, under AVX2 on x86, the runners' narrow setting, with the template
 * warm-up pinned on; the parent's flags come first, these last. Off x86 {@code UseAVX} is no flag
 * and is ignored.
 */
@VarkaSuite(ownJvm = true, jvmFlags = {"-XX:+IgnoreUnrecognizedVMOptions", "-XX:UseAVX=2",
    "-XX:MaxVectorSize=16", "-Dvarka.warmup.vectorTemplates=true"})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class VarkaLongRangeAllocationSuite {

  private static final int ROWS = 4096;

  private static final long DRIVE_NANOS = 100_000_000L;

  private static final int SAMPLES = 16;

  private static final int ROUNDS = 100;

  /** The long lanes the suite's flags give. */
  int lanes() {
    return 2;
  }

  /** Cancels a test on a host whose preferred species has not {@link #lanes()} long lanes. */
  private void assumeWidth() {
    int preferred = LongVector.SPECIES_PREFERRED.length();
    assumeTrue(preferred == lanes(), "the preferred species has " + preferred + " long lanes and "
        + "not " + lanes() + ": the host has no such width, or the JVM flags did not take");
  }

  @Test
  @Order(2)
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("the pass at its suite's width allocates within the warm-up's allowance")
  void staysWithinTheAllowance() {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    assumeWidth();
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment data = arena.allocate(ROWS * 8L, 64);
      MemorySegment validity = arena.allocate((ROWS + 7) / 8L, 64);
      var random = new Random(683);
      long[] dense = {Long.MAX_VALUE, Long.MIN_VALUE};
      long[] withNulls = {Long.MAX_VALUE, Long.MIN_VALUE};
      int nulls = 0;
      for (int i = 0; i < ROWS; i++) {
        long value = random.nextLong();
        boolean isNull = random.nextInt(10) == 0;
        data.set(ValueLayout.JAVA_LONG, i * 8L, value);
        dense[0] = Math.min(dense[0], value);
        dense[1] = Math.max(dense[1], value);
        if (isNull) {
          nulls++;
        } else {
          long at = i / 8;
          int old = validity.get(ValueLayout.JAVA_BYTE, at);
          validity.set(ValueLayout.JAVA_BYTE, at, (byte) (old | (1 << (i % 8))));
          withNulls[0] = Math.min(withNulls[0], value);
          withNulls[1] = Math.max(withNulls[1], value);
        }
      }
      settle("no nulls", data.address(), 0L, 0, dense, null, null);
      settle("one row in ten null", data.address(), validity.address(), nulls, withNulls,
          null, null);
      for (LongRangeOps.Dense form : LongRangeOps.Dense.values()) {
        settle("no nulls, " + form, data.address(), 0L, 0, dense,
            form, LongRangeOps.DEFAULT_NULLS);
      }
      for (LongRangeOps.Nulls form : LongRangeOps.Nulls.values()) {
        if (form != LongRangeOps.Nulls.MASK || !LongRangeOps.NO_MASK) {
          settle("one row in ten null, " + form, data.address(), validity.address(), nulls,
              withNulls, LongRangeOps.DEFAULT_DENSE, form);
        } else if (!VarkaHostIsa.host().x86()) {
          printReading("one row in ten null, " + form, data.address(), validity.address(), nulls,
              withNulls, LongRangeOps.DEFAULT_DENSE, form);
        }
      }
      // The column above has few words with all rows live and none with all null. This one has
      // both beside mixed ones: by 64-row word, two live, one null, one with a null in ten.
      long[] inRuns = {Long.MAX_VALUE, Long.MIN_VALUE};
      MemorySegment runs = arena.allocate((ROWS + 7) / 8L, 64);
      int runNulls = 0;
      for (int i = 0; i < ROWS; i++) {
        int kind = i / 64 % 4;
        if (kind == 2 || kind == 3 && i % 10 == 0) {
          runNulls++;
        } else {
          long at = i / 8;
          int old = runs.get(ValueLayout.JAVA_BYTE, at);
          runs.set(ValueLayout.JAVA_BYTE, at, (byte) (old | (1 << (i % 8))));
          long value = data.get(ValueLayout.JAVA_LONG, i * 8L);
          inRuns[0] = Math.min(inRuns[0], value);
          inRuns[1] = Math.max(inRuns[1], value);
        }
      }
      settle("whole words, " + LongRangeOps.Nulls.WORDS, data.address(), runs.address(),
          runNulls, inRuns, LongRangeOps.DEFAULT_DENSE, LongRangeOps.Nulls.WORDS);
    }
  }

  /** The calls of a round over the mixed batches, 1000 of each of the ten kinds. */
  private static final int MIXED_CALLS = 10_000;

  /** The rounds over batches of one kind, enough calls for C2 to compile the pass's entry. */
  private static final int ONE_KIND_ROUNDS = 20;

  /** The rows of the mixed batches: whole vectors, whole vectors and a tail, and a tail alone. */
  private static final int[] MIXED_ROWS = {ROWS, 3, 700, 1, 5};

  @Test
  @Order(1)
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("the pass allocates nothing over long and short batches, with nulls and without")
  void mixedBatchesAllocateNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    assumeWidth();
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment data = arena.allocate(ROWS * 8L, 64);
      MemorySegment validity = arena.allocate((ROWS + 7) / 8L, 64);
      for (int i = 0; i < ROWS; i++) {
        data.set(ValueLayout.JAVA_LONG, i * 8L, i * 1_000_003L);
        // Row 1 of every eight is null.
        validity.set(ValueLayout.JAVA_BYTE, i / 8, (byte) 0b1111_1101);
      }
      long[] out = new long[2];
      // One kind of batch at first: C2 compiles the pass for it, and may leave calls in the paths
      // that no batch has taken. Then all kinds, one after the other.
      for (int round = 0; round < ONE_KIND_ROUNDS; round++) {
        mixed(data.address(), validity.address(), out, 1, 1);
      }
      long least = Long.MAX_VALUE;
      for (int round = 0; round < ROUNDS
          && least > VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES; round++) {
        long before = VarkaAllocationSampler.allocatedBytes();
        mixed(data.address(), validity.address(), out, MIXED_ROWS.length, 2);
        least = Math.min(least, VarkaAllocationSampler.allocatedBytes() - before);
      }
      // The fixed part of production's allowance, 4096 bytes, for the whole round: a reading
      // itself may allocate. A round has 1000 calls of each kind, so it is under five bytes a
      // call of one kind, and no object is so small, whatever the architecture or the width.
      if (least > VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES) {
        fail(MIXED_CALLS + " calls allocated " + least + " bytes at the least");
      }
    }
  }

  /** A round over the first {@code lengths} of the mixed rows, with nulls if {@code kinds} is 2. */
  private static void mixed(long data, long validity, long[] out, int lengths, int kinds) {
    for (int k = 0; k < MIXED_CALLS; k++) {
      int rows = MIXED_ROWS[k % lengths];
      // The count of lengths is odd, so each comes with nulls and without.
      boolean nulls = k % kinds == 1 && rows > 1;
      LongRangeOps.leastAndGreatest(data, nulls ? validity : 0L, nulls ? (rows + 6) / 8 : 0,
          rows, out);
      if (out[0] != 0 || out[1] != (rows - 1) * 1_000_003L) {
        fail(rows + " rows, nulls " + nulls + ": " + out[0] + " to " + out[1]);
      }
    }
  }

  @Test
  @Order(3)
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("the default pass allocates nothing over words all live, all null and mixed")
  void defaultFormsAllocateNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    assumeTrue(VarkaHostIsa.isX86(System.getProperty("os.arch", "")), "UseAVX is an x86 flag");
    assumeTrue(LongVector.SPECIES_PREFERRED.length() == lanes(),
        "the preferred species is not of " + lanes() + " long lanes; the JVM flags did not take");
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment data = arena.allocate(ROWS * 8L, 64);
      MemorySegment validity = arena.allocate(ROWS / 8L, 64);
      for (int i = 0; i < ROWS; i++) {
        data.set(ValueLayout.JAVA_LONG, i * 8L, i);
      }
      // By 64-row word: live, one row null, all null, one row live.
      long[] words = {-1L, ~32L, 0L, 1L};
      for (int w = 0; w < ROWS / 64; w++) {
        validity.set(ValueLayout.JAVA_LONG, w * 8L, words[w % 4]);
      }
      // Whole words, words and a tail, and a tail alone; the last live row of each is known.
      int[] rows = {ROWS, 870, 130, 30};
      long[] greatest = {ROWS - 64, 869, 127, 29};
      long[] out = new long[2];
      long least = Long.MAX_VALUE;
      for (int round = 0; round < ROUNDS * 10
          && least > VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES; round++) {
        long before = VarkaAllocationSampler.allocatedBytes();
        for (int call = 0; call < 1000; call++) {
          int k = call / 2 % rows.length;
          boolean nulls = call % 2 == 0;
          LongRangeOps.leastAndGreatest(data.address(), nulls ? validity.address() : 0L,
              nulls ? 1 : 0, rows[k], out);
          if (out[0] != 0 || out[1] != (nulls ? greatest[k] : rows[k] - 1)) {
            fail(rows[k] + " rows, nulls " + nulls + ": " + out[0] + " to " + out[1]);
          }
        }
        least = Math.min(least, VarkaAllocationSampler.allocatedBytes() - before);
      }
      // Under five bytes a call: a reading itself may allocate, and no object is so small.
      if (least > VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES) {
        fail("1000 calls allocated " + least + " bytes at the least");
      }
    }
  }

  /**
   * Calls the pass for a round, then samples its allocation, until a round has no suspect call;
   * then checks the last call's answer. With no forms named, the call is the public entry's.
   */
  private static void settle(String what, long data, long validity, int nulls,
      long[] expected, LongRangeOps.Dense denseForm, LongRangeOps.Nulls nullsForm) {
    long[] out = new long[2];
    int suspects = 0;
    long worst = 0;
    for (int round = 0; round < ROUNDS; round++) {
      long end = System.nanoTime() + DRIVE_NANOS;
      while (System.nanoTime() < end) {
        call(data, validity, nulls, out, denseForm, nullsForm);
      }
      suspects = 0;
      worst = 0;
      for (int s = 0; s < SAMPLES; s++) {
        long before = VarkaAllocationSampler.allocatedBytes();
        call(data, validity, nulls, out, denseForm, nullsForm);
        long bytes = VarkaAllocationSampler.allocatedBytes() - before;
        worst = Math.max(worst, bytes);
        suspects += VarkaAllocationSampler.suspect(bytes, ROWS) ? 1 : 0;
      }
      if (suspects == 0) {
        assertArrayEquals(expected, out, what);
        return;
      }
    }
    fail(what + ": after " + ROUNDS + " rounds " + suspects + " of " + SAMPLES + " calls of "
        + ROWS + " rows are over the allowance, the worst " + worst + " bytes");
  }

  /**
   * Calls the pass for ten rounds, prints the most a sampled call allocated after them, and
   * checks the answer: a form no bound is known for on this host.
   */
  private static void printReading(String what, long data, long validity, int nulls,
      long[] expected, LongRangeOps.Dense denseForm, LongRangeOps.Nulls nullsForm) {
    long[] out = new long[2];
    long end = System.nanoTime() + 10 * DRIVE_NANOS;
    while (System.nanoTime() < end) {
      call(data, validity, nulls, out, denseForm, nullsForm);
    }
    long worst = 0;
    for (int s = 0; s < SAMPLES; s++) {
      long before = VarkaAllocationSampler.allocatedBytes();
      call(data, validity, nulls, out, denseForm, nullsForm);
      worst = Math.max(worst, VarkaAllocationSampler.allocatedBytes() - before);
    }
    System.out.println("VARKA-ALLOCATION-READING LongRangeOps, " + what + ": at most " + worst
        + " bytes a call of " + ROWS + " rows, " + LongVector.SPECIES_PREFERRED.length()
        + " long lanes on " + VarkaHostIsa.host().arch());
    assertArrayEquals(expected, out, what);
  }

  private static void call(long data, long validity, int nulls, long[] out,
      LongRangeOps.Dense denseForm, LongRangeOps.Nulls nullsForm) {
    if (denseForm == null) {
      LongRangeOps.leastAndGreatest(data, validity, nulls, ROWS, out);
    } else {
      LongRangeOps.leastAndGreatest(data, validity, nulls, ROWS, out, denseForm, nullsForm);
    }
  }
}
