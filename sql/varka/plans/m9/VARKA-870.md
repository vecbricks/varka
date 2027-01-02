# VARKA-870: the fast copy of 8-byte columns under a filter

## 1. Where this came from

`m9/PLAN.md` 1.2 item 10 asks at least twice the row path's rate of every section that reads no
zone. The comparison filter misses it. In
`VarkaTimestampBaselineBenchmark-jdk25-runner-epyc7763-results.txt` the `TIMESTAMP_NTZ` twin,
`SELECT ntz FROM t WHERE ntz < ntz2`, reads 31.5 ns a row against the row path's 50.6: 1.6X. With
one row in ten null it reads 2.1X. `TIMESTAMP` itself has no kernel in that file, which predates
row 656; a run of today's master on an EPYC 9V45 at 512 bits, whose file is not on master yet, reads
1.3X to 2.0X for it.

## 2. The admission check, done

**The cost is the copy, not the comparison.** `VarkaLongLaneThroughputBenchmark-jdk25-runner-epyc7763-results.txt`,
"compare and output crossed", 20,000,000 rows at 256 bits:

| compared, output | columns copied | ns a row |
|---|---|---:|
| int64, none (`count(*)`) | none | 1.4 |
| int32, int32 | one of 4 bytes | 3.1 |
| int64, int64 | one of 8 bytes | 12.2 |
| int32, int64 | one of each | 14.4 |
| int64, int32 | one of each | 14.6 |

An 8-byte column costs about 11 ns a row and a 4-byte one about 2. The last two rows cost the same
because `VarkaFilterEvaluator.filterCompact` copies every column of the filter's input, the ones
only the condition reads included; `ntz < ntz2` copies two 8-byte columns. A columnar consumer, the
benchmark's `noop` write among them, runs `VarkaFilterExec`, which copies; a row consumer runs
`VarkaFilterColumnarToRowExec`, which reads the selection and copies nothing, so it gains nothing
here (`m5/VARKA-145.md` 5). The size of the cost is the host's: the laptop's file of the same class
reads 3.1 for int64, int64 and 0.9 for int32, int32.

**Which hosts lower the vector form.** It needs two operators: `compress`, and `fromLong`, which
makes the mask from the selection's bits. A census that reads `I` has them as instructions:

| host, bits | `long.compress` | `long.fromLong` | file |
|---|---|---|---|
| laptop, 512 and 256 | I | I | `operator_census.json` |
| laptop, 128 | F | F | the same |
| EPYC 7763 (AVX2), 256 | I | I | `m8/results/VARKA-376-census-epyc-7763.json` |
| EPYC 7763, 128 | F | F | the same |
| Neoverse N2 (SVE2), 128 | I | I | `m8/results/VARKA-376-census-neoverse-n2.json` |

`operator_census.json` is the laptop's alone. HotSpot's match rules (JDK 25) say the rest:
`x86.ad` wants AVX2 for `CompressV`, BMI2 below AVX-512 for `VectorLongToMask`, and refuses a mask
of two lanes; `aarch64_vector.ad` wants SVE for `CompressV` and the feature `svebitperm` for
`VectorLongToMask`. So SVE is not enough on Arm: a core with SVE and no `svebitperm`, such as the
Neoverse V1, has `compress` and would build each mask in Java. No census covers one.

## 3. The design

### 3.1 Two arms, one contract

`SelectionVectorOps.compactLongs` has `compactInts`'s parameters, its slack (one vector past
`count`), its check that the bits copied add up to `count`, and one of two loops:

- **`compress`**: `compactInts`'s loop over `LongVector`. A lane group's selection bits make the
  mask, `compress` moves the kept lanes down, the store is whole, and `Long.compress` moves the
  validity bits.
- **Set bits**: the selection is read 64 rows at a time, the last word cut to the rows it has, as
  the bits past them are left from an earlier batch. For each set bit, found by
  `numberOfTrailingZeros`, the value is copied and its validity bit gathered into a word written
  once for the 64 rows. There is no test of a row and so no branch to mispredict.

The host's arm is a constant of the class, from `VarkaHostIsa.host()` and the preferred long
species: on x86 more than two lanes and AVX-512 or BMI2, on aarch64 `svebitperm`, elsewhere set
bits. Both arms answer alike, so a wrong choice costs time only.

