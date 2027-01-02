# VARKA-671: the arithmetic of a TIMESTAMP

## 1. Where this came from

Row 671 of `PLAN.md`, by the owner's decisions 1 and 8, and goal G1: 57 of the 76 entries that
take a `TIMESTAMP` fused. The census of the zone stack (rows 682 to 690) counts 27 fused in full
and gives six of the others to this row: `ntz_minus_ntz` (the operator `ts - ts`),
`datetime_sub`, `ntz_plus_dt`, `ntz_plus_ym`, `timestampadd` and `timestampdiff`.

The stack leaves less than the row's text says. `ts` plus or minus a **literal** day-time
interval fuses already, under a day as one checked sum and from a day up by the kept offset.
Everything else of the row declines by name.

## 2. The admission check, done

**What Spark computes,** from `DateTimeUtils`. `L(t)` is the local time of `t` in the session
zone; *kept* is the resolution of a local time that prefers the offset the value had.

| entry | Spark's method | on the instant or the local time |
| :--- | :--- | :--- |
| `ts - ts2` | `subtractTimestamps` | the microseconds from `L(ts2)` to `L(ts)`; past a long it raises in every mode |
| `ts + dt`, `ts - dt` | `timestampAddDayTime` | `dt`'s whole days, truncated toward zero, move the local time, back by the kept offset; the rest, of `dt`'s sign, moves the instant |
| `ts + ym`, `ts - ym` | `timestampAddMonths` | the local date by months, the day held to the month's end; back by the kept offset |
| `timestampadd`, `MICROSECOND` to `HOUR` | `timestampAdd` | the instant alone, no zone |
| `timestampadd`, `DAY`, `DAYOFYEAR`, `WEEK` | the same | the local time by days, back by the kept offset |
| `timestampadd`, `MONTH`, `QUARTER`, `YEAR` | `timestampAddMonths` | as `ts + ym` |
| `timestampdiff`, every unit | `timestampDiff` | the whole units from `L(start)` to `L(end)`, truncated toward zero |

A fixture with a naive answer must fail, so here is what the clocks do, for
`America/Los_Angeles` in 2021. Spring: 14 March, 02:00 to 03:00 skipped. Autumn: 7 November,
01:00 to 02:00 repeated.

| form | row | the answer | the naive answer |
| :--- | :--- | :--- | :--- |
| `ts - ts2` | 14 March 04:00 less 01:00 | 3 hours | 2 hours, the instants' difference |
| `ts - ts2` | 7 November 02:00 less 01:00, the first | 1 hour | 2 hours |
| `ts2 - ts`, the two rows above | the ends exchanged | minus 3 hours, minus 1 hour | minus 2 hours, both |
| `timestampdiff(DAY)` | 13 March 12:00 to 14 March 12:00 | 1 | 0, since 23 hours passed |
| `ts + INTERVAL '1' MONTH` | 14 February 02:30 | 14 March 03:30, the gap's length later | 01:30 |
| `ts + INTERVAL '1' MONTH` | 7 October 01:30 | 7 November 01:30, the first | the second |
| `ts - INTERVAL '1' MONTH` | 7 December 01:30 | 7 November 01:30, the second, by the kept offset | the first |

**The end date of `timestampdiff`.** The whole months need the end's date moved a day toward the
start where its time of day falls short. That date is the start's plus the truncated whole days
between the two: one million random pairs, a third of them at or beside a whole number of days,
agree (`results/VARKA-671-spans.py`, its output beside it).

**How many changes a batch spans.** A batch of more than eight changes of offset goes to the row
engine until the local-line table of row 693. For a year of rows in Los Angeles, from the same
script:

| operand | changes |
| :--- | ---: |
| `ts` | 2 |
| `ts + INTERVAL '1' MONTH` | 2 |
| `ts + dt`, `dt` within 500 days | 8 |
| `timestampadd(DAY, q, ts)`, `q` within 1000 | 12 |
| `timestampadd(MONTH, q, ts)`, `q` within 1000 | 319 |

The last two are sections of the row's own baseline. They will fuse and then decline each batch,
so they hold no bar before row 693 (section 10, question 2). `ts + dt` is at the last rung.

**The chain cap.** `VarkaEmitBudget.chainDepthCap` lets a tree of the long lane alone be 64 deep
at 256 bits, and a tree that mixes lanes 16. Counted on paper: `ts - ts2` 2, `ts + dt` 12,
`timestampdiff` to a week about 14, all of one lane; `ts + ym` 13, mixed. `timestampdiff` by
months comes to about 24, mixed: over the cap.

**From the library.** Nothing is ported. `vecbricks/vechrono` has no sum of days or months and
no difference on zoned values; its #85 is `plusNanos` at 128 bits alone. Its `toInstantKept` is
the rule `ToInstantKept` already computes.

## 3. The design

### 3.1 The mechanism

No new IR node before part d. `L = ToLocal(ts, zone)`, one object wherever it is read; `kept = L -
ts` wrapping; `D` is a day of microseconds; `+!` is a checked sum. "Raises" below means that the
kernel declines the batch and the row engine raises.

- **`ts - ts2`** is `L(ts) -! L(ts2)`. In a zone of one offset it is `ts -! ts2`: the offset
  cancels.
- **`timestampdiff`** over `d = L(end) -! L(start)`: `MICROSECOND` is `d`; `DAY` and `WEEK` are
  `truncDivLong(d, unit)`. `truncDivLong` throws for `HOUR`, `MINUTE`, `SECOND` and
  `MILLISECOND`, whose odd part leaves the dividend past 2^52. These take the day out first: `q =
  truncDivLong(d, D)`, `r = d - q * D`, and the answer is `q * (D / unit) + ConstDivide(r, unit,
  D)`. Both terms have `d`'s sign, so the sum truncates as Spark does. Spark raises for
  `MICROSECOND` alone past a long and answers the others; the checked difference declines the
  batch and the row engine answers it.
- **`ts + dt`** with a column: `days = truncDivLong(dt, D) * D`, `ToInstantKept(L +! days, kept,
  zone) +! (dt - days)`. A row whose `days` is zero keeps its instant, since the kept offset is
  its own. `ts - dt` arrives as `ts + UnaryMinus(dt)`: `dt` is held above the least long, negated,
  then the same tree. In a zone of one offset both are the `TIMESTAMP_NTZ` sum.
- **`timestampadd` to a week**: up to `HOUR` the `TIMESTAMP_NTZ` tree on the instant. From `DAY`:
  `ToInstantKept(L +! q * unit, kept, zone)`, `q` guarded as `ntzTimestampAdd` guards it.
- **Months**: `day = ntzDay(floorDivLong(L, D))`, `ToInstantKept(AddMonths(day, m) * D +
  microsOfDay(L), kept, zone)`, `m` and its guard from `ntzTimestampAddMonths`. In a zone of one
  offset: `ts + (AddMonths(day, m) - day) * D`.
