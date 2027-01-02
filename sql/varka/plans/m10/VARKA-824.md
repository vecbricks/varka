# VARKA-824: Tests of aggregates

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Short names are
those of `VARKA-815.md`: `EJ`, `ES`, `CG` and `ST`; `J` is as in `VARKA-813.md`, and `S` is
`sql/core/src/test/scala/org/apache/spark/sql`.

## 1. Where this came from

Goals G5 and G6 of `m10/PLAN.md`: Spark's answer, and no shape slower. Each row from 815 on brings
the tests of its own functions. This row builds what none of them owns: a table test over every cell
that fuses, a proof that the tests would see a wrong buffer, a fuzzer, Spark's own aggregate suites
over the Arrow cache with a committed count, and the aggregates in the never-slower gate. The danger
it is for is named in `m10/PLAN.md` 5: two paths write one buffer, and an error there shows only
when a batch falls back in the middle of a group.

## 2. The admission check, done

1. **The oracle exists by plan.** `ST/VarkaAggregateOracle.scala` (`VARKA-815.md` 5) compares the
   partial rows of a query with those of Spark's partial `HashAggregateExec` over the same rows, as
   bytes, in both settings of `spark.sql.codegen.wholeStage`. This row does not write another.
2. **What fuses is written down.** `sql/varka/plans/m10/aggregates_probe.tsv` (row 814) has a line a
   function, type, form and mode, and a line a key type, each `fused` or `declined`. The table test
   and the fuzzer read it, so a cell that fuses joins both. A new *function* also needs its SQL name
   in a table kept by hand (3.1), and a test fails until it has one.
3. **Spark's golden files run over Arrow batches already**: `S/VarkaSQLQueryTestSuite.scala` with
   `S/VarkaArrowSource.scala` (VARKA-271), started by `dev/varka_golden_suite.sh`. Its rule puts an
   Arrow-cached copy under each `VALUES` list and file relation with a column Varka reads
   (`VarkaArrowSource.scala`, `CacheRule`), and `sql/varka/spark_suites/served.json` is a floor of
   what Varka served. `group-by.sql` has 338 executions and 15 served, `group-by-filter.sql` 432 and
   10, because their aggregates are Spark's today. **So the harness is there, and what is missing is
   a count of aggregates.**
4. **No CI job runs it.** `dev/varka_nightly.sh:170-172` does, on the laptop. The row's Done when
   says "in CI or nightly"; the aggregate files get a place in `.github/workflows/varka-fuzz.yml`,
   which runs each night on vecbricks and reports a failure as an issue.
5. **`DataFrameAggregateSuite` misses that rule.** Its shared data comes from RDDs
   (`S/test/SQLTestData.scala:42-68`): the plan's leaf is an `ExternalRDD` under a
   `SerializeFromObject` (`ES/ExistingRDD.scala:34-43`), and some tests read `spark.range`. Part D
   widens the rule for them. Some of its 219 tests assert that the plan has a `HashAggregateExec`
   (:1211-1229, :2405, :2480 and others) and will fail by design: they are listed, not skipped.
6. **`HashAggregationQuerySuite` can be run so too, with one check first.** It reads tables written
   with `saveAsTable`
   (`sql/hive/src/test/scala/org/apache/spark/sql/hive/execution/AggregationQuerySuite.scala`,
   :133-190, :1069), which are file relations. Its session is one object, `TestHive`
   (`sql/hive/src/test/scala/org/apache/spark/sql/hive/test/TestHive.scala:50-82`), whose
   `new SparkConf()` reads the JVM's `-Dspark.*` properties and sets none of the ones needed here;
   `extends SparkSession(sc)` (:185) loads the extensions of the conf (`classic/SparkSession.scala`,
   `applyAndLoadExtensions`). *Not checked, since it needs a build:* that the engine's jar is on
   `sql/hive`'s test classpath. `project/SparkBuild.scala:475` adds it to `catalyst` and `sql` only.
   Part D begins with that, with the command and the rule.
7. **The other harness for Spark's suites does not fit.** `ST/VarkaSuiteArm.scala` (VARKA-368)
   reruns each *check* of an expression suite through an evaluator, with literals lifted into
   columns. An aggregate has no such single expression. What is taken from it is its form: a
   subclass of Spark's suite, a committed list of exclusions and a record that is held to.
