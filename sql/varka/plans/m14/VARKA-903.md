# VARKA-903: Doubles and floats from text

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or run in Java for
this plan; section 2 has what was checked in Python.*

`CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, `LN` the
folder `src/main/java/io/github/vecbricks/vechrono/numbers` of `vecbricks/vechrono`, which row 901
makes. *Odd*, *accepted* and *marked* are the words of `PLAN.md` and `VARKA-898.md`. `RN` is the
nearest double, or float, with the even one of two that are equally near.

## 1. Where this came from

Row H of `PLAN.md`: its 3.4 has the kernel and the rule "right by the last bit or odd", and 6.2 the
proofs. The digits and the scale are row 902's. The rounding is row 366's (`../m9/VARKA-366.md`),
a row of milestone 10 for a cast of decimals that may stay unbuilt (section 7, 3).

**Done when** the casts of a text to `DOUBLE` and `FLOAT` give Spark's bits for every accepted text,
shown by a proof and by the night's run; the algorithm was merged in vechrono first; and row 896's
bar is met at 512 bits, or section 9 says why not. **If the accepted list cannot be shown exact, the
row is withdrawn.** There is no option for an inexact one.

## 2. The admission check, done

1. **Spark uses the JDK.** `Double.parseDouble` and `Float.parseFloat` of the whole text, and
   `Cast.processFloatingPointSpecialLiterals` for `inf`, `nan` and their kin when those throw
   (`CastUtils.java`, `stringToDoubleExact`; `Cast.scala:1963` and :1988). `TRY_CAST` is the cast
   without ANSI (`Cast.scala:2182`).
2. **The JDK takes much that we do not**: exponents, blanks around, `1d`, `1f`, `0x1p3`, `NaN`. All
   are odd in 903b. `Double.toString` writes an exponent from 10 million on and below 0.001, so a
   column of large doubles that Spark itself wrote is odd as a whole, and row 898's giving up holds
   it at the row path's speed. Part 903d reads such texts (3.5). **Between 0.001 and 0.1 it writes
   zeros in front and up to 17 digits that count**, as `0.0032714205467505586`. Since row 901 counts
   the value and not the digits, these are accepted.
3. **The domain is row 366's.** An accepted text is `u / 10^f`, with `u < 10^18` and `f` from 0 to
   **22**. Row 366 stops at 18, and its window goes to 27 (`VARKA-366.md` 2.1, step 3). `10^22` is
   the last power of ten that a double holds exactly. Not zero, the value is at least `10^-22` and
   below `10^18`: no subnormal, no overflow, for floats too.
4. **The JDK promises the nearest.** The Javadoc of `Double.valueOf(String)` and its twin for floats
   says that the exact value is rounded once, by the rule of IEEE 754. So `RN` is the target, and
   `BigDecimal` is a second oracle (`VARKA-366.md` 0, item 2).
5. **Row 366 cannot be used as it is.** It is a tree of nodes in a generated kernel, with the scale
   a constant: the two words of its table are constants of a product that C2 sees as 32-bit halves,
   and the step for ties is left out at compile time where the scale has none. Here the scale is a
   value of the row, and the code is a pre-pass with no nodes. What carries over is the algorithm,
   the table, the two-test rule for ties, its proof and its twin in plain longs.
6. **State of row 366**: planned, in milestone 10's list, and needed by none of its six targets
   (`../m10/rows/366.md`). Parts of it are on local branches and in no merged commit. What this row
   takes from them:

   | commit, branch | file | lines |
   | :--- | :--- | ---: |
   | `da4b36cccf5`, `varka-366a1-nodes` | `CG/varka/VarkaDecimalReciprocals.java`, the table | 103 |
   | the same | tests `ExactToFloatingScalar`, the rounding in plain longs, and `VarkaExactToFloatingSuite` | 235, 408 |
   | `e917b705180`, `varka-366a2-proof` | the checks in `VarkaProofFiles` | 86 |

   The proof was never rendered, and no solver has run it. `ReinterpretLane` is in the tree from
   another row. This plan needs none of the nodes.
7. **The arithmetic was tried in Python**, with 150,000 texts each for doubles and floats, drawn
   five ways: any text, doubles on and beside the middle of two, floats beside the middle of two,
   zeros in front, and with an exponent. 0 differences from the exact value rounded once. The exact
   arm took the second product 65,738 times and the step for ties 9,781 times; 37,654 texts had an
   `f` over 18. Fifteen faults planted in the rounding and the exponent were all found; one of them,
   the tie without its second test, by 2 texts of 20,000 (`results/VARKA-900-number-text-check.txt`). The
   script runs the steps of 3.1 for each type and each `f`, 0 too. Its first version took a shortcut
   for a `FLOAT` with `f` of 0, and so did not see that the plan left the way open to round twice
   there.

## 3. The design

### 3.1 Two arms

**Accepted**: row 902's texts, without the limits of a type, and with at most 22 digits after the
point. So `u`, `f` and the sign come from row 902's calculation.

**The quotient, in lanes**, for `u <= 2^53`. That is every text of 15 digits that count and most of
16:

- `DOUBLE`: `q = (double) u / 10^f`. Both operands are exact, `10^22` too, since `5^22 < 2^53`. So
  it is one rounding, and right.
- `FLOAT`: the same `q`, then `r = fma(-q, 10^f, u)`, which is exact. If `r` is not 0 and the last
  bit of `q` is 0, `q` moves one step toward the side of `r`. That is `u / 10^f` **rounded to odd**.
  Then one conversion to `FLOAT`. Rounding to odd at 53 bits and then to the nearest at 24 is one
  right rounding (`VARKA-366.md` 2.2). `PLAN.md` 3.4 forbids the way through a double, and means a
  double that was rounded to the nearest.

The powers come from a table of 32 doubles by `f & 31`, as in `VARKA-902.md` 3.2, with its two
forms. Only 23 are powers. A text may have `f` of 23, a point and 23 digits, and a refused one any
`f`: both read a 1 there, and are odd by the test of `f`.

**The exact arm, one row at a time**, for `u > 2^53`: row 366's steps in plain longs, with
`Math.unsignedMultiplyHigh`. The table has two longs for each `f` from 1 to 22, rounded up. **This
arm is not the rare one**: prices do not reach it, but coordinates and results of a computation
mostly do. Of the 111,126 coordinates in `canada.txt`, a file that parsers are measured with, 91%
have `u > 2^53`. For `FLOAT` the result is rounded to odd at 53 bits and then narrowed. The block's
mask says which rows need this arm, and a loop walks its bits.

**With `f` of 0 and `u > 2^53` there is no product**: a `DOUBLE` is `(double) u` and a `FLOAT` is
**`(float) u`, from the long itself, never through a double**. Each rounds once.
`576460786663161857` is `2^59 + 2^35 + 1`, just over the middle of two floats: the right answer is
`2^59 + 2^36`, and through a double the 1 is lost and the even one, `2^59`, comes out. So
`parseFloat` of the vectors, which gives doubles, takes the float that was made and widens it, which
is exact.

*Why not in lanes?* Two full products of 64 bits with a factor that differs by lane take eight
products of halves, a count of zeros, and shifts by lane. The plain form has the product of 64 bits
in the CPU. Section 6 has a column where all rows need it and one where half do. If the kernel
misses the bar in one of them and the plain arm is over half of its time, the lanes are a row of
their own.

**Why a second product and a step for ties, when other parsers have neither?** FastDoubleParser
takes one product and leaves to the JDK what it cannot decide. Its table is rounded down, so each
number that is exactly a double with `u > 2^53`, as `1234567890123456.50`, goes the slow way. With
us such a text would be odd, and a column of them too. The table rounded **up** avoids it. That
parser is no oracle either, and its table must not be compared with ours.

**The sign is set last**, in the bits of the result, so `-0.0` and `-0` keep it. A zero never goes
to the exact arm.

### 3.2 The library

In `VNumbers`:

```java
/** The double of a decimal text, or NaN where the text is reported. Which texts are reported may
    change: the list only gets shorter. */
