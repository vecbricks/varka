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

import java.math.BigInteger;
import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Random;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.AddDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelBatch.Array;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelBatch.Buffer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelProofs.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTermReference.Answer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTermReference.Cell;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Points;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Run;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * The two sides of a kernel's proof that no solver checks (VARKA-684 part 4): what a tree means,
 * held here to {@link VarkaReference}, which row 276 holds to Spark, or for a local time to
 * {@code java.time}, and the contract of {@link VarkaKernelBatch}, which has to be true of the
 * batches a kernel is given.
 */
@VarkaSuite
public final class VarkaTermReferenceSuite {

  private static final long[] EDGES = {0, 1, -1, 7, Long.MIN_VALUE, Long.MAX_VALUE,
      Integer.MIN_VALUE, Integer.MAX_VALUE, VarkaChrono.CONTRACT_MIN_DAYS,
      VarkaChrono.CONTRACT_MAX_DAYS, VarkaChrono.CONTRACT_MIN_DAYS - 1L,
      VarkaChrono.CONTRACT_MAX_DAYS + 1L};

  @Test
  @DisplayName("a tree's terms mean what VarkaReference computes, and decline out of its range")
  void theReference() {
    var random = new Random(684);
    for (Kernel k : VarkaKernelProofs.KERNELS.subList(0, 5)) {
      boolean ints = k.shape().laneBits() == 32;
      VarkaVectorIR tree = k.outputs().get(0);
      int declined = 0;
      for (int round = 0; round < 2000; round++) {
        long[] row = draw(random, k.columns(), ints);
        long[] literals = draw(random, k.literals(), ints);
        boolean[] isNull = new boolean[k.columns()];
        var cells = new ArrayList<Cell>();
        for (int c = 0; c < row.length; c++) {
          isNull[c] = random.nextInt(4) == 0;
          cells.add(new Cell(VarkaTerm.of(!isNull[c]), VarkaTerm.of(k.shape().laneBits(), row[c])));
        }
        Answer answer = VarkaTermReference.of(tree, cells, constants(literals, ints));
        OptionalLong expected = expected(tree, row, isNull, literals, ints);
        String what = k.name() + " of " + List.of(cells, answer);
        Declines declines = declines(tree, row, isNull, ints);
        assertEquals(declines, new Declines(is(answer.mustDecline()), is(answer.mayDecline())),
            what);
        boolean must = declines.must();
        declined += must ? 1 : 0;
        // The other reference has no word for a decline: a checked sum that overflows is a null
        // there, and a value outside a guard goes through.
        if (!must) {
          assertEquals(expected.isPresent(), is(answer.valid()), what);
          expected.ifPresent(v -> assertEquals(BigInteger.valueOf(v),
              answer.value().value(Map.of()), what));
        } else if (tree instanceof IntArith) {
          assertTrue(expected.isEmpty(), what);
        }
      }
      assertEquals(k.name().startsWith("if"), declined == 0, k.name());
    }
  }

  /** Whether the batch of a row must go to the row engine, and whether it may. */
  private record Declines(boolean must, boolean may) { }

  /** The same of the listed kernels' trees, worked out without a term. */
  private static Declines declines(VarkaVectorIR tree, long[] row, boolean[] isNull,
      boolean ints) {
    return switch (tree) {
      case IntArith _ -> {
        boolean overflows = !isNull[0] && !isNull[1] && overflows(row[0], row[1], ints);
        yield new Declines(overflows, overflows);
      }
      // A null row's stored date is checked too, and may send the batch away.
      case AddDays n when n.days() instanceof GuardedRange g -> {
        boolean outside = VarkaReference.outside(g, row[0]);
        yield new Declines(!isNull[0] && outside, outside);
      }
      case IfElse _ -> new Declines(false, false);
      default -> throw new IllegalArgumentException(VarkaVectorIR.canonical(tree));
    };
  }

  private static boolean overflows(long a, long b, boolean ints) {
    try {
      if (ints) {
        Math.addExact((int) a, (int) b);
      } else {
        Math.addExact(a, b);
      }
      return false;
    } catch (ArithmeticException e) {
      return true;
    }
  }

