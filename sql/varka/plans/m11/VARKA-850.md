# VARKA-850: A column in its own form, and work once a distinct value

*Planned on 28 December 2026, planned again on 1 January 2027. The plan stands alone: a builder
needs this file, 3.4 of `VARKA-848.md` (the set of kernels), 3.3 and 3.5 of `VARKA-847.md` (facts of
a class), 3.4 of `VARKA-843.md` (rows offered), 3.5 of `VARKA-838.md` (proofs), 5.6 of
`m9/VARKA-686.md` (gathers by an index map) and the repository's `AGENTS.md` files. Row X of
`PLAN.md`; the design is that plan's 3.6. Code was read at `f455fddc143`, milestone 12's plan at
`f38e99fca2d`. Nothing was compiled or run but the arithmetic of 3.5, by two solvers.*

**What changed on 1 January 2027.** The first plan built the forms more simply than `PLAN.md` 3.6,
in five points. The owner refused that (question 12, answer (b)). So a kernel reads a form by nodes
of its own, a class carries the fact "encoding", a value that declines is marked, `f(NULL)` is
computed beside the dictionary, and a base plus offsets is read inside the kernel. The row has eight
parts instead of five. **The parts' letters are names and no order.** a, c, d and e are what they
were, and other plans cite them; f, g and h are new. They are built in the order a, f, b, g, c, d,
e, h.

A column may come as codes and a dictionary, as one value, as runs, as packed codes or as a base
with small offsets. **850a** makes one vector class that holds such a column and that nobody can
misread, and decodes it for the kernels of today. **850f** gives the graph the nodes, the rule that
moves work under a decoding, and the fact. **850b** cuts a chosen kernel in two: what runs over the
distinct values, and the rest. **850g** writes the vector code of the decoding node. **850c** runs
the two kernels over real batches. **850d**, **850e** and **850h** bring the other four forms.

**Nothing in Spark gives Varka such a column today** (2.1), so no query gets faster by this row
before milestone 12's scan. **On a no** the row is withdrawn. **850a is worth building all the
same**, as the first pull request of milestone 12's row 858, which needs exactly it. That row then
builds a small form of 3.3 of its own, for a kernel that reads one column alone, and spreads the
results by the loop of 850a (`m12/VARKA-858.md` 2). It has no node.

## 1. Where this came from

`PLAN.md` 3.6 and goal G7; item 85 of `m10/SCOPE.md`; milestone 12's plan, 2.5: "a form is agreed,
never a surprise", one class that can hold any form, kernels per query under a cap.

## 2. The admission check, done

1. **Where forms exist today.** Spark's vectorized Parquet and ORC readers keep dictionary ids in
   `WritableColumnVector` and partition values in `ConstantColumnVector`. Neither is an Arrow
   vector, so Varka refuses such batches as it refuses all of those readers'. On the Arrow side
   nothing has a form: the Arrow cache writes plain vectors, the native source refuses a dictionary
   (`NativeDataSource.scala:841-846`), `ArrowConverters.scala:693` skips such messages, and
   run-end encoding is nowhere. `rows/850.md` said this of the last two forms only. **It is true of
   all**, so tests make every batch.
2. **An `ArrowColumnVector` over codes is a wrong answer waiting.** It returns the code as the
   value. These places take an `ArrowColumnVector` apart by `getValueVector()`:
   `VarkaEvaluatorBase:926, 974`, `VarkaFilterEvaluator:335`, `VarkaRowView:176, 278`,
   `VarkaKernelRunner:255, 577`, `ColumnarBatchToArrowCachedBatchIterator:120`, `ColumnarArray:62`,
   and in `python/` `ArrowEvalPythonUDTFExec:89`, `ColumnarArrowPythonInput:117`,
   `MapInBatchEvaluatorFactory:96`, `PandasGroupUtils:49`,
   `ApplyInPandasWithStatePythonRunner:201, 221`. So the new class is **no subclass** of it. These
   places then either do not match and read by row, which decodes, or fail with a cast error. None
   reads a code.
3. **Two ways to decode, and both are needed.** `f(Decode(c, dict)) = Decode(c, f(dict))`. A loop
   before the kernel can write the decoded values into a column that the kernel then reads: a store
   and a load a row. Or a node gathers them inside the kernel's loop. *The first plan had the loop
   alone, and no node.* Now the node is built (3.2, 3.8) and the loop stays (3.1): for a column that
   is forwarded or that a consumer without a graph reads, and as the other form of the class, at its
   own price. A gather is slow on the EPYC 7763 and missing at two lanes, so the loop will win there
   sometimes.
4. **All five forms are "few values and a map from rows to them"**, but the last. For one value the
   map is constant, for runs it is given by ends, for packed codes it is unpacked. So a kernel needs
   to know of a column only whether it is *by row* or *by distinct value*. The forms differ in the
   loop that decodes. That keeps the number of kernels small.
5. **Which part of a kernel may be computed once a value**: whatever reads column `c` alone and
   otherwise literals. *The first plan asked that it is null exactly where `c` is*, so `coalesce(c,
   0)` ran by row. Now `f(NULL)` is computed beside the dictionary (3.3), and `coalesce(c, 0)`, `c
   IS NULL` and `c <=> 5` are such parts too. Row 847c's `reads` says which classes qualify. Its
   `nulls` says for which of them the null of a row is just the null of its code, which is cheaper.
6. **A dictionary value that no row has may decline** (`1 / c` with a 0 in the dictionary). A
   kernel's status speaks for a whole batch. *The first plan drew from this that marks need a second
   kind of kernel*, and sent the whole dictionary the plain way. They do not: the same kernel run
   over halves of the dictionary finds the entry in a few calls (3.3), once a dictionary. The mark
   is one number an entry, and the kernel that reads it declines only if a live row does.
