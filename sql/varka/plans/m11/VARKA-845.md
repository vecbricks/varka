# VARKA-845: The baseline of milestone 11, and the gate's corpora and harness

*Planned on 28 December 2026. The plan stands alone: a builder needs this file and the repository's
`AGENTS.md` files. Row S of `PLAN.md`; its gate is that plan's section 4. The code was read at
`3e7f493d8c8`, and no JVM was started for this plan. Milestones 9 and 10 change the code before this
row starts, so each build sheet begins by checking its premises again. Changed on 1 January 2027:
the owner judges the gate's gain at 512 bits (`PLAN.md`, question 8), so 845c measures three widths
on two machines.*

Three parts. **845a** measures what compiling costs today and commits it; row 827 (the node table)
waits for it. **845b** makes the lists of kernels that the gate will compare. **845c** builds the
harness that times them, and measures how far two runs of the *same* kernel lie apart. Both run
beside rows 828, 829 and 836.

## 1. Where this came from

Milestone 11 first moves the compiler from Java records to a table of nodes, then puts an e-graph on
it, then asks at a gate whether to go on. Two questions need numbers taken before any of it:

- What did moving to the table cost? The gate compares two kernels at one commit, both compiled from
  the table, so it cannot see that. Only a baseline from before row 827 can.
- How large must a slowdown be before it means anything? N2 of the gate allows no shape to be slower
  than a limit `t`. `t` comes from timing today's kernels against themselves (an A/A run).

`PLAN.md` 2.4 holds the only numbers there are: one laptop, September and October 2026, and nothing
on memory.

## 2. The admission check, done

Read from the tree; nothing here was measured for this plan.

1. **Two benchmarks already time the warm compile, split where we need it**
   (`VarkaCompileBenchmark.java:146`, `VarkaEmissionBenchmark.java:143` and `:162`, both in
   `sql/catalyst/src/test/java/org/apache/spark/sql/`). `VarkaCompileBenchmark` (catalyst) times
   expression to IR for four projections and four predicates, 200 calls an iteration.
   `VarkaEmissionBenchmark` (catalyst) times IR to bytes, and IR to a defined class, for seven
   shapes and a ladder of 25 to 400 outputs.
2. **No committed file has them on the runner.** Under `sql/catalyst/benchmarks` both classes have
   laptop files only (Ryzen AI 9 HX PRO 370, by their `-provenance.txt` files); under
   `sql/core/benchmarks` so has `VarkaColdPathBenchmark`. Of this family only
   `VarkaColdStartBenchmark` has runner files
   (`VarkaColdStartBenchmark-jdk25-runner-7763-m7-results.txt`).
3. **`VarkaColdPathBenchmark` does not time a kernel's compile.** Its first runs of Varka are the
   case "Varka to rows, no kernel", in which the emission is made to fail on purpose
   (`VarkaColdPathBenchmark.java:355`, `VarkaColdPath.java:92`). The row path is what it was written
   to time. N4 of the gate asks for the first run of a query "for each size of
   `VarkaColdPathBenchmark`", and no benchmark times that: the class is also not a fresh JVM, since
   all sizes run in one.
4. **Bytes allocated are easy to read.** `VarkaAllocationSampler.allocatedBytes()` (`:108`) gives
   the bytes the current thread has allocated so far; several benchmarks take a difference around a
   call and print it with `note(...)` of `VarkaBenchmarkBase`.
5. **K1 is a count of entries.** `emit_cost_audit.json`, "grouping", lists its 2,259 by family:
   2,000 fuzz; 200 wide; 9 ladders; 8 of mixed and interleaved families; 42 near and past the
   driver's ceiling. K2, all but the fuzz, is 259. They are made by `VarkaEmitCostCorpus` and
   `VarkaGroupingBound.interleaved()`, as `VarkaEmitCostAuditSuite` puts them together (`:39`). All
   2,259 emit under the default options: the audit counts no decline, the shapes past the ceiling
   included.
6. **K3** is the 1,099 rows of `coverage.json`. `VarkaEmittedBytesSuite` (`coverageOf`, `:202`)
   turns each into IR. Row 827 moves that code to `VarkaCoverageRows`, the test object that already
   reads the table's columns and rows.
