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

import java.nio.ByteOrder;

import javax.annotation.Nullable;

import org.apache.arrow.vector.BaseFixedWidthVector;

import org.apache.spark.sql.catalyst.expressions.UnsafeRow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypeId;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.vectorized.ArrowColumnVector;
import org.apache.spark.sql.vectorized.ColumnVector;
import org.apache.spark.unsafe.Platform;

/**
 * Writes the rows of a projection as {@code UnsafeRow}s, a block of rows at a time and one column
 * down the block after another, from the Arrow buffers' addresses. A column is a kernel's output,
 * or a column of the input batch that the projection passes on as it is, where {@link #reads}
 * says that its vector is one a kernel would have written.
 *
 * <p>A row written here has the bytes {@code UnsafeProjection} writes for the same values, since
 * rows are compared and hashed by their bytes. Every type a kernel writes has a fixed size in a
 * row, so all rows of a projection have one size and the next row starts where the last one ends:
 *
 * <ul>
 *   <li>the null bits, one word for each 64 fields;
 *   <li>one word a field: the value, zero-extended where it is narrower than a word, and 0 where
 *       it is null. A null lane holds any bits, so each is masked;
 *   <li>16 bytes for each decimal over 18 digits, in the order of the fields. The field's word is
 *       their offset in the row and the value's length in bytes. Where the value is null the bytes
 *       and the length are 0 and <em>the offset stays</em>, as {@code UnsafeRowWriter} leaves it.
 * </ul>
 *
 * <p>One block and one {@link UnsafeRow} serve the task. A row is valid until {@link #fill} is
 * called again; it does not read the columns, which can be released once the last row is written.
 *
 * <p>The loops read addresses, which nothing checks once a column is freed, so the caller fills a
 * block under {@code VarkaBatchLedger.whileOpen}.
 */
final class VarkaBlockRowWriter {

  /** The size of a block: an EPYC 7763's first-level data cache. A choice, not a tuned size. */
  static final int BLOCK_BYTES = 32 << 10;

  /** How a column is read: the loop that writes it, and its bytes a row in the Arrow vector. */
  private enum Loop {
    BIT(0), BYTE(1), SHORT(2), INT(4), LONG(8), SMALL_DECIMAL(16), WIDE_DECIMAL(16);

    final int width;

    Loop(int width) {
      this.width = width;
    }
  }

  private final DataType[] types;
  private final Loop[] loops;
  private final int nullBytes;
  private final int rowBytes;
  private final int blockRows;
  private final UnsafeRow row;
  private final long[] data;
  private final long[] validity;
  private final byte[] block;

  private VarkaBlockRowWriter(DataType[] types, Loop[] loops, int blockBytes) {
    this.types = types;
    this.loops = loops;
    this.nullBytes = UnsafeRow.calculateBitSetWidthInBytes(loops.length);
    int wide = 0;
    for (Loop loop : loops) {
      wide += loop == Loop.WIDE_DECIMAL ? 1 : 0;
    }
    this.rowBytes = nullBytes + 8 * loops.length + 16 * wide;
    this.blockRows = Math.max(1, blockBytes / rowBytes);
    this.block = new byte[blockRows * rowBytes];
    this.row = new UnsafeRow(loops.length);
    this.data = new long[loops.length];
    this.validity = new long[loops.length];
  }

  /**
   * A writer of rows of {@code types}, or null where the caller has to keep its projection: some
   * type has no loop here, there is no column, the host is big-endian, whose Arrow buffers and
   * rows hold their bytes in the other order, or {@code blockBytes} is 0, as a test asks.
   */
  static @Nullable VarkaBlockRowWriter of(DataType[] types, int blockBytes) {
    if (types.length == 0 || blockBytes == 0
        || ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) {
      return null;
    }
    var loops = new Loop[types.length];
    for (int f = 0; f < types.length; f++) {
      loops[f] = loopOf(types[f]);
      if (loops[f] == null) {
        return null;
      }
    }
    return new VarkaBlockRowWriter(types, loops, blockBytes);
  }

