# VARKA-846: The gate

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3.4 of
`VARKA-845.md` (the harness) and the repository's `AGENTS.md` files. Row T of `PLAN.md`; the rules
are that plan's section 4, made exact here. Code was read at `fecb500a20f`; nothing was run.*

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
   - it can be told to time a list, for the two more runs of the suspects.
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

**G1, K1 to K4.** Twice at each width, four dispatches:

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=VarkaEGraphGateBenchmark \
      -f extra-java-options="-Dvarka.egraph.arms=graph"

and for 128 bits `-f extra-java-options="-Dvarka.egraph.arms=graph -XX:MaxVectorSize=16"`.

**G2, the suspects**, only if the script names any: their shapes go into
`sql/varka/egraph/gate/suspects-<width>.tsv`, committed to the pull request, and two more runs at
that width with `-Dvarka.egraph.only=` and that path added.

**G3, the compile.** `VarkaFirstRunBenchmark` and `VarkaCompileBenchmark`, two runs each, the first
command without `extra-java-options`.

**An AVX-512 reading**, if a dispatch without `expected-cpu` happens to draw such a machine: one is
sent, it is not repeated, and it decides nothing.

The commit of the suspects moves the head. Between the commits of the runs only files under
`sql/varka/egraph/gate/` may differ; the script reads the commit from each run's provenance and
refuses the set otherwise. **So the results files are committed after the last run**; until then the
script reads them from the runs' artifacts.

A run that failed or was cancelled is sent again. **A run that ended is never repeated or left
out**, whatever it says.

### 3.3 The rules, made exact

`t` is the number that row 845c wrote into `PLAN.md` 4. A ratio is B/A of a `gate` line.

| | holds if | read from |
| :--- | :--- | :--- |
| N1 | `VarkaGraphCorporaSuite` is green at the gate's commit, with B's options; seven nights | CI |
| N2 | no shape has a ratio over `1 + t` in all four runs of one width | G1, G2 |
| N3 | no entry has more bytes in all, and none a method over 8,000 where A has none | `bytes` |
| N4 | no size has a median first run over 1.10 of today's in both runs | G3 |
| N5 | a repeated shape, a new one and the slowest one: see below | G3 |
| N6 | K2: 26 entries or more; K4: one or more | G1 |

- *N1*: row 841b runs the corpora with `egraph` alone. 846a adds to `VarkaGraphCorporaSuite` the
  kernel that the gate times, `egraph` with `gatherOutputs`, over all of K1, K3 and K4, on the same
  two batches, with a changed count above zero. The fuzzers draw `gatherOutputs` beside it.
- *N4*: a size fails only if it is over the limit in both runs, as in N5. One run over is printed.
- *N2*: suspect is a shape with a ratio over `1 + t` in both runs of G1 at one width. A shape that
  row 845c flags as unsettled is judged like the rest; the table marks it.
- *N5*: for each shape of `VarkaCompileBenchmark`, in both runs over its limit is a failure. The
  repeated shape: 1.03, or the widest change of the A/A pair of row 845a if that is more. The new
  shape: the median over the shapes of B less A at most 0.5 ms. The slowest: at most 5 ms.
- *N6*: an entry of K2 is better if its shape has a ratio of at most `1 / (1 + max(t, 0.05))` in
  both runs **of the width**. 26 are asked **at 256 and at 128 bits, each**, and one of K4 at each:
  both widths are named under "where", and users have both. **The entry of K4 must be the same one
  at both widths**: 3.9 says why. Entries, not shapes, are counted; an
  entry with equal bytes counts as not better, and so does one over the start limit, as `PLAN.md` 4
  says, also if grouping alone made it faster. (Both widths: question 8 of `PLAN.md`; its other
  answer is `--k2-widths 256`; the entry of K4 is then timed in two more runs at 256 bits and must
  be better in all four.)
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

