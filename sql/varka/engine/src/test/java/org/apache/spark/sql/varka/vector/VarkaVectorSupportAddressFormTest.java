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
package org.apache.spark.sql.varka.vector;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

import org.junit.jupiter.api.Test;

/**
 * The address forms of {@link VarkaVectorSupport} (VARKA-795) against the segment forms they
 * stand in for: the same bytes read, written and left alone, at every length, lane width and
 * null state, on buffers with a guard of poisoned bytes on each side.
 */
public class VarkaVectorSupportAddressFormTest {

  private static final int[] ROWS = {0, 1, 7, 8, 9, 15, 16, 17, 63, 64, 65, 130, 200};
  private static final int[] WIDTHS = {2, 4, 8, 16};
  private static final int GUARD = 16;
  private static final int BYTES = 64;

  /** {@code bytes} random bytes of the seed's stream between two guards of 0xA5. */
  private static MemorySegment buffer(Arena arena, long seed, int bytes) {
    Random random = new Random(seed);
    MemorySegment all = arena.allocate(bytes + 2L * GUARD, 8);
    all.fill((byte) 0xA5);
    for (int i = 0; i < bytes; i++) {
      all.set(ValueLayout.JAVA_BYTE, GUARD + i, (byte) random.nextInt());
    }
    return all;
  }

  private static long addressOf(MemorySegment all) {
    return all.address() + GUARD;
  }

