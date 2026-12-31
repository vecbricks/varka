# VARKA-801: Compare benchmarks within a CPU class

## 1. Where this came from

Row 801 of milestone 9 (`m9/rows/801.md`), filed 21 December 2026 by the owner's answer 1(a) to the review at
milestone 8's close (`m8/PLAN.md` 14.5 item 6). It reverses the rule of 27 October 2026 that a
benchmark run lands on an AMD EPYC 7763 or is retried. The row's reason: half of the sampled
benchmark failures were CPU mismatches, and each retry holds a runner. The row asks that
`benchmark.yml`, the surface and the accelerator workflows accept the EPYC 7763, 9V74 and 9V45,
write the class into the results and provenance names, and keep a baseline per class;
that `dev/varka_bench_diff.py` compare only within one class and print the commit distance and the
days between the two runs, warning past one day or another master (`m10/SCOPE.md` item 112,
check 2). Items 152 and 153 close with it.

**Done when** a dispatch that lands on each of the three classes is kept and not retried, and the
diff tool refuses a pair of two classes and prints a baseline's age.

## 2. The admission check, done

Read at `b9236404ffb`, and read again before part 801a at `c8373b4622e` (26 December 2026),
with the counts and anchors below as that second reading found them. Nothing was run on GitHub.

- **A 9V74 run cannot be kept today.** `RUNNERS` in `dev/varka_bench_sections.py` (line 153) has
  no 9V74. Seven stored Varka `runner-9v74*` results files exist that no tool knows how to write.
- **A run with no pin writes the laptop's file name.** `benchmark.yml` names a runner file only
  through `sections` and a passed `expected-cpu` (lines 362 and 405). Otherwise the run is written
  to `<Class>-jdk25-results.txt`. So the class must be read from the measuring machine.
- **A plain refusal would fail CI pairs.** `dev/varka_bench_regen.sh` runs the diff against HEAD's
  plain file at line 264 under `set -euo pipefail`. The pair job runs it on a runner, where that
  file is the laptop's. The refusal needs its own exit status and the caller must accept it.
- **The diff's self-test does not run in CI.** It is in `dev/varka_precommit.sh` only. The list in
  `build_and_test.yml` (lines 2023 to 2046) lacks it.
- **A default run is already never refused.** `expected-cpu` is blank by default. The retries
  come from callers and documents that pin the 7763. So no new accept list is needed: the pin
  goes, and the run is named by the machine it got.
- **The class cannot come from the file name alone.** Of 279 committed Varka results files, 96
  name no runner and `VarkaCodegenBenchmark`'s holds tables of two CPUs. The harness prints the
  CPU above each table, so the class is read per table.
- **The CPU line is not always there.** 13 files have no CPU line or `cpu:` header, and 11 more
  say only `Unknown processor` (Arm). Those take the CPU from the sibling provenance, whose
  `cpu:` line the workflow leaves empty on Arm (`benchmark.yml` 433 reads `model name`). Four of
  the 24 have no sibling provenance.
- **Commit and date are usually there.** Of 207 Varka provenance files, all have a commit and a
  date, and 206 of the commits resolve in this clone.

The design would be rejected if results did not say which CPU made them. All but a few old files
do, in their text or provenance; the tool refuses those.

### 2.1 The inventory

Command, run on this branch:

    git grep -n -I -E 'EPYC|epyc[0-9]|9[Vv]7[45]|9[Vv]45|expected-cpu|cpu-checked|CPU mismatch' \
      -- .github dev sql/core/src sql/catalyst/src docs sql/varka/skills sql/varka/.agents \
      sql/varka/HARDWARE.md sql/varka/spikes README.md CONTRIBUTING.md

294 lines: 7 workflow files, 12 files under `dev/`, 38 benchmark classes, 24 other sources and 12
documents. Sites that compare or retry by CPU without naming one were found by reading the
`dev/varka_bench_*` scripts; they are marked (+).

**Choose or name the class (move, except where 3.1 says the input stays):**

