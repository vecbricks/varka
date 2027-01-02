# VARKA-908: `to_number` and `try_to_number`

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or run in Java for
this plan; section 2 has what was checked in Python.*

`EX` is `sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/expressions`, `UT` the folder
`util` beside it, `CG` is
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, and `LN` the folder
`src/main/java/io/github/vecbricks/vechrono/numbers` of `vecbricks/vechrono`, which row 901 makes.
*Odd*, *accepted* and *marked* are the words of `PLAN.md` and `VARKA-898.md`.

## 1. Where this came from

Row V of `PLAN.md`; its 3.4 has the idea that a format is read from the right. **The owner decided
on 2 January 2027** (`PLAN.md` 8.3) that it is built last, and is the first to be cut if time runs
short. It takes every format but `PR`. If it is cut, the row is closed with one line in section 9.

**Done when** `to_number` and `try_to_number` run in a kernel with Spark's answers and errors for a
literal format without `PR` that has at most 18 digits, at least one of them before the point, at
most 32 bytes and a sign at one end at most; the algorithm was merged in vechrono first; and the bar
that part 908a writes is met at 512 bits, or section 9 says why not.

## 2. The admission check, done

1. **One class does it in Spark**, `ToNumberParser` (`UT/ToNumberParser.scala:124`), made once from
   the format in upper case (`EX/numberFormatExpressions.scala:38-45`). Its `parse` (:407) walks
   over the text once, fills two string builders and makes a `BigDecimal`.
2. **The result is a decimal of the format**: its precision is the count of all `0` and `9`, its
   scale the count of those after the point (:262). A text that matches has no more digits than the
   format, so **the value always fits, and no bound is tested**.
3. **Nothing is rounded.** A text with more digits after the point than the format does not match.
   Row 902's rounding has no use here.
4. **No exception where the answer is null.** `try_to_number` goes through `formatMatchFailure`
   (:603), which returns null. So the patch needs no short question, as row 904's does.
   `to_number` raises `INVALID_FORMAT.MISMATCH_INPUT` in every mode, ANSI or not.
5. **Spark takes more than one thinks.** From the code, each read and none run:
   - a group of `9` may be short anywhere, not only in front: `1,25` under `9,999` is 125;
   - a group of `0` before the point must be full: `7` under `000` is refused;
   - digits may be missing after the point, and the point with them: `1.5` and `1` under `99D99`;
   - blanks between digits are skipped, and digits of other scripts are taken (`isDigit`);
   - `S` takes `+`, `-` or nothing, and `MI` takes `-` or nothing;
   - **a format may have a sign at both ends**, one `S` and one `MI`, and each minus negates: `-5-`
     under `MI999S` is 5;
   - a point may have nothing behind it: `5.` and `5` are 5 under `999.`;
   - the `$` must be there, but is not missed where the text has ended.
6. **The sign and the `$`** stand in fixed places in a good format: the sign first, last or both,
   the `$` before the digits. `checkInputDataTypes` (:264) refuses all other formats before a query
   runs. It counts `S` and `MI` apart, so `S999S` is refused and `MI999S` is not.
7. **Nobody has timed it.** Row 896 has no entry for it (`VARKA-896.md` 3.4), and no benchmark of
   Spark's has one. 908a adds the entry.
8. **The calculation was tried in Python**: 10,018 formats, 18 fixed and the rest drawn, with 200
   texts each, some changed or 256 bytes too long. 1,513 have a sign at both ends and are declined.
   The oracle is a copy of `ToNumberParser`'s steps. 0 differences in the 1,701,000 texts of the
   others. 621,283 were accepted, and Spark's steps take 830,022. Thirteen faults planted in the
   script were found (`results/VARKA-908-to-number-check.txt`).

## 3. The design

### 3.1 What is accepted

For a format with `n` digits, at most 18, whose longest text with a sign has at most 32 bytes. In
this order:

1. the sign, if the format has it in front: `-`, for `S` also `+`, or nothing;
2. the `$`, if the format has one;
3. the first group that the text has: 1 to all of its digits, or all of them for a *full group*. Any
   group may be the first one if no full group stands to its left;
4. every further group **whole**, each after its comma;
5. if the format has digits after the point: the point and **all** of those digits. Under `999.` a
   text with the point is odd;
6. the sign, if the format has it at the end.

