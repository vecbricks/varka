# VARKA-867: Fuzzing, other readers, and two checks that stay

*Planned on 28 December 2026. Code was read at `6ff6da93472`; every `file:line` is of that commit.
Comet was read at `383ec5627` and Gluten at `90186c196`, both public. Nothing was compiled or run
for this plan.*
Folders are named as in `VARKA-854.md` and `VARKA-857.md`. Classes of rows 853 to 866 are used by
name.

## 1. Where this came from

Milestone row O (`PLAN.md` section 6; goals G1 and G5; items 120 and 163 of `m10/SCOPE.md`). Rows
854 to 866 test what their authors thought of, on files that Spark or parquet-java made. This row
looks for the rest: random files and filters each night, files from and to other engines, the tests
that other accelerators could not pass, a check that users can switch on, and a gate on speed.

**Done when** the fuzzers run each night with a limit of time, and a failure replays from two
numbers; Arrow, DuckDB, Trino, Polars and DataFusion read our files with equal rows, and we read
theirs; every test that Comet and Gluten exclude has a line that says what it does here; a share of
a user's files can be read by both readers and compared; and a case that is slower than with Spark's
reader fails a nightly run.

## 2. The admission check, done

1. **What the owner's laptop has.** Python 3.12 without `pyarrow`, `duckdb`, `polars`, `datafusion`,
   `fastparquet`, `pandas` or `numpy` (`importlib.util.find_spec` finds none); no `duckdb`, `trino`,
   `parquet-tools` or `coursier` command. There are source checkouts of Arrow, DuckDB, Polars,
   DataFusion and Trino, none of them built. parquet-hadoop 1.17.0, 1.17.1 and 1.18.1 are in
   `~/.m2` and 1.15.2 in Coursier's cache, and Spark 4.2.0 is unpacked with 1.17.0. So **without
   installing anything the laptop has parquet-java, as Spark's reader and by itself, and no other
   reader.** Everything else runs on GitHub's runners alone.
2. **How a runner gets the others.** Row 853c has `dev/varka_parquet_engines.tsv`: engine, version,
   URL, SHA-256, and Python packages by `--require-hashes`. It names DuckDB, Polars, DataFusion and
   Trino. **PyArrow is missing there** and G5 names Arrow. Spark's own CI already installs PyArrow
   (`dev/requirements.txt:6`), without a pin. The row adds a pinned line for it, and one for
   `apache/parquet-testing`, a collection of files, damaged ones among them. Publishers and licences
   are in question 13 of `PLAN.md`. **The owner said yes to all six on 1 January 2027**, so 867c
   waits for it no longer.
3. **What there is to build on.** `varka-fuzz.yml` runs each night on `vecbricks/varka`, one JVM a
   core, seeds from the date; its last job, `report-failure`, opens an issue for the jobs that its
   `needs` names. `VarkaKnownFailures` keeps the list of failures that a row owns.
   `varka_parquet_suites.py` and its job (854d) give a report of every Parquet test that ran.
4. **What others exclude**, in their tests for Spark 4.2 and 4.1:
   - Comet (`dev/diffs/4.2.0.diff`): under `datasources/parquet` ten tests and the whole of
     `ParquetRebaseDatetimeSuite`. Its user guide lists known issues of its reader and its writer
     besides (`docs/source/user-guide/latest/parquet.md`, "Known Issues").
   - Gluten (`gluten-ut/spark41/.../VeloxTestSettings.scala`): about 120 lines with `exclude` under
     its Parquet suites, about half of them conversions of types in `ParquetTypeWideningSuite`.
5. **Two readers' batches do not line up**, as `VARKA-854.md` 3.4 found, and our reader drops rows
   in the scan. So shadow checking cannot compare "every thousandth batch", as item 163 says. Its
   unit is one file split, and it compares the rows that pass the filters (3.5).

## 3. The design

### 3.1 The reader's fuzzer (867a)

