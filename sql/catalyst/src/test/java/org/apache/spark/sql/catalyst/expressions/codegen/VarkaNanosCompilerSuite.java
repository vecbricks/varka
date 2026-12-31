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

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDerivedKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.NullValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.TimestampLTZNanosType;
import org.apache.spark.sql.types.TimestampNTZNanosType;
import org.apache.spark.unsafe.types.TimestampNanosVal;

/**
 * What {@link VarkaNanosCompiler} makes of a nanosecond timestamp: its two words, each a kernel
 * input of its own, and the forms that read the first word alone, which are held to be the
 * microsecond type's own kernels over it.
 */
@VarkaSuite
public final class VarkaNanosCompilerSuite {

  private static final DataType NTZ9 = new TimestampNTZNanosType(9);
  private static final DataType LTZ9 = new TimestampLTZNanosType(9);

  /** A bigint {@code l}, and {@code t} of {@code type}: the timestamp is child column 1. */
  private static Seq<Attribute> columns(DataType type) {
    return CollectionConverters.asScala(List.<Attribute>of(
        VarkaSqlResolve.column("l", DataTypes.LongType),
        VarkaSqlResolve.column("t", type))).toSeq();
  }

  private static Expression parse(String sql, Seq<Attribute> columns) {
    // A nanosecond type's name parses only with the preview flag on.
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
    return SQLConf.withExistingConf(conf, () -> VarkaSqlResolve.parse(sql, columns));
  }

  private static Seq<NamedExpression> entries(Seq<Attribute> columns, String... sql) {
    return CollectionConverters.asScala(List.of(sql).stream()
        .map(s -> VarkaSqlResolve.named(parse(s, columns), "o")).toList()).toSeq();
  }

  /** The kernel of {@code sql}, one entry each, over {@link #columns} of {@code type}. */
  private static CompiledVarkaProjection compiled(DataType type, String... sql) {
    var columns = columns(type);
    return VarkaExpressionCompiler.compile(entries(columns, sql), columns, VarkaMatrixRuns.BASE)
        .orElseThrow(() -> new AssertionError(List.of(sql) + " over " + type + " declines"));
  }

  /** Why {@code sql} declines under the switches {@code off}. */
  private static String reason(DataType type, String sql, Set<VarkaFamily> off) {
    var columns = columns(type);
    var declines = VarkaExpressionCompiler.declines(entries(columns, sql), columns,
        VarkaMatrixRuns.BASE, new VarkaAdmission(off, false));
    assertTrue(declines.containsKey(0), sql + " over " + type + " fused");
    return declines.get(0).reason();
  }

  private static DeclineSink sink(DataType type) {
    return new DeclineSink(columns(type), VarkaMatrixRuns.BASE);
  }

  @Test
  @DisplayName("a column's words are two inputs over one child column, the second a widened short")
  void wordsOfAColumn() {
    for (DataType type : List.of(NTZ9, LTZ9)) {
      var inputs = new VarkaSlotTable();
      // Another input first, so that a word numbered by its column would show.
      inputs.intern(7);
      var column = new BoundReference(1, type, true);
      var sink = sink(type);
      var want = new VarkaNanosCompiler.Parts(new ColumnRef(1, LaneType.LONG),
          new WidenLane(new ColumnRef(2, LaneType.SHORT), LaneType.LONG));
      assertEquals(Optional.of(want), VarkaNanosCompiler.parts(column, inputs, sink));
      var keys = List.of(7, VarkaDerivedInput.key(1, VarkaDerivedKind.NANOS_MICROS),
          VarkaDerivedInput.key(1, VarkaDerivedKind.NANOS_WITHIN_MICRO));
      assertEquals(keys, inputs.keys());
      // A second read takes no new input, and neither does a cast to more digits.
      assertEquals(Optional.of(want), VarkaNanosCompiler.parts(column, inputs, sink));
      assertEquals(keys, inputs.keys());
    }
  }

  @Test
  @DisplayName("a cast to more digits is the value itself, and one to fewer declines")
  void castsOfPrecision() {
    var from7 = new BoundReference(1, new TimestampNTZNanosType(7), true);
    var widened = new Cast(from7, NTZ9, scala.Option.empty(), EvalMode.ANSI());
    assertEquals(VarkaNanosCompiler.parts(from7, new VarkaSlotTable(), sink(NTZ9)),
        VarkaNanosCompiler.parts(widened, new VarkaSlotTable(), sink(NTZ9)));
    var why = reason(NTZ9, "CAST(CAST(t AS TIMESTAMP_NTZ(7)) AS DATE)", Set.of());
    assertTrue(why.endsWith(" is row 674's: not fused yet"), why);
  }

