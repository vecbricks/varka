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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;

import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BaseFixedWidthVector;
import org.apache.arrow.vector.BitVectorHelper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.SparkIllegalStateException;
import org.apache.spark.sql.catalyst.expressions.UnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.UnsafeProjection$;
import org.apache.spark.sql.catalyst.expressions.UnsafeRow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypeId;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.execution.vectorized.OnHeapColumnVector;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.TimeType;
import org.apache.spark.sql.util.ArrowUtils;
import org.apache.spark.sql.vectorized.ArrowColumnVector;
import org.apache.spark.sql.vectorized.ColumnVector;
import org.apache.spark.sql.vectorized.ColumnarBatch;

/**
 * The rows of {@link VarkaBlockRowWriter} against those of {@code UnsafeProjection} over the same
 * batch, byte by byte: a row is compared and hashed by its bytes, so an equal value in unequal
 * bytes is a wrong answer of a join or a grouping. The vectors are the ones a kernel's output is
 * written to, which are also the only ones a plain column is read from, and a null lane holds any
 * bits.
 */
@VarkaSuite
public final class VarkaBlockRowWriterSuite {

  private static final long SEED = 871L;

  /** Every type a kernel writes, decimals at both ends of each of their two forms. */
  private static final List<DataType> TYPES = List.of(
      DataTypes.BooleanType, DataTypes.ByteType, DataTypes.ShortType, DataTypes.IntegerType,
      DataTypes.LongType, DataTypes.FloatType, DataTypes.DoubleType, DataTypes.DateType,
      DataTypes.TimestampNTZType, DataTypes.TimestampType, new TimeType(6),
      DataTypes.createYearMonthIntervalType(), DataTypes.createDayTimeIntervalType(),
      DataTypes.createDecimalType(1, 0), DataTypes.createDecimalType(18, 4),
      DataTypes.createDecimalType(19, 4), DataTypes.createDecimalType(38, 10));

  private enum Nulls { NONE, SOME, ALL }

  /** A column's vector of {@code rows} random values, with random bits in its null lanes. */
  private static BaseFixedWidthVector vector(
      DataType type, int rows, Nulls nulls, Random random, BufferAllocator allocator) {
    var vector = (BaseFixedWidthVector) VarkaLaneArrow.allocate("c", type, "UTC", allocator);
    vector.allocateNew(Math.max(rows, 1));
    vector.setValueCount(rows);
    ArrowBuf data = vector.getDataBuffer();
    int width = vector.getTypeWidth();
    for (long b = 0; b < (width == 0 ? (rows + 7) / 8 : (long) rows * width); b++) {
      data.setByte(b, random.nextInt());
    }
    for (int i = 0; i < rows; i++) {
      boolean isNull = nulls == Nulls.ALL || nulls == Nulls.SOME && random.nextInt(3) == 0;
      BitVectorHelper.setValidityBit(vector.getValidityBuffer(), i, isNull ? 0 : 1);
      if (!isNull && type instanceof DecimalType decimal) {
        BigInteger bound = BigInteger.TEN.pow(1 + random.nextInt(decimal.precision()));
        setDecimal(vector, i, new BigInteger(130, random).mod(bound)
            .multiply(BigInteger.valueOf(random.nextBoolean() ? 1 : -1)));
      }
    }
    return vector;
  }

  /** The 16 bytes of a decimal's slot: the unscaled value's low word, then its high word. */
  private static void setDecimal(BaseFixedWidthVector vector, int row, BigInteger unscaled) {
    vector.getDataBuffer().setLong(16L * row, unscaled.longValue());
    vector.getDataBuffer().setLong(16L * row + 8, unscaled.shiftRight(64).longValue());
  }

