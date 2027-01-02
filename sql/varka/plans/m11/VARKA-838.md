# VARKA-838: Rules as values, and their proofs

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, sections 3.4 and 3.5
of `VARKA-836.md` (patterns, a rule) and the repository's `AGENTS.md` files. Row L of `PLAN.md`; the
design is that plan's 3.3. Code was read at `3e7f493d8c8`; nothing was compiled or run but two
solvers on small files. Tests are under `sql/catalyst/src/test`. Changed on 1 January 2027 after a
reading of the rewrite rules of other engines: three more planted rules, the draws at a literal.*

Two parts. A rule of Varka becomes a Java value: a name, two forms, a condition, and a proof or the
reason why there is none. A generator writes each proof from the two forms, so the rule that is
proved is the rule that runs. **838a** has the values, the generator and the false rules it must
refute. **838b** has the conditions that read ranges, and the test that holds a rule to the
reference. The row proves the machine on three small rules. Row 839 adds today's rewrites, row 840
the new ones.

## 1. Where this came from

`PLAN.md` 3.3 and goal G3. Today a rewrite is a branch in a compiler, and its reason a comment.

## 2. The admission check, done

1. **The meanings exist, for the integer nodes.** `VarkaSmtNodes.template(node, child)`
   (`VarkaSmtNodes.java`, "Each IR node's meaning, stated once") gives a node's outcome,
   `(decline, valid, data)`, from its children's outcomes. It has arithmetic of ints and longs,
   comparisons, null tests, the three-valued connectives, choices, greatest and least, range guards
   and two lane changes. It refuses with a reason (`REFUSED`): **every calendar and date node**,
   `CrossLane`, `BoolCompare`, `BoolNullSafeEq`, wide products. `PLAN.md` 3.3 reads as if all kinds
   had one. Rows 839 and 840 add the few they need.
2. **A leaf hides an error.** A `ColumnRef` never declines. A proof over columns would call `x - x`
   equal to 0 even where `x` raises. So a variable must be a free outcome: any decline, any
   validity, any data. `template` takes the children's outcomes from a function, so this needs no
   change to it.
3. **A condition speaks of ranges**, and the analysis has answers that hold only because something
   else is checked. Four cases, all in `VarkaRangeAnalysis`: a date column's `CONTRACT`, reported to
   the `columns` consumer (`:271` on); a day moved by a column, bounded by a guard that a calendar
   consumer arms (`:644`); the children of `add_months`, `last_day` and `trunc`, asked `ARMED`
   whatever the caller passes (`:345`, `:662`); a `NULL` guard, which bounds only rows that are not
   null (`:362`).
4. **One guard belongs to a place and not to a node.** `Analysis.collectRefusals` (`:992` on) checks
   `AddDays` and `SubDays` with an offset that is no literal, only where a calendar node reads them,
   directly or through other nodes. No template sees it. A rule that builds such a node, or takes
   the calendar node above it away, changes which batches decline.
5. **What two equal forms must agree on.** `PLAN.md` 3.3 asks for all three parts "for every input,
   values stored under a null included". Taken by the letter this forbids rules of that very
   section: `greatest(a, b) = greatest(b, a)` gives other data where both are null (both solvers
   find the example), and the civil rule gives a field of a garbage date. 3.1 says what is asked
   instead, and why that is enough.
