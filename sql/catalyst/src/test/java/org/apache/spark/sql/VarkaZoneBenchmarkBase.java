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

package org.apache.spark.sql;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;

import jdk.incubator.vector.LongVector;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZone;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneData;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneIndexMap;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneTable;

/**
 * What the benchmarks of time zone kernels over {@code America/Los_Angeles} share: the columns, the
 * calls of one batch, the check against {@code java.time} and the sweep of stack depths, whose
 * median is the reading ({@link VarkaZoneStepBenchmark} says why).
 *
 * <p>A host where C2 compiles no gather of longs is refused: there the table is no choice. A timed
 * run needs {@link VarkaStackSweepBenchmark#EXCLUDE_FLAG}. A dry run emits, checks and settles
 * every kernel and sweeps four depths.
 */
abstract class VarkaZoneBenchmarkBase extends VarkaBenchmarkBase {

  /** The rows of a batch, Spark's {@code COLUMN_BATCH_SIZE}. */
  static final int CHUNK = VarkaHyperbolicPortBenchmark.CHUNK;

  /** The rows of a drive, which the sweep divides a timing by. */
  private static final int ROWS = VarkaHyperbolicPortBenchmark.BUFFER_ROWS;

  private static final int WARM_CALLS = 20_000;

  /** How many of a span's changes a column has rows of its own for. */
  private static final int MOST_CHANGES = 32;

  static final String ZONE = "America/Los_Angeles";
  static final ZoneId ZONE_ID = ZoneId.of(ZONE);

  /**
   * The values of a column, uniform from {@code from} to before {@code until}, and how many times
   * the zone's offset changes between them. They are instants, or local times written as if in UTC.
   */
  enum Span {
    DAYS_297("297 days, 2 changes", micros("2021-02-01T00:00:00Z"), 297),
    DAYS_1389("1389 days, 8 changes", micros("2021-02-01T00:00:00Z"), 1389),
    TEN_YEARS("ten years", micros("2015-01-01T00:00:00Z"), 3653),
    WHOLE_TABLE("1900 to 2100", VarkaZoneTable.ORIGIN,
        (VarkaZoneTable.LIMIT - VarkaZoneTable.ORIGIN) / 86_400_000_000L);

    final String label;
    final long from;
    final long until;

    Span(String label, long from, long days) {
      this.label = label;
      this.from = from;
      this.until = from + days * 86_400_000_000L;
    }

    private static long micros(String instant) {
      return Instant.parse(instant).getEpochSecond() * 1_000_000L;
    }
  }

  /** The longs of one batch with no null, and the least and the greatest of them. */
  record Column(MemorySegment values, long least, long greatest) {
    long at(int row) {
      return values.get(ValueLayout.JAVA_LONG, row * 8L);
    }
  }

  /**
   * A column that a kernel writes, {@code bytes} a value, its validity, and what each row must be.
   */
  record Output(MemorySegment values, MemorySegment validity, int bytes, long[] want) {
    /** A column of {@code bytes} a value, 4 or 8. */
    static Output of(int bytes, long[] want, Arena arena) {
      // A word-writing kernel owns the whole last word of its validity.
      return new Output(arena.allocate((long) CHUNK * bytes, 64),
          arena.allocate(CHUNK / 8 + 8, 64), bytes, want);
    }

    private long at(int row) {
      return bytes == Long.BYTES ? values.get(ValueLayout.JAVA_LONG, row * 8L)
          : values.get(ValueLayout.JAVA_INT, row * 4L);
    }

    private boolean isNull(int row) {
      return (validity.get(ValueLayout.JAVA_BYTE, row / 8) >> (row % 8) & 1) == 0;
    }
  }

  /** An emitted kernel, and the bytes of its class. */
  record Emitted(VarkaFusedKernel kernel, byte[] bytes) {}

  /** The arguments of one call of a kernel, which every batch passes again. */
  record Call(VarkaFusedKernel kernel, long[] src, long[] srcValidity, int[] nulls, long[] dst,
      long[] dstValidity, int[] ints, long[] longs, long scratch) {

    /** A call that reads {@code src} and writes {@code dst}, with the literals given. */
    static Call of(VarkaFusedKernel kernel, List<MemorySegment> src, List<Output> dst,
        int[] intLiterals, long[] longs) {
      return new Call(kernel, src.stream().mapToLong(MemorySegment::address).toArray(),
          new long[src.size()], new int[src.size()],
          dst.stream().mapToLong(o -> o.values().address()).toArray(),
          dst.stream().mapToLong(o -> o.validity().address()).toArray(),
          VarkaZoneIndexMap.fit(kernel, intLiterals, CHUNK), longs,
          VarkaEmitterTestSupport.scratch(kernel, CHUNK));
    }

    private int run() {
      return kernel.run(src, srcValidity, nulls, dst, dstValidity, ints, longs, CHUNK, scratch);
    }
  }

