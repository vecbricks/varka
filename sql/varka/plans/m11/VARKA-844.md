# VARKA-844: Grouping by cost; then the limits

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3.5 of
`VARKA-843.md` (the cost of a kernel) and the repository's `AGENTS.md` files. Row R of `PLAN.md`;
the design is that plan's 3.4, "Grouping", and 3.3, "Limits". Code was read at `fecb500a20f`; the
grouping code is `VarkaLoopEmitter.java`, in rows by then (row 831). Nothing was compiled or run.*

Two parts. **844a** lets an output move to the loop method where it shares the most, so that
`year(d), year(d2), month(d)` splits `d` once. It is an emit option of its own, off. **844b** sets
the graph's limits, once all rules are there, from counts over the corpora and from compile times.

## 1. Where this came from

`PLAN.md` 3.4 and goal G5; item 85 of `m10/SCOPE.md`, step 2. The limitation is written down in the
comment of `groupOutputs` (`:1342`) and pinned by `VarkaEmitterBudgetSuite.scala:172`.

## 2. The admission check, done

1. **How outputs are grouped today.** `groupOutputs` (`:1417`) walks the outputs in the projection's
   order and starts a new method where `admit` (`:1652`) refuses the next. With `exactGrouping` (on)
   the starts come from the best partition into *neighbours* (`bestPartitionStarts`, `:1518`). In
   `year(d), year(d2), month(d)` no partition into neighbours puts the two fields of `d` together.
   So the order is the only thing in the way. Three methods are built, and `month(d)` loads the
   split of `d` that the first one left in memory (`materializeChronoPrefix`).
2. **The order is needed by few.** What is written per method takes lists of output *numbers*, in
   any order: `emitGroupBody` (`VarkaBodyEmitter.java:210`) reads `groups.get(group)`, and
   `Analysis.planMaterialized` (`:1317`) takes the first method that needs a split as its maker,
   wherever it is. What counts on neighbours is in one class, `SizeLoop`, and its helpers:
   `forcedStarts`, `widenedStarts` and `sharingStarts` hold first outputs; `halveGroups` (`:1087`)
   cuts at the middle output; `bestPartitionStarts` and `ExactRuns` (`:1565`) work on positions;
   and `plannedCut` (`:980`) counts the outputs of the first methods, where the compiler then cuts
   the projection.
3. **The caps, and what each stands on.** All were measured, and all must hold for a moved output:

| cap | value | stands on | in the code |
| :--- | :--- | :--- | :--- |
| call sites a method | 93, less a margin of 0.206 | C1 refuses more: row 209 | `CALL_SITE_BUDGET` |
| wide groups only | over 6 outputs | narrow heavy ones settle: row 209 | `HEAVY_GROUP_OUTPUTS` |
| bytes a method | 8,000, less 0.157 | the JIT's own limit | `HUGE_METHOD_LIMIT` |
| outputs that share a split | weight 400 | ladder of row 32; compile time | `FUSED_CEILING` |
| outputs that share nothing | weight 16 | rows 32 and 254 | `GROUP_BUDGET` |
| the driver, its stages | 8,000 bytes | rows 219 and 236 | `plan`, `resizeStages` |
| code and pool of a class | 65,535 | the class file | `overLimits`, `refused` |

   The first five are judged in `admit` and `closes`, and again on the built class. **Nothing but
   these two places knows them.**
