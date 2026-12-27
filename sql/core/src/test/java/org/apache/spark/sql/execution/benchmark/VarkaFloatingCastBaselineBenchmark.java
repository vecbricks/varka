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
import java.util.Map;

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.execution.VarkaColumnarToRowExec$;
import org.apache.spark.sql.execution.VarkaSessionEmit;
import org.apache.spark.sql.internal.SQLConf;

/**
 * The baseline for the floating casts before Varka fuses them (VARKA-343): Spark's row path over
 * an Arrow-cached table of {@code BIGINT}, {@code INT} and {@code DOUBLE} columns, one section per
 * cast and null density, so that the row reports what it changes against a committed file.
 * {@link VarkaFloatingBaselineBenchmark} already times {@code DOUBLE} to {@code BIGINT} under the
 * session's mode and {@code FLOAT} to {@code DOUBLE}; this class times the pairs it does not.
 *
 * <p>The casts are {@code CAST(l AS FLOAT)} and {@code CAST(l AS DOUBLE)} from a {@code BIGINT},
 * {@code CAST(i AS DOUBLE)} from an {@code INT}, {@code CAST(w AS INT)} under LEGACY, which
 * saturates the values past the int range and answers 0 for NaN, and {@code CAST(x AS INT)} under
 * ANSI, which would raise on them, {@code try_cast(w AS BIGINT)}, {@code CAST(x AS FLOAT)},
 * {@code coalesce(CAST(x AS BOOLEAN), false)} as a filter's condition, and
 * {@code time_from_seconds(s)} with the {@code TIME} type enabled, each with no nulls and with one
 * row in ten null. The casts other than {@code CAST(... AS INT)} have one answer in every mode,
 * and run in the session's default one.
 *
 * <p>Each section has two arms, named so the labels survive the row landing:
 * {@code spark row path (varka off)}, a session without the Varka rule, and {@code varka on}, a
 * session with it. A section listed as {@code NONE} plans no Varka node, so both its arms are the
 * row path and should tie.
 *
 * <p>A baseline is only one while nothing fuses: before any section is timed, the run checks
 * each section's plan on the Varka session against the section's {@link Fusion} class, the
 * record of how much of it a row has fused, and fails when the plan's class differs
 * ({@link VarkaSqlBenchmarkBase#requireBaseline(SparkSession, String, String, Fusion)}); the
 * results file notes each section that fuses. {@code INT} to {@code DOUBLE} and {@code DOUBLE}
 * to {@code FLOAT} are {@code WHOLE}, since part 343a3 fuses them, and so is the boolean filter,
 * whose {@code coalesce} meets its {@code false} on the cast's lane since part 343a3b
 * ({@code VARKA-343.md} 2.2.1), but where the session refuses a filter's condition in a 64-bit
 * kernel (VARKA-503), as the 128-bit companion's host does by default. The {@code BIGINT} casts
 * are {@code WHOLE} where the session's emit level fuses them and {@code NONE} where it does not
 * ({@link #fusesLongCasts}): a named level fuses them, as the 256-bit runners and the laptop
 * resolve, and the unnamed one declines them, as the 128-bit runners resolve. So is
 * {@code time_from_seconds(s)} (part 343b3), whose last step is a {@code DOUBLE} to {@code BIGINT}
 * conversion: {@code WHOLE} where {@link #fusesToBigint} holds and the session does not decline
 * two-lane checks, which its guard is (VARKA-796). The ANSI casts to INT and BIGINT
 * of a {@code DOUBLE} is {@code NONE} where the session declines two-lane checks, as the same
 * refusal says ({@code declinesLongConditions}): its range guard is double-lane masks, which C2
 * does not lower at two 64-bit lanes, and it read 0.97 and 0.66 times the row path there
 * (VARKA-798). Every other section is {@code NONE}. The filter's condition is the cast under
 * {@code coalesce} rather than the bare cast: from a bare {@code WHERE CAST(x AS BOOLEAN)} the
 * optimizer infers {@code x IS NOT NULL}, since the cast is null-intolerant, and that conjunct
 * alone fuses into a {@code VarkaFilterColumnarToRow} under Spark's {@code Filter}, which would
 * put a Varka node in the plan while the cast declines, so the check could not see the row start
 * fusing the cast itself. {@code coalesce} is not null-intolerant, so nothing is inferred, and
 * it keeps the same rows, a null cast being false.
 * A row that fuses more of a section sets its new class, so that its fusion cannot turn a
 * baseline section into a fused one unnoticed.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaFloatingCastBaselineBenchmark -f jdk=25 \
 *     -f expected-cpu="AMD EPYC 7763"
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 * The run that measures a row which fuses unlisted sections against the committed files lifts
 * the check with {@link VarkaSqlBenchmarkBase#FUSE_CHECK_PROPERTY}, still noting every section
 * that fuses:
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaFloatingCastBaselineBenchmark -f jdk=25 \
 *     -f expected-cpu="AMD EPYC 7763" -f extra-java-options=-Dvarka.baseline.fuseCheck=false
 *   gh workflow run benchmark.yml -f class=VarkaFloatingCastBaselineBenchmark -f jdk=25 \
 *     -f expected-cpu="AMD EPYC 7763" \
 *     -f extra-java-options="-XX:MaxVectorSize=16 -Dvarka.baseline.fuseCheck=false"
 * </pre>
 */
