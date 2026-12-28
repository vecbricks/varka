# VARKA-843: The port of extraction, and Varka's cost

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, sections 3.1 and 3.2
of `VARKA-836.md` (the graph), 3.2 and 3.4 of `VARKA-842.md` (the table of times) and the
repository's `AGENTS.md` files. Row Q of `PLAN.md`; the design is that plan's 3.4. Varka was read at
`fecb500a20f`, jegg at `2e13186` (read only: `git -C <jegg> show 2e13186:<path>`). Nothing was
compiled. Test classes are under `sql/catalyst/src/test/java/.../codegen/varka`.*

Four parts. After the rules have run, a class of the graph holds several forms of one value. This
row picks one form a class, so that the kernel as a whole costs least. **843a** ports jegg's start:
the cheapest tree and the cheapest shared form of each class. **843b** ports the descent, which
improves the whole. **843c** holds the port to jegg's own answers on 60 graphs. **843d** gives it
Varka's cost, keeps it out of forms that the emitter cannot take, and compares with today's kernel.

## 1. Where this came from

`PLAN.md` 3.4 and goal G5; item 85 of `m10/SCOPE.md`, step 2.

## 2. The admission check, done

1. **The algorithm** is `Extractor.extractAll` (`Extractor.java`, 687 lines). It has three steps.
   *Trees*: the cheapest tree of each class, a fixed point. *Greedy*: each class takes the node
   whose DAG costs least, every class in it paid once. If these choices close a cycle, the trees are
   the start instead; with no negative cost they cannot. *Descent*: each selected class in id order
   is offered each of its other nodes, and a change that lowers the cost of the whole is kept. A
   change that costs more alone but brings in new classes is *held* while the parents of those
   classes are offered the nodes that use them. That is the move which finds sharing.
2. **A shared node is counted once** in the last two steps: `greedy` keeps a `BitSet` of classes a
   choice, `Descent` a count of the parents of each class and adds a node's cost when the count
   leaves zero.
3. **It has no limit of its own.** Every kept change lowers the cost, so it ends, but nothing says
   when. The issue's numbers, 42 ms and later 0.13 ms on 278 nodes
   (`docs/skills/the-held-move-in-extraction.md`), are one graph. The port needs a count.
4. **Its costs are doubles**, summed and taken back as candidates come and go. An undone candidate
   puts the old sum back, and 1e-9 stands against rounding. With Varka's prices, whole numbers
   (`VARKA-842.md` 3.2), such sums are exact. The fixtures of jegg have costs of up to 21 decimals
   (read with a script), so the package keeps doubles and the 1e-9.
5. **The fixtures.** 60 graphs of extraction-gym as JSON, 1.0 MB, MIT license, up to 284 nodes and 8
   children. jegg reads them with `GymGraph`, and an exact search by branch and bound finishes on 59
   of the 60. As plain text (class, cost, children) they are 80 KB. The descent improves 8 of the 60
   over its start: so a port without the descent must fail on them.
6. **jegg knows no restricted operand.** In Varka `VarkaOperandPosition` lets a day count be a
   literal, a column or int arithmetic, a weekday a literal or a column, a truncation level a
   column. There are four such positions. `WeekOfYear` over `ThursdayOf` is none: the node takes any
   int (`VarkaChronoNodes.java:318`, `RESTRICTS_NOTHING`). 3.4 lists what does need care.
7. **Ids are the same everywhere**, so they can break ties. Since `VARKA-836.md` 3.1 the graph is
   made over a fresh table that `VarkaShapeKey.load` fills in walk order, so every id is a function
   of the shape key and the list of rules. The smallest id is then today's form wherever a class has
   one, as the kernel's rows come first.

## 3. The design

### 3.1 843a: `Extractor`, trees and the greedy start

In `varka.egraph`, by row and class, without an object a node:

