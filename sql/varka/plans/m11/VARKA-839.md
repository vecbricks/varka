# VARKA-839: Today's rewrites as rules

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, `VARKA-838.md` (a
rule and its proof), section 3.1 of `VARKA-837.md` (the runner) and the repository's `AGENTS.md`
files. Row M of `PLAN.md`; the table of rewrites is that plan's 2.2. Code was read at `3e7f493d8c8`;
nothing was compiled or run but two solvers on small files. Tests are under `sql/catalyst/src/test`;
`C/` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`.*

Two parts. **839a** states "drop a check that cannot fire" as rules and builds the test of the whole
row: compile with a rewrite switched off, let the rules run, and find in the graph what the compiler
builds with it on. **839b** does the same for days and for conditions moved to the long lane. The
compilers stay as they are.

## 1. Where this came from

`PLAN.md` 2.2 lists twelve rewrites. Each is made once, where its author needed it. If the graph can
make them itself, it can also find them where the compiler did not look. The row shows which can.

## 2. The admission check, done

### 2.1 Which rewrites are rules

A rewrite is a rule if both its forms are nodes, the forms are equal by `VARKA-838.md` 3.1, and the
condition can be read from the kernel.

| rewrite of 2.2 | rule? | why, or why not |
| :--- | :--- | :--- |
| drop a check (`VarkaNodeCompiler:1681`) | yes, part a | |
| a day plus an offset (`VarkaChronoCompiler:569`) | literal offsets, part b | others: 838, 2.4 |
| guard a calendar operand | no | it adds a decline, so the forms are not equal |
| guard a date column | no | the same |
| move a condition (`VarkaConditionCompiler:657`) | to the long lane, part b | |
| the same, by relabelling (`:559`) | to a floating lane | no rule: 3.4 |
| the same, a narrow one to the int lane | no | no second form: `CrossLane` refuses a narrow lane |
| pick the kernel's lane | no | one choice for a whole kernel; row 849 leaves it out |
| balance `AND` and `OR` | no | same cost as a chain; only the depth cap reads it |
| sort `IN` | no | the values are literals, and in the kernel they are slots without an order |
| split a decimal product into words | no | see 2.2 |
| short decimals on the int lane | no | all outputs or none; stays an option (question 13) |
| share the calendar prefix | no | done by rows since 834 |
| group outputs into methods | no | not a node; row 844 |

### 2.2 Two items of `PLAN.md` 3.3 that are not rules here

**A week's truncation as a next-day step.** `trunc(d, 'WEEK')` is compiled straight to
`NextDay(SubDays(d, 7), MONDAY)`. `TruncLevel` (`VarkaVectorIR.java:749`) is `YEAR, MONTH, QUARTER`.
So there is no node for the other form, and nothing to be equal to. A rule from the next-day step to
nothing is no rule. Adding a kind for it would be work for the one form that is never better.

**The lowering of decimal products.** A product is two or three nodes before lowering and 25 or more
after (`VarkaDecimalLowering:175`, which runs in the emitter). There is one lowering, so the graph
would have no choice, and the rows would use up the cap of four times the kernel (`PLAN.md` 3.3).
The one place with two forms is the low word, `WideMul LOW` or a plain `IntArith(MUL, WRAP)`, today
an emit option (`DecimalWideMulLow`). `PLAN.md` 3.6 gives exactly this form to row 849. It stays
there.

### 2.3 Equality of the forms, tried

Under Z3 5.1.0 and cvc5 1.4.1, over `java.smt2`, each under 0.1 s:

- if the sum of the operands' bounds stays in the lane, `x + y` does not overflow: `unsat`;
- `(d + a) + b = d + (a + b)` and its three neighbours with a minus, wrapping, for every int,
  without a condition: `unsat`. Row 840 uses these.

That a comparison of ints is the comparison of the widened ints was not tried: in the proofs'
prelude a widening is the identity, so the check cannot fail. What can be wrong is the reading of
validity and the choice of lane, and the test of 5 is the evidence for those.

### 2.4 What K1 cannot show

The row first asked that the compiler builds K1 and K3 with a rewrite switched off. **K1's shapes do
not come from the compiler**: `VarkaEmitCostCorpus` writes them as trees (2,259 shapes, 2,000 of
them from a grammar), so there is nothing to switch off. K3, the 1,099 rows of `coverage.json`, is
compiled from expressions. So the "off and on" test runs on K3, and on K1 the rules are run and both
forms compared with `VarkaReference` (5). `rows/839.md` says so now.

## 3. The design

### 3.1 The switch

`enum VarkaRewrite { DROP_CHECK, PLAIN_DAY, CONDITION_LANE }`, new, in `varka`. The compile learns
which are off by an argument and never by an option: `VarkaAdmission`
(`varka/VarkaAdmission.java:60`) gets a third component `Set<VarkaRewrite> rewritesOff`, and a
second constructor with today's two arguments and the empty set, so no caller changes. No session
setting fills it. `DeclineSink` keeps it, and `sink.rewrites(VarkaRewrite r)` answers.

With a rewrite off the compiler does this:

- `DROP_CHECK`: `arithOver` keeps the declared mode. `tryNegation` and `longNegationMode` keep the
  guard or the mode. The int negations (`VarkaNodeCompiler:722`, `:731`) and `negationMode`
  (`VarkaIntervalCompiler:481`) stay checked. The guards before the interval products
  (`VarkaIntervalCompiler:433`, `VarkaIntervalCastCompiler:144`) stay.
- `PLAIN_DAY`: `shiftedDay` with a literal offset, and `datediff`, build the checked `IntArith`.
- `CONDITION_LANE`: `onLongLane` first asks for today's answer. Where that is empty (a floating
  condition, `InRanges`), or `cond` is long already or narrow (`CrossLane` refuses a narrow lane),
  it gives that answer. Else it gives `CrossLane(cond, LONG)`, also over a `cond` that is itself a
  `CrossLane` to int.

*A checked product keeps its proof.* With `DROP_CHECK` off `arithOver` still drops the check of a
`MUL`, since otherwise the compiler declines the expression (`VarkaNodeCompiler`, end of
`arithOver`) and there is no kernel to compare. Products of the int and long lane are so an
exception by design: listed, with this reason.

### 3.2 839a: checks that cannot fire

In `VarkaRules`, each for `INT` and `LONG` where the kind has both lanes:

| name | left | right | check |
| :--- | :--- | :--- | :--- |
| `add-idle-fail`, `add-idle-null` | `IntArith(ADD, m, x, y)` | `m` is `WRAP` | the exact sum fits |
| `sub-idle-fail`, `sub-idle-null` | `IntArith(SUB, m, x, y)` | the same | the difference fits |
| `neg-idle-fail`, `abs-idle-fail` | `IntNeg(FAIL, x)` | `IntNeg(WRAP, x)` | `x` over the minimum |

The guards that `tryNegation` and the interval products drop are the rules `guard-null-idle` and
`guard-fail-idle` of row
838. `PLAN.md` 3.3 says that a guard is not equal to its child and stays a node; that holds for a
guard that can act, and the check is that it cannot.

Each check asks `context.range` of its operands' rows, which has gone through `onIntLane`
(`VARKA-838.md` 3.3), and computes with `VarkaValueRange`: the sum or difference must be bounded
and, on the int lane, fit int32; the negated value must be bounded with its low end over the lane's
least value. This is what `operationMagnitude` does (`VarkaRangeAnalysis.java:501`), without its
column bounds. `given` is `ranged x`, `ranged y` and the condition on `x.l`, `x.h`, `y.l`, `y.h`
(838, 3.5). Only valid lanes count: the check of a null lane never declines.

*The case that must stay checked*, a test of this part for `ADD`, `SUB`, `IntNeg` and `abs`, both by
the graph and by `VarkaReference`: an operand that is a wrapping sum of two columns guarded to 0 ..
2e9, and the other guarded to -2e9 alone (2e9 for `SUB`). For `IntNeg` and `abs` the sum is taken at
2e9 and 147483648, where its lane is the least int.

*Known miss*: a sum over a day node (`AddDays(d, k) + n`) is asked as an int, and the analysis knows
days only as days. The operands of `datediff` are asked one by one, so they are known.

A checked `MUL` gets no rule: no kernel holds one, since the compiler refuses it on both lanes.

### 3.3 839b: days

| name | left | right | check |
| :--- | :--- | :--- | :--- |
| `day-plus-literal` | `IntArith(ADD, WRAP, INT, d, k)` | `AddDays(d, k)` | `k` is `v.literal` |
| `day-minus-literal` | `IntArith(SUB, WRAP, INT, d, k)` | `SubDays(d, k)` | the same |
| `day-difference` | `IntArith(SUB, WRAP, INT, e, s)` | `DateDiff(e, s)` | none |

One direction each: it is enough to find today's form, and a day node says nothing that the sum does
not. `v.literal` (`VARKA-838.md` 3.2) asks the class's oldest row. `VarkaSmtNodes` gets three
templates, `jint.add`, `jint.sub` with the validity of both and no decline, in place of three
refusals. They are the nodes' lane arithmetic and nothing about a guard: 838's 3.3 keeps offsets
that are no literal out.

*The checked form disappears in two steps*: with `PLAIN_DAY` off the compiler builds `IntArith(ADD,
FAIL, d, k)`; `add-idle-fail` makes it `WRAP` where the range allows; then `day-plus-literal`.

### 3.4 839b: conditions

The rule moves `CrossLane(c, LONG)` over an int condition one node inward. `W(x)` is `WidenLane(x)`,
`X(c)` is `CrossLane(c, LONG)`:

| name | left | right |
| :--- | :--- | :--- |
| `cross-cross` (one a floating lane) | `X(CrossLane(c, INT))`, `c` floating | `X(c)` |
| `cross-back` | `X(CrossLane(c, INT))`, `c` long | `c` |
| `cross-compare` (one an operator) | `X(Compare(op, a, b))` | `Compare(op, W(a), W(b))` |
| `cross-nseq` | `X(NullSafeEqual(a, b))` | `NullSafeEqual(W(a), W(b))` |
| `cross-is-null`, `cross-is-not-null` | `X(IsNull(a))` | `IsNull(W(a))` |
| `cross-is-null-c`, `cross-is-not-null-c` | `X(IsNull(c))`, `c` a condition | `IsNull(X(c))` |
| `cross-and`, `cross-or`, `cross-not`, `cross-if` | `X(And(c, e))` and so on | `And(X(c), X(e))` |
| `cross-bool-compare` (six), `cross-bool-nseq` | `X(BoolCompare(op, c, e))` | over `X(c)`, `X(e)` |

No condition, no check. `X` of a `BoolColumn` or a `CondConst` is the same leaf with another lane in
its row; a word in a pattern is exact, so there is one rule for each of the three constants, and
`cross-column` binds the ordinal as a word variable (`anyPayload`) and gives it to the right side.
`VarkaSmtNodes` gets templates for `CrossLane` (the child's outcome), `BoolCompare` and
`BoolNullSafeEq`, written from `VarkaReference.boolCompare` (`:526`) and its neighbour, so that
`smt_nodes_check.smt2` compares them with the reference as it does the others.

*`cross-cross` and `cross-back`* are the last arm of `onLongLane`
(`VarkaConditionCompiler.java:717`): it crosses the inner condition straight to the long lane, or
gives it back if it is long.

**A form that gets no rule.** `crossTo` (`VarkaConditionCompiler.java:559`) also reads a tree of
boolean columns and constants on the lane of a floating neighbour, or a floating one's on the int
lane, by relabelling its leaves (`VarkaIntegralCastCompiler.onLane`, `:265`), where a `CrossLane`
over the tree is the other form. That is nine pairs of lanes beside `INT` to `LONG`, about 150 rules
for conditions that read no value. The switch leaves `crossTo` as it is, so the two compiles do not
differ there, and `rewrite_exceptions.tsv` starts with a comment that says so.

**A lane is part of a node, so the graph refuses to unite an int row with a long one**
(`VARKA-836.md` 3.1). Both sides here are long. Rules whose sides have two lanes do
not exist.

### 3.5 What is deliberately unchanged

Every compiler with the empty set; the emitter; all bytes.

### 3.6 Registered op counts

None: no emitted code moves.

## 4. Files

| file | part | what |
|---|---|---|
| `varka/VarkaRewrite.java` (new), `varka/VarkaAdmission.java`, `C/DeclineSink.java` | a | 3.1 |
| `C/VarkaNodeCompiler.java`, `C/VarkaIntervalCompiler.java` | a | `DROP_CHECK` |
| `varka/VarkaRules.java` | a, b | the rules |
| `sql/varka/proofs/rules_int.smt2` | a | regenerated |
| `varka/VarkaRewritesSuite.java` (test, new), `VarkaRuleExceptions.java` (test, new) | a, b | 5 |
| `C/VarkaChronoCompiler.java`, `C/VarkaConditionCompiler.java` | b | the other two switches |
| `varka/VarkaSmtNodes.java`, `VarkaSmtNodesSuite.java` (test) | b | six templates |
| `rules_day.smt2`, `rules_condition.smt2` in `sql/varka/proofs` (new), its `README.md` | b | |

Hand-kept lists: `VarkaSmtNodes.REFUSED` loses an entry for each new template;
`VarkaProofFiles.render` gains two files; `rule_congruence.smt2` and `smt_nodes_check.smt2` change
with the templates and are regenerated by `VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly
*VarkaProofFilesSuite'`.

