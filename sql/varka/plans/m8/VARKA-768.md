# VARKA-768: cut the coverage harness's 1,940-second runtime

## 1. Where this came from

Row 767 measured the sql critical path after the suite weights were refreshed
(#2123, `9a1ed0788ca`): `VarkaCoverageHarnessSuite` is 1703.7 s of the
committed weights, and 1942.672 s in the slow run it was measured in, 79.4% of
`sql 1 of 3`. The refreshed weights balance the three sql shares to max/min
1.00, so the remaining floor is this suite's own runtime. Its five master
runs span 793 to 2,122 s (section 4 of
`results/VARKA-768-coverage-harness.txt` has the runs). This task cuts it.

## 2. The admission check, done

The per-test JUnit times of two measured runs were read before changing
anything (`results/VARKA-768-coverage-harness.txt` 3): 48 of 3,244 cases hold
43.8% of the suite, all wide-decimal rows, and the two heaviest are a
reference-evaluator walk (the `d38s10 * d38s10b` domains test, 133.97 s) and
the ANSI form of `d38s38 * d38s38b` (128.63 s). A probe (section 5 of the
results file) then timed the stages on the laptop: `VarkaDomains.check` for
`d38s10 * d38s10b` spent 65.7 s in the guard reference evaluator, while a
Janino-compiled Spark projection of `d38s38 * d38s38b` cost 23-31 ms and its
Varka kernel's second batch 7 ms. The check rejected the hypotheses the row
listed: the case count is not the cost (1,339 cases run under 0.1 s), the
child-process budget does not apply (the suite starts no child), and the
`validityByWidth` configurations are not in the defaults run this task
measures. It admitted two cuts: memoize the guard verdict's pure answers per
row, and reuse Spark's generated projections across the checks that bind the
same tree.

## 3. The design

### 3.1 The mechanisms

`VarkaGuardSpecs.Values` becomes a class with identity-keyed maps for one
row's pure answers: a node's value, a condition's truth, `overflows`, the
`overflowedBelow` and `refusedBelow` walks. `rowVerdict` routes both walks
through the maps. The answers depend only on the immutable node, the row's
values and the refused set, which is complete before the second walk.

`VarkaExpressionHarness` keeps a bounded map of `SparkProjections`
(interpreted and generated `UnsafeProjection`s) per `projectionKey`, the tree
printed by `VarkaHarnessStore.describeForCache` - class names and product
arguments, evaluation modes included, no ids and no origins - plus the SQL
settings. `compilePartial`'s result is cached under the same shape keyed by
columns and emit options, and `VarkaDomains.kernel` reuses it.

### 3.2 What is deliberately unchanged

No coverage row, test, case, expected answer or declaration moves. The option
matrix, `VarkaWidthAuditSuite`, `VarkaDecimalCompiler` and the benchmark
classes are other rows'. The suite stays in one JVM: its dynamic tests reach
the process-wide reach recorder, which parallel execution would corrupt.

## 4. Files

| file | what |
|---|---|
| `VarkaGuardSpecs.java` | the per-row memo of the guard reference answers |
| `VarkaExpressionHarness.java` | the projection and partial caches |
| `VarkaDomains.java` | reuses the harness's compiled partial |
| `VarkaHarnessStore.java` | `describeForCache`, `describe` without origins |
| `results/VARKA-768-coverage-harness.txt` | the measurements |
| `PLAN.md` row 768 | the record |

## 5. Tests, and what each is for

The suite's own 3,250 cases, all still run: `build/sbt 'sql/testOnly
*VarkaCoverageHarnessSuite'` is green before and after, with and without the
harness store. `VarkaGuardSpec` (the verdict spec), `VarkaCoverageSuite`
(17 tests), `VarkaHarnessParitySuite` and `VarkaHarnessStoreSuite` are green.
The key-collision failure (section 7 of the results file) is guarded by the
suite's own `try_add(i, 1)` ANSI rows, which failed while the key was
`toString` and pass under `describeForCache`.

## 6. The measurement

Local suite JUnit time, master then this branch: 208.59 s -> 142.71 s at the
median of three final runs (1.46x; best 107.055 s, 1.95x), 3,250 tests,
0 failed. The `d38s10 * d38s10b` domains test: 93.06 s -> 19.37 s (4.80x). `VarkaDomains.check` alone: 65.7 s -> 17.6 s.
With the CI harness store the suite is 148.161 s, 38.4% over 107.055 s. The
reconciliation factor against CI is 6.6x before and 12.9x after (run
48875101331); the store is measured above and the rest is the four-core
runner. Scaling each factory's local ratio onto that run's factory times gives
973 s, and 1129 s on the median run's size; the store's unshrunk write path is
what the arithmetic does not model.

### 6.1 Predictions, registered before the run

1. Domains falls at the reference evaluator's 4.66x: the newest run's 172.5 s
   to 38-70 s. Correction after the final measurement: the last edit of the
   test made it 4.80x (19.37 s), and the PR Build's domains factory is
   67.9 s, inside the registered range.
2. The generated-code factories fall by the share of their repeated
   projections; the laptop cannot measure it (a duplicate Janino class is 20-30
   ms there), so the PR Build's shard decides. The done-when is the suite's
   median CI time under 1,200 s, or a stated reason it cannot be.
3. No count or answer changes: 3,250 tests and 1,001 coverage rows before and
   after.

## 7. Risks

1. A cache key that collides on two trees with different behaviour would hold
   one expression to another's answer; the `try_add` collision did exactly
   that and the suite caught all 16 cases, so the key is printed with
   evaluation modes and without origins.
2. A generated projection reused across schemas with the same bound ordinals
   and types is Spark's own use of a projection over several batches; the
   suite's green run over both consumers and all fixtures is the check.
3. The memo could mask a per-row difference; the guard spec and the suite's
   187 domains cases are the check.

## 8. Sequencing

One commit: the memo, the caches, the row, the results file. The row opens as
**Started**; it becomes **Done** when the PR Build's sql shard reports the
suite's time.

## 9. Outcome

The local measurement is section 6: 208.59 s -> 142.71 s at the median of
three final runs (1.46x; best 107.055 s, 1.95x) at 3,250/3,250 tests,
0 failed. The PR Build's sql shard (fork run 48924002806,
`sql 1 of 3`) measured the suite at 1644.130 s, 0 failed, on a draw with the
slow master run's generated-code costs: domains 67.9 s against 172.5/231.6,
the d38s10 domains test 26.509 s against 133.97/178.19, and 15.4% below the
slow run's 1942.672 s. Predictions 1 and 3 hold; prediction 2's target does
not. No case, count or coverage row changed.

