# VARKA-794: Compute each side's cosine once per row in a distance join

## 1. Where this came from

Row 794 of `m8/PLAN.md`, filed on 17 December 2026 by the owner's word, from the ideas for the
haversine kernel's speed. In `SELECT ... haversine(a.lat, a.lon, b.lat, b.lon) FROM a CROSS JOIN
b`, `cos(a.lat)` and `cos(b.lat)` read one side each, yet Spark evaluates them for every pair: two
of the query's five transcendental calls repeat N times M where N plus M would do. The row's
first step is a measurement, and it waits on row 774's haversine runs, since the ports shrink what
a removed `cos` is worth. This plan covers part 794a, the benchmark that takes the measurement.
The optimizer rule is not in it.

Precedent and risk, from the row: Catalyst pulls only Python UDFs out of a join condition
(SPARK-28345) and two searches of Spark's JIRA found no proposal; Calcite's
`JoinPushExpressionsRule` is the precedent; SPARK-40262 (open) records the risk the other way,
an expensive expression moved below a join that drops rows is computed on rows the join then
drops.

## 2. The admission check, done

Not run: the check is the measurement itself, taken after row 774's haversine runs land. What the
benchmark checks before it times anything, so that no run times one query twice: on stock Spark
the two forms of each section answer alike to the last bit of their sum; the plain join's plan
holds a `cos` only above its join node and the projected join's only below it; and the first
section's Varka plans run as kernels (`requireKernel`). The sums also carry the minimum, the
maximum and a count of NaN rows, so that a NaN does not hide a difference.

## 3. The design

### 3.1 The benchmark

`VarkaDistanceJoinBenchmark` (Java, on `VarkaSqlBenchmarkBase`, as its neighbour
`VarkaCountBenchmark`), two tables, each four arms: the stock Janino session and the Varka
session, each on two forms of one query. The formula is `VarkaHaversineBenchmark`'s, as SQL.

* **Section 1, `haversine over one table`** (4,194,304 rows): one Arrow-cached table of `lat1, lon1, lat2,
  lon2` (radians, uniform over the sphere's degrees, hashes of the row id) and `c1 = cos(lat1)`,
  `c2 = cos(lat2)`. Forms: `cosines as written` and `cosines given` (reads `c1`, `c2`). The
  bound on what the rule gains, the join aside. The given form reads two columns more.
* **Section 2, `distance cross join, 2048 x 2048`**: two cached point sets, 4,194,304 pairs, the
  section 1's row count. Forms: `cosines in the pair` (`a CROSS JOIN b` with `cos(a.lat)` and
  `cos(b.lat)` in the projection above) and `cosines projected below` (a projection of
  `cos(lat)` on each side, the plan the rule would write). Spark picks the join node (a
  broadcast nested-loop join under its default threshold, a cartesian product above it); both
  forms get the same one. Whether the Varka session fuses the projection above the join, read from the plan
  above the join node (the sides' small projections may fuse beside it), is noted in the file
  for each form, not required: if it does not, the Varka arm repeats the baseline, and where
  the two forms differ the note says the arms do not compare.

Each arm is timed over the same rows, so the four rates of a table compare. A distance filter in
a nested-loop join's condition is not a section: it runs in stock codegen on both sessions and
is the rule's second place, after the cross join's projection (row 794, "Then, if it pays").

### 3.2 What is deliberately unchanged

The rule (the row's second step), the ports of row 774 and `VarkaHaversineBenchmark`.

### 3.3 Registered op counts

None: no emitter change.

## 4. Files

| file | what |
|---|---|
| `sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaDistanceJoinBenchmark.java` | the benchmark |
| `sql/varka/plans/m8/VARKA-794.md` | this plan |
| `sql/varka/plans/m8/PLAN.md` | row 794 marked started |

No results file yet: the runs wait on row 774's haversine runs, and the lead dispatches them.

## 5. Tests, and what each is for

No test suite. The benchmark's own checks run in every dispatch before timing (section 2 above);
CI's compile of the test tree is what verifies the class builds. A dry run
(`-Dvarka.bench.dryRun=true`) builds the tables, reads the plans and times nothing; it skips the
answers' comparison and the kernel run, each a pass over every row.

## 6. The measurement

`benchmark.yml` on `vecbricks/varka`, `class=VarkaDistanceJoinBenchmark`, on the EPYC 7763
(`expected-cpu`, 256-bit) and the EPYC 9V45 (512-bit, the JVM's default width there), after row
774's haversine runs, so the kernels carry the ports the post's numbers carry. The control is
the `baseline (Janino)` pair of each table: stock Spark's rates on the two forms, which the
rule helps as much as Varka. Rates compare within a table; the rows within 10% of each other are
noise (the repo's rule).

### 6.1 Predictions, registered before the run

1. Section 1 on the Varka arm: `cosines given` beats `cosines as written` by 15 to 35%. Two of
   five transcendental calls go, but a per-lane `cos` is cheaper than `sin` or `atan2`, and the
   given form reads two more columns.
2. Section 2 on stock Spark: `cosines projected below` beats `cosines in the pair` by 15 to 35%
   on both runners: two of five transcendental calls per pair go, each about a fifth of the
   formula's cost by an unmeasured assumption, and the join's row copies dilute it.
3. Section 2 on the Varka arm: smaller than section 1's gain, or none, if the join's rows keep
   the projection above on the row path.

The bar, confirmed by the owner's answer 16(a) of 20 December 2026: the rule is built if, on both runners, the section 2
projected form is at least 10% faster than the pair form by the median and by the best case, on
the stock arm (a rule that helps stock Spark is an Apache Spark candidate) and on the Varka arm
where it fuses the projection above the join. Under 10% on either runner, or a Varka arm that
loses, closes the row by the measurement (its own "Done when"). Section 1 does not decide: it
bounds the gain and says what share of a pair the two cosines are.

## 7. Risks

1. The Varka session may not fuse the projection above a join, so section 2's Varka arms would
   repeat the baseline: the note in the file says it, and the stock arms still decide.
2. `cos` is the cheapest of the formula's calls once row 774's ports land; the measurement is
   taken after them for that reason (the row).
3. The rule's own risk (SPARK-40262): an expression moved below a join that drops rows, or an
   empty side, costs work the plan did not do. Not measured here: the cross join keeps every pair.
4. The benchmark's join-plan check reads the stock plan's text for `cos(`; a Spark that prints
   projection lists differently fails the setup loudly, not the timing.

## 8. Sequencing

794a (this): the plan and the benchmark, one branch, no results. Then the runs on both runners
once row 774's haversine runs are committed (the lead dispatches; results files and section 9
follow in their own change), then the rule or the closing of the row.

## 9. Outcome

Measured on 21 December 2026 on both runners, and the row closes by the measurement (section 6's
bar). Files: `sql/core/benchmarks/VarkaDistanceJoinBenchmark-jdk25-runner-epyc7763-*.txt` (run
50769713256, master `08ba0b7d28f`) and `...-runner-epyc9v45-*.txt` (run 50808613933, master
`093a33b720c`; three earlier 9V45 dispatches landed on another CPU and were rerun). Section 2,
the stock arm, pair against projected, ms, and the projected form's gain in rate:

| runner | best | gain | average | gain |
| :--- | :--- | ---: | :--- | ---: |
| EPYC 7763 (256-bit) | 538 to 484 | +11.2% | 568 to 496 | +14.5% |
| EPYC 9V45 (512-bit) | 362 to 324 | +11.7% | 373 to 347 | +7.5% |

The benchmark prints the average, not the median, and the average stands for it here. The 9V45's
average gain is under 10%, with the projected arm's spread wide there (26 ms against a 38 ms
gap), so the bar fails on one runner. The Varka arm does not decide either way: on both runners
the session fuses neither form's projection above the join ("fuses the projection above the join
... false" in both files), so it runs the row path and repeats the stock arm (541 to 473 and 377
to 331 best), which is section 7's first risk as it happened.

So no rule is built. The rewrite still buys stock Spark about a tenth of a cross join's time by
the best case on both runners; that is noted as a candidate for Apache Spark, not filed as a row.
Section 1, the single table, bounds the gain as planned: giving the cosines saves 3.6% (7763) and
7.4% (9V45) of the stock row's time, and Varka runs the haversine at 1.5 to 1.6 times stock on
the 7763 and 1.4 to 1.6 on the 9V45.
