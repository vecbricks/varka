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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalStoreTables.label;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.classfile.ClassFile;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.IntFunction;
import java.util.function.LongUnaryOperator;
import java.util.stream.IntStream;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.DecimalVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.util.ArrowUtils;
import org.apache.spark.sql.vectorized.ArrowColumnVector;

/**
 * The slot table of the decimal load (VARKA-347 3 item 1): a {@link DecimalColumn} kernel run
 * over Arrow decimal vectors whose sixteen-byte slots are written directly, so that a slot can
 * hold what Spark's own writer never writes - a high word that is not its low word's sign, a value
 * with more digits than the precision, garbage under a null.
 *
 * <p>The oracle is Spark's column reader: the same vector wrapped in {@link ArrowColumnVector},
 * whose decimal accessor raises on a valid slot that holds no value of the type and never reads a
 * null one. The kernel must decline the batch with {@code STATUS_DECIMAL_SLOT} exactly where some
 * valid row raises there, and otherwise answer each valid row's unscaled value.
 *
 * <p>Every test here loops over the lane widths {@link #widths()} names, each case in the dense
 * body (no null) and the masked one (nulls in every group), with the planted slot in the first
 * lane group, a middle one and the epilogue, at precision 1, 9, 10 and 18; a test whose subject
 * does not depend on the width is {@link VarkaDecimalLoadSuite}'s alone. Two classes run the
 * tables, each in a JVM of its own: {@code VarkaDecimalLoadSuite} at two, four and eight long
 * lanes, baked, and at the host's preferred species unbaked, which are several species of the
 * long lane and so refused by the shared JVM (VARKA-246); and
 * {@link VarkaDecimalLoadOneLaneSuite} at the preferred species of a JVM where it is one long
 * lane, where a lane group is one slot: the low word alone in the first vector, the high word
 * alone in the second, and the odd shuffle's one index past the first vector.
 */
abstract class VarkaDecimalLoadTables {

  private static final int[] PRECISIONS = {1, 9, 10, 18};
  /**
   * Batches shorter than one lane group at every width but the narrowest, so no loop runs and the
   * epilogue's second vector is all masked off; one whose last row is in the epilogue at every
   * baked width; and one with no epilogue. At one lane every length is whole groups, so none
   * reaches an epilogue there.
   */
  private static final int[] LENGTHS = {1, 3, 37, 64};
  private static final int SCALE = 0;

  /** One slot as Arrow holds it: the low word, then the high word. */
  private record Slot(long lo, long hi) {
    static Slot of(long value) {
      return new Slot(value, value >> 63);
    }
  }

  /** What a batch holds: each row's slot and whether it is null. */
  private record Batch(Slot[] slots, boolean[] nulls) {
    int length() {
      return slots.length;
    }
  }

  private static long power(int precision) {
    long p = 1L;
    for (int i = 0; i < precision; i++) {
      p *= 10L;
    }
    return p;
  }

  /**
   * A batch of in-precision slots, with nulls on every third row when {@code masked}, each null
   * holding garbage: a random low word and a random or all-ones high word.
   */
  private static Batch batch(int length, int precision, boolean masked, long seed) {
    var random = new Random(seed);
    long bound = power(precision) - 1;
    var slots = new Slot[length];
    var nulls = new boolean[length];
    for (int i = 0; i < length; i++) {
      nulls[i] = masked && i % 3 == 1;
      if (nulls[i]) {
        slots[i] = new Slot(random.nextLong(), i % 2 == 0 ? -1L : random.nextLong());
      } else {
        slots[i] = Slot.of(Math.floorMod(random.nextLong(), 2 * bound + 1) - bound);
      }
    }
    return new Batch(slots, nulls);
  }

  /** The rows a planted slot is tried at: the first group, a middle one and the last row. */
  private static int[] positions(int length) {
    return IntStream.of(0, length / 2, length - 1).distinct().toArray();
  }

  /** The slots each of which must decline the batch where it is valid. */
  private static List<Slot> declining(int precision) {
    long p = power(precision);
    return List.of(Slot.of(p), Slot.of(-p),
        // A wrong high word: zero under a negative low word, minus one under a positive one, one.
        new Slot(-5L, 0L), new Slot(5L, -1L), new Slot(5L, 1L), new Slot(0L, 1L),
        new Slot(Long.MIN_VALUE, 0L), new Slot(Long.MAX_VALUE, -1L));
  }

  /** The slots at the bounds, which pass. */
  private static List<Slot> passing(int precision) {
    long bound = power(precision) - 1;
    return List.of(Slot.of(bound), Slot.of(-bound), Slot.of(0L), Slot.of(-1L));
  }

  /** Spark's reading of a batch: each valid row's unscaled value, or that some row raised. */
  private record SparkReading(long[] unscaled, boolean raised) { }

  /** The vector of a batch, its slots written word by word and its nulls marked. */
  private static DecimalVector vector(Batch b, int precision, BufferAllocator allocator) {
    var v = new DecimalVector("d", allocator, precision, SCALE);
    v.allocateNew(b.length());
    for (int i = 0; i < b.length(); i++) {
      v.getDataBuffer().setLong(i * 16L, b.slots()[i].lo());
      v.getDataBuffer().setLong(i * 16L + 8, b.slots()[i].hi());
      if (b.nulls()[i]) {
        v.setNull(i);
      } else {
        v.setIndexDefined(i);
      }
    }
    v.setValueCount(b.length());
    return v;
  }

  private static SparkReading spark(DecimalVector v, int precision) {
    var column = new ArrowColumnVector(v);
    long[] unscaled = new long[v.getValueCount()];
    boolean raised = false;
    for (int i = 0; i < unscaled.length; i++) {
      if (column.isNullAt(i)) {
        continue;
      }
      try {
        Decimal d = column.getDecimal(i, precision, SCALE);
        unscaled[i] = d.toUnscaledLong();
      } catch (ArithmeticException e) {
        raised = true;
      }
    }
    return new SparkReading(unscaled, raised);
  }

  /** The kernel's answer: its status, then each row's value and validity, per output. */
  private record KernelAnswer(int status, long[][] values, boolean[][] valid) { }

  private static KernelAnswer run(VarkaFusedKernel kernel, DecimalVector v, long[] literals) {
    return run(kernel, v, null, 1, literals);
  }

  /**
   * Runs {@code kernel} over the decimal column {@code v} at ordinal 0 and, when {@code ints} is
   * not null, an int column at ordinal 1 holding those values, all valid, with {@code outputs}
   * long outputs.
   */
  private static KernelAnswer run(VarkaFusedKernel kernel, DecimalVector v, int[] ints,
      int outputs, long[] literals) {
    return run(kernel, v, ints, outputs, literals, false, new int[0]);
  }

