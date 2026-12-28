# VARKA-834: `Civil(d)`, its readers and its inverse

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3 of
`VARKA-827.md` (the table) and the repository's `AGENTS.md` files. Row H of `PLAN.md`; the design is
that plan's 3.2 and item 174 of `m10/SCOPE.md`. The code was read at `3e7f493d8c8`; nothing was
compiled or run. Rows 830 to 833 rewrite this code over rows before this one starts: the lines cited
are of the records' code, the names and the behaviour are what counts.*

Two parts. **834a** gives the split of a day into its calendar fields a row, `Civil(d)`, that
`year(d)` and the nine nodes like it read. **834b** does the same for the way back, which
`add_months` and `make_date` share. The emitter then finds a shared split by its row and not by a
key of its own. No emitted byte changes.

## 1. Where this came from

`year(d)` and `month(d)` share about thirty vector operations, the split of a day number into era,
century, year of the century, day of the year and month. The IR does not say so: they are two nodes
over `d`, and the emitter finds the sharing by itself (`Slots.FragmentKey`, `Slots.java:2017`). An
e-graph can only work with what is in the table. The rule this is for is row 840's:
`year(add_months(d, k))` splits a day, shifts the month, makes a day number, and splits that again.

## 2. The admission check, done

Read from the tree. `X:n` is line `n` of `X.java` in the package `varka`.

1. **Ten kinds split a day.** The nine of `Chrono` (`Year`, `Month`, `DayOfMonth`, `Quarter`,
   `DayOfYear`, `LastDay`, `TruncDate`, `TruncDateDynamic`, `WeekOfYear`) and `AddMonths`. In all
   the date is child 0. `emitChronoPrefixOnce` (`VarkaChronoLowering.java:442`) leaves six vectors
   in locals `t[0..5]`: the day number, era, day of the year, century, year of the century, March
   month.
2. **What each reads** is stated in two switches: `prefixReads` (`:1859`) for the first five vectors
   and `tailReadsMarchMonth` (`:1897`) for the month. `last_day` and the subtracting `trunc` read
   the day number too, which is one of the six.
3. **Three callers of `emitDaysFromCivil`** (`:1050`): `emitMakeDate` (`:181`), `emitAddMonths`
   (`:1026`), and `trunc` under the option `truncDate=RECOMPOSE` (`:1304`), which is not the
   default. **`last_day` is not one**: it is the day number plus the month's length minus the day of
   the month (`:1445`). `PLAN.md` 3.2 and item 174 name it among them; that is a slip.
