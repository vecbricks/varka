# VARKA-842: The table of times

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3.4 of
`VARKA-845.md` (the harness) and the repository's `AGENTS.md` files. Row P of `PLAN.md`; the design
is that plan's 3.4. Code was read at `fecb500a20f`; nothing was compiled or timed. Test classes are
under `sql/catalyst/src/test/java/.../codegen/varka`. Changed on 1 January 2027: the owner judges
the gate's gain at 512 bits (`PLAN.md`, question 8), so that column is measured and checked like the
others.*

One part. The row measures how long each kind of node takes, on GitHub's runners, at vectors of 128,
256 and 512 bits, and writes one table that main code can read. It also answers whether a sum of
such times puts two kernels in the right order. Row 843 chooses forms by this table.

## 1. Where this came from

`PLAN.md` 3.4 and goal G5. Extraction needs a price a node. The emitter has a fitted table already,
but of bytes and call sites, not of time.

## 2. The admission check, done

1. **What exists fits sizes, not times.** `VarkaEmitCostTable` has eight numbers a feature: the
   bytes and the call sites of four methods (`VarkaEmitCost.java`, `QUANTITIES`). Some are negative,
   as a fit gives. Its refits (`m8/VARKA-335.md` 9, row 409) moved kernels: a table that the
   grouping reads cannot be changed without moving today's bytes. So this is a second table, and
   the first is not touched.
2. **Its harness can be used as it is.** In `VarkaEmitCostFit`: `expectedFeatures()` (`:121`) lists
   the features, `synthetic(feature)` (`:291`) builds a node for one, `occurrences()` (`:443`) finds
   real nodes, and `kindProbe(node)` (`:415`) gives two lists of roots that differ by that node
   alone. `VarkaLoopEmitter.talliesForTest` (`:1382`) counts the features of each method by the
   grouping's own walk, a shared node once. The pairs and the counts are what a time needs too.
3. **That list has gaps.** `VarkaEmitCostSuite` keeps 38 record names in `awaitingRefit` (`:103`):
   decimals, math, casts between lanes, hashes. K4's queries are full of decimals. So the features
   timed here come from the corpora, not from `expectedFeatures()` alone.
4. **Timing exists from row 845c**: `VarkaGateBatch.of` gives a kernel a batch it does not decline,
   `VarkaEmitterTestSupport.Settle` waits for C2, `VarkaBenchmarkBase.note` writes a line.
5. **A sum of node times is not the time of a loop.** `m9/VARKA-662.md` 4.10 found that and marked
   such cells "not additive" outside a band of 1.3. Its tool `dev/varka_nanos_costs.py` is not on
   this branch, and is not used here.
6. **"Orders 85% of pairs" can be empty.** Of two kernels that compute different things the one with
   more nodes is nearly always slower. Two groupings of one kernel are no better: they hold the same
   node forms, one holds some of them twice, and any positive prices order them. The check needs two
   *forms* of the same answers, of which neither has all that the other has. 3.3 asks for that.
7. **The machine that is drawn is not ours to choose.** `dev/varka_cpu_class.py` names the classes:
   EPYC 7763 and one kind of 9V74 at 256 bits, 9V45 and the other 9V74 at 512, ARM at 128. The
   winner between two forms has differed between machines before, so a price has a width.
8. **Live values.** A 256-bit or narrower x86 kernel has 16 vector registers, AVX-512 has 32. Past
   them C2 spills. No committed file says what a spill costs; the row measures it.

## 3. The design

### 3.1 What is timed

**`VarkaNodeTimesBenchmark`** (extends `VarkaBenchmarkBase`). For each feature that a tally of K1,
K3 or K4 counts, or that `expectedFeatures()` names, it takes one node: the first of that feature in
K3, else in K4, else in K1, else `synthetic`. From `kindProbe` it makes four kernels, all emitted as
one method (`VarkaEmitCostCorpus.oneGroup()`):

| kernel | roots |
| :--- | :--- |
| `before1`, `after1` | the probe's two lists |
| `before4`, `after4` | the same four times, each over columns of its own |

Two readings: `one = after1 - before1`, and `four = (after4 - before4) / 4`, each less the price of
the outputs that the `after` side has more. **`four` is the price.** `PLAN.md` says "in a loop of
its own and in a chain". Four side by side is what "in a chain" is there for: a kernel's loop works
on many lane groups at once and is held up by the ports of the CPU, not by the length of one chain.
`one` is kept beside it to show the spread. Where four copies pass a limit of the emitter, `one` is
the price and the line says so.

