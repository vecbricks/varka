# VARKA-835: Local time, the ISO Thursday and the wide products

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3 of
`VARKA-827.md` (the table), section 3.1 of `VARKA-834.md` (rows without facts) and the repository's
`AGENTS.md` files. Row I of `PLAN.md`; the design is that plan's 3.2. The code was read at
`3e7f493d8c8`; nothing was compiled or run. Rows 827 to 834 rewrite it before this one starts, and
milestone 9 adds the users of the zone nodes: B0 checks both.*

Two parts. **835a** gives a wide product, a product of two pairs and a decimal quotient each a row
that its words read, as row 834 did for the split of a date, and shows by tests that a local time
and the Thursday of an ISO week are shared rows already. **835b** removes the class digests, which
have then done their work. No emitted byte changes.

## 1. Where this came from

Goal G2: a step that several nodes share is a node, and the emitter has no key of its own to find
it. Item 174 of `m10/SCOPE.md` names three more such steps beside the calendar's.

## 2. The admission check, done

Read from the tree. `X:n` is line `n` of `X.java` in the package `varka`, `C/` the package above.

1. **The Thursday is a node.** `ThursdayOf(d)` has one result, a day. `weekofyear` is `WeekOfYear`
   over it and `extract(YEAROFWEEK)` is `Year` over it (`C/VarkaChronoCompiler.java:272`). In the
   table both read one `THURSDAY_OF` row, and after row 834 one `CIVIL` over it. Nothing is left to
   split.
2. **So is the local time.** `ToLocal(instant, zone)` (`VarkaZoneNodes.java:43`) has one result, the
   local microseconds. No compiler builds it yet; by `m9/VARKA-657.md` ("Inside a method")
   `hour(ts)`, `minute(ts)` and the date will read one. Its two maps in the emitter, a scratch local
   (`Slots.zoneTmp`) and its batch arguments, are by node and not keys of a shared step.
3. **A wide product is not.** `WideMul(left, right, word, rightOneLimb)` is one 64-bit word of a
   128-bit product; low and high are two nodes that share all but the word. `PairMul` (two or four
   words of a product of two pairs) and `ScaleDown` (the words of a quotient by a power of ten) are
   the same. `PLAN.md` names only `WideMul`.
4. **Who finds the sharing**: `VarkaDecimalLowering.collectWords` (`:250`) groups the words by a
   list of every field but the word. `sharedWords` (`:213`) then marks the lane operations that two
   words of one group reach, and `Slots` gives those a slot when `cse` is off. That list is the
   emitter's own key.
5. **They are gone before the analysis.** `VarkaDecimalLowering.lower` replaces all three, and
   `Analysis` and `Slots` throw if they meet one (`Analysis.java:2085`, `Slots.java:1944`). So the
   change touches the lowering, the text, the ranges, the weights the budget reads before lowering,
   and nothing behind.
6. **Weights** are the lane operations of one word, `laneCalls` (`:711`, `:727`, `:761`), which row
   832 made a function of the fields. **No price** has the name of one of the three: the prices are
   of the lowered nodes.

## 3. The design

### 3.1 835a: a composite and its words

Three new kinds without facts of their own, in the sense of `VARKA-834.md` 3.1:

| kind | children | payload | read by, one per word |
| :--- | :--- | :--- | :--- |
| `WIDE_PRODUCT` | left, right | `rightOneLimb` | `WIDE_MUL`, payload: the word |
| `PAIR_PRODUCT` | xLo, xHi, yLo, yHi | words, `rightLong`, sign | `PAIR_MUL`, payload: the word |
| `QUOTIENT` | 2 or 4 magnitude words | round; side: `k`, bound | `SCALE_DOWN`, payload: the word |

- The three reader kinds keep their numbers. Each has now one child, and the builder admits it under
  that reader only, and nothing else under the reader.
- `VarkaNodeBuilder.wideMul(left, right, word, oneLimb)` and its two like keep their parameters,
  make both rows and make all checks of the record, the range of the word against the number of
  words included. So the compilers do not change. `VarkaRecordRows.record` gives the one record from
  the two rows.
