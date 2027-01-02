# VARKA-897: The load for parsers

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, vechrono at `b0df0f2` on its `main`.
Row 820's loads are not built yet: what is said of them is from `../m10/VARKA-820.md` 3.1. Nothing
was compiled or run for this plan.*

## 1. Where this came from

Row B of `PLAN.md`; the design is its 3.2, and the goal G6: one load for every parser. Row 820 reads
strings of up to 16 bytes into two words. A timestamp has 19 bytes, and 26 with six digits of a
fraction.

**Done when** `StringLoadOps` gives the third and the fourth word; the wide read with a shuffle has
been timed at three widths and is kept or dropped by the rule; and the parse of a date has a run at
256 bits.

## 2. The admission check, done

1. **The load is the larger part at 512 bits.** Of 1.925 ns a date on the EPYC 9V45, loading alone
   takes 1.351, and of 2.542 a date with a time, 1.540. On the EPYC 7763 held to 128 bits it is
   2.023 of 7.503 (`results/vechrono-parse-forms.txt`). So a cheaper load matters at 512 bits, and
   little at 128.
2. **No run at 256 bits exists.** The library says so in `bench/results/README.md`, in the section
   on parsing, and that file's head says it too. Nothing in the milestone may claim a gain there
   before it.
3. **What row 820 has**: `words(offsets, bytes, live, rows, w0, w1, lengths)` for live rows of at
   most 16 bytes, with the forms `OVERLAP`, `PADDED` and `ASSEMBLY`, and `lengths` a byte a row. Two
   things are missing for a parser:
   - *Rows of any length.* A filter or a key can ask `lengthRange` first and leave. A column to
     parse may hold one text of 300 bytes, and that row alone is odd.
   - *A length that is not cut.* 266 in one byte is 10, the length of a date.
4. **The wide read, counted for texts of 10 bytes.** At 512 bits one read of 64 bytes holds six such
   texts. Four of them, moved by one shuffle of bytes, are four pairs of words, and two such vectors
   become eight first and eight second words by two shuffles of longs. That is 2 reads and 4
   shuffles for eight texts, where the load of today makes 16 reads, 16 stores and 2 vector reads.
   At 256 bits one read holds three texts, two are used, and AVX2 has no single instruction that
   moves bytes between the halves of a register. `m5/PLAN.md` item 8 named the idea; nobody has
   timed it in Java.
5. **It reads past its texts**: 64 bytes for 40. So it may run only while 64 bytes are left before
   the last offset. The end of a batch takes the other form.

## 3. The design

### 3.1 In the library: the trial and the missing run

In `ParseForms` and `ParseBenchmark` of the benchmarks' tree, no public code:

- **The form `wide`**: for a block of 64 rows, if each `offsets[i + 1] - offsets[i]` is the same
  number and it is at most 16, the words come from item 4's shuffles; otherwise from `load`. The
  shuffle is made once a length and kept. The arithmetic after it is that of `lanes`. `wideLoads` is
  its load alone, as `loads` is for `lanes`.
- **A test of the same length is part of its time.** One vector compare over 64 differences.
- **Dates with a time** have 19 bytes, three a read. They are tried only if dates win.
- **The run at 256 bits**: all forms, on the CPUs that the library's workflow draws with AVX2 or
  with AVX-512 held to 256 bits.

### 3.2 In Varka: two more words

A new entry beside `words`, so that row 820's users do not pay for it:

```java
/**
 * The first `count` words, 1 to 4, and the length of 64 rows from row `from`, for texts of any
 * length. Bytes after the end of a text are 0. A text over 8 * count bytes has words of 0 and its
 * length; a length over 255 is given as 255. A row that is not live gets words and a length of 0.
 */
static void texts(long offsets, long bytes, long live, int from, int rows, int count,
    long words, long lengths);
```

- **A block at a time**: the words of 64 rows are 2 KB at most and stay in the nearest cache; a
  whole batch of 10,000 rows would be 320 KB.
- **The words lie one after another**: 64 first words, 64 second ones, and so on, so a parser reads
  them as vectors long after they were stored.
- **Forms**: the one that row 820 chose, made longer. In `OVERLAP` a text of 17 to 32 bytes takes
  its last word from its last 8 bytes, shifted. No read leaves `[0, last offset)`, as in row 820.
- **If the wide read wins**, it is a fourth form, `WIDE`, taken for a block whose texts have one
  length of at most 16. `words` of row 820 gets it too, and keys of `CHAR(n)` gain.

### 3.3 What is deliberately unchanged

Row 820's entries, its forms and its default. Texts over 32 bytes: no layout of this milestone is
longer. Compact strings with other encodings, and vectors with 64-bit offsets.

### 3.4 Registered op counts

None: `StringLoadOps` is plain Java and no node of the emitter.

## 4. Files

| file | what | part |
|---|---|---|
| library: `ParseForms.java`, `ParseBenchmark.java`, `ParseBenchmarkTest.java`, `bench/results` | 3.1 | L |
| `StringLoadOps.java`, beside its row 820 entries | 3.2 | a |
| `StringLoadOpsSuite`, `VarkaStringLoadBenchmark` of row 820 | sections 5, 6 | a |
| `results/vechrono-parse-forms.txt` of this folder | the new runs, copied by the same script | a |