7. **Equal values under two codes** (`0.0` and `-0.0`, NaNs) are no question, since values are
   evaluated and codes never compared. A comparison with a literal is a function of the entry like
   any other, so nothing has to look for such a pair.
8. **A code under a null may be anything**, also a number past the dictionary. A gather that reads
   it leaves the array. So no gather reads a code from the batch: the index map of 3.8 is written
   first and puts entry `n`, the one for NULL, under every null row. The decoding loops of 3.1 do
   not use such a code either.
9. **The gather is known.** Row 686 of milestone 9 gathers longs from a table in `longArgs`, by a
   map of indices that is written once a batch behind the int literals. It measured the map against
   indices written beside each gather, and has a form with scalar loads for hosts without a gather.
   3.8 takes all three. The Vector API has no gather from native memory, so the values of a
   dictionary are copied into an array once a dictionary.
10. **Which arrays a kernel has**: `run` takes one `int[]` and one `long[]` beside the columns
    (`VarkaFusedKernel.run`). Tables go there, behind the literals, the batch arguments and the
    maps. So no kernel gets a new parameter.

## 3. The design

### 3.1 850a: the vector and the decoding

`VarkaFormVector extends ColumnVector` (new, `sql/core`, package `execution.varka`), final, public:

```java
public enum Form { PLAIN, DICTIONARY, ONE_VALUE, RUNS, PACKED, OFFSETS }
/** The column as it is; decoding it gives the vector back, without a copy. */
public static VarkaFormVector plain(ArrowColumnVector column);
/** codes: Arrow ints of 8, 16 or 32 bits, null where the column is; values: no null in it. */
public static VarkaFormVector dictionary(DataType type, BaseIntVector codes,
    ArrowColumnVector values, long dictionaryId);
public Form form();
public ArrowColumnVector values();   // the distinct values, or the values of the runs
/** DICTIONARY, PACKED: the codes as ints, for a reader that keeps them, a group key for one.
    Equal values may have two codes (2.7), so groups by code are merged by value at the end. */
public void readCodes(int len, long intsAddress);   // of a null row: 0; ask isNullAt
public long dictionaryId();          // equal ids, equal values; a producer gives each a new one
```

**Why there is a plain form.** Spark's generated code casts a column to the class that the child
declared in `vectorTypes` (`Columnar.scala:167-172`), before any file is opened. So a source that
may give a form for a column declares `VarkaFormVector` for it and gives nothing else, also where a
row group is plain. A column for which nothing was agreed is declared and given as
`ArrowColumnVector`.

Every accessor (`getInt`, `getLong`, `isNullAt`, ...) decodes one row. So residual expressions, the
row path and any Spark operator read right values.

**Who owns the memory: the producer, all of it.** `close` and `closeIfFreeable` do nothing.
`ColumnVector.closeIfFreeable` calls `close` by default, and `ColumnarToRowExec` calls it after each
batch (`Columnar.scala:250`), so a dictionary that many batches share would be gone after the first.
This is `VarkaOwnedArrowColumnVector`'s way. A producer may use the codes' buffers again when the
next batch is asked for. It frees `values` when it is asked for a batch after the last with that
dictionary, or when the task ends. A reader that wants more keeps a copy.

**The producer promises** that a code of a row that is not null is under the number of values. The
factory checks it over the batch in tests (`Utils.isTesting`), and not otherwise.

