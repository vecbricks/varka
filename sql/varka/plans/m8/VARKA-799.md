# VARKA-799: the demo's 4.3.0 leftovers

## 1. Where this came from

Row 552 moved the two demo workflows (`varka-demo.yml`, `varka-silent-giveups.yml`) and
`compiles/run.sh` to stock Spark 4.3.0 and named their outputs by release
(`<name>-spark-4.3.0-jdk<n>-output.txt`). The owner filed this row on 19 December 2026 from its
part 552b, for what that left red or unwritten:

- `varka-demo.yml` run 49878629914 (vecbricks/varka, master `725608719af`): the three
  `method_size_cliff` jobs fail on `require`. The runs print "7135 bytes at 48 entries and 7799 at
  52" on all three JDKs, so 4.3.0's crossing of 8000 bytes is not between 48 and 52 entries.
- No `*-spark-4.3.0-*` output is committed: neither `method_size_cliff`'s, nor `compiles-times`
  (its job passed in the same run), nor the eight silent-giveups scripts'.
- `examples.scala:44`'s heading ("transform has none in 4.2 either") and the aggregate plans
  SPARK-58210 may move still describe 4.2.0 (`VARKA-552.md` 0.1 and 10).

`POST_SPARK.md` tells readers to fetch master's `method_size_cliff.scala` and run it on stock
4.2.0, so the script must keep passing there.

## 2. The admission check, done

Read from the artifacts of the two runs, not from memory:

1. **The crossing on 4.3.0.** Run 49878629914's `run.log` of each JDK prints 7135 bytes at 48
   entries and 7799 at 52, the same on 17, 21 and 25. That is 166 bytes an entry, against 4.2.0's
   7945 to 8677 (183 an entry); the ratio of the two releases is 0.898 at 48 and 0.899 at 52. At
   56 entries 4.3.0 is therefore near 8460 to 8550 bytes. Part 799 reads 52 as the last rung below
   8000 (measured) and 56 as the first above it (predicted, 460 bytes of margin). A dispatch
   settles it, and if 56 prints 8000 or less the script's `require` refuses, as it should.
2. **The silent-giveups outputs.** Run 50488123278 (vecbricks/varka, master `1af8b25f90b`, 19
   December), three JDKs, eight scripts each. Against the committed 4.2.0 JDK 25 outputs, the
   lines starting `###`, apart from the `### Spark` line and the timing figures, are the same in
   seven scripts, and differ in one heading's truth: `examples.scala`'s `transform`, whose
   projection is now `*(1) Project`, inside a stage. SPARK-37019 has landed, as the heading said
   it would.
3. **Plans that moved, headings that still hold.** With one input partition 4.3.0 plans one
   `HashAggregate`, not a partial and a final: the partial `ObjectHashAggregate` under
   `percentile_approx` (`examples`) and under `collect_list` (`silent`), the partial
   `SortAggregate` under `max` of a string (`examples`), and the partial `HashAggregate` under
   `sum` (`rewrite`) are gone. Each heading still holds on the new plan ("never in a stage",
   "outside any stage", "leaves its stage", "stays in"), so none is rewritten. `hidden_log`'s
   56-entry method is 8689 bytes (9635 on 4.2.0), still past 8000, and its struct-key line is
   printed once, not twice; `fallback`'s generated line numbers moved. Both are body text, not
   headings.

What the check would have rejected: a heading that the 4.3.0 plan contradicts. One was found
(`transform`), seven were not.

## 3. The design

### 3.1 The mechanism

