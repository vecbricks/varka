# VARKA-880: One example through all levels

*Planned on 1 January 2027. Code was read at `d900de4e1a4`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.* `TC` is
`sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka`, and `EM` is
the folder of the same path under `src/main`. `BOOK` is `sql/varka/book`, a new folder. "The JDK's
source" is OpenJDK 25's HotSpot.

## 1. Where this came from

Row A of `PLAN.md`. The levels are its 2.1, the links up its 2.3, what a listing says its 2.4, the
steps its 2.5 and the pictures its 2.7. The owner answered on 1 January 2027 that this row may
start when milestone 9 closes, as a trial of one page (`PLAN.md` section 5, question 1).

The row answers three questions before anything is built on them:

1. How many instructions of a hot loop can be led back to an IR node? G2 needs the number.
2. Does the format work: one page, seven levels, the steps and the marks?
3. Does the owner like the visual language? All later figures use it.

**Done when** each form of `hour(t)`, from the SQL to the assembly on three hosts, is on one page
whose steps work without scripts too; the share is measured and written into G2; and the owner has
approved the visual language.

## 2. The admission check, done

1. **The line number of an instruction is already its node.** The emitter calls `cb.lineNumber`
   before the instructions of each node (`EM/VarkaVectorWalk.java:129`), and the class carries the
   table from line to node (`EM/VarkaDebugInfo.java`, `lineMap`). HotSpot prints method, bytecode
   index and line beside an instruction, such as `...loopDense0@558 (line 27)`. So no new map is
   needed between the assembly and the IR. Beside one instruction HotSpot prints **every inlined
   scope, innermost first** (`code/nmethod.cpp`, "Print all scopes"). A vector instruction comes
   from a method of `jdk.incubator.vector` that C2 inlined, so its first lines name that method,
   and the line of `loopDense0` comes last. Only that one is a node's number.
2. **Today's listings carry almost no positions, and a flag is the reason.** C2 records positions
   only at safepoints and calls, unless `DebugNonSafepoints` is on. It is a diagnostic flag, off by
   default (`runtime/globals.hpp:996`). `-XX:+PrintAssembly` turns it on
   (`runtime/arguments.cpp:3836`); `-XX:CompileCommand=print`, which `dev/varka_emit.sh --asm`
   uses, does not. In old scratch listings of other kernels on the laptop, no vector instruction
   had a position. That shows how it works and is no result: their flags were not written down. So
   **2.3's "not checked" has a first answer: without the flag the share is about zero.**
3. **What a position covers.** With the flag on, C2 joins neighbours that have one position and
   records it at the *last* of them (`opto/output.cpp`, `NonSafepointEmitter::observe_instruction`,
   "Stretch it up here"). HotSpot's own lookup takes "the first PcDesc at or after the given pc"
   (`code/nmethod.hpp:885`). An instruction for which C2 kept no note is skipped there, so it gets
   its neighbour's position by that rule, and can be wrong. 3.2 deals with it.
4. **The tool exists, but for the flag.** `dev/varka_emit.sh --asm` runs the kernel hot, keeps the
   whole listing in `target/varka-emit/asm-*.log`, and already passes
   `-XX:+UnlockDiagnosticVMOptions`; `--jvm-arg=-XX:+DebugNonSafepoints` can be added today. It
   prints counts of mnemonics only. Three limits matter here. It prints `loopDense0` alone
   (`:207`), which a batch with nulls may never enter: at 16 lanes `loopMasked0` differs from it in
   15 of the 21 rows of the deep set (`emitted_bytes.json`). With `--asm` the log holds sbt's
   output, the report and its line map among it (`:213` to `:221`), mixed with HotSpot's listing;
   the script filters the report out of it to stdout, and javap's listing goes to stdout alone. So
   the three are not apart in files. And its rows are made without regard to the domain: an INT
   column holds 18,000 and up (`VarkaEmitDump.runHot`), so the month of `make_date(2021, i, 1)` is
   never valid.
