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
of them, and section 5 says of each part whether it waits for the new ones. Fourteen parts of
eighteen do not.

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
| floor division of any long by a constant | by a day of microseconds, yes: `floorDivLong` shifts out the divisor's power of two first. By 1,000 and by 1,000,000 it refuses: what is left of the dividend is past the 2^52 a `ConstDivide` is exact to | `VarkaNodeCompiler.java:1161`, `VarkaDivisionNodes.java:114` |

### 2.4 Every place that takes one column, or one output, for one vector

No compiler run finds these on the laptop, and only the first group fails to compile when missed.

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

### 2.6 Two claims of the design, tried in Python

A script of exact integers and wrapping longs, not committed, on 31 December 2026:

- **A pick needs no guard (3.5).** 200,010 values of `m`, the ends of a long among them, each to R3
  and to R4 and back with wrapping sums: every one comes back, those whose first word is outside the
  windows included. The check would have failed had the wrapped product mattered.
- **The signs of part m.** The sign of `nanos_less.smt2`, the equality of 5.13 and the pick by `and`
  and `xor`, over 106,032 pairs with second words up to each form's largest: all as the exact order.

Random values are not a proof. Parts j and m carry the proofs.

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
Then `hour`, `minute`, `second` and the date fields over it are the kernels that exist: for `NTZ` at
once, for `LTZ` by row 682's `ToLocal` over the same word. This is why rows 673 to 675 need so
little of this row (section 8).

`extract(SECOND)` is `microsOfLocalMinute(m) * 1000 + n`, a one-word `DECIMAL(11, 9)`, in the arms
beside `SecondWithFraction` of `VarkaTimeCompiler`, `VarkaZoneCompiler` and `VarkaDecimalCompiler`.

### 3.5 The conversions as nodes

One new node, `VarkaNanosNodes.NanosConvert(Edge edge, Word word, first, second)`: one result word
of one edge of `VARKA-662.md` 4.9. `Edge` holds the edge's name, the range of the first word it is
exact over, and the name of its proof. The second word's node
holds the first word's as a child, so the quotient is computed once.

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
for nothing (2.6). Part j adds the check to the proof file, which 662d does not have.

**The lowering is the library's, not `ConstDivide`'s.** E13 and E21 divide any long by 1,000,000 and
by 1,000, which `floorDivLong` refuses (2.3). E14 could use it, but `ConstDivide` corrects its
estimate by a compare, which is a mask. So the node takes `EpochUnits.floorDivide` for the first two
and `ClockFields.quotient` for the day: half a divisor is subtracted first and nothing is corrected,
and the same code serves two lanes. This is the port `VARKA-662-PARTS.md` section 8 asked for.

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

1. **No lowering here calls a method of Varka's that takes or returns a vector or a mask.** The
   conversions, the sign compare and the picks are written out. Reviewed in parts j, k, l, m.
2. **The bitmap writes stay out of the loop where they can.** For a column, a cast, a conversion or
   a hash, the output's bitmap is an AND of inputs' and `validityByBitmap`, on by default, writes it
   once a batch. A choice's bitmap depends on the condition, so its write is the last call of the
   loop: it is the one to be refused.
3. **The node counts go into `VarkaEmitBudget`.** `NanosConvert` gets a weight of its own, from part
   j's measured bytes and calls. The budget never splits inside one output, so an R3 choice of two
   columns, two divisions and more, is one group and is near the limit by the figures above. If it
   passes it, the two roots go to two groups, each computing the condition again.
4. **Each kernel part has a test** that its heaviest kernel, once compiled, allocates under one byte
   a row, at 512, 256 and 128 bits. Row 693's part b has the form of it.

### 3.8 Two long lanes on x86

C2 has no instruction for a mask of two 64-bit lanes there (`VarkaKernelPlan.java:484`). What each
kind of kernel does until part m, and after:

| kernel | before part m | after |
| :--- | :--- | :--- |
| loads, stores, the cast to microseconds, the hashes, the conversions | no mask: as at other widths | the same |
| `hour`, `extract(SECOND)` | as the microsecond type's: they fuse, with the division's mask in Java | the same; `minute` and `second` decline without AVX512DQ by the reason that exists (`TWO_LANE_MINUTE_REASON`) |
| a filter over nanosecond columns | refused by the rule that exists, `TWO_LANE_CONDITION` | a comparison of two values as a sign word: fuses under `nanosTwoLanes=SIGN` |
| `greatest`, `least`, `IF` and `CASE` | fuse, with masks in Java, as the microsecond timestamps' do | a comparison's sign picks by `and` and `xor` |
| anything with a window guard | the entry declines at compile, with a reason that names this row | the window's sign form of `VARKA-662.md` 4.3 |

