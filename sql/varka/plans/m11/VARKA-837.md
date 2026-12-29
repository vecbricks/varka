# VARKA-837: Rounds of rules, their limits, and jegg's traces

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3 of
`VARKA-836.md` (the graph, the matcher, a rule) and the repository's `AGENTS.md` files. Row K of
`PLAN.md`; the design is that plan's 3.3. Varka's code was read at `3e7f493d8c8` and jegg's at its
commit `2e13186`; nothing was compiled or run. `J:n` below is line `n` of jegg's file `J.java`.*

Two parts. **837a** runs a list of rules over a graph in rounds, until nothing changes or a limit is
reached. **837b** records what jegg does on fifteen inputs, id by id, and holds the port to it.

## 1. Where this came from

Decision 5 of `PLAN.md` asks for a port that behaves as jegg does, and 3.3 says how to show it:
a trace of jegg's runs, committed as test data. This row is the last of the port that row 839 needs.
Extraction is row 843.

## 2. The admission check, done

Read in `Runner.run` (`Runner:144`) and `BackoffScheduler`; each point is a rule of the port.

1. Before the first round: rebuild, forget all bans, read the limits. A graph already over a limit
   runs no round.
2. A round first searches **all** rules, then applies them in list order. So no rule sees what
   another added in the same round.
3. The limits are read after each rule's matches, and the rules after are skipped. The graph is over
   its limit by one rule's additions at most.
4. Then a rebuild. If the count is back under the limit, the run stops all the same.
5. The run has ended by itself when no union changed anything, no rule is banned, **and** no row was
   added (`changes` as before). jegg asks the scheduler only when there was no union; asking
   shortens all bans by the shortest. The order of the three questions matters to the trace.
6. A rule over its threshold gives nothing this round and is banned: threshold 1,000 matches and
   ban 5 rounds, both doubled at each ban, never past the largest int.
7. **The count that the limit reads** is the count of listed nodes (`EGraph:499`). It can go
   down at a rebuild. The table's size cannot, since a dropped duplicate stays a row.
8. jegg's timing of phases, hooks, class limit and JSON report have no reader in `PLAN.md`.
9. jegg's public API is enough to make a trace: `EGraph.add`, `find`, `numNodes`, `numClasses`, a
   `Hook` that sees the graph before each round, the report. Its test classes are not needed.

**With `PLAN.md`'s limits a ban is rare**: a rule needs over 1,000 matches in a graph of at most
1,000 nodes. The backoff is ported because the traces need it and `PLAN.md` fixes it.

## 3. The design

### 3.1 837a: `Runner`

```java
public final class Runner {
  /** A run stops once it holds more nodes than this, or after so many rounds. */
  public record Limits(int nodes, int rounds) {
    /** Four times the kernel's rows, at most 1,000, and 8 rounds; null: too large to start. */
    public static @Nullable Limits forKernel(int rows);
  }
  public enum Stop { SATURATED, NODES, ROUNDS }
  /** What one round did; matches by rule number, 0 for a banned rule. */
  public record Round(int classes, int nodes, int[] matches, BitSet banned, int skippedFrom,
      int unions, int repaired) {}
  public record Report(List<Round> rounds, Stop stop) {}

  public Runner(List<Rule> rules, Limits limits);
  public Runner(List<Rule> rules, Limits limits, int matchLimit, int banLength);
  public Report run(EGraph graph);
}
```

- Section 2, points 1 to 6, in that order. One `Matcher` a rule, made in the constructor. `run`
  keeps the bans in two `int[]` made anew at each call, so a `Runner` may be used again, by one
  thread. Two rules of one name are refused.
- `skippedFrom` is the number of the first rule not applied, or the count of rules.
- `forKernel` holds the numbers of `PLAN.md` 3.3 in one place: 4, 1,000, 8, and 250 rows as the
  largest that starts, which is 1,000 / 4. Row 844 changes them here and nowhere else.