G6 wants a test that fails for a second load. A test that reads source text cannot follow an address
from a buffer to a read. So the rule is about what one file may hold, in `CG/varka`, `EJ` and
`EJ/varka`: a file that takes the offsets of a column of text, by `getOffsetBuffer` or as a
parameter named `offsets`, **and** reads 8 bytes, by `JAVA_LONG`, `JAVA_LONG_UNALIGNED`, `getLong`
or a `ByteVector` or `LongVector` from memory, must be on a list in the test, `StringLoadOps` with
its reason beside it. In this tree no file of `CG/varka` or `EJ/varka` takes offsets. Row 820 brings
the first ones, so the list is made over what it merged. Every method that takes such an address
names it `offsets`; the Javadoc of `StringLoadOps` says so. Row 905 adds the twin for the writer.

## 5. Tests, and what each is for

- **The library's `ParseBenchmarkTest`** with `wide`: against `java.time`; blocks of one length,
  blocks with one other, lengths 0 to 16; the last text at the last byte of the array. *The last
  fails if the wide read has no bound.*
- **`StringLoadOpsSuite`**, `texts` against a loop over bytes: lengths 0 to 33, 64, 255, 256 and
  266; `count` 1 to 4; each start modulo 16; the first text at byte 0 and the last one at the
  buffer's last byte, in a segment with bounds; rows that are not live, with offsets that are equal
  and that are not; 1 to 64 rows. *266 fails if the length is cut, and a dead row with a length
  fails if `live` is not read.*
- **`one load`**: the test of G6 above. Two planted files, as text in the test: one with both halves
  of the rule is found, one with the offsets alone is not. *An entry of the list that no longer has
  both halves fails too, so the list cannot go stale.*

## 6. The measurement

**The library**: dates with no odd row and with 1%, and the same with a tenth of the texts one byte
shorter, so that no block has one length; on the EPYC 9V45 at 512 bits, the EPYC 7763 at 256 and
128, and Arm.

*The rule* (`PLAN.md` section 4, B): `wide` is built in Varka if, at 512 bits, it takes at least 0.1
off the time of `lanes`, load and arithmetic together, in two runs on different days, and if on the
texts of mixed length it costs at most 0.03. Otherwise it stays in the library's benchmarks with its
numbers, and row 820's form is the load.

**Varka**: `VarkaStringLoadBenchmark` of row 820 with sections for `texts`: lengths 10, 19 and 26,
and 8 to 26 mixed, with `count` 2, 3 and 4. Row 820's own sections run in the same file. *The rule:*
none of them "loses" against its stored run on the same CPU (`../m12/PLAN.md` 6.1).

### 6.1 Predictions, registered before the run

1. The wide read takes a third off the load at 512 bits for dates, so about 0.45 of 1.925 ns, and
   passes the rule.
2. At 256 bits it loses, and is off there.
3. At 256 bits `lanes` takes 3 to 5 ns a date on the EPYC 7763, between its time at 128 bits and
   what the EPYC 9V45 takes at 512.
4. Three words cost 1.3 to 1.5 times as much as two.
5. Row 820's entries do not move.

## 7. Risks

1. *The trial's texts are kinder than real ones.* A null row has no bytes, so a column with one null
   in 31 has almost no block of one length, and the wide read then never runs. The benchmark has
   that case too, and if `wide` wins only with no nulls, section 9 says so and the lead decides. A
   way out is known, one shuffle a pattern of nulls, and is not built.
2. *C2 gives a slow shuffle of bytes.* `rearrange` with a shuffle made once should be one
   instruction on a CPU with AVX512_VBMI. If the run is slow, look at the code C2 made before the
   verdict.
3. *Row 820 is built another way.* Then 3.2 follows its names; the two promises that a parser needs,
   any length and a length that is not cut, stay.

## 8. Sequencing

The library's part first. It needs nothing of Varka, and its run at 256 bits is wanted by row 899.

**Check again before you start:**

- that 820a is merged: `git log --oneline --grep VARKA-820`, the names and forms in `StringLoadOps`,
  its `DEFAULT_FORM`, and what it promises for bytes after the end of a text. 3.2 needs zeros;
- whether milestone 12 (row 856, `BytesCopy`) has a class that loads words as well;
- the JDK in use, and whether its Vector API has a better call for two sources of bytes;
- the library's workflow for benchmarks and the CPUs that it draws.

- **Part L**, `[VECHRONO-<issue>] Time one wide read for texts of one length`, about 250 lines, with
  the run at 256 bits. Its issue links this row's, and back.
- **Part 897a**, `[VARKA-897] Load the third and fourth word of a string`, branch
  `varka-897a-four-words`, from `master` after 820a merged, about 400 lines: 130 of code, 200 of
  tests, 70 of the benchmark. With `WIDE`, 150 more.

Command: `build/sbt 'catalyst/testOnly *StringLoadOps*'`.

## 9. Outcome

Not started.