8. **The fuzzer of queries draws no aggregate.** `ST/VarkaSparkFuzz.scala` draws projections and
   filters over an eighteen-column fixture (`fixtureSql` :116, `drawData` :190, `draw` :311), and
   has the comparison (`outcome` :482, `difference` :544, `unexpectedError` :516) and the shrinker's
   parts. All of these are used here. The comparison sorts the rows, so a group's place does not
   matter.
9. **The planted errors need one more hook.** `setUpdateWrapperForTesting` of 815 wraps an update,
   which does not show its buffers. Part A adds a hook that does (3.1). Plan 815 does not change.
10. **The proofs run already**: `dev/varka_prove.sh --lint` checks every file of `sql/varka/proofs/`
    in the Build (`.github/workflows/build_and_test.yml:1234`), and rows 816 A and 817 B1 bring
    `sum_bound.smt2` and `wide_decimal_sum.smt2`. `decimal_sum_chunk.smt2` is there today as a
    spike, written by `dev/varka_sum_chunk_proof.py`; 817 B1 makes it generated from the kernel's
    constants. This row adds none.

*What the check rejected:* a second cache harness; running all 788 golden files each night in CI,
which take the laptop about an hour; a hand-written list of functions for the fuzzer.

## 3. The design

### 3.1 The table test and the planted errors (part A)

**`ST/VarkaAggregateCells.scala`**, an object that reads `aggregates_probe.tsv`: `fused(kind, form,
mode): Seq[Cell]`, `Cell(entry, type)`, and the column for each. The census's entry is a class
(`Sum`), so the object also keeps by hand a map from class to SQL name, one name a class. The column
names are those of row 814's view; its builder is made a method of that suite's companion object if
it is not one yet: `viewSql(rows: Int, nullEvery: Int)`.

**The grouping switch.** `spark.sql.codegen.varka.aggregate.grouping.enabled` is false by default
until row 819 E (`VARKA-818.md` 3.7), and with it false every keyed query declines. So the suites of
parts A and B set it to true themselves, in `sparkConf`, by its text and not by its constant, which
row 818 adds and part A may come before. Without that the census, which sets it, would name grouped
cells that no suite here could run.

**`ST/VarkaAggregateMatrixSuite.scala`**, with `VarkaSharedSessions`:

- one query for each type, form and mode, holding every function whose cell is fused, so about 60
  queries; the grouped ones by an `INT` key of 7 values, in runs of 5 rows and in shuffled order.
  The rows of 814's view are a function of their number, so both orders are an `ORDER BY` in the
  view;
- one query for each fused key type, `SELECT c, count(*), count(c) FROM t GROUP BY c`;
- over 4,000 rows in one partition, in batches of 64, by `withBothConf` on
  `spark.sql.execution.arrow.maxRecordsPerBatch` around both `cacheTable` and the first query, since
  the serializer reads it when the cache is filled (`ArrowCachedBatchSerializer.scala:140`), so that
  every group crosses many batches; null rates of 0, 1 in 31, 1 in 2 and all; one group all null;
  and once no rows at all;
- each through the oracle, without a fallback and with three seeds of `setFallbackForTesting`. The
  oracle compares the NaN of a sum, an average or a moment of doubles as NaN, and that of `min` and
  `max` by its bits (`VARKA-816.md` 5, `VARKA-822.md` 5).

The number of cells that were run must be the number of `fused` lines, so a cell cannot drop out.
Overflow in the middle is not here: 816's and 817's own suites hold it.

**The hook.** In `EJ/VarkaAggregateEvaluator.java`, beside 815's three:

```java
/** Sees the state after the last commit of each batch of the kernel path. A test's alone. */
interface AfterCommit {
  void after(int batch, VarkaAggregateBuffers buffers, VarkaAggregateGroups groups);
}
static void setAfterCommitForTesting(@Nullable AfterCommit hook);
```

It is called inside the region that 815's 3.1 wraps, `batch` counted from 0 in the partition.

**`every kind of buffer has a planted error that the oracle finds`**, in
`ST/VarkaAggregateFaultSuite.scala`. A *kind* is a record of the sealed list, one of its fields, and
a word of that field. The test has a table: a record's class to one query a form of it (a `BIGINT`
sum under ANSI and under `TRY`; an ungrouped and a grouped `DECIMAL(38, 2)` sum, for the held and
the written form; an average of integers and of an interval; and so on). It then

1. asserts that `VarkaAggregateFunction.class.getPermittedSubclasses()` and the table name the same
   classes, so a new record fails here until it has a query;
