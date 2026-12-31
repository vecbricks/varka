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

package org.apache.spark.sql.catalyst.expressions.codegen.varka;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.Arrays;

import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * The index maps of a kernel whose zone nodes read a {@link VarkaZoneTable} over a plain column
 * ({@link VarkaEmitOptions.ZoneIndex#MAP}): for each row of the batch, where its instant's bucket
 * starts inside a table. A gather takes its indices from an {@code int[]}, so they have to be
 * stored first. The driver has {@link #write} store a whole batch's before any loop runs, once for
 * each column whatever the number of zones it is read in, and the bodies gather by them.
 *
 * <p>The maps lie in the kernel's {@code scalarArgs}, after its int literals, one after another by
 * {@link #start}. The array is the caller's: {@link #fit} makes it long enough for a batch, and a
 * runner keeps it for the batches that follow. What lies past the literals is the kernel's to
 * write, and no batch reads what another left.
 */
public final class VarkaZoneIndexMap {

  private static final VectorSpecies<Long> LONGS = LongVector.SPECIES_PREFERRED;
  /** As wide as {@link #LONGS}: the one shape the narrowing compiles at. */
  private static final VectorSpecies<Integer> INTS = IntVector.SPECIES_PREFERRED;

  static {
    // This class runs vector code on the query path without a kernel, so the shared Vector API
    // templates are warmed before its first use (see VarkaVectorTemplateWarmup).
    VarkaVectorTemplateWarmup.beforeVectorCode();
  }

  private static final ByteOrder ORDER = ByteOrder.LITTLE_ENDIAN;
  private static final ValueLayout.OfLong WORD = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ORDER);

  /**
   * The entries of a map past its batch's rows, more than any long vector has lanes: the gather of
   * the last, partial lane group reads a whole vector of indices, and {@link #write} stores one.
   */
  static final int PADDING = 64;

  private VarkaZoneIndexMap() {
  }

  /**
   * Where map {@code map} of a batch of {@code rows} rows starts in the {@code scalarArgs} of a
   * kernel of {@code numLiterals} literals; for the count of maps, where the last one ends.
   */
  public static int start(int numLiterals, int map, int rows) {
    return numLiterals + map * (rows + PADDING);
  }

  /**
   * {@code scalarArgs} where it is long enough for {@code kernel} to run {@code rows} rows
   * ({@link VarkaFusedKernel#scalarArgsLength}), else a longer copy of it.
   */
  public static int[] fit(VarkaFusedKernel kernel, int[] scalarArgs, int rows) {
    int needed = kernel.scalarArgsLength(rows);
    return needed <= scalarArgs.length ? scalarArgs : Arrays.copyOf(scalarArgs, needed);
  }

  /**
   * Writes the map of a column to {@code map} from {@code start} on, {@link #PADDING} and all. A
   * null row is read like any other: whatever it holds, its entry is inside a table.
   *
   * @param column the address of the column's {@code rows} longs
   */
  public static void write(long column, int rows, int[] map, int start) {
    MemorySegment src = VarkaSegments.memory(column, rows * 8L);
    int bound = LONGS.loopBound(rows);
    int i = 0;
    for (; i < bound; i += LONGS.length()) {
      // The narrowed longs fill the low half of the ints. The zeros above them are written over by
      // the next step, and by the fill below after the last one.
      ((IntVector) LongVector.fromMemorySegment(LONGS, src, column + i * 8L, ORDER)
          .sub(VarkaZoneTable.ORIGIN)
          .lanewise(VectorOperators.LSHR, (long) VarkaZoneTable.SHIFT)
          .convertShape(VectorOperators.L2I, INTS, 0))
          .min(VarkaZoneTable.BUCKETS - 1)
          .lanewise(VectorOperators.LSHL, 1)
          .intoArray(map, start + i);
    }
    for (; i < rows; i++) {
      map[start + i] = 2 * VarkaZoneTable.index(src.get(WORD, column + i * 8L));
    }
    Arrays.fill(map, start + rows, start + rows + PADDING, 0);
  }
}
