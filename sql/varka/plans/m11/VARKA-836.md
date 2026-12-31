# VARKA-836: The graph of equal nodes over the table

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3.1 of
`VARKA-827.md` (the table) and the repository's `AGENTS.md` files. Row J of `PLAN.md`; the design is
that plan's 3.3. Varka's code was read at `3e7f493d8c8` and jegg's at its commit `2e13186`; nothing
was compiled or run. `J:n` below is line `n` of jegg's file `J.java` under
`src/main/java/io/github/vecbricks/jegg`, read with `git -C <jegg> show 2e13186:<path>`.*

Three parts. **836a** puts a graph over `NodeTable`: which rows are equal, a hash of nodes over
classes, and the repair after a union. **836b** finds the places where a pattern matches. **836c**
applies a rule to a match, and compares the whole with two slow but obvious algorithms. Nothing in
Varka calls it yet.

## 1. Where this came from

Decision 5 of `PLAN.md`: jegg is ported and not depended on. Its algorithms are written again over
Varka's table, in the package `varka.egraph` that row 827 opened, which imports nothing of Varka.
Row 837 adds the rounds, row 838 the rules as values, row 843 extraction, row 847 facts.

## 2. The admission check, done

Read from jegg, and what it settles.

1. **An id is a row.** `EGraph.add` (`EGraph:219`) makes one class for one new node and numbers
   classes in that order. A table numbers rows in the same order. So the id of a class can be the
   row that made it, and jegg's ids and ours are the same numbers for the same input. Traces can be
   compared id by id (row 837).
2. **The smaller id wins** (`UnionFind`). So a class's root is its oldest row. A row that is added
   over roots has children smaller than itself, which is what `NodeTable.add` demands.
3. **Order is part of the result.** The next ids depend on the order of matches, which depends on
   the order of the nodes in a class. jegg's order: a class lists its nodes as they came; at a union
   the absorbed class's nodes go to the end; `Matcher` walks classes by id and nodes by that list.
   The port keeps this order and no other.
4. **A union repairs one side only.** The parents of the *absorbed* class are queued
   (`EGraph.merge`), since only their children changed. A repair that finds an equal node unites two
   classes, which queues more.
5. **Between a union and the repair the hash is stale, on purpose.** Its keys are the children as
   they were when the key was put. A lookup then can miss an equal node, and a second one is made.
   The repair unites them. If the port looked up by today's roots instead, it would make fewer rows
   than jegg, and ids would part.
6. **Equal nodes of one class are dropped from its list at the repair** (`canonicalizeNodes`), the
   first in the list stays. The matcher relies on it: a node listed twice gives a match twice, and
   the count of matches drives the backoff.
7. **What the largest classes of jegg are for.** Of `Matcher` (834 lines) a third is lookups of
   ground sub-patterns, an index by type and pools of lists. They give the same matches in the same
   order (its class comment says so). Of `EGraph` (950) about a third is facts, pruning, and trees.
8. **A pattern's words.** jegg removes a match found twice, because a head may read no payload and
   so match two nodes alike. Here every word of a pattern node is a number or a variable (3.4), so
   on a repaired graph two matches always differ. No set is needed.

**The numbers of memory** (computed from the columns of 3.1, not measured). A row takes 32 bytes in
the table and 8 to 16 in the table's own hash; in the graph 60 to 68: 4 union link, 12 children as
keyed, 8 for the class list, 20 for the parents, 4 for marks and 12 to 20 for hash and list slack.
Together about 100 to 116 bytes. At the cap of 1,000 rows that is about 116 KB. The cap is read
after a rule (row 837), so one rule can pass it: 1,000 matches of a rule that adds four rows give
4,000 rows more, about 0.6 MB, once, freed with the compile. jegg allocated 446 KB for 200 nodes
(`PLAN.md` 2.4, its file ProjectionBenchmark-jdk25-results.txt).

## 3. The design

### 3.1 836a: `EGraph`

