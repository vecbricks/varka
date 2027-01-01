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

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.ToIntFunction;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.AddMonths;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDateDynamic;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.NarrowConversionForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.*;

/**
 * What an emitted loop method may carry and what each node costs against it: the group budget
 * and the fused ceiling, the per-lowering weights the calendar nodes and the divisions are
 * priced at (each calendar weight a shared civil-from-days prefix plus the node's own tail),
 * the temporary-slot counts those lowerings reserve, and {@link #weightOf}, which prices a node
 * for the grouping pass. The emitter imports these statically; the entry the compiler asks,
 * {@code VarkaLoopEmitter.fitsBudgets}, stays on the emitter.
 *
 * <p>Weight is a proxy. The quantities the JVM actually enforces - a method's bytecode length,
 * a class's constant pool, a method's parameter slots - are the limits at the top of this
 * class, and {@link #overLimits} reads an emitted class against them ({@code VARKA-87.md}).
 * One more is C1's rather than the class file's: the Vector API call sites a group method
 * carries, bounded by {@link #CALL_SITE_BUDGET} and read by {@link #groupsOverCallSites}
 * ({@code VARKA-209.md}).
 */
final class VarkaEmitBudget {

  private VarkaEmitBudget() {
  }

  // ---------------------------------------------------------------------------------------------
  // What the JVM enforces: bytes and entries, not weight.
  // ---------------------------------------------------------------------------------------------

  /**
   * The bytecode length past which HotSpot never compiles a method, at any tier. It is
   * {@code HugeMethodLimit}, a develop-only flag fixed at 8000 in a product build, applied
   * whenever {@code DontCompileHugeMethods} is on, which it is by default. A method over it is
   * not an error: it loads, verifies and runs - interpreted, with every vector operation boxed,
   * for the life of the JVM, and nothing reports that it did. This is the limit that bites
   * first. Two more sit below it and are not limits in the same sense: C1 refuses a method past
   * a count of Vector API call sites ("out of virtual registers"), which is register pressure
   * and only correlates with bytes, so such a method is interpreted until C2 compiles it - the
   * budget {@link #CALL_SITE_BUDGET} holds a wide group's methods under that count; and a loop
   * reaches C2 quickly through its backedges where a method with no loop, such as an epilogue,
   * reaches it only by invocation count. See {@code VARKA-87.md} 2.3 and 2.6.5.
   */
  static final int HUGE_METHOD_LIMIT = 8000;

  /**
   * The class-file format's cap on one method's bytecode length: a {@code u2} of code bytes. The
   * Class-File API enforces it while a class is assembled, by refusing the build, so a method
   * over it is never in a class {@link VarkaEmittedClass#measure} could read; the emitter reads
   * the refusal instead ({@link VarkaEmittedClass#refused}) and declines on it.
   */
  static final int METHOD_CODE_CAP = 65535;

  /**
   * The class-file format's cap on {@code constant_pool_count}. The count includes the unused
   * slot zero, which is why {@link VarkaEmittedClass#constantPoolCount} reports it that way. A
   * kernel of many distinct literals, divisors and magic constants approaches this from a
   * direction method length never does, which is why it is counted separately.
   */
  static final int CONSTANT_POOL_CAP = 65535;

  /** The JVM's cap on a method's parameter slots, {@code this} included. */
  static final int PARAMETER_SLOT_CAP = 255;

  /**
   * Every way an emitted class is over what the JVM enforces, one sentence each, naming the
   * method and the number; empty when the class is within every limit. A method over
   * {@link #HUGE_METHOD_LIMIT} is reported although it would load, because it would never be
   * compiled, and an emitted method that is never compiled is the failure this class is here
   * to make visible. The tools print this list; the emitter acts on the form below, measured
   * against the budget it was given.
   */
  static List<String> overLimits(VarkaEmittedClass emitted) {
    return overLimits(emitted, HUGE_METHOD_LIMIT);
  }

  /**
   * As above, with {@code methodLimit} in place of {@link #HUGE_METHOD_LIMIT}: the emitter
   * measures against {@link VarkaEmitOptions#methodByteBudget}, which is that limit in
   * production and a small number in a test that wants to see a regroup or a decline on a
   * shape of a few outputs.
   */
  static List<String> overLimits(VarkaEmittedClass emitted, int methodLimit) {
    List<String> findings = new ArrayList<>();
    for (Map.Entry<String, Integer> e : emitted.codeLength().entrySet()) {
      if (e.getValue() > METHOD_CODE_CAP) {
        findings.add(e.getKey() + " is " + e.getValue() + " bytes, over the class-file cap of "
            + METHOD_CODE_CAP + ": the class cannot be built");
      } else if (e.getValue() > methodLimit) {
        findings.add(e.getKey() + " is " + e.getValue() + " bytes, over the method budget of "
            + methodLimit + (methodLimit == HUGE_METHOD_LIMIT
                ? " (HugeMethodLimit): HotSpot never compiles it" : ""));
      }
    }
    for (Map.Entry<String, Integer> e : emitted.parameterSlots().entrySet()) {
      if (e.getValue() > PARAMETER_SLOT_CAP) {
        findings.add(e.getKey() + " takes " + e.getValue() + " parameter slots, over the cap of "
            + PARAMETER_SLOT_CAP);
      }
    }
    if (emitted.constantPoolCount() > CONSTANT_POOL_CAP) {
      findings.add("the constant pool has " + emitted.constantPoolCount()
          + " entries, over the cap of " + CONSTANT_POOL_CAP);
    }
    return findings;
  }

  /**
   * The groups with a method over {@code methodLimit}, each with its largest such method:
   * what the emitter's regroup splits. A group's methods are its loop and its epilogue on
   * each side, so the largest of the four decides.
   */
  static SortedMap<Integer, Map.Entry<String, Integer>> groupsOver(VarkaEmittedClass emitted,
      int methodLimit) {
    return groupsOver(emitted.codeLength(), methodLimit);
  }

  /**
   * {@link #groupsOver} over any per-method measure: the groups with a method whose
   * {@code measure} is over {@code limit}, each with its largest such method. The byte budget
   * reads the code lengths through it, the call-site budget the vector call sites.
   */
  private static SortedMap<Integer, Map.Entry<String, Integer>> groupsOver(
      Map<String, Integer> measure, int limit) {
    SortedMap<Integer, Map.Entry<String, Integer>> over = new TreeMap<>();
    for (Map.Entry<String, Integer> e : measure.entrySet()) {
      int g = VarkaMethodNames.groupOf(e.getKey());
      if (g >= 0 && e.getValue() > limit
          && (!over.containsKey(g) || over.get(g).getValue() < e.getValue())) {
        over.put(g, e);
      }
    }
    return over;
  }

  // ---------------------------------------------------------------------------------------------
  // What C1 enforces: a group method's Vector API call sites.
  // ---------------------------------------------------------------------------------------------