6. **A range is not the lane's value.** `VarkaRangeAnalysis.range` of int arithmetic is the interval
   of the exact numbers. Past int32 the lane has wrapped, and the interval holds a number equal to
   the lane's value modulo 2^32 and not the value (`range_analysis.smt2` proves that much and no
   more). So the compiler asks `operationMagnitude` over operands taken through `onIntLane` (`:484`
   to which answers any int for an interval that leaves int32. With the bare interval a
   check would be lost: `x = a + b`, wrapping, `a` and `b` guarded to 0 .. 2e9, and `y` guarded to
   -2e9 alone. The ends' sums are -2e9 and 2e9 and fit; at `a = b = 1.5e9` the lane of `x` is
   -1294967296, and `x + y` overflows. Both solvers find it, and show that with `onIntLane` there is
   no such case (3.5).
7. Solver time is no issue: the probes of rows 839 and 840 took under 0.1 s each under Z3 5.1.0 and
   cvc5 1.4.1.

## 3. The design

### 3.1 What "equal" means

For every outcome of the variables that meets the condition:

1. the two forms **decline** on the same lanes;
2. where they do not decline, they are **valid** on the same lanes;
3. where they are valid, they hold the same **data**.

So data under a null may differ, and data in a declined lane too: the batch is thrown away.

*Why this is enough.* It has to be a congruence: a parent must not see the difference. It would see
it only by reading the data of a lane that is not valid. The generator proves for every kind with a
template that it does not: `rule_congruence.smt2` takes two outcomes a child that agree as above,
and asks whether the parent's outcomes agree as above. One check a kind and mode, `unsat` expected.
For a kind without a template the evidence is a test and not a proof: the fuzz suites put poison
under every null and compare with `VarkaReference`.

*The one exception* is in the emitter and not in a template: the bound of a bare date column reads
null rows too (`Analysis.guardsStoredValues`, `:957`). It decides only whether a batch goes to the
row engine, which answers right: "slower, never wrong". No rule rewrites a bare column.

**The owner chose this on 1 January 2027 (question 6 of `PLAN.md`), and it is what is built.** With
the other answer data under a null would have to agree too. The list of what that would change is
kept, in case a reader of values under a null ever appears:

1. 3.5 gets a sixth check, `unsat`: no decline, and the data differ, valid or not;
2. `rule_congruence.smt2` is not needed and goes;
3. of row 840, `swap-greatest` and `swap-least` go: `greatest` of two nulls holds its second
   operand's data (the solvers' example, 2.5);
4. of row 840, `year-of-made`, `month-of-made` and `day-of-made` go, and with them 840c: under a
   null an impossible date's parts are not the fields of the day made from them. 840b stays for row
   849;
5. any other rule that fails the sixth check goes. None is expected to: the other rules compute the
   same number on both sides from the same operands.

### 3.2 `VarkaRule`

In `varka`, outside `varka.egraph`:

```java
public record VarkaRule(Rule rule, @Nullable Check check, Proof proof) {
  /** The side condition, asked when a match is applied. */
  @FunctionalInterface interface Check {
    boolean holds(VarkaRuleContext context, EGraph graph, Matches matches, int i);
  }
  sealed interface Proof {
    /** Written by VarkaRuleProofs from the two patterns. given: what check ensures, or "". */
    record Generated(String file, String given) implements Proof {}
    record None(String reason) implements Proof {}
  }
}
```

`given` names a variable's parts as `x.decline`, `x.valid`, `x.data`, and a range as 3.5 says.

**There is no proof that only names a file.** A text written by hand beside a rule would prove
something, and nothing would say that it is this rule. The goal is always made from the rule's two
patterns. Where a goal needs lemmas proved elsewhere (the calendar, 840c), they are added as
assumptions of that goal, and the goal stays the rule's.

**`VarkaPatterns`** makes the two patterns by the builder that makes kernels, so that nobody writes
a kind's number or a payload's bits by hand:

```java
static VarkaRule.Forms of(Function<Vars, Integer> left, Function<Vars, Integer> right);
// a use
of(v -> v.b.arith(ADD, FAIL, v.value(0, INT), v.value(1, INT)),
   v -> v.b.arith(ADD, WRAP, v.value(0, INT), v.value(1, INT)))
```

It builds each side in a scratch table. `v.value(i, lane)` is a column row with an ordinal from
1,000 up, `v.cond(i, lane)` a boolean one and `v.literal(i, lane)` a literal slot from 1,000 up;
when the rows are turned into a `Pattern` these become variables and every other word an exact
number. `v.anyPayload(row)` marks a row whose payload words become word variables. So the builder's
checks hold for both sides: lanes, positions, children without a value. The names of the builder's
methods are those of `VARKA-827.md` 3.2.

