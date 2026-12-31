# VARKA-858: Columns in their own form

*Planned on 28 December 2026. Code was read at `db330e477be`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.*
`EX`, `EJ`, `PF`, `PQ`, `V2`, `D`, `T` and `J` are the folders that `VARKA-854.md` and
`VARKA-855.md` name; `CG` as in `VARKA-857.md`. The classes of rows 853 to 857, of milestone 11's
850 and 851 and of milestone 10's 815 to 820 are used by name.

## 1. Where this came from

Row F of `PLAN.md`; the design is its 2.5. A Parquet column with few distinct values holds codes and
one list of values. Rows 855 and 856 write every value out. This row gives the codes to those who
can use them: kernels, grouping, and every reader of a string.

**Done when** a dictionary chunk reaches a Varka node, a grouping and a residual expression as codes
wherever that is cheaper by the plan's costs; `s_few` and `key` of row 853 beat Spark; and every
answer equals the one with forms switched off.

**It is four parts.** The vector class, its accessors, decoding for a kernel, the costs in the plan
and "once a distinct value" with the results kept are milestone 11's rows 850 and 851, planned and
not built here (`VARKA-850.md` 3.6).

## 2. The admission check, done

1. **What milestone 11 gives.** `VarkaFormVector` with `plain`, `dictionary`, `oneValue` and `runs`;
   the producer owns all memory; `close` does nothing (`VARKA-850.md` 3.1). The evaluator runs a
   part over the distinct values and a null, keeps up to eight results by (part's key,
   `dictionaryId`), marks a value that declines so that only a live row with it declines the batch,
   and the kernel gathers the results by the codes (3.3, 3.8). `VarkaAcceptedForm` and the trait
   `VarkaFormSource` carry costs to the scan (`VARKA-851.md` 3.1, 3.2). So "answers kept while the
   dictionary stays", "error only if a live row has the value" and "decoding for everyone else" need
   no code here.
2. **What it leaves out**: strings. A record is given only for types of `VarkaLaneArrow.of`, and
   `VarkaFormDecode` decodes only those. So Spark's `length(s_few)` and milestone 10's
   `STRING_MATCH` would get plain values.
3. **A string column has no better form than codes, for anybody.** Reading a row's value through
   codes is one more load; writing the values out copies every byte. All accessors of the class
   decode. So for strings no agreement is needed and no cost is compared (3.3).
4. **Codes and the hash table.** `VarkaAggregateGroups.assign` (`VARKA-815.md`) writes one group
   number a row, and a group keeps its number until `clear()`, also when the table changes its kind
   (`VARKA-818.md` 2, point 2). A code means something only with its dictionary, a row group long,
   and two codes can be one value after rebasing. **So the table takes values and never codes.** In
   front of it an array from code to group number does what `PLAN.md` 2.5 wants, with nothing to
   merge at the end of a row group (3.4).
5. **What the reader has.** `DictionaryValues` reads codes into an `int[]` and checks each against
   the dictionary in the gather (`VARKA-855.md` 3.4). Codes without a gather need a check of their
   own.
6. **A dictionary that ends inside a chunk**: from some page on, values are plain. A batch can hold
   both kinds, and a vector has one form (3.2).

**What needs a run**: the scan's own price of a gather, and whether runs pay (section 6).

**If milestone 11's gate said no**, rows 850 and 851 are withdrawn but for 850a and the trait. Step
0 of 858a finds out: `git grep -n 'trait VarkaFormSource\|class VarkaFormVector' --
sql/core/src/main`. If a name is missing, build first, each as its own pull request under this row:

