# VARKA-848: One kernel per assumption, and the zone ladder by price

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, 4.2 to 4.7 of
`m9/VARKA-685.md` (the ladder), 4.7 and 4.8 of `m9/VARKA-686.md` (the table form), 3.1 and 3.2 of
`VARKA-841.md` (the kept results), 3.4 and 3.5 of `VARKA-843.md` (extraction) and the repository's
`AGENTS.md` files. Row V of `PLAN.md`; the design is that plan's 3.5. Code was read at
`f455fddc143`; rows 685, 686 and 827 to 847 are plans, so what they add is named as they name it.
Nothing was compiled or run.*

One part. A kernel may be right only for batches of which something was checked first. This row
gives that a name, an *assumption*, one place that chooses the kernel for a batch, and a cap on how
many there are. The zone ladder of milestone 9 is its first user: the graph holds the forms of a
zone lookup in one class, and the price picks one. At the widths measured so far it has nothing to
pick (2.2).

**No query gets faster by this row**, by its own prediction. It replaces a hand-set number and gives
rows 850 and 851 the set of kernels they need. **On a no** the row is withdrawn, and nothing in it
is worth building: milestone 9's ladder already does the work.

## 1. Where this came from

`PLAN.md` 3.5 ("unconditional or guarded"), 3.6 (`zoneForm`), goal G6; row 685, which chooses a form
by the number of changes of offset in a batch, and row 686, which adds a table.

## 2. The admission check, done

1. **What the ladder does today** (685, 686). Once a batch, `VarkaBatchRanges.measure` finds the
   least and greatest instant; `VarkaZoneData.changes` gives the changes of offset between them. The
   forms `ONE`, `STEPS_2` and `STEPS_8` cover 0, 2 and 8 changes. `TABLE` covers any number, if the
   range lies in the table's years (`VarkaZoneTable.covers`). The evaluator holds one kernel a form
   in `Kernel[]` and takes the cheapest that covers. "Cheapest" is a list order and one number,
   `tableFromChanges`, 9 by default, which row 691 sets by hand for each width.
2. **Where the forms compete.** With 0 or 1 or 2 changes the smaller step form does strictly less
   work than a larger one, so its choice is no question. Between `STEPS_8` and `TABLE` it is one:
   0.755 against 0.829 ns a row at four lanes, 0.289 against 0.621 at eight (`VARKA-686.md` 4.8,
   laptop). **So at both measured widths `STEPS_8` wins wherever
   both cover, and beyond 8 changes only the table is left: today no choice is the price's.** One
   appears only at a width or on a CPU where the table beats eight steps. The runner's prices (3.3)
   say whether the EPYC 7763 is one; row 691 measures the same crossing. Until then the ladder comes
   out of the graph as it went in.
3. **The check is paid for already.** The pass costs 0.35 ns a row at 256 bits and 0.70 at 128
   (`m9/VARKA-683.md` 11), and the lookup needs it for its arguments. This row adds comparisons a
   batch and no pass.
4. **Other facts of a batch that could be assumed**, and why none is:

   | assumption | what it would give | why not |
   | :--- | :--- | :--- |
   | timestamps between 1970 and 2038 | row 849's multiply for `hour(ts)` | see below |
   | ints whose sums cannot overflow | no overflow check | a pass a column costs more than a check |
   | dates in the calendar's range | no bound on the column | outside it there are no dates |
   | no nulls | no masks | exists: the dense body |

   *Timestamps*: the range is known where a zone lookup measured it, but the body is not where the
   time goes. `m9/VARKA-685.md` 7 P2 has 0.077 ns a row for the lookup beside a floor of about 2.5
   for the query. *Dates*: `VARKA-839.md` 7.1 keeps in `rewrite_exceptions.tsv` those kernels where
   the compiler puts a bound on a column after it chose a form. A kernel without the bound would be
   a second one for batches that no table of dates holds. They stay exceptions.
5. **Two zone lookups in one kernel** may need different numbers of steps. Today the larger need
   rules both. One assumption for each would multiply the kernels, for a query with two columns of
   different spread. Not done.
6. **What must stay when the graph gives nothing.** `keyOf` returns the kernel it got for a shape
   over the row limit, or on a failure. So the evaluator must hand in a kernel that is right and as
   good as today's: the smallest step form that covers, else the table.

