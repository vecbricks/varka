# Varka Milestone 13 Plan: Varka that anyone can understand

*Opened 31 December 2026, while milestone 9 runs. The owner set the theme the same day. No row
starts before milestone 11 closes, because that milestone rebuilds the IR and two of the levels
below describe it. The rows have letters; they get numbers when the milestone is near.*

## 1. The question, and what "done" means

**Can a reader who knows Spark, and has never seen Varka, start at one public page and follow links
down to the machine instructions that ran the query, and from an instruction back up to the SQL?**

Today they cannot. Varka writes code that nobody normally sees. What explains it is spread over the
repository and written for its developers: `MAP.md` says where things live, `WALKTHROUGH.md` follows
`hour(t)` from the SQL text to C2's instructions, `docs/sql-varka.md` lists what fuses, and
`dev/varka_emit.sh` prints the IR, the methods and the assembly of one expression.

**The owner's decisions (31 December 2026).**

1. Documentation is the main theme of the milestone. The owner holds that Varka must be
   understandable.
2. It is public, and it goes level by level: a bird's-eye view first, then links to more and more
   detail, up to the source code and the assembly with its SIMD instructions.
3. It is an **interactive book** of several levels, with a playground: a reader explores an
   expression and sees how Varka transforms it, with comments and explanations.
4. It is rich in **visual elements**, above all at the high levels.
5. After the milestone, Varka can switch to **spec-driven development**: a change starts in the
   documents, and the documents are the one source of truth.

### 1.1 Goals

- **G1. One way down.** *Done when* each expression of the deep set (2.2) can be followed from the
  overview to its assembly by links alone.
- **G2. A way back up.** *Done when* every page below the overview names the page above it, and each
  listing of the deep set says, for each of its instructions, which IR node it came from, or that
  this is not known.
- **G3. It cannot go out of date in silence.** *Done when* a change that moves an emitted kernel, a
  linked source line or a domain fails a check until the pages are made again.
- **G4. People understand it.** *Done when* three readers who know Spark and not Varka each spend 30
  minutes and then explain, in their own words, how one expression runs and when it declines. What
  they could not find is fixed or listed.
- **G5. The pictures explain.** *Done when*, in the test of G4, the readers say what each figure of
  levels 1 and 2 shows from the figure alone.
- **G6. A reader can explore, and not only read.** *Done when* the reader steps through each
  expression of the deep set (2.2) one transformation at a time, each with its explanation, and
  feeds it values of their own (2.5).
- **G7. Agents understand it too.** *Done when* an agent with the public pages alone answers a fixed
  list of questions about Varka, and the wrong answers are fixed or listed.

- **G8. The spec comes first.** *Done when* two changes, a new expression and a new lowering of an
  old one, were built from a spec merged before any code, each rule of theirs has a check, and the
  owner has decided whether every later change works so (2.6, row M).

### 1.2 What is out

- New speed, new types and new expressions.
- Plans and reviews as public reading. They are records for developers; a page may link to one.
- A hosted service that compiles what strangers type (question 4).

## 2. Design

### 2.1 The levels

| level | the question it answers | how it is made |
| :--- | :--- | :--- |
| 1. Overview | What is Varka, and why is it fast? | by hand, one page |
| 2. A query's path | What happens to my SQL? | by hand |
| 3. Parts | What do the compiler, the emitter, the shape cache and the fallback do? | by hand, about ten pages |
| 4. Expression | How does it work, when does it decline, how fast is it, what shows it is right? | generated |
| 5. IR | Which steps does Varka compile it to? | generated |
| 6. Source and bytecode | Which class does Varka emit, and which lines of Varka wrote it? | generated |
| 7. Assembly | Which instructions run? | generated on GitHub's runners |

A reader may stop at any level and have a whole answer. So each page starts with its answer in two
or three sentences, and the links down come after it.

### 2.2 Which expressions get which levels

- **Every row of `coverage.json`** gets levels 4 and 5. What level 4 says is there already: the
  domain, the note and what verified it are fields of a row, and a benchmark's results are files.
- **A deep set of about twenty** gets all seven, with a text by hand on why the kernel looks as it
  does. The set is chosen so that each lowering that matters appears once: a division by a
  constant, a guard, a null mask, a narrowing, a time zone's table, a choice, and so on.

