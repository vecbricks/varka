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

import java.lang.management.ManagementFactory;
import java.util.StringJoiner;

import javax.annotation.Nullable;

import com.sun.management.HotSpotDiagnosticMXBean;

/**
 * The byte-affecting emit inputs that are not the shape: how wide a loop method may be, whether
 * common subexpressions are shared, which of the three mod-7 lowerings to emit, and one pure
 * fault injector. Everything here changes the bytes {@link VarkaLoopEmitter#emit} produces for a
 * given {@link VarkaShapeKey}, so it is part of that key rather than beside it.
 *
 * <p>This record replaces five {@code private static volatile} hook fields
 * on the emitter, an {@code AtomicLong} write generation, five package-private setters, two
 * package-private queries, a re-export shim in the catalyst test jar, a reflection-based
 * completeness test, and three reads in the shape cache: a JVM-wide gate that refused every
 * lookup while any hook was set, a snapshot of the generation before the emit walk and a re-check
 * after it. That machinery existed because the hooks were global mutable state the key could not
 * see. Options travel as a value on the call instead, so the three races it was guarding against
 * cannot be expressed:
 *
 * <ol>
 *   <li>a hook set between the cache's gate and the emit walk's snapshot - an unbounded window,
 *       since the caller may block on another task's in-flight load - was already set when the
 *       snapshot was taken, so the re-check passed and the poisoned bytes were cached under the
 *       plain key;</li>
 *   <li>the gate was JVM-wide, so while any suite held a hook every unrelated concurrent query
 *       threw instead of simply emitting uncached;</li>
 *   <li>every write bumped the generation, resets included, so one suite <i>clearing</i> its hook
 *       spuriously failed an unrelated thread's in-flight emit.</li>
 * </ol>
 *
 * <p>The record also removes an illegal state by construction. The two mod-7 reference variants
 * are one enum, {@link FloorMod7}, rather than two booleans that could both be set at once and
 * leave the emitter to prefer one silently.
 *
 * <p><b>A few fields are reachable from SQL; the rest are test-only.</b>
 * {@link #useAVX} has a session configuration in front of it,
 * {@code spark.sql.codegen.varka.emit.useAVX}, because which division lowering is right is a
 * property of the machine; the session resolves it from the driver's JVM where the conf asks for
 * that ({@code VarkaSessionEmit.of}, {@link VarkaHostIsa}), never here. {@code VarkaSessionEmit}
 * lists the others that a session sets, by a configuration or by its host. Every field besides
 * those is set by a suite, a fuzz iteration or a benchmark arm through a test hook, and no
 * configuration reaches it. The distinction decides what the bytes oracle has to pin: the
 * emissions a user can select are pinned per value in {@code emitted_bytes.json}'s
 * {@code option_arms}, and the test-only ones are covered by the defaults, with
 * {@code VarkaEmittedBytesSuite}'s opt-in audit recording which of them move bytes at all.
 * A field that gains a configuration has to gain a pinned arm with it;
 * {@link #exactRefusalStatus} has none yet.
 *
 * <p><b>Two fields exist to break the emitter.</b> {@link #misdescribeAdd} and
 * {@link #misdescribeWordLiveness} feed it a wrong descriptor and an inverted liveness verdict
 * so that its own self-checks can be shown to fire; emission under the second of them raises
 * rather than producing a class, which is the point of it.
 *
 * <p><b>The options as a set are {@link VarkaEmitOption#TABLE}.</b> It lists every option once, in
 * declaration order, with why it exists - a reference form, a winner that depends on the machine,
 * a size knob, a priced check or a fault injector - and {@link #canonical()}, the bytes suite's
 * inventory, the IR fuzzer's draws and {@code VarkaEmitDump}'s parser all read it (VARKA-248).
 * {@link #DEFAULTS} is written out instead, and a suite checks it against the table.
 *
 * <p><b>Defaults hash to what they always hashed.</b> {@link VarkaShapeCacheImpl#shapeHash}
 * renders these into the hash only when they differ from {@link #DEFAULTS}, so production hashes,
 * class names and telemetry are unchanged bit for bit and only the variants a suite asks for get
 * their own identity. They have to reach the hash at all because the cache's execution side table
 * is keyed on the hash alone while the map is keyed on the full key - options in one but not the
 * other would merge two variants' execution identities.
 *
 * @param groupBudget the most vector ops one emitted loop method may carry; see
 *                    {@link VarkaEmitBudget#GROUP_BUDGET} for the measured reason it is 16, and
 *                    for the retuning question the parity benchmark prices by varying it.
 * @param fusedCeiling the most vector ops one emitted loop method may carry when the outputs
 *                     in it share a civil-from-days prefix: an output joins a
 *                     group past {@link #groupBudget} only when doing so lets it skip a prefix
 *                     the group already computes, and never past this. See
 *                     {@link VarkaEmitBudget#FUSED_CEILING} for the ladder that set it.
 * @param cse whether shared subtrees are computed once and reused. Results must not change - CSE
 *            is an optimization, never a semantics change - and the emitter suite pins exactly
 *            that; the parity benchmark uses it to price CSE itself. A widening product's two
 *            words are one network by construction ({@code Analysis.sharedWords}), so the
 *            reference arm still shares that network, and only the rest of the tree is
 *            re-emitted.
 * @param shareChronoPrefix whether two calendar nodes over the same date compute the
 * civil-from-days decomposition once between them rather than once each. Like {@link #cse} it is an
 * optimization and never a
 *                          semantics change, and it is pinned the same way; unlike CSE it shares
 *                          <i>inside</i> a node's emitted run rather than between whole nodes,
 *                          which is why the emitter needs a separate notion of a fragment for
 *                          it. See {@code Slots.FragmentKey}.
 * @param denseValidityOnce whether a dense batch's value outputs have their validity bits set
 *        once by the driver rather than OR-ed in per lane group by the loop. On a
 * dense batch the dispatcher has proven every referenced input null-free and the dense invariant
 * makes every value output valid on every row, so the loop's per-group call
 *        writes ones over ones. `false` reproduces the older bytes exactly and stays a
 *        reference variant the differential checks against, on {@link FloorMod7}'s precedent.
 * @param elideChronoMonth whether the civil-from-days prefix skips its March-month step in a
 *                         body where no tail reads the month. The year tail is the
 *                         one of the four fields that does not: it reads the January turn off
 *                         the day of year instead, which is the same test one step earlier in
 *                         the chain. Like {@link #cse} it is an optimization and never a
 *                         semantics change - the step it removes is dead work where it is
 *                         removed - and it is a switch only so the A/B stays re-runnable.
 * @param neriSchneiderMonth whether the month index and the day of month come out of one
 *        affine numerator (Neri-Schneider 2022) or from the magic multiply plus
 *        forward month-start this project shipped first. The two compute the same fields on
 *        two different month axes - March = 3 against March = 0 - and are differentially
 *        checked against each other, so the older one stays a live reference variant rather
 *        than dead code, on {@link FloorMod7}'s precedent.
 * @param julianMap whether the civil-from-days prefix takes the year of era through Ben Joffe's
 *        Julian map - the day of era scaled by four, one division by 146097 for the
 *        century, four added back per century, and one division by 1461 for the year, whose
 *        remainder is the day of year with the leap day right by construction - or through the
 *        century-then-year split this project shipped first, with its leap-day underflow
 *        correction. Same fields either way, differentially checked against each other, so the
 *        older form stays a live reference variant, on {@link FloorMod7}'s precedent.
 * @param shareWholeNodes whether an output that reuses whole nodes the group already computes
 *        may join it past {@link #groupBudget}, the way one reusing a civil-from-days prefix
 *        already may. {@code groupBudget} bounds the *method*, while the marginal cost
 *        it is compared against already excludes nodes the group holds - so two outputs over a
 *        shared chain are rejected for a method of 20 nodes although splitting them costs 28
 *        nodes of work. The reuse is the same kind clause 2 was written for: joining lets the
 * output skip work the group does anyway, which is less work rather than a trade. Off until a
 * measurement chooses it.
 * @param guardUnderArm whether a batch-condemning guard on a node under a {@code CASE}/{@code IF}
 *        arm is qualified by that arm's condition, so a lane the condition sends to
 *        the other arm cannot decline the batch. A vector body computes both arms, and a guard
 *        condemns rather than producing a value the blend can discard, so without this a row the
 *        query never uses declines the batch it is in. Off, the guard condemns from the untaken
 *        arm as it did before arm qualification - the reference variant the A/B prices against, on
 *        {@link FloorMod7}'s precedent. It qualifies by the OR of the arm chains the node's uses
 *        sit under, and not where a use sits under no arm; see {@code Analysis.armChains}.
 * @param guardDayProducers whether a {@code date_add}/{@code date_sub} whose offset is a column,
 *        and whose result a calendar node reads, carries a per-lane check on that result against
 *        the range the civil-from-days lowering is exact over, declining the batch to
 *        the row engine when a lane leaves it. The compiler bounds every other day producer at
 *        compile time; this is the shape it cannot, so the check is at run time and at the
 * producer rather than at each extraction (rather than at each extraction, as an earlier design
 * did). Off, such a shape keeps its previous bytes exactly and such a lane is computed wrongly
 *        rather than declined - a reference variant for the A/B that priced the guard, on
 *        {@link FloorMod7}'s precedent. This does <em>not</em> reach the month-count guard on an
 *        {@code add_months} / {@code date + INTERVAL n MONTH} column month count: that one is
 *        checked on the count itself rather than on a result, it guards the node's own magic
 *        multiply rather than a consumer's lowering, and the compiler's {@code dayRange} bounds
 * such a count on the strength of it firing - so it is unconditional, like {@code make_date}. (The
 * minus spelling declines at compile time, so no kernel exists
 *        for either setting to gate.)
 * @param validityByWord whether a destination bitmap's validity is accumulated in a register
 *        and stored a whole 64-bit word at a time, instead of read-modify-written once per lane
 *        group. The read is what goes: {@code orValidityBitsAt*} loads the group's
 *        bytes, ORs and stores them back, and at four lanes a group is half a byte, so two
 * consecutive groups rewrite the same byte and serialise on it - the regime where the helper choice
 * inverts inside. Sound only because the destination is a
 *        bitmap the evaluator allocated: {@code VarkaKernelEvaluatorSuite} pins that an Arrow
 *        validity buffer owns whole 64-bit words at every length, the driver zeroes exactly the
 *        outputs this writes, and {@code groupOutputs} gives each output one writer. Applies to
 *        a loop body at a baked lane count that divides 64; the epilogue's partial group keeps
 * the read-modify-write, once per batch. Off is the per-group form - a live reference variant on
 * {@link FloorMod7} 's precedent, and the arm
 *        the A/B that prices this measures against.
 *
 *        <p>Two other options go inert under it and say so in their own text: with no helper
 *        call there is nothing for {@link #validityByWidth} to name and nothing for
 *        {@link #validityOrFirst} to order, for the outputs it writes.
 * @param validityByWidth whether a whole lane group's validity is read and written through the
 *        helper named for the emission's lane count - {@code orValidityBitsAt16} and its
 *        siblings, each with the general form's four-arm switch already resolved - and the
 *        concrete {@code VectorSpecies} constant baked in beside it. The general pair
 *        takes the lane count as an argument, so it carries a switch the caller cannot fold; at
 *        212 bytes the writer does not inline inside a fused loop, and one refused call costs
 *        1.87 to 3.24 ns per lane group at any width. Off, the emitter reads
 * {@code SPECIES_PREFERRED} at run time and calls the general pair - a live reference variant, on
 * {@link FloorMod7} 's precedent, and the
 *        arm the A/B that priced this measures against.
 * @param validityOrFirst whether a value root's validity OR is emitted <i>before</i> its vector
 *        computation, wherever its word is already known - an input word in the masked body,
 *        the constant in the dense one - rather than after the store (see second half).
 *        Same bytes, different order; what it changes is where C2's parser meets the call.
 *        Emitted last, after the body's Vector API intrinsics, the OR helper was refused with
 *        {@code NodeCountInliningCutoff} in every arm - a develop-only limit of 18000 nodes on
 *        the <i>caller</i>, which no size of callee can satisfy - and ran as a real call in the
 *        hot loop. Emitted first, it inlines. Off reproduces the after-the-store order, the
 *        reference variant for the A/B that priced this, on {@link FloorMod7}'s precedent.
 * @param validityByBitmap whether a value root whose validity word is a pure AND/OR over input
 *        bitmaps has that bitmap written once per batch by the masked driver - a copy, an AND
 *        or an OR of whole input bitmaps, through {@code VarkaVectorSupport}'s column-taking
 *        entry points - instead of ORed in per lane group by the loop. With the write
 *        gone, a word no consumer left in the method reads is not computed either: no input
 *        word stored, no own word ANDed, and no null-state prologue for an input whose word is
 *        dead, so a masked method whose every word is dead is the dense method's bytes. What
 *        stays per group is what is not a function of input bitmaps - a {@code Cond} root's
 * selection, an {@code IfElse} 's blend, {@code make_date} 's validity test - and what still reads
 * a word: the range guards, the pick's null substitution, every condition. On, from the measurement
 * in VARKA-70.md 9: every served row
 *        faster at both widths, the four-field shape by 1.59x at AVX-512 and 1.89x at 128-bit,
 *        where it lands on its dense twin. One row reads past its dense twin by more than run
 *        noise - {@code next_day} with a weekday column at 128-bit - on loop bytecode the tests
 *        prove identical; it is an open harness question in the milestone's debt register, not
 *        a property of the lowering. Off reproduces the per-group bytes exactly and stays a
 *        reference variant the differential checks against, on {@link FloorMod7}'s precedent.
 * @param checkIntOverflow whether an int arithmetic node in Spark's ANSI or TRY evaluation
 *        mode emits its overflow check. On is the only correct setting for those
 *        modes: with it off the node emits as though it were `LEGACY`, wrapping silently,
 *        which is a wrong answer rather than a slower one. It exists so the A/B can price the
 * check against the arithmetic it protects, exactly as {@link #guardDayProducers} prices the
 * producer range guard, and the differential runs it only as that variant.
 *        A `WRAP` node is unaffected either way - it has no check to skip.
 * @param lanesOverride the lane count to emit for, or 0 to emit for the JVM's own
 *        {@code IntVector.SPECIES_PREFERRED} - which is what production always does, so
 *        {@link #DEFAULTS} renders empty and production hashes do not move. It exists because
 *        one JVM has one preferred width and {@link #validityByWidth} has an arm per width: the
 *        suite drives 2, 4, 8 and 16 lanes, and a width with no specialised sibling, from a
 *        single run. A non-zero value must be a power of two; the emitted class carries the
 *        matching species, so it computes the right answers at that width wherever it runs,
 *        slowly if the hardware is narrower. A count other than the JVM's preferred one gets no
 *        kernel warm-up verdict, because the template warm-up compiles the Vector API's shared
 *        templates for the preferred species only: a warmed kernel at another count boxes every
 *        vector it makes and is released at the warm-up's deadline, its batches on Spark's row
 *        path until then. The override is for answer checks, so a test that asserts on compiled
 *        behaviour cancels under it, as {@code VarkaKernelWarmupSuite} does.
 * @param truncDate which lowering {@code trunc(date, ...)} uses at the {@code YEAR} and
 *        {@code QUARTER} levels: {@link TruncDateForm#SUBTRACT} takes the day of year
 *        off the date ({@code d - dayofyear + start}), {@link TruncDateForm#RECOMPOSE} rebuilds
 *        the period's first day from the year and month through {@code emitDaysFromCivil}. Same
 *        dates either way, differentially checked against each other, and {@code MONTH} follows
 *        the switch too so the recomposition has a third shape to agree on; whichever is not
 *        the default stays a live reference variant, on {@link FloorMod7}'s precedent.
 * @param floorMod7 which lowering {@code dayofweek}/{@code weekday} use for their mod-7. A session
 *        replaces the default by its host's form, {@link #hostFloorMod7}.
 * @param division which lowering the calendar prefix's constant divisions use. See
 *        {@link Division}. A width with no double species to convert through - a single int
 *        lane, whose double half would have none - ignores anything but
 *        {@link Division#MAGIC}, so this widens what may be asked for without widening what is
 *        answered.
 * @param useAVX the {@code -XX:UseAVX} level this emission targets, or
 *        {@link #USE_AVX_UNKNOWN} for no level at all, which is what it defaults to. It
 *        changes emitted bytes - the long-to-double converts the 64-bit division uses do not
 *        intrinsify under {@code -XX:UseAVX=2}, so a host at that level has a second lowering
 *        available - and it is therefore part of the shape key like every other component
 *        here.
 *
 *        <p><b>The default is deliberately not the host's own level</b>, although
 *        {@link #HOST_USE_AVX} reads it: a default that varies by host makes everything built
 *        on it vary too. `canonical()` renders the empty string for the defaults, so the
 *        committed shape hashes and the committed emitted bytes would each describe one machine
 *        and fail on another. A fixed default keeps one shape one class name across executors,
 *        which is what the hash promises, and leaves the level an explicit request - which a
 *        test and a benchmark make, and which the session makes from the driver's JVM by
 *        default ({@code spark.sql.codegen.varka.emit.useAVX=-2}, {@link VarkaHostIsa}), once
 *        per plan, so the record the executors receive already names it (VARKA-538).
 * @param misdescribeAdd emits {@code AddDays} against a deliberately wrong descriptor (an unerased
 *                       {@code IntVector} parameter instead of {@code Vector}). The class still
 *                       passes bytecode verification - member resolution happens at link time - so
 *                       the failure surfaces on first execution as a {@code NoSuchMethodError}
 *                       naming {@code IntVector.add}. The suite pins that, so a future descriptor
 *                       regression is diagnosable from the error alone.
 * @param misdescribeWordLiveness inverts the word-liveness verdict on every word: what
 *        the rule declares dead is treated as live and stored, what it declares live is treated
 *        as dead and never stored. A pure fault injector for the two halves of the emitter's own
 *        invariant - a word stored but never loaded fails at the end of the body, a word loaded
 *        but never stored fails at the load - so a test can prove both are armed rather than
 *        assume it. Meaningful only with {@link #validityByBitmap} on; off, every word is live
 *        already and the inversion has nothing to invert.
 * @param mulHiDivide whether an int-lane {@code ConstDivide} takes the multiply-high form
 *        through 64-bit lanes (VARKA-149): each int half widened with {@code I2L}, multiplied
 *        by Granlund and Montgomery's magic, shifted, narrowed with {@code L2I}. On, which is
 *        the default and what ships; off is the conversion through double lanes, kept as the
 *        reference arm. The long lane is unaffected either way.
 * @param narrowHalfSpecies how a {@code NarrowLane} root is stored. Off, the 64-bit result is
 *        converted with {@code L2I} into the int species of the lane's own width, whose low half
 *        holds the values, and stored under an int mask of that half - one species per element
 *        type in the class, at the price of a masked store whose bounds branch C2 keeps inside
 *        the loop and does not unroll past. On, the conversion targets the int species of half
 *        the width - as many int lanes as the lane has long lanes - and the dense body stores it
 *        whole, the epilogue under its remainder mask; a second {@code IntVector} species,
 *        which {@code VARKA-28.md} 2.2 warns makes the shared templates bimorphic. Honoured
 *        only at a baked lane count, since the half of the preferred species has no named
 *        constant; at count 0 the store is the masked form either way. The A/B is
 *        {@code VARKA-156.md}'s.
 * @param narrowLanes how the emitter names the lane of a tree whose every value is narrow - a
 *        {@code TINYINT} or {@code SMALLINT} column and the narrow nodes over it. On, which is
 *        the default, the kernel is driven at the narrow lane and computes in 8- or 16-bit
 *        species; off, the values are widened once at their loads and the kernel is driven at
 *        the int lane as every int kernel is ({@code VARKA-329.md} 2.1). The tree means the same
 *        in both, so the two are each other's reference and the model's draws do not depend on
 *        it. The native arm is the default because it is faster on every measured all-narrow
 *        shape, 2x to 16x by the width (9.5, 9.6); a kernel that also holds an int value runs at
 *        the int lane under either, and the widened arm stays the losing arm the matrix runs.
 * @param methodByteBudget the bytecode length every emitted method is held to, by default
 *        {@code VarkaEmitBudget.HUGE_METHOD_LIMIT}, the length past which HotSpot never
 *        compiles a method: a group's loop and epilogue methods set up only that group's
 *        outputs and literals ({@code VARKA-87.md} 2.6.2), the epilogue is one method per
 *        group, the built class is measured and a group over the limit is split and the class
 *        built again, and a shape still over a limit when no split is left declines with the
 *        reason ({@link VarkaEmitDeclined}). {@code 0} is the unmeasured form, kept as the
 *        reference the differential tests and {@code VarkaMethodSizeBenchmark}'s first arm
 *        measure against: weight groups the loop, one epilogue holds every output, nothing is
 *        measured. A small value is how a test sees a regroup or a decline on a shape of a few
 *        outputs. Fuzzed at 0 and at the default.
 * @param rangeSets whether the compiler lowers a disjunction of ranges over one int or date
 *        column to one {@link VarkaCondNodes.InRanges} node ({@code VARKA-172.md} 9.2), on by
 *        default. Off, such a disjunction compiles as the comparisons it is written as, which
 *        is the arm the split below is measured on. Read by the compiler, not by the emitter.
 * @param splitConditions whether a filter predicate that no single method can hold is split
 *        across several selection outputs rather than declined ({@code VARKA-172.md} 3.1):
 *        its conjuncts are split into several conjunction roots, a conjunct too large alone into
 *        partial disjunctions when it is an {@code OR}, and the filter combines the outputs'
 *        bitmaps. On by default, since measured ({@code VARKA-172.md} 9.7 and 9.8); off is
 *        the form before it, where such a predicate declines. Read by the compiler, not by the
 *        emitter.
 * @param materializeChronoPrefix whether a civil-from-days prefix that outputs in two or more
 *        loop-method groups decompose is computed once per batch, by the first of those groups,
 *        into a scratch region the caller passes to {@code run}, and loaded by the later groups
 *        in place of the prefix (VARKA-198). On by default since its measurement
 *        ({@code VARKA-198.md} 10): off, every group recomputes it.
 * @param groupLocalSlots whether a group's loop and epilogue methods plan their frames over the
 *        nodes they emit alone ({@code VARKA-191.md} 3.1). Off, every method's frame is
 *        planned over the whole kernel - a slot per distinct node, kernel-wide - so a method
 *        serving four outputs of a four-hundred-output kernel carries ten thousand locals, its
 *        planning walks the kernel, and the class-file stack maps grow with the frames. On, a
 *        method's frame holds its own nodes' slots: a one-group kernel emits the same bytes
 *        either way, a several-group one the same operations with smaller frames. Like
 *        {@link #cse} it changes no result. Only a group's methods under the byte budget have
 *        frames of their own to plan, so with {@link #methodByteBudget} 0 it changes nothing. On
 *        by default since measured: a four-hundred-output emission in 30.5 ms where it took 107
 *        ({@code VARKA-191.md} 9); off is the form before it, kept as the reference variant.
 * @param callSiteBudget the most Vector API call sites one emitted group method - a loop
 *        method or its epilogue - may carry, by default {@code VarkaEmitBudget.CALL_SITE_BUDGET},
 *        the count past which C1 refuses such a method and it runs interpreted until C2
 *        compiles it ({@code VARKA-209.md} 10.1). Read off the built class beside the bytes,
 *        under the byte budget only: a wide group with a method over it is split as one over
 *        the byte budget is, a narrow group over it stands unless the prediction widened it
 *        ({@link #groupBudgetUnderPrediction}), and the budget is dropped for a class its splits
 *        would make decline, so it never costs a kernel. Where the prediction bounds groups, the
 *        grouping that drops it is bounded at the fused ceiling, so the drop closes no group the
 *        budget of sixteen would. {@code 0} is off, the
 *        arm the cliff's probe and the ladders measure the budget against; a small value is how
 *        a test sees the split on a shape of a few outputs.
 * @param heavyGroupOutputs the most outputs a group may hold and still keep a method over
 *        {@link #callSiteBudget}, by default {@code VarkaEmitBudget.HEAVY_GROUP_OUTPUTS}:
 *        the budget splits a group only while it holds more outputs than this, since a group of
 *        fewer is one of heavy outputs that no split brings under C1 and that pays a method per
 *        output for good if split (see the constant). {@code 0} and {@code 1} alike split every
 *        group over the budget down to single outputs, the arm the exemption is measured
 *        against.
 * @param predictGrouping whether the first grouping also closes a group where the emit cost model
 *        ({@code VarkaEmitCost}) predicts that adding the next output would put one of the group's
 *        methods over {@link #methodByteBudget}, or, for a group of more than {@link
 *        #heavyGroupOutputs} outputs, over {@link #callSiteBudget} - so a group the measurement
 *        would split is split before the class is built, and the common case builds once. With
 *        {@link #groupBudgetUnderPrediction} on, the weights still close groups as before and the
 *        prediction only adds closes; off, the default (VARKA-254), the prediction bounds a
 *        group in the group budget's place where it can, so it can also widen one. The measurement
 *        of the built class stays the last word. On by default, under the plan
 *        ({@link #planSize}), whose margins it closes groups with: planned, the families it
 *        regroups ran within the control's spread of the weights' on a runner and on the laptop,
 *        where the prediction without the margins filled a method of sixty-four cheap tails to the
 *        budget and ran thirteen times slower on the runner ({@code VARKA-236.md} 9.3); off is the
 *        weights alone, kept as the reference arm. With {@link #methodByteBudget} 0 it changes
 *        nothing ({@code VARKA-199.md}).
 * @param driverOutputTable whether the driver's per-output work - each output's validity
 *        zeroed, filled or written by the bitmap pass, and the all-null shortcut's test - is one
 *        call reading a table baked into the class, rather than unrolled once per output. Unrolled
 *        it is about forty bytes an output, which made the driver, the one method no regroup
 *        shrinks, the cap on a kernel's width; as a table the driver grows with the groups alone.
 *        Changes no result and no loop or epilogue method. On by default since measured, when it
 *        also ran faster ({@code VARKA-190.md} 10); off is the unrolled form, kept as the
 *        reference the differential tests and {@code VarkaWideKernelBenchmark} compare against.
 * @param exactGrouping whether the first grouping is the best partition of the outputs in their
 *        order rather than the greedy walk's: of the partitions whose every group the greedy
 *        rule admits, the one with the fewest ops, then the fewest loop methods. The rule is the
 *        same - the weights' clauses, and the prediction under {@link #predictGrouping} -
 *        so every group it forms is one the greedy walk could have formed, and where the greedy
 *        partition is already the best it is the partition chosen. What it changes is where the
 *        greedy walk strands a cheap output that shares nothing in a loop method of its own
 *        ({@code VARKA-200.md} 2). The measurement of the built class stays the last word,
 *        and a class the exact grouping would make decline is built again greedily, keeping
 *        {@link #predictGrouping}. On by default since measured, when the mixed family ran 5 to
 *        13 percent faster a row and emitted faster too ({@code VARKA-200.md} 8.2); off is
 *        the greedy walk, kept as the reference the suites and the benchmark compare against.
 * @param splitDriver whether a driver over the byte budget moves its calls to the groups into
 *        sub-driver methods, {@code stageDense<k>} and {@code stageMasked<k>}, each calling a run
 *        of consecutive groups' loop and epilogue methods, so the driver calls the stages and no
 *        longer grows with the groups. Only the driver from a table ({@link #driverOutputTable})
 *        splits: the unrolled driver grows with the outputs, which no stage takes from it. The
 *        split is decided by measurement - a class whose only methods over the budget are its
 *        drivers is built again with stages sized from the driver's measured bytes - so a class
 *        whose drivers fit is the same class, byte for byte. On by default beside
 *        {@link #severalKernels}, on the owner's decision (VARKA-190): past the driver's
 *        ceiling one class with stages plans in one emission and keeps every output's sharing,
 *        where several kernels search for their split and recompute what they share
 *        ({@code VARKA-190.md} 11.5). Off is the driver that declines past its ceiling, kept
 *        as the reference the suites and the benchmark compare against.
 * @param severalKernels whether the compiler serves a projection past what one kernel holds with
 *        several: the entries one kernel sets aside only for its own sake - the suffix a
 *        class-wide decline, such as a driver over the byte budget, demotes, and an entry that
 *        fits alone but not beside the rest, as past {@code MAX_INPUTS} columns - are compiled
 *        into a further kernel, and so on, and the evaluator runs the kernels in turn over each
 *        batch. A compiler option, like {@code rangeSets}: no kernel's bytes change, only how
 *        many a projection has. On by default beside {@link #splitDriver}, which serves the
 *        driver's ceiling first, so several kernels serve only what one kernel cannot: more than
 *        {@code MAX_INPUTS} columns, or a class over the class-file caps
 *        ({@code VARKA-190.md} 11.5). Off is one kernel per projection, whose set-aside
 *        entries are residual, kept as the reference.
 * @param elideUnreadLocals whether a loop or epilogue body builds only the reference locals it
 *        reads (VARKA-239): an output's validity segment only where the body writes that validity,
 *        an input's data segment only where it reads the column's values, a materialized prefix's
 *        vectors only where its tails read them, and the epilogue's mask only where something
 *        loads or stores under it. On by default since a runner measured it: the masked ladder
 *        at 400 entries runs 7.4% faster, and nothing slower ({@code VARKA-239.md} 9.2).
 *        Off is the body that builds them all, kept as the reference the suites and the
 *        benchmark compare against.
 * @param planSize whether a kernel's size is planned before its first build (VARKA-239's
 *        successor, VARKA-236): the driver is built alone first, so a driver past the byte budget
 *        is split into stages in the first build under {@link #splitDriver}, or declines before
 *        any build without it, naming the largest prefix of the outputs one class serves for the
 *        compiler to cut at; and the prediction closes a group at the budgets less the fit's
 *        margins ({@code VarkaEmitCostTable}), so that the class the first build makes is the one
 *        kept. The measurement still has the last word: a method measured over a limit is
 *        corrected by today's reaction, and anything left runs the size loop as the last resort.
 *        On by default: on a runner the plan built the split driver in half the loop's two
 *        builds' time and several kernels in one build a kernel, and both forms planned ran as
 *        fast as the loop's classes ({@code VARKA-236.md} 9.3); off is the loop that reacts to
 *        each measurement in turn, kept as the reference.
 * @param misdescribeDriverBytes a fault injector for the plan, like the two {@code misdescribe}
 *        switches: bytes taken off what the drivers built alone measure, so a test can make the
 *        plan admit a driver the build then finds over, and watch the correction. Zero in
 *        production; rides the shape key like every option, so a mispredicted plan's classes and
 *        declines are never served to an emission that did not ask for it.
 * @param forceResidualAt a fault injector for the compiler (VARKA-296): 0 is off, {@code k + 1}
 *        makes the projection entry at position {@code k} decline, after it compiled, through the
 *        branch an over-budget entry takes, as if it could not fuse. It changes which entries a
 *        kernel computes and never how a kernel is emitted, and it rides the shape key, so a forced
 *        projection's kernel is cached under its own identity. Zero in production.
 * @param misdescribeRollback a fault injector for the table rollback a declining entry runs, so
 *        the forced-decline check can show that it sees a wrong rollback: 1 keeps the declined
 *        entry's inputs, 2 keeps its bounds, 3 truncates the inputs one entry too far; any other
 *        value is the exact rollback. Zero in production.
 * @param exactRefusalStatus whether a loop or epilogue method gives each refusal reason its own
 *        guard mask (VARKA-304), so that a declined batch's status names exactly the reasons that
 *        fired. Off, a method folds every guard into one mask and a declined batch reports every
 *        reason the method holds, which is exact for a method of one reason and a candidate set
 *        for the quarter of guarded methods that hold more; one mask keeps the loop's register
 *        pressure what it was. A diagnostic: it never changes an answer or whether a batch
 *        declines.
 * @param groupBudgetUnderPrediction whether {@link #groupBudget} bounds a group while the cost
 *        model's prediction runs with the plan's margins and a call-site budget (VARKA-254). Off
 *        by default: the first rule's bound is {@link #fusedCeiling} there, so the prediction and
 *        the measured limits bound the group - only while the model prices it, and with the call
 *        sites of each output the prediction admits past the budget checked whatever the group's
 *        width, since {@link #heavyGroupOutputs}' exemption assumes a narrow heavy group forms
 *        only by sharing a prefix. On is the budget binding everywhere, kept as the reference.
 *        Off is the default: with the recounted weights the budget splits a weekday shape into
 *        five loop methods, which ran 31 to 33% slower than the prediction's two, and those ran
 *        within 3% of the grouping the shape had before the recount; a mixed shape ran 14 and 25%
 *        faster under the prediction at 256 and 128 bits; and the cost audit's corpus takes 39%
 *        fewer loop methods ({@code VARKA-254.md} 9). Outside those conditions the budget binds
 *        either way.
 * @param dropStackMaps a fault injector for the class file (VARKA-315), like the
 *        {@code misdescribe} switches: the class is built without its {@code StackMapTable}, so
 *        every method with a branch fails verification with "Expecting a stackmap frame at branch
 *        target", the failure a stack-map bug in the emitter would give. What a reproduction
 *        file's test plants for a class that fails to verify. False in production.
 * @param misdescribeDataBytes a fault injector for the kernel's mappings (VARKA-315): bytes added
 *        to {@code dataBytes}, the nominal size every input, output and scratch segment of a body
 *        is mapped at. Positive maps past a buffer, which the memory sanitizer reports and nothing
 *        reads without it; negative maps short, and the vector loop's last load throws
 *        {@code IndexOutOfBoundsException} inside the kernel. What a reproduction file's tests
 *        plant for a sanitizer violation and for a run-time exception in a kernel. Zero in
 *        production.
 * @param fromLongMasks whether the masked body hands {@code VectorMask.fromLong} its words as they
 *        are, rather than ANDed with {@code VarkaMaskGuard.ones | VarkaMaskGuard.OPEN}
 *        (VARKA-491). JDK 25's C2 miscompiles {@code fromLong(s, m.toLong())} on x86 without
 *        AVX-512 mask registers - a select by the result takes its ELSE branch on every true lane
 *        (VARKA-396) - and a masked body's known-true word folds to exactly that when its columns
 *        have no nulls. False, the AND with an all-ones C2 cannot fold where the guard is on and
 *        folds away where it is off, is right on every host and JDK; true is the losing arm, an
 *        AND a site cheaper on x86 below AVX-512, kept for the A/B and for the JDKs that fix the
 *        rule ({@code m10/SCOPE.md} item 114).
 * @param maskFromWord whether every word an emitted kernel turns into a mask is built by the
 *        construction of {@link VarkaMaskFromWord} - a broadcast, an {@code AND} with each lane's
 *        bit and a compare with zero, emitted in the kernel - rather than by
 *        {@code VectorMask.fromLong} (VARKA-375). JDK 25's C2 lowers
 *        {@code fromLong} on aarch64 only with SVE2's bit-permute extension, so on a NEON-only or
 *        SVE1 core it is the Vector API's allocating Java fallback; the construction uses no
 *        mask-from-bits instruction. Under it the masked body's words skip the
 *        {@code VarkaMaskGuard} AND, which guards only {@code fromLong}. False, {@code fromLong},
 *        is the default: it is intrinsic on every host the milestone measures at its default
 *        width; true is the arm for a host without the instruction.
 * @param decimalAbsLanewise whether a long-lane {@code abs}, a decimal's unscaled value's
 *        (VARKA-348 2.6) and a {@code BIGINT}'s alike (VARKA-104), so that the arm moves both, is
 *        the lanewise {@code ABS}, one {@code evpabsq} where x86 has
 *        AVX-512 and the Vector API's allocating Java fallback below it, rather than a compare
 *        with zero, a negation and a blend, which every host makes intrinsic at 256 and 512
 *        bits. False, the blend, is the default; true is the arm, kept to be measured against
 *        the blend on a host with AVX-512. Either gives {@code |u|} for every value within 18
 *        digits ({@code decimal64.smt2}).
 * @param dropDecimalBound a fault injector for the decimal leaf (VARKA-348 3 item 1): the leaf
 *        keeps its high-word check and drops the digit check, so a valid slot outside the
 *        precision is computed on where Spark's reader raises, and a rescale of it can wrap.
 *        What the slot table plants to show it catches a leaf that misses its bound. A 128-bit
 *        column's word pair, whose check is the digit check alone, checks nothing under it.
 *        False in production.
 * @param decimalStore how a {@code WidenDecimal} or {@code InterleaveDecimal} root interleaves
 *        its words into Arrow's sixteen-byte decimal slots (VARKA-157 2.2): see
 *        {@link DecimalStore}. No other root reads it, so every shape without a decimal output
 *        emits the same bytes under either value.
 * @param wideConversionForm the form of {@code L2D}, and of {@code D2L} and {@code F2L}, where
 *        {@link #convertsFallBack()} holds: see {@link WideConversionForm}. {@code AUTO} is the
 *        default (VARKA-796): {@code SCALAR} at exactly two baked long lanes, where the truncated
 *        magic runs as the Vector API's Java loop, and {@code MAGIC} otherwise. {@code MAGIC}
 *        (row 343, rule 4.4: the truncated magic {@code D2L} measures 1.7 times the assembly at
 *        256 bits on the EPYC 7763) holds only inside {@code |v| <= 2^51}, under a guard that
 *        declines a batch past it. {@code SCALAR} is whole-range, a cast a lane for {@code D2L}
 *        and {@code F2L}, and the XOR split's form for {@code L2D}, so a
 *        {@code CAST(l AS DOUBLE)} result under it is the XOR split's. A {@code D2L} or
 *        {@code F2L} that takes the scalar lanes is admitted at the unknown level too.
 * @param roundToOddByShifts how {@code L2F}'s form where {@link #convertsFallBack()} holds takes
 *        its sign and picks its arm ({@code VarkaConversionLowering}, VARKA-583). False, the
 *        default, by a logical shift and a negation for the sign and a subtraction, a shift and
 *        a decrement for the arm; true, the arm kept to be measured against it, by part 343b1's
 *        arithmetic shift, which AVX2 has no 64-bit instruction for, and its four steps. Both
 *        give {@code (float) v} ({@code round_to_odd.smt2}). No other shape reads it.
 * @param narrowConversionForm the form of {@code L2F} where {@link #convertsFallBack()} holds:
 *        see {@link NarrowConversionForm}. {@code roundToOddByShifts} picks the steps of its
 *        rounding to odd wherever that form is emitted. No other shape reads it.
 * @param mathUlpContract whether a math function may take the Vector API's library operator,
 *        within its contracted bound of Spark's answer, where its binding on this host has a
 *        contract entry ({@code spark.sql.codegen.varka.math.ulpContract.enabled},
 *        {@code VARKA-345.md} 2.5 and 2.6). False, the default, keeps every math function bit
 *        for bit Spark's. Read by the compiler when it chooses a math node's form, never by a
 *        kernel; no math node is built yet, so neither value moves a byte.
 * @param narrowGroupStore how a narrow root of a kernel driven at the int lane stores when its
 *        species reaches past one int lane group - a byte at four int lanes stores an eight-lane
 *        species, two groups' rows. {@link NarrowGroupStore#MASKED}, the default, stores each
 *        group under the mask of its own lanes; x86 without AVX-512BW has no predicated subword
 *        store, so C2 leaves that store as the Vector API's Java loop, which allocates
 *        ({@code VARKA-603.md} 0). {@link NarrowGroupStore#COMBINED} converts each group's
 *        {@code I2B} or {@code I2S} at its own part, ORs it into an accumulator and stores the
 *        accumulator whole once every {@code parts} groups, at the run's first row; both answer
 *        every row, and the epilogue stores its rows one at a time under either (VARKA-550).
 *        Which is faster on a host where both lower is a measurement's, so the losing form stays
 *        the reference the differential checks against. It also sizes the loop's iteration: under
 *        {@code COMBINED} the group count counts the narrow roots stored as well as the narrow
 *        values loaded, since a store's parts, unlike a load's, need not be counted by any input
 *        (a {@code CAST(i AS TINYINT)} reads no narrow value at all).
 * @param decimalRemainderTwoLane whether a kernel at two long lanes whose every output is the
 *        remainder of two 128-bit decimal columns ({@code x % y}, {@code mod}, {@code pmod},
 *        {@code try_mod}) writes them by {@code VarkaDecimalRemainderOps.column}, split F behind a
 *        64-row transpose, outside the lane-group loop (VARKA-604), where the remainder otherwise
 *        declines on x86 ({@code VARKA-577.md} 7.4): the lane form's masks and rearranges run as
 *        the Vector API's Java fallback there. False, the default: the owner's answer to 7.4 made
 *        the form opt-in, since a loop of its kind kept 16 bytes a row after other vector code in
 *        JVMs without the template warm-up. Read by the compiler, which admits such an output
 *        on that host under it, and by the kernel plan and the emitter; at more lanes no byte
 *        moves.
 * @param floatingFault a fault injector for the floating arithmetic (milestone 8 row 504): one
 *        of the plausible wrong lowerings a test asks the compiler and the emitter for, so that
 *        the checks over them can be shown to fail. It travels as an option rather than a
 *        JVM-wide static, so a faulty compile is keyed by its own shape key and no other compile
 *        in the JVM can see it (VARKA-548). {@link FloatingFault#NONE} in production.
 * @param intervalFault the same for the day-time interval lowerings (milestone 8 row 504,
 *        {@code VARKA-103.md} 3.7). {@link IntervalFault#NONE} in production.
 * @param maxChainDepth the deepest op path one output may have, which the emitter's analysis and
 *        the compiler's budget check both refuse past. Zero, the default, is auto: the cap of the
 *        output's tree, {@link VarkaEmitBudget#chainDepthCap} (64 for a tree of the int lane
 *        alone, for a tree of the long lane alone where the long vector is 256 bits or wider,
 *        and for one holding a math port; 32 for a tree of the int and the long lane at that
 *        width, and for one of those two and the double lane at 256 bits; 16 for any other, all of
 *        these at 128 bits included); any other value is the cap on every lane at every width, so
 *        one below 64 lowers a 64 too. A measurement knob (VARKA-620): a benchmark sets it to
 *        price depths past a cap, and no session conf sets it.
 * @param uncountedMainLoop whether the main lane-group loop, and the epilogue loop of a kernel
 *        that converts between lanes or whose narrowing load spans more than one group, step by a
 *        value C2 cannot fold ({@link VarkaLoopStride#one()} times the lane count) rather than by
 *        the bytecode constant, so that C2 does not compile them as counted loops
 *        ({@code VARKA-383.md} 9.5). False,
 *        the default, steps by the constant: C2 then counts the loop and, because its Arrow
 *        accesses carry {@code long} range checks, nests it to eliminate them, adding the nest's
 *        loop predicates under the back edge's state with no per-bytecode trap limit; a profiled
 *        one of them that fails is recompiled and fails again until the method's trap limit, and
 *        the warm-up releases the kernel still allocating. True keeps every range check in the
 *        loop and every answer the same.
 * @param chainCapLongBits the width in bits of the long vector that the auto
 *        {@code maxChainDepth} of a tree of the long lane, alone, beside the int one or beside
 *        the int and the double one, is resolved for ({@link VarkaEmitBudget#longVectorBits}), or
 *        0, the default, for the width this compile emits at. A session names the driver's width
 *        here (sql/core's {@code VarkaSessionEmit}, VARKA-697), so that the plan's compile and an
 *        executor's admit the same trees; the session fills only the auto (0) case, so an explicit
 *        value on either side decides. It changes which trees are admitted and no byte of one that
 *        is.
 * @param decimalLoad how a {@code DecimalColumn} takes its rows' low words out of a lane group's
 *        two vectors of sixteen-byte slots (VARKA-347 2.2): see {@link DecimalLoad}. A 128-bit
 *        column's word pair keeps the {@code rearrange} under every value, so every shape without
 *        a 64-bit decimal column emits the same bytes under each.
 * @param decimalCheckShuffleFree whether a {@code DecimalColumn} checks its high words with no
 *        cross-lane operation (VARKA-347 2.2): a second load of each half eight bytes off lines
 *        every high word up with its own low word, and one compare under a constant lane mask
 *        per half checks them, in place of the odd-lane shuffle or {@code compress} and its
 *        compare. False, the shuffle, is the default; true is the arm kept to be measured
 *        against it. Either declines exactly the batches with a valid slot whose high word is not
 *        its low word's sign.
 * @param decimalIntLane whether a kernel whose every root is a condition over 64-bit decimal
 *        columns of up to 9 digits, with no literal, runs on the int lane, each column read by
 *        its leaf's int arm (VARKA-347 2.3, {@code VarkaDecimalIntArm}): twice the rows a
 *        register for a wider load. False, the long lane, is the default; true is the arm kept
 *        to be measured against it. Both answer every row alike.
 * @param mathPortSinh whether the compiler builds {@code sinh} as its fdlibm port,
 *        {@code VarkaMathPort.sinh}: {@code e_sinh.c}'s sequence as ordinary IR nodes inline in
 *        the kernel, rather than a per-lane {@code Math.sinh} call. Both are {@code Math.sinh}'s
 *        bits wherever the compiler builds the port, JDK 25, where {@code Math.sinh} is
 *        {@code StrictMath}'s fdlibm. Read by the compiler when it builds the node, never by the
 *        emitter, so the two forms are two trees and key apart by construction. False, the
 *        default, the call, until the port measures faster on the EPYC runners; the compiler
 *        keeps the call where the port would box, not fit the budgets, or not be Spark's bits
 *        ({@code VARKA-357.md} 12.3.4). One flag per built port, not a set of functions (the
 *        owner, 22 November 2026).
 * @param mathPortCosh the same for {@code cosh}: {@code VarkaMathPort.cosh}, {@code e_cosh.c}'s
 *        sequence as IR nodes, in place of the per-lane {@code Math.cosh} call.
 * @param mathPortTanh the same for {@code tanh}: {@code VarkaMathPort.tanh}, {@code s_tanh.c}'s
 *        sequence as IR nodes, in place of the per-lane {@code Math.tanh} call. It is
 *        {@code StrictMath.tanh}'s bits in every lane, and {@code Math.tanh}'s only where the
 *        JVM's {@code Math.tanh} is fdlibm, JDK 25 on aarch64: on x86 it is an Intel stub, so
 *        the compiler keeps the call there whatever the flag.
 * @param mathPortExp whether the compiler builds {@code exp} as its fdlibm port,
 *        {@code VarkaMathPort.exp}: {@code e_exp.c}'s sequence as ordinary IR nodes inline in
 *        the kernel, rather than a per-lane {@code StrictMath.exp} call. Both are
 *        {@code StrictMath.exp}'s bits on JDK 25, and the port is closed on any other feature
 *        version ({@code VarkaMathPort.answersSparksCall}); read by the compiler when it builds
 *        the node, never by the emitter. False, the default, the call, until the port measures
 *        faster on the EPYC runners; the compiler keeps the call where the port would box, not
 *        fit the budgets, or not be Spark's bits ({@code VARKA-357.md} 12.3.4).
 * @param mathPortExpm1 the same for {@code expm1}: {@code VarkaMathPort.expm1}, {@code s_expm1.c}'s
 *        sequence as IR nodes, in place of the per-lane {@code StrictMath.expm1} call.
 * @param mathPortLog the same for the {@code StrictMath.log} call: {@code VarkaMathPort.log},
 *        {@code e_log.c}'s sequence as IR nodes, under the log family's domain null. It applies
 *        where {@code logOf} builds the {@code LOG} node, so to {@code ln}, to {@code log2}, to
 *        {@code log(b, x)} and to {@code log(x)} parsed as {@code Logarithm}; the inverse
 *        hyperbolics' logarithms are built elsewhere and are not ported. The port substitutes
 *        the arithmetic, never the null rule.
 * @param mathPortLog10 the same for {@code log10}: {@code VarkaMathPort.log10},
 *        {@code e_log10.c}'s sequence as IR nodes, under the domain null.
 * @param mathPortLog1p the same for {@code log1p}: {@code VarkaMathPort.log1p},
 *        {@code s_log1p.c}'s sequence as IR nodes, under the domain null.
 * @param mathPortPow whether the compiler builds {@code pow} as its fdlibm port,
 *        {@code VarkaMathPort.pow}: {@code e_pow.c}'s common path as ordinary IR nodes inline in
 *        the kernel, with the lanes L19's guard names finished by a per-lane
 *        {@code StrictMath.pow} call ({@code VarkaMathNodes.MathFinish}), rather than a per-lane
 *        {@code StrictMath.pow} call over every lane. Both are {@code StrictMath.pow}'s bits
 *        wherever the compiler builds the port, JDK 25, where the method is fdlibm on every
 *        architecture. Read by the compiler when it builds the node, never by the emitter, so the
 *        two forms are two trees and key apart by construction. False, the default, the call,
 *        until the port measures faster on the EPYC runners; the compiler keeps the call where
 *        the port would box, not fit the budgets, not be Spark's bits, or be known to finish
 *        every lane from an operand literal ({@code VARKA-358.md} 12.3.5). One flag per built
 *        port, not a set of functions (the owner, 22 November 2026).
 * @param mathPortAsin whether the compiler builds {@code asin} as its fdlibm port,
 *        {@code VarkaMathPort.asin}: {@code e_asin.c}'s sequence as ordinary IR nodes inline in
 *        the kernel, the three ranges below 1 through one polynomial pass and the
 *        {@code |x| >= 1} lanes answered in the vector too, rather than a per-lane
 *        {@code Math.asin} call. Both are {@code Math.asin}'s bits wherever the compiler builds
 *        the port, JDK 25, where {@code Math.asin} is fdlibm on every architecture. Read by the
 *        compiler when it builds the node, never by the emitter, so the two forms are two trees
 *        and key apart by construction. True, the default, the port, as {@code VARKA-357.md}
 *        12.6 computes from the EPYC 7763 runs (its verdict of rows 747 to 750); the compiler
 *        keeps the call where the port would box, not fit the budgets, or not be Spark's bits
 *        ({@code VARKA-345.md} 2.1, {@code VARKA-357.md} 12.3.4).
 * @param mathPortAcos whether the compiler builds {@code acos} as its fdlibm port,
 *        {@code VarkaMathPort.acos}: {@code e_acos.c}'s sequence as ordinary IR nodes inline in
 *        the kernel, the three ranges below 1 through one polynomial pass and the
 *        {@code |x| >= 1} lanes answered in the vector too, rather than a per-lane
 *        {@code Math.acos} call. Both are {@code Math.acos}'s bits wherever the compiler builds
 *        the port, JDK 25, where {@code Math.acos} is fdlibm on every architecture. Read by the
 *        compiler when it builds the node, never by the emitter, so the two forms are two trees
 *        and key apart by construction. True, the default, the port, as {@code VARKA-357.md}
 *        12.6 computes from the EPYC 7763 runs (its verdict of rows 747 to 750); the compiler
 *        keeps the call where the port would box, not fit the budgets, or not be Spark's bits
 *        ({@code VARKA-345.md} 2.1, {@code VARKA-357.md} 12.3.4).
 * @param mathPortAtan whether the compiler builds {@code atan} as its fdlibm port,
 *        {@code VarkaMathPort.atan}: {@code s_atan.c}'s sequence as ordinary IR nodes inline in
 *        the kernel, the four ranges above 7/16 through one polynomial pass and the
 *        {@code |x| >= 2^66} lanes answered in the vector too, rather than a per-lane
 *        {@code Math.atan} call. Both are {@code Math.atan}'s bits wherever the compiler builds
 *        the port, JDK 25, where {@code Math.atan} is fdlibm on every architecture. Read by the
 *        compiler when it builds the node, never by the emitter, so the two forms are two trees
 *        and key apart by construction. True, the default, the port, as {@code VARKA-357.md}
 *        12.6 computes from the EPYC 7763 runs (its verdict of rows 747 to 750); the compiler
 *        keeps the call where the port would box, not fit the budgets, or not be Spark's bits
 *        ({@code VARKA-345.md} 2.1, {@code VARKA-357.md} 12.3.4).
 * @param mathPortAtan2 whether the compiler builds {@code atan2} as its fdlibm port,
 *        {@code VarkaMathPort.atan2}: {@code e_atan2.c}'s quadrant logic and its {@code atan} as
 *        ordinary IR nodes inline in the kernel, rather than a per-lane {@code Math.atan2} call
 *        over the operands plus {@code 0.0}. Both are {@code Math.atan2}'s bits wherever the
 *        compiler builds the port, JDK 25, where {@code Math.atan2} is fdlibm on every
 *        architecture. Read by the compiler when it builds the node, never by the emitter, so
 *        the two forms are two trees and key apart by construction. True, the default, the port,
 *        as {@code VARKA-357.md} 12.6 computes from the EPYC 7763 runs (its verdict of rows 747
 *        to 750); the compiler keeps the call where the port would box, not fit the budgets, or
 *        not be Spark's bits ({@code VARKA-345.md} 2.1, {@code VARKA-357.md} 12.3.4).
 * @param mathPortHypot whether the compiler fuses {@code hypot}, as its fdlibm port,
 *        {@code VarkaMathPort.hypot}: {@code e_hypot.c}'s sequence as ordinary IR nodes inline in
 *        the kernel, over the lane {@code SQRT}. {@code hypot} has no per-lane call arm, so the
 *        port is its only form: True, the default, fuses it, as {@code VARKA-357.md} 12.6 reads
 *        the EPYC runs against the row path (row 751); false leaves {@code hypot} to the row
 *        path, as every shape that holds it did before the port. Read by the compiler when it
 *        builds the node, never by the emitter. The compiler declines where the port would box,
 *        not fit the budgets, or not be Spark's bits ({@code JDK 25}, where {@code Math.hypot}
 *        is fdlibm's) ({@code VARKA-345.md} 2.1, {@code VARKA-751.md}).
 * @param mathPortDispatch whether the compiler builds the functions that have a dispatched
 *        form, {@code sinh}, {@code exp}, {@code sin} and {@code cos} today, as it
 *        ({@code VarkaMathPort.sinhDispatched}, {@code expDispatched}, {@code sinCosDispatched}),
 *        whether or not the function's own port flag is on: the port's ordinary body, with no
 *        overflow, window or non-finite path, in every lane, and the library's call over only the
 *        lanes the body does not cover ({@code VarkaMathNodes.MathFinish}), where the blended port
 *        computes every path in every lane. Both answer the call's bits ({@code Math.sinh}'s,
 *        {@code StrictMath.exp}'s, {@code Math.sin}'s and {@code Math.cos}'s) wherever the
 *        compiler builds them, JDK 25. Read by the compiler when it builds the node, never by the
 *        emitter, so the forms are three trees and key apart by construction. False, the default,
 *        until the dispatched form measures faster on the EPYC runners ({@code VARKA-760.md}).
 *        {@code atan2} has one too (VARKA-784e, {@code VarkaMathPort.atan2Dispatched}): its
 *        general path in every lane and {@code Math.atan2} over the zero, infinite and NaN lanes
 *        only, kept off where an operand literal is one of those.
 * @param decimalWideMulLow how a {@code WideMul}'s low word is lowered ({@code VARKA-361.md}
 *        2.1): {@link DecimalWideMulLow#LIMBS}, the default, from the limb network's own
 *        products, {@code (u << 32) | (p0 & M)}, every multiply a {@code vpmuludq} on x86;
 *        {@link DecimalWideMulLow#MULVL} as one wrapping long multiply of the operands, one
 *        {@code evpmullq} with AVX-512DQ and C2's emulation without it. Both give the same word;
 *        which is faster is the spike's runner reading, so the losing form stays behind the
 *        option. The high word is the network's under either, and a {@code PairMul}'s words are
 *        its own under either, since the option's subject is {@code WideMul} alone.
 * @param decimalSignWord how the sign word {@code x >> 63} of a 64 by 64 product's correction is
 *        made ({@code VARKA-361.md} 2.1): {@link DecimalSignWord#ASHR}, the default, the
 *        arithmetic shift, a five-instruction emulation on AVX2; {@link DecimalSignWord#NEG_LSHR}
 *        a logical shift and a subtraction from zero, two instructions everywhere; and
 *        {@link DecimalSignWord#BLEND}, a compare against zero and a choice, a mask, which falls
 *        back to the Java loop at two lanes on x86 and so can never be the default. Every word
 *        {@code VarkaDecimalLowering.productWord} builds reads it, a {@code PairMul} form N's
 *        words included; form C builds its own sign words, which row 362's {@code decimalWideSign}
 *        owns. The compiler's own sign extension is not under it, since the compiler reads no
 *        emit option.
 * @param stripCalls whether a dense loop body that holds per-lane library calls
 *        ({@link VarkaVectorIR.MathFn#laneCall}) runs its rows in chunks and, per chunk, writes
 *        each call's operand vector to scratch, runs a scalar loop of the call over the rows, and
 *        loads the results back as vectors, so the vector loop carries no lane extraction or
 *        insertion ({@code VARKA-784.md} 3.1). True, the default (VARKA-784c: the committed EPYC
 *        7763 and 9V45 runs of {@code VarkaHaversineBenchmark} read the strip fastest at 256 and
 *        512 bits), takes it; false keeps the unrolled per-lane form of
 *        {@code VarkaVectorWalk.emitMathLaneCall}, the reference the strip is checked against;
 *        the bits are the same. No session configuration sets it: the lane form is reachable
 *        through this option alone, in tests and benchmarks.
 * @param tableLookup how a {@code TableLookup} reads its table (VARKA-772): see
 *        {@link TableLookupForm}. {@link TableLookupForm#AUTO}, the default, takes the gather
 *        where {@link VarkaTableLookup#gatherPays} says it pays and the per-lane loads elsewhere;
 *        the other two force a form, which the differential and the benchmark need. No other
 *        node reads it.
 * @param longDivide how a long-lane {@code ConstDivide} whose divisor is at least 2 and under
 *        {@code 2^52} in magnitude is written (VARKA-699): see {@link LongDivide}. The answers
 *        are the same. {@link LongDivide#AUTO}, the default, is {@link LongDivide#HALF_FIRST} at
 *        two baked long lanes where a level names no instruction for a long's conversion to a
 *        double, and {@link LongDivide#CORRECTED} elsewhere
 *        ({@link VarkaDivisionLowering#longDivideForm}). The int lane is unaffected.
 * @param nanosForm whether a kernel that only copies long columns, as the cast of a nanosecond
 *        timestamp to microseconds is, copies them by vectors or a row at a time (VARKA-699): see
 *        {@link NanosForm}. The answers are the same. {@link NanosForm#PARTS}, the default, is the
 *        vectors
 * @param checkedIntMultiply which tree the compiler builds for Spark's int {@code *} or
 *        {@code try_multiply} whose operands' bounds do not rule out overflow (VARKA-95): see
 *        {@link CheckedIntMultiply}. The answers are the same. {@link CheckedIntMultiply#HALVES},
 *        the default, keeps the kernel on the int lane; which form is faster is not measured yet
 * @param clockTurns whether the compiler builds the hour, minute and second of a timestamp, and the
 *        minute and second of a {@code TIME}, as a fraction of a turn
 *        ({@link VarkaDivisionNodes.ClockField}), or, off, as divisions by constants and a
 *        remainder. The answers are the same. The first has no mask, no division and no conversion
 *        of a long, at any width. True, the default, is provisional until the runs that
 *        {@code VARKA-879.md} 4 names
 * @param mathPortSin whether the compiler builds {@code sin} as Intel's port,
 *        {@code VarkaMathPort.sin}: {@code s_sin.S}'s sequence as IR nodes, the lanes at or above
 *        90112, NaN and the infinities finished by the per-lane call (VARKA-774). {@code
 *        Math.sin}'s answer on an x86 JDK 25 either way. True, the default, builds it,
 *        provisionally: row 774d turns it on ahead of the committed EPYC runs that
 *        {@code VARKA-357.md} 12.6's rule reads, which confirm or drop it; false keeps the call.
 *        Built only where the start-up probe agrees, the port would not box, it fits the
 *        budgets and the level is {@link #AVX512_LEVEL} or more or unknown (part 774e: below
 *        it the call wins), so any other host or shape keeps the call under the default too.
 * @param mathPortCos the same for {@code cos} from {@code s_cos.S}; {@code sec} and {@code csc}
 *        ride the two ports as {@code 1 / cos} and {@code 1 / sin}.
 * @param zoneForm how many changes of a zone's offset inside one batch the kernel's zone nodes
 *        follow ({@link ZoneForm}), and so how many batch arguments each reads
 *        ({@link VarkaBatchArgs}). More steps serve a longer range of time and cost every row
 *        more. {@link ZoneForm#LADDER}, the default, is no form: an evaluator takes for each
 *        batch the first rung of {@link VarkaZoneLadder#RUNGS} that covers it, and an
 *        emission with no evaluator takes {@link VarkaZoneLadder#ADMISSION}. Any other value is
 *        a forced form, under which a batch with more changes than it has steps is the caller's
 *        to decline, and under {@link ZoneForm#TABLE} a batch outside the table. No other node
 *        reads it.
 * @param zoneStep how a step of {@link #zoneForm} is written ({@link ZoneStep}). The two forms
 *        give the same answer for the same batch arguments. {@link ZoneStep#BLEND}, the
 *        default, is the form {@code vechrono} takes; which is faster in a kernel is
 *        {@code VarkaZoneStepBenchmark}'s to say. {@link ZoneForm#ONE} and
 *        {@link ZoneForm#TABLE} have no step to write.
 * @param zoneIndex where a zone node over a plain column has the indices of its table's gathers
 *        from ({@link ZoneIndex}). Only a node under {@link ZoneForm#TABLE} reads it, and the
 *        answers are the same. {@code VarkaZoneIndexBenchmark} says which is faster.
 * @param zoneStepMask whether a step of a zone node selects its lanes by a vector mask, in the way
 *        {@link #zoneStep} says, or, off, by the sign word of a difference and an AND. C2 lowers no
 *        mask of two 64-bit lanes on x86, where a masked step runs as a Java loop that allocates.
 *        The two answer alike for every batch a caller passes ({@link VarkaBatchArgs#dataOf}).
 *        On by default, and a session on such a host turns it off ({@code VarkaSessionEmit});
 *        {@code VarkaZoneStepBenchmark} times both.
 * @param materializeZoneLocal whether a local time that outputs in two or more loop-method groups
 *        read is computed by the first of them, which stores it into the scratch region the caller
 *        passes to {@code run}, and loaded by the later groups. Only a {@code ToLocal} node read
 *        from a zone's table ({@link ZoneForm#TABLE}) is, where a load stands in for two gathers;
 *        {@link #materializeChronoPrefix} is the same for a calendar prefix. Off until
 *        {@code VarkaZoneSharingBenchmark} has timed this code (VARKA-692): every group computes
 *        the local time again.
 */
