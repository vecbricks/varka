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

The owner's order of 23 December 2026 puts this row last of the refactoring rows: rows 646 and
653 (parts A1 and A2 only), then 642, 807, 803 and 804 (`m9/PLAN.md`, #2335).

## 2. The admission check, done

### 2.1 The inventory

Three functions of three kinds: `cbrt` (per-lane call, no port), `sinh` (port off by default,
with a dispatched form) and `atan2` (two operands, port on by default).

    X=':!sql/varka/plans'
    git grep -I -n -i cbrt -- . $X               # 149 lines, 53 files
    git grep -I -n -i -P '(?<!a)sinh' -- . $X    # 1141 lines, 119 files
    git grep -I -n -i atan2 -- . $X              # 1801 lines, 132 files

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
      public boolean portFlagOn(VarkaEmitOptions options);
      public static Optional<VarkaMathPortFlag> of(MathFn fn);
    }

Each column has a reader: `fn` the compiler and the docs test; `portFlagOn` the compiler and the
docs test; `source` the Intel gate and the docs cell; `option` the suites of section 5. The name
keeps the `VarkaMath` prefix that `option-classes.tsv` requires of a reader, and is not one
letter from the existing `VarkaMathPort`.

The method is `portFlagOn`, not `on`, and its javadoc names the node kinds its flags change,
`MathUnary` and `MathBinary`. `VarkaEmitOptionClassSuite` links each option to its node kind by
that name in a reader, or by any file that names the node and holds the text of the reading
method's name and `(`. With `on`, that second test matches `on(` anywhere and checks nothing.

**The default.** Part a changes the default of each of the 16 `TABLE` entries from a literal to
`VarkaEmitOptions.DEFAULTS.mathPortSin()` and so on. `TABLE` may read `DEFAULTS`; `DEFAULTS`
still never loads `TABLE`. A port's default is then written once. The hand asserts of each
default in `VarkaEmitOptionSuite` stay as the oracle.

`dev/varka_matrix_scope.py` reads `TABLE` as text, and an entry that names a `VarkaEmitOptions.X`
it cannot read makes a run plan every configuration, `VarkaEmitOptions.DEFAULTS` included. So
part a teaches it `VarkaEmitOptions.DEFAULTS.x()`: the argument of `DEFAULTS` at the position of
the record component `x`, put in place before the `UNRESOLVED` test. A flipped default then
still reads as "values changed". `--selftest` gains that case and the flip.

### 3.2 The compiler

`flagged` loses its 15-arm `switch` and its `default -> false`:

    var port = VarkaMathPortFlag.of(fn);
    if (port.isEmpty()) return false;
    boolean on = port.get().portFlagOn(options) || dispatches(fn, options);
    return on && (port.get().source() != Source.INTEL_LIBM || intelSinCosPays(options));

This is the same answer: `dispatches` is false for every function but `sinh`, `exp`, `sin` and
`cos`, which are the four arms that `||` it today. `hypot` reads
`VarkaMathPortFlag.HYPOT.portFlagOn`.

The 26-name class table (`OWNERS`, 137-168) stays where it is: it is written once, and
`VarkaCoverageSuite`'s scan (3351) counts as admitted only the classes that have an arm.
Beside this, main code changes only in the 16 defaults of 3.1 and in `OWNERS`' visibility (3.3).
`VarkaMathPort.of`, `answersSparksCall`, `portOf`, `dispatches` and the arms stay: they hold
behaviour, not a second copy of the flag.

### 3.3 The docs, the skips and the name lists

* **Docs generator** (`TS/.../VarkaCoverageSuite.scala`): `intelCell` and the hand form,
  `portArm` and `portKind` of the rows that have a `MathFn` or are `hypot` (237-266, 2038-2160)
  become `mathCell(fn: Option[MathFn], operator: Option[Operator] = None)`. `None` is `hypot`,
  and each row keeps the operator it passes today (`sec` and `log2` pass none). `MathCell` and
  `exactForms` stay; `asinh`, `acosh` and `atanh` keep their hand cell. The rule:
  * the port is `HYPOT` for `None`, else `VarkaMathPortFlag.of(fn)`, which may be empty;
  * it is *exact* if its source is `INTEL_LIBM` (no call: the probe reads the running JVM),
    else `answersSparksCall(fn, 25, "amd64")`, or for `hypot` `hypotAnswersSparksCall(25)`;
  * `portArm` is *exact*, and `portKind` follows the source;
  * the form is the port's if it is exact and on in `DEFAULTS`, else the per-lane call of
    `fn.owner()`, `Math` or `StrictMath`.
* **The port-arm test:** one list, the constants with source `FDLIBM`, a non-null `fn` and not
  `TANH`, replaces the gate chain (2976-2987) and the all-ports chain (2994-2997): `gateOpen` is
  `answersSparksCall` over the list, and `ports` sets each one's flag with
  ``VarkaEmitOption.named(port.option).asInstanceOf[VarkaEmitOption.Flag].`with`(o, true)``.
  `intelOpen` and `intelPorts` stay as they are. Note text stays in the row.
