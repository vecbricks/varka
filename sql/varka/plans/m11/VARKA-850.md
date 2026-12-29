# VARKA-850: A column in its own form, and work once a distinct value

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, 3.4 of
`VARKA-848.md` (the set of kernels), 3.5 of `VARKA-847.md` (what a class reads, its nulls), 3.4 of
`VARKA-843.md` (rows offered) and the repository's `AGENTS.md` files. Row X of `PLAN.md`; the design
is that plan's 3.6. Code was read at `f455fddc143`, milestone 12's plan at
`f38e99fca2d`. Nothing
was compiled or run.*

Five parts. A column may come as codes and a dictionary, as one value, as runs, as packed codes or
as a base with small offsets. **850a** makes one vector class that holds such a column and that
nobody can misread, and decodes it for the kernels of today. **850b** splits a kernel in two: what
depends on one such column alone, and the rest. **850c** runs the first part once a distinct value.
**850d** and **850e** bring the other four forms by the same way.

**Nothing in Spark gives Varka such a column today** (2.1), so no query gets faster by this row
before milestone 12's scan. **On a no** the row is withdrawn. **850a is worth building all the
same**, as the first pull request of milestone 12's row 858, which needs exactly it; 850c then
serves that row's fixed rule, and 850b, which needs the graph, is replaced by that rule.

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
3. **`Decode` need not be a node of the kernel.** `f(Decode(c, dict)) = Decode(c, f(dict))`: if
   `f(dict)` is computed first, the rest of the kernel wants a column of `f`'s values. A kernel
   reads a column already. So the decoding is a loop before the kernel that fills a column, as the
   runner does for derived inputs, and **no kind, no lowering, no proof of a gather is needed**. The
   price is a store and a load a row, against a gather inside the loop. If milestone 12's row 862
   wants the gather inside, it adds the node then.
4. **All five forms are "few values and a map from rows to them"**, but the last. For one value the
   map is constant, for runs it is given by ends, for packed codes it is unpacked. So a kernel needs
   to know of a column only whether it is *by row* or *by distinct value*. The forms differ in the
   loop that decodes. That keeps the number of kernels small.
5. **Which part of a kernel may be computed once a value**: a class that reads column `c` alone, and
   is null exactly where `c` is. Row 847c has both facts. `coalesce(c, 0)` is not such a class,
   since it needs `f(NULL)`; `PLAN.md` asks to compute that beside. Not done: the row above it is
   computed by row, over the decoded column, which is right. `c IS NULL` needs no value at all.
6. **A dictionary value that no row has may decline** (`1 / c` with a 0 in the dictionary).
   `PLAN.md` wants the entry marked. A kernel's status speaks for a whole batch, so marks would need
   a second kind of kernel. Instead: if the kernel over the dictionary declines, this dictionary is
   served by the plain way. It costs speed in a rare case and is never wrong. Points 3, 5 and 6
   depart from `PLAN.md` 3.5 and 3.6: question 12.
7. **Equal values under two codes** (`0.0` and `-0.0`, NaNs) are no question, since values are
   evaluated and codes never compared.
