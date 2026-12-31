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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;

/**
 * The kernel that reads a zone's table ({@link VarkaZoneTable}) at each count of long lanes that a
 * host may have, whatever this one has: wider than the host, every vector is an object and the
 * answers are the same. It is apart from {@link VarkaZoneTableSuite}, whose allocation test a
 * second species in the JVM would spoil.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaZoneTableLanesSuite {

  @ParameterizedTest(name = "{0} lanes")
  @ValueSource(ints = {2, 4, 8})
  @DisplayName("a kernel answers before, at and after each change of its table")
  void besideEachChange(int lanes) {
    VarkaZoneTableSuite.answersBesideEachChange(
        VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.TABLE).withLanesOverride(lanes));
  }

  @ParameterizedTest(name = "{0} lanes")
  @ValueSource(ints = {2, 4, 8})
  @DisplayName("a kernel of each rule answers beside each window of its table of local times")
  void besideEachWindow(int lanes) {
    VarkaZoneLocalTableSuite.answersBesideEachWindow(
        VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.TABLE).withLanesOverride(lanes));
  }
}
