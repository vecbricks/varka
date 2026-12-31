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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.TreeMap;

import scala.Option;
import scala.collection.immutable.Seq;

import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.catalyst.expressions.Add;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.EvalMode$;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.GreaterThan;
import org.apache.spark.sql.catalyst.expressions.If;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.MonthsBetween;
import org.apache.spark.sql.catalyst.expressions.Multiply;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext$;
import org.apache.spark.sql.catalyst.expressions.ShiftRight;
import org.apache.spark.sql.catalyst.expressions.Subtract;
import org.apache.spark.sql.catalyst.expressions.TimestampAddInterval;
import org.apache.spark.sql.catalyst.expressions.TimestampDiff;
import org.apache.spark.sql.catalyst.expressions.UnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.Settle;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.TierState;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMethodNames;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;

/**
 * The emitter's chain-depth cap priced past 16 ({@code sql/varka/plans/m8/VARKA-620.md}).
 *
 * <p>{@code VarkaEmitBudget.chainDepthCap} caps one output's height at 16, the depth
 * {@code VARKA-9.md} 5.2 measured a chain up to and no further, or at 64 where this file's
 * readings support it: a tree of the int lane alone, and one of the long lane alone where the
 * long vector is 256 bits or wider. The decimal rows of milestone 8 build shapes 26 to 60 deep,
 * so this file measures what a deeper chain costs: the fused kernel under the cap raised to
 * {@link #RAISED_CAP} through the {@code maxChainDepth} emit option, against Spark's row path
 * and against a scalar loop of the same steps, at five depths and two lanes.
 *
 * <p><b>The shape.</b> One output over two columns {@code x} and {@code y}, a decimal-like mix
 * of operations repeated to the target height, ANSI-checked but for the multiply, which wraps
 * (see {@link #LEGACY}): {@code e + y}, {@code e * 3},
 * {@code shiftright(e, 2)} and {@code e - (CASE WHEN e > y THEN y ELSE 0 END)}, the last a
 * compare and a select on the running value, as a decimal's overflow and rounding tests are, and
 * three levels deep. A depth that the cycle of six levels does not divide ends with up to five
 * single-level steps. The Catalyst tree is built once and handed to both {@code
 * VarkaExpressionCompiler} and Spark's {@code UnsafeProjection}, so the two arms evaluate one
 * expression, and the scalar loop is that expression written out in Java. Each emit asserts that
 * the compiled output's height is the depth its label names and that the default options fuse
 * it exactly up to the tree's default cap ({@code VarkaEmitBudget.chainDepthCap}: 64 on the int
 * lane, and on the BIGINT lane 64 where the long vector is 256 bits or wider and 16 at 128
 * bits). The literal table is the same at every depth, so the broadcast hoist, a literal count
 * ({@code VarkaEmitBudget.HOIST_LITERALS}), is the same along the ladder; at every depth the
 * default cap admits, the kernel under the raised cap is checked to be byte for byte the
 * default's.
 *
 * <p><b>The values</b> keep the chain inside both lanes: {@code x} below 2^40 (BIGINT) or 2^20
 * (INT) in magnitude, {@code y} in [1, 1000], so each cycle shrinks the value by a quarter and
 * adds at most {@code y}. Every arm's output is checked against Spark's before it is timed, and
 * Spark's answers are checked to be far from constant, so a check cannot pass on a degenerate
 * column.
 *
 * <p><b>What a section records.</b> Per depth, a table of the three arms over {@link #numRows}
 * null-free rows, {@link #BUFFER_ROWS} of them driven again and again in chunks of {@link #CHUNK},
 * Spark's batch size, so every arm runs from L2; a note of every group method's
 * bytecode size, against HotSpot's 8000-byte {@code HugeMethodLimit}; and a note of the fused
 * arm's tier state, read by {@link VarkaTierWitness} after the arm is settled: whether every
 * dense loop method is C2 code. The two sections, {@code chain depth past the cap: BIGINT lane}
 * and {@code chain depth past the cap: INT lane}, and the case and note labels are stable, so
 * runs at two widths diff by label.
 *
 * <p><b>The mixed sections</b> ({@link #LADDERS}, {@code sql/varka/plans/m9/VARKA-671.md} 6.2)
 * ask one question: may a tree that holds both the int and the long lane, and in the last of them
 * the double lane too, be {@link #MIXED_CAP} deep, where its default cap is 16? The cap of three
 * lanes is row 670's ({@code sql/varka/plans/m9/VARKA-670.md} 10). {@code timestampdiff} by
 * months, {@code months_between} and
 * a {@code time_bucket} wider than a month stand past 16. Their work is a long part (a difference,
 * a floor division by a day), a narrowing, calendar functions on the int lane and a widening back,
 * at the long lane's row count throughout. So a rung here is SQL of that kind, and a deeper one
 * holds more calendar work and more crossings, not only more arithmetic. The shape's own height is
 * read from its compiled tree and single-level steps fill it up to the label; a note names both
 * heights and counts the tree's distinct nodes.
 *
 * <p>Read a table as fused against Spark's row path at one depth. At 24 and 32 the default cap
 * refuses the tree, so the row path is what a query gets today, and the fused arm what a cap of
 * {@link #MIXED_CAP} would give it; depth 16 fuses today and is the control. A width where the
 * fused arm loses at 16 already says something about that width, not about depth. The deepest
 * rung between two timestamps is the work of {@code timestampdiff} by months, with other single
 * steps for its last division. Spark answers that function with one call, so the table times the
 * call too, as the arm a query of it runs today; its answers are not compared. The two tables of
 * one depth are different expressions, and so are two depths: compare ratios, not times. The
 * trees are compiled with no refusal by the host, as the other sections' are; at two 64-bit lanes
 * a session may leave such a form to the row engine whatever the cap. A bucket's rung is filled up
 * with checked sums, the only step a TIMESTAMP_NTZ takes, where a bucket alone has none; their
 * test is a 64-bit mask, which two lanes run slowly on x86, so a loss there may be the filling's.
 * Every batch is free of nulls; a kernel of these forms costs more over nulls at 128 bits.
 *
 * <p>A dry run ({@code -Dvarka.bench.dryRun=true}) emits every kernel, prints the byte notes and
 * runs each arm once over {@link #DRY_ROWS} rows, one chunk and a ragged tail, checking every
 * answer, and settles the deepest rung of each lane on the tier witness; it times nothing.
 *
 * <pre>
 *   build/sbt "catalyst/Test/runMain org.apache.spark.sql.VarkaChainDepthBenchmark"
 *   dev/varka_bench_regen.sh catalyst VarkaChainDepthBenchmark
 * </pre>
 */
