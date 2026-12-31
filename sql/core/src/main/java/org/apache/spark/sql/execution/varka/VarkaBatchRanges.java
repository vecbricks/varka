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

import java.util.BitSet;

import org.apache.arrow.vector.BaseFixedWidthVector;
import org.apache.arrow.vector.ValueVector;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.IntRangeOps;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDerivedKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMemorySanitizer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaOperandRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneData;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneTable;
import org.apache.spark.sql.vectorized.ArrowColumnVector;
import org.apache.spark.sql.vectorized.ColumnarBatch;

/**
 * The range of each batch-argument program's operand for the batch in hand: each column that some
 * operand reads is measured once, and each program's {@link VarkaOperandRange} works the operand's
 * range out from the columns'. So the batch is measured once, whatever the number of kernels that
 * could serve it. The evaluator asks {@link #measure} for the batch's need and the runner reads the
 * ranges when it writes the arguments, so both read the same ranges. A timestamp column of the
 * Arrow cache brings its range with it, and its rows are not read here ({@link VarkaColumnRange}).
 *
 * <p>The programs are those of {@link VarkaBatchArgs#layout}, in its order, which does not depend
 * on the zone form, so one object serves every kernel of an evaluator. It belongs to one task and
 * allocates nothing after it is built.
 */
public final class VarkaBatchRanges {

  /**
   * The need of a batch that no kernel covers: an operand whose range cannot be worked out, or one
   * with a live value within 18 hours of an end of a long, where the conversion may not give a
   * long. For a program of local times {@code changes} answers
   * more than the steps of any kernel within 36 hours of an end, and so has a limit of its own.
   */
  public static final int NOT_COVERED = Integer.MAX_VALUE;

  private final VarkaOperandRange[] operand;
  private final VarkaZoneData[] zone;
  private final VarkaDerivedKind[] derived;
  /** The kernel input slots that some operand reads, ascending, and which of them hold longs. */
  private final int[] slots;
  private final boolean[] wide;
  /** The range of each such column for the batch, at its slot. */
  private final boolean[] inLive;
  private final boolean[] inNulls;
  private final long[] inLeast;
  private final long[] inGreatest;
  /** Each program's range. */
  private final boolean[] live;
  private final long[] least;
  private final long[] greatest;
  private boolean insideTable;
  /** Where a pass and a range program write their two values. */
  private final long[] pair = new long[2];

  /**
   * @param operand the range program of each program's operand
   * @param zone the offsets of each program's zone
   * @param derived each kernel input's derivation, or null for a column read as it is; an input
   *        that some operand reads is no computed one
   */
  public VarkaBatchRanges(
      VarkaOperandRange[] operand, VarkaZoneData[] zone, VarkaDerivedKind[] derived) {
    this.operand = operand;
    this.zone = zone;
    this.derived = derived;
    int inputs = derived.length;
    var read = new BitSet(inputs);
    this.wide = new boolean[inputs];
    for (VarkaOperandRange o : operand) {
      for (int k = 0; k < o.columns(); k++) {
        if (o.lane(k) != LaneType.LONG && o.lane(k) != LaneType.INT) {
          throw VarkaErrors.illegalArgument("no pass over a column of lane " + o.lane(k));
        }
        read.set(o.column(k));
        wide[o.column(k)] = o.lane(k) == LaneType.LONG;
      }
    }
    this.slots = read.stream().toArray();
    this.inLive = new boolean[inputs];
    this.inNulls = new boolean[inputs];
    this.inLeast = new long[inputs];
    this.inGreatest = new long[inputs];
    this.live = new boolean[operand.length];
    this.least = new long[operand.length];
    this.greatest = new long[operand.length];
  }

  public int programs() {
    return operand.length;
  }

  /**
   * Measures the columns of this batch's {@code len} rows that the operands read, works out each
   * program's range and answers the batch's need: the greatest count of changes of offset that any
   * program's range spans, 0 where no program has a live row, and {@link #NOT_COVERED} where a
   * range is unknown or a live value is within 18 hours of an end of a long. What a null row holds
   * counts for nothing.
   *
   * @param inputOrdinals the batch column of each kernel input
   */
  public int measure(ColumnarBatch batch, int len, int[] inputOrdinals) {
    // Under the memory sanitizer every buffer the pass reads is registered in a window of its own.
    VarkaMemorySanitizer.begin();
    try {
      for (int s : slots) {
        measureColumn(s, (ArrowColumnVector) batch.column(inputOrdinals[s]), len);
      }
    } finally {
      VarkaMemorySanitizer.end();
    }
    int need = 0;
    insideTable = true;
    for (int p = 0; p < operand.length; p++) {
      VarkaOperandRange.State state = operand[p].range(inLive, inNulls, inLeast, inGreatest,
          pair);
      live[p] = state == VarkaOperandRange.State.LIVE;
      if (state == VarkaOperandRange.State.UNKNOWN) {
        // Not live, and yet some row may be.
        insideTable = false;
        need = NOT_COVERED;
      }
      if (!live[p]) {
        continue;
      }
      least[p] = pair[0];
      greatest[p] = pair[1];
      insideTable &= VarkaZoneTable.covers(least[p], greatest[p]);
      if (least[p] < Long.MIN_VALUE + VarkaBatchArgs.MAX_OFFSET_MICROS
          || greatest[p] > Long.MAX_VALUE - VarkaBatchArgs.MAX_OFFSET_MICROS) {
        need = NOT_COVERED;
      } else if (need != NOT_COVERED) {
        need = Math.max(need, zone[p].changes(least[p], greatest[p]));
      }
    }
    return need;
  }

  private void measureColumn(int slot, ArrowColumnVector column, int len) {
    ValueVector vector = column.getValueVector();
    BaseFixedWidthVector v = VarkaInputVectors.values(vector, derived[slot]);
    int nullCount = vector.getNullCount();
    if (VarkaMemorySanitizer.ENABLED) {
      VarkaMemorySanitizer.register("input data", slot, v.getDataBuffer());
      if (nullCount != len) {
        VarkaMemorySanitizer.register("input validity", slot, vector.getValidityBuffer());
      }
    }
    long data = v.getDataBuffer().memoryAddress();
    long validity = nullCount == len ? 0L : vector.getValidityBuffer().memoryAddress();
    inLive[slot] = wide[slot]
        ? VarkaColumnRange.of(column, data, validity, nullCount, len, pair)
        : IntRangeOps.leastAndGreatest(data, validity, nullCount, len, pair);
    inNulls[slot] = nullCount != 0;
    inLeast[slot] = pair[0];
    inGreatest[slot] = pair[1];
  }

  /**
   * Whether a kernel that reads a table ({@link VarkaZoneTable}) covers the batch measured: every
   * program's range is known, and each live one lies between the table's ends. The count of changes
   * does not matter to it.
   */
  public boolean insideTable() {
    return insideTable;
  }

  /** Whether program {@code p}'s operand has a live row in the batch measured. */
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
