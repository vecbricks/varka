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
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * That {@link SelectionVectorOps#compactLongs} runs the form its host lowers. A wrong choice is
 * invisible in the answers: {@code compress} runs as the Vector API's Java fallback, which is
 * right and allocates vector objects for every lane group. So a warmed call, with nulls and
 * without, must stay within the allowance of the kernel warm-up's sampler
 * ({@link VarkaAllocationSampler#suspect}).
 *
 * <p>Its own JVM of two long lanes under AVX2, the runners' narrow setting, where the form is the
 * loop over the set bits. The parent's flags come first, these last.
 */
@VarkaSuite(ownJvm = true, jvmFlags = {"-XX:+IgnoreUnrecognizedVMOptions", "-XX:UseAVX=2",
    "-XX:MaxVectorSize=16", "-Dvarka.warmup.vectorTemplates=true"})
public class VarkaCompactLongsAllocationSuite {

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
  @DisplayName("the copy of 8-byte rows allocates within the warm-up's allowance")
  void staysWithinTheAllowance() {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    // The flags are x86's; they are dropped on other hosts.
    assumeTrue(VarkaHostIsa.isX86(System.getProperty("os.arch", "")), "UseAVX is an x86 flag");
    assumeTrue(SelectionVectorOps.longLanes() == lanes(),
        "the preferred species is not of " + lanes() + " long lanes; the JVM flags did not take");
    assertEquals(lanes() > 2, SelectionVectorOps.COMPRESS_LONGS, "the form this host takes");
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment src = arena.allocate(ROWS * 8L, 64);
      MemorySegment validity = arena.allocate(ROWS / 8L, 64);
      MemorySegment selection = arena.allocate(ROWS / 8L, 64);
      var random = new Random(870);
      for (long w = 0; w < ROWS / 64; w++) {
        selection.set(ValueLayout.JAVA_LONG, w * 8, random.nextLong());
        validity.set(ValueLayout.JAVA_LONG, w * 8, random.nextLong() | random.nextLong());
      }
      int count = VarkaSelectionBitmap.countSet(selection, ROWS);
      long dstBytes = (count + SelectionVectorOps.longLanes()) * 8L;
      MemorySegment dst = arena.allocate(dstBytes, 64);
      MemorySegment dstValidity = arena.allocate(ROWS / 8L, 64);
      settle("no nulls", () -> SelectionVectorOps.compactLongs(src.address(), 0L, false,
          selection, ROWS, count, dst.address(), dstBytes, dstValidity.address(), ROWS / 8L));
      settle("one row in four null", () -> SelectionVectorOps.compactLongs(src.address(),
          validity.address(), true, selection, ROWS, count, dst.address(), dstBytes,
          dstValidity.address(), ROWS / 8L));
    }
  }

  /** Runs {@code copy} for a round, then samples it, until a round has no suspect call. */
  private static void settle(String what, Runnable copy) {
    int suspects = 0;
    long worst = 0;
    for (int round = 0; round < ROUNDS; round++) {
      long end = System.nanoTime() + DRIVE_NANOS;
      while (System.nanoTime() < end) {
        copy.run();
      }
      suspects = 0;
      worst = 0;
      for (int s = 0; s < SAMPLES; s++) {
        long before = VarkaAllocationSampler.allocatedBytes();
        copy.run();
        long bytes = VarkaAllocationSampler.allocatedBytes() - before;
        worst = Math.max(worst, bytes);
        suspects += VarkaAllocationSampler.suspect(bytes, ROWS) ? 1 : 0;
      }
      if (suspects == 0) {
        return;
      }
    }
    fail(what + ": after " + ROUNDS + " rounds " + suspects + " of " + SAMPLES + " calls of "
        + ROWS + " rows are over the allowance, the worst " + worst + " bytes");
  }
}