The first features timed are those the others are corrected by: `fixed/<lane>` (a kernel of one
negation less the negation), `out/<lane>`, `out/cond/<lane>`, the leaves. The calendar split is the
feature `prefix`, its month step `prefix/month`, its loads `prefix/load`, as in the tally: that is
the price of a `CIVIL` row.

**Live values.** Six kernels hold 8, 12, 16, 20, 24 and 32 values at once: `k` differences of
columns, then their maximum taken in the reverse order. The time over the sum of its nodes, divided
by the values past the registers, is the feature `spill`.

**Timing.** As in 845c: 1,024 rows, both kernels settled, 15 rounds of all kernels of a feature in
turn, the median of the rounds. One line a kernel by `note`, tab-separated: `time`, feature,
reading, width, ps a row, the quartiles.

### 3.2 The table

**`sql/varka/egraph/node_times.tsv`**, made by `dev/varka_node_times.py table <results files>`. The
key is feature, width, CPU class; then `one`, `four`, the quartiles, and `price`.

- **A price is a whole number of picoseconds a row, never negative.** A difference under zero is 0
  and marked `noise`. So a sum is exact, two equal sums are equal on every machine, and no cycle of
  the graph can become cheap by going round.
- **Every line stays**, of any CPU that was drawn. Nothing is averaged over CPUs.

**`VarkaNodeTimes.java`** (main, `varka`), generated from the `.tsv` by the same script: a map from
feature to three prices.

```java
static final int UNPRICED = -1;
/** The picoseconds a row of one feature on vectors of bits; UNPRICED where nobody measured. */
static int price(String feature, int bits);
static int spill(int bits);
static int registers(int bits);     // 16, and 32 at 512
static int perWeight(int bits);     // for a kind without a price: 3.4
```

**One table for three widths.** The 128 and the 256 column come from the EPYC 7763, the 512 column
from the EPYC 9V45: the machines on which the gate runs (`PLAN.md` 4). **The 512 column is never a
copy of the 256 one**, since the gate's gain is judged at 512 bits, and the row is not done without
it. If no 9V45 comes, the rule of `PLAN.md` 4 names the class that takes its place, and the header
of the Java file names the class that was used. If the gate later has to change its class, this
column is measured again on the new one. A reader asks for a width and never for a CPU: the
kernel's text must not depend on the model of a machine.

### 3.3 The check of `PLAN.md` 3.4

**Pairs of forms**, by which the table is accepted. Each is two different trees that give the same
answers, written by hand in `VarkaNodeTimesProbes.pairs()`; no rule has to exist for it:

| one form | the other |
| :--- | :--- |
| `ConstDivide(x, c)` | `BoundedDivide(x, c)`, `x` guarded to its bound, `c` 3, 7, 60, 3600 |
| `Quarter(d)` | `(Month(d) + 2) / 3` |
| `DayOfMonth(d)`, `DayOfYear(d)` | `DateDiff(d, TruncDate(d, MONTH or YEAR)) + 1` |
| `WeekDay(d)` | `DateDiff(d, TruncDate(d, WEEK))` |
| `LastDay(d)` | the day before the first of the next month, by `TruncDate` and `AddMonths` |
| `Year(AddMonths(d, 12))` | `Year(d) + 1` |
| `x * 2`, `x * 3` | `x + x`, `x + x + x`, on both lanes |
| a wrapping sum of guarded ints, widened | the sum of the widened ints |
| a condition under a `CrossLane` | its operands widened (`VARKA-839.md` 3.4) |
| `date_add` twice and four times; `(x + a) + b` | the joined forms (`VARKA-840.md` 3.1, 3.2) |

Each stands in four settings: alone; four times over columns of its own; under one more node; beside
an output that shares its column. That is over 80 pairs. The rule of row 840 that needs a part of a
date as a value cannot be written yet; its own benchmark times it.

*Not among them*: the emit option `division`, with its magic, reciprocal and divide forms. All three
are one node and one feature, so the table gives them one price and extraction never chooses between
them.

**A pair counts only if** its times differ by over 5% and **neither form has at least as many of
every feature as the other**, fixed prices of methods included. Else every table orders it right.
The script tests this on the tallies, and prints how many pairs it dropped for it.

