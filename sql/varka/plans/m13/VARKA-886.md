# VARKA-886: A local tool: any expression in, its page out

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was compiled or run for this
plan.* `BOOK` is `sql/varka/book`, `TC` is
`sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka`.

## 1. Where this came from

Row G of `PLAN.md`: its 2.5 and the gates of its 2.8. It is step 2 of item 159 of `m10/SCOPE.md`.
Row 894 puts the same program behind a public address, so the gates and the answer's shape are made
here.

**Done when** one command on a reader's machine serves the page of an expression that they type, or
the reason for the fallback, behind the gates of 2.8, and answers in their fixed shape.

## 2. The admission check, done

1. **The parse step looks up no name, but it works on the text's values.**
   `CatalystSqlParser.parseExpression` (used by `VarkaSqlResolve.parse`, `:76`) gives a tree with
   `UnresolvedFunction` and `UnresolvedAttribute`. Names are looked up in the next call, `resolve`,
   by `SimpleAnalyzer`. So a gate fits between the two, where `PLAN.md` 2.8 wants it. *But
   `AstBuilder` builds the value of each literal while it parses.* `1E500000000BD` is 13
   characters: `visitBigDecimalLiteral` (`:5366`) makes a `Decimal` of it, and `Decimal.set` calls
   `setScale(0)` on a negative scale before it checks the precision, which writes out 500 million
   digits. So the tokens are checked before the parser runs (3.2), and section 2.1 lists what else
   is evaluated there.
2. **An `IDENTIFIER` clause has a kind of its own.** `IDENTIFIER(...)` becomes
   `ExpressionWithUnresolvedIdentifier` (`AstBuilder.scala:4705`), a function named by it goes
   through `withFuncIdentClause` (`:4709`), and parameters through `visitNamedParameterLiteral` and
   `visitPosParameterLiteral` (`:8400`, `:8415`). *But the grammar also takes `IDENTIFIER('name')`
   as a plain identifier* (`#identifierLiteral`, `SqlBaseParser.g4:2352`), and then the tree no
   longer shows that the word was there. So the gate also looks at the words before the parser does
   (3.2).
3. **A function's name may have parts**, `system.builtin.reflect` (`getFunctionMultiparts`). Only
   names of one part are allowed.
4. **The documented names can be counted.** The 1,534 rows of `coverage.json` (2 January 2027) use
   134 names followed by a bracket, `in`, `and`, `not` and `when` among them, which are no
   functions.
5. **Today's tool starts sbt for each question** (`dev/varka_emit.sh`). A reader would wait for it
   each time.
6. **The listing needs a fresh JVM.** `-XX:CompileCommand=print` is given at the start, and C2's
   choices depend on what ran before. 2.8 wants one JVM a request for another reason.
7. **The hot run makes its own rows**, without regard to domains (`VarkaEmitDump.runHot`): SMALLINT
   and TINYINT columns are skipped, and an INT holds 18,000 and up. For a typed expression that is
   not enough (3.4).
8. **javap is a program of its own.** 2.8 allows the sandbox's JVM to start none. The links hold
   the instructions of the class without it (893, 3.4).

### 2.1 What `AstBuilder` evaluates while it parses

Read at `d900de4e1a4`; each has its answer in 3.2.

