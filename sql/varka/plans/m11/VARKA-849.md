# VARKA-849: A time as seconds, a date as its fields, and what is not worth a form

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, 3.1 to 3.5 of
`VARKA-838.md` (rules and proofs), 3.1 and 3.3 of `VARKA-842.md` (prices), 3.3 of `VARKA-847.md`
(ranges) and the repository's `AGENTS.md` files. Row W of `PLAN.md`; the design is that plan's 3.6.
Code was read at `f455fddc143`. Two solvers ran the proofs of 3.2; nothing was compiled. Changed on
1 January 2027: the owner wants part 849c built (`PLAN.md`, question 11).*

Three parts. **849a** gives a division its cheaper form where the dividend is known to be small, and
so lets the fields of a time share one division: `hour`, `minute` and `second` together take five
today. **849b** reads the fields of a truncated date from the date itself. **849c** puts the low
word of a decimal product into a class. Of the other choices that `PLAN.md` 3.6 and earlier rows
left here, section 2 settles each; two are not built.

**On a no** at the gate the row is withdrawn, but **849a is worth building without a graph** if its
first step says so. The compiler for a time then chooses by the number of fields the query asks for,
as a rewrite in `VarkaTimeCompiler`. That would be a row of its own.

## 1. Where this came from

`PLAN.md` 3.6 and goal G6; item 11 of `m10/SCOPE.md` (forms of a date and a time); the points that
rows 834, 839, 843 and 844 leave to "row 849".

## 2. The admission check, done

1. **What a time costs.** `hourOf` is one long division, `minuteOf` and `secondOf` two each
   (`VarkaTimeCompiler.java:404-420`), and none is shared, since each divides by another number. On
   the laptop, 16,384 rows, million rows a second (`m5/VARKA-152.md` 6):

   | | `hour` | `minute` | `second` | all three |
   | :--- | ---: | ---: | ---: | ---: |
   | 512 bits, by conversion | 4204.3 | 2118.4 | 1407.3 | 1391.8 |
   | 256 bits, by conversion | 4581.7 | | | 1462.7 |
   | 256 bits, by magic numbers | 2968.1 | | | 443.3 |
   | 256 bits, seconds as ints, multiplied | 36328.2 | | | 14602.5 |
   | 128 bits, by conversion | 2377.2 | 1177.3 | 763.5 | 760.3 |

   So the division is the cost, and a multiply is far cheaper. The last line reads a column of
   seconds that no source has. Making it inside the kernel, on the int lane, gained nothing: all
   three took as long as by conversion. The crossing between lanes ate it.

   The EPYC 7763 has no vector conversion between longs and doubles, so there the third line is
   today's kernel, and five divisions hurt more than on the laptop.
2. **The way without a crossing**: stay on the long lane. `x / d` for `0 <= x < 2^31` is
   `(x * m) >>> k`, and the product stays under 2^64. Both numbers fit in 32 bits, and for a long
   multiply of two masked operands C2 emits one `vpmuludq` (`VARKA-361.md`, the instruction mix), on
   every x86 width. **This was never measured on the long lane**, so 849a's first step is a
   measurement and a rule for it.
3. **`BoundedDivide` is not that form.** It is the int lane's, and no compiler builds it. A rule
   from an int `ConstDivide` to it needs an int dividend with a known range. The int divisions that
   are built divide a count of months by 12, over all ints
   (`VarkaIntervalCompiler.java:191-303`), or a value of a cast. So `PLAN.md` 3.6's first line is
   met by the long form. Row 842's pairs price `BoundedDivide` all the same.
4. **A rest beside seconds** exists. `second` with a fraction is `n - q * 10^9` with
   `q = n / 10^9` (`VarkaTimeCompiler.java:905-918`). With 849a `q` is the row that the other fields
   read too. "A time in two parts" is then two ordinary rows and needs no kind.
5. **A date as its fields** is there since row 840c: a made date is its three parts, and
   `year(add_months(d, k))` reads the part and splits nothing. What is left are dates that are made
   by truncation: `year(trunc(d, 'MONTH'))` splits twice, and once is enough.
   - *`trunc` as `RECOMPOSE`*, a date made of parts, which `VARKA-834.md` 3.3 leaves here: **no**.
     Today's form, `d - (day - 1)`, reads the same split and then subtracts. The parts would need
     the inverse of the split behind it. No price can choose that. `truncDate` stays an option of
     the tests (`Reason.REFERENCE`).
   - *Three parts of different dates* under one `DAY_FROM_CIVIL` (834, 840 3.4): **no**. No rule
     here needs it, row 840's rule is false for them, and extraction's third rule guards against it.
   - *`make_date(year(d), month(d), 1)`* as a truncation: **no**. No expression of `coverage.json`
     or query of milestone 10's plan has it.
