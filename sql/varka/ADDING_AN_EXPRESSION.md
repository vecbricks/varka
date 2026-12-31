# Adding an expression to Varka

How to teach Varka one Spark function (a "port"), in the order the code runs: a lookup that says
whether the function is yours to port now (step 0), ten steps that each end in a check, then the
regeneration and the closing flow. `dev/varka_fanout.py check` (no JVM; the docs job of every
Build runs it) fails when a `Varka...` class, or a path that starts with `dev/`, `sql/`, `docs/`,
`build/` or `.github/`, named here in backticks is not in the tree; other paths it does not see. Words such as *lane*, *word* and *morsel* are defined in
the `## Glossary` section of `docs/sql-varka.md`; read that section alone, not the page.

Every `build/sbt` command and every `dev/` script marked **JVM** starts a JVM and takes minutes;
JDK 25 is required: the build refuses any other (`checkJavaVersion` in `project/SparkBuild.scala`)
from the first compile. The rest are Python or `grep` and take seconds. An sbt command is done
when its last lines read `[success]`; `[error]` lines name what failed.

Where the code is:

- `C` = `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/`: the
  compiler families, `VarkaNodeCompiler.java` and the `Varka*Compiler.java` it chains.
- `C/varka/`: the IR (`VarkaVectorIR.java`, and `Varka<Family>Nodes.java` for its node records),
  the emitter and the type registry.
- `sql/catalyst/src/test/{java,scala}/.../codegen/` and `.../codegen/varka/`: the catalyst suites.
- `sql/core/src/test/{java,scala}/org/apache/spark/sql/execution/`: the suites that need a session.

## Two ways to take the path

- **A fan-out task** fuses one to four units, a function over a type or a cast pair, with no new
  IR node, family or option: an arm in a family compiler, its coverage rows and its tests. Its
  plan is generated from a card by `dev/varka_fanout.py`, and names every file the task may
  change. If you were given such a plan, follow it and not this page's commands: it sends you
  here only to see where things are (steps 3 to 7). "A fan-out task" below says what the tool
  does.
- **A row of its own** is everything else: a new IR node, a new bounded lowering, a new family, a
  changed default. Its plan is written by hand, and it takes all of this page, from step 0.

## Step 0. Is this function yours to port now?

Do this before any edit. The function's name is `<f>` below; the commands start no JVM.

1. **Does it fuse already?** `grep -n '"sql" : ".*<f>(' sql/varka/coverage.json`. Each row has
   its SQL text, its `operands` (`Class:type`, so `Hour:ntz` is `hour` over `TIMESTAMP_NTZ`) and
   the `columns` map at the top names each column's type. A row with your function over your type
   means the work is done: stop and report.
2. **What does the census say?** `awk -F'\t' '$1=="<f>"' sql/varka/plans/m9/census.tsv`. The
   columns are name, class, section, scope, reason, types, result, fused_today, new_lanes, need,
   rows, note, fused_in_part. Scope `in` with your type under `types` and not under `fused_today`
   is open work, and `rows` holds its plan rows. Scope `out` means a decision excluded the
   function, and `reason` says which. `census.tsv` is generated: never edit it. Its inputs are
   the hand-edited `sql/varka/plans/m9/census_curated.txt` (the `in` entries) and the exclusion
   tables `SECTION_EXCLUSIONS` and `NAME_EXCLUSIONS` in `dev/varka_census.py` (the `out` ones);
   `python3 dev/varka_census.py` rewrites it and `python3 dev/varka_census.py --check` (prints
   nothing, exit 0) says it is current.
3. **Which plan row owns it?** With row numbers from the census:
   `dev/varka_plan_rows.py row <n>`. With none, search by name:
   `grep -rnw '<f>' sql/varka/plans/m*/rows sql/varka/plans/m*/PLAN.md
   sql/varka/plans/m10/SCOPE.md`, and if no table row names it, `grep -rnw '<f>' sql/varka/plans/m9 sql/varka/plans/m10`: a row often names a group
   of functions, and the row plans (`VARKA-<n>.md`) list the functions with the row's number.
