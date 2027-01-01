# VARKA-841: The graph beside the compiler, and the kept results

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3.5 of
`VARKA-843.md` (the choice), 3.3 of `VARKA-838.md` (what a condition reads) and the repository's
`AGENTS.md` files. Row O of `PLAN.md`; the design is that plan's 3.3, "Beside today's compiler" and
"Not once per task". Code was read at `fecb500a20f`; nothing was compiled or run. Classes without a
path are in `sql/catalyst/src/main/java/.../codegen/varka`, tests under the same package.*

Two parts. **841a** puts the graph between the compiler and the emitter, behind an emit option that
is off, and keeps its results in the JVM. **841b** is the comparing mode: both kernels run on the
same data, in the suites, in the option matrix and in the nightly fuzzers.

## 1. Where this came from

`PLAN.md` 3.3 and goal G4; decision 8, that a kernel which reaches a limit is emitted as today.

## 2. The admission check, done

1. **There is one gate, and two callers go through it.** A kernel reaches the emitter as a
   `VarkaShapeKey`, through `VarkaShapeCache`. Main code builds such a key in two places:
   `VarkaSizeAdmission.admit` (`codegen/VarkaSizeAdmission.java:98`), when a query is planned, and
   `VarkaEvaluatorBase.shapeKey` (`sql/core`, `:528`), when a task needs its class. Both have the
   compiled projection at hand, and with it the values of the literals. So the graph needs one
   function from key to key, called in both, and neither compilers nor emitter learn of it.
2. **A task compiles again.** Each task's evaluator compiles the expressions and builds the key
   (`VarkaKernelEvaluator.java:197`, `VarkaFilterEvaluator.java:135`). The class comes from the
   cache. The graph's result has to be kept too.
3. **The values of literals are not in the key**, only their count. A condition that read one (a
   guard over `a + 30`) gives a graph that is right for that value only. `VarkaRuleContext.range`
   notes each slot it asks for (row 838b), also when it then answers `Unknown`. Which slots are read
   can depend on the values read before.
4. **The plan's size admission bisects.** It asks for several prefixes of a wide projection, each a
   key of its own (`VarkaExpressionCompiler.java:546`). A decline names outputs, and those leave the
   kernel. So a decline of the *graph's* kernel must never reach it: a query would lose a fused
   output by an option that should only help.
5. **The class name carries the options.** `VarkaShapeCacheImpl.shapeHash` hashes the key's
   canonical text, and `VarkaEmitOptions.canonical` shows each option that is not at its default.
6. **Options that only the compiler reads exist**: `severalKernels`, `splitConditions`. They are in
   the matrix and the fuzzer like the rest (`sql/varka/ADDING_AN_OPTION.md`).
7. **The nightly job reaches neither caller of point 1.** `VarkaIrFuzzSuite` and the small-tree
   suites call `VarkaLoopEmitter.emit` themselves, and `VarkaCoverageCompositionFuzzSuite` compiles
   and then does the same (`:674`). An option alone would make a night pass that never ran the
   graph. But the first two emit every tenth draw again in eight variants, each held against the
   reference (`VarkaVariants.Kind`, `VarkaVariantChecks.variants`, `:121`): a ninth fits.
8. **The width.** The emitter bakes the lane count of the JVM it runs in, or `lanesOverride`. The
   driver's and an executor's classes differ then already, and each emits its own.

## 3. The design

### 3.1 841a: `VarkaGraphKernels`

```java
public final class VarkaGraphKernels {
  /**
   * The key to emit for today's kernel: the graph's choice, or today's own. Never throws for a
   * failure of the graph. The literals are the compile's tables.
   */
  public static VarkaShapeKey keyOf(VarkaShapeKey today, List<Integer> literals,
      List<Long> longLiterals);
  public static Counts counts();         // for tests and benchmarks; a snapshot
  public static void invalidateAll();    // with VarkaShapeCache.invalidateAll in tests
}
```

**The switch** is the emit option `egraph`, a flag, off. Off, `keyOf` returns the object it got, and
no other class of the milestone is loaded. On, it first makes `plain`, the same key with `egraph` at
its default. **The key that is handed on has the option at its default**: where the graph changes
nothing, key, hash, class name and bytes are those of a session without the option, and the two
share one class in the cache.

**What it does**, for a key it has not met:

1. More rows than the limit that starts: `TOO_LARGE`.
2. `plain.load` into a fresh `VarkaNodeRows`, an `EGraph` over its table, a `VarkaRuleContext` with
   the literals, `new Runner(VarkaRules.rules(context), Limits.forKernel(n)).run(graph)`.
3. `Report.stop` other than `SATURATED`: `STOPPED`, today's kernel. (`PLAN.md`: what the graph holds
   by then is right too, but a limit must not decide between forms.)
4. **No class may hold two constants**: one pass over the table. If a class has two literal slots of
   different values, a literal and a fixed word that differ, or `CondConst`s of two truths, the
   outcome is `FAILED`. A constant is never null and never declines, so no input excuses such a
   class: some rule is false, and nothing that the graph found can be trusted. Values are read only
   for a class that holds two slots, and count as read (3.2).
5. `VarkaExtraction.choose`. Any verdict but `CHOSEN`: `plain`.
6. `CHOSEN`: `VarkaShapeCache.admit` is asked for the new key *here*. It builds the bytes, which the
   first task then defines; under test it verifies them. `VarkaEmitDeclined`: `DECLINED`, `plain`.
   So both callers get a key that is known to emit, and point 4 of section 2 cannot arise.
7. **Any other exception, from 1 to 6**: `FAILED`, `plain`. It is caught as in `VarkaSizeAdmission`:
   `NonFatal`, and a log line once per class and frame that threw. A `VerifyError` is rethrown, as
   there: it can only come under test.

The outcome of every key is kept, `FAILED` and `STOPPED` too, so nothing is tried twice.

**The callers.** `VarkaSizeAdmission.admit` builds `key` as today and asks the cache for `keyOf(key,
fused.literals(), fused.longLiterals())`. `VarkaEvaluatorBase.shapeKey` returns `keyOf` of the key
it builds. `kernelIdentity` (`:544`) prints the outputs of `compiled`, beside a hash from the key:
it takes both from the key, so that a log line describes the class that ran. `newRunner` takes the
lane from `compiled`: `VarkaExtraction` refused a kernel driven at another one. Bounds, inputs and
literal tables stay the compile's. A bound of an input that the new form does not read declines a
batch that it could serve: as today, and never wrong.

### 3.2 841a: the kept results

A Guava cache inside the class, as those of `VarkaShapeCacheImpl`, at most 1,024 shapes, the least
used out first: from `plain` to a `Kept`. A `Kept` is one shape's list of results:

```java
private record Result(int[] slots, int[] values, int[] longSlots, long[] longValues,
    Outcome outcome, VarkaShapeKey key) {}
```

*Look up*: the first result whose slots hold today's values. *Miss*: run the graph, and add a result
with the slots of `readInts()` and `readLongs()` and their values. **Why comparing only the slots
that were read is right**: the run is a function of the rows and of the values it reads. It asks for
the first slot whatever the values are, and for each next one depending on those before. A run over
equal values at these slots would ask the same questions and end the same.

- At most 16 results a shape; the oldest goes. A query whose literal changes each time and is read
  by a condition pays the graph each time. That is N5's "new shape", and section 5 counts it.
- `Kept`'s methods are synchronized. The tasks of a stage start together: one runs the graph, the
  others wait for it and find the result.
- The options are in the key, and the width is the JVM's, so one map holds one width.
- The map is not sent anywhere. Each JVM works out its own, and an executor with other vectors may
  choose another form than the driver showed. The answers are the same; EXPLAIN names the driver's.

**Counters**: a `LongAdder` for each outcome, for runs of the graph and for hits.

**After the gate the key of a `Kept` is a pair.** *Nothing of it is built in 841.* From row 847b on
a condition can also rely on what is known of a column, from 848 on what was checked of a batch, and
from 850b on which columns come by distinct value. `keyOf` then gets one argument more,
`VarkaKnown`, and the map goes from `plain` *and* `VarkaKnown`, compared as a whole, to a `Kept`.
The argument above needs that: a run is then a function of the rows, of that value and of the
literals it reads. Every caller changes with it: the two named in 3.1, `anyForm`,
`VarkaVariantChecks`, `VarkaGraphCorpora`, `VarkaCoverageCompositionFuzzSuite`, the overload with a
rule list and row 846's harness (`VARKA-847.md` 3.4 has the table).

### 3.3 841b: the comparing mode

Both kernels, the same data, equal answers in the sense of question 6 of `PLAN.md`, as the
owner answered it: equal validity, equal values where valid, and declines as follows.

