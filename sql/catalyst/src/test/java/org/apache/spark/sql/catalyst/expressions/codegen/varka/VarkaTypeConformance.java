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
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.stream.DoubleStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaPredicate;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDerivedInput;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.Batch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.CallHook;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.SparkAnswers;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes.IntegralRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.internal.SQLConf$;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.IntegralType;
import org.apache.spark.unsafe.types.TimestampNanosVal;

/**
 * The conformance contract a type is held to (VARKA-484, `VARKA-475.md` 3.1): seven checks -
 * load, round trip, null handling, SQL ordering, choice, the type's row of the cast matrix (one
 * test per target type) and overflow in LEGACY, ANSI and TRY - each over fixtures generated from
 * the type's values rather than written per suite. A suite per type supplies the type and
 * carries {@code @VarkaSuite}; the checks are inherited.
 *
 * <p>Each check compiles Catalyst expressions over two columns of the type, {@code x} and
 * {@code y}, through {@link VarkaExpressionCompiler}, and runs the emitted class over every pair
 * of the type's values under every null pattern of a pair, at lengths that reach a partial lane
 * group and the epilogue, and over a batch with no null for the dense body. Every row is compared
 * with {@link VarkaReference} and with {@link VarkaSparkOracle}, Spark's own {@code eval} of the
 * same expression, in both bodies and at both output validity fills.
 *
 * <p>Whether a form must fuse is the registers' word, not this class's: a form whose census entry
 * (or, for a cast, its form pair in {@code casts_fused.tsv}, which the compiler writes) marks the
 * type fused today must compile and agree; one it does not mark must decline, and is owed to the
 * rows the register names. The one exception is the casts between {@code BIGINT} and
 * {@code FLOAT} or {@code DOUBLE}, both ways, which the compiler admits by the options'
 * {@code useAVX} level and which this class owes at the unknown level, whatever the register,
 * written at {@code VarkaMatrixRuns.CREDIT}, says ({@link CastPair#fusedIn}). A check whose
 * forms all hold passes; one with an owed form is cancelled naming the owners, after its fused
 * forms have run. A type the census marks fused in part for an operator (one band of it, as a
 * decimal at one scale) may do either: the form is held to the answers where it fuses and owed
 * where it declines. A form that fuses where the
 * register says it does not, or declines where it says it does, fails: the register has drifted
 * from the compiler.
 *
 * <p>Every condition form also runs as a value: the same expression as a projection output, which
 * the compiler writes as a {@code BOOLEAN} column (VARKA-27), held row by row to the same answers
 * with true, false and null told apart.
 *
 * <p>A type is read at the lane the type registry names for it, and a check runs at the lane its
 * kernel is driven at: the int lane's batches for a narrow, int-lane or condition type, the long
 * lane's 64-bit batches for a long-lane one, with both literal tables where a kernel converts
 * between the two (a cast to {@code DATE}).
 *
 * <p>Every check also holds its fixture to what a hand-written one missed in the narrow lanes'
 * reviews (`VARKA-329.md` 9.8): each condition root is true on some row and false on another,
 * each value root is valid on some row and, where it can be null, null on another, so that a
 * kernel answering a constant could not pass it.
 */
public abstract class VarkaTypeConformance {

  // -------------------------------------------------------------------------------------------
  // The type under test
  // -------------------------------------------------------------------------------------------

  /**
   * What the checks read of a type: its census name, its Spark type and SQL spelling, how a value
   * is spelled as a literal, its values, from which every fixture is generated, two of them the
   * forms name as literals ({@code picks}), and the null-intolerant form over two of its columns
   * the null handling check runs ({@code pair}). Every value is the type's internal one, as a
   * column of it stores it: days for a date, nanoseconds of the day for a time, months for a
   * year-month interval, microseconds for a day-time interval. A decimal's values are indices
   * into its suite's {@link #decimalSlots} instead, since a 128-bit value fits no long, and a
   * nanosecond timestamp's into its {@link #nanosSlots}, since its value is two words.
   *
   * <p>{@code pair} is null for {@code BOOLEAN} alone, whose null handling is its connectives.
   */
  protected record ConformanceType(String census, DataType spark, String sql,
      LongFunction<String> literal, long[] values, long[] picks, PairForm pair) {
    public ConformanceType {
      if (picks.length != 2) {
        throw new IllegalArgumentException("two picks, not " + picks.length);
      }
      for (long p : picks) {
        if (Arrays.stream(values).noneMatch(v -> v == p)) {
          throw new IllegalArgumentException("pick " + p + " is not among the values, so a "
              + "comparison with it would be true on no row");
        }
      }
      if (pair == null && !spark.equals(DataTypes.BooleanType)) {
        throw new IllegalArgumentException(sql + " needs a pair form for its null handling");
      }
    }

    boolean isBoolean() {
      return spark.equals(DataTypes.BooleanType);
    }

    /** Whether the type is FLOAT or DOUBLE, whose arithmetic has no overflow to raise on. */
    boolean isFloating() {
      return spark.equals(DataTypes.FloatType) || spark.equals(DataTypes.DoubleType);
    }

    /**
     * The lane a column of the type is read at, the registry's; a {@code BOOLEAN}, read as a
     * condition and on no lane, is counted with the int lane, as its bitmaps' words are.
     */
    LaneType lane() {
      return VarkaTypes.lane(spark).orElse(LaneType.INT);
    }
  }

  /**
   * A form over the two columns that is null where either is and has a value elsewhere, the
   * census entry that says whether it fuses, and the values its fixture draws, or null for the
   * type's own. A pair that raises on overflow in every mode (interval arithmetic) takes values
   * whose every pair stays in range ({@link #halfRange}): over the type's extremes Spark raises
   * on a row of nearly every batch, the kernel declines each such batch, and the null patterns
   * would be compared on almost no row.
   */
  protected record PairForm(String sql, String register, long[] values) {
    public PairForm(String sql, String register) {
      this(sql, register, null);
    }
  }

  /** The type this suite holds to the contract. */
  protected abstract ConformanceType type();

  /**
   * The values the type's cast to the census type {@code to} is checked over, or {@code null} for
   * the type's own. A cast whose kernel guards its operand declines a batch holding a value past
   * the guard, so the check that it answers runs over values inside it (VARKA-332).
   */
  protected long[] castValues(String to) {
    return null;
  }

  /**
   * For a floating suite, a cast to BIGINT's values inside the bounded {@code D2L} or {@code F2L}
   * window, {@code |x| <= 2^51}: a batch past it is declined (VARKA-343, 343b2b). A cast to a
   * {@code TIMESTAMP} converts the seconds times a million, so its values are a millionth of
   * that. {@code null} where the cast has no window.
   */
  protected static long[] windowCastValues(String to, boolean single) {
    if (!to.equals("bigint") && !to.equals("ltz")
        || !VarkaMatrixRuns.boundedForms(VarkaMatrixRuns.BASE)) {
      return null;
    }
    // 2.25e9 seconds: a millionth of 2^51, rounded down so that the product stays inside.
    double window = to.equals("ltz") ? 2.25e9 : VarkaConversionLowering.MAGIC_WINDOW;
    double w = single ? (float) window : window;
    double down = single ? Math.nextDown((float) w) : Math.nextDown(w);
    double tiny = single ? Float.MIN_VALUE : Double.MIN_VALUE;
    return DoubleStream.of(0.0, -0.0, 1.0, -1.0, 0.5, -0.5, 1.5, -1.5, 2.5, 1e5 + 0.5, w, -w,
        down, -down, tiny).mapToLong(v -> single ? Float.floatToRawIntBits((float) v)
            : Double.doubleToRawLongBits(v)).toArray();
  }

  /**
   * For a decimal, stored in Arrow's sixteen-byte slots, the unscaled values its fixture's
   * values index: each value of {@link #type} is then an index into this table, a column's slot
   * holds the indexed value's two words, and Spark is handed the {@code Decimal} it names
   * (VARKA-359). Null, the default, for a type whose values are its lane values.
   */
  protected BigInteger[] decimalSlots() {
    return null;
  }

  /**
   * For a nanosecond timestamp, the values its fixture's values index, as {@link #decimalSlots}
   * are a decimal's. A kernel reads such a column as its two words, each an input of its own, and
   * Spark is handed the value they make. Null, the default, for every other type.
   */
  protected TimestampNanosVal[] nanosSlots() {
    return null;
  }

