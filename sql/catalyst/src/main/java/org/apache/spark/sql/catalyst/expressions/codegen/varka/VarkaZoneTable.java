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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;

/**
 * The offsets of a zone from 1900 to 2100 as a table that a kernel looks each row up in, for a
 * batch of instants that spans more changes of offset than a kernel has steps for. A lookup costs
 * the same at any number of changes.
 *
 * <p>The range is cut into buckets of 2^39 microseconds, about 6.4 days, and a zone has a table
 * only if no bucket holds two of its changes. A bucket is two longs. The first is the instant of
 * its change, or {@link VarkaBatchArgs#NEVER}. The second, its {@link #word}, holds the offset
 * before the change in its high half and the one from it on in its low half. A bucket with no
 * change holds the offset in force in both halves. A table is a run of {@link #LONGS} longs inside
 * a kernel's {@code longArgs}, as every program of {@link VarkaBatchArgs} is.
 *
 * <p>The layout is that of {@code ZoneTable} for microseconds in the library {@code vechrono}.
 * {@code sql/varka/proofs/zone_bucket.smt2} proves that no long reads outside the table, and that a
 * word gives its two offsets back.
 *
 * <p>A zone has a second table, of the same size and the same buckets, for the way back: {@link
 * #packLocal} writes it, and its buckets are of local times. A change is not one point of that line
 * but a window, the local times it skips (a gap) or repeats (an overlap): from the change's instant
 * plus the lesser of its two offsets to before the instant plus the greater. A bucket that meets
 * the window holds the window's end where the table of instants has the change, and the same word.
 * The start is the end less the difference of the offsets. A window can meet two buckets, and then
 * both hold it. {@code sql/varka/proofs/zone_local_bucket.smt2} proves that each rule for a gap and
 * an overlap reads its instant from that.
 */
public final class VarkaZoneTable {

  /** An instant's bucket is its distance from {@link #ORIGIN}, shifted right by this. */
  public static final int SHIFT = 39;

  /** 1900-01-01T00:00:00Z in microseconds, the first instant of the table. */
  public static final long ORIGIN = -2_208_988_800_000_000L;

  /** 2100-01-01T00:00:00Z in microseconds, the first instant past the table. */
  public static final long LIMIT = 4_102_444_800_000_000L;

  /**
   * The buckets of a table: those of the range, and a spare one past them. The spare one is what
   * most instants outside the range are clamped to, and no instant inside it reads it.
   */
  public static final int BUCKETS = (int) ((LIMIT - ORIGIN) >>> SHIFT) + 2;

  /** The longs of a table, two for each bucket. */
  public static final int LONGS = 2 * BUCKETS;

  /**
   * A word holds its offsets in units of 64 microseconds, 2 to this power. In microseconds an
   * offset needs 38 bits, more than half a word. A second is a whole number of these units, and
   * the shift that brings half a word down also turns the units into microseconds.
   */
  public static final int UNIT_SHIFT = 6;

  /** The units of {@link #UNIT_SHIFT} in a second. */
  public static final int UNITS_A_SECOND = 15_625;

  /** A change before this has no local time in the table: its window ends by {@link #ORIGIN}. */
  public static final long LOCAL_CHANGES_FROM = ORIGIN - VarkaBatchArgs.MAX_OFFSET_MICROS;

  /** Nor has a change from this on: its window starts at {@link #LIMIT} or later. */
  public static final long LOCAL_CHANGES_UNTIL = LIMIT + VarkaBatchArgs.MAX_OFFSET_MICROS;

  private static final int MAX_OFFSET_SECONDS =
      (int) (VarkaBatchArgs.MAX_OFFSET_MICROS / VarkaChronoZoneChanges.MICROS);

  /** Why {@link VarkaEmitOptions.ZoneForm#TABLE} has no count of steps. */
  public static final String NO_STEPS_REASON = "the table form has no steps";

  private VarkaZoneTable() {
  }