| | limit | 256 bits | 128 bits | holds |
| :--- | :--- | :--- | :--- | :--- |
| N1 mismatches; nights | 0; 7 | | | |
| N2 shapes timed; suspect; failed | failed 0 | | | |
| N3 larger in all; newly over 8,000 | 0; 0 | | | |
| N4 worst size, run 1 and 2 | 1.10 | | - | |
| N5 repeated; new, median; slowest | 1.03; 0.5 ms; 5 ms | | - | |
| N6 K2 better, of 259; K4 better | 26; 1 | | | |
| for the record: equal bytes; not timed, declines; AVX-512 | - | | | |

Below it: every failed shape, the ten best and the ten worst ratios with their hashes, and the
better entries by rule in `needs`, with "grouping alone" where no rule is needed.

**The limits are arguments**, with the recommended answers of `PLAN.md` 8 as defaults, so that
another answer changes a command and no code: question 1: `--first-run 1.10 --new-median 0.5
--new-worst 5`; (b) is `1.0`, `0`, `0`. Question 3: `--k2 26 --k4 1`; (b) adds `--k4-share 0.1`, of
the K4 entries; (c) is `--all-share <s>`, of all entries. With (c) all differing shapes must be
timed, `-Dvarka.egraph.entries=all` in as many dispatches as it takes (`-Dvarka.egraph.slice=0/3`
and on). Question 2(b), a clock, is no number: it makes kernels differ from run to run, and then N2
to N6 judge one of several kernels. If the owner takes it, this plan needs a new 3.2 first.
Questions 6 and 7 decide which rules there are and what row 841b compares; they are settled before
G0.

The owner decides, with the table. The pull request says what the script says and adds no reading.

### 3.6 After the answer: 846b

**On a yes** (question 9 of `PLAN.md`), 846b makes `egraph` and `gatherOutputs` the default:
`DEFAULTS`, the two tags turned round (`noEgraph`, `noGather`), the generated files by
`dev/varka_regen_generated.sh --all`, the pinned suites, `docs/sql-varka.md` if a figure moves. A
suite that `skips.tsv` skipped under `egraph=true` pins what the emitter does with a given tree: it
now sets the option to off itself, and its line goes. `PLAN.md` gives this step to no row, though
rows 847 to 851 build on a graph that runs.

**On a no**, one dispatch of G1 a width and run with `arms=gather`, G3 the same, and the script on
them: `gatherOutputs` stays if N2 to N5 hold, and then becomes the default. Then the list, callers
first, each step compiling:

1. The last commit that has the graph is written into `PLAN.md` 4, with `verdict.txt`.
2. The calls in `VarkaSizeAdmission` and `VarkaEvaluatorBase`; the option `egraph` with all lists of
   `VARKA-841.md` 4, its lines in `skips.tsv` and `core-configs.tsv`; `VarkaGraphKernels`.
3. The harness `VarkaEGraphGateBenchmark`; then the tests of the comparing mode: the variant
   `GRAPH`, `VarkaGraphCorpora` and its suite, `VarkaGraphKernelsSuite`, `VarkaGraphSessionSuite`,
   `VarkaGraphLimitsReport`, the step in `varka-fuzz.yml`, the graph's cases in the two compile
   benchmarks.
4. `VarkaExtraction` and its suite. `VarkaKernelCost`, `VarkaNodeTimes` and their suites stay if
   `gatherOutputs` stays, and go otherwise with `VarkaOutputOrder` and that option.
   `node_times.tsv`, its benchmark, suite, probes and script stay in both cases, and read
   `VarkaNodeTimes`: if no main class does any more, it moves to the test tree, and the script
   writes it there.