- **Ranges.** The zone node over a month sum needs the range of its operand, and
  `VarkaOperandRange` has no rule for `AddMonths`, nor sees that `microsOfDay` lies within a day.
  Without the second, a year's batch would be given three years' changes. Part 670b adds that one:
  `x - floorDiv(x, D) * D` is from 0 to `D - 1`, matched by its shape. Part c adds the first: a sum
  of months is monotone in the day and in the months, so its ends are the corners.
- **`timestampdiff` by months**: with `whole = truncDivLong(d, D)`, the moved end `D2 = D1 +
  whole` and `p = (12 * year + month) * 32 + day` of each date, the months are `(p(D2) - p(D1)) /
  32` truncated, a quarter's by 96, a year's by 384. Section 10, question 1 decides how it fits.

### 3.2 What is deliberately unchanged, and what declines by name

| form | the reason |
| :--- | :--- |
| the `try_` forms and `try_add` of a `TIMESTAMP` | null on an error needs a row's own overflow mask through a zone node; the text of `nullOnErrorReason` stays |
| `ts - ts` that gives the legacy `CalendarInterval` | a type no kernel carries, as over a `TIMESTAMP_NTZ` |
| a zone form with a kept offset on an x86 host of two 64-bit lanes | `VarkaZoneCompiler.twoLaneReason` of `KEPT`, until row 689's measurement |
| a unit Spark does not know, a null literal quantity | as over a `TIMESTAMP_NTZ` |

`timestampdiff` of two `TIMESTAMP_NTZ` columns casts both to `TIMESTAMP`; it fuses by
composition, over the cast's own resolution of gaps, and needs a test and no arm.

### 3.3 Registered op counts

By zone nodes, whose lane calls `VarkaZoneLowering.laneCalls` gives at `s` steps: `1 + 2s` for a
`ToLocal` and `4s + 5` for a `ToInstantKept`.

| form | zone nodes | lane calls of them at 2 steps |
| :--- | :--- | ---: |
| `ts - ts2`, `timestampdiff` | 2 `ToLocal` | 10 |
| `ts + dt`, `ts + ym`, `timestampadd` from a day up | 1 `ToLocal`, 1 `ToInstantKept` | 18 |
| `timestampadd` under a day | none | 0 |

## 4. Files, and the parts

`$C` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`.

| part | what | pairs in full | main files | about, lines |
| :--- | :--- | ---: | :--- | ---: |
| a | `ts - ts`, `timestampdiff` to a week | 1 (`ntz_minus_ntz`) | `$C/VarkaZoneCompiler.java`, `$C/VarkaZonedDeclines.java` | 500 |
| b | `ts` and an interval column, `timestampadd` to a week | 1 (`ntz_plus_dt`) | the same, `$C/VarkaTimeCompiler.java` | 600 |
| c | the range rule of `AddMonths`; `ts` and a year-month interval; `timestampadd` by months | 3 (`ntz_plus_ym`, `timestampadd`, `datetime_sub`) | the same, `$C/varka/VarkaOperandRange.java`, `$C/VarkaChronoCompiler.java`, `range_analysis.smt2` | 850 |
| d | `timestampdiff` by months, quarters and years | 1 (`timestampdiff`) | by question 1 | 400 |

Part b also takes "A `TIMESTAMP` plus an interval column ... for now" out of `docs/sql-varka.md`.
`datetime_sub` counts in full only when each of its subtractions does, so it waits for c.

## 5. Tests, and what each is for

The build sheet below names part a's. Each later part has, over the nine zones and years of
`VarkaLocalLineKernels.YEARS`: both signs; rows on both sides of each change and of each change
less the shift; batches of 64 and one batch; both consumers; the rows of section 2 as literals;
and an operand near each end of a long, which must decline.

| test of a later part | the failure only it catches |
| :--- | :--- |
| b: `dt` of -36 hours and of 36 hours beside a change | the days floored, not truncated, so that the rest has the wrong sign |
| b: `dt` the least long, subtracted | a negation that wraps |
| c: the month sum's range in `VarkaOperandRangeSuite`, by enumeration of 64 corners against the scalar | an end that is not a corner, which a held month's end could give |
| c: a year's batch of `ts + INTERVAL '1' MONTH` is answered in the form of two steps | the range of `microsOfDay` left at a year's width |
| d: start 31 January 10:00, end 1 March 09:00, `MONTH` | the moved end date is 28 February, whose packed day is below 31, so 0; a comparison of month starts gives 1 |

The last row is worked by hand from Spark's text and not run: part d's builder confirms it first.

### 5.1 The build sheet of part a

**Branch:** `varka-671a-differences`, from master after 690f merged.

Shell prelude: `export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 SPARK_LOCAL_IP=127.0.0.1`,
`LOCK="${VARKA_HEAVY_LOCK:-$HOME/proj/.varka-locks/heavy.lock}"`; every `build/sbt` under `flock
"$LOCK"`, `dev/varka_regen_generated.sh` with none. `$CJ` is `$C` under `src/test/java`; `$XJ` is
`sql/core/src/test/java/org/apache/spark/sql/execution`; `$M9` is `sql/varka/plans/m9`.

**B0.**

    git branch --list 'varka-671a-differences' | wc -l                      # 0
    grep -c 'toInstantKept(' $C/VarkaZoneCompiler.java                      # at least 2: 690f merged
    grep -n 'private static Optional<VarkaVectorIR> local(' $C/VarkaZoneCompiler.java   # one line
    grep -c 'private static boolean hasOneOffset(' $C/VarkaZoneCompiler.java            # 1
    grep -c 'static VarkaVectorIR truncDivLong(' $C/VarkaNodeCompiler.java              # 1
    grep -n 'SubtractTimestamps\|TimestampDiff' $C/VarkaZonedDeclines.java  # note: the imports, two arms of reason, one of nullOnErrorReason
    grep -n 'ts - ts2\|timestampdiff' $CJ/VarkaZonedDeclinesSuite.java      # note: three lines; the one under nullOnError stays
    grep -n '^ntz_minus_ntz|\|^datetime_sub|\|^timestampdiff|' $M9/census_curated.txt   # three lines, none with ltz fused
    grep -c '@Test' $CJ/VarkaZoneCompilerSuite.java                         # note: n1
    grep -c '@Test' $XJ/VarkaTimestampZoneSuite.java                        # note: n2
    grep -rn 'timestampdiff\|TIMESTAMP minus TIMESTAMP' docs sql/varka/*.md # note: prose that says it declines

**Steps.**

1. `$C/VarkaZoneCompiler.java`, two arms in `arm` before the arm of `TimestampAddInterval`:

       case SubtractTimestamps s when VarkaTypes.isLtz(s.left().dataType())
           && VarkaTypes.isLtz(s.right().dataType()) ->
           () -> s.legacyInterval()
               ? sink.decline("legacy CalendarInterval subtraction of two timestamps", s)
               : localDifference(s, s.timeZoneId(), s.right(), s.left(), inputs, literals, sink);
       case TimestampDiff d -> () -> zonedDifference(d, inputs, literals, sink);

   and two private methods after `plusChecked`. `localDifference(whole, zone, start, end, ...)`
   compiles the end, then the start; where `hasOneOffset(zone)` it answers their checked
   difference, and else the checked difference of `toLocal` of each. An operand that is not on
   the long lane declines with `LANE_REASON` on both paths. `zonedDifference` takes the unit in
   upper case and `localDifference(d, d.timeZoneId(), d.startTimestamp(), d.endTimestamp(), ...)`,
   then the quotient of 3.1. `MONTH`, `QUARTER` and `YEAR` decline with the text
   `VarkaZonedDeclines` gives `timestampdiff` today, which gains `by months`; any other unit with
   "timestampdiff by <unit>, not a unit of a microsecond timestamp". The unit is tested before an
   operand is compiled, so that a decline leaves no literal behind.
2. `$C/VarkaZonedDeclines.java`: the two arms of `reason` go if no form reaches them, else keep
   the months' text alone. `nullOnErrorReason` does not change.
3. `$CJ/VarkaZonedDeclinesSuite.java`: `ts - ts2`, `ts - d` leave the list; `timestampdiff(HOUR,
   ts, ts2)` becomes `timestampdiff(MONTH, ts, ts2)` with the new text.
4. `VarkaFamily.ZONE`'s description and the section "Timestamps in the session time zone" of
   `docs/sql-varka.md`: "The difference of two `TIMESTAMP`s and `timestampdiff` up to a week are
   between the local times, so a day in which the clocks move is one day."
5. Seven coverage rows, family "TIMESTAMP in the session time zone". With the domain of
   `tryDomain` over the `try_subtract` of the same operands: `ltzy - TIMESTAMP '2021-06-01
   00:00:00'` and `ltzy - INTERVAL '1' DAY`, which the stack fuses and no row shows. With
   `dyDayBound`, as `CAST(dy AS TIMESTAMP)`: `ltzy - dy`, and `timestampdiff` of `dy` and `ltzy` by
   `HOUR`, `DAY`, `WEEK` and `MICROSECOND`. `ltzy` and `dy` are always of 2021, so
   `$XJ/VarkaDomains.java` lists all seven in `TOTAL`, with the reasons `INSTANT_OF_2021` and
   `DAY_OF_2021`.
