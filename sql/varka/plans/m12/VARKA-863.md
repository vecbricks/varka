# VARKA-863: The reader that learns

Code was read at `c3c43cdb081`; every `file:line` is of that commit. Short names: `ES` is
`sql/core/src/main/scala/org/apache/spark/sql/execution`, `EJ` the same package under
`src/main/java`, `CG` is
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, `CV` its package
`varka`, and `J` is `sql/core/src/test/java/org/apache/spark/sql/execution`. Row 857's classes are a
plan, not code (`VARKA-857.md` as corrected at `aed8bc06fb2`): look up each name before a part
starts, and follow the code where it differs.

## 1. Where this came from

Milestone row K (`PLAN.md` 2.4). Row 857 runs a filter in the scan as one kernel over all of the
filter's columns. Velox orders the parts of a filter while it runs, by the time spent for each row
dropped, and reads the next column only for the rows that are left (Pedreira and others, PVLDB
15(12), 4.5.1; `m10/SCOPE.md` item 52). And `PLAN.md` 2.4 says that a range which the filter proves
can take the check off an operation above it.

## 2. The admission check, done

1. **What an order can save.** Not kernel time: a comparison costs a small part of a nanosecond a
   row (`hard.txt` of the spike has whole queries at 0.6 to 1.3 ns on an EPYC 7763). It saves
   *reading*: a page of the second column with no row left is not decompressed, and that took 12.525
   ns a row for Snappy on prices (`codec.txt` beside it).
2. **So it needs a first condition that drops nearly all rows, or drops them in long stretches.** A
   page has 20,000 rows by default. Kept rows at random leave a page empty often only if fewer than
   one in 20,000 stay. In the six queries only q6 has several filter columns, and its files as made
   have rows left on every page. **So q6 gains next to nothing**, and the case for this row is a
   filter such as `key = 7 AND price > 100`.
3. **The step can be timed before it is built.** `count(v), count(s) .. WHERE a` reads `s` for the
   rows that `a` keeps, by row 857. That is what the ordered filter `a AND f(s)` would do. Beside
   `count(v) .. WHERE a AND f(s)`, which reads all of `s`, it shows the whole gain (6). The column
   `v` has to be there: `offeredConjuncts` (`StorageFilterPlanning.scala:43`) offers nothing if the
   filter reads every column of the scan, so `count(*) .. WHERE a AND f(s)` has no filter in the
   scan.
4. **Errors.** Spark evaluates `a AND b` left to right for each row. If `b` can raise and `a` is run
   first, a row that `a` drops hides the error. Row 857's one kernel over all conjuncts does not
   have the problem: it sees every row, and a batch with an error passes whole.
   `VarkaConjunctOrder.canRaise` (`CG/VarkaConjunctOrder.java:672`) is false only where nothing can
   raise.
5. **What the filter proves is known at planning.** `VarkaBlockRanges.narrow` (857e) gives a range
   for each column outside of which no row passes. It holds for the rows that leave the filter
   *above* the scan, which always runs and is exact. It does not hold for what leaves the scan: a
   kernel that is not ready passes every row.
6. **What a range is worth.** A checked `INT` or `BIGINT` product does not compile at all unless the
   operands' ranges rule overflow out (`CG/VarkaNodeCompiler.java:1685`), and today no range of a
   column is known (`CV/VarkaRangeAnalysis.java`, the arm of `ColumnRef`). So under ANSI `price *
   qty` stays on the row engine, even behind `price BETWEEN 1 AND 1000 AND qty BETWEEN 1 AND 50`.
   That is the gain. For `+` and `-` the check itself is cheap in wide lanes: 19,180 against 19,449
   million rows a second at 512 bits, 13,781 against 18,776 at 128
   (`sql/varka/skills/vector-api-and-width.md:638`), far below what a scan costs a row.