`VarkaFormDecode` (new): `static void decode(VarkaFormVector in, ArrowColumnVector values, int len,
VarkaColumnBuffer out)`. `values` is given apart, since a part's results are spread with the same
map where a consumer has no graph (milestone 12's row 858 after a no). **For a null row it writes
zero**, not `values[0]`: the guard of a bare date column reads the value under a null too
(`VARKA-838.md` 3.1), and `values[0]` may be a date that no row has and that is out of range. Zero
passes every such guard. One scalar loop a value width: a bit, 1, 2, 4, 8 and 16 bytes, which are
the types of `VarkaLaneArrow.of`. A loop with a gather by lanes is 850g's to measure.

**Other types**: the class holds any Arrow vector, a string's too, and its accessors work. But only
a column of a type of `VarkaLaneArrow.of` is decoded for a kernel. An input that the evaluator
derives from a string (`TRUNC_LEVEL`, `WEEKDAY`) is not: for it no form is agreed (row 851), and a
batch that has one all the same takes the row path.

**When it is decoded: late, and only what is read.** The order in `serveBatch`:

1. `canRun` judges a form vector without decoding it: `isArrowBacked` gets an arm that asks its type
   and its row count, as it asks a plain vector's.
2. `prepare` decodes a column that a zone lookup measures. Then the kernel is chosen (848; from 850c
   on also the form of each column).
3. `VarkaFormInputs.column(i)` (new) gives the kernel's inputs. From 850c on it is asked only for
   the columns that the kernel reads plain. It decodes a column when it is asked for the first time
   in a batch, into scratch that the evaluator owns, and gives the inner vector for `PLAIN`. A bound
   (`inputBounds`) is checked on it there.
4. A forwarded column is decoded after the kernel has run, a filter's after the mask, if a row
   passed. The ledger tracks these vectors, as they leave the evaluator.

So a column that the kernel reads by its codes is never decoded into memory. The row path keeps the
first batch. A batch without form vectors costs one `instanceof` a column.

`VarkaColumnarRule.arrowFriendly` accepts the class name beside its two.

### 3.2 The nodes, the rule and the fact (850f), and the cut (850b)

**The nodes** (850f), five kinds in the table of row 827. A new kind needs a builder method with its
checks, its facts, a record in the test tree while records exist, a line of the canonical text, a
template for the solver and an arm of `VarkaReference`:

| kind | children, payload | value at row `i` |
| :--- | :--- | :--- |
| `CODES` | -, column | the number of the entry that row `i` has; `n` where the column is null |
| `ENTRIES` | -, column | a leaf over *entries*: value `k` of the dictionary; entry `n` is NULL |
| `DECODE` | codes, value | the outcome of `value` at entry `codes(i)`: its decline, its null, its data |
| `SPLAT` | value | the outcome of `value` at the one entry the batch has |
| `TABLE` | -, number, lane, states | a leaf over entries: what a part wrote for each (850b, below) |

`value` is a row over `ENTRIES` of the same column and literals. So a graph holds rows of two kinds:
those that have a value for each row of the batch, and those that have one for each entry. The
builder keeps them apart: a parent takes children of one side only, a literal goes with either, and
`DECODE` and `SPLAT` alone cross.

**The first equality** is put in when the graph is made for a batch whose column `c` comes in a
form: `COLUMN(c) = DECODE(CODES(c), ENTRIES(c))`. It is the definition of the form.

**The rule** `decode-out`, one for all kinds:

    K(DECODE(k, e1), ..., DECODE(k, em), literals)  ->  DECODE(k, K(e1, ..., em, literals))

- It is no pattern, since `K` is any kind. `VarkaRules` gets it as a step that looks at each new row
  whose children's classes all hold a `DECODE` over one `CODES` or a literal, at least one of them a
  `DECODE`. It is counted like a rule and stops at the same limits. The same step serves `SPLAT`.
- **Which kinds**: every kind whose outcome at a row is a function of its children's outcomes at
  that row. That is each kind of today but the outputs that lay out memory (rule 4 of `VARKA-843.md`
  3.4) and, for the reason of row 848, rows with batch arguments (a zone lookup). A floating
  `MathFinish` is left out as well: it ends in a call a lane, and a part would warm that call for a
  few values. `VarkaNodeProps` gets the flag `byRow`, and a kind without a decision does not
  compile.
- **The proof**, `rules_decode.smt2`: a check a kind and mode. The children are functions from
  entries to outcomes and `code` is a free function from rows to entries. Then `K`'s template over
  `e(code(i))` equals the template over `e`, taken at `code(i)`, in the three parts of row 838. For
  a kind without a template the evidence is the fuzz suite, as in `VARKA-838.md` 3.1. It is an easy
  proof. What it protects is the list: a kind that looked at another row could not be given a
  template of one row.
- **A decline is an outcome like the rest**, so the rule moves it under the decoding with the value.
  3.3 says what then keeps a dead entry from declining the batch.

**The fact "encoding"** (850f; `PLAN.md` 3.5). `VarkaFacts` gets, beside `reads` and `nulls`:

```java
int encoding(int row);   // the column over whose codes the class has a DECODE or a SPLAT; -1: none
```

A `DECODE` has its column's ordinal, every other row -1, and `join` keeps the one that is known, the
smaller of two. Who reads it: the step above, which finds by it the classes that can be pushed; the
cut below; and row 851, whose record exists for a column that some class of the kernel is encoded
by. It is checked as the other facts are: where it says `c`, the class must hold the `DECODE`, and
equal codes must give equal outcomes in the fuzzers' batches.

**The choice.** Extraction has now, for the class of `month(d) = 3`: the comparison over the split
over `COLUMN(d)`, over `DECODE(CODES(d), ENTRIES(d))`, and `DECODE(CODES(d), ENTRIES(d)'s month =
3)`. (Not `year(d) = 2020`: Spark turns that into two compares of `d` before Varka sees it,
SPARK-62680, `UPSTREAM.md` entry 13.) The prices:

- `DECODE` costs `gather/<lane>` and `CODES` costs `codes`, once a column: the map of 3.8 is written
  once. Both are new features, which 850g measures in the form it emits; row 842's table has no
  gather. Until 850g is merged the suite of 850b plants prices of its own, and no batch in a form
  reaches a kernel before 850c.
- **A row over entries costs nothing in the main kernel.** It costs its price once a distinct value.
  How many there are is not known when a kernel is made. Row 851 brings the two together for a scan,
  and 3.3 for a batch.
- `COLUMN(c)` costs `decode/<lane>`, the loop of 3.1, if the column comes in a form. So "decode
  first, as before" is a member of the class with a price of its own.
- Rule 1 of `offered` (`VARKA-843.md` 3.4) offers a class with a leaf that leaf alone. A class with
  an encoding offers all its rows. Otherwise `c + 1` beside a use of `c` would gather twice for
  nothing.

**The cut** (850b), after extraction. The emitter never sees a row over entries:

```java
/** The kernel for a batch in which some columns come in a form. */
record VarkaValueSplit(VarkaShapeKey main, List<Part> parts) {
  /** One output of a kernel over a column's entries, and the table of main that it fills. */
  record Part(int column, VarkaShapeKey kernel, Table[] tables) {}
  /** How main reads one output: by value alone, or with a state an entry (3.3). */
  record Table(int number, LaneType lane, boolean states) {}
  static VarkaValueSplit of(VarkaShapeKey today, VarkaForms forms, ...);   // rest: as keyOf
}
```

In `varka`, beside `VarkaGraphKernels`, which keeps its results in the same map. `VarkaForms` names
the form of each input column and joins `VarkaKnown` (`VARKA-847.md` 3.4), which is part of their
key; with no form it gives `keyOf`.

1. Each chosen `DECODE(k, e)` becomes `DECODE(k, TABLE(j))`, where `TABLE(j)` is a leaf like a
   literal: the `j`-th table of the kernel. Each `SPLAT(e)` becomes `SPLAT(TABLE(j))`. Equal `e`
   share a table. So `main`'s key holds no expression of the part, and two queries that differ there
   alone share a main kernel.
2. The `e` of one column are the outputs of that column's part. `ENTRIES(c)` in them becomes
   `COLUMN(0)`: a part is an ordinary kernel over one ordinary column, and nothing in the emitter or
   the runner knows of parts.
3. A table has *states* if `e` can decline or has nulls of its own: if `mayDecline(e)`
   (`VARKA-840.md` 3.1) or `nulls(e)` is not `{c}`. Otherwise the validity of the codes is the
   answer.
4. If nothing was chosen over entries, the answer is `main = keyOf(...)` and no parts.

A bound that the compiler put on `c` (`inputBounds`) becomes a condition on the entries: an entry
outside the bound is marked "declines" (3.3).

### 3.3 850c: once a distinct value

- **The kernels.** `VarkaKernelSet` (row 848) gets `VarkaForms` beside the assumption in its map. A
  place holds a main kernel *and* its parts. The cap is the same four, and the last place is the
  plain kernel's. A column has a form for this batch if it comes as a `VarkaFormVector` that is not
  `PLAIN` and passes the next point.
- **When a dictionary is worth it.** The tables are kept under **the part's shape key and the
  `dictionaryId`**: each kernel of the set has parts of its own, and the id alone would hand one
  part's values to another. Eight pairs a task, the least used out first. If they are there, use
  them. If not, run the part if the dictionary has at most as many values as the batch has rows, or
  if the batch before had the same dictionary, and never for more than 65,536 values. Else the
  column is decoded.
- **Running a part.** Its kernel runs over a `ColumnarBatch` of one column of **`n + 1` rows: the
  `n` values and one NULL**, by the same runner. So `f(NULL)` is entry `n` and needs no code of its
  own: the kernel answers for a null row as it always does. The column is a copy of `values()` with
  a row more, whose value is zero for the reason of 3.1, made once a dictionary.
- **The tables.** For each output, an array with an entry each: ints for the lanes of 8, 16 and 32
  bits, for a condition and for floats by their bits; longs for the lanes of 64, two arrays for a
  decimal of two words. And, if the table has states, one int an entry: 0 a value, 1 null, 2
  declines.
- **A value that declines.** If the part's kernel gives a status that says a row declined, the part
  runs again over the two halves, and so on down to 64 entries, and in such a block entry by entry
  over a copy of one row. An entry that declines by itself gets state 2. A block starts at a
  multiple of 64, so that its validity bits start at a byte. **After 64 runs what is left is marked
  state 2 as a whole**: a mark too many sends a batch to the row path, which answers right. The
  marks are kept with the tables, so a dictionary pays once.
- **Entry `n` may decline too** (`f(NULL)` with a guard that reads the value under a null). It gets
  its mark like any other, and then a batch with a live null row declines, as today.
- **Then `main` runs** over the codes and the tables. *A row that reads state 2 declines the batch*,
  if the row is live and in the arm that is taken: the decoding is a guard of the emitter's
  `Analysis` like any other and is qualified by the same arms (`armChainsIn`). The row path then
  raises the error or gives the answer, as for every decline. The error keeps its row, since the row
  path looks for it.
- **Metrics**: `numByValueBatches` and `numMarkedEntries` on each Varka node; EXPLAIN is row 851's.

### 3.4 850d: one value, and runs

`VarkaFormVector.oneValue(type, values, rows, isNull)` and `runs(type, ends, values)`, with ends as
in Arrow's run-end encoding, a run that is null being null in a bitmap of its own, so that `values`
has no null.

- **Runs** are a `DECODE` whose codes are the numbers of the runs: `PLAN.md`'s `Expand(values,
  ends)`. The map of 3.8 is filled run by run, with entry `n` for a run that is null. The part runs
  in each batch, as there is no id to keep, and its tables are freed after it. "Worth it" is 3.3's
  comparison of values with rows.
- **One value** is `SPLAT`. The part runs over two rows, the value and the NULL. The runner puts the
  one that holds into the kernel's literals with its state, and the kernel broadcasts it in the
  loop's header like any literal. If its state is "declines" and a row of the batch is live, the
  batch declines; a kernel qualifies this by its arms as in 3.3.
- **A sum over a run is not multiplied out**: main reads rows, so a `DOUBLE` sum adds row by row.
- The decoding loops of 3.1 get a filling form for each.

### 3.5 850e: packed codes; 850h: base plus offsets

**850e.** `packed(type, bits, bytes, validity, values, id)`: codes of 1 to 32 bits, lowest first, as
Parquet packs them.

- **The node** is `UNPACK(column)`, a second kind that gives codes: `DECODE(UNPACK(c), e)`. It
  unpacks one lane group inside the loop into the scratch of one group
  (`VarkaScratch.lookupSpill()`), and the gathers read their indices from there. *So the unpacked
  codes are never a column in memory*, which is what the form gains by `PLAN.md` 3.6. The number of
  bits is a batch argument, so one kernel serves all of them.
- **How it unpacks** is the loop that milestone 12's row 861 or 862 has measured by then, for up to
  25 bits: the bytes of a lane group at a computed address, a shuffle that puts each code into its
  lane, a shift by lane and a mask. Over 25 bits a code can touch five bytes, and the map of 3.8 is
  written before the loop. If neither row has a loop yet, the first step of the part measures that
  one against the map.
- **Nulls.** Parquet packs codes for the rows that are not null only. The producer spreads them, or
  gives the column as `DICTIONARY`; a form with gaps is not taken. With nulls in the batch, a null
  row's index is entry `n` by a blend after the unpacking.
- `COLUMN(c)` by the loop of 3.1, and `DECODE(CODES(c), ...)` by the map, stay members of the class,
  each with its price.

**850h.** `offsets(type, base, narrow)`: `base + narrow[i]` on the column's own lane. Offsets are
ints for a column of longs, and of 8 or 16 bits for a column of ints or longs.

- **The nodes** exist: `ADD(BASE, WIDEN(NARROW(c)))`, where `BASE` is a batch argument and
  `NARROW(c)` a column leaf of the offsets. So there is one new leaf and no new lowering: the narrow
  column is loaded and widened as an int column is today, and added inside the loop. `COLUMN(c)`
  equals this row by definition of the form. The add wraps in the lane; **the producer promises that
  no live row overflows**, checked in tests, and the solver's claim carries that promise.
- **The narrower lane** (`PLAN.md` 3.6 names it as the gain). A comparison of such a column of longs
  with a literal is an interval of the offset: `base + x < k` holds exactly where `lo <= x <= hi`,
  with `lo` and `hi` worked out once a batch from `base` and `k`. The rule `offset-compare`, one for
  each comparison:

      LT(ADD(BASE, WIDEN(x)), k)  ->  CROSS_LANE(AND(GE(x, LO), LE(x, HI)))

  `LO` and `HI` are batch arguments: `k - base` in exact arithmetic, brought into the ints, and an
  empty interval (`LO` the greatest int, `HI` the smallest) if no offset can do it. *A `k - base`
  that is only clamped would be wrong at the ends.* Tried on 1 January 2027 with z3 5.1.0 and cvc5
  1.4.1: the five comparisons are `unsat`, and the clamped one is `sat`. A kernel whose other work
  is on ints too then runs wholly on the int lane, with twice the rows a vector.
- **Not more than comparisons.** `x + 5` or `year(ts)` stay on the wide lane. A lane for each value
  is what question 13 leaves out.
- **Never by distinct value**: the form has no entries, and `encoding` is -1.
- Milestone 12's table of forms does not have this one today, so no scan gives it. A Parquet
  delta block does not hold it either: its values are differences of neighbours, and only their
  running sum would be offsets from the block's first value. That plan may propose it when its delta
  decoder is measured; the vector class is ready then.

### 3.6 Who owns what, with milestone 12

| | defines | uses |
| :--- | :--- | :--- |
| `VarkaFormVector`, its forms, its decoding | 850a, d, e, h | the scan of rows 855 to 858 makes them |
| which columns by value, kernels, cap | 850f, b, g, c, 848 | row 858 has no rule of its own |
| codes that a group key keeps | `readCodes`, `dictionaryId` (850a) | row 858's grouping |
| accepted forms and costs in the plan | 851 | row 858 reads them for each row group |
| the choice for a row group | row 858 | |

If milestone 12 builds row 858 first, it builds 850a by this plan and this row starts at 850f. Its
plan and this one say the same now: the error is "kept by its code" (the marks of 3.3), `f(NULL)` is
beside the dictionary, a predicate as a set of codes is a table of ints of 3.3, and its "answers
kept while the dictionary stays the same" are 3.3's.

### 3.7 What is deliberately unchanged

Batches of plain vectors and their kernels; every lowering of today; every rule and proof of today.
A part is an ordinary kernel.

### 3.8 850g: the vector code of a decoding

**The indices.** A map a column with codes: an int a row, `code`, or `n` for a null row. It lies at
the tail of `scalarArgs`, behind the maps of zone lookups, in the layout of `VarkaZoneIndexMap`
(`m9/VARKA-686.md` 5.6), whose class gets a second writer: from codes of 8, 16 or 32 bits and their
validity. The kernel's driver writes it once a batch, before the first loop. All `DECODE`s of a
column share it.

**The tables** lie behind the maps in `scalarArgs` (ints) and behind the batch arguments in
`longArgs` (longs). Their length is the dictionary's, so *a table's start is a batch argument* and
is loaded into a local before the loop. The runner grows the arrays when a longer dictionary comes,
as it does for a map.

**The lowering**, in every body, for a lane group at row `i`:

| | Vector API call | gives |
| ---: | :--- | :--- |
| 1 | `fromArray(species, table, start, map, i)` | the values, an int or a long gather |
| 2 | with states: `IntVector.fromArray(IS, states, start, map, i)` | the states |
| 3 | `states.compare(EQ, 0)`, combined with the arms | the validity |
| 4 | `states.compare(EQ, 2)`, under the lanes that are live and in the arm | the decline |

A condition is call 1 on ints and a comparison with 0. A float or a double is the bits,
reinterpreted. A decimal of two words is two gathers. A table with no state 1 or 2 in it at all is
known when it is filled; the kernel still reads the states, since one shape serves all dictionaries.

**On a long lane** the states and the map are ints: the map of the gather is an `int[]` by itself,
and the states are gathered as ints of half the width and widened as a mask, as `CROSS_LANE` does.

**Where there is no gather**, at two lanes on x86 and on an Arm core without SVE, `m9/VARKA-686.md`
4.7's form is used: a scalar load a lane, stored to the scratch and loaded as a vector. It has a
price of its own there (`gather/<lane>` at 128 bits), and the loop of 3.1 is the likelier choice.

**The first step is a measurement**: the gather by a map, the scalar form and the loop of 3.1, for
ints and longs, 16, 256, 4,096 and 65,536 entries, at three widths. The better of the first two at a
width stays there. A decoding loop with a gather by lanes is measured beside, for 3.1.

### 3.9 Registered op counts

None changes: no committed kernel has a column in a form. For `month(d) = 3` over codes with
states the main kernel has two gathers and three comparisons a lane group, and no arithmetic.

## 4. Files

| file | part | what |
|---|---|---|
| `VarkaFormVector.java`, `VarkaFormDecode.java` (new, `sql/core`) | a, d, e, h | 3.1, 3.4, 3.5 |
| `VarkaFormInputs.java` (new, `sql/core`) | a | 3.1 |
| `VarkaEvaluatorBase.java`, `VarkaColumnarRule.scala` | a, c | 3.1, 3.3 |
| `VarkaNodeKind.java`, `VarkaNodeBuilder.java`, `VarkaNodeFacts.java`, `VarkaNodeProps` | f, e, h | the kinds; `byRow` |
| `VarkaRules.java`, `VarkaFacts.java` | f, h | `decode-out`, `offset-compare`; `encoding` |
| `VarkaSmtNodes.java`, `VarkaReference.java`, `VarkaRuleProofs.java`, `rules_decode.smt2` (tests; new) | f, h | templates, proofs |
| `VarkaValueSplit.java` (new), `VarkaGraphKernels.java`, `VarkaExtraction.java`, `VarkaPrices.java` | b | the cut |
| `VarkaDecodeLowering.java` (new), `VarkaZoneIndexMap.java`, `Slots.java`, `Analysis.java`, `VarkaEmitBudget.java` | g | 3.8 |
| `VarkaNodeTimesProbes.java`, `VarkaNodeTimesBenchmark.java` (tests) | g, e | `gather/`, `codes`, `decode/` |
| `VarkaPartTables.java` (new, `sql/core`), `VarkaKernelSet.java`, `VarkaKernelRunner.java`, `VarkaExecMetrics.java` | c | tables, marks, 3.3 |
| `VarkaFormBatches.java` (test, new) | a, d, e, h | makes a batch in a form from a plain one |
| `VarkaFormVectorSuite.java`, `VarkaDecodeRuleSuite.java`, `VarkaValueSplitSuite.java`, `VarkaDecodeLoweringSuite.java`, `VarkaFormKernelSuite.java` (new) | | section 5 |
| `VarkaColumnFormBenchmark.java` (test, new) | c, d, e, h | section 6 |

Hand-kept lists: the class names in `arrowFriendly`; the metrics in `docs/sql-varka.md`'s table;
`VarkaTestReach.java` if the option matrix must reach the new suites; `sql/varka/proofs/README.md`;
the operator census (`VarkaOperatorCensusSuite`) for the int gather by a map. No option.

## 5. Tests, and what each is for

- **"a batch freed leaves the dictionary"** (`VarkaFormVectorSuite`, a): three batches over one
  dictionary, `closeIfFreeable` after each as `ColumnarToRowExec` does, then `close`: the third
  still gives right values, and the producer's own close leaves the test's allocator at 0.
- **"a null row is zero"** (a): a dictionary whose first value is a day out of the calendar's range
  and which no row has, under `year(d)`, with nulls: the kernel answers. With `values[0]` it
  declines.

- **"every reader gets the value"** (`VarkaFormVectorSuite`, a): each accessor and type, 8, 16 and
  32 bit codes, nulls whose code is 2^31-1, no values at all, against the plain vector. **"nobody
  reads a code"**: a batch with a dictionary column goes through each class of 2.2 that is in
  `sql/core`; it gives right values or throws. The test counts the classes it ran, by name.
- **"today's kernels over a form"** (`VarkaFormKernelSuite`, a): the lines of K3 (`coverage.json`)
  whose columns have a form, over `VarkaFormBatches` and over the plain batch: equal answers, equal
  validity, equal declines. It prints the count of kernels and of decoded columns by width, 1 bit to
  16 bytes; each over 0. In the plain batch the value under a null is zero too, or declines could
  differ.
- **"every kind goes under a decoding"** (`VarkaDecodeRuleSuite`, f): for each kind with `byRow`, a
  row over two columns' worth of drawn entries and drawn codes, nulls and declines among them: the
  reference's outcome of both sides is equal in the three parts. It counts kinds; a kind that no
  draw reached fails. *Planted*: `COALESCE` given the validity of the codes must fail, and so must a
  kind that reads its neighbour's row.
- **`VarkaValueSplitSuite`** (b): `month(d) = 3 AND x > 1` with `d` in codes: `main` reads one
  table and `x`, the part has the `CIVIL`. `coalesce(year(d), 0)`: the whole is the part, and its
  table has states. `1 / d` likewise. `d + 1, d`: one gather and an add with the planted prices.
  `d + x`: one gather, the sum in `main`. A kernel with nothing to split is `keyOf`'s object. Two
  queries that differ inside the part alone have one main key. `main` has no row over entries: the
  emitter's check says so.
- **`VarkaDecodeLoweringSuite`** (g): kernels written by hand over a table and codes, each lane,
  each body and width, with and without states, with codes 2^31-1 and -1 under null rows, against
  the reference; one entry; 65,536 entries; a dictionary longer than the last one, then a shorter
  one. A state 2 that only null rows, rows past the end or rows of the other arm read does not
  decline. The allocation test of row 686 over it. *Planted*: a map without the blend for nulls must
  fail.
- **"by value and by row agree"** (c, extended by d and e): K1 to K4 over batches in each form,
  one column and then all in a form, against the plain batch, at 1, 63 and 1,024 rows, no, some and
  only nulls, a dictionary with values no row has. It counts by form the batches served by value;
  each over 0. A planted map that takes code + 1 fails it.
- **"a dead value costs nothing, a live one declines"** (c): dictionaries of 1, 64, 65 and 5,000
  values with a 0 under a division, or a day past a guard, first, last, in the middle, at two places
  and at every second place. If no live row has it, the batch is *answered by value*, and the test
  asserts the metric; if one row has it, the batch declines and the answer or the error is Spark's.
  The count of runs of the part is asserted: 1 with none, at most 64. *Planted*: the mark set one
  entry late must fail.
- **"the null beside the dictionary"** (c): `coalesce(c, 0)`, `c IS NULL`, `c <=> 5` and
  `CASE WHEN c IS NULL THEN 1 / c ELSE 2 END` by value, over batches with no, some and only nulls.
- **"a dictionary is evaluated once"** (c): ten batches, one id: the part's kernel ran once; a new
  id with other values: twice, and new answers. Planted: the id ignored must fail. **"two kernels,
  one dictionary"** (c): two sets of columns by value whose parts differ, in turn over one id: right
  answers. With the id alone as the key it fails. After the task the allocator is at 0, with twenty
  dictionaries seen. **"what is by value is not decoded"** (c): `month(d) = 3` decodes no `d`, by
  a counter; with `d` forwarded it decodes it once.
- **"the cap"** (c): five sets of columns: four places, the fifth decoded, right answers.
- **`VarkaIrFuzzSuite`** (c): each tenth draw gives its columns random forms; counted, over 0 in
  10,000 iterations.
- **"an offset compares as its sum"** (h): the five comparisons for bases at 0, near both ends of a
  long and drawn, literals within and past the reach of an int from the base, offsets at both ends
  of an int, with nulls: equal to the plain column. The kernel of `ts > k` has no long lane in it,
  by the emitter's own tally. *Planted*: the clamp without the empty interval must fail.
- A session test (c): a test scan (`VarkaFormTestScanExec`, in the test tree) under a filter and a
  projection, and under a `ProjectExec` of Spark: Spark's answers, and `numByValueBatches` over 0.

## 6. The measurement

850g's first step is in 3.8. Then `VarkaColumnFormBenchmark` (extends `VarkaBenchmarkBase`):
`month(d) = 3`, `d * 2 + x`, `hour(t)`, `coalesce(d, k)`, over 4,096 rows of a dictionary with 10,
100, 1,000 and 4,096 values, the dictionary new or kept, with and without one dead value that
declines; runs of 4, 20 and 500; one value; 13 bit packed codes; `ts > k` over a base plus offsets.
Arms: plain column as it is; decoded by the loop, then today's kernel; by the node.

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=VarkaColumnFormBenchmark

with `-f extra-java-options=-XX:MaxVectorSize=16`, and with `-f expected-cpu="AMD EPYC 9V45"` for
512 bits; each twice. The times are the features `gather/<lane>`, `codes` and `decode/<lane>`, so a
price for each width decides between the node and the loop. **If at a width the node is slower than
the loop for every kernel, it is still right and still built**, and the price does not pick it
there; section 9 says so.

### 6.1 Predictions, registered before the run

Of 28 December 2026, for the loop alone, still to be scored:

1. `month(d) = 3` over 100 values: by value 2 to 4 times faster than decoded and then computed.
   *Registered for `year(d) = 2020` and checked again for the month on 1 January 2027*: both split
   the day and then take a few operations. As outputs they took 819 and 822 ms for a billion rows,
   month and year, beside 563 ms for `date_add(d, 3)` (`DateSurface-varka-p1-results.txt`, one
   thread of a laptop). So the range stays.
   `d * 2 + x`: no gain, or a loss under 10%; the price keeps it by row.
2. Against a *plain* column that is there already, by value wins for `month` and `hour` alone.
3. The scalar loop is within 20% of the gathers on the EPYC 7763, whose gathers are slow, and stays.
4. *Falls away*: a dead value no longer sends a batch the plain way.

Of 1 January 2027:

5. At 512 bits on the EPYC 9V45 the node beats the loop for `month(d) = 3`, by 10% to 30%. At 256
   bits on the EPYC 7763 they are within 10%, and at 128 the loop wins.
6. States cost under 25% of a main kernel that reads one table.
7. A dictionary with one dead value costs at most 15 runs of its part, once.
8. `ts > k` over offsets takes 50% to 65% of the plain column's time at 512 and at 256 bits, where
   the data is not in the first-level cache: half the bytes, twice the lanes.

## 7. Risks

1. **Milestone 12 changes its forms.** Its plan may still move. The lead reads its 2.5 and the row
   858 again before 850a and before 850e is handed out, and corrects 3.1 and 3.6 here. That is the
   lead's step and no first check of a builder, since the file may not be in the tree.
2. **A dictionary id used twice** for different values gives wrong answers. In tests the evaluator
   compares the values with those it kept; the producer's contract is in the class comment.
3. **The JIT**: a kernel with parts is two methods to warm instead of one. The cap counts it as one.
4. **Much is built for a source that does not exist yet.** The order of parts lets the row stop
   after c with G7 unmet but nothing half done: a, f, b, g and c are the dictionary, whole. d, e and
   h are a form each.
5. **A main kernel over tables is new to every reader of rows** that knows columns and literals.
   Kinds without a decision do not compile, which is what row 827 made them do.
6. **A gather that boxes** on this JDK (`m9/VARKA-686.md`, fact 6). The census and the allocation
   test hold it.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 850a | the vector class, dictionaries, decoding | about 930 | 846b | 847 to 849 |
| 850f | the nodes, the rule, the fact "encoding" | about 930 | 847c, 848 | 850a |
| 850b | a kernel cut in main and parts | about 640 | 850f | 850a, 850g |
| 850g | the vector code of a decoding, its prices | about 940 | 850f | 850a, 850b |
| 850c | once a distinct value: tables, marks, NULL | about 980 | 850a, 850b, 850g | none |
| 850d | one value, and runs | about 560 | 850c | 850e, 850h |
| 850e | packed codes, unpacked in the loop | about 680 | 850c | 850d, 850h |
| 850h | base plus offsets, and its narrow comparisons | about 700 | 850c | 850d, 850e |

Five parts stood here until 1 January 2027. The eight are the price of `PLAN.md` 3.6 as written:
about 2,800 lines more. Row 849 is not needed for
any. If 850c passes the 1,000 lines, its benchmark is a pull request of its own behind it.

### 8.1 Part 850a, the build sheet

- **Title:** `[VARKA-850] Hold a dictionary column so that nobody can misread it`
- **Branch:** `varka-850a-form-vector`, from master after 846b merged. **Builder:** Opus-class.
- **Size:** vector 200, decode 130, inputs 140, rule 10, batches 110, suites 300, plan, docs 40.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'getValueVector()' -- sql/core/src/main sql/catalyst/src/main` prints the places of
   2.2. A new one is judged by the rule there, and named in section 9.