**A full group** is Spark's rule (`formatTokens`): a run of `0` and `9` before the point, between
commas, whose **first** character is `0`. So `0999` is full, and `9000` may be short.

So `$1,250` and `$7` are accepted under `$9,999`, and `1,25` is odd. This is how a program writes an
amount, and what Spark's `format_number` gives. **Spark's own `to_char` writes blanks for the digits
that a number has not** (`ToNumberParser.scala:802`), so its texts of short numbers are odd. Who has
such a text has had the number before, so no step is spent on them. In the script three texts of
four that Spark takes are on this list, among texts that were changed on purpose; in real columns
the share is not known.

**Declined when planned**, each with its reason: a format that is no literal, or null; `PR`; more
than 18 digits; no digit before the point, as in `.99`, where nothing of 3 is left; more than 32
bytes; a sign at both ends.

### 3.2 The format as constants

Everything is counted from the **right end** of the body, which is the text without its signs. There
every point, comma and digit has one place, however many digits are in front.

| constant | for `$9,999D99S` |
| :--- | :--- |
| `valid`, a bit for each length that a body may have, without the `$` | 4, 5, 6 and 8 |
| `literal`, 1 to 4 words, the body laid to the right end | `0,000D00`, with `0` for a digit and the point itself for `D` |
| `room`, as many words: 0x76 at a digit, 0x7F at a comma or point | the test of row 904 |
| `moves`, at most 17: from which bytes, how far, to which word of digits | the digits after the point, three, one |

A move is as in `VARKA-904.md` 3.2. Eighteen digits in 32 bytes have at most 14 commas and points,
so 15 runs, and two of them may cross from one word of digits to the next: 17. The digits go to the
right end of three words, which are row 901's. The length 7 is not valid above, as a text of seven
bytes would begin with a comma.

### 3.3 The calculation

1. **The signs.** The first byte, or the byte at `length - 1`, is compared with `-`, and for `S`
   with `+`. The last byte is found by a shift of the words by the length, as row 901 does.
2. **The `$`** is compared at byte 0, or at byte 1 in a row with a sign in front.
3. **The length** of the body is the text's less what 1 and 2 found. It is tested as `valid >>>
   length & 1`, after a test that the whole length is at most 32: a long shifts by the low 6 bits.
4. **To the right end**: the words move by `8 * words - end` bytes, first by whole words and then by
   the rest, as in row 901's step 3. `end` is the length without a sign at the end.
5. **The test**: each word is compared with `literal` by `^`; what stands in front of the body
   becomes 0 by a mask; then `(x | x + room) & 0x80..` must be 0. So a digit's place has a digit, a
   comma's a comma, and no other byte is anywhere.
6. **The moves** put the digits into three words, and row 901's steps 4 and 5 make the number. The
   sign is set last.

**In passes over 64 rows**, as in `VARKA-904.md` 3.3 and for its reason: the count of words and
moves is data. A format that needs only one word of digits runs one pass of step 6.

### 3.4 The library

```java
package io.github.vecbricks.vechrono.numbers;

