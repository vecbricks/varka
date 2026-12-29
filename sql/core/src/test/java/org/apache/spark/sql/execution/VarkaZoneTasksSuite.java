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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Hour;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.execution.columnar.VarkaCacheBatches;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.util.ArrowUtils;
import org.apache.spark.sql.vectorized.ArrowColumnVector;
import org.apache.spark.sql.vectorized.ColumnVector;
import org.apache.spark.sql.vectorized.ColumnarBatch;

/**
 * Two tasks at once, of one expression in two time zones. The zone is no part of a kernel's shape,
 * so the tasks run one generated class, and each must read the offsets of its own zone.
 */
@VarkaSuite
public final class VarkaZoneTasksSuite {

  private static final int ROWS = 1001;

  /** The months of the batches: each task's next batch has other offsets than its last. */
  private static final List<LocalDate> MONTHS = List.of(LocalDate.of(2021, 6, 1),
      LocalDate.of(2021, 12, 1), LocalDate.of(2021, 3, 10), LocalDate.of(2021, 10, 20));

  /** One task: its own evaluator, and so its own runner and arguments. */
  private record Task(String zone, CyclicBarrier filled) implements Callable<Class<?>> {

    /** Serves every batch and returns the class of the kernel that did. */
    @Override
    public Class<?> call() {
      return VarkaCacheBatches.inTask(this::serve);
    }

    private Class<?> serve() {
      Attribute ts = VarkaSqlResolve.column("ts", DataTypes.TimestampType);
      Seq<Attribute> columns = CollectionConverters.asScala(List.of(ts)).toSeq();
      Seq<NamedExpression> list = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(
          new Hour(ts, Option.apply(zone)), "h"))).toSeq();
      var evaluator = new VarkaKernelEvaluator(list, columns, false, "test");
      try (var allocator = ArrowUtils.rootAllocator().newChildAllocator(zone, 0, 1L << 24)) {
        for (LocalDate month : MONTHS) {
          try (ColumnarBatch batch = batch(allocator, month)) {
            serve(evaluator, batch, allocator, month);
          }
        }
      }
      return evaluator.fusedRunner().newKernel().getClass();
    }

    private void serve(VarkaKernelEvaluator evaluator, ColumnarBatch batch,
        BufferAllocator allocator, LocalDate month) {
      var owned = new ArrayList<ColumnVector>();
      try {
        // A kernel's outputs are allocated between the fill of its arguments and its run. Each
        // task waits there for the other, so both have filled before either runs.
        ColumnVector hours = evaluator.runKernel(batch, ROWS, owned, allocator,
            (type, ordinal, rows, from) -> {
              var vector = new IntVector("h", from);
              vector.allocateNew(rows);
              await(filled);
              return vector;
            })[0];
        ZoneId id = ZoneId.of(zone);
        for (int i = 0; i < ROWS; i++) {
          assertEquals(instant(month, i).atZone(id).getHour(), hours.getInt(i),
              "row " + i + " of " + month + " in " + zone);
        }
      } finally {
        owned.forEach(ColumnVector::close);
      }
    }
  }

  private static void await(CyclicBarrier barrier) {
    try {
      barrier.await(1, TimeUnit.MINUTES);
    } catch (Exception e) {
      throw new IllegalStateException("the other task did not fill its arguments", e);
    }
  }

  /** The instants of a batch, 40 minutes apart: a month, less two days, from its first day. */
  private static Instant instant(LocalDate month, int row) {
    return month.atStartOfDay(ZoneOffset.UTC).toInstant().plus(Duration.ofMinutes(40L * row));
  }

  private static ColumnarBatch batch(BufferAllocator allocator, LocalDate month) {
    var ts = new TimeStampMicroTZVector("ts", allocator, "UTC");
    ts.allocateNew(ROWS);
    for (int i = 0; i < ROWS; i++) {
      ts.set(i, instant(month, i).getEpochSecond() * 1_000_000L);
    }
    ts.setValueCount(ROWS);
    return new ColumnarBatch(new ColumnVector[] {new ArrowColumnVector(ts)}, ROWS);
  }

  @Test
  @DisplayName("two tasks in two zones run one kernel class, each with the offsets of its own")
  void twoTasksShareAClass() throws Exception {
    VarkaEmitOptions previous = VarkaColumnarToRowExec$.MODULE$.currentEmitOptions();
    // Two steps: some batches have a change of the offset, in one zone or in both.
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(
        VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.STEPS_2));
    try (var threads = Executors.newFixedThreadPool(2)) {
      var filled = new CyclicBarrier(2);
      Future<Class<?>> one = threads.submit(new Task("Europe/Podgorica", filled));
      Future<Class<?>> other = threads.submit(new Task("America/Los_Angeles", filled));
      Class<?> kernel = one.get(2, TimeUnit.MINUTES);
      assertSame(kernel, other.get(2, TimeUnit.MINUTES), "the kernel's class");
    } finally {
      VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(previous);
    }
  }
}
