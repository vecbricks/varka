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

- Columns of 1, 2 and 16 bytes keep the copy of a row at a time.
- **Columns the projection drops are still copied.** `SELECT ts ... WHERE ts < ts2` copies `ts2`
  for nothing. Skipping it needs the filter to know what its consumer reads, and is a later pull
  request of this row.
- VARKA-128's guard, a scalar copy where few lanes of a group are kept, and its ladder of
  selectivities stay in `m10/SCOPE.md` item 39.
- The titles of the timestamp benchmark's filter sections. They name the condition alone
  (`TIMESTAMP ts < ts2, UTC, ...`); the committed results are matched by title, so the class
  comment says which sections are filters instead.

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

The int suite has no sliced buffer, and none is added: `filterCompact` takes a vector's whole
buffers. The memory sanitizer sees the four buffers of either arm, mapped by `VarkaSegments.map`.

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
   the same cost today.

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

**The timestamp filters reach the bar on this CPU.** The bar is twice the row path's rate under a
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
which does not explain 10 ns. A profile of that section comes before any change.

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