- `operands` (row 834) sees through the new row, so text, hash, ranges and depth stay. The head of
  the text, `wmul:hi:1`, takes its parts from both rows.
- `VarkaNodeFacts.props` of a reader calls `laneCalls` with the word of the reader and the fields of
  its child. The composite weighs 0.
- **`collectWords` groups by the child row**: `Map<Integer, List<Integer>>`, from a composite to its
  readers. The lists of fields go. `sharedWords` stays as it is otherwise: which *lowered*
  operations two words share is a fact of the lowering, not a key.
- `lower(reader)` reads its operands and fields from the child. Each word is still lowered by
  itself, in today's order.

### 3.2 835a: the two that are shared already

No code, two tests (section 5). `PLAN.md` 3.2 asks for "the same" for `ToLocal` and the Thursday;
what G2 wants of them, one row for all readers, is there.

### 3.3 835b: the class digests go

`VARKA-827.md` 3.3 made `class_digests.tsv` for the move, and at first gave its removal to row 833's
last part. Rows 834 and 835a need it too, so `VARKA-827.md` now names this part. After them any
change of the emitter would only have to regenerate it, and `emitted_bytes.json` watches what
matters. The removal is a pull request of its own, so that 835a is still proved by it.

### 3.4 What is deliberately unchanged

The records, texts, hashes and weights; the option `decimalWideMulLow`; the lowered sequences.

### 3.5 Registered op counts

None: no emitted code moves.

## 4. Files

| file | part | what |
|---|---|---|
| `varka/VarkaNodeKind.java`, `VarkaNodeBuilder.java` | a | three kinds, their parents |
| `varka/VarkaNodes.java`, `VarkaNodeFacts.java` | a | readers of fields, `props` |
| `varka/VarkaRowText.java` | a | the three heads |
| `varka/VarkaDecimalLowering.java` | a | 3.1 |
| `varka/Analysis.java`, `Slots.java` | a | switches |
| `varka/VarkaRangeAnalysis.java`, `VarkaKernelPlan.java` | a | switches |
| `VarkaRecordRows.java`, `VarkaNodeKindSuite` (test) | a | two rows a record |
| `sql/varka/egraph/class_digests.tsv`, `VarkaClassDigestSuite` | b | deleted |

Hand-kept lists: `VarkaNodeKindSuite`'s list of kinds without a record (a). For the digests (b),
what 827e and 831a added: the line in `sql/varka/.gitattributes`, `TSV_KEYS` and `FEEDERS` in
`dev/varka_generated_merge.py`, the step in `dev/varka_regen_generated.sh`.

## 5. Tests, and what each is for

**What stays byte for byte** in 835a: `emitted_bytes.json`, `coverage.json`, `width_audit.json`,
`operator_census.json`, `emit_cost_audit.json` (all in `sql/varka/`), the shape hashes, the
reproduction texts and `class_digests.tsv` with its arms. Numbers that suites took from the old code
stay, as in `VARKA-834.md` 5.

| mistake | caught by |
| :--- | :--- |
| words of two products put in one group, or one product's in two | test 2; the digests' `cse` arm |
| a field read from the wrong row: limb, sign, round, bound | the three suites below; the text |
| a composite weighed, or a word weighed twice | row 832's weights committed from the old code |
| the order of the lowering changed | `emitted_bytes.json`; the digests |

The three suites are `VarkaWideMulSuite`, `VarkaPairMulSuite` and `VarkaScaleDownSuite`.

New, all in 835a:

1. **"the words of one product read one row"**, `VarkaNodeRowsSuite`: for each of the three kinds,
   all words over one set of operands load to one composite; and for each field but the word, a
   change of that field alone gives a second one. It fails if a field is left out of the payload.
2. **"words are grouped by their product"**, `VarkaDecimalLoweringSuite` or where 832a put the
   lowering's tests: over the corpora K1 and K3, `sharedWords` has the size, output by output, that
   the old code had. The numbers are committed in step 1, before the change. With `cse` on the set
   is empty, so the test runs with it off, or it would hold for any code.