7. **Ranges found while reading are not used.** The statistics of a row group would need a second
   kernel for each set of ranges. For `+` and `-` point 6 says how little that saves. A product is
   planned on the driver as fused or not, before a file is open. So the ranges come from the filter
   alone, at planning, and cost nothing at run time.

**What needs a run**: point 3, which is part 863a.

## 3. The design

### 3.1 The groups of a filter (863b)

`EJ/varka/VarkaFilterGroups.java`: `static List<Group> of(List<Expression> conjuncts,
List<Attribute> columns, Expression whole)`, on the driver; a group is a list of conjuncts and the
ordinals of its columns.

- Conjuncts that share a column are in one group, so **no column is in two groups**. More than four
  groups: the fourth takes the rest. Their first order is that of the filter.
- **One group, and so no order at all, if any conjunct of `whole` can raise**, by `canRaise`,
  offered to the scan or not. No attempt is made to order the others around it. `canRaise` also
  calls decimal arithmetic raising, and such filters stay as row 857 has them.
- `VarkaScanFilter` gets the groups. Each has a `VarkaFilterEvaluator` of its own over its columns,
  made at first use, beside the one for the whole filter. So a filter has at most five kernels.
- **A filter that reads every column of the scan.** Row 857 offers none (`VARKA-857.md` 3.2) and
  leaves the gap to this part; its block skipping (857f) applies to such a query with or without us.
  So `VarkaScanFilters.offer` picks the conjuncts itself, by the three conditions of
  `offeredConjuncts` without its last one, and if they cover all columns it offers them only if
  there are two groups or more, with `VarkaScanFilter.onlyBySteps` set. Then the whole filter's
  kernel is never used: a window that is not measured and not worked by steps passes whole.
- A join's Bloom filter (857d) is no group. It runs last, as today, and gives up by its own rule.

### 3.2 One window by steps (863b)

In `VarkaFilteredRowGroups`, step 3 to 5 of `VARKA-857.md` 3.3, if an order is set. `left` is a
`RowRuns` with the window's rows. For each group in order:

1. read the group's columns for `left`, by `VarkaColumnReader.read(RowRuns, FieldVector)`;
2. ask the group's evaluator: `canRun`, `kernelReady`, `filterMask`, as 857 does; if one says no or
   declines, all rows of `left` pass this group;
3. pack the columns of the groups before it and its own by the mask (`CompactRows`, in place), and
   narrow `left`: `RowRuns.keep(MemorySegment mask)`, new;
4. if `left` is empty, stop. The later groups' columns are not read; their readers pass over these
   rows at the next `read`, since runs carry places in the row group.

After the last group the columns lie where step 5 of 857 leaves them, so steps 6 to 8 do not change.
If `at` is over 0 the window is worked in the second set of vectors and appended at the end.

**A column that the file lacks**: as in 857, `VarkaFilteredRowGroups` is used only for a file that
has all of the filter's columns. Any other file is read without a filter in the scan, so no group
ever sees such a column.

What is fetched does not change: step 2 of 857 fetches all filter columns. Only what is
decompressed and decoded gets less. A damaged page that is passed over raises nothing, as with every
late column of row 857, and a file for which `mustReadEveryRow` is true has no scan filter at all.

### 3.3 What is learned, and for how long (863b)

**One window decides, for one row group.** The *measuring window* is the first of a row group for
which the kernels of all groups are ready and answer. In it each group reads its columns and runs
its kernel over **all** rows, apart from the others, and `clock` is read before and after. So each
group has its time and its own share, and no group is judged by the rows another one left. The
answer of the window is the AND of the masks. Until then windows go through the whole filter's
kernel as in 857, and `kernelReady` is asked of each group's evaluator too, so that they warm up. If
a group's kernel is never ready, or declines each time, there is no measuring window and the row
group ends as in 857.

`EJ/varka/FilterOrder.java`, a pure function:

    static int[] of(long[] nanos, int[] passed, int rows)

ascending by `nanos[g] / (rows - passed[g] + 1.0)`; a tie keeps the filter's order. Then:

