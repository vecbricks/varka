# VARKA-827: The node table, the kinds, the builder and the translator

*Planned on 28 December 2026. The plan stands alone: a builder needs this file and the repository's
`AGENTS.md` files. Row A of `PLAN.md`; the design is that plan's 3.1 and is not reopened here. The
code was read at `3e7f493d8c8`. Milestones 9 and 10 add node types before this row starts, so each
build sheet begins by counting again, and says what to do with what is new.*

Five parts, one after another. **827a** adds the table and the list of kinds. **827b**, **827c** and
**827d** add, for each kind, how a row is built, read, described and translated to and from its
record. **827e** proves it on every kernel of the corpora, and adds the check that later rows lean
on. After all five, nothing in the compiler uses a row yet.

## 1. Where this came from

A kernel's program is today a tree of Java records, the types nested under `VarkaVectorIR`.
Milestone 11 puts an e-graph (a structure that holds many equal forms of one program) under the
compiler. An e-graph needs nodes that are cheap to compare and that name their children by number.
So every node becomes a row of a table of int columns.

This row adds that table beside the records. Rows 828 to 833 then move one consumer at a time, and
each must prove that the emitted code did not change. Row 836 ports the e-graph library jegg onto
the same table.

## 2. The admission check, done

1. **74 record types**, in 13 files `Varka<Family>Nodes.java`: in 827b Leaf 7, Date 9, Chrono 11,
   together 27; in 827c Cond 14, Choice 5, Int 4, Conversion 5, Zone 1, together 29; in 827d Decimal
   5, Division 3, Hash 2, Math 5, Rounding 3, together 18. Without comments the files have about
   1,750 lines: 450, 670 and 620. The checks lie unevenly: of 80 `throw`s 4 are in 827b's files, 28
   in 827c's and 48 in 827d's.
2. **Children and payload are already apart.** `VarkaVectorIR.childrenOf(node)` (`:1672`) lists a
   node's children and `withChildren(node, kids)` (`:1765`) rebuilds it with others and the same
   payload. The order is the order of the operands as `Analysis.analyze` reads them, for all 74
   (compared by a script). Rows keep this order. The one to remember: `MathFinish` is vector, rare,
   left, right (`VarkaMathNodes.java:294` declares them otherwise).
3. **Three types have more than three children**: `PairMul` 4, `MathFinish` 4, `ScaleDown` any
   number.
4. **Not every payload fits two ints.** `GuardedRange` has two longs and a mode; `ConstDivide` two
   longs; `BoundedDivide` four ints; `ScaleDown` a `BigInteger` and three more; `InRanges` and
   `TableLookup` lists. They use the side list of `PLAN.md` 3.1.
5. **The constructors' checks** are about 450 lines and the `props()` methods about 260. Many
   messages print a child's `getClass().getSimpleName()`, and `VarkaNodeProps.costKind` is the class
   name. So a kind must know its record's name.
6. **Some checks look past the lane.** `CanonicalFloat` refuses a child that is one; `CanonicalBits`
   wants a `CanonicalFloat`; `WideMul` reads the value of a `WordConst`; `MathFinish` wants left and
   right equal when its function has one argument; `WidenDecimal`, `InterleaveDecimal`, `ToLocal`
   and `HashStep` refuse conditions. All can be answered from a child's row.
7. **Five `props()` call code that reads records**: `WideMul`, `ScaleDown` and `PairMul`
   (`VarkaDecimalLowering.laneCalls`, `:711`, `:727`, `:761`), `RoundToScale`
   (`VarkaScaleRoundingLowering.weight`, `:227`) and `RoundToIntegral` (`mayHoldOtherNaN`,
   `VarkaRoundingNodes.java:91`).
8. **`emitted_bytes.json` does not see everything.** It holds digests of method bodies without line
   tables or debug text (`VarkaEmittedBytesSuite`), for the coverage rows and fuzz shapes. A moved
   line number, or a moved byte in one of the 200 wide shapes, passes it. Only
   `VarkaEmitterContractSuite` pins a line map, for one shape. 827e adds the missing check.
9. **The new package is not seen by the static check.** `dev/varka_errorprone.sh:105` lists
   `"$codegen"/varka/*.java`, not directories below, and so must be told of `varka/egraph`.

## 3. The design

### 3.1 827a: `NodeTable` and `VarkaNodeKind`

