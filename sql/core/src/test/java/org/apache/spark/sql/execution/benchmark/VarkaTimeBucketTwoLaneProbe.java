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
package org.apache.spark.sql.execution.benchmark;

import java.util.List;

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;

/**
 * The probe of VARKA-790: where the time of {@code time_bucket(INTERVAL '15' MINUTE, ntz)} goes
 * at two long lanes. Each section times one query on the row path and with Varka, over the table
 * of {@link VarkaTimestampNtzArithmeticBaselineBenchmark}: the bucket, the same kernel's pieces
 * (a floor division by a day, a plain add, a width of one day that skips the second division),
 * so that a run at {@code -XX:MaxVectorSize=16} and one at the default width say which node costs
 * what; the third case is the kernel with the two-lane refusal switched off, so that the row
 * path, the shipped session and the kernel are timed side by side. It measures and asserts
 * nothing; the committed results of the baseline class score the outcome.
 *
 * <pre>
 *   build/sbt 'sql/Test/runMain \
 *     org.apache.spark.sql.execution.benchmark.VarkaTimeBucketTwoLaneProbe'
 *   (with -Dvarka.bench.only=&lt;case name part&gt; to time one section)
 * </pre>
 */
public class VarkaTimeBucketTwoLaneProbe extends VarkaSqlBenchmarkBase {

  private static final int NUM_ROWS = VarkaTimestampNtzArithmeticBaselineBenchmark.NUM_ROWS;

  /** A section's title and query. */
  private record Probe(String title, String query) {}

  private static List<Probe> probes() {
    String from = " AS v FROM varka_ntz_probe";
    return List.of(
        new Probe("time_bucket 15 minutes",
            "SELECT time_bucket(INTERVAL '15' MINUTE, ntz)" + from),
        new Probe("time_bucket 1 day", "SELECT time_bucket(INTERVAL '1' DAY, ntz)" + from),
        new Probe("time_bucket 2 days", "SELECT time_bucket(INTERVAL '2' DAY, ntz)" + from),
        new Probe("cast to date", "SELECT CAST(ntz AS DATE)" + from),
        new Probe("plus one hour", "SELECT ntz + INTERVAL '1' HOUR" + from));
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    SparkSession baseline = VarkaArrowSessions.createSession(
        "varka-bucket-probe-off", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        "varka-bucket-probe-on", true, false, "local[1]");
    clearSessions();
    SparkSession kernel = VarkaArrowSessions.createSession(
        "varka-bucket-probe-kernel", true, false, "local[1]");
    clearSessions();
    // The two-lane refusal off: the kernel runs where the default session declines it.
    kernel.conf().set("spark.sql.codegen.varka.declineTwoLaneConditions", "false");
    try {
      for (SparkSession session : List.of(baseline, varka, kernel)) {
        session.sql(VarkaTimestampNtzArithmeticBaselineBenchmark.tableSql(NUM_ROWS))
            .createOrReplaceTempView("varka_ntz_probe");
        VarkaArrowSessions.cache(session, "varka_ntz_probe");
      }
      for (Probe p : probes()) {
        section(p.title(), () -> {
          VarkaBenchmark benchmark = benchmark(
              p.title() + " over " + NUM_ROWS + " Arrow-cached rows", NUM_ROWS).timed().build();
          benchmark.addCase(p.title() + ", row path", i -> noop(baseline.sql(p.query())));
          benchmark.addCase(p.title() + ", varka", i -> noop(varka.sql(p.query())));
          benchmark.addCase(p.title() + ", varka kernel (refusal off)",
              i -> noop(kernel.sql(p.query())));
          runCases(benchmark);
        });
      }
    } finally {
      baseline.stop();
      varka.stop();
      kernel.stop();
    }
  }
}