public class VarkaFloatingCastBaselineBenchmark extends VarkaSqlBenchmarkBase {

  static final int NUM_ROWS = 2_000_000;

  /** The table's view name. */
  static final String VIEW = "varka_floating_cast";

  /**
   * A section: its title, its query, the SQL settings it runs under on both sessions, empty for a
   * cast whose answer does not depend on them, and how much of it the Varka session fuses today,
   * the {@link VarkaSqlBenchmarkBase.Fusion} class the run checks its plan against before it
   * times anything, and {@code check}, what the run expects of the batches of a section that
   * plans {@code WHOLE}: {@code KERNEL}, or {@code ALL_FALL_BACK} where the bounded forms'
   * guard declines every batch of the table's values past {@code 2^51}.
   */
  record Section(String title, String query, Map<String, String> conf, Fusion fusion,
      BatchCheck check) {

    /** A section whose kernel, where it fuses whole, computes its batches. */
    Section(String title, String query, Map<String, String> conf, Fusion fusion) {
      this(title, query, conf, fusion, BatchCheck.KERNEL);
    }
  }

  /**
   * The table: {@code l} a {@code BIGINT}, {@code i} an {@code INT}, and {@code x}, {@code w} and
   * {@code s} doubles, with no null, and {@code l_n} to {@code s_n} the same values with one row
   * in ten null, at a different row in each column. Each column is a hash of the row's id, so any
   * few thousand rows reach every region below, as the queries suite checks.
   *
   * <ul>
   *   <li>{@code l} is {@code xxhash64(id)} shifted right by {@code id % 64}, so its magnitudes
   *       spread evenly over every bit length of the long: about five in eight are past
   *       {@code 2^24}, where a cast to {@code FLOAT} rounds, about one in six past {@code 2^53},
   *       where one to {@code DOUBLE} does, and about one in five past {@code 2^51}, where the
   *       bounded form of row 343's AVX2 conversion, the {@code wideConversionForm=MAGIC} arm,
   *       declines the batch.</li>
   *   <li>{@code i} is {@code hash(id)}, over the whole int range; every value is exact as a
   *       double.</li>
   *   <li>{@code x} is {@code hash(id, 1) / 7.0}, within {@code +-2^31 / 7}, so no value leaves
   *       the int range and ANSI's {@code CAST(x AS INT)} never raises, and its sevenths keep
   *       more bits than a float has. It is {@code 0.0} at one row in eight and {@code -0.0} at
   *       another, so the boolean filter keeps three rows in four.</li>
   *   <li>{@code w} is {@code hash(id, 2) / 7.0} scaled by {@code 2^(id % 35)}, within
   *       {@code +-2^62.2}, from values with a fraction to whole values past {@code 2^53}, and
   *       about six in seven past the int range, where LEGACY's {@code CAST(w AS INT)}
   *       saturates. One row in a hundred is scaled by {@code 2^40} instead, up to about
   *       {@code 2^68}, so about one row in a hundred is past the long range: there
   *       {@code try_cast(w AS BIGINT)} answers null, and Spark's TRY path raises and catches an
   *       exception per row, so a share as large as the earlier one in ten made the section time
   *       mostly exceptions. One row in a thousand each is NaN, {@code +Infinity} and
   *       {@code -Infinity}, which LEGACY's cast answers 0, {@code Integer.MAX_VALUE} and
   *       {@code Integer.MIN_VALUE} for, and {@code try_cast} null. None of these rows is among
   *       {@code w_n}'s nulls.</li>
   *   <li>{@code s} is {@code pmod(hash(id, 3), 86400000) / 1000.0}, seconds of the day from
   *       {@code 0} to {@code 86399.999}: {@code time_from_seconds} raises outside
   *       {@code [0, 86400)} in every mode.</li>
   * </ul>
   */
  static String tableSql(int rows) {
    return tableSql("range(0, " + rows + ")");
  }

