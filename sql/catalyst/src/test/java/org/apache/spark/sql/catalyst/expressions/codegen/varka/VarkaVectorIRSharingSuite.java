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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import scala.jdk.javaapi.CollectionConverters;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaConjunctSpec;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondIf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.InRanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.BoundedDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.YearMonthIntervalType;

/**
 * A node the IR reaches by several paths is hashed once, not once per path (VARKA-559): every
 * node with a child caches its structural hash, so the planning walks' hash sets cost the DAG's
 * node count, where without it a chain whose levels each read their condition twice costs 2^depth.
 */
@VarkaSuite
public final class VarkaVectorIRSharingSuite {

  /**
   * {@code coalesce(IF(x > b, a, c), b)} nested {@code depth} times over {@code x = a}, as row
   * 348's decimal coalesce builds it: each level's value and validity read one condition, so the
   * condition is shared and the DAG has 2^depth paths to the bottom in a handful of nodes a level.
   */
  private static VarkaVectorIR coalesceChain(int depth, LaneType lane) {
    VarkaVectorIR a = new ColumnRef(0, lane);
    VarkaVectorIR b = new ColumnRef(1, lane);
    VarkaVectorIR c = new ColumnRef(2, lane);
    VarkaVectorIR x = a;
    for (int i = 0; i < depth; i++) {
      Cond cond = new Compare(CompareOp.GT, x, b);
      Cond valid = new CondIf(cond, new IsNotNull(a), new IsNotNull(c));
      x = new IfElse(valid, new IfElse(cond, a, c), b);
    }
    return new Compare(CompareOp.GT, x, c);
  }

