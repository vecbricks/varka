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
 * The baseline for the casts between a {@code TIMESTAMP} and a {@code BOOLEAN} before Varka fuses
 * them: Spark's row path over an Arrow-cached table, as {@link
 * VarkaTimestampCastsBaselineBenchmark} for the other types. ANSI mode does not allow either
 * cast, so both sessions run with it off, which a class sets for all of its sections.
 *
 * <p>An instant is true unless it is the epoch to the microsecond, so {@code ts0} is the epoch in
 * half its rows. A row that fuses a form sets the form's class in its line of {@link #forms()}.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaTimestampBooleanCastsBaselineBenchmark \
 *     -f jdk=25 -f expected-cpu="AMD EPYC 7763"
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaTimestampBooleanCastsBaselineBenchmark extends VarkaTimestampBaselineBase {

  /** The table's view name. */
  static final String VIEW = "varka_ts_boolean_casts";

  /** Every form, with how much of it the Varka session fuses. */
  static List<Form> forms() {
    return List.of(
        Form.one("CAST(ts0# AS BOOLEAN)", Fusion.NONE),
        Form.one("CAST(b# AS TIMESTAMP)", Fusion.NONE));
  }

  @Override
  String view() {
    return VIEW;
  }

  @Override
  List<Data> dataSets() {
    return List.of(Data.YEAR);
  }

  /** The columns the queries suite reads; no form does. */
  @Override
  List<Column> columns() {
    return List.of(new Column("ts", Kind.TS, 0), new Column("ntz", Kind.NTZ, 0));
  }

  @Override
  List<Free> free() {
    return List.of(
        new Free("ts0", "timestamp_micros(if(pmod(xxhash64(id, 41), 2L) = 0L, 0L,"
            + " pmod(xxhash64(id, 42), 1000000L)))"),
        new Free("b", "pmod(xxhash64(id, 43), 2L) = 0L"));
  }

  @Override
  Map<String, String> settings() {
    return Map.of(SQLConf.ANSI_ENABLED().key(), "false");
  }

  @Override
  List<Timed> timed(VarkaSessionEmit emit) {
    return grid(VIEW, forms());
  }
}
