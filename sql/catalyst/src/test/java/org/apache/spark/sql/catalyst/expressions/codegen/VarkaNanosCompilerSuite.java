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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Coalesce;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.MakeTimestampLTZNanos;
import org.apache.spark.sql.catalyst.expressions.MakeTimestampNTZNanos;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDerivedKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.NullValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.TimeType;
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

  /**
   * The configuration under test with the long lanes counted: the short word of a written value is
   * widened by a load that names its species, and an entry without a lane count declines.
   */
  private static final VarkaEmitOptions COUNTED =
      VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(0);

  /** A bigint {@code l}, and {@code t} and {@code t2} of {@code type}: child columns 1 and 2. */
  private static Seq<Attribute> columns(DataType type) {
    return CollectionConverters.asScala(List.<Attribute>of(
        VarkaSqlResolve.column("l", DataTypes.LongType),
        VarkaSqlResolve.column("t", type), VarkaSqlResolve.column("t2", type))).toSeq();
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
    return compiled(VarkaMatrixRuns.BASE, type, sql);
  }

  private static CompiledVarkaProjection compiled(VarkaEmitOptions options, DataType type,
      String... sql) {
    var columns = columns(type);
    return VarkaExpressionCompiler.compile(entries(columns, sql), columns, options)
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
      assertEquals(Optional.of(want),
          VarkaNanosCompiler.parts(column, inputs, new VarkaSlotTable(), sink));
      var keys = List.of(7, VarkaDerivedInput.key(1, VarkaDerivedKind.NANOS_MICROS),
          VarkaDerivedInput.key(1, VarkaDerivedKind.NANOS_WITHIN_MICRO));
      assertEquals(keys, inputs.keys());
      // A second read takes no new input, and neither does a cast to more digits.
      assertEquals(Optional.of(want),
          VarkaNanosCompiler.parts(column, inputs, new VarkaSlotTable(), sink));
      assertEquals(keys, inputs.keys());
    }
  }

  @Test
  @DisplayName("a cast to more digits is the value itself, and one to fewer floors the second word")
  void castsOfPrecision() {
    for (int from = 7; from <= 9; from++) {
      for (int to = 7; to <= 9; to++) {
        var type = new TimestampNTZNanosType(from);
        var column = new BoundReference(1, type, true);
        var cast = new Cast(column, new TimestampNTZNanosType(to), Option.empty(), EvalMode.ANSI());
        var sink = sink(type);
        var read = VarkaNanosCompiler.parts(
            column, new VarkaSlotTable(), new VarkaSlotTable(), sink).orElseThrow();
        var made = VarkaNanosCompiler.parts(
            cast, new VarkaSlotTable(), new VarkaSlotTable(), sink).orElseThrow();
        assertEquals(read.micros(), made.micros());
        assertEquals(VarkaNanosCompiler.floored(read.nanos(), from, to, sink), made.nanos());
        assertEquals(from <= to, made.nanos().equals(read.nanos()), from + " to " + to);
      }
    }
  }

  @Test
  @DisplayName("a value made of another type is the microsecond cast, and a 0 null where it is")
  void madeValues() {
    for (boolean instant : List.of(false, true)) {
      DataType nanos = instant ? LTZ9 : NTZ9;
      String to = instant ? "TIMESTAMP_LTZ" : "TIMESTAMP_NTZ";
      for (DataType from : List.of(DataTypes.DateType, DataTypes.TimestampNTZType,
          DataTypes.TimestampType)) {
        String what = from.sql() + " to " + to;
        var form = compiled(from, "CAST(t AS " + to + "(9))");
        assertEquals(List.of(nanos, DataTypes.ShortType), form.outputTypes(), what);
        var micros = form.outputs().get(0);
        if (from.equals(DataTypes.DateType) || (instant && !VarkaTypes.isLtz(from))) {
          assertEquals(compiled(from, "CAST(t AS " + to + ")").outputs().get(0), micros, what);
        }
        var zero = new LiteralSlot(form.longLiterals().indexOf(0L), LaneType.LONG);
        assertEquals(new NarrowLane(new BitOp(BitOpKind.AND, micros, zero), LaneType.SHORT),
            form.outputs().get(1), what);
        boolean zoned = instant != VarkaTypes.isLtz(from)
            && (instant || !from.equals(DataTypes.DateType));
        assertEquals(zoned ? 1 : 0, form.zones().size(), what);
      }
    }
  }

  @Test
  @DisplayName("a computed date's words share its calendar work, the guard on its column included")
  void wordsShareAComputedDate() {
    var form = compiled(DataTypes.DateType, "CAST(last_day(t) AS TIMESTAMP_NTZ(9))");
    var zero = new LiteralSlot(form.longLiterals().indexOf(0L), LaneType.LONG);
    assertEquals(new NarrowLane(new BitOp(BitOpKind.AND, form.outputs().get(0), zero),
        LaneType.SHORT), form.outputs().get(1));
  }

  @Test
  @DisplayName("a cast between the kinds is the microsecond one and the floored second word")
  void castsBetweenKinds() {
    for (DataType from : List.of(NTZ9, LTZ9)) {
      String to = from == NTZ9 ? "TIMESTAMP_LTZ" : "TIMESTAMP_NTZ";
      var form = compiled(COUNTED, from, "CAST(t AS " + to + "(8))");
      assertEquals(compiled(COUNTED, from, "CAST(t AS " + to + ")").outputs().get(0),
          form.outputs().get(0));
      assertEquals(1, form.zones().size());
      assertTrue(form.longLiterals().contains(205L));
    }
  }

  @Test
  @DisplayName("a cast from TIME is made of the query's date, and keeps the time's last digits")
  void castsFromTime() {
    var date = new Literal(20000, DataTypes.DateType);
    for (int digits = 6; digits <= 9; digits++) {
      var time = new TimeType(digits);
      var columns = columns(time);
      for (Expression made : List.<Expression>of(
          new MakeTimestampNTZNanos(date, columns.apply(1), 9),
          new MakeTimestampLTZNanos(date, columns.apply(1), 9, Option.apply("Asia/Kolkata")))) {
        var entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(made, "o"))).toSeq();
        var form = VarkaExpressionCompiler.compile(entry, columns, COUNTED).orElseThrow();
        assertEquals(List.of(made.dataType(), DataTypes.ShortType), form.outputTypes());
        var nanos = ((NarrowLane) form.outputs().get(1)).child();
        // Up to 6 digits there is nothing past the microsecond.
        assertEquals(digits > 6, nanos instanceof IntArith, made + " of " + time);
        assertEquals(digits <= 6, nanos instanceof BitOp, made + " of " + time);
      }
    }
  }

  @Test
  @DisplayName("a cast from a string says that it is out")
  void stringsAreOut() {
    var why = reason(DataTypes.StringType, "CAST(t AS TIMESTAMP_NTZ(9))", Set.of());
    assertTrue(why.contains("a STRING side is out"), why);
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
        VarkaNanosCompiler.parts(before, inputs, new VarkaSlotTable(), sink));
    assertEquals(List.of(-1L, 999L), sink.longLiteralValues());
    var none = new NullValue(LaneType.LONG);
    assertEquals(Optional.of(new VarkaNanosCompiler.Parts(none, none)),
        VarkaNanosCompiler.parts(new Literal(null, LTZ9), inputs, new VarkaSlotTable(), sink));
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
  @DisplayName("a choice of two values declines naming its row")
  void declinesByName() {
    assertEquals("Greatest of a nanosecond timestamp is row 699's: not fused yet",
        reason(NTZ9, "CAST(greatest(t, t2) AS DATE)", Set.of()));
  }

  @Test
  @DisplayName("coalesce, ifnull and nvl are two roots, each word picked by one null test")
  void coalesceIsTwoRoots() {
    for (DataType type : List.of(NTZ9, LTZ9)) {
      for (String sql : List.of("coalesce(t, t2)", "ifnull(t, t2)", "nvl(t, t2)")) {
        // Between two sums, so that an output numbered by its entry would show.
        var form = compiled(COUNTED, type, "l + 1", sql, "l + 2");
        var first = new ColumnRef(1, LaneType.LONG);
        var known = new IsNotNull(first);
        var micros = new IfElse(known, first, new ColumnRef(2, LaneType.LONG));
        var nanos = new IfElse(known,
            new WidenLane(new ColumnRef(3, LaneType.SHORT), LaneType.LONG),
            new WidenLane(new ColumnRef(4, LaneType.SHORT), LaneType.LONG));
        assertEquals(List.of(micros, new NarrowLane(nanos, LaneType.SHORT)),
            form.outputs().subList(1, 3), sql);
        assertEquals(
            List.of(DataTypes.LongType, type, DataTypes.ShortType, DataTypes.LongType),
            form.outputTypes(), sql);
        assertEquals(List.of(0, 1, 2, 1, 2), form.inputOrdinals(), sql);
        var columns = columns(type);
        var specs = VarkaExpressionCompiler.compilePartial(
            entries(columns, "l + 1", sql, "l + 2"), columns, COUNTED)
            .orElseThrow().specs();
        assertEquals(List.of(new VarkaOutputSpec.FusedOutput(0),
            new VarkaOutputSpec.FusedOutput(1), new VarkaOutputSpec.FusedOutput(3)), specs, sql);
      }
      assertEquals(VarkaFamily.CONDITION.offReason(),
          reason(type, "coalesce(t, t2)", Set.of(VarkaFamily.CONDITION)));
      assertEquals(VarkaFamily.NANOS.offReason(),
          reason(type, "coalesce(t, t2)", Set.of(VarkaFamily.NANOS)));
    }
  }

  @Test
  @DisplayName("a date of a coalesce is the microsecond type's kernel, and reads no second word")
  void dateOfCoalesce() {
    var twin = compiled(DataTypes.TimestampNTZType, "CAST(coalesce(t, t2) AS DATE)");
    var form = compiled(NTZ9, "CAST(coalesce(t, t2) AS DATE)");
    assertEquals(twin.outputs(), form.outputs());
    assertEquals(twin.inputOrdinals(), form.inputOrdinals());
  }

  @Test
  @DisplayName("an entry whose second word alone is over a budget is left whole to the row path")
  void bothWordsOrNeither() {
    int secondAlone = 0;
    for (int depth = 2; depth <= 8; depth++) {
      var options = COUNTED.withMaxChainDepth(depth);
      var micros = columns(DataTypes.TimestampNTZType);
      boolean first = VarkaExpressionCompiler.compile(
          entries(micros, "coalesce(t, t2)"), micros, options).isPresent();
      var columns = columns(NTZ9);
      var pair = VarkaExpressionCompiler.compile(
          entries(columns, "coalesce(t, t2)"), columns, options);
      pair.ifPresent(p -> assertEquals(2, p.outputs().size()));
      if (first && pair.isEmpty()) {
        secondAlone++;
      }
    }
    assertTrue(secondAlone > 0, "no depth admits the first word and refuses the second");
  }

  @Test
  @DisplayName("an entry past the driver's size is residual whole, whichever word is over")
  void sizeDeclineTakesBothWords() {
    var columns = columns(NTZ9);
    var many = new ArrayList<NamedExpression>();
    for (int k = 0; k < 150; k++) {
      var other = new Literal(TimestampNanosVal.fromParts(k, (short) 1), NTZ9);
      many.add(VarkaSqlResolve.named(new Coalesce(CollectionConverters.asScala(
          List.<Expression>of(columns.apply(1), other)).toSeq()), "o"));
    }
    // One kernel of the unrolled driver, whose size grows with every output.
    var partial = VarkaExpressionCompiler.compilePartial(CollectionConverters.asScala(many).toSeq(),
        columns, COUNTED.withDriverOutputTable(false).withSeveralKernels(false)).orElseThrow();
    int fused = partial.fused().outputs().size() / 2;
    assertTrue(fused > 0 && fused < many.size(), fused + " entries fused");
    assertEquals(2 * fused, partial.fused().outputs().size());
    for (int k = 0; k < many.size(); k++) {
      assertEquals(k < fused ? new VarkaOutputSpec.FusedOutput(2 * k) : VarkaOutputSpec.RESIDUAL,
          partial.specs().get(k), "entry " + k);
      assertEquals(k >= fused, partial.declines().containsKey(k), "entry " + k);
    }
  }

  @Test
  @DisplayName("without a long lane count the entry declines whole, and its date still fuses")
  void uncountedLanes() {
    var options = COUNTED.withValidityByWidth(false);
    var columns = columns(NTZ9);
    var declines = VarkaExpressionCompiler.declines(
        entries(columns, "coalesce(t, t2)", "CAST(coalesce(t, t2) AS DATE)"), columns, options,
        new VarkaAdmission(Set.of(), false));
    assertEquals(Set.of(0), declines.keySet());
    var why = declines.get(0).reason();
    assertTrue(why.startsWith(VarkaKernelPlan.NO_BAKED_LONG_LANES), why);
  }

  @Test
  @DisplayName("a compiled projection refuses a nanosecond timestamp without its second output")
  void pairIsChecked() {
    var micros = new ColumnRef(0, LaneType.LONG);
    assertThrows(IllegalArgumentException.class, () -> new CompiledVarkaProjection(
        List.of(micros), List.of(NTZ9), List.of(0), List.of(), List.of(), List.of(), List.of(),
        List.of(), List.of()));
    assertThrows(IllegalArgumentException.class, () -> new CompiledVarkaProjection(
        List.of(micros, micros), List.of(NTZ9, DataTypes.LongType), List.of(0), List.of(),
        List.of(), List.of(), List.of(), List.of(), List.of()));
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
