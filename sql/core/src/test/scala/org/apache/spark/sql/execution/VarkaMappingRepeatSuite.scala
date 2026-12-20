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
package org.apache.spark.sql.execution

import org.apache.arrow.vector.BaseFixedWidthVector

import org.apache.spark.TaskContext
import org.apache.spark.sql.QueryTest
import org.apache.spark.sql.catalyst.expressions.{Alias, AttributeReference, DateAdd, Literal}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.execution.metric.SQLMetrics
import org.apache.spark.sql.test.SharedSparkSession
import org.apache.spark.sql.types.DateType
import org.apache.spark.sql.util.ArrowUtils
import org.apache.spark.sql.vectorized.ArrowColumnVector

/**
 * The first step of row 795 (VARKA-795): whether the address and the size each kernel prologue
 * site maps repeat from one batch to the next, which decides if a segment can be cached per site.
 * The output sites are the ones this suite can read: `VarkaEvaluatorBase.runKernel` allocates a
 * new Arrow vector for every output of every batch, so the address a kernel's output site maps is
 * whatever the allocator hands out, and whether it repeats is the allocator's reuse of freed
 * memory, not a property of the kernel. The suite drives a query as a consumer does, reading a
 * batch and asking for the next, which releases it, counts the repeats and prints them in one
 * line, `VARKA-795 output sites:`, that the run's log carries. It asserts the counter and the
 * sizes (every batch has one length) and does not assert the addresses: a malloc that reuses a
 * block is neither right nor wrong. The input sites take their addresses from the producer's
 * vectors, which this suite builds all at once and so cannot speak for (`VARKA-795.md` 2).
 */
class VarkaMappingRepeatSuite extends QueryTest with SharedSparkSession with VarkaTestWatchdog {

  private val attrD = AttributeReference("d", DateType)()

  /** The address and size of one site in each batch of a run: how often each repeats. */
  private case class Repeats(addresses: Int, sizes: Int, pairs: Int)

  /** Counts, from batch two on, the batches whose value equals the batch before it. */
  private def repeats(addresses: Seq[Long], sizes: Seq[Int]): Repeats = {
    val pairs = addresses.indices.drop(1)
    Repeats(
      pairs.count(i => addresses(i) == addresses(i - 1)),
      pairs.count(i => sizes(i) == sizes(i - 1)),
      pairs.length)
  }

  test("a site that keeps its address and size reads as repeating, one that moves does not") {
    assert(repeats(Seq(8L, 8L, 8L, 8L), Seq(4, 4, 4, 4)) === Repeats(3, 3, 3))
    assert(repeats(Seq(8L, 16L, 24L, 32L), Seq(4, 4, 8, 8)) === Repeats(0, 2, 3))
    assert(repeats(Seq(8L, 16L, 8L, 16L), Seq(4, 4, 4, 4)) === Repeats(0, 3, 3))
    assert(repeats(Seq(8L), Seq(4)) === Repeats(0, 0, 0))
  }

  test("the output sites of a multi-batch query, counted as a consumer reads it") {
    val numBatches = 400
    val rowsPerBatch = 1024
    val specs = (0 until numBatches).map { b =>
      BatchSpec("arrow", Seq((0 until rowsPerBatch).map(i => Int.box(b * rowsPerBatch + i))))
    }
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-795", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    val inputs = specs.map(VarkaColumnarToRowExecSuite.buildBatch(_, Seq(attrD), allocator))
    try {
      val factory = new VarkaProjectEvaluatorFactory(
        Seq(Alias(DateAdd(attrD, Literal(3)), "add")()),
        Seq(attrD),
        offHeapColumnVectorEnabled = false,
        classDumpDirectory = None,
        SQLMetrics.createMetric(sparkContext, "rows"),
        SQLMetrics.createMetric(sparkContext, "batches"),
        VarkaExecMetrics.NONE)
      val data = Seq.newBuilder[Long]
      val validity = Seq.newBuilder[Long]
      val rows = Seq.newBuilder[Int]
      val capacities = Seq.newBuilder[Int]
      var served = 0
      factory.createEvaluator().eval(0, inputs.iterator).foreach { batch =>
        served += 1
        // Read the output's addresses before the next batch is asked for: asking releases it. A
        // batch a warming kernel served on the row path has no Arrow vector and is not counted.
        batch.column(0) match {
          case column: ArrowColumnVector =>
            val vector = column.getValueVector().asInstanceOf[BaseFixedWidthVector]
            data += vector.getDataBuffer().memoryAddress()
            validity += vector.getValidityBuffer().memoryAddress()
            rows += batch.numRows()
            capacities += vector.getDataBuffer().capacity().toInt
          case _ =>
        }
      }
      assert(served === numBatches)
      val sizes = rows.result()
      assert(sizes.length > numBatches / 2, s"only ${sizes.length} of $numBatches batches ran " +
        "the kernel")
      assert(sizes.forall(_ == rowsPerBatch))
      // The size a site maps is read from the buffer's capacity, not from the row count.
      val dataRepeats = repeats(data.result(), capacities.result())
      val validityRepeats = repeats(validity.result(), sizes)
      // scalastyle:off println
      println(s"VARKA-795 output sites: batches=$numBatches kernelBatches=${sizes.length} " +
        s"rows=$rowsPerBatch dataAddressRepeats=${dataRepeats.addresses} " +
        s"validityAddressRepeats=${validityRepeats.addresses} sizeRepeats=${dataRepeats.sizes}")
      // scalastyle:on println
    } finally {
      inputs.foreach(_.close())
      context.markTaskCompleted(None)
      TaskContext.unset()
      allocator.close()
    }
  }
}