1. 850a by `VARKA-850.md` 8.1;
2. the trait by `VARKA-851.md` 3.2, with the fixed record of 3.1 below;
3. *once a distinct value, in a small form of this row's own*, about 500 lines. There is no graph
   that cuts a kernel and no node that decodes (parts f, b, g and c of row 850 are not built). So
   only a kernel that reads one column alone runs over the values and a NULL, as `VARKA-850.md` 3.3
   says: results kept by (kernel's key, `dictionaryId`), a value that declines found by halves and
   marked. The loop of 850a spreads the results through the codes. A batch with a live row at a
   marked value takes the row path; a pass over the codes finds such a row.

The lead is told before the first of them. Where the rest of this plan says 850c, it means this
third part then.

## 3. The design

### 3.1 The scan is a source of forms (858a)

- `FileSourceScanExec` gets a last argument `acceptedForms: Seq[VarkaAcceptedForm] = Nil` and
  `BatchScanExec` none: `ParquetScan` gets the field. Both answer `withAcceptedForms(forms)`:
  `FileSourceScanExec` mixes in `VarkaFormSource`; `BatchScanExec` too, and returns itself unless
  its scan is a `ParquetScan` whose choice is ours. The copy keeps its tags. A scan whose
  `parquetChoice.arrow` is false returns itself.
- `vectorTypes` names `VarkaFormVector` for the listed columns. Every batch keeps to it, on the
  bridge and for a partition column too: `VarkaFormVector.plain(...)`.
- `doCanonicalize` keeps the field, and `ParquetScan.equals` compares it: a scan that gives forms
  cannot stand in for one that does not.
- The fixed record, if there are no costs: `VarkaAcceptedForm.byValue(column)`, whose cost a row is
  1 for plain values, 0 for a dictionary and for one value, and -1, "not taken", for the other
  forms. For each column that a filter or a key reads. No record for others.

**Switch:** `spark.sql.codegen.varka.parquet.forms.enabled`, internal, true. False: the scan answers
`withAcceptedForms` with itself, and 3.3 gives plain columns.

### 3.2 A dictionary chunk as codes (858a)

    // in VarkaColumnReader
    void acceptForm(VarkaAcceptedForm form)       // before the first row group
    ColumnVector vector()                         // of the batch just read: form or plain

**The choice, once a row group and column**, when the dictionary page is loaded. Let `r` be the rows
wanted of the row group and `n` the dictionary's values. Codes, if

    r * byValuePerRow + n * perDistinct  <  r * (plainPerRow + GATHER)

`GATHER` is what the scan saves by not gathering, in picoseconds, one constant for 4 and one for 8
and 16 bytes, set in section 6. No dictionary page: plain.

**The choice, once a batch**: codes, if all pages that the batch touches are dictionary encoded.
Reading goes on as codes until a plain page comes; then the codes read so far are gathered into the
plain vector, and the batch ends plain, as all later ones do. *No use of the footer's list of
encodings*: it can only say what the pages say anyway.

- `DictionaryValues.readCodes(long dst, int n)`: dense codes as 32-bit ints. The greatest of the `n`
  is compared with the dictionary's size, unsigned, by lanes; past it: `PageFormatException`, as the
  gather gives today. `Spread.ints` moves them to their rows. The width stays 32 bits: a narrower
  one saves memory that is in the cache anyway and needs one more loop.
- `VarkaChunkDictionary` (new, `EJ/varka`): the distinct values as an Arrow vector of the column's
  own type, and an id from one `AtomicLong` of the JVM. It is made at the first batch with codes, by
  the column's own path from stored to Arrow form (`Widen`, and row 859's conversion) over the
  dictionary in place of a page. It has no null.
- **Who frees it.** The reader. A row group's end, or the first plain page, puts it on the list
  `retired`; the next `nextKeyValue()` frees the list before it reads, and `close()` frees the rest.
  So the batch that used it last stays whole until the next is asked for.
- **Codes vectors** belong to the column reader, are reused, and are charged as the others.
- **The scan's own filter** (row 857) reads its columns through the same method and gets forms too.
  Its evaluator evaluates once a distinct value by 850c. In `VarkaFilteredRowGroups` step 5, codes
  are packed as 4-byte values by `CompactRows`. If windows of one output batch differ in form, the
  codes that are there are gathered, as above.