`J/VarkaParquetFuzzSuite.java`, new, with `J/VarkaParquetCases.java`, which makes a case from two
numbers and nothing else:

    record Case(long seed, int number, List<Column> columns, int rows, Layout layout,
        String filter, Map<String, String> settings) {}
    static Case of(long seed, int number)
    Dataset<Row> rows(SparkSession session)
    void write(SparkSession session, Path directory)

- **Drawn with** `new SplittableRandom(seed * 1_000_003L + number)`, in a fixed order. No clock, no
  hash of an object, no thread.
- **Columns**: 1 to 8, of all types of `VarkaParquetChoice.supports`; values from pools: few and
  many distinct, sorted, runs, all equal, the ends of the type, both zeros and four NaNs, days on
  both sides of 1582 and of 1970, strings of 0, 1, 11, 12, 13 and 200 bytes, bytes that are no
  UTF-8; nulls none, all, a tenth, in runs; nullable or not.
- **Rows**: 0 to 20,000, with borders of 4,096 drawn often. **Layout**: one to three files; block,
  page and dictionary sizes from a few hundred bytes up; both versions; each codec; dictionary off;
  page index present or cut out.
- **Who writes**: Spark's writer; parquet-java by itself through `ExampleParquetWriter`, for what
  Spark never writes (`BYTE_STREAM_SPLIT`, unsigned and `TIME` in milliseconds, decimals in other
  forms, a dictionary that is given up in the middle of a chunk); a file marked as of Spark 2.4.8.
- **Filters**: none, or one to four conjuncts over the columns: comparisons with a value of the
  pool, `IN`, `IS NULL`, `OR`, `year(d) =`, `year(d) <=>`, `month(d) =`, two columns; none that can
  raise.
- **Settings**: ANSI, time zone, rebase mode, v1 or v2, pushdown, page index, `filterFirst`, Spark's
  late reading, case sensitivity, warm-up off, so that a new kernel serves at once.

**The oracle** is Spark's reader over the same files with `spark.sql.parquet.filterPushdown=false`
and `spark.sql.parquet.impl=spark`: rows as a multiset, bits for `FLOAT` and `DOUBLE`. Ours is asked
by the configuration `varka`, since old and odd files may cross the bridge.

**That it was our reader.** `VarkaParquetCases` says for each case, from what was drawn and by a
list of its own, `boolean oursReads()`: false for the lines of `VARKA-855.md` 3.6 that still stand.
Where it says true, `numVarkaFiles` of the scan must be over 0 and `numBridgedFiles` 0, or the case
**fails** (a scan that opened no file has neither and is counted apart), however right its rows are.
The run counts the others by reason and fails if they are over a fifth of the cases, or if no case
at all was ours.

If the oracle raises, which only a rebase mode `EXCEPTION` over old days can do here, ours either
raises the same class or gives rows; the second is counted and not compared (question 6 of
`PLAN.md`).

**A failure** prints `parquet-fuzz seed=<s> case=<n>` and is then made smaller: columns, conjuncts
and halves of the rows are taken away while it still fails, for two minutes at most. The log has the
smaller case as its record and as SQL. **Replay**: `-Dvarka.parquet.fuzz.seed=<s>
-Dvarka.parquet.fuzz.case=<n>` runs that one. The line is also printed *before* each case and
flushed, so a JVM that dies names its case.

**Known failures.** `VarkaKnownFailures.LANES` gets `parquet-read` (867a) and `parquet-write`
(867b); a line needs a row that owns it, as today. The signature is a kind (`rows differ`, `raised`,
`not ours`, `died`) and a text: type, filter and encoding of the smallest case, or the exception's
class. **Each lane has its own replay**, as the two suites of today have: they pass a lane that they
do not know as still failing, so a line without a replay would stay for ever.
`VarkaParquetFuzzSuite.everyKnownFailureStillFails` runs each `parquet-read` line's case again, by
seed and number, through `VarkaKnownFailures.stale`, and fails if one passes or fails in another
way; `VarkaParquetWriterFuzzSuite` has the same for `parquet-write`. A case that kills the JVM is
replayed in a child. `VarkaKnownFailuresSuite` gets `everyLaneHasAReplay`: a map in
`VarkaKnownFailures`, from lane to the suite that replays it, must have each lane of `LANES`.