7. **K4 has no source yet.** `dev/varka_tpc_census.sh` measures the size of *Spark's* generated
   methods over the TPC queries and says nothing about what Varka fuses. The texts are in
   `sql/core/src/test/resources/tpcds` and `sql/core/src/test/resources/tpch`; `TPCDSBase` and
   `TPCHBase` create the empty tables. So collecting K4 is new code in 845b.
8. **The pair mode of `benchmark.yml` cannot do N2's A/A.** It ignores `extra-java-options`, so it
   has no 128-bit run, and it compares two builds. N2 wants two classes made from the same bytes, in
   turn in one JVM. So the A/A is a benchmark class of its own, dispatched once per width and run.
9. **A kernel can decline.** Data that overflows an int makes the kernel return a status at once,
   and the time then says nothing. The harness must check the status of every drive.
10. **There is a tool for a batch, and it is not enough.** `VarkaKernelChecks.prepared` and
    `preparedLong` (`:724`, `:730`) build a batch's buffers once and give a call to repeat. They
    cover int, long and mixed kernels and decimals of up to 18 digits. A 128-bit decimal has only
    `DecimalSlotLane` (`:1136`), which refuses kernels that also hold int values and those that
    store a 128-bit result: most of the TPC queries. Storing narrow columns is `StoredNarrowLane`
    (`:1511`), for int-lane kernels. The lanes exist to check answers, which the harness does not
    need, and lifting these refusals would be more code than filling buffers. The parts that say how
    a column is stored are free to use: `columnLanes` (`:1695`), `bitColumns` (`:1666`),
    `decimalColumns` (`:477`), `holdsWideValue` (`:500`), `width` (`:1690`).
11. **A pair run keeps the notes.** `VarkaBenchmarkBase.note` (`:136`) writes to the results file;
    `dev/varka_bench_pair.sh` copies that file for each side and round, and the workflow uploads
    them as the artifact `benchmark-pair-<class>`. Only the pass or fail verdict leaves the notes
    out.

## 3. The design

### 3.1 845a: compile time and memory, before the table

Additions to two benchmark classes, and one small new class.

**`VarkaCompileBenchmark`**: after its section, for each shape, a line made with `note`: `allocated:
<title>: <n> bytes a call`. `<n>` is the difference of `allocatedBytes()` around 200 calls, divided
by 200, taken after the timed cases so that the code is compiled. The median of 5 such differences.

**`VarkaEmissionBenchmark`**: the same line for the seven shapes of "bytes only", and for the wide
ladder at 100 outputs with the default options.

**A cold section in `VarkaCompileBenchmark`**, "the first compile of a JVM". For two shapes, the
calendar projection and the wide projection of 60 outputs, it starts 10 child JVMs one after
another. Each child compiles its shape once and prints five numbers: ns for expression to IR, IR to
bytes, and bytes to a defined class, and the bytes allocated by the first two. The section prints
the median, least and greatest of each with `note`. The child is a nested class
`VarkaCompileBenchmark.ColdCompile` with a `main`. It is started as `IntrinsicProbe` is in
`VarkaDecimalRemainderSpikeBenchmark` (`intrinsicRefusals`): a `ProcessBuilder` with this JVM's own
arguments but its agents, and its class path. A dry run starts one child a shape and prints that it
worked.

This is the number that matters for jegg's 8.7 ms cold (`PLAN.md` 2.4), and no benchmark has it.

