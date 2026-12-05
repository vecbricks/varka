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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan.Kind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan.Refusal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BoolOutput;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DecimalWord;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;
import org.apache.spark.sql.types.DecimalType;

/**
 * The compiler's refusal of a condition in a kernel driven at a 64-bit lane, long or
 * {@code DOUBLE}, and of a boolean output over a decimal column (VARKA-596), on an x86 host
 * whose 64-bit species have two lanes (VARKA-503). The host is
 * one fact, passed in here, so both answers are checked on any
 * machine. What this JVM's fact is, under flags that make it the two-lane host and a four-lane
 * one, is checked in JVMs of their own by sql/core's {@code VarkaTwoLaneHost128Suite} and
 * {@code VarkaTwoLaneHost256Suite}, with the session's default beside it.
 */
@VarkaSuite
public final class VarkaTwoLaneConditionSuite {

  private static final ColumnRef L = new ColumnRef(0, LaneType.LONG);
  private static final ColumnRef L2 = new ColumnRef(1, LaneType.LONG);
  private static final ColumnRef I = new ColumnRef(2, LaneType.INT);
  private static final ColumnRef I2 = new ColumnRef(3, LaneType.INT);
  private static final ColumnRef X = new ColumnRef(4, LaneType.DOUBLE);
  private static final ColumnRef X2 = new ColumnRef(5, LaneType.DOUBLE);
  private static final ColumnRef F = new ColumnRef(6, LaneType.FLOAT);
  private static final ColumnRef F2 = new ColumnRef(7, LaneType.FLOAT);

  /** VarkaDecimalCompiler.TWO_LANE_WIDE_REASON, a constant of a class this package cannot see. */
  private static final String TWO_LANE_WIDE_REASON = "a decimal rescale, checked sum or product "
      + "past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is "
      + "loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, "
      + "VARKA-698)";

  private static Optional<Refusal> admit(VarkaVectorIR root, boolean twoLaneHost) {
    // These are the defaults' refusals: under decimalIntLane the int arm narrows a literal-free
    // decimal condition before the two-lane refusal reads its lane, so pin the flag off.
    return VarkaKernelPlan.admit(List.of(root),
        VarkaMatrixRuns.BASE.toBuilder().decimalIntLane(false).build(), twoLaneHost);
  }

  @Test
  @DisplayName("the host test is x86 at two long lanes or fewer, and nowhere else")
  void hostTest() {
    for (String arch : List.of("amd64", "x86_64")) { // arch-list: ok, the os.arch names pinned
      var x86 = new VarkaHostIsa.Reading(arch, "", "unread", 0);
      // One lane is -XX:MaxVectorSize=8, where C2 lowers no mask either.
      assertTrue(VarkaKernelPlan.twoLaneMasksFallBack(x86, 1), arch);
      assertTrue(VarkaKernelPlan.twoLaneMasksFallBack(x86, 2), arch);
      assertFalse(VarkaKernelPlan.twoLaneMasksFallBack(x86, 4), arch);
      assertFalse(VarkaKernelPlan.twoLaneMasksFallBack(x86, 8), arch);
    }
    // aarch64: two-lane masks are lowered there.
    var arm = new VarkaHostIsa.Reading("aarch64", "fp, asimd", null, 128);
    assertFalse(VarkaKernelPlan.twoLaneMasksFallBack(arm, 1));
    assertFalse(VarkaKernelPlan.twoLaneMasksFallBack(arm, 2));
    // The reading's form takes the architecture from the reading, whatever its feature list,
    // and the lanes from this JVM's long species.
    boolean fewLanes = Lane.LONG.preferredLanes <= 2;
    for (String arch : List.of("amd64", "x86_64")) { // arch-list: ok, the os.arch names pinned
      assertEquals(fewLanes, VarkaKernelPlan.twoLaneMasksFallBack(
          new VarkaHostIsa.Reading(arch, "", "unread", 0)), arch);
    }
    assertFalse(VarkaKernelPlan.twoLaneMasksFallBack(arm));
  }

  @Test
  @DisplayName("a long condition root is refused on the two-lane host and admitted elsewhere")
  void longCondition() {
    var lt = new Compare(CompareOp.LT, L, L2);
    Optional<Refusal> refused = admit(lt, true);
    assertTrue(refused.isPresent());
    assertEquals(Kind.TWO_LANE_CONDITION, refused.get().kind());
    assertEquals(VarkaKernelPlan.TWO_LANE_CONDITION_REASON, refused.get().reason());
    assertTrue(admit(lt, false).isEmpty());
    // A conversion to the long lane makes the condition a long one: `i < l`.
    assertTrue(admit(new Compare(CompareOp.LT, new WidenLane(I, LaneType.LONG), L), true)
        .isPresent());
  }

