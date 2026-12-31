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

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCompiledCheck.History;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * The integral division's edges in C2's code (VARKA-30), at the int lane and at the long one: a
 * zero divisor and the lane's least value by {@code -1}, met by a kernel that was warmed on other
 * values, through the histories of {@link VarkaCompiledCheck}. {@code VarkaEmitterIntDivideSuite}
 * holds the same answers at the int lane, and {@code VarkaEmitterLongDivideSuite} at the long one,
 * in kernels run once, which no compiler reaches. The float route, which a {@code TINYINT} and a
 * {@code SMALLINT} division take, has no compiled check.
 *
 * <p>A suite and a JVM of its own, since those emit at several lane counts: once a JVM has met
 * a second species of a lane, C2 boxes the vectors of every later kernel, which no user's JVM
 * runs. Every kernel here is at the preferred width.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaIntDivideCompiledSuite {

  private static final List<LaneType> LANES = List.of(LaneType.INT, LaneType.LONG);

  /** The tries a case gets to end its warm-up in C2's code. */
  private static final int TRIES = 3;

  /**
   * One division as a case of the compiled check, over the edge pairs in turn, its first row plain
   * and nulls in both columns. A zero divisor is among the pairs except under {@code FAIL}, where
   * {@code quiet-guard} adds one, and so is the least value by {@code -1} except where it
   * condemns the batch too, and {@code quiet-guard} adds that pair as well. The long lane is
   * emitted at the level whose conversions it needs.
   */
  private static VarkaFuzzCase edgeCase(LaneType lane, DivKind kind, Overflow mode) {
    var root = division(lane, kind, mode);
    long min = lane.minValue();
    long max = lane.maxValue();
    long[] as = {7, min, min, 5, 0, max, min, -7};
    long[] bs = {3, root.checksOverflow() ? 1 : -1, 0, 0, 0, -1, min, -4};
    int rows = 43;
    var data = new long[2][rows];
    var nulls = new boolean[2][rows];
    for (int i = 0; i < rows; i++) {
      data[0][i] = as[i % as.length];
      long b = bs[i % bs.length];
      data[1][i] = b == 0 && mode == Overflow.FAIL ? 1 : b;
      nulls[0][i] = i % 5 == 4;
      nulls[1][i] = i % 7 == 6;
    }
    var options = VarkaMatrixRuns.BASE.withLanesOverride(0);
    return new VarkaFuzzCase(lane, List.of(root), 2, new long[0], rows, nulls, data, false,
        lane == LaneType.LONG ? options.withUseAVX(VarkaEmitOptions.AVX512_LEVEL) : options,
        -1, -1, lane + " " + kind + " " + mode);
  }

  private static IntDivide division(LaneType lane, DivKind kind, Overflow mode) {
    return new IntDivide(kind, mode, new ColumnRef(0, lane), new ColumnRef(1, lane));
  }

  /** {@code c} in history {@code h} on the kernel of {@code emitted}, failing on a wrong answer. */
  private static VarkaCompiledCheck.Run run(VarkaFuzzCase c, VarkaVectorIR emitted, History h,
      VarkaCompiledCheck.Settings settings) {
    var run = VarkaCompiledCheck.run(c,
        name -> VarkaLoopEmitter.emit(name, List.of(emitted), 2, 0, null, null, c.options()),
        settings.withOnly(h), c.label()).runs().getFirst();
    assertNull(run.skipped(), c.label() + " " + h.label);
    return run;
  }

  /**
   * Whether {@code c}'s warm-up before the compared batches of {@code h} ended in C2's code in
   * some try. Every try's answers are compared, whichever tier served them.
   */
  private static boolean reached(VarkaFuzzCase c, History h) {
    var settings = VarkaCompiledCheck.Settings.fromProperties();
    for (int i = 0; i < TRIES; i++) {
      var run = run(c, c.roots().getFirst(), h, settings);
      // The warm-up's decisions are confirmed once the witness has seen every compile of the run.
      VarkaTierWitness.get().settle();
      if (run.confirmed()) {
        return true;
      }
    }
    return false;
  }

  /** Cancels a test on a JVM without C2, where no warm-up ends in its code. */
  private static void assumeC2() {
    assumeTrue(VarkaKernelCompileDirective.readyForWarmup(), "this JVM cannot warm a kernel to C2");
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("C2 code warmed without the edges answers the least int by -1 and nulls or "
      + "declines a zero divisor")
  public void compiledCodeMeetsTheEdges() {
    assumeC2();
    meetsTheEdges(LaneType.INT);
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("C2 code warmed without the edges answers Long.MIN_VALUE by -1, or declines it "
      + "for an ANSI div, and nulls or declines a zero divisor")
  public void compiledLongCodeMeetsTheEdges() {
    assumeC2();
    if (VarkaHostIsa.host().conversionsAreInstructions()) {
      meetsTheEdges(LaneType.LONG);
      return;
    }
    // No user's kernel divides longs on this host: its conversions are the Vector API's Java
    // loop, whose calls are too slow to wait on C2 for. The answers alone are compared.
    var settings = VarkaCompiledCheck.Settings.fromProperties().withSettleMillis(1L);
    try {
      for (DivKind kind : DivKind.values()) {
        for (Overflow mode : List.of(Overflow.NULL, Overflow.FAIL)) {
          var c = edgeCase(LaneType.LONG, kind, mode);
          run(c, c.roots().getFirst(), mode == Overflow.FAIL ? History.QUIET_GUARD
              : History.WARM_OTHER, settings);
        }
      }
    } finally {
      VarkaTierWitness.close();
    }
  }

  private static void meetsTheEdges(LaneType lane) {
    var missed = new ArrayList<String>();
    try {
      for (DivKind kind : DivKind.values()) {
        var nulling = edgeCase(lane, kind, Overflow.NULL);
        var failing = edgeCase(lane, kind, Overflow.FAIL);
        // Warmed on another draw of the columns, which holds an edge only by a rare chance.
        if (!reached(nulling, History.WARM_OTHER)) {
          missed.add(nulling.label() + " " + History.WARM_OTHER.label);
        }
        if (!reached(failing, History.WARM_OTHER)) {
          missed.add(failing.label() + " " + History.WARM_OTHER.label);
        }
        if (!reached(failing, History.QUIET_GUARD)) {
          missed.add(failing.label() + " " + History.QUIET_GUARD.label);
        }
      }
    } finally {
      VarkaTierWitness.close();
    }
    // The answers were right, but not all of them C2's: cancelled, not passed.
    assumeTrue(missed.isEmpty(), TRIES + " tries did not warm to C2's code: " + missed);
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("the compiled check fails a kernel that answers a zero divisor FAIL must decline")
  public void compiledCheckCatchesAMissedZero() {
    assumeC2();
    // The tier is not the subject, so the warm-up is cut short.
    var settings = VarkaCompiledCheck.Settings.fromProperties().withSettleMillis(1L);
    try {
      for (LaneType lane : LANES) {
        var c = edgeCase(lane, DivKind.REM, Overflow.FAIL);
        var untested = division(lane, DivKind.REM, Overflow.WRAP);
        var failure = assertThrows(VarkaCompiledCheck.HistoryFailure.class,
            () -> run(c, untested, History.QUIET_GUARD, settings));
        assertTrue(failure.getMessage().contains("column 1 at 0, past its guard"),
            failure.getMessage());
      }
    } finally {
      VarkaTierWitness.close();
    }
  }
}
