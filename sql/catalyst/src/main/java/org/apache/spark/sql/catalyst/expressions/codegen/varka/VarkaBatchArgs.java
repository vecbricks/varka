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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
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
   * The instant of a step that stands for no change, whose difference is 0. No live row reaches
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
   * {@code options} makes it ({@link VarkaZoneLadder#emitted}).
   */
  public static List<Program> layout(List<VarkaVectorIR> outputs, int numLiterals,
      VarkaEmitOptions options) {
    List<Program> programs = new ArrayList<>();
    int first = numLiterals;
    for (Zoned node : zoned(outputs)) {
      int count = count(node, VarkaZoneLadder.emitted(options));
      programs.add(new Program(node, first, count));
      first += count;
    }
    return List.copyOf(programs);
  }

  /**
   * How many arguments {@code node} reads under {@code form}. For a {@link ToLocal}: the offset at
   * the batch's least instant, then for each step the instant of a change, which the offset after
   * it holds from, and that offset less the one before it. The changes rise, and steps to spare
   * come last ({@link #NEVER}).
   */
  public static int count(Zoned node, ZoneForm form) {
    return switch (node) {
      case ToLocal _ -> 1 + 2 * form.steps();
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
    Program last = programs.getLast();
    if (longLiterals.length > numLiterals) {
      throw VarkaErrors.illegalArgument(longLiterals.length + " long literals of a kernel of "
          + numLiterals + " literals");
    }
    return Arrays.copyOf(longLiterals, last.first() + last.count());
  }

  /**
   * Writes the arguments of a batch with no live row, whose answers nobody reads: no offset, and
   * no step that stands for a change.
   */
  public static void neutral(Program program, long[] args) {
    int end = program.first() + program.count();
    switch (program.node()) {
      case ToLocal _ -> {
        args[program.first()] = 0L;
        for (int at = program.first() + 1; at < end; at += 2) {
          args[at] = NEVER;
          args[at + 1] = 0L;
        }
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