| site | what it does today |
|---|---|
| `benchmark.yml` 68, 341, 537 | `expected-cpu`, blank by default, one model |
| `benchmark.yml` 362, 405, 433 | `--cpu-checked` from the pin; `cpu:` empty on Arm |
| `varka-accelerator-benchmark.yml` 47, 128 | same input, one model |
| `varka-accelerator-benchmark.yml` 146-149 | long slug `runner-amd-epyc-7763-64-core-...` |
| `varka-surface-benchmark.yml` 48-56, 318-322 | `require-datapath` 512 refuses 7763 and 9V74 |
| `varka-surface-benchmark.yml` 116, 462 | names by the hand-typed `label-suffix` |
| `dev/varka_datapath.sh` 103-107 | substring match of one model (stays, 3.1) |
| `dev/varka_bench_sections.py` 153-214 | `RUNNERS`, no 9V74; refuses unpinned runs |
| `dev/varka_surface_shards.py` 145, 231 (+) | no `expected-cpu`; datapath 512 |
| `dev/varka_surface_shards.py` 80-101 (+) | looks for jobs `Date surface` and `Gate`: none exist |

**Compare (move):**

| site | what it does today |
|---|---|
| `dev/varka_bench_diff.py` (+) | compares any two files; no age |
| `dev/varka_bench_regen.sh` 264 (+) | diffs against HEAD's file, whatever its CPU |
| `benchmark.yml` pair summary, about 600-640 (+) | no committed baseline beside a verdict |
| `dev/varka_accel_bench.py` `summarize` (+) | joins `--varka` files of any CPU |
| `dev/varka_bench_sections.py` `splice` (+) | splices sections of any CPU into any file |
| `dev/varka_kernel_history.py` 138-146 (+) | pools forks by vector bits (stays, 3.5) |

**Documents that state the old rule (move):**

- `skills/benchmarking.md`, "Start here" points 1, 2 and 4, and line 990.
- `.agents/measurements.md` (dispatch paragraph) and `.agents/tools.md`.
- `m9/PLAN.md` line 220 ("every number from the AMD EPYC 7763 ... until row 801").
- 32 benchmark classes hold 61 lines of `-f expected-cpu="AMD EPYC 7763"` in their Javadoc.

**Retry and merge (read, mostly unchanged):** `dev/varka_bench_cpu_retry.py` (20 hits) and
`varka-bench-cpu-retry.yml`; `dev/varka_bench_merge.py`, whose `MUST_MATCH` holds `cpu` (line 71).

### 2.2 Stored baselines, and the 7763-only ones

This prints the counts below:

    git ls-files '*benchmarks/*-results.txt' | grep '/Varka[^/]*$' | awk -F/ '{
      f=$NF; sub(/-results.txt$/,"",f); n=f; sub(/-.*/,"",n); k=$2" "n; all[k]=1
      if (f !~ /-runner/) { c["none"]++; next }
      if (f ~ /7763/) t="7763"; else if (f ~ /9v74/) t="9v74"; else if (f ~ /9v45/) t="9v45"
      else if (f ~ /-runner-arm/) t="arm"; else if (f ~ /xeon|8370c/) t="xeon"; else t="unnamed"
      c[t]++; if (t=="7763") has[k]=1; else other[k]=1 }
      END { for (k in all) { a++; if (has[k] && !other[k]) o++ }
            print "classes", a, "only7763", o; for (t in c) print t, c[t] }'

Files by runner in the name: 7763 125, 9V45 33, Arm 11, 9V74 7, Xeon 4, runner without a CPU 3,
no runner 96. Classes: 73. **30 have runner files for the 7763 only.**

**What happens to them: nothing.** They stay, under their names, in both spellings (`7763` and
`epyc7763`). No file is renamed, since plans quote the names. They remain the 7763 baseline.

- A run of such a class on a 9V74 or 9V45 writes a new file for that class, `runner-epyc9v74-` or
  `runner-epyc9v45-`. All its sections come from that one machine.
- With `sections` set and no baseline of this class to splice into, the whole run is written and
  the provenance says so. Today this is a refusal.
- The diff refuses the new file against the 7763 file and says which classes each side is.
- No backfill. A class gets its baseline the first time someone commits a run of it. Until then
  "did this get slower" is answered by a pair run, which needs no baseline.

**The surface's files** are apart, in `sql/varka/bench/benchmarks` (99 files, 96 of them results),
named `<Stem>-<arm>-jdkNN[-label]-results.txt`. 26 end in `-zen3` or `-zen3-...`, all with a
7763 `cpu:` line, 4 name `zen5` and 8 name `9v45`. They stay. New runs write `-epyc7763` and its
siblings beside them, so the `-zen3` files remain the old 7763 baselines. `--table` reads the
class from the `cpu:` header, so old and new names of one class still join.

## 3. The design

### 3.1 One table of classes, read from the measuring machine