  /** Every row of the batch over {@code vectors}, in blocks of {@code blockBytes} at most. */
  private static void check(
      List<DataType> types, List<BaseFixedWidthVector> vectors, int rows, int blockBytes) {
    var fields = types.toArray(new DataType[0]);
    var writer = VarkaBlockRowWriter.of(fields, blockBytes);
    assertNotNull(writer, "no writer for " + types);
    var columns = new ColumnVector[vectors.size()];
    for (int f = 0; f < columns.length; f++) {
      columns[f] = new ArrowColumnVector(vectors.get(f));
    }
    var batch = new ColumnarBatch(columns, rows);
    UnsafeProjection projection = UnsafeProjection$.MODULE$.create(fields);
    for (int f = 0; f < columns.length; f++) {
      assertTrue(writer.reads(f, columns[f], rows), "field " + f + " of " + types);
    }
    writer.begin(columns, rows);
    UnsafeRow first = null;
    int from = 0;
    while (from < rows) {
      int n = writer.fill(from, rows);
      assertEquals(Math.min(writer.blockRows(), rows - from), n);
      for (int i = 0; i < n; i++) {
        UnsafeRow row = writer.row(i);
        first = first == null ? row : first;
        assertSame(first, row, "the rows are one reused UnsafeRow");
        assertArrayEquals(projection.apply(batch.getRow(from + i)).getBytes(), row.getBytes(),
            "row " + (from + i) + " of " + rows + " over " + types);
      }
      from += n;
    }
  }

