# Reviewing a Varka change

**Run `/code-review high` on every branch before it opens**, the author's own included, however
small the diff looks: one review, one triaged fix round (`dev/varka_ops/AGENTS.md`, "Review once,
then stamp"). An agent asked to review a branch runs it too, before its own pass, unless it is
itself running inside `/code-review`, which never starts another: the cold review trial of 29
November 2026 skipped it because the diff looked small.

**Name the target.** From a worktree, pass `/code-review high` the worktree's path, its branch
and its base (`origin/master`): run bare from another directory, it reviews that directory's
checkout, the main one's `master`, and finds nothing (part 357b1's builder, 29 November 2026).
After the fix round, stamp the head it produced:
`dev/varka_ops/mark-reviewed.sh <worktree-dir> high <findings-file>`; the file holds the findings
and what was done with each, or "no findings".

Beside the tool's findings, check these, which a diff does not show by itself:

- **The oracle.** What the test compares the kernel with: Spark's own row engine, the
  `VarkaReferenceEvaluator`, or a reference library (`vfdlibm`, `StrictMath`). An exact-parity
  claim needs bit equality against the code Spark runs, on inputs that reach every branch of it
  (the special values, the boundaries of each reduction, a sample beyond them), not a tolerance.
- **The planted fault.** A test of a test's power plants a fault (a `FloatingFault`, the other
  class's method) and asserts the differential fails. Check what it does when its premise is
  false, when the planted fault changes no answer on this JVM: it must fail, or check that there
  is nothing to catch against a measured fact (as `otherClassIsCaught` does, below), never pass
  by finding nothing to catch unchecked. The 29 November review found that `tanh`'s planted call
  differs only with the libm intrinsic on (`-XX:+UnlockDiagnosticVMOptions
  -XX:-UseLibmIntrinsic`, a diagnostic flag, gives 0 diffs; `plans/m8/READING_JDK.md`). Plant
  the fault, or revert the fix, yourself and rerun the one test; each JVM flag reaches the test
  JVM as its own `dev/varka_matrix.sh --jvm-arg`, never through `JAVA_OPTS` or `SBT_OPTS`.
- **The environment, probed, not assumed.** A test that depends on the JDK's version, the CPU
  and its instruction set, the JIT tier, an intrinsic (`UseLibmIntrinsic` moves `Math`'s
  answers) or the vector width derives the fact at run time, or names what it is pinned to and
  fails clearly elsewhere. #1847 hard-coded which functions' `Math` and `StrictMath` differ
  (`classesDiffer`): right on JDK 25, wrong for `sinh` on JDK 26. `VarkaMathExactSuite`'s
  `otherClassIsCaught` now compares the two methods on the sampled inputs and asserts against
  that (`plans/README.md`, "A part's build sheet", rule 7).
- **Generated files, by regenerating.** `coverage.json`, `emitted_bytes.json`,
  `width_audit.json`, the census and cast tables and the docs blocks are checked by running
  `dev/varka_regen_generated.sh --all` on the branch and reading `git diff`, not by reading the
  committed diff; `width_audit.json` only on its own host (`.agents/tools.md`).
- **Hand-kept lists.** The tables and prose that list what fuses (`plans/README.md`, rules 4 and
  8), and `skips.tsv` lines against the failures they cancel (`.agents/option-matrix.md`).
