# VARKA-698: A two-word load and store with no mask at two long lanes

## 1. Where this came from

Row 698, by the owner's word of 28 November 2026. A wide decimal or a nanosecond timestamp is two
64-bit words, low then high, in a sixteen-byte slot. At 128 bits on x86 every pair kernel declines,
because the loops of `VarkaDecimalPairSpikeBenchmark` lose there by two orders: on the EPYC 7763,
at 4,096 rows, the sum takes 243.5 ns a row with the mask-free carry and the scalar loop 1.1
(`VarkaDecimalPairSpikeBenchmark-jdk25-runner-epyc7763-128bit-results.txt`).

The question: can such a value win at 128 bits on x86 at all, once its load and store call nothing
that C2 leaves to the Vector API's Java code? The decimal pair waits for the answer. Row 662's
two-word timestamps do not: their words lie in two buffers, so they need no `rearrange`, and its own
128-bit readings answer for them (`VARKA-662-PARTS.md` 8).

## 2. The admission check, done

Read again on 29 December 2026 in the JDK 25 sources (`6c48f4ed7`). No Java ran.

- `x86.ad`, `match_rule_supported_vector`: `VectorLoadShuffle` and `VectorRearrange` return false
  at `vlen == 2`, and so do `VectorLoadMask`, `VectorMaskCast` and `VectorStoreMask`. So at two
  long lanes the two-vector `rearrange`, every compare to a mask and every blend run in Java.
- The rule is about the lane count, not the width. **The same 128 bits as four int lanes have
  both**: `vector_rearrange_int_float` emits `vpermilps` and `VectorBlend` emits `vpblendvb`.
- `lane(k)` and `withLane(k, v)` of `Long128Vector` switch on `k` and call the `extract` and
  `insert` intrinsics with a constant: `movq` or `pextrq`, and `pinsrq`. Each goes through a general
  register. A broadcast of a loaded long is `vpbroadcastq` from memory (`ReplL_mem`).
- **Known already.** `VARKA-577.md` 10.4 and 10.5 built a remainder on lane inserts at two lanes. No
  call was left in Java, and it still took 373.3 to 375.4 ns a row on the 7763: its 200 or so calls
  boxed in the shared JVM (2,192 bytes a row). These loops have 15 to 50, so they may not.

## 3. The design

`VarkaTwoWordSpikeBenchmark`, hand-written as the two decimal spikes. No production class changes.

### 3.1 The operations

Two, both with no mask, so that only the load and the store differ between two loops:

- **ADD**, the wide sum stored: two loads, one store. The carry is row 360's `BITS` form.
- **LT**, the comparison into a selection word: two loads. The borrow of the low words goes into
  the difference of the high ones, and `x < y` is the top bit of `(xh & ~yh) | (~(xh ^ yh) & d)`.
  The group's bits are shifted into an accumulator, and an OR reduction ends each 64 rows.

### 3.2 The load and store forms

"The words' load" de-interleaves one operand and "store" puts it back, for **two rows at two
lanes**. The last columns are all the vector operations of a loop but its loads and stores: the
form's and the arithmetic's, 9 for ADD and 19 for LT, each shared one counted once.

| form | the words' load | store | ADD | LT |
|---|---|---|---|---|
| `LANE` | 2 vector loads, 2 lane reads, 2 inserts | 2 reads, 2 inserts, 2 stores | 21 | 27 |
| `INSERT` | 2 broadcast loads, 2 scalar loads, 2 inserts | 4 lane reads, 4 stores | 17 | 23 |
| `SWAP` | 2 vector loads, 2 permutes, 2 blends | 2 permutes, 2 blends, 2 stores | 21 | 27 |
| `BCAST` | 2 vector loads, 2 broadcast loads, 2 blends | `SWAP`'s | 17 | 23 |
| `ADJ`, the slots as they lie | 2 vector loads | 2 stores | 20 | 36 |
| `REARRANGE`, the reference | 2 vector loads, 2 `rearrange`s | the same 2, 2 stores | 15 | 23 |
| `S`, the scalar loop | 4 scalar loads | 4 scalar stores | | |