```java
public final class Extractor {
  /** The cost of one row, its children not counted: finite and not negative. */
  @FunctionalInterface public interface Prices { double of(int row); }
  /** offered: the rows that may be chosen, or null for all. The graph must be rebuilt. */
  public Extractor(EGraph graph, Prices prices, @Nullable BitSet offered, long maxSteps);
  public Selection extract(int[] roots);
  Selection greedyStart(int[] roots);          // for tests
}
public final class Selection {
  public double cost();
  public long steps();
  public boolean stopped();                    // the limit of steps ended the descent
  public int chosen(int row);                  // the row chosen for the class of row
  /** The chosen rows in walk order from the roots, into an empty table; the roots' new rows. */
  public int[] write(NodeTable into);
}
```

- Prices are asked once a listed row, in the constructor, and kept in a `double[]`. It refuses a
  negative one, a NaN and a dirty graph. A row that is not `offered` has no price and is never
  chosen, neither as a member nor through a parent entry.
- **The order**: classes by id, and in a class the listed rows by *id*, not in list order. They are
  the same in every graph where a class got its rows one at a time, as the fixtures do. After a
  union of two classes list order can put a rule's row before a kernel's. A form replaces another
  only if it is strictly cheaper, so **on equal cost the smallest id wins, and that is today's
  form** (2.7). The constructor sorts once, into one `int[]` of rows and one of starts.
- *Trees*: as `findCosts`, the additive cost alone (`CostFunction.cost` with its overriding goes: no
  reader). *Greedy*: as `greedy`, with its `BitSet`s. *Cycle check*: as `cyclic`, with a stack of
  its own instead of recursion, since a kernel may be 1,000 rows deep.
- `write` goes from each root to the children first, first child first, each class once, and copies
  kind, lane, payload and side entry. So the new table is in walk order, as a shape key wants it.
- `extract` in this part is `greedyStart`. 843b puts the descent in between. The class comment says
  so until then.

**Steps.** One step is one class looked at: in the union of a DAG, in the check for a cycle, in a
count that goes up or down. `greedy` counts too. It is a count, so the same query stops at the same
place on every machine, and it bounds time in a way that "candidates" would not, as one candidate
may touch the whole kernel. **When the limit is met, the result is the best selection so far**, with
`stopped()` true: a candidate that is not finished is undone. If the limit is met inside `greedy`,
the trees are the result.

`Runner.Limits` (row 837) gets a fifth number, `extractSteps`, 1,000,000 in `forKernel`: about 1,000
full walks over a graph of 1,000 rows. That is a guess. 843d prints the most that a kernel of the
corpora takes, and row 844 sets the number.

### 3.2 843b: the descent

`Descent`, a package-private class over arrays: the assigned row and the count of parents by class,
the sum, one undo log of ints. It ports `change`, `acquire`, `release`, `undo`, `run` and
`offerToParents` in jegg's order. Differences:

- jegg asks `lookup` for each parent entry and then whether the class lists the node. Here a parent
  entry is a row (`EGraph.entryRow`), and the question is whether it is listed, one bit.
- Recursion becomes a stack, as above.
- `score`, a cost of the whole given by the client, is not ported. A method's fixed price and the
  registers are parts of Varka's cost that are no sum over rows, but they enter only at the end, in
  3.5: they depend on the grouping, and to group again for each candidate would cost more than the
  rest together.

### 3.3 843c: jegg's answers

**`dev/varka_jegg/JeggGym.java`** and `dev/varka_jegg_gym.sh <jegg checkout>`, run by hand as
`dev/varka_jegg_traces.sh` is (row 837), with the same refusal of another commit. The tool needs
three package-private test classes of jegg (`GymGraph`, `ExactExtraction`, `Extractor.greedyStart`),
so it is in the package `io.github.vecbricks.jegg`. The script compiles jegg with its tests
(`mvn -B -q test-compile`), compiles the tool with `javac` into a directory of its own and puts all
three on one class path: a source file started by `java` would get another loader and may not touch
them. The checkout is a worktree made for the purpose; the owner's is left alone. It writes two
files into `src/test/resources/varka/egraph/gym/`:

    graphs.txt     graph <name> <root classes>
                   node <class> <cost> <child classes>          in the order jegg added them
    jegg.tsv       name, nodes, classes, cost of the start, cost of the descent, optimum or -

