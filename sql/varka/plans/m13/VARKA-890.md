# VARKA-890: Values in the browser, and their check

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was compiled or run for this
plan.* `BOOK` is `sql/varka/book`, `TC` is
`sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka`. The deep set
is the table of `VARKA-882.md` 3.1.

## 1. Where this came from

Row K of `PLAN.md`: point 3 of its 2.5, for goal G6. The owner may drop it (section 4 there); part
a alone is then still of use (3.5).

**Done when** a reader feeds rows of their own to each expression of the deep set and sees each
lane after each step, except for the kinds that are recorded only (3.2; today `sin(x)`), whose
pages offer the recorded rows and say so, and a check holds the interpreter to `VarkaReference` and
its declines to the kernel.

## 2. The admission check, done

1. **The reference exists and covers all lanes, but not a decimal of two words as an output.**
   `TC/VarkaReference.java` has `mixedValue` and `mixedCond` (`:1244` to `:1313`) over a row of any
   columns, 128-bit decimals and zones included. Called on a subtree, it gives that node's value,
   or none for a null. *But it throws on `InterleaveDecimal`* (`:215`, `:883`), "a decimal pair
   output has no one long value", and that is the root of `d18 + d18b`. Its two children are 64-bit
   words, which it does give.
2. **It knows no declined batch.** The kernel's `run` returns a status of ten bits
   (`VarkaFusedKernel.java:74` and after). Which node can raise which bit is decided by the
   emitter's analysis: `Analysis.Refusal` (`:369`) has one reason a bit, and `refuse(node, reason)`
   fills `analysis.refusals`, a map from node to reason. *By default one mask folds all reasons of
   a method*, and a declined batch then carries all their bits; only the option
   `exactRefusalStatus`, off by default, keeps them apart.
3. **A node's text is enough to read its arithmetic, and not its guard.** A `date_add` is checked
   only if a calendar node reads it, and the rounding band is two numbers that only the lowering
   knows. The `ir` record of 881 has each node's line, such as `divc:3600000000000`, its children
   and its number. About 50 record types of values and 14 of conditions implement the IR today, by
   a text search for the two interfaces; the deep set uses a part of them. Which, only the 21 `ir`
   records tell; they do not exist yet.
4. **JavaScript has the arithmetic.** A `Number` is a Java double, with the same rounding for `+ -
   * /`. `Math.fround` gives a float. `BigInt.asIntN(64, x)` wraps as a long does. Its `Math.sin`
     is another function than Java's, and no one promises its bits.
5. **Rounding by digits needs care.** Spark's `round` of a double goes over its shortest decimal
   text. JavaScript's `String(x)` gives a shortest text too; whether always the same digits as
   Java's `Double.toString`, I did not check. Test 1 decides (3.4).
6. **A zone's rules are data of a version.** The browser's own table of zones may be newer or older
   than the JDK's. So the offsets come with the page.

## 3. The design

### 3.1 What is recorded: `values.json`

`TC/VarkaBookValuesSuite.java` writes `BOOK/deep/<slug>/values.json` for each row of
`BOOK/deep.tsv`, and fails if the file differs. `VARKA_BOOK_VALUES_REGEN=true` writes, as a step of
`dev/varka_regen_generated.sh`:

    { "columns": [ {"name": "t", "type": "time(6)"} ],
      "rows": [ { "in": ["3599999999999"], "nodes": ["3599999999999", "0", "0"],
                  "out": "0", "declined": null }, ... ], "form": "avx512", "guards": [ {"node": 1, "reason": "INT_OVERFLOW"} ],
      "show": [0, 7, 12, 31], "zone": null }

- Numbers are texts, since JSON's numbers lose bits. A double is its 16 hex digits with the
  readable text beside it. A null is `null`.
- `nodes` has the value of each node in the order of the `ir` record, by `VarkaReference` on the
  subtree. For a condition: `"T"`, `"F"` or `null`.
- **A decimal of two words is two words.** Every node on the long lane is recorded as its 64-bit
  value, `lo` and `hi` among them. For the root `InterleaveDecimal`, `nodes` and `out` hold `{"lo",
  "hi"}`, two texts of 16 hex digits, **read from the output that the emitted kernel wrote**, since
  the reference has no answer there. The suite also requires them to equal the values of its two
  children by the reference, and the whole to equal Spark's.