2. runs the query over 5 batches with no fault: the oracle passes;
3. for each word `w` of each field `f`, flips the lowest bit of group 0's value after the last
   batch, the `long` at `buffers.values(f) + 8 * w`, and asserts that the oracle fails; and for each
   field whose Spark attribute is nullable, flips the null byte, at `buffers.nulls(f)`, and asserts
   the same. Both addresses are of `VARKA-815.md` 3.3, and `Platform` reads and writes them. A field
   that Spark declares not null (`count`, `isEmpty`, the moments) has a null byte that the output
   never reads, so only its value is flipped.

The last batch is chosen so that no later one covers the fault, as a smaller value would for `min`.

### 3.2 The fuzzer (part B)

`ST/VarkaAggregateFuzz.scala`, an object, and `ST/VarkaAggregateFuzzSuite.scala extends
VarkaSparkDifferential`. A new file and not more of `VarkaSparkFuzz`, whose draws a seed must keep.

**A case:**

```scala
final case class Call(function: String, argument: String, clause: Option[String])
final case class AggCase(calls: Vector[Call], keys: Vector[String], base: VarkaSparkFuzz.Case,
    split: Option[String], fallbacks: Option[Long])
```

`base` is `VarkaSparkFuzz.draw(rows, seed, iteration)`: its data, conjuncts and ANSI mode are taken,
and its outputs serve as computed arguments and keys. From a random stream of its own:

- one to four calls. The argument is a column of the fixture three times in four, else one of
  `base.outputs`; its type is read from the analyzed schema, and the function is drawn from the
  fused cells of that type and mode. `count(*)` is always a candidate. One call in five gets a
  `FILTER` clause from the coverage's predicates;
- no key one time in three, else one to three, each a column or an output whose type is a fused key.
  With no fused key type in the census, as before row 818, there is no key; with keys, the functions
  are drawn from the `grouped` cells;
- the twelve rows of data repeated to 240 in the fixture's text, so that there are groups, in
  batches of 16 rows (`withBothConf`, as in 3.1), the view made one partition by
  `cacheFixture(fixture, _.coalesce(1))`.

A column's type comes from the schema of the fixture's view and is matched with the census's names,
so a type that joins the fixture joins the draw.

**The checks of a case, in order:**

1. The plan of the Varka session. With no `VarkaAggregateExec` the case is counted as not fused,
   with its reason, and only check 3 runs.
2. The oracle: partial rows as bytes.
3. The final answers of both sessions by `outcome`, `unexpectedError` and `difference`. If both
   raise, the conditions are compared; one partition makes the first raising row the same.
4. Checks 2 and 3 again with random batches forced to fall back, seeded by the case.
5. *The split by a predicate* (`m10/SCOPE.md` item 82), where every call is `count`, `sum`, `min`,
   `max` or `bit_*` and its record says `splittable()`: the query over the rows where `p`, where
   `NOT p` and where `p IS NULL`, `p` one of the coverage's predicates, each in Varka; the three
   answers are put together by Spark's own row code (`count` and `sum` by `sum`, the others by
   themselves, cast back to the type) and must equal the whole's. If any of the four raises the
   check says nothing, since a part may overflow where the whole does not. It finds what check 3
   cannot: an error that Spark and Varka share, such as one in the cache.

**A failure** is shrunk while its kind stays: calls, keys, conjuncts and rows, each by `ddmin`,
which `VarkaSparkFuzz` makes `private[execution]`. It is written as SQL text under
`sql/core/target/varka-aggfuzz/`, with the seed and the iteration. A reproducer worth keeping goes
to `sql/varka/fuzz/aggregates/`, and the suite replays that folder.

**Properties:** `varka.aggfuzz.iterations` (60 in the Build), `varka.aggfuzz.seed`,
`varka.aggfuzz.only`, `varka.aggfuzz.maxFailures`. The suite prints how many cases fused, raised,
were forced and were split, and fails if fewer fused than a floor. The floor is half of the share
that 2,000 cases show when part B is built, written in the suite with that run's count: a filter or
an argument may keep its rows in Spark and with them the aggregate, so the share is not known now.

**`the fuzzer finds a planted error`**: with the hook of 3.1 flipping the lowest bit of field 0 in
batch 1, the first 60 cases hold a failure, and its shrunk form has one call.