**Time.** On a pull request 60 cases of a fixed seed. At night a job of its own in `varka-fuzz.yml`,
`parquet-fuzz`, `timeout-minutes: 75`: one JVM a core, every second with `-XX:MaxVectorSize=16`,
each with `-Dvarka.parquet.fuzz.seconds=2400`, which stops the loop **between** cases; seeds as the
IR fuzzer's, date and core. The number of cases done is in the summary. Cases are numbered, so what
a case holds does not depend on when it ran. The job is added to the `needs` of `report-failure`.

### 3.2 Damaged files, and our writer (867a, 867b)

**Damaged files** (867a). A case's file is changed: cut short, one to three bytes changed in the
footer or in a page, a kilobyte of zeros. Checksums are off. **Nothing is compared with Spark**:
which rows a damaged file gives is nobody's promise. What is required: the JVM lives, the query ends
within 60 seconds, an error is an `IOException` or a `RuntimeException` that `ignoreCorruptFiles`
understands, and nothing is charged or open afterwards. They run in a child JVM
(`VarkaChildJvm.run`), 200 files a JVM, so that a crash is a failed test with a case number and its
`hs_err` file kept.

**Our writer** (867b). The same cases, written by row 865's writer with drawn settings, with
partitions, limits of records and concurrent writers at times. **The oracle is the drawn rows**, not
what came back from one of our classes: read by parquet-java alone, by Spark's reader with pushdown
on and off, and by ours. The bounds of each page and chunk are held against the rows by the loop of
`boundsHoldEveryValue` (`VARKA-865.md` 5, test 7).

`VarkaParquetCases` also says `boolean oursWrites()`, by a list of its own that repeats the declines
of `VARKA-865.md` 3.2 and 3.5. **The extra key must be in every file where it says true and in none
where it says false**; else the case fails before its rows are looked at. Declined cases are counted
by reason; over a fifth of all, or no case of ours, fails the run.

### 3.3 Other engines (867c)

`dev/varka_parquet_exchange.py`, new, and a job `exchange` in 853c's workflow: each Saturday, by
dispatch, and dispatched on every pull request that changes the writer.

**What is compared is one text form of each value**, made by each engine or from its Arrow table:
integers and decimals as digits, `FLOAT` and `DOUBLE` as the hexadecimal digits of their bits, dates
as days, times and timestamps as microseconds, strings and binary as hexadecimal. A line a row, in
order of a row number that every file has.

- **Ours to theirs.** `J/benchmark/VarkaParquetExchange.java`, a `main`, writes 200 cases of 867b
  and `wide` with 5,000 rows, by our writer, only cases with `oursWrites()`, the extra key asserted
  in each file, and beside each file the text of the drawn rows, which Spark's reader is not asked
  for. PyArrow, DuckDB, Polars, DataFusion and Trino read each. A type that an engine does not have
  (`INT96` out of its range, an interval as an integer) is a line of a table in the script with the
  reason; the script prints how many cells were compared.
- **And with a filter**, since a wrong bound shows only there: for each file and three columns `=`,
  `>=` and `<` with values that occur, both zeros among them. Each engine's answer must equal the
  same condition over the text.
- **Theirs to ours.** The four Python packages and Trino write the same drawn rows, with their
  defaults and with a short list of options (version 2, no dictionary, `BYTE_STREAM_SPLIT`, small
  pages, no statistics). Our reader and Spark's read them; the oracle is the text. A file that
  crosses the bridge is printed with its reason and needs a line in the script's table.
- **`parquet-testing`**, at a fixed commit: each file of `data/` that Spark's reader can read, by
  both; each of `bad_data/` by the rule for damaged files. The job fails if our decoders read no
  file of an engine or of `data/`.

### 3.4 What others exclude (867d)

`sql/varka/spark_suites/parquet_others.tsv`, new: engine, its commit, suite, test, state, reason.
One line for each test that Comet or Gluten excludes from Spark's Parquet suites and for each of
Comet's known issues of flat columns. States:

- `passes`: `varka_parquet_suites.py check` requires that the night's report has this test, run with
  our reader (for a writer's issue: with our writer), and passed. A test that did not run fails.
- `spark`: it is on 854's excluded list, with its reason there; the script checks both ways.
- `not here`: nested columns, or a test that this Spark does not have. The script checks that no
  test of that name ran.

**The known issues are tests of ours**, `J/VarkaParquetOthersSuite.java`, one method each, named
after the issue: dates of the old calendar; `INT96` before 1677 and after 2262; a `STRING` that is
no UTF-8; a millisecond value too large for microseconds; an `INT` read as a type that Spark
refuses; a `DATE` read as a year-month interval; a field id that matches one column while the name
matches another; a write that must keep `outputTimestampType`, `writeLegacyFormat`, block and page
sizes; a write with no partition that must leave one file with the schema. Each against Spark's, and
each asserts who worked: `numVarkaFiles` or the extra key, or, where the choice is Spark's by
design, the reason's text.

The list is made once, by hand, with a script's help; when a new release of either is out, nobody
has to follow. The commit is in the file.

### 3.5 Shadow checking (867e)

`spark.sql.parquet.reader.varka.checkShare`, a double from 0 to 1, default 0. For a file split that
is drawn, by a hash of its path, its start and the task attempt's id,
`EJ/varka/VarkaShadowCheck.java` reads it with Spark's reader too:

    final class VarkaShadowCheck extends RecordReader<Void, Object> {   // wraps ours
      VarkaShadowCheck(RecordReader<Void, Object> ours, Supplier<RecordReader<Void, Object>> sparks,
          List<Expression> filters, StructType columns, Metrics metrics)
    }

- Ours runs as always, with its skipping and its filter in the scan. Spark's has the same columns
  and **no pushed filter**, so it returns every row of the split in the file's order.
- Both sides go through the scan's own filters (`dataFilters` and the scan's storage filters, bound
  and interpreted, `Predicate.createInterpreted`). **The rows that pass must be the same, in the
  same order**: rows that we left out are allowed to be missing only if they fail a filter. When
  ours gives a batch, each of its passing rows is compared with the next passing one of Spark's;
  when ours ends, Spark's must have no more.
- One batch of each side is held. Ours is compared before it is handed on, and is not changed.
- A filter that raises on a row ends the check of this split, as "not checked": who raises first is
  not a question of the reader. A `LIMIT` that stops the scan ends it too, without a verdict.
- **A difference does not stop the query**, as item 163 asks: metric `numDifferentFiles`, and one
  error line a file with path, split, row number, column, type and the settings of our reader. The
  two values are in the line only with `spark.sql.parquet.reader.varka.checkLogsValues`, false,
  since a user's data does not belong in a log unasked. Further differences of the file are counted
  only.
- `numCheckedFiles` counts the splits compared to their end. Bridged files are not drawn.

Writing has its own check (`VARKA-865.md` 3.9), which does stop the task: a wrong file would stay.

### 3.6 The nightly gate (867f)

`.github/workflows/varka-parquet-gate.yml`, new, each night on `vecbricks/varka`: row 853's three
classes with the arms `spark` and `varka`, a quarter of the rows, Snappy, on whatever CPU comes;
867b adds the cases of `VarkaParquetWriteBenchmark`. The runs are those of `PLAN.md` 6.1, by
`VarkaTrialRuns` with `-Dvarka.trial.starts=3`, a property that this part adds (default 5).
`J/benchmark/VarkaParquetGateBenchmark.java`, new, is the `Trial` (`VARKA-861.md` 3.8). `prepare`
writes the files; `cases` gives one `Case` a query of 853, `base` with the settings of the arm
`spark` and `now` with those of `varka`, both returning the query's rows, which the class compares.
It extends no benchmark base and calls the static methods of `VarkaParquetFiles`. A query that the
strict name refuses is left out and printed `bridged <name>`.