- **`KEEP_LIMIT` first**, as 857 has it: the first window of the row group that was answered, by the
  whole kernel or by all groups, decides once. If it keeps more than this share, the rest of the row
  group has no filter in the scan, and nothing is measured any more.
- **`FIRST_LIMIT`**: if the first group keeps more than this share, an order saves little, and the
  rest of the row group goes through the whole filter's kernel; with `onlyBySteps` it has no filter
  in the scan.
- Else the rest of the row group goes by steps.

Nothing is kept: the next row group measures again, and no number passes to another file, task or
query. The cost is one window a row group in which several small kernels run in place of one. A
thread that loses the processor during that window can cause a poor order for one row group, never
a wrong answer.

**For tests**: `clock` is a `LongSupplier`, `System::nanoTime` by default, set by a package-private
hook, as are the two limits; `VarkaFilteredRowGroups.orders()` lists the order of each row group.
**Metric** `numRowsDroppedEarly`: rows that some group did not have to read. In v2 a
`CustomSumMetric`. `numPagesSkipped` now also counts pages of later groups.

**Switch**: `spark.sql.codegen.varka.parquet.filterOrder.enabled`, internal; false until section 6
has set `FIRST_LIMIT`, then true. Off: 857 as it is.

### 3.4 Ranges from the filter to the compiler (863c)

For every source and not for Parquet alone, since it reads only the plan.

- `EJ/VarkaFilterRanges.java`: `static Map<ExprId, VarkaBlockRanges.Range> of(SparkPlan child)`, and
  `ofCondition(Expression condition)`, which it ends in.
  While `child` is a `FilterExec` or a Varka filter node, its whole condition is added and `child`
  becomes its child; any other node ends the walk. Conjuncts with a subquery are left out. Then
  `VarkaBlockRanges.narrow(condition, nothing known)`, kept for `INT` and `BIGINT` columns that have
  both ends. `narrow` lets no exception out (857e).
- `VarkaAdmission` (`CG`), which every production caller of `compilePartial` passes alike, gets a
  third component `columnRanges`, empty in `NO_HOST_REFUSAL` and in its two-argument constructor. So
  the rule, the node, the fusion report and the evaluator in the task cannot differ. The callers:
  `VarkaColumnarRule.scala:297`, `VarkaProjectExec.scala:97`, `VarkaColumnarToRowExec.scala:131`,
  `VarkaFusionReport.java:103` and `VarkaKernelEvaluator.java:217`. The nodes work the map out from
  their child in a lazy value, on the driver, and hand it to the evaluator. **It is no field of a
  node**, so the plan's canonical form and the reuse of exchanges do not change. Milestone 10's
  aggregate passes the ranges of the filter it absorbed, by `ofCondition`.
- `DeclineSink` keeps the ranges by input slot: `columnRef`, when it makes the slot of an `INT` or
  `BIGINT` column with a range, notes it. `VarkaRangeAnalysis.Literals` gets a third component,
  `IntFunction<Range> columns`, `UNKNOWN` in the old constructor; the arm of `ColumnRef` under
  `Kind.INT` returns it on the int and the long lane. `rangeLiterals`
  (`VarkaNodeCompiler.java:1457`) passes the sink's.
- Nothing else is needed: `cannotOverflow` then takes the check off, or lets the product compile.
  The node's mode is part of the shape key, so a kernel without a check is another kernel.
- **Why it is right.** The nodes see the rows that passed the filter, or, in an aggregate that
  absorbed it, use only the results of those. For each such row whose columns are not null, each
  column lies in its range. A row that was dropped, or a null, may hold anything and its lane may
  wrap; without a check nobody looks at it. **Nobody else sees the ranges**: `rangeLiterals` has two
  callers, `cannotOverflow` and the test for `INT`'s least value beside it
  (`VarkaNodeCompiler.java:1446`, `:1475`), and both only take a check off. Every other question
  comes with `Literals.intsOnly`, where a column stays unknown. *Not given*: dates, whose bound is a
  check of its own (`CONTRACT`), and columns under a node other than a filter.