  /**
   * The values of a nanosecond timestamp over {@code micros}: each with the second words 0, 1 and
   * 999, so that values which differ in the second word alone stand side by side.
   */
  protected static TimestampNanosVal[] nanosValues(long[] micros) {
    return Arrays.stream(micros).boxed().flatMap(m -> Stream.of(0, 1, 999)
        .map(n -> TimestampNanosVal.fromParts(m, n.shortValue())))
        .toArray(TimestampNanosVal[]::new);
  }

  /**
   * A nanosecond timestamp {@code spark} over {@code slots}, which its suite's {@link #nanosSlots}
   * returns too: the fixture's values are their indices. The pair form is {@code x < y}, as a
   * decimal's is: Spark has no difference of two nanosecond timestamps.
   */
  protected static ConformanceType nanos(String census, DataType spark,
      Function<TimestampNanosVal, String> literal, TimestampNanosVal[] slots,
      TimestampNanosVal... picks) {
    List<TimestampNanosVal> values = List.of(slots);
    return new ConformanceType(census, spark, spark.sql(), i -> literal.apply(slots[(int) i]),
        LongStream.range(0, slots.length).toArray(),
        Arrays.stream(picks).mapToLong(values::indexOf).toArray(), new PairForm("x < y", "<"));
  }

  /**
   * The SQL of the cast's target of census type {@code to}, the registry's by default. A suite
   * whose type casts to itself by a change of form names another form there; the cast of a type
   * to itself is not checked in a suite that does not.
   */
  protected String castTarget(String to) {
    return CAST_TARGETS.get(to);
  }

  /**
   * The operators the census marks fused in part for this type ({@code fused_in_part}) whose
   * forms this suite's fixture may see declined: there they are owed. Any other fused-in-part
   * form must fuse here, so that a regression to a decline fails rather than cancels. None by
   * default. Each entry is held to the census and to this suite ({@link #checkDeclinesInPart}):
   * it must name an operator the census marks fused in part for the type, and a check that runs
   * its forms must see one of them decline, so that an entry whose forms start fusing is
   * dropped rather than left to excuse a later regression.
   */
  protected Set<String> declinesInPart() {
    return Set.of();
  }

  /**
   * A form of the type's own arithmetic that the census's arithmetic operators do not name: its
   * SQL over {@code x} and {@code y}, and the census entry that says whether it fuses.
   */
  protected record OverflowForm(String sql, String register) {}

  /**
   * The type's arithmetic beyond {@code +}, {@code -}, {@code *}, {@code negative}, {@code abs}
   * and the {@code try_} forms, whose census rows list the numeric and interval types: a
   * {@code TIMESTAMP_NTZ} subtracts to a day-time interval and adds one, which the census keeps
   * as forms of their own. The overflow check runs each in LEGACY and ANSI over the type's values.
   * None by default.
   */
  protected List<OverflowForm> overflowForms() {
    return List.of();
  }

  /**
   * The integral type {@code spark}, its literals spelled with {@code suffix}: the values of its
   * fuzz descriptor ({@link VarkaFuzzTypes}, the {@link #integralValues} of its range), 1 and -1
   * as the picks, and {@code x + y} as the pair. The descriptor is the one of the registry's id
   * for {@code spark} ({@link VarkaTypes#idOf}), so the suite and the fuzzer cannot name two
   * different types.
   */
  protected static ConformanceType integral(String census, DataType spark, String sql,
      String suffix) {
    return new ConformanceType(census, spark, sql, v -> v + suffix,
        VarkaFuzzTypes.values(registryId(spark)).edges().clone(), new long[] {1, -1},
        new PairForm("x + y", "+"));
  }

  /** The registry's id of a Spark type a conformance suite holds; a type it has none of fails. */
  protected static VarkaTypeId registryId(DataType spark) {
    VarkaTypeId id = VarkaTypes.idOf(spark);
    if (id == null) {
      throw new IllegalArgumentException("not a type of the registry: " + spark);
    }
    return id;
  }

  /** The integral values a fixture draws: the extremes, their neighbours, zero and one each way. */
  protected static long[] integralValues(long min, long max) {
    return new long[] {min, min + 1, -1, 0, 1, max - 1, max};
  }

  /**
   * {@link #integralValues} between half of {@code min} and half of {@code max}: the sum or the
   * difference of any two of them is between {@code min} and {@code max}, so a pair form over
   * them never overflows.
   */
  protected static long[] halfRange(long min, long max) {
    return integralValues(min / 2, max / 2);
  }

  /**
   * A decimal {@code type} over the unscaled {@code slots}, which its suite's
   * {@link #decimalSlots} returns too: the fixture's values are their indices. An index is spelled
   * as its value's exact literal at the scale, which type coercion widens to the column's type at
   * the same scale, so a comparison reads it as a constant of the column's representation. The
   * pair form is {@code x < y}: null-intolerant, and fused over two columns of either
   * representation, where {@code x + y} of one scale cut by one digit is a value since part
   * 363a3, a cut of two scales is the split form's and the digit form's where the coarser
   * operand's rescale stays within 38 digits (parts 363c1 and 363c2) and declines for the
   * guarded group (row 363c3's), and a cut with a live check over operands past 38 digits is a
   * 256-bit cut pair store since part 363b2, left unverified here (its two words are not the
   * slot lane's).
   */
  protected static ConformanceType decimal(DecimalType type, BigInteger[] slots, long[] picks) {
    return new ConformanceType("dec", type, type.sql(),
        i -> new BigDecimal(slots[(int) i], type.scale()).toPlainString() + "BD",
        LongStream.range(0, slots.length).toArray(), picks, new PairForm("x < y", "<"));
  }

  // -------------------------------------------------------------------------------------------
  // The checks
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("load: a column of the type is read as its values, null rows included")
  void load() {
    ConformanceType t = type();
    if (t.isBoolean()) {
      run(List.of(condition("x", null), condition("NOT x", "not")));
    } else {
      run(List.of(condition("x < y", "<"), condition("x = " + pick(0), "="),
          condition("x IS NOT NULL", "isnotnull"),
          condition("x IN (" + pick(0) + ", " + pick(1) + ")", "in")));
    }
  }

  @Test
  @DisplayName("round trip: a value of the type stored by a kernel is the value read")
  void roundTrip() {
    ConformanceType t = type();
    if (t.isBoolean()) {
      // A bare column alone fuses nothing (it is forwarded), so the value a kernel stores is a
      // choice that keeps every row of the column as it is but its nulls.
      run(List.of(value("if(x IS NULL, true, x)", "if"), value("coalesce(x, false)",
          "coalesce")));
    } else {
      run(List.of(value("if(x IS NULL, " + pick(0) + ", x)", "if"),
          value("coalesce(x, " + pick(1) + ")", "coalesce")));
    }
  }

  @Test
  @DisplayName("null handling: every null pattern of a pair, null-intolerant and null-safe")
  void nullHandling() {
    ConformanceType t = type();
    if (t.isBoolean()) {
      run(List.of(condition("x AND y", "and"), condition("x OR y", "or"),
          condition("x <=> y", "<=>"), condition("x IS NULL", "isnull")));
    } else {
      PairForm pair = t.pair();
      run(List.of(value(pair.sql(), pair.register()).legacy().over(pair.values()),
          condition("x = y", "="),
          condition("x <=> y", "<=>"), condition("x IS NULL", "isnull")));
    }
  }

  @Test
  @DisplayName("SQL ordering: every comparison over every pair of the type's values")
  void ordering() {
    var forms = new ArrayList<Form>();
    for (String op : List.of("<", "<=", ">", ">=", "=", "<=>")) {
      forms.add(condition("x " + op + " y", op));
    }
    if (!type().isBoolean()) {
      forms.add(value("greatest(x, y)", "greatest"));
      forms.add(value("least(x, y)", "least"));
    }
    run(forms);
  }

