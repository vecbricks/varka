# VARKA-662, the row's parts: the nanosecond study in vechrono

*Planned on 29 December 2026, after `vechrono` 0.1.0 and 0.2.0 were released. The owner's answer of
23 December 2026 (`VARKA-679.md` 4.0b, item 5) put this study in the library `vecbricks/vechrono`.
This file is the row's build plan, and a builder needs it, `VARKA-662.md` where it is cited, and
the `AGENTS.md` files. It replaces section 5 of `VARKA-662.md` (its eleven parts P1a to T2b) and
that plan's harness. Facts were read on Varka's master `7851da5fbac` and on vechrono's `main`
`ce23bbd9ca7`. No Java was run or compiled for this plan. Section 9 says what was checked.*

## 1. What the row gives, and in how many parts

The done-when is unchanged (`rows/662.md`): four representations measured in hand loops held to
`java.time`; a cost table; each conversion an equality with its range, proved; and a rule that
names each class's default by host and width.

- **R1**, Spark's parts: epoch microseconds in a long `m`, the nanoseconds within one in a short
  `n`.
- **R2**, one long `x` of epoch nanoseconds, for the years 1677 to 2262.
- **R3**, epoch seconds `s` and the nanosecond of the second `f`.
- **R4**, epoch days `d` and the nanosecond of the day `t`.

| part | repository | what | after | counted lines |
| :--- | :--- | :--- | :--- | ---: |
| 662a | vechrono | the study's data, its loops in R1 and R2, and their test (section 5, the full sheet) | nothing | about 950 |
| 662b | vechrono | the loops in R3 and R4, and the other conversions (6.1) | 662a | about 850 |
| 662c | vechrono | the readings: six dispatches and their files, by the lead (6.2) | 662b | results only |
| 662d | varka | the proofs of the conversions and of the guards (6.3) | nothing | about 450 |
| 662e | varka | the cost table's tool, the table, the rule's outcome, the row's close (6.4) | 662c for the table; its tool can be written after 662a | about 600 |

Five parts where there were eleven, and 74 loops where there were 322. The longest chain is 662a,
662b, 662c, 662e. *31 December 2026:* 662a, 662b, 662d and 662e's tool are built; 662c, the
readings, and the table after them are left. *1 January 2027:* those are done too (section 11).

## 2. What the library already holds

Read on `main` at `ce23bbd9ca7`, in `src/main/java/io/github/vecbricks/vechrono/` unless said.
"Arm" is the library's word for a form's variant in one representation. All lanes are long lanes:
the library widens Spark's short to a long and leaves the short itself to the caller.

| class | what it holds | what it means for the study |
| :--- | :--- | :--- |
| `VChrono` | the public forms over one vector, each in three arms: seconds (R3), `*Micros` (R1), `*Nanos` (R2). `toLocal`, `toInstant`, `toInstantGapEnd`, `toInstantKept`, `plusNanos`, the clock and calendar getters, `epochDay`, `truncatedTo`; `splitNanos`, `splitMicros`, `splitMillis`, `joinMicros`, `joinMillis` | the loops call these. No arm holds R4 |
| `SplitNanos` | `floorDiv` of any long by 10^9 and its rest, through doubles made by adding 1.5 * 2^52: no `L2D`, no mask | R2 to R3 |
| `EpochUnits` | `floorDiv` of any long by 1000 and by 10^6 with no correction; the joins; 32-bit products as one `vpmuludq` | R1 to R3, R3 to R1, R2 to R1 |
| `ClockFields` | the day and the time of day in each unit; hour, minute, second; `quotient(v, half, inverse)`, a `floorDiv` of any `v` under 2^51 by one constant, no mask, at every width | every division of a time of day, R4's included |
| `CalendarFields` | year to week from an epoch day, no mask | `YEAR` in every form |
| `TruncatedTo` | the floor to a unit up to a day, in the three arms | `TRUNC` |
| `PlusNanos` | the two-word sum with the carry taken from a sign and no mask, for any unit of the second word | the carry of R1, R3 and, with a day as the unit, R4 |
| `ToLocal`, `ZoneSteps`, `ZoneTable` | instant to local by steps, with masks and without (two lanes on x86 take the second), and by a table | `ZONE` |
| `ToInstant`, `LocalSteps` | local to instant under the three rules | not studied: the same first word |
| `ZoneData`, `Zones`, `Resolve` | the changes of a zone's rules | the data behind `ZoneSteps` |
| `Rows`, `InstantVector`, `LocalDateTimeVector`, `ZonedDateTimeVector` | the types over whole arrays, in R3 | not used: a kernel is the base level |

**Its benchmarks** (`src/jmh/java`, one `*BenchmarkTest` each that holds every row to `java.time`):
`ShapesBenchmark` times the same values in R3, R1 and R2 (`toLocal`, the table, `toInstant`,
`plusNanos`); `PlusNanosBenchmark` the carry's variants; `EpochUnitsBenchmark`,
`SplitNanosBenchmark` and `EpochFormsBenchmark` the splits and joins; `TruncatedToBenchmark`,
`ZonedFieldsBenchmark`, `CalendarRangeBenchmark`, `JavaTimeBenchmark` the fields.
`ToLocalBenchmark`, `ToInstantBenchmark` and `TableBenchmark` time the zone's forms;
`AtZoneBenchmark`, `OfInstantBenchmark` and `InstantVectorBenchmark` the array types.
`EpochOldSplit` shows that code of a study may live in `src/jmh` and be no API.

**Its committed results** (`bench/results/`): `to-local`, `all-forms`, `shapes-and-table`,
`epoch-units`, `clock-fields`, `calendar-get`, `truncated-to`, `zoned-fields`, `ofinstant-far` and
`array-types`, on several CPUs and at 128, 256 and 512 bits. The shapes are there at 256 and 512
bits only. Means in ns a value from `ShapesBenchmark`, a year of values:

| operation | EPYC 7763, 256 bits: R3, R1, R2 | Xeon 8573C, 512 bits: R3, R1, R2 |
| :--- | :--- | :--- |
| `toLocal` by steps | 0.199, 0.204, 0.221 | 0.133, 0.139, 0.142 |
| `plusNanos`, the delta in two words | 0.330, 0.368, 0.123 | 0.330, 0.335, 0.119 |

Files `shapes-and-table-2-epyc7763-2026-12-25.txt` and `shapes-and-table-xeon8573c-2026-12-25.txt`.

**Its proofs.** None in SMT-LIB. The bounds of each division are argued in the class's Javadoc and
held by tests with planted faults. So 662d proves the conversions here (6.3).

**What it does not hold:** R4; a comparison or a choice of two values; the range guards; a loop
over a long and a *short*; one operation in every form side by side; a cost table.

## 3. What is dropped, and why

| dropped from `VARKA-662.md` | why |
| :--- | :--- |
| the formula scripts, the Java generator, the generated classes (P1a, P1b, P2) | the library has the formulas as tested forms; 74 loops are written by hand over them |
| the check against Spark's methods and its suite (P3) | the library has no Spark class. `java.time` is the oracle; row 699's suites hold the kernels to Spark's methods |
| the pilot (P4) | the library's results already show such loops settling and lowering |
| the multiply-high divisions (4.2) and `nanos_divisions.smt2` | the library's divisions are exact, need neither `L2D` nor a mask, and lower on AVX2 and at two lanes. 4.2's rule against doubles was about `L2D`, which AVX2 lacks |
| the control loop, and question 4 of section 15 | it compared the multiply-high with the `L2D` form. The study uses neither |
| `ADDC`, the sum of a literal | `CHAIN` holds the same sum with the carry, and `ShapesBenchmark` times a carry in R1, R2 and R3 |
| `HASH` | the hash is Spark's, with no `java.time` meaning. It is defined over R1's two words, so any other form converts back first; the conversion loops give that price |
| layout M, and layout H but for one loop | a short that is only copied is moved as a short in every loop; one that is computed with is widened by its load. `choosePartsNarrow` times the one case where staying narrow could win |
| scalar loops in R3 and R4 | over Spark's parts each is R1's scalar loop with a conversion added |
| the rungs past the first cache | they time memory; the rule never read them |
| the inlining-tree check | JMH's `gc.alloc.rate.norm`: a Vector API call left in Java allocates its vector. A row at 1 byte a value or more is a fallback, the library's own limit (`bench/alloc-check.py`); *1 January 2027:* the cost table's limit is a tenth of a byte, on a run's mean (6.4) |
| the laptop's runs | the library never quotes a laptop number |
| the derived `cell` and `residual` rows of the cost table | the rule reads measured loops alone |

