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

import javax.annotation.Nullable;

import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.ValueVector;

import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.vectorized.ArrowColumnVector;

/**
 * An Arrow column vector that carries the range of its rows: the least and the greatest live
 * value, both of them values of live rows. The Arrow cache's scan builds it for a timestamp or a
 * date column, from the cached batch's statistics, so the values are microseconds or days as the
 * column holds them, and {@link VarkaColumnRange} reads it in place of a pass over the rows.
 *
 * <p>The range holds for every subset of the vector's rows, since a range that is wider than
 * the rows read is still true. It never holds for rows the vector does not have: a vector a
 * filter builds is a plain one.
 */
public final class VarkaRangedArrowColumnVector extends ArrowColumnVector {

  /**
   * Fields of the statistics row for one cached column: lower bound, upper bound, null count,
   * row count, size in bytes ({@code ColumnStatisticsSchema.schema}).
   */
  private static final int STATS_PER_COLUMN = 5;

  private static final int UPPER_FIELD = 1;

  private static final int ROW_COUNT_FIELD = 3;

  private final long least;
  private final long greatest;

  /**
   * @param vector the Arrow vector holding the rows
   * @param least the least live value
   * @param greatest the greatest live value, not below {@code least}: a column with no live row
   *                 has no range and takes a plain vector
   */
  public VarkaRangedArrowColumnVector(ValueVector vector, long least, long greatest) {
    if (least > greatest) {
      throw VarkaErrors.illegalArgument(
          "a ranged column needs least <= greatest, got " + least + " and " + greatest);
    }
    super(vector);
    this.least = least;
    this.greatest = greatest;
  }

  public long least() {
    return least;
  }

  public long greatest() {
    return greatest;
  }

  /**
   * A ranged vector from a cached batch's statistics row, or a plain {@link ArrowColumnVector}
   * where the row gives no range for {@code vector}: there is no row; the row is too short; a
   * bound or the row count is null, which is how a batch with no live row is written from
   * columnar input; the row count is not the vector's value count, so the bounds are of other
   * rows; or the lower bound is above the upper, which is how a batch with no live row is written
   * from rows.
   *
   * @param vector the column's Arrow vector, of a type whose statistics bounds are longs, or a
   *               vector of dates, whose bounds are ints
   * @param stats the cached batch's statistics row, or null
   * @param cacheOrdinal the column's position in the cached relation, not among the selected
   *                     columns
   */
  public static ArrowColumnVector of(
      ValueVector vector, @Nullable InternalRow stats, int cacheOrdinal) {
    int lower = STATS_PER_COLUMN * cacheOrdinal;
    int upper = lower + UPPER_FIELD;
    int count = lower + ROW_COUNT_FIELD;
    if (stats == null || stats.numFields() <= count || stats.isNullAt(lower)
        || stats.isNullAt(upper) || stats.isNullAt(count)
        || stats.getInt(count) != vector.getValueCount()) {
      return new ArrowColumnVector(vector);
    }
    boolean days = vector instanceof DateDayVector;
    long least = days ? stats.getInt(lower) : stats.getLong(lower);
    long greatest = days ? stats.getInt(upper) : stats.getLong(upper);
    if (least > greatest) {
      return new ArrowColumnVector(vector);
    }
    return new VarkaRangedArrowColumnVector(vector, least, greatest);
  }
}
