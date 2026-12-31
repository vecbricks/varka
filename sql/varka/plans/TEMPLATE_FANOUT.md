# {{id}}: {{title}}

*A fan-out task of row {{row}} of milestone {{milestone}}
(`sql/varka/plans/m{{milestone}}/PLAN.md`, section 2.7). `dev/varka_fanout.py plan` wrote this
plan from the card `{{card}}`. Every decision of the task is in this file; the pages it
sends you to are listed in section 0, in reading order, with what to take from each. A pilot's
card of a merged entry: {{merged}}.*

You fuse the pairs of section 1 and nothing else. You are done when the oracle of section 4
prints `fanout: PASSED {{id}}`, the command of section 8 prints `fanout: READY {{id}}`, and you
have sent the report of section 8. You do not push and you open no pull request: the lead does
both. Where a step cannot be done as it is written, stop and report (section 7). Decide nothing
yourself.

## 0. Before any edit

**Read, in this order.**

1. This file, whole.
2. `docs/sql-varka.md`, its section "Glossary" alone: take the meaning of *lane*, *lane type*,
   *word*, *epilogue*, *fused kernel*, *literal slot*, *decline*, *ghost fallback* and *range
   guard*.
3. `sql/varka/ADDING_AN_EXPRESSION.md`, its steps 3 to 7: take where a family compiler, the
   emission walk and a coverage row are. Its commands are not yours: yours are in section 4.
4. `sql/varka/.agents/java.md`, `sql/varka/AGENTS.md`, its section "Processes: started, waited
   on and stopped by PID, never by pattern", and the root `AGENTS.md`, its section "Code
   Standards". Section 6 below quotes the rules you are most likely to break.

**What those files say that is not for you.** This task ends at `READY`. Do not push. Do not
open a pull request. Do not run `gh`. The root `AGENTS.md`'s section on pull requests is for the
lead, not for this task. So are its sections "Pre-flight Checks" and "Investigations", the
section "Pull requests: reviewed by their author before they open" of `sql/varka/AGENTS.md`,
and all of `dev/varka_ops/AGENTS.md`. Where one of them tells you to ask the user, to push to a
fork, to run `gh pr create` or to review with `/code-review`, this plan says otherwise, and for
this task this plan wins: you ask nobody, your branch and your worktree are the "Set up" lines
below, the lead reviews, and your last command is section 8's.

**Words this plan uses.**

- *To fuse* an expression: to make the compiler build a node for it, so that it runs in a fused
  kernel. *To decline*: to refuse it with a reason; Spark's row engine then answers.
- *The row engine*: stock Spark's evaluation, one row at a time. It is the reference.
- *LEGACY*, *ANSI*, *TRY*: Spark's three ways to treat an overflow or a bad value: wrap or
  return null, raise an error, return null. A node's `Overflow` mode is `WRAP`, `FAIL` or `NULL`.
- *A coverage row*: one SQL expression in the list of what fuses. Its *domain* is the predicate
  inside which the kernel answers; outside it the batch goes to the row engine.
- *The census*: the list of Spark's functions with the types each is fused over.
- *The lead*: the agent that gave you this task, reviews it and opens its pull request.

**Set up,** from the repository's root:

    git worktree add --no-track -b {{branch}} ../{{branch}} origin/master && cd ../{{branch}}
    dev/varka_precommit.sh --install-hook
    python3 dev/varka_fanout.py plan {{card}} --check
    python3 dev/varka_fanout.py scope {{card}}

The `plan --check` line must print `fanout: {{plan}} is current`. If it prints `is behind its
card or the tree`, stop and report: the plan is stale. The `scope` line must print `fanout:
scope: 0 file(s), 0 not named by the plan`.

`origin` is the remote of `vecbricks/varka`, whose master the task starts from. `--no-track`
leaves the branch with no upstream: you never push it, and section 8's command refuses a
branch that has an upstream.

**The two lines before every JVM command.** Your shell may forget variables between commands.
So every command block of section 4 starts with these two lines; type them each time:

    export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 SPARK_LOCAL_IP=127.0.0.1
    LOCK="${VARKA_HEAVY_LOCK:-$HOME/proj/.varka-locks/heavy.lock}"

