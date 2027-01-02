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

package org.apache.spark.sql.execution;

import java.io.Serializable;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import javax.annotation.Nullable;

import scala.Option;

import org.apache.spark.internal.SparkLogger;
import org.apache.spark.internal.SparkLoggerFactory;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.internal.SQLConf;

/**
 * The emit settings a session chooses, resolved from its {@code SQLConf} once, when the columnar
 * rule builds an exec node - the node holds them, so a plan executed again after the conf changed
 * still emits what it was planned with - and carried to the factories and evaluators that emit
 * its kernels (VARKA-308). Each emit setting overrides the base options or, unset, leaves them
 * (the families switched off are not an emit setting and are passed beside the options instead):
 * a session that says nothing must not undo a variant a suite drives through the test hook, and a
 * session that sets a value, {@code false} included, must get it. One setting differs on an x86
 * host of two long lanes: unset, {@code zoneStepMask} is false there and is laid over the test
 * hook's, so a suite that wants the masked steps there sets the configuration. The form of a
 * remainder by 7 is the host's too ({@code floorMod7}), and a form the hook names wins over it. The
 * executors cannot read the session's configuration, so the settings travel with the plan, and a
 * kernel's options are derived from them in one place, {@code VarkaColumnarToRowExec.emitOptions},
 * which the compiler asks at planning and the evaluator asks on the executor: the two must agree,
 * or the plan and the task could classify one projection differently.
 *
 * @param useAVX the {@code -XX:UseAVX} level a lowering is chosen for
 *        ({@code spark.sql.codegen.varka.emit.useAVX}), {@link VarkaEmitOptions#USE_AVX_UNKNOWN}
 *        to leave the base options' level. Never {@link #USE_AVX_FROM_HOST}: that request is
 *        resolved by {@link #of} on the driver, so the record the plan carries to the executors
 *        names the level the driver's host chose (VARKA-538)
 * @param exactRefusalStatus whether a method of several refusal reasons gives each its own mask
 *        ({@code spark.sql.codegen.varka.emit.exactRefusalStatus}, VARKA-304), null to leave the
 *        base options' setting
 * @param familiesOff the expression families the session has switched off
 *        ({@code spark.sql.codegen.varka.family.<name>.enabled} set to false, VARKA-318). Not an
 *        emit option - it changes which entries the compiler admits, never a kernel's bytes - so
 *        it is not laid over the options; it travels here because the compile at planning and the
 *        evaluator's compile in a task must decline alike, and every caller of the compiler passes
 *        it inside {@link #admission()} beside {@code VarkaColumnarToRowExec.emitOptions}.
 * @param declineTwoLaneConditions whether a filter's condition in a kernel driven at a 64-bit
 *        lane, as one over a column of any type read on the long or the {@code DOUBLE} lane
 *        is, and a projection entry that reads a decimal column (VARKA-597), are
 *        left to the row engine, as an x86 host whose 64-bit species have two lanes or
 *        fewer needs
 *        ({@code spark.sql.codegen.varka.declineTwoLaneConditions}, VARKA-503; unset, the host's
 *        answer, {@link VarkaKernelPlan#twoLaneMasksFallBack(VarkaHostIsa.Reading)} of the same
 *        reading {@link #USE_AVX_FROM_HOST} resolves from, so a planted host moves both). Not an
 *        emit option, for the reason the families off are not: it decides which conjuncts and
 *        entries the compiler admits, never a kernel's bytes, and it travels with the plan so
 *        that the compile at planning and the evaluator's on an executor decline alike.
 * @param mathUlpContract whether a math function may take the vector math library within its
 *        contracted bound ({@code spark.sql.codegen.varka.math.ulpContract.enabled},
 *        {@code VARKA-345.md} 2.6), null to leave the base options' setting, which is off. An
 *        emit option, since it changes the form a math node takes and so its kernel's bytes.
 * @param longBits the width in bits of the driver's long vector, which the default chain-depth
 *        cap of a tree of the long lane, alone, beside the int one or beside the int and the
 *        double one, is resolved for
 *        ({@code VarkaEmitOptions.chainCapLongBits}, VARKA-697, VARKA-671, VARKA-670), or 0 to
 *        leave the base options', whose default is the width of the JVM that compiles. An explicit
 *        {@code chainCapLongBits} in the base options wins over this width: {@link #apply} lays the
 *        carried width over the base only where that option is 0 (auto). {@link #of} resolves it on
 *        the driver: the base options' explicit chainCapLongBits or pinned lane count where one is
 *        set, the host's preferred long species otherwise. The cap reads the vector width, and an
 *        executor's may differ from the driver's (another CPU, or {@code -XX:MaxVectorSize} in its
 *        options alone), so the driver's travels with the plan and the compile in a task admits the
 *        trees the plan admitted. An executor of a narrower vector then emits such a tree at its
 *        own lane count: the answers are the same, and a deep chain is slower there than on the row
 *        path ({@code VARKA-620.md} 9).
 * @param zoneStepMask whether the steps of a time zone kernel may use a vector mask
 *        ({@code spark.sql.codegen.varka.emit.zoneStepMask}, VARKA-689). Unset, the answer of the
 *        driver's host, which the plan carries to every executor: false where
 *        {@link VarkaKernelPlan#twoLaneMasksFallBack(VarkaHostIsa.Reading)} holds,
 *        whatever the two-lane refusal is set to, since each masked step runs as a Java loop
 *        there; null, which leaves the base options' setting, on any other host. An emit option.
 * @param floorMod7 the form of a remainder by 7 the driver's host takes
 *        ({@link VarkaEmitOptions#hostFloorMod7}, VARKA-826), which the plan carries to every
 *        executor: {@code LOW_PRODUCT} on x86 at 128 bits, null on any other host. No
 *        configuration sets it, and {@link #apply} lays it only over a base that leaves the
 *        default. An emit option.
 */