One final class, one thread, over one table:

```java
public final class EGraph {
  /** Every row the table holds becomes a class of its own; the graph adds all later rows. */
  public EGraph(NodeTable table);
  public NodeTable table();
  public int find(int row);                            // the class: its smallest row
  public int add(int kind, int lane, int[] children, int w0, int w1);        // a class
  public int addWithSide(int kind, int lane, int[] children, Object entry, int w1);
  public int lookup(int kind, int lane, int[] children, int w0, int w1);     // class, or NONE
  public int lookupWithSide(int kind, int lane, int[] children, Object entry, int w1);
  public boolean union(int a, int b);                  // false if they were one class
  public int rebuild();                                // how many parent entries were repaired
  public boolean isDirty();
  public int classes();  public int nodes();           // live classes; listed nodes
  public long changes();                               // grows at each new row and each union
  public int first(int root);  public int next(int row);   // the nodes of a class; NONE ends
  int child(int row, int i);                           // as keyed: a class once rebuilt
  public void check();                                 // the invariants, for tests
}
```

**The table must hold the kernel's rows and nothing else** when the graph is made. A compile's table
also has rows that were only asked about (`VARKA-829.md` 3.1). A rule that makes an equal node would
then get an old small number, and the order of matches would depend on which questions the compiler
asked. So the caller fills a fresh table from the shape key, `VarkaShapeKey.load` (`VARKA-832.md`
3.4), and the first `n` rows are the kernel in walk order. The result is a function of the key.
Until 832e a test fills a table by hand.

**Columns**, all `int[]` by row, grown together with the table:

| column | holds |
| :--- | :--- |
| `up` | the union-find link; path halving in `find` |
| `k0`, `k1`, `k2` | the children under which the hash has the row; over 3 in a side `int[]` |
| `nextInClass`, `last` | the class's list; `last` is valid at a root |
| `parentHead`, `parentLast` | at a root: its list of parent entries |
| `entryNext`, `entryRow` | the entries: one a child position, so a child used twice has two |

A `BitSet dead` marks a row that is no longer listed (3.2), `ArrayDeque`-like `Ints pending` holds
rows to repair, a `BitSet stale` the roots whose lists must be cleaned. The hash is an
open-addressed `int[]` of rows, a power of two, at most half full. Its key is kind, lane, `k0..k2`
or the side children, `w0`, `w1` and whether there is a side entry; the hash function is
`NodeTable`'s, made package-private. `Ints` is a growable `int[]` with `add`, `get`, `size`,
`clear`: 40 lines, the only helper class. Children outside the table's three are read by
`table.child`.

**`add`**: every child is replaced by `find`; the hash is asked; on a miss `table.add` with those
children gives the row. It must be a new one, `row == size - 1`, or the graph throws: a row of the
table is always in the hash or has a stale key, and a key made only of roots cannot be stale.

**`union(a, b)`** with roots `r < o`: refuses with `IllegalArgumentException` when the lanes differ;
`up[o] = r`; the list of `o` goes to the end of `r`'s; the rows of `o`'s parent entries go to
`pending` in order; the entries go to the end of `r`'s; `stale` gets `r`; `changes` grows.

**`rebuild()`**, by index, since a repair adds to the list:

    for each row p of pending, as it grows:
      if a child of p is no longer a root:
        take p's key out of the hash, if the hash names p there
        k[p] = find of each; look the new key up; if there is none, put p
      stale gets find(p)
      if the key names another row q and find(q) != find(p): union(q, p)
    for each find(r) of the r in stale, once each, in id order: clean its list
    pending and stale are cleared

*Cleaning a list*: walk it; look up each row's key; the first row of the list with that key stays
and is made the one the hash names; a later one is unlinked and marked in `dead`. Its table row
stays: rows are never removed. `nodes()` is the count of listed rows, equal to jegg's `numNodes`.

`check()` throws `IllegalStateException` unless: each listed row's `k` are roots; two listed rows
have different keys; each key finds its row; each child's root has an entry for the row; the lists
hold every row that is not dead, once; every root is the smallest row of its class.

