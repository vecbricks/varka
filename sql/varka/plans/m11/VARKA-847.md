# VARKA-847: Facts on classes: ranges, nulls, what a value reads

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, sections 3.1 and 3.3
of `VARKA-836.md` (the graph), 3.1 and 3.3 of `VARKA-838.md` (equality, conditions), 3.2 of
`VARKA-841.md` (the kept results) and the repository's `AGENTS.md` files. Row U of `PLAN.md`; the
design is that plan's 3.5. Code was read at `f455fddc143`, jegg at `2e13186` (read only: `git -C
<jegg> show 2e13186:<path>`). Nothing was compiled; two solvers and one script were run.*

The row starts only if the gate (row 846) said yes. Three parts. **847a** lets the graph keep a fact
a class, whatever it says. **847b** gives each class of the
graph a range that gets tighter as forms are found equal, and lets the fuzzers hold every range to
real values. **847c** adds which inputs a class reads and when it is null, and a cost that reads
them.

**On a no** the row is withdrawn. One thing in it is worth having without a graph: the class
`LaneRange` of 3.1, which makes it impossible to confuse the two kinds of range.

## 1. Where this came from

`PLAN.md` 3.5 and goal G6; item 85 of `m10/SCOPE.md`, step 3. `VARKA-836.md` 3.3 names the three
places in the graph and leaves them empty.

## 2. The admission check, done

1. **There are two kinds of range, and only one can belong to a class.** `VarkaRangeAnalysis.range`
   gives the interval of the *exact number* a row computes. Past int32 the lane has wrapped and
   holds another number (`VARKA-838.md` 2.6: with the wrong kind a check is lost at `a = b = 1.5e9`,
   and an answer is wrong). Two equal forms hold the same lane value, but not the same exact number.
   So a class has a range of the **lane's value**, and the exact interval is a step inside the work
   on one row.
2. **Today's answer depends on who asks.** `range` takes a `Kind`, `DAY` or `INT`
   (`VarkaRangeAnalysis.java:166`), and each knows nodes the other does not. Both answers are true
   of the value where both are known, so a fact is their intersection. That also ends the known miss
   of `VARKA-839.md` 3.2, a sum over a day node.
3. **Ranges in a graph can go on for ever.** If a class holds both `x` and a form `f(x)` over
   itself, a remade range can shrink by one in each round, up to 2^64 times. jegg asks its caller
   for a join that ends. Here a count ends it (3.2).
4. **An eager fact reads every literal, and that would empty the map of row 841.** That row keeps a
   result by the literal values that a condition read. A fact is made for every row, so with facts
   each literal of a kernel would count as read, and a query whose literal changes would pay for the
   graph each time. So a fact carries the slots it came from, and they count as read when somebody
   asks for the fact (3.3).
5. **What is known of a column.** Three sources, all true for every batch a kernel sees:
   - `CompiledVarkaProjection.inputBounds`: the runner checks these over the live rows before the
     kernel runs (`VarkaKernelRunner.fill`) and declines the batch otherwise;
   - a `TIME` column: nanoseconds of a day, 0 to 86,399,999,999,999. `ConstDivide` trusts this
     already, by its `dividendBound`, and rows do not say that a column is a `TIME`;
   - a guard inside the kernel. The class of `GuardedRange(column)` has the guard's range. The class
     of the bare column has none.

   **`CONTRACT` is not among them**: it is an obligation of a consumer and no truth (838, 2.3).
   Nor is the precision of a `DecimalColumn`: on the long lane its load checks the high word only.
6. **No rule needs jegg's `modify`**, the hook that adds nodes when a fact is known. Its use is
   constant folding, and a folded value would need a literal slot that the compile's table does not
   have. Without it a fact never changes the graph's structure, and facts can be settled after it.
7. **The offset of `PLAN.md` 3.5 needs no fact.** "This class is that class plus a constant" is a
   row of the graph, `IntArith(ADD, WRAP, x, k)`; since row 840 every chain of literal shifts has
   such a row. A fact is for what cannot be written as a row. Of the three cases named there:
   - *the Thursday shift* is no constant: it moves a day by -3 to 3, depending on the weekday;
   - *a frame of reference* is the row `base + narrow`, row 850;
   - *`datediff(date_add(d, k), d)`* is a pattern. Its result must be null where `d` is, and that
     can be written with nodes of today: `IfElse(IsNotNull(d), k, NullValue)`. **It is not worth
     building**: none of the 1,099 expressions of `coverage.json` has a `datediff` over a shifted
     day (counted by a script), and it would save one addition and pay for a choice by mask. 847c
     has the count over real queries that could change this.
8. **No emitted code depends on the range of a child today.** `ConstDivide` emits the same for every
   bound; the bound is left out of its text on purpose. So "a division costs less when its dividend
   is small" is true only of *another form*, and row 849 adds that form with the range as its
   condition. What does depend on a fact is a row that is the same for every row of the batch: the
   JIT can take it out of the loop. That is the case jegg's issue #122 names, and 3.5 has it.
9. `Extractor.Prices.of(int row)` (`VARKA-843.md` 3.1) needs no change: the object that implements
   it holds the graph and the facts.

## 3. The design

### 3.1 847b: `LaneRange`

In `varka`:

```java
/** The least and greatest value a lane can hold where the row is valid and nothing declined. */
record LaneRange(long lo, long hi) {
  static LaneRange full(int lane);               // the lane's ends
  /** What the lane holds if the exact number lies in exact. The only way from one to the other. */
  static LaneRange of(VarkaValueRange.Range exact, int lane);
  LaneRange meet(LaneRange other);               // both hold
  boolean isEmpty();                             // lo > hi
  VarkaValueRange.Range exact();                 // for arithmetic on it
}
```

`of` is `onIntLane` (`VarkaRangeAnalysis.java:489`) on the int lane; on the long lane `UNKNOWN`
gives the lane's ends. `exact()` is allowed because the lane's value is a number. The record's
constructor is private in effect: a test greps that nothing outside the class calls it.

**An empty range is no contradiction.** It says that the class is never valid, or always declines:
a guard to 0 .. 10 under one to 20 .. 30. So no union is ever refused for a fact, unlike in jegg. A
condition answers false for an empty range.

### 3.2 847a: the hook

In `varka.egraph`, ported from jegg's `Analysis` without `modify`:

```java
/** Facts about classes, kept by the graph. It knows nothing of what they say. */
public interface Facts {
  void add(int row);                  // row is new and a class of its own
  int join(int kept, int gone);       // both roots; KEPT_CHANGED | GONE_DIFFERS
  boolean remake(int row);            // again from its children; true if its class's fact changed
}
```

- `EGraph.attach(Facts facts)`: once, on a graph without unions; it calls `add` for each row in id
  order, children first. Without it nothing changes.
- `add` (the graph's) ends in `facts.add(row)`. `union` calls `join` after its check of the lanes
  and before it links. The parents of a side whose fact changed go to `factPending`.
- `rebuild` first repairs the structure as today. Then it works through `factPending` to its end:
  each listed parent entry is remade, and if its class's fact changed, that class's parents follow.
  Facts never cause a union, so the two phases do not mix.
- Between a union and the next `rebuild` a fact may be looser than it could be. It is never false.

**The count that ends it**: a class takes at most 8 tightenings from `remake`. Those from `join` are
as many as unions and are not counted. A range that stays loose is still true.

### 3.3 847b: `VarkaFacts`

`varka/VarkaFacts implements Facts`, arrays by root: `long[] lo, hi`, `byte[] tightened`, and the
literal slots a fact came from, `long[] ints, longs`, one bit a slot; bit 63 stands for every slot
from 63 on.

**One row's range.** `VarkaRangeAnalysis.range` has one large switch that calls itself for the
children. It gets an interface for that call:

```java
interface Operands { Range of(int operand, Kind kind, GuardPolicy policy); }
```

Today's entry passes itself. `VarkaFacts` passes the class's range, `exact()`, whatever kind and
policy are asked. So there is one switch and one meaning. It asks for `DAY` and for `INT`, turns
each into a `LaneRange` and takes `meet`.

- A column: its range of 2.5, else the lane's ends. The switch is not asked, so `CONTRACT` cannot
  come in.
- **Every reader of a `CIVIL`**, the ten of `VARKA-834.md` 2.1 and not the fields alone: also
  `LAST_DAY`, both kinds of `trunc`, `WEEK_OF_YEAR`, and `SHIFTED_DATE` (`add_months`) with its
  parts and the `DAY_FROM_CIVIL` over them. If the day's range does not lie in `NARROW_MIN_DAYS` to
  `NARROW_DECOMPOSE_MAX_DAYS`, each has the lane's ends. This is the third refusal of `VARKA-838.md`
  3.3, which looks through the whole tree. Here it is one flag on the `CIVIL`'s class, "the split is
  exact", and row 834's `VarkaNodes.civilOf(t, row)` finds the `CIVIL` for each kind; a
  `SHIFTED_DATE` hands the flag to its parts.
- A `NARROW_LANE`: the range of its child's class where that fits an int, else every int. Cutting
  off the upper word leaves such a value as it is. So `hour(t)` of a `TIME` is 0 to 23: it is a
  narrowed division of a column with a known range (`VarkaTimeCompiler.hourOf`). The shared switch
  answers `Unknown` here but for a `BitCount` (`VarkaRangeAnalysis.java:387`), and stays so: the
  compilers ask it too, and today's kernels would move. (Added on 1 January 2027, 20 lines.)
- A day shift by a column: the sum of two ranges, through `LaneRange.of`. If it can leave int32, it
  is every int, which is true without any guard.
- A floating lane: no range.

**The slots.** A literal's fact has its own slot. A row's fact has those of all its children. `join`
takes both sides', *also when the range did not change*, and a class whose slots grew counts as
changed: with other values the other side could have been the tighter one. Slots only grow, so this
ends.

**`VarkaRuleContext.range(row)`** (`VARKA-838.md` 3.3) now returns the class's `LaneRange`, and
notes the fact's slots as read. Its three filters and its two walks for them go; `noRuntimeShift`,
`mayDecline` and `literalSum` stay.

*Why the argument of `VARKA-841.md` 3.2 still holds*: a run is a function of the rows and of the
answers its conditions get. An answer is a function of the slots in the fact's mask at that moment.
Which contributions had arrived by then depends on earlier answers only. So equal values at the
slots read give the same run.

*Why no fact is circular*: each is made from facts that hold already, and each union from a rule
whose condition held. By induction over the steps of a run every fact and every union is true.

**The proofs do not change.** The generator gives a rule the interval `x.l .. x.h` that holds `x`'s
data where it is valid and not declined (838, 3.5). That is what a `LaneRange` says.

### 3.4 847b: columns

`record VarkaColumnRange(int input, long lo, long hi)`. `CompiledVarkaProjection` gets
`List<VarkaColumnRange> columnRanges`, filled by `DeclineSink.columnRange(...)`, which
`VarkaTimeCompiler.longOperand` calls for a `TIME` column. The call `VarkaGraphKernels.keyOf(key,
literals, longLiterals)` gets a fourth argument, `VarkaKnown`: what is known of every batch the
kernel will see.

```java
/** All that a run of the graph may rely on beside rows and literals. Compared as a whole. */
record VarkaKnown(List<VarkaColumnRange> columns) { static final VarkaKnown NOTHING = ...; }
```

Its list has the compile's entries and one for each of `inputBounds`. Row 848 adds the batch's
assumption to it and row 850b the form of each column, so the callers change once. **It is part of
the key of the kept results, as a whole**, since two compiles may have equal rows and different
bounds. The callers, all given the compile's `VarkaKnown` by this part:

| caller | from |
| :--- | :--- |
| `VarkaSizeAdmission.admit`, `VarkaEvaluatorBase.shapeKey` | the compiled projection |
| `VarkaVariantChecks.variants`, by `keyOf` and `anyForm` (the fuzzers) | the draw's bounds |
| `VarkaGraphCorpora.of` and `without`, `VarkaCoverageCompositionFuzzSuite` | the entry's compile |
| `VarkaEGraphGateBenchmark.arms` | the entry's compile |
| the overload with a rule list (tests) | its caller |

The overload without it stays for tests and means `NOTHING`.

### 3.5 847c: what a class reads, when it is null, and the cost

Two more masks a class, one bit an input ordinal below 63, and -1 for "not known"; a kernel with
more inputs has neither. What later rows call:

```java
LaneRange range(int row);   // 847b; notes no slot, which VarkaRuleContext.range does
long reads(int row);        // 847c; -1: not known
long nulls(int row);        // 847c; 0: never null; -1: not known
```

- **`reads`**: the inputs whose value or validity one row of the class depends on. A column has
  itself, a literal none, any other row the union of its children's. `join` keeps the smaller set,
  and of two equally large the smaller number.
- **`nulls`**: the class is null exactly where one of these inputs is; or not known. A column has
  itself, a literal none. A row has the union of its children's, if its kind is null exactly where a
  child is: `VarkaNodeProps`' strict validity, without a `NULL` mode, which makes nulls of its own.
  For every other kind it is not known. `join`: the known one; of two known ones the smaller.

**The cost.** Until this row neither the cost nor extraction reads a range or a null
(`VARKA-843.md` 3.4). The three methods above are the only way to them, so the exact interval of 2.1
cannot come in. `VarkaPrices implements Extractor.Prices`, over graph, facts and width, takes the
place of the lambda that `VarkaExtraction` passes. A row whose class reads no input costs 0, *if*
the JIT takes such a row out of the loop. Row 840a measured just that: `gather-add` and the joins of
day shifts replace two operations by one and a sum of literals.

- *They were kept*: the sum of literals was free. The price is 0, and `VarkaKernelCost` leaves out
  every row with no column below it. It sees that on the rows it is given and needs no fact: the
  chosen rows are written into a table of their own (`Selection.write`), where the graph's row
  numbers mean nothing. So its signature stays, and its caller in row 844's `VarkaOutputOrder` too.
- *They were not kept*, which 840's own prediction expects: no gain was shown, so the price stays,
  and `VarkaPrices` is the class without this case.

So after this row the cost asks a fact in one case, `reads`, and in none if the sums of literals
were not kept. **A range reaches the choice as the condition of a rule**, which puts a cheaper form
into the class only where it holds; row 849 has the first. That is also how a division gets cheaper
for a small dividend (2.8). A price by range would be a second way to say the same.

`nulls` has no reader in this row. It is built here because it is checked by the same test, and row
850b stands on it: a value computed once a distinct value takes its nulls from the codes if it is
null exactly where the column is, and needs a state for each entry if not (`VARKA-850.md` 3.2). The
fact "encoding" of `PLAN.md` 3.5 is not here: it describes the nodes of row 850f and comes with
them, as a fourth array of `VarkaFacts`.

**The count that 2.7 leaves open**: 847c runs the three patterns `(x + a) - x`, `x - (x + a)` and
`(x + a) - (x + b)` over K4 with `Matcher.search` and prints the number. If it is 0, nothing
follows. If not, a row is filed with the query's name; no rule is added for them here.

**847c has one rule, `drop-idle-bound`** (added on 1 January 2027, from DuckDB's
`propagate_between.cpp:32-67`): of two bounds on one value the one that always holds goes, as in
`hour(t) >= 0 AND hour(t) < 12`.

| left | right | condition |
| :--- | :--- | :--- |
| `And(Compare(p, x, a), Compare(q, x, b))` | `Compare(q, x, b)` | `p` holds at both ends of `range(x)` |
| the same, the idle one second | `Compare(p, x, a)` | `q` holds at both ends |

`p` and `q` are `<`, `<=`, `>` or `>=`, `a` and `b` literals (`v.literal`), the lane int or long.

- **Nulls**: both compares are null exactly where `x` is, so the AND is too, and so is the one that
  stays. This is why `a` must be a literal: with a bound that can be null the rule is false, `x` 1,
  `a` null, `b` 5. That is the rule's planted neighbour, checks 3 and 4 `expect sat`: a bound that
  is no literal may also decline, and then only the left side does.
- **Errors under ANSI**: a compare cannot decline, and `x` stands on both sides.
- **Ends**: a class's range holds the lane's value, so a wrapped `x` has every int and the rule does
  not fire. `p` rises or falls with `x`, so holding at both ends is holding between them. An empty
  range gives no answer (3.1). The draws have the literal and its two neighbours (`VARKA-838.md` 5).
- **What has a range**: `hour(t)` by 3.3. A field of a date has one that is as wide below zero as
  above (`VarkaRangeAnalysis`, `field`: a month is -12 to 12). So `month(d) <= 12` is idle for the
  rule and `month(d) >= 1` is not.
- **Time zones**: none is read.
- **Proof**: generated into `rules_int.smt2` with `ranged x`. Tried under both solvers
  (`VARKA-838.md` 5): checks 3, 4 and 5 `unsat`; the neighbour as above. Asked at one end alone the
  rule has check 5 `sat`.
- **Key**: both patterns are tried on the same AND, so the values of both literals count as read,
  and the slots behind the range. Another value of either runs the graph again.
- **Kept** if it fires in a shape of K1, K3 or K4. Spark removes such a bound itself only where both
  are literals on one side, `x > 5 AND x > 6`, and not by the range of `x`. The right side is a part
  of the left one, so at 256 and 128 bits a kernel only loses a compare; the gate is past by then,
  and the kernels that change are timed as section 6 says.

**Not a rule: a comparison that two ranges decide, as TRUE or FALSE.** It is right only where no
operand can be null. `nulls` is 0 only for what reads no column, and Spark has folded that already.
For the rest the answer is "TRUE, or null where `x` is", which needs a null test and a mask in place
of one compare.

### 3.6 What is deliberately unchanged

The rules of rows 838 to 840, their proofs, the emitter, the compilers but for the one call in
`VarkaTimeCompiler`. The emitter goes on asking its own range analysis over the rows it is given.

### 3.7 Registered op counts

None by itself. Kernels change where a sharper range lets a rule of row 839 or `drop-idle-bound`
fire.

## 4. Files

Main files are under `sql/catalyst/src/main/java/.../codegen/varka`, unless a module is named.

| file | part | what |
|---|---|---|
| `egraph/Facts.java` (new), `egraph/EGraph.java` | a | 3.2 |
| `EGraphFactsSuite.java` (test, new) | a | |
| `LaneRange.java`, `VarkaFacts.java` (new) | b, c | 3.1, 3.3, 3.5 |
| `VarkaColumnRange.java`, `VarkaKnown.java` (new) | b | 3.4 |
| `VarkaRangeAnalysis.java`, `VarkaRuleContext.java` | b | `Operands`; `range` |
| `VarkaGraphKernels.java`, `VarkaSizeAdmission.java`; core's `VarkaEvaluatorBase.java` | b | 3.4 |
| `codegen/CompiledVarkaProjection.java`, `DeclineSink.java`, `VarkaTimeCompiler.java` | b | 3.4 |
| `VarkaPrices.java` (new), `VarkaExtraction.java`, `VarkaKernelCost.java` | c | 3.5 |
| `VarkaRules.java`, `rules_int.smt2`, `rules_planted.smt2` | c | `drop-idle-bound` |
| `VarkaRulesSuite.java` (test) | c | its list of expected `sat` gets the false rule of 3.5 |
| `VarkaFactsSuite.java`, `VarkaFactCheck.java` (tests, new) | b, c | |
| `VarkaVariantChecks.java`, `VarkaGraphCorporaSuite.java` (tests) | b | they call the check |
| `rewrite_exceptions.tsv` of row 839 | b | lines that go |

Hand-kept lists: `LICENSE` and `LICENSE-binary`, section "MIT License", get `Facts.java` (from
jegg's `Analysis`); `LICENSE` alone gets `EGraphFactsSuite.java`, by the table of `VARKA-836.md` 4.
`dev/varka_errorprone.sh` lists the package by `*.java`. `new CompiledVarkaProjection(` stands in
`VarkaExpressionCompiler`, `VarkaExpressionCompilerSuite`, `VarkaEmitterBoolSuite` and
`VarkaCoverageHarnessSuite`; each gets the new list. No option, no node kind, no new proof file. The
generated files that hold kernels are regenerated by `dev/varka_regen_generated.sh --all`.

## 5. Tests, and what each is for

**`VarkaFactCheck`** (b) is the row's "done when". Given a kernel, its saturated graph and a batch,
it takes every listed row whose tree as written has at most 60 rows, makes its record, asks
`VarkaReference` for each row of the batch, and where the value is valid and nothing declines, it
must lie in the class's range. 847c adds: where all of `nulls` is known, the value is null exactly
there; and the value does not change when a column outside `reads` is replaced by another. It is
called by the `GRAPH` variant of the fuzzers, for every tenth draw that has a graph, and by
`VarkaGraphCorporaSuite` over its batch of ends (`VARKA-841.md` 3.3). It counts the rows and values
it compared and how many of the ranges were tighter than the lane; if one of the counts is 0, the
run fails.

*It must be able to fail*: with `LaneRange.of` replaced by the bare interval (a package-private
switch), the kernel `(a + b) + y` of `VARKA-838.md` 2.6 fails it; with a guard's
range given to the bare column under it, a batch with a value outside fails it; in 847c, `nulls` of
an `IfElse` taken as strict fails it.

**`EGraphFactsSuite`** (a), over `Terms` with a toy fact, "known true": from `EGraphRebuildTest` "a
merge inside a repair that grows the class's fact remakes its parents"; from `EGraphPropertyTest`
"every order of rebuilding gives the same facts" and "the fact of every result is known true exactly
when its class holds the constant". `EGraphMergeTest`'s join that refuses is not taken: none does.
jegg's `ConstantFoldTest` and the tests of pruning need `modify` and are not taken.

**`VarkaFactsSuite`**:

- (b) **"equalities sharpen a range"**: `x` guarded to 0 .. 100 united with a form guarded to 50 ..
  200 gives 50 .. 100, and the parent `x + 1` gives 51 .. 101 after `rebuild`.
- (b) **"a split of a far day says nothing"**: `trunc(d, 'YEAR')`, `last_day(d)`, `add_months(d,
  1)`, `weekofyear(d)` and `year(d)` over a bare `d` have the lane's ends, and over a guarded one a
  known range. The test goes over every kind for which `civilOf` answers and counts them.
- (b) **"a cycle ends"**: a guarded `x` united with `least(x, x - 1)`, an equality made up for this
  test, since each round takes one off its range: `rebuild` ends after 8 of them.
- (b) **"every range of before is as tight now"**: for K1, K3 and K4 each question that the rules
  ask is asked of the old way, `VarkaRangeAnalysis.range` with 838's filters, and of the fact. The
  fact is inside the old answer. The counts of known ranges and of
  strictly tighter ones are printed; the first must be over 0.
- (b) **"a literal nobody asks about is not in the key"**: `year(d) + k` in a kernel whose
  conditions read nothing: three values of `k`, one run of the graph. With masks that hold all slots
  it fails. And **"a literal behind a fact is"**: `(x + k) + y` checked, `x` and `y` guarded: 30 and
  2,000,000,000 as `k` give two runs and two kernels, of which the second keeps its check.
- (b) **"the hour of a TIME is 0 to 23"**, the division and the narrowed value both, from the
  column's range alone; with the list of 3.4 empty neither is known. A narrowed sum of two wide
  longs has every int.
- (c) **"a null is known somewhere"**: over K1 and K3 some class has a known `nulls` with one
  input, some with none, some is not known; each count over 0.
- (c) **"a sum of literals costs nothing"**, if 3.5 has the case.
- (c) **"a bound that always holds goes"**: the graph of `hour(t) >= 0 AND hour(t) < 12` has a form
  with one compare, and the kernel gives the condition as an output, null for a null `t`. With `>=
  1` it has none; nor with a column as the bound; nor for `a + b >= -2147483647 AND a + b < 5`,
  where the sum wraps. *Planted*: the rule asked at the lower end alone must fail `VarkaRulesSuite`.

`VarkaRulesSuite` and `VarkaRewritesSuite` stay green; the second loses those lines of
`rewrite_exceptions.tsv` that were there for the sum over a day node. The lines about a column's
bound stay: a kernel that assumed the bound would decline batches that the other answers.

## 6. The measurement

The compile, since facts are made for every row: `VarkaCompileBenchmark`, whose arms with the graph
are row 844b's, against the commit before 847a:

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=VarkaCompileBenchmark \
      -f pair=true -f base=<the commit before 847a> -f rounds=5

**The rule**: N5 of `PLAN.md` 4 must hold still. If a new shape is over its limit, facts are made
only for the lanes and classes that a condition asks about, by a walk from the asked class with the
same arrays; the interface stays. The hashes that moved are listed in section 9 by corpus, and the
kernels of K2 and K4 among them are timed with the gate's harness, `-Dvarka.egraph.only=<file>`.

### 6.1 Predictions, registered before the run

1. Under 2% of K1 and none of K3 get another kernel by 847b. Its use comes with row 849.
2. The graph's part of the compile gets 10% to 30% longer.
3. The count of 3.5 is 0.
4. *Added on 1 January 2027.* `drop-idle-bound` fires in no row of K3 and in under 1% of K1. So K4
   decides whether it stays.

## 7. Risks

1. **A wrong range is a wrong answer that no decline shows.** That is why the check runs in the
   fuzzers and not in a suite of examples. It cannot see a range that is only too loose.
2. **Rows of the graph that no kernel holds** are checked too, and `VarkaReference` was written for
   kernels. A row it cannot answer is counted and printed, not skipped in silence.
3. **`tightened` depends on the order of repairs.** The order is a function of the kernel, so the
   result is the same on every machine.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 847a | a graph that keeps facts | about 330 | 846b, a yes | 850a |
| 847b | ranges on classes, held to real values | about 850 | 847a | 850a |
| 847c | what a class reads, its nulls, the cost; an idle bound | about 530 | 847b | 849b |

`PLAN.md` guessed three parts too, the third for the offset (2.7). Here the third is the hook, which
is green by itself and would take 847b past 1,000 lines.

### 8.1 Part 847a, the build sheet

- **Title:** `[VARKA-847] Let the graph keep a fact for each class`
- **Branch:** `varka-847a-fact-hook`, from master after 846b merged. **Builder:** Opus-class.
- **Size:** hook 100, suite 190, licence lists, plan and row 40.

**B0.** Structure (any other answer: stop and report):

1. Section 9 of `VARKA-846.md` has the owner's yes, and `egraph` is on by default in
   `VarkaEmitOption.java`.
2. `git grep -n 'boolean union(\|int add(\|void rebuild(' -- '*varka/egraph/EGraph.java'` shows the
   three places of 3.2.

Steps: `Facts` and `attach`; the three places; the suite with a planted join that forgets the
parents; the two licence files; nothing in `varka` attaches one yet, so no generated file moves;
section 9.

### 8.2 Part 847b, the build sheet

- **Title:** `[VARKA-847] Let equal forms sharpen each other's range`
- **Branch:** `varka-847b-ranges`, from master after 847a merged. **Builder:** Opus-class.
- **Size:** `LaneRange` 70, `VarkaFacts` 200, analysis and context 90, columns and
  callers 110, suites 320, lists, plan and row 60.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'Range range(VarkaNodeRows' -- '*VarkaRangeAnalysis.java'` prints the switch and its
   overloads; the switch calls itself for children. Count these calls: each goes through `Operands`.
2. `git grep -ln 'VarkaRangeAnalysis' -- sql/catalyst/src/main` lists the callers. None but
   `VarkaRuleContext` changes.
3. `git grep -n 'keyOf(' -- sql/catalyst/src/main sql/core/src/main` prints the two callers in main,
   and the same over `sql/catalyst/src/test sql/core/src/test` those of 3.4's table. A third in
   main, of the aggregate, gets the fourth argument too.

Steps: `Operands`, no answer moved (`VarkaRangeAnalysisSuite` untouched); `LaneRange`; `VarkaFacts`
with the planted fault first; the context, then "every range of before"; the slots and the key;
columns; the check in both callers; regenerate; one dispatch of `varka-fuzz.yml`; the benchmark;
section 9.

### 8.3 Part 847c, the build sheet

- **Title:** `[VARKA-847] Know what a value reads and when it is null`
- **Branch:** `varka-847c-reads-nulls`, from master after 847b merged. **Builder:** Opus-class.
- **Size:** masks 110, prices 60, check 80, rule and its proof 60, suites 170, plan and row 50.

**B0.**

1. `git grep -n 'STRICT' -- '*VarkaNodeProps.java'` shows how props say that validity is strict. If
   the name is another, use it.
2. Section 9 of `VARKA-840.md` says whether `gather-add` was kept: this decides 3.5's case.
3. `git grep -n 'Prices' -- '*VarkaExtraction.java'` shows the one place where the lambda is made.

Steps: the masks and their check, the planted fault first; `VarkaPrices`; `drop-idle-bound`, its
proof first, then its count by corpus; the count over K4; regenerate; section 9 with the counts and
the predictions scored.

## 9. Outcome

Not started.
