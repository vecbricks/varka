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
 * The baseline for the fields of the nanosecond timestamps (VARKA-655): Spark's row path
 * over an Arrow-cached table, so that the rows that fuse a field over the microsecond
 * word, and the seconds with their nanoseconds, report what they change against a
 * committed file.
 *
 * <p>The hour of a {@code TIMESTAMP_LTZ(9)} is the lead form: it runs under UTC, under a
 * fixed offset and under the zone with changes, the last over a week, a year in time
 * order, a year in no order and ten years in no order
 * ({@link VarkaTimestampBaselineBase#LEAD}). Every other form runs under the zone with
 * changes over a year in no order. Three forms run over a {@code TIMESTAMP_NTZ(9)}, and
 * three have a microsecond {@code TIMESTAMP_NTZ} twin. Both sessions
 * set {@code spark.sql.timestampNanosTypes.enabled}, the internal flag the types are
 * behind.
 *
 * <p>Only {@code extract(SECOND FROM ...)} reads the nanoseconds. Spark evaluates every
 * other form over a nanosecond type through a cast that it inserts, so the section times
 * that cast and then the field of the type it gives: a cast to the microsecond timestamp
 * for the hour, the minute and {@code second}, and a cast to a date for the year, the
 * quarter, the month, the four day fields, the week, {@code last_day} and
 * {@code next_day}.
 *
 * <p>A nanosecond form that does not fuse is listed {@code Fusion.NONE} in {@link
 * #forms()}; the run and the class's queries suite fail when a section's plan has another
 * class. A row that fuses a form sets the form's class in its line of {@link #forms()}
 * and, for a lead form, what its kernel does with the batches of the ten years, which only
 * the form that reads the zone's tables serves ({@link #overTenYears}).
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaTimestampNanosFieldsBaselineBenchmark \
 *     -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaTimestampNanosFieldsBaselineBenchmark extends VarkaTimestampBaselineBase {

  /** The table's view name. */
  static final String VIEW = "varka_ts_nanos_fields";

  /**
   * The titles of the forms that a session of two long lanes without AVX512DQ leaves to the row
   * path (VARKA-699).
   */
  private static final List<String> TWO_LANE_REFUSED = List.of(
      "TIMESTAMP_LTZ(9) extract(SECOND FROM ts), ", "TIMESTAMP_NTZ(9) extract(SECOND FROM nt), ");

  /** The forms that {@link #declinesMinute} leaves to the row path, by title. */
  private static final List<String> MINUTES = List.of(
      "TIMESTAMP_LTZ(9) extract(MINUTE FROM ts), ", "TIMESTAMP_LTZ(9) second(ts), ",
      "TIMESTAMP_NTZ twin second(ntz), ");

  /**
   * Every form, with how much of it the Varka session fuses and, for a lead form, the
   * batch check of its ten-year cell. A row that fuses a form sets both in its line.
   */
  static List<Form> forms() {
    return List.of(
        Form.nanosLead("extract(HOUR FROM ts@)", Fusion.WHOLE, overTenYears()),
        Form.nanos("extract(MINUTE FROM ts@)", "", Fusion.WHOLE),
        Form.nanos("extract(SECOND FROM ts@)", "", Fusion.WHOLE),
        Form.nanos("second(ts@)", "", Fusion.WHOLE),
        Form.nanos("year(ts@)", "", Fusion.WHOLE),
        Form.nanos("quarter(ts@)", "", Fusion.WHOLE),
        Form.nanos("month(ts@)", "", Fusion.WHOLE),
        Form.nanos("day(ts@)", "", Fusion.WHOLE),
        Form.nanos("dayofyear(ts@)", "", Fusion.WHOLE),
        Form.nanos("dayofweek(ts@)", "", Fusion.WHOLE),
        Form.nanos("weekday(ts@)", "", Fusion.WHOLE),
        Form.nanos("weekofyear(ts@)", "", Fusion.WHOLE),
        Form.nanos("last_day(ts@)", "", Fusion.WHOLE),
        Form.nanos("next_day(ts@, 'MONDAY')", "", Fusion.WHOLE),
        Form.nanosNtz("extract(HOUR FROM nt@)", "", Fusion.WHOLE),
        Form.nanosNtz("extract(SECOND FROM nt@)", "", Fusion.WHOLE),
        Form.nanosNtz("year(nt@)", "", Fusion.WHOLE),
        Form.twin("extract(HOUR FROM ntz@)", Fusion.WHOLE),
        Form.twin("second(ntz@)", Fusion.WHOLE),
        Form.twin("year(ntz@)", Fusion.WHOLE));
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
    return List.of(new Column("ts", Kind.LTZ9, 0), new Column("nt", Kind.NTZ9, 0),
        new Column("ntz", Kind.NTZ, 0));
  }

  @Override
  Map<String, String> settings() {
    return Map.of(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
  }

  @Override
  List<Timed> timed(boolean declinesLongConditions) {
    return refusing(grid(VIEW, forms()), declinesLongConditions);
  }

  @Override
  List<Timed> timed(VarkaSessionEmit emit) {
    List<Timed> all = super.timed(emit);
    if (!VarkaTimestampNtzArithmeticBaselineBenchmark.declinesBucket(emit)) {
      return all;
    }
    boolean everyMinute = declinesMinute(emit);
    return refusing(all, t -> TWO_LANE_REFUSED.stream().anyMatch(t.title()::startsWith)
        || everyMinute && MINUTES.stream().anyMatch(t.title()::startsWith));
  }
}
