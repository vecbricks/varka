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
 * The baseline for the expressions over the nanosecond timestamps that read no time zone
 * (VARKA-655): Spark's row path over an Arrow-cached table, which stores a value as a
 * struct of a long of microseconds and a short of nanoseconds, so that the rows that build
 * a layout for the types report what they change against a committed file.
 *
 * <p>The forms run over a {@code TIMESTAMP_LTZ(9)} under the zone with changes and over a
 * {@code TIMESTAMP_NTZ(9)}, each over a year of instants in no order. Three have a
 * microsecond {@code TIMESTAMP_NTZ} twin, which fuses: on the row path, its
 * difference from the form is what the second word costs. Both sessions set
 * {@code spark.sql.timestampNanosTypes.enabled}, the internal flag the types are behind.
 *
 * <p>Every form reads or builds the nanosecond value itself: Spark inserts no cast to a
 * date or to microseconds in any of them. Two columns of a row hold the same nanoseconds
 * within the microsecond, so the microseconds settle every comparison.
 *
 * <p>A nanosecond form that does not fuse is listed {@code Fusion.NONE} in {@link
 * #forms(boolean)}; the run and the class's queries suite fail when a section's plan has
 * another class. A row that fuses a form sets the form's class in its line of {@link
 * #forms(boolean)}.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaTimestampNanosBaselineBenchmark \
 *     -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaTimestampNanosBaselineBenchmark extends VarkaTimestampBaselineBase {

  /** The table's view name. */
  static final String VIEW = "varka_ts_nanos";

  /**
   * Every form, with how much of it the Varka session fuses. A row that fuses a form sets the
   * class in its line. The filter over the long lane is the row path's in a session that
   * refuses a filter's condition in a kernel driven at 64 bits.
   */
  static List<Form> forms(boolean declinesLongConditions) {
    // A fused filter over the long lane, or a guarded entry of two words: the row path's in a
    // session that refuses them.
    Fusion filter = declinesLongConditions ? Fusion.NONE : Fusion.WHOLE;
    return List.of(
        Form.nanos("ts@", "ts@ < ts2@", filter),
        Form.nanos("least(ts@, ts2@)", "", Fusion.WHOLE),
        Form.nanos("CASE WHEN ts@ < ts2@ THEN ts@ ELSE ts2@ END", "", Fusion.WHOLE),
        Form.nanos("unix_nanos(ts@)", "", filter),
        Form.nanos("unix_micros(ts@)", "", Fusion.WHOLE),
        Form.nanos("timestamp_nanos(ns@)", "", Fusion.WHOLE),
        Form.nanosNtz("nt@", "nt@ < nt2@", filter),
        Form.nanosNtz("least(nt@, nt2@)", "", Fusion.WHOLE),
        Form.nanosNtz("CASE WHEN nt@ < nt2@ THEN nt@ ELSE nt2@ END", "", Fusion.WHOLE),
        Form.nanosNtz("unix_nanos(nt@)", "", filter),
        new Form("TIMESTAMP_NTZ twin", false, "ntz@", "ntz@ < ntz2@", List.of(G7), filter,
            BatchCheck.KERNEL),
        Form.twin("least(ntz@, ntz2@)", Fusion.WHOLE),
        Form.twin("CASE WHEN ntz@ < ntz2@ THEN ntz@ ELSE ntz2@ END", Fusion.WHOLE));
  }

  @Override
  String view() {
    return VIEW;
  }

  @Override
  List<Data> dataSets() {
    return List.of(Data.YEAR);
  }

  @Override
  List<Column> columns() {
    return List.of(new Column("ts", Kind.LTZ9, 0), new Column("ts2", Kind.LTZ9, 1),
        new Column("nt", Kind.NTZ9, 0), new Column("nt2", Kind.NTZ9, 1),
        new Column("ns", Kind.NANOS, 0),
        new Column("ntz", Kind.NTZ, 0), new Column("ntz2", Kind.NTZ, 1));
  }

  @Override
  Map<String, String> settings() {
    return Map.of(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
  }

  @Override
  List<Timed> timed(boolean declinesLongConditions) {
    return grid(VIEW, forms(declinesLongConditions));
  }

  /** {@code timestamp_nanos} divides by a long constant, which some hosts refuse by their level. */
  @Override
  List<Timed> timed(VarkaSessionEmit emit) {
    List<Timed> all = super.timed(emit);
    return VarkaTimestampNtzArithmeticBaselineBenchmark.declinesBucket(emit)
        ? refusing(all, t -> t.title().contains("timestamp_nanos(")) : all;
  }
}
