# VARKA-828: Text, hash and shape key from rows

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3 of
`VARKA-827.md` (the table and its translator) and the repository's `AGENTS.md` files. Row B of
`PLAN.md`; the design is that plan's 3.1. The code was read at `3e7f493d8c8`.*

One part. The compiler's oldest helpers, those that print a kernel, name it and compare two kernels,
read rows instead of records. Nothing a user sees moves: every printed text and every shape hash
stays the same byte for byte.

## 1. Where this came from

Three helpers in `VarkaVectorIR` walk trees of records:

- **the text**: `canonical` prints a node; the shape hash is the SHA-256 of that text, and names the
  generated class;
- **the interner** (`VarkaVectorIR.Interner`): it makes equal subtrees one object, so that later
  walks do not visit equal copies once per path, which grows as a power of the depth;
- **`sameStructure`**, by which `VarkaShapeKey`, the key of the cache of compiled kernels, compares.

With the table, equal nodes are one row, so the last two come for free. Two paths do not intern
today (`m10/SCOPE.md` items 135 and 144): the split of a wide filter, and the trial of a
projection's entry by itself. This row closes both items.

## 2. The admission check, done

1. **The text.** In `VarkaVectorIR.java`, `canonicalWith` (`:1017`) and `canonicalShallow` (`:1146`)
   hold one switch each over the 74 record types. `canonicalLength`, `shapeText`, `canonicalDag`,
   `canonicalExact`, `canonicalOneLine` and `canonicalBrief` (`:1297` to `:1407`) are built on them.
   `canonicalShallow` has a caller outside: `VarkaBodyEmitter.java:2421` asks it once a node, for
   the class's debug text. `renderBounded`, behind `boundedToString`, prints a record's own
   `toString` form for error messages and belongs to the records: it stays.
2. **The text says less than equality.** Three types have fields that are not printed:
   `ConstDivide.dividendBound`, `CondValue.lane`, and `BoundedDivide`'s multiplier and shift. So the
   key cannot be the text, and two different rows can print the same.
3. **`canonicalDag` numbers its lines by their text**, not by object, so two different nodes that
   print alike share a number. The rows' version must do the same, or a deep kernel is renamed.
4. **The key.** `VarkaShapeKey` is a public record of the outputs, the number of inputs and
   literals, the options and `warmed`. Main code makes one in `VarkaSizeAdmission.java:98` and in
   `VarkaEvaluatorBase.java:529`; `outputs()` is read by `VarkaShapeCacheImpl` (`:291`, `:301`,
   `:324`, `:534`), `VarkaReproduction` (`:317`) and `VarkaSizeAdmission` (`:146`).
5. **Where the interner is used.** `EntryPass.classify` (each entry, `:682`) and `predicateOnce`
   (the fused conjuncts folded into one, `:1094` and `:1124`), both in
   `VarkaExpressionCompiler.java`.
6. **Where it is not.** `EntryPass.fitsAlone` (`:763`) compiles the entry again and calls
   `VarkaLoopEmitter.fitsBudgets` on the raw tree. The filter's split takes its conjuncts from
   `PredicatePass`, whose list `fused` is not interned, and folds them again in `conjunctionRoots`
   (`:1193`) and `splitClause` (`:1202`); each trial then walks fresh copies.
7. **An interned tree gives the same bytes.** The two planning sets keyed by object,
   `Analysis.validityOnlyWidenings` and `Slots.sameNode`, read the same with it;
   `VarkaVectorIRSharingSuite` pins that.

## 3. The design

### 3.1 The mechanism

**`VarkaRowText`**, a new final class in the package `varka`, static methods over a table:

```java
static String canonical(NodeTable t, int row);
static String shallow(NodeTable t, int row, IntUnaryOperator lineOf);
static long length(NodeTable t, int row);
static String shapeText(NodeTable t, int[] outputs);
static String dag(NodeTable t, int[] outputs);
static String exact(NodeTable t, int row);   // and oneLine, brief
```

One switch over `VarkaNodeKind` in place of two over records: `canonical` and `shallow` share a
private `text(t, row, kid)` where today's two forms agree, and keep a case each where they do not. A
memo by row is an array (`long[]`, `String[]`) of the table's size. `dag` keeps its map from text to
number (2.3).

**`canonicalShallow` over records keeps its body** until row 832 moves its caller: a call that loads
a table for each node would make the debug text of a deep kernel quadratic. A test holds the two
together. The other static methods of `VarkaVectorIR` of 2.1 keep their signatures and become one
line: load the nodes into a new `VarkaNodeRows` and call `VarkaRowText`. Callers move with the rows
that own them; the last goes with row 833. Their old bodies are deleted here, and `canonicalWith`
with them.

