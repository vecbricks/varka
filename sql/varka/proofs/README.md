# `sql/varka/proofs`

Machine-checked proofs of Varka's arithmetic lowerings, in SMT-LIB. `dev/varka_prove.sh` runs them
in the linters' job, each under one solver, and under Z3 and cvc5 in the nightly, and fails on any
verdict other than the one each check expects. They began with VARKA-240 (`sql/varka/plans/m7/VARKA-240.md`);
VARKA-241 added the long lane's division forms, and VARKA-242 the calendar's divisions,
`floorMod7` and the leap hash.

| file | what it holds | written by |
| :--- | :--- | :--- |
| `java.smt2` | the prelude: Java's `int` and `long` operators over SMT-LIB's integers, each defined as the JLS defines it, and doubles by their rounding | hand |
| `java_check.smt2` | the prelude against the JVM: each operator over boundary operands, the expected values computed by Java | `VarkaProofFiles` |
| `int_mulhi_divide.smt2` | the int lane's multiply-high division (VARKA-149) exact for every divisor in use, with `signedMagic`'s constants | `VarkaProofFiles` |
| `long_divide.smt2` | the long lane's division forms (floor and, for a day, truncating; and for a millisecond and a second the split floor division of `unix_millis`, `unix_seconds` and `CAST(ts AS BIGINT)`, VARKA-667 and VARKA-669) exact under `ConstDivide.EXACT_DIVIDEND_BOUND` for every divisor in use (the day split's division of a remainder under `2D` only for the coverage rows' divisors, 24 and 3, VARKA-103; and the day-time cast to an `HOUR` or `MINUTE` end, the whole days and then the whole units of the rest, `x - x % unit` over every long), and the conversion form's exact bound past it (VARKA-241); `VarkaDivisorProofSuite` fails on a divisor the compiler builds that it leaves out (VARKA-496), `time_bucket`'s width apart, the query's literal, proven for any divisor (VARKA-339); and the form with no mask, `longDivide=HALF_FIRST`, proven for every divisor from 2 to `2^52 - 1` in magnitude, both signs (VARKA-699) | `VarkaProofFiles` |
| `chrono_divide.smt2` | every calendar division site (`ChronoDivide`): the magic form with its carry exact over the site's dividends and first failing where the table says, and both double forms exact over the range (VARKA-242) | `VarkaProofFiles` |
| `floor_mod7.smt2` | `emitFloorMod7`'s four forms, `Math.floorMod(v, 7)` for every int, by lemmas over each fold's digits (VARKA-242), and `LOW_PRODUCT`'s last step, a multiply that wraps, by one lemma for the wrap and one for the top bits (VARKA-826) | `VarkaProofFiles` |
| `leap_hash.smt2` | the leap flag's perfect hash and its unsigned compare exact over every biased year to `LEAP_HASH_MAX_BIASED_YEAR`, over bit-vectors (VARKA-242) | `VarkaProofFiles` |
| `value_range.smt2` | the value-range lattice (`VarkaValueRange.Bounded`): each of its eleven operations sound over symbolic ends, `mul` over the reals, every stated rule pinned to the code at sample intervals (VARKA-281) | `VarkaProofFiles` |
| `range_analysis.smt2` | the range analysis's arithmetic arms (`VarkaRangeAnalysis`) sound over Java's wrapping, in the witness form below, each pinned to the analysis's own answer on a sample tree (VARKA-281); and that a checked int `+`, `-`, `*` or negation whose check the compiler removes does not overflow on the lane values, an operand past int32 read as any int; the leaves, division by any constant with the divisor symbolic, and the arms that rest on a premise (a guard, the producer guard under `ARMED`, the admission of a calendar node), each premise stated as an assertion ("The range analysis, arm by arm") | `VarkaProofFiles` |
| `range_calendar.smt2` | the analysis's calendar rules - `add_months` with the month count symbolic, `last_day`, `trunc`, `make_date`, the fields - over `java.time`'s closed forms, pinned to the JVM; swept independently by `VarkaRangeRulesSuite` (VARKA-281) | `VarkaProofFiles` |
| `time_bounds.smt2` | the six bounds `VarkaTimeCompiler` states on the long lane, under the `TIME` type's range (VARKA-281) | `VarkaProofFiles` |
| `nanos_count.smt2` | the count of `timestampadd(NANOSECOND)` as `VarkaNanosCompiler` splits it, its lift inside the constant division's bound for every guarded count and every int, the two parts its floor quotient and remainder by 1000, and the carry of the sum of two parts taken as a sign; and the two words of `unix_nanos`, `m * 1000 + n` under the guard on `m`, which leaves out 999 values of 21 digits, a high word without its carry refuted (VARKA-675) | hand |
| `zone_fold.smt2` | the sum of an instant and the offset of a time zone that never changes, as `VarkaZoneCompiler` emits it: no wrap under its 18-hour guard for any offset, and a wrap one microsecond outside (VARKA-657); and the count a field of the clock reads there with no guard, no wrap for any instant and the local time less whole days (VARKA-879) | `VarkaProofFiles` |
| `zone_step.smt2` | one step of the local time of an instant, as `VarkaZoneLowering` emits it, a masked add or a blend: the offset in force added with no wrap for an instant 18 hours inside a long's ends; and the step with no mask, `((at - 1 - x) >> 63) & delta`, equal to it while the batch's span is a long (`STEP_NO_MASK_MAX_SPAN`), with the witness past that bound; the steps of a local time with no mask, exact up to `LOCAL_MAX_SPAN`, and the sums of differences that give a gap's end and a kept offset (VARKA-689); the faults `VarkaZonePlantedFaultSuite` plants, tied to the lowering (VARKA-684) | `VarkaProofFiles` |
| `zone_bucket.smt2` | the bucket table of a time zone's offsets (`VarkaZoneTable`): the clamped bucket of every long inside the table and that of an instant from 1900 to 2100 its floor quotient, a word giving back the two offsets packed into it, the closest two changes of any zone in two buckets, and the sum without a wrap; the clamp, the last live bucket and the bucket's width each shown to be needed (VARKA-686) | `VarkaProofFiles` |
| `zone_local_bucket.smt2` | the bucket table of a zone's local times (`VarkaZoneTable.packLocal`): the instant that each of the three rules for a gap and an overlap reads from the end of a change's window and its two offsets, for any offset to keep, and from a bucket with no change; a window in at most two buckets, one that starts before the table in the first alone, and two windows a bucket apart in none together; the narrower readings each shown to be wrong (VARKA-693) | `VarkaProofFiles` |
| `nanos_representations.smt2` | each conversion between the four forms of a nanosecond timestamp (VARKA-662: Spark's microseconds and nanoseconds, one long of nanoseconds, seconds with nanoseconds, days with nanoseconds), in wrapping long arithmetic: exact under its range condition on the first word, and wrapping one step outside it at either end; the order and the equality of each two-word form those of the exact values; and the cast to microseconds the floor, the truncating quotient wrong. The ranges are derived from the units in `VarkaProofFiles` until row 699's conversion nodes state them; 35 checks | `VarkaProofFiles` |
| `nanos_guards.smt2` | the guards of those conversions and of a nanosecond timestamp's sums and floors (VARKA-662), each a lane formula whose sign bit is set exactly where the value is outside its range: the window `(v - lo) \| (hi - v)`, for any window under `2^63` wide and at each conversion's, a wider one refuted; the sum's `(x ^ r) & (y ^ r)`; and the floor's `x & ~r`; no kernel holds them yet (row 699); 30 checks | `VarkaProofFiles` |
| `nanos_less.smt2` | whether one nanosecond timestamp is before another as the sign of a long and with no mask, for two long lanes (VARKA-662), over bit-vectors: exact for every first word and second words under a day of nanoseconds, and for one word alone; second words of any size, and their difference in place of its sign, refuted; no kernel compares so yet (row 699) | `VarkaProofFiles` |
| `bitmap.smt2` | `bitmap_bucket_number` and `bitmap_bit_position` as the compiler lowers them, two blends, a mask and a logical shift, equal to Spark's `BitmapExpressionUtils` for every long, `Long.MIN_VALUE` included (VARKA-335) | `VarkaProofFiles` |
| `narrow_wrap.smt2` | the widened arm's reduction, `(x << s) >>a s` with `s = 32 - w`, the sign extension of the low `w` bits for every int, and the ring operations commuting with it (VARKA-330) | `VarkaProofFiles` |
| `narrow_overflow.smt2` | the native arm's checked add and subtract, `a op b != s op b` with the saturating SADD and SSUB, set exactly at the lanes whose exact result leaves the type's range (VARKA-330) | `VarkaProofFiles` |
| `narrow_range.smt2` | the range compare `r < min || r > max` that is Spark's `checkOverflow` for a byte or short result, both ends and one past each, which is also the checked multiply's test, formed in the int lane on either arm (VARKA-330), and a `NULL` range guard's clearing of that mask from its word, which keeps a lane valid exactly when it was valid and in range (VARKA-481) | `VarkaProofFiles` |
| `narrow_deferred.smt2` | the deferral law `wrap(u op v) = wrap(wrap(u) op wrap(v))` for `+ - *` at both widths, its fixpoints at the int lane's ends, and a compare refuted as a ring node so it forces the wrap (VARKA-330) | `VarkaProofFiles` |
| `ym_divide.smt2` | `ym / d` as the compiler lowers it, the truncated quotient moved one step away from zero by the remainder, equal to `IntMath.divide(months, d, HALF_UP)` for every int dividend and each of 409 literal divisors, every wrap of the lane in place; Z3 about 4 s, cvc5 about 2 minutes; the divisor symbolic as well was out of reach for Z3 in 50 s (VARKA-89) | `VarkaProofFiles` |
| `dt_arith.smt2` | the day-time interval product `dt * k` by an integral literal as the compiler lowers it, a range guard then a wrapping multiply: the guard admits exactly the longs whose product by `k` is a long, which is where `Math.multiplyExact` does not raise, and under it the wrapping product is the true one, for each factor in `VarkaProofFiles.DT_FACTORS`; a bound one further out and the symmetric bound refuted; and `dt / k` for each divisor of a day in `VarkaProofFiles.DT_DIVISORS`, the day split with its `HALF_UP` bias on the remainder of the day's floor, equal to Guava's `HALF_UP` for every long with the bias one off and a missing negation refuted, and each decimal literal of `DT_FRACTIONS` under its guard equal to Spark's `HALF_UP` of `x * u / 10^s` or `x * 10^s / u`; and the same guard for the year-month product `ym * k` at the int lane, for each factor in `VarkaProofFiles.YM_FACTORS`; and `make_dt_interval`'s products, the days' exact under its guard and the hours' and the minutes' for every int, and its checked sums, which answer exactly where Spark does not raise, with the days added last refuted (VARKA-103) | `VarkaProofFiles` |
| `int_checked_multiply.smt2` | the checked int multiply's two forms: the product of two ints is a long, its high word differs from the sign of its low word exactly where it is no int (a logical shift and a compare with zero refuted), and each form's value is the product where it is an int (VARKA-95) | `VarkaProofFiles` |
| `dt_quotient.smt2` | the day-time interval's quotients that round half away from zero (VARKA-103): by a literal that does not divide a day, half the divisor added with the interval's sign before one truncating division, inside that division's bound (half added to both signs refuted), and by a column, the wrapping test of the remainder against half the divisor for every divisor (the doubled remainder refuted, and the half as a sum that wraps); and by a decimal column, the bound that keeps the scaled interval a long at each scale, one past it refuted, and that a cut at 39 digits before the rounding changes no answer (rounded up there first refuted) | `VarkaProofFiles` |
| `decimal_slot.smt2` | the decimal leaf's digit check, `(lo + B) UGT 2B` with `B = 10^p - 1`, the low words outside `[-B, B]` exactly, at every precision from 1 to 18 with the leaf's own bound, a comparand one off refuted, and over every non-negative long bound, over bit-vectors (VARKA-347) | `VarkaProofFiles` |
| `decimal64.smt2` | the long lane's decimal forms over integers, every multiplier one of Spark's `Decimal.POW_10`: the rescale by `10^k` of a value within `p` digits exact and within `p + k` digits at every `p + k <= 18`, and at `p + k = 19` per pair a wrap or a product past 18 digits; a comparison of the rescaled long the comparison of the two rationals at every pair of scales; within 18 digits the negation exact and both forms of `abs` the magnitude (VARKA-348); `+` and `-` of operands rescaled to the result's scale exact and within the result's precision wherever it is at most 18 digits, and `*` in two layers, a bound on the product of two unknowns each within its precision, then the wrap's identity on any integer within that bound (VARKA-349) | `VarkaProofFiles` |
| `decimal_scale.smt2` | the `HALF_UP` division of a decimal's unscaled value by `10^k` (`VarkaDecimalScale`), over integers at full width: identity (1), `floor(floor(n / 2^(k-1)) / 5^k) = floor(2n / 10^k)`, and (2), the `+ 1` and halving as `HALF_UP`, at every `k` from 1 to 39; per table entry (`k` and one of ten dividend bounds) the round-up multiplier's claim `floor(N * c / 2^L) = floor(N / 5^k)` to its computed first failure minus one, which is past the pre-shifted bound, and its failure there; Spark's product cut to 39 digits before the rounding (`MathContext(39, DOWN)`) and the exact product round to one quotient, or both overflow, per digit count and `k`; and the rounded quotient of a `d + k` digit value at most `10^d`, reaching `10^38` at `d = 38`; per two-word table entry the carry network of `N * c + 2^L`, no column's sum reaching `2^63` and the kept limbs the product's digits, its four-word twin at the four-word rungs (the 256-bit cut product), and `DOWN`'s network of `N * c` at the two-word rungs that rows 351 and 364 call, with a concrete ground of the four-word `HALF_UP` and two-word `DOWN` layers at `Nmax`; the `10^38` check of 11.4.5 and its boundary grounds; and the planted column-1 sum refuted where it cannot fire, witnessed at `N = 2^64 - 1` at two words and at four, with the unplanted network as its control (VARKA-363) | `VarkaProofFiles` |
| `casts.smt2` | the narrowings of a `BIGINT` to `INT`, `SMALLINT` and `TINYINT` (VARKA-332): under `LEGACY` the kernel's `L2I` and narrow store are the reduction mod `2^w` for every long, and under `ANSI` the range guard's two compares, the target's range read from `VarkaTypes.integralRange`, hold exactly where the long differs from its narrowing, where Spark raises `CAST_OVERFLOW`; the 32-bit sources are exhausted, and the int lane's guard is `narrow_range.smt2`'s; and the interval casts of a `BIGINT` (VARKA-332, `VarkaIntervalCastCompiler`): the guard of `INTERVAL YEAR` (bound `MAX_YEARS`) and of each day-time unit (bound `Long.MAX_VALUE / unit`) holds exactly where Spark raises `CAST_OVERFLOW`, the wrapped product is exact inside it, and each bound moved by one is wrong | `VarkaProofFiles` |
| `decimal_casts.smt2` | the 64-bit decimal casts' integer rules (VARKA-350, `VarkaDecimalCastCompiler`): per division by `10^k` of a `p`-digit value, truncating and `HALF_UP`, the dividend under the bound it states and the answer Java's `/` or `changePrecision`'s `HALF_UP`, the magnitude form's logical shift by `k` and division by `5^k` with the sign put back, and at the twelve `(p, k)` where the shifted magnitude can reach `2^52` its guard needed and one wider wrong; an arithmetic shift and a half one less refuted; the rescale down's precision check dead exactly where `p - k < P`, the rescale up's input guard `\|u\| <= 10^(P - k) - 1` exactly the target's precision with no wrap under it, one wider refuted; and the other order, the check after the multiply (Trino's), wrong at Trino's `184467440737095517`; the casts to `TINYINT`, `SMALLINT` and `INT` and into a decimal from an integral type or `BOOLEAN` join it with their parts. The divisions are a table, `VarkaDecimalCastProofFile.divisions()`, which `VarkaDecimalCastTableSuite` holds to the IR the compiler builds | `VarkaProofFiles` |
| `decimal_interval.smt2` | the casts of a decimal of 18 digits or fewer to an interval (VARKA-103 2.7, `VarkaDecimalCastCompiler.toInterval`), per type and end field of `VarkaProofFiles.DECIMAL_UNITS`: the guard admits exactly the values Spark does not raise on, for months and for microseconds, and under it the product, the one division (dividend under `2^52`) and the day split with the product inside it are `HALF_UP`; the first without the half and the second without the sign's bias refuted | `VarkaProofFiles` |
| `decimal_divide.smt2` | both forms of the long lane's constant division (`long_divide.smt2`'s) exact below `2^52` for the decimal casts' divisors that file does not state, `10^10` to `10^15` and `5^1` to `5^18` but the `5^2`, `5^7` and `5^9` it states, which `VarkaDivisorProofSuite` reads from `VarkaDecimalCastProofFile.DIVISORS` (VARKA-350); 2352 checks, Z3 83 s and cvc5 24 s on the laptop, so `--lint` runs it under cvc5 as `CVC5_IN_LINT` lists it | `VarkaProofFiles` |
| `decimal_bound.smt2` | the floor and the ceiling of a `p`-digit value by `10^k`, with which Spark compares two decimals exactly where their common type drops `k` fraction digits (VARKA-810): for every `1 <= k <= p <= 38`, the dividend of the form the compiler builds within its bound with no wrap, and the quotient exact - `floor((v + 10^p + c) / 10^k) - 10^(p - k)` over two words, `c` being 0 or `10^k - 1`, and the arithmetic shift by `k` with the biased division by `5^k` over one long, guarded at the twelve `(p, k)` whose dividend can reach `2^52`, each guard one wider wrong; and a missing or shifted bias refuted; 1538 checks, Z3 10 s and cvc5 18 s on the laptop | `VarkaProofFiles` |
| `round_to_odd.smt2` | the AVX2 conversions from a long (VARKA-343, `VARKA-343.md` 2.3), over SMT-LIB's floating-point theory: the split `L2D` as three lemmas - both halves exact, and `hi * 2^32 + lo = v` - so the one rounding of their sum is `(double) v`; the bounded magic `(double) v` for `|v| <= 2^51` and wrong one past either end; `L2F`'s round-to-odd form `(float) v` for every long, by the sign (refuted without the `- s` in `m`) and per magnitude binade, beside Boldo and Melquiond's Theorem 3 at its instance per binade and its bound `k >= 2` shown tight; the truncated magic `D2L` (VARKA-343 part 343b2p) `(long) x` for every `|x| <= 2^51` per binade of `|x|` (53 checks), tight at the window's end, each step of its sequence refuted when left out, `F2L` reduced to it by the exact widening; each check after a `(reset)` (below); about 44 s under Z3 and 90 s under cvc5 on the laptop, 128 checks | `VarkaProofFiles` |
| `time_from_seconds.smt2` | `time_from_seconds` of a `DOUBLE` (VARKA-911, `VARKA-911.md` 3): the candidate count of microseconds is the answer or one below it for every value in the guard, over exact rationals beside each rounding's largest error, and not without the half taken off first; the digits of the half above it; and the guard's ends, where Spark's rounding leaves the day | hand |
| `fp_half_up.smt2` | the interval products and quotients' `HALF_UP` by a floating factor (VARKA-342, `VARKA-342.md` 2.4), over SMT-LIB's floating-point theory against Guava's `roundToInt` and `roundToLong`: per type the inclusive guard holds exactly the doubles Guava answers, inside it the truncation plus the tie's bump away from zero is Guava's answer, and the long's fraction is zero past `2^52`; each guard one double wider and the tie taken by `f > 0.5` refuted; the ties and row 103's product cells pinned; each check after a `(reset)`. It runs in the nightly CI workflow `varka-fuzz.yml` (its proofs job) under both solvers; PR Builds render and drift-check it only, `--lint` skipping it as `NIGHTLY_ONLY` lists it. The bounds are `VarkaIntervalCompiler`'s `HALF_UP_*` constants, held there ahead of the lowering, which waits for row 343's part 343b2 | `VarkaProofFiles` |
| `decimal128.smt2` | the 128-bit decimal's ring layer: a value as its two words, `hi * 2^64 + lo` with the low word unsigned, and the word lowerings of `<`, `<=`, `=`, `>`, `>=` and `<=>` equal to the comparisons of the values, a signed low compare refuted; and for every precision from 19 to 38 the load's check, two 128-bit compares against the constant pairs of `DecimalWords.bound`, declining exactly where `\|v\| > 10^p - 1`, a bound one off either way refuted (VARKA-359); the sum layer: the words' sum and difference, the carry and the borrow an unsigned compare, equal to the values' modulo `2^128`, and exact within `10^P - 1` for operands within `10^(P - 1) - 1` at every `P` from 19 to 38, with a witness one digit wider (VARKA-360); the product layer: `WideMul` by `10^0` to `10^18`, a limb of `2^32 - 1` and `Long.MAX_VALUE` (all non-negative), in the one-limb and two-limb forms, equal to the exact signed product with no sum wrapping, and the planted middle column's sum shown to wrap (VARKA-360b); the rescale layer: a pair or a long times `10^k` over a `WideMul`'s words, exact within `10^(38 - k) - 1` (VARKA-360b2); the column layer: `WideMul` of two longs, the four limb products' ring identity, the carry network with no sum wrapping, and the two sign corrections giving the signed product, at 32-bit limbs and at 16 as a reduced-width cross-check, the planted middle column's one-word sum shown to wrap by a `sat` witness (VARKA-361, part 361p); the shortcut layer: `PairMul`'s form N words equal to the product modulo `2^128`, a dropped cross term refuted, and exact at every `p1 + p2 <= 38`, past `2^127` at 39 (VARKA-362); the form C pair network's layers (`PairMul` with four limbs, not the long-right arm): the ring, the carry, the TWOS folds, the check of the 38-digit guard and the plant at `(2^64 - 1)(2^34 - 1)`, the carry and folds linear in the products' named low and high halves and the ring one polynomial identity (VARKA-362, part 362b3) | `VarkaProofFiles` |
| `wide_decimal_row.smt2` | the bytes of a decimal over 18 digits in a row, as `VarkaBlockRowWriter` writes them by two shifted words, equal to `BigInteger.toByteArray`'s shortest form for every 128-bit value (VARKA-871) | hand |
| `decimal_sum_chunk.smt2` | how many rows a 64-bit lane adds unchecked (milestone 10, item 168, a spike no kernel reads yet): for `DECIMAL` precisions 1 to 18, `INT` and `BIGINT`, the chunk's bound by an inductive step, sharp by one row, and for `DECIMAL` and `INT` its form over 1, 2, 4 and 8 lanes, the adding of the lanes included | `dev/varka_sum_chunk_proof.py` |
| `fp_round.smt2` | `RoundToIntegral(RINT)`, the `2^(p-1)` construction of `VarkaRoundingLowering` with its sign restored, equal to `fp.roundToIntegral RNE` for every `binary32` and `binary64` value over SMT-LIB's floating-point theory, signed zeros and NaN included, and refuted with the constant a binade lower or the sign dropped; and (VARKA-346) the cast's conversion `bits(t + 2^52) - bits(2^52)` exact for every integral `t` in `[-0, 2^52]`, wrong at `2^52 + 1`, and the floor the rounding and the remainder build from `rint`; each check after a `(reset)`, as `round_to_odd.smt2` runs them; a few seconds under each of Z3 and cvc5 on the laptop (VARKA-344) | `VarkaProofFiles` |
| `fp_remainder.smt2` | the float sum of `pmod` over `FLOAT`, `RN32(RN64(a + b)) = RN32(a + b)`, with the operands ordered `\|a\| <= \|b\|` by commutativity (a NaN operand kept explicit), and wrong narrowed toward zero (VARKA-346); the remainder's construction is held by 346a's tests until part 346p2, January 2027; cvc5 decides both checks in about 7 s and Z3 does not, so `--lint` runs it under cvc5 (`CVC5_IN_LINT`) | `VarkaProofFiles` |
| `int_round.smt2` | `round`, `bround` and `truncate` at scale `-k` on the int lane (`VarkaRoundingCompiler`): the signed remainder of the truncating quotient by `10^k`, wrapped, equal to `BigDecimal.setScale(-k, mode)`'s low 32 bits for every int and `k` from 1 to 9 (the quotient by each `10^k` proven in `int_mulhi_divide.smt2`), `bround` refuted with `round`'s steps or without its odd test, every value 0 past the type's digits, and each ANSI window of `TINYINT`, `SMALLINT` and `INT` exact, one past either end leaving the type (VARKA-344) | `VarkaProofFiles` |
| `long_round.smt2` | `round`, `bround` and `truncate` at scale `-k` over a `BIGINT` (`VarkaRoundingCompiler.preShiftForm`, VARKA-344 part 344a3): over the guard the pre-shift gives, the magnitude `\|x\| >>> k` divided by `5^k` is `floor(\|x\| / 10^k)`, the dividend staying under the bound the division is told and at most `2^52`, and the steps after it are the rounding wrapped, equal to `BigDecimal.setScale(-k, mode)`'s low 64 bits for every long and `k` from 1 to 18; at `k = 19` the sign test against `5 * 10^18` times `10^19` wrapped, and `k >= 20` a multiply by zero; `bround` refuted with `round`'s steps, the arithmetic shift refuted at `Long.MIN_VALUE`, each ANSI window of the long lane exact with one past either end overflowing, each guard's end one past it reaching the bound, and the specification pinned to `BigDecimal` at sample values; the division by each `5^k` is `round_divide.smt2`'s (VARKA-344) | `VarkaProofFiles` |
| `long_literal_divide.smt2` | the forms built around the long lane's constant division for a `BIGINT` divided by a literal (`VarkaNodeCompiler.longDivide`, VARKA-30), over bit-vectors: the shift by a power of two truncating for every long, the quotient 0 of a divisor past `2^52`, `Long.MIN_VALUE`, and `pmod`'s correction, whose sum wraps only for a divisor below `-2^62` | `VarkaProofFiles` |
| `long_column_divide.smt2` | the quotient of two `BIGINT` columns (`VarkaLongDivideLowering`, VARKA-30), after Monniaux and Pain's Algorithm 2, over the reals with each operation's rounding a bounded factor: the refined reciprocal within `2^-45` of `1 / b`, the first quotient's remainder a long, the second quotient less than 1 from what is left, one correction by the sign of the remainder, and the answer's sign over bit-vectors; the float reciprocal alone refuted. That a sum with `2^52` or `3 * 2^51` rounds to the nearest integer is IEEE 754's, not stated; `sql/varka/plans/verify_long_column_divide.py` runs the sequence over corners and draws | `VarkaProofFiles` |
| `pair_remainder.smt2` | the remainder of two 128-bit decimals, `x % y` and `pmod(x, y)`, as `VarkaPairRemainderLowering` emits it with masks (VARKA-577) and as `VarkaDecimalRemainderOps` runs it with none (VARKA-604): over the reals, each rounding a bounded factor, the quotient's estimate below the quotient by less than a factor of `24 * 2^-53`, a round's remainder in `[0, d * r + b)`, three rounds from `2^127` below `2b` and one correction enough; over the words, the chunks, the estimate's floor from its bits, the seven limb products and their carries, the shift by up to 74, the borrows, the signs and a zero divisor, each bit form of the second class equal to the same value; and the result Spark's `%` and `pmod`; a missing shrink, a third round left out, no correction, an unclamped or unselected shift, a lost carry, mask or borrow and a signed compare each refuted. That one operation of binary64 rounds within `2^-53` is IEEE 754's, not stated; `sql/varka/plans/verify_pair_remainder.py` runs the estimate on doubles; 42 checks, under 10 s with each solver on the laptop | `VarkaProofFiles` |
| `clock_turns.smt2` | the hour, minute and second of a count as a fraction of a turn (`VarkaClockLowering`, VARKA-879), over integers with `jdouble.rne` for the one rounded product, for each `VarkaClockTurn`: every long less whole turns is a number from 0 to the constant's `most()`, both factors of that step under `2^32`; the product's last place; and the field the part of the turn for every such number, refuted with no units added against the rounding | `VarkaProofFiles` |
| `round_divide.smt2` | both forms of the long lane's constant division exact for the integral rounding's `5^k`, `k` from 1 to 18, for every dividend under the bound the pre-shift states to it, `VarkaProofFiles.dividendBound`: `2^52` to `k = 11` and `2^(63 - k) + 1` from it; the conversion form's behaviour past `2^53` is no fact about these dividends and is not stated; `VarkaDivisorProofSuite` reads the divisors from `VarkaProofFiles.ROUNDING_DIVISORS` (VARKA-344) | `VarkaProofFiles` |
| `smt_print_check.smt2` | the word form row 506's proof printer renders a long in (`VarkaSmtTerm.WordForm`), against the prelude: each long operator's unsigned reading, its no-wrap steps exact and its wrapping ones reduced by a named quotient, equal to its `java.smt2` form for every pair of longs at the shift counts and constants its rules branch on, and each no-wrap obligation proven for every input (VARKA-506) | `VarkaProofFiles` |
| `smt_nodes_check.smt2` | the text row 506's proof printer prints for an IR tree (`VarkaSmtNodes`) against the reference evaluator: per sampled tree, the hand set and the IR fuzzer's unsigned and decimal sequences, the word form's no-wrap obligations for every input and the printed `(decline, valid, data)` pinned at the sample's rows equal to `VarkaReference`'s answer (VARKA-506) | `VarkaProofFiles` |
| `decimal_spec.smt2` | a second prelude, not run on its own: Spark's `DECIMAL` values over exact integers, `spec.dec.*` - the powers of ten, a precision's fit, rescale, `+` and `-` at the wider scale, `*` below `10^39`, negation, `abs`, the comparison and the `HALF_UP` cut - written from Spark's `Decimal` and never from Varka's IR, the specification side of a rendered decimal refinement; a proof asks for it with `; prelude: decimal_spec.smt2` (VARKA-506) | hand |
| `decimal_spec_check.smt2` | `decimal_spec.smt2` against Spark's `Decimal`: each definition over boundary operands, compact and wide, the expected values computed by Spark's code, nothing of Varka's read (VARKA-506) | `VarkaDecimalSpecFile` |
| `decimal_refinement.smt2` | the 64-bit decimal coverage rows refined against Spark: per row and session, the five queries of `refinement.smt2` with the kernel printed by `VarkaSmtNodes` from the IR the compiler builds, its decline the emitter's guards on the lanes `Analysis` qualifies them by, and the specification read from Spark's analyzed expression into `decimal_spec.smt2`; a row the printer refuses is listed in its header (VARKA-506) | `VarkaDecimalRefinementFile` |
| `refinement.smt2` | the kernels as refinements of `spec/`: per coverage row and mode, five queries over (data, valid) pairs - a satisfiable precondition, a decline wherever the specification raises, validity equal, values equal on valid lanes, a decline only where it raises or the input leaves the bound - in Spark mode (`STANDARD.md` patched by `DELTAS.md`, or `EXTENSIONS.md`) and standard mode, each departure a `sat` witness with its delta named; the calendar's rules, its decomposition and inverse as lemmas, and every lowering site fed only dividends its proof covers (VARKA-245) | `VarkaRefinementFile` |
| `spec/STANDARD.md` | not a proof: the SQL standard's definition of each operation the coverage table lowers that the standard fixes, what the proofs are to be restated against (VARKA-243); it holds no SMT-LIB, and `dev/varka_prove.sh` reads only this folder's own `.smt2` files | hand |
| `spec/DELTAS.md` | not a proof: Spark's departures from `STANDARD.md` as named patches to its definitions, each with the test in `VarkaStandardDeltasSuite` that shows Spark doing it, so a Spark-mode proof is the definition plus its deltas (VARKA-244) | hand |
| `spec/EXTENSIONS.md` | not a proof: the coverage table's operations the standard does not define, each marked the standard's by reduction, ISO 8601's or Spark's, and defined over the lane values (VARKA-244) | hand |