4. **The key has two parts**: the date, and in a masked body the owner of the node's validity word.
   So `add_months(d, m)` with a column `m`, whose word is its own, does not share the split with
   `month(d)` there: the body does the split twice, in two sets of locals. The comment at
   `Slots.java:1996` to `:2015` knows it and says that sharing would be right but would change
   bytes. `VarkaUnreadLocalsSuite` ("a date decomposed in two fragments of a group that stores its
   prefix") pins the case.
5. **What today counts by record**, one node a calendar function: the depth of a chain, the
   operations under `MAX_FUSED_NODES`, the line number and the place in `topoOrder`, uses, words,
   weight (29 for the split plus a tail) and one price feature by the record's name, such as `Year`
   or `MakeDate/ansi`.
6. **The order of the prices**: at a calendar node the node's feature, the split's, the month
   step's, then the nodes under the date (`VarkaLoopEmitter.java:1966` to `:2006`).
7. **The inverse works on values that are no nodes.** `add_months` computes the new year, the new
   month and the day clamped to its length; `make_date` clamps the month and checks the date. All
   sit in locals between the guard and `emitDaysFromCivil`.

## 3. The design

### 3.1 Rows without facts of their own

`VarkaNodeKind` gets `hasFacts()`. It is false for six new kinds. The first three stand for several
vectors at once, the others name one of the results of a row above them:

| kind | children | its results | part |
| :--- | :--- | :--- | :--- |
| `CIVIL` | a day | the six vectors of 2.1 | a |
| `SHIFTED_DATE` | `CIVIL`, a count of months | year, month, day, clamped | b |
| `CHECKED_DATE` | year, month, day; payload `failOnError` | year, month, day, clamped | b |
| `YEAR_PART`, `MONTH_PART`, `DAY_PART` | one of the two above | that one result | b |

Such a row has **no facts of its own**: no line number, no place in `topoOrder`, no depth, no
operation counted, no weight, no price, no word, no slot. Its reader carries them, as the record
does today. That is what keeps the bytes.

**Who may read one.** The builder refuses any other parent: `CIVIL` under the ten kinds of 2.1
(`SHIFTED_DATE` in place of `ADD_MONTHS` from part b on), the two dates under the three parts, and
the parts under `DAY_FROM_CIVIL`, each in its place and all three of one row. And it refuses such a
row as an output.

**One method keeps every walk as it was.** `VarkaNodeFacts.operands(NodeTable t, int row)` gives the
children, and in place of a child without facts *that child's* operands. A row without facts is
opened once, however many children lead to it. So for `YEAR(CIVIL(d))` it gives `d`, and for an
`add_months` (3.3), whose three parts lead to one `SHIFTED_DATE(CIVIL(d), k)`, it gives `d, k`: what
`childrenOf` gives for the record, in its order. Every walk that asks for a node's children asks
`operands` instead: the analysis, words and uses, plan, budget, grouping, ranges, text. Operand
numbers of row 829 (`Restricted`) and the skipped edge "0" of row 831 mean operands and stay right.
A rewrite that replaces operands calls `withOperands(rows, row, int[] operands)`, which rebuilds the
rows between.

`VarkaRowText` prints a reader over `operands`, so the text is the old one, `(year col:0)`, and with
it the shape's hash. The key of row 828 copies all rows and stays exact.

**Records do not change.** `VarkaNodeBuilder.year(int days)` makes both rows, so the compilers and
`VarkaRecordRows.row` call what they called; `record` of a reader makes the one record, and of a row
without facts it throws.

### 3.2 834a: `Civil(d)` in the emitter

`VarkaNodes.civilOf(t, row)` answers the `CIVIL` row a kind reads, or `NONE`. It replaces `isChrono`
and `chronoChild`, and its switch has no `default`.

- **`Slots`.** `chronoPrefixTmp`, `fragmentReads`, `emittedFragments`, `FragmentKind` and
  `FragmentKey` go. In their place a `CIVIL` row has a short list of *runs*:

```java
/** One computation of a split in this body: where its vectors are, and who reads which. */
static final class CivilRun {
  final int civil;                  // the row
  final @Nullable Object word;      // masked body: whose validity its readers have
  final int[] locals;               // t[0..7]
  int reads;                        // of the lane group being emitted
  boolean emitted;                  // in the lane group being emitted
}
```

  `runOf(int reader)` gives the run a reader uses. In a dense body a `CIVIL` row has one run. In a
  masked body it has one for each word among its readers, as 2.4 describes, and the test is today's:
  same row, same live word owner. With `shareChronoPrefix` off each reader has its own. `reads` and
  `emitted` are cleared where `fragmentReads` and `emittedFragments` were. Locals are given at the
  first reader, where they were given.
- **What is needed is computed from the readers**: `reads` is the union of `prefixReads` and the
  month over the readers in the group. The month step is left out when no reader wants it. The
  options `shareChronoPrefix`, `materializeChronoPrefix` and `elideChronoMonth` stay, and
  `elideUnreadLocals`.
- **Between groups.** `Analysis.materialized` is by `CIVIL` row; so are `GroupOps.prefixes`,
  `earlier` and the months of `Tally`. The block of 2.6 stays at the reader, in its order, and the
  walk goes on with `operands`.
- **Weight.** A reader keeps the whole weight, 29 and its tail, and its price feature; the split's
  price is added once a group, as today. `CIVIL` itself has weight 0 and no feature. Row 842's table
  of times is another table and may price `CIVIL` by itself.

*Why the ten kinds stay, and there is not one reader with the field in its payload*, as `PLAN.md`
3.2 puts it: weights and prices are kept per kind (the row's own "done when"), and `last_day` or
`trunc` is no field but a computation over several. The kind's number names the result.

### 3.3 834b: the way back

- The kind `DAY_FROM_CIVIL` has three children, a year, a month and a day, as `PLAN.md` 3.2 has it.
  The record `AddMonths(d, k)` is, with `s` for the row `SHIFTED_DATE(CIVIL(d), k)`,

      DAY_FROM_CIVIL(YEAR_PART(s), MONTH_PART(s), DAY_PART(s))

  and `MakeDate(y, m, d)` is the same over `CHECKED_DATE(y, m, d)`. The kinds `ADD_MONTHS` and
  `MAKE_DATE` go; their numbers are not used again.
- **Two designs were judged.** The other gives `DAY_FROM_CIVIL` one child, `s` itself. It has three
  rows less a date and no kinds of parts. Both leave the bytes alone, because `operands` closes over
  either form and the date is still emitted as one unit. They differ in what comes next. With one
  child the rule of row 840 has to look through `s`, whose three results are not the six vectors of
  a `CIVIL`, so `Civil(DayFromCivil(c)) = c` is not true as written, and row 840 would have to add
  the parts itself. With three children the rules are plain, and one a field:

      YEAR(CIVIL(DAY_FROM_CIVIL(y, m, d)))         = y
      MONTH(CIVIL(DAY_FROM_CIVIL(y, m, d)))        = m
      DAY_OF_MONTH(CIVIL(DAY_FROM_CIVIL(y, m, d))) = d

  They hold for any valid date in the calendar's range, and not for two kinds only, which row 849
  needs for a date as its fields. **So three children**, for three small rows a date in kernels that
  make dates.
- **The guard stays on the date row.** The refusal of a month count, the check of a date and the
  null of a wrong one belong to `SHIFTED_DATE` and `CHECKED_DATE`. A part reads that row, so whoever
  reads a part has the check too. In this row the emission raises it where it does now.
- **What is left for row 840**: the parts get facts there, that is a weight, a price, a range and
  the validity word of the date row; and an emission by themselves, by cutting `emitAddMonths` and
  `emitMakeDate` before their call of `emitDaysFromCivil`, where year, month and clamped day lie in
  locals. The builder's rule, three parts of one row, is loosened there too.
- Facts are the record's: `VarkaNodeFacts.props` of a `DAY_FROM_CIVIL` asks the kind of its date row
  and gives `AddMonths`' or `MakeDate`'s weight, feature, restricted operand and refusals. So does
  each `switch` over kinds, in one case with two answers.
- `emitAddMonths` and `emitMakeDate` stay whole and are called for `DAY_FROM_CIVIL`. The locals of
  both rows are the reader's, as now. `emitDaysFromCivil` stays the one helper.
- `trunc` with `RECOMPOSE` calls the helper inside its own lowering, as today. It is an option's
  form of one node, and row 849 makes such forms members of a class.

### 3.4 What is deliberately unchanged

The second split in a masked body (2.4). Every record, text, hash, weight and price.

### 3.5 Registered op counts

None: no emitted code moves.

## 4. Files

| file | part | what |
|---|---|---|
| `varka/VarkaNodeKind.java`, `VarkaNodeBuilder.java` | a, b | kinds, parents |
| `varka/VarkaNodes.java` | a | `civilOf` |
| `varka/VarkaNodeFacts.java` | a, b | `operands`, `withOperands`, facts |
| `varka/VarkaRowText.java`, `VarkaRangeAnalysis.java` | a, b | over `operands` |
| `varka/Analysis.java`, `VarkaKernelPlan.java`, `VarkaEmitBudget.java` | a, b | the same |
| `varka/VarkaLoopEmitter.java`, `VarkaEmitCost.java` | a | the grouping by `CIVIL` row |
| `varka/Slots.java`, `VarkaBodyEmitter.java` | a | runs |
| `varka/VarkaChronoLowering.java`, `VarkaVectorWalk.java` | a, b | |
| `VarkaChronoCompiler.java` | a, b | `rearm`, over `operands` |
| `VarkaRecordRows.java`, `VarkaNodeKindSuite` (test) | a, b | several rows a record |

Hand-kept lists: `VarkaNodeKindSuite` ties kinds to records one to one; it gets the list of kinds
without a record and the two records without a kind. `VarkaEmitCostTable`'s names are features, not
kinds: they stay. `ADDING_AN_EXPRESSION.md`, "What a port touches": a node over a date's fields
reads `CIVIL`, one sentence.

## 5. Tests, and what each is for

**What stays byte for byte**: `emitted_bytes.json`, `coverage.json`, `width_audit.json`,
`operator_census.json`, `emit_cost_audit.json` (all in `sql/varka/`), the shape hashes, the
reproduction texts and `class_digests.tsv` with its arms. The last must still be there: row 833
leaves it, and row 835 deletes it. **Numbers in suites** that rows 830 to 832 took from the old code
(texts of refusals, groups, tallies, weights) stay too. They are taken over the nodes of
`topoOrder`, which has no `CIVIL`. A suite that goes over all rows of a table is changed to go over
`topoOrder`, and never by new numbers.

| mistake | caught by |
| :--- | :--- |
| a row without facts gets a line, or shifts the lines after it | `class_digests.tsv` only |
| it counts in the depth of a chain | `coverage.json` near the cap; test 2 |
| it counts as an operation | the arm `methodByteBudget=0` of the digests |
| a month step kept, or lost | `emitted_bytes.json`; `VarkaEmitterChronoSuite` |
| the two runs of a masked body become one | `VarkaUnreadLocalsSuite`; the digests |
| the split's price added elsewhere in the order | row 831's test of tallies, bit for bit |
| sharing off, materializing off, `RECOMPOSE` | the digests' arms |

New:

1. **"one split, one row"** (a), `VarkaNodeRowsSuite`: `year(d)`, `month(d)` and `last_day(d)`
   loaded together have one `CIVIL`; over two dates two. It fails if a reader's builder makes the
   split by itself.
2. **"a split adds no depth"** (a), `VarkaEmitterBudgetSuite`: a calendar function under a chain
   exactly at the cap is still admitted, and one deeper refused, for each of the ten kinds.
3. **"only a reader may read it"** (a, b), `VarkaNodeBuilderSuite`: for every kind and child
   position the builder refuses a row without facts, but for the pairs of 3.1; and refuses it as an
   output. The test walks all kinds, so a kind added later is asked.
4. **"operands are the record's children"** (a, b), `VarkaNodeFactsSuite`: for every example and
   every node of K1 and K3, `operands(row(n))` are the rows of `childrenOf(n)`, in order. This is
   the test the whole design rests on. And `withOperands` with the same operands gives the same row.
5. **"the emitter walks operands"** (a): the suite over the emitter's sources refuses a direct
   `child(` or `arity(` outside `VarkaNodes`, `VarkaNodeFacts`, `VarkaRowText`, `VarkaShapeKey` and
   the builder. It fails when a walk would meet a row without facts.
6. **"what the rule will read"** (b), `VarkaNodeRowsSuite`: `year(add_months(d, k))` and
   `year(make_date(y, m, d))` hold `CIVIL(DAY_FROM_CIVIL(y, m, d))` with `y`, `m` and `d` the three
   parts of one row, and that row the one a second loading of the date gives. So row 840's rules
   have their pattern.

## 6. The measurement

One pair run a part of `VarkaEmissionBenchmark` and `VarkaCompileBenchmark` against the merge base,
as in `VARKA-831.md` section 6. **Rule**: no case slower by more than 3% and by more than the width
of row 845's A/A run. A calendar case that is slower: `operands` makes an array a call; give it the
table's own children where all have facts.

### 6.1 Predictions, registered before the run

1. No committed file moves.
2. The calendar cases are within 2% either way; kernels without a date do not change.
3. `CIVIL` rows add 5% to 10% to the rows of the coverage table's calendar kernels.

## 7. Risks

1. **A walk that still asks `child`** meets a row with no facts. Test 5 finds it in the source, and
   `Analysis` answers a question about such a row with an exception, not with 0.
2. **`G2` read to the letter.** 3.2 keeps, in a masked body, the word beside the row. See the
   question below.
3. **Rows 838 to 840 meet two kinds of child.** A pattern variable over a `CIVIL` may stand only
   under readers; `PLAN.md` 3.2 has the builder check that when a rule is registered.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 834a | `Civil(d)` and its readers | about 900 | 833m | 836 to 838 |
| 834b | the way back | about 730 | 834a | the same, 842 |

`PLAN.md` lets this row start after row 832. It waits for 833m as well: until then the compilers and
the key still make records, and each place that turns a row back would have to know the new rows.

**A question for the owner, new with this plan; (a) is built unless the owner says otherwise.** Goal
G2 says that the emitter has no key of its own for the calendar prefix. With today's bytes a masked
body needs two runs of one split where the readers' nulls differ (2.4). (a) *Recommended*: count G2
as met with the row and, in masked bodies, the word beside it; sharing across words is a row of its
own, measured, since it makes kernels smaller and changes bytes. (b) Drop the word here: simpler
code, but `emitted_bytes.json` moves, and part 2 loses its proof by equal bytes. The questions of
`PLAN.md` change nothing here.

### 8.1 Part 834a, the build sheet

- **Title:** `[VARKA-834] Make the split of a date into its fields a node`
- **Branch:** `varka-834a-civil`, from master after 833m merged. **Builder:** Opus-class.
- **Size:** kinds, builder, facts 170, walks 220, slots and lowering 260, grouping 60, tests 180,
  plan 20.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'chronoChild(\|isChrono(' -- 'sql/catalyst/src/main'`: each use is in 3.2. The
   switch of `chronoChild` has the ten kinds, and what milestones 9 and 10 added; for each of those
   the date is child 0.
2. `git grep -nE '[.](child|arity)[(]' -- '*/main/*codegen/varka/*.java'` lists the walks to turn. A
   turned line counts twice. Over 150 lines, step 1 is a pull request of its own, `[VARKA-834] Walk
   a node's operands through one method`, since it is green alone, and `CIVIL` follows it.
3. `git ls-files 'sql/varka/egraph/class_digests.tsv'` prints the file, and its `arm/` lines are
   there.
4. `git grep -n 'liveWordOwners =' -- '*/main/*varka/Slots.java'` shows that the field is set before
   the first use of the key in every body (one assignment today): so planning and emission see one
   word a reader.

Steps:

1. `operands` and `withOperands`, equal to the children for now; every walk of step 2 of B0 over
   them; tests 4 and 5. No kind is new yet, so all is green.
2. `CIVIL`, `hasFacts`, the builder; the text; `VarkaRecordRows`; tests 1 and 3.
3. `civilOf`; the analysis and the grouping; then the runs in `Slots` and the lowering. Test 2.
4. The pair runs; section 9.

### 8.2 Part 834b, the build sheet

- **Title:** `[VARKA-834] Make the way back from a date's fields a node`
- **Branch:** `varka-834b-day-from-civil`, from master after 834a merged. **Builder:** Opus-class.
- **Size:** kinds, builder, facts 240, switches 130, lowering 100, tests 240, plan 20.

**B0.** `git grep -n 'emitDaysFromCivil(' -- '*/main/*VarkaChronoLowering.java'` shows the method
and its callers, today the three of 2.3. Another caller is a node milestone 9 or 10 added: if it
makes a day of a year, a month and a day, it becomes a third kind beside `SHIFTED_DATE`; say so in
section 9. `git grep -n 'ADD_MONTHS\|MAKE_DATE' -- 'sql/catalyst/src/main'` lists the switches.

Steps: the kinds and the builder; facts and text; the switches; the lowering; tests 3, 4 and 6; the
pair runs; section 9; `PLAN.md` says what is met of G2.

## 9. Outcome

Not started.
