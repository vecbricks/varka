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

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneKernels.Filler;

/**
 * Broken inputs of a time zone kernel, for {@link VarkaZonePlantedFaultSuite} to show that the
 * checks against java.time fail on them. Each breaks the arguments of a batch, and none is an emit
 * option, so production has no way to reach one. Where a fault stands for a faulty lowering,
 * {@code zone_step.smt2} proves that the arguments give that lowering's answers.
 */
final class VarkaZoneFaults {

  private VarkaZoneFaults() {
  }

  /** An edit of one step's instant and delta, {@code args[at]} and {@code args[at + 1]}. */
  interface StepEdit {
    /** {@code before} is what {@code args} held before the batch's arguments were written. */
    void edit(long[] before, long[] args, int at);
  }

  /** Each change comes a microsecond early. */
  static final StepEdit EARLY = (_, args, at) -> {
    if (args[at] != VarkaBatchArgs.NEVER) {
      args[at]--;
    }
  };

  /** Each change comes a microsecond late, which is {@code >} for {@code >=} in the kernel. */
  static final StepEdit LATE = (_, args, at) -> {
    if (args[at] != VarkaBatchArgs.NEVER) {
      args[at]++;
    }
  };

  /** Each delta is subtracted. */
  static final StepEdit NEGATED = (_, args, at) -> args[at + 1] = -args[at + 1];

  /** A step that the batch does not need keeps what an earlier batch wrote there. */
  static final StepEdit STALE_PADDING = (before, args, at) -> {
    if (args[at] == VarkaBatchArgs.NEVER) {
      args[at] = before[at];
      args[at + 1] = before[at + 1];
    }
  };

  /** An edit of a zone's whole table ({@link VarkaZoneTable}), which starts at index 0. */
  interface TableEdit {
    void edit(long[] table);
  }

  /** Each bucket has the change and the offsets of the bucket before it. */
  static final TableEdit BUCKET_LATE =
      table -> System.arraycopy(table, 0, table, 2, table.length - 2);

  /** The offsets before and after each change are read the wrong way round. */
  static final TableEdit HALVES_SWAPPED = table -> {
    for (int word = 1; word < table.length; word += 2) {
      table[word] = Long.rotateLeft(table[word], Integer.SIZE);
    }
  };

  /** Each window of a table of local times has its start where its end belongs. */
  static final TableEdit START_FOR_END = table -> {
    for (int at = 0; at < table.length; at += 2) {
      if (table[at] != VarkaBatchArgs.NEVER) {
        table[at] -= Math.abs(VarkaZoneTable.offsetMicros(table[at + 1], true)
            - VarkaZoneTable.offsetMicros(table[at + 1], false));
      }
    }
  };

  /** The instant or the window's end in each bucket is {@code micros} later. */
  static TableEdit moved(long micros) {
    return table -> {
      for (int at = 0; at < table.length; at += 2) {
        table[at] += table[at] == VarkaBatchArgs.NEVER ? 0 : micros;
      }
    };
  }

  /**
   * A window of local times across the edge of a bucket is entered in one of its two buckets: the
   * first, so that the second has the offset after it, or the second, so that the first has the
   * offset before it.
   */
  static TableEdit oneBucket(boolean first) {
    return table -> {
      for (int at = 0; at + 2 < table.length; at += 2) {
        if (table[at] != VarkaBatchArgs.NEVER && table[at] == table[at + 2]) {
          int lost = first ? at + 2 : at;
          long half = first ? table[at + 1] & 0xFFFF_FFFFL : table[at + 1] >>> 32;
          table[lost] = VarkaBatchArgs.NEVER;
          table[lost + 1] = half << 32 | half;
        }
      }
    };
  }

  /** Production's zone data, with {@code edit} made to each step it writes for an instant. */
  static VarkaZoneData.Provider edited(StepEdit edit) {
    return id -> new Edited(VarkaChronoZone.PROVIDER.of(id), edit);
  }

  private record Edited(VarkaZoneData data, StepEdit edit) implements VarkaZoneData {
    @Override
    public String id() {
      return data.id();
    }

    @Override
    public boolean fixed() {
      return data.fixed();
    }

    @Override
    public int changes(long least, long greatest) {
      return data.changes(least, greatest);
    }

    @Override
    public int localChanges(long least, long greatest) {
      return data.localChanges(least, greatest);
    }

    @Override
    public void toLocalArgs(long least, long greatest, int steps, long[] args, int first) {
      long[] before = args.clone();
      data.toLocalArgs(least, greatest, steps, args, first);
      for (int i = 0; i < steps; i++) {
        edit.edit(before, args, first + 1 + 2 * i);
      }
    }

    @Override
    public void toInstantArgs(VarkaVectorIR.Zoned node, long least, long greatest, int steps,
        long[] args, int first) {
      data.toInstantArgs(node, least, greatest, steps, args, first);
    }
  }

  /** Each of {@code ids} answers with the next one's rules, as a driver with other rules would. */
  static VarkaZoneData.Provider nextOnesRules(List<String> ids) {
    return id -> VarkaChronoZone.PROVIDER.of(ids.get((ids.indexOf(id) + 1) % ids.size()));
  }

  /** Fills the first batch of each kernel in each zone, and leaves its arguments to the others. */
  static Filler firstBatchOnly() {
    record Key(String zoneId, VarkaEmitOptions.ZoneForm form) {}
    Set<Key> filled = ConcurrentHashMap.newKeySet();
    return (kernel, zoneId, least, greatest, longArgs) ->
        !filled.add(new Key(zoneId, kernel.form()))
            || VarkaZoneKernels.PRODUCTION.fill(kernel, zoneId, least, greatest, longArgs);
  }
}