public record VarkaSessionEmit(
    int useAVX, @Nullable Boolean exactRefusalStatus, Set<VarkaFamily> familiesOff,
    boolean declineTwoLaneConditions, @Nullable Boolean mathUlpContract, int longBits,
    @Nullable Boolean zoneStepMask, @Nullable VarkaEmitOptions.FloorMod7 floorMod7)
    implements Serializable {

  private static final long serialVersionUID = 7L;

  private static final SparkLogger LOG = SparkLoggerFactory.getLogger(VarkaSessionEmit.class);

  /**
   * The conf's value asking for the level to be resolved from the driver's JVM
   * ({@link VarkaHostIsa}): {@link #FALLBACK_LEVEL} where its 64-bit floating conversions fall
   * back to Java and its long species is at least {@link #MAGIC_MIN_LONG_BITS} wide,
   * {@link VarkaEmitOptions#AVX512_LEVEL} on a host whose 64-bit conversions are instructions,
   * an x86 one whose feature list holds AVX512DQ or an aarch64 one, the base options' level
   * otherwise.
   */
  public static final int USE_AVX_FROM_HOST = -2;

  /**
   * The level a host whose conversions fall back resolves to: the one {@code VarkaMatrixRuns}
   * folds every fallback host into, so the shape key renders {@code |2|} as a session at level 2
   * does, and {@code convertsFallBack()} holds.
   */
  static final int FALLBACK_LEVEL = 2;

  /**
   * The narrowest preferred long species at which a host whose conversions fall back resolves to
   * {@link #FALLBACK_LEVEL}. On the EPYC 7763 (AVX2, no AVX512DQ) {@code VarkaTimeBenchmark}'s
   * {@code hour} of a nanosecond of the day took 0.6 ns a row in the magic form against the
   * conversion form's 12.4 at 256 bits, and 44.7 against 21.4 under
   * {@code -XX:MaxVectorSize=16}, where the long species is 128 bits: the magic form is the
   * faster one only at the wider species ({@code sql/varka/plans/m8/results/}
   * {@code VARKA-538-epyc-7763-256bit-results.txt} and {@code -128bit-results.txt}). The owner
   * chose the width condition on 1 November 2026.
   */
  static final int MAGIC_MIN_LONG_BITS = 256;

  /** Whether a resolution has met an unreadable feature list; it is logged once per JVM. */
  private static final AtomicBoolean UNREADABLE_LOGGED = new AtomicBoolean();

  /** The host a test plants in place of this JVM's, or null for the JVM's own. */
  @Nullable private static volatile VarkaHostIsa.Reading hostForTesting;

  /**
   * A session that sets nothing, on a host that refuses nothing: what a suite that builds an
   * evaluator directly passes, so its answers do not depend on the machine it runs on.
   */
  public static final VarkaSessionEmit DEFAULTS =
      new VarkaSessionEmit(VarkaEmitOptions.USE_AVX_UNKNOWN, null);

  public VarkaSessionEmit {
    // SQLConf checks the same on the conf; a record built another way is held to it too.
    if (useAVX < VarkaEmitOptions.USE_AVX_UNKNOWN) {
      throw VarkaErrors.illegalArgument("useAVX is a level from 0 or -1, got " + useAVX);
    }
    if (longBits < 0) {
      throw VarkaErrors.illegalArgument("a vector width is 0 or more bits, got " + longBits);
    }
    familiesOff = Set.copyOf(familiesOff);
  }

  /** The emit settings alone, with every family on and no two-lane refusal. */
  public VarkaSessionEmit(int useAVX, @Nullable Boolean exactRefusalStatus) {
    this(useAVX, exactRefusalStatus, Set.of(), false);
  }

  /**
   * The settings with the math family's opt-in mode and the long vector's width left to the base
   * options.
   */
  public VarkaSessionEmit(int useAVX, @Nullable Boolean exactRefusalStatus,
      Set<VarkaFamily> familiesOff, boolean declineTwoLaneConditions) {
    this(useAVX, exactRefusalStatus, familiesOff, declineTwoLaneConditions, null, 0);
  }

  /** The settings with the form of a time zone kernel's steps left to the base options. */
  public VarkaSessionEmit(int useAVX, @Nullable Boolean exactRefusalStatus,
      Set<VarkaFamily> familiesOff, boolean declineTwoLaneConditions,
      @Nullable Boolean mathUlpContract, int longBits) {
    this(useAVX, exactRefusalStatus, familiesOff, declineTwoLaneConditions, mathUlpContract,
        longBits, null);
  }

  /** The settings with the form of a remainder by 7 left to the base options. */
  public VarkaSessionEmit(int useAVX, @Nullable Boolean exactRefusalStatus,
      Set<VarkaFamily> familiesOff, boolean declineTwoLaneConditions,
      @Nullable Boolean mathUlpContract, int longBits, @Nullable Boolean zoneStepMask) {
    this(useAVX, exactRefusalStatus, familiesOff, declineTwoLaneConditions, mathUlpContract,
        longBits, zoneStepMask, null);
  }

  /**
   * The settings that decide which conjuncts a predicate and which entries a projection admit, as
   * every compile of this session's plan - at planning, in EXPLAIN and in a task - passes them.
   */
  public VarkaAdmission admission() {
    return new VarkaAdmission(familiesOff, declineTwoLaneConditions);
  }

  /**
   * The session's settings, read from {@code conf}: the one place they are bound. The long
   * vector's width it carries is the value the auto chain-depth cap of a tree of the long lane,
   * alone or beside others, is resolved for: an explicit {@code chainCapLongBits} in the
   * test hook's options - a cap, not the width the kernels are emitted at - else the lane count
   * they pin where a suite or the option matrix pins one, so that a suite pinned at two lanes plans
   * as a 128-bit host does, and the host's otherwise. The form of a remainder by 7 follows the
   * host's own width, as the two-lane answer does.
   */
  public static VarkaSessionEmit of(SQLConf conf) {
    VarkaHostIsa.Reading planted = hostForTesting;
    VarkaHostIsa.Reading host = planted != null ? planted : VarkaHostIsa.host();
    int pinned = VarkaColumnarToRowExec$.MODULE$.currentEmitOptions().pinnedLongBits();
    return bind(conf, host, () -> VarkaKernelPlan.twoLaneMasksFallBack(host),
        pinned != 0 ? pinned : host.longBits(), host.longBits());
  }

  /**
   * The same, with the host given: the level {@link #USE_AVX_FROM_HOST} resolves from it, and so
   * do the two-lane refusal and the form of a zone kernel's steps, each where the session does not
   * set it, the long vector's width and the form of a remainder by 7.
   * Unlike {@link #of(SQLConf)} it reads no width from the test hook's options, so the session
   * carries {@code host}'s own; an explicit {@code chainCapLongBits} in a base still wins in
   * {@link #apply}.
   */
  static VarkaSessionEmit of(SQLConf conf, VarkaHostIsa.Reading host) {
    return bind(conf, host, () -> VarkaKernelPlan.twoLaneMasksFallBack(host), host.longBits(),
        host.longBits());
  }

  /**
   * The same, with this many lanes in the host's preferred long species in place of this JVM's:
   * a test's way to state the two-lane defaults, the refusal's and that of a zone kernel's steps,
   * and the form of a remainder by 7, for a host its own JVM is not. It reads no width
   * from the test hook's options, as {@link #of(SQLConf, VarkaHostIsa.Reading)} does not.
   */
  static VarkaSessionEmit of(SQLConf conf, VarkaHostIsa.Reading host, int preferredLongLanes) {
    return bind(conf, host,
        () -> VarkaKernelPlan.twoLaneMasksFallBack(host, preferredLongLanes),
        preferredLongLanes * Long.SIZE, preferredLongLanes * Long.SIZE);
  }

  /**
   * The binding itself. The host's two-lane answer is the default of two settings, the refusal and
   * the form of a zone kernel's steps, and setting one leaves the other's default alone.
   *
   * @param longBits the long vector's width the record carries for the chain cap
   * @param hostBits the host's own vector width, which a pinned lane count does not move
   */
  private static VarkaSessionEmit bind(SQLConf conf, VarkaHostIsa.Reading host,
      BooleanSupplier twoLaneMasksFallBack, int longBits, int hostBits) {
    Option<Object> exact = conf.varkaEmitExactRefusalStatus();
    var off = EnumSet.noneOf(VarkaFamily.class);
    for (VarkaFamily family : VarkaFamily.values()) {
      if (!conf.varkaFamilyEnabled(family)) {
        off.add(family);
      }
    }
    Option<Object> twoLane = conf.varkaDeclineTwoLaneConditions();
    Option<Object> contract = conf.varkaMathUlpContract();
    Option<Object> stepMask = conf.varkaEmitZoneStepMask();
    boolean fallsBack = twoLaneMasksFallBack.getAsBoolean();
    // Null and not true elsewhere, so that a base with the other form keeps it.
    Boolean hostStepMask = fallsBack ? Boolean.FALSE : null;
    int level = conf.varkaEmitUseAVX();
    return new VarkaSessionEmit(level == USE_AVX_FROM_HOST ? resolve(host) : level,
        exact.isDefined() ? (Boolean) exact.get() : null, off,
        twoLane.isDefined() ? (Boolean) twoLane.get() : fallsBack,
        contract.isDefined() ? (Boolean) contract.get() : null, longBits,
        stepMask.isDefined() ? (Boolean) stepMask.get() : hostStepMask,
        VarkaEmitOptions.hostFloorMod7(host, hostBits));
  }

  /**
   * The level a session that asks for the host's gets: {@link #FALLBACK_LEVEL} where the host's
   * conversions fall back and its preferred long species is at least
   * {@link #MAGIC_MIN_LONG_BITS} wide, {@link VarkaEmitOptions#AVX512_LEVEL} on a host whose
   * {@code L2D} and {@code L2F} are vector instructions
   * ({@link VarkaHostIsa.Reading#conversionsAreInstructions()}: an x86 host whose feature list
   * was read and holds AVX512DQ, and an aarch64 host whose list was read), and
   * {@link VarkaEmitOptions#USE_AVX_UNKNOWN} otherwise: a narrower species, or one whose width
   * could not be read, keeps the conversion form.
   *
   * <p>Such a host resolves to a level rather than to the emitter's default because the default
   * level is unknown, at which the kernel plan declines a {@code BIGINT} conversion to
   * {@code FLOAT} or {@code DOUBLE} ({@link VarkaEmitOptions#levelUnknown()}) and a
   * {@code BIGINT} division by a value, which converts too; level 3 admits them, lowering each
   * conversion as one {@code convertShape}, and lowers every other node as the
   * unknown level does, since the emitter reads the level only through
   * {@link VarkaEmitOptions#convertsFallBack()}, which is false at both. Its key renders the
   * level, so such a session caches its classes apart from the default's, with the same bytes.
   * On aarch64 the level is not a {@code -XX:UseAVX} value, which that JVM has no flag for: it
   * names the one fact the emitter asks of it, that the conversions are instructions there.
   * Like the DQ host's, it holds at any species width, a one-lane species included, where no
   * long vector operation is an instruction and the cast is no slower than the rest.
   *
   * <p>Any other architecture stays unknown, and so a {@code BIGINT} cast to a floating type
   * declines there unless the session names a level. A feature list that could not be read
   * leaves the emitter's default too, which is safe: the division keeps the conversion form,
   * and the plan declines the conversions. On aarch64 the read is the one sign that the JVM is
   * HotSpot with its vector intrinsics, which the level vouches for. On x86, where the list
   * decides between levels, an unread one says so once in the driver's log, since nothing else
   * would show that the host was never read.
   */
  static int resolve(VarkaHostIsa.Reading host) {
    if (!host.readable() && host.x86() && UNREADABLE_LOGGED.compareAndSet(false, true)) {
      LOG.warn("Varka could not read this JVM's CPU features (" + host.failure() + "), so "
          + "spark.sql.codegen.varka.emit.useAVX=-2 keeps the emitter's default level: a 64-bit "
          + "constant division keeps the conversion form, which falls back to Java on a CPU "
          + "without AVX512DQ, and a BIGINT cast to FLOAT or DOUBLE declines. A BIGINT division "
          + "by a column declines too. The likely cause "
          + "is a JVM started without "
          + "--add-exports=java.base/jdk.internal.vm.vector=ALL-UNNAMED, which Spark's launcher "
          + "adds. An explicit level fuses those casts without the read: 2 by their exact AVX2 "
          + "forms, with the magic division, and 3 as one instruction on a CPU with AVX512DQ. "
          + "Only 3 fuses the division by a column.");
    }
    if (host.conversionsFallBack()) {
      return host.longBits() >= MAGIC_MIN_LONG_BITS
          ? FALLBACK_LEVEL : VarkaEmitOptions.USE_AVX_UNKNOWN;
    }
    return host.conversionsAreInstructions()
        ? VarkaEmitOptions.AVX512_LEVEL : VarkaEmitOptions.USE_AVX_UNKNOWN;
  }

  /** Plants the host {@link #of(SQLConf)} resolves from; null restores this JVM's own. */
  static void setHostForTesting(@Nullable VarkaHostIsa.Reading host) {
    hostForTesting = host;
  }

  /**
   * Sets whether the unreadable-list warning counts as written, so a test can watch it written,
   * and returns what it was, so the test can put the JVM-wide flag back.
   */
  static boolean setUnreadableLoggedForTesting(boolean logged) {
    return UNREADABLE_LOGGED.getAndSet(logged);
  }

  /**
   * {@code base} with the session's settings laid over it, or {@code base} itself when none is
   * set, or when a carried width is the only setting and an explicit {@code chainCapLongBits}
   * in {@code base} overrides it. An explicit {@code chainCapLongBits} in {@code base} wins over
   * the session's {@link #longBits}: the carried width fills only that option's auto (0) case. So
   * does a {@code floorMod7} other than the default over the host's.
   */
  public VarkaEmitOptions apply(VarkaEmitOptions base) {
    return floorMod7 == null ? applySettings(base)
        : applySettings(base).withHostFloorMod7(floorMod7);
  }

  /** {@link #apply} but for the host's form of a remainder by 7. */
  private VarkaEmitOptions applySettings(VarkaEmitOptions base) {
    if (useAVX == VarkaEmitOptions.USE_AVX_UNKNOWN && exactRefusalStatus == null
        && mathUlpContract == null && zoneStepMask == null
        && (longBits == 0 || base.chainCapLongBits() != 0)) {
      return base;
    }
    var options = base.toBuilder();
    if (useAVX != VarkaEmitOptions.USE_AVX_UNKNOWN) {
      options.useAVX(useAVX);
    }
    if (exactRefusalStatus != null) {
      options.exactRefusalStatus(exactRefusalStatus);
    }
    if (mathUlpContract != null) {
      options.mathUlpContract(mathUlpContract);
    }
    if (zoneStepMask != null) {
      options.zoneStepMask(zoneStepMask);
    }
    if (longBits != 0 && base.chainCapLongBits() == 0) {
      options.chainCapLongBits(longBits);
    }
    return options.build();
  }
}