### 3.2 A written row and a node of a class

A row's `c0..c2` in the table are the roots of the moment it was made and never change. So **every
row is also a tree as it was written**, and its value is its class's value. Conditions of rules use
this: they hand a row to `VarkaRangeAnalysis` as if it were a kernel's (row 838). Matching never
reads them, only `child`.

### 3.3 Where facts will go

Row 847 adds facts to classes. The three places are the end of `add`, the start of `union` (join
first, so that a refused join leaves the graph as it was) and the loop of `rebuild`. No hook is put
there now.

### 3.4 836b: patterns

```java
public sealed interface Pattern {
  record Var(int index) implements Pattern {}
  record Node(int kind, int lane, Word w0, Word w1, boolean side, List<Pattern> children)
      implements Pattern {}
  /** A word of the payload: this number, or whatever is there, bound to a word variable. */
  sealed interface Word { record Is(int value) implements Word {}
                          record Any(int variable) implements Word {} }
  int variables();  int words();        // one more than the largest index; checked to be dense
}
```

- With `side` the word `w0` is an entry's number. It may only be `Any`: numbers differ from table to
  table, and equal entries of one table have one number.
- A variable used twice asks for one class; a word variable used twice asks for equal words.

`Matches` is one growable `int[]` with a fixed stride: the matched class, the row that matched, the
classes of the variables, the words. `size()`, `root(i)`, `node(i)`, `row(i, v)`, `word(i, w)`.
`node` is for conditions, which may want the payload's side entry (`table().side(node)`).

`Matcher.search(EGraph g, Pattern p, int limit)` gives the first `limit` matches. It refuses a graph
that is dirty. It walks the roots in id order, and in each the listed rows of the pattern's kind and
lane, in list order. For a pattern that is a bare variable every root matches. To skip classes the
graph keeps a `BitSet` a kind, `holding(kind)`, set at `add` and, for the absorbed rows, at `union`;
it is never cleared, so it is a filter and not an answer.

*The order of children* is jegg's (`Matcher`, class `View`): as written, but nested nodes change
places among themselves, the one with more variables first, and among equals the smaller first. It
is worked out once, when the matcher first sees the node, and kept in the `Node`'s plan: an
`IdentityHashMap` in the `Matcher`, which row 837 makes once a rule. Backtracking writes one `int[]`
of bindings and undoes it: no object is made a candidate.

### 3.5 836c: rules

```java
/** left and right hold the same value wherever the condition says so; the caller proves it. */
public record Rule(String name, Pattern left, Pattern right, @Nullable Condition condition) {}
@FunctionalInterface public interface Condition {
  boolean holds(EGraph graph, Matches matches, int i);
}
```

`Rule`'s constructor refuses a variable or a word of `right` that `left` does not bind, and a
`right` or a `left` node whose `side` word is `Is`. `Matcher.apply(EGraph g, Rule r, Matches m, int
i)` asks the condition, at this moment and not at the search, since an earlier match may have
changed the graph; then it adds the right side, children first from the left, and unites. It returns
true if the union changed the graph.

**After the gate, row 849a adds a third word**, `record Entry(Object side) implements Word {}`, for
a `right` node with a side entry that `left` does not have. *It is not built in 836.* What it
touches here: `Rule`'s constructor allows `Entry` as the `side` word of a `right` node and refuses
it in `left`, so the search never sees one; `words()` does not count it, as it binds nothing;
`Matcher.apply` calls `addWithSide(kind, lane, children, side, w1)` for it, where for `Any` it has
the entry's number already. The order of matches does not change.

### 3.6 What becomes of each class of jegg