### 3.3 Conditions

`VarkaRuleContext` holds a `VarkaNodeRows` over the graph's own table, the values of the literals
and what was read. One question so far:

```java
/** Where the lane's value lies wherever it is valid and not declined; or Unknown. */
Range range(int row);
```

It is the one way for a rule to a range; no rule calls `VarkaRangeAnalysis` itself, and a test greps
for it. On the row as it was written it asks `VarkaRangeAnalysis.range(rows, row, kind,
GuardPolicy.NONE, literals, columns)` of row 829, first as `Kind.DAY` and, if that is unknown, as
`Kind.INT`: each knows nodes the other does not (`AddDays` only as a day, sums only as an int). An
answer is dropped, as `Unknown`, if

- `columns` was called (2.3, first case); or
- the row's tree holds an `ADD_DAYS` or `SUB_DAYS` whose offset is no `LITERAL_SLOT` (second and
  third case, and 2.4); or
- a day that a `CIVIL` of the tree splits has no range inside the split's own,
  `NARROW_MIN_DAYS` to `NARROW_DECOMPOSE_MAX_DAYS`. A split of a wrapped or far day gives garbage,
  and the analysis does not ask (its fields are "over a day the compiler has admitted").

**Then, for a row on the int lane, the answer goes through `VarkaRangeAnalysis.onIntLane`** (2.6). A
row on the long lane needs no such step: the lattice answers `Unknown` rather than leave the long,
and `WidenLane` answers any int for a child past int32 (the arm `case WidenLane n`). So the answer
holds the lane's value itself.

"Wherever it is valid" covers the fourth case of 2.3. "Not declined" is there since a `FAIL` guard's
bounds hold only on the lanes it lets pass. The five checks of 3.5 lose nothing by it: where `x`
declines, both forms do. A `Literals` that wraps the compile's notes each slot asked for:
`readInts()` and `readLongs()`, two `BitSet`s. The key of row 841 needs them, since a graph built
from a value is right only for that value.

**No rule may build `ADD_DAYS` or `SUB_DAYS` with an offset that is not a literal**, and a rule that
takes a calendar node away must have a check with `range` or `noRuntimeShift(row)`, the walk above
by itself. For the first there is `v.literal(i, lane)`: a variable of the pattern that also adds, to
the rule's check, that the class's oldest row is a `LITERAL_SLOT`. The registry refuses a right side
with a day shift whose offset is anything else. Row 840 has the only rule of the second kind.

### 3.4 `VarkaRules`

`static final List<VarkaRule> ALL`, in the order in which they run, names distinct, and
`static List<Rule> rules(VarkaRuleContext c)`, which binds each `check` to `c`. Three rules here,
chosen because they need no new template and show each shape of proof:

| name | left | right | condition |
| :--- | :--- | :--- | :--- |
| `not-not` (838a) | `Not(Not(c))` | `c` | none |
| `guard-null-idle` (838b) | `GuardedRange(x, lo, hi, NULL)` | `x` | `range(x)` inside `lo..hi` |
| `guard-fail-idle` (838b) | the same with `FAIL` | `x` | the same |

each on the int and on the long lane. The last two are made with `anyPayload`; their check reads the
bounds from `table.side(matches.node(i))`, and the generator gives `lo` and `hi` as free constants.

**Write a second pattern before a swap that applies everywhere.** A rule that should also meet its
operands the other way round gets a second pattern, as the two sides of row 847's `drop-idle-bound`.
A general swap adds a row for every sum of the kernel; Cranelift's authors advise against it for
the same reason (`cranelift/codegen/src/opts/README.md:47` at 85de7f2). Row 840's four swaps are
general, and are kept only if their count shows that they unite two rows of a kernel. If a swap goes
there, the second pattern is what to try.