4. **Read the row.** A table row is `| number | text | provenance | size |`. The first bold word
   of the text is the state: `Filed`, `Planned`, `Started`, `Done in part`, `Done`, `Withdrawn`
   or `Moved to milestone <n>` (then the row lives in that milestone's table). The provenance
   cell ends with what the row waits on, written "rows X and Y first". Print the state of each
   row it names: `for n in X Y; do dev/varka_plan_rows.py row $n | grep -oE
   '^m[0-9]+: \| [0-9a-z]+ \|[^*]*\*\*[^*]+\*\*'; done`.

**The rule. Stop and report, and do not port, when any of these holds:**

- a row the function's row waits on is not `Done`;
- the row is in a milestone that is not in flight. `plans/README.md`, "The milestone in
  flight", names that milestone, and its rows are built from the owner's word;
- the row is `Done`, `Withdrawn` or moved to the scope catalogue (`m10/SCOPE.md`);
- the census says `out`. A reason that looks wrong for your type is a finding to report, not a
  permission: a later row may already plan to change it;
- no row owns the function. New work gets a row first, and the owner files it.

A task that names a function, not a row, is not a row you were given: when the rule stops you,
the finished answer is the stop's reason with the row and milestone when there are any (in the
form `<f>: <reason>, row <n>, milestone <k>`), and you end there. A function that is not
stopped and has an owning row is that row's: ask the owner whether to start it.
Otherwise the row is yours when you were given it. Start it with
`dev/varka_task_new.sh <n> "<title>"` (no JVM): it makes the worktree `../varka-<n>` on branch
`varka-<n>` and the plan file `sql/varka/plans/m<k>/VARKA-<n>.md`, and refuses when that branch or
file exists. The first commit is the plan.

## The lanes

A kernel computes on vector lanes of one width. The lane of each type is the `lane` column of
`sql/varka/types.tsv` (generated from `C/varka/VarkaTypes.java`); `ADDING_A_TYPE.md` is the path
for a type that has none.

| SQL type | Lane | Where its rules are written |
| :--- | :--- | :--- |
| `INT`, `DATE`, year-month interval | `INT`, 32 bits | `skills/calendar-algorithms.md` |
| `BIGINT`, `TIMESTAMP`, `TIMESTAMP_NTZ`, `TIME`, day-time interval | `LONG`, 64 bits | below; (1) |
| `DECIMAL` to precision 18 | `LONG`, one word: the unscaled long | (2) |
| `DECIMAL` of precision 19 to 38 | `LONG`, two words (128 bits) | (2), its `Pair` paragraph |
| `TINYINT`, `SMALLINT` | `BYTE`, `SHORT`; their kernels also reach `INT` | (3) |
| `FLOAT`, `DOUBLE` | `FLOAT`, `DOUBLE` | `VarkaFloatingCompiler.java`'s class Javadoc |
| `BOOLEAN` | none: a condition, one bit a row | `ADDING_A_TYPE.md` |

- (1) `skills/emitter-and-ir.md`, "A kernel of both lanes is driven at the long lane".
- (2) The class Javadoc of `VarkaDecimalCompiler.java`.
- (3) `skills/testing-and-debugging.md`, "A narrow column read as an int is unsigned".

Two rules of the long lane that the int lane does not have:

- **A division states a proved bound.** `ConstDivide` over a `LONG` child needs a
  `dividendBound` of at most `EXACT_DIVIDEND_BOUND` (2^52). Either the type proves it (a `TIME`
  is under a day), or the arm wraps the child in a `GuardedRange` over the bound, and a batch
  with a value outside it goes to Spark. `VarkaTimeCompiler.dayTimeToLong` is the worked example;
  `VarkaNodeCompiler.floorDivLong` and `truncDivLong` are the helpers. They are exact over every
  long with no guard, but only for a power of two or an even divisor holding at least `2^12` (a
  day's microseconds, `2^13 * 10,546,875`); any other they refuse with an exception (a second's
  `10^6 = 2^6 * 15,625`), so guard its dividend as `dayTimeToLong` does a unit finer than a day.
  That form truncates; a floor division (Spark's `Math.floorDiv`) also moves a negative dividend
  down by `divisor - 1` first, as `floorDivLong` does.
  A guarded kernel carries a `domain` in step 7.
- **A function declines every input type it does not lower.** Read the Catalyst expression's
  `inputTypes`: one that admits "any timestamp" also admits the zoned and the nanosecond types,
  and the arm matches only the type it handles (`case Hour h when VarkaTypes.isNtz(...)`).

## What a port touches

| File | When |
| :--- | :--- |
| the family's compiler in `C` (step 3) | always |
| `VarkaExpressionCompilerSuite.scala`: what compiles, what declines and why | always |
| `VarkaCoverageSuite.scala`, then the generated files (step 7 and "Regenerating") | always |
| `census_curated.txt`: the function's line, the types fused today | always |
| the row's plan file and the row's state in its row file (`m<k>/rows/<n>.md`) | always |
| `VarkaVectorIR.java`, `Varka<Family>Nodes.java`, `VarkaVectorWalk.java` and the two emitters | a new node (steps 2, 4) |
| `VarkaReference.java` (semantics), `VarkaIrGrammar.java` (the fuzzer) | a new node |
| a file under `sql/varka/proofs/` (`proofs/README.md`) | a new lowering exact over a bound |
| the type's suites (below) | a test of the new kernel's answers |
| `@VarkaSuite(ownJvm = true)` on a suite (`plans/README.md`, build-sheet rule 9) | a kernel with an int and a long lane, in a suite without it |
| a benchmark class and its results files | step 8 |
| `sql/varka/skills/*.md` | step 9 |
| the math paragraph of `docs/sql-varka.md` ("Today Varka fuses ...") | a math function |
| the family's description in `VarkaFamily.java` (the docs' config table) | it lists what fuses |

