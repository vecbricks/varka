# Spike: order rows once, use the order many times

31 December 2026, on the owner's word of that day. It belongs to item 178 of milestone 10's
catalogue (`SCOPE.md`). This file holds the question, the rule, what each experiment measures, a
prediction for every arm written before any run, and the outcome: experiment 1 has run, on three
CPUs (2.2), and experiment 2 has not. No production code changes.

## 1. The question and the rule

Sorting a batch for one expression does not pay: `CAST(ts AS DATE)` over ten years in no order costs
about half a nanosecond a row more than over one year, and a sort costs far more than that. What if
one order serves many uses: a chain of operators, or every query over a cached table?

    uses = (cost of ordering once) / (gain of one use)

The cost is the sort, the moving of every other column, and putting the rows back where their order
may be seen. An idea whose `uses` is above **10 for a cached table**, or above **1 inside one
query**, is declined with its number. Uses inside one fused chain may share the cost of one
ordering: there the gain is that of all of them together (the owner's decision of 1 January 2027).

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
  to mispredict, it is stable, and a digit that all rows share is skipped. 8 bits, because 256
  places to write to fit in the first-level cache and 2,048 do not. ClickHouse makes the same choice
  for a block of 256 rows or more (`src/Columns/ColumnVector.cpp`, `getPermutation`).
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

Read on 1 January 2027 from three runs of 31 December 2026, one a CPU, all on commit
`f983b12f0ec`. The files are in `results/`, each with a provenance file beside it:

| CPU, bits | run | file |
|---|---|---|
| EPYC 7763, 256 | 53044062876 | `results/SPIKE_ROW_ORDER-cost-epyc7763-results.txt` |
| Xeon 8573C, held to 128 | 53044071591 | `results/SPIKE_ROW_ORDER-cost-xeon8573c-128bit-results.txt` |
| Neoverse N2, 128 | 53044080399 | `results/SPIKE_ROW_ORDER-cost-arm-results.txt` |

`results/SPIKE_ROW_ORDER-cost-scored.txt` has each reading beside its prediction and each sum
below. Only the controls allocated, so every other row is read. A cell is: no order / nearly in
order / in order, in nanoseconds a row. A bold reading missed its prediction.

**EPYC 7763, 256 bits** (run 53044062876): 86 of 108 predictions hold.

| arm | `INT`, 10,000 rows | `INT`, 4,096 | `BIGINT`, 10,000 | `BIGINT`, 4,096 |
|---|---|---|---|---|
| in order? a row at a time | 0.00 / 0.01 / 0.20 | 0.00 / 0.03 / 0.20 | 0.00 / 0.00 / 0.23 | 0.00 / 0.02 / 0.23 |
| in order? a vector at a time | 0.00 / 0.00 / 0.12 | 0.00 / 0.00 / 0.12 | 0.00 / 0.00 / 0.24 | 0.00 / 0.01 / 0.24 |
| pack the key and the row | 0.83 / 0.83 / 0.82 | 0.59 / 0.59 / 0.59 | 1.22 / 1.23 / 1.22 | 1.23 / 1.22 / 1.23 |
| radix sort | **9.06** / **6.24** / 5.18 | **9.38** / **3.84** / **6.89** | 17.72 / 15.62 / 15.99 | 17.45 / 9.33 / 9.44 |
| `Arrays.sort` of longs | 46.09 / **6.53** / **1.19** | 40.96 / **5.88** / **0.95** | 47.28 / **6.63** / 1.59 | 42.33 / **6.85** / 1.59 |
| `Arrays.sort` of ints | **8.25** / 5.66 / **0.43** | **7.88** / 4.73 / **0.42** | - | - |
| split into 256 buckets | 1.44 / **3.39** / 2.06 | 1.48 / **3.28** / 2.13 | 2.20 / **4.21** / **3.09** | 2.18 / **4.30** / **3.91** |

| arm | 10,000 rows | 4,096 |
|---|---|---|
| move 1 column | 0.64 / 0.47 / 0.46 | 0.51 / 0.48 / 0.47 |
| move 4 columns | 2.62 / 1.89 / 1.89 | 2.02 / 1.92 / 1.90 |
| move 16 columns | 10.48 / 7.55 / 7.50 | **8.31** / 7.73 / 7.56 |
| move 4 columns by gathers | 3.81 / 3.33 / 3.26 | 3.70 / 3.28 / 3.25 |
| put 1 column back | 0.93 / 0.57 / 0.57 | 0.72 / 0.58 / 0.56 |

**Xeon 8573C, 128 bits** (run 53044071591): 71 of 96 predictions hold.

| arm | `INT`, 10,000 rows | `INT`, 4,096 | `BIGINT`, 10,000 | `BIGINT`, 4,096 |
|---|---|---|---|---|
| in order? a row at a time | 0.00 / 0.01 / 0.25 | 0.00 / 0.03 / 0.25 | 0.00 / 0.00 / 0.27 | 0.00 / 0.02 / 0.26 |
| in order? a vector at a time | 0.00 / 0.01 / 0.21 | 0.00 / 0.01 / 0.21 | - | - |
| pack the key and the row | 0.62 / 0.61 / 0.61 | **0.53** / **0.53** / **0.53** | 1.23 / 1.24 / 1.23 | 1.19 / 1.17 / 1.19 |
| radix sort | 8.68 / **7.14** / **7.42** | **10.90** / **5.60** / **5.40** | 17.28 / 14.67 / 14.99 | 16.46 / 10.50 / 10.49 |
| `Arrays.sort` of longs | **11.74** / 8.66 / **1.21** | **11.05** / 7.38 / **1.01** | **12.40** / 9.06 / 1.65 | **11.35** / 7.69 / 1.67 |
| `Arrays.sort` of ints | 6.92 / 5.43 / **0.56** | 6.58 / 4.74 / **0.55** | - | - |
| split into 256 buckets | 1.88 / **3.38** / **3.42** | 1.52 / 2.84 / 2.92 | 2.67 / **3.90** / **3.91** | 2.49 / **3.34** / **3.40** |

| arm | 10,000 rows | 4,096 |
|---|---|---|
| move 1 column | **0.46** / 0.42 / 0.42 | **0.39** / 0.41 / 0.42 |
| move 4 columns | 2.60 / 1.89 / 1.86 | 2.12 / 1.81 / 1.78 |
| move 16 columns | 12.07 / 8.81 / 8.74 | 9.70 / 7.56 / 7.35 |
| move 4 columns by gathers | - | - |
| put 1 column back | **1.27** / 0.43 / 0.45 | 0.71 / 0.43 / 0.43 |

**Neoverse N2, 128 bits** (run 53044080399): 90 of 108 predictions hold.

| arm | `INT`, 10,000 rows | `INT`, 4,096 | `BIGINT`, 10,000 | `BIGINT`, 4,096 |
|---|---|---|---|---|
| in order? a row at a time | 0.00 / 0.00 / **0.19** | 0.00 / 0.03 / **0.19** | 0.00 / 0.00 / 0.26 | 0.00 / 0.02 / 0.24 |
| in order? a vector at a time | 0.00 / 0.01 / 0.28 | 0.00 / 0.01 / 0.29 | 0.00 / 0.00 / **0.58** | 0.00 / 0.01 / **0.58** |
| pack the key and the row | 0.61 / 0.61 / 0.61 | 0.61 / 0.61 / 0.61 | 1.03 / 1.03 / 1.02 | 1.01 / 1.02 / 1.01 |
| radix sort | 6.91 / 5.53 / 5.56 | 6.73 / 3.13 / 3.14 | 14.25 / 12.15 / 12.11 | 14.05 / 9.11 / 9.09 |
| `Arrays.sort` of longs | 34.00 / **5.58** / **1.06** | 30.90 / **5.08** / **1.05** | 35.14 / **5.77** / 1.47 | 31.15 / **5.16** / 1.46 |
| `Arrays.sort` of ints | 33.60 / **5.24** / **0.68** | 30.50 / **4.73** / **0.67** | - | - |
| split into 256 buckets | 1.77 / 2.72 / 2.75 | 1.76 / 2.41 / 2.42 | 2.38 / **3.50** / **3.53** | 2.34 / **3.18** / **3.22** |

| arm | 10,000 rows | 4,096 |
|---|---|---|
| move 1 column | 0.77 / 0.56 / 0.54 | 0.69 / 0.59 / 0.59 |
| move 4 columns | 3.36 / 2.28 / 2.19 | 2.97 / 2.43 / 2.22 |
| move 16 columns | 13.36 / 9.36 / 8.84 | 11.69 / 10.11 / 8.89 |
| move 4 columns by gathers | 5.11 / 3.84 / 3.70 | 4.47 / 3.84 / 3.73 |
| put 1 column back | 0.76 / 0.45 / 0.45 | 0.62 / 0.46 / 0.46 |

**What held and what did not.**

- *The radix sort of a batch in no order by the `BIGINT` key* held, but only just on x86: 1.4 to 1.5
  times the prediction there, and 1.2 on the N2. *The vectorized `Arrays.sort` of longs* on the Xeon
  missed for both keys in no order: 11 to 12 ns, not 7.
- *The radix sort of the `INT` key* costs more than predicted in most cells on x86, up to 2.2 times,
  and 2.8 times in one cell that is not explained: 4,096 rows in order on the EPYC, 6.89 ns where
  the same single pass over rows nearly in order takes 3.84. On the N2 it held in every one.
- *`Arrays.sort` does gain from a batch nearly in order.* Predicted at 20 ns where it is scalar, it
  takes 4.7 to 6.9. For the `BIGINT` key nearly in order it beats the radix sort on all three CPUs.
- *`Arrays.sort` of a batch in order* came out cheaper than predicted for the `INT` key on every
  CPU, for longs and for ints. *The sort of packed ints in no order* takes about 8 ns on the EPYC,
  not 5.
- *The split into buckets* held in no order, and costs up to 2.2 times its prediction when the
  rows are in order or nearly so. Why was not looked into.
- *Moving columns* held, but for three readings that came out cheaper. Putting one back cost more
  than predicted in one cell, 10,000 rows in no order on the Xeon. Gathers move columns no faster
  than a row at a time on the two CPUs that time them.
- *Packing* held, but for the `INT` key at 4,096 rows on the Xeon, 0.53 ns and not 0.8.
- *The check for order* held on x86. A row at a time over the `INT` key in order was cheaper than
  predicted on the N2, 0.19 ns and not 0.4. On the N2 the vectors lose to a row at a time over a
  batch in order, for both keys: 0.58 against 0.26 ns for the `BIGINT` one.
- **Not read:** AVX-512 at its own width, so the prediction for gathers there has no score. There is
  one run a CPU, so a ratio under 1.3 between two arms is a reading and no claim.

**The cheapest full order**, for a batch that needs one. In 7 of the 24 lines, all of the `INT` key,
the next cheapest is within 1.3 times, so there one run does not settle which arm it is:

| CPU, bits | rows | key, order | cheapest full order, its ns | + 1 / 4 / 16 columns, 1 back |
|---|---|---|---|---|
| EPYC 7763, 256 bits | 10,000 | `INT`, in no order | `Arrays.sort` of ints, 8.25 | 9.81 / 11.79 / 19.66 |
| EPYC 7763, 256 bits | 10,000 | `INT`, nearly in order | `Arrays.sort` of ints, 5.66 | 6.70 / 8.12 / 13.78 |
| EPYC 7763, 256 bits | 10,000 | `BIGINT`, in no order | radix sort, 17.72 | 19.29 / 21.27 / 29.13 |
| EPYC 7763, 256 bits | 10,000 | `BIGINT`, nearly in order | `Arrays.sort` of longs, 6.63 | 7.67 / 9.10 / 14.76 |
| EPYC 7763, 256 bits | 4,096 | `INT`, in no order | `Arrays.sort` of ints, 7.88 | 9.11 / 10.62 / 16.91 |
| EPYC 7763, 256 bits | 4,096 | `INT`, nearly in order | radix sort, 3.84 | 4.90 / 6.35 / 12.16 |
| EPYC 7763, 256 bits | 4,096 | `BIGINT`, in no order | radix sort, 17.45 | 18.68 / 20.19 / 26.48 |
| EPYC 7763, 256 bits | 4,096 | `BIGINT`, nearly in order | `Arrays.sort` of longs, 6.85 | 7.91 / 9.35 / 15.16 |
| Xeon 8573C, 128 bits | 10,000 | `INT`, in no order | `Arrays.sort` of ints, 6.92 | 8.65 / 10.79 / 20.26 |
| Xeon 8573C, 128 bits | 10,000 | `INT`, nearly in order | `Arrays.sort` of ints, 5.43 | 6.28 / 7.76 / 14.68 |
| Xeon 8573C, 128 bits | 10,000 | `BIGINT`, in no order | `Arrays.sort` of longs, 12.40 | 14.13 / 16.27 / 25.75 |
| Xeon 8573C, 128 bits | 10,000 | `BIGINT`, nearly in order | `Arrays.sort` of longs, 9.06 | 9.91 / 11.38 / 18.30 |
| Xeon 8573C, 128 bits | 4,096 | `INT`, in no order | `Arrays.sort` of ints, 6.58 | 7.67 / 9.40 / 16.98 |
| Xeon 8573C, 128 bits | 4,096 | `INT`, nearly in order | `Arrays.sort` of ints, 4.74 | 5.58 / 6.98 / 12.73 |
| Xeon 8573C, 128 bits | 4,096 | `BIGINT`, in no order | `Arrays.sort` of longs, 11.35 | 12.45 / 14.18 / 21.76 |
| Xeon 8573C, 128 bits | 4,096 | `BIGINT`, nearly in order | `Arrays.sort` of longs, 7.69 | 8.53 / 9.93 / 15.67 |
| Neoverse N2, 128 bits | 10,000 | `INT`, in no order | radix sort, 6.91 | 8.44 / 11.03 / 21.03 |
| Neoverse N2, 128 bits | 10,000 | `INT`, nearly in order | `Arrays.sort` of ints, 5.24 | 6.25 / 7.97 / 15.05 |
| Neoverse N2, 128 bits | 10,000 | `BIGINT`, in no order | radix sort, 14.25 | 15.79 / 18.38 / 28.38 |
| Neoverse N2, 128 bits | 10,000 | `BIGINT`, nearly in order | `Arrays.sort` of longs, 5.77 | 6.77 / 8.49 / 15.57 |
| Neoverse N2, 128 bits | 4,096 | `INT`, in no order | radix sort, 6.73 | 8.04 / 10.32 / 19.04 |
| Neoverse N2, 128 bits | 4,096 | `INT`, nearly in order | radix sort, 3.13 | 4.18 / 6.02 / 13.70 |
| Neoverse N2, 128 bits | 4,096 | `BIGINT`, in no order | radix sort, 14.05 | 15.36 / 17.64 / 26.36 |
| Neoverse N2, 128 bits | 4,096 | `BIGINT`, nearly in order | `Arrays.sort` of longs, 5.16 | 6.21 / 8.05 / 15.73 |

By 2.1 the JDK picks its library by the CPU's features and not by the width it is held to. So the
Xeon's `Arrays.sort` is the AVX-512 one, and not what a CPU with 128 bits would run; that the cap
changes nothing was not tested.

The split into buckets with 4 columns moved and 1 put back, by the `BIGINT` key in no order at
10,000 rows, takes 5.74 ns on the EPYC, 6.54 on the Xeon and 6.50 on the N2, about the 6
predicted. The full order takes 21.27, 16.27 and 18.38, where section 2.1 said 16 with the radix
sort and 11 with the vectorized one. The positions that moved the columns are the `BIGINT` key's
in full order, so the sums for the `INT` key and for the buckets suppose that theirs cost the same
to follow.

**The rule of section 1, as far as this goes.** `uses` is this cost over the gain of one use, and no
gain is measured yet: experiment 2 has not run. So nothing is kept or declined here. What the rule
asks of the gain of one use, for a `BIGINT` key in no order, 10,000 rows and 4 other columns, on the
EPYC / the Xeon / the N2:

| | full order | buckets |
|---|---|---|
| inside a query, `uses` of 1 at most | 21.27 / 16.27 / 18.38 | 5.74 / 6.54 / 6.50 |
| for a cached table, `uses` of 10 at most | 2.03 / 1.50 / 1.76 | 0.48 / 0.53 / 0.57 |

The second line has no putting back, and is a lower bound (3.2).

**How a chain is counted** (the owner's decision of 1 January 2027): uses inside one fused chain may
share the cost of one ordering. So the gains of a chain's uses are added up, and the chain is kept
if the sum is at least what one order costs. Five uses pay for it together from 4.25 / 3.25 / 3.68
ns each with the full order, and from 1.15 / 1.31 / 1.30 with the buckets. Uses outside one chain do
not share, and each pays for an order alone. What the grouping of milestone 10 takes from this is in
`READING_GROUPING.md` 2.1. The readings of experiment 2 are still to come.

**Beside the gains that 3.1 predicts,** which is a prediction against a reading and not yet the
rule's answer: for a batch in order with Varka on they are 5 ns at the most. With one use that pays
for no full order of a batch in no order. It could pay for the buckets where few columns move: with
1 column and 1 put back they cost 3.76 / 4.40 / 3.91 ns at 10,000 rows, for a use that needs no full
order.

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
`spark.sql.codegen.useIdInClassName`. Code that the class calls is shared all the same: the lookup
in a hash table, and the row path that a Varka kernel falls back to.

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
into buckets only for a use that needs no full order. For a chain, add up the gains of its uses
first. *Uses for a cache*: the same without the putting back, over the gain of "the table". Its cost
is only a lower bound, since a sort of 2,000,000 rows costs more a row than that of a batch:
experiment 3 gives the real one.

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

- the outcome of experiment 1, which may end it. It has run (2.2): five uses would each have to gain
  3.25 to 4.25 ns, or 1.15 to 1.31 with buckets. Before the run this said: at the predicted 11 to 16
  ns, five uses would each have to gain 2 to 3 ns with Varka on, and three uses 4 to 5. At the 6 of
  buckets, 1 to 2;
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