A new `dev/varka_cpu_class.py` holds what `RUNNERS` holds now, plus the 9V74. Two real users
exist today: the splice and the diff.

```python
# model substring -> (file slugs, preferred first; default vector width in bytes)
CLASSES = {
    "AMD EPYC 7763": (("epyc7763", "7763"), 32),
    "AMD EPYC 9V74": (("epyc9v74", "9v74"), 32),            # no AVX-512 exposed
    "AMD EPYC 9V74 avx512": (("epyc9v74avx512",), 64),      # the same model, exposing it
    "AMD EPYC 9V45": (("epyc9v45", "9v45"), 64),
    "Neoverse-N2": (("arm",), 16),
    "AMD Ryzen AI 9 HX PRO 370": (("laptop",), 64),
}
def cpu_class(model: str, width: int | None) -> str | None   # slug; width: default MaxVectorSize
def table_classes(text: str, path: str, provenance: str | None) -> dict[tuple, str | None]
def file_names(stem: str, cls: str, java_options: str) -> list[str]   # preferred first
# CLI: slug MODEL [--width BYTES] | --selftest
```

**The 9V74 is two classes.** GitHub's pool holds that model with AVX-512 and without. vfdlibm's
`HARDWARE.md` counts 98 draws with it and 6 without from 3 to 19 November 2026, while Varka's
three September draws (`VARKA-62.md` 11.9) had none. The key is the `MaxVectorSize` that the JVM
picks with no option: 64 with AVX-512, 32 without. The measured `512:256` ratio cannot be the key:
it is 0.90 to 0.91 with AVX-512 and 0.91 to 1.00 without. The run's own `MaxVectorSize` cannot
either, since a 128-bit run sets it.

Part A makes the workflow record the default width in a new provenance line,
`vector:      MaxVectorSize=64 UseAVX=3 (the JVM's defaults)`, read with `-XX:+PrintFlagsFinal`
as `varka_datapath.sh` does. The surface files, which have no provenance beside them, get the
same line in their own header. A 9V74 result without that line has no class: it is kept, and the
diff refuses it. That is every 9V74 file committed so far. `sql/varka/HARDWARE.md`, which says
that the model exposes no AVX-512, is corrected in part A.

`cpu_class` gives None for "" and "Unknown processor". A listed model matches as a substring, so a
tail such as `, 24 hardware threads` falls away. An unlisted name is cut at the first ` (` or `,`,
loses a trailing `N-Core Processor`, is put in lower case, and each run of other characters
becomes `-`. So `(R)` stays in and a comment goes.

`table_classes` reads, in order: the line after a table's `... on Linux` line; the file's `cpu:`
header; the provenance; the `-runner-<slug>` of a listed class in the file name. The last step
covers old files with an empty `cpu:`. For a 9V74 the `vector:` line is needed
as well, and a file name with `9v74` alone gives no class.

- **The pin stays as it is.** `expected-cpu` stays blank by default, and blank already runs on any
  CPU: the four x86 classes are accepted and a run is never refused or rerun. A model string still
  pins one CPU, for a claim against a stored number of that CPU. A pin names the model, so a 9V74
  pin admits both kinds, and the class in the result tells which one ran. `datapath.sh`, the retry
  tool, the pair job, the surface's survey gate and the accelerator's gate are untouched. What
  changes is that no document or command in the tree asks for a pin.
- **An unlisted CPU (a Xeon) is kept too**, under its own slug. It costs nothing, the diff keeps
  it apart, and refusing it would bring the retries back.
- **The name comes from the machine, not the pin.** `varka_bench_sections.py` gets
  `place --cpu MODEL [--width BYTES] [--java-options=O] [--sections "a|b"] [FILE...]`, replacing
  `restore --cpu-checked`. `benchmark.yml` calls it after every harness run, with or without
  `sections`. `place` decides by results file, not by the class input, which is a glob
  (`benchmark.yml` 293): a file whose name starts with `Varka`, or whose stem has a committed
  runner file, is placed, and its plain (laptop) file is put back. Spark's own files keep their
  plain names. For an unlisted CPU the width suffix comes from `-XX:MaxVectorSize` alone.
- **One CPU string.** `--cpu` takes the probe's `cpu` output, and `--width` the JVM's default
  `MaxVectorSize`. When that is empty (the probe failed), `place` reads `/proc/cpuinfo`, as
  provenance does, and fails if that is empty too. Provenance writes the same string, so Arm is
  not empty.