  @Test
  @DisplayName("choice: CASE WHEN, IF, coalesce and the typed null over the type, unknown taking "
      + "ELSE")
  void choice() {
    // `nullif` and a CASE without an ELSE hold the type's null as a value, in the then and the
    // else position: the lane's broadcast zero with its validity clear (VARKA-578), held here to
    // Spark over every type's special values, the narrow and floating lanes' included.
    if (type().isBoolean()) {
      run(List.of(condition("IF(x, y, NOT y)", "if"), condition("CASE WHEN x THEN y END", "when"),
          condition("coalesce(x, y)", "coalesce"), condition("nullif(x, y)", "nullif")));
    } else {
      run(List.of(value("CASE WHEN x > y THEN x ELSE y END", "when"),
          value("if(x < y, x, y)", "if"), value("coalesce(x, y)", "coalesce"),
          value("nullif(x, y)", "nullif"), value("CASE WHEN x < y THEN x END", "when")));
    }
  }

  // The type's row of the cast matrix is one test per census type as a target, so that a cast
  // the registers owe cancels its own test and a cast that ran reports its own verdict. Every
  // test checks that the targets here are the registry's census types, so a type the registry
  // gains fails every suite until it has its test below.

  @Test
  @DisplayName("the cast to BIGINT, in LEGACY, ANSI and TRY")
  void castToBigint() {
    castTo("bigint");
  }

  @Test
  @DisplayName("the cast to BOOLEAN, in LEGACY, ANSI and TRY")
  void castToBoolean() {
    castTo("bool");
  }

  @Test
  @DisplayName("the cast to TINYINT, in LEGACY, ANSI and TRY")
  void castToTinyint() {
    castTo("byte");
  }

  @Test
  @DisplayName("the cast to DATE, in LEGACY, ANSI and TRY")
  void castToDate() {
    castTo("date");
  }

  @Test
  @DisplayName("the cast to DECIMAL, in LEGACY, ANSI and TRY")
  void castToDecimal() {
    castTo("dec");
  }

  @Test
  @DisplayName("the cast to DOUBLE, in LEGACY, ANSI and TRY")
  void castToDouble() {
    castTo("double");
  }

  @Test
  @DisplayName("the cast to INTERVAL DAY, in LEGACY, ANSI and TRY")
  void castToDayTimeInterval() {
    castTo("dt");
  }

  @Test
  @DisplayName("the cast to FLOAT, in LEGACY, ANSI and TRY")
  void castToFloat() {
    castTo("float");
  }

  @Test
  @DisplayName("the cast to INT, in LEGACY, ANSI and TRY")
  void castToInt() {
    castTo("int");
  }

  @Test
  @DisplayName("the cast to TIMESTAMP, in LEGACY, ANSI and TRY")
  void castToTimestamp() {
    castTo("ltz");
  }

  @Test
  @DisplayName("the cast to TIMESTAMP_NTZ, in LEGACY, ANSI and TRY")
  void castToTimestampNtz() {
    castTo("ntz");
  }

  @Test
  @DisplayName("the cast to TIMESTAMP_NTZ(9), in LEGACY, ANSI and TRY")
  void castToTimestampNtzNanos() {
    castTo("ntz_ns");
  }

  @Test
  @DisplayName("the cast to TIMESTAMP_LTZ(9), in LEGACY, ANSI and TRY")
  void castToTimestampLtzNanos() {
    castTo("ltz_ns");
  }

  @Test
  @DisplayName("the cast to SMALLINT, in LEGACY, ANSI and TRY")
  void castToSmallint() {
    castTo("short");
  }

  @Test
  @DisplayName("the cast to TIME, in LEGACY, ANSI and TRY")
  void castToTime() {
    castTo("time");
  }

  @Test
  @DisplayName("the cast to INTERVAL MONTH, in LEGACY, ANSI and TRY")
  void castToYearMonthInterval() {
    castTo("ym");
  }

  /** The census types the cast tests above are named for, one test each. */
  private static final List<String> CAST_TESTS = List.of(
      "bigint", "bool", "byte", "date", "dec", "double", "dt", "float", "int", "ltz", "ltz_ns",
      "ntz", "ntz_ns", "short", "time", "ym");

  /**
   * The forms of the type's casts to the census type {@code to}, in every mode Spark's analyzer
   * accepts: each fused form is held to the answers, and the test is cancelled when an owed one
   * is left or when the type has no cast to {@code to} (its identity cast, which the analyzer
   * removes, or a pair {@code casts.tsv} lacks).
   */
  private void castTo(String to) {
    assertEquals(CAST_TARGETS.keySet(), Set.copyOf(CAST_TESTS), "the cast tests are one per "
        + "census type: add a test for each census type the registry names");
    List<CastPair> row = Registers.casts(type().census());
    assertTrue(!row.isEmpty(), "casts.tsv has no row from " + type().census());
    String target = castTarget(to);
    assumeTrue(!to.equals(type().census()) || !target.equals(CAST_TARGETS.get(to)),
        "the identity cast of " + type().census() + ", which the analyzer removes");
    assumeTrue(row.stream().anyMatch(p -> p.to().equals(to)),
        "casts.tsv has no cast from " + type().census() + " to " + to);
    boolean toBoolean = to.equals("bool");
    var forms = new ArrayList<Form>();
    for (Mode mode : Mode.values()) {
      // A cast Spark's analyzer rejects in a mode (DATE to a number under ANSI) has no form
      // there to fuse or decline.
      if (Registers.illegal(type().spark(), DataType.fromDDL(target), mode)) {
        continue;
      }
      String sql = (mode == Mode.TRY ? "try_cast" : "CAST") + "(x AS " + target + ")";
      Form f = new Form(sql, toBoolean ? Kind.CONDITION : Kind.VALUE, "cast:" + to, mode,
          false).over(castValues(to));
      // An ANSI narrowing raises on the type's values, and so does an interval cast under
      // LEGACY too; TRY never raises. An owed form is only held to decline, so it has no values
      // to compare and Spark is not evaluated for it.
      Optional<Form> twin = mode == Mode.TRY || owedTo(f, DataType.fromDDL(target)).isPresent()
          ? Optional.empty() : inRange(f, DataType.fromDDL(target));
      forms.add(twin.isPresent() ? f.raising() : f);
      twin.ifPresent(forms::add);
    }
    assumeTrue(!forms.isEmpty(), "Spark's analyzer rejects the cast from " + type().census()
        + " to " + to + " in every mode");
    run(forms);
  }

  /**
   * The cast {@code f} over the values Spark answers it on: those of its fixture, and for an
   * integral source and target the ends of the target's range and their neighbours inside it
   * ({@link #integralValues}), kept where Spark's cast does not raise. Over the whole fixture an
   * ANSI narrowing, or an interval cast in either mode, raises on a row of every batch but a lone
   * null one, so the kernel declines them all and no answer is compared; over these values it
   * declines none, and every row is held to Spark's (VARKA-332 3.6). Empty when Spark raises on
   * no value of the fixture, whose form is then compared already.
   */
  private Optional<Form> inRange(Form f, DataType target) {
    var candidates = new LinkedHashSet<Long>();
    for (long v : f.values() != null ? f.values() : type().values()) {
      candidates.add(v);
    }
    if (type().spark() instanceof IntegralType && target instanceof IntegralType) {
      IntegralRange source = VarkaTypes.integralRange(type().lane());
      IntegralRange to = VarkaTypes.integralRange(VarkaTypes.lane(target).orElseThrow());
      for (long v : integralValues(Math.max(to.min(), source.min()),
          Math.min(to.max(), source.max()))) {
        candidates.add(v);
      }
    }
    var oracle = new VarkaSparkOracle(CollectionConverters.asScala(List.of(resolve(f))).toSeq(),
        CollectionConverters.asScala(List.of(columns().get(0))).toSeq());
    var answered = new ArrayList<Long>();
    for (long v : candidates) {
      if (!(spark(oracle, List.of(Input.whole(0)), 0, new long[] {v}, new boolean[] {false})
          instanceof VarkaSparkOracle.Raised)) {
        answered.add(v);
      }
    }
    if (answered.size() == candidates.size()) {
      return Optional.empty();
    }
    assertTrue(!answered.isEmpty(), f + ": Spark raises on every value of the fixture, so no "
        + "answer of it can be compared: give the suite's castValues an in-range set");
    return Optional.of(f.inRange(answered.stream().mapToLong(Long::longValue).toArray()));
  }

