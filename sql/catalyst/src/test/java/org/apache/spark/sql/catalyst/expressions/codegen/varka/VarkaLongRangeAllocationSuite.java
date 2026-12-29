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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * That {@link LongRangeOps#leastAndGreatest}, in each of its forms, is vector code where no
 * answer test can tell: a
 * loop that is right and runs as the Vector API's Java fallback allocates a vector object for
 * every operation of every lane group. A warmed call, with and without nulls, stays within the
 * allowance the kernel warm-up's sampler grants ({@link VarkaAllocationSampler#suspect}). The one
 * exception is the form that makes a mask at two long lanes, where C2 on x86 lowers none: the
 * pass never takes it there by itself, and it is left out.
 *
 * <p>The public entry is held to more: it runs once a batch, so it allocates nothing at all.
 *
 * <p>Its own JVM at 128 bits under AVX2, the runners' narrow setting, with the template warm-up
 * pinned on; the parent's flags come first, these last.
 */
@VarkaSuite(ownJvm = true, jvmFlags = {"-XX:+IgnoreUnrecognizedVMOptions", "-XX:UseAVX=2",
    "-XX:MaxVectorSize=16", "-Dvarka.warmup.vectorTemplates=true"})
public class VarkaLongRangeAllocationSuite {

  private static final int ROWS = 4096;

  private static final long DRIVE_NANOS = 100_000_000L;

  private static final int SAMPLES = 16;

  private static final int ROUNDS = 100;

  /** The long lanes the suite's flags give. */
  int lanes() {
    return 2;
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("the pass at its suite's width allocates within the warm-up's allowance")
  void staysWithinTheAllowance() {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    // The readings behind this test are x86's; UseAVX is dropped on other hosts.
    assumeTrue(VarkaHostIsa.isX86(System.getProperty("os.arch", "")), "UseAVX is an x86 flag");
    assumeTrue(LongVector.SPECIES_PREFERRED.length() == lanes(),
        "the preferred species is not of " + lanes() + " long lanes; the JVM flags did not take");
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
        if (form != LongRangeOps.Nulls.MASK || !LongRangeOps.noMask(true, lanes())) {
          settle("one row in ten null, " + form, data.address(), validity.address(), nulls,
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

  @Test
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

  private static void call(long data, long validity, int nulls, long[] out,
      LongRangeOps.Dense denseForm, LongRangeOps.Nulls nullsForm) {
    if (denseForm == null) {
      LongRangeOps.leastAndGreatest(data, validity, nulls, ROWS, out);
    } else {
      LongRangeOps.leastAndGreatest(data, validity, nulls, ROWS, out, denseForm, nullsForm);
    }
  }
}
