# VARKA-833: The compilers build rows, and the records move to the tests

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, section 3 of
`VARKA-827.md` (the table), of `VARKA-829.md` (the compile's table) and of `VARKA-832.md` (the way
into the emitter), and the repository's `AGENTS.md` files. Row G of `PLAN.md`; the design is that
plan's 3.1. The code was read at `3e7f493d8c8`; nothing was compiled or run. Milestones 9 and 10
change this code first, so every build sheet begins with B0.*

Fifteen parts in three groups. **833a to 833i** turn the compilers over, a family or two at a time;
they run beside rows 831 and 832. **833j to 833l** and **833o** prepare the tests and what only they
use, mostly by script. **833m** takes the records out of what main code does, and must win back the
compile time that rows 829 and 830 cost. **833n** moves the record files to the test tree. Then goal
G1 is met. No emitted byte changes.

## 1. Where this came from

A compiler family turns a Catalyst expression into nodes. Today it makes Java records; row 829 gave
each compile a `NodeTable` in its `DeclineSink`, into which nodes are loaded when a range is asked.
Row 832 makes the emitter read rows. What is between them still makes records: the compilers, the
compiled projection and the cache's key. `PLAN.md` 3.1 ends with "the records and the translator
move to the test tree", where 6,113 constructions go on using them.

## 2. The admission check, done

Read from the tree. `C` is the package `codegen`, `V` its package `varka`.

1. **How much.** Lines that build a node, name its type or ask its class, by file: `VarkaMathPort`
   653, `VarkaDecimalCompiler` 555, `VarkaConditionCompiler` 334, `VarkaNodeCompiler` 240,
   `VarkaTimeCompiler` 193, `VarkaIntervalCompiler` 190, `VarkaChronoCompiler` 187,
   `VarkaRoundingCompiler` 109, `VarkaMathCompiler` 104, `VarkaDecimalCastCompiler` 88, the other
   seven together 400. A converted line counts twice, so `PLAN.md`'s six parts cannot hold: the
   first two files alone are over 2,000 counted lines.
2. **How families meet.** Each has an entry `arm(expr, inputs, literals, sink)` that returns a
   `VarkaFamilyArm`, whose `compile()` gives `Optional<VarkaVectorIR>`. `VarkaNodeCompiler.FAMILIES`
   (`:240`) lists them. A family compiles a child through `VarkaNodeCompiler.compileNode` (`:300`)
   or `VarkaConditionCompiler.compileCond` (`:898`), together about 85 places. Leaves come from
   `sink.longSlot` (130 places), `intSlot`, `bitsSlot` and `columnRef`. A few helpers are called
   across families: `midnightOf`, `floorDivLong`, `ntzDay`, `admitted`, `arithOver`, `onIntLane`.
3. **Types that say "a condition".** Record components of type `Cond` cannot be given a value. A row
   is an `int`, so that check of the Java compiler is lost. `VARKA-827.md` 3.2 copies the checks
   that constructors *make*; this one they do not make.
4. **Literals are numbered as they are met.** `intern` gives a constant its slot at its first use.
   The order of evaluation inside an expression decides it, and the slot is in the text and the
   hash.
5. **Memos by object**: `VarkaConditionCompiler` (`:400`, `:453`, `:658`) and
   `DeclineSink.decimalConditions`, the latter by Catalyst expression, which stays.
6. **Readers of records in main that no row named**: `VarkaSameAnswer` (its part about nodes is
   called by tests only; `VarkaKernelRunner` mentions the class), `VarkaReproduction.java:317`,
   `VarkaSizeAdmission.java:146`, `VarkaShapeCacheImpl.java:534`, `PartialVarkaProjection.java:69`,
   `VarkaEvaluatorBase.java:551` (a text for a warning), `DecimalWords`, `VarkaMathDomain`,
   `VarkaMathHyperbolic`, `VarkaMathIntelSinCos`, and `VarkaEmitOption.readOnlyBy` (`:201`), which
   names a node by its class.
7. **Fourteen enums are nested in `VarkaVectorIR`** (`LaneType`, `Overflow`, `IntOp`, `CompareOp`,
   `MathFn`, `BitOpKind`, `HashMix`, `TruncLevel`, `RoundMode`, `ScaleMode`, `ScaleOut`, `Word`,
   `ScaleRound`, `Truth`). Main needs them after the records are gone, and with them a fifteenth,
   `PairMul.Sign`, and the constants of 2.10. They are named in about 220 lines of main and 460 of
   tests, 230 of those as Java imports. An import must use the name of the declaring type, so
   inheriting them would not save the imports.
