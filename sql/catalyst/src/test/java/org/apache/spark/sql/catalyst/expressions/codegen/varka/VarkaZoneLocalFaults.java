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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Filler;

/**
 * Broken arguments of the kernels that turn a local time into an instant, and of {@code ToLocal}'s,
 * for {@link VarkaZoneLocalFaultSuite}. The first number of a step is where the offset after a
 * change holds from, and the last is what the change adds to the offset. Between them the rules
 * that look into a gap or an overlap have the start of that window ({@link VarkaBatchArgs}).
 */
final class VarkaZoneLocalFaults {

  private VarkaZoneLocalFaults() {
  }

  /** An edit of the {@code width} numbers of one step, from {@code args[at]} on. */
  interface StepEdit {
    void edit(long[] args, int at, int width);
  }

  /** The offset after a change holds from too early on, by as much as the change adds or takes. */
  static final StepEdit START_FOR_END =
      (args, at, width) -> args[at] -= Math.abs(args[at + width - 1]);

  /**
   * The window's start is its end, as if there were no window: so the kept offset is ignored, and
   * a time in a gap is not moved to the gap's end. The other rules have no start to lose.
   */
  static final StepEdit WINDOW_IGNORED = (args, at, width) -> {
    if (width > 2) {
      args[at + 1] = args[at];
    }
  };

  /** Under the gap's end alone, the window's start is a microsecond late. */
  static final StepEdit GAP_END_LATE = (args, at, width) -> {
    if (width == 3) {
      args[at + 1]++;
    }
  };

  /** An edit of the {@code count} numbers a node reads, from {@code args[first]} on. */
  interface ProgramEdit {
    void edit(long[] args, int first, int count, int width);
  }

  /** The offset that holds first in the batch is a microsecond more. */
  static final ProgramEdit FIRST_OFFSET = (args, first, count, width) -> args[first]++;

  /** {@code edit} on each step that stands for a change. */
  static ProgramEdit everyStep(StepEdit edit) {
    return (args, first, count, width) -> {
      for (int at = first + 1; at < first + count; at += width) {
        if (args[at] != VarkaBatchArgs.NEVER) {
          edit.edit(args, at, width);
        }
      }
    };
  }

  /** {@code edit} on step {@code step} alone, counted from 0, where it stands for a change. */
  static ProgramEdit oneStep(int step, StepEdit edit) {
    return (args, first, count, width) -> {
      int at = first + 1 + step * width;
      if (args[at] != VarkaBatchArgs.NEVER) {
        edit.edit(args, at, width);
      }
    };
  }

  /** Production's arguments, with {@code edit} made to those of each batch that is answered. */
  static Filler edited(ProgramEdit edit) {
    return (kernel, zoneId, least, greatest, args) -> {
      if (!VarkaZoneKernels.PRODUCTION.fill(kernel, zoneId, least, greatest, args)) {
        return false;
      }
      kernel.programs().forEach(p -> edit.edit(
          args, p.first(), p.count(), VarkaBatchArgs.stepWidth(p.node())));
      return true;
    };
  }

  /**
   * Local times taken for instants: the changes are counted, and the arguments written, from the
   * zone's own data and not from {@link VarkaBatchArgs#dataOf}. Only {@code ToInstant} under the
   * earlier offset has arguments of the same shape as {@code ToLocal}.
   */
  static final Filler INSTANT_LINE = (kernel, zoneId, least, greatest, args) -> {
    VarkaZoneData zone = VarkaZoneKernels.data(zoneId);
    int steps = kernel.form().steps();
    if (zone.changes(least, greatest) > steps) {
      return false;
    }
    kernel.programs().forEach(p -> zone.toLocalArgs(least, greatest, steps, args, p.first()));
    return true;
  };
}
