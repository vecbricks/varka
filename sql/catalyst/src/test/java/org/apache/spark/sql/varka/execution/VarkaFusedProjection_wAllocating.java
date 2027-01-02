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

package org.apache.spark.sql.varka.execution;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;

/**
 * Stands in for a kernel that C2 compiles and leaves allocating, which depends on the CPU for a
 * real one: each call makes one array that escapes, so its allocation never changes.
 *
 * <p>It compiles as a warmed kernel does. Its name is one that {@code VarkaKernelCompileDirective}
 * keeps C1 away from; under any other, C1 inlines the loop method into {@code run}, and HotSpot
 * asks C2 for the caller alone from then on. And the loop method has a loop over the rows, whose
 * back edges have C2 asked for it some thousands of calls before {@code run}.
 */
public final class VarkaFusedProjection_wAllocating implements VarkaFusedKernel {

  /** The array one call allocates, in bytes. */
  public static final int BOX_BYTES = 100_000;

  // Public and volatile, so that C2 has to make each array and each sum.
  public volatile byte[] box;
  public volatile long sum;

  @Override
  public int run(long[] srcData, long[] srcValidity, int[] srcNullCount, long[] dstData,
      long[] dstValidity, int[] scalarArgs, int length) {
    loopDense0(length);
    return 0;
  }

  void loopDense0(int length) {
    long rows = 0;
    for (int i = 0; i < length; i++) {
      rows += i ^ length;
    }
    sum = rows;
    box = new byte[BOX_BYTES];
  }

  /** The loop of a batch with nulls, which a shape with no nullable input never gets. */
  void loopMasked0(int length) {
    sum = length;
  }
}