8. **Tests call main with records**: `VarkaLoopEmitter.emit` 140 times, `VarkaKernelPlan` some 150,
   `VarkaMathPort` in 149 lines, most of them its constants, `VarkaEmitBudget`, `fitsBudgets` and
   others some 60. And they read `outputs()` of a compiled projection as records in a part of 480
   lines.
9. **Refusal texts** of `Analysis` print a node by its record's `toString` in bounded form.
10. **Constants that main reads from a record**: `DecimalColumn.MAX_LONG_PRECISION`
    (`VarkaTypes.java:697`, `DecimalWords.java:75`, `VarkaConditionCompiler.java:1119`,
    `VarkaTimeCompiler.java:284`, `VarkaDecimalCompiler.java:167`),
    `DecimalColumn.MAX_INT_PRECISION` (`VarkaDecimalIntArm.java:113`),
    `ConstDivide.EXACT_DIVIDEND_BOUND` (four compilers) and `RoundToScale.MAX_SCALE`
    (`VarkaRoundingCompiler.java:357`, `VarkaScaleRoundingLowering.java:88`).
11. **Factories on records**: `GuardedRange.floating`, `CanonicalFloat.of`, `TableLookup.of`,
    `MathFinish.unary` and `BoundedDivide.of`, which needs `BoundedDivide.magic`.
12. **`VarkaOperandPosition`** asks a record in `admits` (`:106`) and `restrictedOperands` (`:122`).
    The compilers call the first through `VarkaNodeCompiler.admitted` (`:1414`).
13. **Comments.** 78 lines of comments in main name a record or its file, most as `{@link}`. A link
    to a class of the tests breaks the documentation, and an import made for it the build.

Unmeasured: what the loads and the double keeping cost a compile now. Rows 829 and 830 name it.

## 3. The design

### 3.1 Rows in the compilers (833a to 833i)

**The type.** `Optional<VarkaVectorIR>` and `Optional<Cond>` become `Optional<Integer>`, `Pair` and
`Scaled` hold `int`s, a helper that always succeeds takes and returns `int`. The alternative, `-1`
for "declined", saves the box and makes every `map` and `flatMap` an `if`: three times the changed
lines, and a forgotten test. Boxes of small rows are cached by the JVM and the others are 16 bytes,
less than the record they replace. Two boxed rows are compared with `equals`, never `==`; 833a sets
`-Xep:BoxedPrimitiveEquality:ERROR` in `dev/varka_errorprone.sh` and sees it refuse a planted one.

