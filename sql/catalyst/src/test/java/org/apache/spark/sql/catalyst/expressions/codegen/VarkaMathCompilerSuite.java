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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.GreaterThan;
import org.apache.spark.sql.catalyst.expressions.If;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.Logarithm;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ReinterpretLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathPort;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.types.DataTypes;

/**
 * The math family's claim (VARKA-345 345a, VARKA-356): each of Spark's 27 math functions over
 * {@code DOUBLE} columns is claimed by the family; the ones built fuse, each other declines naming
 * the row of the plan that fuses it, and with the family's switch off every one names the switch
 * instead. The tables below are written out rather than read from {@code VarkaMathCompiler}, so a
 * function the arm forgets, or gives another row, fails here; and a function that starts fusing
 * fails here too, which is the prompt to move it into the fused table and the coverage table.
 */
@VarkaSuite
public final class VarkaMathCompilerSuite {

  private static final Seq<Attribute> COLUMNS = CollectionConverters.asScala(List.<Attribute>of(
      VarkaSqlResolve.column("x", DataTypes.DoubleType),
      VarkaSqlResolve.column("y", DataTypes.DoubleType),
      VarkaSqlResolve.column("i", DataTypes.IntegerType))).toSeq();

  /**
   * The functions that fuse, as SQL: row 356's one-argument functions, row 357's six hyperbolic
   * functions, row 358's but {@code hypot}, {@code log} with a constant and
   * with a column base, and two int operands, which reach the call through their cast to double,
   * lowered by the floating casts family.
   */
  private static final List<String> FUSED = Stream.concat(Stream.of("sin", "cos", "tan", "asin",
      "acos", "atan", "sec", "csc", "cot", "exp", "expm1", "ln", "log", "log10", "log1p", "log2",
      "cbrt", "sinh", "cosh", "tanh", "asinh", "acosh", "atanh").map(f -> f + "(x)"),
      Stream.of("log(2.0D, x)", "log(y, x)", "pow(x, y)", "atan2(y, x)", "sin(i)", "exp(i)"))
      .toList();

  /**
   * {@code hypot}, which fuses only as its port, behind {@code mathPortHypot}: it is no entry of
   * {@link #FUSED}, which fuses at the matrix base, and none of {@link #FUNCTIONS}, whose
   * reason names the row that fuses it. Its tests are below, with the port's.
   */
  private static final String HYPOT = "hypot(x, y)";

  /** Each other function as SQL, with the name its reason gives and the row that fuses it. */
  private static final Map<String, String> FUNCTIONS = functions();

  private static Map<String, String> functions() {
    return Collections.unmodifiableMap(new LinkedHashMap<String, String>());
  }

  /** Every function as SQL, the fused and the declined. */
  private static List<String> allFunctions() {
    return Stream.concat(Stream.concat(FUSED.stream(), Stream.of(HYPOT)),
        FUNCTIONS.keySet().stream()).toList();
  }

  /** The reason {@code sql} declines with, or empty where it fuses. */
  private static Optional<String> outcome(String sql, Set<VarkaFamily> off,
      VarkaEmitOptions options) {
    return outcome(VarkaSqlResolve.parse(sql, COLUMNS), off, options);
  }