public static DoubleVector parseDouble(LongVector word0, LongVector word1, LongVector word2,
    LongVector length)
/** The float of the same, as a double that holds it exactly, or NaN. */
public static DoubleVector parseFloat(..)
public static double parseDouble(long word0, long word1, long word2, int length)
public static float parseFloat(..)
/** Over arrays; returns the count of reported rows. */
public static int parseDoubles(byte[] bytes, int[] offsets, int rows, double[] values,
    long[] parsed)
```

- **`NaN` is the mark** of a reported text, since no accepted text is one. Row 899's `REPORTED`
  cannot be used: its bits are those of `-0.0`.
- The vector methods need both arms. The exact one takes lanes out and puts them back, in a branch
  that a vector with no such row does not enter. `parseDoubles` works by blocks, as Varka does.
- **The contract**: `Double.parseDouble` and `Float.parseFloat`, bit for bit.
- **The exact arm is a class of its own**, `LN/ExactRounding.java`, with the paper named in it
  (Mushtak and Lemire 2023, and Lemire 2021, both in `sql/varka/papers`, CC BY 4.0). No code is
  copied from any library.

### 3.3 Varka

`CG/varka/DoubleTextLanes.java`, for the targets `DOUBLE` (`TEXT_DOUBLE`) and `FLOAT`
(`TEXT_FLOAT`), with the exact arm beside it as `ExactRounding`. Its table is row 366's
`VarkaDecimalReciprocals`, which 903a brings if row 366 has not, and there is no second one. The
patch calls `toString`, `parseDouble` or `parseFloat`, and the special literals, as `Cast` does
without ANSI.

The result goes into kernels for doubles as a `ColumnRef`. Under ANSI `Unmarked` is above it; a
marked row holds 1.0.

### 3.4 An exponent (L3 and 903d)

In 903b a text with an `E` is odd. 903d takes it, **if** row 896's `sxe` has a share over its stop,
and a column without an `E` loses under 0.03 by it. What is new is the reading, and one more case of
the rounding:

- **The `E`** is found as the point is, after an `or` with `0x20` a byte; a block without one is
  done after this test. The text before it is read as above. Behind it come a sign or none and one
  or two digits, which a shift of two words brings into one.
- **`p` is the exponent less `f`**, and -22 to 22 is taken. For `p` up to 0 all is as in 3.1.
- **`p > 0` and `u <= 2^53`**: one product of two exact doubles, `u * 10^p`. For a `FLOAT` it is
  rounded to odd by the sign of `fma(u, 10^p, -q)`.
- **`p > 0` and `u > 2^53`**: `5^p` fits in 64 bits, so **one product of 64 by 64 bits is the exact
  value**, with no table rounded, no second product and no window for ties: a tie is where all bits
  below the half are 0.
- **A `FLOAT` can be too large**: `u * 10^p` goes up to `10^40`. The cast to `FLOAT` then gives
  infinity, as the JDK does for the text. A `DOUBLE` cannot be.

The largest double with 17 digits that is read so is near `10^39`. All of this is in the script: an
exponent in 150,000 texts a type, 0 differences.

### 3.5 What is deliberately unchanged

Row 366's kernel and its nodes. A value of the digits from `10^18` on, more than 24 bytes, special
values: odd. Exponents of decimals (902). No option trades the last bit for speed.

### 3.6 Registered op counts

No emitted node is new.

## 4. Files

| file | what | part |
|---|---|---|
| library: `LN/ExactRounding.java`, `LN/DoubleText.java`, `LN/VNumbers.java`, `README.md`, `CHANGELOG.md`; `ExactRoundingTest`, `DoubleTextTest`, faults, `dev/mutants.txt` | 3.1, 3.2 | L1, L2 |
| library: `src/jmh` `ParseNumberBenchmark`, `bench/results` | section 6 | L2 |
| `CG/varka/VarkaDecimalReciprocals.java`, `VarkaProofFiles.java`; `sql/varka/proofs/decimal_to_floating.smt2`, `double_text.smt2` and their lines in the README there | section 5 | a |
| `CG/varka/DoubleTextLanes.java`, `ExactRounding.java`, `TextLanes.java`, `TextPatches.java`, `CG/VarkaTextCompiler.java` | 3.3 | b |
| `sql/catalyst/src/test/java/.../codegen/varka/VarkaTextNeighboursSuite.java`, which 909b made | the targets `DOUBLE` and `FLOAT` (`VARKA-909.md` 3.2), 10 lines | b |
| `sql/core` tests: sections of `VarkaTextCastBenchmark`, results, the constants a width | section 6 | c |

**Lists kept by hand**: as in `VARKA-899.md` 4, with `double` and `float` over `STRING`.

## 5. Tests, and what each is for

In the library, against `parseDouble`, `parseFloat` and `BigDecimal`:

- **Each `u` below `2^24` with each `f`**, 23 times 16.8 million, at night; every 64th in the normal
  run.
- **The middles**: for doubles each `f` of 0 to 2 where 18 digits can hold one, and for floats each
  `f` from 0 to 15, `'576460786663161857'` by name, the exact middle and one unit to each side.
  `2^53`, and one to each side, where the arms meet. *Fails if the quotient is taken for a `u` that
  no double holds.*
- **The two arms agree** where both are right: `u` from `2^50` to `2^53`.
- **The table** is made again from `BigInteger` and compared.
- **`-0`, `-0.0`, `+0`, `.0`, `0000.0000`** by their bits.
- **Values that are exactly doubles, with `u > 2^53`**, `f` from 1 to 4: `7317770170789331.0`,
  `1234567890123456.50`. *Fails if the table is rounded down.*
- **Rounding that reaches the next power of two**: `9007199254740991.9`, and for a float
  `16777215.9`, also with zeros up to 18 digits. **Floats in the middle with `f` of 0**: `16777217`
  goes down and `16777219` up.
- **With an exponent** (L3): each `p` from -23 to 23 in both arms; `3e`, `3e+`, `e5`, `1e5e`; 24
  bytes as `-1.2345678901234567E-10`; a `FLOAT` of infinity. *Planted faults*: those of the script.
- **Counts that must not be 0**: rows that took the quotient, the exact arm, its second product, the
  step for ties, a move to odd, and a long over `2^53` with `f` of 0. *Each test of drawn texts
  fails if one of them is 0.*
- **Planted faults**: those of the script's rounding, `(float) (double) u` among them.

In Varka:

- **`DoubleTextLanesSuite`** (b; twin at 128 bits): the same counts, against Spark's path without
  ANSI, compared by bits. Blocks with none, one and 64 rows for the exact arm.
- **Rows of `VarkaNumberFromTextSuite`** (b): the three modes; `'1.00000005960464478'` as `FLOAT`,
  which is `1.0000001`, and `'576460786663161857'`, which is `2^59 + 2^36`; `-0.0`; the odd texts of
  item 2, and `-NaN`, `-nan`, `NaNf`, `+inf`, `0x1.2p3d`, for which the patch needs both of Spark's
  steps; an output, a filter, `CASE`, and `max` and `sum` over a subquery. Each query has its Varka
  node and the count of batches that went back. *Each `FLOAT` fails if a double was rounded to the
  nearest on the way.*
- **The proof** (903a): row 366's, by its scales 1 to 22, and the table's index. New in
  `double_text.smt2`: that `r` is exact and has the right sign for `u <= 2^53`, and that the move
  gives the odd one of the two neighbours. *Planted fault*: the move away from `r`. Solvers may not
  finish a division of 53 bits. Then the two facts are cited from Boldo and Melquiond, as
  `VARKA-366.md` 2.2 does, with their conditions checked in the test, and the same statement is
  proved for a format of 11 bits. That counts as shown. A counterexample does not.
- **The night's run** in `varka-fuzz.yml`'s manner: 20 minutes of drawn texts a type, with the
  counts above.

## 6. The measurement

**In the library**: `ParseNumberBenchmark` with doubles of 4 to 10, of 15 and of 17 digits, and
floats of 4 to 7; `Double.parseDouble` over a `String`, `words` and `lanes`; the three widths and
Arm. FastDoubleParser is not timed (owner, 2 January 2027): the JDK is the opponent.

**In Varka**: sections of `VarkaTextCastBenchmark` (898f), which asserts the plan of each arm; the
rules of a run are `VARKA-898.md` 6's. Arms: row path, `LANES`, `WORDS`. `v` is the cast, in
`SELECT max(v) FROM (SELECT .. AS v FROM t)`.

| section | the cast, the odd texts | odd rows |
| :--- | :--- | :--- |
| `DOUBLE`, 1 to 15 digits, row 896's `sx` | `CAST` under ANSI; `1.5e2` | 0, 1, 10% |
| the same | `TRY_CAST`; half that, half `hello` | 1, 100% |
| `DOUBLE`, 17 digits, all for the exact arm | `CAST` under ANSI | 0 |
| `DOUBLE`, 6 and 17 digits by turns | `CAST` under ANSI | 0 |
| `DOUBLE` from 0.001 to 1 as Spark writes it | `CAST` under ANSI | 0 |
| `FLOAT`, 1 to 7 digits; 9 digits | `CAST` under ANSI | 0 |
| `DOUBLE`, `sxe`, in 903d | `CAST` under ANSI; arms with 3.4 and without | 0 with it, 100% without |
| `s <> '' AND CAST(s AS DOUBLE) > 0` | `CAST` under ANSI; a tenth of the texts empty | 0 |

**The rules**, for each width: those of `VARKA-899.md` 6, with the first section for rule 1. A form
is not turned on where the section of 17 digits, or that of both, "loses".

### 6.1 Predictions, registered before the run

1. Prices do not reach the exact arm: it runs on no row of the first section. On doubles that Spark
   wrote from 0.001 to 1 it runs on most.
2. The division is the largest single cost at 512 bits. The kernel takes 1.3 to 1.8 times row 902's.
3. The exact arm takes 5 to 10 ns a row. The section of 17 digits has the largest gain of the row,
   since the JDK leaves its own short way there (`VARKA-896.md` 3.3). Of the two forms `WORDS` is
   nearest to `LANES`, or wins, where both kinds are mixed.
4. Floats cost within 1.3 times of doubles.
5. At 128 bits `WORDS` is chosen.

## 7. Risks

1. *From a long to a double in lanes.* AVX2 has no instruction for it. `u` is at most `2^53`, so two
   halves and two constants give it exactly: the well-known way, and a `fma` is not needed. C2's own
   conversion may fall back to one lane at a time there. The run at 256 bits tells.
2. *`fma` without the instruction* is `BigDecimal` in Java, a thousand times slower. All CPUs of
   `m12/PLAN.md` 6.1 have it. The constant for a machine without it is none for `FLOAT`.
3. *Row 366 is not built.* That is the likely case: none of milestone 10's targets needs it
   (`../m10/rows/366.md`). This plan does not wait for it. L1 starts from the plain form and the
   cases of its suite on 366's branch (section 2, item 6), and 903a brings the table and finishes
   the proof, seven checks a scale.
4. *A rounding fault that 200,000 texts do not show.* One planted fault was found by 2 texts of
   20,000. So the middles are made on purpose, and the proof has to stand before 903b merges.

## 8. Sequencing

L1 and L2 after row 902's L. 903a needs nothing but the tree and can be first of all. 903b after
902a, 903a and L2; then 903c. L3 after L2, and 903d after 903c and L3, by the rule of 3.4. If time
is short, this is the second row to be cut (`PLAN.md` section 5).

**Check again before you start:**

- row 366: merged or not, where its table and its twin in plain longs are, and what its proof holds
  fixed. If it is merged, 903a is `double_text.smt2` alone;
- `VARKA-902.md` section 9: how the scale is given, and whether `ONE_SCALE` was built;
- `VARKA-896.md` section 9: the share of doubles and its bar;
- the JDK in use: a fault of `parseDouble` that was fixed, or a new one;
- `CastUtils.stringToDoubleExact` and the special literals.

| part | title | lines |
| :--- | :--- | ---: |
| L1 | `[VECHRONO-<issue>] Round a decimal to the nearest double or float`: the exact arm after 366's plain form, its table, the quotient one at a time, tests, faults | 500 |
| L2 | `[VECHRONO-<issue>] Read doubles and floats from text, eight at once`: the vector methods, the arrays, mutants, benchmark and results | 450 |
| 903a | `[VARKA-903] Prove that a decimal is rounded right to a double`, branch `varka-903a-proof`: 110 of the table, 60 of its test, 90 of row 366's checks, 110 of `double_text.smt2`'s, 30 of README and solver times; the rendered files are generated | 400 |
| 903b | `[VARKA-903] Cast text to doubles and floats in a kernel`, branch `varka-903b-doubles`: 280 of code, 380 of tests | 660 |
| 903c | `[VARKA-903] Choose how each machine reads doubles`, branch `varka-903c-forms`: the sections, the runs, the constants, section 9 | 300 |
| L3 | `[VECHRONO-<issue>] Read doubles with an exponent`: 3.4 in both forms, tests, faults, results | 220 |
| 903d | `[VARKA-903] Cast texts with an exponent to doubles in a kernel`, branch `varka-903d-exponent`: 90 of code, 110 of tests, 30 of the section | 230 |

Commands: `build/sbt 'catalyst/testOnly *TextLanes*'`, then `build/sbt 'sql/testOnly
*VarkaNumberFromText*'`; `dev/varka_regen_generated.sh --all`.

## 9. Outcome

Not started.
