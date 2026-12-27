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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.RuntimeReplaceable;
import org.apache.spark.sql.catalyst.expressions.TimeZoneAwareExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.parser.CatalystSqlParser$;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.internal.SQLConf$;
import org.apache.spark.sql.types.DataTypes;

/**
 * No {@code TIMESTAMP} form that reads the session time zone is computed as its
 * {@code TIMESTAMP_NTZ} twin. The two types are the same eight bytes on the long lane, so a
 * kernel built for a {@code TIMESTAMP_NTZ} form answers its {@code TIMESTAMP} twin right at UTC
 * and wrong in every zone with an offset, and no fallback catches a wrong answer.
 *
 * <p>Every coverage row over {@code ntz} or {@code ntz2} is given its twin, the same text over
 * {@code ts} and {@code ts2}, and both are resolved under {@code America/Los_Angeles}: under UTC
 * a kernel that read the zone would answer as the {@code TIMESTAMP_NTZ} kernel does. Whether a
 * twin reads the zone is asked of Spark, not listed by hand, so a later row that fuses a form
 * needs no edit here: a zone-reading twin that fuses rightly has a kernel that is not its row's.
 */
@VarkaSuite
public final class VarkaTimestampTwinSuite {

  /**
   * One row or its twin: its SQL, the name it is reported under, whether it is a filter's
   * conjunct, and its resolved tree.
   */
  private record Row(String sql, String censusName, boolean predicate, Expression expr) {}

  /**
   * What the compiler made of a row: present IR and families when it fused, else the reason.
   * Two outcomes are equal exactly when the row compiled to the same kernel or declined alike.
   */
  private record Outcome(
      Optional<String> kernel, List<VarkaFamily> families, Optional<String> reason) {}

  /**
   * A coverage row and its twin over a {@code TIMESTAMP}: the twin's text, and either its
   * resolved row or the message of the exception that its resolution threw.
   */
  private record Pair(Row row, String text, Optional<Row> twin, Optional<String> error) {}

  private static final VarkaEmitOptions OPTIONS = VarkaMatrixRuns.credited(VarkaMatrixRuns.BASE);

  private static final Pattern NTZ = Pattern.compile("\\bntz2?\\b");

  private static final Pattern TS = Pattern.compile("\\bts2?\\b");

  private static final SQLConf LA = new SQLConf();

  static {
    LA.setConfString("spark.sql.session.timeZone", "America/Los_Angeles");
  }

  // Read once for the class: JUnit builds an instance per test.
  private static Seq<Attribute> columns;
  private static List<Pair> pairs;

  /** Every coverage row's executable text, {@code sql} where it has no other. */
  private static List<String> executables;

  @BeforeAll
  static void readCoverage() throws IOException {
    String home = System.getProperty("spark.test.home", System.getenv("SPARK_HOME"));
    assertTrue(home != null, "spark.test.home or SPARK_HOME is not set.");
    JsonNode json = new ObjectMapper().readTree(
        Files.readString(Path.of(home, "sql", "varka", "coverage.json")));
    var attrs = new ArrayList<Attribute>();
    for (var c : json.get("columns").properties()) {
      attrs.add(VarkaSqlResolve.column(
          c.getKey(), CatalystSqlParser$.MODULE$.parseDataType(c.getValue().asText())));
    }
    for (String name : List.of("ts", "ts2")) {
      if (attrs.stream().noneMatch(a -> a.name().equals(name))) {
        attrs.add(VarkaSqlResolve.column(name, DataTypes.TimestampType));
      }
    }
    columns = CollectionConverters.asScala(List.<Attribute>copyOf(attrs)).toSeq();
    var texts = new ArrayList<String>();
    var read = new ArrayList<Pair>();
    for (JsonNode row : json.get("expressions")) {
      String sql = row.get("executable").asText();
      if (sql.isEmpty()) {
        sql = row.get("sql").asText();
      }
      texts.add(sql);
      if (!NTZ.matcher(sql).find()) {
        continue;
      }
      boolean predicate = "predicate".equals(row.get("form").asText());
      read.add(pair(sql, row.get("sql").asText(), predicate));
    }
    executables = List.copyOf(texts);
    pairs = List.copyOf(read);
  }

  private static Pair pair(String sql, String censusName, boolean predicate) {
    var original = new Row(sql, censusName, predicate, resolve(sql));
    String text = sql.replaceAll("\\bntz2\\b", "ts2").replaceAll("\\bntz\\b", "ts")
        .replace("TIMESTAMP_NTZ", "TIMESTAMP");
    try {
      var twin = new Row(text, text, predicate, resolve(text));
      return new Pair(original, text, Optional.of(twin), Optional.empty());
    } catch (Exception e) {
      return new Pair(original, text, Optional.empty(), Optional.of(String.valueOf(e)));
    }
  }

  private static Expression resolve(String sql) {
    return SQLConf$.MODULE$.withExistingConf(LA, () -> VarkaSqlResolve.parse(sql, columns));
  }

