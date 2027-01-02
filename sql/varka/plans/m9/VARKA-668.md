# VARKA-668: the fields and the day arithmetic of a TIMESTAMP

## 1. Where this came from

Row 668 of `PLAN.md`, a fan-out row, and goal G1: 57 of the 76 entries that take a `TIMESTAMP`
fused by the milestone's end. The census of the zone stack (rows 682 to 690) counts 27 fused in
full. 22 of the 49 left name this row, more than any other: the 16 functions of the row's text
that the stack leaves, and `datediff`, `date_diff`, `date_add`, `dateadd`, `date_sub` and
`add_months`, which the census gives to this row and the row's text does not name.

This plan is written against the stack and nothing of it can be built before the stack is on
master. The stack already gives `hour`, `minute`, `second` and `CAST(ts AS DATE)`.

## 2. The admission check, done

**The date.** Spark's analyzer puts `CAST(ts AS DATE)` under every date function of a
`TIMESTAMP`, so each reads the local date the stack computes. What each form does today, read
from the stack's compiler and not run:

| forms | today | what is missing |
| :--- | :--- | :--- |
| `dayofweek`, `weekday`, `extract(DAYOFWEEK_ISO)`, `datediff`, `date_diff`, `date_add`, `dateadd`, `date_sub` | fuse: the node over the date asks for no range | coverage rows, tests, census lines |
| `year`, `quarter`, `month`, `day`, `dayofmonth`, `dayofyear`, `weekofyear`, `last_day`, `next_day`, `trunc`, `add_months` | decline: `VarkaChronoCompiler.isNtzDate` admits the date of a `TIMESTAMP_NTZ` alone | that one test, then the same three |
| `extract`, `date_part`, `datepart` | their date and hour fields are the forms above; `SECOND` is `SecondWithFraction` and declines | one arm |
| `time_bucket` | declines | two arms, below |

The guard is sound for both types: it holds the date of any count of microseconds to the
calendar lowering's days, and a local time is such a count.

**`time_bucket`.** Under a day Spark's bucket is plain arithmetic on the instant and no zone is
read. From a day up, Spark steps the local time of the origin by whole days and searches for the
bucket that holds the instant. The bucket found by division on the local line was compared with
Spark's search (`results/VARKA-668-buckets.py`, its output beside it) for widths of 1 and 7 days
and two origins, over 447 zones, every half hour within two days of each change of offset from
1880 to 2037. It is the right one for 22,360,212 rows, one too high for 14,198 and one too low
for 1,270, never further. So three candidate starts decide it. The model reads the system's
TZif files at whole seconds, not Java's rules.

## 3. The design

### 3.1 The mechanism

- **The fields.** `isNtzDate` becomes `isTimestampDate` and takes a `TIMESTAMP` child too. No
  new node: `year(ts)` is `Year(GuardedRange(NarrowLane(floorDivLong(ToLocal(ts, zone), a
  day))))`, the tree of `year(ntz)` with `ToLocal(ts, zone)` for the column.
- **The fractional second.** With `r = microsOfDay(ToLocal(ts, zone))`, the unscaled
  `DECIMAL(8, 6)` is `r - ConstDivide(r, a minute, a day) * a minute`.
- **`time_bucket` under a day.** `VarkaTimeCompiler.ntzTimeBucket` over the instant, whole: its
  tests of a null, a non-positive and a too wide width, and its refusal at two 64-bit lanes
  (`TWO_LANE_TIME_BUCKET_REASON`), hold here too. In a zone of one offset a width of whole days
  takes the same path.
- **`time_bucket` by whole days.** With `o` the origin's instant, `w` its offset, `lo = o + w`
  and `b` the width, `k = floorDiv(ToLocal(ts) - lo, b)` and the three starts are `S(j) =
  ToInstantKept(lo + (k + j) * b, w, zone)` for `j` of -1, 0 and 1. The answer is `S(1)` where
  `S(1) <= ts`, else `S(0)` where `S(0) <= ts`, else `S(-1)`. `ts` is guarded so that the three
  products and sums are longs; a batch past the guard goes to the row engine. It is exact while the index is off
  by at most one; the part's suite holds that over Java's rules, and a zone that breaks it
  declines by name.

### 3.2 What is deliberately unchanged