6. The census: `ltz` for `ntz_minus_ntz`; `ltz^` for `datetime_sub` and `timestampdiff`, each
   note saying which part finishes it; `datetime_sub` rests on the row `ltzy - INTERVAL '1' DAY`. Then `python3 dev/varka_census.py`.
7. `VarkaTimestampArithmeticBaselineBenchmark.forms`: `ts@ - ts2@` is `Fusion.WHOLE`; after it
   `timestampdiff(HOUR, ts@, ts2@)` and `timestampdiff(DAY, ts@, ts2@)`, both `WHOLE`, and
   `timestampdiff(MONTH, ts@, ts2@)`, `NONE`. Each adds two sections, so `sectionCount` of
   `VarkaTimestampArithmeticBaselineQueriesSuite.scala` goes from 40 to 46. No form here resolves a local time, so
   `TWO_LANE_REFUSED_DST` does not change; `ts - d` does, and has no section.
8. The tests. Then `dev/varka_regen_generated.sh --all`, and only then the suites that read
   generated files.

**Tests.** `VarkaZoneCompilerSuite`, four:

| test | inputs | expected | the failure only it catches |
| :--- | :--- | :--- | :--- |
| a difference is between two local times | `ts - ts2`, `America/Los_Angeles` | `SUB:FAIL` of `ToLocal(col 0, 0)` and `ToLocal(col 1, 0)`, one zone | the instants' difference |
| in a zone of one offset it is one checked subtraction | the same under `UTC` and `+01:00` | `SUB:FAIL` of the columns, no literal, no zone | two folds that cost and decline at the ends |
| `timestampdiff` by each unit to a week | the eight units | the trees of 3.1 over the first row's difference | start and end exchanged; a `truncDivLong` that throws for `HOUR` |
| what is left declines by name | `MONTH`, `QUARTER`, `YEAR`; `NANOSECOND` built by hand | the two texts, no zone and no literal left | a literal slot left by a refused form |

`VarkaTimestampZoneSuite`, four, over a table `rid INT, ts TIMESTAMP, ts2 TIMESTAMP` with a null
in each column at rows of their own:

| test | inputs | the failure only it catches |
| :--- | :--- | :--- |
| the differences equal the row engine across every change | each of `WINDOWS`; `ts2` the instants of the window in another order; `ts - ts2`, `ts2 - ts` and `timestampdiff` by each unit; batches of 64 and one batch | a quotient floored, on the negative half |
| the clocks' rows hold | `America/Los_Angeles`: 1615719600 less 1615712400 seconds is 10800000000; 1636279200 less 1636272000 is 3600000000; both exchanged, negated; `timestampdiff(DAY)` of 1615665600 to 1615748400 is 1, exchanged -1 | the instants' difference, on rows chosen for it |
| a difference past a long declines, and the row engine raises it or answers it | the least and the greatest long under `UTC`; `ts - ts2` raises, `timestampdiff(HOUR)` answers | a difference that wraps |
| a date on either side is its midnight in the zone | `ts - d`, `d - ts`, `timestampdiff(DAY, d, ts)` over `America/Havana` and `Pacific/Apia` | a date read as UTC |

**Commands.**

    flock "$LOCK" build/sbt 'catalyst/testOnly *VarkaZoneCompilerSuite *VarkaZonedDeclinesSuite'
    flock "$LOCK" build/sbt -Phive 'sql/testOnly *VarkaTimestampZoneSuite *VarkaTimestampArithmeticBaselineQueriesSuite'
    dev/varka_regen_generated.sh --all
    flock "$LOCK" build/sbt 'catalyst/testOnly *VarkaCoverageSuite'
    flock "$LOCK" build/sbt -Phive 'sql/testOnly *VarkaCoverageHarnessSuite *VarkaCoverageDifferentialSuite'
    python3 dev/varka_census.py --check

Expected: `n1 + 4` and `n2 + 4` declarations, all green. Beside the steps' files `git status`
shows `sql/varka/coverage.json`, `emitted_bytes.json`, `width_audit.json`, `$M9/census.tsv`,
`docs/sql-varka.md` and, if a form left it, `m8/results/VARKA-612-refused.txt`.