  /**
   * {@link #run(VarkaFusedKernel, DecimalVector, int[], int, long[])} with the outputs int columns
   * when {@code intOutputs}, as a kernel driven at the int lane writes them, and the int literal
   * table {@code intLiterals}.
   */
  private static KernelAnswer run(VarkaFusedKernel kernel, DecimalVector v, int[] ints,
      int outputs, long[] literals, boolean intOutputs, int[] intLiterals) {
    long outBytes = intOutputs ? 4L : 8L;
    int length = v.getValueCount();
    int nulls = v.getNullCount();
    int inputs = ints == null ? 1 : 2;
    long wordBytes = ((length + 63) / 64) * 8L;
    try (var arena = Arena.ofConfined()) {
      long[] srcData = new long[inputs];
      long[] srcValidity = new long[inputs];
      int[] nullCounts = new int[inputs];
      long[] inStride = new long[inputs];
      srcData[0] = v.getDataBuffer().memoryAddress();
      srcValidity[0] = nulls == length ? 0L : v.getValidityBuffer().memoryAddress();
      nullCounts[0] = nulls;
      inStride[0] = 16L;
      if (ints != null) {
        MemorySegment data = arena.allocate(Math.max(1, length) * 4L, 64);
        MemorySegment valid = arena.allocate(wordBytes, 64);
        for (int i = 0; i < length; i++) {
          data.set(ValueLayout.JAVA_INT, i * 4L, ints[i]);
        }
        valid.fill((byte) -1);
        srcData[1] = data.address();
        srcValidity[1] = valid.address();
        inStride[1] = 4L;
      }
      long[] outData = new long[outputs];
      long[] outValidity = new long[outputs];
      long[] outStride = new long[outputs];
      MemorySegment[] out = new MemorySegment[outputs];
      MemorySegment[] outValid = new MemorySegment[outputs];
      for (int o = 0; o < outputs; o++) {
        out[o] = arena.allocate(length * outBytes, 64);
        outValid[o] = arena.allocate(wordBytes, 64);
        outData[o] = out[o].address();
        outValidity[o] = outValid[o].address();
        outStride[o] = outBytes;
      }
      int status = VarkaKernelChecks.sanitized(kernel, length, inStride, outStride, srcData,
          srcValidity, outData, outValidity,
          // A kernel driven at the int lane takes the int table alone (VarkaFusedKernel.run).
          scratch -> intOutputs
              ? kernel.run(srcData, srcValidity, nullCounts, outData, outValidity, intLiterals,
                  length, scratch)
              : kernel.run(srcData, srcValidity, nullCounts, outData, outValidity, intLiterals,
                  literals, length, scratch));
      long[][] values = new long[outputs][length];
      boolean[][] validRows = new boolean[outputs][length];
      for (int o = 0; o < outputs; o++) {
        for (int i = 0; i < length; i++) {
          values[o][i] = intOutputs ? out[o].get(ValueLayout.JAVA_INT, i * 4L)
              : out[o].get(ValueLayout.JAVA_LONG, i * 8L);
          validRows[o][i] =
              (outValid[o].get(ValueLayout.JAVA_LONG, (i >>> 6) * 8L) >>> (i & 63) & 1L) != 0;
        }
      }
      return new KernelAnswer(status, values, validRows);
    }
  }

  /**
   * The lane overrides the tables run at: baked widths, or 1, which bakes none and so runs the
   * preferred species ({@code Lane.emitLanes}).
   */
  abstract int[] widths();

  /** {@code roots} over one decimal column at {@code lanes} long lanes, loaded. */
  private static VarkaEmitterFixtures.Loaded kernel(List<VarkaVectorIR> roots, int literals,
      int lanes) {
    return kernel(roots, 1, literals, VarkaMatrixRuns.BASE.withLanesOverride(lanes));
  }

  /** {@code roots} over {@code inputs} columns under {@code options}, loaded. */
  private static VarkaEmitterFixtures.Loaded kernel(List<VarkaVectorIR> roots, int inputs,
      int literals, VarkaEmitOptions options) {
    var emitted = VarkaEmitterFixtures.emit(roots, inputs, literals, options);
    List<String> errors = VarkaEmitterTestSupport.verify(emitted.bytes());
    assertTrue(errors.isEmpty(), () -> "the class does not verify: " + errors);
    return VarkaEmitterFixtures.load(emitted);
  }