**`NodeTable`**, a final class in the new package
`org.apache.spark.sql.catalyst.expressions.codegen.varka.egraph`. It knows ints and `Object`s, and
nothing of Varka: no import outside `java.`, so that row 836 can put jegg beside it. One thread, no
locks. It refuses misuse with `IllegalStateException` or `IllegalArgumentException`.

A row is eight ints in eight `int[]` columns, grown by doubling, starting at 64 rows:

| column | what |
| :--- | :--- |
| `kind` | the kind's number |
| `c0`, `c1`, `c2` | child rows, -1 for none (four children or more: see below) |
| `w0`, `w1` | payload |
| `hash` | of kind, children and payload |
| `meta` | bits 0-7 lane, 8-15 child count (255 at most), 16 and 17 two flags |

With more than three children they lie in one side `int[]`, `c0` is the offset and `c1` the count,
and flag 16 is set. Flag 17 says that `w0` is an index into the side list.

```java
public static final int NONE = -1;
public int add(int kind, int lane, int[] children, int w0, int w1);
public int addWithSide(int kind, int lane, int[] children, Object entry, int w1);
public int find(int kind, int[] children, int w0, int w1);          // NONE when absent
public int findWithSide(int kind, int[] children, Object entry, int w1);
public int size();
public int kind(int row);   public int lane(int row);   public int arity(int row);
public int child(int row, int i);
public int w0(int row);     public int w1(int row);
public boolean hasSide(int row);
public Object side(int row);                                         // the entry w0 names
```

- `add` returns the row that is already there, or appends one. Rows never change and are never
  removed. A child must be a smaller row, else it throws.
- Two rows are the same when kind, child count, children, `w0`, `w1` and flag 17 are. The lane is
  not compared: it follows from the rest. **`add` with an equal key and another lane throws**, since
  then a kind forgot to put its lane in the payload.
- An entry of the side list is kept once by `equals`, so two entries are equal exactly when their
  indices are. Entries are immutable.
- The index is an open-addressed `int[]` of row plus one, doubled at half full. No `HashMap`, no
  boxed int. Nothing iterates over it.
- `find` adds nothing, neither a row nor an entry.

No `merge`, no classes, no removal: row 836's business. What jegg asks of a node (`Language`: its
children, itself with other children, its operator with the payload) is here as `child`, `find` or
`add` with replaced children, and kind with `w0`, `w1`. That is the whole shape the port needs.

**`VarkaNodeKind`**, an enum in the package `varka`, one constant a record type, as `ADD_DAYS(8,
"AddDays", 2)`: number, record name, child count (-1 for `ScaleDown`). Numbers are written out,
given in the order of files and records of section 2, starting at 0, and never reused. A type that
milestone 9 or 10 added takes its place in that order when this part is built; after it merges, a
new kind takes the next free number. `static VarkaNodeKind of(int number)`. Consumers switch over
the enum with `switch` expressions and no `default`, so a new kind does not compile until each says
what it does.

### 3.2 The builder, the readers, the facts

Three classes in `varka`. **827b creates them**, and `VarkaNodeRows` of 3.3, and fills in Leaf, Date
and Chrono. In every switch the other kinds stand in two cases, which throw `row 827c` and `row
827d`, until those parts fill them: 827c does Cond, Choice, Int, Conversion and Zone, 827d Decimal,
Division, Hash, Math and Rounding. The three parts go in this order, since later families stand on
earlier ones: all on leaves, and `CanonicalBits` on `CanonicalFloat`, which is in the same part.