* **Skips:** one test compiles each math row under `VarkaMatrixRuns.CREDIT` and under `CREDIT`
  with each of `validityByWidth=false`, `lanesOverride=16`, `mathPortHypot=false`, `cse=false`
  and `methodByteBudget=0`. The rows that fuse under the first and decline under another must be
  the rows with a harness line in `VarkaMatrixRuns.skips()`; it prints the missing or stale
  lines. `CREDIT` is built from `DEFAULTS`, so no matrix configuration moves it. The test is
  tagged `PinsDefaults`, passes no host refusal, and assumes JDK 25, where the ports are exact.
* **Name lists:** `VarkaMathCompilerSuite` takes the 26 names from `VarkaMathCompiler.OWNERS`,
  which part a makes package-private, and holds that each is named, as a whole word, in the
  parentheses of `VarkaFamily.MATH`'s description, and in backticks in the sentence of
  `docs/sql-varka.md` that begins "Today Varka fuses".
* **The probe's list:** `VarkaMathPortFlagSuite` reads `FNS` out of
  `dev/varka_canary/MathHostProbe.java` as text and holds it to the names of every `MathFn` but
  `SQRT`, in lower case, and `hypot`.

### 3.4 What is deliberately unchanged

* **Oracles.** `VarkaReference.mathDouble`, `VarkaMathExactSuite`'s Spark lambdas,
  `VarkaMathPortSuite`'s list, `VarkaEmitOptionSuite`'s asserts of each default and the `switch`
  in `VarkaMathCompilerSuite.flagOn` stay hand-written. Read from the table, they would compare
  it with itself: `flagOn` is what catches two constants bound to each other's flags.
* **`MathFn`** keeps its constants. It is the IR's, and row 807 decides where it lives.
  `VarkaVectorWalk`'s grouped `case` stays: it is the compiler's exhaustiveness check.
* **`VarkaMathBinding`, `VarkaMathContract`, the census catalog:** facts about the JDK.
* **The option declarations** (row 642): `VarkaEmitOptions`, `TABLE` but for the 16 defaults of
  3.1, `C2_OPTIONS`.
* **Peculiar code:** the `atan2`, `pow`, `hypot` and dispatch arms, `VarkaMathDomain`,
  `VarkaSameAnswer`, the depth caps.
* **Benchmarks and canaries.** Their lists carry query text, data ranges and labels of committed
  results. The canaries run as single files (`java dev/varka_canary/MathHostProbe.java`) and
  cannot load a module class, so the probe's list is checked, not derived.
* **Spark's own files** and the generated `coverage.json`, `emitted_bytes.json`, census.

### 3.5 Boundary with row 642

642 owns **how an option is declared**: record component, builder, `DEFAULTS`, `TABLE` entry,
`C2_OPTIONS`. 804 owns **which option a math port reads** and everything that asks per function.
642 goes first. The table holds no default and reads the option, so it works whichever of 642's
three styles (`VARKA-642.md` 3) wins. If 642 has moved the options, check before part a:

* the accessor names: `portFlagOn` calls whatever now reads a port's flag;
* the option lookup: if `TABLE`, `named` or `Flag.with` changed, the suites use what replaced
  them;
* the default: if 642 left it written once, drop the `TABLE` edit of 3.1; else make the second
  place read `DEFAULTS`;
* the declaring files: "one reader" (section 5) and `VarkaEmitOptionClassSuite` leave out the
  files that declare options, today two by name.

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
| a port's default is declared once | met: `TABLE` reads `DEFAULTS` |
| docs derive from the table | math cells derived; the prose paragraph is checked |
| skips derive from the table | not derived: checked against what compiles |
| probes derive from the table | not derived: the probe's list is checked; question 2 |
| the bytes oracle is unchanged | met |

For a **new port**, four per-port places go (the `flagged` arm, the gate chain line, the
all-ports chain line, the hand cell) and one file gains two lines (constant and `portFlagOn`
arm). The option's own places are unchanged and are 642's, and `flagOn`'s arm stays. For a
**new function with no port**, such as `cbrt`, no place goes: it stays in the same 28 files, and
the Build now says when a skip, a name list or the probe's list misses it.

### 3.8 Registered op counts

None: no node is added or changed.

## 4. Files

| file | part | what |
| :--- | :--- | :--- |
| `E/varka/VarkaMathPortFlag.java` | a | new, the table (about 110 lines) |
| `E/VarkaMathCompiler.java` | a | `flagged`, `hypot`'s read, `OWNERS` visibility (about 40) |
| `E/varka/VarkaEmitOption.java` | a | 16 defaults read `DEFAULTS` (about 35) |
| `dev/varka_matrix_scope.py` | a | reads such a default, self-test (about 50) |
| `T/varka/VarkaMathPortFlagSuite.java` | a | new, with the probe check (about 120) |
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
  `mathPortDispatch` is one constant's `option()`; setting it flips that `portFlagOn` and no
  other. Fails on a flag added outside the table.
