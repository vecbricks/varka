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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.IntPredicate;
import java.util.function.IntToLongFunction;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WideMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * The layout of a kernel's batch arguments ({@link VarkaBatchArgs}) and the {@link ToLocal}
 * kernels that read them, each argument set by hand: the literals stay where they are, each time
 * zone node reads its own run after them, and a kernel adds the offset it is given.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaBatchArgsSuite {

  private static final long HOUR = 3600L * 1_000_000L;

  private static final ColumnRef COL = new ColumnRef(0, LaneType.LONG);

  /** The rows of a batch that are null: none, some, all. */
  private static final List<IntPredicate> NULLS = List.of(i -> false, i -> i % 3 == 1, i -> true);

  /** Row {@code i}'s instant: both signs, and more than an int holds. */
  private static long instant(int i) {
    return (i - 40) * 86_399_999_983L;
  }

  /** The kernels of one offset, whose program is that offset alone. */
  private static final VarkaEmitOptions ONE = VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.ONE);

  /** {@link #run(VarkaEmitOptions, List, int, int[], long[], int, IntPredicate,
   * IntToLongFunction)} of the one-offset kernel over {@link #instant}. */
  private static List<long[]> run(List<VarkaVectorIR> roots, int numLiterals, int[] ints,
      long[] longs, int n, IntPredicate isNull) {
    return run(ONE, roots, numLiterals, ints, longs, n, isNull, VarkaBatchArgsSuite::instant);
  }

  /**
   * Runs the kernel of {@code roots} over one long column of the {@code n} instants that
   * {@code value} gives, and returns each output's rows, an int output's widened. A row is
   * asserted valid exactly where the column is.
   */
  private static List<long[]> run(VarkaEmitOptions options, List<VarkaVectorIR> roots,
      int numLiterals, int[] ints, long[] longs, int n, IntPredicate isNull,
      IntToLongFunction value) {
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(roots, 1, numLiterals, options));
    try (Arena arena = Arena.ofConfined()) {
      var in = VarkaEmitterFixtures.makeLongInput(arena, n, isNull, value, true);
      var outs = new ArrayList<VarkaEmitterFixtures.Output>();
      for (VarkaVectorIR root : roots) {
        outs.add(root.laneType() == LaneType.LONG ? VarkaEmitterFixtures.makeLongOutput(arena, n)
            : VarkaEmitterFixtures.makeOutput(arena, n, -1));
      }
      int status = loaded.kernel().run(new long[] {in.data().address()},
          new long[] {in.validityAddress(n)}, new int[] {in.nullCount()},
          outs.stream().mapToLong(o -> o.data().address()).toArray(),
          outs.stream().mapToLong(o -> o.validity().address()).toArray(), ints, longs, n,
          VarkaEmitterTestSupport.scratch(loaded.kernel(), n));
      assertEquals(0, status, "the kernel declined a batch it computes");
      var rows = new ArrayList<long[]>();
      for (int o = 0; o < outs.size(); o++) {
        var out = outs.get(o);
        boolean wide = roots.get(o).laneType() == LaneType.LONG;
        long[] got = new long[n];
        for (int i = 0; i < n; i++) {
          boolean valid = (out.validity().get(ValueLayout.JAVA_BYTE, i / 8L) >> (i % 8) & 1) != 0;
          assertEquals(!isNull.test(i), valid, "validity of output " + o + ", row " + i);
          got[i] = wide ? out.data().get(ValueLayout.JAVA_LONG, i * 8L)
              : out.data().get(ValueLayout.JAVA_INT, i * 4L);
        }
        rows.add(got);
      }
      return rows;
    } finally {
      loaded.loader().release();
    }
  }

  /** Asserts {@code got}'s live rows are {@code want}'s. */
  private static void assertRows(IntToLongFunction want, long[] got,
      IntPredicate isNull, String context) {
    int[] live = IntStream.range(0, got.length).filter(isNull.negate()).toArray();
    assertArrayEquals(IntStream.of(live).mapToLong(want).toArray(),
        IntStream.of(live).mapToLong(i -> got[i]).toArray(), context + " of " + got.length);
  }

  @Test
  @DisplayName("zone nodes get programs in output order, from the count of the literals on")
  void layoutFollowsTheOutputs() {
    var second = new ToLocal(COL, 1);
    var first = new ToLocal(new ColumnRef(1, LaneType.LONG), 0);
    // Under another node, so the walk has to go down to it.
    var under = new BitOp(BitOpKind.AND, second, new LiteralSlot(0, LaneType.LONG));
    List<VarkaVectorIR> outputs = List.of(under, first);
    assertEquals(List.of(new Program(second, 3, 1), new Program(first, 4, 1)),
        VarkaBatchArgs.layout(outputs, 3, ONE));
    assertEquals(2, VarkaBatchArgs.zonesNeeded(outputs));
    long[] args = VarkaBatchArgs.argsLength(new long[] {7L}, 3,
        VarkaBatchArgs.layout(outputs, 3, ONE));
    assertArrayEquals(new long[] {7L, 0L, 0L, 0L, 0L}, args);
  }

  @Test
  @DisplayName("one zone node under two outputs gets one program")
  void sharedNodeHasOneProgram() {
    // Two equal nodes, not one object: a node's identity is its value.
    List<VarkaVectorIR> outputs =
        List.of(new ToLocal(COL, 0), new NarrowLane(new ToLocal(COL, 0)));
    assertEquals(List.of(new Program(new ToLocal(COL, 0), 0, 1)),
        VarkaBatchArgs.layout(outputs, 0, ONE));
  }

  @Test
  @DisplayName("a kernel with no zone node has no program and keeps its argument array")
  void noZoneNoProgram() {
    List<Program> none = VarkaBatchArgs.layout(List.of(COL), 1, ONE);
    assertEquals(List.of(), none);
    long[] literals = {5L};
    assertSame(literals, VarkaBatchArgs.argsLength(literals, 1, none));
    assertEquals(0, VarkaBatchArgs.zonesNeeded(List.of(COL)));
  }

  @Test
  @DisplayName("a local time refuses an int operand, a condition and a negative zone")
  void theRecordRefuses() {
    assertThrows(IllegalArgumentException.class, () -> new ToLocal(new ColumnRef(0), 0));
    assertThrows(IllegalArgumentException.class,
        () -> new ToLocal(new Compare(CompareOp.LT, COL, COL), 0));
    assertThrows(IllegalArgumentException.class, () -> new ToLocal(COL, -1));
  }

  @Test
  @DisplayName("a local time's text parses back to it, and its zone is in its text and hash")
  void canonicalText() {
    var node = new ToLocal(COL, 12);
    assertEquals("(toLocal:12 col:0:long)", VarkaVectorIR.canonical(node));
    assertEquals(node, VarkaCanonicalIr.parse(VarkaVectorIR.canonical(node)));
    assertNotEquals(node.hashCode(), new ToLocal(COL, 11).hashCode());
  }

  @Test
  @DisplayName("a kernel adds the batch's offset to every instant, at every length")
  void addsTheOffset() {
    var root = new ToLocal(COL, 0);
    long base = 5 * HOUR + HOUR / 2;
    for (int n : VarkaEmitterFixtures.LENGTHS) {
      for (IntPredicate isNull : NULLS) {
        long[] got = run(List.of(root), 0, new int[0], new long[] {base}, n, isNull).get(0);
        assertRows(i -> instant(i) + base, got, isNull, "in + base");
        // The reference's answer in the zone of that offset.
        assertRows(i -> VarkaReference.mixedValue(root, new long[] {instant(i)},
            new boolean[] {false}, new int[0], new long[0], null, List.of("+05:30"))
            .getAsLong(), got, isNull, "the reference");
      }
    }
  }

  @Test
  @DisplayName("a kernel reads its literal at 0 and the offset after it")
  void theOffsetFollowsTheLiteral() {
    var root = new BitOp(BitOpKind.AND, new ToLocal(COL, 0), new LiteralSlot(0, LaneType.LONG));
    long mask = 0xFFFF_FFFFL;
    for (IntPredicate isNull : NULLS) {
      long[] got = run(List.of(root), 1, new int[0], new long[] {mask, -8 * HOUR}, 1001, isNull)
          .get(0);
      assertRows(i -> (instant(i) - 8 * HOUR) & mask, got, isNull, "a masked local time");
    }
  }

  @Test
  @DisplayName("two zones over one column each read their own offset")
  void twoZones() {
    List<VarkaVectorIR> roots = List.of(new ToLocal(COL, 1), new ToLocal(COL, 0));
    for (IntPredicate isNull : NULLS) {
      List<long[]> got = run(roots, 0, new int[0], new long[] {HOUR, -3 * HOUR}, 1001, isNull);
      assertRows(i -> instant(i) + HOUR, got.get(0), isNull, "the first program");
      assertRows(i -> instant(i) - 3 * HOUR, got.get(1), isNull, "the second program");
    }
  }

  @Test
  @DisplayName("an int output over a local time reads the same argument")
  void narrowingRoot() {
    var root = new NarrowLane(new ToLocal(COL, 0));
    for (IntPredicate isNull : NULLS) {
      long[] got = run(List.of(root), 0, new int[0], new long[] {HOUR}, 1001, isNull).get(0);
      assertRows(i -> (int) (instant(i) + HOUR), got, isNull, "a narrowed local time");
    }
  }

  @Test
  @DisplayName("beside an int literal the offset follows both literal tables, the long one padded")
  void theOffsetFollowsBothTables() {
    var narrowed = new NarrowLane(new ToLocal(COL, 0));
    var sum = new IntArith(IntOp.ADD, Overflow.WRAP, new NarrowLane(COL), new LiteralSlot(0));
    List<VarkaVectorIR> roots = List.of(narrowed, sum);
    long[] args = VarkaBatchArgs.argsLength(new long[0], 1, VarkaBatchArgs.layout(roots, 1, ONE));
    assertEquals(2, args.length);
    // A kernel that read the padding would answer with this.
    args[0] = 77L;
    args[1] = HOUR;
    for (IntPredicate isNull : NULLS) {
      List<long[]> got = run(roots, 1, new int[] {9}, args, 1001, isNull);
      assertRows(i -> (int) (instant(i) + HOUR), got.get(0), isNull, "a narrowed local time");
      assertRows(i -> (int) instant(i) + 9, got.get(1), isNull, "the int output beside it");
    }
  }

  @Test
  @DisplayName("a local time over a value with no range rule is refused by name, over a sum it"
      + " is not")
  void computedOperandIsRefused() {
    var xor = new BitOp(BitOpKind.XOR, COL, COL);
    assertEquals(-1, VarkaBatchArgs.operandColumn(new ToLocal(xor, 0)));
    var refusal =
        VarkaKernelPlan.of(List.of(new ToLocal(xor, 0)), VarkaMatrixRuns.BASE).refusal();
    assertEquals(Optional.of(new VarkaKernelPlan.Refusal(VarkaKernelPlan.Kind.ZONE_OPERAND,
        VarkaKernelPlan.ZONE_OPERAND_REASON)), refusal);
    var guarded = new ToLocal(
        new GuardedRange(new ColumnRef(2, LaneType.LONG), -HOUR, HOUR), 0);
    assertEquals(2, VarkaBatchArgs.operandColumn(guarded));
    var sum = new ToLocal(
        new IntArith(IntOp.ADD, Overflow.WRAP, COL, new ColumnRef(1, LaneType.LONG)), 0);
    assertTrue(VarkaKernelPlan.of(List.of(sum), VarkaMatrixRuns.BASE).refusal().isEmpty());
    assertTrue(VarkaKernelPlan.of(List.of(guarded), VarkaMatrixRuns.BASE).refusal().isEmpty());
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("the loop of a local time is a load, an add and a store, in 133 bytes")
  void theLoopsSize() {
    byte[] bytes = VarkaEmitterFixtures.emit(List.of(new ToLocal(COL, 0)), 1, 0,
        ONE.withLanesOverride(8)).bytes();
    assertEquals(3, VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
        "jdk.incubator.vector.LongVector"));
    assertEquals(133, VarkaEmitterTestSupport.codeSize(bytes, "loopDense0"));
  }

  /** The ways to write a step: the two values of {@code zoneStep}, and with no mask. */
  private enum Written {
    BLEND, MASKED_ADD, NO_MASK;

    /** The options of {@code form} with its steps written so. */
    VarkaEmitOptions steps(ZoneForm form) {
      var options = VarkaMatrixRuns.BASE.withZoneForm(form);
      return switch (this) {
        case BLEND -> options.withZoneStepMask(true).withZoneStep(ZoneStep.BLEND);
        case MASKED_ADD -> options.withZoneStepMask(true).withZoneStep(ZoneStep.MASKED_ADD);
        case NO_MASK -> options.withZoneStepMask(false);
      };
    }
  }

  /**
   * A program of {@code form} with {@code changes} of its steps used: a first offset of an hour,
   * and changes a day apart from {@link #FIRST_CHANGE} on, whose differences are of both signs and
   * all distinct, so that a step left out, taken twice or taken for another shows.
   */
  private static long[] program(ZoneForm form, int changes) {
    var node = new ToLocal(COL, 0);
    long[] args = new long[VarkaBatchArgs.count(node, form)];
    VarkaBatchArgs.neutral(new Program(node, 0, args.length), args);
    args[0] = HOUR;
    for (int i = 0; i < changes; i++) {
      args[1 + 2 * i] = FIRST_CHANGE + i * 24 * HOUR;
      args[2 + 2 * i] = (i % 2 == 0 ? 1 : -1) * (HOUR + i * 60_000_000L);
    }
    return args;
  }

  private static final long FIRST_CHANGE = -30 * HOUR;

  /** The local time of {@code instant} by {@code args}, read as the layout says. */
  private static long local(long instant, long[] args) {
    long local = instant + args[0];
    for (int at = 1; at < args.length; at += 2) {
      local += instant >= args[at] ? args[at + 1] : 0;
    }
    return local;
  }

  @Test
  @DisplayName("a program is 1, 5 or 17 arguments long by its form, and the next starts after it")
  void theFormSizesTheProgram() {
    var first = new ToLocal(COL, 0);
    var second = new ToLocal(COL, 1);
    int[] counts = {1, 5, 17};
    for (ZoneForm form : VarkaZoneLadderSuite.STEP_FORMS) {
      int count = counts[form.ordinal()];
      assertEquals(List.of(new Program(first, 2, count), new Program(second, 2 + count, count)),
          VarkaBatchArgs.layout(List.of(first, second), 2,
              VarkaMatrixRuns.BASE.withZoneForm(form)), form.name());
    }
    long[] args = {7L, 7L, 7L, 7L, 7L, 7L, 7L};
    VarkaBatchArgs.neutral(new Program(first, 1, 5), args);
    assertArrayEquals(
        new long[] {7L, 0L, VarkaBatchArgs.NEVER, 0L, VarkaBatchArgs.NEVER, 0L, 7L}, args);
  }

  @Test
  @DisplayName("a kernel with steps adds every change an instant has reached, in every form")
  void addsTheStepsReached() {
    var root = new ToLocal(COL, 0);
    for (ZoneForm form : List.of(ZoneForm.STEPS_2, ZoneForm.STEPS_8)) {
      for (int changes : new int[] {1, form.steps()}) {
        long[] args = program(form, changes);
        // Rows of one change after another, each just before it, at it and just after it.
        IntToLongFunction value = i -> args[1 + 2 * (i / 3 % changes)] + i % 3 - 1;
        for (Written step : Written.values()) {
          for (int n : VarkaEmitterFixtures.LENGTHS) {
            for (IntPredicate isNull : NULLS) {
              long[] got = run(step.steps(form), List.of(root), 0, new int[0], args, n, isNull,
                  value).get(0);
              assertRows(i -> local(value.applyAsLong(i), args), got, isNull,
                  form + ", " + step + ", " + changes + " changes");
            }
          }
        }
      }
    }
  }

  @Test
  @DisplayName("a kernel over a column plus a literal compares the sum with each change")
  void stepsCompareTheSum() {
    var root = new ToLocal(
        new IntArith(IntOp.ADD, Overflow.WRAP, COL, new LiteralSlot(0, LaneType.LONG)), 0);
    long offset = 5 * HOUR;
    for (ZoneForm form : List.of(ZoneForm.STEPS_2, ZoneForm.STEPS_8)) {
      long[] program = program(form, form.steps());
      long[] args = new long[1 + program.length];
      args[0] = offset;
      System.arraycopy(program, 0, args, 1, program.length);
      // Each row's sum is just before a change, at it or just after it; its column is not.
      IntToLongFunction value = i -> program[1 + 2 * (i / 3 % form.steps())] + i % 3 - 1 - offset;
      for (Written step : Written.values()) {
        for (IntPredicate isNull : NULLS) {
          long[] got = run(step.steps(form), List.of(root), 1, new int[0], args, 1001, isNull,
              value).get(0);
          assertRows(i -> local(value.applyAsLong(i) + offset, program), got, isNull,
              form + ", " + step);
        }
      }
    }
  }

  @Test
  @DisplayName("a local time over a CASE whose condition holds a 128-bit product reads its offset")
  void operandRebuiltByTheLowering() {
    // The emitter lowers the product to primitive nodes, and so rebuilds the zone node over it.
    var large = new Compare(CompareOp.GT, new WideMul(COL, COL, Word.HIGH, false),
        new LiteralSlot(0, LaneType.LONG));
    var later = new IntArith(IntOp.ADD, Overflow.WRAP, COL, new LiteralSlot(1, LaneType.LONG));
    var root = new ToLocal(new IfElse(large, COL, later), 0);
    long limit = 1000;
    for (IntPredicate isNull : NULLS) {
      long[] got = run(List.of(root), 2, new int[0], new long[] {limit, HOUR, -8 * HOUR}, 1001,
          isNull).get(0);
      assertRows(i -> {
        long v = instant(i);
        return (Math.multiplyHigh(v, v) > limit ? v : v + HOUR) - 8 * HOUR;
      }, got, isNull, "a local time over a choice");
    }
  }

  @Test
  @DisplayName("steps to spare change no row, up to the greatest instant a caller lets through")
  void sparesAddNothing() {
    long greatest = Long.MAX_VALUE - VarkaBatchArgs.MAX_OFFSET_MICROS;
    IntToLongFunction value = i -> i % 2 == 0 ? greatest - i : -greatest + i;
    for (ZoneForm form : List.of(ZoneForm.STEPS_2, ZoneForm.STEPS_8)) {
      long[] args = program(form, 0);
      for (Written step : Written.values()) {
        for (IntPredicate isNull : NULLS) {
          long[] got = run(step.steps(form), List.of(new ToLocal(COL, 0)), 0, new int[0], args,
              1001, isNull, value).get(0);
          assertRows(i -> value.applyAsLong(i) + HOUR, got, isNull, form + ", " + step);
        }
      }
    }
  }

  @Test
  @DisplayName("a step with no mask is right over the widest span a caller lets through, and wrong "
      + "two microseconds past it")
  void theWidestSpan() {
    record Span(long least, long greatest, boolean exact) {}
    long half = 1L << 62;
    long delta = -2 * HOUR;
    for (Span span : List.of(new Span(-half, half - 1, true), new Span(-half - 1, half, false))) {
      // The change is at the greatest instant, so the least one is as far from it as can be.
      long[] args = {HOUR, span.greatest(), delta, VarkaBatchArgs.NEVER, 0};
      long[] got = run(Written.NO_MASK.steps(ZoneForm.STEPS_2), List.of(new ToLocal(COL, 0)), 0,
          new int[0], args, 64, i -> false, i -> i % 2 == 0 ? span.least() : span.greatest())
          .get(0);
      assertRows(i -> i % 2 == 0 ? span.least() + HOUR + (span.exact() ? 0 : delta)
          : span.greatest() + HOUR + delta, got, i -> false, span.toString());
    }
  }

  @Test
  @DisplayName("two zones with steps, after a literal, each read their own program")
  void twoZonesWithSteps() {
    // The second program holds other changes, and an int output reads it.
    long mask = 0xFFFF_FFFF_FFFFL;
    List<VarkaVectorIR> roots = List.of(
        new BitOp(BitOpKind.AND, new ToLocal(COL, 1), new LiteralSlot(0, LaneType.LONG)),
        new NarrowLane(new ToLocal(COL, 0)));
    long[] first = program(ZoneForm.STEPS_2, 2);
    long[] second = {-3 * HOUR, 5 * HOUR, 2 * HOUR, 700 * HOUR, -HOUR};
    long[] args = new long[11];
    args[0] = mask;
    System.arraycopy(first, 0, args, 1, 5);
    System.arraycopy(second, 0, args, 6, 5);
    for (Written step : Written.values()) {
      for (IntPredicate isNull : NULLS) {
        List<long[]> got = run(step.steps(ZoneForm.STEPS_2), roots, 1, new int[0], args, 1001,
            isNull, VarkaBatchArgsSuite::instant);
        assertRows(i -> local(instant(i), first) & mask, got.get(0), isNull, "first, " + step);
        assertRows(i -> (int) local(instant(i), second), got.get(1), isNull, "second, " + step);
      }
    }
  }

  @Test
  @DisplayName("the literals of a kernel stay in their slots under every form, before all programs")
  void literalsKeepTheirSlots() {
    long[] literals = {0x0F0F_0F0F_0F0FL, 0x3333_5555_7777L, 0x7FFF_0000_FFFFL};
    // Each output reads the literal of its own position, from the last slot to the first.
    var plain = new ArrayList<VarkaVectorIR>();
    var zoned = new ArrayList<VarkaVectorIR>();
    for (int j = literals.length - 1; j >= 0; j--) {
      var literal = new LiteralSlot(j, LaneType.LONG);
      plain.add(new BitOp(BitOpKind.XOR, COL, literal));
      zoned.add(new BitOp(BitOpKind.XOR, new ToLocal(COL, j), literal));
    }
    for (IntPredicate isNull : NULLS) {
      List<long[]> got = run(plain, literals.length, new int[0], literals, 1001, isNull);
      for (int o = 0; o < got.size(); o++) {
        long literal = literals[literals.length - 1 - o];
        assertRows(i -> instant(i) ^ literal, got.get(o), isNull, "no zone, output " + o);
      }
    }
    for (ZoneForm form : List.of(ZoneForm.ONE, ZoneForm.STEPS_2, ZoneForm.STEPS_8)) {
      VarkaEmitOptions options = VarkaMatrixRuns.BASE.withZoneForm(form);
      List<Program> programs = VarkaBatchArgs.layout(zoned, literals.length, options);
      long[] args = VarkaBatchArgs.argsLength(literals, literals.length, programs);
      var own = new ArrayList<long[]>();
      for (int p = 0; p < programs.size(); p++) {
        long[] program = program(form, Math.min(p, form.steps()));
        program[0] = (p + 1) * HOUR;
        System.arraycopy(program, 0, args, programs.get(p).first(), program.length);
        own.add(program);
      }
      assertArrayEquals(literals, Arrays.copyOf(args, literals.length), form.name());
      for (IntPredicate isNull : NULLS) {
        List<long[]> got = run(options, zoned, literals.length, new int[0], args, 1001, isNull,
            VarkaBatchArgsSuite::instant);
        for (int o = 0; o < got.size(); o++) {
          long literal = literals[literals.length - 1 - o];
          long[] program = own.get(o);
          assertRows(i -> local(instant(i), program) ^ literal, got.get(o), isNull,
              form + ", output " + o);
        }
      }
    }
  }

  @Test
  @DisplayName("each form has a shape key of its own, and the default's is the plain one")
  void eachFormHasItsKey() {
    var keys = new HashSet<String>();
    for (ZoneForm form : ZoneForm.values()) {
      for (Written step : Written.values()) {
        keys.add(step.steps(form).canonical());
      }
    }
    assertEquals(ZoneForm.values().length * Written.values().length, keys.size());
    assertEquals("", VarkaEmitOptions.DEFAULTS.withZoneForm(ZoneForm.LADDER)
        .withZoneStep(ZoneStep.BLEND).withZoneStepMask(true).canonical());
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("the loops with steps are this long, with two lane calls a masked step, four a step "
      + "with no mask, and no call on a mask")
  void theStepLoopsSize() {
    record Pin(ZoneForm form, Written step, int calls, int bytes) {}
    for (Pin pin : List.of(
        new Pin(ZoneForm.STEPS_2, Written.BLEND, 8, 202),
        new Pin(ZoneForm.STEPS_8, Written.BLEND, 20, 393),
        new Pin(ZoneForm.STEPS_2, Written.MASKED_ADD, 7, 190),
        new Pin(ZoneForm.STEPS_8, Written.MASKED_ADD, 19, 363),
        new Pin(ZoneForm.STEPS_2, Written.NO_MASK, 12, 214),
        new Pin(ZoneForm.STEPS_8, Written.NO_MASK, 36, 441))) {
      byte[] bytes = VarkaEmitterFixtures.emit(List.of(new ToLocal(COL, 0)), 1, 0,
          pin.step().steps(pin.form()).withLanesOverride(8)).bytes();
      assertEquals(pin.calls(), VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
          "jdk.incubator.vector.LongVector"), pin.toString());
      assertEquals(0, VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
          "jdk.incubator.vector.VectorMask"), pin.toString());
      assertEquals(pin.bytes(), VarkaEmitterTestSupport.codeSize(bytes, "loopDense0"),
          pin.toString());
    }
  }
}