**The builder.** `new IntArith(op, mode, x, y)` becomes `b.intArith(op, mode, x, y)`, with `b =
sink.nodes()`, the compile's one `VarkaNodeBuilder`. Arguments keep their order (2.4). `x instanceof
WidenLane w` becomes a question to `VarkaNodes.kind(t, x)`. The factories of 2.11 get twins on the
builder, `guardedRangeFloating`, `canonicalFloatOf`, `tableLookupOf` and `mathFinishUnary`, each in
the part of its first caller; `boundedDivideOf` has one from row 827.

**Conditions** (2.3). `VARKA-827.md` 3.2 has the builder refuse a value where the record's component
is a `Cond`. 833a shows by test 1 that it does, for every kind.

**The arteries turn first** (833a). `VarkaNodeCompiler.compileRow` and
`VarkaConditionCompiler.compileCondRow` hold the code, and `VarkaFamilyArm.compile()` gives
`Optional<Integer>`. `compileNode` and `compileCond` stay for families that still make records and
are one line: `compileRow(...).map(sink.rows()::record)`. In `FAMILIES` such a family is wrapped,
`ofRecords(claim)`, which loads what it returns. Leaves have two forms in the same way, `longSlot`
and `longSlotRow` and so on. When a family turns, its wrapper goes and its calls take the row forms.

**A helper that is called across families has one form, that of its own family.** The caller on the
other side converts at the call, with `sink.rows().row(x)` or `record(x)`. So no helper exists
twice, and the last conversion goes with the last record. `sink.rows()` remembers both ways by
object, so a crossing costs a lookup and no copy.

**Where the two large files are cut.** `VarkaDecimalCompiler`: 833e takes what stands before
`wideningProduct` (`:1605`), 833f the rest and `VarkaDecimalCastCompiler`. `VarkaMathPort`: 833h
takes what stands before `log1p` (`:1291`), so the helpers, `exp`, `expm1`, `log`, `log10` and
`pow`, with `VarkaMathCompiler`, and 833i the rest and the three small files. The port is made with
the compile's builder, `new VarkaMathPort(b, constants)`. While half a file holds records, the
halves meet as two families do.

**The root.** `VarkaExpressionCompiler` keeps rows; until 833m it gives the projection
`rows.record(row)` of each output.

### 3.2 Preparing the tests (833j to 833l)

- **833j, 833k: the enums leave.** A new main interface `VarkaIr` holds the fourteen, `LaneType`
  first and alone. A script does it, `dev/varka_move_enums.py`, written after
  `dev/varka_move_nodes.py`, which moved the records out of `VarkaVectorIR` in milestone 8: it cuts
  the enum with its comment and rewrites imports and qualified names in Java, Scala and the
  documents. It is deleted in 833k. 833k also moves `PairMul.Sign`, and gives the constants of 2.10
  their home in `VarkaIr`: `MAX_LONG_PRECISION`, `MAX_INT_PRECISION`, `EXACT_DIVIDEND_BOUND`,
  `INT_DIVIDEND_BOUND` and `MAX_ROUND_SCALE`. Main reads them there. The records keep their names
  for them, `MAX_LONG_PRECISION = VarkaIr.MAX_LONG_PRECISION`, so no test changes. `magic` moves to
  the builder, and the record calls it there.
- **833l: a test reads a compiled kernel through `VarkaRecords`**, a new test class:
  `List<VarkaVectorIR> outputs(CompiledVarkaProjection p)` and the same for a key. For now it
  returns `p.outputs()`.
- **833o: what only tests use, or what names a node by its class.** The part of `VarkaSameAnswer`
  that walks nodes (`IrRow`, `sameAnswer`, `openNaN` over a node and its front, about 110 lines)
  becomes the test class `VarkaSameAnswerNodes`; the Catalyst part and the shared walk stay.
  `VarkaEmitOption.readOnlyBy` names a `VarkaNodeKind`, and with it `VarkaMatrixRuns.java`.

### 3.3 Main without records (833m)

- `CompiledVarkaProjection` holds `NodeTable table` and `int[] outputs`. The table is the compile's
  and lives as long as the projection, dead rows included; `numOutputs()` replaces
  `outputs().size()`.
- `VarkaShapeKey` is made from the table and the outputs, and loses `outputs()`.
  `VarkaReproduction`, `VarkaSizeAdmission`, `VarkaShapeCacheImpl` and `VarkaEvaluatorBase` print
  through `VarkaRowText` from a table that `key.load` fills or that the projection holds.
- **The translator stays in main until 833n.** It is `VarkaRecordRows` (`VARKA-827.md` 3.3), and
  after this part only `VarkaVectorIR` calls it, which stays as long. `VarkaRecords` of the tests
  uses it too, instead of `p.outputs()`. `VarkaNodeRows` becomes public, for the interface below.
- `VarkaOperandPosition` keeps `admits(rows, row)` of row 829 alone; both record forms go.

- `boundedToString` in messages becomes `VarkaRowText.brief`. Only texts of internal errors change;
  no listed file has one, and the texts committed by row 830's test are changed by hand, each looked
  at.
- **How a test's record gets into main**, without rewriting 500 calls: one interface in main,

```java
/** A kernel output that is not in a table yet and can load itself. */
public interface VarkaTree { int load(VarkaNodeRows rows); }
```

  `VarkaVectorIR` extends it, with a default method that calls `VarkaRecordRows`: a class of main in
  this part, and both of them classes of the tests after 833n. The record forms of `emit`,
  `VarkaKernelPlan.of` and its questions, `weightOf` and `fitsBudgets` take `VarkaTree`, load it,
  and call the row form. Tests compile unchanged. Main reads nothing of the node but its row, so G1
  holds. The other way, a test class with twins of all these methods, is three pull requests of
  renamed calls. Methods that *return* records (`refusalsForTest`, `guardsForTest`) give rows and
  `VarkaRecords` translates.

### 3.4 The move (833n)

`git mv` of `VarkaVectorIR.java`, the 13 `Varka<Family>Nodes.java`, `VarkaNodeChecks.java` and the
translator `VarkaRecordRows.java` to the test tree, same package. They go together, since each names
the others. `VarkaNodeRows` loses its field for the translator and the five methods that pass on to
it. In the comments of 2.13 a `{@link}` to a moved class becomes `{@code}`, and an import that only
a comment used goes. `VarkaNodeProps` stays in main, for `VarkaNodeFacts`. What of the comments on
the records explains the emitter, and not the test's view, moves to the builder's method. `sql/core`
tests see the test classes of catalyst already.

**`class_digests.tsv` stays.** Rows 834 and 835 need it, and 835b deletes it (`VARKA-827.md` 3.3).

### 3.5 What is deliberately unchanged

What each family claims, declines and says. The numbers of columns and literals. The records
themselves, their checks and their text.

### 3.6 Registered op counts

None: no emitted code moves.

## 4. Files

| file | part |
|---|---|
| `C/VarkaNodeCompiler.java` (arteries, leaves), `VarkaFamilyArm.java` | a |
| `C/DeclineSink.java`, `V/VarkaNodeBuilder.java`, `VarkaNodeKind.java` | a |
| `dev/varka_errorprone.sh` | a |
| `C/VarkaConditionCompiler.java` | a (its entry), b |
| `C/VarkaChronoCompiler.java`, `VarkaTimeCompiler.java` | c |
| `C/VarkaIntervalCompiler.java`, `VarkaIntervalCastCompiler.java` | d |
| `C/VarkaNodeCompiler.java`, its arithmetic | d |
| `C/VarkaDecimalCompiler.java`, `V/DecimalWords.java` | e, f |
| `C/VarkaDecimalCastCompiler.java` | f |
| `C/VarkaRoundingCompiler`, `VarkaFloatingCompiler`, `VarkaHashCompiler`, both number casts | g |
| `V/VarkaMathPort.java` | h, i |
| `C/VarkaMathCompiler.java` | h |
| `V/VarkaMathHyperbolic.java`, `VarkaMathIntelSinCos.java`, `VarkaMathDomain.java` | i |
| `V/VarkaIr.java` (new), all users of the enums | j, k |
| `VarkaRecords.java` (test, new), its callers | l |
| `C/VarkaExpressionCompiler.java` | a |
| `C/CompiledVarkaProjection.java`, `PartialVarkaProjection.java`, `VarkaSizeAdmission.java` | m |
| `V/VarkaShapeKey.java`, `VarkaShapeCacheImpl.java`, `VarkaReproduction.java` | m |
| `V/VarkaOperandPosition.java`, `VarkaNodeRows.java`, `VarkaTree.java` (new) | m |
| `V/VarkaLoopEmitter.java`, `VarkaKernelPlan.java`: the record forms | m |
| `V/VarkaEmitBudget.java`: the record forms | m |
| `VarkaEvaluatorBase.java` (`sql/core`) | m |
| the 16 files of 3.4, comments (2.13), scripts and documents | n |
| `V/VarkaSameAnswer.java`, `VarkaEmitOption.java`; `VarkaMatrixRuns.java` (test) | o |

**The other files of main that name a record.** The grep of 833m's B0 was run on today's tree.
Beside the files above it prints these, and nothing else:

| files | what becomes of them |
| :--- | :--- |
| `V/Analysis.java`, `Slots.java`, `Lane.java`, `VarkaRangeAnalysis.java` | rows 829 to 832; then comments |
| `V/VarkaBodyEmitter.java`, `VarkaStripEmitter.java`, `VarkaVectorWalk.java` | the same |
| `V/VarkaBatchArgs.java`, `VarkaEmitCost.java`, `VarkaEmitTrace.java` | the same |
| `V/VarkaCompileObserver.java`, every `*Lowering.java` | the same |
| `V/VarkaTypes.java`, `VarkaScaleRoundingLowering.java` | a constant: k |
| `V/VarkaDecimalIntArm.java` | row 832, and a constant: k |
| `V/VarkaNodeProps.java`, `VarkaKernelRunner.java` (`sql/core`) | an enum: j, k |
| `V/VarkaDebugInfo.java`, `VarkaEmitOptions.java`, `VarkaFusedKernel.java` | comments: n |
| `V/VarkaTableLookup.java`, `VarkaValueRange.java`, `package-info.java` | comments: n |

**Hand-kept lists**, all in 833n but the first:

- `dev/varka_new_lane.py` (`IR`, `:59`) reads `LaneType` from its file: 833j;
- `dev/varka_push_check.py`: `IR_FILE`, `IR_HOLDER` (`:76`), `IMPLEMENTS_IR` and the path under
  which `REGISTRIES` looks for a new record; `dev/varka_precommit.sh:675`;
  `dev/varka_jfr_ir_hash.py:50`;
- `dev/varka_move_nodes.py` names the old tree: deleted, its job is done;
- `sql/varka/MAP.md`, `WALKTHROUGH.md`, `ADDING_AN_EXPRESSION.md` ("What a port touches": a kind in
  main and a record in test), `ADDING_A_TYPE.md`, `.agents/java.md`, `docs/sql-varka.md`,
  `README.md`: `git grep -n 'VarkaVectorIR\|Nodes.java' -- '*.md' ':!sql/varka/plans'`;
- `sql/varka/coverage/` and `sql/varka/mutation/verdicts.md` name classes; they are records of runs
  and are not edited.

## 5. Tests, and what each is for

**What stays byte for byte**: `emitted_bytes.json`, `coverage.json`, `width_audit.json`,
`operator_census.json`, `emit_cost_audit.json` (all in `sql/varka/`), the shape hashes, the
reproduction texts and `class_digests.tsv`.

| mistake | caught by |
| :--- | :--- |
| operands swapped, an operator or mode lost | `coverage.json`: the kernel's text and hash |
| a literal numbered earlier or later | the same: `lit:<n>` is in the text |
| an expression that now declines, or no longer does, or gives another reason | `coverage.json` |
| a slot passed as a row | the builder's checks; `coverage.json` |
| two rows compared with `==` | Error Prone; and only in kernels past 127 rows, so test 3 |
| a port's sequence changed | `VarkaMathPortSuite`, `VarkaPowPortSuite`, `VarkaSinCosPortSuite` |
| a bound noted twice or not at all | `VarkaExpressionCompilerSuite` |
| j, k: a name left behind | the compiler |
| j, k: an enum's constants in another order | the script moves the body as one block; the review |
| l: a call that reads another object's `outputs` | the compiler: the types differ |
| m: a key that loses a field, or tells equal kernels apart | `VarkaShapeCacheSuite`, both ways |
| m: a table and a row of two compiles mixed | `emitted_bytes.json`; `VarkaReproductionSuite` |
| o: `readOnlyBy` names the wrong kind | `VarkaEmitOptionSuite`; the matrix's choice of runs |
| m: a refusal's text that lost its node | row 830's committed texts, read one by one |
| n: a class of main that needs a test class | main's compile, alone; test 5 |
| n: a script that looks in the old place | the scratch commit of 8.6 |

New:

1. **"a condition is a condition"** (a), `VarkaNodeBuilderSuite`: for every component of type `Cond`
   of every record, found by reflection, the builder refuses a value there. It fails for a method
   without the check.
2. **"a turned family answers what it answered"** (a to i), in `VarkaFamilyChainSuite`: for each row
   of the coverage table the compiled outputs, as `VarkaShapeKey` cells, and the declines, against a
   hash a family, constants of the suite, committed in 833a from the old code. The cells come in
   walk order, so a family that makes its rows in another order passes. 833m deletes the hashes with
   the last record: rows 834 and 835 add rows to the cells on purpose. `coverage.json` holds the
   text, which leaves out three fields (`VARKA-828.md` 2.2); the cells do not.
3. **"a wide projection past the small boxes"** (a to i), in `VarkaFamilyChainSuite`: one projection
   of 60 outputs over all families, whose last ten have rows past 1,000 and hold equal operands, `x
   = x`, `greatest(x, x)`, `d - d` over decimals. Its cells and declines against one hash committed
   in 833a from the old code. A comparison by `==` then gives another kernel than the old code did.
   833a plants one, sees the test fail, and says so in section 9; Error Prone is the first net. The
   hash goes with those of test 2.
4. **Parts j, k and l add no test.** The compiler and the committed files are their proof. The
   reviewer reads the script, and runs it on the merge base: its output is the pull request.
5. **"main holds no record"** (m): the suite of row 832 (`"the emitter holds no record"`) over all
   of `sql/catalyst/src/main` and `sql/core/src/main`: no `Varka<Family>Nodes`, no `VarkaVectorIR`,
   comments left aside, and until 833n with the exception of the files 833n moves. It is G1's test
   and stays until row 877 has taken the records out of the tests too.
6. **`VarkaNodeKindSuite`** goes on tying kinds to records from the test tree (n).

## 6. The measurement

The commit of row 845's part 1 is the base in every run (its number is in `VARKA-845.md` 9):

    gh pr view <845a's number> -R vecbricks/varka --json mergeCommit
    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f create-commit=false -f pair=true -f base=<the 845a commit> \
      -f rounds=5 -f threshold=5 -f class=VarkaCompileBenchmark

- **833a to 833i** run `VarkaCompileBenchmark` and report time and **bytes allocated** (from the
  artifact `benchmark-pair-VarkaCompileBenchmark`) in section 9. Up to 10% slower is allowed: the
  compile fills the table and then makes the records again. Over 10%, look for a family border
  crossed in a loop.
- **833m is the judge.** It runs `VarkaCompileBenchmark`, `VarkaEmissionBenchmark` and
  `VarkaFirstRunBenchmark` (`rounds=3` for a class over 30 minutes), and an A/A run of each on its
  own commit (`-f base=HEAD`).

**Rule for 833m.** A case is slower if it is so by more than 3% and by more than the widest change
of its A/A run. **No case may be slower than at 845a**, the calendar case of the compile, which row
829 made slower, and "bytes only" of the emission, which row 830 did, first of all. If one is:
profile that case, and mend in this order: loads and records left on the path (there must be none);
boxes in the hot helper, which then returns `int` with `-1` for a decline; the builder's checks done
twice. If it is still slower, 833m does not merge: the numbers go to the lead, and the owner
decides. 833j to 833l and 833n change no code that runs, and are not measured.

### 6.1 Predictions, registered before the run

1. No committed file moves.
2. 833a is 5% to 10% slower than 845a, and the loss stays about that until 833i.
3. After 833m expression to IR is 5% to 15% faster than at 845a and allocates 20% to 40% less, most
   in the wide projection and in decimals; IR to bytes is as in row 832; a first run is within the
   noise.

## 7. Risks

1. **`int` for row, slot, ordinal and count.** The readers throw on a wrong kind and `coverage.json`
   sees the rest. Names end in `Row` where a method has both.
2. **Milestone 9's and 10's families.** They turn with the family they are nearest to; B0 of 833a
   counts them and may add a part.
3. **A long time in two forms.** Between 833a and 833i a family's code may be changed by others.
   Those changes follow the form they find. `PLAN.md` 6 lets no other row add a kind meanwhile.
4. **`VarkaTree` is an interface that only tests implement.** It is the price of leaving 6,113
   constructions and 500 calls alone.
5. **A projection that keeps its table** keeps rows of declined entries. 32 bytes a row, some
   thousand rows a compile at most, per task. 833m reports the bytes; if they matter, `load` of a
   key copies the reachable rows.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 833a | the arteries, leaves, the root | about 750 | 828, 829 | 830, 831 |
| 833b | conditions | about 850 | 833a | c, d, e, g, h |
| 833c | calendar, time and zone | about 850 | 833a | the others |
| 833d | intervals, int arithmetic | about 900 | 833a | the others |
| 833e | decimals: values, sums, choices | about 750 | 833a | the others |
| 833f | decimals: products, cuts, casts | about 800 | 833e | the others |
| 833g | numbers: rounding, floats, hash, casts | about 700 | 833a | the others |
| 833h | math: the compiler, `exp` to `pow` | about 900 | 833a | the others |
| 833i | math: the rest | about 900 | 833h | the others |
| 833j | `LaneType` leaves `VarkaVectorIR` | about 550 | 828, 829 | see below |
| 833k | the other enums; the constants | about 850 | 833j | see below |
| 833l | tests read outputs through `VarkaRecords` | about 600 | 833a | the others |
| 833o | what only tests use | about 450 | 833l | the others |
| 833m | main without records; the judgement | about 850 | b to l, o, 832e | none |
| 833n | the files move | about 560 | 833m | none |

The letters are names and no order: o comes before m. `PLAN.md` guessed six parts; section 2.1 says
why there are more. Eight of them only turn a file over and can be built by two or three builders at
once.

833j and 833k touch a line in most files. They are built and merged within a day, best while few
pull requests are open, and a branch that meets them runs the script on its own files.

Owner's questions of `PLAN.md`: **question 5** was answered on 1 January 2027: the tests move to
rows too, after the gate. So 833l, 833n and 833o are built as planned, since until then the records
are what the tests write, and untouched tests are the proof of G1. The rewriting is row 877, which
takes the moved files out again. Questions 1 to 4 change nothing here.

**Two questions for the owner, new with this plan.** Each is built as recommended unless the owner
says otherwise.

1. *May main keep `VarkaTree`*, an interface of one method that only tests implement? (a)
   **Recommended**: yes; 500 calls in tests stay as they are, and main learns nothing of a node but
   its row. (b) No: the calls go through a test class, three pull requests more, after 833m.
2. *May 833a to 833i be up to 10% slower in the compile* than the 845a commit, until 833m? (a)
   **Recommended**: yes; between a and i both forms are made, and 833m has to win it all back or
   does not merge. (b) No, 3%: then the families turn in one long branch that is merged at once,
   which nobody can review.

### 8.1 The build sheet of a family (833b to 833i)

- **Builder:** Sonnet-class for c, d, g, h, i; Opus-class for b, e, f. Every branch starts from
  master after the part named in "after" merged. For `dev/varka_task_new.sh --part` give `--branch`
  and `--base`, since the table is no branch line it reads.

| part | title, each after `[VARKA-833]` | branch | after | files |
| :--- | :--- | :--- | :--- | :--- |
| b | Compile conditions to rows | `varka-833b-conditions` | 833a | 4 |
| c | Compile dates and times to rows | `varka-833c-calendar` | 833a | 4 |
| d | Compile intervals and integers to rows | `varka-833d-intervals` | 833a | 4 |
| e | Compile decimal values and sums to rows | `varka-833e-decimals` | 833a | 3.1 |
| f | Compile decimal products and casts to rows | `varka-833f-decimal-cuts` | 833e | 3.1 |
| g | Compile rounding, hashes and casts to rows | `varka-833g-numbers` | 833a | 4 |
| h | Write exp, log and pow as rows | `varka-833h-math` | 833a | 3.1 |
| i | Write the other math ports as rows | `varka-833i-math-rest` | 833h | 3.1 |

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'ofRecords(' -- '*/main/*VarkaNodeCompiler.java'` has a line with the family's name.
2. `git grep -n 'IdentityHashMap\|HashSet<VarkaVectorIR\|== [a-z]*[.]' -- <the file>`: each test by
   object is one that 2.5 names, or becomes a test by row, with a word in section 9.
