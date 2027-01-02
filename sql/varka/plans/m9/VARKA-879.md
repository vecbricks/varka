# VARKA-879: The hour, minute and second as a fraction of a turn

## 1. Where this came from

G7 asks that no date or time expression be slower than Spark. At two long lanes on x86 without
AVX512DQ that fails for some fields of a timestamp: `minute` and `second` decline in a zone of one
offset other than zero, `hour` there loses over nulls, and `extract(SECOND)` declines
(`VARKA-699.md` 5.14). All are built on divisions of a long by a constant.

vechrono measured four forms of the same fields (VECHRONO-143, its `ClockFormsBenchmark`). Its
`Doubles` has no division. Nanoseconds a value, the kernel alone, **one run a CPU**:

| microseconds since the epoch | 7763, 128 bits | 7763, 256 | 9V74, 512 | Neoverse N2 |
| :--- | ---: | ---: | ---: | ---: |
| hour, `HALF_FIRST` / `Doubles` | 4.97 / 0.59 | 3.03 / 0.33 | 0.94 / 0.23 | 3.93 / 1.08 |
| minute, the same | 8.68 / 0.61 | 4.37 / 0.33 | 1.54 / 0.23 | 7.81 / 1.08 |
| second, the same | 8.69 / 0.59 | 4.39 / 0.36 | 1.54 / 0.23 | 7.81 / 1.08 |
| minute of a day's nanoseconds | 3.92 / 0.42 | 1.98 / 0.24 | 0.78 / 0.15 | 3.48 / 0.78 |

These are vechrono's numbers and Varka has none of its own yet. No run times the form that is
Varka's default past two lanes, `CORRECTED`, against `Doubles`.

## 2. The admission check, done

* **The arithmetic is exact.** Z3 and cvc5 each prove every step of section 3.1 over every `long`
  (`clock_turns.smt2`, section 5), in under a second a solver.
* **The constants are vechrono's.** They are derived in Varka from a turn and two shifts, and equal
  the ones its `ClockForms` states.
* **The form needs neither a mask nor a conversion**, which C2 does not compile at two long lanes
  there. It uses `add`, `sub`, `mul`, `and`, shifts and reinterpretations of a long vector, and
  `add` and `mul` of a double one. Each long product is of two halves under `2^32`, written so that
  C2 sees it and emits one `vpmuludq`.

## 3. The design

### 3.1 The form

A *turn* is what the field goes round in: a day for the hour, an hour for the minute, a minute for
the second. With `x` the count and `2^s * N` the turn, over every `long`:

    u = x + 2^63                              unsigned
    v = (u >>> s) - (u >>> b) * c + ahead     c a multiple of N, so v mod N is the place in the turn
    f = bits(double(2^52 + v) * (2^j / N) + C)
    field = ((f & (2^j - 1)) * parts) >>> j   parts = 24 or 60

`v` is under `2^49`, so `2^52 + v` is a double made from its bits by an integer add. `C` takes the
`2^52` away again and adds a few units, so that the product's rounding never falls below a whole
field and never reaches the next. `f`'s low `j` bits are then the fraction of a turn.

For a `TIME` and for nothing else, `x` is known to be under a day, and `v` is `x >>> s`.

### 3.2 One IR node

`ClockField(child, turn)`, a long-lane node with the field as its value, and the enum
`VarkaClockTurn`, which holds the constants. The compiler puts it under the `NarrowLane` that the
fields have today.

The present nodes could spell the form (`IntArith`, `BitOp`, `ReinterpretLane`). That was not taken:
a tree holding `ReinterpretLane` counts as a math port in `VarkaEmitBudget`, it adds the double lane
to the kernel's plan, and `VarkaOperandRange` would lose the field's range, so that a zoned
expression over a field would newly decline. One node hides the doubles in its lowering, as
`ConstDivide` does, and has one range rule: 0 to `parts - 1`.

### 3.3 What it serves

| expression | now | with the form |
| :--- | :--- | :--- |
| `hour`, `minute`, `second` of `TIMESTAMP_NTZ`, and of `TIMESTAMP` in any zone | two to three divisions | the node over the local time |
| the same of the nanosecond types | the microsecond type's, over the first word | the same |
| `minute`, `second` of `TIME` | two divisions | the node, over a day's nanoseconds |
| `hour` of `TIME` | one division | kept: nothing declines it, and vechrono's form for it is another one, with a proof of its own |
| `extract(SECOND)` | two divisions, and a `DECIMAL` store | kept, see below |

`extract(SECOND)` needs the microseconds of the minute. The node has the whole turns above `f`'s low
bits, so they are `((v - turns * N) << 6) | (x & 63)` with the second's constants: one more product
of halves and three operations. It would not lift the decline, whose cause at two lanes is the
`DECIMAL` store's rearranges and not the division (`VARKA-699.md` 5.14).

