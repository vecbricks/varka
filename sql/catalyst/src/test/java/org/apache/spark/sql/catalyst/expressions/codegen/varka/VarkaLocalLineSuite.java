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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;

/**
 * The nodes that turn a local time into an instant, {@link ToInstant} and {@link
 * ToInstantKept}: the records, how many
 * batch arguments each reads and in what order, the kernels of one offset, and the reference that
 * the kernels are held to, itself held to Spark's own functions.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaLocalLineSuite {

  private static final long HOUR = 3600L * 1_000_000L;

  private static final ColumnRef COL = new ColumnRef(0, LaneType.LONG);
  private static final ToInstant EARLIER = new ToInstant(COL, 0, Resolve.EARLIER);
  private static final ToInstant GAP_END = new ToInstant(COL, 0, Resolve.GAP_END);

  private static final ToInstantKept KEPT =
      new ToInstantKept(COL, new ColumnRef(1, LaneType.LONG), 0);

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
  @DisplayName("a program is 1, 5 or 17 arguments under the earlier offset, 1, 7 or 25 under the "
      + "gap's end, and 1, 9 or 33 with a kept offset")
  void programs() {
    int[] earlier = {1, 5, 17};
    int[] gapEnd = {1, 7, 25};
    int[] kept = {1, 9, 33};
    for (ZoneForm form : ZoneForm.values()) {
      int first = earlier[form.ordinal()];
      int second = gapEnd[form.ordinal()];
      assertEquals(List.of(new Program(EARLIER, 3, first), new Program(GAP_END, 3 + first, second),
              new Program(KEPT, 3 + first + second, kept[form.ordinal()])),
          VarkaBatchArgs.layout(List.of(EARLIER, GAP_END, KEPT), 3,
              VarkaMatrixRuns.BASE.withZoneForm(form)), form.name());
    }
  }

  @Test
  @DisplayName("steps to spare are written over an earlier batch's, both thresholds of a step too")
  void neutralArguments() {
    long never = VarkaBatchArgs.NEVER;
    long[] args = {7L, 7L, 7L, 7L, 7L, 7L, 7L, 7L, 7L};
    VarkaBatchArgs.neutral(new Program(EARLIER, 1, 5), args);
    assertArrayEquals(new long[] {7L, 0L, never, 0L, never, 0L, 7L, 7L, 7L}, args);
    VarkaBatchArgs.neutral(new Program(GAP_END, 1, 7), args);
    assertArrayEquals(new long[] {7L, 0L, never, never, 0L, never, never, 0L, 7L}, args);
    VarkaBatchArgs.neutral(new Program(KEPT, 0, 9), args);
    assertArrayEquals(new long[] {0L, never, never, 0L, 0L, never, never, 0L, 0L}, args);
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
    for (VarkaVectorIR root : List.of(EARLIER, GAP_END, KEPT)) {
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

  // ---------------------------------------------------------------------------------------------
  // The kept offset

  @Test
  @DisplayName("a kept offset is a long value as the local time is, and the two are told apart")
  void theKeptRecord() {
    for (VarkaVectorIR bad : List.of(
        new ColumnRef(0), new Compare(CompareOp.LT, COL, COL))) {
      assertThrows(IllegalArgumentException.class, () -> new ToInstantKept(bad, COL, 0));
      assertThrows(IllegalArgumentException.class, () -> new ToInstantKept(COL, bad, 0));
    }
    assertThrows(IllegalArgumentException.class, () -> new ToInstantKept(COL, COL, -1));
    assertEquals("(toInstantKept:0 col:0:long col:1:long)", VarkaVectorIR.canonical(KEPT));
    assertEquals(KEPT, VarkaCanonicalIr.parse(VarkaVectorIR.canonical(KEPT)));
    assertNotEquals(KEPT, new ToInstantKept(KEPT.kept(), KEPT.local(), 0));
    assertEquals(COL, KEPT.operand());
  }

  @Test
  @DisplayName("the reference keeps an offset in an overlap alone, and only one the zone has there")
  void theKeptReference() {
    long later = IN_OVERLAP + 8 * HOUR;
    long earlier = IN_OVERLAP + 7 * HOUR;
    for (long kept : new long[] {-7 * HOUR, -8 * HOUR, 0, 123, -8 * HOUR + 1, 20 * HOUR,
        Long.MIN_VALUE, Long.MAX_VALUE}) {
      assertEquals(kept == -8 * HOUR ? later : earlier,
          VarkaLocalLineKernels.expected(KEPT, LOS_ANGELES, IN_OVERLAP, kept), "kept " + kept);
      assertEquals(IN_GAP + 8 * HOUR,
          VarkaLocalLineKernels.expected(KEPT, LOS_ANGELES, IN_GAP, kept), "kept " + kept);
    }
    // Spark's day after an instant keeps the offset of that instant.
    ZoneId zone = ZoneId.of(LOS_ANGELES);
    long day = 24 * HOUR;
    assertEquals(later, DateTimeUtils.timestampAddDayTime(later + day, -day, zone));
    assertEquals(earlier, DateTimeUtils.timestampAddDayTime(earlier - day, day, zone));
    assertNull(VarkaLocalLineKernels.expected(KEPT, LOS_ANGELES, IN_GAP, null));
    assertNull(VarkaLocalLineKernels.expected(KEPT, LOS_ANGELES, null, 0L));
  }

  @Test
  @DisplayName("the kernel of one offset is null where the local time or the kept offset is")
  void theKeptKernel() {
    for (int n : VarkaEmitterFixtures.LENGTHS) {
      for (boolean nulls : new boolean[] {false, true}) {
        Long[] local = new Long[n];
        Long[] kept = new Long[n];
        Long[] want = new Long[n];
        for (int i = 0; i < n; i++) {
          local[i] = nulls && i % 7 == 3 ? null : i * 1_000_003L - 5_000_000_000L;
          kept[i] = nulls && i % 5 == 2 ? null : (Long) 5L;
          want[i] = local[i] == null || kept[i] == null ? null : (Long) (local[i] + 8 * HOUR);
        }
        assertArrayEquals(want,
            VarkaLocalLineKernels.run(KEPT, ONE, new long[] {-8 * HOUR}, local, kept), "" + n);
      }
    }
  }

  /** Trees whose top node reads the validity of the kept conversion: all, any, and a condition. */
  private static final List<VarkaVectorIR> OVER_KEPT = List.of(
      new IntArith(IntOp.ADD, Overflow.WRAP, KEPT, COL),
      new Greatest(KEPT, COL),
      new IfElse(new Compare(CompareOp.LT, COL, KEPT), COL, KEPT));

  @Test
  @DisplayName("what reads the kept conversion sees a null where either operand has one")
  void overTheKeptKernel() {
    int n = 1001;
    Long[] local = new Long[n];
    Long[] kept = new Long[n];
    for (int i = 0; i < n; i++) {
      local[i] = i % 7 == 3 ? null : (Long) (i * 1_000_003L - 5_000_000_000L);
      kept[i] = i % 5 == 2 ? null : (Long) (-8 * HOUR);
    }
    for (VarkaVectorIR root : OVER_KEPT) {
      for (boolean byBitmap : new boolean[] {true, false}) {
        Long[] got = VarkaLocalLineKernels.run(root, ONE.withValidityByBitmap(byBitmap),
            new long[] {-8 * HOUR}, local, kept);
        for (int i = 0; i < n; i++) {
          assertEquals(VarkaLocalLineKernels.expected(root, "-08:00", local[i], kept[i]), got[i],
              root + ", " + byBitmap + ", row " + i);
        }
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The view that fills a program

  /** Zone data that notes each call; it has 7 local changes everywhere, and 9 of instants. */
  private record Recorder(List<String> calls) implements VarkaZoneData {
    @Override
    public String id() {
      return "recorder";
    }

    @Override
    public boolean fixed() {
      return false;
    }

    @Override
    public int changes(long least, long greatest) {
      return 9;
    }

    @Override
    public int localChanges(long least, long greatest) {
      calls.add("localChanges " + least + " " + greatest);
      return 7;
    }

    @Override
    public void toLocalArgs(long least, long greatest, int steps, long[] args, int first) {
      calls.add("toLocalArgs");
    }

    @Override
    public void toInstantArgs(Zoned node, long least, long greatest, int steps, long[] args,
        int first) {
      calls.add("toInstantArgs " + node + " " + least + " " + greatest + " " + steps + " " + first);
    }
  }

  @Test
  @DisplayName("a program of local times is counted and filled on the local line, one of instants "
      + "is not")
  void theView() {
    var zone = new Recorder(new ArrayList<>());
    assertSame(zone, VarkaBatchArgs.dataOf(new ToLocal(COL, 0), zone));
    for (Zoned node : List.of(EARLIER, GAP_END, KEPT)) {
      zone.calls().clear();
      VarkaZoneData view = VarkaBatchArgs.dataOf(node, zone);
      assertEquals("recorder", view.id());
      assertFalse(view.fixed());
      assertEquals(7, view.changes(5, 6));
      assertEquals(7, view.localChanges(5, 6));
      view.toLocalArgs(5, 6, 2, new long[9], 1);
      assertEquals(List.of("localChanges 5 6", "localChanges 5 6",
          "toInstantArgs " + node + " 5 6 2 1"), zone.calls());
      assertThrows(IllegalArgumentException.class,
          () -> view.toInstantArgs(node, 5, 6, 2, new long[9], 1));
    }
  }

  @Test
  @DisplayName("a batch wider than the greatest span is declined, one as wide is not")
  void theWidestSpan() {
    long span = VarkaBatchArgs.LOCAL_MAX_SPAN;
    var zone = new Recorder(new ArrayList<>());
    for (Zoned node : List.of(EARLIER, GAP_END, KEPT)) {
      VarkaZoneData view = VarkaBatchArgs.dataOf(node, zone);
      assertEquals(7, view.changes(0, span));
      assertEquals(7, view.changes(-1, span - 1));
      zone.calls().clear();
      for (long[] wide : new long[][] {{-1, span}, {0, span + 1}, {-span, span},
          {Long.MIN_VALUE, Long.MAX_VALUE}, {Long.MIN_VALUE, 0}}) {
        assertEquals(VarkaChronoZoneChanges.MANY, view.changes(wide[0], wide[1]));
      }
      assertEquals(List.of(), zone.calls());
    }
  }

  @Test
  @DisplayName("the production data fills each node's program by the node's own rule")
  void theProductionArguments() {
    var zone = VarkaChronoZone.of(LOS_ANGELES);
    long least = 1_609_459_200_000_000L; // the local year 2021
    long greatest = 1_640_908_800_000_000L;
    var rules = VarkaChronoZoneChanges.Rule.values();
    List<Zoned> nodes = List.of(EARLIER, GAP_END, KEPT);
    for (int i = 0; i < nodes.size(); i++) {
      Zoned node = nodes.get(i);
      assertEquals(2, VarkaBatchArgs.dataOf(node, zone).changes(least, greatest));
      long[] want = new long[2 + VarkaBatchArgs.count(node, ZoneForm.STEPS_2)];
      long[] got = want.clone();
      zone.data().toInstantArgs(rules[i], least, greatest, 2, want, 2);
      VarkaBatchArgs.dataOf(node, zone).toLocalArgs(least, greatest, 2, got, 2);
      assertArrayEquals(want, got, node.toString());
      assertEquals(-8 * HOUR, got[2]);
    }
  }

  @Test
  @DisplayName("a batch between two windows is java.time's under every rule, and one that touches "
      + "a window has no kernel of one offset")
  void betweenWindows() {
    var zone = VarkaChronoZone.of(LOS_ANGELES);
    // From 03:30 on 14 March 2021. Read as instants, the rows lie before the change.
    Long[] local = new Long[8];
    Long[] kept = new Long[8];
    for (int i = 0; i < local.length; i++) {
      local[i] = 1_615_692_600_000_000L + i * 2_400_000_000L;
      kept[i] = -7 * HOUR;
    }
    Long[] touching = {local[0], IN_GAP - 5 * HOUR / 2};
    for (Zoned root : List.of(EARLIER, GAP_END, KEPT)) {
      Long[][] columns = root == KEPT ? new Long[][] {local, kept} : new Long[][] {local};
      long[] args = VarkaLocalLineKernels.filled(root, ZoneForm.ONE, zone, local);
      assertNotNull(args);
      Long[] got = VarkaLocalLineKernels.run(root, ONE, args, columns);
      for (int i = 0; i < local.length; i++) {
        assertEquals(local[i] + 7 * HOUR, got[i]);
        assertEquals(VarkaLocalLineKernels.expected(root, LOS_ANGELES,
            root == KEPT ? new Long[] {local[i], kept[i]} : new Long[] {local[i]}), got[i]);
      }
      assertNull(VarkaLocalLineKernels.filled(root, ZoneForm.ONE, zone, touching));
    }
  }
}
