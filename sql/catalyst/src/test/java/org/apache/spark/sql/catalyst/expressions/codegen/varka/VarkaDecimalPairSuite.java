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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalStoreTables.label;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalValueSuite.compile;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalValueSuite.seq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;

import scala.runtime.BoxedUnit;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.FieldVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.SparkArithmeticException;
import org.apache.spark.sql.catalyst.expressions.Add;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.EvalMode$;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.GreaterThan;
import org.apache.spark.sql.catalyst.expressions.IsNull;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext$;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaPredicate;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaConjunctSpec;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.util.ArrowUtils;

/**
 * The comparisons and null tests of decimals wider than 18 digits (`m8/VARKA-359.md` 3 item 2),
 * and the sums and differences under them and as outputs (`m8/VARKA-360.md` 3 item 1),
 * compiled from SQL by the real compiler, each value read as the two words of its unscaled value
 * ({@code DecimalWords.compare}), and run over Arrow decimal vectors at the word edges: a low
 * word with its sign bit set under a high word of 0 (where a signed low compare is wrong), equal
 * high words with low words either side of {@code 2^63}, a high word of -1, a low word of 0 under
 * each high word, the precision's bounds, and every null pattern of two operands.
 *
 * <p>The oracle is Spark's own expression, evaluated over the same values, three-valued: the
 * kernel's condition is written as its one or zero, null where it is unknown. Every kernel runs
 * at two, four and eight long lanes and at the preferred species, so the edges meet the loop and
 * the epilogue. In a JVM of its own, for the several species (VARKA-246).
 */
@VarkaSuite(ownJvm = true)
public final class VarkaDecimalPairSuite {