`filterCompact` sends every Arrow column whose values have 8 bytes there: `BIGINT`, `DOUBLE`,
`TIMESTAMP`, `TIMESTAMP_NTZ`, `TIME` and the day-time interval. It is a check of the width, as for
4 bytes: the copy moves bits.

### 3.2 What is deliberately unchanged

- Columns of 1, 2 and 16 bytes keep the copy of a row at a time (until row 915, section 10).
- **Columns the projection drops are still copied.** `SELECT ts ... WHERE ts < ts2` copies `ts2`
  for nothing. Skipping it needs the filter to know what its consumer reads, and is row 916
  (section 11).
- VARKA-128's guard, a scalar copy where few lanes of a group are kept, and its ladder of
  selectivities stay in `m10/SCOPE.md` item 39.
- The titles of the timestamp benchmark's filter sections. They name the condition alone
  (`TIMESTAMP ts < ts2, UTC, ...`); the committed results are matched by title, so the class
  comment says which sections are filters instead.

### 3.3 The validity, in a pass of its own

Added on 31 December 2026; section 9.1 has the reason. 3.1 packs a column's validity with one
`Long.compress` for each lane group. On the runners' JDK that call is not an instruction. Both
kernels now move the values first and then call `compactValidity`, which reads the selection and
the source's validity 64 rows at a time:

- the source has no null: the first `count` bits are set, and nothing is read;
- no kept row of the word is null: as many ones as rows kept, with no `Long.compress`. Where a null
  in the column cannot pass the condition, as in `a < b`, every word goes this way. `a <=> b` and
  `a < 5 OR b < 5` keep such rows;
- otherwise: one `Long.compress` for the 64 rows.

The cost depends on neither the lane count nor the width of the value, and hardly on whether the
JDK has the intrinsic. There is no option and no test of the JDK: this is less work with the
intrinsic too. The set-bit arm loses its bit gathered per kept row to the same pass.

## 4. Files

| file | what |
|---|---|
| `SelectionVectorOps.java` | `compactLongs`, its two arms, the choice |
| `VarkaFilterEvaluator.java` | 8-byte columns take it |
| `VarkaSelectionVectorOpsSuite`, `VarkaCompactLongsAllocationSuite` (and its wide twin), `VarkaFilterExecSuite` | section 5 |
| `VarkaTimestampBaselineBenchmark.java`, `VarkaLongLaneThroughputBenchmark.java`, `docs/sql-varka.md` | comments and prose that said only 4-byte columns are compressed |

## 5. Tests, and what each is for

| test | the fault it catches |
|---|---|
| each arm against a per-row reference: lengths around a lane group and a word, seven selections, four null patterns, values with all 64 bits in use | a copy of 4 bytes, a lost tail, a validity word that loses its top bits where the output position is not a multiple of 64 |
| the same with every selection bit past the length set, in whole words | an arm that reads the stale tail of a reused selection |
| the two arms write the same values and validity | an arm that differs where the reference does not look, in the validity past `count` |
| the slack and the count checks throw for both arms | a store past the buffer; a count from another bitmap |
| the choice, on planted hosts | `compress` chosen at two x86 lanes, or on SVE without `svebitperm` |
| a warmed call allocates nothing, in a JVM of two long lanes and one of four | the host's arm running as the Vector API's Java fallback, which no answer shows |
| `filterCompact` over a batch of all six 8-byte types beside a date, partly selected, each value and null compared, twice | a type copied wrongly; a released batch that leaves memory allocated |
| a null row kept or dropped word by word: words that drop every null, words that keep some, the two in turn, only nulls kept, in both widths and forms, with and without stale bits past the length | the short way taken for a word that keeps a null; a word's bits lost where the output is not at a multiple of 64 |

The int suite has no sliced buffer, and none is added: `filterCompact` takes a vector's whole
buffers. The memory sanitizer sees the four buffers of either arm, mapped by `VarkaSegments.map`.

The last row came with 3.3. The arithmetic of the pass was also run as a Python model against a
per-row reference, over buffers of exactly the bytes `count` rows need.

## 6. The measurement

`benchmark.yml` on the EPYC 7763, at 256 bits and with `-XX:MaxVectorSize=16`. The runs before the
change, of master at `8e4e34ec70d`, were dispatched on 30 December 2026 and are not read here:

| run | class |
|---|---|
| 52700981285 | `VarkaLongLaneThroughputBenchmark` |
| 52700988639 | `VarkaTimestampBaselineBenchmark` |
| 52700974113 | `VarkaTwoLaneLongBenchmark` on the EPYC 7763 |
| 52700995981 | `VarkaTwoLaneLongBenchmark` on any CPU |

There is one run of each class, except two of the last, so not every class has a run at each width;
which width a run had is in its provenance file. A width with no run before the change is compared
with the committed file, or by a pair run.

The controls are the int32 arms and every projection.

### 6.1 Predictions, registered before the run

At 256 bits, against the committed files of sections 1 and 2:

1. int64, int64 crossed falls from 12.2 ns a row to at most 5. Its int32 twin costs 3.1 with half
   the bytes and half the lane groups.
2. `ntz < ntz2` without nulls falls from 31.5 to at most 18, which is over 2.5X. It copies two
   columns, and half its rows, in no order, so the branch the old copy mispredicts goes too.
3. `ts < ts2` reads within a tenth of its twin: the lane is the same.
4. No projection and no int32 case moves by more than a tenth.
5. At 128 bits only int32, int64 crossed gains, by the set-bit arm: a session there leaves a
   condition over 8-byte columns to the row engine, so the other long filters stay on the row path.

## 7. Risks

1. The set-bit arm loses to `compress` where both could run, or the reverse at two SVE lanes: no run
   compares them. Both are reachable from a test in the package, so a benchmark can.
2. A CPU whose `PEXT` is microcoded (AMD before Zen 3) runs `Long.compress` slowly. `compactInts` has
   the same cost today. *This happened in another form, on every CPU: section 9.1. With 3.3 the call
   runs at most once for 64 rows.*

## 8. Sequencing

One branch, `varka-870-compact-longs`: this plan, the kernel with its suites, the evaluator with its
tests and prose. Then the runs after, and the later part of 3.2.

## 9. Outcome

*30 December 2026:* built, compiled nowhere yet, not measured.