  /**
   * The most Vector API call sites one emitted group method - a loop method, or the epilogue
   * beside it - carries by default: the invocations of {@code IntVector} and the other vector
   * classes in its body, as {@link VarkaEmittedClass#vectorCallSites} counts them.
   *
   * <p><b>Why methods are bounded in this unit.</b> C1 compiles a method by inlining every
   * Vector API call into its own intermediate form, and it refuses a method whose form needs
   * more virtual registers than it has ("out of virtual registers in LIR generator"). The
   * refusal follows the count of vector call sites far better than the method's bytes, and it
   * is costly. A loop method C1 refuses runs interpreted, boxing every vector, for seconds
   * until C2 compiles it, and in some JVMs then enters the deoptimization cycle for good; an
   * epilogue C1 refuses has no back edge to reach C2 by, so it runs interpreted on every batch
   * that leaves a remainder until invocation counts bring C2. A method under C1's limit is
   * compiled at once and runs at speed from its first second. See {@code VARKA-209.md} 9
   * and 10.
   *
   * <p><b>What the count is not.</b> It is C1's register need by proxy. It leaves out the
   * mask, shuffle and species calls and the {@code VarkaVectorSupport} helpers, which C1 inlines
   * too, and a site's cost differs by shape: a {@code make_date} producer compiles at a count
   * the cheap tails are refused at. The value was read on the cheap tails, at the 512-bit and
   * 128-bit species, on JDK 25; a mask-heavy wide group, such as a split-condition filter's, and
   * the 256-bit species are uncalibrated ({@code m10/SCOPE.md} item 61).
   *
   * <p><b>What the budget does.</b> The emitter reads each group method's count off the built
   * class, beside its bytes, and a group whose loop or epilogue is over the budget is split
   * through the byte budget's regroup ({@code VarkaLoopEmitter.emit}) while it holds more than
   * {@link #HEAVY_GROUP_OUTPUTS} outputs. It never costs a kernel: a group it cannot bring
   * under stands, since a method C2 compiles in seconds still beats the row fallback, and a
   * class its splits would make decline - the driver gains a call per group - is built again
   * without them.
   *
   * <p><b>The value.</b> The last count C1 compiled, six under the first it refused
   * ({@code VARKA-209.md} 10.1). An emit option ({@link VarkaEmitOptions#callSiteBudget}, 0
   * for off), so a retune is priced rather than argued and the arm without it stays measurable;
   * {@code VarkaInliningCliffSuite} is the guard that says when a JDK moves the boundary.
   */
  public static final int CALL_SITE_BUDGET = 93;

  /**
   * The most outputs a group may hold and still keep a method over {@link #CALL_SITE_BUDGET}:
   * the call-site budget splits a group only while it holds more outputs than this.
   *
   * <p>A narrow group over the budget is a group of heavy outputs - one {@code make_date} with
   * its prefix is at the budget alone, the size ladder's entry is past it - and no split brings
   * such outputs under C1. Splitting them to one output a method would only add a call, a loop
   * and the prefix's loads per method per batch, at steady state and for good. What a narrow
   * group past C1 risks is its wait for C2, and the census found that bounded: narrow groups
   * settled within seconds and did not cycle, where wide groups of cheap outputs past C1 did.
   * So the budget bounds the wide groups and leaves the narrow ones. Six is the most outputs the
   * fused ceiling packs of the heaviest calendar nodes. See {@code VARKA-209.md} 11.2 and
   * 11.3. The option is {@link VarkaEmitOptions#heavyGroupOutputs}, where 0 and 1 alike split
   * every group over the budget down to single outputs.
   */
  public static final int HEAVY_GROUP_OUTPUTS = 6;

  /**
   * The groups with a loop or epilogue method over {@code callSiteBudget} vector call sites,
   * each with its largest such method: what the emitter's regroup splits on the call-site
   * budget. A group's epilogue carries about its loop's count, so the larger of the two
   * decides, as it does for the bytes.
   */
  static SortedMap<Integer, Map.Entry<String, Integer>> groupsOverCallSites(
      VarkaEmittedClass emitted, int callSiteBudget) {
    return groupsOver(emitted.vectorCallSites(), callSiteBudget);
  }

  /**
   * Every group method over {@code callSiteBudget}, one sentence each, naming the method and
   * the count; empty when every one is under the budget. For the tools, beside
   * {@link #overLimits}: such a method is what the emitter leaves when its group is a narrow one
   * or splitting it would have declined the class, and it is worth seeing, since C1 refuses it
   * and it runs interpreted until C2 compiles it.
   */
  static List<String> overCallSiteBudget(VarkaEmittedClass emitted, int callSiteBudget) {
    List<String> findings = new ArrayList<>();
    for (Map.Entry<String, Integer> e : emitted.vectorCallSites().entrySet()) {
      if (VarkaMethodNames.groupOf(e.getKey()) >= 0 && e.getValue() > callSiteBudget) {
        findings.add(e.getKey() + " carries " + e.getValue() + " vector call sites, over the "
            + "call-site budget of " + callSiteBudget + ": C1 refuses it, so it runs "
            + "interpreted until C2 compiles it");
      }
    }
    return findings;
  }

  /**
   * The deepest op path (root to leaf, per output) the emitter accepts, fixed by measurement
   * (VarkaEmitterParityBenchmark; details in VARKA-9.md): fused throughput declines only
   * gently with depth while sequential passes collapse linearly, so the cap bounds emitted
   * method size and register pressure by policy, well past any depth a real projection
   * produces, rather than marking a measured performance edge. Condition nodes count. It is what
   * {@link VarkaEmitOptions#maxChainDepth}'s auto value resolves to for every tree but one of
   * the int lane alone, one of the long lane alone or of the int and the long lane at 256 bits
   * or wider, one of those two and the double lane at 256 bits, and a port's
   * ({@link #chainDepthCap}); a benchmark raises the option to price the depths past it
   * (VARKA-620).
   */
  public static final int MAX_CHAIN_DEPTH = 16;

  /**
   * The value of {@link VarkaEmitOptions#maxChainDepth} that leaves the cap to the output's lane,
   * which is its default.
   */
  public static final int AUTO_CHAIN_DEPTH = 0;

  /**
   * The auto cap of an output whose tree holds only the int lane: a fused chain of int adds,
   * subtractions, multiplications, compares and selects is 8 to 34 times faster than the row path
   * to depth 64 at both vector widths (VARKA-620, {@code VarkaChainDepthBenchmark}). That is the
   * only int shape measured: the narrow and floating lanes are not in the reading, nor are the
   * calendar and bounded division chains, which are int-lane trees too and are admitted to 64
   * without a measurement. The long lane has its own cap, by its width
   * ({@link #LONG_LANE_MAX_CHAIN_DEPTH}), and so have the two lanes in one tree
   * ({@link #INT_LONG_MAX_CHAIN_DEPTH}), the two beside the double lane
   * ({@link #INT_LONG_DOUBLE_MAX_CHAIN_DEPTH}) and a port ({@link #PORT_MAX_CHAIN_DEPTH}); any
   * other tree keeps {@link #MAX_CHAIN_DEPTH}.
   */
  public static final int INT_LANE_MAX_CHAIN_DEPTH = 64;

  /**
   * The auto cap of an output whose tree holds only the long lane, where the long vector is at
   * least {@link #LONG_LANE_DEEP_MIN_BITS} wide (VARKA-697). The same benchmark's BIGINT chain,
   * on an AMD EPYC 7763 at 256 bits, is 4.4 to 7.6 times faster fused than on Spark's row path at
   * depths 16 to 64, and its loop is C2 code at every depth ({@code sql/varka/plans/m8/}
   * {@code VARKA-620.md} 9, from {@code sql/catalyst/benchmarks/}
   * {@code VarkaChainDepthBenchmark-jdk25-runner-epyc7763-results.txt}). 64 is the deepest depth
   * measured. The lowered decimal networks are trees of this lane, 15 to 28 levels high alone
   * and 26 to 60 once wrapped ({@code results/VARKA-630-decimal-shapes.txt}), so a cap of 16
   * declines them; the reading is of BIGINT arithmetic and does not price those shapes.
   */
  public static final int LONG_LANE_MAX_CHAIN_DEPTH = 64;

