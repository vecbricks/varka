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

import java.util.concurrent.atomic.LongAdder;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.IntRangeOps;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.LongRangeOps;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMemorySanitizer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMemoryViolation;
import org.apache.spark.sql.vectorized.ArrowColumnVector;

/**
 * The range of a batch's column of longs or of ints: from the vector where it carries one ({@link
 * VarkaRangedArrowColumnVector}), and by a pass over the rows where it does not.
 *
 * <p>A range that leaves out a live row gives that row another row's offset from UTC, and nothing
 * reports it. So under the memory sanitizer, which every run of the option matrix has on, the pass
 * runs beside each range a vector carries, and a live row outside it fails the task. A carried
 * range that is wider than the rows is exact too: it may only ask for a kernel of more steps.
 */
public final class VarkaColumnRange {

  private static final LongAdder FROM_STATISTICS = new LongAdder();
  private static final LongAdder PASSES = new LongAdder();

  private VarkaColumnRange() {}

  /**
   * Writes a range that holds every live value of {@code column} to {@code out[0]} and {@code
   * out[1]}, with the contract of {@link LongRangeOps#leastAndGreatest}: false, and the empty
   * range, where no row is live. Whether one is live is always the vector's own null count to say,
   * never the range it carries.
   *
   * @param column the vector whose buffers the addresses are
   * @param wide whether the column holds longs; otherwise it holds ints, which are widened
   */
  public static boolean of(ArrowColumnVector column, boolean wide, long srcData, long srcValidity,
      int srcNullCount, int length, long[] out) {
    return of(column, wide, srcData, srcValidity, srcNullCount, length, out,
        VarkaMemorySanitizer.ENABLED);
  }

  /** The same with the check of a carried range named, so that a test has it in any JVM. */
  public static boolean of(ArrowColumnVector column, boolean wide, long srcData, long srcValidity,
      int srcNullCount, int length, long[] out, boolean check) {
    if (length > 0 && srcNullCount < length) {
      if (column instanceof VarkaRangedArrowColumnVector ranged) {
        if (check) {
          verify(ranged, wide, srcData, srcValidity, srcNullCount, length, out);
        }
        out[0] = ranged.least();
        out[1] = ranged.greatest();
        FROM_STATISTICS.increment();
        return true;
      }
      PASSES.increment();
    }
    return pass(wide, srcData, srcValidity, srcNullCount, length, out);
  }

  private static boolean pass(boolean wide, long srcData, long srcValidity, int srcNullCount,
      int length, long[] out) {
    return wide
        ? LongRangeOps.leastAndGreatest(srcData, srcValidity, srcNullCount, length, out)
        : IntRangeOps.leastAndGreatest(srcData, srcValidity, srcNullCount, length, out);
  }

  /** Fails where a live row of {@code ranged} is outside the range it carries. */
  private static void verify(VarkaRangedArrowColumnVector ranged, boolean wide, long srcData,
      long srcValidity, int srcNullCount, int length, long[] out) {
    pass(wide, srcData, srcValidity, srcNullCount, length, out);
    if (out[0] < ranged.least() || out[1] > ranged.greatest()) {
      // The one throwable no fallback catches: any other would send the batch to the row path.
      throw new VarkaMemoryViolation("the range a column carries, [" + ranged.least() + ", "
          + ranged.greatest() + "], leaves out live rows of [" + out[0] + ", " + out[1] + "]");
    }
  }

  /** Columns of this JVM answered from the range they carry; a test reads the difference. */
  public static long fromStatistics() {
    return FROM_STATISTICS.sum();
  }

  /**
   * Columns of this JVM with a live row that a pass answered; a test reads the difference. The
   * check's own pass is not counted.
   */
  public static long passes() {
    return PASSES.sum();
  }
}