  private static final int[] WIDTHS = {1, 2, 4, 8};
  private static final List<String> OPS = List.of("<", "<=", ">", ">=", "=", "<>", "<=>");
  private static final BigInteger TWO_63 = BigInteger.ONE.shiftLeft(63);
  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);

  /** The reason class K declines a pair rescaled by more than 18 digits. */
  private static String cappedRescalePast18(String what) {
    return "a decimal " + what + " capped at 38 digits over a wide operand rescaled by more "
        + "than 18 digits is no row's in this milestone";
  }

  private static final String CAPPED_RESCALE_PAST_18 = cappedRescalePast18("sum");
  private static final String CAPPED_RESCALE_PAST_18_DIFF = cappedRescalePast18("difference");

  /** The options of a kernel test of a wide decimal shape. A tree deeper than the long
   *  lane's cap of 16 (VARKA-360.md 11.3 decision 5); more than MAX_FUSED_NODES = 64
   *  distinct ops, the emitter's cap on a kernel where the byte budget is off (the matrix
   *  configuration methodByteBudget=0); and a body past the method budget where sharing
   *  is off (cse=false). #1798's suites pin the last two for the same reasons. */
  static final VarkaEmitOptions DEEP = VarkaMatrixRuns.BASE.withMaxChainDepth(64)
      .withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
      .withCse(VarkaEmitOptions.DEFAULTS.cse());

  /**
   * The session's auto cap with every other size bound pinned, #1798's auto options: four long
   * lanes at any host, so 256 bits whatever its species, the long lane's own cap of 64
   * ({@link VarkaEmitBudget#AUTO_CHAIN_DEPTH}), and the defaults' byte budget and sharing, so
   * that under the matrix's {@code methodByteBudget=0} or {@code cse=false} a size decline is
   * the cap's alone. The products' class sweep compiles under it (`VARKA-363.md` 363b2 test 8).
   */
  static final VarkaEmitOptions AUTO_CAP = VarkaMatrixRuns.BASE
      .withMaxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH)
      .withValidityByWidth(true).withChainCapLongBits(0).withLanesOverride(4)
      .withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
      .withCse(VarkaEmitOptions.DEFAULTS.cse());

  /** A row of the two columns: each one's unscaled value, or null. */
  record Row(BigInteger a, BigInteger b) { }

  private static BigInteger bound(DecimalType t) {
    return BigInteger.TEN.pow(t.precision()).subtract(BigInteger.ONE);
  }

  /** The word edges a value of {@code t} can hold, each at most {@code 10^p - 1} in magnitude. */
  private static List<BigInteger> edges(DecimalType t) {
    BigInteger one = BigInteger.ONE;
    var all = List.of(BigInteger.ZERO, one, one.negate(), TWO_63.subtract(one), TWO_63,
        TWO_63.add(one), TWO_63.negate(), TWO_63.negate().subtract(one), TWO_64.subtract(one),
        TWO_64, TWO_64.add(TWO_63).subtract(one), TWO_64.add(TWO_63), TWO_64.negate(),
        TWO_64.negate().subtract(one), TWO_64.negate().add(TWO_63), bound(t), bound(t).negate());
    var held = new LinkedHashSet<BigInteger>();
    for (BigInteger v : all) {
      if (v.abs().compareTo(bound(t)) <= 0) {
        held.add(v);
      }
    }
    return List.copyOf(held);
  }

  /**
   * The edges of a {@code BIGINT} rescaled by {@code 10^k} for every {@code k} from 1 to 18: the
   * long's bounds, zero and one each way, the word halves, and each side of {@code 2^63 / 10^k}
   * and {@code 2^64 / 10^k} in both signs, where the product leaves the long and where its low
   * word wraps, so that both words of the 128-bit product carry bits.
   */
  private static List<BigInteger> longEdges() {
    var held = new LinkedHashSet<BigInteger>();
    for (long v : new long[] {0L, 1L, -1L, Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE,
        Long.MAX_VALUE - 1, 1L << 32, -(1L << 32), (1L << 32) - 1}) {
      held.add(BigInteger.valueOf(v));
    }
    for (int k = 1; k <= 18; k++) {
      BigInteger c = BigInteger.TEN.pow(k);
      for (BigInteger edge : List.of(TWO_63.divide(c), TWO_64.divide(c))) {
        for (BigInteger v : List.of(edge, edge.add(BigInteger.ONE))) {
          held.add(v);
          held.add(v.negate());
        }
      }
    }
    return List.copyOf(held);
  }

  /** The edges of a column of type {@code t}: a decimal's, or a {@code BIGINT}'s. */
  static List<BigInteger> edges(DataType t) {
    return t instanceof DecimalType d ? edges(d) : longEdges();
  }

  /** The largest magnitude a column of type {@code t} holds. */
  static BigInteger bound(DataType t) {
    return t instanceof DecimalType d ? bound(d) : TWO_63;
  }

  /** The largest value a column of {@code t} holds at its own sign: a long column's 2^63
   *  magnitude lives only at Long.MIN_VALUE, so a value placed in either sign is at most
   *  Long.MAX_VALUE. */
  private static BigInteger representable(DataType t) {
    return t instanceof DecimalType d ? bound(d) : BigInteger.valueOf(Long.MAX_VALUE);
  }

  /** Every ordered pair of the two types' edges, then every null pattern beside a few. */
  static List<Row> rows(DataType ta, DecimalType tb) {
    var rows = new ArrayList<Row>();
    for (BigInteger a : edges(ta)) {
      for (BigInteger b : edges(tb)) {
        rows.add(new Row(a, b));
      }
    }
    BigInteger both = representable(ta).min(representable(tb));
    for (BigInteger v : List.of(BigInteger.ZERO, both, both.negate())) {
      rows.add(new Row(null, v));
      rows.add(new Row(v, null));
    }
    rows.add(new Row(null, null));
    return rows;
  }

  /**
   * {@link #rows} without a null, so that a kernel's null-free (dense) body meets the edges too:
   * every batch of {@link #rows} holds nulls, and takes the masked body.
   */
  private static List<Row> dense(List<Row> rows) {
    return rows.stream().filter(r -> r.a() != null && r.b() != null).toList();
  }

  /** The column {@code a} of {@code BIGINT}: each row's long, eight bytes a slot. */
  private static BigIntVector longVector(String name, List<Row> rows, boolean left,
      BufferAllocator allocator) {
    var v = new BigIntVector(name, allocator);
    v.allocateNew(rows.size());
    for (int i = 0; i < rows.size(); i++) {
      BigInteger u = left ? rows.get(i).a() : rows.get(i).b();
      if (u == null) {
        v.setNull(i);
      } else {
        v.set(i, u.longValueExact());
      }
    }
    v.setValueCount(rows.size());
    return v;
  }

  /** The Arrow vector of column {@code a} ({@code left}) or {@code b}, of type {@code type}. */
  private static FieldVector column(String name, List<Row> rows, boolean left, DataType type,
      BufferAllocator allocator) {
    return type instanceof DecimalType d ? vector(name, rows, left, d, allocator)
        : longVector(name, rows, left, allocator);
  }

  private static DecimalVector vector(String name, List<Row> rows, boolean left,
      DecimalType type, BufferAllocator allocator) {
    var v = new DecimalVector(name, allocator, type.precision(), type.scale());
    v.allocateNew(rows.size());
    for (int i = 0; i < rows.size(); i++) {
      BigInteger u = left ? rows.get(i).a() : rows.get(i).b();
      if (u == null) {
        v.setNull(i);
      } else {
        DecimalWords w = DecimalWords.of(u);
        v.getDataBuffer().setLong(i * 16L, w.lo());
        v.getDataBuffer().setLong(i * 16L + 8, w.hi());
        v.setIndexDefined(i);
      }
    }
    v.setValueCount(rows.size());
    return v;
  }

  private static Object value(BigInteger unscaled, DataType t) {
    if (unscaled == null) {
      return null;
    }
    return t instanceof DecimalType d
        ? Decimal.apply(new BigDecimal(unscaled, d.scale()), d.precision(), d.scale())
        : (Object) unscaled.longValueExact();
  }

  /**
   * Runs {@code compiled}'s one condition as its one or zero over the columns {@code a} and
   * {@code b} at {@code lanes}, and returns per row 1, 0, or null where it is unknown.
   */
  private static Long[] answers(CompiledVarkaPredicate compiled, List<Row> rows, DataType ta,
      DecimalType tb, VarkaEmitOptions options, int lanes) {
    var got = new Long[rows.size()];
    int status = runCondition(compiled, rows, ta, tb, options, lanes, got);
    assertEquals(0, status, "an in-precision batch runs");
    return got;
  }

  /**
   * Runs {@code compiled}'s one condition as {@link #answers} does, fills {@code got} with each
   * row's 1, 0 or null, and returns the kernel's status.
   */
  private static int runCondition(CompiledVarkaPredicate compiled, List<Row> rows,
      DataType ta, DecimalType tb, VarkaEmitOptions options, int lanes, Long[] got) {
    var fused = compiled.fused();
    assertEquals(1, fused.outputs().size());
    long[] lits = new long[fused.longLiterals().size()];
    for (int i = 0; i < lits.length; i++) {
      lits[i] = fused.longLiterals().get(i);
    }
    VarkaVectorIR root = new CondValue((Cond) fused.outputs().get(0), LaneType.LONG);
    List<Integer> ordinals = fused.inputOrdinals();
    var emitted = VarkaEmitterFixtures.emit(List.of(root), ordinals.size(), lits.length,
        options.withLanesOverride(lanes));
    VarkaFusedKernel kernel = VarkaEmitterFixtures.load(emitted).kernel();
    int length = rows.size();
    int inputs = ordinals.size();
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-decimal-pair", 0, Long.MAX_VALUE);
        FieldVector va = column("a", rows, true, ta, allocator);
        FieldVector vb = column("b", rows, false, tb, allocator);
        var arena = Arena.ofConfined()) {
      FieldVector[] byOrdinal = {va, vb};
      long[] srcData = new long[inputs];
      long[] srcValidity = new long[inputs];
      int[] nullCounts = new int[inputs];
      long[] inStride = new long[inputs];
      for (int i = 0; i < inputs; i++) {
        FieldVector v = byOrdinal[ordinals.get(i)];
        srcData[i] = v.getDataBuffer().memoryAddress();
        nullCounts[i] = v.getNullCount();
        srcValidity[i] = nullCounts[i] == length ? 0L : v.getValidityBuffer().memoryAddress();
        inStride[i] = v instanceof BigIntVector ? 8L : 16L;
      }
      long wordBytes = ((length + 63) / 64) * 8L;
      MemorySegment out = arena.allocate(length * 8L, 64);
      MemorySegment outValid = arena.allocate(wordBytes, 64);
      long[] outData = {out.address()};
      long[] outValidity = {outValid.address()};
      long[] outStride = {8L};
      int status = VarkaKernelChecks.sanitized(kernel, length, inStride, outStride, srcData,
          srcValidity, outData, outValidity,
          scratch -> kernel.run(srcData, srcValidity, nullCounts, outData, outValidity,
              new int[0], lits, length, scratch));
      for (int i = 0; i < length; i++) {
        boolean valid = (outValid.get(ValueLayout.JAVA_LONG, (i >>> 6) * 8L) >>> (i & 63) & 1L)
            != 0;
        got[i] = valid ? out.get(ValueLayout.JAVA_LONG, i * 8L) : null;
      }
      return status;
    }
  }

  /**
   * Compiles {@code sql} over {@code a} of {@code ta} and {@code b} of {@code tb}, runs it over
   * {@link #rows} at every width, and holds each row's answer to Spark's evaluation of the same
   * expression, its {@code nullif} and {@code nullifzero} replaced, as they have no evaluation of
   * their own.
   */
  static void check(String sql, DataType ta, DecimalType tb) {
    check(sql, ta, tb, VarkaMatrixRuns.BASE);
  }

  private static void check(String sql, DataType ta, DecimalType tb, VarkaEmitOptions options) {
    check(sql, ta, tb, rows(ta, tb), options);
  }

  /** {@link #check(String, DataType, DecimalType)} over {@code rows} instead of the edges'. */
  static void check(String sql, DataType ta, DecimalType tb, List<Row> rows) {
    check(sql, ta, tb, rows, VarkaMatrixRuns.BASE);
  }

  /** The same over {@code rows}, kernels emitted under {@code options}. */
  static void check(String sql, DataType ta, DecimalType tb, List<Row> rows,
      VarkaEmitOptions options) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    Expression e = VarkaSqlResolve.parse(sql, seq(columns));
    CompiledVarkaPredicate compiled = VarkaExpressionCompiler.compilePredicate(e, seq(columns),
            options, VarkaAdmission.NO_HOST_REFUSAL)
        .orElseThrow(() -> new AssertionError(sql + " does not fuse: "
            + VarkaExpressionCompiler.explainPredicate(e, seq(columns), options,
                VarkaAdmission.NO_HOST_REFUSAL)));
    assertTrue(compiled.residualConjuncts().isEmpty(), () -> sql + " leaves a residual");
    Expression bound = VarkaSqlResolve.bind(VarkaSqlResolve.replaced(e), seq(columns));
    for (List<Row> each : List.of(rows, dense(rows))) {
      checkRows(sql, compiled, bound, each, ta, tb, options);
    }
  }

  private static void checkRows(String sql, CompiledVarkaPredicate compiled, Expression bound,
      List<Row> rows, DataType ta, DecimalType tb, VarkaEmitOptions options) {
    for (int lanes : WIDTHS) {
      Long[] got = answers(compiled, rows, ta, tb, options, lanes);
      for (int i = 0; i < rows.size(); i++) {
        Row r = rows.get(i);
        Object spark = bound.eval(new GenericInternalRow(new Object[] {value(r.a(), ta),
            value(r.b(), tb)}));
        Long want = spark == null ? null : ((Boolean) spark ? 1L : 0L);
        int row = i;
        assertEquals(want, got[i], () -> sql + " over " + ta.simpleString() + ", "
            + tb.simpleString() + " " + label(lanes) + ", row " + row + ": " + r);
      }
    }
  }

  /** Holds that {@code sql}'s kernel hands the batch of {@code rows} on, at every width. */
  static void checkDeclines(String sql, DataType ta, DecimalType tb, List<Row> rows,
      VarkaEmitOptions options) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    CompiledVarkaPredicate compiled = VarkaExpressionCompiler.compilePredicate(
        VarkaSqlResolve.parse(sql, seq(columns)), seq(columns), options,
        VarkaAdmission.NO_HOST_REFUSAL)
        .orElseThrow(() -> new AssertionError(sql + " does not fuse"));
    for (int lanes : WIDTHS) {
      int status = runCondition(compiled, rows, ta, tb, options, lanes, new Long[rows.size()]);
      assertTrue(status != 0, () -> sql + " answered " + rows + " " + label(lanes));
    }
  }

  /**
   * {@link #check} for a condition whose kernel may decline a batch, as
   * {@link #storedOrDeclined} is for a stored shape: the rows Spark answers run as one batch and
   * must match; each row Spark raises on runs between three rows that fit, and that batch must
   * end with STATUS_VALUE_RANGE set.
   */
  private static void checkedOrDeclined(String sql, DecimalType ta, DecimalType tb,
      VarkaEmitOptions options) {
    checkedOrDeclined(sql, ta, tb, rows(ta, tb), options);
  }

  /**
   * {@link #checkedOrDeclined} over {@code rows} instead of the types' edges, for a checked
   * product's witness and bound rows ({@link VarkaDecimalProductSuite}).
   */
  static void checkedOrDeclined(String sql, DataType ta, DecimalType tb, List<Row> rows,
      VarkaEmitOptions options) {
    checkedOrDeclined(sql, ta, tb, rows, options, VarkaFusedKernel.STATUS_VALUE_RANGE);
  }

  /** The same, a batch Spark raises on ending with {@code refusal} set in its status. */
  static void checkedOrDeclined(String sql, DataType ta, DecimalType tb, List<Row> rows,
      VarkaEmitOptions options, int refusal) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    Expression e = VarkaSqlResolve.parse(sql, seq(columns));
    CompiledVarkaPredicate compiled = VarkaExpressionCompiler.compilePredicate(e, seq(columns),
            options, VarkaAdmission.NO_HOST_REFUSAL)
        .orElseThrow(() -> new AssertionError(sql + " does not fuse"));
    assertTrue(compiled.residualConjuncts().isEmpty(), () -> sql + " leaves a residual");
    Expression bound = VarkaSqlResolve.bind(VarkaSqlResolve.replaced(e), seq(columns));
    var answered = new ArrayList<Row>();
    var raised = new ArrayList<Row>();
    for (Row r : rows) {
      try {
        bound.eval(new GenericInternalRow(new Object[] {value(r.a(), ta), value(r.b(), tb)}));
        answered.add(r);
      } catch (SparkArithmeticException overflow) {
        raised.add(r);
      }
    }
    assertTrue(answered.size() >= 3, () -> sql + ": three rows that fit");
    assertTrue(!raised.isEmpty(), () -> sql + ": a row that overflows");
    checkRows(sql, compiled, bound, answered, ta, tb, options);
    for (Row r : raised) {
      List<Row> batch = List.of(answered.get(0), r, answered.get(1), answered.get(2));
      for (int lanes : WIDTHS) {
        int status = runCondition(compiled, batch, ta, tb, options, lanes, new Long[4]);
        assertTrue((status & refusal) != 0,
            () -> sql + " " + label(lanes) + ": the batch of " + r + " must decline");
      }
    }
  }

  @Test
  @DisplayName("the comparisons of two wide columns answer as Spark on the word edges, at 19, "
      + "20 and 38 digits")
  void comparisonsOfTwoWideColumns() {
    for (int p : new int[] {19, 20, 38}) {
      var t = new DecimalType(p, 2);
      for (String op : OPS) {
        check("a " + op + " b", t, t);
      }
    }
  }

  @Test
  @DisplayName("a narrower side at one scale is widened into the pair: a 64-bit decimal by its "
      + "sign extension, a wide one by keeping its words")
  void widenedSides() {
    var wide = new DecimalType(38, 2);
    for (DecimalType narrow : List.of(new DecimalType(18, 2), new DecimalType(19, 2))) {
      for (String op : OPS) {
        check("a " + op + " b", narrow, wide);
        check("b " + op + " a", narrow, wide);
      }
    }
  }

  @Test
  @DisplayName("a literal wider than a long takes its two words in two slots of the long table, "
      + "and one of a smaller scale is folded at the column's")
  void wideLiterals() {
    var t = new DecimalType(38, 2);
    for (BigInteger u : List.of(TWO_64.add(TWO_63), TWO_63.negate().subtract(BigInteger.ONE),
        bound(t).negate())) {
      String literal = new BigDecimal(u, t.scale()).toPlainString();
      for (String op : OPS) {
        check("a " + op + " " + literal, t, t);
      }
      DecimalWords w = DecimalWords.of(u);
      List<Attribute> columns = List.of(VarkaSqlResolve.column("a", t));
      List<Long> slots = compile("a < " + literal, columns).fused().longLiterals();
      assertTrue(slots.contains(w.lo()) && slots.contains(w.hi()), () -> literal + ": " + slots);
    }
    // A literal of a smaller scale arrives under coercion's cast up, folded with it.
    for (String op : OPS) {
      check("a " + op + " 1.5", t, t);
    }
  }

  @Test
  @DisplayName("the null tests of a wide column, of a widening cast, a choice, a pick, a negation "
      + "or an abs over one read its validity, and a sum capped at 38 digits or a lowering "
      + "cast declines")
  void nullTests() {
    var t = new DecimalType(20, 2);
    for (String sql : List.of("a IS NULL", "a IS NOT NULL", "CAST(a AS DECIMAL(38, 2)) IS NULL",
        "b IS NOT NULL", "IF(a > 0, a, b) IS NULL", "coalesce(a, b) IS NULL",
        "greatest(a, b) IS NOT NULL", "least(b, a) IS NULL",
        "CASE WHEN a > 0 THEN b WHEN a < 0 THEN a ELSE b END IS NULL", "-b IS NULL",
        "abs(b) IS NOT NULL")) {
      check(sql, t, new DecimalType(38, 2));
    }
    // Each can raise, or null a row whose leaves are valid: a sum Spark caps at 38 digits, here
    // DECIMAL(39, 2) exact, by overflowing, and a lowering cast likewise. A sum within 38 digits
    // cannot, and its null test fuses (wideSumsAndDifferences).
    for (String sql : List.of("(a + b) IS NULL", "CAST(b AS DECIMAL(20, 2)) IS NULL")) {
      String reason = decline(sql, t, new DecimalType(38, 2));
      assertTrue(reason.contains("row"), () -> sql + ": " + reason);
    }
  }

  @Test
  @DisplayName("the null family's null tests over wide decimals answer as Spark: the NULL of "
      + "nullif and nullifzero and a missing ELSE are never valid, under a choice, a coalesce or "
      + "a pick")
  void nullFamilyNullTests() {
    // The null constant and the missing ELSE hold no words; their validity is false, and the
    // value's is the choice's condition picking its branches' (VARKA-578). The word edges make
    // nullif's a = b and the CASE's a < b turn on the high word and on the low word alone.
    var t = new DecimalType(20, 2);
    for (DecimalType tb : List.of(t, new DecimalType(38, 2))) {
      for (String sql : List.of("nullif(a, b) IS NULL", "nullif(b, a) IS NOT NULL",
          "nullifzero(a) IS NULL", "nullifzero(b) IS NOT NULL",
          "CASE WHEN a < b THEN a END IS NULL",
          "CASE WHEN a < b THEN b WHEN a > b THEN a END IS NOT NULL",
          "IF(a IS NULL, b, NULL) IS NULL", "nvl2(a, NULL, b) IS NOT NULL",
          "coalesce(nullif(a, b), b) IS NULL", "coalesce(a, NULL) IS NULL",
          "coalesce(CASE WHEN a > 0 THEN a END, nullif(b, a)) IS NOT NULL",
          "greatest(nullif(a, b), NULL) IS NULL", "least(a, NULL, b) IS NOT NULL")) {
        check(sql, t, tb);
      }
    }
  }

  @Test
  @DisplayName("a wide negation and abs answer as Spark on the word edges, a low word of 0 "
      + "borrowing from the high word, and keep all 38 digits of a value at the bound")
  void negationAndAbs() {
    // Spark negates a wide value exactly (Decimal.unary_-, SPARK-45438), so -x and abs(x) of a
    // 38-digit value keep every digit; the edges hold 10^p - 1 and -(10^p - 1), and 2^64 and
    // -2^64, whose low word is 0.
    for (int p : new int[] {19, 20, 38}) {
      var t = new DecimalType(p, 2);
      for (String sql : List.of("-a < b", "-a = b", "-a <=> b", "abs(a) < b", "abs(a) = b",
          "abs(a) >= b", "-(-a) = a", "abs(-a) = abs(a)", "-abs(a) <= a", "b > -a")) {
        check(sql, t, t);
      }
    }
    // A narrower side under the negation is widened first, a 64-bit one by its sign extension.
    check("-a < b", new DecimalType(18, 2), new DecimalType(38, 2));
    check("abs(a) = b", new DecimalType(19, 2), new DecimalType(38, 2));
  }

  @Test
  @DisplayName("a wide IN answers as Spark: each literal's two words in the long table, a "
      + "literal past a long and the bound among them")
  void wideIn() {
    for (int p : new int[] {20, 38}) {
      var t = new DecimalType(p, 2);
      String list = String.join(", ", List.of(TWO_64.add(TWO_63), TWO_63, BigInteger.ZERO,
          TWO_64.negate(), bound(t).negate()).stream()
          .map(u -> new BigDecimal(u, t.scale()).toPlainString()).toList());
      check("a IN (" + list + ")", t, t);
      check("a NOT IN (" + list + ")", t, t);
      check("-b IN (" + list + ")", t, t);
    }
  }

  @Test
  @DisplayName("the wide choices and picks answer as Spark as compared values, word by word "
      + "under one condition: IF, CASE, coalesce, nvl, nullif, greatest and least")
  void choicesAndPicks() {
    var narrow = new DecimalType(20, 2);
    var wide = new DecimalType(38, 2);
    for (DecimalType ta : List.of(narrow, wide)) {
      for (String sql : List.of("IF(a < b, a, b) < b", "IF(a IS NULL, b, a) = b",
          "CASE WHEN a > 0 THEN a WHEN b > 0 THEN b ELSE -a END <= b",
          "CASE WHEN a < 0 THEN b END <=> a", "coalesce(a, b) <=> b", "nvl(a, b) > 0.00",
          "nullif(a, b) <=> a", "greatest(a, b) = a", "greatest(a, b) >= b", "least(a, b) < b",
          "least(a, b, -a) <=> least(-a, b)", "-greatest(a, b) <= abs(a)",
          "coalesce(nullif(a, b), -b) IN (0.00, 1.00)")) {
        check(sql, ta, wide);
      }
    }
  }

  /**
   * Runs {@code p}'s one output, a decimal pair's store, over the columns {@code a} and {@code b}
   * at {@code lanes}, emitted under {@code options}, and returns per row the unscaled value its
   * sixteen-byte slot holds, or null where the output's validity is clear.
   */
  private static BigInteger[] stored(CompiledVarkaProjection p, List<Row> rows, DataType ta,
      DecimalType tb, VarkaEmitOptions options, int lanes) {
    var got = new BigInteger[rows.size()];
    int status = run(p, rows, ta, tb, options, lanes, got);
    assertEquals(0, status, "an in-precision batch runs");
    return got;
  }

  /**
   * Runs {@code p}'s one output, a decimal's sixteen-byte store, over {@code rows} at
   * {@code lanes}, emitted under {@code options}, fills {@code got} with each row's unscaled
   * value or null, and returns the kernel's status.
   */
  private static int run(CompiledVarkaProjection p, List<Row> rows, DataType ta,
      DecimalType tb, VarkaEmitOptions options, int lanes, BigInteger[] got) {
    assertEquals(1, p.outputs().size());
    VarkaVectorIR root = p.outputs().get(0);
    assertTrue(root instanceof VarkaDecimalNodes.InterleaveDecimal
        || root instanceof VarkaDecimalNodes.WidenDecimal,
        () -> "not a decimal store: " + VarkaVectorIR.canonical(root));
    long[] lits = new long[p.longLiterals().size()];
    for (int i = 0; i < lits.length; i++) {
      lits[i] = p.longLiterals().get(i);
    }
    int[] intLits = p.literals().stream().mapToInt(Integer::intValue).toArray();
    List<Integer> ordinals = p.inputOrdinals();
    var emitted = VarkaEmitterFixtures.emit(List.of(root), ordinals.size(), lits.length,
        options.withLanesOverride(lanes));
    VarkaFusedKernel kernel = VarkaEmitterFixtures.load(emitted).kernel();
    int length = rows.size();
    int inputs = ordinals.size();
    try (BufferAllocator allocator =
        ArrowUtils.rootAllocator().newChildAllocator("varka-decimal-pair-store", 0,
            Long.MAX_VALUE);
        FieldVector va = column("a", rows, true, ta, allocator);
        FieldVector vb = column("b", rows, false, tb, allocator);
        var arena = Arena.ofConfined()) {
      FieldVector[] byOrdinal = {va, vb};
      long[] srcData = new long[inputs];
      long[] srcValidity = new long[inputs];
      int[] nullCounts = new int[inputs];
      long[] inStride = new long[inputs];
      for (int i = 0; i < inputs; i++) {
        FieldVector v = byOrdinal[ordinals.get(i)];
        srcData[i] = v.getDataBuffer().memoryAddress();
        nullCounts[i] = v.getNullCount();
        srcValidity[i] = nullCounts[i] == length ? 0L : v.getValidityBuffer().memoryAddress();
        inStride[i] = v instanceof BigIntVector ? 8L : 16L;
      }
      long wordBytes = ((length + 63) / 64) * 8L;
      MemorySegment out = arena.allocate(length * 16L, 64);
      MemorySegment outValid = arena.allocate(wordBytes, 64);
      long[] outData = {out.address()};
      long[] outValidity = {outValid.address()};
      long[] outStride = {16L};
      int status = VarkaKernelChecks.sanitized(kernel, length, inStride, outStride, srcData,
          srcValidity, outData, outValidity,
          scratch -> kernel.run(srcData, srcValidity, nullCounts, outData, outValidity,
              intLits, lits, length, scratch));
      for (int i = 0; i < length; i++) {
        boolean valid = (outValid.get(ValueLayout.JAVA_LONG, (i >>> 6) * 8L) >>> (i & 63) & 1L)
            != 0;
        got[i] = valid ? new DecimalWords(out.get(ValueLayout.JAVA_LONG, i * 16L),
            out.get(ValueLayout.JAVA_LONG, i * 16L + 8)).value() : null;
      }
      return status;
    }
  }

  /**
   * Compiles {@code sql}, a decimal wider than 18 digits, as a projection's one output over
   * {@code a} of {@code ta} and {@code b} of {@code tb}, runs its store over {@link #rows} at
   * every width, and holds each row's slot to Spark's evaluation of the same expression, read as
   * its unscaled value at the output's scale.
   */
  static void checkStored(String sql, DataType ta, DecimalType tb) {
    checkStored(sql, ta, tb, VarkaMatrixRuns.BASE);
  }

  static void checkStored(String sql, DataType ta, DecimalType tb, VarkaEmitOptions options) {
    List<Row> all = rows(ta, tb);
    for (List<Row> rows : List.of(all, dense(all))) {
      checkStored(sql, ta, tb, rows, options);
    }
  }

  /**
   * {@link #checkStored} over {@code rows} instead of the types' edges, for a cut's scale-1 ties
   * and seeded draws, which the edges do not hold.
   */
  static void checkStored(String sql, DataType ta, DecimalType tb, List<Row> rows,
      VarkaEmitOptions options) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    Expression e = VarkaSqlResolve.parse(sql, seq(columns));
    var type = (DecimalType) e.dataType();
    assertTrue(type.precision() > 18, () -> sql + " is not wide: " + type);
    checkOutput(sql, e, type, columns, ta, tb, rows, options);
  }

  /** {@link #checkStored} for a decimal within 18 digits, one long and its sign extension. */
  static void checkNarrowOutput(String sql, DataType ta, DecimalType tb, List<Row> rows,
      VarkaEmitOptions options) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    Expression e = VarkaSqlResolve.parse(sql, seq(columns));
    var type = (DecimalType) e.dataType();
    assertTrue(type.precision() <= 18, () -> sql + " is wide: " + type);
    checkOutput(sql, e, type, columns, ta, tb, rows, options);
  }

  private static void checkOutput(String sql, Expression e, DecimalType type,
      List<Attribute> columns, DataType ta, DecimalType tb, List<Row> rows,
      VarkaEmitOptions options) {
    NamedExpression entry = VarkaSqlResolve.named(e, "c");
    CompiledVarkaProjection p = VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns), options)
        .orElseThrow(() -> new AssertionError(sql + " does not fuse as an output"));
    Expression bound = VarkaSqlResolve.bind(VarkaSqlResolve.replaced(e), seq(columns));
    checkStoredRows(sql, p, bound, type, rows, ta, tb, options);
  }

  private static void checkStoredRows(String sql, CompiledVarkaProjection p, Expression bound,
      DecimalType type, List<Row> rows, DataType ta, DecimalType tb,
      VarkaEmitOptions options) {
    for (int lanes : WIDTHS) {
      BigInteger[] got = stored(p, rows, ta, tb, options, lanes);
      for (int i = 0; i < rows.size(); i++) {
        Row r = rows.get(i);
        Object spark = bound.eval(new GenericInternalRow(new Object[] {value(r.a(), ta),
            value(r.b(), tb)}));
        BigInteger want = spark == null ? null
            : ((Decimal) spark).toJavaBigDecimal().setScale(type.scale()).unscaledValue();
        int row = i;
        assertEquals(want, got[i], () -> sql + " over " + ta.simpleString() + ", "
            + tb.simpleString() + " " + label(lanes) + ", row " + row + ": " + r);
      }
    }
  }

  /**
   * checkStored for a shape whose kernel may decline a batch: the rows Spark answers
   * run as one batch and must match; each row Spark raises on runs between three rows
   * that fit, and that batch must end with STATUS_VALUE_RANGE set.
   */
  private static void storedOrDeclined(String sql, DecimalType ta, DecimalType tb,
      boolean ansi, VarkaEmitOptions options) {
    storedOrDeclined(sql, ta, tb, ansi, options, null, r -> false);
  }

  /** {@link #storedOrDeclined} over {@code given} rows, or the suite's own where it is null. */
  static void storedOrDeclined(String sql, DecimalType ta, DecimalType tb,
      boolean ansi, VarkaEmitOptions options, List<Row> given) {
    storedOrDeclined(sql, ta, tb, ansi, options, given, r -> false);
  }

  /**
   * {@link #storedOrDeclined} over the suite's own rows where {@code pastGuard} holds of the
   * row's rescaled operand: a row past a class K rescale's guard declines its batch whatever
   * Spark answers, since the guard is {@code FAIL} in every mode (VARKA-360's part 360c2).
   */
  private static void storedOrDeclined(String sql, DecimalType ta, DecimalType tb,
      boolean ansi, VarkaEmitOptions options, Predicate<Row> pastGuard) {
    storedOrDeclined(sql, ta, tb, ansi, options, null, pastGuard);
  }

  static void storedOrDeclined(String sql, DecimalType ta, DecimalType tb,
      boolean ansi, VarkaEmitOptions options, List<Row> given, Predicate<Row> pastGuard) {
    inMode(ansi, () -> {
      List<Attribute> columns =
          List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
      Expression e = VarkaSqlResolve.parse(sql, seq(columns));
      var type = (DecimalType) e.dataType();
      CompiledVarkaProjection p = VarkaExpressionCompiler.compile(
          CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq(),
          seq(columns), options)
          .orElseThrow(() -> new AssertionError(sql + " does not fuse as an output"));
      Expression bound = VarkaSqlResolve.bind(VarkaSqlResolve.replaced(e), seq(columns));
      var answered = new ArrayList<Row>();
      var raised = new ArrayList<Row>();
      for (Row r : given == null ? rows(ta, tb) : given) {
        if (pastGuard.test(r)) {
          raised.add(r);
          continue;
        }
        try {
          bound.eval(new GenericInternalRow(
              new Object[] {value(r.a(), ta), value(r.b(), tb)}));
          answered.add(r);
        } catch (SparkArithmeticException overflow) {
          raised.add(r);
        }
      }
      assertTrue(answered.size() >= 3, () -> sql + ": three rows that fit");
      checkStoredRows(sql, p, bound, type, answered, ta, tb, options);
      for (Row r : raised) {
        List<Row> batch = List.of(answered.get(0), r, answered.get(1), answered.get(2));
        for (int lanes : WIDTHS) {
          int status = run(p, batch, ta, tb, options, lanes, new BigInteger[4]);
          assertTrue((status & VarkaFusedKernel.STATUS_VALUE_RANGE) != 0,
              () -> sql + " " + label(lanes) + ": the batch of " + r + " must decline");
        }
      }
    });
  }

  @Test
  @DisplayName("a wide negation, abs, choice and pick are stored as their two words in Arrow's "
      + "slot, as Spark answers, every null pattern and the word edges included")
  void storedValues() {
    var narrow = new DecimalType(20, 2);
    var wide = new DecimalType(38, 2);
    for (DecimalType ta : List.of(narrow, wide)) {
      for (String sql : List.of("-b", "abs(b)", "IF(a < b, a, b)", "IF(a IS NULL, b, -b)",
          "CASE WHEN a > 0 THEN a WHEN b > 0 THEN b END", "coalesce(a, b)", "nvl(b, a)",
          "nullif(b, a)", "greatest(a, b)", "least(a, b, -b)", "-greatest(a, abs(b))")) {
        checkStored(sql, ta, wide);
      }
      // A wide literal's two words beside a column: 2^64 + 5 at scale 2, a small negative one,
      // and the 38-digit bound.
      String top = new BigDecimal(bound(wide), wide.scale()).toPlainString();
      for (String sql : List.of("coalesce(a, 18446744073709551621.00)",
          "IF(a IS NULL, -0.01, a)", "greatest(a, " + top + ")", "least(a, -" + top + ")")) {
        checkStored(sql, ta, wide);
      }
    }
    // At 19 digits, the narrowest pair, and with a 64-bit side widened by its sign extension.
    var nineteen = new DecimalType(19, 2);
    checkStored("abs(a)", nineteen, nineteen);
    checkStored("IF(a < b, -a, b)", new DecimalType(18, 2), wide);
  }

  @Test
  @DisplayName("with the bitmap validity pass off, a pair store's per-group validity reads both "
      + "words, so a choice's high-word blend is no dead word (validityOrFirst either way)")
  void storedValuesWithoutTheBitmapPass() {
    // The output's word is the low word's (Validity.Operand(0)); with the pass on only that word
    // is read, and here the AND of both is. Both runs equal to Spark's nulls hold, for every
    // producer of a pair (a column's words, a literal's, the negation, abs, a choice, coalesce,
    // nullif and a pick), that the high word is valid wherever the low word is.
    var wide = new DecimalType(38, 2);
    for (boolean first : new boolean[] {false, true}) {
      VarkaEmitOptions options = VarkaMatrixRuns.BASE.toBuilder().validityByBitmap(false)
          .denseValidityOnce(false).validityOrFirst(first).build();
      for (String sql : List.of("IF(a < b, a, b)", "CASE WHEN a > 0 THEN a END",
          "coalesce(a, b)", "greatest(a, b)", "-b", "abs(a)", "nullif(a, b)", "least(a, b)",
          "coalesce(a, 18446744073709551621.00)")) {
        checkStored(sql, wide, wide, options);
      }
    }
  }

  @Test
  @DisplayName("the decimal output's type admits every precision, and the pair's store renders "
      + "apart from every other root")
  void storeAdmission() {
    var wide = new DecimalType(38, 2);
    assertTrue(VarkaTypes.decimalOutputDeclineReason(wide).isEmpty());
    VarkaVectorIR root = new VarkaDecimalNodes.InterleaveDecimal(
        new VarkaLeafNodes.DecimalWord(0, VarkaVectorIR.Word.LOW, 38),
        new VarkaLeafNodes.DecimalWord(0, VarkaVectorIR.Word.HIGH, 38));
    assertEquals("(idec decw:0:lo:p38 decw:0:hi:p38)", VarkaVectorIR.canonical(root));
  }

  @Test
  @DisplayName("a wide value cast down to 18 digits names the wide rows, and one cut by its "
      + "scale alone rounds as Spark's")
  void wideCastDownNamesTheWideRows() {
    var t = new DecimalType(38, 10);
    String cast = decline("CAST(a AS DECIMAL(18, 2)) > 0", t, t);
    assertTrue(cast.contains("rows 350, 359 and 363"), cast);
    // CAST(a AS DECIMAL(38, 2)) keeps every integral digit and cuts the scale, so its rounding
    // cannot carry past the type: the cut cast of VarkaDecimalCompiler.cutsExactly.
    // A wide value cast down to 18 digits or fewer is the cast family's, even where it cannot
    // overflow (DECIMAL(20, 5) to DECIMAL(18, 0) drops 5 digits of 15 integral ones).
    String narrow = decline("CAST(a AS DECIMAL(18, 0)) > 0", new DecimalType(20, 5), t);
    assertTrue(narrow.contains("rows 350, 359 and 363"), narrow);
    check("CAST(a AS DECIMAL(38, 2)) > 0", t, t, DEEP);
    check("CAST(a AS DECIMAL(38, 2)) = CAST(b AS DECIMAL(38, 2))", t, t, DEEP);
    // A wide sum cut by one digit, DECIMAL(19, 2) to DECIMAL(19, 1), and a choice cut by two.
    check("CAST(a + b AS DECIMAL(19, 1)) > 0.0", new DecimalType(18, 2), new DecimalType(18, 2),
        DEEP);
    check("CAST(IF(a < b, a, b) AS DECIMAL(36, 2)) < CAST(b AS DECIMAL(38, 4))", t, t, DEEP);
  }

  @Test
  @DisplayName("two wide scales compare by the rescale up, and by the cut where the common "
      + "type cuts a scale: the operand of the finer scale by its floor or ceiling, and under "
      + "a cast rounded HALF_UP")
  void unequalScalesFuse() {
    // DECIMAL(22, 4) keeps every digit of both, so coercion's cast up is pair's rescale.
    check("a < b", new DecimalType(20, 2), new DecimalType(20, 4), DEEP);
    // DECIMAL(38, 10) beside DECIMAL(38, 2) is DECIMAL(38, 2): the finer operand cut by 8.
    // Spark compares the uncast pair exactly, by its floor and ceiling, and a cast one rounded.
    check("a < b", new DecimalType(38, 10), new DecimalType(38, 2), DEEP);
    check("a = b", new DecimalType(38, 10), new DecimalType(38, 2), DEEP);
    String cut = "CAST(a AS DECIMAL(38, 2))";
    check(cut + " < b", new DecimalType(38, 10), new DecimalType(38, 2), DEEP);
    check(cut + " = b", new DecimalType(38, 10), new DecimalType(38, 2), DEEP);
  }

  /** Runs {@code body} with precision loss allowed, the cut the digit form's types need. */
  private static void withPrecisionLoss(Runnable body) {
    withConf(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS().key(), "true", body);
  }

  /** Runs {@code body} with {@code spark.sql.decimalOperations.allowPrecisionLoss} as given. */
  private static void withPrecisionLoss(boolean allow, Runnable body) {
    withConf(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS().key(), Boolean.toString(allow), body);
  }

  /** Runs {@code body} with {@code spark.sql.ansi.enabled} set to {@code ansi}. */
  static void inMode(boolean ansi, Runnable body) {
    withConf(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi), body);
  }

  /** Runs {@code body} with the SQL config {@code key} set to {@code value}. */
  private static void withConf(String key, String value, Runnable body) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(key, value);
    SQLConf.withExistingConf(conf, () -> {
      body.run();
      return BoxedUnit.UNIT;
    });
  }

  /**
   * The sums and differences past 18 digits whose exact type is within 38 (VARKA-360's class U):
   * the forms below over every pair of the word edges and the null patterns, at 2, 4 and 8 long
   * lanes, each answer held to Spark's own expression under ANSI and under LEGACY, and
   * {@code try_add} and {@code try_subtract} for TRY. Each form reads the sum's words through a
   * comparison, against an operand, against zero, and {@code (a + b) - b = a}, which a wrong
   * carry in either word fails; {@link #storedSumsAndDifferences} reads them as an output.
   * {@code DECIMAL(37, 2)} operands give a 38-digit result, so values of 35 to 37 digits are
   * among the edges.
   */
  @Test
  @DisplayName("a wide sum or difference at one scale answers as Spark's in every mode, on the "
      + "word edges, from DECIMAL(19, 2) to DECIMAL(38, 2)")
  void wideSumsAndDifferences() {
    record Types(DecimalType ta, DecimalType tb) { }
    var forms = List.of("a + b < b", "a - b > a", "a + b > 0", "a - b <= 0", "a + b = b",
        "try_add(a, b) < a", "try_subtract(a, b) >= b", "(a + b) IS NULL", "(a - b) IS NOT NULL",
        // The sum under the pair's negation, choice and coalesce (VARKA-359's forms).
        "-(a + b) > 0", "IF(a > b, a + b, a) > 0", "coalesce(a + b, b) > 0");
    for (Types t : List.of(new Types(new DecimalType(18, 2), new DecimalType(18, 2)),
        new Types(new DecimalType(19, 2), new DecimalType(19, 2)),
        new Types(new DecimalType(20, 2), new DecimalType(18, 2)),
        new Types(new DecimalType(30, 10), new DecimalType(30, 10)),
        new Types(new DecimalType(37, 2), new DecimalType(37, 2)),
        new Types(new DecimalType(37, 0), new DecimalType(18, 0)))) {
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> {
          for (String sql : forms) {
            check(sql, t.ta(), t.tb());
          }
          if (t.ta().precision() <= 36) {
            check("(a + b) - b = a", t.ta(), t.tb());
          }
        });
      }
    }
  }

  @Test
  @DisplayName("a 64-bit operand or a constant of a smaller scale is rescaled within a long, then "
      + "sign-extended into the sum; one whose rescale leaves the long takes a constant WideMul")
  void narrowOperandsRescaled() {
    record Types(DecimalType ta, DecimalType tb) { }
    for (Types t : List.of(new Types(new DecimalType(20, 2), new DecimalType(9, 0)),
        new Types(new DecimalType(37, 2), new DecimalType(16, 0)))) {
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> {
          for (String sql : List.of("a + b > a", "b - a < 0", "a + 1 > a", "a - 0.5 < a",
              "try_add(b, a) <= a")) {
            check(sql, t.ta(), t.tb());
          }
        });
      }
    }
    // A rescale past a long, of a 64-bit decimal and of a BIGINT, is a WideMul (rescaledSums).
    check("a + b > a", new DecimalType(20, 2), new DecimalType(17, 0), DEEP);
    check("CAST(a AS BIGINT) + b > b", new DecimalType(9, 0), new DecimalType(20, 2), DEEP);
  }

  @Test
  @DisplayName("a wide sum compiles to one kernel in LEGACY, ANSI and TRY")
  void oneKernelInEveryMode() {
    var t = new DecimalType(20, 2);
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", t), VarkaSqlResolve.column("b", t));
    var kernels = new ArrayList<Object>();
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> kernels.add(compile("a + b < b", columns).fused().outputs()));
    }
    kernels.add(compile("try_add(a, b) < b", columns).fused().outputs());
    assertEquals(1, new LinkedHashSet<>(kernels).size(), () -> kernels.toString());
  }

  @Test
  @DisplayName("a wide sum Spark caps at 38 digits with its scale cut is a value now, and class "
      + "K declines a pair rescaled by more than 18 digits")
  void cappedAndRescaledSumsDecline() {
    // Part 363a3: DECIMAL(38, 10) + DECIMAL(38, 10) is a one-scale cut by one digit, so the
    // lines that held it to row 363's decline are the cut's value checks now.
    var t3810 = new DecimalType(38, 10);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        // Against 0 or the difference: an operand at the finer scale would be cast down by
        // one digit to meet the cut, a rescale down that is not this part's.
        check("a + b > 0", t3810, t3810, DEEP);
        check("a + b > a - b", t3810, t3810, DEEP);
        check("(a + b) IS NULL", t3810, t3810, DEEP);
      });
    }
    inMode(false, () -> check("try_subtract(a, b) > 0", t3810, t3810, DEEP));
    // With every digit kept, a pair rescaled by more than 18 digits has no form (VARKA-360c2).
    withConf(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS().key(), "false", () -> {
      assertEquals(CAPPED_RESCALE_PAST_18,
          decline("a + b < 0.0", new DecimalType(38, 0), new DecimalType(38, 30)));
    });
  }

  /**
   * The sums and differences of {@link #wideSumsAndDifferences} as a projection's output: the
   * sum's two words under the pair's store (VARKA-359's {@code InterleaveDecimal}), each slot held
   * to Spark's own expression under ANSI and under LEGACY, and through {@code try_add} and
   * {@code try_subtract}. No form here can overflow, its exact type being within 38 digits, so
   * neither a null from an overflow nor ANSI's error has a row; the operands' bounds, which give
   * the largest and the smallest result of each type, are among the edges. The forms are the
   * sum alone, in both operand orders, and under each form the pair builds over a value: the
   * negation, {@code abs}, a choice, a {@code coalesce} whose second sum is cast to the first's
   * type, and a pick.
   */
  @Test
  @DisplayName("a wide sum or difference as an output is stored as its two words and answers as "
      + "Spark's in every mode, every null pattern and the word edges included")
  void storedSumsAndDifferences() {
    record Types(DecimalType ta, DecimalType tb) { }
    var forms = List.of("a + b", "a - b", "b - a", "try_add(a, b)", "try_subtract(b, a)",
        "-(a + b)", "abs(a - b)", "IF(a > b, a + b, a - b)", "coalesce(a - b, b + b)",
        "greatest(a + b, a - b)");
    for (Types t : List.of(new Types(new DecimalType(18, 2), new DecimalType(18, 2)),
        new Types(new DecimalType(19, 2), new DecimalType(19, 2)),
        new Types(new DecimalType(20, 2), new DecimalType(18, 2)),
        new Types(new DecimalType(30, 10), new DecimalType(30, 10)),
        new Types(new DecimalType(37, 2), new DecimalType(37, 2)),
        new Types(new DecimalType(37, 0), new DecimalType(18, 0)))) {
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> {
          for (String sql : forms) {
            checkStored(sql, t.ta(), t.tb());
          }
          // A sum of a sum, where the second result is still within 38 digits.
          if (t.ta().precision() <= 36) {
            checkStored("(a + b) - b", t.ta(), t.tb());
            checkStored("a - (b + a)", t.ta(), t.tb());
          }
        });
      }
    }
  }

  @Test
  @DisplayName("a wide sum is stored over a 64-bit operand or a constant rescaled within a long, "
      + "and over a BIGINT under coercion's cast, which is stored alone too")
  void storedSumsOverRescaledAndBigintOperands() {
    var wide = new DecimalType(20, 2);
    var narrow = new DecimalType(9, 0);
    var whole = new DecimalType(18, 0);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        for (String sql : List.of("a + b", "b - a", "a + 1", "a - 0.5", "0.5 - a",
            "try_add(b, a)")) {
          checkStored(sql, wide, narrow);
          checkStored(sql, new DecimalType(37, 2), new DecimalType(16, 0));
        }
        // The null constant is two null words, so the sum is null on every row.
        checkStored("a + CAST(NULL AS DECIMAL(20, 2))", wide, narrow);
        // CAST(a AS BIGINT) reads every long of 18 digits; coercion casts it to DECIMAL(20, 0).
        for (String sql : List.of("CAST(a AS BIGINT) + b", "b - CAST(a AS BIGINT)",
            "CAST(CAST(a AS BIGINT) AS DECIMAL(20, 0))",
            "CAST(CAST(a AS BIGINT) AS DECIMAL(20, 0)) - CAST(CAST(a AS BIGINT) AS "
                + "DECIMAL(20, 0))")) {
          checkStored(sql, whole, new DecimalType(20, 0));
        }
      });
    }
  }

  @Test
  @DisplayName("with the bitmap validity pass off, a stored sum's two words are valid on the "
      + "same rows: the carry and a sign extension are null where their operand is")
  void storedSumsWithoutTheBitmapPass() {
    // The high word holds the carry, an unsigned compare made a value, and for a 64-bit operand
    // its sign extension: both must be null exactly where the low word is, since the output's
    // validity is the low word's (storedValuesWithoutTheBitmapPass).
    for (boolean first : new boolean[] {false, true}) {
      VarkaEmitOptions options = VarkaMatrixRuns.BASE.toBuilder().validityByBitmap(false)
          .denseValidityOnce(false).validityOrFirst(first).build();
      for (String sql : List.of("a + b", "a - b", "IF(a > b, a + b, a - b)",
          "coalesce(a - b, b + b)")) {
        checkStored(sql, new DecimalType(20, 2), new DecimalType(20, 2), options);
        checkStored(sql, new DecimalType(18, 2), new DecimalType(18, 2), options);
      }
    }
  }

  @Test
  @DisplayName("a wide cut sum or difference as an output is stored as its two words and "
      + "answers as Spark's in every mode, and a pair rescaled by more than 18 digits declines")
  void cappedAndRescaledSumsDeclineAsOutputs() {
    // Part 363a3: the one-scale cut is a value, its two words under the pair's store.
    var t3810 = new DecimalType(38, 10);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        checkStored("a + b", t3810, t3810, DEEP);
        checkStored("a - b", t3810, t3810, DEEP);
        checkStored("-(a + b)", t3810, t3810, DEEP);
      });
    }
    inMode(false, () -> checkStored("try_add(a, b)", t3810, t3810, DEEP));
    withConf(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS().key(), "false", () -> {
      assertEquals(cappedRescalePast18("difference"),
          outputDecline("a - b", new DecimalType(38, 0), new DecimalType(38, 30)));
    });
  }

  /**
   * The rescales up of class U (`VARKA-360.md` 11.3 decision 6): a pair by one limb and by two,
   * a 64-bit value by one limb, by two and by both words of {@code 10^25} and {@code 10^36},
   * each form under a comparison and stored, held to Spark's own expression under ANSI and
   * LEGACY, and the sum's null test, whose validity reads the rescale's words. Every operand's
   * bound leaves the rescale no room to wrap, so the word edges and the bounds themselves are
   * among the rows. A widening cast over a rescaled sum rescales the sum's pair again.
   */
  @Test
  @DisplayName("a wide sum over an operand of a smaller scale rescales it by a constant WideMul "
      + "and answers as Spark's: a pair by one limb or two, a 64-bit value by up to 10^36")
  void rescaledSums() {
    record Types(DecimalType ta, DecimalType tb) { }
    var forms = List.of("a + b", "a - b", "b - a", "try_add(a, b)", "-(a - b)", "abs(a + b)");
    for (Types t : List.of(new Types(new DecimalType(20, 2), new DecimalType(20, 4)),
        new Types(new DecimalType(20, 0), new DecimalType(19, 12)),
        new Types(new DecimalType(18, 0), new DecimalType(18, 4)),
        new Types(new DecimalType(18, 2), new DecimalType(20, 4)),
        new Types(new DecimalType(18, 0), new DecimalType(20, 12)),
        new Types(new DecimalType(5, 0), new DecimalType(30, 25)),
        new Types(new DecimalType(1, 0), new DecimalType(37, 36)))) {
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> {
          for (String sql : forms) {
            check(sql + " < a", t.ta(), t.tb(), DEEP);
            checkStored(sql, t.ta(), t.tb(), DEEP);
          }
          check("(a + b) IS NULL", t.ta(), t.tb(), DEEP);
        });
      }
    }
    // The sum of a DECIMAL(20, 2) and a DECIMAL(20, 4) or a DECIMAL(18, 4) is a DECIMAL(23, 4).
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        for (DecimalType tb : List.of(new DecimalType(20, 4), new DecimalType(18, 4))) {
          checkStored("CAST(a + b AS DECIMAL(38, 10))", new DecimalType(20, 2), tb, DEEP);
          check("CAST(a - b AS DECIMAL(38, 10)) < a", new DecimalType(20, 2), tb, DEEP);
        }
      });
    }
  }

  @Test
  @DisplayName("a BIGINT rescaled into the pair answers as Spark's, in a sum and cast alone to a "
      + "scale of up to 19, and with fewer than 19 integral digits declines naming row 350")
  void bigintRescales() {
    var whole = new DecimalType(18, 0);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        for (DecimalType tb : List.of(new DecimalType(9, 2), new DecimalType(18, 4),
            new DecimalType(20, 2))) {
          for (String sql : List.of("CAST(a AS BIGINT) + b", "b - CAST(a AS BIGINT)")) {
            checkStored(sql, whole, tb, DEEP);
          }
        }
        for (String sql : List.of("CAST(CAST(a AS BIGINT) AS DECIMAL(38, 19))",
            "CAST(CAST(a AS BIGINT) AS DECIMAL(30, 4))")) {
          checkStored(sql, whole, whole, DEEP);
        }
      });
    }
    String fewer = outputDecline("CAST(CAST(a AS BIGINT) AS DECIMAL(20, 5))", whole, whole);
    assertEquals("a BIGINT cast into a decimal with fewer than 19 integral digits can overflow, "
        + "which takes row 350's guard", fewer);
  }

  @Test
  @DisplayName("an INT widened into the pair answers as Spark's, stored and compared, at a scale "
      + "of 0, 5 and 28, and one with fewer integral digits than an INT's ten declines")
  void intWidens() {
    var nine = new DecimalType(9, 0);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        for (String sql : List.of("CAST(CAST(a AS INT) AS DECIMAL(20, 0))",
            "CAST(CAST(a AS INT) AS DECIMAL(20, 5))", "CAST(CAST(a AS INT) AS DECIMAL(38, 28))")) {
          checkStored(sql, nine, nine, DEEP);
        }
        check("CAST(CAST(a AS INT) AS DECIMAL(20, 5)) < b", nine, nine, DEEP);
      });
    }
    // Nine integral digits cannot hold an INT's ten, so the cast can overflow and keeps its
    // decline, as a BIGINT's with fewer than 19 does.
    assertNotEquals("fused",
        outputDecline("CAST(CAST(a AS INT) AS DECIMAL(25, 16))", nine, nine));
  }

  @Test
  @DisplayName("an infallible rescaling cast into a wide decimal answers as Spark's stored and "
      + "compared, and one that lowers the scale of a wide value declines naming rows 350 and 364")
  void rescalingCasts() {
    record Rescale(String sql, DecimalType from, DecimalType to) { }
    for (Rescale c : List.of(
        new Rescale("CAST(a AS DECIMAL(38, 10))", new DecimalType(18, 4),
            new DecimalType(38, 10)),
        new Rescale("CAST(a AS DECIMAL(36, 29))", new DecimalType(16, 9),
            new DecimalType(36, 29)),
        new Rescale("CAST(a AS DECIMAL(38, 4))", new DecimalType(20, 2),
            new DecimalType(38, 4)))) {
      checkStored(c.sql(), c.from(), c.to(), DEEP);
      check(c.sql() + " < b", c.from(), c.to(), DEEP);
    }
    var t382 = new DecimalType(38, 2);
    String want = "rows 350 and 364's";
    String stored = outputDecline("CAST(a AS DECIMAL(38, 4))", t382, t382);
    assertTrue(stored.contains(want), stored);
    String compared = decline("CAST(a AS DECIMAL(38, 4)) < 0", t382, t382);
    assertTrue(compared.contains(want), compared);
  }

  @Test
  @DisplayName("with the bitmap validity pass off, a stored sum over a rescaled pair has both "
      + "words valid on the same rows (validityOrFirst either way)")
  void rescaledSumsWithoutTheBitmapPass() {
    // The rescale's words are WideMul's and the high word's correction terms: each must be null
    // exactly where the low word is, as storedSumsWithoutTheBitmapPass holds for the carry.
    for (boolean first : new boolean[] {false, true}) {
      VarkaEmitOptions options = DEEP.toBuilder().validityByBitmap(false)
          .denseValidityOnce(false).validityOrFirst(first).build();
      for (String sql : List.of("a + b", "a - b", "b - a", "try_add(a, b)", "-(a - b)")) {
        checkStored(sql, new DecimalType(20, 2), new DecimalType(20, 4), options);
      }
    }
  }

  @Test
  @DisplayName("the null test of a computed BIGINT's cast into the pair declines: its validity "
      + "is left to the row engine")
  void bigintCastNullTestDeclines() {
    var whole = new DecimalType(18, 0);
    // The operand is a cast of a decimal, no column, so the column's own validity is not there.
    assertEquals("the validity of a cast into a decimal from a computed or boolean operand "
        + "(VARKA-350)",
        decline("CAST(CAST(a AS BIGINT) AS DECIMAL(20, 0)) IS NULL", whole, whole));
  }

  @Test
  @DisplayName("a rescaling cast into a wide decimal under a consumer of one long declines as an "
      + "uncapped sum does there, and fuses under a negation as the sum does")
  void oneReasonForAOneLongConsumer() {
    var t = new DecimalType(18, 4);
    var tb = new DecimalType(30, 10);
    String sum = outputDecline("CAST(a + b AS BIGINT)", t, tb);
    assertTrue(!sum.equals("fused"), sum);
    assertEquals(sum, outputDecline("CAST(CAST(a AS DECIMAL(38, 10)) AS BIGINT)", t, tb));
    for (String sql : List.of("-CAST(a AS DECIMAL(38, 10)) > 0", "-(a + b) > 0")) {
      check(sql, t, new DecimalType(30, 10), DEEP);
    }
  }

  /**
   * Class K at one scale (`VARKA-360.md` 11.4): a sum or difference Spark caps at 38 digits with
   * its scale kept, checked against {@code 10^38 - 1}. The edges hold each type's bounds, so
   * {@code +-(10^38 - 1)} meets itself in every sign pair: the overflow that wraps 128 bits, the
   * one that does not, and the sums that fit. Under ANSI each row Spark raises on declines its
   * batch; under LEGACY and for the TRY forms it is null.
   */
  @Test
  @DisplayName("a decimal sum capped at 38 digits answers as Spark's, its overflow a null under "
      + "LEGACY and TRY and a declined batch under ANSI, on the word edges and the bounds")
  void cappedSumsAnswerAsSpark() {
    for (DecimalType[] t : cappedTypes()) {
      for (boolean ansi : new boolean[] {true, false}) {
        for (String sql : List.of("a + b", "a - b", "b - a", "try_add(a, b)",
            "try_subtract(a, b)", "-(a + b)", "abs(a - b)")) {
          storedOrDeclined(sql, t[0], t[1], ansi, DEEP);
        }
      }
    }
  }

  /** The type pairs of class K at one scale the capped-sum tests run over. */
  private static List<DecimalType[]> cappedTypes() {
    return List.of(new DecimalType[] {new DecimalType(38, 2), new DecimalType(38, 2)},
        new DecimalType[] {new DecimalType(38, 0), new DecimalType(38, 0)},
        new DecimalType[] {new DecimalType(38, 6), new DecimalType(38, 6)},
        new DecimalType[] {new DecimalType(37, 2), new DecimalType(38, 2)});
  }

  @Test
  @DisplayName("a capped decimal sum under a comparison is unknown where the sum is null, as "
      + "Spark's is, under LEGACY, and its overflow declines the batch under ANSI")
  void cappedSumsUnderAComparison() {
    for (DecimalType[] t : cappedTypes()) {
      for (String sql : List.of("a + b < a", "a - b >= b")) {
        inMode(false, () -> check(sql, t[0], t[1], DEEP));
        inMode(true, () -> checkedOrDeclined(sql, t[0], t[1], DEEP));
      }
    }
  }

  @Test
  @DisplayName("a capped decimal sum compiles to one kernel for LEGACY and TRY, which null an "
      + "overflow, and to another for ANSI, which declines its batch")
  void cappedSumKernelsByMode() {
    var t = new DecimalType(38, 2);
    var hashes = new ArrayList<String>();
    for (String[] mode : new String[][] {{"false", "a + b"}, {"false", "try_add(a, b)"},
        {"true", "try_add(a, b)"}, {"true", "a + b"}}) {
      inMode(Boolean.parseBoolean(mode[0]), () -> hashes.add(shapeHash(mode[1], t, t)));
    }
    assertEquals(1, new LinkedHashSet<>(hashes.subList(0, 3)).size(), hashes::toString);
    assertTrue(!hashes.get(3).equals(hashes.get(0)), hashes::toString);
  }

  /** The shape hash of {@code sql} as a projection's one output, compiled under DEEP. */
  static String shapeHash(String sql, DecimalType ta, DecimalType tb) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    NamedExpression entry = VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, seq(columns)), "c");
    CompiledVarkaProjection p = VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns), DEEP)
        .orElseThrow(() -> new AssertionError(sql + " does not fuse as an output"));
    return VarkaShapeCache.shapeHash(new VarkaShapeKey(p.outputs(), p.inputOrdinals().size(),
        p.longLiterals().size(), DEEP));
  }

  @Test
  @DisplayName("a null test, coalesce or pick over a capped decimal sum declines: its overflow "
      + "nulls rows its operands do not")
  void cappedSumNullTestsDecline() {
    var t = new DecimalType(38, 2);
    String want = "the validity of a decimal sum Spark caps at 38 digits: its overflow nulls or "
        + "fails rows its operands do not, so its null test, coalesce or pick is left to the row "
        + "engine (VARKA-360)";
    for (String sql : List.of("(a + b) IS NULL", "-(a + b) IS NOT NULL")) {
      assertEquals(want, decline(sql, t, t), sql);
    }
    for (String sql : List.of("coalesce(a + b, a)", "greatest(a + b, a)")) {
      assertEquals(want, outputDecline(sql, t, t), sql);
    }
  }

  @Test
  @DisplayName("a sum of two DECIMAL(38, 10) fuses under both settings of allowPrecisionLoss: "
      + "capped with its scale kept, or cut by one digit")
  void cappedSumsWithoutPrecisionLoss() {
    var t = new DecimalType(38, 10);
    withConf(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS().key(), "false", () -> {
      for (boolean ansi : new boolean[] {true, false}) {
        storedOrDeclined("a + b", t, t, ansi, DEEP);
      }
    });
    // Part 363a3: the default setting cuts the scale by one digit, a value now.
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> checkStored("a + b", t, t, DEEP));
    }
  }

  @Test
  @DisplayName("the RAPIDS overflow vectors: 38 nines plus 1, minus 38 nines minus 1, and the "
      + "scale-10 sum past 38 digits in both signs, null under LEGACY and declined under ANSI")
  void rapidsOverflowVectors() {
    BigInteger nines = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    BigInteger one = BigInteger.ONE;
    List<Row> vectors = List.of(new Row(nines, one), new Row(nines.negate(), one.negate()),
        new Row(BigInteger.ZERO, BigInteger.ZERO), new Row(one, one),
        new Row(one.negate(), BigInteger.TWO));
    for (boolean ansi : new boolean[] {true, false}) {
      storedOrDeclined("a + b", new DecimalType(38, 0), new DecimalType(38, 0), ansi, DEEP,
          vectors);
      boolean mode = ansi;
      withConf(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS().key(), "false",
          () -> storedOrDeclined("a + b", new DecimalType(38, 10), new DecimalType(38, 10), mode,
              DEEP, vectors));
    }
  }

  @Test
  @DisplayName("a capped sum over a constant whose value has more than 38 digits at the sum's "
      + "scale declines with the literal's reason, and over one that fits it fuses")
  void cappedSumOverAConstantPastItsDigits() {
    var t = new DecimalType(38, 6);
    assertEquals("a decimal literal outside its type's precision",
        outputDecline("a + 12345678901234567890123456789012345678", t, t));
    for (boolean ansi : new boolean[] {true, false}) {
      storedOrDeclined("a + 1", t, t, ansi, DEEP);
    }
  }

  @Test
  @DisplayName("with the bitmap validity pass off, a capped sum's two words are null together, "
      + "the overflow's null included (validityOrFirst either way)")
  void cappedSumsWithoutTheBitmapPass() {
    var t = new DecimalType(38, 2);
    for (boolean first : new boolean[] {false, true}) {
      VarkaEmitOptions options = DEEP.toBuilder().validityByBitmap(false)
          .denseValidityOnce(false).validityOrFirst(first).build();
      for (boolean ansi : new boolean[] {true, false}) {
        for (String sql : List.of("a + b", "a - b")) {
          storedOrDeclined(sql, t, t, ansi, options);
        }
      }
    }
  }

  @Test
  @DisplayName("a capped decimal sum over a rescaled operand fuses, its guard declining the "
      + "batches past 10^(38 - k) - 1, the guard's own boundary included")
  void cappedRescaledSums() {
    record Types(DecimalType ta, DecimalType tb) { }
    for (Types t : List.of(new Types(new DecimalType(38, 0), new DecimalType(38, 1)),
        new Types(new DecimalType(38, 2), new DecimalType(9, 4)),
        new Types(new DecimalType(38, 0), new DecimalType(38, 6)),
        new Types(new DecimalType(20, 0), new DecimalType(38, 6)))) {
      int k = t.tb().scale() - t.ta().scale();
      BigInteger guard = BigInteger.TEN.pow(38 - k).subtract(BigInteger.ONE);
      var given = new ArrayList<>(rows(t.ta(), t.tb()));
      if (guard.compareTo(bound(t.ta())) <= 0) {
        // The rescaled operand's values at the guard and one past it, in both signs.
        for (BigInteger v : List.of(guard, guard.add(BigInteger.ONE), guard.negate(),
            guard.add(BigInteger.ONE).negate())) {
          given.add(new Row(v, BigInteger.ZERO));
        }
      }
      Predicate<Row> pastGuard = r -> r.a() != null && r.a().abs().compareTo(guard) > 0;
      for (boolean ansi : new boolean[] {true, false}) {
        for (String sql : List.of("a + b", "a - b")) {
          storedOrDeclined(sql, t.ta(), t.tb(), ansi, DEEP, given, pastGuard);
        }
      }
    }
  }

  @Test
  @DisplayName("Trino's vectors: 17014 and 17015 times 10^33 plus -7014 and -7015 times 10^33 "
      + "less 0.1 are past the rescale's guard, so both batches decline, and Spark's answer of "
      + "each row is 38 nines at scale 1")
  void trinoVectors() {
    var ta = new DecimalType(38, 0);
    var tb = new DecimalType(38, 1);
    List<Row> vectors = List.of(
        new Row(new BigInteger("17014000000000000000000000000000000000"),
            new BigInteger("-70140000000000000000000000000000000001")),
        new Row(new BigInteger("17015000000000000000000000000000000000"),
            new BigInteger("-70150000000000000000000000000000000001")));
    BigInteger nines = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        List<Attribute> columns =
            List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
        Expression e = VarkaSqlResolve.parse("a + b", seq(columns));
        Expression bound = VarkaSqlResolve.bind(VarkaSqlResolve.replaced(e), seq(columns));
        CompiledVarkaProjection p = storedProjection(e, columns, DEEP);
        for (Row r : vectors) {
          Object spark = bound.eval(new GenericInternalRow(
              new Object[] {value(r.a(), ta), value(r.b(), tb)}));
          assertTrue(spark != null, () -> "Spark answers " + r);
          assertEquals(nines, ((Decimal) spark).toJavaBigDecimal().setScale(1).unscaledValue(),
              () -> "Spark's answer of " + r);
          for (int lanes : WIDTHS) {
            int status = run(p, List.of(r), ta, tb, DEEP, lanes, new BigInteger[1]);
            assertTrue((status & VarkaFusedKernel.STATUS_VALUE_RANGE) != 0,
                () -> "the batch of " + r + " " + label(lanes) + " must decline");
          }
        }
      });
    }
  }

  @Test
  @DisplayName("the planted order, the rescale then the check on the wrapped product, passes the "
      + "witness row whose exact sum leaves 38 digits; the guard before the rescale declines it")
  void plantedRescaleThenCheckFails() {
    var ta = new DecimalType(38, 0);
    var tb = new DecimalType(38, 1);
    var x = new BigInteger("94967449697919733291807668211216319782");
    // x times 10 reduced into [-2^127, 2^127): inside 10^38 - 1, so the planted check passes it.
    var wrapped = new BigInteger("-71172603783618057472047140183141436548");
    List<Row> rows = List.of(new Row(x, BigInteger.ZERO));
    inMode(false, () -> {
      List<Attribute> columns =
          List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
      Expression e = VarkaSqlResolve.parse("a + b", seq(columns));
      Expression bound = VarkaSqlResolve.bind(VarkaSqlResolve.replaced(e), seq(columns));
      Object spark = bound.eval(new GenericInternalRow(
          new Object[] {value(x, ta), value(BigInteger.ZERO, tb)}));
      assertNull(spark, "the exact sum leaves DECIMAL(38, 1) under LEGACY");
      CompiledVarkaProjection guarded = storedProjection(e, columns, DEEP);
      for (int lanes : WIDTHS) {
        int status = run(guarded, rows, ta, tb, DEEP, lanes, new BigInteger[1]);
        assertTrue((status & VarkaFusedKernel.STATUS_VALUE_RANGE) != 0,
            () -> "the guard before the rescale must decline " + label(lanes));
      }
      plantedRescaleThenCheck(true);
      try {
        CompiledVarkaProjection planted = storedProjection(e, columns, DEEP);
        BigInteger[] got = new BigInteger[1];
        assertEquals(0, run(planted, rows, ta, tb, DEEP, 4, got),
            "the planted order's wrapped product is inside the check");
        assertEquals(wrapped, got[0], "the planted order answers the wrapped product");
      } finally {
        plantedRescaleThenCheck(false);
      }
    });
  }

  @Test
  @DisplayName("the planted fault: with the low words compared signed, an ordering of two wide "
      + "columns fails against Spark on the word edges, where it passes without the fault")
  void plantedSignedLowCompareFails() {
    var t = new DecimalType(38, 2);
    for (String op : List.of("<", "<=", ">", ">=")) {
      String sql = "a " + op + " b";
      check(sql, t, t);
      var failure = assertThrows(AssertionError.class,
          () -> VarkaPairFaults.run(VarkaPairFaults.Fault.ULT_AS_SIGNED, () -> check(sql, t, t)),
          () -> sql + " must fail with the low words compared signed");
      // assertEquals' failure carries the two answers; a shape that stopped fusing throws a plain
      // AssertionError with none.
      assertTrue(failure instanceof AssertionFailedError afe && afe.isExpectedDefined(),
          () -> sql + " failed, but not on an answer: " + failure.getMessage());
    }
  }

  @Test
  @DisplayName("class K declines a pair rescaled past 18 digits, and reads a 64-bit operand "
      + "rescaled by 37 behind a guard at 9")
  void cappedRescalePastEighteenDeclines() {
    var wide = new DecimalType(38, 0);
    var fine = new DecimalType(38, 30);
    var narrow = new DecimalType(5, 0);
    var finest = new DecimalType(38, 37);
    BigInteger guard = BigInteger.valueOf(9);
    withConf(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS().key(), "false", () -> {
      assertEquals(CAPPED_RESCALE_PAST_18, outputDecline("a + b", wide, fine));
      var given = new ArrayList<>(rows(narrow, finest));
      for (BigInteger v : List.of(guard, BigInteger.TEN, guard.negate(),
          BigInteger.TEN.negate())) {
        given.add(new Row(v, BigInteger.ZERO));
      }
      Predicate<Row> pastGuard = r -> r.a() != null && r.a().abs().compareTo(guard) > 0;
      for (boolean ansi : new boolean[] {true, false}) {
        storedOrDeclined("a + b", narrow, finest, ansi, DEEP, given, pastGuard);
      }
      // A BIGINT under coercion's cast is read as a long of 19 digits, so at a sum scale of 21
      // its guard is 10^17 - 1: this drives atScale's BIGINT arm, not a pair's or a narrow
      // value's.
      var bigint = new DecimalType(18, 0);
      var bigintScale = new DecimalType(38, 21);
      BigInteger bigGuard = BigInteger.TEN.pow(17).subtract(BigInteger.ONE);
      var bigintRows = new ArrayList<>(rows(bigint, bigintScale));
      for (BigInteger v : List.of(bigGuard, bigGuard.add(BigInteger.ONE), bigGuard.negate(),
          bigGuard.add(BigInteger.ONE).negate())) {
        bigintRows.add(new Row(v, BigInteger.ZERO));
      }
      Predicate<Row> pastBigintGuard =
          r -> r.a() != null && r.a().abs().compareTo(bigGuard) > 0;
      for (boolean ansi : new boolean[] {true, false}) {
        storedOrDeclined("CAST(a AS BIGINT) + b", bigint, bigintScale, ansi, DEEP, bigintRows,
            pastBigintGuard);
      }
    });
  }

  /**
   * Sets 360c2's planted-order switch, which is package-private to {@code codegen} and so out of
   * this package's reach. The reflection is the sheet's test 3 accommodation, not the test's
   * subject; it rethrows as the neighbouring reflective tests reach the compiler's internals.
   */
  @SuppressWarnings("unchecked")
  private static void plantedRescaleThenCheck(boolean planted) {
    try {
      var flag = Class.forName(
          "org.apache.spark.sql.catalyst.expressions.codegen.VarkaDecimalCompiler")
          .getDeclaredField("PLANTED_RESCALE_THEN_CHECK");
      flag.setAccessible(true);
      var values = (ThreadLocal<Boolean>) flag.get(null);
      if (planted) {
        values.set(true);
      } else {
        values.remove();
      }
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("360c2's planted-order switch is out of reach", e);
    }
  }

  /** {@code e} compiled as a projection's one output over {@code columns}. */
  private static CompiledVarkaProjection storedProjection(Expression e, List<Attribute> columns,
      VarkaEmitOptions options) {
    return VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq(),
        seq(columns), options)
        .orElseThrow(() -> new AssertionError(e + " does not fuse as an output"));
  }

  @Test
  @DisplayName("a wide sum over an operand of negative scale declines as a decimal of negative "
      + "scale does everywhere: a constant, a column and a wide column alike")
  void negativeScaleOperandsDecline() {
    // Pinned: a decimal of negative scale exists only under this legacy setting, which the
    // type's constructor reads.
    withConf(SQLConf.LEGACY_ALLOW_NEGATIVE_SCALE_OF_DECIMAL_ENABLED().key(), "true", () -> {
      String want = "a decimal of negative scale is declined everywhere";
      for (DecimalType tb : List.of(new DecimalType(3, -2), new DecimalType(20, -2))) {
        List<Attribute> columns = List.of(VarkaSqlResolve.column("a", new DecimalType(20, 2)),
            VarkaSqlResolve.column("b", tb));
        Expression constant = Literal.create(Decimal.apply(5L, tb.precision(), tb.scale()), tb);
        for (Expression b : List.of(constant, columns.get(1))) {
          Expression sum = new Add(columns.get(0), b);
          var ts = (DecimalType) sum.dataType();
          Expression zero = Literal.create(Decimal.apply(0L, ts.precision(), ts.scale()), ts);
          for (Expression filter : List.of(new GreaterThan(sum, zero), new IsNull(sum))) {
            String reason = decline(filter, columns);
            assertTrue(reason.contains(want), () -> filter + ": " + reason);
          }
          String output = outputDecline(sum, columns);
          assertTrue(output.contains(want), () -> sum + " as an output: " + output);
        }
      }
    });
  }

  /** The decline reason of {@code sql} as a projection's one output, or "fused". */
  private static String outputDecline(String sql, DecimalType ta, DecimalType tb) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    return outputDecline(VarkaSqlResolve.parse(sql, seq(columns)), columns);
  }

  /** The decline reason of {@code e} as a projection's one output, or "fused". */
  private static String outputDecline(Expression e, List<Attribute> columns) {
    NamedExpression entry = VarkaSqlResolve.named(e, "c");
    var declines = VarkaExpressionCompiler.declines(
        CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns), VarkaMatrixRuns.BASE);
    return declines.isEmpty() ? "fused" : declines.get(declines.firstKey()).reason();
  }

  /** The decline reason of the one conjunct {@code sql} over {@code a}, {@code b}, or "fused". */
  static String decline(String sql, DataType ta, DecimalType tb) {
    return decline(sql, ta, tb, VarkaMatrixRuns.BASE);
  }

  /**
   * The shortcut product as a projection's one output, its words under the pair's store
   * (VARKA-359), in LEGACY, ANSI and TRY alike: the product always fits 128 bits, so its kernel
   * has no check.
   */
  @Test
  @DisplayName("a shortcut product as an output is stored as its two words in LEGACY, ANSI and "
      + "TRY")
  void shortcutProductStored() {
    var ta = new DecimalType(20, 2);
    var tb = new DecimalType(17, 2);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> checkStored("a * b", ta, tb, DEEP));
    }
    inMode(false, () -> checkStored("try_multiply(a, b)", ta, tb, DEEP));
    // The sharp edge p1 + p2 = 38: Spark types DECIMAL(39, 4) and caps it to DECIMAL(38, 4),
    // keeping the scale, and the product is still below 10^38.
    var edge = new DecimalType(19, 2);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> checkStored("a * b", edge, edge, DEEP));
    }
  }

  /**
   * The shortcut product's two-lane refusals, each by the call that makes it: the root's, by
   * {@link VarkaKernelPlan#admit} over the stored product and the filter, and the value root's,
   * by the operands' reader, which declines a DECIMAL operand at two long lanes.
   */
  @Test
  @DisplayName("a shortcut product declines at two long lanes by its root stored or filtered, "
      + "and by its operands' reader as a value")
  void shortcutProductTwoLaneRefusals() {
    var ta = new DecimalType(20, 2);
    var tb = new DecimalType(17, 2);
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    NamedExpression entry = VarkaSqlResolve.named(VarkaSqlResolve.parse("a * b", seq(columns)),
        "c");
    CompiledVarkaProjection p = VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns), DEEP)
        .orElseThrow(() -> new AssertionError("a * b does not fuse as an output"));
    Optional<VarkaKernelPlan.Refusal> refused = VarkaKernelPlan.admit(
        List.of(p.outputs().get(0)), VarkaMatrixRuns.BASE, true);
    assertEquals(VarkaKernelPlan.TWO_LANE_DECIMAL_PAIR_OUTPUT_REASON,
        refused.orElseThrow().reason());
    assertTrue(VarkaKernelPlan.admit(List.of(p.outputs().get(0)), VarkaMatrixRuns.BASE, false)
        .isEmpty());
    CompiledVarkaPredicate filter = VarkaExpressionCompiler.compilePredicate(
        VarkaSqlResolve.parse("a * b < b", seq(columns)), seq(columns), DEEP,
        VarkaAdmission.NO_HOST_REFUSAL)
        .orElseThrow(() -> new AssertionError("a * b < b does not fuse"));
    var root = filter.fused().outputs().get(0);
    refused = VarkaKernelPlan.admit(List.of(root), VarkaMatrixRuns.BASE, true);
    assertEquals(VarkaKernelPlan.TWO_LANE_CONDITION_REASON, refused.orElseThrow().reason());
    assertTrue(VarkaKernelPlan.admit(List.of(root), VarkaMatrixRuns.BASE, false).isEmpty());
    var entries = CollectionConverters.asScala(List.of(entry)).toSeq();
    var declines = VarkaExpressionCompiler.declines(entries, seq(columns), VarkaMatrixRuns.BASE,
        new VarkaAdmission(Set.of(), true));
    assertEquals(1, declines.size());
    assertEquals(TWO_LANE_READ_REASON, declines.get(declines.firstKey()).reason());
    assertTrue(VarkaExpressionCompiler.compile(entries, seq(columns), DEEP).isPresent());
  }

  /** A cut product's rows: the last digit's ties and neighbours, both signs, then 5000 draws. */
  private static List<Row> cutProductRows(DecimalType t) {
    BigInteger bound = bound(t);
    var rows = new ArrayList<Row>();
    for (long tie : new long[] {14, 15, 16, 25, 13, 17}) {
      for (long factor : new long[] {1, 3}) {
        rows.add(new Row(BigInteger.valueOf(tie * factor), BigInteger.valueOf(factor)));
        rows.add(new Row(BigInteger.valueOf(-tie * factor), BigInteger.valueOf(factor)));
      }
    }
    var r = new Random(3634);
    for (int i = 0; i < 5000; i++) {
      BigInteger a = new BigInteger(1 + r.nextInt(bound.bitLength()), r)
          .mod(bound.add(BigInteger.ONE));
      BigInteger b = new BigInteger(1 + r.nextInt(bound.bitLength()), r)
          .mod(bound.add(BigInteger.ONE));
      rows.add(new Row(r.nextBoolean() ? a.negate() : a, b));
    }
    rows.add(new Row(null, BigInteger.ONE));
    rows.add(new Row(BigInteger.ONE, null));
    return rows;
  }

  /**
   * A cut product of {@code DECIMAL(19, 8)}s, {@code DECIMAL(38, 15)}: the exact product's last
   * digit decides the one dropped, so the ties and their neighbours are the rows, beside 5,000
   * seeded draws; Spark's own expression is the oracle in all three modes (`VARKA-363.md`
   * 11.4.4).
   */
  @Test
  @DisplayName("a product of DECIMAL(19, 8)s cut by one digit answers as Spark's at the ties "
      + "and 5000 draws, in the three modes")
  void cutProductRounds() {
    var t = new DecimalType(19, 8);
    List<Row> rows = cutProductRows(t);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> checkStored("a * b", t, t, rows, DEEP));
    }
    inMode(false, () -> checkStored("try_multiply(a, b)", t, t, rows, DEEP));
    var hashes = new ArrayList<String>();
    inMode(false, () -> hashes.add(shapeHash("a * b", t, t)));
    inMode(true, () -> hashes.add(shapeHash("a * b", t, t)));
    hashes.add(shapeHash("try_multiply(a, b)", t, t));
    assertEquals(1, new LinkedHashSet<>(hashes).size(), hashes::toString);
  }

  /** The rows of a cut sum of one scale: 38 nines with itself, 1 and .1, both signs and nulls. */
  private static List<Row> cutSumRows() {
    BigInteger nines = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    BigInteger tenth = BigInteger.TEN.pow(9);
    return List.of(
        new Row(nines, BigInteger.ONE),
        new Row(nines.negate(), BigInteger.ONE.negate()),
        new Row(nines, tenth),
        new Row(nines.negate(), tenth.negate()),
        new Row(nines, nines),
        new Row(nines.negate(), nines.negate()),
        new Row(nines, nines.negate()),
        new Row(nines.negate(), nines),
        new Row(BigInteger.ZERO, nines),
        new Row(nines, BigInteger.ZERO),
        new Row(null, nines),
        new Row(nines, null),
        new Row(null, null));
  }

  /**
   * A sum or difference of one scale cut by one digit, {@code DECIMAL(38, 9)}: the 129th bit is
   * the operands' high words', and 38 nines with itself gives {@code 2 * 10^37}
   * (`VARKA-363.md` 11.4.4); Spark's own expression is the oracle in all three modes.
   */
  @Test
  @DisplayName("a one-scale sum and difference of DECIMAL(38, 10)s cut by one digit answer as "
      + "Spark's, 38 nines with itself giving 2 * 10^37")
  void cutSumsRound() {
    var t = new DecimalType(38, 10);
    BigInteger nines = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    BigDecimal exact = new BigDecimal(nines, 10).add(new BigDecimal(nines, 10));
    assertEquals(new BigInteger("20000000000000000000000000000000000000"),
        exact.setScale(9, RoundingMode.HALF_UP).unscaledValue(),
        "Spark's answer of 38 nines with itself at DECIMAL(38, 10)");
    List<Row> rows = cutSumRows();
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        checkStored("a + b", t, t, rows, DEEP);
        checkStored("a - b", t, t, rows, DEEP);
      });
    }
    inMode(false, () -> {
      checkStored("try_add(a, b)", t, t, rows, DEEP);
      checkStored("try_subtract(a, b)", t, t, rows, DEEP);
    });
  }

  /** A BIGINT times a DECIMAL(18, 8): the long's edges and 500 seeded draws, both signs. */
  private static List<Row> bigintCutRows(DecimalType t) {
    var rows = new ArrayList<Row>(rows(DataTypes.LongType, t));
    var r = new Random(3636);
    for (int i = 0; i < 500; i++) {
      BigInteger b = new BigInteger(1 + r.nextInt(bound(t).bitLength()), r).min(bound(t));
      rows.add(new Row(BigInteger.valueOf(r.nextLong()), r.nextBoolean() ? b.negate() : b));
    }
    return rows;
  }

  /**
   * A {@code BIGINT} times a {@code DECIMAL(18, 8)}: coercion casts the long to
   * {@code DECIMAL(20, 0)}, whose 20 digits with the 18 make the exact 39 Spark cuts by one
   * digit; the product of a long and an 18-digit value is below {@code 10^38}. One test (6) of
   * part 363a3, which retires 361a's decline of this shape.
   */
  @Test
  @DisplayName("a BIGINT times a DECIMAL(18, 8) is the cut product of the long's cast and "
      + "answers as Spark's in the three modes")
  void bigintTimesCutDecimal() {
    var t = new DecimalType(18, 8);
    List<Row> rows = bigintCutRows(t);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> checkStored("a * b", DataTypes.LongType, t, rows, DEEP));
    }
    inMode(false, () -> checkStored("try_multiply(a, b)", DataTypes.LongType, t, rows, DEEP));
  }

  /**
   * The long lane's cap refuses the cut shapes, and the cap's words are {@code Analysis}'s: the
   * compiler reports the entry as over the emitter's fused budget, so the exact text is read
   * where the emitter throws it (part 363a3's test 7).
   */
  @Test
  @DisplayName("at maxChainDepth(16) the cut product and cut sum are declined by the long "
      + "lane's cap")
  void cutShapesDeeperThanTheCapDecline() {
    record Shape(String sql, DecimalType ta, DecimalType tb) { }
    List<Shape> shapes = List.of(
        new Shape("a * b = b * a", new DecimalType(19, 8), new DecimalType(19, 8)),
        new Shape("a + b > 0", new DecimalType(38, 10), new DecimalType(38, 10)),
        new Shape("a - b < 0", new DecimalType(38, 10), new DecimalType(38, 10)));
    VarkaEmitOptions capped = DEEP.toBuilder()
        .maxChainDepth(VarkaEmitBudget.MAX_CHAIN_DEPTH).build();
    for (Shape s : shapes) {
      assertNotEquals("fused", decline(s.sql(), s.ta(), s.tb(), capped),
          () -> s.sql() + " is deeper than the 16-level cap");
      List<Attribute> columns =
          List.of(VarkaSqlResolve.column("a", s.ta()), VarkaSqlResolve.column("b", s.tb()));
      CompiledVarkaPredicate compiled = VarkaExpressionCompiler.compilePredicate(
          VarkaSqlResolve.parse(s.sql(), seq(columns)), seq(columns), DEEP,
          VarkaAdmission.NO_HOST_REFUSAL)
          .orElseThrow(() -> new AssertionError(s.sql() + " does not fuse under DEEP"));
      IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
          () -> VarkaLoopEmitter.emit("org.apache.spark.sql.varka.execution.VarkaCut",
              compiled.fused().outputs(), compiled.fused().inputOrdinals().size(),
              compiled.fused().numLiterals(), null, null, capped));
      assertTrue(refused.getMessage().contains("chain deeper than MAX_CHAIN_DEPTH=16"),
          refused::getMessage);
    }
  }

  /**
   * The cut arms' two-lane refusals, by the compiler's own admission: their operands are read
   * by the decimal pair's reader, which declines with
   * {@code VarkaDecimalCompiler.TWO_LANE_READ_REASON}; with the admission off each fuses
   * (part 363a3's test 8).
   */
  @Test
  @DisplayName("the cut product, sum and difference decline at two long lanes by the reader's "
      + "reason, and fuse with the admission off")
  void cutShapesTwoLaneRefusals() {
    record Shape(String sql, DecimalType ta, DecimalType tb) { }
    List<Shape> shapes = List.of(
        new Shape("a * b", new DecimalType(19, 8), new DecimalType(19, 8)),
        new Shape("a + b", new DecimalType(38, 10), new DecimalType(38, 10)),
        new Shape("a - b", new DecimalType(38, 10), new DecimalType(38, 10)));
    for (Shape s : shapes) {
      List<Attribute> columns =
          List.of(VarkaSqlResolve.column("a", s.ta()), VarkaSqlResolve.column("b", s.tb()));
      NamedExpression entry = VarkaSqlResolve.named(
          VarkaSqlResolve.parse(s.sql(), seq(columns)), "c");
      var entries = CollectionConverters.asScala(List.of(entry)).toSeq();
      var declines = VarkaExpressionCompiler.declines(entries, seq(columns),
          VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), true));
      assertEquals(1, declines.size(), s.sql());
      assertEquals(TWO_LANE_READ_REASON, declines.get(declines.firstKey()).reason(), s.sql());
      // DEEP pins the cap, the byte budget and CSE, so the arm is the only thing admission
      // decides: BASE would let the configuration or the 128-bit cap decline the shape first.
      assertTrue(VarkaExpressionCompiler.declines(entries, seq(columns), DEEP,
          new VarkaAdmission(Set.of(), false)).isEmpty(), s.sql());
      assertTrue(VarkaExpressionCompiler.compile(entries, seq(columns), DEEP).isPresent(),
          s.sql());
    }
  }

  /**
   * {@code VarkaDecimalCompiler.TWO_LANE_WIDE_REASON}, a constant of a class this package cannot
   * see.
   */
  static final String TWO_LANE_WIDE_REASON = "a decimal rescale, checked sum or product past 18 "
      + "digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded "
      + "and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, "
      + "VARKA-698)";

  /**
   * {@code VarkaDecimalCompiler.TWO_LANE_READ_REASON}, a constant of a class this package cannot
   * see.
   */
  static final String TWO_LANE_READ_REASON = "a DECIMAL operand of a projection entry, on an "
      + "x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or "
      + "two-vector rearrange there, so the decimal slots' load and check, and a lane pair's "
      + "compares, would run the Vector API's Java fallback, slower than the row engine "
      + "(VARKA-597)";

  /**
   * One two-scale split type pair (`VARKA-363.md` 11.4.6): the coarser operand (the smaller
   * scale), the finer one, and the digits j it is rescaled up by and the k Spark cuts.
   */
  private record SplitType(DecimalType coarse, DecimalType fine, int j, int k) { }

  /** The type pairs of tests (2), (4) and (7), which test (3) draws 5000 rows of each. */
  private static final List<SplitType> SPLIT_TYPES = List.of(
      new SplitType(new DecimalType(30, 2), new DecimalType(38, 10), 8, 1),
      new SplitType(new DecimalType(38, 6), new DecimalType(38, 7), 1, 1),
      new SplitType(new DecimalType(10, 0), new DecimalType(38, 30), 30, 3));

  /** A value uniform in {@code [-bound, bound]}. */
  private static BigInteger uniform(Random r, BigInteger bound) {
    if (bound.signum() == 0) {
      return BigInteger.ZERO;
    }
    BigInteger v = new BigInteger(1 + r.nextInt(bound.bitLength()), r).min(bound);
    return r.nextBoolean() ? v : v.negate();
  }

  /** A value uniform in {@code [0, bound]}. */
  private static BigInteger nonNegative(Random r, BigInteger bound) {
    if (bound.signum() == 0) {
      return BigInteger.ZERO;
    }
    return new BigInteger(1 + r.nextInt(bound.bitLength()), r).min(bound);
  }

  /** The split rule's answer to the exact {@code a * 10^j + b'}, {@code HALF_UP} of it by k. */
  private static BigInteger splitAnswer(BigInteger a, BigInteger b, int j, int k) {
    BigInteger e = a.multiply(BigInteger.TEN.pow(j)).add(b);
    return new BigDecimal(e).movePointLeft(k).setScale(0, RoundingMode.HALF_UP)
        .toBigIntegerExact();
  }

  /**
   * The {@code count} draws of test (3) for one type pair, in the three SQL rows that make every
   * row's exact value {@code E = a * 10^j + b'}: {@code (a, b')} for {@code a + b}, {@code (a,
   * -b')} for {@code a - b} and {@code (-a, b')} for {@code b - a}. A third of the rows tie the
   * finer operand at the cut, half of them on each side of the quotient.
   */
  private static List<List<Row>> splitDraws(SplitType t, int count, long seed) {
    return splitDraws(t, count, seed, bound(t.coarse()));
  }

  /**
   * {@link #splitDraws} whose coarser operand stays within {@code topA}, the guarded form's
   * bound {@code 10^(38 - i) - 1}: inside it the guard does not fire, so every draw has a
   * kernel answer to hold to Spark's (`VARKA-363.md` 11.4.8).
   */
  private static List<List<Row>> splitDraws(SplitType t, int count, long seed, BigInteger topA) {
    var r = new Random(seed);
    BigInteger topB = bound(t.fine());
    BigInteger tenK = BigInteger.TEN.pow(t.k());
    BigInteger half = BigInteger.valueOf(5).multiply(BigInteger.TEN.pow(t.k() - 1));
    BigInteger tenJ = BigInteger.TEN.pow(t.j());
    var sums = new ArrayList<Row>();
    var diffs = new ArrayList<Row>();
    var reverses = new ArrayList<Row>();
    for (int d = 0; d < count; d++) {
      BigInteger a;
      BigInteger b;
      if (d % 3 != 0) {
        a = uniform(r, topA);
        b = uniform(r, topB);
      } else {
        BigInteger q = nonNegative(r, topB.subtract(half).divide(tenK));
        int sg = r.nextBoolean() ? 1 : -1;
        b = q.multiply(tenK).add(half).multiply(BigInteger.valueOf(sg));
        BigInteger m = b.abs().divide(tenJ).add(BigInteger.valueOf((d / 3) % 2));
        a = m.compareTo(topA) <= 0 ? m.multiply(BigInteger.valueOf(-sg)) : uniform(r, topA);
      }
      sums.add(new Row(a, b));
      diffs.add(new Row(a, b.negate()));
      reverses.add(new Row(a.negate(), b));
    }
    return List.of(sums, diffs, reverses);
  }

  /**
   * Every type pair the digit form admits (`VARKA-363.md` 11.4.7): the scales differ, Spark cuts
   * the sum at {@code k = j + 1} from the larger scale, and the coarser operand is the one of the
   * smaller scale. The rule is the compiler's, read from the types alone; replicating it here
   * picks the 10912 pairs the cut suite's sweep counts.
   */
  private static List<SplitType> digitTypes() {
    NumericEvalContext context =
        NumericEvalContext$.MODULE$.apply(EvalMode$.MODULE$.LEGACY(), true);
    var out = new ArrayList<SplitType>();
    for (int p1 = 1; p1 <= 38; p1++) {
      for (int s1 = 0; s1 <= p1; s1++) {
        var t1 = new DecimalType(p1, s1);
        for (int p2 = 1; p2 <= 38; p2++) {
          for (int s2 = 0; s2 <= p2; s2++) {
            if (s1 == s2) {
              continue;
            }
            var t2 = new DecimalType(p2, s2);
            var result = (DecimalType) new Add(new BoundReference(0, t1, true),
                new BoundReference(1, t2, true), context).dataType();
            int big = Math.max(s1, s2);
            if (result.scale() >= big) {
              continue;
            }
            boolean leftIsA = s1 < s2;
            var a = leftIsA ? t1 : t2;
            var b = leftIsA ? t2 : t1;
            int j = big - a.scale();
            int k = big - result.scale();
            if (k == j + 1) {
              out.add(new SplitType(a, b, j, k));
            }
          }
        }
      }
    }
    return out;
  }

  /**
   * The value nearest {@code c} within {@code [-cMax, cMax]} for which {@code |a + c'| % 10} is
   * 5, scanning {@code c - 10} to {@code c + 10} (`VARKA-363.md` 11.4.7, test (3)); null when
   * none does, and the row is drawn uniformly instead.
   */
  private static BigInteger nearestTie(BigInteger a, BigInteger c, BigInteger cMax) {
    BigInteger five = BigInteger.valueOf(5);
    BigInteger best = null;
    for (int d = -10; d <= 10; d++) {
      BigInteger cand = c.add(BigInteger.valueOf(d));
      if (cand.abs().compareTo(cMax) > 0
          || !a.add(cand).abs().mod(BigInteger.TEN).equals(five)) {
        continue;
      }
      if (best == null || cand.subtract(c).abs().compareTo(best.subtract(c).abs()) < 0) {
        best = cand;
      }
    }
    return best;
  }

  /**
   * The {@code count} draws of the digit form's test (3) for one type pair, in the three SQL rows
   * that make every row's exact value {@code E = a * 10^j + b'}: {@code (a, b')} for {@code a +
   * b}, {@code (a, -b')} for {@code a - b} and {@code (-a, b')} for {@code b - a}. A third of the
   * rows tie the exact sum at the cut, its digit 5.
   */
  private static List<List<Row>> digitDraws(SplitType t, int count, long seed) {
    var r = new Random(seed);
    BigInteger topA = bound(t.coarse());
    BigInteger topB = bound(t.fine());
    BigInteger tenJ = BigInteger.TEN.pow(t.j());
    BigInteger cMax = topB.divide(tenJ);
    var sums = new ArrayList<Row>();
    var diffs = new ArrayList<Row>();
    var reverses = new ArrayList<Row>();
    for (int d = 0; d < count; d++) {
      BigInteger a;
      BigInteger b;
      if (d % 3 != 0) {
        a = uniform(r, topA);
        b = uniform(r, topB);
      } else {
        a = uniform(r, topA);
        BigInteger c = uniform(r, cMax);
        BigInteger cp = nearestTie(a, c, cMax);
        b = cp == null ? uniform(r, topB) : cp.multiply(tenJ);
      }
      sums.add(new Row(a, b));
      diffs.add(new Row(a, b.negate()));
      reverses.add(new Row(a.negate(), b));
    }
    return List.of(sums, diffs, reverses);
  }

  /**
   * The split form over the cut at {@code k = 1, i = 7}: {@code DECIMAL(30, 2) + DECIMAL(38, 10)}
   * typed {@code DECIMAL(38, 9)}, the sheet's exact vectors, sums and differences alike
   * (`VARKA-363.md` 11.4.6). {@code 1 + (-15)} is the exact {@code 99999985} at scale 10, which
   * rounds to {@code 9999999} at scale 9.
   */
  @Test
  @DisplayName("DECIMAL(30, 2) + DECIMAL(38, 10) cut to DECIMAL(38, 9) answers the split "
      + "form's vectors, the differences with the right operand negated")
  void splitSumVectors() {
    var coarse = new DecimalType(30, 2);
    var fine = new DecimalType(38, 10);
    record Vector(BigInteger a, BigInteger b, BigInteger want) { }
    var vectors = List.of(
        new Vector(BigInteger.ONE, BigInteger.valueOf(-15), BigInteger.valueOf(9999999)),
        new Vector(BigInteger.valueOf(2), BigInteger.valueOf(-15), BigInteger.valueOf(19999999)),
        new Vector(BigInteger.ZERO, BigInteger.valueOf(15), BigInteger.valueOf(2)),
        new Vector(BigInteger.ZERO, BigInteger.valueOf(-15), BigInteger.valueOf(-2)),
        new Vector(BigInteger.valueOf(-1), BigInteger.valueOf(15),
            BigInteger.valueOf(-9999999)),
        new Vector(BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO));
    var sums = new ArrayList<Row>();
    var diffs = new ArrayList<Row>();
    for (Vector v : vectors) {
      assertEquals(v.want(), splitAnswer(v.a(), v.b(), 8, 1), v::toString);
      sums.add(new Row(v.a(), v.b()));
      diffs.add(new Row(v.a(), v.b().negate()));
    }
    // The nulls of either operand and of both: the split form propagates them, as Spark does.
    for (Row r : List.of(new Row(null, BigInteger.valueOf(15)),
        new Row(BigInteger.ONE, null), new Row(null, null))) {
      sums.add(r);
      diffs.add(new Row(r.a(), r.b() == null ? null : r.b().negate()));
    }
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        checkStored("a + b", coarse, fine, sums, DEEP);
        checkStored("a - b", coarse, fine, diffs, DEEP);
        // The split sum under the pair's negation, a choice and a coalesce, which build it
        // through pair as their operand rather than decline it as wide arithmetic below them.
        checkStored("-(a + b)", coarse, fine, sums, DEEP);
        checkStored("IF(a > b, a + b, a)", coarse, fine, sums, DEEP);
        checkStored("coalesce(a - b, a)", coarse, fine, diffs, DEEP);
      });
    }
    inMode(false, () -> {
      checkStored("try_add(a, b)", coarse, fine, sums, DEEP);
      checkStored("try_subtract(a, b)", coarse, fine, diffs, DEEP);
    });
  }

  /**
   * 5000 seeded draws of each of tests (2)'s, (4)'s and (7)'s type pairs, a third of them ties of
   * the finer operand at the cut, held to Spark's {@code Decimal} as sums and differences in both
   * operand orders, in the three modes (`VARKA-363.md` 11.4.6, test (3)).
   */
  @Test
  @DisplayName("5000 seeded draws of the split form's type pairs, the finer operand's ties among "
      + "them, answer as Spark's Decimal in the three modes")
  void splitSumDraws() {
    for (SplitType t : SPLIT_TYPES) {
      List<List<Row>> draws = splitDraws(t, 5000, 3631);
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> {
          storedOrDeclined("a + b", t.coarse(), t.fine(), ansi, DEEP, draws.get(0));
          storedOrDeclined("a - b", t.coarse(), t.fine(), ansi, DEEP, draws.get(1));
          storedOrDeclined("b - a", t.coarse(), t.fine(), ansi, DEEP, draws.get(2));
        });
      }
      inMode(false, () -> {
        storedOrDeclined("try_add(a, b)", t.coarse(), t.fine(), false, DEEP, draws.get(0));
        storedOrDeclined("try_subtract(a, b)", t.coarse(), t.fine(), false, DEEP, draws.get(1));
        storedOrDeclined("try_subtract(b, a)", t.coarse(), t.fine(), false, DEEP, draws.get(2));
      });
    }
  }

  /**
   * The split form's live check: {@code DECIMAL(38, 6) + DECIMAL(38, 7)} typed {@code DECIMAL(38,
   * 6)} has {@code k = 1} and {@code i = 0}, and the exact sum's rounding can reach
   * {@code 10^38}, which is null under LEGACY and TRY and a declined batch under ANSI
   * (`VARKA-363.md` 11.4.6, test (4)).
   */
  @Test
  @DisplayName("the split form's live check rounds DECIMAL(38, 6) + DECIMAL(38, 7) to 10^38, "
      + "null under LEGACY and TRY and a declined batch under ANSI")
  void splitSumLiveCheck() {
    var coarse = new DecimalType(38, 6);
    var fine = new DecimalType(38, 7);
    BigInteger nines = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    assertEquals(nines, splitAnswer(nines, BigInteger.valueOf(4), 1, 1),
        "(10^38 - 1) + 4 rounds back to 10^38 - 1");
    assertEquals(BigInteger.TEN.pow(38), splitAnswer(nines, BigInteger.valueOf(5), 1, 1),
        "(10^38 - 1) + 5 rounds to 10^38");
    List<Row> given = List.of(
        new Row(nines, BigInteger.valueOf(4)),
        new Row(nines, BigInteger.valueOf(5)),
        new Row(BigInteger.ZERO, BigInteger.ZERO),
        new Row(BigInteger.ONE, BigInteger.valueOf(-4)),
        new Row(BigInteger.ONE.negate(), BigInteger.valueOf(5)));
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> storedOrDeclined("a + b", coarse, fine, ansi, DEEP, given));
    }
    inMode(false, () -> storedOrDeclined("try_add(a, b)", coarse, fine, false, DEEP, given));
    // The overflow is the check's own, so a null test over the sum is not the operands': its
    // consumers decline to the row engine, which knows the null the rounded value can be.
    assertEquals("the validity of a decimal sum cut by its finer operand's rounding with a live "
        + "check: its overflow nulls or fails rows its operands do not, so its null test, "
        + "coalesce or pick is left to the row engine (VARKA-363)",
        decline("(a + b) IS NULL", coarse, fine));
    assertEquals("the validity of a decimal sum cut by its finer operand's rounding with a live "
        + "check: its overflow nulls or fails rows its operands do not, so its null test, "
        + "coalesce or pick is left to the row engine (VARKA-363)",
        decline("coalesce(a + b, a) IS NOT NULL", coarse, fine));
  }

  /**
   * The split arm's two-lane refusal, by the compiler's own admission, as part 363a3's test (8):
   * {@code splitSum} asks {@code sink.declinesTwoLaneChecks()} first and declines with
   * {@code TWO_LANE_WIDE_REASON}; with the admission off it fuses under {@code DEEP}.
   */
  @Test
  @DisplayName("the split sum declines at two long lanes by the arm's own reason and fuses "
      + "with the admission off")
  void splitSumTwoLaneRefusal() {
    var coarse = new DecimalType(30, 2);
    var fine = new DecimalType(38, 10);
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", coarse), VarkaSqlResolve.column("b", fine));
    NamedExpression entry =
        VarkaSqlResolve.named(VarkaSqlResolve.parse("a + b", seq(columns)), "c");
    var entries = CollectionConverters.asScala(List.of(entry)).toSeq();
    var declines = VarkaExpressionCompiler.declines(entries, seq(columns),
        VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), true));
    assertEquals(1, declines.size());
    assertEquals(TWO_LANE_WIDE_REASON, declines.get(declines.firstKey()).reason());
    assertTrue(VarkaExpressionCompiler.declines(entries, seq(columns), DEEP,
        new VarkaAdmission(Set.of(), false)).isEmpty());
    assertTrue(VarkaExpressionCompiler.compile(entries, seq(columns), DEEP).isPresent());
  }

  /**
   * The split form's two {@code pairTimesWord} rescales: {@code DECIMAL(10, 0) + DECIMAL(38, 30)}
   * typed {@code DECIMAL(38, 27)} has {@code i = 27}, so {@code A} is built by an 18-digit and a
   * 9-digit rescale. The sheet's vectors, then 1000 seeded draws against Spark's Decimal
   * (`VARKA-363.md` 11.4.6, test (7)).
   */
  @Test
  @DisplayName("DECIMAL(10, 0) + DECIMAL(38, 30) cut to DECIMAL(38, 27) answers the sheet's "
      + "vectors and 1000 draws through two pairTimesWord rescales")
  void splitSumTwiceRescaled() {
    var coarse = new DecimalType(10, 0);
    var fine = new DecimalType(38, 30);
    BigInteger nines10 = BigInteger.TEN.pow(10).subtract(BigInteger.ONE);
    BigInteger nines38 = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    record Vector(BigInteger a, BigInteger b, String want) { }
    var vectors = List.of(
        new Vector(nines10, BigInteger.ZERO, "9999999999000000000000000000000000000"),
        new Vector(BigInteger.ONE, BigInteger.valueOf(1500),
            "1000000000000000000000000002"),
        new Vector(BigInteger.ONE, BigInteger.valueOf(-1500),
            "999999999999999999999999999"),
        new Vector(nines10, nines38, "10099999999000000000000000000000000000"));
    var sums = new ArrayList<Row>();
    var diffs = new ArrayList<Row>();
    for (Vector v : vectors) {
      BigInteger want = new BigInteger(v.want());
      assertEquals(want, splitAnswer(v.a(), v.b(), 30, 3), v::toString);
      sums.add(new Row(v.a(), v.b()));
      diffs.add(new Row(v.a(), v.b().negate()));
    }
    SplitType t = SPLIT_TYPES.get(2);
    assertEquals(27, t.j() - t.k(), "i = 27");
    List<List<Row>> draws = splitDraws(t, 1000, 3637);
    sums.addAll(draws.get(0));
    diffs.addAll(draws.get(1));
    var reverses = draws.get(2);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        checkStored("a + b", coarse, fine, sums, DEEP);
        checkStored("a - b", coarse, fine, diffs, DEEP);
        checkStored("b - a", coarse, fine, reverses, DEEP);
      });
    }
    inMode(false, () -> {
      checkStored("try_add(a, b)", coarse, fine, sums, DEEP);
      checkStored("try_subtract(a, b)", coarse, fine, diffs, DEEP);
      checkStored("try_subtract(b, a)", coarse, fine, reverses, DEEP);
    });
  }

  /**
   * The digit form over the cut at {@code k = 2, j = 1}: {@code DECIMAL(38, 9) + DECIMAL(38, 10)}
   * typed {@code DECIMAL(38, 8)}, the sheet's exact vectors, sums and differences alike
   * (`VARKA-363.md` 11.4.7). {@code 1 + (-60)} is the exact {@code -50} at scale 10, which
   * rounds to {@code -1} at scale 8: the negative tie the select's {@code c_gt} arm takes.
   */
  @Test
  @DisplayName("DECIMAL(38, 9) + DECIMAL(38, 10) cut to DECIMAL(38, 8) answers the digit form's "
      + "vectors, the differences with the right operand negated")
  void digitSumVectors() {
    withPrecisionLoss(() -> {
    var coarse = new DecimalType(38, 9);
    var fine = new DecimalType(38, 10);
    BigInteger nines = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    record Vector(BigInteger a, BigInteger b, String want) { }
    var vectors = List.of(
        new Vector(BigInteger.ONE, BigInteger.valueOf(49), "1"),
        new Vector(BigInteger.ONE, BigInteger.valueOf(40), "1"),
        new Vector(BigInteger.ONE.negate(), BigInteger.valueOf(-40), "-1"),
        new Vector(BigInteger.ONE, BigInteger.valueOf(-60), "-1"),
        new Vector(BigInteger.ZERO, BigInteger.valueOf(50), "1"),
        new Vector(BigInteger.ZERO, BigInteger.valueOf(-50), "-1"),
        new Vector(BigInteger.ZERO, BigInteger.valueOf(49), "0"),
        new Vector(BigInteger.ONE.negate(), BigInteger.valueOf(50), "0"),
        new Vector(BigInteger.valueOf(2), BigInteger.valueOf(-70), "-1"),
        new Vector(BigInteger.ZERO, BigInteger.ZERO, "0"),
        new Vector(nines, nines, "11000000000000000000000000000000000000"),
        new Vector(nines.negate(), nines.negate(), "-11000000000000000000000000000000000000"),
        new Vector(nines, nines.negate(), "9000000000000000000000000000000000000"));
    var sums = new ArrayList<Row>();
    var diffs = new ArrayList<Row>();
    var reverses = new ArrayList<Row>();
    for (Vector v : vectors) {
      assertEquals(new BigInteger(v.want()), splitAnswer(v.a(), v.b(), 1, 2), v::toString);
      sums.add(new Row(v.a(), v.b()));
      diffs.add(new Row(v.a(), v.b().negate()));
      reverses.add(new Row(v.a().negate(), v.b()));
    }
    // The nulls of either operand and of both: the digit form propagates them, as Spark does.
    for (Row r : List.of(new Row(null, BigInteger.valueOf(15)),
        new Row(BigInteger.ONE, null), new Row(null, null))) {
      sums.add(r);
      diffs.add(new Row(r.a(), r.b() == null ? null : r.b().negate()));
      reverses.add(new Row(r.a() == null ? null : r.a().negate(), r.b()));
    }
    var first = new SplitType(coarse, fine, 1, 2);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        digitCheck(first, "a + b", sums);
        digitCheck(first, "a - b", diffs);
        // With the finer operand first, b - a negates the coarser one.
        digitCheck(first, "b - a", reverses);
      });
    }
    inMode(false, () -> {
      digitCheck(first, "try_add(a, b)", sums);
      digitCheck(first, "try_subtract(a, b)", diffs);
      digitCheck(first, "try_subtract(b, a)", reverses);
    });
    // Part 363c1's compiler suite asserted that DECIMAL(38, 10) + DECIMAL(38, 7) -- the coarser
    // operand DECIMAL(38, 7), j = 3 -- declined naming row 363; the digit form admits it now,
    // and VARKA-363.md 11.6 asks the assertion to become a check of the same shape. Under DEEP
    // it declines over the emitter's C1 method budget (loopMasked0 is 8306 bytes), and a budget
    // up to the class-file cap admits its kernel, which the draws hold to Spark's.
    var j3coarse = new DecimalType(38, 7);
    var j3fine = new DecimalType(38, 10);
    List<Attribute> j3columns =
        List.of(VarkaSqlResolve.column("a", j3coarse), VarkaSqlResolve.column("b", j3fine));
    var j3entries = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(
        VarkaSqlResolve.parse("a + b", seq(j3columns)), "c"))).toSeq();
    var j3declines = VarkaExpressionCompiler.declines(j3entries, seq(j3columns), DEEP);
    assertEquals(1, j3declines.size(), j3declines.toString());
    assertTrue(j3declines.get(j3declines.firstKey()).reason().contains("method budget"),
        j3declines.toString());
    VarkaEmitOptions admits = DEEP.toBuilder().methodByteBudget(65535).build();
    List<List<Row>> j3draws = digitDraws(new SplitType(j3coarse, j3fine, 3, 4), 200, 3633);
    checkStored("a + b", j3coarse, j3fine, j3draws.get(0), admits);
    checkStored("a - b", j3coarse, j3fine, j3draws.get(1), admits);
    });
  }

  /**
   * 250 seeded draws of each of 20 digit-form type pairs, a third of them ties of the exact sum
   * at the cut, held to Spark's {@code Decimal} as sums and differences in both operand orders,
   * in the three modes, and one shape hash for the three modes: the digit form's check is dead
   * (`VARKA-363.md` 11.4.7, test (3)). The 19 drawn pairs are the first the seeded draw meets
   * whose kernels the emitter serves within its C1 method budget of 8000 bytes: a pair whose
   * masked loop is over it declines in production, so its kernel has no answer to hold. The
   * sheet's pair's forms are held at the class-file cap where this configuration's budget
   * declines one ({@link #digitCheck}).
   */
  @Test
  @DisplayName("250 seeded draws of 20 digit-form type pairs the emitter serves, their ties "
      + "among them, answer as Spark's Decimal in the three modes with one shape hash")
  void digitSumDraws() {
    withPrecisionLoss(() -> {
    List<SplitType> digit = digitTypes();
    assertEquals(10912, digit.size(), "the digit form's type pairs");
    SplitType first = new SplitType(new DecimalType(38, 9), new DecimalType(38, 10), 1, 2);
    // The ordered sweep visits each unordered pair twice, as (t1, t2) and as (t2, t1); the
    // draw takes one copy of each, so 20 pairs are 20 distinct pairs.
    var pool = new ArrayList<>(new LinkedHashSet<>(digit));
    assertTrue(pool.remove(first), "DECIMAL(38, 9) + DECIMAL(38, 10) is a digit pair");
    var pairs = new ArrayList<SplitType>();
    pairs.add(first);
    var pick = new Random(3632);
    while (pairs.size() < 20) {
      assertTrue(!pool.isEmpty(), () -> "only " + pairs.size()
          + " of the digit-form pairs the emitter serves were found");
      SplitType t = pool.remove(pick.nextInt(pool.size()));
      // A pair whose masked loop is over the emitter's C1 method budget (8000 bytes) declines
      // in production, so its kernel has no answer to hold to Spark's: the draw keeps the
      // pairs the emitter serves.
      if (digitFuses(t)) {
        pairs.add(t);
      }
    }
    for (SplitType t : pairs) {
      List<List<Row>> draws = digitDraws(t, 250, 3632);
      for (boolean ansi : new boolean[] {true, false}) {
        inMode(ansi, () -> {
          digitCheck(t, "a + b", draws.get(0));
          digitCheck(t, "a - b", draws.get(1));
          digitCheck(t, "b - a", draws.get(2));
        });
      }
      inMode(false, () -> {
        digitCheck(t, "try_add(a, b)", draws.get(0));
        digitCheck(t, "try_subtract(a, b)", draws.get(1));
        digitCheck(t, "try_subtract(b, a)", draws.get(2));
      });
    }
    // The check is dead, so ANSI, LEGACY and TRY compile one kernel for the same shape.
    var hashes = new LinkedHashSet<String>();
    inMode(true, () -> hashes.add(shapeHash("a + b", first.coarse(), first.fine())));
    inMode(false, () -> hashes.add(shapeHash("a + b", first.coarse(), first.fine())));
    hashes.add(shapeHash("try_add(a, b)", first.coarse(), first.fine()));
    assertEquals(1, hashes.size(), hashes::toString);
    });
  }

  /**
   * The digit arm's two-lane refusal, by the compiler's own admission, as part 363a3's test (8):
   * {@code splitSum}, {@code digitSum}'s only caller, asks {@code sink.declinesTwoLaneChecks()}
   * first and declines with {@code TWO_LANE_WIDE_REASON} (the digit sum repeats the guard for a
   * direct caller); with the admission off it fuses under {@code DEEP}.
   */
  @Test
  @DisplayName("the digit form declines at two long lanes by the arm's own reason and fuses with "
      + "the admission off")
  void digitSumTwoLaneRefusal() {
    withPrecisionLoss(() -> {
    var coarse = new DecimalType(38, 9);
    var fine = new DecimalType(38, 10);
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", coarse), VarkaSqlResolve.column("b", fine));
    NamedExpression entry =
        VarkaSqlResolve.named(VarkaSqlResolve.parse("a + b", seq(columns)), "c");
    var entries = CollectionConverters.asScala(List.of(entry)).toSeq();
    var declines = VarkaExpressionCompiler.declines(entries, seq(columns),
        VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), true));
    assertEquals(1, declines.size());
    assertEquals(TWO_LANE_WIDE_REASON, declines.get(declines.firstKey()).reason());
    assertTrue(VarkaExpressionCompiler.declines(entries, seq(columns), DEEP,
        new VarkaAdmission(Set.of(), false)).isEmpty());
    assertTrue(VarkaExpressionCompiler.compile(entries, seq(columns), DEEP).isPresent());
    });
  }

  /**
   * The digit form's chain is deeper than the long lane's cap of 16, so at {@code
   * maxChainDepth(16)} the emitter refuses it with the cap's words (part 363a3's test 7,
   * `VARKA-363.md` 11.3 decision 9).
   */
  @Test
  @DisplayName("at maxChainDepth(16) the digit sum is declined by the long lane's cap")
  void digitSumDeeperThanTheCapDeclines() {
    withPrecisionLoss(() -> {
    var coarse = new DecimalType(38, 9);
    var fine = new DecimalType(38, 10);
    // The chain's depth is the IR's, the same under every configuration; the byte budget is not:
    // under maskFromWord=true the difference's masked loop is 8060 bytes, over DEEP's 8000, so
    // the cap is measured at a budget up to the class-file cap, where the depth alone decides.
    VarkaEmitOptions admits = DEEP.toBuilder().methodByteBudget(65535).build();
    VarkaEmitOptions capped = admits.toBuilder()
        .maxChainDepth(VarkaEmitBudget.MAX_CHAIN_DEPTH).build();
    for (String sql : List.of("a + b > 0", "a - b < 0")) {
      assertNotEquals("fused", decline(sql, coarse, fine, capped),
          () -> sql + " is deeper than the 16-level cap");
      List<Attribute> columns =
          List.of(VarkaSqlResolve.column("a", coarse), VarkaSqlResolve.column("b", fine));
      CompiledVarkaPredicate compiled = VarkaExpressionCompiler.compilePredicate(
          VarkaSqlResolve.parse(sql, seq(columns)), seq(columns), admits,
          VarkaAdmission.NO_HOST_REFUSAL)
          .orElseThrow(() -> new AssertionError(
              sql + " does not fuse under the class-file cap"));
      IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
          () -> VarkaLoopEmitter.emit("org.apache.spark.sql.varka.execution.VarkaDigit",
              compiled.fused().outputs(), compiled.fused().inputOrdinals().size(),
              compiled.fused().numLiterals(), null, null, capped));
      assertTrue(refused.getMessage().contains("chain deeper than MAX_CHAIN_DEPTH=16"),
          refused::getMessage);
    }
    });
  }

  /**
   * The guarded split form's vectors (`VARKA-363.md` 11.4.8): {@code DECIMAL(38, 0) +
   * DECIMAL(38, 10)} typed {@code DECIMAL(38, 6)} has {@code j = 10}, {@code k = 4} and
   * {@code i = 6}, so its guard is {@code |a| <= 10^32 - 1}. At the guard's edge the answer is
   * Spark's; past it, and where the rounded sum leaves 38 digits inside it, the batch declines
   * or the check nulls as the mode says.
   */
  @Test
  @DisplayName("DECIMAL(38, 0) + DECIMAL(38, 10) cut to DECIMAL(38, 6) answers the guarded "
      + "split form's vectors, overflows inside its guard and declines past it in every mode")
  void guardedSplitSumVectors() {
    withPrecisionLoss(() -> {
    var coarse = new DecimalType(38, 0);
    var fine = new DecimalType(38, 10);
    BigInteger top = BigInteger.TEN.pow(32);
    BigInteger guardTop = top.subtract(BigInteger.ONE);
    BigInteger nines = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    // The guard's edge itself: (10^32 - 1) + 0 is the rescaled operand with six zeros.
    assertEquals(guardTop.multiply(BigInteger.TEN.pow(6)),
        splitAnswer(guardTop, BigInteger.ZERO, 10, 4), "(10^32 - 1) + 0");
    assertEquals(BigInteger.valueOf(1000002), splitAnswer(BigInteger.ONE,
        BigInteger.valueOf(15000), 10, 4), "1 + 15000");
    assertEquals(BigInteger.valueOf(999999), splitAnswer(BigInteger.ONE,
        BigInteger.valueOf(-15000), 10, 4), "1 + (-15000)");
    assertEquals(BigInteger.valueOf(1000001), splitAnswer(BigInteger.ONE,
        BigInteger.valueOf(14999), 10, 4), "1 + 14999");
    List<Row> given = List.of(
        // At the edge: a value in every mode.
        new Row(guardTop, BigInteger.ZERO),
        // Inside the guard, the rounded sum passes 10^38 - 1: null in LEGACY and TRY, the
        // batch declined in ANSI.
        new Row(guardTop, nines),
        new Row(guardTop.negate(), nines.negate()),
        // Past the guard, where Spark still answers a value; the batch declines in every mode.
        new Row(top, BigInteger.valueOf(-5).multiply(BigInteger.TEN.pow(13))),
        // Past the guard and over Spark's bound too.
        new Row(top, BigInteger.ZERO),
        new Row(BigInteger.ONE, BigInteger.valueOf(15000)),
        new Row(BigInteger.ONE, BigInteger.valueOf(-15000)),
        new Row(BigInteger.ONE, BigInteger.valueOf(14999)));
    Predicate<Row> pastGuard = r -> r.a() != null && r.a().abs().compareTo(guardTop) > 0;
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> storedOrDeclined("a + b", coarse, fine, ansi, DEEP, given, pastGuard));
    }
    inMode(false, () ->
        storedOrDeclined("try_add(a, b)", coarse, fine, false, DEEP, given, pastGuard));
    });
  }

  /**
   * 5000 seeded draws of the guarded pair inside its guard, a third of them ties of the finer
   * operand at the cut, held to Spark's {@code Decimal} as sums and differences in both operand
   * orders, in the three modes (`VARKA-363.md` 11.4.8).
   */
  @Test
  @DisplayName("5000 seeded draws inside the guarded form's guard, a third ties, answer as "
      + "Spark's Decimal in the three modes")
  void guardedSumDraws() {
    withPrecisionLoss(() -> {
    var coarse = new DecimalType(38, 0);
    var fine = new DecimalType(38, 10);
    SplitType t = new SplitType(coarse, fine, 10, 4);
    BigInteger guardTop = BigInteger.TEN.pow(32).subtract(BigInteger.ONE);
    List<List<Row>> draws = splitDraws(t, 5000, 3633, guardTop);
    for (boolean ansi : new boolean[] {true, false}) {
      inMode(ansi, () -> {
        storedOrDeclined("a + b", coarse, fine, ansi, DEEP, draws.get(0));
        storedOrDeclined("a - b", coarse, fine, ansi, DEEP, draws.get(1));
        storedOrDeclined("b - a", coarse, fine, ansi, DEEP, draws.get(2));
      });
    }
    inMode(false, () -> {
      storedOrDeclined("try_add(a, b)", coarse, fine, false, DEEP, draws.get(0));
      storedOrDeclined("try_subtract(a, b)", coarse, fine, false, DEEP, draws.get(1));
      storedOrDeclined("try_subtract(b, a)", coarse, fine, false, DEEP, draws.get(2));
    });
    });
  }

  /**
   * The guarded form's live check compiles to one kernel for LEGACY and TRY, which null an
   * overflow, and to another for ANSI, which declines its batch (`VARKA-363.md` 11.4.8).
   */
  @Test
  @DisplayName("the guarded split form compiles to one kernel for LEGACY and TRY and another "
      + "for ANSI")
  void guardedSumKernelsByMode() {
    withPrecisionLoss(() -> {
    var coarse = new DecimalType(38, 0);
    var fine = new DecimalType(38, 10);
    var hashes = new ArrayList<String>();
    inMode(false, () -> hashes.add(shapeHash("a + b", coarse, fine)));
    inMode(false, () -> hashes.add(shapeHash("try_add(a, b)", coarse, fine)));
    inMode(true, () -> hashes.add(shapeHash("a + b", coarse, fine)));
    assertEquals(hashes.get(0), hashes.get(1), hashes::toString);
    assertNotEquals(hashes.get(0), hashes.get(2), hashes::toString);
    });
  }

  /**
   * The guarded arm's two-lane refusal, by the compiler's own admission, and the long lane's cap
   * at {@code maxChainDepth(16)}, as part 363c2's digit form (`VARKA-363.md` 11.4.8).
   */
  @Test
  @DisplayName("the guarded split form declines at two long lanes by the arm's own reason and, "
      + "at maxChainDepth(16), by the cap's")
  void guardedSumRefusals() {
    withPrecisionLoss(() -> {
    var coarse = new DecimalType(38, 0);
    var fine = new DecimalType(38, 10);
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", coarse), VarkaSqlResolve.column("b", fine));
    NamedExpression entry =
        VarkaSqlResolve.named(VarkaSqlResolve.parse("a + b", seq(columns)), "c");
    var entries = CollectionConverters.asScala(List.of(entry)).toSeq();
    var declines = VarkaExpressionCompiler.declines(entries, seq(columns),
        VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), true));
    assertEquals(1, declines.size());
    assertEquals(TWO_LANE_WIDE_REASON, declines.get(declines.firstKey()).reason());
    assertTrue(VarkaExpressionCompiler.declines(entries, seq(columns), DEEP,
        new VarkaAdmission(Set.of(), false)).isEmpty());
    assertTrue(VarkaExpressionCompiler.compile(entries, seq(columns), DEEP).isPresent());
    // The chain's depth is the IR's, the same under every configuration; the byte budget is not,
    // so the cap is measured at a budget up to the class-file cap, where the depth alone decides.
    VarkaEmitOptions admits = DEEP.toBuilder().methodByteBudget(65535).build();
    VarkaEmitOptions capped = admits.toBuilder()
        .maxChainDepth(VarkaEmitBudget.MAX_CHAIN_DEPTH).build();
    for (String sql : List.of("a + b > 0", "a - b < 0")) {
      assertNotEquals("fused", decline(sql, coarse, fine, capped),
          () -> sql + " is deeper than the 16-level cap");
      CompiledVarkaPredicate compiled = VarkaExpressionCompiler.compilePredicate(
          VarkaSqlResolve.parse(sql, seq(columns)), seq(columns), admits,
          VarkaAdmission.NO_HOST_REFUSAL)
          .orElseThrow(() -> new AssertionError(
              sql + " does not fuse under the class-file cap"));
      IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
          () -> VarkaLoopEmitter.emit("org.apache.spark.sql.varka.execution.VarkaGuarded",
              compiled.fused().outputs(), compiled.fused().inputOrdinals().size(),
              compiled.fused().numLiterals(), null, null, capped));
      assertTrue(refused.getMessage().contains("chain deeper than MAX_CHAIN_DEPTH=16"),
          refused::getMessage);
    }
    });
  }

  /**
   * A sum class's key (`VARKA-363.md` 363c3 test (6)): the result's class (U, K, or a class C,
   * whose {@code width} is the split's form or a single scale), and the parts that make the
   * class one form: the operands' widths, the rescale kind on an operand of one scale, whether a
   * class K result is over a pair rescaled past 18 digits, and a split's cut and check.
   */
  private record SumClass(String form, String width, String rescale, boolean over, int k,
      boolean live) { }

  /** The two letters {@code L} (precision 18 or less) or {@code P} of {@code t1} then t2. */
  private static String widths(DecimalType t1, DecimalType t2) {
    return (t1.precision() <= 18 ? "L" : "P") + (t2.precision() <= 18 ? "L" : "P");
  }

  /**
   * The class of {@code t1 + t2} whose result is {@code result}, by the sheet's key, or null
   * where the result is within 18 digits (row 349's long sum, not a pair).
   */
  private static SumClass sumClass(DecimalType t1, DecimalType t2, DecimalType result) {
    int p1 = t1.precision();
    int s1 = t1.scale();
    int p2 = t2.precision();
    int s2 = t2.scale();
    int s = Math.max(s1, s2);
    int exact = Math.max(p1 - s1, p2 - s2) + s + 1;
    String width = widths(t1, t2);
    String rescale = "none";
    DecimalType a = null;
    DecimalType b = null;
    int rescaleDigits = 0;
    if (s1 != s2) {
      boolean leftIsA = s1 < s2;
      a = leftIsA ? t1 : t2;
      b = leftIsA ? t2 : t1;
      rescaleDigits = s - a.scale();
      rescale = (a.precision() <= 18 ? "L" : "P")
          + (rescaleDigits <= 9 ? "1" : rescaleDigits <= 18 ? "2" : "W");
    }
    if (result.precision() <= 18) {
      return null;
    }
    if (exact <= 38) {
      return new SumClass("U", width, rescale, false, 0, false);
    }
    if (result.scale() == s) {
      return new SumClass("K", width, rescale,
          a != null && a.precision() + rescaleDigits > 38, 0, false);
    }
    if (s1 == s2) {
      return new SumClass("C", width, "one scale", false, 0, false);
    }
    // The cut at two scales, as Cut.ofSplit builds it (11.4.6 to 11.4.8).
    int j = s - a.scale();
    int cutDigits = s - result.scale();
    int i = j - cutDigits;
    if (cutDigits == j + 1) {
      return new SumClass("C", "DIGIT", null, false, cutDigits, false);
    }
    BigInteger ten = BigInteger.TEN.pow(cutDigits);
    BigInteger top = BigInteger.TEN.pow(a.precision()).subtract(BigInteger.ONE)
        .multiply(BigInteger.TEN.pow(i))
        .add(BigInteger.TEN.pow(b.precision()).subtract(BigInteger.ONE)
            .add(ten.shiftRight(1)).divide(ten));
    boolean live = top.compareTo(BigInteger.TEN.pow(38).subtract(BigInteger.ONE)) > 0;
    return new SumClass("C", a.precision() + i <= 38 ? "SPLIT" : "GUARDED", null, false,
        cutDigits, live);
  }

  /** Why {@code sql} does not compile as a projection's one output under {@code AUTO_CAP}. */
  private static String sumOutputDecline(String sql, DecimalType t1, DecimalType t2) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", t1), VarkaSqlResolve.column("b", t2));
    NamedExpression entry =
        VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, seq(columns)), "c");
    var declines = VarkaExpressionCompiler.declines(
        CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns), AUTO_CAP,
        VarkaAdmission.NO_HOST_REFUSAL);
    return declines.isEmpty() ? null : declines.get(declines.firstKey()).reason();
  }

  /** Why {@code condition} does not compile as a predicate under {@code AUTO_CAP}. */
  private static String sumConditionDecline(String sql, DecimalType t1, DecimalType t2,
      DecimalType result) {
    // As part 363b2's test 8: compare with the first operand only where the comparison's common
    // type is the sum's own and `a` needs at most a rescale; otherwise with a column `c` of the
    // sum's type, so that no operand is cast to another scale.
    boolean byFirst = t1.scale() <= result.scale()
        && (t1.precision() <= 18 || result.scale() - t1.scale() <= 18)
        && comparisonType(result, t1).equals(result);
    List<Attribute> columns = byFirst
        ? List.of(VarkaSqlResolve.column("a", t1), VarkaSqlResolve.column("b", t2))
        : List.of(VarkaSqlResolve.column("a", t1), VarkaSqlResolve.column("b", t2),
            VarkaSqlResolve.column("c", result));
    Expression e = VarkaSqlResolve.parse(sql + (byFirst ? " < a" : " < c"), seq(columns));
    for (VarkaConjunctSpec spec : VarkaExpressionCompiler.explainPredicate(e, seq(columns),
        AUTO_CAP, VarkaAdmission.NO_HOST_REFUSAL)) {
      if (spec.decline().isPresent()) {
        return spec.decline().get().reason();
      }
    }
    return null;
  }

  /** The comparison's common type for a value of {@code result} and a column of {@code t}. */
  private static DecimalType comparisonType(DecimalType result, DecimalType t) {
    int scale = Math.max(result.scale(), t.scale());
    int range = Math.max(result.precision() - result.scale(), t.precision() - t.scale());
    int precision = scale + range;
    if (precision <= 38) {
      return new DecimalType(precision, scale);
    }
    return new DecimalType(38, Math.max(0, scale - (precision - 38)));
  }

  /**
   * Whether {@code reason} is the auto cap's. {@code AUTO_CAP} pins the method byte budget to
   * its default and sharing on, so under it the compiler's fused-budget reason is the chain
   * cap's; the emitter's own words are read where it throws (part 363a3's test 7).
   */
  private static boolean atTheCap(String reason) {
    return reason.contains("exceeds the emitter's fused budget")
        || reason.contains("chain deeper than MAX_CHAIN_DEPTH=");
  }

  /** Whether {@code reason} is the emitter's method byte budget, a size bound on one shape. */
  private static boolean overASizeBound(String reason) {
    return reason.contains("over the method budget");
  }

  /**
   * The sums' class sweep (`VARKA-363.md` 363c3 test (6)): every class of two decimal types'
   * sum, the first pair in the order {@code p1, s1, p2, s2}, compiled as {@code a + b},
   * {@code a - b} and {@code b - a}, each stored and under {@code < a}, at the session's auto
   * cap ({@link #AUTO_CAP}), once under the default setting and once with
   * {@code allowPrecisionLoss=false}, each setting's SQL analysed under its own rule. The two
   * classes a false setting keys over a pair rescaled by 19 digits or more decline by name
   * (row 360's cap, D2); a shape the emitter's method byte budget declines answers from the row
   * engine, as part 363b2's test 8 allows; every other decline must be the auto cap's, and the
   * line names the classes at it.
   */
  @Test
  @DisplayName("every sum class compiles in its six shapes, or declines only at the auto cap, "
      + "in both settings")
  void sumClassSweep() {
    for (boolean allow : new boolean[] {true, false}) {
      var first = new LinkedHashMap<SumClass, DecimalType[]>();
      withPrecisionLoss(allow, () -> {
        for (int p1 = 1; p1 <= 38; p1++) {
          for (int s1 = 0; s1 <= p1; s1++) {
            var t1 = new DecimalType(p1, s1);
            for (int p2 = 1; p2 <= 38; p2++) {
              for (int s2 = 0; s2 <= p2; s2++) {
                var t2 = new DecimalType(p2, s2);
                var result = sumType(t1, t2, allow);
                SumClass c = sumClass(t1, t2, result);
                if (c != null) {
                  first.putIfAbsent(c, new DecimalType[] {t1, t2});
                }
              }
            }
          }
        }
      });
      assertEquals(allow ? 159 : 43, first.size(),
          () -> "the sum classes under allowPrecisionLoss=" + allow);
      long named = first.keySet().stream()
          .filter(c -> c.form().equals("K") && "PW".equals(c.rescale())).count();
      assertEquals(allow ? 0 : 2, named,
          () -> "the classes declined by name under allowPrecisionLoss=" + allow);
      withPrecisionLoss(allow, () -> {
        int atCap = 0;
        int overSize = 0;
        var failed = new ArrayList<String>();
        for (var e : first.entrySet()) {
          SumClass c = e.getKey();
          DecimalType t1 = e.getValue()[0];
          DecimalType t2 = e.getValue()[1];
          DecimalType result = sumType(t1, t2, allow);
          boolean classAtCap = false;
          boolean classOverSize = false;
          for (String sql : List.of("a + b", "a - b", "b - a")) {
            for (boolean condition : new boolean[] {false, true}) {
              String reason = condition
                  ? sumConditionDecline(sql, t1, t2, result)
                  : sumOutputDecline(sql, t1, t2);
              if (reason == null) {
                continue;
              }
              if (atTheCap(reason)) {
                classAtCap = true;
              } else if (overASizeBound(reason)) {
                // The emitter's method byte budget, as part 363b2's test 8 allows: the pair
                // answers from the row engine, and it is no class of the cap's.
                classOverSize = true;
              } else if (!allow && c.form().equals("K") && "PW".equals(c.rescale())
                  && (reason.equals(CAPPED_RESCALE_PAST_18)
                      || reason.equals(CAPPED_RESCALE_PAST_18_DIFF))) {
                // The two classes declined by name under allowPrecisionLoss=false (D2): a pair
                // rescaled by 19 digits or more, which no pairTimesWord covers.
              } else {
                failed.add(c + " over " + t1.simpleString() + ", " + t2.simpleString() + " as "
                    + (condition ? sql + " under a comparison" : sql) + " by " + reason);
              }
            }
          }
          if (classAtCap) {
            atCap++;
          }
          if (classOverSize) {
            overSize++;
          }
        }
        assertTrue(failed.isEmpty(), () -> "these sum classes have a decline the sweep does not "
            + "accept, a reason other than the cap's: " + String.join("; ", failed));
        assertEquals(0, atCap, () -> "classes at the cap under allowPrecisionLoss=" + allow);
        // The count is the defaults': ten digit-form pairs past the 8000-byte method budget.
        // Under maskFromWord=true the masked loops are larger (the difference's is 8060 bytes,
        // see digitCheck) and more classes pass the budget, 19 in the option matrix of #2132,
        // so there the count is held only from below; every other check above still holds.
        int defaultsOverSize = allow ? 10 : 0;
        if (VarkaMatrixRuns.BASE.maskFromWord()) {
          int counted = overSize;
          assertTrue(counted >= defaultsOverSize, () -> "classes over a size bound under "
              + "allowPrecisionLoss=" + allow + " and maskFromWord: " + counted);
        } else {
          assertEquals(defaultsOverSize, overSize,
              () -> "classes over a size bound under allowPrecisionLoss=" + allow);
        }
        System.out.println("sum class sweep: " + first.size() + " classes, " + atCap
            + " at the cap" + (overSize == 0 ? "" : ", " + overSize + " over a size bound"));
      });
    }
  }

  /** Spark's own eval context for a decimal sum under {@code allow}. */
  private static NumericEvalContext sumContext(boolean allow) {
    return NumericEvalContext$.MODULE$.apply(EvalMode$.MODULE$.LEGACY(), allow);
  }

  /** The result type Spark's own rule gives {@code t1 + t2} under {@code allow}. */
  private static DecimalType sumType(DecimalType t1, DecimalType t2, boolean allow) {
    return (DecimalType) new Add(new BoundReference(0, t1, true),
        new BoundReference(1, t2, true), sumContext(allow)).dataType();
  }

  /** Whether every shape of a digit-form type pair fuses as an output under {@code DEEP}. */
  private static boolean digitFuses(SplitType t) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", t.coarse()), VarkaSqlResolve.column("b", t.fine()));
    for (String sql : List.of("a + b", "a - b", "b - a", "try_add(a, b)", "try_subtract(a, b)",
        "try_subtract(b, a)")) {
      NamedExpression entry =
          VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, seq(columns)), "c");
      if (VarkaExpressionCompiler.compile(
          CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns), DEEP).isEmpty()) {
        return false;
      }
    }
    return true;
  }

  /** The configuration's options with the byte budget raised to the class-file cap. */
  private static VarkaEmitOptions classFileCap() {
    return DEEP.toBuilder().methodByteBudget(65535).build();
  }

  /** Whether the digit-form output {@code sql} over {@code t} fuses under {@code options}. */
  private static boolean digitFuses(SplitType t, String sql, VarkaEmitOptions options) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", t.coarse()), VarkaSqlResolve.column("b", t.fine()));
    NamedExpression entry =
        VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, seq(columns)), "c");
    return VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns), options)
        .isPresent();
  }

  /**
   * {@link #checkStored} over a digit-form pair's form, the pair named if it does not fuse. A
   * form the configuration's C1 budget declines - under maskFromWord=true the difference's
   * masked loop is 8060 bytes, over the budget of 8000 - is first asserted to be that decline,
   * then checked under a budget up to the class-file cap, so every form's values are held at
   * every configuration (VARKA-363.md 11.4.7).
   */
  private static void digitCheck(SplitType t, String sql, List<Row> rows) {
    try {
      boolean fused = digitFuses(t, sql, DEEP);
      if (!fused) {
        List<Attribute> columns = List.of(VarkaSqlResolve.column("a", t.coarse()),
            VarkaSqlResolve.column("b", t.fine()));
        var entry = VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, seq(columns)), "c");
        var declines = VarkaExpressionCompiler.declines(
            CollectionConverters.asScala(List.of(entry)).toSeq(), seq(columns), DEEP);
        assertEquals(1, declines.size(), declines.toString());
        String reason = declines.get(declines.firstKey()).reason();
        assertTrue(reason.contains("method budget"),
            () -> t + ", " + sql + " declines under this configuration: " + reason);
      }
      checkStored(sql, t.coarse(), t.fine(), rows, fused ? DEEP : classFileCap());
    } catch (AssertionError e) {
      fail(t + ": " + sql + ": " + e.getMessage(), e);
    }
  }

  /** {@link #decline(String, DataType, DecimalType)} under {@code options}. */
  static String decline(String sql, DataType ta, DecimalType tb, VarkaEmitOptions options) {
    List<Attribute> columns =
        List.of(VarkaSqlResolve.column("a", ta), VarkaSqlResolve.column("b", tb));
    return decline(VarkaSqlResolve.parse(sql, seq(columns)), columns, options);
  }

  /** The decline reason of the one conjunct {@code e} over {@code columns}, or "fused". */
  private static String decline(Expression e, List<Attribute> columns) {
    return decline(e, columns, VarkaMatrixRuns.BASE);
  }

  private static String decline(Expression e, List<Attribute> columns,
      VarkaEmitOptions options) {
    List<VarkaConjunctSpec> specs = VarkaExpressionCompiler.explainPredicate(e, seq(columns),
        options, VarkaAdmission.NO_HOST_REFUSAL);
    assertEquals(1, specs.size(), () -> e.toString());
    return specs.get(0).decline().map(d -> d.reason()).orElse("fused");
  }
}
