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
import java.util.function.Predicate;

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneTable;
import org.apache.spark.sql.execution.VarkaSessionEmit;
import org.apache.spark.sql.internal.SQLConf;

/**
 * The base of the timestamp baselines (VARKA-655): what the classes of the families share,
 * so that a class states only its view, its columns and its forms.
 *
 * <p>A section is a form in a cell. A cell is a session time zone, one of {@link #ZONES},
 * and a data set, one of {@link Data}. The run goes zone by zone: it sets the zone on both
 * sessions, caches the class's table, runs that zone's sections and drops the cache. It
 * goes through the zones twice, first to check every section's plan against its
 * {@code Fusion} class ({@link VarkaSqlBenchmarkBase#requireBaseline}) and then to time,
 * so that no section is timed before every section is checked.
 *
 * <p>Each section has two arms, named so the labels survive a kernel landing:
 * {@code spark row path (varka off)}, a session without the Varka rule, and
 * {@code varka on}, a session with it.
 */
public abstract class VarkaTimestampBaselineBase extends VarkaSqlBenchmarkBase {

  static final int NUM_ROWS = 2_000_000;

  /** The session time zones: UTC, a fixed offset, and one with two changes a year. */
  static final String UTC = "UTC";
  static final String FIXED = "+01:00";
  static final String DST = "America/Los_Angeles";

  /** The zones, in the order their sections run. */
  static final List<String> ZONES = List.of(UTC, FIXED, DST);

  /**
   * The batch check of values that span more changes of offset than any form of steps covers, all
   * from 1900 to 2100, as the ten years' do: their batches run on the kernel that reads the zone's
   * tables, where C2 compiles one.
   */
  static BatchCheck overTenYears() {
    return VarkaZoneTable.gatherFallsBack(VarkaHostIsa.host())
        ? BatchCheck.ALL_FALL_BACK : BatchCheck.KERNEL;
  }

  /** How a title ends: over the columns with no null, or over those with one in ten. */
  static final String NO_NULLS = "no nulls";
  static final String NULLS = "one row in ten null";

  /**
   * A data set: the instants of a timestamp column. Each starts at {@code startSeconds}
   * since the epoch and spans {@code spanSeconds}. In time order, row {@code id} of
   * {@code rows} holds second {@code id * spanSeconds / rows} of the span; in no order, a
   * hash of the row id picks the second, so every batch spans the whole data set. A second
   * hash gives each value its microseconds of the second.
   */
  enum Data {
    /** 1 to 8 June 2024, with no change of offset in any of the three zones. */
    WEEK("w", "a week", 1_717_200_000L, 604_800L, false),
    /** 365 days from 1 January 2024, rising row by row. */
    YEAR_ORDERED("yo", "a year in time order", 1_704_067_200L, 31_536_000L, true),
    /** The same 365 days in no order: the data set of the milestone's speed bar. */
    YEAR("y", "a year in no order", 1_704_067_200L, 31_536_000L, false),
    /** 1 January 2020 to 1 January 2030, 3653 days, in no order. */
    TEN_YEARS("d", "ten years in no order", 1_577_836_800L, 315_619_200L, false);

    final String suffix;
    final String label;
    final long startSeconds;
    final long spanSeconds;
    final boolean ordered;

    Data(String suffix, String label, long startSeconds, long spanSeconds, boolean ordered) {
      this.suffix = suffix;
      this.label = label;
      this.startSeconds = startSeconds;
      this.spanSeconds = spanSeconds;
      this.ordered = ordered;
    }

    /**
     * SQL of a long: the microseconds since the epoch of row {@code id} of {@code rows}, in
     * the column whose hashes take {@code tag} and {@code tag + 100}. Two columns in time
     * order hold the same second in a row and differ in their microseconds.
     */
    String microsSql(int tag, int rows) {
      String second = ordered
          ? "(id * " + spanSeconds + "L) div " + rows + "L"
          : "pmod(xxhash64(id, " + tag + "), " + spanSeconds + "L)";
      return "((" + startSeconds + "L + " + second + ") * 1000000L + pmod(xxhash64(id, "
          + (tag + 100) + "), 1000000L))";
    }
  }