The choices are admitted before they are measured because the rule in force refuses only what was
measured slower than the row path (`VarkaKernelPlan.hostRefusal`, its Javadoc). Part n measures
them.

### 3.9 A column that arrives as epoch nanoseconds

A plan is compiled before its batches are seen, and the vector's class is a batch's fact. So the
door is `VarkaEvaluatorBase.isArrowBacked`, which the projection and the filter share: for a column
of the two types it also takes a `TimeStampNanoVector` or a `TimeStampNanoTZVector`. The two derived
kinds of 3.1 are then computed: one pass splits the longs into the runner's scratch, by E21, floored
to the type's precision as `ArrowColumnVector.java:952` floors. Every kernel of this row serves the
column from that day, with no second kernel and no range limit.

The owner's answer is that the column is admitted *as it is*, computed in R2. That is a second
kernel of the same plan, chosen by the batch's vector, and part p builds it for the classes where
the rule's arriving lines say it gains. No source hands a kernel such a column today, so tests build
the batches.

### 3.10 The scalar bodies

Where the rule's default is a scalar body, the kernel runs one row at a time inside the fused
method's own loop. The emitter has such a loop: the scalar strip that calls a library function a row
(`VarkaStripEmitter`), with its scratch, tail and validity, for doubles only today. Part q gives it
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
| `NanosWords`, `VarkaNanosNodes`, `VarkaNanosLowering`, `NanosSplitOps` | `codegen/varka/` |
| `VarkaTimestampNtzNanosConformanceSuite`, `VarkaTimestampLtzNanosConformanceSuite` | tests, `codegen/varka/` |
| `VarkaNanosCompilerSuite`, `VarkaEmitterNanosSuite`, `VarkaNanosFormSuite`, `VarkaNanosTwoLanesSuite` | tests, `codegen/` and `codegen/varka/` |
| `VarkaTimestampNanosSuite`, against Spark's rows over the cache | tests, `sql/core` |

Changed: the places of 2.4, each in the part that needs it. A new family switch, `NANOS`, names the
compiler for a kernel failure.

## 5. The parts

Counted lines are estimates; each part is under 1000 and stops to split at 900.

| part | what | lines | after | waits for a timing | can start now |
| :--- | :--- | ---: | :--- | :--- | :--- |
| a | the struct in: two inputs, null tests, the cast to microseconds | 800 | - | no | **yes** |
| b | the struct out: two roots, `coalesce`, `ifnull`, `nvl` | 750 | a | no | after a |
| c | the conformance suites, the coverage, the census claims | 850 | b, row 661 whole | no | after b |
| d | comparisons, `IN`, `between`, `equal_null` | 650 | a | no | after a |
| e | `IF`, `CASE`, `nullif`, `nvl2`, `greatest`, `least` | 600 | b, d | no | after b, d |
| f | `hash`, `xxhash64` | 250 | a | no | after a |
| g | `extract(SECOND)`; `hour` proved over the first word | 400 | a | no | after a |
| h | a filter keeps the struct an Arrow vector | 400 | a | no | after a |
| i | epoch nanoseconds in, split | 600 | a | no | after a |
| j | the conversion nodes and the option | 950 | a, 662d | no | after a, 662d |
| k | R3's kernels | 850 | e, f, g, j | no | after j |
| l | R4's kernels | 700 | k | no | after k |
| m | two lanes with no mask | 850 | e, 662d | no | after e |
| n | the measurement's sections | 500 | l, m | no | after l, m |
| o | the defaults | 350 | n, 662e | **yes** | no |
| p | R2's kernels, and epoch nanoseconds as they are | 950 | i, j, 662e | **yes** | no |
| q | the scalar bodies | 900 | m, 662e | **yes** | no |
| r | the measurement read, and the row closed | 300 | o, p, q | **yes** | no |