  /**
   * Whether C2 compiles no gather of longs on {@code host}, so that a kernel that reads a table
   * runs its gathers as Java and allocates: an x86 host of two long lanes, and an AArch64 one
   * without SVE. A feature list that was not read says nothing against the host.
   */
  public static boolean gatherFallsBack(VarkaHostIsa.Reading host) {
    return VarkaKernelPlan.twoLaneMasksFallBack(host)
        || (VarkaHostIsa.AARCH64.equals(host.arch()) && host.readable()
            && !VarkaHostIsa.hasFeature(host.features(), "sve"));
  }

  /**
   * Whether a table answers every instant from {@code least} to {@code greatest}. One outside it is
   * given the offset of some bucket, which may be wrong, so a batch with such a live row must not
   * be answered from the table.
   */
  public static boolean covers(long least, long greatest) {
    return least >= ORIGIN && greatest < LIMIT;
  }

  /** The bucket of an instant. One out of the range has some bucket of the table. */
  public static int index(long instant) {
    // The subtraction may wrap. The shift leaves 25 bits of any long, so the cast keeps them.
    return Math.min((int) ((instant - ORIGIN) >>> SHIFT), BUCKETS - 1);
  }

  /**
   * The second long of a bucket.
   *
   * @throws IllegalArgumentException if an offset is more than 18 hours either way
   */
  public static long word(int beforeSeconds, int afterSeconds) {
    return ((long) units(beforeSeconds) << 32) | (units(afterSeconds) & 0xFFFF_FFFFL);
  }

  private static int units(int offsetSeconds) {
    if (Math.abs((long) offsetSeconds) > MAX_OFFSET_SECONDS) {
      throw VarkaErrors.illegalArgument("an offset of " + offsetSeconds + " s");
    }
    return offsetSeconds * UNITS_A_SECOND;
  }

  /** The offset that a word holds from the bucket's change on, or before it, in microseconds. */
  public static long offsetMicros(long word, boolean after) {
    // The half at the top of the long, then down again with its sign, but for the unit's shift.
    return ((after ? word : word >>> 32) << 32) >> (32 - UNIT_SHIFT);
  }

  /**
   * The local time of an instant that the table at {@code args[first]} {@link #covers}: what each
   * lane of a kernel computes.
   */
  public static long toLocal(long[] args, int first, long instant) {
    int at = first + 2 * index(instant);
    return instant + offsetMicros(args[at + 1], instant >= args[at]);
  }

  /**
   * The instant of a local time that the table of local times at {@code args[first]} {@link
   * #covers}, by {@code rule}: what each lane of a kernel computes.
   */
  public static long toInstant(Resolve rule, long[] args, int first, long local) {
    int at = first + 2 * index(local);
    long end = args[at];
    long before = offsetMicros(args[at + 1], false);
    long after = offsetMicros(args[at + 1], true);
    return switch (rule) {
      case EARLIER -> local - (local >= end ? after : before);
      // A time in a gap counts as the gap's start, whose instant by the offset before it is the
      // change's. An overlap has its end there, which no time before the end is cut to.
      case GAP_END -> local >= end ? local - after
          : Math.min(local, end - Math.max(after - before, 0)) - before;
    };
  }

  /** As {@link #toInstant}, by the offset {@code kept} in an overlap that has it. */
  public static long toInstantKept(long[] args, int first, long local, long kept) {
    int at = first + 2 * index(local);
    long before = offsetMicros(args[at + 1], false);
    long after = offsetMicros(args[at + 1], true);
    // From the start of an overlap on, but from the end of a gap.
    long from = kept == after ? args[at] - Math.max(before - after, 0) : args[at];
    return local - (local >= from ? after : before);
  }