3. Count the lines by the measure of 2.1, twice, and add 100 for tests and the plan. Over 950, the
   part is split before it is begun, at a function group, and the second half waits for the first:
   `VarkaIntervalCompiler` from the arithmetic in d, `pow` from the rest in h, the three small files
   from the port in i.

Steps:

1. Signatures and types; then construction and `instanceof`, one public method and what it calls a
   commit. Arguments in the order they have.
2. The wrapper out; the calls of `compileNode`, `compileCond` and the leaves to the row forms;
   conversions at the borders (3.1). Conversions in other files that this family caused go.
3. Test 2; the math ports: the port suites. They build with `VarkaRecordPort`, a test class of 833h
   with the ports' names over records: load, call, `record`. Only the lines that make a port change.
4. The pair run; section 9 with time and bytes.

### 8.2 Part 833a, the build sheet

- **Title:** `[VARKA-833] Pass rows between the compiler's families`
- **Branch:** `varka-833a-arteries`, from master after 828 and 829 merged. **Builder:** Opus-class.
- **Size:** node compiler 250, sink and arm 80, builder 40, root 60, tests 270, plan 20.

**B0.** `git grep -c 'new Family(' -- '*/main/*VarkaNodeCompiler.java'` prints the families of the
chain and those beside it (16 today). Each has a part in section 4; give one to those that
milestones 9 and 10 added. `git grep -n 'VarkaNodeRows rows' -- '*DeclineSink.java'` prints the
field of row 829. `git grep -n 'isCondition' -- '*/main/*VarkaNode*.java'` shows the check of row
827; without it, it is made here.