*Declines.* A rule may neither add nor take away one. A kernel that answers where `VarkaReference`
raises is wrong, always. A kernel that declines where the reference raises nowhere is wrong too,
with one exception that the emitter has today: a guard inside an arm that a group cannot see is left
unqualified (`Analysis.armChainsIn`, `:909`) and may decline for a lane that does not take the arm.
There the two kernels may differ, since they are grouped differently. Such cases are counted and
printed, and are accepted only for a kernel with a guard under an arm.

**`VarkaGraphKernels.anyForm(VarkaShapeKey today, List<Integer> literals, List<Long> longLiterals,
long seed)`**, package-private, gives a kernel that the graph holds, with a price of 1 to 1,000 a
kind drawn from `seed`, no 2% and no limit of bytes, nothing kept (the overload of `choose`,
`VARKA-843.md` 5). Without it the fuzzers would
prove little: with real prices a rule's form is taken only where it wins, and a wrong rule that
never wins would show up after the prices change.

1. **The fuzzers.** `VarkaVariants.Kind` gets a ninth, last, `GRAPH("the graph's form", false)`. It
   is made in `VarkaVariantChecks.variants`, which has the draw's literals and options: on even
   draws by `keyOf`, on odd by `anyForm`; empty where the outputs are unchanged. **The key is built
   with `egraph` set to true whatever was drawn**, since `keyOf` returns its input otherwise; the
   other options stay as drawn, `gatherOutputs` among them from row 844a on. The check against the
   reference is that of the other eight. So `VarkaIrFuzzSuite` runs it on every tenth draw at night
   and on all in a pull request, and `VarkaVariantSuite` on every small tree up to size 4.
2. **It must have run, on both paths.** The suites print by path how many draws the graph changed,
   and the outcomes. A `FAILED` fails the test at any count. `VarkaIrFuzzSuite` with 10,000
   iterations or more fails if `anyForm` changed none *or* `keyOf` changed none. The small trees
   must change by `anyForm` alone: a tree of four nodes may hold nothing that is 2% cheaper.
3. **Spark itself.** `VarkaCoverageCompositionFuzzSuite` sends each kernel's key through `keyOf`
   before it emits. `varka-fuzz.yml` gets one step more, that suite with
   `-Dvarka.matrix.config=egraph=true` and 200 compositions. The option matrix's configuration
   `egraph=true` runs every suite of `sql/core` against Spark with the graph on.
4. **The corpora.** `VarkaGraphCorporaSuite` runs each line of `corpora.tsv`, its key built with
   `egraph` set to true, through `keyOf` and through `anyForm` with three seeds, and fails if
   either path changed no kernel. Where the kernel differs, both run on one batch of
   `VarkaGateBatch`: with nulls and without, at 1, 63 and 1,024 rows, at the host's lanes and at
   `lanesOverride=4`. **That batch is friendly**: its values are small, and no check trips. So a
   second one is run, of the lane's ends, 0, 1, -1, each bound of a guard in the kernel and the
   values beside it, 1.5e9 and 2e9, in all pairs over the first two columns and drawn for the rest.
   **One row a call**: a decline is one status for the whole batch, so among other rows a guard that
   trips in both kernels would hide the check that only one of them has. A check that was dropped
   wrongly shows only there. The suite prints the outcomes by corpus. What
   becomes of an entry is worked out by `VarkaGraphCorpora.of(entry, options)` (test, public, in the
   package `varka`): outcome, hash today and now, bytes in all and of the widest method, both ways.
   Row 846's harness prints the same as a line an entry, at each width.

### 3.4 What is deliberately unchanged

Compilers, emitter, `VarkaShapeCacheImpl`. No session setting: a user cannot turn the graph on.

### 3.5 Registered op counts

None: with the option off nothing moves. The kernels it makes are 846's subject.

## 4. Files

| file | part | what |
|---|---|---|
| `VarkaGraphKernels.java` (new) | a | 3.1, 3.2 |
| `VarkaEmitOptions.java`, `VarkaEmitOption.java` | a | the flag `egraph`, beside `severalKernels` |
| `codegen/VarkaSizeAdmission.java`; `VarkaEvaluatorBase.java` (`sql/core`) | a | the two calls |
| `VarkaGraphKernelsSuite.java` (test, new) | a | section 5 |
| `VarkaGraphSessionSuite.java` (`sql/core` test, `org.apache.spark.sql.execution`, new) | a | |
| `VarkaVariants.java`, `VarkaVariantChecks.java`, `VarkaVariantCheck.scala` (tests) | b | 3.3 |
| `VarkaIrFuzzSuite.scala`, `VarkaVariantSuite`, `VarkaCoverageCompositionFuzzSuite.scala` | b | |
| `VarkaGraphCorpora.java`, `VarkaGraphCorporaSuite.java` (test, new) | b | |
| `.github/workflows/varka-fuzz.yml` | b | one step |

