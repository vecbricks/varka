# VARKA-911: `time_from_seconds` of a floating value, with Spark's rounding

## 1. Where this came from

Row 911, filed on 1 January 2027 by the sync with Spark, and put in milestone 9 by the owner the
same day. SPARK-61087 changed `DateTimeUtils.timeFromSeconds(Double)`: it takes the double's
shortest decimal (`BigDecimal.valueOf`), rounds it half up to a whole microsecond, and only then
checks that the count is inside the day. Varka's kernel, VARKA-343's part 343b3, cut the product
with 10^9 to a whole nanosecond, so the sync removed it and the form declined by name. Commit
`2b7e715c5c2` lists each place it was in.

## 2. The admission check, done

**What Spark does with a `FLOAT`.** `time_from_seconds` takes any numeric type and adds no cast.
Its replacement is a `StaticInvoke` of `timeFromSeconds`, whose overloads take a `long`, a
`Decimal` and a `double`; a `float` argument fits the `double` one alone, in the generated Java by
the language's widening and in the interpreter by `MethodUtils.getMatchingAccessibleMethod`. So
Spark rounds the shortest decimal of the *widened* value: `0.1f` is `0.10000000149011612`, never
`0.1`. A `FLOAT` is then the `DOUBLE` form over an exact conversion, with nothing more to prove.

**Forms.** Spark has no `try_` form of it, and it answers and raises alike with ANSI on and off.

**The model.** `results/VARKA-911-admission.txt` holds a Python model of Spark's rule and of the
kernel of section 3, over the two lanes' special values, the first and the last 2,000 counts of
the day, every half that a double holds exactly (an odd number of 128ths of a second), and random
halves, doubles, floats, short decimals and bit patterns; each half with the doubles one and two
ulps away. Four seeds of 882,123 values each: 0 differ. Seven planted faults each show: the
product rounded half up with no compare (5,585 values of seed 1), a strict compare (154,896), the
candidate one rounding too high (1,352), the guard's ends let in (4), the guard at zero (29,108)
and at the whole day (16), and the cut to nanoseconds (657,509).

**Python's `repr` and Java's `Double.toString`** both give the shortest decimal that reads back as
the double and, of those, the nearest; for Java that is the documented rule of JDK 25, which Varka
runs on. Java writes at least two digits, so the two differ where one digit is enough: `4.9E-324` and `5e-324`.
In the day that changes the decimal only among the subnormals, which all round to zero; elsewhere
two decimals of 15 digits or fewer never share a double, so the second digit is a zero.

## 3. The design

### 3.1 One compare, and no value left to the row engine

The row asked for a guard: take `round(x * 10^6)` where the product is not near a half, and send a
batch with a value near one to the row path. The product's error and the decimal's distance from
the double are together under `2^-15` of a microsecond, so that guard is easy to state. It would
decline many batches of ordinary data, though. By the model, one value in ten with seven decimal
digits is on a half, and one `FLOAT` in four, since above 65,536 seconds half of all floats are an
odd number of 128ths. Even of uniform doubles one in 20,000 is that near, which is about four
batches of 10,000 rows in ten. So the near-half guard was not built.

The kernel decides the half exactly instead. Let `m` be a whole number near the microseconds, `T =
(m + 0.5) / 10^6` the exact half above it, `D` the shortest decimal of `x`, and `rd` the rounding
to the nearest double, so that `rd(D) = x`.

**Claim: `D >= T` exactly where `x >= rd(T)`.**

1. `rd` keeps order. If `x < rd(T)` then `D < T`, since `D >= T` would give `x = rd(D) >= rd(T)`.
   In the same way `x > rd(T)` gives `D > T`.
2. If `x = rd(T)` then `D = T`. `T` is `5 (2m + 1) / 10^7` and `5 (2m + 1) < 10^12`, so `T` has at
   most 12 digits. `D` is a shortest decimal of `x`, so it has no more digits than `T`, or two.
   Two different decimals of 15 digits or fewer never round to one double, and both round to `x`.
3. `rd(T)` is one division: `m + 0.5` and `10^6` are doubles, and IEEE division rounds the exact
   quotient once.

So with `m` such that Spark's count is `m` or `m + 1`, the count is `m + (rd(T) <= x ? 1 : 0)`:

    g = guard(x)                          -5.0E-7 < x < 86399.9999995, both ends out
    m = ((g * 1e6 - 0.5) + S) - S         S = 1.5 * 2^52: the sum rounds to a whole number
    t = (m + 0.5) / 1e6
    nanos = (long) (m * 1000 + (g >= t ? 1000 : 0))        below 2^47