  /**
   * What a column holds, as SQL over the microseconds {@code %s}. None reads a zone but
   * {@code NTZ9}, the local time of an instant in the session zone the table is cached under.
   * The three nanosecond kinds add 0 to 999 nanoseconds by a third hash of the row id, which
   * takes no tag, so two such columns of a row hold the same nanoseconds within a microsecond.
   */
  enum Kind {
    TS("timestamp_micros(%s)"),
    NTZ("timestampadd(MICROSECOND, %s, TIMESTAMP_NTZ '1970-01-01 00:00:00')"),
    DATE("date_from_unix_date(cast(%s div 86400000000L as int))"),
    /** The time of day in UTC. */
    TIME("time_from_micros(pmod(%s, 86400000000L))"),
    MICROS("%s"),
    MILLIS("%s div 1000L"),
    SECONDS("%s div 1000000L"),
    DOUBLE_SECONDS("cast(%s as double) / 1000000.0D"),
    NANOS("(%s * 1000L + pmod(xxhash64(id, 200), 1000L))"),
    LTZ9("timestamp_nanos(%s * 1000L + pmod(xxhash64(id, 200), 1000L))"),
    NTZ9("cast(timestamp_nanos(%s * 1000L + pmod(xxhash64(id, 200), 1000L))"
        + " as timestamp_ntz(9))");

    final String sql;

    Kind(String sql) {
      this.sql = sql;
    }

    String of(String micros) {
      return sql.replace("%s", micros);
    }
  }

  /** A column built once a data set, named {@code name_<the data set's suffix>}. */
  record Column(String name, Kind kind, int tag) {}

  /** A column that belongs to no data set, such as an interval or a quantity. */
  record Free(String name, String sql) {}

  /** A zone and a data set. */
  record Cell(String zone, Data data) {}

  /** The cell the milestone's speed bar reads. */
  static final Cell G7 = new Cell(DST, Data.YEAR);

  /**
   * The cells of a lead form. A fixed zone folds to a sum, which no order of the data can
   * change, so the week, the year in time order and the ten years run under {@link #DST}
   * alone.
   */
  static final List<Cell> LEAD = List.of(new Cell(UTC, Data.YEAR),
      new Cell(FIXED, Data.YEAR), new Cell(DST, Data.WEEK),
      new Cell(DST, Data.YEAR_ORDERED), G7, new Cell(DST, Data.TEN_YEARS));

  /** A section as the run and the queries suite read it. */
  record Timed(String zone, String title, String query, Fusion fusion, BatchCheck check) {}