**`VarkaFirstRunBenchmark`** (sql/core test tree, extends `VarkaSqlBenchmarkBase`), new: the first
run of a query in a fresh JVM, its kernel compiled in the run. It is a class of its own because
`VarkaColdPathBenchmark` is long already, and one run of a class may take about 50 minutes in a pair
of three rounds, and about 30 in one of five, or the job passes its six hours. For each size of
`VarkaSizeLadder.RUNGS` it has two cases, vanilla Spark and Varka, 5 iterations each, no warm-up. An
iteration starts one child JVM and times it from start to end: that is the row of the table. The
child, a nested class `FirstRun` with a `main`, makes one session
(`VarkaArrowSessions.createSession`, `local[1]`, warm-up off), caches the dates, and times one
`VarkaColdPath.toRows(session, VarkaColdPath.query(n, VarkaColdPath.STEADY))`. It checks from the
node's metrics that a kernel served the batches (`numVarkaBatches` over 0, `numWarmupBatches` 0) and
prints the milliseconds. The class writes the median, least and greatest of these with `note`; **N4
reads the notes**, since the row also has the JVM's start. Children are started as in
`VarkaWarmupDirectiveBenchmark.child` (`:102`). A dry run starts one child.

### 3.2 845a: what the baseline is for

**It is a record, not the judge.** Rows 832 and 833 come months later. By then the runner's image,
the JDK's update and the machine that is drawn have changed too, and a comparison of two files could
not tell these from our change. So the comparison is made again when it is needed: rows 832 and 833
run **both commits in one job**, on whatever CPU is drawn:

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f create-commit=false -f pair=true -f base=<the 845a commit> -f rounds=5 -f threshold=5 \
      -f class=VarkaCompileBenchmark