## 3. The design

### 3.1 The assumption

```java
/** What the evaluator has checked of a batch before it runs a kernel made for it. */
record VarkaAssumption(int zoneChanges, boolean inTable) {
  static final int ANY = Integer.MAX_VALUE;
  static final VarkaAssumption NONE = new VarkaAssumption(ANY, false);
  boolean covers(VarkaEmitOptions.ZoneForm form);   // steps() >= zoneChanges; TABLE: inTable
}
```

In `varka`. `zoneChanges` is one of 0, 2, 8 and `ANY`: the need of the batch, rounded up. So a
batch with a zone lookup can have seven: three times two, and `(ANY, true)`. If no form covers its
need, `prepare` declines it with `STATUS_BATCH_ARGS`, as today, before any kernel is asked for.

**`NONE` says that nothing was checked, and it has a kernel.** It is the assumption of every batch
of a plan without a zone lookup, and of a forced `zoneForm`. `forBatch(NONE)` gives the plan's one
kernel, with the session's options as they are, so its key and bytes do not move. No zone rule fires
under it.

It becomes a component of `VarkaKnown` (`VARKA-847.md` 3.4), the argument of `keyOf` that is **part
of the key of the kept results**. The callers of that section's table pass `NONE`; `VarkaKernelSet`
and the fuzzers' zoned draws pass a real one. An equality that holds only under an assumption is in
one graph alone, that of its run. So a fact never leaks into another kernel.

### 3.2 A zone form is payload

A zone row (`VarkaBatchArgs`' zoned kinds: `TO_LOCAL`, and row 690's `TO_INSTANT` and
`TO_INSTANT_KEPT` if they are in the tree) has a free payload word, `w1`. It becomes the form: 0
means "as the options say", else `ZoneForm.ordinal() + 1`.

- `VarkaZoneLowering.formOf(rows, row, options)` answers the form, and is the only reader of
  `VarkaZoneLadder.emitted(options)` after this row. The lowering, `laneCalls`, `weightOf`,
  `VarkaBatchArgs.layout` and the index pass of the table ask it.
- `VarkaKernelPlan` refuses rows with two different forms in one kernel. One form a kernel is what
  the index pass and the metric stand on, and one price a form makes it come out so.
- The compilers write 0. So no shape's text, hash or bytes move; the text shows a form only if it is
  not 0. The test records `ToLocal` and its like get the component `form`, and a constructor without
  it, so that no construction in the tests changes. `VarkaReference` ignores it: every form that
  covers gives the same value.

### 3.3 The rules

One a zoned kind and form, made in a loop in `VarkaRules`, named `zone-one`, `zone-steps2`,
`zone-steps8`, `zone-table`, with the kind's name behind for the others:

    TO_LOCAL[zone, 0](x)  =  TO_LOCAL[zone, k](x)     if context.assumption().covers(form k)

`VarkaRuleContext` gets `assumption()`. For the table two more conditions: the host has a gather, as
686's ladder asks, and no lookup reads a local time (686, 4.9). Both are asked of the evaluator when
it makes the assumption: `inTable` is false then, so the rule needs to know neither.

*Proof*: `Proof.None("the forms of a zone lookup agree where they cover; held by the sweeps of rows
685 and 686 over every zone")`. `VarkaRulesSuite` still runs the rule against the reference, with
batches that keep the assumption.

**Prices.** Row 842's table has one feature a kind. A zone row's becomes `to_local/ONE` and so on,
by `formOf`. `VarkaNodeTimesProbes.expectedFeatures()` names them, and the benchmark times them on a
batch with 0, 2, 8 and 40 changes in the table's years. The filling of the arguments is inside the
timed run, since every batch pays for it.

### 3.4 The kernels of an evaluator

`VarkaKernelSet` (new, `sql/core`, beside `VarkaBatchRanges`) takes the place of `Kernel[] kernels`
and the index `rung` of row 685:

```java
/** The kernels of one projection: at most CAP, made when a batch first needs one. */
final class VarkaKernelSet {
  static final int CAP = 4;
  Kernel forBatch(VarkaAssumption need);             // NONE: the plan's one kernel
  @Nullable Kernel wider(VarkaAssumption need);      // built, warm, right for it: warm-up
}
```