5. **The dump does not emit what a session runs on every host.** It starts from
   `VarkaEmitOptions.DEFAULTS` (`VarkaEmitDump.java:180`), which knows no level of `UseAVX`. A
   session asks the host (`VarkaSessionEmit.USE_AVX_FROM_HOST`): an AVX2 host with vectors of 256
   bits gets level 2, and then a long division takes another form, and `sin` and `cos` stay calls
   (`VarkaMathCompiler.intelSinCosPays`); an AVX-512 or Arm host gets level 3. And `sin` is a port
   in IR only on x86 with JDK 25 and a probe that agrees (`VarkaMathPort.java:2436`). So today's
   `--asm` on an AVX2 machine shows a `hour(t)` that no session there runs.
6. **Hosts.** The `varka-asm` job of `.github/workflows/build_and_test.yml` builds the disassembler
   with `dev/varka_hsdis_build.sh`, for x86-64 and for Arm. `ubuntu-24.04-arm` is an Arm runner
   that `varka-canary.yml` uses. On x86 a runner's CPU is drawn by chance: an EPYC 7763 has AVX2,
   an EPYC 9V45 has AVX-512 (`dev/varka_cpu_class.py`).
7. **`WALKTHROUGH.md` is stale.** Its section 2 shows a Scala arm with `narrowed(...)`. The arm is
   Java now: `"getHoursOfTime"` at `VarkaTimeCompiler.java:1191` calls `hourOf` (`:455`), which
   builds `new NarrowLane(new ConstDivide(...))`. The IR line it prints is still what that code
   builds; its method table and its assembly were not run again.
8. **What is known of `hour(t)` is committed.** Five proved statements for `hour(t)` and
   `minute(t)` in `sql/varka/proofs/refinement.smt2`; its bytes in `emitted_bytes.json`; its
   refusals at 128 bits on x86 in `width_audit.json`; its times in
   `sql/varka/bench/benchmarks/TimeSurface-*` and `sql/catalyst/benchmarks/VarkaTimeBenchmark-*`.

**What only a run settles**: the share itself, and whether the flag changes the code. 880b.

## 3. The design

### 3.1 Three parts

880a merges the tools and the capture workflow. 880b runs the workflow, which GitHub can start by
hand only once it is on the default branch, and commits what came out. 880c makes the page from it.
The page is a trial: its format is kept by rows 881, 882 and 889, its code need not be.

### 3.2 Reading marks out of a listing

`dev/varka_asm_marks.py --dump <report> --class <listing of javap> --asm <log> --method <name>`
reads the three outputs of a capture, each from a file of its own, and writes one JSON file. The
line map is in the dump's report. `--method` is `loopDense0` unless given.

    { "host": {"cpu", "width_bits", "jdk", "arch"}, "commit", "command", "method": "loopDense0",
      "instructions": [ {"at": "0x1c", "text": "vdivpd ...", "line": 2, "node": "divc:...",
                         "mark": "own" | "next" | "none", "via": "LongVector.div...",
                         "vector": true, "loop": true}, ... ] }

- `at` is the offset from the method's start, never an address, so two runs can be compared.
- **Which line is the node.** Of the scopes printed at a position, take the one whose method is the
  kernel class's own method that was printed, such as `VarkaFusedDump::loopDense0`. The scopes
  before it are the JDK's and are kept as `"via"`, the innermost one's class and method. A position
  without a scope of the kernel's method counts as no position.
- **The counting rule, fixed here before any run.** `own`: the listing prints a position on this
  very instruction. `next`: it does not, and the first position after it in the same basic block is
  taken. HotSpot's lookup does the same, but does not stop at the block's end. `none`: no position
  follows in its block, or the position names a line that the line map does not have. A block ends
  at a jump, a call, a return and a jump's target.