  /**
   * A form: one expression of a class in every cell it is timed in. {@code select} and
   * {@code where} are SQL over column names with two marks: {@code @} after the name of a
   * column of the data set, {@code #} after the name of a {@link Free} column that the
   * sections with nulls read in its null variant. A form with a {@code where} is a filter
   * that selects {@code select}; any other is a projection of {@code select} as
   * {@code v}. {@code zoned} is false for a form that reads no zone by its type: it runs
   * once, under {@link #DST}, and its title names no zone. {@code last} is the batch check of
   * the form's last cell, where a kernel may decline every batch: a lead form's ten years under
   * {@link #DST}, or the one cell of another form. Every other cell is {@code KERNEL}.
   */
  record Form(String type, boolean zoned, String select, String where, List<Cell> cells,
      Fusion fusion, BatchCheck last) {

    /** A {@code TIMESTAMP} form in the six cells of {@link #LEAD}. */
    static Form lead(String select, Fusion fusion, BatchCheck tenYears) {
      return new Form("TIMESTAMP", true, select, "", LEAD, fusion, tenYears);
    }

    /** A {@code TIMESTAMP} form in {@link #G7} alone. */
    static Form one(String select, Fusion fusion) {
      return new Form("TIMESTAMP", true, select, "", List.of(G7), fusion, BatchCheck.KERNEL);
    }

    /**
     * A {@code TIMESTAMP} form in {@link #G7} alone that fuses, and whose values span more changes
     * of offset there than any form of steps covers.
     */
    static Form wide(String select) {
      return new Form("TIMESTAMP", true, select, "", List.of(G7), Fusion.WHOLE, overTenYears());
    }

    /**
     * A {@code TIMESTAMP} form in {@link #G7} alone that fuses, and whose kernel declines every
     * batch there: the values go past 2100, where the zone's tables end.
     */
    static Form past(String select) {
      return new Form("TIMESTAMP", true, select, "", List.of(G7), Fusion.WHOLE,
          BatchCheck.ALL_FALL_BACK);
    }

    /** A form's {@code TIMESTAMP_NTZ} twin, over a year in no order. */
    static Form twin(String select, Fusion fusion) {
      return new Form("TIMESTAMP_NTZ twin", false, select, "", List.of(G7), fusion,
          BatchCheck.KERNEL);
    }

    /** A {@code TIMESTAMP_LTZ(9)} form in the six cells of {@link #LEAD}. */
    static Form nanosLead(String select, Fusion fusion, BatchCheck tenYears) {
      return new Form("TIMESTAMP_LTZ(9)", true, select, "", LEAD, fusion, tenYears);
    }

    /**
     * A {@code TIMESTAMP_LTZ(9)} form in {@link #G7} alone; a filter where {@code where}
     * is not empty.
     */
    static Form nanos(String select, String where, Fusion fusion) {
      return new Form("TIMESTAMP_LTZ(9)", true, select, where, List.of(G7), fusion,
          BatchCheck.KERNEL);
    }

    /** {@link #wide} over a {@code TIMESTAMP_LTZ(9)}. */
    static Form nanosWide(String select) {
      return new Form("TIMESTAMP_LTZ(9)", true, select, "", List.of(G7), Fusion.WHOLE,
          overTenYears());
    }

    /**
     * A {@code TIMESTAMP_NTZ(9)} form, which reads no zone, over a year in no order; a filter
     * where {@code where} is not empty.
     */
    static Form nanosNtz(String select, String where, Fusion fusion) {
      return new Form("TIMESTAMP_NTZ(9)", false, select, where, List.of(G7), fusion,
          BatchCheck.KERNEL);
    }

    Timed at(String view, Cell cell, boolean nulls) {
      String shown = where.isEmpty() ? select : where;
      String title = type + " " + VarkaTimestampBaselineBase.shown(shown) + ", "
          + (zoned ? cell.zone() + ", " : "") + cell.data().label + ", "
          + (nulls ? NULLS : NO_NULLS);
      String query = "SELECT " + expand(select, cell.data(), nulls)
          + (where.isEmpty() ? " AS v" : "") + " FROM " + view
          + (where.isEmpty() ? "" : " WHERE " + expand(where, cell.data(), nulls));
      return new Timed(cell.zone(), title, query, fusion,
          cell.equals(cells.getLast()) ? last : BatchCheck.KERNEL);
    }
  }

  /** {@code template} without its marks, as a title has it. */
  private static String shown(String template) {
    return template.replace("@", "").replace("#", "");
  }

  /** {@code template} with its marks replaced by the suffixes of {@code data}'s columns. */
  static String expand(String template, Data data, boolean nulls) {
    String n = nulls ? "n" : "";
    return template.replace("@", "_" + data.suffix + n).replace("#", n);
  }

  /** Every section of {@code forms}: each zone, then each null density, then each form. */
  static List<Timed> grid(String view, List<Form> forms) {
    var out = new ArrayList<Timed>();
    for (String zone : ZONES) {
      for (boolean nulls : new boolean[] {false, true}) {
        for (Form form : forms) {
          for (Cell cell : form.cells()) {
            if (cell.zone().equals(zone)) {
              out.add(form.at(view, cell, nulls));
            }
          }
        }
      }
    }
    return out;
  }