- A calendar field over a day shift of the cast, `year(date_add(ts, 1))`, declines, as over a
  `TIMESTAMP_NTZ`.
- `time_bucket` by a year-month width declined by name until part j (section 9), which fuses it
  where a long vector has four lanes or more: the zoned tree passes the chain cap of a mixed-lane
  tree at two, which is 16, and not the 32 of wider vectors.
- `time_bucket` by a width over a day that is not whole days declines by name: Spark adds the
  part under a day to the instant after the calendar days, so its starts are another tree.
- `time_bucket` with a width or an origin that is no literal declines, as over a
  `TIMESTAMP_NTZ`.
- The fractional second of a `TIMESTAMP_NTZ`: row 351, milestone 10 (section 10, question 2).
- `date_trunc`: row 670. The same functions over a `TIMESTAMP_NTZ`: row 672.

**From the library.** Nothing is ported. `vecbricks/vechrono` #81 took its calendar algorithm
from Varka; #80 and #82 split the local time as the stack's fields do. The library has no form of
`time_bucket`.

### 3.3 Registered op counts

None is new. The first card's test asserts that each tree is the `TIMESTAMP_NTZ` tree over a
`ToLocal`, so its count is that tree's and the conversion's.

## 4. Files, and the parts

Each card is in `fanout/`, with the plan `dev/varka_fanout.py` wrote from it, but for card b's.

| part | card or work | pairs | changes main source | after |
| :--- | :--- | ---: | :--- | :--- |
| a | `VARKA-668-calendar-fields` | 4 | `VarkaChronoCompiler`, one test | the stack |
| b | `VARKA-668-day-numbers` | 4 | no | a, also to render its plan |
| c | `VARKA-668-weeks-and-truncation` | 4 | no | a |
| d | `VARKA-668-day-differences` | 4 | no | the stack |
| e | `VARKA-668-day-shifts` | 2 | no | a |
| f | `VARKA-668-fractional-second` | 3 | one arm and one method | a |
| g | `time_bucket` by a width under a day, by hand and not by a card | 1 | one arm | the stack |
| h | baseline sections, on `varka-668h-baseline-sections`: `datediff(ts@, ts2@)`, `date_add(ts@, 1)`, `add_months(ts@, 1)`, `extract(SECOND FROM ts@)`, `time_bucket(INTERVAL '1' DAY, ts@)` for part i, and `minute(t@)` and `second(t@)` of a `TIME`; two sections each, 104 in the queries suite with the `TIMESTAMP_NTZ` twin of `extract(SECOND)`. From master and before the kernels, so that its run is a baseline. The prose of `docs/sql-varka.md`, which no card may edit: "The calendar fields ... for now" goes from what the row engine takes, with part a | 0 | no | nothing |
| i | `time_bucket` by whole days, at full strength, with a build sheet of its own first: section 5.1 | 0 | one arm | 670b, for its reviewed `ToInstantKept` trees |

Part g is no card because its benchmark section needs a judgement: the arithmetic is refused at two
64-bit lanes in every zone, and `VarkaTimestampBaselineBase.refusing` knows only refusals under
`America/Los_Angeles`. Its arm takes a literal width whose whole days are none and hands the rest to
the text `VarkaZonedDeclines` has, so `VarkaZonedDeclinesSuite` asks for a width of a day instead.

Parts b to e add no main source. Each is a pull request of its own, since `dev/varka_fanout.py`
holds a branch to one card. One builder can take them in turn: d needs the stack alone; c and e
need a, and b needs a on master before its plan exists.

**The census mark.** The census counts `year` over `ltz` only from a coverage row whose `Year`
node takes an `ltz` operand, and it takes a date. Its spelling for a type read through the cast is
`ltz~`, with the coverage row quoted in the entry's note. `dev/varka_fanout.py` writes and checks
it from the card's unit, `unit: entry year ltz~ | year(ltzy)`, so the builder edits no census line
by hand. Cards a to e use the mark. The entries of card f take a plain `ltz`, since
`SecondWithFraction` reads the timestamp itself, and quote their row too.