- **Which kernel**: a map from the assumption to a kernel; for `NONE` one entry. On a miss with a
  zone need the evaluator makes the key as 2.6 says (`options.withZoneForm(least step form that
  covers, else TABLE)`, then `keyOf`). **Two assumptions with equal keys share one kernel.** So 0,
  2, 8 and any changes give at most four.
- **How many**: four a projection and task. **The last place is kept for the kernel with the weakest
  assumption** that this plan can have, the one that serves most batches: `TABLE`, or `STEPS_8`
  where the table is out, or `STEPS_2` on two masked lanes, where 685 stops the ladder. A batch
  whose kernel finds no place gets that one if it covers, else it is declined. With zones alone
  nothing is ever turned away. It matters once row 850 adds kernels for forms of a column.
- **Checked, and when**: `prepare(input)` of row 685 makes the assumption from `measure`'s result
  and `covers`, before a kernel is chosen, once a batch.
- **When it fails**: there is no failure in the middle of a batch. An assumption is a statement
  about the batch at hand, so another batch has another one. The filler of the arguments still
  throws if the changes exceed the kernel's steps.
- **The warm-up** of 685 4.5 keeps its rule: a cold kernel is warmed on a copy, and the batch takes
  `wider`, or a decline.

`VarkaZoneLadder.rung`, `RUNGS`' order and `VarkaZoneTable.tableFromChanges` go; `widest` and
`ADMISSION` stay. The metrics `numZoneFormBatches[<form>]` stay, counted by the form of the kernel
that ran. A forced `zoneForm=<x>` of a test still gives that one kernel: `keyOf` is then called with
`NONE`, which covers nothing, so no rule fires.

### 3.5 What is deliberately unchanged

The forms' lowerings, the pass, the arguments, the declines, and a kernel with no zone lookup.

### 3.6 Registered op counts

None: each form's code is that of rows 685 and 686.

## 4. Files

| file | what |
|---|---|
| `VarkaAssumption.java` (new), `VarkaRuleContext.java` | 3.1 |
| `VarkaRules.java`, `VarkaGraphKernels.java` | 3.1, 3.3 |
| `VarkaNodeBuilder.java`, `VarkaNodes.java`, `VarkaRowText.java`, `VarkaKernelPlan.java` | 3.2 |
| `VarkaZoneLowering.java`, `VarkaBatchArgs.java`, `VarkaNodeFacts.java` | 3.2 |
| `VarkaZoneLadder.java`, `VarkaZoneTable.java` | 3.4 |
| `VarkaKernelSet.java` (new), `VarkaEvaluatorBase.java` (`sql/core`) | 3.4 |
| `node_times.tsv`, `VarkaNodeTimes.java`, `VarkaNodeTimesProbes.java` (test) | 3.3 |
| `VarkaZoneNodes.java`, `VarkaRecordRows.java` (tests), `VarkaKernelSetSuite.java` (test, new) | |

Hand-kept lists: the option's text in `docs/sql-varka.md` ("zoneForm"), which names the threshold;
`ADDING_AN_OPTION.md` has nothing for it, since no option is added. No node kind, no proof file.
`node_times.tsv` is made by `dev/varka_node_times.py`; the other generated files must not move.

## 5. Tests, and what each is for

- **"the ladder comes out of the graph"** (`VarkaKernelSetSuite`, on the JVM's width and on
  `lanesOverride=2`): for each assumption the kernel's form is the one that 685's `rung` gives; for
  `(8, true)` it is `TABLE` if a kernel with it is cheaper by the 2% that extraction asks, else
  `STEPS_8`. The old rule is written out in
  the test. Without the rules it fails at `(8, true)` as soon as the prices are turned round, which
  the test does with a planted `Prices`.
- **"no graph, same kernels"**: with `egraph=false`, and with a planted rule list that fails, the
  forms are those of 2.6. The test asserts that the outcome was `FAILED`, or it says nothing.
- **"an assumption is in the key"**: one shape under two assumptions: two results, and never a form
  that does not cover. Planted: the assumption left out of the key must fail it.