3. **"a week and its year read one Thursday"**, `VarkaNodeRowsSuite`: `weekofyear(d)` and
   `extract(YEAROFWEEK FROM d)`, compiled together, have one `THURSDAY_OF` and one `CIVIL`;
   `year(d)` beside them has a `CIVIL` of its own.
4. **"the clock fields read one local time"**: `hour(ts)`, `minute(ts)` and `CAST(ts AS DATE)` in a
   zone with changes, compiled together, have one `TO_LOCAL` row; the same fields of a second column
   have another.
5. The builder's test of `VARKA-834.md` ("only a reader may read it") walks all kinds and takes the
   new pairs in.

## 6. The measurement

835a: one pair run of `VarkaCompileBenchmark` and `VarkaEmissionBenchmark` against the merge base,
as in `VARKA-831.md` section 6. **Rule**: no case slower by more than 3% and by more than the width
of row 845's A/A run. The decimal case is the one to read. 835b changes no code that runs.

### 6.1 Predictions, registered before the run

1. No committed file moves.
2. Decimal kernels compile within 2% of the time before: a row more a composite, a list of fields
   less.

## 7. Risks

1. **`QUOTIENT` has no fixed number of children** and its reader has one. The switch of the child
   count goes from the reader to the composite; a load of a key that reads the old count fails at
   once.
2. **Milestone 9 may change the node** so that it keeps the offset beside the local time. If
   `ToLocal` then has two results, it becomes a fourth kind of 3.1. B0 asks.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 835a | composites and their words | about 700 | 834b | 839, 842 |
| 835b | the class digests go | about 250 | 835a | anything |

`PLAN.md` has one part here; the second is the removal that moved from row 833. The owner's
questions of `PLAN.md` change nothing.

### 8.1 Part 835a, the build sheet

- **Title:** `[VARKA-835] Make a wide decimal product a node that its words read`
- **Branch:** `varka-835a-wide-products`, from master after 834b merged. **Builder:** Opus-class.
- **Size:** kinds, builder, facts 210, text and switches 90, lowering 150, tests 230, plan 20.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'collectWords\|sharedWords(' -- '*/main/*VarkaDecimalLowering.java'` prints today
   five lines: `sharedWords` called by `lowerAllAndShared` (`:185`) and defined (`:213`),
   `collectWords` called by it (`:217`), defined (`:250`) and called by itself (`:270`). What must
   hold: nobody else calls either, and the key in `collectWords` has every field of the record but
   the word.
2. `git grep -n 'WIDE_MUL\|PAIR_MUL\|SCALE_DOWN' -- 'sql/catalyst/src/main'`: every use is in a file
   of section 4. A fourth composite of milestone 10 whose key `collectWords` holds joins the table
   of 3.1.
3. `git grep -n 'record ToLocal' -- 'sql/catalyst/src'` prints the record of 2.2, or that of its
   test copy, with one value as its result, and `git grep -n 'toLocal(' --
   '*/main/*codegen/*Compiler.java'` prints a compiler that builds it. If none does, test 4 falls:
   over nodes made by hand it would only test that the table finds equal rows. Section 9 then says
   that the local time is not shown.
4. `git grep -n 'hasFacts\|operands(' -- '*/main/*varka/VarkaNode*.java'` prints row 834's methods.

Steps:

1. Tests 3 and 4, green before any change; the numbers of test 2 from the old code.
2. The kinds and the builder; `VarkaNodes`, facts, text, `VarkaRecordRows`; test 1.
3. The lowering; the switches; test 2.
4. The pair run; section 9; `PLAN.md` says that G2 is met.

### 8.2 Part 835b, the build sheet

- **Title:** `[VARKA-835] Remove the class digests that guarded the move to rows`
- **Branch:** `varka-835b-digests-out`, from master after 835a merged. **Builder:** Sonnet-class.
- **Size:** suite and its helpers 220, lists 20, plan 10.

**B0.** `git grep -ln 'class_digests\|VarkaClassDigest' -- ':!sql/varka/plans'` prints the files of
section 4 and no other. The corpora and `VarkaExamples` have other users and stay.

Steps: delete; the lists; `python3 dev/varka_generated_merge.py` by its self-test, if it has one;
the same `git grep` prints nothing; section 9.

## 9. Outcome

Not started.
