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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.NanosForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.SparkAnswers;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.TimestampLTZNanosType;
import org.apache.spark.sql.types.TimestampNTZNanosType;
import org.apache.spark.unsafe.types.TimestampNanosVal;

/**
 * The two forms of a kernel that only copies long columns, {@link VarkaEmitOptions#nanosForm}
 * (VARKA-699): the cast of a nanosecond timestamp to microseconds under each, against Spark's; the
 * code of the scalar one; the kernels that keep their vectors; and where the default takes which.
 *
 * <p>In its own JVM, since it runs three widths.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaNanosFormSuite {

  private static final String CLASS_NAME =
      "org.apache.spark.sql.varka.execution.VarkaNanosForm";

  private static final int[] LANES = {2, 4, 8};

  /** The ends of a long, those of the types' years 1 to 9999, and both sides of the epoch. */
  private static final long[] MICROS = {Long.MIN_VALUE, Long.MAX_VALUE, -62_135_596_800_000_000L,
      253_402_300_799_999_999L, -1L, 0L, 1L, Long.MIN_VALUE + 1, 1_615_716_000_000_000L};

  /** The literal slots of a floor to seven digits, the most a kernel here has. */
  private static final int LITERALS = 3;

  private static final ColumnRef FIRST = new ColumnRef(0, LaneType.LONG);
  private static final ColumnRef SECOND = new ColumnRef(1, LaneType.LONG);

  private static byte[] emit(List<VarkaVectorIR> roots, VarkaEmitOptions options) {
    return VarkaLoopEmitter.emit(CLASS_NAME, roots, 2, LITERALS, null, null, options);
  }

  private static DataType microsType(DataType nanos) {
    return nanos instanceof TimestampNTZNanosType
        ? DataTypes.TimestampNTZType : DataTypes.TimestampType;
  }

  private static Expression cast(Expression child, DataType to) {
    return new Cast(child, to, Option.apply("UTC"), EvalMode.LEGACY());
  }

  /** The outputs the compiler gives the cast of a {@code from} column to {@code to}. */
  private static List<VarkaVectorIR> outputs(DataType from, DataType to) {
    Attribute column = VarkaSqlResolve.column("t", from);
    return VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(
            List.of(VarkaSqlResolve.named(cast(column, to), "o"))).toSeq(),
        CollectionConverters.asScala(List.of(column)).toSeq(),
        VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(4))
        .orElseThrow().outputs();
  }

  /** Spark's cast of the value of {@code micros} and {@code nanos}, of type {@code from}. */
  private static long spark(long micros, int nanos, DataType from) {
    var value = new Literal(TimestampNanosVal.fromParts(micros, (short) nanos), from);
    return (Long) cast(value, microsType(from)).eval(null);
  }

  private static SparkAnswers sparkAnswers(DataType from) {
    return new SparkAnswers() {
      @Override
      public VarkaKernelChecks.Answer answer(int output, long[] row, boolean[] isNull) {
        if (isNull[output]) {
          return new VarkaKernelChecks.Answer.Null();
        }
        long floored = spark(row[output], 999, from);
        assertEquals(spark(row[output], 0, from), floored);
        return new VarkaKernelChecks.Answer.Value(floored);
      }

      @Override
      public String sql(int output) {
        return "CAST(t" + output + " AS " + microsType(from).sql() + ")";
      }
    };
  }

  @Test
  @DisplayName("under each form, at 2, 4 and 8 lanes, the cast to microseconds is Spark's over the "
      + "whole long, with nulls and without, whatever rows are left past the last whole group")
  void sparksCast() {
    var patterns = new LinkedHashMap<String, IntPredicate>();
    patterns.put("no null", i -> false);
    patterns.put("one row in three null", i -> i % 3 == 1);
    patterns.put("every row null", i -> true);
    for (DataType from : List.of(new TimestampNTZNanosType(9), new TimestampLTZNanosType(9))) {
      assertEquals(List.of(FIRST), outputs(from, microsType(from)));
    }
    var spark = Map.of(1, sparkAnswers(new TimestampNTZNanosType(9)),
        2, sparkAnswers(new TimestampLTZNanosType(9)));
    for (List<VarkaVectorIR> roots : List.of(List.<VarkaVectorIR>of(FIRST),
        List.<VarkaVectorIR>of(FIRST, SECOND))) {
      for (NanosForm form : List.of(NanosForm.PARTS, NanosForm.SCALAR)) {
        for (int lanes : LANES) {
          byte[] bytes =
              emit(roots, VarkaMatrixRuns.BASE.withLanesOverride(lanes).withNanosForm(form));
          for (int length : new int[] {1, 7, 8, 9, 65, 200}) {
            for (Map.Entry<String, IntPredicate> pattern : patterns.entrySet()) {
              var data = new long[2][length];
              var nulls = new boolean[2][length];
              for (int i = 0; i < length; i++) {
                data[0][i] = MICROS[i % MICROS.length];
                data[1][i] = MICROS[(i + 1) % MICROS.length];
                nulls[0][i] = pattern.getValue().test(i);
                nulls[1][i] = pattern.getValue().test(i + 1);
              }
              String what = roots.size() + " columns by " + form + " at " + lanes + " lanes, "
                  + length + " rows, " + pattern.getKey();
              assertTrue(VarkaKernelChecks.runAndCompareLong(what, CLASS_NAME, bytes, roots, 2,
                  new long[LITERALS], new LongBatch(length, nulls, data, false), false,
                  spark.get(roots.size())), what + " declined");
            }
          }
        }
      }
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("the scalar form calls nothing of a vector, and the other loads and stores one")
  void structure() {
    for (int lanes : LANES) {
      var options = VarkaEmitOptions.DEFAULTS.withLanesOverride(lanes);
      byte[] parts = emit(List.of(FIRST), options.withNanosForm(NanosForm.PARTS));
      byte[] scalar = emit(List.of(FIRST), options.withNanosForm(NanosForm.SCALAR));
      String vectors = "jdk.incubator.vector.LongVector";
      String memory = "java.lang.foreign.MemorySegment";
      assertEquals(List.of("fromMemorySegment", "intoMemorySegment"),
          List.copyOf(VarkaEmitterTestSupport.invokedNames(parts, vectors)));
      assertTrue(VarkaEmitterTestSupport.invokedNames(scalar, vectors).isEmpty());
      for (String method : List.of(VarkaMethodNames.loop(true, 0),
          VarkaMethodNames.loop(false, 0))) {
        assertEquals(0, VarkaEmitterTestSupport.invocationCount(parts, method, memory));
        // One read and one write a row.
        assertEquals(2, VarkaEmitterTestSupport.invocationCount(scalar, method, memory));
      }
    }
  }

  @Test
  @DisplayName("a kernel with any other output keeps its bytes under the scalar form, and so does "
      + "a copy whose loop writes the validity")
  void whatKeepsItsVectors() {
    var base = VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(4);
    var nanos = new TimestampNTZNanosType(9);
    var sum = new IntArith(IntOp.ADD, Overflow.WRAP, FIRST, SECOND);
    var kept = new ArrayList<List<VarkaVectorIR>>();
    kept.add(List.of(FIRST, sum));
    // To 7 digits: the first word is copied, and the second is floored.
    kept.add(outputs(nanos, new TimestampNTZNanosType(7)));
    kept.add(List.of(new ColumnRef(0, LaneType.INT)));
    kept.add(List.of(new ColumnRef(0, LaneType.DOUBLE)));
    for (List<VarkaVectorIR> roots : kept) {
      assertArrayEquals(emit(roots, base.withNanosForm(NanosForm.PARTS)),
          emit(roots, base.withNanosForm(NanosForm.SCALAR)), roots.toString());
    }
    var inLoop = base.toBuilder().denseValidityOnce(false).validityByBitmap(false).build();
    assertArrayEquals(emit(List.of(FIRST), inLoop.withNanosForm(NanosForm.PARTS)),
        emit(List.of(FIRST), inLoop.withNanosForm(NanosForm.SCALAR)));
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("AUTO is scalar at eight long lanes alone, and a named form is itself")
  void autoFollowsTheLanes() {
    // Sixteen long lanes are no species, so the kernel bakes no count.
    for (int lanes : new int[] {2, 4, 8, 16}) {
      var options = VarkaEmitOptions.DEFAULTS.withLanesOverride(lanes);
      assertEquals(lanes == 8 ? NanosForm.SCALAR : NanosForm.PARTS,
          VarkaScalarCopy.form(options.withNanosForm(NanosForm.AUTO)), lanes + " lanes");
      for (NanosForm named : List.of(NanosForm.PARTS, NanosForm.SCALAR)) {
        assertEquals(named, VarkaScalarCopy.form(options.withNanosForm(named)));
      }
    }
    assertEquals(NanosForm.PARTS, VarkaScalarCopy.form(VarkaEmitOptions.DEFAULTS
        .withNanosForm(NanosForm.AUTO).withLanesOverride(8).withValidityByWidth(false)));
  }

  @Test
  @DisplayName("a warm-up calls the scalar form past C2's thresholds before the kernel serves")
  void warmsUp() throws InterruptedException {
    assumeTrue(VarkaKernelWarmup.canWarm(), "this JVM cannot warm kernels");
    var key = new VarkaShapeKey(
        List.of(FIRST), 1, 0, VarkaMatrixRuns.BASE.withNanosForm(NanosForm.SCALAR), true);
    var entry = new VarkaShapeCacheImpl(8)
        .getOrEmit(getClass().getClassLoader(), key, "nanos-form-suite").entry();
    assertTrue(entry.warmth().tryClaim());
    int rows = 1000;
    try (Arena arena = Arena.ofConfined()) {
      var in = VarkaEmitterFixtures.makeLongInput(arena, rows, i -> i % 3 == 1, i -> i, false);
      assertTrue(VarkaKernelWarmup.start(entry.warmth(), entry.shapeHash(), entry.newKernel(), true,
          new long[] {in.data().address()}, new long[] {in.validity().address()},
          new int[] {(rows + 1) / 3}, new int[] {8}, true, rows, new int[] {8}, new int[0],
          new long[0]));
    }
    assertTrue(VarkaKernelWarmup.awaitIdle(150_000), "the warm-up did not finish");
    var outcome = VarkaKernelWarmup.recentOutcomes().getLast();
    assertEquals(entry.shapeHash(), outcome.shapeHash());
    assertTrue(entry.warmth().ready());
    // With no box to watch, the calls are all it goes by. Should an interpreted read allocate
    // after all, the warm-up sees the compile itself.
    assertTrue(outcome.calls() >= VarkaKernelWarmup.SPIN_CALLS
        || outcome.state() == VarkaKernelWarmth.State.COMPILED, outcome.toString());
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("once compiled, the scalar form allocates under a byte a row")
  void allocatesNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    int rows = 4096;
    int calls = 1000;
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(List.of(FIRST), 1, 0,
        VarkaEmitOptions.DEFAULTS.withNanosForm(NanosForm.SCALAR)));
    try (Arena arena = Arena.ofConfined()) {
      var in = VarkaEmitterFixtures.makeLongInput(arena, rows, i -> false, i -> i, false);
      var out = VarkaEmitterFixtures.makeLongOutput(arena, rows);
      long[] src = {in.data().address()};
      long[] dst = {out.data().address()};
      long[] dstValidity = {out.validity().address()};
      long least = Long.MAX_VALUE;
      long start = System.nanoTime();
      // C2 has half a minute to compile the kernel.
      while (least >= (long) calls * rows && System.nanoTime() - start < 30_000_000_000L) {
        long before = VarkaAllocationSampler.allocatedBytes();
        for (int i = 0; i < calls; i++) {
          assertEquals(0, loaded.kernel().run(src, new long[1], new int[1], dst, dstValidity,
              new int[0], new long[0], rows));
        }
        least = Math.min(least, VarkaAllocationSampler.allocatedBytes() - before);
      }
      assertFalse(least >= (long) calls * rows, calls + " batches of " + rows
          + " rows allocated " + least + " bytes at the least");
    } finally {
      loaded.loader().release();
    }
  }
}
