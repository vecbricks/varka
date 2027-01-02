# VARKA-811: The form of the long range pass by width

## 1. Where this came from

Row 811 (`rows/811.md`), filed by `VARKA-683.md` 11 as its section 7.1 orders when prediction 7
holds. On the EPYC 7763, two pairs of accumulators cost 0.57 times the pass at 256 bits and 0.56
times at 128, and with one row in ten null the pass loses to a scalar loop, by 1.4 times at 256
bits and 2.5 times at 128. This step builds the candidate forms; the default does not change. The
next step runs the benchmark on the 7763 and chooses.

## 2. The admission check, done

The record is `VarkaLongRangeBenchmark-jdk25-runner-epyc7763-results.txt` (256 bits) and
`...-128bit-results.txt`, read as one over the rate, in nanoseconds a row:

| column | arm | 256 bits | 128 bits |
| :--- | :--- | ---: | ---: |
| no nulls | the scalar loop | 0.62 | 0.62 |
| | the pass (one pair) | 0.35 | 0.70 |
| | two pairs | 0.20 | 0.39 |
| one row in ten null | the scalar loop | 1.20 | 1.20 |
| | a mask | 1.65 | 31.4 |
| | no mask | 1.49 | 2.97 |

The figures with nulls time one bitmap of 4096 rows again and again, which a branch predictor can
learn: `m8/VARKA-359.md` 11.1 point 4 found such a loop at 1.4 ns a row there and 5.9 past L2. So
the scalar loop's 1.20 may flatter it, and section 6 times it on columns that do not repeat.

So a form that beats the default exists for a column with no nulls, and none yet for one with
nulls. A lane group with nulls costs about the same time at both widths (1.49 ns a row over four
lanes, 2.97 over two), and so does a group without them (0.35 over four, 0.70 over two): the
extra cost of nulls is paid per group and not per row.

**Sheet refresh.** `LongRangeOps` is as #2334 merged it, and it has no caller on master yet, so
the anchors hold.

## 3. The design

### 3.1 The forms

`LongRangeOps` has two enums and one entry that takes both, `dense` for a null count of 0 and
`nulls` otherwise. The short entry runs `DEFAULT_DENSE` and `DEFAULT_NULLS`, which are the forms
it ran before: one pair, and the mask or no mask by `noMask`.

| form | what it does |
| :--- | :--- |
| `Dense.SCALAR` | one row at a time |
| `Dense.ONE_PAIR` | the loop as it was |
| `Dense.TWO_PAIRS` | two vectors a step, each with its own accumulators; the rest scalar |
| `Nulls.SCALAR` | one row at a time |
| `Nulls.MASK`, `Nulls.NO_MASK` | the two loops as they were |
| `Nulls.TWO_PAIRS` | `NO_MASK` with two vectors a step |
| `Nulls.WORDS` | the bitmap 64 rows at a time |

`Nulls.WORDS` takes a stretch of words of one kind to the loop for that kind: all rows live go
through the dense loop, all null are passed over, mixed ones are blended with no mask from the
word in hand, one load for 64 rows where `NO_MASK` reads bytes for each lane group. Each loop is
a method of its own, so a kind that seldom runs leaves no call that holds a vector in a loop that
runs often. `VARKA-683.md` 10 forbids reading the bitmap as 64-bit words, since Arrow promises no
padding; this form reads a word only where all its 64 rows are rows of the column, so its 8 bytes
lie inside the bitmap.

### 3.2 What was taken from `vechrono`, and what differs

Read from `vechrono`'s `Rows.range`, and its newer `rangeOfAll` and `rangeOfValid`.

* **Taken.** A method for each loop, which ends in scalars; a whole bitmap word in hand; no mask
  at any width, which here is a candidate and not the rule.
* **The bit spread differs.** `vechrono` shifts each lane's bit to the sign (`LSHL`, then
  `ASHR 63`) and blends with AND, ANDNOT and OR. AVX2 has no 64-bit arithmetic right shift, so
  the pass keeps its shift right, AND 1, add -1 and its XOR blend.
* **The bitmap differs.** There it is a `long[]`; here it is Arrow's bytes with no padding.
* **The fold differs.** There the accumulators go to arrays; here to `lane(j)`, which
  `VARKA-683.md` found lowered.

### 3.3 What is deliberately unchanged

The default forms; the three loops already there; `IntRangeOps`; callers (row 682).

### 3.4 Why the pass loses with nulls: a hypothesis, not a finding