Pages that all look alike teach nothing. That is why the text by hand goes to a few.

### 2.3 How a link goes up

Half of it exists. Each IR node is emitted under a line number of its own, and the class carries the
key that turns a line back into its node, with the plan fragment it was compiled from
(`VarkaDebugInfo`). So a bytecode instruction already leads to its node and to the query.

What is new is the step from an instruction of the CPU to that line. The JDK's assembly listing
names a method and a bytecode index beside an instruction. **Not checked:** how many instructions of
a hot loop keep one after C2 has moved and merged them. Row A measures it, and G2 stands as written
only if most do. The listing says so where a position is lost.

### 2.4 What a listing must say about itself

Assembly depends on the CPU, the vector width and the JDK's build. Each listing names all three, the
commit and the command that makes it again. Three hosts are enough: AVX2, AVX-512 and Arm. A time is
quoted only from a committed results file, as `dev/varka_quote_check.py` demands.

### 2.5 The interactive book

The levels are the book's chapters. What makes it interactive is one page for an expression, the
playground, with four things to do on it:

1. **Pick an expression** from the documented ones, and a vector width.
2. **Step through it.** One step is one change of form: SQL, Spark's tree, the IR, the bytecode, the
   assembly. A sentence or two says what changed and why. Pointing at a part marks the same part in
   the other forms, down and up (2.3).
3. **Feed it values.** The reader types a few rows, a null among them, and sees each lane after each
   IR step, and where the batch is declined.
4. **Compare**: two widths side by side, or Varka beside the Java that Spark generates.

Points 1, 2 and 4 show **recorded** output, made by the generator, so the book is static files and
needs no server. Point 3 needs something that computes in the browser: a small interpreter of the
IR in JavaScript. It shows values and never speed. It is a second meaning of the IR, so it can be
wrong; a check runs it against `VarkaReferenceEvaluator` on the same rows, node by node.

A typed expression that is not among the recorded ones needs Varka itself. The local tool (row G)
does that on the reader's machine, in the same page. Every page also reads well with scripts off
and on paper, which is also how agents read it.

### 2.6 The documents as the one source of truth

A document is the truth only if the build fails when the code disagrees. So the book has two kinds
of text, and a page shows which is which:

| kind | what it holds | who writes it | what holds it true |
| :--- | :--- | :--- | :--- |
| **Spec** | what must be: the forms accepted, the domain, when a batch declines, the IR it lowers to, the promises (no allocation, vector code at each width), how it is shown right | a person or an agent, before the code | each rule has an id, and at least one test, proof or pin names that id |
| **Record** | what is: the bytecode, the assembly, the timings | the generator | made again from the code; nobody edits it |

Levels 1 to 3 are spec in prose, with ids on the rules that can be checked. Level 4 is a spec in a
form that a program reads, one file an expression, with its text beside it. Level 5 has both: the
IR that the spec asks for and the one that was compiled, which must be equal. Levels 6 and 7 are
records.

**One fact has one home.** Today the row of an expression is written in `VarkaCoverageSuite`, and
`coverage.json` and the tables of `docs/sql-varka.md` are rendered from it. That turns round: the
suite reads the spec files, and the same tables come out.

**Spark stays above the spec for answers.** What a row must return is what vanilla Spark returns.
The spec says it in words, and the comparison with Spark checks it.

**How a change goes, once the switch is made:**

1. The spec changes in a pull request of its own, or in the first commit. Its new rules have no
   check yet, and are listed as open.
2. The tests are written from the rules, and fail.
3. The code is written until they pass. No rule of the change may stay open.
4. The records are made again.

A task's plan file keeps its place. It says how and why a change is made, and is history once
merged; the spec says what holds now.

### 2.7 Pictures

At levels 1 to 3 the picture carries the page, and the text explains the picture:

| level | pictures |
| :--- | :--- |
| 1. Overview | one map of Varka, whose parts are links to their pages; one row at a time beside eight at once, animated |
| 2. A query's path | the query travels through the map; the reader chooses where it declines and sees it go to Spark |
| 3. Parts | one figure for each part, showing how it works: the cache finding a kernel, a batch losing its nulls, a zone's table being read |
| 4. Expression | the lanes of one step, a number line of the domain with what is declined, a chart of the timings |
| 5 to 7 | the IR as a tree, with the same part marked in the code and the assembly (2.5) |

