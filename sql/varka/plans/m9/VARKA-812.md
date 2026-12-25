# VARKA-812: What a query costs before its first row

## 1. Where this came from

Row 809 compared Varka before and after a sync with Apache Spark, and `VarkaThroughputBenchmark`'s
Varka rows read slower after it. The sync carried a guard of row 809's on `date_add` and `date_sub`,
which explains some of that for their rows, but rows without either slowed too. The benchmark cannot
say whether a kernel or Spark's work around it is the cause. It times
a whole query over two million rows, from the SQL text to the write, and divides by the rows. A
Varka query of that size takes a few milliseconds, so what Spark does once a query is a large part
of the number, and nothing in the results says how large. The owner asked for larger tables beside
the existing ones on 25 December 2026.

## 2. The admission check, done

A probe of the same shape ran on the laptop on 25 December 2026. A query of one small batch took
about as long as the same query over two million rows, and ten times the rows took about three
times as long. So the check passed: at two million rows the fixed cost is most of a cheap Varka
row. It would have failed had the time a row been the same at both sizes. The laptop's figures
stay out of this file; the committed runs of section 6 replace them.

## 3. The design

### 3.1 Steps, and two sizes

`VarkaQueryCostBenchmark` has two parts.

- **Four sections of one query over one batch of 1,000 rows**, each on both sessions: parse and
  analyze; the same and plan; the same and run; parse, plan and write to `noop`. The difference of
  two of the first three is a step's cost. The fourth is the whole fixed cost as the throughput
  pays it.
- **Three projections over two and twenty million rows**: `date_add`, `year` and
  `year * 100 + month`. With a fixed cost `f` and a cost a row `r`, a section reads `f / rows + r`,
  so two sizes give both.

Three guards. Every projection must run as a kernel (`requireKernel`). Every cached table must be
whole in memory, since a table on disk times the disk and hides the fixed cost
(`sql/varka/skills/benchmarking.md`). And 1,000 whole queries on each session, in turn, come before
the first section, and each step runs as often: in a trial without them the first case paid for
compiling Spark's own code.

### 3.2 What is deliberately unchanged

- The cases of `VarkaThroughputBenchmark`: a new size there would end their history.
- The surface benchmark, which already fails a run whose fixed share is over 5%.
- The fixed cost itself. What of it Varka could save is a later row's question.

### 3.3 Registered op counts

None: no node and no kernel changes.

## 4. Files

| file | what |
|---|---|
| `sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaQueryCostBenchmark.java` | the benchmark |
| `sql/varka/plans/m9/rows/812.md` | the row |
| the results files of both widths | with the outcome, in a second pull request |
| `docs/sql-varka.md` | the fixed cost beside the throughput numbers, in the same one |

## 5. Tests, and what each is for

No suite: the guards of 3.1 fail the run itself.

## 6. The measurement

`VarkaQueryCostBenchmark` on an EPYC 7763 runner with JDK 25, at the default width and with
`-XX:MaxVectorSize=16`. The control is the baseline session's first two sections, which run the
same code as Varka's first.

### 6.1 Predictions, registered before the run

1. Parsing and analysis cost the two sessions the same, within 10%: Varka has no rule there.
2. At two million rows, more than half of the Varka time of `date_add` is the fourth section's.
3. Varka's lead over Janino on `date_add` at twenty million rows is at least twice its lead at two
   million.
4. The time a row of Janino changes by less than 15% between the sizes, since its rows cost far
   more than its fixed part.

## 7. Risks

1. The twenty million rows may leave the CPU's caches where two million stay, which raises `r` and
   makes the computed `f` too low. The fourth section measures `f` on its own, so the two can be
   compared.
2. Compiling may go on during the first sections in spite of the warm-up. Prediction 1 would then
   fail in the baseline's disfavour, since it runs first.

## 8. Sequencing

1. The benchmark, this plan and the row.
2. The two runs, their results files, the text of `docs/sql-varka.md` and section 9.

## 9. Outcome

Measured on 25 December 2026. The default width ran on an EPYC 7763 (run 51763438604). The run at
128 bits drew another CPU three times when it was pinned to the 7763, so it was run without the pin
and drew an EPYC 9V45 (run 51779315166). Each run compares two sessions on one machine, so its
ratios stand (they are the files' own, from times before rounding); no time of one run is compared with a time of the other.

| best time | Janino, 7763 | Varka, 7763 | gain | Janino, 9V45 at 128 bits | Varka | gain |
|---|---|---|---|---|---|---|
| one query over 1,000 rows, written | 9.4 ms | 8.9 ms | 1.1x | 5.4 ms | 5.1 ms | 1.1x |
| `date_add`, 2M rows | 73 ms | 9 ms | 7.9x | 40 ms | 5 ms | 7.9x |
| `date_add`, 20M rows | 661 ms | 26 ms | 25.7x | 369 ms | 19 ms | 19.4x |
| `year`, 2M rows | 79 ms | 12 ms | 6.8x | 47 ms | 8 ms | 6.2x |
| `year`, 20M rows | 714 ms | 42 ms | 17.0x | 413 ms | 35 ms | 11.9x |
| `year * 100 + month`, 2M rows | 88 ms | 13 ms | 7.0x | 55 ms | 8 ms | 6.6x |
| `year * 100 + month`, 20M rows | 794 ms | 46 ms | 17.2x | 481 ms | 43 ms | 11.2x |

The predictions of 6.1, on the 7763 and at 128 bits:

1. Yes. Parsing and analysis take 0.46 ms and 0.17 ms a query, the same in both sessions within 1%.
2. Yes. `date_add` over 2M rows takes Varka 9 ms and 5 ms, and one query over 1,000 rows 8.9 ms and
   5.1 ms.
3. Yes. Varka's lead on `date_add` grows 3.2 times and 2.4 times from 2M to 20M rows.
4. Yes. A row costs Janino 7% to 13% less at 20M rows, over the three projections and both runs.

So `VarkaThroughputBenchmark`, at 2M rows, mostly times the fixed cost in its fast Varka rows. A
change there is not a change of a kernel until a larger table shows it too. Row 809 looks for what
made the fixed cost higher after the merge of Apache Spark; these numbers are from after it.