- `loop` is true for the instructions between the target of the hot loop's backward jump and that
  jump. The hot loop is the one with the most vector instructions; of equals, the first. If no loop
  has one, there is no share (3.3).
- **A kernel may be declined**, and then there is no class and no compile. The dump says so,
  "nothing fused" or "declined by the emitter", with the reason. The file then has `"declined":
  "<the reason>"` and no instructions. Only these two lines count as a decline.
- Only the last standard C2 compile of the method is read. The rules for that are in
  `sql/varka/skills/the-jit.md`, in the part on reading a disassembly.

**The share** is, over the vector instructions of the hot loop, those with `own` or `next`. The
page of a listing says "own" and "next" apart, since `next` can be wrong.

**Is a mark right?** Some instructions can come from one node only. In `hour(t)`, a vector division
must lead to the `divc` node, and the narrowing move to the `narrow` node. `VARKA-880-pairs.tsv`
beside the results lists such pairs for each expression. It is written by hand and merged with
880a, before any run, and the tool counts how many marks agree.

### 3.3 The expressions measured

Seven rows of `coverage.json`, since one expression says little about the rest:

| expression | why it is here |
| :--- | :--- |
| `hour(t)` | a division and a narrowing |
| `date_add(d, 3)` | a guard |
| `year(d)` | a long chain of steps |
| `l + l2` | the overflow check of ANSI |
| `make_date(2021, i, 1)` | a date put together and checked |
| `hour(ltzy)` | the table of a time zone |
| `CASE WHEN l < l2 THEN l ELSE l2 END` | a choice |

`dev/varka_emit.sh` gets `--int-range LO,HI`, the values of INT columns, and the capture gives
`1,12` for `make_date(2021, i, 1)`. Without it every batch of that row is declined while it runs.
The tool refuses a log whose line "ran ... rounds" has a status other than 0: its loop was compiled
for batches that fail.

`--columns` names their columns, with the types that `coverage.json` gives: `t` is `time(6)`, `l`
and `l2` are `bigint`, `ltzy` is `timestamp`. The zone is the tool's default.

**Where there is no share.** A kernel may be declined on a host, or its hot loop may hold no vector
instruction. Arm's vectors are 128 bits wide, and `width_audit.json` shows both cases at that width
on x86: `l + l2` is declined there, and C2 refuses vector forms that `hour(t)` needs. Such a pair
of expression and host gets no share. It is listed with its reason, and it does not count as zero.

**G2's number** is the lowest share that exists, of the seven over the three hosts, rounded down to
a multiple of five, in per cent. Beside it stands how many of the 21 pairs had none. It is written
into `PLAN.md` 1.1. *If it is under 50, stop and tell the lead*: G2 is then out of reach as
written. The fallback is that a listing leads to nodes by block and not by instruction, and the
owner decides (rows 882 and 889 depend on it).

### 3.4 Does the flag change the code?

Each of the seven expressions is captured twice without the flag and twice with it, in four JVMs on
one host. Only this row asks the question; row 882 captures once. The listings are compared by
their mnemonics in order. If the two runs without the flag agree, and the two with it agree, and
the pairs differ, then the flag changes the code: the page then says so, and shows the listing
without the flag beside the marks. If runs of the same kind already differ, the difference between
the kinds counts only if it is larger.

### 3.5 The capture workflow

`.github/workflows/varka-book-capture.yml` builds the disassembler as `varka-asm` does, probes the
CPU with `dev/varka_datapath.sh --require any`, and runs the captures of 3.4 for each expression.
**One start of sbt a job**: `dev/varka_emit.sh --batch <file>` reads one line for each run, the
expression and its arguments, and gives sbt all of them in one call, as `Test/runMain` commands
with a `set Test/javaOptions` where the flags change. Each run is still a JVM of its own, since
tests are forked. It writes `<n>.dump`, `<n>.class.txt` and `<n>.asm.log` for each. `VarkaEmitDump`
exits 1 when nothing fuses, which would end sbt's list, so in a batch it gets `--decline-ok` and
exits 0. Then the job runs `dev/varka_asm_marks.py` and uploads JSON, listings and logs. It commits
nothing. Two jobs, `ubuntu-latest` and `ubuntu-24.04-arm`. It starts in two ways:

- **On a push to a branch `varka-880*` or `varka-882*`** that changes the workflow or
  `dev/varka_asm_marks.py`: then for `hour(t)` alone. The names are in the trigger (`branches:`),
  because a trigger on paths alone also starts on every branch that merges a master with a newer
  copy of the file, as the comment in `varka-regenerate.yml` warns (`:34`). This works on 880a's
  own branch, before the merge. So it shows that the workflow runs, and its log gives the real
  listing that test 1 needs.
- **By hand** (`workflow_dispatch`), inputs `expressions` and `expected-cpu`. This works only after
  880a is merged, so the three runs of section 6 belong to 880b.

The AVX2 and the AVX-512 listing come from two draws, and any CPU with AVX-512 will do for the
second; the run fails early if `expected-cpu` is given and another CPU came. An AVX2 listing from a
narrowed AVX-512 host is not taken: its registers and instructions differ.

**Every capture shows what a session on that host runs.** `TC/VarkaBookOptions.java` has three
named sets and `forHost()`, which picks one:

| name | over the defaults | why |
| :--- | :--- | :--- |
| `avx2` | `useAVX=2` | the division without converts; `sin` is a call |
| `avx512` | `useAVX=3` | `sin` is Intel's port in IR, by the default `mathPortSin=true` |
| `arm` | `useAVX=3`, `mathPortSin=false`, `mathPortCos=false` | on Arm the compiler keeps the call whatever the flag says; the flag makes the same true when the set is emitted on x86 |

`dev/varka_emit.sh --as-session` takes `forHost()`, and the capture always gives it; the head of a
listing has the name. An x86 host with AVX2 and 128-bit vectors is refused, since a session there
takes a fourth form that no page shows. A suite in `sql/core`, `VarkaBookOptionsSuite`, plants the
three hosts as `VarkaSessionEmit`'s own tests do and requires the same level.

`VarkaEmitDump` gets one more report line, `catalyst:`, the resolved tree of each entry. It is in
880a, so that every capture has it.

### 3.6 The page