5. `VarkaRules`, `VarkaRule`, `VarkaPatterns`, `VarkaRuleContext`; `VarkaRuleProofs`,
   `VarkaRulesSuite`, `VarkaRuleDraws`, `VarkaRuleCountsSuite`, `VarkaRulePairsBenchmark`,
   `VarkaRewritesSuite`, `VarkaRuleExceptions` with `rewrite_exceptions.tsv`; `VarkaRewrite` and
   `rewritesOff` of `VarkaAdmission`; the files `rules_*.smt2` and `rule_congruence.smt2` with their
   rows in the proofs' `README.md` and in `VarkaProofFiles.render`.
6. A field of a date as a value (840b): `DatePart`, `VarkaDatePartSuite`, the facts of the three
   parts, which go back to what `VARKA-834.md` has. The cut of the two emitters stays: it moved no
   byte.
7. In `varka/egraph`: `EGraph`, `Ints`, `Pattern`, `Matches`, `Matcher`, `Rule`, `Condition`,
   `Runner`, `Extractor`, `Selection`, `Descent`, and their suites with `Terms`, `NaiveGraph` and
   the directories `traces` and `gym`. **`NodeTable`, its suites and the package stay**: the whole
   compiler stands on them. `VarkaChildJvm` stays if another suite uses it.
8. `dev/varka_jegg/`, `dev/varka_jegg_traces.sh`, `dev/varka_jegg_gym.sh`.
9. The paths of 7 in `LICENSE` and `LICENSE-binary`; `licenses/LICENSE-egg.txt`; the entries for
   `gym` and `traces` in `dev/.rat-excludes` and `.gitattributes`.
10. The scripts `dev/varka_egraph_gate.py` and `dev/varka_egraph_gate_t.py`. **`corpora.tsv`,
    `queries.tsv`, their suites, `dev/varka_egraph_corpora.sh`, their lines in the merge and
    regeneration scripts, and `VarkaGateBatch` with its suite stay**: `VarkaNodeTimesBenchmark` and
    `VarkaNodeTimesSuite` read them. All results files and `sql/varka/egraph/gate/` stay.
11. Rows 847 to 851 are marked withdrawn; milestone 12's plan is told to use its fixed rule.

**A rule that won** is one in `needs` of an entry that is better by N6's measure. Each gets a row of
its own, an ordinary rewrite in its compiler. `VarkaRuleProofs`, which writes the proofs, is gone by
then, so step 5 keeps the five checks of each such rule, as a file with its row in the proofs'
`README.md`. Whether it is worth building is that row's question. The pull request may pass 1,000
lines: they are deletions, which nobody needs to read one by one; it is split after step 6 if the
size check asks for it.

**With question 4(b)** steps 2, 4, 9 and 11 are done and nothing else goes: the classes of 5 and 7
move to the test tree, and `VarkaGraphCorporaSuite` becomes the tool that prints missed rewrites.

### 3.7 What is deliberately unchanged

In 846a all of `src/main`, but for a correction.

### 3.8 Registered op counts

None in 846a. On a yes 846b's are in the generated files.

### 3.9 The chance of a wrong answer

Simulated with the script of section 10, seed 846, 4,000 gates a case. *The noise is a guess*, since
no A/A run exists yet: 80% of shapes vary by 0.7% from run to run, 15% by 3%, 5% by 8%. Neighbouring
cases of the repeated EPYC 7763 files (`*7763*-2-results.txt`) move against each other by about that
much, 0.6% in the middle and 7% at the worst tenth. The table is for 150 shapes of K2 and 150 of K4
that differ, with the noise halved and doubled beside it. N1, N3, N4 and N5 are taken to hold.

| truth | YES at half the noise | at the noise | at double |
| :--- | ---: | ---: | ---: |
| no gain anywhere | 0 | 0 | 0 |
| 60 of K2 gain 30%, none of K4 does | 0.0005 | 0.0095 | 0.012 |
| 26 of K2 and one of K4 gain just the limit | 0 | 0 | 0 |
| 40 of K2 and three of K4 gain 10% | 0.97 | 0.65 | 0.045 |
| the same, 20% | 0.97 | 0.96 | 0.71 |
| the same, 30% | 0.97 | 0.96 | 0.96 |

