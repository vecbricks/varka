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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Random;

import jdk.incubator.vector.LongVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAllocationSampler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.InterleaveDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalRemainderOps;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelWarmth;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelWarmup;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalWord;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;

/**
 * The batch form of the decimal remainder as a kernel (VARKA-604, tests 5.2 and 5.3 at two real
 * long lanes): the class {@code VarkaLoopEmitter} builds for a kernel whose every output is the
 * remainder of two 128-bit decimal columns under {@code decimalRemainderTwoLane}, a {@code run}
 * that calls {@link VarkaDecimalRemainderOps#column} with no lane-group loop.
 *
 * <p>The shared-JVM allocation check through the warm-up production uses: the template warm-up,
 * then other vector code that profiles the shared templates over seven species
 * ({@link VarkaDecimalRemainderAllocationSuite#pollute}), then the kernel queued on
 * {@link VarkaKernelWarmup}, whose verdict must be compiled, then the sampler over 4,096-row
 * calls. Then the other modes through the same compiled loop: {@code pmod}, a batch with nulls,
 * and the zero divisor under {@code FAIL}.
 *
 * <p>A JVM of its own, apart from {@link VarkaDecimalRemainderAllocationSuite}: a loop that suite
 * had already compiled would make the warm-up's first probe clean, and a kernel whose first probe
 * is clean is released without the verdict this test asks for. At 128 bits under AVX2, the
 * runners' setting the form is for, with the template warm-up pinned on and a warm-up deadline
 * a loaded runner meets, below the time the test waits.
 */
@VarkaSuite(ownJvm = true, jvmFlags = {"-XX:+IgnoreUnrecognizedVMOptions", "-XX:UseAVX=2",
    "-XX:MaxVectorSize=16", "-Dvarka.warmup.vectorTemplates=true",
    "-Dvarka.warmup.deadlineSeconds=180"})
public final class VarkaDecimalRemainderKernelSuite {

  private static final ValueLayout.OfLong WORD =
      ValueLayout.JAVA_LONG.withOrder(ByteOrder.LITTLE_ENDIAN);

  private static final int ROWS = 4096;