### 3.5 `VarkaRuleProofs` (test tree)

For a rule with `Generated` it renders both sides: rows to records (`VarkaNodeRows.record` of row
827; once 833n has moved the translator to the tests, `VarkaRecordRows.record`), then
`VarkaSmtNodes.template` with the variables' parts as constants. It writes, under one `push`:

1. the variables: `decline` and `valid` booleans, `data` in its lane's range; then `given`;
2. `sat`: neither side declines and both are valid. A condition that nothing meets proves anything,
   and this check would fail;
3. `unsat`: the declines differ;
4. `unsat`: no decline, and the validities differ;
5. `unsat`: no decline, both valid, and the data differ.

**A range in `given` says where it comes from** and never `lo <= x.data <= hi`, which would assume
what 2.6 shows to be false. For `ranged x` the generator writes the interval `x.lo .. x.hi` that the
analysis computes, free; a witness `x.m` in it; and, where `x` is valid and does not decline,
`x.data = (jint.wrap x.m)`. That is the claim `range_analysis.smt2` proves for each node. Then it
defines `x.l` and `x.h` as `onIntLane` does: the interval if both ends are ints, else all ints. The
rule's condition may name only `x.l` and `x.h`. On the long lane `x.data = x.m`, and `x.l`, `x.h`
are the ends. So a condition that skipped `onIntLane` would be refuted, not proved. Tried for the
sum, the difference and the negation under both solvers: `unsat` with `x.l`, `x.h`, and `sat` with
`x.lo`, `x.hi`, each at once.

**A file a group, not a file a rule** as `PLAN.md` 3.3 says: `rules_int.smt2` here. A file costs a
row of `sql/varka/proofs/README.md` and the start of two solvers, and a rule has five short checks.
Each check's text starts with the rule's name, which is what the nightly report prints.

`VarkaProofFiles.render` gets the new files; `VarkaProofFilesSuite` holds the committed text to it.

### 3.6 What is deliberately unchanged

The templates, all compilers. The rules run in tests only.

### 3.7 Registered op counts

None: no emitted code moves.

## 4. Files

| file | what |
|---|---|
| `varka/VarkaRule.java`, `VarkaPatterns.java`, `VarkaRules.java` (new) | a: 3.2, 3.4 |
| `varka/VarkaRuleContext.java` (new) | a: empty but for the rows; b: 3.3 |
| `varka/VarkaRuleProofs.java` (test, new) | a; b: `ranged` |
| `varka/VarkaProofFiles.java` (test) | three lines in `render` |
| `rules_int.smt2`, `rules_planted.smt2`, `rule_congruence.smt2` in `sql/varka/proofs` | generated |
| `sql/varka/proofs/README.md` | three rows of its table |
| `varka/VarkaRulesSuite.java` (test, new) | a, b: section 5 |
| `varka/VarkaRuleDraws.java` (test, new) | b: section 5 |

The generated files are written by `VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly
*VarkaProofFilesSuite'`. `dev/varka_prove.sh --lint` and the nightly take every `.smt2` of the
directory that none of its lists names; add to no list. New classes are annotated for nulls.

## 5. Tests, and what each is for

**`VarkaRulesSuite`**:

- **"a rule has a proof or says why not"** (a): for each of `ALL`, a `Generated` names a committed
  file that holds the five checks this rule's patterns render to, word for word; a `None` has a
  reason of ten words or more. Planted: a rule with an empty reason is refused, and one with another
  rule's file.
- **false rules, in `rules_planted.smt2`** (a), a committed file that the same generator writes, so
  both solvers judge it at every nightly and one at every pull request, and no suite needs a solver:
  *value*, `x - y = y - x`, wrapping, whose check 5 is written `expect sat`; *null*,
  `GuardedRange(x, lo, hi, NULL) = x` without its condition, check 4 `sat`; *decline*, `Add(x, y,
  FAIL) = Add(x, y, WRAP)` without a condition, check 3 `sat`. Their other checks expect what a true
  rule's do. A generator that lost one of the three parts would give `unsat` and fail the file. The
  suite asks for exactly these `expect sat` beyond the checks of point 2. 838b adds a fourth,
  *range*: `Add(x, y, FAIL) = Add(x, y, WRAP)` under the condition on `x.lo`, `x.hi` in place of
  `x.l`, `x.h`, check 3 `sat`.