| jegg | here | equal behaviour shown by |
| :--- | :--- | :--- |
| `UnionFind` | `EGraph.up` | `EGraphSuite` |
| `EGraph`: add, lookup, merge, rebuild | `EGraph` | `EGraphSuite`, property suite, traces |
| `EGraph`: facts | left out: row 847a | |
| `EGraph`: `modify` | left out: row 847 does not need it | |
| `EGraph`: `retainNodes`, pruned nodes | left out: no rule prunes a class | |
| `EGraph`: `addTree`, `lookupTree`; `TreeBridge` | left out: kernels come as rows | |
| `EClass`, its `Parent` | the list columns of `EGraph` | `EGraphSuite` |
| `EClass.Table`, type index | left out: a filter over the list gives the same order | match suite |
| `Language`, `IntList` | `NodeTable` | |
| `IntArray` | `Ints` | |
| `Pattern`, `Head` | `Pattern`; a head is kind, lane, words | match suite |
| `Subst` | the bindings array, `Matches` | match suite |
| `Matcher`: search, limit, order | `Matcher` | match suite, traces |
| `Matcher`: ground lookups, pools | left out: same matches, faster only | match suite |
| `Rewrite`, `PatternApplier`, `Applied` | `Rule`, `Matcher.apply` | `RuleSuite` |
| `Applier` by a function, `Condition.equal` | left out: no rule of rows 839, 840 needs one | |
| `MultiPattern`, `MultiApplier`, `Searcher` | left out by `PLAN.md` 3.3 | |
| `Analysis` | row 847 | |
| `Runner`, `Scheduler`, `BackoffScheduler`, `RunLimits`, `RunReport`, `StopReason` | row 837 | |
| `Extractor`, `CostFunction`, `Extracted`, `Selection` | row 843 | |

### 3.7 What is deliberately unchanged

`NodeTable`'s public methods, every class of Varka, every emitted byte.

### 3.8 Registered op counts

None: no emitted code moves.

## 4. Files

| file | part | what |
|---|---|---|
| `varka/egraph/EGraph.java`, `Ints.java` (new) | a | 3.1 |
| `varka/egraph/NodeTable.java` | a | the hash function package-private |
| `licenses/LICENSE-egg.txt` (new), `LICENSE`, `LICENSE-binary` | a | egg's MIT notice |
| `varka/egraph/Pattern.java`, `Matches.java`, `Matcher.java` (new) | b | 3.4 |
| `varka/egraph/Rule.java`, `Condition.java` (new) | c | 3.5 |
| `EGraphSuite.java`, `Terms.java` (test, new, package `varka.egraph`) | a | section 5 |
| `MatcherSuite.java` (test, new) | b | |
| `RuleSuite.java`, `EGraphPropertySuite.java`, `NaiveGraph.java` (test, new) | c | |

**The notice.** The ASF's rule for MIT code is a line in `LICENSE` and the text under `licenses/`,
not `NOTICE`; Varka's Intel sources are done so (commit `24644ec658f`). `licenses/LICENSE-egg.txt`
has the text from jegg's `NOTICE`, "Copyright 2019 Max Willsey" included. Files are listed by path
in the section "MIT License", each by the part that adds it:

| files | part | `LICENSE` | `LICENSE-binary` |
| :--- | :--- | :--- | :--- |
| `EGraph.java`; `Pattern`, `Matches`, `Matcher`; `Rule`, `Condition` | a; b; c | yes | yes |
| `EGraphSuite.java`; `MatcherSuite.java`; `RuleSuite`, `EGraphPropertySuite` | a; b; c | yes | no |
| `Runner.java` | 837a | yes | yes |
| `RunnerSuite.java`; `traces/cases.txt`, `traces/jegg.tsv` | 837a; 837b | yes | no |

The tests are listed since cases of jegg's suites come from egg's: `MathTest`, `PropRulesTest`,
`SimpleRulesTest` and `CornerCaseTest` say so. `jegg.tsv` is what these cases give. A binary has no
test files. `NodeTable`, `Ints`, `Terms` and `NaiveGraph` are Varka's own and are not listed. Each
Java file has the ASF header, and a ported one the line "Ported from jegg 2e13186, a port of egg" in
its class comment. jegg's own code is Apache 2.0 with the project's own copyright and needs no
entry.

