# VARKA-896: Where the time goes when a query reads or writes text

*Planned on 1 January 2027. Varka was read at `a13b96683dc`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.*

`B` is `sql/varka/bench/src/main/java/org/apache/spark/sql/varka/bench`.

## 1. Where this came from

Row A of `PLAN.md`. The numbers that exist (`PLAN.md` 2.2) are whole queries that also build their
text, or kernels alone. Neither says what share of a query a conversion is, and no kernel can win
more than that share.

**Done when** the queries of 3.1 are timed three ways on the newest release of Spark and on Varka,
from cached columns and from Parquet, at 512 and 256 bits; and a committed table has, for each type,
its share, its bar for G3 or G4, and "build" or "do not build".

## 2. The admission check, done

1. **Only one harness runs on a downloaded Spark**: the surface driver, `DateSurfaceBenchmark` in
   `B` with `dev/varka_bench_surface.sh`. The classes in `sql/core` compare Varka with this build's
   own row path, which is not the newest release (G3 wants the release). The model is commit
   `f772d63d395`, which added the timestamp surface: about 380 lines over nine files.
2. **A table is a `TableShape`** (`B/DateSurfaceBenchmark.java:440`), an enum with five `switch`es:
   the name for the command line, the columns, the view, the filter's column and the provenance.
   `buildTable` then picks the builder.
3. **The sink may not read a string.** The driver writes a projection to the `noop` sink, which
   takes columnar batches. Varka would then hand over a column of text that nobody reads, while
   stock Spark has written each string into a row. G4 asks for "the strings read by the consumer".
   So the text surface needs another consumer (3.2).
4. **The checksum is ready for text**: `checksumQuery` uses `xxhash64`, which takes strings.
5. **Parquet input exists** (`--input parquet`), is refused for the math, count and timestamp
   surfaces (`dev/varka_bench_surface.sh`, the check after the list of benchmarks), and builds its
   file in `buildParquetTable` from `datesQuery` alone.
6. **The cached table must fit.** The driver refuses a run whose table does not stay in memory;
   `10^8` rows of the date table is the most that was seen to fit a runner (the workflow's text for
   `rows`). The table of 3.1 has about 290 bytes a row, so 20 million rows are 5.8 GB.
7. **The stock arm is Spark 4.3.0 today** (`STOCK_VERSION` in the workflows). By the time of this
   milestone it is another.

## 3. The design

### 3.1 The table and the queries

`varka_texts`, from hashes of the row id, every 31st row null, each value twice, as a text and
typed:

| typed column | text column | the text |
| :--- | :--- | :--- |
| `d`, `DATE`, 1970 to 2039 | `sd` | `2026-12-29` |
| | `sdp` | `12/29/2026` |
| `ts`, `TIMESTAMP`, the year 2024 without one hour, whole seconds | `sts` | `2024-12-29 10:15:30` |
| `tsf`, the same with microseconds | `stsf` | `2024-12-29 10:15:30.123456`, zeros at the end cut |
| `ts` once more | `stz` | `2024-12-29T18:15:30Z`, the same moment in UTC |
| `t`, `TIME(6)`, whole seconds | `st` | `10:15:30` |
| `l`, `BIGINT`, up to 9 digits and a sign | `sl` | `-48213377` |
| `m`, `DECIMAL(12, 2)` | `sm` | `-75.25` |
| `x`, `DOUBLE`, 1 to 15 digits with a point, 0 or from 0.001 to below 10 million | `sx` | `482.1337` |
| `d` | `sd1` | `2026-1-5`: no 0 in front of a month or day under 10 |
| `ts` | `stz0` | `2024-12-29T18:15:30+00:00` |
| `m` | `sm4` | `-75.2513`: two more digits, drawn from 00 to 49, so that it rounds to `m` |
| `xe`, `DOUBLE`, from 10 million on | `sxe` | `4.821337E8` |
| `xl`, `DOUBLE`, a result of a computation, from 0.001 to 10 million | `sx17` | `0.0032714205467505586`, 16 or 17 digits that count |

**The last five are timed on stock Spark alone, and have no bar.** Four are layouts that the first
plans left to Spark, and show what a user loses while such a column stays odd. `sx17` is read by row
903. The JDK takes about ten times as long for 17 digits as for three (section 3.3), so **the share
of doubles is the larger one of `sx` and `sx17`** where the stop is asked.

**What these files cannot say is how often a text is odd**, since Spark's own casts wrote them, and
no file of a user's was read. So whether a wider layout is built is decided by the cost section of
its row (899, 900, 902) and by the owner.

