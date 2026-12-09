# VARKA-711: datediff raises Spark's DATETIME_OVERFLOW where its day count leaves INT

*Planned on 29 November 2026, by the owner's word of that day, for a builder that has only this
file and the repository's `AGENTS.md` files. Its code facts were checked on master `9c2f369b553`.
No JVM was started for this plan; section 7 lists what only a JVM settles, with the command that
settles it. Built on `varka-711-datediff` and merged in the upstream sync #1971
(`4eaa681e368`) on 6 December 2026; section 8's step 0 wait had been satisfied.*

## 1. Where this came from

apache/spark PR #60134, SPARK-60910, "Fail on overflow in datediff instead of wrapping around",
merged upstream on 29 November 2026 as `64f053a035c`. It makes `DateDiff` (`datediff` and
`date_diff` of two dates) raise `DATETIME_OVERFLOW` when the day count does not fit an `INT`,
through `DateTimeUtils.daysBetween` and `Math.subtractExact`, with ANSI mode on or off; before it
the count wrapped. It also makes `SubtractDates` (`d1 - d2`) raise the same `DATETIME_OVERFLOW`
instead of a bare `java.lang.ArithmeticException`, through `DateTimeUtils.subtractDatesToMicros`.
Both errors carry the expression's query context. Once the fork syncs the change, Varka's kernel
answers a wrapped `datediff` on a row where Spark raises. This row closes that before the sync's
answers ship, and the plan file is new: `DateDiff` first fused in commits before rows were
numbered (`b4002ee6bfe`, "Compile nested date chains to one fused vector loop"), so no row's plan
holds it.

## 2. The admission check, done

Checked on `origin/master` `9c2f369b553`, with no JVM:

1. `git merge-base --is-ancestor 64f053a035c origin/master` exited 1 at the check: the fork did
   not hold the change then. The last sync was #1773 (`varka-sync-apache-1126`, merged on 27 November 2026);
   `upstream/master` is 14 commits ahead of `origin/master`.
2. `VarkaChronoCompiler.java:151-158` compiles `DateDiff` to `VarkaVectorIR.DateDiff`, a wrapping
   int subtraction, with no guard and no range question.
3. `VarkaChronoCompiler.java:160-168` and `subtractDates` at `:454-474` are the guarded
   neighbour: both dates widened, the long difference held by a `GuardedRange` to the multiply's
   exact range, so a batch outside it is declined (`GuardedRange`'s `FAIL` mode, the batch's
   `VALUE_RANGE` status) and the row engine raises Spark's own error on the row.
4. The machinery this row reuses: `VarkaNodeCompiler.boundedByIntMax`
   (`VarkaNodeCompiler.java:1371`) asks `VarkaRangeAnalysis` for a node's `INT` magnitude and,
   when it is at most `Int.MaxValue`, notes the column bound on each date column the answer rests
   on (`DeclineSink.dayColumnBound`, `DeclineSink.java:232`); the entry's compile turns those
   notes into in-kernel guards (`DeclineSink.guardDayColumns`, `:247`, VARKA-379). The range of
   a `DateDiff` is `VarkaRangeAnalysis.java:366-367` and `dateDiff` at `:606-616`: bounded when
   both operands' days are, so two date columns give 3652058 days under the column bound
   (0001-01-01 to 9999-12-31). A checked int subtraction is `IntArith(SUB, FAIL, ...)`, whose sign
   test declines the batch that overflows (`docs/sql-varka.md`, the int32 bullet).
5. `VarkaConjunctOrder.java:695` lists `DateDiff` as error-free:
   `case IsNaN _, DateAdd _, DateSub _, DateDiff _ -> true;`. The rule reads Catalyst
   expressions and their declared types only; it has no range analysis and no kernel guard
   (`arithmeticCannotOverflow` and `decimalTruncationFits` decide by type), and a residual
   conjunct runs on the row engine, where no column bound holds. So `DateDiff` comes off the
   list, rather than becoming error-free under a range proof the rule cannot make. `DateAdd` and
   `DateSub` stay: Spark's still wrap (`datetimeExpressions.scala`, `DateAdd.nullSafeEval`);
   SPARK-59859, named in SPARK-60910's description, is not upstream.
6. `SubtractDates` needs no code change: its guard already declines every batch in which Spark
   raises. `git grep -n -E 'ArithmeticException|integer overflow|long overflow'` over the Varka
   test trees finds no test that expects the bare exception from `d1 - d2`;
   `VarkaDateMinusDateSuite`'s overflow test (`:114-123`) compares the two engines' outcomes
   rather than naming a class, so it holds on either side of the sync.