- **The limit reads `graph.nodes()`**, as jegg. The table can be larger by the dropped duplicates;
  the report of 837b writes both, and section 6.1 guesses the difference. If it is over a quarter on
  any trace, row 844 is told, and the limit stays: memory is bounded by the rounds as well.
- **No clock** and nothing random. The same rows and rules give the same graph, since every order in
  the package is that of ids or of a list. No `HashMap` is walked anywhere in the package: the one
  map (`Matcher`'s plan of children) is only asked.

*Why the report names rules by number and not by name*: the caller has the list. *Why no interface
for schedulers*: there is one.

### 3.2 837b: a trace of jegg

**One input file read by both sides**, `traces/cases.txt` in the test resources
`sql/catalyst/src/test/resources/varka/egraph/`:

    case math-powers
    limits 1000 30 1000 5           nodes, rounds, match limit, ban length
    term (* (pow 2 x) (pow 2 y))
    rule pow-mul: (* (pow ?a ?b) (pow ?a ?c)) => (pow ?a (+ ?b ?c))

Both sides read terms the same way: every operator, number and name is an operator with children, so
neither language needs a payload. Payload variables are tested in `MatcherSuite` (836b).

**`dev/varka_jegg/JeggTraces.java`**, one source file of about 180 lines, uses jegg's public API
only: one record `Op(String name, IntList children)` as the language (jegg's default `head()` is
then the record without children, so two nodes match by name, and every name in the cases has one
count of children), a reader of terms, a rule from two patterns, `EGraph.withoutAnalysis()`, a
`Runner` with a hook. It writes `traces/jegg.tsv`:

| line | columns |
| :--- | :--- |
| `case` | name, count of ids after the terms are added |
| `round` | number, classes, nodes, matches by rule, banned rules, skipped rules, unions, repaired |
| `ids` | count of ids, then `id:find(id)` for each id whose class is not itself |
| `stop` | why, count of ids |
| `class` | after `stop`, one a class: its id, then its nodes in order, `op(child classes)` |

jegg has no method for the count of ids: the tool asks `find` for 0, 1, 2, ... until it refuses one.
`EGraph.classOf(id).nodes()` gives the last lines. The state after round `k` is what the hook sees
before round `k + 1`, and after the last round what is left when `run` returns. An `ids` line
follows each `round` line.

**`dev/varka_jegg_traces.sh <jegg checkout>`** is run by hand: it refuses a checkout whose
`git rev-parse HEAD` is not `2e13186...`, compiles jegg there with `mvn -B -q compile`, then
`java -cp target/classes dev/varka_jegg/JeggTraces.java <cases> <out>`, and writes the commit in the
first line of the file. It is not part of a build. A test does not need jegg.

The checkout is one made for the purpose, `git -C <jegg> worktree add <dir> 2e13186`; the owner's
own is left alone.

**The cases**, fifteen. All rules are without a condition, since a condition would be code on both
sides; jegg's own suites use constant folding, which is not ported, so the runs differ from the
numbers in jegg's tests and are recorded afresh.

- `simple`, from `SimpleRulesTest`: four rules, saturates.
- `math-powers`, `math-factor`, `math-diff-simple`, `math-diff-ln`, `integ-x`, `integ-part1`: terms
  of jegg's `MathTest` with those of its rules that have no condition. Rules that add, long repairs.
- `prop-contrapositive` and `prop-fold`, the two cases of `PropRulesTest` whose rules have one root.
  The first has a bare variable as a left side.
- `projection-200` and `projection-1000`: `Projection`'s 64 nodes and its rules, the two that bind a
  field's name written out for each of three fields. The shape of Varka's kernels.
- `ban`: `math-factor` with a match limit of 20 and a ban of 2 (lower the limit
  until the trace holds two bans of one rule). Bans, doubled and shortened.
- `random-math`, `random-prop`, `random-merged`: 40 terms each, written out in the file; the last
  has the rules of both. The order of ids over many roots.

The random terms are drawn once by a few lines of Python with a fixed seed, in the script's
`--cases` mode, and committed as text: the file is the input, not the generator.

### 3.3 What becomes of each class of jegg

| jegg | here | equal behaviour shown by |
| :--- | :--- | :--- |
| `Runner` | `Runner` | `RunnerSuite`, traces |
| `Runner.Hook`, `Phases` | left out, no reader | |
| `Scheduler` | left out: one scheduler | |
| `BackoffScheduler` | in `Runner` | `RunnerSuite`, trace `ban` |
| `RunLimits` | `Runner.Limits`; no limit of classes, there are never more classes than nodes | |
| `RunReport` | `Runner.Report`; no JSON | traces |
| `StopReason` | `Runner.Stop` | `RunnerSuite` |
| `MathTest`, `PropRulesTest` | their terms and rules are cases of 3.2 | traces |
| `LambdaTest`, `DatalogTest`, `MultiPatternTest` | left out: facts, functions, several roots | |
| `ConstantFoldTest` | left out: facts | |
| `Explore`, `Egg*`, `Fuzz*` | left out: they compare jegg with egg | |

### 3.4 What is deliberately unchanged

`EGraph`, `Matcher` and `NodeTable`. If a trace fails, the fault is repaired in its class and gets a
small test in that class's suite.

### 3.5 Registered op counts

None: no emitted code moves.

## 4. Files

| file | part | what |
|---|---|---|
| `varka/egraph/Runner.java` (new) | a | 3.1 |
| `RunnerSuite.java`, `RunnerDeterminismSuite.java` (test, new) | a | section 5 |
| `dev/varka_jegg/JeggTraces.java`, `dev/varka_jegg_traces.sh` (new) | b | 3.2 |
| `src/test/resources/varka/egraph/traces/cases.txt`, `jegg.tsv` (new) | b | input and trace |
| `JeggTraceSuite.java` (test, new) | b | the comparison |

Hand-kept lists: `dev/.rat-excludes` matches `.txt` and `.tsv`; the `.java` and `.sh` get the ASF
header. `LICENSE` lists `Runner.java`, `RunnerSuite.java`, `cases.txt` and `jegg.tsv` under "MIT
License", and `LICENSE-binary` the first, by the table of `VARKA-836.md` 4.
`dev/varka_errorprone.sh` lists the package. `jegg.tsv` is written by a tool: a new `.gitattributes`
beside it says `jegg.tsv linguist-generated`, which keeps it out of the counted lines
(`sql/varka/.gitattributes` does so for its own). `JeggTraces.java` is outside any source set, as
the files of `dev/varka_canary`.

## 5. Tests, and what each is for

**`RunnerSuite`** (a), from `RunnerTest`, names kept: the simple rules saturate and the report says
so; a node limit stops the run at the same graph every time; a round limit stops the run; the
backoff bans an expansive rule and readmits it; a held-back rule keeps the run from reporting
saturation; the scheduler is asked whenever nothing merged, even if nodes were added; an add and a
union that leave the sizes as they were are not saturation; the node limit is read after each rule;
a limit passed stops the run even if the rebuild brings the size back; a ban that would overflow
stays at the largest int; two rules with one name are refused; a run starts with no bans; limits
must be positive; a banned rule is searched only past its threshold. Not taken: the four about hooks
and phases, the class limit, the one about a rule that only adds (no such rule is possible here).
New: **"a kernel of 250 rows starts and one of 251 does not"**.

**`RunnerDeterminismSuite`** (a): a graph written in the suite, a sum of six products with the rules
that swap and group `+` and `*`, is run twice in one JVM, once after 10,000 unrelated tables were
made and dropped, and in a second JVM with other object hashes (`-XX:+UnlockExperimentalVMOptions
-XX:hashCode=0`; the flag is experimental in JDK 25); the lists of rows must be equal. **It must be
able to fail**: the same test with the rules in the order of a `HashSet` of objects without
`hashCode` is run in both JVMs and must give two different graphs; if it gives one, the test says
that it proves nothing. The forked JVM is started with the test class `VarkaChildJvm`.

**`JeggTraceSuite`** (b), one test a case: read the case, load its terms by `Terms`, run round by
round (`run` with 1, 2, ... rounds on fresh graphs, so that no hook is needed) and compare every
line of `jegg.tsv`. The message names the case, the round and the first id that differs. **"a
planted difference is found"**: the case `math-factor` with two rules exchanged must fail to match.
**"the cases say what they claim"**: `projection-*` stop by nodes, `simple` saturates, `ban` has a
ban at two lengths, and at least one case drops a duplicate row.

## 6. The measurement

None. Row 844 times compiles and sets the limits; row 846 times the whole.

### 6.1 Predictions, registered before the run

1. Of the fifteen traces at least twelve are equal at the first run of 837b; the rest are faults of
   order in the clean-up of a class's list or in the order of children in the matcher.
2. The table holds under 10% more rows than nodes on every trace.
3. `jegg.tsv` is under 400 KB: no case holds over about 1,000 nodes, 3,000 after one rule.
   `JeggTraceSuite` runs under 5 s, `RunnerDeterminismSuite` under 10 s with its JVM.

## 7. Risks

1. **Running a case from the start for each round** costs rounds squared, at most 30 on small
   graphs. It keeps a hook out of the product.
2. **The forked JVM's flag** may not move the order of a `HashSet`. The planted half of the test
   then fails, loudly; take `-XX:hashCode=2` (all equal) for one of the two.
3. **A trace that differs by a choice of jegg's that is worth nothing** (say, the count of repaired
   entries): match it all the same. A port that differs in small things cannot be compared.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 837a | rounds, backoff, limits | about 750 | 836c | 838, 837b's tool |