- **three false rules that other engines shipped or came near to** (a), in the same file:

  | name | false rule | checks that are `sat` | an input that shows it |
  | :--- | :--- | :--- | :--- |
  | *null-safe* | `a = b OR (a IS NULL AND b IS NULL)` is `NullSafeEqual(a, b)` | 4 | `a` 0, `b` null: null, and not false |
  | *lost branch* | `CondIf(p, FALSE, CondIf(q, TRUE, FALSE))` is `CondIf(q, TRUE, FALSE)` | 3 and 5 | 3: `p` declines and the right side does not read it; 5: both true: false, and not true |
  | *moved constant* | `Compare(LT, Add(x, c, FAIL), k)` is `Compare(LT, x, Sub(k, c, WRAP))` | 3 and 5 | 3: `x` the greatest int, `c` 1; 5: `x` 0, `c` 1, `k` the least int, where `k - c` wraps |

  They come from DuckDB (bc32073585), Trino (c11c2588f3a) and the neighbour of DuckDB's c2d13c1dc2.
  The first is right at the top of a filter, where null and false both drop the row, and wrong under
  a `NOT` and in a column. So the suites of this milestone give a condition back as an output. The
  three planted faults above have one operation each; these have a condition above a value, two
  conditions, and a check below a comparison. The suite's list of expected `sat` has them too.

  All seven were written out by hand with every one of their checks 2 to 5 and run by
  `dev/varka_prove.sh --solver both`, together with the rules of `VARKA-840.md` 3.4 and 3.5,
  `VARKA-847.md` 3.5, `VARKA-849.md` 3.2 and `m12/PLAN.md` 2.12. Each check that a plan names as
  `sat` is, and each other one is `unsat`: `66 checks, holds` under Z3 5.1.0 and under cvc5 1.4.1.
- **"a wrapped operand keeps its check"** (b): `context.range` of `a + b`, wrapping, with both
  operands guarded to 0 .. 2e9, is all ints; so is that of its negation. The same sum on the long
  lane has its interval, a long sum of two operands guarded to 0 .. 2^62 is `Unknown`, and a widened
  `a + b` has the int range. Part 839a adds the whole case of 2.6: with `y` guarded to -2e9 alone,
  `add-idle-fail` must not fire on `(a + b) + y`, and at 1.5e9 twice the reference declines.
- **"both sides agree where the check holds"** (b): 2,000 draws a rule. `VarkaRuleDraws` puts a
  small tree in the place of each variable of the rule's left form, so the match is certain; the
  check is asked; where it holds, both sides are evaluated by `VarkaReference` on boundary values of
  the columns, each bound of a guard and the values beside it, each literal that a comparison of the
  tree holds and the two values beside it, nulls included. Rules on comparisons go wrong by one at
  the literal itself (`x >= 5 AND x > 5` is not `x >= 5`). It fails if the check
  held in under 100 draws. This holds `check` to `given`, which the proof cannot see. Planted:
  `guard-null-idle` with the bounds read the wrong way round, and a context without `onIntLane`.

  | variable | drawn from, evenly |
  | :--- | :--- |
  | `v.value`, int or long | a column; one under a `FAIL` or `NULL` guard; a literal; a wrapping sum, difference or negation of two guarded columns; on the long lane also a widened int one |
  | bounds of these guards | small, about 1e9, and about 2e9 (about 2^62 on the long lane) |
  | `v.literal` | a slot of value 0, 1, -1, 7, 365, 2e9, -2e9 or the lane's end |
  | `v.cond` | a comparison of two values, a null test, a boolean column, a constant |
  | a day (a value that a day node or `CIVIL` reads) | a date column under its `CONTRACT` guard; that plus a literal; a bare one |
  | `anyPayload`, the bounds of a guard | half: the range of the child, widened by 0 to 5; half: free |
  | `v.date` (840c adds it) | `SHIFTED_DATE` of a day and a literal or guarded count of months; `CHECKED_DATE`, both modes, of the fields of a day, or of guarded ints 1900 .. 2100, 0 .. 13, 0 .. 32 |

  A rule whose variables stand under a day node draws days for them (`VarkaRuleDraws` reads the kind
  of the parent in the pattern). A new kind of variable is refused until it has a line here.
