# VARKA-699: The storage of the nanosecond timestamps, and kernels over the study's forms

A value of `TIMESTAMP_NTZ(p)` or `TIMESTAMP_LTZ(p)`, `p` from 7 to 9, is two words, and Varka reads
neither. This plan gives a kernel both words in and both words out, then the operators of row 699
over them, then the two other forms row 662 studies. Letters, used throughout, are row 662's:

| form | words |
| :--- | :--- |
| R1, Spark's own | `m`, epoch microseconds, a long; `n`, nanoseconds within one, 0 to 999, a short |
| R2 | `x`, epoch nanoseconds, one long: 1677 to 2262 |
| R3 | `s`, epoch seconds; `f`, nanoseconds of the second |
| R4 | `d`, epoch days; `t`, nanoseconds of the day |

File and line numbers are master's at `082073d32c4`. The engine's files are named without their
directories: `codegen/` and `codegen/varka/` in `sql/catalyst`, `execution/` and `execution/varka/`
in `sql/core`.

## 1. Where this came from

`VARKA-662.md` 4.11 and 4.12 filed row 699 on 28 November 2026. What the owner answered then stands,
and no part here depends on a number to be built that he said is built anyway:

- R1, R3 and R4 are built whatever the numbers;
- R2 is built where it is the fastest, behind a guard on each batch; a batch that holds a value
  outside its range goes to the row path;
- where no vector form wins, the class gets a scalar body inside a kernel;
- a column that arrives as epoch nanoseconds is admitted.

**Row 662 has no timings yet.** The readings of 31 December 2026 are withdrawn: the loops allocated,
because C2 stops inlining at 18,000 nodes. They are retaken from fixed loops. This plan quotes none
of them, and section 5 says of each part whether it waits for the new ones. Sixteen parts of twenty
do not.

*1 January 2027:* the readings are in (`VARKA-662-PARTS.md` 11). Spark's parts are the default of
every class, so `AUTO` stays `PARTS` at every width. Part r is dropped: the `r2` line is empty. Part
s has the comparison, the choice, the clock fields, the truncation and the chain at 128 bits, and
the microseconds alone at 512; of the clock fields, the win is the second's alone (the caveats
there). The narrow choice is a tie, so 5.5's follow-up falls. Parts k and l have no default to win;
the rule's order is R3, then R4, and the times favour R4.

*1 January 2027, the owner's word:* R2, R3 and R4 are not built in milestone 9. They are row 878 of
milestone 10. This replaces, for milestone 9, what the answers above say of those forms. The reason
is the 27 comparisons of `VARKA-662-PARTS.md` 11: Spark's form won 22 and tied 5. Parts i to l, o to
q and t are row 878's, and their sheets, 5.9 to 5.12, 5.15 to 5.17 and 5.20, stay here as its plan.
A column that arrives as epoch nanoseconds, parts i and o, goes with them: it is R2.

Row 699 keeps what is of Spark's own form: the built parts, a, a2, b to h and n, and two that are
not built, m and s. Neither needs a conversion. Part m waited for j only for the sign form of the
conversions' window guards, which goes to row 878. Part s brings the option `nanosForm` itself, with
`AUTO`, `PARTS` and `SCALAR`, and row 878 adds its values. The default of `longDivide` at two lanes,
which 5.17 gives to part q, is row 699's too.

*1 January 2027, after the 128-bit runs:* part m is not built, and of part s only the cast to
microseconds at 512 bits is, and not as a default. 5.13 and 5.19 have the reasons, class by class. `extract(SECOND)`
declines at two long lanes.

## 2. The admission check, done

Read in this checkout. Nothing was run on a JVM; what only a JVM can say is in 2.5.

### 2.1 What Spark stores

| fact | where |
| :--- | :--- |
| the value: `epochMicros`, a long, and `nanosWithinMicro`, a short from 0 to 999; ordered by the first word, then the second | `TimestampNanosVal.java:57`, `:59`, `:51`, `:125` |
| the cache's column: an Arrow struct whose two children, `epochMicros` (int64) and `nanosWithinMicro` (int16), are not nullable; a tag and the precision sit on the first child | `ArrowUtils.scala:249` to `:273` |
| that field is made only with `losslessInternalTypes`; without it the field is `Timestamp(NANOSECOND)`, an int64 | `ArrowUtils.scala:478`, `:480` |
| a null row: the struct's bit is cleared, and so is each child's; the children's data is not written | `ArrowWriter.scala:505`, `:270`, `:292` |
| a value: the struct's bit is set and both children are written | `ArrowWriter.scala:587` to `:604` |
| the row path reads a struct with that tag by `fromParts`, which raises on a second word outside 0 to 999 | `ArrowColumnVector.java:293`, `:1013` |
| the row path reads an int64 of epoch nanoseconds by `floorDiv` and `floorMod`, floored to the type's precision below 9 | `ArrowColumnVector.java:283`, `:285`, `:952` |
| a null-free struct loaded from the cache has a validity buffer all the same: `BitVectorHelper.loadValidityBuffer` of Arrow 19.0.0 makes one of ones where the stored buffer is empty | `StructVector.loadFieldBuffers`, in the published source jar |
| the types are off in production: `spark.sql.timestampNanosTypes.enabled` | `SQLConf.scala:913` |

The last row but one answers the second of the three questions `VARKA-662.md` 4.11 left to a JVM.

### 2.2 What Spark returns

| expression | Spark's answer | where |
| :--- | :--- | :--- |
| `CAST(ns AS` the microsecond type of its family`)` | `epochMicros`, whatever the sign: the floor, and no zone is read | `Cast.scala:1436`, `:1480` |
| the same across the families | `epochMicros` moved by the session zone | `Cast.scala:1438`, `:1482` |
| `CAST(ns AS DATE)` | the day of `epochMicros`, in the zone for `LTZ` | `Cast.scala:1590`, `:1592` |
| a change of precision | the second word floored to the target's step; a widening changes nothing | `Cast.scala:1508`, `:1539`; `SparkDateTimeUtils.scala:252` |
| `hour`, `minute`, `second`, `extract(HOUR)`, `extract(MINUTE)` | the microsecond field of the cast to the matching microsecond type, which Spark inserts itself | `timeExpressions.scala:180`, `:319`, `:390`, `:487`; `datetimeExpressions.scala:4843` |
| `extract(SECOND)` | `DECIMAL(11, 9)`: the microsecond of the minute times 1000, plus the second word | `DateTimeUtils.scala:159`; `datetimeExpressions.scala:743` |
| `hash`, `xxhash64` | `hashInt(n, hashLong(m, seed))` | `hash.scala:797` |
| the date fields | over an inserted `CAST(ns AS DATE)` under ANSI, by implicit cast otherwise | `AnsiGetDateFieldOperationsTypeCoercion.scala:30` |
| `unix_seconds`, `unix_millis`, `unix_micros` | `epochMicros` alone | `datetimeExpressions.scala:1249` |
| a sum with a day-time interval | the first word's sum, checked; the second word kept | `DateTimeUtils.scala:360` |
| `date_trunc` | the first word truncated; the second 0 | `DateTimeUtils.scala:743` |

So the first word alone answers the fields, the casts down and the `unix_*` functions, and the
second word never carries into it in anything row 699 owns. A nanosecond value is never narrowed by
an implicit cast (`TypeCoercionHelper.scala:214`), so an operand of another precision always arrives
under a cast that names itself.

### 2.3 What the engine can already do

| question | answer | where |
| :--- | :--- | :--- |
| can a long kernel load a short column? | yes, under a `WidenLane`, a null test or a comparison | `VarkaKernelPlan.java:1001`, `:1037` |
| can it hold a short literal, sum or choice? | no: `LongNarrowRole.NONE`. **So the second word is widened to the long lane at its load, and every operator works on two long values** | the same |
| can it store a short? | yes, a root `NarrowLane(long, SHORT)` | the same, `NARROWING` |
| does the short's load exist at two long lanes? | yes, four shorts of a 64-bit species, two of them used; only a byte is read a row at a time there | `VarkaVectorWalk.java:1236`, `:1311` |
| two words compared, picked and coalesced | row 359's decimal pair: `DecimalWords.compare`, and the pair compiler's choices. Its low word compares unsigned; ours is never negative, so signed | `DecimalWords.java:116`, `VarkaDecimalCompiler.java:201` |
| `hash(l, s)` over a bigint and a smallint | the very chain of 2.2 | `VarkaHashCompiler.java:109`, `:152` |
| floor division of any long by a constant | by a day of microseconds, `floorDivLong`; by 1,000 and by 1,000,000, `floorDivUnit`, which cuts the dividend in two as the library's `EpochUnits` does. Both are trees of nodes that exist, proved in `long_divide.smt2` | `VarkaNodeCompiler.java:1161`, `:1198` |

### 2.4 Every place that takes one column, or one output, for one vector

No compiler run finds these on the laptop, and only the exhaustive switches fail to compile when
missed.