and the same for `VarkaEmissionBenchmark` and `VarkaFirstRunBenchmark`. `<the 845a commit>` is the
merge commit of this part's pull request, whose number is in section 9: `gh pr view <number> -R
vecbricks/varka --json mergeCommit`. It has the notes and the new class, so both sides print the
same. A class whose run takes over 30 minutes gets `rounds=3`. The table compares the timed cases.
The notes (bytes allocated, the cold children) are read from the artifact, all rounds of both sides
from one machine (2.11), so no second dispatch is needed for them.

**The noise** is an A/A pair (`base=HEAD`) of each of the three classes, here and again by 832 and
833 on their own commit. A case or a note is slower only if it is slower by more than 3% and by more
than the widest change of its A/A.

Rows 828 to 830 compare with their own merge base in the same way.

### 3.3 845b: the corpora

**One file, `sql/varka/egraph/corpora.tsv`**, made by a suite and compared byte for byte, like
`emitted_bytes.json`. One line an entry:

| column | what |
| :--- | :--- |
| `corpus` | `K1`, `K3` or `K4` |
| `id` | family and index; the SQL text of the row; the key of `queries.tsv`, with spaces |
| `shape` | the shape hash (`VarkaShapeCache.shapeHash`) with the default options |
| `rows` | distinct nodes of the shape as compiled, before `VarkaDecimalLowering`; its table rows |
| `outputs`, `inputs`, `literals` | counts |

`rows` is what the row cap of `PLAN.md` 3.3 is about: the kernel as the compiler built it. It is
counted by interning the outputs together (`VarkaVectorIR.Interner`, or its successor after row 828)
and counting objects. K2 is not a column: it is the K1 lines whose family does not start with
`fuzz`.

A line's key is its first two columns. The file has a header line and no other comment. The suite
prints a summary, which goes into section 9 and not into the file: for each corpus the entries, the
distinct shapes, the entries of at most 250 rows, and how many K3 and K4 shapes are also in K1.
**The rule of the gate**: if fewer than 52 K2 entries are at or under 250 rows, the gate cannot
reach N6, and the lead asks the owner before row 846 opens (`PLAN.md` 4).

**K4's source** is a second file, `sql/varka/egraph/queries.tsv`: query, operator and kernel number
(its key: a projection may have several kernels), kind, columns, the values of the int and of the
long literals, the IR as text (`VarkaReproduction`'s one-line form, which `VarkaCanonicalIr` reads
back) and `exact`. `columns` gives each input's Spark type and, for the queries of milestone 10, its
least and greatest value, taken from row 813's generators. **The text leaves some fields out**:
`ConstDivide.dividendBound`, `CondValue.lane`, `BoundedDivide`'s multiplier and shift. So the suite
reads each line back at once and writes `exact` as `yes` when the result equals the compiled kernel
and `no` when it does not. The gate times a `no` line too, since both arms start from the same IR,
but it is not the kernel the query runs: the suite prints how many there are, and the gate's result
marks them. It is made in `sql/core`, where the queries can be planned, and read in catalyst by the
first suite and by the harness. The suite `VarkaEGraphQueriesSuite`, in Scala since it mixes in
`TPCDSBase`:

- plans each query of TPC-DS, of TPC-H and of milestone 10's list with adaptive execution off, over
  empty tables. Nothing is run. Milestone 10's six queries are read from where its row 813 keeps
  them;
- walks the optimized physical plan, subqueries included, as `VarkaTpcCodegenCensusSuite` does. For
  each `ProjectExec` it calls `VarkaExpressionCompiler.compilePartial` on the list and its child's
  output, for each `FilterExec` `explainAndCompilePredicate`. This does not depend on where Varka's
  planner rule fires, so a table of any format counts;
- for milestone 10's aggregate it compiles the projection that the aggregate's node holds (row 815);
- writes one line for each kernel that fused.

Both suites write on `VARKA_EGRAPH_REGEN=true` and compare otherwise. **The queries suite runs
first**, since the corpora suite reads `queries.tsv`: `dev/varka_egraph_corpora.sh` runs
`sql/testOnly *VarkaEGraphQueriesSuite`, waits for it, and then runs `catalyst/testOnly
*VarkaEGraphCorporaSuite`. `dev/varka_regen_generated.sh` keeps the same order when either file is
owed.

### 3.4 845c: the harness and the A/A run

**`VarkaEGraphGateBenchmark`** (catalyst test tree, extends `VarkaBenchmarkBase`). It times pairs of
kernels. Today a pair is one set of bytes defined as two classes; at the gate it is today's kernel
and the graph's. The two arms are made by one method, `arms(Entry)`. Row 846 changes it, and the
draw, which then leaves out equal bytes; it also credits every entry of a shape and can time a given
list.

*Which entries.* An entry that the emitter declines for one of the arms is listed under "not timed:
declined by the emitter", with the reason. The gate's rule: at most 300, K2 and K4 first, the rest
drawn from the others with `new Random(845)`. K2 and K4 come in file order. If they are more than
300 together, K4 is taken whole and K2 is drawn. An entry whose shape hash was already taken is
skipped.

*Data and literals*: `VarkaGateBatch`, a new test class in the package `varka`. It fills buffers and
compares nothing. `VarkaGateBatch.of(arena, kernel, entry, seed)` gives an `IntSupplier` that runs
the kernel once and returns its status, as `VarkaKernelChecks.prepared` does (2.10). 1,024 rows, a
batch repeated to about 1 ms of work, one value in eight null.

| column, as the roots read it | stored | value |
| :--- | :--- | :--- |
| `bitColumns` | a bit a row | random |
| `columnLanes`: BYTE, SHORT | 1 or 2 bytes | [1, 100] |
| INT, LONG | 4 or 8 bytes | [1, 1000] |
| FLOAT, DOUBLE | 4 or 8 bytes, the value's bits | [1, 1000), with a fraction |
| `decimalColumns`, of precision `p` | 16 bytes, by `DecimalWords.of` | see below |

A decimal is unscaled in [1, 10^min(p - 1, 6)]. For `p` over 20 every second row goes up to 10^20,
so that the high word is used. Where `columns` of `queries.tsv` gives a least and a greatest value,
these are used.

- **Literals.** K3 and K4 take the real ones: `CompiledVarkaProjection.literals()` and
  `longLiterals()`, which `VarkaCoverageRows.shapes` returns with the IR and `queries.tsv` holds. A
  rescale's power of ten is a literal, so drawn values would make decimal kernels decline. K1 has
  none: each `LiteralSlot` gets a value of [1, 12] in the table of its lane, 32 bits or less in the
  int one and 64 in the long one, as a number or as the bits of one.
- **Outputs.** A condition: only its bitmap. `BoolOutput`: two bitmaps of whole words.
  `WidenDecimal` and `InterleaveDecimal`: 16 bytes a row. Any other: `width` of its lane.
- **The call.** The `run` with both literal tables if `holdsWideValue`, else the one with the int
  table, as `VarkaKernelChecks` chooses; scratch from `VarkaEmitterTestSupport.scratch`. A kernel
  that reads a zone gets its arguments from `VarkaBatchArgs.layout` and `argsLength`, with an offset
  of zero.

A kernel that returns a status other than 0 is driven again with no nulls and all values 1; if it
still declines it is not timed, and is listed under "not timed: declines". The gate reads that list
with its result: such shapes are compared by bytes and answers only. **If more than one in ten
entries of K3 or K4 decline, the data is wrong, not the kernel**: the reasons
(`VarkaFusedKernel.STATUS_*`) are looked at before anything is timed.

*One entry.* Settle each arm (`VarkaEmitterTestSupport.Settle`, bounds of at least 8 drives, 0.3, 20
s), then 15 rounds of A, B, A, B, each about 1 ms. The entry's value is the median over rounds of
B's time divided by A's. An arm that does not settle is timed all the same and flagged.

*Output.* One line an entry through `note`, tab-separated: `gate`, corpus, id, shape, width, `A
ns/row`, `B ns/row`, `B/A`, `settled`. The class is not a new framework: it uses `section`, `note`,
`defineKernel` and `Settle`, which exist. (The scripts are not named `varka_gate_*`, since
`dev/varka_gate.sh` is the local test gate, another thing.)

*Three widths, two runs.* Six dispatches. 256 bits is the EPYC 7763's default; 128 bits is
`-XX:MaxVectorSize=16` there; 512 bits is the EPYC 9V45's default. **This run fixes the class for
512 bits**: if no 9V45 comes, the rule of `PLAN.md` 4 names another, and rows 842, 844 and 846 take
the class that section 9 of this file names. The second run of a width is stored beside the first as
`-2-`, the form the directory already uses.

*Time.* Not measured. The worst case is 300 entries, 2 arms and 20 s: 3 h 20 min, under the job's
limit of 355 minutes (`benchmark.yml`). The first dispatch runs with 40 entries
(`-Dvarka.egraph.entries=40`) to see what one costs. If 300 would take over 5 hours, the settle
bound is 10 s; no other knob is turned.

**`t`** is computed by `dev/varka_egraph_gate_t.py <run1> <run2>`, for each width: for each entry
the smaller of its two `B/A`, the largest of these over the entries, less one, and 3% if that is
less. It prints `t`, the five worst entries, and how many entries are over 3%, 5% and 10% in both
runs. **There are three numbers, one a width**, written into `PLAN.md` 4 by the same pull request.
One number for all would let the noise of one machine decide on another: the 9V45 is not the 7763.
The script refuses two runs of different CPU classes.

*If `t` comes out over 10%*, N2 says little. Then the five worst entries are looked at: if they are
unsettled or have under 1 ns a row, they are timed for 10 ms a round instead of 1, once. If `t` is
still over 10%, the report says so and the lead asks the owner. It is not lowered by hand.

### 3.5 What is deliberately unchanged

No class under `src/main`. The rules of the gate (row 846). `VarkaColdStartBenchmark`, which times a
warm-up beside the query. The machines that the gate does not name.

## 4. Files

| file | part | what |
|---|---|---|
| `VarkaCompileBenchmark.java`, `VarkaEmissionBenchmark.java` | a | memory notes; the cold section |
| `VarkaFirstRunBenchmark.java` (sql/core test, new) | a | the first run of a JVM, with a kernel |
| results under `sql/catalyst/benchmarks`, `sql/core/benchmarks` | a | the record, by CPU class |
| `VarkaEGraphQueriesSuite.scala` (sql/core test, new) | b | K4's source |
| `VarkaEGraphCorpora.java` and its suite (catalyst test, new) | b | K1, K3, K4 as entries |
| `dev/varka_egraph_corpora.sh` (new) | b | the two suites, in order |
| `sql/varka/egraph/corpora.tsv`, `queries.tsv` (new) | b | generated |
| `VarkaGateBatch.java` and its suite (catalyst test, new) | c | data, literals, buffers |
| `VarkaEGraphGateBenchmark.java` (catalyst test, new) | c | the harness |
| `dev/varka_egraph_gate_t.py` (new) | c | `t` |

Hand-kept lists, for both `.tsv` files, in 845b:

- `sql/varka/.gitattributes`: `merge=varka-generated`, from which `varka_generated_merge.py --list`
  reads, and which keeps the files out of the counted lines;
- `TSV_KEYS` in `dev/varka_generated_merge.py`: `"corpora.tsv": 2`, `"queries.tsv": 3`. The merge
  looks the name up there and fails without it. It also cannot merge a file with `#` lines among its
  rows;
