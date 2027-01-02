# Reading for milestone 10: how to group rows

Read on 1 January 2027 at the owner's request, for rows 815, 818, 819 and 825: thirteen papers and
the sources of nine engines. This is what a builder of those rows needs. Section 8 says where each
finding landed.

Every claim carries how it was checked:

* **[A]** read in the paper at the page given, or in the source at the line given;
* **[I]** our own inference or arithmetic. Nobody has run it. In the plans it is an arm, a check or
  a question, never a fact.

"fig" marks a number read by eye from a plot, good to about 3 ns or 0.05 cycles. **No number here
was measured by this project**, except those that name one of our results files. Papers and engines
are C++ or Rust, but for Trino, Druid and QuestDB: a ratio of theirs says where to look and not what
we get, and two numbers of different machines make no ratio.

| paper | venue | pages are of |
| :--- | :--- | :--- |
| Larson, "Grouping and Duplicate Elimination: Benefits of Early Aggregation" | MSR-TR-97-36, 1997 | Microsoft Research's copy |
| Polychroniou, Raghavan and Ross, "Rethinking SIMD Vectorization for In-Memory Databases" | SIGMOD 2015 | the authors' copy |
| Mueller, Sanders, Lacurie, Lehner and Faerber, "Cache-Efficient Aggregation: Hashing Is Sorting" | SIGMOD 2015 | the postprint (Qucosa), PDF pages: the printed page is one less |
| Gubner and Boncz, "Exploring Query Execution Strategies for JIT, Vectorization and SIMD" | 2017 | CWI 27565 |
| Nowakiewicz, Boutin, Hanson, Walzer and Katipally, "BIPie: Fast Selection and Aggregation on Encoded Data using Operator Specialization" | SIGMOD 2018 | PDF pages 1 to 13 of the published copy |
| Kersten et al., "Everything You Always Wanted to Know About Compiled and Vectorized Queries But Were Afraid to Ask" | PVLDB 2018 | CWI's copy |
| Do, Graefe and Naughton, "Efficient sorting, duplicate removal, grouping, and aggregation" | 2020 | arXiv 2010.00152 |
| Nijalingappa et al., "Vertical Vectorized Hashing for Faster Group-By Aggregation" | 2023 | the published copy |
| Birler, Schmidt et al., "Simple, Efficient, and Robust Hash Tables for Join Processing" | DaMoN 2024 | the published copy |
| Kuiper, Boncz and Muehleisen, "Robust External Hash Aggregation in the Solid State Age" | 2024 | duckdb.org |
| Xue and Marcus, "Global Hash Tables Strike Back! An Analysis of Parallel GROUP BY Aggregation" | 2025 | arXiv 2505.04153v2 |
| Nicaud and Rotondo, "A Fine-Grained Analysis of SIMD-Based Hash Table Implementations" | 2026 | arXiv 2610.02385v1 |
| Brisson, "Partial Partial Aggregates" | 2026 | arXiv 2603.26698v1; no measurements, not used |

Mueller et al. and BIPie were read whole, the others at the pages cited and around them. Engines
were read and no code was copied: trino `15587ef846a`, velox `484ef8297`, duckdb `d397c964cc`,
datafusion `606ae0f69`, starrocks `a5dc21cf97d`, ClickHouse `ab12a1449`, druid `5b1bcc1178`, questdb
`d411ade`, polars `1b720ce026`. DuckDB and Polars carry the MIT licence, the others Apache 2.0.

## 1. When to stop aggregating (819, 3.6)

**A sample does not show the rows a key has** [I]. Of `D` keys drawn evenly, `n` rows meet
`D (1 - e^(-n/D))` (the exact form is in Larson, p.3 [A]). Over 20 million rows:

| rows a key | keys | rows a group seen at 100,000 rows | later rows that find their group |
| ---: | ---: | ---: | ---: |
| 2 | 10,000,000 | 1.005 | 57% |
| 10 | 2,000,000 | 1.025 | 90% |
| 100 | 200,000 | 1.27 | 99.4% |
| 1,000 | 20,000 | 5.03 | 100% |