4. **What a wrong cap costs is known**: 64 outputs over one date ran 2.6 ns a row in five methods
   and 243.1 in one that passed the call-site cap (`VarkaSharedPrefixBenchmark`'s results).
5. **The fallbacks have an order** (`fallBack`, `:870`): call-site splits rolled back, exact
   grouping dropped, prediction dropped. Each is a step toward the plainest kernel.
6. **The limits stand in one place**, `Runner.Limits.forKernel` (rows 837, 843): 4 times the rows,
   at most 1,000; 8 rounds; no start over 250 rows; 1,000,000 steps of extraction. All are guesses
   from jegg's times.
7. **N4 and N5 have no arm with the graph.** `VarkaFirstRunBenchmark`, `VarkaCompileBenchmark` and
   its cold children (row 845a) time today's compile.
8. **The kernel's lane is not chosen here.** `PLAN.md` 3.6 gives the lane of a value to row 849, and
   `VARKA-843.md` refuses a kernel with another lane, because literal tables and the `run` overload
   follow it. `VARKA-839.md` 7 leaves this row the cost of rules that never fire: 844b measures
   it.

## 3. The design

### 3.1 844a: an order for the grouping, and nothing else

**The grouping stays as it is and gets the outputs in another order.** No second grouping by moves
is written: `admit`, the best partition, the splits and the measured class decide as today. So no
cap can be lost, because none is written again.

**`VarkaOutputOrder`** (new, `varka`):

```java
/** The order in which the grouping should meet the outputs, or null for the projection's. */
static int @Nullable [] of(VarkaNodeRows rows, int[] outputs, VarkaEmitOptions options);
```

1. *Heavy rows*: a `CIVIL` row, or a row whose weight is at least `GROUP_BUDGET`. Two outputs that
   reach the same heavy row belong together, and whatever belongs with one of them too: a
   union-find over the outputs. Lighter rows are not worth a method's shape (`groupOutputs`'
   comment: a shared subchain has paid and has cost).
2. *The order*: the sets by their first output, in a set the outputs in the projection's order. If
   that is the projection's order: null. One output, or no heavy row reached twice: null at once.
3. *The price decides*: `VarkaKernelCost.of` of both orders. The new one is taken if it is cheaper
   by 2% or more, and by the prediction has neither more bytes in all nor a method newly over 8,000;
   where there is no prediction, if it has no more methods. (If the gate finds a kernel that grew
   all the same, its one correction compares the emitted bytes here: `VARKA-846.md` 3.4.)

`PLAN.md` says "outputs may move between methods while the cost falls". Here they all move at once
and the cost must fall. Single moves would each need a grouping of the whole kernel, and what they
could find beyond this, two outputs that share only light rows, is what point 1 leaves out. 844a
prints how often a set is cut in two by a cap; if that is common in K2, single moves are a question
for the row's outcome, not for its code.

**In `SizeLoop`**: a field `int[] order`, null for today. `group()` gives `groupOutputs` the outputs
in that order, so *everything in point 2 of section 2 goes on working on positions*. The groups are
then translated into output numbers once, `toOutputs(groups)`, for `planMaterialized`,
`driverAlone` and `build`. Two places translate back: the outputs named by a decline (`stuck`), and
the first outputs that `VarkaEmitTrace` prints.

**Never a kernel lost.** `fallBack` gets a first step: *the order dropped*, everything afresh, which
is today's emission with all its own fallbacks. `plan` throws a decline of its own, whose cut counts
neighbours: with an order it drops the order instead and the loop goes round again. A decline that
names a single output too large is thrown as today, since no order helps it.

**The option** `gatherOutputs`, a flag, off, beside `exactGrouping`; `Reason.REFERENCE`,
`FlagTag("gatherOutputs", true)`. It works with and without `egraph`. That is what the gate needs:
`PLAN.md` 4 keeps grouping by cost after a no "if it alone passed". Unlike `egraph` it stays in the
shape key, as the emitter reads it.

**With `egraph` on**, `VarkaExtraction` prices both kernels under the key's options, and so under
the gathered order where the option is on, through `VarkaKernelCost.of`. That method asks
`VarkaOutputOrder` first; `of` prices by a private method that takes an order, so the two do
not call each other in a circle.

*After the gate*, row 847c may price a row with no column below it at 0. It does so inside that
private method, on the rows it is given, so the calls of `VarkaOutputOrder` and `VarkaExtraction`
stay as they are, also with the graph off. Nothing of it is built in 844.