- **Metric** `numDictionaryBatches`: column batches given as codes.

### 3.3 Strings as codes for everybody (858b)

- **Declared always.** With our reader, and the switch of 3.1 on, every `STRING` and `BINARY` data
  column is declared as `VarkaFormVector`, asked or not, and comes as codes wherever all pages of
  the batch are dictionary encoded, whatever the costs. This departs from "a form is agreed" of
  `PLAN.md` 2.5 and is safe: that rule is there because `ArrowColumnVector` would return a code for
  a value, and this class returns the value in each accessor.
- **Spark's operators** read it by `getUTF8String(row)`: a pointer into the dictionary, no copy.
  Generated code calls through the declared class, so there is one class at each call. Nobody may
  keep the pointer past the batch, as with every columnar source; `UnsafeRow` copies.
- **The batch's limit.** `VARKA-856.md` 3.4 shortens a batch whose strings would fill a vector. With
  codes nothing is written, so the limit is not asked, unless a plain page comes: then the codes are
  gathered under that limit, and the batch ends where it says. The rows left over are read again by
  the next batch as codes: the column reader keeps the codes that it has read and not used.
- **Kernels.** In `VarkaDerivedInput` each kind that comes from one string column (`STRING_MATCH` of
  row 820, `TRUNC_LEVEL`, `WEEKDAY`) is filled today row by row. With a form column of dictionary
  kind it is filled over `values()` once, kept by (kind with its parameters, `dictionaryId`) in the
  map of 850c with its cap of eight, and then spread by `VarkaFormDecode` through the codes. A value
  that the derived kind declines makes the batch take the row path only if a live row has its code:
  the fill notes such values in a bitmap, and the codes are looked up in it.
- **A node that forwards a string column.** `VarkaFilterExec` and `VarkaProjectExec` declare for it
  what their child declares, and hand the vector on if all rows pass. If some pass: the codes are
  packed by `CompactRows.fixed` into a vector of the evaluator's, under the same `values()` and id,
  and nothing of the strings is copied. Of a plain vector: as today, put into `plain(...)`.
- **Grouping by a string** without 3.4 reads through the accessors or, where row 820 reads Arrow's
  buffers, gets `VarkaFormVector.values()` for `PLAIN`, and a copy written out by the evaluator for
  codes: `VarkaFormDecode.strings(in, len, out)`, new. *Rule for each use of `getValueVector()` on
  such a column*: one of the two, or the accessor; `VARKA-850.md` 8.1, B0, point 1 lists the uses.

### 3.4 Group keys (858c)

`EJ/VarkaCodeGroups.java implements VarkaAggregateGroups`, around the real groups:

- `assign(batch, inputs, selected)`: if a key is not a bare column, or its vector is not a
  dictionary: the inner `assign`. Else for a key of `n` values an `int[n + 1]`, the last place for
  null, all -1 when the id is new. For each live row `g = groups[code]`; the numbers go where the
  inner one writes them, by a gather.
- **If any live row gets -1, the inner `assign` runs over the whole batch** and its numbers fill the
  array. It reads values: it is given a `ColumnarBatch` in which each key column that is a form is
  replaced by its decoded vector, from `VarkaFormInputs.column(i)` (850a), and for a string from
  `VarkaFormDecode.strings`. Nothing is decoded in a batch that has no -1. So there is no second way
  to add a group, a decline or a refusal of memory passes through unchanged, and the worst case is
  today's cost and one pass.
- **Several keys**, all of them codes: one index, `c1 * (n2 + 1) + c2`, and so on, if the product is
  at most 65,536 (256 KB of ints). Else the inner one.
- An array is used only if its size is at most the rows of the batch, or if the batch before had the
  same ids. Else filling it costs more than it saves.
