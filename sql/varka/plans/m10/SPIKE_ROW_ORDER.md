# Spike: order rows once, use the order many times

31 December 2026, on the owner's word of that day. It belongs to item 178 of milestone 10's
catalogue (`SCOPE.md`; the item is on the branch `varka-m10-order-items` until that merges). This
file holds the question, the rule, what each experiment measures, a prediction for every arm written
before any run, and the tables for the outcome. No production code changes.

## 1. The question and the rule

Sorting a batch for one expression does not pay: `CAST(ts AS DATE)` over ten years in no order costs
about half a nanosecond a row more than over one year, and a sort costs far more than that. What if
one order serves many uses: a chain of operators, or every query over a cached table?

    uses = (cost of ordering once) / (gain of one use)

The cost is the sort, the moving of every other column, and putting the rows back where their order
may be seen. An idea whose `uses` is above **10 for a cached table**, or above **1 inside one
query**, is declined with its number.

**Two orders, not one.** A sort inside a query orders the rows of one batch. A table ordered as it
is cached is in order from its first row to its last. They differ in what they give:

| | rows inside a batch | a batch's range of keys |
|---|---|---|
| no order | mixed | the whole table's |
| each batch in order | in order | still the whole table's |
| the table in order | in order | a two-hundredth of it, at 200 batches |

Varka picks the form of a zone lookup by a batch's range, and a scan skips a batch by its range, so
the middle row can gain nothing there. Experiment 2 measures all three. The rule's cost inside a
query is divided by the gain of the middle row, and the cost for a cached table by the last row's.

## 2. Experiment 1: what ordering costs

`VarkaRowOrderBenchmark` (sql/catalyst), plain loops with no session. Nanoseconds a row, the median
over a sweep of stack depths, as `VarkaZoneTableBenchmark` reads its loops.

**The data.** Batches of 4,096 and 10,000 rows (10,000 is the default of an Arrow cached batch), cut
from a table of 2,000,000 rows, the one experiment 2 caches:

| key | in no order | nearly in order, and in order |
|---|---|---|
| `INT`, 100,000 values of 20 rows each | the whole range, 17 bits | 8 bits a batch of 4,096, 9 of 10,000 |
| `BIGINT`, microseconds of ten years | the whole range, 49 bits | 40 and 41 bits |

*Nearly in order* is a batch in order in which one row in 100 has changed places with a row up to
100 places later. A drive runs 16 batches of 4,096 rows or 8 of 10,000, each with its own rows, so
that the CPU cannot learn the branches of one batch.

**The arms that order.** Each reads the key column and writes the rows' positions in key order.

- *In order?*, a row at a time and a vector at a time: compares each key with the next, and stops at
  the first that falls.
- *Pack*: finds the smallest key and writes `(key - smallest) << 14 | row` in one long for each row.
  The two sorts of longs below start with it, so it is timed alone too. It also gives them a fresh
  copy each time. 14 bits hold 16,384 rows and leave 49 for the key.
- *Radix sort*, the full sort: least significant digit first, 8 bits a pass, over the packed longs.
  Chosen because its work grows with the bits of the range and not with `n log n`, it has no branch
  to mispredict, it is stable, and a digit that all rows share is skipped. 8 bits, because 256 places
  to write to fit in the first-level cache and 2,048 do not. ClickHouse makes the same choice for a
  block of 256 rows or more (`src/Columns/ColumnVector.cpp`, `getPermutation`).
- *`Arrays.sort` of the packed longs*, the control. **It is not one algorithm.** By JDK 25's HotSpot
  source (`Matcher::supports_simd_sort`, `supports_avx512_simd_sort`) an array of longs is sorted by
  a vectorized library only with AVX-512 and never on Zen 4, and by a scalar quicksort elsewhere, so
  on the EPYC 7763, the 9V74 and Arm. An array of ints is vectorized with AVX2 too. The `INT` key
  and the row fit in 31 bits, so that key has a second control, *`Arrays.sort` of packed ints*. It
  packs into ints by a pass of its own, which is not timed alone.
- *Split into buckets*: at most 256 equal ranges of the key, by a pass for the range, one to count
  and one to place. Rows of a bucket keep their order. It is the cheapest order that a lookup by
  time could use, and a caller that knows the batch's range would save the first pass.

**The arms that move.** By the positions of the `BIGINT` key: 1, 4 and 16 columns of `BIGINT` moved
a row at a time, 4 moved by gathers, and one result column put back.

**What it does not time.** Nulls: a column with nulls also moves a bit a row. Narrower and wider
columns. Arrow's buffers, which are off the heap; the loops read arrays, since the Vector API of JDK
25 gathers from nothing else. A cheap repair of a nearly ordered batch, which is worth an arm if
that data turns out to matter.