**Which cards render when.** Five of the six have their plan beside them. Card b has none: its unit
`dayofmonth` quotes `day(ltzy)`, a coverage row of card a, and the tool answers "`day(ltzy)` is no
coverage row of the tree" until a is built and on master. `check` passes without the plan. The
other plans were written on a master without the stack, whose census lines differ. So before a
builder starts on a card, with the parts of its "after" column on master, run `python3
dev/varka_fanout.py plan <card> --write` and commit.

## 5. Tests, and what each is for

Each card names its own. A coverage row with a guard names its domain, and since the fixture's
`ltzy` is always of 2021, `VarkaDomains.TOTAL` lists it. Across the row:

| test | the failure only it catches |
| :--- | :--- |
| the trees are the `TIMESTAMP_NTZ` trees over one `ToLocal` | a calendar form reading the instant's date in UTC |
| each form over every window of `VarkaTimestampZoneSuite`, shuffled, against the row engine | a date one off near midnight beside a change of offset |
| the queries suite of the fields' benchmark | a form listed as not fused that fuses |
| part i: Java's rules in place of the script's | a zone whose bucket is two off |

### 5.1 The build sheet of part i

**Branch:** `varka-668i-whole-day-bucket`, from `varka-timestamp-parts` at `2c54b5b9b00`.

**What Spark does** (`DateTimeUtils.timeBucketFromTimestampDTInterval`). Bucket `k` starts at
`timestampAddDayTime(origin, k * b)`: the origin's local date and time, moved by whole days on the
clock, and back to an instant by `ZonedDateTime.plusDays`. So the rule is *kept*: where the clocks
repeated the start it has the offset `w` the **origin** has, not the row's; where `w` is not valid,
the earlier offset; in a gap, later by the gap's length. It is not `date_trunc`'s rule, which keeps
the row's offset. From an estimate Spark steps to the last `k` whose start is not past the row.

**The origin.** Foldable, by the analyzer. Left out it is `daysToMicros(0, zone)`, whose local time
`lo` is 0 but where the zone skipped that midnight. `lo` is `DateTimeUtils.fromUTCTime(o, zone)` and
`w = lo - o`, both at compile time and literals of the kernel.

**The lowering,** of nodes that exist: `ToLocal`, `ToInstantKept`, `IntArith`, `BitOp`,
`ConstDivide`, `GuardedRange`, `Compare` and `IfElse`.

    held = guard(ts)
    days = floorDivLong(ToLocal(held) + -lo, b) * b
    S(j) = ToInstantKept(days + (lo + j * b), w)            for j = 1, 0, -1
    IF(S(1) <= held, S(1), IF(S(0) <= held, S(0), S(-1)))

- One division, by `b` itself: whole days are `2^13` times an odd number at least, so `floorDivLong`
  takes any of them, and `long_divide.smt2` proves the division with the divisor left free.
- `lo + j * b` is one literal, and a sum with 0 is left out.
- **Why three starts are enough.** With `off` a value's offset, `S(-1) <= ts` and `S(2) > ts` both
  hold where `off` of the row and of the start differ by at most `b`. Two offsets differ by 36 hours
  at most, so that is so for two days or more in any zone. For one day it needs that two offsets
  which hold within five days of each other differ by at most a day. `results/VARKA-668-buckets.txt`
  has 86400 seconds as the most, and the three starts right in 3,398,504 rows of 3,398,504. The
  suite asks Java's rules both.

**The depth,** the longest path to a leaf, by hand:

| step | default origin, `lo = 0` | another origin |
| :--- | ---: | ---: |
| the guard | 1 | 1 |
| `ToLocal` | 2 | 2 |
| `+ -lo` | none | 3 |
| the floor division: shift, sign, mask, sum, quotient | 7 | 8 |
| `* b` | 8 | 9 |
| `+ (lo + j * b)` | 9, and none for `S(0)` | 10 |
| `ToInstantKept` | 10, and 9 for `S(0)` | 11 |
| the comparison with `held` | 11, and 10 for `S(0)` | 12 |
| the inner choice | 11 | 13 |
| the outer choice | 12 | 14 |

| zone | one day | more days |
| :--- | ---: | ---: |
| UTC, or one offset: part g's tree, which reads no zone | 9, or 11 from an origin that is not instant 0 | 13, or 15 |
| the offset changes | 12, or 14 where `lo` is not 0 | the same |

