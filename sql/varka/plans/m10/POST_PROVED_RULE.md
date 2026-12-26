# The proof was right, and the answer was wrong

Varka is my fork of Apache Spark that compiles SQL expressions into vector code. It has 82 small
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

Take the range that went too far, and divide it by 12.

| | what the range says | what the `int` holds |
| :--- | ---: | ---: |
| `x` | up to 2,147,483,664 | -2,147,483,648 |
| `x / 12` | -178,956,966 to 178,956,972 | **-178,956,970** |

*FIGURE OWED: one number line with the range, the wrapped value outside it, and both after the
division.*

Division does not keep the difference a multiple of 2^32. It shrinks it. And it does something
worse: the range now fits an `int`. The rule "read only ranges that fit" is satisfied, and the range
is wrong. It is wrong by four.

Four is enough:

```sql
-- a = -65536, b = -1, with spark.sql.ansi.enabled = false
SELECT try_subtract(
         extract(YEAR FROM
           CAST(CAST(bit_count(a) + 2147483600 AS INTERVAL MONTH) AS INTERVAL YEAR TO MONTH))
           - bit_count(b),
         1968526617)
FROM t
```

A year is twelve months, so `extract(YEAR ...)` is the division. The true result is -2,147,483,651,
three below what an `int` can hold, so the answer is `NULL`. Varka worked out that the result could
reach 2,147,483,647 and no further, dropped the check, and returned 2,147,483,645.

Nobody writes this query. I would still rather not explain to anyone which wrong answers do not
count.

## What the proof said

The proof file had two theorems about division. One is for a range that is the same on both sides
of zero, like -m to m. It holds even when the value has wrapped. The other is for a range that fits
an `int`. It holds because nothing has wrapped.

The code has one rule, with no condition on it: divide both ends. A range that is *not* the same on
both sides and *does not* fit is covered by the code and by neither theorem.

*FIGURE OWED: a two by two table, symmetric or not against fits or not, with the uncovered corner
marked.*

When I wrote the proof this corner was out of reach, or so I believed, and I wrote the two cases
that I could see. Nothing in the build compared the cases of the proof with the cases of the code.

The random tests had their own reason to miss it. They draw numbers uniformly and keep constants
under 4,000. To see the bug, a sum has to pass 2^31 by a few dozen, which such a test will almost
never do.

## How it was found

I was reading about how others prove compilers, for a different purpose. One of the papers,
[agni](https://doi.org/10.1007/978-3-031-37709-9_12), checks the range rules of the Linux kernel's
BPF verifier, and another, [VeRA](https://doi.org/10.1145/3385412.3385968), those of Firefox's
JavaScript compiler. Both found real bugs in rules of exactly this kind. The obvious next question
was whether mine had one. An AI model, reading my rules with those papers beside it, pointed at the
division. A solver produced the numbers above in under a second, and the query took a little longer.

## What I changed

*OWED, after the fix is merged: the new rule and its proof case; the test that every rule in the
code is covered by a theorem with no condition the code does not have; what the search over small
expressions found, how many it tried and how long it takes to find this bug again.*

## What I take from it

1. **Compare the cases, not only the claims.** A theorem with a condition is a promise about the
   caller. If the code has no such condition, something has to check it.
2. **A proof can say where to look.** The warning about wrapping was already in the file. I should
   have asked which operations do not keep a multiple of 2^32. Division is the first answer.
3. **Uniform random numbers do not find edges.** Tests need the ends of the range on purpose.
4. **Read what others got wrong.** Two papers about other people's bugs found mine.