Hand-kept lists: `dev/.rat-excludes` has `licenses/*`. `dev/varka_errorprone.sh` lists the package's
files by `*.java` since 827a. New classes are annotated for nulls and not added to
`dev/varka_nullaway_pending.txt`. Java suites carry `@VarkaSuite`.

## 5. Tests, and what each is for

`Terms` is the fixture: it reads `(+ (* a 2) b)` into a table or a graph and prints a row back. An
operator is a kind, numbered at first sight; a name is a kind without children; a number is the kind
0 with the number in `w0`; `?x` is a variable and, for a number, `#n` a word variable. All suites of
this row and of row 837 use it. Part b adds the pattern reader to it.

**`EGraphSuite`** (a), jegg's tests of these classes, with its names in ScalaTest's or JUnit's form:

- from `UnionFindTest` both; from `EGraphAddTest` "an equal node added twice is one class", "the
  payload is part of the node", "ids follow the order of insertion";
- from `EGraphMergeTest` "merging children merges the parents on rebuild and not before", "a repair
  cascades up the parents", "deferred and eager rebuilding give one graph";
- from `EGraphRebuildTest` the seven that name neither facts nor pruning: only the absorbed side's
  parents are repaired; an entry seen through the other child; re-keying through one child and then
  the other leaves no key behind; congruent entries under two forms leave one key; both stay and are
  re-keyed through either child; the partner may be an entry the rebuild never visits; an add under
  a stale key between a union and the rebuild is merged in;
- from `CornerCaseTest` "a congruence does not run backwards", "two cycles in one class give the gcd
  of their lengths", "merging what is one class changes
  nothing".

New: **"a dropped duplicate stays a row"**: `f(a)` and `f(b)`, `a` united with `b`: two rows, one
listed, `nodes()` is one less, and the listed one is the first. It fails if duplicates stay listed
(2.6) or a row is reused. **"two lanes are never one class"**. **"a table with five children"**: the
side path, through a union of the fourth child. **"the invariant check can fail"**: a test-only
subclass is not possible in a final class, so the test breaks a column through a package-private
accessor and expects `check` to throw, once for each clause of 3.1.

**"the package knows nothing of Varka"** of row 827 walks the directory, so new files are in. Part a
adds a planted source with an import of `VarkaVectorIR` to a temporary directory and expects the
walk to name it. That is the row's "done when".

**`MatcherSuite`** (b), from `PatternMatchTest` and `DistinctMatchesTest`: a pattern matches every
node of its shape; a word variable binds and, bound twice, asks for agreement; a limited search is a
prefix, also inside a class; a bare variable matches every live class; a leaf pattern matches the
same leaf only; a non-linear pattern counts what egg counts, and a node merged with its own child is
still found (both `CornerCaseTest`). From `GroundLookupTest`: **"the matcher agrees with a walk of
every node, list for list"**: 500 random rebuilt graphs and patterns against `NaiveMatch`, thirty
lines in the suite that try every class and every listed row with no filter, no order plan but the
rule of 3.4 written again. It fails if `holding` misses a class after a union. New: **"a search of a
dirty graph is refused"**.

**`RuleSuite`** (c): the two of `SimpleRulesTest`; "a right side may use only what the left binds";
"a condition is asked again when its match is applied" (`RunnerTest`), with a condition that an
earlier match of the same list makes false.

**`EGraphPropertySuite`** (c), from `EGraphPropertyTest`: random programs of adds and unions, 2,000
with a fixed seed. (1) The partition is that of `NaiveGraph`, which holds a list of terms and unites
until nothing changes. (2) Rebuilding after each union and once at the end give the same partition.
(3) `check` holds after each rebuild. (4) The same program twice gives the same ids. And **"a
planted fault is found"**: the program run on a graph whose repair skips every third entry (a
package-private constructor argument, `int skipEvery`, 0 in every other call) must differ from
`NaiveGraph` in at least one of the 2,000. If it does not, the programs are too tame.

