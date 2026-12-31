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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLocalLineKernels.Window;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLocalLineKernels.ZoneYear;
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
 * batch arguments each reads and in what order, and the kernels across every kind of change,
 * against {@code java.time} and against the functions Spark's own expressions call.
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
  @DisplayName("the instant of a local time refuses an int operand, a condition, a negative zone "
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
    for (ZoneForm form : VarkaZoneLadderSuite.STEP_FORMS) {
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
    VarkaZoneData instants = VarkaBatchArgs.dataOf(new ToLocal(COL, 0), zone);
    assertEquals("recorder", instants.id());
    assertFalse(instants.fixed());
    assertEquals(9, instants.changes(5, 6));
    instants.toLocalArgs(5, 6, 2, new long[9], 1);
    assertEquals(List.of("toLocalArgs"), zone.calls());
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
  @DisplayName("a batch of instants wider than a long is declined where it holds a change, one as "
      + "wide as a long is not")
  void theWidestSpanOfInstants() {
    var node = new ToLocal(COL, 0);
    VarkaZoneData changing = VarkaBatchArgs.dataOf(node, new Recorder(new ArrayList<>()));
    VarkaZoneData fixed = VarkaBatchArgs.dataOf(node, VarkaChronoZone.of("+05:30"));
    long most = VarkaZoneLowering.STEP_NO_MASK_MAX_SPAN;
    for (long[] served : new long[][] {{5, 5}, {0, most}, {-1, most - 1}, {Long.MIN_VALUE, -1}}) {
      assertEquals(9, changing.changes(served[0], served[1]));
    }
    for (long[] wide : new long[][] {{-1, most}, {Long.MIN_VALUE, 0}, {-most, most},
        {Long.MIN_VALUE, Long.MAX_VALUE}}) {
      assertEquals(VarkaChronoZoneChanges.MANY, changing.changes(wide[0], wide[1]));
      assertEquals(0, fixed.changes(wide[0], wide[1]));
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

  // ---------------------------------------------------------------------------------------------
  // The kernels with steps

  private static final List<Zoned> NODES = List.of(EARLIER, GAP_END, KEPT);

  /** Every form of a kernel: each count of steps, and each way to write one. */
  private static List<VarkaEmitOptions> forms() {
    var forms = new ArrayList<VarkaEmitOptions>(List.of(ONE));
    forms.addAll(written(ZoneForm.STEPS_2));
    forms.addAll(written(ZoneForm.STEPS_8));
    return forms;
  }

  /** The ways to write the steps of {@code form}: under a mask by either value, and with none. */
  private static List<VarkaEmitOptions> written(ZoneForm form) {
    var forms = new ArrayList<VarkaEmitOptions>();
    for (ZoneStep step : ZoneStep.values()) {
      forms.add(VarkaMatrixRuns.BASE.withZoneForm(form).withZoneStep(step).withZoneStepMask(true));
    }
    forms.add(VarkaMatrixRuns.BASE.withZoneForm(form).withZoneStepMask(false));
    return forms;
  }

  /** How {@code options} write a step, for a message. */
  private static String step(VarkaEmitOptions options) {
    return options.zoneStepMask() ? options.zoneStep().toString() : "no mask";
  }

  /** One kernel, called for many batches of many zones. */
  private record Kernel(Zoned root, VarkaEmitOptions options, VarkaEmitterFixtures.Loaded loaded)
      implements AutoCloseable {

    static Kernel of(Zoned root, VarkaEmitOptions options) {
      return new Kernel(root, options, VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(
          List.of(root), root == KEPT ? 2 : 1, 0, options)));
    }

    /** The rows of a batch, or null where the form does not cover it. */
    Long[] run(String zone, Long[]... columns) {
      long[] args = VarkaLocalLineKernels.filled(
          root, options.zoneForm(), VarkaChronoZone.of(zone), columns[0]);
      return args == null ? null : VarkaLocalLineKernels.run(loaded.kernel(), args, columns);
    }

    /**
     * Runs a batch and compares each row with {@code java.time}. The batch must be served if it
     * touches no more windows than the form has steps, and must not be if it touches more. Returns
     * whether it was.
     */
    boolean check(String zone, Long[] local, Long[] kept) {
      var live = Arrays.stream(local).filter(Objects::nonNull).mapToLong(Long::longValue)
          .summaryStatistics();
      int windows = live.getCount() == 0 ? 0
          : VarkaLocalLineKernels.touched(zone, live.getMin(), live.getMax()).size();
      String context = root + ", " + options.zoneForm() + ", " + step(options) + ", " + zone
          + ", " + windows + " windows, ";
      Long[] got = root == KEPT ? run(zone, local, kept) : run(zone, local);
      assertEquals(windows <= options.zoneForm().steps(), got != null, context + "served");
      for (int i = 0; got != null && i < local.length; i++) {
        Long want = root == KEPT ? VarkaLocalLineKernels.expected(root, zone, local[i], kept[i])
            : VarkaLocalLineKernels.expected(root, zone, local[i]);
        assertEquals(want, got[i], context + "local " + local[i] + ", kept " + kept[i]);
      }
      return got != null;
    }

    @Override
    public void close() {
      loaded.loader().release();
    }
  }

  /** {@code values} in an order that mixes them, every seventh row null. */
  private static Long[] mixed(long[] values) {
    int n = values.length;
    int step = n % 7919 == 0 ? 7907 : 7919;
    Long[] rows = new Long[n];
    for (int i = 0; i < n; i++) {
      rows[i] = i % 7 == 3 ? null : (Long) values[(int) ((long) i * step % n)];
    }
    return rows;
  }

  /** For each row an offset to keep: both of the nearest window, and values that are neither. */
  private static Long[] offsets(Long[] local, List<Window> windows) {
    Long[] kept = new Long[local.length];
    for (int i = 0; i < local.length; i++) {
      long at = local[i] == null ? 0 : local[i];
      Window near = windows.stream().min(Comparator.comparingLong(w -> Math.abs(at - w.lo())))
          .orElse(new Window(0, 0, 0, HOUR));
      kept[i] = switch (i % 11) {
        case 0, 1, 2, 3 -> near.after();
        case 4, 5 -> near.before();
        case 6 -> near.before() + HOUR;
        case 7 -> near.after() + 1;
        case 8 -> Long.MIN_VALUE;
        case 9 -> Long.MAX_VALUE;
        default -> null;
      };
    }
    return kept;
  }

  @Test
  @DisplayName("each rule equals java.time across every window of a year, and a batch is served "
      + "exactly when it touches no more windows than its form has steps")
  void acrossTheWindows() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      boolean fixed = ZoneId.of(year.zone()).getRules().isFixedOffset();
      assertEquals(fixed, year.windows().isEmpty(), year.toString());
    }
    for (Zoned root : NODES) {
      for (VarkaEmitOptions options : forms()) {
        int served = 0;
        int declined = 0;
        try (Kernel kernel = Kernel.of(root, options)) {
          for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
            List<Window> windows = year.windows();
            long[] times = year.localTimes();
            var batches = new ArrayList<long[]>(List.of(times));
            long from = Long.MIN_VALUE;
            for (Window w : windows) {
              long since = from;
              // Up to the window, three days either side of it, and rows at its edges alone.
              batches.add(Arrays.stream(times).filter(t -> t >= since && t < w.lo()).toArray());
              batches.add(Arrays.stream(times)
                  .filter(t -> t >= w.lo() - 72 * HOUR && t < w.hi() + 72 * HOUR).toArray());
              for (long edge : new long[] {w.lo(), w.hi()}) {
                batches.add(new long[] {edge - 1});
                batches.add(new long[] {edge});
                batches.add(new long[] {edge - 1, edge});
                batches.add(new long[] {edge, edge + 1});
              }
              from = w.hi();
            }
            for (long[] batch : batches) {
              Long[] local = mixed(batch);
              if (kernel.check(year.zone(), local, offsets(local, windows))) {
                served++;
              } else {
                declined++;
              }
            }
          }
        }
        // Both kinds of batch, or the check above proves half of what it says. Eight steps cover
        // every year here.
        assertTrue(served > 50, root + ", " + options.zoneForm() + ": " + served);
        assertEquals(options.zoneForm() != ZoneForm.STEPS_8, declined > 0, root + ", " + declined);
      }
    }
  }

  @Test
  @DisplayName("in each form with steps, what reads the kept conversion sees its nulls and its "
      + "answers across a year")
  void overTheKeptSteps() {
    var year = new ZoneYear(LOS_ANGELES, 2021);
    Long[] local = mixed(year.localTimes());
    Long[] kept = offsets(local, year.windows());
    for (VarkaVectorIR root : OVER_KEPT) {
      for (VarkaEmitOptions form : forms()) {
        if (form.zoneForm() == ZoneForm.ONE) {
          continue;
        }
        long[] args = VarkaLocalLineKernels.filled(
            KEPT, form.zoneForm(), VarkaChronoZone.of(LOS_ANGELES), local);
        assertNotNull(args);
        for (boolean byBitmap : new boolean[] {true, false}) {
          Long[] got = VarkaLocalLineKernels.run(
              root, form.withValidityByBitmap(byBitmap), args, local, kept);
          for (int i = 0; i < local.length; i++) {
            assertEquals(VarkaLocalLineKernels.expected(root, LOS_ANGELES, local[i], kept[i]),
                got[i], root + ", " + form.zoneForm() + ", " + step(form) + ", " + byBitmap
                    + ", local " + local[i] + ", kept " + kept[i]);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("the earlier offset is Spark's convertTz, and the gap's end its daysToMicros on "
      + "every day of a year")
  void sparksConversions() {
    for (VarkaEmitOptions options : forms()) {
      if (options.zoneForm() != ZoneForm.STEPS_8) {
        continue;
      }
      try (Kernel earlier = Kernel.of(EARLIER, options);
          Kernel gapEnd = Kernel.of(GAP_END, options)) {
        for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
          ZoneId zone = DateTimeUtils.getZoneId(year.zone());
          Long[] local = mixed(year.localTimes());
          Long[] got = earlier.run(year.zone(), new Long[][] {local});
          for (int i = 0; i < local.length; i++) {
            assertEquals(local[i] == null ? null
                : (Long) DateTimeUtils.convertTz(local[i], zone, ZoneOffset.UTC), got[i],
                year + ", local " + local[i]);
          }
          Long[] midnights = new Long[366];
          Arrays.setAll(midnights, d -> year.first() + d * 24 * HOUR);
          got = gapEnd.run(year.zone(), new Long[][] {midnights});
          for (int d = 0; d < midnights.length; d++) {
            int day = (int) (midnights[d] / (24 * HOUR));
            assertEquals(DateTimeUtils.daysToMicros(day, zone), got[d], year + ", day " + day);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("the kept offset is Spark's timestampAddDayTime, for days before and after every "
      + "change")
  void sparksDays() {
    for (VarkaEmitOptions options : forms()) {
      if (options.zoneForm() != ZoneForm.STEPS_8) {
        continue;
      }
      try (Kernel kernel = Kernel.of(KEPT, options)) {
        int later = 0;
        for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
          ZoneId zone = DateTimeUtils.getZoneId(year.zone());
          for (int days : new int[] {1, -1, 7, -7}) {
            long added = days * 24 * HOUR;
            // The instants whose day before or after is near a window.
            var instants = new ArrayList<Long>();
            for (Window w : year.windows()) {
              for (long by = -4 * HOUR; by <= 4 * HOUR; by += HOUR / 4) {
                for (long tick = -1; tick <= 1; tick++) {
                  instants.add(w.lo() - w.before() - added + by + tick);
                }
              }
            }
            if (instants.isEmpty()) {
              instants.add(year.first());
            }
            int n = instants.size();
            Long[] moved = new Long[n];
            Long[] kept = new Long[n];
            for (int i = 0; i < n; i++) {
              long at = instants.get(i);
              long local = DateTimeUtils.convertTz(at, ZoneOffset.UTC, zone);
              moved[i] = local + added;
              kept[i] = local - at;
            }
            Long[] got = kernel.run(year.zone(), moved, kept);
            for (int i = 0; i < n; i++) {
              long want = DateTimeUtils.timestampAddDayTime(instants.get(i), added, zone);
              assertEquals(want, got[i], year + ", " + instants.get(i) + " and " + days + " days");
              later += want == VarkaLocalLineKernels.expected(EARLIER, year.zone(), moved[i])
                  ? 0 : 1;
            }
          }
        }
        assertTrue(later > 50, "rows that keep a later offset: " + later);
      }
    }
  }

  /** What {@code args}, read as the layout says, make of one row by the rule of {@code root}. */
  private static long instant(Zoned root, long[] args, long local, long kept) {
    int width = VarkaBatchArgs.stepWidth(root);
    long offset = args[0];
    for (int at = 1; at < args.length; at += width) {
      long hi = args[at];
      long delta = args[at + width - 1];
      if (root == GAP_END && local >= args[at + 1] && local < hi) {
        return hi - offset - delta;
      }
      if (local >= hi || root == KEPT && local >= args[at + 1] && kept == args[at + 2]) {
        offset += delta;
      }
    }
    return local - offset;
  }

  @Test
  @DisplayName("steps set by hand: each threshold and a microsecond either side, two windows that "
      + "touch, and steps to spare at the greatest local time")
  void stepsByHand() {
    long greatest = Long.MAX_VALUE - VarkaBatchArgs.MAX_OFFSET_MICROS;
    long never = VarkaBatchArgs.NEVER;
    long[] near = {3_999, 4_000, 4_999, 5_000, 5_001, 5_999, 6_000, 18_999, 19_000, 19_999, 20_000,
        20_001, greatest, -greatest};
    // Of each step: the end of the window, its start, the offset after it, what it changes.
    long[][][] cases = {
        // A gap, then an overlap.
        {{5_000, 4_000, 2_000, 1_000}, {20_000, 19_000, 1_000, -1_000}},
        // Two gaps, the second from the end of the first.
        {{5_000, 4_000, 2_000, 1_000}, {6_000, 5_000, 3_000, 1_000}},
        {{5_000, 4_000, 2_000, 1_000}, {never, never, 0, 0}},
        {{never, never, 0, 0}, {never, never, 0, 0}}};
    for (Zoned root : NODES) {
      for (VarkaEmitOptions options : written(ZoneForm.STEPS_2)) {
        try (Kernel kernel = Kernel.of(root, options)) {
          for (long[][] windows : cases) {
            var args = new ArrayList<Long>(List.of(1_000L));
            for (long[] w : windows) {
              boolean gap = w[3] > 0;
              args.add(w[0]);
              if (root == GAP_END) {
                args.add(gap ? w[1] : w[0]);
              } else if (root == KEPT) {
                args.add(gap ? w[0] : w[1]);
                args.add(w[2]);
              }
              args.add(w[3]);
            }
            long[] program = args.stream().mapToLong(Long::longValue).toArray();
            for (long keep : new long[] {
                1_000, 2_000, 3_000, 0, Long.MIN_VALUE, Long.MAX_VALUE}) {
              Long[] local = Arrays.stream(near).boxed().toArray(Long[]::new);
              Long[] kept = new Long[local.length];
              Arrays.fill(kept, keep);
              Long[] got = root == KEPT
                  ? VarkaLocalLineKernels.run(kernel.loaded().kernel(), program, local, kept)
                  : VarkaLocalLineKernels.run(
                      kernel.loaded().kernel(), program, new Long[][] {local});
              for (int i = 0; i < local.length; i++) {
                assertEquals(instant(root, program, local[i], keep), got[i],
                    root + ", " + step(options) + ", " + args + ", local " + local[i] + ", kept "
                        + keep);
              }
            }
          }
        }
      }
    }
    // The rules apart, where the scalar reading above could be wrong as the kernel is.
    long[] touching = {1_000, 5_000, 4_000, 1_000, 6_000, 5_000, 1_000};
    for (long local : new long[] {4_000, 4_999, 5_000, 5_999, 6_000}) {
      assertEquals(3_000, instant(GAP_END, touching, local, 0));
    }
  }

  @Test
  @DisplayName("kernels of two, four and eight lanes give the same rows")
  void laneCounts() {
    var year = new ZoneYear(LOS_ANGELES, 2021);
    Long[] local = mixed(year.localTimes());
    Long[] kept = offsets(local, year.windows());
    for (Zoned root : NODES) {
      for (VarkaEmitOptions options : forms()) {
        for (int lanes : new int[] {2, 4, 8}) {
          try (Kernel kernel = Kernel.of(root, options.withLanesOverride(lanes))) {
            assertEquals(options.zoneForm() != ZoneForm.ONE,
                kernel.check(year.zone(), local, kept));
          }
        }
      }
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("the loops with steps have this many lane calls, and no mask call")
  void theStepLoopsSize() {
    // Beside each count, a load for each column and a store.
    record Pin(Zoned root, boolean mask, int two, int eight) {}
    for (Pin pin : List.of(new Pin(EARLIER, true, 6 + 2, 18 + 2),
        new Pin(GAP_END, true, 11 + 2, 35 + 2), new Pin(KEPT, true, 13 + 3, 37 + 3),
        new Pin(EARLIER, false, 10 + 2, 34 + 2), new Pin(GAP_END, false, 17 + 2, 53 + 2),
        new Pin(KEPT, false, 27 + 3, 75 + 3))) {
      for (VarkaEmitOptions options : forms()) {
        if (options.zoneForm() == ZoneForm.ONE || options.zoneStepMask() != pin.mask()) {
          continue;
        }
        byte[] bytes = VarkaEmitterFixtures.emit(List.of(pin.root()), pin.root() == KEPT ? 2 : 1, 0,
            options.withLanesOverride(8)).bytes();
        assertEquals(options.zoneForm() == ZoneForm.STEPS_2 ? pin.two() : pin.eight(),
            VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
                "jdk.incubator.vector.LongVector"), pin.toString());
        assertEquals(0, VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
            "jdk.incubator.vector.VectorMask"), pin.toString());
      }
    }
  }
}