## 5. Tests, and what each is for

**`VarkaRewritesSuite`**, "off, then the graph, holds on". For each rewrite and each K3 row
(`VarkaCoverageRows.shapes` gives expression and literals):

1. compile it with nothing off, and with the rewrite off. Equal rows: the rewrite does not touch
   this row; count it and go on;
2. load the second kernel's rows by its shape key into a fresh table, and run all of `ALL` with
   `Limits.forKernel` (or 1,000 nodes for a kernel too large);
3. walk the first kernel's rows from its leaves up with `EGraph.lookup`. Each must be found, and
   each output in the class of the same output of the second kernel.

A row that fails must be in `VarkaRuleExceptions` with a reason, and a row listed there that holds
fails too, so the list cannot rot. The suite prints for each rewrite: touched, held, excepted.

*Reasons expected in the list*, by rule and not by row: `day under a sum`: 3.2's known miss; `column
bound`: the on form puts a guard on a date column whose bound it used, and the off form has no such
guard, so the two decline on different batches; `product`: 3.1; `narrow null test`: a null test
reads the narrow column itself (VARKA-619) where the rule reads its widening. The class holds one
method `reason(VarkaRewrite, on, off)` that tells them by the rows and not by a list of names. A row
that fits none is a finding: stop there.

- **"the test can fail"**: with `add-idle-fail` taken out of the list the suite must find rows of
  `DROP_CHECK` that do not hold; and with rules but an untouched kernel exchanged for another row's,
  the outputs must not be found.
- **"every rule is used"**: over K1 and K3 the suite counts the matches that changed the graph, by
  rule, and prints them. A rule of this row with none in either corpus is named in section 9.
- **"both forms compute the same"** on K1: for each shape and each rule that fired in it, both sides
  are read as trees (the matched row, the new row) and compared by `VarkaReference` on boundary
  values and nulls.
- **"no rule moves a guard of a place"**: over K1 and K3, no row made by a rule is `ADD_DAYS` or
  `SUB_DAYS` with an offset that is no literal.
- `VarkaRulesSuite`'s tests cover the new rules by themselves, since they run over `ALL`.

## 6. The measurement

None. The suite's own time is noted in section 9.

### 6.1 Predictions, registered before the run

1. `DROP_CHECK` touches 20 to 80 of the 1,099 rows, `PLAIN_DAY` 5 to 30, `CONDITION_LANE` under 20.
2. Of the touched rows of `PLAIN_DAY` at least half are excepted for the column bound: most day
   arithmetic of the corpus is over a bare date column.
3. No run reaches the node limit.
4. `VarkaRewritesSuite` takes under 60 s. It compiles 1,099 rows four times.

## 7. Risks

1. **Most of `PLAIN_DAY` may be excepted.** That is a true finding about the order of guard and
   rule: the bound is put on after the choice. Row 847's facts and row 848's assumptions are the
   answer; do not make a rule that adds a guard.
2. **`ALL` grows by about 45 rules** by loops over operators and lanes. A search is one walk over
   the rows of the head's kind, so an idle rule costs a look at a `BitSet`. Row 844 measures it.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 839a | the switch, idle checks, the test | about 780 | 834b, 837b, 838b | 843 |
| 839b | days and conditions | about 650 | 839a | 843 |

`PLAN.md` guessed three parts; the decimal products (2.2) were the third. Owner's questions of
`PLAN.md`: none changes this row.

### 8.1 Part 839a, the build sheet

- **Title:** `[VARKA-839] Let rules drop the overflow checks that cannot fire`
- **Branch:** `varka-839a-idle-checks`, from master after 834b, 837b, 838b merged.
- **Builder:** Opus-class. **Size:** switch 90, compilers 60, rules 110, suite 400, exceptions 100,
  plan 20.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'record VarkaAdmission(' -- 'sql/catalyst/src/main'` prints two components.