**All fit a cap of 16,** so the part is built. The tree is also of the long lane alone, whose cap is
64 from 256 bits up (`VarkaEmitBudget.chainDepthCap`): the 16 binds it at two lanes, and in a tree
that joins an int lane to it. A bucket over a `DATE` column, whose cast is 4 levels, is 16 from the
default origin and fuses, with nothing to spare. These wait for a cap of 32, where the offset
changes: that bucket from another origin (18), and a field or the date of a bucket (19 for the date
from the default origin, 21 from another). They compile and are left as "exceeds the emitter's fused
budget". From 256 bits up the cap is 32 since part f of `VARKA-671.md`, section 9, and they fuse.

**Lane calls of the zone nodes** at `s` steps: `(1 + 2s) + 3 * (4s + 5)`, 44 at two and 128 at
eight.

**Ranges and guards.**

- `held` keeps `ts`, and `ts - lo`, at least `4b` and two days from both ends of a long. The
  farthest that a step here or in Spark's search goes is three buckets and two offsets. So no sum
  needs a check, and no batch on which Spark raises is answered. Any other batch declines under
  `value-range`, and the row engine answers or raises.
- `b` to 2^60 microseconds and `o` to 2^61 either way, or it declines by name. Inside them the guard
  is never empty and no literal overflows.
- `VarkaOperandRange` has every rule needed. A start's range is that of the batch, wider by up to
  two buckets before and one after, or by one more before in a batch that holds rows on both sides
  of the origin. So a batch of a year in a zone
  with two changes a year is served for widths to about a year, and past eight changes declines.

**Tests,** each with the fault it catches:

| test | the fault |
| :--- | :--- |
| `VarkaZoneCompilerSuite`: the tree, at two widths and two origins | the row's offset kept in place of the origin's; a start left out |
| the depths of the second table, a bucket of a `DATE` from both kinds of origin, and the date of a bucket | a step added past the cap |
| declines by name: a width and an origin too far, a null origin, no zone, an unknown zone, two lanes | a literal that overflows; a throw at compile time |
| every change of offset of every zone of the JVM: the three starts against Spark's search, the index off by -1, 0 and 1 and never more, and the bound on near offsets | a zone whose bucket is two off |
| `VarkaTimestampZoneSuite`: 1, 7 and 30 days, three origins, every window | any wrong start in the kernel |
| by hand: a day of 23 hours; an origin in the second 01:30; a midnight in a gap; a day begun before the clocks went back over midnight; the day Samoa skipped | buckets of 24 hours; `EARLIER` for kept; `S(1)` or `S(-1)` never chosen |
| thirty days from the ends of a long, for a week | an answer where Spark raises |
| garbage under nulls; a comparison, a difference and a filter over a bucket | a guard on a null row; a nested zone node with a wrong range |

**From the library.** `vecbricks/vechrono` has no `time_bucket`; the buckets of its `ZoneTable` are
those of a lookup table. It has the two halves: `InstantVector.atZone`, and
`ZonedDateTimeVector.ofLocal` with a preferred offset a row, its `Resolve.KEPT`, the rule taken here
through the stack's `ToInstantKept`. What differs: the offset kept is one literal, the origin's, and
the search for the bucket is Varka's own. Nothing is ported.

**Not here:** a year-month width; a day and a part of one; an expression that waits for the cap.

## 6. The measurement

`VarkaTimestampFieldsBaselineBenchmark`, committed as `sql/core/benchmarks/`
`VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-epyc7763-results.txt` before the fusion, on an
EPYC 7763 at 256 and 128 bits. Its sections for a year in no order under `America/Los_Angeles`
hold G7's bar: at least 5 times the row path where the kernel reads the zone.

### 6.1 Predictions, registered before the run

1. `year`, `month`, `day`, `quarter` and `dayofyear` pass 5 times at 256 bits: the conversion is
   the cast to `DATE`'s, and the calendar prefix is shared.
2. `dayofweek` and `weekday` are the fastest, `weekofyear` the slowest of the fields.
3. No section is slower than the row path at 128 bits. If one is, its form declines at two lanes
   by name and the card's pair is claimed `ltz^`, which G1 does not count.

Of part h's sections, registered before their run:

4. `datediff`, `date_add` and `add_months` pass 5 times at 256 bits, as `day` does. `datediff`
   gains most: Spark finds two local dates a row.
