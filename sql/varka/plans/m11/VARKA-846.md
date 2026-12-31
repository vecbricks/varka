# VARKA-846: The gate

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3.4 of
`VARKA-845.md` (the harness) and the repository's `AGENTS.md` files. Row T of `PLAN.md`; the rules
are that plan's section 4, made exact here. Code was read at `fecb500a20f`; nothing was run. Changed
on 1 January 2027 for the owner's answers to questions 4 and 8 of `PLAN.md`: the gain is judged at
512 bits (3.2, 3.3, 3.9), and after a no the graph stays as a test tool (3.6).*

One part to measure and to answer, and one after the owner's word. **846a** gives the harness its
two compilers, runs everything, and commits one table that a script fills and judges. **846b** turns
the graph on, or takes it out by the list of 3.6.

## 1. Where this came from

`PLAN.md` 4 and goals G4 and G5; item 174 of `m10/SCOPE.md`.

## 2. The admission check, done

1. **The harness has one place to change**, `arms(Entry)` of `VarkaEGraphGateBenchmark` (row 845c),
   but not only that one, as `VARKA-845.md` 3.4 has it. Three things more are needed:
   - it draws at most 300 entries, and only then would shapes with equal bytes drop out. `PLAN.md`
     says that these are not timed and that the draw is from *the rest*. They must go first;
   - it skips an entry whose shape was taken. Its result belongs to every entry of that shape, or a
     K4 entry which repeats one of K2 would count as not better;
   - it can be told to time a list, for the two more runs of the suspects and of K4's best.
2. **`PLAN.md` keeps "grouping by cost if it alone passed N2 to N5".** So grouping needs a run
   without the graph: a third arm. `gatherOutputs` is an option of its own (row 844a).
3. **What N1 can see at night** is settled by row 841b: the fuzzers run the graph's kernel, count
   the draws that it changed, and a night with none fails.
4. **N4 and N5 have their cases** since row 844b, both arms in one run.
5. **`PLAN.md` leaves open**: at which width N6 is counted; what an unsettled time means; whether
   the seven nights start again after the correction; which correction; and what is done on a yes.
   3.3 to 3.5 settle these. None needs a look at the numbers first.

## 3. The design

### 3.1 The arms

A system property, `-Dvarka.egraph.arms`, with three values. A is always today: both options off.

| value | B | used for |
| :--- | :--- | :--- |
| `same` | A's bytes in a second class | `t`, as row 845c |
| `graph` | `egraph` and `gatherOutputs` | **the gate** |
| `gather` | `gatherOutputs` alone | 3.6, only after a no |

B's key comes from `VarkaGraphKernels.keyOf`, with the entry's literals, as in a query.

**The harness's run**, with `graph` or `gather`:

1. Every entry of `corpora.tsv` is emitted under both, and one line is written with `note`: `bytes`,
   corpus, id, width, outcome, hash A, hash B, bytes in all A and B, widest method A and B. This is
   `VarkaGraphCorpora.of(entry, options)` (row 841b), with both options of B. A kernel that B
   declines and A does not cannot be: `keyOf` gives A then.
2. Entries with equal bytes are finished. An entry over the start limit skips the graph, but
   `gatherOutputs` may still change it.
3. Of the rest, by shape and not by entry: K2 and K4 first, then the others, as row 845c draws them,
   300 at most.
4. They are timed as in the A/A run. The `gate` line gets a last column, `needs`: the rules without
   which the key is another, found by leaving out one running rule at a time:
   `VarkaGraphCorpora.without(entry, options, rule)`, a public method of that test class, which 846a
   adds. It calls the package-private `keyOf` with a rule list (row 841a); the benchmark is in
   another package. It is worked out after the timing.

`-Dvarka.egraph.only=<file>` times the shapes of a committed list instead of 3.

### 3.2 The runs

All on the gate's commit, the head of 846a's pull request; `<n>` is its number.