2. `git grep -n 'arrowFriendly' -- sql/core/src/main` shows the two class names.
3. `git grep -n 'current.closeIfFreeable()' -- '*Columnar.scala'` shows the call of 3.1.

Steps: the vector with its suite, null rows first; the decoder; the inputs; the rule; the
kernels over K3; section 9.

### 8.2 Parts 850f and 850b, the build sheets

- **Titles:** `[VARKA-850] Move work under the decoding of a column`;
  `[VARKA-850] Split off what a kernel computes from one column alone`
- **Branches:** `varka-850f-decode-rule`, from master after 847c and 848 merged;
  `varka-850b-value-split`, from master after 850f merged. **Builder:** Opus-class, both.
- **Size:** f: kinds and builder 190, facts 60, rule 110, templates and reference 120, proofs 60,
  suite 320, plan and lists 70. b: cut 240, prices and `offered` 90, suite 260, plan 50.

**B0.** `git grep -n 'reads(\|nulls(' -- '*VarkaFacts.java'` shows row 847c's two facts. `git grep
-n 'BitSet offered' -- '*VarkaExtraction.java'` shows where rule 1 is applied. `git grep -n 'enum
VarkaNodeKind'` prints one file; the kinds of 3.2 are not in it, or f is merged.

Steps, f: the kinds with their checks; reference and templates; the step and its proof; the fact;
the suite with its planted faults. b: `VarkaForms` in the key of the kept results; prices;
`offered`; the cut; the suite, which runs the parts by hand over a dictionary and `main` by the
reference, as the emitter has no `DECODE` before g.

