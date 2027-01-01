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
import java.util.Locale;
import java.util.regex.Pattern;

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.execution.VarkaSessionEmit;

/**
 * The baseline for the math functions before Varka fuses them (VARKA-345): Spark's row path over
 * an Arrow-cached table of {@code DOUBLE} columns, one section per function and null density, so
 * that the rows that fuse the functions report what they change against a committed file.
 *
 * <p>The functions are {@code sin(x)}, {@code tan(x)}, {@code cbrt(x)}, {@code exp(x)},
 * {@code log(p)}, {@code log10(p)}, {@code pow(p, y)}, {@code atan2(y, x)}, {@code sinh(x)},
 * {@code hypot(x, y)}, {@code sec(x)} and the composition {@code exp(x) * 2 + 1} (VARKA-345.md
 * 4), then the nineteen of rows 356 to 358 ({@code VARKA-356.md} 4): {@code cos}, {@code asin},
 * {@code acos}, {@code atan}, {@code csc}, {@code cot}, {@code cosh}, {@code tanh},
 * {@code asinh}, {@code acosh}, {@code atanh}, {@code expm1}, {@code ln}, {@code log1p},
 * {@code log2}, {@code log(2.0, p)}, {@code log(c, p)}, {@code ln(q)} over a column with one row
 * in ten non-positive, and {@code pow(p, 3.0)}; each with no nulls and with one row in ten null.
 * They span the two kinds of function Spark calls
 * (VARKA-345.md 0, item 3): {@code exp}, {@code log}, {@code log10}, {@code pow}, {@code atan2},
 * {@code sinh} and {@code hypot} are fdlibm on every host, and {@code sin}, {@code tan},
 * {@code cbrt} and {@code sec} (which is {@code 1 / Math.cos}) are the host's own stub on x86.
 * The composition times the arithmetic around a call, where a kernel that calls the function per
 * lane can still gain. {@code log(p)} with one argument is Spark's {@code Logarithm} over the
 * base e, which calls {@code StrictMath.log}. None of these functions compiles differently under
 * ANSI, so every section runs in the session's default mode.
 *
 * <p>The plan names {@code log(x)}, {@code log10(x)} and {@code pow(x, y)}; they read {@code p}
 * here, a positive column, since both logarithms answer null at {@code x <= 0} and {@code pow} of
 * a negative base and a fractional exponent is NaN, and neither would time the function's
 * ordinary path.
 *
 * <p>Each section has two arms, named so the labels survive the row landing:
 * {@code spark row path (varka off)}, a session without the Varka rule, and {@code varka on}, a
 * session with it. A section whose class is {@code NONE} plans no Varka node, so both its arms are
 * the row path and should tie.
 *
 * <p>A baseline is only one while nothing fuses: before any section is timed, the run checks
 * each section's plan on the Varka session against the section's {@link Fusion} class, the
 * record of how much of it a row has fused, and fails when the plan's class differs
 * ({@link VarkaSqlBenchmarkBase#requireBaseline(SparkSession, String, String, Fusion)}); the
 * results file notes the class of each section that fuses. The {@code sin}, {@code tan} and
 * {@code sec} sections are {@code WHOLE}, the trigonometric functions fusing (VARKA-356), and so
 * are {@code cbrt}, {@code exp}, {@code expm1}, every logarithm, both {@code pow} sections and
 * {@code exp(x) * 2 + 1} (VARKA-358); every other section is {@code NONE}, its function
 * declining (VARKA-345.md 0, item 12). A row that fuses a section sets its new class, so that
 * its fusion cannot turn a baseline section into a fused one unnoticed. Most sections now
 * plan {@code WHOLE} (see {@code FORMS}); {@code hypot} (VARKA-751) is {@code WHOLE} where the
 * session's 64-bit masks do not fall back and {@code NONE} where they do (128-bit hosts), and
 * both classes assume JDK 25 and the default emit options, which the check pins.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaMathBaselineBenchmark -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 * The run that measures a row which changes a section's class against the committed files lifts
 * the check with {@link VarkaSqlBenchmarkBase#FUSE_CHECK_PROPERTY}, still noting every section
 * that fuses:
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaMathBaselineBenchmark -f jdk=25 \
 *     -f extra-java-options=-Dvarka.baseline.fuseCheck=false
 *   gh workflow run benchmark.yml -f class=VarkaMathBaselineBenchmark -f jdk=25 \
 *     -f extra-java-options="-XX:MaxVectorSize=16 -Dvarka.baseline.fuseCheck=false"
 * </pre>
 */
