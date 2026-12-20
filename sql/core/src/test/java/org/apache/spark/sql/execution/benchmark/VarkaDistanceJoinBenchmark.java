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

import java.util.Locale;

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.execution.SparkPlan;

/**
 * What a distance join's repeated cosines cost (row 794 of {@code sql/varka/plans/m8/PLAN.md},
 * part 794a, {@code VARKA-794.md}): the haversine great-circle distance in kilometres,
 *
 * <pre>
 *   12742.0 * atan2(sqrt(a), sqrt(1 - a)),
 *   a = s1 * s1 + cos(lat1) * cos(lat2) * s2 * s2
 *   s1 = sin((lat2 - lat1) / 2),  s2 = sin((lon2 - lon1) / 2)
 * </pre>
 *
 * in radians, as {@code VarkaHaversineBenchmark} writes it, here as SQL over cached Arrow
 * tables. Two sections, each timing the stock Janino session and the Varka session on each of
 * two forms of one query, so that one table says what removing two of the five transcendental
 * calls from a pair is worth, to each engine:
 *
 * <ul>
 *   <li>{@code haversine over one table}: one table of four points' columns and the two cosines as
 *       two more columns, {@code c1} and {@code c2}. {@code cosines as written} computes
 *       {@code cos(lat1)} and {@code cos(lat2)} in the query; {@code cosines given} reads
 *       {@code c1} and {@code c2} instead. It is the most the rule could gain, the join aside:
 *       it reads two columns more than the other form, which a join below it would carry
 *       too.</li>
 *   <li>{@code distance cross join, S x S}: two point sets of {@code S} rows, {@code
 *       a CROSS JOIN b}, {@code S * S} pairs. {@code cosines in the pair} computes both cosines
 *       in the projection above the join, once a pair; {@code cosines projected below} computes
 *       {@code cos(lat)} in a projection on each side, once a row, and the projection above the
 *       join reads the results. It is the plan the rule of row 794 would write, built by
 *       hand.</li>
 * </ul>
 *
 * <p><b>Before timing</b>, each section's two forms must answer alike on the stock session
 * (the sum of the distances and the row count, equal to the last bit: stock Spark's {@code cos}
 * is one function of one value wherever it runs), and a count of the cosines in the plans checks
 * that the join section's forms differ as named: the pair form's plan holds a {@code cos} only
 * above its join node and the projected form's only below it. On the Varka session the two
 * answers are compared too, and a difference is a note, not a failure, since the first measure is
 * of speed.
 * A section whose plan holds a Varka node is named {@code varka (SIMD)}, and the first
 * section's is held to run as a kernel; a join section's projection above the join reads rows,
 * not Arrow batches, so whether the Varka session fuses it at all, for each form, is a fact the
 * file states in a note, not one the run requires. A dry run skips the answers and the kernel
 * run, which each pass over every row, and checks the plans only.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; \
 *     -f class=VarkaDistanceJoinBenchmark -f jdk=25 -f expected-cpu="AMD EPYC 7763"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; \
 *     -f class=VarkaDistanceJoinBenchmark -f jdk=25 -f expected-cpu="AMD EPYC 9V45"
 * </pre>
 * and on the laptop (exploration only):
 * <pre>
 *   dev/varka_bench_regen.sh sql VarkaDistanceJoinBenchmark --no-narrow
 * </pre>
 */
public class VarkaDistanceJoinBenchmark extends VarkaSqlBenchmarkBase {

  /** The rows of the first section's table: also the pairs of the join section. */
  private static final int ROWS = 1 << 22;

  /** The rows of each side of the join section: {@code SIDE * SIDE} equals {@link #ROWS}. */
  private static final int SIDE = 1 << 11;

  /** Twice the Earth's mean radius in kilometres, what constant folding makes of 2 * 6371.0. */
  private static final String TWICE_RADIUS_KM = "12742.0";

  /** A uniform value in [0, 1), a hash of the row id and a seed; no nulls. */
  private static String unit(int seed) {
    return "(hash(id, " + seed + ") + 2147483648.0D) / 4294967296.0D";
  }

  /** A latitude in radians, uniform over [-90, 90) degrees. */
  private static String latitude(int seed) {
    return "radians(" + unit(seed) + " * 180.0D - 90.0D)";
  }

  /** A longitude in radians, uniform over [-180, 180) degrees. */
  private static String longitude(int seed) {
    return "radians(" + unit(seed) + " * 360.0D - 180.0D)";
  }