public class VarkaChainDepthBenchmark extends VarkaBenchmarkBase {

  /** The depths of the ladder: the cap, then past it to the deepest decimal shape and beyond. */
  private static final List<Integer> DEPTHS = List.of(16, 24, 32, 48, 64);

  /** The cap the fused arm is emitted under: the deepest rung, so every rung is admitted. */
  private static final int RAISED_CAP = 64;

  /** The cap the mixed rungs are emitted under: the one a raise of their default would set. */
  private static final int MIXED_CAP = 32;

  /** Spark's {@code COLUMN_BATCH_SIZE}: the chunk every arm is driven in. */
  private static final int CHUNK = 4096;

  /** The rows of a timed run. Read at run time, never folded into a timed loop by javac. */
  private static int numRows = 1 << 20;

  /**
   * The buffer a timed run re-drives to {@link #numRows}: 16384 rows, three columns of at most
   * eight bytes, 384 KB, inside a core's L2 at both lanes ({@code VarkaLongLaneBenchmark}'s
   * in-L2 rung). One pass over a million rows would stream 24 MB at the BIGINT lane, which leaves
   * L3, so a shallow rung would price memory and a deep one compute, and a ratio against depth 16
   * would read the cache boundary instead of the depth.
   */
  private static final int BUFFER_ROWS = 16384;

  /** The rows of a dry run: one chunk and a ragged tail. */
  private static final int DRY_ROWS = CHUNK + 3;

  /** At least this many distinct answers in the first chunk, or the check reads a constant. */
  private static final int MIN_DISTINCT = 64;

  private static final int MIN_WARM_DRIVES = 8;
  private static final double STEADY_FRACTION = 0.3;
  private static final long WARM_WAIT_MILLIS = 30_000;

  private static final NumericEvalContext ANSI =
      NumericEvalContext$.MODULE$.apply(EvalMode$.MODULE$.ANSI(), false);

  /**
   * The multiply's mode. A checked BIGINT multiply whose operands do not rule out overflow
   * declines (row 104's 128-bit product), so the multiply wraps at both lanes. The values never
   * reach an overflow, so its answers are the checked ones.
   */
  private static final NumericEvalContext LEGACY =
      NumericEvalContext$.MODULE$.apply(EvalMode$.MODULE$.LEGACY(), false);

  /** One step of the chain, by the levels it adds to the height. */
  private enum Step {
    ADD(1), MUL(1), SHR(1), CMP(3);

    final int levels;

    Step(int levels) {
      this.levels = levels;
    }
  }

  /** The repeated cycle, six levels deep, and the single-level steps a remainder takes. */
  private static final List<Step> CYCLE = List.of(Step.ADD, Step.MUL, Step.SHR, Step.CMP);
  private static final List<Step> REMAINDER =
      List.of(Step.ADD, Step.MUL, Step.SHR, Step.ADD, Step.MUL);
  private static final int CYCLE_LEVELS = 6;

  /** A lane: its label, its Spark type and its byte width. */
  private record Lane(String label, DataType type, int bytes) {
    boolean isLong() {
      return bytes == 8;
    }

    Literal literal(long v) {
      return isLong() ? Literal.create(v, type) : Literal.create((int) v, type);
    }
  }

  private static final List<Lane> LANES = List.of(
      new Lane("BIGINT", DataTypes.LongType, 8), new Lane("INT", DataTypes.IntegerType, 4));

  /** One rung: its depth, its steps, its kernel and class bytes, and Spark's projection. */
  private record Rung(int depth, int cycles, List<Step> tail, CompiledVarkaProjection fused,
      VarkaFusedKernel kernel, byte[] bytes, UnsafeProjection spark) { }

  /**
   * A rung of a mixed ladder: its depth, the SQL of its value over {@code x} and {@code y}, and
   * the SQL of what is subtracted from it, empty for none; and whether it does the work of
   * {@code timestampdiff(MONTH, x, y)}, so that Spark's own is timed beside it.
   */
  private record MixedShape(int depth, String core, String less, boolean timestampDiff) { }

  /**
   * A mixed section: its lanes and title, {@code y}'s type and its rungs. {@code x} is a TIMESTAMP
   * where {@code y} is, and else a TIMESTAMP_NTZ.
   */
  private record MixedLadder(String lanes, String title, DataType second,
      List<MixedShape> shapes) {
    DataType first() {
      return DataTypes.TimestampType.equals(second) ? second : DataTypes.TimestampNTZType;
    }
  }