**Taken from the old plan unchanged:** the operations' meanings (4.1) but `ADDC` and `HASH`; the
guards (4.3); the equalities and their ranges (4.9); the rule (4.10) as section 7 amends it; the
outline of row 699 (4.11, 4.12) as section 8 amends it; the owner's answers (15 and 19).

**One thing the library changed.** The old plan expected every compare, choice, carry and zone step
to fall back to Java at 128 bits. The library's carry and zone step have no mask and are vector
code there: `plusNanos` takes 0.432 ns, where the masked add takes about 20 (EPYC 9V74 at 128 bits,
`all-forms-128bit-2-epyc9v74-2026-12-25.txt`). This study adds the missing one, a two-word `less`
with no mask (section 5). So a scalar body at 128 bits is no longer the expected default.
*1 January 2027:* the readings say otherwise. The plain loop is the default of five classes of nine
at 128 bits (section 11).

## 4. What is measured

`a` and `b` are timestamps, `q` a column of microseconds. "From X" is the form the values arrive
in. A timestamp result is stored in the form its operands arrived in.

| operation | what it computes | class |
| :--- | :--- | :--- |
| `less` | `a < b`, a bit a row | compare |
| `choose` | `a < b ? a : b`, by a select and not a minimum, as a `CASE` under any condition | choice |
| `add` | `a + q` | interval |
| `hour` | the hour of the day | clock |
| `second` | the nanosecond of the minute: Spark's `second` with its fraction, unscaled | clock |
| `year` | the year | date |
| `truncate` | the floor to an hour | truncate |
| `zone` | the local time in `America/New_York`, a year of values, two changes | zone |
| `micros` | the epoch microseconds, a cast to the microsecond type | stored |
| `chain` | the floor to an hour of `(a < b ? a : b)` plus 1:00:01.5 | chain |
| `copy` | nothing: a load and a store | the base, in no class |
| `convert` | one form to another | an edge, in no class |

| loops | part | count |
| :--- | :--- | ---: |
| R1 from Spark's parts: ten operations, `copy`, `choosePartsNarrow` | 662a | 12 |
| the ten operations as plain Java loops over Spark's parts | 662a | 10 |
| R2 from Spark's parts: `less`, `choose`, `add`, `chain` | 662a | 4 |
| the same four as plain Java loops | 662a | 4 |
| values that arrive as R2: `less` and `chain`, computed in R2 and in R1 | 662a | 4 |
| `convert`, R1 to R2 and back | 662a | 2 |
| R3 and R4 from Spark's parts: ten operations each | 662b | 20 |
| values that arrive as R3, and as R4: `less` and `chain`, computed there and in R1 | 662b | 8 |
| `convert`, the other ten pairs | 662b | 10 |

**Why values that arrive as R3 and R4.** Over Spark's parts R3 and R4 do R1's work with a
conversion in front, and a result has one behind, so they can hardly win there. They can win where
the data already has their shape. ORC keeps a timestamp as seconds and nanoseconds, and Parquet's
`INT96` as a day and the nanoseconds of the day. That is the owner's "how the data comes from data
sources (in which form)". The four loops a form answer it, as R2's do for epoch nanoseconds.

**Where.** Three settings, each run twice: the EPYC 7763 at 256 bits and, with
`-XX:MaxVectorSize=16`, at 128 bits; and an AVX-512 runner at 512 bits.

**The price.** 74 rows at 2 forks of 8 iterations of 2 seconds is about 36 seconds a row, 44
minutes a run, inside the job's 350 minutes. Rows that fall back are as long, since JMH times by
the clock.

## 5. Part 662a: the build sheet

- **Title:** `[VECHRONO-<issue>] Measure Spark's timestamp parts against one long of nanoseconds`.
  The lead files the issue and gives the number.
- **Branch:** `vechrono-nanos-forms`, from vechrono's `origin/main`, in a worktree of its own.
- **Builder:** Claude Opus. **Size:** about 950 lines as `dev/pr.sh` counts them, which leaves out
  only `bench/results`: step 1 two, step 2 about 200, step 3 about 550 (36 rows of 11 to 20 lines),
  step 4 about 200. **If it passes 950, cut the fourteen scalar rows** and their test lines into a
  second pull request on top; 662b does not wait for that one.
- **Rules:** vechrono's `AGENTS.md`. No Spark or Varka class; `java.time` is the oracle; no speed
  is claimed in the pull request. No Java on the laptop: vechrono's CI compiles and tests.

**B0, the premises.** Run after `git fetch origin` in vechrono. A line that prints something else
is a stop.

1. `git show origin/main:src/main/java/io/github/vecbricks/vechrono/ClockFields.java | grep -c 'static LongVector quotient(LongVector v, double half, double inverse)'`
   prints `1`.
2. `git show origin/main:src/main/java/io/github/vecbricks/vechrono/ToLocal.java | grep -c 'static final boolean X86'`
   prints `1`.
3. `git show origin/main:src/main/java/io/github/vecbricks/vechrono/EpochUnits.java | grep -c 'private static LongVector mulHalves(LongVector half, long c)'`
   prints `1`.
4. `git show origin/main:src/main/java/io/github/vecbricks/vechrono/ZoneSteps.java | grep -c 'long at0, at1'`
   prints `1`.
5. `git ls-tree -r --name-only origin/main | grep -c NanosForms` prints `0`.

**Step 1.** In `EpochUnits.java`, `private static LongVector mulHalves(` becomes
`static LongVector mulHalves(`. Nothing else in `src/main` changes.

