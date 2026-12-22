# VARKA-355: The milestone's post, "One engine, every number"

*Planned 20 November 2026 on master `342ed6851f8`, from milestone 8's row 355 (1.1 item 7,
`m8/PLAN.md` 2.11). Nothing of the post is written; it is drafted once the rows it counts have
landed, and its sources merge before the `varka-m8` tag (row 354). The model is milestone 7's own
post, `m7/VARKA-270.md` and `m7/POST_CORRECTNESS.md`.*

## 1. Where this came from

1.1 item 7: the milestone ends with *One engine, every number: Varka across Spark's numeric and
temporal types*. The claim it has to earn is the census's: what share of Spark's scalar
expressions over the thirteen types a kernel answers bit for bit with the row engine, and how that
is known - the exhaustive sweeps, the SMT proofs, the fuzzers - with every declined case named. "A
share without the 'how it is known' half is not the post." 2.11 sets the reader (JVM and database
engineers, as milestone 7's post had) and the pointers for the floating-point ground under it:
Goldberg's D.3.2, D.3.5, D.4.1.4, D.4.3, D.5.2 and D.7 and the Handbook of Floating-Point
Arithmetic's 2.6.1 and 4.2.

The standing decisions on how a Varka post is written, each the owner's, which this plan follows:

* **A story with a figure per section** (the owner's decision of 16 October 2026, after he rejected
  two posts as not interesting): open on a measured surprise with an "In short" box after it, plain
  `##` headings in story order, one figure per section drawn from a committed file, three to five
  in all, round numbers in prose, provenance and links in a closing "How these were measured".
* **Short** (22 September 2026): one idea per section; a section a reader would skip is cut; what
  the engine cannot do is a few sentences beside the numbers, not a section; no reproduction
  recipe in the post, the README holds it.
* **Each finding in the one post whose reader acts on it** (25 September 2026): a user acts on a
  knob or a query, a developer on a mechanism. The users' table is `docs/sql-varka.md` (row 353)
  and the math-on-the-host story is already row 587's post for users; this one keeps both to a
  link.
* **Every improving item is owed before publication** (28 September 2026, for milestone 6's closing
  post): there is no "would make it better but does not gate it"; section 6's table is all
  required.
* **Outline-only figures** (18 October 2026): `rough.py`'s default `fill_style="outline"`, the
  `box()` text pattern, no hatching.
* **Headline numbers from GitHub runners, never the laptop** (22 September 2026): the laptop is a
  256-bit datapath; a timing a post quotes is a runner's committed file.
* **One pull request** (9 November 2026): the post, its figure scripts and data and this plan go
  together even over the 1000-line cap, pushed with `VARKA_PUSH_CHECK_SKIP=R4` once the size rule
  is the only R4 finding.

## 2. The admission check, done

Read on master `342ed6851f8`, 20 November 2026:

1. **No draft exists.** No file under `sql/varka/plans/` holds the title but `m8/PLAN.md`, no
   branch carries `varka-355`, and no commit names the post.
2. **The evidence it needs exists in committed files, and is not final.** The census
   (`m8/census.tsv`, `--summary`): 180 entries in scope, 878 pairs, 533 fused today, per type from
   `dec` at 2 of 66 to `ntz` at 49 of 54. The cast matrix (`casts.tsv`): 106 legal pairs, proven by
   exhaustion (62), SMT (29), sampled regions (12) or both (3), 42 fused at least in part. The
   proofs: 33 `.smt2` files under `sql/varka/proofs/`, 21 of them added since milestone 7 closed
   (the decimal, narrow-type, rounding and cast files among them). The exhaustive sweeps: 15
   suites in `sql/varka/ci/sweeps.tsv`. Each row's verification: the generated per-type counts
   in `docs/sql-varka.md` (`refinement`, `rendered`, `proof`, `exhaustive`, `owed`,
   `differential`). The share moves with every type row, so the post is drafted on the commit
   after the last of them, not now.
3. **The pointers are not in the repository.** Neither Goldberg nor the Handbook is transcribed
   under `sql/varka/papers/`, and the post only points to them; the section numbers are checked
   against a copy of each text before publication (step 6), and one that cannot be checked is
   dropped rather than cited from memory.
