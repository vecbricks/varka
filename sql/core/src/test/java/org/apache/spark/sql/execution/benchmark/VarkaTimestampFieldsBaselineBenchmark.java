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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.execution.VarkaSessionEmit;
import org.apache.spark.sql.internal.SQLConf;

/**
 * The baseline for the fields of a {@code TIMESTAMP} before Varka fuses them (VARKA-655):
 * Spark's row path over an Arrow-cached table, so that the rows that fuse a field report
 * what they change against a committed file.
 *
 * <p>The clock fields are the lead forms: each runs under UTC, under {@code +01:00} and
 * under {@code America/Los_Angeles}, the last over a week, a year in time order, a year
 * in no order and ten years in no order ({@link VarkaTimestampBaselineBase#LEAD}). Every
 * other form runs under {@code America/Los_Angeles} over a year in no order alone, the
 * cell the milestone's speed bar reads. A form whose {@code TIMESTAMP_NTZ} kernel exists
 * has a twin over the same instants read in UTC: the twin fuses today, and its
 * difference from the form is the zone's price.
 *
 * <p>{@code minute} and {@code second} of a {@code TIME} are here too, over the times of day of the
 * same instants: their kernels exist, and no other class times them beside the row path.
 *
 * <p>A {@code TIMESTAMP} form that does not fuse is listed {@code Fusion.NONE} in {@link
 * #forms()}; the run and the class's queries suite fail when a section's plan has another
 * class. A row that fuses a form sets the form's class
 * in its line of {@link #forms()} and, for a lead form, what its kernel does with the
 * batches of the ten years. They span more changes of offset than any form of steps covers,
 * so only the form that reads the zone's table serves them ({@link #overTenYears}).
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaTimestampFieldsBaselineBenchmark \
 *     -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaTimestampFieldsBaselineBenchmark extends VarkaTimestampBaselineBase {

  /** The table's view name. */
  static final String VIEW = "varka_ts_fields";

  /**
   * The titles of the forms that a session of two long lanes without AVX512DQ leaves to the row
   * path, in every zone (VARKA-790, VARKA-699).
   */
  private static final List<String> TWO_LANE_REFUSED = List.of(
      "TIMESTAMP time_bucket(INTERVAL '15' MINUTE, ts), ",
      "TIMESTAMP extract(SECOND FROM ts), ",
      "TIMESTAMP_NTZ twin extract(SECOND FROM ntz), ");

  /**
   * The titles of the forms that such a session leaves to the row path where the fields are
   * divisions: under {@link #FIXED}, and in every zone where its long division keeps its mask
   * ({@link #declinesMinute}).
   */
  private static final List<String> MINUTES = List.of(
      "TIMESTAMP minute(ts), ", "TIMESTAMP second(ts), ",
      "TIMESTAMP_NTZ twin minute(ntz), ", "TIMESTAMP_NTZ twin second(ntz), ");

  /**
   * Every form, with how much of it the Varka session fuses and, for a lead form, the
   * batch check of its ten-year cell. A row that fuses a form sets both in its line.
   */
  static List<Form> forms() {
    return List.of(
        Form.lead("hour(ts@)", Fusion.WHOLE, overTenYears()),
        Form.lead("minute(ts@)", Fusion.WHOLE, overTenYears()),
        Form.lead("second(ts@)", Fusion.WHOLE, overTenYears()),
        Form.one("year(ts@)", Fusion.WHOLE),
        Form.one("quarter(ts@)", Fusion.WHOLE),
        Form.one("month(ts@)", Fusion.WHOLE),
        Form.one("day(ts@)", Fusion.WHOLE),
        Form.one("dayofyear(ts@)", Fusion.WHOLE),
        Form.one("dayofweek(ts@)", Fusion.WHOLE),
        Form.one("weekday(ts@)", Fusion.WHOLE),
        Form.one("weekofyear(ts@)", Fusion.WHOLE),
        Form.one("last_day(ts@)", Fusion.WHOLE),
        Form.one("next_day(ts@, 'MONDAY')", Fusion.WHOLE),
        Form.one("trunc(ts@, 'MONTH')", Fusion.WHOLE),
        Form.one("time_bucket(INTERVAL '15' MINUTE, ts@)", Fusion.WHOLE),
        Form.one("extract(SECOND FROM ts@)", Fusion.WHOLE),
        Form.one("time_bucket(INTERVAL '1' DAY, ts@)", Fusion.WHOLE),
        Form.one("time_bucket(INTERVAL '1' MONTH, ts@)", Fusion.WHOLE),
        Form.one("datediff(ts@, ts2@)", Fusion.WHOLE),
        Form.one("date_add(ts@, 1)", Fusion.WHOLE),
        Form.one("add_months(ts@, 1)", Fusion.WHOLE),
        Form.twin("hour(ntz@)", Fusion.WHOLE),
        Form.twin("minute(ntz@)", Fusion.WHOLE),
        Form.twin("second(ntz@)", Fusion.WHOLE),
        Form.twin("year(ntz@)", Fusion.WHOLE),
        Form.twin("quarter(ntz@)", Fusion.WHOLE),
        Form.twin("month(ntz@)", Fusion.WHOLE),
        Form.twin("day(ntz@)", Fusion.WHOLE),
        Form.twin("dayofyear(ntz@)", Fusion.WHOLE),
        Form.twin("dayofweek(ntz@)", Fusion.WHOLE),
        Form.twin("weekday(ntz@)", Fusion.WHOLE),
        Form.twin("weekofyear(ntz@)", Fusion.WHOLE),
        Form.twin("last_day(ntz@)", Fusion.WHOLE),
        Form.twin("next_day(ntz@, 'MONDAY')", Fusion.WHOLE),
        Form.twin("trunc(ntz@, 'MONTH')", Fusion.WHOLE),
        Form.twin("extract(SECOND FROM ntz@)", Fusion.WHOLE),
        ofTime("minute(t@)"),
        ofTime("second(t@)"));
  }

  /** A {@code TIME} form that fuses. It reads no zone, and runs where a twin does. */
  private static Form ofTime(String select) {
    return new Form("TIME", false, select, "", List.of(G7), Fusion.WHOLE, BatchCheck.KERNEL);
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
    return List.of(new Column("ts", Kind.TS, 0), new Column("ntz", Kind.NTZ, 0),
        new Column("ts2", Kind.TS, 1), new Column("t", Kind.TIME, 0));
  }

  @Override
  Map<String, String> settings() {
    return Map.of(SQLConf.TIME_TYPE_ENABLED().key(), "true");
  }

  @Override
  List<Timed> timed(boolean declinesLongConditions) {
    return refusing(grid(VIEW, forms()), declinesLongConditions);
  }

  /**
   * The refusals of {@link #TWO_LANE_REFUSED} and {@link #MINUTES}, which depend on the session's
   * level too; and the
   * bucket of a month under {@link #DST}, whose tree is past the chain cap where a long vector has
   * two lanes, whether the session refuses such hosts' conditions or not.
   */
  @Override
  List<Timed> timed(VarkaSessionEmit emit) {
    List<Timed> all = super.timed(emit);
    if (emit.longBits() != 0 && emit.longBits() < 256) {
      all = refusing(all, t -> t.zone().equals(DST)
          && t.title().startsWith("TIMESTAMP time_bucket(INTERVAL '1' MONTH, ts), "));
    }
    if (!VarkaTimestampNtzArithmeticBaselineBenchmark.declinesBucket(emit)) {
      return all;
    }
    boolean everyMinute = declinesMinute(emit);
    boolean turns = emit.apply(VarkaEmitOptions.DEFAULTS).clockTurns();
    return refusing(all, t -> TWO_LANE_REFUSED.stream().anyMatch(t.title()::startsWith)
        || (everyMinute || !turns && t.zone().equals(FIXED))
            && MINUTES.stream().anyMatch(t.title()::startsWith));
  }
}