## Running them

    dev/varka_prove.sh --install z3      # once: Z3 5.1.0 into target/varka-solvers/
    dev/varka_prove.sh                   # every proof Z3 decides under Z3 (a CVC5_ONLY one skipped)
    dev/varka_prove.sh --install both && dev/varka_prove.sh --solver both   # and under cvc5 1.4.1
    dev/varka_prove.sh --self-test       # the checker of verdicts, checked
    dev/varka_prove.sh --lint            # as the linters' job runs them

A proof the runner's `CVC5_ONLY` names is one Z3 does not decide: `--lint` runs it under cvc5
through `CVC5_IN_LINT`, and a non-lint run skips it under Z3, refusing a request that names it
for Z3 alone.

A worktree without its own `target/varka-solvers/` takes the solvers from the machine's shared
directory, `$VARKA_SOLVERS_DIR` or by default `~/.cache/varka-solvers/`, so one
`dev/varka_prove.sh --install-shared both` serves every worktree. An install downloads the
archives into `downloads/` beside the solvers, checks each against its pinned SHA-256 before use,
and tries a failed or mismatched download four times; the linters' job restores that folder from
the Actions cache under `dev/varka_prove.sh --cache-key`, so a run whose cache hit needs no
network. Only master's runs save that cache, and every branch restores master's entry. CI and the
shared directory keep the archives; a worktree's own install elsewhere deletes them once done.

