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
import java.util.Arrays;
import java.util.List;

import org.apache.spark.sql.varka.vector.VarkaVectorSupport;

/**
 * What the output-validity helpers cost a batch (VARKA-795): {@code prepareOutputValidity} and
 * {@code zeroBitOutputData}, the two calls the table driver of every kernel makes before its
 * loops, each driven here with the plan strings {@code VarkaBodyEmitter.outputPlan} bakes into a
 * kernel: {@code f} (PLAN_FILL), {@code z} (PLAN_ZERO), {@code Z} (PLAN_ZERO_WORDS), {@code c}
 * (a column's validity copied), {@code &} and {@code |} of two columns, and of four, whose last
 * two reach the {@code Into} forms. The call is the engine's public one, so the class compiles and
 * runs on a tree without 795's address forms: one source file must compile and run on master
 * and on the branch unchanged, so the master run is the baseline (VARKA-795 section 3.6).
 *
 * <p>Each section is one arm over {@link #OUTPUTS} outputs, at three row counts a call: a full
 * batch, {@link #CHUNK}; a batch cut short, {@link #BATCH_ROWS}, whose bitmap is no whole number of
 * words; and {@link #RESIDENT_ROWS}, sixteen batches less the same, over eight bitmaps of 8 KB
 * each, which stay in the L2 cache across calls. Every source bitmap is a fixed pattern of
 * one null a byte, so each column has a null count strictly between 0 and the rows: the column
 * helpers short-circuit to a fill or a zero at either end, and would time the wrong arm. The
 * Rate and Per Row columns are per output row, the rows a call writes validity for.
 *
 * <p>The helpers are timed alone, not under a kernel, so the number is their whole cost: in a
 * kernel's batch they are a share of it, which the pair runs of the kernel benchmarks read.
 *
 * <p>To time it, one dispatch a width, on a pull request of vecbricks/varka that holds this class
 * (the second is the 128-bit file):
 * <pre>
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaOutputValidityBenchmark -f expected-cpu="AMD EPYC 7763"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaOutputValidityBenchmark -f expected-cpu="AMD EPYC 7763" \
 *     -f extra-java-options="-XX:MaxVectorSize=16"
 * </pre>
 */
public class VarkaOutputValidityBenchmark extends VarkaBenchmarkBase {

  /** Spark's {@code COLUMN_BATCH_SIZE}, the rows a kernel call takes. */
  static final int CHUNK = 4096;

  /**
   * A batch cut short: 508 bytes of bitmap, not a multiple of 8, so that a word loop leaves a
   * byte loop to run, and 512 bytes by whole words, so that the two zero arms differ.
   */
  static final int BATCH_ROWS = CHUNK - 35;

  /** Sixteen batches: eight bitmaps of 8 KB, resident in the L2 cache. */
  static final int RESIDENT_ROWS = 16 * CHUNK - 35;

  /** The outputs of a call, as many source columns as outputs. */
  static final int OUTPUTS = 4;

  /** About the rows of a timed iteration: the calls are that over the rows, rounded down. */
  private static final long ROWS_PER_ITERATION = 1L << 22;

  /** A section: its title, its plan, and the note of what the plan makes the helper do. */
  record Section(String title, String plan, String note) {}

  /**
   * The plan of {@link #OUTPUTS} outputs that each take {@code step}: output {@code o} reads
   * the {@code columns} columns {@code o}, {@code o + 1}, and so on, modulo the sources, and
   * {@code &} and {@code |} name their count first, as the emitter writes them.
   */
  static String plan(char step, int columns) {
    var plan = new StringBuilder();
    for (int o = 0; o < OUTPUTS; o++) {
      plan.append(step);
      if (step == VarkaVectorSupport.PLAN_AND || step == VarkaVectorSupport.PLAN_OR) {
        plan.append((char) columns);
      }
      for (int k = 0; k < columns; k++) {
        plan.append((char) ((o + k) % OUTPUTS));
      }
    }
    return plan.toString();
  }

  /** The ordinals of the boolean outputs, one char each, as {@code zeroBitOutputData} reads. */
  static String booleanOutputs() {
    var table = new StringBuilder();
    for (int o = 0; o < OUTPUTS; o++) {
      table.append((char) o);
    }
    return table.toString();
  }