Steps: the hashes of tests 2 and 3 from the old code; test 1; `compileRow`, `compileCondRow`, the
wrapper; leaves in two forms and `leafArm`; the root; test 3; the pair run.

### 8.3 Parts 833j and 833k, the build sheet

- **Titles:** `[VARKA-833] Give the lane type a home outside the records`, and `[VARKA-833] Give the
  other payload types a home outside the records`
- **Branch:** `varka-833j-lane-type`, from master after 828 and 829 merged. 833k's is
  `varka-833k-payload-types`, from master after 833j merged. **Builder:** Sonnet-class.
- **Size:** 833j: script 120, uses 400, `varka_new_lane.py` 5; 833k: uses 720, constants 60, script
  out 70.

**B0.** `git grep -nE '^  enum ' -- '*/main/*VarkaVectorIR.java'` prints the enums to move: the 14
of 2.7 and what milestones 9 and 10 added. `git grep -nE 'static final (int|long) [A-Z]' --
'*/main/*varka/Varka*Nodes.java'` prints the constants; one that main reads and 2.10 lacks moves
too. `python3 dev/varka_msg_check.py size` after the script's run says under 1,000; if not,
`Overflow` and `IntOp` go in a pull request of their own.

Steps: the script with its `--check`; run it; compile main and tests of both modules in CI; `python3
dev/varka_new_lane.py` by its self-test; the push check.

