# VARKA-892: The trial: spec first, twice

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was compiled for this plan; the
sweep of section 2, point 5, was run in Python.* `CG` is
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`. The form of a spec
is `VARKA-891.md` 3.4 and 3.5.

## 1. Where this came from

Row M of `PLAN.md`, goal G8, by the steps of its 2.6.

**Done when** a new expression and a new lowering of an old one were built from a spec merged
before any code, each new rule's check was seen to fail first, by a planted fault if the rule
already held, and what the owner decided about every later change stands in the guides.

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
   3,600,000,000,000. `hourOf` (`CG/VarkaTimeCompiler.java:455`) builds `ConstDivide` with that
   divisor. Both long-lane forms of `CG/varka/VarkaDivisionLowering.java` divide in double lanes,
   by a real division.
4. **A division is the slow instruction of that loop.** For the calendar's divisors the
   multiplication by the reciprocal was faster than the true division (`m5/VARKA-88.md`, the table
   in its 6.2), but not always exact. For the long lane half of it exists and is never reached:
   `emitDoubleConvert` (`VarkaDivisionLowering.java:528`) multiplies under `Division.DOUBLE_RECIP`
   on either lane, but `emitConstDivide` always hands it `DOUBLE_DIV`. The form without converts,
   `emitMagicDivide`, can only divide.
5. **For this divisor the multiplication is exact for every dividend that the node allows.** `D` is
   3,600,000,000,000 and `c` the double nearest to `1/D`. `ConstDivide` takes no bound over 2^52
   (`VarkaDivisionNodes.java`, `EXACT_DIVIDEND_BOUND`). For whole `v` below 2^53 the rounded
   product `v * c` never falls when `v` grows. So its whole part is right for all `v` if it is
   right at each multiple of `D` and just below it. I swept both in Python, whose float is a Java
   double, for all 1,250 multiples below 2^52, and the same with a minus sign: none was wrong. Both
   forms cut toward zero, as Java's division does, and rounding is the same for `v` and `-v`.
6. **The form may depend on the divisor and not on the bound.** The bound is left out of the shape
   key on purpose, as it "changes no emitted byte" (`VarkaDivisionNodes.java:86`). A form chosen by
   it would let two kernels with different bytes share one key. The divisor is in the key. *So the
   sweep of point 5 had to cover 2^52 and not a day.*
7. **`hour(t)` is not alone with this divisor.** `time_diff('HOUR', t, t2)` divides a difference,
   which may be negative (`VarkaTimeCompiler.java:1162`), and `time_trunc('HOUR', t)` divides too
   (`:1179`). `hour(ntz)`, `hour(ltzy)` and the intervals divide microseconds by 3,600,000,000 and
   keep their form. Six rows of `coverage.json` have the divisor: `hour(t)`, `hour(t) + 1`,
   `hour(t) = 12`, `time_diff('HOUR', t, t2)`, `ltzy - CAST(hour(t) - 12 AS INTERVAL MONTH)` and
   `timestampadd(MONTH, hour(t) - 12, ltzy)`. `time_trunc` has rows for other units alone. I found
   them by their SQL; the builder holds the list against the bytes that move.
8. **The two are of different kinds**, as G8 asks: the first adds rows, the second moves bytes and
   no answer.

## 3. The design

### 3.1 The order of the trial

This order is what is tried. A part that breaks it is a failed trial and is written down as such.

1. **892a**: the two specs, as changes on their way, and nothing else. Merged.
2. **892b, 892c**: each begins with a commit that has only the tests. The Build runs on it, and its
   failures are linked. Then the code, until they pass.
3. The rules move from `changes/` into the family's file in the last commit of each, and the marks
   go.
4. **892d**: what it cost, and the owner's rule for later changes written into the guides.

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
in `VarkaConditionCompiler` (`:991`). Today `VarkaNodeCompiler.arithmeticArm` (`:646`) claims both
for every type, and `foldPick` then declines a boolean. It gets a case before them that gives
`null` for BOOLEAN, as `VarkaConditionCompiler.arm` does for `CaseWhen` and `Coalesce` (`:125`).
The family switch is the predicates'. The arguments are compiled once, and `OR` and the choice
share their nodes.

### 3.3 The second change: the hour by a multiplication

Family "Time arithmetic". The spec text, under "Added":

    ### time-arithmetic/hour-without-division
    WHEN a count of nanoseconds is divided into hours, the kernel SHALL compute the quotient
    without a division instruction.
    Rows: the six of section 2, point 7, one a line

    ### time-arithmetic/hour-is-exact
    The quotient SHALL be the whole part of the exact one, cut toward zero, for every count that
    the division takes, negative ones too.

    ### time-arithmetic/other-divisors-keep-their-form
    WHEN the divisor was not proved for the multiplication, the kernel SHALL divide as before.

`Rows:` names the six of section 2, point 7. `minute(t)` and `second(t)` divide a second time, for
the remainder by sixty (`remainderOfSixty`), and `hour(ntz)` first takes the time of day by a
division. They keep their form here; if the hour gets faster, 892d files them as a task.

**For the builder of 892c**: no new option. `division` has the three values that are needed, and
reaches the calendar alone today:

- `VarkaDivisionLowering.RECIPROCAL_DIVISORS`, a set with one divisor, 3,600,000,000,000.
  `emitConstDivide` hands `emitDoubleConvert` the form `DOUBLE_RECIP` if the lane is long, the
  divisor is in the set and the option allows it, else `DOUBLE_DIV` as today. `emitMagicDivide`
  gets the same choice at its one division. It works on the magnitude and puts the sign back, so a
  negative dividend needs nothing more.
- *Until the last commit* only `DOUBLE_RECIP` allows it. *The last commit*, if section 6 says so,
  lets the default, `MAGIC`, allow it too. `DOUBLE_DIV` always divides and stays as the reference
  arm.
- The option's text, its entry in `VarkaEmitOption` and whatever says which nodes read it now name
  the long `ConstDivide`. The shape key has the option already when it is not the default.

*Why not an option of its own*: it would have the same three meanings, and each option doubles what
the matrix must cover. The price: no run has the calendar in one form and the hour in the other,
but by default. No kernel of section 6 has both.

**If it is not faster**, the default goes on dividing, the first rule is removed from the spec
again, by a pull request of its own, and the trial is as good: it shows how a promise is taken
back.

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
| `CG/VarkaConditionCompiler.java`, `CG/VarkaNodeCompiler.java`; `VarkaEmitterBoolSuite`, `VarkaBooleanConformanceSuite`; the four rows | b | 3.2 |
| `CG/varka/VarkaDivisionLowering.java`, `VarkaEmitOption.java`, `VarkaEmitOptions.java` | c | 3.3 |
| `VarkaEmitterDivisionSuite`, `VarkaTimeConformanceSuite`, `VarkaDivisorProofSuite` (catalyst tests) | c | 5.3, 5.4 |
| `VarkaProofFiles.java`, which renders `sql/varka/proofs/long_reciprocal.smt2`; `VarkaProofFilesSuite`; `dev/varka_prove.sh` if Z3 is slow on it | c | 5.3 |
| `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaTimeBenchmark.java` and its results | c | 6 |
| `PLAN.md` 2.6, `sql/varka/ADDING_AN_EXPRESSION.md`, `AGENTS.md` of `sql/varka` | d | the owner's rule: a change that adds or changes a promise goes spec first |

Hand-kept lists, c: the text on `division` where `git grep -n DOUBLE_RECIP` finds it. b: the
census, generated. Both: the regenerated files; `hour(t)` is in the deep set, so its listings are
marked old by the regeneration (`VARKA-883.md` 3.2).

**Registered op counts**, c: in `loopDense0` and `loopMasked0` of the six rows, `DoubleVector.div`
by this divisor goes from 1 to 0 and `DoubleVector.mul` from 0 to 1, and nothing else moves. In
every other row nothing moves. In `emitted_bytes.json` the digests of six rows move at both widths,
and those of the option arms; any other row that moves is a fault.

## 5. Tests, and what each is for

1. **The failure before the code**, for each rule, by the Build on the tests' commit. *For the new
   expression one reason would fail all tests, "it did not compile", and that shows little.* So
   after the code each rule also gets its own planted fault, seen to fail and taken back: `OR` and
   `AND` swapped; `coalesce` left out (a null where the other is FALSE); a null given as FALSE; the
   third argument dropped.
2. For b: an exhaustive test over the nine pairs and the 27 triples, in the loop and in the rest
   below one vector, as a projection and as a filter; against Spark's own `eval`. The differential
   suites get the rows.
3. For c: all 1,250 multiples of section 2, point 5, one below each, and both with a minus sign, at
   every width and in both long-lane forms, **run through the emitted kernel** and not through a
   formula of the test. `time_diff('HOUR', ..)` both ways round, against Spark. *And a proof of its
   own*, `long_reciprocal.smt2`, in the style of `long_divide.smt2`: for each divisor of the set
   and every whole `v` below 2^52, in both forms, the result is the quotient. The multiplication
   rounds twice, `c` and the product, so the old proof does not cover it. `VarkaDivisorProofSuite`
   gets a test that the emitter's set and the proof's list are equal.
4. For c: the classes of `hour(t)` and `time_diff('HOUR', t, t2)` hold no `DoubleVector.div`, and
   those of `minute(t2)` and `hour(ntz)` hold as many as before. *This is the check that fails
   before the code for the first rule.* For the second rule the tests of 5.3 pass before the code
   too, as the old form is exact: its planted fault is the next smaller double in place of `c`,
   which must fail at a multiple. For the third it is a second divisor put into the set,
   60,000,000,000: the count of 5.4 for `minute(t2)` must fail.
5. `varka_spec.py --check` (891): open rules are counted while they wait, and the check fails if
   892b is marked done with its folder still there.

**So G8's "seen to fail before the code" cannot hold for a rule that says "as before".** Two of the
three rules of 3.3 are so. The plan's answer is the planted fault. The owner agreed to it on 1
January 2027 (section 10), and `PLAN.md` 1.1 has the wording.

## 6. The measurement

For c, `VarkaTimeBenchmark`. It emits under `VarkaEmitOptions.DEFAULTS` (`:143`) and has an arm
`MAGIC_FORM` (`:162`), so without a new arm it would compare the default with itself. 892c adds two
for the shape `hour` and for the three fields together: `RECIPROCAL`, the defaults with
`division=DOUBLE_RECIP`, and `RECIPROCAL_MAGIC_FORM`, the same with `useAVX=2`. **Both forms are
then in one JVM, in one file**, before any default changes: each new arm against its old one. It
runs on an AVX2 host and an AVX-512 host, and at 128 bits, where the form must not lose.
`dev/varka_bench_pair.sh catalyst`, base against base, gives the spread. *The rule*: the default
flips if no width is slower by more than that spread, and one is faster by more than it. For b no
speed is claimed; the nightly check of row 680 reads the new rows.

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
   says so, and the first large change of milestone 14 that adds a promise is the harder case.

## 8. Sequencing

Row 892 waits for 891e, which brings the form of `changes/` and its check, and for 883a, so that
the moved kernel is marked. 892a changes no code.

**Check again before you start:** (1) the two candidates are still free (risk 1); (2) the bound of
`ConstDivide` is still at most 2^52 and still outside the shape key; (3) where milestone 11 put the
lowering of a division; (4) the proofs of `hour(t)` after row 684; (5) which checks an open rule
passes, in `varka_spec.py`.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-892] Specify boolean greatest and least, and the hour without a division`; `varka-892a-specs`, from `master` | 200 |
| b | `[VARKA-892] Fuse greatest and least over booleans`; `varka-892b-bool-greatest`, from `master` after 892a merged | 500 |
| c | `[VARKA-892] Take the hour of a TIME by a multiplication`; `varka-892c-hour-reciprocal`, from `master` after 892a merged | 800 |
| d | `[VARKA-892] Plan: what the two spec-first changes cost`; `varka-892d-outcome`, from `master` after 892b and 892c merged | 200 |