public class VarkaMathBaselineBenchmark extends VarkaSqlBenchmarkBase {

  static final int NUM_ROWS = 2_000_000;

  /** The table's view name. */
  static final String VIEW = "varka_math";

  /**
   * A section: its title, its query, and how much of it the Varka session fuses today, the
   * {@link VarkaSqlBenchmarkBase.Fusion} class the run checks its plan against before timing. The
   * rest is what the queries suite checks its answer against: whether it reads the columns with
   * one row in ten null, and how many such columns it reads, since each is null at its own rows;
   * and in how many rows in ten the function itself answers null whatever the nulls, which is one
   * for {@code ln(q)} and none elsewhere.
   */
  record Section(String title, String query, Fusion fusion, boolean nullInputs, int columns,
      int domainNullTenths) {}

  /**
   * The table: {@code x}, {@code y} and {@code p} as doubles with no null, and {@code x_n},
   * {@code y_n} and {@code p_n} the same values with one row in ten null, at a different row in
   * each column. Each column is a hash of the row's id, so any few thousand rows reach both ends of
   * its range, as the queries suite checks, and no value is NaN, infinite or huge: item 0.9 of
   * VARKA-345.md measured a lane at {@code 1e300} or NaN as a slow path of a library call, which
   * a baseline of ordinary values must not time.
   *
   * <ul>
   *   <li>{@code x} is {@code hash(id, 1) / 2^31 * 10}, in {@code [-10, 10)}: both signs, so
   *       {@code sin}, {@code tan}, {@code sec} and {@code cbrt} see both sides of zero, and
   *       mostly past {@code pi / 4}, so the trigonometric functions reduce their argument;
   *       {@code exp(x)} stays inside {@code [4.5e-5, 2.3e4]} and {@code sinh(x)} inside
   *       {@code +-1.2e4}, far from overflow.</li>
   *   <li>{@code y} is {@code hash(id, 2) / 2^31 * 10}, in {@code [-10, 10)} and independent of
   *       {@code x}, so {@code atan2(y, x)} sees all four quadrants and {@code hypot(x, y)} both
   *       signs of each operand.</li>
   *   <li>{@code p} is {@code 10^(hash(id, 3) / 2^31 * 6)}, in {@code [1e-6, 1e6)}, positive and
   *       spread evenly over twelve decades, so {@code log} and {@code log10} answer both signs
   *       and {@code pow(p, y)} stays inside {@code [1e-60, 1e60]}, finite and normal.</li>
   *   <li>{@code u} is {@code (hash(id, 4) + 0.5) / 2^31}, in {@code (-1, 1)} and off both
   *       endpoints, the domain of {@code asin}, {@code acos} and {@code atanh}.</li>
   *   <li>{@code c} is {@code 2 + (hash(id, 5) + 0.5) / 2^31}, in {@code (1, 3)}, where
   *       {@code acosh} takes both its {@code log1p} and its {@code log} branch, and a positive
   *       base other than 1 for {@code log(c, p)}.</li>
   *   <li>{@code q} is {@code p} negated where {@code id % 10 = 3}: one row in ten non-positive, so
   *       {@code ln(q)} times the log family's domain null on a tenth of the rows.</li>
   * </ul>
   *
   * <p>The null columns are null at {@code id % 10} equal to 1, 4, 7, 2, 5 and 8 for {@code x_n},
   * {@code y_n}, {@code p_n}, {@code u_n}, {@code c_n} and {@code q_n}, so no two share a row.
   */
  static String tableSql(int rows) {
    return """
        select x, y, p, u, c, q,
               case when id %% 10 = 1 then null else x end as x_n,
               case when id %% 10 = 4 then null else y end as y_n,
               case when id %% 10 = 7 then null else p end as p_n,
               case when id %% 10 = 2 then null else u end as u_n,
               case when id %% 10 = 5 then null else c end as c_n,
               case when id %% 10 = 8 then null else q end as q_n
        from (select id, x, y, p, u, c,
                     case when id %% 10 = 3 then -p else p end as q
              from (select id,
                           hash(id, 1) / 2147483648.0d * 10.0d as x,
                           hash(id, 2) / 2147483648.0d * 10.0d as y,
                           power(10.0d, hash(id, 3) / 2147483648.0d * 6.0d) as p,
                           (hash(id, 4) + 0.5d) / 2147483648.0d as u,
                           2.0d + (hash(id, 5) + 0.5d) / 2147483648.0d as c
                    from range(0, %d)))""".formatted(rows);
  }