So a ratio of 1.4 at 100,000 rows passes every grouping of more than about 140,000 keys, and 4.5
every one of more than 22,500. The dry run is `results/VARKA-819-pass-budget.txt`.
Its "new" rule, an estimate of the keys times a ratio, was withdrawn the same day: `VARKA-819.md` 2
item 7.

**The engines check early too, and most look again** [A]:

| engine | first look | passes when | then | line |
| :--- | :--- | :--- | :--- | :--- |
| Velox | 100,000 rows | groups >= 80% of rows | over 40% at full memory | `QueryConfig.h:360-373`, `HashAggregation.cpp:185-188, 323-328` |
| DataFusion | 100,000 rows | groups > 80% | each batch until it passes, then for good | `config.rs:1120-1124`, `skip_partial.rs:86-112` |
| Trino | 1.5 times the partial memory | unique > 0.8 | on again after 200 times as much | `PartialAggregationController.java:40-44, 92` |
| DuckDB | 1,048,576 rows | a sketch says > 95% distinct | or a larger table | `radix_partitioned_hashtable.cpp:426, 533-570` |
| StarRocks | when the table must grow | by its bytes: 0, 1.1 or 2.0 rows a group | five modes, back and forth | `aggregator.h:175-205` |
| ClickHouse | at 16,384 keys or 4 MiB | the table freezes | no more look-ups if under 1 in 4 hit; or thaws if misses repeat | `Settings.cpp:4392-4401` |

**Taken:** look at the new groups among the latest rows,
keep the table, and pass only as much as half of the table's cost so far, then look again [I]. An
estimate of the keys, as DuckDB and Polars make one (`group_by.rs:160-197` [A]), does not help
without the number of rows to come [I]. **A passed row is not free:** in a
query it goes through an exchange and a second hash, so an arm that only counts it leans to passing
[I].

## 2. Partitioning by hash, and ordering by key

### 2.1 Ordering by key

**No plan of this milestone orders rows by key.** To order 10,000 rows by a `BIGINT` and move four
columns costs 21.27 ns a row on the EPYC 7763, and 256 buckets by one byte 5.74
(`SPIKE_ROW_ORDER.md` 2.2, `results/SPIKE_ROW_ORDER-cost-scored.txt`). Spark takes 51.1 ns for the
whole grouped row (`sql/core/benchmarks/AggregateBenchmark-jdk25-results.txt`), and 212.8 with a
sort in place of the hash (`sql/core/benchmarks/SortAggregateBenchmark-jdk25-results.txt`, which has
two more functions).

Since 1 January 2027 uses in one fused chain may share the cost of one ordering, by the owner's
word. A `GROUP BY` may be one of those uses. What it would gain is a reading of the spike's
experiment 2 and is still to come; when it is there, this section is read again.

### 2.2 Partitioning by hash (Mueller et al.)

Two routines over the same rows: *hashing* fills a table of the cache's size and starts a new one
when it is full; *partitioning* only moves each row to one of 256 runs by its hash. Runs are treated
again until a run's groups fit in the cache (pp.5, 7 [A]). Nanoseconds a row and core (p.9, Fig.5,
fig [A]; 64-bit keys, no aggregate, 2^31 rows, 20 threads, Xeon E7-8870 with 3 MB of L3 a core):

| groups | hashing only | partition, then hash | the adaptive mix |
| :--- | ---: | ---: | ---: |
| 2^6 to 2^14 | 13 to 17 | 27 to 35 | 13 to 17 |
| 2^17, just under the cache | about 35 | about 35 | about 35 |
| 2^18, just over it | 84 | 36 | 39 |
| 2^24 | about 105 | about 43 | about 43 |

- A private table a thread, merged at the end, is the nearest relative of our growing table: about
  90 ns at 2^18 groups and 118 at 2^20, against 36 and 37 (p.11, Fig.8a, fig [A]).