Hand-kept lists, by `ADDING_AN_OPTION.md`, all in 841a: the six places of step 1; the table entry,
`Reason.REFERENCE`, `new FlagTag("egraph", true)`; the reasons in `VarkaEmitOptionSuite`;
`sql/varka/matrix/option-classes.tsv` (global; read by `keyOf` in `VarkaGraphKernels.java`); `FULL`
in `VarkaTestReach.java`, since it changes a session's kernels. **Not** `C2_OPTIONS`, which are
bytes only, not `pairGroups`, not `streamOptions`. `skips.tsv`: after the first run, for suites that
pin what the emitter does with a given tree; not one skip for a wrong answer.
`core-configs.tsv` is recomputed as step 5 of that document says. In 841b: every `switch` over
`VarkaVariants.Kind`, and the word "eight" in its comments and in `varka-fuzz.yml`.

## 5. Tests, and what each is for

**`VarkaGraphKernelsSuite`** (a):

- **"off, the key is the caller's"**: the same object, and the counters stay at 0.
- **"on without a gain, the kernel is a session's without the option"**: for K3, where the outcome
  is not `CHOSEN`, hash and bytes are those of the default options. It fails if the option stays in
  the key.
- **"a second task does not saturate"**: two calls, one run, one hit; 32 threads at once, one run.
- **"another literal value runs again, an unread one does not"**: a guard over `a + 30`, `a` an int
  column guarded to 0 .. 100 (over a bare column the range would be `Unknown` for every value), with
  30, 31 and 30 again: two runs. A kernel whose conditions read nothing, with three values: one. The
  first half fails if the values are left out of the result.
- **"what was read may depend on what was read"**: a planted condition that reads slot 1 only if
  slot 0 is positive; four pairs of values give the answers of four fresh runs.
- **"every way out is today's kernel"**: one kernel each for `TOO_LARGE` (251 rows), `STOPPED`,
  `DECLINED` (a rule list, given by a package-private argument, that makes a form past a limit) and
  `FAILED` (a rule whose check throws). Each gives the plain key, is counted once, and is not tried
  again.
- **"17 values of a literal keep 16 results"**.
- **"two constants in one class stop the graph"**: a planted rule that calls two literals equal
  gives `FAILED` and today's kernel, for literals of different values; for two slots of one value it
  does not. The same with `CondConst` TRUE and FALSE. Since a `FAILED` fails every suite of 841b at
  any count, the nightly fuzzers raise this alarm too. The idea is Herbie's, which looks for a class
  with two numbers after each round and gives the graph up (`egg-herbie.rkt:1245-1267` at 2f94f24).
  It is cheap and sees few faults: it does not replace a proof.

The rule list comes in by a package-private overload, `keyOf(today, literals, longLiterals,
List<VarkaRule> rules)`, which keeps nothing. Rows 841b and 846a reach it through test classes of
the same package.

**`VarkaGraphSessionSuite`** (a), in a session with the option set by
`VarkaColumnarToRowExec.setEmitOptionsForTesting`: the query `year(add_months(d, k)), month(d)`
over four partitions gives Spark's answer; the graph ran once for its kernels, by the counter; a
decline of the graph's kernel leaves `EXPLAIN` with the same fused outputs as without the option;
the log text of a failing kernel names the hash of the class that ran.

**"no byte moves"** (a): `emitted_bytes.json`, `golden_corpus.json` and `coverage.json` unchanged.

**In 841b**: `VarkaGraphCorporaSuite`, "both kernels answer alike". **Planted**: a rule list with
the false rule `x - y = y - x` must be found by the corpora suite, and by the fuzzer's variant
within 300 draws, or the mode compares nothing. A second planted fault is the one that a review of
rows 838 to 840 found: a rule context without `onIntLane` (the hook of `VARKA-843.md` 5), which
takes the check from `(a + b) + y` of `VARKA-838.md` 2.6. The corpora suite has that kernel as an
entry of its own and must fail for it. A third: with `egraph` left out of the key, both the suite
and the fuzzer must fail for "`keyOf` changed none". "The outcomes add up": every line of
`corpora.tsv` has one.

