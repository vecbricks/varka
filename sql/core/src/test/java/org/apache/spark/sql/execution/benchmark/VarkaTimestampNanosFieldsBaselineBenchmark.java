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
 * The baseline for the fields of the nanosecond timestamps before Varka reads the types
 * (VARKA-655): Spark's row path over an Arrow-cached table, so that the rows that fuse a
 * field over the microsecond word, and the seconds with their nanoseconds, report what
 * they change against a committed file.
 *
 * <p>The hour of a {@code TIMESTAMP_LTZ(9)} is the lead form: it runs under UTC, under a
 * fixed offset and under the zone with changes, the last over a week, a year in time
 * order, a year in no order and ten years in no order
 * ({@link VarkaTimestampBaselineBase#LEAD}). Every other form runs under the zone with
 * changes over a year in no order. Three forms run over a {@code TIMESTAMP_NTZ(9)}, and
 * three have a microsecond {@code TIMESTAMP_NTZ} twin, which fuses today. Both sessions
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
 * <p>A baseline is only one while nothing fuses. Every nanosecond form is listed
 * {@code Fusion.NONE} in {@link #forms()}; the run and the class's queries suite fail when
 * a section's plan has another class. A row that fuses a form sets the form's class in its
 * line of {@link #forms()} and, for a lead form, what its kernel does with the batches of
 * the ten years, which span more changes of offset than a kernel's form may cover.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaTimestampNanosFieldsBaselineBenchmark \
 *     -f jdk=25 -f expected-cpu="AMD EPYC 7763"
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaTimestampNanosFieldsBaselineBenchmark extends VarkaTimestampBaselineBase {

  /** The table's view name. */
  static final String VIEW = "varka_ts_nanos_fields";

  /**
   * Every form, with how much of it the Varka session fuses and, for a lead form, the
   * batch check of its ten-year cell. A row that fuses a form sets both in its line.
   */
  static List<Form> forms() {
    return List.of(
        Form.nanosLead("extract(HOUR FROM ts@)", Fusion.NONE, BatchCheck.KERNEL),
        Form.nanos("extract(MINUTE FROM ts@)", "", Fusion.NONE),
        Form.nanos("extract(SECOND FROM ts@)", "", Fusion.NONE),
        Form.nanos("second(ts@)", "", Fusion.NONE),
        Form.nanos("year(ts@)", "", Fusion.NONE),
        Form.nanos("quarter(ts@)", "", Fusion.NONE),
        Form.nanos("month(ts@)", "", Fusion.NONE),
        Form.nanos("day(ts@)", "", Fusion.NONE),
        Form.nanos("dayofyear(ts@)", "", Fusion.NONE),
        Form.nanos("dayofweek(ts@)", "", Fusion.NONE),
        Form.nanos("weekday(ts@)", "", Fusion.NONE),
        Form.nanos("weekofyear(ts@)", "", Fusion.NONE),
        Form.nanos("last_day(ts@)", "", Fusion.NONE),
        Form.nanos("next_day(ts@, 'MONDAY')", "", Fusion.NONE),
        Form.nanosNtz("extract(HOUR FROM nt@)", "", Fusion.NONE),
        Form.nanosNtz("extract(SECOND FROM nt@)", "", Fusion.NONE),
        Form.nanosNtz("year(nt@)", "", Fusion.NONE),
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
    return grid(VIEW, forms());
  }

  /** {@code second(ntz)} is refused as it is in {@link VarkaTimestampFieldsBaselineBenchmark}. */
  @Override
  List<Timed> timed(VarkaSessionEmit emit) {
    List<Timed> all = super.timed(emit);
    return VarkaTimestampNtzArithmeticBaselineBenchmark.declinesBucket(emit)
        ? refusing(all, t -> t.title().startsWith("TIMESTAMP_NTZ twin second(ntz), ")) : all;
  }
}