public record VarkaEmitOptions(
    int groupBudget,
    int fusedCeiling,
    boolean cse,
    boolean shareChronoPrefix,
    boolean denseValidityOnce,
    boolean elideChronoMonth,
    boolean neriSchneiderMonth,
    boolean julianMap,
    boolean guardDayProducers,
    boolean validityByWidth,
    boolean validityOrFirst,
    boolean validityByBitmap,
    boolean checkIntOverflow,
    int lanesOverride,
    TruncDateForm truncDate,
    FloorMod7 floorMod7,
    Division division,
    int useAVX,
    boolean misdescribeAdd,
    boolean misdescribeWordLiveness,
    boolean guardUnderArm,
    boolean shareWholeNodes,
    boolean validityByWord,
    boolean mulHiDivide,
    boolean narrowHalfSpecies,
    boolean narrowLanes,
    int methodByteBudget,
    boolean rangeSets,
    boolean splitConditions,
    boolean groupLocalSlots,
    boolean materializeChronoPrefix,
    int callSiteBudget,
    int heavyGroupOutputs,
    boolean predictGrouping,
    boolean driverOutputTable,
    boolean exactGrouping,
    boolean splitDriver,
    boolean severalKernels,
    boolean elideUnreadLocals,
    boolean planSize,
    int misdescribeDriverBytes,
    int forceResidualAt,
    int misdescribeRollback,
    boolean exactRefusalStatus,
    boolean groupBudgetUnderPrediction,
    boolean dropStackMaps,
    int misdescribeDataBytes,
    boolean fromLongMasks,
    boolean maskFromWord,
    boolean decimalAbsLanewise,
    boolean dropDecimalBound,
    DecimalStore decimalStore,
    WideConversionForm wideConversionForm,
    boolean roundToOddByShifts,
    NarrowConversionForm narrowConversionForm,
    boolean mathUlpContract,
    NarrowGroupStore narrowGroupStore,
    boolean decimalRemainderTwoLane,
    FloatingFault floatingFault,
    IntervalFault intervalFault,
    int maxChainDepth,
    boolean uncountedMainLoop,
    int chainCapLongBits,
    DecimalLoad decimalLoad,
    boolean decimalCheckShuffleFree,
    boolean decimalIntLane,
    boolean mathPortSinh,
    boolean mathPortCosh,
    boolean mathPortTanh,
    boolean mathPortExp,
    boolean mathPortExpm1,
    boolean mathPortLog,
    boolean mathPortLog10,
    boolean mathPortLog1p,
    boolean mathPortPow,
    boolean mathPortAsin,
    boolean mathPortAcos,
    boolean mathPortAtan,
    boolean mathPortAtan2,
    boolean mathPortHypot,
    boolean mathPortDispatch,
    DecimalWideMulLow decimalWideMulLow,
    DecimalSignWord decimalSignWord,
    boolean stripCalls,
    TableLookupForm tableLookup,
    LongDivide longDivide,
    NanosForm nanosForm,
    CheckedIntMultiply checkedIntMultiply,
    boolean clockTurns,
    boolean mathPortSin,
    boolean mathPortCos,
    ZoneForm zoneForm,
    ZoneStep zoneStep,
    ZoneIndex zoneIndex,
    boolean zoneStepMask,
    boolean materializeZoneLocal) {

  /**
   * The four mod-7 lowerings. {@link #MAGIC} is the default: two 15-bit digit-sum folds followed
   * by an exact Granlund-Montgomery magic division. {@link #LOW_PRODUCT} is one 15-bit fold, then
   * the top three bits of the low 32 bits of a product by {@code ceil(2^32 / 7)}, which are the
   * remainder itself (VARKA-826); a session on x86 at 128 bits takes it ({@link #hostFloorMod7}).
   * The other two are the reference variants the parity benchmark and the differential suite check
   * them against: {@link #DIGIT_SUM} is the full base-8 digit sum, and {@link #DIV} is
   * the certainly-correct lanewise divide, which scalarizes on every lane type this JVM has.
   */
  public enum FloorMod7 { MAGIC, DIV, DIGIT_SUM, LOW_PRODUCT }

  /**
   * The three lowerings of a constant division in the calendar prefix. {@link #MAGIC} is what
   * ships: the Granlund-Montgomery form {@code (v * m) >>> k}, exact over the range the emitter
   * proves the dividend stays in. The other two route the division through the double lane
   * instead, converting the int vector into two double vectors of half the lanes, dividing
   * there and converting back - seven operations against the magic form's two, but on hardware
   * whose vector divider is wider than its 32-bit multiplier the seven can win, which is the
   * A/B this option exists to run.
   *
   * <p>The two double forms differ in the divide: {@link #DOUBLE_RECIP} multiplies by the
   * precomputed reciprocal {@code fl(1/d)} and {@link #DOUBLE_DIV} issues a real divide. The
   * reciprocal is the faster of the two and the weaker: its result carries two rounding errors
   * against the divide's one, so it is exact over a smaller range of dividends. Neither is
   * universally safe, and which divisor may use which over which range is not a matter of
   * judgement - {@code sql/varka/plans/verify_double_division.py} decides it by exhaustive
   * probe, and {@link VarkaLoopEmitter} carries the deny-list it produced.
   */
  public enum Division { MAGIC, DOUBLE_RECIP, DOUBLE_DIV }

  /*
   * A note this enum cannot express, kept beside it rather than inside its javadoc, which
   * describes the calendar prefix: the 64-bit lane has a fourth lowering, the magic-number
   * identity of `VarkaLoopEmitter.emitMagicDivide`, and it is selected by {@link #useAVX}
   * rather than by this enum, because it is a property of the machine and not a variant a
   * caller chooses. The consequence is that on a host whose conversions fall back there is no
   * value of this enum that emits the conversion form at the long lane; a test or a benchmark
   * that wants it asks for a level instead, which is what `withUseAVX` is for. VARKA-88 step 4's
   * A/B is the reason that matters, and `VARKA-88.md` 9.2 records it.
   */

  /**
   * The two forms of the decimal store's interleave (VARKA-157 2.2). A lane group's words
   * {@code lo} and their sign extensions {@code hi} go into two vectors of slots, the low words
   * on the even lanes and the high words on the odd ones. {@link #REARRANGE} takes each by the
   * two-vector {@code lo.rearrange(Zk, hi)}, which C2 lowers to two one-vector permutes and a
   * blend; {@link #SELECT_FROM} by the two-vector {@code Ik.selectFrom(lo, hi)}, which is one
   * instruction where the host has AVX-512VL, including at two long lanes, where the
   * {@code rearrange} is the Java fallback on every x86 host. The index vectors {@code Ik} and
   * shuffles {@code Zk} are built once a body, lanewise, since {@code VectorShuffle.makeZip}
   * allocates in a body's prologue (its census cell). Which wins is the measurement's, per
   * host.
   */
  public enum DecimalStore { REARRANGE, SELECT_FROM }

  /**
   * The three forms of the decimal load's de-interleave (VARKA-347 2.2). A lane group of
   * {@code n} rows is two vectors {@code a} and {@code b} of slots, laid out
   * {@code (lo0, hi0, lo1, hi1, ...)}. {@link #REARRANGE} takes the low words by the two-vector
   * {@code a.rearrange(EVEN, b)}, which JDK 25 builds as two one-vector permutes and a blend;
   * {@link #COMPRESS} by {@code a.compress(E).or(b.compress(E).unslice(n / 2))} under the
   * constant even-lane mask {@code E}, which x86 lowers with AVX2 and BMI2 and aarch64 only with
   * SVE; {@link #SELECT_FROM} by the two-vector {@code I.selectFrom(a, b)} over the index vector
   * {@code 0, 2, 4, ...}, one instruction where x86 has AVX-512VL and rearranges and a blend inside
   * the intrinsic elsewhere. The high words of the check are taken the same way, by the odd lanes.
   * At one long lane a vector is one word, so {@code COMPRESS} takes the {@code rearrange} there.
   * Which wins is the measurement's, per host ({@code VARKA-347.md} 4).
   */
  public enum DecimalLoad { REARRANGE, COMPRESS, SELECT_FROM }

  /**
   * The forms of a narrow store whose species is wider than the int lane group
   * ({@link VarkaEmitOptions#narrowGroupStore}). {@link #MASKED} stores each group under the mask
   * of its own lanes and is the reference form; {@link #COMBINED} ORs the groups' parts into one
   * whole vector and stores that once a run of groups. Both give the same bytes in the column.
   */
  public enum NarrowGroupStore { MASKED, COMBINED }

  /**
   * The forms of a {@code WideMul}'s low word ({@link VarkaEmitOptions#decimalWideMulLow}):
   * {@link #LIMBS} from the limb network's own products, {@link #MULVL} one long multiply.
   */
  public enum DecimalWideMulLow { LIMBS, MULVL }

  /**
   * The forms of the sign word {@code x >> 63} a 64 by 64 product's correction reads
   * ({@link VarkaEmitOptions#decimalSignWord}): {@link #ASHR} the arithmetic shift,
   * {@link #NEG_LSHR} a logical shift and a subtraction from zero, and {@link #BLEND} a compare
   * against zero and a choice.
   */
  public enum DecimalSignWord { ASHR, NEG_LSHR, BLEND }

  /**
   * How a {@code TableLookup} reads its table ({@link VarkaEmitOptions#tableLookup}): {@link
   * #GATHER} spills the index vector to an {@code int[]} and loads the lanes with the Vector
   * API's indexed load; {@link #LANES} extracts each lane's index and loads its entry with a
   * scalar load, unrolled over the baked lane count; {@link #AUTO} is whichever
   * {@link VarkaTableLookup#gatherPays} names for the kernel. The answers are the table's entries
   * under each.
   */
  public enum TableLookupForm { AUTO, GATHER, LANES }

  /**
   * How a long-lane {@code ConstDivide} is written ({@link VarkaEmitOptions#longDivide}).
   * {@link #CORRECTED} divides in the double lane and corrects the quotient to a truncation
   * afterwards: by the converts' own rounding, or, where they are not instructions
   * ({@link VarkaEmitOptions#convertsFallBack}), by a rounding to nearest, a compare and masked
   * steps. {@link #HALF_FIRST} moves the correction ahead of the divide: it takes half of the
   * divisor less one from the dividend's magnitude, after which rounding to nearest is the floor.
   * It has no mask, which C2 compiles to no instruction at two 64-bit lanes on x86, and no
   * convert, which C2 compiles to one only with AVX-512DQ. {@link #AUTO} is whichever of the two
   * {@link VarkaDivisionLowering#longDivideForm} names for the options' level and lane count.
   */
  public enum LongDivide { CORRECTED, HALF_FIRST, AUTO }

  /**
   * How a kernel computes on a nanosecond timestamp ({@link VarkaEmitOptions#nanosForm}).
   * {@link #PARTS} reads the value as it is stored, microseconds and the nanoseconds within one,
   * by vectors. {@link #SCALAR} does too, a row at a time, and only where the kernel is a copy: the
   * cast to microseconds and whatever else gives a long column as it is ({@link VarkaScalarCopy}).
   * {@link #AUTO} is whichever of the two {@link VarkaScalarCopy#form} names for the lane count.
   */
  public enum NanosForm { PARTS, SCALAR, AUTO }

  /**
   * The checked int multiply's form ({@link VarkaEmitOptions#checkedIntMultiply}). Both read the
   * product at 64 bits, where it is exact. {@link #HALVES} is a checked {@code IntArith}: the
   * emitter multiplies on the int lane and compares the product's high word, taken from long lanes
   * one half of the operands at a time, with the low word's sign. {@link #LONG_TREE} is a tree of
   * other nodes: the operands widened, their product guarded to the ints on the long lane and
   * narrowed, so the whole kernel runs at the long lane. An output that mixes the product with
   * {@code TINYINT} or {@code SMALLINT} arithmetic or choices has no lowering there and stays on
   * the row path, as does a day offset that is a {@code try_multiply}. With
   * {@link #checkIntOverflow} off the compiler builds {@link #HALVES}'s node under either value,
   * which then wraps.
   */
  public enum CheckedIntMultiply { HALVES, LONG_TREE }

  /**
   * How many changes of a zone's offset a kernel's zone nodes follow inside one batch
   * ({@link VarkaEmitOptions#zoneForm}): {@link #ONE} has one offset for every row, and
   * {@link #STEPS_2} and {@link #STEPS_8} have a step for each of up to two or eight changes. A
   * step that stands for no change does nothing ({@link VarkaBatchArgs#NEVER}). {@link #TABLE}
   * reads each row's offset from a table of its zone ({@link VarkaZoneTable}), for a batch of any
   * number of changes from 1900 to 2100, and has no steps. Every zone node reads the table of its
   * own operand, of instants or of local times. {@link #LADDER} is none of them: the evaluator
   * takes one for each batch ({@link VarkaZoneLadder}).
   */
  public enum ZoneForm {
    ONE(0), STEPS_2(2), STEPS_8(8), TABLE(-1), LADDER(-1);

    private final int steps;

    ZoneForm(int steps) {
      this.steps = steps;
    }

    /** The most changes a batch may span; {@link #TABLE} and {@link #LADDER} have no steps. */
    public int steps() {
      if (steps < 0) {
        throw VarkaErrors.illegalState(
            this == TABLE ? VarkaZoneTable.NO_STEPS_REASON : VarkaZoneLadder.LADDER_REASON);
      }
      return steps;
    }
  }

  /**
   * How a zone node takes a step ({@link VarkaEmitOptions#zoneStep}). {@link #BLEND} follows the
   * offset alone: each step puts the offset after its change into the lanes that have reached
   * it, and one add at the end gives the local time. {@link #MASKED_ADD} follows the local time:
   * each step adds the difference its change makes to the lanes that have reached it. The two
   * agree because a program's changes rise. On the way back to an instant both follow offsets
   * alone, {@link #MASKED_ADD} by adding the differences to them.
   */
  public enum ZoneStep { BLEND, MASKED_ADD }

  /**
   * Where the gathers of a table take their indices from ({@link VarkaEmitOptions#zoneIndex}).
   * Under {@link #MAP} the driver writes those of the whole batch before the loops
   * ({@link VarkaZoneIndexMap}), and under {@link #SPILL} each lane group stores its own beside its
   * gathers. A node over a computed value spills under both: it has no column to write a map from.
   */
  public enum ZoneIndex { SPILL, MAP }

  /**
   * The AVX2 forms of {@code L2D} ({@code VarkaConversionLowering}). {@link #XOR_SPLIT}
   * (VARKA-583) and {@link #SPLIT}, part 343b1's, are exact over every long: both
   * convert the high and the low word apart and add them, the first by a logical shift and an
   * XOR into a magic number whose ulp is {@code 2^32}, the second by an arithmetic shift, which
   * AVX2 has no 64-bit instruction for, and a multiply. {@link #MAGIC}, the
   * default (row 343, rule 4.4), is exact for {@code |v| <= 2^51} under a guard that declines a
   * batch past it. The two the default does not take are arms kept to be measured against it.
   * The option also picks {@code D2L}'s and {@code F2L}'s form: the integer assembled from the
   * bits under {@link #SPLIT} and {@link #XOR_SPLIT}, whole-range, and the truncated magic under
   * {@link #MAGIC}, behind the same window (`VARKA-343.md` 2.3). {@link #SCALAR} (VARKA-796)
   * converts a {@code D2L} or {@code F2L} lane by lane, Java's own cast on each, whole-range and
   * with no guard, where the kernel bakes a long lane count and the assembly where it does not;
   * its {@code L2D} is the XOR split's. {@link #AUTO}, the default (VARKA-796), is
   * {@link #SCALAR} at exactly two baked long lanes and {@link #MAGIC} at any other count
   * ({@code VarkaConversionLowering.wideForm}): the magic's truncated form runs as the Vector
   * API's Java loop at two 64-bit lanes on x86, where the scalar lanes measure 73 times it.
   */
  public enum WideConversionForm { SPLIT, MAGIC, XOR_SPLIT, SCALAR, AUTO }

  /**
   * The AVX2 forms of {@code L2F} ({@code VarkaConversionLowering}, VARKA-600), each Java's
   * {@code (float) v} on every long. {@link #ROUND_TO_ODD}, the default, rounds the magnitude to
   * odd at the bit {@code 2^12} and converts that exact double, with no branch and no mask.
   * {@link #WINDOWED} tests each lane group for {@code -2^51 <= v < 2^51} by a shift and an OR
   * reduction, a scalar with no mask, and inside it takes the bounded magic and one {@code D2F};
   * a group with a lane outside takes the rounding to odd. {@link #SCALAR} converts the lanes one
   * at a time by Java's own cast, a lane read and a lane insert each. The two the default does
   * not take are arms kept to be measured against it.
   */
  public enum NarrowConversionForm { ROUND_TO_ODD, WINDOWED, SCALAR }

  /** The two {@code trunc(date, ...)} lowerings; see {@link #truncDate}. */
  public enum TruncDateForm { SUBTRACT, RECOMPOSE }

  /**
   * The faults a test plants in the floating arithmetic to prove that the checks over it can fail
   * (milestone 8 row 504): each is a plausible wrong lowering that agrees with Spark on most
   * inputs. {@link #NONE} in production; a test asks for one through {@link #floatingFault} and
   * emits the kernel itself rather than through the class cache, and the option keys the compile
   * apart so no faulty class can be served under a clean key (VARKA-548).
   */
  public enum FloatingFault {
    /** No fault: the lowering as built. */
    NONE,
    /**
     * A checked division that tests its divisor for {@code 0.0} alone, as a test of the bits
     * {@code 0} would: {@code -0.0} divides to an infinity where Spark nulls or raises.
     */
    DIVISOR_POSITIVE_ZERO_ONLY,
    /**
     * Negation at a floating lane built as {@code 0.0 - x}, which answers {@code +0.0} for
     * {@code 0.0} where Spark's {@code -x} answers {@code -0.0}.
     */
    NEGATION_AS_SUBTRACTION,
    /**
     * {@code degrees} multiplying by the constant rounded to nine digits rather than by
     * {@code Math.toDegrees(1.0)}'s bits, which differs from Spark's answer in the last bits.
     */
    DEGREES_ROUNDED,
    /**
     * The canonicalisation without its add of zero (VARKA-337 3.9): the NaN blend alone, so
     * {@code -0.0} keeps its sign bit where Spark's {@code NormalizeNaNAndZero} answers
     * {@code 0.0}.
     */
    CANONICAL_ZERO_DROPPED,
    /**
     * A math function's per-lane call of the other class's method, {@code StrictMath.sin} for
     * Spark's {@code Math.sin} and {@code StrictMath.asin} for Spark's {@code Math.asin}: on x86
     * the first differs from Spark's answer for {@code sin}, {@code cos} and {@code tan} on
     * thousands of inputs in a million, and the second never does on JDK 25, where {@code Math}
     * delegates to {@code StrictMath} for {@code asin}, {@code acos} and {@code atan}.
     */
    MATH_OTHER_CLASS,
    /**
     * The log family's domain null at {@code x < threshold} rather than Spark's {@code <=}
     * ({@link VarkaMathDomain}): {@code ln(0.0)} answers {@code -inf} where Spark answers null, and
     * every other input agrees.
     */
    MATH_DOMAIN_LT,
    /**
     * Spark's {@code atan2} without its {@code + 0.0}: {@code atan2(-0.0, -1.0)} answers
     * {@code -pi} where Spark answers {@code pi}.
     */
    MATH_ATAN2_BARE,
    /**
     * The {@code 2^28} test of {@code asinh} and {@code acosh} ({@link VarkaMathHyperbolic}) one
     * double low: {@code asinh}'s neighbouring branch answers one step away at {@code 2^28} itself
     * and {@code acosh}'s at the double below it, which the fixed vectors hold.
     */
    MATH_EDGE_2P28;
  }

  /**
   * The faults a test plants in the day-time interval lowerings to prove that the checks over
   * them can fail (milestone 8 row 504, {@code VARKA-103.md} 3.7), on the terms of
   * {@link FloatingFault}. {@link #NONE} in production.
   */
  public enum IntervalFault {
    /** No fault: the lowering as built. */
    NONE,
    /**
     * {@code extract(DAY FROM dt)} as the floor of the magnitude with the sign restored, the
     * magnitude {@code (x ^ (x >> 63)) - (x >> 63)} by an arithmetic shift: it wraps at
     * {@code Long.MIN_VALUE}, where the day count comes out positive.
     */
    DAY_BY_MAGNITUDE,
    /**
     * {@code dt / k} by an even divisor of a day with a non-negative {@code x}'s bias,
     * {@code |k| >> 1}, for a negative one too: a negative half then rounds toward zero, so
     * {@code -3 / 2} answers {@code -1} for Guava's {@code -2}.
     */
    HALF_UP_BIAS_UNSIGNED,
    /**
     * {@code make_dt_interval}'s partial sums checked out of Spark's order, the days last: a sum
     * that leaves the long after the days and comes back with the hours is never formed, so the
     * kernel answers a row Spark raises on.
     */
    DAYS_ADDED_LAST,
    /**
     * {@code dt / y} by a column stepping where the remainder reaches {@code (|y| + 1) >> 1}, a
     * sum that wraps at a magnitude of {@code Long.MAX_VALUE}, so that {@code 1 / Long.MAX_VALUE}
     * answers 1.
     */
    HALF_BY_WRAPPING_SUM;
  }

  /**
   * The {@link #useAVX} value meaning "this JVM has no {@code UseAVX} flag": an aarch64 or
   * other non-x86 HotSpot, or a JVM with no diagnostic bean to ask. It is a distinct value
   * rather than 0 because 0 is a real level - x86 with the AVX paths switched off - and the
   * two call for opposite assumptions: a machine that reports 0 has told us something, a
   * machine that reports nothing has not.
   */
  public static final int USE_AVX_UNKNOWN = -1;

  /**
   * What {@code -XX:UseAVX} reads on the JVM running this code, asked once.
   *
   * <p>The flag is HotSpot's own gate for its AVX code paths. It is not the question the
   * emitter has about the conversions - whether a {@code LongVector} to {@code DoubleVector}
   * conversion becomes one instruction wants AVX512DQ, a feature - which {@link VarkaHostIsa}
   * answers from HotSpot's feature list. Below level 3 the two agree, since HotSpot clears
   * every AVX-512 feature there; {@code VarkaMaskGuard} reads the level for another question.
   */
  public static final int HOST_USE_AVX = readUseAVX();

  /**
   * The {@code UseAVX} level at which HotSpot enables its AVX-512 paths: the lowest level whose
   * long-to-floating conversions are one instruction (see {@link #convertsFallBack()}), and the
   * one a session asking for the host's resolves a CPU with AVX512DQ to, and an aarch64 host
   * whose feature list it read, whose conversions are instructions too
   * ({@code VarkaSessionEmit.resolve}).
   */
  public static final int AVX512_LEVEL = 3;

  /**
   * Whether this level is one where the long-to-double conversions do not become instructions,
   * so a 64-bit constant division takes the magic-number form instead of converting, and a
   * {@code BIGINT} cast to {@code FLOAT} or {@code DOUBLE} its AVX2 form
   * ({@code VarkaConversionLowering}).
   *
   * <p>The level is a target, not a reading of the host: below 3 it is exact, since HotSpot
   * clears AVX512DQ there, and a host enters only through the session, which resolves a JVM
   * without AVX512DQ whose preferred long species is 256 bits or more to level 2
   * ({@code VarkaSessionEmit.of}, {@link VarkaHostIsa}). Kept a function of the record alone,
   * so one rendering never names two bodies.
   *
   * <p>It lives here rather than in the emitter because {@link #canonical()} has to ask the
   * same question: a level that changes a lowering has to reach the shape key, and one that
   * does not must not, or the common host loses the empty rendering the production hash is
   * built on. An unknown level answers false - an aarch64 machine has no evidence against its
   * conversions, and assuming the worst there would slow it down on a guess.
   */
  public boolean convertsFallBack() {
    return useAVX != USE_AVX_UNKNOWN && useAVX < AVX512_LEVEL;
  }

  /** {@code wideConversionForm} with AUTO resolved; public for test classes in another loader. */
  public WideConversionForm resolvedWideConversionForm() {
    return VarkaConversionLowering.wideForm(this);
  }

  /**
   * Whether {@code longDivide} gives the form with no mask on an x86 host of two long lanes or
   * fewer without AVX512DQ, the one these options were planned for
   * ({@code VarkaDivisionLowering.halfFirstAtTwoLanes}).
   */
  public boolean halfFirstAtTwoLanes() {
    return VarkaDivisionLowering.halfFirstAtTwoLanes(this);
  }

  /**
   * Whether this record names no {@code UseAVX} level: the defaults', an unset session's and
   * that of a host the session cannot vouch for, one whose feature list was not read or of
   * another architecture than x86 and aarch64 ({@code VarkaSessionEmit.resolve}), where the
   * kernel plan declines a {@code BIGINT} conversion to {@code FLOAT} or {@code DOUBLE}, as an
   * AVX2 host's Java loop.
   */
  public boolean levelUnknown() {
    return useAVX == USE_AVX_UNKNOWN;
  }

  private static int readUseAVX() {
    try {
      HotSpotDiagnosticMXBean bean =
          ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
      return bean == null
          ? USE_AVX_UNKNOWN
          : Integer.parseInt(bean.getVMOption("UseAVX").getValue());
    } catch (RuntimeException | LinkageError e) {
      // No such flag (aarch64), no such bean (a JVM that is not HotSpot), or a value that is
      // not a number. None of them is an error: the field then means "unknown" and every
      // lowering stays the one it would have been without this field at all.
      return USE_AVX_UNKNOWN;
    }
  }

  /**
   * What production always emits with; see the hashing note in the class doc. Written out rather
   * than built from {@link VarkaEmitOption#TABLE}: initialising the table links some eighty
   * method references, about 17 ms in a fresh JVM, which every executor would pay for options
   * only tests vary. Each value is set by its option's name, one a line, so that two branches that
   * change different options merge. {@code VarkaEmitOptionSuite} checks each against its table
   * entry, so an option left out here fails there unless its default is false, zero or null.
   */
  public static final VarkaEmitOptions DEFAULTS = new Builder()
      .groupBudget(VarkaEmitBudget.GROUP_BUDGET)
      .fusedCeiling(VarkaEmitBudget.FUSED_CEILING)
      .cse(true)
      .shareChronoPrefix(true)
      .denseValidityOnce(true)
      .elideChronoMonth(true)
      .neriSchneiderMonth(true)
      .julianMap(true)
      .guardDayProducers(true)
      .validityByWidth(true)
      .validityOrFirst(true)
      .validityByBitmap(true)
      .checkIntOverflow(true)
      .lanesOverride(0)
      .truncDate(TruncDateForm.SUBTRACT)
      .floorMod7(FloorMod7.MAGIC)
      .division(Division.MAGIC)
      .useAVX(USE_AVX_UNKNOWN)
      .misdescribeAdd(false)
      .misdescribeWordLiveness(false)
      .guardUnderArm(true)
      .shareWholeNodes(true)
      .validityByWord(false)
      .mulHiDivide(true)
      .narrowHalfSpecies(false)
      .narrowLanes(true)
      .methodByteBudget(VarkaEmitBudget.HUGE_METHOD_LIMIT)
      .rangeSets(true)
      .splitConditions(true)
      .groupLocalSlots(true)
      .materializeChronoPrefix(true)
      .callSiteBudget(VarkaEmitBudget.CALL_SITE_BUDGET)
      .heavyGroupOutputs(VarkaEmitBudget.HEAVY_GROUP_OUTPUTS)
      .predictGrouping(true)
      .driverOutputTable(true)
      .exactGrouping(true)
      .splitDriver(true)
      .severalKernels(true)
      .elideUnreadLocals(true)
      .planSize(true)
      .misdescribeDriverBytes(0)
      .forceResidualAt(0)
      .misdescribeRollback(0)
      .exactRefusalStatus(false)
      .groupBudgetUnderPrediction(false)
      .dropStackMaps(false)
      .misdescribeDataBytes(0)
      .fromLongMasks(false)
      .maskFromWord(false)
      .decimalAbsLanewise(false)
      .dropDecimalBound(false)
      .decimalStore(DecimalStore.REARRANGE)
      .wideConversionForm(WideConversionForm.AUTO)
      .roundToOddByShifts(false)
      .narrowConversionForm(NarrowConversionForm.ROUND_TO_ODD)
      .mathUlpContract(false)
      .narrowGroupStore(NarrowGroupStore.MASKED)
      .decimalRemainderTwoLane(false)
      .floatingFault(FloatingFault.NONE)
      .intervalFault(IntervalFault.NONE)
      .maxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH)
      .uncountedMainLoop(false)
      .chainCapLongBits(0)
      .decimalLoad(DecimalLoad.REARRANGE)
      .decimalCheckShuffleFree(false)
      .decimalIntLane(false)
      .mathPortSinh(false)
      .mathPortCosh(false)
      .mathPortTanh(false)
      .mathPortExp(false)
      .mathPortExpm1(false)
      .mathPortLog(false)
      .mathPortLog10(false)
      .mathPortLog1p(false)
      .mathPortPow(false)
      .mathPortAsin(true)
      .mathPortAcos(true)
      .mathPortAtan(true)
      .mathPortAtan2(true)
      .mathPortHypot(true)
      .mathPortDispatch(false)
      .decimalWideMulLow(DecimalWideMulLow.LIMBS)
      .decimalSignWord(DecimalSignWord.ASHR)
      .stripCalls(true)
      .tableLookup(TableLookupForm.AUTO)
      .longDivide(LongDivide.AUTO)
      .nanosForm(NanosForm.PARTS)
      .checkedIntMultiply(CheckedIntMultiply.HALVES)
      .clockTurns(true)
      .mathPortSin(true)
      .mathPortCos(true)
      .zoneForm(ZoneForm.LADDER)
      .zoneStep(ZoneStep.BLEND)
      .zoneIndex(ZoneIndex.MAP)
      .zoneStepMask(true)
      .materializeZoneLocal(false)
      .build();

  public VarkaEmitOptions {
    if (groupBudget < 1) {
      throw VarkaErrors.illegalArgument("groupBudget must be positive: " + groupBudget);
    }
    if (fusedCeiling < 1) {
      throw VarkaErrors.illegalArgument("fusedCeiling must be positive: " + fusedCeiling);
    }
    if (truncDate == null) {
      throw VarkaErrors.illegalArgument("truncDate must not be null");
    }
    if (floorMod7 == null) {
      throw VarkaErrors.illegalArgument("floorMod7 must not be null");
    }
    if (useAVX < USE_AVX_UNKNOWN) {
      throw VarkaErrors.illegalArgument("useAVX must be a level or " + USE_AVX_UNKNOWN
          + " for none, not " + useAVX);
    }
    if (methodByteBudget < 0) {
      throw VarkaErrors.illegalArgument("methodByteBudget must be 0 (off) or a positive byte "
          + "count: " + methodByteBudget);
    }
    if (callSiteBudget < 0) {
      throw VarkaErrors.illegalArgument("callSiteBudget must be 0 (off) or a positive "
          + "call-site count: " + callSiteBudget);
    }
    if (heavyGroupOutputs < 0) {
      throw VarkaErrors.illegalArgument("heavyGroupOutputs must be 0 (every group over the "
          + "call-site budget splits) or a positive output count: " + heavyGroupOutputs);
    }
    if (division == null) {
      throw VarkaErrors.illegalArgument("division must not be null");
    }
    if (decimalStore == null) {
      throw VarkaErrors.illegalArgument("decimalStore must not be null");
    }
    if (decimalLoad == null) {
      throw VarkaErrors.illegalArgument("decimalLoad must not be null");
    }
    if (wideConversionForm == null) {
      throw VarkaErrors.illegalArgument("wideConversionForm must not be null");
    }
    if (narrowConversionForm == null) {
      throw VarkaErrors.illegalArgument("narrowConversionForm must not be null");
    }
    if (narrowGroupStore == null) {
      throw VarkaErrors.illegalArgument("narrowGroupStore must not be null");
    }
    if (decimalWideMulLow == null) {
      throw VarkaErrors.illegalArgument("decimalWideMulLow must not be null");
    }
    if (decimalSignWord == null) {
      throw VarkaErrors.illegalArgument("decimalSignWord must not be null");
    }
    if (tableLookup == null) {
      throw VarkaErrors.illegalArgument("tableLookup must not be null");
    }
    if (longDivide == null) {
      throw VarkaErrors.illegalArgument("longDivide must not be null");
    }
    if (nanosForm == null) {
      throw VarkaErrors.illegalArgument("nanosForm must not be null");
    }
    if (checkedIntMultiply == null) {
      throw VarkaErrors.illegalArgument("checkedIntMultiply must not be null");
    }
    if (zoneForm == null) {
      throw VarkaErrors.illegalArgument("zoneForm must not be null");
    }
    if (zoneStep == null) {
      throw VarkaErrors.illegalArgument("zoneStep must not be null");
    }
    if (zoneIndex == null) {
      throw VarkaErrors.illegalArgument("zoneIndex must not be null");
    }
    if (floatingFault == null) {
      throw VarkaErrors.illegalArgument("floatingFault must not be null");
    }
    if (intervalFault == null) {
      throw VarkaErrors.illegalArgument("intervalFault must not be null");
    }
    if (maxChainDepth < 0) {
      throw VarkaErrors.illegalArgument("maxChainDepth must not be negative: " + maxChainDepth);
    }
    if (chainCapLongBits < 0) {
      throw VarkaErrors.illegalArgument(
          "chainCapLongBits must not be negative: " + chainCapLongBits);
    }
    if (lanesOverride != 0 && (lanesOverride < 1 || Integer.bitCount(lanesOverride) != 1)) {
      throw VarkaErrors.illegalArgument(
          "lanesOverride must be 0 or a power of two: " + lanesOverride);
    }
    if (forceResidualAt < 0) {
      throw VarkaErrors.illegalArgument(
          "forceResidualAt must be 0 (off) or a position plus one: " + forceResidualAt);
    }
    if (misdescribeRollback < 0) {
      throw VarkaErrors.illegalArgument(
          "misdescribeRollback must be 0 (off) or a fault: " + misdescribeRollback);
    }
  }

  /**
   * A copy of this value with any components changed: {@code toBuilder().cse(false).build()}.
   * The builder holds one field per record component and nothing else; {@link Builder#build()}
   * calls the canonical constructor, so its validation runs on every built value.
   */
  public Builder toBuilder() {
    Builder b = new Builder();
      b.groupBudget = groupBudget;
      b.fusedCeiling = fusedCeiling;
      b.cse = cse;
      b.shareChronoPrefix = shareChronoPrefix;
      b.denseValidityOnce = denseValidityOnce;
      b.elideChronoMonth = elideChronoMonth;
      b.neriSchneiderMonth = neriSchneiderMonth;
      b.julianMap = julianMap;
      b.guardDayProducers = guardDayProducers;
      b.validityByWidth = validityByWidth;
      b.validityOrFirst = validityOrFirst;
      b.validityByBitmap = validityByBitmap;
      b.checkIntOverflow = checkIntOverflow;
      b.lanesOverride = lanesOverride;
      b.truncDate = truncDate;
      b.floorMod7 = floorMod7;
      b.division = division;
      b.useAVX = useAVX;
      b.misdescribeAdd = misdescribeAdd;
      b.misdescribeWordLiveness = misdescribeWordLiveness;
      b.guardUnderArm = guardUnderArm;
      b.shareWholeNodes = shareWholeNodes;
      b.validityByWord = validityByWord;
      b.mulHiDivide = mulHiDivide;
      b.narrowHalfSpecies = narrowHalfSpecies;
      b.narrowLanes = narrowLanes;
      b.methodByteBudget = methodByteBudget;
      b.rangeSets = rangeSets;
      b.splitConditions = splitConditions;
      b.groupLocalSlots = groupLocalSlots;
      b.materializeChronoPrefix = materializeChronoPrefix;
      b.callSiteBudget = callSiteBudget;
      b.heavyGroupOutputs = heavyGroupOutputs;
      b.predictGrouping = predictGrouping;
      b.driverOutputTable = driverOutputTable;
      b.exactGrouping = exactGrouping;
      b.splitDriver = splitDriver;
      b.severalKernels = severalKernels;
      b.elideUnreadLocals = elideUnreadLocals;
      b.planSize = planSize;
      b.misdescribeDriverBytes = misdescribeDriverBytes;
      b.forceResidualAt = forceResidualAt;
      b.misdescribeRollback = misdescribeRollback;
      b.exactRefusalStatus = exactRefusalStatus;
      b.groupBudgetUnderPrediction = groupBudgetUnderPrediction;
      b.dropStackMaps = dropStackMaps;
      b.misdescribeDataBytes = misdescribeDataBytes;
      b.fromLongMasks = fromLongMasks;
      b.maskFromWord = maskFromWord;
      b.decimalAbsLanewise = decimalAbsLanewise;
      b.dropDecimalBound = dropDecimalBound;
      b.decimalStore = decimalStore;
      b.wideConversionForm = wideConversionForm;
      b.roundToOddByShifts = roundToOddByShifts;
      b.narrowConversionForm = narrowConversionForm;
      b.mathUlpContract = mathUlpContract;
      b.narrowGroupStore = narrowGroupStore;
      b.decimalRemainderTwoLane = decimalRemainderTwoLane;
      b.floatingFault = floatingFault;
      b.intervalFault = intervalFault;
      b.maxChainDepth = maxChainDepth;
      b.uncountedMainLoop = uncountedMainLoop;
      b.chainCapLongBits = chainCapLongBits;
      b.decimalLoad = decimalLoad;
      b.decimalCheckShuffleFree = decimalCheckShuffleFree;
      b.decimalIntLane = decimalIntLane;
      b.mathPortSinh = mathPortSinh;
      b.mathPortCosh = mathPortCosh;
      b.mathPortTanh = mathPortTanh;
      b.mathPortExp = mathPortExp;
      b.mathPortExpm1 = mathPortExpm1;
      b.mathPortLog = mathPortLog;
      b.mathPortLog10 = mathPortLog10;
      b.mathPortLog1p = mathPortLog1p;
      b.mathPortPow = mathPortPow;
      b.mathPortAsin = mathPortAsin;
      b.mathPortAcos = mathPortAcos;
      b.mathPortAtan = mathPortAtan;
      b.mathPortAtan2 = mathPortAtan2;
      b.mathPortHypot = mathPortHypot;
      b.mathPortDispatch = mathPortDispatch;
      b.decimalWideMulLow = decimalWideMulLow;
      b.decimalSignWord = decimalSignWord;
      b.stripCalls = stripCalls;
      b.tableLookup = tableLookup;
      b.longDivide = longDivide;
      b.nanosForm = nanosForm;
      b.checkedIntMultiply = checkedIntMultiply;
      b.clockTurns = clockTurns;
      b.mathPortSin = mathPortSin;
      b.mathPortCos = mathPortCos;
      b.zoneForm = zoneForm;
      b.zoneStep = zoneStep;
      b.zoneIndex = zoneIndex;
      b.zoneStepMask = zoneStepMask;
      b.materializeZoneLocal = materializeZoneLocal;
    return b;
  }

  /** One field per component of {@link VarkaEmitOptions}; see {@link #toBuilder()}. */
  public static final class Builder {
    private int groupBudget;
    private int fusedCeiling;
    private boolean cse;
    private boolean shareChronoPrefix;
    private boolean denseValidityOnce;
    private boolean elideChronoMonth;
    private boolean neriSchneiderMonth;
    private boolean julianMap;
    private boolean guardDayProducers;
    private boolean validityByWidth;
    private boolean validityOrFirst;
    private boolean validityByBitmap;
    private boolean checkIntOverflow;
    private int lanesOverride;
    private TruncDateForm truncDate;
    private FloorMod7 floorMod7;
    private Division division;
    private int useAVX;
    private boolean misdescribeAdd;
    private boolean misdescribeWordLiveness;
    private boolean guardUnderArm;
    private boolean shareWholeNodes;
    private boolean validityByWord;
    private boolean mulHiDivide;
    private boolean narrowHalfSpecies;
    private boolean narrowLanes;
    private int methodByteBudget;
    private boolean rangeSets;
    private boolean splitConditions;
    private boolean groupLocalSlots;
    private boolean materializeChronoPrefix;
    private int callSiteBudget;
    private int heavyGroupOutputs;
    private boolean predictGrouping;
    private boolean driverOutputTable;
    private boolean exactGrouping;
    private boolean splitDriver;
    private boolean severalKernels;
    private boolean elideUnreadLocals;
    private boolean planSize;
    private int misdescribeDriverBytes;
    private int forceResidualAt;
    private int misdescribeRollback;
    private boolean exactRefusalStatus;
    private boolean groupBudgetUnderPrediction;
    private boolean dropStackMaps;
    private int misdescribeDataBytes;
    private boolean fromLongMasks;
    private boolean maskFromWord;
    private boolean decimalAbsLanewise;
    private boolean dropDecimalBound;
    private DecimalStore decimalStore;
    private WideConversionForm wideConversionForm;
    private boolean roundToOddByShifts;
    private NarrowConversionForm narrowConversionForm;
    private boolean mathUlpContract;
    private NarrowGroupStore narrowGroupStore;
    private boolean decimalRemainderTwoLane;
    private FloatingFault floatingFault;
    private IntervalFault intervalFault;
    private int maxChainDepth;
    private boolean uncountedMainLoop;
    private int chainCapLongBits;
    private DecimalLoad decimalLoad;
    private boolean decimalCheckShuffleFree;
    private boolean decimalIntLane;
    private boolean mathPortSinh;
    private boolean mathPortCosh;
    private boolean mathPortTanh;
    private boolean mathPortExp;
    private boolean mathPortExpm1;
    private boolean mathPortLog;
    private boolean mathPortLog10;
    private boolean mathPortLog1p;
    private boolean mathPortPow;
    private boolean mathPortAsin;
    private boolean mathPortAcos;
    private boolean mathPortAtan;
    private boolean mathPortAtan2;
    private boolean mathPortHypot;
    private boolean mathPortDispatch;
    private DecimalWideMulLow decimalWideMulLow;
    private DecimalSignWord decimalSignWord;
    private boolean stripCalls;
    private TableLookupForm tableLookup;
    private LongDivide longDivide;
    private NanosForm nanosForm;
    private CheckedIntMultiply checkedIntMultiply;
    private boolean clockTurns;
    private boolean mathPortSin;
    private boolean mathPortCos;
    private ZoneForm zoneForm;
    private ZoneStep zoneStep;
    private ZoneIndex zoneIndex;
    private boolean zoneStepMask;
    private boolean materializeZoneLocal;

    private Builder() {
    }

    public Builder groupBudget(int groupBudget) {
      this.groupBudget = groupBudget;
      return this;
    }

    public Builder fusedCeiling(int fusedCeiling) {
      this.fusedCeiling = fusedCeiling;
      return this;
    }

    public Builder cse(boolean cse) {
      this.cse = cse;
      return this;
    }

    public Builder shareChronoPrefix(boolean shareChronoPrefix) {
      this.shareChronoPrefix = shareChronoPrefix;
      return this;
    }

    public Builder denseValidityOnce(boolean denseValidityOnce) {
      this.denseValidityOnce = denseValidityOnce;
      return this;
    }

    public Builder elideChronoMonth(boolean elideChronoMonth) {
      this.elideChronoMonth = elideChronoMonth;
      return this;
    }

    public Builder neriSchneiderMonth(boolean neriSchneiderMonth) {
      this.neriSchneiderMonth = neriSchneiderMonth;
      return this;
    }

    public Builder julianMap(boolean julianMap) {
      this.julianMap = julianMap;
      return this;
    }

    public Builder guardDayProducers(boolean guardDayProducers) {
      this.guardDayProducers = guardDayProducers;
      return this;
    }

    public Builder validityByWidth(boolean validityByWidth) {
      this.validityByWidth = validityByWidth;
      return this;
    }

    public Builder validityOrFirst(boolean validityOrFirst) {
      this.validityOrFirst = validityOrFirst;
      return this;
    }

    public Builder validityByBitmap(boolean validityByBitmap) {
      this.validityByBitmap = validityByBitmap;
      return this;
    }

    public Builder checkIntOverflow(boolean checkIntOverflow) {
      this.checkIntOverflow = checkIntOverflow;
      return this;
    }

    public Builder lanesOverride(int lanesOverride) {
      this.lanesOverride = lanesOverride;
      return this;
    }

    public Builder truncDate(TruncDateForm truncDate) {
      this.truncDate = truncDate;
      return this;
    }

    public Builder floorMod7(FloorMod7 floorMod7) {
      this.floorMod7 = floorMod7;
      return this;
    }

    public Builder division(Division division) {
      this.division = division;
      return this;
    }

    public Builder useAVX(int useAVX) {
      this.useAVX = useAVX;
      return this;
    }

    public Builder misdescribeAdd(boolean misdescribeAdd) {
      this.misdescribeAdd = misdescribeAdd;
      return this;
    }

    public Builder misdescribeWordLiveness(boolean misdescribeWordLiveness) {
      this.misdescribeWordLiveness = misdescribeWordLiveness;
      return this;
    }

    public Builder guardUnderArm(boolean guardUnderArm) {
      this.guardUnderArm = guardUnderArm;
      return this;
    }

    public Builder shareWholeNodes(boolean shareWholeNodes) {
      this.shareWholeNodes = shareWholeNodes;
      return this;
    }

    public Builder validityByWord(boolean validityByWord) {
      this.validityByWord = validityByWord;
      return this;
    }

    public Builder mulHiDivide(boolean mulHiDivide) {
      this.mulHiDivide = mulHiDivide;
      return this;
    }

    public Builder narrowHalfSpecies(boolean narrowHalfSpecies) {
      this.narrowHalfSpecies = narrowHalfSpecies;
      return this;
    }

    public Builder narrowLanes(boolean narrowLanes) {
      this.narrowLanes = narrowLanes;
      return this;
    }

    public Builder methodByteBudget(int methodByteBudget) {
      this.methodByteBudget = methodByteBudget;
      return this;
    }

    public Builder rangeSets(boolean rangeSets) {
      this.rangeSets = rangeSets;
      return this;
    }

    public Builder splitConditions(boolean splitConditions) {
      this.splitConditions = splitConditions;
      return this;
    }

    public Builder groupLocalSlots(boolean groupLocalSlots) {
      this.groupLocalSlots = groupLocalSlots;
      return this;
    }

    public Builder materializeChronoPrefix(boolean materializeChronoPrefix) {
      this.materializeChronoPrefix = materializeChronoPrefix;
      return this;
    }

    public Builder callSiteBudget(int callSiteBudget) {
      this.callSiteBudget = callSiteBudget;
      return this;
    }

    public Builder heavyGroupOutputs(int heavyGroupOutputs) {
      this.heavyGroupOutputs = heavyGroupOutputs;
      return this;
    }

    public Builder predictGrouping(boolean predictGrouping) {
      this.predictGrouping = predictGrouping;
      return this;
    }

    public Builder driverOutputTable(boolean driverOutputTable) {
      this.driverOutputTable = driverOutputTable;
      return this;
    }

    public Builder exactGrouping(boolean exactGrouping) {
      this.exactGrouping = exactGrouping;
      return this;
    }

    public Builder splitDriver(boolean splitDriver) {
      this.splitDriver = splitDriver;
      return this;
    }

    public Builder severalKernels(boolean severalKernels) {
      this.severalKernels = severalKernels;
      return this;
    }

    public Builder elideUnreadLocals(boolean elideUnreadLocals) {
      this.elideUnreadLocals = elideUnreadLocals;
      return this;
    }

    public Builder planSize(boolean planSize) {
      this.planSize = planSize;
      return this;
    }

    public Builder misdescribeDriverBytes(int bytes) {
      this.misdescribeDriverBytes = bytes;
      return this;
    }

    public Builder forceResidualAt(int position) {
      this.forceResidualAt = position;
      return this;
    }

    public Builder misdescribeRollback(int fault) {
      this.misdescribeRollback = fault;
      return this;
    }

    public Builder exactRefusalStatus(boolean exact) {
      this.exactRefusalStatus = exact;
      return this;
    }

    public Builder groupBudgetUnderPrediction(boolean binds) {
      this.groupBudgetUnderPrediction = binds;
      return this;
    }

    public Builder dropStackMaps(boolean drop) {
      this.dropStackMaps = drop;
      return this;
    }

    public Builder misdescribeDataBytes(int bytes) {
      this.misdescribeDataBytes = bytes;
      return this;
    }

    public Builder fromLongMasks(boolean fromLong) {
      this.fromLongMasks = fromLong;
      return this;
    }

    public Builder maskFromWord(boolean fromWord) {
      this.maskFromWord = fromWord;
      return this;
    }

    public Builder decimalAbsLanewise(boolean lanewise) {
      this.decimalAbsLanewise = lanewise;
      return this;
    }

    public Builder dropDecimalBound(boolean drop) {
      this.dropDecimalBound = drop;
      return this;
    }

    public Builder decimalStore(DecimalStore form) {
      this.decimalStore = form;
      return this;
    }

    public Builder wideConversionForm(WideConversionForm form) {
      this.wideConversionForm = form;
      return this;
    }

    public Builder roundToOddByShifts(boolean byShifts) {
      this.roundToOddByShifts = byShifts;
      return this;
    }

    public Builder narrowConversionForm(NarrowConversionForm form) {
      this.narrowConversionForm = form;
      return this;
    }

    public Builder mathUlpContract(boolean contract) {
      this.mathUlpContract = contract;
      return this;
    }

    public Builder narrowGroupStore(NarrowGroupStore form) {
      this.narrowGroupStore = form;
      return this;
    }

    public Builder decimalRemainderTwoLane(boolean enabled) {
      this.decimalRemainderTwoLane = enabled;
      return this;
    }

    public Builder floatingFault(FloatingFault fault) {
      this.floatingFault = fault;
      return this;
    }

    public Builder intervalFault(IntervalFault fault) {
      this.intervalFault = fault;
      return this;
    }

    public Builder maxChainDepth(int depth) {
      this.maxChainDepth = depth;
      return this;
    }

    public Builder uncountedMainLoop(boolean uncounted) {
      this.uncountedMainLoop = uncounted;
      return this;
    }

    public Builder chainCapLongBits(int bits) {
      this.chainCapLongBits = bits;
      return this;
    }

    public Builder decimalLoad(DecimalLoad form) {
      this.decimalLoad = form;
      return this;
    }

    public Builder decimalCheckShuffleFree(boolean shuffleFree) {
      this.decimalCheckShuffleFree = shuffleFree;
      return this;
    }

    public Builder decimalIntLane(boolean intLane) {
      this.decimalIntLane = intLane;
      return this;
    }

    public Builder mathPortSinh(boolean port) {
      this.mathPortSinh = port;
      return this;
    }

    public Builder mathPortCosh(boolean port) {
      this.mathPortCosh = port;
      return this;
    }

    public Builder mathPortTanh(boolean port) {
      this.mathPortTanh = port;
      return this;
    }

    public Builder mathPortExp(boolean port) {
      this.mathPortExp = port;
      return this;
    }

    public Builder mathPortExpm1(boolean port) {
      this.mathPortExpm1 = port;
      return this;
    }

    public Builder mathPortLog(boolean port) {
      this.mathPortLog = port;
      return this;
    }

    public Builder mathPortLog10(boolean port) {
      this.mathPortLog10 = port;
      return this;
    }

    public Builder mathPortLog1p(boolean port) {
      this.mathPortLog1p = port;
      return this;
    }

    public Builder mathPortPow(boolean port) {
      this.mathPortPow = port;
      return this;
    }

    public Builder mathPortAsin(boolean port) {
      this.mathPortAsin = port;
      return this;
    }

    public Builder mathPortAcos(boolean port) {
      this.mathPortAcos = port;
      return this;
    }

    public Builder mathPortAtan(boolean port) {
      this.mathPortAtan = port;
      return this;
    }

    public Builder mathPortAtan2(boolean port) {
      this.mathPortAtan2 = port;
      return this;
    }

    public Builder mathPortHypot(boolean port) {
      this.mathPortHypot = port;
      return this;
    }

    public Builder mathPortDispatch(boolean dispatch) {
      this.mathPortDispatch = dispatch;
      return this;
    }

    public Builder decimalWideMulLow(DecimalWideMulLow form) {
      this.decimalWideMulLow = form;
      return this;
    }

    public Builder decimalSignWord(DecimalSignWord form) {
      this.decimalSignWord = form;
      return this;
    }

    public Builder stripCalls(boolean strip) {
      this.stripCalls = strip;
      return this;
    }

    public Builder tableLookup(TableLookupForm form) {
      this.tableLookup = form;
      return this;
    }

    public Builder longDivide(LongDivide form) {
      this.longDivide = form;
      return this;
    }

    public Builder nanosForm(NanosForm form) {
      this.nanosForm = form;
      return this;
    }

    public Builder checkedIntMultiply(CheckedIntMultiply form) {
      this.checkedIntMultiply = form;
      return this;
    }

    public Builder clockTurns(boolean turns) {
      this.clockTurns = turns;
      return this;
    }

    public Builder mathPortSin(boolean port) {
      this.mathPortSin = port;
      return this;
    }

    public Builder mathPortCos(boolean port) {
      this.mathPortCos = port;
      return this;
    }

    public Builder zoneForm(ZoneForm form) {
      this.zoneForm = form;
      return this;
    }

    public Builder zoneStep(ZoneStep step) {
      this.zoneStep = step;
      return this;
    }

    public Builder zoneIndex(ZoneIndex index) {
      this.zoneIndex = index;
      return this;
    }

    public Builder zoneStepMask(boolean mask) {
      this.zoneStepMask = mask;
      return this;
    }

    public Builder materializeZoneLocal(boolean materialize) {
      this.materializeZoneLocal = materialize;
      return this;
    }

    public VarkaEmitOptions build() {
      return new VarkaEmitOptions(
          groupBudget,
          fusedCeiling,
          cse,
          shareChronoPrefix,
          denseValidityOnce,
          elideChronoMonth,
          neriSchneiderMonth,
          julianMap,
          guardDayProducers,
          validityByWidth,
          validityOrFirst,
          validityByBitmap,
          checkIntOverflow,
          lanesOverride,
          truncDate,
          floorMod7,
          division,
          useAVX,
          misdescribeAdd,
          misdescribeWordLiveness,
          guardUnderArm,
          shareWholeNodes,
          validityByWord,
          mulHiDivide,
          narrowHalfSpecies,
          narrowLanes,
          methodByteBudget,
          rangeSets,
          splitConditions,
          groupLocalSlots,
          materializeChronoPrefix,
          callSiteBudget,
          heavyGroupOutputs,
          predictGrouping,
          driverOutputTable,
          exactGrouping,
          splitDriver,
          severalKernels,
          elideUnreadLocals,
          planSize,
          misdescribeDriverBytes,
          forceResidualAt,
          misdescribeRollback,
          exactRefusalStatus,
          groupBudgetUnderPrediction,
          dropStackMaps,
          misdescribeDataBytes,
          fromLongMasks,
          maskFromWord,
          decimalAbsLanewise,
          dropDecimalBound,
          decimalStore,
          wideConversionForm,
          roundToOddByShifts,
          narrowConversionForm,
          mathUlpContract,
          narrowGroupStore,
          decimalRemainderTwoLane,
          floatingFault,
          intervalFault,
          maxChainDepth,
          uncountedMainLoop,
          chainCapLongBits,
          decimalLoad,
          decimalCheckShuffleFree,
          decimalIntLane,
          mathPortSinh,
          mathPortCosh,
          mathPortTanh,
          mathPortExp,
          mathPortExpm1,
          mathPortLog,
          mathPortLog10,
          mathPortLog1p,
          mathPortPow,
          mathPortAsin,
          mathPortAcos,
          mathPortAtan,
          mathPortAtan2,
          mathPortHypot,
          mathPortDispatch,
          decimalWideMulLow,
          decimalSignWord,
          stripCalls,
          tableLookup,
          longDivide,
          nanosForm,
          checkedIntMultiply,
          clockTurns,
          mathPortSin,
          mathPortCos,
          zoneForm,
          zoneStep,
          zoneIndex,
          zoneStepMask,
          materializeZoneLocal);
    }
  }

  /**
   * {@link #DEFAULTS} with one field changed, for the suites and benchmarks that vary one. Each
   * of these is {@code toBuilder().x(v).build()}, so adding a component is one field, one
   * setter and one line in {@link Builder#build()} rather than an edit to every copy method.
   */
  public VarkaEmitOptions withNarrowHalfSpecies(boolean enabled) {
    return toBuilder().narrowHalfSpecies(enabled).build();
  }

  public VarkaEmitOptions withMethodByteBudget(int bytes) {
    return toBuilder().methodByteBudget(bytes).build();
  }

  public VarkaEmitOptions withCallSiteBudget(int callSites) {
    return toBuilder().callSiteBudget(callSites).build();
  }

  public VarkaEmitOptions withMaxChainDepth(int depth) {
    return toBuilder().maxChainDepth(depth).build();
  }

  public VarkaEmitOptions withMathPortSinh(boolean port) {
    return toBuilder().mathPortSinh(port).build();
  }

  public VarkaEmitOptions withMathPortCosh(boolean port) {
    return toBuilder().mathPortCosh(port).build();
  }

  public VarkaEmitOptions withMathPortTanh(boolean port) {
    return toBuilder().mathPortTanh(port).build();
  }

  public VarkaEmitOptions withMathPortExp(boolean port) {
    return toBuilder().mathPortExp(port).build();
  }

  public VarkaEmitOptions withMathPortExpm1(boolean port) {
    return toBuilder().mathPortExpm1(port).build();
  }

  public VarkaEmitOptions withMathPortLog(boolean port) {
    return toBuilder().mathPortLog(port).build();
  }

  public VarkaEmitOptions withMathPortLog10(boolean port) {
    return toBuilder().mathPortLog10(port).build();
  }

  public VarkaEmitOptions withMathPortLog1p(boolean port) {
    return toBuilder().mathPortLog1p(port).build();
  }

  public VarkaEmitOptions withMathPortPow(boolean port) {
    return toBuilder().mathPortPow(port).build();
  }

  public VarkaEmitOptions withMathPortAsin(boolean port) {
    return toBuilder().mathPortAsin(port).build();
  }

  public VarkaEmitOptions withMathPortAcos(boolean port) {
    return toBuilder().mathPortAcos(port).build();
  }

  public VarkaEmitOptions withMathPortAtan(boolean port) {
    return toBuilder().mathPortAtan(port).build();
  }

  public VarkaEmitOptions withMathPortAtan2(boolean port) {
    return toBuilder().mathPortAtan2(port).build();
  }

  public VarkaEmitOptions withMathPortHypot(boolean port) {
    return toBuilder().mathPortHypot(port).build();
  }

  public VarkaEmitOptions withMathPortDispatch(boolean dispatch) {
    return toBuilder().mathPortDispatch(dispatch).build();
  }

  public VarkaEmitOptions withChainCapLongBits(int bits) {
    return toBuilder().chainCapLongBits(bits).build();
  }

  /**
   * The bits of the long vector a session carries in place of its host's
   * ({@code VarkaSessionEmit.longBits}): an explicit {@link #chainCapLongBits} where this option
   * sets one - any nonzero value, since 0, the option's default, is its auto value, "the width
   * this compile emits at" - otherwise the width a lane count pinned by {@link #lanesOverride}
   * bakes ({@link Lane#emitLanes}), or 0 where neither names one or the pinned one is not baked.
   * An explicit setting wins over the width a session carries: {@code VarkaSessionEmit.apply}
   * lays its width over the base options only where the base leaves this option at 0.
   */
  public int pinnedLongBits() {
    if (chainCapLongBits != 0) {
      return chainCapLongBits;
    }
    return lanesOverride == 0 ? 0 : Lane.emitLanes(this, Lane.LONG) * Long.SIZE;
  }

  public VarkaEmitOptions withHeavyGroupOutputs(int outputs) {
    return toBuilder().heavyGroupOutputs(outputs).build();
  }

  public VarkaEmitOptions withPredictGrouping(boolean enabled) {
    return toBuilder().predictGrouping(enabled).build();
  }

  public VarkaEmitOptions withDriverOutputTable(boolean enabled) {
    return toBuilder().driverOutputTable(enabled).build();
  }

  public VarkaEmitOptions withExactGrouping(boolean enabled) {
    return toBuilder().exactGrouping(enabled).build();
  }

  public VarkaEmitOptions withSplitDriver(boolean enabled) {
    return toBuilder().splitDriver(enabled).build();
  }

  public VarkaEmitOptions withSeveralKernels(boolean enabled) {
    return toBuilder().severalKernels(enabled).build();
  }

  public VarkaEmitOptions withElideUnreadLocals(boolean enabled) {
    return toBuilder().elideUnreadLocals(enabled).build();
  }

  public VarkaEmitOptions withPlanSize(boolean enabled) {
    return toBuilder().planSize(enabled).build();
  }

  public VarkaEmitOptions withGroupBudgetUnderPrediction(boolean binds) {
    return toBuilder().groupBudgetUnderPrediction(binds).build();
  }

  public VarkaEmitOptions withMisdescribeDriverBytes(int bytes) {
    return toBuilder().misdescribeDriverBytes(bytes).build();
  }

  public VarkaEmitOptions withForceResidualAt(int position) {
    return toBuilder().forceResidualAt(position).build();
  }

  public VarkaEmitOptions withMisdescribeRollback(int fault) {
    return toBuilder().misdescribeRollback(fault).build();
  }

  public VarkaEmitOptions withExactRefusalStatus(boolean exact) {
    return toBuilder().exactRefusalStatus(exact).build();
  }

  public VarkaEmitOptions withMathUlpContract(boolean contract) {
    return toBuilder().mathUlpContract(contract).build();
  }

  public VarkaEmitOptions withDropStackMaps(boolean drop) {
    return toBuilder().dropStackMaps(drop).build();
  }

  public VarkaEmitOptions withMisdescribeDataBytes(int bytes) {
    return toBuilder().misdescribeDataBytes(bytes).build();
  }

  public VarkaEmitOptions withRangeSets(boolean enabled) {
    return toBuilder().rangeSets(enabled).build();
  }

  public VarkaEmitOptions withSplitConditions(boolean enabled) {
    return toBuilder().splitConditions(enabled).build();
  }

  public VarkaEmitOptions withGroupLocalSlots(boolean enabled) {
    return toBuilder().groupLocalSlots(enabled).build();
  }

  public VarkaEmitOptions withMaterializeChronoPrefix(boolean enabled) {
    return toBuilder().materializeChronoPrefix(enabled).build();
  }

  public VarkaEmitOptions withShareWholeNodes(boolean enabled) {
    return toBuilder().shareWholeNodes(enabled).build();
  }

  public VarkaEmitOptions withValidityByWord(boolean enabled) {
    return toBuilder().validityByWord(enabled).build();
  }

  /**
   * The int-lane constant division's form: the multiply-high through 64-bit lanes that ships
   * (VARKA-149), or, off, the conversion through double lanes - kept as the
   * reference arm the parity benchmark and the differential check it against. The long lane
   * has no wider lane to multiply into and is not affected.
   */
  public VarkaEmitOptions withMulHiDivide(boolean enabled) {
    return toBuilder().mulHiDivide(enabled).build();
  }

  public VarkaEmitOptions withGroupBudget(int budget) {
    return toBuilder().groupBudget(budget).build();
  }

  public VarkaEmitOptions withFusedCeiling(int ceiling) {
    return toBuilder().fusedCeiling(ceiling).build();
  }

  public VarkaEmitOptions withCse(boolean enabled) {
    return toBuilder().cse(enabled).build();
  }

  public VarkaEmitOptions withShareChronoPrefix(boolean enabled) {
    return toBuilder().shareChronoPrefix(enabled).build();
  }

  public VarkaEmitOptions withDenseValidityOnce(boolean enabled) {
    return toBuilder().denseValidityOnce(enabled).build();
  }

  public VarkaEmitOptions withElideChronoMonth(boolean enabled) {
    return toBuilder().elideChronoMonth(enabled).build();
  }

  public VarkaEmitOptions withNeriSchneiderMonth(boolean enabled) {
    return toBuilder().neriSchneiderMonth(enabled).build();
  }

  public VarkaEmitOptions withJulianMap(boolean enabled) {
    return toBuilder().julianMap(enabled).build();
  }

  public VarkaEmitOptions withGuardDayProducers(boolean enabled) {
    return toBuilder().guardDayProducers(enabled).build();
  }

  public VarkaEmitOptions withValidityByWidth(boolean enabled) {
    return toBuilder().validityByWidth(enabled).build();
  }

  public VarkaEmitOptions withValidityOrFirst(boolean enabled) {
    return toBuilder().validityOrFirst(enabled).build();
  }

  public VarkaEmitOptions withValidityByBitmap(boolean enabled) {
    return toBuilder().validityByBitmap(enabled).build();
  }

  /**
   * whether a batch-condemning guard under a {@code CASE}/{@code IF} arm is qualified
   * by that arm's condition, so a lane the condition sends to the other arm cannot decline the
   * batch. Off, the guard condemns from the untaken arm exactly as it did before arm qualification
   * - the reference variant for the A/B, on {@link FloorMod7} 's precedent, and the setting every
   * "unchanged bytes" assertion compares against.
   */
  public VarkaEmitOptions withGuardUnderArm(boolean enabled) {
    return toBuilder().guardUnderArm(enabled).build();
  }

  public VarkaEmitOptions withCheckIntOverflow(boolean enabled) {
    return toBuilder().checkIntOverflow(enabled).build();
  }

  public VarkaEmitOptions withLanesOverride(int lanes) {
    return toBuilder().lanesOverride(lanes).build();
  }

  public VarkaEmitOptions withTruncDate(TruncDateForm form) {
    return toBuilder().truncDate(form).build();
  }

  public VarkaEmitOptions withFloorMod7(FloorMod7 lowering) {
    return toBuilder().floorMod7(lowering).build();
  }

  /** The vector width, in bits, at which an x86 host takes {@link FloorMod7#LOW_PRODUCT}. */
  static final int LOW_PRODUCT_BITS = 128;

  /**
   * The mod-7 lowering a session takes on {@code host} where its options leave the default, or null
   * for the default itself: {@link FloorMod7#LOW_PRODUCT} on x86 at vectors of exactly
   * {@link #LOW_PRODUCT_BITS}, where it took 21% to 47% less time than {@link FloorMod7#MAGIC}
   * for {@code dayofweek}, {@code weekday}, {@code next_day} and {@code trunc} to a week in two
   * runs on an EPYC 7763. At 512 bits {@code weekday} gains too little for the rule, at 256 the
   * form waits for a sweep of stack depths, and no run times it on Arm, whose vectors have 128
   * bits too ({@code sql/varka/plans/m9/VARKA-826.md} 9).
   *
   * <p>The question is the width and not a lane count: a kernel driven at the long lane, such as
   * {@code dayofweek} of a timestamp, has half the lanes of one driven at the int lane. Like the
   * emit level it is the session's to resolve, on the driver: a default of this record that varied
   * by host would make the committed shape hashes and bytes describe one machine.
   *
   * @param host the driver's host
   * @param vectorBits the width of its preferred species, the same for every lane; 0 where it was
   *        not read
   */
  @Nullable
  public static FloorMod7 hostFloorMod7(VarkaHostIsa.Reading host, int vectorBits) {
    return host.x86() && vectorBits == LOW_PRODUCT_BITS ? FloorMod7.LOW_PRODUCT : null;
  }

  /** These options with {@code lowering}, unless they name a mod-7 lowering of their own. */
  public VarkaEmitOptions withHostFloorMod7(FloorMod7 lowering) {
    return floorMod7 == DEFAULTS.floorMod7 ? withFloorMod7(lowering) : this;
  }

  public VarkaEmitOptions withDivision(Division lowering) {
    return toBuilder().division(lowering).build();
  }

  public VarkaEmitOptions withDecimalStore(DecimalStore form) {
    return toBuilder().decimalStore(form).build();
  }

  /**
   * The narrow store's form ({@link #narrowGroupStore}): the masked per-group store that ships,
   * or the combined whole store kept to be measured against it on a host without a predicated
   * subword store.
   */
  public VarkaEmitOptions withNarrowGroupStore(NarrowGroupStore form) {
    return toBuilder().narrowGroupStore(form).build();
  }

  /** The decimal remainder's batch form at two long lanes ({@link #decimalRemainderTwoLane}). */
  public VarkaEmitOptions withDecimalRemainderTwoLane(boolean enabled) {
    return toBuilder().decimalRemainderTwoLane(enabled).build();
  }

  public VarkaEmitOptions withWideConversionForm(WideConversionForm form) {
    return toBuilder().wideConversionForm(form).build();
  }

  public VarkaEmitOptions withRoundToOddByShifts(boolean byShifts) {
    return toBuilder().roundToOddByShifts(byShifts).build();
  }

  public VarkaEmitOptions withNarrowConversionForm(NarrowConversionForm form) {
    return toBuilder().narrowConversionForm(form).build();
  }

  /**
   * The same options as if emitted on a host at this {@code UseAVX} level. It exists so a test
   * and the committed bytes oracle can pin a level rather than inherit the machine's, which is
   * what lets one committed file describe more than one host.
   */
  public VarkaEmitOptions withUseAVX(int level) {
    return toBuilder().useAVX(level).build();
  }

  public VarkaEmitOptions withMisdescribeAdd(boolean misdescribe) {
    return toBuilder().misdescribeAdd(misdescribe).build();
  }

  public VarkaEmitOptions withMisdescribeWordLiveness(boolean misdescribe) {
    return toBuilder().misdescribeWordLiveness(misdescribe).build();
  }

  /**
   * The floating arithmetic's fault injector (milestone 8 row 504): a test asks for one here and
   * compiles and emits under it, rather than planting JVM-wide state (VARKA-548).
   */
  public VarkaEmitOptions withFloatingFault(FloatingFault fault) {
    return toBuilder().floatingFault(fault).build();
  }

  /**
   * The day-time interval lowerings' fault injector (milestone 8 row 504), on the terms of
   * {@link #withFloatingFault}.
   */
  public VarkaEmitOptions withIntervalFault(IntervalFault fault) {
    return toBuilder().intervalFault(fault).build();
  }

  public VarkaEmitOptions withUncountedMainLoop(boolean uncounted) {
    return toBuilder().uncountedMainLoop(uncounted).build();
  }

  public VarkaEmitOptions withDecimalLoad(DecimalLoad form) {
    return toBuilder().decimalLoad(form).build();
  }

  /** The form of every {@code WideMul}'s low word ({@link #decimalWideMulLow}). */
  public VarkaEmitOptions withDecimalWideMulLow(DecimalWideMulLow form) {
    return toBuilder().decimalWideMulLow(form).build();
  }

  /** The form of every partial product's sign word ({@link #decimalSignWord}). */
  public VarkaEmitOptions withDecimalSignWord(DecimalSignWord form) {
    return toBuilder().decimalSignWord(form).build();
  }

  /** Whether per-lane calls run as a scalar strip ({@link #stripCalls}). */
  public VarkaEmitOptions withStripCalls(boolean strip) {
    return toBuilder().stripCalls(strip).build();
  }

  /** How every {@code TableLookup} reads its table ({@link #tableLookup}). */
  public VarkaEmitOptions withTableLookup(TableLookupForm form) {
    return toBuilder().tableLookup(form).build();
  }

  /** How every long-lane {@code ConstDivide} is written ({@link #longDivide}). */
  public VarkaEmitOptions withLongDivide(LongDivide form) {
    return toBuilder().longDivide(form).build();
  }

  /** How a kernel that only copies long columns copies them ({@link #nanosForm}). */
  public VarkaEmitOptions withNanosForm(NanosForm form) {
    return toBuilder().nanosForm(form).build();
  }

  /** The tree of a checked int multiply ({@link #checkedIntMultiply}). */
  public VarkaEmitOptions withCheckedIntMultiply(CheckedIntMultiply form) {
    return toBuilder().checkedIntMultiply(form).build();
  }

  /** Whether the fields of a clock are fractions of a turn ({@link #clockTurns}). */
  public VarkaEmitOptions withClockTurns(boolean turns) {
    return toBuilder().clockTurns(turns).build();
  }

  /** Whether the compiler builds {@code sin} as its port ({@link #mathPortSin}). */
  public VarkaEmitOptions withMathPortSin(boolean port) {
    return toBuilder().mathPortSin(port).build();
  }

  /** Whether the compiler builds {@code cos} as its port ({@link #mathPortCos}). */
  public VarkaEmitOptions withMathPortCos(boolean port) {
    return toBuilder().mathPortCos(port).build();
  }

  /** How many changes of offset a batch's zone nodes follow ({@link #zoneForm}). */
  public VarkaEmitOptions withZoneForm(ZoneForm form) {
    return toBuilder().zoneForm(form).build();
  }

  /** How every step of a zone node is written ({@link #zoneStep}). */
  public VarkaEmitOptions withZoneStep(ZoneStep step) {
    return toBuilder().zoneStep(step).build();
  }

  /** Where a table's gathers have their indices from ({@link #zoneIndex}). */
  public VarkaEmitOptions withZoneIndex(ZoneIndex index) {
    return toBuilder().zoneIndex(index).build();
  }

  /** Whether a step of a zone node may use a vector mask ({@link #zoneStepMask}). */
  public VarkaEmitOptions withZoneStepMask(boolean mask) {
    return toBuilder().zoneStepMask(mask).build();
  }

  /** Whether a local time is stored for the later groups ({@link #materializeZoneLocal}). */
  public VarkaEmitOptions withMaterializeZoneLocal(boolean enabled) {
    return toBuilder().materializeZoneLocal(enabled).build();
  }

  public boolean isDefault() {
    return DEFAULTS.equals(this);
  }

  /**
   * The hand-pinned rendering that reaches the shape hash - never {@code Record.toString}, whose
   * format no JDK promises, for the same reason {@code VarkaVectorIR.canonical} exists. Empty for
   * {@link #DEFAULTS}, so a production hash is the hash of the shape alone; otherwise every
   * field, in declaration order, so two variants can never collide.
   *
   * <p>A field left out would let two option values differing only in it render the same string
   * and share one execution identity in the cache's side table, which is exactly the hazard this
   * class doc describes. {@code VarkaShapeCacheSuite} walks the record's components and fails if
   * one of them cannot change the rendering.
   *
   * <p>It renders from {@link VarkaEmitOption#TABLE}, in its order: the 26 options that predate
   * the tags by position, then each later option's tag - a flag's when it holds the value its
   * {@link VarkaEmitOption.FlagTag} names, a count's or a choice's when it is off its default -
   * so every
   * variant's rendering from before an option existed is unchanged by adding it.
   */
  public String canonical() {
    if (isDefault()) {
      return "";
    }
    var positional = new StringJoiner("|", "opts(", "");
    var tags = new StringBuilder();
    for (var option : VarkaEmitOption.TABLE) {
      switch (option.rendering()) {
        case VarkaEmitOption.Positional _ -> positional.add(option.text(this));
        case VarkaEmitOption.FlagTag _, VarkaEmitOption.CountTag _,
            VarkaEmitOption.ChoiceTag _ ->
            tags.append(option.tag(this));
      }
    }
    return positional + tags.toString() + ")";
  }

}