### 8.3 Parts 850g and 850c, the build sheets

- **Titles:** `[VARKA-850] Gather a dictionary's values inside the kernel`;
  `[VARKA-850] Compute an expression once a distinct value`
- **Branches:** `varka-850g-decode-lowering`, from master after 850f merged; `varka-850c-by-value`,
  from master after 850a, 850b and 850g merged. **Builder:** Opus-class, both.
- **Size:** g: lowering 260, map and tables 150, analysis and budget 110, probes 70, suites 290,
  plan
  60. c: tables and marks 260, set 120, metrics 30, suites 380, fuzzer 50, benchmark 100, plan 40.

**B0.** `git grep -n 'scalarArgsLength' -- '*VarkaFusedKernel.java'` shows row 686's map at the tail
of `scalarArgs`. `git grep -n 'Kernel forBatch(' -- '*VarkaKernelSet.java'` shows row 848's method.
The parts of 850b are tested green on master.

Steps, g: the measurement of 3.8 on a draft pull request and its answer in section 9; the map from
codes; tables; the lowering, plain, then with states; the scalar form; prices from a dispatch. c:
the map of kernels; parts and kept tables; the marks, with the count of runs; the null's entry; the
planted map; the fuzzer; the session test; the benchmark; section 9.

### 8.4 Parts 850d, 850e and 850h, the build sheets

