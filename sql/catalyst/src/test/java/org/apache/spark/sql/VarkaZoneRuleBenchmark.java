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
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.zone.ZoneOffsetTransition;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZone;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneIndex;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;

/**
 * From how many changes of offset a batch a kernel should read the zone's table and not add steps
 * (VARKA-691), for the local time of an instant and for each rule of a local time's instant.
 *
 * <p>Eight steps cost the same whether a batch has three changes or eight, as they have no branch.
 * So the range with eight changes decides for three to eight, and the one with two for one and two.
 * Ten years and 1900 to 2100 run by the table alone, which no steps cover. The last section gives
 * the table's median over the steps': under 1, the table wins. {@code VARKA-691.md} 6.1 has the
 * rule that reads it.
 *
 * <p>On whatever CPU the run draws at its own width, at 256 bits, and on Arm:
 * <pre>
 *   EXCLUDE="-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaZoneRuleBenchmark -f extra-java-options="$EXCLUDE"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaZoneRuleBenchmark -f extra-java-options="$EXCLUDE -XX:MaxVectorSize=32"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaZoneRuleBenchmark -f runner=ubuntu-24.04-arm \
 *     -f extra-java-options="$EXCLUDE"
 * </pre>
 */
public class VarkaZoneRuleBenchmark extends VarkaZoneBenchmarkBase {

  private static final ColumnRef TIME = new ColumnRef(0, LaneType.LONG);
  private static final ColumnRef KEPT = new ColumnRef(1, LaneType.LONG);

  /** The offsets that a sum of days keeps, of summer and of winter in turn. */
  private static final int[] KEPT_HOURS = {-7, -8};

  /**
   * The nodes, where a query's kernel has the indices of each one's gathers, and what {@code
   * java.time} answers. {@code GAP_END} is the cast of a date and {@code KEPT_OFFSET} a sum of
   * days. Their local times are computed, and a computed value has no index map, so theirs are
   * spilled here too, over a plain column.
   */
  private enum Rule {
    TO_LOCAL(new ToLocal(TIME, 0), ZoneIndex.MAP) {
      @Override
      long want(long value, int row) {
        return microsOf(localOf(value), ZoneOffset.UTC);
      }
    },
    EARLIER(new ToInstant(TIME, 0, Resolve.EARLIER), ZoneIndex.MAP) {
      @Override
      long want(long value, int row) {
        return instantOf(dateTime(value).atZone(ZONE_ID));
      }
    },
    GAP_END(new ToInstant(TIME, 0, Resolve.GAP_END), ZoneIndex.SPILL) {
      @Override
      long want(long value, int row) {
        LocalDateTime local = dateTime(value);
        ZoneOffsetTransition t = ZONE_ID.getRules().getTransition(local);
        return t != null && t.isGap() ? t.toEpochSecond() * 1_000_000L
            : instantOf(local.atZone(ZONE_ID));
      }
    },
    KEPT_OFFSET(new ToInstantKept(TIME, KEPT, 0), ZoneIndex.SPILL) {
      @Override
      long want(long value, int row) {
        return instantOf(ZonedDateTime.ofLocal(dateTime(value), ZONE_ID,
            ZoneOffset.ofHours(KEPT_HOURS[row % 2])));
      }
    };

    private final Zoned node;
    private final ZoneIndex index;

    Rule(Zoned node, ZoneIndex index) {
      this.node = node;
      this.index = index;
    }

    abstract long want(long value, int row);

    private static long instantOf(ZonedDateTime t) {
      return microsOf(t.toLocalDateTime(), t.getOffset());
    }
  }

  private static String label(Rule rule, Span span, ZoneForm form) {
    return rule + ", " + span.label + ", " + named(form);
  }

  /** The forms that cover {@code span}. */
  private static List<ZoneForm> forms(Span span) {
    return switch (span) {
      case DAYS_297 -> List.of(ZoneForm.STEPS_2, ZoneForm.STEPS_8, ZoneForm.TABLE);
      case DAYS_1389 -> List.of(ZoneForm.STEPS_8, ZoneForm.TABLE);
      case TEN_YEARS, WHOLE_TABLE -> List.of(ZoneForm.TABLE);
    };
  }

  /** How many changes a batch over {@code span} must hold, or -1 where no steps are timed. */
  private static int changes(Span span) {
    return switch (span) {
      case DAYS_297 -> 2;
      case DAYS_1389 -> 8;
      case TEN_YEARS, WHOLE_TABLE -> -1;
    };
  }

  @Override
  List<Drive> drives(Arena arena) {
    MemorySegment kept = arena.allocate(CHUNK * 8L, 64);
    for (int row = 0; row < CHUNK; row++) {
      kept.set(ValueLayout.JAVA_LONG, row * 8L, KEPT_HOURS[row % 2] * 3_600_000_000L);
    }
    var drives = new ArrayList<Drive>();
    for (Span span : Span.values()) {
      Column times = column(span, 0x691L, arena);
      for (Rule rule : Rule.values()) {
        int changes = VarkaBatchArgs.dataOf(rule.node, VarkaChronoZone.of(ZONE))
            .changes(times.least(), times.greatest());
        require(changes(span) < 0 || changes == changes(span),
            rule + " over " + span.label + " has " + changes + " changes");
        long[] want = new long[CHUNK];
        for (int row = 0; row < CHUNK; row++) {
          want[row] = rule.want(times.at(row), row);
        }
        List<MemorySegment> src = rule == Rule.KEPT_OFFSET ? List.of(times.values(), kept)
            : List.of(times.values());
        List<VarkaVectorIR> roots = List.of(rule.node);
        for (ZoneForm form : forms(span)) {
          VarkaEmitOptions options =
              VarkaHostOptions.session().withZoneForm(form).withZoneIndex(rule.index);
          var out = List.of(Output.of(Long.BYTES, want, arena));
          Call call = Call.of(emit(roots, src.size(), 0, options).kernel(), src, out, new int[0],
              longArgs(roots, List.of(), 0, options, List.of(times)));
          drives.add(new Drive(label(rule, span, form), List.of(call), out));
        }
      }
    }
    return drives;
  }

  @Override
  void ratios() {
    note("| node | table over 2 steps, 2 changes | table over 8 steps, 8 changes |");
    for (Rule rule : Rule.values()) {
      note(String.format(Locale.ROOT, "| %s | %.3f | %.3f |", rule,
          ratio(label(rule, Span.DAYS_297, ZoneForm.TABLE),
              label(rule, Span.DAYS_297, ZoneForm.STEPS_2)),
          ratio(label(rule, Span.DAYS_1389, ZoneForm.TABLE),
              label(rule, Span.DAYS_1389, ZoneForm.STEPS_8))));
    }
  }
}
