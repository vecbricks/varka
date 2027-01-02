# VARKA-910: The comparison, the post and the close

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or timed for this
plan.*

`J` is `sql/core/src/test/java/org/apache/spark/sql/execution`.

## 1. Where this came from

Row R of `PLAN.md`, goal G8. Each row timed its own kernel against Spark's row path in our build.
Nobody has yet held the finished build against the Spark that people download, or against other
engines.

**Done when** G3 and G4 have a verdict for each query of row 896 on two CPUs; Spark, Varka and the
other engines have cast the same columns on the same machines; the post is ready and shows the
losses too; the library's documents say what it reads and writes; and the milestone is closed.

## 2. The admission check, done

1. **The verdict needs row 896's surface once more**, with the kernels on. 896b writes the bars
   (`results/text-bars.tsv`) and times Spark's newest release; no row's plan runs the whole surface
   on the finished build.
2. **Another row brings the engines.** Row 853c builds `dev/varka_parquet_engines.py` and its pinned
   list, neither of which is in the tree yet, with DuckDB, Polars, DataFusion and Trino, and the
   owner allowed the four on 1 January 2027 (`m12/PLAN.md` section 7, question 13). Row 868b will
   add stock Spark as an arm. **ClickHouse is not in that list**: 910b adds it (3.3).
3. **Comet runs on Spark 4.2.1 only** in our workflow (`varka-accelerator-benchmark.yml`), and on
   neither 4.3.0 nor our build. So it cannot stand in one table with stock Spark's newest release.
4. **No engine publishes times for the casts of 3.2 with the CPU named**, in the twelve sources that
   the lead read. ClickHouse has times for the other direction, for writing a date, on an Intel
   i7-6700. Velox (`fd7678d9a`) and Trino (`4830c473211`) record times for reading one, with no CPU
   stated. Lemire is no engine, and their post of 1 July 2023 has 7.9 a time stamp of 14 digits
   against 46 for `strptime`, on an "Intel Ice Lake" server, without naming the unit. All are other
   texts, machines and years. So all numbers are our own.
5. **Rules for a comparison exist**: `m12/VARKA-868.md` 3.2, and the close in its 3.7.

## 3. The design

### 3.1 The verdict (910a)

`varka-surface-benchmark.yml` with `benchmark=text`, as `VARKA-896.md` 6 has it, on the EPYC 7763
and the EPYC 9V45, two runs each, on the last commit of the milestone's code.
`dev/varka_text_shares.py` holds each query against its bar. Every query gets a line in section 9:
met, or missed and by how much. A query of G5 that "loses" goes back to the row that owns its
kernel, and the close waits.

### 3.2 The comparison (910b)

`dev/varka_text_engines.py`, new, takes the engines, the pins, the warm-up and the check of answers
from `varka_parquet_engines.py` by import. The columns are in memory in each engine, so that no file
is timed: Spark's and Varka's cache, a DuckDB table, a Polars frame, a DataFusion memory table,
Trino's memory connector, a ClickHouse table of its `Memory` engine. 20 million rows, made once by
Spark into one Parquet file that all load. One thread.

Each query has a twin over the ready column, and **the number is the difference, in ns a row**: what
the conversion adds.

| | the query | its twin |
| :--- | :--- | :--- |
| T1 | `max` of `CAST(sd AS DATE)` | `max(d)` |
| T2 | `max` of `CAST(sts AS TIMESTAMP_NTZ)` | `max` of the column |
| T3 | `max` of `CAST(sm AS DECIMAL(12, 2))` | `max(m)` |
| T4 | `max` of `CAST(sx AS DOUBLE)` | `max(x)` |
| T5 | `max` of `to_date(sdp, 'MM/dd/yyyy')` | `max(d)` |
| T6 | `count(*)` by `CAST(d AS STRING)` | by `sd` |
| T7 | `count(*)` by `date_format(ts, 'yyyy-MM')`, the session in `UTC` | by the ready text |
| T8 | T1 over `2026-1-5` | `max(d)` |
| T9 | T2 over `2024-12-29T18:15:30+00:00` | as T2 |