  private static @Nullable Loop loopOf(DataType type) {
    VarkaTypeId id = VarkaTypes.idOf(type);
    if (id == null) {
      return null;
    }
    return switch (id) {
      case BOOLEAN -> Loop.BIT;
      case BYTE -> Loop.BYTE;
      case SHORT -> Loop.SHORT;
      case INT, DATE, YM_INTERVAL, FLOAT -> Loop.INT;
      case LONG, TIME, DT_INTERVAL, TIMESTAMP_NTZ, TIMESTAMP, DOUBLE -> Loop.LONG;
      case DECIMAL -> ((DecimalType) type).precision() <= Decimal.MAX_LONG_DIGITS()
          ? Loop.SMALL_DECIMAL : Loop.WIDE_DECIMAL;
      // A struct of two Arrow vectors a value: such a projection keeps the copy by `toRow`.
      case TIMESTAMP_NTZ_NANOS, TIMESTAMP_LTZ_NANOS -> null;
    };
  }

  /** The most rows a block holds. */
  int blockRows() {
    return blockRows;
  }

  /**
   * Whether field {@code f} can be read from {@code column}, a column of an input batch of
   * {@code rows} rows. A kernel need not read such a column, and then nothing else has looked at
   * it: it can be off Arrow, or in another vector than the one a kernel writes the type to.
   */
  boolean reads(int f, ColumnVector column, int rows) {
    return column instanceof ArrowColumnVector arrow
        && VarkaLaneArrow.holds(arrow.getValueVector(), types[f])
        && arrow.getValueVector().getValueCapacity() >= rows;
  }

  /**
   * Takes the buffers of {@code columns}, one a field and each of at least {@code rows} rows,
   * which the next calls of {@link #fill} read.
   */
  void begin(ColumnVector[] columns, int rows) {
    for (int f = 0; f < loops.length; f++) {
      var vector = (BaseFixedWidthVector) ((ArrowColumnVector) columns[f]).getValueVector();
      // The loops read by address, with no bound of their own.
      if (vector.getTypeWidth() != loops[f].width || vector.getValueCapacity() < rows) {
        throw VarkaErrors.illegalState("the column of field " + f + " is " + vector.getClass()
            + " of " + vector.getValueCapacity() + " rows, not of width " + loops[f].width
            + " for " + rows);
      }
      data[f] = vector.getDataBuffer().memoryAddress();
      validity[f] = vector.getValidityBuffer().memoryAddress();
    }
  }

  /** Writes the columns' rows from {@code from}, up to {@code to} or a full block; how many. */
  int fill(int from, int to) {
    int n = Math.min(blockRows, to - from);
    byte[] out = block;
    for (int w = 0; w < nullBytes; w += 8) {
      long at = (long) Platform.BYTE_ARRAY_OFFSET + w;
      for (int r = 0; r < n; r++) {
        Platform.putLong(out, at, 0L);
        at += rowBytes;
      }
    }
    int slot = nullBytes + 8 * loops.length;
    for (int f = 0; f < loops.length; f++) {
      switch (loops[f]) {
        case BIT -> bits(out, f, from, n);
        case BYTE -> bytes(out, f, from, n);
        case SHORT -> shorts(out, f, from, n);
        case INT -> ints(out, f, from, n);
        case LONG, SMALL_DECIMAL -> longs(out, f, from, n);
        case WIDE_DECIMAL -> {
          wideDecimals(out, f, slot, from, n);
          slot += 16;
        }
      }
    }
    return n;
  }

  /** Row {@code i} of the block: always the one {@link UnsafeRow}, pointed at it. */
  UnsafeRow row(int i) {
    row.pointTo(block, Platform.BYTE_ARRAY_OFFSET + (long) i * rowBytes, rowBytes);
    return row;
  }

  // One loop a width, over n rows from `from`. `to` is the field's word in the row, and `nulls`
  // the word of its null bit.

  /** 1 where the row is valid, 0 where it is null. */
  private static long valid(long validity, int row) {
    return (Platform.getByte(null, validity + (row >> 3)) >> (row & 7)) & 1L;
  }

  private static void put(
      byte[] out, long to, long nulls, int field, long value, long valid) {
    Platform.putLong(out, to, value & -valid);
    Platform.putLong(out, nulls, Platform.getLong(out, nulls) | ((valid ^ 1L) << field));
  }

  private long wordOf(int f) {
    return Platform.BYTE_ARRAY_OFFSET + nullBytes + 8L * f;
  }

  private static long nullWordOf(int f) {
    return Platform.BYTE_ARRAY_OFFSET + 8L * (f >> 6);
  }

