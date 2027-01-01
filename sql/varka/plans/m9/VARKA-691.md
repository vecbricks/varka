# VARKA-691: The zone kernels measured

*Planned on 31 December 2026, before any timed run of a zone kernel in its class. A reader needs
this file and `VARKA-657.md` 3.5 and 6.*

## 1. Where this came from

`VARKA-657.md` gave every zone conversion five ways to run (one offset, two steps, eight steps, the
table, and a ladder that picks among them for each batch) and left every choice of cost to this
row. Rows 657, 682, 685, 686, 689 and 693 built the kernels and left their timed runs here.

## 2. The admission check, done

What is asked, and which class answers it. A class in **bold** is this plan's.

| question | class | state |
| :--- | :--- | :--- |
| a step as a blend, as a masked add, or with no mask | `VarkaZoneStepBenchmark` | built |
| the fill of a batch, one offset and steps against `java.time` | `VarkaBatchArgsBenchmark` | built |
| the table's indices for the whole batch or beside each gather | `VarkaZoneIndexBenchmark` | built |
| the packed table against three gathers; the table against the steps for `ToLocal` | `VarkaZoneTableBenchmark` | row 686, part d: built on `varka-686d-table-benchmark`, and its runs wait for it |
| the table against the steps for the three rules of a local time (`VARKA-693.md` 6) | **`VarkaZoneRuleBenchmark`** | missing |
| three fields in one method group and in two; several nodes of one zone | **`VarkaZoneSharingBenchmark`** | missing; `VARKA-692.md` |
| G7: each function against the row path | `VarkaTimestampFieldsBaselineBenchmark` and its Casts, Arithmetic and ZoneFunctions siblings | built |
| the pass over a batch against the cache's statistics | `VarkaCachedRangeBenchmark` | row 687, part b |
| the surface against stock Spark | `varka-surface-benchmark.yml` | built; its entries are turned by this row |

**One arm is declined by name: "hoisted broadcast vectors against scalar arguments".** `vechrono`
ran both, and on no CPU did hoisting win beyond the runs' scatter, while on an EPYC 7763 it lost by
three quarters over a year (`vechrono`, `bench/results/to-local-epyc7763-2026-12-25.txt`,
`kernelShaped` against `steps`). An option for it would double the arms of the matrix for a form
that is level at best.

**Two premises of the row did not hold.** Row 655's unfused run of the surface was never committed,
so there are no unfused twelve files to stand beside. The arm `varka-cache-jdk25` of this row's own
run, Varka off over the same Arrow cache, is that baseline on the same machine; `varka-off-jdk25`
also has another cache format. And no form has scalar loads yet (row 686, part e), so
`VARKA-686.md`'s P12 waits for that part.

## 3. The design

### 3.1 `VarkaZoneRuleBenchmark`

Four nodes: `ToLocal`, the control, and `ToInstant` by `EARLIER` and by `GAP_END`, and
`ToInstantKept`. Each runs over 297 days of 2021, which hold two changes of `America/Los_Angeles`,
under two steps, eight steps and the table; and over 1389 days, eight changes, under eight steps and
the table. These are `VarkaZoneTableBenchmark`'s ranges. `GAP_END` is the cast of a `DATE` and
`ToInstantKept` a sum of days, whose local times are computed, so their tables' indices are spilled,
as `VARKA-693.md` 3.3 says; the other two read a plain column and take the index map. The steps have
no branch, so eight steps cost the same for three changes as for eight, and the second range decides
for all of them. Ten years and 1900 to 2100 run under the table alone, since no steps cover them.

Every row is compared with `java.time` before it is timed, and some rows lie inside each gap and
overlap, where the rules differ. The reading is the median over the stack
depths, as in the other zone classes.

### 3.2 What is deliberately unchanged

No default moves here. A default that a rule of section 6 changes is a pull request of its own,
which cites the results file.

## 4. Files