  /**
   * The forms, as {@code forms()} writes them, that a session refusing two-lane conditions leaves
   * to the row path under {@link #DST}. All but one resolve a local time by the gap's end or by a
   * kept offset, which gains nothing at two long lanes (VARKA-690); {@code make_timestamp} guards
   * its date there, as {@code make_timestamp_ntz} does (VARKA-710). {@code months_between} rounds
   * its answer besides, by a mask that such a host has no instruction for (VARKA-670).
   */
  static final List<String> TWO_LANE_REFUSED_DST =
      List.of("CAST(d@ AS TIMESTAMP)", "ts@ + INTERVAL '1' DAY", "ts@ + dt#",
          "ts@ + INTERVAL '1' MONTH", "timestampadd(DAY, q#, ts@)", "timestampadd(DAY, k#, ts@)",
          "timestampadd(MONTH, q#, ts@)", "timestampadd(MONTH, k#, ts@)",
          "date_trunc('DAY', ts@)", "date_trunc('HOUR', ts@)", "date_trunc('MONTH', ts@)",
          "make_timestamp(d#, t#)", "months_between(ts@, ts2@)",
          "time_bucket(INTERVAL '1' DAY, ts@)",
          "time_bucket(INTERVAL '1' MONTH, ts@)");

  /**
   * {@code all} as a session runs it that refuses two-lane conditions where {@code declines}: it
   * leaves some forms to the row path, and has no kernel that reads a table for ten years.
   */
  static List<Timed> refusing(List<Timed> all, boolean declines) {
    if (!declines) {
      return all;
    }
    var noTable = new ArrayList<Timed>();
    for (Timed t : all) {
      boolean tenYears = t.zone().equals(DST) && t.fusion() == Fusion.WHOLE
          && t.title().contains(", " + Data.TEN_YEARS.label + ", ");
      noTable.add(tenYears
          ? new Timed(t.zone(), t.title(), t.query(), t.fusion(), BatchCheck.ALL_FALL_BACK) : t);
    }
    return refusing(noTable, t -> t.zone().equals(DST) && TWO_LANE_REFUSED_DST.stream()
        .anyMatch(f -> t.title().startsWith("TIMESTAMP " + shown(f) + ", ")
            || t.title().startsWith("TIMESTAMP_LTZ(9) " + shown(f) + ", ")));
  }

  /** {@code all} as a session plans it that leaves the sections {@code refused} to the row path. */
  static List<Timed> refusing(List<Timed> all, Predicate<Timed> refused) {
    var out = new ArrayList<Timed>();
    for (Timed t : all) {
      out.add(refused.test(t)
          ? new Timed(t.zone(), t.title(), t.query(), Fusion.NONE, BatchCheck.KERNEL) : t);
    }
    return out;
  }

  /**
   * Whether a session of {@code emit} leaves {@code minute} and {@code second} to the row path in
   * every zone: one that leaves {@code time_bucket} to it and whose minute is divisions, by a long
   * division that keeps its mask, as at one long lane.
   */
  static boolean declinesMinute(VarkaSessionEmit emit) {
    return VarkaTimestampNtzArithmeticBaselineBenchmark.declinesBucket(emit)
        && !emit.apply(VarkaEmitOptions.DEFAULTS).clockTurns()
        && !emit.apply(VarkaEmitOptions.DEFAULTS).halfFirstAtTwoLanes();
  }