The cost of nulls is paid per group (section 2) and the loop's vector operations are few and off
the carried chain, so the suspect is the scalar work per group in `groupBits`: a loop over the
spanned bytes, each with a bounds check, inside the vector loop, which C2 may neither unroll away
nor hoist. What the assembly of `nullsNoMask`'s main loop would show, if so: a backward jump
inside the loop body around a byte load (`movzbl` or `movsbq`), with compare and branch pairs,
between the data load and the broadcast of the bits. What would refute it: one straight body with
one byte load and no inner jump. Then look for vectors spilled or reloaded each iteration
(`vmovdqu` to or from `(%rsp)`, the constants rebroadcast from memory), and, in `nullsMasked`,
for the `pdep` sequence that makes a mask of a word. `Nulls.WORDS` against `NO_MASK` on the
one-in-ten column is the same question asked by timing.

To print it, on the laptop, which has `~/hsdis` (`dev/varka_hsdis_build.sh`), with the runner's
instruction set; `MaxVectorSize=16` for 128 bits. Not run by the builder.

    CP=$(build/sbt 'export catalyst/Test/fullClasspath' | grep '\.jar' | tail -1)
    P=org.apache.spark.sql.catalyst.expressions.codegen.varka
    LD_LIBRARY_PATH=$HOME/hsdis java --add-modules jdk.incubator.vector \
      -XX:UseAVX=2 -XX:MaxVectorSize=32 -XX:+UnlockDiagnosticVMOptions \
      "-XX:CompileCommand=dontinline,$P.LongRangeOps::nulls*" \
      "-XX:CompileCommand=print,$P.LongRangeOps::nulls*" \
      -cp "$CP" $P.VarkaLongRangeBenchmark > range-asm.txt 2>&1

`dontinline` keeps each loop its own compile unit. Read the last `C2-compiled` body of each
method. No workflow step prints assembly of a benchmark, so this is not a CI command.

## 4. Files

| file | what |
|---|---|
| `LongRangeOps.java` | the forms and the entry that names them |
| `VarkaLongRangeBenchmark.java` | an arm for each form; tables that walk 64 columns |
| `VarkaLongRangeOpsSuite.java` | every form against the scalar loop |
| `VarkaLongRangeNarrowOpsSuite.java` | the same at 128 bits |
| `VarkaLongRangeAllocationSuite.java` | every form, and a column of whole words |

## 5. Tests, and what each is for

* The ops suite: every entry at lengths 0 to 25 and around 32, 64, 128, 192, 256 and 4096, on
  random values; both ends of a long, live and under nulls; no live row. A column of whole words
  (two live, one null, one mixed) reaches the word form's three branches.
* Widths: the suite runs at the host's (256 on the 7763, 512 on an AVX-512 host or the laptop),
  the narrow subclass at 128; the option matrix's `isa` platforms force 256 and 128. No CI
  runner is sure to run 512.
* The allocation suites, two and four lanes: every form, each settling within the warm-up's
  allowance. `MASK` is left out at two lanes, by `noMask`, where it is the Java fallback.

## 6. The measurement

`VarkaLongRangeBenchmark`, dispatched as its class comment says, on the 7763 at both widths. The
arms of `two pairs of accumulators` now run the engine's loop, and the label lost "(this
benchmark's loop)". Four tables:

* no nulls, one column;
* `one row in ten null, 4096 rows a call`: the committed column, value for value, the same one
  every call. It keeps its name so that the old files compare, a note above it says that it
  repeats, and it decides nothing;
* one in ten and one in a thousand, `64 columns in turn`: each call takes the next of 64 columns
  with their bitmaps, 2 MB of data, past L2 and inside L3.

The no-null table stays on one 32 KB column in cache, so the larger data moves only the walked
tables out of L2: their figures hold a memory cost and compare only within their own table.

### 6.1 Predictions, registered before the run

Registered again on 26 December 2026 for the walked tables, which the review of the first commit
asked for. Nothing had run. In nanoseconds a row at 256 and then 128 bits.

1. No nulls reproduces the record within 15%: one pair 0.35 and 0.70, two pairs 0.20 and 0.39.
   `Dense.SCALAR` is 0.55 to 0.75 at both. Two pairs is the fastest at both.
2. The repeated table reproduces the record within 15%: `NO_MASK` 1.49 and 2.97, `MASK` 1.65 and
   31.4; `Nulls.SCALAR` 1.0 to 1.4 at both.
3. Walked, one in ten: `Nulls.SCALAR` is 1.6 to 2.8, at least 1.3 times its repeated figure, the
   branch now missing on about one row in ten. `NO_MASK` and `MASK` are 1.0 to 1.2 times their
   repeated figures, having no branch on a row's validity.