**G0, before the pull request is opened.** Seven scheduled runs of `varka-fuzz.yml` are green, on
commits with the same graph: no change since the first of them in `varka/egraph/`, in
`VarkaRule*.java`, `VarkaGraphKernels.java`, `VarkaExtraction.java`, `VarkaKernelCost.java`,
`VarkaNodeTimes.java`, `VarkaOutputOrder.java`. A night that failed for a reason outside the graph
does not count, and the next one takes its place. They are listed with:

    gh run list -R vecbricks/varka --workflow=varka-fuzz.yml --event=schedule -L 30 \
      --json databaseId,createdAt,headSha,conclusion

A mismatch found before the pull request is opened is a fault that is repaired like any other, and
the count of nights starts again.

**G1, K1 to K4.** Twice at each width, six dispatches. At 256 bits:

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=VarkaEGraphGateBenchmark \
      -f extra-java-options="-Dvarka.egraph.arms=graph"

for 128 bits with `-f extra-java-options="-Dvarka.egraph.arms=graph -XX:MaxVectorSize=16"`, and for
512 bits the command as it is with `-f expected-cpu="AMD EPYC 9V45"`, or the class that row 845c
named in its place.

*A run that draws another CPU* stops before it builds, and the workflow
`varka-bench-cpu-retry.yml` sends it again an hour later, six attempts in all. So each run is
dispatched once and nobody loops over it by hand. After the sixth attempt it is dispatched again a
day later; after three days the rule of `PLAN.md` 4 names another class. **Then the A/A of row 845c
is sent again on that class, twice, the 512-bit prices of row 842 too, and only then G1 at 512
bits**: `t` and the prices belong to a machine. The script refuses a set whose 512-bit files are of
two classes, and one whose `t` is of another class than its runs.

**G2, a second look**, two more runs at a width with `-Dvarka.egraph.only=` and a committed list
added, for what the script names:

- the *suspects* of N2, at any width: `sql/varka/egraph/gate/suspects-<width>.tsv`;
- the *entries of K4 that were better in both runs at 512 bits*:
  `sql/varka/egraph/gate/better-512.tsv`. This is always sent, if there is one entry.

Both lists of 512 bits go into the same two runs.

**G3, the compile.** `VarkaFirstRunBenchmark` and `VarkaCompileBenchmark`, two runs each, the first
command without `extra-java-options`.

The commit of the lists moves the head. Between the commits of the runs only files under
`sql/varka/egraph/gate/` may differ; the script reads the commit from each run's provenance and
refuses the set otherwise. **So the results files are committed after the last run**; until then the
script reads them from the runs' artifacts.

A run that failed or was cancelled is sent again. **A run that ended is never repeated or left
out**, whatever it says.

### 3.3 The rules, made exact

`t` is the number that row 845c wrote into `PLAN.md` 4 for the width at hand. A ratio is B/A of a
`gate` line.

| | holds if | read from |
| :--- | :--- | :--- |
| N1 | `VarkaGraphCorporaSuite` is green at the gate's commit, with B's options; seven nights | CI |
| N2 | at 512, 256 and 128 bits: no shape has a ratio over `1 + t` in all four runs of one width |
G1, G2 | | N3 | at each of the three: no entry has more bytes in all, and none a method over 8,000
where A has none | `bytes` |
| N4 | no size has a median first run over 1.10 of today's in both runs | G3 |
| N5 | a repeated shape, a new one and the slowest one: see below | G3 |
| N6 | at 512 bits: K2: 26 entries or more; K4: one or more | G1, G2 |

- *N1*: row 841b runs the corpora with `egraph` alone. 846a adds to `VarkaGraphCorporaSuite` the
  kernel that the gate times, `egraph` with `gatherOutputs`, over all of K1, K3 and K4, on the same
  two batches, with a changed count above zero. The fuzzers draw `gatherOutputs` beside it.
- *N4*: a size fails only if it is over the limit in both runs, as in N5. One run over is printed.
- *N2*: suspect is a shape with a ratio over `1 + t` in both runs of G1 at one width. A shape that
  row 845c flags as unsettled is judged like the rest; the table marks it.
- *N5*: for each shape of `VarkaCompileBenchmark`, in both runs over its limit is a failure. The
  repeated shape: 1.03, or the widest change of the A/A pair of row 845a if that is more. The new
  shape: the median over the shapes of B less A at most 0.5 ms. The slowest: at most 5 ms.