6. **The low word of a decimal product** (`decimalWideMulLow`): one multiply or the sum of limb
   products. Measured (`m8/VARKA-361.md`, the arm rule, 256 bits on the runner): the ratio lies
   between 0.9348 and 1.0346 in twelve cells. **Its source calls these figures provisional**: one
   run, and whether `storeWide` was inlined into the loops was never read. So 849a's first step runs
   them again (3.1). Without AVX-512DQ C2 makes the one multiply out of the same limb products. So
   **as a form it is expected to gain nothing** at 256 or 128 bits, and nothing was measured at 512.
   *The owner decided on 1 January 2027 that it is built (question 11).* It is the third choice of
   G6 and is built for completeness.
7. **The sign word** (`decimalSignWord`): `ASHR` against `NEG_LSHR` lies between 0.9565 and 1.0220
   there, provisional as well. Nothing around it changes which is best. **It stays an option.**
8. **The lane of a value, int or long.** Rows 839 and 844 leave it here, and extraction refuses
   another lane (`OTHER_PLAN`). **It is not built**, though item 174 of
   `m10/SCOPE.md` names it among the choices that one cost should make; question 13. Three reasons:
   - *It lost.* `decimalIntLane` puts a kernel of short decimals on ints. Against the best long form
     it runs at 0.64 to 1.06 of the speed at 256 bits, and at 0.45 to 0.46 at 128
     (`m8/results/VARKA-347-verdict.txt`).
   - *A crossing in the middle costs what the narrow lane gains*: the split of point 1.
   - *The graph cannot hold it.* A class has one lane, and the graph refuses a union of two. A
     choice would be two graphs and a comparison of whole kernels, with literals on both lanes.

   It is opened again if a source gives narrow columns: row 850's base plus offsets, or milestone
   12's codes. `OTHER_PLAN` stays the answer until then.

**The ledger of G6**, "three choices that are emit options today are members of a class, chosen by
cost, never slower":

| choice | row | does the price choose? |
| :--- | :--- | :--- |
| the form of a zone lookup (`zoneForm`) | 848 | not at four or eight lanes, as measured |
| division by a constant | 849a | yes, by the number of fields |
| the low word (`decimalWideMulLow`) | 849c, built for completeness | not expected; 3.1 looks |

