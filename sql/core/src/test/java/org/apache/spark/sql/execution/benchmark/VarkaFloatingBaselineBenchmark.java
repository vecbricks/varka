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

import java.util.ArrayList;
import java.util.List;

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.execution.VarkaSessionEmit;

/**
 * The baseline for {@code DOUBLE} and {@code FLOAT} before Varka has a lane for them (VARKA-377):
 * Spark's row path over an Arrow-cached table, in four sections per type and null density, so that
 * the floating lanes' rows report what they change against a committed file.
 *
 * <p>The sections are a comparison ({@code x < y} as a filter), an arithmetic chain of three nodes
 * ({@code (x + y) * z - x}), a cast to the type's widest neighbour ({@code DOUBLE} to
 * {@code BIGINT}, {@code FLOAT} to {@code DOUBLE}), a choice
 * ({@code CASE WHEN x < y THEN x ELSE y END}) and a comparison with a literal of the type
 * ({@code x < 1.5D}, {@code f < 1.5F}, as a filter), each with no nulls and with one row in ten
 * null. After them come the floating remainder and the cast to a decimal of row 346: {@code x % w},
 * {@code x % 2.5D}, {@code pmod(x, w)} and {@code CAST(x AS DECIMAL(10, 2))} over doubles and
 * {@code f % wf} over floats, at both densities. Their divisor {@code w} is never zero, so no
 * section raises under ANSI or answers a null for a zero divisor under LEGACY, and every quotient
 * {@code |x / w|} is below {@code 2^18}, far inside the {@code 2^53} window the fused remainder
 * keeps; every {@code x} is below {@code 2^13} and so inside the cast's exact region at scale 2.
 * Each has two arms, named so the labels survive the lanes landing:
 * {@code spark row path (varka off)}, a session without the Varka rule, and {@code varka on}, a
 * session with it. Today both are the
 * row path, so they should tie.
 *
 * <p>A baseline is only one while nothing fuses: before any section is timed, the run checks
 * each section's plan on the Varka session against the section's {@link Fusion} class, the
 * record of how much of it a row has fused, and fails when the plan's class differs
 * ({@link VarkaSqlBenchmarkBase#requireBaseline(SparkSession, String, String, Fusion)}). The
 * comparisons and the choice are {@code WHOLE}, since the floating lanes order their values,
 * and so is the chain, since the floating arithmetic fuses (VARKA-342); the results file notes
 * each of them as fusing. The FLOAT to DOUBLE cast is {@code WHOLE}, since the conversions to a
 * floating type fuse (VARKA-343), and the DOUBLE to BIGINT cast {@code NONE}, still the row path
 * in both arms. A session that refuses a filter's condition in a kernel driven at 64 bits
 * ({@code declinesLongConditions}, VARKA-503), the 128-bit companion's host by default, leaves the
 * four DOUBLE filter sections to the row path, so they are {@code NONE} there; the FLOAT ones, at
 * 32 bits, stay {@code WHOLE}. It leaves the remainders to the row path too, with the FLOAT one,
 * which widens (VARKA-689). A row that fuses more of a section sets its new class, so that its
 * fusion cannot turn a baseline section into a fused one unnoticed. The remainders are
 * {@code WHOLE} elsewhere; the cast to a decimal is {@code NONE}, still the row path.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaFloatingBaselineBenchmark -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 * The run that measures a row which changes a section's class against the committed files lifts
 * the check with {@link VarkaSqlBenchmarkBase#FUSE_CHECK_PROPERTY}, still noting every section
 * that fuses:
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaFloatingBaselineBenchmark -f jdk=25 \
 *     -f extra-java-options=-Dvarka.baseline.fuseCheck=false
 *   gh workflow run benchmark.yml -f class=VarkaFloatingBaselineBenchmark -f jdk=25 \
 *     -f extra-java-options="-XX:MaxVectorSize=16 -Dvarka.baseline.fuseCheck=false"
 * </pre>
 */
public class VarkaFloatingBaselineBenchmark extends VarkaSqlBenchmarkBase {

  static final int NUM_ROWS = 2_000_000;