- **`splice` refuses two classes.** Each replaced section must have the class of the section it
  replaces, and an appended one a class the old file already holds. So a mixed file can still be
  refreshed section by section. An unknown class on either side is refused. This covers a hand
  `splice` of an artifact and `varka_bench_regen.sh` line 215.

### 3.2 The diff refuses and dates

```python
REFUSED = 3
def row_classes(text: str, path: str, provenance: str | None) -> dict[tuple, str | None]
def baseline_age(old: Side, new: Side, master: str = "origin/master") -> list[str]
```

- `row_classes` is `table_classes` (3.1) keyed as `parse()` is. The provenance is the sibling
  (at `REV` for `--git`), or the one named by `--old-provenance` and `--new-provenance`.
- If any matched row has two classes, or an unknown one, the tool prints each side's class and
  exits 3 without a table. `--table` does the same per arm file. `--within` compares rows of one
  table and is unchanged. `pair.py` compares one machine's files and is unchanged.
- There is no override flag.
- `baseline_age` prints each side's commit and date, the commits between them
  (`git rev-list --left-right --count A...B`) and the days. It warns when the days exceed 1 or
  when `git merge-base A origin/master` differs from that of `B`. The age is read from the
  sibling provenance; 74 of the 267 files have none, and the narrow companions carry it in their
  own header, which is read next. A missing date or commit prints `age unknown` and a warning.
  A `sections:` line adds "older sections are older than this date".
- `dev/varka_bench_regen.sh` treats exit 3 as "not compared" and goes on.

### 3.3 Registered op counts

Does not apply: no emitted code changes.

### 3.4 Accelerator, surface and pair

- **Accelerator:** the slug comes from the table (`runner-epyc7763`). Old long names stay. The
  `varka-results` and `varka-haversine-results` inputs take a benchmark class name, not a path.
  The workflow derives this runner's own committed file of that class with `file_names`, so
  any draw is kept. With no file of this class the summary says "no baseline of this class".
  `summarize` still refuses a file of another class, for a hand call.
- **Surface:** `require-datapath` defaults to `any`; 512 stays a choice. The class slug is
  appended to the results suffix, after any `label-suffix`. **Sharded runs are the exception to
  "not retried":** the merge refuses shards of two CPUs, so `varka_surface_shards.py` passes one
  `expected-cpu` to all shards, demands one when the datapath is `any`, and re-dispatches the
  misses. A 9V74 shard whose `vector:` line differs from the first shard's is a miss too, since
  the pin admits both kinds.
- **The shard driver is broken today.** `measure_ran` looks for jobs `Date surface` and `Gate`;
  the workflow has `Survey this runner`, `Build` and `Measure ... at ... rows`, so it returns
  None for ever. A new name alone would count a pin miss as run. 801c rewrites it to read steps
  of the `Measure` job: the gate step failed means a miss; the shard ran only if `Run the
  surface` ended in success or failure; a settled run with neither is a miss.
- **Pair summary:** prints the diff of the committed file of the runner's class against the last
  head round, with the rows past the pair's threshold and the age, or "no baseline of this
  class". This is check 2 of item 112 (`m10/SCOPE.md` 5718). It does not change the verdict.
  Three things it needs:
  - The step runs under `bash -e`, so it captures as `rc=0; out="$(...)" || rc=$?`. Exit 0
    prints the table, 3 prints the refusal's text, anything else fails the step.
  - The round files are `head-N.txt` with `head-N-provenance.txt`, not `-results.txt` siblings,
    so the call names `--old-provenance` and `--new-provenance`.
  - The resolve step fetches vecbricks master only when `base` is blank, and on a fork
    `origin/master` is apache/spark's. It fetches it always, into `refs/remotes/varka/master`,
    and the call passes `--master varka/master`.

### 3.5 What is deliberately unchanged, and why

- `varka_datapath.sh`, `varka_bench_cpu_retry.py` and its workflow. They act only on an explicit
  pin. Item 152 closes because no default or documented dispatch pins, not because code moved.
- No surface retry is added. The row's answer replaces item 153.
- `varka_kernel_history.py` keeps pooling by vector bits, so 7763 shards and those of a 9V74
  without AVX-512 are one case, and a 9V74 with it is another. It counts which JIT mode each fork
  landed in, cut at 40 ns a row for a loop stuck past C1's limit; it does not compare one CPU's
  time with another's. The first two run `UseAVX=2` at 256 bits, and keying by class would halve
  each case's forks. Its report already lists CPUs by shard.
