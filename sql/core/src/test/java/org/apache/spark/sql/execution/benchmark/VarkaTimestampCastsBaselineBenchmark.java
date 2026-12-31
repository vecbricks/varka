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
 * The baseline for the casts to and from a {@code TIMESTAMP} before Varka fuses them
 * (VARKA-655): Spark's row path over an Arrow-cached table, so that the rows that fuse a cast
 * report what they change against a committed file.
 *
 * <p>The cast to a date, the cast from a {@code TIMESTAMP_NTZ} and the cast from a date are
 * the lead forms, one for each rule by which a zone turns an instant into a local time or
 * back: each runs under UTC, under {@code +01:00} and under {@code America/Los_Angeles}, the
 * last over a week, a year in time order, a year in no order and ten years in no order
 * ({@link VarkaTimestampBaselineBase#LEAD}). Every other form runs under
 * {@code America/Los_Angeles} over a year in no order alone, the cell the milestone's speed
 * bar reads. A form whose {@code TIMESTAMP_NTZ} kernel exists has a twin over the same
 * instants read in UTC: the twin fuses today, and its difference from the form is the zone's
 * price.
 *
 * <p>A {@code TIMESTAMP} form that does not fuse is listed {@code Fusion.NONE} in {@link
 * #forms}; the run and the class's queries suite fail when a section's plan has another
 * class. A row that fuses a form sets the form's class
 * in its line of {@link #forms} and, for a lead form, what its kernel does with the
 * batches of the ten years. They span more changes of offset than any form of steps covers,
 * so only the form that reads the zone's table serves them ({@link #instantsOverTenYears}). It
 * serves the cast to a date and not the casts to a {@code TIMESTAMP}, which read local times.
 *
 * <p>The forms over a column that belongs to no data set ({@link #free()}) keep the title of
 * their cell, though their values are not the year's. The casts to and from a {@code BOOLEAN},
 * which ANSI mode does not allow, are {@link VarkaTimestampBooleanCastsBaselineBenchmark}'s.
 *
 * <p>One form has a {@code TIME} result, so both sessions set the {@code TIME} type's flag: its
 * default is fixed when {@code SQLConf} loads, from whether the JVM counts as a test's by then.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaTimestampCastsBaselineBenchmark \
 *     -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaTimestampCastsBaselineBenchmark extends VarkaTimestampBaselineBase {

  /** The table's view name. */
  static final String VIEW = "varka_ts_casts";

  /**
   * Every form, with how much of it the Varka session fuses and, for a lead form, the
   * batch check of its ten-year cell. A row that fuses a form sets both in its line.
   *
   * @param declinesGuard whether the session leaves a check on the long lane to the row path, as
   *        it does at two 64-bit lanes
   * @param declinesDivision whether it leaves a division by a long constant there, as it does at
   *        two such lanes without AVX512DQ
   * @param toDouble whether its emit level converts a long to a double
   * @param toLong whether that level converts a double to a long
   */
  static List<Form> forms(boolean declinesGuard, boolean declinesDivision, boolean toDouble,
      boolean toLong) {
    Fusion guarded = declinesGuard ? Fusion.NONE : Fusion.WHOLE;
    Fusion toFloating = toDouble ? Fusion.WHOLE : Fusion.NONE;
    Fusion fromFloating = toLong ? guarded : Fusion.NONE;
    return List.of(
        Form.lead("CAST(ts@ AS DATE)", Fusion.WHOLE, instantsOverTenYears()),
        Form.lead("CAST(ntz@ AS TIMESTAMP)", Fusion.WHOLE, BatchCheck.ALL_FALL_BACK),
        Form.lead("CAST(d@ AS TIMESTAMP)", Fusion.WHOLE, BatchCheck.ALL_FALL_BACK),
        Form.one("CAST(ts@ AS TIMESTAMP_NTZ)", Fusion.NONE),
        Form.one("CAST(ts@ AS TIME)", Fusion.NONE),
        Form.one("CAST(ts@ AS BIGINT)", declinesDivision ? Fusion.NONE : Fusion.WHOLE),
        Form.one("CAST(ts@ AS DOUBLE)", toFloating),
        Form.one("CAST(ts@ AS DECIMAL(20, 6))", guarded),
        Form.one("CAST(ts@ AS DECIMAL(20, 2))", guarded),
        Form.one("CAST(sec@ AS TIMESTAMP)", guarded),
        Form.one("CAST(dbl@ AS TIMESTAMP)", fromFloating),
        Form.one("CAST(ts@ AS INT)", guarded),
        Form.one("CAST(tss# AS SMALLINT)", guarded),
        Form.one("CAST(tsb# AS TINYINT)", guarded),
        Form.one("CAST(ts@ AS FLOAT)", toFloating),
        Form.one("CAST(sb# AS TIMESTAMP)", Fusion.WHOLE),
        Form.one("CAST(ss# AS TIMESTAMP)", Fusion.WHOLE),
        Form.one("CAST(si# AS TIMESTAMP)", Fusion.WHOLE),
        Form.one("CAST(sf# AS TIMESTAMP)", fromFloating),
        Form.one("CAST(sd# AS TIMESTAMP)", guarded),
        Form.twin("CAST(ntz@ AS DATE)", Fusion.WHOLE));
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
        new Column("d", Kind.DATE, 0), new Column("sec", Kind.SECONDS, 0),
        new Column("dbl", Kind.DOUBLE_SECONDS, 0));
  }

  /**
   * {@code tss} and {@code tsb} hold instants near the epoch, whose seconds a {@code SMALLINT}
   * and a {@code TINYINT} hold, since those of the data sets would raise. The others are seconds
   * since the epoch in each number type: any {@code TINYINT} and {@code SMALLINT}, and a second
   * of 2024 as an {@code INT}, a {@code FLOAT} and a {@code DECIMAL} with its microseconds.
   */
  @Override
  List<Free> free() {
    String second = "(1704067200L + pmod(xxhash64(id, 35), 31536000L))";
    return List.of(
        new Free("tss", "timestamp_micros(pmod(xxhash64(id, 31), 65536000000L) - 32768000000L)"),
        new Free("tsb", "timestamp_micros(pmod(xxhash64(id, 32), 256000000L) - 128000000L)"),
        new Free("sb", "cast(pmod(xxhash64(id, 33), 256L) - 128L as tinyint)"),
        new Free("ss", "cast(pmod(xxhash64(id, 34), 65536L) - 32768L as smallint)"),
        new Free("si", "cast(" + second + " as int)"),
        new Free("sf", "cast(" + second + " as float)"),
        new Free("sd", "cast(" + second + " + pmod(xxhash64(id, 36), 1000000L) * 0.000001"
            + " as decimal(16, 6))"));
  }

  @Override
  Map<String, String> settings() {
    return Map.of(SQLConf.TIME_TYPE_ENABLED().key(), "true");
  }

  /** The classes at the level of a host without AVX512DQ, as {@link #forms} has them. */
  @Override
  List<Timed> timed(boolean declinesLongConditions) {
    boolean converts = !declinesLongConditions;
    return refusing(grid(VIEW,
        forms(declinesLongConditions, declinesLongConditions, converts, converts)),
        declinesLongConditions);
  }

  @Override
  List<Timed> timed(VarkaSessionEmit emit) {
    return refusing(grid(VIEW, forms(emit.declineTwoLaneConditions(),
        VarkaTimestampNtzArithmeticBaselineBenchmark.declinesBucket(emit),
        VarkaFloatingCastBaselineBenchmark.fusesLongCasts(emit),
        VarkaFloatingCastBaselineBenchmark.fusesToBigint(emit))),
        emit.declineTwoLaneConditions());
  }
}