A file whose header has a line `; prelude: <name>.smt2` before its `set-logic` gets that file of
this directory inserted after `java.smt2` (VARKA-506 2.5). A file named so is a prelude, which the
script does not run on its own and refuses when named to run; the name is a plain file name of
this directory, not a path and not `java.smt2`. By hand, the prelude goes after the file's
`set-logic` line:
`sed '/^(set-logic/r sql/varka/proofs/java.smt2' sql/varka/proofs/int_mulhi_divide.smt2 | z3 -in`.
A solver's line numbers count the inserted prelude.

## What a proof looks like

A file opens with a header naming the Java it encodes and its `set-logic` line: `QF_NIA`, or `ALL`
where cvc5 decides the checks only under it or the file reasons over bit-vectors. Every check is an
`(echo "<what it shows>: expect sat|unsat")` followed by its `(check-sat)` between `push` and `pop`,
or, in `round_to_odd.smt2`, after a `(reset)` that restates its logic and definitions: once a file
pushes, Z3 answers from its incremental core, where one 64-bit `fp.sub` costs seconds, while a
context that never pushed bit-blasts the same check in a fraction of one. An `unsat` check is a
proof: the negation of the claim has no model. A `sat` check shows the statement is not vacuous: the
domain admits its boundary inputs, and a constant changed by one is refuted. The script holds every
verdict to the expectation before it, and fails on `unknown`, on a check past its time limit, and on
any other output, since Z3 goes on answering after an error.

