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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.VarkaTwoWordSpikeBenchmark.Arm;
import org.apache.spark.sql.VarkaTwoWordSpikeBenchmark.Form;
import org.apache.spark.sql.VarkaTwoWordSpikeBenchmark.Op;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;

/**
 * {@link VarkaTwoWordSpikeSuite}'s check at two long lanes, and a test that the benchmark's
 * intrinsic check can see a fallback. An x86 runner prefers four long lanes or eight, so the code
 * the spike is about runs only in a JVM of its own with a 128-bit width.
 */
@VarkaSuite(ownJvm = true, jvmFlags = {"-XX:+IgnoreUnrecognizedVMOptions", "-XX:UseAVX=2",
    "-XX:MaxVectorSize=16"})
public final class VarkaTwoWordSpikeNarrowSuite {

  @Test
  @DisplayName("every loop in every form agrees with BigInteger at two long lanes")
  void everyLoopAgrees() {
    assumeTwoLanes();
    VarkaTwoWordSpikeSuite.ROWS.forEach(VarkaTwoWordSpikeBenchmark::checkAll);
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("the intrinsic check reads calls left in Java in the reference's sum")
  void intrinsicCheckSeesAFallback() {
    assumeTwoLanes();
    assumeTrue(VarkaTwoWordSpikeBenchmark.referenceFallsBack(), "x86 alone refuses two lanes");
    Arm reference = VarkaTwoWordSpikeBenchmark.arms().stream()
        .filter(a -> a.op() == Op.ADD && a.form() == Form.REARRANGE).findFirst().orElseThrow();
    assertFalse(VarkaTwoWordSpikeBenchmark.fallbacks(reference).isEmpty(),
        "no call left in Java in " + reference.method());
  }

  private static void assumeTwoLanes() {
    assumeTrue(VarkaTwoWordSpikeBenchmark.L == 2, "the JVM's width flag did not take");
  }
}