  /**
   * The auto cap of an output whose tree holds the int and the long lane and no other, where the
   * long vector is at least {@link #LONG_LANE_DEEP_MIN_BITS} wide (VARKA-671): the calendar of a
   * timestamp, which divides a long count of microseconds into days, computes on ints and widens
   * back. At depths 24 and 32 the months between two timestamps and the month buckets are 5.5 to
   * 14 times faster fused than on Spark's row path on an AMD EPYC 7763 at 256 bits, and 8 to 38
   * times on an EPYC 9V74 at 256 and 512 ({@code VarkaChainDepthBenchmark},
   * {@code sql/varka/plans/m9/VARKA-671.md} 9). 32 is the deepest depth measured. A tree with a
   * third lane is not in the reading: one with {@code DOUBLE} has its own
   * ({@link #INT_LONG_DOUBLE_MAX_CHAIN_DEPTH}), and one with a narrow lane has none.
   */
  public static final int INT_LONG_MAX_CHAIN_DEPTH = 32;

  /**
   * The auto cap of an output whose tree holds the int, the long and the double lane and no other,
   * where the long vector is {@link #THREE_LANE_DEEP_BITS} wide (VARKA-670): {@code
   * months_between}, which does the calendar of two timestamps on ints and longs and answers a
   * double. At depths 16, 24 and 32 it is 9.5 to 16 times faster fused than on Spark's row path
   * on an AMD EPYC 7763 at 256 bits ({@code VarkaChainDepthBenchmark}, {@code
   * sql/varka/plans/m9/VARKA-670.md} 9). 32 is the deepest depth measured.
   */
  public static final int INT_LONG_DOUBLE_MAX_CHAIN_DEPTH = 32;

  /**
   * The narrowest long vector, in bits, at which a tree of the long lane takes
   * {@link #LONG_LANE_MAX_CHAIN_DEPTH}, and one of the int and the long lane
   * {@link #INT_LONG_MAX_CHAIN_DEPTH}. Under {@code -XX:MaxVectorSize=16} on the same runner,
   * where a long vector has two lanes, the fused BIGINT chain is 6.4 to 9.3 times slower than the
   * row path at every depth, depth 16 included ({@code VARKA-620.md} 9, the {@code -128bit-}
   * results file), so at 128 bits a deeper cap would only fuse more of a chain that loses, and
   * the cap stays {@link #MAX_CHAIN_DEPTH}. At 512 bits, on an EPYC 9V74, the BIGINT chain is 6.6
   * to 12.9 times faster fused than on the row path at depths 16 to 64 (the {@code
   * -epyc9v74avx512-} results file). A tree of two lanes keeps 16 at 128 bits too: at depth 32 the
   * months between two timestamps lose there to Spark's one call of {@code timestampdiff}, 66.7 ns
   * a row to 63.1 on a Xeon 6975P-C ({@code VARKA-671.md} 9).
   */
  static final int LONG_LANE_DEEP_MIN_BITS = 256;

  /**
   * The one width of a long vector, in bits, at which a tree of the int, the long and the double
   * lane takes {@link #INT_LONG_DOUBLE_MAX_CHAIN_DEPTH}. It is no lower bound, as
   * {@link #LONG_LANE_DEEP_MIN_BITS} is: no run has timed such a tree at 128 or at 512 bits, and a
   * width keeps {@link #MAX_CHAIN_DEPTH} until one shows that it does not lose there.
   */
  static final int THREE_LANE_DEEP_BITS = 256;

  /**
   * The auto cap of an output whose tree holds an fdlibm port ({@code VarkaMathPort},
   * `VARKA-345.md` 10.2). A port's depth is its C function's operation sequence, which no
   * rebalancing shortens: {@code exp}'s is 36 levels, its polynomial alone ten, over the double,
   * long and int lanes, so it hit {@link #MAX_CHAIN_DEPTH}. The cap keeps a runaway
   * expansion from being emitted at all; the method byte budget bounds a port's size, as
   * it does every method's. The ports alone build {@link VarkaConversionNodes.ReinterpretLane}, a
   * value's raw bits at the other lane, so a tree holds a port exactly when it holds that node.
   * No single SQL function reaches this cap, but ports composed in one tree do: the
   * blended {@code atan2} port is 49 levels over operands that hold the {@code sin} and
   * {@code cos} ports, which is why the haversine kernel keeps the {@code atan2} call
   * ({@code VARKA-774.md}); under {@code mathPortDispatch} its finish form takes
   * {@link #POW_PORT_MAX_CHAIN_DEPTH}.
   */
  public static final int PORT_MAX_CHAIN_DEPTH = 64;

  /**
   * The auto cap of an output whose tree holds {@code pow}'s port. e_pow.c is two functions in
   * sequence, a base-2 logarithm to extra precision and then an exponential of its product with
   * {@code y}, and its expansion stands 109 levels high over two columns (the vector 106, the
   * guard 107; {@code VarkaPowPortSuite}'s depth tests read the height as built), over
   * {@link #PORT_MAX_CHAIN_DEPTH}. Like that cap this one only keeps a runaway expansion from
   * being emitted; the method byte budget bounds the size. Only {@code VarkaMathPort.pow} and
   * {@code VarkaMathPort.atan2Dispatched} (VARKA-784e, built under {@code mathPortDispatch}, a
   * body far below this cap) build a two-operand {@link VarkaMathNodes.MathFinish}, so a tree
   * holds this port when it holds one, and no other tree's cap moves: {@code sinh}'s,
   * {@code exp}'s, {@code sin}'s and {@code cos}'s one-operand finishes keep the port cap.
   */
  public static final int POW_PORT_MAX_CHAIN_DEPTH = 128;

  /**
   * The deepest op path {@code root} may have under {@code options}: its {@code maxChainDepth}
   * where one is set, on every lane and at every width, which lowers a 64 as well as raising a
   * 16, and where it is auto 64 for a tree that holds the int lane alone, 64 for a tree that holds
   * the long lane alone and 32 for one that holds the int and the long lane where the long vector
   * is at least {@link #LONG_LANE_DEEP_MIN_BITS} wide, 32 for one that holds those two and the
   * double lane where it is {@link #THREE_LANE_DEEP_BITS} wide, and 16 for any other. An explicit
   * 16 is 16 on the int lane too, which a default that read 16 as unset could not say.
   *
   * <p>The tree, not the root's lane, decides, and a tree of two lanes is neither's: a BIGINT
   * chain narrowed to an int root, or an int column widened into a BIGINT chain, has the cap that
   * was measured of the two together. A tree of any other lanes keeps 16: the narrow lanes and
   * {@code FLOAT}, which no depth benchmark has measured, alone or beside the long one, and
   * {@code DOUBLE} without both the int and the long one: its vector is as wide as the long one,
   * but the 64-bit reading is of BIGINT arithmetic, not of floating operations, and the reading of
   * three lanes is of a calendar's. A tree that holds a port takes
   * {@link #PORT_MAX_CHAIN_DEPTH} by auto, whatever its lanes, and a tree that holds {@code pow}'s
   * port or {@code atan2}'s dispatched form, a two-operand {@link VarkaMathNodes.MathFinish}, takes
   * {@link #POW_PORT_MAX_CHAIN_DEPTH}.
   *
   * <p>This is the cap of a value root, a projection's entry. A condition root, a filter's fold
   * of conjuncts, is held to it conjunct by conjunct ({@link #chainDepthExcess}).
   */
  public static int chainDepthCap(VarkaEmitOptions options, VarkaVectorIR root) {
    return capOf(options, VarkaVectorIR.lanesIn(root), VarkaVectorIR.holdsReinterpret(root),
        VarkaVectorIR.holdsFinish(root));
  }

