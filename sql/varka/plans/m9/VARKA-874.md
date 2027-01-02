# VARKA-874: What the check of an overflowing day costs date_add

## 1. Where this came from

Row 809 made `date_add` and `date_sub` decline a batch where the day leaves `INT`. Its last pairs,
on an EPYC 7763, read `date_add(d, 3)` 9.6% slower at the default width and 8.1% at 128 bits, and
`year(date_add(d, i))` 9.3% and 4.6% (`VARKA-809.md` 6.2). Those pairs hold everything merged
between their commits. Row 874 asks for a pair of the check alone, over a larger table.

The pair is built and has not run. The stored runs do not answer its question (2.2), so it is worth
running. The check has no mask to take away for two of the three shapes, so a fix would be small
(6.3).

## 2. The admission check, done

Read on 1 January 2027 at 7ce4e0dafcf (batch 6). No Java ran.

### 2.1 What "the guard of the day" is

Three things, all chosen in `VarkaChronoCompiler.shiftedDay`:

| shape | the check | a mask in the loop |
| :--- | :--- | :--- |
| `date_add(d, 3)`, `date_sub(d, 5)` | the date column's bound, years 1 to 9999: a min and a max into two accumulators, compared once after the loop (`Analysis.accumulatesRange`) | **none**, and no validity is read |
| `date_add(d, i)` | `IntArith` in `FAIL` mode: the sign test of the sum | yes: a compare, and the validity as a mask |
| `year(date_add(d, i))` | the date column's bound, as in the first line. The guard of the moved day is older than row 809 | none that row 809 added |

### 2.2 What the stored pairs say, and what they cannot

From `results/VARKA-809-pair-51872559270/` and `results/VARKA-809-pair-51872562557/`, whose base has
no check and whose head has it, with everything else merged between them. `chain depth 1` of
`VarkaThroughputBenchmark` is `date_add(d, 1)` over the same table: the same kernel as the section
`date_add`, later in the class. Millions of rows a second, three JVMs a side; the change is by
median and by best, + faster.

| section, width | base | head | change |
| :--- | :--- | :--- | :--- |
| `date_add`, default | 77.1, 82.4, 87.0 | 74.5, 70.2, 76.6 | -9.6%, -12.0% |
| `date_sub`, default | 98.9, 98.7, 111.4 | 101.6, 92.6, 99.1 | +0.2%, -8.8% |
| `chain depth 1`, default | 209.5, 242.7, 250.3 | 185.3, 241.4, 191.5 | -21.1%, -3.6% |
| `chain depth 4`, default | 203.1, 239.2, 245.2 | 193.8, 235.5, 191.4 | -19.0%, -4.0% |
| `shared subchain`, default | 142.8, 182.6, 175.8 | 144.9, 144.7, 146.0 | -17.6%, -20.0% |
| `date_add`, 128 bits | 81.6, 85.5, 81.8 | 74.4, 79.7, 75.2 | -8.1%, -6.8% |
| `date_sub`, 128 bits | 98.2, 101.2, 100.2 | 101.6, 97.0, 102.9 | +1.4%, +1.7% |
| `chain depth 1`, 128 bits | 206.8, 224.9, 219.0 | 204.5, 173.0, 229.8 | -6.6%, +2.2% |
| `chain depth 4`, 128 bits | 208.6, 209.1, 220.8 | 207.5, 200.1, 230.8 | -0.8%, +4.5% |
| `shared subchain`, 128 bits | 158.5, 140.7, 158.7 | 149.6, 147.6, 167.7 | -5.6%, +5.7% |

- **`date_add` is the class's first section**, and about two thirds of its time is not there when
  the same kernel runs later in the same JVM. The likely reason is code not compiled yet; no run
  shows it. So most of what that section times is not the kernel.
- **The later sections do not time the kernel either.** They take 8 to 10 ms over 2 million rows,
  and one query over 1,000 rows takes 8.9 ms on this CPU (`VARKA-812.md` 9). The chains' best JVMs
  bound what the check adds to a query at about 0.2 ns a row, and do not say what it adds to the
  kernel.
- **One later section disagrees**: `shared subchain`, `date_add(d, 1)` beside a `datediff` of it, is
  20.0% slower by best at the default width and 5.7% faster at 128 bits. It is not explained.
- `year(date_add(d, i))` was timed once in each run, among the first sections, and no later section
  holds it.

So they show that the check is not all of the 1.3 ns a row which `date_add` lost at the default
width. They do not show that it costs nothing, and only a larger table can.

### 2.3 How much the check can cost

