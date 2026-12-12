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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.FloatVector;

import com.sun.management.HotSpotDiagnosticMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The template warm-up calls every Vector API method an emitted kernel calls at least
 * {@link VarkaWarmupReach#OLD_MARK} times (VARKA-397): the methods read off the kernels of the
 * coverage table, the fuzz grammar and the matrix's options, the warm-up's calls counted by a
 * counting copy of its rounds. A lane row that adds a call the warm-up does not make fails here,
 * naming the method, the call and the shape; the fix is a call in the warm-up's rounds, in a block
 * of {@code THIN_CALLS_PER_ROUND}.
 *
 * <p>The two tests that read the corpus are tagged {@link VarkaSuite#C2_CODE}: their subject is
 * the warm-up's reach of the JIT's compile mark, and the corpus the defaults' run reads already
 * holds the kernels of every option configuration of the matrix but the lane counts. Under a
 * configuration that changes only the bytes they would read that corpus again, so they run only
 * where the configuration changes what C2 is given: under a lane count the corpus gains the
 * matrix base's kernels at that count.
 *
 * <p>{@code watchdogMinutes = 20}: the corpus test emits and counts every kernel of the corpus in
 * one test, and on a four-core runner beside a second JVM it took 420 to 599 s across six green
 * PR Builds of 12 December 2026, against the JVM's ten-minute cap; two Builds crossed the cap and
 * the watchdog halted the shared JVM, failing its other suites unrun. Twenty minutes is about
 * twice the slowest green run, as row 744 gave the fuzz suite.
 */
@VarkaSuite(watchdogMinutes = 20)
public final class VarkaWarmupReachSuite {

  private static Map<String, String> corpus;

  /** The corpus's counted methods, emitted once per JVM for the tests that read them. */
  private static synchronized Map<String, String> corpus() throws IOException {
    if (corpus == null) {
      String home = System.getProperty("spark.test.home", System.getenv("SPARK_HOME"));
      assertTrue(home != null, "spark.test.home or SPARK_HOME is not set.");
      corpus = VarkaWarmupReach.corpusTargets(Path.of(home, "sql", "varka", "coverage.json"));
    }
    return corpus;
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("every Vector API method an emitted kernel calls gets 2,000 calls from the warm-up")
  void everyMethodWarmed() throws IOException {
    Map<String, String> emitted = corpus();
    // A scan that read nothing would pass; the coverage rows alone reach 60 methods.
    assertTrue(emitted.size() >= 60, "only " + emitted.size() + " methods read: " + emitted);
    List<String> under = VarkaWarmupReach.underMark(emitted,
        VarkaWarmupReach.warmupCounts(Set.of()), VarkaWarmupReach.OLD_MARK);
    assertTrue(under.isEmpty(), under.size() + " of the " + emitted.size() + " methods the "
        + "kernels call get fewer than " + VarkaWarmupReach.OLD_MARK + " calls from the "
        + "warm-up's rounds; call each in a block of THIN_CALLS_PER_ROUND in "
        + "VarkaVectorTemplateWarmup.Rounds:\n  " + String.join("\n  ", under));
  }

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("a call is counted exactly, and one the rounds stop making is named with no calls")
  void plantedOmission() throws IOException {
    // A call of the doubles' block, counted as if it were not there.
    var planted = new VarkaWarmupReach.Call("DoubleVector", "add",
        "(D)Ljdk/incubator/vector/DoubleVector;");
    String target = VarkaWarmupReach.dispatch(planted, null);
    assertTrue(corpus().containsKey(target), target + " is not in the corpus: " + corpus());
    // Counted, it has exactly the calls its block makes: a counter that credited a call twice, or
    // credited one call site's calls to another, would show here.
    long block = VarkaVectorTemplateWarmup.ROUNDS * VarkaVectorTemplateWarmup.THIN_CALLS_PER_ROUND;
    assertEquals(block, VarkaWarmupReach.warmupCounts(Set.of()).get(target));
    List<String> under = VarkaWarmupReach.underMark(corpus(),
        VarkaWarmupReach.warmupCounts(Set.of(planted)), VarkaWarmupReach.OLD_MARK);
    assertTrue(under.stream().anyMatch(l -> l.startsWith(target + ": 0 calls")),
        "the planted omission of " + target + " is not named: " + under);
  }

  @Test
  @DisplayName("every lane type of the IR is read, and its calls are credited to its own classes")
  void everyLaneCreditedToItself() {
    // Completeness: a lane the reach left out would have no call of its kernels counted.
    assertEquals(VarkaVectorIR.LaneType.values().length, VarkaWarmupReach.LANES.size(),
        "the reach reads " + VarkaWarmupReach.LANES);
    List<String> errors = VarkaWarmupReach.laneErrors(VarkaWarmupReach::receivers);
    assertTrue(errors.isEmpty(), String.join("\n  ", errors));
  }

  @Test
  @DisplayName("float calls credited to the double lane's classes are named, float by float")
  void plantedFloatAsDouble() {
    // VARKA-504's planted fault: the float lane's receivers answered with the double lane's, so
    // a float mask call was counted at a Double class.
    List<String> errors = VarkaWarmupReach.laneErrors(lane -> VarkaWarmupReach.receivers(
        lane == FloatVector.class ? DoubleVector.class : lane));
    assertFalse(errors.isEmpty(), "the planted crediting passed");
    assertTrue(errors.stream().allMatch(e -> e.startsWith("FloatVector: credited to Double")),
        String.join("\n  ", errors));
  }

  @Test
  @DisplayName("the mark is the JVM's: Tier3InvocationThreshold scaled by TieredOldPercentage")
  void markIsTheJvms() {
    HotSpotDiagnosticMXBean bean =
        ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
    long threshold = Long.parseLong(bean.getVMOption("Tier3InvocationThreshold").getValue());
    // TieredOldPercentage is a diagnostic flag, visible only under -XX:+UnlockDiagnosticVMOptions;
    // otherwise it holds its default, 1000 in JDK 25's compiler_globals.hpp.
    long percentage = 1000;
    try {
      percentage = Long.parseLong(bean.getVMOption("TieredOldPercentage").getValue());
    } catch (IllegalArgumentException hidden) {
      // the default stands
    }
    assertEquals(VarkaWarmupReach.OLD_MARK, threshold * percentage / 100,
        "CompilationPolicy::is_old's mark moved: Tier3InvocationThreshold " + threshold
            + ", TieredOldPercentage " + percentage);
  }
}