- **One visual language.** A lane, a mask, a null, a batch and a decline look the same on every page.
  A key on the first page shows them. Row A draws them, and the owner approves them before others
  use them.
- **Drawn from data where there is data.** The tree, the lanes, the number line and the charts are
  made by the generator, so they are records (2.6) and cannot show an old kernel. The map and the
  figures of the parts are drawn by hand, as SVG in the repository.
- **For everyone.** Colour never carries a meaning alone, every figure has a text that says the same,
  dark mode works, and an animation has a still form and can be stopped.

## 3. Rows

| row | what | after | size |
| :--- | :--- | :--- | :--- |
| A | **One example through all levels**, `hour(ts)`, from `WALKTHROUGH.md`'s `hour(t)`. It measures 2.3 and shows the format, with the steps of 2.5 and the visual language of 2.7 | milestone 11 (question 1) | medium |
| B | The generator: levels 4 and 5 from the spec files, the emit dump, the proofs and the results; step 1 of item 159 | A, L | large |
| C | Levels 6 and 7: the emitted class, links to source lines, assembly from three hosts | A, B | large |
| D | The checks: links, stale pages, and a moved kernel | B | medium |
| E | The overview, a query's path and the parts, with the map and the figures of 2.7 | A | medium |
| F | The texts of the deep set | C, E | large |
| G | A local tool: any expression in, its pages out; step 2 of item 159 | J | medium |
| H | The readers' test and the agents' test, and the fixes | D, E, F, J, K, M | medium |
| I | The post, and the close | H | small |
| J | The interactive page of 2.5: the steps, the marks across forms, the comparison | B, C | large |
| K | Values in the browser: the interpreter of the IR and its check | B, J | large |
| L | The spec's form: a file an expression, ids on rules, the check that each id is named by a test, proof or pin; the coverage rows moved into it | A | large |
| M | The trial of G8: a new expression and a new lowering, spec first | D, L | medium |

## 4. Risks

- **It makes no query faster**, and may lose to rows that do. The milestone has no such rows.
- **The generated pages are many** and may slow the build. They are built apart from the tests, and
  a pull request makes only the pages it moved.
- **Milestones 11 and 12 change what is described.** So nothing but row A may start before
  milestone 11 closes.
- **The interpreter of the IR is new code to keep.** If row K costs too much, the page shows the
  lanes of recorded rows, and G6 loses the reader's own values.
- **G2 may be out of reach** where C2 loses positions (2.3). Row A says so before anything is built
  on it.

- **A spec that nobody checks is worse than none**, because it is believed. A rule without a check
  is shown as open on its page and counted.
- **Figures by hand get old** as prose does. Each names the parts it shows, and a change to one of
  them asks for a look at the figure.
- **Moving about 1,260 rows into spec files** touches what every branch in flight edits. It is one
  mechanical change, made when no other expression work is open.

## 5. Questions for the owner

1. **May row A start when milestone 9 closes?**
   (a) *Yes, as a trial of one page.* Recommended: it shows early whether the format works, and it
   is small enough to redo after milestone 11. (b) No, all of it after milestone 11.
2. **Where are the pages published?**
   (a) *On `vecbricks.github.io`, beside the posts.* Recommended: nothing new to run.
   (b) A site and a domain of its own.
3. **Which language level?**
   (a) *Someone who has written Spark SQL and some Java; no SIMD knowledge assumed.* Recommended.
   (b) Engineers who know compilers.
4. **May strangers type any expression into the public book?**
   (a) *No: the recorded expressions are public, and the local tool takes any other.* Recommended:
   no server, no cost and no risk. (b) Yes, by a hosted service: item 159's step 3 of
   `m10/SCOPE.md`, with limits on time and memory and someone to pay for it.
5. **When the code and the spec disagree, which one is wrong?**
   (a) *The code, unless vanilla Spark's answer sides with it; then the spec is fixed first, by a
   change of its own.* Recommended. (b) It is decided case by case, and the spec is then a guide
   and no source of truth.