Row 379 timed this min and max alone, on the laptop at 256 bits: `datediff + 1` over a batch of
4,096 rows takes 91 ns without it and 219 with it where there are nulls, 113 and 227 where there are
none (`m7/VARKA-379.md` 11.6). That is about 0.03 ns a row. By cycles: C2 does not split an
accumulator over its unrolled copies, so the two cost at most a cycle a lane group, 8 rows at 256
bits and 4 at 128. That is an estimate for this kernel, not a reading of it.

### 2.4 Batch 6 and row 680's study

- **They do not explain it.** Row 680 studied rows handed to `count`: on the EPYC 7763 Spark takes
  41.2 ns a row, Varka 48.7, and the block writer of row 871 26.6 (`VARKA-680-ROWS.md` 2.1 and 3.1).
  The shapes here are written to `noop`, which takes batches, so no row is handed over and row 871
  does not change them.
- **They show how little it matters to a query that reads rows.** The kernel is 1 ns of the 48.7.
- **They change the row-consumer sections**, where `VARKA-809.md` 6.4 read its largest losses. Those
  are the handover, not the kernel, and row 871's own before and after times them.

## 3. The design

### 3.1 The branches

Local, never to be merged, made from 7ce4e0dafcf. At each width the base is the head's own parent.

| width | base, without the check | head, the tree as it is |
| :--- | :--- | :--- |
| default | `scratch-874-no-guard`, 11c5ff1e9e8ed1d4f7950ae839ba041f555c8ff3 | `scratch-874-guard`, 9b6a9707399 |
| 128 bits | `scratch-874-no-guard-128`, 2e9df5d260f9d503ee692d1419bbd1210c2dd533 | `scratch-874-guard-128`, 296734fb80e |

- The only difference of two sides is the body of `shiftedDay`. The base answers a day that leaves
  `INT` wrong, as before row 809.
- Pair mode reads no `extra-java-options`, so 128 bits needs branches of its own: they add
  `-XX:MaxVectorSize=16` to the tests' JVM in `SparkBuild.scala`.

### 3.2 The benchmark

`VarkaDayGuardBenchmark`, on the scratch branches alone: the four shapes and `dayofweek(d)`, over 20
million rows written to `noop`, with Spark's row path beside each.

- **The control comes first**: `dayofweek(d)` shifts no day, so it should not move. Every query also
  runs on both sessions before the first section, for the reason of 2.2.
- **The offset stays under 2 million.** A calendar field declines a day past about 11 million, so an
  offset that grows with 20 million rows would time the row path. Each query is checked to run every
  batch in the kernel.
- **Each section's first line is the vector width and the compiled tree**, so the file shows which
  side has the check: `guardedRange` in the tree of a literal shift and of `year`, and a checked sum
  for `date_add(d, i)`. `VARKA-809.md` 6.1 had no such line. If the two sides' trees are equal, the
  run says nothing.

## 4. Files

No file of the product changes.

## 5. Tests, and what each is for

None. The branches were never compiled: only the run does that.

## 6. The measurement

Six jobs: the pair twice at each width, as the row asks, and an A/A pair at each, whose spread is
the band of 6.2. They can run side by side. Only the two head branches are pushed, since each holds
its base. On the fork, as row 809's pairs were run:

    run() { gh workflow run benchmark.yml -R MaxGekk/spark --ref "$1" -f pair=true -f base="$2" \
      -f class=VarkaDayGuardBenchmark -f rounds=5 -f expected-cpu="AMD EPYC 7763" \
      -f generate-tpcds=false -f create-commit=false; }
    for i in 1 2; do
      run scratch-874-guard 11c5ff1e9e8ed1d4f7950ae839ba041f555c8ff3
      run scratch-874-guard-128 2e9df5d260f9d503ee692d1419bbd1210c2dd533
    done
    run scratch-874-guard HEAD
    run scratch-874-guard-128 HEAD

On vecbricks/varka a head needs a pull request, a draft never to be merged: `-R vecbricks/varka
--ref master -f pr=<n>` in place of the repository and the `--ref` above.

- **Time**: about 70 minutes a job, estimated. Row 809's pairs took 81 minutes for three rounds: 11
  to compile each side and 9 for each later side, over 46 rows. This class has 10 and should take
  about 4. Five rounds stop after three if every row is within 3%.
- **The CPU is the slow part.** 3 of 26 draws in the last days of December 2026 were a 7763
  (`skills/benchmarking.md`). A wrong one fails in about five minutes and is rerun an hour later, at
  most six attempts, so a dispatch has about an even chance of never reaching one. A pair compares
  two sides of one machine, so without the pin it is as sound, for that CPU; only the row's text
  asks for the 7763.

### 6.1 Predictions, registered before the run