- The partitioning uses a buffer of one cache line a run and **stores that bypass the cache**,
  together 2.9 to 3.0 times a naive loop (pp.7-8, Fig.3 [A]). Java has no such store, so expect less
  [I].
- **Where our cache ends** [I]: `count(*)` and one `sum` take about 50 bytes a group in 819's design
  (16 of slots at half load, 8 to 16 of key, 17 of buffers). So 32 MB of L3 hold some 650,000
  groups.
- **Why `DOUBLE` sums may use it** [I]: an append keeps the order of rows, so the rows of one key
  land in one run in row order, and each group has one buffer and one left fold (`PLAN.md` 2.3). The
  paper's own mix may *not* be used: it makes several tables and merges their partial sums (p.6
  [A]).
- **The price** [I]: every later row waits in memory, 320 MB for 20 million rows of a key and one
  argument.

## 3. A frozen table

ClickHouse's table stops taking keys at 16,384 keys or 4 MiB; a row whose key is in it folds, any
other goes by its hash to one of 256 backlogs (`src/Interpreters/AdaptiveAggregation.h:11-45` [A]).
A table that holds `M` of `D` even keys absorbs `M / D` of the rows (Larson, pp.3-4 [A]). For 16,384
keys held [I]:

| keys | 20,000 | 200,000 | 2,000,000 | 10,000,000 |
| :--- | ---: | ---: | ---: | ---: |
| even | 82% | 8.2% | 0.8% | 0.2% |
| Zipf 1.0, if the top keys are the ones held | over 80% | 80% | 68% | 62% |

- So it gains on skewed keys alone. It holds the first keys it met and not the top ones, so the true
  share is lower [I].
- **The evidence against it** [A]: Mueller's PLAT, a private table of fixed size whose later keys
  overflow into runs, takes 128 to 145 ns from 2^17 to 2^22 even groups, where the paper's own takes
  31 to 39 (p.11, Fig.8a, fig). Part of that is its plainer partitioning, so this is not the price
  of the look-up alone.
- **Against our rule on buffers** [I]: if the other rows are *passed on*, each rare key is split
  into single rows, so it is for splittable functions only. If they are *kept* in runs, nothing is
  split.

**Their switch is not our check** (pp.9, 14-15 [A]). They compare rows with groups when a table of
the cache's size is full, go on hashing above about 11, else partition, and look again after 10
times the cache in rows. A wrong "no" costs them one cheap pass and us every later row, so 11 must
not become a ratio of ours. For even keys it asks whether the keys fit: with 1% more keys than
places the ratio is 4.7, with twice as many 1.4 [I]. What looking again costs against never looking:
17 to 19% at 5 times the cache, 5 to 11% at 10, 4 to 5% at 20 (pp.14-15 [A]).

## 4. The table

| question | evidence | in 819 |
| :--- | :--- | :--- |
| probing | linear is "all you need" for insert and look-up without deletes, with the fewest cache misses (Xue and Marcus, p.5 [A]) | confirmed |
| groups apart from slots | as MonetDB, DuckDB and DataFusion do (same, p.3 [A]) | confirmed |
| load | 1/2 ClickHouse, 2/3 DuckDB, 0.7 Velox, 3/4 and 15/16 Trino; but Mueller et al. call a table in the cache full at 1/4 (p.7 [A]) | 1/2; 1/4 is an arm for small tables |
| two places a hit | a slot of hash and number, then the key in the store (same cost named by Xue and Marcus, p.4 [A]); Trino keeps a `BIGINT` key beside the number, its null apart (`BigintGroupByHash.java:58, 194-199` [A]) | a slot of two longs is an arm |
| tags of 16 bytes | save extra hops, under 0.1 for a hit up to 90% full (Nicaud and Rotondo, p.5, fig [A]) | no: at half load there are few to save [I] |
| the hash | MurmurHash2 was the fastest for small keys (Mueller, p.7); up to 20% less time than a multiplicative one, and slower at few groups (p.10 [A]) | both forms are timed |
| a group's fields | by column, each costs about a miss a row in a large table (Mueller, p.6 [A]); `count(*)` and a `sum` touch five places, a record a group would touch three [I] | a question: the last arm of A3 |