  /**
   * Whether {@code e} reads the session time zone over a {@code TIMESTAMP}: it, or a node under
   * it, has a {@code TIMESTAMP} operand or result and is one Spark gives a time zone to. A cast
   * is given one whether it needs it or not, so it is asked whether it does.
   */
  private static boolean readsZone(Expression e) {
    if (e instanceof RuntimeReplaceable r && readsZone(r.replacement())) {
      return true;
    }
    boolean zoned = VarkaTypes.isLtz(e.dataType());
    var children = CollectionConverters.asJava(e.children());
    for (Expression child : children) {
      zoned |= VarkaTypes.isLtz(child.dataType());
    }
    boolean aware = e instanceof TimeZoneAwareExpression
        && !(e instanceof Cast c && !c.needsTimeZone());
    if (zoned && aware) {
      return true;
    }
    for (Expression child : children) {
      if (readsZone(child)) {
        return true;
      }
    }
    return false;
  }

  private static Outcome compile(Row row, Set<VarkaFamily> off, Seq<Attribute> columns) {
    if (row.predicate()) {
      var explained =
          VarkaExpressionCompiler.explainAndCompilePredicate(row.expr(), columns, OPTIONS,
              new VarkaAdmission(off, false));
      if (explained.compiled().isPresent()
          && explained.compiled().get().residualConjuncts().isEmpty()) {
        CompiledVarkaProjection fused = explained.compiled().get().fused();
        return new Outcome(Optional.of(fused.outputs().toString()), fused.families(),
            Optional.empty());
      }
      return new Outcome(Optional.empty(), List.of(), explained.specs().stream()
          .flatMap(s -> s.decline().stream()).map(VarkaDecline::reason).findFirst());
    }
    Seq<NamedExpression> entries = CollectionConverters.asScala(
        List.of(VarkaSqlResolve.named(row.expr(), "o"))).toSeq();
    Optional<CompiledVarkaProjection> fused =
        VarkaExpressionCompiler.compilePartial(entries, columns, OPTIONS,
            new VarkaAdmission(off, false))
            .filter(p -> p.specs().get(0) instanceof VarkaOutputSpec.FusedOutput)
            .map(PartialVarkaProjection::fused);
    if (fused.isPresent()) {
      return new Outcome(Optional.of(fused.get().outputs().toString()), fused.get().families(),
          Optional.empty());
    }
    return new Outcome(Optional.empty(), List.of(), Optional.ofNullable(
        VarkaExpressionCompiler.declines(entries, columns, OPTIONS,
            new VarkaAdmission(off, false)).get(0))
        .map(VarkaDecline::reason));
  }

  private static Outcome compile(Row row) {
    return compile(row, Set.of(), columns);
  }

  @Test
  @DisplayName("every TIMESTAMP_NTZ coverage row has a twin over a TIMESTAMP that Spark analyses")
  void everyRowHasATwin() {
    assertTrue(pairs.size() >= 70, pairs.size() + " TIMESTAMP_NTZ coverage rows read");
    var broken = new ArrayList<String>();
    for (Pair p : pairs) {
      if (NTZ.matcher(p.text()).find() || !TS.matcher(p.text()).find()) {
        broken.add("`" + p.row().sql() + "` has the twin `" + p.text() + "`");
      }
      p.error().ifPresent(error -> broken.add("`" + p.text() + "` does not resolve: " + error));
    }
    assertEquals(List.of(), broken);
  }

  @Test
  @DisplayName("a twin that reads the session time zone is never computed as its "
      + "TIMESTAMP_NTZ row")
  void zoneReadingTwinsAreNotTheirRows() {
    var broken = new ArrayList<String>();
    for (Pair p : pairs) {
      if (p.twin().isPresent() && readsZone(p.twin().get().expr())) {
        Optional<String> twin = compile(p.twin().get()).kernel();
        if (twin.isPresent() && twin.equals(compile(p.row()).kernel())) {
          broken.add("`" + p.text() + "` is computed as `" + p.row().sql() + "`: " + twin.get());
        }
      }
    }
    assertEquals(List.of(), broken);
  }

  @Test
  @DisplayName("a twin never declines as unsupported")
  void noTwinIsUnsupported() {
    var broken = new ArrayList<String>();
    for (Pair p : pairs) {
      if (p.twin().isPresent()) {
        Optional<String> reason = compile(p.twin().get()).reason();
        if (reason.filter(r -> r.equals("unsupported expression")
            || r.equals("unsupported predicate")).isPresent()) {
          broken.add("`" + p.text() + "`: " + reason.get());
        }
      }
    }
    assertEquals(List.of(), broken);
  }

  @Test
  @DisplayName("a twin that reads no time zone and is a coverage row fuses to the kernel of its "
      + "TIMESTAMP_NTZ row")
  void zoneFreeTwinsFuseAsTheirRows() {
    var broken = new ArrayList<String>();
    int judged = 0;
    for (Pair p : pairs) {
      if (p.twin().isEmpty() || !executables.contains(p.text())
          || readsZone(p.twin().get().expr())) {
        continue;
      }
      judged++;
      Outcome twin = compile(p.twin().get());
      if (twin.kernel().isEmpty() || !twin.kernel().equals(compile(p.row()).kernel())) {
        broken.add("`" + p.text() + "` is " + twin + ", not the kernel of `" + p.row().sql() + "`");
      }
    }
    assertEquals(List.of(), broken);
    assertTrue(judged >= 15, judged + " zone-free twins are coverage rows");
  }
}