| place | what it assumes |
| :--- | :--- |
| `VarkaTypes.java:756`, `:761`; `VarkaLaneArrow.java:140`; `VarkaConditionCompiler.java:321`; test side `VarkaFuzzTypes.java:413` | the two ids are declined: exhaustive switches |
| `VarkaConditionCompiler.java:1085`; `VarkaTypes.java:285` to `:347`, `:446` | the switches and tests over `Admission`: a new variant needs an arm, or falls through an `instanceof` |
| `VarkaKernelEvaluator.java:455`, `VarkaPartialDecline.java:77`, `VarkaFusionReport.java:74`, `PartialVarkaProjection.java:97`; test side `VarkaEmitDump.java:435` | the switches over `VarkaOutputSpec`: the same |
| `VarkaKernelRunner.java:299`, `:639`; `VarkaBatchRanges.java:122` | an input's vector is a `BaseFixedWidthVector` that owns its validity: the fill, the capture for a reproduction, the range pass of the zone nodes |
| `VarkaKernelRunner.java:251`, `VarkaEvaluatorBase.java:1293` | the warm-up's width of an input |
| `VarkaEvaluatorBase.java:1282`, `:1351` to `:1353` | nullability by child ordinal; which vectors are admitted, and that a derived input is a string |
| `VarkaEvaluatorBase.java:888` to `:912`, `:1266`; `VarkaKernelEvaluator.java:564`, `:458`, `:463` | an entry has one root, one `outputTypes` element, one destination |
| `CompiledVarkaProjection.java`, the width check of its constructor; `PartialVarkaProjection.java:97` to `:103` | a root's stored width is its Spark type's default size; an entry's index is its root's |
| `VarkaExpressionCompiler.java:128`, `:407`, `:565` | an entry that fused is a `FusedOutput`: compile without an arm, then answer empty, drop an entry of a further kernel, or leave a null slot |
| `VarkaColumnarToRowExec.scala:345` to `:358`; `VarkaColumnarRule.scala:287` | the row node's merge numbers the fused columns by `outputTypes`, two for a struct, and refuses an output it does not know; the rule counts what fused |
| `VarkaEvaluatorBase.java:624` | a zone node's operand never reads a derived input: throws, so `hour(ts)` would answer every batch by rows |
| `VarkaNodeCompiler.derivedRef` | a derived input is an int |
| `VarkaFilterEvaluator.java:336` | a struct is no fixed-width vector, so it is compacted a row at a time into vectors that are not Arrow's, and the Varka node above falls back |
| tests: `VarkaTypeConformance.java:988`, `VarkaCoverageCompositionFuzzSuite.scala:819`, `:897`, `VarkaDomains.java:800` | a plan with a derived input is refused, or its kind is a level |
| `dev/varka_new_lane.py`, `dev/varka_census.py` | read `types.tsv` and the census |

`VarkaRowView` is no such place: it wraps decimals only and hands every other column through.

### 2.5 What a JVM still has to say

1. Whether Spark parses the fixture's literals at the ends of a long of microseconds. The parser
   takes 7 to 9 digits as the precision (`AstBuilder.scala:5129`); the years past 9999 are untried.
   Part c's first test. If it does not, the fixture builds those rows from values.
2. Whether a nanosecond column forwarded, or read by a residual entry, passes beside a fused one.
   Row 655's query suites run such forms unfused; part a's test puts one beside a fused entry.
3. How many bytes each kernel is, and whether C2 keeps it off the heap (3.7).

### 2.6 Two claims of the design

Each was tried in Python with exact integers against wrapping longs, on 31 December 2026, and held.
The script was thrown away, so this is no evidence: parts j and m carry the proofs.

- **A pick needs no guard (3.5).** Any `m` goes to R3 or R4 and back exactly by wrapping sums, also
  where its first word there lies outside the window.
- **The signs of part m.** The sign of `nanos_less.smt2`, the equality of 5.13 and the pick by `and`
  and `xor` agree with the exact order, for second words up to each form's largest.

## 3. The design

### 3.1 In: a struct is two kernel inputs

`VarkaDerivedKind` gets `NANOS_MICROS` and `NANOS_WITHIN_MICRO`. They are interned as the other
kinds are, one input a column and kind, so two entries that read one column share its loads. Each
kind now says its lane (`LONG`, `SHORT`) and whether the evaluator computes it. These two are not
computed: the kernel gets the child's data buffer, and **the struct's** validity buffer and null
count for both.

A batch is admitted where the column's vector is a `StructVector`,
`ArrowUtils.isTimestampNanosStructField` holds of its field, its children are a `BigIntVector` and a
`SmallIntVector`, and it has the batch's row count. Any other vector sends the batch to the row
path, as today.

**No check of 0 to 999.** The row path raises on a second word outside it, and no writer of Spark's
makes one. The owner's rule of 1 November 2026 is that Varka owes no parity on such input. No kernel
uses the word as an index, so a bad one gives a wrong answer and not a crash. This is a known limit,
written in the leaf's Javadoc; the guard `VARKA-662.md` 4.11's sketch had is dropped.

**The registry.** A new `Admission.AsParts(List<LaneType>)`, `LONG` and `SHORT`, replaces
`Declined`. `VarkaTypes.lane` stays empty for the types, so every compiler that asks for a lane
declines them as today, and only the new `VarkaNanosCompiler` reads them.

### 3.2 The value: `VarkaNanosCompiler.Parts`

`record Parts(VarkaVectorIR micros, VarkaVectorIR nanos, int precision)`, both on the long lane, as
`VarkaDecimalCompiler.Pair` is for decimals. `parts(expression, ...)` answers:

| expression | the words |
| :--- | :--- |
| a column | `ColumnRef(LONG)`; `WidenLane(ColumnRef(SHORT), LONG)` |
| a literal | two long slots |
| a null | `NullValue(LONG)` twice |
| a cast that widens the precision | its child's |
| a choice, `greatest`, `least`, `coalesce` | a pick of each word under one condition (part b, part e) |
| anything else | declined, naming row 674 or 675 |

The comparisons are a small `NanosWords`, beside `DecimalWords` and not a mode of it, since the
orders of the second word differ:

    x < y    is  m1 < m2  or  (m1 = m2 and n1 < n2)
    x = y    is  m1 = m2  and  n1 = n2
    x <=> y  is  both words' null-safe equality

Both words of a value are valid on the same rows, so Kleene's `and` and `or` give null exactly where
Spark does.

### 3.3 Out: two roots, one struct

An entry has two roots, `m` and `NarrowLane(n, SHORT)`, next to one another, typed `BIGINT` and
`SMALLINT` in `outputTypes`, so the kernel, its width check and the emitter's plan see two plain
outputs. `VarkaOutputSpec` gets `NanosOutput(kernel, firstIndex, type)`, which says that those two
are one column. The evaluator allocates the struct from Spark's field with `losslessInternalTypes`,
hands the kernel its children as the two destinations, and after the call copies the first child's
bitmap to the struct. The children keep their bitmaps, as the cache's writer leaves them.

The two roots are admitted or refused together, and the size admission may not place them in two
kernels. A `NanosInterleave` root in the manner of `InterleaveDecimal` was the other way; it would
be a root with two destinations, which no code past the emitter knows.

A bare column stays `ForwardedOutput`, which copies nothing and already works for a struct.

### 3.4 The first word alone

`CAST(ns AS` its microsecond type`)` compiles to `parts(ns).micros`, one arm in `VarkaNodeCompiler`.
`CAST(ns AS DATE)` is the microsecond type's own cast over that word. Then `hour`, `minute`,
`second` and the date fields are the kernels that exist: for `NTZ` at once, for `LTZ` by row 682's
`ToLocal` over the same word. This is why rows 673 to 675 need so little of this row (section 8).
Part a builds both arms; row 674 claims the cell of the cast to `DATE`.

`extract(SECOND)` is `microsOfLocalMinute(m) * 1000 + n`, a one-word `DECIMAL(11, 9)`, in the arms
beside `SecondWithFraction` of `VarkaTimeCompiler`, `VarkaZoneCompiler` and `VarkaDecimalCompiler`.

### 3.5 The conversions

Row 699's line asks for the conversions as IR nodes with their ranges and guards. **They are trees
of nodes that exist, and no new node is needed:** `floorDivUnit` gives E13 and E21, `floorDivLong`
gives E14, and the way back is a `ConstDivide` of a number under a day of nanoseconds, a product and
a sum. What the line wants to be readable is a table, `NanosEdges`: for each edge its range, whether
it needs a guard, and the check of `nanos_representations.smt2` that proves it. A second word reads
three values, `f = (m - s * 1000000) * 1000 + n`; the tree of `s` stands in it as a child, and the
emitter computes it once for both words.

| edges | the range of the first word | guard |
| :--- | :--- | :--- |
| E13, E14 (R1 to R3, R4) | every long | none |
| E21 (R2 to R1) | every long | none |
| E31 (R3 to R1) | `s` from -9223372036854 to 9223372036853 | a window, where the value was computed |
| E41 (R4 to R1) | `d` from -106751991 to 106751990 | the same |
| E12 (R1 to R2) | `m` from -9223372036854775 to 9223372036854774 | a window, always |

The guard is a `GuardedRange` over the first word, which exists, counts no null lane, and declines
the batch with an existing status. **No guard where a form only picks.** A pick returns a pair that
E13 or E14 made of a real `m`, so the exact count is a long, and the lanes' wrapping sum gives it
even where the product alone wraps. The last second and the last day at each end of a long lie
outside the windows, which are whole seconds and days, so with a guard such batches would decline
for nothing. Part j adds the check to the proof file, which 662d does not have.

**At two lanes** `ConstDivide` corrects its estimate by a compare, which is a mask. The library's
`ClockFields.quotient` takes half a divisor off first and corrects nothing. Part n gives
`ConstDivide` that second lowering. `VARKA-662-PARTS.md` section 8 asked for the port, and every
microsecond field can use it too.

### 3.6 The option

`nanosForm`: `AUTO`, `PARTS`, `SECONDS`, `DAYS`, and later `ONE_LONG`. A forced value holds for
every class that is built in it; `AUTO` is a table by class and by lane count, read from the host.
Until part 662e has numbers, `AUTO` is `PARTS` everywhere, so the default emits what parts a to g
emit and moves no committed file. The compiler reads the option, in `VarkaNanosCompiler`, so its
class in `option-classes.tsv` is local.