- **The form is that of an AVX-512 host** (`avx512` of `VARKA-880.md` 3.5), and the page names it.
  Of this set only `sin(x)`, which is recorded only, is known to have another IR on other hosts;
  the suite reads `forms.json` and fails if another row has.
- **`declined` is the kernel's**: the row is put into every lane of a batch of 64 and the emitted
  class is run, emitted with `exactRefusalStatus=true`; the set of its status bits by name, such as
  `["INT_OVERFLOW"]`, or `null`. So a row is known to decline or not by itself. That the kernel
  without this option declines the same rows is a test (5.2).
- **`guards`** comes from `analysis.refusals` for this form: each node that can decline, with its
  reason. So the interpreter does not guess which nodes are checked.
- **The rows**, 200 for each expression: for each column its type's edges, zero, both sides of each
  bound of the domain, values around the divisor of each constant division, a null; then pairs of
  these; the rest random from a fixed seed inside the domain. `show` names the few that the page
  offers first, with a word each in `BOOK/deep/<slug>/show.tsv`, by hand.
- `zone` holds the offsets and their times for the zone of the row, out of `VarkaZoneTable`, for
  `hour(ltzy)` alone.

### 3.2 The interpreter

`BOOK/style/values.js`, ours, no library, no access to the page: `evaluate(nodes, row, zone)` gives
for each node `{value, isNull}`, and for the row `declined`, a list of `{node, reason}`, where the
reason is a name of 3.2.1.

- **Lanes**: int, short and byte as `Number`, wrapped by `| 0` and shifts; a product of ints by
  `Math.imul`, or by `BigInt` where the guard must see it; long as `BigInt` with `asIntN(64, ...)`;
  float through `Math.fround` after every operation; double as it is. **A decimal is never one
  number**: its two words are two longs, as in the kernel, and only the page joins them for the
  eye, `hi * 2^64 + lo` with `lo` unsigned.
- **From floating point to whole numbers as Java does it**: NaN gives 0, and a value outside the
  range gives the nearest end of it. JavaScript's `| 0` wraps and `BigInt(NaN)` throws, so neither
  is used alone: a function `d2i`, and `d2l` with the bounds `-2^63` and `2^63 - 1`, test first and
  then cut.
- **One function a kind of node**, in a table from the kind's text to the function. A kind without
  one gives "not known", and everything above it too.
- **A guard** is a line of `guards`. It is checked by the rule of its reason (3.2.1), only if its
  lane is not null and, inside a choice, only if the arm is taken, as the emitter qualifies it
  (`VARKA-609.md`).
- **Dates and times** by our own arithmetic, the formula of the SQL meaning and not the kernel's
  trick; JavaScript's `Date` is not used.

#### 3.2.1 Which node raises what