4. **Section 7's question 1 is open**: the headline is the census share alone, or the share with a
   per-type benchmark beside it, "decided later by the owner". Question 1 below.

## 3. The post

### 3.1 The claim and the opening

**The claim:** of Spark's scalar expressions over the thirteen numeric and temporal types, a kernel
answers a stated share bit for bit, per type and per family, and every pair is either proven,
swept, fuzzed or named as declined with its reason.

**The opening** is chosen at drafting from a measured surprise in a committed file, not invented
here. Candidates in the record today, each to be re-read then:

* Vanilla Spark answers the same checked decimal-to-integer cast of the same cached column by two
  rules, by whether a row or a column reader serves it (`m8/PLAN.md` section 7 question 3 and
  `VARKA-365.md` 11); the kernel had to pick the one Spark's SQL reads give.
* How few of Spark's functions are in scope at all: 180 entries of 600 registered names and 28
  implicit operators.
* A share that is high for the 32-bit types and lowest for `DECIMAL`, because an entry counts only
  when every form of a type fuses (`census_curated.txt`'s `^` rule).

### 3.2 The outline

Body without task ids, row or pull request numbers or milestone words; those go to the closing
section. Each section answers one question, one figure each, every figure's numbers read by its
script from a committed file so that it cannot drift.

1. **Opening and "In short".** No figure; the opening's number is Figure 1's.
2. **What fuses?** What share, per type. fig70: fused over admitted pairs per type, from
   `census.tsv`, the in-part pairs drawn apart.
3. **How is a cast known to be right?** Which proof holds which pair. fig71: the 13 by 13 matrix
   by proof kind, from `casts.tsv` and `casts_fused.tsv`.
4. **Where the width allows, every value.** What exhaustion and SMT cover. fig72: per type, the
   coverage rows by verification kind, from `coverage.json`'s `verified` field.
5. **Floating point, where exhaustion stops.** How NaN, signed zero and rounding are held. No
   figure: the owner cut fig73 (the floating casts by how each is held) on 21 December 2026.
6. **What stays Spark's, and why.** What is declined, and on whose decision. No figure: the owner
   cut fig74 (unfused pairs by reason class) on 21 December 2026; the text gives the classes.
7. **How these were measured.** Provenance, links and 2.11's pointers; no figure.

Words the post defines in one clause where they first appear, as `m7/VARKA-270.md` 3 did: kernel,
census, entry and pair, decline, exhaustion, SMT, refinement, fuzzer, oracle.

### 3.3 What the post leaves to others

* The users' question "does my query fuse" is the support table's (row 353), linked.
* The math host's story is row 587's post, linked; this post says only that the math family is
  exact by default and how that is held.
* Timings: none in the body if question 1 is answered as recommended; the runners' per-type
  baseline files (`*BaselineBenchmark-jdk25-runner-epyc7763-results.txt`) are linked from the
  closing section.

## 4. Files

| file | what |
|---|---|
| `sql/varka/plans/m8/POST_EVERY_NUMBER.md` | the post |
| `sql/varka/plans/figures/fig70.py` to `fig72.py`, `fig84.py`, `fig85.py`, `figures/svg/` | the figures |
| `sql/varka/plans/figures/data/*.tsv` | only where a figure's data is not already one file |
| `sql/varka/plans/m8/VARKA-355.md` | this plan, its outcome in section 9 |

## 5. Tests, and what each is for

* Each figure script asserts its totals against the file's own (`--summary`'s 878 pairs or what
  they are then, the 106 cast pairs), so a figure that misreads its data fails to render.
* `dev/varka_quote_check.py` over the post: every decimal number traces to a committed file.
* `grep -nE 'VARKA-|#[0-9]{3,}|row [0-9]+|milestone' POST_EVERY_NUMBER.md` above the closing
  section finds nothing.
* `dev/varka_post_page.py` renders the page with every figure inlined.

## 6. What the post owes before publication

All required, per the decision of 28 September 2026:

* the final census share per type and family: the type and function rows of waves 0 to 4
  (`m8/PLAN.md` 4.1);