### 3.7 C2's limit of 18,000 nodes

`NodeCountInliningCutoff` is a develop flag, so no product JVM moves it. Past it C2 refuses to
inline an ordinary method, and the refusal falls on whatever call comes last in the method. The
library's note on its fixed loops gives 400 to 650 nodes for one Vector API call and 11,000 for one
division to seconds (`NanosFormsState`, `vechrono` at `afb82bd`).

**Emitted code is not exempt; it is hurt less.** The Vector API's own methods are force-inlined,
past the limit too, and a kernel's arithmetic is written out in them. What can be refused is a call
to Varka's support class. Its methods for a kernel take a segment, a row and a word, and no vector,
so a refusal costs a call a lane group and boxes nothing. It has gone wrong once: a mask built by a
helper was refused and allocated on each call (`VarkaVectorWalk.emitFromLong`, its Javadoc). So:

1. **No kernel here calls a method of Varka's that takes or returns a vector or a mask.** The
   conversions, the sign compare and the picks are IR nodes, so they are emitted as calls of the
   Vector API. `LongRangeOps` does pass vectors between its own methods; no kernel calls it, but the
   range pass before a zone kernel does, once a batch, and so `hour` of an `LTZ` column. Another
   branch is mending that class.
2. **The bitmap writes stay out of the loop where they can.** For a column, a cast, a conversion or
   a hash, the output's bitmap is an AND of inputs' and `validityByBitmap`, on by default, writes it
   once a batch. A choice's bitmap depends on the condition, so its write is the last call of the
   loop: it is the one to be refused.
3. **R3's choice of two columns is past the limit by the library's figures:** two divisions to
   seconds are 22,000 nodes. Splitting the two roots into two groups does not help, as each needs
   the condition and so both divisions. By item 2 what is then refused is the write of the bitmap, a
   call with a segment and a word, once a lane group and root. The kernel stays off the heap and is
   slower by that call. If part p shows that it matters, the way out is the one
   `materializeChronoPrefix` has: the conversions run in a group of their own, once a batch, into
   the scratch, and the choice loads them. That is built only then, since for one consumer it adds a
   pass over memory.
4. **The nodes are counted, not assumed.** The figures are of the library's lowering and not of
   ours. Part j records the calls and bytes of each conversion, and `VarkaEmitBudget` prices a
   `ConstDivide` on the long lane already.
5. **Each kernel part has a test** that its heaviest kernel, once compiled, allocates under one byte
   a row, at 512 and 256 bits. At 128 bits the masks allocate until parts m and n, so those two add
   that width, for every kernel that exists by then, and a part that merges later runs all three.
   Row 693's part b has the form of the test.

### 3.8 Two long lanes on x86

C2 has no instruction for a mask of two 64-bit lanes there (`VarkaKernelPlan.java:484`). What each
kind of kernel does until part m, and after:

| kernel | before parts m and n | after |
| :--- | :--- | :--- |
| loads, stores, the cast to microseconds, the hashes | no mask: as at other widths | the same |
| the conversions | fuse, with the division's mask in Java | no mask, after part n |
| `hour`, `extract(SECOND)` | as the microsecond type's: they fuse, with the division's mask in Java. `minute` and `second` declined without AVX512DQ | no mask: `hour`, `minute` and `second` fuse, the last two not under a fixed offset (5.14) |
| a filter over nanosecond columns | refused by the rule that exists, `TWO_LANE_CONDITION` | comparisons as sign words and null tests as bitmap words: fuses under `nanosTwoLanes=SIGN` |
| `greatest`, `least`, `IF` and `CASE` | fuse, with masks in Java, as the microsecond timestamps' do | a comparison's sign picks by `and` and `xor` |
| anything with a window guard | the entry declines at compile, with a reason that names this row | the window's sign form of `VARKA-662.md` 4.3 |

The choices are admitted before they are measured because the rule in force refuses only what was
measured slower than the row path (`VarkaKernelPlan.hostRefusal`, its Javadoc). Part p measures
them.

### 3.9 A column that arrives as epoch nanoseconds

A plan is compiled before its batches are seen, and the vector's class is a batch's fact. So the
door is `VarkaEvaluatorBase.isArrowBacked`, which the projection and the filter share: for a column
of the two types it also takes a `TimeStampNanoVector` or a `TimeStampNanoTZVector`. The two derived
kinds of 3.1 are then computed: one pass splits the longs into the runner's scratch, by E21, floored
to the type's precision as `ArrowColumnVector.java:952` floors. The split runs in `prepare`, before
the range pass: `measure` is called there (`VarkaEvaluatorBase.java:701`), ahead of `fill`, and
would otherwise read nanoseconds as microseconds, or the scratch of the batch before, and give a
zone kernel the offsets of other years. Every kernel of this row serves the column from that day,
with no second kernel and no range limit.

The owner's answer is that the column is admitted *as it is*, computed in R2 with the form's range,
and `VARKA-662-PARTS.md` section 8 reads it as needing no number. So part o builds it before any: a
second kernel of the same plan reads the column's own longs, chosen by the batch's vector. It needs
no guard, as every long is a value, and no split. It serves precision 9; below that the column goes
through the split, which floors it. Part 662e's arriving lines can then turn a class back to the
split, no more. No source hands a kernel such a column today, so the tests build the batches.

### 3.10 The scalar bodies

Where the rule's default is a scalar body, the kernel runs one row at a time inside the fused
method's own loop. The emitter has such a loop: the scalar strip that calls a library function a row
(`VarkaStripEmitter`), with its scratch, tail and validity, for doubles only today. Part s gives it
longs and a second kind of step, a class's body in place of a call. Which classes need it is not
known, and part m may leave none.

### 3.11 What is deliberately unchanged

- The cache's format, and Spark's writer and reader.
- The casts into the two types and the changes that drop digits (row 674), the fields' coverage (row
  673), the sums, `date_trunc`, `unix_nanos` and `timestamp_nanos` (row 675), sorting and grouping.
- Row 698's question, the decimal pair at two lanes: its words lie in one buffer, ours in two.

## 4. The files

| new | in |
| :--- | :--- |
| `VarkaNanosCompiler`, with `Parts` | `codegen/` |
| `NanosWords`, `NanosEdges`, `NanosSplitOps` | `codegen/varka/` |
| `VarkaTimestampNtzNanosConformanceSuite`, `VarkaTimestampLtzNanosConformanceSuite` | tests, `codegen/varka/` |
| `VarkaNanosCompilerSuite`, `VarkaEmitterNanosSuite`, `VarkaNanosFormSuite`, `VarkaNanosTwoLanesSuite`, `VarkaLongDivideFormSuite` | tests, `codegen/` and `codegen/varka/` |
| `VarkaTimestampNanosSuite`, against Spark's rows over the cache | tests, `sql/core` |

Changed: the places of 2.4, each in the part that needs it.

## 5. The parts

Counted lines are estimates; each part is under 1000 and stops to split at 900.

*1 January 2027:* parts i to l, o to q and t, 4,900 lines by this table, are row 878's, in milestone
10, and none of them starts before milestone 9 closes, whatever "can start now" says. Part m now
waits for e alone, which is built, and s for m (section 1).

| part | what | lines | after | waits for a timing | can start now |
| :--- | :--- | ---: | :--- | :--- | :--- |
| a | the struct in: two inputs, null tests, the casts to microseconds and `DATE` | 850 | - | no | **yes** |
| b | the struct out: two roots, `coalesce`, `ifnull`, `nvl` | 750 | a | no | after a |
| c | the conformance suites, the coverage, the census claims | 900 | b, d, row 661 whole | no | after b, d |
| d | comparisons, `IN`, `between`, `equal_null` | 650 | a | no | after a |
| e | `IF`, `CASE`, `nullif`, `nvl2`, `greatest`, `least` | 600 | b, d | no | after b, d |
| f | `hash`, `xxhash64` | 250 | a | no | after a |
| g | `extract(SECOND)`; `hour` proved over the first word | 400 | a | no | after a |
| h | a filter keeps the struct an Arrow vector | 400 | a | no | after a |
| i | epoch nanoseconds in, split | 600 | a | no | after a |
| j | the conversions and the option | 700 | a, 662d | no | after a, 662d |
| k | R3's kernels | 850 | e, f, g, j | no | after e, f, g, j |
| l | R4's kernels | 700 | k | no | after k |
| m | two lanes: comparisons, picks, null tests and guards with no mask | 900 | e, j | no | after e, j |
| n | two lanes: the long division with no mask | 500 | - | no | **yes** |
| o | epoch nanoseconds as they are: R2's kernels | 850 | e, g, i, j | no | after e, g, i, j |
| p | the measurement's sections | 500 | l, m, n, o | no | after l, m, n, o |
| r | R2 over Spark's parts, behind its guard | 500 | o, 662e | **yes** | no |
| s | the scalar bodies | 900 | m, 662e | **yes** | no |
| q | the defaults | 400 | p, r, s, 662e | **yes** | no |
| t | the measurement read, and the row closed | 300 | q | **yes** | no |

**Side by side.** Part n beside a. After a: b, d, f, g, h and i touch different compilers and
different halves of the evaluator, so up to six agents. j starts as soon as 662d merges. k then l,
not together: one file. The longest chain without a number is a, b, e, k, l, p, with d beside b.