  /**
   * Writes the table of a zone to {@code args} from {@code first} on, all {@link #LONGS} of it.
   * It allocates nothing, and it is meant to run once for a zone and not for a batch.
   *
   * @param at the instants of the zone's changes from {@link #ORIGIN} to before {@link #LIMIT},
   *     ascending
   * @param offsetSeconds the offset before the first of them, then the one from each on
   * @return false if two changes are in one bucket. The zone then has no table, and what was
   *     written is not one.
   * @throws IllegalArgumentException if a change is out of the range or out of order, or if there
   *     is not one offset more than there are changes
   */
  public static boolean pack(long[] at, int[] offsetSeconds, long[] args, int first) {
    requireOneOffsetMore(at, offsetSeconds);
    for (int i = 0; i < at.length; i++) {
      if (!covers(at[i], at[i]) || (i > 0 && at[i] <= at[i - 1])) {
        throw VarkaErrors.illegalArgument("a change out of range or out of order: " + at[i]);
      }
    }
    int next = 0;
    for (int bucket = 0; bucket < BUCKETS; bucket++) {
      boolean change = inBucket(at, next, bucket);
      args[first + 2 * bucket] = change ? at[next] : VarkaBatchArgs.NEVER;
      args[first + 2 * bucket + 1] =
          word(offsetSeconds[next], offsetSeconds[change ? next + 1 : next]);
      next += change ? 1 : 0;
      if (inBucket(at, next, bucket)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Writes the table of a zone's local times, as {@link #pack} writes that of its instants.
   *
   * @param at the instants of the zone's changes from {@link #LOCAL_CHANGES_FROM} to before {@link
   *     #LOCAL_CHANGES_UNTIL}, ascending. Those with no local time in the table are passed over.
   * @param offsetSeconds the offset before the first of them, then the one from each on
   * @return false if some bucket meets the windows of two changes. The zone then has no such table,
   *     and what was written is not one.
   * @throws IllegalArgumentException if a change is out of the range, if a window starts before the
   *     end of the one before it, or if there is not one offset more than there are changes
   */
  public static boolean packLocal(long[] at, int[] offsetSeconds, long[] args, int first) {
    requireOneOffsetMore(at, offsetSeconds);
    for (int i = 0; i < at.length; i++) {
      if (at[i] < LOCAL_CHANGES_FROM || at[i] >= LOCAL_CHANGES_UNTIL
          || (i > 0 && windowStart(at, offsetSeconds, i) < windowEnd(at, offsetSeconds, i - 1))) {
        throw VarkaErrors.illegalArgument("a change out of range or out of order: " + at[i]);
      }
    }
    int next = 0;
    while (next < at.length && windowEnd(at, offsetSeconds, next) <= ORIGIN) {
      next++;
    }
    int count = at.length;
    while (count > next && windowStart(at, offsetSeconds, count - 1) >= LIMIT) {
      count--;
    }
    for (int bucket = 0; bucket < BUCKETS; bucket++) {
      long bucketEnd = ORIGIN + ((bucket + 1L) << SHIFT);
      // No window before this one reaches into the bucket.
      boolean change = next < count && windowStart(at, offsetSeconds, next) < bucketEnd;
      long end = change ? windowEnd(at, offsetSeconds, next) : VarkaBatchArgs.NEVER;
      args[first + 2 * bucket] = end;
      args[first + 2 * bucket + 1] =
          word(offsetSeconds[next], offsetSeconds[change ? next + 1 : next]);
      if (change && end <= bucketEnd) {
        next++;
        if (next < count && windowStart(at, offsetSeconds, next) < bucketEnd) {
          return false;
        }
      }
    }
    return true;
  }

  /** The first local time that change {@code i} skips or repeats. */
  private static long windowStart(long[] at, int[] offsetSeconds, int i) {
    return at[i] + Math.min(offsetSeconds[i], offsetSeconds[i + 1]) * VarkaChronoZoneChanges.MICROS;
  }

  /** The first local time past those that change {@code i} skips or repeats. */
  private static long windowEnd(long[] at, int[] offsetSeconds, int i) {
    return at[i] + Math.max(offsetSeconds[i], offsetSeconds[i + 1]) * VarkaChronoZoneChanges.MICROS;
  }

  private static void requireOneOffsetMore(long[] at, int[] offsetSeconds) {
    if (offsetSeconds.length != at.length + 1) {
      throw VarkaErrors.illegalArgument(
          offsetSeconds.length + " offsets for " + at.length + " changes");
    }
  }

  private static boolean inBucket(long[] at, int next, int bucket) {
    return next < at.length && index(at[next]) == bucket;
  }
}
