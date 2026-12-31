# VARKA-852: The milestone's results, its documentation, and the post

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 1 of
`m8/VARKA-355.md` (the owner's rules for a post), `PLAN.md` 1.1 and 4, the sections "Outcome" of the
milestone's rows and the repository's `AGENTS.md` files. Row Z of `PLAN.md`. Code was read at
`f455fddc143`. Nothing was run.*

One part, **one pull request**: results, documentation and post together, as the owner wants posts.
It starts after rows 849, 850 and 851 if the gate said yes, and right after 846b if it said no. It
does not wait for row 877, which changes tests alone.
**Both ways are planned here**, since a post about a compiler change that did not pay is worth as
much as one that did. Publishing is the owner's.

**On a no** all of it is built, with the tables and sections marked "yes" left out.

## 1. Where this came from

`PLAN.md` 1.1: G1 to G7 need their answers in one place; its row Z: "the documentation says what
changed; the post has the losses too".

## 2. The admission check, done

1. **What is new to a user** is little by design: the same answers, some kernels faster, a first run
   that may be slower by up to 10% (N4). No setting is for users: `egraph` and `gatherOutputs` are
   options of the emitter for tests.
2. **What is measured already.** The gate's files (`sql/varka/egraph/gate/`, 846), the times of
   nodes (842), the pairs of rules (840, 849), forms of a column (850). They were made at different
   commits. A post needs one before and one after, at the end: section 3.1.
3. **What no user has yet**: a column in its own form (850, 851), which waits for milestone 12's
   scan. The post says so in a sentence and shows no gain that needs a test's scan.
4. **The post's data comes from the runners.** The laptop's numbers in rows 848 and 849 are not
   quoted.

## 3. The design

### 3.1 The runs

`A` is the commit of row 845a, which took its record before row 827 began; `B` is `master` when this
row starts. `<n>` is this pull request, opened as a draft.

| what | class | way |
| :--- | :--- | :--- |
| whole queries, before and after | `VarkaTargetQueriesBenchmark` | pair, base `A` |
| the compile, before and after | `VarkaCompileBenchmark` | pair, base `A` |
| the first run in a fresh JVM | `VarkaFirstRunBenchmark` | `B`; `A` is row 845a's file |
| yes: the graph alone, all shapes | `VarkaEGraphGateBenchmark` | `B`, `-Dvarka.egraph.arms=graph` |
| yes: fields of a time | `VarkaTimeBenchmark` | pair, base: before 849a |

A pair is

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=<class> \
      -f pair=true -f base=<commit> -f rounds=5

and the others are the same without the last line, with their options in `extra-java-options`. Each
twice; the first, third and fourth also at 128 bits: `-XX:MaxVectorSize=16` in `extra-java-options`,
two plain dispatches for a pair, one a commit. **512 bits**, which the post leads with, since the
gate's gain is judged there: the first four with `-f expected-cpu="AMD EPYC 9V45"`, or the class
that row 845c named in its place. The workflow sends a run again that draws another CPU (`PLAN.md`
4).

If `A` has no class of the table, since the class came later, the file of the row that made it is
the "before", and the results say which commit it is of.

**`sql/varka/plans/m11/results/VARKA-852-goals.md`** answers G1 to G7, a line each: met or not, the
number, the file. And three lists: kernels that got faster by over 5%, those slower by over 2%, and
every rule with its count and its gain, 0 included. `dev/varka_quote_check.py` traces each decimal.

### 3.2 The documentation

`docs/sql-varka.md`. Each line is read against the code on the day it is written.

| place | what changes | read from |
| :--- | :--- | :--- |
| "Architecture", figure and text | rows; the graph between compiler and emitter | 827, 833, 846 |
| "The emitted fused loop" | which outputs share a loop: by cost | 844 |
| "The IR in pictures" | the node table; one row for each distinct value | `NodeTable` |
| "The shape cache" | the kept results; literals that a rule reads | 841, 847 |
| yes: "The shape cache" | kernels by assumption; how many | 848 |
| "Telemetry and debuggability" | what the hash in `EXPLAIN` names; yes: "Column forms" | 841, 851 |
| "Key design decisions" | why a graph, or why not, with the gate's numbers | `verdict.txt` |
| "Limitations" | the slower first run; what the graph does not do | `PLAN.md` 1.2 |

Also `sql/varka/AGENTS.md` and `ADDING_AN_EXPRESSION.md` where they still say that a node is a
record; `ADDING_A_RULE.md` if row 838 made one. The generated blocks are left to
`dev/varka_regen_generated.sh --all`.

**A test holds one sentence of it**: `VarkaRunbookSuite` gets a query of the documentation,
`hour(t), minute(t), second(t)` after a yes, `year(add_months(d, 3))` if 849a was not built, and
checks the words that the text quotes from `EXPLAIN FORMATTED`. After a no there is no new example
and no test.

### 3.3 The post

`sql/varka/plans/m11/POST_<TITLE>.md`, first person "I", for engineers who have never read a
compiler's source. 1,200 to 1,800 words, a figure a section, three to five in all. A story, one idea
a section, plain headings. Its body has no task ids, milestones or row numbers.

**The question:** can a compiler that knows rules, and no order for them, beat one whose author
chose the order by hand?

**The opening** is a surprise from the runs, chosen then. Candidates, the first that holds:

1. After a yes: three fields of a time cost less than the one that was asked first; or a kernel that
   got faster because two outputs were *not* put together.
2. After a no: the graph found equal forms in many kernels, and nearly all cost the same. What it
   does now, looking for rewrites that the compiler misses, is then the post's last section.
3. Either way: how few of the rules ever fired on real queries.

| section | what it says | figure, from |
| :--- | :--- | :--- |
| the opening, "In short" | one query or kernel, before and after | bars; the runs of 3.1 |
| Same value, many ways to write it | a class of equal forms, by `hour(t)` | drawing |
| Who may say that two things are equal? | rules with proofs; the one a check caught | drawing |
| What does a step cost? | a table of times and how often it orders right | 842's file |
| What it gained, and what it lost | all shapes in order, losses in the same figure | gate's file |
| What it costs | the first run and the new shape in ms | 3.1's files |
| How these were measured | CPUs, commits, links; jegg and egg named | none |

- **The losses are a section and not a note**: every kernel slower by over 2%, the rules that never
  fired, the choices that were not worth a form (the int lane, the sign word), and each prediction
  that was wrong by a lot.
- **What a reader can do with it**: jegg is a library of its own and is linked.
- If a sentence needs a number that is not in a committed file, the sentence goes.

**Owed before it is published**, each checked in the pull request: the rows that improve what it
shows are merged; the numbers are of `B`; the version in which users get it is named, or that it is
not released; the claims about egg are read in its paper (in `sql/varka/papers/` or added there).

**Then the owner**: reads and edits it on a private page made by

    python3 dev/varka_post_page.py sql/varka/plans/m11/POST_<TITLE>.md --out target/post

decides whether and when it is published, and does that.

### 3.4 What is deliberately unchanged

Every kernel, option and default. A slow case found here is a row for later, not a change. The
milestone's tag and changelog belong to its closing.

## 4. Files

| file | what |
|---|---|
| `sql/*/benchmarks/*-results.txt`, `*-provenance.txt` | the runs, as the workflow names them |
| `sql/varka/plans/m11/results/VARKA-852-goals.md` (new) | 3.1 |
| `docs/sql-varka.md`, `sql/varka/AGENTS.md`, `sql/varka/ADDING_AN_EXPRESSION.md` | 3.2 |
| `VarkaRunbookSuite.scala` | one test |
| `sql/varka/plans/m11/POST_<TITLE>.md`, `sql/varka/plans/figures/fig<nn>-*.py` and `svg/` | 3.3 |

Hand-kept lists: the sentence "Today Varka fuses" in the documentation stays, since nothing new
fuses. The figures take the next free numbers: `ls sql/varka/plans/figures | sort -V | tail`.

## 5. Tests, and what each is for

- `python3 dev/varka_quote_check.py`: each decimal of results, documentation and post is in a
  committed file. It fails if a number was typed.
- **Each figure's script** checks its own totals: the number of shapes it draws is that of the
  gate's file, and the count drawn as slower is the count in `VARKA-852-goals.md`. So a figure
  cannot leave the losses out.
- `grep -nE 'VARKA-|#[0-9]{3,}|milestone|\brow [0-9]' POST_<TITLE>.md` finds nothing above the last
  section. `wc -w` gives 1,200 to 1,800.
- The test of 3.2; it fails with `egraph=false`, which the builder tries once.

## 6. The measurement

Section 3.1.

### 6.1 Predictions, registered before the runs

1. No whole query is slower by over 3%, and at most two of the six are faster by over 5%.
2. The first run of a query is 3% to 10% longer than at `A`.
3. After a yes, over half of the rules have never fired on a real query.
4. The post comes in over 1,500 words.

## 7. Risks

1. **`A` is months old.** What changed between `A` and `B` beside this milestone is in the pair too.
   The gate's arms at one commit say what the graph alone did, and the post says which is which.
2. **The post grows into a tour of the compiler.** Its test is the question of 3.3: a section that
   does not help to answer it goes.
3. **The size check** sees a results file, a post and figures. The repository's rule for posts lets
   the push pass with `VARKA_PUSH_CHECK_SKIP=R4` if size is its only finding.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 852 | results, documentation, post | about 900 | 849, 850d, 850e, 850h, 851; or 846b after a no | 877 |

The documentation names what each of them built, so none may be open. 847, 848 and 850a to c come
before them.

### 8.1 The build sheet

- **Title:** `[VARKA-852] Say what the graph of equal forms gained, and what it cost`
- **Branch:** `varka-852-results-post`, from master after 849a, 849b, 849c, 850d, 850e, 850h and 851
  merged. **Builder:** Opus-class.
- **Size:** results 120, documentation 180, test 40, post 260, figures 260, plan and row 40.

**B0.** Structure:

1. Section 9 of `VARKA-846.md` has the owner's answer: it picks the way through this plan.
2. Every row 827 to 851, and 876, has an outcome or is marked withdrawn: `python3
   dev/varka_plan_rows.py table m11`. One without is asked of the lead, and does not stop the runs.
3. `git ls-files | grep -E 'Varka(TargetQueries|Compile|FirstRun|EGraphGate)Benchmark'` prints four
   classes; after a no the last serves the test tool alone, and its line of 3.1 falls.

Steps:

1. The runs, two at a time; the results file; the predictions scored.
2. The documentation and its test. 3. The opening, chosen and named in section 9 with its file; the
   figures; the text. 4. The checks of section 5. 5. The private page, for the owner. 6. After the
   owner's edit the checks again. The pull request is ready when the owner says that the post is.
7. Section 9; the row; `PLAN.md` 1.1 with the answers to the goals.

## 9. Outcome

Not started.
