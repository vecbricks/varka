# The proof was right, and the answer was wrong

Varka is my fork of Apache Spark that compiles SQL expressions into vector code. It had 82 small
theorems about how large a number can get, each checked by two solvers. I was proud of them. In
December I found a query that they should have protected, and it returned `2147483645` where Spark
returns `NULL`.

None of the theorems was false. This is how that can happen, and what I changed.

> **In short**
>
> A proof covers the cases somebody wrote down. Mine had two cases for division, the code had
> one, and the difference between them was a wrong answer. Neither the proofs nor the random
> tests found it. Reading a paper about the Linux kernel did.

## Why an engine wants to know how large a number is

`try_subtract(a, b)` returns `NULL` when the result does not fit. Checking every row for that costs
time, and often the check is pointless. A month is between 1 and 12, so `month(d) - 1` can never
overflow, and a compiler that knows it can leave the check out.

So Varka gives every step of an expression a range, the smallest and the largest value it can
have, and passes the ranges upwards. When the last range fits, the check goes. If a range is ever
wrong, a check goes that was needed, and the query returns a number that means nothing.

That is a good place for a proof. I had written one in October.

## The trap I knew about

An `int` holds values up to 2,147,483,647. Add one more and Java does not complain; the value wraps
round to -2,147,483,648. A range is kept in wider numbers, so it goes on to 2,147,483,648. From that
moment the range and the real value disagree.

For adding, subtracting and multiplying this is harmless, for a pleasant reason. The two differ by
exactly 2^32, and they go on differing by a multiple of 2^32. As soon as the range is small enough
to fit an `int` again, they agree again. My proof says precisely this. Its first paragraph even
warns that a range past the end of an `int` does not contain the real value, and that the compiler
must read only ranges that fit.

The compiler does read only ranges that fit.

## Then you divide

Take the range that went too far, and divide it by 12. In the query below, `x` is a small count
plus 2,147,483,600. Varka keeps a constant like that one as "minus to plus this much", so the range
of `x` starts at -2,147,483,600.

| | what the range says | what the `int` holds |
| :--- | ---: | ---: |
| `x` | -2,147,483,600 to 2,147,483,664 | -2,147,483,648 |
| `x / 12` | -178,956,966 to 178,956,972 | **-178,956,970** |

![The ranges of x and of x / 12](figures/svg/fig95-the-value-outside-its-range.svg)

*Figure 1. Division brings the range back inside an `int` and leaves the value outside the range.*

Division does not keep the difference a multiple of 2^32. It shrinks it. And it does something
worse: the range now fits an `int`. The rule "read only ranges that fit" is satisfied, and the range
is wrong. It is wrong by four.

Four is enough:

```sql
-- t is cached in Arrow form; a = -65536, b = -1; spark.sql.ansi.enabled = false
SELECT try_subtract(
         extract(YEAR FROM
           CAST(CAST(bit_count(a) + 2147483600 AS INTERVAL MONTH) AS INTERVAL YEAR TO MONTH))
           - bit_count(b),
         1968526617)
FROM t
```

A year is twelve months, so `extract(YEAR ...)` is the division. Spark's `bit_count` counts over 64
bits, so `bit_count(a)` is 48. The sum is then 2,147,483,648, one too many, and it wraps. The true
result is -2,147,483,651, three below what an `int` can hold, so the answer is `NULL`. Varka worked
out that the result could not go below -2,147,483,647, dropped the check, and returned 2,147,483,645.

Nobody writes this query. I would still rather not explain to anyone which wrong answers do not
count.

## What the proof said

For division by a constant, the proof file had two theorems for each divisor. One was for a range
that is the same on both sides of zero, like -m to m. It held even when the value had wrapped. The
other was for a range that fits an `int`. It held because nothing had wrapped.

The code had one rule, with no condition on it: divide both ends. A range that was *not* the same
on both sides and *did not* fit was covered by the code and by neither theorem.

![The corner no theorem covered](figures/svg/fig96-the-uncovered-corner.svg)

*Figure 2. Before the fix.*

When I wrote the proof this corner was out of reach, or so I believed, and I wrote the two cases
that I could see. Nothing in the build compared the cases of the proof with the cases of the code.

The random tests had their own reason to miss it. They drew numbers uniformly and kept constants
no larger than 4,000. To see the bug, a bounded value has to pass 2^31 and then be divided, and
small random expressions with small constants almost never get there.

## How it was found

I was reading about how others prove compilers, for a different purpose. One of the papers,
[agni](https://doi.org/10.1007/978-3-031-37709-9_12), checks the range rules of the Linux kernel's
BPF verifier, and another, [VeRA](https://doi.org/10.1145/3385412.3385968), those of Firefox's
JavaScript compiler. So checking range rules with a solver is not new. Both found real bugs in
rules of exactly this kind. The obvious next question was whether mine had one. An AI model,
reading my rules with those papers beside it, pointed at the division. A solver then
produced numbers that break it, and from those came the query.

## What I changed

**The rule.** When the dividend's range reaches past an `int`, Varka now divides the whole `int`
range, because after a wrap the value can be any `int`. In the query above, `x / 12` runs from
-178,956,970 to 178,956,970, the check stays, and the answer is `NULL`. The proof states this case
too, and the random test now draws values at the edges. This is
[pull request #2404](https://github.com/vecbricks/varka/pull/2404).

**A search.** A new search builds small expressions, the smallest first, runs them on values at
the edges, and reports each value that leaves its range and each removed check that a row then
overflows. Run against the old rule on a laptop, it reports the division in under 4 seconds. In
about 12 seconds, after some 880,000 expressions, it has a SQL query with a wrong answer, though
not the one above. The bug was found by reading, not by this search, so this is a test of the
search and no discovery. A small run of it is now one of the tests.

**The cases.** A new test lists every kind of step in Varka's expression trees, what the range
analysis claims about it, and the proof, or why it claims nothing. A new kind of step with no
entry fails the test. So does a rule that starts or stops answering on a sample expression. Some
claims rest on a check made while the query runs: the proof assumes it, and a separate test has to
hold it. The list sees a rule only through its samples, so it can still miss a case. This is
[pull request #2534](https://github.com/vecbricks/varka/pull/2534).

Proving the remaining cases turned up one more wrong answer. `trunc` to a week was wrong on four
days near the earliest date an `int` can hold, millions of years before anyone's data
([#2410](https://github.com/vecbricks/varka/pull/2410)). My test reference did the same 32-bit
arithmetic as the vector code, so comparing the two could never see it. A reference that copies the
code under test hides its bugs.

## What I take from it

1. **Compare the cases, not only the claims.** A theorem with a condition is a promise about the
   caller. If the code has no such condition, something has to check it.
2. **A proof can say where to look.** The warning about wrapping was already in the file. I should
   have asked which operations do not keep a multiple of 2^32. Division is the first answer.
3. **Uniform random numbers do not find edges.** Tests need the ends of the range on purpose.
4. **Read what others got wrong.** Two papers about other people's bugs found mine.
