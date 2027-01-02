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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * The layout of a kernel's batch arguments: the entries of its {@code long[] longArgs} that the
 * caller writes before each call, because their values depend on the batch. A {@link Zoned} node
 * reads a run of them, its {@link Program}. The first run starts at index {@code numLiterals},
 * the count of both literal tables together, which the emitter and the caller of the kernel both
 * know; in a kernel of two lanes the long table is shorter than that, and {@link #argsLength}
 * covers the gap.
 *
 * <p>The emitter and the caller each compute the layout, from the same outputs: the ones the
 * kernel was compiled from, before any rewrite inside the emitter.
 */
public final class VarkaBatchArgs {

  /** The greatest offset of a zone from UTC, 18 hours, in microseconds: {@code ZoneOffset.MAX}. */
  public static final long MAX_OFFSET_MICROS = 18L * 3600 * 1_000_000;

  /**
   * The threshold of a step that stands for no change, whose difference is 0. No live row reaches
   * it: the caller declines a batch within {@link #MAX_OFFSET_MICROS} of either end of a long.
   */
  public static final long NEVER = Long.MAX_VALUE;

  private VarkaBatchArgs() {
  }

  /** What {@code node} reads: {@code count} entries of {@code longArgs} from {@code first}. */
  public record Program(Zoned node, int first, int count) {}

  /**
   * The programs of {@code outputs}, one for each distinct {@link Zoned} node, in the order a walk
   * of the outputs finishes them: a node's children, in {@code childrenOf} order, before the node.
   * They lie one after another from index {@code numLiterals}, each as long as the form of
   * {@code options} makes it ({@link VarkaZoneLadder#emitted}). But under {@link ZoneForm#TABLE}
   * the nodes that read one table share its place: a table does not depend on the batch, so all
   * the {@link ToLocal}s of a zone read one, and all its other nodes, which read local times,
   * another.
   */
  public static List<Program> layout(List<VarkaVectorIR> outputs, int numLiterals,
      VarkaEmitOptions options) {
    List<Program> programs = new ArrayList<>();
    ZoneForm form = VarkaZoneLadder.emitted(options);
    Map<Table, Integer> tables = new HashMap<>();
    int end = numLiterals;
    for (Zoned node : zoned(outputs)) {
      int count = count(node, form);
      Integer placed = form == ZoneForm.TABLE
          ? tables.putIfAbsent(new Table(node.zone(), node instanceof ToLocal), end) : null;
      programs.add(new Program(node, placed == null ? end : placed, count));
      if (placed == null) {
        end += count;
      }
    }
    return List.copyOf(programs);
  }

  /** A table of a kernel: its zone's index, and whether it is of instants or of local times. */
  private record Table(int zone, boolean instants) {}

  /**
   * How many arguments {@code node} reads under {@code form}: the offset that holds first in the
   * batch, then {@link #stepWidth} numbers for each step. The changes rise, and steps to spare
   * come last ({@link #NEVER}). Under {@link ZoneForm#TABLE} it reads its zone's table
   * ({@link VarkaZoneTable}), of instants or of local times as its operand is, which does not
   * depend on the batch.
   */
  public static int count(Zoned node, ZoneForm form) {
    if (form == ZoneForm.TABLE) {
      return VarkaZoneTable.LONGS;
    }
    return 1 + stepWidth(node) * form.steps();
  }

  /**
   * How many arguments a step of {@code node} takes. The first is where the offset after a change
   * holds from, and the last is that offset less the one before it. For a {@link ToLocal} that is
   * all, and the first is the change's instant. For a {@link ToInstant} the first is the end of
   * the change's window, the local times it skips or repeats, and under {@code GAP_END} the start
   * of the window lies between the two: its end again for an overlap, which that rule does not
   * look into. A {@link ToInstantKept} has the start too, its end again for a gap, and then the
   * offset after the change.
   */
  static int stepWidth(Zoned node) {
    return switch (node) {
      case ToLocal _ -> 2;
      case ToInstant n -> switch (n.rule()) {
        case EARLIER -> 2;
        case GAP_END -> 3;
      };
      case ToInstantKept _ -> 4;
    };
  }

  /**
   * The {@code longArgs} a kernel of these programs is called with: {@code longLiterals} itself
   * where there is no program, otherwise a new array with room for them after index
   * {@code numLiterals}, the literals copied to its front.
   */
  public static long[] argsLength(long[] longLiterals, int numLiterals, List<Program> programs) {
    if (programs.isEmpty()) {
      return longLiterals;
    }
    if (longLiterals.length > numLiterals) {
      throw VarkaErrors.illegalArgument(longLiterals.length + " long literals of a kernel of "
          + numLiterals + " literals");
    }
    // The last program may read a table that an earlier one has placed.
    int end = programs.stream().mapToInt(p -> p.first() + p.count()).max().getAsInt();
    return Arrays.copyOf(longLiterals, end);
  }

  /**
   * Writes the arguments of a batch with no live row, whose answers nobody reads: no offset, and
   * no step that stands for a change. A table is refused: it holds for every batch, and this
   * would write over it.
   */
  public static void neutral(Program program, long[] args) {
    if (program.count() == VarkaZoneTable.LONGS) {
      throw VarkaErrors.illegalArgument("a table is not written for a batch: " + program.node());
    }
    int end = program.first() + program.count();
    int width = stepWidth(program.node());
    args[program.first()] = 0L;
    for (int at = program.first() + 1; at < end; at += width) {
      Arrays.fill(args, at, at + width, 0L);
      args[at] = NEVER;
      if (width > 2) {
        args[at + 1] = NEVER;
      }
    }
  }

  /**
   * The input whose least and greatest value in a batch are those of {@code node}'s operand: the
   * ordinal of a long column, under range guards or not, or -1 for any other operand.
   */
  public static int operandColumn(Zoned node) {
    VarkaVectorIR operand = node.operand();
    while (operand instanceof GuardedRange g) {
      operand = g.child();
    }
    return operand instanceof ColumnRef c && c.laneType() == LaneType.LONG ? c.ordinal() : -1;
  }

  /** How many zones a kernel of {@code outputs} must be given: the greatest index plus one. */
  public static int zonesNeeded(List<VarkaVectorIR> outputs) {
    return zoned(outputs).stream().mapToInt(n -> n.zone() + 1).max().orElse(0);
  }

  /**
   * The widest range of local times a batch may hold, for which a difference of a local time and a
   * threshold of its batch is a long: about 292,000 years. A wider batch is declined.
   */
  public static final long LOCAL_MAX_SPAN = Long.MAX_VALUE - 2 * MAX_OFFSET_MICROS;

  /**
   * The data that fills {@code node}'s program, a view of {@code zone}. For a node that reads
   * local times its {@code changes}, {@code toLocalArgs} and {@code toLocalTable} are those of the
   * local times. So a caller counts the changes of a range and writes its arguments or its table in
   * one way for every node. Either view counts a range that is too wide for a step with no mask as
   * {@code MANY} changes, under every option, so that the caller declines the batch.
   */
  public static VarkaZoneData dataOf(Zoned node, VarkaZoneData zone) {
    return switch (node) {
      case ToLocal _ -> new InstantLine(zone);
      case ToInstant _, ToInstantKept _ -> new LocalLine(node, zone);
    };
  }

  /**
   * {@link #dataOf} for a {@link ToLocal}: {@code zone} but for a range that holds a change and is
   * wider than {@link VarkaZoneLowering#STEP_NO_MASK_MAX_SPAN}. With no change there is no step.
   */
  private record InstantLine(VarkaZoneData zone) implements VarkaZoneData {

    @Override
    public String id() {
      return zone.id();
    }

    @Override
    public boolean fixed() {
      return zone.fixed();
    }

    @Override
    public int changes(long least, long greatest) {
      int changes = zone.changes(least, greatest);
      // A span over Long.MAX_VALUE wraps to a negative number.
      boolean tooWide = greatest > least && greatest - least < 0;
      return changes > 0 && tooWide ? VarkaChronoZoneChanges.MANY : changes;
    }

    @Override
    public int localChanges(long least, long greatest) {
      return zone.localChanges(least, greatest);
    }

    @Override
    public void toLocalArgs(long least, long greatest, int steps, long[] args, int first) {
      zone.toLocalArgs(least, greatest, steps, args, first);
    }

    @Override
    public boolean toLocalTable(long[] args, int first) {
      return zone.toLocalTable(args, first);
    }

    @Override
    public void toInstantArgs(Zoned node, long least, long greatest, int steps, long[] args,
        int first) {
      zone.toInstantArgs(node, least, greatest, steps, args, first);
    }
  }

  /** {@link #dataOf} for {@code node}, which reads local times. */
  private record LocalLine(Zoned node, VarkaZoneData zone) implements VarkaZoneData {

    @Override
    public String id() {
      return zone.id();
    }

    @Override
    public boolean fixed() {
      return zone.fixed();
    }

    @Override
    public int changes(long least, long greatest) {
      return localChanges(least, greatest);
    }

    @Override
    public int localChanges(long least, long greatest) {
      long span = greatest - least;
      // A span that wrapped is negative.
      boolean tooWide = greatest > least && (span < 0 || span > LOCAL_MAX_SPAN);
      return tooWide ? VarkaChronoZoneChanges.MANY : zone.localChanges(least, greatest);
    }

    @Override
    public void toLocalArgs(long least, long greatest, int steps, long[] args, int first) {
      zone.toInstantArgs(node, least, greatest, steps, args, first);
    }

    @Override
    public boolean toLocalTable(long[] args, int first) {
      return zone.toInstantTable(args, first);
    }

    @Override
    public void toInstantArgs(Zoned other, long least, long greatest, int steps, long[] args,
        int first) {
      throw VarkaErrors.illegalArgument("a view for " + node + " fills no other node: " + other);
    }
  }

  private static List<Zoned> zoned(List<VarkaVectorIR> outputs) {
    List<Zoned> found = new ArrayList<>();
    Set<VarkaVectorIR> seen = new HashSet<>();
    for (VarkaVectorIR root : outputs) {
      collect(root, seen, found);
    }
    return found;
  }

  private static void collect(VarkaVectorIR node, Set<VarkaVectorIR> seen, List<Zoned> found) {
    if (!seen.add(node)) {
      return;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      collect(child, seen, found);
    }
    if (node instanceof Zoned z) {
      found.add(z);
    }
  }
}
