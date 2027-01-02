# VARKA-902: Decimals from text

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or run in Java for
this plan; section 2 has what was checked in Python.*

`CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, `LN` the
folder `src/main/java/io/github/vecbricks/vechrono/numbers` of `vecbricks/vechrono`, which row 901
makes. *Odd*, *accepted* and *marked* are the words of `PLAN.md` and `VARKA-898.md`.

## 1. Where this came from

Row G of `PLAN.md`: its 3.4 has the kernel, and the trap of `'18'` as `DECIMAL(18,18)`. It adds a
point to row 901's digits. Row 903 uses this row's digits and scale, and row 908 its bound.

**Done when** the cast of a text to a `DECIMAL(p, s)` with `p` up to 18 runs in a kernel in the
three modes with Spark's answers; a text with too many digits never gives a number that looks valid;
the algorithm was merged in vechrono first; and row 896's bar is met at 512 bits, or section 9 says
why not.

## 2. The admission check, done

1. **Spark makes a `BigDecimal` of each text** (`Decimal.stringToJavaBigDecimal`,
   `sql/api/src/main/scala/org/apache/spark/sql/types/Decimal.scala:688`), makes a `Decimal` of it
   and then calls `changePrecision` (`Cast.scala:1914`).
2. **More digits after the point than `s` are no error.** `changePrecision` rounds them, half up
   (`Decimal.scala:379`). So `'1.005'` as `DECIMAL(10, 2)` is 1.01, and is never marked. A column of
   prices with four digits cast to two is an ordinary cast, so the lanes round too (3.2). Trino does
   it on its fast way (`NumberParser.parseShortDecimal`, at `15587ef846a`).
3. **Two errors under ANSI, of two classes.** A text that is no number raises
   `CAST_INVALID_INPUT`. A number too large raises that it does not fit the precision
   (`CastUtils.changePrecisionExact`). The kernel marks both alike and the row path raises the right
   one, so nothing is needed but a test for each.
4. **`TRY_CAST` is the cast without ANSI** here (`Cast.scala:2182` lists fractions, and a decimal is
   one). Both use `Decimal.fromString`, which catches the exception that `BigDecimal` throws for a
   bad text. That cost is Spark's own and stays in the patch.
5. **The value's place.** The kernel computes decimals of up to 18 digits as one long. A column is
   read by `DecimalColumn` (`CG/varka/VarkaLeafNodes.java:99`), which takes the low long of 16 bytes
   and checks it against the precision. The input of this row is a column of longs already, bounded
   by the parser. So it is a `ColumnRef` of the long lane, in the compiler's `Scaled` with the type,
   and has no check.
6. **The library**: no decimal and no class for the pair of a number and its scale.
7. **The arithmetic was tried in Python**, for `DECIMAL(18,18)`, `(18,0)`, `(12,2)` and `(18,9)`,
   150,000 texts each, half of them with bytes changed, as many with zeros in front, and as many
   again that are rounded, often at the middle or one unit beside it: 0 differences. Rounding past
   `2^53` and a bound tested before the rounding were planted, and found. With the bound taken out,
   the check that a product is below `10^18` fails (`results/VARKA-900-number-text-check.txt`).

8. **What Spark writes.** Under ANSI a decimal is written in plain digits. Without ANSI it is
   `BigDecimal.toString` (`Cast.scala:1362`, `ToStringBase.scala:374-378`), which has an exponent
   for a number below `10^-6`: `1E-8`, and `0E-8` for a zero of scale 8. Those texts are odd. From
   the Javadoc, and to be seen once in a test.

## 3. The design

### 3.1 What is accepted

A sign or none, one or more digits with at most one point anywhere among them or beside them, in at
most 24 bytes, whose digits without the point are a number below `10^18`: `75`, `-75.25`, `+7`,
`.5`, `5.`. **Zeros in front do not count**, as in row 901: each `DECIMAL(18,18)` that Spark writes
has 19 digits, as `0.123456789012345678`. Then, for the type: a number that fits **after** the
digits behind the `s`-th are rounded away, half up. A text that is rounded must have `u + 5 *
10^(k-1) < 2^53` (3.2), which is so for up to 15 digits. No exponent and no spaces.

`PLAN.md` 3.4 counts the digits before the point without zeros in front. The bound of 3.2 gives the
same without counting.

### 3.2 The calculation

Steps 1, 3, 4 and 5 are row 901's. Between 1 and 2 comes the point:

1. **Find it.** `x = w ^ "........"`, and a byte of `x` that is 0 is the point. The exact test,
   `~(((x & 0x7F..) + 0x7F..) | x) & 0x80..`, sets a high bit there and nowhere else, with no carry
   between bytes.
2. **A mask of the bytes before it**: for the lowest such bit `b`, `(b >>> 7) - 1`. With no point in
   the word this is all ones, and no branch is needed. In the words after the one with the point it
   is 0.
3. **Close the gap**: bytes before the point stay, and those after it move down by one,
   `(w & m) | ((w >>> 8 | next << 56) & ~m)`.
4. **The scale** of the text is `f = n - 1 - q`, where `q` is the count of bytes before the point:
   the bits set in the masks, by 8. Without a point `f` is 0. The length goes down by one.

A second point is a byte that is no digit, and row 901's test reports it. What is left is the whole
number `u`, below `10^18`.

**Rounding, where `f > s`.** With `k = f - s` the value is `floor((u + 5 * 10^(k-1)) / 10^k)`, and
then it must be below `10^p`: `99.995` as `DECIMAL(4, 2)` is 100 and does not fit. Under `2^53` this
is **one division of doubles, cut to a whole number**, and exact: both operands are exact, and a
quotient that is no whole number lies at least `1 / 10^k` below the next one, which is more than
half a step of a double there. From `2^53` on the row is odd, so `k` is at most 16. So for these
rows too there is a bound on `u` that the type and `f` fix, `2^53 - 5 * 10^(k-1)`, and it is 0 where
`k` is over 16. The step is left out of a block where no row has `f > s`.

**Where `f <= s`, the bound comes before the product.** The row is taken if `u < 10^(p - s + f)`.
The power comes from a table by `f`, whose entries the type fixes. Then `u * 10^(s - f)` is below
`10^p`, which is at most `10^18`, and cannot overflow. In a row that is not taken the product may
wrap, and nobody reads it.

**Two tables of 32 longs**, by the row's `f`. The first has the bound, `10^(p - s + f)` up to `f =
s` and the bound of the rounding behind it. The second has the factor, `10^(s - f)` and then the
divisor `10^k`, whose half is what the rounding adds. Since zeros in front are not counted, `f` goes
up to 23: a point and 23 digits. **The index is `f & 31`**, so a lane whose text was refused, with
any `f`, reads inside the table too. The entries from 24 on, and those with `k` over 16, have the
bound 0 and the factor 1: no `u` is below 0, so such a row is odd. A zero with 23 places as
`DECIMAL(10, 2)` is one, and Spark's function gives its 0. Most columns have one scale (`CAST(m AS
STRING)` writes all `s` digits), so there are two forms:

- `GATHER`: both by a gather, or by two loads a lane where the gather does not pay;
  `CG/varka/VarkaTableLookup.java` has the rule for that, from measurements;
- `ONE_SCALE`: when all accepted rows of a block have the same `f`, which one compare of the block
  tells, both are constants.

`ONE_SCALE` needs `GATHER` beside it for other blocks. It is built if section 6 says so.

### 3.3 The library

In `VNumbers`, in the shape of row 901:

```java
/** The digits of a decimal text as a whole number, sign included, or REPORTED. */
public static LongVector parseUnscaled(LongVector word0, LongVector word1, LongVector word2,
    LongVector length)