**Planted faults,** each on a copy of the tree:

| fault | the test that must fail |
| :--- | :--- |
| `localDifference` takes the operands and not their local times | the first test of each suite; the clocks' rows |
| the operands exchanged | the clocks' rows |
| `truncDivLong` replaced by `floorDivLong` for `DAY` | the differences across every change, `ts2 - ts` |
| the subtraction wraps | the difference past a long |

**Done when** the census claims `ntz_minus_ntz` in full and the two others in part, every form
equals Spark on every window in both signs, and the four faults fail as named.
**Not here:** months; an interval column; `timestampadd`; the chain cap.

## 6. The measurement

`VarkaTimestampArithmeticBaselineBenchmark` on an EPYC 7763 at 256 and 128 bits, with and without
the parts. No results file of this class is committed yet, so its run on master comes first. G7's
bar for a year in no order under `America/Los_Angeles`: 5 times the row path where the kernel
reads the zone, 2 times where it does not; no section slower at either width.

### 6.1 Predictions, registered before the run

1. `ts - ts2` passes 5 times: two conversions and one subtraction against two `ZonedDateTime`
   objects a row.
2. `timestampadd(HOUR, q, ts)` passes 2 times: it reads no zone.
3. `ts + dt` is the slowest that serves its batches, at eight steps a conversion. If it is under
   5 times, row 693's table is the remedy and the section is said to miss.
4. `timestampadd(DAY, q, ts)` and `timestampadd(MONTH, q, ts)` show the row path's time, since
   each batch declines. If either is over 5 percent slower than the row path, the cost of the
   refused batch is a finding of its own.

### 6.2 The chain cap of a tree that mixes lanes: the measurement and its predictions

For section 10, question 1, and the same question of `VARKA-670.md`. No row of this milestone owns
the cap, so its measurement is recorded here. Written on 30 December 2026, before any run and
before the benchmark was compiled: it was written on a machine where no Java runs.

`VarkaChainDepthBenchmark` gains two sections after its two of one lane each, "chain depth past the
cap: INT and BIGINT lanes, months between two timestamps" and "chain depth past the cap: INT and
BIGINT lanes, month buckets". Each has rungs of 16, 24 and 32 levels under `maxChainDepth=32`,
beside Spark's row path, which is what the default cap of 16 leaves the two deeper ones to. All are
over `TIMESTAMP_NTZ`, which compiles today; a zone node would add its own cost and is not priced.

| depth | months between two timestamps | month buckets |
| ---: | :--- | :--- |
| 16 | the packed months of two dates, subtracted | `time_bucket` by a month |
| 24 | the day number of the last day of the month of `y + INTERVAL '1' MONTH`, less that of `x` | the day number of that bucket |
| 32 | the packed months of `x` moved by the whole days to `y`, less those of `x`: 3.1's tree | `time_bucket` by a quarter of `x + INTERVAL '1' MONTH` |

Counted on paper the shapes are 14, 22, 28 and 15, 22, 30 levels high. The benchmark reads the
height from the compiled tree, adds single-level steps up to the label, and notes both. A step
added to a bucket is a checked sum of longs, the only one a `TIMESTAMP_NTZ` takes, but at 24, whose
value is a `BIGINT`. `vecbricks/vechrono` measures no chain by depth, so nothing was taken from it.

The runs: first one with no `expected-cpu`, since nothing has executed the new rungs; it is also a
512-bit reading if it lands on a CPU with AVX-512. Then an EPYC 7763 at 256 bits and under
`-XX:MaxVectorSize=16`, and an EPYC 9V74 at its own width, mostly 512 bits (`HARDWARE.md`), and
under `-XX:MaxVectorSize=32`. The kernels are emitted at the level a session on that CPU resolves,
which decides how a long is divided by a day. No batch holds a null.

**Predictions.**

1. Every rung fuses under a cap of 32, every dense loop is C2 code, and no method passes 5000
   bytes of the 8000 limit.
2. At 256 bits the fused arm is at least 5 times faster than the row path at every rung.
3. At 256 bits the ratio at 32 is at least two thirds of the ratio at 16 in both sections: the
   calendar work that grows with the depth is dear on both arms.
4. At 512 bits every ratio is at least that of the same CPU at 256 bits.
5. 128 bits is the width that may lose. `ntz + INTERVAL '1' MONTH`, a mixed tree of about 12, is
   1.4 times faster than the row path there and 1.1 with nulls, against 4.2 at 256 bits
   (`VarkaTimestampNtzArithmeticBaselineBenchmark`, EPYC 7763). A long divided by a day runs
   through Java's fallback there. Every rung is expected between 1 and 3 times faster, but the 32
   between two timestamps within a third of even, either way: it holds three such divisions, and a
   checked difference, a guard and a checked sum of longs, each a 64-bit mask. The sums that fill
   the buckets up are such masks too, one at 16 and two at 32: a loss there is read against that.
6. Spark's one call of `timestampdiff(MONTH)` is at least twice as fast as its row path over the
   tree. The fused arm is still at least 3 times faster than the call at 256 bits, and loses to
   it at 128.

**The rule.** A width supports a cap of 32 where the fused arm is faster than Spark's row path at
24 and at 32 in both sections. A ratio under 1.3 is run again and read by its minimums first. A
ratio under 1.5 does not pass a width alone: nulls took 1.4 to 1.1 above, so such a width is first
measured with one row in ten null, which these sections do not do. If every width passes, the cap
of a mixed tree becomes 32. If 128 bits alone fails, the cap can still rise where the long vector
is 256 bits or wider, as the long lane's does; the owner's words were "if no width loses", so that
is asked, not assumed. A width that loses at 16 too loses for a reason other than depth. What a win
of the call in prediction 6 means is section 10, question 3.

## 7. Risks

1. An operand's range wider than its values makes a batch decline that need not. It costs speed,
   never an answer; the tests assert `ANSWERED` where section 2's counts allow it.
2. `timestampdiff`'s arm takes any `TimestampDiff`. Spark builds it over `TIMESTAMP` alone.
3. The depths of section 2 are counted by hand. Each part's builder prints them with
   `dev/varka_emit.sh` before writing the arm.

## 8. Sequencing

a, b, c, d, one after the other: they edit the same methods. a can be built beside every part of
row 668 and beside 670a. c and 670b both edit `VarkaOperandRange` and its proofs, so one waits for
the other; 670b first, since c uses its rule for `microsOfDay`. The table of all
three rows' parts is in `VARKA-668.md`, section 8.

## 9. Outcome