**The expected errors** are the committed `sql/varka/fuzz/expected_errors.tsv`, a hand-kept list. A
condition that only an aggregate raises gets a line with the family `Aggregates`, which
`VarkaSparkFuzzSuite`'s check of the list's families (:419) must then know.

### 3.3 The nightly job (part B)

`.github/workflows/varka-fuzz.yml` gets a job `aggregates`, a copy of `cast-suites` (:393) with its
own steps, `timeout-minutes: 120`, and it joins `report-failure.needs` (:455). Its first step runs
the fuzzer with 2,000 iterations and the day's seed. Parts C and D add steps.

### 3.4 The golden files, counted (part C)

- `VarkaArrowSource.Served` gains `aggregates: Long`: the listener counts the `VarkaAggregateExec`
  nodes of the executed plan, subqueries included. `served.json` gets the field a test and in the
  total.
- **The floor.** In `VarkaSQLQueryTestSuite`, beside the test on `served`: a test with fewer
  aggregates than its committed number fails, by name and both numbers. Unlike `served` this is a
  count and not a yes or no, as the row asks. `served` differs by one between two runs in three
  tests (`VarkaSQLQueryTestSuite.scala`, the comment on `servedFloor`). So the file is made from two
  full runs, and where the two differ the lower number is written, by hand, and named in section 9.
- **What `EXPLAIN` prints.** With Varka on, the formatted plan of a declined aggregate has the line
  `Varka: left to Spark, <reason>` (`VARKA-815.md` 3.7), and a fused one another node. A golden file
  that fails for that alone gets a line of kind `plans` in `sql/varka/spark_suites/excluded.tsv`,
  arm `varka`: its `EXPLAIN` statements are not compared and every other statement is. That is the
  existing mechanism, and no golden file is changed.
- `dev/varka_golden_suite.sh --aggregates` stands for `--file group --file aggregates --file having
  --file count.sql --file agg.sql`. A filter is a part of a name, so `udf-` and subquery files come
  with them; that is wanted. The names cover `group-by*.sql`, `grouping_set*.sql`,
  `group-analytics.sql` and PostgreSQL's `aggregates_part*.sql` and `groupingsets.sql`. The nightly
  job of 3.3 runs it with `--attribute`. The whole suite stays the laptop's.

### 3.5 Two more suites of Spark's (part D)

- **The rule widened, for these suites alone.** `CacheRule` gets two cases, behind
  `-Dvarka.goldenSuite.rdds=true`: `SerializeFromObject(_, _: ExternalRDD[_])` and `Range`, both
  when `varkaTyped`. Behind a property because the golden files read `range()` too, and their record
  should not move with this part.
- **`S/VarkaSparkSuiteRun.scala`**, a trait for a subclass of one of Spark's suites. It overrides
  `test` as `VarkaSQLQueryTestSuite` does: with no `varka.goldenSuite.arm` no test is registered but
  one that says how to run the suite. Else each body runs between `VarkaArrowSource.takeCounts()`
  and a drained listener bus, and `VarkaGoldenExclusions.decide` gives the verdict with the list
  `sql/varka/spark_suites/excluded_aggregates.tsv`, of the same format. The floor is
  `sql/varka/spark_suites/aggregate_suites.tsv`: suite, test, aggregates; it is written under
  `VARKA_GOLDEN_SUITE_REGEN=true`. The texts of `VarkaGoldenExclusions` that name `excluded.tsv`
  (:139, :200, :205, :211) take the file's name as an argument.
- **`S/VarkaDataFrameAggregateSuite.scala`**: `class VarkaDataFrameAggregateSuite extends
  DataFrameAggregateSuite with VarkaSparkSuiteRun`, its `sparkConf` through
  `VarkaArrowSource.conf(super.sparkConf, varkaEnabled = arm == Arm.VARKA)`.
- **`VarkaHashAggregationQuerySuite`** in
  `sql/hive/src/test/scala/org/apache/spark/sql/hive/execution/`, `extends AggregationQuerySuite
  with VarkaSparkSuiteRun`, marked `@SlowHiveTest` as its model is. Its conf comes from the JVM's
  properties; the first test asserts that the session has the Arrow serializer and Varka on.
  `HashAggregationQueryWithControlledFallbackSuite` is left out: it drives Spark's own map.
- **The script**: `dev/varka_golden_suite.sh --suite <class>` runs that class in place of the golden
  one, and `--module hive` builds and exports `sql/hive` with `-Phive`, and passes the settings of
  `VarkaArrowSource.conf` as `-Dspark.*` options. Two steps join the job of 3.3.