**Step 2, `src/jmh/java/io/github/vecbricks/vechrono/NanosFormsState.java`,** the data and the
steps the loops share. 662b extends the same class. The licence header, then:

    package io.github.vecbricks.vechrono;

    import java.util.SplittableRandom;
    import jdk.incubator.vector.LongVector;
    import jdk.incubator.vector.ShortVector;
    import jdk.incubator.vector.VectorMask;
    import jdk.incubator.vector.VectorOperators;
    import jdk.incubator.vector.VectorSpecies;
    import org.openjdk.jmh.annotations.Setup;

    /**
     * The data of the benchmarks of a nanosecond timestamp's forms, and what their loops share. A
     * timestamp arrives as epoch microseconds in a long and the nanoseconds within one in a short,
     * or as one long of nanoseconds. A loop returns a negative number if a row was outside the range
     * of what it computes, and then no row of its result counts.
     */
    public abstract class NanosFormsState {

      /** So that the arrays of any one row stay in the first cache. */
      static final int SIZE = 512;

      static final VectorSpecies<Long> LONGS = LongVector.SPECIES_PREFERRED;
      static final int LANES = LONGS.length();

      /** The shorts beside the longs of one vector. For two longs it holds four, two unused. */
      static final VectorSpecies<Short> SHORTS =
          LANES == 8 ? ShortVector.SPECIES_128 : ShortVector.SPECIES_64;

      /** Room past the last row for the two unused shorts. */
      static final int PAD = 4;

      /** C2 has no instructions for a mask of two long lanes on x86. */
      static final boolean NO_MASK = ToLocal.X86 && LANES == 2;

      /** 1:00:01.5, in microseconds. */
      static final long LITERAL = 3_601_500_000L;

      static final long MICROS_PER_HOUR = 3_600_000_000L;
      static final long LOW32 = 0xFFFF_FFFFL;

      /** The microseconds whose nanoseconds are a long, whatever the second word. */
      static final long LEAST_MICRO = -9_223_372_036_854_775L;
      static final long GREATEST_MICRO = 9_223_372_036_854_774L;

      private static final LongVector BIT_OF_LANE =
          LongVector.fromArray(LONGS, new long[] {1, 2, 4, 8, 16, 32, 64, 128}, 0);

      long[] m = new long[SIZE];
      long[] m2 = new long[SIZE];
      short[] n = new short[SIZE + PAD];
      short[] n2 = new short[SIZE + PAD];
      long[] x = new long[SIZE];
      long[] x2 = new long[SIZE];
      long[] q = new long[SIZE];

      long[] out = new long[SIZE];
      short[] outNano = new short[SIZE + PAD];
      long[] bits = new long[SIZE / 64];

      ZoneSteps microSteps;

      /** Days of 2025, two of them left out at each end, so that every result is in 2025. */
      @Setup
      public void setUp() {
        long least = 1_735_862_400_000_000L;
        long until = 1_767_052_800_000_000L;
        var random = new SplittableRandom(662);
        for (int i = 0; i < SIZE; i++) {
          m[i] = random.nextLong(least, until);
          n[i] = (short) random.nextInt(1000);
          // Of 16 pairs one is equal, one is equal in the first word alone, and one is a microsecond
          // apart there, where a borrow of the wrong size would show.
          int tie = random.nextInt(16);
          m2[i] = tie < 2 ? m[i] : tie == 2 ? m[i] + 1 : random.nextLong(least, until);
          n2[i] = tie == 0 ? n[i] : (short) random.nextInt(1000);
          q[i] = random.nextLong(-86_400_000_000L, 86_400_000_001L);
          x[i] = m[i] * 1000 + n[i];
          x2[i] = m2[i] * 1000 + n2[i];
        }
        microSteps =
            ZoneSteps.ofMicros(Zones.of(ToLocalBenchmark.ZONE.getRules()), least, until - 1);
      }

      static LongVector load(long[] values, int i) {
        return LongVector.fromArray(LONGS, values, i);
      }

      static LongVector loadNano(short[] nanos, int i) {
        return (LongVector) ShortVector.fromArray(SHORTS, nanos, i)
            .convertShape(VectorOperators.S2L, LONGS, 0);
      }

      static void storeNano(LongVector nano, short[] nanos, int i) {
        ((ShortVector) nano.convertShape(VectorOperators.L2S, SHORTS, 0)).intoArray(nanos, i);
      }

      static void copyNano(short[] from, short[] to, int i) {
        ShortVector.fromArray(SHORTS, from, i).intoArray(to, i);
      }

      static void zeroNano(short[] nanos, int i) {
        ShortVector.zero(SHORTS).intoArray(nanos, i);
      }

      /** Negative in a lane outside {@code least} to {@code greatest}, which are under 2^63 apart. */
      static LongVector outside(LongVector v, long least, long greatest) {
        return v.sub(least).or(v.broadcast(greatest).sub(v));
      }

      /** Negative in a lane whose {@code sum} of {@code a} and {@code b} wrapped. */
      static LongVector wrapped(LongVector a, LongVector b, LongVector sum) {
        return a.lanewise(VectorOperators.XOR, sum).and(b.lanewise(VectorOperators.XOR, sum));
      }

      static long declined(LongVector bad) {
        return bad.reduceLanes(VectorOperators.OR);
      }

      static LongVector ofParts(LongVector micro, LongVector nano) {
        return micro.mul(1000).add(nano);
      }

      /** The microsecond of a count of nanoseconds: the division of milliseconds to seconds. */
      static LongVector microOf(LongVector nanos) {
        return EpochUnits.secondOfMillis(nanos);
      }

      /** What {@code micro} leaves of {@code nanos}, which its low 32 bits give. */
      static LongVector nanoOf(LongVector nanos, LongVector micro) {
        return nanos.sub(EpochUnits.mulHalves(micro.and(LOW32), 1000)).and(LOW32);
      }

      /** Whether {@code (a, b)} is before {@code (a2, b2)}, by the first word and then the second. */
      static VectorMask<Long> less(LongVector a, LongVector b, LongVector a2, LongVector b2) {
        return a.compare(VectorOperators.LT, a2)
            .or(a.compare(VectorOperators.EQ, a2).and(b.compare(VectorOperators.LT, b2)));
      }

      /**
       * As {@code less} with no mask: -1 in a lane that is before and 0 in the others. The second
       * words are from 0 to under 2^47. Their borrow makes an equal first word less by one.
       */
      static LongVector lessSign(LongVector a, LongVector b, LongVector a2, LongVector b2) {
        return sign(a, a2, a.sub(a2).add(b.sub(b2).lanewise(VectorOperators.ASHR, 63)));
      }

      static LongVector lessSign(LongVector a, LongVector a2) {
        return sign(a, a2, a.sub(a2));
      }

      /** The sign of {@code a - a2} where that did not wrap, and else which of them is negative. */
      private static LongVector sign(LongVector a, LongVector a2, LongVector difference) {
        LongVector differ = a.lanewise(VectorOperators.XOR, a2);
        return a.and(a2.not()).or(differ.not().and(difference))
            .lanewise(VectorOperators.ASHR, 63);
      }

      /** The bits of lanes that are -1 or 0. */
      static long bitsOf(LongVector sign) {
        return sign.and(BIT_OF_LANE).reduceLanes(VectorOperators.OR);
      }

      /** {@code yes} where {@code sign} is -1, and {@code no} where it is 0. */
      static LongVector choose(LongVector no, LongVector yes, LongVector sign) {
        return no.lanewise(VectorOperators.XOR,
            no.lanewise(VectorOperators.XOR, yes).and(sign));
      }
    }

`choose` reads `no ^ ((no ^ yes) & sign)`. `microOf` is right for any long: `secondOfMillis` is the
floor by 1000.

**Step 3, `src/jmh/java/io/github/vecbricks/vechrono/NanosFormsBenchmark.java`:** `public class
NanosFormsBenchmark extends NanosFormsState`, with the class annotations of `ShapesBenchmark`
(`@State(Scope.Thread)`, average time, nanoseconds) and on every row `@Benchmark`,
`@CompilerControl(CompilerControl.Mode.DONT_INLINE)`, `@OperationsPerInvocation(SIZE)`. The Javadoc
says that the rows are named `<operation><form>[Narrow|Scalar][From<arrival>]`; that a row with no
`From` reads Spark's parts; and why no name ends in `Preferred`, `256` or `Max`: CI's allocation
check would run it with no inlining and with masks, and this benchmark's own run reports its
allocation. Each row returns a `long`. Two rows in full:

    public long lessParts() {
      long word = 0;
      for (int i = 0; i < SIZE; i += LANES) {
        LongVector a = load(m, i);
        LongVector b = load(m2, i);
        LongVector aNano = loadNano(n, i);
        LongVector bNano = loadNano(n2, i);
        long less = NO_MASK ? bitsOf(lessSign(a, aNano, b, bNano))
            : less(a, aNano, b, bNano).toLong();
        word |= less << (i & 63);
        if ((i + LANES & 63) == 0) {
          bits[i >>> 6] = word;
          word = 0;
        }
      }
      return 0;
    }

    public long chainOneLong() {
      LongVector bad = LongVector.zero(LONGS);
      for (int i = 0; i < SIZE; i += LANES) {
        LongVector am = load(m, i);
        LongVector bm = load(m2, i);
        bad = bad.or(outside(am, LEAST_MICRO, GREATEST_MICRO))
            .or(outside(bm, LEAST_MICRO, GREATEST_MICRO));
        LongVector a = ofParts(am, loadNano(n, i));
        LongVector b = ofParts(bm, loadNano(n2, i));
        LongVector least = NO_MASK ? choose(b, a, lessSign(a, b))
            : b.blend(a, a.compare(VectorOperators.LT, b));
        LongVector sum = least.add(LITERAL * 1000);
        bad = bad.or(wrapped(least, least.broadcast(LITERAL * 1000), sum));
        microOf(TruncatedTo.oneLong(sum, ChronoUnit.HOURS)).intoArray(out, i);
        zeroNano(outNano, i);
      }
      return declined(bad);
    }