- `ADJ` pays in the arithmetic: the carry must move up a lane (an AND, a shift and an int permute),
  and a vector holds one row.
- The int forms use int masks, constant ones over four lanes, which C2 lowers. So they are not
  mask-free, but they build no mask of two lanes, which is what falls back.
- At more than two lanes the forms work inside each 128-bit unit. The rows of a group then lie out
  of order, the same way in every operand; the store undoes it, and LT's last shift puts each bit
  in its place. `LANE`, `INSERT` and `BCAST` exist at two lanes only.
- `S_BITS` is LT's scalar loop with no branch. The branching loop's time past L2 is mostly
  mispredictions (1.4 ns a row in L2, 5.9 in L3), which a vector form must not be credited for.
- Left out: a gather, whose Java index check needs masks, and a block transposed by scalar moves,
  which adds a store and a load a word (`VARKA-577.md` 10.4 has both).

### 3.3 The evidence, printed by the run

An assembly listing needs `hsdis`, which no workflow installs, and a body with no call proves
little: C2 may inline the Java code (`sql/varka/skills/vector-api-and-width.md`). So the run does
what `VARKA-577.md` 10.2 does, with its parser:

1. First it compiles each vector loop alone in a child JVM with the run's flags, reads C2's
   inlining decisions, and writes a line for each: `intrinsic check, <loop>: no call of the
   fallback`, or the calls left in Java.
2. `REARRANGE` is the control: at two lanes on x86 it must show such calls, or the run says so.
3. After a loop is timed it writes the bytes a row it allocates in the shared JVM, where a loop with
   no call left in Java can still box.

The reference is timed last, in a section of its own, so its Java code cannot disturb the other
forms' profiles. The scalar loop is first in each table, so `Relative` is the ratio to it. The
inlining decisions replace the row's assembly, and there is no laptop reading: no Java runs there.

## 4. Files

`VarkaTwoWordSpikeBenchmark`, `VarkaTwoWordSpikeSuite` and `VarkaTwoWordSpikeNarrowSuite`, in the
catalyst tests; the two decimal spikes each make one helper visible to the package.

## 5. Tests, and what each is for

- **Every loop agrees with `BigInteger`**, the scalar loops included, at 1 to 28,865 rows, odd
  counts among them. The columns hold every pairing of seven edge values in the four words, each in
  every lane, so a wrong carry, borrow or sign shows. Inputs are exactly as long as their rows, so
  a read past the end throws, and the output's bytes past the last row must stay as they were.
- **The columns reach every outcome**: carry, borrow, and equal high words, both ways.
- **At 128 bits**, in a JVM of its own, since a runner prefers more long lanes.
- **The intrinsic check sees a fallback**, in the reference's sum, and a body left out of a loop.

## 6. The measurement

The class at 4,096, 262,144 and 4,194,304 rows, on the EPYC 7763 at 128 bits, on the Arm runner,
and on the EPYC 7763 at 256 bits for comparison. `C` is
`org.apache.spark.sql.VarkaTwoWordSpikeBenchmark`, and `N` the pull request:

    opts="-XX:CompileCommand=dontinline,$C::loop* -XX:CompileCommand=inline,$C::body*"
    run() { gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=$N \
      -f class=VarkaTwoWordSpikeBenchmark -f create-commit=false -f generate-tpcds=false "$@"; }
    run -f expected-cpu="AMD EPYC 7763" -f extra-java-options="-XX:MaxVectorSize=16 $opts"
    run -f runner=ubuntu-24.04-arm -f expected-cpu=Neoverse-N2 -f extra-java-options="$opts"
    run -f expected-cpu="AMD EPYC 7763" -f extra-java-options="$opts"

### 6.1 The rule for the verdict

Read on the EPYC 7763 at 128 bits, in L2 and past L3, by best times.

1. A form **counts** if both its loops have no call of the fallback and allocate at most one byte
   a row in the timed JVM. One that allocates is reported as boxed and not scored.