**`VarkaShapeKey`** becomes a final class with the same three constructors and the same accessors.
It holds:

- `int[] cells` and `Object[] side`: the kernel as data. The constructor loads the outputs into a
  table and walks them, children first from the left, each row once. A row gives, in walk order:
  kind, child count, the walk numbers of its children, `w0`, `w1`, and whether `w0` names a side
  entry. A side entry is numbered by its first use in the walk. The walk numbers of the outputs come
  last;
- the number of inputs and of literals, the options, `warmed`, and the hash code, computed once;
- `List<VarkaVectorIR> outputs`, **not part of equality**, for the emitter and the cache. Rows 832
  and 833 replace it.

`equals` compares the numbers, the options, `Arrays.equals(cells)` and `Arrays.equals(side)`. Two
kernels with equal keys are the same program: the cells can be loaded into an empty table and give
the same rows, and a test does that. Row numbers of the table are not in the key, so the order in
which a compile created its nodes cannot matter.

`VarkaVectorIR.sameStructure` stays for the tests that compare records and leaves the main code's
use.

**Interning.** `EntryPass` and `predicateOnce` hold a `VarkaNodeRows rows` where they hold an
`Interner`, and call `rows.canonical(node)` where they call `intern`. The same call is added:

- in `fitsAlone`, on the guarded tree, with the pass's own `rows`: column numbers there are the
  entry's own, but a table does not care whose numbers it holds;
- in `predicateOnce`, on each conjunct as it is compiled and guarded, and on each lifted one, so
  that `fused` holds canonical nodes;
- on each fold of `conjunctionRoots` and `splitClause`. `PredicatePass` carries `rows` for it.

`Interner` is then unused in main code and is deleted. Its uses in `VarkaVectorIRSharingSuite`
become `VarkaNodeRows`.

### 3.2 What is deliberately unchanged

What the cache holds and when it forgets. The hash is still computed from the text and not from the
cells, since the texts are what is committed. `boundedToString`. The order in which the compiler
fills its columns and literals. When a mention of `outputs()` is really a wish for a text or a
count, it is left for row 833.

### 3.3 Registered op counts

None: no emitted code moves.

## 4. Files

| file | what |
|---|---|
| `varka/VarkaRowText.java` (new) | the text |
| `varka/VarkaVectorIR.java` | old bodies out, thin calls in; `Interner` out |
| `varka/VarkaShapeKey.java` | the class of 3.1 |
| `VarkaExpressionCompiler.java` | `rows` for `interner`; the three new calls |
| `VarkaVectorIRSharingSuite.java`, `VarkaShapeCacheSuite.scala` (test) | section 5 |
| `VarkaRowTextSuite.java`, `VarkaShapeKeySuite.java` (test, new) | section 5 |
| `m10/SCOPE.md`, items 135 and 144 | "closed by row 828" |

Hand-kept lists: none changes. `dev/varka_nullaway_pending.txt` loses `VarkaShapeKey` if it is
there.

## 5. Tests, and what each is for

- **`VarkaRowTextSuite`**. The texts must equal those of today, and today's code is deleted. So the
  proof is what is committed: the shape hashes and the reproduction texts. The suite adds what they
  do not reach: `dag`, `oneLine` and `brief` of the examples of `VarkaReproductionSuite`
  (`everyNodeType`, `theRest`) and of a chain of depth 64, through the static methods of
  `VarkaVectorIR`, compared with strings committed in the suite, **taken from master before the
  change** (step 1). It fails when a kind is printed otherwise or `dag` numbers by row: one example
  has a `ConstDivide` with two dividend bounds. It also asks `shallow` of the row and
  `canonicalShallow` of the record for every node of K1: equal.
- **`VarkaShapeKeySuite`**.
  - "a key separates what records separate": for each pair out of the examples with one field
    changed (`variants`), the keys are equal exactly when the records are. It fails if the key is
    built from the text: the four fields of 2.2 are among the changes.
  - "sharing of objects does not matter": the same kernel with a shared node given once as one
    object and once as two equal ones has equal keys. The key builds its own table in one fixed
    order, so there is no other order to test.
  - "a key loads back": cells and side entries into an empty table give the outputs, for K1 and K3.
  - "two side entries in another order": two kernels whose range bounds differ only in which node
    has which are different.