- **"a range that rests on a guard elsewhere is not used"** (b): `context.range` is `Unknown` for a
  date column plus a literal, for `add_months` over a day moved by a column, and bounded for the
  same date column under its guard. The year of a day past the split's range makes it `Unknown` too.
  It fails if one of 3.3's three refusals is left out.
- **"the literals a check read are known"** (b): after a check over a guard on a literal,
  `readInts()` holds that slot and no other.

`rule_congruence.smt2` gets a `sat` neighbour: a made-up parent that adds its child's data without
looking at its validity must be told apart.

## 6. The measurement

None.

### 6.1 Predictions, registered before the run

1. `rule_congruence.smt2` holds for every kind that has a template: read by eye, each uses data only
   beside its `valid`.
2. The three files take under 3 s together under each solver.
3. `VarkaRulesSuite` runs under 5 s.

## 7. Risks

1. **`given` says more than `check` ensures.** Then a false rule is proved. The draws and the
   owner's review are what stand against it; both forms are short and sit in one line.
2. **`rule_congruence` fails for a kind.** Then no class may be a child of that kind unless its
   members agree on data under nulls. Stop and report: it is a finding for the owner.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 838a | rules as values, and their proofs | about 650 | 836c, 827e | 837 |
| 838b | conditions on ranges, and the draws | about 580 | 838a, 829 | 837 |

Question 6 of `PLAN.md` is about this row. It was answered (a) on 1 January 2027, so 3.1 stands.

### 8.1 Part 838a, the build sheet

- **Title:** `[VARKA-838] Keep a rewrite rule as a value that carries its proof`
- **Branch:** `varka-838a-rules`, from master after 836c, 827e merged. **Builder:** Opus-class.
- **Size:** `VarkaRule` 60, `VarkaPatterns` 140, `VarkaRules` and context 60, proofs 200, suite 170,
  README and plan 20. The `.smt2` files are generated.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'Outcome template(' -- '*VarkaSmtNodes.java'` prints one method.
2. `git grep -n 'int node(int' -- '*varka/egraph/Matches.java'` prints one.

Steps: `VarkaPatterns` with a test that a pattern matches the very rows it was made from; `not-not`;
the generator; regenerate; the planted file; the congruence file; `dev/varka_prove.sh --solver both
rules_int.smt2 rules_planted.smt2 rule_congruence.smt2`, since a pull request's check runs one
solver only; section 9 with the solvers' times.

### 8.2 Part 838b, the build sheet

- **Title:** `[VARKA-838] Let a rule's condition ask where a value lies`
- **Branch:** `varka-838b-conditions`, from master after 838a, 829 merged. **Builder:** Opus-class.
- **Size:** context 110, rules 40, `ranged` 60, draws 170, suite 180, plan 20.

**B0.** `git grep -n 'static Range range(VarkaNodeRows' -- '*VarkaRangeAnalysis.java'` prints one,
and `git grep -n 'static Range onIntLane(' -- '*VarkaRangeAnalysis.java'` one.

Steps: `range` without `onIntLane`, and the test "a wrapped operand keeps its check", which must
fail; `onIntLane`; `ranged` in the generator and the fourth false rule; the two guard rules; the
draws; both solvers; section 9 with the share of draws in which each check held.

## 9. Outcome

Not started.