4. Walked, one in ten: `TWO_PAIRS` is 0.85 to 1.1 times `NO_MASK`, since the carried chain is not
   what costs.
5. Walked, one in ten: `WORDS` is 0.5 to 0.85 times `NO_MASK`. It is faster than the scalar form
   at 256 bits, and within 0.7 to 1.4 times of it at 128. Nearly every word there is mixed (0.9
   to the 64th is 0.1%), so its all-live loop barely runs and its all-null one does not.
6. Walked, one in a thousand: `WORDS` is 0.3 to 0.7 at 256 bits and 0.6 to 1.1 at 128, about 94%
   of the words being all live. `Nulls.SCALAR` is 1.0 to 1.5, and `NO_MASK` and `MASK` (256) are
   within 10% of their walked one-in-ten figures.
7. No arm allocates more than 4096 bytes a call, `MASK` at 128 bits aside.
8. The ops suites take under 2 s of test time each, the allocation suites under 3 s.

### 6.2 How the default is chosen

For each width, 128 and 256, and each kind of column, the fastest arm that the suites hold, from
the 7763. With nulls only the walked tables decide: the one-in-ten one chooses, and an arm that
is more than 1.1 times slower than the present default on the one-in-a-thousand one is refused.
The default moves only for a gain of more than 5%, and a gain under 15% needs a second run that
agrees. If the scalar form is fastest, it is the default at that width. 512 bits takes the
256-bit choice unless a run on the laptop says otherwise. A host that is not x86 keeps its default
until measured.

## 7. Risks

1. A form that is not lowered gives right answers and is slow: the allocation suites.
2. `WORDS` reads past the bitmap: the sanitizer run over the ops suite, and the tail by bytes.
3. Six forms are kept for one winner a width: the next step decides which stay.

## 8. Sequencing

One commit here: the forms, the arms, the tests and this plan. Then the runs, the choice of
default and section 9.

## 9. Outcome

*The forms merged as #2380. The choice below is built on `varka-811b-range-form`.*

### 9.1 The runs

On an EPYC 7763, two runs a width, nanoseconds a row (one over the rate), first run and second.
The files, in `sql/catalyst/benchmarks/`, are `VarkaLongRangeBenchmark-jdk25-runner-epyc7763-811`
and `-811-2` for 256 bits and `...-128bit-811` and `-128bit-811-2` for 128. The files with no tag
are the run of 24 December, of the older code.

| column | arm | 256 bits | 128 bits |
| :--- | :--- | ---: | ---: |
| no nulls | the scalar loop | 0.62, 0.62 | 0.62, 0.62 |
| | the pass as called | 0.40, 0.40 | 0.77, 0.78 |
| | one pair | 0.31, 0.36 | 0.62, 0.77 |
| | **two pairs** | 0.22, 0.21 | 0.40, 0.41 |
| one in ten null, 64 columns | the scalar loop | 2.11, 2.11 | 2.11, 2.11 |
| | a mask | 1.03, 1.04 | 30.4 |
| | no mask | 1.00, 1.00 | 2.05, 2.06 |
| | two pairs, no mask | 1.23, 1.23 | 2.45, 2.46 |
| | **by words** | 0.41, 0.41 | 0.87, 0.89 |
| one in a thousand null, 64 columns | a mask | 1.03, 1.03 | 29.6 |
| | no mask | 0.99, 0.99 | 2.05, 2.05 |
| | **by words** | 0.37, 0.36 | 0.68, 0.68 |

### 9.2 The choice

By the rule of 6.2. Every gain is over 15%, and both runs of each width agree.

| | 128 bits | 256 bits | 512 bits | not x86 |
| :--- | :--- | :--- | :--- | :--- |
| no nulls | two pairs, 1.5 to 1.9 times | two pairs, 1.4 to 1.7 times | one pair, kept | one pair, kept |
| nulls | by words, 2.3 times | by words, 2.5 times | by words, carried over | no mask, kept |
| under 64 rows | today's loops | today's loops | today's loops | today's loops |

The gains are over the default form by name, with nulls on the one-in-ten table. On the
one-in-a-thousand table the form by words gains 3.0 times at 128 bits and 2.8 at 256.

* **512 bits with no nulls keeps one pair**, against the letter of 6.2, which carries the 256-bit
  choice over unless a laptop run says otherwise. One did: the two forms tied at 4096 rows and two
  pairs lost at 15 to 100. AVX-512 has an instruction for a long `min`, so the carried chain that
  two pairs break is shorter there.