- `method_size_cliff.scala` keeps a map from the release line of `spark.version` (`4.2`, `4.3`; a patch release shares its
  line's code generator) to its four rungs: 4.2 as now (44, 48, 52, 56), 4.3 (48, 52, 56, 60). The second rung must be at most 8000 bytes and the
  third above it, the `require`'s condition, unchanged in strength; its message names the release
  and the rungs. A release not in the map stops with an error naming the map, so a new release is
  added after its crossing is read.
- `examples.scala:44`'s heading is chosen by release: on 4.2 the old text, on later releases "transform has generated
  code in 4.3.0 (SPARK-37019): its projection stays in the stage", so the script is true on both.
- The 4.3.0 outputs are committed beside the 4.2.0 ones, which keep their names as the posts'
  evidence.

### 3.2 What is deliberately unchanged

The 4.2.0 outputs (`method_size_cliff-jdk*-output.txt`, `silent-giveups/*-jdk*-output.txt`) and
the figures that read them (`plans/figures/fig12.py`, `fig16.py`, `fig17.py`); both workflows and
`compiles/run.sh` (row 552 did them); the published posts. The other five silent-giveups
scripts' headings, per section 2.

### 3.3 Registered op counts

None: no IR node, no emitter change.

## 4. Files

| file | what |
|---|---|
| `sql/varka/demo/method_size_cliff.scala` | rungs by release |
| `sql/varka/demo/silent-giveups/examples.scala` | the `transform` heading |
| `sql/varka/demo/compiles/times-spark-4.3.0-jdk25-output.txt` | from run 49878629914 |
| `sql/varka/demo/silent-giveups/<script>-spark-4.3.0-jdk<n>-output.txt` | 21 files, seven scripts from run 50488123278 |
| `sql/varka/demo/method_size_cliff-spark-4.3.0-jdk<n>-output.txt`, `silent-giveups/examples-spark-4.3.0-jdk<n>-output.txt` | six files, from the runs below (not yet committed) |
| `sql/varka/plans/m8/PLAN.md`, this file | the row and sections 8 and 9 |

Counted lines: the two scripts about 25; the plan about 130; the outputs are results files.

## 5. Tests, and what each is for

No test suite: a demo script is checked by running it. `varka-demo.yml` is the test of
`method_size_cliff.scala` (its three jobs must go green on 4.3.0, and `grep -q '^\* past'` fails a
run with no table); a dispatch of it on 4.2.0 is the check that the script still passes there, and
no workflow does that (below). Planted check, by reading: the 4.3.0 rungs (48, 52, 56, 60) on 4.2.0 make 52 entries the
second rung, and 4.2.0 prints 8677 bytes there, so the `require` refuses the wrong pair; and
4.2.0's own rungs on 4.3.0 would be refused as the run of 49878629914 shows.

## 6. The measurement

None. The table `method_size_cliff` prints is a demo's, not a benchmark's.

### 6.1 Predictions, registered before the run

1. 4.3.0 at 56 entries prints more than 8000 bytes, so the three `method_size_cliff` jobs go
   green and the first crossing is 56 entries.
2. The six outputs the dispatch writes show a step of the same kind as 4.2.0's: defaults several
   times slower than `hugeMethodLimit=8000` past the crossing.
3. The new `examples` outputs differ from run 50488123278's only in the `transform` heading.

## 7. Risks

1. 56 entries is 8000 bytes or less on 4.3.0: the `require` refuses, the jobs stay red, and the
   rungs become (52, 56, 60, 64) with 60 as the first above. Shown by the dispatch of section 8.
2. The script on 4.2.0 broke: shown by the pinned-4.2.0 run of section 8, step 2.
3. `silent-giveups` runs from a push that changes `examples.scala`, which writes outputs of the
   whole workflow; the seven unchanged scripts' committed outputs are from run 50488123278, the
   `examples` ones from the new run. The two runs' commits differ in the header.

## 8. Sequencing

Part 799 is one part, `799`, built on `varka-799`, with four commits: this sheet; the two
script edits; the 4.3.0 outputs that exist (`compiles-times` and the seven silent-giveups
scripts); the row's cell.

### 8.1 What the lead dispatches, to finish the row

Builders may not dispatch. After the push, in this order:

1. Pushing the branch starts `varka-demo.yml` (the script changed, `push.paths` has
   `sql/varka/demo/**`) and `varka-silent-giveups.yml` (`examples.scala` changed). Their
   artifacts `varka-demo-jdk{17,21,25}` and `varka-silent-giveups-jdk{17,21,25}` hold the six
   outputs still owed: `method_size_cliff-spark-4.3.0-jdk<n>-output.txt` and
   `examples-spark-4.3.0-jdk<n>-output.txt`. Download them
   (`gh run download <run> -R vecbricks/varka -n <artifact> -D <scratch dir>`) and commit the
   `*-output.txt` files only. Committing under `sql/varka/demo/` starts `varka-demo.yml` once more
   through its paths filter, which is harmless.
2. If that push does not run (the fork's Actions), dispatch from the branch:
   `gh workflow run varka-demo.yml -R vecbricks/varka --ref varka-799 -f demo=method_size_cliff`
   and `gh workflow run varka-silent-giveups.yml -R vecbricks/varka --ref varka-799`.
3. 4.2.0 check, by hand, once: on a machine with stock 4.2.0,
   `bin/spark-shell --master local[1] -i sql/varka/demo/method_size_cliff.scala` prints the
   table with 52 entries first past 8000 and exits. No workflow runs it, and the row's "passes on
   4.2.0 too" is settled only by this. If the lead has no 4.2.0 distribution, the committed 4.2.0
   outputs (7945 and 8677 bytes at 48 and 52) are the evidence that the unchanged rungs hold there.
4. Read the six outputs: step 1's prediction 1 is scored from them.

## 9. Outcome

The claim of section 2 that the `examples` headings besides `transform`, and the aggregate headings of `silent` and
`rewrite` still hold rests on run 50488123278's artifacts; the `examples` outputs that would put it
in the repository are among the six owed.

799 built on `varka-799`. Not yet measured: the six outputs of 8.1 are owed, and this section is
completed when they land, with the committed files each number traces to.