  /**
   * A section: its title, its query, and how much of it the Varka session fuses today, the
   * {@link VarkaSqlBenchmarkBase.Fusion} class the run checks its plan against before timing.
   */
  record Section(String title, String query, Fusion fusion) {}

  /**
   * The table: {@code x}, {@code y}, {@code z} as doubles and {@code f}, {@code g}, {@code h} as
   * floats with no null, and {@code xn} to {@code hn} the same values with one row in ten null, at
   * a different row in each column. The values are spread over a few thousand either side of zero,
   * so the comparisons select about half the rows and no product or cast leaves its range. No value
   * is subnormal: the smallest non-zero magnitude is {@code 1 / 26}, so these sections do not
   * exercise denormal handling. Beside them, {@code w} is a double divisor and {@code wf} its
   * float, with {@code wn} and {@code wfn} their columns with one row in ten null:
   * {@code k / 13 - 3846.5} for an integer {@code k}, which
   * is never zero, since {@code 13 * 3846.5} is not an integer, and is at least {@code 1 / 26} in
   * magnitude. {@code y} and {@code g} are zero on some rows, so they divide nothing here.
   */
  static String tableSql(int rows) {
    return """
        select x, y, z, cast(x as float) as f, cast(y as float) as g, cast(z as float) as h,
               case when id %% 10 = 1 then null else x end as xn,
               case when id %% 10 = 4 then null else y end as yn,
               case when id %% 10 = 7 then null else z end as zn,
               case when id %% 10 = 2 then null else cast(x as float) end as fn,
               case when id %% 10 = 5 then null else cast(y as float) end as gn,
               case when id %% 10 = 8 then null else cast(z as float) end as hn,
               w, cast(w as float) as wf,
               case when id %% 10 = 3 then null else w end as wn,
               case when id %% 10 = 6 then null else cast(w as float) end as wfn
        from (select id,
                     (id %% 100003) / 7.0d - 7000.0d as x,
                     ((id * 7) %% 100019) / 11.0d - 4500.0d as y,
                     ((id * 13) %% 1009) / 3.0d as z,
                     ((id * 11) %% 100003) / 13.0d - 3846.5d as w
              from range(0, %d))""".formatted(rows);
  }