* **512 bits with nulls takes the words.** What they remove, the bitmap read for each lane group,
  is the same work at any lane count, and the laptop agreed, by 1.8 to 3.9 times at 4096 rows. No
  512-bit runner has timed it.
* **A short column.** The measured forms ended in a scalar loop of up to 63 rows by words. On the
  laptop at 256 bits that lost to the mask at 100 and 127 rows. So the rows after the last whole
  word now go through the lane group's loop, which is today's form for the width. At 4096 rows, a
  whole count of words, that loop does not run. The loops by words, and the loop of two pairs
  that a column with no nulls takes at 128 and 256 bits, changed how they address memory after the
  runs of 9.1 (9.7), and no runner has timed them since. Under 64 rows a column with nulls
  runs that loop alone, and one with no nulls runs one pair.
* **Other layouts of nulls.** No runner has timed them. The form by words has no branch on a row,
  so every other row null is the one-in-ten case again: all words mixed. Its own worst case is a
  word unlike the one before it, a call and a fold for each 64 rows. On the laptop that case, half
  the rows null, one in a hundred null or live and runs of 500 rows all took 0.2 to 0.6 times the
  mask's time at 256 bits once warm. In a fresh JVM the runs of 500 read about as slow as the mask
  until C2 had compiled the method that walks the words. The benchmark now has a table for each.

The laptop readings are exploration, taken beside other loads. Three choices rest on them and on
no runner: one pair at 512 bits, the lane group's loop for the rows after the last whole word, and
one pair for a column of under 64 rows with no nulls.
No form is removed: the long entry still runs each by name.

### 9.3 Why the pass lost, from the machine code

Read on the laptop with `UseAVX=2`, from the C2 compile of each loop, at `MaxVectorSize` 32 and 16.

**The hypothesis of 3.4 holds.** In the pass as first measured, `nullsNoMask`'s loop has 84
instructions for one lane group, at either width. `groupBits` is inside it as a loop nest of its
own that C2 does not unroll: it clamps the count to 1000 (`cmpl $0x3e8`), then for each byte
checks the bound, loads (`movzbq`), shifts, ors and jumps back, though there are only one or two
bytes. That is paid for four rows at 256 bits and for two at 128, so the cost is per group.
`mixedWords`' loop has 26 instructions for a lane group: one shift of the word (`shrxq`) stands
for all of it. Neither loop keeps its accumulators on the stack.

**The loss at 256 bits had shrunk before this choice.** Row 683's later fix reads through one
constant segment, which took the segment's checks out of the loop, and no mask fell from 1.49 to
1.00. The scalar loop's 1.20 was also flattered by a bitmap that repeats, as section 2 feared: it
is 2.11 over 64 columns.

**With no nulls the pass is a chain of latency.** AVX2 has no long `min`, so each is a compare and
a blend that wait for the one before.

**The pass as called read slower than one pair by name, and it is the same loop.** C2 inlines the
loop into each arm's caller and compiles it anew. It unrolls it eight times, and the register
allocator then spills differently in each copy: from 0 to 11 stack references in the unrolled loop
at 128 bits. A spilled accumulator adds a store and a load to the chain. With the arms repeated
and reordered, either entry took either speed. The runner shows it too: at 128 bits one pair by
name read 0.62 in one run and 0.77 in the other, which is what the pass as called read in both. So
production gets one of the two at C2's chance, and the gain of two pairs is 1.4 to 1.9 times.

### 9.4 Allocation

The 80 and 40 bytes a call were real objects, at both widths: two segments and one, of 40 bytes,
mapped in the entry and passed to a loop that C2 compiled alone. A batch would have paid them. The
chosen forms now read through the constant segment as the older defaults do, and allocate nothing.
No limit was raised.

### 9.5 The predictions of 6.1

| # | measured | |
| ---: | :--- | :--- |
| 1 | within 13% of the record; two pairs the fastest at both widths | holds |
| 2 | no mask 1.0 and 2.0, a mask 1.0: the loops changed after the record; the scalar form 2.3 | wrong |
| 3 | the scalar form 2.8 to 2.9, 1.2 times its repeated figure; the others 1.0 times theirs | wrong on the scalar form |
| 4 | two pairs 1.2 times no mask at both widths | wrong |
| 5 | words 0.41 and 0.43 times no mask, 0.3 times the scalar form at 128 bits | wrong: better than predicted |
| 6 | words 0.37 and 0.68; the scalar form 2.2; the others within 10% | wrong on the scalar form |
| 7 | 80 bytes at most, a mask at 128 bits aside | holds |
| 8 | on the laptop under load the ops suites took under 1 s, the allocation suites 6 to 9 s | wrong on the second |

