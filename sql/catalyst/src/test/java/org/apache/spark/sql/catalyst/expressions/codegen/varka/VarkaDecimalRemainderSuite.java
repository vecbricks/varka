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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.bound;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.check;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.checkedOrDeclined;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.checkStored;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.decline;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.inMode;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.storedOrDeclined;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalValueSuite.compile;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalValueSuite.seq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.CodeAttribute;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import scala.Enumeration;
import scala.jdk.javaapi.CollectionConverters;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.EqualTo;
import org.apache.spark.sql.catalyst.expressions.EvalMode$;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext$;
import org.apache.spark.sql.catalyst.expressions.Pmod;
import org.apache.spark.sql.catalyst.expressions.Remainder;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalPairSuite.Row;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;

/**
 * The decimal {@code %}, {@code mod}, {@code pmod} and {@code try_mod} over operands that a long
 * does not hold at their common scale (`m8/VARKA-577.md` 577b), compiled from SQL by the real
 * compiler and run over Arrow decimal vectors at every width by {@link VarkaDecimalPairSuite}'s
 * harness, each answer held to Spark's own expression. The rows are every pair of the word edges
 * with every null pattern, and 512 of the remainder spike's pairs brought within the two types.
 * In a JVM of its own, for the several species (VARKA-246).
 */
@VarkaSuite(ownJvm = true, watchdogMinutes = 20)
public final class VarkaDecimalRemainderSuite {

  private static final int[] WIDTHS = {1, 2, 4, 8};
  private static final int DRAWS = 512;

  private static DecimalType dec(int precision, int scale) {
    return new DecimalType(precision, scale);
  }

  /** Every pair of the two types' word edges, and every null pattern. */
  private static List<Row> edges(DataType ta, DecimalType tb) {
    return VarkaDecimalPairSuite.rows(ta, tb);
  }

  /** {@link #edges} and {@link #DRAWS} drawn pairs. */
  private static List<Row> rows(DataType ta, DecimalType tb) {
    var rows = new ArrayList<>(edges(ta, tb));
    for (BigInteger[] p : VarkaPairRemainderSuite.pairs(577L).subList(0, DRAWS)) {
      rows.add(new Row(p[0].remainder(bound(ta)), p[1].remainder(bound(tb))));
    }
    return rows;
  }

  /** Whether Spark's ANSI remainder raises on {@code r}: a zero divisor, the dividend valid. */
  private static boolean raises(Row r) {
    return r.a() != null && r.b() != null && r.b().signum() == 0;
  }

  private static List<Row> answered(List<Row> rows) {
    return rows.stream().filter(r -> !raises(r)).toList();
  }