| file | what |
| :--- | :--- |
| `VarkaZoneRuleBenchmark` | 3.1 |
| `VarkaZoneBenchmarkBase` | the columns, the calls of a batch, the check and the sweep, for this class and `VARKA-692.md`'s |
| `Timestamps`, `DateSurfaceBenchmark`, `TimestampsTest` | the surface's entries held to kernels, on a branch of its own |

## 5. Tests, and what each is for

The benchmarks check themselves: every row of every kernel against `java.time`, the steps of a range
against its count of changes, and C2 code before and after each sweep. A dry run
(`-Dvarka.bench.dryRun=true`) does all of it but the timing. `TimestampsTest` holds the surface's
entries.

## 6. The measurement

**A class of hosts** is an architecture and a width: x86 at 512, 256 and 128 bits, Arm at 128. Two
runs or more read it, on whatever CPU they draw, and every run counts. No third run breaks a tie.

### 6.1 The rules, written before the runs

| choice | rule |
| :--- | :--- |
| the step's mask | `VARKA-689.md` 0.6 |
| the indices of a gather, `zoneIndex` | `VARKA-686.md`, the comparison of part f |
| the step's form, `zoneStep` | `VARKA-682.md`, the measurement that picks the default step |
| where the table starts | it takes over from the eight steps (three to eight changes) at a width if its median is at most 0.90 of theirs over 1389 days, for **every** node, in every run of the width; and from the two steps by the same test over 297 days. A kernel has one form for all its nodes, so a win for some nodes only is recorded, and is a row of its own if it is under 0.75 |
| a node's place on the ladder at 128 bits on x86 | unchanged: `VARKA-689.md` 4.10 gives the verdicts |
| the grain, row 685's part e | `VARKA-685.md`, the gate of part e |
| G7 | five times the row path for `hour(ts)` and `CAST(ts AS DATE)` over a year in no order in `America/Los_Angeles`, at 256 bits on an EPYC 7763, by the best times, in both runs. A miss is recorded with the part of the time that is not the kernel, which names the lever |

### 6.2 The runs that are owed

`EXCLUDE` is `-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*`.
Each line is dispatched twice. "Any" leaves `expected-cpu` blank. A line with no width takes the
CPU's own, which is 512 bits only on a draw with AVX-512.

| class | host | `extra-java-options` |
| :--- | :--- | :--- |
| `VarkaZoneStepBenchmark` | EPYC 7763, then EPYC 9V45, which `VARKA-682.md`'s rule names | `$EXCLUDE` on both; on the 9V45 also `$EXCLUDE -XX:MaxVectorSize=32` |
| `VarkaZoneStepBenchmark` | any | `$EXCLUDE -XX:MaxVectorSize=16` |
| `VarkaZoneStepBenchmark` | `ubuntu-24.04-arm` | `$EXCLUDE` |
| `VarkaBatchArgsBenchmark` | EPYC 7763, which its predictions name | none; `-XX:MaxVectorSize=16` |
| `VarkaZoneIndexBenchmark` | any | `$EXCLUDE`; `$EXCLUDE -XX:MaxVectorSize=32`. Not 128 bits on x86: it refuses a host with no gather |
| `VarkaZoneTableBenchmark` | any | `$EXCLUDE`; `$EXCLUDE -XX:MaxVectorSize=32`; `$EXCLUDE -XX:MaxVectorSize=16`. One 256-bit run on an EPYC 7763, which its predictions name |
| `VarkaZoneRuleBenchmark` | any | `$EXCLUDE`; `$EXCLUDE -XX:MaxVectorSize=32`. Not 128 bits on x86, as above |
| `VarkaZoneRuleBenchmark` | `ubuntu-24.04-arm` | `$EXCLUDE` |
| `VarkaZoneSharingBenchmark` | any | `$EXCLUDE`; `$EXCLUDE -XX:MaxVectorSize=32` |
| the four timestamp baselines | EPYC 7763, which G7 names | none; `-XX:MaxVectorSize=16` |
| the surface, `benchmark=timestamp`, `stop-after=run` | EPYC 7763, whose width is 256 bits and whose name the labels have | `label-suffix=-zen3`; and `label-suffix=-zen3-128bit` with `extra-confs=spark.driver.extraJavaOptions=-XX:MaxVectorSize=16`. Once each |