- `FEEDERS` in the same file, since both are computed from the compiler: `sql/catalyst/src/main` and
  the suites that make them, `VarkaEGraphQueriesSuite` under `sql/core/src/test` included;
- `dev/varka_regen_generated.sh`: a step each, the queries first.

`dev/.rat-excludes` has `.*\.tsv` already. No emit option, no config.

## 5. Tests, and what each is for

- `VarkaEGraphCorporaSuite`, "the corpora are what is committed": fails when a corpus moves without
  the file. "K1 has the audit's families": its counts by family are those of `emit_cost_audit.json`.
- The same, "every K4 line reads back to its shape hash": the text form lost nothing that the hash
  sees.
- `VarkaEGraphQueriesSuite`, "what fuses of the queries is what is committed". A second test plants
  a query with no fusing expression and expects no line.
- `dev/varka_egraph_gate_t.py --self-test`: two small files where the largest slowdown of run 1 is
  not in run 2; the answer is the smaller of the two, and 3% where all are under it.
- `VarkaGateBatchSuite` (c): one kernel a column type, 128-bit decimals in and out, an int beside a
  decimal, a narrow column and a boolean output included. Each returns status 0, and one
  hand-computed row of each is right. It fails when a column is stored at the wrong width.
- `python3 dev/varka_generated_merge.py --self-test`, with a new case: a merge of two `corpora.tsv`
  that each add a row (b).