- Committed file names, the plans, and source comments that cite a 7763 measurement. They record
  what was measured.
- `history-bits` (a vector width, not a class), `varka_regen_generated.sh`'s host check and
  `width_audit.json` (one host's census), the CI ledger, the option matrix, `varka-demo.yml`'s
  pin (a demo, blank by default), canary baselines, band files and `varka_bench_gate.py`'s four
  laptop files. None chooses or compares benchmark baselines by class.

### 3.6 Alternatives rejected

- **A default pin of the three models.** A Xeon draw, which passes today with a blank pin,
  would fail and be rerun an hour later. The pair, survey and gate jobs would need exemptions.
- **Keep `--cpu-checked` and require a pin.** Three pins mean the same retries.
- **A directory per class** (`benchmarks/epyc9v45/`). It renames 267 files and breaks plan
  quotes and the harness's fixed paths.
- **A registry file of baselines, or scaling across classes.** The file names already are a
  registry; no measurement supports a scale factor, and the row forbids the comparison.

## 4. Files

| file | part | what |
|---|---|---|
| `dev/varka_cpu_class.py` (new), `.agents/tools.md` | A | the table, the reader, its bullet |
| `dev/varka_bench_sections.py` | A | `place`, `splice` refusal; drops `RUNNERS` |
| `skills/benchmarking.md` 40-42, `measurements.md` 48 | A | they describe `restore` |
| `.github/workflows/benchmark.yml` | A, C | placing, provenance, input text; pair baseline |
| `.github/workflows/build_and_test.yml` | A, B, C | self-tests in the list |
| `dev/varka_bench_diff.py`, `varka_bench_regen.sh` | B | refusal, age, exit 3 |
| `varka-accelerator-benchmark.yml`, `varka_accel_bench.py` | C | slug, class check |
| `varka-surface-benchmark.yml`, `varka_surface_shards.py` | C | datapath, suffix, pin |
| `dev/varka_precommit.sh` | A | the new tool in the self-test loop |
| `sql/varka/HARDWARE.md` | A | the 9V74 row: two kinds, with vfdlibm's count |
| `skills/benchmarking.md`, `.agents/*.md`, 25 benchmarks | D | the new rule |
| `m9/PLAN.md` 220 | D | the sentence that waits for this row |

## 5. Tests, and what each is for

No byte oracle applies. Each changed script gets a self-test and one planted failure that must
be seen to fail before the fix is trusted. All of them run in the `lint` job of the Build.

| test | catches | planted failure |
|---|---|---|
| `varka_cpu_class.py --selftest` | a lost class, a wrong width | 9V74 removed from the table |
| same | the two kinds of 9V74 taken for one | the width ignored |
| coupling, same file | a default pin coming back | a default in a copy of the YAML |
| `sections.py --selftest` | a run written to another class's file | 9V74 run, 7763 baseline only |
| same | a splice of two classes | a 9V74 section into a 7763 file |
| `diff.py --selftest` | a cross-class table; a missing age | 7763 against 9V45: exit 3 |
| same | age warnings | two days apart; two merge bases |
| regen's handling of 3 | every pair failing | stub diff exiting 3, then 1 |
| `accel_bench.py selftest` | a Varka column from another CPU | a 9V45 file on a 7763 run |
| `surface_shards.py --self-test` (new) | shards on mixed CPUs | `any` with no pin |
| same, recorded job lists | a miss counted as run, or a run lost | gate miss; failed measure |

The regen case puts its diff call in a shell function, run by `--selftest` against a stub, with
no sbt. `dev/varka_tools_lint.py` requires a `tools.md` bullet and a working `--help` for a new
tool, so both are in part A.

**The check against undoing.** The coupling test reads the workflows and grows with the parts.
801a requires a blank `expected-cpu` default in the three and a `place` call in `benchmark.yml`.
801c adds the surface's `require-datapath` default `any` and the gate step's name that
`measure_ran` reads. 801d adds that no benchmark Javadoc and no command in
`skills/benchmarking.md` holds `expected-cpu="AMD EPYC`. The diff's self-test fails if the
refusal is removed.

**The row's "Done when"** needs real runs, which no self-test replaces. This is the lead's step.
After part C the lead dispatches one small class with no pin until each of the three CPUs has
been drawn once, and records the three run links in section 9. Each must finish green on its
first attempt with a file named for its class. Then the diff of two of those files must exit 3,
and of one against its baseline must print the age.

## 6. The measurement

No kernel is measured. The counts below are what is checked.

### 6.1 Predictions, registered before the run

1. All three classes are each drawn within 54 dispatches with no pin. `HARDWARE.md` puts the
   9V45 at one draw in eighteen: 20 dispatches would see it with about 68%, 54 with about 95%.
2. None of those dispatches is refused or rerun for its CPU.
3. The first pair run after part B passes its regen step and prints "not compared" for the
   committed laptop file.

## 7. Risks

1. **Draws outside the three are kept.** The September survey in `HARDWARE.md` had 6 Xeons in
   18 runners, classes with no baseline. The diff says so, and the pair run does not care.
2. **7763 and the 9V74 without AVX-512 are both AVX2** but two classes; the refusal keeps them
   apart, and the two kinds of 9V74 as well.
3. **Baselines thin out.** A new class has no history; the pair run covers it (2.2).
4. **Old habits keep retrying.** Part D removes the pins from the tree; six scripts in
   `~/varka-ops` that name 7763 are the lead's to edit.
5. **A table's CPU line is read by position.** Another header reads as unknown and is refused.
6. **`benchmark.yml` is hashed into the TPC-DS cache key**, so part A rebuilds that data once.

## 8. Sequencing

Order A, B, C, D. Each merges alone and leaves master working. Sizes are estimates of counted
lines.

| part | holds | lines | proved by |
|---|---|---|---|
| 801a | table, `place`, `splice`, `benchmark.yml`, `tools.md` | 480 | the self-tests of A |
| 801b | diff refusal and age, regen exit 3 | 280 | self-tests of B |
| 801c | accelerator, surface, shard driver, pair summary | 350 | self-tests of C, then dispatches |
| 801d | documents, `m9/PLAN.md` 220, the 61 Javadoc lines | 180 | `git grep`, quote check, Build |

The commands, all without a JVM. Self-tests: `dev/varka_cpu_class.py`, `_bench_sections.py`,
`_bench_diff.py`, `_bench_pair.py` and `_bench_cpu_retry.py` with `--selftest`;
`varka_accel_bench.py selftest`; `_surface_shards.py`, `_bench_merge.py` and `_tools_lint.py`
with `--self-test`; `varka_bench_regen.sh --selftest`. Also `dev/varka_tools_lint.py`.

801a must change the workflow, `sections.py` and the two documents' lines together, since the
command changes. 801b must change
the diff and regen together (section 2). 801d ends with
`git grep -c 'expected-cpu="AMD EPYC 7763"' -- 'sql/*Benchmark.java'` printing nothing.

**Beside the other rows.** The sync with apache/spark comes first: `benchmark.yml` and
`build_and_test.yml` are upstream's files too.

| row | shared files | runs beside? |
|---|---|---|
| 642 | none found in its plan | yes |
| 646 | `varka_bench_diff.py`, `varka_precommit.sh`, `varka_quote_check.py` | not 801a or 801b |
| 653 | `build_and_test.yml`, `varka_precommit.sh`; A2 reads `benchmark.yml` | small conflicts |
| 803 | no plan file; its sites are main Java | yes |
| 804 | no plan file; math benchmark Javadocs | not 801d |
| 807 | `varka_precommit.sh` (plan on branch `varka-807` only) | small conflicts |

Old local branches `varka-30-standins`, `varka-383-profile-predicate` and `varka-765-accel2` hold
commits that touch these workflows or scripts; whether they are live was not checked.

**Not checked on GitHub** (no network): the row's counts of failures (11 of 20, 5 of 10, about
150); today's share of each CPU in the pool, for which vfdlibm's count of November stands in;
retry chains or runs in flight; open pull requests on these files.