- `clear()`, a change of an id, and the end of the task drop the array: after `clear()` group
  numbers start anew. `group(InternalRow)` and `key(int)` go to the inner one: a group added by the
  row path is found by the inner `assign` when its code comes first.
- **Two codes of one value** get one number, since the inner one is asked by value.
- Not used for `FLOAT` and `DOUBLE`: Spark wraps such a key in a normalization of zero and NaN, so
  it is no bare column.
- *Who asks for the form.* `VarkaColumnarRule`, where it builds the aggregate: for each bare key
  column of a type of `VarkaLaneArrow.of` the fixed record of 3.1, in place of the kernel's
  record if there is one: the hash that is saved is larger than a gather. Strings have it by 3.3.
- **Metric** `numCodeGroupedBatches`.

### 3.5 One value, and runs (858d)

- **`ONE_VALUE`.** Two cases. *No row of the batch is null*, by the levels or `REQUIRED`, and one
  repeated run of codes covers it: `CodeDecoder.oneRun(int n)`. Or *every row is null*, by the
  levels alone. Then the vector is `VarkaFormVector.oneValue(...)`, whose `isNull` speaks for all
  rows. A batch with some nulls keeps its codes, though the values that are there may be one run.
  Sorted keys, and columns with one value in a row group.
- **`RUNS`**, only if the trial of section 6 passes: `RunReader`'s repeated runs become ends and
  codes. Taken for a batch if there are at most a sixteenth as many runs as rows, a packed group of
  eight counting as eight. The levels must have no null in the batch.
- Both only for columns whose form was agreed (3.1), never for strings.

### 3.6 What is deliberately unchanged

Kernels, the graph, rules, op counts. Packed codes are row 862's. Codes do not leave an exchange or
a join: such nodes read rows. The writer. Plain chunks. The scan does not look for forms in plain
pages.

## 4. Files

- a: new `VarkaChunkDictionary`. Changed: `DataSourceScanExec`, `BatchScanExec`, `V2/ParquetScan`
  and its factory, `PF`, `VarkaParquetReader`, `VarkaColumnReader`, `VarkaFilteredRowGroups`,
  `DictionaryValues`, the bridge's vectors, `SQLConf`.
- b: changed: `VarkaScanVectors`, `VarkaColumnReader`, `VarkaKernelRunner.fill`, `VarkaFormDecode`,
  `VarkaFilterExec`, `VarkaProjectExec`, `VarkaFilterEvaluator`.
- c: new `VarkaCodeGroups`. Changed: the aggregate's evaluator, `VarkaColumnarRule`.
- d: changed: `CodeDecoder`, `VarkaColumnReader`.

Hand-kept lists: `FileSourceScanExec.doCanonicalize` and `ParquetScan.equals` (a); the metric lists
of both scans (a); `docs/sql-varka.md`, the reader's section (each part); `sql/varka/MAP.md` (c).
The configuration needs `build/sbt 'hive/testOnly *SparkConfigBindingPolicySuite'` (a).

## 5. Tests, and what each is for

The right answer is the same query with the switch of 3.1 off, and Spark's. **Each test asserts its
metric**, or the footer's encodings, so none passes on plain values. Files with a dictionary are
checked by `EncodingStats.hasNonDictionaryEncodedPages()`; a writer gives a dictionary up at 1 MB.

858a, `VarkaScanFormsSuite`, ours as `parrow`:

1. `typeByForm`: each type of 3.6 of `VARKA-855.md`, with 1, 7 and 5,000 distinct values, nulls none
   and a tenth and all, page versions 1 and 2; a filter and a projection over it.
2. `aDictionaryThatEnds` inside a batch: the row of the change is no multiple of the batch size, and
   the batches before it were codes. *Fails if codes read before the plain page are lost.*
3. `aNewDictionaryARowGroup`: value lists in another order in each of four row groups; same codes,
   other values. *Fails if results are kept under the wrong id.*