*31 December 2026:* merged (#2594) and measured by two pair runs, off the EPYC 7763. The runs before
the change are committed; the runs after it on the EPYC 7763 are owed.

**The files.** Runs 52700981285 and 52700988639 replace the EPYC 7763 files of their two classes, so
the `TIMESTAMP` filters have a kernel there for the first time. Sections 1, 2 and 6.1 quote the files
they replace: run 48147352005 of `d328da2c9b5` for the first class and 51484839507 of `7496a16b6c4`
for the second, which is also the baseline of row 656's part D. In the new file `ntz < ntz2` reads
33.0 ns a row against 50.3. `VarkaTwoLaneLongBenchmark` has its first x86 runner files, of the EPYC
7763 and the Xeon 6975P-C. All four ran at the CPU's own width: **none of them is at 128 bits**,
which section 6 left open. The pairs, five rounds a side of `8e4e34ec70d` against `e5ae62f3e50`, are
under `results/VARKA-870-pair-<run>/`.

One reading of the new file is not to be used: `timestamp_seconds(sec)` with one row in ten null, a
projection that does not fuse, reads 65.8 ns with Varka on against 40.2 with it off.

**The 8-byte copy is no longer slow** (`VARKA-870-pair-52783689304`, Xeon 6975P-C, 512 bits). ns a
row, medians, 20,000,000 rows:

| section | before | after |
|---|---:|---:|
| crossed, compare int64, output int64 | 8.7 | 2.6 |
| crossed, int64 and int32, either way | 10.1 and 10.0 | 3.8 and 3.7 |
| crossed, compare int32, output int32 | 1.6 | 1.5 |
| filter, column against column, int64 lane | 19.2 | 6.5 |
| filter, column against literal, int64 lane | 8.9 | 2.6 |

At 2,000,000 rows the same int64 filters gain 22 and 23 per cent, and the day-time interval's
comparison goes from 26.7 to 12.6. No row of 42 is slower by a tenth, by both the median and the best
round.

**The timestamp filters reach the bar on this CPU.** (*By the bar as it then read; 9.1 has the
owner's decision that it holds in every zone.*) The bar is twice the row path's rate under a
daylight-saving zone with the instants in no order (`PLAN.md` 1.2 item 10): the `America/Los_Angeles`
rows below and their `TIMESTAMP_NTZ` twin. UTC and +01:00 are controls, and miss it with nulls (`VARKA-870-pair-52783698834`, EPYC 9V74, 256 bits). ns a row, medians:

| section | row path | before | after | times the row path |
|---|---:|---:|---:|---:|
| `ts < ts2`, UTC | 57.9 | 40.0 | 26.4 | 2.2 |
| `ts < ts2`, +01:00 | 54.0 | 32.1 | 18.9 | 2.9 |
| `ts < ts2`, America/Los_Angeles | 50.1 | 31.8 | 16.5 | 3.0 |
| the same in time order | 49.5 | 30.4 | 16.2 | 3.1 |
| `ntz < ntz2` | 55.8 | 31.5 | 16.4 | 3.4 |
| `ts < ts2`, UTC, one in ten null | 50.1 | 30.4 | 30.0 | **1.7** |
| `ts < ts2`, +01:00, one in ten null | 47.3 | 28.1 | 27.2 | **1.7** |
| `ts < ts2`, America/Los_Angeles, one in ten null | 63.0 | 27.5 | 26.5 | 2.4 |
| the same in time order | 63.0 | 26.9 | 26.2 | 2.4 |
| `ntz < ntz2`, one in ten null | 62.3 | 28.8 | 25.9 | 2.4 |

No row of 100 is slower by a tenth, by both the median and the best round. The row path is unsteady
with nulls: under `America/Los_Angeles` its five rounds before the change read 47.6 to 63.8 ns, so the
2.4 there is 1.8 at the lowest round.

**The part that still costs** is the filter over columns with nulls: 26 to 30 ns a row where the
same filter without nulls takes 16 to 19 (26 under UTC, the first section of the class). The change
took 13 to 15 ns off the one and 0.4 to 2.9 off the other. Why is not known. The vector loop's only
extra work with nulls is one `Long.compress` and one read of the validity bits for each lane group,
which does not explain 10 ns. A profile of that section comes before any change. *It does explain
it: section 9.1.*

**The predictions.** They name the EPYC 7763, which has no run after the change, so none is settled;
this is what the other CPUs say. 1: 2.6 ns against at most 5, from 8.7 and at 512 bits. 2: 16.4 against at most 18, 3.4X. 3:
`ts` equals its twin in `America/Los_Angeles`, reads 26.4 and 18.9 against 16.4 in the first and
the seventh section of the class, and with nulls 30.0 under UTC against 25.9. 4: one projection of the two classes moves by more than a tenth by its
median, `greatest(ts, ts2)` with nulls, 10.6 per cent faster; by its best round it does not; of the int32 cases the most is 9.3 per cent faster. 5: no
run at 128 bits.

**Owed**, on `vecbricks/varka`, each on an EPYC 7763. The runs below are of master, which has had
rows 671, 686 and 811 since, so they say whether the bar is met and not what this change gave. For
that, at 256 bits, a pair run of `8e4e34ec70d` against `e5ae62f3e50` on the 7763; at 128, where a pair
run takes no JVM option, prediction 5 needs both commits run by themselves.

```
run() { gh workflow run benchmark.yml -R vecbricks/varka --ref master -f create-commit=false \
  -f generate-tpcds=false -f expected-cpu="AMD EPYC 7763" "$@"; }
for class in VarkaLongLaneThroughputBenchmark VarkaTimestampBaselineBenchmark \
    VarkaTwoLaneLongBenchmark; do
  run -f class="*.$class"
  run -f class="*.$class" -f extra-java-options=-XX:MaxVectorSize=16
done
```

### 9.1 The cost with nulls: the owner's decision, the cause and the fix

*31 December 2026, later.* **The owner decided that the bar of twice the row path's rate holds in
every zone**, not only under daylight saving. So UTC and +01:00 are not controls for the bar, as
the text above has them: with one row in ten null both miss it, at 1.7.

**The cause is `Long.compress`, which the runners' JDK no longer compiles to an instruction.** The
OpenJDK update tree's commit `86b58b61cf` ("8390852: Improve integer compression") makes
`C2Compiler::is_intrinsic_supported` answer false for `Long.compress`, `Integer.compress` and both
`expand`s, on every CPU, because of the wrong answers of JDK-8350896. The tag 25.0.5+8 does not have
it and 25.0.5.1+2, the build in the provenance of every file of both pairs, does. A call there is
the method's Java body: six rounds, each a chain of six shifts and exclusive ors and some ten
operations more, every one waiting for the last. "The vector loop's only extra work with nulls is
one `Long.compress`" above was right; that it costs an instruction was not.

What says so, none of it a profile:

- **It is in the copy.** The projections that make the same comparison and write a validity cost the
  same with nulls: `greatest(ntz, ntz2)` reads 7.2 without and 7.3 with them. So the scan, the reads
  of validity and the kernel are not it. The consumer does nothing for each row: the project
  above the filter computes nothing and forwards its column (`VarkaProjectExec.forwardedOrdinals`), and `noop`'s columnar writer drops the batch. The counters and
  the vectors allocated are per batch.
- **The change took 13 to 15 ns off the filter without nulls and 0.4 to 2.9 off the other**, though
  both had the same slow copy before it. The new copy is slow with nulls only.
- **The 4-byte copy makes the same call and shows it, by the lane group.** `INT filter CAST(i AS
  BOOLEAN)`, one column, on an EPYC 7763 with 25.0.5.1: 9.1 without nulls and 11.0 with them at 8
  lanes (`VarkaIntegralCastBaselineBenchmark-jdk25-runner-epyc7763-2-results.txt`), 10.2 and 14.3 at
  4 (`VarkaIntegralCastBaselineBenchmark-jdk25-runner-epyc7763-128bit-2-results.txt`). Both
  are about 16 ns a call: seven rows in eight are kept, so either section copies, and every lane
  group makes the call. With 25.0.5+8 a filter on two `DATE`
  columns read 15.2 without nulls and 14.2 with them: no such cost
  (`VarkaBooleanOutputBenchmark-jdk25-runner-epyc7763-results.txt`).
- **The sum.** `ts < ts2` copies two columns, four rows a group, and with nulls 87 groups in a hundred
  keep a row: 0.43 calls a row. At 16 ns a call that is 7 ns a row, and at 29 it is 12, all that
  the copy with nulls seems to cost over the one without. The int filter drops one row in eight at
  a fixed place, which predicts well, so its calls overlap; here the mispredicted branches of a random selection may stop that. The part between
  7 and 12 is not shown by anything read.

**The fix is 3.3.** It is written on `varka-870-null-copy`, compiled nowhere yet and not measured.

**Which types.** Every fixed-width column of 4 or 8 bytes: `TIMESTAMP`, `TIMESTAMP_NTZ`, `BIGINT`,
`DOUBLE`, `TIME`, the intervals, `DATE`, `INT`, `FLOAT`. The cost was the lane group's, so it is
greatest at two long lanes that compress (the Neoverse N2) and under half of that at 512 bits.
Columns of 1, 2 and 16 bytes and the nanosecond structs copy a row at a time and never made the call.

**Still there, and no cost today:** `emitShuffleFreeCheck` (`VarkaVectorWalk`) writes two `Long.expand`
calls a lane group into the check of a 64-bit decimal column with nulls. No kernel does by default: it
is the emit option `decimalCheckShuffleFree`, which is off.

**Predictions, registered before any run**, for the EPYC 9V74 at 256 bits, ns a row, medians. The
range is 7 to 12 ns off the reading above, a little widened:

| section, one in ten null | now | after | the bar |
|---|---:|---:|---:|
| `ts < ts2`, UTC | 30.0 | 17 to 23 | 25.0 |
| `ts < ts2`, +01:00 | 27.2 | 15 to 20 | 23.6 |
| `ts < ts2`, America/Los_Angeles, either order | 26.5 | 14 to 20 | 31 |
| `ntz < ntz2` | 25.9 | 13 to 19 | 31 |

1. Every zone reaches the bar. UTC has the least room. The bar of the last two rows is half of a row
   path that has read much lower; at its lowest, 47 ns, it would be 23.
2. The same filters without nulls do not get slower, and gain at most 2 ns.
3. At 8 lanes a filter that copies two 4-byte columns with nulls, `d < d2`, gains 4 to 7 ns, and one
   that copies one column about 2. Without nulls neither moves by a tenth.
4. `l < l2` with nulls gains as `ntz < ntz2` does. On the Neoverse N2 it gains more, 10 ns or more.
5. No projection moves by a tenth.

**What would prove it wrong.** If the sections with nulls gain under 5 ns, the cause is mostly
elsewhere and a profile is next. On the code before the fix it must show the shifts of
`Long.compress` inlined in `compressLanes`, no `pext`, and `-XX:+PrintInlining` must not say
`(intrinsic)` beside `java.lang.Long::compress`; the share of those shifts, times the reading, is the
cost of the call.

**Owed for the fix.** First the pair, on any CPU, `<n>` being the pull request and `base` the commit
before the fix, so that nothing else is in the difference; then a CPU with AVX-512, and Arm.

```
pair() { gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f pair=true \
  -f base=67b2dde82f1 -f rounds=5 -f generate-tpcds=false "$@"; }
pair -f class=VarkaTimestampBaselineBenchmark,VarkaBooleanOutputBenchmark
pair -f class=VarkaTwoLaneLongBenchmark,VarkaIntegralCastBaselineBenchmark
pair -f class=VarkaTimestampBaselineBenchmark -f expected-cpu="AMD EPYC 9V45"
pair -f class=VarkaTwoLaneLongBenchmark -f runner=ubuntu-24.04-arm
```

A pair run takes no JVM option, so at 128 bits `VarkaIntegralCastBaselineBenchmark` is run by itself on both
commits, on the EPYC 7763, with `-XX:MaxVectorSize=16`. The six runs on the EPYC 7763 above are
better dispatched after the fix is merged. No class times a filter that keeps rows with a null, so
the third way of 3.3 has tests and no reading.

**The long lane at 128 bits after the change, 1 January 2027.** Batch 6's head `4e2032e1326`, run
53090909205, an EPYC 7763: `VarkaTwoLaneLongBenchmark-jdk25-runner-epyc7763-128bit-results.txt`, one
run. No section that a kernel serves reads slower than the row path. The comparison of two `DOUBLE`
columns as an output is level with it. The filters of one comparison are the row path's at this width; one of
them, the same plan on both sides, reads 77 ms against 110, so a single run is no finer than that.

### 9.2 The runs on the EPYC 7763 and the pairs after the fix, 1 January 2027

**The bar is met at 256 bits in every zone, with nulls and without.**
`VarkaTimestampBaselineBenchmark` at `e2cdbb6d2a0`, run 53084777882, best times, ns a row
(`VarkaTimestampBaselineBenchmark-jdk25-runner-epyc7763-kernels-results.txt`; before the change,
`-epyc7763-results.txt`):

| filter | row path | Varka before | Varka now | times the row path |
|---|---:|---:|---:|---:|
| `ts < ts2`, UTC | 52.7 | 38.7 | 18.3 | 2.9 |
| `ts < ts2`, +01:00 | 45.1 | 31.5 | 13.7 | 3.3 |
| `ts < ts2`, America/Los_Angeles | 47.7 | 30.0 | 12.9 | 3.7 |
| the same in time order | 44.5 | 29.8 | 12.5 | 3.6 |
| `ntz < ntz2` | 51.2 | 33.0 | 12.0 | 4.3 |
| `ts < ts2`, UTC, one in ten null | 44.5 | 29.6 | 16.1 | 2.8 |
| `ts < ts2`, +01:00, one in ten null | 42.3 | 27.9 | 14.3 | 3.0 |
| `ts < ts2`, America/Los_Angeles, one in ten null | 58.8 | 29.0 | 13.0 | 4.5 |
| the same in time order | 58.8 | 28.6 | 13.3 | 4.4 |
| `ntz < ntz2`, one in ten null | 58.9 | 29.2 | 13.8 | 4.3 |

The run is red because its Casts job drew other CPUs; this class finished on an EPYC 7763.

**The fix of 9.1 took off what it was meant to.** Two runs of pairs, base `67b2dde82f1`, head
`aec358b79c6`. The head is all of batches 5 and 6, so the difference is not the fix's alone. Medians
of five JVMs a side, ns a row, one row in ten null:

| filter, CPU, bits | before | after |
|---|---:|---:|
| `l < l2`, EPYC 7763, 256 | 23.0 | 12.7 |
| `x < x2`, EPYC 7763, 256 | 22.7 | 12.7 |
| `i < l`, EPYC 7763, 256 | 19.5 | 11.4 |
| `ntz < ntz2`, Xeon 8573C, 512 | 17.1 | 10.0 |
| `ts < ts2`, UTC, Xeon 8573C, 512 | 21.1 | 13.8 |
| `CAST(i AS BOOLEAN)`, Xeon 6975P-C, 512 | 5.9 | 5.0 |

The filters that copy two 8-byte columns gain 10 ns at four lanes, past the 5 ns under which 9.1
would have looked elsewhere. No row of the three classes is slower by a tenth by both the median and
the best round: 0 of 104, of 68 and of 48. The files are
`results/VARKA-870-pair-53116677772-timestamp`, `-53116689734-two-lane` and `-53116689734-cast`.

**The fourth class of the pairs has no reading, and it is an error and not a loss.** The job of
`VarkaBooleanOutputBenchmark` in run 53116677772, on an EPYC 9V45, ended with "the base run failed"
in its first round: the base is the code before the fix, and no row was timed on either side. What
failed is not in the log, since `dev/varka_bench_regen.sh` (line 269) sends what sbt prints to
`/dev/null`. The class is the same file on both sides. It is the one that would read prediction 3 of
9.1, `d < d2`; no clause of the row needs it.

**The long-lane classes** at 256 bits, run 53090896398, against the files before the change:
`VarkaLongLaneThroughputBenchmark-jdk25-runner-epyc7763-2-results.txt` and
`VarkaTwoLaneLongBenchmark-jdk25-runner-epyc7763-2-results.txt`. No Varka row of either, nor of the
timestamp class, takes a tenth more time than before.

**At 128 bits**, run 53090909205, `VarkaLongLaneThroughputBenchmark` finished on the EPYC 7763, and
its file is not committed. `dev/varka_bench_gate.py` refuses it, since five filters over a 64-bit
lane do not beat the row path. They are the row path: the file says of each that Varka declined it
at two long lanes. The gate has to learn to read that line before the file goes in. There is no file
before the change on this CPU for the two long-lane classes. The timestamp class has both
(`-epyc7763-128bit-results.txt`, `-epyc7763-kernels-128bit-results.txt`): one section that a kernel
serves reads slower than before, `hash(ntz)` with nulls, 10.0 ns against 8.6, one run a side. No
filter's copy is in it.

**The predictions of 6.1**, on the CPU they name:

1. Holds: int64, int64 crossed reads 2.6 ns, where at most 5 was predicted, from 12.2.
2. Holds: 12.0 against at most 18, 4.3X.
3. Holds for `America/Los_Angeles`, 12.9 against 12.0 and, with nulls, 13.0 against 13.8. **Wrong**
   for UTC, 18.3 and 16.1, and for +01:00 without nulls, 13.7: the first sections of the class read
   slower, as they did on the EPYC 9V74.
4. Not settled: other rows merged between the two commits, and the int32 filters got faster too.
5. Not settled, with no file before the change.

**Those of 9.1** name an EPYC 9V74 at 256 bits, which has no run. On the EPYC 7763 every zone
reaches the bar (1), and the pair has no projection that moves by a tenth by both measures (5).

**What is left.** By these readings the clauses of "Done when" are met but for two things: the
long-lane file at 128 bits, which the gate refuses, and `hash(ntz)` at 128 bits, whose second run
settles whether it is slower. The copy of the columns the projection drops (3.2) is no clause.

## 10. Row 915: the columns of a bit and of 1, 2 and 16 bytes

`SELECT i, c FROM t WHERE k >= 10` with a `DECIMAL` `c` copied the kept values of `c` through
Arrow's `copyFromSafe`: a test of the selection and a call for each row.

**The admission check.** `VarkaFilterNarrowingBenchmark`, 5,000,000 rows, 90% of them kept at
random, run 53236983175 (EPYC 7763, 256 bits) and run 53228397977 (EPYC 9V45, 512 bits), one run
each. The cost is a column's copy beyond the copy of a `BIGINT` in its place, in ns a row; the share
is of the whole query. The rule, written before the runs: build it at 2 ns and 15% or more. The
files are `results/VARKA-915-filter-epyc7763.txt` and `results/VARKA-915-filter-epyc9v45.txt`, each
with its provenance beside it; a time is taken from the rate, which has more digits.

| column | EPYC 7763 | share | EPYC 9V45 | share |
|---|---:|---:|---:|---:|
| `DECIMAL(18,2)` | 8.19 | 49% | 5.12 | 54% |
| `BOOLEAN` | 8.26 | 52% | 5.36 | 60% |
| `SMALLINT` | 15.08 | 66% | 8.26 | 70% |

At 1% kept the cost is about 1 ns or less on both. No query there is slower than Spark's row path.

**What is built.** `SelectionVectorOps.compactFixed` reads 64 bits of the selection at a time and
copies one value for each set bit, in a loop for each width. A `BOOLEAN` column's data is a bitmap
and is packed as the validity is, 64 rows at a time. The validity takes the pass of 3.3. That is
every fixed width Spark reads from Arrow, so the copy of a row at a time is gone.

There is no vector form. x86 has `compress` for lanes of 1 and 2 bytes only with AVX-512 VBMI2, and
a 256-bit vector holds two decimals. If the run after shows a cost left at 512 bits, that form is
the next step for `SMALLINT` and `TINYINT`.

**Predictions, registered before the run.** At 90% kept, on both CPUs:

1. Each of the three queries is within 2 ns a row of the one with the `BIGINT`.
2. At 1% kept none is slower than before by a tenth.
3. The `INT` and `BIGINT` sections do not move by a tenth: their copies are unchanged.

*Outcome, 2 January 2027: written, not measured, and not compiled on the laptop.*

## 11. Row 916: the columns only the predicate reads

`SELECT i2 + i3 AS v FROM t WHERE k >= 10` needs `k` for the condition alone, and the filter copied
its kept values beside those of `i2` and `i3`. Nothing read the copy.

**The admission check.** The two runs of section 10, 90% of the rows kept. An `INT` copy is a third
of what "k dropped" costs beyond its table with every row kept, where nothing is copied; a `BIGINT`
copy is what "INT beside BIGINT" costs beyond its own such table and two `INT` copies. Each is given
with its share of its own section's time. The rule, written before the runs: build it if, at 1% or
at 90% kept, a copy is 10% or more of its section and 5% or more of "k dropped, computed, to rows".

| a copy of | EPYC 7763, ns a row | share | EPYC 9V45, ns a row | share |
|---|---:|---:|---:|---:|
| `INT` | 1.28 | 17% | 0.44 | 12% |
| `BIGINT` | 2.15 | 26% | 0.75 | 20% |

The `INT` figure is an upper bound, as it holds a third of what the three copies share. Of the query
above, with its kernel and its rows, one `INT` is 6.5% on the EPYC 7763. On the EPYC 9V45 it is 4.6%
at 90% kept, and 13.6% at 1%, where the rule is met. One run gives each figure.

**What is built.** Where a Varka projection is planned over a Varka filter, the filter is given the
columns that the projection's entries read, the ones no kernel computes included
(`VarkaFilterExec.narrowedTo` sets `required`). There are three such places: the rule's arm for a
projection that fuses, its arm for one that only forwards columns, and
`VarkaFilterColumnarToRowExec.columnarSibling`, which the cache's writer asks for. They are the
filter's whole output: the compacted batch, the batch handed on where every row is kept, and the
batch of the row path have those columns and no other. An operator that asked for a column left out
would fail to bind it when its task starts, so there is no stale or empty vector to read by mistake.
The predicate reads the child's batch, as before.

Unchanged: a filter whose projection reads every column; one with a conjunct left to Spark's row
filter, which converts rows from the selection and copies no batch; and any query whose projection
only forwards columns to a row consumer, which is that same row node (VARKA-78). The ordering and
partitioning a filter reports stay its child's, and the projection above maps them as it did.

**Predictions, registered before the run.** Before is
`results/VARKA-916-filter-before-epyc7763.txt` and `results/VARKA-916-filter-before-epyc9v45.txt`,
the runs after row 915. A whole run can be slower than another: on the EPYC 9V45 "k read", which row
915 did not change, took 3.29 ns a row in one run and 4.17 in the next. So what is compared is a
section's *copy cost*, its time at 90% kept less its time with every row kept in the same run. That
of "k read" was 1.31 and 1.34 ns there. Five sections under the columnar sink drop `k`: "k dropped"
and the four of an `INT` beside another type. Their mean copy cost before is 4.65 ns a row on the
EPYC 7763 and 1.86 on the EPYC 9V45. "k read" is the control.

1. On the EPYC 7763 the mean falls by 0.6 ns or more, after the control's change is taken off.
2. On the EPYC 9V45 it falls by 0.2 ns or more, likewise. Between 0 and 0.2, a second run on each
   side decides.
3. With every row kept, the five sections move as the control does. The saving in "k dropped,
   computed, to rows" is too small a part of it for one run to show.

*Outcome, 2 January 2027: written, not measured, and not compiled on the laptop.*
