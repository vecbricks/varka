# VARKA-693: The table form of a local time

*Planned on 30 December 2026 against `varka-686c-ladder` (1a58b6953ed), the top of the time zone
stack. A builder needs this file, `VARKA-686.md` 4.2, 4.3 and 4.8, and `VARKA-690.md` 2.1. Names in
capitals without a class are `VarkaZoneTable`'s.*

## 1. Where this came from

Item 2 of `m9/PLAN.md` 1.2 (G2) asks that "over ten years of instants in no order in a
daylight-saving zone the kernels of the fields, of the casts and of the sum with an interval decline
no batch". Row 686 does that for the nodes that read instants: `hour`, `minute`, `second` and
`CAST(ts AS DATE)`. `CAST(ntz AS TIMESTAMP)`, `CAST(d AS TIMESTAMP)` and `ts` plus whole days read
local times, by `ToInstant` and `ToInstantKept`. They have no table, so they stop at eight changes a
batch, and a field in the same kernel stops with them. This row gives them one.

## 2. The admission check, done

1. **The design was run before it was written in Java.** `packLocal` and the three lookups of 3.2,
   in Python over the system's time-zone data (2026f, 486 ids), against `zoneinfo`: around every
   window, at both ends of every bucket and at random, by the three rules. No answer differed, and
   every zone had a table. This is not the JVM's data; 5.1's suite asks that.
2. **The closest windows are closer than the row's record says.** `VARKA-686.md` 4.9 quotes "closest
   two local thresholds of one zone: 601200 s apart" (`facts.txt`). That is from one window's end to
   the next one's end. What a bucket needs is from an end to the next *start*. In the system's data
   that is 597600 s for `America/Boa_Vista`, still over a bucket's 549755 s, and 343200 s for
   `Africa/Freetown` in 1939, which is under it: a zone the JVM's data did not show as close. So the
   width is no proof that every zone has a table. `packLocal` looks and answers false.
   `VarkaChronoZoneChangesSuite` prints the JVM's own number ("closest windows").
3. **Windows cross the edges of buckets in real zones.** In the same data 99 gaps and 52 overlaps
   do, `Europe/Paris` in March 2029 and `Europe/London` in March 1967 among them. A table that
   enters a change in one bucket alone is wrong there, by the gap's end and by the kept offset.
4. **What C2 does with the operations.** The gather and the minimum of ints were read for row 686
   (`VARKA-686.md` section 11: no allocation at 512 and 256 bits, nor on Arm with SVE). New here are
   a minimum and a maximum of longs beside them. `operator_census.json` has no cell for either, and
   AVX2 has no instruction for them. Part b's allocation test reads the three kernels.

**The library.** The owner decided on 30 December 2026 that `vechrono` gets this table before Varka
does. It has it now (`main` at ca04924): `LocalTable` is the data, `TableLookup.Loops` the lookup by
gathers, `LocalTable.rows` that by loads, and `ZoneInstants` chooses among the forms. Part a was
written before that, so it was read again against it.

*The same,* so ported by being equal: the buckets are the instants' table's; a bucket holds the end
of its window and the word of both offsets, and the start is the end less their difference; a window
over an edge is in both buckets; the changes are taken by their windows and not by their instants;
two windows in a bucket leave a zone without a table; `EARLIER` and `KEPT` read the same end. Both
algorithms were run in Python over the system's 484 zones, around every window, at both sides of
every edge of either table and at random: 40.9 million answers by the three rules, and none
differed.

*Different,* each for a reason of Varka's:

| `vechrono` | here | why |
| :--- | :--- | :--- |
| seconds, buckets of 2^19 s, offsets in seconds | microseconds, 2^39, units of 64 microseconds | a kernel's lane is microseconds, and one word holds no two offsets of them; row 686 has the same |
| no loop for `GAP_END`: its `LocalTableTest.layout` shows that the words give it | the third rule, from the same words | `CAST(d AS TIMESTAMP)` is `LocalDate.atStartOfDay(zone)` |
| a second lookup for the offset of the result | none | a `TIMESTAMP` is the instant alone |
| `LATER` | none | no expression of Spark's here asks for it |
| a batch that goes past 1900 to 2100 is answered by the table, and each valid row outside searched for after it (`BLOCKS`) | the batch declines | a kernel has no search, and the instants' table declines too (`VarkaBatchRanges.insideTable`); the row engine answers the batch |
| two lanes take a load a row | no table there | `VARKA-686.md` 4.7: the scalar form is its part e |

## 3. The design

### 3.1 What a bucket holds

A change at the instant `t`, from the offset `before` to `after`, has a *window* on the local line,
from `lo = t + min(before, after)` to before `hi = t + max(before, after)`. It is a gap, times that
do not exist, where the offset grows, and an overlap, times that come twice, where it shrinks.

A bucket is the two longs of row 686's: word 0 is `hi`, or `Long.MAX_VALUE` where the bucket meets
no window; word 1 packs `before` and `after`, and where there is no window the one offset twice.
`lo` is not stored. It is `hi - |after - before|`, and each rule needs it on one side only:

| rule | reads | in a gap | in an overlap |
| :--- | :--- | :--- | :--- |
| `EARLIER` | `x >= hi ? x - after : x - before` | `before`, so the time moves later | `before`, the earlier instant |
| `GAP_END` | `x >= hi ? x - after : min(x, hi - max(after - before, 0)) - before` | the bound is `lo`, and `lo - before` is `t` | the bound is `hi`, which cuts no such `x` |
| `KEPT`, with `k` | `x - (x >= from ? after : before)`, `from = k == after ? hi - max(before - after, 0) : hi` | `from` is `hi` for any `k` | `from` is `lo` where `k` is the offset after |

| alternative | verdict |
| :--- | :--- |
| three longs a bucket, `lo` stored | rejected: a third gather for three operations, and half as much memory again |
| a table a rule, word 0 the threshold of the rule | rejected: one kept table a zone becomes three, and `GAP_END` still needs both ends |
| the change's instant in word 0 | rejected: `EARLIER`, the commonest, would work `hi` out |
| `GAP_END` as the lesser of `x - before` and `t = hi - max(before, after)` | rejected: with no window `t` wraps for a negative offset (3.5, check 6) |

**One table serves the three rules,** so a zone keeps two tables at the most, of instants and of
local times, 183712 bytes each, each made when it is first asked for. They are kept apart
(`VarkaChronoZoneChanges.localMemo`): the entry's one `memo` returns whatever it built first, and
the two tables have the same length, so a shared one would answer in silence with the wrong line.

### 3.2 Which buckets hold a change

The line is cut as row 686's: `SHIFT`, `ORIGIN`, `LIMIT`, `BUCKETS` and `index` are the same, read
as local times. **Every bucket that a window meets holds its change.** A window is 36 hours at the
widest, since an offset is within 18 hours, and a bucket is 6.4 days, so that is one bucket or two
neighbours. Before the window's buckets every local time has the offset before, and after them the
offset after, which their no-window buckets hold.

**At most one window meets a bucket,** or the zone has no table. Two windows with `2^39 - 1`
microseconds or more from the end of one to the start of the next never share one (check 11). Closer
ones may or may not, by where they fall, so `packLocal` answers false when they do.

**The range** is the local times from 1900-01-01T00:00 to before 2100-01-01T00:00: `covers`, on the
other line. A change up to 18 hours outside it has a window that can reach inside, so `packLocal`
takes the changes from `ORIGIN` less 18 hours to `LIMIT` plus 18 hours and passes over the windows
that end by `ORIGIN` or start at `LIMIT` or later. The instants that come out may lie up to 18 hours
outside 1900 to 2100, and no one asks.

### 3.3 The lowering (part b)