  /**
   * The type's own arithmetic at its extremes, each operator the census admits for the type and
   * each of the type's {@link #overflowForms}. An interval's arithmetic raises on overflow in every
   * mode, which Spark's answer shows and the kernel is held to, and so does a
   * {@code TIMESTAMP_NTZ}'s. A type the census admits for none of them and that names no form of
   * its own ({@code BOOLEAN}, {@code DATE}, {@code TIME}) has no overflow to check, and that is
   * stated rather than skipped: a census row that admits one gives the check its first form here.
   * A floating type's arithmetic reaches an infinity at its extremes, which Spark answers in every
   * mode (`VARKA-342.md` 3.8), so its forms are held to Spark over the extremes with nothing
   * raised or nulled, and the kernel declines no batch.
   */
  @Test
  @DisplayName("overflow: LEGACY wraps, ANSI declines what Spark raises on, TRY nulls it")
  void overflow() {
    var forms = new ArrayList<Form>();
    for (Mode mode : List.of(Mode.LEGACY, Mode.ANSI)) {
      for (String op : List.of("+", "-", "*")) {
        forms.add(overflowing(value("x " + op + " y", op).in(mode)));
      }
      forms.add(overflowing(value("-x", "negative").in(mode)));
      forms.add(overflowing(value("abs(x)", "abs").in(mode)));
    }
    for (String fn : List.of("try_add", "try_subtract", "try_multiply")) {
      forms.add(overflowing(value(fn + "(x, y)", fn).in(Mode.TRY)));
    }
    for (OverflowForm f : overflowForms()) {
      for (Mode mode : List.of(Mode.LEGACY, Mode.ANSI)) {
        forms.add(overflowing(value(f.sql(), f.register()).in(mode)));
      }
    }
    forms.removeIf(f -> !Registers.census(f.register()).types().contains(type().census()));
    if (forms.isEmpty()) {
      return;
    }
    run(forms);
  }

  /**
   * Whether the type's values can reach the overflow of the register's operator as a value
   * output. True by default; a type whose result type always holds the operator's result (a
   * 64-bit decimal's sum, difference, negation and {@code abs} of values within 17 digits)
   * returns false, so that the form is held to Spark's answers without the fixture having to
   * reach an overflow that cannot happen.
   */
  protected boolean overflowReachable(String register) {
    return true;
  }

  private Form overflowing(Form f) {
    return overflowReachable(f.register()) ? f.reachingOverflow() : f;
  }

  // -------------------------------------------------------------------------------------------
  // Forms and their verdicts
  // -------------------------------------------------------------------------------------------

  /** A form is a condition (a filter's predicate) or a value (a projection's output). */
  private enum Kind { CONDITION, VALUE }

  /** The session's evaluation mode a form is resolved under; TRY is spelled in the form. */
  private enum Mode { LEGACY, ANSI, TRY }

  /**
   * One expression a check runs: its SQL over {@code x} and {@code y}, its kind, the register
   * entry that says whether it fuses ({@code null} for a bare column, which every type reads),
   * the mode, whether it is meant to reach the type's overflow, and the values its fixture draws
   * ({@code null} for the type's own).
   */
  private record Form(String sql, Kind kind, String register, Mode mode, boolean overflowing,
      boolean raises, boolean inRange, long[] values) {
    Form(String sql, Kind kind, String register, Mode mode, boolean overflowing) {
      this(sql, kind, register, mode, overflowing, false, false, null);
    }

    Form legacy() {
      return in(Mode.LEGACY);
    }

    Form in(Mode m) {
      return new Form(sql, kind, register, m, overflowing, raises, inRange, values);
    }

    Form reachingOverflow() {
      return new Form(sql, kind, register, mode, true, raises, inRange, values);
    }

    /** This form over {@code v} rather than the type's values; {@code null} keeps them. */
    Form over(long[] v) {
      return new Form(sql, kind, register, mode, overflowing, raises, inRange, v);
    }

    /** This cast over {@code v}, values on none of which Spark raises: its answers compared. */
    Form inRange(long[] v) {
      return new Form(sql, kind, register, mode, overflowing, false, true, v);
    }

    /** This cast, which Spark raises on over its fixture: held to declining those batches. */
    Form raising() {
      return new Form(sql, kind, register, mode, overflowing, true, inRange, values);
    }

    /**
     * Whether Spark raising on the fixture is the point of the form, so that the batches the
     * kernel answers need not discriminate it: an overflow form, and a cast Spark raises on over
     * its fixture (an ANSI narrowing, an interval cast in LEGACY too). Over the type's extremes
     * such a cast raises on a row of every batch but a tail of one null row, so it is held to
     * declining them; its twin over the values Spark answers declines no batch and is held to
     * the rule, as is every cast Spark does not raise on.
     */
    boolean meantToRaise() {
      return overflowing || raises;
    }

    /** The same expression as a projection output: a condition's BOOLEAN column (VARKA-27). */
    Form asValue() {
      return new Form(sql, Kind.VALUE, register, mode, overflowing, raises, inRange, values);
    }

    @Override public String toString() {
      return sql + " (" + mode + (kind == Kind.VALUE ? ", value" : "")
          + (inRange ? ", in range" : "") + ")";
    }
  }

  private static Form condition(String sql, String register) {
    return new Form(sql, Kind.CONDITION, register, Mode.ANSI, false);
  }

  private static Form value(String sql, String register) {
    return new Form(sql, Kind.VALUE, register, Mode.ANSI, false);
  }

  /** Pick {@code i} of the type, spelled as its literal. */
  private String pick(int i) {
    return type().literal().apply(type().picks()[i]);
  }

  /**
   * The rows that own a form the registers do not mark fused, or empty where they do. A value of
   * type {@code BOOLEAN} is the condition's own entry: the compiler writes every condition it
   * fuses as a boolean output (VARKA-27).
   */
  private Optional<String> owedTo(Form f, DataType result) {
    String census = type().census();
    if (f.register() == null || f.register().equals(plantedClaim)) {
      return Optional.empty();
    }
    if (f.register().startsWith("cast:")) {
      CastPair pair = Registers.cast(census, f.register().substring(5));
      return pair.fusedIn(f.mode(), type().spark(), result) ? Optional.empty()
          : Optional.of(pair.rows());
    }
    String gap = CHECKED_GAPS.get(census + " " + f.register());
    if (gap != null && f.mode() == Mode.ANSI) {
      return Optional.of(gap);
    }
    CensusEntry e = Registers.census(f.register());
    return e.fused().contains(census) ? Optional.empty() : Optional.of(e.rows());
  }

  /**
   * Whether the census marks the type fused in part for {@code f}'s operator (its
   * {@code fused_in_part} column): one band or form of the type fuses and the rest is owed, so
   * the form may fuse or decline, and is checked where it fuses.
   */
  private boolean fusedInPart(Form f) {
    return f.register() != null && !f.register().startsWith("cast:")
        && Registers.census(f.register()).partial().contains(type().census());
  }

  /**
   * Fails unless every {@link #declinesInPart} entry names an operator the census marks fused in
   * part for the type: an entry that is not would be ignored, since only a fused-in-part form
   * reads the set.
   */
  private void checkDeclinesInPart() {
    var wrong = new ArrayList<String>();
    for (String register : declinesInPart()) {
      if (register.startsWith("cast:")
          || !Registers.census(register).partial().contains(type().census())) {
        wrong.add(register);
      }
    }
    assertTrue(wrong.isEmpty(), "declinesInPart names " + wrong + ", which the census does not "
        + "mark fused in part for " + type().census() + ": drop them, or mark the type fused in "
        + "part for them in census.tsv");
  }

  /**
   * The gaps the census cannot state, by type and operator, with the row that owns each: its
   * claims are not per mode, and these operators fuse over two columns in LEGACY while the
   * compiler declines their checked form under ANSI.
   *
   * <p>The key has no mode or operand shape, so an entry owes every ANSI form of its operator
   * over the type. When the checked form fuses the check reports it as drift ("fuses, and the
   * register owes it"): remove the entry then, and if the new form fuses only for some
   * operands, key the gap more narrowly rather than letting it owe the forms that now fuse.
   */
  private static final Map<String, String> CHECKED_GAPS = Map.of(
      "bigint *", "104 (a checked bigint multiply fuses only where its operands' bounds rule out "
          + "overflow, VARKA-104.md 3.3)");

  // -------------------------------------------------------------------------------------------
  // Running a check
  // -------------------------------------------------------------------------------------------

  private static final AtomicInteger CLASS_COUNTER = new AtomicInteger();