**Row 662d and row 661.** The type ids are on master. `nanos_representations.smt2`,
`nanos_guards.smt2` and `nanos_less.smt2` are on branch `varka-662d-r` and in the second batch, and
the census's `[nanos]` section is in the third. None is on master as this is written.

**The five fields every part owes.** "Core" is the matrix of `core-configs.tsv`, which every pull
request runs. "Row 655" means that the forms the part fuses change from `Fusion.NONE` in its pull
request, and that no run is owed before part p. `bytes`, `audit`, `coverage`, `casts` and `census`
are `emitted_bytes.json`, `width_audit.json`, `coverage.json` with its docs table, the `casts*.tsv`
files and `census.tsv`.

| part | option and default | matrix arms | benchmark | generated files | compared with, in `vechrono` |
| :--- | :--- | :--- | :--- | :--- | :--- |
| a | none | core | row 655 | `types.tsv`, `fuzz/types.tsv` | none: no arithmetic but the day, `ClockFields.dayMicros` |
| b | none | core | row 655 | none | none |
| c | none | core | none | coverage, audit, bytes, casts, census | none |
| d | none | core | row 655 | after c: coverage, audit, bytes, census | `lessParts` |
| e | none | core | row 655 | as d | `chooseParts`, `choosePartsNarrow` |
| f | none | core | none until p | as d | none: it has no hash |
| g | none | core | row 655 | as d | `hourParts`, `secondParts`; `ClockFields` |
| h | none | core | none until p | none | none |
| i | none | core | none until p | none | `SplitNanos`, `convertOneLongToParts` |
| j | `nanosForm`, `AUTO`, which is `PARTS` | `PARTS`, `SECONDS`, `DAYS` | none | `option-classes.tsv` by hand; the proof file | `EpochUnits`; `convertPartsToSeconds`, `convertSecondsToParts`, `convertPartsToDays`, `convertDaysToParts` |
| k | `nanosForm=SECONDS` works | as j | none until p | bytes: pinned arms | the `...Seconds` loops |
| l | `nanosForm=DAYS` works | as j | none until p | bytes: pinned arms | the `...Days` loops |
| m | `nanosTwoLanes`, `AUTO`: `SIGN` on x86 at two long lanes, else `MASK` | `MASK`, `SIGN` | none until p | bytes: pinned arms; two proof files | `lessSign`, `choose`, `bitsOf` of `NanosFormsState` |
| n | `longDivide`, `CORRECTED`; `AUTO` since its reading (5.14) | `CORRECTED`, `HALF_FIRST` | 5.14 | bytes: pinned arms; `long_divide.smt2` | `ClockFields.quotient` |
| o | `nanosForm=ONE_LONG`, for an arriving column alone; the default there | `ONE_LONG` | none until p | bytes: pinned arms | the `...FromOneLong` and `...OneLong` loops |
| p | none | core | its own, below | the results files | none |
| q | `AUTO` of `nanosForm`, and of `longDivide`, by class and width | all of them | part p's class again, with the forms of r and s | bytes, audit, coverage | none |
| r | `nanosForm=ONE_LONG` over the struct, for the rule's classes | `ONE_LONG` | part q's run | as q | the `...OneLong` loops |
| s | `nanosForm=SCALAR` | `SCALAR` | part q's run | as q | the `...PartsScalar` loops |
| t | none | core | the closing run | the docs' numbers | none |

**The census and the coverage.** Both need columns, fixtures and suites that part c brings. So a
part that merges before c adds no coverage row and claims no cell, and c does both for all of them;
a part that merges after c does its own. From part a on, the registry's `Conformance` is `Owed` to
row 699.

Common to every part: a new family switch, `NANOS`, names the compiler for a kernel failure; the
warm-up block for the long lane covers any call the part's kernels add (`VarkaWarmupReachSuite`);
and `dev/varka_regen_generated.sh --all` runs on GitHub for the files named.

### 5.1 Part a: the struct in

**Branch:** `varka-699a-struct-in` from master.

`Admission.AsParts`; the two kinds, with their lane; `derivedRef` by the kind's lane; the evaluator,
the runner, the capture and the range pass each read a child with the struct's validity, and a zone
node's operand may read a kind that is not computed; `VarkaNanosCompiler.parts` for a column, a
literal, a null and a widening cast; `IS NULL`, `IS NOT NULL`; the casts to the family's microsecond
type and to `DATE`. `hour(nt)` and `year(nt)` fuse here by themselves.

| test | the failure only it catches |
| :--- | :--- |
| a batch with nulls whose children's data holds 999 and the largest long under the null rows | a child's validity, or a null's data, read as a value |
| no null, some, all, at every length of `LENGTHS` | the null count of a child taken for the struct's |
| `IS NULL` of a nanosecond column beside a sum of a bigint one | an input numbered by its column |
| a struct of a long and a short without the tag; one longer than the batch | an admission by shape alone |
| a residual entry and a forwarded column beside a fused one | question 2 of 2.5 |
| both casts across the families decline, by name | a zone dropped in silence |
| `hour(ts)` in a zone with a change inside the batch | the range pass of 2.4 reading the struct |

**Planted faults:** the first child's bitmap in place of the struct's; `NANOS_WITHIN_MICRO` read
from child 0. **Done when** Build and the matrix are green, both casts and both null tests fuse over
both types, and the emitted bytes of every older shape stand still.

### 5.2 Part b: the struct out

**Branch:** `varka-699b-struct-out` from master after 699a merged.

3.3; `coalesce`, `ifnull` and `nvl` as the first callers, over bare columns as `compileCoalesce` has
it; the sanitizer's guards over four buffers; the kernel's admission takes an entry's two roots at
once.

| test | the failure only it catches |
| :--- | :--- |
| the output read through `ArrowColumnVector`, written to the cache and read again | a field without the tag or with the wrong precision |
| an entry whose second root alone is over the budget | half a column fused |
| 100 entries, so that several kernels are made | `firstIndex` read in kernel 0 |
| a nanosecond entry between an int one and a decimal one | an output's index taken for its entry's |
| a task that fails after the allocation | a struct's child leaked |
| a projection that ends in rows, with a residual entry beside | the row node's merge |
| an entry declined for its size beside a nanosecond one | a null slot in the compiler's positions |

**Planted faults:** the struct's bitmap not copied; the two destinations swapped in type. **Done
when** the three functions fuse over both types, and the round trip gives Spark's rows.

### 5.3 Part c: the conformance suites and the census

**Branch:** `varka-699c-conformance` from master after 699b, 699d and all of row 661 merged.

The contract holds a type's values in a `long[]`. A decimal's are indices into `decimalSlots()`; the
nanosecond types take the same way, `nanosSlots()`, 52 values: the microsecond suite's, each with a
second word of 0, 1 and 999 where they fit, and pairs that differ in the second word alone. The pair
form is `x < y`, as a decimal's is, since Spark rejects `x - y` over the types. The registry's
`Conformance` becomes the two suites. Casts and operators not built are owed to rows 673 to 675 by
the lines the census has. Columns `nt`, `nt2`, `ns`, `ns2` join the coverage table and the two
fixtures that must build them. `VarkaTypeConformance.java:988`, which refuses a plan with a derived
input, is narrowed here to the computed kinds.

The coverage rows and the census claims of every part merged by then: at least the null tests,
`coalesce`, `ifnull`, `nvl` and part d's.

**Tests:** the two suites; question 1 of 2.5 first. **Done when** both suites are green in Build,
and the check fails on a planted claim.

**Built on 1 January 2027** on two stacked branches, `varka-699c-nanos-coverage` and
`varka-699c-nanos-conformance`, over every part merged by then. No Java ran. It differs from the
plan above in these places:

- The columns are `n7` to `n9`, `n9b`, `z7` to `z9`, `z9b` and `t9`: one for each precision, and a
  second of nine digits for a comparison. An entry has one row for each type over nine digits, and
  one for each precision where the kernel cuts the second word by the type's digits.
- The values are every first word of the microsecond suite with each of the second words 0, 1 and
  999: 33 and 39 values, not 52.
- The contract gives a kernel the words that its plan reads, and Spark the value they make. Its own
  cast is the one to 7 digits, since `casts.tsv` has no cast to the same precision.
- The sums with an interval raise over the ends of the long range, so the overflow check has two
  forms: a day added, and a microsecond subtracted.
- The casts from `DATE`, `TIME` and the microsecond timestamps give two words too. The contract
  holds both, in the suites of those types (row 674).
- Two planted faults: the second words compared wrong, and a claim of a form that declines: of
  `nullif` until part e, which fuses it, and then of `DATE`'s cast to `DOUBLE`.
- `unix_nanos` is row 675's and is not claimed. `timestamp_nanos` of a `DECIMAL` is not fused: Spark
  floors the fraction and takes counts a thousand times past a `BIGINT`'s, so the kernel is a floor
  division of the decimal's two words.
- Under `validityByWidth=false` and `lanesOverride=16` a kernel that reads the second word declines,
  and `sql/varka/matrix/skips.tsv` lists those rows. Under `checkIntOverflow=false` it lists the two
  suites' overflow check, as the microsecond suites'. The list was derived from the code, and no
  matrix has confirmed it.

The claims need `coverage.json` with the new rows, so they are applied in the commit that regenerates
it. Until then these suites fail, and the branches do not merge before it: the two new suites and
`VarkaConformancePlantSuite`, which read the census; `VarkaFamilySwitchSuite`, `VarkaCoverageSuite`
and `VarkaSparkFuzzSuite`, which read `coverage.json`.

### 5.4 Part d: the comparisons

**Branch:** `varka-699d-compare` from master after 699a merged.