**Side by side.** After a: b, d, f, g, h and i touch different compilers and different halves of the
evaluator, so up to six agents. j starts as soon as 662d merges. k then l, not together: one file.
The longest chain without a number is a, b, e, k, l, n.

**Row 662d and row 661.** The type ids are on master. `nanos_representations.smt2`,
`nanos_guards.smt2` and `nanos_less.smt2` are on branch `varka-662d-r` alone, and the census's
`[nanos]` section is row 661's part c. Neither is on master as this is written.

Common to every part: the reference semantics in `VarkaReference` for a node it adds; the family
switch; a run of the query suites of row 655, whose forms the part fuses change from `Fusion.NONE`
in the same pull request; and `dev/varka_regen_generated.sh --all` on GitHub for the files named.

### 5.1 Part a: the struct in

**Branch:** `varka-699a-struct-in` from master.

`Admission.AsParts`; the two kinds, with their lane; `derivedRef` by the kind's lane; the evaluator,
the runner, the capture and the range pass each read a child with the struct's validity;
`VarkaNanosCompiler.parts` for a column, a literal, a null and a widening cast; `IS NULL`, `IS NOT
NULL`; the cast to the family's microsecond type. `hour(nt)` fuses here by itself.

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
from child 0. **Generated:** `types.tsv`, `fuzz/types.tsv`, coverage rows of the null tests and the
cast, `emitted_bytes.json`, `width_audit.json`, the docs table. **Options:** none. **Matrix arms:**
none new; the core configurations. **Benchmark:** none; row 655's forms that fuse are marked.
**Compared with:** nothing, no arithmetic. **Done when** Build and the matrix are green, both casts
and both null tests fuse over both types, and the emitted bytes of every older shape stand still.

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

**Planted faults:** the struct's bitmap not copied; the two destinations swapped in type.
**Generated:** as part a. **Options, arms, benchmark:** none new. **Done when** the three functions
fuse over both types, and the round trip gives Spark's rows.

### 5.3 Part c: the conformance suites and the census

**Branch:** `varka-699c-conformance` from master after 699b merged.

The contract holds a type's values in a `long[]`. A decimal's are indices into `decimalSlots()`; the
nanosecond types take the same way, `nanosSlots()`, 52 values: the microsecond suite's, each with a
second word of 0, 1 and 999 where they fit, and pairs that differ in the second word alone. The pair
form is `x < y`, as a decimal's is, since Spark rejects `x - y` over the types. The registry's
`Conformance` becomes the two suites. Casts and operators not built are owed to rows 673 to 675 by
the lines the census has. Columns `nt`, `nt2`, `ns`, `ns2` join the coverage table and the two
fixtures that must build them.

The census claims, for the parts merged by then: `isnull`, `isnotnull`, `coalesce`, `ifnull`, `nvl`.
Each later part flips its own.

**Tests:** the two suites; question 1 of 2.5 first. **Generated:** `census.tsv`, `casts*.tsv`,
`coverage.json`, `width_audit.json`, the docs. **Done when** both suites are green in Build, and the
check fails on a planted claim.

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
first word. **Matrix arms:** none new. **Compared with** `NanosFormsBenchmark.lessParts`, its
arithmetic. **Generated:** as part a, and `census.tsv` for nine entries. **Done when** the nine
entries and `equal_null` fuse at four lanes and more, and a filter at two lanes on x86 is refused by
the existing reason.

### 5.5 Part e: the choices

**Branch:** `varka-699e-choice` from master after 699b and 699d merged.

`Parts` of `If`, `CaseWhen`, `Greatest`, `Least`; `nullif` and `nvl2` are Spark's rewrites into
them. One condition node for the two picks. `greatest` skips nulls, so its condition is the pair
compiler's of the decimals, with a word more.

**Tests:** all pairs and triples of ten values with nulls, against Spark's rows; a `CASE` with no
`ELSE`; a choice as the operand of a comparison and of the cast to microseconds; the emitted loop
computes the condition once. **Planted faults:** the second word picked from the other arm; a tie of
the first word decided by the first operand. **Compared with** `chooseParts` and
`choosePartsNarrow`: the second blends in shorts, which our second word cannot (2.3), so if 662e
finds the narrow form faster by the band, a short choice in a long kernel is a follow-up and not
this row's. **Generated:** as part d. **Done when** the choices fuse, and the allocation test holds.