  private static final int SAMPLES = 64;

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("the batch kernel of x % y after other vector code earns the warm-up's compiled "
      + "verdict and allocates within the allowance")
  void kernelStaysWithinTheAllowance() throws InterruptedException {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    assumeTrue(VarkaHostIsa.host().x86(), "the form is built for x86 at two long lanes, not for "
        + VarkaHostIsa.host().arch());
    assumeTrue(LongVector.SPECIES_PREFERRED.length() == 2,
        "the preferred species is not two long lanes; the JVM flags did not take");
    assumeTrue(VarkaKernelWarmup.canWarm(), "this JVM cannot warm a kernel");
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment x = arena.allocate(ROWS * 16L, 64);
      MemorySegment y = arena.allocate(ROWS * 16L, 64);
      MemorySegment out = arena.allocate(ROWS * 16L, 64);
      MemorySegment outValid = arena.allocate(ROWS / 8, 64);
      var r = new Random(6042);
      for (int i = 0; i < ROWS; i++) {
        BigInteger[] pair = VarkaDecimalRemainderSpikeBenchmark.row(i, r);
        VarkaDecimalRemainderAllocationSuite.setSlot(x, i, pair[0]);
        VarkaDecimalRemainderAllocationSuite.setSlot(y, i, pair[1]);
      }
      // The template warm-up first, as the first vector code of a Varka JVM runs it, then the
      // polluter, then the kernel through the warm-up production queues it on.
      VarkaDecimalRemainderOps.remainder(x.address(), y.address(), out.address(),
          new long[1], 64, false);
      VarkaDecimalRemainderAllocationSuite.pollute(arena);
      VarkaFusedKernel kernel = kernelOf(DivKind.REM, Overflow.NULL);
      long[] srcData = {x.address(), y.address()};
      long[] srcValidity = {0L, 0L};
      int[] nullCounts = {0, 0};
      var warmth = new VarkaKernelWarmth();
      assertTrue(warmth.tryClaim());
      assertTrue(VarkaKernelWarmup.start(warmth, "varka-604-remainder", kernel, true, srcData,
          srcValidity, nullCounts, new int[] {16, 16}, false, ROWS, new int[] {16}, new int[0],
          new long[0]), "the warm-up was queued");
      assertTrue(VarkaKernelWarmup.awaitIdle(200_000), "the warm-up ended");
      assertEquals(VarkaKernelWarmth.State.COMPILED, warmth.state(), "the warm-up's verdict");
      long[] outData = {out.address()};
      long[] outValidity = {outValid.address()};
      int suspects = 0;
      long worst = 0;
      for (int s = 0; s < SAMPLES; s++) {
        long before = VarkaAllocationSampler.allocatedBytes();
        int status = kernel.run(srcData, srcValidity, nullCounts, outData, outValidity,
            new int[0], new long[0], ROWS);
        long allocated = VarkaAllocationSampler.allocatedBytes() - before;
        assertEquals(0, status, "a NULL-mode remainder fails no batch");
        worst = Math.max(worst, allocated);
        suspects += VarkaAllocationSampler.suspect(allocated, ROWS) ? 1 : 0;
      }
      assertEquals(0, suspects, suspects + " of " + SAMPLES + " kernel calls of " + ROWS
          + " rows over the allowance, the worst " + worst + " bytes");
      var check = new Random(6042);
      for (int i = 0; i < ROWS; i++) {
        BigInteger[] pair = VarkaDecimalRemainderSpikeBenchmark.row(i, check);
        boolean valid = (outValid.get(WORD, (i >>> 6) * 8L) >>> (i & 63) & 1L) != 0;
        assertEquals(pair[1].signum() != 0, valid, "row " + i + "'s validity");
        if (valid) {
          assertEquals(pair[0].remainder(pair[1]),
              VarkaDecimalRemainderSpikeBenchmark.slot(out, i), "row " + i);
        }
      }
      // The other modes through the loop the warm-up compiled, against BigInteger: pmod over a
      // divisor with nulls, and under FAIL a batch whose zero divisors are null, then one whose
      // zero divisors are valid, which fails.
      MemorySegment someNull = arena.allocate(ROWS / 8, 64);
      MemorySegment zerosNull = arena.allocate(ROWS / 8, 64);
      int someNulls = 0;
      int zeros = 0;
      var draw = new Random(6042);
      var pairs = new BigInteger[ROWS][];
      for (int i = 0; i < ROWS; i++) {
        pairs[i] = VarkaDecimalRemainderSpikeBenchmark.row(i, draw);
        long at = (i >>> 6) * 8L;
        if (i % 7 != 3) {
          someNull.set(WORD, at, someNull.get(WORD, at) | 1L << (i & 63));
        } else {
          someNulls++;
        }
        if (pairs[i][1].signum() != 0) {
          zerosNull.set(WORD, at, zerosNull.get(WORD, at) | 1L << (i & 63));
        } else {
          zeros++;
        }
      }
      assertTrue(zeros > 0 && zeros < ROWS, zeros + " zero divisors");
      VarkaFusedKernel pmod = kernelOf(DivKind.PMOD, Overflow.NULL);
      assertEquals(0, pmod.run(srcData, new long[] {0L, someNull.address()},
          new int[] {0, someNulls}, outData, outValidity, new int[0], new long[0], ROWS));
      for (int i = 0; i < ROWS; i++) {
        BigInteger y0 = pairs[i][1];
        boolean valid = (outValid.get(WORD, (i >>> 6) * 8L) >>> (i & 63) & 1L) != 0;
        assertEquals(i % 7 != 3 && y0.signum() != 0, valid, "pmod row " + i + "'s validity");
        if (valid) {
          BigInteger r0 = pairs[i][0].remainder(y0);
          BigInteger want = r0.signum() < 0 ? r0.add(y0).remainder(y0) : r0;
          assertEquals(want, VarkaDecimalRemainderSpikeBenchmark.slot(out, i), "pmod row " + i);
        }
      }
      VarkaFusedKernel fail = kernelOf(DivKind.REM, Overflow.FAIL);
      assertEquals(0, fail.run(srcData, new long[] {0L, zerosNull.address()},
          new int[] {0, zeros}, outData, outValidity, new int[0], new long[0], ROWS),
          "zero divisors that are null fail no batch");
      assertEquals(VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO, fail.run(srcData, srcValidity,
          nullCounts, outData, outValidity, new int[0], new long[0], ROWS),
          "a valid zero divisor fails the batch under FAIL");
    }
  }

  /** The batch form's kernel of one remainder over the two {@code DECIMAL(38)} inputs. */
  private static VarkaFusedKernel kernelOf(DivKind kind, Overflow mode) {
    VarkaVectorIR root = new InterleaveDecimal(remainderWord(kind, mode, Word.LOW),
        remainderWord(kind, mode, Word.HIGH));
    String name = "org.apache.spark.sql.VarkaRemainderBatch" + kind + mode;
    byte[] bytes = VarkaLoopEmitter.emit(name, List.of(root), 2, 0, null, null,
        VarkaEmitOptions.DEFAULTS.withDecimalRemainderTwoLane(true));
    return VarkaEmitterFixtures.load(new VarkaEmitterFixtures.Emitted(name, bytes)).kernel();
  }

  /** One word of the remainder over the two {@code DECIMAL(38)} inputs. */
  private static PairRemainder remainderWord(DivKind kind, Overflow mode, Word word) {
    return new PairRemainder(kind, mode, new DecimalWord(0, Word.LOW, 38),
        new DecimalWord(0, Word.HIGH, 38), new DecimalWord(1, Word.LOW, 38),
        new DecimalWord(1, Word.HIGH, 38), word);
  }
}