  /**
   * One input of a kernel's batch: column {@code column} as stored, or where {@code word} is not
   * null that word of a nanosecond timestamp.
   */
  private record Input(int column, VarkaDerivedKind word) {
    static Input whole(int column) {
      return new Input(column, null);
    }

    /** Whether the input is a column's whole value, which is what Spark is handed. */
    boolean whole() {
      return word == null;
    }
  }

  /**
   * One compiled form: the emitted class, its roots, its inputs, its two literal tables, whether
   * its loop runs at the long lane (and so which {@code run} it is called through), and the
   * expression Spark answers for each root. A nanosecond timestamp is two roots, its microseconds
   * and then the nanoseconds within the microsecond, so its expression is there twice and {@link
   * VarkaSparkOracle} answers each word. The inputs of a kernel over such a column are the words
   * it reads and then, past the last input the kernel knows of, each column whole.
   */
  private record Compiled(String className, byte[] bytes, List<VarkaVectorIR> roots,
      List<Input> inputs, int[] lits, long[] longLits, boolean longLane,
      List<Expression> outputs) {}

  /**
   * Runs every form of a check: each that fuses is held to the reference and to Spark, each the
   * registers owe is required to decline. A check with an owed form is cancelled naming them.
   */
  private void run(List<Form> conditionsAndValues) {
    // Every condition form also runs as a value output, its BOOLEAN column written by the kernel
    // (VARKA-27), under the same register entry: an operator the census marks fused for the
    // type fuses as both. A bare column (no register) is forwarded as an output and fuses
    // nothing alone, so it has no value twin.
    var forms = new ArrayList<Form>();
    for (Form f : conditionsAndValues) {
      forms.add(f);
      if (f.kind() == Kind.CONDITION && f.register() != null) {
        forms.add(f.asValue());
      }
    }
    checkDeclinesInPart();
    var owed = new ArrayList<String>();
    var drift = new ArrayList<String>();
    var unbaked = new ArrayList<String>();
    var pairStores = new ArrayList<String>();
    // Each declinesInPart() entry this check runs a form of, and whether one of them declined.
    var listedDeclined = new HashMap<String, Boolean>();
    for (Form f : forms) {
      Expression expr = resolve(f);
      Optional<String> owner = owedTo(f, expr.dataType());
      Optional<Compiled> compiled = compile(f, expr);
      if (owner.isPresent()) {
        if (fusedInPart(f)) {
          // The census marks the type fused in part: a form in the band that fuses is held to
          // the answers rather than called drift, and one the suite names as outside it is owed.
          // A form that stores a pair fuses but is not held to the answers here: it is unverified,
          // and so counts neither as fused nor as declined for declinesInPart.
          if (compiled.isPresent() && storesPair(compiled.get())) {
            pairStores.add(f.toString());
            continue;
          }
          boolean listed = declinesInPart().contains(f.register());
          if (listed) {
            listedDeclined.merge(f.register(), compiled.isEmpty(), Boolean::logicalOr);
          }
          if (compiled.isPresent()) {
            check(f, compiled.get());
            continue;
          }
          if (!listed) {
            // A width the configuration bakes no lanes for explains a decline here as it does one
            // of an operator that is fused for the whole type, below.
            Optional<String> unbakedReason = unbakedWidthDecline(expr);
            if (unbakedReason.isPresent()) {
              unbaked.add(f + " (" + unbakedReason.get() + ")");
              continue;
            }
            drift.add(f + " declines, and the census marks the type fused in part for it, "
                + "which this suite's fixture is inside" + declineReason(f, expr));
            continue;
          }
        }
        if (compiled.isPresent()) {
          drift.add(f + " fuses, and the register owes it to rows " + owner.get()
              + ": mark the type fused in the census or casts.tsv");
        }
        owed.add(f + ": rows " + owner.get() + declineReason(f, expr));
        continue;
      }
      if (compiled.isEmpty()) {
        cancelIfTheWidthCannotWiden(f);
        Optional<String> unbakedReason = unbakedWidthDecline(expr);
        if (unbakedReason.isPresent()) {
          unbaked.add(f + " (" + unbakedReason.get() + ")");
          continue;
        }
        drift.add(f + " declines, and the register marks " + type().census() + " fused for "
            + f.register() + declineReason(f, expr));
        continue;
      }
      if (storesPair(compiled.get())) {
        pairStores.add(f.toString());
        continue;
      }
      check(f, compiled.get());
    }
    listedDeclined.forEach((register, declined) -> {
      if (!declined) {
        drift.add("every form of " + register + " fuses, and declinesInPart names it as owed: "
            + "drop it from declinesInPart");
      }
    });
    // Every form of the check is tried before a drift fails it, so that one run names them all.
    if (!drift.isEmpty()) {
      fail("the registers have drifted from the compiler: " + String.join("; ", drift));
    }
    assumeTrue(owed.isEmpty(), "owed by the registers: " + String.join("; ", owed));
    assumeTrue(unbaked.isEmpty(), "this configuration bakes no lane count for a narrow value "
        + "these forms read or store, so the compiler declines them and the row engine answers "
        + "them: " + String.join("; ", unbaked));
    // Last, so that a check's other cancellations are named first (`m8/VARKA-359.md` 10.8).
    assumeTrue(pairStores.isEmpty(), "unverified here: these forms fuse as the lane pair's "
        + "store, whose two words the slot lane's reference and oracle do not read (row 359 owes "
        + "that harness; VarkaDecimalPairSuite holds the same shapes to Spark): "
        + String.join("; ", pairStores));
  }

  /**
   * Whether {@code c} stores a decimal wider than 18 digits as its two words
   * ({@code InterleaveDecimal}, VARKA-359), an output the slot lane's harness does not read.
   */
  private static boolean storesPair(Compiled c) {
    return c.roots().stream().anyMatch(r -> r instanceof VarkaDecimalNodes.InterleaveDecimal);
  }