`NanosWords`; the six comparisons, `<=>` and `equal_null`, `IN` and `in_set` as an `or` of
equalities, `between` as Spark rewrites it. A literal is Spark's own at its precision.

| test | the failure only it catches |
| :--- | :--- |
| every pair of the 52 values, each operator, against `compareTo` | the first words' equality left out |
| operands of precision 7 and 9 | a widening taken for another type |
| `IN` with a null, with 1, 16 and 17 values | the null's Kleene answer; the budget |
| nulls on one side, `=` against `<=>` | a null-safe equality of one word |

**Planted faults:** the second word's compare without the first's equality; `LE` for `LT` in the
first word. **Done when** the nine entries and `equal_null` fuse at four lanes and more, and a
filter at two lanes on x86 is refused by the existing reason.

**Built on 31 December 2026** on `varka-699d-compare`, over parts a, a2, b and n. It differs from
the plan above in these places:

- An `IN` takes 8 distinct values, not 16. A leaf is three nodes, an `and` of two equalities, as a
  wide decimal's is, so 16 values are 63 nodes of condition before any other, against the kernel's
  cap of 64 fused nodes. The cap is the wide decimal's own, `MAX_WIDE_IN`, and the tests take 1, 8
  and 9 values.
- An `IN` with a null element declines, as over every other type, and the row path gives its
  answer.
- The kernel suite compares 24 values, eight first words with three second ones, in all 576
  ordered pairs. They hold both ends of a long, both sides of the epoch and the second word's ends.
- No coverage row and no census cell is claimed: part c adds them for the types.
- vechrono's `NanosFormsBenchmark` compares by the same expression (`lessParts`), so the shape is
  taken from it. Its form without masks is part m's.
- `VarkaNanosAllocationSuite` is 3.7's allocation test. It runs at the host's own width, so a
  runner with AVX-512 is what reads 512 bits. It emits at the level that a session on the host
  resolves, and holds the kernels that divide (`timestamp_nanos`, a sum with a count of nanoseconds,
  a timestamp made of a `TIME`), `unix_nanos` and the choices to the same byte a row.
- The two filters of `VarkaTimestampNanosBaselineBenchmark` are now listed as fused; the timing of
  them is owed.

### 5.5 Part e: the choices

**Branch:** `varka-699e-choice` from master after 699b and 699d merged.

`Parts` of `If`, `CaseWhen`, `Greatest`, `Least`; `nullif` and `nvl2` are Spark's rewrites into
them. One condition node for the two picks. `greatest` skips nulls, so its condition is the pair
compiler's of the decimals, with a word more.

**Tests:** all pairs and triples of ten values with nulls, against Spark's rows; a `CASE` with no
`ELSE`; a choice as the operand of a comparison and of the cast to microseconds; the emitted loop
computes the condition once. **Planted faults:** the second word picked from the other arm; a tie of
the first word decided by the first operand. `choosePartsNarrow` of the library blends in shorts,
which our second word cannot (2.3), so if 662e finds the narrow form faster by the band, a short
choice in a long kernel is a follow-up and not this row's. **Done when** the choices fuse, and the
allocation test holds.

**Built on 1 January 2027** on `varka-699e-nanos-choices`, over part c. No Java ran. What differs
from the plan above, or adds to it:

- `greatest(a, b)` keeps `a` where `a >= b` or `b` is null, and takes `b` otherwise, so an unknown
  comparison, `a` being null, gives `b`. The null test of a computed operand is whether its first
  word's comparison with itself is known, and there is none where an operand cannot be null.
- Several operands are picked from in pairs, not one after another. A pick is five nodes deep and a
  tree with a `SMALLINT` lane may be 16 deep, so four operands fuse and five decline.
- A consumer of the first word alone, such as the cast to `DATE`, takes the microsecond type's own
  `greatest` of the first words and reads no second word.
- A condition of any lane is brought to the long lane, a floating one through `CrossLane`. A
  condition is compiled once for the two words, by the memo that the decimals' choices have, which
  now keeps nothing outside an open call or under a probe.
- The triples are of 12 values and a null, and three widths. The coverage table has each of the six
  forms at each precision, for each type: 36 rows, and 72 lines of `skips.tsv` for
  `validityByWidth=false` and `lanesOverride=16`, derived from the code as part c's, with two more
  for each of two query tests, in which nothing fuses there.
- The harness's ANSI form writes each nanosecond row in the arm of a `CASE` too, beside the column
  of its precision. The deepest second word, of `timestampadd(NANOSECOND, i, n7)`, is 15 levels
  there, one under the depth that a tree with a `SMALLINT` lane may have.
- vechrono has the form in its benchmarks alone (`NanosFormsState.choose`), not in its API. It was
  followed and not copied there.

The claims are `if`, `nullif`, `nvl2`, `when`, `greatest` and `least` for the two types, which wait
for the regenerated `coverage.json` as part c's do. With part c's they make 62 of 65 pairs of
`ntz_ns` and 61 of 64 of `ltz_ns`, by a simulated `coverage.json`.

### 5.6 Part f: the hashes

**Branch:** `varka-699f-hash` from master after 699a merged.

`word` answers one word a child, so the fold takes a list of words; a nanosecond child gives `m`,
then `n` widened to an int, which is what `hash(l, s)` gives. **Tests:** both hashes against Spark
over the values, alone, twice and between other children, with nulls. The kernel's shape equals that
of the same hash over a bigint and a smallint column. **Planted fault:** the words swapped. **Done
when** both fuse and prediction 1 is scored.

**Built on 31 December 2026** on `varka-699f-hash`, over parts d and g, whose suites it extends. It
is as planned but for the second word's width: a column's is loaded at the int width at once, not
widened to a long and cut back, since only then is the tree that of `hash(l, s)`.

**Prediction 1** is a test: `VarkaNanosCompilerSuite` compares the outputs and literals of the two
compilations, for both hashes, and the bytes the emitter writes for each. CI's first run scores it.

vechrono has no hash, so there is nothing of the library's to compare with.

### 5.7 Part g: the seconds with their fraction, and `hour`

**Branch:** `varka-699g-second` from master after 699a merged.

3.4, for both families, and coverage rows for `hour`. **Tests:** the ends of a minute before and
after 1970, with a second word of 0 and 999; precision 7, 8 and 9, all `DECIMAL(11, 9)`; `LTZ` in a
zone whose offset has seconds; `extract(HOUR)` and `hour` give one shape. **Planted fault:** the
second word added before the multiplication. The library's day is `ClockFields`'s, ours the
microsecond kernel's own, so the results are compared and not the code. **Done when** `extract` and
`hour` fuse; row 673 has the rest of the fields.

**Built on 31 December 2026** on `varka-699g-second`, over part d, whose allocation suite and family
text it extends. `VarkaNanosCompiler` holds the form and `VarkaDecimalCompiler` one arm. `hour` was
fused by part a2, and `extract(HOUR)` is now held to the same kernel, which reads the first word
alone. It differs from the plan above in these places:

- The coverage rows of `hour` are row 673's, whose suites hold every field; none is added here.
- The arms of `VarkaTimeCompiler` and `VarkaZoneCompiler` stay the microsecond type's. This class
  asks the switch of the same family for each kind.
- vechrono's `secondParts` takes the minute away by one division and its multiplication by halves.
  Ours goes by the day, as the microsecond kernel does, so that a query with both shares the node.
  The answers are one.
- A null test of it, or a `coalesce` with it before the last operand, still declines, as the
  microsecond type's does: `VarkaDecimalCompiler.valid` has no arm for either.
- At two long lanes on x86 it fuses, as the microsecond type's does. Its timing is owed there and
  at 256 bits, in `VarkaTimestampNanosFieldsBaselineBenchmark`.

### 5.8 Part h: a filter keeps the struct

**Branch:** `varka-699h-filter` from master after 699a merged.

`filterCompact` takes a tagged struct: the long child by `compactLongs`, the short one by the typed
copy, each with the struct's bitmap, and the struct's from the first. **Tests:** the filter is on an
int column, so part d is not needed: nothing, one row, half and all kept; nulls; a projection above
the filter is served by its kernel, counted. **Planted fault:** a child's own bitmap read. **Done
when** no batch of that query falls back.

**Built on 31 December 2026** on `varka-699h-filter`, over parts a, a2, b and n. Part a2 had already
made the filter keep the struct, a row at a time; this part makes the copy of the microseconds the
vector one of a bigint column, and copies the nanoseconds one kept row at a time from buffer to
buffer. It differs from the plan above in one place: the bitmap is computed once, by the first copy,
and handed to the struct and to both inner vectors, where the plan had each child's copy compute it.
The timing is owed: the two filters of `VarkaTimestampNanosBaselineBenchmark` keep about half of
their rows, and need part d.

### 5.9 Part i: epoch nanoseconds, split

**Branch:** `varka-699i-epoch-nanos` from master after 699a merged.

3.9's first half: `NanosSplitOps.split`, one loop over a batch, in calls of the Vector API with a
scalar tail; the runner's scratch gets a long and a short buffer. **Tests:** every value of 662's
E21 cases, both ends of a long among them, at each precision, against `ArrowColumnVector`; both
vector classes; a column whose class changes from one batch to the next; `hour(ts)` over two batches
of different years, in a zone with changes. **Planted faults:** a truncating division; the floor to
the precision left out; the split after the range pass. **Done when** each form of parts a to g
gives the row path's answer over such a batch, and no batch of the test falls back.

### 5.10 Part j: the conversions and the option

**Branch:** `varka-699j-convert` from master after 699a and 662d merged.

