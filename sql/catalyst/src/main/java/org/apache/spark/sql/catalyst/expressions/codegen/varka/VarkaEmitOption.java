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
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.ObjIntConsumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WideMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WidenDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ClockField;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.Builder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.CheckedIntMultiply;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.DecimalLoad;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.DecimalSignWord;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.TableLookupForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.DecimalStore;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.DecimalWideMulLow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.Division;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.FloorMod7;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.LongDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.NanosForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.NarrowConversionForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.NarrowGroupStore;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.TruncDateForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.WideConversionForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneIndex;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.TableLookup;

/**
 * One option of {@link VarkaEmitOptions} as the options table holds it: its name, why it exists,
 * its default, how to read it off a value and set it on a builder, how it reaches
 * {@link VarkaEmitOptions#canonical()}, and - for an int - the values the IR fuzzer draws and the
 * bytes suite's inventory audits.
 *
 * <p>{@link #TABLE} lists every option once, in the record's declaration order, and everything
 * that treats the options as a set reads it rather than its own list: {@code canonical()} renders
 * from it, and the bytes suite's inventory, the IR fuzzer's draws and {@code VarkaEmitDump}'s
 * parser walk it. {@code sql/varka/ADDING_AN_OPTION.md} lists the places an option is written in.
 */