They are fixed here, before anybody has timed them. **T8 and T9 are in it because others are fast
there and we may not be.** `max` and the key are over a subquery, as `VARKA-898.md` 6 asks. Each
engine has its own text of a query in the script's table, as `strptime` in DuckDB. A query that an
engine cannot do has a dash and the reason.

**What an engine does with a bad text** is a second table, made by the script and not from
documents: `2026-13-01`, `2026-02-30`, `2026-1-5`, a blank in front, `2026-01-05x`, the empty text
and `hello`, each through the engine's plain cast: a value, null or an error. A fast parser that
takes a month 13 does other work than Spark, and the reader must see that beside its time.

**How often, and what may be said**: `m12/VARKA-868.md` 3.2, word for word: three jobs a CPU on the
two CPUs; a ratio only if all three point the same way and it is over their spread; a cell with
another answer has no time; no "faster than DuckDB", but this query on this machine.

### 3.3 Which engines

The four of 2.2 beside stock Spark and Varka. **And ClickHouse**, by the owner's decision of 2
January 2027, since its fast parser of dates is the one that people name. It is by ClickHouse Inc.,
Apache 2.0, one file to download, fetched by the runner alone, at a pinned version with its SHA-256.
910b adds its line to the engines' `.tsv`. Comet is left out for 2.3.

### 3.4 The library's documents (L)

Each library part has added its own methods to `docs/USING.md`. L makes one page of them: a table of
all layouts that are read and written, with the accepted texts, the JDK call that each equals, and
what comes back for the rest; the README's table of speeds from the files of `bench/results`; the
package `numbers`; the example of a column with odd texts, where the caller asks the JDK for those
that were reported. Each example is run by `JavadocExamplesTest` or one like it. **A release is the
owner's step**, by `docs/RELEASING.md`.

### 3.5 The post (910c)

`sql/varka/plans/m14/POST.md`, in the first person, for people who have dates in text columns and
write no kernels. Up to 1,500 words, by the form of `m12/VARKA-868.md` 3.5: a number first, an "In
short" box, plain headings, one figure a section made from committed files, "How these were
measured" at the end.

| section | what it tells | its figure, from |
| :--- | :--- | :--- |
| the opening | one query, stock Spark and Varka | bars; 3.1 |
| Why is a date in text so dear? | what Spark does for one row | the shares; 896b |
| Eight dates at once | bytes to lanes, the layout's test, the digits | a drawing |
| What about the odd one? | the patch, and what 1% costs | 898f and 899b |
| And back to text | why the store costs more than the arithmetic | 905c |
| And the others? | our losses first, T8 and T9 among them | the two tables of 3.2 |
| How do we know that it is right? | all dates, all neighbours, the nights | none, or 909's counts |

**The opening is chosen by a rule**: the largest ratio of stock Spark to Varka among T1 to T7 on the
9V45, with the 7763's beside it. If none is above 1.5, "What about the odd one?" opens. A goal that
was missed is said in the first half of the post.

### 3.6 Before the close (910c)

One line each in section 9, with the run that shows it. A "no" goes to the lead.

1. *G1*: 909e's seven nights, and Spark's suites with Varka on. *G2*: 898f's rule, again with real
   kernels in 899b to 903c. *G3, G4*: 3.1. *G5*: 3.1 for row A's queries, whose texts are all good;
   for odd rows the sections of 899b to 908b at three widths, which have 0, 1, 10 and 100% for at
   least one function of each row; for long strings 898f's section. *G6*: the two tests that fail
   for a second load and a second writer. *G7*: each library part merged before its port; the
   exceptions are in `PLAN.md` 3.5. *G8*: 3.2.
2. Each plan of the milestone has an outcome, and each prediction is marked right or wrong, the
   wrong ones first.
3. Forms that lost are gone from the code, or have a width where they win.
4. `docs/sql-varka.md` lists the functions, the accepted texts, the configs `textCast` and
   `textWrite`, and the two metrics.
5. Open rows: none, or moved with the owner's word.

### 3.7 The close (910d)

