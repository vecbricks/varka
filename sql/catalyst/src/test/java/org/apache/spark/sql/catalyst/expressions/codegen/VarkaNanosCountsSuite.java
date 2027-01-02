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
package org.apache.spark.sql.catalyst.expressions.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.TimestampLTZNanosType;
import org.apache.spark.sql.types.TimestampNTZNanosType;

/**
 * What of the counts of nanoseconds compiles: {@code timestampadd(NANOSECOND)},
 * {@code timestamp_nanos} and {@code unix_nanos}. Their answers are held to the row engine's by
 * queries, {@code VarkaNanosCountsQuerySuite}.
 */
@VarkaSuite
public final class VarkaNanosCountsSuite {

  private static final Seq<Attribute> COLUMNS = CollectionConverters.asScala(List.<Attribute>of(
      VarkaSqlResolve.column("i", DataTypes.IntegerType),
      VarkaSqlResolve.column("l", DataTypes.LongType),
      VarkaSqlResolve.column("s", DataTypes.ShortType),
      VarkaSqlResolve.column("c", DataTypes.createDecimalType(18, 0)),
      VarkaSqlResolve.column("n7", new TimestampNTZNanosType(7)),
      VarkaSqlResolve.column("n9", new TimestampNTZNanosType(9)),
      VarkaSqlResolve.column("z8", new TimestampLTZNanosType(8)))).toSeq();

  private static Seq<NamedExpression> entry(String sql) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
    return SQLConf.withExistingConf(conf, () -> CollectionConverters.asScala(
        List.of(VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, COLUMNS), "o"))).toSeq());
  }

  /** The reasons {@code sql} declines for with the long lanes counted, none where it fuses. */
  private static List<String> reasons(String sql, Set<VarkaFamily> off) {
    return reasons(sql, new VarkaAdmission(off, false));
  }

  private static List<String> reasons(String sql, VarkaAdmission admission) {
    return VarkaExpressionCompiler.declines(entry(sql), COLUMNS,
        VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(0),
        admission).values().stream().map(d -> d.reason()).toList();
  }

  @Test
  @DisplayName("a count of each integral type fuses, and the family's switch stops it")
  void fuses() {
    for (String sql : List.of("timestampadd(NANOSECOND, i, n7)", "timestampadd(NANOSECOND, l, n7)",
        "timestampadd(NANOSECOND, l, n9)", "timestampadd(NANOSECOND, l, z8)",
        "timestampadd(NANOSECOND, -1, n9)", "timestamp_nanos(l)", "timestamp_nanos(i)",
        "timestamp_nanos(s)", "timestampadd(NANOSECOND, i, timestamp_nanos(l))")) {
      assertEquals(List.of(), reasons(sql, Set.of()), sql);
      assertEquals(List.of(VarkaFamily.NANOS.offReason()),
          reasons(sql, Set.of(VarkaFamily.NANOS)), sql);
    }
  }

  @Test
  @DisplayName("a null count, a DECIMAL count and a null test of unix_nanos decline by name")
  void declines() {
    assertEquals(List.of("timestampadd's quantity folds to null or raises"),
        reasons("timestampadd(NANOSECOND, CAST(NULL AS BIGINT), n9)", Set.of()));
    assertEquals(List.of("timestamp_nanos of a DECIMAL: Spark floors the count, which may have a "
        + "fraction and pass a BIGINT, and no kernel floors a decimal's two words by a thousand"),
        reasons("timestamp_nanos(c)", Set.of()));
    assertEquals(List.of("the validity of unix_nanos, which Spark raises on past 21 digits: its "
        + "null test, coalesce or pick is left to the row engine (VARKA-675)"),
        reasons("unix_nanos(n9) IS NULL", Set.of()));
  }

  @Test
  @DisplayName("unix_nanos is a pair of words behind a guard, and declines on a host of two lanes")
  void unixNanos() {
    for (String sql : List.of("unix_nanos(n9)", "unix_nanos(n7)", "unix_nanos(z8)",
        "unix_nanos(n9) - unix_nanos(n7)", "unix_nanos(n9) > 1615716000000000000")) {
      assertEquals(List.of(), reasons(sql, Set.of()), sql);
      assertEquals(List.of(VarkaFamily.NANOS.offReason()),
          reasons(sql, Set.of(VarkaFamily.NANOS)), sql);
      assertTrue(guarded(sql), sql);
    }
    assertEquals(List.of(VarkaDecimalCompiler.TWO_LANE_READ_REASON),
        reasons("unix_nanos(n9)", new VarkaAdmission(Set.of(), true)));
  }

  @Test
  @DisplayName("a sum over a sum declines at once: compiling a chain of them doubled with each")
  void chains() {
    String chain = "n9";
    for (int n = 0; n < 40; n++) {
      chain = "timestampadd(NANOSECOND, i, " + chain + ")";
    }
    assertEquals(List.of("timestampadd of nanoseconds over another"), reasons(chain, Set.of()));
  }

  @Test
  @DisplayName("a host of two long lanes declines the guarded count, and not a narrower one")
  void twoLanes() {
    var host = new VarkaAdmission(Set.of(), true);
    assertEquals(List.of(VarkaNanosCompiler.TWO_LANE_NANOS_COUNT_REASON),
        reasons("timestampadd(NANOSECOND, l, n9)", host));
    assertEquals(List.of(), reasons("timestampadd(NANOSECOND, i, n9)", host));
    assertEquals(List.of(), reasons("timestampadd(NANOSECOND, 7, n9)", host));
  }

  @Test
  @DisplayName("a BIGINT count is guarded to the division's exact range, a narrower one is not")
  void guards() {
    assertTrue(guarded("timestampadd(NANOSECOND, l, n9)"));
    assertFalse(guarded("timestampadd(NANOSECOND, i, n9)"));
    assertFalse(guarded("timestampadd(NANOSECOND, s, n9)"));
  }

  private static boolean guarded(String sql) {
    return holdsGuard(VarkaExpressionCompiler.compile(entry(sql), COLUMNS,
        VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(0)).orElseThrow()
        .outputs().get(0));
  }

  private static boolean holdsGuard(VarkaVectorIR node) {
    return node instanceof GuardedRange
        || Arrays.stream(VarkaVectorIR.childrenOf(node))
            .anyMatch(VarkaNanosCountsSuite::holdsGuard);
  }
}