  /**
   * {@link #tableSql(int)} over the ids of {@code ids}, a relation with a {@code BIGINT} column
   * {@code id}.
   */
  static String tableSql(String ids) {
    return """
        select l, i, x, w, s,
               case when id %% 10 = 1 then null else l end as l_n,
               case when id %% 10 = 3 then null else i end as i_n,
               case when id %% 10 = 5 then null else x end as x_n,
               case when id %% 10 = 7 then null else w end as w_n,
               case when id %% 10 = 9 then null else s end as s_n
        from (select id,
                     shiftright(xxhash64(id), cast(id %% 64 as int)) as l,
                     hash(id) as i,
                     case when id %% 8 = 0 then 0.0d
                          when id %% 8 = 4 then -0.0d
                          else hash(id, 1) / 7.0d end as x,
                     case when id %% 1000 = 11 then double('NaN')
                          when id %% 1000 = 333 then double('Infinity')
                          when id %% 1000 = 555 then double('-Infinity')
                          else hash(id, 2) / 7.0d
                               * power(2.0d, if(id %% 100 = 41, 40, id %% 35)) end as w,
                     pmod(hash(id, 3), 86400000) / 1000.0d as s
              from %s)""".formatted(ids);
  }

  /**
   * Whether a session with these emit settings fuses a {@code BIGINT} cast to {@code FLOAT} and
   * to {@code DOUBLE}. The answer depends on the emit level the session resolves from its host
   * ({@code spark.sql.codegen.varka.emit.useAVX}), so it is asked of the kernel plan itself: the
   * conversion of a {@code BIGINT} column alone to each floating lane, planned under the options
   * the session's exec nodes emit with. A level or a host a later change teaches to fuse the
   * casts is then read here too, with no list of levels in this class to keep in step.
   */
  static boolean fusesLongCasts(VarkaSessionEmit emit) {
    VarkaEmitOptions options = VarkaColumnarToRowExec$.MODULE$.emitOptions(emit);
    for (LaneType target : LaneType.values()) {
      if (!target.isFloating()) {
        continue;
      }
      List<VarkaVectorIR> roots = List.of(new ConvertLane(new ColumnRef(0, LaneType.LONG), target));
      if (VarkaKernelPlan.of(roots, options).refusal().isPresent()) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether a session with these emit settings fuses a {@code DOUBLE} cast to {@code BIGINT},
   * {@code D2L}, which the kernel plan admits at every named level, by its AVX2 form below 3;
   * asked of the plan as {@link #fusesLongCasts} asks it.
   */
  static boolean fusesToBigint(VarkaSessionEmit emit) {
    VarkaEmitOptions options = VarkaColumnarToRowExec$.MODULE$.emitOptions(emit);
    List<VarkaVectorIR> roots =
        List.of(new ConvertLane(new ColumnRef(0, LaneType.DOUBLE), LaneType.LONG));
    return VarkaKernelPlan.of(roots, options).refusal().isEmpty();
  }

  /**
   * Whether a session with these emit settings takes the bounded forms of {@code L2D} and
   * {@code D2L} ({@code wideConversionForm} resolving to {@code MAGIC}, which the default does at
   * every long lane count but two since row 343's rule 4.4, below emit level 3): their guard
   * declines a batch holding a value past {@code 2^51}, and this table's {@code l} and {@code w}
   * reach past it in every batch, so the sections that cast them plan {@code WHOLE} and time the
   * fallback (row 343, VARKA-343.md 10). At two long lanes the default is the scalar lanes
   * (VARKA-796), whole-range, so a {@code D2L} section fuses and runs its kernel.
   */
  static boolean takesBoundedForms(VarkaSessionEmit emit) {
    return VarkaMatrixRuns.boundedForms(VarkaColumnarToRowExec$.MODULE$.emitOptions(emit));
  }

  /**
   * Every section, in the order they run: each null density, then each cast. The boolean filter
   * is a condition in a kernel driven at 64 bits, which a session that refuses those
   * ({@code declinesLongConditions}, VARKA-503) leaves to the row path whole: the 128-bit
   * companion's host by default. The {@code BIGINT} casts fuse whole where the session's emit
   * level admits them ({@code fusesLongCasts}, as {@link #fusesLongCasts} answers it), and the
   * {@code DOUBLE} cast to {@code BIGINT} and {@code time_from_seconds(s)} where it admits that
   * ({@link #fusesToBigint}); the casts to {@code INT} fuse at every level (VARKA-343, part
   * 343b2). A session that declines two-lane checks ({@code declinesLongConditions}) leaves the
   * ANSI cast of a {@code DOUBLE} to {@code INT} to the row path (VARKA-798), and so the ANSI cast
   * to {@code BIGINT} and {@code time_from_seconds(s)}, whose guards are the same double-lane
   * masks (VARKA-796). Where the session
   * takes the bounded forms ({@code boundedForms}, {@link #takesBoundedForms}) the
   * {@code BIGINT} to {@code DOUBLE} cast and the {@code try_cast} to {@code BIGINT} still plan
   * {@code WHOLE}, but
   * the table's values past {@code 2^51} make every batch fall back, which their batch check
   * says (the {@code L2F} cast has no declining guard under its default form, so keeps its
   * kernel check): the data spans the whole long range on purpose, and the check is not
   * weakened. The seconds are within the day, so {@code time_from_seconds(s)} keeps its kernel
   * check under every form (part 343b3).
   */
  static List<Section> sections(boolean declinesLongConditions, boolean fusesLongCasts,
      boolean fusesToBigint, boolean boundedForms) {
    List<Section> out = new ArrayList<>();
    Map<String, String> legacy = Map.of(SQLConf.ANSI_ENABLED().key(), "false");
    Map<String, String> ansi = Map.of(SQLConf.ANSI_ENABLED().key(), "true");
    Map<String, String> time = Map.of(SQLConf.TIME_TYPE_ENABLED().key(), "true");
    Fusion longCasts = fusesLongCasts ? Fusion.WHOLE : Fusion.NONE;
    BatchCheck boundedCheck = boundedForms ? BatchCheck.ALL_FALL_BACK : BatchCheck.KERNEL;
    for (String nulls : new String[] {"", "_n"}) {
      String l = "l" + nulls;
      String i = "i" + nulls;
      String x = "x" + nulls;
      String w = "w" + nulls;
      String s = "s" + nulls;
      String density = ", " + (nulls.isEmpty() ? "no nulls" : "one row in ten null");
      String from = " AS a FROM " + VIEW;
      out.add(new Section("BIGINT CAST(l AS FLOAT)" + density,
          "SELECT CAST(" + l + " AS FLOAT)" + from, Map.of(), longCasts));
      out.add(new Section("BIGINT CAST(l AS DOUBLE)" + density,
          "SELECT CAST(" + l + " AS DOUBLE)" + from, Map.of(), longCasts, boundedCheck));
      out.add(new Section("INT CAST(i AS DOUBLE)" + density,
          "SELECT CAST(" + i + " AS DOUBLE)" + from, Map.of(), Fusion.WHOLE));
      out.add(new Section("DOUBLE CAST(w AS INT), LEGACY" + density,
          "SELECT CAST(" + w + " AS INT)" + from, legacy, Fusion.WHOLE));
      out.add(new Section("DOUBLE CAST(x AS INT), ANSI" + density,
          "SELECT CAST(" + x + " AS INT)" + from, ansi,
          declinesLongConditions ? Fusion.NONE : Fusion.WHOLE));
      out.add(new Section("DOUBLE try_cast(w AS BIGINT)" + density,
          "SELECT try_cast(" + w + " AS BIGINT)" + from, Map.of(),
          fusesToBigint ? Fusion.WHOLE : Fusion.NONE, boundedCheck));
      // The default form at two long lanes is the scalar lanes (VARKA-796), whole-range and with
      // no window: these two are the sections that time it, beside the try_cast above. LEGACY
      // casts w, whose NaN, infinities and values past the long saturate, and ANSI casts x,
      // inside the long range, since Spark's ANSI cast raises on w; its guard is the range
      // test of two double compares, whose masks 798 found slow at two lanes.
      out.add(new Section("DOUBLE CAST(w AS BIGINT), LEGACY" + density,
          "SELECT CAST(" + w + " AS BIGINT)" + from, legacy,
          fusesToBigint ? Fusion.WHOLE : Fusion.NONE, boundedCheck));
      out.add(new Section("DOUBLE CAST(x AS BIGINT), ANSI" + density,
          "SELECT CAST(" + x + " AS BIGINT)" + from, ansi,
          fusesToBigint && !declinesLongConditions ? Fusion.WHOLE : Fusion.NONE));
      out.add(new Section("DOUBLE CAST(x AS FLOAT)" + density,
          "SELECT CAST(" + x + " AS FLOAT)" + from, Map.of(), Fusion.WHOLE));
      out.add(new Section("DOUBLE filter coalesce(CAST(x AS BOOLEAN), false)" + density,
          "SELECT " + x + from + " WHERE coalesce(CAST(" + x + " AS BOOLEAN), false)", Map.of(),
          declinesLongConditions ? Fusion.NONE : Fusion.WHOLE));
      out.add(new Section("DOUBLE time_from_seconds(s)" + density,
          "SELECT time_from_seconds(" + s + ")" + from, time,
          fusesToBigint && !declinesLongConditions ? Fusion.WHOLE : Fusion.NONE));
    }
    return out;
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    SparkSession baseline = VarkaArrowSessions.createSession(
        "varka-floating-cast-baseline-off", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        "varka-floating-cast-baseline-on", true, false, "local[1]");
    clearSessions();
    try {
      for (SparkSession session : List.of(baseline, varka)) {
        session.sql(tableSql(NUM_ROWS)).createOrReplaceTempView(VIEW);
        VarkaArrowSessions.cache(session, VIEW);
      }
      // The refusal and the emit level as the Varka session resolves them from the host.
      VarkaSessionEmit emit = VarkaSessionEmit.of(varka.sessionState().conf());
      List<Section> sections = sections(emit.declineTwoLaneConditions(), fusesLongCasts(emit),
          fusesToBigint(emit), takesBoundedForms(emit));
      for (Section s : sections) {
        withConf(varka, s.conf(), () -> requireBaseline(varka, s.title(), s.query(), s.fusion(),
            s.check()));
      }
      for (Section s : sections) {
        section(s.title(), () -> withConf(baseline, s.conf(), () -> withConf(varka, s.conf(),
            () -> {
              VarkaBenchmark benchmark = benchmark(
                  s.title() + " over " + NUM_ROWS + " Arrow-cached rows", NUM_ROWS)
                  .timed().build();
              benchmark.addCase("spark row path (varka off)", i -> noop(baseline.sql(s.query())));
              benchmark.addCase("varka on", i -> noop(varka.sql(s.query())));
              runCases(benchmark);
            })));
      }
    } finally {
      baseline.stop();
      varka.stop();
    }
  }
}