The texts are made by Spark's own casts and formatter from the typed columns, once, in the builder.
For `stz` that is the cast of `convert_timezone('America/Los_Angeles', 'UTC', ..)` over the local
time, with a `T` for the space and a `Z` at the end. `date_format` in the session's zone would move
the times that fall into its gap in March.
`d` has the years of the library's experiment, so that its numbers can be compared. The zone is
`America/Los_Angeles`, as for the timestamp surface. Two ranges are cut so that a text gives its
value back:

- The hour from 01:00 to 02:00 on 3 November 2024 comes twice there, and the text does not say which
  one it is. About one row in 8,800 would be drawn from the two. The builder moves those a day on.
- From 10 million on, and below 0.001, Spark writes a double with an exponent, as `1.2345678E7`,
  which is no text of row 903's list.

Each entry is three queries: **converted**, **carried** (the source column passed on) and **ready**
(the target column passed on):

| entry | converted | carried | ready |
| :--- | :--- | :--- | :--- |
| text in, 9 | `CAST(sd AS DATE)`, and `sts`, `stsf`, `stz`, `st`, `sl`, `sm`, `sx` to their types | `sd`, .. | `d`, .. |
| | `CAST(sts AS TIMESTAMP_NTZ)` | `sts` | the same value, a column more |
| wider text in, 5, stock Spark only | `CAST(sd1 AS DATE)`, and `stz0`, `sm4`, `sxe`, `sx17` | `sd1`, .. | `d`, `ts`, `m`, `xe`, `xl` |
| text out, 4 | `CAST(d AS STRING)`, and `ts`, `tsf`, `t` | `d`, .. | `sd`, .. |
| patterns in, 2 | `to_date(sdp, 'MM/dd/yyyy')`, `to_timestamp(sts, 'yyyy-MM-dd HH:mm:ss')` | `sdp`, `sts` | `d`, `ts` |
| patterns out, 2 | `date_format(ts, 'yyyy-MM')`, `date_format(d, 'MM/dd/yyyy')` | `ts`, `d` | a column more, `sdp` |
| filters, 2 | `count(*)` where `CAST(sd AS DATE) >= DATE'2005-01-01'`, and the same for `sts` | `count(sd)` | the filter over `d`, `ts` |

So the six types of `PLAN.md` are dates, timestamps, times, integers, decimals and doubles; the two
fractions, the `Z`, the NTZ cast and the filters are there because rows 900 and 898 decide by them.

### 3.2 The consumer

Every query of this surface ends in `queryExecution().toRdd().count()`. Each operator then gives
rows, and a string is copied into its row in every arm. The same consumer serves the typed columns,
so the third query is what the first would be with a free conversion. The sink of the other surfaces
stays theirs.

*Why not `max(length(..))`?* Written in one level, the conversion is part of the aggregate, and
there it is the input of another expression, which this milestone does not build (`PLAN.md` 1.2).
From a subquery it would be built, but the length and the maximum add a time of their own.

### 3.3 The shares and the bars

`dev/varka_text_shares.py`, plain Python with a self-test, reads the results files and prints one
table a CPU:

- *added* = converted - ready, *share* = added / converted, *carry* = carried - ready, for stock
  Spark;
- the bar of G3 and G4: **half the query** where the share is at least two thirds, else **a quarter
  of what is added**;
- what that bar means in nanoseconds a row, which is what a kernel's plan wants to know;
- "do not build" where the share is under a fifth on both CPUs.

