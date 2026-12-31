# VARKA-698: A two-word load and store with no mask at two long lanes

## 1. Where this came from

Row 698, by the owner's word of 28 November 2026. A wide decimal or a nanosecond timestamp is two
64-bit words, low then high, in a sixteen-byte slot. At 128 bits on x86 every pair kernel declines,
because the loops of `VarkaDecimalPairSpikeBenchmark` lose there by two orders: on the EPYC 7763,
at 4,096 rows, the sum takes 243.5 ns a row with the mask-free carry and the scalar loop 1.1
(`VarkaDecimalPairSpikeBenchmark-jdk25-runner-epyc7763-128bit-results.txt`). That spike is on
master: pull request #1799 merged on 28 November 2026, after the row was filed.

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
- **What is known already.** `VARKA-577.md` 10.4 and 10.5 built a remainder on lane inserts at two
  lanes. No call was left in Java, and it still ran at 373.3 to 375.4 ns a row on the 7763, because
  its 200 or so Vector API calls boxed in the benchmark's shared JVM (2,192 bytes a row). These
  loops have 15 to 50 calls, so they may not box; the run reads the bytes to find out.

## 3. The design

`VarkaTwoWordSpikeBenchmark`, a hand-written spike in the style of the two decimal ones. No
production class changes.

### 3.1 The operations

Two, both with no mask, so that only the load and the store differ between two loops:

- **ADD**, the wide sum stored: two loads, one store. The carry is the `BITS` form of row 360.
- **LT**, the comparison into a selection word: two loads. The borrow of the low words goes into
  the difference of the high ones, and `x < y` is the top bit of `(xh & ~yh) | (~(xh ^ yh) & d)`.
  The group's bits are shifted into an accumulator, and an OR reduction ends each 64 rows.

### 3.2 The load and store forms

"The words' load" de-interleaves one operand and "store" puts it back, for **two rows at two
lanes**. The last columns are all the vector operations of a loop but its loads and stores: the
form's and the arithmetic's, 9 for ADD and 19 for LT. What two expressions share is counted once.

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
- `S_BITS` is LT's scalar loop with LT's formula and no branch. The branching loop's time is mostly
  mispredictions past L2 (1.4 ns a row there, 5.9 in L3), and a vector form must not be credited
  for those.
- Left out: the reference's two-vector `rearrange` on int lanes, which is `SWAP` with twice the
  permutes; a gather, whose Java index check needs masks; and a block transposed by scalar
  moves, which adds a store and a load a word (`VARKA-577.md` 10.4 has both).

### 3.3 The evidence, printed by the run

An assembly listing needs `hsdis`, which no workflow installs, and a body with no call proves
little: C2 may inline the Java code (`sql/varka/skills/vector-api-and-width.md`). So the run does
what `VARKA-577.md` 10.2 does, with its parser:

1. Before it times anything, it compiles each vector loop alone in a child JVM with the run's
   flags, reads C2's inlining decisions, and writes a line for each loop into the results file:
   `intrinsic check, <loop>: no call of the fallback`, or the calls left in Java.
2. `REARRANGE` is the control. At two lanes on x86 its lines must show calls left in Java; if they
   do not, the run writes that the check proves nothing.
3. After it times a loop it writes the bytes a row the loop allocates in the shared JVM, where a
   loop with no call left in Java can still box.

The reference is timed last, in a section of its own, so its Java code cannot disturb the profiles
the other forms compile with. The scalar loop is timed in both sections, first in each table, so
the `Relative` column reads as the ratio to it.

This departs from the row in two places. It reads inlining decisions where the row says assembly.
And it leaves out the row's laptop reading: the owner wants no Java there.

## 4. Files

`VarkaTwoWordSpikeBenchmark`, `VarkaTwoWordSpikeSuite` and `VarkaTwoWordSpikeNarrowSuite`, in the
catalyst tests; the two decimal spikes each make one helper visible to the package.

## 5. Tests, and what each is for

- **Every loop agrees with `BigInteger`**, the scalar loops included, at 1 to 28,813 rows, odd
  counts among them. The columns hold every pairing of seven edge values in the four words, each in
  every lane, so a wrong carry, borrow or sign shows. Inputs are exactly as long as their rows, so
  a read past the end throws, and the output's bytes past the last row must stay as they were.
- **The columns reach every outcome**: carry and borrow at both signs, high words equal with the
  low ones deciding both ways.
- **At 128 bits**, in a JVM of its own, since a runner prefers four long lanes or eight and would
  never run the two-lane code.
- **The intrinsic check can see a fallback**: it reads calls left in Java in the reference's sum.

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
   a row in the timed JVM. A form that allocates is reported as boxed, and its time is not scored.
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
(`VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`), far above any loop
near the scalar one. So if the rule says "level" or "loses", a scalar pair body at two lanes is the
candidate for beating the row path, as row 662's scalar arms are, and the owner decides on it.

### 6.2 Predictions, registered before the run

1. At 128 bits on the 7763 all five forms read `no call of the fallback` in all their loops, and
   `REARRANGE` reads calls left in Java in both.
2. None of the five allocates over a byte a row in the shared JVM. This is the least sure one.
3. `BCAST` is the load that wins, with `SWAP` within 1.3 of it. `LANE` and `INSERT` are slower
   than `SWAP` in ADD although they have no more operations: an insert is two
   micro-operations and crosses from the general registers.
4. Against the scalar loop the best form is level in ADD. The scalar sum takes about 3.5
   cycles a row, and 17 vector operations for two rows on four pipes take at least 2.1.
5. In LT the best form is level with `S_BITS` and wins over `S` past L2 by 3 times or more.
6. So the verdict is "level": not worth a row as a vector kernel. All five forms are at least 20
   times faster than `REARRANGE`.
7. On Arm no loop has a call left in Java, `REARRANGE` included, and no form wins ADD.
8. At 256 bits no loop has a call left in Java, and `REARRANGE` is within 1.3 of `SWAP`.

## 7. Sequencing

This plan and the spike in one pull request; the runs' results and section 8 in a second.

## 8. Outcome

*Open: nothing has run.*
