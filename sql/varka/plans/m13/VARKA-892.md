# VARKA-892: The trial: spec first, twice

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was compiled for this plan; the
sweep of section 2, point 5, was run in Python.* `CG` is
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`. The form of a spec
is `VARKA-891.md` 3.4 and 3.5.

## 1. Where this came from

Row M of `PLAN.md`, goal G8, by the steps of its 2.6.

**Done when** a new expression and a new lowering of an old one were built from a spec merged
before any code, each new rule's check was seen to fail first, and the owner has decided about
every later change.

## 2. The admission check, done

1. **A new expression that is small and free.** `greatest(b, b2)` and `least(b, b2)` over BOOLEAN
   do not fuse: the census lists BOOLEAN among the types of `greatest` and not among those that
   fuse today (`sql/varka/plans/m9/census.tsv`), and `coverage.json` has no such row. `coalesce(b,
   b2)` does fuse, by `boolCoalesce` (`CG/VarkaConditionCompiler.java:620`).
2. **It needs no new node.** Spark's `greatest` skips nulls, and FALSE is less than TRUE. So
   `greatest(p, q)` is `coalesce(p OR q, p, q)`: TRUE if one is TRUE; FALSE if both are FALSE; else
   one is null and the other FALSE or null, and `coalesce` gives it. `least(p, q)` is `coalesce(p
   AND q, p, q)` in the same way. I checked both over the nine pairs of TRUE, FALSE and null by
   hand.
3. **An old lowering that can be better.** `hour(t)` divides the nanoseconds of the day by
   3,600,000,000,000. `hourOf` (`CG/VarkaTimeCompiler.java:455`) builds `ConstDivide` with the day
   as its bound, so the emitter knows that the dividend is below 86,400,000,000,000. Both long-lane
   forms of `CG/varka/VarkaDivisionLowering.java` divide in double lanes, by a real division.
4. **A division is the slow instruction of that loop.** For the calendar's divisors the
   multiplication by the reciprocal was faster than the true division (`m5/VARKA-88.md`, the table
   in its 6.2), but not always exact. For the long lane it was never built: "the probe multiplies
   by a precomputed reciprocal where this divides" (`VarkaDivisionLowering.java`, above
   `emitMagicDivide`).
5. **Here the multiplication is exact.** Let `c` be the double nearest to `1/D`. For whole `v`
   below 2^53 the rounded product `v * c` never falls when `v` grows. So its whole part is right
   for all `v` of the day if it is right at each multiple of `D` and just below it. I swept both in
   Python for every multiple within a day: The sweep: `floor(float(k*D) * c) == k`, if `k*D` is
   below the day, and `floor(float(k*D - 1) * c) == k - 1`, for `k` from 1. Python's float is a
   Java double. None was wrong: 24 multiples for the hour (`D` is 3,600,000,000,000), 1,440 for the
   minute (60,000,000,000), 86,400 for the second (1,000,000,000).
6. **The two are of different kinds**, as G8 asks: the first adds rows, the second moves bytes and
   no answer.

## 3. The design

### 3.1 The order of the trial

This order is what is tried. A part that breaks it is a failed trial and is written down as such.

1. **892a**: the two specs, as changes on their way, and nothing else. Merged.
2. **892b, 892c**: each begins with a commit that has only the tests. The Build runs on it, and its
   failures are linked. Then the code, until they pass.
3. The rules move from `changes/` into the family's file in the last commit of each, and the marks
   go.
4. **892d**: what it cost, and the owner's decision.

**Who builds.** b and c go to two builders who did not write a and get only the spec, this plan's
section 3.2 or 3.3, and the guides. They may not change the spec: a spec that is wrong or silent is
a question to the lead, and a change of the spec is a pull request of its own. Each such question
is counted.

**After the code** a fresh agent gets the spec and the code, and lists what is missing (`PLAN.md`
2.6, from Spec Kit).

### 3.2 The first change: `greatest` and `least` over BOOLEAN

Family "Boolean columns". The spec text of 892a, in
`sql/varka/specs/changes/892b/boolean-columns.md`, under "Added":

    ### boolean-columns/greatest-of-known
    WHEN no argument is null, `greatest` SHALL give TRUE if one argument is TRUE, else FALSE, and
    `least` SHALL give FALSE if one argument is FALSE, else TRUE.

    ### boolean-columns/greatest-skips-null
    WHEN one argument is null and another is not, the kernel SHALL leave the null one out.

    ### boolean-columns/greatest-of-nulls
    WHEN every argument is null, the kernel SHALL give null.

    ### boolean-columns/greatest-of-many
    WHEN there are three or more arguments, the kernel SHALL give what two at a time give, from the
    left.

    ### boolean-columns/greatest-never-declines
    The kernel SHALL decline no batch for the values of its arguments.

With scenarios under the second: `(TRUE, null)`, `(FALSE, null)`, `(null, FALSE)`, for both
functions. Waiting rows: `greatest(b, b2)`, `least(b, b2)`, `greatest(b, d < d2, b2)`, `least(b,
b2) = b`.

**For the builder of 892b**: an arm for `Greatest` and `Least` of BOOLEAN beside that of `Coalesce`
in `VarkaConditionCompiler` (`:991`), and the two places of `:122` to `:126` that leave boolean
choices to the conditions. The family switch is the predicates'. The arguments are compiled once,
and `OR` and the choice share their nodes.

### 3.3 The second change: the hour by a multiplication

Family "Time arithmetic". The spec text, under "Added":

    ### time-arithmetic/hour-without-division
    WHEN the hour is taken from a TIME, the kernel SHALL compute it without a division instruction.

    ### time-arithmetic/hour-is-exact
    The hour SHALL be the whole part of the exact quotient, for every count of the day.

    ### time-arithmetic/other-dividends-keep-their-form
    WHEN the dividend is not known to lie within a day, or the pair of bound and divisor was not
    proved, the kernel SHALL divide as before.

The row is `hour(t)` alone. `minute(t)` and `second(t)` divide a second time, for the remainder by
sixty (`remainderOfSixty`), and `hour(ntz)` first takes the time of day by a division. They keep
their form here; if the hour gets faster, 892d files them as a task.

**For the builder of 892c**: a third long-lane form in `emitConstDivide`, behind an option of
`VarkaEmitOptions`, `longDivision` with the values `DIVIDE` and `RECIPROCAL`; the convert form and
the form without converts (`emitMagicDivide`) each get the multiplication where they divide. It is
taken only if the bound of the node and its divisor are on a list of proved pairs, which the test
of 5.3 sweeps. The dividend is never negative there, so the floor of the form without converts is
the whole part. The default flips in the last commit, if section 6 says so.

**If it is not faster**, the default stays `DIVIDE`, the first rule is removed from the spec again,
by a pull request of its own, and the trial is as good: it shows how a promise is taken back.

### 3.4 What is measured about the trial

`VARKA-892.md` section 9 gets for each change, and beside it the same for two finished tasks of
like size from December that the lead names:

- hours from the spec's merge to the code's merge, and how many rounds of review;
- rules, scenarios, and lines of spec beside lines of code;
- questions about the spec, and rules changed after 892a, with the reason;
- faults found by the tests written from the rules, by the fresh agent, by the review, and by the
  matrix;
- what each builder says was in the way.

**It is two changes, and proves nothing about a hundred.** 892d says so in its first sentence.

### 3.5 What is deliberately unchanged

Spark's answers. `greatest` over other types. The int lane's divisions. The form of a spec: if it
does not fit, 892d proposes the change, and row 891's form stays during the trial.

## 4. Files

| file | part | what |
|---|---|---|
| `sql/varka/specs/changes/892b/`, `changes/892c/` | a | 3.2, 3.3, with the waiting row files |
| `CG/VarkaConditionCompiler.java`; `VarkaEmitterBoolSuite`; the four rows | b | 3.2 |
| `CG/varka/VarkaDivisionLowering.java`, `VarkaEmitOption.java`, `VarkaEmitOptions.java`; `VarkaEmitterTimeSuite`; the proof files | c | 3.3 |
| `PLAN.md` 2.6, `sql/varka/ADDING_AN_EXPRESSION.md`, `AGENTS.md` of `sql/varka` | d | after the owner's word |

Hand-kept lists, c: the option's table in `docs/sql-varka.md` and the option matrix, as
`ADDING_AN_EXPRESSION.md` says for a new option; `VarkaProofFiles`. b: the census, generated. Both:
the regenerated files; `hour(t)` is in the deep set, so its listings are marked old by the
regeneration (`VARKA-883.md` 3.2).

**Registered op counts**, c: in `loopDense0` and `loopMasked0` of `hour(t)`, `DoubleVector.div`
goes from 1 to 0 and `DoubleVector.mul` from 0 to 1, and nothing else moves. In the other rows with
a `ConstDivide` nothing moves.

## 5. Tests, and what each is for

1. **The failure before the code**, for each rule, by the Build on the tests' commit. *For the new
   expression one reason would fail all tests, "it did not compile", and that shows little.* So
   after the code each rule also gets its own planted fault, seen to fail and taken back: `OR` and
   `AND` swapped; `coalesce` left out (a null where the other is FALSE); a null given as FALSE; the
   third argument dropped.
2. For b: an exhaustive test over the nine pairs and the 27 triples, in the loop and in the rest
   below one vector, as a projection and as a filter; against Spark's own `eval`. The differential
   suites get the rows.
3. For c: an exhaustive test over the hour's multiples of section 2, point 5, at every width, **run
   through the emitted kernel** and not through a formula of the test; and the property that makes
   it enough, that the rounded product never falls, as a statement for the solvers beside those of
   `hour(t)` in `refinement.smt2`. Random counts of the day against the old form.
4. For c: the class of `hour(t)` holds no `DoubleVector.div`, and the classes of `minute(t)` and
   `hour(ntz)` hold as many as before. *This is the check that fails before the code for the first
   rule.* For the second rule the tests of 5.3 pass before the code too, as the old form is exact:
   its planted fault is the next smaller double in place of `c`, which must fail at a multiple.
5. `varka_spec.py --check` (891): open rules are counted while they wait, and the check fails if
   892b is marked done with its folder still there.

**So G8's "seen to fail before the code" cannot hold for a rule that says "as before".** Two of the
three rules of 3.3 are so. The plan's answer is the planted fault, and 892d puts this to the owner
as a correction of the goal's wording.

## 6. The measurement

For c, `VarkaTimeBenchmark` by `dev/varka_bench_pair.sh catalyst`, base and branch on one CPU, on
an AVX2 host and an AVX-512 host; 128 bits too, where the form must not lose. *The rule*: the
default flips if no width is slower by more than the spread of base against base, and one is faster
by more than it. For b no speed is claimed; the nightly check of row 680 reads the new rows.

### 6.1 Predictions, registered before the run

1. `hour(t)` in the kernel's own benchmark gets faster at 256 and 512 bits, and in a whole query by
   little, since memory is most of it there.
2. b needs fewer than three questions about its spec, c more.
3. At least one rule of 892a is changed before the end.

## 7. Risks

1. *Milestones 10 and 11 fuse `greatest(b, b2)` first*, or the graph of row 846 brings the
   multiplication. Then take another: a name in the census that is in scope, not fused, owned by no
   row, with no new node; and a lowering whose better form is known and unbuilt. The lead agrees to
   the choice before 892a.
2. *The author of the spec had the code in mind*, as this plan has. The split of builders is
   against it, and 892d says how much of 3.2 and 3.3 they needed.
3. *The trial is too easy.* Then it shows only that the way does no harm to small changes. 892d
   proposes a large one of milestone 14 as the next, if the owner is undecided.

## 8. Sequencing

Row 892 waits for 891e, which brings the form of `changes/` and its check, and for 883a, so that
the moved kernel is marked. 892a changes no code.

**Check again before you start:** (1) the two candidates are still free (risk 1); (2) the third
argument of `ConstDivide` is still the bound; (3) where milestone 11 put the lowering of a
division; (4) the proofs of `hour(t)` after row 684; (5) which checks an open rule passes, in
`varka_spec.py`.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-892] Specify boolean greatest and least, and the hour without a division`; `varka-892a-specs`, from `master` | 200 |
| b | `[VARKA-892] Fuse greatest and least over booleans`; `varka-892b-bool-greatest`, from `master` after 892a merged | 500 |
| c | `[VARKA-892] Take the hour of a TIME by a multiplication`; `varka-892c-hour-reciprocal`, from `master` after 892a merged | 650 |
| d | `[VARKA-892] Plan: what the two spec-first changes cost`; `varka-892d-outcome`, from `master` after 892b and 892c merged | 200 |

b and c share no file but the generated ones, and can be built beside each other.

## 9. Outcome

Not started.

## 10. A question for the owner

**Does every later change go spec first?** Asked by 892d, with the numbers of 3.4. (a) *Every
change that adds or changes a promise; not one that keeps them, such as a refactor or a faster form
of the same.* The spec stays the truth, and small work stays quick. Somebody must judge which kind
a change is. Recommended, unless the trial says otherwise. (b) Every change: no judgement needed,
and each refactor pays for a spec that does not change. (c) None: the spec is changed beside the
code, in one pull request, and the checks of row 891 still hold it true. Cheapest, and the spec
then follows the code.