### 8.1 Decisions already made

- **Surface datapath default is `any`.** The row says the surface workflow accepts the three;
  512 admits only the 9V45. A 512-bit claim asks for 512.
- **The pair summary prints the same-class baseline.** Item 112 check 2 asks for it
  (`m10/SCOPE.md` 5718) and the row names that check.
- **No 7763 pin is usual after this row.** `m9/PLAN.md` 220 requires the 7763 only until row 801
  makes the other classes comparable within their own class. A claim against a stored number
  compares within its class; otherwise use a pair run.

### 8.2 Questions, answered

The owner's word on question 1 (25 December 2026): a run that draws a rare CPU, a Xeon
included, measures there and is kept under its own class; a CPU is pinned only for a
before/after comparison. Questions 2 and 3 take the recommendation.

1. **Keep Xeon draws, or refuse them?** The row names three classes and does not say what a
   fourth does. *Recommend:* keep, under its own class. Refusing costs a rerun an hour later on
   up to a third of runs, with a watcher holding a runner.
2. **The retry watcher: keep or delete?** *Recommend:* keep, unchanged. It fires only on an
   explicit pin. Deleting it is about 900 lines, its own pull request, and
   `varka_matrix_stragglers.py` imports its `Api`.
3. **Backfill 9V74 and 9V45 baselines for the 30 classes?** *Recommend:* no. Add one when a class
   is next measured for another reason.

