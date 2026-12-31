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

package org.apache.spark.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.VarkaTwoWordSpikeBenchmark.Arm;
import org.apache.spark.sql.VarkaTwoWordSpikeBenchmark.Data;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;

/**
 * The two-word spike's loops, the scalar ones included, against {@code BigInteger} at the host's
 * own width, so that a wrong loop fails a pull request and not the dispatch that times it. {@link
 * VarkaTwoWordSpikeNarrowSuite} runs the same check at two long lanes, the width the spike is
 * about. Which form is faster is the benchmark's question.
 */
@VarkaSuite
public final class VarkaTwoWordSpikeSuite {

  /** Row counts below a group, around a selection word, and past every edge in every lane. */
  static final List<Integer> ROWS =
      List.of(1, 2, 3, 63, 64, 65, 129, VarkaTwoWordSpikeBenchmark.EDGE_ROWS / 64 * 64 + 65);

  @Test
  @DisplayName("every loop in every form agrees with BigInteger")
  void everyLoopAgrees() {
    ROWS.forEach(VarkaTwoWordSpikeBenchmark::checkAll);
  }

  @Test
  @DisplayName("each operation has every form this width builds, each by its own loop")
  void armsCoverThePlan() {
    var loops = new HashSet<String>();
    for (Arm arm : VarkaTwoWordSpikeBenchmark.arms()) {
      String name = "loop" + arm.op() + arm.form().name().replace("_", "");
      assertTrue(name.equalsIgnoreCase(arm.method()), arm.method() + " is not " + name);
      assertTrue(loops.add(name), name + " twice");
    }
    // At two lanes seven forms of the sum and eight of the comparison; three are for two alone.
    assertEquals(VarkaTwoWordSpikeBenchmark.L == 2 ? 15 : 9, loops.size());
  }

  @Test
  @DisplayName("the columns reach every outcome of the carry, the borrow and the sign")
  void dataReachesEveryOutcome() {
    int rows = VarkaTwoWordSpikeBenchmark.EDGE_ROWS;
    // By the outcome a row has: whether the low words carry or borrow, and x's and y's signs.
    int[] carries = new int[8];
    int[] borrows = new int[8];
    int[] lowDecides = new int[2];
    try (Arena arena = Arena.ofConfined()) {
      Data d = VarkaTwoWordSpikeBenchmark.data(arena, rows);
      for (int i = 0; i < rows; i++) {
        BigInteger x = VarkaTwoWordSpikeBenchmark.slot(d.x(), i);
        BigInteger y = VarkaTwoWordSpikeBenchmark.slot(d.y(), i);
        long xl = x.longValue();
        long yl = y.longValue();
        int signs = (x.signum() < 0 ? 2 : 0) + (y.signum() < 0 ? 1 : 0);
        carries[signs + (Long.compareUnsigned(xl + yl, xl) < 0 ? 4 : 0)]++;
        borrows[signs + (Long.compareUnsigned(xl, yl) < 0 ? 4 : 0)]++;
        if (x.shiftRight(64).equals(y.shiftRight(64)) && xl != yl) {
          lowDecides[x.compareTo(y) < 0 ? 1 : 0]++;
        }
      }
    }
    for (int k = 0; k < 8; k++) {
      assertTrue(carries[k] > rows / 64, carries[k] + " rows of carry and signs " + k);
      assertTrue(borrows[k] > rows / 64, borrows[k] + " rows of borrow and signs " + k);
    }
    assertTrue(lowDecides[0] > rows / 64 && lowDecides[1] > rows / 64,
        lowDecides[0] + " and " + lowDecides[1] + " rows decided by the low words");
  }

  @Test
  @DisplayName("the intrinsic check counts a body that C2 left out of the loop")
  void intrinsicCheckCountsABodyLeftOut() {
    String owner = VarkaTwoWordSpikeBenchmark.class.getName();
    String site = "    @ 155   " + owner + "::bodyAdd (380 bytes)   ";
    var lines = List.of("  3339 3066    b  4       " + owner + "::loopAdd (72 bytes)",
        "    @ 90   jdk.internal.vm.vector.VectorSupport::load (38 bytes)   (intrinsic)", site);
    assertEquals(0, VarkaDecimalRemainderSpikeBenchmark.fallbacks(lines, owner, "loopAdd", false)
        .size());
    assertEquals(1, VarkaDecimalRemainderSpikeBenchmark.fallbacks(List.of(lines.get(0),
        lines.get(1), site + "failed to inline: callee is too large"), owner, "loopAdd", false)
        .size());
  }
}
