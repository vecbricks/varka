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

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneOffsetTransitionRule;
import java.time.zone.ZoneRules;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import javax.annotation.Nullable;

/**
 * One set of zone rules laid out for vector code: the instants of its offset changes in one
 * ascending array, in microseconds, and the offset in force between them, in seconds.
 *
 * <p>{@link ZoneRules} answers one lookup at a time: a search of the changes it stores, and past
 * the last of them the yearly rules, worked out for the year asked. Here the rules are written out
 * once for the 400 years after the stored changes. The Gregorian calendar repeats after 400 years,
 * which are a whole number of weeks, so every later change is one of those moved by whole cycles.
 * A caller asks how many changes a batch's range holds and takes the few numbers a kernel needs.
 *
 * <p>An entry holds the running JVM's rules and is compared with them when it is built. One that
 * differs is not {@link #served()}, and only {@code served}, {@link #check()} and {@link #fixed()}
 * may be asked of it. An entry never changes, so threads share it freely. The layout is that of
 * {@code ZoneData} in the library {@code vechrono} (VARKA-678).
 */
public final class VarkaChronoZoneChanges {

  /** The years after which the calendar, and so the rules, repeat. */
  private static final int CYCLE_YEARS = 400;

  /** The microseconds of a second. A change falls on a whole second. */
  public static final long MICROS = 1_000_000L;

  /** 400 years in microseconds: 146,097 days, a whole number of weeks. */
  public static final long CYCLE_MICROS = 146_097L * 86_400L * MICROS;

  /** The count that {@link #changes} gives for any range of so many changes or more. */
  public static final int MANY = 4096;

  /**
   * What the comparison with {@code java.time} at build time counted.
   *
   * @param stored the changes the rules store
   * @param ruleChanges the changes written out from the yearly rules
   * @param gaps the changes held that move the local time forward
   * @param overlaps the changes held that move it back
   * @param compared the lookups compared with {@code java.time}'s
   * @param failure why the entry is not served, or null when it is
   */
  public record Check(int stored, int ruleChanges, int gaps, int overlaps, int compared,
      @Nullable String failure) {}

  private final boolean fixed;

  /** The instants of the changes, ascending: the stored ones, then the rules' written out. */
  private final long[] at;

  /** The offset in force after {@code i} changes; the first holds before every change. */
  private final int[] offsetSeconds;

  /** How many of the last changes are one cycle of the rules; 0 for a zone with no rules. */
  private final int block;

  /** The end of that cycle: from here on, a change is one of the cycle's, moved. */
  private final long blockEnd;

  private final Check check;

  /** An entry over arrays that no one else holds. */
  private VarkaChronoZoneChanges(
      boolean fixed, long[] at, int[] offsetSeconds, int block, long blockEnd, Check check) {
    this.fixed = fixed;
    this.at = at;
    this.offsetSeconds = offsetSeconds;
    this.block = block;
    this.blockEnd = blockEnd;
    this.check = check;
  }

  /**
   * Lays out {@code rules} and compares the result with them. Never throws for rules that are not
   * null: an entry that cannot be right is returned not {@link #served()}, with the reason in its
   * {@link #check()}.
   */
  public static VarkaChronoZoneChanges build(ZoneRules rules) {
    Objects.requireNonNull(rules, "rules");
    if (rules.isFixedOffset()) {
      return changeless(true, rules.getOffset(Instant.EPOCH).getTotalSeconds(), null);
    }
    try {
      return new Builder(rules).build();
    } catch (ArithmeticException e) {
      return changeless(false, 0, "a change outside a long of microseconds");
    } catch (DateTimeException e) {
      return changeless(false, 0, "java.time threw " + e.getClass().getSimpleName());
    }
  }

  /** An entry of one offset: a fixed zone's, or that of rules refused for {@code failure}. */
  private static VarkaChronoZoneChanges changeless(
      boolean fixed, int offset, @Nullable String failure) {
    return new VarkaChronoZoneChanges(
        fixed, new long[0], new int[] {offset}, 0, 0, new Check(0, 0, 0, 0, 0, failure));
  }

  // ---------------------------------------------------------------------------------------------
  // What an entry is

  /** Whether the zone has one offset for ever, as {@link ZoneRules#isFixedOffset()} says. */
  public boolean fixed() {
    return fixed;
  }

  /** Whether the entry equals {@code java.time} and may be used. */
  public boolean served() {
    return check.failure() == null;
  }

  /** What the build compared, and why the entry is not served if it is not. */
  public Check check() {
    return check;
  }

  /** The number of changes held; the changes past them repeat the last cycle. */
  public int size() {
    return at.length;
  }

  /** The size of the entry's arrays in bytes. */
  public long bytes() {
    return (long) at.length * Long.BYTES + (long) offsetSeconds.length * Integer.BYTES;
  }

  // ---------------------------------------------------------------------------------------------
  // The changes as one endless ascending sequence, numbered from 0

  /** How many of the changes held, the last ones, repeat every 400 years; 0 for none. */
  int block() {
    return block;
  }