`dev/varka_parquet_gate.py` reads the `start` lines, not the verdicts. **It skips a start whose `N`
is over 0.05** for that case; the class has made up for it with another. A case with fewer than
three starts that count is printed as `noisy` and not judged; the summary counts them. A `bridged`
query fails unless the list below has it with the word `bridged` in place of a ratio. A case
**fails** if `r > 1 + max(0.03, 2 * N)` in all three starts that count, and it is not in
`sql/varka/spark_suites/parquet_slower.tsv`: case, CPU, ratio, the row that owns it. A listed case
fails when it is more than 0.10 above its listed ratio in all of them. A listed case that is faster
in all three is printed as "may go"; it does not fail, as another CPU may come tomorrow. The case is
asked in all starts because a night has one CPU and about a hundred cases, and one false alarm a
week would teach everybody to look away.

It says nothing about G3, which is judged on two pinned CPUs by the rule of `PLAN.md` 6.1.

### 3.7 What is deliberately unchanged

Both defaults. The IR fuzzers. Item 120 for kernels, which is milestone 9's row 680. Nested columns.
No SMT proof is added: the unpacking kernel's is row 855's. No op count changes.

## 4. Files

- a: `VarkaKnownFailuresSuite` (changed); `J/VarkaParquetCases.java`,
  `J/VarkaParquetFuzzSuite.java`, `J/VarkaDamagedFilesSuite.java` (new); `VarkaKnownFailures`,
  `sql/varka/fuzz/known_failures.tsv`'s header, `varka-fuzz.yml` (changed).
- b: `J/VarkaParquetWriterFuzzSuite.java` (new); `varka-fuzz.yml`.
- c: `dev/varka_parquet_exchange.py`, `J/benchmark/VarkaParquetExchange.java` (new);
  `dev/varka_parquet_engines.tsv`, 853c's workflow (changed).
- d: `sql/varka/spark_suites/parquet_others.tsv`, `J/VarkaParquetOthersSuite.java` (new);
  `dev/varka_parquet_suites.py` (changed).
- e: `EJ/varka/VarkaShadowCheck.java`, `J/VarkaShadowCheckSuite.java` (new); `SQLConf.scala`, `PF`,
  `V2/parquet/ParquetPartitionReaderFactory.scala`, the scans' metrics (changed).
- f: `dev/varka_parquet_gate.py`, `J/benchmark/VarkaParquetGateBenchmark.java`, the workflow,
  `parquet_slower.tsv` (new); `VarkaTrialRuns` (changed).

Hand-kept lists: `sql/varka/.agents/tools.md`, a bullet for each script; the docs job of
`build_and_test.yml`, a step for each `--self-test`; `docs/sql-varka.md`, "Checking a share of your
files" (e); `SparkConfigBindingPolicySuite` for the two configurations. No new workflow can be
dispatched before it is on the default branch: use a temporary `push` trigger, as 854d does.

## 5. Tests, and what each is for

**A fuzzer that cannot fail is worth nothing**, so each part plants a fault first. **No main code
gets a seam for it**, so a normal run pays nothing: a reader or writer with a fault is imitated by
its result. Our side is given files, or rows, that are changed in the test tree in the way the fault
would change them, while the oracle keeps the right ones. The places are:

- `VarkaParquetCases.plant(Fault fault, Path files)` (867a) and `...plantRows` (867b), test tree;
- the constructor of `VarkaShadowCheck`, which takes both readers (867e): the test passes one that
  errs;
- `ParquetFileWriter.writeDataPage`, parquet-java's public method, by which a test writes a file
  with any bounds it likes (867c);
- the main method of the child JVM (867a), test tree.

1. (a) `findsPlantedFaults`, over the 60 cases of the fixed seed, our side reading files changed by
   `plant`: `BORDER`, the first value of the second page is that of the row before, by the file's
   offset index; `ZERO`, rows of `-0.0` are gone if the filter compares with a zero; `NULL`, a null
   in the last group of eight rows is a value. Each must be found within the 60 cases, or the pools
   are changed until it is; the number of cases that a fault touched is asserted to be over zero.
   `NOT_OURS`, our side runs with the configuration `spark`: every case with `oursReads()` fails.