## 6. The measurement

None. Row 844 times the compile with the option on, row 846 the kernels.

### 6.1 Predictions, registered before the run

1. In K3 under one entry in ten has the outcome `CHOSEN`. No entry has `FAILED`.
2. `anyForm` changes over a third of the fuzz shapes, `keyOf` under a tenth.
3. The first run of the matrix configuration needs under five skips, all in suites that count loops
   or calls of a given tree.
4. The nightly job gets under 10 minutes longer; its limit is 90.

## 7. Risks

1. **Two builds at planning.** The graph's kernel is emitted once in `keyOf`; today's is not emitted
   at all, unless the graph's declines. If the first emission is seen in N5, it is today's cost too.
2. **A lock held while a graph runs** delays other tasks of the same shape, never others. A run is
   bounded by counts.
3. **The driver's memory**: 1,024 shapes with 16 results. A result is a key of a few hundred ints.
   If row 844's numbers show more than 10 MB, the count goes down.
4. **The matrix gets a configuration more**, over every suite. It is in the core list only if the
   recomputation puts it there.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 841a | the graph behind an option, its results kept | about 800 | 843d, 833m | 844a |
| 841b | both kernels on the same data | about 620 | 841a, 845c | 844a |

`PLAN.md` guessed one part. The comparing mode is a part of its own: together they pass 1,000
lines, and the first is green without it, since nobody can turn the option on but a test.

Owner's questions of `PLAN.md`, answered on 1 January 2027: 2(a), a count, is what `Limits` has.
4(b): after a no the graph stays as a test tool, and with it 841b's comparing mode, which then calls
the tool and not an option (`VARKA-846.md` 3.6).

### 8.1 Part 841a, the build sheet

- **Title:** `[VARKA-841] Let an option send a kernel through the graph, once a JVM`
- **Branch:** `varka-841a-graph-kernels`, from master after 843d and 833m merged. **Builder:**
  Opus-class.
- **Size:** `VarkaGraphKernels` 285, option 40, callers 40, suites 375, lists and plan 60.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'new VarkaShapeKey(\|VarkaShapeKey.of(' -- 'sql/*/src/main'` prints the calls in
   `VarkaSizeAdmission` and `VarkaEvaluatorBase`, besides those in `VarkaShapeKey` itself. A third
   caller, of milestone 10's aggregate for example, gets the same call; say so in the report.
2. `git grep -n 'static Choice choose(' -- '*VarkaExtraction.java'` prints one method.
3. `git grep -n 'readInts()\|readLongs()' -- '*VarkaRuleContext.java'` prints both.
4. `git grep -n '"egraph"' -- 'sql/*/src'` prints nothing.

Steps: the option with all its lists; `keyOf` without keeping, with the ways out; the callers; the
kept results; the session suite; `git status` shows no generated file changed; the matrix of the
pull request, and `skips.tsv` where rule and reason allow; section 9.

### 8.2 Part 841b, the build sheet

- **Title:** `[VARKA-841] Run today's kernel and the graph's on the same data every night`
- **Branch:** `varka-841b-comparing-mode`, from master after 841a and 845c merged. **Builder:**
  Sonnet-class.
- **Size:** `anyForm` 60, variant 90, fuzz suites 90, corpora suite 290, workflow 40, plan, row 50.

**B0.**

1. `git grep -n 'UNTAKEN_ARM' -- 'sql/catalyst/src/test'` shows every place that lists the kinds.
2. `git grep -n 'VarkaLoopEmitter.emit(' -- '*VarkaCoverageCompositionFuzzSuite.scala'` shows the
   emissions that get `keyOf`.
3. `VarkaGateBatch` lets a caller read the outputs; if it does not, it gets a method for it.
4. The last ten runs of the nightly end under 75 minutes: `gh run list -R vecbricks/varka
   --workflow=varka-fuzz.yml -L 10`. If not, the new step is a job of its own.

Steps: `anyForm`; the variant, the planted rule first; the counts that fail a night; the corpora
suite, `@VarkaSuite(ownJvm = true)`, since it has two lane widths; the composition suite and the
workflow; one dispatch of the workflow with 10,000 iterations; section 9 with the outcomes by corpus
and the predictions scored.

## 9. Outcome

Not started.
