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

package org.apache.spark.sql.catalyst.expressions.codegen.varka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.TimestampLTZNanosType;
import org.apache.spark.sql.types.TimestampNTZNanosType;
import org.apache.spark.unsafe.types.TimestampNanosVal;

/**
 * The choices between nanosecond timestamps, {@code if}, {@code CASE}, {@code nullif},
 * {@code nvl2}, {@code greatest} and {@code least}, against Spark's own evaluation: every triple of
 * the values below and a null, at two, four and eight long lanes. In a JVM of its own, for the
 * several species.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterNanosChoiceSuite {

  private static final int[] WIDTHS = {2, 4, 8};

  /** Forms over three columns: each choice alone, with a null arm, and inside another. */
  private static final List<String> FORMS = List.of(
      "if(t < t2, t2, t3)",
      "CASE WHEN t < t2 THEN t WHEN t2 < t3 THEN t2 ELSE t3 END",
      "CASE WHEN t > t2 THEN t3 END",
      "nullif(t, t2)",
      "nvl2(t, t2, t3)",
      "greatest(t, t2)",
      "least(t, t2)",
      "greatest(t, t2, t3)",
      "least(t, t2, t3)",
      "greatest(t, NULL, t2)",
      "if(t = t2, least(t2, t3), greatest(t, t3))",
      "greatest(if(t2 <=> t3, t, t2), t3)",
      "greatest(t, t2) < t3",
      "CAST(least(t, t2) AS TIMESTAMP_NTZ)",
      "nullif(t, t2) <=> t3");

  /** Both ends of a long and each side of the epoch, each with both ends of the second word. */
  private static List<TimestampNanosVal> values() {
    var values = new ArrayList<TimestampNanosVal>();
    for (long micros : new long[] {Long.MIN_VALUE, -1L, 0L, Long.MAX_VALUE}) {
      for (int nanos : new int[] {0, 1, 999}) {
        values.add(TimestampNanosVal.fromParts(micros, (short) nanos));
      }
    }
    return values;
  }

  /** Every triple of {@link #values}, and of a null, {@code null} here, where {@code nulls}. */
  private static List<TimestampNanosVal[]> triples(boolean nulls) {
    var values = values();
    if (nulls) {
      values.add(null);
    }
    var rows = new ArrayList<TimestampNanosVal[]>();
    for (TimestampNanosVal x : values) {
      for (TimestampNanosVal y : values) {
        for (TimestampNanosVal z : values) {
          rows.add(new TimestampNanosVal[] {x, y, z});
        }
      }
    }
    return rows;
  }

  private static Seq<Attribute> columns(DataType type) {
    return CollectionConverters.asScala(List.<Attribute>of(
        VarkaSqlResolve.column("t", type), VarkaSqlResolve.column("t2", type),
        VarkaSqlResolve.column("t3", type))).toSeq();
  }

  /** The kernel of one form at a lane count, and Spark's answers for its one or two roots. */
  private record Form(
      String sql, CompiledVarkaProjection plan, VarkaEmitOptions options, VarkaSparkOracle oracle)
      implements VarkaKernelChecks.SparkAnswers {

    static Form of(DataType type, String sql, int lanes) {
      SQLConf conf = SQLConf.get().clone();
      // A nanosecond type's name parses only with the preview flag on.
      conf.setConfString(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
      conf.setConfString(SQLConf.SESSION_LOCAL_TIMEZONE().key(), "UTC");
      var columns = columns(type);
      Expression e =
          SQLConf.withExistingConf(conf, () -> VarkaSqlResolve.parse(sql, columns));
      // The load of a short word names its species by the lane count, so the count is kept.
      var options = VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(lanes);
      var plan = VarkaExpressionCompiler.compile(CollectionConverters.asScala(
          List.of(VarkaSqlResolve.named(e, "o"))).toSeq(), columns, options)
          .orElseThrow(() -> new AssertionError(sql + " over " + type + " declines"));
      // A nanosecond timestamp is two roots, whose answers the oracle gives by turns.
      List<Expression> outputs = VarkaTypes.isNanos(e.dataType()) ? List.of(e, e) : List.of(e);
      assertEquals(outputs.size(), plan.outputs().size(), sql);
      return new Form(sql, plan, options,
          new VarkaSparkOracle(CollectionConverters.asScala(outputs).toSeq(), columns));
    }

    int inputs() {
      return plan.inputOrdinals().size();
    }

    /** What input {@code k} holds of a row: a word of its column's value, 0 for a null's. */
    long word(int k, TimestampNanosVal[] row) {
      TimestampNanosVal v = row[plan.inputOrdinals().get(k)];
      return v == null ? 0L
          : plan.derivedAt(k).orElseThrow().kind() == VarkaDerivedKind.NANOS_MICROS
              ? v.epochMicros : v.nanosWithinMicro;
    }

    boolean isNull(int k, TimestampNanosVal[] row) {
      return row[plan.inputOrdinals().get(k)] == null;
    }

    private VarkaSparkOracle.Answer spark(int output, TimestampNanosVal[] row) {
      var values = new ArrayList<Object>();
      for (TimestampNanosVal v : row) {
        values.add(v);
      }
      return oracle.answerInternal(output, CollectionConverters.asScala(values).toList());
    }

    /** The row of a kernel's inputs: a column of which it reads one word has 0 for the other. */
    private TimestampNanosVal[] row(long[] words, boolean[] isNull) {
      var micros = new long[3];
      var nanos = new short[3];
      var known = new boolean[3];
      for (int k = 0; k < words.length; k++) {
        int column = plan.inputOrdinals().get(k);
        known[column] = !isNull[k];
        if (plan.derivedAt(k).orElseThrow().kind() == VarkaDerivedKind.NANOS_MICROS) {
          micros[column] = words[k];
        } else if (!isNull[k]) {
          nanos[column] = (short) words[k];
        }
      }
      var row = new TimestampNanosVal[3];
      for (int c = 0; c < 3; c++) {
        row[c] = known[c] ? TimestampNanosVal.fromParts(micros[c], nanos[c]) : null;
      }
      return row;
    }

    @Override public VarkaKernelChecks.Answer answer(int output, long[] words, boolean[] isNull) {
      return switch (spark(output, row(words, isNull))) {
        case VarkaSparkOracle.Value v -> new VarkaKernelChecks.Answer.Value(v.v());
        case VarkaSparkOracle.Raised r -> new VarkaKernelChecks.Answer.Raised(r.e());
        default -> new VarkaKernelChecks.Answer.Null();
      };
    }

    @Override public String sql(int output) {
      return sql + ", output " + output;
    }

    long[] longs() {
      return plan.longLiterals().stream().mapToLong(Long::longValue).toArray();
    }

    int[] ints() {
      return plan.literals().stream().mapToInt(Integer::intValue).toArray();
    }

    void check(List<TimestampNanosVal[]> rows, int length) {
      var nulls = new boolean[inputs()][length];
      var data = new long[inputs()][length];
      for (int k = 0; k < inputs(); k++) {
        for (int i = 0; i < length; i++) {
          data[k][i] = word(k, rows.get(i));
          nulls[k][i] = isNull(k, rows.get(i));
        }
      }
      var emitted =
          VarkaEmitterFixtures.emit(plan.outputs(), inputs(), plan.numLiterals(), options);
      VarkaKernelChecks.runAndCompareMixed(sql + " at " + options.lanesOverride()
          + " long lanes, length " + length, emitted.className(), emitted.bytes(), plan.outputs(),
          inputs(), ints(), longs(), new VarkaKernelChecks.LongBatch(length, nulls, data, false),
          false, this);
    }

    /** How many of {@code rows} the tree {@code root} answers as Spark's output does not. */
    long wrong(VarkaVectorIR root, int output, List<TimestampNanosVal[]> rows) {
      return rows.stream().filter(row -> {
        var words = new long[inputs()];
        var isNull = new boolean[inputs()];
        for (int k = 0; k < inputs(); k++) {
          words[k] = word(k, row);
          isNull[k] = isNull(k, row);
        }
        OptionalLong want = spark(output, row) instanceof VarkaSparkOracle.Value v
            ? OptionalLong.of(v.v()) : OptionalLong.empty();
        return !want.equals(VarkaReference.mixedValue(root, words, isNull, ints(), longs()));
      }).count();
    }
  }

  @Test
  @DisplayName("each choice is Spark's for every triple of values, and with a null among them")
  void everyTriple() {
    var types = List.<DataType>of(new TimestampNTZNanosType(9), new TimestampLTZNanosType(9));
    for (boolean nulls : List.of(false, true)) {
      var rows = triples(nulls);
      for (DataType type : types) {
        for (String sql : FORMS) {
          for (int lanes : WIDTHS) {
            var form = Form.of(type, sql, lanes);
            form.check(rows, rows.size());
            // Rows past the last whole group of lanes at every width.
            form.check(rows, 7);
          }
        }
      }
    }
  }

  private static IfElse second(Form form) {
    return (IfElse) ((NarrowLane) form.plan.outputs().get(1)).child();
  }

  @Test
  @DisplayName("the triples tell a second word of the other operand, and a tie of first words "
      + "picked by the first operand")
  void plantedFaults() {
    var rows = triples(true);
    for (String pick : List.of("greatest", "least")) {
      var form = Form.of(new TimestampNTZNanosType(9), pick + "(t, t2)", 4);
      var micros = (IfElse) form.plan.outputs().get(0);
      var nanos = second(form);
      assertEquals(micros.cond(), nanos.cond());
      // t keeps its place by the comparison, or where t2 is null.
      var keeps = (Or) nanos.cond();
      var tie = new Or(new Compare(pick.equals("greatest") ? CompareOp.GE : CompareOp.LE,
          micros.thenNode(), micros.elseNode()), keeps.right());
      Map<VarkaVectorIR, Boolean> trees = new LinkedHashMap<>();
      trees.put(nanos, true);
      trees.put(new IfElse(nanos.cond(), nanos.elseNode(), nanos.thenNode()), false);
      trees.put(new IfElse(tie, nanos.thenNode(), nanos.elseNode()), false);
      trees.put(new IfElse(keeps.left(), nanos.thenNode(), nanos.elseNode()), false);
      trees.forEach((tree, right) ->
          assertEquals(right, form.wrong(tree, 1, rows) == 0, pick + ": " + tree));
    }
    var form = Form.of(new TimestampNTZNanosType(9), "if(t < t2, t2, t3)", 4);
    var nanos = second(form);
    assertEquals(0L, form.wrong(nanos, 1, rows));
    assertTrue(form.wrong(
        new IfElse(nanos.cond(), nanos.elseNode(), nanos.thenNode()), 1, rows) > 0);
  }
}
