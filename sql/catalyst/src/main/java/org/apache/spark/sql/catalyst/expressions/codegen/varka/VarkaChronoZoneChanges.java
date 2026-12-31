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
import java.util.function.Function;
import javax.annotation.Nullable;

/**
 * One set of zone rules laid out for vector code: the instants of its offset changes in one
 * ascending array, in microseconds, and the offset in force between them, in seconds.
 *
 * <p>{@link ZoneRules} answers one lookup at a time: a search of the changes it stores, and past
 * the last of them the yearly rules, worked out for the year asked. Here the rules are written out
 * once for the 400 years after the stored changes. The Gregorian calendar repeats after 400 years,
 * which are a whole number of weeks, so every later change is one of those moved by whole cycles.
 * A caller asks how many changes a batch's range holds and takes the few numbers a kernel needs,
 * for instants or, under a {@link Rule}, for local times.
 *
 * <p>An entry holds the running JVM's rules and is compared with them when it is built. One that
 * differs is not {@link #served()}, and only {@code served}, {@link #check()} and {@link #fixed()}
 * may be asked of it. An entry's answers never change, so threads share it freely. The layout is
 * that of {@code ZoneData} in the library {@code vechrono} (VARKA-678).
 */
public final class VarkaChronoZoneChanges {

  /** The years after which the calendar, and so the rules, repeat. */
  private static final int CYCLE_YEARS = 400;

  /** The microseconds of a second. A change falls on a whole second. */
  public static final long MICROS = 1_000_000L;

  /** 400 years in microseconds: 146,097 days, a whole number of weeks. */
  public static final long CYCLE_MICROS = 146_097L * 86_400L * MICROS;

  /** The most that a local time is from its instant: 18 hours, {@link ZoneOffset}'s bound. */
  public static final long MAX_OFFSET_MICROS = 64_800L * MICROS;

  /** The count that {@link #changes} and {@link #localChanges} give for so many or more. */
  public static final int MANY = 4096;

  /**
   * How a local time becomes an instant where a change of the offset leaves none, a gap, or two, an
   * overlap. In a gap {@code EARLIER} and {@code KEPT} take the offset before it, so that the time
   * moves later by the gap's length, and {@code GAP_END} takes the instant of the change. In an
   * overlap the offset before it holds, unless {@code KEPT} is given the offset after it to keep.
   * They are {@code LocalDateTime.atZone}, {@code LocalDate.atStartOfDay} at a midnight, and
   * {@code ZonedDateTime.ofLocal}.
   */
  public enum Rule { EARLIER, GAP_END, KEPT }

  /**
   * What the comparison with {@code java.time} at build time counted.
   *
   * @param stored the changes the rules store
   * @param ruleChanges the changes written out from the yearly rules
   * @param gaps the changes held that move the local time forward
   * @param overlaps the changes held that move it back
   * @param closestWindowsSeconds the least local time between the gaps and overlaps of two
   *     neighbouring changes, {@code Long.MAX_VALUE} if no two were compared
   * @param compared the lookups compared with {@code java.time}'s
   * @param failure why the entry is not served, or null when it is
   */
  public record Check(int stored, int ruleChanges, int gaps, int overlaps,
      long closestWindowsSeconds, int compared, @Nullable String failure) {}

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

  private final long wholeMinutesFrom;
  private final long wholeHoursFrom;

  private final Memo instants = new Memo();
  private final Memo locals = new Memo();