/** How numbers are written with groups, a currency sign and a sign: 1,250.5 or $7. */
public final class NumberLayout {
  public enum Sign { NONE, MINUS_FIRST, PLUS_OR_MINUS_FIRST, MINUS_LAST, PLUS_OR_MINUS_LAST }
  /** groups: the digits of each group from the left; full[i]: whether group i may not be short. */
  public static NumberLayout of(int[] groups, boolean[] full, int scale, boolean dollar, Sign sign);
  public int precision();
  public int words();
  /** Up to 64 texts; words[64 * k + i] is word k of text i. Writes unscaled values and returns a
      bit for each text that was taken. */
  public long parse(long[] words, long[] lengths, int rows, long[] unscaled);
  /** One text. */
  public long parse(long[] words, int length);     // VNumbers.REPORTED if it is not taken
}
```

- **The contract**: for each text that it takes, `new BigDecimal(t).unscaledValue()`, where `t` is
  the text without its commas and its `$`, with a sign at the end moved to the front.
- **It knows nothing of `9`, `S` or `D`.** Those are Spark's letters, and Varka translates them.
- `of` throws an `IllegalArgumentException` for more than 18 digits, more than 32 bytes, and no
  group.

### 3.5 Varka

`CG/varka/NumberLayout.java` is the port, over addresses. `LayoutTextLanes.java` is the `TextLanes`
of row 898 over it. `VarkaTextCast` gets the format as Spark's literal has it. The target is
`DECIMAL` of row 902, filled as `TEXT_LONG`.

- **`ToNumberLayout.java`**, new in `CG/varka`, makes the layout from the upper-case format by 3.1,
  or gives the reason to decline. Before that the compiler asks the expression's
  `checkInputDataTypes`, so it never sees a bad format.
- **The patch** calls `parse` of a `ToNumberParser`, one a task, since that class has state. It is
  made with `errorOnFail = false` for **both** functions: with `true` it would raise in the
  pre-pass, for a row that nobody may read. Null means: marked for `to_number`, null for
  `try_to_number`. The mode does not matter.
- **The layout proves itself** when the query is planned: eight texts made from it, the shortest,
  the longest, one for each sign and one for each first group up to three, go through both, and the
  two values must be equal. If one differs the function declines with "the kernel does not read this
  format as Spark does".
- The family stays `TEXT_CAST`.

### 3.6 What is deliberately unchanged

`to_char` of a number, which writes (`PLAN.md` 1.2). `PR`. Texts with short groups, blanks or a
missing point: odd, and right. Rows 901 and 902.

### 3.7 Registered op counts

No emitted node is new, and no recorded kernel moves.

## 4. Files

| file | what | part |
|---|---|---|
| library: `LN/NumberLayout.java`; `NumberLayoutTest`, the faults, `dev/mutants.txt`; `docs/USING.md`, `CHANGELOG.md`; `src/jmh` `ParseNumberBenchmark`, `bench/results` | 3.2 to 3.4 | L |
| the driver and the lists of row 896's surface; `results/text-bars.tsv` | the entry and its bar | a |
| `CG/varka/NumberLayout.java`, `LayoutTextLanes.java`, `ToNumberLayout.java`, `TextPatches.java`, `VarkaTextCast.java`; `CG/VarkaTextCompiler.java` | 3.5 | b |
| `sql/catalyst/src/test/java/.../codegen/varka/VarkaTextNeighboursSuite.java`, which 909b made | `to_number` with three formats (`VARKA-909.md` 3.2), 10 lines | b |
| `sql/varka/proofs/number_layout.smt2` and its line in the README there | section 5 | b |
| `sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka`: `LayoutTextLanesSuite`, `ToNumberLayoutSuite` | section 5 | b |
| `sql/core/src/test/java/org/apache/spark/sql/execution/VarkaToNumberSuite.java` | section 5 | b |
| `sql/core` tests: sections of `VarkaTextCastBenchmark`, results, the constants a width | section 6 | b |

**Lists kept by hand**: as in `VARKA-899.md` 4, with `to_number` and `try_to_number`; their rows in
`coverage.json`; and the tests that say that they decline: `git grep -n "to_number(" --
sql/core/src/test/java sql/catalyst/src/test/java`.

## 5. Tests, and what each is for

In the library, against the contract of 3.4:

- **Layouts drawn as in the script**, 1,000 in the normal run and more at night, 200 texts each, by
  both forms, blocks of 1 to 64, with the share of accepted texts that was drawn.
- **Every length** from 0 to 40 for ten layouts, and each plus 256. *Fails if a length is cut to its
  low 6 or 8 bits.*
- **Every byte at every place** of `$1,250.5-`. *Fails if a comma's place takes a digit.*
- **Planted faults**: the eleven of the script that are in the kernel.

In Varka:

- **`LayoutTextLanesSuite`** (b; twin at 128 bits): against `ToNumberParser`, a value or nothing;
  and by name `1,25`, `1.5`, `1`, ` 1`, `$`, `+`, `,999`, the empty text, and digits of another
  script, which are not accepted, *and the patch gives Spark's answer*.
- **`ToNumberLayoutSuite`** (b): each letter in both cases and both forms (`D` and `.`, `G` and
  `,`); formats with a full group in the middle, `9000`, `0999` and `999.`; each reason to decline,
  `MI999S` and `S999MI` among them. *Fails if the layout keeps one of two signs.*
- **`VarkaToNumberSuite`** (b): both functions as an output, in a filter, in `CASE` and under `sum`
  over a subquery, ANSI on and off; the examples of Spark's documentation and the cases of
  `StringExpressionsSuite`; `to_number` of a bad text raises Spark's error in both modes, and behind
  `CASE` in a row that is not read it does not. Each has its Varka node and the count of batches
  that went back. *The error fails if the mark is made for ANSI alone.*
- **`two tasks`** (b): eight partitions with odd texts give Spark's sum. *Fails if the parser with
  its state is shared.*
- **The proof**: for a body of `n` bytes the move and the mask leave exactly those bytes, for each
  `n` up to 32 and each count of words. *Planted fault*: the mask one byte short.

## 6. The measurement

**First, the share** (908a): `to_number(sn, 'S9,999,999,999D99')` in row 896's surface, over the
text `sn` that `format_number(m, 2)` makes, timed in its three ways. *If the text is under a fifth
of the query on both CPUs, the row ends there*, as `PLAN.md` section 4 says for V and A. Else 908a
writes the bar into `text-bars.tsv`, by row 896's rule. It runs before L, so that no kernel is
written for nothing.

**In the library**: `ParseNumberBenchmark` with `S9,999,999,999D99`, `999,999` and `000000`, beside
`parseDecimal` of the same numbers without commas; `words`, `lanes` and the contract; the three
widths and Arm.

**In Varka**: sections of `VarkaTextCastBenchmark` (898f), by the rules of `VARKA-898.md` 6. Arms:
row path, `LANES`, `WORDS`. `v` is the function, in `SELECT max(v) FROM (SELECT .. AS v FROM t)`.

| section | the function, the odd texts | odd rows |
| :--- | :--- | :--- |
| `S9,999,999,999D99` | `to_number`; `1.5`, a digit short | 0, 1, 10% |
| the same | `try_to_number`; `hello` | 100% |
| `999,999` | `to_number` | 0 |

**The rules**, for each width: those of `VARKA-899.md` 6, with the first section for rule 1 and the
bar of 908a for G3.

### 6.1 Predictions, registered before the run

1. Above half of Spark's query is the text: it goes over the characters twice and makes two
   builders, a string and a `BigDecimal` for each row.
2. In the library `lanes` takes 1.5 to 2 times `parseDecimal`'s time at 512 bits, for the passes and
   the many moves.
3. `999,999` takes under half the time of the long format.
4. At 256 bits `LANES` and `WORDS` are within 1.2 times, and at 128 `WORDS` is chosen.

## 7. Risks

1. *Spark's rules were read and not run.* The Python oracle is a copy by hand.
   `LayoutTextLanesSuite` has the real class as its oracle, and is the first test to write.
2. *Real columns may have other texts*, as `1,250` under `9,999D99`, where the point is missing.
   Short numbers from `to_char` are another case (3.1). All are odd there. Then row 898's give-up
   turns the kernel off, and the metric shows it. A second layout without the point would be a row
   of its own.
3. *Few people use the function.* That is why it is last. 908a costs 80 lines and may end it.

## 8. Sequencing

Last of the milestone's kernels, and only if time is left. 908a needs 896's surface alone. L after
901's L2 and 902's L; 908b after 902a, 904a (its passes) and L.

**Check again before you start:**

- whether time is left: this row is the first to be cut;
- `VARKA-904.md` section 9: whether the passes over 64 rows were kept;
- `VARKA-902.md` section 9: the target `DECIMAL` and its fields in `VarkaTextCast`;
- `ToNumberParser.parse`, by reading it again beside the list of item 5.

| part | title | lines |
| :--- | :--- | ---: |
| 908a | `[VARKA-908] Time how long Spark takes for to_number`, branch `varka-908a-share`: the entry, its column and the runs | 80 |
| L | `[VECHRONO-<issue>] Read numbers with commas and a currency sign`: the class, both forms, tests, faults, benchmark and results | 560 |
| 908b | `[VARKA-908] Run to_number in a kernel`, branch `varka-908b-to-number`: 300 of code, 370 of tests, 50 of the proof, 90 of the sections | 810 |

Commands: `build/sbt 'catalyst/testOnly *LayoutTextLanes* *ToNumberLayout*'`, then `build/sbt
'sql/testOnly *VarkaToNumber*'`; `dev/varka_regen_generated.sh --all`.

## 9. Outcome

Not started.