### 3.2 844b: arms with the graph

- `VarkaCompileBenchmark`: for each shape two cases more, "a new shape, with the graph"
  (`VarkaGraphKernels.invalidateAll()` before each call) and "a repeated shape, with the graph". The
  cold children get `-Dvarka.bench.egraph=true` for a second set of ten.
- `VarkaFirstRunBenchmark`: a third case, "Varka with the graph". The child `FirstRun` reads the
  same property and calls `VarkaColumnarToRowExec.setEmitOptionsForTesting` with both options on.
- A section "the slowest new shapes": the 20 entries of K1 to K4 with the most rows under the start
  limit, one call each into an empty map, ten times over. Its largest median is N5's "worst".

### 3.3 844b: how the limits are set

**`VarkaGraphLimitsReport`** (test, a suite that prints; asserts only that every entry has an
outcome) runs all of K1, K3 and K4 with `VarkaRules.ALL` and prints by corpus, K2 apart: how many
entries are over the start limit, stopped by rows, by rounds, had extraction stopped; the most rows,
rounds and steps of those that ended; table rows over nodes (`VARKA-837.md` 3.1: over a quarter is
named); and the entries where a rule fired, by rule.

**The rule.** One limit after the other, in this order: rounds, rows, steps, start.

1. **A limit goes up**, to twice its value and once only, if over 1% of the K1 and K3 entries that
   start are stopped by it, *and* the outcome of at least one of these then is `CHOSEN`. Otherwise
   stopping them costs nothing.
2. **Steps** become 4 times the most that an entry needed, rounded up to a power of two.
3. **Then the times.** With all four set: N4, the first run of each size at most 10% over the same
   run without the graph; N5, a new shape at most 0.5 ms more at the median of the
   `VarkaCompileBenchmark` shapes and 5 ms more for the slowest of 3.2; a repeated shape no slower
   than 3% and the A/A's widest change. (The numbers are answer (a) to question 1 of `PLAN.md`,
   given on 1 January 2027.)
4. **If a time does not hold**, one after the other until it does: the rules that fired in no entry
   get into a list `VarkaRules.IDLE`, which `rules(context)` leaves out, unless `LEFT_IN_ANYWAY`
   (row 840) names them. They stay in `ALL`, with their proofs, because the suites of rows 838 and
   839 state with them what the compiler does (`VARKA-840.md` 5), and take `ALL`. Then the start
   goes to 125 rows; the most rows to 500. If N4 fails still, the row reports it and the lead asks
   the owner: `PLAN.md` 7 names the way out, the graph behind the first batches, and does not plan
   it. A second way, in case the owner asks: Cranelift keeps its graph cheap with three limits of
   five, on the matches of a value, the forms in a class and the depth of rewriting
   (`cranelift/codegen/src/egraph/mod.rs:138`, `:141`, `:401` at 85de7f2). Ours have no cap on the
   forms of a class, since a kernel is compiled once and run many times.