5. `minute` and `second` of a `TIME` divide by a long constant twice, as `hour(ntz)` does, and at
   128 bits come within a tenth of their row path. If one is slower, it declines at two lanes
   without AVX512DQ by name.

## 7. Risks

1. The renaming admits a form nobody listed. The queries suite and
   `VarkaZonedDeclinesSuite` both fail on a form that fuses where a text says it declines.
2. A batch of more changes of offset than the ladder's eight goes to the row engine until the
   tables of row 686. A year has two in most zones.

## 8. Sequencing

Section 4's table, in its order. Across the three rows of the TIMESTAMP functions, by pairs
gained for the work:

| order | part | pairs | total of 76 | the work |
| ---: | :--- | ---: | ---: | :--- |
| 1 | 668a | 4 | 31 | one test widened |
| 2 | 668b to 668e | 14 | 45 | rows and tests |
| 3 | 670a: `from_utc_timestamp`, `to_utc_timestamp` | 2 | 47 | two arms on existing nodes |
| 4 | 668f | 3 | 50 | one arm |
| 5 | 668g: `time_bucket` under a day | 1 | 51 | one arm |
| 6 | 671a: `ts - ts`, `timestampdiff` to a week | 1 | 52 | two arms |
| 7 | 670b: `date_trunc` | 1 | 53 | two trees, four range rules |
| 8 | 671b: `ts` and an interval column, `timestampadd` to a week | 1 | 54 | two arms |
| 9 | 671c: months | 3 | 57 | a range rule, two arms |
| 10 | 671d, 670d: `timestampdiff` by months, `months_between` | 2 | 59 | a chain cap to decide first |
| - | 670c: `make_timestamp(date, time)`; 668i: `time_bucket` by whole days | 0 | 59 | the rows ask for them |

G1's 57 is met at step 9 with nothing to spare, and step 10 adds two. Rows 667 and 669 hold the other 17 pairs and are
the slack.

**Side by side.** At most three builders, one a row, after 668a:

| pair of parts | where they meet | verdict |
| :--- | :--- | :--- |
| 668b to e, and 670a or 671a | `VarkaCoverageSuite`, `VarkaDomains`, `VarkaTimestampZoneSuite`, the census, generated files | side by side; keep both sides' rows and tests, then regenerate inside the merge |
| 668f, 668g, 670a and 671a | the switch of `VarkaZoneCompiler.arm`, one line each of `VarkaZonedDeclines` and its suite | side by side; adjacent lines, no shared logic |
| 670b and 671c | `VarkaOperandRange`, its suite and its proofs | one after the other |
| 671a, 671b, 671c | the same methods | one after the other |
| 668i and 670b | `VarkaZoneCompiler`, `TWO_LANE_REFUSED_DST` of the benchmarks' base | one after the other |

## 9. Outcome

**Part a is built**, on the branch `varka-668a-calendar-fields`. `VarkaChronoCompiler` holds the
date of a `TIMESTAMP` to the days that the date of a `TIMESTAMP_NTZ` is held to, 1 March -12799 to
15 August 33134, and a batch with a live day outside goes to the row engine.

*What fuses by it.* The card's four, `year`, `quarter`, `month` and `day`. Also `dayofmonth`,
`dayofyear`, `weekofyear`, `last_day`, `next_day` and `trunc` (by a literal or a column),
`add_months` (likewise), `CAST(ts AS DATE)` plus or minus a year-month interval, and `extract`,
`date_part` and `datepart` of `YEAR`, `QUARTER`, `MONTH`, `DAY`, `DOY`, `WEEK` and `YEAROFWEEK`.
Their coverage rows and census marks are the later cards'. `next_day` and `trunc` to a week need no
guard: a local date is at most 107 million days from 1970. A field over a day shift of the cast,
`year(date_add(ts, 1))`, still declines.

*Declines that became false.* One assertion of `VarkaZoneCompilerSuite`, one line of three
expressions in `VarkaZonedDeclinesSuite`, and nine `Fusion.NONE` marks of
`VarkaTimestampFieldsBaselineBenchmark`. A test of `VarkaExpressionCompilerSuite` still passed, but
only because its cast has no time zone; it says so now.

