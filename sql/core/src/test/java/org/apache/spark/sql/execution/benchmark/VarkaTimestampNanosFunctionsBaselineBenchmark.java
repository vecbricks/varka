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
 * The arithmetic and the functions over the nanosecond timestamps (VARKA-655), over an
 * Arrow-cached table: Spark's row path beside Varka's kernels, so that a change to a sum that
 * carries into the microsecond word, a truncation or a zone function reports what it changes
 * against a committed file.
 *
 * <p>The sum of a {@code TIMESTAMP_LTZ(9)} and an interval of one day is the lead form: it
 * runs under UTC, under a fixed offset and under the zone with changes, the last over a
 * week, a year in time order, a year in no order and ten years in no order
 * ({@link VarkaTimestampBaselineBase#LEAD}). Every other form runs under the zone with
 * changes over a year in no order. Five forms run over a {@code TIMESTAMP_NTZ(9)}, and two
 * have a microsecond {@code TIMESTAMP_NTZ} twin. Both sessions set
 * {@code spark.sql.timestampNanosTypes.enabled}, the internal flag the types are behind.
 *
 * <p>Every form reads the nanosecond value itself: Spark inserts no cast of a timestamp in
 * any of them. No sum leaves a timestamp's range: the interval column is within 500 days
 * and the quantity within 1000. As a count of nanoseconds that quantity carries into the
 * microsecond word, or borrows from it, on about half the rows. {@code convert_timezone}
 * with one zone named reads the session zone as the other, though the title of its section
 * names none.
 *
 * <p>Spark rejects the difference of two nanosecond timestamps, {@code months_between} and
 * {@code timestampdiff} over either type, and {@code convert_timezone} over a
 * {@code TIMESTAMP_LTZ(9)}, so none of them is here.
 *
 * <p>A nanosecond form that does not fuse is listed {@code Fusion.NONE} in {@link
 * #forms()}; the run and the class's queries suite fail when a section's plan has another
 * class. A row that fuses a form sets the form's class in its line of {@link #forms()} and,
 * for a lead form, what its kernel does with the batches of the ten years, which only the
 * form that reads the zone's tables serves ({@link #overTenYears}).
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaTimestampNanosFunctionsBaselineBenchmark \
 *     -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaTimestampNanosFunctionsBaselineBenchmark extends VarkaTimestampBaselineBase {

  /** The table's view name. */
  static final String VIEW = "varka_ts_nanos_fn";

  /**
   * Every form, with how much of it the Varka session fuses and, for a lead form, the
   * batch check of its ten-year cell. A row that fuses a form sets both in its line.
   */
  static List<Form> forms() {
    return List.of(
        Form.nanosLead("ts@ + INTERVAL '1' DAY", Fusion.WHOLE, overTenYears()),
        Form.nanos("ts@ + INTERVAL '1' MONTH", "", Fusion.WHOLE),
        Form.nanos("ts@ + dt#", "", Fusion.WHOLE),
        Form.nanos("timestampadd(NANOSECOND, q#, ts@)", "", Fusion.WHOLE),
        Form.nanosWide("timestampadd(DAY, q#, ts@)"),
        Form.nanos("date_trunc('DAY', ts@)", "", Fusion.WHOLE),
        Form.nanos("date_trunc('MICROSECOND', ts@)", "", Fusion.WHOLE),
        Form.nanos("time_bucket(INTERVAL '1' DAY, ts@)", "", Fusion.WHOLE),
        Form.nanos("from_utc_timestamp(ts@, 'Europe/Amsterdam')", "", Fusion.WHOLE),
        Form.nanos("to_utc_timestamp(ts@, 'Europe/Amsterdam')", "", Fusion.WHOLE),
        Form.nanosNtz("nt@ + INTERVAL '1' DAY", "", Fusion.WHOLE),
        Form.nanosNtz("nt@ + INTERVAL '1' MONTH", "", Fusion.WHOLE),
        Form.nanosNtz("timestampadd(NANOSECOND, q#, nt@)", "", Fusion.WHOLE),
        Form.nanosNtz("date_trunc('DAY', nt@)", "", Fusion.WHOLE),
        Form.nanosNtz("convert_timezone('Europe/Amsterdam', nt@)", "", Fusion.WHOLE),
        Form.twin("ntz@ + INTERVAL '1' DAY", Fusion.WHOLE),
        Form.twin("ntz@ + INTERVAL '1' MONTH", Fusion.WHOLE));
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
  List<Free> free() {
    return List.of(
        new Free("dt", "make_dt_interval(cast(pmod(xxhash64(id, 7), 1001) - 500 as int),"
            + " 0, 0, cast(cast(pmod(xxhash64(id, 107), 86400000000) as decimal(18, 0))"
            + " * 0.000001 as decimal(18, 6)))"),
        new Free("q", "cast(pmod(xxhash64(id, 8), 2001) - 1000 as int)"));
  }

  @Override
  Map<String, String> settings() {
    return Map.of(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
  }

  @Override
  List<Timed> timed(boolean declinesLongConditions) {
    return refusing(grid(VIEW, forms()), declinesLongConditions);
  }
}
