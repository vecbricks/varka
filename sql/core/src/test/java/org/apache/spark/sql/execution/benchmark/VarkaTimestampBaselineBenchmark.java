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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.spark.sql.execution.VarkaSessionEmit;

/**
 * The baseline for the expressions over a {@code TIMESTAMP} that read no time zone, before
 * Varka has a lane for the type (VARKA-655): Spark's row path over an Arrow-cached table,
 * so that the rows that fuse them report what they change against a committed file.
 *
 * <p>The sections titled {@code ts < ts2} and {@code ntz < ntz2} are filters: the title names the
 * condition alone, and the query is {@code SELECT ts ... WHERE ts < ts2}. Their time is the
 * comparison and the copy of the kept rows of both columns, most of it the copy
 * ({@code VARKA-870.md} 2). Every other section is a projection.
 *
 * <p>The comparison of two timestamps as a filter, the greater of the two and the choice
 * between them run under each zone of {@link VarkaTimestampBaselineBase#ZONES} over a year
 * of instants in no order, and under the zone with changes over a year in time order too.
 * No form here reads the zone, so the zones and the order are controls: they must not
 * move a ratio. The conversions with the epoch and the two hashes run under the zone
 * with changes over a year in no order, the cell the milestone's speed bar reads. Five
 * forms have a {@code TIMESTAMP_NTZ} twin over the same instants read in UTC; the twins
 * fuse today, and their {@code varka on} arm times a kernel.
 *
 * <p>Every form fuses where the session's host gains by it. A form is listed with
 * the class a session plans it at in {@link #sections}; the run and
 * {@code VarkaTimestampBaselineQueriesSuite} fail when a section's plan has another class. A
 * row that fuses a form sets the form's class there: a filter over the long lane takes
 * {@code filter}, which is {@code Fusion.NONE} in a session that refuses a filter's condition
 * in a kernel driven at 64 bits ({@code declinesLongConditions}, VARKA-503), the 128-bit
 * companion's host by default; a projection is never refused and takes {@code Fusion.WHOLE}.
 * Of the conversions with the epoch, such a session leaves a guarded count and, below emit
 * level 3, a division to the row path, and an unknown level a {@code DOUBLE} count.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaTimestampBaselineBenchmark -f jdk=25 \
 *     -f expected-cpu="AMD EPYC 7763"
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaTimestampBaselineBenchmark extends VarkaTimestampBaselineBase {

  /** The table's view name. */
  static final String VIEW = "varka_ts";

  /**
   * A section: its title, its query, and how much of it the Varka session fuses today, the
   * {@link VarkaSqlBenchmarkBase.Fusion} class the run checks its plan against before timing.
   */
  record Section(String title, String query, Fusion fusion) {}

  /**
   * The conversions with the epoch, each over the column of its unit, with their classes.
   *
   * @param declinesGuard whether the session leaves a check on a 64-bit lane to the row path, as
   *        it does at two such lanes
   * @param declinesDivision whether it leaves a division by a long constant there, as it does at
   *        two such lanes without AVX512DQ
   * @param toLong whether its emit level converts a double to a long
   */
  private static Map<String, Fusion> epoch(boolean declinesGuard, boolean declinesDivision,
      boolean toLong) {
    Fusion guarded = declinesGuard ? Fusion.NONE : Fusion.WHOLE;
    Fusion divided = declinesDivision ? Fusion.NONE : Fusion.WHOLE;
    var out = new LinkedHashMap<String, Fusion>();
    out.put("unix_seconds(ts@)", divided);
    out.put("unix_millis(ts@)", divided);
    out.put("unix_micros(ts@)", Fusion.WHOLE);
    out.put("timestamp_seconds(sec@)", guarded);
    out.put("timestamp_millis(ms@)", guarded);
    out.put("timestamp_micros(us@)", Fusion.WHOLE);
    out.put("timestamp_seconds(dbl@)", toLong ? guarded : Fusion.NONE);
    return out;
  }

  /**
   * Every section by its zone, in the order they run, with the classes a session plans
   * them at when it does or does not refuse a filter's condition in a kernel driven at 64
   * bits, which a comparison's condition over the long lane is, and the conversions of
   * {@code epoch} at theirs.
   */
  static Map<String, List<Section>> sections(boolean declinesLongConditions,
      Map<String, Fusion> epoch) {
    // A fused filter over the long lane: the row path's in a session that refuses it.
    Fusion filter = declinesLongConditions ? Fusion.NONE : Fusion.WHOLE;
    // How much of each TIMESTAMP form fuses.
    Fusion comparison = filter;
    Fusion pick = Fusion.WHOLE;
    Fusion choice = Fusion.WHOLE;
    Fusion hashes = Fusion.WHOLE;
    String ltz = "TIMESTAMP";
    String twin = "TIMESTAMP_NTZ twin";
    var out = new LinkedHashMap<String, List<Section>>();
    for (String zone : ZONES) {
      boolean changes = zone.equals(DST);
      var list = new ArrayList<Section>();
      for (boolean nulls : new boolean[] {false, true}) {
        for (Data data : changes ? List.of(Data.YEAR, Data.YEAR_ORDERED) : List.of(Data.YEAR)) {
          var cell = new Cell(zone, data);
          add(list, ltz, true, cell, nulls, "ts@", "ts@ < ts2@", comparison);
          add(list, ltz, true, cell, nulls, "greatest(ts@, ts2@)", "", pick);
          add(list, ltz, true, cell, nulls,
              "CASE WHEN ts@ < ts2@ THEN ts@ ELSE ts2@ END", "", choice);
        }
        if (changes) {
          epoch.forEach((form, fusion) -> add(list, ltz, true, G7, nulls, form, "", fusion));
          add(list, ltz, true, G7, nulls, "hash(ts@)", "", hashes);
          add(list, ltz, true, G7, nulls, "xxhash64(ts@)", "", hashes);
          add(list, twin, false, G7, nulls, "ntz@", "ntz@ < ntz2@", filter);
          add(list, twin, false, G7, nulls, "greatest(ntz@, ntz2@)", "", Fusion.WHOLE);
          add(list, twin, false, G7, nulls,
              "CASE WHEN ntz@ < ntz2@ THEN ntz@ ELSE ntz2@ END", "", Fusion.WHOLE);
          add(list, twin, false, G7, nulls, "hash(ntz@)", "", Fusion.WHOLE);
          add(list, twin, false, G7, nulls, "xxhash64(ntz@)", "", Fusion.WHOLE);
        }
      }
      out.put(zone, list);
    }
    return out;
  }

  private static void add(List<Section> out, String type, boolean zoned, Cell cell,
      boolean nulls, String select, String where, Fusion fusion) {
    Timed t = new Form(type, zoned, select, where, List.of(cell), fusion, BatchCheck.KERNEL)
        .at(VIEW, cell, nulls);
    out.add(new Section(t.title(), t.query(), t.fusion()));
  }

  @Override
  String view() {
    return VIEW;
  }

  @Override
  List<Data> dataSets() {
    return List.of(Data.YEAR, Data.YEAR_ORDERED);
  }

  @Override
  List<Column> columns() {
    return List.of(new Column("ts", Kind.TS, 0), new Column("ts2", Kind.TS, 1),
        new Column("ntz", Kind.NTZ, 0), new Column("ntz2", Kind.NTZ, 1),
        new Column("us", Kind.MICROS, 0), new Column("ms", Kind.MILLIS, 0),
        new Column("sec", Kind.SECONDS, 0), new Column("dbl", Kind.DOUBLE_SECONDS, 0));
  }

  /** The classes at the level of a host without AVX512DQ, as {@link #epoch} has them. */
  @Override
  List<Timed> timed(boolean declinesLongConditions) {
    return timed(declinesLongConditions,
        epoch(declinesLongConditions, declinesLongConditions, !declinesLongConditions));
  }

  @Override
  List<Timed> timed(VarkaSessionEmit emit) {
    return timed(emit.declineTwoLaneConditions(), epoch(emit.declineTwoLaneConditions(),
        VarkaTimestampNtzArithmeticBaselineBenchmark.declinesBucket(emit),
        VarkaFloatingCastBaselineBenchmark.fusesToBigint(emit)));
  }

  private static List<Timed> timed(boolean declinesLongConditions, Map<String, Fusion> epoch) {
    var out = new ArrayList<Timed>();
    sections(declinesLongConditions, epoch).forEach((zone, list) -> {
      for (Section s : list) {
        out.add(new Timed(zone, s.title(), s.query(), s.fusion(), BatchCheck.KERNEL));
      }
    });
    return out;
  }
}