3.5 and 3.6: `NanosEdges` with its trees; `nanosForm` by `ADDING_AN_OPTION.md`'s eight steps, reason
`REFERENCE` until part q; one check more in `nanos_representations.smt2`, for a pick at the ends. No
IR node, so no switch over the IR and none of the registry suites change. Nothing but the tests
builds the trees yet.

| test | the failure only it catches |
| :--- | :--- |
| each edge over its cases of 662d and a million random values, against `Math.floorDiv` | a wrong unit or a wrong half of the split |
| the first word one outside each end of each range | a guard off by one |
| there and back by R3 and by R4, at the least and the greatest long | the pick's claim of 3.5 |
| at lane overrides of two, four and eight | a width's own slip |
| the calls and bytes of each edge, recorded | 3.7's item 4 |

**Planted faults:** the remainder taken by the wrong unit; `floor` as a truncation. **Done when**
both solvers hold the file and the default moved no committed byte.

### 5.11 Part k: R3's kernels

**Branch:** `varka-699k-seconds` from master after 699e, 699f, 699g and 699j merged.

Under `SECONDS`, `parts` of a column becomes E13 of its words, and each class computes on `s` and
`f`: `NanosWords` as it is; the choices; `IN` with literals already in R3; `hour` by the second of
the day; the fraction of a second as `(s mod 60) * 10^9 + f`; the cast to microseconds and the
hashes by E31. **Tests:** `VarkaNanosFormSuite` runs the suites of d to g under the form and
compares each answer with R1's; the allocation test for `least` of two columns, the heaviest. **Done
when** every class of the row answers in R3 as in R1, over the range's ends, and no batch falls back
on a pick.

### 5.12 Part l: R4's kernels

**Branch:** `varka-699l-days` from master after 699k merged.

The same with E14, `d` and `t`, both on the long lane. `VARKA-662.md` holds `d` in an int; a long
word keeps one kind of pair and costs no load, since no column of ours holds R4. The int day serves
the calendar fields, which are row 673's. **Tests and done-when** as part k's, for `DAYS`.

If 662e's order line arrives first and puts R4 before R3, k and l swap: they differ in constants.

### 5.13 Part m: comparisons, picks and guards with no mask

*Not built (1 January 2027).* By decision 15 of `PLAN.md` a form that loses at two 64-bit lanes
declines in this milestone and is made faster in milestone 10, where item 101 of `m10/SCOPE.md` has
the lowering without masks. This sheet is its design for these types. What the part would have
served, in ns a row, Spark's row path and then Varka, on an EPYC 7763 at 128 bits, one run
(`VarkaTimestampNanosBaselineBenchmark-jdk25-runner-epyc7763-kernels-128bit-results.txt`):

| form | no nulls | one row in ten null | so |
| :--- | ---: | ---: | :--- |
| a filter `nt < nt2` | 75.8, 76.7 | 76.1, 76.8 | declined already, by `TWO_LANE_CONDITION` |
| a filter `ts < ts2` | 80.3, 80.3 | 76.6, 76.7 | the same |
| `least(nt, nt2)` | 91.8, 74.6 | 93.9, 89.4 | stays fused |
| `least(ts, ts2)` | 94.1, 82.1 | 93.8, 90.3 | the same |
| `CASE WHEN nt < nt2 THEN nt ELSE nt2 END` | 84.5, 63.7 | 90.4, 88.0 | the same |
| the same over `ts` | 87.3, 67.6 | 92.3, 89.1 | the same |

- **The choices stay fused.** The owner decided on 1 January 2027 that the temporal choices that
  lose a little at two lanes under a consumer of rows stay in Varka, on the never-slower gate's list.
  He was shown the microsecond types. Taking the nanosecond choices the same way is the lead's
  extension of that word by type (`VARKA-680.md` 9).
- **The null tests** serve the filters and the choices, and fall with them. None was timed alone.
- **The guards** went to row 878 with the conversions.

The sheet as it was planned:

**Branch:** `varka-699m-two-lanes` from master after 699e and 699j merged.

Under `SIGN` a comparison of two values is the sign of `nanos_less.smt2`; equality is the sign of
`(d | -d)`, complemented, with `d` the `or` of the two words' `xor`, which needs two checks more in
that file. A pick is `b ^ ((a ^ b) & (sign >> 63))`. All of these are trees of `BitOp` and wrapping
sums, which exist. One node is new, `SignCond`, a condition that is true where a long is negative,
for a filter: its word is the signs' bits gathered by an `and` and an OR reduction. `hostRefusal`
lets through a condition built of it and of null tests, and one beside a condition of another type
stays refused. The window guards of part j take the sign form that `nanos_guards.smt2` proves.

**The null tests need a form too.** Spark adds `IS NOT NULL` for each nullable operand of a filter,
so `nt < nt2` arrives as three conjuncts, and a refused null test keeps the filter on the row path.
In a filter its word is the bitmap's own, so the conjunction is an `and` of words. In a choice it is
needed as a sign: `0 - (w & {1, 2})`, with `w` the group's bits broadcast, is negative where the bit
is set.

`SignCond` is a new IR record, so the part runs the suites that walk every sealed type:
`VarkaWithChildrenSuite`, `VarkaLaneTypeSuite`, `VarkaEmitterBudgetSuite`, `VarkaReproductionSuite`,
`VarkaEmitCostSuite` and `VarkaIrFuzzSuite`.

**Tests:** the suites of d and e under `SIGN` at two, four and eight lanes; all of them over
nullable and null-free columns; the allocation test at 128 bits, which is what fails before; the
refusal of a mixed filter. **Planted faults:** the borrow left out; an unsigned shift for the
arithmetic one. **Done when** no kernel of parts d and e leaves a mask in Java at two lanes, by the
inlining log.

The default waits for no reading of row 662: a mask there is a Java loop that allocates. Part p's
128-bit run can still turn it.

### 5.14 Part n: the long division with no mask

**Branch:** `varka-699n-long-divide` from master.

`HALF_FIRST`, a second lowering of `ConstDivide` on the long lane, for a dividend that is not
negative and under 2^51: half a divisor off, the product by the reciprocal, a rounding, and no
correction. `floorDivUnit`'s dividend is such, and so is every division of a time of day;
`floorDivLong`'s can be negative, so under the option it adds a bias as `floorDivUnit` does. A
division whose dividend is not known to be so keeps the old form. It serves the microsecond fields
too, so nothing of it is about nanoseconds.

**Tests:** for each divisor the engine uses, every multiple's neighbours at both ends of the range
and a million random values; at two, four and eight lanes; the allocation test for `hour(ntz)` at
128 bits. **Planted faults:** the half left out; a bound one power too wide. **Proof:** the margin
for each divisor, in `long_divide.smt2`. **Done when** the default moved no byte and no mask is left
in the option's loops.

**The default at two lanes** (1 January 2027, on `varka-699h-half-first-default`). Two runs on the
EPYC 7763 at 128 bits timed the microsecond fields with `HALF_FIRST`, and one had timed them with
`CORRECTED`; `results/VARKA-699-half-first-128bit.txt` has every section. ns a row, Spark's row path
and then Varka:

| section | `CORRECTED` | `HALF_FIRST` | again |
| :--- | ---: | ---: | ---: |
| `hour(ts)`, UTC | 62.2, 70.0 | 65.9, 18.2 | 71.2, 17.1 |
| `hour(ts)`, `+01:00` | 63.7, 95.8 | 61.9, 47.3 | 65.5, 54.2 |
| the same, one row in ten null | 61.5, 116.5 | 60.5, 66.8 | 64.4, 68.7 |
| `hour(ntz)` | 60.9, 68.0 | 63.8, 12.6 | 64.5, 12.5 |
| `extract(SECOND FROM ts)`, Los Angeles | 92.7, 140.4 | 92.1, 93.7 | 98.0, 95.5 |
| `extract(SECOND FROM ntz)` | 67.6, 152.3 | 70.8, 95.4 | 70.9, 97.3 |
| `minute(t)` of a `TIME` | 44.4, 60.5 | 44.0, 11.8 | 43.7, 11.2 |

`longDivide` gets a third value, `AUTO`, which is the default. `VarkaDivisionLowering.longDivideForm`
resolves it where a kernel is emitted, as `wideForm` does for `wideConversionForm`: `HALF_FIRST` at
two baked long lanes where the level is below AVX512DQ's or unknown, `CORRECTED` elsewhere. A named
form wins. An x86 session at 128 bits without AVX512DQ has the unknown level, so that level counts.

- **AVX2 at 256 bits** would be one constant, `AUTO_HALF_FIRST_MAX_LANES`, 2 to 4. No run has timed
  `HALF_FIRST` there. On Arm the one run drew a Neoverse V3, which has no run with `CORRECTED`.
- **One long lane,** which takes `-XX:MaxVectorSize=8`, bakes no count and keeps `CORRECTED`. So
  `minute` and `second` of a timestamp still decline there, as under an explicit `CORRECTED`, by
  `TWO_LANE_MINUTE_REASON`. The compiler asks `halfFirstAtTwoLanes` of the width that the plan
  carries, not of its own JVM's, so that the driver and the executors decline alike.

*What the division's masks had sent to the row path.* All are for an x86 host of two long lanes
without AVX512DQ. A kept decline is settled by one run of the class named, with
`-XX:MaxVectorSize=16 -Dspark.sql.codegen.varka.declineTwoLaneConditions=false`.