  private static final List<MixedLadder> LADDERS = List.of(
      new MixedLadder("INT and BIGINT", "months between two timestamps",
          DataTypes.TimestampNTZType, List.of(
          new MixedShape(16, wide(packed("y")), wide(packed("x")), false),
          new MixedShape(24, wide("unix_date(last_day(y + INTERVAL '1' MONTH))"),
              wide("unix_date(last_day(x))"), false),
          new MixedShape(32, wide(packed("timestampadd(DAY, extract(DAY FROM y - x), x)")),
              wide(packed("x")), true))),
      new MixedLadder("INT and BIGINT", "month buckets", DayTimeIntervalType.apply(), List.of(
          new MixedShape(16, "time_bucket(INTERVAL '1' MONTH, x)", "", false),
          new MixedShape(24,
              wide("unix_date(CAST(time_bucket(INTERVAL '1' MONTH, x) AS DATE))"), "", false),
          new MixedShape(32, "time_bucket(INTERVAL '3' MONTH, x + INTERVAL '1' MONTH)", "",
              false))),
      new MixedLadder("INT, BIGINT and DOUBLE", "months_between", DataTypes.TimestampType, List.of(
          new MixedShape(16, "months_between(y, x, false)", "", false),
          new MixedShape(24, "months_between(y, x)", "", false),
          new MixedShape(32, "months_between(y, x) - months_between(x, y, false)", "", false))));

  /**
   * A mixed rung, the note of its shape, and Spark's own function where the rung does one's work.
   */
  private record MixedRung(Rung rung, String shape, Optional<UnsafeProjection> function) { }

  private int nextId = 0;

  // ---------------------------------------------------------------------------------------
  // The shape
  // ---------------------------------------------------------------------------------------

  /** The cycles and the tail of a chain {@code depth} levels high. */
  private static int cycles(int depth) {
    return depth / CYCLE_LEVELS;
  }

  private static List<Step> tail(int depth) {
    return REMAINDER.subList(0, depth % CYCLE_LEVELS);
  }

  /** The Catalyst tree of the chain over {@code x} and {@code y}, shared subtrees and all. */
  private static Expression chain(Lane lane, int depth, Attribute x, Attribute y) {
    var steps = new ArrayList<Step>();
    for (int c = 0; c < cycles(depth); c++) {
      steps.addAll(CYCLE);
    }
    steps.addAll(tail(depth));
    require(steps.stream().mapToInt(s -> s.levels).sum() == depth,
        "the steps of depth " + depth + " add up to another height");
    Expression e = x;
    for (Step s : steps) {
      e = switch (s) {
        case ADD -> new Add(e, y, ANSI);
        case MUL -> new Multiply(e, lane.literal(3), LEGACY);
        case SHR -> new ShiftRight(e, Literal.create(2, DataTypes.IntegerType));
        case CMP -> new Subtract(e, new If(new GreaterThan(e, y), y, lane.literal(0)), ANSI);
      };
    }
    return e;
  }