  private void bits(byte[] out, int f, int from, int n) {
    long values = data[f];
    long valid = validity[f];
    long to = wordOf(f);
    long nulls = nullWordOf(f);
    int stride = rowBytes;
    for (int i = from; i < from + n; i++) {
      put(out, to, nulls, f, valid(values, i), valid(valid, i));
      to += stride;
      nulls += stride;
    }
  }

  private void bytes(byte[] out, int f, int from, int n) {
    long values = data[f];
    long valid = validity[f];
    long to = wordOf(f);
    long nulls = nullWordOf(f);
    int stride = rowBytes;
    for (int i = from; i < from + n; i++) {
      put(out, to, nulls, f, Platform.getByte(null, values + i) & 0xFFL, valid(valid, i));
      to += stride;
      nulls += stride;
    }
  }

  private void shorts(byte[] out, int f, int from, int n) {
    long values = data[f];
    long valid = validity[f];
    long to = wordOf(f);
    long nulls = nullWordOf(f);
    int stride = rowBytes;
    for (int i = from; i < from + n; i++) {
      put(out, to, nulls, f, Platform.getShort(null, values + 2L * i) & 0xFFFFL,
          valid(valid, i));
      to += stride;
      nulls += stride;
    }
  }

  private void ints(byte[] out, int f, int from, int n) {
    long values = data[f];
    long valid = validity[f];
    long to = wordOf(f);
    long nulls = nullWordOf(f);
    int stride = rowBytes;
    for (int i = from; i < from + n; i++) {
      put(out, to, nulls, f, Platform.getInt(null, values + 4L * i) & 0xFFFFFFFFL,
          valid(valid, i));
      to += stride;
      nulls += stride;
    }
  }

  /** 8-byte values, and decimals of up to 18 digits: the low 8 of their 16 bytes. */
  private void longs(byte[] out, int f, int from, int n) {
    long values = data[f];
    long valid = validity[f];
    long width = loops[f].width;
    long to = wordOf(f);
    long nulls = nullWordOf(f);
    int stride = rowBytes;
    for (int i = from; i < from + n; i++) {
      put(out, to, nulls, f, Platform.getLong(null, values + width * i), valid(valid, i));
      to += stride;
      nulls += stride;
    }
  }

  /**
   * Decimals over 18 digits. A row holds the bytes of {@code BigInteger.toByteArray}, the shortest
   * big-endian two's complement form, at the front of 16 bytes and zeros after them. That form has
   * {@code bits / 8 + 1} bytes, {@code bits} being the value's length without its sign bit, and
   * shifted to the top of 128 bits the value is those bytes, first to last, then zeros. Proved in
   * {@code sql/varka/proofs/wide_decimal_row.smt2}, which a change here must change too.
   */
  private void wideDecimals(byte[] out, int f, int slot, int from, int n) {
    long values = data[f];
    long valid = validity[f];
    long to = wordOf(f);
    long nulls = nullWordOf(f);
    long bytes = (long) Platform.BYTE_ARRAY_OFFSET + slot;
    long offset = (long) slot << 32;
    int stride = rowBytes;
    for (int i = from; i < from + n; i++) {
      long isValid = valid(valid, i);
      long low = Platform.getLong(null, values + 16L * i) & -isValid;
      long high = Platform.getLong(null, values + 16L * i + 8) & -isValid;
      long lowSign = low >> 63;
      int bits = high == lowSign
          ? 64 - Long.numberOfLeadingZeros(low ^ lowSign)
          : 128 - Long.numberOfLeadingZeros(high ^ (high >> 63));
      int length = (bits >> 3) + 1;
      int shift = 128 - 8 * length;
      long first;
      long second;
      if (shift >= 64) {
        first = low << (shift - 64);
        second = 0L;
      } else {
        // Two shifts to the right, since one by 64 - 0 is a shift by 0 in Java.
        first = (high << shift) | ((low >>> 1) >>> (63 - shift));
        second = low << shift;
      }
      Platform.putLong(out, bytes, Long.reverseBytes(first));
      Platform.putLong(out, bytes + 8, Long.reverseBytes(second));
      Platform.putLong(out, to, offset | (length & -isValid));
      Platform.putLong(out, nulls, Platform.getLong(out, nulls) | ((isValid ^ 1L) << f));
      to += stride;
      nulls += stride;
      bytes += stride;
    }
  }
}