### 2.1 Predictions

Nanoseconds a row at 10,000 rows on an x86 runner. A prediction holds if the reading is within a
factor of 1.5, or within 0.2 ns. At 4,096 rows the same numbers hold, but for the radix sort of the
`INT` key nearly in order and in order: its range takes 8 bits there and not 9, so one pass and not
two, and 2.5 ns and not 4. On Arm the same numbers hold too, with these changes: both controls are
scalar, 45 / 20 / 2, and 4 columns move by gathers in 4 / 3 / 3, no faster than a row at a time.

| arm | `INT`: no order / nearly / in order | `BIGINT`: no order / nearly / in order |
|---|---|---|
| in order? a row at a time | 0 / 0 / 0.4 | 0 / 0 / 0.4 |
| in order? a vector at a time | 0 / 0 / 0.1 | 0 / 0 / 0.2 |
| pack | 0.8 / 0.8 / 0.8 | 1 / 1 / 1 |
| radix sort | 6 / 4 / 4 | 12 / 11 / 11 |
| `Arrays.sort`, longs, AVX-512 but Zen 4 | 7 / 7 / 2 | 7 / 7 / 2 |
| `Arrays.sort`, longs, elsewhere | 45 / 20 / 2 | 45 / 20 / 2 |
| `Arrays.sort`, ints, any x86 runner | 5 / 5 / 2 | - |
| split into buckets | 2 / 2 / 2 | 2 / 2 / 2 |

| arm | no order | nearly | in order |
|---|---|---|---|
| move 1 column | 0.7 | 0.5 | 0.5 |
| move 4 columns | 3 | 2 | 2 |
| move 16 columns | 14 | 9 | 9 |
| move 4 columns by gathers, AVX-512 | 2 | 1.5 | 1.5 |
| move 4 columns by gathers, AVX2 | 4 | 3 | 3 |
| put 1 column back | 0.7 | 0.5 | 0.5 |

The reasoning: a pass of the radix sort is a count and a scatter, about 5 cycles or 1.5 ns, with 3
passes for the `INT` key in no order and 7 for the `BIGINT`. A nearly ordered batch does not help
`Arrays.sort` as much as it could, since it gives up merging runs shorter than about 128 rows. The
library's `-XX:MaxVectorSize=16` should not change the controls, which are chosen by the CPU's
features. Two arms are not timed where C2 compiles no instruction for them, so in the x86 runs at
128 bits: the gathers, and the `BIGINT` check by vectors.

**What this says before the run.** To order a batch in no order by a `BIGINT`, move 4 columns and
put one result back takes about 16 ns a row with the radix sort, and about 11 with the vectorized
`Arrays.sort` where a CPU has it (AVX-512, but not Zen 4). Buckets take about 6. Inside a query one
use would have to gain that much.

### 2.2 Outcome

Not run. The two tables of 2.1 again for each CPU and width, from the results files, with the
readings in place of the predictions and the misses in bold. A row whose drive allocates, in an arm
other than the controls, is not read. The best full order goes here:

| CPU, bits | rows | key, order | cheapest full order, its ns | + 1 / 4 / 16 columns, 1 back |
|---|---|---|---|---|
| | | | | |

## 3. Experiment 2: what each use gains

`VarkaOrderGainBenchmark` (sql/core, on the branch `varka-order-gain`, which merges after this one):
the same query over the same 2,000,000 rows cached in the three orders of section 1, with Varka off
and on. The run compares the rows of all six answers of a query, and fails if one differs. It also
counts how often the key falls from one row to the next, so that each table is known to have the
order it is named for, and it fails if a query's plan depends on the order of its table, or if a
scan skips a batch in a section that reads them all.

Spark is not told that a table is in order: the sort key is no column of the table. Told, it could
plan a sort aggregate, which is a gain of experiment 3 and not of this one.

Spark compiles one class for each text of a query's code, so the three tables would run code that C2
compiled for the branches of the first. The table in no order therefore gets a class of its own, by
`spark.sql.codegen.useIdInClassName`. Code that the class calls is shared all the same: the lookup in
a hash table, and the row path that a Varka kernel falls back to.

### 3.1 Predictions

The gain of an order: nanoseconds a row over no order, less those over that order. A prediction
holds if the reading is within a factor of 1.5, or within 0.5 ns.

