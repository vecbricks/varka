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

/**
 * The baseline for the arithmetic over a {@code TIMESTAMP} before Varka fuses it
 * (VARKA-655): Spark's row path over an Arrow-cached table, so that the rows that fuse a sum or
 * a difference report what they change against a committed file.
 *
 * <p>The sum with an interval of one day, which keeps the local time across a change of offset,
 * is the lead form: it runs under UTC, under {@code +01:00} and under
 * {@code America/Los_Angeles}, the last over a week, a year in time order, a year in no order
 * and ten years in no order ({@link VarkaTimestampBaselineBase#LEAD}). Every other form runs
 * under {@code America/Los_Angeles} over a year in no order alone, the cell the milestone's
 * speed bar reads. A form whose {@code TIMESTAMP_NTZ} kernel exists has a twin over the same
 * instants read in UTC: the twin fuses today, and its difference from the form is the zone's
 * price.
 *
 * <p>A baseline is only one while nothing fuses. A {@code TIMESTAMP} form is listed
 * {@code Fusion.NONE} in {@link #forms()} until a row fuses it; the run and the class's queries
 * suite fail when a section's plan has another class. A row that fuses a form sets the form's class
 * in its line of {@link #forms()} and, for a lead form, what its kernel does with the
 * batches of the ten years. They span more changes of offset than any form of steps covers,
 * so only the form that reads the zone's tables serves them ({@link #overTenYears}).
 *
 * <p>No sum leaves a timestamp's range: the interval column is within 500 days, the quantity
 * {@code q} within 1000, {@code m} within 600 and {@code k} within 12. {@code q} counts hours and
 * days, and months for the {@code TIMESTAMP_NTZ} twin alone: a thousand months after 2024 is past
 * 2100, where a zone's table ends and a kernel declines the batch. {@code m} months, fifty years,
 * stay inside the table.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaTimestampArithmeticBaselineBenchmark \
 *     -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaTimestampArithmeticBaselineBenchmark extends VarkaTimestampBaselineBase {

  /** The table's view name. */
  static final String VIEW = "varka_ts_arith";

  /**
   * Every form, with how much of it the Varka session fuses and, for a lead form, the
   * batch check of its ten-year cell. A row that fuses a form sets both in its line.
   */
  static List<Form> forms() {
    return List.of(
        Form.lead("ts@ + INTERVAL '1' DAY", Fusion.WHOLE, overTenYears()),
        Form.one("ts@ - ts2@", Fusion.WHOLE),
        Form.one("timestampdiff(HOUR, ts@, ts2@)", Fusion.WHOLE),
        Form.one("timestampdiff(DAY, ts@, ts2@)", Fusion.WHOLE),
        Form.one("timestampdiff(MONTH, ts@, ts2@)", Fusion.WHOLE),
        Form.one("ts@ + dt#", Fusion.WHOLE),
        Form.one("ts@ + INTERVAL '1' MONTH", Fusion.WHOLE),
        Form.one("ts@ + INTERVAL '1' HOUR", Fusion.WHOLE),
        Form.one("timestampadd(HOUR, q#, ts@)", Fusion.WHOLE),
        // About twelve changes of offset a batch by q days, and about two hundred by m months.
        Form.wide("timestampadd(DAY, q#, ts@)"),
        Form.one("timestampadd(DAY, k#, ts@)", Fusion.WHOLE),
        Form.wide("timestampadd(MONTH, m#, ts@)"),
        Form.one("timestampadd(MONTH, k#, ts@)", Fusion.WHOLE),
        Form.twin("ntz@ + INTERVAL '1' DAY", Fusion.WHOLE),
        Form.twin("ntz@ - ntz2@", Fusion.WHOLE),
        Form.twin("ntz@ + dt#", Fusion.WHOLE),
        Form.twin("ntz@ + INTERVAL '1' MONTH", Fusion.WHOLE),
        Form.twin("timestampadd(HOUR, q#, ntz@)", Fusion.WHOLE),
        Form.twin("timestampadd(DAY, q#, ntz@)", Fusion.WHOLE),
        Form.twin("timestampadd(MONTH, q#, ntz@)", Fusion.WHOLE));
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
        new Column("ntz", Kind.NTZ, 0), new Column("ntz2", Kind.NTZ, 1));
  }

  @Override
  List<Free> free() {
    return List.of(
        new Free("dt", "make_dt_interval(cast(pmod(xxhash64(id, 7), 1001) - 500 as int),"
            + " 0, 0, cast(cast(pmod(xxhash64(id, 107), 86400000000) as decimal(18, 0))"
            + " * 0.000001 as decimal(18, 6)))"),
        new Free("q", "cast(pmod(xxhash64(id, 8), 2001) - 1000 as int)"),
        // A column's place chooses its null rows, so a new one goes last.
        new Free("k", "cast(pmod(xxhash64(id, 9), 25) - 12 as int)"),
        new Free("m", "cast(pmod(xxhash64(id, 10), 1201) - 600 as int)"));
  }

  @Override
  List<Timed> timed(boolean declinesLongConditions) {
    return refusing(grid(VIEW, forms()), declinesLongConditions);
  }
}