Constants that live in the code are rendered from it: `VarkaProofFiles` (catalyst tests) writes the
file, and `VarkaProofFilesSuite` fails when the committed file differs;
`VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'` rewrites it.

## Why integers, not bit-vectors

The multiply-high division stated over bit-vectors times out under Z3, cvc5 and Bitwuzla, while the
same statement over integers takes each solver a fraction of a second (`VARKA-240.md` 2.1).
Bit-blasting turns it into the equivalence of two multiplier circuits; in integers every product has
a constant factor and the statement is linear. So the prelude states Java's wrapping with `mod`
instead of leaning on bit-vector operators, which would also have the wrong meaning in places: a
bit-vector shift does not mask its count. A proof that multiplies two unknowns is nonlinear, and a
solver may answer `unknown`, which fails the run: such a proof needs its own design.
`decimal64.smt2`'s product is the one so far (VARKA-349): each of its 136 bound checks multiplies
two unknowns under `QF_NIA`, but each unknown is bounded by a constant and nothing in the check
wraps, the wrap being a separate linear layer over a free integer within that bound. Both pinned
solvers decided the file's 554 checks, the 136 among them, in under two seconds on the laptop
(`VARKA-349.md` 10).

Doubles are integers too (`VARKA-241.md` 2). In SMT-LIB's floating-point theory a solver bit-blasts
the division, and the long lane's division by 1000 took Bitwuzla eight minutes alone on the machine;
stated over integers it takes milliseconds. A double is `M * 2^E`, and since `2^E` for an unknown `E`
is not linear, the prelude returns no double: `jdouble.rne` relates an exact rational to the double
it rounds to in a binade the proof names. A proof that rounds a value it cannot place has one check
per binade the value can fall in, and a check that those binades cover every value its domain gives,
without which a check could pass by leaving a value out.