- **Titles:** `[VARKA-850] Take a column that is one value or a list of runs`;
  `[VARKA-850] Read packed codes inside the kernel's loop`;
  `[VARKA-850] Compare a column of offsets on its narrow lane`
- **Branches:** `varka-850d-runs`, `varka-850e-packed`, `varka-850h-offsets`, each from master after
  850c merged. **Builder:** Sonnet-class for d, Opus-class for e and h.
- **Size:** d: factory and accessors 110, loops 90, `SPLAT` 80, batches 60, suites 140, benchmark
  50, plan 30. e: 110, 60, `UNPACK` 180, batches 50, suites 180, benchmark 60, plan 40. h: 100, 60,
  leaf and arguments 120, rule and proof 110, batches 40, suites 180, benchmark 50, plan 40.

**B0.** `git grep -n 'enum Form' -- '*VarkaFormVector.java'` shows six names, of which those of the
part have no factory yet. For e, `git grep -ln 'VARKA-86[12]' -- sql/varka/plans/m12` leads to the
loop that milestone 12 measured, if it did.

Steps: the accessors; the loops, with runs that end inside and at the end of a batch, and with 1,
13, 25, 26, 31 and 32 bits; the nodes; the batches of the forms, which put them into every suite of
850c; the benchmark's cases; section 9.

## 9. Outcome

Not started.