2. Its ratio is the time of the fastest scalar loop of the operation over its own. It **wins** at
   1.3 or more, **loses** at 1/1.3 or less, and is **level** between. A ratio within 5% of a bound
   is run again before it is written down.
3. **The load that wins** is the counting form with the least time summed over the two
   operations in L2.
4. A two-lane pair kernel **is worth a row** if that form wins one operation at both sizes and
   loses none. If it loses one, or no form counts, the two-lane decline stays. Any other outcome,
   a win at one size alone among them, reads as level: a scalar body gives about the same time.

**The row path is another question, and the easier one.** On the 7763 at 128 bits Spark's row path
takes 385.7 ns a row for a query that compares two `DECIMAL(38, 10)` columns
(`VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`). So if the rule says
"level" or "loses", a scalar pair body is the candidate there, and the owner decides on it.

### 6.2 Predictions, registered before the run

1. At 128 bits on the 7763 all five forms read `no call of the fallback` in all their loops, and
   `REARRANGE` reads calls left in Java in both.
2. None of the five allocates over a byte a row in the shared JVM. This is the least sure one.
3. `BCAST` is the load that wins, with `SWAP` within 1.3 of it. `LANE` and `INSERT` are slower than
   `SWAP` in ADD: an insert is two micro-operations and crosses from the general registers.
4. Against the scalar loop the best form is level in ADD. The scalar sum takes about 3.5
   cycles a row; 17 vector operations for two rows on four pipes take at least 2.1.
5. In LT the best form is level with `S_BITS` and wins over `S` past L2 by 3 times or more.
6. So the verdict is "level": not worth a row as a vector kernel. All five forms are at least 20
   times faster than `REARRANGE`.
7. On Arm no loop has a call left in Java, `REARRANGE` included, and no form wins ADD.
8. At 256 bits no loop has a call left in Java, and `REARRANGE` is within 1.3 of `SWAP`.

### 6.3 The commands as they stand, and the verdict's table

*Added on 1 January 2027; 6.1 and 6.2 are not changed.* No run of the class exists: no job that
`benchmark.yml` started on vecbricks/varka or on the fork since 28 December 2026 names it, and the
class was first committed on the 29th. It is at 7ce4e0dafcf and **not on master**, so until it
merges the class is found only with `pr`: `N` is the open pull request that holds it. After that,
leave `pr` out.

    C=org.apache.spark.sql.VarkaTwoWordSpikeBenchmark
    opts="-XX:CompileCommand=dontinline,$C::loop* -XX:CompileCommand=inline,$C::body*"
    run() { gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=$N \
      -f class=VarkaTwoWordSpikeBenchmark -f create-commit=false -f generate-tpcds=false "$@"; }
    run -f expected-cpu="AMD EPYC 7763" -f extra-java-options="-XX:MaxVectorSize=16 $opts"
    run -f runner=ubuntu-24.04-arm -f expected-cpu=Neoverse-N2 -f extra-java-options="$opts"
    run -f expected-cpu="AMD EPYC 7763" -f extra-java-options="$opts"

About 30 minutes each, estimated: the other loops of catalyst took 11 to 39 with their build, and
the reference is slow at 128 bits. A wrong CPU is rerun an hour later by the server, six attempts in
all; 3 of 26 draws in the last days of December were a 7763 (`skills/benchmarking.md`).

**The verdict**, from the first run alone. Times are of the best run, as 1000 / `Rate(M/s)`: `Per
Row(ns)` has one decimal, too few for a loop of about a nanosecond a row. `T` is the fastest scalar
loop of the operation, `S` for ADD and the faster of `S` and `S_BITS` for LT. The ratio is `T` over
the form's time. W is 1.3 or more, L is 1/1.3 or less, = is between, and a ratio from 1.24 to 1.37
or from 0.73 to 0.81 is run again first. The run times `S` twice: `T` is from the section of the
five forms, and `REARRANGE` is read against the `S` of its own section.

