# VARKA-814: The census of aggregates

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Nothing was
compiled or run for this plan. `EX` is `sql/core/src/main/scala/org/apache/spark/sql/execution`
and `ST` is `sql/core/src/test/scala/org/apache/spark/sql/execution`.

## 1. Where this came from

Goals G3 and G4 of milestone 10 are counts: 24 names of aggregate functions, and every key type,
"each fused over every type ... or names the reason" (`m10/PLAN.md` 1.1). Nothing counts them. The
census of milestones 8 and 9 covers scalar expressions only, and gives all 88 names of the
registry's aggregate section one reason, "aggregate: Varka fuses scalar projections and filters"
(`dev/varka_census.py:167`). Later rows report their progress as cells of this census (816: "each
function's census cells are fused or named"), so it comes before the operator.

## 2. The admission check, done

**The cells.** The 24 names of G3 are 17 classes, read from `FunctionRegistry.scala:807-891`:

| class | names |
| :--- | :--- |
| `Count`, `CountIf` | `count`; `count_if` |
| `Sum`, and `TrySumExpressionBuilder` | `sum`; `try_sum` |
| `Average`, and `TryAverageExpressionBuilder` | `avg`, `mean`; `try_avg` |
| `Min`, `Max` | `min`; `max` |
| `StddevSamp`, `StddevPop` | `stddev`, `std`, `stddev_samp`; `stddev_pop` |
| `VarianceSamp`, `VariancePop` | `variance`, `var_samp`; `var_pop` |
| `BitAndAgg`, `BitOrAgg`, `BitXorAgg` | `bit_and`; `bit_or`; `bit_xor` |
| `BoolAnd`, `BoolOr` | `bool_and`, `every`; `bool_or`, `any`, `some` |

Names of one class share its cells, so the probe asks a class once and the script gives the answer
to each name. `try_sum` and `try_avg` build `Sum` and `Average` in another mode, and are probed as
functions of their own.

**What decides that a cell fuses.** For a scalar the compiler alone answers. For an aggregate the
physical plan does, since the optimizer rewrites the function (`Optimizer.scala`,
`DecimalAggregates`) and Spark wraps a floating key (`SparkStrategies.scala:646-652`). So the probe
plans a real query and looks for a Varka node, in `sql/core`, as no catalyst test could.

**The model to follow.** `VarkaCastMatrixSuite` asks the compiler for every pair of types and writes
`casts_fused.tsv` under `VARKA_CASTS_REGEN=true` (`VarkaCastMatrixSuite.java:234,322`); the script
derives the rest and `--check` fails on a stale file. Nobody writes "fused" by hand. This row does
the same.

**The two float entries.** `known_fp_normalized` and `normalize_nan_and_zero` are in the curated
file's `[implicit excluded]` section, `sql/varka/plans/m9/census_curated.txt:251-252`, with the
reason "no query reaches Varka with it". Two facts limit how they come back:

- `m8/census_curated.txt` is closed: `M8_CLOSED` in `dev/varka_census.py` holds its hash. **The open
  milestone's file is edited, and which one that is changes**: 9 today (`CURRENT`,
  `dev/varka_census.py:134`; `VarkaCensusFiles.MILESTONE`), 10 once milestone 9 closes. The builder
  reads both constants first. This plan writes `m<N>` for it.
- A type counts as fused there only if a row of `coverage.json` holds the class over it
  (`dev/varka_census.py`, `row()`). No SQL projection or filter builds either class, so no coverage
  row can. The evidence has to be the key probe below.

**What the check would have rejected.** Had every function planned the same node for all types, a
list by hand would do. It does not: `sum` over `DECIMAL(7, 2)` is a `BIGINT` sum of `UnscaledValue`
by the time Varka's rule runs, and over `DECIMAL(15, 2)` it is a decimal sum.

## 3. The design

### 3.1 The probe

`ST/VarkaAggregateCensusSuite.scala`, with `VarkaSharedSessions`, plans one query a cell against a
view cached with the Arrow serializer, and writes `sql/varka/plans/m10/aggregates_probe.tsv`:

```
kind      entry   type           form       mode    answer    detail
function  Sum     DECIMAL(15,2)  ungrouped  ansi    declined  <the reason, 3.3>
key       -       DOUBLE         grouped    legacy  declined  <the reason>
```

- **`kind=function`**: `SELECT f(c) FROM t` and `SELECT f(c) FROM t GROUP BY k`, `k` an `INT`
  column.
- **`kind=key`**: `SELECT c, count(*) FROM t GROUP BY c`.
- **Types**: one column a census type of `types.tsv`, read from `VarkaTypes` so that a new type adds
  its cells; four decimals, `(7, 2)`, `(15, 2)`, `(25, 2)` and `(38, 6)`, one for each way the
  optimizer and the buffer treat them; both widths of year-month and day-time interval are one type;
  and `STRING`, `CHAR(4)`, `VARCHAR(4)`, `BINARY`. That is about 20 columns, all nullable.
- **`count(*)`** is an entry of its own with the type `*`, beside `count(x)`.
- **Modes**: `legacy` and `ansi`, by `spark.sql.ansi.enabled`. `TRY` is in the function's name.
- **Answers**: `illegal` where Spark's analyzer refuses the query, or takes it only by casting a
  string column; `declined` where the plan has no Varka aggregate; `fused` where it has one, all of
  it, with one more test: the query runs over 100 rows, its answer equals Spark's, and no batch fell
  back. A cell that plans a node which always falls back is `declined`, detail "falls back".

"A Varka aggregate" is `VarkaAggregateCensusSuite.isVarkaAggregate(plan)`: a `VarkaFilterCountExec`
today, and row 815 D puts its node there instead. Today's count node needs a filter below it and the
probe's queries have none, so `count(*)` reads `declined` until row 815.

About 1,500 plans: 18 entries by 20 types by 2 forms by 2 modes, and the keys. Queries of one mode
and form are planned in one test. The view has one batch, so a fused cell costs one small run.

### 3.2 The script

`dev/varka_aggregate_census.py`, new, with the shape of `varka_census.py`: no argument rewrites,
`--check` compares, `--summary` prints the counts, `--self-test` runs the doctests. It imports
`registry()` from `varka_census.py` and reads:

- the registry: the 24 names and their classes. A name of G3 that is gone, or that changed its
  class, fails.
- `aggregates_probe.tsv`: every "fused" and "declined".
- `aggregates_curated.txt`, the judgement half: for the declined cells, who owes them.

It writes `sql/varka/plans/m10/aggregates.tsv`, one line a name, type and form, with the columns
`name class type form legacy ansi scope row reason`, and a generated block in `docs/sql-varka.md`.

**The curated file.** One rule a line, the first that matches wins:

```
# entry | types | form | row or "out" | reason
Min,Max | STRING,CHAR(4),VARCHAR(4),BINARY | * | out | no fixed-width buffer (m10/PLAN.md 2.7)
Count,* | * | ungrouped | 815 | the operator
Sum,Average | DECIMAL(15,2),DECIMAL(25,2),DECIMAL(38,6) | ungrouped | 817 | the two-word sum
key | STRING,CHAR(4),VARCHAR(4) | grouped | 820 | string keys to 16 bytes
```

The builder writes the rest from the rows of `m10/PLAN.md` 3: 816 (sum, avg, min, max and `try_`,
`count_if` over the other types), 817 (`min`, `max` of decimals), 818 and 819 (every grouped cell
and every fixed-width key), 821 (longer strings), 822 (`stddev*`, `var*`, `bit_*`, `bool_*`).

**The errors it raises**, each with the line at fault: a declined cell no rule matches; a rule that
matches no declined cell (so a cell that fuses makes its rule stale, and the pull request that fuses
it must remove it); a rule naming a row that does not exist or is Done; a type of `types.tsv` with
no cells.

**The counts.** The denominator is every legal cell whose rule is not `out`. "Out" cells are printed
beside it with their reasons and never silently dropped.

### 3.3 The reason of a decline