What is left is the rest of the suite's time: ansiForm is 699.6 s of the
1644.130 s and its per-test cost is unchanged, and the other generated-code
factories behave alike, so the remaining lever is to run the suite's
independent dynamic tests in parallel. That first needs the process-wide
reach recorder (VarkaTestReach, VarkaTestUse) made thread-safe, or the option
matrix's per-test reach record would be corrupted; it is a task of its own,
not a change to the coverage.

**Correction, 12 December 2026, from the third review (on the merge of master
`ab5fa436e11`).** Sections 3 and 7 say the projection key carries no origins.
That held one tree's projection for another whose answer differs: a
projection's ANSI error quotes the query context of the tree it was generated
from, `sameError` compares messages whole, and the row path generates its own
projection, so a tree that differs only in origin would have been held to the
first tree's context and reported as a false finding, and the store would have
written that message under the second tree's `answerKey`. `projectionKey` now
prints the tree with `VarkaHarnessStore.describe(bound, false)`, origins kept
and ids left out. `compilePartial`'s key, `describeForCache`, is unchanged:
its two readers, the residual count and `VarkaDomains`' per-batch verdicts,
read the kernel's structure and its batch statuses, never an error's message. A projection costs 23-31 ms to generate against
1,454-1,764 ms for `compilePartial` (section 6), so the measured saving is
almost all the partial cache and the domains memo, which this leaves alone;
the suite's time on the next Build is the check.