// Builder is VarkaEmitOptions.Builder everywhere here, the one builder an option sets;
// qualifying each of its uses would only lengthen the options table's lines.
@SuppressWarnings("BadImport")
public sealed interface VarkaEmitOption
    permits VarkaEmitOption.Flag, VarkaEmitOption.Count, VarkaEmitOption.Choice {

  /** Why an option exists: what keeps it in the record rather than deleted. */
  enum Reason {
    /**
     * An alternative form kept as the reference the shipped one is checked against: the A/B that
     * priced the choice stays re-runnable, and the differential suites compare the two.
     */
    REFERENCE,
    /**
     * An alternative kept because which form wins depends on the machine - its vector width or
     * its AVX level - so no single form can be shipped for every host.
     */
    MACHINE,
    /**
     * A value tests and benchmarks vary rather than production: a size limit, where a small value
     * shows a mechanism on a shape of a few outputs and a large one prices a retuning, or the lane
     * count a suite emits for when one JVM must cover every width.
     */
    KNOB,
    /**
     * A correctness check kept switchable so its cost can be priced. Off computes wrong answers,
     * so only the A/B and the differential run it so.
     */
    PRICED_CHECK,
    /**
     * A fault injector: it feeds the emitter a wrong input so a test can show that the emitter's
     * own self-checks fire, or plants a plausible wrong lowering so a test can show that the
     * checks against Spark catch it. The fuzzer never draws one.
     */
    FAULT_INJECTOR,
    /**
     * A diagnostic: it changes what the emitted code reports about a batch - which refusal
     * reason fired - and never an answer or whether a batch is declined. Off by default, because
     * the report costs the loop something production need not pay.
     */
    DIAGNOSTIC,
    /**
     * A form some JVMs miscompile: the one it replaced, kept for the A/B that priced the
     * replacement and for the checks that need it set. The fuzzer and the option matrix never
     * draw one, since they run on hosts where it computes wrong answers.
     */
    MISCOMPILED,
    /**
     * A sanctioned departure from the row engine's answers that a session opts into: on, a value
     * may differ from Spark's within a contracted bound. Off, the default, every answer is
     * Spark's. The fuzzer and the option matrix do not draw one, since their oracles compare
     * every answer bit for bit.
     */
    CONTRACT;

    /**
     * Whether the fuzzer, its steering and the option matrix may vary an option of this reason;
     * {@link VarkaEmitOption#drawnInGeneral} asks this and whether the option is shape-specific.
     */
    public boolean drawn() {
      return this != FAULT_INJECTOR && this != MISCOMPILED && this != CONTRACT;
    }
  }

  /** How an option reaches {@code canonical()}. */
  sealed interface Rendering permits Positional, FlagTag, CountTag, ChoiceTag {}

  /** Rendered by position, always: the first 26 options, which predate the tags. */
  record Positional() implements Rendering {}

  /** A flag shown as {@code |token} when its value is {@code when}, and not at all otherwise. */
  record FlagTag(String token, boolean when) implements Rendering {}

  /** A count shown as {@code |prefix<value>} when off its default, and not at all otherwise. */
  record CountTag(String prefix) implements Rendering {}

  /** A choice shown as {@code |prefix<constant>} when off its default, and not at all otherwise. */
  record ChoiceTag(String prefix) implements Rendering {}

  /** One arm of the bytes suite's inventory: its label and the change it makes to a value. */
  record Arm(String name, UnaryOperator<VarkaEmitOptions> apply) {}

  /**
   * The options under which an option has anything to do, for an option the defaults never reach
   * (VARKA-247). {@code validityOrFirst} orders the per-group validity OR, which the defaults do
   * not emit for any value root: a dense body fills validity once, and a masked one writes it by
   * the bitmap pass or computes the word inside the root. The bytes suite applies its arms over
   * the reference arms that do emit that OR - its audit and its pinned digests - and the test
   * matrix runs its non-default arm there; {@link #arms()} itself stays one option flipped from
   * the defaults.
   */
  record Subject(UnaryOperator<VarkaEmitOptions> apply) {
    /** The defaults: an option whose two values differ there. */
    static final Subject DEFAULTS = new Subject(UnaryOperator.identity());

    public Subject {
      Objects.requireNonNull(apply, "apply");
    }

    /**
     * The options this subject changes, as {@code name=value} in table order and comma-separated,
     * which {@code VarkaMatrix.parse} reads back; empty for {@link #DEFAULTS}. Derived from what
     * {@code apply} does, so it cannot describe a different base from the one it names.
     */
    public String label() {
      VarkaEmitOptions base = apply.apply(VarkaEmitOptions.DEFAULTS);
      return TABLE.stream()
          .filter(o -> !o.text(base).equals(o.text(VarkaEmitOptions.DEFAULTS)))
          .map(o -> o.name() + "=" + o.text(base))
          .collect(Collectors.joining(","));
    }
  }

  Rendering POSITIONAL = new Positional();

  String name();

  Reason reason();

  Rendering rendering();

  /**
   * The node kind a shape holds wherever {@code option} can change its kernel, for an option no
   * emission in general reads, or empty for an option of the emission in general. Such an option
   * changes no kernel without that node, so varying it over shapes that lack one tests nothing
   * and, in the fuzzer, shifts every later draw of a committed seed: {@link #drawnInGeneral}
   * leaves it out of the general draws and the option matrix, and the fuzzer's decimal sequences
   * and the steering draw it for a shape that holds the node ({@code VarkaIrFuzzSuite}'s decimal
   * draws, {@code VarkaSteering}). {@code decimalStore} is read by its node, a
   * {@code WidenDecimal}, itself, and by the lane pair's {@code InterleaveDecimal}, which this one
   * class leaves out; {@code decimalAbsLanewise} by a wrapping long-lane {@code abs},
   * which the compiler and the fuzzer build only over a decimal's value, so its node is the
   * {@code DecimalColumn} beneath. A hand-built long-lane {@code abs} over another long is legal
   * IR that reads the flag without one, and no draw or compiled shape builds it. A {@link Choice}
   * and a {@link Flag} carry one, as their {@code readOnlyBy} component.
   */
  static Optional<Class<? extends VarkaVectorIR>> readOnlyBy(VarkaEmitOption option) {
    return switch (option) {
      case Flag flag -> flag.readOnlyBy();
      case Count _ -> Optional.empty();
      case Choice<?> choice -> choice.readOnlyBy();
    };
  }

  /**
   * The options under which {@code option}'s values differ ({@link Subject}): a flag's or a
   * choice's own, and the defaults for a count.
   */
  static Subject subject(VarkaEmitOption option) {
    return switch (option) {
      case Flag flag -> flag.subject();
      case Count _ -> Subject.DEFAULTS;
      case Choice<?> choice -> choice.subject();
    };
  }

  /**
   * Whether the fuzzer's general draws and the option matrix vary {@code option}, and the
   * steering for any case: its reason is drawn ({@link Reason#drawn()}) and it is not read by one
   * node kind alone ({@link #readOnlyBy}). A static method rather than a default one, so that
   * initializing a record never initializes the interface first (Error Prone's
   * {@code ClassInitializationDeadlock}).
   */
  static boolean drawnInGeneral(VarkaEmitOption option) {
    return option.reason().drawn() && readOnlyBy(option).isEmpty();
  }

  /** Sets this option's default on a builder. */
  void applyDefault(Builder builder);

  /** This option's value in {@code options}, as {@code canonical()} prints it. */
  String text(VarkaEmitOptions options);

  /** This option's tag in {@code options}: {@code ""} unless its rendering is a tag that shows. */
  String tag(VarkaEmitOptions options);

  /** The inventory's arms for this option, each labelled {@code name=value}. */
  List<Arm> arms();

  /**
   * A boolean option. {@code readOnlyBy} names the node kind a shape holds wherever it can change
   * the kernel, if the emission in general does not read it ({@link VarkaEmitOption#readOnlyBy}).
   */
  record Flag(String name, Reason reason, boolean defaultValue, Predicate<VarkaEmitOptions> get,
      BiConsumer<Builder, Boolean> set, Rendering rendering, Subject subject,
      Optional<Class<? extends VarkaVectorIR>> readOnlyBy) implements VarkaEmitOption {

    public Flag {
      if (rendering instanceof CountTag || rendering instanceof ChoiceTag) {
        throw VarkaErrors.illegalArgument(name + ": a flag renders by position or as a flag tag");
      }
      Objects.requireNonNull(subject, "subject");
      Objects.requireNonNull(readOnlyBy, "readOnlyBy");
    }

    /** A flag of the emission in general whose two values differ at {@code subject}. */
    public Flag(String name, Reason reason, boolean defaultValue, Predicate<VarkaEmitOptions> get,
        BiConsumer<Builder, Boolean> set, Rendering rendering, Subject subject) {
      this(name, reason, defaultValue, get, set, rendering, subject, Optional.empty());
    }

    /** A flag of the emission in general whose two values differ at the defaults. */
    public Flag(String name, Reason reason, boolean defaultValue, Predicate<VarkaEmitOptions> get,
        BiConsumer<Builder, Boolean> set, Rendering rendering) {
      this(name, reason, defaultValue, get, set, rendering, Subject.DEFAULTS);
    }

    public boolean value(VarkaEmitOptions options) {
      return get.test(options);
    }

    public VarkaEmitOptions with(VarkaEmitOptions options, boolean value) {
      var builder = options.toBuilder();
      set.accept(builder, value);
      return builder.build();
    }

    @Override
    public void applyDefault(Builder builder) {
      set.accept(builder, defaultValue);
    }

    @Override
    public String text(VarkaEmitOptions options) {
      return String.valueOf(value(options));
    }

    @Override
    public String tag(VarkaEmitOptions options) {
      return rendering instanceof FlagTag(String token, boolean when) && value(options) == when
          ? "|" + token : "";
    }

    @Override
    public List<Arm> arms() {
      return List.of(new Arm(name + "=true", o -> with(o, true)),
          new Arm(name + "=false", o -> with(o, false)));
    }
  }

  /**
   * An int option. {@code fuzzDraws} are the values the IR fuzzer draws from, and
   * {@code auditValues} the inventory's arms; either may be empty.
   */
  record Count(String name, Reason reason, int defaultValue, ToIntFunction<VarkaEmitOptions> get,
      ObjIntConsumer<Builder> set, Rendering rendering, List<Integer> fuzzDraws,
      List<Integer> auditValues) implements VarkaEmitOption {

    public Count {
      if (rendering instanceof FlagTag || rendering instanceof ChoiceTag) {
        throw VarkaErrors.illegalArgument(
            name + ": a count renders by position or as a count tag");
      }
      fuzzDraws = List.copyOf(fuzzDraws);
      auditValues = List.copyOf(auditValues);
    }

    public int value(VarkaEmitOptions options) {
      return get.applyAsInt(options);
    }

    public VarkaEmitOptions with(VarkaEmitOptions options, int value) {
      var builder = options.toBuilder();
      set.accept(builder, value);
      return builder.build();
    }

    @Override
    public void applyDefault(Builder builder) {
      set.accept(builder, defaultValue);
    }

    @Override
    public String text(VarkaEmitOptions options) {
      return String.valueOf(value(options));
    }

    @Override
    public String tag(VarkaEmitOptions options) {
      return rendering instanceof CountTag(String prefix) && value(options) != defaultValue
          ? "|" + prefix + value(options) : "";
    }

    @Override
    public List<Arm> arms() {
      var arms = new ArrayList<Arm>();
      for (int v : auditValues) {
        arms.add(new Arm(name + "=" + v, o -> with(o, v)));
      }
      return arms;
    }
  }

  /**
   * An enum option: one of {@code type}'s constants. The three that predate the tags render by
   * position; a later one renders as a {@link ChoiceTag}, so that adding it leaves every other
   * variant's rendering as it was. {@code readOnlyBy} names the node kind whose emission alone
   * reads it, if one does ({@link VarkaEmitOption#readOnlyBy}), and {@code subject} the options
   * under which its constants differ.
   */
  record Choice<E extends Enum<E>>(String name, Reason reason, Class<E> type, E defaultValue,
      Function<VarkaEmitOptions, E> get, BiConsumer<Builder, E> set, Rendering rendering,
      Optional<Class<? extends VarkaVectorIR>> readOnlyBy, Subject subject)
      implements VarkaEmitOption {

    public Choice {
      if (rendering instanceof FlagTag || rendering instanceof CountTag) {
        throw VarkaErrors.illegalArgument(
            name + ": a choice renders by position or as a choice tag");
      }
      Objects.requireNonNull(readOnlyBy, "readOnlyBy");
      Objects.requireNonNull(subject, "subject");
    }

    /** A choice whose constants differ at the defaults. */
    public Choice(String name, Reason reason, Class<E> type, E defaultValue,
        Function<VarkaEmitOptions, E> get, BiConsumer<Builder, E> set, Rendering rendering,
        Optional<Class<? extends VarkaVectorIR>> readOnlyBy) {
      this(name, reason, type, defaultValue, get, set, rendering, readOnlyBy, Subject.DEFAULTS);
    }

    /** A choice rendered by position, as the three that predate the tags are. */
    public Choice(String name, Reason reason, Class<E> type, E defaultValue,
        Function<VarkaEmitOptions, E> get, BiConsumer<Builder, E> set) {
      this(name, reason, type, defaultValue, get, set, POSITIONAL, Optional.empty());
    }

    public E value(VarkaEmitOptions options) {
      return get.apply(options);
    }

    public VarkaEmitOptions with(VarkaEmitOptions options, E value) {
      var builder = options.toBuilder();
      set.accept(builder, value);
      return builder.build();
    }

    public List<E> constants() {
      return List.of(type.getEnumConstants());
    }

    /** {@code options} with the {@code index}-th constant: how a random draw picks one. */
    public VarkaEmitOptions withIndex(VarkaEmitOptions options, int index) {
      return with(options, constants().get(index));
    }

    /**
     * {@code options} with the constant named {@code constant}; an unknown name throws
     * {@link IllegalArgumentException}, naming the constants there are.
     */
    public VarkaEmitOptions withNamed(VarkaEmitOptions options, String constant) {
      for (E e : constants()) {
        if (e.name().equals(constant)) {
          return with(options, e);
        }
      }
      throw VarkaErrors.illegalArgument(
          name + " has no constant " + constant + "; it has " + constants());
    }

    @Override
    public void applyDefault(Builder builder) {
      set.accept(builder, defaultValue);
    }

    @Override
    public String text(VarkaEmitOptions options) {
      return value(options).toString();
    }

    @Override
    public String tag(VarkaEmitOptions options) {
      return rendering instanceof ChoiceTag(String prefix) && value(options) != defaultValue
          ? "|" + prefix + value(options) : "";
    }

    @Override
    public List<Arm> arms() {
      var arms = new ArrayList<Arm>();
      for (E constant : constants()) {
        arms.add(new Arm(name + "=" + constant, o -> with(o, constant)));
      }
      return arms;
    }
  }

  /** The values the fuzzer draws a budget from: small enough to bring its mechanism into view. */
  List<Integer> SMALL_BUDGETS = List.of(8, 24, 32);

  /**
   * Every option, once, in the record's declaration order - which is also the order
   * {@code canonical()} renders them in, the positional ones first. See each option's
   * {@code @param} on {@link VarkaEmitOptions} for what it does and the measurement behind its
   * default.
   *
   * <p>Production never initialises this list: {@link VarkaEmitOptions#DEFAULTS} is written out
   * and {@code canonical()} returns before reading it for the defaults, so the cost of linking
   * its method references falls on tests alone.
   */
  List<VarkaEmitOption> TABLE = List.of(
      new Count("groupBudget", Reason.KNOB, VarkaEmitBudget.GROUP_BUDGET,
          VarkaEmitOptions::groupBudget, Builder::groupBudget, POSITIONAL,
          SMALL_BUDGETS, List.of(64, 800)),
      new Count("fusedCeiling", Reason.KNOB, VarkaEmitBudget.FUSED_CEILING,
          VarkaEmitOptions::fusedCeiling, Builder::fusedCeiling, POSITIONAL,
          SMALL_BUDGETS, List.of(200, 800)),
      new Flag("cse", Reason.REFERENCE, true,
          VarkaEmitOptions::cse, Builder::cse, POSITIONAL),
      new Flag("shareChronoPrefix", Reason.REFERENCE, true,
          VarkaEmitOptions::shareChronoPrefix, Builder::shareChronoPrefix, POSITIONAL),
      new Flag("denseValidityOnce", Reason.REFERENCE, true,
          VarkaEmitOptions::denseValidityOnce, Builder::denseValidityOnce, POSITIONAL),
      new Flag("elideChronoMonth", Reason.REFERENCE, true,
          VarkaEmitOptions::elideChronoMonth, Builder::elideChronoMonth, POSITIONAL),
      new Flag("neriSchneiderMonth", Reason.REFERENCE, true,
          VarkaEmitOptions::neriSchneiderMonth, Builder::neriSchneiderMonth, POSITIONAL),
      new Flag("julianMap", Reason.REFERENCE, true,
          VarkaEmitOptions::julianMap, Builder::julianMap, POSITIONAL),
      new Flag("guardDayProducers", Reason.PRICED_CHECK, true,
          VarkaEmitOptions::guardDayProducers, Builder::guardDayProducers, POSITIONAL),
      new Flag("validityByWidth", Reason.REFERENCE, true,
          VarkaEmitOptions::validityByWidth, Builder::validityByWidth, POSITIONAL),
      new Flag("validityOrFirst", Reason.REFERENCE, true,
          VarkaEmitOptions::validityOrFirst, Builder::validityOrFirst, POSITIONAL,
          new Subject(
              o -> o.toBuilder().validityByBitmap(false).denseValidityOnce(false).build())),
      new Flag("validityByBitmap", Reason.REFERENCE, true,
          VarkaEmitOptions::validityByBitmap, Builder::validityByBitmap, POSITIONAL),
      new Flag("checkIntOverflow", Reason.PRICED_CHECK, true,
          VarkaEmitOptions::checkIntOverflow, Builder::checkIntOverflow, POSITIONAL),
      new Count("lanesOverride", Reason.KNOB, 0,
          VarkaEmitOptions::lanesOverride, Builder::lanesOverride, POSITIONAL,
          List.of(2, 4, 8, 16, 32), List.of()),
      new Choice<>("truncDate", Reason.REFERENCE, TruncDateForm.class, TruncDateForm.SUBTRACT,
          VarkaEmitOptions::truncDate, Builder::truncDate),
      // LOW_PRODUCT is more than a reference: a session on x86 at 128 bits takes it where its
      // options leave the default (VarkaEmitOptions.hostFloorMod7, VARKA-826).
      new Choice<>("floorMod7", Reason.REFERENCE, FloorMod7.class, FloorMod7.MAGIC,
          VarkaEmitOptions::floorMod7, Builder::floorMod7),
      new Choice<>("division", Reason.MACHINE, Division.class, Division.MAGIC,
          VarkaEmitOptions::division, Builder::division),
      new Count("useAVX", Reason.MACHINE, VarkaEmitOptions.USE_AVX_UNKNOWN,
          VarkaEmitOptions::useAVX, Builder::useAVX, POSITIONAL,
          List.of(VarkaEmitOptions.USE_AVX_UNKNOWN, 0, 2, 3),
          List.of(VarkaEmitOptions.USE_AVX_UNKNOWN, 0, 1, 2, 3)),
      new Flag("misdescribeAdd", Reason.FAULT_INJECTOR, false,
          VarkaEmitOptions::misdescribeAdd, Builder::misdescribeAdd, POSITIONAL),
      new Flag("misdescribeWordLiveness", Reason.FAULT_INJECTOR, false,
          VarkaEmitOptions::misdescribeWordLiveness, Builder::misdescribeWordLiveness,
          POSITIONAL),
      new Flag("guardUnderArm", Reason.REFERENCE, true,
          VarkaEmitOptions::guardUnderArm, Builder::guardUnderArm, POSITIONAL),
      new Flag("shareWholeNodes", Reason.REFERENCE, true,
          VarkaEmitOptions::shareWholeNodes, Builder::shareWholeNodes, POSITIONAL),
      new Flag("validityByWord", Reason.REFERENCE, false,
          VarkaEmitOptions::validityByWord, Builder::validityByWord, POSITIONAL),
      new Flag("mulHiDivide", Reason.REFERENCE, true,
          VarkaEmitOptions::mulHiDivide, Builder::mulHiDivide, POSITIONAL),
      new Flag("narrowHalfSpecies", Reason.REFERENCE, false,
          VarkaEmitOptions::narrowHalfSpecies, Builder::narrowHalfSpecies, POSITIONAL),
      // A machine choice rather than a reference form: the arm that wins depends on the host's
      // vector width (VARKA-329.md 9.2). The native arm is the default, faster on every measured
      // all-narrow shape (9.6); the widened one is the losing arm, kept and fuzzed in the
      // matrix. Its tag keeps the default's rendering empty.
      new Flag("narrowLanes", Reason.MACHINE, true, VarkaEmitOptions::narrowLanes,
          Builder::narrowLanes, new FlagTag("widenedNarrow", false)),
      new Count("methodByteBudget", Reason.KNOB, VarkaEmitBudget.HUGE_METHOD_LIMIT,
          VarkaEmitOptions::methodByteBudget, Builder::methodByteBudget, POSITIONAL,
          List.of(0, 8000, 1000, 2000, 4000), List.of(0, 8000)),
      new Flag("rangeSets", Reason.REFERENCE, true,
          VarkaEmitOptions::rangeSets, Builder::rangeSets, new FlagTag("noRangeSets", false)),
      new Flag("splitConditions", Reason.REFERENCE, true,
          VarkaEmitOptions::splitConditions, Builder::splitConditions,
          new FlagTag("noSplitConditions", false)),
      new Flag("groupLocalSlots", Reason.REFERENCE, true,
          VarkaEmitOptions::groupLocalSlots, Builder::groupLocalSlots,
          new FlagTag("kernelWideSlots", false)),
      new Flag("materializeChronoPrefix", Reason.REFERENCE, true,
          VarkaEmitOptions::materializeChronoPrefix, Builder::materializeChronoPrefix,
          new FlagTag("recomputePrefix", false)),
      new Count("callSiteBudget", Reason.KNOB, VarkaEmitBudget.CALL_SITE_BUDGET,
          VarkaEmitOptions::callSiteBudget, Builder::callSiteBudget, new CountTag("callSites="),
          SMALL_BUDGETS, List.of(0, VarkaEmitBudget.CALL_SITE_BUDGET)),
      new Count("heavyGroupOutputs", Reason.KNOB, VarkaEmitBudget.HEAVY_GROUP_OUTPUTS,
          VarkaEmitOptions::heavyGroupOutputs, Builder::heavyGroupOutputs, new CountTag("heavy="),
          SMALL_BUDGETS, List.of(0, VarkaEmitBudget.HEAVY_GROUP_OUTPUTS)),
      new Flag("predictGrouping", Reason.REFERENCE, true,
          VarkaEmitOptions::predictGrouping, Builder::predictGrouping,
          new FlagTag("predictGrouping", true)),
      new Flag("driverOutputTable", Reason.REFERENCE, true,
          VarkaEmitOptions::driverOutputTable, Builder::driverOutputTable,
          new FlagTag("unrolledDriver", false)),
      new Flag("exactGrouping", Reason.REFERENCE, true,
          VarkaEmitOptions::exactGrouping, Builder::exactGrouping,
          new FlagTag("greedyGrouping", false)),
      new Flag("splitDriver", Reason.REFERENCE, true,
          VarkaEmitOptions::splitDriver, Builder::splitDriver, new FlagTag("wholeDriver", false)),
      new Flag("severalKernels", Reason.REFERENCE, true,
          VarkaEmitOptions::severalKernels, Builder::severalKernels,
          new FlagTag("oneKernel", false)),
      new Flag("elideUnreadLocals", Reason.REFERENCE, true,
          VarkaEmitOptions::elideUnreadLocals, Builder::elideUnreadLocals,
          new FlagTag("elideUnreadLocals", true)),
      new Flag("planSize", Reason.REFERENCE, true,
          VarkaEmitOptions::planSize, Builder::planSize, new FlagTag("planSize", true)),
      new Count("misdescribeDriverBytes", Reason.FAULT_INJECTOR, 0,
          VarkaEmitOptions::misdescribeDriverBytes, Builder::misdescribeDriverBytes,
          new CountTag("misdescribeDriverBytes="), List.of(), List.of()),
      new Count("forceResidualAt", Reason.FAULT_INJECTOR, 0,
          VarkaEmitOptions::forceResidualAt, Builder::forceResidualAt,
          new CountTag("forceResidualAt="), List.of(), List.of()),
      new Count("misdescribeRollback", Reason.FAULT_INJECTOR, 0,
          VarkaEmitOptions::misdescribeRollback, Builder::misdescribeRollback,
          new CountTag("misdescribeRollback="), List.of(), List.of()),
      new Flag("exactRefusalStatus", Reason.DIAGNOSTIC, false,
          VarkaEmitOptions::exactRefusalStatus, Builder::exactRefusalStatus,
          new FlagTag("exactRefusalStatus", true)),
      new Flag("groupBudgetUnderPrediction", Reason.REFERENCE, false,
          VarkaEmitOptions::groupBudgetUnderPrediction, Builder::groupBudgetUnderPrediction,
          new FlagTag("budgetBoundsGroups", true)),
      new Flag("dropStackMaps", Reason.FAULT_INJECTOR, false,
          VarkaEmitOptions::dropStackMaps, Builder::dropStackMaps,
          new FlagTag("dropStackMaps", true)),
      new Count("misdescribeDataBytes", Reason.FAULT_INJECTOR, 0,
          VarkaEmitOptions::misdescribeDataBytes, Builder::misdescribeDataBytes,
          new CountTag("misdescribeDataBytes="), List.of(), List.of()),
      // JDK 25 miscompiles fromLong of a mask's toLong on AVX2 (VARKA-396), so by default the
      // masked body ANDs each word with an all-ones C2 cannot fold first, behind a guard that
      // folds away on hosts with mask registers; the bare fromLong is the arm, kept for the A/B and
      // for the JDKs that fix the rule (VARKA-491). Its tag keeps the default's rendering empty.
      new Flag("fromLongMasks", Reason.MISCOMPILED, false,
          VarkaEmitOptions::fromLongMasks, Builder::fromLongMasks,
          new FlagTag("fromLongMasks", true)),
      // A machine choice (VARKA-375): fromLong is intrinsic on every host the milestone measures
      // at its default width, and the construction is the form for a host without the
      // instruction, an aarch64 core without SVE2's bit permute. Its tag keeps the default's
      // rendering empty.
      new Flag("maskFromWord", Reason.MACHINE, false,
          VarkaEmitOptions::maskFromWord, Builder::maskFromWord,
          new FlagTag("maskFromWord", true)),
      // A long-lane abs is a decimal's (VARKA-348 2.6): the compare, negation and blend by
      // default, intrinsic on every x86 host at 256 and 512 bits; the lanewise ABS is the arm,
      // intrinsic only with AVX-512, measured against the blend there. Only a shape over a
      // decimal column can hold one, so the decimal value draw varies it and the general draws,
      // the steering of other shapes and the option matrix leave it out.
      new Flag("decimalAbsLanewise", Reason.MACHINE, false,
          VarkaEmitOptions::decimalAbsLanewise, Builder::decimalAbsLanewise,
          new FlagTag("decimalAbsLanewise", true), Subject.DEFAULTS,
          Optional.of(DecimalColumn.class)),
      new Flag("dropDecimalBound", Reason.FAULT_INJECTOR, false,
          VarkaEmitOptions::dropDecimalBound, Builder::dropDecimalBound,
          new FlagTag("dropDecimalBound", true)),
      // A machine choice: which of the decimal store's two interleaves is native depends on the
      // host (`VARKA-157.md` 2.2), so the losing arm stays behind the option. Its tag keeps the
      // default's rendering empty. Only a decimal output's store reads it: a WidenDecimal root's
      // and an InterleaveDecimal root's. readOnlyBy names one class, WidenDecimal, so the
      // steering (VarkaSteering.mutable) does not draw it for a shape with only a pair's store;
      // the option matrix still runs decimalStore=SELECT_FROM over it (VARKA-359.md 10.7).
      new Choice<>("decimalStore", Reason.MACHINE, DecimalStore.class, DecimalStore.REARRANGE,
          VarkaEmitOptions::decimalStore, Builder::decimalStore,
          new ChoiceTag("decimalStore="), Optional.of(WidenDecimal.class)),
      // A machine choice of L2D's AVX2 forms (`VARKA-343.md` 2.3, VARKA-583) and of a floor's
      // or a ceiling's MAGIC form (`VARKA-344.md` 2.3), read below level 3 alone, so it runs
      // over useAVX=2. readOnlyBy names ConvertLane, the node the steering already reaches;
      // a floor or ceiling to the long takes the arm through the option matrix's coverage-row
      // corpus (VarkaRoundingLowering.takesMagic). MAGIC is the form at four long lanes and
      // more since row 343's rule 4.4 scored it (D2L's truncated magic 1.7 times the assembly at
      // 256 bits on the EPYC 7763); XOR_SPLIT, the whole-range form, is the arm kept behind the
      // option; SCALAR (VARKA-796), a cast a lane where the kernel bakes a long lane count, is
      // 73 times the magic at two lanes. AUTO, the default, is the width-dependent choice
      // (VarkaConversionLowering.wideForm): SCALAR at two baked long lanes, MAGIC elsewhere.
      // Its tag keeps the default rendering empty.
      new Choice<>("wideConversionForm", Reason.MACHINE, WideConversionForm.class,
          WideConversionForm.AUTO, VarkaEmitOptions::wideConversionForm,
          Builder::wideConversionForm, new ChoiceTag("wideConversionForm="),
          Optional.of(ConvertLane.class), new Subject(o -> o.withUseAVX(2))),
      // The same for L2F's form (VARKA-583): its sign and its arm by part 343b1's shifts, the
      // arm kept to be measured against the cheaper default where AVX2 has no 64-bit ASHR.
      new Flag("roundToOddByShifts", Reason.MACHINE, false,
          VarkaEmitOptions::roundToOddByShifts, Builder::roundToOddByShifts,
          new FlagTag("roundToOddByShifts", true), new Subject(o -> o.withUseAVX(2)),
          Optional.of(ConvertLane.class)),
      // A machine choice of L2F's AVX2 forms (VARKA-600): whether a window test, a scalar cast
      // per lane or the rounding to odd is fastest depends on the host and on its width, so the
      // losing arms stay behind the option. Read by a long's ConvertLane below level 3 alone, so
      // it runs over useAVX=2. Its tag keeps the default rendering empty.
      new Choice<>("narrowConversionForm", Reason.MACHINE, NarrowConversionForm.class,
          NarrowConversionForm.ROUND_TO_ODD, VarkaEmitOptions::narrowConversionForm,
          Builder::narrowConversionForm, new ChoiceTag("narrowConversionForm="),
          Optional.of(ConvertLane.class), new Subject(o -> o.withUseAVX(2))),
      // The math family's opt-in mode (VARKA-345.md 2.6), a session setting laid over the base
      // options as useAVX is. Its tag keeps the default's rendering empty.
      new Flag("mathUlpContract", Reason.CONTRACT, false,
          VarkaEmitOptions::mathUlpContract, Builder::mathUlpContract,
          new FlagTag("ulpContract", true)),
      // A machine choice (VARKA-603.md 2.2): a host whose C2 lowers no predicated subword store
      // runs the masked form's store as the Vector API's Java loop, and the combined form's
      // whole store there does not, while which is faster where both lower is a measurement's.
      // Its subject is the int lane count at which a narrow store spans several groups; at the
      // defaults' eight lanes and above it is inert. Its tag keeps the default's rendering empty.
      new Choice<NarrowGroupStore>("narrowGroupStore", Reason.MACHINE, NarrowGroupStore.class,
          NarrowGroupStore.MASKED, VarkaEmitOptions::narrowGroupStore,
          Builder::narrowGroupStore, new ChoiceTag("narrowGroupStore="),
          Optional.<Class<? extends VarkaVectorIR>>empty(),
          new Subject(o -> o.toBuilder().lanesOverride(4).build())),
      // A machine choice (VARKA-604): at two long lanes the remainder of two 128-bit decimal
      // columns as a kernel's every output runs as split F behind a 64-row transpose, outside the
      // lane-group loop, where by default x86 declines it (VARKA-577.md 7.4). Only a shape with a
      // PairRemainder can move, so the general draws leave it out; its subject is the two long
      // lanes it reads. Its tag keeps the default's rendering empty.
      new Flag("decimalRemainderTwoLane", Reason.MACHINE, false,
          VarkaEmitOptions::decimalRemainderTwoLane, Builder::decimalRemainderTwoLane,
          new FlagTag("remainderTwoLane", true),
          new Subject(o -> o.toBuilder().lanesOverride(2).build()),
          Optional.of(PairRemainder.class)),
      // The floating arithmetic's fault injector (m8/VARKA-504.md, m8/VARKA-548.md 2.3): a test
      // asks for one of the plausible wrong lowerings through the emission's own options rather
      // than a JVM-wide static, so the faulty compile keys apart and no other compile sees it.
      // None in production; its tag keeps the default's rendering empty.
      new Choice<VarkaEmitOptions.FloatingFault>("floatingFault", Reason.FAULT_INJECTOR,
          VarkaEmitOptions.FloatingFault.class, VarkaEmitOptions.FloatingFault.NONE,
          VarkaEmitOptions::floatingFault, Builder::floatingFault,
          new ChoiceTag("floatingFault="), Optional.empty()),
      // The day-time interval lowerings' fault injector, on the same terms (VARKA-103.md 3.7).
      new Choice<VarkaEmitOptions.IntervalFault>("intervalFault", Reason.FAULT_INJECTOR,
          VarkaEmitOptions.IntervalFault.class, VarkaEmitOptions.IntervalFault.NONE,
          VarkaEmitOptions::intervalFault, Builder::intervalFault,
          new ChoiceTag("intervalFault="), Optional.empty()),
      // The depth cap: auto by default (VARKA-629), which is 64 for a tree of the int lane alone,
      // for a tree of the long lane alone where the long vector is 256 bits or wider (VARKA-697)
      // and for one holding a math port, 32 for a tree of the int and the long lane at that width
      // (VARKA-671) and for one of those two and the double lane at 256 bits (VARKA-670), and 16
      // for any other, and raised by VARKA-620's benchmark to price the depths past it.
      // The fuzzer draws 16 and 32, so a draw past 16 is emitted and checked rather than skipped
      // on the trees whose default is 16; on a tree whose default is 64 they only lower it, and
      // no draw above 64 is made yet (VARKA-629 owes one). The long lane's default follows the
      // width the draw emits at, which the fuzzer draws too (lanesOverride), but the grammar's
      // draws are one to four levels deep and a variant grows one by a few, so no draw runs a
      // long-lane tree between 17 and 64 levels: the emitter's long-lane suite, the compiler
      // suite and the differential harness hold those depths. A cap changes no byte of a shape
      // the default admits, but the matrix runs the suites under it (VARKA-620), so the tests
      // that assert the default caps are listed in the skip list.
      new Count("maxChainDepth", Reason.KNOB, VarkaEmitBudget.AUTO_CHAIN_DEPTH,
          VarkaEmitOptions::maxChainDepth, Builder::maxChainDepth, new CountTag("chainDepth="),
          List.of(VarkaEmitBudget.MAX_CHAIN_DEPTH, 32), List.of(32)),
      // The steps of the loops over Arrow accesses, the main loop's and a looping epilogue's
      // (VARKA-383.md 9.5): by default the bytecode constant, which C2 counts and nests over the
      // Arrow accesses' long range checks; the arm steps by a value C2 cannot fold, so the loop
      // is not counted and the nest's back-edge predicates, which carry
      // no per-bytecode trap limit, are never built. Kept off until the history reading on the
      // runners and the pairs decide; every answer is the same, so the fuzzer and the matrix
      // draw it. Its tag keeps the default's rendering empty.
      new Flag("uncountedMainLoop", Reason.REFERENCE, false,
          VarkaEmitOptions::uncountedMainLoop, Builder::uncountedMainLoop,
          new FlagTag("uncountedMainLoop", true)),
      // The long vector's width the auto chain cap of a tree of the long lane, alone, beside the
      // int one or beside the int and the double one, is resolved for (VARKA-697, VARKA-671,
      // VARKA-670): 0, the default, is the width the compile emits at, and a session names its
      // driver's, so that an executor of another width admits what the plan admitted. A machine
      // fact and no form: it moves which trees are admitted and no byte. The fuzzer draws both
      // sides of the 256-bit edge, and the matrix runs the suites as under a 128-bit driver, where
      // such a tree stops at 16 on a runner of any width. Its tag keeps the default's rendering
      // empty.
      new Count("chainCapLongBits", Reason.MACHINE, 0,
          VarkaEmitOptions::chainCapLongBits, Builder::chainCapLongBits,
          new CountTag("chainCapLongBits="), List.of(128, 256), List.of(128)),
      // Machine choices of the decimal load (`VARKA-347.md` 2.2): which de-interleave, and whether
      // the high-word check takes a shuffle, is native and fastest depends on the host, so the
      // arms that lose stay behind the options. Their tags keep the default's rendering empty.
      // Only a shape over a 64-bit decimal column reads them, so the decimal value draw varies
      // them, each from a stream of its own, and the general draws leave them out.
      new Choice<>("decimalLoad", Reason.MACHINE, DecimalLoad.class, DecimalLoad.REARRANGE,
          VarkaEmitOptions::decimalLoad, Builder::decimalLoad,
          new ChoiceTag("decimalLoad="), Optional.of(DecimalColumn.class)),
      new Flag("decimalCheckShuffleFree", Reason.MACHINE, false,
          VarkaEmitOptions::decimalCheckShuffleFree, Builder::decimalCheckShuffleFree,
          new FlagTag("decimalCheckShuffleFree", true), Subject.DEFAULTS,
          Optional.of(DecimalColumn.class)),
      // The decimal int arm (`VARKA-347.md` 2.3): the kernel plan's choice of the int lane for a
      // literal-free condition over decimals of up to 9 digits, a machine choice of density
      // against a wider load. Its tag keeps the default's rendering empty.
      new Flag("decimalIntLane", Reason.MACHINE, false,
          VarkaEmitOptions::decimalIntLane, Builder::decimalIntLane,
          new FlagTag("decimalIntLane", true), Subject.DEFAULTS,
          Optional.of(DecimalColumn.class)),
      // Machine choices (VARKA-357.md 12.1, VARKA-358.md, VARKA-345.md 2.1): each built fdlibm
      // port as IR or its per-lane call, the function's bits on JDK 25 (tanh's on aarch64 only),
      // whichever measures faster on the host; tanh's flag builds nothing elsewhere. One flag
      // per port. The compiler reads each where it builds the function's MathUnary, so each is
      // read by that node kind alone, and the option matrix runs it as a node the compiler
      // builds (VarkaMatrixRuns.COMPILED_NODE_KINDS). Their tags keep the default's rendering
      // empty.
      // A port's default is written once, in VarkaEmitOptions.DEFAULTS, which its entry here reads.
      new Flag("mathPortSinh", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortSinh(),
          VarkaEmitOptions::mathPortSinh, Builder::mathPortSinh,
          new FlagTag("portSinh", true), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      new Flag("mathPortCosh", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortCosh(),
          VarkaEmitOptions::mathPortCosh, Builder::mathPortCosh,
          new FlagTag("portCosh", true), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      new Flag("mathPortTanh", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortTanh(),
          VarkaEmitOptions::mathPortTanh, Builder::mathPortTanh,
          new FlagTag("portTanh", true), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      new Flag("mathPortExp", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortExp(),
          VarkaEmitOptions::mathPortExp, Builder::mathPortExp,
          new FlagTag("portExp", true), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      new Flag("mathPortExpm1", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortExpm1(),
          VarkaEmitOptions::mathPortExpm1, Builder::mathPortExpm1,
          new FlagTag("portExpm1", true), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      new Flag("mathPortLog", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortLog(),
          VarkaEmitOptions::mathPortLog, Builder::mathPortLog,
          new FlagTag("portLog", true), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      new Flag("mathPortLog10", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortLog10(),
          VarkaEmitOptions::mathPortLog10, Builder::mathPortLog10,
          new FlagTag("portLog10", true), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      new Flag("mathPortLog1p", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortLog1p(),
          VarkaEmitOptions::mathPortLog1p, Builder::mathPortLog1p,
          new FlagTag("portLog1p", true), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      // pow's fdlibm port (VARKA-358.md 12): e_pow.c's common path as IR nodes, the lanes its
      // guard names finished by a per-lane StrictMath.pow, in place of the two-operand call,
      // StrictMath.pow's bits either way on JDK 25. The compiler reads it where it builds the
      // function's MathBinary, so that node kind alone reads it, and the option matrix runs it
      // as a node the compiler builds (VarkaMatrixRuns.COMPILED_NODE_KINDS). Its tag keeps the
      // default's rendering empty.
      new Flag("mathPortPow", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortPow(),
          VarkaEmitOptions::mathPortPow, Builder::mathPortPow,
          new FlagTag("portPow", true), Subject.DEFAULTS, Optional.of(MathBinary.class)),
      // asin's fdlibm port (VARKA-345.md 2.1, VARKA-747): e_asin.c's sequence as IR nodes in place
      // of the one-operand Math.asin call, Math.asin's bits either way on JDK 25. The compiler
      // reads it where it builds the function's MathUnary, so that node kind alone reads it,
      // and the option matrix runs it as a node the compiler builds
      // (VarkaMatrixRuns.COMPILED_NODE_KINDS). Its tag keeps the default's rendering empty.
      new Flag("mathPortAsin", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortAsin(),
          VarkaEmitOptions::mathPortAsin, Builder::mathPortAsin,
          new FlagTag("noPortAsin", false), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      // acos's fdlibm port (VARKA-345.md 2.1, VARKA-748): e_acos.c's sequence as IR nodes in place
      // of the one-operand Math.acos call, Math.acos's bits either way on JDK 25. The compiler
      // reads it where it builds the function's MathUnary, so that node kind alone reads it,
      // and the option matrix runs it as a node the compiler builds
      // (VarkaMatrixRuns.COMPILED_NODE_KINDS). Its tag keeps the default's rendering empty.
      new Flag("mathPortAcos", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortAcos(),
          VarkaEmitOptions::mathPortAcos, Builder::mathPortAcos,
          new FlagTag("noPortAcos", false), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      // atan's fdlibm port (VARKA-345.md 2.1, VARKA-749): s_atan.c's sequence as IR nodes in place
      // of the one-operand Math.atan call, Math.atan's bits either way on JDK 25. The compiler
      // reads it where it builds the function's MathUnary, so that node kind alone reads it,
      // and the option matrix runs it as a node the compiler builds
      // (VarkaMatrixRuns.COMPILED_NODE_KINDS). Its tag keeps the default's rendering empty.
      new Flag("mathPortAtan", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortAtan(),
          VarkaEmitOptions::mathPortAtan, Builder::mathPortAtan,
          new FlagTag("noPortAtan", false), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      // atan2's fdlibm port (VARKA-345.md 2.1, VARKA-750): e_atan2.c's quadrants and its atan as
      // IR nodes in place of the two-operand Math.atan2 call over each operand plus 0.0,
      // Math.atan2's bits either way on JDK 25. The compiler reads it where it builds the
      // function's MathBinary, so that node kind alone reads it, and the option matrix runs it
      // as a node the compiler builds (VarkaMatrixRuns.COMPILED_NODE_KINDS). Its tag keeps the
      // default's rendering empty.
      new Flag("mathPortAtan2", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortAtan2(),
          VarkaEmitOptions::mathPortAtan2, Builder::mathPortAtan2,
          new FlagTag("noPortAtan2", false), Subject.DEFAULTS, Optional.of(MathBinary.class)),
      // hypot's fdlibm port (VARKA-345.md 2.1, VARKA-751): e_hypot.c's sequence as IR nodes,
      // which is hypot's only form, since it has no per-lane call: on by default (row 751); off
      // leaves hypot to the row path.
      // The compiler reads it where it decides whether to fuse the function, in the family that
      // builds the two-operand call nodes, so the option matrix runs it as a node the compiler
      // builds (VarkaMatrixRuns.COMPILED_NODE_KINDS), a MathBinary. Its tag keeps the default's
      // rendering empty.
      new Flag("mathPortHypot", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortHypot(),
          VarkaEmitOptions::mathPortHypot, Builder::mathPortHypot,
          new FlagTag("noPortHypot", false), Subject.DEFAULTS, Optional.of(MathBinary.class)),
      // The shape dispatch of a math port (VARKA-760, VARKA-358g, VARKA-774): sinh, exp, sin and
      // cos built as their ordinary body in every lane and the library's call over the lanes the
      // body does not cover, in place of the blended port or the call, the call's bits either way
      // on JDK 25. It stands for the function's own port flag. The compiler reads it where it
      // builds the function's MathUnary, which is its anchor, and the option matrix runs it as a
      // node the compiler builds (VarkaMatrixRuns.COMPILED_NODE_KINDS). Its tag keeps the
      // default's rendering empty. atan2 (VARKA-784e) is built the same way, as a finish over
      // MathFn.ATAN2's MathBinary call; its node is the construct the tsv's ! selector names.
      new Flag("mathPortDispatch", Reason.MACHINE, false,
          VarkaEmitOptions::mathPortDispatch, Builder::mathPortDispatch,
          new FlagTag("portDispatch", true), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      // A machine choice (`VARKA-361.md` 2.1, 361b): a WideMul's low word from its limb
      // products, one vpmuludq each on x86, or one long multiply, one evpmullq with AVX-512DQ
      // and C2's emulation without it; the runner's reading of the spike picks. Its tag keeps
      // the default's rendering empty. Only a WideMul's lowering reads it; a PairMul's words are
      // its own under either arm.
      new Choice<>("decimalWideMulLow", Reason.MACHINE, DecimalWideMulLow.class,
          DecimalWideMulLow.LIMBS, VarkaEmitOptions::decimalWideMulLow,
          Builder::decimalWideMulLow, new ChoiceTag("decimalWideMulLow="),
          Optional.of(WideMul.class)),
      // A machine choice (361b): the sign word x >> 63 of a 64 by 64 product's correction, by the
      // arithmetic shift, by a logical shift and a negation, or by a compare and a choice. Read
      // by VarkaDecimalLowering.productWord, so by a WideMul's and a PairMul form N's words;
      // form C builds its own, row 362's decimalWideSign. BLEND is a mask and falls back at two
      // lanes, so it can never be the default. Its tag keeps the default's rendering empty.
      new Choice<>("decimalSignWord", Reason.MACHINE, DecimalSignWord.class,
          DecimalSignWord.ASHR, VarkaEmitOptions::decimalSignWord, Builder::decimalSignWord,
          new ChoiceTag("decimalSignWord="), Optional.of(WideMul.class)),
      // The scalar strip of a per-lane library call (VARKA-784.md 3.1): a dense loop body runs
      // its rows in chunks, each call's operands go to scratch and a scalar loop calls the
      // function, against the unrolled lane form kept as the reference. On by default (VARKA-784c).
      // Every answer is the same, so the fuzzer and the matrix draw it (as `stripCalls=false`).
      // Its tag keeps the default's rendering empty: the lane form renders `|laneCalls`.
      new Flag("stripCalls", Reason.REFERENCE, true,
          VarkaEmitOptions::stripCalls, Builder::stripCalls,
          new FlagTag("laneCalls", false)),
      // A machine choice (772): how a TableLookup reads its table, by the Vector API's gather
      // through a spilled int[] or by one scalar load a lane. Which wins depends on the host and
      // the width, so the default is AUTO, VarkaTableLookup.gatherPays, and both forced forms
      // stay behind the option for the differential and the benchmark. Only a TableLookup reads
      // it, so no general draw has it; the tests build a shape with a lookup and set it.
      new Choice<>("tableLookup", Reason.MACHINE, TableLookupForm.class, TableLookupForm.AUTO,
          VarkaEmitOptions::tableLookup, Builder::tableLookup, new ChoiceTag("tableLookup="),
          Optional.of(TableLookup.class)),
      // A machine choice (699): whether a long division's rounding is corrected after the divide
      // or before it. The corrected forms need a mask or a convert, and at two long lanes on x86
      // C2 compiles no mask, and a convert only with AVX-512DQ; HALF_FIRST needs neither. So the
      // default is AUTO, VarkaDivisionLowering.longDivideForm, and both forms stay behind the
      // option. Every answer is the same, and the general draws hold long divisions, so the fuzzer
      // and the matrix draw it. Its tag keeps the defaults' rendering empty.
      new Choice<>("longDivide", Reason.MACHINE, LongDivide.class, LongDivide.AUTO,
          VarkaEmitOptions::longDivide, Builder::longDivide, new ChoiceTag("longDivide="),
          Optional.empty()),
      // A machine choice (699): whether a kernel that only copies long columns, the cast of a
      // nanosecond timestamp to microseconds, does it by vectors or a row at a time. Which wins
      // depends on the width, which AUTO follows, VarkaScalarCopy.form. Every answer is the same,
      // and a drawn output can be a bare long column, so the fuzzer and the matrix draw it. Its tag
      // keeps the defaults' rendering empty.
      new Choice<>("nanosForm", Reason.MACHINE, NanosForm.class, NanosForm.PARTS,
          VarkaEmitOptions::nanosForm, Builder::nanosForm, new ChoiceTag("nanosForm="),
          Optional.empty()),
      // A machine choice (VARKA-95): whether a checked int multiply keeps its kernel on the int
      // lane, with the product's high word from long lanes, or runs the kernel at the long lane.
      // Every answer is the same. The compiler reads it where it builds the multiply's IntArith,
      // so no drawn tree, built with no compiler, changes with it, and neither the general draws
      // nor the steering take it. Its tag keeps the defaults' rendering empty.
      new Choice<>("checkedIntMultiply", Reason.MACHINE, CheckedIntMultiply.class,
          CheckedIntMultiply.HALVES, VarkaEmitOptions::checkedIntMultiply,
          Builder::checkedIntMultiply, new ChoiceTag("checkedIntMultiply="),
          Optional.of(IntArith.class)),
      // A machine choice (VARKA-879): whether a field of a clock is a fraction of a turn or comes
      // from divisions by constants. Every answer is the same. The compiler reads it where it
      // builds the field, so neither the general draws nor the steering take it. Its tag keeps the
      // defaults' rendering empty.
      new Flag("clockTurns", Reason.MACHINE, true,
          VarkaEmitOptions::clockTurns, Builder::clockTurns,
          new FlagTag("clockDivisions", false), Subject.DEFAULTS, Optional.of(ClockField.class)),
      // Intel's sin and cos as ports (VARKA-774): IR nodes in place of the per-lane Math call,
      // Math's bits either way on an x86 JDK 25 whose start-up probe agrees. The compiler reads
      // each where it builds the function's MathUnary. On by default, provisionally (row 774d
      // turns them on ahead of the committed runs VARKA-357.md 12.6's rule reads, per function
      // and not settled for both): the call stays where the probe disagrees or the port would
      // box or not fit. Their tags keep the defaults' rendering empty.
      new Flag("mathPortSin", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortSin(),
          VarkaEmitOptions::mathPortSin, Builder::mathPortSin,
          new FlagTag("noPortSin", false), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      new Flag("mathPortCos", Reason.MACHINE,
          VarkaEmitOptions.DEFAULTS.mathPortCos(),
          VarkaEmitOptions::mathPortCos, Builder::mathPortCos,
          new FlagTag("noPortCos", false), Subject.DEFAULTS, Optional.of(MathUnary.class)),
      // A machine choice (682): how many changes of a zone's offset one batch may span. The steps
      // cost every row, by an amount that depends on the vector width, and spare a decline; under
      // the default the evaluator takes them per batch. Only the zone nodes read it, so no general
      // draw has it. Its tag keeps the defaults' rendering empty.
      new Choice<>("zoneForm", Reason.MACHINE, ZoneForm.class, ZoneForm.LADDER,
          VarkaEmitOptions::zoneForm, Builder::zoneForm, new ChoiceTag("zoneForm="),
          Optional.of(VarkaVectorIR.Zoned.class)),
      // A machine choice (682): how a step is written, by a blend of the offset after its change
      // or by a masked add of the difference it makes. The answers are the same. Its two values
      // differ under a zoneForm with steps, which the default's admission form is.
      new Choice<>("zoneStep", Reason.MACHINE, ZoneStep.class, ZoneStep.BLEND,
          VarkaEmitOptions::zoneStep, Builder::zoneStep, new ChoiceTag("zoneStep="),
          Optional.of(VarkaVectorIR.Zoned.class)),
      // A machine choice (686): whether the indices of a table's gathers are written for the whole
      // batch before the loops or beside each gather. The answers are the same. Its two values
      // differ only in the ladder's last form, zoneForm=TABLE.
      new Choice<>("zoneIndex", Reason.MACHINE, ZoneIndex.class, ZoneIndex.MAP,
          VarkaEmitOptions::zoneIndex, Builder::zoneIndex, new ChoiceTag("zoneIndex="),
          Optional.of(VarkaVectorIR.Zoned.class)),
      // A machine choice (689): whether a step has a mask at all. C2 lowers none at two long lanes
      // on x86, where the step with no mask is the one that is compiled, and a session there
      // turns the mask off unless it sets the option. Its tag keeps the defaults' rendering empty.
      new Flag("zoneStepMask", Reason.MACHINE, true,
          VarkaEmitOptions::zoneStepMask, Builder::zoneStepMask,
          new FlagTag("zoneStepNoMask", false), Subject.DEFAULTS,
          Optional.of(VarkaVectorIR.Zoned.class)),
      // A machine choice (692): whether a local time that several loop methods read from a table is
      // stored by the first of them and loaded by the others. The answers are the same. Its two
      // values differ only in the ladder's last form, zoneForm=TABLE, over two groups or more.
      new Flag("materializeZoneLocal", Reason.MACHINE, false,
          VarkaEmitOptions::materializeZoneLocal, Builder::materializeZoneLocal,
          new FlagTag("materializeZoneLocal", true), Subject.DEFAULTS,
          Optional.of(VarkaVectorIR.Zoned.class)));

  /** The option with this name. */
  static VarkaEmitOption named(String name) {
    for (var option : TABLE) {
      if (option.name().equals(name)) {
        return option;
      }
    }
    throw VarkaErrors.illegalArgument("no emit option " + name);
  }
}