The leap hash is the exception (`leap_hash.smt2`): a mask of scattered bits over a wrapped product.
Over integers it ran past ten minutes under Z3; over bit-vectors, whose operators are Java's int
operators exactly for a multiply, a mask and an unsigned compare, both solvers take under a second.

## The analyses, and the claim that is true of them

The range analysis's proofs (VARKA-281) state a different kind of claim: not that a lowering
computes Java's `/`, but that the interval the compiler computes for a node accounts for every
value the node's lanes can produce. "The interval contains the lane value" is false past int32 - a
literal shift of 2^31 - 1 carries the contract's interval past it while the lanes wrap - so the
obligations are stated in the *witness* form: for every value of each child's interval there is a
member of the node's interval congruent, modulo 2^32, to the lane value the node computes from the
children's lane values. The compiler reads an interval only when it lies within int32, where the
member is the lane value itself. Division keeps no residue, so a constant division over an int
child past int32 divides the int range instead; and a checked int operation's check is removed
only on the magnitude over operands read as their lanes hold them. Each check writes the witness out, so it is quantifier-free, and
each rule has two `sat` neighbours, the rule narrowed by one at either end. The two product claims
are over the reals (`Real` sorts under `ALL`): both solvers decide them in a fraction of a second,
where over the integers Z3 proves the four-corner theorem and leaves the wrapped congruence
unknown, and cvc5 the reverse; every integer instance is a real one, so the integer claims follow.
The congruence itself goes in two layers, a ring identity both solvers normalise and the wrap's
periodicity, which is linear - Fiat Cryptography's split of the algebra from the bounds.

