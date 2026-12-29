# VARKA-829: Range analysis and operand positions on rows

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3 of
`VARKA-827.md` (the table and its translator) and the repository's `AGENTS.md` files. Row C of
`PLAN.md`; the design is that plan's 3.1. The code was read at `3e7f493d8c8`.*

One part. Two things move from records to rows: the analysis that says which values a day or an int
can take, and the rule that says which operands must stay a plain column or literal. The second
today finds an operand by *which object it is*. With rows, equal operands are one row, so it must
ask by number: "operand 1 of this node".

## 1. Where this came from

`VarkaRangeAnalysis` answers, while an expression is compiled, whether a day stays in the range the
calendar arithmetic is exact for, and whether an int operation can overflow. If the answer rests on
a date column, the column is read through a guard (`guardColumns` puts it in).

`VarkaOperandPosition` names four operands that take only certain nodes: the day count of `AddDays`
and `SubDays`, the month count of `AddMonths`, the weekday of `NextDay` and the level of
`TruncDateDynamic`. A guard may not be put there.

`m10/SCOPE.md` item 135 and `PLAN.md` 3.1 name the trap: a test by object breaks once equal nodes
are one.

## 2. The admission check, done

1. **Who asks.** The milestone's plan lists range analysis among the consumers of the emitter's
   side. It is the compiler's: `VarkaRangeAnalysis.range` is called from `VarkaChronoCompiler.java`
   (`shiftedDay` `:581`, `dayRange` `:634`, `admitCalendar` `:1114`, `admitNextDayOperand` `:1161`,
   `boundColumns` `:1205`) and `VarkaNodeCompiler.java` (`boundedByIntMax` `:1447`, `cannotOverflow`
   `:1479` through `operationMagnitude`, and `:1487`), and `guardColumns` from
   `DeclineSink.guardDayColumns` (`:298`). No emitter class asks.
2. **So this row's table is the compile's**, one a `DeclineSink`, and not the one `Analysis` gets in
   row
   830. The two never meet: the compiler hands records to the emitter until row 833.
3. **Most questions are asked about nodes built only to ask.** `shiftedDay` and `cannotOverflow`
   make a candidate, ask, and often drop it. Its row stays in the table. That is harmless: nothing
   walks the table, and `PLAN.md` 3.3 counts reachable rows only.
4. **The answers must not be remembered by row.** `range` reports each date column it rests on to a
   callback (`IntConsumer columns`), and the callbacks' order becomes the order of the input bounds.
   A remembered answer would skip the callback. Today nothing is remembered either.
5. **Restricted operands.** `VarkaNodeProps.restricted` is a list of `Restricted(position, operand,
   name)` where `operand` is the child record. Five types make one: `AddDays`, `SubDays`, `NextDay`
   (`VarkaDateNodes.java:107`, `:128`, `:247`), `AddMonths` and `TruncDateDynamic`
   (`VarkaChronoNodes.java:70`, `:302`), always for operand 1. It is read by
   `VarkaRangeAnalysis.restricted` (by object, `:597`), by `Analysis.analyze` (`:1904`) and by one
   test of `VarkaCoverageSuite` (`:3097`).
6. **The same column in both places** is not reachable from SQL. A restricted operand is a count, a
   weekday or a level, an int or a derived column, and the free operand beside it is a date. Two
   input slots, never one. In IR built by hand it is: `new AddDays(c, c)`. Today, if both are one
   object, both stay bare; if they are two equal objects, the first is guarded. By number, the first
   is guarded always.

## 3. The design

### 3.1 The mechanism

**`DeclineSink` gets the table**: a field `VarkaNodeRows rows`, made in its constructor, and
`VarkaNodeRows rows()`. Every compiler method that asks a range already has the sink, but for
`rearm` and the `dayRange` it calls, which get it as a parameter. `EntryPass`, `fitsAlone` and
`predicateOnce` use `sink.rows()` as their table (row 828 gave each a `VarkaNodeRows`; that field
goes). `fitsAlone` has a sink of its own, and so a table of its own.