The node is two levels where the divisions are nine to thirteen, so a field of a moved timestamp
comes under the chain cap of two long lanes, 16: `hour(ts + INTERVAL '1' MONTH)` goes from 23 levels
to 16 and fuses at 128 bits, on Arm too, where it declined. Under another expression it is 17 and
still declines there.

### 3.4 The option

`clockTurns`, read by the compiler. Off builds the trees of today, byte for byte.

### 3.5 Part b: a fixed offset with no guard

In a zone of one offset other than zero the local time is a guarded sum, and the guard is a mask:
29 ns a row at two lanes, 51 with nulls (`VARKA-699.md` 5.14). A clock field only needs the local
time up to whole days. So the offset `o` is first brought into `[-day, 0)`, and the sum is

    x + (o' + ((x >> 63) & day))

which adds a value in `[-day, 0)` to an `x >= 0` and one in `[0, day)` to an `x < 0`, so it never
wraps. Spark answers every `long` there without raising, so the guard declined batches for nothing.
This is for `hour`, `minute` and `second` alone; a date or a cast keeps the guard.

### 3.6 What was taken from vechrono, and what differs

Taken: the form, its constants and its error bound. Different: the constants are derived from the
turn and not written out; the proof is a file two solvers check and not a comment; the domain's
shift to unsigned is an add, which is the same instruction count as its `xor`.

## 4. Which default, decided before any run

`clockTurns` is on at every width, **provisionally**: the only evidence is vechrono's, and past two
lanes it is against another form than Varka's. Varka's own runs (section 6) settle it, for each of
the widths 128, 256 and 512 bits and for Arm:

1. The form stays on at a width if no field of `VarkaTimestampFieldsBaselineBenchmark`,
   `VarkaTimestampNtzFieldsBaselineBenchmark` or `VarkaTimestampNanosFieldsBaselineBenchmark` is
   slower with it than with `clockTurns=false` by more than 5%, in both of two runs on one CPU.
2. Otherwise it goes off at that width, resolved from the lanes the plan carries, as `longDivide`
   is, and never from the host.
3. Three fields of one column in one projection share their divisions today and would share nothing
   but the column. If that query alone is slower past 5%, the compiler keeps the divisions for it.
4. **A decline is lifted** only where the cause it names is gone from the kernel. It comes back if
   the run shows the kernel slower than the row path.

Under rule 4: `TWO_LANE_MINUTE_REASON` (the division's mask) goes wherever `clockTurns` is on.
`TWO_LANE_FIXED_ZONE_MINUTE_REASON` (the guard's mask) stays in part a and goes in part b.
`TWO_LANE_FRACTION_REASON` stays.

**Predictions**, at 128 bits on the EPYC 7763 against the stored runs: `hour(ntz)` from 12.6 ns a
row to between 8 and 10, as the division is 5 of them; `hour(ts)` at `+01:00`, part b, from 47.3 to
under 15, and over nulls from 68.7 to under 30.

## 5. Proof and tests

| what | holds |
| :--- | :--- |
| `clock_turns.smt2`, rendered from `VarkaClockTurn` | for every count: `v` is in range and has the place in the turn; the rounded product gives the field; each product's operands are halves; and without the added units some count gets the wrong field |
| `VarkaClockFieldSuite` | the answers against `java.time` and against Spark's row path: both ends of the range, every second of four days on either side of the epoch, each boundary of a field and its neighbours, nulls, 2, 4 and 8 lanes, both forms; and that the loop holds no mask, no compare and no conversion |

By hand, and not by a solver: that an integer under `2^52` added to the bits of `2^52` is the
double of their sum, and that a sum of two doubles whose exact value is an integer in
`[2^52, 2^53)` is that integer. That C2 emits `vpmuludq` is vechrono's observation, which no test
here repeats.

## 6. The runs owed

Each class twice on one CPU, with and without `clockTurns`, at 128 bits with
`-XX:MaxVectorSize=16`: `VarkaTimestampFieldsBaselineBenchmark`,
`VarkaTimestampNtzFieldsBaselineBenchmark`, `VarkaTimestampNanosFieldsBaselineBenchmark`. The same
at 256 bits on the EPYC 7763, at 512 on an EPYC 9V74 or later, and on Arm. The first class at 128
bits is the one that confirms the lifted declines.

## 7. Risks

1. Three fields of one column cost three nodes (rule 3).
2. The evidence is another library's, from one run a CPU.
3. `clock_turns.smt2` was rendered by a port of the renderer, as no Java runs where this was built.
   `VarkaProofFilesSuite` compares the two.

## 8. Sequencing

Three branches, each over the one before, so that each is under the size cap. Part a1: this plan; the
node and its lowering; the option, off, and the compiler; the tests. Part a2: the proof and the
default. Part b: the offset with no guard and its decline.

**For the owner:** whether a default may rest on another library's run until Varka's own. Recommended:
yes, as the old form stays one option away and the runs are part of this row.