**`VarkaNodeBuilder(NodeTable t)`**: one method a kind, named as the record with a small first
letter and taking the record's components in order, rows for nodes: `int addDays(int days, int
offset)`. It makes the checks of the record's constructor, computes the lane and the payload, and
passes them on with the children in the order of `childrenOf` (`MathFinish`: vector, rare, left,
right). Checks and messages are copied, with `VarkaNodeKind.recordName` where the record prints a
class name. **One check is new**: a component typed `Cond` says in Java that only a condition fits,
and a row is an `int`. So each method refuses, with `IllegalArgumentException`, a value where the
record's component is a `Cond`; `VarkaNodeKind.isCondition()` answers which kinds are conditions.
**The records keep their own checks** while they live in the tests, and a test compares the two
(section 5). They leave with row 877, after the gate, which then puts a list of refused trees in the
place of that comparison. `BoundedDivide.of` gets a twin, `boundedDivideOf`.

**One end point, two modes.** No kind's method calls the table. Each ends in the private `emit(kind,
lane, children, w0, w1)` or `emitWithSide(kind, lane, children, entry, w1)`. A builder made by `new
VarkaNodeBuilder(t)` calls `add` and `addWithSide` there. One made by `VarkaNodeBuilder.finder(t)`
calls `find` and `findWithSide`, and so answers `NONE` and changes nothing. So the payload of a kind
is written once, and to look a node up is to call the same method on the finder.

**`VarkaNodes`**: static readers, `int offset(NodeTable t, int row)`, `IntOp op(...)`. One a
component name, not one a kind; where kinds keep a name at different places it switches on the kind.
Where one kind has a name as payload and another as a child (`level`: `TruncDate`,
`TruncDateDynamic`), the child's reader ends in `Row` (`levelRow`). A reader asked of a kind without
the component throws.

**The payload of each kind.** Enums are stored by ordinal: a table never leaves its JVM.

| kinds | `w0` | `w1` |
| :--- | :--- | :--- |
| `ColumnRef`, `LiteralSlot`, `BoolColumn` | ordinal or index | lane |
| `DecimalColumn` | ordinal | lane << 8 plus precision |
| `DecimalWord` | ordinal | word << 8 plus precision |
| `DecimalPair` | ordinal | precision |
| `WordConst` | low half of the value | high half |
| `NullValue`, `CondValue`, `CrossLane` | lane | 0 |
| `CondConst` | truth | lane |
| `Compare`, `BoolCompare`, `BitOp`, `HashStep` | op or mix | 0 |
| `MathUnary`, `MathBinary`, `MathFinish` | fn | 0 |
| `IntArith` | op | mode |
| `IntNeg` | mode | abs |
| `MakeDate` | failOnError | 0 |
| `TruncDate` | level | 0 |
| `ToLocal` | zone | 0 |
| `WidenLane`, `NarrowLane`, `ReinterpretLane` | target | 0 |
| `ConvertLane` | target | portK |
| `RoundToIntegral` | mode | result |
| `RoundToScale` | scale | mode plus out << 8 plus precision << 16 |
| `WideMul` | word | rightOneLimb |
| `PairMul` | words << 8 plus word | rightLong plus sign << 1 |
| `InRanges` | side: the list of bounds | 0 |
| `TableLookup` | side: the list | 0 |
| `GuardedRange` | side: `List.of(lo, hi)` | mode |
| `ConstDivide` | side: `List.of(divisor, dividendBound)` | 0 |
| `BoundedDivide` | side: `List.of(divisor, bound, multiplier, shift)` | 0 |
| `ScaleDown` | side: `List.of(k, bound)` | round << 8 plus word |
| every other kind | 0 | 0 |

`WordConst` has no lane in its payload, since its constructor allows LONG only; the check in `add`
would show it if that changed. A kind that is new when the part is built follows the same rules: the
lane is in the payload when children do not give it, and what does not fit two ints is one side
entry.

**`VarkaNodeFacts.props(VarkaNodeRows rows, int row)`** returns the `VarkaNodeProps` of the record,
by a switch over the kind. The five types of 2.7 need a record until row 832 moves the lowerings:
for them it asks `rows.record(row).props()`.

### 3.3 `VarkaNodeRows`, the translator, and the digests

```java
final class VarkaNodeRows {
  NodeTable table();
  int row(VarkaVectorIR node);              // loads what is missing, children first
  int[] rows(List<VarkaVectorIR> nodes);
  int find(VarkaVectorIR node);             // NONE when absent; adds nothing
  VarkaVectorIR record(int row);
  VarkaVectorIR canonical(VarkaVectorIR node);   // record(row(node))
}
```

- `row` walks by an explicit stack or by recursion as `VarkaVectorIR.Interner` does, with an
  `IdentityHashMap` from node to row, so a shared node is visited once. One switch over the sealed
  type calls the builder's method. The walk, the map and the kept records come with 827b; a kind's
  two cases, record to row and row to record, come with its family.
- `record(row)` always gives the same object for a row. It is the first record loaded for the row if
  that record's children are themselves the records of their rows; otherwise a new one over those.
  So `canonical` answers what `Interner.intern` does today. One switch over the kind builds it.
- `find` is the same walk and the same switch with the finder (3.2) in the builder's place. It stops
  with `NONE` at the first node that is not in the table, before a parent is asked with a child
  `NONE`. The map keeps the rows it found and never a `NONE`, since the node may be added later.
- **The translator has a file of its own**, `VarkaRecordRows`: the walk, the map, the kept records
  and the two switches. `VarkaNodeRows` holds one, and its `row`, `rows`, `find`, `record` and
  `canonical` only pass on. So row 833 can move that file to the tests as it is.
- A node the builder refuses cannot be loaded. No record of that kind exists, since the constructor
  makes the same checks.

**The class digests** (827e), `sql/varka/egraph/class_digests.tsv`, made by `VarkaClassDigestSuite`.
A header line, no comment lines, then one line a shape: its id (`K2/<family>/<index>`,
`fuzz/<sequence>/<index>`, `coverage/<sql>`) and the first 16 hex digits of the SHA-256 of its whole
class file, for K2 (the 259 audited shapes that are not fuzz), the first 200 of each fuzz sequence
and every coverage row: about 1,760 lines. The class is emitted under one fixed name with the
default options at 8 lanes. A whole class file has the line tables, the debug text and the constant
pool, so this file closes the gap of 2.8. The suite compares and names the shapes that differ; it
writes on `VARKA_DIGEST_REGEN=true`.

A shape the emitter declines has `declined:` and the first clause of the reason in place of the
digest; under the default options no shape of K2 does today (`emit_cost_audit.json`).

It is a tool of this move and not a lasting record: row 835's last part deletes it with its suite,
since rows 834 and 835 still change which row a line of the line table belongs to.

### 3.4 What is deliberately unchanged

The records, `VarkaVectorIR`'s switches, every consumer, every option. `VarkaVectorIR.Interner`
stays until row 828.

### 3.5 Registered op counts

None: no emitted code moves.

## 4. Files

| file | part | what |
|---|---|---|
| `varka/egraph/NodeTable.java` (new) | a | 3.1 |
| `varka/VarkaNodeKind.java` (new) | a | 3.1 |
| `dev/varka_errorprone.sh` | a | `"$codegen"/varka/egraph/*.java` among the sources |
| `varka/VarkaNodeBuilder.java`, `VarkaNodes.java`, `VarkaNodeFacts.java` (new) | b-d | 3.2 |
| `varka/VarkaNodeRows.java` (new) | b | 3.3 |
| `varka/VarkaRecordRows.java` (new) | b-d | 3.3 |
| `VarkaReproductionSuite.java` (test) | b | its examples lose `private` |
| `VarkaCoverageRows.scala` (test, exists) | e | gets `coverageOf` |
| the suites of section 5 (test, new) | a-e | |
| `sql/varka/egraph/class_digests.tsv` (new) | e | 3.3 |
| `sql/varka/plans/PLAN_EGRAPH_PORT.md` | e | its last sentence: a port, not a dependency |

Hand-kept lists, for the digests: a line with `merge=varka-generated` in `sql/varka/.gitattributes`,
which also keeps the file out of the counted lines; `"class_digests.tsv": 1` in `TSV_KEYS` of
`dev/varka_generated_merge.py`, without which the merge fails on the file; an entry in `FEEDERS`
there, since the emitter and `VarkaClassDigestSuite` make it; a step in
`dev/varka_regen_generated.sh`. `dev/.rat-excludes` has `.*\.tsv` already. New classes are annotated
for nulls and not added to `dev/varka_nullaway_pending.txt`. New Java suites carry `@VarkaSuite`.

## 5. Tests, and what each is for

- **`NodeTableSuite`** (a). An equal row comes back with its first number; a child that is not
  smaller is refused; the same key with another lane is refused; 4 children and 3 children with
  equal numbers do not meet; `-1` as a payload is not "absent"; a payload equal to a side index is
  not that entry; `find` leaves the size alone. 100,000 random rows against a `HashMap` of lists,
  through several growths and with a bad hash (a test constructor that masks it to 3 bits).
- **`VarkaNodeKindSuite`** (a). The kinds are exactly the permitted records of `VarkaVectorIR`,
  found by reflection over `getPermittedSubclasses`; numbers are unique; names and child counts are
  right. It fails when a record is added without a kind.
- **"the package knows nothing of Varka"** (a). Reads the sources under `varka/egraph` and refuses
  an import, or a qualified name of `org.apache.spark`, outside the package. Row 836 keeps it.
- **The examples** of the next three suites are `everyNodeType`, `theRest`, `variants` and
  `subtrees` of `VarkaReproductionSuite`: together they reach all 74 types, and the suite asserts
  it. 827b makes the four package-private; nothing moves. Each of 827b, c and d uses every subtree
  of the examples that holds only kinds filled so far, and asserts that it met each kind of its own;
  a kind with no such subtree gets an example in the suite.
- **`VarkaNodeBuilderSuite`** (b, c, d). For each example, with each value of each enum and boolean:
  the builder gives the lane the record has. For each refusal of a constructor, one bad call: record
  and builder throw the same class with the same text. It fails when a check is dropped, or its
  message prints another name.
- **`VarkaNodeFactsSuite`** (b, c, d). `props` of the row equals `props()` of the record, for the
  same examples. It fails on a wrong weight, which would otherwise show as a moved grouping much
  later.
- **`VarkaNodeRowsSuite`** (b, c, d), over the examples: `record(row(n))` equals `n` by `equals` and
  has the same class; `VarkaVectorIR.canonicalExact` prints both alike; two nodes have one row
  exactly when they are equal records of one class; `find` answers `NONE` in an empty table and
  leaves the rows and the side list alone, then the right row once the node is loaded.
- **`VarkaNodeRowsCorpusSuite`** (e): the same round trip and the same `props` for every node of K1
  (`VarkaEmitCostCorpus` and the fuzz shapes, 2,259) and of K3 (`coverage.json`, 1,099), and
  `canonical` shares as `Interner` does (the count of distinct objects is equal). These mix kinds of
  every family, so they wait for the last part.
- **"a node loaded in another order"** (e): the nodes of a kernel loaded with siblings right to left
  give equal records, and over the corpus at least one shape gets other row numbers.
- **`VarkaClassDigestSuite`** (e): the committed digests. Section 3.3 says what they see.

The files that must stay as they are, byte for byte: `emitted_bytes.json`, `coverage.json`,
`width_audit.json`, `operator_census.json` and `emit_cost_audit.json` (all in `sql/varka/`), the
shape hashes (`VarkaShapeCacheSuite` pins two) and the reproduction texts
(`VarkaReproductionSuite`).

**Which check catches which mistake**, for this row and for 828 to 833:

| mistake | caught by |
| :--- | :--- |
| a payload field lost, or two swapped | round trip; shape hashes |
| children in another order | round trip; `emitted_bytes.json` |
| a wrong lane | the check in `add`; the builder suite |
| a wrong weight or position | the facts suite; then `emit_cost_audit.json` |
| slots given or nodes emitted in another order | `emitted_bytes.json`; the digests |
| a moved line number or debug text | the digests only |
| a dropped refusal | the builder suite; `coverage.json` |
| a wide kernel split elsewhere | `emit_cost_audit.json`; the digests |

## 6. The measurement

None on a runner: nothing a query runs has changed. `VarkaNodeRowsCorpusSuite` prints, without
asserting, the rows and side entries of K1 at the median and the largest. Section 9 records them,
for the 250 rows of `PLAN.md` 3.3.

### 6.1 Predictions, registered before the run

1. No generated file or pinned hash moves in any part (the files are named in section 5).
2. Under 5% of K1's rows have a side entry.
3. The builder suite finds at least one constructor check that depends on a child in a way section
   2.6 does not list.

## 7. Risks

1. **Copied checks drift.** Until row 833 a change to a record's check must be made twice. The
   builder suite fails if it is not. A milestone 11 pull request that adds a node type adds it to
   both.
2. **Class files that differ between two runs of one build** would make the digests useless. 827e
   makes them twice, in two JVMs, before it commits them. If they differ, the digest takes the line
   tables (`VarkaEmitterTestSupport.lineNumbers`) and the line map (`VarkaDebugInfoReader.lineMap`)
   with the method bodies, instead of the whole file.
3. **Merges.** Any change of the emitter moves the digests. They are on the list of generated files,
   so a merge makes them again.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 827a | table, kinds | about 770 | 845a's results on master | nothing |
| 827b | the four classes; 27 kinds, both ways | about 880 | 827a | nothing |
| 827c | 29 kinds, both ways | about 810 | 827b | nothing |
| 827d | 18 kinds, both ways | about 880 | 827c | nothing |
| 827e | corpora, digests | about 450 | 827d | nothing |

If a part passes 1,000 lines, its last family becomes a pull request of its own.

Owner's questions of `PLAN.md`: question 5 was answered on 1 January 2027 with "move the tests too,
after the gate". Nothing in this row changes: the records are needed until then, and row 877 takes
them out. The others change nothing here.

### 8.1 Part 827a, the build sheet

- **Title:** `[VARKA-827] Add the table that will hold a kernel's nodes as rows of ints`
- **Branch:** `varka-827a-node-table`, from master. **Builder:** Sonnet-class.
- **Size:** table 260, kinds 130, suites 330, script and plan 50.

**B0.** Structure (any other answer: stop and report):

1. Row 845's section 9 has its baseline tables.
2. `git ls-files 'sql/catalyst/src/main/*/varka/egraph/*'` prints nothing.
3. `git grep -c 'static VarkaVectorIR\[\] childrenOf' -- '*VarkaVectorIR.java'` prints 1.

Counts that will have moved: run

    git grep -hoE 'record [A-Z][A-Za-z]*\(' -- '*/main/*/varka/Varka*Nodes.java' | sort -u | wc -l

At `3e7f493d8c8` it is 74. Write the new number and the new types into 2.1, and give each to 827b, c
or d by its family; a new family goes to 827d, or into a part of its own before 827e if it is large.
Correct the counts.

Steps:

1. `NodeTable` and its suite.
2. `VarkaNodeKind` and its suite.
3. The import test.
4. The line of `dev/varka_errorprone.sh`; check that its list has the new file.
5. Section 9.

### 8.2 Parts 827b, 827c and 827d, the build sheets

- **Titles:** `[VARKA-827] Build, read and translate the leaf and calendar nodes as rows`,
  `[VARKA-827] Build, read and translate the condition and int nodes as rows` and `[VARKA-827]
  Build, read and translate the decimal and math nodes as rows`
- **Branches:** `varka-827b-calendar-kinds`, `varka-827c-condition-kinds` and
  `varka-827d-math-kinds`, each from master after the part before it merged. **Builder:** Opus-class
  for b, which writes the walk of the translator; Sonnet-class for c and d.
- **Size** (builder, readers, facts, translator, tests): b 230, 60, 90, 190, 270 and 40 for the
  shells and the plan. c 280, 80, 110, 80, 260. d 380, 60, 110, 50, 280.

**B0.** The part before is on master; the table of 3.2 has a line for every kind of the part's
families. A kind without one is added to it first, by the rule under the table. For c and d also: no
kind of the part before still throws its name (`git grep -n 'row 827c' -- '*VarkaNode*.java'` prints
nothing when d starts).

Steps:

1. In 827b first: the builder's two modes, the walk, the map and `find` of `VarkaRecordRows`, the
   two cases that throw, and the examples without `private`.
2. One family at a time: payload, builder, readers, facts, the two cases of the translator, then the
   examples of the family in the three suites.
3. For each constructor `throw`, one refusal case, as rows of one table in the suite. Count them: as
   many cases as throws.

### 8.3 Part 827e, the build sheet

- **Title:** `[VARKA-827] Show that every known kernel survives the way to rows and back`
- **Branch:** `varka-827e-corpora`, from master after 827d merged. **Builder:** Sonnet-class.
- **Size:** corpus suite 130, digest suite 110, the move of `coverageOf` 120, lists and plans 90.

**B0.** `git grep -n 'row 827[cd]' -- '*VarkaNode*.java'` prints nothing.

Steps:

1. Move `coverageOf` and `CoverageShape` of `VarkaEmittedBytesSuite` (`:202`) into the object
   `VarkaCoverageRows`, which exists, as `def shapes(file: File): Seq[Shape]`. `Shape` also gets the
   values of the kernel's literals, `literals` and `longLiterals`, for row 845. Use
   `org.scalatest.Assertions.fail`, so that the suite's test of a bad table (`:1008`) still catches
   a `TestFailedException`. `emitted_bytes.json` must not move.
2. The round trip and `props` over K3, then over K1.
3. The digests, made in two JVMs and compared.
4. The lists of section 4 and `PLAN_EGRAPH_PORT.md`.
5. Section 9, with the numbers of section 6.

## 9. Outcome

Not started.
