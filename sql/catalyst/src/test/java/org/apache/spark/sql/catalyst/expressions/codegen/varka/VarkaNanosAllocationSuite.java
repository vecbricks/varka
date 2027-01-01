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
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.List;

import jdk.incubator.vector.LongVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDerivedInput;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.TimeType;
import org.apache.spark.sql.types.TimestampNTZNanosType;

/**
 * That the kernels over the two words of a nanosecond timestamp are vector code once compiled, at
 * the host's own width of 256 bits or more. An operation that C2 does not lower, or a call it
 * refuses to inline, runs in Java: the answers stay right, and each lane group allocates a vector
 * or a mask. A compiled kernel allocates under a byte a row.
 *
 * <p>In a JVM of its own, with the template warm-up pinned on. At two long lanes on x86 the masks
 * of the comparisons do allocate, so the suite asks for four.
 *
 * <p>The kernels are those a session gets on this host ({@link VarkaHostOptions}): the level
 * decides whether a long division converts to {@code DOUBLE} and back, which allocates on an x86
 * CPU without AVX512DQ.
 */
@VarkaSuite(ownJvm = true, jvmFlags = {"-Dvarka.warmup.vectorTemplates=true"})
public final class VarkaNanosAllocationSuite {

  private static final int ROWS = 4096;

  private static final int CALLS = 1000;

  /** How long C2 has to compile a kernel before its least reading is taken as its last. */
  private static final long COMPILE_NANOS = 30_000_000_000L;

  // The words of a timestamp.
  private static final VarkaVectorIR MICROS = new ColumnRef(0, LaneType.LONG);
  private static final VarkaVectorIR WITHIN =
      new WidenLane(new ColumnRef(1, LaneType.SHORT), LaneType.LONG);

  /** The columns of the kernels written in SQL: a count, a time of day and two timestamps. */
  private static final List<Attribute> COLUMNS = List.of(
      VarkaSqlResolve.column("l", DataTypes.LongType),
      VarkaSqlResolve.column("t9", new TimeType(9)),
      VarkaSqlResolve.column("n9", new TimestampNTZNanosType(9)),
      VarkaSqlResolve.column("m9", new TimestampNTZNanosType(9)));