- **"four, and the last place is the widest"**: a set with four planted assumptions of
  different keys, then a fifth: it gets the widest, and is declined if that does not cover.
- **"a plan without zones is served"**: `year(d) + 1` over three batches: one kernel, under `NONE`,
  whose key is the one from before this row; kernel batches 3, declined 0.
- **"batches of every spread"** (extends row 685's `VarkaTimestampZoneQuerySuite`): one query over
  batches with 0, 2, 5 and 40 changes, before 1900 and across 2100, in a zone with summer time and
  one without: Spark's answers, and `numZoneFormBatches` over 0 for each form that the host has.
- `VarkaRulesSuite` covers the rules and prints how many batches it ran for each; over 0.
- `VarkaIrFuzzSuite`: the variant `GRAPH` draws an assumption with each zoned kernel and a batch
  that keeps it. It counts the kernels whose form changed; with 10,000 iterations, 0 fails.
- **"no byte moves"**: `emitted_bytes.json`, `coverage.json`, `width_audit.json` as they were.

## 6. The measurement

Row 685's own benchmark, before and after, at three widths, twice each:

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=VarkaZoneLadderBenchmark \
      -f pair=true -f base=<the commit before this row> -f rounds=5

A pair run takes no `extra-java-options`, so 128 bits are one plain dispatch of each commit with
`-f extra-java-options=-XX:MaxVectorSize=16`. **512 bits**, which G6 names too: the pair
once more with `-f expected-cpu="AMD EPYC 9V45"`, twice. And one dispatch of
`VarkaNodeTimesBenchmark` a width for the prices, 512 on the 9V45, before the pull request is
opened.

**"No slower"** means: no section under `zoneForm=LADDER` is slower by more than the width's `t` of
`PLAN.md` 4 in both runs of a width. If one is, the price has picked the wrong form. Then row 691's
`tableFromChanges` is put back as a condition of `zone-table`, and section 9 says that the price
does not order the two.

### 6.1 Predictions, registered before the run

1. Every section within 2%. Where row 691 set 9, `STEPS_8` is chosen for 3 to 8 changes at 256 bits,
   by the price too.
2. No batch in the tests of rows 685 and 686 is served by another form than before.
3. The first batch of a new assumption takes under 1 ms longer than in 685, for the run of the
   graph.

## 7. Risks

1. **An assumption that is not true** gives wrong answers and no error. The one place that makes one
   is `prepare`; the filler's own check of the steps stays, and the table's `covers` is asked there
   too.
2. **More runs of the graph**: one an assumption and shape, at most seven, for each JVM.
3. **Row 691 may have found that the host has no use for the table.** Then only step forms are left,
   the price has nothing to choose, and the row is the cap and the set. It is built all the same if
   row 850 is.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 848 | assumptions, the set of kernels, zone forms by price | about 830 | 847b, 686 | 849 |

**Question 10 of `PLAN.md`** was this row's: that plan said three kernels a shape, and with row 686
the ladder alone has four forms. The owner chose four on 1 January 2027, and `CAP` is 4.

### 8.1 The build sheet

- **Title:** `[VARKA-848] Choose a batch's kernel by what was checked of it`
- **Branch:** `varka-848-assumptions`, from master after 847b merged. **Builder:** Opus-class.
- **Size:** assumption and rules 100, payload and its readers 160, set and evaluator 230, prices 40,
  suites 260, plan and row 40.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'tableFromChanges\|ZoneForm.TABLE' -- sql/catalyst/src/main sql/core/src/main` shows
   row 686's ladder. If the table is not on it, leave `TABLE` and `inTable` out and go on.
2. `git grep -n 'zoneForm()\|VarkaZoneLadder.emitted' -- sql/catalyst/src/main sql/core/src/main`
   lists the readers that move to `formOf`.
3. `git grep -n 'case TO_' -- '*VarkaBatchArgs.java'` lists the zoned kinds. Each gets the rules.
4. `git grep -n 'kernels\[' -- sql/core/src/main` lists what the set takes over.

Steps: the payload, no byte moved; the assumption through `keyOf`, the planted test first; the set,
with the old order; prices by dispatch; the rules; the old order out; the query suite; the matrix
arms `zoneForm=*`; the measurement; section 9.

## 9. Outcome

Not started.