Read in `Analysis.java` at `d900de4e1a4`; the names are those of `Analysis.Refusal`, each with its
bit `STATUS_<name>` in `VarkaFusedKernel`. The builder takes the list from there again. A node
missing here, such as a word of a decimal pair (`DecimalWord`, by its pair's own `refusal()`), is
in `guards` with its reason like any other.

| reason | raised by | when, for a lane that is not null |
| :--- | :--- | :--- |
| `DAY_PRODUCER` | `AddDays`, `SubDays` by a column, where a calendar node reads the result | the result is outside the days that the calendar is exact for |
| `MONTH_COUNT` | `AddMonths` by a column | the count is outside the range of its division |
| `MAKE_DATE` | `MakeDate` | the year is outside its limits, or under ANSI the date does not exist |
| `INT_OVERFLOW` | `IntArith` and `IntNeg` that fail on overflow | the exact result does not fit the lane |
| `DIVIDE_BY_ZERO` | a floating division under ANSI | the divisor is a zero of either sign |
| `DAY_RANGE` | `GuardedDay` | the day is outside the guard's range |
| `VALUE_RANGE` | `GuardedRange` that is not of the null kind; `ConvertLane` and `RoundToIntegral` where their lowering has a window | the value is outside the bounds that the node carries |
| `DECIMAL_SLOT` | `DecimalColumn` | the slot's high word is not the sign of its low word, or the value has too many digits |
| `ROUNDING_BAND` | `RoundToScale` | the band below |
| `REMAINDER_BAND` | `FloatRemainder` | the quotient reaches 2^53, with a finite dividend and a divisor that is not zero |

Where a bound is not in the node's text, `guards` has it, `"low"` and `"high"`, written by the
suite from the constant of the code. `values.js` has no such number of its own.

**The rounding band** (`VarkaScaleRoundingLowering.inBand`). With `a` the operand's magnitude and
`s` the digits kept, the row declines if `L <= a < K` and `a` is no whole number. `L` is the
largest power of two below which two neighbouring doubles lie closer than `10^-(s+1)`; `K` is
`10^(16-s)`, rounded up to a double. For `round(x, 2)` that is 2^43 to 10^14. Below `L` the
kernel's formula is exact; from `K` on, for a whole number, for NaN and for an infinity the answer
is the operand.

**Recorded only.** `sin(x)` computes its sine in the page as "recorded": the page offers the
recorded rows and no field. So does any kind that test 1 finds unequal and that cannot be made
equal in a day's work. `RECORDED_ONLY` in `values.js` lists them with the reason; today's guess is
the sine alone. A kind on it that no row uses fails test 3.

### 3.3 The page

A fifth thing on row 889's page, "Values": a small table, one line a lane, eight lanes as in an
AVX-512 register of longs, with the recorded rows of `show` filled in.

- The reader changes a cell or ticks "null". A cell is read by its type: a whole number with its
  range, a date as `2024-02-29`, a time, a timestamp in the row's zone, a decimal with its scale, a
  double. What does not fit says why beside the cell, and nothing is computed from it.
- Below it each node is a line of eight boxes, in the order of the steps. A null is the sign of row
  880's key. The node marked on the page (889) is marked here too.
- **A declined batch**: the lane and the guard are marked, the lines after it are grey, and a
  sentence says: "Lane 3 is outside what this kernel computes. The whole batch goes to Spark, which
  gives the same answer or the error that Spark gives."
- Above the table, always: "Computed in your browser by a small model of Varka's steps. It is
  checked against Varka's tests on 200 rows of this expression. It says nothing about speed."
- Without scripts the recorded rows of `show` stand there as a table.

### 3.4 The check

`dev/varka_book_values_test.mjs`, in the docs job with Node: for each of the 21 rows and each
recorded row, every node's value, null and the set of reasons must be equal to the file, bit for
bit. **One exception: any NaN equals any NaN**, since Java and JavaScript do not promise which bits
a NaN has. `0.0` and `-0.0` are different. A node that the interpreter calls "not known" is an
error, unless its kind is in `RECORDED_ONLY`.

So the chain is: the interpreter equals the recorded values (docs job), the recorded values equal
`VarkaReference` and the kernel (catalyst suite), and those two are held to Spark by the suites of
today. A change of the IR moves the `ir` record and the values, and then the docs job fails until
`values.js` follows.

*What it does not show*: that they agree on a row that is not in the file. The edges and bounds are
in it for that reason. A longer run is a second mode of the suite, 20,000 rows an expression into a
folder that is not committed, checked once before parts b and c merge.

### 3.5 If the row is dropped

Part a stands alone: the recorded rows with every step, as a table. G6 then loses "values of their
own" and `PLAN.md` says so. Section 9's count of node kinds decides it after part a, by the owner's
answer in section 10: with 35 kinds or fewer b and c are built; with more the owner is asked again,
since that is the size of b and c.

### 3.6 What is deliberately unchanged

`VarkaReference`, the kernels, every emitted byte, no op count. No interpreter in production and
none in Python.

## 4. Files

| file | part | what |
|---|---|---|
| `TC/VarkaBookValuesSuite.java`; `BOOK/deep/<slug>/values.json`, `show.tsv` | a | 3.1 |
| `dev/varka_book_play.py` | a | the table of recorded rows |
| `BOOK/style/values.js`, `dev/varka_book_values_test.mjs` | b, c | 3.2, 3.4 |
| `BOOK/style/values_page.js`, CSS | d | 3.3 |

Hand-kept lists: `dev/varka_regen_generated.sh` and `dev/varka_regen_inputs.py`; the rule for
`/book/deep/*/*.json` in `sql/varka/.gitattributes` (882a) covers `values.json`; the docs job;
`VARKA-882.md` 3.1's promise that a change of the set is one pull request now includes the values.

## 5. Tests, and what each is for

1. The check of 3.4. **Planted faults**, each seen to fail and written in the pull request: a wrap
   left out of the long addition; the guard of `i + 1` off by one; a null taken as zero in
   `coalesce`; Kleene's AND with null and false giving null; the truncating division in place of
   the floor for a date before 1970; the offset after a change of the clock, not before it; `| 0`
   in place of `d2i`; the two words of `d18 + d18b` exchanged; a carry into the high word left out;
   the lower end of the rounding band one step too high.
2. `VarkaBookValuesSuite` itself: for each expression at least one row declines, or the expression
   has no guard; at least one has a null in each column; both sides of each bound are there. *Else
   200 rows could all be easy ones.* Each reason in `guards` is raised by a row. `CAST(x AS INT)`
   and `round(x, 2)` have NaN, both infinities, both zeros, both ends of INT and a value past each.
   The kernel of the set `avx512` as a session runs it, without `exactRefusalStatus`, declines the
   same rows as the one with it, and its bits hold those of the exact one.
3. In the Node test: each kind in the table of 3.2 is used by a row of the set, each in
   `RECORDED_ONLY` too. An expression with a planted unknown kind gives "not known" and no value.
4. The long run of 3.4, by the lead on GitHub, before b and before c merge. Its counts go into
   section 9.
5. Reading cells, in Node: `2023-02-29` is refused, `24:00:00` is refused, `128` for a TINYINT is
   refused, `1e400` is refused; a text with a tag in it stays text.
6. By hand: keyboard, a screen reader on the line of a declined lane, a phone's width.

## 6. The measurement

None of speed. Section 9 gets: the count of node kinds of the set, the size of `values.json` in
all, the kinds in `RECORDED_ONLY`, and the counts of the long run.

### 6.1 Predictions, registered before the run

1. The set uses 25 to 35 kinds of nodes.
2. `round(x, 2)` agrees after at most one correction for how Java writes a double.
3. The first run of the check finds more faults in guards than in values.

## 7. Risks

1. *A second meaning of the IR* must be kept with the first. The check makes each difference loud;
   the work of following is real. Count it in section 9 after three months; if it is more than two
   changes a month, the lead brings 3.5 to the owner again.
2. *Milestone 11's IR is rows of a table.* The `ir` record is the interpreter's input and hides
   that.
3. *Readers take it for Varka itself.* The sentence above the table, always.
4. *The decline of one row is not the decline of a batch.* It is: a batch declines if one of its
   lanes does. But a kernel may also decline by a bound taken over the whole batch, which is wider
   than each lane. 3.1's batch of equal rows cannot see that. If a kernel of the set has such a
   bound, the page says "may".

## 8. Sequencing

Row 890 waits for 881b (the `ir` records), 882a (the set) and 889b (the page). Part a needs 881b,
882a and, for its table, the page of 889a.

**Check again before you start:** (1) the form of the `ir` record, and for decimals which of the
two trees it is: the values are of the nodes that the page shows; (2) `Analysis.Refusal` and where
`refusals` is filled, which milestone 11 may have moved; (3) whether row 846's graph gives these
rows nodes that the reference does not know; (4) for b: that part a counted 35 kinds of nodes or
fewer.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-890] Record the value of each step on 200 rows`; `varka-890a-recorded-values`, from `master` after 889a merged | 800 |
| b | `[VARKA-890] Compute integer, null and choice steps in the browser`; `varka-890b-values-integers`, from `master` after 890a merged | 700 |
| c | `[VARKA-890] Compute date, zone, decimal and double steps in the browser`; `varka-890c-values-dates`, from `master` after 890b merged | 950 |
| d | `[VARKA-890] Feed an expression values of your own`; `varka-890d-values-page`, from `master` after 889b and 890c merged | 650 |

- **b**: `i + 1`, `l + l2`, the `CASE`, `coalesce(d, d2)`, the two conditions, the two integer
  casts, `hash(i)`, `hour(t)`. The Node test has a list of the rows not done yet, which shrinks to
  none in c.

## 9. Outcome

Not started.

## 10. A question for the owner

**Is the interpreter worth its keep?** Asked after part a, with the count of node kinds. (a) *Build
it.* Readers try their own values, which is half of G6. About 2,300 lines, and a second meaning of
the IR to follow. Recommended if the set uses 35 kinds or fewer. (b) Recorded rows alone: about 20
chosen rows an expression, nothing to keep in step, and G6 is met in part only. (c) The tool of row
886 computes the values by the real kernel: no second meaning, but only for who runs it, and for
the public only while row 895's service is open, which one machine of one person will not always
be.

**Answer (1 January 2027): (a), if the set uses 35 kinds of nodes or fewer.** Part a counts them.
With more the lead brings the count to the owner again, and b and c wait.
