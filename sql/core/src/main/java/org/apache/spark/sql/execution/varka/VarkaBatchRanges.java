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


package org.apache.spark.sql.execution.varka;

import org.apache.arrow.vector.BaseFixedWidthVector;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.LongRangeOps;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMemorySanitizer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneData;
import org.apache.spark.sql.vectorized.ArrowColumnVector;
import org.apache.spark.sql.vectorized.ColumnarBatch;

/**
 * The range of each batch-argument program's operand for the batch in hand: the least and the
 * greatest live value of the column the program reads, measured once a batch whatever the number
 * of kernels that could serve it. The evaluator asks {@link #measure} for the batch's need and
 * the runner reads the ranges when it writes the arguments, so both read the same pass.
 *
 * <p>The programs are those of {@link VarkaBatchArgs#layout}, in its order, which does not depend
 * on the zone form, so one object serves every kernel of an evaluator. It belongs to one task and
 * allocates nothing after it is built.
 */
public final class VarkaBatchRanges {

  /**
   * The need of a batch that no kernel covers: a live value within 18 hours of an end of a long,
   * where the conversion may not give a long. For a program of local times {@code changes} answers
   * more than the steps of any kernel within 36 hours of an end, and so has a limit of its own.
   */
  public static final int NOT_COVERED = Integer.MAX_VALUE;

  private final int[] input;
  private final VarkaZoneData[] zone;
  private final boolean[] live;
  private final long[] least;
  private final long[] greatest;
  /** Where the pass writes its two values. */
  private final long[] range = new long[2];

  /**
   * @param input the position among the kernel's inputs of the column each program reads
   * @param zone the offsets of each program's zone
   */
  public VarkaBatchRanges(int[] input, VarkaZoneData[] zone) {
    this.input = input;
    this.zone = zone;
    this.live = new boolean[input.length];
    this.least = new long[input.length];
    this.greatest = new long[input.length];
  }

  public int programs() {
    return input.length;
  }

  /**
   * Measures the columns of this batch's {@code len} rows that the programs read, and answers the
   * batch's need: the greatest count of changes of offset that any program's range spans, 0 where
   * no program has a live row, and {@link #NOT_COVERED} where a live value is within 18 hours of
   * an end of a long. What a null row holds counts for nothing.
   *
   * @param inputOrdinals the batch column of each kernel input
   */
  public int measure(ColumnarBatch batch, int len, int[] inputOrdinals) {
    int need = 0;
    // Under the memory sanitizer every buffer the pass reads is registered in a window of its own.
    VarkaMemorySanitizer.begin();
    try {
      for (int p = 0; p < input.length; p++) {
        var v = (BaseFixedWidthVector)
            ((ArrowColumnVector) batch.column(inputOrdinals[input[p]])).getValueVector();
        int nullCount = v.getNullCount();
        if (VarkaMemorySanitizer.ENABLED) {
          VarkaMemorySanitizer.register("input data", input[p], v.getDataBuffer());
          if (nullCount != len) {
            VarkaMemorySanitizer.register("input validity", input[p], v.getValidityBuffer());
          }
        }
        live[p] = LongRangeOps.leastAndGreatest(v.getDataBuffer().memoryAddress(),
            nullCount == len ? 0L : v.getValidityBuffer().memoryAddress(), nullCount, len, range);
        if (!live[p]) {
          continue;
        }
        least[p] = range[0];
        greatest[p] = range[1];
        if (least[p] < Long.MIN_VALUE + VarkaBatchArgs.MAX_OFFSET_MICROS
            || greatest[p] > Long.MAX_VALUE - VarkaBatchArgs.MAX_OFFSET_MICROS) {
          need = NOT_COVERED;
        } else if (need != NOT_COVERED) {
          need = Math.max(need, zone[p].changes(least[p], greatest[p]));
        }
      }
    } finally {
      VarkaMemorySanitizer.end();
    }
    return need;
  }

  /** Whether program {@code p}'s column has a live row in the batch measured. */
  public boolean live(int p) {
    return live[p];
  }

  public long least(int p) {
    return least[p];
  }

  public long greatest(int p) {
    return greatest[p];
  }
}
