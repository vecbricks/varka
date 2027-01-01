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
import java.util.Map;

import org.apache.spark.sql.execution.VarkaSessionEmit;
import org.apache.spark.sql.internal.SQLConf;

/**
 * The baseline for the functions over a {@code TIMESTAMP} that are about a zone or a calendar
 * unit, before Varka fuses them (VARKA-655): Spark's row path over an Arrow-cached table, so
 * that the rows that fuse a function report what they change against a committed file.
 *
 * <p>The truncation to a day, whose answer is a local midnight turned back into an instant, is
 * the lead form: it runs under UTC, under {@code +01:00} and under
 * {@code America/Los_Angeles}, the last over a week, a year in time order, a year in no order
 * and ten years in no order ({@link VarkaTimestampBaselineBase#LEAD}). Every other form runs
 * under {@code America/Los_Angeles} over a year in no order alone, the cell the milestone's
 * speed bar reads. No form here has a fused {@code TIMESTAMP_NTZ} twin; the column
 * {@code ntz} is the operand of {@code convert_timezone} and of the queries suite's control.
 *
 * <p>A {@code TIMESTAMP} form that does not fuse is listed {@code Fusion.NONE} in {@link
 * #forms()}; the run and the class's queries suite fail when a section's plan has another
 * class. A row that fuses a form sets the form's class in its line of {@link #forms()} and,
 * for a lead form, what its kernel does with the batches of the ten years. They span more
 * changes of offset than any form of steps covers, so only the form that reads the zone's
 * tables serves them ({@link #overTenYears}).
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaTimestampZoneFunctionsBaselineBenchmark \
 *     -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaTimestampZoneFunctionsBaselineBenchmark extends VarkaTimestampBaselineBase {

  /** The table's view name. */
  static final String VIEW = "varka_ts_zone";

  /**
   * Every form, with how much of it the Varka session fuses and, for a lead form, the
   * batch check of its ten-year cell. A row that fuses a form sets both in its line.
   */
  static List<Form> forms() {
    return List.of(
        Form.lead("date_trunc('DAY', ts@)", Fusion.WHOLE, overTenYears()),
        Form.one("date_trunc('HOUR', ts@)", Fusion.WHOLE),
        Form.one("date_trunc('MONTH', ts@)", Fusion.WHOLE),
        Form.one("from_utc_timestamp(ts@, 'Europe/Amsterdam')", Fusion.WHOLE),
        Form.one("to_utc_timestamp(ts@, 'Europe/Amsterdam')", Fusion.WHOLE),
        Form.one("convert_timezone('Europe/Amsterdam', ntz@)", Fusion.WHOLE),
        Form.one("months_between(ts@, ts2@)", Fusion.WHOLE),
        Form.one("make_timestamp(d#, t#)", Fusion.WHOLE),
        Form.one("make_timestamp(y#, mo, dd, hh, mi, s)", Fusion.WHOLE),
        Form.one("try_make_timestamp(y#, mo, dd, hh, mi, s)", Fusion.WHOLE));
  }

  @Override
  String view() {
    return VIEW;
  }

  @Override
  List<Data> dataSets() {
    return List.of(Data.values());
  }

  @Override
  List<Column> columns() {
    return List.of(new Column("ts", Kind.TS, 0), new Column("ts2", Kind.TS, 1),
        new Column("ntz", Kind.NTZ, 0));
  }

  @Override
  List<Free> free() {
    return List.of(
        new Free("y", "cast(2024 - pmod(id, 2) as int)"),
        new Free("mo", "cast(1 + pmod(xxhash64(id, 21), 12) as int)"),
        new Free("dd", "cast(1 + pmod(xxhash64(id, 22), 28) as int)"),
        new Free("hh", "cast(pmod(xxhash64(id, 23), 24) as int)"),
        new Free("mi", "cast(pmod(xxhash64(id, 24), 60) as int)"),
        new Free("s", "cast(pmod(xxhash64(id, 25), 60000000) * 0.000001 as decimal(16, 6))"),
        new Free("d", "date_add(DATE'2024-01-01', cast(pmod(xxhash64(id, 26), 366) as int))"),
        new Free("t", "time_from_micros(pmod(xxhash64(id, 27), 86400000000L))"));
  }

  @Override
  Map<String, String> settings() {
    return Map.of(SQLConf.TIME_TYPE_ENABLED().key(), "true");
  }

  @Override
  List<Timed> timed(boolean declinesLongConditions) {
    List<Timed> all = refusing(grid(VIEW, forms()), declinesLongConditions);
    // The cut to a day is the row path's in a zone of one offset too (VARKA-689).
    return declinesLongConditions
        ? refusing(all, t -> t.title().startsWith("TIMESTAMP date_trunc('DAY', ")) : all;
  }

  /**
   * {@code months_between} is past the chain cap of a tree of three lanes but where a long vector
   * has 256 bits ({@code VARKA-670.md} 9).
   */
  @Override
  List<Timed> timed(VarkaSessionEmit emit) {
    List<Timed> all = super.timed(emit);
    return emit.longBits() == 256 ? all
        : refusing(all, t -> t.title().startsWith("TIMESTAMP months_between("));
  }
}
