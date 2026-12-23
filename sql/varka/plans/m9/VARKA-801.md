# VARKA-801: Compare benchmarks within a CPU class

## 1. Where this came from

Row 801 of `m9/PLAN.md`, filed 21 December 2026 by the owner's answer 1(a) to the review at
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

Read on this branch at `b9236404ffb`. Nothing was run on GitHub.

- **A 9V74 run cannot be kept today.** `RUNNERS` in `dev/varka_bench_sections.py` (line 153) has
  no 9V74. Seven stored Varka `runner-9v74*` results files exist that no tool knows how to write.
- **A run with no pin writes the laptop's file name.** `benchmark.yml` names a runner file only
  through `sections` and a passed `expected-cpu` (lines 362 and 405). Otherwise the run is written
  to `<Class>-jdk25-results.txt`. So the class must be read from the measuring machine.
- **A plain refusal would fail CI pairs.** `dev/varka_bench_regen.sh` runs the diff against HEAD's
  plain file at line 264 under `set -euo pipefail`. The pair job runs it on a runner, where that
  file is the laptop's. The refusal needs its own exit status and the caller must accept it.
- **The diff's self-test does not run in CI.** It is in `dev/varka_precommit.sh` only. The list in
  `build_and_test.yml` (lines 1906 to 1920) lacks it.
- **A default run is already never refused.** `expected-cpu` is blank by default. The retries
  come from callers and documents that pin the 7763. So no new accept list is needed: the pin
  goes, and the run is named by the machine it got.
- **The class cannot come from the file name.** Of 267 committed Varka results files, 96 name no
  runner and `VarkaCodegenBenchmark`'s holds tables of two CPUs. The harness prints the CPU above
  each table, so the class is read per table.
- **The CPU line is not always there.** 24 files have none in their text. Arm runs print
  `Unknown processor` and take the CPU from the provenance, whose `cpu:` line the workflow leaves
  empty on Arm (line 433 reads `model name`). Four have no sibling provenance at all.
- **Commit and date are usually there.** Of 195 Varka provenance files, all have a commit and a
  date, and 194 of the commits resolve in this clone.

The design would have been rejected if the results did not say which CPU made them. They do, or
their provenance does, for all but a few old files, which the tool then refuses.

### 2.1 The inventory

Command, run on this branch:

    git grep -n -I -E 'EPYC|epyc[0-9]|9[Vv]7[45]|9[Vv]45|expected-cpu|cpu-checked|CPU mismatch' \
      -- .github dev sql/core/src sql/catalyst/src docs sql/varka/skills sql/varka/.agents \
      sql/varka/HARDWARE.md sql/varka/spikes README.md CONTRIBUTING.md

282 lines: 7 workflow files, 12 files under `dev/`, 31 benchmark classes, 24 other sources and 12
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

**Compare (move):**

| site | what it does today |
|---|---|
| `dev/varka_bench_diff.py` (+) | compares any two files; no age |
| `dev/varka_bench_regen.sh` 264 (+) | diffs against HEAD's file, whatever its CPU |
| `benchmark.yml` pair summary, about 600-640 (+) | no committed baseline beside a verdict |
| `dev/varka_accel_bench.py` `summarize` (+) | joins `--varka` files of any CPU |

**Documents that state the old rule (move):**

- `skills/benchmarking.md`, "Start here" points 1, 2 and 4, and line 990.
- `.agents/measurements.md` (dispatch paragraph) and `.agents/tools.md`.
- 25 benchmark classes hold 53 lines of `-f expected-cpu="AMD EPYC 7763"` in their Javadoc.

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

Files by runner in the name: 7763 114, 9V45 32, Arm 11, 9V74 7, Xeon 4, runner without a CPU 3,
no runner 96. Classes: 68. **26 have runner files for the 7763 only** (8 in catalyst, 18 in
core). Three of them also have a laptop file.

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
    "AMD EPYC 9V74": (("epyc9v74", "9v74"), 32),
    "AMD EPYC 9V45": (("epyc9v45", "9v45"), 64),
    "Neoverse-N2": (("arm",), 16),
}
def cpu_class(model: str) -> str | None   # slug; an unlisted CPU is its own class by name;
                                          # None for "" and "Unknown processor"