  /** The number of changes at or before {@code instant}. */
  long rank(long instant) {
    if (block == 0 || instant < blockEnd) {
      return held(instant);
    }
    // The difference is under 2^64, so the unsigned quotient is exact for every long.
    long cycles = 1 + Long.divideUnsigned(instant - blockEnd, CYCLE_MICROS);
    return cycles * block + held(instant - cycles * CYCLE_MICROS);
  }

  /** The number of the changes held that are at or before {@code instant}. */
  private int held(long instant) {
    int i = Arrays.binarySearch(at, instant);
    return i >= 0 ? i + 1 : -i - 1;
  }

  /** The instant of change {@code r}, which must exist and be a long. */
  long atOf(long r) {
    if (r < at.length) {
      return at[(int) r];
    }
    int first = at.length - block;
    long past = r - first;
    return at[first + (int) (past % block)] + past / block * CYCLE_MICROS;
  }

  /** The offset in force after {@code r} changes, in seconds. */
  int secondsOf(long r) {
    if (r <= at.length) {
      return offsetSeconds[(int) r];
    }
    int first = at.length - block;
    return offsetSeconds[first + (int) ((r - first) % block)];
  }

  // ---------------------------------------------------------------------------------------------
  // The instant line, whose values are microseconds since the epoch in UTC. Every long is one.

  /** The offset in force at an instant, in seconds: {@code java.time}'s, for every long. */
  public int offsetSecondsAt(long instant) {
    return secondsOf(rank(instant));
  }

  /**
   * How many changes a kernel's steps must hold for the instants from {@code least} to {@code
   * greatest}: those after {@code least} and at or before {@code greatest}, at most {@link #MANY}.
   */
  public int changes(long least, long greatest) {
    return (int) Math.min(changesBetween(least, greatest), MANY);
  }

  /** {@link #changes} without the cap. */
  private long changesBetween(long least, long greatest) {
    return greatest <= least ? 0 : rank(greatest) - rank(least);
  }