  /**
   * The table: {@code id}; then each of {@code columns} once a data set; then {@code free};
   * then each of those columns again under its name plus {@code n}, with one row in ten
   * null. Column {@code i} of the list is null where {@code id % 10} is {@code 2 * i + 1}
   * modulo ten, so neighbours in the list are null on different rows.
   */
  static String tableSql(int rows, List<Data> dataSets, List<Column> columns,
      List<Free> free) {
    var inner = new ArrayList<String>();
    var names = new ArrayList<String>();
    for (Data data : dataSets) {
      for (Column c : columns) {
        String name = c.name() + "_" + data.suffix;
        inner.add(c.kind().of(data.microsSql(c.tag(), rows)) + " as " + name);
        names.add(name);
      }
    }
    for (Free f : free) {
      inner.add(f.sql() + " as " + f.name());
      names.add(f.name());
    }
    var outer = new ArrayList<String>();
    outer.add("id");
    outer.addAll(names);
    for (int i = 0; i < names.size(); i++) {
      outer.add("case when id % 10 = " + (2 * i + 1) % 10 + " then null else "
          + names.get(i) + " end as " + names.get(i) + "n");
    }
    return "select " + String.join(", ", outer) + " from (select id, "
        + String.join(", ", inner) + " from range(0, " + rows + "))";
  }

  /** The view's name. */
  abstract String view();

  /** The data sets the view holds. */
  abstract List<Data> dataSets();

  /** The view's columns of each data set. */
  abstract List<Column> columns();

  /** The view's columns of no data set. */
  List<Free> free() {
    return List.of();
  }

  /** Settings both sessions need before the view parses, such as a type's flag. */
  Map<String, String> settings() {
    return Map.of();
  }

  /**
   * Every section, in the order they run, with the classes a session plans them at when it
   * does or does not refuse a filter's condition in a kernel driven at 64 bits.
   */
  abstract List<Timed> timed(boolean declinesLongConditions);

  /**
   * Every section, with the classes a session of {@code emit} plans them at. A class overrides
   * it where a section's class depends on more than the refusal, such as the level.
   */
  List<Timed> timed(VarkaSessionEmit emit) {
    return timed(emit.declineTwoLaneConditions());
  }

  /** The view's query at {@code rows} rows. */
  final String table(int rows) {
    return tableSql(rows, dataSets(), columns(), free());
  }

  @Override
  public final void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    String name = view().replace('_', '-');
    SparkSession baseline = VarkaArrowSessions.createSession(
        name + "-baseline-off", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        name + "-baseline-on", true, false, "local[1]");
    clearSessions();
    try {
      List<SparkSession> sessions = List.of(baseline, varka);
      for (SparkSession session : sessions) {
        settings().forEach((key, value) -> session.conf().set(key, value));
      }
      // The emit settings as the Varka session resolves them.
      List<Timed> all = timed(VarkaSessionEmit.of(varka.sessionState().conf()));
      for (String zone : ZONES) {
        underZone(zone, sessions, () -> {
          for (Timed t : all) {
            if (t.zone().equals(zone)) {
              requireBaseline(varka, t.title(), t.query(), t.fusion(), t.check());
            }
          }
        });
      }
      for (String zone : ZONES) {
        underZone(zone, sessions, () -> {
          for (Timed t : all) {
            if (t.zone().equals(zone)) {
              time(baseline, varka, t);
            }
          }
        });
      }
    } finally {
      baseline.stop();
      varka.stop();
    }
  }

  /** Runs {@code body} with {@code zone} set and the table cached on every session. */
  private void underZone(String zone, List<SparkSession> sessions, Runnable body) {
    for (SparkSession session : sessions) {
      session.conf().set(SQLConf.SESSION_LOCAL_TIMEZONE().key(), zone);
      session.sql(table(NUM_ROWS)).createOrReplaceTempView(view());
      VarkaArrowSessions.cache(session, view());
    }
    try {
      body.run();
    } finally {
      for (SparkSession session : sessions) {
        session.catalog().uncacheTable(view());
      }
    }
  }

  private void time(SparkSession baseline, SparkSession varka, Timed t) {
    section(t.title(), () -> {
      VarkaBenchmark benchmark = benchmark(
          t.title() + " over " + NUM_ROWS + " Arrow-cached rows", NUM_ROWS).timed().build();
      benchmark.addCase("spark row path (varka off)", i -> noop(baseline.sql(t.query())));
      benchmark.addCase("varka on", i -> noop(varka.sql(t.query())));
      runCases(benchmark);
    });
  }
}