Test names and what they compare with are also the list for row 843, whose suites start from them.

## 6. The measurement

None: nothing calls the graph. Row 837 times a run, row 844 sets limits.

### 6.1 Predictions, registered before the run

1. The three parts come to 2,200 to 2,500 counted lines, where `PLAN.md` section 5 guessed nine
   parts from jegg's 7,500 lines: about half of those are facts, pruning, several roots, records as
   nodes and their tests.
2. The four suites take under 10 s together. The table of `dev/varka_calibration.py` has suites
   without a session coming out far under their estimate, so more likely under 3 s.

## 7. Risks

1. **A subtle difference in order** shows only when ids are compared with jegg's. Row 837's traces
   are that test; until they pass, nothing outside the package may use the graph.
2. **`holding` is never cleared**, so on a graph with many unions it filters less. It cannot give a
   wrong match. Row 844 counts if it matters.
3. **Recursion depth**: matching is as deep as the pattern, not as the graph.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 836a | the graph, the notice | about 900 | 827a | 827b to 833 |
| 836b | patterns and matching | about 800 | 836a | the same |
| 836c | rules, the slow algorithms | about 600 | 836b | the same |

`PLAN.md` had nine parts; its section 5 and `rows/836.md` say three with this plan. Owner's
questions of `PLAN.md`: by the answer to question 4 (1 January 2027) the graph moves to the test
tree after a no and is not deleted; nothing here changes, and section 4's notice moves with it by
`VARKA-846.md` 3.6.

### 8.1 Part 836a, the build sheet

- **Title:** `[VARKA-836] Keep equal nodes of the table in classes`
- **Branch:** `varka-836a-graph`, from master after 827a merged. **Builder:** Opus-class.
- **Size:** `EGraph` 390, `Ints` 40, `EGraphSuite` 330, `Terms` 90, notice 45, plan 15.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'public int add(' -- '*varka/egraph/NodeTable.java'` prints the method of
   `VARKA-827.md` 3.1, with kind, lane, children and two words.
2. `git grep -ln 'knows nothing of Varka' -- 'sql/catalyst/src/test'` prints one suite.
3. `git -C <jegg> cat-file -t 2e13186` prints `commit`. jegg is read with `git show`, never changed.
4. `git show --stat 24644ec658f` prints the files a third-party notice touches.

Steps: the notice; `Ints`; `EGraph` in the order of 3.1, `check` before `union`; `Terms`;
`EGraphSuite`; the planted import; section 9.

### 8.2 Part 836b, the build sheet

- **Title:** `[VARKA-836] Find where a pattern matches in the graph`
- **Branch:** `varka-836b-matching`, from master after 836a merged. **Builder:** Opus-class.
- **Size:** `Pattern` 130, `Matches` 50, `Matcher` 200, `holding` 20, suite 340, `Terms` 50, plan
  10.

**B0.** `git grep -n 'int first(int' -- '*varka/egraph/EGraph.java'` prints one line. Steps:
`Pattern` with its checks; `Matches`; the walk with no filter; the suite against `NaiveMatch`; then
`holding`, with the suite unchanged.

### 8.3 Part 836c, the build sheet

- **Title:** `[VARKA-836] Apply a rule, and check the graph against a naive one`
- **Branch:** `varka-836c-rules`, from master after 836b merged. **Builder:** Sonnet-class.
- **Size:** `Rule`, `Condition`, `apply` 120, `RuleSuite` 120, `NaiveGraph` 110, property suite 230,
  plan 20.

**B0.** `git grep -n 'static Matches search(\|Matches search(' -- '*varka/egraph/Matcher.java'`
prints one method. Steps: the rule and `apply`; `RuleSuite`; `NaiveGraph`; the property suite, the
planted fault last; section 9 with the lines counted and prediction 1 scored.

## 9. Outcome

Not started.
