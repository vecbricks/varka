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

import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link VarkaRangeHoles} at a fixed size. {@code -Dvarka.rangeHoles.size=N} searches further;
 * {@link VarkaRangeHoles#main} is the chunked offline form.
 */
@VarkaSuite
public class VarkaRangeHolesSuite {

  /**
   * The rules known to be unsound, each of which the search must find. A rule that is fixed comes
   * out of this set in the change that fixes it. {@code ConstDivide} divides an interval past
   * int32 although the lane has wrapped. {@code DroppedCheckOffZero} is the drop test reading
   * an interval that holds only modulo 2^32 as a bound, which it can be led to only by operand
   * intervals that exclude zero; the compiler builds none, so no query reaches it.
   */
  private static final Set<String> KNOWN_UNSOUND = Set.of("ConstDivide", "DroppedCheckOffZero");

  private static final int SIZE = Integer.getInteger("varka.rangeHoles.size", 4);

  @Test
  @DisplayName("no rule of the range analysis is unsound, bar the known ones")
  void onlyKnownRulesAreUnsound() {
    VarkaRangeHoles.Report report = VarkaRangeHoles.search(SIZE, false);
    System.out.println("range holes at size " + SIZE + ": " + report);
    assertEquals(KNOWN_UNSOUND, report.rules(), report.toString());
    assertTrue(report.wrong.keySet().containsAll(KNOWN_UNSOUND),
        "a violation without a wrong answer: " + report);
  }
}