The type's suites: `git ls-files | grep 'Varka<Type>.*Suite'`, where `<Type>` is the
`conformance` column of `types.tsv` (`TimestampNtz` gives the `VarkaTimestampNtz*Suite` files).
A new catalyst suite is JUnit 5 under `@VarkaSuite` (`sql/varka/.agents/java.md`, "The suites").

## The path

Run each check before the next step. Steps 2 and 4 are skipped when the arm builds nodes that
exist; steps 8 and 9 are conditional.

**1. Decide the lowering before writing anything.** A kernel has no branches: the arithmetic
must be adds, subtracts, multiplies, shifts, compares and blends on the type's lane. A division
by a constant has a multiply form (`VarkaChronoLowering.emitFloorMod7` on the int lane; the long
lane's rule is above). A branch becomes a mask and a blend. If neither works, declining the
expression is a normal outcome. Check: none. Write the lowering into the row's plan file.

**2. Add the IR node**: a record in its family's `Varka<Family>Nodes.java`, plus an entry in the
`permits` of the sealed `VarkaVectorIR`; `dev/varka_move_nodes.py` lists the families, and a new
record needs its name in that list. A node holds no literal value, only a literal slot index, so two
queries that differ in constants share one class.
Check (**JVM**): `build/sbt catalyst/Test/compile`. It must fail, and its `[error]` lines list
every `switch` that lacks the node: the work of steps 3 and 4.

**3. Teach the compiler to build it**, in the family that owns the function's kind
(`VarkaTimeCompiler` holds the `TIMESTAMP_NTZ` and `TIME` fields, for one; grep `C` for a sibling
function's class to find the family). Match the Catalyst tree, compile the children, return the
node, or decline with a reason. A wrong decline costs speed; a wrong acceptance, answers.
Check (**JVM**): `dev/varka_emit.sh "<expression>" --columns <name>:<type>`. Done when the
entry's line ends `FusedOutput(<n>)`; `ResidualOutput - <reason>` is the compiler's own decline.
The type spellings are the `columnType` switch of
`sql/catalyst/src/test/java/.../codegen/varka/VarkaEmitDump.java`, listed in the header of
`dev/varka_emit.sh`; an NTZ column is `--columns ntz:timestamp_ntz`. A test checks it too:
`build/sbt 'catalyst/testOnly *VarkaExpressionCompilerSuite -- -z "<words of the test name>"'`.

**4. Emit it.** The compile errors of step 2 list the sites in the walk and the two emitters
(`ADDING_A_TYPE.md`, "Where to read first", says what each owns).
Check (**JVM**): `build/sbt 'catalyst/testOnly *VarkaEmitter*Suite'`.

**5. Say what its nulls do.** Null when any input is null is the default and needs nothing. A
node that makes a null from valid inputs, or is valid where an input is not, must say so.
Check (**JVM**): `build/sbt 'catalyst/testOnly *VarkaIrFuzzSuite'`. A new node needs its
generator entry and its reference arm first: the suite fails a node type it cannot reach.

**6. Say what its range does.** A lowering exact only inside a range is bounded at compile time
or carries a runtime guard (`GuardedRange`), and a new bounded lowering ships its proof file.
Check (**JVM**): `build/sbt 'sql/testOnly *VarkaDifferentialHarnessSuite'`: the query against
Spark's own answer, with no session.

**7. Add the coverage rows.** A row in `VarkaCoverageSuite`'s `families` list, in the family of
the type, with a `domain` when the kernel can decline a batch (step 6's guard). The suite fails
a guarded row without one; `VarkaCoverageDifferentialSuite` then runs the row inside and outside
the domain, so add fixture rows there when its values do not reach the new bound. Then edit the
function's line in `census_curated.txt` (the types fused today, the need) and regenerate, next
section.
Check (**JVM**): `build/sbt 'catalyst/testOnly *VarkaCoverageSuite'` with no environment
variable, then `python3 dev/varka_census.py --check`. The suite fails while an expression class
the compiler matches has no documented row, so this step cannot be skipped.
Other suites read the same rows. One of them, `VarkaCoverageCompositionFuzzSuite`, checks rules over
the whole table, among them that a row reads at most one of the filtered column types (BOOLEAN,
TINYINT or SMALLINT, DECIMAL): `CAST(y1 AS DECIMAL(5, 2)) < d9` fails it and `CAST(y1 AS DECIMAL(5,
2)) < 1.25` does not. `dev/varka_ops/pre-pr.sh` runs its per-row tests, about a minute and a half,
whenever the coverage rows change (`coverage_reader_cmd` there has the command); the other readers
run on CI.

**8. Add a benchmark case,** if the function is meant to be fast: a performance claim traces to
a committed results file. `dev/varka_bench_ids.sh <Class>` (**JVM**) prints the taken case ids
and the next free one. A new family gets its own class. `skills/benchmarking.md` says how the
results files are made (on GitHub's runners, through the `benchmark.yml` workflow, once the
branch is pushed) and how to read a move; `git ls-files 'sql/*/benchmarks/<Class>-*'` lists a
class's files.
Check (**JVM**): `dev/varka_emit.sh "<expression>" --table`, the op counts the plan registers.

**9. Write down what it taught you,** if it will outlive the row: a new `##` section in the
right file under `sql/varka/skills/`, then `dev/varka_toc.py SKILLS.md --from sql/varka/skills`.
Check: `dev/varka_toc.py --check SKILLS.md --from sql/varka/skills` exits 0 (no JVM).

**10. Close it out:** "Closing a row" below. A fan-out task does not: it ends at `ready`
("A fan-out task" below), and the lead opens its pull request.

## Regenerating the generated files

`dev/varka_regen_generated.sh --all` (**JVM**) rewrites, in the order they read each other:
`types.tsv`, `fuzz/types.tsv`, the cast tables (`plans/m9/casts_fused.tsv`, `casts_suites.tsv`,
`casts.tsv`), `coverage.json` with the generated blocks of `docs/sql-varka.md` and the two-lane
census `plans/m8/results/VARKA-612-refused.txt`, `width_audit.json`, `emitted_bytes.json`, and
last `plans/m9/census.tsv`.
`python3 dev/varka_generated_merge.py --list` prints the list. Done when the script prints
`varka regen: done`; then read `git diff`, see that only your rows moved, and commit the files.

- **No argument or `--all`.** With no argument the script regenerates only what the merge driver
  recorded as owed by the last merge; the runs that a pull request needs take `--all`. When to run
  it, and the commit's subject: `dev/varka_ops/AGENTS.md`, "Three regenerations". `--all` skips the
  JVM steps when nothing they read changed and says so; `--dry-run` prints the steps and runs no
  sbt.
- **Never wrap it in the heavy lock.** It starts sbt under the machine's heavy lock
  (`VARKA_HEAVY_LOCK`, else `~/proj/.varka-locks/heavy.lock`) by itself; a caller that holds
  that lock blocks it forever.
- **What it does not cover.** `width_audit.json` is one CPU's record (`host.cpu` in the file):
  on any other CPU the script skips it and prints that it is still owed on its host.
  `operator_census.json` is not in the list: `ADDING_A_TYPE.md` step 12 has its command.
  `SKILLS.md` is step 9's.
- The map of the code base (row 706 of `m8/PLAN.md`) lists every generated file.

## Closing a row

The scripts are in `dev/varka_ops/`; `README.md` there is the flow and `AGENTS.md` the rules.
Each prints its usage when run with no argument. `<w>` is the worktree's directory name.

1. **Mark the row, in the row's own pull request.** Fill the plan file's outcome and open the
   row's text in `m<k>/rows/<n>.md` with its state in bold (`**Done**`, `**Done in part**` or
   `**Started**`, saying what is left). `python3 dev/varka_plan_lint.py --offline` (no JVM, done
   at `0 finding(s)`) fails a row that has a `[VARKA-<n>]` commit and no state; CI runs it.
2. **Commit.** `dev/varka_precommit.sh --install-hook` once per clone installs the hooks.
3. **Check.** Merge `origin/master` and reread each changed file. CI compiles and tests the
   change: `dev/varka_ops/AGENTS.md`, "CI is the gate, not the laptop".
4. **Review.** `/code-review high` on the branch, however small the diff, one round of fixes for
   the findings you verify, then
   `dev/varka_ops/mark-reviewed.sh <w> high <findings-file>`.
5. **Open the pull request.** Never `git push` by hand.
   `dev/varka_ops/open-pr.sh <w> <branch> <absolute-body-file> <lock-name> "[VARKA-<n>] <goal>"`
   checks the title and body (`dev/varka_msg_check.py pr`: the headings of
   `.github/PULL_REQUEST_TEMPLATE`, under 1000 counted lines), refuses a head no
   recorded review covers or a body that does not record the review, pushes to the fork remote and
   opens the pull request on `vecbricks/varka`. `<lock-name>` names a lock file under the ops home's
   `locks/`. A later fix goes out with `dev/varka_ops/push-ci.sh <w> <branch> <pr>`.
6. **The option matrix.** The Build runs the suites at the defaults only. `push-ci.sh` arms the
   waiter that dispatches the matrix after the Build and posts its link on the pull request;
   after `open-pr.sh` start it by hand: `dev/varka_ops/start-waiter.sh <pr> <build-run> <branch>`.
7. **The merge is the owner's.** A code pull request is merged by the owner, not by its author.
   The row is done when it is merged with a green Build and a green matrix.

## A fan-out task

The coordinator writes the card, `sql/varka/plans/m9/fanout/<id>.txt` in the milestone in
flight, one `key: value` a line, and renders the plan beside it. The builder follows the plan,
never pushes and opens no pull request. The lead gates and reviews the branch, opens the pull
request, and writes the ledger's line in a plan-only pull request of its own. `sql/varka/plans/TEMPLATE_FANOUT.md` is the text that
every plan shares, and `sql/varka/plans/m9/VARKA-658.md` the design. Each command below is
`dev/varka_fanout.py <command>`; all but `oracle` start no JVM.

| command | what it does |
| :--- | :--- |
| `plan <card> --write` | renders the plan from the card and the template; `plan <card> --check` says whether the committed plan is still what the card and the tree give |
| `files <card>` | writes the census's lines and the matrix skips that the plan gives; the coverage rows are written by hand |
| `scope <card>` | prints each changed file with its class in the plan, and fails on a file the plan does not name |
| `oracle <card>` | **JVM.** Says whether the task is done: the steps `card`, `scope`, `fused`, `regen`, `suites`, `checks` and `bench`, stopping at the first that fails; on success it prints `fanout: PASSED <id> tree <tree> in <n> s`. It takes the heavy lock itself |
| `ready <card> --body-file <file>` | says whether the head is the tree the oracle passed on and the body file carries its line; the builder stops here |
| `ledger [--summary]` | the lead's table, one line a pull request; `--summary` counts what the cheaper models built |

Exit status: 0 passed, 1 a check or a step failed, 2 a usage error or a card that does not parse.
The entry `abs` over an `INT` is the worked example: its card and plan are
`sql/varka/plans/m9/fanout/VARKA-621-abs-int.txt` and
`sql/varka/plans/m9/fanout/VARKA-621-abs-int.md`, and the oracle's runs on it, with their times,
are in `sql/varka/plans/m9/results/VARKA-658-oracle.txt`.

## Declining is a feature

Every stage may refuse: the compiler an expression, the emitter a shape, the kernel a batch
whose values leave the range it proved. Each falls back to Spark and the answer stays right.
Write the refusal as deliberately as the acceptance, and test it.