* the generated support table to link: 353;
* every type drawn by both fuzzers: 352;
* Spark's own cast suites agreeing with the matrix pair by pair: 368;
* the fuzzer's count arm: 369;
* the proofs caught up with the new types: 490;
* the math family exact, and the opt-in mode's measured bounds if the post names the mode: 356
  to 358 and 367;
* the Goldberg and Handbook section numbers checked against the texts: step 6;
* the owner's edit: step 7.

*27 November 2026, by the owner's word (`m8/PLAN.md` 12.5):* three of these changed with the close
path. Rows 369 and 490 moved to `m10/SCOPE.md` item 140, so the post does not wait for the
fuzzer's count arm or for the proofs' further depth; it says what is proved today and names the
rest as later work. Row 367 moved too: the post owes the opt-in mode's measured bounds only if it
names the mode, and it does not name it unless that row's probe has run. Row 368's cast half is
merged, which is what the fourth line asks; its hash suite moved.

*The four-arm run owed to the math story (VARKA-752).* `VarkaHyperbolicPortBenchmark` (in
`sql/catalyst/src/test/java/org/apache/spark/sql/`) times, in one JVM over one dataset and one
expression, four arms for `sinh`, `cosh` and `tanh`: stock Spark's own codegen (`UnsafeProjection`
over the Catalyst `Sinh`, `Cosh` and `Tanh`), vfdlibm's public `VFdlibm.<fn>` entry called
directly, Varka's per-lane `Math.<fn>` kernel, and Varka's fdlibm port as IR inline. `pow` prints
"not built here" until its `mathPortPow` flag (VARKA-358, part 358f) is in the tree. The class
prints each arm's
form and each port the compiler would decline on the host, settles each kernel before timing it,
and writes no ratio to a file; the numbers come from the native 512-bit host VARKA-752 rents,
never the laptop. The host run is:

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 \
      -f class=VarkaHyperbolicPortBenchmark -f expected-cpu="<the host's model>" \
      -f extra-java-options="-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"

and the laptop dry run, which forces the wide datapath and times nothing, is:

    build/sbt "project catalyst" \
      'set Test/javaOptions += "-XX:MaxVectorSize=64"' \
      'set Test/javaOptions += "-Dvarka.bench.dryRun=true"' \
      "Test/runMain org.apache.spark.sql.VarkaHyperbolicPortBenchmark"

## 7. Steps

1. **Freeze the data** on the commit after the owed rows merge. Done when `python3
   dev/varka_census.py --check` exits 0 there and the summary is recorded in section 9.
2. **Choose the opening** from 3.1's candidates or a better one found then, its source file named in
   section 9. Done when the opening's number passes the quote check.
3. **The figures.** Done when `for n in 70 71 72 73 74; do python3
   sql/varka/plans/figures/fig$n.py; done` writes five SVGs and a second run changes none.
4. **The draft.** Done when the body, title to the closing section, counts 1,800 to 2,400 words
   (`sed -n '1,/^## How these were measured/p' POST_EVERY_NUMBER.md | wc -w`) and section 5's
   checks pass.
5. **A private review page** rendered with `dev/varka_post_page.py` and published as a private
   artifact for the owner; screenshots for the card from a path under `$HOME`, since the snap
   browser cannot read `/tmp`. Done when the page renders with five figures.
6. **The pointers.** Each of the eight section numbers read in a copy of the text; any not found is
   removed. Done when section 9 lists each with the page it was read on.
7. **The owner's edit**, then the pull request (one, not split); merged before the tag. Done when
   `python3 dev/varka_msg_check.py pr` passes on its body and the owner has merged it.
8. **Publish**, on the owner's word: `dev/varka_post_page.py sql/varka/plans/m8/POST_EVERY_NUMBER.md
   --out ~/proj/vecbricks.github.io/one-engine-every-number --og-image
   https://vecbricks.github.io/one-engine-every-number/card.png`, the post's own SVGs and a
   1200x630 card from Figure 1, the index entry, committed and pushed on that repository's main.
   Done when the address answers and row 355 reads **Done** with it; row 354 quotes it in the
   changelog and the tag.

## 8. Predictions, registered before the draft, and risks