* The same suite, "one reader": no main source but `VarkaMathPortFlag.java` calls a port's
  accessor (`VarkaEmitOptions` and `VarkaEmitOption` aside). Fails on a second `switch`.
* The same suite: `VarkaMathPort.of` answers every unary constant.
* The same suite, the probe's list (3.3); plant: drop one name from a copy of the probe's text.
* `VarkaEmitOptionClassSuite` (unchanged): holds the new readers column to the source.
* `VarkaEmitOptionSuite` (unchanged): the defaults, asserted by hand, and they load no table.
* `VarkaCoverageSuite`: `coverage.json` and the docs page compare byte for byte with the derived
  cells. The skip test of 3.3; plant: drop one `sinh` line from a copy of the list and the test
  names it.
* The name-list test (3.3); plant: take `sin` out of a copy of each text, which `asin` must not
  satisfy.
* `VarkaEmittedBytesSuite` (unchanged), the bytes oracle: it compares `emitted_bytes.json`.
* `VarkaMathCompilerSuite` (unchanged asserts and `flagOn`): the same forms are chosen under
  every flag.

Commands, each part:

    build/sbt 'catalyst/testOnly *VarkaMathPortFlagSuite *VarkaMathCompilerSuite
      *VarkaEmitOption*Suite *VarkaCoverageSuite *VarkaEmittedBytesSuite *VarkaShapeCacheSuite'
    dev/varka_regen_generated.sh --all
    python3 dev/varka_matrix_scope.py --selftest                  # part a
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
3. The derived docs cell depends on the host. It must not: an Intel port is taken as exact with
   no call, since `answersSparksCall` for `sin` and `cos` runs the probe on the running JVM
   whatever architecture it is asked about.
4. The table is loaded on the first math compile and reads no `TABLE`, so the executor's start
   cost that `VarkaEmitOptionSuite` guards does not change.

## 8. Sequencing

Two pull requests, each merges alone.

| part | what | counted lines | after |
| :--- | :--- | ---: | :--- |
| 804a | table, compiler, defaults, scope tool | about 390 | 646, 653 A1/A2, 642, 807, 803 |
| 804b | docs cells, skip test, name lists | about 250 | 804a |

Shared files with the other refactoring rows:

| row | shared with 804 | so |
| :--- | :--- | :--- |
| 642 | `ADDING_AN_OPTION.md`, `VarkaEmitOption.java`; the flags 642 declares | 642 first |
| 807 | `MathFn`, `MathUnary` imports, if 807 moves them | 807 first |
| 803 | none: `VARKA-803.md` leaves `VarkaMathPort.java`'s lane guards | the owner's order: 803 first |
| 653 | `VarkaCoverageSuite.scala`; parts B to F move the JSON and the skips | A1, A2 first |
| 646 | none | beside |

Part b is written for 653's layout. Under the owner's order only A1 and A2 are in, and they move
no list: `coverage.json` and `skips.tsv` are still committed. Parts B to F wait for rows 654 and
656. Part b holds either way: math rows stay in the Scala table (`VARKA-653.md` 4.6: a row with
`math` cannot be a file), and `skips()` reads `skips.d` too. Once B has landed the JSON files
are no longer committed, so the `git diff` of section 5 says nothing of them and the record
suites are the proof; once D has landed, the docs tables are written by the render commit, not
by part b. No part needs a build sheet for a second agent: each is one sitting.

### 8.1 Open questions, each with a recommendation

1. **"A port's flag is declared once."** The declaration is row 642's, and its style is not
   chosen. Recommend: score it jointly with 642; 804 adds the one binding.
2. **"Probes derive from the table."** The one probe list, `MathHostProbe.FNS`, names the JDK's
   methods and runs where no module class can be loaded. Recommend: score "derive" as "held by
   a check" for probes, with the row's owner agreeing.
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

Parts 804a and 804b built on `varka-804-table`, two commits of one branch, since together they
stay under the size cap. CI's suites, regeneration check and option matrix have not run yet, so
the predictions of 6.1 are not scored.

Where master had moved, or the plan missed a reader:

* Row 642 sets `DEFAULTS` by name, so `dev/varka_matrix_scope.py` reads the value of `.x(...)`
  in that chain, not a positional argument.
* `dev/varka_msg_check.py` also reads `TABLE` as text (its check of flipped defaults, VARKA-805,
  merged after the plan), and would have counted all 16 entries as flips. It now reads a default
  taken from `DEFAULTS` as the literal set there.
* `VarkaMathPortFlagSuite` joins `EXCLUDED` in `dev/varka_matrix.sh`: no configuration moves
  what it checks.
* The open questions of 8.1 are taken as recommended.

*29 December 2026.* Merged as #2522; Build 52266666817 and the full option matrix 52311047745 of the
fork are green. The predictions of 6.1 are still not scored.