- **`VarkaShapeCacheSuite`** pins two hashes and must pass unedited.
- **The two paths** (`VarkaVectorIRSharingSuite`): a Catalyst expression of `n` levels, `x =
  coalesce(IF(x > b, a, c), b)`, starting at `x = a`. It names `x` once a level, so the expression
  is small, while its IR reads `x` more than once a level: it is the suite's own `coalesceChain`
  (`:82`), whose paths double. A filter of 12 conjuncts `x > c`, each built apart, with 8, 16 and 32
  levels, compiled with a method budget small enough to split it; and a projection whose last entry
  is such an expression and is over the budget beside the others, so that `fitsAlone` runs.
  `withMaxChainDepth` lets 32 levels pass. Each asserts that equal subtrees are one object in what
  comes out, and runs under `assertTimeoutPreemptively` of 60 seconds. Work that doubles with each
  level ends at 8 levels and not at 32, so the limit is no measurement and a slow machine does not
  break it.
- **"interning changes no byte on the split path"**: the predicate of 8 levels, emitted from
  canonical roots and from copies, gives equal classes.

What stays byte for byte: `emitted_bytes.json`, `coverage.json`, `width_audit.json`,
`operator_census.json` and `emit_cost_audit.json` (all in `sql/varka/`), the shape hashes
(`VarkaShapeCacheSuite` pins two), the reproduction texts (`VarkaReproductionSuite`), and
`sql/varka/egraph/class_digests.tsv` of row 827. `VARKA-827.md` 5 says which of them sees what.

## 6. The measurement

The key is built once a lookup, and now walks the kernel each time, where the record took the hash
codes its nodes already had. That is the cost to watch: `PLAN.md` N5 wants a repeated shape no
slower.

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f pair=true -f base=<commit> \
      -f rounds=5 -f class=VarkaCompileBenchmark

`VarkaCompileBenchmark` gets one section for it, "the shape key", with two cases for the calendar
projection and the wide one of 60 outputs: making a key, and making it and finding it in the cache.
The section is a commit of its own before the change, and `<commit>` is that commit, so that both
sides have it.

**Rule.** The compile cases: no slower than the A/A difference of row 845. The key: at most 20
microseconds for the 60 outputs, since a task makes one. If it takes more, the cells are computed at
the first `equals` or `hashCode` and kept, and the evaluator keeps its key; nothing else is tuned
here.

### 6.1 Predictions, registered before the run

1. No committed file moves.
2. The compile cases are within the A/A difference.
3. The key of 60 outputs takes 5 to 20 microseconds, against under 1 today; finding an equal one is
   faster than today, since it is one comparison of arrays.

## 7. Risks

1. **A key that is too coarse returns wrong answers**, with no fallback to catch it. The first test
   of `VarkaShapeKeySuite` is there for that and runs over every field of every kind.
2. **A key that is too fine** compiles a kernel twice. The second test of the suite shows it:
   outputs that share a node as one object or as two are one key.
3. **The table holds the compile's nodes longer.** It lives as long as the pass. The key keeps
   arrays, not the table.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 828 | one pull request | about 850 | 827e | 829, 845b |

It touches `VarkaExpressionCompiler` in the lines that row 829 also touches. Of the two, the second
to merge keeps both changes. If it passes 1,000 lines, the text goes first and the key with the
interning second.

Owner's questions of `PLAN.md`: no answer changes this row.

### 8.1 The build sheet

- **Title:** `[VARKA-828] Print, name and compare kernels from the node table`
- **Branch:** `varka-828-text-hash-key`, from master after 827e merged. **Builder:** Sonnet-class.
- **Size:** text 250, key 130, compiler 60, tests 330, benchmark 60, plan 20.

**B0.** Structure (any other answer: stop and report):

1. `git grep -c 'VarkaVectorIR canonical(VarkaVectorIR' -- '*/main/*VarkaNodeRows.java'` prints 1.
2. `git grep -n 'new VarkaVectorIR.Interner' -- 'sql/catalyst/src/main'` prints two lines, both in
   `VarkaExpressionCompiler.java`. More: they are treated alike.
3. `git grep -n 'new VarkaShapeKey(' -- '*/src/main/*'` prints the places of 2.4. Milestone 10's
   aggregation may have added one; it needs no change, the constructors are the same.

Read again, for what milestones 9 and 10 added: each new type's fields against its printed text; a
field that is not printed joins the list of 2.2.

Steps:

1. On master, print the texts that `VarkaRowTextSuite` will compare, and commit the suite with them.
2. The benchmark section.
3. `VarkaRowText`; the statics become calls.
4. `VarkaShapeKey` and its suite.
5. The compiler and the two paths; `Interner` goes.
6. The pair run of 6; section 9; the two scope items.

## 9. Outcome

Not started.