1. The body is 1,800 to 2,400 words before the owner's edit, five figures, each from a committed
   file. Milestone 7's post came in 180 to 260 words over its budget twice (`m7/VARKA-270.md`
   10.2, 10.3), so the range's top is the expected landing.
2. At the freeze, Figure 1's pair share across all thirteen types is between 70 and 80 per cent
   (61 per cent today, 533 of 878), and no type other than `DECIMAL` is below half. `DECIMAL`'s
   being lowest is already known (2 of 66 today) and is not a prediction.
3. The quote check finds no orphan in the post.

Risks: the share moves after the freeze if a row lands late (step 1 is rerun and the figures with
it, which read the files); a section reads as a spec sheet rather than a story (the owner's review
in step 7, which rejected two posts before); and a claim of "every pair proven" overreaches where a
pair is held only by the differential suites (Figure 3 shows that kind as its own bar, so the
prose cannot round it away).

Size: medium; one pull request of about 1,200 to 1,800 counted lines (the post about 300 lines,
five figure scripts about 150 each, this plan's outcome), over the cap by the decision of
9 November 2026.

## 9. Outcome

*Filled as the post is drafted.*

### The four-arm run on a native 512-bit host (VARKA-753)

*Measured 10 December 2026 on an AMD EPYC 9V45 (Zen 5), run 48633342835. The datapath line, the
caption's fact: `dev/varka_datapath.sh` read `58.9 / 116.4 / 237.4` lane-ops/ns at 128 / 256 / 512
bits, `256:128 = 1.98` (control), `512:256 = 2.04` - a native 512-bit datapath. The owner's laptop
(1.14), Intel's Xeon 8573C (1.34 to 1.36) and 6973P-C (1.33 to 1.35), AMD's EPYC 9V74 (0.91 to
1.00) and EPYC 7763 (1.00) all read below 1.50 and are named and left out (`sql/varka/HARDWARE.md`);
the two wrong draws this run made before the 9V45 were a 7763 and a 9V74, and each was rerun.*

Four arms run in one JVM over one dataset and one expression: stock Spark's codegen
(`UnsafeProjection` over `Sinh`, `Cosh` and `Tanh`, a row at a time), vfdlibm 0.3.2's public
`VFdlibm.<fn>` entry called once a vector, Varka's per-lane `Math.<fn>` kernel, and Varka's fdlibm
port emitted as IR inline. Arm 1 and arm 4 are timed in the same run over the same rows, so this is
the run that licenses an arm4/arm1 ratio: the earlier probe was the same class before #2076 made
arm 1 stock Spark's codegen, and measured a bare per-row `Math` call. Each ratio below is a speed ratio, the other arm's ns/row divided by the port's, so
above 1 means the port is faster; the ns/row values are the results file's `Per Row(ns)`.

| function | input | arm 1 | arm 2 | arm 3 | arm 4 | arm4/arm3 | arm4/arm1 | arm4/arm2 |
|---|---|---|---|---|---|---|---|---|
| sinh | ordinary x in [-10, 10) | 17.8 | 2.7 | 30.1 | 4.5 | 6.7x | 4.0x | 0.6x |
| sinh | one row in 64 special | 16.6 | 2.7 | 29.7 | 4.9 | 6.1x | 3.4x | 0.6x |
| sinh | every row special | 13.6 | 7.4 | 6.9 | 7.6 | 0.9x | 1.8x | 1.0x |
| cosh | ordinary x in [-10, 10) | 17.5 | 1.6 | 26.1 | 5.1 | 5.1x | 3.4x | 0.3x |
| cosh | one row in 64 special | 17.6 | 1.8 | 25.6 | 5.3 | 4.8x | 3.3x | 0.3x |
| cosh | every row special | 10.5 | 8.0 | 6.0 | 7.5 | 0.8x | 1.4x | 1.1x |
| tanh | ordinary x in [-10, 10) | 11.4 | 3.1 | 21.1 | 2.5 | 8.4x | 4.6x | 1.2x |
| tanh | one row in 64 special | 11.0 | 3.4 | 20.7 | 2.9 | 7.1x | 3.8x | 1.2x |
| tanh | every row special | 8.5 | 7.7 | 4.1 | 7.2 | 0.6x | 1.2x | 1.1x |

The forms are the harness's, and two are named on the output. `pow` printed "mathPortPow is in this
checkout; its four arms are VARKA-358's to add here", so the run says nothing about `pow`. On this
x86 host `tanh`'s arm 4 is a measured form, not the code emitted: the harness printed that the port
does not answer Spark's bits on JDK 25 amd64, so the compiler keeps `Math.tanh` and the row measures
the port's own cost (`VARKA-357.md` 12.3.4 item 2). The bit checks held over all three input
classes: vanilla Spark and the per-lane call agreed on every sampled row, and `StrictMath`, vfdlibm
and the port agreed on every sampled row; `Math.tanh` and `StrictMath` differ on 926 and 909 of
16384 rows on the ordinary and one-in-64 classes and on 0 on the all-special class, Intel's stub
being the reading the harness expects on x86.

**What the run cannot say.** It does not earn an arm 4 win over arm 2 wherever vfdlibm's direct
entry is faster: for `sinh` and `cosh` over ordinary and one-in-64 data the port is 0.6x and 0.3x of
vfdlibm, so vfdlibm is 1.7x to 3.2x faster there. It does not earn an arm 4 win over arm 3 on
every-row-special data: the per-lane call is 1.1x to 1.8x faster than the port there (0.9x, 0.8x and
0.6x). What it does earn is the ordinary and sparse row: the port beats stock Spark's codegen by
3.3x to 4.6x and the per-lane call by 4.8x to 8.4x on all three functions, and beats vfdlibm only
for `tanh` (1.2x, and there a measured form on x86, not the compiler's choice). It says nothing
about a host other than this EPYC 9V45. The near-1 ratios - arm4/arm2 of 1.0x to 1.2x, and
arm4/arm1 of 1.2x on the all-special class - are within the run's own spread: they are single-run
readings, recorded, not claimed as wins, and every win the paragraph above names rests on a ratio
of 3.3x or more.

### The fifth arm: the shape-dispatched port (VARKA-759)

*Measured 11 December 2026 on an AMD EPYC 9V45, run 48751654951: `cpu:` `AMD EPYC 9V45 96-Core
Processor`, `inputs:` `jdk=25 scala=2.13 num-splits=1 extra-java-options=-XX:MaxVectorSize=64
-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*`; the probe's `256:128 = 2.00`
(control) and `512:256 = 2.01` clear the native-512-bit gate, and its own lane-ops numbers are in
the committed provenance. Five dispatches were made; three drew an AMD EPYC 7763 and one an Intel
Xeon 6973P-C, and each wrong draw is left out and named. The results and provenance are
`sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-2-results.txt` and
`...-2-provenance.txt`.*

Arm 5 is a hand-written Vector API preview of what code generation could emit, **not the
compiler's output**: each vector reduces its largest and smallest `|x|` lanewise and, when every
lane is in the ordinary range, runs a slim body with the overflow and underflow path not computed
at all; any other vector falls back to arm 4's emitted kernel one vector at a time. The slim body
is written into the drive loop, so no `DoubleVector` escapes to the heap and a pass allocates 0 B;
a first version whose helpers took and returned vectors boxed each one and allocated 1.87 MB a
pass, and was rewritten. The dry run held arm 5 bit for bit to arm 4 over all three classes before
any timer started, and the dispatch note prints how many vectors took the slim body: 2048 of 2048
on ordinary data, 1817 of 2048 on one-in-64, 0 on every-row-special. All five numbers in this
table are from one run, so every ratio below is within one JVM.

| function | input | arm 1 | arm 2 | arm 3 | arm 4 | arm 5 | arm5/arm4 | arm5/arm2 |
|---|---|---|---|---|---|---|---|---|
| sinh | ordinary x in [-10, 10) | 16.8 | 2.7 | 29.8 | 4.9 | 2.9 | 0.59x | 1.07x |
| sinh | one row in 64 special | 16.5 | 2.8 | 29.5 | 5.1 | 3.9 | 0.76x | 1.39x |
| sinh | every row special | 12.4 | 6.5 | 5.7 | 7.7 | 11.7 | 1.52x | 1.80x |
| cosh | ordinary x in [-10, 10) | 14.3 | 1.6 | 24.2 | 5.0 | 3.5 | 0.70x | 2.19x |
| cosh | one row in 64 special | 13.8 | 1.8 | 23.9 | 5.2 | 4.5 | 0.87x | 2.50x |
| cosh | every row special | 10.8 | 8.6 | 6.8 | 7.6 | 11.8 | 1.55x | 1.37x |
| tanh | ordinary x in [-10, 10) | 11.4 | 3.1 | 21.8 | 2.6 | 2.9 | 1.12x | 0.94x |
| tanh | one row in 64 special | 11.4 | 3.3 | 21.6 | 2.9 | 3.6 | 1.24x | 1.09x |
| tanh | every row special | 8.3 | 7.6 | 4.0 | 6.8 | 10.1 | 1.49x | 1.33x |

**The answer, per function.** For `sinh` the port's loss to vfdlibm's entry is the per-vector path
selection: the slim body reaches 2.9 ns/row against vfdlibm's 2.7 and the blended port's 4.9, a
1.7x recovery, because the selection also pays an entire `exp` (its reduction, polynomial and
scale-back) that no lane below 22 keeps. A shape dispatch before the port's ordinary path would
recover most of `sinh`'s loss, and row 759 carries that codegen task. For `cosh` the selection is
part of the loss (3.5 against 5.0, 1.4x) but the polynomial remains the larger cost: even with no
selection, `cosh` is 2.2x vfdlibm's entry, because its `exp` is genuinely needed from 0.5 ln2 up
and the slim body still runs it. For `tanh` the port's ordinary body is already the polynomial
(`expm1Core` and one division), and the dispatch costs more than the selection it removes (2.9
against 2.6, 1.12x slower). What the fifth arm cannot say: on the special classes its number is
the fallback's call granularity, a rare vector going through the emitted kernel one vector at a
time, so every-row-special arm 5 is 1.49x to 1.55x the blended port and is not a codegen shape's cost; and
it is one host and one run, like every row of the four-arm table above.

### Numbers refreshed 20 December 2026

*Merged `origin/master` `99f18a46bb4` (no conflict) and read every census number of the post
against it, no JVM run. `census.tsv` changed at `55d83b22a2f` (row 774's sin, cos, sec and csc
notes, no status), so the totals and per-type counts are unchanged: 605 names, 28 operators,
180 entries in scope, 696 of 877 pairs, 106 legal casts, int 77 of 92, `TIMESTAMP_NTZ` 49 of 53,
`DECIMAL` 29 of 66. Figures 70 to 74 re-rendered byte-identical; `dev/varka_quote_check.py` on the
post: 0 orphans. Filled: Goldberg's six sections (step 6, below) and the haversine post's link, by its
path as the two sibling posts are, so this post merges after #2297. Still owed: the census
freeze's final counts and the 7763 `MathSurface` rerun after part 774e. The fuzz count is
filled from `results/VARKA-355-nightly-fuzz-record.txt`, the budget lines of 65 of the 67 passing
scheduled nights (85 scheduled, 26 September to 20 December 2026); the Spark-level SQL fuzzer
runs only in each Build and is not counted.*

### Numbers refreshed 19 December 2026

*Merged `origin/master` `4ad7dca6f37` (no conflict) and read every number of the post against it,
no JVM run. The census files (`census.tsv`, `casts.tsv`, `casts_fused.tsv`, `coverage.json`, the
generated blocks of `docs/sql-varka.md`) last changed on master at `b2442e13249`, before the
post's last refresh, and no benchmark file the post cites changed since; so no number moved.
Row 355's "131 entries and 683 pairs" is the state of 18 December: 131 is the entries fused for
every admitted type (the post does not quote it) and 683 the fused pairs then, 696 now.
The post's one edit is the master commit its "How these were measured" names.*

| number in the post | old | new | file |
|---|---|---|---|
| registered names, operators, entries in scope | 605, 28, 180 | 605, 28, 180 | `dev/varka_census.py --summary` over `m8/census.tsv` |
| pairs, fused, share | 877, 696, 79% | 877, 696, 79% | same |
| per-type range, `TIMESTAMP_NTZ`, `DECIMAL` | 77 to 92%, 49 of 53, 29 of 66 | same | same |
| `DECIMAL` pairs fusing for one form | 18 | 18 | `census.tsv` `fused_in_part` |
| unfused, in part, owed to a rule, other | 181, 41, 128, 12 | 181, 41, 128, 12 (4 plumbing, 8 no row) | `census.tsv`, `figures/data/unfused-by-reason.tsv` |
| casts: legal of ordered; by proof | 106 of 169; 62, 32, 12 | same | `m8/casts.tsv` |
| sampled casts from `DOUBLE`; 32 SMT sources | 8 of 12; BIGINT, DECIMAL, TIME, NTZ, day-time | same (BIGINT 8, DECIMAL 8, TIME 7, day-time 6, NTZ 3) | `casts.tsv` |
| coverage rows; every input, proved, differential, owed | 1,089; 31, 183, 851, 24 | same | `coverage.json` `verified`; proved is refinement 32 + rendered 52 + proof 99 |
| rows counted once per type read; `DECIMAL` proved | 1,378; 129 of 231 | same | `docs/sql-varka.md` verification block, `figures/data/verification-by-type.tsv` |
| Figure 1: wall, executor, rows | 2,066 / 235 ms, 8.8x, 11x, 78,542,650 | same (2008 / 182 ms executor, 11.0x) | `bench/benchmarks/CountSurface-{spark-4.3.0,varka}-jdk25-zen3-results.txt` |
| Figure 1 fixed share, selectivity, cache | 22.5%, 78.5%, 1.5 GiB | same | same |
| Figure 5: speedup, 16 functions, 9V45 at 512 bits and 7763 at 256 bits | 1.7 to 7.7, 2.6 to 5.3 | 1.65 to 7.73, 2.58 to 5.33 | `MathSurface-{spark-4.3.0,varka}-jdk25-{zen5,zen3-m8}-results.txt` (21 December 2026; the nine-function files of 23 November stay beside them) |
| chain medians, date and `TIME`, 512 and 256 bits | 10, 28; 9, 15 | 10.4, 27.9; 9.4, 14.6 | `DateChain-*`, `TimeChain-*` (non-zen3 and zen3 files) |
| floating casts against the row path | 5, 6, 6, 5, 3.5; 1.3, 1.1 | 5.0, 6.1, 5.6, 4.6, 3.5; 1.3, 1.1 | `VarkaFloatingCastBaselineBenchmark-jdk25-runner-epyc7763-results.txt` |

The data files of figures 70 to 74 (`unfused-by-reason.tsv`, `verification-by-type.tsv`) were
recomputed from their inputs by the scripts' own data steps in a scratch script, without
rendering, and equal the committed files; figures 70, 71 and 85 read their inputs at render time.
Figure 73's data is not in the post.

*Landed since the draft:* the floating arithmetic baselines (`VarkaFloatingArithmeticBaseline*`
and `VarkaFloatingBaseline*` at 256 and 128 bits, run 19 December) are on master. They are the
files the post's first OWED names; the post does not use them yet, and whether the arithmetic
family earns a sentence is the owner's cut.

*OWED 1 filled (20 December):* the post's floating-arithmetic sentence (5.2 and 4.8 for the `DOUBLE`
chain, 0.2X for `signum` and `dt / x` at 128 bits) reads the four files named in its sources list;
the two-lane rule for them is recorded in `VARKA-342.md`, not built (row 798a). OWED 2 (fuzz record)
stays: no committed file records a fuzz run's draw counts (`results/VARKA-386-fuzz-20261128.txt` is one
failure's reproduction, `ci/sweeps.tsv` lists sweeps, `fuzz/types.tsv` the seeds). *21 December 2026:* that file was recorded again by run 50582106559 (row 798), where both
rows decline at 128 bits and read 1.0X; the post's sentence and its source now say so (found by
the review of #2303).

*What this branch still owes before publication (found in the review of 19 December).* The
committed SVGs of figures 70, 72 and 74 were drawn from older census numbers (fig70 reads 653 of
877, `DECIMAL` 8 of 66; fig72 reads 1045 rows) and must be rendered again; `fig84-pi-count.svg` and
`fig85-math-vs-stock.svg`, which the post embeds, are not committed at all. Rendering needs
fontTools, absent here, so none was drawn. Figures 73 and 74 are not in the post (it draws 84, 70,
71, 72, 85): keep or cut them at the owner's edit. The post's remaining `[OWED]` marks (the final
counts, the fuzz record, a `MathSurface` rerun with `exp`, the haversine address, the pointers)
are for the owner's edit.

*21 December 2026, after the owner's edit.* The owner read the rendered draft (#2303) and
approved its text, cut figures 73 and 74 (sections 5 and 6 above), and asked that the EPYC 7763
be named as having no AVX-512. Figures 70 to 72, 84 and 85 are committed and rendered. Figure 5
was redrawn from the math-surface runs of 21 December: sixteen functions, `exp`, `expm1` and the
logarithms included, on the EPYC 9V45 at 512 bits (run 50774736485) and the EPYC 7763 at 256 bits
(run 50766111216); the old 128-bit half was dropped. Both runs exceed the 5% fixed-share bound on
some Varka rows (up to 13.1% on the 9V45), which the post states. Still owed: the census freeze's
final counts, after #2292 and #2295.

*The pointers (step 6).* Read on 20 December 2026. Goldberg's six hold: they are headings of
the Sun Studio 11 *Numerical Computation Guide*'s reprint
(docs.oracle.com/cd/E19422-01/819-3693/ncg_goldberg.html, fetched and searched for each heading):
D.3.2 Relative Error and Ulps, D.3.5 Exactly Rounded Operations, D.4.1.4 Operations, D.4.3 NaNs,
D.5.2 Languages and Compilers, D.7 Summary. Oracle's other copies of the appendix (816-2464,
806-3568) carry no section numbers, so the post names this edition and its address. The
Handbook's two are not cited: the second edition's front matter (ISBN 978-3-319-76526-6, the
publisher's sample PDF, contents pages v and vi) has 4.2 Exact Operations but no 2.6.1 (its 2.6,
Lost and Preserved Properties of Real Arithmetic, has no subsection), so 2.11's numbers are
likely the first edition's (2010), whose contents could not be read here. The post keeps an
owed mark for the owner (section 10).