**Part a is built** on the branch `varka-671a-differences`, by the build sheet with one change. On
master since 31 December 2026 (#2597).

*The depth of an hour's count over a date.* The depths of section 2 leave out the operands. A
`DATE` operand adds four nodes, the cast to `TIMESTAMP`, and makes the tree one of two lanes, whose
cap is 16. Counted by hand, `timestampdiff` by `DAY` or `WEEK` is 10 deep over two `TIMESTAMP`
columns and 14 with a date, and by `HOUR` down to `MILLISECOND` 14 and 18. So
`timestampdiff(HOUR, dy, ltzy)`, a coverage row of the sheet, declines by its depth. The row is
`timestampdiff(HOUR, TIMESTAMP '2021-06-01 00:00:00', ltzy)` in its place. The date form fuses if
the measurement of question 1 raises the cap. A floor by the day in place of the truncation, with
the sign's correction added to the rest as `halfUpDivLong` does, would be two nodes shallower and
fit 16 too, alone in its projection.

*The census marks wait.* `varka_census.py` refuses a mark that no row of `coverage.json` shows, and
that file is a GitHub run's to write, so the three marks of step 6 follow it.

*Three suites the sheet does not name.* `VarkaTimestampConformanceSuite` reads the census entry
`ntz_minus_ntz`: its pair `x - y` and its new overflow form fail as drift until the marks land.
`VarkaTimestampNtzArithmeticSuite` held `ltz - ltz` to a decline, and no longer does.
`VarkaDivisorProofSuite` asks for a proof of each long divisor: a week's odd part, 73,828,125, is a
new one in `VarkaProofFiles`, so `proofs/long_divide.smt2` is rendered again. The suite reads the
rows of the committed `coverage.json`, so it calls that divisor unused until the file holds
`timestampdiff(WEEK, dy, ltzy)`.

*A literal the optimizer has not folded.* The coverage suite compiles without the optimizer, where
`ltzy - INTERVAL '1' DAY` is a sum with `UnaryMinus` over the literal. `VarkaZoneCompiler` folds
that itself, under the interval family's switch, and declines the least interval, for which Spark
raises.

*Against vechrono.* Nothing is taken. Its main sources have no `until` and no difference.
`ToLocal` is the conversion Varka's node of that name has already. `TruncatedTo` and `EpochUnits`
divide a long by a unit in one step. `TruncatedTo.wholeUnits` shifts the power of two out first, as
`floorDivLong` does, and holds for hours because it counts seconds, below 2^51 once shifted; in
microseconds an hour leaves the dividend past 2^52. `EpochUnits.floorDivide` cuts any long into two
halves and corrects by the rests, for 1,000 and 1,000,000 alone. It would replace the two divisions
of a `MILLISECOND` or `SECOND` by one, on products of 32-bit halves that Varka has no node for.

**Part b is built** on the branch `varka-671b-interval-column`, by section 3.1 with one change. On
master since 31 December 2026 (#2597).

*The negation.* `ts - dt` arrives as a sum with `UnaryMinus(dt)`, which the interval family
compiles by its own checked negation. It declines the least interval as the plan's guard would, is
one node shallower, and leaves one place where an interval is negated. So `ts - dt` is of two
families and goes to the row engine when `interval` is off.

*The depths, counted by hand* and held by `VarkaZoneCompilerSuite`: `ts + dt` is 12 deep, `ts - dt`
13, `timestampadd(DAY, i, ts)` 5. All fit the cap of 16.

*What waits for the cap.* `hour(ts + dt)` is about 22 deep and `CAST(ts + dt AS DATE)` about 19, in
a kernel of ints and longs, so both decline in a zone whose offset changes, until the measurement of
question 1 raises the cap. A field over `timestampadd(DAY, q, ts)` is about 15 and fuses. At a cap
of 32 a field of `ts + dt` has a second limit: the range rules do not see that `dt - days` is
shorter than a day, so they take the instant's range as twice as wide as the interval's makes it.

*What declines besides.* A choice with a literal arm in the interval, `ts + CASE WHEN b THEN
INTERVAL '1' DAY ELSE dt END`, has a literal among the values a range is read from, and declines by
the reason a choice of timestamps does. `ts + i * INTERVAL '1' DAY` declines on the product, which
is row 104's. `timestampadd` by months keeps part c's reason.

*The benchmark.* `ts + dt` and `timestampadd(HOUR, q, ts)` are fused sections. `timestampadd(DAY, q,
ts)`, with `q` within 1000, is a fused section whose batches all decline, for row 693, and
`timestampadd(DAY, k, ts)`, with `k` within 12, is the one a kernel serves. The class has 48
sections in place of 46.

*The option matrix.* With `checkIntOverflow=false` two tests fail by design and have their skips:
`timestampadd(HOUR, i, ts)`, as its `TIMESTAMP_NTZ` twin, and the zone suite's sums past a long. Any
other skip the new coverage rows need, as under `zoneForm=ONE`, follows the first matrix run.

*Suites the plan does not name.* `VarkaZonedDeclinesSuite`, `VarkaTimestampNtzArithmeticSuite` and
`VarkaExpressionCompilerSuite` held these forms to a decline, and no longer do. The census marks of
`ntz_plus_dt`, `timestampadd` and `datetime_sub` wait for `coverage.json`, as part a's did.

*Against vechrono.* Nothing is taken. Its `PlusNanos` adds a duration of seconds and nanoseconds in
two words, with one carry by the sign; a timestamp here is one word of microseconds, and the checked
sum is the whole of that step. `VChrono.toInstantKept` is the rule `ToInstantKept` has already.

**Part c is built** on the branch `varka-671c-month-interval`, by section 3.1. On master
since 31 December 2026 (#2597).

*The range rule's proof.* `AddMonths` has its rule in `VarkaOperandRange`: the ends are the least day
moved by the least count and the greatest by the greatest. Section 4 names `range_analysis.smt2`.
The proof is tests of `VarkaOperandRangeSuite` in its place, as `TruncDate`'s is: every day of
two 400-year cycles under fourteen counts, and the least and greatest of all sums of whole ranges
about the ends of months. `VarkaRangeProofsSuite` lists them.

*What the rule fuses besides.* A zone node over a date moved by months had no range, and declined.
`CAST(add_months(d, n) AS TIMESTAMP)` and `CAST(ntz + ym AS TIMESTAMP)` now fuse in a zone whose
offset changes. The second adds `(moved - day) * D`, whose two days move together, so interval
arithmetic would give its sum about three times the range of the values, and decline batches of a
year and a half with every output beside it. A second rule reads that difference: `n` months are `n`
times 146097 / 4800 days, less and plus under 4.4 for every day and count of the calendar's cycle.

*The depths, counted by hand* and held by `VarkaZoneCompilerSuite`: 13 where the offset changes, 12
under UTC and 14 under another fixed offset, for a literal and a column alike. The cap is 16.

*What waits for the cap of 32.* In a zone whose offset changes:

- `hour(ts + ym)` and the other times of day, about 23 deep;
- `CAST(ts + ym AS DATE)`, about 20, and the calendar fields over it;
- `ts + ym` and `timestampadd(MONTH, q, ts)` over a `DATE`, 17, and 19 under a fixed offset other
  than UTC's.

The first two are over 16 in every zone, under UTC too, as their `TIMESTAMP_NTZ` twins are. Under UTC
a `DATE` start is 15 deep and fuses.

*What declines besides.* A count that is computed and is no int arithmetic, such as
`ts + make_ym_interval(y, m)` or `timestampadd(MONTH, year(d), ts)`, as over a `TIMESTAMP_NTZ`. A
column with counts far apart spans more than eight changes, so its batch goes to the row engine, for
row 693.

*The coverage rows.* `i` and `ym` hold their types' extremes, and no batch of theirs is served where
the offset changes. The rows with a count that differs take it from `hour(t) - 12`, a year either
way.

*The benchmark.* `ts + INTERVAL '1' MONTH` is a fused section. `timestampadd(MONTH, q, ts)` is one
whose batches all decline, and `timestampadd(MONTH, k, ts)` is the one a kernel serves. The class has
50 sections in place of 48.

*The option matrix.* No skip is added. The tree of months has no checked sum, and the one test whose
row overflows, the least `ym` subtracted, declines by the count's guard with `checkIntOverflow=false`
too. Under `zoneForm=ONE` the skips hold one row of each family, which part c does not change.

*The census marks* of `ntz_plus_ym`, `timestampadd` and `datetime_sub`, each in full, wait for
`coverage.json`, as the parts before did.

*Against vechrono.* Nothing is taken: its main sources move no value by months.

**Part d is built** on the branch `varka-671d-months-between`, for every kind of zone, within the cap
of 16. On master since 31 December 2026 (#2597).

*The depth.* Section 2 counts about 24 for the tree of 3.1. Two changes, neither of which changes a
value, bring it down.

- The whole days of the difference take three nodes less. `truncDivLong` biases by a day less one and
  then divides rounding down, whose second correction is for negative values. `wholeDaysOf` biases by
  `2^13 - 1`, so that the shift rounds toward zero, and divides once by the odd part. z3 and cvc5
  prove both steps and the bound, and `VarkaProofFiles` renders them into `long_divide.smt2`.
- The packed dates are not built and then subtracted. The two large terms of the end's date, which are
  the last to be known, are added to each other, everything else is summed beside them, and the two
  sums meet in one node.

Counted by hand, and held by `VarkaZoneCompilerSuite`, with a column on either side:

| node | the offset changes | another fixed offset | UTC |
| :--- | ---: | ---: | ---: |
| the difference | 2 | 1 | 1 |
| its whole days, narrowed | 8 | 7 | 7 |
| the start's date | 7 | 8 | 6 |
| the end's date, guarded | 10 | 10 | 9 |
| its fields | 11 | 11 | 10 |
| the two sums | 13 | 13 | 12 |
| their sum, over 32, 96 or 384 | 15 | 15 | 14 |
| widened to a `BIGINT` | **16** | **16** | **15** |

*What waits for the cap of 32.* The tree is at the cap, so one node more declines it by "exceeds the
emitter's fused budget":

- `timestampdiff(MONTH, a, b) > 3` in a filter, a `CASE` or a `coalesce` over it, and any arithmetic
  on it: 17, but 16 under UTC, where one such node fuses;
- a `TIMESTAMP_NTZ` on either side: 17 where the offset changes. Under UTC the cast is no node;
- a `DATE` on either side, so `timestampdiff(MONTH, d1, d2)` too: 18 under UTC, more elsewhere;
- a computed timestamp, such as `ts + INTERVAL '1' HOUR`: 17.

The coverage rows have the comparison, the `CASE` and the `coalesce` on the harness's declined lists.
With `maxChainDepth=32` the comparison fuses and the list's entry is stale, so the three rows have a
skip there. So does `VarkaGoldenCorpusSuite`, whose file has the plans of the default cap: a year or
a quarter over two dates fuses at 32, and so does part a's second or minute over a date, which had no
skip. All of it goes when the cap is raised.

*The first row of section 5's table for d* is confirmed: from 31 January 10:00 to 1 March 09:00 there
are 28 whole days, which end on 28 February, so no month.

*The guards.* Both dates are held to the calendar's range. The second is the day the whole days end
on and not the end's own date, which can be one day outside and still served. The difference is
checked, as in part a, so one past a long declines, and Spark answers it.

*The benchmark.* `timestampdiff(MONTH, ts, ts2)` is a fused section; it was a `NONE` one. The census
marks `timestampdiff` in full.

*For later parts and rows.* `truncDivLong` by a day in part b's `ts + dt` could be `wholeDaysOf`, 9
deep in place of 12, and `CAST(ts + dt AS DATE)` 16 in place of 19: part e. `months_between` of row
670 needs the same two dates.

*Against vechrono.* Nothing is taken: its main sources have no difference in months.

**Part e is built** on the branch `varka-671e-shorter-days`: part d's division in every form of parts
a and b that counts whole days. It is not in section 4. On master since 31 December 2026 (#2597).

*What changes.* `wholeDaysOf` is now `wholeUnitsOf`, for a day or a week. It replaces `truncDivLong`
in `ts + dt`, `ts - dt` and `timestampdiff` by every unit from a millisecond to a week. The quotient
is the same for every long. `long_divide.smt2` gains two sections, for a day and for a week, each with
four checks: the small bias leaves a long, the shift and the division are Java's quotient, the
dividend is under the bound, and without the bias they are not the quotient. z3 and cvc5 prove both.
It divides by the same two odd parts, under a bound that is no wider.

*A range rule with it.* `CAST(ts + dt AS DATE)` reads the zone over the sum, so its batch needs the
sum's range. The rest of the interval, `dt - days`, had one twice as wide as the interval's. A
year of rows with intervals within 300 days would be declined, with every output beside it. `VarkaOperandRange`
now knows that remainder by its shape: it has the interval's sign and is under a day.

*The depths,* counted by hand and held by `depthsAboutTheCap` in `VarkaZoneCompilerSuite`, in a zone
whose offset changes. The cap is 16.

| form | before | now | |
| :--- | ---: | ---: | :--- |
| `ts + dt`, `ts - dt` | 12, 13 | 9, 10 | fused before |
| `timestampdiff(DAY, ts, ts2)`, `WEEK` | 10 | 7 | fused before |
| `timestampdiff(HOUR, ts, ts2)` to `MILLISECOND` | 14 | 11 | fused before |
| `timestampdiff(HOUR, d, ts)` to `MILLISECOND` | 18 | 15 | **fuses now** |
| `CAST(ts + dt AS DATE)` | 19 | 16 | **fuses now**, alone |
| `CAST(ts - dt AS DATE)` | 20 | 17 | waits |
| `year(ts + dt)` and the other calendar fields | 21 | 18 | waits |
| `hour(ts + dt)` | 22 | 19 | waits |
| `minute(ts + dt)`, `second` | 25 | 22 | waits |

*The forms that wait and are not changed,* since they divide rounding down (`floorDivLong`) and not
toward zero:

| form | depth |
| :--- | ---: |
| `ts + ym`, `timestampadd(MONTH, q, ts)` over a `DATE` | 17 |
| `CAST(ts + ym AS DATE)`; its calendar fields; `hour`; `minute` | 20; 22; 23; 26 |
| `timestampdiff(MONTH, a, b)` in a comparison, a `CASE` or arithmetic | 17 |
| `timestampdiff(MONTH, ...)` over a `DATE` | 20 |
| `date_trunc` of a `DATE` to `MINUTE` and `HOUR`; `MONTH` to `YEAR`; `WEEK` | 17; 18; 19 |
| `CAST(date_trunc('DAY', ts) AS DATE)`; `hour` of it | 17; 20 |
| `minute` of a made timestamp | 18 |
| `months_between` | about 26 |

*The order of the sums* brings one of these under the cap: `date_trunc` of a `DATE` to `HOUR` or
`MINUTE` is 16 as `(x - r) + q * unit` in place of `x - (r - q * unit)`. It is not built. The answer
is the date's own midnight, and `x - r` leaves a long for the first instants of a long, whose batch
the present form serves. The other chains have no two terms to exchange.

*One node more is in the floor division,* and is not taken here. `floorDivLong` reads the sign from the
shifted value, `(x >> 13) >> 63`, which is `x >> 63`: read from `x` it is one node shallower for the
same instructions. `ts + ym` over a `DATE` would be 16 and fuse, and so would `CAST(ts - dt AS DATE)`
at 16 and `CAST(date_trunc('DAY', ts) AS DATE)` at 15. But the method is in every kernel that takes
the date or the time of day of a `TIMESTAMP_NTZ`, so it is a change of its own, with those kernels'
measurements.

*Not touched either.* `extract(DAY FROM dt)` and the other interval forms keep `truncDivLong`: they
hold no `TIMESTAMP`. `time_bucket`, `date_trunc` and the fractional second hold no truncating division
by a day.

*The coverage rows.* `timestampdiff(HOUR, dy, ltzy)`, which part a had to leave out, is one now.
`CAST(ts + dt AS DATE)` has none: the table's only interval column holds the extremes, which no batch
where the offset changes serves, and a computed interval is one node deeper. `VarkaTimestampZoneSuite`
holds it.

*Against vechrono.* As in part a: its `TruncatedTo.wholeUnits` shifts and then divides, rounding down.

**Part f is built** on the branch `varka-671f-cap-32`: the chain cap of question 1. It is not in
section 4. On master since 31 December 2026 (#2597).

*The rule.* `VarkaEmitBudget.capOf` gives 32 (`INT_LONG_MAX_CHAIN_DEPTH`) to a tree that holds the
int and the long lane and no other, where the long vector has 256 bits or more
(`LONG_LANE_DEEP_MIN_BITS`, or the driver's width that a session carries), and 16 below. A tree with
a third lane, a `DOUBLE` or a narrow one, keeps 16 everywhere, since nothing measured one.
(Row 670's part e, 2 January 2027: 32 from 256 bits up for one with a `DOUBLE` beside both, by runs
53090884236 and 53206074306.)

*The measurement.* `VarkaChainDepthBenchmark` with the two mixed sections of the branch
`varka-671-chain-bench`, 30 December 2026, one run a line, nanoseconds a row, fused against Spark's
row path, no nulls:

| CPU, bits | months, 16 | 24 | 32 | buckets, 16 | 24 | 32 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| EPYC 9V74, 512 | 3.8 / 83.5 | 10.6 / 133.2 | 5.1 / 192.5 | 6.7 / 110.6 | 7.1 / 92.6 | 14.5 / 210.0 |
| EPYC 9V74, 256 | 5.3 / 84.3 | 16.3 / 133.2 | 7.5 / 191.0 | 10.2 / 109.7 | 10.3 / 92.3 | 22.8 / 211.0 |
| EPYC 7763, 256 | 12.5 / 93.5 | 28.1 / 155.2 | 16.5 / 234.1 | 15.1 / 136.4 | 17.0 / 111.6 | 33.5 / 263.6 |
| Xeon 6975P-C, 128 | 27.7 / 67.1 | 59.2 / 110.7 | 66.7 / 157.6 | 57.2 / 97.9 | 49.1 / 81.5 | 108.1 / 179.7 |

At 256 and 512 bits every rung is 5.5 times faster or more, the least of them the 24 of the EPYC
7763. Spark's one call of `timestampdiff(MONTH)` takes 91.3 there, 74.8 and 77.0 on the 9V74, and
63.1 at 128 bits on the Xeon, where it beats the fused 66.7. The row path loses at 128 bits too, by
1.7 to 2.4 times, but on a CPU that has the AVX-512 instructions. 128 bits keeps 16 by the owner's
word of 30 December.

A second run on the EPYC 9V74 at 512 bits, 53206074306 of 1 January 2027, repeats its line: 3.9, 10.7
and 5.2 for the months and 6.7, 7.1 and 14.5 for the buckets, 12 to 37 times faster than the row path.
Its file replaces that of run 52703682894, which the table quotes. It has the tree of the long lane
alone past 32 too: 4.2 at 48 levels and 6.3 at 64, where the row path takes 26.3 and 41.8, so row
697's cap of 64 holds at 512 bits.

*What fuses now* from 256 bits up, with its depth in a zone whose offset changes. At two lanes each
still declines, by the reason of a kept offset on an x86 host where the form has one, and else by
"exceeds the emitter's fused budget".

| form | depth |
| :--- | ---: |
| `CAST(ts - dt AS DATE)`; `year(ts + dt)` and the other calendar fields; `hour`; `minute`, `second` | 17; 18; 19; 22 |
| `CAST(ts + ym AS DATE)`; its calendar fields; `hour`; `minute`, `second` | 20; 22; 23; 26 |
| `ts + ym`, `timestampadd(MONTH, q, ts)` over a `DATE` | 17, and 19 under a fixed offset |
| `timestampdiff(MONTH, a, b)` in a comparison, a `CASE`, a `coalesce` or arithmetic | 17 and up |
| `timestampdiff(MONTH, ...)` over a `TIMESTAMP_NTZ`; over a `DATE` | 17; 20 |
| `date_trunc` of a `DATE` to `MINUTE` and `HOUR`; `MONTH` to `YEAR`; `WEEK` | 17; 18; 19 |
| `CAST(date_trunc('DAY', ts) AS DATE)`; `hour` of it; the date of a cut to `MONTH` | 17; 20; 21 |
| `minute`, `second` of a made timestamp | 18 |
| a bucket of a `DATE` by whole days from an origin of its own; the date of a bucket | 18; 19 or 21 |
| `time_bucket` of a `TIMESTAMP_NTZ` by more than a month (`VARKA-664.md`) | 18 or 19 |

The fields and the date of `ntz + ym` fuse with them, as every tree of the two lanes to 32 does.

*What still waits.*

- **`months_between`** (row 670, part d). The cap does not free it. Its answer is a `DOUBLE`, so its
  tree holds three lanes and keeps 16, and the lowering is not written: the seconds since each day
  began, the sum in doubles and the rounding.
- **`time_bucket` of a `TIMESTAMP` by a year-month width** (row 668): the search in calendar months
  over a zone has no lowering. It declines by name, as before.
- **Deeper trees,** such as `minute((ts + dt) + ym)`, 35.
- **The choices of a narrow or `INT` column beside `DECIMAL(38, 37)` and `(38, 38)`**
  (`VarkaDecimalRescaleSweepSuite`). The cut of such a decimal is over 32 in a tree of longs alone,
  as the skips of `maxChainDepth=32` show, so the ten forms are expected to stay.

*The budgets a deeper tree meets next.*

| budget | limit | at depth 32 |
| :--- | ---: | :--- |
| `HUGE_METHOD_LIMIT`, `methodByteBudget` | 8000 bytes | the largest method measured is 4228, the masked epilogue of the month buckets on the EPYC 7763; 4089 on the 9V74 |
| a method's code in a class file | 65535 bytes | the same; the epilogue is a method of its own for each group |
| `MAX_FUSED_NODES`, with `methodByteBudget=0` alone | 64 nodes | 49 without leaves, the months between two timestamps |

The shapes measured are of `TIMESTAMP_NTZ`. A zone node at eight steps adds 17 or 37 lane calls and
was not measured in such a tree. A method past the byte budget is declined at plan time with its
size, so the risk is a form left to the row engine, not one that runs interpreted.

*The tests.* `depthsAboutTheCap` holds each depth to the default caps of 128, 256 and 512 bits, and
its kin the same. `deepTreesAcrossTheChanges` of `VarkaTimestampZoneSuite` runs the forms over every
zone and year, under a plan of a 256-bit driver whatever the host. A case of
`VarkaDifferentialHarnessSuite` has a driver and an executor of different widths.

*The option matrix.* Four skips of `maxChainDepth=32` go: the default admits what it admitted. The
same rows, three new coverage rows and the golden corpus are skipped at 128 bits, under
`chainCapLongBits=128`, `isa=w128` and `isa=arm`. A skip the new rows need under `cse=false` follows
the first matrix run.

**G7's reading, 1 January 2027.** Batch 6's head `4e2032e1326` on an EPYC 7763: run 53084777882 at 256
bits and 53084804809 at 128. The files are
`VarkaTimestampArithmeticBaselineBenchmark-jdk25-runner-epyc7763-kernels-results.txt` and its
`-kernels-128bit-` companion; the same names without `-kernels` are the times before, on the head of
#2371. `results/VARKA-668-sections.txt` has every section.

- **At 256 bits the bar is met** by every section but two: under `America/Los_Angeles` the `TIMESTAMP`
  sections run at 7.1x to 45.0x the row path, and under UTC and `+01:00` at 8.6x to 9.6x.
- **The two that miss** are `timestampadd(MONTH, q, ts)`, with and without nulls. Its sums pass 2100,
  where a zone's table ends, so the row path answers every batch. With `k` in place of `q` a kernel
  answers, at 8.3x and 8.1x.
- **At 128 bits one section reads slower,** on one run: `timestampdiff(MONTH, ts, ts2)` with one row in
  ten null. Its kernel compares and blends on the long lane, which C2 compiles at no two lanes of x86.
  With no nulls it wins. Twenty sections are the row path's by name there.

Predictions of 6.1: 1, yes. 2, yes. 3, no: `ts + dt` serves its batches at 17.2x and 16.6x, and
the sums and counts by months are slower. 4: the day's sums no longer decline and run at 24.7x and
20.7x; the month's do, and are not slower than the row path, so the refused batch costs nothing seen.

*The data of the sum that missed, 1 January 2027.* Built on `varka-670e-small-debts`. The section is
`timestampadd(MONTH, m, ts)`, with `m` a column of its own within 600 months, so a year of instants
in 2024 lands between 1974 and 2074, inside the zone's table. The batches then span about two hundred
changes of offset, and the section is checked as the sum of `q` days is: on the kernel that reads the
table where the host has a gather, on the row path elsewhere. `q` stays within 1000 for the hours and
the days, whose sections keep their data. The `TIMESTAMP_NTZ` twin takes `m` too, since its difference
from the form is the zone's price. Sums past 2100 have no section
now; what the files above say of them, that a refused batch costs nothing seen, stands.

Owed: a run at each width of `VarkaTimestampArithmeticBaselineBenchmark` with that section. The one
at 128 bits is also the second reading of `timestampdiff(MONTH)` with nulls.

## 10. Questions for the owner or the lead

1. **The chain cap for trees that mix lanes.** `timestampdiff` by months (about 24 deep) and
   `months_between` of row 670 (about 26) are over the cap of 16. (a) Measure a chain of int and
   long nodes in `VarkaChainDepthBenchmark` at 16, 24 and 32, and raise the cap to 32 if no width
   loses; the option matrix already runs `maxChainDepth=32`. (b) A new int node
   `MonthsUntil(start, end, divisor)` for `timestampdiff` alone, about 14 deep. Recommended and
   the default: (a), since it serves both forms and `hour(ts + ym)` with no new node. If it loses,
   (b), and `months_between` keeps a reason. **The owner chose (a) on 29 December 2026,** and on 30
   December that the cap may rise from 256 bits up alone. Part f of section 9 is that.
2. **The two baseline sections that must wait.** `q` within 1000 days or months spans more changes
   than eight. (a) Keep them, marked as waiting for row 693, and add
   `timestampadd(DAY, k#, ts@)` and `timestampadd(MONTH, k#, ts@)` with `k` within 12. (b) Hold
   parts b and c for row 693. Recommended and the default: (a).
3. **A width where Spark's one call of `timestampdiff(MONTH)` beats the fused tree.** The row path
   over the same tree is the fair measure of depth, but the call is what a query runs today (6.2).
   (a) The cap follows the row path, and part d declines `timestampdiff` by months at that width by
   a reason of its own. (b) Such a width counts as a loss, and the cap stays at 16 there. Recommended
   and the default: (a), since `months_between` and the wider month buckets need the cap too.