  /**
   * Writes the numbers that turn an instant from {@code least} to {@code greatest} into its local
   * time, all in microseconds: the offset at {@code least}, then for each of {@code steps} changes
   * its instant and the difference it makes. For each row {@code x} in the range,
   *
   * <pre>{@code local = x + args[first] + sum of (x >= args[first + 1 + 2 * i]
   *     ? args[first + 2 + 2 * i] : 0) for i from 0 to steps - 1}</pre>
   *
   * <p>A step with no change left is {@code Long.MAX_VALUE} and 0. Nothing is allocated.
   *
   * @throws IllegalArgumentException if the range holds more than {@code steps} changes
   */
  public void toLocalArgs(long least, long greatest, int steps, long[] args, int first) {
    // Not the capped count of changes(), under which MANY steps would seem to hold any range.
    long count = changesBetween(least, greatest);
    if (count > steps) {
      throw new IllegalArgumentException(
          "a range of " + count + " changes does not fit " + steps + " steps");
    }
    long r = rank(least);
    int offset = secondsOf(r);
    args[first] = offset * MICROS;
    for (int i = 0; i < count; i++, r++) {
      int after = secondsOf(r + 1);
      args[first + 1 + 2 * i] = atOf(r);
      args[first + 2 + 2 * i] = (after - offset) * MICROS;
      offset = after;
    }
    for (int i = (int) count; i < steps; i++) {
      args[first + 1 + 2 * i] = Long.MAX_VALUE;
      args[first + 2 + 2 * i] = 0;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Building

  /**
   * The arrays while they are written, and the comparison with the rules they came from. Every
   * product and sum of instants is exact or throws an {@link ArithmeticException}.
   */
  private static final class Builder {

    private final ZoneRules rules;
    private final List<ZoneOffsetTransition> stored;
    private final long[] at;
    private final int[] offsets;

    /** The offset each change starts from, as the change itself says. */
    private final int[] offsetsBefore;

    /** The year the first instant past the stored changes is read in, and the offset it uses. */
    private final int firstYear;
    private final ZoneOffset yearOffset;

    private final int block;
    private int size;

    /** Writes the changes out: the stored ones, the rest of their last year, and one cycle. */
    Builder(ZoneRules rules) {
      this.rules = rules;
      this.stored = rules.getTransitions();
      // With no stored change java.time never reads the rules, so neither is one written here.
      List<ZoneOffsetTransitionRule> yearly =
          stored.isEmpty() ? List.of() : rules.getTransitionRules();
      this.block = yearly.size() * CYCLE_YEARS;
      int most = stored.size() + yearly.size() + block;
      this.at = new long[most];
      this.offsets = new int[most + 1];
      this.offsetsBefore = new int[most];
      offsets[0] = stored.isEmpty()
          ? rules.getOffset(Instant.EPOCH).getTotalSeconds()
          : stored.getFirst().getOffsetBefore().getTotalSeconds();
      for (ZoneOffsetTransition change : stored) {
        add(change);
      }
      if (yearly.isEmpty()) {
        this.firstYear = 0;
        this.yearOffset = ZoneOffset.UTC;
        return;
      }
      // Past the stored changes java.time takes the year at the offset after the last of them,
      // not at the offset in force, and scans that year's changes in the rules' order.
      long last = stored.getLast().toEpochSecond();
      this.yearOffset = stored.getLast().getOffsetAfter();
      this.firstYear = LocalDateTime.ofEpochSecond(last + 1, 0, yearOffset).getYear();
      for (ZoneOffsetTransitionRule rule : yearly) {
        ZoneOffsetTransition change = rule.createTransition(firstYear);
        if (change.toEpochSecond() > last) {
          add(change);
        }
      }
      for (int year = firstYear + 1; year <= firstYear + CYCLE_YEARS; year++) {
        for (ZoneOffsetTransitionRule rule : yearly) {
          add(rule.createTransition(year));
        }
      }
    }

    /** Writes one change after those written. */
    private void add(ZoneOffsetTransition change) {
      at[size] = Math.multiplyExact(change.toEpochSecond(), MICROS);
      offsetsBefore[size] = change.getOffsetBefore().getTotalSeconds();
      offsets[++size] = change.getOffsetAfter().getTotalSeconds();
    }

    /** The instant from which {@code java.time} reads the rules for {@code year}. */
    private long startOf(int year) {
      return Math.multiplyExact(
          LocalDateTime.of(year, 1, 1, 0, 0).toEpochSecond(yearOffset), MICROS);
    }

    /** The entry over the changes written, with what the check found. */
    private VarkaChronoZoneChanges data(Check check) {
      long end = block == 0 ? 0 : Math.addExact(startOf(firstYear + 1), CYCLE_MICROS);
      return new VarkaChronoZoneChanges(false, Arrays.copyOf(at, size),
          Arrays.copyOf(offsets, size + 1), block, end, check);
    }

    /** Checks the changes written, up to the first failure, and gives the entry. */
    VarkaChronoZoneChanges build() {
      int gaps = 0;
      int overlaps = 0;
      for (int i = 0; i < size; i++) {
        gaps += offsets[i + 1] > offsets[i] ? 1 : 0;
        overlaps += offsets[i + 1] < offsets[i] ? 1 : 0;
      }
      String failure = chainFailure();
      int compared = 0;
      if (failure == null) {
        long[] points = points();
        compared = 2 * points.length;
        failure = instantFailure(data(new Check(0, 0, 0, 0, 0, "not compared yet")), points);
      }
      if (failure == null) {
        failure = cycleFailure();
      }
      return data(new Check(
          stored.size(), size - stored.size(), gaps, overlaps, compared, failure));
    }

    /** The changes must rise, and each must start from the offset the one before it left. */
    private @Nullable String chainFailure() {
      for (int i = 1; i < size; i++) {
        if (at[i] <= at[i - 1]) {
          return "changes out of order at " + Instant.ofEpochSecond(at[i] / MICROS);
        }
      }
      for (int i = 0; i < size; i++) {
        if (offsetsBefore[i] != offsets[i]) {
          return "a change's offset before is not the offset in force at "
              + Instant.ofEpochSecond(at[i] / MICROS);
        }
      }
      return null;
    }

    /**
     * Where the entry's answer or {@code java.time}'s can step: at every change, the first of the
     * next cycle included, and at the start of each year the rules are read for. Between two
     * neighbours of these both are constant, so equality at each and one second before it is
     * equality everywhere to the end of the first cycle, and past it both repeat.
     */
    private long[] points() {
      if (block == 0) {
        return Arrays.copyOf(at, size);
      }
      long[] points = Arrays.copyOf(at, size + 1 + CYCLE_YEARS + 1);
      points[size] = Math.addExact(at[size - block], CYCLE_MICROS);
      for (int y = 0; y <= CYCLE_YEARS; y++) {
        points[size + 1 + y] = startOf(firstYear + 1 + y);
      }
      return points;
    }

    /** The first of {@code points}, or the second before it, where {@code java.time} differs. */
    private @Nullable String instantFailure(VarkaChronoZoneChanges data, long[] points) {
      for (long point : points) {
        for (long second = point / MICROS - 1; second <= point / MICROS; second++) {
          Instant instant = Instant.ofEpochSecond(second);
          int offset = data.offsetSecondsAt(Math.multiplyExact(second, MICROS));
          if (rules.getOffset(instant).getTotalSeconds() != offset) {
            return "java.time differs at instant " + instant;
          }
        }
      }
      return null;
    }

    /** What reducing an instant by whole cycles rests on. */
    private @Nullable String cycleFailure() {
      if (block == 0) {
        return null;
      }
      int first = size - block;
      long start = startOf(firstYear + 1);
      for (int i = stored.size(); i < size; i++) {
        boolean inCycle = at[i] >= start && at[i] < start + CYCLE_MICROS;
        if (inCycle != (i >= first)) {
          return "a rule change outside its cycle at " + Instant.ofEpochSecond(at[i] / MICROS);
        }
      }
      return offsets[size] == offsets[first] ? null : "a cycle that does not end as it starts";
    }
  }
}