### 5.6 Part f: the hashes

**Branch:** `varka-699f-hash` from master after 699a merged.

`word` answers one word a child, so the fold takes a list of words; a nanosecond child gives `m`,
then `n` widened to an int, which is what `hash(l, s)` gives. **Tests:** both hashes against Spark
over the values, alone, twice and between other children, with nulls. The kernel's shape equals that
of the same hash over a bigint and a smallint column. **Planted fault:** the words swapped.
**Compared with** nothing: the library has no hash. **Done when** both fuse and prediction 1 is
scored.

### 5.7 Part g: the seconds with their fraction, and `hour`

**Branch:** `varka-699g-second` from master after 699a merged.

3.4, for both families, and coverage rows for `hour`. **Tests:** the ends of a minute before and
after 1970, with a second word of 0 and 999; precision 7, 8 and 9, all `DECIMAL(11, 9)`; `LTZ` in a
zone whose offset has seconds; `extract(HOUR)` and `hour` give one shape. **Planted fault:** the
second word added before the multiplication. **Compared with** `secondParts` and `hourParts`; the
day is `ClockFields`'s, ours the microsecond kernel's own, so the results are compared and not the
code. **Done when** `extract` and `hour` fuse, their census cells are claimed for row 699's part,
and row 673 has the rest.

### 5.8 Part h: a filter keeps the struct

**Branch:** `varka-699h-compaction` from master after 699a merged.

`filterCompact` takes a tagged struct: the long child by `compactLongs`, the short one by the typed
copy, each with the struct's bitmap, and the struct's from the first. **Tests:** nothing, one row,
half and all kept; nulls; a projection above the filter is served by its kernel, counted. **Planted
fault:** a child's own bitmap read. **Benchmark:** row 655's filter form `nt@ < nt2@` covers it.
**Generated:** none. **Done when** no batch of that query falls back.

### 5.9 Part i: epoch nanoseconds, split

**Branch:** `varka-699i-epoch-nanos` from master after 699a merged.

3.9's first half: `NanosSplitOps.split`, one loop over a batch, in calls of the Vector API with a
scalar tail; the runner's scratch gets a long and a short buffer. **Tests:** every value of 662's
E21 cases, both ends of a long among them, at each precision, against `ArrowColumnVector`; both
vector classes; a column whose class changes from one batch to the next. **Planted faults:** a
truncating division; the floor to the precision left out. **Compared with** `SplitNanos` and
`convertOneLongToParts`. **Options:** none. **Done when** each form of parts a to g gives the row
path's answer over such a batch, and no batch of the test falls back.

### 5.10 Part j: the conversion nodes and the option

**Branch:** `varka-699j-convert` from master after 699a and 662d merged.

3.5 and 3.6. `NanosConvert` with its arm in every switch over the IR (the compiler lists them); the
range analysis reads `Edge`; `VarkaNanosLowering`; `VarkaReference`; the budget's weight; the cost
model's feature name; `nanosForm` by `ADDING_AN_OPTION.md`'s eight steps, reason `REFERENCE` until
part o; one check more in `nanos_representations.smt2`, for a pick at the ends (3.5). Nothing but
the tests builds the node yet.

If it comes near 900 lines, the option goes first as a pull request of its own.

| test | the failure only it catches |
| :--- | :--- |
| each edge over its cases of 662d and a million random values, against `Math.floorDiv` | a rounding at a multiple |
| the first word one outside each end of each range | a guard off by one |
| there and back by R3 and by R4, at the least and the greatest long | the pick's claim of 3.5 |
| at lane overrides of two, four and eight | a step that uses a mask |
| the emitted code calls no method of Varka's with a vector in its signature | rule 1 of 3.7 |

**Planted faults:** the half divisor left out; `floor` as a truncation. **Matrix arms:**
`nanosForm=PARTS`, `SECONDS`, `DAYS`; the last two change nothing until k and l. **Compared with**
`convertPartsToSeconds`, `convertSecondsToParts`, `convertPartsToDays`, `convertDaysToParts`. **Done
when** both solvers hold the file and the default moved no committed byte.

### 5.11 Part k: R3's kernels

**Branch:** `varka-699k-seconds` from master after 699e, 699f, 699g and 699j merged.