  /**
   * A column placeholder of a {@link Form}'s expression: {@code X}, {@code Y}, {@code P},
   * {@code U}, {@code C} or {@code Q} as a whole token, so a function name such as {@code EXP} or
   * {@code PI} keeps its letters.
   */
  private static final Pattern PLACEHOLDER = Pattern.compile("\\b([XYPUCQ])\\b");

  /**
   * A function: its title, its expression, with the placeholders {@code X}, {@code Y} and
   * {@code P} standing for the columns of one null density, its {@link Fusion} class, the same
   * at both densities, the rows in ten its function nulls by its domain, and its class where the
   * session's host runs every 64-bit mask as the Vector API's Java fallback
   * ({@code twoLaneFusion}, VARKA-636): a function with no per-lane call to keep declines there,
   * and so do {@code asinh}, {@code acosh} and the logarithms.
   */
  private record Form(String title, String expr, Fusion fusion, int domainNullTenths,
      Fusion twoLaneFusion) {
    Form(String title, String expr, Fusion fusion) {
      this(title, expr, fusion, 0, fusion);
    }

    Form(String title, String expr, Fusion fusion, int domainNullTenths) {
      this(title, expr, fusion, domainNullTenths, fusion);
    }

    /** The expression over the columns whose names end in {@code suffix}. */
    String over(String suffix) {
      return PLACEHOLDER.matcher(expr)
          .replaceAll(m -> m.group(1).toLowerCase(Locale.ROOT) + suffix);
    }

    /** How many distinct columns the expression reads. */
    int columns() {
      return (int) PLACEHOLDER.matcher(expr).results().map(m -> m.group(1)).distinct().count();
    }
  }