| 837b | jegg's traces | about 550 | 837a | 838 |

The row's size was guessed at six parts; it is two, because jegg's rule sets come as text and not as
suites. `traces/*` is data: counted lines are of code. Nothing outside the package may use the graph
before 837b is merged. Owner's questions of `PLAN.md`: none touches this row.

### 8.1 Part 837a, the build sheet

- **Title:** `[VARKA-837] Run rules in rounds until nothing changes or a limit is reached`
- **Branch:** `varka-837a-rounds`, from master after 836c merged. **Builder:** Sonnet-class.
- **Size:** `Runner` 230, `RunnerSuite` 360, determinism 130, plan 15.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'boolean apply(EGraph' -- '*varka/egraph/Matcher.java'` prints one method.
2. `git grep -n 'long changes()\|int nodes()' -- '*varka/egraph/EGraph.java'` prints two.
3. `git grep -ln 'class Terms' -- 'sql/catalyst/src/test'` prints one file.

Steps: `Limits`; `run` without bans, with the suite's first seven tests; the bans; determinism, the
planted half first; section 9.

### 8.2 Part 837b, the build sheet

- **Title:** `[VARKA-837] Hold the ported graph to jegg's own runs, id by id`
- **Branch:** `varka-837b-traces`, from master after 837a merged. **Builder:** Sonnet-class.
- **Size:** `JeggTraces` 190, script 60, suite 200, cases 90, plan 20.

**B0.** `git -C <jegg> cat-file -t 2e13186` prints `commit`; `java -version` prints 25.

1. Make the worktree of jegg at `2e13186`. Write `cases.txt`: the terms from `MathTest:362-404` and
   `PropRulesTest:222` and `:245`, the rules from the same two files and from
   `src/jmh/java/io/github/vecbricks/jegg/Projection.java`; leave out a rule with `.when(`.
2. `JeggTraces.java` and the script; run it twice and compare the two files byte for byte.
3. `JeggTraceSuite`, with its reader written from the table of 3.2.
4. A trace that differs: find the first round and id, repair the class, add the small test.
5. Section 9: traces equal at the first run, prediction 2's share for each case.

## 9. Outcome

Not started.