The word of bits stays in a local: read back from `bits` for each vector, it would make the loop
wait for its own store. The other vector rows have the same loop, with this body. `bad` is there
only where the body names it; else the row returns 0. `first` and `second` are the words of the
chosen value: with `NO_MASK`, one `lessSign` and two `choose`; else one `less` and two `blend`.

| row | body |
| :--- | :--- |
| `copyParts` | `load(m)` into `out`; `copyNano(n, outNano, i)` |
| `chooseParts` | `first` into `out`; `storeNano(second, outNano, i)` |
| `choosePartsNarrow` | at two lanes `return chooseParts();` before the loop. Else the mask of `less`; `first` by a blend; the shorts loaded as `ShortVector`s and blended under `mask.cast(SHORTS)`, never widened for the store |
| `addParts` | `sum = m + q`; `bad` takes `wrapped(m, q, sum)`; `sum` into `out`; `copyNano` |
| `hourParts` | `ClockFields.quotient(ClockFields.microOfDay(m), (MICROS_PER_HOUR - 1) / 2.0, 1.0 / MICROS_PER_HOUR)` into `out` |
| `secondParts` | `rest = m - TruncatedTo.micro(m, MINUTES)`; `EpochUnits.mulHalves(rest.and(LOW32), 1000) + n` into `out` |
| `yearParts` | `VChrono.getYearMicros(m)` into `out` |
| `truncateParts` | `floor = TruncatedTo.micro(m, HOURS)`; `bad` takes `m.and(floor.not())`; `floor` into `out`; `zeroNano` |
| `zoneParts` | `VChrono.toLocalMicros(m, microSteps)` into `out`; `copyNano`. No guard: `ZoneSteps` refuses a range within 36 hours of a long's ends |
| `microsParts` | `load(m)` into `out` |
| `chainParts` | `first` alone; `sum = first + LITERAL`; `bad` takes `wrapped`; `TruncatedTo.micro(sum, HOURS)` into `out`; `zeroNano` |
| `lessOneLong` | the two `outside` and `ofParts` of `chainOneLong`; the bits of `lessSign(a, b)`, or of `a.compare(LT, b)`; returns `declined(bad)` |
| `chooseOneLong` | the same front; the chosen long `r`; `micro = microOf(r)` into `out`; `storeNano(nanoOf(r, micro), ...)` |
| `addOneLong` | `outside` of `m` and of `q`; `a = ofParts(m, n)`; `delta = q * 1000`; `sum`, `bad` takes `wrapped(a, delta, sum)`; stored as `chooseOneLong` does |
| `lessOneLongFromOneLong` | `load(x)`, `load(x2)`; the bits as in `lessOneLong` |
| `lessPartsFromOneLong` | `microOf` and `nanoOf` of `x` and of `x2`; the bits as in `lessParts` |
| `chainOneLongFromOneLong` | `chainOneLong` without the front; `TruncatedTo.oneLong(sum, HOURS)` into `out` as it is; `bad` for the sum |
| `chainPartsFromOneLong` | both values split; `chainParts`' work with no guard on its sum, since a microsecond made of a long of nanoseconds leaves room; `bad` takes `outside(result, LEAST_MICRO, GREATEST_MICRO)`; `result * 1000` into `out` |
| `convertPartsToOneLong` | `bad` takes `outside(m, ...)`; `ofParts(m, n)` into `out` |
| `convertOneLongToParts` | `microOf` into `out`; `storeNano(nanoOf(...))` |

The fourteen scalar rows are the ten operations in R1, `lessPartsScalar` to `chainPartsScalar`, and
`lessOneLongScalar`, `chooseOneLongScalar`, `addOneLongScalar` and `chainOneLongScalar`, which
convert as their vector rows do. They are plain loops over the same arrays, with `Math.floorDiv`
and `Math.floorMod` for the divisions, the same guards as `long` arithmetic ORed into a `long bad`,
and no Vector API. `less` is `m[i] < m2[i] || m[i] == m2[i] && n[i] < n2[i]`, a word of 64 bits at
a time. `year` is `ZonedFieldsBenchmark`'s private `year(long second)`: write the same few lines
here. `zone` copies `microSteps.base`, `at0`, `at1`, `after0` and `after1` to locals and picks the
offset by two compares; the year has two changes, and the test requires `microSteps.count()` to be
2.

**Step 4, `src/test/java/io/github/vecbricks/vechrono/NanosFormsBenchmarkTest.java`.** As
`ShapesBenchmarkTest`: the rows by reflection over `@Benchmark`, and their number is 36. Values are
`Pair`s: `Shape.MICROS.pair(m, n)` and `Shape.NANOS.pair(x, 0)`. The expected answer of an
operation, by `java.time` alone, is one method `expected(String operation, Pair a, Pair b, long q)`
giving a `Pair` for a timestamp and a `Long` for a number:

| operation | expected |
| :--- | :--- |
| `less` | `a.instant().isBefore(b.instant())` |
| `choose` | `a` if `less`, else `b` |
| `add` | `a.instant().plus(q, ChronoUnit.MICROS)` |
| `hour`, `year` | `a.local().getHour()`, `a.local().getYear()` |
| `second` | `a.local().getSecond() * 1_000_000_000L + a.local().getNano()` |
| `truncate` | `a.instant().truncatedTo(ChronoUnit.HOURS)` |
| `zone` | `Oracle.toLocal(ToLocalBenchmark.ZONE, a)` |
| `micros` | `Shape.MICROS.first(a)` |
| `chain` | the chosen one `.plusNanos(3_601_500_000_000L).truncatedTo(ChronoUnit.HOURS)` |
| `copy`, `convert` | `a` |

Four tests:

1. "each benchmark row matches java.time". Every row on the data of `setUp`, with `out`, `outNano`
   and `bits` filled with -1 first; the row returns no negative number; every row of the result is
   compared, both words where it stores two.
2. "the data has ties, carries and both offsets of the zone". At least one equal pair, one pair
   equal in the first word alone, one with `m2` one more than `m` and `n` over `n2`, both answers
   of `less`, a sum that crosses an hour, and both offsets.
3. "each benchmark row matches java.time at the edges". Rows 0 to 63 take, in order, every pair of
   the eight values `(0, 0)`, `(0, 999)`, `(-1, 999)`, `(-1, 0)`, `(1, 0)`, `(-86_400_000_000, 0)`,
   `(-3_600_000_001, 999)`, `(4_102_444_800_000_000, 999)`, with `x` and `x2` to match and `q` in
   turn 0, 1, -1, 86_400_000_000. For every row but the `zone` ones, whose steps are for 2025.
4. "a row outside the range is declined, and the last one inside is not". One value at row 5, the
   rest from `setUp`. The test writes the numbers out: read from the constants, an end moved by one
   would move the test with it. For each line both cases: the accepted value answers as `java.time`
   and returns no negative number; the declined one returns a negative number.

   | rows | field | accepted | declined |
   | :--- | :--- | :--- | :--- |
   | `addParts`, `addPartsScalar` | `m`, with `q` 1 | `Long.MAX_VALUE - 1` | `Long.MAX_VALUE` |
   | `truncateParts`, `truncatePartsScalar` | `m` | `-9_223_372_036_800_000_000L` | one less |
   | `chainParts`, `chainPartsScalar` | `m` and `m2` | `9_223_372_033_253_275_807L` | one more |
   | `convertPartsToOneLong`, `lessOneLong`, `chooseOneLong`, `chainOneLong`, `addOneLong` with `q` 0 | `m` | `-9_223_372_036_854_775L` | one less |
   | the same | `m` | `9_223_372_036_854_774L` | one more |
   | `lessOneLong`, `chooseOneLong`, `chainOneLong` | `m2` | the same two numbers | one less, one more |
   | `addOneLong`, with `m` and `n` 0 | `q` | the same two numbers | one less, one more |
   | `addOneLong`, with `m` `9_223_372_036_854_774L` and `n` 999 | `q` | 0 | 1 |
   | `chainOneLong` | `m` and `m2` at `9_223_368_435_354_775L`, `n` and `n2` | 807 | 808 |
   | `chainOneLongFromOneLong` | `x` and `x2` | `9_223_368_435_354_775_807L` | one more |
   | `chainPartsFromOneLong` | `x` and `x2` | `9_223_369_198_499_999_999L` | one more |

   Each line holds for the row's scalar twin too. So each guard of each row has a line that no other
   guard of the row can pass for it.