| declined | its reason now | so | the run |
| :--- | :--- | :--- | :--- |
| `minute`, `second` of a timestamp, those of 7 to 9 digits too | gone: the steps of `hour`, which won, and the division by 60 that `minute` of a `TIME` has | lifted, by that inference | `VarkaTimestampFieldsBaselineBenchmark`, `VarkaTimestampNanosFieldsBaselineBenchmark`, the refusal on |
| the same of a `TIMESTAMP` in a zone of one offset other than zero | the guard of the sum is a mask, with which `hour` loses over nulls | kept, never timed with `HALF_FIRST` | `VarkaTimestampFieldsBaselineBenchmark`, its sections under `+01:00` |
| `time_bucket` by a part of a day or whole days | half gone: a checked difference, whose test is a mask, stays | kept | `VarkaTimestampFieldsBaselineBenchmark`, `VarkaTimestampNtzArithmeticBaselineBenchmark` |
| `time_bucket` by months from an origin with a time of day; `date_trunc` under a day | the measurement was `time_bucket`'s | kept | no section of the first; `VarkaTimestampZoneFunctionsBaselineBenchmark` has `HOUR` |
| `unix_seconds`, `unix_millis` | gone | kept, never timed | `VarkaTimestampBaselineBenchmark` |
| `timestamp_nanos` | gone | kept, never timed | `VarkaTimestampNanosBaselineBenchmark` |
| `CAST(ts AS BIGINT)` | gone; a narrower type's range guard is a mask | kept, never timed | `VarkaTimestampCastsBaselineBenchmark` |
| a cast to a `TIME` of fewer digits, `dt / 24`, `CAST(dt AS INTERVAL HOUR)` | measured with the division's masks | kept | `VarkaTimestampNtzFieldsBaselineBenchmark`, `VarkaDayTimeIntervalBaselineBenchmark` |
| `months_between` | its rounding has masks of its own | kept | none needed |

`extract(SECOND)` of a microsecond timestamp fused and now declines there. That replaces the branch
`varka-689n-settled-declines`, whose other two declines, `minute` and `second` of a `TIME`, the
default makes needless.

**`extract(SECOND)` of 7 to 9 digits declines there too** (`varka-699m-two-lane-seconds`, 1 January
2027). Its `DECIMAL(11, 9)` is stored by the same rearranges. One run timed it at 128 bits, before
the default above (`VarkaTimestampNanosFieldsBaselineBenchmark-jdk25-runner-epyc7763-kernels-128bit-results.txt`):

| section | no nulls | one row in ten null |
| :--- | ---: | ---: |
| `extract(SECOND FROM nt)` | 90.0, 163.9 | 92.4, 148.7 |
| `extract(SECOND FROM ts)`, Los Angeles | 120.9, 154.1 | 115.3, 156.0 |

*What to expect without the division's mask* is an estimate. The microsecond twins lost 43 to 59 ns
with it. Taken off here, `nt` comes to about 108 and 105, and still loses. `ts` comes to about 108
and 97, a gain of a tenth to a fifth in that zone; under UTC Spark's own time is some 30 ns less, by
`hour`, and there it would lose. Row 879's steps change none of this: they serve `second`, which for
these types is the microsecond type's own field, and not the fraction, which keeps its divisions.

So both kinds decline, by one test in `VarkaNanosCompiler.secondsWithNanos`. To fuse one again, that
test excepts it by `instant`, and its line goes from the benchmark's `TWO_LANE_REFUSED`. The run is
`VarkaTimestampNanosFieldsBaselineBenchmark` with the two flags above.

*Faults planted by hand before the merge,* and the test each must fail: the refusal taken out of
`secondsWithNanos`, and the refusal without its test of the level, both in
`VarkaNanosCompilerSuite.secondsAtTwoLanes`; the refusal for one kind alone, in the same test and in
`VarkaTwoLaneDefault128Suite.fractionDeclines`.

*Why two sections still lose.*

- **`extract(SECOND)`** divides as often as `hour`, and `hour(ntz)` takes 12.6 ns. The rest, over 80
  ns, is the store: `VarkaBodyEmitter.emitInterleavedStore` makes the 16-byte slots of a
  `DECIMAL(8, 6)` by two `rearrange` calls of two vectors each, which C2 does not lower at two lanes
  of an EPYC 7763 (`skills/vector-api-and-width.md`), and `selectFrom`, the other form, neither. It
  needs a store with no such call: at two lanes a slot is one value and its sign, so two scalar
  stores a row are the first to try.
- **`+01:00`.** `VarkaZoneCompiler.plusMicros` puts a `GuardedRange` under the sum, which refuses a
  value within a day of a long's ends. Its test is a mask. The guard and the sum cost 29 ns without
  nulls and 51 with them, over the same field under UTC. It needs the guard by sign of the branch
  `varka-689m-maskless-guards`. `hour` stays, as it gains without nulls. `minute` and `second`
  divide once more and were not timed, so they decline by `TWO_LANE_FIXED_ZONE_MINUTE_REASON`. The
  run that would lift it is `VarkaTimestampFieldsBaselineBenchmark` with the two flags above, if
  both win under `+01:00` with nulls and without.

*What a faster form would change.* `vechrono` measures clock fields made with no divide, conversion
or mask (`ClockForms`, on its branch `vechrono-clock-halves`): products of 32-bit halves, or one
product of doubles, for the field and not for the quotient. Taken here, they would be a lowering of
the whole field, `hour` to `second`, chosen beside `longDivide`. They would make these kernels
faster, and neither the decimal store nor the guard.

### 5.15 Part o: epoch nanoseconds as they are

**Branch:** `varka-699o-one-long` from master after 699e, 699g, 699i and 699j merged.

3.9's second half. The compiler gives the plan a twin whose nanosecond columns are one long each,
and the evaluator takes the twin where every nanosecond column of the batch is a nanosecond vector
of precision 9; a batch that mixes them takes the split. In the twin: a comparison is one compare, a
choice one pick, `IN` one compare a literal; the cast to microseconds, the fields, the hashes and
every stored value go through E21. A literal outside R2's range makes the entry's twin decline, and
the split serves it.

**Tests:** the suites of parts a to g over such batches, both ends of a long among the values; a
query whose batches change class; a literal of the year 3000. **Planted faults:** the twin's literal
in microseconds; the twin taken at precision 7. **Done when** each class answers as the row path
from the column itself, with no batch split at precision 9.

### 5.16 Part p: the measurement's sections

**Branch:** `varka-699p-benchmark` from master after 699l, 699m, 699n and 699o merged.

Row 655's four classes time each form unfused. The fused forms get their gates, and a new class,
`VarkaTimestampNanosFormsBenchmark`, times each class of operator under each `nanosForm`, from the
cache and from epoch nanoseconds, with and without nulls. Dispatched on the EPYC 7763 at 256 bits
and, with `-XX:MaxVectorSize=16`, at 128; the AVX-512 runs keep whatever CPU they draw. **Done
when** the results are committed for each built form at both widths.

### 5.17 Part q: the defaults

**Branch:** `varka-699q-defaults` from master after 699p, 699r, 699s and 662e merged, or r and s
dropped. It comes last but one, so that the table can name `ONE_LONG` and `SCALAR`: the class of
part p first runs again with the forms r and s added.

`AUTO` becomes the rule's table, `default` lines by class and width; where one default is named, the
AVX-512 reading decides. The reason in the option's table becomes `MACHINE`. The kernels are then
held to the study: a default that runs slower than R1 there by more than the band of 1.3 goes back
to R1, with the row in the outcome. `longDivide` has its default at two lanes already (5.14).

### 5.18 Part r: R2 over Spark's parts

**Branch:** `varka-699r-guarded-long` from master after 699o and 662e merged.

For the classes on the rule's `r2` line: E12 at each column behind its window, then part o's twin. A
batch with a live value outside it takes the row path by the status that exists, and is counted.
**Tests:** each end of the range and one step outside, live and null; a query over a year outside it
gives Spark's rows with every batch counted as declined. **Done when** the rule's classes answer as
the row path. If the line is empty, the part is dropped and the outcome says so.

### 5.19 Part s: the scalar bodies

**Branch:** `varka-699s-scalar` from master after 699m and 662e merged.

3.10, for the classes and widths whose default line names one, read after part m's and row 698's
verdicts. *One class is built, by the outcome below.* **Tests:** the suites of parts d to g with `nanosForm=SCALAR`, and a filter's word written
from scalar answers. **Done when** such a class runs inside a kernel and answers as the vector
kernels do. If no line names one, the part is dropped and the outcome says so.

**The outcome** (1 January 2027). The rule's lines name a scalar body for six classes. One is built, the last, and it lost in a kernel:

| class, bits | the plain loop, the vector loop, ns a value | why not |
| :--- | ---: | :--- |
| comparison, 128 | 0.584, 1.505 | the filter declines there (5.13), and decision 15 leaves its speed to milestone 10 |
| choice, 128 | 1.124, 1.837 | stays fused, on the gate's list (5.13); its speed is milestone 10's |
| clock, 128 | 1.885, 3.191 for the second | `hour` is a tie, 1.761 and 1.862; `extract(SECOND)` declines (5.14), for its store and not for its arithmetic |
| truncation, 128 | 1.733, 2.895 | `date_trunc('DAY', nt)` is no slower than the row path: 66.4 and 53.1, with nulls 72.3 and 71.6; over `ts` it declines |
| chain, 128 | 2.527, 5.449 | no expression here has the class |
| cast to microseconds, 512 | 0.071, 0.094 | built, and slower in a kernel, so not the default: see below |

The loops are those of `results/VARKA-662/nanos_representation_costs.tsv`, the sections those of
`VarkaTimestampNanosFunctionsBaselineBenchmark-jdk25-runner-epyc7763-kernels-128bit-results.txt`.