### 8.4 Part 833l, the build sheet

- **Title:** `[VARKA-833] Read compiled outputs in tests through one class`
- **Branch:** `varka-833l-test-outputs`, from master after 833a merged. **Builder:** Sonnet-class.
- **Size:** uses 520, `VarkaRecords` 60, plan 10.

**B0.** `git grep -nE '[.]outputs([^a-zA-Z]|$)' -- 'sql/*/src/test/*'` prints about 480 lines. Those
where the owner is a `CompiledVarkaProjection`, a partial one's `kernel()` or a `VarkaShapeKey` are
this part's; others have an `outputs` of their own. A line counts twice. Over 430 of the first kind:
the Scala ones are a second pull request.

### 8.5 Part 833m, the build sheet

- **Title:** `[VARKA-833] Keep a compiled kernel as rows from expression to class`
- **Branch:** `varka-833m-no-records`, from master after 832e merged. **Builder:** Opus-class. It
  also waits for 833b to 833l and 833o.
- **Size:** projection, key and their readers 320, the record forms 200, positions and conversions
  50, tests 250, plan 30.

**B0.** `git grep -c 'ofRecords(' -- 'sql/catalyst/src/main'` finds no family that is still wrapped.
`git grep -ln 'sink.rows().record(' -- 'sql/catalyst/src/main'` prints the root alone. `git grep -lE
'VarkaVectorIR|Varka[A-Za-z]+Nodes' -- 'sql/*/src/main/*'`: every file is in the table of section 4
for m or n, or has the names only in comments or as an import for one. A file that is neither, a new
one of milestones 9 or 10, is turned here if it is under 30 lines, or gets a part of its own first.
If the count goes over 950 all the same, `VarkaTree` and the record forms over it come first, as a
pull request that is green alone.