Until row 815 there is no aggregate compiler, so `detail` is "no Varka aggregate". Row 815's planner
records a `VarkaDecline` for each aggregate it leaves (`VARKA-815.md` 3.7), and the suite then
prints its text. The suite reads it through one method, `declineOf(plan)`, that returns the constant
until part D of row 815, which writes the tag, makes it read the tag (`VARKA-815.md` 8.6).

### 3.4 The scalar census

In `m<N>/census_curated.txt` the two float entries move from `[implicit excluded]` to `[implicit]`:

```
known_fp_normalized|KnownFloatingPointNormalized|internals|FLOAT|same||plumbing|818,819|...
normalize_nan_and_zero|NormalizeNaNAndZero|internals|FLOAT|same||plumbing|818,819|...
```

with the note "a floating grouping key brings it (`m10/PLAN.md` 2.5); the compiler has its arm and
no operator asks for it yet". They count as unfused, which is true: no query fuses them today. When
a floating key fuses, `coverage_index()` must see it: it gains the classes `NormalizeNaNAndZero` and
`KnownFloatingPointNormalized` over `float` and `double` **from the key cells of
`aggregates_probe.tsv`** (`key`, `FLOAT` or `DOUBLE`, `fused` in both modes). This row writes that
read and its doctest; row 819 turns it on by fusing.

Two texts change in `dev/varka_census.py`: `SECTION_EXCLUSIONS["aggregateExpressions"]` becomes
"aggregate: counted by the census of aggregates (`dev/varka_aggregate_census.py`)" and
`OPTIMIZER_ONLY` no longer names the two entries. The owner's decision of 13 December 2026 took them
out and row 814, of the plan the owner accepted, puts them back; the note quotes both dates.

`unscaled_value` stays excluded here. Row 816 D gives it a compiler arm and moves it the same way.

### 3.5 The published coverage

In `docs/sql-varka.md` the support table's opening sentence (:269) says it counts *scalar functions
and operators* and links the new block. The new block, "Aggregate functions and grouping keys", has
two tables: a function a row and a type family a column, each cell `fused`, `declined` with the row,
or `-` for illegal, for ungrouped then grouped; and the key types. Both name their file. The
README's or a post's count, if it quotes one, names the census it is of.

### 3.6 What is deliberately unchanged

`census.tsv`'s format and milestone 8's files. No kernel, so no op count is registered. The other 64
aggregate names stay excluded by the section's reason; `m10/PLAN.md` 1.2 lists them.

## 4. Files

| file | what |
|---|---|
| `ST/VarkaAggregateCensusSuite.scala` | new: the probe |
| `dev/varka_aggregate_census.py` | new: the script |
| `sql/varka/plans/m10/aggregates_probe.tsv`, `aggregates.tsv` | new, generated |
| `sql/varka/plans/m10/aggregates_curated.txt` | new, by hand |
| `sql/varka/plans/m<N>/census_curated.txt`, `census.tsv` | the two entries; regenerated |
| `dev/varka_census.py` | 3.4 |
| `docs/sql-varka.md` | the block, the sentence, a line in the list of scripts |