| construct | what runs | what bounds it |
|---|---|---|
| `1E9BD`, `1.5BD`, `1.5`, a whole number past BIGINT (`:5262` to `:5289`, `:5366`) | `BigDecimal`, then `Decimal.set`, which expands a negative scale | the digits and the exponent of a token, gate 2 |
| `1E9`, `1D`, `1F`, `1L`, `1S`, `1Y` (`numericLiteral`, `:5297`) | `BigDecimal`, two comparisons, the conversion. The error text of a value out of range prints both limits, 309 digits each for DOUBLE | the same; a message is cut at 2,000 characters |
| `DATE`, `TIME`, `TIMESTAMP...`, `X`, `INTERVAL` before a text (`visitTypeConstructor`, `:5099`) | one pass over the text; the session's zone is read. **`'now'`, `'today'`, `'tomorrow'` and `'yesterday'` give the clock's value** | the text's length; the four words are refused, since an answer is kept (`PLAN.md` 2.8). They come escaped too (`DATE'n\ow'`), and with a zone behind (`'today UTC'`, `'today+01:00'`): `DateTimeUtils.extractSpecialValue` (`:849`) reads the unescaped, trimmed text |
| `INTERVAL 1 DAY 2 HOURS`, `INTERVAL '1-2' YEAR TO MONTH` (`:5567` to `:5750`) | the units are joined to a text, over which `SparkIntervalUtils.stringToInterval` runs once; an overflow raises | the length |
| strings, also two beside each other (`:5382`) | escapes and joining | the length: no text grows |
| a type's numbers, `DECIMAL(99999999999, 0)` | `toInt`; a number past INT is caught and becomes an error of Spark's with its own class (`DataTypeAstBuilder.scala:506` to `:578`) | any exception of the parser is a refusal |
| `a AND b AND ...` (`visitLogicalBinary`, `:3779`) | a loop that collects, then a balanced tree | no deep recursion |
| `1 + 1 + ...`, `- - 1`, brackets, calls in calls | one recursion a level, in the parser and in `AstBuilder`; 1,000 characters make about 500 levels | the 16 MB stack |

*Not known*: how long the parser takes on deep brackets, which it may have to try in several ways.
So the parser also gets a limit of time.

## 3. The design

### 3.1 The parts, and who uses them

    browser  ->  dev/varka_playground.py   the local server: page, one door for questions
                   -> dev/varka_explain.py  one question, one answer, then it ends
                        -> TC/VarkaExplain  a JVM started before, which answers once

**`varka_explain.py --one` is what row 894 puts into its sandbox, unchanged.** It starts the JVM,
waits until it says "ready", writes the line `ready` itself, reads one question from its input,
writes one answer to its output, and ends. By that line whoever started it knows that it is warm.
The server keeps one such process ready and starts the next when the first is used.

### 3.2 The gates

`TC/VarkaExpressionGate.java`, called by `VarkaExplain` and by nothing else. Each gate gives a
refusal with its number and a sentence, or passes.

1. **Size**: 1,000 characters, checked by the server, by `varka_explain.py` and here, before the
   text is read by anything else.
2. **The parser**, in two steps. *First Spark's lexer alone.* Each token must be of a kind on the
   list `tokens`; so the word `IDENTIFIER`, a parameter marker, a second statement and `SELECT` are
   refused here, whatever the parser would make of them. A token that is a number has at most 40
   digits before its exponent and an exponent of at most three digits: every DOUBLE and every
   DECIMAL(38) can still be written. A text after `DATE` or `TIMESTAMP...` is unescaped by the
   function that the parser uses, `ParserUtils.string`, and trimmed. If the letters A to Z that it
   begins with are one of the four words of 2.1, in any case, it is refused, **whatever follows
   them**: behind the word a zone may stand. *Then the parser*, in a thread with a stack of 16 MB,
   and with it the analysis. Any exception and a `StackOverflowError` are refusals. If the two are
   not done after 5 seconds, the process writes `refused` with gate 2 and halts, since Java cannot
   stop a thread.

   **The zone is a visitor's input too.** Before any code reads it: at most 64 characters, and
   exactly a name of `ZoneId.getAvailableZoneIds()`. An offset such as `+05:45` is refused.
   `varka_explain.py` checks the length, and the gate checks the name, before it is set in the
   session.
3. **The allowed list, before names are looked up.** The walk visits every node of the parsed tree,
   children and inner plans. Each must be of a class on the list `kinds`. Each `UnresolvedFunction`
   must have a name of one part on the list `functions`, no `DISTINCT`, no filter, no order. Each
   `UnresolvedAttribute` must be a column of the table. After the analysis each class is held
   against the list `analyzed`, and the tree may have 2,000 nodes at most.
4. **Varka's own limits**, as today.

**The lists are made from the rows and not typed.** `VarkaExpressionGateSuite` parses and analyzes
every row of `coverage.json` and collects the four lists, `tokens`, `kinds`, `functions` and
`analyzed`; `BOOK/allowed.json` holds them, and the suite fails if it differs.
`VARKA_ALLOWED_REGEN=true` writes it, as a step of `dev/varka_regen_generated.sh`. So a new
function is allowed when its row is there. *The danger of a made list is that it grows without
anybody looking.* So a fifth list, `never`, is written by hand in the suite and may not meet the
four: whatever runs code, reads the system, sleeps, makes large values, asks for a user or a
catalog, and every subquery, window, star, lambda, parameter and `IDENTIFIER` kind.