## 9. Outcome

801a is two pull requests, because one would pass the size cap. Nothing was dispatched.

**801a1, built on `varka-801a` (26 December 2026).** `dev/varka_cpu_class.py` holds the classes,
reads the class that measured a results file's tables, and names a run's files. Nothing calls it
yet. A listed CPU whose JVM picks another width than the table's is a class of its own
(`epyc9v45vec256`), so that it is never taken for that CPU. `sql/varka/HARDWARE.md` has the two
kinds of 9V74. `table_classes` of 3.1 is left to 801b, whose `row_classes` is its first caller.

**801a2, on `varka-801a2`, stacked on 801a1.** `varka_bench_sections.py place` replaces
`restore`, `splice` refuses two classes, `benchmark.yml` calls `place` after every run, and the
coupling test of section 5 comes with that call. Choices made where the design did not say, the
last four after the review of 801a:

- `place` splices Spark's own files, which keep their plain names, without the class check, as
  `restore` did: a mixed file there is what `sections` is for.
- With `sections`, a placed file that holds none of the titles is put back as committed.
- A run whose width no file is named for (`-XX:UseAVX` with no `-XX:MaxVectorSize`) fails with
  `sections`, as before; without, its file keeps the plain name and the job warns.
- An unlisted CPU's width suffix is the option in bits (`-128bit`, `-256bit`, `-512bit`).
- The provenance keeps the earlier `spliced:` notes only for a file that was spliced into.
- Under the class `*`, runner-named files get a provenance; Spark's plain files still do not.
- A committed file is written over only by a run with the JVM options its provenance records,
  `-XX:MaxVectorSize` and `--add-modules` apart; a run with others goes to a name tagged
  `-opts<hash of them>`. "No other options" would not do: many committed baselines, the math
  ports among them, were measured with `-XX:CompileCommand`.
- A run with fewer sections, or fewer tables in a section, than the committed file leaves that
  file and goes to a name tagged `-partial`, with a warning; an empty file is dropped.
- A file with no table takes a new section by the class its provenance or name says.
- What `place` refuses keeps the run's plain files: they are packed and uploaded, and the step
  then fails.

**801b, built on `varka-801b-diff-class` (29 December 2026).** `dev/varka_bench_diff.py` refuses
with exit 3 and opens a comparison with the pair's age; `dev/varka_bench_regen.sh` passes over the
refusal. Choices beyond 3.2: `row_classes` is read from `tables()` in file order, so no
`table_classes` was needed; the refusal is by matched row, so a file of two CPUs is still compared
with its own earlier revision; `--table` compares what the arms computed before it refuses; and
`dev/varka_bench_surface.sh` passes over exit 3 too, since a 9V74 surface file records no default
width until 801c and the run would otherwise fail after it had measured.

**801c, built on `varka-801c-consumers`, stacked on 801b (29 December 2026).** The accelerator
names its files by the class and reads the committed Varka files of it (`dev/varka_cpu_class.py
baseline`, `summarize --cpu-width --no-baseline`); the surface measures on any machine by default,
appends the class to every label and records `vector:`; `dev/varka_surface_shards.py` reads the
steps of the `Measure` job and has a `--self-test`; the pair summary prints the diff against the
committed file of the runner's class. Choices beyond 3.4:

- `varka-results` also takes a path, and uses the class it names, so a caller of the old form is
  not refused on another CPU.
- The shard driver's pin has no default: `--require-datapath any` without `--expected-cpu` is an
  error, and the driver's own default datapath stays 512.
- `dev/varka_bench_merge.py` counts `vector` among the lines shards must agree on, and
  `dev/varka_bench_regen.sh` records it too, so that a pair's rounds on a 9V74 have a class.
