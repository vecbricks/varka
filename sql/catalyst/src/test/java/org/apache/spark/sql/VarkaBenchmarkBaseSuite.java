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

import java.util.HashMap;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.SparkConf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.internal.SQLConf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * That a benchmark turns off what {@code spark.testing} turns on and a configuration can turn off:
 * {@link VarkaBenchmarkBase#OFF_IN_PRODUCTION}. One check of the optimizer under test has no
 * configuration, {@code RuleExecutor}'s second run of a batch that runs once, and stays on.
 *
 * <p>In its own JVM, since a benchmark's {@code main} sets system properties while it runs.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaBenchmarkBaseSuite {

  /** A benchmark that records what a session made in it would be configured with. */
  private static final class Recording extends VarkaBenchmarkBase {
    private final HashMap<String, String> seen = new HashMap<>();

    @Override
    public void runBenchmarkSuite(String[] args) {
      var conf = new SparkConf();
      OFF_IN_PRODUCTION.forEach(key -> seen.put(key, conf.get(key, "not set")));
    }
  }

  @Test
  @DisplayName("the keys are Spark's, and each is on by default under test")
  void theKeysAreSparks() {
    // The build sets spark.testing before any class loads. A key that Spark renames, or no longer
    // turns on under test, fails here and leaves the list.
    var conf = new SQLConf();
    assertEquals(VarkaBenchmarkBase.OFF_IN_PRODUCTION, List.of(
        SQLConf.ANALYZER_SINGLE_PASS_RESOLVER_ENABLED_TENTATIVELY().key(),
        SQLConf.PLAN_CHANGE_VALIDATION().key()));
    VarkaBenchmarkBase.OFF_IN_PRODUCTION.forEach(
        key -> assertEquals("true", conf.getConfString(key), key));
  }

  @Test
  @DisplayName("a benchmark's sessions have them off, unless the caller sets one, and no later one")
  void benchmarksHaveThemOff() {
    var benchmark = new Recording();
    String first = VarkaBenchmarkBase.OFF_IN_PRODUCTION.get(0);
    String second = VarkaBenchmarkBase.OFF_IN_PRODUCTION.get(1);
    var before = new HashMap<String, String>();
    VarkaBenchmarkBase.OFF_IN_PRODUCTION.forEach(key -> before.put(key, System.getProperty(key)));
    try {
      before.keySet().forEach(System::clearProperty);
      benchmark.main(new String[0]);
      assertEquals("false", benchmark.seen.get(first));
      assertEquals("false", benchmark.seen.get(second));
      assertNull(System.getProperty(first));
      assertNull(System.getProperty(second));
      System.setProperty(second, "true");
      benchmark.main(new String[0]);
      assertEquals("false", benchmark.seen.get(first));
      assertEquals("true", benchmark.seen.get(second));
      assertNull(System.getProperty(first));
      assertEquals("true", System.getProperty(second));
    } finally {
      before.forEach((key, value) -> {
        if (value == null) {
          System.clearProperty(key);
        } else {
          System.setProperty(key, value);
        }
      });
    }
  }
}