  /** {@link #check} over random columns of {@code types}. */
  private static void checkRandom(
      List<DataType> types, int rows, Nulls nulls, int blockBytes, Random random) {
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-rows", 0, Long.MAX_VALUE)) {
      var vectors = new ArrayList<BaseFixedWidthVector>();
      try {
        for (DataType type : types) {
          vectors.add(vector(type, rows, nulls, random, allocator));
        }
        check(types, vectors, rows, blockBytes);
      } finally {
        vectors.forEach(BaseFixedWidthVector::close);
      }
    }
  }

  @Test
  @DisplayName("each type a kernel writes: the bytes of UnsafeProjection, in and over a block")
  void eachType() {
    var random = new Random(SEED);
    int block = 1024;
    for (DataType type : TYPES) {
      int full = VarkaBlockRowWriter.of(new DataType[] {type}, block).blockRows();
      for (Nulls nulls : Nulls.values()) {
        for (int rows : new int[] {0, 1, full - 1, full, full + 1, 3 * full + 5}) {
          checkRandom(List.of(type), rows, nulls, block, random);
        }
      }
    }
  }

  @Test
  @DisplayName("1 to 65 columns of mixed types, over one null word and two")
  void manyColumns() {
    var random = new Random(SEED);
    for (int columns = 1; columns <= 65; columns++) {
      var types = new ArrayList<DataType>();
      for (int f = 0; f < columns; f++) {
        types.add(TYPES.get(random.nextInt(TYPES.size())));
      }
      // A block smaller than a row holds one, and the other a few.
      checkRandom(types, 7, Nulls.SOME, columns % 2 == 0 ? 1 : 4096, random);
    }
  }

  @Test
  @DisplayName("a decimal over 18 digits is the shortest big-endian form, at each length and sign")
  void wideDecimals() {
    var type = DataTypes.createDecimalType(38, 0);
    var values = new ArrayList<BigInteger>();
    BigInteger bound = BigInteger.TEN.pow(38);
    for (int k = 0; k <= 126; k++) {
      for (int d = -1; d <= 1; d++) {
        BigInteger v = BigInteger.ONE.shiftLeft(k).add(BigInteger.valueOf(d));
        if (v.compareTo(bound) < 0) {
          values.add(v);
          values.add(v.negate());
        }
      }
    }
    values.add(bound.subtract(BigInteger.ONE));
    values.add(BigInteger.ONE.subtract(bound));
    int rows = values.size();
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-rows", 0, Long.MAX_VALUE);
        var vector = vector(type, rows, Nulls.NONE, new Random(SEED), allocator)) {
      for (int i = 0; i < rows; i++) {
        setDecimal(vector, i, values.get(i));
      }
      check(List.of(type), List.of(vector), rows, VarkaBlockRowWriter.BLOCK_BYTES);
    }
  }

  @Test
  @DisplayName("every type with an output vector has a loop, and the others keep the projection")
  void typesWithALoop() {
    var tested = EnumSet.noneOf(VarkaTypeId.class);
    TYPES.forEach(type -> tested.add(VarkaTypes.idOf(type)));
    for (VarkaTypeId id : VarkaTypeId.values()) {
      assertEquals(VarkaLaneArrow.of(id) != null, tested.contains(id), id.toString());
    }
    int block = VarkaBlockRowWriter.BLOCK_BYTES;
    assertNull(VarkaBlockRowWriter.of(new DataType[0], block));
    assertNull(VarkaBlockRowWriter.of(
        new DataType[] {DataTypes.DateType, DataTypes.StringType}, block));
  }

  @Test
  @DisplayName("a vector of another width, or shorter than its batch, is refused and not read")
  void otherVectors() {
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-rows", 0, Long.MAX_VALUE);
        var ints = vector(DataTypes.IntegerType, 8, Nulls.NONE, new Random(SEED), allocator)) {
      var columns = new ColumnVector[] {new ArrowColumnVector(ints)};
      int block = VarkaBlockRowWriter.BLOCK_BYTES;
      var longs = VarkaBlockRowWriter.of(new DataType[] {DataTypes.LongType}, block);
      assertThrows(SparkIllegalStateException.class,
          () -> longs.begin(columns, 8));
      var same = VarkaBlockRowWriter.of(new DataType[] {DataTypes.IntegerType}, block);
      assertThrows(SparkIllegalStateException.class,
          () -> same.begin(columns, ints.getValueCapacity() + 1));
    }
  }

  @Test
  @DisplayName("one vector can be the column of several fields")
  void repeatedColumn() {
    var random = new Random(SEED);
    var wide = DataTypes.createDecimalType(38, 10);
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-rows", 0, Long.MAX_VALUE);
        var dates = vector(DataTypes.DateType, 100, Nulls.SOME, random, allocator);
        var decimals = vector(wide, 100, Nulls.SOME, random, allocator)) {
      check(List.of(wide, DataTypes.DateType, wide, DataTypes.DateType),
          List.of(decimals, dates, decimals, dates), 100, 1024);
    }
  }

  @Test
  @DisplayName("a plain column is read only from the vector a kernel writes its type to")
  void plainColumns() {
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-rows", 0, Long.MAX_VALUE)) {
      var random = new Random(SEED);
      var vectors = new ArrayList<BaseFixedWidthVector>();
      try {
        for (DataType type : TYPES) {
          vectors.add(vector(type, 8, Nulls.SOME, random, allocator));
        }
        // Classes differ for every two types but the decimals, whose scales differ instead.
        var writer = VarkaBlockRowWriter.of(
            TYPES.toArray(new DataType[0]), VarkaBlockRowWriter.BLOCK_BYTES);
        for (int f = 0; f < TYPES.size(); f++) {
          for (int v = 0; v < vectors.size(); v++) {
            boolean same = f == v || TYPES.get(f) instanceof DecimalType a
                && TYPES.get(v) instanceof DecimalType b && a.scale() == b.scale();
            assertEquals(same, writer.reads(f, new ArrowColumnVector(vectors.get(v)), 8),
                TYPES.get(f) + " from a vector of " + TYPES.get(v));
          }
          var own = vectors.get(f);
          assertFalse(writer.reads(f, new ArrowColumnVector(own), own.getValueCapacity() + 1),
              TYPES.get(f) + " from a vector shorter than the batch");
        }
        var onHeap = new OnHeapColumnVector(8, DataTypes.BooleanType);
        assertFalse(writer.reads(0, onHeap, 8), "a column off Arrow");
      } finally {
        vectors.forEach(BaseFixedWidthVector::close);
      }
    }
  }
}