2. `git grep -n 'cannotOverflow(\|boundedByIntMax(' -- '*VarkaNodeCompiler.java'
   '*VarkaIntervalCompiler.java' '*VarkaIntervalCastCompiler.java' '*VarkaChronoCompiler.java'`:
   compare the call sites with the list of 3.1. Known and no part of it: `arithOver`'s use for a
   `MUL`, and `datediff`'s, which is `PLAIN_DAY`. A new site that drops a check or a guard joins the
   list.
3. `git grep -n 'List<VarkaRule> ALL' -- '*VarkaRules.java'` prints one.

Steps: the switch, with a test that the empty set gives today's rows for all of K3; the suite with
no rule, which must fail for `DROP_CHECK`; the rules; regenerate the proofs; exceptions; section 9.

### 8.2 Part 839b, the build sheet

- **Title:** `[VARKA-839] Let rules plan day arithmetic and move conditions between lanes`
- **Branch:** `varka-839b-days-conditions`, from master after 839a merged.
- **Builder:** Sonnet-class. **Size:** compilers 50, templates 110, rules 230, tests 230, README and
  plan 30.

**B0.** `git grep -n 'static Optional<Cond> onLongLane\|VarkaVectorIR shiftedDay' --
'*Compiler.java'` prints three lines (`onLongLane` has two forms; after 833 they take rows). The
arms of `onLongLane` are those of 3.4's table; another arm gets a rule or a line in the exceptions.
Steps: the templates first, with `VarkaSmtNodesSuite` and the congruence file; days; conditions; the
exceptions; section 9.

## 9. Outcome

Not started.
