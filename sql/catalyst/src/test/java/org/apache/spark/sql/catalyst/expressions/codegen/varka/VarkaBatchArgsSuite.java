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
import java.util.List;
import java.util.Optional;
import java.util.function.IntPredicate;
import java.util.function.IntToLongFunction;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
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

  /**
   * Runs the kernel of {@code roots} over one long column of {@code n} instants, and returns each
   * output's rows, an int output's widened. A row is asserted valid exactly where the column is.
   */
  private static List<long[]> run(List<VarkaVectorIR> roots, int numLiterals, int[] ints,
      long[] longs, int n, IntPredicate isNull) {
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(roots, 1, numLiterals, VarkaMatrixRuns.BASE));
    try (Arena arena = Arena.ofConfined()) {
      var in = VarkaEmitterFixtures.makeLongInput(
          arena, n, isNull, VarkaBatchArgsSuite::instant, true);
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
        VarkaBatchArgs.layout(outputs, 3));
    assertEquals(2, VarkaBatchArgs.zonesNeeded(outputs));
    long[] args = VarkaBatchArgs.argsLength(new long[] {7L}, 3, VarkaBatchArgs.layout(outputs, 3));
    assertArrayEquals(new long[] {7L, 0L, 0L, 0L, 0L}, args);
  }

  @Test
  @DisplayName("one zone node under two outputs gets one program")
  void aSharedNodeHasOneProgram() {
    // Two equal nodes, not one object: a node's identity is its value.
    List<VarkaVectorIR> outputs =
        List.of(new ToLocal(COL, 0), new NarrowLane(new ToLocal(COL, 0)));
    assertEquals(List.of(new Program(new ToLocal(COL, 0), 0, 1)),
        VarkaBatchArgs.layout(outputs, 0));
  }

  @Test
  @DisplayName("a kernel with no zone node has no program and keeps its argument array")
  void noZoneNoProgram() {
    List<Program> none = VarkaBatchArgs.layout(List.of(COL), 1);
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
  void aNarrowingRoot() {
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
    long[] args = VarkaBatchArgs.argsLength(new long[0], 1, VarkaBatchArgs.layout(roots, 1));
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
  @DisplayName("a local time over a computed value is refused by name, over a column it is not")
  void aComputedOperandIsRefused() {
    var sum = new IntArith(IntOp.ADD, Overflow.WRAP, COL, COL);
    assertEquals(-1, VarkaBatchArgs.operandColumn(new ToLocal(sum, 0)));
    var refusal = VarkaKernelPlan.of(List.of(new ToLocal(sum, 0)), VarkaMatrixRuns.BASE).refusal();
    assertEquals(Optional.of(new VarkaKernelPlan.Refusal(VarkaKernelPlan.Kind.ZONE_OPERAND,
        VarkaKernelPlan.ZONE_OPERAND_REASON)), refusal);
    var guarded = new ToLocal(
        new GuardedRange(new ColumnRef(2, LaneType.LONG), -HOUR, HOUR), 0);
    assertEquals(2, VarkaBatchArgs.operandColumn(guarded));
    assertTrue(VarkaKernelPlan.of(List.of(guarded), VarkaMatrixRuns.BASE).refusal().isEmpty());
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("the loop of a local time is a load, an add and a store, in 133 bytes")
  void theLoopsSize() {
    byte[] bytes = VarkaEmitterFixtures.emit(List.of(new ToLocal(COL, 0)), 1, 0,
        VarkaMatrixRuns.BASE.withLanesOverride(8)).bytes();
    assertEquals(3, VarkaEmitterTestSupport.invocationCount(bytes, "loopDense0",
        "jdk.incubator.vector.LongVector"));
    assertEquals(133, VarkaEmitterTestSupport.codeSize(bytes, "loopDense0"));
  }
}