Under `SECONDS`, `parts` of a column becomes E13 of its words, and each class computes on `s` and
`f`: `NanosWords` as it is; the choices; `IN` with literals already in R3; `hour` by the second of
the day; the fraction of a second as `(s mod 60) * 10^9 + f`; the cast to microseconds and the
hashes by E31. **Tests:** `VarkaNanosFormSuite` runs the suites of d to g under the form and
compares each answer with R1's; the allocation test for `least` of two columns, the heaviest.
**Matrix arms:** `nanosForm=SECONDS` now does something. **Compared with** the `...Seconds` loops of
`NanosWiderFormsBenchmark`. **Generated:** pinned arms in `emitted_bytes.json`. **Done when** every
class of the row answers in R3 as in R1, over the range's ends, and no batch falls back on a pick.

### 5.12 Part l: R4's kernels

**Branch:** `varka-699l-days` from master after 699k merged.

The same with E14, `d` and `t`, both on the long lane. `VARKA-662.md` holds `d` in an int; a long
word keeps one kind of pair and one node, and costs no load, since no column of ours holds R4. The
int day serves the calendar fields, which are row 673's. **Compared with** the `...Days` loops.
**Tests, arms and done-when** as part k's, for `DAYS`.

If 662e's order line arrives first and puts R4 before R3, k and l swap: they differ in constants.

### 5.13 Part m: two lanes with no mask

**Branch:** `varka-699m-two-lanes` from master after 699e and 662d merged.

`nanosTwoLanes`: `MASK`, `SIGN`, and `AUTO` (`SIGN` on x86 at two long lanes, else `MASK`). Under
`SIGN` a comparison of two values is the sign of `nanos_less.smt2`; equality is the sign of `(d |
-d)`, complemented, with `d` the `or` of the two words' `xor`, which needs two checks more in that
file. A pick is `b ^ ((a ^ b) & sign)`. A filter's word is the signs' bits gathered by an `and` and
an OR reduction, so `hostRefusal` lets through a condition built only of these. The window guards
take their sign form. A condition of another type beside them keeps the refusal.

**Tests:** the suites of d and e under `SIGN` at two, four and eight lanes; the allocation test at
128 bits, which is what fails today; the refusal of a mixed filter. **Planted faults:** the borrow
left out; `sign >>> 63` in place of the arithmetic shift. **Compared with** `lessSign`, `choose` and
`bitsOf` of `NanosFormsState`. **Done when** no kernel of parts d and e leaves a mask in Java at two
lanes, by the inlining log.

The option's default waits for no timing of row 662: a mask there is a Java loop that allocates.
Part n's 128-bit run can still turn it.

### 5.14 Part n: the measurement's sections

**Branch:** `varka-699n-benchmark` from master after 699l and 699m merged.

Row 655's four classes time each form as `Fusion.NONE`. The fused forms get their gates, and a new
class, `VarkaTimestampNanosFormsBenchmark`, times each class of operator under each `nanosForm`,
from the cache and from epoch nanoseconds, with and without nulls. Dispatched on the EPYC 7763 at
256 bits and, with `-XX:MaxVectorSize=16`, at 128; the AVX-512 runs keep whatever CPU they draw.
**Done when** the results are committed for each built form at both widths.

### 5.15 Part o: the defaults

**Branch:** `varka-699o-defaults` from master after 699n and 662e merged.

`AUTO` becomes the rule's table, `default` lines by class and width; where one default is named, the
AVX-512 reading decides. The reason in the option's table becomes `MACHINE`. The kernels are then
held to the study: a default that part n shows slower than R1 by more than the band of 1.3 goes back
to R1, with the row in the outcome. **Generated:** all, for the classes that move.

### 5.16 Part p: R2's kernels

**Branch:** `varka-699p-one-long` from master after 699i, 699j and 662e merged.

For the classes on the rule's `r2` line: E12 at each column behind its window, then one long. A
batch with a live value outside it takes the row path by the status that exists, and is counted. For
the arriving lines: a second kernel of the plan reads the `TimeStampNanoVector` itself, with no
guard and no split; below precision 9 the column still goes through the split, which floors it.
**Tests:** each end of the range and one step outside, live and null; a query over a year outside it
gives Spark's rows with every batch counted as declined. **Matrix arm:** `nanosForm=ONE_LONG`.
**Compared with** the `...OneLong` loops. **Done when** the rule's classes answer as the row path.
If the line is empty, only the arriving half is built.

