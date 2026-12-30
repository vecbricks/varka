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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;

/**
 * The nodes that turn a local time into an instant ({@link ToInstant}): the records, how many
 * batch arguments each reads and in what order, the kernels of one offset, and the reference that
 * the kernels are held to, itself held to Spark's own functions.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaLocalLineSuite {

  private static final long HOUR = 3600L * 1_000_000L;

  private static final ColumnRef COL = new ColumnRef(0, LaneType.LONG);
  private static final ToInstant EARLIER = new ToInstant(COL, 0, Resolve.EARLIER);
  private static final ToInstant GAP_END = new ToInstant(COL, 0, Resolve.GAP_END);

  private static final VarkaEmitOptions ONE = VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.ONE);

  private static final String LOS_ANGELES = "America/Los_Angeles";
  private static final String TORONTO = "America/Toronto";

  /** 02:30 on 14 March 2021, which Los Angeles skipped, and 01:30 on 7 November, which it had
   * twice. */
  private static final long IN_GAP = 1_615_689_000_000_000L;
  private static final long IN_OVERLAP = 1_636_248_600_000_000L;

  /** 31 March 1919, whose midnight Toronto skipped: the clocks went forward at 23:30. */
  private static final int SKIPPED_MIDNIGHT = -18_539;

  @Test
  @DisplayName("a local time to an instant refuses an int operand, a condition, a negative zone "
      + "and no rule")
  void theRecordRefuses() {
    for (VarkaVectorIR bad : List.of(
        new ColumnRef(0), new Compare(CompareOp.LT, COL, COL))) {
      assertThrows(IllegalArgumentException.class, () -> new ToInstant(bad, 0, Resolve.EARLIER));
    }
    assertThrows(IllegalArgumentException.class, () -> new ToInstant(COL, -1, Resolve.EARLIER));
    assertThrows(IllegalArgumentException.class, () -> new ToInstant(COL, 0, null));
  }

  @Test
  @DisplayName("its text parses back to it, and two rules or two zones are two nodes")
  void canonicalText() {
    assertEquals("(toInstant:0:EARLIER col:0:long)", VarkaVectorIR.canonical(EARLIER));
    assertEquals("(toInstant:1:GAP_END col:0:long)",
        VarkaVectorIR.canonical(new ToInstant(COL, 1, Resolve.GAP_END)));
    var nodes = new HashSet<VarkaVectorIR>();
    var hashes = new HashSet<Integer>();
    for (Resolve rule : Resolve.values()) {
      for (int zone : new int[] {0, 1}) {
        var node = new ToInstant(COL, zone, rule);
        assertEquals(node, VarkaCanonicalIr.parse(VarkaVectorIR.canonical(node)));
        nodes.add(node);
        hashes.add(node.hashCode());
      }
    }
    assertEquals(4, nodes.size());
    assertEquals(4, hashes.size());
  }

  @Test
  @DisplayName("a program is 1, 5 or 17 arguments under the earlier offset, and 1, 7 or 25 under "
      + "the gap's end")
  void programs() {
    int[] earlier = {1, 5, 17};
    int[] gapEnd = {1, 7, 25};
    for (ZoneForm form : ZoneForm.values()) {
      int first = earlier[form.ordinal()];
      int second = gapEnd[form.ordinal()];
      assertEquals(List.of(new Program(EARLIER, 3, first), new Program(GAP_END, 3 + first, second)),
          VarkaBatchArgs.layout(List.of(EARLIER, GAP_END), 3,
              VarkaMatrixRuns.BASE.withZoneForm(form)), form.name());
    }
  }

  @Test
  @DisplayName("steps to spare are written over an earlier batch's, both thresholds of the gap's "
      + "end too")
  void neutralArguments() {
    long never = VarkaBatchArgs.NEVER;
    long[] args = {7L, 7L, 7L, 7L, 7L, 7L, 7L, 7L, 7L};
    VarkaBatchArgs.neutral(new Program(EARLIER, 1, 5), args);
    assertArrayEquals(new long[] {7L, 0L, never, 0L, never, 0L, 7L, 7L, 7L}, args);
    VarkaBatchArgs.neutral(new Program(GAP_END, 1, 7), args);
    assertArrayEquals(new long[] {7L, 0L, never, never, 0L, never, never, 0L, 7L}, args);
  }

  @Test
  @DisplayName("a kernel subtracts the batch's offset from every local time, at every length")
  void subtractsTheOffset() {
    List<IntPredicate> nulls = List.of(i -> false, i -> i % 7 == 3, i -> true);
    for (ToInstant root : List.of(EARLIER, GAP_END)) {
      for (long base : new long[] {HOUR, -8 * HOUR, 0}) {
        for (int n : VarkaEmitterFixtures.LENGTHS) {
          for (IntPredicate isNull : nulls) {
            Long[] local = new Long[n];
            Long[] want = new Long[n];
            for (int i = 0; i < n; i++) {
              local[i] = isNull.test(i) ? null : i * 1_000_003L - 5_000_000_000L;
              want[i] = local[i] == null ? null : (Long) (local[i] - base);
            }
            assertArrayEquals(want, VarkaLocalLineKernels.run(root, ONE, new long[] {base}, local),
                root + ", " + base + ", " + n);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("a form with steps over a local time to an instant is refused by name")
  void stepsAreRefused() {
    var refusal = Optional.of(new VarkaKernelPlan.Refusal(VarkaKernelPlan.Kind.ZONE_LOCAL_FORM,
        VarkaKernelPlan.ZONE_LOCAL_STEPS_REASON));
    for (ToInstant root : List.of(EARLIER, GAP_END)) {
      for (ZoneForm form : ZoneForm.values()) {
        assertEquals(form == ZoneForm.ONE ? Optional.empty() : refusal, VarkaKernelPlan.of(
            List.of(root), VarkaMatrixRuns.BASE.withZoneForm(form)).refusal(), form.name());
      }
    }
  }

  @Test
  @DisplayName("the reference is Spark's own conversion in a gap, in an overlap and at a midnight "
      + "in a gap")
  void theReferenceIsSparks() {
    ZoneId losAngeles = ZoneId.of(LOS_ANGELES);
    // Half an hour into the gap is half an hour past its end in the offset after it.
    assertEquals(1_615_717_800_000_000L,
        VarkaLocalLineKernels.expected(EARLIER, LOS_ANGELES, IN_GAP));
    assertEquals(1_615_716_000_000_000L,
        VarkaLocalLineKernels.expected(GAP_END, LOS_ANGELES, IN_GAP));
    // The first of the two times it was 01:30.
    for (ToInstant root : List.of(EARLIER, GAP_END)) {
      assertEquals(1_636_273_800_000_000L,
          VarkaLocalLineKernels.expected(root, LOS_ANGELES, IN_OVERLAP));
      assertNull(VarkaLocalLineKernels.expected(root, LOS_ANGELES, (Long) null));
    }
    for (long local : new long[] {IN_GAP, IN_OVERLAP}) {
      assertEquals(DateTimeUtils.convertTz(local, losAngeles, ZoneOffset.UTC),
          VarkaLocalLineKernels.expected(EARLIER, LOS_ANGELES, local));
    }
    long midnight = SKIPPED_MIDNIGHT * 24 * HOUR;
    long gapEnd = VarkaLocalLineKernels.expected(GAP_END, TORONTO, midnight);
    assertEquals(DateTimeUtils.daysToMicros(SKIPPED_MIDNIGHT, ZoneId.of(TORONTO)), gapEnd);
    assertEquals(-1_601_753_400_000_000L, gapEnd);
    assertEquals(gapEnd + HOUR / 2,
        VarkaLocalLineKernels.expected(EARLIER, TORONTO, midnight));
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("the loop of one offset is a load, a subtraction and a store, in 133 bytes")
  void theLoopsSize() {
    for (ToInstant root : List.of(EARLIER, GAP_END)) {
      byte[] bytes = VarkaEmitterFixtures.emit(List.of(root), 1, 0,
          ONE.withLanesOverride(8)).bytes();
      assertEquals(3, VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
          "jdk.incubator.vector.LongVector"));
      assertEquals(133, VarkaEmitterTestSupport.codeSize(bytes, "loopDense0"));
    }
  }
}