## 10. Questions for the owner

1. *Answered 19 December 2026 by the owner: the share alone, as recommended.* **The headline: the census share alone, or with a per-type benchmark** (`m8/PLAN.md` section 7
   question 1, left to the owner). Recommended: the share alone, the runners' committed per-type
   baseline files linked from the closing section. The post's claim is coverage and how it is
   known (2.11: "built from the census rather than from a benchmark"), a benchmark half would need
   fresh runner dispatches at the close that only the owner starts, and the committed baselines
   are before-and-after files whose sections decline as often as they fuse. The plan is written on
   this answer; the other adds one section, one figure from those files and about 300 words.
2. *Answered 19 December 2026 by the owner: `one-engine-every-number`, as recommended.* **The address** `one-engine-every-number`. Recommended as the title's words; the owner has named
   the earlier addresses by their titles.

## 11. Done when

The post is published with the census share per type and family and the proofs behind it - the
sweeps, the SMT proofs, the sampled arms and the fuzzers, each declined case named - every number
from a committed file, every item of section 6 delivered, and row 355 records its address.

*22 December 2026, the owner's word:* the post's "How these were measured" is cut to one paragraph
that links to `results/VARKA-355-post-measurements.md`, which holds the section's former text with
each file and run linked, as the haversine post's `results/VARKA-782-haversine-post-measurements.md`
does.

*22 December 2026, the owner's choice of two new figures (from five proposed, the advisor's
pushback being swaps over additions):* the cast matrix as a 13 by 13 grid (`fig93.py`, Figure 4)
replaces the bar of `fig71.py`, and a diagram of the decimal lane pair (`fig94.py`, Figure 3) is
new; Figures 4 and 5 of the draft become 5 and 6. The grid's script asserts its cells against
`dev/varka_census.py --summary` (62, 32 and 12 by proof; 80 fused, 14 of them in some forms).
