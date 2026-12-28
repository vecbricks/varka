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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.IntPredicate;

import jdk.incubator.vector.DoubleVector;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.TableLookupForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.WordConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.TableLookup;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * {@code TableLookup} (VARKA-772): a double read from a constant table at a per-lane index,
 * lowered to the Vector API's gather or to one scalar load a lane, both held to the table read in
 * Java, bit for bit, at every lane count the host runs, with the first and the last index among
 * the rows, a null row whose data is out of range, and a planted wrong table the same comparison
 * must catch.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaTableLookupSuite {

  private static final String DOUBLE_VECTOR = Type.getInternalName(DoubleVector.class);

  private static final ColumnRef BITS = new ColumnRef(0, LaneType.LONG);

  /** Entries that tell their index and a few bit patterns a double compare would merge. */
  private static double[] table(int size) {
    double[] t = new double[size];
    for (int i = 0; i < size; i++) {
      t[i] = 1.0 + i * 0.37;
    }
    if (size > 3) {
      t[1] = -0.0;
      t[2] = Double.longBitsToDouble(0x7ff8000000000123L);
    }
    return t;
  }

  /** The index in {@code [0, size)}, in range on every lane: the narrowed AND of the bits. */
  private static VarkaVectorIR masked(int mask) {
    return new NarrowLane(new BitOp(BitOpKind.AND, BITS, new WordConst(mask)));
  }

  /** The index guarded to {@code [0, size)}: a live lane outside it declines the batch. */
  private static VarkaVectorIR guarded(int size) {
    return new GuardedRange(new NarrowLane(BITS), 0, size - 1);
  }

  private static VarkaEmitOptions options(TableLookupForm form, int lanes) {
    return VarkaMatrixRuns.BASE.withTableLookup(form).withLanesOverride(lanes);
  }

  /**
   * Whether {@code options} can emit {@code form}. The per-lane loads are unrolled over a baked
   * lane count, which {@code validityByWidth} off leaves unbaked, so the emit refuses a kernel
   * forced to them there, by design and as it does a per-lane math call; the refusal is
   * asserted here, and the caller checks the form only where it is emitted. The gather and AUTO
   * (which takes the gather where no lane count is baked) are emitted at every width.
   */
  private static boolean emits(TableLookupForm form, VarkaEmitOptions options) {
    if (form != TableLookupForm.LANES || Lane.emitLanes(options, Lane.DOUBLE) != 0) {
      return true;
    }
    var e = assertThrows(IllegalArgumentException.class, () -> VarkaEmitterFixtures.emit(
        List.of(TableLookup.of(masked(15), table(16))), 1, 0, options));
    assertTrue(e.getMessage().contains(VarkaKernelPlan.NO_BAKED_LANES_FOR_A_LOOKUP),
        e.getMessage());
    return false;
  }

  /** The lane counts of 64-bit species this host has: 2, 4 and 8 up to its widest vector. */
  private static List<Integer> lanes() {
    var out = new ArrayList<Integer>();
    for (int l = 2; l <= DoubleVector.SPECIES_MAX.length(); l *= 2) {
      out.add(l);
    }
    return out;
  }

  /** What a run gives: the status and each row's bits, or null for a null row. */
  private record Result(int status, Long[] bits) {}

  private static Result run(VarkaVectorIR root, VarkaEmitOptions options, long[] values,
      IntPredicate isNull) {
    var emitted = VarkaEmitterFixtures.emit(List.of(root), 1, 0, options);
    var loaded = VarkaEmitterFixtures.load(emitted);
    try (Arena arena = Arena.ofConfined()) {
      int n = values.length;
      var in = VarkaEmitterFixtures.makeLongInput(arena, n, isNull, i -> values[i], false);
      var out = VarkaEmitterFixtures.makeLongOutput(arena, n);
      int status = loaded.kernel().run(new long[] {in.data().address()},
          new long[] {in.validityAddress(n)}, new int[] {in.nullCount()},
          new long[] {out.data().address()}, new long[] {out.validity().address()},
          new int[0], new long[0], n, VarkaEmitterTestSupport.scratch(loaded.kernel(), n));
      var bits = new Long[n];
      for (int i = 0; i < n; i++) {
        boolean valid = (out.validity().get(ValueLayout.JAVA_BYTE, i / 8L) & (1 << (i % 8))) != 0;
        bits[i] = valid ? out.data().get(ValueLayout.JAVA_LONG, i * 8L) : null;
      }
      return new Result(status, bits);
    } finally {
      loaded.loader().release();
    }
  }

  /** The table read in Java: the oracle. A row is null where the input is. */
  private static Long[] expected(double[] table, long[] values, IntPredicate isNull,
      java.util.function.LongToIntFunction index) {
    var out = new Long[values.length];
    for (int i = 0; i < out.length; i++) {
      out[i] = isNull.test(i) ? null
          : Double.doubleToRawLongBits(table[index.applyAsInt(values[i])]);
    }
    return out;
  }

  /** Rows with every index, the first and the last twice, and random bits above the low word. */
  private static long[] rows(int size, int n, long seed) {
    var rnd = new SplittableRandom(seed);
    long[] v = new long[n];
    for (int i = 0; i < n; i++) {
      int index = i < size ? i : i % 3 == 0 ? 0 : i % 3 == 1 ? size - 1 : rnd.nextInt(size);
      v[i] = (rnd.nextLong() << 32) | index;
    }
    return v;
  }

  @Test
  @DisplayName("both forms and AUTO read the table's bits at every lane count, the first and the "
      + "last index included")
  void bothFormsReadTheTable() {
    double[] t = table(16);
    var root = TableLookup.of(masked(15), t);
    long[] values = rows(16, 37, 7L);
    Long[] want = expected(t, values, i -> false, v -> (int) (v & 15));
    for (int lanes : lanes()) {
      for (var form : TableLookupForm.values()) {
        if (!emits(form, options(form, lanes))) {
          continue;
        }
        var got = run(root, options(form, lanes), values, i -> false);
        assertEquals(0, got.status(), form + " at " + lanes + " lanes");
        assertArrayEquals(want, got.bits(), form + " at " + lanes + " lanes");
      }
    }
  }

  @Test
  @DisplayName("the gather's class calls fromArray and the per-lane form's does not")
  void formsAreLoweredDifferently() {
    var root = TableLookup.of(masked(15), table(16));
    int lanes = lanes().get(0);
    var gather = VarkaEmitterFixtures.emit(List.of(root), 1, 0, options(TableLookupForm.GATHER,
        lanes));
    assertTrue(contains(gather.bytes(), "fromArray"));
    if (!emits(TableLookupForm.LANES, options(TableLookupForm.LANES, lanes))) {
      return;
    }
    var loads = VarkaEmitterFixtures.emit(List.of(root), 1, 0, options(TableLookupForm.LANES,
        lanes));
    assertFalse(contains(loads.bytes(), "fromArray"));
    assertTrue(contains(loads.bytes(), "withLane"));
  }

  private static boolean contains(byte[] bytes, String text) {
    return new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1).contains(text);
  }

  @Test
  @DisplayName("a gathering body spills into the thread's int[] and makes none of its own")
  void gatherSpillsIntoTheThreadsArray() {
    var guardedTwo = new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.ADD, Overflow.WRAP,
        TableLookup.of(guarded(100), table(100)), TableLookup.of(guarded(90), table(90)));
    // The AND index needs no clamp, a guarded one is clamped, and two lookups share one spill.
    var roots = List.of(TableLookup.of(masked(15), table(16)),
        TableLookup.of(guarded(16), table(16)), guardedTwo);
    String spill = Type.getInternalName(VarkaScratch.class);
    for (int lanes : new int[] {2, 4, 8}) {
      for (var root : roots) {
        var node = new ClassNode();
        new ClassReader(VarkaEmitterFixtures.emit(List.of(root), 1, 0,
            options(TableLookupForm.GATHER, lanes)).bytes())
            .accept(node, ClassReader.SKIP_FRAMES);
        int gathering = 0;
        for (MethodNode m : node.methods) {
          boolean gathers = false;
          boolean takesSpill = false;
          for (AbstractInsnNode insn : m.instructions) {
            if (insn instanceof IntInsnNode n && n.getOpcode() == Opcodes.NEWARRAY
                && n.operand == Opcodes.T_INT) {
              fail(m.name + " at " + lanes + " lanes allocates an int[]: the spill is the "
                  + "thread's own (VarkaScratch.lookupSpill)");
            }
            if (insn instanceof MethodInsnNode call) {
              // The gather's index map: DoubleVector.fromArray(species, double[], int, int[], int).
              gathers |= call.owner.equals(DOUBLE_VECTOR) && call.name.equals("fromArray")
                  && call.desc.endsWith("[DI[II)Ljdk/incubator/vector/DoubleVector;");
              takesSpill |= call.owner.equals(spill) && call.name.equals("lookupSpill");
            }
          }
          if (gathers) {
            gathering++;
            assertTrue(takesSpill, m.name + " at " + lanes + " lanes gathers but does not read "
                + "the thread's spill");
          }
        }
        assertTrue(gathering > 0, "no body gathers at " + lanes + " lanes");
      }
    }
  }

  @Test
  @DisplayName("a guarded index into a table of ten reads it, and a null row holding an index "
      + "outside it is neither read out of bounds nor reported")
  void guardedIndexAndDeadLanes() {
    double[] t = table(10);
    var root = TableLookup.of(guarded(10), t);
    long[] values = rows(10, 41, 11L);
    IntPredicate isNull = i -> i % 5 == 4;
    for (int i = 0; i < values.length; i++) {
      if (isNull.test(i)) {
        values[i] = i % 2 == 0 ? Long.MIN_VALUE : 1_000_000L + i;
      }
    }
    Long[] want = expected(t, values, isNull, v -> (int) v);
    for (int lanes : lanes()) {
      for (var form : TableLookupForm.values()) {
        if (!emits(form, options(form, lanes))) {
          continue;
        }
        var got = run(root, options(form, lanes), values, isNull);
        assertEquals(0, got.status(), form + " at " + lanes + " lanes");
        assertArrayEquals(want, got.bits(), form + " at " + lanes + " lanes");
      }
    }
  }

  @Test
  @DisplayName("a live lane outside the guard declines the batch, in both forms")
  void liveLaneOutsideTheGuard() {
    var root = TableLookup.of(guarded(10), table(10));
    long[] values = rows(10, 21, 3L);
    values[13] = 10;
    for (int lanes : lanes()) {
      for (var form : TableLookupForm.values()) {
        if (!emits(form, options(form, lanes))) {
          continue;
        }
        assertEquals(VarkaFusedKernel.STATUS_VALUE_RANGE,
            run(root, options(form, lanes), values, i -> false).status(),
            form + " at " + lanes + " lanes");
      }
    }
    values[13] = -1;
    assertEquals(VarkaFusedKernel.STATUS_VALUE_RANGE,
        run(root, options(TableLookupForm.GATHER, lanes().get(0)), values, i -> false).status());
  }

  @Test
  @DisplayName("an index the table might not hold is refused where the node is built")
  void unboundedIndexIsRefused() {
    double[] t = table(16);
    assertThrows(IllegalArgumentException.class, () -> TableLookup.of(new NarrowLane(BITS), t));
    assertThrows(IllegalArgumentException.class, () -> TableLookup.of(masked(16), t));
    assertThrows(IllegalArgumentException.class, () -> TableLookup.of(masked(-1), t));
    assertThrows(IllegalArgumentException.class, () -> TableLookup.of(guarded(17), t));
    assertThrows(IllegalArgumentException.class, () -> TableLookup.of(
        new GuardedRange(new NarrowLane(BITS), 0, 15, Overflow.NULL), t));
    assertThrows(IllegalArgumentException.class, () -> TableLookup.of(
        new GuardedRange(new NarrowLane(BITS), -1, 15), t));
    assertThrows(IllegalArgumentException.class, () -> TableLookup.of(masked(15), new double[0]));
    assertThrows(IllegalArgumentException.class, () -> TableLookup.of(masked(15),
        new double[TableLookup.MAX_ENTRIES + 1]));
    assertThrows(IllegalArgumentException.class, () -> TableLookup.of(BITS, t));
  }

  @Test
  @DisplayName("two tables that differ in one bit are two shapes, and equal tables are one")
  void tablesAreCompared() {
    double[] t = table(16);
    double[] u = t.clone();
    u[5] = Math.nextUp(u[5]);
    double[] w = t.clone();
    w[1] = 0.0;
    var a = TableLookup.of(masked(15), t);
    assertEquals(a, TableLookup.of(masked(15), t.clone()));
    assertEquals(a.hashCode(), TableLookup.of(masked(15), t.clone()).hashCode());
    assertFalse(a.equals(TableLookup.of(masked(15), u)));
    assertFalse(a.equals(TableLookup.of(masked(15), w)));
    assertFalse(VarkaVectorIR.canonical(a).equals(VarkaVectorIR.canonical(
        TableLookup.of(masked(15), u))));
  }

  @Test
  @DisplayName("a table with one entry changed fails the comparison with the original's rows")
  void plantedWrongTableIsCaught() {
    double[] t = table(16);
    double[] wrong = t.clone();
    wrong[15] = wrong[15] + 1.0;
    long[] values = rows(16, 37, 5L);
    Long[] want = expected(t, values, i -> false, v -> (int) (v & 15));
    for (var form : TableLookupForm.values()) {
      if (!emits(form, options(form, lanes().get(0)))) {
        continue;
      }
      var got = run(TableLookup.of(masked(15), wrong), options(form, lanes().get(0)), values,
          i -> false);
      assertFalse(java.util.Arrays.equals(want, got.bits()), form + " read the wrong table");
    }
  }

  @Test
  @DisplayName("tables over the initialiser's budget are declined, and several within it are read")
  void tablesCountAgainstTheMethodBudget() {
    int size = TableLookup.MAX_ENTRIES;
    double[] big = new double[size];
    double[] other = new double[size];
    for (int i = 0; i < size; i++) {
      big[i] = 1.0 + i;
      other[i] = 0.5 + i;
    }
    var a = TableLookup.of(guarded(size), big);
    var b = TableLookup.of(guarded(size), other);
    var sum = new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.ADD, Overflow.WRAP, a, b);
    // A methodByteBudget of 0 is the unmeasured form, which declines only what the class-file
    // cap does, and two tables of this size fit that cap: the decline is the budget's, so the
    // test pins it.
    var measured = options(TableLookupForm.GATHER, lanes().get(0))
        .withMethodByteBudget(VarkaEmitBudget.HUGE_METHOD_LIMIT);
    assertThrows(VarkaEmitDeclined.class, () -> VarkaEmitterFixtures.emit(List.of(sum), 1, 0,
        measured));
    double[] small = table(100);
    var two = new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.ADD, Overflow.WRAP,
        TableLookup.of(guarded(100), small), TableLookup.of(guarded(90), table(90)));
    long[] values = rows(90, 30, 9L);
    var got = run(two, options(TableLookupForm.GATHER, lanes().get(0)), values, i -> false);
    assertEquals(0, got.status());
    for (int i = 0; i < values.length; i++) {
      int k = (int) values[i];
      assertEquals(Double.doubleToRawLongBits(small[k] + table(90)[k]), got.bits()[i]);
    }
  }

  @Test
  @DisplayName("AUTO takes the gather from four lanes on a host with a hardware gather and the "
      + "loads below, and the loads need a baked lane count")
  void autoRule() {
    int unknown = VarkaEmitOptions.USE_AVX_UNKNOWN;
    assertFalse(VarkaTableLookup.gatherPays(unknown, 2));
    assertTrue(VarkaTableLookup.gatherPays(unknown, 4));
    assertTrue(VarkaTableLookup.gatherPays(3, 8));
    assertFalse(VarkaTableLookup.gatherPays(1, 8));
    var auto = VarkaMatrixRuns.BASE.withTableLookup(TableLookupForm.AUTO);
    assertTrue(VarkaTableLookup.gather(auto, 0));
    assertTrue(VarkaTableLookup.gather(auto.withTableLookup(TableLookupForm.GATHER), 2));
    assertFalse(VarkaTableLookup.gather(auto.withTableLookup(TableLookupForm.LANES), 8));
  }
}