- A dry run of each benchmark class (`-Dvarka.bench.dryRun=true`): each case builds and each child
  JVM answers.

## 6. The measurement

845a, once each for `VarkaCompileBenchmark`, `VarkaEmissionBenchmark` and `VarkaFirstRunBenchmark`,
on the EPYC 7763, for the record:

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=<class>

and once each as an A/A pair, on any CPU:

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f create-commit=false -f pair=true -f base=HEAD -f rounds=5 -f class=<class>

845c, twice at each width. On the EPYC 7763: the first command with `-f
class=VarkaEGraphGateBenchmark`, and the same with `-f extra-java-options=-XX:MaxVectorSize=16`. At
512 bits: the first of these with `-f expected-cpu="AMD EPYC 9V45"`. Each is dispatched once; the
workflow sends it again when it draws another CPU.

Compile time does not depend on the vector width, so 845a runs at the default width only.

### 6.1 Predictions, registered before the run

1. The A/A pair of the compile benchmark shows under 5% in every case. The laptop's pair of one
   commit (`VarkaCompileBenchmark-jdk25-aa-pair-results.txt`) shows a few percent.
2. The first compile of a JVM takes over 50 times the warm one for the calendar projection: class
   loading and the interpreter, not work.
3. At least 52 entries of K2 are within 250 rows. The 200 wide ones are the doubt: they have about
   90 and 60 loop methods each (`emit_cost_audit.json`), and many may be past the cap.
4. `t` is between 3% and 10% at 256 bits, and less at 128.
5. *Added on 1 January 2027.* `t` at 512 bits on the 9V45 is between 3% and 10% too, and no more
   than at 256 bits on the 7763.

## 7. Risks

1. **The memory number counts the harness.** The difference is taken around the calls alone, and a
   second difference around an empty loop is printed with it; it must be under 1% of the smallest
   shape's.
2. **A first run is one sample a JVM.** Five a size is few. If the notes of the A/A pair differ by
   over 5% at a size, half of N4's allowance, the count goes to 15 before the part merges.