8. **A code under a null may be anything**, also a number past the dictionary. A gather that reads
   it leaves the buffer. The decoding loops must not use it (3.1).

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
VarkaColumnBuffer out)`. `values` is given apart, since 850c decodes other values with the same map.
**For a null row it writes zero**, not `values[0]`: the guard of a bare date column reads the value
under a null too (`VARKA-838.md` 3.1), and `values[0]` may be a date that no row has and that is out
of range. Zero passes every such guard. One scalar loop a value width: a bit, 1, 2, 4, 8 and 16
bytes, which are the types of `VarkaLaneArrow.of`. A loop with a gather by lanes is 850c's to
measure.

**Other types**: the class holds any Arrow vector, a string's too, and its accessors work. But only
a column of a type of `VarkaLaneArrow.of` is decoded for a kernel. An input that the evaluator
derives from a string (`TRUNC_LEVEL`, `WEEKDAY`) is not: for it no form is agreed (row 851), and a
batch that has one all the same takes the row path.

**When it is decoded: late, and only what is read.** The order in `serveBatch`:

1. `canRun` judges a form vector without decoding it: `isArrowBacked` gets an arm that asks its type
   and its row count, as it asks a plain vector's.
2. `prepare` decodes a column that a zone lookup measures. Then the kernel is chosen (848; from 850c
   on also which columns come by value).
3. `VarkaFormInputs.column(i)` (new) gives the kernel's inputs. It decodes a column when it is asked
   for the first time in a batch, into scratch that the evaluator owns, and gives the inner vector
   for `PLAIN`. A bound (`inputBounds`) is checked on it there.
4. A forwarded column is decoded after the kernel has run, a filter's after the mask, if a row
   passed. The ledger tracks these vectors, as they leave the evaluator.

So a column that only a by-value part reads is never decoded. The row path keeps the first batch. A
batch without form vectors costs one `instanceof` a column.

`VarkaColumnarRule.arrowFriendly` accepts the class name beside its two.

### 3.2 850b: the split of a kernel

```java
/** Today's kernel for a batch in which the columns of byValue come by distinct value. */
record VarkaValueSplit(VarkaShapeKey main, List<Part> parts) {
  /** One output of the kernel over a column's distinct values, and the input main reads it from. */
  record Part(int column, VarkaShapeKey kernel, int[] mainInputs) {}
  static VarkaValueSplit of(VarkaShapeKey today, BitSet byValue, ...);  // rest: as keyOf
}
```

In `varka`, beside `VarkaGraphKernels`, which keeps its results in the same map: `byValue` joins
`VarkaKnown` (`VARKA-847.md` 3.4), which is part of their key, and empty gives `keyOf`.

1. The graph is run as ever. Then each class with `reads` = `nulls` = {c}, `c` in `byValue`, other
   than `c`'s own, gets one more row: `COLUMN` with a new ordinal, or `BOOL_COLUMN` for a condition.
   Not a class that holds a floating `MathFinish` call or a row with batch arguments (a zone
   lookup).
2. **Prices.** The new column and `c` itself cost `decode/<lane>`, a feature that 850c measures and
   that until then is the price of a gather of row 842's table. Everything else as before.
3. Rule 1 of `offered` (`VARKA-843.md` 3.4) offers a class with a leaf that leaf alone. **A row of
   step 1 is exempt**: its class offers all its rows, or `c + 1` beside a use of `c` would be
   decoded twice for nothing.
4. `VarkaValueSplit.decodePrice(bits)` is the sum for the columns that `main` decodes. Row 851 adds
   it to `VarkaKernelCost` of `main`, which knows a kernel and not where its inputs come from.
5. Extraction gives `main`. The new columns it reads, by `c`, are the outputs of that column's
   `Part.kernel`: extracted from the same graph without the rows of step 1.
6. If no new column is chosen, the answer is `main = keyOf(...)` and no parts.

A bound that the compiler put on `c` (`inputBounds`) is checked over the distinct values for the
part, and over the decoded column only if `main` still reads it.

### 3.3 850c: once a distinct value

- **The kernels.** `VarkaKernelSet` (row 848) gets `byValue` beside the assumption in its map. A
  place holds a main kernel *and* its parts. The cap is the same four, and the last place is the
  plain kernel's. `byValue` is the set of input columns that come as a `VarkaFormVector` in this
  batch and pass the next point.
- **When a dictionary is worth it.** Results are kept under **the part's shape key and
  the `dictionaryId`**: each kernel of the set has parts of its own, and the id alone would hand one
  part's values to another. Eight pairs a task, the least used out first. If they are there, use
  them. If not, run the part if the dictionary has at
  most as many values as the batch has rows, or if the batch before had the same dictionary. Else
  the column is decoded.
- **Running a part**: its kernel over a `ColumnarBatch` of the one column `values()`, by the same
  runner. The results are plain vectors of the evaluator's own, from the task's allocator. They are
  freed when their pair goes out, which is never one that the batch at hand uses, and in the
  evaluator's `release` at the end of the task. Those of a map without an id (850d) are freed after
  their batch. **A decline** is kept under the same pair, and with this kernel this dictionary goes
  the plain way from then on.
- **Then** `VarkaFormDecode.decode(column, result, len, out)` for each input of `main`, and `main`
  runs. The validity of a decoded column is that of the codes.
- **Metric** `numByValueBatches` on each Varka node; EXPLAIN is row 851's.

### 3.4 850d: one value, and runs

`VarkaFormVector.oneValue(type, values, rows, isNull)` and `runs(type, ends, values)`, with ends as
in Arrow's run-end encoding, a run that is null being null in a bitmap of its own, so that `values`
has no null. The decoding loops fill. For both, the part runs in each batch, as there is no id to
keep; "worth it" is 3.3's comparison with the rows. **A sum over a run is not multiplied out**: main
reads rows, so a `DOUBLE` sum adds row by row.

### 3.5 850e: packed codes, and base plus offsets

- `packed(type, bits, bytes, validity, values, id)`: codes of 1 to 32 bits, lowest first, as Parquet
  packs them. One loop unpacks to ints in scratch, then all is as with a dictionary. No unpacking
  inside the kernel's loop: that is milestone 12's 2.6, with its own gate.
- `offsets(type, base, narrow)` (question 12): `base + narrow[i]` on the column's own lane. Decoded,
  and never by value. The producer promises that no live row overflows; checked in tests. **A kernel
  that reads the narrow column itself is not built**: milestone 12's table of forms does not have
  this one, so there is nobody to give it and nothing to measure. G7 asks that a kernel takes it,
  correct against the plain form, and that holds. The narrower lane that `PLAN.md` 3.6 names as its
  gain does not.

### 3.6 Who owns what, with milestone 12

| | defines | uses |
| :--- | :--- | :--- |
| `VarkaFormVector`, its forms, its decoding | 850a, d, e | the scan of rows 855 to 858 makes them |
| which columns by value, kernels, cap | 850b, c, 848 | row 858 has no rule of its own |
| codes that a group key keeps | `readCodes`, `dictionaryId` (850a) | row 858's grouping |
| accepted forms and costs in the plan | 851 | row 858 reads them for each row group |
| the choice for a row group | row 858 | |

If milestone 12 builds row 858 first, it builds 850a by this plan and this row starts at 850b. Two
points of its plan change: the error is not "kept by its code" (2.6), and its predicate as a set of
codes is the boolean column of 3.2. Its "answers kept while the dictionary stays the same" are
3.3's.

### 3.7 What is deliberately unchanged

The emitter, node kinds, rules, proofs; batches of plain vectors.

### 3.8 Registered op counts

None: no committed kernel changes, since `byValue` is empty for all.

## 4. Files

| file | part | what |
|---|---|---|
| `VarkaFormVector.java`, `VarkaFormDecode.java` (new, `sql/core`) | a, d, e | 3.1, 3.4, 3.5 |
| `VarkaFormInputs.java` (new, `sql/core`) | a | 3.1 |
| `VarkaEvaluatorBase.java`, `VarkaColumnarRule.scala` | a, c | 3.1, 3.3 |
| `VarkaValueSplit.java` (new), `VarkaGraphKernels.java`, `VarkaExtraction.java` (`varka`) | b | |
| `VarkaKernelSet.java`, `VarkaExecMetrics.java` | c | 3.3 |
| `VarkaFormBatches.java` (test, new) | a, d, e | makes a batch in a form from a plain one |
| `VarkaFormVectorSuite.java`, `VarkaValueSplitSuite.java`, `VarkaFormKernelSuite.java` (new) | | |
| `VarkaColumnFormBenchmark.java` (test, new) | c, d, e | section 6 |

Hand-kept lists: the class names in `arrowFriendly`; the metric in `docs/sql-varka.md`'s table;
`VarkaTestReach.java` if the option matrix must reach the new suites. No option.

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
- **`VarkaValueSplitSuite`** (b): `year(d) = 2020 AND x > 1` with `d` by value: `main` reads a
  boolean column and `x`, the part has the `CIVIL`. `coalesce(year(d), 0)`: the part is `year(d)`,
  the `coalesce` stays. `d + 1, d`: one decoding with today's prices. Two columns by value: a class
  over both stays in `main`. A kernel with nothing to split is `keyOf`'s object. *Planted*: `nulls`
  taken as known for `coalesce` must fail the next suite.
- **"by value and by row agree"** (c, extended by d and e): K1 to K4 over batches in each form, one
  column and then all by value, against the plain batch, at 1, 63 and 1,024 rows, no, some and only
  nulls, a dictionary with values no row has. **With a dead value that declines** (0 under a
  division, a day past a guard): the by-value way must answer where the plain one does. It counts by
  form the batches served by value and those that a dead value sent the plain way; each over 0. A
  planted decoder that takes code + 1 fails it.
- **"a dictionary is evaluated once"** (c): ten batches, one id: the part's kernel ran once; a new
  id with other values: twice, and new answers. Planted: the id ignored must fail. **"two kernels,
  one dictionary"** (c): two sets of columns by value whose parts differ, in turn over one id: right
  answers. With the id alone as the key it fails. After the task the allocator is at 0, with twenty
  dictionaries seen. **"what is by value is not decoded"** (c): `year(d) = 2020` decodes no `d`, by
  a counter; with `d` forwarded it decodes it once.
- **"the cap"** (c): five sets of columns: four places, the fifth decoded, right answers.
- **`VarkaIrFuzzSuite`** (c): each tenth draw gives its columns random forms; counted, over 0 in
  10,000 iterations.
- A session test (c): a test scan (`VarkaFormTestScanExec`, in the test tree) under a filter and a
  projection, and under a `ProjectExec` of Spark: Spark's answers, and `numByValueBatches` over 0.

## 6. The measurement

`VarkaColumnFormBenchmark` (extends `VarkaBenchmarkBase`): `year(d) = 2020`, `d * 2 + x`, `hour(t)`,
over 4,096 rows of a dictionary with 10, 100, 1,000 and 4,096 values, the dictionary new or kept;
runs of 4, 20 and 500; one value; 13 bit packed codes. Arms: plain column as it is; decoded, then
today's kernel; by value. For the decoding: the scalar loop and one by lane gathers.

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=VarkaColumnFormBenchmark

and with `-f extra-java-options=-XX:MaxVectorSize=16`; each twice. The better decoding loop at 256
bits stays, one for all widths. Its times are the features `decode/<lane>`.

### 6.1 Predictions, registered before the run

1. `year(d) = 2020` over 100 values: by value 2 to 4 times faster than decoded and then computed.
   `d * 2 + x`: no gain, or a loss under 10%; the price keeps it by row.
2. Against a *plain* column that is there already, by value wins for `year` and `hour` alone.
3. The scalar loop is within 20% of the gathers on the EPYC 7763, whose gathers are slow, and stays.
4. Under one batch in a hundred of the fuzzers goes the plain way for a dead value.

## 7. Risks

1. **Milestone 12 changes its forms.** Its plan may still move. The lead reads its 2.5 and the row
   858 again before 850a and before 850e is handed out, and corrects 3.1 and 3.6 here. That is the
   lead's step and no first check of a builder, since the file may not be in the tree.
2. **A dictionary id used twice** for different values gives wrong answers. In tests the evaluator
   compares the values with those it kept; the producer's contract is in the class comment.
3. **The JIT**: a kernel with parts is two methods to warm instead of one. The cap counts it as one.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 850a | the vector class, dictionaries, decoding | about 930 | 846b | 847 to 849 |
| 850b | a kernel split by column | about 620 | 847c, 848 | 850a |
| 850c | once a distinct value | about 960 | 850a, 850b | none |
| 850d | one value, and runs | about 480 | 850c | 850e |
| 850e | packed codes, base plus offsets | about 520 | 850c | 850d |

`PLAN.md` guessed six parts; packed codes and offsets are one, as both are a loop. Row 849 is not
needed for any.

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

### 8.2 Part 850b, the build sheet

- **Title:** `[VARKA-850] Split off what a kernel computes from one column alone`
- **Branch:** `varka-850b-value-split`, from master after 847c and 848 merged. **Builder:**
  Opus-class.
- **Size:** split 220, extraction and kept results 90, suite 260, plan and row 50.

**B0.** `git grep -n 'reads(\|nulls(' -- '*VarkaFacts.java'` shows row 847c's two facts.
`git grep -n 'BitSet offered' -- '*VarkaExtraction.java'` shows where rule 1 is applied.

Steps: rows and prices; `offered`; the two extractions; the key of the kept results; the suite,
which runs the parts by hand over a dictionary and then `main`; section 9.

### 8.3 Part 850c, the build sheet

- **Title:** `[VARKA-850] Compute an expression once a distinct value`
- **Branch:** `varka-850c-by-value`, from master after 850a and 850b merged. **Builder:**
  Opus-class.
- **Size:** set, kept results 290, metric 20, suites 410, fuzzer 50, benchmark 150, plan 40. If the
  size check says over 1,000, the benchmark is a pull request of its own behind it.

**B0.** `git grep -n 'Kernel forBatch(' -- '*VarkaKernelSet.java'` shows row 848's method. The parts
of 850b are tested green on master.

Steps: the map; parts and kept results; the decline; the planted decoder; the fuzzer; the session
test; the benchmark, the loop chosen, the prices; section 9.

### 8.4 Parts 850d and 850e, the build sheets

- **Titles:** `[VARKA-850] Take a column that is one value or a list of runs`;
  `[VARKA-850] Take packed codes, and a base plus offsets`
- **Branches:** `varka-850d-runs`, from master after 850c merged; `varka-850e-packed`, from master
  after 850c merged. **Builder:** Sonnet-class, both.
- **Size:** factory and accessors 110, loops 90, batches 60, suites 150, benchmark 50, plan 30; for
  850e 40 more for the bits.

**B0.** `git grep -n 'enum Form' -- '*VarkaFormVector.java'` shows six names, of which those of the
part have no factory yet.

Steps: the accessors; the loops, with runs that end inside and at the end of a batch, and with 1,
13, 31 and 32 bits; the batches of the forms, which put them into every suite of 850c; the
benchmark's cases; section 9.

## 9. Outcome

Not started.
