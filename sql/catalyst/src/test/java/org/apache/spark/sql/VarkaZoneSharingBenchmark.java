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
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.ToLongFunction;

import scala.collection.immutable.Seq;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMethodNames;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;

/**
 * What the zone nodes of one kernel should share (VARKA-692): the local time across the loop
 * methods of a wide projection, and one table among the nodes of one zone.
 *
 * <p><b>Three fields.</b> {@code hour(ts)}, {@code minute(ts)} and {@code second(ts)} read one
 * local time. By default they are one loop method, which computes it once. Two methods, as a lower
 * group budget makes them, compute it twice. The arm "stored" has it computed once and kept: one
 * kernel writes the hour, the minute and the local time, and a second one reads that column for the
 * second. So it prices a store and a load, and one more call a batch. Under the table form the arm
 * "one stored" is the kernel that does so itself: two methods with {@code materializeZoneLocal} on.
 *
 * <p><b>Several nodes.</b> The local times of one, two and four columns under the table form. In
 * one arm every node names one zone of the kernel, so they could read one table. In the other each
 * names a zone of its own, and all of those are {@code America/Los_Angeles}, so they read copies.
 * The kernels keep a table for each node, which makes the two arms level: one shared table lost
 * to copies by more than the rule allows ({@code VARKA-692.md} 9.2).
 *
 * <p>{@code VARKA-692.md} 6.1 has the rules that read the last section. On whatever CPU the run
 * draws at its own width, and at 256 bits:
 * <pre>
 *   EXCLUDE="-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaZoneSharingBenchmark -f extra-java-options="$EXCLUDE"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaZoneSharingBenchmark -f extra-java-options="$EXCLUDE -XX:MaxVectorSize=32"
 * </pre>
 */
public class VarkaZoneSharingBenchmark extends VarkaZoneBenchmarkBase {

  private static final String LONG_VECTOR = "jdk.incubator.vector.LongVector";
  private static final int[] NODES = {1, 2, 4};
  private static final List<Span> TABLE_SPANS = List.of(Span.TEN_YEARS, Span.WHOLE_TABLE);

  private static final List<ToLongFunction<LocalDateTime>> FIELDS = List.of(
      LocalDateTime::getHour, LocalDateTime::getMinute, LocalDateTime::getSecond);

  /** A form for the three fields, over a range that needs it. */
  private record Fields(ZoneForm form, Span span) {
    String label(String arm) {
      return "three fields, " + named(form) + ", " + arm;
    }
  }

  private static final List<Fields> FIELD_FORMS = List.of(
      new Fields(ZoneForm.STEPS_2, Span.DAYS_297), new Fields(ZoneForm.STEPS_8, Span.DAYS_1389),
      new Fields(ZoneForm.TABLE, Span.TEN_YEARS));

