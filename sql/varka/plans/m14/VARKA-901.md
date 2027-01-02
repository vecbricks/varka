# VARKA-901: Integers and booleans from text

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or run in Java for
this plan; section 2 has what was checked in Python.*

`CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, `U` is
`common/unsafe/src/main/java/org/apache/spark/unsafe/types/UTF8String.java`. `LN` is the new folder
`src/main/java/io/github/vecbricks/vechrono/numbers` of `vecbricks/vechrono`. *Odd*, *accepted* and
*marked* are the words of `PLAN.md` and `VARKA-898.md`.

## 1. Where this came from

Row F of `PLAN.md`: its 3.4 has the kernels and 3.5 the library's package for numbers and what that
costs the library. Rows 902, 903 and 908 use the digits of this row.

**Done when** the casts of a text to `TINYINT`, `SMALLINT`, `INT`, `BIGINT` and `BOOLEAN` run in a
kernel in the three modes with Spark's answers; the integers were merged in vechrono first, in
their own package; and row 896's bar for integers is met at 512 bits, or section 9 says why not.

## 2. The admission check, done

1. **The modes differ in more than the error.** Without ANSI, `U:2130` `toLong` allows a fraction
   and drops it: `'1.9'` is 1. Under ANSI `toLongExact` (`U:2330`) refuses it. And **`TRY_CAST` is
   the strict one here**: `canUseLegacyCastForTryCast` (`Cast.scala:2182`) lists fractions, dates
   and times, and no integers. So `TRY_CAST('1.9' AS INT)` is null, not 1.
2. **The strict function throws for each bad text**, and `TRY_CAST` catches it
   (`Cast.scala:2171`). The patch need not: `toLong(wrapper)` says false without an exception, and a
   text with a point is refused first. That is the same answer: a point is all that the two differ
   in (`allowDecimal`, `U:2134`).
3. **`toInt` is its own code**, not `toLong` and a range (`U:2231`), with the same rules.
   `toShort` and `toByte` go through `toInt`. All trim spaces and control characters, and take a
   `+`.
4. **Booleans**: `StringUtils.isTrueString` (`StringUtils.scala:103`) trims, makes lower case and
   looks in `t, true, y, yes, 1`; `isFalseString` in `f, false, n, no, 0`. So `TRUE` and `True` are
   good texts, and they are what Python and many exports write. `PLAN.md` 3.4 takes lower case
   alone; 3.3 takes all three, for one more `or`.
5. **The library has nothing for numbers**: no package, no class, no test. The experiment's
   arithmetic for two digits at a time is inside `ParseForms.epochDay`. What is new: eight digits at
   once, a sign, and texts whose length changes.
6. **`Long.parseLong` takes more than bytes.** It reads the digits of other scripts too. A text of
   such digits has bytes above 127, and the library reports it. The contract is for what is
   accepted, so that is allowed, and the README says it.
7. **The arithmetic was tried in Python**: 300,000 texts of 0 to 20 digits with and without a sign,
   and 150,000 of up to 24 bytes with zeros in front, half of them with bytes changed: 0
   differences, 201,124 and 27,701 accepted. With 19 digits taken by mistake it reported 762
   differences in 20,000 (`results/VARKA-900-number-text-check.txt`). The compare for booleans of 3.3 had 0
   differences over every text of 1 and 2 bytes and every word with one byte changed or put in.

## 3. The design

### 3.1 The digits

**Accepted**: an optional `-` or `+` and one or more digits, in at most 24 bytes, whose value is
below `10^18`. So 18 digits that count, which never overflow a long. **Zeros in front do not
count.** Integers gain little by that, but rows 902 and 903 take their digits from here, and Spark
writes each `DECIMAL(18,18)` and many small doubles with 19 digits or more.

One calculation, for three words `w0..w2` and the length `n`:

1. **The sign becomes a zero.** If the first byte is `-` or `+`, it is replaced by `'0'`. That is
   one blend and no shift, and the text is then `n` digits. A sign alone is caught by `n >= 2`.
2. **The test**, before anything moves: the bytes after the end are filled with `'0'`, and every
   byte must be a digit, by the same two operations as in row 899. The count of digits, `n` less one
   for a sign, is at least 1, and `n` is at most 24.
3. **The digits go to the right end.** They are to end at the last byte of `w2`, so they move by
   `24 - n` bytes: first by whole words, two blends, and then by the rest, a shift of each word by 0
   to 56 bits with what the word before hands over, `(w >>> 1) >>> (63 - b)`. Zeros come in from the
   left, and a zero byte is the digit 0 after `'0'` is taken off.
4. **Eight digits at once**: pairs, fours, eight. Three products, each below `2^32`.
5. **The sum** `(h * 10^8 + m) * 10^8 + l`. The second product is made from two halves, since AVX2
   has no product of 64-bit lanes. **The text is taken only if `h < 100`**: then the value is below
   `10^18`, and otherwise it is not. With one or two words the test is not needed. The sign is put
   on last.

*Why not read the text from its end, so that no shift is needed?* The load would differ from the one
that every other parser uses, and G6 wants one. The first texts of a buffer have no 24 bytes before
them either.

**Fewer words where the block allows it.** A block whose longest text has at most 8 bytes needs one
word and no step 3 between words; at most 16, two. The form is chosen by block from the longest
length, by `words(int longest)` of row 900, or this row makes that change if it is first. Row 896's
`sl` has up to 10 bytes, so two.

### 3.2 The library: the package `numbers`

```java
package io.github.vecbricks.vechrono.numbers;