  @Test
  @DisplayName("a literal's words are two long literals, and a null's are two nulls")
  void wordsOfALiteral() {
    var inputs = new VarkaSlotTable();
    var sink = sink(LTZ9);
    var before = new Literal(TimestampNanosVal.fromParts(-1L, (short) 999), LTZ9);
    assertEquals(
        Optional.of(new VarkaNanosCompiler.Parts(
            new LiteralSlot(0, LaneType.LONG), new LiteralSlot(1, LaneType.LONG))),
        VarkaNanosCompiler.parts(before, inputs, sink));
    assertEquals(List.of(-1L, 999L), sink.longLiteralValues());
    var none = new NullValue(LaneType.LONG);
    assertEquals(Optional.of(new VarkaNanosCompiler.Parts(none, none)),
        VarkaNanosCompiler.parts(new Literal(null, LTZ9), inputs, sink));
    assertEquals(0, inputs.size());
  }

  @Test
  @DisplayName("the null tests, the casts and the fields are the microsecond type's kernels over "
      + "the first word, and read no second input")
  void firstWordForms() {
    for (boolean instant : List.of(false, true)) {
      DataType micros = instant ? DataTypes.TimestampType : DataTypes.TimestampNTZType;
      for (int precision = 7; precision <= 9; precision++) {
        DataType nanos = instant
            ? new TimestampLTZNanosType(precision) : new TimestampNTZNanosType(precision);
        for (String sql : List.of("t IS NULL", "t IS NOT NULL", "CAST(t AS DATE)", "hour(t)",
            "year(t)", "dayofweek(t)", "last_day(t)", "next_day(t, 'MONDAY')")) {
          String what = sql + " over " + nanos.sql();
          // The sum is there so that the timestamp is input 1.
          var twin = compiled(micros, "l + 1", sql);
          var form = compiled(nanos, "l + 1", sql);
          assertEquals(twin.outputs(), form.outputs(), what);
          assertEquals(twin.outputTypes(), form.outputTypes(), what);
          assertEquals(twin.inputOrdinals(), form.inputOrdinals(), what);
          assertEquals(twin.literals(), form.literals(), what);
          assertEquals(twin.longLiterals(), form.longLiterals(), what);
          assertEquals(twin.inputBounds(), form.inputBounds(), what);
          assertEquals(twin.zones(), form.zones(), what);
          assertEquals(List.of(new VarkaDerivedInput(1, 1, VarkaDerivedKind.NANOS_MICROS)),
              form.derivedInputs(), what);
          assertTrue(form.families().contains(VarkaFamily.NANOS), what);
        }
      }
    }
  }

  @Test
  @DisplayName("the cast to the microsecond type of the kind is the first word itself")
  void castToMicros() {
    for (DataType type : List.of(NTZ9, LTZ9)) {
      var cast = compiled(type,
          "CAST(t AS " + (type == NTZ9 ? "TIMESTAMP_NTZ" : "TIMESTAMP_LTZ") + ")");
      assertEquals(List.of(new ColumnRef(0, LaneType.LONG)), cast.outputs());
      assertEquals(List.of(1), cast.inputOrdinals());
      assertEquals(List.of(new VarkaDerivedInput(0, 1, VarkaDerivedKind.NANOS_MICROS)),
          cast.derivedInputs());
      assertEquals(List.of(), cast.zones());
    }
  }

  @Test
  @DisplayName("a cast to the other kind, and a choice of two values, decline naming their rows")
  void declinesByName() {
    for (var why : List.of(reason(NTZ9, "CAST(t AS TIMESTAMP)", Set.of()),
        reason(LTZ9, "CAST(t AS TIMESTAMP_NTZ)", Set.of()))) {
      assertTrue(why.endsWith(" is row 674's: not fused yet"), why);
    }
    assertEquals("Coalesce of a nanosecond timestamp is row 699's: not fused yet",
        reason(NTZ9, "CAST(coalesce(t, t) AS DATE)", Set.of()));
  }

  @Test
  @DisplayName("the family's switch covers every read, and the zone's the date of an instant")
  void switches() {
    for (String sql : List.of("t IS NULL", "CAST(t AS DATE)", "hour(t)", "year(t)")) {
      for (DataType type : List.of(NTZ9, LTZ9)) {
        assertEquals(VarkaFamily.NANOS.offReason(),
            reason(type, sql, Set.of(VarkaFamily.NANOS)), sql);
      }
    }
    assertEquals(VarkaFamily.ZONE.offReason(),
        reason(LTZ9, "CAST(t AS DATE)", Set.of(VarkaFamily.ZONE)));
  }
}