2. (a) `aCaseIsTwoNumbers`: the same case made twice in two JVMs with other default time zones and
   locales: the same bytes of the record's text and the same rows.
3. (a) `coversEveryType`: over 2,000 cases, made and not run: each type, codec, version, value pool,
   layout and kind of filter at least 20 times. `shrinks`: a planted fault in one column ends with
   that column alone.
4. (a) `VarkaDamagedFilesSuite.aCrashIsAFailure`: a planted `Runtime.halt` in the child fails the
   test and names the case; a planted endless loop is ended at 60 seconds.
5. (b) `findsPlantedFaults` for the writer. Rows handed to it differ from the drawn ones: the last
   row of the first row group is missing; a value whose code would be over 255 is its neighbour in
   the dictionary. The loop over bounds gets the bounds of the page before, as its argument.
   `NOT_OURS`: the configuration `spark`, where every case with `oursWrites()` fails.
6. (c) `--self-test` over made-up texts: another value, a missing row, a cell that an engine has no
   type for; and a file that the test writes with a greatest value that is too small must be
   reported by the filter step in at least one engine that prunes. The number of compared cells is
   above zero for each engine and type.
7. (d) The script's self-test: a `passes` line whose test failed, did not run, or is excluded by
   854.
8. (e) `VarkaShadowCheckSuite`, share 1: `aWrongValueIsReported`, a reader that changes one value,
   given as `ours` to the constructor: metric, log line with row and column, no value; with the
   second key, the values. `aLostRowIsReported`: a reader that leaves out a row group that the
   filter needs. *Fails if Spark's side is read with the same pushed filter.* `noFalseAlarm`: the
   cases of 867a with a share of 1: no difference reported, filters, `LIMIT`, NaN and both zeros
   among them, and `numCheckedFiles` over zero in at least half of them. `aFilterThatRaises`. v1 and
   v2. `nothingLeft`: memory after an error on either side.
9. (e) `theDraw`: a share of 0.001 over 100,000 made-up splits draws 50 to 200.
10. (f) `--self-test`: a slow case in three starts, in two, a listed one, a listed one that got
    worse, one slow only in a start with `N` of 0.06, a case with two starts that count, a results
    file with a missing case and one with a `bridged` case that is not listed; the last two fail.
11. (a, b) `everyKnownFailureStillFails` with a made-up list: a line whose case passes is stale.
    `everyLaneHasAReplay`. *Fails if a lane is added and no suite replays it.*

## 6. The measurement

The gate measures; the rest does not, but for one number: `trips` with a share of 0, 0.01 and 1 on
the EPYC 7763 (`VarkaParquetTripsBenchmark`, one more section). Recorded in `docs/sql-varka.md`.
*Rule*, by a small `Trial` in one JVM: `base` with a share of 0, where nothing is drawn, and `now`
with 1e-12, where every split is drawn and none is chosen. If a query loses by `PLAN.md` 6.1, the
draw moves to the planning of the scan.

The first week of the fuzz job is read by the builder of 867a: cases a night, seconds a case, what
it found. If a JVM does under 500 cases a night, the largest number of rows is halved.

### 6.1 Predictions, registered before the run

1. The reader's fuzzer finds at least one wrong answer in the first week, in filters over old
   calendars or at page borders.
2. At least one engine refuses or misreads a file of ours: `INT96`, or decimals with
   `writeLegacyFormat`. If it does the same with Spark's file of the same rows, it is a line of the
   table and not a bug of ours.
3. All tests on Comet's list but the nested ones pass; of Gluten's conversions all pass, as Spark's
   own rule decides there.
4. Checking costs about the read time of Spark's reader: a share of 1 more than doubles a scan.

## 7. Risks

- **Red nights for old reasons.** Known failures are listed with an owner; the gate asks three
  starts.
- **A pinned engine has a bug.** The same file from Spark's writer is always tried beside ours, so
  the script can say "with both".