Steps: `VarkaTree` and the record forms over it; the projection; the key; the readers of 2.6;
`VarkaRecords` over `VarkaRecordRows`; `VarkaOperandPosition`; the hashes of tests 2 and 3 out; test
5; `ofRecords`, `compileNode` and the record leaves out, `compileRow` keeps its name; the runs of
section 6 and their rule.

### 8.6 Part 833n, the build sheet

- **Title:** `[VARKA-833] Move the node records to the tests`
- **Branch:** `varka-833n-records-move`, from master after 833m merged. **Builder:** Opus-class.
- **Size:** 70 in the moved files, `VarkaNodeRows` 30, comments and imports 140, scripts 90,
  documents 200, plan 30.

**B0.** The third command of 833m names the 16 files of 3.4 and comments, and `git grep -ln
'VarkaRecordRows' -- 'sql/*/src/main/*'` those files and `VarkaNodeRows` alone. The owner's answer
to question 5 (1 January 2027) leaves this part as it is.

Steps: `git mv`, all 16 in one commit; `VarkaNodeRows`; the comments and imports of 2.13; main
compiled by itself, and the documentation built; the exceptions out of test 5; the lists of section
4; `python3 dev/varka_push_check.py` over a scratch commit that adds a record, to see that it still
asks for its registries; `PLAN.md` says that G1 is met; section 9.

### 8.7 Part 833o, the build sheet

- **Title:** `[VARKA-833] Move the node half of the answer check to the tests`
- **Branch:** `varka-833o-test-answers`, from master after 833l merged. **Builder:** Sonnet-class.
- **Size:** `VarkaSameAnswer` 130, its test class 150, options 40, tests 110, plan 20.

**B0.** `git grep -ln 'sameAnswer(\|openNaN(' -- 'sql/*/src/main/*'`: outside `VarkaSameAnswer` no
file of main calls the forms that take a node. `git grep -n 'readOnlyBy' -- 'sql/*/src/*'` names
`VarkaEmitOption`, `VarkaMatrixRuns` and suites.

Steps: the class and its callers; `readOnlyBy`; `VarkaEmitOptionSuite`; section 9.

## 9. Outcome

Not started.