`emitToInstant` and `emitToInstantKept` get an arm for `TABLE`, before they read `steps()`. Calls 1
to 6 are `emitToLocalTable`'s, moved to a helper that all share: the index of `x`'s bucket, clamped
after the cast to an int. Where they run is `zoneIndex`, as for `ToLocal` (row 686's part f):

- **Over a plain column of longs, the index map.** The buckets of the two lines are cut at the same
  numbers, so the index of a value does not depend on what it stands for. A kernel that reads one
  column as instants and as local times has one map. `CAST(ntz AS TIMESTAMP)` is this case.
- **Over a computed value, the spill** to the thread's own `int[]`, gathered at once.
  `CAST(d AS TIMESTAMP)` is a product of days and `ts + INTERVAL '1' DAY` a sum, so both spill. A
  `ToInstantKept` evaluates its second operand before the spill, as that may spill too.

| rule | after the six calls | lane calls, spill | with an index map |
| :--- | :--- | ---: | ---: |
| `EARLIER` | row 686's calls 7 to 13, then `x.sub(offset)` | 14 | 8 |
| `GAP_END` | gather the word; `before` by `ASHR 32`, `LSHL 6`; `after` by `LSHL 32`, `ASHR 26`; gather `hi`; `from` by a subtraction, `max(0)` and a subtraction; `min`, `sub`; `sub`; compare and blend | 20 | 14 |
| `KEPT` | the same up to `hi` and `from`; compare `k` with `after`; blend `hi` and `from`; compare; blend the offsets; `sub` | 20 | 14 |

No call is on a mask. Eight steps take 18, 35 and 37 calls for the three rules, more than the table
does, so `ADMISSION` stays `STEPS_8` and no generated file of the defaults moves. The vector locals
of a node are `x` for `EARLIER`; `x`, the two offsets and `hi` for `GAP_END`; those and `k` for
`KEPT`.

### 3.4 The ladder, and a kernel of both kinds of node (part c)

**One form serves every zone node of a kernel, and `TABLE` now means each node's own table:** a
`ToLocal` reads the one of instants, the two others the one of local times. `VarkaBatchArgs.dataOf`
already gives a local node a view of its zone, so `LocalLine.toLocalTable` goes to `toInstantTable`
and the evaluator, which writes a table for each program, does not change. Nor does
`VarkaBatchRanges.insideTable`: it holds each program's range against the same numbers, and a
program's range is of its own line.

The rule: the least form of steps that covers *every* program; where none does, the table, if every
program's range is inside 1900 to 2100 on its line and every program's zone has the table it needs;
else the batch declines. `VarkaZoneLadder.table` loses its third fact, `readsLocalLine`, and
`VarkaBatchArgs.readsLocalLine` goes. The two facts of the host stay.

`hour(ts)` beside `CAST(ntz AS TIMESTAMP)` then runs ten years on `TABLE`. `ts + INTERVAL '1' DAY`
is itself such a kernel: `ToLocal`, the days, `ToInstantKept`. Its runner holds two tables, 367424
bytes, of which ten years read about 9 KB each.

### 3.5 The proof: `zone_local_bucket.smt2`

Rendered by `VarkaProofFiles.zoneLocalBucket()`, logic `ALL`. The index and the word are the code of
`zone_bucket.smt2`, whose checks hold for them. The changes themselves are data: 5.1's suite.

| # | what | expect |
| ---: | :--- | :--- |
| 1 to 3 | each rule's read, in wrapping arithmetic, is its meaning for every change, offsets and local time of the range, and for any long `k` | unsat |
| 4 | the kept offset read from `lo` in a gap too is wrong | sat |
| 5 | with no window every rule takes the one offset | unsat |
| 6 | `hi` less the greater offset wraps in such a bucket | sat |
| 7 | a window meets one bucket or two neighbours, and never the spare one | unsat |
| 8 | a window that starts before the table and ends inside it meets the first bucket alone, and a time of a later bucket is past it | unsat |
| 9 | a time inside a window can be in the bucket before its end's, so one bucket is not enough | sat |
| 10 | outside a window's buckets a time is before it or past it | unsat |
| 11, 12 | windows a bucket's width less a microsecond apart share none; one microsecond closer they can | unsat, sat |

### 3.6 What declines, and by what name

| case | name |
| :--- | :--- |
| more than eight changes, and a live value of some program before 1900 or from 2100 on, on its line | `STATUS_BATCH_ARGS`, metric `batch-args` |
| more than eight changes, and a program whose zone has no such table | the same |
| the range of `ts` plus days, which is counted 18 hours wider each way than its local times are | the same: such a batch near 1900 or 2100 declines though each row is inside |
| x86 at two long lanes; AArch64 without SVE | no table there, as in row 686 |
| the gap's end and the kept offset at two lanes on x86 | `VarkaZoneCompiler.twoLaneReason` of `GAP_END` or `KEPT`, at compile time, unchanged |

`ZONE_LOCAL_TABLE_REASON` and `Kind.ZONE_LOCAL_FORM` go with part b. No new status or metric.

### 3.7 What is deliberately unchanged

The step forms; `pack` and the table of instants; the options (`TABLE` has one value for both
lines); `TABLE_SCALAR`, which is row 686's part e: whichever of it and part b is built second gives
the local nodes their scalar arm, one call of `toInstant` or `toInstantKept` a lane; the threshold
between the steps and the table, which row 691 measures.

## 4. Files

| file | part | what |
| :--- | :--- | :--- |
| `VarkaZoneTable` | a | `packLocal`, `toInstant`, `toInstantKept`, `LOCAL_CHANGES_FROM`, `LOCAL_CHANGES_UNTIL` |
| `VarkaZoneData`, `VarkaChronoZone`, `VarkaChronoZoneChanges` | a | `toInstantTable`, false by default; the packed table kept by `localMemo` |
| `VarkaJavaTimeZoneData`, `VarkaChronoZoneFixtures` (tests) | a | the reference's table; `javaInstant`, moved from `VarkaChronoZoneLocalSuite` |
| `VarkaProofFiles`, `zone_local_bucket.smt2`, `proofs/README.md` | a | 3.5 |
| `VarkaZoneLowering`, `Slots`, `VarkaBatchArgs`, `VarkaKernelPlan` | b | 3.3; the count, the locals, the view, the refusal taken away |
| `VarkaZoneLadder`, `VarkaEvaluatorBase` | c | 3.4 |

## 5. The parts, their tests, and what each test is for

Each part is under 1000 counted lines against its parent. Each waits for the one before it, and part
b for row 686's parts b and c. No Java runs on the laptop: GitHub is the first to compile them.

### 5.1 Part a: the table's data and its proof

**Branch:** `varka-693c-local-table`, from `varka-686f-index-map`. Nothing calls the table yet.
`VarkaZoneLocalTableSuite`, JUnit 5, `ownJvm`:

| test | the failure only it catches |
| :--- | :--- |
| every set of rules of the JVM and the made-up ones, by the three rules against `atZone`, `ofLocal` and the gap's own change: nine points around each window, both sides of the bucket's edge after its start, both ends of every bucket, 500 random times; five values of the kept offset; a table exactly where no bucket meets two windows; windows across an edge of both kinds were met | a rule that reads the wrong end; a change entered in one bucket of two |
| the production data writes the reference's table for every zone id | a range of changes that differs between them |
| both tables of one zone, asked in either order | one kept array that serves both lines |
| the layout around March 2025 in `America/Los_Angeles`, inside a longer array | `lo` in the place of `hi`; an index that forgets `first` |
| a gap and an overlap across an edge, one that ends at the edge, one that starts at it | an edge off by one microsecond, which no real zone shows: no bucket but the first starts at a whole second |
| a window across 1900 or 2100 whose change is outside, and one that only touches an end | changes selected by their instants |
| two windows in one bucket: no table, and nothing written | a second change dropped in silence |
| `packLocal` refuses changes out of range, windows out of order, a wrong count of offsets | a caller's mistake packed as data |
| no change: every bucket, three offsets, both ends | a wrap for a negative offset |

**Planted faults** (owed: they need a JVM): the change entered in the bucket of `hi - 1` alone, and
in that of `lo` alone (the sweep and the edge's test); `min` and `max` swapped in the window (the
sweep); `changesAt(ORIGIN, LIMIT)` in `packedLocal` (production against the reference, or the ends);
`memo` for `localMemo` (the two tables); `>` for `>=` at `hi` (the sweep). In the Python run of
section 2, over eight zones, the first three faults gave wrong answers and the fourth none: only the
made-up windows at the ends are sure to catch a wrong range.

**Done when** both solvers hold the proof, Build is green, the sweep's line shows windows of both
kinds across an edge, and the outcome has its time and the JVM's closest windows.

### 5.2 Part b: the kernels

**Branch:** `varka-693d-local-kernels`, from part a's.

1. `VarkaZoneLowering`: the helper of the six calls, the three reads, `laneCalls` as 3.3 has them.
2. `Slots.plan`: the vector locals of 3.3. `VarkaBatchArgs.count` is `LONGS` for every node.
   `LocalLine.toLocalTable` asks the zone for `toInstantTable`.
3. `VarkaKernelPlan`: the refusal goes, with its kind and its reason.
4. The 23 lines of `skips.tsv` whose reason is "until VARKA-693" go, and their group's line in
   `dev/varka_ops/accepted.tsv`. A test of these that still fails is a stop, not a line to keep.

| test | the failure only it catches |
| :--- | :--- |
| each rule's kernel over a hand table with a gap and an overlap across an edge, at every length of `LENGTHS`, no null, some, all, against the scalar lookup | crossed gathers, a wrong arm of a blend, an epilogue's spill |
| the same at lane overrides of two, four and eight, in `VarkaZoneTableLanesSuite` | a slip that one width shows |
| null rows over the ends of a long and beside the range, the table at the end of the array; a null `kept` over a live local time | an index with no clamp; the word of one operand alone |
| `ToLocal` and `ToInstantKept` of one tree, `ts` plus a day, and of two zones | two programs that share a table or a spill |
| each rule over the table of every zone, one time of every bucket and the points around each window, against `java.time` | a gather that disagrees with the scalar lookup |
| the rows with an index map and those with a spill are the same, and one column read on both lines has one map | a map that belongs to a line |
| under a byte a row allocated once compiled, for each rule and form of the index | a minimum or a blend that boxes |
| the lane calls, two gathers and one spill, or none with an index map, and the bytes of each loop | a lowering that grows unseen |

`VarkaEmitterBudgetSuite` weighs the three reads, and `VarkaEmittedBytesSuite` emits every zoned
shape under `TABLE`. `VarkaZoneTableSuite.whatHasNoTable` keeps its first half. In `VarkaBatchArgRunnerSuite` the two
wrappers of a zone delegate `toInstantTable`, and a forced `TABLE` serves ten years by each rule.

**Planted faults:** `GE` as `GT` at `hi`; the two offsets swapped; `max(0)` left out of `from` (the
overlap by `GAP_END`, the gap by `KEPT`); the first operand's word alone for `KEPT`.

**Done when** Build and the option matrix are green with those lines gone, and `emitted_bytes.json`,
`coverage.json` and `width_audit.json` have not moved.

### 5.3 Part c: the ladder, and item 2 of G2

**Branch:** `varka-693e-local-ladder`, from part b's.

1. `VarkaZoneLadder.table` with two facts, its caller, and `readsLocalLine` gone.
2. The baselines: `CAST(ntz@ AS TIMESTAMP)`, `CAST(d@ AS TIMESTAMP)` and `ts@ + INTERVAL '1' DAY`
   take the check of ten years that the fields have, renamed `overTenYears()`, and so do
   `date_trunc('DAY', ts@)` and `timestampadd(DAY, q#, ts@)`, which the table serves with them.
   `timestampadd(MONTH, q#, ts@)` adds up to 1000 months, past 2100, and still declines. The check
   of that takes 1000 rows and not 100, for each partition to hold such a count.
3. `docs/sql-varka.md`: a batch of more than eight changes no longer goes to the row engine because
   its kernel reads a local time. The coverage notes that say "up to eight steps a batch" name the
   table, and `hour(ltzy)`'s with them, which row 686 left; so `coverage.json` and its docs table
   are regenerated.
4. The tests that change: `VarkaZoneLadderSuite` (four cases of `table`, not eight);
   `VarkaTimestampZoneSuite`, whose oracles each compare a count of changes with a limit, and now
   ask one function what a form covers: the count, or the years of the table; and
   in `VarkaBatchArgRunnerSuite` the kernel of both kinds, which declines ten years today.

| new test | the failure only it catches |
| :--- | :--- |
| a kernel of a `ToLocal` and a `ToInstant` over ten years is served by `TABLE`, and declines when either one's values reach July 2100 | a ladder that asks one line alone |
| the same with a zone that has the table of instants and not that of local times | a kernel run over an unwritten program |
| a year takes the steps, then ten years the table, then a year the steps | a ladder that stays on the table |
| ten years in `America/Los_Angeles` in no order, one row in ten null: both casts, `ts` plus and minus a day, and `hour` of the sum, against Spark's rows, with no batch declined where the host has a gather and each declined where not | item 2 of G2 |

**Planted faults:** `readsLocalLine`'s answer put back as a constant true (the ten years);
`insideTable` of the first program alone (July 2100).

**Done when** Build and the matrix are green and the query test shows no decline: with it item 2 of
G2 holds at 256 and 512 bits and on Arm with SVE. On x86 at 128 bits it does not, by row 686's rule.

## 6. The measurement

None of its own. Row 691 runs the zone sections, and adds for these nodes the ten years of the three
forms and, over four years, eight steps against the table.

### 6.1 Predictions, registered before any kernel exists

1. At 256 bits on an EPYC 7763, `EARLIER`'s kernel by the table is within a tenth of `ToLocal`'s, as
   they are the same calls; `GAP_END` and `KEPT` cost up to 1.6 times it, by 20 calls against 14 and
   what AVX2 lacks.
2. For eight changes the steps still win for `EARLIER`. For `KEPT` the table is level or better: 20
   calls and two gathers against 37.
3. `VarkaZoneLocalTableSuite` takes under 15 s on a runner.

## 7. Risks

1. **C2 stops inlining the longer reads,** or boxes: part b's allocation test, at each width.
2. **Newer zone data with two windows in a bucket.** That zone's long batches go to the row path;
   the sweep's line prints how many sets of rules have no table.
3. **Two tables in the cache.** Ten years touch about 18 KB of a sum's 367 KB, but two centuries
   touch all. Row 691 measures it; the milestone's bar is a year.

**For the owner.**

| question | options | recommended | built, or the default |
| :--- | :--- | :--- | :--- |
| the library has no such table (its issue #93) | (a) Varka first, and #93 takes this design; (b) the library first | (a) | **Answered on 30 December 2026: (b).** The library has it, and part a was compared with it (section 2) |
| where the table starts for the gap's end and the kept offset, whose eight steps cost more calls than the table | (a) after eight steps, as for every node, until row 691 has times; (b) after two steps for these two, now | (a): a rule by node with no measurement would be a guess | (a) |

## 8. Sequencing

The library first, by the owner's answer (section 7), and it is done. Then parts a, b and c, each a
pull request on the one before it, from `varka-686f-index-map`, which has the index maps of row
686's part f and the functions of rows 669 to 671. Those bring more expressions over the same two
nodes, and get the table with no work of their own.

The first builds, `varka-693a-local-table` and `varka-693b-local-kernels`, were stopped for the
library and are replaced by the branches below.

## 9. Outcome

### Part a, built on `varka-693c-local-table`, 31 December 2026

The table of local times, its data in the reference and in production, its proof and its suite. It
is written without a JVM: no Java of it has been compiled or run.

- **Against `vechrono`** (section 2): no line of the data changed. One case of its tests was missing
  here and is added, a window that starts where the next bucket does.
- **The proof holds** under both pinned solvers, 12 checks, each solver under a second. The
  committed file was rendered by a script that runs `zoneLocalBucket()` as Python, and which gives
  `zone_bucket.smt2` byte for byte from `zoneBucket()`. `VarkaProofFilesSuite` compares it in CI.
- **Owed:** Build; the planted faults; the sweep's line, its time and the JVM's closest windows.

### Part b, built on `varka-693d-local-kernels`, 31 December 2026

The kernels of the three rules under `zoneForm=TABLE`, each with an index map and with a spill. The
ladder is as it was: a kernel that reads local times takes no table under it, so no session's plan
changes. It is written without a JVM, so nothing here has run.

- **The bytes of `loopDense0`** at eight long lanes, worked out by hand from the lowering: 246 for
  `EARLIER` with a spill and 210 with a map, the calls of `ToLocal` with a subtraction at the end,
  and 290 and 254 for `GAP_END`. The kept offset's kernel loads a second column and has its calls
  pinned alone. A run that finds another number is read before a pin moves.
- **The evaluator did not change.** It asks each program's view for its table, and the view of a
  node of local times answers with that of local times.
- **The warm-up calls `LongVector.max(long)`,** the one method of the Vector API that no kernel
  called before these. `VarkaWarmupReachSuite` found it cold in CI.
- **The 23 skip lines are gone,** with their group. `docs/sql-varka.md` stays as it is until part
  c.
- **Owed:** Build; the option matrix with its arm `zoneForm=TABLE`, which reads those 23 tests for
  the first time; the four planted faults of 5.2.

### Part c, built on `varka-693e-local-ladder`, 31 December 2026

The ladder ends in the table for every kernel with a zone node, so a default session answers ten
years of the casts to `TIMESTAMP` and of `ts` plus an interval on the kernel, where the host
compiles a gather.

- **More forms are served than G2 names,** since they are the same nodes: `date_trunc`,
  `timestampadd`, `make_timestamp`, `to_utc_timestamp`, `convert_timezone` and `time_bucket` by
  days. Their oracles in `VarkaTimestampZoneSuite` know the table's years.
- **The oracles of `VarkaTimestampZoneSuite` share one rule,** `Reach`: the most changes that a zone
  node of the kernel meets, and whether all of them read inside the years of the table. One form
  serves the whole kernel, so a sum of many changes with one operand past 2100 declines.
- **The first run of the stack in CI,** the defaults and `zoneForm=TABLE`, compiled it and passed the
  four byte pins of part b, its allocation tests at the defaults, and the 23 tests that were skipped.
  The regeneration moved no file. The sweep of the table took 3.2 s, and the only two sets of rules
  with no table are made-up ones. It failed two tests: the cold method that part b's list names, and
  a test here whose zone could not fill the steps of a local time.
- **Owed:** Build; the rest of the option matrix; the two planted faults of 5.3; the three baseline
  classes over ten years, on an EPYC 7763 and again with `-XX:MaxVectorSize=16`.

### Planted faults and fuzzing, built on `varka-684e-table-fuzz`, 31 December 2026

Row 684's follow-up plants the faults of the table of local times in a filled table, as tests that
stay (`VarkaZonePlantedFaultSuite`), and draws the table in its property suite and in the IR fuzzer
(`VARKA-684.md` 11). The faults of 5.1 to 5.3 that break code and not a table are still owed: `max(0)`
left out, `memo` for `localMemo`, and `readsLocalLine`; and `changesAt(ORIGIN, LIMIT)` in
`packedLocal` (5.1), the first operand's word alone for `KEPT` (5.2) and `insideTable` of the first
program alone (5.3).