- From the review: the shard driver stops after three runs of a shard that fail for another reason
  than the gate, and `baseline` fails on a benchmark name with no results file, so that a typo does
  not read as a missing baseline.

The shard driver is not proven end to end: `dev/varka_bench_merge.py` requires the measured
`datapath` rates of shards to be equal to the digit, which two runners will not give.

**Still owed:** the dispatches of section 5.

**801d, built on `varka-801d-docs`, stacked on 801c (29 December 2026).** The pins left the
dispatch commands of 33 benchmarks (section 4 counted 25, section 2.1 32: benchmarks have been
added since), `skills/benchmarking.md` states the class rule, and the coupling test holds that no
benchmark's text and no command of that skill pins an AMD EPYC. Plan files of other rows, which
quote pinned commands as the record or as their build sheets, are left as they are.

### The three classes, drawn and kept

*31 December 2026.* This replaces "Still owed" above. 801a merged as #2383 and #2391, 801b as
#2541, 801c as #2572 and 801d as #2605. Three dispatches of `benchmark.yml` with no pin, each green
at its first attempt, left results files named by the class they drew:

| class | run | a file of its artifact |
|---|---|---|
| `epyc7763` | [52798605492](https://github.com/vecbricks/varka/actions/runs/52798605492) | `VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-epyc7763-results.txt` |
| `epyc9v45` | [52817844199](https://github.com/vecbricks/varka/actions/runs/52817844199) | `VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-epyc9v45-results.txt` |
| `epyc9v74avx512` | [52921840369](https://github.com/vecbricks/varka/actions/runs/52921840369) | `VarkaZoneIndexBenchmark-jdk25-runner-epyc9v74avx512-256bit-results.txt` |

`dev/varka_bench_diff.py` on the first two files ends with "not compared: 176 row(s) are not of one
known CPU class" and exit 3. On the committed 7763 file and the first it compares, exit 0, and opens
with "0 commit(s) only in old, 1037 only in new; 4.8 days apart" and the warnings past one day and
of another master. GitHub deletes the three runs' artifacts on 30 and 31 March 2027. Each file is
kept once, as the run wrote it, by the row that reads it. The first is committed with this text; the
others are part of the change that adds row 869's readings, and are owed until it merges:

- 52921840369: `results/VARKA-686-index-epyc9v74avx512-256bit-results.txt`, row 686's index map.
- 52798605492: `results/VARKA-686-table-fields-epyc7763-results.txt`, and from its second job, on a
  Xeon 6975P-C, `results/VARKA-686-table-casts-6975p-c-results.txt`.
- 52817844199: `VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-epyc9v45-results.txt` in
  `sql/core/benchmarks`, the first baseline of its class.

**Predictions.**

1. *Right.* Of the runs of `benchmark.yml` made from #2391's merge on 26 December to the morning of
   31 December, 26 jobs ran at a first attempt with no pin. The three classes were all drawn by the
   sixth. The 26 drew six 9V74, six 9V45, three 7763, ten Intel Xeons of three models and one
   Neoverse N2. So the 9V45 is no longer one draw in eighteen, and the 7763 is the rarest EPYC.
2. *Right.* None of the 26 was refused for its CPU: two failed, both on a 9V45, one for an
   `IllegalAccessError` of the branch's code and one for a benchmark row whose plan was not the one
   listed. 34 runs of those days have more than one attempt, and each of them names a pin.
3. *Half right.* The pair run
   [52783698834](https://github.com/vecbricks/varka/actions/runs/52783698834) passed its
   regeneration step on a 9V74, in every round. It printed no "not compared", since its benchmark
   has no committed file under the plain name. The refusal in that script is shown by its self-test
   alone.

**What this row does not end.** A dispatch that names a pin is still retried by
`varka-bench-cpu-retry.yml`, up to six attempts, and it holds a runner while it waits. Reruns by
hand come on top: run 52710577989 took ten attempts, and of those read the sixth alone was the
workflow's. So a single measurement is dispatched with no pin, a before and after is one pair job,
whose two sides share a runner, and a pin is for a claim against a stored number of one CPU.

**Owed, outside the done-when.** `varka-surface-benchmark.yml` last ran on 24 December and
`varka-accelerator-benchmark.yml` on 20 December, before 801c, so the names they give are shown by
self-tests alone. The next dispatch of each shows them.