- **A false YES**: 0 of 4,000 with no gain, so under 0.1%. The worst case is the second row, at most
  1.6% over the splits tried (200 of K4). **With an entry of K4 chosen at each width by itself it
  was up to 10%**, as one of 200 noisy shapes is easily lucky; so 3.3 asks for the same entry twice.
- **A false NO with a gain just at the limit: 100%.** Each of 26 shapes must pass two runs at two
  widths, and at the limit each run is a coin. This is the rule of `PLAN.md` and not an accident: a
  yes needs a gain well over the limit. With 40 and three shapes at 20% it is 4%, nearly all of it
  N2 stopping a gate by chance, which gives `CORRECT` and not `NO`.
- Under double noise a true gain of 10% is missed 19 times in 20, since `t` rises with the noise.
  **When row 845c has run, 846a puts its measured spread into the script and runs it again before
  G1.** If a false YES then is over 5%, the owner is told before anything is timed.
- Not simulated: a shape truly slower by exactly `t` passes N2 15 times in 16 at a width. N2 finds
  slowdowns clearly over `t`, and the table lists the ten worst.

## 4. Files

| file | part | what |
|---|---|---|
| `VarkaEGraphGateBenchmark.java` (catalyst test) | a | 3.1 |
| `VarkaGraphCorpora.java`, `VarkaGraphCorporaSuite.java` (test) | a | `without`; B's options |
| `dev/varka_egraph_gate.py` (new) | a | `verdict`, `suspects`, `--self-test` |
| `sql/varka/egraph/gate/`: `verdict.txt`, `nights.tsv`, `suspects-*.tsv` (new) | a | the record |
| results under `sql/catalyst/benchmarks`, `sql/core/benchmarks` | a | |
| see 3.6 | b | |

`dev/varka_egraph_gate_t.py` stays; the new script takes its reader of `gate` lines from it. Hand
kept lists in a: `sql/varka/.gitattributes`, `/egraph/gate/** linguist-generated`. No option, no
config.

## 5. Tests, and what each is for

- **`dev/varka_egraph_gate.py --self-test`**, on small files written in the script. One set where
  all six hold gives `YES`. Then for each of the six rules one number is moved just past its limit,
  and the answer changes: `NO`, or `CORRECT` for N2 and N3. Further: slower in three runs of four
  does not fail N2; an entry of K4 with the shape of a K2 entry gets its result; an entry with equal
  bytes counts as not better and stays in the 259; 26 at one width and 25 at the other is `NO`; a
  missing run is an error and no answer, and so are two runs whose commits differ in more than
  `gate/`; each argument of questions 1, 3 and 8 changes the answer;
  a size over 1.10 in one run holds N4, in both runs fails it; two entries of K4, each better at one
  width only, do not hold N6.
- **"the harness with `same` is row 845c's"**: a dry run gives the same list of shapes as the
  committed A/A results, less nothing.
- **"the shapes that are timed differ"**: a dry run with `graph` lists no shape with equal bytes,
  and every entry has one `bytes` line. Planted: with no rule in `ALL` and `gather` off it times
  nothing and says so.

## 6. The measurement

The runs are in 3.2. About 12 dispatches, each under the job's limit of 355 minutes as row 845c
measured one; two at a time, so four to five days with nothing repeated, and the nights before.

### 6.1 Predictions, registered before the run

Those of `PLAN.md` 4, with numbers: N1 and N5 hold at once. N2 has 1 to 6 suspects a width and fails
in one or two shapes: one correction. N3 fails in under ten entries, by under 3% of their bytes. N4
is between 1.02 and 1.09 at the worst size. N6: 30 to 70 of K2 at 256 bits, mostly "grouping alone"
or the shared calendar split, and one to three of K4. **The number most in doubt is N6 at K4.**

## 7. Risks