  /** Why the compiler declines a value form, as it reports it, for a message; empty otherwise. */
  private String declineReason(Form f, Expression expr) {
    if (f.kind() != Kind.VALUE) {
      return "";
    }
    var entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(expr, "c"))).toSeq();
    var cols = CollectionConverters.asScala(columns()).toSeq();
    return VarkaExpressionCompiler.declines(entry, cols, VarkaMatrixRuns.BASE).values().stream()
        .findFirst().map(d -> " (declined: " + d.reason() + ")").orElse("");
  }

  /**
   * A narrow column at a width whose int species cannot widen it is declined by the compiler and
   * answered by the row engine (VARKA-329): the check is cancelled naming the refusal, as the
   * narrow suites cancel theirs, rather than failing on a configuration of the option matrix.
   */
  private void cancelIfTheWidthCannotWiden(Form f) {
    LaneType lane = type().lane();
    if (!lane.isNarrow()) {
      return;
    }
    Optional<String> refusal = VarkaKernelPlan.refusalOf(List.of(new ColumnRef(0, lane)),
        VarkaMatrixRuns.BASE.toBuilder().narrowLanes(false).build());
    assumeTrue(refusal.isEmpty(), f + ": this configuration cannot widen the " + lane
        + " lane (" + refusal.orElse("") + "), so the compiler declines it and the row engine "
        + "answers it");
  }

  /**
   * The compiler's reason for declining {@code expr} where the configuration itself explains it
   * ({@link VarkaMatrixRuns#isUnbakedWidthDecline}), or empty: a cast that stores a narrow value
   * from an int one, or loads a narrow column into a bigint kernel, as every form does that reads
   * the second word of a nanosecond timestamp, needs a lane count the type's own column probe
   * above does not ask for. A condition is asked as its value twin, the BOOLEAN output of the
   * same tree (VARKA-27). Every other form of the check still runs.
   */
  private Optional<String> unbakedWidthDecline(Expression expr) {
    var entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(expr, "c"))).toSeq();
    var cols = CollectionConverters.asScala(columns()).toSeq();
    return VarkaExpressionCompiler.declines(entry, cols, VarkaMatrixRuns.BASE).values().stream()
        .map(d -> d.reason())
        .filter(r -> VarkaMatrixRuns.isUnbakedWidthDecline(VarkaMatrixRuns.BASE, r))
        .findFirst();
  }

  /** The two columns, {@code x} and {@code y}: built once, since a form binds their ids. */
  private List<Attribute> columns;

  private List<Attribute> columns() {
    if (columns == null) {
      columns = List.of(VarkaSqlResolve.column("x", type().spark()),
          VarkaSqlResolve.column("y", type().spark()));
    }
    return columns;
  }

  /**
   * {@code f}'s SQL resolved over the two columns, ANSI on or off as its mode says. The session
   * time zone is UTC, in which a kernel reads no offsets: here it gets its literals alone.
   */
  private Expression resolve(Form f) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.ANSI_ENABLED().key(), f.mode() == Mode.LEGACY ? "false" : "true");
    conf.setConfString(SQLConf.SESSION_LOCAL_TIMEZONE().key(), "UTC");
    conf.setConfString(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
    var cols = CollectionConverters.asScala(columns()).toSeq();
    return SQLConf$.MODULE$.withExistingConf(conf, () -> VarkaSqlResolve.parse(f.sql(), cols));
  }

  private Optional<Compiled> compile(Form f, Expression expr) {
    var cols = CollectionConverters.asScala(columns()).toSeq();
    CompiledVarkaProjection plan;
    List<Expression> outputs;
    if (f.kind() == Kind.CONDITION) {
      Optional<CompiledVarkaPredicate> p =
          VarkaExpressionCompiler.compilePredicate(expr, cols, VarkaMatrixRuns.BASE,
              VarkaAdmission.NO_HOST_REFUSAL);
      if (p.isEmpty() || !p.get().residualConjuncts().isEmpty()) {
        return Optional.empty();
      }
      plan = p.get().fused();
      // The fused conjuncts recombined into one root, which is the whole form when all fuse.
      outputs = List.of(expr);
    } else {
      NamedExpression entry = VarkaSqlResolve.named(expr, "c");
      Optional<CompiledVarkaProjection> p = VarkaExpressionCompiler.compile(
          CollectionConverters.asScala(List.of(entry)).toSeq(), cols, VarkaMatrixRuns.BASE);
      if (p.isEmpty()) {
        return Optional.empty();
      }
      plan = p.get();
      outputs = VarkaTypes.isNanos(expr.dataType()) ? List.of(expr, expr) : List.of(expr);
    }
    assertEquals(outputs.size(), plan.outputs().size(),
        f + ": one Spark expression a kernel output, two for a nanosecond timestamp");
    List<Input> inputs = inputs(f, plan);
    String className = "org.apache.spark.sql.varka.execution.VarkaConformance"
        + CLASS_COUNTER.incrementAndGet();
    byte[] bytes = VarkaLoopEmitter.emit(className, plan.outputs(), plan.inputOrdinals().size(),
        plan.numLiterals(), null, null, VarkaMatrixRuns.BASE);
    int[] lits = plan.literals().stream().mapToInt(Integer::intValue).toArray();
    long[] longLits = plan.longLiterals().stream().mapToLong(Long::longValue).toArray();
    // The long harness at every 64-bit lane, DOUBLE's bits included.
    boolean longLane = plan.lane(VarkaMatrixRuns.BASE).bits() == Long.SIZE;
    return Optional.of(new Compiled(className, bytes, plan.outputs(), inputs, lits, longLits,
        longLane, outputs));
  }

  /**
   * The inputs of a batch of {@code plan}: the kernel's own in its order, and for a nanosecond
   * timestamp then each column it reads, whole, for Spark alone. An input the evaluator computes
   * from a column before the kernel runs fails, since this harness does not compute it.
   */
  private List<Input> inputs(Form f, CompiledVarkaProjection plan) {
    boolean words = nanosSlots() != null;
    var inputs = new ArrayList<Input>();
    for (int k = 0; k < plan.inputOrdinals().size(); k++) {
      VarkaDerivedKind kind = plan.derivedAt(k).map(VarkaDerivedInput::kind).orElse(null);
      assertTrue(words ? kind != null && !kind.computed : kind == null, f + ": input " + k
          + " is " + (kind == null ? "a column as stored" : "derived as " + kind));
      inputs.add(new Input(plan.inputOrdinals().get(k), kind));
    }
    if (words) {
      plan.inputOrdinals().stream().distinct().sorted().forEach(o -> inputs.add(Input.whole(o)));
    }
    return inputs;
  }

  /** The fixture's value {@code v} as input {@code in} holds it. */
  private long stored(Input in, long v) {
    if (in.whole()) {
      return v;
    }
    TimestampNanosVal t = nanosSlots()[(int) v];
    return in.word() == VarkaDerivedKind.NANOS_MICROS ? t.epochMicros : t.nanosWithinMicro;
  }

  /** The fixture's rows: every pair of the type's values under every null pattern of a pair. */
  private record Row(long x, long y, boolean xNull, boolean yNull) {
    long value(int column) {
      return column == 0 ? x : y;
    }

    boolean isNull(int column) {
      return column == 0 ? xNull : yNull;
    }
  }

  private List<Row> rows(Form f, boolean withNulls) {
    long[] values = f.values() != null ? f.values() : type().values();
    var rows = new ArrayList<Row>();
    for (long a : values) {
      for (long b : values) {
        for (int pattern = 0; pattern < (withNulls ? 4 : 1); pattern++) {
          rows.add(new Row(a, b, (pattern & 1) != 0, (pattern & 2) != 0));
        }
      }
    }
    return rows;
  }

  /** Lengths that reach a single row, a partial lane group, whole groups and the epilogue. */
  private static final int[] TAILS = {1, 7, 8, 9, 17, 63, 64, 65};

  /**
   * {@code rows} from {@code offset} on, cycled to {@code length}, over the kernel's inputs: the
   * values at 64 bits, which a kernel run at a narrower lane reads narrowed to its column's width.
   */
  private LongBatch batch(List<Row> rows, int offset, int length, List<Input> inputs) {
    var nulls = new boolean[inputs.size()][length];
    var data = new long[inputs.size()][length];
    for (int c = 0; c < inputs.size(); c++) {
      Input in = inputs.get(c);
      for (int i = 0; i < length; i++) {
        Row r = rows.get((offset + i) % rows.size());
        nulls[c][i] = r.isNull(in.column());
        data[c][i] = stored(in, r.value(in.column()));
      }
    }
    return new LongBatch(length, nulls, data, false);
  }

  /** {@code b} for the int entry point, whose columns are at most 32 bits wide. */
  private static Batch intBatch(LongBatch b) {
    var data = new int[b.data().length][];
    for (int c = 0; c < data.length; c++) {
      data[c] = Arrays.stream(b.data()[c]).mapToInt(v -> (int) v).toArray();
    }
    return new Batch(b.length(), b.nulls(), data, b.forceMasked());
  }

  /** Every batch a form runs: the fixture whole at several offsets, its tails, and dense. */
  private List<LongBatch> batches(List<Row> all, List<Row> dense, List<Input> inputs) {
    var out = new ArrayList<LongBatch>();
    for (int offset : new int[] {0, 1, 5}) {
      out.add(batch(all, offset, all.size(), inputs));
    }
    for (int length : TAILS) {
      out.add(batch(all, 3, length, inputs));
    }
    for (int length : new int[] {1, 9, 65, dense.size()}) {
      out.add(batch(dense, 0, length, inputs));
    }
    return out;
  }

  private void check(Form f, Compiled c) {
    var oracle = new VarkaSparkOracle(CollectionConverters.asScala(c.outputs()).toSeq(),
        CollectionConverters.asScala(c.inputs().stream().filter(Input::whole)
            .map(in -> columns().get(in.column())).toList()).toSeq());
    List<Row> all = rows(f, true);
    requireTheFixtureDiscriminates(f, c, oracle, all);
    var answered = new Seen[c.outputs().size()];
    for (int o = 0; o < answered.length; o++) {
      answered[o] = new Seen();
    }
    var loaded = VarkaEmitterFixtures.load(new VarkaEmitterFixtures.Emitted(c.className(),
        c.bytes()));
    try {
      int n = 0;
      for (LongBatch b : batches(all, rows(f, false), c.inputs())) {
        String ctx = getClass().getSimpleName() + " " + f + " batch " + n++ + " length "
            + b.length();
        boolean raises = raises(oracle, c, b);
        BigInteger[] slots = decimalSlots();
        int status = slots != null
            ? VarkaKernelChecks.runLoadedDecimal(ctx, loaded.kernel(), c.roots(),
                c.inputs().size(), c.longLits(), c.lits(), b, slots, raises, answers(oracle, c),
                CallHook.NONE)
            : c.longLane()
            ? VarkaKernelChecks.runLoadedLong(ctx, loaded.kernel(), c.roots(), c.inputs().size(),
                c.longLits(), c.lits(), b, raises, answers(oracle, c), CallHook.NONE)
            : VarkaKernelChecks.runLoadedNarrow(ctx, loaded.kernel(), c.roots(),
                c.inputs().size(), c.lits(), intBatch(b), raises, answers(oracle, c),
                CallHook.NONE);
        if (type().isFloating() && f.overflowing()) {
          assertEquals(0, status, ctx + ": the kernel declined a floating overflow, which Spark "
              + "answers");
        }
        assertEquals(raises, status != 0, ctx + ": the kernel " + (status != 0 ? "declined"
            : "answered") + " a batch on which Spark " + (raises ? "raises" : "does not raise"));
        if (status == 0) {
          see(answered, oracle, c, b);
        }
      }
    } finally {
      loaded.loader().release();
    }
    if (!f.meantToRaise()) {
      for (int o = 0; o < answered.length; o++) {
        requireDiscriminates(f, c, o, f + " output " + o + " (" + oracle.sql(o)
            + ") over the batches the kernel answered, not those Spark raises on", answered[o]);
      }
    }
  }

  /** What Spark answers an output over some rows: the answers a constant kernel could not give. */
  private static final class Seen {
    boolean sawTrue;
    boolean sawFalse;
    boolean sawValue;
    boolean sawNull;
    boolean sawNullFromValid;
    boolean sawRaise;
    /** The raw bits of every value seen, for a floating type's infinity test. */
    final List<Long> values = new ArrayList<>();

    /** Whether a value seen is an infinity of {@code type}, a floating type's bits read back. */
    boolean sawInfinity(ConformanceType type) {
      boolean isDouble = type.spark().equals(DataTypes.DoubleType);
      for (long v : values) {
        if (isDouble ? Double.isInfinite(Double.longBitsToDouble(v))
            : Float.isInfinite(Float.intBitsToFloat((int) v))) {
          return true;
        }
      }
      return false;
    }

    void see(VarkaSparkOracle.Answer answer, boolean bothValid) {
      if (answer instanceof VarkaSparkOracle.Value v) {
        sawValue = true;
        values.add(v.v());
        sawTrue |= v.v() == 1L;
        sawFalse |= v.v() == 0L;
      } else if (answer instanceof VarkaSparkOracle.Raised) {
        sawRaise = true;
      } else {
        sawNull = true;
        sawNullFromValid |= bothValid;
      }
    }
  }

  /** Spark's answers over the rows of {@code b}, added to {@code seen} output by output. */
  private void see(Seen[] seen, VarkaSparkOracle oracle, Compiled c, LongBatch b) {
    int n = c.inputs().size();
    for (int i = 0; i < b.length(); i++) {
      long[] values = new long[n];
      boolean[] isNull = new boolean[n];
      boolean bothValid = true;
      for (int col = 0; col < n; col++) {
        isNull[col] = b.nulls()[col][i];
        values[col] = b.data()[col][i];
        bothValid &= !isNull[col];
      }
      for (int o = 0; o < seen.length; o++) {
        seen[o].see(spark(oracle, c.inputs(), o, values, isNull), bothValid);
      }
    }
  }

  /**
   * Spark's answer for output {@code o} on a row of {@code inputs}: over the lane values
   * themselves, or for a decimal the {@code Decimal} each index names ({@link #decimalSlots}), or
   * for a nanosecond timestamp the value the index of each whole column names
   * ({@link #nanosSlots}).
   */
  private VarkaSparkOracle.Answer spark(VarkaSparkOracle oracle, List<Input> inputs, int o,
      long[] values, boolean[] isNull) {
    TimestampNanosVal[] nanos = nanosSlots();
    if (nanos != null) {
      var row = new ArrayList<Object>();
      for (int c = 0; c < values.length; c++) {
        if (inputs.get(c).whole()) {
          row.add(isNull[c] ? null : nanos[(int) values[c]]);
        }
      }
      return oracle.answerInternal(o, CollectionConverters.asScala(row).toList());
    }
    BigInteger[] slots = decimalSlots();
    if (slots != null) {
      DecimalType t = (DecimalType) type().spark();
      var row = new ArrayList<Object>();
      for (int c = 0; c < values.length; c++) {
        // Within 18 digits Spark's column readers hand a Decimal its unscaled long, as here.
        BigInteger v = slots[(int) values[c]];
        row.add(isNull[c] ? null : t.precision() <= Decimal.MAX_LONG_DIGITS()
            ? Decimal.apply(v.longValueExact(), t.precision(), t.scale())
            : Decimal.apply(new BigDecimal(v, t.scale()), t.precision(), t.scale()));
      }
      return oracle.answerInternal(o, CollectionConverters.asScala(row).toList());
    }
    var row = new ArrayList<Option<Object>>();
    for (int c = 0; c < values.length; c++) {
      row.add(isNull[c] ? Option.empty() : Option.apply((Object) values[c]));
    }
    return oracle.answer(o, CollectionConverters.asScala(row).toList());
  }

  /**
   * Each condition root true on a row and false on another, each value root valid on a row and,
   * where Spark's expression is null-intolerant, null on another.
   */
  private static void requireDiscriminates(Form f, Compiled c, int o, String at, Seen s) {
    // A BOOLEAN value is held to both rules: true and false on some rows, and null where its
    // expression is null-intolerant.
    boolean booleanValue = c.outputs().get(o).dataType().equals(DataTypes.BooleanType);
    if (f.kind() == Kind.CONDITION || booleanValue) {
      assertTrue(s.sawTrue && s.sawFalse, at + ": the rows never make it "
          + (s.sawTrue ? "false" : "true") + ", so a constant kernel would pass");
    }
    if (f.kind() == Kind.VALUE) {
      assertTrue(s.sawValue, at + ": the rows never give it a value");
      // A null-intolerant expression is null exactly where an input is; one that can mask a
      // null (IF, coalesce) need not be null anywhere, and so is not asked to be.
      assertTrue(s.sawNull || !c.outputs().get(o).nullIntolerant(),
          at + ": the rows never make it null");
    }
  }

  /**
   * The rule the narrow lanes' hand-written fixtures broke: over the fixture, each condition root
   * is true on a row and false on another, each value root valid on a row and, where Spark's
   * expression is null-intolerant, null on another; a form meant to reach the type's overflow
   * does (raises in ANSI, nulls a row of valid inputs in TRY; its LEGACY twin runs over the same
   * fixture, which the ANSI form shows reaches the overflow). A form whose raising is not its
   * point is held to the same rule again over the batches the kernel answered ({@link #check}),
   * since a batch Spark raises on is declined and compares no row.
   */
  private void requireTheFixtureDiscriminates(Form f, Compiled c, VarkaSparkOracle oracle,
      List<Row> rows) {
    for (int o = 0; o < c.outputs().size(); o++) {
      var s = new Seen();
      for (Row r : rows) {
        int n = c.inputs().size();
        long[] values = new long[n];
        boolean[] isNull = new boolean[n];
        for (int k = 0; k < n; k++) {
          Input in = c.inputs().get(k);
          values[k] = stored(in, r.value(in.column()));
          isNull[k] = r.isNull(in.column());
        }
        s.see(spark(oracle, c.inputs(), o, values, isNull), !r.xNull() && !r.yNull());
      }
      String at = f + " output " + o + " (" + oracle.sql(o) + ") over the fixture";
      requireDiscriminates(f, c, o, at, s);
      if (type().isFloating()) {
        // A floating form overflows to an infinity, which Spark answers in every mode: some row
        // reaches one, none raises, and none nulls from valid inputs.
        if (f.overflowing()) {
          assertTrue(s.sawInfinity(type()), at + ": the fixture never overflows it to an infinity");
          assertTrue(!s.sawRaise, at + ": Spark raises on a floating overflow");
          assertTrue(!s.sawNullFromValid, at + ": Spark nulls a floating overflow");
        }
        continue;
      }
      if (f.overflowing() && f.mode() == Mode.ANSI) {
        assertTrue(s.sawRaise, at + ": the fixture never overflows it");
      }
      if (f.overflowing() && f.mode() == Mode.TRY) {
        assertTrue(s.sawNullFromValid, at + ": the fixture never overflows it to a null");
      }
    }
  }

  /** Whether Spark raises on some row of {@code b}: the batch an ANSI kernel must decline. */
  private boolean raises(VarkaSparkOracle oracle, Compiled c, LongBatch b) {
    int n = c.inputs().size();
    for (int i = 0; i < b.length(); i++) {
      long[] values = new long[n];
      boolean[] isNull = new boolean[n];
      for (int col = 0; col < n; col++) {
        isNull[col] = b.nulls()[col][i];
        values[col] = b.data()[col][i];
      }
      for (int o = 0; o < c.outputs().size(); o++) {
        if (spark(oracle, c.inputs(), o, values, isNull) instanceof VarkaSparkOracle.Raised) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * A stub for the answer the checks hold the reference to, given a row's values and Spark's
   * answer, or null for Spark's own. A planted-fault test sets one that answers wrong, which
   * every check must then fail on (VARKA-504, {@code VarkaConformancePlantSuite}).
   */
  BiFunction<long[], VarkaKernelChecks.Answer, VarkaKernelChecks.Answer> plantedAnswer;

  /**
   * A census operator taken as claimed for the type whatever the census says, or null for the
   * census's own word. A planted-fault test claims one the compiler declines, which the check
   * that runs its forms must then fail on ({@code VarkaConformancePlantSuite}).
   */
  String plantedClaim;

  /** Spark's answers for one batch of {@code c}, as {@link VarkaKernelChecks} reads them. */
  private SparkAnswers answers(VarkaSparkOracle oracle, Compiled c) {
    return new SparkAnswers() {
      @Override
      public VarkaKernelChecks.Answer answer(int output, long[] values, boolean[] isNull) {
        VarkaSparkOracle.Answer a = spark(oracle, c.inputs(), output, values, isNull);
        VarkaKernelChecks.Answer answer;
        if (a instanceof VarkaSparkOracle.Value v) {
          answer = new VarkaKernelChecks.Answer.Value(v.v());
        } else if (a instanceof VarkaSparkOracle.Raised r) {
          answer = new VarkaKernelChecks.Answer.Raised(r.e());
        } else {
          answer = new VarkaKernelChecks.Answer.Null();
        }
        return plantedAnswer == null ? answer : plantedAnswer.apply(values, answer);
      }

      @Override
      public String sql(int output) {
        return oracle.sql(output);
      }
    };
  }

  // -------------------------------------------------------------------------------------------
  // The registers
  // -------------------------------------------------------------------------------------------

  /** Each census type as a cast target's SQL, for the cast row: the type registry's. */
  private static final Map<String, String> CAST_TARGETS = castTargets();

  private static Map<String, String> castTargets() {
    var out = new HashMap<String, String>();
    for (VarkaTypes.Info i : VarkaTypes.all()) {
      if (i.census() != null) {
        out.put(i.census(), i.sql());
      }
    }
    return Map.copyOf(out);
  }

  /**
   * A census entry: the types it admits, those it fuses today, those it fuses in part (one band
   * or form, not counted as fused: a fixture inside the band may fuse), and the rows that own
   * the rest.
   */
  private record CensusEntry(Set<String> types, Set<String> fused, Set<String> partial,
      String rows) {}

  /**
   * A {@code casts.tsv} pair: the target and the rows that own its gaps. Whether a form of it
   * fuses is {@code casts_fused.tsv}'s answer for that form pair and mode (VARKA-486), which the
   * compiler writes; a form pair the file lacks fails rather than being guessed at.
   */
  private record CastPair(String from, String to, String rows) {
    boolean fusedIn(Mode mode, DataType source, DataType target) {
      String answer = Registers.answers(source, target)[mode.ordinal()];
      // The compiler writes the register at VarkaMatrixRuns.CREDIT, an x86 session's emit
      // level (VARKA-343, part 343L). A cast to FLOAT or DOUBLE from a BIGINT or a DECIMAL
      // fuses there and at level 3, and declines at the unknown level, the defaults', where
      // the kernel plan refuses it (VarkaKernelPlan.conversionRefusal); there it is owed,
      // whatever the register says (VARKA-350's decimal arm, 350b1). The reverse, a FLOAT or
      // DOUBLE to BIGINT, is the same: it fuses at the credit level, AVX2's included (343b2b),
      // and declines at the unknown one, which may be a host's without AVX512DQ, except where
      // the form is the scalar lanes, which the default takes at two long lanes (VARKA-796).
      // A TIMESTAMP is a long of microseconds, so its casts hold the BIGINT's conversions.
      boolean floating = target.equals(DataTypes.FloatType) || target.equals(DataTypes.DoubleType);
      boolean fromFloating = source.equals(DataTypes.FloatType)
          || source.equals(DataTypes.DoubleType);
      boolean fromLong = source.equals(DataTypes.LongType) || VarkaTypes.isLtz(source);
      boolean toLong = target.equals(DataTypes.LongType) || VarkaTypes.isLtz(target);
      boolean scalarLanes = fromFloating && toLong
          && VarkaMatrixRuns.scalarToLong(VarkaMatrixRuns.BASE);
      if (((fromLong || source instanceof DecimalType) && floating || fromFloating && toLong)
          && VarkaMatrixRuns.BASE.levelUnknown() && !scalarLanes) {
        return false;
      }
      return answer.equals("fused");
    }
  }

  /** The two registers, read once from the committed files. */
  private static final class Registers {
    private static final Map<String, CensusEntry> CENSUS = new HashMap<>();
    private static final List<String[]> CASTS = new ArrayList<>();
    /** {@code casts_fused.tsv} by {@code <from type>><to type>}: the LEGACY, ANSI, TRY answers. */
    private static final Map<String, String[]> FUSED = new HashMap<>();

    static {
      for (String[] f : tsv("census.tsv")) {
        CENSUS.put(f[0], new CensusEntry(Set.of(f[5].split(",")),
            Set.of(f[7].isEmpty() ? new String[0] : f[7].split(",")),
            Set.of(f.length < 13 || f[12].isEmpty() ? new String[0] : f[12].split(",")),
            f[10]));
      }
      CASTS.addAll(tsv("casts.tsv"));
      for (String[] f : tsv("casts_fused.tsv")) {
        FUSED.put(f[2] + ">" + f[3], new String[] {f[4], f[5], f[6]});
      }
    }

    /** The data lines of the current milestone's {@code <name>}, split on tabs, empties kept. */
    private static List<String[]> tsv(String name) {
      String home = System.getProperty("spark.test.home", System.getenv("SPARK_HOME"));
      assertTrue(home != null, "spark.test.home or SPARK_HOME is not set.");
      try {
        List<String> lines = Files.readAllLines(
            VarkaCensusFiles.of(home, name), StandardCharsets.UTF_8);
        return lines.stream().skip(1).filter(l -> !l.isBlank()).map(l -> l.split("\t", -1))
            .toList();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    static CensusEntry census(String name) {
      CensusEntry e = CENSUS.get(name);
      assertTrue(e != null, "census.tsv has no entry " + name);
      return e;
    }

    /** The pairs from {@code from}, among them one to itself where the type has several forms. */
    static List<CastPair> casts(String from) {
      return CASTS.stream().filter(f -> f[0].equals(from))
          .map(f -> new CastPair(f[0], f[1], f[9])).toList();
    }

    /**
     * {@code casts_fused.tsv}'s LEGACY, ANSI and TRY answers for the form pair; a pair the file
     * lacks fails rather than being guessed at.
     */
    static String[] answers(DataType source, DataType target) {
      String key = source.sql() + ">" + target.sql();
      String[] answers = FUSED.get(key);
      assertTrue(answers != null, "casts_fused.tsv has no line for " + key
          + ": add the form to VarkaCastMatrixSuite's TYPES and regenerate it");
      return answers;
    }

    /** Whether Spark's analyzer rejects the cast in {@code mode}: no form of it exists there. */
    static boolean illegal(DataType source, DataType target, Mode mode) {
      return answers(source, target)[mode.ordinal()].equals("illegal");
    }

    static CastPair cast(String from, String to) {
      return casts(from).stream().filter(p -> p.to().equals(to)).findFirst().orElseThrow();
    }
  }
}