**`VarkaRangeAnalysis`** keeps its names and its switch, over rows:

```java
static Range range(VarkaNodeRows rows, int row, Kind kind, GuardPolicy policy,
    Literals literals, IntConsumer columns);
static OptionalLong magnitude(VarkaNodeRows rows, int row, ...);
static OptionalLong operationMagnitude(VarkaNodeRows rows, int row, Literals literals,
    IntConsumer columns);
static int guardColumns(VarkaNodeRows rows, int row, Set<Integer> slots, Set<Integer> unguarded);
```

The record patterns of the switch become cases of `VarkaNodeKind`, with no `default`, in the same
order, each asking children in the same order (2.4). `n.lane()` is `t.lane(row)`; fields are read
through `VarkaNodes`. `rows.record(row)` appears in the text of the one refusal ("an integer range
of a division").

A caller passes `sink.rows().row(node)`. A node whose children are loaded costs one lookup.

**`guardColumns`** walks rows with a memo by row (`int[]`, filled with -1). It asks for each operand
number `i` whether operand `i` is restricted, and only then what the child is. A changed node is a
new row with the same kind, lane and payload over other children: `NodeTable.addLike(int row, int[]
children)`, a new method of six lines, which row 836's port needs too. `guardDayColumns` returns
`rows.record(result)`, so the record's constructor still checks what was built.

**`Restricted(VarkaOperandPosition position, int operand, String name)`**. The five records and
their five cases of `VarkaNodeFacts` give 1. `Analysis.analyze` and the coverage suite read the
operand as `VarkaVectorIR.childrenOf(node)[r.operand()]`; row 830 replaces the first.

`VarkaOperandPosition.admits(node)` stays for the compilers' own question about an operand they are
about to use, and gets a twin `admits(VarkaNodeRows rows, int row)` for row 830.

### 3.2 What is deliberately unchanged

What is asked, when, and of which literals. The order of the callbacks. That the compilers build
records: they ask by loading. The emitter's own checks of operands.

### 3.3 Registered op counts

None: no emitted code moves.

## 4. Files

| file | what |
|---|---|
| `varka/VarkaRangeAnalysis.java` | 3.1 |
| `varka/VarkaOperandPosition.java`, `VarkaNodeFacts.java` | the operand by number |
| `varka/VarkaDateNodes.java`, `VarkaChronoNodes.java` | the five lists |
| `varka/egraph/NodeTable.java` | `addLike` |
| `varka/Analysis.java` | one loop of `analyze` |
| `DeclineSink.java` | the table |
| `VarkaChronoCompiler.java`, `VarkaNodeCompiler.java`, `VarkaExpressionCompiler.java` | the calls |
| `VarkaRanges.java` (test, new) | today's signatures over records, for the tests that ask |
| the tests of section 5 | |

Hand-kept lists: none. `VarkaProofFiles` names methods of `VarkaRangeAnalysis` in the proof files it
writes: its names do not change, only its calls.

## 5. Tests, and what each is for

- **"a column in a restricted and in a free position"** (`VarkaRangeAnalysisSuite`), the milestone's
  done when. `AddDays(c, c)` with `c` one object, and with two equal ones: both give
  `AddDays(GuardedRange(c), c)`, and `c`'s slot is in `unguarded`, so the evaluator keeps its check.
  The first half fails today.
- **"every restricted operand is named by its number"**: over the examples of
  `VarkaReproductionSuite`, the number is less than the child count, and `position.admits` is asked
  of exactly that child. It fails if a list names the free operand.
- **"the columns come in the same order"**: for `greatest(d3, least(d1, d2))` and for a shared
  subtree met twice, the callback sees the slots in the order written in the test, repeats included.
  It fails if answers are remembered by row.
- **"a guard under a shared node is placed once"**: a subtree with two parents is one row before and
  one after.
- **`NodeTableSuite`**: `addLike` keeps the payload and side entry, and gives back an existing row.
- `VarkaRangeAnalysisSuite`, `VarkaRangeRulesSuite`, `VarkaTimestampNtzMonthSuite`, the proofs
  (`VarkaProofFiles`) and the fuzz suite's check that a computed value lies in its range run as they
  are, through `VarkaRanges`. The proof files they write must not move.
- The coverage suite's walk over restricted positions (2.5).

What stays byte for byte: `emitted_bytes.json`, `coverage.json`, `width_audit.json`,
`operator_census.json` and `emit_cost_audit.json` (all in `sql/varka/`), the shape hashes
(`VarkaShapeCacheSuite` pins two), the reproduction texts (`VarkaReproductionSuite`), and
`sql/varka/egraph/class_digests.tsv` of row 827. A wrong range shows in `coverage.json` (an
expression declines, or stops declining), a lost guard in `emitted_bytes.json`.

## 6. The measurement

The compile of an expression gains a load of each candidate and loses nothing yet. One pair run,
against the merge base (a blank `base`):

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f pair=true \
      -f rounds=5 -f class=VarkaCompileBenchmark

**Rule.** No slower than the A/A difference of row 845, or up to 5% in a calendar case: section 9
then names it, and row 833 removes the loads. Over 5%: look at `VarkaNodeRows.row` for the nodes
whose children are known (one identity lookup a child and one `find`), and mend that before merging.

### 6.1 Predictions, registered before the run

1. No committed file moves, `unguarded` lists included.
2. The calendar case of the compile benchmark is 2% to 5% slower, the others within the noise.
3. No test but the first of section 5 sees the change from object to number.

## 7. Risks

1. **A bound noted twice or in another order** changes `inputBounds` of the compiled projection,
   which no hash sees. The third test of section 5 is for it, and `VarkaExpressionCompilerSuite`
   compares the bounds of several projections.
2. **A question asked of a node the builder refuses.** The record's constructor has refused it
   before.
3. **Milestone 9's and 10's new questions.** The build sheet looks for them.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 829 | one pull request | about 750 | 827e | 828, 845b |

It may be built before row 828. Then `EntryPass` and `predicateOnce` keep their `Interner`,
`sink.rows()` is used for ranges alone, and row 828 takes it for interning. The second of the two to
merge does what 3.1 says of `sink.rows()`.

Owner's questions of `PLAN.md`: question 5 (records stay in the tests) keeps `VarkaRanges`. If they
go, those tests build rows, which is row 833's work and not this row's. The others change nothing
here.

### 8.1 The build sheet

- **Title:** `[VARKA-829] Ask for ranges and operand positions by row and number`
- **Branch:** `varka-829-ranges-on-rows`, from master after 827e merged. **Builder:** Sonnet-class.
- **Size:** range analysis 330, positions 60, callers 90, tests 230, plan 20.

**B0.** Structure (any other answer: stop and report):

1. `git grep -c 'r.operand() == child' -- '*VarkaRangeAnalysis.java'` prints 1.
2. `git grep -ln 'VarkaRangeAnalysis\.' -- 'sql/catalyst/src/main'` names `DeclineSink`, the chrono
   and the node compiler, and files that only mention it in comments. A compiler of milestone 9 or
   10 that asks too is moved like the others. **An emitter class that asks** changes 2.2: stop and
   report.
3. `git grep -n 'new VarkaOperandPosition.Restricted(' -- 'sql/catalyst/src/main'` prints the five
   of 2.5. New ones get their operand's number, which must not be assumed to be 1.

Steps:

1. `addLike`; `Restricted` by number, with `restricted(node, child)` of today still by object behind
   it.
2. The first test of section 5, marked with what it gives today.
3. The table in `DeclineSink`; `VarkaRangeAnalysis` over rows; `VarkaRanges`.
4. `guardColumns` by number; the first test now as section 5 says.
5. The callers.
6. The pair run; section 9.

## 9. Outcome

Not started.