**So G6 is met by two real choices and one that is there for completeness**, and `PLAN.md` says so
in the goal. Division is a choice that the price makes both ways. The zone lookup is a real choice
too, its forms differ in cost and in reach, but at the widths measured so far one form wins wherever
both cover; the table may win at some width of the runner (848's prices, row 691). The low word
becomes a real choice only if the run of 3.1 shows a gain past `t`. Nothing else in the tree is an
emit option that a price could decide.

Division stands in `PLAN.md` 3.6's table of options. To be exact, the emit option `division` is
about the calendar's own divisions and is not touched here.

## 3. The design

### 3.1 849a, step 1: the measurement that decides

`VarkaTimeBenchmark` gets a section with kernels written as records (`BitOp`, `IntArith`,
`WordConst`, `ConstDivide` exist on the long lane), so no main code is needed. For `hour`, `minute`,
`second` and all three over a `TIME`, and for all three over the time of day of a `TIMESTAMP_NTZ`,
it times today's form and the new one, by 3.2, 1,024 and 262,144 rows.

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false -f class=VarkaTimeBenchmark

and with `-f extra-java-options=-XX:MaxVectorSize=16`; each twice.

**The decimal products again**, in the same step, since 849c's prices rest on them: the class of
`VARKA-361.md`, twice at 256 and twice at 128 bits and twice at 512 with `-f expected-cpu="AMD EPYC
9V45"`, with the inlining in the log:

    gh workflow run benchmark.yml -R vecbricks/varka --ref master -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f create-commit=false \
      -f class=VarkaDecimalPairSpikeBenchmark \
      -f extra-java-options="-XX:+UnlockDiagnosticVMOptions -XX:+PrintInlining \
      -XX:CompileCommand=dontinline,<the class>::loop*"

`<the class>` is `org.apache.spark.sql.VarkaDecimalPairSpikeBenchmark`. For 128 bits
`-XX:MaxVectorSize=16` joins the options. If in both runs of a width one arm is ahead of `L ASHR` by
more than `t` in most of loops 14 to 16, the low word is a real choice at that width: section 9 and
G6 then say so. Else section 9 says that the reading of 2.6 holds.

**The rule.** *Built* if all three fields are faster by 10% or more at 256 bits in both runs, or at
512 bits in both, for which the first command is sent twice more with `-f expected-cpu="AMD EPYC
9V45"`. What the other widths show does not decide: where they lose, the price by width keeps
today's form. If neither gains 10%, 849a ends as this section, its results and a line in `PLAN.md`
that division is no member of a class; 849b goes on.

### 3.2 849a: the rules

`D[d](x)` is `ConstDivide(x, d)`; `mul[d](x)` stands for the rows

    BitOp(USHR, IntArith(MUL, WRAP, BitOp(AND, x, 2^32-1), BitOp(AND, m, 2^32-1)), k)

with `WordConst`s. The mask on `m` looks idle; C2 looks for it before it takes `vpmuludq`.

| name | left | right | condition |
| :--- | :--- | :--- | :--- |
| `div-60-by-multiply` | `D[60](x)` | `mul[60](x)` | `range(x)` in 0 .. 2^31-1 |
| `hour-of-nanos` | `D[3600 * 10^9](t)` | `mul[3600](D[10^9](t))` | `range(t)`: 0 .. a day less 1 |
| `minute-of-nanos` | `D[60 * 10^9](t)` | `mul[60](D[10^9](t))` | the same |
| `hour-of-micros`, `minute-of-micros` | with `10^6` | with `10^6` | the same, in microseconds |

`60`: `m` = 2290649225, `k` = 37. `3600`: `m` = 2443359173, `k` = 43. These are constants of
`VarkaRules` and hold for every dividend under 2^31.

- **A range that is known**: that of a `TIME` column, by row 847b's column ranges; that of the time
  of day of an NTZ needs a new case, below. A `TIME` made by arithmetic has the range
  its check gives. An interval may be negative: the rule does not fire there.
- **The time of day of an NTZ** is `t - floorDiv(t, D) * D` (`VarkaNodeCompiler.microsOfDay`). The
  analysis knows nothing of it today: it has no range for a shift, and the difference of two wide
  intervals is wide. It gets one case, for a `SUB` whose rows are exactly those that `microsOfDay`
  builds, literals included: 0 to `D - 1`, for every long `t`. `VarkaNodeCompiler` gets
  `isMicrosOfDay(rows, row, literals)` beside the builder, so one file has both. The claim is proved
  in `long_divide.smt2` (its javadoc says so). The case is asked when the row is new, before any
  union, so the rows are as they were written.
- **A new row with a side entry.** `ConstDivide` keeps divisor and bound in the side table, and a
  pattern cannot name an entry's number (`VARKA-836.md` 3.4). `Pattern.Word` gets a third form,
  `Entry(Object side)`, for right sides only: applying it interns the entry by `EGraph.addWithSide`
  (`VARKA-836.md` 3.5 has the note). Equal entries of one table have one number. The
  bound is a day in the unit, which the condition has shown. On the left the entry is a word
  variable (`anyPayload`), so the pattern meets every `ConstDivide`, and the check compares the
  divisor. The generator pins it in `given`: divisor and bound are constants there, with the values
  of the rule's own table.
- **What is shared.** `D[10^9](t)` is one row for `hour`, `minute` and `second`. All three then take
  one division and three `mul`, as `minute / 60` and `second`'s own division by 60 are `mul[60]`
  too, and the last is `minute`'s row. One field alone costs a division and a multiply, against one
  division for `hour`: the price keeps today's form.
- **The price.** A multiply of two masked words is cheaper than any long multiply. `VarkaPrices`
  gives the feature `mul/uint` to an `IntArith(MUL)` on the long lane, both of whose child classes
  hold an `AND` with `2^32-1`. `VarkaNodeTimesProbes` gets the feature, and the emitter's own tally
  tells the two apart by the same test on rows.

**The proof** is generated into `rules_divide.smt2`. For it `VarkaSmtNodes` takes `ConstDivide` out
of `REFUSED` on the long lane: truncated division, under the claim `|x| < bound`. The checks were
tried by hand, z3 5.1.0 and cvc5 1.4.1: the six equalities and "the product stays under 2^64" are
`unsat` at once; `div-60-by-multiply` for `x` in -5 .. -1 is `sat`, so the condition is needed.

**One planted rule on the kind of division** (added on 1 January 2027): `D[3](x + 6) = D[3](x) + 2`,
wrapping, with `x` in -1,000 .. 1,000, in `rules_planted.smt2`, check 5 `sat`. It is right for a
division that rounds down, as Halide's (`Simplify_Div.cpp:205`), and wrong for Java's, which cuts
towards zero: at `x` = -1 the left side is 1 and the right one 2. So the file fails if the template
of `ConstDivide` were written with the solver's own `div`. Every rule above has dividends from 0 on
and would not notice. Tried under both solvers: `sat`.

**Two rules that were looked at and are not built**: `D[b](D[a](x)) = D[a*b](x)` for positive `a`,
`b` whose product fits, and `x - D[c](x) * c = x` for `x` in 0 .. c-1. Both are right for division
towards zero.

- *The first* has one chain in what the compilers build for a time, and 849a serves it already: the
  minute and the second of a time are `q - 60 * D[60](q)` with `q` a quotient itself
  (`VarkaTimeCompiler.remainderOfSixty`, `:1691`). There `div-60-by-multiply` takes the second
  division. Joined, the minute's would be one more division by 3600 * 10^9, no cheaper than that
  multiply. The rule would also need a side entry worked out from two matched ones, which `Entry` is
  not.
- *The second* has no case there: the quotient that the minute takes its remainder of goes to 1,439
  and that of the second to 86,399, both past 59.

849a counts both patterns over K1, K3 and K4 with `Matcher.search`, leaving out the chains whose
outer division `div-60-by-multiply` takes, and prints the numbers. One over 0 is a row of its own.

### 3.3 849b: a field of a truncated date

| name | left | right |
| :--- | :--- | :--- |
| `year-of-trunc` | `YEAR(CIVIL(TRUNC_DATE[l](CIVIL(d))))`, any `l` of three | `YEAR(CIVIL(d))` |
| `month-of-trunc` | `MONTH`, `l` month | `MONTH(CIVIL(d))` |
| `quarter-of-trunc` | `QUARTER`, `l` month, quarter | `QUARTER(CIVIL(d))` |
| `year-`, `month-`, `quarter-of-last-day` | over `LAST_DAY(CIVIL(d))` | the same over `CIVIL(d)` |

- **Condition**: the ranges of `d` and of the inner date both lie in `NARROW_MIN_DAYS` to
  `NARROW_DECOMPOSE_MAX_DAYS`, and `noRuntimeShift(d)`, for the reasons of `VARKA-840.md` 3.4. A
  date column in a finished kernel is under its guard, years 1 to 9999, so the rules fire there.
- **What stays**: `CIVIL(d)` is on both sides, so no guard is lost with the rule.
- **Proof**: `Proof.None("two splits of a date have no linear meaning; every day of the years 1 to
  9999 is run by VarkaTruncFieldsSuite")`.
- Left out: `day(trunc(d, 'MONTH')) = 1`. A row for the 1 needs a literal slot that the compile's
  table does not have.

**Kept if**, by question 7 of `PLAN.md`, a query of K4 has one, or the measured kernel gains more
than `t` at 512 bits in both runs and is not slower by more than the width's `t` at 256 and at 128.
If neither, the rules go and the row's "done when" for a date rests on 840c.

### 3.4 849c: the low word of a product

One rule, `WIDE_MUL[LOW](WIDE_PRODUCT(x, y)) = IntArith(MUL, WRAP, x, y)`, no condition. Proof: a
low word is the product modulo 2^64; tried, `unsat`. Its price needs the composite's own feature, so
that a low word beside a high one costs its tail alone: `wide_product`, `wide_mul/low`,
`wide_mul/high` in row 842's table, at three widths. The option stays for the tests. **Never
slower** is what the row must show here, not faster: where the run of 3.1 has the two forms within
`t`, they get one price, and among equal prices extraction keeps the row with the smaller number,
which is today's.

### 3.5 What is deliberately unchanged

The compilers; the option `division`; the calendar's own divisions; `decimalIntLane`.

### 3.6 Registered op counts

For `hour(t), minute(t), second(t)` under the graph: one long division, three `mul` and
two remainders. `emitted_bytes.json` and `width_audit.json` change for the rows whose key is
another.

## 4. Files

| file | part | what |
|---|---|---|
| `VarkaTimeBenchmark.java` (test) | a | 3.1 |
| `VarkaRules.java`, `egraph/Pattern.java`, `egraph/Matcher.java` | a, b | rules; `Entry` |
| `VarkaRangeAnalysis.java`, `VarkaNodeCompiler.java` | a | the case of 3.2 |
| `VarkaPrices.java`, `VarkaNodeFacts.java`, `VarkaNodeTimesProbes.java` (test) | a | `mul/uint` |
| `VarkaSmtNodes.java`, `VarkaProofFiles.java` (tests), `rules_divide.smt2` (new), `rules_planted.smt2` | a | proof |
| `VarkaRulesSuite.java` (test) | a | its list of expected `sat` gets the false rule of 3.2 |
| `VarkaTimeFieldsSuite.java`, `VarkaTruncFieldsSuite.java` (tests, new) | a, b | section 5 |
| `VarkaRulePairsBenchmark.java` (test) | b | two pairs |
| `VarkaRules.java`, `VarkaPrices.java`, `rules_int.smt2`, `VarkaNodeTimesProbes.java` (test) | c | 3.4 |

Hand-kept lists: `sql/varka/proofs/README.md` gets the row of `rules_divide.smt2`; `LEFT_IN_ANYWAY`
of row 840 stays; `VarkaRules.IDLE` (row 844) gets no name of this row, and a rule that a test shows
to win may not be in it. The generated files by `dev/varka_regen_generated.sh --all`, the proofs by
`VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'`.

## 5. Tests, and what each is for

- **"three fields take one division"** (`VarkaTimeFieldsSuite`): the graph's kernel of all three has
  one `CONST_DIVIDE` row, that of `hour` alone is today's. *It fails without the row*, and it fails
  without the column range of row 847b. This is the "kernel where the cost picks the second form"
  for a time, at the default prices; the test prints both sums.
- **"every second and its edges"**: the three fields for each of the 86,400 seconds of a day, one
  nanosecond before and after each, with nulls, both widths, against `java.time.LocalTime`; the same
  in microseconds for an NTZ before and after 1970. The suite counts 259,200 values a field.
- **"the case for a time of day"**: `microsOfDay` of a bare column has the range 0 to a day less 1;
  with any one literal of its rows changed it has none. `VarkaFactCheck` (847b) holds it to the
  lane's ends.
- **"the multiply at its ends"**: `mul[60]` and `mul[3600]` against `/` at 0, 1, 2^31-1, and at each
  multiple of the divisor less one, exactly and one more, for a million multiples.
- **"a negative dividend keeps its division"**: an `INTERVAL DAY TO SECOND`'s minute has no `mul`
  row in its graph. Planted: the condition taken away makes `VarkaRulesSuite` fail.
- **"every day of 9,999 years"** (`VarkaTruncFieldsSuite`): each rule of 3.3, both sides as kernels,
  against `java.time.LocalDate`, 3,652,059 days, counted. Planted: `month-of-trunc` with level
  quarter must fail.
- **"one split"**: the kernel of `year(trunc(d, 'MONTH'))` has one `CIVIL`; of a day behind a shift
  by a column it is today's.
- `VarkaRulesSuite` covers each new rule and prints how many rows had the condition; over 0 each.
- `VarkaRuleCountsSuite` gets the lines of the rules by corpus.

## 6. The measurement

Step 1 of 849a is the measurement of its form. When the rules are in, `VarkaTimeBenchmark` is run
once more with the graph on, and the three fields must reach the hand-written kernel within `t`. For
849b `VarkaRulePairsBenchmark` gets `year(trunc(d, 'MONTH'))` and `quarter(last_day(d))`, run as in
`VARKA-840.md` 6. For each, "never slower" of G6 is read from the same files. For 849c the lines of
`coverage.json` with a product of long decimals are timed with the graph off and on at three widths;
no kernel may change unless the prices say that a form is ahead by more than `t`.

### 6.1 Predictions, registered before the run

1. All three fields take 20% to 40% of today's time at 256 bits; `minute` alone 55% to 75%; `hour`
   alone is slower in the new form by 5% to 20%, and is left as it is.
2. At 128 bits the gain is larger, where the fields fuse at all: two lanes have the slowest
   divisions.
3. `year(trunc(d, 'MONTH'))` takes 55% to 70% of its time. No query of K4 has it.
4. In K1 and K3 the time rules change under 20 kernels.
5. *Added on 1 January 2027.* 849c changes no kernel at 256 and 128 bits. At 512 bits, where one
   instruction multiplies longs, the one multiply is ahead by under 10%, so G6 keeps its wording.

## 7. Risks

1. **C2 does not see the mask** on a constant, and makes the slow multiply. Step 1 reads the
   disassembly of the new kernel: `vpmuludq` in the loop and no `vpmullq`. If it is not there, the
   rule of 3.1 decides on the times as they are.
2. **The laptop's numbers of 2.1** are not the runner's. That is why the rule asks for the runner.
3. **`Entry` in a pattern** makes a side entry in each round. `addWithSide` interns it, so it is the
   same number each time; `EGraph.check` sees two equal entries if not.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 849a | division by multiply; a time as seconds | about 920 | 847c | 848, 849b |
| 849b | fields of a truncated date | about 430 | 847b | 848, 849a |
| 849c | the low word of a decimal product | about 350 | 847c, 849a | 848, 849b |

`PLAN.md` first guessed five parts. The int lane, the sign word and the forms of `trunc` fall away
(2.5 to 2.8). `VarkaRules.java` is touched by three pull requests here and in 848, each at its own
end.

### 8.1 Part 849a, the build sheet

- **Title:** `[VARKA-849] Read the fields of a time from one division`
- **Branch:** `varka-849a-time-seconds`, from master after 847c merged. **Builder:** Opus-class.
- **Size:** benchmark 90, rules and `Entry` 160, the case 60, prices 60, proof 130, suites 350,
  lists, plan 70.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'new ConstDivide(' -- '*VarkaTimeCompiler.java'` shows `hourOf` and `minuteOf` with
   the divisors of 3.2.
2. `git grep -n 'Any(int variable)' -- '*egraph/Pattern.java'` shows the two forms of a word.
3. `git grep -n 'CONST_DIVIDE' -- '*VarkaNodeBuilder.java'` shows the order of the numbers in the
   side entry. `Entry` uses that order.
4. `git grep -n 'long_divide' -- '*VarkaNodeCompiler.java'` shows the claim at `microsOfDay`.

Steps: 3.1 on a draft pull request, and its rule, written into section 9 before any other code;
`Entry` with a test of its own in the matcher's suite; the proof, then the rules; prices and one
dispatch of `VarkaNodeTimesBenchmark`; suites; regenerate; the last run; section 9.

### 8.2 Part 849b, the build sheet

- **Title:** `[VARKA-849] Split a truncated date once, not twice`
- **Branch:** `varka-849b-trunc-fields`, from master after 847b merged. **Builder:** Opus-class.
- **Size:** rules 90, suite 220, pairs 40, lists, plan and row 60.

**B0.**

1. `git grep -n 'year-of-made' -- '*VarkaRules.java'` shows the pattern to follow.
2. `git grep -n 'TRUNC_DATE\|LAST_DAY' -- '*VarkaNodeBuilder.java'` shows that both read a `CIVIL`
   and carry the level as a word.

Steps: the sweep suite with rules planted wrong; the rules; the counts by corpus; the pairs' run;
the decision of 3.3; regenerate if the rules stay; section 9.

### 8.3 Part 849c, the build sheet

Built by the owner's answer (b) to question 11 (1 January 2027). **Title:** `[VARKA-849] Let the
price pick a product's low word`. **Branch:** `varka-849c-low-word`, from master after 847c and 849a
merged, whose first step has the times it prices. **Builder:** Opus-class. **Size:** rule 30,
prices 120, suite 140, plan 60. **B0:** `git grep -n 'WIDE_PRODUCT' -- '*VarkaNodeFacts.java'` shows
the composite with weight 0. Steps: the features and their dispatch; the rule and its proof in
`rules_int.smt2`; a test that a planted price picks the one multiply and today's prices do not;
`LongLane` decimals of the corpora on both kernels.

## 9. Outcome

Not started.