**Hand-kept lists the new script and files must join.** Each place names `varka_census.py` today, so
`git grep -n "varka_census" -- dev .github sql/varka/.agents` finds them all:
`.github/workflows/build_and_test.yml:1994`, `dev/varka_precommit.sh:630-638` (the input pattern
gets `aggregates_`), `dev/varka_push_check.py:562` and its two self-test stubs (:997, :1185),
`dev/varka_ops/pre-pr.sh:410`, `dev/varka_regen_generated.sh` (the probe suite as a step, the script
at :148), `dev/varka_regen_inputs.py`, `dev/varka_generated_merge.py`,
`dev/varka_ci_checkout.sh:144`
(and its test's stub, `dev/varka_ci_merge_test.sh:85`), `.github/workflows/varka-fuzz.yml:448`,
`dev/varka_nightly.sh:166`, `dev/varka_ops/common.sh:82` (a pattern of script names) and
`dev/varka_ops/README.md:85`, `dev/sparktestsupport/modules.py:178`,
`sql/varka/.agents/tools.md:380`, and `sql/varka/.gitattributes` for the two generated files.
`sql/varka/ADDING_A_TYPE.md` gets one step: regenerate the probe.

## 5. Tests, and what each is for

- **`the probe file is what the tree plans`** (the suite): fails where a pull request makes a cell
  fuse, or stops one, and does not regenerate. *This is the gate of the row's Done when*, with the
  `--check` below.
- **`a planted node flips its cell`**: `isVarkaAggregate` given a matcher that accepts a plain
  `HashAggregateExec` answers `fused` for `sum(INT)`. Fails if the probe cannot see a node.
- **`a cell that always falls back is declined`**: with `VarkaColumnarToRowExec
  .setFailKernelForTesting(true)` the ungrouped `count(*)` over a filter, today's one node, reads
  "falls back". Fails if the probe trusts the plan alone.
- **`every type of the registry has its cells`**: fails when milestone 9 adds a type and the view
  does not.
- **`--self-test`** of the script: doctests on a temporary folder, one for each error of 3.2, one
  for a name that shares a class, one for the denominator.
- **`dev/varka_aggregate_census.py --check`** in the Build, and `dev/varka_census.py --check`.
- **Existing**: `VarkaTypeConformance` compares the census with the compiler for the forms a suite
  lists, by the entry each form names (`owedTo`). No form names the two float entries (`git grep
  known_fp_normalized -- sql/catalyst/src/test` finds nothing), so none can drift, and none is
  added: there is no SQL text for one. Run `catalyst/testOnly *Conformance*` to confirm.

## 6. The measurement

None: no kernel changes. The suite's own time matters, since each pull request runs it. *Rule:* if
the suite takes more than 60 s in the Build, drop the `legacy` half of the grouped function cells,
whose answer differs only for `sum` and `avg`, and say so in the script's header.

### 6.1 Predictions, registered before the run

1. With no row of the milestone built, no function cell and no key cell is `fused`, ungrouped
   `count(*)` included. Any other count means that the probe is wrong.
2. The denominator is the same in both modes but for cells the analyzer refuses under ANSI.

## 7. Risks

1. *The scalar census moves milestone 9's done-when.* Two unfused entries join its denominator while
   it runs. So part B waits until milestone 10 is `CURRENT`, as section 8 says.
2. *A generated file conflicts in every pull request that fuses a cell.* It is one line a cell,
   sorted, and has the merge driver.
3. *The suite is slow.* 6's rule.

## 8. Sequencing

Two pull requests. Both wait for milestone 9 to close. A does not wait for 813.

### 8.1 Part A: the probe, the script and the docs block

**Title:** `[VARKA-814] Count the aggregate functions and keys Varka runs`
**Branch:** `varka-814a-aggregate-census` from `master`
**Size:** about 750 counted lines: 200 of the suite, 350 of the script with its doctests, 120 of the
curated file, 80 of lists and docs. The generated files do not count.

1. Premises: `grep -n "^CURRENT" dev/varka_census.py`; the 24 names still in
   `FunctionRegistry.scala` with the classes of section 2.
2. The suite, writing the probe file under `VARKA_AGGREGATES_REGEN=true`. Look at the file: every
   cell is `declined` or `illegal`.
3. The curated file, then the script until `--check` passes.
4. The docs block, then the hand-kept lists of section 4.
5. `build/sbt 'sql/testOnly *VarkaAggregateCensusSuite'`, `dev/varka_aggregate_census.py
   --self-test` and `--check`, `dev/varka_push_check.py --self-test`.

### 8.2 Part B: the two float entries

**Title:** `[VARKA-814] Put the float-key expressions back in the census`
**Branch:** `varka-814b-float-key-entries` from `master` after 814a merged
**Size:** about 120 counted lines. **Waits for:** 814a, and `CURRENT = 10` in `dev/varka_census.py`.

1. Move the two lines, write the read of the key cells and its doctest, change the two texts.
2. `dev/varka_regen_generated.sh --all`, then the conformance suites of section 5.

## 9. Outcome

Not started.
