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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;
import java.util.function.ToLongFunction;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Hour;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.Second;
import org.apache.spark.sql.catalyst.expressions.Year;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ReinterpretLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneIndex;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.types.DataTypes;

/**
 * A local time that several loop methods read under a zone's table, computed by the first and
 * loaded by the others ({@code materializeZoneLocal}, VARKA-692). Each output is given a loop
 * method of its own by the least group budget, and the kernel is held to the one that computes
 * every local time again, and its local times to the table's scalar lookup or to
 * {@code java.time}.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaZoneLocalStoreSuite {

  private static final int LONGS = VarkaZoneTable.LONGS;
  private static final String LONG_VECTOR = "jdk.incubator.vector.LongVector";

  /** The one literal: as a mask of a local time it leaves the bits of a double below 2. */
  private static final long MASK = (1L << 62) - 1;

  private static final int[] NO_INTS = new int[0];

  private static final ColumnRef TS = new ColumnRef(0, LaneType.LONG);
  private static final ColumnRef OTHER = new ColumnRef(1, LaneType.LONG);
  private static final LiteralSlot LITERAL = new LiteralSlot(0, LaneType.LONG);
  private static final ToLocal LOCAL = new ToLocal(TS, 0);

  private static IntArith plus(VarkaVectorIR node) {
    return new IntArith(IntOp.ADD, Overflow.WRAP, node, LITERAL);
  }

  private static BitOp masked(VarkaVectorIR node) {
    return new BitOp(BitOpKind.AND, node, LITERAL);
  }

  /** Outputs over the two columns, and how many of their local times two of them read. */
  private record Shape(String name, int stored, List<VarkaVectorIR> roots) {}

  private static Shape twice(String name, ToLocal local) {
    return new Shape(name, 1, List.of(local, plus(local)));
  }

  private static final ToLocal OTHER_ZONE = new ToLocal(TS, 1);
  private static final ToLocal OF_SUM = new ToLocal(plus(OTHER), 0);
  private static final ToLocal OF_LOCAL = new ToLocal(LOCAL, 1);
  private static final ToLocal GUARDED = new ToLocal(
      new GuardedRange(TS, VarkaZoneTable.ORIGIN, VarkaZoneTable.LIMIT - 1, Overflow.FAIL), 0);

  private static final List<Shape> SHAPES = List.of(
      twice("two groups", LOCAL),
      new Shape("three groups", 1, List.of(LOCAL, masked(LOCAL), plus(LOCAL))),
      new Shape("two zones", 2, List.of(LOCAL, OTHER_ZONE, plus(OTHER_ZONE), plus(LOCAL))),
      new Shape("two columns, one of them summed", 2,
          List.of(OF_SUM, LOCAL, masked(OF_SUM), plus(LOCAL))),
      twice("a guarded instant", GUARDED),
      // The word of each of these two instants is its own, so a group that loads the local time
      // still visits the instant for it.
      twice("the greatest of two columns", new ToLocal(new Greatest(TS, OTHER), 0)),
      twice("an instant that is null before 1970",
          new ToLocal(new GuardedRange(TS, 0, VarkaZoneTable.LIMIT - 1, Overflow.NULL), 0)),
      // The last group loads the outer local time and not the inner one it is under.
      new Shape("a local time of a local time", 2, List.of(LOCAL, OF_LOCAL, plus(OF_LOCAL))),
      // No dense body lowers the condition, and with it the first group's local time.
      new Shape("under a null test over a condition", 1, List.of(
          new IfElse(new IsNotNull(new Compare(CompareOp.GT, LOCAL, LITERAL)), TS, OTHER),
          plus(LOCAL))));

  /** {@code base} with each output in a loop method of its own. */
  private static VarkaEmitOptions apart(VarkaEmitOptions base, boolean stores) {
    return base.toBuilder().groupBudget(1).fusedCeiling(1)
        .methodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
        .validityByWidth(true).materializeZoneLocal(stores).build();
  }

  private static byte[] bytes(List<VarkaVectorIR> roots, VarkaEmitOptions options) {
    // One name for every class, so that two emissions of a kernel can be compared.
    return VarkaLoopEmitter.emit("org.apache.spark.sql.varka.execution.ZoneLocalStore", roots, 2,
        1, null, null, options);
  }

  private static int loops(byte[] bytes) {
    return (int) VarkaEmitterTestSupport.methodNames(bytes).stream()
        .filter(m -> VarkaMethodNames.isLoop(m, false)).count();
  }

  /** A batch's status, and its rows, a null one null. */
  private record Answer(int status, List<Long[]> rows) {}

  private static Answer run(VarkaFusedKernel kernel, List<VarkaVectorIR> roots, int[] ints,
      long[] args, List<IntPredicate> nulls, long[]... columns) {
    int n = columns[0].length;
    try (Arena arena = Arena.ofConfined()) {
      var ins = IntStream.range(0, columns.length).mapToObj(c -> VarkaEmitterFixtures
          .makeLongInput(arena, n, nulls.get(c), i -> columns[c][i], false)).toList();
      var outs = roots.stream().map(root -> root.laneType() == LaneType.LONG
          ? VarkaEmitterFixtures.makeLongOutput(arena, n)
          : VarkaEmitterFixtures.makeOutput(arena, n, -1)).toList();
      int status = kernel.run(
          ins.stream().mapToLong(in -> in.data().address()).toArray(),
          ins.stream().mapToLong(in -> in.validityAddress(n)).toArray(),
          ins.stream().mapToInt(in -> in.nullCount()).toArray(),
          outs.stream().mapToLong(out -> out.data().address()).toArray(),
          outs.stream().mapToLong(out -> out.validity().address()).toArray(),
          VarkaZoneIndexMap.fit(kernel, ints, n), args, n,
          VarkaEmitterTestSupport.scratch(kernel, n));
      var rows = new ArrayList<Long[]>();
      for (int o = 0; status == 0 && o < outs.size(); o++) {
        var out = outs.get(o);
        boolean wide = roots.get(o).laneType() == LaneType.LONG;
        Long[] got = new Long[n];
        for (int i = 0; i < n; i++) {
          if ((out.validity().get(ValueLayout.JAVA_BYTE, i / 8L) >> (i % 8) & 1) != 0) {
            got[i] = wide ? out.data().get(ValueLayout.JAVA_LONG, i * 8L)
                : (long) out.data().get(ValueLayout.JAVA_INT, i * 4L);
          }
        }
        rows.add(got);
      }
      return new Answer(status, rows);
    }
  }

  /** The literal, a table of hand-made changes and one that changes at 1970. */
  private static long[] twoTables() {
    long[] args = new long[1 + 2 * LONGS];
    args[0] = MASK;
    VarkaZoneTableSuite.packChanges(args, 1);
    assertTrue(VarkaZoneTable.pack(new long[] {0}, new int[] {7200, -10_800}, args, 1 + LONGS));
    return args;
  }

  /** The nulls of the two columns: none, some rows of each, and all of the first's. */
  private static final List<List<IntPredicate>> NULLS = List.of(
      List.of(i -> false, i -> false),
      List.of(i -> i % 3 == 1, i -> i % 2 == 0),
      List.of(i -> true, i -> i % 5 == 0));

  /** Holds {@code shape} with its local times stored to the same shape without, at each length. */
  private static void sameAnswers(Shape shape, VarkaEmitOptions base, int planes, int[] lengths) {
    var options = apart(base, true);
    var plainOptions = apart(base, false);
    long[] args = twoTables();
    String where = shape.name() + ", " + base.lanesOverride() + " lanes, " + base.zoneIndex();
    assertEquals(shape.roots().size(), loops(bytes(shape.roots(), options)), where);
    var stored = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(shape.roots(), 2, 1, options));
    var plain = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(shape.roots(), 2, 1, plainOptions));
    try {
      assertEquals(8 * planes, stored.kernel().scratchBytesPerRow(), where);
      assertEquals(8 * (planes - shape.stored()), plain.kernel().scratchBytesPerRow(), where);
      for (int n : lengths) {
        long[] ts = VarkaZoneTableSuite.rows(n, VarkaZoneTableSuite::beside);
        long[] other = VarkaZoneTableSuite.rows(n,
            i -> VarkaZoneTableSuite.beside(i + 7) - MASK);
        for (List<IntPredicate> nulls : NULLS) {
          Answer want = run(plain.kernel(), shape.roots(), NO_INTS, args, nulls, ts, other);
          Answer got = run(stored.kernel(), shape.roots(), NO_INTS, args, nulls, ts, other);
          assertEquals(0, want.status(), where);
          assertEquals(0, got.status(), where);
          for (int o = 0; o < shape.roots().size(); o++) {
            assertArrayEquals(want.rows().get(o), got.rows().get(o),
                where + ", " + n + " rows, output " + o);
          }
        }
      }
    } finally {
      stored.loader().release();
      plain.loader().release();
    }
  }

  @Test
  @DisplayName("a local time that is stored and loaded is the one that every loop would compute, "
      + "at every width and length, with and without nulls")
  void loadsWhatItWouldCompute() {
    for (Shape shape : SHAPES) {
      for (int lanes : new int[] {2, 4, 8}) {
        for (ZoneIndex index : ZoneIndex.values()) {
          sameAnswers(shape,
              VarkaZoneTableSuite.TABLE.withLanesOverride(lanes).withZoneIndex(index),
              shape.stored(), VarkaEmitterFixtures.LENGTHS);
        }
      }
    }
  }

  @Test
  @DisplayName("a loaded local time is the scalar lookup's, in each of two zones")
  void loadsTheLookup() {
    List<VarkaVectorIR> roots = List.of(LOCAL, OTHER_ZONE, plus(OTHER_ZONE), plus(LOCAL));
    long[] args = twoTables();
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(roots, 2, 1,
        apart(VarkaZoneTableSuite.TABLE, true)));
    try {
      long[] ts = VarkaZoneTableSuite.rows(1001, VarkaZoneTableSuite::beside);
      Answer got = run(loaded.kernel(), roots, NO_INTS, args, NULLS.get(0), ts, ts);
      assertEquals(0, got.status());
      for (int i = 0; i < ts.length; i++) {
        long first = VarkaZoneTable.toLocal(args, 1, ts[i]);
        long second = VarkaZoneTable.toLocal(args, 1 + LONGS, ts[i]);
        long[] want = {first, second, second + MASK, first + MASK};
        for (int o = 0; o < want.length; o++) {
          assertEquals(want[o], got.rows().get(o)[i], "output " + o + ", row " + i);
        }
      }
    } finally {
      loaded.loader().release();
    }
  }

  @Test
  @DisplayName("the planes of a scalar strip follow the plane of a stored local time")
  void besideAStrip() {
    var sine = new ReinterpretLane(new MathUnary(MathFn.SIN,
        new ReinterpretLane(masked(LOCAL), LaneType.DOUBLE)), LaneType.LONG);
    for (int lanes : new int[] {2, 4, 8}) {
      var strip = VarkaZoneTableSuite.TABLE.withLanesOverride(lanes).withStripCalls(true);
      sameAnswers(new Shape("the strip stores", 1, List.of(sine, plus(LOCAL))), strip, 2,
          VarkaEmitterFixtures.LENGTHS);
      sameAnswers(new Shape("the strip loads", 1, List.of(plus(LOCAL), sine)), strip, 2,
          VarkaEmitterFixtures.LENGTHS);
    }
  }

  @Test
  @DisplayName("an instant out of its guard declines the batch, in a vector and in the tail")
  void guardRunsInTheFirstLoop() {
    declinesOutOfTheGuard(List.of(GUARDED, plus(GUARDED)));
    // Every row takes the second output's arm and none the first's, whose loop has the guard.
    declinesOutOfTheGuard(List.of(
        new IfElse(new Compare(CompareOp.GT, OTHER, LITERAL), GUARDED, TS),
        new IfElse(new Compare(CompareOp.LT, OTHER, LITERAL), plus(GUARDED), TS)));
  }

  private static void declinesOutOfTheGuard(List<VarkaVectorIR> roots) {
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(roots, 2, 1,
        apart(VarkaZoneTableSuite.TABLE, true)));
    try {
      assertEquals(8, loaded.kernel().scratchBytesPerRow());
      long[] inside = VarkaZoneTableSuite.rows(67, VarkaZoneTableSuite::beside);
      assertEquals(0, run(loaded.kernel(), roots, NO_INTS, twoTables(), NULLS.get(0), inside,
          inside).status());
      for (int bad : new int[] {0, 64, 66}) {
        long[] ts = VarkaZoneTableSuite.rows(67, VarkaZoneTableSuite::beside);
        ts[bad] = VarkaZoneTable.LIMIT;
        Answer got = run(loaded.kernel(), roots, NO_INTS, twoTables(), NULLS.get(0), ts, ts);
        assertNotEquals(0, got.status(), "row " + bad);
      }
    } finally {
      loaded.loader().release();
    }
  }

  @Test
  @DisplayName("fields and the date, ints from loops of their own, are java.time's")
  void fieldsOfBothLanes() {
    Attribute ts = VarkaSqlResolve.column("ts", DataTypes.TimestampType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(ts)).toSeq();
    String zone = "America/Los_Angeles";
    Option<String> id = Option.apply(zone);
    var date = new Cast(ts, DataTypes.DateType, id, EvalMode.ANSI());
    List<NamedExpression> named = List.of(
        VarkaSqlResolve.named(new Hour(ts, id), "h"), VarkaSqlResolve.named(new Year(date), "y"),
        VarkaSqlResolve.named(date, "d"), VarkaSqlResolve.named(new Second(ts, id), "s"));
    List<ToLongFunction<LocalDateTime>> fields = List.of(LocalDateTime::getHour,
        LocalDateTime::getYear, t -> t.toLocalDate().toEpochDay(), LocalDateTime::getSecond);
    for (int lanes : new int[] {2, 4, 8}) {
      var options = apart(VarkaZoneTableSuite.TABLE.withLanesOverride(lanes), true);
      var fused = VarkaExpressionCompiler.compile(
          CollectionConverters.asScala(named).toSeq(), columns, options).orElseThrow();
      assertEquals(named.size(), fused.outputs().size());
      List<Program> programs =
          VarkaBatchArgs.layout(fused.outputs(), fused.numLiterals(), options);
      assertEquals(1, programs.size());
      long[] args = VarkaBatchArgs.argsLength(
          fused.longLiterals().stream().mapToLong(Long::longValue).toArray(), fused.numLiterals(),
          programs);
      int[] ints = fused.literals().stream().mapToInt(Integer::intValue).toArray();
      assertTrue(VarkaChronoZone.of(zone).toLocalTable(args, programs.getFirst().first()));
      var loaded = VarkaEmitterFixtures.load(
          VarkaEmitterFixtures.emit(fused.outputs(), 1, fused.numLiterals(), options));
      try {
        assertEquals(8, loaded.kernel().scratchBytesPerRow());
        for (int n : VarkaEmitterFixtures.REMAINDER_LENGTHS) {
          // Steps of about a month, across many changes of the offset and both sides of 1970.
          long[] at = VarkaZoneTableSuite.rows(n, i -> (i - n / 2) * 2_600_123_456_789L);
          for (List<IntPredicate> nulls : NULLS) {
            Answer got = run(loaded.kernel(), fused.outputs(), ints, args, nulls, at);
            assertEquals(0, got.status());
            for (int o = 0; o < fields.size(); o++) {
              for (int i = 0; i < n; i++) {
                Long want = nulls.getFirst().test(i) ? null
                    : (Long) fields.get(o).applyAsLong(local(at[i], zone));
                assertEquals(want, got.rows().get(o)[i],
                    lanes + " lanes, output " + o + ", instant " + at[i]);
              }
            }
          }
        }
      } finally {
        loaded.loader().release();
      }
    }
  }

  private static LocalDateTime local(long micros, String zone) {
    return LocalDateTime.ofInstant(Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
        Math.floorMod(micros, 1_000_000L) * 1000), ZoneId.of(zone));
  }

  @Test
  @DisplayName("the loop that loads a local time has neither its index map nor its gathers")
  void aLoadReplacesTheConversion() {
    List<VarkaVectorIR> roots = List.of(LOCAL, plus(LOCAL));
    var map = VarkaZoneTableSuite.TABLE.withZoneIndex(ZoneIndex.MAP);
    byte[] stores = bytes(roots, apart(map, true));
    byte[] plain = bytes(roots, apart(map, false));
    String loop = "loopDense1";
    String maps = VarkaZoneIndexMap.class.getName();
    assertEquals(1, VarkaEmitterTestSupport.invocationCount(plain, loop, maps));
    assertEquals(0, VarkaEmitterTestSupport.invocationCount(stores, loop, maps));
    // A load for a load, two gathers, and what makes an offset of them and adds it.
    int less = VarkaEmitterTestSupport.invocationCount(plain, loop, LONG_VECTOR)
        - VarkaEmitterTestSupport.invocationCount(stores, loop, LONG_VECTOR);
    assertTrue(less >= 6, "the loop that loads has only " + less + " calls fewer");
  }

  @Test
  @DisplayName("a group weighs a local time it loads as one operation, so more outputs join it")
  void aLoadWeighsOne() {
    List<VarkaVectorIR> roots = List.of(plus(LOCAL), masked(LOCAL),
        new BitOp(BitOpKind.XOR, LOCAL, LITERAL));
    int budget = 1 + VarkaZoneLowering.laneCalls(LOCAL, VarkaZoneTableSuite.TABLE);
    for (boolean stores : new boolean[] {false, true}) {
      var options = apart(VarkaZoneTableSuite.TABLE, stores).withGroupBudget(budget)
          .withFusedCeiling(budget);
      assertEquals(stores ? 2 : 3, loops(bytes(roots, options)), "stores: " + stores);
    }
  }

  @Test
  @DisplayName("steps, one loop method, and outputs with no local time in common keep their bytes")
  void otherKernelsKeepTheirBytes() {
    List<VarkaVectorIR> roots = List.of(LOCAL, plus(LOCAL));
    for (ZoneForm form : VarkaZoneLadderSuite.STEP_FORMS) {
      var options = VarkaZoneTableSuite.TABLE.withZoneForm(form);
      assertArrayEquals(bytes(roots, apart(options, false)), bytes(roots, apart(options, true)),
          form.toString());
    }
    List<VarkaVectorIR> unlike = List.of(LOCAL, OTHER_ZONE);
    assertArrayEquals(bytes(unlike, apart(VarkaZoneTableSuite.TABLE, false)),
        bytes(unlike, apart(VarkaZoneTableSuite.TABLE, true)));
    var wide = VarkaZoneTableSuite.TABLE.withGroupBudget(100).withFusedCeiling(100);
    assertEquals(1, loops(bytes(roots, wide)));
    assertArrayEquals(bytes(roots, wide.withMaterializeZoneLocal(false)),
        bytes(roots, wide.withMaterializeZoneLocal(true)));
  }
}