  /** {@code sqls} over one column {@code c} of {@code type}, as the compiler builds them. */
  private static CompiledVarkaProjection compile(DataType type, String... sqls) {
    Seq<Attribute> columns = seq(List.<Attribute>of(VarkaSqlResolve.column("c", type)));
    var exprs = new ArrayList<NamedExpression>();
    for (String sql : sqls) {
      exprs.add(VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, columns), "o" + exprs.size()));
    }
    CompiledVarkaProjection fused =
        VarkaExpressionCompiler.compile(seq(exprs), columns, VarkaHostOptions.session())
            .orElseThrow(() -> requirementFailed(
                "the fields of a " + type.sql() + " do not fuse on this host"));
    require(fused.derivedInputs().isEmpty(), "the fields read a derived input");
    return fused;
  }

  private static int[] ints(CompiledVarkaProjection fused) {
    return fused.literals().stream().mapToInt(Integer::intValue).toArray();
  }

  /** The dense loop methods of a class. */
  private static List<String> loops(byte[] bytes) {
    return VarkaEmitterTestSupport.methodNames(bytes).stream()
        .filter(m -> VarkaMethodNames.isLoop(m, true)).toList();
  }

  private static int longCalls(byte[] bytes) {
    return loops(bytes).stream()
        .mapToInt(m -> VarkaEmitterTestSupport.invocationCount(bytes, m, LONG_VECTOR)).sum();
  }

  /** {@code options} with the least group budget at which {@code fused} is two loop methods. */
  private static VarkaEmitOptions twoGroups(CompiledVarkaProjection fused,
      VarkaEmitOptions options) {
    for (int budget = 1; budget <= options.fusedCeiling(); budget++) {
      VarkaEmitOptions narrow = options.withGroupBudget(budget).withFusedCeiling(budget);
      if (loops(VarkaLoopEmitter.emit("org.apache.spark.sql.varka.execution.TwoGroups",
          fused.outputs(), 1, fused.numLiterals(), null, null, narrow)).size() == 2) {
        return narrow;
      }
    }
    throw requirementFailed("no group budget splits the three fields into two methods");
  }

  /**
   * The two methods again, the second loading the local time that the first stores. It keeps the
   * group budget of {@code narrow}, and the three fields must stay two methods under it.
   */
  private Drive storing(Fields fields, CompiledVarkaProjection fused, VarkaEmitOptions narrow,
      int plainCalls, Column times, Arena arena) {
    VarkaEmitOptions options = narrow.withMaterializeZoneLocal(true);
    Emitted emitted = emit(fused.outputs(), 1, fused.numLiterals(), options);
    require(loops(emitted.bytes()).size() == 2, "a stored local time leaves not two methods");
    require(emitted.kernel().scratchBytesPerRow() == Long.BYTES,
        "the two methods do not share one local time");
    require(longCalls(emitted.bytes()) < plainCalls, "a load saves no call");
    return oneKernel(fields.label("one stored"), fused, emitted, options, times, arena);
  }

  /** Columns for the three fields of {@code times} in {@link #ZONE}. */
  private static List<Output> fieldOutputs(Column times, Arena arena) {
    var outputs = new ArrayList<Output>();
    for (ToLongFunction<LocalDateTime> field : FIELDS) {
      long[] want = new long[CHUNK];
      for (int row = 0; row < CHUNK; row++) {
        want[row] = field.applyAsLong(localOf(times.at(row)));
      }
      outputs.add(Output.of(Integer.BYTES, want, arena));
    }
    return outputs;
  }

  /** The local times of {@code instants}. */
  private static Output localOutput(Column instants, Arena arena) {
    long[] want = new long[CHUNK];
    for (int row = 0; row < CHUNK; row++) {
      want[row] = microsOf(localOf(instants.at(row)), ZoneOffset.UTC);
    }
    return Output.of(Long.BYTES, want, arena);
  }

  /** One kernel of the three fields of {@code times} under {@code options}. */
  private Drive oneKernel(String label, CompiledVarkaProjection fused, Emitted emitted,
      VarkaEmitOptions options, Column times, Arena arena) {
    List<Output> out = fieldOutputs(times, arena);
    return new Drive(label, List.of(Call.of(emitted.kernel(), List.of(times.values()), out,
        ints(fused), longArgs(fused.outputs(), fused.longLiterals(), fused.numLiterals(), options,
            List.of(times)))), out);
  }

  private void addFields(List<Drive> drives, Fields fields, Arena arena) {
    CompiledVarkaProjection fused =
        compile(DataTypes.TimestampType, "hour(c)", "minute(c)", "second(c)");
    VarkaEmitOptions options = VarkaHostOptions.session().withZoneForm(fields.form());
    List<VarkaBatchArgs.Program> programs =
        VarkaBatchArgs.layout(fused.outputs(), fused.numLiterals(), options);
    require(fused.zones().equals(List.of(ZONE)) && programs.size() == 1,
        "the fields read not one local time in " + ZONE + ": " + programs + " in " + fused.zones());
    Column times = column(fields.span(), 0x692L, arena);

    Emitted one = emit(fused.outputs(), 1, fused.numLiterals(), options);
    require(loops(one.bytes()).size() == 1, "the default options split the three fields");
    drives.add(oneKernel(fields.label("one group"), fused, one, options, times, arena));

    VarkaEmitOptions narrow = twoGroups(fused, options);
    Emitted two = emit(fused.outputs(), 1, fused.numLiterals(), narrow);
    // No method hands a local time to another, so more lane calls are the conversion again, and the
    // time of day that every field starts from.
    require(longCalls(two.bytes()) > longCalls(one.bytes()),
        "the two methods do not compute the local time twice");
    drives.add(oneKernel(fields.label("two groups"), fused, two, narrow, times, arena));
    if (fields.form() == ZoneForm.TABLE) {
      drives.add(storing(fields, fused, narrow, longCalls(two.bytes()), times, arena));
    }

    List<VarkaVectorIR> firstRoots = List.of(fused.outputs().get(0), fused.outputs().get(1),
        programs.getFirst().node());
    CompiledVarkaProjection second = compile(DataTypes.TimestampNTZType, "second(c)");
    List<Output> out = fieldOutputs(times, arena);
    Output local = localOutput(times, arena);
    Call store = Call.of(emit(firstRoots, 1, fused.numLiterals(), options).kernel(),
        List.of(times.values()), List.of(out.get(0), out.get(1), local), ints(fused),
        longArgs(firstRoots, fused.longLiterals(), fused.numLiterals(), options, List.of(times)));
    Call load = Call.of(emit(second.outputs(), 1, second.numLiterals(), options).kernel(),
        List.of(local.values()), List.of(out.get(2)), ints(second),
        longArgs(second.outputs(), second.longLiterals(), second.numLiterals(), options,
            List.of()));
    out.add(local);
    drives.add(new Drive(fields.label("stored"), List.of(store, load), out));
  }

  private static String nodesLabel(int nodes, Span span, boolean oneZone) {
    return nodes + (nodes == 1 ? " node, " : " nodes, ") + span.label
        + (nodes == 1 ? "" : oneZone ? ", one zone" : ", a zone each");
  }

  private Drive nodes(int nodes, Span span, boolean oneZone, Arena arena) {
    VarkaEmitOptions options = VarkaHostOptions.session().withZoneForm(ZoneForm.TABLE);
    List<VarkaVectorIR> roots = roots(nodes,
        k -> new ToLocal(new ColumnRef(k, LaneType.LONG), oneZone ? 0 : k));
    var columns = new ArrayList<Column>();
    var out = new ArrayList<Output>();
    for (int k = 0; k < nodes; k++) {
      columns.add(column(span, 0x1692L + k, arena));
      out.add(localOutput(columns.get(k), arena));
    }
    Call call = Call.of(emit(roots, nodes, 0, options).kernel(),
        columns.stream().map(Column::values).toList(), out, new int[0],
        longArgs(roots, List.of(), 0, options, columns));
    return new Drive(nodesLabel(nodes, span, oneZone), List.of(call), out);
  }

  @Override
  List<Drive> drives(Arena arena) {
    var drives = new ArrayList<Drive>();
    for (Fields fields : FIELD_FORMS) {
      addFields(drives, fields, arena);
    }
    for (Span span : TABLE_SPANS) {
      for (int nodes : NODES) {
        drives.add(nodes(nodes, span, true, arena));
        if (nodes > 1) {
          drives.add(nodes(nodes, span, false, arena));
        }
      }
    }
    return drives;
  }

  @Override
  void ratios() {
    note("| three fields | two groups over one | stored over two groups "
        + "| one stored over two groups |");
    for (Fields f : FIELD_FORMS) {
      String twoGroups = f.label("two groups");
      note(String.format(Locale.ROOT, "| %s | %.3f | %.3f | %s |", named(f.form()),
          ratio(twoGroups, f.label("one group")), ratio(f.label("stored"), twoGroups),
          f.form() != ZoneForm.TABLE ? "-"
              : String.format(Locale.ROOT, "%.3f", ratio(f.label("one stored"), twoGroups))));
    }
    note("| nodes | one zone over a zone each |");
    for (Span span : TABLE_SPANS) {
      for (int nodes : NODES) {
        if (nodes > 1) {
          note(String.format(Locale.ROOT, "| %d, %s | %.3f |", nodes, span.label,
              ratio(nodesLabel(nodes, span, true), nodesLabel(nodes, span, false))));
        }
      }
    }
  }
}