Classes are numbered in the order of their first node. Costs are written as `Double.toString` gives
them. `LICENSE` of extraction-gym is copied beside them. Cyclic graphs, which `GymGraph` skips, are
left out and counted in the script's output.

**`JeggGymSuite`** builds each graph: one row a node, kind 0, its number as payload `w0`, so that no
two are equal; children are the first rows of their classes; then the unions, `rebuild`, `extract`.
Start, cost and selection's own sum are compared with jegg's within 1e-9.

### 3.4 843d: which rows may be chosen

`VarkaExtraction` (main, `varka`) makes the `BitSet` `offered` before it extracts. A class that
stands somewhere special offers less, for all its readers. That may lose a cheaper form for another
reader; it cannot give a wrong kernel.

1. **A class that holds a leaf** (a column, a literal slot) offers its smallest leaf alone, wherever
   it stands in the class. Nothing is cheaper. (*After the gate, not in 843d*: row 850b puts columns
   into a class that stand for its value worked out once a distinct value, and those cost a
   decoding. They are no leaf in this rule: such a class offers all its rows, and its other leaves
   go on by the rule. 850b hands their rows to `VarkaExtraction` as a `BitSet`.) So the offset of a
   day shift that is a literal in one form is written as its `LITERAL_SLOT`, and gets no guard for a
   runtime offset (`VARKA-838.md` 2.4).