**Which tests may be on the list.** Only a test that asserts Spark's physical node, its metrics or
its memory, and that passes with `--arm cacheOnly`; its line quotes the assertion. A test that fails
on an *answer* is a bug of Varka or of the harness, and is never listed.

### 3.6 The gate (part E)

Milestone 9's row 680 has built it: `VarkaNeverSlowerBenchmark` times each row of `coverage.json`
against the row path, under a count and under `max`, at 128 and 256 bits on the EPYC 7763, in the
nightly `varka-never-slower.yml`; `dev/varka_never_slower.py` fails a row under 1.0X that
`sql/varka/ci/never-slower.tsv` does not list with its owner (`m9/VARKA-680.md`). This part adds the
aggregates to that gate and builds none of its own.

**The shapes**, from `aggregates_probe.tsv` in ANSI mode:

| family | shapes |
| :--- | :--- |
| functions, ungrouped | each fused cell |
| functions, grouped | each fused cell, by an `INT` key of 16 values |
| keys | each fused key type, 100 values, `count(*)` |
| groups | a `BIGINT` key, 1, 2, 10 and 1,000 rows a group: `count(*), sum(INT)`; `sum(DOUBLE)` |
| filters | `sum(BIGINT)` under a filter of 15% and of 85% |

Spark's arm is the same query with Varka off over the same Arrow cache, as everywhere in this
milestone. A shape for which the owner granted an exception by rule 4 of `VARKA-819.md` 6 goes on
the gate's list with row 819 as its owner. At 128 bits a slower shape needs no exception: it stays
in Varka and goes on the list, with its own row or row 800 as its owner (`m10/PLAN.md` 2.4).

**How it joins.** The class reads `coverage.json` directly (`VarkaNeverSlowerBenchmark.java:196`).
So split that reading into an interface first, in a commit of its own that moves no number, and add
an implementation that reads the cells. If the two runs pass the workflow's time limit together: a
second class with the same base, in the same workflow, with the same list. If 680 is not Done, stop:
G6 cannot be met without it.

### 3.7 What is deliberately unchanged

Every kernel, fold and node, but for one test hook. `VarkaSparkFuzz`'s draws. Spark's suites and
golden files. The overflow, memory and pass-through suites, which are rows 816 to 819's.

## 4. Files

| file | what | part |
|---|---|---|
| `EJ/VarkaAggregateEvaluator.java` | the hook | A |
| `ST/VarkaAggregateCells.scala`, `VarkaAggregateMatrixSuite.scala` | 3.1 | A |
| `ST/VarkaAggregateFaultSuite.scala` | 3.1 | A |
| `ST/VarkaAggregateFuzz.scala`, `VarkaAggregateFuzzSuite.scala` | 3.2 | B |
| `ST/VarkaSparkFuzz.scala` | `ddmin`'s visibility | B |
| `.github/workflows/varka-fuzz.yml` | the job; its steps | B, C, D |
| `S/VarkaArrowSource.scala`, `VarkaSQLQueryTestSuite.scala` | 3.4; 3.5's cases | C, D |
| `dev/varka_golden_suite.sh` | the three options | C, D |
| `sql/varka/spark_suites/served.json`, `excluded.tsv` | regenerated; by hand | C |
| `S/VarkaSparkSuiteRun.scala`, `VarkaDataFrameAggregateSuite.scala` | 3.5 | D |
| `VarkaHashAggregationQuerySuite.scala` (`sql/hive`) | 3.5 | D |
| `sql/varka/spark_suites/aggregate_suites.tsv`, `excluded_aggregates.tsv` | 3.5 | D |
| row 680's class and list | 3.6 | E |

**Hand-kept lists:** the SQL names of `VarkaAggregateCells` and the table of
`VarkaAggregateFaultSuite`, which each later row with a new function extends (A);
`sql/varka/fuzz/expected_errors.tsv` (B); the two exclusion lists (C, D);
`sql/varka/.agents/tools.md:118` for the script's options (C, D); the header of `varka-fuzz.yml`,
which says what the night runs; `sql/varka/ci/suite-times.tsv` (A, B). The suites of part D are
opt-in and need no time there.

## 5. Tests, and what each is for

The row is tests. What proves *them*:

- **`every kind of buffer has a planted error that the oracle finds`** (A): 3.1. It is the second
  half of the row's Done when.
- **`every fused cell is run`** (A): the count of 3.1. Fails if a new cell's function has no SQL
  name in `VarkaAggregateCells`.
- **`the fuzzer finds a planted error`** (B).
- **`the split check finds a planted error that both sessions share`** (B): the predicate's three
  parts with one row's data changed in one part's view. Fails if check 5 compares nothing.
- **`a reproducer replays`** (B): a case written and read back gives the same query and data.
- **`a lost aggregate fails its golden file`** (C): `dev/varka_golden_suite.sh --file group-by.sql`
  once, by hand, after adding `.set("spark.sql.codegen.varka.aggregate.enabled", "false")` to
  `VarkaArrowSource.conf` in the working tree, a line that is not committed: `group-by.sql` must
  fail on its floor. Its output goes into section 9.
- **`the session is Varka's`** (D): the first test of the hive suite.
- **`a stale line fails`** (D): a planted line in `excluded_aggregates.tsv` for a test that passes.

## 6. The measurement

Only time, since the Build runs parts A and B and the night the rest.

**The rules.** If the matrix suite takes over 240 s in the Build by its JUnit report, the shuffled
order runs with the null rate of 1 in 31 alone. If the fuzzer's 60 cases take over 240 s, the Build
runs fewer, as many as fit. If the night's job passes 100 minutes, the fuzzer's iterations are cut
to fit. Each change is written in the suite's comment with the time that caused it.

### 6.1 Predictions, registered before the run

1. The fuzzer finds at least one real difference in its first week. The scalar one did.
2. No golden file fails on an answer; a few fail on `EXPLAIN` alone.
3. Under 25 of the 219 tests of `DataFrameAggregateSuite` need a line in the list.
4. `group-by.sql` and `group-by-filter.sql` have more aggregates fused than any other golden file.

## 7. Risks

1. *A test is listed to make a run green.* 3.5's rule and the `cacheOnly` arm: a reviewer runs that
   arm for each new line.
2. *The hive suite's classpath has no engine.* Then step 1 of part D has the repair. If the repair
   changes how `sql/hive`'s other tests run, stop and tell the lead.
3. *The fuzzer finds what Spark does wrong itself*, as in the 38-digit case of `VARKA-817.md` 2.1.
   The oracle runs both settings of whole-stage code. Such a case gets a line in
   `sql/varka/fuzz/known_failures.tsv` only with the lead's word.
4. *`EXPLAIN` lines hide a wrong plan.* The floor on aggregates sees it.

## 8. Sequencing

Six pull requests. **A and then B follow row 816 and part B2 of row 817.** `m10/PLAN.md` 4 lets the
fuzzer start after row 816 alone. It waits for two parts more, 817 B1 and B2, since B2 adds
`VarkaDecimalSumFunction`: merged after A it would fail the fault suite, and plan 817 does not tell
its builder so. **C and then D follow row 819, when grouping is on by default, and B**, whose
nightly job they add steps to. C's counting and its two full runs can be done beside B; only its
last step cannot. **E waits for milestone 9's row 680** and row 819. **F is last**, after rows 820
and 822. After A only row 822 adds function records, and its plan names both lists. 817 C and D add
forms to records that exist, which fails no suite: A's builder adds their queries if they have
merged, else part F does.

Commands: `build/sbt 'sql/testOnly *VarkaAggregate*'` for A and B; `dev/varka_golden_suite.sh` for C
and D.

### 8.1 Part A: every cell, and planted errors

**Title:** `[VARKA-824] Check every fused aggregate cell, and that a wrong buffer shows`
**Branch:** `varka-824a-aggregate-matrix` from `master` after 814a, 816c, 816d, 817b2 merged
**Size:** about 650 counted lines, 30 of them of the hook.

1. Premises: `ls sql/varka/plans/m10/aggregates_probe.tsv`, and `git grep -n
   setUpdateWrapperForTesting -- sql/core/src/main` finds 815's hook.
2. `VarkaAggregateCells`, the matrix suite. If row 818 has not merged, the census has no grouped or
   key cell that is fused: the count then says 0 for them and the test passes.
3. The hook, then the fault suite over the records there are.

### 8.2 Part B: the fuzzer

**Title:** `[VARKA-824] Fuzz aggregates each night, with batches forced to fall back`
**Branch:** `varka-824b-aggregate-fuzzer` from `master` after 824a merged
**Size:** about 850 counted lines.