  /** The sections of {@code prepareOutputValidity}, one for each arm of its plan. */
  static List<Section> sections() {
    return List.of(
        new Section("all-valid fill, PLAN_FILL", plan(VarkaVectorSupport.PLAN_FILL, 0),
            "setValid of the rows"),
        new Section("zeroed validity, PLAN_ZERO", plan(VarkaVectorSupport.PLAN_ZERO, 0),
            "zero of the bitmap's nominal bytes"),
        new Section("zeroed validity by words, PLAN_ZERO_WORDS",
            plan(VarkaVectorSupport.PLAN_ZERO_WORDS, 0), "zero of the bitmap's whole words"),
        new Section("one column's validity copied, PLAN_COPY",
            plan(VarkaVectorSupport.PLAN_COPY, 1), "copyColumnValidity from a mixed column"),
        new Section("two columns' validity and-ed, PLAN_AND",
            plan(VarkaVectorSupport.PLAN_AND, 2), "andColumnValidity of two mixed columns"),
        new Section("two columns' validity or-ed, PLAN_OR",
            plan(VarkaVectorSupport.PLAN_OR, 2), "orColumnValidity of two mixed columns"),
        new Section("four columns' validity and-ed into, PLAN_AND",
            plan(VarkaVectorSupport.PLAN_AND, 4),
            "andColumnValidity, then two andColumnValidityInto"),
        new Section("four columns' validity or-ed into, PLAN_OR",
            plan(VarkaVectorSupport.PLAN_OR, 4),
            "orColumnValidity, then two orColumnValidityInto"));
  }

  /** The buffers a call reads and writes, for one row count. */
  static final class Drive {
    private final long[] dst = new long[OUTPUTS];
    private final long[] src = new long[OUTPUTS];
    private final int[] nulls = new int[OUTPUTS];
    private int rows;
    private String plan = "";
    private String booleans = "";

    Drive(Arena arena, int maxRows) {
      // A word-writing helper owns the whole last word of a bitmap.
      long bytes = (maxRows + 63L) / 64 * 8 + 64;
      for (int o = 0; o < OUTPUTS; o++) {
        dst[o] = arena.allocate(bytes, 64).address();
        MemorySegment source = arena.allocate(bytes, 64);
        // One null in each byte of 8 rows, so a column's nulls are never none or all.
        source.fill((byte) 0xFE);
        src[o] = source.address();
      }
    }

    /** Aims the next calls at {@code rows} rows and {@code plan}. */
    void aim(int rows, String plan) {
      this.rows = rows;
      this.plan = plan;
      this.booleans = booleanOutputs();
      Arrays.fill(nulls, (rows + 7) / 8);
    }

    void prepare() {
      VarkaVectorSupport.prepareOutputValidity(dst, src, nulls, plan, rows);
    }

    void zeroBooleans() {
      VarkaVectorSupport.zeroBitOutputData(dst, booleans, rows);
    }
  }

  /** One benchmark: {@code calls} calls of {@code body} over {@code rows} rows. */
  private void time(String title, int rows, Runnable body) {
    int calls = (int) (ROWS_PER_ITERATION / rows);
    var benchmark = benchmark(title + ", " + rows + " rows a call, " + calls + " calls",
        (long) calls * rows * OUTPUTS).timed().build();
    benchmark.addCase("Varka helper, " + OUTPUTS + " outputs", i -> {
      for (int c = 0; c < calls; c++) {
        body.run();
      }
    });
    runCases(benchmark);
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    try (Arena arena = Arena.ofConfined()) {
      var drive = new Drive(arena, RESIDENT_ROWS);
      int[] rowCounts = {CHUNK, BATCH_ROWS, RESIDENT_ROWS};
      for (Section s : sections()) {
        section(s.title(), () -> {
          note(s.note() + ", over " + OUTPUTS + " outputs of one bitmap each");
          for (int rows : rowCounts) {
            drive.aim(rows, s.plan());
            time(s.title(), rows, drive::prepare);
          }
        });
      }
      section("zeroBitOutputData, BOOLEAN outputs", () -> {
        note("the zero of " + OUTPUTS + " boolean outputs' data bitmaps, to the last whole word");
        for (int rows : rowCounts) {
          drive.aim(rows, "");
          time("zeroBitOutputData", rows, drive::zeroBooleans);
        }
      });
    }
  }
}