At 128 bits on x86 Varka refuses seven of the surface's sixteen entries by name: `minute`, `second`,
the two `date_trunc`, the sums with a day and with a month, and the filter
(`Timestamps.REFUSED_AT_TWO_LANES`). The run lets those plan on the row path, and its `# plan:`
lines say which did. The other nine are held to their kernels as at any width.

### 6.3 Predictions, registered before the runs

`VARKA-657.md` 6.1, `VARKA-682.md` 7, `VARKA-686.md` 7 and `VARKA-693.md` 6.1 hold theirs. Added:

1. At 256 bits the table does not take over from the two steps for any node, and takes over from the
   eight steps for `ToInstantKept` alone. So no threshold moves.
2. `hour(ts)` and `CAST(ts AS DATE)` meet G7's bar at 256 bits. At 128 bits `hour(ts)` stays under
   it: the committed run on a Xeon 6975P-C reads 1.5X.
3. Over ten years `hour(ts)` meets the bar too, now that the table answers those batches.

## 7. Risks

1. Two runs of a class may land on CPUs that disagree. The rule then changes nothing, which is right
   for a default that all of them share.
2. `VarkaZoneRuleBenchmark` has 28 kernels at one call site. Every arm pays the same dispatch, so
   the ratios stand and the absolute times are a little high.

## 8. Sequencing

The two plans and `VarkaZoneRuleBenchmark`; the surface's entries; the runs, by the lead,
that of `VarkaZoneTableBenchmark` when row 686's part d is merged; then a results pull
request that applies 6.1, writes `VARKA-657.md` 9 and closes the row.

## 9. Outcome

*Open. Read on 1 January 2027 are the runs of 6.2 that had finished. Owed are G7, the grain's gate,
the surface, and the second runs named below.*

### 9.1 The choices, by the rules of 6.1

| choice | answer | final, or waiting for |
| :--- | :--- | :--- |
| the step's mask | x86 at 256 bits and Arm: no mask loses. x86 at 128 bits: it wins again | final |
| the indices of a gather | `MAP` stays (`VARKA-686.md` 11, part f) | final |
| the step's form | `BLEND` stays (`VARKA-682.md` 11) | final; the EPYC 9V45 at 512 bits says only whether the owner is asked for a default by width |
| where the table starts | it takes over from no steps, at no width | final: one failing run settles a rule that asks for every run. The second runs at 512 and 256 bits, 53116979100 and 53116985618, are still owed by 6.2 |
| a node's place at 128 bits on x86 | unchanged | row 689 |
| the grain | not read | `VarkaTimestampFieldsBaselineBenchmark` on an EPYC 7763, twice |
| G7 | not read | the same, and its Casts sibling. Run 53084777882 has done the first and has the second queued; one more of each is owed |

No default moves, and no rule here asks for code.

### 9.2 The table against the steps

The table's median over the steps', `VarkaZoneRuleBenchmark`. Every row of every kernel was
`java.time`'s.

| bits, CPU, run | against | `ToLocal` | `EARLIER` | `GAP_END` | `ToInstantKept` |
| :--- | :--- | ---: | ---: | ---: | ---: |
| 512, Xeon 6973P-C, 53116143103 | 2 steps | 4.115 | 3.729 | 3.797 | 2.903 |
| | 8 steps | 1.858 | 2.097 | 1.496 | 1.005 |
| 256, EPYC 9V45, 53116151500 | 2 steps | 7.807 | 7.988 | 8.077 | 4.735 |
| | 8 steps | 2.186 | 2.050 | 2.249 | 1.081 |
| 128, Neoverse N2, 53116159889 | 2 steps | 4.611 | 4.737 | 4.992 | 4.582 |
| | 8 steps | 1.056 | 1.076 | 1.569 | 1.517 |
| 128, Neoverse V3, 53116992286 | 2 steps | 4.496 | 4.767 | 4.774 | 3.517 |
| | 8 steps | 1.514 | 1.592 | 1.594 | 1.109 |

