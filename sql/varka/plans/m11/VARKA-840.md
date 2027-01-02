# VARKA-840: The new rules

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, `VARKA-838.md` (a
rule and its proof), sections 3.1 and 3.3 of `VARKA-834.md` (the rows of a date) and the
repository's `AGENTS.md` files. Row N of `PLAN.md`; the rules are group 2 of that plan's 3.3. Code
was read at `3e7f493d8c8`, and `VARKA-834.md` at `7d9bffafb92` of the branch `varka-m11-plans-2`;
nothing was compiled or run but two solvers on small files.*

Three parts. **840a** measures whether two shifts of a day are worth joining, then adds the rules on
integers and days that pay. **840b** lets the emitter give the year, month or day of a date it has
just made, without making the day number. **840c** adds the rule that uses it: `year(add_months(d,
k))` needs no second split. It also adds the rules that put one split or one division above an `IF`
in place of one in each arm (3.5; added on 1 January 2027). Only tests run the rules. A rule that
never fires is not kept.

## 1. Where this came from

`PLAN.md` 3.3, "First rules", group 2, and the losses that its 2.2 shows. Item 137 of the scope
limits what may be swapped.

## 2. The admission check, done

1. **Joining two shifts is true for every int.** Tried under Z3 5.1.0 and cvc5 1.4.1 over
   `java.smt2`, wrapping, no condition, each under 0.1 s, `unsat`: `(d + a) + b = d + (a + b)`,
   `(d + a) - b = d + (a - b)`, `(d - a) - b = d - (a + b)`.
2. **Whether it pays is not measured.** A sum of two literals is a row of the loop: the emitter
   hoists broadcasts of single slots, for one output and at most 16 literals (`Slots.java:872`), and
   nothing else. The join pays only if C2 moves the sum out of the loop. If it does not, two
   additions stay two. This is the first step of 840a.
3. **A joined shift must not be an `AddDays`.** Its offset would be a sum and no literal, and such a
   node gets a guard under a calendar function (`VARKA-838.md` 2.4). So the right side is a plain
   `IntArith(ADD, WRAP, d, ...)`.
4. **`datediff(date_add(d, k), d) = k` is not a rule here.** The difference is null where `d` is
   null, and `k` is not. No node of today means "`k`, null where `d` is". So the forms differ, and
   the rule waits for the facts on nulls and offsets, row 847, where `PLAN.md` 3.5 names this case.
5. **The civil rule must tie the three parts to one date.** `VARKA-834.md` 3.3 now has three
   children, as `PLAN.md` 3.2, and writes the rule as `YEAR(CIVIL(DAY_FROM_CIVIL(y, m, d))) = y`.
   Over three free variables this is false: month 13 or day 31 of April give another date. It is
   true for the parts of one `SHIFTED_DATE` or `CHECKED_DATE`, which hold a valid date wherever they
   are valid. So the pattern has one variable, that row (3.4).
6. **It holds by lemmas that are proved.** `refinement.smt2` has the split (lemma 3: a valid date
   that counts to `n`), "one count, one date" (lemma 4) and the way back (lemma 5). From one
   instance of each both solvers show the three fields equal, under 0.1 s, `unsat`.
7. **How often it fires in K3: 0.** Read by a script over the expressions of `coverage.json`: no row
   has a calendar field over `add_months`, `make_date` or an interval, none has two day shifts in a
   row, and 46 name `greatest` or `least`. K1 is likelier: its grammar puts dates made by `MakeDate`
   and `AddMonths` under the calendar functions (`VarkaIrGrammar.java:1250`, `:1413`). It cannot be
   counted without a run.

## 3. The design

### 3.1 840a: integers

All on `INT` and `LONG`, in `VarkaRules`:

| name | left | right | check |
| :--- | :--- | :--- | :--- |
| `swap-add`, `swap-mul` | `IntArith(op, WRAP, x, y)` | operands swapped | neither can raise |
| `swap-greatest`, `swap-least` | `Greatest(x, y)` | `Greatest(y, x)` | the same |
| `gather-add` | `(x + a) + b`, `WRAP` | `x + (a + b)` | `a`, `b` are literals |