  /** The distinct node objects under {@code root}, each counted once however it is reached. */
  private static List<VarkaVectorIR> objectsUnder(VarkaVectorIR root) {
    var seen = new IdentityHashMap<VarkaVectorIR, Boolean>();
    var order = new ArrayList<VarkaVectorIR>();
    var todo = new ArrayDeque<VarkaVectorIR>(List.of(root));
    while (!todo.isEmpty()) {
      VarkaVectorIR node = todo.pop();
      if (seen.put(node, Boolean.TRUE) == null) {
        order.add(node);
        for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
          todo.push(child);
        }
      }
    }
    return order;
  }

  @Test
  @DisplayName("a chain sharing each level's condition plans at a depth no per-path walk finishes")
  void sharedConditionsPlanInLinearTime() {
    // 2^60 paths: a walk that visits a shared node once per path would not finish, one that
    // visits it once takes milliseconds, so the bound is generous and still decides it.
    for (LaneType lane : List.of(LaneType.LONG, LaneType.INT, LaneType.SHORT)) {
      VarkaVectorIR root = coalesceChain(60, lane);
      assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
        List<VarkaVectorIR> roots = List.of(root);
        VarkaKernelPlan plan = VarkaKernelPlan.of(roots, VarkaMatrixRuns.BASE);
        VarkaKernelPlan.admit(roots, VarkaMatrixRuns.BASE, true);
        assertEquals(Set.of(lane), VarkaVectorIR.lanesIn(root));
        assertEquals(lane.isNarrow() ? Set.of(lane) : Set.of(),
            VarkaVectorIR.narrowValuesIn(root));
        VarkaVectorIR.needsNarrowSpecies(root);
        if (plan.refusal().isEmpty()) {
          // Over the budget's height, which the walk measures on the shared DAG.
          assertFalse(VarkaLoopEmitter.fitsBudgets(roots, 3, VarkaMatrixRuns.BASE));
        }
      }, () -> "planning a " + lane + " chain 60 levels deep took over 20 s");
    }
  }

  @Test
  @DisplayName("nested signum, interval abs and interval division explain at depth 20, each "
      + "fused or declined by its lane's cap (VARKA-559, VARKA-629)")
  void sharingExpressionsExplainAtDepth() {
    // Per level an interval's abs reaches its operand by three paths, its division by seven and
    // a signum by four: before the cached hash these took 25 s at depth 16, 10 s at 8 and 18 s
    // at 12 (results/VARKA-559-planning-cost.txt), so the bound decides it at 20. The predicate's
    // lane is the lane of the cap: the signum's is the double lane, 16, and the intervals' the
    // int lane, 64 (VARKA-629). So the signum declines at 20, the abs fuses (it fuses to 28) and
    // declines past the int cap at 32, and the division, whose levels are several high, declines.
    // The default options, not the matrix's, since the matrix moves the budgets that decide it.
    DataType ym = new YearMonthIntervalType((byte) 0, (byte) 1);
    Object[][] chains = {{DataTypes.DoubleType, "signum(X)", 20, false},
        {ym, "abs(X)", 20, true}, {ym, "abs(X)", 32, false}, {ym, "(X) / 3", 20, false}};
    for (Object[] chain : chains) {
      DataType type = (DataType) chain[0];
      var columns = CollectionConverters.asScala(List.<Attribute>of(
          VarkaSqlResolve.column("a", type), VarkaSqlResolve.column("c", type))).toSeq();
      String x = "a";
      for (int i = 0; i < (int) chain[2]; i++) {
        x = ((String) chain[1]).replace("X", x);
      }
      Expression e = VarkaSqlResolve.parse("(" + x + ") > c", columns);
      List<VarkaConjunctSpec> specs = assertTimeoutPreemptively(Duration.ofSeconds(20),
          () -> VarkaExpressionCompiler.explainPredicate(e, columns, VarkaEmitOptions.DEFAULTS,
              VarkaAdmission.NO_HOST_REFUSAL),
          () -> "explaining " + chain[1] + " " + chain[2] + " deep");
      assertEquals(1, specs.size());
      assertEquals(chain[3], specs.get(0).fused(), () -> chain[1] + " " + chain[2] + " deep");
    }
  }

  @Test
  @DisplayName("a deep shared IR prints once per node within a bound where the record default is "
      + "exponential (VARKA-738)")
  void deepSharedIrPrintsBounded() {
    // Each level reaches the level below by two paths. The default record toString inlines every
    // child, so it builds 2^depth copies: about 91,556 characters at depth 10 and 23,453,636 at
    // 18, and about 10^14 at 40. The bounded print visits each object once and stops at the depth
    // cap. The exact lengths move a little between JVMs: a node's hash renders, and an enum's
    // hashCode is its identity.
    VarkaVectorIR node = new ColumnRef(0, LaneType.INT);
    int at20 = 0;
    int at40 = 0;
    for (int depth = 1; depth <= 100; depth++) {
      node = new IntArith(IntOp.ADD, Overflow.WRAP, node, node);
      if (depth == 20) {
        at20 = node.toString().length();
      } else if (depth == 40) {
        at40 = node.toString().length();
      }
    }
    String text = node.toString();
    assertTrue(text.length() <= VarkaVectorIR.PRINT_LENGTH_LIMIT + 3,
        () -> "a 100-deep shared chain printed " + text.length() + " characters");
    assertTrue(text.startsWith("IntArith[op=ADD, mode=WRAP, left=IntArith["),
        () -> "the first occurrence prints in full: " + text.substring(0, 80));
    assertTrue(text.contains("<shared IntArith>"), "a repeated node is marked shared");
    assertTrue(text.contains("..."), "the depth cap elides what it does not print");
    // Twenty more levels cost a fixed amount, not the record default's doubling every level.
    int added = at40 - at20;
    assertTrue(added < 4096, "twenty more levels added " + added + " characters");
  }

  @Test
  @DisplayName("a wide node's print stops at the length cap and elides the rest")
  void wideNodeTruncatesAtTheLengthCap() {
    // A folded IN list becomes one InRanges node whose bounds are part of it; a few thousand
    // bounds are more text than the cap, so the list is where the length cap has to bite.
    var bounds = new ArrayList<Integer>();
    for (int i = 0; i < 6000; i++) {
      bounds.add(i * 3);
      bounds.add(i * 3);
    }
    VarkaVectorIR node = new InRanges(new ColumnRef(0, LaneType.INT), bounds);
    String text = node.toString();
    assertEquals(VarkaVectorIR.PRINT_LENGTH_LIMIT + 3, text.length());
    assertTrue(text.endsWith("..."), "the truncated text ends in the elision marker");
    assertTrue(text.startsWith("InRanges[child=ColumnRef[ordinal=0, lane=INT], bounds=["),
        () -> "the first occurrence prints in full: " + text.substring(0, 80));
  }

  /**
   * The one conjunct of {@code (chain nested depth deep) > c}, explained under a chain-depth cap
   * of {@code cap}, within a bound a per-path walk would miss by orders of magnitude.
   */
  private static VarkaConjunctSpec explain(DataType type, String chain, int depth, int cap) {
    var columns = CollectionConverters.asScala(List.<Attribute>of(
        VarkaSqlResolve.column("a", type), VarkaSqlResolve.column("c", type))).toSeq();
    String x = "a";
    for (int i = 0; i < depth; i++) {
      x = chain.replace("X", x);
    }
    Expression e = VarkaSqlResolve.parse("(" + x + ") > c", columns);
    // The default options, not the matrix's: the stops below are the default budgets', and a
    // configuration that moves a budget moves them (the byte budget, the ceiling).
    List<VarkaConjunctSpec> specs = assertTimeoutPreemptively(Duration.ofSeconds(20),
        () -> VarkaExpressionCompiler.explainPredicate(e, columns,
            VarkaEmitOptions.DEFAULTS.withMaxChainDepth(cap), VarkaAdmission.NO_HOST_REFUSAL),
        () -> "explaining " + chain + " " + depth + " deep");
    assertEquals(1, specs.size());
    return specs.get(0);
  }

  @Test
  @DisplayName("the fan-out chains fuse to the depth the cap allows, and decline in milliseconds "
      + "past it (VARKA-630)")
  void fanOutChainsStopAtTheCap() {
    DataType ym = new YearMonthIntervalType((byte) 0, (byte) 1);
    // The deepest depth each chain fuses at and the first it does not, at cap 64 and at cap 128
    // (results/VARKA-630-chain-depths.txt): an interval's abs reaches its operand by three paths,
    // a signum by four. Raising the cap moves each stop, so the cap is what stopped it.
    Object[][] chains = {{DataTypes.DoubleType, "signum(X)", 12, 16, 16, 24},
        {ym, "abs(X)", 28, 32, 40, 64}};
    for (Object[] c : chains) {
      DataType type = (DataType) c[0];
      String chain = (String) c[1];
      assertTrue(explain(type, chain, (int) c[2], 64).fused(), () -> chain + " " + c[2]);
      assertFalse(explain(type, chain, (int) c[3], 64).fused(), () -> chain + " " + c[3]);
      assertTrue(explain(type, chain, (int) c[4], 128).fused(), () -> chain + " " + c[4]);
      assertFalse(explain(type, chain, (int) c[5], 128).fused(), () -> chain + " " + c[5]);
    }
  }

  @Test
  @DisplayName("a chain of adds fuses to 63 deep under a cap of 64 and to 64 under 128 "
      + "(VARKA-630)")
  void addChainFusesToTheCapLessTheCompare() {
    assertTrue(explain(DataTypes.IntegerType, "(X + 1)", 63, 64).fused());
    assertFalse(explain(DataTypes.IntegerType, "(X + 1)", 64, 64).fused());
    assertTrue(explain(DataTypes.IntegerType, "(X + 1)", 64, 128).fused());
  }

  @Test
  @DisplayName("structurally equal nodes still collapse: the chain's distinct nodes grow by a "
      + "constant a level")
  void equalNodesStillCollapse() {
    // Built twice, so no object is shared between the two: equality and the hash are structural.
    // Shallow, since the equality of two such copies still compares a shared node once per path
    // (VARKA-559.md, "What exists now"); within one compile a shared node is one object.
    int previous = -1;
    for (int depth = 1; depth <= 10; depth++) {
      VarkaVectorIR one = coalesceChain(depth, LaneType.LONG);
      VarkaVectorIR two = coalesceChain(depth, LaneType.LONG);
      assertEquals(one, two);
      assertEquals(one.hashCode(), two.hashCode());
      var structural = new java.util.HashSet<>(objectsUnder(one));
      structural.addAll(objectsUnder(two));
      // Per level a compare, two null tests, a choice of tests and two choices; the null tests
      // are equal at every level, so a level adds four distinct nodes.
      int distinct = structural.size();
      if (previous >= 0) {
        assertEquals(4, distinct - previous, "distinct nodes added at depth " + depth);
      }
      previous = distinct;
    }
  }

  @Test
  @DisplayName("two entries' equal chains interned together are one object, in linear time")
  void internedCopiesAreOneObject() {
    // Two copies built apart at a depth where comparing them with equals walks every path (2^60
    // of them): interned through one table they are the same object, and a hash set that meets
    // the second finds the first by identity.
    var interner = new VarkaVectorIR.Interner();
    assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
      VarkaVectorIR one = interner.intern(coalesceChain(60, LaneType.LONG));
      VarkaVectorIR two = interner.intern(coalesceChain(60, LaneType.LONG));
      assertSame(one, two, "the two copies are one object");
      var seen = new HashSet<VarkaVectorIR>();
      for (VarkaVectorIR node : objectsUnder(one)) {
        assertTrue(seen.add(node));
      }
      for (VarkaVectorIR node : objectsUnder(two)) {
        assertFalse(seen.add(node));
      }
      // 4 nodes a level, the three columns, the two null tests and the root's compare.
      assertEquals(4 * 60 + 3 + 2 + 1, seen.size());
      assertEquals(0, interner.refusals(), "no node type refuses its rebuild");
    }, () -> "interning two 60-level chains took over 20 s");
  }

  @Test
  @DisplayName("interning gives equal narrow widenings of two entries one object, and the plan "
      + "still refuses the entry that reads it as a value (Analysis.validityOnlyWidenings)")
  void internedNarrowWideningStaysRefusedWhereReadAsAValue() {
    // Analysis.validityOnlyWidenings is an identity set of the narrow widenings a long-lane null
    // test reads for the word alone, and its lane rule admits a narrow node found in it. Entry A
    // below tests such a chain; entry B reads an equal widening as a value. Built apart they are
    // two objects, and B's read misses the set; interned they are one object, and a read of it
    // would hit the set A filled. So the set cannot be what refuses B: the plan does, per root,
    // before any Analysis (VarkaKernelPlan.loweredAtLong: a narrow widening has the role NONE,
    // which no reader takes), and interning does not change what it sees of a root.
    var column = new ColumnRef(0, LaneType.BYTE);
    var other = new ColumnRef(1, LaneType.LONG);
    var third = new ColumnRef(2, LaneType.LONG);
    java.util.function.Supplier<VarkaVectorIR> chain = () -> new WidenLane(
        new WidenLane(new WidenLane(column, LaneType.SHORT), LaneType.INT), LaneType.LONG);
    VarkaVectorIR entryA = new VarkaCondNodes.Or(new IsNotNull(chain.get()),
        new Compare(CompareOp.LT, other, third));
    VarkaVectorIR entryB = new Compare(CompareOp.LT, chain.get(), other);
    var options = VarkaEmitOptions.DEFAULTS;
    String refusal = "a narrow value under a bigint kernel has no lowering";
    // Without interning: A fuses alone, B is refused alone, and so is the pair.
    assertEquals(java.util.Optional.empty(), VarkaKernelPlan.refusalOf(List.of(entryA), options));
    assertEquals(java.util.Optional.of(refusal),
        VarkaKernelPlan.refusalOf(List.of(entryB), options));
    assertEquals(java.util.Optional.of(refusal),
        VarkaKernelPlan.refusalOf(List.of(entryA, entryB), options));
    // Interned through one table: the narrow widening of the two is one object, and the plan's
    // answers do not move.
    var interner = new VarkaVectorIR.Interner();
    VarkaVectorIR a = interner.intern(entryA);
    VarkaVectorIR b = interner.intern(entryB);
    assertSame(narrowWidening(a), narrowWidening(b));
    assertEquals(java.util.Optional.empty(), VarkaKernelPlan.refusalOf(List.of(a), options));
    assertEquals(java.util.Optional.of(refusal), VarkaKernelPlan.refusalOf(List.of(b), options));
    assertEquals(java.util.Optional.of(refusal),
        VarkaKernelPlan.refusalOf(List.of(a, b), options));
    assertEquals(0, interner.refusals());
  }

  @Test
  @DisplayName("interning equal siblings into one object moves no emitted byte (Slots.sameNode "
      + "skips one edge, not both)")
  void internedEqualSiblingsEmitTheSameBytes() {
    // Slots.sameNode and VarkaRangeAnalysis.restricted compare nodes by identity, to skip or
    // bare one edge of a node, and an interned node whose two children are equal has them as one
    // object. The skip walks clear the skipped edge at its first match, so the second edge to the
    // object is followed, as it was for two objects; and the range guard runs before the
    // interning. Add_months whose count is its date, under a calendar field, is the shape the
    // walks' comments name.
    var date = new ColumnRef(0);
    java.util.function.Supplier<VarkaVectorIR> months = () ->
        new VarkaChronoNodes.AddMonths(new ColumnRef(0), new ColumnRef(0));
    List<List<VarkaVectorIR>> shapes = List.of(
        List.of(months.get()),
        List.of(new VarkaChronoNodes.Year(months.get()), new VarkaChronoNodes.Year(months.get())),
        List.of(new VarkaChoiceNodes.Greatest(months.get(), new VarkaChronoNodes.AddMonths(date,
            date)),
            new VarkaDateNodes.DayOfWeek(months.get())));
    for (var options : List.of(VarkaMatrixRuns.BASE, VarkaEmitOptions.DEFAULTS)) {
      for (List<VarkaVectorIR> roots : shapes) {
        var interner = new VarkaVectorIR.Interner();
        List<VarkaVectorIR> interned = roots.stream().map(interner::intern).toList();
        byte[] raw = VarkaLoopEmitter.emit("Raw", roots, 1, 0, null, null, options);
        byte[] shared = VarkaLoopEmitter.emit("Raw", interned, 1, 0, null, null, options);
        assertArrayEquals(raw, shared, () -> "interning moved the bytes of " + roots);
      }
    }
  }

  /** The narrow widening, byte to short, under {@code root}'s first null test or compare. */
  private static VarkaVectorIR narrowWidening(VarkaVectorIR root) {
    VarkaVectorIR v = switch (root) {
      case VarkaCondNodes.Or o -> ((IsNotNull) o.left()).child();
      case Compare c -> c.left();
      default -> throw new IllegalArgumentException(root.toString());
    };
    while (!(v instanceof WidenLane w && w.laneType() == LaneType.SHORT)) {
      v = ((WidenLane) v).child();
    }
    return v;
  }

  @Test
  @DisplayName("every node with a child caches the hash its components give, last")
  void everyInnerNodeCachesItsHash() throws ReflectiveOperationException {
    var types = new ArrayList<Class<?>>();
    var todo = new ArrayDeque<Class<?>>(List.of(VarkaVectorIR.class));
    while (!todo.isEmpty()) {
      Class<?> c = todo.pop();
      if (c.isRecord()) {
        types.add(c);
      } else if (c.getPermittedSubclasses() != null) {
        todo.addAll(List.of(c.getPermittedSubclasses()));
      }
    }
    var nodes = new ArrayList<>(objectsUnder(coalesceChain(4, LaneType.LONG)));
    int inner = 0;
    for (Class<?> type : types) {
      RecordComponent[] components = type.getRecordComponents();
      if (Arrays.stream(components).noneMatch(VarkaVectorIRSharingSuite::carriesChild)) {
        continue;
      }
      inner++;
      RecordComponent last = components[components.length - 1];
      assertEquals("hash", last.getName(), type.getSimpleName() + "'s last component");
      assertEquals(int.class, last.getType(), type.getSimpleName() + ".hash");
      assertEquals(type, type.getMethod("hashCode").getDeclaringClass(),
          type.getSimpleName() + " returns its cached hash");
      nodes.add(anyNodeOf(type));
    }
    assertTrue(inner >= 47, "inner node types found: " + inner);
    // The value, of a chain's nodes and one of each inner type: the records' formula without hash.
    for (VarkaVectorIR node : nodes) {
      RecordComponent[] components = node.getClass().getRecordComponents();
      int h = 0;
      int n = components.length;
      n -= n > 0 && components[n - 1].getName().equals("hash") ? 1 : 0;
      for (int i = 0; i < n; i++) {
        h = 31 * h + Objects.hashCode(components[i].getAccessor().invoke(node));
      }
      assertEquals(h, node.hashCode(), () -> node.getClass().getSimpleName());
    }
  }

  /** Whether {@code rc} holds IR nodes: one child, or a magnitude list of them. */
  private static boolean carriesChild(RecordComponent rc) {
    if (VarkaVectorIR.class.isAssignableFrom(rc.getType())) {
      return true;
    }
    return rc.getType() == List.class
        && rc.getGenericType() instanceof ParameterizedType p
        && p.getActualTypeArguments()[0] == VarkaVectorIR.class;
  }

  /** A child list of IR nodes, or a value list's placeholder. */
  private static List<?> childList(RecordComponent rc, VarkaVectorIR column) {
    return rc.getGenericType() instanceof ParameterizedType p
        && p.getActualTypeArguments()[0] == VarkaVectorIR.class
        ? List.of(column, column) : List.of(1, 2);
  }

  /**
   * A node of {@code type} over leaves, by reflection as {@code VarkaIrFuzzSuite.admitsLongLanes}
   * builds one: each lane and enum constant in turn until the constructor accepts, so a new node
   * type is built here unedited; {@code BoundedDivide} checks a pair it derives, and
   * {@code CanonicalBits} takes a canonicalisation, so both by hand.
   */
  private static VarkaVectorIR anyNodeOf(Class<?> type) throws ReflectiveOperationException {
    if (type == BoundedDivide.class) {
      return BoundedDivide.of(new ColumnRef(0, LaneType.INT), 3, 10);
    }
    // A pair product takes the two-word form: the reflective build below gives each int 1.
    if (type == VarkaDecimalNodes.PairMul.class) {
      VarkaVectorIR column = new ColumnRef(0, LaneType.LONG);
      return new VarkaDecimalNodes.PairMul(column, column, column, column, 2, 0, false);
    }
    // A table lookup takes an index it can prove in range, never a leaf.
    if (type == VarkaMathNodes.TableLookup.class) {
      return VarkaMathNodes.TableLookup.of(new VarkaConversionNodes.NarrowLane(
          new VarkaIntNodes.BitOp(
          VarkaVectorIR.BitOpKind.AND, new ColumnRef(0, LaneType.LONG),
          new VarkaLeafNodes.WordConst(1))), 1.0, 2.0);
    }
    // The bits of a floating value take its canonicalisation, never a leaf.
    if (type == VarkaHashNodes.CanonicalBits.class) {
      return new VarkaHashNodes.CanonicalBits(
          VarkaRoundingNodes.CanonicalFloat.of(new ColumnRef(0, LaneType.FLOAT)));
    }
    // A rounding's mode and result must agree with its double child, a pair the reflective
    // build below cannot reach: its lane and enum indices run in step.
    if (type == VarkaRoundingNodes.RoundToIntegral.class) {
      return new VarkaRoundingNodes.RoundToIntegral(VarkaVectorIR.RoundMode.FLOOR,
          new ColumnRef(0, LaneType.DOUBLE), LaneType.LONG);
    }
    RecordComponent[] components = type.getRecordComponents();
    Class<?>[] signature =
        Arrays.stream(components).map(RecordComponent::getType).toArray(n -> new Class<?>[n]);
    Map<Class<?>, Object> fixed = Map.of(long.class, 1L, int.class, 1, boolean.class, false,
        BigInteger.class, BigInteger.ONE);
    for (LaneType lane : LaneType.values()) {
      VarkaVectorIR column = new ColumnRef(0, lane);
      // Every constant of the IR's largest enum, MathFn, whose two-operand members come last and
      // are the only ones MathBinary takes (VARKA-358).
      for (int k = 0; k < VarkaVectorIR.MathFn.values().length; k++) {
        Object[] args = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
          Class<?> t = signature[i];
          args[i] = t == Cond.class ? new Compare(CompareOp.LT, column, column)
              : VarkaVectorIR.class.isAssignableFrom(t) ? column
              : t == List.class ? childList(components[i], column)
              : t.isEnum() ? t.getEnumConstants()[k % t.getEnumConstants().length]
              : Objects.requireNonNull(fixed.get(t), type.getSimpleName() + "."
                  + components[i].getName() + ": a component type this test cannot build");
        }
        try {
          return (VarkaVectorIR) type.getDeclaredConstructor(signature).newInstance(args);
        } catch (InvocationTargetException e) {
          if (!(e.getCause() instanceof IllegalArgumentException)) {
            throw e;
          }
        }
      }
    }
    return fail(type.getSimpleName() + " refuses leaves on every lane");
  }

  @Test
  @DisplayName("the canonical constructor recomputes the hash it is given")
  void canonicalConstructorIgnoresItsHash() {
    VarkaVectorIR a = new ColumnRef(0, LaneType.INT);
    VarkaVectorIR b = new ColumnRef(1, LaneType.INT);
    assertEquals(new Compare(CompareOp.LT, a, b), new Compare(CompareOp.LT, a, b, 12345));
    assertEquals(new Compare(CompareOp.LT, a, b).hash(), new Compare(CompareOp.LT, a, b, 7).hash());
  }
}