  @Test
  @DisplayName("a DOUBLE condition root is refused on the two-lane host and admitted elsewhere, "
      + "a FLOAT one admitted on both")
  void doubleCondition() {
    // x86.ad's refusal at vlen == 2 does not depend on the element type, so a DOUBLE kernel at
    // 128 bits makes its masks as the Java fallback just as a long one does.
    var lt = new Compare(CompareOp.LT, X, X2);
    assertEquals(LaneType.DOUBLE, VarkaKernelPlan.of(List.of(lt), VarkaMatrixRuns.BASE).drive());
    Optional<Refusal> refused = admit(lt, true);
    assertTrue(refused.isPresent());
    assertEquals(Kind.TWO_LANE_CONDITION, refused.get().kind());
    assertTrue(admit(lt, false).isEmpty());
    // The null test Spark infers beside a comparison of a nullable double column.
    assertTrue(admit(new IsNotNull(X), true).isPresent());
    assertTrue(admit(new IsNotNull(X), false).isEmpty());
    // FLOAT has 32-bit lanes, four of them where a 64-bit species has two.
    assertTrue(admit(new Compare(CompareOp.LT, F, F2), true).isEmpty());
  }

  @Test
  @DisplayName("an int condition and a long value root are admitted on the two-lane host")
  void notRefused() {
    assertTrue(admit(new Compare(CompareOp.LT, I, I2), true).isEmpty());
    // The blends make long masks too, and still beat the row path at two lanes.
    assertTrue(admit(new IfElse(new Compare(CompareOp.LT, L, L2), L, L2), true).isEmpty());
    assertTrue(admit(new Greatest(L, L2), true).isEmpty());
  }

  @Test
  @DisplayName("a boolean output over a decimal column is refused on the two-lane host and "
      + "admitted elsewhere, one over BIGINT or DOUBLE columns admitted on both")
  void decimalBooleanOutput() {
    // `d9 < d9b` on the long lane and `d38 < d38b` over the lane pair's words, as values.
    var d9 = new DecimalColumn(0, LaneType.LONG, 9);
    var d9b = new DecimalColumn(1, LaneType.LONG, 9);
    var d38 = new DecimalWord(2, Word.LOW, 38);
    var d38b = new DecimalWord(3, Word.LOW, 38);
    var pair = DecimalWords.compare(CompareOp.LT, d38, new DecimalWord(2, Word.HIGH, 38), d38b,
        new DecimalWord(3, Word.HIGH, 38));
    for (VarkaVectorIR value : List.of(new BoolOutput(new Compare(CompareOp.LT, d9, d9b)),
        new BoolOutput(pair))) {
      Optional<Refusal> refused = admit(value, true);
      assertTrue(refused.isPresent(), value.toString());
      assertEquals(Kind.TWO_LANE_CONDITION, refused.get().kind());
      assertEquals(VarkaKernelPlan.TWO_LANE_DECIMAL_VALUE_REASON, refused.get().reason());
      assertTrue(admit(value, false).isEmpty(), value.toString());
    }
    // Their loads are one plain vector: at two lanes BIGINT beat the row path and DOUBLE tied.
    assertTrue(admit(new BoolOutput(new Compare(CompareOp.LT, L, L2)), true).isEmpty());
    assertTrue(admit(new BoolOutput(new Compare(CompareOp.LT, X, X2)), true).isEmpty());
    // A decimal value that is not a condition is not this refusal's.
    assertTrue(admit(new Greatest(d9, d9b), true).isEmpty());
  }

  @Test
  @DisplayName("an int condition in a kernel driven at the long lane is refused on the two-lane "
      + "host and admitted elsewhere")
  void intConditionOverLongRead() {
    // `CAST(l AS INT) < i`: the compare is at the int lane, but the kernel reads a long column
    // and is driven at the long lane, whose own masks - the narrowing's range guard among them -
    // run the Java fallback at two lanes.
    var narrowed = new Compare(CompareOp.LT, new NarrowLane(L), I);
    assertEquals(LaneType.LONG, VarkaKernelPlan.of(List.of(narrowed), VarkaMatrixRuns.BASE)
        .drive());
    assertTrue(admit(narrowed, true).isPresent());
    assertTrue(admit(narrowed, false).isEmpty());
    // A test over a long compare's known-ness is a long condition: `(l < l2) IS NOT NULL`.
    assertTrue(admit(new IsNotNull(new Compare(CompareOp.LT, L, L2)), true).isPresent());
  }