- *Neither can raise*: a new question of `VarkaRuleContext`, `boolean mayDecline(int row)`: whether
  a row of its tree has a refusal (`VarkaNodeFacts.props`) or is a day shift by an offset that is no
  literal. Item 137 asks for it.
- *Literals only* in `gather-add`: under free grouping and swapping a sum of `n` terms has `2^n - 1`
  classes and `3^n - 2^(n+1) + n + 1` nodes (Rosin, Ullrich and Hack, "Associativity and
  Commutativity in Equality Saturation", arXiv:2610.01198, October 2026, theorems 1.2 and 1.3), for
  ten terms 1,023 and 57,012. A literal is here a class whose oldest row is a `LITERAL_SLOT`, or a
  wrapping sum or difference of two classes that are literals in this same sense, to any depth.
  `context.literalSum(row)` walks the rows as written, whose children are older, so it ends. A
  longer sum gathers too. There is no rule back.
- No check of this section reads a range, so `VARKA-838.md` 2.6 has no case here.
- Floating lanes are not touched. `swap-greatest` differs in its data where both sides are null,
  which `VARKA-838.md` 3.1 allows; the generated proof shows it.

### 3.2 840a: days

| name | left | right |
| :--- | :--- | :--- |
| `join-plus-plus` | `AddDays(AddDays(d, a), b)` | `d + (a + b)` |
| `join-plus-minus` | `SubDays(AddDays(d, a), b)` | `d + (a - b)` |
| `join-minus-plus` | `AddDays(SubDays(d, a), b)` | `d + (b - a)` |
| `join-minus-minus` | `SubDays(SubDays(d, a), b)` | `d - (a + b)` |
| `join-sum-plus` | `AddDays(d + s, b)` | `d + (s + b)` |
| `join-sum-minus` | `SubDays(d + s, b)` | `d + (s - b)` |
| `join-diff-plus` | `AddDays(d - s, b)` | `d + (b - s)` |
| `join-diff-minus` | `SubDays(d - s, b)` | `d - (s + b)` |

`+` and `-` are `IntArith(.., WRAP, ..)` on `INT`. The check: `a` and `b` are literals, `s` a
`literalSum`, as in `gather-add`. The last four let a third and a fourth shift join, since the first
four leave a plain sum below the next shift: `d + (a + b)`, then with `s = a + b` the sum `d + ((a +
b) + c)`, then with `s = (a + b) + c` the fourth.

*Under ANSI* nothing is lost. All eight are true for every int, wrapped or not (2.1, and the last
four tried in the same way), and no node of either side declines. A literal shift whose day could
leave int is compiled to a **checked** sum, `IntArith(FAIL)` (`VarkaChronoCompiler.shiftedDay`,
`:569` to `:592`), which no left side here matches; if its range shows that it cannot overflow, row
839's rule makes it plain first. *Nor is the guard of 838's 2.4 lost*: it is on a shift by a column,
which can only be `d` or stand below it, and `d` stays. `Analysis.collectReached` (`:1257`) goes
through every child, a plain sum's too, so a calendar function above still finds it. A test has
`year` over a day moved by a column and then by two literals.

**The first step decides these eight and `gather-add`.** `VarkaRulePairsBenchmark` times the left
form against the right one (5, 6). **Kept** if B/A is at most `1 - t` at 512 bits in both runs, and
at most `1 + t` at 256 and at 128 bits, where `t` is the noise that row 845c measured for the width
and wrote into `PLAN.md` 4 (3% at least). (*Until 1 January 2027 the gain had to show at 256 bits.
The owner's answer to question 8 puts it at 512; a rule dropped here for want of a gain at 256 could
not help the gate there.*) Otherwise they are not added, the results stay committed, and section 9
says so. No hoisting of sums is built in this row: that is an emitter change with bytes of its own.

### 3.3 840b: a part of a date by itself

`VARKA-834.md` 3.1 has `YEAR_PART`, `MONTH_PART` and `DAY_PART` without facts, readable only by
`DAY_FROM_CIVIL`. They become values:

- `hasFacts()` is true for the three. The builder lets any reader of an int take one, and an output;
  `DAY_FROM_CIVIL` still wants three parts of one row. `VarkaNodeFacts.operands` of
  `DAY_FROM_CIVIL` must go on giving the date's operands: it opens its three parts by kind, and so
  the bytes of today's kernels stay.
- **Emission.** `emitAddMonths` (`VarkaChronoLowering.java:877`) and `emitMakeDate` (`:80`) are cut
  before their call of `emitDaysFromCivil` (`:1026`, `:181`). The first half, `emitDate(row)`,
  leaves year, month and clamped day in the locals it has today and raises the guard where it does
  now. `DAY_FROM_CIVIL` is `emitDate`, then `emitDaysFromCivil`. A part is `emitDate`, then one
  load.
- **Once a date.** The locals belong to the date row and not to its reader: `chronoTmp` and
  `makeDateTmp` are keyed by it. A flag "emitted in this lane group", cleared where `CivilRun`'s is,
  keeps the second reader from emitting it again. All readers of a date have its word, so there is
  one run a date, also in a masked body.
- **Validity and refusal are the date row's.** A part's word is that of the date: both operands' or
  all three's, and in the `NULL` form of `make_date` the check of the date too. The refusal's line
  is the first reader's.
- **Weight and price.** A part weighs what its `DAY_FROM_CIVIL` weighs, less the operations of
  `emitDaysFromCivil`, counted in the emitted code by the test that pins the other weights. Two
  readers of one date are both charged: too much, which is safe for the byte caps. Row 842 prices
  parts.
- **Range**: `YEAR_PART` as `YEAR`, `MONTH_PART` 1 to 12, `DAY_PART` 1 to 31, in the cases of
  `VarkaRangeAnalysis` where the fields are (`:393`). Reference and text: `VarkaReference` through a
  test record `DatePart(date, field)`, printed `(year-part ...)`.

### 3.4 840c: the inverse

**This section and 3.3 rest on the shape chosen in `VARKA-834.md` 3.3**, at `7d9bffafb92`: three
parts over one date row. They part from its text in two points. It writes the rule over free `y, m,
d`; here one variable ties them, for the reason of 2.5. And it says that this row loosens the
builder's check, three parts of one row; no rule here needs that, so the check stays, and row 849
may loosen it. `s` is a variable that stands for a row without facts; `P(s)` is
`DAY_FROM_CIVIL(YEAR_PART(s), MONTH_PART(s), DAY_PART(s))`:

| name | left | right |
| :--- | :--- | :--- |
| `year-of-made` | `YEAR(CIVIL(P(s)))` | `YEAR_PART(s)` |
| `month-of-made` | `MONTH(CIVIL(P(s)))` | `MONTH_PART(s)` |
| `day-of-made` | `DAY_OF_MONTH(CIVIL(P(s)))` | `DAY_PART(s)` |

each made twice by `VarkaPatterns`, once with `s` a `SHIFTED_DATE` and once a `CHECKED_DATE`, so
that the builder sees a legal row. `v.date(i, kind)` is the new variable. In the pattern it is a
plain variable; it matches only a class that parts read.

- **The check has two halves.** The day `P(s)` lies in the range that the split is exact on:
  `context.range(row)` lies inside `NARROW_MIN_DAYS` to `NARROW_DECOMPOSE_MAX_DAYS`
  (`VarkaChrono.java:105`, `:136`). That range is inside int32, and `range` has already dropped a
  day that wrapped and a tree with a split of a day out of range (`VARKA-838.md` 3.3), so the date
  `s` is a true one. And `noRuntimeShift` for the tree under `s`: the rule takes a calendar node
  away, and with it could go the guard of a day shift below (`VARKA-838.md` 3.3). `range` refuses
  such a tree already; the second half is written out because it is another reason.
- A bare date column under `add_months` reports its `CONTRACT`, so the rule does not fire there. In
  a finished kernel the column is under its guard, and it fires.
- **Decline and validity** are the date row's on both sides: `P(s)`, its split and its field have no
  check of their own, and neither has the part.
- **The proof** is generated from the two patterns like every other. What is new: `VarkaRuleProofs`
  has a meaning for the calendar rows of these patterns, over functions the solver knows nothing of.
  `s` has free parts `s.y`, `s.m`, `s.d` beside its `decline` and `valid`; `DAY_FROM_CIVIL(a, b, c)`
  has the data `D(a, b, c)`, and a field of `CIVIL(n)` the data `SY(n)`, `SM(n)` or `SD(n)`, each
  with its child's decline and validity. `Generated` gets a third component, `List<String> lemmas`,
  names from a closed list of four, whose texts come from the methods of `VarkaRefinementFile` that
  also write the proved checks: `decomposition` (`:300`), `injective` (`:305`), `civil` (`:314`),
  which become package-private, and "the date of `s` is a true one where it is valid", the
  add-months section for a `SHIFTED_DATE` and its own check for a `CHECKED_DATE`. The generator adds
  each named lemma at every `D` and every split that the goal has. The file is
  `rules_calendar.smt2`. A name that `refinement.smt2` has no check for is refused.
- **False rules proved by lemmas**, in `rules_planted.smt2`, with all four lemmas given:
  `YEAR(CIVIL(P(s)))` is `MONTH_PART(s)`, whose check 5 is written `expect sat`; and `year-of-made`
  without the lemma that the date is a true one, `sat` as well. Both use the functions' freedom;
  that the second is false of real dates is shown by the reference, month 13. Tried under both
  solvers with the lemmas as instances: `sat` for each.

*Not covered*: `quarter`, `last_day`, `dayofyear`, `trunc` of a made date. They want the split's
other vectors, or a new form over a month. If 840c's count finds them often in K1 or K4, that is a
line for the milestone's section on what is left out.

### 3.5 840c: one heavy step above an IF

*Added on 1 January 2027, from Cranelift's `selects.isle:79-95`, which does it for cheap steps.*

| name | left | right |
| :--- | :--- | :--- |
| `lift-if-year`, `-month`, `-day` | `IfElse(c, F(CIVIL(x)), F(CIVIL(y)))` | `F(CIVIL(IfElse(c, x, y)))` |
| `lift-if-divide`, int and long | `IfElse(c, D(x), D(y))` | `D(IfElse(c, x, y))` |

`F` is `YEAR`, `MONTH` or `DAY_OF_MONTH`. `D` is a `ConstDivide`. Its side entry is one word
variable (`anyPayload`) in all three places: used twice on the left it asks for equal words, so for
one divisor and one bound, and the right side takes the number that the left has bound
(`VARKA-836.md` 3.4, 3.5). So row 849's `Entry` is not needed. A kernel computes both arms for every
row, so the left form pays for two splits or divisions and the right one for one.

- **Check**, for the split: `context.range` of `x` and of `y` lies inside `NARROW_MIN_DAYS` to
  `NARROW_DECOMPOSE_MAX_DAYS`, as in 3.4. `range` gives no answer for a tree with a day shift by a
  column. For the division there is none.
- **Nulls.** A null `c` takes the second arm on both sides. Split and division are null exactly
  where their operand is.
- **Errors under ANSI.** Neither step can decline, so the declines of both forms are those of `c`
  and of the operand of the arm taken. An operand that can decline, a guarded date column for
  example, is no obstacle: its guard is below the step, so it stands under the same arm of the
  joined `IF` as before (`guardUnderArm`). A test has a far date in the arm that is not taken.
- **Ends.** The day of the joined `IF` is one of the two days, so it is inside the split's range if
  both are. The bound of a `ConstDivide` holds for both dividends, so for the one chosen.
- **Time zones.** No node here has one.
- **Proof**, generated into `rules_calendar.smt2` with the functions of 3.4 that the solver knows
  nothing of, and one more for the quotient. No lemma is needed: the rule holds for any function
  that is null where its operand is. Tried by hand under both solvers (`VARKA-838.md` 5): checks 3,
  4 and 5 `unsat`; with the arms of the joined `IF` swapped all three are `sat`, since the two arms
  may differ in any of the three parts.
- **Kept** if it fires in a shape of K1, K3 or K4 *and* its pair of section 6 has B/A at most `1 -
  t` at 512 bits in both runs and at most `1 + t` at 256 and at 128. Question 7 of `PLAN.md` is
  about the calendar rule of 3.4 alone and does not save these. The price decides in each kernel:
  where another output needs `year(x)` as well, the left form may be the cheaper one.
- **Left out.** *A zone lookup*: the years it covers are part of row 848's assumption on a batch, so
  the rule belongs there if the count finds one. *A widening*, one cheap operation. *The other
  readers of a split*, until the three fire somewhere.

`VarkaRuleDraws` gets a line: an operand of a `ConstDivide` is a column guarded inside the bound.

### 3.6 Rules that were looked at and are not here

From the same reading. Each is right under the conditions named; none is worth its rows now.

- *An `IF` in the arm of an `IF` over the same condition*, `IF(c, IF(c, x, y), z)` is `IF(c, x, z)`:
  no expression of `coverage.json` has one `IF` in another (counted by a script).
- *Two comparisons of the same operands as one*, `a < b OR a = b` is `a <= b`: it saves a compare
  and a mask operation, and no expression of `coverage.json` has the pair.
- *A `CASE` of TRUE and FALSE results as AND and OR*: Spark's `SimplifyConditionals` turns an `IF`
  and a `CASE` of one branch into `c <=> TRUE` already. Two engines got the case of more branches
  wrong (Trino c11c2588f3a, DataFusion 11435ded4), and no expression of `coverage.json` has a result
  TRUE or FALSE.

### 3.7 For rows 841 and 843

- *The order in which rules fired* is a function of the rows and of `ALL`. The shape key is made
  from a kernel's rows in walk order, not from ids of the graph, so it cannot see the order either.
- *The offset of a day shift* must be taken as its `LITERAL_SLOT`, the class's oldest row, and never
  as another member: a shift by anything else gets a guard (`VARKA-838.md` 2.4).
- A form is chosen for a class, but some positions take only some kinds: a day offset, a month
  count, a weekday, a truncation level. Extraction asks `VarkaOperandPosition.admits` for a member.
  That is row 843's.

### 3.8 What is deliberately unchanged

The compilers, and every byte of today's kernels: no compiler builds a part as a value.

### 3.9 Registered op counts

None for today's kernels. A part's is counted in 840b and written into section 9.

## 4. Files

Main files are under `sql/catalyst/src/main/java/.../codegen/varka`, tests under the same package.

| file | part | what |
|---|---|---|
| `VarkaRulePairsBenchmark.java` (test, new), its results files | a, c | 6 |
| `VarkaRules.java`, `VarkaRuleContext.java` | a, c | rules, `mayDecline`, `literalSum` |
| `VarkaRuleCountsSuite.java` (test, new) | a | counts by rule |
| `rules_int.smt2`, `rules_day.smt2`, `rules_planted.smt2` | a, a, c | regenerated |
| `VarkaNodeKind.java`, `VarkaNodeBuilder.java`, `VarkaNodeFacts.java` | b | 3.3 |
| `VarkaChronoLowering.java`, `Slots.java`, `Analysis.java`, `VarkaRangeAnalysis.java` | b | 3.3 |
| `VarkaChronoNodes.java`, `VarkaReference.java`, `VarkaRecordRows.java` (test) | b | `DatePart` |
| `VarkaPatterns.java`, `VarkaRuleProofs.java`, `VarkaRefinementFile.java` (last two tests) | c | |
| `rules_calendar.smt2` (new), `rules_planted.smt2`, `README.md` of the proofs | c | |
| `VarkaRulesSuite.java` (test) | c | its list of expected `sat` gets the false rule of 3.5 |
| `VarkaRuleDraws.java` (test) | c | `v.date`; an operand of a `ConstDivide` |

Hand-kept lists: `VarkaSmtNodes.REFUSED` gets `DatePart` with the reason of the calendar nodes;
`VarkaProofFiles.render` one file; every switch over `VarkaNodeKind` and over the records is
exhaustive, so the compiler names them; the grammar `VarkaIrGrammar` draws a `DatePart` beside the
fields only behind a new weight that is 0, since K1's shapes must not move.

## 5. Tests, and what each is for

- **`VarkaRuleCountsSuite`** (a): runs `ALL` over K1 and K3 with `Limits.forKernel`, and prints for
  each rule the shapes where it changed the graph, by corpus, and for the swaps the shapes where two
  rows *of the kernel itself* came into one class. It prints all rules, and **judges only those of
  this row**: the suite has the list of their names, and a name in it that `ALL` lacks fails. It
  fails for a rule of the list with a count of 0 that is not in `LEFT_IN_ANYWAY` with a reason.
  Rules of rows 838 and 839 state what the compiler does and stay with a count of 0; 839's section 9
  names them. The report also has K4 as far as `queries.tsv` can be read back; it is a count, no
  condition. It takes over the print of 839a's "every rule is used", which goes.
- **The rule for keeping.** A swap stays only if the second number is over 0: else it adds rows and
  finds nothing. Any other rule stays if it fires. One shape a rule is printed before and after, and
  read by eye; it goes into section 9.
- **"a sum of ten terms stays small"** (a): the graph of `x1 + ... + x10` with all rules has at most
  twice the kernel's rows. It fails if `gather-add` loses its check.
- **"no swap over an operand that can raise"** (a): `x + y` with a checked sum as `x` is not
  swapped.
- **"a part is what the field of the date is"** (b), `VarkaDatePartSuite`: kernels
  `YEAR_PART(s)`, `MONTH_PART(s)`, `DAY_PART(s)` against `java.time.LocalDate` over the bounds of
  days, months and years, nulls, both modes of `make_date`, dense and masked, both widths. And a
  kernel with a date and two of its parts as outputs: one `emitDate` in the loop, counted by the
  constant 153 of the month's start in its bytes.
- **"no byte moves"** (b): `emitted_bytes.json` and `class_digests.tsv`, if row 835 has not deleted
  the latter yet.
- **"year of add_months loses its split"** (c): the graph of `year(add_months(guarded d, k))` has a
  form with one `CIVIL`; of `year(make_date(y, m, d))` one with none. With a bare `d`, the first
  must not be found.
- **"one split above an IF"** (c): the graph of `IF(i > 0, year(d), year(d2))` over guarded columns
  has a form with one `CIVIL`; over bare ones, or with `d` moved by a column, it has none. At a null
  `i`, a null `d`, and a day past the contract in the arm that is taken and in the one that is not,
  both kernels answer, or decline, as the reference and today's kernel do. *Planted*: the rule with
  the arms of the joined `IF` swapped, in `rules_planted.smt2`, checks 3, 4 and 5 `expect sat`.
- **"parts of two dates are not one"** (c): a `DAY_FROM_CIVIL` over the year of one date and the
  month of another, written into a table past the builder, matches nothing. It fails if the pattern
  has three variables.
- `VarkaRulesSuite` covers every new rule against the reference, since it goes over `ALL`. 840c adds
  to `VarkaRuleDraws` the line `v.date` of its table and the one of 3.5 for a `ConstDivide`.

## 6. The measurement

`VarkaRulePairsBenchmark` (extends `VarkaBenchmarkBase`; batches from `VarkaGateBatch`, row 845c)
times pairs of kernels A and B, 15 rounds alternating, as the gate's harness does. Pairs of 840a: a
day shifted twice and four times (the second pair by the last four joins), as one output and under
`year`; `gather-add` on both lanes. Pairs of 840c: `year(add_months(d, k))`, `year` and `month` of
it together, `year(make_date(y, m, d))`, and for 3.5 `IF(i > 0, year(d), year(d2))` and
`IF(i > 0, l div 7, l2 div 7)`.

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=VarkaRulePairsBenchmark

and the same with `-f extra-java-options=-XX:MaxVectorSize=16`, and the same with `-f
expected-cpu="AMD EPYC 9V45"` for 512 bits; each twice.

### 6.1 Predictions, registered before the run

1. The joins at two shifts gain under 3% alone, and nothing that can be seen under `year`: one
   addition of about 30 operations. So the likeliest outcome is that they are **not kept**, or kept
   for the plain kernel only, which the rule of 3.2 counts as not kept.
2. `year(add_months(d, k))` takes 55% to 75% of its time at 256 bits; `year(make_date(y, m, d))` 30%
   to 60%.
3. In K1 the civil rules fire in 5 to 100 shapes, in K3 in none. The swaps unite two rows of a
   kernel in under 1% of K1, and in no row of K3.
4. *Added on 1 January 2027.* `lift-if-*` fire in no row of K3 and in under 1% of K1. The pair of
   years takes 50% to 65% of its time at 512 bits, the pair of divisions 55% to 75%.

## 7. Risks

1. **Few rules may be left.** That is an answer: goal G3 is about the machine, and row 847's facts
   open more. Do not loosen a check to make a rule fire.
2. **A civil rule that fires in no corpus.** See the owner's question in 8.
3. **840b's cut moves a byte.** Locals are numbered as today; if a local moves, `emitDate` takes
   them from the reader as now and only the flag is new.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 840a | integers and days | about 760 | 839b, 845c | 840b |
| 840b | a part of a date as a value | about 750 | 835b | 840a |
| 840c | the inverse of the split; one split above an IF | about 750 | 840a, 840b | 843 |

`PLAN.md` guessed two parts. The third is 840b: without an emission there is nothing to choose.

Two of `PLAN.md`'s questions touch this row, and both were answered (a) on 1 January 2027.
**Question 6**, what equal forms agree on: as `VARKA-838.md` 3.1 has it, so 840c is built.
**Question 7**, whether the civil rule stays if it fires in no shape of K1 and K3, as `rows/840.md`
states it: it stays if it fires in K1, K3 or K4, or else if the pair `year(add_months(d, k))` of 6
has B/A at most `1 - t`, with that reason in `LEFT_IN_ANYWAY`. 840b stays in any case, for row 849.

### 8.1 Part 840a, the build sheet

- **Title:** `[VARKA-840] Let rules join literal shifts and swap safe operands`
- **Branch:** `varka-840a-integers-days`, from master after 839b, 845c merged.
- **Builder:** Opus-class. **Size:** benchmark 150, rules 160, context 60, suites 350, plan 40.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'class VarkaGateBatch' -- 'sql/catalyst/src/test'` prints one.
2. `git grep -n 'day-plus-literal' -- '*VarkaRules.java'` prints one: 839b is in.

Steps: the benchmark with 840a's pairs, dispatched before any rule is written; the decision of 3.2,
into section 9; the rules that stay; regenerate the proofs (`VARKA_PROOFS_REGEN=true build/sbt
'catalyst/testOnly *VarkaProofFilesSuite'`); the counts; the swaps by their count; section 9. If no
join stays, the title is `[VARKA-840] Let rules swap operands that cannot raise`.

### 8.2 Part 840b, the build sheet

- **Title:** `[VARKA-840] Emit a field of a date that was just made without its day`
- **Branch:** `varka-840b-date-parts`, from master after 835b merged. **Builder:** Opus-class.
- **Size:** kinds, builder, facts 130, lowering and slots 210, analysis and range 90, record and
  reference 90, tests 210, plan 20.

**B0.**

1. `git grep -n 'YEAR_PART' -- '*VarkaNodeKind.java'` prints one, and `hasFacts` is false for it. If
   there is no such kind, 834 was built with another shape: stop, 3.3 and 3.4 need a new text.
2. `git grep -n 'emitDaysFromCivil(' -- '*VarkaChronoLowering.java'` prints the method and three
   callers; a fourth is a date milestone 9 or 10 added, and gets the same cut.

Steps: the cut and the flag, with no byte moved; the kinds' facts; the record, reference and text;
the emission of a part; the suite; section 9.

### 8.3 Part 840c, the build sheet

- **Title:** `[VARKA-840] Read the fields of a made date without splitting it again`
- **Branch:** `varka-840c-civil-inverse`, from master after 840a, 840b merged.
- **Builder:** Opus-class. **Size:** rules, patterns 120, proofs 240, draws 50, tests 240, benchmark
  60, README and plan 40.

**B0.** `git grep -n 'String injective(\|String decomposition(\|String civil(' --
'*VarkaRefinementFile.java'` prints three. Steps: the counts first, with the rules in place and no
proof; the proof and the three false rules, two of 3.4 and one of 3.5; the draws and tests; the
pairs, dispatched; section 9 with the counts, one shape read by eye, and predictions 2 to 4. A
`lift-if-*` that 3.5 does not keep goes before the pull request opens.

## 9. Outcome

Not started.
