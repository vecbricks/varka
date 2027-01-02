# VARKA-909: Fuzzers and proofs for text

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or run for this
plan.*

`CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, `CT` the
folder `varka` of the same package under `sql/catalyst/src/test/java`, `J` is
`sql/core/src/test/java/org/apache/spark/sql/execution` and `EJ` the same folder under `src/main`.
*Odd*, *accepted*, *marked* and *reach* are the words of `PLAN.md` and `VARKA-898.md`.

## 1. Where this came from

Row Q of `PLAN.md`; its 6.1 and 6.2 list what to draw and what to prove. Rows 898 to 908 test what
their authors thought of. The two faults that matter most are quiet ones: a text accepted that Spark
refuses, and a row given back where Spark raises.

**Done when** the fuzzers of texts, of values and of patterns run each night; every fault of 3.6 is
found; the statements of `PLAN.md` 6.2 are each a proof or a sweep that runs; and seven nights in a
row had no open difference.

## 2. The admission check, done

1. **The night's job exists**: `.github/workflows/varka-fuzz.yml`, one JVM a core, its seed the
   date, and a last job, `report-failure`, which opens an issue for the jobs that its `needs` names
   (:584). Row 867 adds `parquet-fuzz` there, the first that needs the test classpath of `sql/core`.
2. **Spark's random differential does not reach this.** `VarkaSparkFuzz` draws from eighteen columns
   and has no text among them as a column to read; its outputs are the rows of `coverage.json`. The
   casts will be rows there, and so are drawn, but over texts that are nearly all alike. It stays as
   it is.
3. **The shape of a fuzzer is settled** by `m12/VARKA-867.md` 3.1: a case comes from two numbers, a
   list apart from the code says which cases must be ours, and a failure is made smaller and played
   again. This row takes that shape, and `VarkaKnownFailures` with its lanes.
4. **What the rows leave to this one**: `VARKA-898.md` section 7, risk 1, a place where Spark
   evaluates a cast and nobody knew; `VARKA-899.md` 3.3, the digits' proofs, which row 901 has since
   planned.
5. **What others found too late.** Velox took a text with a separator and nothing behind it
   (`c3413b270`), and prepared its pattern once a row (`1355dd3ab`). Comet tests every short text
   and every change of one character of real ones (`CometNativeCastSuite`). DEL at the end of a text
   was good in Spark from 5 to 22 December 2026 (`87e7e2913ef`, taken back in `e52162e5522`). **So
   no expected value of this row is written by hand**: each is asked of Spark when the test runs.

## 3. The design

### 3.1 The queries (909a, c, d)

`J/VarkaTextFuzzSuite.java`, with `J/VarkaTextCases.java`, which makes a case from two numbers and
nothing else:

    record Case(long seed, int number, Target target, List<Text> texts, Shape shape,
        int batch, boolean ansi, String zone) {}
    record Text(String bytes, Kind kind) {}      // ACCEPTED, ODD or NULL: what the maker meant
    static Case of(long seed, int number)
    String sql()

- **`Target`** is a cast or a function with its pattern, and gives the SQL, the layouts it accepts,
  and the metric's name. 909a has dates. 909c and d add the others.
- **Texts**: 1 to 5,000, drawn from the target's layouts. The share of odd ones is drawn from 0, one
  row alone, 1%, 50% and 100%. An odd text is a good one changed: a byte, a byte more or less,
  blanks or control characters at an end, a sign, the day 31 in a short month, a second of 60, a
  byte above 127, the empty text. Nulls: none, a tenth, in runs, all.
- **One layout or several**: in a quarter of the cases three layouts in turn, or a change of layout
  in the middle of a block of 64. Nobody's fast way for a block may leak into the next row.
- **Shapes**, by weight: an output; two outputs of one cast; a filter; `s <> '' AND c > x`, and the
  two sides changed; `OR`; `NOT`; `CASE`, `IF`, `coalesce` and `IN` with the cast in each place; a
  cast written twice under one and under two conjuncts; `IS NULL` of it; an input of `date_add`; a
  key and a `max` over a subquery. They are put into one another to a depth of three. This is where
  a trap of `VARKA-898.md` 2 would show.
- **Modes**: ANSI, without it, `TRY_CAST`; for instants one of eight zones, two with gaps at
  midnight.

**The oracle** is the same query with Varka off, `spark.sql.codegen.wholeStage=false` and
`spark.sql.codegen.factoryMode=NO_CODEGEN`, as `VarkaSparkDifferential` does it. The first config
alone is not enough: projections and filters would still be generated classes. Rows are compared as
a multiset, doubles by their bits. If it raises, ours must raise the same class with the same
parameters and query context, which one partition and one row order make possible. If ours raises
and it does not, or the other way, the case fails.

**That it was our kernel.** For a case whose shape the plan must take, by a list in
`VarkaTextCases` of its own, the Varka node is there. And `text rows by Spark` must be the count of
live rows that the maker meant as `ODD`, but for a batch that went back or a column that was given
up; those are counted by their own metrics. *So a parser that accepts nothing fails, and so does one
that accepts an odd text with the right value by luck.* A maker's change may give a good text again.
So each changed text is put to the target's list, written in the test as a regular expression and a
check by `java.time`, and not to the kernel.

**That no guard is too wide.** A case fails if `needless declines` has grown and its shape is on no
line of `VarkaWideGuards` (`VARKA-898.md` 3.6). The maker knows the shape, so `Shape` gives the
names of the lines that it falls under, from how it was put together: a cast written twice to the
right of an `AND` in a projection, for one. A shape put into another falls under the lines of both.
The counter is read after the last row, as 898's plan says.

**A failure** prints `text-fuzz seed=<s> case=<n>`, before the case too, and is made smaller: rows
halved, shape reduced, for two minutes. `-Dvarka.text.fuzz.seed` and `.case` replay it.
`VarkaKnownFailures.LANES` gets `text`, and the suite replays its lines, as 867a's do.

**Time.** 60 cases of a fixed seed in a pull request. At night the job `text-fuzz`, 40 minutes, one
JVM a core, every second with `-XX:MaxVectorSize=16`; added to the `needs` of `report-failure`.

### 3.2 The neighbours of good texts (909b)

`CT/VarkaTextNeighboursSuite.java` has no query. It gives blocks of texts to `TextColumn` and to
Spark's function for the same cast, and compares value, null and error. It is fast, so it does not
draw: it takes **all** of a set.

| for | the set | texts |
| :--- | :--- | ---: |
| numbers | every text of up to 5 bytes over `0159.+-e`; at night up to 6 | 37,449; 299,593 |
| booleans | every text of up to 4 bytes over `tTrRuUeEyYsSfFaAlLnNoO01`; at night up to 5 | 346,201; 8,308,825 |
| the same | Spark's ten words, each in small and in large letters, with every one of the 256 bytes at each place, each byte taken out, and each letter of the set put in at each place | |
| dates, times, patterns | thirty real texts, each with **every one of the 256 bytes at each place**, each byte taken out, each of `019-:.T +Z` put in at each place | 1,345 for a text of 5 bytes, 7,219 for 27 |
| the same, at night | each **pair** of places with every two of those ten bytes | up to 35,100 for 27 bytes |
| all | each of the 256 bytes, and each pair of blanks and control characters, in front and behind | |

`false` has five bytes, so by day only the third line has it.

*Why not every short text for dates too, as Comet has it?* A date that we accept has ten bytes, so a
text of six fails our test of the length and tells nothing of the layout. The neighbours of a good
text are where a wrong accept would be.

**Fixed texts**, each alone and between good rows, from what other engines got wrong: `2013-02-002`,
`02013-02-02`, `2013 -02-02`, `+ 2013-02-02`, `2020-01-01 12:34:56.`, `..56.Z`, `2020-10-01Z`,
`2020-01-01T12:34Z`, a zone as `+08:000`, `+18:01`, `+8:0`, `+0800`; blanks of other scripts before
a zone and at both ends; digits of other scripts in each field; a zero byte at the end and inside;
`0e39`, `000e3375`, `1e-2147483647`; `.--e-37602.n`. And the lists of `CastSuiteBase`.

**Each part that adds a target puts it into the suite's table** with its real texts, in the same
pull request: 900a, 900b, 901a, 901b, 902a, 903b, 904a, 904b and 908b. Their lists of files name it,
and ten lines are counted in each. 909b brings the sets of 3.2 for all of them, and dates as the one
target. If one of these parts merges before 909b, 909b adds its target.

### 3.3 Values to text (909c)

In the class of 3.1, with the targets of rows 905 to 907. Values: near the ends of the years 0 and
9999 and outside them; fractions with zeros at each place; the changes of the zones; nulls; filters
that leave none, one or few rows. The oracle as above. In addition each vector is looked at before
it is used: the offsets never fall, the last one is the count of bytes, and the 32 bytes behind it
are free and not counted.

### 3.4 Patterns (909c)

Fields, their order, separators and quoted text are drawn; every fifth pattern has something that
`PLAN.md` 3.7 leaves to Spark. Spark is asked first whether it takes the pattern. If it raises, ours
raises the same. If not, both directions run. **There and back**: a pattern with every field gives
the value again, unless the local time happens twice. `2011-12-30` in `Pacific/Apia` and a midnight
that `America/Sao_Paulo` skipped are fixed cases.

### 3.5 The proofs

Nothing new is proved here. Each statement of `PLAN.md` 6.2 has its place in another row, and 909e
checks that all run:

| statement | where | row |
| :--- | :--- | :--- |
| a date's layout, byte by byte | `date_text.smt2` | 899 |
| all `10^8` dates of digits against Spark | the sweep at night | 899 |
| times and fractions; `Z` and `+00:00` | `time_text.smt2` | 900 |
| eight digits, the fours and pairs, the shift by the length | `digits_text.smt2` | 901 |
| the bound of a decimal, and its rounding | `decimal_text.smt2` | 902 |
| doubles and floats, the scale a value | `double_text.smt2` | 903 |
| moves of a pattern, in and out | `pattern_text.smt2` | 904, 907 |
| digits out; every day of the years 0 to 9999 written | `digits_out.smt2`; 905's suite | 905, 906 |
| the body of a number with commas | `number_layout.smt2` | 908, if built |

### 3.6 The planted faults

A fuzzer that finds nothing may be blind. `TextLanes.forTesting` (898a) puts a faulty parser in, for
1 to 3: a class of the tests that calls the real one and spoils its result. For 4 to 7 there is
`CG/varka/TextFaults.java`, new, an enum with `NONE`, `REACH_ALL`, `REACH_ARMS`, `MARK_IN_TRY`,
`LOST_DIGIT` and `SHORT_OFFSET`, and two methods: `static void plantForTesting(TextFaults)` and
`static boolean planted(TextFaults)`. It is `NONE` unless a test says otherwise, and is asked once a
query or once a batch, never in a loop over rows. Each fault must be found within 10,000 batches, in
the normal run with a fixed seed:

1. a layout accepted that Spark refuses: the separator `/` for `-`;
2. a value off by one for the 29 February alone;
3. an odd text not reported when it is the 64th of its block;
4. a guard with reach `ALL` for a cast written twice, where Spark raises and ours would not
   (`REACH_ALL`, asked where `VarkaTextCompiler` sets the reach);
5. `TRY_CAST` marking a row that must be null (`MARK_IN_TRY`: `VarkaTextCompiler` gives it the marks
   and the node of a `CAST` under ANSI);
6. in writing, the last digit of a fraction lost (`LOST_DIGIT`, asked in `VarkaTextOutput` after the
   format's lanes), and an offset one too small after an odd text (`SHORT_OFFSET`, in
   `TextColumnWriter`);
7. a guard with reach `ARMS` for every cast, so that `s <> '' AND CAST(s AS DATE) > d` goes back for
   a text that Spark never reads (`REACH_ARMS`, in `VarkaTextCompiler`). The answer is right, and
   only the test of needless declines sees it.

### 3.7 Dictionaries: a row of its own, later

The owner decided on 2 January 2027 that this gets a row of its own after row 858, outside this
milestone (`PLAN.md` 8.3). Row 858 brings vectors of codes with a dictionary. A cast over one could
parse each distinct text once. *Not built here*: the vector class is row 858's and is not there yet,
and what fills a typed column from codes would be a new path through `TextColumn`, with its own rule
for odd and marked rows: a bad text in the dictionary that no row uses must not raise. That is a
row's work, of about 600 lines. The row is filed when 858 has merged.

### 3.8 In the library

`Neighbours.java` in the library's tests: 3.2's sets for the library's parsers, against the JDK
by each parser's contract, and for texts that are not taken only that `REPORTED` comes back. A test
of the normal run takes the small sets, and a job in `nightly.yml` the large ones, at the four
settings there. Its `Fuzz` has the parts of each row already.

### 3.9 What is deliberately unchanged

Kernels, patches and guards. What a fuzzer finds is mended in the row that owns it. The random
differential of `VarkaSparkFuzz`.

### 3.10 Registered op counts

No node, no kernel.

## 4. Files

| file | what | part |
|---|---|---|
| library: `Neighbours.java`, `NeighboursTest.java`, `.github/workflows/nightly.yml`, `dev/mutants.txt` | 3.8 | L |
| `J/VarkaTextCases.java`, `VarkaTextFuzzSuite.java` | 3.1; 3.3 and 3.4 | a, c, d |
| `CT/VarkaTextNeighboursSuite.java` | 3.2 | b |
| `CG/varka/TextFaults.java`, and the place that asks it, `CG/VarkaTextCompiler.java` | 3.6, faults 4, 5 and 7 | a |
| `EJ/VarkaTextOutput.java`, `CG/varka/TextColumnWriter.java` | 3.6, fault 6 | c |
| `CT/VarkaKnownFailures.java` | the lane `text` | a |
| `.github/workflows/varka-fuzz.yml` | the job `text-fuzz`, its line in `needs`; the large sets | a, b |
| `sql/varka/proofs/README.md` | the table of 3.5, if a line is missing | e |

**Lists kept by hand**: `sql/varka/ci/suite-times.tsv` is written by its tool; the map of the lanes'
replays (`VARKA-867.md` 3.1) gets `text`; `sql/varka/.agents/tools.md` a bullet for the replay.

## 5. Tests, and what each is for

- **`everyFaultIsFound`** (a, c): 3.6, each by its own name. *Fails if the fuzzer is blind.*
- **`theSameCaseTwice`** (a): a case made twice, and after another, is equal. *Fails if a case
  depends on when it runs.*
- **`theListsAgree`** (a): for 20,000 drawn texts a target, the regular expression of 3.1 says
  `ACCEPTED` only if Spark's function gives a value. *Fails if our idea of an accepted text is
  wrong, before any kernel is asked.*
- **`everyShapeIsDrawn`** (a): each shape, mode and share of odd texts comes up in 2,000 cases, and
  the share of cases that our kernel served is over a half.
- **`theWideShapesAreNamed`** (a): for each line of `VarkaWideGuards` that a query can show, a case
  of that shape goes back needlessly and passes, and the same case fails with its name taken from
  the list. *Fails if the list excuses everything.*
- **`everyKnownFailureStillFails`** (a): the replay of the lane `text`.
- **`allOfTheSet`** (b): the count of texts a target is the one that the table of 3.2 gives. *Fails
  if a loop ends early.*

## 6. The measurement

No speed is measured. Section 9 records, for each job: cases a night, batches served, rows by Spark,
what was found and in which row it was mended, and the seven nights with their runs.

### 6.1 Predictions, registered before the run

1. Faults 1, 2, 3 and 5 are found in under 200 batches, and 4 and 7 in under 5,000.
2. The fuzzer finds at least one true fault in the guards of 898c, and none in a parser whose sweep
   passed.
3. The neighbours find a wrong accept in the first version of at least one parser with a fraction.
4. A JVM does 3 to 10 cases a second.

## 7. Risks

1. *Errors that differ for a good reason.* Spark may raise for another row if it evaluates in
   another order. One partition, no codegen and the row path's own error, which is Spark's, keep
   that away. A case where both raise, with different texts in the message, is kept and looked at,
   not skipped.
2. *The list in the test repeats the author's mistake.* `theListsAgree` holds it against Spark.
3. *A night is short.* The seed is the date, so each night is new. The sets of 3.2 do not depend on
   luck.

## 8. Sequencing

909a right after 898c, with the stand-in for dates, so that the guards are fuzzed before a real
kernel stands on them. 909b after 899a and, if it can be, before 900a; L after 899's L2. 909c after
the last of 904b, 906a, 907a and 907b that merges; 909d after the last of 901b, 902a and 903b that
is taken. A row that is cut holds up neither. 909e when all rows that are taken have merged.

**Check again before you start:**

- `m12/VARKA-867.md` section 9: the job `parquet-fuzz`, how it gets its classpath, and the map of
  replays;
- `VARKA-898.md` section 9: the names of the two metrics, the rule of the give-up, and
  `VarkaWideGuards`;
- section 9 of each row whose target is added: what it accepts in the end.

| part | title | lines |
| :--- | :--- | ---: |
| 909a | `[VARKA-909] Fuzz queries over text against Spark`, branch `varka-909a-text-fuzz`: 400 of cases, 330 of the suite, 50 of the workflow, 30 of the hook | 810 |
| 909b | `[VARKA-909] Try every neighbour of a good text`, branch `varka-909b-neighbours` | 320 |
| L | `[VECHRONO-<issue>] Try every neighbour of a good text` | 250 |
| 909c | `[VARKA-909] Fuzz times, patterns and written texts`, branch `varka-909c-patterns`: 480 of cases and suite, 20 of the hook | 500 |
| 909d | `[VARKA-909] Fuzz numbers and booleans from text`, branch `varka-909d-numbers`; `to_number` too, if it is built by then | 220 |
| 909e | `[VARKA-909] Record seven nights with no open difference`, branch `varka-909e-nights`: results, section 9 | 50 |

Commands: `build/sbt 'catalyst/testOnly *VarkaTextNeighbours* *VarkaKnownFailures*'`, then
`build/sbt 'sql/testOnly *VarkaTextFuzz*'`.

## 9. Outcome

Not started.