### 9.6 What holds the new defaults

`VarkaLongRangeOpsSuite` and its narrow subclass run the public entry beside every form against the
scalar loop; a new test puts each end of a long in every 64-row word, beside words of the other
kinds. Five faults planted one at a time (null words read as live, the word not shifted, the
second pair not folded, the rows after the last word dropped, a stretch of live words not ended by
a mixed one) each failed it at both widths. A new test of the allocation suites
holds the public entry to nothing allocated over words of each kind: one object in the loop over
live rows failed it at both widths, and the older test of those suites let it pass.

### 9.7 Left

The runs of the benchmark as it now stands, on the 7763 at both widths: the chosen loops changed
how they address memory after 9.1, and the new tables have no runner figures. Then an AVX-512
runner and the Arm one, whose cases above are kept or carried over and not measured. No sweep of
stack depths was run, which `measurements.md` asks for before a default is set at 256 bits: a
kernel there can sit 1.3 to 1.7 times its median at some depths. The gain with nulls is past that
band and the one with no nulls is inside it, resting on two JVMs whose three arms all agree. The
loop over live rows inside the form by words still has one pair, and two pairs there are not tried.

### 9.8 The 7763 at 128 bits again, and the first Arm run, 1 January 2027

Two of the runs 9.7 asks for. The files are in `sql/catalyst/benchmarks/`:
`VarkaLongRangeBenchmark-jdk25-runner-epyc7763-128bit-811-3-results.txt` (run 53116813335) and
`VarkaLongRangeBenchmark-jdk25-runner-arm-results.txt` (run 53116185664, a Neoverse N2). Nanoseconds
a row, one over the rate:

| column | arm | EPYC 7763, 128 bits | Neoverse N2 |
| :--- | :--- | ---: | ---: |
| no nulls | one pair | 0.78 | 0.30, its default |
| | two pairs | 0.40, its default | 0.22 |
| one in ten null, 64 columns | no mask | 2.05 | 1.85, its default |
| | by words | 0.73, its default | 0.84 |
| one in a thousand null, 64 columns | no mask | 2.05 | 1.86, its default |
| | by words | 0.66, its default | 0.36 |

- **At 128 bits on x86 the choice of 9.2 stands** over the loops as they are now: two pairs 1.95
  times faster, words 2.79 and 3.09 times. By words is the fastest arm in each of the new tables of
  64 columns.
- **On Arm the defaults are not the fastest forms.** Two pairs are 1.37 times faster than the
  default, and by words 2.21 and 5.14 times. 6.2 keeps a host that is not x86 as it is until it is
  measured, and asks a second run only of a gain under 15%. So by that rule Arm takes two pairs with
  no nulls and the words with nulls, from 64 rows up as on x86. At 100 rows two pairs are level
  there, and the words 1.41 times faster. 9.9 makes that change.

### 9.9 The 7763 at 256 bits again, and the Arm forms, 1 January 2027

*256 bits.* Run 53116800479, `VarkaLongRangeBenchmark-jdk25-runner-epyc7763-811-3-results.txt`, over
the loops as they are now. The choice of 9.2 stands: with no nulls two pairs run at 4705.3 million
rows a second against 3213.8 for one pair, 1.46 times; by words 2617.3 against 969.7 for no mask with
one row in ten null, 2.70 times, and 2817.8 against 966.9 with one in a thousand, 2.91 times. By words
is the fastest arm in each of the new tables of 64 columns. At 100 rows with no nulls one pair is 1.22
times faster than two; the default keeps two pairs from 64 rows, as 9.2 has it.

*Arm.* Built on `varka-670e-small-debts`. `LongRangeOps.defaultDense` and `defaultNulls` read the
host's `os.arch` and take `TWO_PAIRS` and `WORDS` on `aarch64` at two long lanes, where 9.8 measured
them on a Neoverse N2. A longer vector, as an SVE host of 256 bits has, and every other architecture
keep one pair and no mask: nothing has timed them there. Under 64 rows nothing changes. No new code
runs on Arm: both forms are those the suites hold to the scalar loop there already.

**Left:**

- Arm with the new defaults: `benchmark.yml` with `class=*.VarkaLongRangeBenchmark` and
  `runner=ubuntu-24.04-arm`. It confirms the choice where the entry itself, "LongRangeOps.leastAndGreatest",
  reads as two pairs and as the words do, and its note names `TWO_PAIRS` and `WORDS`.
- An AVX-512 run, for the one pair and the words that 512 bits has by the laptop alone.