  /**
   * {@link #chainDepthCap} of a tree that holds {@code lanes}, a port where {@code port}, and
   * {@code pow}'s port where {@code finish}.
   */
  private static int capOf(VarkaEmitOptions options, Set<VarkaVectorIR.LaneType> lanes,
      boolean port, boolean finish) {
    int set = options.maxChainDepth();
    if (set != AUTO_CHAIN_DEPTH) {
      return set;
    }
    if (finish) {
      return POW_PORT_MAX_CHAIN_DEPTH;
    }
    if (port) {
      return PORT_MAX_CHAIN_DEPTH;
    }
    if (lanes.equals(Set.of(VarkaVectorIR.LaneType.INT))) {
      return INT_LANE_MAX_CHAIN_DEPTH;
    }
    // The width is asked only of the three kinds of tree whose cap it decides.
    boolean longs = lanes.equals(Set.of(VarkaVectorIR.LaneType.LONG));
    boolean intsAndLongs =
        lanes.equals(Set.of(VarkaVectorIR.LaneType.INT, VarkaVectorIR.LaneType.LONG));
    if ((longs || intsAndLongs) && longVectorBits(options) >= LONG_LANE_DEEP_MIN_BITS) {
      return longs ? LONG_LANE_MAX_CHAIN_DEPTH : INT_LONG_MAX_CHAIN_DEPTH;
    }
    boolean threeLanes = lanes.equals(Set.of(VarkaVectorIR.LaneType.INT,
        VarkaVectorIR.LaneType.LONG, VarkaVectorIR.LaneType.DOUBLE));
    if (threeLanes && longVectorBits(options) == THREE_LANE_DEEP_BITS) {
      return INT_LONG_DOUBLE_MAX_CHAIN_DEPTH;
    }
    return MAX_CHAIN_DEPTH;
  }

  /**
   * The bits of the long vector the auto cap of a tree of the long lane, alone, beside the int one
   * or beside the int and the double one, is resolved for. Where {@code options} name a width
   * ({@link VarkaEmitOptions#chainCapLongBits}), it is that one: a session resolves it once on the
   * driver and the plan carries it, so the compile at planning and an executor's compile of the
   * same entry read one value whatever each JVM's own vectors are. Otherwise it is the width a
   * kernel emitted under {@code options} computes with: the lane count the emitter bakes for the
   * long lane ({@link Lane#emitLanes}, which is {@link VarkaEmitOptions#lanesOverride} where a test
   * or the option matrix pins a width), and where it bakes none this JVM's
   * {@code LongVector.SPECIES_PREFERRED}, which the kernel then reads at run time and which
   * {@code -XX:MaxVectorSize} narrows.
   *
   * <p>A named width decides the cap alone, never what is emitted: an executor whose long vector
   * is narrower than the driver's emits the tree the driver admitted at its own lane count. The
   * kernel answers the same and runs slower than the row path there (the 128-bit reading above),
   * which is the price of one verdict for the whole plan.
   */
  static int longVectorBits(VarkaEmitOptions options) {
    if (options.chainCapLongBits() != 0) {
      return options.chainCapLongBits();
    }
    int baked = Lane.emitLanes(options, Lane.LONG);
    return (baked != 0 ? baked : Lane.LONG.preferredLanes) * Long.SIZE;
  }

  /**
   * The cap {@code root}'s chains are over, or 0 where they fit; {@code height} is the height of
   * each node of its tree, as the caller counts it. The emitter's analysis and the compiler's
   * budget check both ask here, so the two cannot disagree.
   *
   * <p>A value root is held whole: its height against {@link #chainDepthCap} of its tree.
   *
   * <p>A condition root is a filter's fused conjuncts, which the compiler folds into one tree of
   * {@code And} nodes and the emitter computes in one loop. The cap bounds a chain of values,
   * and the fold has none of its own: each conjunct, a subtree below the root's {@code And}
   * nodes, is held to the cap of its own values at its own height, so a conjunct fits or not the
   * same alone, first or last in the WHERE. A conjunct of a narrower lane is lifted to the lane
   * the conjuncts meet on by widening the values it compares ({@code VarkaConditionCompiler}'s
   * lifts). Such a conjunct, one whose every compared value is a {@link
   * VarkaConversionNodes.WidenLane},
   * is read below the widenings, by the lanes and the height it has alone: an int conjunct beside
   * a BIGINT one keeps the int lane's cap, and the BIGINT one the long lane's. Any other
   * conjunct is read as it stands, so one that compares a BIGINT value with a widened int one is
   * a tree of two lanes. The fold's own levels are {@code And}s of the conjuncts' masks, a
   * logarithm of the conjunct count in the compiler's balanced fold; they count against no
   * conjunct and are held to {@link #MAX_CHAIN_DEPTH}, or to the option where it is set.
   */
  static int chainDepthExcess(VarkaEmitOptions options, VarkaVectorIR root,
      ToIntFunction<VarkaVectorIR> height) {
    if (root instanceof VarkaVectorIR.Cond cond) {
      return foldExcess(options, cond, 0, height, new HashMap<>());
    }
    int cap = chainDepthCap(options, root);
    return height.applyAsInt(root) > cap ? cap : 0;
  }

  /**
   * {@link #chainDepthExcess} of the fold below {@code cond}, which sits under {@code levels}
   * of the root's {@code And} nodes; {@code deepest} is the most levels each node was met under,
   * so a node the fold shares is asked once.
   */
  private static int foldExcess(VarkaEmitOptions options, VarkaVectorIR.Cond cond, int levels,
      ToIntFunction<VarkaVectorIR> height, Map<VarkaVectorIR, Integer> deepest) {
    Integer met = deepest.put(cond, levels);
    if (met != null && met >= levels) {
      deepest.put(cond, met);
      return 0;
    }
    if (cond instanceof VarkaCondNodes.And and) {
      int left = foldExcess(options, and.left(), levels + 1, height, deepest);
      return left != 0 ? left : foldExcess(options, and.right(), levels + 1, height, deepest);
    }
    int foldCap =
        options.maxChainDepth() != AUTO_CHAIN_DEPTH ? options.maxChainDepth() : MAX_CHAIN_DEPTH;
    if (levels > foldCap) {
      return foldCap;
    }
    var values = new ArrayList<VarkaVectorIR>();
    comparedValues(cond, values, new HashSet<>());
    boolean lifted = !values.isEmpty()
        && values.stream().allMatch(v -> v instanceof VarkaConversionNodes.WidenLane);
    if (!lifted) {
      int cap = chainDepthCap(options, cond);
      return height.applyAsInt(cond) > cap ? cap : 0;
    }
    Set<VarkaVectorIR.LaneType> lanes = EnumSet.noneOf(VarkaVectorIR.LaneType.class);
    boolean port = false;
    boolean finish = false;
    for (VarkaVectorIR value : values) {
      VarkaVectorIR own = VarkaVectorIR.unwidened(value);
      lanes.addAll(VarkaVectorIR.lanesIn(own));
      port |= VarkaVectorIR.holdsReinterpret(own);
      finish |= VarkaVectorIR.holdsFinish(own);
    }
    int cap = capOf(options, lanes, port, finish);
    return liftedHeight(cond, height, new HashMap<>()) > cap ? cap : 0;
  }

  /** The values {@code cond} compares: its condition nodes' children that are no condition. */
  private static void comparedValues(VarkaVectorIR.Cond cond, List<VarkaVectorIR> values,
      Set<VarkaVectorIR> seen) {
    if (!seen.add(cond)) {
      return;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(cond)) {
      if (child instanceof VarkaVectorIR.Cond c) {
        comparedValues(c, values, seen);
      } else {
        values.add(child);
      }
    }
  }

