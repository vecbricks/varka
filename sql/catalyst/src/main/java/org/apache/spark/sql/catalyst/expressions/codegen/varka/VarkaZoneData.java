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

import javax.annotation.Nullable;

/**
 * The offsets of one time zone, as the caller of a kernel needs them: how many changes of offset
 * the values of a batch span, and the batch arguments ({@link VarkaBatchArgs}) that carry the
 * offset to the kernel. All times are microseconds. An instant counts from the epoch in UTC, and
 * a local time from 1970-01-01T00:00 on the zone's clock.
 *
 * <p>A change holds from its own instant on: the row at that instant has the new offset. So the
 * changes a range spans are those after its least instant and at or before its greatest one; the
 * offset at the least instant already has a change that falls on it.
 *
 * <p>One object serves every task of a JVM: its answers depend on the arguments alone.
 */
public interface VarkaZoneData {

  /** The zone's id. A provider may resolve the one it was asked for, such as {@code PST}. */
  String id();

  /** Whether the zone has one offset for ever, so that no range of instants spans a change. */
  boolean fixed();

  /**
   * How many changes {@code c} have {@code least < c <= greatest}, both instants. The count may
   * stop at a cap, so that a wide range is not walked to its end. The cap is greater than the steps
   * of any kernel: a count that stopped there fits no kernel, and so the caller that compares the
   * count with its steps never fills arguments for a range of more changes than it was told. Any
   * two longs may be asked; a range whose end is not after its start has none.
   */
  int changes(long least, long greatest);

  /**
   * How many steps a kernel needs for the local times from {@code least} to {@code greatest}: at
   * least the changes whose gap or overlap has a local time of the range. It may stop at a cap as
   * {@link #changes} does, greater than the steps of any kernel, and it is the cap for a range
   * within 36 hours of an end of a long.
   */
  int localChanges(long least, long greatest);

  /**
   * Writes the arguments of a kernel of {@code steps} steps for the instants from {@code least}
   * to {@code greatest}. {@code args[first]} is the offset at {@code least}. Then each change that
   * {@link #changes} counts takes two entries, in order: its instant, and the offset from it on
   * less the one before it. The steps to spare are {@link VarkaBatchArgs#NEVER} and 0. Every one of
   * the {@code 1 + 2 * steps} entries is written, so nothing of an earlier batch stays.
   *
   * @throws IllegalArgumentException if the range spans more than {@code steps} changes
   */
  void toLocalArgs(long least, long greatest, int steps, long[] args, int first);

  /**
   * Writes the zone's {@link VarkaZoneTable} to {@code args} from {@code first} on, all {@link
   * VarkaZoneTable#LONGS} longs of it. It does not depend on a batch, so a caller asks once.
   *
   * @return false if there is no table, and then {@code args} holds none and must not be read:
   *     two changes of the zone are in one bucket, or this object, as by default, makes none
   */
  default boolean toLocalTable(long[] args, int first) {
    return false;
  }

  /**
   * As {@link #toLocalTable}, for the way back: writes the zone's table of local times ({@link
   * VarkaZoneTable#packLocal}), which serves every rule for a gap and an overlap.
   *
   * @return false if there is no such table: the gaps or overlaps of two changes meet one bucket,
   *     or this object, as by default, makes none
   */
  default boolean toInstantTable(long[] args, int first) {
    return false;
  }

  /**
   * Writes the arguments of {@code node}, which turns a local time into its instant, for the local
   * times from {@code least} to {@code greatest}.
   *
   * @throws IllegalArgumentException if {@code node} does not read local times, or if the range
   *     needs more than {@code steps} steps
   */
  void toInstantArgs(VarkaVectorIR.Zoned node, long least, long greatest, int steps,
      long[] args, int first);

  /** Finds the data of a zone by its id. */
  interface Provider {
    /** Serves no zone. */
    Provider NONE = id -> null;

    /** The data of the zone {@code zoneId}, or null for a zone this provider does not serve. */
    @Nullable VarkaZoneData of(String zoneId);
  }
}
