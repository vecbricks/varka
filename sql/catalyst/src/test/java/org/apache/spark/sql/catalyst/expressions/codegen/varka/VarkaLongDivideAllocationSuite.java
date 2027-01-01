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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.util.List;

import jdk.incubator.vector.LongVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.LongDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;

/**
 * That a long division under {@link LongDivide#HALF_FIRST} is vector code at two lanes on x86
 * under AVX2 (VARKA-699). No answer test can tell: an operation C2 does not lower runs as the
 * Vector API's Java loop, which is right and allocates a vector for every lane group. A compiled
 * kernel of this form allocates under a byte a row, and the two corrected forms, which hold a
 * conversion or a mask, allocate more, which shows that the reading tells the two apart.
 *
 * <p>Its own JVM at 128 bits under AVX2, with the template warm-up pinned on; the parent's flags
 * come first, these last. On x86 only: {@code UseAVX} is no flag elsewhere, and an Arm host lowers
 * masks of two lanes.
 */
@VarkaSuite(ownJvm = true, jvmFlags = {"-XX:+IgnoreUnrecognizedVMOptions", "-XX:UseAVX=2",
    "-XX:MaxVectorSize=16", "-Dvarka.warmup.vectorTemplates=true"})
public final class VarkaLongDivideAllocationSuite {

  private static final int ROWS = 4096;

  private static final int CALLS = 1000;

  private static final long DIVISOR = 3_600_000_000L;

  /** How long C2 has to compile a kernel before its least reading is taken as its last. */
  private static final long COMPILE_NANOS = 30_000_000_000L;

  /** How long a form that allocates is driven at the least, and until C2 code of it is in use. */
  private static final long CONTROL_NANOS = 3_000_000_000L;

  /** Whether the code list holds C2 code in use for a method of {@code className}. */
  private static boolean compiledByC2(String className) {
    return VarkaTierWitness.parse(VarkaTierWitness.readCodeList(), className).stream()
        .anyMatch(e -> e.inUse() && e.level() == 4);
  }

  private static void assumeTwoLanes() {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    assumeTrue(VarkaHostIsa.host().x86(), "UseAVX is an x86 flag");
    assumeTrue(LongVector.SPECIES_PREFERRED.length() == 2,
        "the preferred species is not of two long lanes; the JVM flags did not take");
  }

  /**
   * The least a round of {@link #CALLS} batches allocated under {@code options}, over rounds that
   * end at the first one under a byte a row, or after {@code nanos} once a round has run with C2
   * code of the kernel in use. A kernel C2 has not compiled in {@link #COMPILE_NANOS} fails.
   */
  private static long leastAllocated(VarkaEmitOptions options, long divisor, long nanos) {
    List<VarkaVectorIR> roots = List.of(new ConstDivide(new ColumnRef(0, LaneType.LONG), divisor,
        ConstDivide.EXACT_DIVIDEND_BOUND));
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(roots, 1, 0, options.withLanesOverride(2)));
    try (Arena arena = Arena.ofConfined()) {
      var in = VarkaEmitterFixtures.makeLongInput(arena, ROWS, i -> false,
          VarkaLongDivideAllocationSuite::dividend, false);
      var out = VarkaEmitterFixtures.makeLongOutput(arena, ROWS);
      long[] src = {in.data().address()};
      long[] srcValidity = {0L};
      int[] nullCount = {0};
      long[] dst = {out.data().address()};
      long[] dstValidity = {out.validity().address()};
      long scratch = VarkaEmitterTestSupport.scratch(loaded.kernel(), ROWS);
      long least = Long.MAX_VALUE;
      long start = System.nanoTime();
      boolean compiled = false;
      while (least >= (long) CALLS * ROWS
          && (!compiled || System.nanoTime() - start < nanos)) {
        compiled = compiledByC2(loaded.kernel().getClass().getName());
        assertTrue(compiled || System.nanoTime() - start < COMPILE_NANOS,
            "C2 compiled no method of the kernel in time");
        long before = VarkaAllocationSampler.allocatedBytes();
        for (int i = 0; i < CALLS; i++) {
          assertEquals(0, loaded.kernel().run(src, srcValidity, nullCount, dst, dstValidity,
              new int[0], new long[0], ROWS, scratch));
        }
        least = Math.min(least, VarkaAllocationSampler.allocatedBytes() - before);
      }
      for (int i = 0; i < ROWS; i++) {
        assertEquals(dividend(i) / divisor,
            out.data().getAtIndex(ValueLayout.JAVA_LONG, i), "row " + i);
      }
      return least;
    } finally {
      loaded.loader().release();
    }
  }

  /** A signed dividend under a day of microseconds in magnitude. */
  private static long dividend(int row) {
    return (row * 7_919_003_001L % 86_400_000_000L) * (row % 2 == 0 ? 1 : -1);
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("once compiled, the form with no mask allocates under a byte a row")
  void allocatesNoVector() {
    assumeTwoLanes();
    for (long divisor : new long[] {DIVISOR, -DIVISOR}) {
      // The default is this form here, at the level a session has on such a host.
      for (LongDivide form : new LongDivide[] {LongDivide.HALF_FIRST, LongDivide.AUTO}) {
        long least = leastAllocated(
            VarkaEmitOptions.DEFAULTS.withLongDivide(form), divisor, COMPILE_NANOS);
        assertTrue(least < (long) CALLS * ROWS, CALLS + " batches of " + ROWS + " rows divided by "
            + divisor + " under " + form + " allocated " + least + " bytes at the least");
      }
    }
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("the corrected forms allocate a vector a lane group at this width")
  void theCorrectedFormsAllocate() {
    assumeTwoLanes();
    for (int level : new int[] {VarkaEmitOptions.USE_AVX_UNKNOWN, 2}) {
      long least = leastAllocated(VarkaEmitOptions.DEFAULTS.withLongDivide(LongDivide.CORRECTED)
          .withUseAVX(level), DIVISOR, CONTROL_NANOS);
      assertTrue(least >= (long) CALLS * ROWS, "the corrected form at useAVX " + level
          + " allocated " + least + " bytes in " + CALLS + " batches of " + ROWS + " rows");
    }
  }
}