**Where the lead's brief allows no JVM,** you run no `build/sbt`, no regeneration, no oracle and
no `ready`, and nothing runs the last two for you later: GitHub runs the suites and the
regeneration after the lead pushes. This is what changes for you:

- You are done when the change is committed and the report of section 8 is sent.
- Leave the files of class `record` as they are. Leave out each census line of section 3 whose
  coverage row this task adds, too: the commit hook looks for the row in `coverage.json`, which
  has it only after the regeneration. Name both in the report as owed.
- Where the task edits `dev/varka_census.py`, run it: it needs no JVM, and it writes the files of
  class `census` and `casts`. If the hook still reports something, stop and report it.
- Read each changed file whole for its imports and types, since nothing compiles it here.
- Write `oracle not run, by the brief` in the field `Oracle failures`, and wherever section 8
  wants the `PASSED` or the `READY` line: in the body, and in the report, where the head commit
  stands beside it.

The laptop runs one heavy JVM at a time. Start every `build/sbt` command as `flock "$LOCK"
build/sbt ...`, so that it waits for its turn. Start `dev/varka_regen_generated.sh` and
`dev/varka_fanout.py oracle` with no `flock`: they take the lock themselves, and a second
`flock` around them never returns.

## 1. What to fuse, and what defines the answer

| pair | kind | where the census holds it |
| :--- | :--- | :--- |
{{units}}

Spark's class and the methods that define the answer. Read them under
`sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/` before you write code. The answer
of Spark's row engine is the reference: the kernel's answer equals it bit for bit, or the
kernel declines and the row engine answers.

{{spark}}

**The lowering.** {{lowering}}

## 2. The sibling to copy

{{sibling}}

It is the commit below. Read it with `git diff <its hash>^1 <its hash> -- <file>`, one file at a time. Copy
the shape of its arm from its main source, and the shape of your tests from the one test file
that is marked. Copy nothing from a file marked "do not copy" or "never".

{{sibling_files}}

## 3. The files, in order

Change these files and no other. The class says who writes a file: `edit`, `add` and `row` are
yours, by hand; `skip` and `curated` are written by the `files` command below, with the texts
below; `record`, `census` and `casts` are written by the regeneration inside the oracle, never
by hand; `plan` is this file, where you write section 9 and nothing above it.

For an `edit` or `add` file, "what goes in" has four parts: `where` is the place, `when` is
the condition under which the new code applies, `copy` is the existing code to model it on,
and `result` is what the new code does.

| # | file | class | what goes in |
| ---: | :--- | :--- | :--- |
{{files}}

**Start with one command.** It writes the census lines and the matrix skips below, word for
word, so that you type neither:

    python3 dev/varka_fanout.py files {{card}}

It prints `fanout: wrote <file>` for each file it changes. Then `git status --short` shows them.

**The coverage rows.** You write these by hand, in the table of `VarkaCoverageSuite` (the file
of class `row` above). Each row below goes after the last row of its family, the entry
`Family("<family>", ...)`, as a `Row(...)` with exactly the SQL, note, domain and executable
given, each a string literal: copy the form of a neighbouring row. If the table has no family of
that name, or the family's `predicates` flag does not suit the form given, stop and report.

{{rows}}

**The census.** In `sql/varka/plans/m{{milestone}}/census_curated.txt` exactly these lines
change. Each change adds the pair's type to the entry's fused types and row {{row}} to its
rows:

{{curated}}

**The matrix skips.** A pair whose operand or result is a `tinyint` or a `smallint` needs them. Its
coverage row has no kernel under `validityByWidth=false`, nor under `lanesOverride=16` where the
other type is on the 64-bit lane (`bigint`, `time`, `ntz`, `ltz`, `dt`, `double`, a `decimal`). The
tests that fail there are the row's `matches the row engine under both consumers` or, for a row
with a domain, `is answered inside its domain ...`. If section 1 has such a pair and none is listed
here, stop and report.

{{skips}}

**The tests.** The task adds these tests, and the oracle fails while one of them is missing
from your change or did not run and pass. Each name is the name sbt's report gives the test,
character for character. `<method>()` is a JUnit `@Test` method. `<factory>():<sentence>` is a
test that a JUnit `@TestFactory` method makes, and `<method>(<parameter types>):<n>` is the
n-th case of a `@ParameterizedTest`: for these two you add the method, and the report makes
the rest of the name. Any other name, in a `.scala` file, is the sentence of a ScalaTest
`test("...")`, word for word:

{{tests}}

Put your compile tests (what compiles, what declines and why) and your answer tests in the
test files of the table above. Do not add a test to `VarkaExpressionCompilerSuite.scala`:
every task would edit that file. A suite this plan adds is a JUnit 5 class under `@VarkaSuite`,
and each `@Test` carries its sentence as a `@DisplayName`. A new file starts with the license
header of a neighbouring file of its type: copy it. Together the tests hold at least these
cases; the lead's review reads them, since the oracle checks only that the named tests exist
and pass:

1. each pair of section 1 compiles to a fused kernel;
2. the kernel's answer equals the row engine's over a batch that holds a null row, zero, the
   least and the greatest value of the operand's type and the values next to them, in LEGACY and
   in ANSI mode, and in TRY where the pair has a `try_` form, at a batch length that is no
   multiple of the lane count; and where an operand or the result is a 64-bit type (`bigint`,
   `time`, `ntz`, `ltz`, `dt`, `double`), at the default lane count, at two long lanes and at
   eight;
3. a batch with no live row runs and answers nothing;
4. one case for each decline of section 5, which asserts the reason's text.

**The benchmark.**

{{bench}}

For a named section, set its fusion class in the benchmark class to `Fusion.WHOLE` where the
files above say so. Run no benchmark: the lead dispatches it on the runners.

## 4. The commands, in order

1. While you work, compile, ask whether your rows fuse, and run your own suites:

        export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 SPARK_LOCAL_IP=127.0.0.1
        LOCK="${VARKA_HEAVY_LOCK:-$HOME/proj/.varka-locks/heavy.lock}"
        flock "$LOCK" build/sbt catalyst/Test/compile
        flock "$LOCK" build/sbt 'catalyst/testOnly *VarkaCoverageSuite -- -z "every documented expression compiles to a fused kernel"'
{{own_suites}}

   A ScalaTest run passes when sbt prints `Tests: succeeded N, failed 0`. A JUnit run passes
   when sbt prints `Passed: Total N, Failed 0, Errors 0, Passed N`. Run no other test of
   `VarkaCoverageSuite` here: the rest of it reads the records, which only the oracle writes.
2. Write section 9 of this file, the Outcome, now. It stands below the end marker and has a
   heading and three fields; keep the heading line and the three field names as they are, and
   write after each colon, on that line and on lines under it:
   - `- Built:` what you built, in two or three sentences;
   - `- Plan gaps:` each place where this plan was wrong or left you a choice, or `none`;
   - `- Oracle failures:` each oracle run that failed, with its step and your fix, or `none`.

   The oracle's `card` step fails with `section 9, the Outcome, is not written` and the reason
   while the heading is gone, a field is gone or a field is empty. After the oracle prints `PASSED`
   you change no tracked file: what you write later goes under `target/varka-fanout/{{id}}/`,
   which git ignores.
3. Commit your work. `dev/varka_precommit.sh` checks the staged files and prints one line a
   finding; fix each finding and run the three commands again until it prints none:

        git add -A
        dev/varka_precommit.sh
        git commit -m "[VARKA-{{row}}] {{title}}" -m "Generated-by: <your tool> (<your model>)"

   In the second `-m`, write the name of the tool you run in and of your model, as `Generated-by:
   Aider (Kimi K2.7 Code)`. Every commit message ends with exactly one such line and no other
   trailer; the commit hook refuses a `Co-Authored-By` line, a session link and a second
   `Generated-by` line.
