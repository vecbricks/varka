# VARKA-807: The IR's nodes in a file for each family

## 1. Where this came from

Row 807 of `PLAN.md`, filed on the owner's word of 23 December 2026, from `m8/PLAN.md` 14.5
item 13 and `m10/SCOPE.md` items 47 and 74, of which it takes this one class. It is a move and no
redesign. **Done when** no node record is declared in `VarkaVectorIR.java`, the compiler still
names every switch that a new node needs, `emitted_bytes.json` and the shape hashes are
unchanged, and the tools and recipes name the new files. The plan answers first how a node is
named after the split.

Below, `IR` is
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaVectorIR.java`.

## 2. The admission check, done

### 2.1 The size

`wc -l` on `IR` gives 4983. It declares 73 records (`grep -cE '^  record ' IR`), with the sealed
interfaces `Cond` (line 874) and `Chrono` (3816). The records with their comments are 3135 lines.
`python3 dev/varka_members.py IR` lists every member with its lines.

### 2.2 How a node can be named: a javac probe (JDK 25.0.5, toy classes under /tmp)

The hope was to keep `VarkaVectorIR.X`: records in holder interfaces
(`interface CondNodes { record Not ... }`) that the sealed `IR` **extends**, so that it inherits
their member types. javac was probed alone and with Error Prone 2.50.0, the jars that
`dev/varka_errorprone.sh` pins, with `-Werror` as that script runs it (NullAway off).

| probed, with the holders extended | javac | Error Prone |
| :--- | :--- | :--- |
| `IR.Col` as a type, `new`, `instanceof` | compiles | **warning, fails** (`NonCanonicalType`) |
| `permits IR.Col` | compiles | **warning, fails** |
| `import p.IR.Col;` | error | - |
| `import p.IR.*;` then the simple name | error | - |
| `import static p.IR.Col;` | compiles | **error** (`NonCanonicalStaticImport`) |
| canonical `import p.CondNodes.Not;` | compiles | passes |
| a sealed family that extends `IR`, and `IR` extends it | error: cyclic | - |
| a sealed family only, a user writes `IR.Year` | error: cannot find symbol | - |

The same run without the `extends`, records in holders and canonical imports everywhere (`IR`'s
own `permits` and switches among them), compiles and passes with no finding.

So inheritance of member types carries `VarkaVectorIR.X` to expressions, patterns and static
imports, but not to a single-type import, which javac refuses: every import of a node changes in
any design. Error Prone compiles main sources only (`dev/varka_errorprone.sh`), where it refuses
each inherited name, so only Java tests could keep a qualified one. A family sealed under the IR
cannot also pass its names to it, which is a cycle.

A mixed state is legal: a toy with one record in a holder, a `Cond` record in a second, the rest
nested and an explicit `permits` passed Error Prone 2.50.0 with `-Werror`.

Not probed: scalac. It is not expected to see inherited Java member types, which would leave Scala
no old names either.

### 2.3 The three designs, counted

Node names only. Enum names such as `LaneType` do not move. `N` is the alternation of the 73
record names (`grep -oP '^  record \K\w+' IR | paste -sd'|'`).

    git grep -hE "^import [a-z.]*varka\.VarkaVectorIR\.($N|\*);" -- '*.java' | wc -l    # 1063
    git grep -lE "^import [a-z.]*varka\.VarkaVectorIR\.($N|\*);" -- '*.java' | wc -l    # 132
    git grep -hE "VarkaVectorIR\.($N)\b" -- '*.java' ":!$IR" | grep -vc '^import'     # 715
    git grep -hE "VarkaVectorIR\.(($N)\b|\{)" -- '*.scala' | wc -l                    # 152
    git grep -lE "VarkaVectorIR\.(($N)\b|\{|\*)" -- '*.java' '*.scala' ":!$IR" | wc -l  # 168

The 1063 imports are 489 lines in main trees, 565 in catalyst's tests and 9 in core's; 8 of them
are `VarkaVectorIR.*`. The 715 other Java lines are 409 in main trees and 306 in tests. 48 of the
168 files are in main trees.

These greps miss the Scala wildcard: 30 files import `VarkaVectorIR._`, and 28 of them name a
record by its simple name, 24 of them outside the 168. The move touches about 192 files. The
wildcard files need at most 248 added holder imports, an upper bound, since `And` or `Year` in one
may be Catalyst's.

| design | files | lines rewritten | verdict |
| :--- | ---: | :--- | :--- |
| D1: holders that `IR` extends, names kept | about 170 | 1063 + 152 | refused by Error Prone |
| D2: 73 top-level records | about 192 | 1063 + 715 + 152 | rejected |
| D3: holders, every use renamed by a script | about 192 | 1063 + 715 + 152 | **taken** |

D1 saves qualified uses only, never an import: at most the 715 Java lines, and the Scala ones only
if scalac sees the names (not probed). D2 is 73 new files, since a public record used outside the
package needs its own file. It has no family file, which the row asks for, and `And`, `Or`,
`Not`, `Year` and `Month` become top-level names beside Catalyst's and `java.time`'s.

Under all three, the permitted subtypes of a sealed type in an unnamed module stay in its
package.

### 2.4 Binary names

Under D3 a record's binary name changes from `VarkaVectorIR$IfElse` to `VarkaChoiceNodes$IfElse`
(under D2 it would be `IfElse`). Its simple name does not change.

| what | reads the binary name? |
| :--- | :--- |
| IR hash, shape text, `canonical`, `canonicalShallow` | no: hand-written tags |
| `boundedToString`, the cost features in `props()` | no: `getSimpleName()` |
| `hashOf`, `Interner` | no: components, and `Class` identity |
| emitted kernels, `emitted_bytes.json`, `coverage.json` | no: built from the above |
| JFR stacks, `dev/varka_jfr_ir_hash.py:55-61` | **yes** |
| `sql/varka/mutation/notes.tsv:10-11` (`$IfElse`) | **yes** |
| `sql/varka/mutation/verdicts.md`, 23 lines | yes; the next mutation run writes it |
| `sql/catalyst/benchmarks/*-probe.txt` | yes; past runs, left alone |

`git grep` finds no `getName` or `getCanonicalName` on a node class or on
`VarkaVectorIR*.class` under `sql/` or `dev/`.

### 2.5 The exhaustive switches outside `IR`

A pattern switch with no `default` is exhaustive over its selector's type. Paths are under
`codegen/`. None of these changes, apart from imports.

Over all nodes, main: `VarkaChronoCompiler:915`, `varka/Analysis:978` and `:1880`,
`varka/Slots:1806`, `varka/VarkaKernelPlan:964`, `varka/VarkaRangeAnalysis:293`,
`varka/VarkaSameAnswer:279`, `varka/VarkaVectorWalk:200`. Tests: `VarkaGuardSpecs:704`,
`VarkaIrGrammar:369`, `VarkaReference:96` and `:554`, `VarkaSmtNodes:205`,
`VarkaWordCensus:144`.

Over `Cond`, main: `VarkaConditionCompiler:412` and `:673`, `VarkaIntegralCastCompiler:280`,
`varka/VarkaDecimalIntArm:92`, `varka/VarkaVectorWalk:3124`. Tests: `VarkaReference:465` and
`:1099`.

Over `Chrono`: `VarkaReference:283`, in the tests.

Inside `IR` there are seven over all nodes: lines 194, 400, 461, 4146, 4273, 4798 and 4895. The
Scala matches are not checked by scalac for a Java sealed type, before or after.

## 3. The design

### 3.1 A holder for each family, and every use renamed

One public interface for each family, in the package. It is a namespace, not a type of the IR:

```java
public interface VarkaChoiceNodes {
  record IfElse(Cond cond, VarkaVectorIR thenNode, VarkaVectorIR elseNode, int hash)
      implements VarkaVectorIR { ... }   // the text as it is today, at the same indent
  ...
}

public sealed interface VarkaVectorIR
    permits VarkaChoiceNodes.IfElse, VarkaLeafNodes.ColumnRef, ...
```

`IR` imports the holders' records for its `permits` list and its switches. A user writes
`import ...VarkaChoiceNodes.IfElse;`, or `VarkaChoiceNodes.IfElse` where it was qualified. A
script makes the rewrite from the record-to-holder table, and adds the holder imports to the
files that import `VarkaVectorIR._` or `VarkaVectorIR.*`.

The families follow the lowering that owns each node, not the compiler's `VarkaFamily`, which
groups SQL functions. Lines include one blank line a record.

| holder `Varka...Nodes` | records | lines |
| :--- | :--- | ---: |
| Leaf | ColumnRef, DecimalColumn, DecimalWord, DecimalPair, LiteralSlot, WordConst (d) | 316 |
| Choice | IfElse, CondValue, BoolOutput, Greatest, Least | 138 |
| Conversion | GuardedRange, WidenLane, NarrowLane, ConvertLane, ReinterpretLane | 372 |
| Decimal | WidenDecimal, InterleaveDecimal, WideMul, ScaleDown, PairMul | 285 |
| Division | ConstDivide, BoundedDivide, FloatRemainder | 306 |
| Int | IntArith, IntNeg, BitOp, BitCount | 215 |
| Hash | HashStep, CanonicalBits | 84 |
| Math | MathUnary, Fma, TableLookup, MathBinary, MathFinish | 290 |
| Rounding | RoundToIntegral, RoundToScale, CanonicalFloat | 188 |
| Date | GuardedDay, AddDays, SubDays, DateDiff, DayOfWeek, WeekDay (a) | 237 |
| Chrono | AddMonths, MakeDate, Year, Month, DayOfMonth, Quarter, DayOfYear (b) | 289 |
| Cond | Compare, NullSafeEqual, BoolColumn, CondConst, BoolCompare, CondIf (c) | 488 |

(a) also DayOfWeekIso, NextDay, ThursdayOf. (b) also LastDay, TruncDate, TruncDateDynamic,
WeekOfYear. (c) also BoolNullSafeEq, And, Or, Not, CrossLane, IsNotNull, IsNull, InRanges.
(d) also NullValue.

**The three private checks.** The records call `requireInt` (20 times), `requireSameLane` (14)
and `requireNarrowOrInt` (once). An interface has no package-private member, so they move to a
package class, and the records import them:

```java
final class VarkaNodeChecks {
  static void requireInt(String what, VarkaVectorIR... children)
  static void requireNarrowOrInt(String what, VarkaVectorIR child)
  static void requireSameLane(String what, VarkaVectorIR first, VarkaVectorIR... rest)
}
```

`hashOf` and `boundedToString` are public already. Every other `private` member inside a record
(in `GuardedRange`, `ConstDivide`, `TableLookup`) is used only by its own record. Inside a moved
record only javadoc changes: a link to a member of the IR, or to a record of another holder,
needs the new name (49 records hold 88 links to other records).

### 3.2 What is deliberately unchanged, or should not move

* The enums, `LaneType` first. They are what nodes share; `LaneType` alone is named in 137 files.
* `Cond` and `Chrono`. They are types that signatures name, not node records. Their `permits`
  lists name the holders' records.
* The seven switches in `IR`, `canonical`, `childrenOf`, `withChildren`, `sameStructure`,
  `Interner`, printing. `IR` is left at about 1800 lines.
* `VarkaVectorWalk` and `VarkaDecimalCompiler`: milestone 10.
* The `docs/img/varka/varka-ir-*` drawings: they use simple names.
* `dev/varka_new_lane.py`: it reads only `enum LaneType` from `IR` (line 85) and
  `VarkaVectorIR.LaneType` from `Lane.java`. Both stay. The same holds for the lane regex in
  `dev/varka_precommit.sh:657`.
* Item 47's per-node classes: a redesign, not this row.

### 3.3 Registered op counts

None. No kernel changes.

## 4. Files

Sites that read the IR by path or by name. The tools change first (part a, or 682a under option
(a) of 8), to accept either name while the move is half done:

* `dev/varka_push_check.py:501`: rule R1 reads records from `IR` only. Read the holders too, or
  a moved record silently has no registry check.
* `dev/varka_push_check.py:104` and `:310`: `IMPLEMENTS_IR` gains `Chrono`; `BUILT` must match
  `new VarkaChoiceNodes.IfElse(`.
* `VarkaEmitOptionClassSuite.java:306`: it looks for `"new VarkaVectorIR." + node`. Unchanged,
  it would stop finding qualified builders and the check would weaken without failing.
* `VarkaEmitOptionClassSuite.java:317`: `builders.remove("VarkaVectorIR.java")` must remove the
  holders too, or a record's own `of` counts as a builder.
* `VarkaEmitOptionClassSuite.java:328-343`: `irTypeExists` reads `IR` by path; search the
  holders too.
* `dev/varka_jfr_ir_hash.py:24,55-61`: match `VarkaVectorIR\$` and `Varka\w+Nodes\$`.
* `sql/varka/mutation/notes.tsv:10-11`: the new class in the descriptor, with the Choice move.
* `sql/varka/ADDING_AN_EXPRESSION.md:17,120,145`: a node goes in its holder, plus `permits`.
* `sql/varka/ADDING_A_TYPE.md:40`: the leaves are in `VarkaLeafNodes`.
* `sql/varka/MAP.md:139,199`: the holders, and the new line count.
* `VarkaNodePropsSuite.java:100-108`: the new check (5).
* `VarkaProofFiles.java:357` and `VarkaDecimalCastProofFile.java:201` write
  `VarkaVectorIR.ConstDivide` into `sql/varka/proofs/long_divide.smt2` and `decimal_divide.smt2`.
  The part that moves `ConstDivide` changes all four:
  `VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'` rewrites the two
  `.smt2` files (not run for this plan).

`dev/varka_precommit.sh:657` needs nothing (3.2). `coverage/emitter.md` is generated. `README.md`
line 520 and `WALKTHROUGH.md` still point at the right file.

Seven plans are written against the class as it is and owe a correction: `VARKA-682.md`, `684`,
`685`, `686`, `688`, `689` and `690`. `VARKA-657.md`, `657-PARTS.md` and `678.md` also name
nodes. In row 682, `ToLocal` goes in a new `VarkaZoneNodes`, `Zoned` stays nested in `IR` like
`Cond`, and the premise greps at lines 451-465 change. Row 690's `ToInstant` and `ToInstantKept`
go beside `ToLocal`. The lead adds the corrections before 682a is built.

14 Scala files under `sql/catalyst/src/test/scala/.../codegen/` name a node qualified or in
braces, except the last: `VarkaExpressionCompilerSuite`, `VarkaGeneratedClassLoaderSuite`, and in
`varka/` `VarkaCompilationWatchSuite`, `VarkaCoverageCompositionFuzzSuite`, `VarkaCoverageSuite`,
`VarkaEmitOptionSuite`, `VarkaEmitterBudgetSuite`, `VarkaIrFuzzSuite`, `VarkaLaneTypeSuite`,
`VarkaMemorySanitizerSuite`, `VarkaShapeCacheSuite`, `VarkaSpeciesGuardSuite`,
`VarkaWidthAuditProbe`, and core's `VarkaRangeFilterFusionSuite`. Their brace imports are split
by holder. The wildcard files of 2.3 overlap this list and add 24 files to the move.

## 5. Tests, and what each is for

* **The layout check, new, in `VarkaNodePropsSuite`.** It walks `getPermittedSubclasses` with the
  suite's `leaves`. Every leaf's enclosing class must have a simple name `Varka...Nodes`. It fails
  if a record is declared in `IR` again, or nowhere in a family. Until the last move it lists the
  records still in `IR`.
* `VarkaEmittedBytesSuite`: no byte moves. `git diff --exit-code sql/varka/emitted_bytes.json`.
* `VarkaShapeCacheSuite`: the committed shape hashes are not edited.
* The compiler's exhaustiveness: in part a, add a record to a holder and to `permits` with no
  switch arm; `catalyst/compile` must fail and name the switches. Then remove it. No part adds a
  `default`.
* The pure move, run by the builder and the reviewer on each commit of 807b:

      norm() { git diff -U0 origin/master -- '*.java' '*.scala' | grep "^$1[^$1]" | cut -c2- |
        grep -v '^import ' | sed -E 's/Varka[A-Za-z]+Nodes/VarkaVectorIR/g' | sort; }
      diff <(norm -) <(norm +)

  It may print only headers, the holder's braces, rewrapped lines, javadoc links and split Scala
  imports, beyond the tool edits of part a.
* `python3 dev/varka_push_check.py --self-test`, with a new case for a record in a holder.
* `dev/varka_errorprone.sh` and `dev/lint-java`: canonical names and no unused import.
* `build/sbt catalyst/doc`: the javadoc links still resolve (`m5/VARKA-159.md` 3.2 held the
  javadoc build as an oracle; the command was not run for this plan).

## 6. The measurement

None: the bytes oracle shows that no kernel changes, so no benchmark runs.

### 6.1 Predictions, registered before the build

1. `emitted_bytes.json` and every shape hash are unchanged after 807a and after each commit of 807b.
2. 807a stays under 1000 counted lines, and 807b is within a fifth of 11,000.
3. `IR` ends between 1700 and 1900 lines.

## 7. Risks

1. Holder names are longer than `VarkaVectorIR` in places, so lines rewrap and the move grows. The
   cap does not bind 807b; 807a holds only what the table gives it.
2. A check passes for lack of anything to read (4). Part a changes the tools before any user of
   them moves, and adds the self-test case.
3. The move conflicts with an open change to a user of a node, so 807b is run and merged in one
   sitting. No open pull request touched `IR` on 24 December 2026.
4. Rows 30 and 577 have unmerged branches that add records: `varka-30b2-r` (+95 lines,
   `IntDivide`) and `varka-577b2-remainder-arm` (+93, `PairRemainder`), both from November. They
   are carried over, not merged first: the new records go in `VarkaDivisionNodes`, and their
   uses are rewritten by the script. Those branches are stale against master already.
5. Git blame on a record starts at the move. `git log -S'record IfElse'` still finds its history.

## 8. Sequencing

**Changed on 26 December 2026**: 807a with Choice came to 1592 counted lines, the script alone to
555, so the move of Choice is the first commit of 807b.

**Decided** (the owner, 24 December 2026): option (b) of the open question. 807a comes first and
all the records move in one scripted pull request, 807b, before row 682, with the size cap waived
for 807b. The table's later lines are the order in which the script moves the families, one commit
each, and not pull requests. The whole move is about 11,600 counted lines, the table's sum.

Each commit compiles. A commit moves its records and rewrites every use of them; a name cannot be
staged. Counted lines are added plus removed, under the cap of `dev/varka_msg_check.py`, which has
no exception for a move; 807b's red size step is accepted under the owner's waiver, as the sync's
was, and its push skips rule R4 of `dev/varka_push_check.py`, whose other checks are then run by
hand. The estimate is twice the records' lines plus twice each line that names them, plus 40; a
line two records share counts once.

| part | records moved | counted, est. |
| :--- | :--- | ---: |
| 807a | checks, tools, layout check, recipes, the move script | 890 |
| 807b, first commit | Choice | 820 |
| 807b, commit 1 | Leaf: ColumnRef, DecimalColumn, DecimalWord | 770 |
| 807b, commit 2 | Leaf: the other four | 690 |
| 807b, commit 3 | Conversion: GuardedRange, WidenLane, NarrowLane | 840 |
| 807b, commit 4 | Conversion: the other two; Decimal: WidenDecimal, InterleaveDecimal, WideMul | 840 |
| 807b, commit 5 | Decimal: ScaleDown, PairMul | 420 |
| 807b, commit 6 | Division | 820 |
| 807b, commit 7 | Int | 850 |
| 807b, commit 8 | Hash; Math: MathUnary, Fma, TableLookup | 810 |
| 807b, commit 9 | Math: the other two; Rounding: RoundToIntegral, RoundToScale | 740 |
| 807b, commit 10 | Rounding: CanonicalFloat; Date: GuardedDay to DayOfWeekIso, seven | 780 |
| 807b, commit 11 | Date: NextDay, ThursdayOf; Chrono: AddMonths to Quarter, six | 790 |
| 807b, commit 12 | Chrono: the other five; Cond: Compare, NullSafeEqual, BoolColumn | 850 |
| 807b, commit 13 | Cond: CondConst to Not, seven | 810 |
| 807b, commit 14 | Cond: the other four; `MAP.md`; the layout check's last list removed | 720 |

807a and 807b are serial, after the sync: each edits `IR`'s `permits` list and shares users.

Commands for 807a and for 807b's head, from the worktree's root:

    build/sbt catalyst/Test/compile sql/Test/compile
    build/sbt 'catalyst/testOnly *VarkaNodePropsSuite *VarkaEmittedBytesSuite
      *VarkaShapeCacheSuite *VarkaEmitOptionClassSuite *VarkaWithChildrenSuite
      *VarkaIrFuzzSuite *VarkaLaneTypeSuite *VarkaEmitCostSuite'
    python3 dev/varka_push_check.py --self-test
    dev/varka_errorprone.sh
    dev/lint-java

(one `testOnly` line in the shell). CI runs the rest and the matrix.

**Beside the other rows** (the order is 642, 807, 803, 804). 807 touches about 192 Java and Scala
files by their imports, so it shares files with most rows that touch Varka code.

* 642: nothing found in its plan beyond shared suites; check `VarkaEmitOptionClassSuite` and
  `VarkaEmitOptionSuite` when it is built.
* 646: nothing. Side by side.
* 653: `dev/varka_push_check.py` (another line) and `ADDING_A_TYPE.md`. Side by side; whoever
  merges second merges master first.
* 803: `IR`. Its `LaneType` methods, and lines 1348, 1363 and 3005, which are inside
  `GuardedRange` and `CanonicalBits`; `ADDING_A_TYPE.md`. After 807.
* 804: `MathFn` in `IR` and the math records; `ADDING_AN_EXPRESSION.md`. It had no plan to read.
  After 807.

### Open questions, each with a recommendation

1. **When and how the 73 records move.** What the split buys row 682 is little: 682a edits `IR`
   for `Zoned`, `permits` and the seven switches in any case, and only the record of `ToLocal`
   goes elsewhere. Of the 32 non-merge commits to `IR` from 1 to 24 December, 27 touched a record
   and 19 touched code outside the records (by line spans, so approximate). `m9/PLAN.md` puts
   807 before 682, on the path that sets the milestone's length.

   * **(a) Only `VarkaZoneNodes`, made by row 682a; the 73 records move later.** Not chosen: it
     reverses the owner's order of 23 December 2026, 807 before 682.
     682a also carries the tool edits: `varka_push_check.py` (rule R1, `IMPLEMENTS_IR`, `BUILT`),
     the three sites of `VarkaEmitOptionClassSuite`, `varka_jfr_ir_hash.py`, the two `ADDING_*`
     recipes and `MAP.md`. The size of these is not estimated. The records move in a quiet
     window as one scripted pull request, which needs the cap exception of (b). Row 807 stays
     open until then, and `m9/PLAN.md`'s order changes.
   * **(b) Chosen by the owner on 24 December 2026: one scripted pull request after part a, before
     682.** It needs the cap exception, which he gave for this pull request: the size step of the
     Build's `lint` job is red and is accepted, and no tool is changed. Row 682 waits for both
     pull requests. The review is the script rerun and the command of section 5.
   * **(c) The 15 serial parts.** No exception. Row 682 waits for 15 pull requests and their CI,
     and each part conflicts with open changes to users of its nodes.

2. **Keeping `VarkaVectorIR.X` by turning off `NonCanonicalType`.** Recommended: no. It is a
   house rule that no check is turned off, and it would keep no import, only qualified uses
   (2.3).
3. **The family table of 3.1.** Recommended as it is. `VarkaCondNodes` is the largest at 488
   lines and stays one file.

## 9. Outcome

### 9.1 Part 807b: all the families moved (26 December 2026)

Built on `varka-807b` from master at `f274d3fccf6`: twelve commits, one per family of 3.1, each
the output of `python3 dev/varka_move_nodes.py <Family>` alone, then one commit of hand edits.
`VarkaVectorIR.java` declares no record (73 before). Running the script again with `all` moves
nothing and changes no file.

**Sheet refresh.** The IR was 4,946 lines at the base, not the 4,983 of 2.1, and held the same
73 records. The order of section 8 was taken by family, one commit each, not in its 14 halves.

**Checked here**, with the plain JDK and the jars already on the machine, not by sbt:

* javac over the Java of the varka packages, after each family and after the hand edits, gives
  the same errors as over the base. All of them come from jars and classes older than the base.
* The Scala of catalyst's codegen suites and core's range filter suite compiles; scalastyle
  passes on every changed Scala file.
* With a record added to `VarkaHashNodes` and to `permits` but to no `switch`, javac names the
  switches that lack it, in main and test sources. The record was then removed.
* The pure move: with imports, holder names, comment markers and white space set aside, each
  changed file has the same tokens before and after each of the twelve commits, and the IR and
  the holders together hold the same tokens, but for the holders' own heading. Two commits add
  one `VarkaVectorIR` each, a javadoc link to a member of the IR from a moved record.
* The command of section 5 prints more than that. Its output was sorted into kinds for all
  twelve commits, and nothing is left over: the holders' license, package, comment and braces;
  the continuation lines of braced Scala imports, at the top of a file or inside a body, which
  its `^import` filter does not see; the entries dropped from `STILL_IN_THE_IR`; and lines
  rewrapped under 101 columns.

**Hand edits**, which the script does not make: seven comments that name a record in code font
(it rewrites javadoc links only); the line in `long_divide.smt2`, `decimal_divide.smt2` and
their two generators that names `ConstDivide`, the four together; `MAP.md`, `ADDING_A_TYPE.md`
and `ADDING_AN_EXPRESSION.md`; and the list of records still in the IR, with the script's code
that rewrote it. The layout check now requires every record to be in a `Varka...Nodes` file.

**Left as they are:** the names in `sql/varka/mutation/verdicts.md` (the next mutation run writes
it) and one string of `varka_push_check.py`'s self-test, which tests the old name on purpose;
`sql/varka/coverage/emitter.md`, a measured snapshot that has no rows for the family files until
`dev/varka_gen_coverage.sh` next runs.

**Predictions of 6.1.** 1, `emitted_bytes.json` and the shape hashes unchanged: **open**, it
needs `VarkaEmittedBytesSuite` and `VarkaShapeCacheSuite` in CI; no commit edits the file or a
committed hash. 2, sizes: **held**, 807a merged at 924 counted lines, and 807b counts about
11,900, within a fifth of 11,000. 3, the IR ends between 1,700 and 1,900 lines: **held**, 1,797.

*29 December 2026.* Merged as #2381. Prediction 1 of 6.1 holds: `VarkaEmittedBytesSuite` and
`VarkaShapeCacheSuite` passed in CI (the Varka suite jobs of run 51941049925 and option matrix
51955900448 of the fork), and no commit edits `emitted_bytes.json` or a pinned hash.