Head less base: the median over the JVMs of each one's best time, over 20 million rows. Row 812 read
`date_add(d, 3)` there at 1.3 ns a row on the EPYC 7763 with the check in
(`VarkaQueryCostBenchmark-jdk25-runner-epyc7763-results.txt`).
Times come from the column `Rate(M/s)`: the file prints milliseconds whole.

| shape | default width, at most | 128 bits, at most | why |
| :--- | :--- | :--- | :--- |
| `date_add(d, 3)`, `date_sub(d, 5)` | 1 ms of 26, a cycle a lane group | 2 ms | 2.3 |
| `year(date_add(d, i))` | 1 ms | 2 ms | the same min and max, beside a longer kernel |
| `date_add(d, i)` | 5 ms | 10 ms | three operations, a compare, and the validity as a mask: about 15 instructions a lane group |
| `dayofweek(d)`, and every row path | 0 | 0 | the same code on both sides |

The first two lines are at or under what a pair is likely to see: row 812's reading above has a best
of 26 ms, an average of 29 and a deviation of 4. So the pair can bound the cost of the min and max,
and is not likely to measure it. They are a cycle a lane group at the ratio of about 1.4 by which
row 379 missed for this same check (`dev/varka_calibration.py`), in whole milliseconds.

### 6.2 The rule that decides

The **band** of a row is the larger of 3% and what the A/A pair of its width moves it by median.

1. **The run counts** if the trees differ as in 3.2, `MaxVectorSize` is 32 or 16 as meant, and
   `dayofweek(d)` and each row path stay within their bands. A control past its band: one more run,
   and if it is past again, what it moved is the band of every row.
2. **A shape is within its prediction** if its difference is at most the table's or within its band.
   The job's own verdict, 10% by median and by best, is not the rule.
3. **The check is to blame** for a shape that is past both in both runs of a width. Then 6.3.
4. **Past them in one run of the two**: a third run of that width decides.
5. All four shapes within it at both widths: the row is done.

### 6.3 The fix, if the check is to blame

Row 689's guard without a mask (branch `varka-689m-maskless-guards`, dfadbbbc635) **does not serve
as it stands**. `Analysis.guardsBySign` takes a guard of a long in a kernel driven at the long lane,
and these kernels run at the int lane. What is left for each:

- **A literal shift**: the check has no mask to lose. Either one accumulator in place of two, since
  `date_add(d, 3)` can leave `INT` at the top alone; or the cache's own least and greatest date of a
  batch, which row 379 recorded and did not build (`m7/VARKA-379.md` 11.2, item 3b).
- **`year(date_add(d, i))`**: the cache's dates alone. It needs both ends, since the offset is a
  column: day -2147483648 moved by -2147483648 wraps to day 0, which the field's own guard passes.
- **`date_add(d, i)`**: the same idea at the int lane. The word `(d ^ r) & (i ^ r)` is negative
  where the sum overflows; it is ORed into an int vector and compared once after the loop. It needs
  `guardsBySign` for an int kernel, the spared null lanes (`word & -(validity & bit i)`), and
  `guard_sign.smt2` at 32 bits. It takes the compare and the mask out of each lane group and adds
  three operations for the nulls, so it is measured before it is built.

Each keeps every answer and raise of row 809.

## 7. Risks

1. The scratch branches may not compile. The run fails within minutes of its build then.
2. At 256 bits a kernel can read up to 1.7 times slower at some stack depths with the same code
   (`.agents/measurements.md`), and the two sides may sit at different ones. Rule 3 asks for two
   runs.

## 8. Sequencing

The two head branches pushed, the six jobs, then section 9 and the files under `results/`.

## 9. Outcome

*Open: one pair of each width counts, and each needs its second (9.1). At the default width
`date_sub(d, 5)` is past its prediction in the one that counts.*

### 9.1 The pairs read on 1 January 2027

All five on an EPYC 7763. The files are `results/VARKA-874-pair-<run>/`, and
`results/VARKA-874-score.txt` has every row. The branches were made again before the runs, so the
commits are not those of 3.1. The base of the default width is `346ca2accb7` and its head
`aa069d814f4`; at 128 bits they are `3721298bc72` and `5046a05fa42`. At each width the two sides
differ in `VarkaChronoCompiler.java` alone, and their trees as 3.2 asks.

| run | what | JVMs a side |
| :--- | :--- | ---: |
| 53115040919 | A/A, default width | 3 |
| 53115053291 | A/A, 128 bits | 3 |
| 53115015458 | the check against none, default width | 5 |
| 53132576770 | the same once more, by rule 1 | 5 |
| 53115002922 | the check against none, 128 bits | 5 |

**The band is 3% for every row at both widths.** No row of an A/A pair moved by more: 1.2% at most
at the default width and 1.8% at 128 bits.

**The first pair at the default width**, Varka's rows, milliseconds over 20 million rows:

| shape | without the check | with it | difference | the prediction, at most |
| :--- | ---: | ---: | ---: | ---: |
| `dayofweek(d)`, the control | 31.59 | 30.04 | -1.55, -4.9% | 0 |
| `date_add(d, 3)` | 26.39 | 26.79 | +0.40, +1.5% | 1 |
| `date_sub(d, 5)` | 26.46 | 26.54 | +0.07, +0.3% | 1 |
| `date_add(d, i)` | 34.30 | 35.99 | +1.69, +4.9% | 5 |
| `year(date_add(d, i))` | 53.97 | 53.39 | -0.58, -1.1% | 1 |

- **This run does not count, by rule 1 of 6.2.** The control, whose code is the same on both sides,
  moved by 4.9%, past its band. The rule asks for one more run, beside the two planned, and that
  run's control is within the band, so the band stays 3%. The row paths stayed within 0.5%.
- **What it shows, and no verdict:** each shape is within its prediction. `date_add(d, i)` is the
  one whose loss is past the band, and it is a third of what was allowed.

**The one more run at the default width**, 53132576770, the same columns:

| shape | without the check | with it | difference | the prediction, at most |
| :--- | ---: | ---: | ---: | ---: |
| `dayofweek(d)`, the control | 32.07 | 31.53 | -0.54, -1.7% | 0 |
| `date_add(d, 3)` | 27.96 | 28.67 | +0.71, +2.5% | 1 |
| `date_sub(d, 5)` | 27.20 | 28.54 | **+1.34, +4.9%** | 1 |
| `date_add(d, i)` | 34.53 | 37.49 | +2.96, +8.6% | 5 |
| `year(date_add(d, i))` | 54.56 | 54.90 | +0.34, +0.6% | 1 |

- **This run counts.** The two commits are those of the first pair, each of its ten JVMs ran on an
  EPYC 7763 at a `MaxVectorSize` of 32, and the control and every row path stayed within the band.
- **`date_sub(d, 5)` is past its prediction and past the band**, by 0.34 ms of 20 million rows, or
  0.02 ns a row. The five times of either side overlap: 25.8 to 28.2 ms without the check and 26.5
  to 29.0 with it. The other three shapes are within their predictions.
- **No verdict from one run.** If the second pair has `date_sub(d, 5)` past both again, rule 3 makes
  the check to blame, and 6.3 says which fix serves a literal shift. If it does not, rule 4 asks for
  a third run.

**The pair at 128 bits**, the same columns:

| shape | without the check | with it | difference | the prediction, at most |
| :--- | ---: | ---: | ---: | ---: |
| `dayofweek(d)`, the control | 35.10 | 35.88 | +0.78, +2.2% | 0 |
| `date_add(d, 3)` | 26.86 | 27.87 | +1.01, +3.7% | 2 |
| `date_sub(d, 5)` | 26.69 | 27.98 | +1.30, +4.9% | 2 |
| `date_add(d, i)` | 34.10 | 42.02 | +7.92, +23.2% | 10 |
| `year(date_add(d, i))` | 72.49 | 74.38 | +1.89, +2.6% | 2 |

- **This run counts, though its job is red.** It finished its five rounds on an EPYC 7763, and the
  job failed by its own verdict alone: `date_add(d, i)` is 18.8% slower by rate, and its limit is
  10%. 6.2 says that this verdict is not the rule. Dropping the run, or letting a rerun take its
  place, would keep only the runs that show no loss. By rule 1 it is sound: the trees differ as they
  should, and the control and every row path stayed within the band.
- **Every shape is within its prediction.** The check costs `date_add(d, i)` 0.4 ns a row, the one
  large loss. The literal shifts are past the band but within the 2 ms allowed.
- **No verdict at 128 bits before the second pair**, by rules 3 and 4.

**What is owed:**

- **At the default width:** the second pair that counts, 53132564953, sent in place of 53114990030.
- **At 128 bits:** the second pair, 53132588646, sent in place of 53115028806.

All four drew another CPU so far. The server reruns the two new ones. Of the two replaced, any
that still finishes on an EPYC 7763 is a run like the others and is read too.

### 9.2 Written before the runs

**Recommended: run it**, at low priority. It costs six jobs and no more work, and nothing waits for
it: the row does not hold the milestone's close. The likely result, by 2.3, is that the literal
shifts and `year` are within their predictions and the row closes with no change of code. The
checked sum of `date_add(d, i)` is the one shape whose cost the pair may see and a change could
lower.

**If it is not run**, the row can close only with a new "Done when", by the lead, and with these
left unread: what the check costs each kernel, `year(date_add(d, i))` above all; and why the first
sections and `shared subchain` got slower.