**Off switch.** `varka_playground.py --no-gates` passes `--no-gates` when it starts the other two.
Only an argument of a start does it; the question's shape has no field for it, and an unknown field
is refused. With it all four gates are off, but the zone is still checked, and the page shows that
the gates are off.

### 3.3 The answer

JSON, version 1, described in `BOOK/answer.schema.md` and written by `varka_explain.py`:

    { "version": 1, "status": "ok" | "fallback" | "refused" | "failed" | "stopped",
      "gate": 3, "message": "...", "commit", "host": {"cpu", "width_bits", "jdk", "arch"},
      "expression": "...", "play": { ... } }

- `fallback`: Spark runs it, and `message` has the compiler's reason. `play` holds Spark's trees
  then.
- `refused`: a gate; `gate` says which. `failed`: an error of ours, with a number and no stack
  trace. `stopped`: a limit of time or memory, for row 894.
- `play` is what row 889's page is made of: the trees with places, nodes, bytecode of the shown
  method, the marked listing, Spark's Java. The book's pages are built from the same form, so there
  is one description of it.
- Every text in it is data. Spark's messages repeat what the visitor typed.
- **It is 1 MB at most, and whole JSON.** If it would be longer, `varka_explain.py` cuts the
  listing at the end of a line, then Spark's Java, and sets `"cut": true`; the page then says that
  the rest is left out. Nobody after it cuts: row 894's keeper stops what is longer, since half of
  a JSON text cannot be read.

### 3.4 One question in the JVM

`VarkaExplain` is started with the flags of `--asm`, the position flag of row 880, and a print
command for `loopDense0` and `loopMasked0` both, since the method is not known yet. The start also
names the collector and the count of compiler threads (`-XX:CICompilerCount`), with the values that
the JVM of the book's captures chooses by itself (`-XX:+PrintFlagsFinal` on that runner). Else a
small machine, or row 894's sandbox with 2 CPUs, could choose others. *Not checked*: whether a
loop's listing changes with them. They are constants in `varka_explain.py`, with the runner and the
date beside them, and a step of the capture workflow prints the JVM's own and fails if they differ.
Before it says "ready" it compiles one fixed expression, `d + 1`, without running its kernel, so
that classes are loaded and C2's record is clean.

Then: gates; compile, as a filter if the question says so; emit; links by 893's recorders; the hot
run; the answer's parts into a file in a folder of its own. HotSpot's listing goes to the process's
output, which `varka_explain.py` keeps in a second file. It calls `dev/varka_asm_marks.py` as a
module, puts the answer together and removes the folder.

- **The form is the one that a session on this machine runs**: the options come from
  `VarkaBookOptions.forHost()` (`VARKA-880.md` 3.5), not from `VarkaEmitOptions.DEFAULTS`. Else an
  AVX2 machine would show a division and a `sin(x)` that no session there uses.
- **Rows for the run.** It tries three fills of the columns, and takes the first with which the
  kernel does not decline: small numbers around zero, 1 to 12 among them; today's; a fixed value of
  each type. SMALLINT and TINYINT are filled at their width, which the tool must learn. If all
  three decline, the listing is shown with a sentence: made from batches that were declined.
- **Nulls** if the question asks for them: the page has a box, and the method shown is then
  `loopMasked0`.
- **No disassembler**: the answer says so and how to build one (`dev/varka_hsdis_build.sh`), and
  everything else is there.

### 3.5 The server and the page

`dev/varka_playground.py` builds the book if needed, serves it, and opens one door, `POST
/explain`. Python's own `http.server`. The book needs the package `markdown` (`VARKA-881.md` 3.3),
so the first start says how to install it if it is missing.

- **The first start** needs the tests' classpath: it runs `build/sbt "export
  catalyst/Test/fullClasspath"` once, says that this takes minutes, and keeps the result until the
  commit or a source changes.
- **Only this machine and only this page.** It listens on `127.0.0.1`. A question must have the
  content type `application/json`, a `Host` that is its own address, and an `Origin` that is its
  own page. Else another site, open in the same browser, could send questions.