  /** One arm: the kernels that a batch calls in turn, and the columns they leave. */
  record Drive(String label, List<Call> calls, List<Output> outputs) implements Runnable {

    @Override
    public void run() {
      int status = 0;
      for (int row = 0; row < ROWS; row += CHUNK) {
        for (int i = 0; i < calls.size(); i++) {
          status |= calls.get(i).run();
        }
      }
      if (status != 0) {
        throw requirementFailed(label + " declined a batch: status " + status);
      }
    }

    /** Fails the run unless every row of every output is what {@code java.time} says. */
    void check() {
      for (Output o : outputs) {
        o.values().fill((byte) 0);
        o.validity().fill((byte) 0);
      }
      run();
      for (int o = 0; o < outputs.size(); o++) {
        for (int row = 0; row < CHUNK; row++) {
          long got = outputs.get(o).at(row);
          long want = outputs.get(o).want()[row];
          boolean isNull = outputs.get(o).isNull(row);
          if (got != want || isNull) {
            throw requirementFailed(label + ", output " + o + ", row " + row + ": "
                + (isNull ? "null" : got) + ", not " + want);
          }
        }
      }
    }
  }

  private final VarkaGeneratedClassLoader loader =
      new VarkaGeneratedClassLoader(getClass().getClassLoader());
  private final Map<String, Double> medians = new LinkedHashMap<>();
  private int nextId = 0;

  /** The arms, each under a label of its own, in the order they are timed. */
  abstract List<Drive> drives(Arena arena);

  /** Prints the ratios the benchmark is for, by {@link #ratio}. */
  abstract void ratios();

  /** The median of one arm over another's. */
  final double ratio(String arm, String base) {
    return medians.get(arm) / medians.get(base);
  }

  /** Emits a kernel of the longs that {@code inputs} columns hold. */
  final Emitted emit(List<VarkaVectorIR> outputs, int inputs, int literals,
      VarkaEmitOptions options) {
    int id = nextId++;
    claimCaseId(id);
    String name = "org.apache.spark.sql.varka.execution." + getClass().getSimpleName() + id;
    byte[] bytes = VarkaLoopEmitter.emit(name, outputs, inputs, literals, null, null, options);
    VarkaFusedKernel kernel = defineKernel(loader, name, bytes);
    // Watched before it first runs, so that the witness sees its every compile.
    VarkaTierWitness.get().watch(name);
    return new Emitted(kernel, bytes);
  }

  /**
   * The options a session on this host emits with by default. The level says how a long is divided
   * by a constant, and is chosen as {@code VarkaSessionEmit.resolve} in sql/core chooses it: 2
   * where the conversions to double fall back to Java and the long vector is 256 bits or wider, 3
   * where they are instructions.
   */
  static VarkaEmitOptions sessionOptions() {
    VarkaHostIsa.Reading host = VarkaHostIsa.host();
    if (host.conversionsFallBack()) {
      return host.longBits() >= 256
          ? VarkaEmitOptions.DEFAULTS.withUseAVX(2) : VarkaEmitOptions.DEFAULTS;
    }
    return host.conversionsAreInstructions()
        ? VarkaEmitOptions.DEFAULTS.withUseAVX(3) : VarkaEmitOptions.DEFAULTS;
  }

  /**
   * A column over {@code span}, in no order, but for its first rows. Those are around the first
   * changes of the span, four a change: the instant before it and that of it, and twice the middle
   * of the local times that it skips or repeats, where the rules of a local time differ. Uniform
   * values would hardly ever fall there. They are too few to move a time.
   */
  static Column column(Span span, long seed, Arena arena) {
    MemorySegment values = arena.allocate(CHUNK * 8L, 64);
    long[] around = aroundChanges(span);
    var rnd = new SplittableRandom(seed);
    long least = Long.MAX_VALUE;
    long greatest = Long.MIN_VALUE;
    for (int row = 0; row < CHUNK; row++) {
      long value = row < around.length ? around[row] : rnd.nextLong(span.from, span.until);
      values.set(ValueLayout.JAVA_LONG, row * 8L, value);
      least = Math.min(least, value);
      greatest = Math.max(greatest, value);
    }
    return new Column(values, least, greatest);
  }

  private static long[] aroundChanges(Span span) {
    var rows = new ArrayList<Long>();
    ZoneOffsetTransition change =
        ZONE_ID.getRules().nextTransition(Instant.ofEpochSecond(span.from / 1_000_000L));
    for (int c = 0; c < MOST_CHANGES && change != null
        && change.toEpochSecond() < span.until / 1_000_000L; c++) {
      long at = change.toEpochSecond() * 1_000_000L;
      long middle = (microsOf(change.getDateTimeBefore(), ZoneOffset.UTC)
          + microsOf(change.getDateTimeAfter(), ZoneOffset.UTC)) / 2;
      rows.addAll(List.of(at - 1, at, middle, middle));
      change = ZONE_ID.getRules().nextTransition(change.getInstant());
    }
    return rows.stream().mapToLong(Long::longValue).toArray();
  }

