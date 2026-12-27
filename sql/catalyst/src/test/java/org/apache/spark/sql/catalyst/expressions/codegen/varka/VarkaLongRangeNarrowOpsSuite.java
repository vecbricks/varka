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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import jdk.incubator.vector.LongVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link VarkaLongRangeOpsSuite} at two long lanes: its own JVM at 128 bits. */
@VarkaSuite(ownJvm = true, jvmFlags = {"-XX:+IgnoreUnrecognizedVMOptions",
    "-XX:MaxVectorSize=16"})
public final class VarkaLongRangeNarrowOpsSuite extends VarkaLongRangeOpsSuite {

  @Test
  @DisplayName("the suite's flags give two long lanes on x86")
  void runsAtTwoLanes() {
    assumeTrue(VarkaHostIsa.isX86(System.getProperty("os.arch", "")), "the width of x86 only");
    assertEquals(2, LongVector.SPECIES_PREFERRED.length());
  }
}