## 5. Lanes for the probe: no

| source | setting | gain over scalar |
| :--- | :--- | ---: |
| Kersten et al., p.7, Fig.8 [A] | hashing, AVX-512, i9-7900X | 2.3 |
| same | the probe alone, best case, in the cache | 1.4 |
| same | whole join queries | about 1.1 |
| Polychroniou et al., p.10 [A] | 32-bit keys, Xeon Phi, 512 bits | up to 6 |
| Nijalingappa et al., p.5 [A] | 32-bit keys, count alone, AVX-512 with scatter and conflict detection | 9 to 13 |

- The gain is there only while all data is in the cache (Kersten, p.7, Fig.9 [A]).
- The Vector API of JDK 25 gathers and scatters on heap arrays alone (`LongVector.java:2943, 3238,
  3315`) and has no conflict detection [A]. So: the hash in lanes, the probe scalar.
- **Misses are the cost of many groups.** When it groups, Velox computes four slots, touches the
  four, then compares the four (`HashTable.cpp:487-515, 523-550` [A]). StarRocks prefetches only
  when the table passes L2; below, a prefetch loses 4 to 9% (`agg_hash_set.h:36-48` [A]). Java has
  no prefetch, but a pass that only loads the slots of a block may do the same [I].

## 6. Few groups

**The loss.** Neighbouring rows of one group wait for each other's store. BIPie, `count`, cycles a
row (p.5, Fig.2, fig [A]; i7-6700, AVX2, all threads): 5.4 at one group, 2.9 at two, 2.0 at four,
**1.65 from six on**; with two arrays used in turn 1.65 to 1.8 everywhere. It comes back at any
number of groups when one key is frequent or the rows are partly sorted (p.6 [A]). DuckDB's comment
sees it "start around 25" groups, strongest at 5 or fewer
(`src/common/clustered_aggregate.cpp:13-26` [A]).

**The forms.** Integers with no nulls, where overflow is known to be impossible (pp.2-3 [A]); cycles
a row and sum:

| form | numbers [A] | the order of a group's rows [I] |
| :--- | :--- | :--- |
| all sums of a row, then the next row, scalar | 32 groups: 2.7 a function at a time; by row 1.67 at two sums, 1.35 at eight (p.6, Fig.3, fig) | kept: exact for `DOUBLE` |
| the values of a row in one register ("multi-aggregate") | 32 groups: 1.37 at two sums, 0.91 at four (p.8, Table 4) | kept: a lane is a function |
| row numbers ordered by group, then a sum along each group | 3.13 to 3.61 at one sum, 1.74 to 1.92 at four (p.6, Table 2) | kept only if the sum is scalar and starts from the buffer |
| a register of partial sums for each group ("in-register") | instructions a group for 32 values: 1.5 for a count, 3, 7 and 12 for 1, 2 and 4 bytes (p.7, Table 3) | lost: never for `DOUBLE` |

- Of the 150 cells of Figs.8 to 10 (pp.9-10 [A]) the third form wins one. Gubner and Boncz have it
  win above 6 functions at 8 groups (p.7, fig [A]). So it is no arm of 818. DuckDB uses it for runs
  of 6 rows or more.
- **Rows that a filter dropped** go to a spare group and are added with no branch. That wins from 30
  to 40% of the rows kept at 8 groups (Fig.8), and from 60 to 70% at 12 and 32 (Figs.9, 10 [A]).

**What the compiler of JDK 25 makes of them** (`src/hotspot/cpu/x86/x86.ad`, read and not run):