  /**
   * The long arguments of a kernel of {@code outputs} over {@code columns}, as the runner fills
   * them: the literals, then the program of each zone node. Every zone of the kernel is
   * {@link #ZONE}.
   */
  static long[] longArgs(List<VarkaVectorIR> outputs, List<Long> literals, int numLiterals,
      VarkaEmitOptions options, List<Column> columns) {
    List<VarkaBatchArgs.Program> programs = VarkaBatchArgs.layout(outputs, numLiterals, options);
    long[] args = VarkaBatchArgs.argsLength(
        literals.stream().mapToLong(Long::longValue).toArray(), numLiterals, programs);
    ZoneForm form = options.zoneForm();
    for (VarkaBatchArgs.Program program : programs) {
      VarkaZoneData zone = VarkaBatchArgs.dataOf(program.node(), VarkaChronoZone.of(ZONE));
      if (form == ZoneForm.TABLE) {
        require(zone.toLocalTable(args, program.first()), ZONE + " has no table");
      } else {
        Column c = columns.get(VarkaBatchArgs.operandColumn(program.node()));
        zone.toLocalArgs(c.least(), c.greatest(), form.steps(), args, program.first());
      }
    }
    return args;
  }

  /** The date and time that {@code micros} are since 1970, with no zone. */
  static LocalDateTime dateTime(long micros) {
    return LocalDateTime.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
        (int) Math.floorMod(micros, 1_000_000L) * 1000, ZoneOffset.UTC);
  }

  /** The local time in {@link #ZONE} of an instant, by {@code java.time}. */
  static LocalDateTime localOf(long instant) {
    return dateTime(instant).atOffset(ZoneOffset.UTC).atZoneSameInstant(ZONE_ID).toLocalDateTime();
  }

  /** The microseconds from 1970 to {@code time} at {@code offset}. */
  static long microsOf(LocalDateTime time, ZoneOffset offset) {
    return time.toEpochSecond(offset) * 1_000_000L + time.getNano() / 1000;
  }

  @Override
  public final void runBenchmarkSuite(String[] mainArgs) {
    String exclude = VarkaStackSweepBenchmark.EXCLUDE_FLAG;
    require(dryRun() || ManagementFactory.getRuntimeMXBean().getInputArguments().contains(exclude),
        "a timed run needs " + exclude + " on the JVM, or the depths move as the helpers compile");
    require(!VarkaZoneTable.gatherFallsBack(VarkaHostIsa.host()),
        "C2 compiles no gather of longs on this host");
    int lanes = LongVector.SPECIES_PREFERRED.length();
    int depths = dryRun() ? 4 : VarkaStackSweepBenchmark.DEPTHS;
    int passes = dryRun() ? 1 : VarkaStackSweepBenchmark.PASSES;
    try (Arena arena = Arena.ofConfined()) {
      var drives = new ArrayList<Drive>(drives(arena));
      reportCaseIds();
      section("check, settle and warm-up", () -> {
        note(lanes + " longs a vector (" + lanes * 64 + "-bit), " + CHUNK + " rows a batch, "
            + depths + " depths of each helper, " + passes + " passes");
        for (Drive drive : drives) {
          drive.check();
          for (Call call : drive.calls()) {
            note(drive.label() + ": "
                + VarkaStackSweepBenchmark.settle(call.kernel().getClass(), drive));
          }
          drive.check();
        }
        VarkaStackSweepBenchmark.warmTimingPath(List.copyOf(drives), dryRun() ? 50 : WARM_CALLS);
        VarkaStackSweepBenchmark.sleepQuietly(dryRun() ? 0 : 2_000);
        note("every row of every kernel equals java.time's");
      });
      section("every arm", () -> {
        note("| arm | median ns/row | least | greatest | slow depths |");
        for (Drive drive : drives) {
          double[] timings = VarkaStackSweepBenchmark.sweep(drive, depths, passes);
          for (Call call : drive.calls()) {
            VarkaStackSweepBenchmark.checkTier(drive.label(), call.kernel(), ZONE);
          }
          VarkaStackSweepBenchmark.Reading r = VarkaStackSweepBenchmark.read(depths, timings);
          require(medians.put(drive.label(), r.median()) == null,
              "two arms are called " + drive.label());
          note(String.format(Locale.ROOT, "| %s | %.4f | %.4f | %.4f | %d |", drive.label(),
              r.median(), r.least(), r.greatest(), r.slow().size()));
        }
      });
      section("the medians' ratios", this::ratios);
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }
}