  @Test
  @DisplayName("the null test Spark infers for a nullable long column is refused on the two-lane "
      + "host")
  void inferredNullTest() {
    // `isnotnull(l)`, which the optimizer adds beside every comparison of a nullable bigint,
    // TIME, interval or short decimal: with it refused too, a filter over such columns alone
    // has no conjunct left to fuse there.
    assertTrue(admit(new IsNotNull(L), true).isPresent());
    assertTrue(admit(new IsNotNull(L), false).isEmpty());
  }

  @Test
  @DisplayName("the plan itself never refuses for the host, so the emitter still emits")
  void planIsPure() {
    var lt = new Compare(CompareOp.LT, L, L2);
    assertTrue(VarkaKernelPlan.of(List.of(lt), VarkaMatrixRuns.BASE).refusal().isEmpty());
  }

  @Test
  @DisplayName("a decimal output of the lane pair is refused on the two-lane host and admitted "
      + "elsewhere: its store's interleaves are the Java fallback there")
  void decimalPairOutput() {
    var lo = new DecimalWord(0, Word.LOW, 38);
    var hi = new DecimalWord(0, Word.HIGH, 38);
    var negated = new VarkaVectorIR.InterleaveDecimal(DecimalWords.negatedLow(lo), hi);
    Optional<Refusal> refused = admit(negated, true);
    assertTrue(refused.isPresent(), negated.toString());
    assertEquals(Kind.TWO_LANE_CONDITION, refused.get().kind());
    assertEquals(VarkaKernelPlan.TWO_LANE_DECIMAL_PAIR_OUTPUT_REASON, refused.get().reason());
    assertTrue(admit(negated, false).isEmpty(), negated.toString());
    // A sum of two BIGINTs under coercion's cast (VARKA-360) reads no decimal slot, and its
    // store is the pair's all the same, so it is refused by its root.
    var sum = new VarkaVectorIR.InterleaveDecimal(
        new VarkaVectorIR.IntArith(VarkaVectorIR.IntOp.ADD, VarkaVectorIR.Overflow.WRAP, L, L2),
        new VarkaVectorIR.IntArith(VarkaVectorIR.IntOp.ADD, VarkaVectorIR.Overflow.WRAP, L2, L));
    assertEquals(VarkaKernelPlan.TWO_LANE_DECIMAL_PAIR_OUTPUT_REASON,
        admit(sum, true).orElseThrow().reason());
    assertTrue(admit(sum, false).isEmpty(), sum.toString());
  }

  @Test
  @DisplayName("a decimal rescale into the pair declines in the compiler on the two-lane "
      + "admission, as a value and as a decimal condition under a value root, and fuses elsewhere")
  void wideRescaleDeclinesAtTwoLanes() {
    // CAST(a - b < a AS INT) is a value root over a decimal condition, which hostRefusal does not
    // refuse, so the rescale's arm declines itself (VARKA-360.md 11.3 decision 4).
    List<Attribute> columns = List.of(VarkaSqlResolve.column("a", new DecimalType(20, 2)),
        VarkaSqlResolve.column("b", new DecimalType(20, 4)));
    var cols = CollectionConverters.asScala(columns).toSeq();
    for (String sql : List.of("a - b", "CAST(a - b < a AS INT)")) {
      var entries = CollectionConverters.asScala(
          List.of(VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, cols), "c"))).toSeq();
      var declines = VarkaExpressionCompiler.declines(entries, cols, VarkaMatrixRuns.BASE,
          new VarkaAdmission(Set.of(), true));
      assertEquals(1, declines.size(), sql);
      assertEquals(TWO_LANE_WIDE_REASON, declines.get(declines.firstKey()).reason(), sql);
      assertTrue(VarkaExpressionCompiler.compile(entries, cols, VarkaDecimalPairSuite.DEEP)
          .isPresent(), sql);
    }
  }

  @Test
  @DisplayName("a decimal sum capped at 38 digits declines in the compiler on the two-lane "
      + "admission: its check is a 64-bit condition over the pair")
  void cappedSumDeclinesAtTwoLanes() {
    var t = new DecimalType(38, 2);
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", t), VarkaSqlResolve.column("b", t));
    var cols = CollectionConverters.asScala(columns).toSeq();
    var entries = CollectionConverters.asScala(
        List.of(VarkaSqlResolve.named(VarkaSqlResolve.parse("a + b", cols), "c"))).toSeq();
    var declines = VarkaExpressionCompiler.declines(entries, cols, VarkaMatrixRuns.BASE,
        new VarkaAdmission(Set.of(), true));
    assertEquals(1, declines.size());
    assertEquals(TWO_LANE_WIDE_REASON, declines.get(declines.firstKey()).reason());
  }
}