- Turning columns into rows needs a rearrangement of two vectors. Two lanes are refused
  (`:1726-1729`). With AVX2 it is two `rearrange` and a `blend`, so up to 24 operations for 4 rows
  of 4 sums [I], where BIPie needs 8 (p.8 [A]). One instruction only with AVX-512 (`:1833-1845`).
- A register a group: a row and group of an 8-byte sum costs 1.5 instructions at 128 bits, 0.75 at
  256 and 0.25 at 512 [I]. By the scale of BIPie's Fig.5 it breaks even near 2, 5 and 15 groups [I].
- One register has one type: the count of an `avg` cannot share an `add` with `DOUBLE` sums.

## 7. Small dense keys

| engine | form | slots at most | line [A] |
| :--- | :--- | ---: | :--- |
| DuckDB | array by value, chosen at plan time | 4,096 | `plan_aggregate.cpp:200-245` |
| Velox | array by range, at run time | 2 million | `HashTable.h:146`, `HashTable.cpp:1751-1839` |
| StarRocks, ClickHouse | array for 8 and 16-bit keys | 65,536 | `agg_hash_map.h:61-63`; `AggregatedData.h:36-37` |
| row 818 | array by range, at run time | 4,096 | `VARKA-818.md` 3.3 |

Packing several keys into words with null bits is the common choice
(`AggregatedDataVariants.h:74-117`, `HashTable.cpp:1751-1839` [A]).

## 8. Where it landed

Milestone 10 keeps no trace of its reading notes (milestone 8's is `m8/READING_TRACE.md`), so this
is the list.

| finding | where |
| :--- | :--- |
| look at the latest rows, pass on a budget of cost | `VARKA-819.md` 2 item 7, 3.6; `results/VARKA-819-pass-rule.py` and its results |
| a passed row costs an exchange; skewed and distinct keys; 100 rows a key | 819, 6, part A1b |
| partitioned, frozen | 819, 3.9, arms of part A2 |
| key in the slot, blocks of probes, load 1/4, records, more slots for the range | 819, 3.1 and 6, part A3 |
| two copies and four; 3, 4 and 8 groups | `VARKA-818.md` 3.9 and 6, part E |
| the sums of a row together, the spare record | 818, 3.9.1, part F |
| the two forms in lanes | 818, 3.9.1, part G, 512 bits only |
| one commit for several functions | `VARKA-815.md` 3.2 |
| no engine's number in the post | `VARKA-825.md` 3.3 |
| the memory of partitioning, and its place | `PLAN.md` 7, both allowed |

**Not taken:** lanes for the probe; tags; rows ordered by group; a second pass of partitioning,
since 256 runs of a cache's size hold far more than 10 million groups; Mueller's merge of several
tables; a check whether a row's key is the last row's (`SPIKE_ROW_ORDER.md` 5 names it). ClickHouse
turns that off where under half of the rows hit, and never uses it for a count, and a short range is
one load already [I]. **Left open** [I]: a split *complete* aggregate might pass `DOUBLE` sums
through as well, since Spark's final half would add the single rows in order onto the one buffer. It
rests on reading `mergeExpressions` alone, and is worth a check only if pass-through wins a complete
arm in part A1b.

## 9. Doubts

1. Mueller's machine is an Intel server of about 2011. One partition of our benchmark may have a
   whole L3 to itself, which moves the crossing up; many tasks in a job move it down.
2. Its times are for a key with no aggregate. With columns the time holds *for each column* (p.10),
   so a wider row costs more in both forms.
3. BIPie sums packed integers on one desktop CPU. With 8-byte values there are fewer lanes, and its
   ranking need not hold.
4. The rule of 819 rests on `r`, a cost measured on one machine; its own arithmetic is checked on a
   grid of eight orders of keys, and no real data.
5. The evidence on probes in lanes is C++ on AVX-512 and Xeon Phi. None of it is from a JVM with
   memory off heap.
6. How Velox, StarRocks, DataFusion and Druid order `DOUBLE` sums was not checked.