- If milestone 11's 847b is merged (`git grep -n "record VarkaColumnRange"`), the ranges also go
  into `CompiledVarkaProjection.columnRanges`, by kernel input, since they must be part of
  `VarkaKnown` there.

### 3.5 What is deliberately unchanged

The filter above the scan, its order and its errors. The order inside one kernel. What is pushed to
parquet-java. Statistics of a row group are not given to a kernel (section 2, point 7). No op counts
are registered: a kernel without its check is a form that exists today.

## 4. Files

| file | part |
|---|---|
| `J/benchmark/VarkaFilterOrderBenchmark.java` (new) | a, then b |
| `J/benchmark/VarkaFilterRangesBenchmark.java` (new) | c |
| `EJ/varka/VarkaFilterGroups.java`, `EJ/varka/FilterOrder.java` (new) | b |
| `VarkaScanFilter`, `VarkaFilteredRowGroups`, `RowRuns`, `SQLConf`, the metrics (changed) | b |
| `EJ/VarkaFilterRanges.java` (new) | c |
| `VarkaAdmission`, `DeclineSink`, `VarkaNodeCompiler`, `VarkaRangeAnalysis` (changed) | c |
| the five callers of 3.4 (changed) | c |

Hand-kept lists: `docs/sql-varka.md`, the reader's section (b) and the sentence that a checked
product fuses only under a bound (c); `sql/varka/MAP.md` (b, c); a new configuration needs
`build/sbt 'hive/testOnly *SparkConfigBindingPolicySuite'` (b); the matrix's record of compiles
reads `VarkaAdmission` through `VarkaCompileObserver` and needs no change.

## 5. Tests, and what each is for

**The filter above hides everything the scan does wrong or not at all.** So each test of 863b
compares the answer with Spark's reader *and* asserts `orders()` or a count. Unless it says
otherwise, `spark.sql.codegen.varka.warmup.enabled` is false, so kernels are ready at once, and
`clock` is planted.

863b, `VarkaFilterOrderSuite`:

1. `theFormula`: `FilterOrder.of` on tables written by hand: a dear group that drops much before a
   cheap one that drops little, and the reverse; nothing dropped; ties.
2. `aPlantedClock`: three groups; the clock makes each of the six orders the right one in turn;
   `orders()` shows it and the rows are Spark's. *Fails if times go to the wrong group.*
3. `laterPagesAreNotDecompressed`: the first group keeps one row in the middle of a page: one page
   of the second column is loaded, by the counter of `VarkaPageCodecs`. *Fails if all groups are
   read first.*
4. `severalWindows`: kept rows spread over 40 windows, with nulls and a `DECIMAL(38,10)` in the
   later groups, appended behind `at`; the next window after one that ended early reads the right
   rows. *Fails if a reader is not moved on over rows it did not read.*
5. `errorsAreSparks`: ANSI, `a = 5 AND i + 1 > 0` and `i + 1 > 0 AND a = 5`, the greatest `INT` in
   `i` where `a` is 4. First the test asks the plan: both conjuncts are in the scan's filter, which
   a division would not be, as no kernel takes it. There is one group, `orders()` is empty, the
   first query returns Spark's rows and the second raises as in Spark. *Planted once by hand*:
   without the rule of 3.1 the second query returns rows.
6. `aGroupThatIsNotReady`: warm-up on and a new shape: right rows, and no order until all groups'
   kernels are ready; then an order. *Fails if a cold window is taken for the measuring one*: all
   rows would seem to pass, and `KEEP_LIMIT` would switch the filter off.
7. `aGroupThatDeclines`: a guard of one group fires in some windows: right rows, others still drop.
8. `eachRowGroupAnew`: two row groups whose data ask for opposite orders: two orders.
9. `theLimits`: one test on each side of `KEEP_LIMIT` and `FIRST_LIMIT`, set by the hook; and a
   group whose kernel never gets ready under a filter that keeps all: 857's limit still ends the
   filter.
