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

package org.apache.spark.sql.catalyst.expressions.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFailureSignature;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaReproduction;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.types.DataTypes;

/**
 * The list of time zones a kernel's nodes name by index, on its way from the compile to the
 * result and to a reproduction file: a zone has one index, an entry that declines leaves none
 * behind, and no kernel is made whose nodes name a zone past the list.
 */
@VarkaSuite
public final class VarkaZoneListSuite {

  private static final String PODGORICA = "Europe/Podgorica";
  private static final String KATHMANDU = "Asia/Kathmandu";
  private static final String UTC = "UTC";

  private static DeclineSink sink() {
    Seq<Attribute> noColumns = CollectionConverters.asScala(List.<Attribute>of()).toList();
    return new DeclineSink(noColumns, VarkaMatrixRuns.BASE);
  }

  private static VarkaVectorIR local(int zone) {
    return new ToLocal(new ColumnRef(0, LaneType.LONG), zone);
  }

  private static CompiledVarkaProjection compiled(List<VarkaVectorIR> outputs,
      List<String> zones) {
    return new CompiledVarkaProjection(outputs,
        outputs.stream().map(o -> DataTypes.LongType).toList(), List.of(0), List.of(), List.of(),
        List.of(), List.of(), List.of(), zones);
  }

  @Test
  @DisplayName("a zone has one index, given at its first use")
  void oneIndexForZone() {
    var sink = sink();
    assertEquals(List.of(), sink.zoneIds());
    assertEquals(0, sink.zone(PODGORICA));
    assertEquals(1, sink.zone(KATHMANDU));
    assertEquals(0, sink.zone(PODGORICA));
    assertEquals(2, sink.zone(UTC));
    assertEquals(1, sink.zone(KATHMANDU));
    assertEquals(List.of(PODGORICA, KATHMANDU, UTC), sink.zoneIds());
  }

  @Test
  @DisplayName("truncateZones drops the later zones, and one used again takes the index left")
  void truncateDropsTheLater() {
    var sink = sink();
    sink.zone(PODGORICA);
    int mark = sink.zoneMark();
    sink.zone(KATHMANDU);
    sink.zone(UTC);
    sink.truncateZones(mark);
    assertEquals(List.of(PODGORICA), sink.zoneIds());
    assertEquals(1, sink.zone(UTC));
    assertEquals(0, sink.zone(PODGORICA));
    sink.truncateZones(sink.zoneMark());
    assertEquals(List.of(PODGORICA, UTC), sink.zoneIds());
  }

  @Test
  @DisplayName("restoring an entry's marks takes back its zones with its other tables")
  void marksRestoreTheZones() {
    var sink = sink();
    var inputs = new VarkaSlotTable();
    var literals = new VarkaSlotTable();
    inputs.intern(3);
    sink.longSlot(7L);
    sink.zone(PODGORICA);
    var marks = VarkaExpressionCompiler.Marks.of(inputs, literals, sink);
    inputs.intern(4);
    literals.intern(5);
    sink.longSlot(8L);
    sink.bound(4, 0, 1);
    sink.used(VarkaFamily.values()[0]);
    sink.zone(KATHMANDU);
    marks.restore(inputs, literals, sink);
    assertEquals(List.of(PODGORICA), sink.zoneIds());
    assertEquals(marks, VarkaExpressionCompiler.Marks.of(inputs, literals, sink));
  }

  @Test
  @DisplayName("a result whose nodes name a zone past its list is refused")
  void resultNeedsItsZones() {
    assertEquals(List.of(PODGORICA), compiled(List.of(local(0)), List.of(PODGORICA)).zones());
    var two = List.of(local(1), local(0));
    assertEquals(List.of(UTC, PODGORICA), compiled(two, List.of(UTC, PODGORICA)).zones());
    for (List<String> tooFew : List.of(List.<String>of(), List.of(UTC))) {
      var e = assertThrows(IllegalArgumentException.class, () -> compiled(two, tooFew));
      assertTrue(e.getMessage().contains("name 2 time zones"), e.getMessage());
    }
    // The list is the result's own, whatever the caller does with its copy.
    var ids = new ArrayList<>(List.of(UTC));
    var kernel = compiled(List.of(local(0)), ids);
    ids.clear();
    assertEquals(List.of(UTC), kernel.zones());
  }

  private static VarkaReproduction file(List<String> zones) {
    return new VarkaReproduction(new VarkaFailureSignature("IllegalStateException", "x"),
        "kernel-failure", "Varka context:", "2026-12-27T12:00:00Z", "25", false,
        "0123456789abcdef", 1, 0, false, "", List.of("(toLocal:0 col:0:long)"), List.of(),
        List.of(3_600_000_000L, Long.MAX_VALUE, 0L), zones, null, null);
  }

  @Test
  @DisplayName("a reproduction reads back with its zones, and one without the line has none")
  void reproductionKeepsTheZones() {
    var written = file(List.of(PODGORICA, "+05:30"));
    assertTrue(written.render().contains("\nzones: Europe/Podgorica,+05:30\n"), written.render());
    var read = VarkaReproduction.parse(written.render());
    assertEquals(written.zones(), read.zones());
    assertEquals(written.longLiterals(), read.longLiterals());
    assertEquals(written.render(), read.render());
    String without = file(List.of()).render();
    assertFalse(without.contains("zones"), without);
    assertEquals(List.of(), VarkaReproduction.parse(without).zones());
  }
}