| ADD | calls left in Java | bytes a row, most | counts | 4,096 rows | ratio | W = L | 4,194,304 rows | ratio | W = L |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `T` | | | | | 1 | | | 1 | |
| `LANE` | | | | | | | | | |
| `INSERT` | | | | | | | | | |
| `SWAP` | | | | | | | | | |
| `BCAST` | | | | | | | | | |
| `ADJ` | | | | | | | | | |
| `REARRANGE`, the control | | | no | | | | | | |

| LT | calls left in Java | bytes a row, most | counts | 4,096 rows | ratio | W = L | 4,194,304 rows | ratio | W = L |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `T` | | | | | 1 | | | 1 | |
| `LANE` | | | | | | | | | |
| `INSERT` | | | | | | | | | |
| `SWAP` | | | | | | | | | |
| `BCAST` | | | | | | | | | |
| `ADJ` | | | | | | | | | |
| `REARRANGE`, the control | | | no | | | | | | |

| step | rule | reading |
| :--- | :--- | :--- |
| 0. Is the check sound? | `REARRANGE` shows calls left in Java in both; if not, there is no verdict | |
| 1. Did every loop settle? | no line `NOT SETTLED`; a loop that has one, a scalar one too, is run again before a ratio of it is written | |
| 2. Which forms count? | no such call, and at most one byte a row, in both operations | |
| 3. The load that wins | of those, the least ADD and LT together at 4,096 rows | |
| 4a. Worth a row | it has a W at both sizes of one operation and no L | |
| 4b. The two-lane decline stays | it has an L, or no form counts | |
| 4c. Level | anything else: a scalar body is the candidate (6.1) | |

The other two runs give no verdict. Arm scores prediction 7 and 256 bits prediction 8; at 256 bits
`LANE`, `INSERT` and `BCAST` do not exist.

**Row 689's steps with no mask make none of the five forms moot.** A zone step is a subtract, a
shift and an AND over one word a row, so it loads and stores no pairs. Its runs say something of the
arithmetic of ADD and LT, which every form shares, and nothing of the load and the store, which is
what the forms differ in.

## 7. Sequencing

This plan and the spike in one pull request; the results and section 8 in a second.

## 8. Outcome

*Open: the verdict waits for the EPYC 7763 at 128 bits (run 53111282370), and prediction 8 for its
256 bits (run 53111264920).*

### 8.1 The Arm run, 1 January 2027

Neoverse N2, run 53111273891 at `7ce4e0dafcf`, in `sql/catalyst/benchmarks/`:
`VarkaTwoWordSpikeBenchmark-jdk25-runner-arm-results.txt`. It gives no verdict (6.3), and the table
there stays empty. Nanoseconds a row, 1000 over the rate; every loop settled:

| form | ADD, 4,096 rows | ADD, 4,194,304 | LT, 4,096 | LT, 4,194,304 |
| :--- | ---: | ---: | ---: | ---: |
| the fastest scalar loop | 0.83 | 1.25 | 1.13 | 2.55 |
| `LANE` | 2.32 | 4.56 | 2.42 | 2.53 |
| `INSERT` | 3.51 | 4.30 | 2.23 | 2.42 |
| `SWAP` | 16.7, falls back | 18.4, falls back | 1.79 | 1.94 |
| `BCAST` | 18.2, falls back | 19.6, falls back | 2.13 | 2.43 |
| `ADJ` | 4.80 | 4.99 | 2.62 | 2.73 |
| `REARRANGE` | 4.44 | 4.59 | 2.06 | 2.21 |

- **Prediction 7: the first half is wrong, the second holds.** The ADD loops of `SWAP` and `BCAST`
  leave one call in Java, `bodyHighs`, and allocate 72 bytes a row. The other ten loops leave none,
  `REARRANGE`'s two included, as predicted. No form wins ADD: the best takes 2.8 times the scalar
  loop's time in L2 and 3.5 times past L3.
- **In LT** every form is slower than the scalar loop in L2. Past L3 `SWAP` is 1.31 times faster
  than the faster scalar loop, within 5% of the bound of 1.3, so it is not written down as a win.
- `LANE` and `INSERT` allocate 72 and 17 bytes a row in ADD at 4,096 rows and nothing at the larger
  sizes.