**Groupings**, a record that decides nothing but the pair below. 40 shapes, drawn with
`new Random(842)` from the lines of `corpora.tsv` that have two outputs or more and at most 250
rows: 20 of K2, 10 of K4 and 10 more of K1, every one with an odd number in its family, none that
gave a node to 3.1. Each is built in four ways: the default; `groupBudget=1` with `fusedCeiling=1`;
`shareChronoPrefix=false`; and with its outputs permuted (`VarkaVariants.permuted`). Kernels with
equal bytes count once.

**The pair of `VARKA-58`** is `weekofyear(d), yearofweek(d)`: once in one method, as today, and once
in two (`groupBudget=1`, `fusedCeiling=1`, `materializeChronoPrefix=false`), which is the form that
`m4/VARKA-58.md` 9 measured at 0.58 of `weekofyear` alone.

**The number.** The model's time is, over the methods of a kernel, the sum of count times price of
`talliesForTest`. The share is the counted pairs that the model orders as measured; a tie of the
model is wrong. **Accepted if, at 512, at 256 and at 128 bits each**, the share is at least 85%, it
is not below the share that weights alone reach (3.4), and the `VARKA-58` pair is ordered right. If
under 30 pairs count at a width, the row reports that the check could not be made and row 843 takes
the fallback.

**The order of attempts, fixed before the run:**

1. nodes, stores and the fixed price of a method;
2. if that fails, with `spill` for each value alive past the registers. A value is alive from its
   row to its last reader's, in the order the walk meets the rows of one method; the benchmark
   prints the most that are alive at once, by `VarkaNodeTimesProbes.alive`. The script writes
   `SPILL = true` into the Java file only if this attempt was needed;
3. if that fails, the fallback of 3.4.

The script prints the share of each attempt, of weights alone, of the groupings, and of all kernels
of different shapes, which is the letter of `PLAN.md`. The last two are records.

### 3.4 Kinds without a price, and the fallback

