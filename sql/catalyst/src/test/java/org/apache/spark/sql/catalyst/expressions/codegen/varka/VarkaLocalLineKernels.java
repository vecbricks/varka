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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;

/**
 * Runs the kernels that turn a local time into an instant, one row a {@code Long}, null for a null
 * row, and gives {@code java.time}'s answers for the same rows.
 */
public final class VarkaLocalLineKernels {

  private VarkaLocalLineKernels() {
  }

  /** As {@link #run(VarkaFusedKernel, long[], Long[][])}, for the kernel of {@code root}. */
  public static Long[] run(VarkaVectorIR root, VarkaEmitOptions options, long[] longArgs,
      Long[]... columns) {
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(List.of(root), columns.length, 0, options));
    try {
      return run(loaded.kernel(), longArgs, columns);
    } finally {
      loaded.loader().release();
    }
  }

  /**
   * Calls {@code kernel}, of long inputs, no literal and one long output, once over {@code columns}
   * and returns its rows. The storage of a null row holds a value no row expects. The call runs
   * inside the window of the memory sanitizer, which checks nothing outside one. A batch the kernel
   * declines is an error.
   */
  public static Long[] run(VarkaFusedKernel kernel, long[] longArgs, Long[]... columns) {
    int n = columns[0].length;
    try (Arena arena = Arena.ofConfined()) {
      long[] data = new long[columns.length];
      long[] validity = new long[columns.length];
      int[] nullCount = new int[columns.length];
      long[] stride = new long[columns.length];
      Arrays.fill(stride, Long.BYTES);
      for (int c = 0; c < columns.length; c++) {
        Long[] column = columns[c];
        var in = VarkaEmitterFixtures.makeLongInput(arena, n, i -> column[i] == null,
            i -> column[i] == null ? 0L : column[i], true);
        data[c] = in.data().address();
        validity[c] = in.validityAddress(n);
        nullCount[c] = in.nullCount();
      }
      var out = VarkaEmitterFixtures.makeLongOutput(arena, n);
      long[] dst = {out.data().address()};
      long[] dstValidity = {out.validity().address()};
      int status = VarkaKernelChecks.sanitized(kernel, n, stride, new long[] {Long.BYTES}, data,
          validity, dst, dstValidity, scratch -> kernel.run(data, validity, nullCount, dst,
              dstValidity, new int[0], longArgs, n, scratch));
      assertEquals(0, status, "the status of a kernel that declined its batch");
      Long[] rows = new Long[n];
      for (int i = 0; i < n; i++) {
        boolean valid = (out.validity().get(ValueLayout.JAVA_BYTE, i / 8L) >> (i % 8) & 1) != 0;
        rows[i] = valid ? out.data().get(ValueLayout.JAVA_LONG, i * 8L) : null;
      }
      return rows;
    }
  }

  /**
   * The arguments of {@code root}'s kernel in {@code form} for a batch of the local times {@code
   * local}, as the runner fills them from {@code zone}, or null for a batch it declines.
   */
  public static @Nullable long[] filled(Zoned root, ZoneForm form, VarkaZoneData zone,
      Long[] local) {
    long[] args = new long[VarkaBatchArgs.count(root, form)];
    // What an earlier batch left: an argument that is not written gives wrong rows.
    Arrays.fill(args, 0x5555_5555_5555L);
    long[] live =
        Arrays.stream(local).filter(Objects::nonNull).mapToLong(Long::longValue).toArray();
    if (live.length == 0) {
      VarkaBatchArgs.neutral(new Program(root, 0, args.length), args);
      return args;
    }
    long least = Arrays.stream(live).min().getAsLong();
    long greatest = Arrays.stream(live).max().getAsLong();
    VarkaZoneData line = VarkaBatchArgs.dataOf(root, zone);
    if (least < Long.MIN_VALUE + VarkaBatchArgs.MAX_OFFSET_MICROS
        || greatest > Long.MAX_VALUE - VarkaBatchArgs.MAX_OFFSET_MICROS
        || line.changes(least, greatest) > form.steps()) {
      return null;
    }
    line.toLocalArgs(least, greatest, form.steps(), args, 0);
    return args;
  }

  /** {@code java.time}'s answer of {@code root} over one row in {@code zone}, or null for null. */
  public static Long expected(VarkaVectorIR root, String zone, Long... row) {
    long[] values = new long[row.length];
    boolean[] isNull = new boolean[row.length];
    for (int c = 0; c < row.length; c++) {
      isNull[c] = row[c] == null;
      values[c] = isNull[c] ? 0L : row[c];
    }
    OptionalLong answer = VarkaReference.mixedValue(
        root, values, isNull, new int[0], new long[0], null, List.of(zone));
    return answer.isPresent() ? answer.getAsLong() : null;
  }
}