### 5.17 Part q: the scalar bodies

**Branch:** `varka-699q-scalar` from master after 699m and 662e merged.

3.10, for the classes and widths whose default line names one, read after part m's and row 698's
verdicts. A `ScalarBody` value of `nanosForm` for tests. **Compared with** the `...PartsScalar`
loops. **Done when** such a class runs inside a kernel and answers as the vector kernels do. If no
line names one, the part is dropped and the outcome says so.

### 5.18 Part r: the close

**Branch:** `varka-699r-close` from master after 699o, 699p and 699q merged.

A last run on master, the outcome, the predictions scored, the row's line, and what rows 673 to 675
inherit.

## 6. The measurement

Parts n and r. The rows are row 655's: `ts < ts2` as a filter, `least`, `CASE`, `extract(HOUR)`,
`extract(SECOND)`, the cast to microseconds, the hashes, and a filter below a projection. The
baseline is Spark's row path in the same run. A ratio is between the lesser means of two runs, and
under 1.3 is a tie, as in `VARKA-662.md` 4.10.

### 6.1 Predictions, registered before any kernel exists

1. `hash(ns)` and `hash(l, s)` emit the same bytes, and so do the `xxhash64` pair.
2. No kernel in R1 is over 3 KB of bytecode for two columns; every kernel in R3 or R4 that reads two
   columns has at least twice the bytes of its R1 twin.
3. In R1 no kernel of parts d to g meets a refused call at 256 or 512 bits. In R3, `least` of two
   columns does.
4. R1 is the default of every class of this row at every width, by a win or a tie; the study's
   `chain` class has no expression here.
5. The fused filter at 128 bits is slower than the row path with masks and faster with signs.
6. Part a is the largest of the first nine parts in counted lines, and none of the nine is split.

## 7. Risks

1. **An entry of two roots.** The evaluator's one root an entry is in a dozen places, and a slip
   shows as the wrong column and no error. 2.4 is the list; part b's test of mixed entries is the
   check.
2. **C2's limit.** The heaviest kernels are R3's choices. The way out is in 3.7, item 3, and costs a
   second computation of the condition.
3. **The conflicts.** Six parts side by side each touch the census, the coverage and the docs. They
   regenerate inside the merge commit, and part c merges first where it can.
4. **Spark moves.** The types are a preview behind a switch; a sync may change the struct. Its shape
   is read through `ArrowUtils`, and part b's round trip fails on a change.
5. **The numbers come late or say little.** Parts a to n stand without them, on R1.
6. **R3 and R4 may win nothing.** They are built by the owner's answer, and then stay as arms: about
   1,550 lines and two configurations of the matrix.

**For the owner:** nothing. What was open is settled here by the record or by the rule in force: the
second word is not checked (3.1), the choices fuse at two lanes before they are measured (3.8), R4's
day is a long (5.12).

## 8. Sequencing

Part a, then b, d, f, g, h and i together, then c and e; j when 662d is in; then k, l, m, n. Parts o
to r wait for 662e.

**What rows 673, 674 and 675 need, so that they start early.** Their lines say "rows 662 and 699
first". They need one or two parts of it:

| row | entries | needs |
| :--- | :--- | :--- |
| 673 | the date and clock fields, `date_part`, `add_months`, `datediff`, the sums of a date | part a alone: each reads the first word through a cast to the microsecond type or a date |
| 673 | `time_bucket` | parts a and b |
| 674 | to microseconds, `DATE` and `TIME` | part a; a `TIME` of 7 to 9 digits also takes the second word |
| 674 | from `DATE`, `TIME` and microseconds, and the changes of precision | parts a and b |
| 675 | `unix_seconds`, `unix_millis`, `unix_micros` | part a |
| 675 | the sums with an interval, `date_trunc`, the zone functions, `timestampadd`, `timestamp_nanos` | parts a and b |
| 675 | `timestampadd` of nanoseconds, `unix_nanos` | parts a and b, and a carry between the words, which is theirs |

All of them want part c before they claim a census cell. So row 673 and the casts down can start
when part a merges, before any number of row 662. The lead decides whether their lines should say
so.

## 9. Outcome

Not started.