  @Test
  @DisplayName("a guard's bound past the int range is compared as the long it is")
  void wideBound() {
    for (long[] bounds : new long[][] {{0, 1L << 32}, {-(1L << 32), 0}, {1L << 32, 1L << 33}}) {
      var guard = new GuardedRange(new ColumnRef(0, LaneType.INT), bounds[0], bounds[1]);
      for (int v : new int[] {Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE}) {
        var cell = new Cell(VarkaTerm.TRUE, VarkaTerm.of(32, v));
        assertEquals(VarkaReference.outside(guard, v),
            is(VarkaTermReference.of(guard, List.of(cell), List.of()).mustDecline()),
            guard + " of " + v);
      }
    }
  }

  private static boolean is(VarkaTerm truth) {
    return truth.value(Map.of()).signum() != 0;
  }

  private static long[] draw(Random random, int count, boolean ints) {
    return IntStream.range(0, count).mapToLong(k -> {
      long v = random.nextBoolean() ? random.nextLong() : EDGES[random.nextInt(EDGES.length)];
      return ints ? (int) v : v;
    }).toArray();
  }

  private static List<VarkaTerm> constants(long[] values, boolean ints) {
    return Arrays.stream(values)
        .mapToObj(v -> VarkaTerm.of(ints ? 32 : 64, v)).toList();
  }

  private static OptionalLong expected(VarkaVectorIR tree, long[] row, boolean[] isNull,
      long[] literals, boolean ints) {
    if (!ints) {
      return VarkaReference.longValue(tree, row, isNull, literals);
    }
    var v = VarkaReference.value(tree, narrow(row), isNull, narrow(literals));
    return v.isPresent() ? OptionalLong.of(v.getAsInt()) : OptionalLong.empty();
  }

  private static int[] narrow(long[] values) {
    return Arrays.stream(values).mapToInt(Math::toIntExact).toArray();
  }

  @Test
  @DisplayName("a local time's terms give java.time's answers, from arguments whose changes rise")
  void localTimes() {
    int batches = 0;
    for (String id : List.of("America/New_York", "Europe/London", "Australia/Lord_Howe",
        "Africa/Casablanca")) {
      // Every change from 1970 to January 2038.
      List<ZoneOffsetTransition> changes =
          VarkaZoneKernels.changes(ZoneId.of(id).getRules(), 0, 1L << 31);
      for (Kernel k : VarkaKernelProofs.KERNELS) {
        if (!(k.outputs().get(0) instanceof ToLocal) || k.shape().lanes() != 2) {
          continue;
        }
        int steps = k.options().zoneForm().steps();
        for (int c = 0; c < changes.size(); c += VarkaZoneKernels.RUN) {
          Run run = Run.of(VarkaZoneKernels.TO_LOCAL, Points.EDGES,
              changes.subList(c, Math.min(c + VarkaZoneKernels.RUN, changes.size())));
          int[] bounds = run.batches(VarkaZoneKernels.TO_LOCAL, steps);
          for (int b = 1; b < bounds.length; b++) {
            localTimes(k, id, Arrays.copyOfRange(run.x(), bounds[b - 1], bounds[b]));
            batches++;
          }
        }
      }
    }
    assertTrue(batches > 500, batches + " batches");
  }

  /** One batch, with the arguments production writes for it. */
  private static void localTimes(Kernel k, String id, long[] x) {
    Program program = k.programs().get(0);
    long[] args = new long[k.longs()];
    String what = k.name() + " in " + id + " from " + x[0];
    assertTrue(VarkaZoneKernels.fill(program, VarkaZoneKernels.data(id), k.options().zoneForm(),
        x[0], x[x.length - 1], args), what);
    assertTrue(rise(k, args), what);
    VarkaVectorIR tree = k.outputs().get(0);
    for (long at : x) {
      for (VarkaTerm valid : List.of(VarkaTerm.TRUE, VarkaTerm.FALSE)) {
        var cells = List.of(new Cell(valid, VarkaTerm.of(64, at)));
        Answer answer =
            VarkaTermReference.of(tree, cells, constants(args, false), k.programs());
        assertEquals(is(valid), is(answer.valid()), what);
        assertFalse(is(answer.mustDecline()) || is(answer.mayDecline()), what);
        assertEquals(BigInteger.valueOf(VarkaZoneKernels.TO_LOCAL.expected(ZoneId.of(id), at)),
            answer.value().value(Map.of()), what + " at " + at);
        assertEquals(1, VarkaTermReference.cases(tree, cells, constants(args, false),
            k.programs()).values().stream().filter(VarkaTermReferenceSuite::is).count(), what);
      }
    }
  }

