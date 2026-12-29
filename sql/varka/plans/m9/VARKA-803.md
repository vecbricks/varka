# VARKA-803: The lane-type switches behind Lane

## 1. Where this came from

Row 803, filed on 21 December 2026 by the owner's answer 5(a) to the review at milestone 8's
close (`m8/PLAN.md` 14.5, item 14): "the per-lane facts those switches compute become methods of
the lane, or one visitor". **Done when** "a lane added in a test needs edits in `Lane` alone, and
the bytes oracle is unchanged". The row was filed to run before row 662. It now runs before row
661, the first that adds the nanosecond timestamp types, after row 807 (section 8). That order
is the owner's of 23 December 2026 (`m9/PLAN.md`, #2335). It builds on `VARKA-474.md` 2.1
(`Lane.of` became an exhaustive switch) and `VARKA-475.md` 4, rule 2 ("lane facts, not lane
branches").

Two corrections to the row, both from section 2:

- Its counts are of `case` arms by text. 5 of `VarkaConditionCompiler`'s 14 are a switch over
  `VarkaTypeId` (lines 304-312), not over a lane, and 1 of `VarkaVectorIR`'s 13 is another enum.
- "Rows 660 and 662 add a representation" adds no lane. Row 660 is a census decision, row 662 a
  measurement, and row 699's struct is a long and a short, both lanes that exist. No planned row
  of milestone 9 that the author read adds a `LaneType`. The row's value is that four copies of
  one fact become one, and that a check keeps it so.

## 2. The admission check, done

Run on `b9236404ffb`. A **site** is a place in main code that branches on which lane it holds.

| what | command | output |
| :--- | :--- | :--- |
| `case` arms naming a lane, main codegen | `git grep -E "$a" -- $C \| wc -l` | 137, in 15 files |
| of them in `Lane.java` | `git grep -cE "$a" -- $V/Lane.java` | 23 |
| lines comparing with a lane constant | `git grep -E "$c" -- $D \| wc -l` | 240, in 34 files |
| lines asking `isFloating` and the like | `git grep -E "$p" -- $D \| wc -l` | 116, in 20 files |
| lines testing a width in place of a lane | `git grep -E "$w" -- $D \| wc -l` | 25, in 9 files |
| test files with such `case` arms | `git grep -lE "$a" -- 'sql/*/src/test/*.java' \| wc -l` | 18 |
| files naming the public enum | `git grep -l 'VarkaVectorIR\.LaneType' -- sql \| wc -l` | 137 |

The variables, for a bash shell:

```
C=sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen
V=$C/varka
D="sql/catalyst/src/main/java sql/core/src/main/java"
a='case (BYTE|SHORT|INT|LONG|FLOAT|DOUBLE)\b'
c='(==|!=) *(VarkaVectorIR\.)?(LaneType|Lane)\.(BYTE|SHORT|INT|LONG|FLOAT|DOUBLE)\b'
p='\.(isFloating|isNarrow|isWiderThan)\(\)?|::(isFloating|isNarrow)'
w='(bits\(\)|\.bits) *[!=]= |localWidth *[!=]='
```

Arms also match switches over other enums, so the **switches** were counted by parsing each
`switch` and keeping those whose labels are all lane names: **30 in main code, 5 of them in
`Lane.java` and 25 outside, in 12 files** (and 48 in 14 test files; the grep's 18 also match
switches over type ids). The parser was a throwaway; 803b commits its successor. The 25, sorted
by need. C is `codegen`, V is `codegen/varka`.

Find a site by its member; line numbers are of `b9236404ffb`. The files named for the IR's records
are those after row 807's split (`VARKA-807.md` 3.1, on branch `varka-807`). The plan holds if 807
is deferred: `GuardedRange`, `InRanges` and `CanonicalBits` are then in `VarkaVectorIR.java`, and
so are all five of its counted switches of 3.2.

### 2.1 A fact of the lane, computed here (12: the switch goes)

| file:line | member | the fact |
| :--- | :--- | :--- |
| V `VarkaTypes.java:527` | `integralRange` | the lane's min and max |
| C `VarkaNodeCompiler.java:1478` | `tryNegation` | the min (has a `default` arm) |
| C `CompiledVarkaProjection.java:94` | the constructor's stride | bytes a row, `bits() / 8` |
| V `Analysis.java:1973` | the range guard's message | the lower-case name |
| V `VarkaCondNodes.java` | `InRanges`, the range set's message | the lower-case name |
| C `VarkaConditionCompiler.java:1316` | `sparkEqualityKey` | floating bits to a value and back |
| C `VarkaConditionCompiler.java:1697` | `constantCompare` | the value of floating bits |
| C `VarkaConditionCompiler.java:1732` | `floatingBits` | a double as the lane's bits |
| C `VarkaNodeCompiler.java:1692` | `nanSlot` | NaN as the lane's bits |
| C `VarkaIntegralCastCompiler.java:221` | `test`, the zero literal | `bitsSlot`'s table, at 0 |
| V `VarkaVectorWalk.java:1194` | `emitReinterpret` | the lane's reinterpret call |
| V `VarkaVectorWalk.java:2697` | `laneBitsTable` | the lane's bit table's name |

The min and max are written four times: `Lane.java:172`, `VarkaTypes.java:527`,
`VarkaNodeCompiler.java:1478`, and as a ternary at `VarkaRangeAnalysis.java:280`. The integral
twin of a floating lane is written three times: `emitFromLong`, `CanonicalBits.lane()`
(`VarkaHashNodes.java`) and `emitCanonicalBits` (`VarkaHashLowering.java`).

`test` today refuses a floating operand (`VarkaErrors.illegalState("a floating operand: ...")`),
and `bitsSlot` accepts one. So `test` keeps that refusal behind `isFloating()`, with the same
words, before it calls `bitsSlot(0, ...)`.

### 2.2 Emit code that differs by lane (2: the switch moves into `Lane.java`)

| file:line | member | gains by moving? |
| :--- | :--- | :--- |
| V `VarkaVectorWalk.java:1868` | the canonical NaN push | yes: it sits beside `pushZero` |
| V `VarkaVectorWalk.java:2611` | `emitFromLong`'s integral lane | yes: one line over the twin |

Of 2.1, `emitReinterpret` and `laneBitsTable` also emit per lane and move the same way. The
conversion chain of `emitShapeConversion` (`VarkaVectorWalk.java:1222-1233`) is no switch, but a
new lane needs an arm there that no compiler asks for. It moves into `Lane.java` whole.

`dev/varka_members.py` gives the members moved from or edited in `VarkaVectorWalk.java`:
`emitReinterpret` 1189-1201, `emitShapeConversion` 1203-1244, `emitFromLong` 2589-2671 and
`laneBitsTable` 2695-2704.

### 2.3 A decision of one family (11: stay)

| file:line | member | what it decides |
| :--- | :--- | :--- |
| C `VarkaDecimalCastCompiler.java:217` | `integralDigits` | `forType` precision: 3, 5, 10, 20 |
| C `VarkaDecimalCastCompiler.java:480` | `valueDigits` | a lane value's digits: 3, 5, 10, 19 |
| C `VarkaRoundingCompiler.java:588` | `digits` | largest `k` of `10^k`: 2, 4, 9, 19 |
| C `VarkaNodeCompiler.java:952` | `bitGet` | which operand compiler `bit_get` takes |
| C `VarkaNodeCompiler.java:1714` | `bitsSlot` | which literal table holds a lane's bits |
| C `VarkaIntervalCompiler.java:779` | `scaledHalfUp` | how an interval's floating factor is read |
| V `Analysis.java:1854` | `analyze` | which nodes a kernel driven at this lane admits |
| V `VarkaKernelPlan.java:967` | `longNarrowRole` | the long lane's role for a narrowing |
| V `VarkaConversionNodes.java` | `GuardedRange.bitsOf` | a guard's bound to bits, `float` checked |
| V `VarkaConversionNodes.java` | `GuardedRange.valueOf` | and back |
| V `VarkaTypes.java:306` | `sparkValue` | the Java box of Spark's value, the registry's own fact |

The three digit tables look alike and are three facts. `GuardedRange`'s two conversions validate as
they convert, which `floatingBits` does not. `bitsSlot` keeps its switch: a width test would give
a new lane the int table without a word from the compiler.

### 2.4 The lines that are no switch

Of the 240 comparison lines, 56 pick a value (`git grep -E "$c" -- $D | grep -cE '\?|"'`). Four
are copies of a fact this row moves, and join it:

| file:line | today | becomes |
| :--- | :--- | :--- |
| V `VarkaDivisionLowering.java`, `emitDoubleConvert` | `L2D`, `D2L` picks | `conversionName` |
| V `VarkaSameAnswer.java`, `isNaN` | NaN of the bits, by lane | `floatingValue` |
| V `VarkaHashLowering.java`, `emitCanonicalBits` | `INT_VIEW` or `LONG_VIEW` | the integral twin |
| V `VarkaVectorWalk.java`, `emitFromLong` | `l2i`, then `i2s` or `i2b` | `l2i`, `narrowScalar` |

`INT_VIEW` and `LONG_VIEW` are `MethodTypeDesc.of` of the int and long vector classes, so the
twin's `MethodTypeDesc.of(vector)` is equal to them.

The rest of the 56 stay, as do the multi-line picks: which node to build (`WidenLane`,
`NarrowLane`, a lane for a literal), cost weights, a rendering's `:long`, a message, a cast's
float steps, and the narrow-lane pairs of 3.5. The predicates (`isFloating`, `isNarrow`) pick in
the same ways. The width tests pick nothing: they are guards. One site is silent for a new lane
and stays: `VarkaTypes.java:347-353`, the guarded inverse of the box at line 306, whose `default`
answers empty.

**What the check would have rejected:** moving the guards. Most sites of this row's subject are
guards, not switches, and a method on the lane would only rename them.

### 2.5 Recounted on master at the build

Read on `674eae7c474` (27 December 2026), after rows 807 and 653 landed.

- Rows 807's split is as section 2 named it. The line numbers of 2.1 to 2.4 are of the old
  tree; the members are all where the tables put them.
- The 30 switches, 5 of them in `Lane.java` and 25 outside, stand. The 25 are in **13** files, not
  12: 2.1's eight and `VarkaDecimalCastCompiler`, `VarkaRoundingCompiler`,
  `VarkaIntervalCompiler`, `VarkaKernelPlan` and `VarkaConversionNodes`.
- `floatingBits` had a third caller the table did not list: the `<=> NaN` arm of
  `VarkaConditionCompiler`, which now calls `LaneType.floatingBits`.
- Row 682's branch (`varka-682a-node`) adds no lane switch in its zone files.

What differs from section 3 as built:

- `integralRange` and `tryNegation` take the refusal of `LaneType.minValue`, whose words are
  `integralRange`'s; `nanSlot` takes `floatingBits`'s. No test reads them (3.1).
- 803a leaves 11 lane switches outside `Lane.java` and `LaneType`, in 8 files (prediction 2).

Which suite reaches each moved member (risk 1):

| member | reached by |
| :--- | :--- |
| `Lane.emitReinterpret` | `VarkaMathExactSuite`, `VarkaMathCompilerSuite` |
| `Lane.pushNaN` | `VarkaEmitterCanonicalFloatSuite` |
| `Lane.bitsTable`, the twin in `emitFromLong` | `VarkaMaskFromWordSuite`, the bytes file |
| `Lane.conversionName` | `VarkaEmitterFloatingCastSuite`, `VarkaEmitterDivisionSuite` |
| `CanonicalBits`, `emitCanonicalBits` | `VarkaEmitterHashSuite` |

## 3. The design

### 3.1 Where a fact lives

`Lane` is package-private in `codegen.varka` and holds Class-File and Vector API descriptors. The
compiler families sit one package up and name only `VarkaVectorIR.LaneType`. So:

- a fact about **values** is a method of `LaneType`;
- a fact about **emitted code** is a member of `Lane`.

New on `LaneType`, each with no `default`:

```java
/** The lane's most negative value; refuses a floating lane. */
public long minValue();          // by kind: -1L << (bits - 1)
/** The lane's largest value; refuses a floating lane. */
public long maxValue();          // -(minValue() + 1)
/** v's raw bits at this floating lane; refuses an integral one. */
public long floatingBits(double v);
/** The value those bits hold, as a double; refuses an integral lane. */
public double floatingValue(long bits);
/** The integral lane of this width: FLOAT gives INT, DOUBLE gives LONG, else this. */
public LaneType integralTwin();
```

The name and the byte width need no new method: `name().toLowerCase(Locale.ROOT)` and
`bits() / Byte.SIZE` give today's strings and numbers. No test asserts a refusal message of a
switch that goes (nine fragments grepped in the test sources); a caller that keeps a refusal of
its own keeps its words.

Moved into `Lane.java`, bodies unchanged, messages unchanged:

```java
void emitReinterpret(CodeBuilder cb);                 // refuses BYTE and SHORT, as today
void pushNaN(CodeBuilder cb, VarkaVectorIR node);     // the node is named in the refusal
String bitsTable();                                   // "BYTE_BITS" ... "LONG_BITS"
static String conversionName(Lane from, Lane to);     // the chain; refuses other pairs
```

`Lane`'s constructor reads `laneType.minValue()` and `maxValue()` for its `Integral`, which
removes its own switch at line 172. `emitFromLong` takes
`Lane.of(lane.laneType.integralTwin())`.

### 3.2 The check

`dev/varka_new_lane.py --check` stays. The sites it walks today (registry admission, warm-up,
fuzz leaf, benchmark, coverage column, census) are not per-lane facts and do not move. It gains:

- `LANE_SWITCHES`, a table of file name to count, each line with a comment naming the decisions.
  After the moves: `VarkaVectorIR.java` 3 (the `LaneType` methods), `VarkaConversionNodes.java` 2
  (the bounds; without 807, `VarkaVectorIR.java` 5 and no line for this file),
  `VarkaDecimalCastCompiler.java` and `VarkaNodeCompiler.java` 2 each, and one each in
  `VarkaRoundingCompiler.java`, `VarkaIntervalCompiler.java`, `Analysis.java`,
  `VarkaKernelPlan.java` and `VarkaTypes.java`. `Lane.java` is not limited.
- It scans the main Java of `codegen` and of `sql/core`'s `execution`. It fails on a count that
  differs from the table, and on a lane switch with a `default` arm, `Lane.java` included.
- Its own planted cases run first on every `--check`, as `dev/varka_push_check.py --self-test`
  plants. The docs job and catalyst's first share run `--check`, and so does `sql`'s first share:
  a change to `sql/core` alone runs no catalyst job. The pre-commit hook runs it too.
- A lane switch is one whose labels are lane names, or `LaneType` or `Lane` type patterns, beside
  `null` and `default`; an unguarded pattern is a `default` arm. A switch over another enum with
  the same names is left out when its file names no lane (so an Apache Spark sync cannot fail the
  check over a Parquet file), when the selector shows the other type, or by a `NOT_LANE` entry,
  keyed by file and member.

`VarkaIntervalCompiler.java:779`'s `default` becomes `case BYTE, SHORT, INT, LONG`.

### 3.3 Rejected

- **One visitor** (`LaneVisitor<T>`, six methods a use). The compiler's check is the same as a
  switch's, each decision moves away from its family, and it adds lines. No two sites share a
  visitor's body.
- **Make `Lane` public and put every fact there.** It exports Class-File and incubator types to
  the compiler's package.
- **Merge `LaneType` into `Lane`, or move it beside `Lane`.** 137 files name
  `VarkaVectorIR.LaneType`; row 807 is moving that file at the same time.
- **A table (`EnumMap`) of facts.** It gives up the compile error for a missing lane.

### 3.4 Is the "Done when" reachable?

No, not as written, for three reasons:

1. A Java enum cannot gain a member in a test, and the member of `LaneType` is not in `Lane.java`.
2. The 11 decisions of 2.3 must ask a new lane for an arm. Removing that needs a `default`.
3. Tests hold 48 lane switches of their own (the reference evaluator must not share the
   emitter's facts), and the script's sites need a new lane too.

Proposed wording, for the lead to put in the row:

> **Done when** each fact and emit form that `VARKA-803.md` 2.1, 2.2 and 2.4 list for moving is a
> member of `LaneType` or `Lane`; `dev/varka_new_lane.py --check` lists by file every switch over
> a lane, outside `Lane`, in the main Java of `codegen` and of `sql/core`'s `execution`, and fails
> on an unlisted one or a `default` arm; and the emitted bytes and the shape hashes are unchanged.

A new lane then edits: the `LaneType` member and its three methods, `Lane.java`, its
`VarkaLaneArrow` entry, the arms of the 11 decisions (the compiler or Error Prone names them), the
test switches, and the sites the script walks. Nothing names a missing arm of the conversion
chain: it is no switch, and refuses only at emit time. The same holds for a guard or a pick of 2.4.

### 3.5 What is deliberately unchanged

- The comparisons, predicates and width tests of section 2, but the four copies of 2.4.
- The three digit tables, the two bound conversions, the boxing in `VarkaTypes`.
- The narrow-lane ternaries (`"B2I"` or `"S2I"`, `byteAt` or `shortAt`): a choice between two
  lanes, inside code only a narrow lane reaches.
- `VarkaTypes`, `VarkaTypeId` and `VarkaLaneArrow`'s switches over type ids (rows 474 and 494).
- Every test-side switch. No node, no op count, no emit option changes.

## 4. Files

| part | file | what | counted lines |
| :--- | :--- | :--- | :--- |
| 803a | `VarkaVectorIR.java`, `VarkaCondNodes.java`, `VarkaHashNodes.java` | methods, users | 70 |
| 803a | `Lane.java` | four members moved in; one switch out | 75 |
| 803a | `VarkaVectorWalk.java` | four blocks out, one shortened, callers | 80 |
| 803a | `VarkaConditionCompiler.java`, `VarkaNodeCompiler.java` | six switches out | 70 |
| 803a | eight other main files of 2.1 and 2.4 | one call each | 60 |
| 803a | `VarkaLaneTypeSuite.scala` | each method against a hand table, all lanes | 50 |
| 803b | `dev/varka_new_lane.py` | the table, the scan, the plants | 90 |
| 803b | `dev/varka_precommit.sh` | `lane_inputs` covers every scanned file | 6 |
| 803b | `ADDING_A_TYPE.md`, `.agents/tools.md` | what the check now holds | 20 |
| 803b | `VarkaIntervalCompiler.java` | the `default` arm | 4 |

The eight other files: `VarkaTypes.java`, `CompiledVarkaProjection.java`, `Analysis.java`,
`VarkaRangeAnalysis.java`, `VarkaIntegralCastCompiler.java`, `VarkaHashLowering.java`,
`VarkaDivisionLowering.java`, `VarkaSameAnswer.java`.
803a is about 410 lines, 803b about 120. Both are well under 1000.

## 5. Tests, and what each is for

- `VarkaEmittedBytesSuite` under `VARKA_BYTES_REGEN=true`, then `git status --porcelain
  sql/varka` prints nothing: the emitted classes are the same bytes. A diff of the committed file
  without the regeneration proves nothing. The command still holds after row 653 makes the file a
  view over records. It pins 4 and 16 int lanes (128 and 512 bits), not 256.
- `VarkaShapeCacheSuite`: no shape hash moves. `laneTag`, which feeds it, is not touched.
- `VarkaLaneTypeSuite`, new cases: min, max, the twin and the floating round trip for every
  lane, with NaN and both zeros, and each refusal. It catches a derived number that is wrong on a
  lane the bytes never reach.
- The emitter and compiler suites, unchanged: a fold or a NaN canonicalisation that changed its
  literal fails there.
- **The check that fails if the refactoring is undone:** `dev/varka_new_lane.py --check`. A lane
  switch written back into a family raises a count; a `default` arm fails by itself. It does not
  see an `if` chain or a copied constant; review does (section 7).

No fixture moves.

## 6. The measurement

No benchmark: identical bytes are identical kernels (`VARKA-159.md` 2).

### 6.1 Predictions, registered before the run

1. The bytes file and every shape hash are unchanged at both parts.
2. 803a leaves 11 lane switches outside `Lane.java` and `LaneType`, in 8 files, from 25 in 12.
   803b's scan, run on `b9236404ffb`, finds the same 25 as 2.1 to 2.3.
3. 803a is under 450 counted lines and 803b under 160.

## 7. Risks

1. A moved arm the bytes file never reaches (a reinterpret, a floating bit table, anything only
   at 256 bits) could change unseen. The bodies move unchanged and the emitter suites run
   them; the author has not checked
   which arms the bytes file covers. The part states, per moved member, the suite that reaches it.
2. `floatingBits(Double.NaN)` must give `Float.floatToRawIntBits(Float.NaN)` at `FLOAT`, where
   today `nanSlot` passes the float constant. A test case in 803a asserts it.
3. `dev/varka_new_lane.py` reads `enum LaneType {...;` and each `Lane` constant's first two
   arguments by regex. A bare upper-case constructor argument would read as a lane. The plan adds
   no argument and no constant.
4. javac does not check a `switch` statement for missing enum cases. Error Prone's
   `MissingCasesInEnumSwitch` does, and `dev/varka_errorprone.sh` turns no check off and runs
   with `-Werror`. Read from the script, not run here. The moved statement switches keep all arms.
5. A new lane still falls silently into the `else` of the 240 comparisons. This row does not
   change that, nor `VarkaTypes.java:347-353`, and the proposed wording does not claim to.
6. The counts per file let one listed switch be replaced by another unseen. A list by member name
   would not survive a rename better than a count; the review reads the table's comment.

## 8. Sequencing

The order of the refactoring rows is 642, 807, 803, 804 (`m9/PLAN.md`, #2335).

1. **803a**, the moves. Commands:
   `build/sbt catalyst/compile`;
   `VARKA_BYTES_REGEN=true build/sbt 'catalyst/testOnly *VarkaEmittedBytesSuite'`, then
   `git status --porcelain sql/varka` (empty);
   `build/sbt 'catalyst/testOnly *VarkaShapeCacheSuite *VarkaLaneTypeSuite *VarkaEmitter*
   *VarkaExpressionCompilerSuite *VarkaTypesSuite *VarkaDecimalCastTableSuite
   *VarkaRangeAnalysisSuite *VarkaSameAnswerContractSuite'`;
   `dev/varka_new_lane.py --check`; CI's Error Prone step.
2. **803b**, the check and the recipe, after 803a. Commands:
   `dev/varka_new_lane.py --check` (exit 0); the same with one switch planted on a copy in the
   scratch directory (exit 1); `dev/varka_precommit.sh`.

Beside other rows:

| row | shared files | so |
| :--- | :--- | :--- |
| 807 (IR split) | the IR's files, `dev/varka_new_lane.py`, `ADDING_A_TYPE.md` | 807 first |
| 653 | `dev/varka_new_lane.py`, `varka_precommit.sh`, `ADDING_A_TYPE.md` | parts A1, A2 first |
| 661 | `VarkaConditionCompiler.java`, `VarkaTypes.java`, the recipe | 803 first |
| 804 (math table) | none planned: `VarkaMathPort.java`'s lane guards stay | 803 first |
| 642 (options), 646 (plan rows) | none | can run beside |

807 moves the records to new files, so 803a is branched after it merges. Parts B to F of row 653
wait for rows 654 and 656 (`VARKA-653.md` 12) and merge in either order with this row.

### 8.1 Open questions

1. **The "Done when" wording.** Recommendation: take 3.4's text.
2. **Is the row still worth building, with no new lane in the milestone?** Recommendation: yes.
   It is about 500 lines, removes four copies of one range and three of the twin, and the check
   holds it for row 661's and row 699's builders.
3. **Order against 807.** Recommendation: after it. If 807 is deferred, 803a can go first: its
   edits of `VarkaVectorIR.java` outside `LaneType` are one line in `InRanges` and one in
   `CanonicalBits.lane()`.
4. **The narrow-lane ternaries.** Recommendation: leave them (3.5).

## 9. Outcome

803a built on `varka-803-lane-table` (27 December 2026): the facts and emit forms of 2.1, 2.2 and
2.4 are members of `LaneType` and `Lane`. javac and scalac pass on the laptop; the bytes file, the
shape hashes and the suites are CI's to verify.

803b built on `varka-803b-lane-check`, on top of 803a: `dev/varka_new_lane.py --check` lists 14
switches over a lane outside `Lane.java` (3 of `LaneType`'s and the 11 of 2.3), and
`VarkaIntervalCompiler`'s `default` arm is gone. Run on `674eae7c474`, the scan finds 25 and both
`default` arms (prediction 2); a switch planted in a copy of the tree makes it exit 1.

*29 December 2026.* 803a and 803b merged as #2417 and #2439; the fork's Builds and full option
matrices are green, so the bytes file, the shape hashes and the suites are verified.