- One question at a time; a new one ends the one before. No limit on time, as `PLAN.md` 2.5 says;
  the page shows the seconds and a button that stops it.

**The page** `play/typed.html`: a field, the box for a filter, the box for nulls, and a list of
zones, filled from a file that `build` writes. If the text is a recorded row, by
`expressions/index.json` (881), it offers that page. An answer is drawn by `BOOK/style/render.js`:
it turns `play` into a tree of plain objects (tag, class, text, children), and a few lines turn
those into elements with `createElement` and `textContent`. No text is ever read as HTML. After
that row 889's script works on it as on any page.

*Why a second renderer*: 2.8 wants data from the service and no HTML, and the book must read
without scripts. Test 7 keeps the two equal.

### 3.6 What is deliberately unchanged

Production: all Java here is in the test sources, as the dump is. `dev/varka_emit.sh` keeps its
ways. No emitted byte, no op count. No address on the internet, no sandbox, no queue: row 894.

## 4. Files

| file | part | what |
|---|---|---|
| `TC/VarkaExpressionGate.java`, `VarkaExpressionGateSuite`, `BOOK/allowed.json` | a | 3.2 |
| `VarkaSqlResolve.scala` (catalyst tests) | a | `resolveAsWritten` and `resolve` take an `Analyzer`, `SimpleAnalyzer` unless given |
| `TC/VarkaExplain.java`, `dev/varka_explain.py`, `BOOK/answer.schema.md` | b | 3.3, 3.4 |
| `.github/workflows/varka-book-capture.yml` | b | 3.4: the collector and the compiler threads |
| `dev/varka_playground.py`, `BOOK/style/render.js`, the page | c | 3.5 |

Hand-kept lists: `sql/varka/.agents/tools.md`; `dev/varka_regen_generated.sh` and
`dev/varka_regen_inputs.py` for the list; the docs job for the self-tests and the Node tests;
`docs/sql-varka.md`, a short section that gives the one command; `sql/varka/.gitattributes` for
`allowed.json`.

## 5. Tests, and what each is for

1. `VarkaExpressionGateSuite`: every row of `coverage.json` passes. **Each of these is refused, by
   the gate named, and before the analysis**: `reflect('java.lang.System', 'exit', 1)`,
   `java_method(...)`, `try_reflect(...)`, `IDENTIFIER('ref' || 'lect')(...)`,
   `IDENTIFIER('reflect')(...)`, `system.builtin.reflect(...)`, `IDENTIFIER('d')`, `:p`, `?`,
   `(SELECT 1)`, `EXISTS (SELECT 1)`, `sum(i) OVER ()`, `count(*)`, `transform(array(i), x -> x)`,
   `current_user()`, `input_file_name()`, `repeat('a', 1000000000)`, 1,001 characters. 490 pairs of
   brackets around `d` are either answered or refused, and never end the process. *How "before" is
   shown*: `SimpleAnalyzer` is an object fixed to `FunctionRegistry.builtin` (`Analyzer.scala:76`),
   so a registry cannot be planted in it. The suite makes an `Analyzer` of its own over a catalog
   whose registry writes down each look-up and hands it to the builtin one, and passes it to the
   changed `VarkaSqlResolve`. For a refused text the list must be empty. *And it must hold `hour`
   after `hour(t)`*, or the recorder is not in the path.
2. **Work in the parser**, in the same suite: `1E500000000BD`, `1E-500000000BD`, `1E500000000`,
   `1E500000000D`, `1E1000BD`, 41 digits, `DECIMAL(99999999999, 0)` in a cast, `DATE'now'`,
   `TIMESTAMP 'today'`, `DATE'n\ow'`, `DATE'\u006eow'`, `DATE r'now'`, `DATE' Now '`, `DATE'today
   UTC'`, `TIMESTAMP_NTZ'tomorrow+01:00'`: each is refused by gate 2, and all but the cast before
   the parser, which a counter in the gate shows. `1.7976931348623157E308`, `4.9E-324`, 38 digits,
   `DATE'2020-01-01'` and `TIMESTAMP'epoch'` pass. Then 490 pairs of brackets, 240 calls in each
   other, 330 terms of `+`, 160 of `AND`, and 900 characters of `INTERVAL` units: an answer or a
   refusal within 10 seconds under a heap of 512 MB. *Planted:* the check of the exponent taken
   out; the first input must then fail the test by memory or time.