The seven steps of `m12/VARKA-868.md` 3.7, with this milestone's names. The tag `varka-m14` is the
owner's step; the plan gives its text and command.

### 3.8 What is deliberately unchanged

Kernels and defaults.

### 3.9 Registered op counts

None.

## 4. Files

| file | part |
| :--- | :--- |
| library: `README.md`, `docs/USING.md`, `llms.txt`, a test for the examples | L |
| `sql/varka/bench/benchmarks`, `results/text-shares.md`, section 9 | a |
| `dev/varka_text_engines.py`, the engines' `.tsv`, `.github/workflows/varka-parquet-engines.yml` (an input `data=text`), results | b |
| `m14/POST.md`, the figures' scripts and SVGs | c |
| `sql/varka/plans/README.md`, `CHANGELOG.md`, the README, `sql/varka/skills/`, `PLAN.md` | d |

**Lists kept by hand**: a bullet in `sql/varka/.agents/tools.md` for the script; the README's list
of posts.

## 5. Tests, and what each is for

- **The script's `--self-test`** (b): the difference of a query and its twin with the spread of
  both; a job that points the other way; a changed answer; an engine with a dash. *Fails if a cell
  with another answer keeps its time.*
- **The plan is ours** (b): the arm `varka` asserts its Varka node in each of T1 to T9 and prints
  `text rows by Spark`. *Fails if the row path is timed under our name.* For T8 and T9 the count is
  printed beside the cell.
- **The dialects** (b): all engines give Spark's answer on 1,000 rows before anything is timed.
- **The quotes** (c): `python3 dev/varka_quote_check.py` over the post; each figure's script fails
  if it finds no line in its file.
- **The library's examples** (L) compile and give what the page says.

## 6. The measurement

910a: four runs by `VARKA-896.md` 6. 910b, three times for each CPU:

    gh workflow run varka-parquet-engines.yml -R vecbricks/varka -f pr=<n> \
      -f expected-cpu="AMD EPYC 9V45" -f data=text

### 6.1 Predictions, registered before the run

1. G3 is met for dates, timestamps and patterns, and missed for integers by the share alone.
2. T5 and T7 have the largest ratios to stock Spark.
3. At 512 bits Varka adds the least time of all engines in T1, T2 and T5. At 256 bits DuckDB is
   within 1.5 times of it in T1.
4. In T8 and T9 at least one engine is ahead of Varka, unless rows 899 and 900 built their trials.
5. Two engines or more give a value or null where Spark raises for a bad date.

## 7. Risks

- **The difference of two queries is noisy** where the cast is cheap. So a cell has its spread, and
  one whose spread is over a third of the number says "under" the upper end.
- **In-memory columns are not alike.** Trino's connector has pages, Polars has views of strings.
  Both the query and its twin pay for that, and the difference takes most of it out. The post says
  so.
- **The numbers age.** The post names commit, versions and date.

## 8. Sequencing

910a when 896 to 907 and, if built, 908 have merged. 910b after a and 868b. L after the library
parts of 901, 902, 903, 907 and 908 that are taken. 910c after b and 909e. 910d last, when the owner
has read the post.

**Check again before you start:** the version of ClickHouse to pin; whether 853c has merged, and how
868b left the engines' script; the newest stock Spark on that day; the trials of 899 and 900, which
decide what T8 and T9 show.

| part | title | lines |
| :--- | :--- | ---: |
| 910a | `[VARKA-910] Hold every text query against its bar`, branch `varka-910a-verdict`: results only | 50 |
| 910b | `[VARKA-910] Cast the same texts with Spark, Varka and five engines`, branch `varka-910b-engines` | 430 |
| L | `[VECHRONO-<issue>] Say in one page what is read and written as text` | 200 |
| 910c | `[VARKA-910] Write the post on dates in text`, branch `varka-910c-post`: one pull request, since a post is not split | 900 |
| 910d | `[VARKA-910] Close milestone 14`, branch `varka-910d-close` | 80 |

**Publishing the post and any word about it elsewhere are the owner's steps**, and so is the tag.

## 9. Outcome

Not started.