b and c share no file but the generated ones, and can be built beside each other.

## 9. Outcome

Not started.

## 10. Questions for the owner

1. **May G8 say "seen to fail" in two ways? Needed before 892a.** `PLAN.md` 1.1 wants the check of
   each rule "seen to fail before the code". A rule that says "as before", or that the old form
   keeps too, cannot fail then: two of the eight rules of 3.2 and 3.3. (a) *A rule that already
   holds gets a planted fault instead, which its check must catch; every other rule fails before
   the code.* Each check is then seen to fail once. Recommended. (b) The wording
   stays, and such rules are left out of the specs: the goal is met to the letter, and the spec
   says nothing on what must not change. (c) The wording stays and the trial reports these rules as
   not met.
   **Answer (1 January 2027): (a).** A planted fault counts for a rule that already holds.
2. **Does every later change go spec first?** Asked by 892d, with the numbers of 3.4. (a) *Every
   change that adds or changes a promise; not one that keeps them, such as a refactor or a faster
   form of the same.* The spec stays the truth, and small work stays quick. Somebody must judge
   which kind a change is. Recommended, unless the trial says otherwise. (b) Every change: no
   judgement needed, and each refactor pays for a spec that does not change. (c) None: the spec is
   changed beside the code, in one pull request, and the checks of row 891 still hold it true.
   Cheapest, and the spec then follows the code.
   **Answer (1 January 2027): (a), before the trial.** Only a change that adds or changes a promise
   goes spec first. 892d still writes down the numbers of 3.4; if they speak against the rule, the
   lead brings them to the owner.