- **Third-party code on a runner.** Pinned by hash, no secret in the job (`permissions: contents:
  read`), and nothing of it is in what we ship.
- **The check of a user's files slows a cluster**: off by default, and the page names the cost.

## 8. Sequencing

| part | what | lines | waits for | side by side with |
| :--- | :--- | ---: | :--- | :--- |
| 867a | the reader's fuzzer, damaged files | 960 | 855d, 857c | 867d, 867f |
| 867b | the writer's fuzzer | 420 | 867a, 865h, 866a | 867e |
| 867c | five engines, both ways | 820 | 867b, 853c | 867e |
| 867d | what others exclude | 420 | 854d, 859b, 865h | 867a |
| 867e | shadow checking | 720 | 867a, 859a | 867b, 867c |
| 867f | the nightly gate | 460 | 853b, 855d, 861a | 867a |

867a is worth most early. Later rows add their types and settings to the pools with each merge; a
row that adds a kind of file and no line in `VarkaParquetCases` is not finished.

### 8.1 Part 867a

**Title:** `[VARKA-867] Compare random Parquet files and filters with Spark every night`
**Branch:** `varka-867a-parquet-fuzz`, from `master` after 855d and 857c merged
**Size:** about 960 counted lines: 860 of tests, 100 of workflow. If it passes 1,000, the damaged
files with test 4 are a pull request of their own right after it.

1. `VarkaParquetCases` with tests 2 and 3; the suite and its loop, replay and shrinking; test 1.
2. The damaged files, test 4.
3. The job, in `report-failure`'s `needs` too; two dispatches; section 9.

### 8.2 Part 867b

**Title:** `[VARKA-867] Write random tables and read them back by three readers`
**Branch:** `varka-867b-writer-fuzz`, from `master` after 867a, 865h and 866a merged
**Size:** about 420 counted lines, all of tests and workflow.

1. The suite with test 5; the second half of the night's time goes to it.
2. The write cases in the gate, if 867f is merged; else 867f adds them.

### 8.3 Part 867c

**Title:** `[VARKA-867] Exchange Parquet files with five other engines each week`
**Branch:** `varka-867c-parquet-exchange`, from `master` after 867b and 853c merged
**Size:** about 820 counted lines: 480 of Python, 230 of Java, 110 of workflow.

1. `git grep -n "^pyarrow" dev/varka_parquet_engines.tsv`; add the two pins. The owner
   allowed them (question 13, 1 January 2027); read the licence of each again at the pinned version.
2. The text form, for each type and engine, with test 6; ours to theirs; the filters; theirs to
   ours.
3. Dispatch; the table of what an engine cannot read; section 9.

### 8.4 Part 867d

**Title:** `[VARKA-867] Run what Comet and Gluten exclude from Spark's Parquet tests`
**Branch:** `varka-867d-others-exclusions`, from `master` after 854d, 859b and 865h merged
**Size:** about 420 counted lines: 100 of Python, 170 of tests, 150 of list.

1. Make the list from both sources at the commits above; where a newer release has more, take that
   and its commit.
2. The states with test 7.
3. The suite of known issues.

### 8.5 Part 867e

**Title:** `[VARKA-867] Check a share of a user's files against Spark's Parquet reader`
**Branch:** `varka-867e-shadow-check`, from `master` after 867a and 859a merged
**Size:** about 720 counted lines: 300 of main, 420 of tests and documentation.

1. The class with tests 8 and 9 over v1, then v2.
2. The benchmark's section; dispatch; the page.

### 8.6 Part 867f

**Title:** `[VARKA-867] Fail a night in which a Parquet read is slower than Spark's`
**Branch:** `varka-867f-parquet-gate`, from `master` after 853b, 855d and 861a merged
**Size:** about 460 counted lines: 200 of Python, 90 of workflow, 130 of Java, 40 of list.

1. The property, the script with test 10, the workflow.
2. Three nights by dispatch; the list is filled from what loses in all of them, each line with the
   row that owns it; section 9.

## 9. Outcome

Not started.