*Against vechrono.* Nothing is taken. Its zoned getters add the offset and then run the local
getters, the shape used here, and its calendar arithmetic came from `VarkaChrono`. It differs in
range: it finds the 400-year era by a division of doubles, so it serves every day of a
`LocalDateTime` with no guard, where Varka multiplies and shifts on int lanes, exact over the
guarded days only. Spark's documented years, 1 to 9999, are far inside them.

**Parts f and g are built** in one branch, `varka-668f-fractional-second`. Nothing was compiled or
run where they were written, and the generated files and the census lines wait for GitHub. Not
measured.

*Part f* is `extract(SECOND FROM ts)`, with `date_part` and `datepart`, by the card. The decimal
compiler takes it as an output or a decimal operand. The card's outcome has the rest. It divides by
two long constants, the form for which `time_bucket` declines at two lanes without AVX512DQ, and
stays fused there: Spark builds a `Decimal` for each row, and the nearest measured form, the same
field of a `TIME`, was 1.2 to 1.3 times the row path on an EPYC 7763 at 128 bits
(`VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`). The section of
`extract(SECOND FROM ts@)` decides it.

*Part g* is `time_bucket` of a `TIMESTAMP` by a day-time width: the `TIMESTAMP_NTZ` form over the
instant. What differs from section 4:

- **Whole days and any width past a day fuse in a zone of one offset,** as section 3.1 has it. Section
  4's arm would hand them on. In such a zone Spark's calendar day is 24 hours, so the starts are
  those of a `TIMESTAMP_NTZ`. In a zone whose offset changes a width of whole days fuses since
  part i, and only a day and a part of one declines.
- **The census line** of `time_bucket` takes a plain `ltz`, the default of question 3.
- **The benchmark's refusal** depends on two settings of the session, two-lane checks and the level
  of the vectors, so `VarkaTimestampBaselineBase.timed` can take the session's settings, and
  `time_bucket` alone reads the second. No section runs in another zone, so refusals stay under
  `America/Los_Angeles`.
- **The text of the two-lane decline** says "of a timestamp" for both types.
- **`VarkaTimestampTwinSuite`** knows `time_bucket` under a day as a third form that reads no zone
  though Spark's marker says so. Two of its twins leave the zone-reading count.

*Against vechrono.* It has neither form. Nothing is taken.

**`minute` and `second` at two lanes,** a follow-up on `varka-668-two-lane-minute`. Prediction 3 of
section 6.1 fell: `VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`
has `minute(ntz)` at 83.6 ns a row and `second(ntz)` at 86.8, 0.7 times the row path's 59.6 and 59.5,
and the same with nulls. They now decline by `TWO_LANE_MINUTE_REASON` on an x86 host of two 64-bit
lanes without AVX512DQ, over a `TIMESTAMP_NTZ` and over a `TIMESTAMP` in every zone.

**Lifted on 1 January 2027** on `varka-699h-half-first-default`, but for a `TIMESTAMP` in a zone of
one offset other than zero and for a host of one lane: the division that cost 20 ns has no mask at
two lanes by default, and `extract(SECOND)`, which then still gains nothing, declines instead
(`VARKA-699.md` 5.14). The same runs answer predictions 3 and 5 below: `datediff`, `date_add`, and
`minute` and `second` of a `TIME` win at 128 bits, so they need no decline.

- **Why `hour` stays.** Each division by a long constant takes about 20 ns there. `hour` divides
  twice, by the day and the hour, and took 60.0 ns against 61.3. The other two divide by sixty as
  well. `time_bucket` divides only twice and declines, since its row path is cheaper.
- **Over a `TIMESTAMP`** no run has timed the kernel. It is the same tree with the zone's conversion
  below it, and the row path takes 90 ns in `America/Los_Angeles` and 68 under UTC.
- **`minute` and `second` of a `TIME`** are left alone. They divide twice, but no committed file
  holds their row path at 128 bits, and no baseline class has a section of them.
- **The fractional second** is left too. It divides as often as `hour`, but it stores a decimal, and
  neither that kernel nor its row path was timed. Its section is added here, so part h owes three.

**Part i is built** on `varka-668i-whole-day-bucket`, as its sheet has it (section 5.1): in a zone
whose offset changes `time_bucket` of a `TIMESTAMP` by whole days fuses. Nothing was compiled or run
where it was written, and the generated files and the census note wait for GitHub. Not measured.

