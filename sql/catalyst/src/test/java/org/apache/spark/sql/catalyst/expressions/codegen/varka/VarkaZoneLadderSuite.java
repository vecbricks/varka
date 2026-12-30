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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/** The rules of {@link VarkaZoneLadder}: the rungs, the choice of one and the emission of none. */
@VarkaSuite
public final class VarkaZoneLadderSuite {

  @Test
  @DisplayName("the rungs rise in steps, and the admission form is the rung with the most")
  void rungsRise() {
    int previous = -1;
    for (ZoneForm rung : VarkaZoneLadder.RUNGS) {
      assertTrue(rung.steps() > previous, rung.toString());
      previous = rung.steps();
    }
    assertEquals(VarkaZoneLadder.RUNGS.getLast(), VarkaZoneLadder.ADMISSION);
  }

  @Test
  @DisplayName("the least rung that covers a count of changes is taken, and none past eight")
  void leastRungThatCovers() {
    int widest = VarkaZoneLadder.widest(false);
    ZoneForm[] want = {ZoneForm.ONE, ZoneForm.STEPS_2, ZoneForm.STEPS_2, ZoneForm.STEPS_8,
        ZoneForm.STEPS_8};
    int[] changes = {0, 1, 2, 3, 8};
    for (int i = 0; i < changes.length; i++) {
      assertEquals(want[i], VarkaZoneLadder.RUNGS.get(VarkaZoneLadder.rung(changes[i], widest)),
          "changes " + changes[i]);
    }
    assertEquals(-1, VarkaZoneLadder.rung(9, widest));
  }

  @Test
  @DisplayName("a ladder that stops at two steps covers no count over two")
  void stopsAtTwo() {
    int widest = VarkaZoneLadder.widest(true);
    assertEquals(ZoneForm.STEPS_2, VarkaZoneLadder.RUNGS.get(widest));
    assertEquals(widest, VarkaZoneLadder.rung(2, widest));
    assertEquals(-1, VarkaZoneLadder.rung(3, widest));
  }

  @Test
  @DisplayName("the ladder has no steps of its own, and neither has a table")
  void ladderHasNoSteps() {
    IllegalStateException refused =
        assertThrows(IllegalStateException.class, ZoneForm.LADDER::steps);
    assertTrue(refused.getMessage().contains(VarkaZoneLadder.LADDER_REASON), refused::getMessage);
    assertFalse(VarkaZoneLadder.RUNGS.contains(ZoneForm.LADDER));
    // A table has none either, and says so of itself.
    IllegalStateException table =
        assertThrows(IllegalStateException.class, ZoneForm.TABLE::steps);
    assertTrue(table.getMessage().contains(VarkaZoneTable.NO_STEPS_REASON), table::getMessage);
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("an emission under the ladder is the admission form's")
  void emissionUnderTheLadder() {
    assertEquals(VarkaZoneLadder.ADMISSION, VarkaZoneLadder.emitted(VarkaEmitOptions.DEFAULTS));
    List<VarkaVectorIR> roots = List.of(new ToLocal(new ColumnRef(0, LaneType.LONG), 0));
    var underDefaults = VarkaEmittedClass.measure(
        VarkaEmitterFixtures.emit(roots, 1, 0, VarkaEmitOptions.DEFAULTS).bytes());
    var underAdmission = VarkaEmittedClass.measure(VarkaEmitterFixtures.emit(roots, 1, 0,
        VarkaEmitOptions.DEFAULTS.withZoneForm(VarkaZoneLadder.ADMISSION)).bytes());
    assertEquals(underAdmission.codeLength(), underDefaults.codeLength());
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("the default renders no zone form, and a rung renders its own")
  void defaultRendersNothing() {
    assertFalse(VarkaEmitOptions.DEFAULTS.canonical().contains("zoneForm="));
    assertTrue(VarkaEmitOptions.DEFAULTS.withZoneForm(ZoneForm.STEPS_2).canonical()
        .contains("zoneForm=STEPS_2"));
  }
}