3. **A draw of K2 that a later corpus change moves.** The timed list is part of the result file, so
   the gate times the same shapes by hash.
4. **845a taken too late.** Row 827 may not merge before 845a's results are on master; its first
   step checks that.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 845a | the baseline | about 420 | milestones 9 and 10 closed | nothing of this milestone |
| 845b | corpora | about 640 | 845a, 827e, milestone 10's row 813 | 828, 829, 836 |
| 845c | batches, harness, `t` | about 720 | 845b | 828 to 830, 836 |

Owner's questions of `PLAN.md`: question 1 (what "compile time" means) decides N4 and N5, and 845a
measures cold, warm and memory whatever the answer. Question 8 decides the widths and machines of
845c. The others change nothing here.

### 8.1 Part 845a, the build sheet

- **Title:** `[VARKA-845] Measure what compiling a kernel costs before the node table`
- **Branch:** `varka-845a-compile-baseline`, from master. **Builder:** Sonnet-class.
- **Size:** compile benchmark 150, emission 30, first run 200, plan and row 40.

**B0, premises.** Structure (any other answer: stop and report):

1. `git grep -c 'String childClassPath' -- '*VarkaWarmupDirectiveBenchmark.java'` prints 1.
2. `git grep -c 'static void toRows' -- '*VarkaColdPath.java'` prints 1.
3. `git grep -c 'static long allocatedBytes' -- '*VarkaAllocationSampler.java'` prints 1.
4. `git ls-files 'sql/varka/plans/m11/rows/827.md'` exists and still says **Filed**: the table has
   not started.

Steps:

1. the notes and the cold section (3.1).
2. `VarkaFirstRunBenchmark`.
3. A dry run of each class in CI.
4. The dispatches of 6.
5. Commit the results with `dev/varka_bench_sections.py place`'s names, and the pair's summaries
   beside them. 6. Section 9: the number of this pull request, from which 832 and 833 find their
   `base`; one table a class, the widest change of each A/A; `PLAN.md` 2.4 gets the runner's numbers
   beside the laptop's, and predictions 1 and 2 are scored.

### 8.2 Part 845b, the build sheet

- **Title:** `[VARKA-845] List the kernels that the e-graph's gate will compare`
- **Branch:** `varka-845b-gate-corpora`, from master after 845a and 827e merged. **Builder:**
  Sonnet-class.
- **Size:** queries suite 220, corpora and suite 300, script and lists 80, plan 40.

**B0.** Structure:

1. `git grep -c 'List<Shape> pastCeiling' -- '*VarkaEmitCostCorpus.java'` prints 1.
2. `git grep -c 'def shapes' -- '*VarkaCoverageRows.scala'` prints 1 (row 827e).
3. Milestone 10's row 813 names where its query texts and its generators' ranges are.

Counts that will have moved, to be read again and written into 2.5 and 2.6: the sum of `"shapes"`
under `"grouping"` of `emit_cost_audit.json`, and the rows of `coverage.json`.

Steps:

1. The queries suite and `queries.tsv`.
2. The corpora, their suite and `corpora.tsv`.
3. The script, and the lists of section 4.
4. Read the summary; apply the rule of 52; section 9, prediction 3 scored.

### 8.3 Part 845c, the build sheet

- **Title:** `[VARKA-845] Find how much the time of an unchanged kernel can wander`
- **Branch:** `varka-845c-gate-harness`, from master after 845b merged. **Builder:** Opus-class.
- **Size:** batches 220, their suite 110, harness 260, `t` 90, plan 40.

**B0.** `git grep -c 'record Settle' -- '*VarkaEmitterTestSupport.java'` prints 1, and `git grep -c
'static VarkaVectorIR.LaneType\[\] columnLanes' -- '*VarkaKernelChecks.java'` prints 1.

Steps:

1. `VarkaGateBatch` and its suite.
2. The harness and `dev/varka_egraph_gate_t.py`.
3. A first dispatch with 40 entries, then the six of section 6.
4. The three `t` into `PLAN.md` 4 and section 9 with the CPU class of each; predictions 4 and 5
   scored.

## 9. Outcome

Not started.