2. **An operand in a restricted position** (`VarkaNodeFacts.props(rows, row).restricted()`, of every
   listed row, not only of the kernel's): the class offers only rows whose `fills` has the position.
3. **The three parts under a `DAY_FROM_CIVIL`** must be parts of one date row: each of the three
   classes offers only `YEAR_PART`, `MONTH_PART` or `DAY_PART` rows over that date's class.
4. **An output** whose kind stands at outputs alone (`BOOL_OUTPUT`, `WIDEN_DECIMAL`,
   `INTERLEAVE_DECIMAL`, `NARROW_LANE`) offers rows of that kind.

If a rule leaves a class nothing, the answer is today's kernel. Today's own rows pass all four:
the builder checked them. A test says so for every kernel of the corpora, so the fallback is only
ever met where two rules meet on one class.

**No check is dropped on a fact here.** A range of int arithmetic is one of the exact numbers and
not of the lane (`VARKA-838.md` 2.6). Neither the four rules nor the cost asks for a range: they
read kinds, lanes and positions. A `FAIL` or a guard leaves a kernel only because a rule put the
form without it into the same class, and that rule's condition asked `context.range`, on the row as
it was written. Each such equality is true for every input by itself, so any mix of forms is right,
and extraction needs no condition of its own. The one thing that is no property of a row is the
guard of a day shift by a non-literal under a calendar node; 3.5 has a verdict for it.

### 3.5 843d: Varka's cost, and the answer

**The price of a row** for `Extractor`: `VarkaNodeTimes.price(costKind, bits)`, for a kind without
one its weight times `perWeight` (`VARKA-842.md` 3.4). A `CIVIL` row has the price of `prefix`, and
its readers the price of their tails alone, as they were measured.

**`VarkaKernelCost`**, of a whole kernel, for the last comparison:

```java
record VarkaKernelCost(long picoseconds, double bytes, double widest, int weight) {
  static VarkaKernelCost of(VarkaNodeRows rows, int[] outputs, VarkaEmitOptions options, int bits);
}
```

It asks the grouping for the groups the emitter would build first, and their counts:
`VarkaLoopEmitter.talliesForTest`, which only reads and gets the name `tallies`. The picoseconds are
the sum over methods of count times price, a node shared inside a method once; `fixed/<lane>` is the
price of a method; `spill` is added if row 842 needed it. `bytes` are those of the size table, all
methods and the widest one; -1 if a kind has no size price, which holds for the 38 kinds of
`awaitingRefit` and for the parts of row 840.

**After the gate, row 847c**, if row 840 kept `gather-add`, leaves out of the sum each row with no
column below it, and gives `Extractor.Prices` the same 0. `of` sees that on its rows, so **its
signature stays**: a chosen kernel comes in a table of its own (`Selection.write`), where the facts
of the graph have no row to stand on. Not built in 843d.

**The grouping is today's.** Row 844 changes it under its own switch, and this method then sees the
new groups without a change here.

**`bits`** is the width a kernel emitted under these options computes with:
`Lane.emitLanes(options, Lane.LONG) * 64`, or where nothing is baked the JVM's preferred species, as
`VarkaEmitBudget.longVectorBits` (`:410`) does it. A width of 64 or less counts as 128. Not
`chainCapLongBits`, which decides a cap and never what is emitted.

**The answer.**

```java
final class VarkaExtraction {
  enum Verdict { SAME, NO_FORM, OTHER_PLAN, OTHER_GUARD, LARGER, NOT_CHEAPER, CHOSEN }
  record Choice(Verdict verdict, VarkaShapeKey key, long today, long chosen, long steps,
      boolean stopped) {}
  /** key is today's kernel; rows its load, of which graph is the saturated graph. */
  static Choice choose(VarkaShapeKey key, VarkaNodeRows rows, int[] outputs, EGraph graph,
      Runner.Limits limits);
}
```

`key` of the choice is the very object that came in unless the verdict is `CHOSEN`. In this order:

- `SAME`: the chosen rows are the kernel's rows;
- `OTHER_PLAN`: `VarkaKernelPlan.of` refuses the new outputs, or drives them at another lane than
  today's, or a new root has a chain over its cap (`VarkaEmitBudget.chainDepthExcess`, `:440`). The
  literal tables and the `run` overload follow the lane, and they stay as they are. The compiler
  checked the cap on today's tree only, and a regrouped sum can be deeper;
- `OTHER_GUARD`: the emitter would guard other day shifts than today. It guards an `ADD_DAYS` or
  `SUB_DAYS` whose offset is no literal slot where a calendar node reads it
  (`Analysis.collectRefusals`, `:992`). The classes of the shifts it guards, in both kernels, must
  be the same set. The conditions of rows 838 and 840 refuse such trees already; this holds the
  whole kernel to it;
- `LARGER`: more predicted bytes in all than today, or a method predicted over 8,000 where today's
  has none. If either side has no prediction, the weights are compared instead, all methods
  together. This is N3 of the gate, as a limit and not a price;
- `NOT_CHEAPER`: not cheaper by at least 2%, `chosen * 100 > today * 98`, in whole numbers;
- `CHOSEN`.

Inputs and literals keep their numbers and their counts, also if one is no longer read.

### 3.6 What becomes of each class of jegg

| jegg | here | equal behaviour shown by |
| :--- | :--- | :--- |
| `Extractor`: trees, greedy, cycle check | `Extractor` | `ExtractorSuite`, gym |
| `Extractor.Descent` | `Descent` | `ExtractorSuite`, enumeration, gym |
| `Extractor.extract`, `best`, `Extracted` | left out: a kernel is several outputs | |
| `CostFunction` | `Extractor.Prices`; `astSize`, `astDepth` left out | |
| `Selection` | `Selection`; terms become `write` | `ExtractorSuite` |
| `ExactExtraction`, `GymGraph`, `Json` | stay in jegg: their answers are the file | |

### 3.7 What is deliberately unchanged

The emitter and its grouping; every compiler. Nothing in main calls `choose` before row 841.

### 3.8 Registered op counts

None: no emitted code moves.

## 4. Files

| file | part | what |
|---|---|---|
| `varka/egraph/Extractor.java`, `Selection.java` (new) | a | 3.1 |
| `varka/egraph/Runner.java` | a | `Limits.extractSteps` |
| `varka/egraph/Descent.java` (new) | b | 3.2 |
| `ExtractorSuite.java` (test, new) | a, b | section 5 |
| `ExtractorEnumerationSuite.java` (test, new) | b | |
| `dev/varka_jegg/JeggGym.java`, `dev/varka_jegg_gym.sh` (new) | c | 3.3 |
| `src/test/resources/varka/egraph/gym/`: `graphs.txt`, `jegg.tsv`, `LICENSE` (new) | c | data |
| `JeggGymSuite.java` (test, new) | c | |
| `varka/VarkaExtraction.java`, `VarkaKernelCost.java` (new) | d | 3.4, 3.5 |
| `varka/VarkaLoopEmitter.java` | d | `talliesForTest` becomes `tallies` |
| `VarkaExtractionSuite.java`, `VarkaKernelCostSuite.java` (test, new) | d | |

Hand-kept lists: `ExtractorSuite.java` has two cases that come from egg's (`ExtractorTest` says so),
and joins `LICENSE` alone, by the table of `VARKA-836.md` 4 (a). The enumeration and the gym suite
are jegg's own. `LICENSE` and `LICENSE-binary`, section "MIT License", get `Extractor.java`,
`Selection.java` (a) and `Descent.java` (b), as `VARKA-836.md` 4 says; the source `LICENSE` alone
gets the two files of `gym/`, which no binary holds (c). `dev/.rat-excludes` matches `.txt` and
`.tsv`; `gym/LICENSE` needs a look: if RAT stops at it, the entry is its name in full,
`LICENSE-extraction-gym`, and the file is named so. A `.gitattributes` beside the two files marks
them `linguist-generated`. `dev/varka_errorprone.sh` lists the package.

## 5. Tests, and what each is for

**`ExtractorSuite`**, names from `ExtractorTest`. In a: the simple rules extract the cheap form;
ties break by the order of rows; the cheapest tree matches enumeration on small graphs; a shared
subterm is paid once; no roots select nothing; a node through its own class is never chosen; a
negative cost and a NaN are refused; a dirty graph is refused; a greedy start that closes a cycle of
three falls back to the trees. New in a: **"a row that is not offered is not chosen"**, neither when
it is cheapest nor as a parent; **"the written table is a kernel's"**: `write`, then `write` of its
own graph without a rule, gives equal tables. In b: extraction chooses one node a class and pays a
shared subterm once (jegg's case of 21, 30 + 1 + 1, where the start gives 42 and the descent 33); a
parent added before a merge is still offered; a candidate that would close a cycle is refused and
the descent goes on. New in b: **"a limit of steps stops at the same selection, never dearer than
the start"**, at every limit from 0 to the count the full run takes, each run twice. Not taken: the
tests of tree depth, of a client's score and of `extract`.

**`ExtractorEnumerationSuite`** (b): `ExtractAllEnumerationTest`, 100 random graphs of up to six
classes against every choice of one node a class; at most 5 misses, each named.

**`JeggGymSuite`** (c): 3.3. **It must be able to fail**: the suite also counts the graphs where
`greedyStart` is dearer than jegg's answer, and wants the 8 that jegg's record names, or the number
that `jegg.tsv` has. A port whose descent does nothing fails there. It prints the most steps a graph
takes.

**`VarkaKernelCostSuite`** (d): the cost of a kernel is the sum by hand for three kernels; `year(d),
month(d)` costs one split and `year(d), year(d2)` two; a kind without a price costs its weight; the
three widths give three numbers; a kernel of 60 calendar outputs has the price of each method.

**`VarkaExtractionSuite`** (d):

- **"with no rule, today's key comes back"**: for every line of K1, K3 and K4 within the row limit,
  the graph without a rule gives `SAME` and the same object.
- **"today's rows are offered"**: for each of these, all rows of the kernel are in `offered`.
- **"twice, and from another table"**: with all of `VarkaRules.ALL`, the choice for each entry is
  made twice, and once from a compile's table filled in reverse order by
  `VarkaLoopEmitter.emitPreloadedForTest`'s way (row 830): the keys are equal. Planted: ids taken
  from that other table without `load` must give at least one other key, or the test says that it
  proves nothing.
- **"a chosen kernel is one a compiler could have built"**: its records (`VarkaRecordRows`) pass
  their constructors, `VarkaKernelPlan` admits it, and it emits. It fails if one of the four rules
  of 3.4 is left out; each is shown by one kernel written for it, with the rule off.
- **"a wrapped operand keeps its check"**: the kernel of `VARKA-838.md` 2.6, `(a + b) + y` with the
  outer sum `FAIL`, `a` and `b` guarded to 0 .. 2e9 and `y` to -2e9 alone. With all rules, and with
  prices that make a check dear, the form that comes out still has the `FAIL`, and it declines at
  `a = b = 1.5e9`. Planted: a context without `onIntLane` must make the test fail. The planted
  context is a package-private constructor argument of `VarkaRuleContext`; if row 838b has made none
  for its own planted test, this part adds it. The prices come in by a package-private overload of
  `choose` that takes `Extractor.Prices` and leaves out the last two verdicts; row 841b needs it
  too.
- **"a shift by a column keeps its guard"**: `year(date_add(d, k))` with `k` a column, and a rule of
  the test's own that takes the calendar node away: `OTHER_GUARD`.
- **"a guard that says nothing is dropped, and paid for"**: `GuardedRange` over a value in range
  (rule `guard-null-idle`) is `CHOSEN` where it is over 2% of the price, `NOT_CHEAPER` in a kernel
  where it is under.
- It prints the verdicts by corpus and rule list, the most steps, and how often the extracted form
  was dearer than today's before the last comparison.

## 6. The measurement

None of its own. Row 844 times the compile.

### 6.1 Predictions, registered before the run

1. All graphs of the gym give jegg's three numbers at the first run of 843c, or differ by an order
   of parent entries and then in under three graphs.
2. No kernel of the corpora takes over 200,000 steps.
3. Over 90% of K3 is `SAME`: one expression has nothing to share. Of K2 under a third is `CHOSEN`
   before row 844.
4. The extracted form is dearer than today's, by the model, in under 5% of the entries.

## 7. Risks

1. **The descent sees a kernel, and the kernel is several methods.** A node shared by two methods is
   paid twice in truth and once in the descent. For a calendar split the second method loads it,
   which costs little. The last comparison counts right, so the risk is a chance missed, not a worse
   kernel. If prediction 4 fails, a second descent from today's rows is added, and the cheaper of
   the two is taken: ten lines, since `Descent` starts from any selection.
2. **The pins of 3.4 miss a rule** that a constructor of a later kind has. The third test over
   records finds it for the kinds in the corpora; the nightly fuzzers of row 841 for the rest. An
   emission that fails gives today's kernel.
3. **A tool built on jegg's test classes** breaks with jegg. It is run at one commit.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 843a | trees, the greedy start, `write` | about 750 | 837a | 838 to 840, 842 |
| 843b | the descent | about 700 | 843a | 839, 840, 842 |
| 843c | jegg's answers | about 400 | 843b | 843d |
| 843d | Varka's cost and the choice | about 950 | 843b, 839b, 842, 845b | 843c |

The order inside `PLAN.md`'s count of four is kept. 843a and 843b need neither the rules nor the
table of times, so they start while 842 is measured. 843d needs 839b for a kernel that changes. If
840 is not merged then, rule 3 of 3.4 has no kernel in the corpora: its test writes one.

Owner's questions of `PLAN.md`: 2(a), count and not time, is what 3.1 does. For 2(b) a clock would
be read where the steps are counted, and "twice gives the same" would not hold any more.

### 8.1 Part 843a, the build sheet

- **Title:** `[VARKA-843] Pick the cheapest form of each class, a shared one paid once`
- **Branch:** `varka-843a-extract-start`, from master after 837a merged. **Builder:** Sonnet-class.
- **Size:** `Extractor` 330, `Selection` 90, `Limits` 10, suite 290, lists, plan 30.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'int first(int\|int next(int\|int child(int' -- '*varka/egraph/EGraph.java'` prints
   three methods.
2. `git grep -n 'record Limits' -- '*varka/egraph/Runner.java'` prints one.
3. `git grep -l 'class Extractor' -- 'sql/catalyst/src'` prints nothing.

Steps: `Limits.extractSteps`, with `RunnerSuite`'s calls; the sorted rows and prices; trees; greedy;
the cycle check; `write`; the suite's tests in the order of section 5; the license lists; section 9.

### 8.2 Part 843b, the build sheet

- **Title:** `[VARKA-843] Let outputs find a form they can share when choosing forms`
- **Branch:** `varka-843b-descent`, from master after 843a merged. **Builder:** Opus-class.
- **Size:** `Descent` 330, `Extractor` 20, suites 320, lists, plan 30.

**B0.** `git grep -n 'entryRow' -- '*varka/egraph/EGraph.java'` prints the column; `git grep -n
'Selection greedyStart(' -- '*varka/egraph/Extractor.java'` prints one method.

Steps: the state with its log and `undo`, tested by a random series of changes undone; `change`;
`run` without the held move, with the enumeration; `offerToParents`, with the case of 33; the limit
of steps; section 9 with the misses by name.

### 8.3 Part 843c, the build sheet

- **Title:** `[VARKA-843] Hold extraction to jegg's costs on sixty graphs`
- **Branch:** `varka-843c-gym`, from master after 843b merged. **Builder:** Sonnet-class.
- **Size:** tool 110, script 60, suite 180, lists, plan 40. The two data files are generated.

**B0.** `git -C <jegg> cat-file -t 2e13186` prints `commit`; `git
ls-files dev/varka_jegg_traces.sh` prints the file (row 837b), whose checks the new script copies.
If 837b is not merged yet, wait for it: both write into `dev/varka_jegg`.

Steps: the worktree of jegg; the tool; run it twice and compare; the suite; a graph that differs is
followed by hand to the first class whose choice differs; section 9 with the most steps.

### 8.4 Part 843d, the build sheet

- **Title:** `[VARKA-843] Choose a kernel's forms by measured cost, today's unless 2% cheaper`
- **Branch:** `varka-843d-kernel-cost`, from master after 843b, 839b, 842, 845b merged.
- **Builder:** Opus-class.
- **Size:** `VarkaExtraction` 300, `VarkaKernelCost` 120, suites 490, plan and row 40.

**B0.** Structure:

1. `git grep -n 'static int price(' -- '*main*VarkaNodeTimes.java'` prints one method.
2. `git grep -n 'load(VarkaNodeRows' -- '*VarkaShapeKey.java'` prints one method.
3. `git grep -n 'DAY_FROM_CIVIL\|YEAR_PART' -- '*VarkaNodeKind.java'` prints both, else rule 3 of
   3.4 needs a new text: stop.
4. `git grep -c 'throw VarkaErrors.illegalArgument' -- '*VarkaNodeBuilder.java'` prints a count.
   Read each: a check on what a child *is* must be one of the rules of 3.4. Another one gets a rule
   there and a kernel in the test; that is expected work and no reason to stop.

Steps: `VarkaKernelCost` with its suite; the four rules, each with its kernel; `choose`; the runs
over the corpora; section 9 with the printed table and the predictions scored.

## 9. Outcome

Not started.