The leaves are premises, not theorems. A bare date column's interval is the column bound,
0001-01-01 to 9999-12-31, which Spark's storage does not enforce. Since VARKA-379 the premise is
discharged at run time - a compile that rests on it guards the column in the kernel, which declines
a batch with a live day outside it - so what is proven here holds of every batch a kernel
serves; before, it was assumed, and a cached far day was served wrong.

`VarkaRangeProofsSuite` holds the analysis to these files. It lists every record of the IR with
sample trees, the queries (`INT` or `DAY`, guards armed or not) the analysis answers each for, and
either the proofs of those answers - a check's label here, or a test that enforces a premise - or
the reason nothing is claimed. It fails on a record with no entry, on an arm that starts or stops
answering a sample, and on a named proof that is gone, so a new node or a new claim is not left
unproven by silence. It sees an arm only through its samples; `VarkaRangeHoles` searches generated
trees beside it.

The suite's `INT` and `DAY` are the two kinds. "Lanes" says which lanes are answered; a lane or
kind not named is unknown. "Child" says what the claim needs of a child that may have wrapped past
its lane, and what gives it that. `ra` is `range_analysis.smt2`, `rc` is `range_calendar.smt2`.
A claim marked *premise* is not derived from the node: its `ra` check assumes what a guard or the
compiler enforces, and only pins the analysis's ends to it; the enforcement is the test's.