4. Run the oracle. It is the one command that says the task is done:

        export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 SPARK_LOCAL_IP=127.0.0.1
        python3 dev/varka_fanout.py oracle {{card}}

   It runs seven steps and stops at the first that fails: `card` (this plan is current and its
   section 9 is written), `scope` (you changed only files of section 3, and each test of
   section 3 is in your change), `fused` (every coverage row compiles to a fused kernel),
   `regen` (the regeneration writes the records, and changes no file this plan does not name),
   `suites` (`catalyst/testOnly {{suites_catalyst}}` and, under `-Phive`, `sql/testOnly
   {{suites_sql}}`; then each test of section 3 must be in sbt's reports as passed), `checks`
   (the records, the house checks, the size, and the census counts each pair as fused) and
   `bench`. Each step prints `fanout: {{id}} step <name>: passed in <n> s`. On a failure the
   last line is `fanout: FAILED {{id}} at <step> in <n> s (logs under
   target/varka-fanout/{{id}})`: read the step's log, fix, add the failure and the fix to
   section 9, commit as in step 3 with the message `"Fix <step> of {{id}}"`, and run the oracle
   again. On success the last line is

        fanout: PASSED {{id}} tree <40 hex digits> in <n> s

5. Commit what the regeneration wrote, and check that the commit is the tree that passed:

        git add -A && git commit -m "Regenerate the records of {{id}}" -m "Generated-by: <your tool> (<your model>)"
        git rev-parse 'HEAD^{tree}'

   The second command prints the 40 hex digits of the oracle's line. If it prints others, you
   changed a file after the oracle: run the oracle again, and commit again.

## 5. The declines to keep

Each of these declines today and must still decline after your change, with this reason,
held by this test:

{{declines}}

## 6. The house rules that bind this change

From the repository's `AGENTS.md` files, word for word:

> Never remove, skip or weaken a failing test (`ignore`, `assume(false)`, `@unittest.skip`, or an
> expected value or golden file updated just to match), or mock the code under test, unless asked.

> Keep source lines within 100 characters; the linters enforce this for Scala, Java, and Python.

> Every new text file that `dev/.rat-excludes` does not already match needs the Apache License
> header, copied from a neighboring file of the same type

> **The Varka code carries no `TODO` or `FIXME` comments, and should not start.**

> **A comment describes the code as it is.**

> **Never kill by name pattern**

> **Never `git stash`.**

> **Write only inside your own worktree and scratch area.**

> **Never `git push` by hand.**

> **Never print the environment** (`env`, `printenv`, `set`): it holds tokens.

> The ghost fallback is a correctness contract: a Varka failure degrades to the
> row engine and never fails a query.

New code is Java 25 in the house style: a `record` for a data carrier, a `switch` with no
`default` over a sealed type or an enum, explicit imports, ASCII only. No allocation, stream,
lambda or boxing on a path that runs for each batch or each row.

## 7. What not to do

- No `git push`, no `gh pr create`, no comment on GitHub. The lead opens every fan-out pull
  request, after its own gate and review; a branch you pushed would start CI on a tree nobody
  reviewed.
- No new IR record, no new emit option, no change to a default, no new family.
- No coverage row that needs a `built` expression or is a math form (`math`): its task is no
  fan-out task. If section 3 seems to need one, stop and report.
- No edit of a file that section 3 does not list. `python3 dev/varka_fanout.py scope {{card}}`
  prints each changed file with its class, and `NOT NAMED` for a file you may not change.
- Not `sql/varka/plans/m{{milestone}}/PLAN.md` or a row's file: the lead keeps the row's
  status. Not the ledger: the lead writes your line.
- No record (`docs/sql-varka.md` is one), census or cast table edited by hand; no test removed or weakened; no benchmark
  run; no JVM started outside the lock.
- Also, for this task:

{{not_here}}

**When to stop.** Stop and report, with the command and its output, when: a check of section
0 fails; a pair cannot fuse as the lowering says; the oracle's `regen` or `scope` step names a
file this plan does not list; a test of another feature fails; the oracle fails twice at one
step for a reason you cannot fix inside section 3's files. A report is the right result then:
the task returns to the lead.

## 8. How to hand the task over

This task ends at `READY`. Do not push. Do not open a pull request. Do not run `gh`. The root
`AGENTS.md`'s section on pull requests is for the lead, not for this task. You write the pull
request's body, check it, report, and end your work.

1. Write the body to `target/varka-fanout/{{id}}/body.md`. Git ignores that folder, so the
   file does not change the tree the oracle passed on. It holds the five headings of
   `.github/PULL_REQUEST_TEMPLATE`, word for word and in order, each paragraph on one line.
   What goes under each:

   | heading | what you write under it |
   | :--- | :--- |
   | `### What changes were proposed in this pull request?` | one or two sentences: which pairs of section 1 now fuse, and how, from section 1's lowering in your own words |
   | `### Why are the changes needed?` | one or two sentences that open with the reason in plain words, not with a task number: what a query with these pairs paid before |
   | `### Does this PR introduce _any_ user-facing change?` | the sentence `No answer changes.` and one sentence that says which queries can now run in a fused kernel |
   | `### How was this patch tested?` | one sentence that names the tests of section 3; then, on a line of its own, the oracle's `fanout: PASSED` line, copied whole |
   | `### Was this patch authored or co-authored using generative AI tooling?` | your `Generated-by: <your tool> (<your model>)` line and nothing else |

   An example, the body of the task that fused `abs` over an `INT`. The tree, the seconds, the
   tool and the model are yours, not these:

        ### What changes were proposed in this pull request?

        `abs` over an `INT` column now fuses. The compiler builds the int negation's node with its `abs` flag, and the emitter lets the int lane reach the lanewise `ABS` after the compare against the least int.

        ### Why are the changes needed?

        An int `abs` in a projection or a filter sends the whole batch to the row engine today, while the same call over a bigint or a smallint fuses.

        ### Does this PR introduce _any_ user-facing change?

        No answer changes. A query with `abs` over an int column can now run in a fused kernel.

        ### How was this patch tested?

        The coverage row `abs(i)` is answered by the kernel inside its domain and declined outside it, in the coverage harness.

        fanout: PASSED VARKA-621-abs-int tree <40 hex digits> in <n> s

        ### Was this patch authored or co-authored using generative AI tooling?

        Generated-by: <your tool> (<your model>)

2. Check:

        python3 dev/varka_fanout.py ready {{card}} --body-file target/varka-fanout/{{id}}/body.md

   It must print `fanout: READY {{id}} head <the commit>`. Otherwise it prints one line a
   reason, each starting `fanout: ready: `, and above them the lines of
   `dev/varka_msg_check.py` for the body. Each reason names its own fix:

   | the reason | what you do |
   | :--- | :--- |
   | `<file> is changed and the plan does not name it` | the file is none of section 3: put it back as master has it (`git checkout "$(git merge-base HEAD origin/master)" -- <file>`, or delete it if you added it), then go back to section 4, step 2 |
   | ``the test `<name>` is not in the lines the change adds to <file>`` | the test of section 3 is missing or has another name: add it or rename it, then go back to section 4, step 2 |
   | `the worktree has uncommitted changes` | `git status --short` shows them; a file of section 3: go back to section 4, step 2; any other file: put it back with `git checkout -- <file>`, or delete it if it is new |
   | `the body holds <n> oracle line(s) of {{id}}, not one` | copy the oracle's last line into the body, once |
   | `the oracle passed on tree <a>, the head's tree is <b>` | a tracked file changed after the oracle: go back to section 4, step 4 |
   | ``the body needs one line `Generated-by: <tool> (<model>)` `` | write it under the last heading, once |
   | `dev/varka_msg_check.py pr failed` | read the `pull request body:` and `pull request title:` lines printed above it and fix the body as each says; a title's fault is the card's: stop and report |
   | `the branch has an upstream, <ref>` | run `git branch --unset-upstream`, then `ready` again |
   | `the branch is on <refs>: it was pushed` | a commit of this branch is on a remote. Stop and report the line (section 7): the lead decides. Write no `findings.md` and change none |
   | `findings.md says the lead pushed <commit>` | the first line of `findings.md` is the lead's, and it is wrong: stop and report the line |

3. Send this report to the lead, and stop:

        fanout: READY {{id}} head <the commit>
        branch: {{branch}}
        worktree: <the output of pwd>
        body: target/varka-fanout/{{id}}/body.md
        oracle: <the fanout: PASSED line>

**The fix round.** The lead reviews the branch, opens the pull request, and may give a
builder, you or another, the file `target/varka-fanout/{{id}}/findings.md` in this worktree.
Its first line, `pushed: <commit>`, is the lead's record of the head it pushed: `ready` reads
it, and you never write or change it. Under it is one finding a paragraph. Then:
fix each finding, or answer it in section 9 with your reason; add to section 9 what you
changed; commit as in section 4, step 3, with the message `"Address the review of {{id}}"`;
run section 4's steps 4 and 5 again; replace the `fanout: PASSED` line in the body; run
`ready` again; send the report again. One round: after it the lead merges, takes the task
over, or returns it.