  /**
   * Every function, in the order the plans list them: VARKA-345.md 4's twelve, then
   * {@code VARKA-356.md} 4's nineteen.
   */
  private static final List<Form> FORMS = List.of(
      new Form("DOUBLE sin(x)", "sin(X)", Fusion.WHOLE),
      new Form("DOUBLE tan(x)", "tan(X)", Fusion.WHOLE),
      new Form("DOUBLE cbrt(x)", "cbrt(X)", Fusion.WHOLE),
      new Form("DOUBLE exp(x)", "exp(X)", Fusion.WHOLE),
      new Form("DOUBLE log(p)", "log(P)", Fusion.WHOLE, 0, Fusion.NONE),
      new Form("DOUBLE log10(p)", "log10(P)", Fusion.WHOLE, 0, Fusion.NONE),
      new Form("DOUBLE pow(p, y)", "pow(P, Y)", Fusion.WHOLE),
      new Form("DOUBLE atan2(y, x)", "atan2(Y, X)", Fusion.WHOLE),
      new Form("DOUBLE sinh(x)", "sinh(X)", Fusion.WHOLE),
      // hypot fuses only as its port, which has no per-lane call to fall back to, so it declines
      // where the host's 64-bit masks fall back (VARKA-751, VARKA-636).
      new Form("DOUBLE hypot(x, y)", "hypot(X, Y)", Fusion.WHOLE, 0, Fusion.NONE),
      new Form("DOUBLE sec(x)", "sec(X)", Fusion.WHOLE),
      // WHOLE: exp fuses (VARKA-358), and the DOUBLE `*` and `+` around it with it.
      new Form("DOUBLE exp(x) * 2 + 1", "exp(X) * 2 + 1", Fusion.WHOLE),
      new Form("DOUBLE cos(x)", "cos(X)", Fusion.WHOLE),
      new Form("DOUBLE asin(u)", "asin(U)", Fusion.WHOLE),
      new Form("DOUBLE acos(u)", "acos(U)", Fusion.WHOLE),
      new Form("DOUBLE atan(x)", "atan(X)", Fusion.WHOLE),
      new Form("DOUBLE csc(x)", "csc(X)", Fusion.WHOLE),
      new Form("DOUBLE cot(x)", "cot(X)", Fusion.WHOLE),
      new Form("DOUBLE cosh(x)", "cosh(X)", Fusion.WHOLE),
      new Form("DOUBLE tanh(x)", "tanh(X)", Fusion.WHOLE),
      // Their branches are blends of masks, which ran slower there than the row path (VARKA-689).
      new Form("DOUBLE asinh(x)", "asinh(X)", Fusion.WHOLE, 0, Fusion.NONE),
      new Form("DOUBLE acosh(c)", "acosh(C)", Fusion.WHOLE, 0, Fusion.NONE),
      new Form("DOUBLE atanh(u)", "atanh(U)", Fusion.WHOLE),
      new Form("DOUBLE expm1(x)", "expm1(X)", Fusion.WHOLE),
      new Form("DOUBLE ln(p)", "ln(P)", Fusion.WHOLE, 0, Fusion.NONE),
      new Form("DOUBLE log1p(p)", "log1p(P)", Fusion.WHOLE, 0, Fusion.NONE),
      new Form("DOUBLE log2(p)", "log2(P)", Fusion.WHOLE, 0, Fusion.NONE),
      new Form("DOUBLE log(2.0, p)", "log(2.0D, P)", Fusion.WHOLE, 0, Fusion.NONE),
      new Form("DOUBLE log(c, p)", "log(C, P)", Fusion.WHOLE, 0, Fusion.NONE),
      new Form("DOUBLE ln(q), one row in ten non-positive", "ln(Q)", Fusion.WHOLE, 1,
          Fusion.NONE),
      new Form("DOUBLE pow(p, 3.0)", "pow(P, 3.0D)", Fusion.WHOLE));

  /**
   * Every section, in the order they run: each null density, then each function. With
   * {@code twoLaneMasksFallBack} true, the session's two-lane refusal is on and a function that
   * declines there ({@code hypot}, {@code asinh}, {@code acosh}, a logarithm) is listed with its
   * {@code twoLaneFusion}; otherwise every section is listed with its {@code fusion}. Only
   * the classes differ, not the queries.
   */
  static List<Section> sections(boolean twoLaneMasksFallBack) {
    List<Section> out = new ArrayList<>();
    for (boolean nullInputs : new boolean[] {false, true}) {
      String nulls = nullInputs ? "_n" : "";
      String density = ", " + (nullInputs ? "one row in ten null" : "no nulls");
      for (Form f : FORMS) {
        out.add(new Section(f.title() + density, "SELECT " + f.over(nulls) + " AS a FROM " + VIEW,
            twoLaneMasksFallBack ? f.twoLaneFusion() : f.fusion(), nullInputs, f.columns(),
            f.domainNullTenths()));
      }
    }
    return out;
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    SparkSession baseline = VarkaArrowSessions.createSession(
        "varka-math-baseline-off", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        "varka-math-baseline-on", true, false, "local[1]");
    clearSessions();
    try {
      for (SparkSession session : List.of(baseline, varka)) {
        session.sql(tableSql(NUM_ROWS)).createOrReplaceTempView(VIEW);
        VarkaArrowSessions.cache(session, VIEW);
      }
      // The classes at the two-lane setting the Varka session resolves for this host.
      List<Section> sections = sections(
          VarkaSessionEmit.of(varka.sessionState().conf()).declineTwoLaneConditions());
      for (Section s : sections) {
        requireBaseline(varka, s.title(), s.query(), s.fusion());
      }
      for (Section s : sections) {
        section(s.title(), () -> {
          VarkaBenchmark benchmark = benchmark(
              s.title() + " over " + NUM_ROWS + " Arrow-cached rows", NUM_ROWS)
              .timed().build();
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