**Step 5, three faults by hand.** No row of the benchmark gets a fault of `Faults`: it is no part
of the jar. The builder says in the pull request which test each edit must fail, and the lead runs
one CI run of a scratch branch with each: `lessSign`'s `ASHR` of the second words' difference
dropped (tests 1 and 3, in the x86 job at 128 bits alone: the other jobs compare with masks);
`GREATEST_MICRO` one more (test 4); `storeNano` writing zeros (test 1).

**Expected at CI:** the `verify` jobs at four settings run the test, the 128-bit one through the
arms with no mask. No line of `CHANGELOG.md`: a client sees nothing.

**What the builder watches.** A loop with two splits, a compare and two guards is a large graph,
and C2 stops inlining past a limit; the run inlines the library's methods by a compile command, as
the workflow does by default, and a row that still allocates is reported as a fallback and not
rewritten in this part.

**Done,** in this order: the commit; one `/code-review high` naming the clone, the branch and
`main`; one round of fixes, committed; `dev/pr.sh reviewed high main '<what it found and what
became of it>'` on a clean tree; the description after `.github/PULL_REQUEST_TEMPLATE` in a file
outside the repository; `dev/pr.sh check main '<title>' <that file>`. The builder does not push:
the lead runs `dev/pr.sh open`.

## 6. The other parts, in outline

### 6.1 Part 662b: R3 and R4 (vechrono, after 662a)

`NanosWiderFormsBenchmark extends NanosFormsState`, with its test: 38 rows. The state gains `s`,
`f`, `d`, `t` (all long arrays, for `a` and `b`) and `secondSteps`. R4's formulas stay in
`src/jmh`.

- R1 to R3: `s = VChrono.splitMicros(m)`, `f = VChrono.splitMicrosNano(m, s) + n`. Back: `m =
  VChrono.joinMicros(s, f)`, `n = f - (m - s * 1_000_000) * 1000`.
- R1 to R4: `d = ClockFields.dayMicros(m)`, `t = (m - d * 86_400_000_000) * 1000 + n`. Back: `u =
  quotient(t, by 1000)`, `m = d * 86_400_000_000 + u`, `n = t - u * 1000`.
- R3 to R4 divides `s` by `ClockFields.day`; R4 to R3 divides `t` by 10^9 with `quotient`; R2 to R4
  is `dayNanos` and `nanoOfDay`; R2 to R3 is `splitNanos`.
- Every division of `t` is one `ClockFields.quotient`, since `t` is under 2^47. Section 9 has the
  check for the hour, the minute, the second and the microsecond.
- `add`: R3 splits `q` and calls `PlusNanos` with a second as the unit; R4 takes `dayMicros(q)` and
  `microOfDay(q) * 1000`, and `PlusNanos` with a day as the unit.
- `zone` in R4: the step's compare is `less` of `(d, t)` and the change's pair, and the offset is
  added as a day and a time of day with the same carry.
- Guards: `outside` with the ranges of `VARKA-662.md` 4.9. E31's and E41's wherever a value of R3 or
  R4 becomes R1: a result, a `convert`, and each operand of a `less` or a `chain` that arrives as
  R3 or R4 and is computed in R1. E32's and E42's in the `convert` rows from R3 and R4 to R2. The
  days are long lanes here, so E34 needs none. Each has its two lines in the test, as in step 4.
- The test's edges gain, for R4, sums that land exactly on a day and one nanosecond before it.

If the count passes 1000 lines, R3 and R4 become two pull requests that can be built side by side.

### 6.2 Part 662c: the readings (the lead)

Two dispatches of each, kept with `bench/record.py save <run> nanos-forms "<why>"` (at 128 bits
`nanos-forms-128`), all from one commit of `main`:

    gh workflow run benchmark.yml -f benchmarks='NanosFormsBenchmark|NanosWiderFormsBenchmark' -f host=epyc7763
    gh workflow run benchmark.yml -f benchmarks='NanosFormsBenchmark|NanosWiderFormsBenchmark' -f host=epyc7763 -f jvm-args=-XX:MaxVectorSize=16
    gh workflow run benchmark.yml -f benchmarks='NanosFormsBenchmark|NanosWiderFormsBenchmark' -f host=xeon8573c

The third is the Xeon 8573C because the library's 512-bit file of the shapes is that CPU's. If it
is not drawn, the EPYC 9V45 or 9V74 serves; both runs must be on one CPU. The six files are one
results-only pull request in vechrono.

*1 January 2027:* the third pair is of the EPYC 9V74. All six are in section 11.

*31 December 2026:* the first readings are not kept. Loops of all four forms fell back in them, for a
reason that is not the form's (section 7, item 3). The six files are measured again, from a commit
of `main` that has the loops as vechrono's pull request 139 writes them. They must have no fallback
at all.

### 6.3 Part 662d: the proofs (varka): built on `varka-662d-r`

*29 December 2026.* `sql/varka/proofs/nanos_representations.smt2` (35 checks, the last added on
1 January 2027, one second under E34's range: the equalities of 4.9, the order and the equality of
each form), `nanos_guards.smt2` (30 checks: the guards of 4.3)
and `nanos_less.smt2` (4 checks: the `less` with no mask of section 5), each under Z3 and cvc5 as
expected, and a row each in the folder's `README.md`.

**What differs from this section's first writing**, which had the files kept by hand:

- **They are rendered**, by `nanosRepresentations`, `nanosGuards` and `nanosLess` of
  `VarkaProofFiles`, as every neighbour with a constant is, and `VarkaProofFilesSuite` holds them.
  Each range is derived there from its unit and the ends of a long, not typed in. When row 699
  gives a conversion its node, the range moves to the node and the renderer reads it. So 5.8's
  SHA-256 are not these files': the header, the line breaks and `push 1` differ. Without comments,
  whitespace and `push`/`pop`, the first two files are the scripts' output form by form.
- **`nanosLess` has two checks more.** Of one word, with no borrow, the sign is exact: section 5's
  `lessSign(a, a2)`, which row 699 needs for a value in R2 and the first writing left unproved. And
  the difference of the second words in place of its sign is refuted, which is the first fault of
  step 5.
- **The second words stay under a day**, as first written, and not under the 2^47 that the Javadoc
  of `lessSign` names: a day is what R1, R3 and R4 hold, and row 699 compares no other pair.
- **The literal and the zone's offset** in the guards, 1:00:01.5 and minus eight hours, are the
  numbers of `VARKA-662.md` 4.3. The study's own `zone` is New York's, at four and five hours behind
  UTC, so row 699 cites the check of any two longs' sum and not the zone's.

**Planted faults**, each under both solvers: a range without its room for the second word fails
E12's first check; a literal's last value one more fails its sum's check; a window from 0 in place
of the smallest long fails the check that a wide window is not exact; the borrow without its shift
fails the first check of `nanos_less.smt2`. No JVM ran: the files were written by a Python mirror of
the three methods, which reproduces the committed `zone_fold.smt2` byte for byte, so CI's
`VarkaProofFilesSuite` is the first run of the renderer.

### 6.4 Part 662e: the cost table and the rule (varka)