10. `sharedColumns`: ANSI off, `a > 1 AND a + b < 9 AND c = 2` has two groups, and one with ANSI on,
    since the sum can raise; six columns have four.
11. `allColumnsInTheFilter`: `count(*) WHERE a = 7 AND x > 0`: rows dropped in the scan by steps;
    with `FIRST_LIMIT` at 0, none dropped after the measuring window. *Fails if nothing is offered.*
12. `aColumnThatTheFileLacks`: a table of an old and a new file, the filter on the new column, with
    and without a default value: Spark's rows, and an order for the new file alone.
13. The tests 9 to 15 of `VarkaScanFilterSuite` once more with this switch on, v1 and v2.

863c, `VarkaFilterRangesSuite`, over cached tables and a Parquet file:

14. `aProductFuses`: ANSI, `a * b` in `INT` and in `BIGINT` over `WHERE a BETWEEN 0 AND 1000 AND b
    BETWEEN 0 AND 1000`: the projection is a Varka node with no residual entry, and the rows are
    Spark's. The same with no filter: residual. *Fails if ranges do not arrive.*
15. `oneTooWide`: bounds whose product is 2^31 exactly stay residual, and the overflow raises; with
    2^31 - 1 it fuses and is right at that row.
16. `droppedRowsAndNulls`: rows outside of the filter whose product overflows, and nulls over
    stored values that overflow: no error and right rows; also under `sum(a * b)` where milestone
    10's aggregate absorbs the filter. *Fails if a check stays for rows that do not count.*
17. `whatEndsTheWalk`: a projection that renames, a union, and a limit between the filter and the
    product; `a > 0 OR b > 0`; a subquery in the filter: residual, right rows.
18. `everyCallerAlike`: `EXPLAIN`'s fusion report, the node's own list and the task's compile name
    the same fused entries.
19. `VarkaRangeAnalysisSuite` gets the arm: a column with a range, on both lanes; a narrow column
    keeps its type's range.

## 6. The measurement

**863a**, `VarkaFilterOrderBenchmark`, over `wide` as made, Snappy and uncompressed. `a` is `i_many
BETWEEN x AND y`, which keeps 0.001%, 0.01%, 0.1%, 1% and 10% of the rows, at random; `s` is
`d_any`, `dec18` or `dec38`; strings are no candidates, as no kernel compares them. Two arms, both
`parrow` with `filterFirst` on: `count(d_price) WHERE a AND s > 0`, which holds for half, and
`count(d_price), count(s) WHERE a`. Their answers differ by design, so both return null
(`VARKA-861.md` 3.8).

*Rule*, by `PLAN.md` 6.1 with the first arm as `base`: 863b is built if with Snappy the second saves
0.10 in at least two of the three columns, the same two on both CPUs, at a kept share of 0.01% or
more. Else 863b is not built, section
9 has the table, and the row is 863c alone.

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f class="VarkaFilterOrderBenchmark" \
      -f extra-java-options="--add-modules jdk.incubator.vector"

**863b**: the same class with arms "whole", "by steps, limits off" and "as built", both ways of
writing the two conditions, the shares up to 75%, and `wide` sorted by `key` with a filter on
`coalesce(key, 0)`, which is not pushed down, cannot raise, and keeps rows that lie together. Once
more with `-XX:MaxVectorSize=16` added.

All by `PLAN.md` 6.1, on both CPUs; the run at 128 bits is on the 7763 alone.

- *`FIRST_LIMIT`*: the largest share up to which "by steps" loses against "whole" in no column, no
  run and at no smaller share. There is none: it is not merged.
- *It merges*, and the switch is on, if "as built" saves 0.10 against "whole" in each case where
  863a's rule was met, and loses in no case, in neither way of writing, and, by arms with the switch
  off and on, in no query of row 853.