A person may raise a bar in the table with a reason beside it, never lower it. The table is
`results/text-shares.md` in this folder, made by the script; the raised bars are a file it reads,
`results/text-bars.tsv`. That file marks the five wider entries "no bar". The ten times of `sx17`
are from FastDoubleParser's benchmark of the JDK's own parser, on an Intel i7-8700B with a JDK of 16
or so (the file's header names two): about 19 ns for `10.1` and 175 for 17 digits
(`JmhDoubleEmpirical.java:38` and :42).

### 3.4 What is deliberately unchanged

The other surfaces and their sink. Odd texts: how a kernel does with them is row 898's measurement,
and here every text is good. Other engines: row 910. `BOOLEAN` and `to_number` have no entry: the
first is a compare of one word that row 901 measures, the second is the last row, and row 908's plan
adds its entry.

### 3.5 Registered op counts

None: no engine code changes.

## 4. Files

| file | what | part |
|---|---|---|
| `B/Texts.java`, `B/TextSurfaceBenchmark.java` | entries of three queries | a |
| `B/DateSurfaceBenchmark.java` | `TableShape.TEXTS`, the builder for cache and Parquet, the consumer | a |
| tests beside them: `TextsTest`, `SurfaceTest` | section 5 | a |
| `dev/varka_bench_surface.sh`, `dev/varka_bench_merge.py`, `.github/workflows/varka-surface-benchmark.yml` | the name `text` in each of their lists | a |
| `dev/varka_text_shares.py` | 3.3 | b |
| `results/text-shares.md`, `text-bars.tsv`, and the surface's files under `sql/varka/bench/benchmarks` | the runs | b |

**Lists kept by hand:** the names of the surfaces in the shell script (its usage text too), the
merge script and the workflow's options.

## 5. Tests, and what each is for

- **`TextsTest`**: every query parses and runs over 1,000 rows on the Spark the module compiles
  against; *converted* and *ready* have the same checksum. **That is the test that matters**: if the
  two differ, the share is of another computation. It also catches a text that the cast reads in
  another way.
- **The columns are what the table says**: lengths of 10, 19 and, for `stz`, 20, no null but every
  31st, `stsf` of 19 to 26 bytes, `sd1` of 8 to 10, `stz0` of 25, and every `sxe` with an `E`. 1,000
  rows cannot show a fault of one row in 8,800. So the builder's expressions for `ts` and `x` also
  get values from the cut ranges and just beside them, and the test asserts that no `ts` is in the
  hour that comes twice and that no `sx` has an `E`.
- **The run checks itself**: before it times an entry, the driver compares the checksums of
  *converted* and *ready* over the whole table, and stops if they differ.
- **`SurfaceTest`**: the new shape's names, and that only this surface uses the new consumer.
- **The script's self-test**: shares of 0.19, 0.2, 0.66 and 0.67 on two CPUs; a missing file and a
  query with no partner are errors, not blanks.
- No entry is held to a kernel yet (`expectFused` false). The row that fuses one turns it.

## 6. The measurement

`varka-surface-benchmark.yml`, `benchmark=text`, `stop-after=run`, 20 million rows, 1 partition:

| dispatch | asks for |
| :--- | :--- |
| 1, 2 | `input=cache`, on a CPU with a 512-bit datapath and on the EPYC 7763 |
| 3, 4 | `input=parquet`, the same CPUs |

If the guard says that the table does not stay in memory, use 2 partitions, then 10 million rows,
and write down which. A share within 0.03 of a fifth or of two thirds is run twice more, and the
median counts. The shares for the verdicts are those of the cache; Parquet's are written beside
them, since a file adds reading to all three queries and makes each share smaller.

### 6.1 Predictions, registered before the run

1. In stock Spark the share is above half for every pattern and for each date or time to text.
2. For text in without a pattern it is above half for timestamps and near a half for dates.
3. It is near a third for integers and above a third for decimals and doubles. None is under a
   fifth.
   *What is known*: Spark's `TimestampNanosBenchmark` of 15 November 2026 (EPYC 7763, JDK 25) has
   288.1 ns for a query that makes and writes a timestamp and 201.2 for one that builds a text and
   reads it. Integers are the least sure: Spark reads them from bytes with no object. If they fall
   under a fifth, row 901 keeps its digits for rows 902 and 903, and its kernel is not built.
4. Carrying the strings costs more than carrying the typed column, by 2 to 6 ns a row.
5. From Parquet with Snappy each share is smaller by a third or more.
6. Varka with no kernel is within 1.1 times of its row path, since nothing here fuses.

## 7. Risks

1. *`toRdd().count()` is not a user's query.* It is the cheapest consumer that reads every value, so
   it makes shares larger than a query that goes on to do more. The bars are for that query, and the
   post has to say it.
2. *Whole-stage code drops an unused column.* `count()` on the RDD reads rows, and each is built
   before it is counted. `TextsTest` looks at the plan: the top has the one column.
3. *JIT differs between the three queries.* They run in one JVM after each other, warmed up each, as
   the driver does for its entries.
4. *A share moves with the release of Spark.* If the milestone starts long after the first run, run
   again.

## 8. Sequencing

Two parts. This row is the first of the milestone; nothing but the opening blocks it.

**Check again before you start:**

- `STOCK_VERSION`: the newest feature release, in the workflow and its download step;
- `TIME`: whether the release has it on by default, or the driver has to set
  `spark.sql.timeType.enabled` as `buildTimesTable` does;
- whether row 853 brought a better way to write and to time Parquet files (`VarkaParquetFiles`), and
  use it for the files then;
- whether the surface driver still has one table a run and the same `switch`es;
- whether strings of milestones 10 and 12 changed what "carried" costs on Varka. That is a finding
  for the table and no reason to change the queries.

- **896a**, `[VARKA-896] Time queries that read and write text on stock Spark`, branch
  `varka-896a-text-surface`, from `master`, about 670 lines: 360 of the surface, 240 of tests, 70 of
  scripts.
- **896b**, `[VARKA-896] Set the bar for each type of text`, branch `varka-896b-text-shares`, after
  896a, about 250 lines: the script, the four runs, the table, section 9. It also writes into
  `PLAN.md` 4 which rows are not built, if any.

The jar's tests: `mvn -q -f sql/varka/bench/pom.xml test`, in CI as for the other surfaces.

## 9. Outcome

Not started.
