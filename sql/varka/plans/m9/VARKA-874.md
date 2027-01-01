# VARKA-874: What the check of an overflowing day costs date_add

## 1. Where this came from

Row 809 made `date_add` and `date_sub` decline a batch where the day leaves `INT`. Its last pairs,
on an EPYC 7763, read `date_add(d, 3)` 9.6% slower at the default width and 8.1% at 128 bits, and
`year(date_add(d, i))` 9.3% and 4.6% (`VARKA-809.md` 6.2). Those pairs hold everything merged
between their commits. Row 874 asks for a pair of the check alone, over a larger table.

The pair is built and has not run. Section 2 finds that the stored runs answer most of the question,
so section 9 proposes to close the row without it. That is the lead's decision.

## 2. The admission check, done

Read on 1 January 2027 at 7ce4e0dafcf (batch 6). No Java ran.

### 2.1 What "the guard of the day" is

Three things, all chosen in `VarkaChronoCompiler.shiftedDay`:

| shape | the check | a mask in the loop |
| :--- | :--- | :--- |
| `date_add(d, 3)`, `date_sub(d, 5)` | the date column's bound, years 1 to 9999: a min and a max into two accumulators, compared once after the loop (`Analysis.accumulatesRange`) | **none**, and no validity is read |
| `date_add(d, i)` | `IntArith` in `FAIL` mode: the sign test of the sum | yes: a compare, and the validity as a mask |
| `year(date_add(d, i))` | the date column's bound, as in the first line. The guard of the moved day is older than row 809 | none that row 809 added |

### 2.2 The kernel of the literal shift did not get slower

Read from `results/VARKA-809-pair-51872559270/` and `results/VARKA-809-pair-51872562557/`, whose
base has no check and whose head has it. The section `chain depth 1` of `VarkaThroughputBenchmark`
is `date_add(d, 1)` over the same table: the same tree as the section `date_add`, so the same
kernel. Best time of each of three JVMs, ns a row over 2 million rows:

| section, width | base | head | best, base and head |
| :--- | :--- | :--- | :--- |
| `date_add`, default | 13.0, 12.1, 11.5 | 13.4, 14.3, 13.1 | 11.5, 13.1 |
| `chain depth 1`, default | 4.8, 4.1, 4.0 | 5.4, 4.1, 5.2 | 4.0, 4.1 |
| `date_sub`, default | 10.1, 10.1, 9.0 | 9.8, 10.8, 10.1 | 9.0, 9.8 |
| `date_add`, 128 bits | 12.3, 11.7, 12.2 | 13.4, 12.5, 13.3 | 11.7, 12.5 |
| `chain depth 1`, 128 bits | 4.8, 4.4, 4.6 | 4.9, 5.8, 4.4 | 4.4, 4.4 |
| `date_sub`, 128 bits | 10.2, 9.9, 10.0 | 9.8, 10.3, 9.7 | 9.9, 9.7 |

- **`date_add` is the class's first section**, and about two thirds of its time is not there when
  the same kernel runs later in the same JVM. The likely reason is code not compiled yet; no run
  shows it. What got slower by 1.3 ns a row at the default width is in that part, or may be.
- **With the check and without it the same kernel reads alike by best**, 4.0 and 4.1, 4.4 and 4.4.
  Its medians do not settle it: 4.1 and 5.2, 4.6 and 4.9, over JVMs that read either 8 or 10 ms.
- `date_sub(d, 5)` has the same check, and is not slower by median at either width.

### 2.3 How much the check can cost