4. `theLastBatchOfADictionary`: take the last batch of a row group, whose dictionary is then on the
   list `retired`; read its values: right. Then ask for the next batch: the memory charged has
   fallen by the dictionary's size. *Fails if it is freed as soon as its last row is read, or
   never.*
5. `anErrorInAnUnusedValue`: ANSI, `10 / k` where 0 is in the dictionary and in no row that is read
   (a pushed range of rows leaves its page out): no error; and with it: Spark's error.
6. `theChoice`: with costs planted by a hook, codes on one side of the rule and plain on the other.
7. `notAgreed`: a scan under Spark's `ProjectExec` declares `ArrowColumnVector` for numbers.
8. `reuse`: two scans that differ in forms alone are not one exchange. `inTheScansFilter`: 857's
   test 9 on dictionary files, windows that differ in form too. `aCodePastTheEnd`: Spark's error.
9. `VarkaParquetMemorySuite` once more with forms.

858b, `VarkaStringFormsSuite`:

10. `sparksExpressions`: `length`, `upper`, `LIKE`, a join key, a sort, `collect`, whole-stage code
    on and off: equal, over a column with a dictionary, plain, and both. Bytes that are not UTF-8.
11. `aMatchOnceAValue`: `s IN (...)` of row 820; the count of filled values equals the distinct
    values and not the rows.
12. `forwarded`: a Varka filter that keeps all, some and no row, then `collect`, then a second Varka
    node on top. *Fails with a cast error if the declared class and the given one differ.*
13. `longValuesAfterCodes`: 856's test `longValues`, with the dictionary ending inside a batch: the
    memory stays under its limit and no row is lost or doubled.
14. `anUnknownLevelInTheDictionary`: `trunc(d, s)` where one value of `s` is no level.

858c, `VarkaCodeGroupsSuite` with an inner groups object that counts its calls, and
`VarkaGroupingSuite` over files:

15. Random keys, one to three, nulls, against the inner one alone; many row groups; a filter; the
    number of inner calls falls to one a dictionary for evenly spread keys.
16. `clearInTheMiddle`, `memoryRefusedInTheMiddle`, `theRowPathAddsAGroup`: each between two batches
    of one dictionary. *The first fails if the array outlives `clear()`.*
17. `twoCodesOneValue`: a `LEGACY` date file with 29 February and 1 March 1000 (after row 859; until
    then a dictionary with a doubled entry, made by hand).

858d: 1 to 5 again for sorted files and constant columns; a run that ends one row before the batch;
runs of nulls; one value with one null among the rows, first, in the middle and last (*fails if the
run of codes alone decides*); a `DOUBLE` sum over runs has Spark's bits.

## 6. The measurement

On row 853's files, arm `varka` against `spark`, and against `varka` with the switch off, in one
run, at both widths, by the command of `VARKA-855.md` section 6. Each part must time: *a* `key`,
`i_few`, `d_price`, `dt`, Q-wide, q6; *b* `s_few`, q1, Q-point; *c* q1, the cab query and the other
grouped ones; *d* the sorted files.

- `GATHER`: `VarkaScanBatchBenchmark` (855a) gets the lines "codes read" and "codes read and
  gathered", for 100 and 100,000 distinct values and 4, 8 and 16 bytes. *Rule*: the difference at
  100 values, the smaller of the two widths. The larger dictionary's misses are not counted, so the
  scan errs to plain.
- *A part merges if* no case is over 3% slower than with the switch off, and its own cases are
  faster; a slower case: profile, then raise its price in the rule, not a special case.
- *Runs (858d)*: `oneValue` merges by the rule above. For `RUNS` time `key` of the sorted file with
  codes and with runs, by a branch that is not merged. *Rule*: built if it is at least 1.2 times
  faster at both widths; else section 9 has the numbers and `RUNS` is dropped.
- After b, G3 for strings is judged: question 4 of `PLAN.md` section 7, answered (a).

### 6.1 Predictions, registered before the run