1. The draw, the query's text and the reproducer, with a test that 200 cases analyze.
2. The checks 1 to 4, then the split, then the shrinking, each with its test.
3. `expected_errors.tsv`: run 2,000 cases locally at low priority, or by a dispatch of the workflow,
   read each condition the list does not allow, and add a line only for one that both engines raise
   and whose reason you can state.
4. The nightly job. *If the count passes 1,000*, the split and its test become a pull request of
   their own, `varka-824b2-aggregate-split`.

### 8.3 Part C: the golden files

**Title:** `[VARKA-824] Hold Spark's golden files to the aggregates that fuse`
**Branch:** `varka-824c-golden-aggregates` from `master` after 819e, 824b merged
**Size:** about 250 counted lines without the generated file.

1. `Served.aggregates`, the floor, `--aggregates`.
2. `dev/varka_golden_suite.sh --aggregates --attribute`. For each failure: an answer that differs
   is a bug, so stop and report it; an `EXPLAIN` gets its line.
3. Two full runs with `VARKA_GOLDEN_SUITE_REGEN=true`; the floors by 3.4's rule. The lead may run
   them in the laptop's night, about an hour each.
4. The step in the nightly job; the planted check of section 5.

### 8.4 Part D: the DataFrame and hive suites

**Title:** `[VARKA-824] Run Spark's DataFrame and hive aggregate suites through Varka`
**Branch:** `varka-824d-aggregate-suites` from `master` after 824c merged
**Size:** about 650 counted lines without the generated file.

1. *First:* `build/sbt -Phive -batch "export hive/Test/fullClasspath" | tr ':' '\n' | grep -i
   varka-engine`. A line: go on. None: add `hive` to the `Seq(catalyst, sql)` of
   `project/SparkBuild.scala:475`, and ask again.
2. `VarkaSparkSuiteRun`, `--suite`, `CacheRule`'s two cases, the DataFrame suite with its list and
   floor. Run the `cacheOnly` arm first: what fails there is the harness's.
3. `--module hive` and the hive suite. If the count passes 1,000, this step is a pull request of its
   own, `varka-824d2-hive-aggregates`.
4. The two steps in the nightly job.

### 8.5 Part E: the gate

**Title:** `[VARKA-824] Time every fused aggregate shape in the never-slower gate`
**Branch:** `varka-824e-aggregate-gate` from `master` after 819e merged
**Size:** about 350 counted lines. **Waits for:** milestone 9's row 680, Done.

1. Read `sql/varka/plans/m9/VARKA-680.md` and its class; choose (a), (b) or (c) of 3.6 and write the
   choice in section 9 before the code.
2. The shapes, the run at both widths, the band.
3. A shape under 1.0X by more than its band: its row declines it or makes it faster, by a new part
   there; it goes on the list only with the lead's word and an owner row.
4. Plant a slow shape (a sleep in the fold's test wrapper) and show that the gate fails.

### 8.6 Part F: strings, moments and the last count

**Title:** `[VARKA-824] Fuzz string keys and raise the floors of Spark's suites`
**Branch:** `varka-824f-strings-and-floors` from `master` after 820c, 822a, 822b, 824b, 824d merged
**Size:** about 350 counted lines.

1. The fuzzer's fixture wraps `fixtureSql` with two `STRING` columns: one of 1 to 8 bytes over 4
   values, one of 0 to 20 bytes over 12, with an empty string, a null and bytes above 127, each
   chosen by a hash of the row's `l`. If 821 A has not merged, a value stays within 16 bytes.
2. `varkaTyped` in `VarkaArrowSource` also accepts a relation whose only readable columns are
   strings of the default collation; regenerate both floors, which may only rise.
3. The fault table's queries for a decimal average and a decimal `min` and `max` of over 18 digits
   (817 C and D), where part A came before them.
4. **A planted error in a key**, in `VarkaAggregateFaultSuite`: the hook flips the lowest bit of the
   first word of group 0 in the `VarkaKeyStore` (its address through a package-private accessor of
   `VarkaKeyedGroups`), for the range form, the table and a string key. The oracle must fail.
5. The Done when, read line by line: each item of `m10/PLAN.md` 6 with the job that runs it and a
   link to a green run, in section 9; `ls sql/varka/proofs` has the three files of section 2 item
   10.

## 9. Outcome

Not started.
