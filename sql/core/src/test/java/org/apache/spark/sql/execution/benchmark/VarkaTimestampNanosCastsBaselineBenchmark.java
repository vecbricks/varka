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

import org.apache.spark.sql.internal.SQLConf;

/**
 * The baseline for the casts of the nanosecond timestamps (VARKA-655): Spark's row path
 * over an Arrow-cached table, so that the rows that fuse a cast between the nanosecond
 * types, the microsecond types and a date report what they change against a committed file.
 *
 * <p>The cast of a {@code TIMESTAMP_LTZ(9)} to a date is the lead form: it runs under UTC,
 * under a fixed offset and under the zone with changes, the last over a week, a year in
 * time order, a year in no order and ten years in no order ({@link
 * VarkaTimestampBaselineBase#LEAD}). Every other form runs under the zone with changes
 * over a year in no order. Five forms cast to or from a {@code TIMESTAMP_NTZ(9)} and read
 * no zone, and one has a microsecond {@code TIMESTAMP_NTZ} twin. Both sessions set {@code
 * spark.sql.timestampNanosTypes.enabled}, the internal flag the types are behind.
 *
 * <p>Every cast is the one the form writes: Spark inserts none of its own. The two casts
 * to a date are the ones it does insert under the calendar fields of
 * {@link VarkaTimestampNanosFieldsBaselineBenchmark}, and the two that drop the
 * nanoseconds, to the microsecond type of the same kind, are the ones under its clock
 * fields.
 *
 * <p>A nanosecond form that does not fuse is listed {@code Fusion.NONE} in {@link
 * #forms()}; the run and the class's queries suite fail when a section's plan has another
 * class. A row that fuses a form sets the form's class in its line of {@link #forms()}
 * and, for a lead form, what its kernel does with the batches of the ten years, which only
 * the form that reads the zone's tables serves ({@link #overTenYears}).
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaTimestampNanosCastsBaselineBenchmark \
 *     -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaTimestampNanosCastsBaselineBenchmark extends VarkaTimestampBaselineBase {

  /** The table's view name. */
  static final String VIEW = "varka_ts_nanos_casts";

  /**
   * Every form, with how much of it the Varka session fuses and, for a lead form, the
   * batch check of its ten-year cell. A row that fuses a form sets both in its line.
   */
  static List<Form> forms() {
    return List.of(
        Form.nanosLead("ts@ :: date", Fusion.WHOLE, overTenYears()),
        Form.nanos("CAST(ts@ AS TIMESTAMP_LTZ)", "", Fusion.WHOLE),
        Form.nanos("CAST(ts@ AS TIMESTAMP_LTZ(7))", "", Fusion.WHOLE),
        Form.nanos("CAST(tsm@ AS TIMESTAMP_LTZ(9))", "", Fusion.WHOLE),
        Form.nanos("CAST(ts@ AS TIMESTAMP_NTZ(9))", "", Fusion.WHOLE),
        Form.nanos("CAST(nt@ AS TIMESTAMP_LTZ(9))", "", Fusion.WHOLE),
        Form.nanos("CAST(d@ AS TIMESTAMP_LTZ(9))", "", Fusion.WHOLE),
        Form.nanosNtz("nt@ :: date", "", Fusion.WHOLE),
        Form.nanosNtz("CAST(nt@ AS TIMESTAMP_NTZ)", "", Fusion.WHOLE),
        Form.nanosNtz("CAST(nt@ AS TIMESTAMP_NTZ(7))", "", Fusion.WHOLE),
        Form.nanosNtz("CAST(ntz@ AS TIMESTAMP_NTZ(9))", "", Fusion.WHOLE),
        Form.nanosNtz("CAST(d@ AS TIMESTAMP_NTZ(9))", "", Fusion.WHOLE),
        Form.twin("ntz@ :: date", Fusion.WHOLE));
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
        new Column("tsm", Kind.TS, 0), new Column("ntz", Kind.NTZ, 0),
        new Column("d", Kind.DATE, 0));
  }

  @Override
  Map<String, String> settings() {
    return Map.of(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
  }

  @Override
  List<Timed> timed(boolean declinesLongConditions) {
    // The cast of a date is refused with the microsecond one, which the list names.
    return refusing(refusing(grid(VIEW, forms()), declinesLongConditions),
        t -> declinesLongConditions && t.zone().equals(DST)
            && t.title().startsWith("TIMESTAMP_LTZ(9) CAST(d AS TIMESTAMP_LTZ(9)), "));
  }
}