  /** The height of an IR node, as the emitter's analysis counts it: a leaf is 0. */
  private static int height(VarkaVectorIR node, Map<VarkaVectorIR, Integer> memo) {
    Integer known = memo.get(node);
    if (known != null) {
      return known;
    }
    int h = 0;
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      h = Math.max(h, 1 + height(child, memo));
    }
    memo.put(node, h);
    return h;
  }

  /** Compiles, checks and emits one rung, and builds Spark's projection of the same tree. */
  private Rung rung(Lane lane, int depth, VarkaGeneratedClassLoader loader) {
    Attribute x = VarkaSqlResolve.column("x", lane.type());
    Attribute y = VarkaSqlResolve.column("y", lane.type());
    return emitRung(lane.label() + " depth " + depth, depth, cycles(depth), tail(depth),
        chain(lane, depth, x, y), seq(List.of(x, y)), VarkaEmitOptions.DEFAULTS, RAISED_CAP,
        loader);
  }

  /**
   * {@code tree} compiled under {@code base} with its cap raised to {@code cap}, held to its depth
   * and to the default cap's verdict under {@code base}, emitted, and Spark's arm.
   */
  private Rung emitRung(String label, int depth, int cycles, List<Step> tail, Expression tree,
      Seq<Attribute> columns, VarkaEmitOptions base, int cap, VarkaGeneratedClassLoader loader) {
    Seq<NamedExpression> project = seq(List.of(VarkaSqlResolve.named(tree, "out")));
    VarkaEmitOptions raised = base.withMaxChainDepth(cap);
    CompiledVarkaProjection fused = VarkaExpressionCompiler.compile(project, columns, raised)
        .orElseThrow(() -> requirementFailed(label + " did not fuse under the raised cap: "
            + VarkaExpressionCompiler.declines(project, columns, raised)));
    require(fused.outputs().size() == 1 && fused.derivedInputs().isEmpty(),
        label + " compiled to " + fused.outputs().size() + " outputs and derived inputs "
            + fused.derivedInputs());
    int h = height(fused.outputs().get(0), new HashMap<>());
    require(h == depth, label + " compiled to height " + h);
    // The default cap is the tree's own: 64 on the int lane, on the BIGINT lane 64 where the
    // long vector is 256 bits or wider and 16 at 128 bits, and 16 for a tree of both lanes.
    int defaultCap = VarkaEmitterTestSupport.chainDepthCap(base, fused.outputs().get(0));
    boolean defaultFuses = VarkaExpressionCompiler.compile(project, columns, base).isPresent();
    require(defaultFuses == depth <= defaultCap,
        label + (defaultFuses ? " fused" : " did not fuse") + " under the default cap");
    int id = nextId++;
    claimCaseId(id);
    String name = "org.apache.spark.sql.varka.execution.VarkaChainDepthBench" + id;
    var outputs = new ArrayList<VarkaVectorIR>(fused.outputs());
    int inputs = fused.inputOrdinals().size();
    byte[] bytes = VarkaLoopEmitter.emit(name, outputs, inputs, fused.numLiterals(), null, null,
        raised);
    if (depth <= defaultCap) {
      byte[] atDefault = VarkaLoopEmitter.emit(name, outputs, inputs, fused.numLiterals(), null,
          null, base);
      require(Arrays.equals(bytes, atDefault),
          label + ": the raised cap emitted other bytes than the default");
    }
    VarkaFusedKernel kernel = defineKernel(loader, name, bytes);
    UnsafeProjection spark = UnsafeProjection.create(seq(List.of(tree)), columns);
    return new Rung(depth, cycles, tail, fused, kernel, bytes, spark);
  }

  /** {@code t}'s date as SQL: its months since year 0, times 32, plus its day of the month. */
  private static String packed(String t) {
    return "((year(" + t + ") * 12 + month(" + t + ")) * 32 + day(" + t + "))";
  }

  private static String wide(String e) {
    return "CAST(" + e + " AS BIGINT)";
  }

  /**
   * The {@code i}-th step that fills a rung up, one level each. On a BIGINT a wrapping or a shift
   * step, which needs no overflow test, and on a DOUBLE a product or a sum; a TIMESTAMP_NTZ takes
   * only the checked sum with {@code y}.
   */
  private static Expression fill(Expression e, int i, Attribute y) {
    if (DataTypes.DoubleType.equals(e.dataType())) {
      Literal by = Literal.create(1.25, DataTypes.DoubleType);
      return i % 2 == 0 ? new Multiply(e, by, LEGACY) : new Add(e, by, LEGACY);
    }
    if (!DataTypes.LongType.equals(e.dataType())) {
      return new TimestampAddInterval(e, y, Option.apply("UTC"), false);
    }
    return switch (i % 3) {
      case 0 -> new Multiply(e, Literal.create(3L, DataTypes.LongType), LEGACY);
      case 1 -> new ShiftRight(e, Literal.create(2, DataTypes.IntegerType));
      default -> new Add(e, Literal.create(7L, DataTypes.LongType), LEGACY);
    };
  }

  /**
   * The options a session on this host emits with by default: a floor division of a long by a day
   * is a conversion to double and back, or, at level 2, a multiplication by a magic number. The
   * level is chosen as {@code VarkaSessionEmit.resolve} in sql/core chooses it: 2 where the
   * conversions fall back to Java and the long vector is 256 bits or wider, 3 where they are
   * instructions. The chains of one lane hold no division and keep the bare defaults.
   */
  private static VarkaEmitOptions sessionOptions() {
    VarkaHostIsa.Reading host = VarkaHostIsa.host();
    if (host.conversionsFallBack()) {
      return host.longBits() >= 256
          ? VarkaEmitOptions.DEFAULTS.withUseAVX(2) : VarkaEmitOptions.DEFAULTS;
    }
    return host.conversionsAreInstructions()
        ? VarkaEmitOptions.DEFAULTS.withUseAVX(3) : VarkaEmitOptions.DEFAULTS;
  }

  /** The height {@code tree} compiles to under the mixed cap. */
  private static int compiledHeight(String label, Expression tree, Seq<Attribute> columns) {
    Seq<NamedExpression> project = seq(List.of(VarkaSqlResolve.named(tree, "out")));
    VarkaEmitOptions raised = sessionOptions().withMaxChainDepth(MIXED_CAP);
    CompiledVarkaProjection fused = VarkaExpressionCompiler.compile(project, columns, raised)
        .orElseThrow(() -> requirementFailed(label + ": the shape did not fuse: "
            + VarkaExpressionCompiler.declines(project, columns, raised)));
    return height(fused.outputs().get(0), new HashMap<>());
  }

  /**
   * {@code sql} as a plan holds it: {@code extract} is replaced, or Spark cannot run it. The
   * time zone is UTC, in which a kernel takes no zone.
   */
  private static Expression resolved(String sql, Seq<Attribute> columns) {
    return inUtc(VarkaSqlResolve.replaced(VarkaSqlResolve.parse(sql, columns)));
  }

  private static Expression inUtc(Expression e) {
    if (e instanceof MonthsBetween m) {
      return (Expression) m.withTimeZone("UTC");
    }
    return e instanceof Subtract s && DataTypes.DoubleType.equals(s.dataType())
        ? new Subtract(inUtc(s.left()), inUtc(s.right()), LEGACY) : e;
  }

  /** Builds {@code shape}, fills it up to its depth and emits it as the other rungs are. */
  private MixedRung mixedRung(MixedLadder ladder, MixedShape shape,
      VarkaGeneratedClassLoader loader) {
    int depth = shape.depth();
    String label = ladder.title() + " depth " + depth;
    Attribute x = VarkaSqlResolve.column("x", ladder.first());
    Attribute y = VarkaSqlResolve.column("y", ladder.second());
    Seq<Attribute> columns = seq(List.of(x, y));
    Expression tree = resolved(shape.core(), columns);
    if (!shape.less().isEmpty()) {
      tree = new Subtract(tree, resolved(shape.less(), columns), LEGACY);
    }
    int own = compiledHeight(label, tree, columns);
    require(own <= depth, label + ": the shape alone is " + own + " levels high");
    for (int i = 0; i < depth - own; i++) {
      tree = fill(tree, i, y);
    }
    Rung r = emitRung(label, depth, 0, List.of(), tree, columns, sessionOptions(), MIXED_CAP,
        loader);
    var distinct = new HashMap<VarkaVectorIR, Integer>();
    height(r.fused().outputs().get(0), distinct);
    var nodes = new TreeMap<String, Integer>();
    for (VarkaVectorIR n : distinct.keySet()) {
      nodes.merge(n.getClass().getSimpleName(), 1, Integer::sum);
    }
    String note = "a shape of " + own + " levels and " + (depth - own) + " added; "
        + r.fused().numLiterals() + " literals; emit level " + sessionOptions().useAVX()
        + "; distinct nodes " + nodes;
    return new MixedRung(r, note,
        shape.timestampDiff() ? Optional.of(timestampDiff()) : Optional.empty());
  }

  /** Spark's {@code timestampdiff(MONTH, x, y)} in UTC, the cheapest zone it can be asked in. */
  private static UnsafeProjection timestampDiff() {
    Attribute x = VarkaSqlResolve.column("x", DataTypes.TimestampType);
    Attribute y = VarkaSqlResolve.column("y", DataTypes.TimestampType);
    Expression diff = new TimestampDiff("MONTH", x, y, Option.apply("UTC"));
    Seq<Attribute> columns = seq(List.of(x, y));
    return UnsafeProjection.create(seq(List.of(diff)), columns);
  }

  /** Every group method's bytecode size, in the class's order. */
  private static String methodBytes(byte[] bytes) {
    var out = new StringJoiner(", ");
    int largest = 0;
    for (String m : VarkaEmitterTestSupport.methodNames(bytes)) {
      if (VarkaMethodNames.isGroupMethod(m)) {
        int size = VarkaEmitterTestSupport.codeSize(bytes, m);
        largest = Math.max(largest, size);
        out.add(m + " " + size);
      }
    }
    return out + "; largest " + largest + " of HugeMethodLimit 8000";
  }

  // ---------------------------------------------------------------------------------------
  // The columns and the three arms
  // ---------------------------------------------------------------------------------------

  /** A lane's columns, on and off the heap, and each arm's output. */
  private record Columns(Lane lane, int rows, long[] xs, long[] ys, MemorySegment x,
      MemorySegment y, MemorySegment dst, MemorySegment dstValidity, long[] sparkOut,
      long[] scalarOut, long[] expected) {

    static Columns of(Arena arena, Lane lane, int rows) {
      long[] xs = new long[rows];
      long[] ys = new long[rows];
      long xRange = lane.isLong() ? 1L << 40 : 1L << 20;
      MemorySegment x = arena.allocate((long) rows * lane.bytes(), 64);
      MemorySegment y = arena.allocate((long) rows * lane.bytes(), 64);
      for (int i = 0; i < rows; i++) {
        long h = (i + 1) * 0x9E3779B97F4A7C15L;
        xs[i] = Math.floorMod(h >> 7, 2 * xRange) - xRange;
        ys[i] = 1 + Math.floorMod(h >>> 41, 1000L);
        if (lane.isLong()) {
          x.set(ValueLayout.JAVA_LONG, i * 8L, xs[i]);
          y.set(ValueLayout.JAVA_LONG, i * 8L, ys[i]);
        } else {
          x.set(ValueLayout.JAVA_INT, i * 4L, (int) xs[i]);
          y.set(ValueLayout.JAVA_INT, i * 4L, (int) ys[i]);
        }
      }
      // A word-writing kernel owns the whole last word of its validity.
      MemorySegment dstValidity = arena.allocate((rows + 63) / 64 * 8L + 8, 64);
      MemorySegment dst = arena.allocate((long) rows * lane.bytes(), 64);
      return new Columns(lane, rows, xs, ys, x, y, dst, dstValidity, new long[rows],
          new long[rows], new long[rows]);
    }

    long fusedAt(int i) {
      return lane.isLong() ? dst.get(ValueLayout.JAVA_LONG, i * 8L)
          : dst.get(ValueLayout.JAVA_INT, i * 4L);
    }
  }

  /** 1 January 2000 in microseconds, and the twenty years either side a drawn timestamp is in. */
  private static final long YEAR_2000 = 946_684_800_000_000L;
  private static final long TWENTY_YEARS = 20 * 365 * DateTimeConstants.MICROS_PER_DAY;

  /**
   * The mixed rungs' columns: {@code x} a drawn timestamp, {@code y} another, or an interval of
   * less than a day. Forty years keep the calendar's answers varied and inside every guard.
   */
  private static Columns mixedColumns(Arena arena, MixedLadder ladder, int rows) {
    Columns c = Columns.of(arena, LANES.get(0), rows);
    boolean timestamps = ladder.first().equals(ladder.second());
    for (int i = 0; i < rows; i++) {
      long h = (i + 1) * 0x9E3779B97F4A7C15L;
      long g = (i + 1) * 0xC2B2AE3D27D4EB4FL;
      c.xs()[i] = YEAR_2000 - TWENTY_YEARS + Math.floorMod(h >> 7, 2 * TWENTY_YEARS);
      c.ys()[i] = timestamps
          ? YEAR_2000 - TWENTY_YEARS + Math.floorMod(g >> 7, 2 * TWENTY_YEARS)
          : Math.floorMod(g >> 7, DateTimeConstants.MICROS_PER_DAY);
      c.x().set(ValueLayout.JAVA_LONG, i * 8L, c.xs()[i]);
      c.y().set(ValueLayout.JAVA_LONG, i * 8L, c.ys()[i]);
    }
    return c;
  }

  /** The fused arm over every chunk; the status of every call ORed. */
  private static final class FusedDrive {
    private final VarkaFusedKernel kernel;
    private final Columns c;
    private final long[] src = new long[2];
    private final long[] srcValidity = new long[2];
    private final int[] nulls = new int[2];
    private final long[] dst = new long[1];
    private final long[] dstValidity = new long[1];
    private final int[] intLits;
    private final long[] longLits;
    private final int[] ordinals;
    private final long scratch;

    FusedDrive(Rung r, Columns c) {
      this.kernel = r.kernel();
      this.c = c;
      this.intLits = r.fused().literals().stream().mapToInt(Integer::intValue).toArray();
      this.longLits = r.fused().longLiterals().stream().mapToLong(Long::longValue).toArray();
      this.ordinals = r.fused().inputOrdinals().stream().mapToInt(Integer::intValue).toArray();
      this.scratch = VarkaEmitterTestSupport.scratch(kernel, CHUNK);
    }

    int drive() {
      int status = 0;
      int w = c.lane().bytes();
      for (int off = 0; off < c.rows(); off += CHUNK) {
        int len = Math.min(CHUNK, c.rows() - off);
        for (int k = 0; k < ordinals.length; k++) {
          src[k] = (ordinals[k] == 0 ? c.x() : c.y()).address() + (long) off * w;
        }
        dst[0] = c.dst().address() + (long) off * w;
        dstValidity[0] = c.dstValidity().address() + off / 8;
        status |= c.lane().isLong()
            ? kernel.run(src, srcValidity, nulls, dst, dstValidity, intLits, longLits, len,
                scratch)
            : kernel.run(src, srcValidity, nulls, dst, dstValidity, intLits, len, scratch);
      }
      return status;
    }

    void driveChecked() {
      int status = drive();
      if (status != 0) {
        throw requirementFailed("the kernel declined a batch: status " + status);
      }
    }
  }

  /** Spark's row path: the generated projection over one row at a time. */
  private static void sparkDrive(UnsafeProjection p, Columns c) {
    var row = new GenericInternalRow(2);
    boolean isLong = c.lane().isLong();
    long[] out = c.sparkOut();
    for (int i = 0; i < c.rows(); i++) {
      if (isLong) {
        row.setLong(0, c.xs()[i]);
        row.setLong(1, c.ys()[i]);
        out[i] = p.apply(row).getLong(0);
      } else {
        row.setInt(0, (int) c.xs()[i]);
        row.setInt(1, (int) c.ys()[i]);
        InternalRow r = p.apply(row);
        out[i] = r.getInt(0);
      }
    }
  }

  /*
   * The scalar loops. The tail is a prefix of REMAINDER, so each tail length gets its own row
   * loop with its steps written out: no rung pays a per-row dispatch over its tail's steps, and
   * every rung costs the same per level. DEPTHS leave tails of 0, 2 and 4 steps only, so those
   * are the loops there are. The small helpers inline under C2.
   */

  /** The scalar loop at the BIGINT lane: the cycles, then the tail written out. */
  private static void scalarLong(long[] xs, long[] ys, long[] out, int rows, int cycles,
      int tail) {
    switch (tail) {
      case 0 -> {
        for (int i = 0; i < rows; i++) {
          long y = ys[i];
          long x = cyclesLong(xs[i], y, cycles);
          out[i] = x;
        }
      }
      case 2 -> {
        for (int i = 0; i < rows; i++) {
          long y = ys[i];
          long x = cyclesLong(xs[i], y, cycles);
          x = addLong(x, y);
          x = mulLong(x);
          out[i] = x;
        }
      }
      case 4 -> {
        for (int i = 0; i < rows; i++) {
          long y = ys[i];
          long x = cyclesLong(xs[i], y, cycles);
          x = addLong(x, y);
          x = mulLong(x);
          x = shrLong(x);
          x = addLong(x, y);
          out[i] = x;
        }
      }
      default -> throw new IllegalArgumentException("a tail of " + tail + " steps");
    }
  }

  private static long cyclesLong(long x, long y, int cycles) {
    for (int c = 0; c < cycles; c++) {
      x = mulLong(addLong(x, y));
      x = shrLong(x);
      x = Math.subtractExact(x, x > y ? y : 0L);
    }
    return x;
  }

  private static long addLong(long x, long y) {
    return Math.addExact(x, y);
  }

  private static long mulLong(long x) {
    return x * 3L;
  }

  private static long shrLong(long x) {
    return x >> 2;
  }

  /** The scalar loop at the INT lane. */
  private static void scalarInt(long[] xs, long[] ys, long[] out, int rows, int cycles,
      int tail) {
    switch (tail) {
      case 0 -> {
        for (int i = 0; i < rows; i++) {
          int y = (int) ys[i];
          int x = cyclesInt((int) xs[i], y, cycles);
          out[i] = x;
        }
      }
      case 2 -> {
        for (int i = 0; i < rows; i++) {
          int y = (int) ys[i];
          int x = cyclesInt((int) xs[i], y, cycles);
          x = addInt(x, y);
          x = mulInt(x);
          out[i] = x;
        }
      }
      case 4 -> {
        for (int i = 0; i < rows; i++) {
          int y = (int) ys[i];
          int x = cyclesInt((int) xs[i], y, cycles);
          x = addInt(x, y);
          x = mulInt(x);
          x = shrInt(x);
          x = addInt(x, y);
          out[i] = x;
        }
      }
      default -> throw new IllegalArgumentException("a tail of " + tail + " steps");
    }
  }

  private static int cyclesInt(int x, int y, int cycles) {
    for (int c = 0; c < cycles; c++) {
      x = mulInt(addInt(x, y));
      x = shrInt(x);
      x = Math.subtractExact(x, x > y ? y : 0);
    }
    return x;
  }

  private static int addInt(int x, int y) {
    return Math.addExact(x, y);
  }

  private static int mulInt(int x) {
    return x * 3;
  }

  private static int shrInt(int x) {
    return x >> 2;
  }

  private static void scalarDrive(Rung r, Columns c) {
    int tail = r.tail().size();
    if (c.lane().isLong()) {
      scalarLong(c.xs(), c.ys(), c.scalarOut(), c.rows(), r.cycles(), tail);
    } else {
      scalarInt(c.xs(), c.ys(), c.scalarOut(), c.rows(), r.cycles(), tail);
    }
  }


  /**
   * Runs Spark's arm and keeps its answers, checks they are far from constant, then runs the
   * fused and the scalar arm once and checks every row of each against them.
   */
  private static void checkArms(String label, Rung r, Columns c, FusedDrive fused) {
    sparkDrive(r.spark(), c);
    System.arraycopy(c.sparkOut(), 0, c.expected(), 0, c.rows());
    var distinct = new HashSet<Long>();
    for (int i = 0; i < Math.min(CHUNK, c.rows()); i++) {
      distinct.add(c.expected()[i]);
    }
    require(distinct.size() >= MIN_DISTINCT,
        label + ": Spark's answers hold " + distinct.size() + " distinct values in a chunk");
    c.dst().fill((byte) 0x5A);
    fused.driveChecked();
    scalarDrive(r, c);
    for (int i = 0; i < c.rows(); i++) {
      long want = c.expected()[i];
      if (c.fusedAt(i) != want || c.scalarOut()[i] != want) {
        throw requirementFailed(label + ": row " + i + " (x " + c.xs()[i] + ", y " + c.ys()[i]
            + ") is " + c.fusedAt(i) + " fused and " + c.scalarOut()[i]
            + " scalar; Spark's is " + want);
      }
    }
  }

  /** {@link #checkArms} for a mixed rung, which has no scalar arm. */
  private static void checkMixed(String label, Rung r, Columns c, FusedDrive fused) {
    sparkDrive(r.spark(), c);
    System.arraycopy(c.sparkOut(), 0, c.expected(), 0, c.rows());
    long distinct = Arrays.stream(c.expected(), 0, CHUNK).distinct().count();
    require(distinct >= MIN_DISTINCT,
        label + ": Spark's answers hold " + distinct + " distinct values in a chunk");
    c.dst().fill((byte) 0x5A);
    fused.driveChecked();
    checkFused(label, c);
  }

  /** Holds every row the fused arm last wrote to Spark's answer. */
  private static void checkFused(String label, Columns c) {
    for (int i = 0; i < c.rows(); i++) {
      if (c.fusedAt(i) != c.expected()[i]) {
        throw requirementFailed(label + ": row " + i + " (x " + c.xs()[i] + ", y " + c.ys()[i]
            + ") is " + c.fusedAt(i) + " fused; Spark's is " + c.expected()[i]);
      }
    }
  }

  // ---------------------------------------------------------------------------------------
  // The run
  // ---------------------------------------------------------------------------------------

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try (Arena arena = Arena.ofConfined()) {
      var rungs = new HashMap<Lane, List<Rung>>();
      for (Lane lane : LANES) {
        var list = new ArrayList<Rung>();
        for (int depth : DEPTHS) {
          list.add(rung(lane, depth, loader));
        }
        rungs.put(lane, list);
      }
      // After the rungs above, so that their class names stay as they are.
      var mixed = new HashMap<MixedLadder, List<MixedRung>>();
      for (MixedLadder ladder : LADDERS) {
        var list = new ArrayList<MixedRung>();
        for (MixedShape shape : ladder.shapes()) {
          list.add(mixedRung(ladder, shape, loader));
        }
        mixed.put(ladder, list);
      }
      reportCaseIds();
      // The witness records from before any kernel runs, so it sees every compile of each.
      var witness = VarkaTierWitness.get();
      for (List<Rung> list : rungs.values()) {
        for (Rung r : list) {
          witness.watch(r.kernel().getClass().getName());
        }
      }
      for (List<MixedRung> list : mixed.values()) {
        for (MixedRung m : list) {
          witness.watch(m.rung().kernel().getClass().getName());
        }
      }
      if (dryRun()) {
        for (Lane lane : LANES) {
          Columns c = Columns.of(arena, lane, DRY_ROWS);
          for (Rung r : rungs.get(lane)) {
            String label = lane.label() + " depth " + r.depth();
            var fused = new FusedDrive(r, c);
            checkArms(label, r, c, fused);
            System.out.println("dry run, " + label + ": " + DRY_ROWS + " rows answer as Spark "
                + "does; " + r.fused().numLiterals() + " literals; bytes " + methodBytes(r.bytes())
                + "; Spark's projection " + r.spark().getClass().getSimpleName());
            // The settle the timed run makes, once, on the deepest rung of each lane, so the
            // witness and its note are exercised without a timing. A drive is a million rows,
            // as the timed run's is: one pass of the small buffer is too little work for C2 to
            // reach the loop inside the settle's wait.
            if (r.depth() == DEPTHS.get(DEPTHS.size() - 1)) {
              System.out.println("dry run, tier at " + label + ", fused: "
                  + settle(fused, numRows / DRY_ROWS));
            }
          }
        }
        for (MixedLadder ladder : LADDERS) {
          Columns c = mixedColumns(arena, ladder, DRY_ROWS);
          for (MixedRung m : mixed.get(ladder)) {
            dryRunMixed(ladder, m, c);
          }
        }
        return;
      }
      for (Lane lane : LANES) {
        section("chain depth past the cap: " + lane.label() + " lane", () -> {
          Columns c = Columns.of(arena, lane, BUFFER_ROWS);
          for (Rung r : rungs.get(lane)) {
            runRung(lane, r, c);
          }
        });
      }
      for (MixedLadder ladder : LADDERS) {
        section("chain depth past the cap: " + ladder.lanes() + " lanes, " + ladder.title(), () -> {
          Columns c = mixedColumns(arena, ladder, BUFFER_ROWS);
          for (MixedRung m : mixed.get(ladder)) {
            runMixed(ladder, m, c);
          }
        });
      }
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }

  /** One depth: the check, the three arms timed, and the byte and tier notes. */
  private void runRung(Lane lane, Rung r, Columns c) {
    String label = lane.label() + " depth " + r.depth();
    var fused = new FusedDrive(r, c);
    checkArms(label, r, c, fused);
    String[] tier = {"not run"};
    boolean[] settled = {false};
    int passes = numRows / c.rows();
    var benchmark = benchmark("depth " + r.depth() + ", " + passes + " passes over "
        + c.rows() + " rows in chunks of " + CHUNK, (long) passes * c.rows()).timed().build();
    benchmark.addTimerCase("fused, cap raised to " + RAISED_CAP, timer -> {
      if (!settled[0]) {
        settled[0] = true;
        tier[0] = settle(fused, passes);
        c.dst().fill((byte) 0x5A);
        fused.driveChecked();
        for (int i = 0; i < c.rows(); i++) {
          require(c.fusedAt(i) == c.expected()[i], label + ": compiled code is wrong at " + i);
        }
      }
      timer.startTiming();
      for (int p = 0; p < passes; p++) {
        fused.drive();
      }
      timer.stopTiming();
    });
    benchmark.addCase("Spark row path (generated UnsafeProjection)",
        iteration -> {
          for (int p = 0; p < passes; p++) {
            sparkDrive(r.spark(), c);
          }
        });
    benchmark.addCase("scalar loop", iteration -> {
      for (int p = 0; p < passes; p++) {
        scalarDrive(r, c);
      }
    });
    runCases(benchmark);
    note("bytes at " + label + ": " + methodBytes(r.bytes()));
    note("tier at " + label + ", fused: " + tier[0]);
  }

  /** A mixed rung in a dry run: the check, the notes, and at the deepest rung the settle. */
  private static void dryRunMixed(MixedLadder ladder, MixedRung m, Columns c) {
    Rung r = m.rung();
    String label = ladder.title() + " depth " + r.depth();
    var fused = new FusedDrive(r, c);
    checkMixed(label, r, c, fused);
    m.function().ifPresent(f -> sparkDrive(f, c));
    System.out.println("dry run, " + label + ": " + DRY_ROWS + " rows answer as Spark does; "
        + m.shape() + "; bytes " + methodBytes(r.bytes()));
    if (r.depth() == MIXED_CAP) {
      System.out.println("dry run, tier at " + label + ", fused: "
          + settle(fused, numRows / DRY_ROWS));
    }
  }

  /** One mixed depth: the check, the fused arm and Spark's timed, and the notes. */
  private void runMixed(MixedLadder ladder, MixedRung m, Columns c) {
    Rung r = m.rung();
    String label = ladder.title() + " depth " + r.depth();
    var fused = new FusedDrive(r, c);
    checkMixed(label, r, c, fused);
    String[] tier = {"not run"};
    boolean[] settled = {false};
    int passes = numRows / c.rows();
    var benchmark = benchmark("depth " + r.depth() + ", " + passes + " passes over "
        + c.rows() + " rows in chunks of " + CHUNK, (long) passes * c.rows()).timed().build();
    benchmark.addTimerCase("fused, cap raised to " + MIXED_CAP, timer -> {
      if (!settled[0]) {
        settled[0] = true;
        tier[0] = settle(fused, passes);
        c.dst().fill((byte) 0x5A);
        fused.driveChecked();
        checkFused(label + ", compiled code", c);
      }
      timer.startTiming();
      for (int p = 0; p < passes; p++) {
        fused.drive();
      }
      timer.stopTiming();
    });
    benchmark.addCase("Spark row path (generated UnsafeProjection)", iteration -> {
      for (int p = 0; p < passes; p++) {
        sparkDrive(r.spark(), c);
      }
    });
    m.function().ifPresent(f -> benchmark.addCase("Spark row path, timestampdiff(MONTH, x, y)",
        iteration -> {
          for (int p = 0; p < passes; p++) {
            sparkDrive(f, c);
          }
        }));
    runCases(benchmark);
    note("shape at " + label + ": " + m.shape());
    note("bytes at " + label + ": " + methodBytes(r.bytes()));
    note("tier at " + label + ", fused: " + tier[0]);
  }

  /** Drives the fused arm until the tier witness reads every dense loop as C2 code. */
  private static String settle(FusedDrive fused, int passes) {
    Class<?> kernelClass = fused.kernel.getClass();
    var s = new Settle(kernelClass, VarkaEmitterTestSupport.loopLevels(kernelClass).keySet(),
        Map.of(), () -> {
          for (int p = 0; p < passes; p++) {
            fused.driveChecked();
          }
        },
        new Settle.Bounds(MIN_WARM_DRIVES, STEADY_FRACTION, WARM_WAIT_MILLIS), true);
    TierState t = Settle.drive(s);
    return (t.settled() ? "settled" : "not settled" + t.why()) + " after " + t.drives()
        + " drives, loops C2 " + t.loopsC2() + ", kernel code " + t.kernelLevels();
  }
}