/** Numbers from text, several at a time. Nothing here is about time. */
public final class VNumbers {
  public static final long REPORTED = Long.MIN_VALUE;
  public static LongVector parseLong(LongVector word0, LongVector length)
  public static LongVector parseLong(LongVector word0, LongVector word1, LongVector length)
  public static LongVector parseLong(
      LongVector word0, LongVector word1, LongVector word2, LongVector length)
  public static long parseLong(long word0, long word1, long word2, int length)
  /** Over arrays; returns the count of reported rows. */
  public static int parseLongs(
      byte[] bytes, int[] offsets, int rows, long[] values, long[] parsed)
}
```

- **The contract**: for each text that it takes, the value of `Long.parseLong`.
- **It uses nothing of the package for dates**, and the other way round. Both need row 899's load
  over arrays. That one is not public, so `numbers` cannot see it, and has a copy of its own, about
  30 lines, with a test that both give the same words. *Why not make the first one public?* It would
  be an interface to keep for ever.
- **The README's first lines** say that the package is there, why, and that it can stand alone. The
  owner decided the place on 1 January 2027.

### 3.3 Varka

**Integers.** `CG/varka/LongTextLanes.java`, for the targets `LONG`, `INT`, `SHORT` and `BYTE`. The
parser always makes a long. For a smaller type a row out of its range is not accepted, by one
compare. It is then odd, and Spark's function says null or raises. `BIGINT` is `TEXT_LONG`, the
other three `TEXT_INT`; a `NarrowLane` above the input, which exists, makes the small types.

**The patch** has one method a width, with a flag `strict` for ANSI and `TRY_CAST` (items 1 and 2).
`VarkaTextCast.ansi` of row 898 is one bit too few: it says who marks. The record gets `strict`
beside it, and the key has both.

**Booleans**, in Varka alone, since the JDK has no such function. `CG/varka/BooleanTextLanes.java`,
one word a text:

- *Letters*: `word | 0x20 a byte` and the length in the top byte give one long. It is compared with
  eight constants, `t`, `true`, `y`, `yes` and `f`, `false`, `n`, `no`, each with its blanks and its
  length. **`length <= 5` is a test of its own**, on the whole lane. The top byte holds only the low
  eight bits of a length, and 260 has those of 4. The load of row 897 gives no such length, since it
  stops at 255, so this is a second guard: the key must be right whatever the load becomes. The `or`
  turns an upper case letter into a lower case one. Only the two forms of a letter give that letter,
  so nothing else passes.
- *Digits*: `1` and `0` are compared **before** the `or`: the raw word with `0x31` or `0x30`, its
  other bytes 0, and the whole length with 1. After it the control byte 17 would be a
  `1`, and for Spark such a text is empty once trimmed.
- The result is two masks, true and false. Accepted is either. Both go to the block's word of bits,
  so `TEXT_BOOLEAN` needs no store of lanes.

### 3.4 What is deliberately unchanged

Spark's functions. Texts of 19 digits: odd, though most fit a long. Hexadecimal, binary and
exponents, which Spark's casts refuse. `to_number` (908). `BOOLEAN` from numbers, which is an older
kernel.

### 3.5 Registered op counts

No emitted node is new.

## 4. Files

| file | what | part |
|---|---|---|
| library: `LN/VNumbers.java`, `LN/LongText.java`, `LN/Words.java`, `LN/package-info.java`; `README.md`, `docs/USING.md`, `llms.txt`, `PLAN.md`, `CHANGELOG.md` | 3.2 | L1 |
| library: tests `LongTextTest`, `NumbersStandAloneTest`; the faults, `dev/mutants.txt`, `dev/jar-check.sh` | section 5 | L1, L2 |
| library: `src/jmh` `ParseNumberBenchmark`, `bench/results` | section 6 | L2 |
| `CG/varka/LongTextLanes.java`, `TextLanes.java`, `TextPatches.java`, `VarkaTextCast.java`, `CG/VarkaTextCompiler.java` | 3.3 | a |
| `CG/varka/BooleanTextLanes.java` and the same three | 3.3 | b |
| `sql/catalyst/src/test/java/.../codegen/varka/VarkaTextNeighboursSuite.java`, which 909b made | the five types in a, `BOOLEAN` in b (`VARKA-909.md` 3.2), 10 lines each | a, b |
| `sql/varka/proofs/digits_text.smt2` and its line in the README there | section 5 | a |
| `sql/core` tests: sections of `VarkaTextCastBenchmark`, results, the constants a width | section 6 | c |

**Lists kept by hand**: as in `VARKA-899.md` 4, with the names of the five types over `STRING`. Two
tests read a text as a number without saying so, by coercion: `git grep -n "= '[0-9]" --
sql/core/src/test` finds filters such as `i = '1'` that fuse now.

## 5. Tests, and what each is for

In the library, against `Long.parseLong`:

- **Every text of 1 to 6 digits**, with no sign and with both; 10 million drawn of 7 to 18 digits.
- **The ends**: 18 nines, 24 zeros, `10^18` and `10^18 - 1`, both also with zeros in front up to 24
  bytes, 25 bytes, a sign alone, two signs, a sign at the end, an empty text, lengths 0 to 32 and
  266. *266 fails if a length is cut to a byte.*
- **The three forms by words agree** on every text that the shorter one may have.
- **`NumbersStandAloneTest`**: no class of `numbers` names one of the root package, or the reverse.
- **The neighbours of the digits**: the bytes `/`, `:` and `0xB0` to `0xB9` at each place.
- **Planted faults**: `h < 1000` for `h < 100`, the sign lost at each length, a shift by 64.

In Varka:

- **Bytes that look like the fill** (a): a zero byte at each end and inside, DEL at each end, digits
  of another script, each against what Spark says on that day. *Spark's rule for DEL was changed on
  5 December 2026 and changed back on the 22nd, so no expected value is written by hand.*
- **`LongTextLanesSuite`** (a; twin at 128 bits): against `toLong` and `toInt`, with the edges of
  the four types and one beside each; the share of accepted rows is the one that was drawn.
  *`'2147483648'` as `INT` fails if the range is looked at after
  the cut to 32 bits.*
- **`BooleanTextLanesSuite`** (b): **every text of 1 and 2 bytes**, all 65,792 of them, and every
  text of 3 to 5 letters made from the ten words by one changed byte, against `isTrueString` and
  `isFalseString`. Then **lengths 257 to 261, given to the parser as they are and not by the load**:
  each of the ten words, `1` and `0` too, with blanks after it up to 8 bytes and any text after
  them, and once more with zero bytes. *Byte 17 alone fails if digits are compared after the `or`;
  `'t '` fails if the length is left out; the long ones fail if its low byte alone is compared.*
  Spark trims blanks, so the long texts end in a letter.
- **`VarkaNumberFromTextSuite`** (`sql/core`; a, grows in b and in rows 902 and 903): the casts in
  the three modes, as an output, in a filter, in `CASE`, in a comparison with a number that Spark
  coerces, and with `max` over a subquery. Each has its Varka node and the count of batches that
  went back. **`'1.9'` in the three modes: an error, 1 and null.** *The null fails if `TRY_CAST`
  takes the loose function.*
- **No exception a row** (a, in `LongTextLanesSuite`): the test's own thread calls `TextPatches`
  with the flag of `TRY_CAST` for 10,000 texts `hello`, with no query around it, inside a
  `jdk.jfr.Recording` with the event `jdk.JavaExceptionThrow` on and its throttle, if the JDK has
  one, off. The recording has no `NumberFormatException` from this thread. **The same recording
  around 10,000 calls of `toLongExact` on the same thread has 10,000**, which shows that it would
  see them. *Fails if the patch calls the exact function.*
- **The proof**, `digits_text.smt2`: eight digits give their number, for all `10^8`; and for each
  length from 1 to 24 the move to the right end keeps every byte in its order. *Planted fault*: one
  shift of step 3 off by 8.

## 6. The measurement

**In the library**: `ParseNumberBenchmark`, `Long.parseLong` over a `String`, `words` and `lanes`,
for texts of 1 to 9 digits, of 15 and of 18, with one, two and three words, at the three widths and
on Arm. **`words` has to be the best plain form that is known**, as it is what `lanes` must beat. So
L1 times three: steps 3 to 5 as they stand; eight digits by one product with 10 and then two that do
not wait for each other (FastDoubleParser, `FastDoubleSwar.java:291-297`, MIT; the method alone);
and no shift at all, the first `n mod 8` digits one by one and then eights. The fastest is `words`.

**In Varka**: sections of `VarkaTextCastBenchmark` (898f), which asserts the plan of each arm; the
rules of a run are `VARKA-898.md` 6's. Arms: row path, `LANES`, `WORDS`. `v` is the cast, in
`SELECT max(v) FROM (SELECT .. AS v FROM t)`.

| section | the cast, the odd texts | odd rows |
| :--- | :--- | :--- |
| `BIGINT`, a sign and 1 to 9 digits | `CAST` under ANSI; a space in front, `' 42'` | 0, 1, 10% |
| the same | `TRY_CAST`; half that, half `hello` | 1, 100% |
| `BIGINT`, 18 digits | `CAST` under ANSI | 0 |
| `INT`, 1 to 9 digits | `CAST` under ANSI | 0 |
| `BOOLEAN`, `true` and `false` mixed, as `count_if(v)` over the subquery | `CAST` under ANSI; `' true'` | 0, 1% |
| `s <> '' AND CAST(s AS BIGINT) > k` | `CAST` under ANSI; a tenth of the texts empty | 0 |

**The rules**, for each width: those of `VARKA-899.md` 6, with the first section for rule 1. For
booleans rule 2 alone: there is one form.

### 6.1 Predictions, registered before the run

1. At 512 bits `LANES` wins over `WORDS` by at least 2 times with two words, and the query "is
   faster" than the row path.
2. At 256 bits there is no clear winner (within 1.1 times), since each shift by lanes and each
   product costs more there.
3. At 128 bits `WORDS` is chosen, on x86 too: step 3 has five shifts a word.
4. Three words cost 1.3 to 1.6 times as much as two.
5. Booleans are the cheapest kernel of the milestone, under 1.5 ns with the load at 512 bits, and
   the query gains least, since Spark's lookup is cheap too.
6. 100% odd rows under `TRY_CAST` are *faster* than the row path, since no exception is made.

## 7. Risks

1. *The query's share is small.* Row 896 predicts near a third for integers, the lowest of all. Its
   stop, a fifth, may end the integers here. Then the library's part stays, since decimals and
   doubles need its digits, and 901a is not built.
2. *Coercion brings the cast where nobody wrote it*: `s = 1` is `CAST(s AS BIGINT) = 1` under ANSI.
   Queries fuse that did not. The coverage rows say so.
3. *Strings of digits with one length* gain from a fixed shift. If the data of row 896 is like that,
   a section of its own may ask for it. It is not built first.

## 8. Sequencing

L1 and L2 need row 899's L1 for the habit and nothing of Varka. 901a waits for L2 and for the
verdict of 898f; 901b for 901a; 901c last.

**Check again before you start:**

- `VARKA-898.md` section 9 and the record `VarkaTextCast` as merged;
- `VARKA-896.md` section 9: the share of integers and its bar;
- `VARKA-897.md` and the load: `words` and `lengths` as 3.1 takes them;
- `toLong`, `toInt`, `isTrueString` and the list in `canUseLegacyCastForTryCast`, by reading them
  again;
- whether the library has taken a number parser from elsewhere, or moved `numbers`.

| part | title | lines |
| :--- | :--- | ---: |
| L1 | `[VECHRONO-<issue>] Read whole numbers from text, one at a time`: the package, its texts, the plain form, the arrays, tests, faults | 520 |
| L2 | `[VECHRONO-<issue>] Read eight whole numbers at once`: three forms by words, mutants, benchmark and results | 400 |
| 901a | `[VARKA-901] Cast text to whole numbers in a kernel`, branch `varka-901a-integers`: 250 of code, 410 of tests, 50 of the proof | 710 |
| 901b | `[VARKA-901] Cast text to booleans in a kernel`, branch `varka-901b-booleans`: 120 of code, 210 of tests | 330 |
| 901c | `[VARKA-901] Choose how each machine reads whole numbers`, branch `varka-901c-forms`: the sections, the runs, the constants, section 9 | 250 |

Commands: `build/sbt 'catalyst/testOnly *TextLanes*'`, then `build/sbt 'sql/testOnly
*VarkaNumberFromText*'`; `dev/varka_regen_generated.sh --all`.

## 9. Outcome

Not started.