- **By a day and a part of one,** as `INTERVAL '30' HOUR`, it declines there with a reason that
  names no row: no row plans it.
- **At two lanes** on an x86 host it declines, as every form that keeps an offset.
- **The coverage row** is a week, whose divisor `timestampdiff(WEEK, ...)` had proved by name.

Part h is merged (#2595), and its run came before the kernels. Its section of
`time_bucket(INTERVAL '1' DAY, ts@)` was listed `NONE` there: with this part it is `WHOLE`, and
`NONE` where the session refuses two-lane conditions.

**Part h has its run** (30 December 2026, EPYC 7763, runs 52706583841 at 256 bits and 52706591126 at
128, commit `557c37f5f0d`). The fourteen sections are added to
`VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-epyc7763-results.txt` and its `-128bit` file, and
every older section is as it was. Those 88 are of commit `eed9974aede` (26 December 2026), runs
51864198044 at 256 bits and 51865019649 at 128, which the provenance files no longer name. ns a row,
the row path first:

| section | 256 bits | 256, one in ten null | 128 bits | 128, one in ten null |
| :--- | ---: | ---: | ---: | ---: |
| `datediff(ts, ts2)` | 174.1, 19.7 | 159.2, 13.3 | 159.2, 166.0 | 144.8, 197.3 |
| `date_add(ts, 1)` | 98.2, 9.6 | 90.9, 9.6 | 92.0, 102.6 | 90.2, 119.3 |
| `minute(t)` of a `TIME` | 43.6, 9.5 | 43.2, 9.0 | 44.3, 59.0 | 44.5, 58.5 |
| `second(t)` of a `TIME` | 43.4, 9.3 | 43.2, 11.7 | 43.9, 58.5 | 44.2, 58.2 |

`extract(SECOND FROM ts)`, `time_bucket(INTERVAL '1' DAY, ts)` and `add_months(ts, 1)` did not fuse
at that commit, so their sections are the baseline: both arms are the row path.

- **Prediction 4 holds for two of its three.** `datediff` is 8.8 and 12.0 times the row path,
  `date_add` 10.3 and 9.5 times. `datediff` gains most in time saved, but in ratio only with nulls.
  `add_months` waits for a run at a commit where it fuses.
- **Prediction 5 fell.** `minute` and `second` of a `TIME` are a third slower than the row path at
  128 bits, not within a tenth. By its own rule they decline at two lanes without AVX512DQ. That is
  not built. It replaces "left alone" of the follow-up above, which had no row path to go by.
- **Prediction 3 fell for the day arithmetic too.** `datediff` and `date_add` of a `TIMESTAMP` are
  slower at 128 bits by 36 and 32 per cent with nulls. Without them they read 4 and 12 per cent
  slower, which one run cannot tell from level. By its rule they decline by name, as `minute` and
  `second` do: on an x86 host of two 64-bit lanes without AVX512DQ. That is not built.
- **A host with AVX512DQ keeps them.** The other fields that read a local date have not been timed at
  128 bits on the EPYC 7763 since they fused. On a Xeon 6975P-C at 128 bits (run 52702480839)
  `dayofweek(ts)` takes 40.9 ns a row against 88.2 and `weekday(ts)` 40.7 against 82.0.
- **Open: their census mark.** Prediction 3's rule claims such a pair `ltz^`, which G1 does not
  count: `datediff`, `date_diff`, `date_add`, `dateadd` and `date_sub`. But `minute` and `second`
  kept their plain `ltz` when they took the same decline. The census counts 69 of 75 pairs today,
  and G1 asks for three quarters, so it is met either way.

**Part j is built** on `varka-668j-year-month-bucket`: `time_bucket` by a year-month width. Nothing
was compiled or run where it was written, and the generated files wait for GitHub. Not measured.

- **It is Spark's own search** (`DateTimeUtils.timeBucketYMInterval`): the index is the months
  between the two local dates over the width, floored, and one step back where that bucket starts
  past the timestamp. Both starts are the origin's date moved, never one start moved from the
  other: from 31 January the bucket before 28 February starts on 31 January.
- **The two starts are compared as instants.** The `TIMESTAMP_NTZ` form compares dates, which a
  change of offset can put in another order than the instants.
- **Two range rules are new**, since a zone node needs its operand's range: the month of a day, over
  the sum `year * 12 + month` as one, and an int divided by a constant. A sum of the two fields'
  own ranges would be 11 months wider at each end, which is two changes of offset more.
- **In a zone of one offset** it is the `TIMESTAMP_NTZ` tree over the local time.
- **At two lanes** it declines on an x86 host, as every form that keeps an offset, and elsewhere by
  the chain cap: only a width of one month at UTC fits it.
- **From the library:** `vecbricks/vechrono` has no `time_bucket`. Its `InstantVector.atZone` and
  `ZonedDateTimeVector.ofLocal` are the two conversions here.

**The fields at 128 bits, read 1 January 2027.** Batch 6's head `4e2032e1326`, run 53084804809, an
EPYC 7763: `VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-epyc7763-kernels-128bit-results.txt`.
The file of the same name without `-kernels` is the time before. `results/VARKA-668-sections.txt`
lists every section of the classes that had run, with its time before and its verdict; its script
takes the others once their files are there. Where the time before is of a kernel too - the
`TIMESTAMP_NTZ` twins, `datediff`, `date_add` and the `TIME` fields - the time without one is the
row path's of the same run. Its rule is that of `VARKA-689.md` 4.10: a section is
slower under 95 percent of the row path's rate. One run is no verdict under 1.3 times, so a section
below without a number waits for its second run.

- **Prediction 3 fell.** These read slower: `hour(ts)` under UTC and `+01:00`, and
  `extract(SECOND FROM ts)` under `America/Los_Angeles`, each with and without nulls. So do their
  twins `extract(SECOND FROM ntz)`, with and without nulls, and `hour(ntz)` with no nulls; the older
  file has `hour(ntz)` as a tie.
- **Prediction 5 fell, on two runs.** `minute` and `second` of a `TIME` run at 73 to 78 percent of the
  row path's rate in both files, since the older one times their kernels too. By the prediction
  they decline at two lanes without AVX512DQ.
- **Part h's decline of the day arithmetic is withdrawn.** `datediff` and `date_add` read slower in its
  run, whose zone steps had a mask; with the steps of `VARKA-689.md` 0.7 they win.
- **Under `America/Los_Angeles` the calendar fields win:** `year`, `quarter`, `month`, `day`,
  `dayofyear`, `dayofweek`, `weekday`, `weekofyear`, `last_day`, `next_day`, `trunc`, `datediff`,
  `date_add` and `add_months` are at 1.3 times or more, with and without nulls.
- **Why the losers lose,** from the lowerings and `width_audit.json`; no run took a kernel apart. C2
  compiles no mask of two 64-bit lanes on x86, and without AVX512DQ no conversion of a long to a
  double, by which a long constant divides. `hour` and the `TIME` fields divide twice. The fraction
  of a second divides, blends and stores a decimal from two vectors. `+01:00` is a sum with a range
  guard, which is a mask, where a zone with changes has the steps with no mask of `VARKA-689.md` 0.7.
  One row in ten null costs most kernels that guard or blend roughly 10 to 30 ns a row more, and
  the casts that do neither nothing.
- **The ten-year sections** fall back in every batch at this width, as the class expects: no kernel
  reads a zone's table there. They are not slower. Item 2 of `PLAN.md` 1.2 asks for no such batch and
  names no width.

Owed: the 256-bit run of this class, whose bar is 5 times, and a second run at 128 bits.

## 10. Questions for the owner or the lead

1. **Teach `dev/varka_fanout.py` the `~` mark?** Settled, 29 December 2026: yes, before card a.
   The tool has it, and section 4 says how the cards use it.
2. **Take the fractional second of a `TIMESTAMP_NTZ` in card f?** It is the same arm without the
   conversion, and would finish `extract` over `ntz`. Row 351 owns it and was moved to milestone
   10. Recommended: yes, as a later card; the default leaves it.
3. **Is `time_bucket` a plain `ltz` when a year-month width declines?** The census claims `ntz`
   plainly though all but a width of one month decline there. Default: the same for `ltz` once part
   g is in. If the answer is no, part i and the zoned months come first, and G1 needs one pair
   more from rows 667, 669, 670 or 671.