| arm or helper | kinds, lanes | claim | child | proof |
| :--- | :--- | :--- | :--- | :--- |
| `ColumnRef` | `DAY`, int | the column bound | *premise*: guarded where an answer rests on it | `VarkaGuardEdgeSuite`, the column bound |
| `ColumnRef` | `INT`, byte and short | the type's range | none: the representation | `ra` |
| `LiteralSlot` | `DAY` int; `INT` int and long | `[v, v]`; int under `INT`: `[-\|v\|, \|v\|]` | none | `ra` |
| `NullValue` | both, int; `INT`, long | `[0, 0]` | *premise*: a null's vector is zero | `ra` |
| `GuardedRange` | both, int; `INT`, long | its bounds | none: *premise*, the guard (under `NULL`, live lanes only) | guard edges; `narrow_range.smt2` |
| `GuardedDay` | `DAY`, int | `NARROW` | none: *premise*, the guard | guard edges |
| `AddDays`, `SubDays`, literal (`dayShift`) | `DAY`, int | child moved by `v` | may have wrapped: holds modulo 2^32 | `ra` |
| `AddDays`, `SubDays`, column (`dayShift`) | `DAY` under `ARMED`, int | `NARROW`, the child's range known | may have wrapped: *premise*, the producer guard checks the result | guard edges |
| `NextDay`, `ThursdayOf` | `DAY`, int | child + `[1, 7]`, `[-3, 3]` | may have wrapped: modulo 2^32 | `ra` |
| `LastDay`, `TruncDate`, `TruncDateDynamic` | `DAY`, int | child + `[0, 30]`, `[-365, 0]` | must not have: *premise*, the compiler admits the day | `ra`, `rc` |
| `AddMonths` (`addMonths`) | `DAY`, int | child + 28 to 31 days a month | must not have: admitted day; a column count is guarded | `ra`, `rc` |
| `MakeDate` | `DAY`, int | `MAKE_DATE` | not asked: *premise*, the year guard | `rc` |
| `Year`, `Month`, `DayOfMonth`, `Quarter`, `DayOfYear`, `WeekOfYear` (`field`) | `INT`, int | `[-m, m]` | not asked: *premise*, admitted day | `rc`, `VarkaRangeRulesSuite` |
| `DayOfWeek`, `DayOfWeekIso`, `WeekDay` (`field`) | `INT`, int | `[-m, m]` | not asked: holds of any int day | `rc`, `VarkaRangeRulesSuite` |
| `Greatest`, `Least`, `IfElse` (`hull`) | `DAY`, int | the hull | may have wrapped: modulo 2^32 | `ra` |
| `DateDiff` (`dateDiff`) | `INT`, int | `[-m, m]` | must not have: an operand past int32 gives unknown | `ra` |
| `CondValue` | `INT`, int and long | `[0, 1]` on live rows | none | `ra` |
| `IntArith` `+ - *` (`arith`, `combine`), `IntNeg` | `INT`, int | the lattice's operation | may have wrapped: modulo 2^32; `abs` is unknown | `ra`, `value_range.smt2` |
| the same on the long lane | `INT`, long | the lattice's operation | must not have: a long interval saturates to unknown | `ra` |
| `ConstDivide`, int | `INT`, int | `divideBy` of the child, of the int range past int32 (`onIntLane`) | may have wrapped: the int range then | `ra`, any divisor |
| `ConstDivide`, long | `INT`, long | `divideBy` of the child | must not have: saturation; the lowering is `/` under the builder's dividend bound | `ra`, any divisor; `long_divide.smt2`, `VarkaDivisorProofSuite` |
| `BoundedDivide` | `INT`, int | `[0, (bound - 1) / d]` | *premise*: the dividend in `[0, bound)`; no compiler site builds the node | `ra` |
| `BitCount` | `INT`, int | `[0, 64]` | none | `ra` |
| `WidenLane` | `INT`, int and long | the child's interval; from int to long, the int range where the child leaves it | may have wrapped: the int range then | `ra` |
| `NarrowLane` | `INT`, int | `[0, 64]` over `BitCount`, else unknown | none | `ra` |
| `ToLocal` | `INT`, long | child + 18 hours either way | must not have: saturation; *premise*, an offset is within 18 hours | `ra`, `VarkaChronoZoneSuite` |
| `onIntLane` (an operand) | | the interval, or any int past int32 | it is what reads a wrapped child | `ra`, "Lane range" |
| `operationMagnitude`, `cannotOverflow`, int | | no overflow where at most `Int.MaxValue` | may have wrapped: operands through `onIntLane` | `ra`, "Removed check" |
| `cannotOverflow`, long | | no overflow where the range is bounded | must not have: saturation | `ra`, the long lane |
| `boundedByIntMax` | | the lane lies within the magnitude | must not have: true when it answers yes | `ra` |
| `guardColumns` | | not a claim: wraps the column in the guard | | `VarkaRangeAnalysisSuite`, `VarkaGuardEdgeSuite` |
| `dayRange` | `DAY`, int | `range` under `ARMED` below a calendar consumer, else `NONE` | | the rows above |
| `shiftNeedsNoCheck`, literal offset | `DAY`, int | the moved day is an int32: the exact sum | the operand's lane is its exact day | `ra` |
| `shiftNeedsNoCheck`, column offset | `DAY`, int | a sum that wrapped fails the consumer's guard | *premise*: a calendar consumer guards the sum; the operand within 2^30 | `ra`, guard edges |
| `clearOfDateEnds` | `DAY`, int | `next_day`, and `trunc` to a week over `d - 7`, stay in int32 from `Int.MinValue + 11` to `Int.MaxValue - 7` | the operand's lane is its exact day | `ra` |