`perWeight` is the median, over the priced features, of price divided by the node's weight
(`VarkaNodeProps.weight`, lane operations). A kind without a line costs its weight times that. So
extraction always has a number, and a kind that a later row adds (840's parts of a date) works at
once and gets its line at the next dispatch.

**If the check fails**, `VarkaNodeTimes.MEASURED` is generated as `false`, and `price` answers
weight times `perWeight` for every kind: the number of operations, which is what `PLAN.md` 3.4 asks
for. Row 843 needs no change for it, and the report of the gate says it.

### 3.5 What is deliberately unchanged

`VarkaEmitCostTable`, its register, its suites and `emit_cost_audit.json`; every emitted byte.
Nothing in main reads the new class before 843d.

### 3.6 Registered op counts

None: no emitted code moves.

## 4. Files

| file | what |
|---|---|
| `VarkaNodeTimesBenchmark.java` (test, `org.apache.spark.sql`, new) | 3.1, the kernels of 3.3 |
| `VarkaEmitCostFit.java` (test) | `kindProbe`, `synthetic`, `asRoot` package-private |
| `VarkaNodeTimesProbes.java` (test, `varka`, new) | the kernels of a feature and of the check |
| `VarkaNodeTimesSuite.java` (test, new) | section 5 |
| `dev/varka_node_times.py` (new) | `table`, `java`, `check`, `--self-test` |
| `sql/varka/egraph/node_times.tsv` (new), `varka/VarkaNodeTimes.java` (main, new) | generated |
| results under `sql/catalyst/benchmarks` | by CPU class and width |

Hand-kept lists: `sql/varka/.gitattributes` gets `/egraph/node_times.tsv linguist-generated`, and
not `merge=varka-generated`: it is made from results files, and a conflict is settled by running the
script. `VarkaNodeTimes.java` is generated into the main tree as `VarkaEmitCostTable.java` is, and
its first comment names the command. `dev/.rat-excludes` has `.*\.tsv`. No option, no config.

## 5. Tests, and what each is for

- **`VarkaNodeTimesSuite`, "the Java table is the committed times"**: reads the `.tsv`, takes the
  CPU class the header names for each width, and compares every price. It fails if one file is
  edited alone.
- **"every feature of the corpora has a probe"**: each feature that a tally of K1, K3 or K4 counts
  has its four kernels, they emit, and `after` has the counts of `before` and the feature. It fails
  for a probe that adds two features, as a kind over a new column would. Exceptions are a list with
  a reason each, printed.
- **"the shapes of the check gave no price"**: no node of 3.1 comes from a shape of 3.3.
- **"the pairs of the check give the same answers"**: both forms of each pair, and the four builds
  of each shape, against `VarkaReference`, on a batch of `VarkaGateBatch` and on one of the ends of
  each column's allowed range, with nulls.
- **"the check can fail"**: with every price 1 the script must order at least one counted pair
  wrong.
- **`dev/varka_node_times.py --self-test`**: a table whose prices are planted wrong (two features
  exchanged) must fail the 85%; a pair of which one form holds the other is dropped; a table that
  orders worse than weights is refused; a negative difference becomes 0; a tie counts as wrong;
  without a 512-bit file the script writes no Java file and names what is missing.
- A dry run (`-Dvarka.bench.dryRun=true`) builds each kernel and drives it once.

## 6. The measurement

On the EPYC 7763, twice at 256 and twice at 128 bits; the second command adds `-f
extra-java-options=-XX:MaxVectorSize=16`:

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=VarkaNodeTimesBenchmark

and at 512 bits twice the first command with `-f expected-cpu="AMD EPYC 9V45"`. A run that draws
another CPU is sent again by the workflow itself, so each is dispatched once (`PLAN.md` 4). The
first dispatch of all runs with `-Dvarka.times.features=20` in `extra-java-options`, to see what a
feature costs. **If the whole would take over 5 hours** (the job's limit is 355 minutes), the class
is dispatched in halves, `-Dvarka.times.slice=0/2` and `1/2`; the prices that all others need are
timed in both.

The price is the median of the two runs. A feature whose two runs differ by over 1.3 times is marked
`unsteady`; it keeps its price, and section 9 lists it.

### 6.1 Predictions, registered before the run

1. The first attempt orders 75% to 95% of the counted pairs at 256 bits, and weights alone 55% to
   75%. Whether the 85% is met is open. `spill` is not needed.
2. The pair of `VARKA-58` runs at 55% to 75% of the time in one method.
3. `one` is over `four` for most kinds, by 1.1 to 2 times.
4. Between 128 and 256 bits a price doubles for most int kinds, and for a 64-bit multiplication and
   division it does not.
5. Over a tenth of the features read as 0 or `noise`: a plain int operation is lost in a loop of
   memory accesses.
6. *Added on 1 January 2027.* At 512 bits on the 9V45 a price is 45% to 65% of that at 256 bits on
   the 7763 for most int kinds, and the 85% is met there as at 256. `spill` is never needed at 512:
   32 registers.

## 7. Risks

1. **Prices under the noise.** An addition takes a hundredth of a nanosecond a row. Its price may be
   0, and then extraction does not see it. It is caught on the other side: today's form wins ties,
   and a kernel must be 2% cheaper as a whole.
2. **The runner's neighbours.** The two runs and their quartiles are in the file. Nothing is
   repeated until it looks right: a rerun is a line more, not a line replaced.
3. **A price that depends on its reader**: a comparison that ends in a mask or in a blend.
   `kindProbe` reads a condition under an `IfElse`, as the size register does. The check has the
   last word.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 842 | the table of times and its check | about 950 | 834b, 845c | 835, 837 to 840 |

`PLAN.md` lets the row wait for 834 alone. It also needs 845c's batches and 845b's corpora.

Owner's questions of `PLAN.md`: question 8, answered "512 bits", is why that column counts.

### 8.1 The build sheet

- **Title:** `[VARKA-842] Measure what each kind of node costs at three vector widths`
- **Branch:** `varka-842-node-times`, from master after 834b and 845c merged. **Builder:**
  Opus-class.
- **Size:** benchmark 220, probes 260, suite 170, script 250, lists, plan and row 50. The table and
  the results are generated.

**B0.** Structure (any other answer: stop and report):

1. `git grep -l 'class VarkaGateBatch' -- 'sql/catalyst/src/test'` prints one file.
2. `git grep -n 'talliesForTest(' -- '*VarkaLoopEmitter.java'` prints a method that takes roots,
   options and prices, as records or as rows; with rows the probes are loaded first.
3. `git ls-files sql/varka/egraph/corpora.tsv sql/varka/egraph/queries.tsv` prints both.
4. `git grep -n 'Parts kindProbe(' -- '*VarkaEmitCostFit.java'` prints one method.

Steps:

1. The probes, with the test that each feature has one. Its list of exceptions is read by eye.
2. The benchmark; the dry run in CI.
3. The script with its self-test.
4. The first dispatch, of 20 features; then those of section 6.
5. Store the results under the names of `dev/varka_bench_sections.py place`; `table`, `java`,
   `check`.
6. Section 9: the three shares at each width, the pairs that were ordered wrong with their two
   times, the unsteady features, the predictions scored. Row 842.

## 9. Outcome

Not started.
