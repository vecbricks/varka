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

import org.apache.arrow.vector.BaseFixedWidthVector;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.ValueVector;
import org.apache.arrow.vector.complex.StructVector;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDerivedKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.util.ArrowUtils;

/**
 * Where a kernel input that is a vector of the batch keeps its values and its nulls. The column's
 * own vector holds both, but for the two words of a nanosecond timestamp: Spark's cache writes that
 * type as a struct of a {@code BigIntVector} and a {@code SmallIntVector}, whose values are the
 * inner vector's and whose nulls are the struct's. An inner vector has a validity bitmap too, and
 * it says nothing about the row: Spark's reader does not look at it.
 *
 * <p>So a caller asks {@link #values} for the data buffer and the width, and the column's vector
 * itself for the validity buffer and the null count.
 */
public final class VarkaInputVectors {

  private VarkaInputVectors() {
  }

  /**
   * The vector holding the values of the input that {@code kind} makes of the column
   * {@code vector}, or of the column itself where {@code kind} is null. The evaluator has admitted
   * the vector, and a computed kind has none.
   */
  public static BaseFixedWidthVector values(ValueVector vector, @Nullable VarkaDerivedKind kind) {
    if (kind == null) {
      return (BaseFixedWidthVector) vector;
    }
    var struct = (StructVector) vector;
    return switch (kind) {
      case NANOS_MICROS -> (BaseFixedWidthVector) struct.getChildByOrdinal(0);
      case NANOS_WITHIN_MICRO -> (BaseFixedWidthVector) struct.getChildByOrdinal(1);
      case WEEKDAY, WEEKDAY_ANSI, TRUNC_LEVEL ->
          throw VarkaErrors.illegalArgument("the input " + kind + " is computed, not a vector");
    };
  }

  /**
   * Whether {@code vector} is the struct Spark writes for a nanosecond timestamp, holding exactly
   * {@code rows} rows. The field's tag is asked for beside the shape, since a user's own struct of
   * a {@code BIGINT} and a {@code SMALLINT} has the shape alone.
   */
  public static boolean isNanosStruct(ValueVector vector, int rows) {
    return vector instanceof StructVector struct
        && struct.getValueCount() == rows
        && ArrowUtils.isTimestampNanosStructField(struct.getField())
        && struct.getChildByOrdinal(0) instanceof BigIntVector micros
        && struct.getChildByOrdinal(1) instanceof SmallIntVector nanos
        && micros.getValueCount() == rows
        && nanos.getValueCount() == rows;
  }
}