1. **The gate is run by those who built what it judges.** Every limit is fixed here, the script
   decides, and no ended run is left out.
2. **Weeks on one commit.** Other rows of the milestone may merge meanwhile, but none that touches
   the files of G0.
3. **The runners change under it.** A and B are in one run, so a new image or JDK moves both. `t` is
   from an older run: if the JDK's update number changed since row 845c, its A/A is sent again,
   twice a width, before G1, and the new `t` is taken whether larger or smaller.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 846a | the gate | about 680 | 833n, 841b, 844b, 845c | nothing in G0's files |
| 846b | on, or out | 300, or deletions | the owner's word | nothing |

`PLAN.md` has one part. The second is new: its text has the removal and not who does it, and says
nothing of turning the graph on.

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
4. The owner has answered questions 1 to 4 and 6 to 9 of `PLAN.md` 8, or the lead says that the
   recommended answers stand. The answers go into section 9 before the first dispatch.
5. The seven nights of G0.

Steps: the script and its self-test, before any run; the harness, its dry runs; `nights.tsv`; the
pull request, not to be merged before the answer; G1; the script; G2 if asked; G3; the table; the
correction of 3.4 if the script says `CORRECT`, and all again; section 9; the lead takes it to the
owner.

### 8.2 Part 846b, the build sheet

- **Title:** `[VARKA-846] Choose every kernel's forms through the graph`, or after a no
  `[VARKA-846] Take the graph out and keep the node table`
- **Branch:** `varka-846b-after-the-gate`, from master after 846a merged. **Builder:** Opus-class.
- **Size:** 300 written lines on a yes; on a no deletions and about 100 written.

**B0.** The owner's word is in section 9 of this file, with its date. On a no: `git grep -l
'varka\.egraph' -- 'sql/*/src/main'` prints users of `NodeTable` alone, once steps 2 to 6 are done.

Steps: those of 3.6, a commit a step.

## 9. Outcome

Not started.

## 10. The script of 3.9

`python3 -I sim.py 150 150 1`: shapes of K2, shapes of K4, noise. It prints the chance of a yes for
each truth, in under a minute.

```python
import math, random, sys
def gate(rng, k2, k4, gain, n2, n4, noise):
    """One gate over n2 shapes of K2 and n4 of K4; k2 and k4 of them gain, in logs."""
    n = n2 + n4
    sd = [noise * rng.choices((.007, .03, .08), (80, 15, 5))[0] for _ in range(n)]
    run = lambda i, true=0.0: true + rng.gauss(0, sd[i])         # log of B/A in one run
    t = max(.03, math.exp(max(min(run(i), run(i)) for _ in "ab" for i in range(n))) - 1)
    up, down = math.log(1 + t), -math.log(1 + max(t, .05))
    true = [0.0] * n
    for i in [*range(k2), *range(n2, n2 + k4)]:
        true[i] = down if gain == "limit" else math.log(1 - gain)
    ok, failed, both = True, False, set(range(n2, n))
    for _ in "ab":                                               # two widths
        r = [(run(i, true[i]), run(i, true[i])) for i in range(n)]
        failed |= any(min(p) > up and min(run(i, true[i]), run(i, true[i])) > up
                      for i, p in enumerate(r))
        won = {i for i, p in enumerate(r) if max(p) <= down}
        ok &= sum(i < n2 for i in won) >= 26
        both &= won
    return ok and bool(both) and not failed                      # YES
n2, n4, noise = int(sys.argv[1]), int(sys.argv[2]), float(sys.argv[3])
for k2, k4, gain in ((0, 0, 0), (60, 0, .3), (26, 1, "limit"),
                     (40, 3, .1), (40, 3, .2), (40, 3, .3)):
    rng = random.Random(846)
    print(k2, k4, gain, sum(gate(rng, k2, k4, gain, n2, n4, noise) for _ in range(4000)) / 4000)
```