7. The places that encode the wrap, and what each needs:
   - `VarkaReference.java:154`, `VarkaSmtNodes.java:84` and `:275`, and
     `sql/varka/proofs/range_analysis.smt2` describe the IR node `DateDiff`, whose meaning (an
     int subtraction that wraps) does not change: this row only emits it where it cannot wrap.
     They stay.
   - `VarkaRefinementFile.java:801-803` renders a check whose text says Spark's `DateDiff`
     "wraps as the kernel does" outside the column bound, and `proofs/spec/EXTENSIONS.md:47-49`
     says the same. After the sync both are false: reworded, the proof file regenerated.
   - `coverage.json:90-100` (`datediff(d2, d)`, empty domain) and the two composed rows at
     `:4458` and `:4470` are generated from `VarkaCoverageSuite.scala:412` and `:1089-1090`;
     each gains a domain, since its kernel can now decline (the suite's test "every row whose
     kernel can decline a batch names its domain").
   - `census_curated.txt:139-140` (`datediff`, `date_diff`: `done`) stay: both still fuse.
   - `docs/sql-varka.md:100` (the day-arithmetic bullet) is hand prose: it gains one sentence.
   - The differential and fuzz suites: `VarkaDateMinusDateSuite.scala:125-129` asserts that a
     bare `datediff` over `varka_dmd_pairs` declines no batch, and those pairs reach day -1000000,
     before 0001-01-01; `VarkaFarDaySuite.scala:178-195` holds every coverage row over `d` to
     its domain over days past the bound; `VarkaDifferentialHarnessSuite.java:745-751` expects
     `datediff(date_add(d, 2147483647), d) + 1` to run with ANSI off, where after the sync Spark
     raises. `VarkaSparkFuzzSuite` uses `datediff` as a value in its shrinker tests and compares
     outcomes, so it holds.

What the check would have rejected: a guard on the widened difference, as `subtractDates` has.
That puts a long node in an int kernel (a second lane width, `plans/README.md` rule 9, and a
two-lane cost on 128-bit hosts) and still leaves `VarkaRangeAnalysis` unable to bound a consumer
such as `datediff(d, d2) * 100` under ANSI, which fuses today because the column bound bounds the
difference (`VarkaFarDaySuite`, "a datediff's bound removes no overflow check").

## 3. The design

### 3.1 One range question, then a plain or a checked subtraction

The `DateDiff` arm of `VarkaChronoCompiler` builds the node as today and asks
`VarkaNodeCompiler.boundedByIntMax` of it:

- **Bounded** (two date columns, a column and a literal, a literal-shifted column): the plain
  `VarkaVectorIR.DateDiff`, which cannot wrap inside the bound, and the columns it rests on are
  noted, so the kernel guards them and declines a batch holding a day outside 0001-01-01 to
  9999-12-31. That is the guard every calendar field already carries (VARKA-379).
- **Not bounded** (an operand shifted by a column offset, `date_add(d, i)`, or by a literal large
  enough to leave the int range): `IntArith(SUB, FAIL, end, start)`, whose sign test declines the
  batch that overflows.

Either way a declined batch goes to the row engine, which raises `DATETIME_OVERFLOW` after the
sync and wraps before it, so the change is correct on both sides of the sync. Nothing reads ANSI:
Spark's error is raised in every mode. No IR node, emitter method or emit option is added.

### 3.2 What is deliberately unchanged

- `SubtractDates` and its guard (section 2, item 6).
- The IR node `DateDiff`, its reference, its SMT node and its range-analysis proofs (item 7).
- `DateAdd` and `DateSub` in the conjunct order's list (item 5).
- The census lines: both names stay `done`.
- `timestampdiff` and `months_between`, which SPARK-60910 leaves alone.

### 3.3 Registered op counts

A bare `datediff` over two date columns gains the column bound's guard on each column: a min and
a max per loaded vector, compared once after the loop (VARKA-379 11). The fallback form's sign
test is the existing `IntArith` `FAIL` lowering. No count is pinned by a test; the cost is read
by the pair run of section 6.

## 4. Files

| file | what |
| --- | --- |
| `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaChronoCompiler.java` | the `DateDiff` arm (3.1) |
| `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaConjunctOrder.java` | `DateDiff` off the error-free list, its import removed |
| `sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaConjunctOrderSuite.java` | a test that `datediff` can raise |
| `sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen/VarkaExpressionCompilerSuite.scala` | the pinned IR of `datediff` over columns reads through the guard |
| `sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaCoverageSuite.scala` | the three rows' domains and the bare row's note |
| `sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaRefinementFile.java` | one check's text |
| `sql/core/src/test/scala/org/apache/spark/sql/execution/VarkaDateMinusDateSuite.scala` | the `datediff` test's expectation, and the `DATETIME_OVERFLOW` test |
| `sql/core/src/test/scala/org/apache/spark/sql/execution/VarkaFarDaySuite.scala` | a row whose guard sits under an arm |
| `sql/core/src/test/java/org/apache/spark/sql/execution/VarkaDifferentialHarnessSuite.java` | the ANSI-off half of one case |
| `sql/varka/matrix/skips.tsv` | one line, two conditional (8, step 9) |
| `sql/varka/proofs/spec/EXTENSIONS.md` | section 1's last sentence |
| `docs/sql-varka.md` | one sentence in the day-arithmetic bullet, and the generated blocks |
| `sql/varka/coverage.json`, `sql/varka/proofs/refinement.smt2`, the census and the other generated files | regenerated, never edited |
| `sql/varka/plans/m8/PLAN.md`, this file | the row's state and section 9 |

## 5. Tests, and what each is for

- `VarkaDateMinusDateSuite`, new test (8, step 7): `datediff(d1, d2)`, `datediff(date_add(d1,
  i), d2)` and `d1 - d2` over `varka_dmd_int_wrap` and `varka_dmd_int_wrap_negative`, ANSI on and
  off, each fused, each raising `SparkArithmeticException` with condition `DATETIME_OVERFLOW` on
  both engines. The first shape is the column-bound path, the second the checked subtraction, the
  third `SubtractDates`. It fails before the sync (Spark answers the wrapped count) and fails if
  either path wraps.
- `VarkaDateMinusDateSuite`, the `datediff` test (step 6): fused, Spark's answers, and at least
  one batch declined, since the pairs reach before 0001-01-01. It fails if the column bound is
  not guarded.
- `VarkaConjunctOrderSuite`, new test (step 3): `canRaise(datediff(d, d) > 0)` is true.
- `VarkaExpressionCompilerSuite` (step 4): the IR of `datediff` over columns is `DateDiff` over
  `GuardedRange`s of the column bound; over `date_add(d, 2147483647)` the inner node is a `FAIL`
  `IntArith`.
- `VarkaCoverageSuite`, `VarkaCoverageHarnessSuite`, `VarkaFarDaySuite`: the three rows' domains
  are what the kernels decline outside, at the bound's edges and past them.
- `VarkaDifferentialHarnessSuite` (step 8), `VarkaGoldenCorpusSuite` and `VarkaProofFilesSuite`:
  unchanged expectations elsewhere, and the regenerated proof file.

Both vector widths: none of the tests depends on the width; the option matrix runs them at the
platforms it has.

## 6. The measurement

The kernel of a bare `datediff` gains two guards, and a correctness fix whose pair shows a real
slowdown is held until the cost is designed out. So the pull request carries a pair run of
`VarkaThroughputBenchmark`'s `datediff` sections against its merge base on an EPYC 7763 runner,
dispatched by the lead (`dev/varka_bench_pair.sh`, `sql/varka/AGENTS.md`, "Pull requests").
The control rows are the class's sections that hold no `datediff`.

### 6.1 Predictions, registered before the run

1. The `datediff` sections of `VarkaThroughputBenchmark` read 3 to 7% slower by best time than
   the merge base, the cost VARKA-379 measured for the same in-kernel column guard on four
   bounded rows (the calibration table's row "VARKA-379 (10.3 #2)", ratio about 1.4), and the
   control rows move by under 2%.
2. The new test of `VarkaDateMinusDateSuite` adds under 5 s to the suite: twelve queries over
   cached two-row views, at VARKA-317's observed ratio for short queries on one view.
3. `dev/varka_census.py --summary` reads the same fused count before and after.

## 7. Risks

1. **The guard is scoped to one entry.** `DeclineSink.guardDayColumns` runs once per entry, so
   an output beside the `datediff` that shares its operand (`date_add(d, 1)` beside
   `datediff(date_add(d, 1), d2)`) may stop sharing it: the guarded and the bare tree are
   different nodes. Step 4 moves the one compiler test that pins that sharing off `datediff`;
   the harness case "a shared chain" (`VarkaDifferentialHarnessSuite`, `RUNS`) still holds it to
   the answers.
2. **The fallback's operands are days on the int lane.** `IntArith` takes any int-lane node, and
   the harness's `datediff(d, date_add(d, off))` (`RUNS`) compiles to it after this row. If the
   emitter refused it, that case and the new test's second shape would fail.
3. **Arm qualification.** In `coalesce(i, datediff(d, d2))` the columns are read only under the
   arm where `i` is null, so under `guardUnderArm=true` (the default) a far day on a row with a
   value of `i` declines nothing, and under `guardUnderArm=false` it declines. Step 5 states the
   domain as `i IS NOT NULL OR ...` and step 8 makes `VarkaFarDaySuite` assert each
   configuration's answer.
4. **The sync meets this first.** The sync adds `datediff` overflow statements to `date.sql`,
   which `VarkaGoldenCorpusSuite` rewrites over columns, and makes the harness case of step 8
   raise with ANSI off. The sync's author either accepts those for this row, as #1773 did for
   SPARK-60929, or lands steps 1 and 2 before the sync, which section 3.1 allows. Step B0 finds
   what the sync left.
5. **Under `checkIntOverflow=false`** the fallback's check is off, so the new test's second shape
   answers the wrapped count: step 9's first line skips it.

What only a JVM settles: risks 1 to 3, each by the test named, in 8's commands 4 and 5.

## 8. Sequencing

One part, one pull request.

### 8.1 Part 711a, the build sheet

- **Title:** `[VARKA-711] Raise Spark's DATETIME_OVERFLOW from datediff past INT`
- **Branch:** `varka-711-datediff-overflow`, from `origin/master` after step 0.
  **Builder:** Sonnet-class.
- **Size:** about 125 counted lines (`dev/varka_msg_check.py size`): step 1 about 14, step 2
  about 2, step 3 about 8, step 4 about 14, step 5 about 12, step 6 about 12, step 7 about 22,
  step 8 about 12, step 9 one to three, step 10 about 9, the plan's row and section 9 about 20.

Every sbt line below runs from the worktree's root as

    export SPARK_LOCAL_IP=127.0.0.1 JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
    dev/varka_bg.sh start <name> -- flock "$VARKA_HEAVY_LOCK" build/sbt '<task>'
    dev/varka_bg.sh wait <name> 100      # again, in a new call, until "<name>: exited N"

with `VARKA_HEAVY_LOCK` the slot the lead gave you (`/home/max/varka-ops/locks/heavy.lock` if
none), and is done when the log (`target/bg/<name>.log`) prints `[success]`. Call
`dev/varka_regen_generated.sh` bare, never under `flock`: it takes the lock itself.

**Step 0, the wait.** The build started once the sync that brings SPARK-60910 was on master:

    git fetch -q origin master
    git merge-base --is-ancestor 64f053a035c origin/master; echo $?

prints `0`. Any other output: stop, the sync (a `varka-sync-apache-<mmdd>` pull request, the
lead's) has not merged. Then make the worktree:
`git worktree add --no-track -b varka-711-datediff-overflow ../varka-711-datediff-overflow
origin/master`, and `dev/varka_precommit.sh --install-hook` in it.

**B0, the premises, before any edit.** Each prints what it says, or stop and report:

1. `grep -c 'Optional.of(new VarkaVectorIR.DateDiff(end.get(), start.get()))'
   sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaChronoCompiler.java`
   prints `1`.
2. `grep -c 'case IsNaN _, DateAdd _, DateSub _, DateDiff _ -> true;'
   sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaConjunctOrder.java`
   prints `1`.
3. `grep -c 'static boolean boundedByIntMax'
   sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/VarkaNodeCompiler.java`
   prints `1`.
4. `grep -n -E 'Row\("(datediff\(d2, d\)|CASE WHEN d < d2 THEN i ELSE datediff\(d, d2\) END|coalesce\(i, datediff\(d, d2\)\))"\)'
   sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaCoverageSuite.scala`
   prints three lines.
5. `git grep -n -E 'VARKA-711|row 711' -- sql/core/src/test sql/catalyst/src/test sql/varka/matrix`
   lists what the sync left for this row. It may print nothing; then step 11 has nothing to
   delete. Each line it prints must be an entry of `VarkaGoldenCorpusSuite.acceptedDisagreements`
   or a line of `skips.tsv`; step 11 removes it. A line of any other kind: stop and report.

**Steps.**

1. `VarkaChronoCompiler.java`, the `DateDiff` arm: keep its lines up to and including
   `var start = VarkaNodeCompiler.compileNode(n.startDate(), inputs, literals, sink);`, and
   replace the two lines after it (`return start.isEmpty()` and
   `? start : Optional.of(new VarkaVectorIR.DateDiff(end.get(), start.get()));`) with these,
   indented as the arm's other lines are:

            if (start.isEmpty()) {
              return start;
            }
            var diff = new VarkaVectorIR.DateDiff(end.get(), start.get());
            VarkaVectorIR checked = VarkaNodeCompiler.boundedByIntMax(diff, literals, sink)
                ? diff
                : new VarkaVectorIR.IntArith(IntOp.SUB, Overflow.FAIL, end.get(), start.get());
            return Optional.of(checked);

   and put this comment directly above `case DateDiff n`:

            // datediff is an int day count, and Spark raises DATETIME_OVERFLOW where the count
            // leaves INT, in every mode. Where the operands' ranges keep it inside - two date
            // columns, under the column bound the kernel then guards - the plain subtraction is
            // exact; anywhere else it is checked, and a batch that overflows is declined, so the
            // row engine raises Spark's own error on the row.

   `IntOp` and `Overflow` are imported already (lines 75 and 78).
2. `VarkaConjunctOrder.java`: the line `case IsNaN _, DateAdd _, DateSub _, DateDiff _ -> true;`
   becomes `case IsNaN _, DateAdd _, DateSub _ -> true;`, and the now unused
   `import org.apache.spark.sql.catalyst.expressions.DateDiff;` goes.
3. `VarkaConjunctOrderSuite.java`: directly after the test `canRaiseByType`, add

            @Test
            @DisplayName("datediff can raise in every mode, since its day count can leave "
                + "INT")
            void dateDiffCanRaise() {
              assertTrue(VarkaConjunctOrder.canRaise(new GreaterThan(new DateDiff(d, d),
                  lit(0, IntegerType$.MODULE$))));
            }

   and `import org.apache.spark.sql.catalyst.expressions.DateDiff;` directly after the line
   `import org.apache.spark.sql.catalyst.expressions.DateAdd;`.
4. `VarkaExpressionCompilerSuite.scala`:
   - the test "literal slots are assigned per distinct value, so equal subtrees compile equal":
     `val b = DateSub(DateAdd(d, Literal(1)), Literal(2))`; its expected outputs
     `Seq(sharedNode, new SubDays(sharedNode, new LiteralSlot(1)))`, the second assertion reads
     `compiled.outputs.get(1).asInstanceOf[SubDays].days()` in place of the `IRDateDiff`'s
     `end()`, the output types are `Seq(DateType, DateType)` and the literals `Seq(1, 2)`.
     `SubDays` and `DateSub` are imported already.
   - "input ordinals map densely in first-occurrence order": the expected output is
     `new IRDateDiff(inBound(0), new AddDays(inBound(1), new LiteralSlot(0)))`.
   - The test that compiles `DateDiff(d, d2)` beside `d2 - d` (the line after the comment
     "datediff is a different expression with an int result"): expected
     `new IRDateDiff(inBound(0), inBound(1))`, and the whole comment line becomes
     `// datediff is a different expression with an int result, which rests on the column bound.`
     ("and compiles as it always did" goes).
   - In the test that holds `wrapped = DateDiff(DateAdd(d, Literal(2147483647)), d2)`, after its
     first assertion, add

            val inner = VarkaExpressionCompiler.compile(
              Seq(out(Add(wrapped, Literal(1), EvalMode.ANSI))), childOutput).get.outputs.asScala
              .head.asInstanceOf[IntArith].left().asInstanceOf[IntArith]
            assert(inner.op() === IntOp.SUB && inner.mode() === Overflow.FAIL,
              "a datediff no bound covers is a checked subtraction")

   Any other test of this suite that fails only because a pinned IR now reads a date column
   under a `datediff` through `inBound(k)` where it read `new ColumnRef(k)`: change those
   expected columns to `inBound(k)` and nothing else. This rule is for this suite alone; a
   failure of any other kind, or in another suite, is a stop.
5. `VarkaCoverageSuite.scala`: directly after `dayBound`, add

            /** The column bound on both date columns: a datediff's answer rests on it. */
            private val pairBound = s"$dayBound AND unix_date(d2) BETWEEN " +
              s"${VarkaChrono.CONTRACT_MIN_DAYS} AND ${VarkaChrono.CONTRACT_MAX_DAYS}"

   and replace each of the three rows in place (the bare row in family "Day arithmetic", the two
   others in "Choice and nulls on every type"), each broken where shown:

            Row("datediff(d2, d)", "an int day count; Spark raises DATETIME_OVERFLOW where it " +
              "leaves INT, in every mode (SPARK-60910), so the answer rests on the column " +
              "bound and a batch past it declines", domain = Some(pairBound)),

            Row("CASE WHEN d < d2 THEN i ELSE datediff(d, d2) END", domain = Some(pairBound)),
            Row("coalesce(i, datediff(d, d2))", "the columns are read under the arm where i " +
              "is null, which the guard is qualified by",
              domain = Some(s"i IS NOT NULL OR ($pairBound)")),

   (`Row`'s `note` defaults to `""`, so the `CASE` row needs none.)
6. `VarkaDateMinusDateSuite.scala`: replace the test "datediff is not date - date: an int day
   count, still fused and unchanged" with

            test("datediff is not date - date: an int day count, fused over the column bound") {
              val query = "SELECT datediff(d1, d2) AS v FROM varka_dmd_pairs"
              val actual = varkaSpark.sql(query)
              val plan = actual.queryExecution.executedPlan
              assertFused(plan)
              checkAnswer(actual, expectedSql(query, actual))
              assert(actual.schema.head.dataType === IntegerType)
              // The pairs reach back to day -1000000, before 0001-01-01: the column bound the
              // day count rests on, so a batch holding them declines and the row engine answers.
              val node = collectFirst(plan) { case v if isVarkaNode(v) => v }.get
              assert(node.metrics("numFallbackBatchesDeclined").value > 0L)
            }

7. `VarkaDateMinusDateSuite.scala`, after that test, add

            test("datediff and d1 - d2 raise Spark's DATETIME_OVERFLOW where the day count " +
                "leaves INT, with ANSI on and off") {
              val tables = Seq("varka_dmd_int_wrap", "varka_dmd_int_wrap_negative")
              val exprs = Seq("datediff(d1, d2)", "datediff(date_add(d1, i), d2)", "d1 - d2")
              for (ansi <- Seq(true, false)) {
                withAnsi(enabled = ansi) {
                  for (table <- tables; expr <- exprs) {
                    val query = s"SELECT $expr AS v FROM $table"
                    // Fused first, so the error is the decline handing the batch to the row
                    // engine and not a query that never reached the kernel.
                    assertFused(varkaSpark.sql(query).queryExecution.executedPlan)
                    val raised = checkSparkRaisesTheSame[SparkArithmeticException](query)
                    assert(raised.condition === "DATETIME_OVERFLOW", s"$query, ANSI $ansi")
                  }
                }
              }
            }

   with `import org.apache.spark.SparkArithmeticException`. Extend the class comment by one
   sentence: "`datediff` raises `DATETIME_OVERFLOW` where its day count leaves INT, in every
   mode; its kernel rests on the column bound, or checks the subtraction where no bound covers
   an operand."
8. `VarkaFarDaySuite.scala`: `CoverageRow` gains a last field `armed: Boolean`, set to
   `domain.startsWith("i IS NOT NULL OR ")` where the rows are read, and documented as "whether
   the row's guard sits under an arm the fixture's far rows, whose `i` is never null, do not
   take". In the test "every coverage row over a date column answers Spark's over days past the
   bound", the `if (r.bounded)` becomes

            if (r.armed && VarkaMatrix.base.guardUnderArm()) {
              assert(declined.forall(_ == 0L), "a guard under an arm no far row takes declined")
            } else if (r.bounded) {

   with the two existing branches after it unchanged. `armed` reads only the prefix: the
   coalesce row's domain also contains `pairBound`, so its `bounded` is true too, and the
   `armed` branch comes first. `VarkaDifferentialHarnessSuite.java`, the case "the shapes whose
   bound was a fiction raise the row engine's error, not an answer": its ANSI-off part becomes

            ansi(false, DATES, shape("quarter(d) * 536870912 AS a", RUNS),
                shape("datediff(date_add(d, 2147483647), d) + 1 AS b", FUSED)))));

   (`FUSED` asks only that a Varka node is in the plan; the harness then compares outcomes, so
   both engines must raise the same error, as the ANSI-on part's `FUSED` shape already does),
   and the comment's last
   sentence "With ANSI off both wrap alike." becomes "With ANSI off the multiply wraps alike, and
   the datediff raises in every mode (SPARK-60910)."
9. `sql/varka/matrix/skips.tsv`: append at the end of the file one line, tab separated, whose
   third field is step 7's test title with its two string pieces joined:

        checkIntOverflow=false	VarkaDateMinusDateSuite	datediff and d1 - d2 raise Spark's DATETIME_OVERFLOW where the day count leaves INT, with ANSI on and off	fails	the overflow check is off by design, so the checked subtraction of a datediff no bound covers computes the wrapped count instead of declining (VARKA-711)

   One more only if command 6 shows it: if `VarkaCoverageHarnessSuite`'s test named, whole,
   `Choice and nulls on every type: coalesce(i, datediff(d, d2)) is answered inside its domain
   and where it is unknown, and declined outside with the verdict's status, in a projection and
   a filter` (the name `VarkaCoverageHarnessSuite.domains()` builds) fails under
   `guardUnderArm=false`, append the line `guardUnderArm=false`, `VarkaCoverageHarnessSuite`,
   that name, `fails`, and the reason "the row's guard sits under the arm where i is null; off,
   it condemns from the untaken arm too, as the reference form does (VARKA-711)", tab separated,
   and run command 6 again. Any other failure there: stop and report.
10. Text: `VarkaRefinementFile.java`, the `check` after the `datediff(a, b), Spark mode`
    refinement: its first two lines become

            check(out, "datediff(a, b), outside the column contract: EXTENSIONS.md 1's n_a - n_b "
                + "leaves int32, where Spark's DateDiff raises DATETIME_OVERFLOW (SPARK-60910) and "
                + "the kernel's guard on the column bound declines", "sat", ab,

    and the two assertion lines after them stay.
    `sql/varka/proofs/spec/EXTENSIONS.md` section 1, the paragraph's last sentence: "Inside the
    column contract (years 0001 to 9999) the difference of two day counts fits an int; outside it
    two int32 day counts can differ by up to 2^32 - 1, where Spark's `DateDiff` raises
    `DATETIME_OVERFLOW` (SPARK-60910) and the kernel's guard on the column bound declines the
    batch, so the row engine raises (VARKA-711)." `docs/sql-varka.md`, the bullet "`DATE_ADD` /
    `DATE_SUB` / `DATEDIFF`, nested to any depth ...": after its last line, "emitter's chain cap,
    including chains mixing them.", add inside the bullet, two-space indented as its lines are:

          `DATEDIFF` raises `DATETIME_OVERFLOW` in Spark where its day count leaves INT,
          in every mode: over columns the kernel rests on the column bound and declines a
          batch with a day outside it, and where no bound covers an operand it checks the
          subtraction and declines the batch that overflows, so the row engine raises.

    The sentence "`DATEDIFF` is bounded only where both of its operands are" further down stays:
    it is still true.
11. What B0's line 5 listed: delete each entry. The plan: row 711 of `sql/varka/plans/m8/PLAN.md`
    opens with `**Done**` (29 November 2026 or the day it lands) and says what was built, and
    this file's section 9 says the same, with 6.1's predictions 2 and 3 scored and prediction 1
    left to the pair run.

Hand-kept lists (rule 4 and 8): the tables of `ADDING_AN_EXPRESSION.md` and `ADDING_AN_OPTION.md`
stay (no expression, option or IR record is added); `VarkaFamily`'s calendar description stays
(`datediff` still fuses); the docs' math paragraph is not touched; `skips.tsv` is step 9;
`census_curated.txt` stays. No suite gains a second lane width (rule 9): both forms are on the
int lane.

**The commands, in order.**

1. `catalyst/Test/compile`, then `sql/Test/compile`.
2. `dev/varka_regen_generated.sh --all` (bare). Then `git diff --stat -- sql/varka/coverage.json
   docs/sql-varka.md` shows both changed; in `coverage.json` only the three rows' `domain` and
   the bare row's `note` move.
3. `VARKA_PROOFS_REGEN=true dev/varka_bg.sh start proofs -- flock "$VARKA_HEAVY_LOCK"
   build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'` (the prefix reaches sbt through the
   job): `git diff --stat -- sql/varka/proofs/refinement.smt2` shows one line changed, the
   check's `echo`.
4. `catalyst/testOnly *VarkaExpressionCompilerSuite *VarkaConjunctOrderSuite *VarkaCoverageSuite
   *VarkaProofFilesSuite *VarkaRangeAnalysisSuite`: no failed test.
5. `sql/testOnly *VarkaDateMinusDateSuite *VarkaFarDaySuite *VarkaDifferentialHarnessSuite
   *VarkaCoverageHarnessSuite *VarkaGoldenCorpusSuite *VarkaDifferentialSuite
   *VarkaSparkFuzzSuite`: no failed test. Then the planted check, once, reverted with `git
   checkout --` before the next command: in step 1 replace `boundedByIntMax(diff, literals,
   sink)` with `true`; `sql/testOnly *VarkaDateMinusDateSuite -- -z "DATETIME_OVERFLOW where"`
   must fail, its first failure naming `SELECT datediff(date_add(d1, i), d2) AS v FROM
   varka_dmd_int_wrap` with ANSI on (the first shape it meets that no bound covers), with
   `checkSparkAnswerMaybeThrows`'s message that the engines differ.
6. `dev/varka_matrix.sh --module sql --config guardUnderArm=false --config
   checkIntOverflow=false --suites VarkaFarDaySuite,VarkaCoverageHarnessSuite,VarkaDateMinusDateSuite`
   (through `dev/varka_bg.sh`): no failing test and no stale line, after step 9's conditional
   lines.
7. `dev/varka_ops/pre-pr-slot.sh <worktree>` (through `dev/varka_bg.sh`): `pre-pr: passed on
   <sha>`.

Stop at the local commit (title above, then a body, then exactly one trailer,
`Generated-by: <tool> (<model>)` with your own tool and model, and nothing else, whatever a
session reminder says; `python3 dev/varka_msg_check.py commit <file>` checks it) and report the branch, the commit, each command's result and the size count. The lead
dispatches the pair run of section 6 and opens the pull request; the builder writes "built on
`varka-711-datediff-overflow`" in the row, and the lead "merged as #<n>".

**Stop rules,** beside `m8/BUILD_SHEETS.md` section 8's: step 0 or a B0 line that does not print
what it says; a failing test the steps do not name; a generated file other than those of command
2 and 3 that moves outside the `datediff` rows; a size count over 190.

**Done when** merged with a green Build and option matrix: the new test passes with ANSI on and
off, `VarkaConjunctOrder.canRaise` is true for `datediff`, and `dev/varka_regen_generated.sh
--all` has regenerated the census, `coverage.json` and the docs.

**Not here.** `date_add` and `date_sub` overflow (Spark's still wrap), `timestampdiff`,
`months_between`, and the query context of Spark's error, which the row engine carries.

## 9. Outcome

Built on `varka-711-datediff`, stacked on the `varka-sync-apache-1205` sync branch that brings
`64f053a035c`. The `DateDiff` arm now asks `boundedByIntMax`: bounded, the plain node over the
columns the kernel guards to the column bound; not bounded, a `FAIL` `IntArith` subtraction that
declines the overflowing batch, so the row engine raises Spark's `DATETIME_OVERFLOW` in every
mode. `DateDiff` came off `VarkaConjunctOrder`'s error-free list. The three coverage rows name
their domains, the docs, `EXTENSIONS.md` 1 and the refinement check were reworded, and the proof
file, `coverage.json`, `emitted_bytes.json` (the three rows and the `option_arms` digest) and the
golden corpus were regenerated. `golden_corpus.json`'s `date.sql` block moved from 102 to 109
statements (selects 101 to 108, rewritten 50 to 57, projection_fused 17, projection_plain 51 to
53, errors 20 to 25): the sync's seven datediff/date_diff overflow statements.

Scores of section 6.1: prediction 2 (the new `VarkaDateMinusDateSuite` test under 5 s) holds at
about 1.1 s; prediction 3 (the census's fused count unchanged) holds - `dev/varka_census.py
--summary` reads 155 entries fused for at least one type, 95 for every admitted type and 70 fused
today, and no census file moved in the regeneration; prediction 1 is left to the lead's pair run.

Two fixture decisions were the lead's, taken to keep the tests' subjects:

- `VarkaExpressionCompilerSuite`'s "a declining conjunct rolls the shared tables back" uses a
  non-raising decliner instead of reordering its conjuncts: reordering would rewrite a test that
  pins conjunct ordering to accommodate this change, and the test is about rollback, not
  `DateDiff`. The decliner is the int start date of `date_add(i, 0)`. A plain `date_add(d2, 9) < i`
  fuses, because dates and ints share the int lane, so the int operand has to sit in a value
  position that declines.
- `VarkaCoverageHarnessSuite`'s `coalesce(i, datediff(d, d2))` row gained an EDGES row, `i` NULL
  beside a day past the column contract, rather than a `TOTAL` entry: a `TOTAL` entry claims the
  domain covers every row, and an actual outside row makes the harness's outside partition real.

CI's option matrix (`methodByteBudget=0`, bin `b008`) then found `VarkaExpressionCompilerSuite`'s
input-column budget case. A bounded `datediff` now carries its two column-bound guards, so each
entry is three fused nodes where it was one, and with the byte budget off the 64-op cap binds
before the 64-column cap: 21 entries fit (63 ops) and the remaining 12 demote. The mirroring is
right - the emitter counts those guards too, so excluding them would admit a shape it refuses -
and the block now pins the default byte budget so that it tests the input-column cap it names;
its comment records the 12-versus-1 consequence of a byte-budget-off configuration.