def file_names(stem: str, model: str, java_options: str) -> list[str]   # preferred first
# CLI: slug MODEL | --selftest
```

- **The pin stays as it is.** `expected-cpu` stays blank by default, and blank already runs on
  any CPU: the three x86 classes are accepted and a run is never refused or rerun. A model
  string still pins one CPU, for a claim against a stored number of that CPU. `datapath.sh`,
  the retry tool, the pair job, the surface's survey gate and the accelerator's gate are
  untouched. What changes is that no document or command in the tree asks for a pin.
- **An unlisted CPU (a Xeon) is kept too**, under its own slug. It costs nothing, the diff keeps
  it apart, and refusing it would bring the retries back.
- **The name comes from the machine, not the pin.** `varka_bench_sections.py` gets
  `place --cpu MODEL [--java-options=O] [--sections "a|b"] [FILE...]`, replacing
  `restore --cpu-checked`. `benchmark.yml` calls it on every run of a class that starts with
  `Varka` or has a runner file, with or without `sections`. The plain (laptop) file is put back.
  Spark's own classes keep their plain names. For an unlisted CPU the width suffix comes from
  `-XX:MaxVectorSize` alone.
- **Provenance** is written for the placed name. Its `cpu:` line comes from the probe's `cpu`
  output, with `/proc/cpuinfo` as the fallback, so Arm is not empty.

### 3.2 The diff refuses and dates

```python
REFUSED = 3
def row_classes(text: str, fallback: str | None) -> dict[tuple, str | None]
def baseline_age(old: Side, new: Side, master: str = "origin/master") -> list[str]
```

- `row_classes` keys as `parse()` does. A table's CPU is the line after its `... on Linux` line.
  Failing that, the file's `cpu:` header, then the sibling provenance (at `REV` for `--git`).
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

- **Accelerator:** the slug comes from the table (`runner-epyc7763`). Old long names stay.
  Before any download, a step refuses a `--varka` or `--varka-haversine` file whose class is not
  this runner's, so a wrong file costs a minute and not the run.
- **Surface:** `require-datapath` defaults to `any`; 512 stays a choice. The class slug is
  appended to the results suffix, after any `label-suffix`. **Sharded runs are the exception to
  "not retried":** the merge refuses shards of two CPUs, so `varka_surface_shards.py` passes one
  `expected-cpu` to all shards, demands one when the datapath is `any`, and re-dispatches the
  misses as it does today.
- **Pair summary:** prints the diff of the committed file of the runner's class against the last
  head round, with its age, or "no baseline of this class". This is check 2 of item 112 as
  written ("beside each verdict"). It does not change the verdict. On a fork's runs
  `origin/master` is apache/spark's, so the job passes the vecbricks master it already fetches
  to `baseline_age`.

### 3.5 What is deliberately unchanged, and why

- `varka_datapath.sh`, `varka_bench_cpu_retry.py` and its workflow. They act only on an explicit
  pin. Item 152 closes because no default or documented dispatch pins, not because code moved.
- No surface retry is added. The row's answer replaces item 153.
- Committed file names, the plans, and source comments that cite a 7763 measurement. They record
  what was measured.
- `history-bits` (a vector width, not a class), `varka_regen_generated.sh`'s host check and
  `width_audit.json` (one host's census), the CI ledger, the option matrix, `varka-demo.yml`'s
  pin (a demo, blank by default), canary baselines, band files and `varka_bench_gate.py`'s four
  laptop files. None chooses or compares benchmark baselines by class.

### 3.6 Alternatives rejected

- **A default pin of the three models.** A Xeon draw, which passes today with a blank pin,
  would fail and be rerun an hour later by a watcher holding a runner. The pair, survey and gate
  jobs would each need an exemption.
- **Keep `--cpu-checked` and require a pin.** Three pins mean three dispatches per class and the
  same retries, which the row removes.
- **A directory per class** (`benchmarks/epyc9v45/`). It renames 267 files, breaks plan quotes
  and the harness's fixed paths.
- **A registry file of baselines.** The file names already are one.
- **Scale numbers across classes.** No measurement supports a factor, and the row forbids the
  comparison.

## 4. Files

| file | part | what |
|---|---|---|
| `dev/varka_cpu_class.py` (new), `.agents/tools.md` | A | the table, `file_names`, its bullet |
| `dev/varka_bench_sections.py` | A | `place`; drops `RUNNERS` and `--cpu-checked` |
| `.github/workflows/benchmark.yml` | A, C | placing, provenance, input text; pair baseline |
| `.github/workflows/build_and_test.yml` | A, B, C | self-tests in the list |
| `dev/varka_bench_diff.py`, `varka_bench_regen.sh` | B | refusal, age, exit 3 |
| `varka-accelerator-benchmark.yml`, `varka_accel_bench.py` | C | slug, class check |
| `varka-surface-benchmark.yml`, `varka_surface_shards.py` | C | datapath, suffix, pin |
| `dev/varka_precommit.sh` | A | the new tool in the self-test loop |
| `skills/benchmarking.md`, `.agents/*.md`, 25 benchmarks | D | the new rule |

## 5. Tests, and what each is for

No byte oracle applies. Each changed script gets a self-test and one planted failure that must
be seen to fail before the fix is trusted. All of them run in the `lint` job of the Build.

| test | catches | planted failure |
|---|---|---|
| `varka_cpu_class.py --selftest` | a lost class, a wrong width | 9V74 removed from the table |
| coupling, same file | a default pin coming back | a default in a copy of the YAML |
| `sections.py --selftest` | a run written to another class's file | 9V74 run, 7763 baseline only |
| `diff.py --selftest` | a cross-class table; a missing age | 7763 against 9V45: exit 3 |
| same | age warnings | two days apart; two merge bases |
| regen's handling of 3 | every pair failing | stub diff exiting 3, then 1 |
| `accel_bench.py selftest` | a Varka column from another CPU | a 9V45 file on a 7763 run |
| `surface_shards.py --self-test` (new) | shards on mixed CPUs | `any` with no pin |

The regen case needs its diff call in a small shell function, run by
`varka_bench_regen.sh --selftest` against a stub. That is the smallest way to test it without
sbt. `dev/varka_tools_lint.py` requires a `tools.md` bullet for a new tool and a working
`--help`, so both are in part A.

**The check against undoing.** The coupling test reads the three workflows and requires a blank
`expected-cpu` default, the surface's `require-datapath` default `any`, a `place` call in
`benchmark.yml`, and no tracked benchmark Javadoc or `skills/benchmarking.md` command with
`expected-cpu="AMD EPYC` (the last from part D). The diff's self-test fails if the refusal is
removed.

**The row's "Done when"** needs real runs, which no self-test replaces. This is the lead's step.
After part C the lead dispatches one small class with no pin until each of the three CPUs has
been drawn once, and records the three run links in section 9. Each must finish green on its
first attempt with a file named for its class. Then the diff of two of those files must exit 3,
and of one against its baseline must print the age.

## 6. The measurement

No kernel is measured. The counts below are what is checked.

### 6.1 Predictions, registered before the run

1. All three classes are each drawn within 20 dispatches with no pin.
2. None of those 20 is refused or rerun for its CPU.
3. The first pair run after part B passes its regen step and prints "not compared" for the
   committed laptop file.

## 7. Risks

1. **Draws outside the three are kept.** The September survey in `HARDWARE.md` had 6 Xeons in
   18 runners. A third of runs may land in a class with no baseline. The diff says so, and the
   pair run does not care.
2. **7763 and 9V74 are both AVX2** and may look interchangeable. They are two classes here; the
   refusal keeps them apart.
3. **Baselines thin out.** A class measured on a new CPU has no history. The pair run covers the
   regression question; 2.2 states it.
4. **Old habits keep retrying.** Commands that still pin 7763 keep working and keep rerunning.
   Part D removes them from the tree; scripts in `~/varka-ops` (I saw six that name 7763) are
   outside the repository and are the lead's to edit.
5. **A table's CPU line is read by position.** A results file with another header would read as
   unknown and be refused, which fails loudly.
6. **`benchmark.yml` is hashed into the TPC-DS cache key**, so part A rebuilds that data once.

## 8. Sequencing

Order A, B, C, D. Each merges alone and leaves master working. Sizes are estimates of counted
lines.

| part | holds | lines | proved by |
|---|---|---|---|
| 801a | table, `place`, `benchmark.yml`, `tools.md` | 400 | the self-tests of A |
| 801b | diff refusal and age, regen exit 3 | 300 | self-tests of B |
| 801c | accelerator, surface, shards, pair summary | 250 | self-tests of C, then dispatches |
| 801d | documents and the 53 Javadoc lines | 180 | `git grep`, quote check, Build |

The self-test commands, all without a JVM:

    python3 dev/varka_cpu_class.py --selftest
    python3 dev/varka_tools_lint.py && python3 dev/varka_tools_lint.py --self-test
    python3 dev/varka_bench_sections.py --selftest
    python3 dev/varka_bench_diff.py --selftest
    python3 dev/varka_bench_pair.py --selftest
    python3 dev/varka_bench_cpu_retry.py --selftest
    python3 dev/varka_accel_bench.py selftest
    python3 dev/varka_surface_shards.py --self-test
    python3 dev/varka_bench_merge.py --self-test
    dev/varka_bench_regen.sh --selftest

801a must change the workflow and `sections.py` together, since the flag changes. 801b must change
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
150); today's share of each CPU in the pool, so 9V74 exposing no AVX-512 rests on `HARDWARE.md`'s
September runs; retry chains or runs in flight; open pull requests on these files.

### 8.1 Open questions, each with a recommendation

1. **Keep Xeon draws, or refuse them?** The row names three classes and does not say what a
   fourth does. *Recommend:* keep, under its own class, as above. Refusing costs a rerun an hour
   later on up to a third of runs, with a watcher holding a runner.
2. **Surface default datapath `any`?** The row says accept the three; 512 admits only the 9V45.
   *Recommend:* yes, `any`; ask for 512 where a 512-bit claim is made.
3. **The retry watcher: keep or delete?** *Recommend:* keep, unchanged. It fires rarely. Deleting
   it is about 900 lines, its own pull request, and `varka_matrix_stragglers.py` imports its
   `Api`.
4. **Pair summary beside the verdict?** The row's "Done when" does not ask for it; item 112 does.
   *Recommend:* build it in 801c (about 25 lines) and leave item 112's other checks.
5. **Backfill 9V74 and 9V45 baselines for the 26 classes?** *Recommend:* no. Add one when a class
   is next measured for another reason.
6. **Should an explicit `expected-cpu="AMD EPYC 7763"` remain usual for before/after claims
   against the old files?** *Recommend:* only where a claim is against a committed 7763 number;
   otherwise use a pair run.

## 9. Outcome