  /**
   * Every section, in the order they run: each type, then each null density, then each shape, and
   * then row 346's sections at each density. The DOUBLE filters are {@code NONE} when the session
   * refuses their condition ({@code declinesLongConditions}), and the DOUBLE cast to BIGINT is
   * {@code WHOLE} where the session's emit level admits it ({@code fusesToBigint},
   * {@code VarkaFloatingCastBaselineBenchmark.fusesToBigint}): at a named level, or at two long
   * lanes, where it takes the scalar lanes (VARKA-796). Under ANSI ({@code ansi}) that cast
   * carries a range guard of double-lane masks, which the same refusal declines, so it is
   * {@code NONE} there, as {@code VarkaFloatingCastBaselineBenchmark} lists its ANSI cast.
   */
  static List<Section> sections(boolean declinesLongConditions, boolean fusesToBigint,
      boolean ansi) {
    List<Section> out = new ArrayList<>();
    String[][] types = {{"DOUBLE", "x", "y", "z", "BIGINT", "1.5D"},
        {"FLOAT", "f", "g", "h", "DOUBLE", "1.5F"}};
    for (String[] t : types) {
      for (String nulls : new String[] {"", "n"}) {
        String x = t[1] + nulls;
        String y = t[2] + nulls;
        String z = t[3] + nulls;
        String density = nulls.isEmpty() ? "no nulls" : "one row in ten null";
        String type = t[0];
        Fusion filter =
            declinesLongConditions && "DOUBLE".equals(type) ? Fusion.NONE : Fusion.WHOLE;
        out.add(new Section(type + " comparison, " + density,
            "SELECT " + x + " FROM varka_floating WHERE " + x + " < " + y, filter));
        out.add(new Section(type + " arithmetic chain, " + density,
            "SELECT (" + x + " + " + y + ") * " + z + " - " + x + " AS a FROM varka_floating",
            Fusion.WHOLE));
        // The FLOAT to DOUBLE cast fuses (VARKA-343, part 343a3), and DOUBLE to BIGINT where the
        // level admits D2L (part 343b2) and no two-lane refusal declines its ANSI guard.
        boolean bigint = fusesToBigint && !(ansi && declinesLongConditions);
        out.add(new Section(type + " cast to " + t[4] + ", " + density,
            "SELECT CAST(" + x + " AS " + t[4] + ") AS a FROM varka_floating",
            "DOUBLE".equals(t[4]) || bigint ? Fusion.WHOLE : Fusion.NONE));
        out.add(new Section(type + " choice, " + density,
            "SELECT CASE WHEN " + x + " < " + y + " THEN " + x + " ELSE " + y
                + " END AS a FROM varka_floating", Fusion.WHOLE));
        // The compare against a constant, the form a literal-specialised lowering changes
        // (VARKA-341): against a literal that is not NaN, Spark's order needs no NaN test.
        out.add(new Section(type + " comparison with a literal, " + density,
            "SELECT " + x + " FROM varka_floating WHERE " + x + " < " + t[5], filter));
      }
    }
    // Row 346's remainder and cast to a decimal, after every section above so that the order of
    // the sections the committed results already hold is unchanged.
    for (String nulls : new String[] {"", "n"}) {
      String x = "x" + nulls;
      String w = "w" + nulls;
      String f = "f" + nulls;
      String wf = "wf" + nulls;
      String density = nulls.isEmpty() ? "no nulls" : "one row in ten null";
      String from = " AS a FROM varka_floating";
      Fusion remainder = declinesLongConditions ? Fusion.NONE : Fusion.WHOLE;
      out.add(new Section("DOUBLE x % w, " + density,
          "SELECT " + x + " % " + w + from, remainder));
      out.add(new Section("DOUBLE x % 2.5, " + density,
          "SELECT " + x + " % 2.5D" + from, remainder));
      out.add(new Section("DOUBLE pmod(x, w), " + density,
          "SELECT pmod(" + x + ", " + w + ")" + from, remainder));
      // The cast into a decimal of 18 digits or fewer fuses whole since row 346's part 346c, and
      // the decimal reader at the head of `intoDecimal` declines it at the two-lane refusal
      // (`TWO_LANE_READ_REASON`, VARKA-597), so its class follows the refusal as the DOUBLE
      // filters' does.
      out.add(new Section("DOUBLE cast to DECIMAL(10, 2), " + density,
          "SELECT CAST(" + x + " AS DECIMAL(10, 2))" + from,
          declinesLongConditions ? Fusion.NONE : Fusion.WHOLE));
      out.add(new Section("FLOAT f % wf, " + density,
          "SELECT " + f + " % " + wf + from, remainder));
    }
    return out;
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    SparkSession baseline = VarkaArrowSessions.createSession(
        "varka-floating-baseline-off", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        "varka-floating-baseline-on", true, false, "local[1]");
    clearSessions();
    try {
      for (SparkSession session : List.of(baseline, varka)) {
        session.sql(tableSql(NUM_ROWS)).createOrReplaceTempView("varka_floating");
        VarkaArrowSessions.cache(session, "varka_floating");
      }
      // The two-lane refusal as the Varka session resolves it.
      VarkaSessionEmit emit = VarkaSessionEmit.of(varka.sessionState().conf());
      List<Section> sections = sections(emit.declineTwoLaneConditions(),
          VarkaFloatingCastBaselineBenchmark.fusesToBigint(emit),
          varka.sessionState().conf().ansiEnabled());
      for (Section s : sections) {
        requireBaseline(varka, s.title(), s.query(), s.fusion());
      }
      for (Section s : sections) {
        section(s.title(), () -> {
          VarkaBenchmark benchmark = benchmark(
              s.title() + " over " + NUM_ROWS + " Arrow-cached rows", NUM_ROWS).timed().build();
          benchmark.addCase("spark row path (varka off)", i -> noop(baseline.sql(s.query())));
          benchmark.addCase("varka on", i -> noop(varka.sql(s.query())));
          runCases(benchmark);
        });
      }
    } finally {
      baseline.stop();
      varka.stop();
    }
  }
}