3. In the same, the zone: `Europe/Podgorica` passes; 65 characters, `+05:45`, `../etc/passwd` and a
   name in wrong case are refused before the session's setting is touched.
4. In the same: a planted function in a row's SQL moves `allowed.json` and fails; `reflect` put
   into the list by hand fails against `never`.
5. `varka_explain.py --self-test`, without a JVM: a question with an unknown field, with `no_gates`
   in it, of the wrong version, or cut off gives `refused`; a JVM that ends early gives `failed`;
   an answer never holds a path of the machine; one made of a listing of 3 MB is under 1 MB, can be
   parsed and has `cut`.
6. `VarkaExplainSuite` (catalyst, Java): for `hour(t)`, a condition, a decimal, a fallback
   (`upper('a')` is refused, `i % i2` falls back if it still does) and an expression with TINYINT:
   the parts are there, and `play` of `hour(t)` equals the recorded one but for the host's part.
   *It fails if the tool and the book describe one kernel in two ways.*
7. `node --test`: for each of the 21 recorded rows and one host, `build` also writes the row's data
   in the form `play`, and `render.js` over it gives the same tree of tags, classes and texts as
   the page that `varka_book_play.py` wrote from the same host alone, read by Python's
   `html.parser`. And an expression with `<img onerror=...>` in a message stays one text.
8. `varka_playground.py --self-test`, over the loopback address: a foreign `Origin`, a foreign
   `Host`, another content type and `GET /explain` are refused; a path with `..` gives no file.
9. By hand, in the pull request: ten expressions typed on the laptop's page by the lead, with the
   seconds. A builder cannot run it there (no Java on the laptop), so the numbers of section 6 come
   from a runner.

## 6. The measurement

On a runner, by a step of `varka-book-capture.yml` that a push to 886b's branch starts, for which
886b adds `varka-886*` to the workflow's list of branches (`VARKA-880.md` 3.5): 20 questions, one
process each. Read: seconds from the start to "ready", from question to answer, the share of the
hot run in it, and the peak memory of the process. Row 894 sets its limits from them.

### 6.1 Predictions, registered before the run

1. "Ready" after 5 to 15 seconds; an answer 5 to 20 seconds after the question.
2. The hot run with the print is over half of it, and `sin(x)` is the slowest.
3. Peak memory is under 1 GB with a heap of 512 MB.

## 7. Risks

1. *A way past gate 3.* The list of names and kinds is the first wall. On a reader's machine the
   reader asks the questions; for strangers row 894 adds the sandbox. A found way is a test here
   first.
2. *Spark adds a construct that does much work while parsing.* The list `tokens` refuses a new
   keyword until a row uses it; a new rule over old tokens is not seen. 2.1 is read again at each
   sync with Spark, and row 894's sandbox must hold without any gate.
3. *The reader needs the whole source tree and a build.* True, and said in the docs. If row 864's
   archive is there, a later change may put the tool into it; not here.
4. *`play` grows* with each wish of the page. Its version is in the answer, and the page refuses
   another one.

## 8. Sequencing

Row 886 waits for 889b, whose page it fills, and for 893c and 881a through it. 886c needs 889c only
if the comparison is to work for typed expressions: with one host there is only Spark to compare
with.

**Check again before you start:** (1) `VarkaSqlResolve` still parses and resolves in two calls; (2)
the places of `AstBuilder` in sections 2 and 2.1; (3) what the position flag and the print command
are called on the JDK of that day; (4) milestone 11: where the recorders of 893 went; (5) milestone
10's aggregates: if `coverage.json` has rows with `sum`, the lists allow aggregates, and the table
needs groups: tell the lead.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-886] Refuse what the playground must not parse or resolve`; `varka-886a-gates`, from `master` | 800 |
| b | `[VARKA-886] Answer one typed expression with its forms, in one process`; `varka-886b-explain`, from `master` after 886a merged | 940 |
| c | `[VARKA-886] Serve the playground on the reader's own machine`; `varka-886c-local-server`, from `master` after 886b merged | 800 |

If b passes 1,000 lines, the fills of 3.4 go first as a pull request of their own, in
`VarkaEmitDump`.

## 9. Outcome

Not started.
