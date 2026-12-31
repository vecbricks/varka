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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import scala.Enumeration;
import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EqualTo;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Greatest;
import org.apache.spark.sql.catalyst.expressions.LessThan;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDecline;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.Batch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.CallHook;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.SparkAnswers;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.TimeType;
import org.apache.spark.sql.types.YearMonthIntervalType;

/**
 * The integral casts among {@code TINYINT}, {@code SMALLINT}, {@code INT}, {@code BIGINT} and
 * {@code BOOLEAN} (VARKA-332, `VARKA-332.md` 3.1 and 3.4), through {@link VarkaExpressionCompiler}
 * and the emitted class, every row held to {@link VarkaSparkOracle}, Spark's own {@code Cast.eval},
 * and to the reference: the narrow sources exhausted, every value of each in one batch, through
 * every target in the three modes on both narrow arms; the named boundary cases of the wider
 * sources, each with a null beside it; and the narrow load and store at the long width at every
 * baked width. Under {@code ANSI} a batch holding a value Spark raises {@code CAST_OVERFLOW} on
 * must decline and every other must answer; a {@code TRY} narrowing answers every batch, nulling
 * the lanes whose value does not fit, as Spark's {@code try_cast} does. Beside them, the casts
 * between each integral type and each interval type in both directions, which Spark raises in
 * every mode but TRY, over values around every bound they meet. And the casts of a {@code TIME}
 * to each integral type, its whole seconds of the day, which Spark raises under {@code ANSI} and
 * nulls under the other modes where the target is too narrow.
 *
 * <p>Beside them, 24 sweeps of the 32-bit sources ({@code INT} and the year-month intervals)
 * through the integral and interval casts: on every build a sample of each, every 4096th batch of
 * 2^16 rows (2^20 rows), and the whole 2^32 only under {@code -Dvarka.sweep=true}, one test each
 * so a weekly shard can select it.
 *
 * <p>In its own JVM: the native arm needs a narrow species beside the int one.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterIntegralCastSuite {

  private record Mode(String name, Enumeration.Value evalMode) {}

  private record Arm(String name, VarkaEmitOptions options) {}

  /** One source or target type, with the column a source is read from. */
  private record Type(String sql, DataType spark, Attribute column) {
    boolean integral() {
      return !DataTypes.BooleanType.equals(spark);
    }

    VarkaTypes.IntegralRange range() {
      return VarkaTypes.integralRange(VarkaTypes.lane(spark).orElseThrow());
    }
  }

  /** One compiled projection with what its rows are checked against. */
  private record Kernel(String name, byte[] bytes, List<VarkaVectorIR> roots, int numInputs,
      int[] lits, long[] longLits, boolean longLane, VarkaSparkOracle oracle) {}

  private static final Mode LEGACY = new Mode("LEGACY", EvalMode.LEGACY());
  private static final Mode ANSI = new Mode("ANSI", EvalMode.ANSI());
  private static final Mode TRY = new Mode("TRY", EvalMode.TRY());
  private static final List<Mode> MODES = List.of(LEGACY, ANSI, TRY);

  /** Both arms, pinned as `VarkaEmitterNarrowArithSuite` pins them, the native one first. */
  private static final List<Arm> ARMS = List.of(
      new Arm("the native arm", VarkaMatrixRuns.BASE.toBuilder().narrowLanes(true).build()),
      new Arm("the widened arm", VarkaMatrixRuns.BASE.toBuilder().narrowLanes(false).build()));

  private static final Type TINYINT = type("TINYINT", DataTypes.ByteType, "y");
  private static final Type SMALLINT = type("SMALLINT", DataTypes.ShortType, "s");
  private static final Type INT = type("INT", DataTypes.IntegerType, "i");
  private static final Type BIGINT = type("BIGINT", DataTypes.LongType, "l");
  private static final Type BOOLEAN = type("BOOLEAN", DataTypes.BooleanType, "b");
  private static final List<Type> TARGETS = List.of(TINYINT, SMALLINT, INT, BIGINT, BOOLEAN);

  private static final Type TIMESTAMP = type("TIMESTAMP", DataTypes.TimestampType, "ts");

  private static final AtomicInteger CLASS_COUNTER = new AtomicInteger();

  private static Type type(String sql, DataType spark, String column) {
    return new Type(sql, spark, VarkaSqlResolve.column(column, spark));
  }

  private static Expression cast(Expression child, Type to, Mode mode) {
    return new Cast(child, to.spark(), Option.empty(), mode.evalMode());
  }

  /** Whether the cast from {@code from} to {@code to} keeps fewer bits: the guarded kind. */
  private static boolean narrows(Type from, Type to) {
    return to.integral() && from.integral() && !to.range().contains(from.range());
  }

  /** Whether {@code reason} is a width the configuration cannot load a narrow column at. */
  private static boolean widthDecline(String reason) {
    return reason.contains("has no load at") || reason.contains("has no widening load at")
        || reason.contains("needs a baked");
  }

  /**
   * {@code expr} over {@code columns} compiled and emitted at {@code options}, or the reason it
   * declines.
   */
  private static Object compile(Expression expr, List<Attribute> columns,
      VarkaEmitOptions options) {
    NamedExpression entry = VarkaSqlResolve.named(expr, "c");
    var entries = CollectionConverters.asScala(List.of(entry)).toSeq();
    var cols = CollectionConverters.asScala(columns).toSeq();
    Optional<CompiledVarkaProjection> plan =
        VarkaExpressionCompiler.compile(entries, cols, options);
    if (plan.isEmpty()) {
      return VarkaExpressionCompiler.declines(entries, cols, options).values().stream()
          .findFirst().map(VarkaDecline::reason).orElse("declined with no reason");
    }
    CompiledVarkaProjection p = plan.get();
    String name = "org.apache.spark.sql.varka.execution.VarkaIntegralCast"
        + CLASS_COUNTER.incrementAndGet();
    byte[] bytes = VarkaLoopEmitter.emit(name, p.outputs(), p.inputOrdinals().size(),
        p.numLiterals(), null, null, options);
    var oracle = new VarkaSparkOracle(CollectionConverters.asScala(List.of(expr)).toSeq(),
        CollectionConverters.asScala(p.inputOrdinals().stream().map(columns::get).toList())
            .toSeq());
    int[] lits = p.literals().stream().mapToInt(Integer::intValue).toArray();
    long[] longLits = p.longLiterals().stream().mapToLong(Long::longValue).toArray();
    return new Kernel(name, bytes, p.outputs(), p.inputOrdinals().size(), lits, longLits,
        p.lane(options).bits() == Long.SIZE, oracle);
  }

  /** Spark's answers for one batch, as {@link VarkaKernelChecks} reads them. */
  private static SparkAnswers answers(VarkaSparkOracle oracle) {
    return new SparkAnswers() {
      @Override
      public VarkaKernelChecks.Answer answer(int output, long[] values, boolean[] isNull) {
        VarkaSparkOracle.Answer a = oracle.answer(output, row(values, isNull));
        if (a instanceof VarkaSparkOracle.Value v) {
          return new VarkaKernelChecks.Answer.Value(v.v());
        } else if (a instanceof VarkaSparkOracle.Raised r) {
          return new VarkaKernelChecks.Answer.Raised(r.e());
        }
        return new VarkaKernelChecks.Answer.Null();
      }

      @Override
      public String sql(int output) {
        return oracle.sql(output);
      }
    };
  }

  private static scala.collection.immutable.Seq<Option<Object>> row(long[] values,
      boolean[] isNull) {
    var row = new ArrayList<Option<Object>>();
    for (int c = 0; c < values.length; c++) {
      row.add(isNull[c] ? Option.empty() : Option.apply((Object) values[c]));
    }
    return CollectionConverters.asScala(row).toList();
  }

  /** Whether Spark raises on some row of {@code b}: the batch an ANSI kernel must decline. */
  private static boolean raises(Kernel k, LongBatch b) {
    var values = new long[k.numInputs()];
    var isNull = new boolean[k.numInputs()];
    for (int i = 0; i < b.length(); i++) {
      for (int c = 0; c < values.length; c++) {
        values[c] = b.data()[c][i];
        isNull[c] = b.nulls()[c][i];
      }
      if (k.oracle().answer(0, row(values, isNull)) instanceof VarkaSparkOracle.Raised) {
        return true;
      }
    }
    return false;
  }

  private static Batch intBatch(LongBatch b) {
    var data = new int[b.data().length][];
    for (int c = 0; c < data.length; c++) {
      data[c] = new int[b.length()];
      for (int i = 0; i < b.length(); i++) {
        data[c][i] = (int) b.data()[c][i];
      }
    }
    return new Batch(b.length(), b.nulls(), data, b.forceMasked());
  }

  /**
   * Runs {@code batches} on {@code k}: each is compared row by row with the reference and Spark
   * where the kernel answers, and must decline exactly where Spark raises on a row. Returns how
   * many batches were answered.
   */
  private static int runAll(Kernel k, List<LongBatch> batches, String where) {
    var loaded = VarkaEmitterFixtures.load(new VarkaEmitterFixtures.Emitted(k.name(),
        k.bytes()));
    int answered = 0;
    try {
      int n = 0;
      for (LongBatch b : batches) {
        String ctx = where + " batch " + n++ + " length " + b.length();
        boolean raises = raises(k, b);
        int status = k.longLane()
            ? VarkaKernelChecks.runLoadedLong(ctx, loaded.kernel(), k.roots(), k.numInputs(),
                k.longLits(), k.lits(), b, raises, answers(k.oracle()), CallHook.NONE)
            : VarkaKernelChecks.runLoadedNarrow(ctx, loaded.kernel(), k.roots(), k.numInputs(),
                k.lits(), intBatch(b), raises, answers(k.oracle()), CallHook.NONE);
        assertEquals(raises, status != 0, ctx + ": the kernel " + (status != 0 ? "declined"
            : "answered") + " a batch on which Spark " + (raises ? "raises" : "does not raise"));
        if (status == 0) {
          answered++;
        }
      }
    } finally {
      loaded.loader().release();
    }
    return answered;
  }

  /** One column of {@code values} with the rows {@code nulls} names null. */
  private static LongBatch column(long[] values, IntPredicate nulls) {
    var data = new long[][] {values.clone()};
    var isNull = new boolean[1][values.length];
    for (int i = 0; i < values.length; i++) {
      isNull[0][i] = nulls.test(i);
    }
    return new LongBatch(values.length, isNull, data, false);
  }

  private static long[] every(Type t) {
    VarkaTypes.IntegralRange r = t.range();
    var out = new long[(int) (r.max() - r.min() + 1)];
    for (int i = 0; i < out.length; i++) {
      out[i] = r.min() + i;
    }
    return out;
  }

  private static long[] within(long[] values, VarkaTypes.IntegralRange range) {
    return java.util.Arrays.stream(values)
        .filter(v -> v >= range.min() && v <= range.max()).toArray();
  }

  private static long[] prefix(long[] values, int length) {
    var out = new long[length];
    for (int i = 0; i < length; i++) {
      out[i] = values[(i * 37 + 11) % values.length];
    }
    return out;
  }

  /**
   * The batches a source's values run as: all of them dense and with every seventh row null,
   * and a ladder of short tails, so the dense and masked bodies and the epilogue each see them.
   */
  private static List<LongBatch> batches(long[] values) {
    var out = new ArrayList<LongBatch>();
    out.add(column(values, i -> false));
    out.add(column(values, i -> i % 7 == 3));
    for (int length : new int[] {1, 2, 3, 5, 7, 8, 9, 15, 16, 17, 31, 33, 63, 64, 65}) {
      out.add(column(prefix(values, length), i -> i % 5 == 1));
    }
    return out;
  }

  /**
   * One cast over every batch of {@code values} at one arm: a width the configuration cannot load
   * at cancels, and anything else must fuse and answer as Spark does, a {@code TRY} narrowing
   * every batch with a null where the value does not fit. Returns the cancellation, if any.
   */
  private static Optional<String> check(Type from, Type to, Mode mode, Arm arm, long[] values) {
    Expression expr = cast(from.column(), to, mode);
    String where = expr.sql() + " " + mode.name() + " on " + arm.name();
    Object compiled = compile(expr, List.of(from.column()), arm.options());
    if (compiled instanceof String reason) {
      if (widthDecline(reason)) {
        return Optional.of(where + ": " + reason);
      }
      fail(where + " declined: " + reason);
    }
    Kernel k = (Kernel) compiled;
    var all = batches(values);
    int answeredAll = runAll(k, all, where);
    if (mode == TRY && narrows(from, to)) {
      // A nulling guard never declines a batch: every one is answered, the out-of-range lanes null.
      assertEquals(all.size(), answeredAll, where + ": a TRY narrowing declined a batch");
    }
    if (mode == ANSI && narrows(from, to)) {
      // The batches above that hold an out-of-range value declined; the in-range values answer.
      int answered = runAll(k, batches(within(values, to.range())), where + " in range");
      assertTrue(answered > 0, where + ": no in-range batch was answered");
    }
    return Optional.empty();
  }

  // -------------------------------------------------------------------------------------------
  // The narrow sources, exhausted
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("every TINYINT value casts to each integral type and BOOLEAN in the three modes, "
      + "both arms")
  public void everyTinyIntValueCasts() {
    exhaust(TINYINT);
  }

  @Test
  @DisplayName("every SMALLINT value casts to each integral type and BOOLEAN in the three modes, "
      + "both arms")
  public void everySmallIntValueCasts() {
    exhaust(SMALLINT);
  }

  private static void exhaust(Type from) {
    long[] values = every(from);
    var cancelled = new ArrayList<String>();
    for (Type to : TARGETS) {
      if (to.equals(from)) {
        continue;
      }
      for (Mode mode : MODES) {
        for (Arm arm : ARMS) {
          check(from, to, mode, arm, values).ifPresent(cancelled::add);
        }
      }
    }
    assumeTrue(cancelled.isEmpty(), "this configuration cannot load a narrow column at the long "
        + "width, so the compiler declines these and the row engine answers them: " + cancelled);
  }

  @Test
  @DisplayName("BOOLEAN casts to each integral type in the three modes on both arms, both data "
      + "bits under a null, at every length to 129")
  public void booleanCastsToEachIntegralType() {
    var cancelled = new ArrayList<String>();
    var batches = new ArrayList<LongBatch>();
    for (int length = 1; length <= 129; length++) {
      var values = new long[length];
      for (int i = 0; i < length; i++) {
        values[i] = (i * 5 + length) % 3 == 0 ? 0 : 1;
      }
      // A null on every third row: the harness alternates the data bit under a null, so both
      // null states are met, beside both valid ones.
      batches.add(column(values, i -> i % 3 == 2));
    }
    for (Type to : List.of(TINYINT, SMALLINT, INT, BIGINT)) {
      for (Mode mode : MODES) {
        for (Arm arm : ARMS) {
          Expression expr = cast(BOOLEAN.column(), to, mode);
          String where = expr.sql() + " " + mode.name() + " on " + arm.name();
          Object compiled = compile(expr, List.of(BOOLEAN.column()), arm.options());
          if (compiled instanceof String reason) {
            if (widthDecline(reason)) {
              cancelled.add(where + ": " + reason);
              continue;
            }
            fail(where + " declined: " + reason);
          }
          assertEquals(batches.size(), runAll((Kernel) compiled, batches, where), where);
        }
      }
    }
    assumeTrue(cancelled.isEmpty(), "declined by width: " + cancelled);
  }

  // -------------------------------------------------------------------------------------------
  // The named cases of the wider sources
  // -------------------------------------------------------------------------------------------

  /** `VARKA-332.md` 3.4's values, each source's in its own range, every one beside a null. */
  private static long[] named(Type from) {
    long[] all = {127, 128, -128, -129, 32767, 32768, -32768, -32769, 0, 1, -1,
        Integer.MAX_VALUE, Integer.MIN_VALUE, 1L << 31, -(1L << 31) - 1, Long.MIN_VALUE,
        Long.MAX_VALUE};
    return within(all, from.range());
  }

  @Test
  @DisplayName("the named boundary values cast from SMALLINT, INT and BIGINT to each narrower "
      + "type and BOOLEAN in the three modes, each beside a null")
  public void namedBoundaryValuesCast() {
    var cancelled = new ArrayList<String>();
    for (Type from : List.of(SMALLINT, INT, BIGINT)) {
      for (Type to : TARGETS) {
        if (to.equals(from) || (to.integral() && !narrows(from, to))) {
          continue;
        }
        for (Mode mode : MODES) {
          for (Arm arm : ARMS) {
            Expression expr = cast(from.column(), to, mode);
            String where = expr.sql() + " " + mode.name() + " on " + arm.name();
            Object compiled = compile(expr, List.of(from.column()), arm.options());
            if (compiled instanceof String reason) {
              if (widthDecline(reason)) {
                cancelled.add(where + ": " + reason);
                continue;
              }
              fail(where + " declined: " + reason);
            }
            var batches = new ArrayList<LongBatch>();
            for (long v : named(from)) {
              // The value beside a null, then alone at a length that reaches the dense body.
              batches.add(column(new long[] {v, v, v}, i -> i == 1));
              long[] many = new long[65];
              java.util.Arrays.fill(many, v);
              batches.add(column(many, i -> false));
            }
            runAll((Kernel) compiled, batches, where);
          }
        }
      }
    }
    assumeTrue(cancelled.isEmpty(), "declined by width: " + cancelled);
  }

  @Test
  @DisplayName("each integral type casts to TIMESTAMP as its seconds in microseconds in the three "
      + "modes on both arms, a BIGINT past a long of them saturating; no batch is declined")
  public void integralCastsToTimestamp() {
    long most = Long.MAX_VALUE / DateTimeConstants.MICROS_PER_SECOND;
    long[] seconds = {0, 1, -1, 1_704_067_200L, most - 1, most, most + 1, -most + 1, -most,
        -most - 1, 2 * most, -2 * most, Long.MAX_VALUE - 1, Long.MIN_VALUE + 1};
    var cancelled = new ArrayList<String>();
    for (Type from : List.of(TINYINT, SMALLINT, INT, BIGINT)) {
      long[] values = from.equals(INT) ? named(INT) : from.equals(BIGINT)
          ? LongStream.concat(Arrays.stream(named(BIGINT)), Arrays.stream(seconds)).toArray()
          : every(from);
      for (Mode mode : MODES) {
        for (Arm arm : ARMS) {
          for (int lanes : new int[] {0, 2, 8}) {
            Arm at = lanes == 0 ? arm : new Arm(arm.name() + " at " + lanes + " long lanes",
                arm.options().toBuilder().lanesOverride(lanes).build());
            // runAll holds a batch to Spark: it declines only where Spark raises, which is never.
            check(from, TIMESTAMP, mode, at, values).ifPresent(cancelled::add);
          }
        }
      }
    }
    assumeTrue(cancelled.isEmpty(), "declined by width: " + cancelled);
  }

  // -------------------------------------------------------------------------------------------
  // The narrow load and store at the long width (`VARKA-332.md` 2.5)
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("a narrow column widened to BIGINT and a BIGINT narrowed to a narrow type answer "
      + "at every baked long width, the load read row by row where the width has no species")
  public void narrowLoadAndStoreAtTheLongWidth() {
    for (int lanes : new int[] {2, 4, 8}) {
      VarkaEmitOptions options = VarkaMatrixRuns.BASE.toBuilder().lanesOverride(lanes).build();
      if (Lane.emitLanes(options, Lane.LONG) != lanes) {
        continue;
      }
      for (Type narrow : List.of(TINYINT, SMALLINT)) {
        VarkaVectorIR widen = new WidenLane(new ColumnRef(0, VarkaTypes.lane(narrow.spark())
            .orElseThrow()), LaneType.LONG);
        // The load is served at every baked width: the species of twice the long lanes where the
        // width has one, and the rows read one at a time where it has not (VARKA-575).
        assertTrue(VarkaKernelPlan.refusalOf(List.of(widen), options).isEmpty(),
            narrow.sql() + " at " + lanes + " long lanes");
        // The store needs no load: a long value narrowed at its root is served at every width.
        VarkaVectorIR store = new NarrowLane(new ColumnRef(0, LaneType.LONG),
            VarkaTypes.lane(narrow.spark()).orElseThrow());
        assertTrue(VarkaKernelPlan.refusalOf(List.of(store), options).isEmpty(),
            narrow.sql() + " store at " + lanes + " long lanes");
        String at = " at " + lanes + " long lanes";
        Object up = compile(cast(narrow.column(), BIGINT, LEGACY), List.of(narrow.column()),
            options);
        runAll((Kernel) up, batches(every(narrow)), narrow.sql() + " to BIGINT" + at);
        // The load feeding a long-lane pick beside a bigint column.
        List<Attribute> pickColumns = List.of(narrow.column(), BIGINT.column());
        Expression sum = new Greatest(CollectionConverters.asScala(List.<Expression>of(
            cast(narrow.column(), BIGINT, LEGACY), BIGINT.column())).toSeq());
        Kernel k = (Kernel) compile(sum, pickColumns, options);
        long[] pickValues = every(narrow);
        var pickData = new long[][] {pickValues, prefix(new long[] {0, 1, -1, Long.MAX_VALUE,
            Long.MIN_VALUE, 1L << 40}, pickValues.length)};
        var pickNull = new boolean[2][pickValues.length];
        for (int i = 0; i < pickValues.length; i++) {
          pickNull[0][i] = i % 11 == 4;
          pickNull[1][i] = i % 13 == 6;
        }
        runAll(k, List.of(new LongBatch(pickValues.length, pickNull, pickData, false)),
            sum.sql() + at);
        for (Mode mode : List.of(LEGACY, ANSI)) {
          Object down = compile(cast(BIGINT.column(), narrow, mode), List.of(BIGINT.column()),
              options);
          long[] values = {0, 1, -1, 127, 128, -129, 32767, 32768, -32769, Long.MAX_VALUE,
              Long.MIN_VALUE, 255, 65535, 1L << 40};
          var batches = batches(values);
          runAll((Kernel) down, batches, "BIGINT to " + narrow.sql() + " " + mode.name() + at);
          // Away from a store: L2I and the wrap at the int lane, read by a widening back to the
          // long lane, and by a comparison with a narrow column, which is loaded at the long
          // width when the width has the load.
          Expression back = cast(cast(BIGINT.column(), narrow, mode), BIGINT, LEGACY);
          runAll((Kernel) compile(back, List.of(BIGINT.column()), options), batches,
              back.sql() + " " + mode.name() + at);
          Expression equal = new EqualTo(cast(BIGINT.column(), narrow, mode), narrow.column());
          List<Attribute> two = List.of(BIGINT.column(), narrow.column());
          Object compared = compile(equal, two, options);
          var data = new long[][] {values, prefix(new long[] {0, 1, -1, 127, -128, 32767,
              -32768}, values.length)};
          var isNull = new boolean[2][values.length];
          isNull[1][3] = true;
          runAll((Kernel) compared, List.of(new LongBatch(values.length, isNull, data, false)),
              equal.sql() + " " + mode.name() + at);
        }
      }
    }
  }

  @Test
  @DisplayName("an INT narrowed to a narrow type inside a BIGINT kernel answers as Spark does at "
      + "every baked long width and with no lane count baked")
  public void intNarrowedInsideALongKernel() {
    // The narrowing away from a store at the long width (`VARKA-332.md` 2.5): the int value is
    // loaded into the low half of the int species, wrapped there by the shift pair, and read by a
    // widening back to the long lane or, through one, by a comparison with a bigint column.
    long[] ints = {0, 1, -1, 127, 128, -128, -129, 255, 32767, 32768, -32768, -32769, 65535,
        Integer.MAX_VALUE, Integer.MIN_VALUE};
    long[] longs = {0, 1, -1, 127, -128, 128, 32767, -32768, Long.MAX_VALUE, Long.MIN_VALUE};
    // Each baked long width this JVM serves, and the unbaked form: no lane count, so the mixed
    // kernel reads the preferred species and masks its int stores throughout.
    List<VarkaEmitOptions> arms = new ArrayList<>();
    for (int lanes : new int[] {2, 4, 8}) {
      VarkaEmitOptions options = VarkaMatrixRuns.BASE.toBuilder().lanesOverride(lanes).build();
      if (Lane.emitLanes(options, Lane.LONG) == lanes) {
        arms.add(options);
      }
    }
    int baked = arms.size();
    // Every JVM serves two or four long lanes; only a configuration that bakes none runs none.
    assertTrue(baked > 0 || !VarkaMatrixRuns.BASE.validityByWidth(), "no baked long width ran");
    arms.add(VarkaMatrixRuns.BASE.toBuilder().validityByWidth(false).build());
    for (VarkaEmitOptions options : arms) {
      int lanes = Lane.emitLanes(options, Lane.LONG);
      String at = lanes == 0 ? " with no lane count baked" : " at " + lanes + " long lanes";
      for (Type narrow : List.of(TINYINT, SMALLINT)) {
        for (Mode mode : List.of(LEGACY, ANSI)) {
          Expression back = cast(cast(INT.column(), narrow, mode), BIGINT, LEGACY);
          Object up = compile(back, List.of(INT.column()), options);
          assertTrue(up instanceof Kernel, back.sql() + " " + mode.name() + at + ": " + up);
          Expression less = new LessThan(back, BIGINT.column());
          Object compared = compile(less, List.of(INT.column(), BIGINT.column()), options);
          assertTrue(compared instanceof Kernel,
              less.sql() + " " + mode.name() + at + ": " + compared);
          // Under ANSI a batch holding an int outside the target declines, so the values inside
          // it run too and are answered.
          List<long[]> sources = mode == LEGACY ? List.of(ints)
              : List.of(ints, within(ints, narrow.range()));
          for (long[] src : sources) {
            String where = mode.name() + " over " + src.length + " ints" + at;
            runAll((Kernel) up, batches(src), back.sql() + " " + where);
            int rows = src.length * longs.length;
            var data = new long[2][rows];
            var isNull = new boolean[2][rows];
            for (int r = 0; r < rows; r++) {
              data[0][r] = src[r % src.length];
              data[1][r] = longs[r / src.length];
              isNull[0][r] = r % 17 == 5;
              isNull[1][r] = r % 19 == 7;
            }
            runAll((Kernel) compared, List.of(new LongBatch(rows, isNull, data, false),
                new LongBatch(rows, isNull, data, true)), less.sql() + " " + where);
          }
        }
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // TIME to each integral type (`m9/PLAN.md` 2.7)
  // -------------------------------------------------------------------------------------------

  private static final long SECOND = DateTimeConstants.NANOS_PER_SECOND;

  private static final Type TIME = type("TIME(9)", new TimeType(9), "tm");

  /**
   * Midnight and the last nanosecond of the day with their neighbours, the last nanosecond of the
   * last second a TINYINT and a SMALLINT hold and the first of the next, and a spread.
   */
  private static long[] times() {
    var out = new TreeSet<Long>(List.of(0L, 1L, SECOND - 1, SECOND,
        DateTimeConstants.NANOS_PER_DAY - 2, DateTimeConstants.NANOS_PER_DAY - 1));
    for (long seconds : new long[] {Byte.MAX_VALUE, Short.MAX_VALUE}) {
      out.addAll(List.of(seconds * SECOND, (seconds + 1) * SECOND - 1, (seconds + 1) * SECOND,
          (seconds + 1) * SECOND + 1));
    }
    var rnd = new java.util.Random(659);
    for (int n = 0; n < 300; n++) {
      out.add(rnd.nextLong(DateTimeConstants.NANOS_PER_DAY));
    }
    return out.stream().mapToLong(Long::longValue).toArray();
  }

  /** {@link #ARMS}, and the native arm again at two long lanes and at eight. */
  private static List<Arm> timeArms() {
    var out = new ArrayList<Arm>(ARMS);
    for (int lanes : new int[] {2, 8}) {
      out.add(new Arm(lanes + " long lanes",
          VarkaMatrixRuns.BASE.toBuilder().lanesOverride(lanes).build()));
    }
    return out;
  }

  @Test
  @DisplayName("a TIME casts to each integral type as Spark does in the three modes on both arms: "
      + "the whole seconds, a byte or a short past its range raising in ANSI and null otherwise")
  public void timeToIntegralCasts() {
    long[] values = times();
    var cancelled = new ArrayList<String>();
    for (Type to : List.of(TINYINT, SMALLINT, INT, BIGINT)) {
      for (Mode mode : MODES) {
        for (Arm arm : timeArms()) {
          Expression expr = cast(TIME.column(), to, mode);
          String where = expr.sql() + " " + mode.name() + " on " + arm.name();
          Object compiled = compile(expr, List.of(TIME.column()), arm.options());
          if (compiled instanceof String reason) {
            if (widthDecline(reason)) {
              cancelled.add(where + ": " + reason);
              continue;
            }
            fail(where + " declined: " + reason);
          }
          Kernel k = (Kernel) compiled;
          var all = batches(values);
          // A batch with no live row, over times that are out of a narrow type's range.
          all.add(column(prefix(values, 65), i -> true));
          int answered = runAll(k, all, where);
          if (mode != ANSI || to.range().max() >= 86_399) {
            assertEquals(all.size(), answered, where + ": a batch declined, and no row can raise");
          } else {
            var inRange = batches(Arrays.stream(values)
                .filter(v -> v / SECOND <= to.range().max()).toArray());
            assertEquals(inRange.size(), runAll(k, inRange, where + " in range"),
                where + ": a batch in range declined");
          }
        }
      }
    }
    assumeTrue(cancelled.isEmpty(), "declined by width: " + cancelled);
  }

  // -------------------------------------------------------------------------------------------
  // The casts between an integral type and an interval (`VARKA-332.md` 10.4)
  // -------------------------------------------------------------------------------------------

  /** Every year-month interval type and every day-time one, each a source and a target. */
  private static final List<Type> INTERVALS = intervals();

  private static List<Type> intervals() {
    var out = new ArrayList<Type>();
    for (byte start = 0; start <= 1; start++) {
      for (byte end = start; end <= 1; end++) {
        out.add(type("ym", new YearMonthIntervalType(start, end), "ym" + start + end));
      }
    }
    for (byte start = 0; start <= 3; start++) {
      for (byte end = start; end <= 3; end++) {
        out.add(type("dt", new DayTimeIntervalType(start, end), "dt" + start + end));
      }
    }
    return List.copyOf(out);
  }

  /** The units a cast with an interval multiplies or divides by: months, then microseconds. */
  private static final long[] UNITS = {12, DateTimeConstants.MICROS_PER_DAY,
      DateTimeConstants.MICROS_PER_HOUR, DateTimeConstants.MICROS_PER_MINUTE,
      DateTimeConstants.MICROS_PER_SECOND};

  /**
   * The values of {@code from} around every bound a cast of it meets, both signs: each integral
   * type's ends times each unit, one either side; the largest count each unit multiplies without
   * overflow, and the next; the lane's ends; and a spread of every bit length. A narrow source is
   * every value. A day-time interval below a DAY end stays under the division's {@code 2^52}
   * microsecond guard, past which the batch declines in every mode (held by
   * `VarkaEmitterIntervalCastSuite`).
   */
  private static long[] intervalCastValues(Type from) {
    if (from.integral() && VarkaTypes.lane(from.spark()).orElseThrow().isNarrow()) {
      return every(from);
    }
    LaneType lane = VarkaTypes.lane(from.spark()).orElseThrow();
    VarkaTypes.IntegralRange r = VarkaTypes.integralRange(lane);
    var magnitudes = new java.util.TreeSet<Long>();
    for (long b : new long[] {0, 1, 127, 128, 32767, 32768, Integer.MAX_VALUE,
        1L + Integer.MAX_VALUE}) {
      magnitudes.add(b);
      for (long u : UNITS) {
        if (b <= Long.MAX_VALUE / u - 1) {
          long m = b * u;
          magnitudes.addAll(List.of(m - 1, m, m + 1, m + u - 1));
        }
      }
    }
    for (long u : UNITS) {
      long top = (u == 12 ? Integer.MAX_VALUE : Long.MAX_VALUE) / u;
      magnitudes.addAll(List.of(top, top + 1));
    }
    var rnd = new java.util.Random(332);
    for (int n = 0; n < 200; n++) {
      magnitudes.add(rnd.nextLong() >>> (1 + rnd.nextInt(63)));
    }
    boolean subDay = from.spark() instanceof DayTimeIntervalType dt
        && dt.endField() != DayTimeIntervalType.DAY();
    long hi = subDay ? VarkaDivisionNodes.ConstDivide.EXACT_DIVIDEND_BOUND - 1 : r.max();
    long lo = subDay ? -hi : r.min();
    var out = new java.util.TreeSet<Long>(List.of(lo, lo + 1, hi));
    for (long m : magnitudes) {
      out.add(m);
      out.add(-m);
    }
    return out.stream().filter(v -> lo <= v && v <= hi).mapToLong(Long::longValue).toArray();
  }

  /**
   * One cast with an interval over {@code values} at one arm. Spark raises it in every mode but
   * TRY, so a batch holding a value it raises on must decline and every other must answer:
   * {@code runAll} holds both over the values together, and the values Spark answers then run
   * alone, every batch answered and compared. Under TRY every batch answers.
   */
  private static Optional<String> checkInterval(Type from, Type to, Mode mode, Arm arm,
      long[] values) {
    Expression expr = cast(from.column(), to, mode);
    String where = expr.sql() + " " + mode.name() + " on " + arm.name();
    Object compiled = compile(expr, List.of(from.column()), arm.options());
    if (compiled instanceof String reason) {
      if (widthDecline(reason)) {
        return Optional.of(where + ": " + reason);
      }
      fail(where + " declined: " + reason);
    }
    Kernel k = (Kernel) compiled;
    var all = batches(values);
    int answeredAll = runAll(k, all, where);
    if (mode == TRY) {
      assertEquals(all.size(), answeredAll, where + ": a TRY cast declined a batch");
    }
    long[] answeredBySpark = java.util.Arrays.stream(values).filter(v ->
        !(k.oracle().answer(0, row(new long[] {v}, new boolean[] {false}))
            instanceof VarkaSparkOracle.Raised)).toArray();
    assertTrue(answeredBySpark.length > 0, where + ": Spark raises on every value");
    var inRange = batches(answeredBySpark);
    assertEquals(inRange.size(), runAll(k, inRange, where + " where Spark answers"),
        where + ": a batch Spark answers declined");
    return Optional.empty();
  }

  @Test
  @DisplayName("each integral type casts to each year-month and day-time interval, and each "
      + "interval to each integral type, as Spark does in the three modes on both arms")
  public void integralIntervalCasts() {
    var cancelled = new ArrayList<String>();
    for (Type integral : List.of(TINYINT, SMALLINT, INT, BIGINT)) {
      long[] integralValues = intervalCastValues(integral);
      for (Type interval : INTERVALS) {
        long[] intervalValues = intervalCastValues(interval);
        for (Mode mode : MODES) {
          for (Arm arm : ARMS) {
            checkInterval(integral, interval, mode, arm, integralValues)
                .ifPresent(cancelled::add);
            checkInterval(interval, integral, mode, arm, intervalValues)
                .ifPresent(cancelled::add);
          }
        }
      }
    }
    assumeTrue(cancelled.isEmpty(), "declined by width: " + cancelled);
  }

  // -------------------------------------------------------------------------------------------
  // The 32-bit sources, exhausted (opt-in)
  // -------------------------------------------------------------------------------------------

  /** The sweeps' interval targets; a target's column is never read. */
  private static final Type TO_YEAR = type("INTERVAL YEAR", new YearMonthIntervalType(
      YearMonthIntervalType.YEAR(), YearMonthIntervalType.YEAR()), "swty");
  private static final Type TO_DAY = type("INTERVAL DAY", new DayTimeIntervalType(
      DayTimeIntervalType.DAY(), DayTimeIntervalType.DAY()), "swtd");
  private static final Type TO_HOUR = type("INTERVAL HOUR", new DayTimeIntervalType(
      DayTimeIntervalType.HOUR(), DayTimeIntervalType.HOUR()), "swth");
  private static final Type TO_MINUTE = type("INTERVAL MINUTE", new DayTimeIntervalType(
      DayTimeIntervalType.MINUTE(), DayTimeIntervalType.MINUTE()), "swtm");
  private static final Type TO_SECOND = type("INTERVAL SECOND", new DayTimeIntervalType(
      DayTimeIntervalType.SECOND(), DayTimeIntervalType.SECOND()), "swts");

  /** The sweeps' year-month sources: a column of month counts, each an int. */
  private static final Type YEARS = type("INTERVAL YEAR", new YearMonthIntervalType(
      YearMonthIntervalType.YEAR(), YearMonthIntervalType.YEAR()), "swfy");
  private static final Type MONTHS = type("INTERVAL MONTH", new YearMonthIntervalType(
      YearMonthIntervalType.MONTH(), YearMonthIntervalType.MONTH()), "swfm");

  /**
   * One sweep: a cast tree over every value of a 32-bit source. Spark raises on a valid row
   * exactly when its value is outside {@code [lo, hi]}; a sweep whose interval is the whole int
   * range is unguarded.
   */
  private record Sweep(Type from, Type to, Mode mode, long lo, long hi) {
    String name() {
      return "every " + from.sql() + " value casts to " + to.sql() + " in " + mode.name();
    }

    boolean raises(long v) {
      return v < lo || v > hi;
    }

    boolean guarded() {
      return lo > Integer.MIN_VALUE || hi < Integer.MAX_VALUE;
    }

    @Override
    public String toString() {
      return name();
    }
  }

  private static final List<Sweep> SWEEPS = sweeps();

  private static List<Sweep> sweeps() {
    long all = Integer.MIN_VALUE;
    long top = Integer.MAX_VALUE;
    return List.of(
        new Sweep(INT, TINYINT, LEGACY, all, top), new Sweep(INT, TINYINT, ANSI, -128, 127),
        new Sweep(INT, TINYINT, TRY, all, top),
        new Sweep(INT, SMALLINT, LEGACY, all, top), new Sweep(INT, SMALLINT, ANSI, -32768, 32767),
        new Sweep(INT, SMALLINT, TRY, all, top),
        new Sweep(INT, BOOLEAN, LEGACY, all, top),
        new Sweep(INT, TO_YEAR, ANSI, -178956970, 178956970),
        new Sweep(INT, TO_YEAR, TRY, all, top),
        new Sweep(INT, TO_DAY, ANSI, -106751991, 106751991), new Sweep(INT, TO_DAY, TRY, all, top),
        new Sweep(INT, TO_HOUR, LEGACY, all, top), new Sweep(INT, TO_MINUTE, LEGACY, all, top),
        new Sweep(INT, TO_SECOND, LEGACY, all, top),
        new Sweep(YEARS, TINYINT, ANSI, -1547, 1535), new Sweep(YEARS, TINYINT, TRY, all, top),
        new Sweep(YEARS, SMALLINT, ANSI, -393227, 393215),
        new Sweep(YEARS, SMALLINT, TRY, all, top),
        new Sweep(MONTHS, TINYINT, ANSI, -128, 127), new Sweep(MONTHS, TINYINT, TRY, all, top),
        new Sweep(MONTHS, SMALLINT, ANSI, -32768, 32767),
        new Sweep(MONTHS, SMALLINT, TRY, all, top),
        new Sweep(YEARS, BIGINT, LEGACY, all, top), new Sweep(MONTHS, BIGINT, LEGACY, all, top));
  }

  private static final int SWEEP_ROWS = 1 << 16;
  private static final int SWEEP_BATCHES = 1 << 16;

  /** The default run's sample is every 2^12th batch of a pass: 16 of the 2^16 main-pass batches. */
  private static final int SAMPLE_SHIFT = 12;
  private static final int SAMPLE_EVERY = 1 << SAMPLE_SHIFT;

  /** Spark checks every 16384th batch of a sample (and its second, a masked one), and of a full. */
  private static final int SAMPLE_SPARK_EVERY = 16384;

  /** Spark checks every 256th batch of a full sweep. */
  private static final int FULL_SPARK_EVERY = 256;

  /** {@code length} consecutive values from {@code start}; every seventh row null if masked. */
  private static LongBatch consecutive(long start, int length, boolean masked) {
    var data = new long[1][length];
    var nulls = new boolean[1][length];
    for (int i = 0; i < length; i++) {
      data[0][i] = start + i;
      nulls[0][i] = masked && i % 7 == 3;
    }
    return new LongBatch(length, nulls, data, false);
  }

  /**
   * Whether batch {@code k} carries null rows. A full sweep alternates every run of 256 batches.
   * A sample takes every {@link #SAMPLE_EVERY}th batch, all of which lie in even runs of 256, so
   * it alternates every run of {@code SAMPLE_EVERY}: its batches 0, 4096, 8192... are dense,
   * masked, dense... The end batches and the last one take whichever side their own index gives.
   */
  private static boolean maskedBatch(int k, boolean full) {
    return ((k >> (full ? 8 : SAMPLE_SHIFT)) & 1) == 1;
  }

  /**
   * Whether in-range batch {@code j} carries null rows. A full sweep alternates as the main pass
   * does. A sample runs batch 0 and the last, and most sweeps' in-range pass is shorter than
   * {@link #SAMPLE_EVERY}, so it keeps the first dense and masks every other batch.
   */
  private static boolean maskedInRange(int j, boolean full) {
    return full ? maskedBatch(j, true) : j > 0;
  }

  /** Batch {@code k} of the main pass: 2^16 ints from MIN_VALUE + k * 2^16; see maskedBatch. */
  private static LongBatch sweepBatch(int k, boolean full) {
    return consecutive(Integer.MIN_VALUE + (long) k * SWEEP_ROWS, SWEEP_ROWS,
        maskedBatch(k, full));
  }

  /**
   * The batches of a guarded sweep's in-range pass, 0 for an unguarded one. The main pass's
   * batches are aligned to 2^16, so under ANSI a narrowing's in-range values share each batch
   * with values Spark raises on and are never answered there; this pass answers them.
   */
  private static int inRangeBatches(Sweep s) {
    return s.guarded() ? (int) ((s.hi() - s.lo()) / SWEEP_ROWS + 1) : 0;
  }

  /** Batch {@code j} of the in-range pass: up to 2^16 values from lo + j * 2^16, to hi. */
  private static LongBatch inRangeBatch(Sweep s, int j, boolean full) {
    long start = s.lo() + (long) j * SWEEP_ROWS;
    return consecutive(start, (int) Math.min(SWEEP_ROWS, s.hi() - start + 1),
        maskedInRange(j, full));
  }

  /** The main-pass batches that hold lo - 1, lo, hi or hi + 1, where those are ints. */
  private static Set<Integer> endBatches(Sweep s) {
    var ks = new TreeSet<Integer>();
    for (long v : new long[] {s.lo() - 1, s.lo(), s.hi(), s.hi() + 1}) {
      if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) {
        ks.add((int) ((v - Integer.MIN_VALUE) / SWEEP_ROWS));
      }
    }
    return ks;
  }

  /**
   * One batch of {@code s} through the loaded kernel, compared row by row with the reference,
   * and with Spark when {@code spark}. It must decline when a valid row holds a value Spark
   * raises on, and answer when no row holds one; a batch where only a null row does may do
   * either (the guard reads stored slots, `VARKA-332.md` 10.3). Returns the kernel's status.
   */
  private static int sweepOne(Sweep s, Kernel k, VarkaEmitterFixtures.Loaded loaded,
      LongBatch batch, String where, boolean spark) {
    boolean must = false;
    boolean may = false;
    for (int i = 0; i < batch.length(); i++) {
      boolean out = s.raises(batch.data()[0][i]);
      may |= out;
      must |= out && !batch.nulls()[0][i];
    }
    String ctx = s.name() + " " + where;
    SparkAnswers answers = spark ? answers(k.oracle()) : null;
    int status = k.longLane()
        ? VarkaKernelChecks.runLoadedLong(ctx, loaded.kernel(), k.roots(), k.numInputs(),
            k.longLits(), k.lits(), batch, may, answers, CallHook.NONE)
        : VarkaKernelChecks.runLoadedNarrow(ctx, loaded.kernel(), k.roots(), k.numInputs(),
            k.lits(), intBatch(batch), may, answers, CallHook.NONE);
    if (must) {
      assertTrue(status != 0, ctx + ": answered a batch holding a value Spark raises on");
    }
    return status;
  }

  /**
   * Runs {@code s} at the native arm, every batch when {@code full}, else the sample: every
   * {@link #SAMPLE_EVERY}th main-pass batch, the last one and the end batches, and every
   * {@link #SAMPLE_EVERY}th in-range batch with the first and the last. Spark checks the end
   * batches, the in-range pass's first and last, and every {@link #FULL_SPARK_EVERY}th main-pass
   * and in-range batch of a full sweep, or the main-pass batches of a sample that are multiples
   * of {@link #SAMPLE_SPARK_EVERY} and the first masked one. Prints one line.
   */
  private static void sweep(Sweep s, boolean full) {
    Object compiled = compile(cast(s.from().column(), s.to(), s.mode()),
        List.of(s.from().column()), ARMS.get(0).options());
    if (compiled instanceof String reason) {
      // A configuration that cannot load the column at its width cancels, as this class's
      // other tests do; any other decline is a failure.
      assumeTrue(!widthDecline(reason), s.name() + ": " + reason);
      fail(s.name() + " declined: " + reason);
    }
    Kernel k = (Kernel) compiled;
    Set<Integer> ends = endBatches(s);
        var loaded = VarkaEmitterFixtures.load(new VarkaEmitterFixtures.Emitted(k.name(),
        k.bytes()));
    long started = System.nanoTime();
    long sparkBefore = VarkaKernelChecks.SPARK_COMPARISONS.get();
    int run = 0;
    int answered = 0;
    int inRange = 0;
    try {
      for (int b = 0; b < SWEEP_BATCHES; b++) {
        boolean end = ends.contains(b);
        if (!full && b % SAMPLE_EVERY != 0 && !end && b != SWEEP_BATCHES - 1) {
          continue;
        }
        boolean spark = end || (full ? b % FULL_SPARK_EVERY == 0
            : b % SAMPLE_SPARK_EVERY == 0 || b == SAMPLE_EVERY);
        int status = sweepOne(s, k, loaded, sweepBatch(b, full), "batch " + b, spark);
        run++;
        answered += status == 0 ? 1 : 0;
      }
      int last = inRangeBatches(s) - 1;
      for (int j = 0; j <= last; j++) {
        boolean edge = j == 0 || j == last;
        if (!full && j % SAMPLE_EVERY != 0 && !edge) {
          continue;
        }
        boolean spark = edge || (full && j % FULL_SPARK_EVERY == 0);
        sweepOne(s, k, loaded, inRangeBatch(s, j, full), "in-range batch " + j, spark);
        inRange++;
      }
    } finally {
      loaded.loader().release();
    }
    long seconds = (System.nanoTime() - started) / 1_000_000_000L;
    long rows = VarkaKernelChecks.SPARK_COMPARISONS.get() - sparkBefore;
    // Printed rather than logged: an own-JVM class's child prints to the parent's output.
    System.out.println(s.name() + ": " + run + " batches, " + answered + " answered, "
        + inRange + " in-range batches, in " + seconds + " s, " + rows
        + " rows held to Spark");
  }

  /** Whether {@code -Dvarka.sweep.filter} is unset or holds a text {@code name} contains. */
  private static boolean selected(String name) {
    String filters = System.getProperty("varka.sweep.filter");
    return filters == null || Arrays.stream(filters.split(",")).anyMatch(name::contains);
  }

  /** The opt-in sweep named {@code name}, over every value of its source. */
  private static void sweepAll(String name) {
    assumeTrue("true".equals(System.getProperty("varka.sweep")),
        "set -Dvarka.sweep=true to sweep every value of the source");
    assumeTrue(selected(name), "-Dvarka.sweep.filter does not name '" + name + "'");
    Sweep s = SWEEPS.stream().filter(w -> w.name().equals(name)).findFirst()
        .orElseThrow(() -> new AssertionError("no sweep is named '" + name + "'"));
    sweep(s, true);
  }

  static Stream<Sweep> sweepCases() {
    return SWEEPS.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sweepCases")
  @DisplayName("a sample of every 4096th batch:")
  public void sample(Sweep s) {
    sweep(s, false);
  }

  @Test
  @DisplayName("each sweep has one full-sweep test, named by the sweep")
  public void eachSweepHasOneFullSweepTest() {
    String tail = ", all 2^32 (opt-in: -Dvarka.sweep=true)";
    List<String> tests = Arrays.stream(VarkaEmitterIntegralCastSuite.class.getDeclaredMethods())
        .map(m -> m.getAnnotation(DisplayName.class))
        .filter(d -> d != null && d.value().endsWith(tail))
        .map(d -> d.value().substring(0, d.value().length() - tail.length()))
        .sorted().toList();
    List<String> names = SWEEPS.stream().map(Sweep::name).sorted().toList();
    assertEquals(names, tests);
  }

  // The 2^32 sweeps stay one method each: dev/varka_sweeps.py's shards select an opt-in test by
  // the display name in the source, which a template's generated names are not.


  @Test
  @DisplayName("every INT value casts to TINYINT in LEGACY, all 2^32 (opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToTinyintInLegacyAll() {
    sweepAll("every INT value casts to TINYINT in LEGACY");
  }

  @Test
  @DisplayName("every INT value casts to TINYINT in ANSI, all 2^32 (opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToTinyintInAnsiAll() {
    sweepAll("every INT value casts to TINYINT in ANSI");
  }

  @Test
  @DisplayName("every INT value casts to TINYINT in TRY, all 2^32 (opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToTinyintInTryAll() {
    sweepAll("every INT value casts to TINYINT in TRY");
  }

  @Test
  @DisplayName("every INT value casts to SMALLINT in LEGACY, all 2^32 (opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToSmallintInLegacyAll() {
    sweepAll("every INT value casts to SMALLINT in LEGACY");
  }

  @Test
  @DisplayName("every INT value casts to SMALLINT in ANSI, all 2^32 (opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToSmallintInAnsiAll() {
    sweepAll("every INT value casts to SMALLINT in ANSI");
  }

  @Test
  @DisplayName("every INT value casts to SMALLINT in TRY, all 2^32 (opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToSmallintInTryAll() {
    sweepAll("every INT value casts to SMALLINT in TRY");
  }

  @Test
  @DisplayName("every INT value casts to BOOLEAN in LEGACY, all 2^32 (opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToBooleanInLegacyAll() {
    sweepAll("every INT value casts to BOOLEAN in LEGACY");
  }

  @Test
  @DisplayName("every INT value casts to INTERVAL YEAR in ANSI, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToIntervalYearInAnsiAll() {
    sweepAll("every INT value casts to INTERVAL YEAR in ANSI");
  }

  @Test
  @DisplayName("every INT value casts to INTERVAL YEAR in TRY, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToIntervalYearInTryAll() {
    sweepAll("every INT value casts to INTERVAL YEAR in TRY");
  }

  @Test
  @DisplayName("every INT value casts to INTERVAL DAY in ANSI, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToIntervalDayInAnsiAll() {
    sweepAll("every INT value casts to INTERVAL DAY in ANSI");
  }

  @Test
  @DisplayName("every INT value casts to INTERVAL DAY in TRY, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToIntervalDayInTryAll() {
    sweepAll("every INT value casts to INTERVAL DAY in TRY");
  }

  @Test
  @DisplayName("every INT value casts to INTERVAL HOUR in LEGACY, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToIntervalHourInLegacyAll() {
    sweepAll("every INT value casts to INTERVAL HOUR in LEGACY");
  }

  @Test
  @DisplayName("every INT value casts to INTERVAL MINUTE in LEGACY, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToIntervalMinuteInLegacyAll() {
    sweepAll("every INT value casts to INTERVAL MINUTE in LEGACY");
  }

  @Test
  @DisplayName("every INT value casts to INTERVAL SECOND in LEGACY, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntValueCastsToIntervalSecondInLegacyAll() {
    sweepAll("every INT value casts to INTERVAL SECOND in LEGACY");
  }

  @Test
  @DisplayName("every INTERVAL YEAR value casts to TINYINT in ANSI, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntervalYearValueCastsToTinyintInAnsiAll() {
    sweepAll("every INTERVAL YEAR value casts to TINYINT in ANSI");
  }

  @Test
  @DisplayName("every INTERVAL YEAR value casts to TINYINT in TRY, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntervalYearValueCastsToTinyintInTryAll() {
    sweepAll("every INTERVAL YEAR value casts to TINYINT in TRY");
  }

  @Test
  @DisplayName("every INTERVAL YEAR value casts to SMALLINT in ANSI, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntervalYearValueCastsToSmallintInAnsiAll() {
    sweepAll("every INTERVAL YEAR value casts to SMALLINT in ANSI");
  }

  @Test
  @DisplayName("every INTERVAL YEAR value casts to SMALLINT in TRY, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntervalYearValueCastsToSmallintInTryAll() {
    sweepAll("every INTERVAL YEAR value casts to SMALLINT in TRY");
  }

  @Test
  @DisplayName("every INTERVAL MONTH value casts to TINYINT in ANSI, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntervalMonthValueCastsToTinyintInAnsiAll() {
    sweepAll("every INTERVAL MONTH value casts to TINYINT in ANSI");
  }

  @Test
  @DisplayName("every INTERVAL MONTH value casts to TINYINT in TRY, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntervalMonthValueCastsToTinyintInTryAll() {
    sweepAll("every INTERVAL MONTH value casts to TINYINT in TRY");
  }

  @Test
  @DisplayName("every INTERVAL MONTH value casts to SMALLINT in ANSI, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntervalMonthValueCastsToSmallintInAnsiAll() {
    sweepAll("every INTERVAL MONTH value casts to SMALLINT in ANSI");
  }

  @Test
  @DisplayName("every INTERVAL MONTH value casts to SMALLINT in TRY, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntervalMonthValueCastsToSmallintInTryAll() {
    sweepAll("every INTERVAL MONTH value casts to SMALLINT in TRY");
  }

  @Test
  @DisplayName("every INTERVAL YEAR value casts to BIGINT in LEGACY, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntervalYearValueCastsToBigintInLegacyAll() {
    sweepAll("every INTERVAL YEAR value casts to BIGINT in LEGACY");
  }

  @Test
  @DisplayName("every INTERVAL MONTH value casts to BIGINT in LEGACY, all 2^32 "
      + "(opt-in: -Dvarka.sweep=true)")
  public void everyIntervalMonthValueCastsToBigintInLegacyAll() {
    sweepAll("every INTERVAL MONTH value casts to BIGINT in LEGACY");
  }
}