Source under `sql/varka/book/`: `hour-t/forms.json` (the SQL, Spark's tree, the IR and the listing
of the class, from the capture), `hour-t/asm-<cpu class>.json` (three), `hour-t/text.md` (the
words, by hand) and `style/` (one CSS file, one script, the key's figures).
`dev/varka_book_page.py` makes one HTML file from them, into `target/varka-book/`. The HTML is not
committed.

- **The steps.** Seven sections in the order of 2.1's table, each opening with its answer in two or
  three sentences. With scripts, one shows at a time, with "down" and "up"; without them, and on
  paper, all stand below each other.
- **The marks.** Each part of a form carries the numbers of its IR nodes, as `data-node="1 2"`.
  Pointing at one, or moving to it with the keyboard, marks the same numbers in the other forms.
  For this one page the link from the IR to the SQL is written by hand in `forms.json`; row 893
  computes it.
- **The widths.** The three listings are behind three buttons, and stand below each other without
  scripts.
- **Spark's side.** The time of stock Spark and its tree. Its Java is row 893's.
- **No library, and no request to any other address.** The script is ours and under 200 lines.
- **The fonts are those of the posts, from our own site** (question 2 of section 10): Literata for
  text, Source Sans 3 for titles, JetBrains Mono for code. 3.6.1 has the files.
- **Times** are quoted with their file, host and commit. The two `TimeSurface` files named above
  have `hour(t)` for Varka and for Spark 4.2.0. If milestone 9's close left newer ones, take those.

#### 3.6.1 The fonts

**The files stand in the site's repository alone**, `vecbricks.github.io/varka/fonts/`, each WOFF2
file with its licence text beside it. They are not in this repository: it is a fork of Apache Spark,
and the ASF's list of licences says of the Open Font License "Do not include Category B licensed
works in source releases". So `dev/.rat-excludes` and the licence check stay as they are. What is
here is text: `BOOK/style/fonts.tsv`, a line for each file with its source, version, the letters it
has, its SHA-256 and its licence.

| font | source and version | licence, read there on 1 January 2027 |
| :--- | :--- | :--- |
| Literata, 400 and 600 | `googlefonts/literata`, 3.103 | SIL Open Font License 1.1; "Copyright 2017 The Literata Project Authors"; no reserved name |
| Source Sans 3, 600 and 700 | `adobe-fonts/source-sans`, 3.052R | the same licence; "Copyright 2010-2024 Adobe"; **the name "Source" is reserved** |
| JetBrains Mono, 400 | `JetBrains/JetBrainsMono`, v2.304 | the same licence; "Copyright 2020 The JetBrains Mono Project Authors"; no reserved name |

- **Only the letters that the pages need.** The released web files of these five faces are 502 KB
  together. Cut to Latin letters, as on the sheet that the owner chose from, they are 87 KB, in
  three files. That sheet counts no italics; Literata's italic, which the posts have, is one more,
  and 880c measures it. `fonts.tsv` names the signs beyond Latin that our pages use, arrows say.
- **A cut font is a changed one** by the licence's own list of questions, and a changed one may not
  carry a reserved name. So the cut file of Source Sans 3 is named `Varka Sans`, inside the file
  and in the style, and the licence text beside it says what it was made from.
- **The lead cuts them once for each version, with `fonttools`** (question 3 of section 10).
  `fonts.tsv` also names the version of `fonttools` and the command, so that the cut can be made
  again. A reader, the build and CI do not need it.
- **Until they are there, and without them, the reader's own fonts stand in**: `font-display: swap`,
  behind each name `Georgia, serif`, `system-ui, sans-serif` or `ui-monospace, monospace`. So a
  build on a reader's machine, which has no such files, looks a little different and is whole.
- **Code has no ligatures** (`font-variant-ligatures: none` on `code` and `pre`): JetBrains Mono
  draws `>=` as one sign, and a reader of SQL or Java should see the two that are typed.

### 3.7 The visual language

Five signs, each drawn once in the key: a lane, a mask, a null, a batch, a decline. Rules from
`PLAN.md` 2.7 and the house's figures: shapes are outlines, bars of a chart are solid, colour is
never the only sign, dark mode works. Palette: the one of `dev/varka_post_page.py`.

**Two candidates side by side**, on one sheet: each draws the key and the same small figure, eight
lanes of `hour(t)` with a null among them. Candidate 1 follows the posts' hand-drawn look
(`sql/varka/plans/figures/rough.py`). Candidate 2 uses plain straight lines. *Recommended:
candidate 2*, because a generator draws thousands of these, and small ones must stay readable.

**Here the builder stops** and hands the sheet to the lead. The page is finished with the candidate
that the owner picked.

### 3.8 What is deliberately unchanged

The emitter, every emitted byte and every option. `dev/varka_emit.sh --asm` without the new
arguments prints what it prints today. The public site is not touched: the lead publishes, after
the owner's word. `WALKTHROUGH.md` is corrected where it is stale and otherwise kept; row 885
decides its future. No op count changes.

## 4. Files

| file | part | what |
|---|---|---|
| `dev/varka_asm_marks.py` | a | 3.2, with `--self-test` and `--help` |
| `dev/varka_emit.sh` | a | `--marks`: with `--asm`, adds the flag and runs the tool; `--method`; `--int-range`; `--batch` |
| `.github/workflows/varka-book-capture.yml` | a | 3.5 |
| `sql/varka/plans/m13/results/VARKA-880-pairs.tsv` | a | 3.2 |
| `sql/varka/plans/m13/results/VARKA-880-*` | b | the JSON files, the listings of the class and a provenance file |
| `sql/varka/book/` | c | 3.6; `style/fonts.tsv`, 3.6.1 |
| `dev/varka_book_page.py` | c | 3.6, with `--self-test` and `--help` |
| `TC/VarkaEmitDump.java`, and the `keep` pattern of `dev/varka_emit.sh` | a | the line `catalyst:`, `--int-range`, `--decline-ok`, `--as-session` |
| `TC/VarkaBookOptions.java`; `VarkaBookOptionsSuite` (sql/core tests, Java) | a | 3.5 |
| `sql/varka/WALKTHROUGH.md` | c | section 2's code, the method table, the assembly |

Hand-kept lists: a bullet for each new tool in `sql/varka/.agents/tools.md`; `sql/varka/book/` in
`MAP.md` and among the documentation paths of `dev/sparktestsupport/modules.py`, with its test, so
that a page's change starts no Spark tests; `dev/.rat-excludes` for a data file that can hold no
licence header; the docs job of `build_and_test.yml` for the two self-tests.

## 5. Tests, and what each is for

1. `varka_asm_marks.py --self-test`, over excerpts of **real** listings, one of x86 and one of Arm,
   cut from the log of 3.5's first run on the branch, with their inlined scopes; a listing made by
   hand would repeat our idea of the format. From them: an instruction whose first scope is the
   JDK's and whose last is `loopDense0` gets the last one's line; with that last scope deleted it
   gets `none`. A run of three instructions with the position on the last gives `next`, `next`,
   `own`; a jump between ends the block and gives `none`; C1's compile and an on-stack-replacement
   compile are skipped; two compiles give the last; a line that the map lacks gives `none`. *Each
   catches a count that is too high.*
2. In the same: a listing that was printed as hex, without the disassembler, fails with its reason
   and is not counted as zero.
3. `varka_book_page.py --self-test`: an expression with `<script>` in it comes out as text; each
   `data-node` number exists in the IR of the page; **the page names no outside address but in
   links to click on, those that `text.md` names**: none in `src`, in `url(...)`, in `@import`, in
   a `link` or in the script, and a planted `fonts.googleapis.com` in the style fails; `code` has
   its ligatures off; each character of the page is among the letters of `fonts.tsv`, or the test
   names it; all seven sections are in the HTML without the script.
4. `dev/varka_quote_check.py` on `text.md` and `WALKTHROUGH.md`, for every quoted time.
5. By hand, in the pull request's text: the page in a browser with scripts off, in dark mode, by
   keyboard alone, and printed.

6. `varka_asm_marks.py` exits 1 if a file is missing or empty, if the dump lacks the line
   `catalyst:`, if the C2 compile of the method is missing, or if the run's status is not 0. So a
   capture that lost a form fails its run. A dump that records a decline passes without a class and
   a compile; a dump that merely ends early does not.

## 6. The measurement

Part 880b: the run of 3.5 by hand, three times: on a CPU with AVX2 alone, on one with AVX-512 and
on Arm. For each of the seven expressions: the share, `own` and `next` apart, the marks of 3.2's
pairs that agree, and the answer of 3.4. No time is measured.

### 6.1 Predictions, registered before the run

1. Without the flag, under 5 per cent of the hot loop's vector instructions have a position.
2. With it, the share is over 80 per cent for `hour(t)` and lowest for `year(d)`, whose steps share
   work that C2 merges.
3. Every division and every narrowing leads to its own node. The instructions that C2 adds by
   itself, such as the check after a conversion, lead to the node before or after.
4. The flag does not change the instructions.

## 7. Risks

1. *The share is high and the marks are wrong.* The pairs of 3.2 show it. If under nine of ten
   agree, count `own` alone.
2. *No CPU with AVX-512 is drawn.* Dispatch again on another day; the part merges with two hosts if
   the lead agrees, and G2's number then says which.
3. *Milestone 11 changes the IR's text.* It changes levels 5 to 7 of this page; they are captured
   again, which is one dispatch and one commit (`PLAN.md` section 3, row A). Row 882 does it.
4. *The trial's code is taken for the book's.* Rows 881 and 889 may throw it away; 3.1 says so.

## 8. Sequencing

It waits for the close of milestone 9 and for nothing else.

**Check again before you start:** (1) `getHoursOfTime` still lowers to `narrow` over `divc`: run
`git grep -n 'hourOf(' -- sql/catalyst/src/main`; (2) `dev/varka_emit.sh` still prints with
`CompileCommand=print`; (3) the JDK of the runners is still 25, or read point 3 of section 2 again
in its source; (4) rows 684 and 685 of milestone 9 may have added proofs for this kernel: cite
them.

### 8.1 Part 880a: the tools and the capture

**Title:** `[VARKA-880] Capture how SIMD instructions lead to IR nodes`
**Branch:** `varka-880a-asm-marks`, from `master`
**Size:** about 980 counted lines: tool 360, self-test and excerpts 230, workflow 130, the options and their suite 90, other 170.

1. The workflow with the flag, and the line `catalyst:`. The lead pushes the branch; the push
   starts the run for `hour(t)` on two hosts.
2. The tool and its self-test, on excerpts of that log.
3. `--marks`, the pairs of 3.2, the hand-kept lists. This is near the cap of 1,000. If the part
   passes it, `--method`, `--int-range`, `--batch` and `--as-session` with its suite go first, in a
   pull request of their own.

### 8.2 Part 880b: the measurement

**Title:** `[VARKA-880] Measure how many SIMD instructions lead to an IR node`
**Branch:** `varka-880b-asm-share`, from `master` after 880a merged
**Size:** about 100 counted lines; results are not counted.

1. The lead starts the workflow for the seven expressions until the three hosts of section 6 came.
2. The results files, section 9, G2's number in `PLAN.md`, or the stop of 3.3.

### 8.3 Part 880c: the page

**Title:** `[VARKA-880] Show hour(t) on one page, from its SQL to its instructions`
**Branch:** `varka-880c-hour-page`, from `master` after 880b merged
**Size:** about 910 counted lines: the page tool 330, CSS, fonts and script 330, text 150, the rest 100.

1. The sheet with two candidates (3.7). Stop, and wait for the owner's pick through the lead. The
   lead puts the font files and their licences into the site's repository meanwhile.
2. The page and its self-test.
3. `WALKTHROUGH.md`, the hand-kept lists, section 9.

## 9. Outcome

Not started.

## 10. Questions for the owner

1. **Which drawing style** (3.7)? Asked with the sheet, not before.
2. **May the book load fonts from Google, as the posts do?** (a) *No: the reader's own fonts.* No
   request leaves the page, and it works offline; it looks a little different from the posts.
   Recommended. (b) Yes: the same look as the posts, and each visitor's address goes to Google. (c)
   Fonts kept in our site: the same look, no request, some files with their licences to keep.
   **Answer (1 January 2027): (c).** The fonts of the posts, chosen from a sheet of four
   candidates: Literata, Source Sans 3 and JetBrains Mono, kept on our own site. 3.6.1.
3. **May the lead cut the fonts with `fonttools`?** (a) *Yes, once for each version, on the lead's
   machine.* It is open source, published on PyPI by the project of that name, and with the package
   `brotli` it writes WOFF2. Neither the build nor CI needs it. 87 KB a reader. Recommended. (b)
   No: the released files as they are, 502 KB a reader, and Source Sans 3 keeps its name.
   **Answer (1 January 2027): (a).** `fonttools` cuts the fonts to the characters that we need, and
   the cut Source Sans 3 is renamed, as its licence asks (3.6.1).
