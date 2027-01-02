# VARKA-670: the zone functions of a TIMESTAMP

## 1. Where this came from

Row 670 of `PLAN.md`, by the owner's decisions 1 and 8, and goal G1: 57 of the 76 entries that
take a `TIMESTAMP` fused. The census of the zone stack (rows 682 to 690) counts 27, and gives four
of the others to this row: `from_utc_timestamp`, `to_utc_timestamp`, `date_trunc` and
`months_between`. The row also owns `convert_timezone`, which counts for `TIMESTAMP_NTZ`, and
`make_timestamp` with its forms, whose result alone is a `TIMESTAMP`, so that they add nothing to
the 76. The stack fuses none of them.

## 2. The admission check, done

**What Spark computes,** from `DateTimeUtils`. The three rules of a local time are the stack's:
`EARLIER` takes a skipped time later by the gap's length and the first of two; `GAP_END` takes a
skipped time to the end of the gap; *kept* takes the offset a value had where it is valid, else
`EARLIER`.

| entry | Spark's method | what it is |
| :--- | :--- | :--- |
| `from_utc_timestamp(ts, z)` | `fromUTCTime` | the local time of `ts` in `z`, as an instant. No session zone |
| `to_utc_timestamp(ts, z)` | `toUTCTime` | `ts` read as a local time in `z`, by `EARLIER`. No session zone |
| `convert_timezone(s, g, ntz)` | `convertTimestampNtzToAnotherTz` | the instant of `ntz` in `s`, by `EARLIER`, then its local time in `g` |
| `date_trunc` to `MICROSECOND`, `MILLISECOND`, `SECOND` | `truncTimestamp` | the instant alone |
| `date_trunc` to `MINUTE`, `HOUR`, `DAY` | the same | the local time cut down, resolved by the kept offset |
| `date_trunc` to `WEEK`, `MONTH`, `QUARTER`, `YEAR` | the same | the day's midnight, by the kept offset where that is valid, else `GAP_END` |
| `months_between(a, b, r)` | `monthsBetween` | whole months where the days of the month agree or both are its last; else with a 31-day fraction from the seconds since each day began |
| `make_timestamp(date, time[, z])` | `makeTimestamp` | the local time in `z` or the session zone, by `EARLIER` |

**The trees of `date_trunc`.** With `L` the local time, `T` the local time cut down and `o = L -
ts` the row's own offset:

- to a day: `ToInstantKept(T, o)`;
- above a day: `ToInstantKept(ToLocal(ToInstant(T, GAP_END)), o)`.

Spark first tries `T - o`, takes it if the zone's offset there is `o`, and else resolves `T`: to
a day by the kept offset, above it by `GAP_END`. So there are three cases. *`o` is valid at `T`:*
Spark answers `T - o`, and so does the kept rule; above a day `ToInstant` and back give `T` again.
*`o` is not valid and `T` is in no gap:* both answer `EARLIER`, and `GAP_END` is `EARLIER` there.
*`T` is in a gap:* no offset is valid at it. To a day both move it by the gap's length. Above a
day Spark answers the gap's end, and the local time of that instant is the gap's far side, which
resolves back to it. The last step assumes that the far side is not itself a repeated time.

`results/VARKA-670-rules.py` compares both trees and the plainer ones with Spark's method, over
447 zones, near every change of offset from 1880 to 2037, 18,586,883 rows. It reads the system's
TZif files at whole seconds, not Java's rules. From its output:

| level | the gap's end alone | kept alone | kept over the gap's end |
| :--- | ---: | ---: | ---: |
| `MINUTE` | 55,640 wrong | 0 | 444 wrong |
| `HOUR` | 55,045 wrong | 0 | 501 wrong |
| `DAY` | 5,222 wrong | 0 | 36 wrong |
| `WEEK` | 720 wrong | 156 wrong, `America/Montreal` in 1919 | 0 |
| `MONTH` | 4,180 wrong | 0 | 0 |
| `QUARTER` | 3,451 wrong | 0 | 0 |
| `YEAR` | 927 wrong | 0 | 0 |

Kept alone is right for `MONTH` to `YEAR` only because no first of a month fell in a gap of this
data. That is no proof, so the four take the fourth column's tree.

**`months_between`.** The seconds since the day began are not the clock's: 1,145,418 of the
script's rows differ, and the count runs from 0 to 171,000, nearly two days, where a zone repeated most of a day. So the
tree subtracts the day's start and does not take the time of day. The rounding `math.round(y)` is
`floor(y)`, plus 1 where `y - floor(y)` is at least a half: equal at 2,000,009 doubles.

**The chain cap.** A tree that mixes lanes may be 16 deep. Counted on paper: `date_trunc` to a
day 10 to 13, above it 14, and 15 for `WEEK`, and under a fixed offset 12 to 15; `make_timestamp(date, time)` under 10. `months_between` comes to
about 26.