  /** The reason the resolved expression {@code e} declines with, or empty where it fuses. */
  private static Optional<String> outcome(Expression e, Set<VarkaFamily> off,
      VarkaEmitOptions options) {
    Seq<NamedExpression> entries =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "o"))).toSeq();
    var declines =
        VarkaExpressionCompiler.declines(entries, COLUMNS, options, new VarkaAdmission(off, false));
    return declines.containsKey(0) ? Optional.of(declines.get(0).reason()) : Optional.empty();
  }

  private static String reason(String sql, Set<VarkaFamily> off, VarkaEmitOptions options) {
    return outcome(sql, off, options).orElseThrow(() -> new AssertionError(sql + " fused"));
  }

  @Test
  @DisplayName("every math function not built declines naming the row that fuses it")
  void eachFunctionNamesItsRow() {
    assertEquals(27, FUSED.size() + FUNCTIONS.size() + 1 - 3,
        "the 27 functions with hypot, two int operands and a column base");
    var failures = new ArrayList<String>();
    for (var f : FUNCTIONS.entrySet()) {
      for (boolean contract : List.of(false, true)) {
        String why = reason(f.getKey(), Set.of(),
            VarkaMatrixRuns.BASE.withMathUlpContract(contract));
        if (!why.equals(f.getValue() + ": not fused yet")) {
          failures.add(f.getKey() + (contract ? " (contract on)" : "") + ": " + why);
        }
      }
    }
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("the built functions fuse, with the contract off and on")
  void builtFunctionsFuse() {
    var failures = new ArrayList<String>();
    for (String sql : FUSED) {
      for (boolean contract : List.of(false, true)) {
        VarkaEmitOptions options = VarkaMatrixRuns.BASE.withMathUlpContract(contract);
        outcome(sql, Set.of(), options)
            .filter(why -> !VarkaMatrixRuns.isUnbakedWidthDecline(options, why))
            .ifPresent(why -> failures.add(sql + (contract ? " (contract on)" : "") + ": " + why));
      }
    }
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("a log with a constant base at or below 0.0 declines, every row being null")
  void constantBaseAtOrBelowZeroDeclines() {
    for (String sql : List.of("log(0.0D, x)", "log(-0.0D, x)", "log(-2.0D, x)")) {
      String why = reason(sql, Set.of(), VarkaMatrixRuns.BASE);
      assertTrue(why.contains("a log with a constant base at or below 0.0"), sql + ": " + why);
    }
  }

  @Test
  @DisplayName("a log with a constant base whose evaluation fails declines rather than throws")
  void failingConstantBaseDeclines() {
    // Such a base reaches the compiler when ConstantFolding leaves it: in a conditional branch,
    // which no row may take, or with the rule excluded. The expressions are built, not parsed:
    // the SQL helper folds a string cast to double itself, and so would raise first. The cast is
    // ANSI whatever the configuration says.
    Expression x = COLUMNS.apply(0);
    Expression log = new Logarithm(new Cast(Literal.create("abc", DataTypes.StringType),
        DataTypes.DoubleType, Option.empty(), EvalMode.ANSI()), x);
    Expression branch = new If(new GreaterThan(x, Literal.create(0.0, DataTypes.DoubleType)),
        log, COLUMNS.apply(1));
    for (Expression e : List.of(log, branch)) {
      String why = outcome(e, Set.of(), VarkaMatrixRuns.BASE)
          .orElseThrow(() -> new AssertionError(e + " fused"));
      assertTrue(why.contains("a log base whose evaluation fails"), e + ": " + why);
    }
  }

  @Test
  @DisplayName("a log with a null constant base declines, every row being null")
  void nullConstantBaseDeclines() {
    Expression log = new Logarithm(Literal.create(null, DataTypes.DoubleType), COLUMNS.apply(0));
    String why = outcome(log, Set.of(), VarkaMatrixRuns.BASE)
        .orElseThrow(() -> new AssertionError(log + " fused"));
    assertTrue(why.contains("a log with a null base"), why);
  }

  @Test
  @DisplayName("a per-lane call declines at a width with no baked lane count")
  void callNeedsBakedLanes() {
    String why = reason("sin(x)", Set.of(), VarkaMatrixRuns.BASE.withValidityByWidth(false));
    assertTrue(why.contains(VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL), why);
  }

  @Test
  @DisplayName("a two-operand call declines at a width with no baked lane count, with pow's port "
      + "flag on and off")
  void powCallNeedsBakedLanes() {
    // The two-operand call, which pow keeps where its port is not built, is unrolled over the
    // baked double lanes as the finish is. A width that bakes none declines the whole shape by
    // the emitter's reason, with the port flag on (the finish is never built) and off (the call
    // would be), rather than building a kernel the emitter refuses (VARKA-358.md 12.3.5).
    for (boolean on : List.of(false, true)) {
      VarkaEmitOptions options = flagOn(
          portBase().withValidityByWidth(false).withLanesOverride(0), MathFn.POW, on);
      String why = reason("pow(x, y)", Set.of(), options);
      assertTrue(why.contains(VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL),
          "pow's flag " + on + ": " + why);
    }
  }

  /** VARKA-357.md 12.6 turned the atan2 flag on: the defaults build the port, off the call. */
  @Test
  void theDefaultsBuildTheAtan2Port() {
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.ATAN2), "atan2's port is not exact here");
    VarkaEmitOptions defaults = VarkaEmitOptions.DEFAULTS.withLanesOverride(4);
    assumeTrue(VarkaMathPort.bakesCallLanes(defaults), "no baked double lane count");
    String sql = "atan2(x, y)";
    CompiledVarkaProjection p = compiled(sql, defaults, VarkaAdmission.NO_HOST_REFUSAL)
        .orElseThrow(() -> new AssertionError(sql));
    assertTrue(holds(p.outputs(), VarkaMathCompilerSuite::portNode), sql);
    assertCall(MathFn.ATAN2, sql, defaults.withMathPortAtan2(false),
        VarkaAdmission.NO_HOST_REFUSAL);
  }

  /**
   * Row 774d turned the sin and cos flags on: the defaults build Intel's ports for {@code sin},
   * {@code cos}, {@code sec} and {@code csc}, off the call, with no flag set. Each shape is
   * checked against its own function's gate, as the port is built only where the start-up probe
   * agrees (an x86 JDK 25), and the call comes back with the flag off.
   */
  @Test
  void theDefaultsBuildTheSinAndCosPorts() {
    VarkaEmitOptions defaults = VarkaEmitOptions.DEFAULTS.withLanesOverride(4);
    assumeTrue(VarkaMathPort.bakesCallLanes(defaults), "no baked double lane count");
    assertTrue(defaults.mathPortSin() && defaults.mathPortCos());
    for (MathFn fn : List.of(MathFn.SIN, MathFn.COS)) {
      assumeTrue(VarkaMathPort.answersSparksCall(fn), fn + "'s port is not exact here");
      for (String sql : List.of(name(fn) + "(x)", (fn == MathFn.SIN ? "csc" : "sec") + "(x)")) {
        CompiledVarkaProjection p = compiled(sql, defaults, VarkaAdmission.NO_HOST_REFUSAL)
            .orElseThrow(() -> new AssertionError(sql));
        assertTrue(holds(p.outputs(), n -> n instanceof MathFinish f && f.fn() == fn),
            sql + ": no finish");
        assertFalse(holds(p.outputs(), n -> callOf(n, fn)), sql + ": a call under the port");
        assertCall(fn, sql, flagOn(defaults, fn, false), VarkaAdmission.NO_HOST_REFUSAL);
      }
    }
  }

  @Test
  @DisplayName("atan2's flag builds its fdlibm port; the two-lane mask keeps the call and a "
      + "width that bakes no lane count declines, as pow's")
  void atan2PortFlagSelectsTheForm() {
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.ATAN2), "atan2's port is not exact here");
    // Both forms are unrolled over a baked double lane count; an arm that bakes none (a
    // matrix validityByWidth=false, or the 16-lane override with no species) declines the whole
    // shape, which the no-baked-lanes block below states, so the form is read only where one is
    // baked, as pow's cell is.
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    String sql = "atan2(x, y)";
    VarkaEmitOptions on = flagOn(portBase(), MathFn.ATAN2, true);
    CompiledVarkaProjection p = compiled(sql, on, VarkaAdmission.NO_HOST_REFUSAL)
        .orElseThrow(() -> new AssertionError(sql));
    assertTrue(holds(p.outputs(), VarkaMathCompilerSuite::portNode), sql);
    assertFalse(holds(p.outputs(), n -> callOf(n, MathFn.ATAN2)), sql);
    assertCall(MathFn.ATAN2, sql, flagOn(portBase(), MathFn.ATAN2, false),
        VarkaAdmission.NO_HOST_REFUSAL);
    // The port's blends would box on a two-lane-mask host and at two baked long lanes; one lane
    // bakes none at all, where the whole shape declines (below).
    var twoLaneHost = new VarkaAdmission(Set.of(), true);
    assertCall(MathFn.ATAN2, sql, on, twoLaneHost);
    assertCall(MathFn.ATAN2, sql,
        flagOn(portBase().withLanesOverride(2), MathFn.ATAN2, true),
        VarkaAdmission.NO_HOST_REFUSAL);
    // A width that bakes no lane count declines the whole shape, with the flag on and off.
    for (boolean flag : List.of(false, true)) {
      String why = reason(sql, Set.of(),
          flagOn(portBase().withValidityByWidth(false).withLanesOverride(0), MathFn.ATAN2, flag));
      assertTrue(why.contains(VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL), why);
    }
  }

  @Test
  @DisplayName("under mathPortDispatch atan2 compiles to the finish of its general path, with or "
      + "without its own flag, and keeps the blended port where an operand literal is special")
  void atan2DispatchSelectsTheFinish() {
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.ATAN2), "atan2's port is not exact here");
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    Predicate<VarkaVectorIR> finish = n -> n instanceof MathFinish f && f.fn() == MathFn.ATAN2;
    // Columns, and a literal that is no special lane: the finish, whether or not the function's
    // own flag is on, and at the levels without a D2L too (the body has none, and no level keeps
    // the call, as for sinh).
    for (String sql : List.of("atan2(x, y)", "atan2(x, 2.0D)", "atan2(2.0D, x)")) {
      for (boolean own : new boolean[] {false, true}) {
        for (int level : new int[] {2, 3}) {
          VarkaEmitOptions on = portBase().withMathPortAtan2(own).withMathPortDispatch(true)
              .withUseAVX(level);
          CompiledVarkaProjection p = compiled(sql, on, VarkaAdmission.NO_HOST_REFUSAL)
              .orElseThrow(() -> new AssertionError(sql));
          assertTrue(holds(p.outputs(), finish), sql + ": no finish");
          assertFalse(holds(p.outputs(), n -> callOf(n, MathFn.ATAN2)), sql + ": a bare call");
        }
      }
      // Without the option the function's own flag decides, as it did.
      assertCall(MathFn.ATAN2, sql, portBase().withMathPortDispatch(false),
          VarkaAdmission.NO_HOST_REFUSAL);
    }
    // A literal zero makes the finish call in every lane: the blended port stays where the flag
    // is on, and the call where it is off, never the finish.
    for (String sql : List.of("atan2(x, 0.0D)", "atan2(0.0D, x)")) {
      CompiledVarkaProjection blended = compiled(sql,
          portBase().withMathPortAtan2(true).withMathPortDispatch(true),
          VarkaAdmission.NO_HOST_REFUSAL).orElseThrow(() -> new AssertionError(sql));
      assertTrue(holds(blended.outputs(), VarkaMathCompilerSuite::portNode), sql);
      assertFalse(holds(blended.outputs(), finish), sql + ": a finish over a zero literal");
      assertCall(MathFn.ATAN2, sql,
          portBase().withMathPortAtan2(false).withMathPortDispatch(true),
          VarkaAdmission.NO_HOST_REFUSAL);
    }
    // The port's other gates hold for the finish: the two-lane mask host and two baked long
    // lanes keep the call.
    assertCall(MathFn.ATAN2, "atan2(x, y)", portBase().withMathPortDispatch(true),
        new VarkaAdmission(Set.of(), true));
    assertCall(MathFn.ATAN2, "atan2(x, y)",
        portBase().withMathPortDispatch(true).withLanesOverride(2),
        VarkaAdmission.NO_HOST_REFUSAL);
  }

  @Test
  @DisplayName("a literal zero, infinity or NaN operand makes atan2's finish call in every lane")
  void atan2FinishesEveryLaneOnASpecialLiteral() {
    for (double special : new double[] {0.0, -0.0, Double.POSITIVE_INFINITY,
        Double.NEGATIVE_INFINITY, Double.NaN}) {
      assertTrue(VarkaMathPort.atan2FinishesEveryLane(special, null), "y " + special);
      assertTrue(VarkaMathPort.atan2FinishesEveryLane(null, special), "x " + special);
      assertTrue(VarkaMathPort.atan2FinishesEveryLane(special, 2.0), "y " + special + ", x 2");
    }
    for (double ordinary : new double[] {1.0, -1.0, 2.5, Double.MIN_VALUE, Double.MAX_VALUE}) {
      assertFalse(VarkaMathPort.atan2FinishesEveryLane(ordinary, null), "y " + ordinary);
      assertFalse(VarkaMathPort.atan2FinishesEveryLane(null, ordinary), "x " + ordinary);
      assertFalse(VarkaMathPort.atan2FinishesEveryLane(ordinary, ordinary));
    }
    assertFalse(VarkaMathPort.atan2FinishesEveryLane(null, null));
  }

  @Test
  @DisplayName("asinh and acosh over an operand past the chain cap decline naming the "
      + "emitter's budget")
  void inverseHyperbolicPastTheCapDeclines() {
    // Pinned to the default cap of a double-lane tree, 16 (VarkaEmitBudget is package-private,
    // and VarkaMathExactSuite's inverseTreesFitTheChainCap holds the heights), and to a width
    // that bakes a lane count: the matrix also runs maxChainDepth=32, validityByWidth=false and
    // lanesOverride=16, each of which gives another outcome.
    VarkaEmitOptions options = VarkaMatrixRuns.BASE
        .withMaxChainDepth(16).withValidityByWidth(true).withLanesOverride(0);
    // Eight sums: an operand of height 8, past both functions' room (3 and 4).
    String deep = "x + y + x + y + x + y + x + y + x";
    for (String f : List.of("asinh", "acosh")) {
      String why = reason(f + "(" + deep + ")", Set.of(), options);
      assertTrue(why.contains("exceeds the emitter's fused budget"), why);
    }
  }

  @Test
  @DisplayName("with the math family switched off every math function names the switch")
  void switchedOffNamesTheSwitch() {
    var failures = new ArrayList<String>();
    for (String sql : allFunctions()) {
      String why = reason(sql, Set.of(VarkaFamily.MATH), VarkaMatrixRuns.BASE);
      if (!why.equals(VarkaFamily.MATH.offReason())) {
        failures.add(sql + ": " + why);
      }
    }
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("the family claims exactly the math classes, and nothing beside them")
  void claimsOnlyMathClasses() {
    for (String sql : allFunctions()) {
      Expression e = VarkaSqlResolve.parse(sql, COLUMNS);
      assertTrue(VarkaMathCompiler.ownerOf(e).isPresent(), sql);
    }
    for (String sql : List.of("x + y", "sqrt(x)", "abs(x)", "x", "rint(x)")) {
      Expression e = VarkaSqlResolve.parse(sql, COLUMNS);
      assertTrue(VarkaMathCompiler.ownerOf(e).isEmpty(), sql);
    }
  }

  /** The names of {@code names} that {@code text} does not match as {@code pattern} writes them. */
  private static List<String> unnamed(List<String> names, String text,
      Function<String, String> pattern) {
    return names.stream()
        .filter(n -> !Pattern.compile(pattern.apply(n)).matcher(text).find())
        .toList();
  }

  /** The text between the first {@code from} and the next {@code to} after it. */
  private static String between(String text, String from, String to) {
    int start = text.indexOf(from);
    int end = start < 0 ? -1 : text.indexOf(to, start + from.length());
    assertTrue(end >= 0, "no text from '" + from + "' to '" + to + "'");
    return text.substring(start + from.length(), end);
  }

  @Test
  @DisplayName("the family's description and the docs' sentence name every math function")
  void theNameListsNameEveryFunction() {
    List<String> names = VarkaMathCompiler.OWNERS.stream()
        .map(entry -> entry.getValue().function())
        .toList();
    Path page = Path.of(System.getProperty("spark.test.home", "."), "docs", "sql-varka.md");
    String docs;
    try {
      docs = Files.readString(page, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    String description = between(VarkaFamily.MATH.covers(), "(", ")");
    // The sentence ends at the full stop after its last name, whose closing backtick goes back.
    String listed = between(docs, "Today Varka fuses", "`.") + "`";
    Function<String, String> word = n -> "\\b" + n + "\\b";
    Function<String, String> ticked = n -> "`" + n + "`";
    assertEquals(List.of(), unnamed(names, description, word), "VarkaFamily.MATH's description");
    assertEquals(List.of(), unnamed(names, listed, ticked), "docs/sql-varka.md");
    // The check must see a name that goes: "asin" does not stand in for "sin".
    assertEquals(List.of("sin"),
        unnamed(names, description.replaceFirst("\\bsin, ", ""), word));
    assertEquals(List.of("sin"), unnamed(names, listed.replaceFirst("`sin`, ", ""), ticked));
  }

  // -------------------------------------------------------------------------------------------
  // the port arms: sinh, cosh, tanh, asin, acos, atan, exp, expm1, log, log10, log1p and pow
  // (the twelve mathPort flags)
  // -------------------------------------------------------------------------------------------

  /**
   * The one-operand functions whose port is Spark's bits on every host a JDK 25 runs on, which
   * the tests of the port's form assume; {@code tanh}'s is Spark's on aarch64 alone. {@code pow}'s
   * is too, over two operands, and its cells are written out separately.
   */
  private static final List<MathFn> PORTED =
      List.of(MathFn.SINH, MathFn.COSH, MathFn.ASIN, MathFn.ACOS, MathFn.ATAN, MathFn.EXP,
          MathFn.EXPM1, MathFn.LOG, MathFn.LOG10, MathFn.LOG1P);

  /** Those of {@link #PORTED} that decline where 64-bit masks fall back. */
  private static final Set<MathFn> LOGARITHMS = Set.of(MathFn.LOG, MathFn.LOG10, MathFn.LOG1P);

  /**
   * The one-operand functions that have a port flag; {@code pow}'s is checked separately, its
   * shape two-operand.
   */
  private static final List<MathFn> FLAGGED =
      List.of(MathFn.SINH, MathFn.COSH, MathFn.TANH, MathFn.ASIN, MathFn.ACOS, MathFn.ATAN,
          MathFn.EXP, MathFn.EXPM1, MathFn.LOG, MathFn.LOG10, MathFn.LOG1P);

  private static String name(MathFn fn) {
    return fn.name().toLowerCase(Locale.ROOT);
  }

  /**
   * The function's SQL name: {@code LOG} is {@code ln}, so the test reaches the {@code Log}
   * class; {@code log(x)} parses as a {@code Logarithm} over {@code e}, which the coverage suite
   * covers as a form built from the same port.
   */
  private static String sqlName(MathFn fn) {
    return fn == MathFn.LOG ? "ln" : name(fn);
  }

  /** The shapes over {@code fn} the flag chooses the form of: alone and in arithmetic. */
  private static List<String> shapes(MathFn fn) {
    return List.of(sqlName(fn) + "(x)", sqlName(fn) + "(x) * 2.0D + 1.0D");
  }

  /** The options with only {@code fn}'s port flag on. */
  private static VarkaEmitOptions flagOn(VarkaEmitOptions options, MathFn fn, boolean on) {
    return switch (fn) {
      case SINH -> options.withMathPortSinh(on);
      case COSH -> options.withMathPortCosh(on);
      case TANH -> options.withMathPortTanh(on);
      case ASIN -> options.withMathPortAsin(on);
      case EXP -> options.withMathPortExp(on);
      case EXPM1 -> options.withMathPortExpm1(on);
      case LOG -> options.withMathPortLog(on);
      case LOG10 -> options.withMathPortLog10(on);
      case LOG1P -> options.withMathPortLog1p(on);
      case ACOS -> options.withMathPortAcos(on);
      case ATAN -> options.withMathPortAtan(on);
      case ATAN2 -> options.withMathPortAtan2(on);
      case POW -> options.withMathPortPow(on);
      case SIN -> options.withMathPortSin(on);
      case COS -> options.withMathPortCos(on);
      default -> throw new IllegalArgumentException("no port flag of " + fn);
    };
  }

  /**
   * The matrix base with what the port's size needs put back, as {@code VarkaMathPortSuite} has
   * it: the auto chain cap, the defaults' byte budget and {@code cse}, each of which an option
   * arm sets so that the compiler keeps the call (the budget test below states that); and a lane
   * count past two long lanes, at which the call stays too (the boxing test states it); and the
   * port flags off, which a matrix configuration of one of them turns on in the base.
   */
  private static VarkaEmitOptions portBase() {
    VarkaEmitOptions base = VarkaMatrixRuns.BASE;
    return base.withMaxChainDepth(VarkaEmitOptions.DEFAULTS.maxChainDepth())
        .withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
        .withCse(true)
        .withMathPortSinh(false)
        .withMathPortCosh(false)
        .withMathPortTanh(false)
        .withMathPortExp(false)
        .withMathPortExpm1(false)
        .withMathPortLog(false)
        .withMathPortLog10(false)
        .withMathPortLog1p(false)
        .withMathPortPow(false)
        .withMathPortAsin(false)
        .withMathPortAcos(false)
        .withMathPortAtan(false)
        .withMathPortAtan2(false)
        .withMathPortHypot(false)
        .withMathPortDispatch(false)
        .withMathPortSin(false)
        .withMathPortCos(false)
        .withLanesOverride(base.lanesOverride() == 1 || base.lanesOverride() == 2
            ? 0 : base.lanesOverride());
  }

  /** The compiled projection of {@code sql}, or empty where its entry declined. */
  private static Optional<CompiledVarkaProjection> compiled(String sql, VarkaEmitOptions options,
      VarkaAdmission admission) {
    Expression e = VarkaSqlResolve.parse(sql, COLUMNS);
    Seq<NamedExpression> entries =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "o"))).toSeq();
    return VarkaExpressionCompiler.compilePartial(entries, COLUMNS, options, admission)
        .filter(p -> p.declines().isEmpty())
        .map(PartialVarkaProjection::fused);
  }

  /** Whether some node of {@code roots}' trees satisfies {@code test}. */
  private static boolean holds(List<VarkaVectorIR> roots, Predicate<VarkaVectorIR> test) {
    var pending = new ArrayList<VarkaVectorIR>(roots);
    while (!pending.isEmpty()) {
      VarkaVectorIR node = pending.remove(pending.size() - 1);
      if (test.test(node)) {
        return true;
      }
      Collections.addAll(pending, VarkaVectorIR.childrenOf(node));
    }
    return false;
  }

  private static boolean callOf(VarkaVectorIR node, MathFn fn) {
    return (node instanceof MathUnary m && m.fn() == fn)
        || (node instanceof MathBinary b && b.fn() == fn);
  }

  /** The port's trees read a lane's bits, which no call form does. */
  private static boolean portNode(VarkaVectorIR node) {
    return node instanceof ReinterpretLane;
  }

  /**
   * That {@code sql} compiled to {@code fn}'s per-lane call under {@code options}, or declined
   * only for want of a baked lane count, which the call needs. {@code pow}'s port needs a baked
   * count too, its finish unrolling its calls over it, and {@link VarkaMathCompiler#portOrCall2}
   * declines the whole shape where none is baked; {@code atan2}'s gate declines the same way, its
   * two-operand call being unrolled over the count as well. Both declines are accepted on the
   * same terms.
   */
  private static void assertCall(MathFn fn, String sql, VarkaEmitOptions options,
      VarkaAdmission admission) {
    Optional<CompiledVarkaProjection> p = compiled(sql, options, admission);
    if (p.isEmpty()) {
      Expression e = VarkaSqlResolve.parse(sql, COLUMNS);
      var declines = VarkaExpressionCompiler.declines(CollectionConverters.asScala(
          List.of(VarkaSqlResolve.named(e, "o"))).toSeq(), COLUMNS, options, admission);
      String why = declines.get(0).reason();
      assertTrue(why.contains(VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL), sql + ": " + why);
      return;
    }
    assertTrue(holds(p.get().outputs(), n -> callOf(n, fn)), sql + ": no call");
    assertFalse(holds(p.get().outputs(), VarkaMathCompilerSuite::portNode), sql + ": a port");
  }

  @Test
  @DisplayName("mathPortSin and mathPortCos build sin, cos, sec and csc as the finish of Intel's "
      + "port, and the call where the flag is off")
  void sinAndCosTakeIntelsPort() {
    // At the level the ports are built at: a matrix configuration of useAVX must not move it.
    VarkaEmitOptions base = portBase().withLanesOverride(4)
        .withUseAVX(VarkaEmitOptions.AVX512_LEVEL);
    assumeTrue(VarkaMathPort.bakesCallLanes(base), "no baked double lane count");
    for (MathFn fn : List.of(MathFn.SIN, MathFn.COS)) {
      boolean exact = VarkaMathPort.answersSparksCall(fn);
      for (String sql : List.of(name(fn) + "(x)", (fn == MathFn.SIN ? "csc" : "sec") + "(x)")) {
        assertCall(fn, sql, flagOn(base, fn, false), VarkaAdmission.NO_HOST_REFUSAL);
        if (exact) {
          CompiledVarkaProjection p = compiled(sql, flagOn(base, fn, true),
              VarkaAdmission.NO_HOST_REFUSAL).orElseThrow(() -> new AssertionError(sql));
          assertTrue(holds(p.outputs(), n -> n instanceof MathFinish f && f.fn() == fn),
              sql + ": no finish");
          assertFalse(holds(p.outputs(), n -> callOf(n, fn)), sql + ": a call under the port");
        } else {
          assertCall(fn, sql, flagOn(base, fn, true), VarkaAdmission.NO_HOST_REFUSAL);
        }
      }
    }
  }

  /**
   * VARKA-774 part 774e: below {@code UseAVX} level 3 the Intel ports lost to the call, so
   * {@code sin}, {@code cos}, {@code sec} and {@code csc} keep the call there whatever the flags
   * and {@code mathPortDispatch} say; at level 3 and at the unknown level they take the port, and
   * an explicit {@code mathPortSin} or {@code mathPortCos} of false keeps the call everywhere.
   */
  @Test
  void sinAndCosKeepTheCallBelowAvx512() {
    VarkaEmitOptions base = portBase().withLanesOverride(4);
    assumeTrue(VarkaMathPort.bakesCallLanes(base), "no baked double lane count");
    int[] levels = {0, 1, 2, VarkaEmitOptions.AVX512_LEVEL, VarkaEmitOptions.USE_AVX_UNKNOWN};
    for (MathFn fn : List.of(MathFn.SIN, MathFn.COS)) {
      assumeTrue(VarkaMathPort.answersSparksCall(fn), fn + "'s port is not exact here");
      for (String sql : List.of(name(fn) + "(x)", (fn == MathFn.SIN ? "csc" : "sec") + "(x)")) {
        for (int level : levels) {
          boolean pays = level == VarkaEmitOptions.AVX512_LEVEL
              || level == VarkaEmitOptions.USE_AVX_UNKNOWN;
          for (boolean dispatch : new boolean[] {false, true}) {
            VarkaEmitOptions on = flagOn(base, fn, true).withUseAVX(level)
                .withMathPortDispatch(dispatch);
            if (pays) {
              CompiledVarkaProjection p = compiled(sql, on, VarkaAdmission.NO_HOST_REFUSAL)
                  .orElseThrow(() -> new AssertionError(sql));
              assertTrue(holds(p.outputs(), n -> n instanceof MathFinish f && f.fn() == fn),
                  sql + ": no finish at level " + level);
              assertFalse(holds(p.outputs(), n -> callOf(n, fn)),
                  sql + ": a call at level " + level);
            } else {
              assertCall(fn, sql, on, VarkaAdmission.NO_HOST_REFUSAL);
            }
            // The flag off keeps the call at every level, the dispatch flag on or not.
            assertCall(fn, sql, flagOn(base, fn, false).withUseAVX(level)
                .withMathPortDispatch(false), VarkaAdmission.NO_HOST_REFUSAL);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("under mathPortDispatch sinh and exp compile to the finish of their ordinary "
      + "body, with or without their own port flag, and without it to the call")
  void dispatchSelectsTheFinish() {
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.SINH)
        || VarkaMathPort.answersSparksCall(MathFn.EXP), "neither port is Spark's bits here");
    for (MathFn fn : List.of(MathFn.SINH, MathFn.EXP)) {
      if (!VarkaMathPort.answersSparksCall(fn)) {
        continue;
      }
      for (String sql : shapes(fn)) {
        // At level 2 as at 3: the reduction's k is a D2I, an instruction on every AVX2 host.
        for (int level : new int[] {2, 3}) {
          for (boolean own : new boolean[] {false, true}) {
            VarkaEmitOptions on = flagOn(portBase(), fn, own).withMathPortDispatch(true)
                .withUseAVX(level);
            CompiledVarkaProjection p = compiled(sql, on, VarkaAdmission.NO_HOST_REFUSAL)
                .orElseThrow(() -> new AssertionError(sql));
            assertTrue(holds(p.outputs(), n -> n instanceof MathFinish f && f.fn() == fn),
                sql + ": no finish at level " + level);
            assertFalse(holds(p.outputs(), n -> callOf(n, fn)), sql + ": a bare call");
          }
        }
        assertCall(fn, sql, portBase().withMathPortDispatch(false),
            VarkaAdmission.NO_HOST_REFUSAL);
      }
    }
    // cosh has no dispatched form: the flag leaves its call as it was.
    assertCall(MathFn.COSH, "cosh(x)", portBase().withMathPortDispatch(true),
        VarkaAdmission.NO_HOST_REFUSAL);
  }

  @Test
  @DisplayName("under mathPortDispatch sin and cos compile to the finish of the main path alone "
      + "at UseAVX 3 and the unknown level, with or without their own flag")
  void dispatchSelectsSinCosFinish() {
    for (MathFn fn : List.of(MathFn.SIN, MathFn.COS)) {
      assumeTrue(VarkaMathPort.answersSparksCall(fn), fn + "'s port is not exact here");
      assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
      String sql = name(fn) + "(x)";
      for (boolean own : new boolean[] {false, true}) {
        // Level 2 keeps the call (VARKA-774 part 774e), which the test above holds.
        for (int level : new int[] {VarkaEmitOptions.AVX512_LEVEL,
            VarkaEmitOptions.USE_AVX_UNKNOWN}) {
          VarkaEmitOptions on = flagOn(portBase(), fn, own).withMathPortDispatch(true)
              .withUseAVX(level);
          CompiledVarkaProjection p = compiled(sql, on, VarkaAdmission.NO_HOST_REFUSAL)
              .orElseThrow(() -> new AssertionError(sql));
          // The dispatched form's finish condition is the window's two ends, an Or; the
          // blended form's is the upper end alone.
          assertTrue(p.outputs().get(0) instanceof MathFinish f && f.fn() == fn
              && f.rare() instanceof VarkaCondNodes.CrossLane c
              && c.child() instanceof VarkaCondNodes.Or, sql + ": not the dispatched finish");
          assertFalse(holds(p.outputs(), n -> callOf(n, fn)), sql + ": a bare call");
        }
      }
      assertCall(fn, sql, portBase().withMathPortDispatch(false),
          VarkaAdmission.NO_HOST_REFUSAL);
    }
  }

  @Test
  @DisplayName("under its flag each one-operand ported function, and pow, compiles to its fdlibm "
      + "port where the port is Spark's bits, and without it to the call")
  void portFlagSelectsTheForm() {
    for (MathFn fn : FLAGGED) {
      for (String sql : shapes(fn)) {
        VarkaEmitOptions on = flagOn(portBase(), fn, true);
        if (VarkaMathPort.answersSparksCall(fn)) {
          CompiledVarkaProjection p = compiled(sql, on, VarkaAdmission.NO_HOST_REFUSAL)
              .orElseThrow(() -> new AssertionError(sql));
          assertTrue(holds(p.outputs(), VarkaMathCompilerSuite::portNode), sql);
          assertFalse(holds(p.outputs(), n -> callOf(n, fn)), sql);
        } else {
          // The call stays, and under an option that bakes no lane count (the call needs one,
          // the port does not) it declines, as assertCall allows.
          assertCall(fn, sql, on, VarkaAdmission.NO_HOST_REFUSAL);
        }
        assertCall(fn, sql, flagOn(portBase(), fn, false), VarkaAdmission.NO_HOST_REFUSAL);
      }
    }
    // pow's flag builds its finish, whose root is the MathFinish the port returns; without it
    // the root is the two-operand call. An arm that bakes no long lane count keeps the call,
    // since the finish unrolls its calls over it, so the cells are built only where it is baked.
    if (VarkaMathPort.answersSparksCall(MathFn.POW)
        && VarkaMathPort.bakesLongLanes(portBase())) {
      for (String sql : List.of("pow(x, y)", "pow(x, 3.0D)")) {
        CompiledVarkaProjection p = compiled(sql, flagOn(portBase(), MathFn.POW, true),
            VarkaAdmission.NO_HOST_REFUSAL).orElseThrow(() -> new AssertionError(sql));
        assertTrue(p.outputs().get(0) instanceof MathFinish, sql + ": not a finish");
        assertFalse(holds(p.outputs(), n -> callOf(n, MathFn.POW)), sql + ": a call");
        assertCall(MathFn.POW, sql, flagOn(portBase(), MathFn.POW, false),
            VarkaAdmission.NO_HOST_REFUSAL);
      }
    }
  }

  @Test
  @DisplayName("on a host whose 64-bit masks fall back, and at two baked long lanes or none, each "
      + "ported function and pow keep their calls under their flags, since the blends would box, "
      + "but the logarithms, which decline on such a host")
  void portKeepsTheCallWhereItBoxes() {
    // The admission the session resolves on x86 at two 64-bit lanes or fewer
    // (VarkaKernelPlan.twoLaneMasksFallBack): the EPYC runners at 128 bits, or the laptop under
    // -XX:UseAVX=2 -XX:MaxVectorSize=16, where a port's kernel boxed its vectors (VARKA-636).
    var twoLaneHost = new VarkaAdmission(Set.of(), true);
    for (MathFn fn : PORTED) {
      assumeTrue(VarkaMathPort.answersSparksCall(fn), name(fn) + "'s port is not exact here");
      for (String sql : shapes(fn)) {
        if (LOGARITHMS.contains(fn)) {
          // The mask of its domain is slow there beside the call too (VARKA-689).
          assertEquals(VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON,
              declineReason(sql, flagOn(portBase(), fn, true), twoLaneHost), sql);
        } else {
          assertCall(fn, sql, flagOn(portBase(), fn, true), twoLaneHost);
        }
        // The options bake one or two long lanes, under no host refusal.
        for (int lanes : List.of(1, 2)) {
          assertCall(fn, sql, flagOn(portBase().withLanesOverride(lanes), fn, true),
              VarkaAdmission.NO_HOST_REFUSAL);
        }
      }
      // Past two long lanes the flag builds the port.
      CompiledVarkaProjection four = compiled(sqlName(fn) + "(x)",
          flagOn(portBase().withLanesOverride(4), fn, true), VarkaAdmission.NO_HOST_REFUSAL)
          .orElseThrow(() -> new AssertionError(sqlName(fn) + "(x) at four lanes"));
      assertTrue(holds(four.outputs(), VarkaMathCompilerSuite::portNode), "no port at four");
    }
    if (VarkaMathPort.answersSparksCall(MathFn.POW)
        && VarkaMathPort.bakesLongLanes(portBase())) {
      String sql = "pow(x, y)";
      assertCall(MathFn.POW, sql, flagOn(portBase(), MathFn.POW, true), twoLaneHost);
      for (int lanes : List.of(1, 2)) {
        assertCall(MathFn.POW, sql,
            flagOn(portBase().withLanesOverride(lanes), MathFn.POW, true),
            VarkaAdmission.NO_HOST_REFUSAL);
      }
      CompiledVarkaProjection four = compiled("pow(x, y)",
          flagOn(portBase().withLanesOverride(4), MathFn.POW, true),
          VarkaAdmission.NO_HOST_REFUSAL).orElseThrow(() -> new AssertionError("no pow at four"));
      assertTrue(four.outputs().get(0) instanceof MathFinish, "no finish at four");
      // The finish unrolls its calls over a baked lane count: with validityByWidth off, or with
      // 16 pinned long lanes (1024 bits, no species), the gate declines the whole shape.
      for (VarkaEmitOptions unbaked : List.of(portBase().withValidityByWidth(false),
          portBase().withLanesOverride(16))) {
        assertCall(MathFn.POW, sql, flagOn(unbaked, MathFn.POW, true),
            VarkaAdmission.NO_HOST_REFUSAL);
      }
    }
  }

  @Test
  @DisplayName("where the port does not fit the budgets each ported function and pow keep their "
      + "calls, with no port literal left in the kernel's table")
  void portOverTheBudgetsKeepsTheCall() {
    for (MathFn fn : PORTED) {
      assumeTrue(VarkaMathPort.answersSparksCall(fn), name(fn) + "'s port is not exact here");
      String sql = sqlName(fn) + "(x) * 2.0D + 1.0D";
      long callLiterals = compiled(sql, flagOn(portBase(), fn, false),
          VarkaAdmission.NO_HOST_REFUSAL).map(p -> (long) p.numLiterals()).orElse(-1L);
      for (VarkaEmitOptions small : List.of(portBase().withMaxChainDepth(16),
          portBase().withMethodByteBudget(0), portBase().withCse(false))) {
        VarkaEmitOptions options = flagOn(small, fn, true);
        assertCall(fn, sql, options, VarkaAdmission.NO_HOST_REFUSAL);
        compiled(sql, options, VarkaAdmission.NO_HOST_REFUSAL).ifPresent(p ->
            assertEquals(callLiterals, p.numLiterals(), options.canonical()));
      }
    }
    if (VarkaMathPort.answersSparksCall(MathFn.POW)) {
      String sql = "pow(x, y) * 2.0D + 1.0D";
      long callLiterals = compiled(sql, flagOn(portBase(), MathFn.POW, false),
          VarkaAdmission.NO_HOST_REFUSAL).map(p -> (long) p.numLiterals()).orElse(-1L);
      for (VarkaEmitOptions small : List.of(portBase().withMaxChainDepth(16),
          portBase().withMethodByteBudget(0), portBase().withCse(false))) {
        VarkaEmitOptions options = flagOn(small, MathFn.POW, true);
        assertCall(MathFn.POW, sql, options, VarkaAdmission.NO_HOST_REFUSAL);
        compiled(sql, options, VarkaAdmission.NO_HOST_REFUSAL).ifPresent(p ->
            assertEquals(callLiterals, p.numLiterals(), options.canonical()));
      }
    }
  }

  @Test
  @DisplayName("under mathPortPow an operand literal the guard finishes in every lane keeps the "
      + "call, and one it does not take the port")
  void powLiteralTheGuardFinishesKeepsTheCall() {
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.POW), "pow's port is not exact here");
    // The finish unrolls its calls over a baked lane count; an arm that bakes none keeps the
    // call for every input, so the literal rule cannot be read there.
    assumeTrue(VarkaMathPort.bakesLongLanes(portBase()), "no baked long lane count");
    VarkaEmitOptions on = flagOn(portBase(), MathFn.POW, true);
    // Where the literal makes every lane rare whatever the other operand is, the port would cost
    // the call and its vector body too: pow(x, 2.0), pow(x, 0.5), pow(x, -1.0), pow(x, 0.0),
    // pow(x, 1e10) and pow(1.0, x) keep the two-operand call.
    for (String sql : List.of("pow(x, 2.0D)", "pow(x, 0.5D)", "pow(x, -1.0D)", "pow(x, 0.0D)",
        "pow(x, 1.0E10D)", "pow(1.0D, x)")) {
      assertCall(MathFn.POW, sql, on, VarkaAdmission.NO_HOST_REFUSAL);
    }
    // A literal the guard does not finish in every lane leaves the port: pow(x, 3.0) finishes
    // only the lanes whose x is not positive, normal and not 1; pow(2.0, x) only y's specials.
    for (String sql : List.of("pow(x, 3.0D)", "pow(2.0D, x)")) {
      CompiledVarkaProjection p = compiled(sql, on, VarkaAdmission.NO_HOST_REFUSAL)
          .orElseThrow(() -> new AssertionError(sql + " did not fuse"));
      assertTrue(p.outputs().get(0) instanceof MathFinish, sql + ": not a finish");
    }
  }

  @Test
  @DisplayName("each port flag builds only its own function's port")
  void eachFlagBuildsOnlyItsOwnPort() {
    for (MathFn flag : FLAGGED) {
      for (MathFn fn : FLAGGED) {
        if (fn != flag) {
          for (String sql : shapes(fn)) {
            assertCall(fn, sql, flagOn(portBase(), flag, true), VarkaAdmission.NO_HOST_REFUSAL);
          }
        }
      }
    }
    // The same cross-check with pow: no one-operand flag builds its port, and its flag builds
    // none of theirs. An arm that bakes no long lane count keeps the call, so the cells run only
    // where it is baked.
    if (VarkaMathPort.answersSparksCall(MathFn.POW)
        && VarkaMathPort.bakesLongLanes(portBase())) {
      for (MathFn flag : FLAGGED) {
        assertCall(MathFn.POW, "pow(x, y)", flagOn(portBase(), flag, true),
            VarkaAdmission.NO_HOST_REFUSAL);
      }
      VarkaEmitOptions powOn = flagOn(portBase(), MathFn.POW, true);
      for (MathFn fn : FLAGGED) {
        for (String sql : shapes(fn)) {
          assertCall(fn, sql, powOn, VarkaAdmission.NO_HOST_REFUSAL);
        }
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // hypot: no per-lane call, so the flag chooses between the port and a decline
  // -------------------------------------------------------------------------------------------

  /** The shapes the flag chooses the form of: alone, in arithmetic and with a literal. */
  private static final List<String> HYPOT_SHAPES =
      List.of("hypot(x, y)", "hypot(x, y) * 2.0D + 1.0D", "hypot(x, 3.0D)", "hypot(x + y, y)");

  private static VarkaEmitOptions hypotOn() {
    return portBase().withMathPortHypot(true);
  }

  /** The reason {@code sql} declines with under {@code options} and {@code admission}. */
  private static String declineReason(String sql, VarkaEmitOptions options,
      VarkaAdmission admission) {
    Expression e = VarkaSqlResolve.parse(sql, COLUMNS);
    var declines = VarkaExpressionCompiler.declines(CollectionConverters.asScala(
        List.of(VarkaSqlResolve.named(e, "o"))).toSeq(), COLUMNS, options, admission);
    assertTrue(declines.containsKey(0), sql + " fused under " + options.canonical());
    return declines.get(0).reason();
  }

  @Test
  @DisplayName("with mathPortHypot off hypot declines naming its flag, with the contract off and "
      + "on; the defaults have it on (VARKA-357.md 12.6, row 751)")
  void hypotDeclinesWithItsFlagOff() {
    for (boolean contract : List.of(false, true)) {
      VarkaEmitOptions options = portBase().withMathUlpContract(contract).withMathPortHypot(false);
      assertFalse(options.mathPortHypot());
      for (String sql : HYPOT_SHAPES) {
        String why = declineReason(sql, options, VarkaAdmission.NO_HOST_REFUSAL);
        assertTrue(why.contains("mathPortHypot is off (row 751)"), sql + ": " + why);
      }
    }
    assertTrue(VarkaEmitOptions.DEFAULTS.mathPortHypot());
  }

  /** The flag is on at the defaults: they build hypot's port, with no flag set. */
  @Test
  void theDefaultsBuildTheHypotPort() {
    assumeTrue(VarkaMathPort.hypotAnswersSparksCall(), "hypot's port is not exact here");
    VarkaEmitOptions defaults = VarkaEmitOptions.DEFAULTS.withLanesOverride(4);
    assumeTrue(VarkaMathPort.bakesCallLanes(defaults), "no baked double lane count");
    CompiledVarkaProjection p = compiled(HYPOT, defaults, VarkaAdmission.NO_HOST_REFUSAL)
        .orElseThrow(() -> new AssertionError(HYPOT));
    assertTrue(holds(p.outputs(), VarkaMathCompilerSuite::portNode), HYPOT);
  }

  @Test
  @DisplayName("under mathPortHypot hypot compiles to its port, with no call and no node of "
      + "another function's port")
  void hypotFlagBuildsThePort() {
    assumeTrue(VarkaMathPort.hypotAnswersSparksCall(), "hypot's port is not exact here");
    for (String sql : HYPOT_SHAPES) {
      CompiledVarkaProjection p = compiled(sql, hypotOn(), VarkaAdmission.NO_HOST_REFUSAL)
          .orElseThrow(() -> new AssertionError(sql + " did not fuse"));
      assertTrue(holds(p.outputs(), VarkaMathCompilerSuite::portNode), sql + ": no port");
      assertTrue(holds(p.outputs(), n -> n instanceof MathUnary m && m.fn() == MathFn.SQRT),
          sql + ": no square root");
      assertFalse(holds(p.outputs(), n -> n instanceof MathBinary), sql + ": a call");
    }
  }

  @Test
  @DisplayName("on a host whose 64-bit masks fall back, at two baked long lanes or fewer, with cse "
      + "off, or where the port does not fit the budgets, hypot declines under its flag")
  void hypotDeclinesWhereThePortIsNotTaken() {
    var twoLaneHost = new VarkaAdmission(Set.of(), true);
    assertTrue(declineReason(HYPOT, hypotOn(), twoLaneHost).contains("two 64-bit lanes"));
    for (int lanes : List.of(1, 2)) {
      assertTrue(declineReason(HYPOT, hypotOn().withLanesOverride(lanes),
          VarkaAdmission.NO_HOST_REFUSAL).contains("two 64-bit lanes"), "lanes " + lanes);
    }
    assertTrue(declineReason(HYPOT, hypotOn().withCse(false), VarkaAdmission.NO_HOST_REFUSAL)
        .contains("needs cse"));
    for (VarkaEmitOptions small : List.of(hypotOn().withMaxChainDepth(16),
        hypotOn().withMethodByteBudget(0))) {
      assertTrue(declineReason(HYPOT, small, VarkaAdmission.NO_HOST_REFUSAL)
          .contains("does not fit the budgets"), small.canonical());
    }
    // Past two long lanes the flag builds the port.
    assumeTrue(VarkaMathPort.hypotAnswersSparksCall(), "hypot's port is not exact here");
    CompiledVarkaProjection four = compiled(HYPOT, hypotOn().withLanesOverride(4),
        VarkaAdmission.NO_HOST_REFUSAL).orElseThrow(() -> new AssertionError("no hypot at four"));
    assertTrue(holds(four.outputs(), VarkaMathCompilerSuite::portNode), "no port at four");
  }
}