  /**
   * The distance in kilometres between two points, with {@code cos1} and {@code cos2} the
   * expressions that give the cosines of the two latitudes, as {@code VarkaHaversineBenchmark}'s
   * tree: {@code a} is written out each time it is used, as a query would write it.
   */
  static String haversine(String lat1, String lon1, String lat2, String lon2,
      String cos1, String cos2) {
    String s1 = "sin((" + lat2 + " - " + lat1 + ") / 2.0D)";
    String s2 = "sin((" + lon2 + " - " + lon1 + ") / 2.0D)";
    String a = "(" + s1 + " * " + s1 + " + " + cos1 + " * " + cos2 + " * " + s2 + " * " + s2 + ")";
    return TWICE_RADIUS_KM + " * atan2(sqrt(" + a + "), sqrt(1.0D - " + a + "))";
  }

  /** The first section's table: four columns of points and the cosines of the two latitudes. */
  private static void cachePoints(SparkSession session) {
    session.sql("select lat1, lon1, lat2, lon2, cos(lat1) as c1, cos(lat2) as c2 from "
        + "(select " + latitude(1) + " as lat1, " + longitude(2) + " as lon1, "
        + latitude(3) + " as lat2, " + longitude(4) + " as lon2 from range(0, " + ROWS + "))")
        .createOrReplaceTempView("varka_points");
    VarkaArrowSessions.cache(session, "varka_points");
  }

  /** A point set of the join section: {@code view} holds {@code SIDE} points, from {@code seed}. */
  private static void cacheSide(SparkSession session, String view, int seed) {
    session.sql("select " + latitude(seed) + " as lat, " + longitude(seed + 1)
        + " as lon from range(0, " + SIDE + ")").createOrReplaceTempView(view);
    VarkaArrowSessions.cache(session, view);
  }

  private static String asWritten() {
    return "SELECT " + haversine("lat1", "lon1", "lat2", "lon2", "cos(lat1)", "cos(lat2)")
        + " AS km FROM varka_points";
  }

  private static String cosinesGiven() {
    return "SELECT " + haversine("lat1", "lon1", "lat2", "lon2", "c1", "c2")
        + " AS km FROM varka_points";
  }

  private static String plainJoin() {
    return "SELECT " + haversine("a.lat", "a.lon", "b.lat", "b.lon", "cos(a.lat)", "cos(b.lat)")
        + " AS km FROM varka_side_a a CROSS JOIN varka_side_b b";
  }

  private static String projectedJoin() {
    return "SELECT " + haversine("a.lat", "a.lon", "b.lat", "b.lon", "a.c", "b.c")
        + " AS km FROM (SELECT lat, lon, cos(lat) AS c FROM varka_side_a) a CROSS JOIN "
        + "(SELECT lat, lon, cos(lat) AS c FROM varka_side_b) b";
  }

  private static long run(SparkSession session, String query) {
    return session.sql(query).queryExecution().toRdd().count();
  }

  /** The sum of the distances and the row count of {@code query}, one string to compare. */
  private static String digest(SparkSession session, String query) {
    var row = session.sql("SELECT sum(km), min(km), max(km), count(*), count_if(isnan(km)) "
        + "FROM (" + query + ")").collectAsList().get(0);
    return "sum " + Double.doubleToLongBits(row.getDouble(0)) + ", min "
        + Double.doubleToLongBits(row.getDouble(1)) + ", max "
        + Double.doubleToLongBits(row.getDouble(2)) + ", rows " + row.getLong(3) + ", NaN "
        + row.getLong(4);
  }

  private static boolean fused(SparkSession varka, String title, String query, boolean join) {
    return join ? fusedAboveJoin(executedPlan(varka, query), title)
        : holdsVarkaNode(varka.sql(query).queryExecution().executedPlan());
  }

  private static String executedPlan(SparkSession session, String query) {
    SparkPlan plan = session.sql(query).queryExecution().executedPlan();
    return plan.treeString();
  }

  /**
   * How many of the plan's lines hold a cosine above and below its join node: the tree prints
   * parents first, so the lines before the join's are its ancestors'. Fails when the plan has
   * no join node.
   */
  private static int[] cosinesAroundJoin(String tree, String title) {
    String[] lines = tree.split("\n");
    int join = -1;
    for (int i = 0; i < lines.length && join < 0; i++) {
      if (lines[i].contains("Join") || lines[i].contains("CartesianProduct")) {
        join = i;
      }
    }
    require(join >= 0, "section '" + title + "': no join node in the plan:\n" + tree);
    int above = 0;
    int below = 0;
    for (int i = 0; i < lines.length; i++) {
      if (lines[i].toLowerCase(Locale.ROOT).contains("cos(")) {
        if (i < join) {
          above++;
        } else {
          below++;
        }
      }
    }
    return new int[] {above, below};
  }