**The bound on `m`.** Inside the guard `|x| < 2^17`. `D` is within half an ulp of `x`, `2^-37`,
which is `7.3 * 10^-6` of a microsecond. The product and the difference each round by at most
`2^-17`, `7.7 * 10^-6`. The sum with `S` lies in `[2^52, 2^53)`, where the doubles are the whole
numbers, so it rounds by at most 1/2 and taking `S` away is exact. Together `D * 10^6` is in `[m -
e, m + 1 + e]` with `e < 2.3 * 10^-5 < 2^-15`, and the claim needs only `e < 1/2`.
`sql/varka/proofs/time_from_seconds.smt2` states this, the digits of `T`, the guard's ends and the
final product over exact rationals, and Z3 and cvc5 both hold it.

**The guard holds exactly what Spark answers.** Half up is away from zero, so `-5.0E-7` rounds to
-1 and raises, and any greater negative value rounds to zero: Spark answers `00:00:00`, and so
does the kernel, whose `m` is -1 or 0 there. `86399.9999995` rounds to the whole day and raises.
Both ends are halves of at most 12 digits, so by the claim the doubles nearest to them are the
first ones out. NaN and the infinities are outside any floating guard. A null lane is not read by
the guard and stays null.

**When a batch goes to the row engine:** only where it holds a live value Spark raises on, and the
row engine then raises Spark's error. No value that has an answer costs a batch.

**What it costs** over a kernel with the guard alone: on the double lane a product, three
additions of a constant, a division by a constant that stays a true division, one compare, one
blend and one addition. The tree is 11 operations deep over a `DOUBLE` and 12 over a `FLOAT`. A tree
of double and long lanes may be 16 deep (`MAX_CHAIN_DEPTH`), so the argument and what reads the
time have four or five levels between them, and a deeper expression declines.

### 3.2 What is deliberately unchanged

- At two 64-bit lanes on x86 the form declines by name, both types, as `signum` and the
  timestamp casts do: VARKA-796 read the guard alone at 0.84 and 0.53 times the row path there,
  and the compare and the blend are more of the same masks.
- At the unknown emit level it declines, by the plan's refusal of the conversion to `BIGINT`.
- The `DECIMAL` form is row 351's.

### 3.3 vechrono

`java.time` makes no time from a fractional count of seconds, so `vecbricks/vechrono` has nothing to
port (read at `04c2882`). Its nearest neighbours only cut: `TruncatedTo` takes the rest of a division
away, and `InstantVector.toEpochMicros` rounds a nanosecond count down. Neither rounds half up or
reads a double.
Its `ClockFields` and `CalendarSums` round a double to a whole number by adding a large constant,
the step this kernel uses too.

### 3.4 Registered op counts

None: no emitter was run here. `emitted_bytes.json` and the width audit record the shape.

## 4. Files

| file | what |
|---|---|
| `VarkaTimeCompiler.java` | the arm `timeFromFloatingSeconds` and the guard's two bounds |
| `VarkaKernelPlan.java` | the two-lane refusal |
| `VarkaNodeCompiler.java`, `DeclineSink.java`, `SQLConf.scala`, `docs/sql-varka.md` | the lists that name the form |
| `sql/varka/proofs/time_from_seconds.smt2` | the candidate's bound, the guard's ends |
| the suites of section 5, `VarkaFloatingCastBaselineBenchmark.java` | tests; the benchmark's section times a kernel again |

## 5. Tests, and what each is for

- `VarkaFloatingLaneSuite`, two cases, each with ANSI on and off: the edges of the day and the
  values that raise, with Spark's error; and about 3,500 doubles, and floats, on and one ulp beside a
  half microsecond, against the row engine, with no batch declined. The second first checks that
  its table holds values the plain rounded product gets wrong.
- `VarkaCoverageSuite`'s two rows, whose domains are the guard itself, so the domain runs check that
  the kernel declines nothing inside and everything outside.
- `VarkaCoverageCompositionFuzzSuite` draws from those rows; its last attempt leaves -2.5 out
  where a guard starts above it, which this one does.
- `VarkaExpressionCompilerSuite`: the refusal at two lanes, for both types.

## 6. The measurement

`VarkaFloatingCastBaselineBenchmark`, its two sections `DOUBLE time_from_seconds(s)`, on the EPYC
7763 at both widths, this change against its base. The base runs the row path in both sections.

### 6.1 Predictions, registered before the run

1. At 256 bits the kernel is at least three times as fast as the row path. Part 343b3's read 5.7
   and 6.1 times; this one adds a division and a blend, and Spark's side now builds a
   `BigDecimal` a row, which should cost it more than the kernel gains work.
2. At 128 bits nothing moves: the form declines.

## 7. Risks

1. Nothing was compiled or run on a JVM here; the two cases of `VarkaFloatingLaneSuite` are the
   first real check.
2. A JDK whose `Double.toString` were not the shortest would move Spark's answers and not the
   kernel's. `UPSTREAM.md` entry 12 records it.

## 8. Sequencing

One pull request.

## 9. Outcome

Built on `varka-911-time-from-double`. Owed: the generated files, the suites' first run on CI, and
the measurement of section 6.