Every day node's lane is its exact day: a guarded column, an admitted shift or calendar result.
A `TIMESTAMP_NTZ`'s date is admitted untested, within 106,751,992 days of the epoch.

Nothing is claimed of the decimal nodes, `WordConst`, `BitOp`, `IntDivide`, `ConvertLane`,
`ReinterpretLane`, the math, rounding and hash nodes, `CanonicalFloat`, `BoolOutput` and the
conditions; the suite gives each its reason.

A `ConstDivide` by -1 is refused by the plan, so the one quotient that leaves a lane is never
emitted. The divisions of the lattice are proven for every divisor; what a lowering computes is
the division proofs' subject.

### Any long divisor

`time_bucket` over a `TIMESTAMP_NTZ` divides by the query's width, and `div`, `%` and `pmod` over
a `BIGINT` by the query's literal, below `2^52` in magnitude (VARKA-30); by a negative one both
forms answer the positive one's quotient negated, since IEEE's division rounds to nearest whatever
the sign and the magic form divides by `|d|`. For integers
`0 <= v < 2^52` and `d >= 1` with `q = floor(v / d)`: where `d` divides `v` the quotient `q` is a
double and the division gives it; otherwise `v / d` is at least `1 / d` from both `q` and `q + 1`,
and rounding moves it by at most `(v / d) / (2^53 - 1)`, which is less than `1 / d`, so the
truncated double quotient is `q`. `long_divide.smt2` ("any width") proves this with `d` free, for
the conversion form and the magic form's floor; a negative dividend mirrors. The three sites of
`VarkaTimeCompiler.bucketStart` keep their dividends there:

| site | dividend | bound the node states |
| :--- | :--- | :--- |
| a width dividing a day | the time of day, `[0, D)` | `D` |
| `n` whole days | the day count moved down by `n - 1` | `DAY_QUOTIENT_MAGNITUDE + n - 1` |
| any other width `b <= 2^51` | the difference the guard holds to `2^52 - b`, moved down by `b - 1` | `EXACT_DIVIDEND_BOUND` (`2^52`) |

That the compiler passes these bounds is read from the code; no test pins them.

## Adding a proof

1. One file per lowering, its header naming the Java it encodes. Constants that live in the code
   are rendered: a method in `VarkaProofFiles`, and the file in its `render()`.
2. The claim as `unsat` checks, and `sat` checks that its domain admits its boundary inputs and
   that a constant changed by one is refuted.
3. `dev/varka_prove.sh --solver both` holds, in seconds: the linters' job meant a minute for all of
   them, and `--lint` took 87 s on the laptop after `decimal_divide.smt2` (VARKA-350) and 209 s on a loaded one after `round_to_odd.smt2` gained its `D2L` section (VARKA-343 part 343b2p, 16 December 2026: Z3 44 s on that file, cvc5 90 s, so it stays under Z3). The runner is about twice the laptop. `--lint` runs a file under Z3 unless the script's
   `CVC5_IN_LINT` names it, which it does for a file one solver proves much faster than the other:
   `long_divide.smt2` takes Z3 85 s on the laptop and cvc5 27 s (2479 checks, 25 November 2026,
   after VARKA-350 added the decimal casts' `5^k` divisors; 72 s and 23 s at 2143 checks before;
   63 s and 20 s at 1914 on 6 November, after VARKA-332 added the truncating division and the
   sub-day divisors; 28 s and 8 s before that).
   A file past the minute under both goes in `NIGHTLY_ONLY`, which `--lint` skips and the nightly
   CI workflow `varka-fuzz.yml` runs (`--nightly-only`).
4. cvc5 is the fragile one (`VARKA-242.md` 2.2 and 9). Where it answers `unknown`, try in order:
   `(set-logic ALL)` in place of `QF_NIA`; one lemma per step over named digits or quotients, so
   each check is linear arithmetic over a few small variables; a residue written as 7 times a
   declared integer rather than through `mod`; and fewer wrapping operations per check. A check
   that holds alone can still come back `unknown` after other checks in the same run, so a new file
   is run whole, and each of its checks alone, under both solvers.

## The solvers

Z3 5.1.0 (MIT) from PyPI's `z3-solver`, whose wheel ships the binary, and cvc5 1.4.1 (BSD-3-Clause)
from its GitHub release archive, each SHA-256 checked (Z3's for the Linux x86_64 wheel; another
platform installs Z3 from the index by version). `dev/varka_prove.sh` pins both and refuses
other versions. They are development tools: nothing here is compiled, packaged or shipped.