1. `s_few` gains the most of all columns, and beats Spark by the bit unpacking alone.
2. A bare comparison on `INT` with few values gains little: a compare costs less than a lookup.
3. Grouping by one `INT` key of few values gains nothing over row 818's directory, which indexes by
   value; strings and pairs of keys gain.
4. `RUNS` fails its rule on all but the sorted key.

## 7. Risks

1. *Memory read after it is freed.* Tests 4 and 9; and CI runs the suites with Arrow's bounds checks
   on, as today.
2. *A place that takes `getValueVector()` for values.* The rule in 3.3; 850a's list of uses; test
   12.
3. *Megamorphic calls* where a query reads forms and plain vectors at one place. Each column has one
   declared class; a run of the benchmarks after b shows it.
4. *Row 853's columns have friendly dictionaries.* `i_many` and `s_many`, whose dictionary ends, are
   timed too and may not lose.

## 8. Sequencing

| part | what | lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 858a | dictionary columns from the scan | 880 | 857c, 851 | 859 |
| 858b | strings as codes for everybody | 830 | 858a, 820b | 858c |
| 858c | group keys by code | 620 | 858a, 820c | 858b |
| 858d | one value; runs if they pay | 420 | 858a, 850d | 858b, 858c |

**Shared files.** 857f also changes `FileSourceScanExec`'s arguments, `doCanonicalize` and
`ParquetScan.equals`: whoever merges second adds the other's field to both. 859a changes how a
dictionary is loaded; if 858a comes first, 859a puts its conversion into `VarkaChunkDictionary`.

Step 0 of each part: the check of section 2 for the classes used, by `git grep`.

### 8.1 Part 858a: dictionary columns

**Title:** `[VARKA-858] Return dictionary columns as codes where a kernel gains`
**Branch:** `varka-858a-dictionary-columns`, from `master` after 857c and 851 merged
**Size:** about 880 counted lines: 400 of main, 480 of tests.

1. `readCodes`, `VarkaChunkDictionary`, the column reader with a hook in place of the plan.
2. The two scans, the declared classes, the bridge's `plain`; the filter's windows; the switch.
3. The lines for `GATHER`, a dispatch, the constant; tests; the benchmark; section 9.

### 8.2 Part 858b: strings

**Title:** `[VARKA-858] Leave strings in their dictionary until somebody reads them`
**Branch:** `varka-858b-string-codes`, from `master` after 858a and 820b merged
**Size:** about 830 counted lines: 370 of main, 460 of tests.

1. List every `getValueVector()` that can meet a string, and give each its rule in section 9.
2. The declaration and the reader; test 10. Then forwarding, test 12; derived inputs, 11 and 14.

### 8.3 Part 858c: group keys

**Title:** `[VARKA-858] Find a group by its key's code`
**Branch:** `varka-858c-code-groups`, from `master` after 858a and 820c merged
**Size:** about 620 counted lines: 230 of main, 390 of tests.

1. `VarkaCodeGroups` with tests 15 and 16 over the counting inner object; `git grep -n 'implements
   VarkaAggregateGroups'` shows what it wraps.
2. The aggregate's evaluator puts it around its groups if a key is a bare column that is declared as
   `VarkaFormVector`. Then the records in the rule, the metric, `VarkaGroupingSuite`, test 17.
3. Dispatch; section 9.

### 8.4 Part 858d: one value, and runs

**Title:** `[VARKA-858] Return a column that repeats one value as that value`
**Branch:** `varka-858d-one-value`, from `master` after 858a and 850d merged
**Size:** about 420 counted lines: 160 of main, 260 of tests; `RUNS`, if built, is a pull request of
its own, about 350.

1. `CodeDecoder.oneRun`, the vector, the tests; dispatch.
2. The trial of `RUNS` on a branch; its numbers and the answer of the rule in section 9; then, on a
   yes, `RUNS` by 3.5 with the same tests.

## 9. Outcome

Not started.
