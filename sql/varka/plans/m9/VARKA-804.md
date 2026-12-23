# VARKA-804: One table for the math functions

Below, `E` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/`,
`T` is the same package under `sql/catalyst/src/test/java/`, and `TS` under `src/test/scala/`.
Line numbers are at master `b9236404ffb`.

## 1. Where this came from

`m9/PLAN.md` row 804, filed 21 December 2026 by the owner's answer 5(a) to the review at
milestone 8's close (`m8/PLAN.md` 14.5 item 1). The review found the math function list written
by hand in about 24 files. The row asks for one table per function, which the compiler, the docs
generator, the skip list and the probes read. **Done when** a port's flag and default are declared
once, the docs, skips and probes derive from the table, and the bytes oracle is unchanged.

The owner's order of 23 December 2026 puts this row last of the refactoring rows: 646 and 653,
then 642, 807, 803 and 804. Row 807's row is not on master yet (branch `varka-807`).

## 2. The admission check, done

### 2.1 The inventory

Three functions of three kinds: `cbrt` (per-lane call, no port), `sinh` (port off by default,
with a dispatched form) and `atan2` (two operands, port on by default).

    X=':!sql/varka/plans'
    git grep -n -i cbrt -- . $X                  # 149 lines, 53 files
    git grep -n -i -P '(?<!a)sinh' -- . $X       # 1141 lines, 119 files
    git grep -n -i atan2 -- . $X                 # 1801 lines, 132 files

Sorted by path and by whether a main-code line is a comment (lines / files):

| class of site | cbrt | sinh | atan2 | what the row does with it |
| :--- | ---: | ---: | ---: | :--- |
| main code | 7 / 5 | 33 / 8 | 91 / 10 | 3.2 and 3.3 |
| main comments | 4 / 3 | 48 / 8 | 63 / 8 | stay |
| test and benchmark code | 20 / 7 | 147 / 15 | 423 / 22 | 3.4, mostly stay |
| docs (`.md`) | 7 / 3 | 8 / 4 | 7 / 3 | held by checks |
| hand-kept `.tsv` | 22 / 1 | 10 / 3 | 4 / 2 | held by checks |
| generated (json, timings) | 14 / 4 | 186 / 6 | 185 / 7 | stay generated |
| committed results, canary output | 21 / 5 | 564 / 39 | 910 / 51 | never edited |
| tools and canary sources | 13 / 2 | 27 / 3 | 24 / 3 | stay |
| Spark's own files | 41 / 25 | 118 / 38 | 94 / 32 | stay |

`cbrt` is named in 28 files of Varka's own (53 less Spark's 25), `sinh` in 81, `atan2` in 100.

Main code, hand-written lines that are not comments, per file:

| file (under `E`) | cbrt | sinh | atan2 | what the line is |
| :--- | ---: | ---: | ---: | :--- |
| `VarkaMathCompiler.java` | 3 | 6 | 17 | class table (137-168), arms (190-227), ports |
| `varka/VarkaVectorIR.java` | 1 | 1 | 1 | the `MathFn` constant (717-735) |
| `varka/VarkaVectorWalk.java` | 1 | 1 | 1 | a grouped `case` over every `MathFn` (1588) |
| `varka/VarkaMathBinding.java` | 1 | 1 | 2 | the JDK's operator names |
| `varka/VarkaFamily.java` | 1 | 1 | 1 | the family's description, a list of names |
| `varka/VarkaEmitOptions.java` | 0 | 8 | 9 | the flag, at every place an option has |
| `varka/VarkaEmitOption.java` | 0 | 3 | 3 | the flag's `TABLE` entry |
| `varka/VarkaMathPort.java` | 0 | 12 | 51 | the port itself, `of`, `answersSparksCall` |
| `varka/VarkaMathDomain.java` | 0 | 0 | 4 | `atan2`'s `+ 0.0` form |
| `varka/VarkaSameAnswer.java` | 0 | 0 | 2 | `atan2`'s operand order |

What the three show:

* **Every function** has a class table entry, an arm, a `MathFn` constant, a binding name, a
  word in two lists of names (family text, docs paragraph), a coverage row, a scalar oracle arm
  and, where its compile declines without a baked lane count, two matrix skips.
* **Every port** (`sinh`, `atan2`, not `cbrt`) adds its flag: `git grep -w -i
  -E '(with)?mathPortSinh'` hits `VarkaEmitOptions`, the `TABLE` entry, the compiler, the coverage
  and option suites, `VarkaMatrixRuns`, `VarkaMatrixSuite` and `option-classes.tsv`.
* **Peculiar to one:** `sinh`'s dispatched form; `atan2`'s arm, literal guard, `+ 0.0`,
  same-answer rule, depth cap and haversine benchmarks. `cbrt` has nothing of its own.

The 17 flags `mathPort*` are 16 ports and `mathPortDispatch`. The 16 are read in
`VarkaMathCompiler.flagged` (430-444) and, for `hypot`, at line 499.

### 2.2 No key is one to one

| the things | count | why they differ |
| :--- | ---: | :--- |
| function names (`OWNERS`) | 26 | one a class; `log(b, x)` shares `Logarithm` with `log` |
| `MathFn` constants | 18 | has `SQRT`, has no `hypot`; `sec` uses `COS`, `log2` uses `LOG` |
| port flags | 16 | one serves several names (`LOG`: `log`, `ln`, `log2`) |
| `mathPortDispatch` | 1 | serves `sinh`, `exp`, `sin`, `cos`, `atan2` |

So the table is keyed by **port**: it is where a flag lives. The 26-name class table stays in the
compiler, which already has it once.

### 2.3 Can the derived things be derived?

Checked by a throwaway script over the committed files (no JVM, not committed).

* **Docs math cells.** `coverage.json` has 33 math rows. For 30, the `math_form` cell is exactly
  what (port's default, port's source `fdlibm` or Intel, `MathFn`'s owner class, port exact on
  x86 JDK 25) give. The other 3 (`asinh`, `acosh`, `atanh`) have no port and keep a hand cell.
  The ports' facts in the script were typed in from the code, not read from it.
* **Matrix skips.** `skips.tsv` has 71 math lines: 34 each under `validityByWidth=false` and
  `lanesOverride=16`, and 3 for `hypot`. Under the two lane configurations every projection row
  has a line but `asin`, `acos`, `atan` and `hypot`. So the set is the rows whose compile
  declines under the configuration. No column of a table gives it: `atan2` defaults to its port
  and still declines, since its arm asks for a baked lane count before the port gate. The 15
  reasons over 61 of the lines are free text. The lines stay; a check compiles and holds the set.
* **What would break.** `VarkaEmitOptionClassSuite` finds an option's readers by the text
  `.mathPortSinh()`. A table of method references (`VarkaEmitOptions::mathPortSinh`) would leave
  that text nowhere and fail 16 rows. So the table reads the flag with a `switch` of calls.

## 3. The design

### 3.1 The table: `E/varka/VarkaMathPortFlag.java`

A Java enum, one constant a port, 16 constants:

    public enum VarkaMathPortFlag {
      SIN(MathFn.SIN, "mathPortSin", Source.INTEL_LIBM),
      // ... SINH, COSH, TANH, ASIN, ACOS, ATAN, ATAN2, EXP, EXPM1, LOG, LOG10, LOG1P, POW, COS
      HYPOT(null, "mathPortHypot", Source.FDLIBM);

      /** Whose algorithm the port is; the docs print it. */
      public enum Source { FDLIBM, INTEL_LIBM }

      public @Nullable MathFn fn();          // null for hypot, which has no per-lane call
      public String option();                // the name in VarkaEmitOption.TABLE
      public Source source();
      /** The port's flag in {@code options}: an exhaustive switch, no default arm. */
      public boolean on(VarkaEmitOptions options);
      public static Optional<VarkaMathPortFlag> of(MathFn fn);
    }

Each column has a reader: `fn` the compiler and the docs test; `on` the compiler and the docs
test; `source` the Intel gate and the docs cell; `option` the suites of section 5. The name
keeps the `VarkaMath` prefix that `option-classes.tsv` requires of a reader, and is not one
letter from the existing `VarkaMathPort`.

### 3.2 The compiler

`flagged` loses its 15-arm `switch` and its `default -> false`:

    var port = VarkaMathPortFlag.of(fn);
    if (port.isEmpty()) return false;
    boolean on = port.get().on(options) || dispatches(fn, options);
    return on && (port.get().source() != Source.INTEL_LIBM || intelSinCosPays(options));

This is the same answer: `dispatches` is false for every function but `sinh`, `exp`, `sin` and
`cos`, which are the four arms that `||` it today. `hypot` reads `VarkaMathPortFlag.HYPOT.on`.

The 26-name class table (`OWNERS`, 137-168) stays where it is: it is written once, and
`VarkaCoverageSuite`'s scan (3351) counts as admitted only the classes that have an arm.
Nothing else in main code moves. `VarkaMathPort.of`, `answersSparksCall`, `portOf`, `dispatches`
and the arms stay: they hold behaviour, not a second copy of the flag.

### 3.3 The docs, the skips and the name lists

* **Docs generator** (`TS/.../VarkaCoverageSuite.scala`): `intelCell` and the hand
  `exactForms(n)`, `portArm` and `portKind` of each one-port row (237-266, 2038-2160) become one
  `mathCell(fn)` over `VarkaMathPortFlag` and `VarkaEmitOptions.DEFAULTS`. In the port-arm test
  the gate chain (2976-2991) and the all-ports chain (2996-3004) loop over the constants but
  `TANH`, which stays off as today. Note text stays in the row.
* **Skips:** one test compiles each math row under `VarkaMatrixRuns.CREDIT` and under `CREDIT`
  with each of `validityByWidth=false`, `lanesOverride=16`, `mathPortHypot=false`, `cse=false`
  and `methodByteBudget=0`. The rows that fuse under the first and decline under another must be
  the rows with a harness line in `VarkaMatrixRuns.skips()`; it prints the missing or stale
  lines. `CREDIT` is built from `DEFAULTS`, so no matrix configuration moves it. The test is
  tagged `PinsDefaults`, passes no host refusal, and assumes JDK 25, where the ports are exact.
* **Name lists:** `VarkaMathCompilerSuite` holds that `VarkaFamily.MATH`'s description and the
  math paragraph of `docs/sql-varka.md` (266-268) name every function of the suite's own list
  (`allFunctions()`), which `claimsOnlyMathClasses` already ties to the compiler.
* **The flags in tests:** `flagOn` (`VarkaMathCompilerSuite` 448-467) becomes
  `VarkaEmitOption.named(port.option())` with the value set.

### 3.4 What is deliberately unchanged

* **Oracles.** `VarkaReference.mathDouble`, `VarkaMathExactSuite`'s Spark lambdas,
  `VarkaMathPortSuite`'s list and `VarkaEmitOptionSuite`'s asserts of each default stay
  hand-written. Read from the table, they would compare it with itself.
* **`MathFn`** keeps its constants. It is the IR's, and row 807 decides where it lives.
  `VarkaVectorWalk`'s grouped `case` stays: it is the compiler's exhaustiveness check.
* **`VarkaMathBinding`, `VarkaMathContract`, the census catalog:** facts about the JDK.
* **The option declarations** (row 642): `VarkaEmitOptions`, `TABLE`, `C2_OPTIONS`.
* **Peculiar code:** the `atan2`, `pow`, `hypot` and dispatch arms, `VarkaMathDomain`,
  `VarkaSameAnswer`, the depth caps.
* **Benchmarks and canaries.** Their lists carry query text, data ranges and labels of committed
  results. The canaries run as single files (`java dev/varka_canary/MathHostProbe.java`) and
  cannot load a module class.
* **Spark's own files** and the generated `coverage.json`, `emitted_bytes.json`, census.

### 3.5 Boundary with row 642

642 owns **how an option is declared**: record component, builder, `DEFAULTS`, `TABLE` entry,
`C2_OPTIONS`. 804 owns **which option a math port reads** and everything that asks per function.
The table holds no default. It reads the option, so it works whichever of 642's three styles
(`VARKA-642.md` 3) wins, as long as the record keeps its accessor names. 642 goes first.

### 3.6 Rejected

* **A data file** (`.tsv` or `.json`). The compiler reads the table at every compile, so it would
  need a resource and a parser, and lose the compiler's check that each constant has a flag arm.
  No Python tool needs the ports: `dev/` names a `mathPort` flag nowhere.
* **The columns on `MathFn`.** `hypot` has none, and the IR's enum would read emit options.
* **One constant a function** (26). The flag would be written under `log`, `ln` and `log2`.
* **A generator of the option declarations from the table.** A second declaration style beside
  642's, for 16 of the options.
* **A single set-valued option for all ports.** A redesign: canonical strings and matrix
  configurations would change.

### 3.7 What the row buys

| done-when clause | what this plan does |
| :--- | :--- |
| a port's flag is declared once | one binding a port; its declaration is row 642's |
| a port's default is declared once | met by 642 only; 804 adds no third place |
| docs derive from the table | math cells derived; the prose paragraph is checked |
| skips derive from the table | not derived: checked against what compiles |
| probes derive from the table | not met; question 2 |
| the bytes oracle is unchanged | met |

For a **new port**, five per-port places go (the `flagged` arm, the gate chain line, the
all-ports chain line, the `flagOn` arm, the hand cell) and one file gains two lines (constant and
`on` arm). The option's own places are unchanged and are 642's. For a **new function with no
port**, such as `cbrt`, no place goes: it stays in the same 28 files, and the Build now says
when a skip or a name list misses it.

### 3.7 Registered op counts

None: no node is added or changed.

## 4. Files

| file | part | what |
| :--- | :--- | :--- |
| `E/varka/VarkaMathPortFlag.java` | a | new, the table (about 110 lines) |
| `E/VarkaMathCompiler.java` | a | `flagged`, `hypot`'s read (about 40) |
| `T/varka/VarkaMathPortFlagSuite.java` | a | new (about 90) |
| `T/VarkaMathCompilerSuite.java` | a | `flagOn` (about 25) |
| `sql/varka/matrix/option-classes.tsv` | a | 16 rows' readers: `VarkaMathPortFlag.java` (32) |
| `sql/varka/ADDING_AN_OPTION.md` | a | a math port also gets a constant (about 5) |
| `TS/.../VarkaCoverageSuite.scala` | b | math cells, port-arm test, skip test (about 200) |
| `T/VarkaMathCompilerSuite.java` | b | the name-list test (about 40) |

The `.tsv` lines also lose "the construct only this file makes" from their reason, since the
new file names each `MathFn` too. `dev/varka_matrix_scope.py` reads only an option's scope,
family and nodes from that file (`read_classes`), so the edit widens no matrix. Its `MathFn`
selector test is not affected: the new file is in the `VarkaMath` family.

## 5. Tests, and what each is for

Each fails if the refactoring is undone.

* `VarkaMathPortFlagSuite`, "one port a flag": every `TABLE` option named `mathPort*` but
  `mathPortDispatch` is one constant's `option()`; setting it flips that `on` and no other.
  Fails on a flag added outside the table.
* The same suite, "one reader": no main source but `VarkaMathPortFlag.java` calls a port's
  accessor (`VarkaEmitOptions` and `VarkaEmitOption` aside). Fails on a second `switch`.
* The same suite: `VarkaMathPort.of` answers every unary constant.
* `VarkaEmitOptionClassSuite` (unchanged): holds the new readers column to the source.
* `VarkaCoverageSuite`: `coverage.json` and the docs page compare byte for byte with the derived
  cells. The skip test of 3.3; plant: drop one `sinh` line from a copy of the list and the test
  names it.
* `VarkaEmittedBytesSuite` (unchanged), the bytes oracle: it compares `emitted_bytes.json`.
* `VarkaMathCompilerSuite` (unchanged asserts): the same forms are chosen under every flag.

Commands, each part:

    build/sbt 'catalyst/testOnly *VarkaMathPortFlagSuite *VarkaMathCompilerSuite
      *VarkaEmitOption*Suite *VarkaCoverageSuite *VarkaEmittedBytesSuite *VarkaShapeCacheSuite'
    dev/varka_regen_generated.sh --all
    git diff --exit-code sql/varka/emitted_bytes.json sql/varka/coverage.json docs/sql-varka.md
    dev/varka_emit.sh "sinh(x)" --columns x:double      # prints the shape hash

`VarkaShapeCacheSuite` pins two shape hashes as values (479 and 519). They need not reach the
math nodes, so part a also prints the hash line of every math coverage row before and after, and
the description shows the two lists are equal. Part a changes main code, so it gets the full
option matrix; part b gets the changed suites.

## 6. The measurement

None, by design: the compiler builds the same trees, so there is nothing to time. The proof is
the unchanged bytes and shape hashes of section 5.

### 6.1 Predictions, registered before the run

1. No byte of `emitted_bytes.json`, `coverage.json` or `docs/sql-varka.md` moves in either part.
2. Each part is under 400 counted lines.
3. The skip test agrees with the committed list on its first run. This is the least certain: the
   five sets were read from `skips.tsv`, not from a compile.

## 7. Risks

1. `flagged` answers differently for one function. `VarkaMathCompilerSuite` asserts the form
   for each port with its flag on and off, and the bytes oracle holds the defaults.
2. A row declines under a lane configuration for a reason the skip test does not see, or a
   condition row's four test names need four lines. Prediction 3 shows it; the test then follows
   the list's test names and does not edit the list.
3. The derived docs cell depends on the host. It must not: it asks `answersSparksCall(fn, 25,
   "amd64")`, not the running JVM, and takes an Intel port as exact on x86 without the probe.
4. The table is loaded on the first math compile and reads no `TABLE`, so the executor's start
   cost that `VarkaEmitOptionSuite` guards does not change.

## 8. Sequencing

Two pull requests, each merges alone.

| part | what | counted lines | after |
| :--- | :--- | ---: | :--- |
| 804a | the table, the compiler, its suite, the `.tsv` | about 300 | 642, 807, 803 |
| 804b | docs cells, skip test, name lists | about 250 | 804a |

Shared files with the other refactoring rows:

| row | shared with 804 | so |
| :--- | :--- | :--- |
| 642 | `ADDING_AN_OPTION.md`; 804 reads the flags 642 declares | 642 first |
| 807 | `MathFn`, `MathUnary` imports, if 807 moves them | 807 first |
| 803 | none found; `VARKA-803.md` is not written yet | the owner's order: 803 first |
| 653 | `VarkaCoverageSuite.scala`; parts B to F change the JSON and the skip list | 804 first |
| 646 | none | beside |

Math rows stay in the Scala table under 653 (`VARKA-653.md` 4.6: a row with `math` cannot be a
file), and `skips()` reads `skips.d` too. But 653's part B stops committing the JSON files, so
if it lands first, the `git diff` of section 5 says nothing and the record suites are the proof.
No part needs a build sheet for a second agent: each is one sitting.

### 8.1 Open questions, each with a recommendation

1. **"A port's flag and default are declared once."** 804 alone cannot meet it: a default is
   written in `DEFAULTS` and in `TABLE` today. Recommend: score it jointly with 642; 804 adds no
   third place.
2. **"Probes derive from the table."** No probe holds a list of functions that the table can
   replace. `VarkaMathProbe` checks `sin` and `cos`, chosen in `VarkaMathIntelSinCos`; the
   canaries measure Spark's methods and cannot load the class. Recommend: drop "probes" from the
   done-when, with the row's owner agreeing.
3. **"Instruction sets where the port pays."** There is one case, `intelSinCosPays`, so no
   column: `source` picks it. Recommend: add a column when a second gate is measured (`m10`
   items 131 and 134). This row does not build item 134's table, which is keyed by operator.
4. **Skips: check or generate?** The check reads the compiler and not the table, so "skips
   derive from the table" holds only through it. Recommend check: the set depends on the
   compiler's arms, the reasons are hand text, and row 653 gives a new skip a file of its own.
5. **The row's other columns** (family, exact form, oracle, docs text). Family is read by
   nothing. Exact form follows from default, source and owner. Oracle and docs text have one
   reader each and stay with it. Recommend: leave them out.
6. **`Owner.row` and "not fused yet".** All 26 classes have an arm, so the `default` that reads
   the row is not reached. Recommend: a later cleanup, not this move.

## 9. Outcome
