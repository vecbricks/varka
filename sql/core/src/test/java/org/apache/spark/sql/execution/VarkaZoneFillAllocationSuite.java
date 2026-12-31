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

package org.apache.spark.sql.execution;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Hour;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAllocationSampler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMemorySanitizer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.execution.columnar.VarkaCacheBatches;
import org.apache.spark.sql.execution.varka.VarkaRangedArrowColumnVector;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.util.ArrowUtils;
import org.apache.spark.sql.vectorized.ArrowColumnVector;
import org.apache.spark.sql.vectorized.ColumnVector;
import org.apache.spark.sql.vectorized.ColumnarBatch;

/**
 * That preparing a batch for a time zone kernel allocates nothing once the code is compiled: the
 * column's addresses, the pass over its rows for the least and the greatest instant, and the
 * offsets between them. The batches are long and short, with nulls and without, and one carries
 * its range as a batch of the Arrow cache does, one after the other, as a query's may be: code
 * that C2 compiled for one kind alone may leave a call, and a vector object with it, in the path
 * of another. In a JVM of its own, where no other suite has run the vector code first.
 */
@VarkaSuite(ownJvm = true, jvmFlags = {"-XX:+IgnoreUnrecognizedVMOptions",
    "-Dvarka.warmup.vectorTemplates=true"})
public final class VarkaZoneFillAllocationSuite {

  private static final int FILLS = 1000;

  private static final int ROUNDS = 100;

  private static final long JUNE_2021 = 1_622_505_600_000_000L;

  private static ColumnarBatch batch(BufferAllocator allocator, int rows, boolean nulls) {
    var ts = new TimeStampMicroTZVector("ts", allocator, "UTC");
    ts.allocateNew(rows);
    for (int i = 0; i < rows; i++) {
      ts.set(i, JUNE_2021 + i * 86_400_000_000L % 15_000_000_000_000L);
      if (nulls && i % 10 == 3) {
        ts.setNull(i);
      }
    }
    ts.setValueCount(rows);
    return new ColumnarBatch(new ColumnVector[] {new ArrowColumnVector(ts)}, rows);
  }

  /** {@code plain}'s rows, with the range that {@link #batch} spreads them over. */
  private static ColumnarBatch ranged(ColumnarBatch plain) {
    var vector = ((ArrowColumnVector) plain.column(0)).getValueVector();
    return new ColumnarBatch(new ColumnVector[] {new VarkaRangedArrowColumnVector(
        vector, JUNE_2021, JUNE_2021 + 15_000_000_000_000L)}, plain.numRows());
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("a batch's fill allocates nothing after a mix of long and short batches")
  void fillAllocatesNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "no per-thread allocation counter");
    assumeFalse(VarkaMemorySanitizer.ENABLED, "the sanitizer lists each buffer of a batch");
    Attribute ts = VarkaSqlResolve.column("ts", DataTypes.TimestampType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(ts)).toSeq();
    Seq<NamedExpression> list = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(
        new Hour(ts, Option.apply("America/Los_Angeles")), "h"))).toSeq();
    VarkaCacheBatches.inTask(() -> {
      try (var allocator = ArrowUtils.rootAllocator().newChildAllocator("test", 0, 1L << 24)) {
        var batches = List.of(batch(allocator, 4096, false), batch(allocator, 4096, true),
            batch(allocator, 3, false), batch(allocator, 5, true), batch(allocator, 700, true),
            ranged(batch(allocator, 4096, true)))
            .toArray(ColumnarBatch[]::new);
        try {
          var evaluator = new VarkaKernelEvaluator(list, columns, false, "test");
          long least = Long.MAX_VALUE;
          for (int round = 0; round < ROUNDS
              && least > VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES; round++) {
            long before = VarkaAllocationSampler.allocatedBytes();
            fill(evaluator, batches);
            least = Math.min(least, VarkaAllocationSampler.allocatedBytes() - before);
          }
          // Under five bytes a fill: a reading itself may allocate, and no object is so small.
          assertTrue(least <= VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES,
              FILLS + " fills allocated " + least + " bytes at the least");
        } finally {
          for (ColumnarBatch b : batches) {
            b.close();
          }
        }
      }
      return null;
    });
  }

  /** The pass over each batch's ranges and the fill from them. */
  private static void fill(VarkaKernelEvaluator evaluator, ColumnarBatch[] batches) {
    for (int i = 0; i < FILLS; i++) {
      ColumnarBatch batch = batches[i % batches.length];
      evaluator.batchRunner(batch).fill(batch, batch.numRows());
    }
  }
}