  /** The height of a lifted conjunct's {@code node} with each compared value read unwidened. */
  private static int liftedHeight(VarkaVectorIR node, ToIntFunction<VarkaVectorIR> height,
      Map<VarkaVectorIR, Integer> memo) {
    if (!(node instanceof VarkaVectorIR.Cond)) {
      return height.applyAsInt(VarkaVectorIR.unwidened(node));
    }
    Integer known = memo.get(node);
    if (known != null) {
      return known;
    }
    int tallest = -1;
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      tallest = Math.max(tallest, liftedHeight(child, height, memo));
    }
    memo.put(node, tallest + 1);
    return tallest + 1;
  }

  /**
   * The most literals a one-output loop body hoists into vector locals; past it every broadcast
   * is inlined at its use. The hoist measured as a win up to a chain's worth of literals, one
   * per level of a 16-deep chain ({@code VARKA-9.md}), so it shares {@link #MAX_CHAIN_DEPTH}'s
   * value. It is a literal count, not a depth, and does not move with the depth option.
   */
  static final int HOIST_LITERALS = 16;

  /**
   * The most distinct op nodes one emitted kernel may hold, across all outputs after CSE, in the
   * form without a byte budget ({@code methodByteBudget} 0). Depth alone does not bound method
   * size once outputs multiply, and that form has nothing else that does, so this is its
   * total-size bound. Under the byte budget - the default - it does not apply: every method is
   * measured in bytes and regrouped until it fits, and a kernel no regroup can fit (a driver past
   * the budget, which grows with the outputs) is declined with a reason, at plan time. The cap had
   * been a proxy for that size, and it admitted a quarter of the entries a real wide projection
   * has ({@code VARKA-190.md} 1).
   */
  public static final int MAX_FUSED_NODES = 64;

  /**
   * The most input columns one emitted loop may read. A node's referenced-column set is a long
   * bitset, which fixes the representation limit at 64; real projections reference a handful.
   */
  public static final int MAX_INPUTS = 64;

  /**
   * The most op nodes one emitted <i>loop method</i> carries. Outputs are partitioned into
   * sibling loop methods within this budget.
   *
   * <p><b>Why bound a method at all.</b> Past a count of vector call sites C1 refuses a loop
   * method and it runs interpreted until C2 lands, so a method that grows without limit has a
   * window in which it is very slow; {@link #CALL_SITE_BUDGET} bounds that count for wide
   * groups, and this weight budget is the coarser bound that runs before anything is built.
   * Keeping methods small also keeps each one's C2 node and inlining budgets to itself, so no
   * method's size can cost another its intrinsics.
   *
   * <p><b>Why 16 rather than more.</b> Of nine shapes surveyed across budgets from 16 to 64,
   * three regroup at all and only one above 24 - and that one saves a single lane op out of
   * 38. Raising the budget therefore buys almost nothing while growing every method toward
   * C1's refusal threshold. See {@code VARKA-71.md} 10.5.
   *
   * <p><b>Grouping.</b> Greedy over the output order, counting only nodes new to the group, so
   * outputs sharing subtrees tend to land together and keep their cross-output CSE. A single
   * output wider than the budget gets its own group untouched: splitting inside one output
   * would forfeit the register residency that is the point of fusing at all.
   *
   * <p><b>Two exceptions let a method exceed this budget</b>, both because the wider method is
   * less work rather than more. An output that reuses a civil-from-days prefix the group
   * already computes may join up to {@link #FUSED_CEILING}, since skipping the prefix is a
   * saving; and under {@link VarkaEmitOptions#shareWholeNodes} an output that reuses whole
   * nodes may join too. {@code groupOutputs} implements both.
   *
   * <p><b>Where the budget does not bind.</b> The emit cost model's prediction bounds a group in
   * this budget's place, up to {@link #FUSED_CEILING}, wherever it can: with the plan's margins,
   * a call-site budget, and a group it prices
   * ({@link VarkaEmitOptions#groupBudgetUnderPrediction}, VARKA-254). The budget binds everywhere
   * else, and under that option.
   *
   * <p><b>What this bound is not.</b> It is not a compile-time bound. C2's compile time is
   * roughly linear in op count - about 1.1 ms per op at AVX-512, measured on a ladder from 20
   * to 248 ops - so even the widest method compiles in a few hundred milliseconds. A loop that
   * appears to stall for seconds is a compile task queued behind others under load, which is a
   * scheduling property no per-method budget can bound. That measurement is one host, one JDK
   * and one shape family, so it does not license "no cliff exists": a lowering with more live
   * values per op could still spill. See {@code VARKA-43.md} 8, and {@code SKILLS.md} for
   * the three-width ladder.
   *
   * <p>The parity benchmark keeps the split and merged forms of the same shape side by side,
   * so a future retune of this constant is measured rather than argued.
   */
  public static final int GROUP_BUDGET = 16;

  /**
   * The most op nodes one emitted loop method carries when its outputs share a civil-from-days
   * prefix. {@link #GROUP_BUDGET} is the bound on a method whose outputs share nothing but whole
   * nodes; an output whose calendar prefix a group already computes joins that group past the
   * budget and up to this, because joining lets it skip emitting that prefix - the one situation
   * where a wider method is strictly less work rather than a trade (see {@code groupOutputs}). Set
   * by the ladder in {@code VARKA-32.md} section 7.6: one method kept winning through twelve
   * outputs (700 ops) at both widths, so the bound comes from compile time - an eight-output method
   * of 376 ops has every method at tier 4 within 894 ms of its first compile, the twelve-output one
   * takes 1.9 s, and the rule was one second. A method near this ceiling is past what C1
   * compiles, so it would run interpreted until C2 lands; {@link #CALL_SITE_BUDGET} splits
   * such a group after the class is measured when it is a wide one, which is why the ceiling
   * can stay a bound on the prefix sharing alone. An emit option
   * ({@link VarkaEmitOptions#fusedCeiling}) so a retune is priced rather than argued.
   */
  public static final int FUSED_CEILING = 400;

  // ---------------------------------------------------------------------------------------------
  // What a calendar node weighs: one shared civil-from-days prefix plus the node's own tail.
  // ---------------------------------------------------------------------------------------------

  /**
   * What the civil-from-days prefix costs: the {@code IntVector} ops {@code emitChronoPrefix}
   * emits for one date - 29 with the March-month step, 27 where the month step is elided because no
   * tail in the group reads the month. The weight is a shape property, so it takes the full form.
   *
   * <p>Like every weight, it is counted net of the operands' loads, the literals' broadcasts and
   * the output's store, which a group pays once per column and per output whatever it computes.
   *
   * <p>This is the part of a calendar node's weight that a loop method pays <i>once</i>, however
   * many calendar outputs over the same date it holds (see {@code groupOutputs}); each node's
   * {@code *_TAIL_WEIGHT} below is what it pays per output. Every calendar weight is written as the
   * sum of the two, so the split {@code addOps} counts with and the total {@link #weightOf}
   * reports cannot drift apart.
   *
   * <p>How the register was taken, so the next recount does it the same way: every node was emitted
   * alone and beside {@code month(d)} in one loop method ({@code dev/varka_emit.sh "month(d)"
   * "<node>" --options groupBudget=200}), and the pair's {@code loopDense0} count minus {@code
   * month(d)}'s own (35) is the node's tail; {@code dayofmonth(d)} alone (36) less its load and
   * store (2) and its tail (5) is the prefix. {@code VarkaEmitterBudgetSuite} pins every line of
   * the register against the emitted bytes, so a lowering change that moves a count fails there
   * rather than leaving a weight to drift.
   */
  static final int CHRONO_PREFIX_WEIGHT = 29;

  /**
   * What a calendar node weighs in place of {@link #CHRONO_PREFIX_WEIGHT} when its prefix is
   * materialized by an earlier group (VARKA-198): the loads of the prefix's six vectors from the
   * scratch region, one operation each, where the prefix itself is twenty-nine.
   */
  static final int CHRONO_PREFIX_LOAD_WEIGHT = 6;

  /**
   * The four VARKA-26 fields' tails, each what its field adds past the prefix. Each is its own
   * field's count rather than one constant at the widest (VARKA-254): a shared constant would
   * over-count {@code month} by three, which a cheap tail like {@code year(d) + k} - the shape
   * the fused ceiling is read on - repeats per output.
   *
   * <p>A field weighs more than {@link #GROUP_BUDGET}, so a calendar output never joins a group
   * under clause 1 of {@code groupOutputs}: it joins one under clause 2, by reusing the prefix, or
   * forms its own. History, because the number has moved with the lowering and will again: the
   * whole field weighed 50 (rounded, when it only had to exceed the budget), then 40, then 38.
   */
  static final int YEAR_TAIL_WEIGHT = 5;
  static final int MONTH_TAIL_WEIGHT = 4;
  static final int DAY_OF_MONTH_TAIL_WEIGHT = 5;
  static final int QUARTER_TAIL_WEIGHT = 7;

  /**
   * {@code DayOfYear}'s tail: {@code emitChronoYear} (6), {@code emitLeapFlag} (4)
   * and the January-based blend, 14 in all. Its prefix elides the month step, which is why the
   * node alone emits 41 past its load and store rather than 43.
   *
   * <p>The leap flag is the part of this tail most sensitive to its helper: a leap test of its
   * own costs 19 ops and the shared leap test 22, where Huffner's perfect hash, the
   * helper used, costs 4.
   */
  static final int DAY_OF_YEAR_TAIL_WEIGHT = 14;
  static final int DAY_OF_YEAR_WEIGHT = CHRONO_PREFIX_WEIGHT + DAY_OF_YEAR_TAIL_WEIGHT;

  /** {@code LastDay}'s tail: the month's start and the next month's, clamped, and
   * the blended length. */
  static final int LAST_DAY_TAIL_WEIGHT = 32;
  static final int LAST_DAY_WEIGHT = CHRONO_PREFIX_WEIGHT + LAST_DAY_TAIL_WEIGHT;

  /**
   * {@code AddMonths}'s tail: the month arithmetic, the day clamp and
   * {@code emitDaysFromCivil}'s recompose. By far the heaviest tail, which is what makes it
   * the node that decides how many outputs {@link #FUSED_CEILING} admits - the four fields
   * together weigh less than one of these. It is counted rather than borrowed from a field,
   * although both only have to exceed the budget, because under B2 the tail is summed against
   * the ceiling. Like every weight it leaves out the month literal's broadcast (VARKA-254).
   */
  static final int ADD_MONTHS_TAIL_WEIGHT = 80;
  static final int ADD_MONTHS_WEIGHT = CHRONO_PREFIX_WEIGHT + ADD_MONTHS_TAIL_WEIGHT;

  /**
   * How many int-vector/mask locals {@code emitChronoPrefix} leaves its results in: six
   * vectors - the biased day, era, day of era (later day of year), century, year of century
   * and the March-based month - and two masks the carries use as scratch. They are the
   * fragment's, in the sense of {@link FragmentKey}: a node that shares the prefix reads these
   * very locals instead of re-deriving them.
   */
  static final int CHRONO_PREFIX_SLOTS = 8;

  /**
   * How many int-vector/mask locals {@code emitAddMonths} needs: the
   * {@link #CHRONO_PREFIX_SLOTS} {@code emitChronoPrefix} already uses, three more to hold
   * the decomposed year/month/day, and the rest for the month arithmetic and the
   * {@code days_from_civil} recompose. What it costs in ops is {@link #ADD_MONTHS_WEIGHT}.
   */
  static final int ADD_MONTHS_TMP_COUNT = 31;

  /**
   * How many int-vector/mask locals {@code emitChronoLastDay} needs: the
   * {@link #CHRONO_PREFIX_SLOTS} {@code emitChronoPrefix} already uses, plus the reported
   * year, the day of month, the current month's start and the next one's (clamped, per
   * {@code emitMonthStart}'s own exact-range precondition), and the blended length.
   *
   * <p>{@code emitLeapFlag} is a perfect hash taking only the year, so February's branch needs
   * no scratch locals of its own.
   */
  static final int LAST_DAY_TMP_COUNT = 14;

  /**
   * How many int-vector/mask locals {@code emitChronoTrunc} needs, whichever level and form:
   * the {@link #CHRONO_PREFIX_SLOTS}, then the reported year, the month, the day, the
   * January-based day of year and the quarter start for the subtract form, and the eleven
   * scratch locals {@code emitDaysFromCivil} takes for the recompose form - fresh named slots
   * rather than a reuse of the prefix's scratch, which is the lesson {@code VARKA-36.md}
   * recorded after doing it the other way first. Sized for the widest case so the slot plan
   * does not depend on the option.
   */
  static final int TRUNC_DATE_TMP_COUNT = 24;

  /**
   * {@code TruncDate}'s tails, under the shipped subtract form: {@code YEAR} is the
   * day-of-year tail plus the two-op subtraction (16; its prefix elides the month step, so the
   * node alone emits 45), {@code MONTH} is the day-of-month tail with its final increment
   * removed and one subtraction added (5), {@code QUARTER} adds the month and quarter steps
   * and the four-way start select (31). The recompose form is heavier and is not the default;
   * a weight is a shape property and does not follow the option.
   */
  static final int TRUNC_YEAR_TAIL_WEIGHT = 16;
  static final int TRUNC_MONTH_TAIL_WEIGHT = 5;
  static final int TRUNC_QUARTER_TAIL_WEIGHT = 31;
  static final int TRUNC_YEAR_WEIGHT = CHRONO_PREFIX_WEIGHT + TRUNC_YEAR_TAIL_WEIGHT;
  static final int TRUNC_MONTH_WEIGHT = CHRONO_PREFIX_WEIGHT + TRUNC_MONTH_TAIL_WEIGHT;
  static final int TRUNC_QUARTER_WEIGHT = CHRONO_PREFIX_WEIGHT + TRUNC_QUARTER_TAIL_WEIGHT;

  /**
   * {@link TruncDateDynamic}'s tail: the row picks its period after the fact, so the
   * tail computes all four results - the {@code QUARTER} tail, which contains the
   * {@code YEAR}'s; the {@code MONTH}'s two ops; the week's {@code emitFloorMod7} and
   * subtract; and the three compare-and-blend pairs of the select - 59 past the prefix. 60 until
   * VARKA-254, which took out the level column's load.
   */
  static final int TRUNC_DYNAMIC_TAIL_WEIGHT = 59;
  static final int TRUNC_DYNAMIC_WEIGHT = CHRONO_PREFIX_WEIGHT + TRUNC_DYNAMIC_TAIL_WEIGHT;

  /**
   * {@link TruncDateDynamic}'s locals: the subtract-form slots of {@link #TRUNC_DATE_TMP_COUNT}
   * it reads ({@code t[0..12]}, the recompose scratch past them unused) plus one of its own for
   * the level vector, {@code t[}{@link #TRUNC_DYNAMIC_LEVEL_SLOT}{@code ]}. The two scratch
   * locals its week result's {@code emitFloorMod7} needs come from {@code dowTmp}, as for
   * {@code NextDay}, and the four results ride the operand stack.
   */
  static final int TRUNC_DYNAMIC_LEVEL_SLOT = 13;
  static final int TRUNC_DYNAMIC_TMP_COUNT = TRUNC_DYNAMIC_LEVEL_SLOT + 1;

  /**
   * What {@link VarkaChronoNodes.MakeDate} weighs against {@link #GROUP_BUDGET}, counted
   * the way {@link #DAY_OF_YEAR_WEIGHT} is: the validity arithmetic (the clamp, the month length
   * with its leap flag, four compares) and {@code emitDaysFromCivil}'s recompose, 53 lane calls in
   * the dense body under {@code failOnError}. Read off the emitted bytes by the register in
   * {@code VarkaEmitterBudgetSuite}, not estimated (VARKA-254).
   */
  static final int MAKE_DATE_WEIGHT = 53;

  /**
   * {@code MakeDate}'s locals: the three inputs, the clamped month, the month length, the two
   * masks (validity, and the year in range), and {@code emitDaysFromCivil}'s eleven scratch
   * slots - fresh named slots rather than a reuse, {@code VARKA-36.md}'s lesson.
   */
  static final int MAKE_DATE_TMP_COUNT = 18;

  /**
   * What {@link VarkaDateNodes.ThursdayOf} weighs against {@link #GROUP_BUDGET}, counted the way
   * {@link #NEXT_DAY_WEIGHT} is and read off the emitted bytes: the shift's dense loop carries 17
   * {@code IntVector} calls past its load and store ({@code weekday}'s 15 plus its add and
   * subtract). It is a plain node, not a calendar one: {@code WeekOfYear} decomposes the shifted
   * day, so the shift is the child its prefix is keyed on.
   */
  static final int THURSDAY_OF_WEIGHT = 17;

  /**
   * {@code WeekOfYear}'s tail: the day-of-year tail and {@code (doy - 1) / 7 + 1} by
   * {@link VarkaChrono#WEEK_M}, 18 past a prefix that elides the month step - so
   * {@code weekofyear(d)} as a whole emits 64: the load and store, the shift's 17, the prefix's 27
   * and this, the shift's load and store counted once (VARKA-254).
   */
  static final int WEEK_OF_YEAR_TAIL_WEIGHT = 18;
  static final int WEEK_OF_YEAR_WEIGHT = CHRONO_PREFIX_WEIGHT + WEEK_OF_YEAR_TAIL_WEIGHT;

  /**
   * What {@link VarkaDateNodes.DayOfWeekIso} weighs against {@link #GROUP_BUDGET},
   * counted the way {@link #NEXT_DAY_WEIGHT} is: {@link #WEEK_DAY_WEIGHT} plus one add.
   */
  static final int DAY_OF_WEEK_ISO_WEIGHT = 16;

  /**
   * What {@link VarkaDateNodes.WeekDay} weighs: {@code emitFloorMod7}'s twelve vector ops under the
   * shipped {@link VarkaEmitOptions.FloorMod7#MAGIC} lowering and the shift around it, counted
   * (VARKA-254): a flat weight of 1, a sixteenth of what it emits, would let a group of weekday
   * outputs pass the group budget unseen.
   */
  static final int WEEK_DAY_WEIGHT = 15;

  /** What {@link VarkaDateNodes.DayOfWeek} weighs: {@link #WEEK_DAY_WEIGHT}'s floor modulus with a
   * Sunday-based shift, one op more, counted as {@code WeekDay}'s is. */
  static final int DAY_OF_WEEK_WEIGHT = 16;

  /**
   * What a guard weighs: {@link VarkaDateNodes.GuardedDay}'s and
   * {@link VarkaConversionNodes.GuardedRange}'s two range compares, whose masks fold into the
   * status.
   * Their mask calls are not lane calls, so the two are what a weight counts.
   */
  static final int GUARD_WEIGHT = 2;

  /**
   * What a floating compare or pick weighs: Spark's order from the lane's IEEE compares and NaN
   * tests - two NaN tests, a compare and the masks' joins - and a pick's blend, about five lane
   * calls (VarkaVectorWalk.emitFloatingCompare).
   */
  static final int FLOATING_ORDER_WEIGHT = 5;

  /**
   * What {@link VarkaDateNodes.NextDay} weighs against {@link #GROUP_BUDGET}, counted the same
   * way as a calendar node: its own {@code w = k - d} subtract and the final
   * {@code d + r + 1} (two ops) plus {@code emitFloorMod7}'s twelve vector ops under the
   * shipped {@link VarkaEmitOptions.FloorMod7#MAGIC} lowering - fifteen real vector ops.
   * Re-count it if the lowering changes shape.
   */
  static final int NEXT_DAY_WEIGHT = 15;

  /**
   * {@link VarkaDivisionNodes.ConstDivide}'s weight at the long lane: the fourteen lane operations
   * {@code emitMagicDivide} spends, the largest of the lane's three lowerings - the conversion
   * form spends three and {@code emitHalfFirstDivide} thirteen. See the note in
   * {@code ConstDivide.props()}.
   */
  static final int LONG_CONST_DIVIDE_WEIGHT = 14;

  /**
   * {@link VarkaDivisionNodes.ConstDivide}'s weight at the int lane: the eleven lane operations
   * {@code emitMulHiDivide} spends for a positive divisor, the larger of the lane's two
   * lowerings - the conversion through double lanes spends seven. Each int half widens,
   * multiplies, shifts and narrows, eight operations on {@code LongVector} and {@code Vector},
   * and an {@code or}, a shift and an {@code add} finish the quotient. A negative divisor adds a
   * multiply by -1, which {@code ConstDivide.props()} counts on top.
   */
  static final int INT_CONST_DIVIDE_WEIGHT = 11;

  /**
   * The lane calls a 128-bit decimal column's shared load spends a body past the leaf's own
   * load, on the first visit of either of its {@link VarkaLeafNodes.DecimalWord}s. The visit emits
   * ten ({@code VarkaVectorWalk.emitDecimalWord}): the two slot loads, the two rearranges that
   * take the low and the high words, and the six compares of the digit check. The first load is
   * the one a group pays once per column, as for every leaf, so the weight is the other nine; the
   * five mask calls that join the compares are not lane calls. A later visit of either word reads
   * a local and spends none.
   */
  static final int DECIMAL_PAIR_LOAD_WEIGHT = 9;

  /**
   * The lane calls of one {@link VarkaDivisionNodes.PairRemainder}'s computation
   * ({@link VarkaPairRemainderLowering}), which its two words share: 321 for the
   * two operands' signs, zero test, magnitudes, limbs and shrunk reciprocal, three rounds of an
   * estimate, seven limb products and a subtraction, two conditional subtractions and the sign
   * put back; {@code pmod}'s correction adds 7. Mask calls are not lane calls.
   */
  static int pairRemainderWeight(VarkaVectorIR.DivKind kind) {
    return 321 + (kind == VarkaVectorIR.DivKind.PMOD ? 7 : 0);
  }

  /**
   * The long lane count a baked scalar {@code L2F} is weighed at: 512 bits of long lanes, the
   * most a kernel bakes, so that its {@code scalarCalls} bound the form at every width.
   */
  static final int SCALAR_WEIGHT_LANES = 8;

  /**
   * What one node costs against {@link #GROUP_BUDGET} and {@link #FUSED_CEILING}. Every node has
   * weighed 1, because every node was one or two lane ops; the calendar nodes are not - each
   * expands to thirty-odd or more, since a civil-from-days decomposition is mostly division and
   * there is no vector divide. Counting them as 1 would have let four calendar outputs share a
   * method of ~180 ops when the ~10 s compile cliff was still believed in; weighing them by what
   * they emit gave each its own sibling method instead. The cliff was then measured away (272 ms at
   * 200 ops, {@code VARKA-32.md} 7.5) and step B2 lets siblings over one date share a method
   * again - deliberately, and only where the prefix is reused, which is why every calendar weight
   * is written as {@link #CHRONO_PREFIX_WEIGHT} plus a tail: {@code GroupOps} counts the prefix
   * once.
   *
   * <p>Each record states its weight in its {@link VarkaVectorIR#props()}, beside the comment that
   * derives it, and {@code props()} has no default, so a node added to the IR has no weight until
   * it is given one, rather than a default that would weigh a node emitting about sixteen ops as
   * one (VARKA-254). The one weight decided here is a long-to-float conversion's under the
   * options' form, in the overload below. {@code VarkaEmitterBudgetSuite}'s register holds each
   * weight to its node's count.
   *
   * <p>This is deliberately only about <i>grouping</i>: whether outputs share a loop method is
   * {@code groupOutputs}' question, and how many a kernel may fuse is the byte budget's, with
   * {@link #MAX_FUSED_NODES} counting nodes only where that budget is off.
   */
  static int weightOf(VarkaVectorIR node) {
    VarkaEmitOptions options = VarkaEmitOptions.DEFAULTS;
    return weightOf(node, options, options.narrowConversionForm());
  }

  /**
   * {@link #weightOf(VarkaVectorIR)} under {@code options}, where {@code narrow} is the form a
   * long to float conversion takes in this kernel: {@code VarkaConversionLowering.narrowForm}
   * of the kernel's plan, the decision the emission makes from the same inputs. Below emit level
   * 3 such a conversion weighs that form's calls, as the emitter writes it, so the rounding to
   * odd keeps its 24 calls and the windowed form, which holds both its arms, its 31 (VARKA-600).
   * The scalar form, which a kernel with no baked long lane count does not take, is weighed at
   * {@link #SCALAR_WEIGHT_LANES}. A floating lane converted to the long one weighs the
   * assembly, or the truncated magic under {@code wideConversionForm=MAGIC}, or under {@code
   * SCALAR} the scalar form's calls at {@link #SCALAR_WEIGHT_LANES} (the caller passes {@code
   * VarkaConversionLowering.weighedOptions}, which turns it into the assembly's weight where the
   * kernel bakes no long lane count; a floor or a ceiling to the long under it weighs its
   * conversion's one call as those calls); {@code ConvertLane.props()} holds the assembly's weight,
   * the default's. A math port's {@code k}
   * weighs its two conversions where it takes the int form ({@code
   * VarkaConversionLowering.takesIntForm}), as the emitter writes it.
   */
  static int weightOf(VarkaVectorIR node, VarkaEmitOptions options, NarrowConversionForm narrow) {
    if (node instanceof ConvertLane n && n.child().laneType() == VarkaVectorIR.LaneType.LONG
        && n.target() == VarkaVectorIR.LaneType.FLOAT && options.convertsFallBack()) {
      return switch (narrow) {
        case ROUND_TO_ODD -> VarkaConversionLowering.ODD_CALLS;
        case WINDOWED -> VarkaConversionLowering.WINDOWED_CALLS;
        case SCALAR -> VarkaConversionLowering.scalarCalls(SCALAR_WEIGHT_LANES);
      };
    }
    // A floating lane converted to the long one weighs the assembly, or under wideConversionForm
    // =MAGIC the truncated magic (a math port's reduction k keeps the assembly); an F2L one adds
    // its F2D.
    if (node instanceof ConvertLane n && VarkaConversionLowering.takesIntForm(options, n)) {
      return VarkaConversionLowering.INT_FORM_CALLS;
    }
    // Under wideConversionForm=SCALAR a D2L or F2L is a read, a cast and an insert a lane,
    // weighed at SCALAR_WEIGHT_LANES as the L2F one is; an F2L adds its F2D.
    if (node instanceof ConvertLane n && VarkaConversionLowering.takesScalarForm(options, n)) {
      return VarkaConversionLowering.scalarCalls(SCALAR_WEIGHT_LANES)
          + (n.child().laneType() == VarkaVectorIR.LaneType.FLOAT ? 1 : 0);
    }
    if (node instanceof ConvertLane n && VarkaConversionLowering.toLong(n)) {
      return (VarkaConversionLowering.takesMagic(options, n)
          ? VarkaConversionLowering.TRUNCATED_MAGIC_CALLS
          : VarkaConversionLowering.ASSEMBLY_CALLS)
          + (n.child().laneType() == VarkaVectorIR.LaneType.FLOAT ? 1 : 0);
    }
    // A floor or a ceiling to the long weighs the MAGIC arm's calls where it takes it: the
    // NaN blend, the window's two compares, the two IEEE operations, the bits' subtract, the
    // correction's compare and blend and two reinterpretations (which emit nothing). The
    // default arm is the node's own weight: the rint construction, the correction and the
    // conversion to the long (VARKA-344 2.3).
    if (node instanceof VarkaRoundingNodes.RoundToIntegral n
        && VarkaRoundingLowering.takesMagic(options, n)) {
      return 10;
    }
    // Under wideConversionForm resolving to SCALAR the default arm's one conversion call is the
    // scalar lanes' calls, weighed at SCALAR_WEIGHT_LANES as a D2L's are (VARKA-796).
    if (node instanceof VarkaRoundingNodes.RoundToIntegral n
        && VarkaRoundingLowering.takesScalarLanes(options, n)) {
      return node.props().weight() - 1 + VarkaConversionLowering.scalarCalls(SCALAR_WEIGHT_LANES);
    }
    // A zone node weighs the steps its options give it (VARKA-682).
    if (node instanceof VarkaVectorIR.Zoned n) {
      return VarkaZoneLowering.laneCalls(n, options);
    }
    return node.props().weight();
  }

  // ---------------------------------------------------------------------------------------------
  // What the scalar strip's stages cost a method (VARKA-784c).
  // ---------------------------------------------------------------------------------------------

  /**
   * Whether the scalar strip runs {@code node} as a call of its own: the test
   * {@code Analysis.stripPlan} makes per node, without the kernel-wide conditions.
   */
  static boolean isStripCall(VarkaVectorIR node) {
    return node instanceof MathBinary || (node instanceof MathUnary m && m.fn().laneCall());
  }

  /**
   * The strip level of {@code node}: the highest level of a strip call in its subtree, itself
   * included, as {@code Analysis.stripPlan} numbers them (a call is one above the highest call
   * below it). {@code memo} keeps the answers across nodes.
   */
  static int stripLevel(VarkaVectorIR node, Map<VarkaVectorIR, Integer> memo) {
    Integer known = memo.get(node);
    if (known != null) {
      return known;
    }
    int below = 0;
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      below = Math.max(below, stripLevel(child, memo));
    }
    int level = isStripCall(node) ? below + 1 : below;
    memo.put(node, level);
    return level;
  }

  /**
   * The walks the strip makes of the tree under {@code root}: into {@code reached}, for each
   * node, the set of walks that emit it, where walk 0 is the final loop's (which stops at a call,
   * a load of its plane) and walk {@code L} is the stage of level {@code L}, whose argument loop
   * walks the operands of every call of that level, again stopping at a call below. A node
   * under two walks is emitted twice (VARKA-784.md 3.1: "a node shared by two stages is walked
   * again in each"), and one walk emits it once however often the tree reaches it.
   * {@code memo} is {@link #stripLevel}'s.
   */
  static void stripWalks(VarkaVectorIR root, Map<VarkaVectorIR, Integer> memo,
      Map<VarkaVectorIR, Set<Integer>> reached) {
    stripReach(root, 0, memo, reached);
  }

  private static void stripReach(VarkaVectorIR node, int walk, Map<VarkaVectorIR, Integer> memo,
      Map<VarkaVectorIR, Set<Integer>> reached) {
    if (!reached.computeIfAbsent(node, k -> new HashSet<>()).add(walk)) {
      return;
    }
    // A call met in a walk is a load of its result; its own operands belong to its stage.
    int next = isStripCall(node) ? stripLevel(node, memo) : walk;
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      stripReach(child, next, memo, reached);
    }
  }

  /** Whether {@code node} runs a civil-from-days decomposition, and so weighs
   * {@link #CHRONO_PREFIX_WEIGHT} plus a tail: one of the extractions in the IR's sealed
   * {@link Chrono} family, whose membership makes weighing a new extraction total without touching
   * this method - or {@link AddMonths}, which decomposes and recomposes but is not itself an
   * extraction, so it stays outside {@link Chrono} and is checked for by hand here instead. */
  static boolean isChrono(VarkaVectorIR node) {
    return node instanceof Chrono || node instanceof AddMonths;
  }
}