| use | off, each batch | off, the table | on, each batch | on, the table |
|---|---|---|---|---|
| `CAST(ts AS DATE)`, ten years | 3 | 4 | 0 | 0.5 |
| `hour(ts)`, ten years | 3 | 4 | 0 | 0.5 |
| `date_trunc('DAY', ts)`, ten years | 4 | 6 | 4 | 90 |
| `date_trunc('DAY', ty)`, a year | 4 | 5 | 0 | 0.3 |
| `GROUP BY` of a day, 3,654 groups | 4 | 6 | 1 | 3 |
| `GROUP BY` of an `INT`, 100,000 groups | 2 | 25 | 2 | 25 |
| filter that keeps 1%, every batch read | 0.3 | 0.5 | 0 | 0 |
| filter that keeps 1%, batches skipped | 0.3 | 4 | 0 | 2 |
| filter that keeps half, every batch read | 3 | 3 | 0.5 | 0.5 |
| `CASE` of four branches | 4 | 4 | 0 | 0 |
| join's probe, 100,000 keys | 5 | 10 | 5 | 10 |

The reasoning:

- Spark's row path gains from any order, since its branches become predictable. A Varka kernel has
  no branch on a row, so it gains only through a batch's range.
- The 90 of `date_trunc` over ten years is a kernel against the row path. On master of 31 December
  2026 its kernel has no table form and hands each batch of ten years to the row path. The branch
  `varka-batch4-31dec` gives it the table, and the gain should then fall to about 1. Read this row
  with the commit it was run on.
- A year of `CAST` and `hour` in order and in no order is priced already, by the sections "a year in
  time order" and "a year in no order" of the `VarkaTimestamp...BaselineBenchmark` classes.
- A sorted batch does not help the 100,000 groups: its 10,000 rows still meet nearly 10,000 keys,
  whose places in the hash table are scattered. In a table in order 20 rows in a row share a key.
- For `GROUP BY` and the join Varka runs at most the projection below, so its gain there is Spark's.

A gain under 1 ns is read from the column `Rate(M/s)`, since `Per Row(ns)` has one decimal, and only
when a second run agrees. The join builds its hash table in each run, over all orders alike.

### 3.2 Outcome

Not run.

| CPU, bits | use | gain: off, each batch / table | gain: on, each batch / table | uses in a query | uses for a cache |
|---|---|---|---|---|---|
| | | | | | |

**How to fill the last two.** *Uses in a query*: the cheapest order of 2.2 that gives the gain, plus
the columns moved, plus one put back, over the gain of "each batch" with Varka on. Take the split
into buckets only for a use that needs no full order. *Uses for a cache*: the same without the
putting back, over the gain of "the table". Its cost is only a lower bound, since a sort of
2,000,000 rows costs more a row than that of a batch: experiment 3 gives the real one.

## 4. Experiments 3 and 4, not built

**3. Order at the time of caching.** It needs:

- experiment 2's last column, to say whether a table in order gains anything worth a sort;
- a way to order as a table is cached. `CACHE TABLE t AS SELECT ... ORDER BY k` does it today with
  Spark's own sort and a shuffle, so no Varka code is needed for a first number. `SORT BY k` has no
  shuffle, but orders each partition alone;
- a benchmark of three readings: the time to build the cache in order and in no order, the bytes of
  the cache, and the batches that a filter reads (the scan's metrics). The size changes only where
  the encoding depends on the order: with `spark.sql.execution.arrow.compression.codec` set, or with
  item 7's packed columns, which are not built;
- `GROUP BY` with Spark told of the order, so that it can plan a sort aggregate.

**4. A chain.** It needs:

- the outcome of experiment 1, which may end it. At the predicted 11 to 16 ns, five uses would each
  have to gain 2 to 3 ns with Varka on, and three uses 4 to 5. At the 6 of buckets, 1 to 2;
- an operator that orders a batch, or a hand-written one in a benchmark: a loop over Arrow batches
  that sorts the key, moves the columns and calls the emitted kernels in turn, with the rows put
  back at the end. The loops of experiment 1 are its parts;
- a query whose uses share one key: a zone function, a `CASE` and a `GROUP BY` of the day.

## 5. What another system does

Read quickly in ClickHouse's sources (commit `ab12a1449`, 2 September 2026), for ideas only:

- to sort a block it first tries a sort made for data nearly in order, which gives up early
  (`trySort`), and only then the radix sort;
- its hash tables remember the last key, so a run of equal keys looks up once
  (`consecutive_keys_optimization` in `src/Common/ColumnsHashingImpl.h`). It gains from data that
  arrives in order at almost no cost when it does not, and sorts nothing.

The second fits this item's last line, "the gain of data that arrives in order comes free", and may
be the better idea for a `GROUP BY` of a day.