Row 379 timed this min and max alone, on the laptop at 256 bits: `datediff + 1` over a batch of
4,096 rows takes 91 ns without it and 219 with it where there are nulls, 113 and 227 where there are
none (`m7/VARKA-379.md` 11.6). That is about 0.03 ns a row. By cycles: C2 does not split an
accumulator over its unrolled copies, so the two cost at most a cycle a lane group, 8 rows at 256
bits and 4 at
128. The loss that row 809 read is thirty times that or more.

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
| default | `scratch-874-no-guard`, dfca4f580619d7033e39dfa6b1187a922921619e | `scratch-874-guard`, 4e05689bbaa |
| 128 bits | `scratch-874-no-guard-128`, d111f1d7257782dff7e562682902a1dd1fc91ea4 | `scratch-874-guard-128`, ea1aacb8fc6 |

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

After the four branches are pushed to the fork (the base must be in the same repository), from any
directory:

    run() { gh workflow run benchmark.yml -R MaxGekk/spark --ref "$1" -f pair=true -f base="$2" \
      -f class=VarkaDayGuardBenchmark -f rounds=5 -f expected-cpu="AMD EPYC 7763" \
      -f generate-tpcds=false -f create-commit=false; }
    run scratch-874-guard dfca4f580619d7033e39dfa6b1187a922921619e
    run scratch-874-guard-128 d111f1d7257782dff7e562682902a1dd1fc91ea4

- **Twice each**, as the row asks: four jobs, which can run side by side. Two more with `-f
  base=HEAD` read the class's own spread, and are needed only if a shape passes its bound.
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

| shape | default width, at most | 128 bits, at most | why |
| :--- | :--- | :--- | :--- |
| `date_add(d, 3)`, `date_sub(d, 5)` | 1 ms of 26, a cycle a lane group | 2 ms | 2.3 |
| `year(date_add(d, i))` | 1 ms | 2 ms | the same min and max, beside a longer kernel |
| `date_add(d, i)` | 5 ms | 10 ms | three operations, a compare, and the validity as a mask: about 15 instructions a lane group |
| `dayofweek(d)`, and every row path | 0 | 0 | the same code on both sides |

The first two lines are at or under what a pair can see, since a change within 3% is a pair's noise.
So the pair can bound the cost of the min and max. It cannot measure it.

### 6.2 The rule that decides

1. **The run counts** if the trees differ as in 3.2, `MaxVectorSize` is 32 or 16 as meant, and
   `dayofweek(d)` and each row path move by under 3% by median. Otherwise it is run again.
2. **A shape is within its prediction** if its difference is at most the table's, or within 3%. The
   job's own verdict, 10% by median and by best, is not the rule.
3. **The check is to blame** for a shape if it is past its prediction in both runs of a width and
   every JVM of the head is slower than every JVM of the base. Then section 6.3.
4. **Past it in one run only**: an A/A pair of the class, and the larger of its spread and the
   prediction is the bound.
5. All four shapes within it at both widths: the row is done.

### 6.3 The fix, if the check is to blame

Row 689's guard without a mask (branch `varka-689m-maskless-guards`, dfadbbbc635) **does not serve
as it stands**. `Analysis.guardsBySign` takes a guard of a long in a kernel driven at the long lane,
and these kernels run at the int lane. What is left for each:

- **A literal shift, and `year`**: the check has no mask to lose. Either one accumulator in place of
  two, since `date_add(d, 3)` can leave `INT` at the top alone; or the cache's own least and
  greatest date of a batch, which row 379 recorded and did not build (`m7/VARKA-379.md` 11.2, item
  3b).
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

The lead's decision of section 9, then either the runs and this file's outcome, or the row closed.

## 9. Outcome

**Proposed: close the row with the reason, and do not run the pair.** `date_add(d, 1)` is the pair's
first question and reads alike by best with the check and without it, at both widths. The check has
no mask, its cost is under what a pair can see, and the loss is in the class's early sections. The
fix that the row expects has nothing to take away.

What closing leaves unread: why the early sections got slower, which is the start of the JVM and not
this check; and the cost of the checked sum in `date_add(d, i)`, which stayed within row 809's own
prediction.

It changes the row's "Done when", which asks for the pair. If that stays, the commands of section 6
are ready, and nothing waits for their answer.