  /** Whether the changes in a kernel's arguments rise, as its contract asks. */
  private static boolean rise(Kernel k, long[] args) {
    var values = new HashMap<String, BigInteger>();
    for (int at = 0; at < args.length; at++) {
      values.put("longs." + at, BigInteger.valueOf(args[at]));
    }
    return new VarkaKernelBatch(k).changesRise().stream()
        .allMatch(t -> t.value(values).signum() != 0);
  }

  @Test
  @DisplayName("a batch with no live row has changes that rise, and a pair out of order is seen")
  void changesThatRise() {
    for (Kernel k : VarkaKernelProofs.KERNELS) {
      if (!(k.outputs().get(0) instanceof ToLocal)) {
        continue;
      }
      long[] args = new long[k.longs()];
      VarkaBatchArgs.neutral(k.programs().get(0), args);
      assertTrue(rise(k, args), k.name());
      int steps = k.options().zoneForm().steps();
      assertEquals(Math.max(0, steps - 1), new VarkaKernelBatch(k).changesRise().size(), k.name());
      for (int step = 0; step + 1 < steps; step++) {
        long[] swapped = args.clone();
        // The change of the step after this one comes a microsecond before this one's.
        swapped[2 * step + 3] = swapped[2 * step + 1] - 1;
        assertFalse(rise(k, swapped), k.name() + " at step " + step);
      }
    }
  }

  /** Whether the contract holds for a batch of two columns, the first with some nulls. */
  private static boolean held(Kernel kernel, long rows, long nulls, long out, long column) {
    var batch = new VarkaKernelBatch(kernel);
    var values = new HashMap<String, BigInteger>();
    values.put("n", BigInteger.valueOf(rows));
    values.put("nulls.0", BigInteger.valueOf(nulls));
    values.put("nulls.1", BigInteger.ZERO);
    values.put(new Buffer(Array.OUT_VALID, 0).named() + ".at", BigInteger.valueOf(out));
    values.put(new Buffer(Array.VALID, 0).named() + ".at", BigInteger.valueOf(column));
    values.put(new Buffer(Array.VALID, 1).named() + ".at", BigInteger.ZERO);
    return batch.contract().stream().allMatch(t -> t.value(values).signum() != 0);
  }

  @Test
  @DisplayName("the contract holds for real batches and ends where the kernel's own limits do")
  void theContract() {
    for (Kernel k : VarkaKernelProofs.KERNELS) {
      if (k.columns() != 2) {
        continue;
      }
      long most = Integer.MAX_VALUE - Math.max(7, k.shape().lanes());
      assertTrue(held(k, 0, 0, 4096, 0), k.name());
      assertTrue(held(k, most, 1, 4096, 1L << 40), k.name());
      assertFalse(held(k, most + 1, 1, 4096, 1L << 40), k.name());
      // 100 rows are 13 bytes of validity.
      assertTrue(held(k, 100, 1, 4096, 4109), k.name());
      assertFalse(held(k, 100, 1, 4096, 4108), k.name());
      assertTrue(held(k, 100, 1, 4109, 4096), k.name());
      assertFalse(held(k, 100, 1, 4108, 4096), k.name());
      assertFalse(held(k, 100, 101, 4096, 8192), k.name());
      // A column with no null has no bitmap to overlap.
      assertTrue(held(k, 100, 0, 4096, 4096), k.name());
    }
  }
}