The bound is 0.90 for every node in every run, and the least of the 32 is 1.005. So there is no win
of one node to record either. `VarkaZoneTableBenchmark` on an EPYC 7763 at 256 bits says the same of
`ToLocal`: 5.18 and 1.91 (`VARKA-686.md` 11).

The files are `VarkaZoneRuleBenchmark-jdk25-runner-*` in `sql/catalyst/benchmarks/`. The Neoverse
V3's run is at `aec358b79c6` and the others are at `7ce4e0dafcf`.

### 9.3 The step's mask

`R` of `VARKA-689.md` 0.6, no mask over the lower of the two masked medians:

| class | CPU, run | `R` at 2 steps | `R` at 8 |
| :--- | :--- | ---: | ---: |
| x86, 256 bits | EPYC 7763, 53116701764 | 1.859 | 2.370 |
| x86, 256 bits | EPYC 9V45, 53116724725 | 1.511 | 1.348 |
| x86, 128 bits | Xeon 8573C, 53116107936 | 0.020 | 0.025 |
| Arm, 128 bits | Neoverse N2, 53116117627 | 1.823 | 1.271 |
| Arm, 128 bits | Neoverse N2, 53116972989 | 1.823 | 1.272 |

That section had no run at 256 bits. Now no mask loses there, as it does at 512 bits and on Arm, so
the emitter's own default keeps the mask by its item 4. At 128 bits on x86 it is the third run that
no mask wins, and its kernels allocate nothing. The files are
`VarkaZoneStepBenchmark-jdk25-runner-*`.

### 9.4 What is known of the two that were not read

- **The grain.** Two older runs on an EPYC 7763 at 256 bits time `second(ts)` over a year in no
  order at 1.04 and 1.05 times the week, by the minimums: 13.2 ns a row against 12.7
  (`results/VARKA-686-table-fields-epyc7763-results.txt`), and 14.5 against 13.8
  (`results/VARKA-869-fields-epyc7763-results.txt`). The gate opens at 1.10. They are at two older
  commits and are not this row's runs, so they do not close the gate; they suggest that it stays
  shut.
- **G7.** The same two files have `hour(ts)` over that year at 8.0 and 7.4 times the row path, where
  the bar is 5. No committed run on an EPYC 7763 at 256 bits has the kernel of `CAST(ts AS DATE)`.

### 9.5 The predictions

| prediction | score |
| :--- | :--- |
| 6.3, 1 | the table does not take over from two steps: holds. It takes over from eight for `ToInstantKept`: **wrong**, 1.081 at 256 bits. That no threshold moves holds |
| 6.3, 2 | at 128 bits `hour(ts)` stays under the bar: holds in one run, 1.07 times the row path (`results/VARKA-668-sections.txt`). The rest waits for G7's runs |
| 6.3, 3 | waits for the same |
| `VARKA-693.md` 6.1, 1 | not scored: it names an EPYC 7763. On the EPYC 9V45 it would hold: over ten years `EARLIER` takes 0.95 of `ToLocal`'s time, `GAP_END` 1.29 and `ToInstantKept` 1.27 |
| `VARKA-693.md` 6.1, 2 | eight steps win for `EARLIER`: holds, 2.050 at 256 bits. The table is level or better for `ToInstantKept`: **wrong** at 256 bits, 1.081, and level at 512, 1.005 |
| `VARKA-657.md` 6.1, 5 | **wrong**: on the EPYC 7763 at 256 bits the kernel of the packed table takes 1.59 ns a row, where under 0.7 was predicted, and three gathers take 3.01, where 0.9 was |
| `VARKA-657.md` 6.1, 6 | no run has nine changes. On the EPYC 7763 a step from the third to the eighth costs 0.088 ns, so steps would meet the table at about seventeen changes, not nine. That is an estimate, and no form lies between eight steps and the table |
