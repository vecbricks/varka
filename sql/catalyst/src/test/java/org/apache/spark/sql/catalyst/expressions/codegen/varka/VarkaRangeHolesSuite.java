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

/** {@link VarkaRangeHoles} at a fixed size; {@code -Dvarka.rangeHoles.size=N} searches further. */
@VarkaSuite
public class VarkaRangeHolesSuite {

  /** Faults left unfixed, by the report's names; the search must find each of them. */
  private static final Set<String> KNOWN_UNSOUND = Set.of();

  private static final int SIZE = Integer.getInteger("varka.rangeHoles.size", 4);

  @Test
  @DisplayName("no rule of the range analysis is unsound, bar the known ones")
  void onlyKnownRulesAreUnsound() {
    VarkaRangeHoles.Report report = VarkaRangeHoles.search(SIZE);
    System.out.println("range holes at size " + SIZE + ": " + report);
    assertEquals(KNOWN_UNSOUND, report.rules(), report.toString());
    // A search that enumerates or judges much less than it did would pass for the wrong reason.
    assertTrue(SIZE < 4 || report.kept >= 18_000 && report.removed >= 160_000, report.toString());
  }

  @Test
  @DisplayName("a planted fault is reported by its name, with a query")
  void aPlantedFaultIsFound() {
    VarkaRangeHoles.Report report = VarkaRangeHoles.searchPlanted(3);
    String rule = "LiteralSlot/LONG";
    assertTrue(report.violations.containsKey(rule), report.toString());
    assertTrue(report.overflowing.containsKey(rule), report.toString());
    assertTrue(String.valueOf(report.wrong.get(rule)).contains("; SQL: try_add("),
        report.toString());
  }
}