  /**
   * Holds each output of {@code sql} over {@link #COLUMNS}, compiled as a session on this host
   * compiles it, to under a byte a row. A timestamp has two outputs, one a word, and each is a
   * kernel here. {@code first} is the first row's value of every long input.
   */
  private static void allocatesNoVector(String sql, long first) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
    Seq<Attribute> columns = CollectionConverters.asScala(COLUMNS).toSeq();
    var plan = SQLConf.withExistingConf(conf, () -> VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(
            VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, columns), "o"))).toSeq(),
        columns, VarkaHostOptions.session()).orElseThrow());
    var inputs = new LaneType[plan.inputOrdinals().size()];
    Arrays.fill(inputs, LaneType.LONG);
    for (VarkaDerivedInput d : plan.derivedInputs()) {
      if (d.kind() == VarkaDerivedKind.NANOS_WITHIN_MICRO) {
        inputs[d.inputIndex()] = LaneType.SHORT;
      }
    }
    for (int i = 0; i < plan.outputs().size(); i++) {
      allocatesNoVector(sql + ", output " + i, plan.outputs().get(i), List.of(inputs), first,
          VarkaEmitterNanosSuite.ints(plan), VarkaEmitterNanosSuite.longs(plan));
    }
  }

  /** The same of {@code root} over the two words of one timestamp. */
  private static void allocatesNoVector(
      String name, VarkaVectorIR root, int[] ints, long[] literals) {
    allocatesNoVector(name, root, List.of(LaneType.LONG, LaneType.SHORT), -9_999_999_999L, ints,
        literals);
  }

  /**
   * Holds {@code root} to under a byte a row: the least of the rounds of {@link #CALLS} batches,
   * which end at the first one under it. An input of the long lane counts up from {@code first},
   * and one of the short lane is the nanoseconds within a microsecond. Two long inputs differ in
   * most rows, either way, and are equal in the others.
   */
  private static void allocatesNoVector(String name, VarkaVectorIR root, List<LaneType> inputs,
      long first, int[] ints, long[] literals) {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    int lanes = LongVector.SPECIES_PREFERRED.length();
    assumeTrue(lanes >= 4, lanes + " long lanes at the host's width, not 4");
    VarkaEmitOptions options = VarkaHostOptions.session().withLanesOverride(lanes);
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(List.of(root), inputs.size(),
        Math.max(ints.length, literals.length), options));
    try (Arena arena = Arena.ofConfined()) {
      var src = new long[inputs.size()];
      for (int c = 0; c < src.length; c++) {
        int column = c;
        if (inputs.get(c) == LaneType.LONG) {
          src[c] = VarkaEmitterFixtures.makeLongInput(arena, ROWS, i -> false,
              i -> first + i * 7_919_003L + column * (i % 3 - 1), false).data().address();
        } else {
          MemorySegment within = VarkaEmitterFixtures.alloc(arena, ROWS * 2L);
          for (int i = 0; i < ROWS; i++) {
            within.setAtIndex(ValueLayout.JAVA_SHORT, i, (short) ((i + column) % 1000));
          }
          src[c] = within.address();
        }
      }
      // Room for a decimal's slot of sixteen bytes a row.
      var out = VarkaEmitterFixtures.makeLongOutput(arena, 2 * ROWS);
      var srcValidity = new long[src.length];
      var nullCounts = new int[src.length];
      long[] dst = {out.data().address()};
      long[] dstValidity = {out.validity().address()};
      long scratch = VarkaEmitterTestSupport.scratch(loaded.kernel(), ROWS);
      long least = Long.MAX_VALUE;
      long start = System.nanoTime();
      while (least >= (long) CALLS * ROWS && System.nanoTime() - start < COMPILE_NANOS) {
        long before = VarkaAllocationSampler.allocatedBytes();
        for (int i = 0; i < CALLS; i++) {
          assertEquals(0, loaded.kernel().run(src, srcValidity, nullCounts, dst, dstValidity,
              ints, literals, ROWS, scratch));
        }
        least = Math.min(least, VarkaAllocationSampler.allocatedBytes() - before);
      }
      assertTrue(least < (long) CALLS * ROWS, name + ": " + CALLS + " batches of " + ROWS
          + " rows allocated " + least + " bytes at the least, at " + lanes + " long lanes"
          + " and emit level " + options.useAVX() + " on " + VarkaHostIsa.host());
    } finally {
      loaded.loader().release();
    }
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("extract(SECOND), whose two divisions are the largest arithmetic over the words")
  void seconds() {
    var plan = VarkaEmitterNanosSuite.seconds(VarkaHostOptions.session());
    allocatesNoVector("extract(SECOND)", plan.outputs().getFirst(),
        VarkaEmitterNanosSuite.ints(plan), VarkaEmitterNanosSuite.longs(plan));
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("the timestamps that a division by a thousand makes: of a count of nanoseconds, of "
      + "a sum with one and of a TIME")
  void dividedCounts() {
    allocatesNoVector("timestamp_nanos(l)", -9_999_999_999L);
    allocatesNoVector("timestampadd(NANOSECOND, l, n9)", -9_999_999_999L);
    // A TIME counts up from midnight.
    allocatesNoVector("CAST(t9 AS TIMESTAMP_NTZ(9))", 0L);
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("unix_nanos, a product of two words")
  void unixNanos() {
    allocatesNoVector("unix_nanos(n9)", -9_999_999_999L);
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("least and CASE over two columns")
  void choices() {
    allocatesNoVector("least(n9, m9)", -9_999_999_999L);
    allocatesNoVector("CASE WHEN n9 < m9 THEN m9 ELSE n9 END", -9_999_999_999L);
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("the hashes, which read the second word at the int width")
  void hashes() {
    for (boolean xxh64 : List.of(false, true)) {
      var plan = VarkaEmitterNanosSuite.hash(xxh64, true, VarkaHostOptions.session());
      allocatesNoVector(xxh64 ? "xxhash64" : "hash", plan.outputs().getFirst(),
          VarkaEmitterNanosSuite.ints(plan), VarkaEmitterNanosSuite.longs(plan));
    }
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("an IN of eight values, the largest condition over the words")
  void in() {
    var literals = new long[16];
    Cond any = null;
    for (int k = 0; k < 8; k++) {
      literals[2 * k] = k * 7_919_003L;
      literals[2 * k + 1] = 100L + k;
      Cond one = NanosWords.compare(CompareOp.EQ, MICROS, WITHIN,
          new LiteralSlot(2 * k, LaneType.LONG), new LiteralSlot(2 * k + 1, LaneType.LONG));
      any = any == null ? one : new Or(any, one);
    }
    allocatesNoVector("IN of eight values", any, new int[0], literals);
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("each word of a greatest, the null test of a computed operand included")
  void pick() {
    var micros = new LiteralSlot(0, LaneType.LONG);
    var within = new LiteralSlot(1, LaneType.LONG);
    // The value is the second operand, its null told by a comparison with itself.
    Cond keep = new Or(NanosWords.compare(CompareOp.GE, micros, within, MICROS, WITHIN),
        new IsNull(new Compare(CompareOp.EQ, MICROS, MICROS)));
    long[] literals = {5_000_000_000L, 500L};
    allocatesNoVector("the microseconds of greatest", new IfElse(keep, micros, MICROS),
        new int[0], literals);
    allocatesNoVector("the nanoseconds of greatest",
        new NarrowLane(new IfElse(keep, within, WITHIN), LaneType.SHORT), new int[0], literals);
  }
}