- *N6*, **at 512 bits alone** (question 8 of `PLAN.md`, the owner's word). An entry of K2 is better
  if its shape has a ratio of at most `1 / (1 + max(t, 0.05))` in both runs of G1 at 512 bits. 26
  are asked. An entry of K4 must be better in both runs of G1 **and in both of G2**: 3.9 says why,
  and one is asked. Entries, not shapes, are counted; an entry with equal bytes at 512 bits counts
  as not better, and so does one over the start limit, as `PLAN.md` 4 says, also if grouping alone
  made it faster. The same counts at 256 and at 128 bits are printed and decide nothing: a shape
  that gains at 256 bits and not at 512 does not count.
- An entry whose data makes a kernel decline (row 845c's list) has N1 and N3 only.

**All six hold: the answer offered is yes. N1, N4, N5 or N6 fails: no.** N2 or N3 fails: 3.4.

### 3.4 The one correction

It is made once for the whole gate, for N2 and N3 together, and only if N1, N4, N5 and N6 hold.

1. If one rule is in `needs` of every entry that failed, that rule goes
   into `VarkaRules.IDLE` (row 844b).
2. Else, for N2, one price: for each failing shape the script prints measured B less A and the
   model's, feature by feature; the feature whose price, set right, puts the most failing shapes
   back to A is corrected, to the value that does it. It is written as a line `corrected` into
   `node_times.tsv`, and `check` of row 842 must still pass.
3. Else, for N3, **emitted bytes take the place of predicted ones, in both places that choose**: the
   limit `LARGER` of `VarkaExtraction`, for the new key and today's, and the choice of an order in
   `SizeLoop` (`VARKA-844.md` 3.1), which then builds the class in both orders and keeps the new one
   only if it is not larger and no method is newly over 8,000 bytes. A kernel can grow by either.
   The second build is paid only where an order is offered; N5 is measured again with it.
4. **More than one of these is not a correction but a no.**

Then *everything* is measured again: seven new nights, since other kernels come out; G1 to G3; the
table a second time, beside the first. **These nights are dispatched on the correction's commit**: a
schedule runs on the default branch only, and the correction is not merged before the answer. The
branch is on the personal fork, where the workflow may be dispatched too. Seven runs, `<k>` from 1
to 7, each with a seed of its own, since the default seed is the date:

    gh workflow run varka-fuzz.yml -R <fork> --ref varka-846a-gate -f seed=846<k>

They are the scheduled job's full volume and may run side by side. `nights.tsv` has their ids. A
second failure of anything is a no.

### 3.5 The table, and who decides

**`dev/varka_egraph_gate.py verdict <results files>`** reads the runs and prints the table below and
one word, `YES`, `NO` or `CORRECT`. It is committed as `sql/varka/egraph/gate/verdict.txt`, and
stands in section 9 and in `PLAN.md` 4.

| | limit | 512 bits | 256 bits | 128 bits | holds |
| :--- | :--- | :--- | :--- | :--- | :--- |
| CPU class; `t` | - | | | | |
| N1 mismatches; nights | 0; 7 | | | | |
| N2 shapes timed; suspect; failed | failed 0 | | | | |
| N3 larger in all; newly over 8,000 | 0; 0 | | | | |
| N4 worst size, run 1 and 2 | 1.10 | - | | - | |
| N5 repeated; new, median; slowest | 1.03; 0.5 ms; 5 ms | - | | - | |
| N6 K2 better, of 259; K4 better | 26; 1 | | for the record | for the record | |
| for the record: equal bytes; not timed, declines | - | | | | |

Below it: every failed shape, the ten best and the ten worst ratios with their hashes, and the
better entries by rule in `needs`, with "grouping alone" where no rule is needed.

**The limits are arguments**, with the owner's answers of 1 January 2027 to `PLAN.md` 8 as defaults:
question 1, `--first-run 1.10 --new-median 0.5 --new-worst 5`; question 3, `--k2 26 --k4 1`;
question 8, `--gain-width 512`. The answers to 2, 6 and 7 were the recommended ones and need no
argument. The command and its arguments are printed above the table.

The owner decides, with the table. The pull request says what the script says and adds no reading.

### 3.6 After the answer: 846b

**On a yes** (question 9 of `PLAN.md`), 846b makes `egraph` and `gatherOutputs` the default:
`DEFAULTS`, the two tags turned round (`noEgraph`, `noGather`), the generated files by
`dev/varka_regen_generated.sh --all`, the pinned suites, `docs/sql-varka.md` if a figure moves. A
suite that `skips.tsv` skipped under `egraph=true` pins what the emitter does with a given tree: it
now sets the option to off itself, and its line goes. `PLAN.md` gives this step to no row, though
rows 847 to 851 build on a graph that runs.

**On a no**, one dispatch of G1 a width and run with `arms=gather`, G3 the same, and the script on
them: `gatherOutputs` stays if N2 to N5 hold, and then becomes the default. Then **the graph moves
to the test tree and becomes a tool** (question 4, answer (b)). The list, callers first, each step
compiling:

1. The last commit that has the graph in main is written into `PLAN.md` 4, with `verdict.txt`.
2. *Main lets go of it.* The calls in `VarkaSizeAdmission` and `VarkaEvaluatorBase`; the option
   `egraph` with all lists of `VARKA-841.md` 4, its lines in `skips.tsv` and `core-configs.tsv`.
3. *What moves to the test tree, in the packages it has*: `EGraph`, `Ints`, `Pattern`, `Matches`,
   `Matcher`, `Rule`, `Condition`, `Runner`, `Extractor`, `Selection`, `Descent`; `VarkaRules`,
   `VarkaRule`, `VarkaPatterns`, `VarkaRuleContext`; `VarkaExtraction`; and of `VarkaGraphKernels`
   the way from a key to the chosen key, without the map of kept results. `VarkaKernelCost` and
   `VarkaNodeTimes` stay in main if `gatherOutputs` stays, which reads them, and move too otherwise,
   and `VarkaOutputOrder` and that option go. The script of row 842 writes `VarkaNodeTimes.java` to
   the place where it then is. **`NodeTable` stays in main**: the whole compiler stands on it.
4. *What stays where it is*, since it is in the test tree and still holds the tool to the truth: the
   suites of the graph with `Terms`, `NaiveGraph`, `traces` and `gym`; `VarkaRuleProofs`,
   `VarkaRulesSuite`, `VarkaRuleDraws`, `VarkaRuleCountsSuite`, the files `rules_*.smt2` and
   `rule_congruence.smt2`; `VarkaRewritesSuite` with `rewrite_exceptions.tsv`; the variant `GRAPH`
   of the fuzzers and the step in `varka-fuzz.yml`; `VarkaGraphCorpora` and its suite;
   `VarkaRulePairsBenchmark`; `dev/varka_jegg/` and its two scripts; all results files and
   `sql/varka/egraph/gate/`. They set `egraph` no longer: they call the tool.
5. *What goes*: `VarkaGraphSessionSuite` and the kept results with `VarkaGraphKernelsSuite`'s cases
   about them, since no query meets the graph; the graph's cases in the two compile benchmarks;
   `VarkaGraphLimitsReport`; `VarkaEGraphGateBenchmark` stays, as the way to time a find.
6. A field of a date as a value (840b) stays in main as a kind that no compiler builds and no kernel
   has, for the rules of 840c need it. The cut of the two emitters stays: it moved no byte.
7. The licence. The paths of the moved files leave `LICENSE-binary`, since a binary has no test
   files, and are corrected in `LICENSE`. `licenses/LICENSE-egg.txt` stays, and so do the entries
   for `gym` and `traces` in `dev/.rat-excludes` and `.gitattributes`.
8. Rows 847 to 851 and row 877 are marked withdrawn; milestone 12's plan is told to use its fixed
   rule.
9. **The tool**: `VarkaMissedRewrites` (new, test tree), a report as `VarkaGraphLimitsReport` was.
   For each line of `corpora.tsv` it saturates, extracts and prices, and prints a line for each
   kernel for which the graph holds a form at least 2% cheaper: corpus, id, the two prices, the
   rules without which it is not found (3.1, `needs`). It runs once a week beside the other weekly
   suites and its count goes into the run's summary. It fails only if a rule or a proof fails, never
   for a find. **A find becomes a row** when `VarkaEGraphGateBenchmark` with `-Dvarka.egraph.only=`
   has timed the two kernels and the new one is faster by more than `t` at 512 bits and not slower
   at 256 and 128.

The step that moves files counts nearly nothing by the size check; the rest is about 350 lines, 200
of them step 9. Steps 1 to 8 are one pull request, 9 is a second one, 846c.

**A rule that won** is one in `needs` of an entry that is better by N6's measure. Each gets a row of
its own, an ordinary rewrite in its compiler. Its proof stays where it is, in the files of step 4.
Whether it is worth building is that row's question.

*Until 1 January 2027 this section took the graph out of the tree, with its rules, proofs and tests.
The owner chose the other answer.*

### 3.7 What is deliberately unchanged

In 846a all of `src/main`, but for a correction.

### 3.8 Registered op counts

None in 846a. On a yes 846b's are in the generated files.

### 3.9 The chance of a wrong answer

*Simulated again on 1 January 2027 for the gain at 512 bits; the table of 28 December 2026, for a
gain at 256 and at 128 bits together, is in this file's history.* The script is that of section 10,
seed 846, 4,000 gates a case. *The noise is a guess*, since no A/A run exists yet: 80% of shapes
vary by 0.7% from run to run, 15% by 3%, 5% by 8%. Neighbouring cases of the repeated EPYC 7763
files (`*7763*-2-results.txt`) move against each other by about that much, 0.6% in the middle and 7%
at the worst tenth. The table is for 150 shapes of K2 and 150 of K4 that differ, with the noise
halved and doubled beside it. N1, N3, N4 and N5 are taken to hold.

| truth, at 512 bits; nothing gains below | YES at half the noise | at the noise | at double |
| :--- | ---: | ---: | ---: |
| no gain anywhere | 0 | 0 | 0 |
| 60 of K2 gain 30%, none of K4 does | 0.0015 | 0.018 | 0.024 |
| the same, with no second look at K4 | - | 0.23 | 0.26 |
| 26 of K2 and one of K4 gain just the limit | 0 | 0 | 0 |
| 40 of K2 and three of K4 gain 10% | 0.94 | 0.69 | 0.19 |
| the same, 20% | 0.93 | 0.84 | 0.71 |
| the same, 30% | 0.93 | 0.85 | 0.84 |

- **A false YES**: 0 of 4,000 with no gain, so under 0.1%. The worst case is the second row, at most
  3% over the splits tried (100 of K2 and 200 of K4 at double noise). **Without the second look at
  K4's entries it is up to 31%**, as one of 200 noisy shapes is easily lucky. When the gain was
  asked at two widths, the same entry at both was the guard; with one width the two more runs of G2
  are.
- **A false NO with a gain just at the limit: 100%.** Each of 26 shapes must pass two runs, and at
  the limit each run is a coin. This is the rule of `PLAN.md` and not an accident: a yes needs a
  gain well over the limit.
- **With a clear gain of 20% or 30% the first answer is not yes about 15 times in 100**, nearly all
  of it N2 stopping a gate by chance, which gives `CORRECT` and not `NO`. It was 4 with two widths:
  the third width is one more place where a shape can look slower. So a `CORRECT` with a single
  failing shape is what to expect, and 3.4 is no formality.
- Under double noise a true gain of 10% is missed 4 times in 5, since `t` rises with the noise.
  **When row 845c has run, 846a puts its measured spread, by width, into the script and runs it
  again before G1.** If a false YES then is over 5%, the owner is told before anything is timed.
- Not simulated: a shape truly slower by exactly `t` passes N2 15 times in 16 at a width. N2 finds
  slowdowns clearly over `t`, and the table lists the ten worst.

## 4. Files

| file | part | what |
|---|---|---|
| `VarkaEGraphGateBenchmark.java` (catalyst test) | a | 3.1 |
| `VarkaGraphCorpora.java`, `VarkaGraphCorporaSuite.java` (test) | a | `without`; B's options |
| `dev/varka_egraph_gate.py` (new) | a | `verdict`, `suspects`, `--self-test` |
| `sql/varka/egraph/gate/`: `verdict.txt`, `nights.tsv`, `suspects-*.tsv`, `better-512.tsv` (new) |
a | the record |
| results under `sql/catalyst/benchmarks`, `sql/core/benchmarks` | a | |
| see 3.6 | b, c | |

`dev/varka_egraph_gate_t.py` stays; the new script takes its reader of `gate` lines from it. Hand
kept lists in a: `sql/varka/.gitattributes`, `/egraph/gate/** linguist-generated`. No option, no
config.

## 5. Tests, and what each is for

- **`dev/varka_egraph_gate.py --self-test`**, on small files written in the script. One set where
  all six hold gives `YES`. Then for each of the six rules one number is moved just past its limit,
  and the answer changes: `NO`, or `CORRECT` for N2 and N3. Further: slower in three runs of four
  does not fail N2; an entry of K4 with the shape of a K2 entry gets its result; an entry with equal
  bytes counts as not better and stays in the 259; 25 at 512 bits is `NO` with 60 at 256, and 26 at
  512 is enough with none at 256; a shape slower at 128 bits alone fails N2; a missing run is an
  error and no answer, and so are two runs whose commits differ in more than `gate/`, two 512-bit
  runs of two CPU classes, and a `t` of another class; each argument of questions 1, 3 and 8 changes
  the answer; a size over 1.10 in one run holds N4, in both runs fails it; an entry of K4 better in
  three runs of four does not hold N6.
- **"the harness with `same` is row 845c's"**: a dry run gives the same list of shapes as the
  committed A/A results, less nothing.
- **"the shapes that are timed differ"**: a dry run with `graph` lists no shape with equal bytes,
  and every entry has one `bytes` line. Planted: with no rule in `ALL` and `gather` off it times
  nothing and says so.

## 6. The measurement

The runs are in 3.2: six of G1, two to six of G2 and four of G3, so 12 to 16 dispatches, each under
the job's limit of 355 minutes as row 845c measured one. Two at a time, that is a week with nothing
repeated, the waiting for a 9V45 included, and the nights before.

### 6.1 Predictions, registered before the run

Those of `PLAN.md` 4, with numbers: N1 and N5 hold at once. N2 has 1 to 6 suspects a width and fails
in one or two shapes: one correction. N3 fails in under ten entries, by under 3% of their bytes. N4
is between 1.02 and 1.09 at the worst size. N6: 30 to 70 of K2 at 256 bits, mostly "grouping alone"
or the shared calendar split, and one to three of K4. **The number most in doubt is N6 at K4.**
*Added on 1 January 2027*: at 512 bits 40 to 90 of K2 are better, more than at 256, and N2 has 1 to
6 suspects there too. The first 9V45 comes within three attempts for four runs of six.

## 7. Risks

1. **The gate is run by those who built what it judges.** Every limit is fixed here, the script
   decides, and no ended run is left out.
2. **The 512-bit runs wait for a machine that is drawn.** 3.2 says what then happens. The cost is
   time; the rules do not bend for it.
3. **Weeks on one commit.** Other rows of the milestone may merge meanwhile, but none that touches
   the files of G0.
4. **The runners change under it.** A and B are in one run, so a new image or JDK moves both. `t` is
   from an older run: if the JDK's update number changed since row 845c, its A/A is sent again,
   twice a width, before G1, and the new `t` is taken whether larger or smaller.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 846a | the gate | about 680 | 833n, 841b, 844b, 845c | nothing in G0's files |
| 846b | on, or to the test tree | 300, or a move and 150 | the owner's word | nothing |
| 846c | after a no only: the report of missed rewrites | about 200 | 846b | nothing |

`PLAN.md` has two parts for the row; the third exists after a no alone.

### 8.1 Part 846a, the build sheet

- **Title:** `[VARKA-846] Time today's kernels against the graph's and fill the gate's table`
- **Branch:** `varka-846a-gate`, from master after 833n, 841b, 844b, 845c merged. **Builder:**
  Opus-class.
- **Size:** harness 200, script 320, corpora suite 60, plan, `PLAN.md` and row 80.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'arms(' -- '*VarkaEGraphGateBenchmark.java'` prints one method and its call.
2. `git grep -n 'keyOf(' -- '*VarkaGraphKernels.java'` prints one method.
3. `PLAN.md` 4 has a number for `t`, and at least 52 entries of K2 are within the start limit that
   row 844b left. If not, the owner is asked before anything is timed.
4. The owner's answers to questions 1 to 9 of `PLAN.md` 8 stand there, given on 1 January 2027.
   If one was changed since, the script's defaults follow it before the first dispatch.
5. The seven nights of G0.

Steps: the script and its self-test, before any run; the harness, its dry runs; `nights.tsv`; the
pull request, not to be merged before the answer; G1; the script; G2 if asked; G3; the table; the
correction of 3.4 if the script says `CORRECT`, and all again; section 9; the lead takes it to the
owner.

### 8.2 Part 846b, the build sheet

- **Title:** `[VARKA-846] Choose every kernel's forms through the graph`, or after a no
  `[VARKA-846] Keep the graph as a test tool and take it out of the compiler`; 846c's is
  `[VARKA-846] Print the kernels for which the graph knows a cheaper form`
- **Branch:** `varka-846b-after-the-gate`, from master after 846a merged. **Builder:** Opus-class.
- **Size:** 300 written lines on a yes; on a no a move and about 150 written.

**B0.** The owner's word is in section 9 of this file, with its date. On a no: `git grep -l
'varka\.egraph' -- 'sql/*/src/main'` prints users of `NodeTable` alone, once steps 2 and 3 are done,
and the suites of step 4 are green from the test tree.

Steps: those of 3.6, a commit a step. 846c is step 9, from master after 846b merged, on
`varka-846c-missed-rewrites`; its test plants a kernel that the compiler is known to miss,
`year(d), year(d2), month(d)` with `gatherOutputs` off, or a rule's left form, and expects a line.

## 9. Outcome

Not started.

## 10. The script of 3.9

`python3 -I sim.py 150 150 1`: shapes of K2, shapes of K4, noise. It prints the chance of a yes for
each truth, in under a minute. A fourth word, `once`, leaves out the second look at K4's entries.

```python
import math, random, sys
def gate(rng, k2, k4, gain, n2, n4, noise, again):
    """One gate over n2 shapes of K2 and n4 of K4; k2 and k4 of them gain at 512 bits, in logs."""
    n, ok, failed = n2 + n4, False, False
    for width in (512, 256, 128):
        sd = [noise * rng.choices((.007, .03, .08), (80, 15, 5))[0] for _ in range(n)]
        run = lambda i, true=0.0: true + rng.gauss(0, sd[i])     # log of B/A in one run
        t = max(.03, math.exp(max(min(run(i), run(i)) for i in range(n))) - 1)
        up, down = math.log(1 + t), -math.log(1 + max(t, .05))
        true = [0.0] * n                                         # no gain below 512 bits
        if width == 512:
            for i in [*range(k2), *range(n2, n2 + k4)]:
                true[i] = down if gain == "limit" else math.log(1 - gain)
        r = [(run(i, true[i]), run(i, true[i])) for i in range(n)]
        failed |= any(min(p) > up and min(run(i, true[i]), run(i, true[i])) > up
                      for i, p in enumerate(r))
        if width == 512:
            won = [i for i, p in enumerate(r) if max(p) <= down]
            real = [i for i in won if i >= n2 and (not again
                    or max(run(i, true[i]), run(i, true[i])) <= down)]
            ok = sum(i < n2 for i in won) >= 26 and bool(real)
    return ok and not failed                                     # YES
if __name__ == "__main__":
    n2, n4, noise = int(sys.argv[1]), int(sys.argv[2]), float(sys.argv[3])
    again = len(sys.argv) < 5                                    # any fourth word: no second look
    for k2, k4, gain in ((0, 0, 0), (60, 0, .3), (26, 1, "limit"),
                         (40, 3, .1), (40, 3, .2), (40, 3, .3)):
        rng = random.Random(846)
        print(k2, k4, gain,
              sum(gate(rng, k2, k4, gain, n2, n4, noise, again) for _ in range(4000)) / 4000)
```