  @Test
  @DisplayName("a remainder at one scale under a comparison answers as Spark: a zero divisor "
      + "null under LEGACY and TRY, and its batch declined under ANSI")
  void underAComparison() {
    record Case(DecimalType ta, DecimalType tb, List<String> sqls) { }
    var all = List.of("a % b > 0", "mod(a, b) = 0", "pmod(a, b) < b", "a % b <> -1.5");
    for (Case c : List.of(new Case(dec(38, 4), dec(38, 4), all),
        new Case(dec(38, 2), dec(20, 2), all), new Case(dec(38, 2), dec(10, 2), all),
        new Case(dec(20, 2), dec(38, 2), List.of("a % b >= a")))) {
      List<Row> rows = rows(c.ta(), c.tb());
      for (String sql : c.sqls()) {
        inMode(false, () -> check(sql, c.ta(), c.tb(), rows, VarkaDecimalPairSuite.DEEP));
        // The edges alone: each row Spark raises on is a batch of its own at every width.
        inMode(true, () -> checkedOrDeclined(sql, c.ta(), c.tb(), edges(c.ta(), c.tb()),
            VarkaDecimalPairSuite.DEEP, VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO));
      }
    }
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> check("try_mod(a, b) <= b", dec(38, 2), dec(10, 2),
          rows(dec(38, 2), dec(10, 2)), VarkaDecimalPairSuite.DEEP));
    }
  }

  @Test
  @DisplayName("a remainder past 18 digits as an output is stored as its two words, as Spark "
      + "answers in every mode")
  void stored() {
    for (DecimalType[] t : new DecimalType[][] {{dec(38, 2), dec(38, 2)},
        {dec(38, 2), dec(20, 2)}, {dec(19, 0), dec(38, 0)}}) {
      List<Row> rows = rows(t[0], t[1]);
      inMode(false, () -> {
        checkStored("a % b", t[0], t[1], rows, VarkaDecimalPairSuite.DEEP);
        checkStored("abs(a % b)", t[0], t[1], rows, VarkaDecimalPairSuite.DEEP);
      });
      inMode(true, () -> {
        checkStored("a % b", t[0], t[1], answered(rows), VarkaDecimalPairSuite.DEEP);
        checkStored("try_mod(a, b)", t[0], t[1], rows, VarkaDecimalPairSuite.DEEP);
      });
    }
    inMode(false, () -> checkStored("pmod(a, b)", dec(38, 2), dec(20, 2),
        rows(dec(38, 2), dec(20, 2)), VarkaDecimalPairSuite.DEEP));
  }

  @Test
  @DisplayName("operands of two scales are rescaled to the larger one: a long by one word or "
      + "two, a pair, a BIGINT and a literal")
  void twoScales() {
    record Case(String sql, DataType ta, DecimalType tb) { }
    for (Case c : List.of(new Case("a % b", dec(20, 2), dec(20, 4)),
        new Case("a % b", dec(20, 4), dec(20, 2)),
        new Case("a % b", dec(18, 0), dec(38, 10)),
        new Case("pmod(a, b)", dec(10, 0), dec(30, 20)),
        new Case("a % b", DataTypes.LongType, dec(30, 4)),
        new Case("a % 12345678901234567.5678", dec(30, 2), dec(38, 2)),
        new Case("100000000000000000000 % b", dec(38, 2), dec(38, 2)))) {
      List<Row> rows = rows(c.ta(), c.tb());
      inMode(false, () -> checkStored(c.sql(), c.ta(), c.tb(), rows,
          VarkaDecimalPairSuite.DEEP));
    }
  }

  @Test
  @DisplayName("an operand whose rescale can pass 38 digits is behind a guard: a batch past it "
      + "declines in every mode, and every other answers as Spark")
  void guardedRescale() {
    var coarse = dec(38, 0);
    var fine = dec(38, 4);
    BigInteger past = BigInteger.TEN.pow(34);
    List<Row> rows = answered(edges(coarse, fine));
    for (boolean ansi : new boolean[] {true, false}) {
      storedOrDeclined("a % b", coarse, fine, ansi, VarkaDecimalPairSuite.DEEP, rows,
          r -> r.a() != null && r.a().abs().compareTo(past) >= 0);
    }
  }

  @Test
  @DisplayName("what a remainder declines: a pmod that can pass its type, a wide operand "
      + "rescaled past 38 digits by more than 18, and its null test")
  void declines() {
    record Case(String sql, DecimalType ta, DecimalType tb, String reason) { }
    for (Case c : List.of(
        new Case("pmod(a, b) > 0", dec(20, 2), dec(38, 2), "more integral digits"),
        new Case("a % b > 0", dec(38, 0), dec(38, 30), "rescaled by more than 18 digits"),
        new Case("(a % b) IS NULL", dec(38, 2), dec(38, 2), "the validity of a decimal "
            + "remainder"),
        new Case("coalesce(pmod(a, b), b) IS NOT NULL", dec(38, 2), dec(38, 2),
            "the validity of a decimal remainder"))) {
      String reason = decline(c.sql(), c.ta(), c.tb(), VarkaDecimalPairSuite.DEEP);
      assertTrue(reason.contains(c.reason()), () -> c + ": " + reason);
    }
  }

  @Test
  @DisplayName("the remainder declines at two long lanes by the arm's own reason and fuses with "
      + "the admission off")
  void twoLaneRefusal() {
    List<Attribute> columns = List.of(VarkaSqlResolve.column("a", dec(38, 2)),
        VarkaSqlResolve.column("b", dec(38, 2)));
    var entries = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(
        VarkaSqlResolve.parse("a % b", seq(columns)), "c"))).toSeq();
    // The matrix can turn the option on that admits this shape at two lanes.
    var off = VarkaDecimalPairSuite.DEEP.withDecimalRemainderTwoLane(false);
    var declines = VarkaExpressionCompiler.declines(entries, seq(columns),
        off, new VarkaAdmission(Set.of(), true));
    assertEquals(1, declines.size());
    assertEquals(VarkaDecimalPairSuite.TWO_LANE_WIDE_REASON,
        declines.get(declines.firstKey()).reason());
    assertTrue(VarkaExpressionCompiler.declines(entries, seq(columns),
        off, new VarkaAdmission(Set.of(), false)).isEmpty());
  }

  private static final VarkaEmitOptions BATCH =
      VarkaDecimalPairSuite.DEEP.withDecimalRemainderTwoLane(true);

  /** An x86 host whose 64-bit species have two lanes. */
  private static final VarkaAdmission TWO_LANE_HOST = new VarkaAdmission(Set.of(), true);

  private static scala.collection.immutable.Seq<NamedExpression> entries(
      List<Attribute> columns, String... sqls) {
    var entries = new ArrayList<NamedExpression>();
    for (String sql : sqls) {
      entries.add(VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, seq(columns)),
          "c" + entries.size()));
    }
    return CollectionConverters.asScala(entries).toSeq();
  }

  private static List<Attribute> columns(DataType ta, DataType tb) {
    return List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
  }

  private static Set<String> methods(CompiledVarkaProjection p, VarkaEmitOptions options) {
    var emitted = VarkaEmitterFixtures.emit(p.outputs(), p.inputOrdinals().size(),
        p.longLiterals().size(), options);
    var names = new TreeSet<String>();
    ClassFile.of().parse(emitted.bytes()).methods()
        .forEach(m -> names.add(m.methodName().stringValue()));
    return names;
  }

  @Test
  @DisplayName("under decimalRemainderTwoLane a remainder of two wide columns answers as Spark, "
      + "at two long lanes by a run that calls the helper with no loop")
  void batchForm() {
    for (DecimalType[] t : new DecimalType[][] {{dec(38, 10), dec(38, 10)},
        {dec(20, 2), dec(20, 2)}, {dec(38, 2), dec(20, 2)}}) {
      List<Row> rows = rows(t[0], t[1]);
      List<Row> valid = rows.stream().filter(r -> r.a() != null && r.b() != null).toList();
      List<Row> noDivisor = rows.stream().map(r -> new Row(r.a(), null)).toList();
      for (String sql : List.of("a % b", "pmod(a, b)", "try_mod(a, b)")) {
        for (List<Row> each : List.of(rows, valid, noDivisor)) {
          inMode(false, () -> checkStored(sql, t[0], t[1], each, BATCH));
        }
        inMode(true, () -> checkStored(sql, t[0], t[1], answered(rows), BATCH));
        List<Attribute> columns = columns(t[0], t[1]);
        var p = VarkaExpressionCompiler.compile(entries(columns, sql), seq(columns), BATCH)
            .orElseThrow();
        assertEquals(Set.of("<init>", VarkaMethodNames.DISPATCH),
            methods(p, BATCH.withLanesOverride(2)), sql);
        assertTrue(methods(p, BATCH.withLanesOverride(4)).size() > 2, sql);
      }
    }
  }

  @Test
  @DisplayName("on a two-lane x86 host decimalRemainderTwoLane admits a remainder of two wide "
      + "columns at one scale as an output, and nothing else that reads a decimal")
  void batchAdmission() {
    // The options as they are, with no deeper chain cap: the form is within every budget.
    var on = VarkaMatrixRuns.BASE.withLanesOverride(2).withDecimalRemainderTwoLane(true);
    var off = on.withDecimalRemainderTwoLane(false);
    var wide = columns(dec(38, 2), dec(20, 2));
    for (String sql : List.of("a % b", "mod(a, b)", "pmod(a, b)", "try_mod(a, b)")) {
      assertEquals(1, VarkaExpressionCompiler.declines(entries(wide, sql), seq(wide),
          off, TWO_LANE_HOST).size(), sql);
      assertTrue(VarkaExpressionCompiler.declines(entries(wide, sql), seq(wide), on,
          TWO_LANE_HOST).isEmpty(), sql);
    }
    for (String sql : List.of("abs(a % b)", "-(a % b)", "a % (b % a)", "a % 5000000000000000000",
        "pmod(b, a)", "a % b > 0", "coalesce(a, b)")) {
      assertEquals(1, VarkaExpressionCompiler.declines(entries(wide, sql), seq(wide), on,
          TWO_LANE_HOST).size(), sql);
    }
    for (DecimalType tb : List.of(dec(38, 4), dec(18, 2))) {
      var other = columns(dec(38, 2), tb);
      assertEquals(1, VarkaExpressionCompiler.declines(entries(other, "a % b"), seq(other), on,
          TWO_LANE_HOST).size(), tb.simpleString());
    }
  }

  @Test
  @DisplayName("a remainder written outside the loop shares a kernel with its like alone: beside "
      + "an output the loop writes it takes a kernel of its own, and the emitter refuses the mix")
  void batchFormHasItsOwnKernel() {
    var on = BATCH.withLanesOverride(2).withSeveralKernels(true);
    List<Attribute> columns = List.of(VarkaSqlResolve.column("a", dec(38, 2)),
        VarkaSqlResolve.column("b", dec(38, 2)), VarkaSqlResolve.column("l", DataTypes.LongType));
    for (String[] sqls : new String[][] {{"a % b", "l + 1", "pmod(a, b)"},
        {"l + 1", "a % b", "pmod(a, b)"}}) {
      // LEGACY, since a checked BIGINT sum declines on this host.
      inMode(false, () -> {
        var plan = VarkaExpressionCompiler.compilePartial(entries(columns, sqls), seq(columns),
            on, TWO_LANE_HOST).orElseThrow();
        assertEquals(2, plan.kernels().size(), () -> String.join(", ", sqls));
        for (CompiledVarkaProjection k : plan.kernels()) {
          assertEquals(k.outputs().size() == 2,
              !VarkaBatchRemainder.of(k.outputs(), on).isEmpty());
        }
      });
    }
    var off = VarkaExpressionCompiler.compile(entries(columns, "a % b", "-a"), seq(columns),
        VarkaDecimalPairSuite.DEEP.withDecimalRemainderTwoLane(false)).orElseThrow();
    var refused = assertThrows(IllegalArgumentException.class, () -> methods(off, on));
    assertTrue(refused.getMessage().contains(VarkaBatchRemainder.MIXED_REASON),
        refused::getMessage);
  }

  @Test
  @DisplayName("a projection of more remainders than one run holds declines with the cut that "
      + "fits, and a kernel of that many is within the byte budget")
  void batchFormIsWithinTheMethodBudget() {
    var on = BATCH.withLanesOverride(2);
    List<Attribute> columns = columns(dec(38, 2), dec(38, 2));
    var p = VarkaExpressionCompiler.compile(entries(columns, "a % b"), seq(columns), on)
        .orElseThrow();
    VarkaVectorIR root = p.outputs().get(0);
    var declined = assertThrows(VarkaEmitDeclined.class,
        () -> VarkaEmitterFixtures.emit(Collections.nCopies(1000, root), 2, 0, on));
    int cut = declined.plannedCut();
    assertTrue(cut > 100 && cut < 1000, () -> "the cut " + cut);
    var fits = VarkaEmitterFixtures.emit(Collections.nCopies(cut, root), 2, 0, on);
    int run = VarkaEmittedClass.measure(fits.bytes()).codeLength().get(VarkaMethodNames.DISPATCH);
    assertTrue(run > on.methodByteBudget() / 2 && run <= on.methodByteBudget(),
        () -> cut + " calls take " + run + " bytes");
  }

  /** Whether a long holds both operands at the larger scale, so their remainder is a long's. */
  private static boolean longHolds(DecimalType ta, DecimalType tb) {
    return Math.max(ta.precision() - ta.scale(), tb.precision() - tb.scale())
        + Math.max(ta.scale(), tb.scale()) <= 18;
  }

  /** Whether {@code a % b}, or {@code pmod(a, b)}, fuses at level 3 by the types alone. */
  private static boolean fuses(boolean pmod, DecimalType ta, DecimalType tb) {
    int s = Math.max(ta.scale(), tb.scale());
    int ia = ta.precision() - ta.scale();
    int ib = tb.precision() - tb.scale();
    return !(pmod && ib > ia) && rescales(ta, s) && rescales(tb, s);
  }

  private static boolean rescales(DecimalType t, int s) {
    int k = s - t.scale();
    return t.precision() <= 18 || k <= 18 || t.precision() + k <= 38;
  }

  @Test
  @DisplayName("over the type sweep a remainder fuses exactly where the types allow, with the "
      + "zero divisor's mode of its eval mode")
  void typeSweepAndModes() {
    var modes = EvalMode$.MODULE$;
    var types = List.of(dec(9, 2), dec(18, 0), dec(18, 2), dec(19, 0), dec(19, 2), dec(20, 10),
        dec(30, 20), dec(38, 0), dec(38, 2), dec(38, 18), dec(38, 19), dec(38, 37), dec(38, 38));
    var options = VarkaDecimalPairSuite.DEEP.withUseAVX(VarkaEmitOptions.AVX512_LEVEL);
    int fused = 0;
    for (DecimalType ta : types) {
      for (DecimalType tb : types) {
        List<Attribute> columns =
            List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
        for (Enumeration.Value mode : List.of(modes.LEGACY(), modes.ANSI(), modes.TRY())) {
          for (boolean pmod : new boolean[] {false, true}) {
            var context = NumericEvalContext$.MODULE$.apply(mode, true);
            Expression r = pmod ? new Pmod(columns.get(0), columns.get(1), context)
                : new Remainder(columns.get(0), columns.get(1), context);
            String at = r + " over " + ta + " and " + tb + " in " + mode;
            var compiled = VarkaExpressionCompiler.compilePredicate(new EqualTo(r, r),
                seq(columns), options, VarkaAdmission.NO_HOST_REFUSAL);
            boolean fuses = fuses(pmod, ta, tb);
            assertEquals(fuses, compiled.isPresent()
                && compiled.get().residualConjuncts().isEmpty(), at);
            if (!fuses) {
              continue;
            }
            fused++;
            // Pmod raises on a zero divisor under TRY too; no SQL function builds that node.
            boolean raises = modes.ANSI().equals(mode) || pmod && modes.TRY().equals(mode);
            Overflow zero = raises ? Overflow.FAIL : Overflow.NULL;
            DivKind kind = pmod ? DivKind.PMOD : DivKind.REM;
            var roots = compiled.get().fused().outputs();
            List<PairRemainder> found = remainders(roots);
            List<IntDivide> longs = nodes(roots, IntDivide.class);
            assertEquals(longHolds(ta, tb), found.isEmpty(), at);
            assertEquals(longHolds(ta, tb), !longs.isEmpty(), at);
            for (PairRemainder n : found) {
              assertEquals(zero, n.mode(), at);
              assertEquals(kind, n.kind(), at);
            }
            for (IntDivide n : longs) {
              assertEquals(zero, n.mode(), at);
              assertEquals(kind, n.kind(), at);
              assertEquals(LaneType.LONG, n.laneType(), at);
            }
          }
        }
      }
    }
    assertTrue(fused > 100, "the sweep fused " + fused);
  }

  @Test
  @DisplayName("a non-zero literal divisor has no zero test in either mode, and a literal zero "
      + "keeps the mode's")
  void literalDivisors() {
    var wide = dec(38, 2);
    List<Attribute> columns = List.of(VarkaSqlResolve.column("a", wide));
    for (boolean ansi : new boolean[] {false, true}) {
      Overflow zero = ansi ? Overflow.FAIL : Overflow.NULL;
      inMode(ansi, () -> {
        for (String sql : List.of("a % 7.5", "pmod(a, -7.5)")) {
          assertEquals(Overflow.WRAP, mode(sql + " > 0", columns), sql);
          checkStored(sql.replace("7.5", "12345678901234567.89"), wide, wide, rows(wide, wide),
              VarkaDecimalPairSuite.DEEP);
        }
        assertEquals(zero, mode("a % 0.0 > 0", columns));
      });
    }
  }

  /** The zero divisor's mode of the one remainder of the condition {@code sql}. */
  private static Overflow mode(String sql, List<Attribute> columns) {
    return remainders(compile(sql, columns).fused().outputs()).get(0).mode();
  }

  private static List<PairRemainder> remainders(List<? extends VarkaVectorIR> roots) {
    return nodes(roots, PairRemainder.class);
  }

  /** Every node of {@code type} in the trees of {@code roots}, a shared one once a path. */
  static <T extends VarkaVectorIR> List<T> nodes(List<? extends VarkaVectorIR> roots,
      Class<T> type) {
    var seen = new ArrayList<VarkaVectorIR>(roots);
    var found = new ArrayList<T>();
    for (int i = 0; i < seen.size(); i++) {
      if (type.isInstance(seen.get(i))) {
        found.add(type.cast(seen.get(i)));
      }
      seen.addAll(List.of(VarkaVectorIR.childrenOf(seen.get(i))));
    }
    return found;
  }

  @Test
  @DisplayName("one remainder and two in a body stay under C2's 8,000-byte limit for a compiled "
      + "method at every width")
  void methodSizes() {
    var wide = dec(38, 2);
    for (String sql : List.of("a % b > 0", "a % b > b % a")) {
      var fused = compile(sql, List.of(VarkaSqlResolve.column("a", wide),
          VarkaSqlResolve.column("b", wide))).fused();
      VarkaVectorIR root = new CondValue((Cond) fused.outputs().get(0), LaneType.LONG);
      for (int lanes : WIDTHS) {
        var emitted = VarkaEmitterFixtures.emit(List.of(root), fused.inputOrdinals().size(),
            fused.longLiterals().size(), VarkaMatrixRuns.BASE.withLanesOverride(lanes));
        for (var m : ClassFile.of().parse(emitted.bytes()).methods()) {
          int bytes = m.code().map(c -> ((CodeAttribute) c).codeLength()).orElse(0);
          assertTrue(bytes < 8000, () -> sql + " " + m.methodName() + " is " + bytes + " bytes");
        }
      }
    }
  }
}