  /**
   * Runs the kernel of {@code root} (a function {@code f} of the unscaled value) over {@code b}
   * and holds it to Spark's reading; returns whether the batch declined.
   */
  private static boolean check(String context, VarkaFusedKernel kernel, Batch b, int precision,
      long[] literals, LongUnaryOperator f) {
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-decimal-load", 0, Long.MAX_VALUE);
        DecimalVector v = vector(b, precision, allocator)) {
      SparkReading expected = spark(v, precision);
      KernelAnswer got = run(kernel, v, literals);
      if (expected.raised()) {
        assertEquals(VarkaFusedKernel.STATUS_DECIMAL_SLOT, got.status(),
            () -> context + ": Spark's reader raises, so the kernel must decline");
        return true;
      }
      assertEquals(0, got.status(), () -> context + ": Spark's reader reads every row");
      for (int i = 0; i < b.length(); i++) {
        int row = i;
        assertEquals(!b.nulls()[i], got.valid()[0][i],
            () -> context + ": validity of row " + row);
        if (!b.nulls()[i]) {
          assertEquals(f.applyAsLong(expected.unscaled()[i]), got.values()[0][i],
              () -> context + ": row " + row);
        }
      }
      return false;
    }
  }

  /**
   * The slot table over {@code roots}: an in-precision batch, the bounds, garbage under nulls, and
   * every declining slot planted at each position, valid (declines) and null (does not).
   */
  private void slotTable(String name, IntFunction<List<VarkaVectorIR>>
      roots, int literals, long[] literalValues, LongUnaryOperator f) {
    slotTable(name, roots, literals, literalValues, f, VarkaMatrixRuns.BASE);
  }

  /** {@link #slotTable}, its kernels emitted under {@code options}. */
  private void slotTable(String name, IntFunction<List<VarkaVectorIR>>
      roots, int literals, long[] literalValues, LongUnaryOperator f, VarkaEmitOptions options) {
    int declined = 0;
    for (int lanes : widths()) {
      for (int precision : PRECISIONS) {
        var loaded = kernel(roots.apply(precision), 1, literals,
            options.withLanesOverride(lanes));
        VarkaFusedKernel k = loaded.kernel();
        for (int length : LENGTHS) {
          for (boolean masked : new boolean[] {false, true}) {
            String at = name + " at " + label(lanes) + ", precision " + precision
                + ", length " + length + (masked ? ", with nulls" : ", no null");
            long seed = 31L * lanes + 7L * precision + length + (masked ? 1 : 0);
            assertFalse(check(at, k, batch(length, precision, masked, seed), precision,
                literalValues, f), at + ": an in-precision batch must not decline");
            for (int row : positions(length)) {
              for (Slot slot : passing(precision)) {
                Batch b = batch(length, precision, masked, seed);
                b.slots()[row] = slot;
                b.nulls()[row] = false;
                assertFalse(check(at + ", " + slot + " at row " + row, k, b, precision,
                    literalValues, f), at + ": a slot at the bound passes");
              }
              for (Slot slot : declining(precision)) {
                Batch b = batch(length, precision, masked, seed);
                b.slots()[row] = slot;
                b.nulls()[row] = false;
                String context = at + ", " + slot + " at row " + row;
                assertTrue(check(context, k, b, precision, literalValues, f),
                    context + ": Spark's reader must raise on the planted slot");
                declined++;
                // The same slot under a null is never read, by Spark or by the kernel.
                b.nulls()[row] = true;
                assertFalse(check(context + " under a null", k, b, precision, literalValues, f),
                    context + ": a null slot must not decline");
              }
            }
          }
        }
      }
    }
    assertTrue(declined > 0, "the table planted no declining slot");
  }

  @Test
  @DisplayName("a decimal column's slots load as their low words, and a valid slot Spark's reader "
      + "raises on declines the batch")
  void slotTableOfTheLoad() {
    slotTable("d", precision -> List.of(new DecimalColumn(0, LaneType.LONG, precision)), 0,
        new long[0], x -> x);
  }

  @Test
  @DisplayName("the loaded value is an operand like a long column's, its check kept")
  void slotTableUnderArithmetic() {
    slotTable("d + 3", precision -> List.of(new IntArith(IntOp.ADD, Overflow.WRAP,
        new DecimalColumn(0, LaneType.LONG, precision), new LiteralSlot(0, LaneType.LONG))), 1,
        new long[] {3L}, x -> x + 3);
  }

  @Test
  @DisplayName("a leaf read twice is loaded and checked once, through its shared local")
  void slotTableReadTwice() {
    slotTable("d + d", precision -> {
      var d = new DecimalColumn(0, LaneType.LONG, precision);
      return List.of(new IntArith(IntOp.ADD, Overflow.WRAP, d, d));
    }, 0, new long[0], x -> x + x);
  }

  /**
   * Every form of the load and of its check other than the defaults (VARKA-347 2.2): the
   * {@code compress} and two-vector {@code selectFrom} de-interleaves, each with the shuffled
   * check and with the shuffle-free one, and the default {@code rearrange} with the shuffle-free
   * check.
   */
  static List<VarkaEmitOptions> loadForms() {
    var forms = new ArrayList<VarkaEmitOptions>();
    for (VarkaEmitOptions.DecimalLoad form : VarkaEmitOptions.DecimalLoad.values()) {
      for (boolean shuffleFree : new boolean[] {false, true}) {
        VarkaEmitOptions o = VarkaMatrixRuns.BASE.toBuilder().decimalLoad(form)
            .decimalCheckShuffleFree(shuffleFree).build();
        if (!o.equals(VarkaMatrixRuns.BASE)) {
          forms.add(o);
        }
      }
    }
    return forms;
  }

  /** A form's name in a table's context: its options' canonical text. */
  private static String formName(VarkaEmitOptions o) {
    return "decimalLoad=" + o.decimalLoad()
        + (o.decimalCheckShuffleFree() ? ", shuffle-free check" : "");
  }

  @Test
  @DisplayName("every form of the load and of its check declines exactly where Spark's reader "
      + "raises and answers every valid row as the default form does")
  void slotTableUnderEveryForm() {
    assertEquals(5, loadForms().size(), "three de-interleaves by two checks, less the default");
    for (VarkaEmitOptions o : loadForms()) {
      slotTable("d, " + formName(o),
          precision -> List.of(new DecimalColumn(0, LaneType.LONG, precision)), 0, new long[0],
          x -> x, o);
      slotTable("d + d, " + formName(o), precision -> {
        var d = new DecimalColumn(0, LaneType.LONG, precision);
        return List.of(new IntArith(IntOp.ADD, Overflow.WRAP, d, d));
      }, 0, new long[0], x -> x + x, o);
      conditionTable("d IS NOT NULL, " + formName(o), PRECISIONS,
          precision -> new VarkaCondNodes.IsNotNull(new DecimalColumn(0, LaneType.LONG,
              precision)),
          new long[0], (u, isNull) -> isNull ? Truth.FALSE : Truth.TRUE, o);
      conditionTable("d < 5, " + formName(o), PRECISIONS,
          precision -> new Compare(CompareOp.LT, new DecimalColumn(0, LaneType.LONG, precision),
              new LiteralSlot(0, LaneType.LONG)),
          new long[] {5L},
          (u, isNull) -> isNull ? Truth.UNKNOWN : u < 5 ? Truth.TRUE : Truth.FALSE, o);
    }
  }

  @Test
  @DisplayName("the planted fault is caught under every form: with the digit check dropped, a "
      + "valid slot of 10^p passes the high-word check and is answered")
  void droppedBoundUnderEveryForm() {
    for (VarkaEmitOptions o : loadForms()) {
      for (int lanes : widths()) {
        VarkaEmitOptions on = o.withLanesOverride(lanes).toBuilder().dropDecimalBound(true)
            .build();
        VarkaFusedKernel k = kernel(List.of(new DecimalColumn(0, LaneType.LONG, 9)), 1, 0, on)
            .kernel();
        Batch b = batch(37, 9, true, 11L * lanes);
        b.slots()[36] = Slot.of(power(9));
        b.nulls()[36] = false;
        try (BufferAllocator allocator = ArrowUtils.rootAllocator()
                .newChildAllocator("varka-decimal-drop", 0, Long.MAX_VALUE);
            DecimalVector v = vector(b, 9, allocator)) {
          String at = formName(o) + " at " + label(lanes);
          assertTrue(spark(v, 9).raised(), at + ": Spark's reader raises on 10^9");
          assertEquals(0, run(k, v, new long[0]).status(),
              at + ": the faulted kernel must answer, so the table would catch it");
        }
      }
    }
  }

  // ------------------------------------------------------------------------------------------
  // The int arm (VARKA-347 2.3): the leaf on the int lane, in a kernel driven there
  // ------------------------------------------------------------------------------------------

  /** The precisions the int arm reads: the narrowest, and the widest that fits an int. */
  private static final int[] INT_PRECISIONS = {1, 9};

  /**
   * The int lanes a table's long width stands for: the int species of the same width, twice the
   * long lanes, and the unbaked preferred species where the width is 1.
   */
  private static int intLanes(int longLanes) {
    return longLanes == 1 ? 1 : 2 * longLanes;
  }

  /**
   * The slot table over an int-lane tree {@code roots} of one decimal column on the int lane,
   * whose one int output is {@code f} of the unscaled value on every valid row: in-precision
   * batches, the bounds, garbage under nulls, and every declining slot planted at each position,
   * valid (declines) and null (does not).
   */
  private void intArmTable(String name, IntFunction<List<VarkaVectorIR>> roots,
      int[] intLiterals, LongUnaryOperator f) {
    int declined = 0;
    for (int lanes : widths()) {
      for (int precision : INT_PRECISIONS) {
        VarkaFusedKernel k = kernel(roots.apply(precision), 1, intLiterals.length,
            VarkaMatrixRuns.BASE.withLanesOverride(intLanes(lanes))).kernel();
        for (int length : LENGTHS) {
          for (boolean masked : new boolean[] {false, true}) {
            String at = name + " at " + label(lanes) + " (int arm), precision " + precision
                + ", length " + length + (masked ? ", with nulls" : ", no null");
            long seed = 13L * lanes + 3L * precision + length + (masked ? 1 : 0);
            var planted = new ArrayList<Slot>();
            planted.add(null);
            planted.addAll(passing(precision));
            planted.addAll(declining(precision));
            for (Slot slot : planted) {
              for (int row : slot == null ? new int[] {0} : positions(length)) {
                for (boolean underNull : slot == null ? new boolean[] {false}
                    : new boolean[] {false, true}) {
                  Batch b = batch(length, precision, masked, seed);
                  if (slot != null) {
                    b.slots()[row] = slot;
                    b.nulls()[row] = underNull;
                  }
                  String context = at + (slot == null ? "" : ", " + slot + " at row " + row
                      + (underNull ? " under a null" : ""));
                  boolean raised = checkIntArm(context, k, b, precision, intLiterals, f);
                  boolean mustRaise = slot != null && !underNull
                      && declining(precision).contains(slot);
                  assertEquals(mustRaise, raised, context + ": declines where Spark raises");
                  declined += raised ? 1 : 0;
                }
              }
            }
          }
        }
      }
    }
    assertTrue(declined > 0, "the table planted no declining slot");
  }

  /** Runs an int-arm kernel over {@code b} and holds it to Spark's reading; whether it declined. */
  private static boolean checkIntArm(String context, VarkaFusedKernel kernel, Batch b,
      int precision, int[] intLiterals, LongUnaryOperator f) {
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-decimal-int", 0, Long.MAX_VALUE);
        DecimalVector v = vector(b, precision, allocator)) {
      SparkReading expected = spark(v, precision);
      KernelAnswer got = run(kernel, v, null, 1, new long[0], true, intLiterals);
      if (expected.raised()) {
        assertEquals(VarkaFusedKernel.STATUS_DECIMAL_SLOT, got.status(),
            () -> context + ": Spark's reader raises, so the kernel must decline");
        return true;
      }
      assertEquals(0, got.status(), () -> context + ": Spark's reader reads every row");
      for (int i = 0; i < b.length(); i++) {
        int row = i;
        if (!b.nulls()[i]) {
          assertEquals((int) f.applyAsLong(expected.unscaled()[i]), (int) got.values()[0][i],
              () -> context + ": row " + row);
        }
      }
      return false;
    }
  }

  @Test
  @DisplayName("on the int lane a decimal column of up to 9 digits loads as its unscaled ints, "
      + "and declines exactly where Spark's reader raises")
  void intArmSlotTable() {
    intArmTable("d", precision -> List.of(new DecimalColumn(0, LaneType.INT, precision)),
        new int[0], x -> x);
    intArmTable("d + d", precision -> {
      var d = new DecimalColumn(0, LaneType.INT, precision);
      return List.of(new IntArith(IntOp.ADD, Overflow.WRAP, d, d));
    }, new int[0], x -> x + x);
    // d < 5 as IfElse(d < 5, 1, 0), every literal an int, so the tree stays on the int lane.
    intArmTable("d < 5", precision -> List.of(new VarkaChoiceNodes.IfElse(
            new Compare(CompareOp.LT, new DecimalColumn(0, LaneType.INT, precision),
                new LiteralSlot(0, LaneType.INT)),
            new LiteralSlot(1, LaneType.INT), new LiteralSlot(2, LaneType.INT))),
        new int[] {5, 1, 0}, x -> x < 5 ? 1 : 0);
  }

  /** The options of the plan's int arm (VARKA-347 2.3): {@code decimalIntLane}. */
  private static final VarkaEmitOptions INT_LANE =
      VarkaMatrixRuns.BASE.toBuilder().decimalIntLane(true).build();

  /** The matrix's options with the int arm off, whatever configuration the matrix runs. */
  private static final VarkaEmitOptions NO_INT_LANE =
      VarkaMatrixRuns.BASE.toBuilder().decimalIntLane(false).build();

  @Test
  @DisplayName("under decimalIntLane the plan drives a literal-free condition over decimals of up "
      + "to 9 digits at the int lane, and every other tree at the long lane")
  void intLanePlanChoice() {
    var d9 = new DecimalColumn(0, LaneType.LONG, 9);
    var d9b = new DecimalColumn(1, LaneType.LONG, 9);
    var d10 = new DecimalColumn(1, LaneType.LONG, 10);
    VarkaVectorIR both = new VarkaCondNodes.And(new Compare(CompareOp.LT, d9, d9b),
        new VarkaCondNodes.Not(new VarkaCondNodes.IsNotNull(d9b)));
    assertEquals(LaneType.INT, VarkaKernelPlan.of(List.of(both), INT_LANE).drive());
    assertEquals(LaneType.INT, VarkaKernelPlan.of(
        List.of(new VarkaChoiceNodes.BoolOutput(new VarkaCondNodes.NullSafeEqual(d9, d9b))),
            INT_LANE)
        .drive());
    assertEquals(LaneType.LONG, VarkaKernelPlan.of(List.of(both), NO_INT_LANE).drive());
    // A literal, a wider precision, or a value root keeps the long lane.
    for (VarkaVectorIR other : List.<VarkaVectorIR>of(
        new Compare(CompareOp.LT, d9, new LiteralSlot(0, LaneType.LONG)),
        new Compare(CompareOp.LT, d9, d10), d9)) {
      assertEquals(LaneType.LONG, VarkaKernelPlan.of(List.of(other), INT_LANE).drive(),
          VarkaVectorIR.canonical(other));
    }
    // The emitter narrows what the plan narrows, and leaves the rest as it was.
    assertEquals(List.of(new VarkaCondNodes.IsNotNull(new DecimalColumn(0, LaneType.INT, 9))),
        VarkaDecimalIntArm.apply(List.of(new VarkaCondNodes.IsNotNull(d9)), INT_LANE));
    assertEquals(List.of(d9), VarkaDecimalIntArm.apply(List.of(d9), INT_LANE));
  }

  @Test
  @DisplayName("a condition the plan puts on the int lane selects the rows the long lane does, "
      + "and declines exactly where Spark's reader raises")
  void intLaneConditionTable() {
    record Case(String name, IntFunction<VarkaVectorIR.Cond> cond, RowTruth truth) { }
    for (Case c : List.of(
        new Case("d IS NOT NULL", p -> new VarkaCondNodes.IsNotNull(
            new DecimalColumn(0, LaneType.LONG, p)), (u, isNull) -> isNull ? Truth.FALSE
            : Truth.TRUE),
        new Case("d = d", p -> {
          var d = new DecimalColumn(0, LaneType.LONG, p);
          return new Compare(CompareOp.EQ, d, d);
        }, (u, isNull) -> isNull ? Truth.UNKNOWN : Truth.TRUE),
        new Case("NOT (d <=> d)", p -> {
          var d = new DecimalColumn(0, LaneType.LONG, p);
          return new VarkaCondNodes.Not(new VarkaCondNodes.NullSafeEqual(d, d));
        }, (u, isNull) -> Truth.FALSE))) {
      int declined = 0;
      for (int lanes : widths()) {
        for (int precision : INT_PRECISIONS) {
          List<VarkaVectorIR> roots = List.of(c.cond().apply(precision));
          VarkaEmitOptions o = INT_LANE.withLanesOverride(intLanes(lanes));
          assertEquals(LaneType.INT, VarkaKernelPlan.of(roots, o).drive(), c.name());
          VarkaFusedKernel k = kernel(roots, 1, 0, o).kernel();
          for (int length : LENGTHS) {
            for (boolean masked : new boolean[] {false, true}) {
              long seed = 19L * lanes + precision + length + (masked ? 1 : 0);
              for (int row : positions(length)) {
                for (Slot slot : declining(precision)) {
                  for (boolean underNull : new boolean[] {false, true}) {
                    Batch b = batch(length, precision, masked, seed);
                    b.slots()[row] = slot;
                    b.nulls()[row] = underNull;
                    String at = c.name() + " at " + label(lanes) + " (int lane), precision "
                        + precision + ", length " + length + ", " + slot + " at row " + row
                        + (underNull ? " under a null" : "");
                    boolean raised = selects(at, k, b, precision, c.truth());
                    assertEquals(!underNull, raised, at + ": declines where Spark raises");
                    declined += raised ? 1 : 0;
                  }
                }
              }
            }
          }
        }
      }
      assertTrue(declined > 0, c.name() + ": the table planted no declining slot");
    }
  }

  @Test
  @DisplayName("a 64-bit decimal column beside an int column under a widening is never driven at "
      + "the int lane, so the int arm's shuffles never meet its long leaf, under every load form")
  void longDecimalBesideIntColumnStaysOnTheLongLane() {
    int precision = 12;
    var d = new DecimalColumn(0, LaneType.LONG, precision);
    VarkaVectorIR cond = new Compare(CompareOp.LT, d,
        new WidenLane(new ColumnRef(1, LaneType.INT)));
    // The tree holds a long node, so no option moves it to the int lane (VarkaKernelPlan
    // emissionLane), and the int arm declines a tree that is not wholly decimal leaves.
    var forms = new ArrayList<VarkaEmitOptions>(List.of(VarkaMatrixRuns.BASE, INT_LANE));
    for (VarkaEmitOptions o : loadForms()) {
      forms.add(o);
      forms.add(o.toBuilder().decimalIntLane(true).build());
    }
    for (VarkaEmitOptions form : forms) {
      assertEquals(LaneType.LONG, VarkaKernelPlan.of(List.of(cond), form).drive(),
          formName(form));
      assertEquals(List.of(cond), VarkaDecimalIntArm.apply(List.of(cond), form), formName(form));
      for (int lanes : widths()) {
        VarkaFusedKernel k = kernel(List.of(cond), 2, 0, form.withLanesOverride(lanes)).kernel();
        for (int length : LENGTHS) {
          for (boolean masked : new boolean[] {false, true}) {
            Batch b = batch(length, precision, masked, 61L * lanes + length);
            int[] ints = new int[length];
            var random = new Random(length + 7L);
            for (int i = 0; i < length; i++) {
              ints[i] = random.nextInt();
              ints[i] = i % 4 == 0 ? (int) Math.max(Integer.MIN_VALUE,
                  Math.min(Integer.MAX_VALUE, b.slots()[i].lo())) : ints[i];
            }
            String at = formName(form) + " at " + label(lanes) + ", length " + length
                + (masked ? ", masked" : "");
            try (BufferAllocator allocator = ArrowUtils.rootAllocator()
                .newChildAllocator("varka-decimal-mixed", 0, Long.MAX_VALUE);
                DecimalVector v = vector(b, precision, allocator)) {
              KernelAnswer got = run(k, v, ints, 1, new long[0]);
              assertEquals(0, got.status(), () -> at);
              for (int i = 0; i < length; i++) {
                boolean want = !b.nulls()[i] && b.slots()[i].lo() < ints[i];
                assertEquals(want, got.valid()[0][i], () -> at + ": selection of a row");
              }
            }
          }
        }
      }
    }
  }

  /**
   * Runs a condition root's int-lane kernel over {@code b}: declines where Spark raises, and
   * otherwise selects exactly the rows {@code truth} answers true for. Returns whether it declined.
   */
  private static boolean selects(String context, VarkaFusedKernel kernel, Batch b,
      int precision, RowTruth truth) {
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-decimal-sel", 0, Long.MAX_VALUE);
        DecimalVector v = vector(b, precision, allocator)) {
      SparkReading expected = spark(v, precision);
      KernelAnswer got = run(kernel, v, null, 1, new long[0], true, new int[0]);
      if (expected.raised()) {
        assertEquals(VarkaFusedKernel.STATUS_DECIMAL_SLOT, got.status(),
            () -> context + ": Spark's reader raises, so the kernel must decline");
        return true;
      }
      assertEquals(0, got.status(), () -> context + ": Spark's reader reads every row");
      for (int i = 0; i < b.length(); i++) {
        int row = i;
        boolean want = truth.of(expected.unscaled()[i], b.nulls()[i]) == Truth.TRUE;
        assertEquals(want, got.valid()[0][i], () -> context + ": selection of row " + row);
      }
      return false;
    }
  }

  // ------------------------------------------------------------------------------------------
  // The first reader (VARKA-347 step 5): a comparison and a null test over the leaf
  // ------------------------------------------------------------------------------------------

  /** A condition's three answers for one row of the decimal column: true, false or unknown. */
  private enum Truth { TRUE, FALSE, UNKNOWN }

  /** What a condition answers for a row holding {@code unscaled}, or null. */
  private interface RowTruth {
    Truth of(long unscaled, boolean isNull);
  }

  /**
   * The slot table over a condition: the kernel of {@code IfElse(cond, 1, 0)}, which stores 1
   * where the condition is known true and 0 where it is false or unknown, always valid. The
   * condition's leaf must decline a batch with a valid slot Spark's reader raises on whatever
   * reads it, a null test included, and answer {@code truth} per row otherwise, in both bodies.
   */
  private void conditionTable(String name, IntFunction<VarkaVectorIR.Cond> cond,
      long[] literals, RowTruth truth) {
    conditionTable(name, PRECISIONS, cond, literals, truth);
  }

  /** {@link #conditionTable} at the given precisions only. */
  private void conditionTable(String name, int[] precisions,
      IntFunction<VarkaVectorIR.Cond> cond, long[] literals, RowTruth truth) {
    conditionTable(name, precisions, cond, literals, truth, VarkaMatrixRuns.BASE);
  }

  /** {@link #conditionTable} at the given precisions, its kernels emitted under {@code options}. */
  private void conditionTable(String name, int[] precisions,
      IntFunction<VarkaVectorIR.Cond> cond, long[] literals, RowTruth truth,
      VarkaEmitOptions options) {
    long[] lits = new long[literals.length + 2];
    System.arraycopy(literals, 0, lits, 0, literals.length);
    lits[literals.length] = 1L;
    lits[literals.length + 1] = 0L;
    int declined = 0;
    for (int lanes : widths()) {
      for (int precision : precisions) {
        VarkaVectorIR root = new VarkaChoiceNodes.IfElse(cond.apply(precision),
            new LiteralSlot(literals.length, LaneType.LONG),
            new LiteralSlot(literals.length + 1, LaneType.LONG));
        VarkaFusedKernel k = kernel(List.of(root), 1, lits.length,
            options.withLanesOverride(lanes)).kernel();
        for (int length : LENGTHS) {
          for (boolean masked : new boolean[] {false, true}) {
            String at = name + " at " + label(lanes) + ", precision " + precision
                + ", length " + length + (masked ? ", with nulls" : ", no null");
            long seed = 17L * lanes + 5L * precision + length + (masked ? 1 : 0);
            assertFalse(checkCondition(at, k, batch(length, precision, masked, seed),
                precision, lits, truth), at + ": an in-precision batch must not decline");
            for (int row : positions(length)) {
              for (Slot slot : declining(precision)) {
                Batch b = batch(length, precision, masked, seed);
                b.slots()[row] = slot;
                b.nulls()[row] = false;
                String context = at + ", " + slot + " at row " + row;
                assertTrue(checkCondition(context, k, b, precision, lits, truth),
                    context + ": Spark's reader raises on the planted slot");
                declined++;
                b.nulls()[row] = true;
                assertFalse(checkCondition(context + " under a null", k, b, precision, lits,
                    truth), context + ": a null slot must not decline");
              }
            }
          }
        }
      }
    }
    assertTrue(declined > 0, "the table planted no declining slot");
  }

  /** Runs a condition table's kernel over {@code b}; returns whether the batch declined. */
  private static boolean checkCondition(String context, VarkaFusedKernel kernel, Batch b,
      int precision, long[] literals, RowTruth truth) {
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-decimal-cond", 0, Long.MAX_VALUE);
        DecimalVector v = vector(b, precision, allocator)) {
      SparkReading expected = spark(v, precision);
      KernelAnswer got = run(kernel, v, literals);
      if (expected.raised()) {
        assertEquals(VarkaFusedKernel.STATUS_DECIMAL_SLOT, got.status(),
            () -> context + ": Spark's reader raises, so the kernel must decline");
        return true;
      }
      assertEquals(0, got.status(), () -> context + ": Spark's reader reads every row");
      for (int i = 0; i < b.length(); i++) {
        int row = i;
        long want = truth.of(expected.unscaled()[i], b.nulls()[i]) == Truth.TRUE ? 1L : 0L;
        assertEquals(want, got.values()[0][i], () -> context + ": row " + row);
      }
      return false;
    }
  }

  @Test
  @DisplayName("a null test over the leaf reads the validity word and still checks the slots, as "
      + "Spark's IS NULL reads a valid row's value")
  void conditionTableOfTheNullTest() {
    conditionTable("d IS NOT NULL",
        precision -> new VarkaCondNodes.IsNotNull(new DecimalColumn(0, LaneType.LONG, precision)),
        new long[0], (u, isNull) -> isNull ? Truth.FALSE : Truth.TRUE);
    conditionTable("d IS NULL", precision -> new VarkaCondNodes.Not(
        new VarkaCondNodes.IsNotNull(new DecimalColumn(0, LaneType.LONG, precision))),
        new long[0], (u, isNull) -> isNull ? Truth.TRUE : Truth.FALSE);
  }

  @Test
  @DisplayName("a comparison of the leaf with a literal is the unscaled long compare")
  void conditionTableOfAComparison() {
    conditionTable("d < 5", precision -> new VarkaCondNodes.Compare(VarkaVectorIR.CompareOp.LT,
        new DecimalColumn(0, LaneType.LONG, precision), new LiteralSlot(0, LaneType.LONG)),
        new long[] {5L}, (u, isNull) -> isNull ? Truth.UNKNOWN : u < 5 ? Truth.TRUE : Truth.FALSE);
    conditionTable("d <=> 0", precision -> new VarkaCondNodes.NullSafeEqual(
        new DecimalColumn(0, LaneType.LONG, precision), new LiteralSlot(0, LaneType.LONG)),
        new long[] {0L}, (u, isNull) -> !isNull && u == 0 ? Truth.TRUE : Truth.FALSE);
  }

  @Test
  @DisplayName("the slot check declines under a rescale, a negation and abs as under the bare "
      + "leaf, and answers each in-precision row (VARKA-348)")
  void conditionTableUnderTheValueForms() {
    // d * 10^2 < 5: the rescale of DECIMAL(p, 2) against DECIMAL(p + 2, 4), at the precisions
    // where p + 2 stays within 18 digits, so the product is exact.
    conditionTable("d * 100 < 5", new int[] {1, 9, 10}, precision -> new Compare(CompareOp.LT,
            new IntArith(IntOp.MUL, Overflow.WRAP, new DecimalColumn(0, LaneType.LONG,
                precision), new LiteralSlot(1, LaneType.LONG)),
            new LiteralSlot(0, LaneType.LONG)),
        new long[] {5L, 100L},
        (u, isNull) -> isNull ? Truth.UNKNOWN : u * 100 < 5 ? Truth.TRUE : Truth.FALSE);
    conditionTable("-d < 5", precision -> new Compare(CompareOp.LT, new VarkaIntNodes.IntNeg(
            Overflow.WRAP, new DecimalColumn(0, LaneType.LONG, precision)),
            new LiteralSlot(0, LaneType.LONG)),
        new long[] {5L}, (u, isNull) -> isNull ? Truth.UNKNOWN : -u < 5 ? Truth.TRUE : Truth.FALSE);
    IntFunction<VarkaVectorIR.Cond> abs = precision -> new Compare(CompareOp.GE,
        new VarkaIntNodes.IntNeg(Overflow.WRAP, new DecimalColumn(0, LaneType.LONG, precision),
            true),
        new LiteralSlot(0, LaneType.LONG));
    RowTruth absTruth =
        (u, isNull) -> isNull ? Truth.UNKNOWN : Math.abs(u) >= 5 ? Truth.TRUE : Truth.FALSE;
    // abs under both of its lowerings: the default blend and decimalAbsLanewise's lanewise ABS.
    conditionTable("abs(d) >= 5", PRECISIONS, abs, new long[] {5L}, absTruth,
        VarkaMatrixRuns.BASE);
    conditionTable("abs(d) >= 5, lanewise", PRECISIONS, abs, new long[] {5L}, absTruth,
        VarkaMatrixRuns.BASE.toBuilder().decimalAbsLanewise(true).build());
    // (-d) IS NULL compiles to the leaf's own test (VarkaDecimalCompiler.valid), the table of
    // conditionTableOfTheNullTest.
  }

  @Test
  @DisplayName("a bad slot under a rescale in an IfElse arm the batch never takes declines")
  void slotCheckIgnoresTheArmUnderARescale() {
    for (int lanes : widths()) {
      int precision = 9;
      var d = new DecimalColumn(0, LaneType.LONG, precision);
      VarkaVectorIR.Cond inArm = new Compare(CompareOp.LT,
          new IntArith(IntOp.MUL, Overflow.WRAP, d, new LiteralSlot(3, LaneType.LONG)),
          new LiteralSlot(0, LaneType.LONG));
      VarkaVectorIR.Cond taken = new Compare(CompareOp.GT,
          new WidenLane(new ColumnRef(1, LaneType.INT)), new LiteralSlot(1, LaneType.LONG));
      VarkaVectorIR root = new VarkaChoiceNodes.IfElse(taken,
          new VarkaChoiceNodes.IfElse(inArm, new LiteralSlot(2, LaneType.LONG),
              new LiteralSlot(1, LaneType.LONG)),
          new LiteralSlot(1, LaneType.LONG));
      VarkaFusedKernel k = kernel(List.of(root), 2, 4,
          VarkaMatrixRuns.BASE.withLanesOverride(lanes)).kernel();
      for (int length : LENGTHS) {
        Batch b = batch(length, precision, false, 43L + length);
        b.slots()[length - 1] = Slot.of(-power(precision));
        KernelAnswer got = runBatch(k, b, precision, new int[length], 1,
            new long[] {5L, 0L, 1L, 100L});
        assertEquals(VarkaFusedKernel.STATUS_DECIMAL_SLOT, got.status(),
            () -> "an untaken arm's bad slot under a rescale at " + label(lanes) + ", "
                + "length " + length);
      }
    }
  }

  @Test
  @DisplayName("the planted fault: with the digit check dropped the table fails, and the rescale "
      + "of 10^17 by 10^2 wraps (row 504)")
  void plantedFaultIsCaught() {
    int precision = 17;
    for (int lanes : widths()) {
      // d * 100 < 0 over a valid slot of 10^17, one past DECIMAL(17, s): Spark's reader raises.
      VarkaVectorIR.Cond cond = new Compare(CompareOp.LT,
          new IntArith(IntOp.MUL, Overflow.WRAP, new DecimalColumn(0, LaneType.LONG, precision),
              new LiteralSlot(1, LaneType.LONG)),
          new LiteralSlot(0, LaneType.LONG));
      VarkaVectorIR root = new VarkaChoiceNodes.IfElse(cond, new LiteralSlot(2, LaneType.LONG),
          new LiteralSlot(3, LaneType.LONG));
      long[] lits = {0L, 100L, 1L, 0L};
      VarkaEmitOptions on = VarkaMatrixRuns.BASE.withLanesOverride(lanes).toBuilder()
          .dropDecimalBound(true).build();
      VarkaFusedKernel faulty = kernel(List.of(root), 1, lits.length, on).kernel();
      VarkaFusedKernel sound = kernel(List.of(root), lits.length, lanes).kernel();
      for (int length : LENGTHS) {
        int row = length - 1;
        Batch b = plain(length, false, 1L);
        b.slots()[row] = Slot.of(power(precision));
        String at = label(lanes) + ", length " + length;
        KernelAnswer good = runBatch(sound, b, precision, null, 1, lits);
        assertEquals(VarkaFusedKernel.STATUS_DECIMAL_SLOT, good.status(), () -> at);
        KernelAnswer bad = runBatch(faulty, b, precision, null, 1, lits);
        assertEquals(0, bad.status(), () -> at + ": the fault computes where Spark raises");
        // 10^19 wraps to 10^19 - 2^64 < 0, so the positive value reads as below zero.
        assertEquals(1L, bad.values()[0][row], () -> at + ": the rescale wraps");
        assertThrows(org.opentest4j.AssertionFailedError.class,
            () -> checkCondition(at, faulty, b, precision, lits,
                (u, isNull) -> isNull ? Truth.UNKNOWN : u * 100 < 0 ? Truth.TRUE : Truth.FALSE),
            () -> at + ": the slot table must fail on the planted fault");
      }
    }
  }

  @Test
  @DisplayName("the slot check under an IfElse arm is not narrowed by the arm: a filter's code "
      + "reads the column before the predicate")
  void slotCheckIgnoresTheArm() {
    // CASE WHEN i > 0 THEN d < 5 ELSE false END, with i never positive: the arm reading the leaf
    // is never taken, and the batch with a bad valid slot declines all the same.
    for (int lanes : widths()) {
      int precision = 9;
      var d = new DecimalColumn(0, LaneType.LONG, precision);
      VarkaVectorIR.Cond inArm = new VarkaCondNodes.Compare(VarkaVectorIR.CompareOp.LT, d,
          new LiteralSlot(0, LaneType.LONG));
      VarkaVectorIR.Cond taken = new VarkaCondNodes.Compare(VarkaVectorIR.CompareOp.GT,
          new WidenLane(new ColumnRef(1, LaneType.INT)), new LiteralSlot(1, LaneType.LONG));
      VarkaVectorIR root = new VarkaChoiceNodes.IfElse(taken,
          new VarkaChoiceNodes.IfElse(inArm, new LiteralSlot(2, LaneType.LONG),
              new LiteralSlot(1, LaneType.LONG)),
          new LiteralSlot(1, LaneType.LONG));
      VarkaFusedKernel k = kernel(List.of(root), 2, 3,
          VarkaMatrixRuns.BASE.withLanesOverride(lanes)).kernel();
      for (int length : LENGTHS) {
        Batch b = batch(length, precision, false, 41L + length);
        b.slots()[length - 1] = Slot.of(power(precision));
        KernelAnswer got = runBatch(k, b, precision, new int[length], 1, new long[] {5L, 0L, 1L});
        assertEquals(VarkaFusedKernel.STATUS_DECIMAL_SLOT, got.status(),
            () -> "an untaken arm's bad slot at " + label(lanes) + ", length " + length);
      }
    }
  }

  /** {@code b} as a vector, read by the kernel; the vector is closed before the answer returns. */
  private static KernelAnswer runBatch(VarkaFusedKernel k, Batch b, int precision, int[] ints,
      int outputs, long[] literals) {
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-decimal-load", 0, Long.MAX_VALUE);
        DecimalVector v = vector(b, precision, allocator)) {
      return run(k, v, ints, outputs, literals);
    }
  }

  /** {@code length} in-precision slots, row 5 null and holding zero when {@code masked}. */
  private static Batch plain(int length, boolean masked, long value) {
    var slots = new Slot[length];
    var nulls = new boolean[length];
    for (int i = 0; i < length; i++) {
      slots[i] = Slot.of(value + i);
      nulls[i] = masked && i == 5;
    }
    if (masked) {
      slots[5] = Slot.of(0L);
    }
    return new Batch(slots, nulls);
  }

  @Test
  @DisplayName("under exactRefusalStatus a body of the slot check and a range guard names the "
      + "reason that fired, and by default both")
  void twoReasonsUnderExactStatus() {
    int precision = 9;
    var roots = List.<VarkaVectorIR>of(
        new GuardedRange(new DecimalColumn(0, LaneType.LONG, precision), -1000L, 1000L));
    int slot = VarkaFusedKernel.STATUS_DECIMAL_SLOT;
    int range = VarkaFusedKernel.STATUS_VALUE_RANGE;
    // A wrong high word over a low word inside the range, so that only the slot check fires.
    Slot badSlot = new Slot(5L, 1L);
    Slot farValue = Slot.of(5000L);
    for (int lanes : widths()) {
      for (boolean exact : new boolean[] {false, true}) {
        var options = VarkaMatrixRuns.BASE.withLanesOverride(lanes).withExactRefusalStatus(exact);
        VarkaFusedKernel k = kernel(roots, 1, 0, options).kernel();
        for (boolean masked : new boolean[] {false, true}) {
          for (int row : new int[] {0, 36}) {
            String at = label(lanes) + ", exact " + exact + ", masked " + masked + ", row "
                + row;
            assertEquals(0, runBatch(k, plain(37, masked, -10L), precision, null, 1,
                new long[0]).status(), at);
            Batch b = plain(37, masked, -10L);
            b.slots()[row] = badSlot;
            assertEquals(exact ? slot : slot | range,
                runBatch(k, b, precision, null, 1, new long[0]).status(), at + ", a bad slot");
            b = plain(37, masked, -10L);
            b.slots()[row] = farValue;
            assertEquals(exact ? range : slot | range,
                runBatch(k, b, precision, null, 1, new long[0]).status(), at + ", a far value");
            b.slots()[row == 0 ? 36 : 0] = badSlot;
            assertEquals(slot | range,
                runBatch(k, b, precision, null, 1, new long[0]).status(), at + ", both");
          }
        }
      }
    }
  }

  @Test
  @DisplayName("a kernel split into groups by the method byte budget loads and checks the leaf "
      + "in each group's body")
  void perGroupBodiesUnderTheBudget() {
    int precision = 18;
    int outputs = 6;
    var d = new DecimalColumn(0, LaneType.LONG, precision);
    var roots = new ArrayList<VarkaVectorIR>();
    long[] literals = new long[outputs];
    for (int o = 0; o < outputs; o++) {
      roots.add(new IntArith(IntOp.ADD, Overflow.WRAP, d, new LiteralSlot(o, LaneType.LONG)));
      literals[o] = 100L * (o + 1);
    }
    for (int lanes : widths()) {
      var whole = VarkaMatrixRuns.BASE.withLanesOverride(lanes).withSeveralKernels(false);
      // Halfway between the longest method of one output's class and of the six outputs' unsplit
      // one: a group of one fits, and the six need more than one group.
      int budget = (longestMethod(VarkaEmitterFixtures.emit(roots.subList(0, 1), 1, 1, whole)
          .bytes()) + longestMethod(VarkaEmitterFixtures.emit(roots, 1, outputs, whole).bytes()))
          / 2;
      var options = whole.withMethodByteBudget(budget);
      var emitted = VarkaEmitterFixtures.emit(roots, 1, outputs, options);
      List<String> loops = VarkaEmitterTestSupport.methodNames(emitted.bytes()).stream()
          .filter(m -> m.startsWith("loopDense")).toList();
      assertTrue(loops.size() >= 2,
          () -> "no split at " + label(lanes) + " under " + budget + " bytes: " + loops);
      for (String loop : loops) {
        assertTrue(VarkaEmitterTestSupport.invocationCount(emitted.bytes(), loop,
            "jdk.incubator.vector.VectorShuffle", List.of()) > 0,
            () -> loop + " builds no decimal shuffle at " + label(lanes));
      }
      VarkaFusedKernel k = kernel(roots, 1, outputs, options).kernel();
      for (int length : LENGTHS) {
        for (boolean masked : new boolean[] {false, true}) {
          String at = label(lanes) + ", length " + length + ", masked " + masked;
          Batch b = batch(length, precision, masked, 17L * lanes + length);
          KernelAnswer got = runBatch(k, b, precision, null, outputs, literals);
          assertEquals(0, got.status(), at);
          for (int o = 0; o < outputs; o++) {
            for (int i = 0; i < length; i++) {
              if (!b.nulls()[i]) {
                assertEquals(b.slots()[i].lo() + literals[o], got.values()[o][i],
                    at + ", output " + o + ", row " + i);
              }
            }
          }
          for (int row : positions(length)) {
            Batch bad = batch(length, precision, masked, 17L * lanes + length);
            bad.slots()[row] = new Slot(5L, 1L);
            bad.nulls()[row] = false;
            assertEquals(VarkaFusedKernel.STATUS_DECIMAL_SLOT,
                runBatch(k, bad, precision, null, outputs, literals).status(),
                at + ", a bad slot at row " + row);
          }
        }
      }
    }
  }

  /** The bytecode length of the class's longest method. */
  private static int longestMethod(byte[] bytes) {
    int longest = 0;
    for (MethodModel m : ClassFile.of().parse(bytes).methods()) {
      if (m.code().orElse(null) instanceof CodeAttribute code) {
        longest = Math.max(longest, code.codeLength());
      }
    }
    return longest;
  }

  @Test
  @DisplayName("an int column widened beside the leaf takes the mixed epilogue and keeps the check")
  void mixedLanesBesideTheLeaf() {
    for (int precision : PRECISIONS) {
      var roots = List.<VarkaVectorIR>of(new IntArith(IntOp.ADD, Overflow.WRAP,
          new DecimalColumn(0, LaneType.LONG, precision),
          new WidenLane(new ColumnRef(1), LaneType.LONG)));
      for (int lanes : widths()) {
        var options = VarkaMatrixRuns.BASE.withLanesOverride(lanes);
        assertTrue(VarkaKernelPlan.of(roots, options).mixed(), "not a mixed kernel");
        VarkaFusedKernel k = kernel(roots, 2, 0, options).kernel();
        for (int length : LENGTHS) {
          int[] ints = IntStream.range(0, length).map(i -> i * 7919 - 50_000).toArray();
          for (boolean masked : new boolean[] {false, true}) {
            String at = "precision " + precision + ", " + label(lanes) + ", length " + length
                + ", masked " + masked;
            long seed = 13L * lanes + precision + length;
            Batch b = batch(length, precision, masked, seed);
            KernelAnswer got = runBatch(k, b, precision, ints, 1, new long[0]);
            assertEquals(0, got.status(), at);
            for (int i = 0; i < length; i++) {
              assertEquals(!b.nulls()[i], got.valid()[0][i], at + ", validity of row " + i);
              if (!b.nulls()[i]) {
                assertEquals(b.slots()[i].lo() + ints[i], got.values()[0][i], at + ", row " + i);
              }
            }
            for (int row : positions(length)) {
              for (Slot slot : declining(precision)) {
                Batch bad = batch(length, precision, masked, seed);
                bad.slots()[row] = slot;
                bad.nulls()[row] = false;
                assertEquals(VarkaFusedKernel.STATUS_DECIMAL_SLOT,
                    runBatch(k, bad, precision, ints, 1, new long[0]).status(),
                    at + ", " + slot + " at row " + row);
                bad.nulls()[row] = true;
                assertEquals(0, runBatch(k, bad, precision, ints, 1, new long[0]).status(),
                    at + ", " + slot + " under a null at row " + row);
              }
            }
          }
        }
      }
    }
  }

  @Test
  @DisplayName("an all-null batch reads no slot and does not decline")
  void allNull() {
    for (int lanes : widths()) {
      var k = kernel(List.of(new DecimalColumn(0, LaneType.LONG, 9)), 0, lanes).kernel();
      Slot[] slots = new Slot[37];
      boolean[] nulls = new boolean[37];
      for (int i = 0; i < slots.length; i++) {
        slots[i] = new Slot(power(9), 1L);
        nulls[i] = true;
      }
      assertFalse(check("all null at " + label(lanes), k, new Batch(slots, nulls), 9,
          new long[0], x -> x));
    }
  }

  @Test
  @DisplayName("the mapping fault injector moves a decimal column's segment: mapped short the last "
      + "group's load fails, mapped long the sanitizer names the column")
  void misdescribedMapping() {
    // A condition root writes its selection bitmap alone, so the decimal column's is the only
    // data segment the kernel maps, and a failure can only be that segment's.
    List<VarkaVectorIR> roots = List.of(new Compare(CompareOp.GT,
        new DecimalColumn(0, LaneType.LONG, 9), new LiteralSlot(0, LaneType.LONG)));
    // A whole number of lane groups at every width: the dense loop's last loads end at the
    // batch's last byte, which a short mapping cuts.
    int length = 64;
    for (int lanes : widths()) {
      for (boolean masked : new boolean[] {false, true}) {
        Batch b = batch(length, 9, masked, 31L * lanes + (masked ? 1 : 0));
        var base = VarkaMatrixRuns.BASE.withLanesOverride(lanes);
        try (BufferAllocator allocator =
                 ArrowUtils.rootAllocator().newChildAllocator("dec-fault", 0, Long.MAX_VALUE);
             DecimalVector v = vector(b, 9, allocator)) {
          String at = label(lanes) + ", masked " + masked;
          VarkaFusedKernel exact = kernel(roots, 1, 1, base).kernel();
          assertEquals(0, run(exact, v, new long[] {0L}).status(), at);
          VarkaFusedKernel shortMapped =
              kernel(roots, 1, 1, base.withMisdescribeDataBytes(-4)).kernel();
          assertThrows(IndexOutOfBoundsException.class,
              () -> run(shortMapped, v, new long[] {0L}), at);
          if (VarkaMemorySanitizer.ENABLED) {
            VarkaFusedKernel longMapped =
                kernel(roots, 1, 1, base.withMisdescribeDataBytes(4096)).kernel();
            var violation = assertThrows(VarkaMemoryViolation.class,
                () -> run(longMapped, v, new long[] {0L}), at);
            assertTrue(violation.getMessage().contains("the nearest is input data 0"),
                violation.getMessage());
          }
        }
      }
    }
  }
}