**863c**: `VarkaFilterRangesBenchmark`, a trial of its own: `max(a * b)` over the filter of test
14, cached, for `INT` and for `BIGINT`, arms Varka without ranges and with, and Spark
against Varka with ranges as a record. *Rule*, by
`PLAN.md` 6.1 for each of the two types: at full width "with" saves 0.20 against "without", and at
128 bits, on the 7763, it does not lose. A type that fails gets no ranges. `BIGINT` can fail: an
EPYC 7763 has no instruction for a 64-bit product in lanes. If both fail, the part is not merged.
How many entries of TPC-DS and TPC-H plans it turns from residual to fused is counted by the plans
of `VarkaFusionReport` and written down; it may be none.

For `AMD EPYC 9V45` the same commands with that `expected-cpu`.

### 6.1 Predictions, registered before the run

1. 863a: under 0.9 for all three columns at 0.001% and 0.01%, and over it at 1%, where a page of
   20,000 rows has 200 of them left. At 0.1% `dec38` alone passes, whose pages hold the most bytes.
2. q6 stays within 1%.
3. The order the filter was written in stops mattering: both ways within 5% of each other.
4. 863c: no entry of TPC-DS or TPC-H changes, since their products are decimals.

## 7. Risks

- **It helps few queries.** True, and 863a prices it before it is built. It is the milestone's third
  cut.
- **More kernels, more warming.** At most four more a filter, only if there are several groups. A
  short query ends before they are ready and runs as in 857.
- **A range that is too narrow gives a wrong product without an error.** `narrow` rests on `noRow`,
  which 857e proves and compares with every row; tests 15 and 16 hold the ends.
- **Two rows change the same loop.** 858 and 859 are merged before 863b starts.

## 8. Sequencing

| part | what | lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 863a | what an order could save | 190 | 857c, 861a | all |
| 863b | groups in a learned order | 860 | 863a with a yes, 858a, 859a | 863c |
| 863c | ranges from the filter to the compiler | 520 | 857e, 861a | 863a, 863b |

Whether 863c is worth its lines was question 10 of `PLAN.md` section 7. The owner said yes on
1 January 2027; its benchmark for each type decides whether it stays.

### 8.1 Part 863a

**Title:** `[VARKA-863] Measure what an ordered filter could save in the scan`
**Branch:** `varka-863a-filter-order-price`, from `master` after 857c and 861a merged
**Size:** about 190 counted lines, all benchmark.

1. The two arms. Require from the plan's metrics that both dropped rows in the scan
   (`numRowsDroppedInScan` over 0), or the class fails.
2. Dispatch; the rule's answer into section 9. On a no, delete the class and merge the results.

### 8.2 Part 863b, only on a yes of 863a

**Title:** `[VARKA-863] Order a scan's filters by the time spent for each row dropped`
**Branch:** `varka-863b-filter-order`, from `master` after 863a, 858a and 859a merged
**Size:** about 860 counted lines: 350 of main, 510 of tests and benchmark.

1. `FilterOrder` and `VarkaFilterGroups` with tests 1, 5 and 10.
2. `RowRuns.keep`, the steps of 3.2 with a planted order, tests 3 and 4; the measuring window and
   the limits, the other tests.
3. Dispatch with the switch on by the configuration; set `FIRST_LIMIT`, flip the default; section 9.

### 8.3 Part 863c

**Title:** `[VARKA-863] Fuse checked products whose filter rules overflow out`
**Branch:** `varka-863c-filter-ranges`, from `master` after 857e and 861a merged
**Size:** about 520 counted lines: 190 of main, 330 of tests and benchmark.

1. The arm in the analysis and the sink with test 19; `VarkaAdmission`; then `VarkaFilterRanges`
   and the five callers together, as test 18 fails with one left out.
2. Tests 14 to 17; the benchmark; the count; the docs' sentence; section 9.

## 9. Outcome

Not started.