**The cast to microseconds at 512 bits is built, and is not the default.** On 1 January 2027 the owner held to his
answer of 28 November 2026, a scalar body wherever one wins. It is the one class of this part, on
the branch `varka-699s-scalar-cast`, with the option `nanosForm` cut to what the cast needs. The hand
loop is 1.32 times as fast, a fortieth of a nanosecond a value, and its two runs' pairs lie between
1.25 and 1.39, on each side of the band of 1.3. It is a loop over arrays, and no run has timed the
cast in Varka at 512 bits, so the run below had to confirm the default. It did not.

*The option.* `nanosForm` is `PARTS`, the vectors; `SCALAR`, a plain loop over the whole batch, a
row at a time (`VarkaScalarCopy`); or `AUTO`, which is `SCALAR` at eight long lanes and `PARTS`
elsewhere. Row 878 adds its forms as further values. No session setting selects it.

*Its scope.* The cast's kernel is a copy of one long column, and a kernel's tree has no SQL type. So
`unix_micros` of any timestamp, which is the same tree, has the same kernel and takes the same form. A
kernel with any other output keeps its vectors: a cast to fewer digits also stores the second word.
The driver writes the validity of such a copy for the whole batch, and a null row's value is
undefined, so the scalar loop reads no mask.

*Its warm-up.* A warm-up tells a compiled kernel by the vector boxes that stop, and this loop has
none, so it would be released interpreted at its first probe. A kernel that allocates nothing at that
probe is now called `SPIN_CALLS` times first, past every threshold of C2's.

*The bound, set before the run.* `VarkaNanosFormBenchmark` times the kernels alone at 512 bits, with
the same loop over arrays and `MemorySegment.copy` beside them. `AUTO` becomes the default if at 4096
rows the best time of `PARTS` is at least 1.3 times that of `SCALAR` in two runs.

**The run** (1 January 2027, GitHub Actions run 53213522658 of `MaxGekk/spark`, an EPYC 9V74 with
AVX-512, `VarkaNanosFormBenchmark-jdk25-runner-epyc9v74avx512-results.txt`). Best times in ms, for the
same number of rows in each column:

| | 512 rows a call | 4096 rows a call |
| :--- | ---: | ---: |
| the kernel, `PARTS` | 24 | 42 |
| the kernel, `SCALAR` | 61 | 61 |
| the plain loop over two `long[]` | 21 | 39 |
| `MemorySegment.copy` | 19 | 40 |

**The outcome: the default stays `PARTS`.** The scalar kernel takes 1.5 times as long as the vectors
at 4096 rows and 2.5 times at 512. Both runs had to pass, so one settles it. Nor is there another
form to build: the loop over arrays and the bulk copy are 1.14 and 1.26 times as fast as the vectors
at 512 rows, and 1.08 and 1.05 times at 4096, under the band at both.

*The reason is not known; one is likely.* The run shows that the same loop is fast over arrays and
slow over native memory, and no more: it kept no assembly. A likely cause is that C2 makes no vectors
of the kernel's loop, since it cannot prove that two native addresses do not overlap
(`MemPointer::get_aliasing_with` in HotSpot's sources of JDK 25). A run with `-XX:-UseSuperWord`
would test it: the time of `SCALAR` would not move, and that of the loop over arrays would rise.

**What `nanosForm` is still for: nothing, and the recommendation is to remove it.** `SCALAR` loses,
and `AUTO`, which takes it at 512 bits, loses there with it. No session selects either, and the
option matrix runs a configuration for each. The two plans that could read it do not need it:

- *Milestone 15*, scalar loops inside kernels, names it as one of two such loops that exist, and
  reads nothing of it. By its own scope it replaces no vector form at 256 or 512 bits, and adds no
  option without a reader. It asked for this benchmark, and has its answer: a plain loop over native
  memory copies a long in about 0.23 ns. That is a copy, and says nothing of a loop that computes.
- *Row 878* would add its three forms as values. It can bring the option with the first of them.

With the option go `VarkaScalarCopy`, its suite, its benchmark's `SCALAR` arm and its entries in the
matrix's lists. The results file stays. The warm-up's rule for a kernel that makes no vector boxes
has no other user today, so it goes too. Milestone 15 will need it for its first loop without
vectors, and finds it in the commit "Warm a kernel that makes no vectors past C2's thresholds".
Nothing is removed here: that is the owner's decision.

### 5.20 Part t: the close

**Branch:** `varka-699t-close` from master after 699q merged.

A last run on master, the outcome, the predictions scored, the row's line, and what rows 673 to 675
inherit.

## 6. The measurement

Parts p and t. The rows are row 655's: `ts < ts2` as a filter, `least`, `CASE`, `extract(HOUR)`,
`extract(SECOND)`, the cast to microseconds, the hashes, and a filter below a projection. The
baseline is Spark's row path in the same run. A ratio is between the lesser means of two runs, and
under 1.3 is a tie, as in `VARKA-662.md` 4.10.

### 6.1 Predictions, registered before any kernel exists

1. `hash(ns)` and `hash(l, s)` emit the same bytes, and so do the `xxhash64` pair.
2. No kernel in R1 is over 3 KB of bytecode for two columns; every kernel in R3 or R4 that reads two
   columns has at least twice the bytes of its R1 twin.
3. In R1 no kernel of parts d to g meets a refused call at 256 or 512 bits. In R3 `least` of two
   columns does, and still allocates nothing.
4. R1 is the default of every class of this row at every width, by a win or a tie; the study's
   `chain` class has no expression here.
5. The fused filter at 128 bits is slower than the row path with masks and faster with signs.
6. Part c is the largest of parts a to i in counted lines, and none of the nine is split.

## 7. Risks

1. **An entry of two roots.** The evaluator's one root an entry is in a dozen places, and a slip
   shows as the wrong column and no error. 2.4 is the list; part b's test of mixed entries is the
   check.
2. **C2's limit.** R3's and R4's choices pass it by the library's figures. 3.7 says what is refused
   then and what would mend it.
3. **The conflicts.** Six parts side by side each touch the census, the coverage and the docs. They
   regenerate inside the merge commit, and part c merges as soon as b and d are in.
4. **Spark moves.** The types are a preview behind a switch; a sync may change the struct. Its shape
   is read through `ArrowUtils`, and part b's round trip fails on a change.
5. **The numbers come late or say little.** Parts a to p stand without them, on R1.
6. **R3 and R4 may win nothing.** They are built by the owner's answer, and then stay as arms: about
   1,550 lines and two configurations of the matrix. *1 January 2027:* it came true before they were
   built: neither is a default anywhere, and they moved to row 878 of milestone 10.

**For the owner:** nothing. What was open is settled here by the record or by the rule in force: the
second word is not checked (3.1), the choices fuse at two lanes before they are measured (3.8), R4's
day is a long (5.12), and an arriving column is computed as it is by default before its gain is
known (3.9), which is his answer of 28 November 2026.

## 8. Sequencing

Parts a and n, then b, d, f, g, h and i together, then c and e; j when 662d is in; then k, l, m and
o, then p. After 662e: r and s, then q, then t.

*1 January 2027:* row 699 goes on with m, then s, and its measurement. Row 878 takes j, then l
before k, with i and o beside them, then p, q and t.

**What rows 673, 674 and 675 need, so that they start early.** Their lines say "rows 662 and 699
first". They need one or two parts of it:

| row | entries | needs |
| :--- | :--- | :--- |
| 673 | the date and clock fields, `date_part`, `add_months`, `datediff`, the sums of a date | part a alone, which builds both casts they arrive under |
| 673 | `time_bucket` | parts a and b |
| 674 | to microseconds and `DATE`, built by part a; to `TIME` | part a; a `TIME` of 7 to 9 digits also takes the second word |
| 674 | from `DATE`, `TIME` and microseconds, and the changes of precision | parts a and b |
| 675 | `unix_seconds`, `unix_millis`, `unix_micros` | part a |
| 675 | the sums with an interval, `date_trunc`, the zone functions, `timestampadd`, `timestamp_nanos` | parts a and b |
| 675 | `timestampadd` of nanoseconds, `unix_nanos` | parts a and b, and a carry between the words, which is theirs |

All of them want part c before they claim a census cell. So row 673 and the casts down can start
when part a merges, before any number of row 662. The lead decides whether their lines should say
so.

## 9. Outcome

Parts a, a2, b, n, d, g, f, h, c and e are built; section 5 records each beside its plan. Batch 6's
first readings of them are in `VARKA-673.md`, `VARKA-674.md` and `VARKA-675.md`. Part n's form is
measured at 128 bits and is the default at two long lanes on x86 without AVX512DQ (5.14).

*1 January 2027:* left in this row are parts m and s, and the rest of the results of row 655's four
nanosecond classes. Of those results, with the kernels in, the class that reads no zone lacks its
run at 256 bits, and the fields and the casts theirs at 128. The three other forms are row 878's (section 1). Predictions 1, 5 and 6, and 3 for R1, are scored with this row; 2, 4 and the
rest of 3 with row 878.

*The same day, later:* part m is not built, part s is the cast at 512 bits alone, which lost in a kernel and is no default (5.13, 5.19), and `extract(SECOND)` of both types
declines at two long lanes without AVX512DQ (5.14). The three results that lacked are in, from runs
53084763909 and 53084791833 on an EPYC 7763, one run each; `results/VARKA-668-sections.txt` has every
section. At 256 bits all 26 sections of the class that reads no zone meet the bar. At 128 bits
`VARKA-673.md` and `VARKA-674.md` read the fields and the casts. Prediction 5 is not scored: the
filter declines with masks, and no form by signs was built. No Java ran.