  /** An entry over arrays that no one else holds. */
  private VarkaChronoZoneChanges(
      boolean fixed, long[] at, int[] offsetSeconds, int block, long blockEnd, Check check) {
    this.fixed = fixed;
    this.at = at;
    this.offsetSeconds = offsetSeconds;
    this.block = block;
    this.blockEnd = blockEnd;
    this.check = check;
    this.wholeMinutesFrom = wholeFrom(60, at, offsetSeconds, block);
    this.wholeHoursFrom = wholeFrom(3600, at, offsetSeconds, block);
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
    return new VarkaChronoZoneChanges(fixed, new long[0], new int[] {offset}, 0, 0,
        new Check(0, 0, 0, 0, Long.MAX_VALUE, 0, failure));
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

  /** The size of the entry's arrays in bytes, without the tables it keeps. */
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

  /** Where the window of change {@code r} starts: the first local time in its gap or overlap. */
  long loOf(long r) {
    return Math.addExact(atOf(r), Math.min(secondsOf(r), secondsOf(r + 1)) * MICROS);
  }

  /** Where the window of change {@code r} ends: the first local time after its gap or overlap. */
  long hiOf(long r) {
    return Math.addExact(atOf(r), Math.max(secondsOf(r), secondsOf(r + 1)) * MICROS);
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
    requireFits(count, steps);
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

  private static void requireFits(long count, int steps) {
    if (count > steps) {
      throw VarkaErrors.illegalArgument(
          "a range of " + count + " changes does not fit " + steps + " steps");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The local line, whose values are local times as microseconds from 1970-01-01T00:00. A change
  // that moves the clock takes one window of it: the local times that name no instant, or two. No
  // local time is in two windows, which the build checks.

  /** The number of windows that end at or before {@code local}. */
  private long localRank(long local) {
    // A window ends within 18 hours of its change, so only the changes that near are looked at.
    long r = rank(local - MAX_OFFSET_MICROS);
    long end = rank(local + MAX_OFFSET_MICROS);
    while (r < end && hiOf(r) <= local) {
      r++;
    }
    return r;
  }

  /** The number of windows that start at or before {@code local}. */
  private long localStarted(long local) {
    long r = rank(local - MAX_OFFSET_MICROS);
    long end = rank(local + MAX_OFFSET_MICROS);
    while (r < end && loOf(r) <= local) {
      r++;
    }
    return r;
  }

  /** Whether no sum for a local time of the range leaves a long. */
  private static boolean insideClamp(long least, long greatest) {
    return least >= Long.MIN_VALUE + 2 * MAX_OFFSET_MICROS
        && greatest <= Long.MAX_VALUE - 2 * MAX_OFFSET_MICROS;
  }

  /**
   * How many changes a kernel's steps must hold for the local times from {@code least} to {@code
   * greatest}: those whose gap or overlap ends after {@code least} and starts at or before {@code
   * greatest}, at most {@link #MANY}. It is {@code MANY} for a range within 36 hours of an end of
   * a long, which no steps can serve.
   */
  public int localChanges(long least, long greatest) {
    return insideClamp(least, greatest)
        ? (int) Math.min(localChangesBetween(least, greatest), MANY) : MANY;
  }

  /** {@link #localChanges} without the cap, for a range inside the clamp. */
  private long localChangesBetween(long least, long greatest) {
    return greatest < least ? 0 : localStarted(greatest) - localRank(least);
  }

  /**
   * Writes the numbers that turn a local time from {@code least} to {@code greatest} into its
   * instant under {@code rule}, all in microseconds: the offset before the first change, then for
   * each of {@code steps} changes the thresholds of its window and the difference {@code delta} it
   * makes. For a row {@code x}, the instant is {@code x} less that offset and less the {@code
   * delta} of each step that fires.
   *
   * <table>
   * <caption>The numbers of one step, in order</caption>
   * <tr><th>rule</th><th>numbers</th><th>the step fires when</th></tr>
   * <tr><td>{@code EARLIER}</td><td>{@code hi, delta}</td><td>{@code x >= hi}</td></tr>
   * <tr><td>{@code GAP_END}</td><td>{@code hi, lo, delta}</td><td>{@code x >= hi}, after an
   *     {@code x} from {@code lo} to before {@code hi} is made {@code hi}</td></tr>
   * <tr><td>{@code KEPT}</td><td>{@code hi, lo, after, delta}</td><td>{@code x >= hi}, or {@code
   *     x >= lo} and the kept offset is {@code after}</td></tr>
   * </table>
   *
   * <p>{@code GAP_END} has {@code lo = hi} for an overlap, and {@code KEPT} for a gap. A step with
   * no change left has {@code Long.MAX_VALUE} for its thresholds and 0 for the rest. Nothing is
   * allocated.
   *
   * @throws IllegalArgumentException if the range holds more than {@code steps} changes, or is
   *     within 36 hours of an end of a long
   */
  public void toInstantArgs(
      Rule rule, long least, long greatest, int steps, long[] args, int first) {
    if (!insideClamp(least, greatest)) {
      throw VarkaErrors.illegalArgument("a local range within 36 hours of an end of a long");
    }
    long count = localChangesBetween(least, greatest);
    requireFits(count, steps);
    long r = localRank(least);
    int before = secondsOf(r);
    int next = first;
    args[next++] = before * MICROS;
    for (int i = 0; i < steps; i++, r++) {
      boolean real = i < count;
      long lo = real ? loOf(r) : Long.MAX_VALUE;
      long hi = real ? hiOf(r) : Long.MAX_VALUE;
      int after = real ? secondsOf(r + 1) : 0;
      int delta = real ? after - before : 0;
      args[next++] = hi;
      switch (rule) {
        case EARLIER -> {}
        case GAP_END -> args[next++] = delta > 0 ? lo : hi;
        case KEPT -> {
          args[next++] = delta < 0 ? lo : hi;
          args[next++] = after * MICROS;
        }
      }
      args[next++] = delta * MICROS;
      before = after;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // What a kernel is chosen and a table packed by

  /**
   * The instant from which every offset is a whole number of minutes, so that the second of a
   * minute is the same in UTC: {@code Long.MIN_VALUE} if every offset is, {@code Long.MAX_VALUE}
   * if there is no such instant.
   */
  public long wholeMinutesFrom() {
    return wholeMinutesFrom;
  }

  /** As {@link #wholeMinutesFrom}, for hours: the minute of an hour is the same in UTC. */
  public long wholeHoursFrom() {
    return wholeHoursFrom;
  }

  /** The instant of the change that ends the last offset that is no multiple of {@code grain}. */
  private static long wholeFrom(int grain, long[] at, int[] offsetSeconds, int block) {
    int whole = offsetSeconds.length;
    while (whole > 0 && offsetSeconds[whole - 1] % grain == 0) {
      whole--;
    }
    if (whole == 0) {
      return Long.MIN_VALUE;
    }
    // An odd offset inside the cycle comes back in every later one.
    return whole > at.length - block ? Long.MAX_VALUE : at[whole - 1];
  }

  /** The number of changes before {@code instant}. */
  private long rankBefore(long instant) {
    return instant == Long.MIN_VALUE ? 0 : rank(instant - 1);
  }

  /** The number of changes from {@code from} to before {@code until}. */
  private int countIn(long from, long until) {
    return Math.toIntExact(Math.max(0, rankBefore(until) - rankBefore(from)));
  }

  /** The instants of the changes from {@code from} to before {@code until}, in a new array. */
  public long[] changesAt(long from, long until) {
    long first = rankBefore(from);
    var changes = new long[countIn(from, until)];
    Arrays.setAll(changes, i -> atOf(first + i));
    return changes;
  }

  /**
   * The offset before the first change of {@link #changesAt}, then the one after each, in seconds
   * and in a new array.
   */
  public int[] changeOffsets(long from, long until) {
    long first = rankBefore(from);
    var offsets = new int[countIn(from, until) + 1];
    Arrays.setAll(offsets, i -> secondsOf(first + i));
    return offsets;
  }

  /**
   * An array that the entry keeps for its caller: a table of instants packed from its changes. The
   * first call makes it by {@code build}, which must not return null, and other threads wait for
   * it; every later call returns the same array, whatever its {@code build}. No one may write it.
   */
  public long[] memo(Function<VarkaChronoZoneChanges, long[]> build) {
    return instants.get(this, build);
  }

  /** As {@link #memo}, for a second array, a table of local times. Neither is the other's. */
  public long[] localMemo(Function<VarkaChronoZoneChanges, long[]> build) {
    return locals.get(this, build);
  }

  /** An array made once, when it is first asked for. */
  private static final class Memo {

    private volatile @Nullable long[] array;

    long[] get(VarkaChronoZoneChanges data, Function<VarkaChronoZoneChanges, long[]> build) {
      long[] kept = array;
      if (kept == null) {
        synchronized (this) {
          kept = array;
          if (kept == null) {
            kept = Objects.requireNonNull(build.apply(data), "memo");
            array = kept;
          }
        }
      }
      return kept;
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
    private final List<ZoneOffsetTransitionRule> yearly;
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
      this.yearly = stored.isEmpty() ? List.of() : rules.getTransitionRules();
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

    /** The start of {@code year} on the local line. */
    private static long localStartOf(int year) {
      return Math.multiplyExact(
          LocalDateTime.of(year, 1, 1, 0, 0).toEpochSecond(ZoneOffset.UTC), MICROS);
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
      VarkaChronoZoneChanges unchecked =
          data(new Check(0, 0, 0, 0, Long.MAX_VALUE, 0, "not compared yet"));
      String failure = chainFailure();
      int compared = 0;
      if (failure == null) {
        long[] points = points();
        compared = 2 * points.length;
        failure = instantFailure(unchecked, points);
      }
      if (failure == null) {
        failure = cycleFailure();
      }
      long closest = Long.MAX_VALUE;
      if (failure == null) {
        // With yearly rules the first change of the next cycle exists, and its window counts too.
        for (int r = 0; r + 1 < size + (block == 0 ? 0 : 1); r++) {
          // In seconds the difference of any two is a long.
          long between = unchecked.loOf(r + 1) / MICROS - unchecked.hiOf(r) / MICROS;
          closest = Math.min(closest, between);
          if (between < 0 && failure == null) {
            failure = "two windows share a local time at " + Instant.ofEpochSecond(at[r] / MICROS);
          }
        }
      }
      if (failure == null) {
        long[] points = localPoints(unchecked);
        compared += 2 * points.length;
        failure = localFailure(unchecked, points);
      }
      return data(new Check(
          stored.size(), size - stored.size(), gaps, overlaps, closest, compared, failure));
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

    /**
     * As {@link #points}, on the local line: both ends of every window, and each year's start. A
     * rule's change that the entry leaves out, since it is not after the stored ones, counts too:
     * {@code java.time} still reads it for a local time.
     */
    private long[] localPoints(VarkaChronoZoneChanges data) {
      int years = block == 0 ? 0 : CYCLE_YEARS + 2;
      int changes = size + (block == 0 ? 0 : 1);
      long[] points = new long[2 * changes + years + 2 * yearly.size()];
      for (int r = 0; r < changes; r++) {
        points[2 * r] = data.loOf(r);
        points[2 * r + 1] = data.hiOf(r);
      }
      int next = 2 * changes;
      for (int y = 0; y < years; y++) {
        points[next++] = localStartOf(firstYear + y);
      }
      for (ZoneOffsetTransitionRule rule : yearly) {
        ZoneOffsetTransition change = rule.createTransition(firstYear);
        for (LocalDateTime end : List.of(change.getDateTimeBefore(), change.getDateTimeAfter())) {
          points[next++] = Math.multiplyExact(end.toEpochSecond(ZoneOffset.UTC), MICROS);
        }
      }
      return points;
    }

    /**
     * The first of {@code points}, or the microsecond before it, where {@code java.time} differs.
     * It is not the second before: {@code java.time} reads the yearly rules for a local time past
     * the last stored change, be it by a microsecond, so its answer can step inside a second.
     */
    private @Nullable String localFailure(VarkaChronoZoneChanges data, long[] points) {
      for (long point : points) {
        if (!insideClamp(point, point)) {
          throw new ArithmeticException("a window within 36 hours of an end of a long");
        }
        for (long micros = point - 1; micros <= point; micros++) {
          LocalDateTime local = LocalDateTime.ofEpochSecond(Math.floorDiv(micros, MICROS),
              (int) Math.floorMod(micros, MICROS) * 1000, ZoneOffset.UTC);
          if (!sameLocal(data, micros, local)) {
            return "java.time differs at local time " + local;
          }
        }
      }
      return null;
    }

    /** Whether the entry and the rules give one local time the same offsets, or the same gap. */
    private boolean sameLocal(VarkaChronoZoneChanges data, long micros, LocalDateTime local) {
      List<ZoneOffset> valid = rules.getValidOffsets(local);
      long r = data.localRank(micros);
      int before = data.secondsOf(r);
      boolean inside = (block > 0 || r < size) && data.loOf(r) <= micros;
      int after = inside ? data.secondsOf(r + 1) : before;
      if (after > before) {
        return valid.isEmpty()
            && rules.getTransition(local).toEpochSecond() == data.atOf(r) / MICROS;
      }
      return valid.size() == (after < before ? 2 : 1)
          && valid.getFirst().getTotalSeconds() == before
          && valid.getLast().getTotalSeconds() == after;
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