`dev/varka_nanos_costs.py`, from appendix D of `VARKA-662.md`, with its parser replaced: it reads
vechrono's results files (the header's `Host`, `Vectors`, `Commit`, `Run`, and JMH's rows), given by
path or by `git show <commit>:bench/results/<file>`. It writes
`sql/varka/plans/m9/results/VARKA-662/nanos_representation_costs.tsv`, one line a loop, host and
width: form, arrival, operation, ns (the lesser of the two runs' means), both means, allocation,
`ok` or `fallback`, and the file and commit it came from. Its `rule` prints section 7's lines. The
self-test keeps the made-up tables of 4.10 that still apply. C, C3, G, H and M test `ADDC` and
layouts and go. So do 6, C2 and R, which show a fallback, since no table holds one (section 7, item
3). N, S and P2 show a class that lacks a loop, and S2 has R1's scalar loops alone. P1 and P2 name
runners. The part ends with the outcome written here as section 11, the predictions scored, and the
row's **Done**. The tool can be written on made-up files in JMH's format once 662a fixes the rows'
names.

*31 December 2026:* the tool is built on `varka-662e-costs`, before the readings. Section 11 had the
steps that were left, and holds the outcome since 1 January 2027. What this section and appendix D
leave open, and the tool settles:

- **It holds the names of the 74 loops** (36 and 38 methods), as `main` of vechrono has them at
  `ca04924f7`, and reads form, arrival, operation and body from each. A file with a loop missing,
  unknown, twice or without its allocation is refused. So are files of two commits, one run given
  twice, and a width whose two runs are not two or differ in CPU, JDK, vectors or command.
- **A body has a word, not a layout's letter:** `R1`, `R1 narrow`, `R1 scalar`.
- **A scalar body must beat the narrow choice too** by the band, even where that does not stand for
  R1's choice.
- **A loop is a fallback where either run allocated a byte a value or more**, since a loop that
  only sometimes compiles to vectors gives no time of its form.
- **A fallback in any of the 74 loops is refused**, with the loop, its bytes, the file and the
  width (section 7, item 3). `rule` refuses a table that holds one.
- **An arriving line reads both ways:** the form, or R1, wins by the band, or a tie goes to R1.
- **`rule` also prints** each loop whose two runs lie the band apart. Predictions 1, 2 and 4 are
  read from the `default` and `arriving` lines, prediction 3 from no line (section 7).
- **Its self-test plants its own faults:** 38 edits of the tool, each of which must fail a check.

*31 December 2026, later:* section 7, item 3 changed, and the tool with it, on
`varka-662f-fallback-rule`. The table has no column `ok` or `fallback`, since a table with a
fallback is not written.

*1 January 2027,* before any reading that counts, on `varka-662g-table-rules`:

- **The limit of a fallback is a tenth of a byte a value**, not the byte of the 31 December text.
  The number is a run's mean, so a byte would pass a loop that ran in Java for a part of one
  iteration. In the 53 results files of the library a clean loop reads under 0.001 and the least
  other reading is 0.188, which in the study's loops of 512 values would be one vector of 512 bits a
  call.
- **All three widths are asked for**, of a table given to `rule` too. Files at 128, 256 or 512 bits
  missing are refused: without the two at 512 bits the project's defaults would come from 256 bits
  alone and nothing would say so.
- **Two CPUs at one width** are two pairs, each with its rows and its defaults. The tool took them
  for four runs of one and refused.
- **The narrow choice has no part in the rule at 128 bits.** At two lanes the library's
  `choosePartsNarrow` calls `chooseParts`, so a difference between the two is noise.
- **A refusal has one line a file** and says to write the loops anew: a loop with the same bytes in
  both runs would fall back again as it is.
- **The self-test** plants 41 faults.

## 7. The decision rule, as it stands now

`VARKA-662.md` 4.10 holds, steps 1 to 6, with these changes:

1. **The classes** are section 4's. Interval is `add` alone and stored is `micros` alone.
2. **A form's layout** is one, but for `choosePartsNarrow`, which stands for R1's choice where it
   is the faster by the band. The scalar loops are R1's and, in its four
   operations, R2's.
3. **A fallback makes the readings unusable, whatever the form.** Where any loop, vector or scalar,
   allocated a byte a value or more in either run (*1 January 2027:* a tenth of a byte, 6.4),
   `table` refuses the files, names each such loop and writes nothing. No class is lost by a
   fallback, and none is won by one: a scalar or a narrow loop stands for its form only where it is
   faster by the band than a vector loop that was timed. The form is not left *undecided* instead,
   because the table would still show a time that is not the form's, and the project's default would
   pass in silence to the next reading of item 5.
4. **The arriving lines** (step 5) are three: values that arrive as R2, as R3 and as R4, each
   against R1 with its conversion.
5. **The project's defaults** (step 6) read an AVX-512 runner at 512 bits first, then the EPYC 7763
   at 256 bits. The laptop is gone from the order.
6. **A ratio is between the lesser means of two runs.** The band stays 1.3; under it is a tie, and
   a tie goes to R1, then R3, R4, R2.

**Item 3 was corrected on 31 December 2026**, before any reading that counts, and without regard to
which form it favours. It had put R3 or R4 *out* of a class where their vector loop fell back, and
4.10 let R1's and R2's scalar loops stand in there. Both took a fallback for a property of the form.
It is one of the loop as written: C2 counts the nodes it makes, and past 18,000
(`NodeCountInliningCutoff`) it inlines no more of the library's methods, so vectors go to the heap.
In vechrono's compile logs every loop that allocated had a call refused for this limit, and no other
loop did; written out in calls of the Vector API, none of the loops allocates at any width
(vechrono's pull request 139, with the logs' runs and the bytes of each loop before). Should a
fallback have another cause one day, such as an operation that a CPU lacks, the refusal still holds:
the lead then reads C2's log and changes the loop or, with a reason written here, this rule.

**The owner's answers on the rule are kept, but for half of one.** All three whole-range forms are
built whatever this says; R2 only where it wins, behind its batch guard; a scalar body where the
scalar loops win a class; a column that arrives as epoch nanoseconds is admitted. Answer 5 of
`VARKA-662.md` section 15 also gave a scalar body to a class where no vector loop has a reading. By
item 3 there is no such class, since the files are refused, so that half has nothing to act on. It
would again if a CPU lacked an instruction that a loop needs; section 10 asks the owner.

**Predictions**, scored by 662e:

1. Over Spark's parts R1 is the default of every class but `chain`, at every width, by a win or a
   tie.
2. For values that arrive as R2, `less` and `chain` are 1.3 times faster in R2 than in R1 at 256
   bits or more.
3. No row falls back at 128 bits but, at most, the chains.
4. The scalar loop wins no class at 256 or 512 bits.

*31 December 2026:* prediction 3 is missed. In the loops as they were first written, others than the
chains fell back at 128 bits, `lessSeconds`, `chooseDays` and `zoneDays` among them (the table of
vechrono's pull request 139). The cost table cannot score it, since it takes no fallback.

## 8. What of row 699 could start before the numbers

No sheet of row 699 is written. "Needs no numbers" and "can start today" are two questions.

| work of row 699 | needs a number? | what it waits for |
| :--- | :--- | :--- |
| the cache's struct in and out, the null tests, `coalesce`, the conformance suites, the first census claims (`VARKA-662.md` 4.11) | no | row 661 merged (part A, the types, is built on `varka-661a-types`; the claims need its later parts) and row 653's census form; and three answers from a JVM with Spark, which a probe suite on GitHub can give |
| R1's kernels: the cast to microseconds, the fields on the microsecond word, `second` with its fraction, the comparisons and the choices, `add` | no. R1 is the storage and is built whatever the numbers; only whether it is the *default* is open, and prediction 1 says it is | the storage item |
| the conversion nodes among R1, R3 and R4 | no. All three forms are built, and the library settles the divisions | 662d, for the proof line each node carries; row 661 part A for the types |
| R3's and R4's kernels | their order only (the rule's `order` line) | the conversion nodes; 662e for the order |
| the hashes | no. They read R1's words | the storage item |
| R2's kernels with their batch guard | yes: the `r2` line | 662e |
| a column that arrives as epoch nanoseconds | no, by the owner's answer; the arriving line only says what it gains | a source that hands a kernel such a column; none does today |
| the option's defaults, a scalar body | yes | 662e |

**So nothing of row 699 can start today, and two things can start before the numbers:** the plan
and probe of the storage item once `varka-661a-types` merges, then R1's kernels behind it; and the
conversion nodes once 662d has merged too. The numbers then set defaults on kernels that exist.

**One wait gets weaker.** Row 699 reads row 698's verdict for 128 bits. Row 698 asks about a pair
whose words lie side by side in one buffer, as a 128-bit decimal's do, and must be split by a
two-vector `rearrange`. A nanosecond timestamp's words are in two buffers, so its loads need no
rearrange, and 662c's 128-bit files answer for it directly. Row 698 stays for the decimal pair.

**One lowering to port.** Varka's long-lane division under 2^52 corrects its estimate with a
compare, which is a mask. `ClockFields.quotient` subtracts half a divisor first and needs no
correction. Row 699's plan takes the second for two lanes.

## 9. What was checked for this plan, and what was not

- The two proof files, written from the appendices with 5.8's sums: Z3 5.1.0 and cvc5 1.4.1 each
  give the expected answer on all 34 and 30 checks.
- `nanos_less.smt2` of 6.3, behind the prelude: both solvers give the two expected answers (the
  file as built has four checks). A
  Python model agreed on 200900 pairs with the ends of a long among them.
- `ClockFields.quotient` modelled in Python doubles for `t / 3.6e12`, `t / 6e10`, `t / 1e9` and `t
  / 1000`: no difference on 300000 random times of day each and on both sides of quotient
  boundaries (all of them for the first two, a sample for the others).
- The formulas of `hourParts`, `secondParts` and `chainParts` against exact integers on 100000
  values.
- **Not checked:** the Java of section 5 was read against the library's signatures and never
  compiled. That `S2L` from the first two of four shorts, and `L2S` back, lower at two lanes is
  `VARKA-662.md` 4.3's reading of a JVM on 28 November 2026.

## 10. For the lead and the owner

**The lead's**, each with the default this plan takes:

1. **The dead text of `VARKA-662.md`** (sections 5 to 14 and 16 to 18, and the appendices but A, B,
   D and J) is marked and left in place: removing it is a change of thousands of lines. Default:
   remove it in a plan-only pull request at the row's close, when A, B, D and J have been used too.
   *1 January 2027:* not done with the close: row 699's plan still cites that file. It is the
   lead's to order.
2. **The first reading for the project's defaults** was the laptop at 512 bits. That order was the
   lead's reading of the owner's "AVX-512 has high priority", not the owner's words. Default: an
   AVX-512 runner.
3. **The values that arrive as R3 and R4**, eight loops, are new here. Default: keep; dropping them
   changes no default over Spark's parts.

4. **The compare with no mask at two long lanes** was row 698's question (`VARKA-662.md` 4.13 and
   section 12). (a) The default: 662a holds it for the timestamps, since without it every compare,
   choice and chain falls back at 128 bits, and row 698 keeps the load of a pair. (b) Leave it to
   row 698; then the rule's 128-bit lines name scalar bodies until that row reports. *31 December
   2026:* (a) was taken. Under section 7, item 3, (b) would have given no table at any width.

**The owner's:** nothing here blocks the start. Three answers or questions are touched, and the
third is open:

1. *Answer 8 of 28 November 2026*, that the loops' Java be generated in Varka's test sources, is
   not followed. (a) The default and the recommendation: 74 loops by hand over the library's tested
   forms, with no generator. (b) A generator in vechrono, about 900 lines more.
   **Answered on 30 December 2026: (a).**
2. *Question 4 of `VARKA-662.md` section 15*, which division the study times, lost both its
   candidates (section 3). The recommendation: withdraw it.
3. *Answer 5 of the same section*, a scalar body where no vector loop has a reading. (a) The default
   and the recommendation: it waits, since every loop has a reading now that none falls back. If a
   CPU's own lack makes one fall back later, another CPU is measured at that width in its place,
   since the table takes no gap, and the scalar body of the first is asked for then. (b) Such a loop
   takes the scalar body at once, and the rule reads a table with a gap.

## 11. The outcome

*1 January 2027.* The six files are of vechrono's commit 808fcab, which has the loops of its pull
request 139. They are on its branch `nanos-forms-results`, under `bench/results/`:

| CPU, bits | runs | files |
| :--- | :--- | :--- |
| EPYC 7763, 128 (`-XX:MaxVectorSize=16`) | 53051584318, 53051592780 | `nanos-forms-128bit-epyc7763-2026-12-31.txt`, `-2.txt` |
| EPYC 7763, 256 | 53051567556, 53051576211 | `nanos-forms-epyc7763-2026-12-31.txt`, `-2.txt` |
| EPYC 9V74, 512 | 53051602302, 53051611179 | `nanos-forms-epyc9v74-2026-12-31.txt`, `nanos-forms-epyc9v74-2027-01-01.txt` |

Each file's own header has the CPU and the width. No loop fell back: none of the 74 allocated a
thousandth of a byte a value in any run. Z3 and cvc5 prove the 35 checks of
`nanos_representations.smt2`, the 30 of `nanos_guards.smt2` and the 4 of `nanos_less.smt2`, run
again on 1 January 2027. The cost table is `results/VARKA-662/nanos_representation_costs.tsv`, 222
rows. What the rule of section 7 says of it, as `results/VARKA-662-rule.txt` holds it (nanoseconds a
value; "R1 scalar" is the plain loop over Spark's parts):

    epyc7763 at 128 bits
      default   compare   R1 scalar 0.584 wins; R3 5.542 (9.49 times), R4 6.237 (10.68 times), R2 2.464 (4.22 times)
      scalar    compare   the scalar loop stands for R1: its vector loop takes 2.58 times its time
      default   choice    R1 scalar 1.124 wins; R3 8.343 (7.42 times), R4 9.581 (8.52 times), R2 scalar 3.374 (3.00 times)
      scalar    choice    the scalar loop stands for R1: its vector loop takes 1.63 times its time
      scalar    choice    the scalar loop stands for R2: its vector loop takes 1.47 times its time
      default   interval  R1 0.361 wins; R3 6.757 (18.72 times), R4 8.220 (22.77 times), R2 3.923 (10.87 times)
      default   clock     R1 scalar 1.822 wins; R3 3.970 (2.18 times), R4 3.341 (1.83 times)
      scalar    clock     the scalar loop stands for R1: its vector loop takes 1.34 times its time
      default   date      R1 6.827 first of a tie of R1, R4; R3 9.436 (1.38 times), R4 6.823 (1.00 times)
      default   truncate  R1 scalar 1.733 wins; R3 6.311 (3.64 times), R4 4.191 (2.42 times)
      scalar    truncate  the scalar loop stands for R1: its vector loop takes 1.67 times its time
      default   zone      R1 0.951 wins; R3 5.717 (6.01 times), R4 9.766 (10.27 times)
      default   stored    R1 0.171 wins; R3 3.245 (18.98 times), R4 3.277 (19.16 times)
      default   chain     R1 scalar 2.527 wins; R3 12.809 (5.07 times), R4 10.388 (4.11 times), R2 scalar 5.204 (2.06 times)
      scalar    chain     the scalar loop stands for R1: its vector loop takes 2.16 times its time
      scalar    chain     the scalar loop stands for R2: its vector loop takes 1.91 times its time
      arriving  compare   as R2: R2 0.856, R1 4.881: R2 wins, 5.70 times as fast
      arriving  chain     as R2: R2 4.103, R1 11.705: R2 wins, 2.85 times as fast
      arriving  compare   as R3: R3 1.253, R1 4.593: R3 wins, 3.67 times as fast
      arriving  chain     as R3: R3 5.826, R1 12.279: R3 wins, 2.11 times as fast
      arriving  compare   as R4: R4 1.258, R1 4.186: R4 wins, 3.33 times as fast
      arriving  chain     as R4: R4 3.772, R1 12.958: R4 wins, 3.44 times as fast
    epyc7763 at 256 bits
      default   compare   R1 0.326 wins; R3 2.169 (6.65 times), R4 2.327 (7.14 times), R2 0.707 (2.17 times)
      default   choice    R1 0.490 wins; R3 3.523 (7.19 times), R4 4.061 (8.29 times), R2 2.163 (4.41 times)
      default   interval  R1 0.198 wins; R3 3.629 (18.33 times), R4 4.272 (21.58 times), R2 2.074 (10.47 times)
      default   clock     R1 1.258 wins; R3 1.992 (1.58 times), R4 1.689 (1.34 times)
      default   date      R1 3.417 first of a tie of R1, R4; R3 4.736 (1.39 times), R4 3.418 (1.00 times)
      default   truncate  R1 1.455 wins; R3 3.209 (2.21 times), R4 2.378 (1.63 times)
      default   zone      R1 0.216 wins; R3 2.639 (12.22 times), R4 3.753 (17.38 times)
      default   stored    R1 0.096 wins; R3 1.776 (18.50 times), R4 1.851 (19.28 times)
      default   chain     R1 1.953 wins; R3 5.851 (3.00 times), R4 4.458 (2.28 times), R2 4.110 (2.10 times)
      arriving  compare   as R2: R2 0.172, R1 1.703: R2 wins, 9.90 times as fast
      arriving  chain     as R2: R2 1.789, R1 4.858: R2 wins, 2.72 times as fast
      arriving  compare   as R3: R3 0.264, R1 1.271: R3 wins, 4.81 times as fast
      arriving  chain     as R3: R3 2.082, R1 5.415: R3 wins, 2.60 times as fast
      arriving  compare   as R4: R4 0.283, R1 1.408: R4 wins, 4.98 times as fast
      arriving  chain     as R4: R4 1.360, R1 5.874: R4 wins, 4.32 times as fast
    epyc9v74 at 512 bits
      default   compare   R1 0.197 wins; R3 1.156 (5.87 times), R4 0.597 (3.03 times), R2 0.267 (1.36 times)
      default   choice    R1 0.234 wins; R3 1.787 (7.64 times), R4 1.171 (5.00 times), R2 0.853 (3.65 times)
      default   interval  R1 0.152 wins; R3 1.724 (11.34 times), R4 1.156 (7.61 times), R2 0.778 (5.12 times)
      default   clock     R1 0.468 first of a tie of R1, R4; R3 0.871 (1.86 times), R4 0.442 (0.94 times)
      default   date      R1 1.622 first of a tie of R1, R4; R3 2.330 (1.44 times), R4 1.622 (1.00 times)
      default   truncate  R1 0.532 first of a tie of R1, R4; R3 1.194 (2.24 times), R4 0.548 (1.03 times)
      default   zone      R1 0.122 wins; R3 1.191 (9.76 times), R4 1.473 (12.07 times)
      default   stored    R1 scalar 0.071 wins; R3 0.792 (11.15 times), R4 0.521 (7.34 times)
      scalar    stored    the scalar loop stands for R1: its vector loop takes 1.32 times its time
      default   chain     R1 0.823 wins; R3 2.415 (2.93 times), R4 1.312 (1.59 times), R2 1.515 (1.84 times)
      arriving  compare   as R2: R2 0.118, R1 1.016: R2 wins, 8.61 times as fast
      arriving  chain     as R2: R2 0.653, R1 1.995: R2 wins, 3.06 times as fast
      arriving  compare   as R3: R3 0.238, R1 0.653: R3 wins, 2.74 times as fast
      arriving  chain     as R3: R3 0.913, R1 2.152: R3 wins, 2.36 times as fast
      arriving  compare   as R4: R4 0.237, R1 0.696: R4 wins, 2.94 times as fast
      arriving  chain     as R4: R4 0.512, R1 1.879: R4 wins, 3.67 times as fast
      apart     chainSecondsFromSeconds: its two runs gave 1.289 and 0.913
      apart     chainPartsFromDays: its two runs gave 1.879 and 2.838
      apart     convertDaysToOneLong: its two runs gave 0.556 and 0.393
    the project's defaults, each from the first of these readings that has one: epyc9v74 at 512 bits; epyc7763 at 256 bits
      project   compare   R1 (epyc9v74 at 512 bits)
      project   choice    R1 (epyc9v74 at 512 bits)
      project   interval  R1 (epyc9v74 at 512 bits)
      project   clock     R1 (epyc9v74 at 512 bits)
      project   date      R1 (epyc9v74 at 512 bits)
      project   truncate  R1 (epyc9v74 at 512 bits)
      project   zone      R1 (epyc9v74 at 512 bits)
      project   stored    R1 scalar (epyc9v74 at 512 bits)
      project   chain     R1 (epyc9v74 at 512 bits)
      order     R1 (the storage; 9 classes), R3 (0), R4 (0)
      r2        nowhere a default

**In words.** Spark's parts, R1, are the default of every class at every width, and nothing is
undecided. R1 wins 22 of the 27 readings and is first of a tie in the other five: the date at each
width, and the clock fields and the truncation at 512 bits, each with R4.

**Row 699 builds R1, R3 and R4 in the order R1 (the storage; 9 classes), R3 (0), R4 (0), and R2 for
no class.** R3 stands before R4 only because the rule names it first: neither is a default anywhere.
The times favour R4. At 512 bits it is the faster of the two in every class but the zone, and it
ties R1 in three, where R3 ties in none; so the lead may well build R4 first.
The owner's answers of `VARKA-662.md` section 15 stand with it. A scalar body is asked for, by
answer 5, where the plain loop wins: at 128 bits for the comparison, the choice, the clock fields,
the truncation and the chain, and at 512 bits for the microseconds alone.

*The same day, by the owner's word:* none of the other three forms is built in milestone 9. Row 699
keeps R1, and R2, R3 and R4 are row 878 of milestone 10. The scalar bodies go with them.

**Two questions that other plans left to this row.** Blending the nanoseconds as shorts
(`choosePartsNarrow`) is a tie with widening them: 0.466 against 0.490 at 256 bits, 0.226 against
0.234 at 512. One long at precisions 7 and 8 (`VARKA-679.md` question 13) was not timed. At nine
digits one long is no default over Spark's parts, and the other two differ by a factor alone, so
nothing here asks the library for them.

**The predictions of section 7:**

1. *Held.* R1 is the default of every class but `chain`, by a win or a tie, and of `chain` too.
2. *Held.* For values that arrive as R2, the lines `arriving` give R2 9.90 and 8.61 times R1's speed
   for `less`, and 2.72 and 3.06 for `chain`, at 256 and at 512 bits.
3. *Missed*, by the loops as they were first written (section 7). As written now, none falls back.
4. *Missed*, by one class: `stored` at 512 bits, where the plain loop wins. At 256 bits it wins
   none.

**What these numbers do not say.**

- *The clock class is a mean of two loops, and they differ.* At 512 bits the second with its
  fraction takes 0.473 in R4 and 0.642 in R1, and the hour 0.413 and 0.341. The tie goes to R1.
  At 128 bits the plain loop's win, 1.34, is the second's alone: 1.885 against 3.191, where the hour
  is a tie, 1.761 against 1.862. A scalar body for the hour gains nothing beyond the band.
- *The scalar win at 512 bits is close to the band*, 1.32 against 1.3. By the two runs' pairs it
  lies between 1.25 and 1.39, and the whole difference is a fortieth of a nanosecond a value.
- *A scalar loop here is a plain Java loop over arrays.* C2 may make vectors of it, as it can of the
  copy of the microseconds. A body that Varka emits is to be timed as what it is.
- *The operands arrive in Spark's parts*, and a result leaves in them. Where they arrive in another
  form, that form wins its comparison and its chain by 2.11 to 9.90 times, as the `arriving` lines
  say. No source hands Varka such a column today.
- *128 bits is an x86 CPU held to them*, and no Arm CPU was read.
- *512 bits is one CPU*, a Zen 4 whose 512-bit datapath `sql/varka/HARDWARE.md` lists as not
  measured. Section 6.2 named the Xeon 8573C first. A CPU with full-width 512-bit units may move the
  readings near the band.
- *Some loops keep another speed in each start of the JVM*, and a run's figure is the mean of its two
  starts. Three loops lie the band apart between their runs for it, all at 512 bits and none of them
  one that a default rests on. Read by the fastest of the four starts, or by the slowest, every
  default stays; by the slowest, one long ties R1 for the comparison at 512 bits (1.21).
- *The lines `arriving` compare with the vector loops over R1.* No plain loop was timed for values
  that arrive in another form. At 128 bits, where the plain loop over R1 is the faster, the gain of
  staying in that form is less than those lines say.