/** The digits after the point of the same text; any value where the text is reported. */
public static LongVector parseScale(LongVector word0, LongVector word1, LongVector word2,
    LongVector length)
/** The text as a DECIMAL(precision, scale): its unscaled long, rounded half up, or REPORTED where
    it does not fit, or would be rounded from 2^53 or more. */
public static LongVector parseDecimal(LongVector word0, LongVector word1, LongVector word2,
    LongVector length, int precision, int scale)
```

A Java method returns one vector, so the pair is two methods, and C2 finds the common part when both
are inlined into one loop. `parseDecimal` does all of it in one. **The contract**: `new
BigDecimal(text)`, its `unscaledValue()` and `scale()`. `parseDecimal` gives `setScale(scale,
HALF_UP).unscaledValue()` for each text that it takes.

**Zeros at the end count as digits**: `1.50` at scale 1 goes through the rounding, and gives 1.5.

### 3.4 Varka

`CG/varka/DecimalTextLanes.java`, for the new target `DECIMAL`; `VarkaTextCast` carries `p` and `s`.
The result is `TEXT_LONG`. The patch calls `Decimal.fromString` and then `changePrecision`, and
writes the unscaled long. Casts to more than 18 digits are declined at planning, with "a text gives
a decimal of at most 18 digits". The family stays `TEXT_CAST`.

### 3.5 What is deliberately unchanged

Decimals of 19 digits and more. Rounding of more than 15 digits, which stays odd.
`spark.sql.legacy.allowNegativeScaleOfDecimal`: a type with a negative scale declines. `to_number`
(908).

### 3.6 Registered op counts

No emitted node is new. A cast that feeds decimal arithmetic saves that kernel the check of a
`DecimalColumn`.

## 4. Files

| file | what | part |
|---|---|---|
| library: `LN/DecimalText.java`, `LN/VNumbers.java`, `README.md`, `CHANGELOG.md`; `DecimalTextTest`, faults, `dev/mutants.txt`; `src/jmh` `ParseNumberBenchmark`, `bench/results` | 3.3 | L |
| `CG/varka/DecimalTextLanes.java`, `TextLanes.java`, `TextPatches.java`, `VarkaTextCast.java`, `CG/VarkaTextCompiler.java`, `CG/VarkaDecimalCompiler.java` | 3.4 | a |
| `sql/catalyst/src/test/java/.../codegen/varka/VarkaTextNeighboursSuite.java`, which 909b made | the target `DECIMAL` and its real texts (`VARKA-909.md` 3.2), 10 lines | a |
| `sql/varka/proofs/decimal_text.smt2` and its line in the README there | section 5 | a |
| `sql/core` tests: sections of `VarkaTextCastBenchmark`, results, the constants a width | section 6 | b |

**Lists kept by hand**: as in `VARKA-899.md` 4, with `decimal` over `STRING`.

## 5. Tests, and what each is for

In the library, against `BigDecimal`:

- **Every text of up to 6 bytes** over the digits 0, 1, 5, 9, a point, both signs and one other
  byte: 8^6 and the shorter ones, 299,592 in all. *It has every place of the point, no digit, two
  points, and a sign in the middle.*
- **Drawn texts** of 7 to 20 digits with the point at each place, across the borders of words: at
  bytes 7, 8, 15 and 16. *A byte lost between two words fails here; the same fault planted in Python
  did.*
- **`parseDecimal`** for every type up to 18 digits: the largest number that fits, one more, one to
  six digits more after the point, at the middle and one unit on each side; `0.005`, `-0.005`,
  `0.0049999`, `99.995`, `1.50` at scale 1; 15, 16 and 17 digits that are rounded; and `'18'` as
  `(18,18)`; 18 digits behind `0.` and `-0.`; each `f` from 19 to 23, with `u` of 0, 1, 15 and 16
  digits, for a scale of 0, 2, 7, 9 and 18, *which fails if a table ends at 19 or `k` of 17 is
  rounded*; `0000.0000`; two points at each pair of places, `-1.-2`, `-1-2`, `123456/7`; a byte
  `0xAE`, a point with its top bit set.
- **Planted faults**: the bound left out, `f` off by one, `k` off by one, the bound before the
  rounding, the second point taken.

In Varka:

- **`DecimalTextLanesSuite`** (a; twin at 128 bits): against `Decimal.fromString` and
  `changePrecision`, for the types of section 2 and ten drawn ones, with the share of accepted rows
  that was drawn. Both forms of 3.2, and blocks
  with one scale, two, and twenty-four; and lengths of 0, 25 and 255, whose index is cut.
- **Rows of `VarkaNumberFromTextSuite`** (a): the three modes; `'1.005'` as `DECIMAL(10, 2)`, *which
  fails if a text that is rounded is marked or made null*; both errors of item 3 whole; the trap;
  `'1e2'`, `'1d'` which is an error here and a value as a `DOUBLE`, `'1E-8'`; `'0e39'` and
  `'1e-2147483647'`, which are 0 in Spark since October 2026 and hold the patch to Spark's two
  calls; and the cast under `+`, `*` and a comparison with a decimal column, as an output, and with
  `max` and `sum` over a subquery. Each query has its Varka node and the count of batches that went
  back.
- **The proof**, `decimal_text.smt2`: for each place of the point, the closed text has the same
  digits in the same order; and with `u < 10^(p-s+f)` the product is below `10^18` for all 189 pairs
  of `p` and `s` and each `f` up to `s`; and, by `fp_round.smt2`'s way, that the quotient cut to a
  whole number is the whole quotient for each `k`. *Planted fault*: the bound with `p` in place of
  `p - s`.

## 6. The measurement

**In the library**: `ParseNumberBenchmark` with decimals of 4 to 10 digits with two after the point,
with 0 to 6 after it mixed, and of 18 digits; `new BigDecimal` over a `String`, `words`, and `lanes`
with both forms; the three widths and Arm.

**In Varka**: sections of `VarkaTextCastBenchmark` (898f), which asserts the plan of each arm; the
rules of a run are `VARKA-898.md` 6's. Arms: row path, `LANES`, `WORDS`. `v` is the cast, in
`SELECT max(v) FROM (SELECT .. AS v FROM t)`.

| section | the cast, the odd texts | odd rows |
| :--- | :--- | :--- |
| `DECIMAL(12, 2)`, all with two digits after the point | `CAST` under ANSI; `1e2` | 0, 1, 10% |
| `DECIMAL(12, 2)`, all with four digits after the point | `CAST` under ANSI; arms with the rounding and without | 0 with it, 100% without |
| the same | `TRY_CAST`; half that, half `hello` | 1, 100% |
| `DECIMAL(12, 6)`, 0 to 6 digits after the point mixed | `CAST` under ANSI | 0 |
| `DECIMAL(18, 4)`, 18 digits | `CAST` under ANSI | 0 |
| `s <> '' AND CAST(s AS DECIMAL(12, 2)) > 0` | `CAST` under ANSI; a tenth of the texts empty | 0 |

**The rules**, for each width: those of `VARKA-899.md` 6, with the first section for rule 1. And:
`ONE_SCALE` is built if it saves 0.1 of the first section in the library's run and costs at most
0.03 on the mixed one. The rounding is built if its section "is faster" than the row path and the
first section loses under 0.03 by it.

### 6.1 Predictions, registered before the run

1. At most 1.5 times row 901's kernel for the same count of words (`PLAN.md` section 4, G), with
   `ONE_SCALE`; with `GATHER` up to 1.8 times.
2. At 512 bits the query "is faster" by more than for integers, since Spark makes a string, a
   `BigDecimal` and a `Decimal` for each row.
3. The section of 18 digits gains the most: the JDK's `BigDecimal` alone takes 15 ns for a short
   text and 95 for 17 digits (FastDoubleParser's benchmark, JDK 19, Intel i7-8700B). If a run has no
   such section, this is not judged.
4. The rounding costs 1 to 3 ns a row at 512 bits, and more at 256, where a long becomes a double by
   several steps. Row 903 needs the same step.
5. At 256 bits `LANES` and `WORDS` are within 1.2 times; at 128 `WORDS` is chosen.
6. 100% odd rows do not "lose". The patch makes the same objects as the row path.

## 7. Risks

1. *The count of bits in a lane* (`BIT_COUNT`) has an instruction on the EPYC 9V45 and none on the
   EPYC 7763. There the count comes from the mask by a product: each byte of the mask gives one bit,
   and a product with `0x0101..` adds them in the top byte. The run at 256 bits has both.
2. *The library gives the scale apart.* If C2 does the common part twice, row 903 pays. The
   benchmark has a loop with both methods, and if it takes 1.2 times `parseDecimal`, the two are
   packed into one long, the scale in the low 5 bits of a second result array.
3. *Decimals as an output* go through the writer of 16 bytes that exists. If it is slow, the
   kernel's gain is hidden in the output's section, and `max` shows it.

## 8. Sequencing

L after row 901's L2; 902a after 901a and L; 902b last.

**Check again before you start:**

- `VARKA-901.md` section 9: the three forms by words, the shift, and the names in `VNumbers`;
- `Scaled` and `DecimalColumn` in `CG/VarkaDecimalCompiler.java` (:3552): milestones 10 and 11 work
  there, and item 5 of section 2 may be easier by then;
- `VARKA-896.md` section 9: the share of decimals and its bar;
- `Decimal.fromString` and `changePrecision`, by reading them again.

| part | title | lines |
| :--- | :--- | ---: |
| L | `[VECHRONO-<issue>] Read decimals of up to 18 digits from text`: both forms, the rounding, tests, faults, benchmark and results | 620 |
| 902a | `[VARKA-902] Cast text to decimals in a kernel`, branch `varka-902a-decimals`: 250 of code, 370 of tests, 60 of the proof | 680 |
| 902b | `[VARKA-902] Choose how each machine reads decimals`, branch `varka-902b-forms`: the sections, the runs, the constants, section 9 | 250 |

Commands: `build/sbt 'catalyst/testOnly *TextLanes*'`, then `build/sbt 'sql/testOnly
*VarkaNumberFromText*'`; `dev/varka_regen_generated.sh --all`.

## 9. Outcome

Not started.