**From the library.** `vecbricks/vechrono` #84's `truncatedTo` cuts the local time down and
resolves it by the row's own offset, for units to a day: the same tree. Taken: that shape, for
`MINUTE` to `DAY`. Different: it divides seconds, `floorDiv(s >> k, m)`, where Varka's lane holds
microseconds and takes the day out first. It has nothing above a day, nothing for `months_between`,
and its cut at 128 bits loses to a plain loop (#120), which 6.1 watches.
Its other device, a remainder through doubles for a unit of seconds, is not needed: the time of day
is under 2^37, and `ConstDivide` is exact there.
`from_utc_timestamp` and `to_utc_timestamp` are its `InstantVector.atZone` and
`LocalDateTimeVector.atZone` (`ToLocal`, and `ToInstant` by `Resolve.EARLIER`), which the stack's
two nodes already follow. Part a takes nothing more from it. What differs: the lane holds one long
of microseconds and not a second and a nanosecond; a batch of more than eight changes goes to the
row engine, where the library has a table or a loop; and a zone's id is read by Spark's `getZoneId`,
which takes `+1:00` and the short ids too.
`convert_timezone` has no method there: a caller writes `LocalDateTimeVector.atZone(s).toInstant()`
and then `LocalDateTimeVector.ofInstant(instant, g)`. Part a2 takes that order of the two steps,
with `atZone`'s rule, and nothing else. What differs: both steps are in one loop over a batch, so the
second reads instants that no pass has measured, and takes the range of the local times, 18 hours
wider at each end where the source zone's offset changes.

## 3. The design

### 3.1 The mechanism

No new IR node before part d. `D` is a day of microseconds.

- **`from_utc_timestamp`** is `ToLocal(ts, z)`, **`to_utc_timestamp`** `ToInstant(ts, z,
  EARLIER)`, **`convert_timezone`** `ToLocal(ToInstant(ntz, s, EARLIER), g)`. A literal zone goes
  to the stack's `toLocal` and `toInstant` where they take the session's; UTC and a fixed offset
  fold there. A kernel may then hold two zones, which the stack's batch arguments allow.
- **`date_trunc`** to a day is one cut, `x -! rest`, a checked subtraction, so that a value near
  the least long declines and the row engine raises. `rest` is `microsOfDay(x)` for `DAY`, and with
  `r = microsOfDay(x)` it is `r - ConstDivide(r, unit, D) * unit` for the finer units, for which
  `floorDivLong` throws. `x` is `ts` to a second, `L` from a minute. Above a day: the local date
  under `ntzDay`, or for `WEEK` under the guard of `ntzMidnightDay`; the node `trunc` of a `DATE`
  compiles to; widened, times `D`. Both guards keep the product a long.
- **`make_timestamp(date, time)`** is `ToInstant(date * D + ConstDivide(nanos, 1000), z, EARLIER)`,
  the tree of `makeTimestampNtz` under the conversion. `make_timestamp_ltz` and `CAST(time AS
  TIMESTAMP)` reach the same call.
- **`months_between`**: `s = trunc((ts - ToInstant(L -! microsOfDay(L), GAP_END)) / 10^6)` for
  each side; the months and days from the calendar fields; the double sum, and the rounding above
  unless `roundOff` is false. Both days are the last of the month where `LastDay(day) = day`.
- **Ranges.** `VarkaOperandRange` gains four rules, in part b, since a zone node over a cut day
  needs its operand's range: `x - floorDiv(x, D) * D` is from 0 to `D - 1`; `TruncDate` is monotone,
  so its ends are the cut ends; `SubDays` by a literal is a subtraction and `NextDay` is 1 to 7 days
  on, which `WEEK` needs, being `NextDay(SubDays(day, 7), MONDAY)`.

### 3.2 What is deliberately unchanged, and what declines by name

| form | the reason |
| :--- | :--- |
| a zone or a format that is a column | out of scope by `PLAN.md` 1.3: "a time zone that is a column" |
| a null or unknown zone or unit; a `roundOff` that is no literal | Spark folds the null forms; an unknown zone keeps `unresolvedReason` |
| `make_timestamp` of six fields | its seconds are a `DECIMAL(16, 6)`, and 60 rolls the minute; the owner brought them forward on 1 January 2027, parts f and g of section 9 |
| the `try_make_timestamp` forms | null on an error, and all but the date and time form are the six fields |
| a form with `GAP_END` or a kept offset on an x86 host of two 64-bit lanes | `VarkaZoneCompiler.twoLaneReason` of `GAP_END` or `KEPT`, until row 689's measurement |
| `convert_timezone` over a `TIMESTAMP` | its cast to `TIMESTAMP_NTZ` is row 669's; it fuses with no change here once that does |
| nanosecond timestamps | row 675 |

### 3.3 Registered op counts

By zone nodes, whose lane calls `VarkaZoneLowering.laneCalls` gives at `s` steps: `1 + 2s` for
`ToLocal`, `2 + 2s` for `EARLIER`, `4s + 3` for `GAP_END`, `4s + 5` for the kept rule.

| form | zone nodes | lane calls of them at 2 steps |
| :--- | :--- | ---: |
| `from_utc_timestamp` | `ToLocal` | 5 |
| `to_utc_timestamp`, `make_timestamp(date, time)` | `EARLIER` | 6 |
| `convert_timezone` | `EARLIER`, `ToLocal` | 11 |
| `date_trunc`, `MINUTE` to `DAY` | `ToLocal`, kept | 18 |
| `date_trunc`, `WEEK` to `YEAR` | `ToLocal`, `GAP_END`, `ToLocal`, kept | 34 |
| `months_between` | 2 of `ToLocal`, 2 of `GAP_END` | 32 |

## 4. Files, and the parts

`$C` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`.

| part | what | pairs in full | main files | about, lines |
| :--- | :--- | ---: | :--- | ---: |
| a | `from_utc_timestamp`, `to_utc_timestamp` | 2 | `$C/VarkaZoneCompiler.java`, `$C/VarkaZonedDeclines.java` | 450 |
| a2 | `convert_timezone`, by part a's `literalZone` | 1 of `ntz` | the same | 150 |
| b | `date_trunc` and the four range rules | 1 | the same, `$C/varka/VarkaOperandRange.java`, `$C/VarkaChronoCompiler.java` for its `trunc`, `range_analysis.smt2` | 900 |
| c | `make_timestamp(date, time)`, `make_timestamp_ltz`, `CAST(time AS TIMESTAMP)` | 0 | `$C/VarkaTimeCompiler.java`, `$C/VarkaZoneCompiler.java` | 350 |
| d | `months_between` | 1 | `$C/VarkaZoneCompiler.java`, and question 1 | 600 |

If b passes 1000 lines, the range rules and their proofs go first as a part of their own.

## 5. Tests, and what each is for

| test of a later part | the failure only it catches |
| :--- | :--- |
| b: `date_trunc` to each level over each window of `VarkaTimestampZoneSuite`, against the row engine | any wrong resolution |
| b: `America/Havana`, 1605891600000000 to `MONTH` is 1604206800000000 | the first of two midnights, 1604203200000000, which `GAP_END` gives |
| b: `America/Montreal`, 31 March to 6 April 1919 to `WEEK` | a midnight in a gap moved by its length, not to its end |
| b: `VarkaOperandRangeSuite`, the four rules against enumerated values | a year's batch declined for a range too wide, or a wrong end |
| b: the least long under UTC, to `SECOND` and to `DAY` | a cut that wraps where Spark raises |
| c: a date and time in a gap and in a repeated hour | `GAP_END` in place of `EARLIER` |
| c: `CAST(time AS TIMESTAMP)` after the optimizer | a call matched by name with other arguments |
| d: a day begun after a gap or before a repeated midnight, both signs, `roundOff` true and false | the clock's time of day in place of the seconds since the day began |
| d: both month ends, 31 January to 28 February, and 28 to 28 | the fraction added where Spark returns whole months |

### 5.1 The build sheet of part a

**Branch:** `varka-670a-utc-shifts`, from master after 690f merged.

**Sheet refresh** (29 December 2026, when it was built). What was built differs from the steps:

- The branch starts from part 690f's, before the stack merged.
- `convert_timezone` is not in it: its steps, tests and fault below are part a2's.
- Both arms ask for a `TIMESTAMP` operand: Spark gives the two functions nanosecond timestamps too.
- The two reasons of the stack that said "the session time zone" say "a time zone whose offset
  changes", since these functions read another.
- `VarkaZoneCompilerSuite` gains five tests, `VarkaTimestampZoneSuite` five and
  `VarkaTimestampSuite` one.

**Part a2** (29 December 2026) is built from the same steps, on `varka-670a2-convert-timezone`, from
part a's branch. What differs from them:

- `VarkaZonedDeclines` keeps an answer for `convert_timezone`, for its nanosecond operand alone, by
  row 675's number. Without it that form would say "unsupported expression".
- The arm of `VarkaZonedDeclinesSuite` for a `TIMESTAMP` operand stays, with the text of its cast.
- The form of two arguments has its tree, its coverage note, a test under each session zone and a
  query.
- `VarkaZoneCompilerSuite` gains four tests, `VarkaTimestampZoneSuite` five and
  `VarkaTimestampZoneQuerySuite` two.

Shell prelude: `export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 SPARK_LOCAL_IP=127.0.0.1`,
`LOCK="${VARKA_HEAVY_LOCK:-$HOME/proj/.varka-locks/heavy.lock}"`; every `build/sbt` under `flock
"$LOCK"`, `dev/varka_regen_generated.sh` with none. `$CJ` is `$C` under `src/test/java`; `$XJ` is
`sql/core/src/test/java/org/apache/spark/sql/execution`; `$M9` is `sql/varka/plans/m9`.

**B0.**

    git branch --list 'varka-670a-utc-shifts' | wc -l                   # 0
    grep -c 'toInstantKept(' $C/VarkaZoneCompiler.java                      # at least 2: 690f merged
    grep -n 'static Optional<VarkaVectorIR> toInstant(\|static Optional<VarkaVectorIR> toLocal(' $C/VarkaZoneCompiler.java   # two lines
    grep -n 'static @Nullable VarkaFamilyArm arm(' $C/VarkaZoneCompiler.java            # one line
    grep -n 'UTCTimestamp\|ConvertTimezone' $C/VarkaZonedDeclines.java      # note: the imports, two arms, the test ahead of the switch
    grep -n 'utc_timestamp\|convert_timezone' $CJ/VarkaZonedDeclinesSuite.java          # note: three lines of the list, two of the last test
    grep -c 'two zones over one column each read their own offset' $CJ/varka/VarkaBatchArgsSuite.java   # 1: a kernel holds two zones; if 0, stop and report
    grep -n '^from_utc\|^to_utc\|^convert_timezone' $M9/census_curated.txt  # three lines, nothing fused
    grep -c '@Test' $CJ/VarkaZoneCompilerSuite.java                         # note: n1
    grep -c '@Test' $XJ/VarkaTimestampZoneSuite.java                        # note: n2
    grep -rn 'utc_timestamp\|convert_timezone' docs sql/varka/*.md          # note: prose that says they decline

**Steps.**

1. `$C/VarkaZoneCompiler.java`, three arms in `arm`, after the casts:

       case FromUTCTimestamp f -> () -> literalZone(f, f.right(), sink).flatMap(zone ->
           local(f, Option.apply(zone), f.left(), inputs, literals, sink));
       case ToUTCTimestamp u -> () -> literalZone(u, u.right(), sink).flatMap(zone ->
           VarkaNodeCompiler.compileNode(u.left(), inputs, literals, sink)
               .flatMap(t -> toInstant(u, Option.apply(zone), t, Resolve.EARLIER, sink)));
       case ConvertTimezone c when VarkaTypes.isNtz(c.sourceTs().dataType()) ->
           () -> convertedTimezone(c, inputs, literals, sink);

   `convertedTimezone` reads both zones by `literalZone` first, then compiles the child, then
   `toInstant` in the source zone by `EARLIER`, then `toLocal` in the target. `literalZone(whole, zone, sink)` is a private
   method that answers the `Literal`'s string; it declines with `ZONE_COLUMN_REASON`, "a time zone
   that is a column", for anything that is no `Literal`, and with "a null time zone" for a null.
   Nothing checks the id there: `toLocal` declines an unknown one with `unresolvedReason`.
2. `$C/VarkaZonedDeclines.java`: the arms of the three classes go, and the test of
   `ConvertTimezone` ahead of `touches`.
3. `$CJ/VarkaZonedDeclinesSuite.java`: the three lines go from the list;
   `noTimestampIsNotAnswered` loses its last assertion and the comment above it, and gains
   `convert_timezone('UTC', 'Asia/Kathmandu', ntz)` in its list of no answers.
4. `VarkaFamily.ZONE`'s description and the section "Timestamps in the session time zone" of
   `docs/sql-varka.md`: "`from_utc_timestamp`, `to_utc_timestamp` and `convert_timezone` fuse for
   zones given as literals. They read those zones and not the session's."
5. Coverage rows, family "TIMESTAMP in the session time zone": `from_utc_timestamp(ltzy,
   'America/Los_Angeles')`, `to_utc_timestamp(ltzy, 'America/Los_Angeles')`,
   `convert_timezone('America/Los_Angeles', 'Europe/Amsterdam', ntzy)`, and
   `hour(from_utc_timestamp(ltzy, 'Asia/Kathmandu'))`, with no domain: `ltzy` and `ntzy` are of
   2021.
6. The census: `ltz` for the first two entries and `ntz` for the third, each `done`, their notes
   unchanged. Then `python3 dev/varka_census.py`.
7. `VarkaTimestampZoneFunctionsBaselineBenchmark.forms`: the three sections are `Fusion.WHOLE`.
   None has a rule that the two-lane refusal names, so nothing else changes.
8. The tests. Then `dev/varka_regen_generated.sh --all`, and only then the suites that read
   generated files.

**Tests.** `VarkaZoneCompilerSuite`, three:

| test | inputs | expected | the failure only it catches |
| :--- | :--- | :--- | :--- |
| the literal zone is the node's, not the session's | the two functions with `'America/Los_Angeles'` under a session of `Asia/Kathmandu` | `ToLocal(col, 0)`; `ToInstant(col, 0, EARLIER)`; the kernel's one zone is `America/Los_Angeles` | the session's zone |
| `convert_timezone` is the way there and the way on | `'America/Los_Angeles'` to `'Europe/Amsterdam'`; from `'UTC'`; both `'+01:00'` | `ToLocal(ToInstant(col, a, EARLIER), b)`, two zones; `ToLocal(col, 0)`; two folds, no zone | source and target exchanged |
| what is no zone declines by name | a zone column; a null literal; `'Nowhere/Land'` | the two texts of step 1; `unresolvedReason` | a column read as a literal, or a throw |

`VarkaTimestampZoneSuite`, three:

| test | inputs | the failure only it catches |
| :--- | :--- | :--- |
| the three equal the row engine across every change | each of `WINDOWS` with its zone as the literal and the session under `Asia/Kathmandu`; for the way back, the local times of the window; batches of 64 and one batch | a rule applied on the wrong line |
| a skipped and a repeated time | `America/Los_Angeles`, in seconds: `to_utc` of 1615689000 is 1615717800, of 1636248600 is 1636273800; `from_utc` of 1636273800 and of 1636277400 is 1636248600; `convert_timezone` to `Europe/Amsterdam` of 14 March 2021 02:30 is 11:30 | the second of two instants, or a gap's end |
| under them, a field of the session | `hour(from_utc_timestamp(ts, 'America/Los_Angeles'))` under `Asia/Kathmandu` | two zones given one index |

**Commands.**

    flock "$LOCK" build/sbt 'catalyst/testOnly *VarkaZoneCompilerSuite *VarkaZonedDeclinesSuite'
    flock "$LOCK" build/sbt -Phive 'sql/testOnly *VarkaTimestampZoneSuite *VarkaTimestampZoneFunctionsBaselineQueriesSuite'
    dev/varka_regen_generated.sh --all
    flock "$LOCK" build/sbt 'catalyst/testOnly *VarkaCoverageSuite'
    flock "$LOCK" build/sbt -Phive 'sql/testOnly *VarkaCoverageHarnessSuite *VarkaCoverageDifferentialSuite'
    python3 dev/varka_census.py --check

Expected: `n1 + 3` and `n2 + 3` declarations, all green. Beside the steps' files `git status`
shows `sql/varka/coverage.json`, `emitted_bytes.json`, `width_audit.json`, `$M9/census.tsv`,
`docs/sql-varka.md` and, if a form left it, `m8/results/VARKA-612-refused.txt`.

**Planted faults,** each on a copy of the tree:

| fault | the test that must fail |
| :--- | :--- |
| the session's zone in place of the literal | the first test of each suite |
| `toLocal` and `toInstant` exchanged between the two functions | the first test of each suite |
| `GAP_END` for `EARLIER` | the skipped time |
| the two zones of `convert_timezone` exchanged | its tree; its row of the skipped time |

**Done when** the census claims the three entries in full, each form equals Spark on every
window, and the four faults fail as named.
**Not here:** a zone column; `CAST(ts AS TIMESTAMP_NTZ)` under `convert_timezone`; `date_trunc`.

## 6. The measurement

`VarkaTimestampZoneFunctionsBaselineBenchmark` on an EPYC 7763 at 256 and 128 bits. No results
file of this class is committed yet, so its run on master comes first. Part c adds a section for
`make_timestamp(d#, t#)`, the class having the six-field form alone, and two to `sectionCount` of
its queries suite, 28 today. G7's bar for a year in no
order: 5 times the row path where the kernel reads the zone, 2 times where it does not; no section
slower at either width.

### 6.1 Predictions, registered before the run

1. `from_utc_timestamp` and `to_utc_timestamp` pass 5 times by the widest margin: one conversion
   a row against a `ZonedDateTime` and a zone looked up by name.
2. `date_trunc('HOUR')` and `('DAY')` have the narrowest margin, since Spark has a fast path of
   two offset lookups and no date object. `date_trunc('MONTH')`, with four zone nodes, may miss 5
   times. If it does, a node that resolves both rules at once is the remedy, a part of its own.
3. At 128 bits the forms that resolve by `GAP_END` or a kept offset stay on the row path by name.

## 7. Risks

1. The proof of the tree above a day assumes that a gap's far side is not repeated by a second
   change within hours. The script found none; the part's suite runs Java's rules, and a zone that
   breaks it declines by name.
2. Java's rules and the system's TZif files are different editions. The suites decide.
3. The depths are counted by hand. Each builder prints them with `dev/varka_emit.sh` first.

## 8. Sequencing

a, b, c, d, and a2 at any time after a. a is beside every part of row 668 and beside 671a: they meet in the switch of
`VarkaZoneCompiler.arm` and in lists of tests and rows. b goes before 671c, which uses its rule of
`microsOfDay`, and before part i of row 668, `time_bucket` by whole days. c edits other methods than b and can
be built beside it. The table of all three rows' parts is in `VARKA-668.md`, section 8.

## 9. Outcome

**Part a** is built on `varka-670a-utc-shifts`: `from_utc_timestamp` and `to_utc_timestamp` of a
`TIMESTAMP` in a literal zone, each one node of the stack. Its suites have not run: nothing was
compiled where it was written, and the generated files wait for a run on GitHub. Not measured.
The two census lines wait with them, `ltz` fused and `done`, since the census refuses a claim that
`coverage.json` does not show yet.

What stays on the row engine: a zone that is no literal and a null one, by the two texts beside
`literalZone`; an id that names no zone, by `unresolvedReason`, where Spark raises
`INVALID_TIMEZONE`; and the batches near an end of a long. An instant within 18 hours of one, a
local time within 36, and either within 18 under a fixed offset decline their batch. Spark then
answers, or raises an `ArithmeticException` where its answer is no long.

**Part a2** is built on `varka-670a2-convert-timezone`: `convert_timezone` of a `TIMESTAMP_NTZ`
between two literal zones, both nodes in one kernel. As for part a, nothing was compiled or run, and
the generated files and the census line (`ntz` fused and `done`) wait for GitHub. Not measured.

- **Equal zones** keep both nodes where the offset changes: a skipped time comes back later by the
  gap's length, in Spark too. UTC on either side leaves one node, and on both the column.
- **Two arguments:** the optimizer's `ComputeCurrentTime` puts the session's zone in as a literal, so
  that form fuses with no arm of its own. An expression that has not been through it declines, as a
  zone that is no literal.
- **A `TIMESTAMP` operand** stays on the row engine for its cast to `TIMESTAMP_NTZ`, row 669's. A
  zone column, a null zone and an id of no zone decline as in part a, on either side.
- **The ends of a long.** From a zone whose offset changes, a local time within 36 hours of an end
  declines its batch; from a fixed one, an instant within 18, and the local time too. Spark's instant
  may be past an end where its answer is a long, so there Spark answers and no kernel does.
- **The steps of a batch** are the greater of the two nodes' counts, not their sum. The second node's
  range is 18 hours wider at each end, so a batch near a change of the target zone can take a wider
  form than its rows need.

**Part b** is built on `varka-670b-date-trunc`: `date_trunc` of a `TIMESTAMP` to a literal unit, by
the two trees of section 2, and the four range rules. As for the parts before it, nothing was
compiled or run where it was written, and the generated files and the census line (`ltz` fused and
`done`) wait for GitHub. Not measured. What differs from the plan:

- **All ten units fit the cap of 16**, by the depths that `VarkaZoneCompilerSuite` writes down:

| unit | UTC | one offset | a zone that changes |
| :--- | ---: | ---: | ---: |
| `MILLISECOND`, `SECOND` | 11 | 11 | 11 |
| `MINUTE`, `HOUR` | 11 | 15 | 13 |
| `DAY` | 8 | 12 | 10 |
| `WEEK` | 11 | 15 | 15 |
| `MONTH`, `QUARTER`, `YEAR` | 10 | 14 | 14 |

- **What waits for a cap of 32** (section 10, question 1) is not a unit but an expression around one,
  in a zone whose offset changes. Over a `DATE` column, whose cast is 4 levels: `MINUTE` and `HOUR`
  (17), `MONTH`, `QUARTER` and `YEAR` (18) and `WEEK` (19). `DAY` over one is 14 and fuses. And a
  field, or the cast to `DATE`, of a cut to any unit but `MICROSECOND`: the date is at least 17 deep,
  and 21 over a month. They compile and are left to the row engine as "exceeds the emitter's fused
  budget". The raise needs no change here.
- **In a zone of one offset** the way through the gap's end is left out. It would change nothing and
  would make `WEEK` 19 deep.
- **Only `WEEK` guards its midnight.** The calendar's guard already keeps those of the other three.
- **No new solver check.** The remainder's rule is a check that `long_divide.smt2` has, and
  `NextDay`'s and `SubDays`' are in `range_analysis.smt2`. `TruncDate`'s, that a later day has no
  earlier first day, is tested against Spark on every day of two cycles of 400 years.
- **The remainder is known by its shape,** a subtraction of `floorDiv(x, m) * m` from the same `x`.
  Without the rule a year of rows would have a time of day of a year either way, and be declined. A
  remainder by a unit under a day keeps the plain rules, so the range of such a cut is up to a day
  wider at each end.

What stays on the row engine by name: a unit that is no literal, and one that is null or no unit; a
cut past a second in a zone whose offset changes on a host of two 64-bit lanes; a batch near an end
of a long; and to `MONTH`, `QUARTER` and `YEAR` a batch with a day outside the calendar's range. A
unit under a day divides by two long constants, the form of `time_bucket` that lost to the row path
at two lanes without AVX512DQ (row 790), so in every zone it is declined there too, on that
measurement: none has timed `date_trunc`.

**Part c** is built on `varka-670c-make-timestamp`: `make_timestamp` of a date and a time, by the
tree of section 3.1, with its date alone and `CAST(time AS TIMESTAMP)`. As before, nothing was
compiled or run where it was written, and the generated files and the four census lines (the date
and time form fused) wait for GitHub. Not measured. What differs from the plan:

- **The `try_` forms fuse too.** Section 3.2 left them out as null on an error. Spark gives
  `try_make_timestamp` and `try_make_timestamp_ltz` of a date and a time the same call as the plain
  ones, which raises, so they are the same kernel.
- **On a host of two 64-bit lanes a date that is no literal declines,** in every zone. The kernel
  guards the date on the long lane as `make_timestamp_ntz` does, whose fused form lost to the row
  path there (`VARKA-710`). This form was not timed itself. `CAST(time AS TIMESTAMP)` holds a
  literal date and fuses there.
- **The local time is shared code.** `VarkaTimeCompiler.makeTimestampNtz` builds it for both
  functions, with the caller's text for the decline above.
- **No new range rule.** The rules at hand cover the tree. A batch's local times go from its least
  day at its least time to its greatest day at its greatest time.
- **Eight pairs, not none.** Section 4 counts `TIMESTAMP` alone. The census counts the `DATE` and the
  `TIME` argument for each of the four names, so each has its coverage row over the two, and in
  `dev/varka_census.py` the class it is checked against, `MakeTimestampFromDateTime`.
- **vechrono** has no constructor from a date and a time of its own; its `atZone` resolves a local
  time by the earlier offset, which is the step taken here. It holds seconds and nanoseconds where a
  kernel holds one long of microseconds.

What stays on the row engine by name: the six fields, for row 351's decimal seconds; a zone that is
a column, null or unknown; a literal date whose midnight is no long; and a batch near an end of a
long, where Spark raises or answers.

**What waited for a cap of 32,** beside the list of part b. `VARKA-671.md`, section 9, part f raised
the cap where the long vector has 256 bits or more, so all of it fuses there but `months_between`:
its tree holds `DOUBLE` beside the int and the long lane, whose cap stays 16. Its lowering came with
part d, and the cap waits for a measurement of three lanes:

- **Part d, `months_between`.** Its default form rounds to 8 digits and passes 16 steps even under
  UTC, and each side in a zone that changes needs the end of the month and of the gap: about 26 by
  hand. The one form within 16 is `roundOff = false` under UTC. Part d below has what it became.
- **A field of a made timestamp.** In a zone whose offset changes `hour` is 15 deep and fuses, and
  the date is 12; `minute` and `second` are past 16. Under a fixed offset that is not UTC `hour` is
  17, since each conversion there is a guard and a sum.

**Part d** is built on `varka-670d-months-between`: `months_between` by the tree of section 3.1. As
before, nothing was compiled or run where it was written. Not measured. What differs from the plan:

- **The heights are 25, 23 and 21** in a zone that changes, under one offset and under UTC, and 19,
  17 and 15 with `roundOff` false. The tree holds three lanes, whose cap is 16 at every width, so by
  default the function fuses only under UTC with `roundOff` false. Every other form declines as
  "exceeds the emitter's fused budget", though its kernel is written and its tests raise the cap to 32.
- **No new node.** The rounding is `rint`, plus 1 where `y - rint(y)` is exactly 0.5, and holds no
  long, whose conversion back to a double the AVX2 hosts emulate. It equals `Math.round` for every
  `y` of the calendar's range: 1,500,000 pairs of a month count and a rest agreed bit for bit.
- **The whole-month case is the same sum** with a rest of 0, so it needs no choice between doubles.
- **vechrono** has nothing for this function.

What stays on the row engine by name: a `roundOff` that is no literal or is null; two long lanes on
an x86 host where the answer is rounded, the offset changes or conversions fall back; and a batch with a day
outside the calendar's range.

**Owed, when part d was written:** the run that decides the cap. `VarkaChainDepthBenchmark` has a
section for the three lanes at depths 16, 24 and 32. Part e below has its reading at 256 bits.

**G7's reading at 256 bits, 1 January 2027.** Batch 6's head `e2cdbb6d2a0`, run 53084777882, an EPYC
7763: `VarkaTimestampZoneFunctionsBaselineBenchmark-jdk25-runner-epyc7763-kernels-results.txt`, one
run; `results/VARKA-668-sections.txt` has every section. That head differs from `4e2032e1326`, which
the run's first attempt measured, in tests and plans alone.

- All 24 sections with a kernel meet the bar. Over a year in no order under `America/Los_Angeles`
  they run at 6.2x to 208.6x the row path, `convert_timezone` the fastest and `date_trunc('HOUR', ts)`
  the slowest. `date_trunc('DAY', ts)` under UTC and `+01:00` runs at 3.3x to 3.8x, where 2x is asked.
- `months_between` and the two forms of six fields, `make_timestamp` and `try_make_timestamp`, are
  the row path on both sides, as the class lists them.

There is no time before the kernels at this width: run 53034698548 gave up on the class. The run's own
row path stands for it.

**Part e: the chain cap of three lanes, 1 and 2 January 2027.** Built on `varka-670e-small-debts` for
256 bits and on `varka-670h-chain-cap-512` for wider vectors. Nothing was compiled or run where it
was written.

*The measurement.* The section "INT, BIGINT and DOUBLE lanes, months_between" of
`VarkaChainDepthBenchmark`, one run at each width, no nulls, nanoseconds a row, fused and then
Spark's row path: run 53090884236 (`VarkaChainDepthBenchmark-jdk25-runner-epyc7763-results.txt`) and
run 53206074306 (`VarkaChainDepthBenchmark-jdk25-runner-epyc9v74avx512-results.txt`):

| depth | EPYC 7763, 256 bits | times faster | EPYC 9V74, 512 bits | times faster |
| ---: | ---: | ---: | ---: | ---: |
| 16 | 18.1 / 171.5 | 9.5 | 6.3 / 141.2 | 22.4 |
| 24 | 19.4 / 184.4 | 9.5 | 7.2 / 153.0 | 21.3 |
| 32 | 20.8 / 331.6 | 15.9 | 8.5 / 278.1 | 32.7 |

Every dense loop is C2 code, and the largest method is 3358 bytes of the 8000 limit at 256 bits and
3077 at 512. The shapes are over `TIMESTAMP_NTZ` read at UTC, so no zone node is in them: one adds
its own steps and bytes.

*The rule.* `VarkaEmitBudget.capOf` gives 32 (`INT_LONG_DOUBLE_MAX_CHAIN_DEPTH`) to a tree that holds
the int, the long and the double lane and no other, where the long vector has 256 bits or more, as row
671's does for two lanes, and 16 at 128 bits. The owner's rule is "if no width loses" (section 10,
question 1), and no finished run has the section at 128. A `DOUBLE` tree without both other lanes
keeps 16.

*What fuses by it.* Every form of `months_between` from 256 bits up, 15 to 25 deep by the table of
part d, and any other tree of the three lanes of 17 to 32. At 128 bits only `roundOff = false` under
UTC fits.

*The coverage row* is `months_between(ltzy, TIMESTAMP '2021-06-01 00:00:00')`, 25 deep and 63 ops.
Its skips at two long lanes and under one offset a batch are those of `timestampdiff(MONTH, dy,
ltzy)`. Three more are reckoned from the tree and not read from a run: two under `cse=false`, where
the rounding reads its operand four times over, and one under `methodByteBudget=0`, where a filter
passes 64 ops. A skip that is not needed fails the matrix as stale.

*Owed:* the two sections of `months_between` in `VarkaTimestampZoneFunctionsBaselineBenchmark`, which
the class lists as fused from 256 bits up, and the census line, whose claim needs the written
`coverage.json`: `months_between|ltz|double|ltz|done|670|`.

**The reading at 128 bits, 1 January 2027.** Batch 6's head `7ce4e0dafcf`, run 53084804809, an EPYC
7763: `VarkaTimestampZoneFunctionsBaselineBenchmark-jdk25-runner-epyc7763-kernels-128bit-results.txt`,
one run. The same name without `-kernels` is the time before.

- **`date_trunc('DAY', ts)` in a zone of one offset is slower than the row path.** Nanoseconds a row,
  the row path's first: under UTC 53.3 and 58.6, and 50.3 and 82.2 with one row in ten null; under
  `+01:00` 49.6 and 112.6, and 48.1 and 179.0. It is a new loss, which row 680's list does not have.
  If the gate's next run has it too, the form needs a decline at two lanes.
- **The three functions of a literal zone win:** `from_utc_timestamp` 9.7x and 11.5x,
  `to_utc_timestamp` 12.7x and 14.1x, `convert_timezone` 180.2x and 184.2x.
- **Everything else is the row path's** on both sides, by name: `date_trunc` and `make_timestamp` where
  the offset changes, `months_between`, and the forms of six fields.

**Part f, six fields of a `TIMESTAMP_NTZ`,** is built on `varka-670f-make-timestamp-fields`:
`make_timestamp_ntz` and `try_make_timestamp_ntz` of a year, a month, a day, an hour, a minute and
seconds, and the plain `make_timestamp` where `spark.sql.timestampType` is `TIMESTAMP_NTZ`. Part g
adds the `TIMESTAMP` forms. Nothing was compiled or run where it was written, and the generated files
and the two census lines wait for GitHub. Not measured.

- **One node.** All six functions are Spark's `MakeTimestamp`, with its type and `failOnError`; a
  `try_` form is the plain one outside ANSI mode, so there is no part of its own for it.
- **The tree** is `makeDate(y, mo, d) * D + (h * 60 + mi) * 60000000 + s`, where `s` is the unscaled
  `DECIMAL(16, 6)`: no new node, two long multiplies and 7 steps. `h`, `mi` and `s` are guarded to
  0 to 23, 0 to 59 and 0 to 60000000, failing or nulling by `failOnError`. The top of `s` is Spark's
  rolled minute, which the sum carries into the next day by itself. Literal fields are one literal.
- **No sum is checked.** `MakeDate` holds the year to -12799 to 33133, whose microseconds end near a
  tenth of a long. Years that Spark takes outside them, to -290308 and 294247, and every later one,
  decline the batch in every mode, and the row engine answers or raises. Spark raises in the `try_`
  forms too where the count is no long, since it catches `DateTimeException` alone.
- **On a host of two 64-bit lanes the form declines,** as that of a date and a time does.
- **From the library.** vechrono's `DateOf` has the date's rule without masks, by signs. Varka keeps
  its `MakeDate`, which has masks, since a host of two lanes declines here. Its branch
  `local-date-time-of` adds `LocalDateTime.of` over seven columns. The 60 seconds and the decimal's
  split are Spark's and not `java.time`'s, and stay here.
- **From row 351.** The guards, the cases of the tests and the rolled minute are those of its branch
  `varka-351b2-ntz-seconds` (`VARKA-351.md` 2.6), which checked the last sum and multiplied three
  times.

**Part g, six fields of a `TIMESTAMP`,** is built on `varka-670g-make-timestamp-zoned`, above part
f: `make_timestamp` and `make_timestamp_ltz` of six fields and their `try_` forms, in the session
zone or a literal one. As before, nothing was compiled or run, and not measured.

- **The tree** is `ToInstant(part f's tree, z, EARLIER)`, 8 steps high. Spark rolls 60 seconds on
  the clock before it reads the zone, and the local time of part f is past that step.
- **Two range rules** in `VarkaOperandRange`, since a zone node needs its operand's range: a
  `MakeDate` is from the first day of its least year to the last of its greatest, and a guard from 0
  to at most a day's microseconds holds its child's range to its own ends, which stand alone where
  the child has no rule. So the `DECIMAL` column needs none, and a batch measures the year, the hour
  and the minute of its six columns. The cost: a batch of one June is taken for its
  year, two changes in Los Angeles, which the default form follows.
- **What goes to the row engine** besides part f's batches: one whose years hold more than eight
  changes, as five years of daylight saving do, where no kernel reads the zone's table
  or the years leave 1900 to 2100.
- **The benchmark's two sections** of six fields, which `VARKA-655.md` holds on the row path, are
  set to fuse. Their time against G7's bar of 5 times is owed.
- **vechrono:** its `atZone` takes the earlier offset, the step taken here, as for a date and a time.

## 10. Questions for the owner or the lead

1. **The chain cap for `months_between`.** At about 26 it is over the cap of 16 of a tree that
   mixes lanes. (a) Measure int and long chains at 16, 24 and 32 in `VarkaChainDepthBenchmark` and
   raise the cap to 32 if no width loses. (b) Leave `months_between` out with that reason; G1 is
   then met without it only if `time_bucket` lands. Recommended and the default: (a), the same
   decision as `VARKA-671.md`, section 10, question 1. **The owner chose (a) on 29 December 2026.**
   Part e of section 9 raises it from 256 bits up, by a reading at 256 and one at 512.
2. **The six-field `make_timestamp`.** It adds nothing to G1 and waits for row 351 in milestone
   10. (a) Close row 670 with that reason. (b) Bring the decimal seconds forward. Recommended and
   the default: (a). **The owner chose (b) on 1 January 2027**, for this function alone:
   `make_time` and `time_from_seconds` over decimals stay with row 351.