**If the start changes**, the number stands in `Runner.Limits`, in `RunnerSuite` ("a kernel of 250
rows starts and one of 251 does not"), in the `TOO_LARGE` test of row 841, and in `PLAN.md` 3.3 and
4. `corpora.tsv` has the rows of each entry and not the limit, so it does not move, but the count of
K2 entries under it does: **if fewer than 52 are left, the owner is asked before row 846 starts**.

### 3.4 What is deliberately unchanged

`admit`, `closes`, `bestPartitionStarts`, both size tables and every constant of 2.3. With both
options off, every byte.

### 3.5 Registered op counts

None with the options off. Under `gatherOutputs`, `year(d), year(d2), month(d)`: two loop methods,
two splits, no scratch.

## 4. Files

| file | part | what |
|---|---|---|
| `varka/VarkaOutputOrder.java` (new) | a | 3.1 |
| `varka/VarkaLoopEmitter.java` | a | `order` in `SizeLoop`, `toOutputs`, the comment at `:1342` |
| `varka/VarkaKernelCost.java` | a | a price for a given order |
| `varka/VarkaEmitOptions.java`, `VarkaEmitOption.java` | a | the flag |
| `VarkaOutputOrderSuite.java` (test, new), `VarkaEmitterBudgetSuite.scala` | a | section 5 |
| `VarkaCompileBenchmark.java`, `VarkaFirstRunBenchmark.java` (tests) | b | 3.2 |
| `VarkaGraphLimitsReport.java` (test, new) | b | 3.3 |
| `varka/egraph/Runner.java`, its suite; `varka/VarkaRules.java` | b | the numbers |

Hand-kept lists, 844a, by `sql/varka/ADDING_AN_OPTION.md`: its step 1 and 2; the reasons in
`VarkaEmitOptionSuite`; `sql/varka/matrix/option-classes.tsv` (global, `VarkaLoopEmitter.java`, as
`exactGrouping`); **`pairGroups`** of `VarkaEmittedBytesSuite.scala`, in the group that has
`exactGrouping` (`:1292`); not `C2_OPTIONS`, not `FULL`, not `streamOptions`. `core-configs.tsv` is
recomputed. No generated file moves.

## 5. Tests, and what each is for

**`VarkaOutputOrderSuite`** (a, `ownJvm`):

- **"any order gives the same answers"**, the first test written: 200 shapes of K1 with two outputs
  or more, each emitted under three random orders by a package-private entry, against
  `VarkaReference` with nulls and without. It finds a place that counts on neighbours and that 2.2
  missed. Planted: `toOutputs` left out must fail it.
- **"every cap holds under every order"**: for these kernels and all of K2 under `gatherOutputs`: no
  method over 8,000 bytes, none over 93 call sites unless the group has at most 6 outputs and was
  not widened, no group over the fused ceiling with two outputs that add weight. The same test runs
  over today's grouping, and what it allows there it allows here.
- **"a kernel that emits today emits gathered"**: K1 whole, with the shapes past the driver's
  ceiling: no decline that today has not, and equal named outputs where both decline. It fails if
  the first step of `fallBack` or the case in `plan` is missing; two shapes are written for that.
- **"the 64 outputs over one date keep their five methods"** (2.4).
- **"an order that saves nothing is not taken"**: outputs that share only light rows; outputs
  already side by side; a kernel where the price of both is equal.

**`VarkaEmitterBudgetSuite`** (a), at the pinned limitation: the assertion `=== 3` stays, for the
option off, with a comment that says so. Beside it, with `gatherOutputs`: 2 loop methods and no
scratch, for the three outputs in each of their six orders. `:1599`, which materializes over three
groups, has its groups forced by options, and stays.

**The fuzzers** draw `gatherOutputs` from the day it merges, since the emitter reads it.

**844b**: `RunnerSuite` with the numbers set; a dry run of each new benchmark case. For the
benchmark's arms, "the arm with the graph ran the graph": the counters of row 841 moved in the new
cases and not in the old ones.

## 6. The measurement

**844a**: timing whole corpora with both options is the gate's business (row 846). For this part
three pairs in `VarkaGroupingBenchmark`: `year(d), year(d2), month(d)`; eight fields of
two dates in turn; and the 64 outputs of 2.4 in an order that mixes them with 64 of another date.
Off against on, once at 256, once at 128 and once at 512 bits:

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=VarkaGroupingBenchmark

with `-f extra-java-options=-XX:MaxVectorSize=16`, and with `-f expected-cpu="AMD EPYC 9V45"` for
512 bits. **If one of the three is slower gathered** at a width by over that width's `t` of
`PLAN.md` 4, the price is wrong there; the part merges with the option off and section 9 gives the
pair to row 846, which may correct one price.

**844b**: `VarkaCompileBenchmark` and `VarkaFirstRunBenchmark`, one run each per setting tried, at
most four settings, with the same command. Both arms are in one run, on one machine.

### 6.1 Predictions, registered before the run

1. `year(d), year(d2), month(d)` runs 10% to 25% faster gathered: one loop and the loads of six
   vectors less. Eight fields of two dates in turn: 20% to 45%.
2. In K2 the order changes 20 to 60 of 259 entries, all in the interleaved and mixed families, and
   in K3 none.
3. Under 1% of K1 is stopped by rounds, under 5% by rows; the swaps are the reason where it is.
4. N4 holds at every size with under 5%. The slowest new shape takes 3 to 8 ms more: this is the
   number most likely to fail, and the start limit of 125 then the likeliest answer.

## 7. Risks

1. **More outputs in a method keep more values alive.** The caps on call sites and bytes do not see
   it; the price does only if row 842 needed `spill`. The benchmark's third pair is there for that.
2. **The debug text and the trace** name outputs by number. Only the order of methods changes.
3. **A rule set idle in 3.3** still has its proof and its tests, and no query uses it. Row 846
   judges the rules that run.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 844a | the order of outputs by cost | about 700 | 843d | 840, 841 |
| 844b | arms with the graph, and the limits | about 500 | 844a, 841a, 840c, 845a | 841b |

`PLAN.md` lets the row wait for 840 and 841. 844a needs neither, only the cost of 843d, so it can be
built beside them.

Owner's questions of `PLAN.md`, both answered (a) on 1 January 2027: 1 gives the numbers of 3.3; 2
says that `Limits` holds counts alone.

### 8.1 Part 844a, the build sheet

- **Title:** `[VARKA-844] Let outputs that share a date share a loop wherever they stand`
- **Branch:** `varka-844a-gather-outputs`, from master after 843d merged. **Builder:** Opus-class.
- **Size:** order 130, emitter 90, cost 20, option 40, suites 330, benchmark 40, lists, plan 50.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'forcedStarts\|widenedStarts\|sharingStarts\|plannedCut(' --
   '*VarkaLoopEmitter.java'`: each use is in `SizeLoop` or in a method that 2.2 names. A use
   elsewhere is a place that counts on neighbours: add it to 3.1's list, and go on.
2. `git grep -n 'static VarkaKernelCost of(' -- '*VarkaKernelCost.java'` prints one method.
3. `git grep -n '=== 3)' -- '*VarkaEmitterBudgetSuite.scala'` prints the pinned limitation.

Steps: `order` in `SizeLoop` with the random orders of the first test, no option yet; the fallbacks
with their two shapes; the option and its lists; `VarkaOutputOrder`; the caps' test; the pinned
suite and the comment of `groupOutputs`; the benchmark, dispatched; section 9.

### 8.2 Part 844b, the build sheet

- **Title:** `[VARKA-844] Set the graph's limits from what the corpora need and what they cost`
- **Branch:** `varka-844b-limits`, from master after 844a, 841a, 840c, 845a merged. **Builder:**
  Sonnet-class.
- **Size:** benchmark arms 170, slowest shapes 60, report 180, limits and tests 30, plan, rows 60.

**B0.**

1. `git grep -n 'static Limits forKernel' -- '*varka/egraph/Runner.java'` prints one method.
2. `git grep -ln 'class FirstRun\|class ColdCompile' -- 'sql'` prints two files.
3. `git grep -n '\b250\b\|\b251\b' -- '*varka/egraph/*' '*VarkaGraphKernels*'` shows the places of
   the start limit; 3.3 names those known now.

Steps: the arms, dry run in CI; the report; the rule of 3.3 step by step, each step's table kept;
the dispatches; the numbers in `Limits`; `PLAN.md` 3.3 and 4 if a number changed; section 9 with the
final counts of entries that reach a limit, the times of N4 and N5, and the predictions scored.

## 9. Outcome

Not started.