  /**
   * Whether a Varka node sits above the join node of {@code tree}, a plan's text: the node that
   * computes the distance, as against the small projections of the sides, which may fuse alone.
   */
  private static boolean fusedAboveJoin(String tree, String title) {
    String[] lines = tree.split("\n");
    for (String line : lines) {
      if (line.contains("Join") || line.contains("CartesianProduct")) {
        return false;
      }
      if (line.contains("Varka")) {
        return true;
      }
    }
    throw requirementFailed("section '" + title + "': no join node in the plan:\n" + tree);
  }

  /**
   * Both forms of a section on both sessions: the answers checked, then the four cases timed
   * in one table. {@code join} says the section is a join's, whose fusion is read above the join.
   */
  private void runSection(SparkSession baseline, SparkSession varka, String title,
      String formA, String queryA, String formB, String queryB, int rows, boolean join) {
    // The answers cost a pass over every row of each form on each session: a dry run skips them.
    if (!dryRun()) {
      String stockA = digest(baseline, queryA);
      String stockB = digest(baseline, queryB);
      require(stockA.equals(stockB), "section '" + title + "': on stock Spark the form '"
          + formA + "' answers " + stockA + " and '" + formB + "' " + stockB);
      String varkaA = digest(varka, queryA);
      String varkaB = digest(varka, queryB);
      note(title + ": on the Varka session, '" + formA + "' and '" + formB + "' answer "
          + (varkaA.equals(varkaB) ? "alike" : "differently (" + varkaA + " against " + varkaB
          + ")") + "; against stock Spark, '" + formA + "' "
          + (varkaA.equals(stockA) ? "agrees" : "differs") + " and '" + formB + "' "
          + (varkaB.equals(stockA) ? "agrees" : "differs"));
    }
    // A join section reads whether the node above the join fused, since the sides' own small
    // projections may fuse beside it; the first section's one projection is the whole query.
    boolean fusedA = fused(varka, title, queryA, join);
    boolean fusedB = fused(varka, title, queryB, join);
    note(title + ": the Varka session fuses "
        + (join ? "the projection above the join" : "the query") + " for '" + formA + "': "
        + fusedA + ", for '" + formB + "': " + fusedB
        + (fusedA == fusedB ? "" : "; the two arms run different engines and do not compare"));
    if (!join) {
      require(fusedA && fusedB, "section '" + title + "' must fuse on every host");
      if (!dryRun()) {
        requireKernel(varka, title + ", " + formA, queryA);
        requireKernel(varka, title + ", " + formB, queryB);
      }
    }
    section(title, () -> {
      VarkaBenchmark benchmark = benchmark(title + " over " + rows + " Arrow-cached rows", rows)
          .timed().build();
      benchmark.addCase("baseline (Janino), " + formA, i -> run(baseline, queryA));
      benchmark.addCase("varka (" + (fusedA ? "SIMD" : "not fused") + "), " + formA,
          i -> run(varka, queryA));
      benchmark.addCase("baseline (Janino), " + formB, i -> run(baseline, queryB));
      benchmark.addCase("varka (" + (fusedB ? "SIMD" : "not fused") + "), " + formB,
          i -> run(varka, queryB));
      runCases(benchmark);
    });
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    SparkSession baseline = VarkaArrowSessions.createSession(
        "VarkaDistanceJoin-baseline", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        "VarkaDistanceJoin-varka", true, false, "local[1]");
    clearSessions();
    require(baseline != varka, "the two sessions must be distinct or there is no baseline");
    try {
      for (SparkSession session : new SparkSession[] {baseline, varka}) {
        cachePoints(session);
        cacheSide(session, "varka_side_a", 5);
        cacheSide(session, "varka_side_b", 7);
      }
      // The join's two plans must differ as the section says, or it times one query twice. Read
      // on the stock session, whose nodes print their expressions; the Varka session plans the
      // same optimized tree.
      int[] plain = cosinesAroundJoin(executedPlan(baseline, plainJoin()), "plain join");
      require(plain[0] > 0 && plain[1] == 0,
          "the plain join must compute its cosines above the join only: " + plain[0]
          + " lines above, " + plain[1] + " below");
      int[] projected = cosinesAroundJoin(
          executedPlan(baseline, projectedJoin()), "cosines projected below");
      require(projected[0] == 0 && projected[1] > 0,
          "the projected join must compute its cosines below the join only: " + projected[0]
          + " lines above, " + projected[1] + " below");
      runSection(baseline, varka, "haversine over one table",
          "cosines as written", asWritten(), "cosines given", cosinesGiven(), ROWS, false);
      runSection(baseline, varka, "distance cross join, " + SIDE + " x " + SIDE,
          "cosines in the pair", plainJoin(), "cosines projected below", projectedJoin(),
          SIDE * SIDE, true);
    } finally {
      baseline.stop();
      varka.stop();
    }
  }
}