  /**
   * Runs {@code sized} on a segment of one buffer and {@code address} on the address of an equal
   * one, and fails if the two buffers, guards included, differ afterwards.
   */
  private static void same(String what, int bytes, Consumer<MemorySegment> sized,
      LongConsumer address) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment a = buffer(arena, 795, bytes);
      MemorySegment b = buffer(arena, 795, bytes);
      sized.accept(a.asSlice(GUARD, bytes));
      address.accept(addressOf(b));
      assertArrayEquals(a.toArray(ValueLayout.JAVA_BYTE), b.toArray(ValueLayout.JAVA_BYTE), what);
    }
  }

  @Test
  public void validityReadsAgreeWithTheSegmentForms() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment bits = buffer(arena, 1, BYTES);
      MemorySegment seg = bits.asSlice(GUARD, BYTES);
      long base = addressOf(bits);
      for (int lanes : WIDTHS) {
        for (long row = 0; row + lanes <= 8 * BYTES; row += lanes) {
          String at = lanes + " lanes at row " + row;
          assertEquals(VarkaVectorSupport.validityBitsAt(seg, row, lanes),
              VarkaVectorSupport.validityBitsAtAddr(base, row, lanes), at);
          assertEquals(switch (lanes) {
            case 2 -> VarkaVectorSupport.validityBitsAt2(seg, row);
            case 4 -> VarkaVectorSupport.validityBitsAt4(seg, row);
            case 8 -> VarkaVectorSupport.validityBitsAt8(seg, row);
            default -> VarkaVectorSupport.validityBitsAt16(seg, row);
          }, switch (lanes) {
            case 2 -> VarkaVectorSupport.validityBitsAt2Addr(base, row);
            case 4 -> VarkaVectorSupport.validityBitsAt4Addr(base, row);
            case 8 -> VarkaVectorSupport.validityBitsAt8Addr(base, row);
            default -> VarkaVectorSupport.validityBitsAt16Addr(base, row);
          }, "width form, " + at);
        }
      }
      for (int rows = 1; rows < 16; rows++) {
        for (long row : new long[] {0, 3, 8, 21, 100}) {
          assertEquals(VarkaVectorSupport.partialValidityBitsAt(seg, row, rows),
              VarkaVectorSupport.partialValidityBitsAtAddr(base, row, rows),
              "partial " + rows + " rows at " + row);
        }
      }
    }
  }

  @Test
  public void validityWritesAgreeWithTheSegmentForms() {
    Random random = new Random(796);
    for (int lanes : WIDTHS) {
      long[] bits = random.longs(8 * BYTES / lanes).toArray();
      same("orValidityBitsAt " + lanes, BYTES, seg -> {
        for (int g = 0; g < bits.length; g++) {
          VarkaVectorSupport.orValidityBitsAt(seg, (long) g * lanes, bits[g], lanes);
        }
      }, base -> {
        for (int g = 0; g < bits.length; g++) {
          VarkaVectorSupport.orValidityBitsAtAddr(base, (long) g * lanes, bits[g], lanes);
        }
      });
      same("orValidityBitsAt" + lanes, BYTES, seg -> {
        for (int g = 0; g < bits.length; g++) {
          long row = (long) g * lanes;
          switch (lanes) {
            case 2 -> VarkaVectorSupport.orValidityBitsAt2(seg, row, bits[g]);
            case 4 -> VarkaVectorSupport.orValidityBitsAt4(seg, row, bits[g]);
            case 8 -> VarkaVectorSupport.orValidityBitsAt8(seg, row, bits[g]);
            default -> VarkaVectorSupport.orValidityBitsAt16(seg, row, bits[g]);
          }
        }
      }, base -> {
        for (int g = 0; g < bits.length; g++) {
          long row = (long) g * lanes;
          switch (lanes) {
            case 2 -> VarkaVectorSupport.orValidityBitsAt2Addr(base, row, bits[g]);
            case 4 -> VarkaVectorSupport.orValidityBitsAt4Addr(base, row, bits[g]);
            case 8 -> VarkaVectorSupport.orValidityBitsAt8Addr(base, row, bits[g]);
            default -> VarkaVectorSupport.orValidityBitsAt16Addr(base, row, bits[g]);
          }
        }
      });
    }
    same("putValidityWord", BYTES, seg -> {
      for (long row = 0; row < 256; row += 64) {
        VarkaVectorSupport.putValidityWord(seg, row, row * 31 + 7);
      }
    }, base -> {
      for (long row = 0; row < 256; row += 64) {
        VarkaVectorSupport.putValidityWordAddr(base, row, row * 31 + 7);
      }
    });
    same("orPartialValidityBitsAt", BYTES, seg -> {
      for (int rows = 1; rows < 16; rows++) {
        VarkaVectorSupport.orPartialValidityBitsAt(seg, rows * 3L, 0x5A5AL * rows, rows);
      }
    }, base -> {
      for (int rows = 1; rows < 16; rows++) {
        VarkaVectorSupport.orPartialValidityBitsAtAddr(base, rows * 3L, 0x5A5AL * rows, rows);
      }
    });
  }

  @Test
  public void zeroAndFillWriteTheSegmentFormsBytesAndNoMore() {
    for (int rows : ROWS) {
      int nominal = (rows + 7) / 8;
      same("zero " + rows, nominal, VarkaVectorSupport::zero,
          base -> VarkaVectorSupport.zeroAddr(base, nominal));
      same("setValid " + rows, nominal, seg -> VarkaVectorSupport.setValid(seg, rows),
          base -> VarkaVectorSupport.setValidAddr(base, rows));
    }
  }

  @Test
  public void zeroAndFillOfBitmapsAtMemsetSizesStopAtTheExactByte() {
    // sizes around the powers of two where a vectorized memset changes its stride
    for (int bytes : new int[] {31, 32, 33, 63, 64, 65, 4095, 4096, 4097, 8195, 1 << 20}) {
      same("zero " + bytes, bytes, VarkaVectorSupport::zero,
          base -> VarkaVectorSupport.zeroAddr(base, bytes));
      for (int rows : new int[] {bytes * 8 - 7, bytes * 8}) {
        same("setValid " + rows, bytes, seg -> VarkaVectorSupport.setValid(seg, rows),
            base -> VarkaVectorSupport.setValidAddr(base, rows));
      }
    }
  }

  @Test
  public void columnValidityHelpersAgreeInEveryNullState() {
    try (Arena arena = Arena.ofConfined()) {
      for (int rows : ROWS) {
        int nominal = (rows + 7) / 8;
        long aAddr = addressOf(buffer(arena, 2, nominal));
        long bAddr = addressOf(buffer(arena, 3, nominal));
        for (int aNulls : new int[] {0, rows, rows / 2}) {
          for (int bNulls : new int[] {0, rows, rows / 2}) {
            String what = rows + " rows, nulls " + aNulls + "/" + bNulls;
            same("copy, " + what, nominal,
                seg -> VarkaVectorSupport.copyColumnValidity(seg, aAddr, aNulls, rows),
                dst -> VarkaVectorSupport.copyColumnValidityAddr(dst, aAddr, aNulls, rows));
            same("and, " + what, nominal,
                seg -> VarkaVectorSupport.andColumnValidity(
                    seg, aAddr, aNulls, bAddr, bNulls, rows),
                dst -> VarkaVectorSupport.andColumnValidityAddr(
                    dst, aAddr, aNulls, bAddr, bNulls, rows));
            same("or, " + what, nominal,
                seg -> VarkaVectorSupport.orColumnValidity(
                    seg, aAddr, aNulls, bAddr, bNulls, rows),
                dst -> VarkaVectorSupport.orColumnValidityAddr(
                    dst, aAddr, aNulls, bAddr, bNulls, rows));
            same("and into, " + what, nominal,
                seg -> VarkaVectorSupport.andColumnValidityInto(seg, bAddr, bNulls, rows),
                dst -> VarkaVectorSupport.andColumnValidityIntoAddr(dst, bAddr, bNulls, rows));
            same("or into, " + what, nominal,
                seg -> VarkaVectorSupport.orColumnValidityInto(seg, bAddr, bNulls, rows),
                dst -> VarkaVectorSupport.orColumnValidityIntoAddr(dst, bAddr, bNulls, rows));
          }
        }
      }
    }
  }

  @Test
  public void theOutputPlanWritesTheSegmentFormsBytes() {
    // Four outputs of 24-byte slots: a zero, a fill, a copy of column 0 and the AND of both.
    int rows = 130;
    int nominal = (rows + 7) / 8;
    try (Arena arena = Arena.ofConfined()) {
      long[] src = {addressOf(buffer(arena, 5, nominal)), addressOf(buffer(arena, 6, nominal))};
      int[] nulls = {3, 5};
      String plan = "" + VarkaVectorSupport.PLAN_ZERO + VarkaVectorSupport.PLAN_FILL
          + VarkaVectorSupport.PLAN_COPY + (char) 0
          + VarkaVectorSupport.PLAN_AND + (char) 2 + (char) 0 + (char) 1;
      same("prepareOutputValidity", 4 * 24, seg -> {
        VarkaVectorSupport.zero(seg.asSlice(0, nominal));
        VarkaVectorSupport.setValid(seg.asSlice(24, nominal), rows);
        VarkaVectorSupport.copyColumnValidity(seg.asSlice(48, nominal), src[0], nulls[0], rows);
        VarkaVectorSupport.andColumnValidity(
            seg.asSlice(72, nominal), src[0], nulls[0], src[1], nulls[1], rows);
      }, base -> VarkaVectorSupport.prepareOutputValidity(
          new long[] {base, base + 24, base + 48, base + 72}, src, nulls, plan, rows));
    }
  }
}
