# Varka Milestone 13 Plan: Varka that anyone can understand

*Opened 31 December 2026, while milestone 9 runs. The owner set the theme the same day and answered
the questions of section 5 on 1 January 2027. No row but A starts before milestone 11 closes,
because that milestone rebuilds the IR and two of the levels below describe it. Row A, one page, may
start when milestone 9 closes. The rows have letters, and since 1 January 2027 the numbers 880 (A)
to 895 (P); section 3 has both. The source was read at master `02b89ea45ce`.*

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
   documents, and the documents are the one source of truth. The specs are files of our own, and no
   tool for them is installed (2.6).
6. *Of 1 January 2027*: **visitors may type any expression into the public book.** So a hosted
   service is part of the milestone (2.8). The pages stay on `vecbricks.github.io`; only the
   playground's service is a server.

### 1.1 Goals

- **G1. One way down.** *Done when* each expression of the deep set (2.2) can be followed from the
  overview to its assembly by links alone.
- **G2. A way back up.** *Done when* every page below the overview names the page above it, and in
  the listings of the deep set at least the share of instructions that row A fixes as a number leads
  to an IR node. The others are marked as not known.
- **G3. It cannot go out of date in silence.** *Done when* a change that moves an emitted kernel, a
  linked source line, a domain or a class that a hand-drawn figure shows fails a check here. A
  record is then made again; a spec or a figure is changed by hand (2.6, 2.7).
- **G4. People understand it.** *Done when* at least two of three readers who know Spark and not
  Varka explain, after 30 minutes and in their own words, how one expression runs and when it
  declines. What any of them could not find is fixed or listed.
- **G5. The pictures explain.** *Done when*, before the reading of G4 and without the text, at least
  two of the three readers state the point of each figure of levels 1 to 3. The point is written
  down beforehand.
- **G6. A reader can explore, and not only read.** *Done when* the reader steps through each
  expression of the deep set (2.2) one transformation at a time, each with its explanation, and
  feeds it values of their own (2.5), unless the owner drops row K. An expression whose values are
  recorded only, as `sin(x)`, offers the recorded rows; its page says so.
- **G7. Agents understand it too.** *Done when* an agent with the public pages alone answers at
  least 18 of 20 questions about Varka, which are written down before the pages are.
- **G8. The spec comes first.** *Done when* two changes, a new expression and a new lowering of an
  old one, were built from a spec merged before any code, the check of each of their rules was seen
  to fail before the code, or by a planted fault if the rule already held, and the owner's rule for
  later changes is in the guides: a change that adds or changes a promise goes spec first (2.6, row
  M).
- **G9. Anyone can try an expression of their own.** *Done when* a visitor types an expression that
  the book does not have and gets its kernel, its assembly or the reason for the fallback; each
  limit of 2.8 was seen to stop an input made for it; and with the service switched off every page
  works as before and says that it is off. *It closes with the milestone or waits for the owner's
  choices of 2.8; no other goal waits for it.*

### 1.2 What is out

- New speed, new types and new expressions.
- Plans and reviews as public reading. They are records for developers; a page may link to one.
- A service that runs queries, or that keeps who its visitors are. The one of 2.8 takes an
  expression and shows its kernel. It keeps answers under their text for a while, and no text beside
  an address.

## 2. Design

### 2.1 The levels

| level | the question it answers | how it is made |
| :--- | :--- | :--- |
| 1. Overview | What is Varka, and why is it fast? | by hand, one page |
| 2. A query's path | What happens to my SQL? | by hand |
| 3. Parts | What do the compiler, the emitter, the shape cache and the fallback do? | by hand, about ten pages |
| 4. Expression | How does it work, when does it decline, how fast is it, what shows it is right? | from the spec files (2.6), rendered |
| 5. IR | Which steps does Varka compile it to? | generated; for the deep set, compared with the spec |
| 6. Source and bytecode | Which class does Varka emit, and which lines of Varka wrote it? | generated |
| 7. Assembly | Which instructions run? | generated on GitHub's runners |

A reader may stop at any level and have a whole answer. So each page starts with its answer in two
or three sentences, and the links down come after it.

### 2.2 Which expressions get which levels

- **Every row of `coverage.json`** gets levels 4 and 5. The domain, the note and what verified it
  are fields of a row today. Missing is a dump of
  a condition as a filter, since the emit dump compiles it as a projection only; row B adds it. A
  row that no benchmark times says "not measured". *Corrected on 1 January 2027: this said that
  nobody knows which benchmark case times a row. Row 680 of milestone 9 times each row by its SQL,
  so row B reads its results (`VARKA-881.md` 3.5).*
- **A deep set of about twenty** (21, listed in `VARKA-882.md` 3.1) gets all seven, with a text by
  hand on why the kernel looks as it does. The set is chosen so that each lowering that matters
  appears once: a division by a
  constant, a guard, a null mask, a narrowing, a time zone's table, a choice, and so on.

Pages that all look alike teach nothing. That is why the text by hand goes to a few.

### 2.3 How a link goes up

A part of it exists. Each IR node is emitted under a line number of its own, and the class carries
the key that turns a line back into its node (`VarkaDebugInfo`). So a bytecode instruction already
leads to its node.

Four links are new, and row N builds the first three:

- **From a node to its part of the SQL.** The compiler keeps no such map. In production the class
  names only the hash of its shape.
- **From a node to the line of Varka that emits it.**
- **Spark's own forms**, its tree and the Java it generates, beside Varka's. No tool prints them
  together today.
- **From an instruction of the CPU to a line of the class.** The JDK's assembly listing names a
  method and a bytecode index beside an instruction. *Corrected on 1 January 2027*: C2
  keeps positions between safepoints only under `-XX:+DebugNonSafepoints`, which
  `dev/varka_emit.sh --asm` does not set, so today's listings have almost none
  (`VARKA-880.md` section 2). **Not measured:** how many instructions of a hot loop keep one with
  the flag on, after C2 has moved and merged them. Row A measures it.

### 2.4 What a listing must say about itself

Assembly depends on the CPU, the vector width and the JDK's build. Each listing names all three, the
commit and the command that makes it again. Three hosts are enough: AVX2, AVX-512 and Arm. A time is
quoted only from a committed results file, as `dev/varka_quote_check.py` demands.

The pages' inputs, which are the spec files, the records and the figures, are committed here, so
that a pull request can see them go stale. The site is built from them.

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

Points 1, 2 and 4 show **recorded** output, made by the generator, so the book is static files, and
for every documented expression it needs no server. Point 3 needs something that computes in the
browser: a small interpreter of the IR in JavaScript. It shows values and never speed. It is a
second meaning of the IR, so it can be wrong. A check compares the value and the null of each node
with `VarkaReference`, the tests' reference, run on each subtree. The reference knows no declined
batch, so a decline is compared with what the emitted kernel returns. The interpreter covers the
nodes of the deep set alone, and a node that JavaScript cannot give bit for bit, such as some math,
shows recorded rows.

A typed expression that is not among the recorded ones needs Varka itself. A service of ours runs it
(2.8). The local tool (row G) does the same on the reader's own machine, in the same page, with none
of the service's limits on time, memory and number, and nothing sent away. The gates of 2.8 are the
tool's own. Who starts it on their own machine can switch them off, by an argument of the start and
in no other way: no request can do it, and the service is never started so (row O tests both). Every
page also reads well with scripts off and on paper, which is also how agents read it.

### 2.6 The documents as the one source of truth

A document is the truth only if the build fails when the code disagrees. So the book has two kinds
of text, and a page shows which is which:

| kind | what it holds | who writes it | what holds it true |
| :--- | :--- | :--- | :--- |
| **Spec** | what must be: the forms accepted, the domain, when a batch declines, the IR it lowers to, the promises (no allocation, vector code at each width), how it is shown right | a person or an agent, before the code | each rule has an id, and at least one test, proof or pin names that id and fails without it |
| **Record** | what is: the bytecode, the assembly, the timings | the generator | made again from the code; nobody edits it |

Levels 1 to 3 are spec in prose, with ids on the rules that can be checked. Level 4 is a spec in a
form that a program reads, one file for each Catalyst class or family, with its text beside it.
Level 5 is a record, but for the deep set, whose spec also says which IR is wanted; the two must be
equal. Levels 6 and 7 are records. Making the pages again renews a record and never settles a
disagreement with a spec.

**One fact has one home.** Today the row of an expression is written in `VarkaCoverageSuite`, and
`coverage.json` and the tables of `docs/sql-varka.md` are rendered from it. That turns round: the
suite reads the spec files, and the same tables come out. What the files hold is the SQL, the note,
the domain and how a row is verified. A domain names the constant of the code and does not copy it.
What the suite reads from the compiler stays computed: the Catalyst classes, the casts, the switches
and the form of the math. A tree that SQL cannot spell stays in Scala, under a name that the spec
cites.

**Spark stays above the spec for answers.** What a row must return is what vanilla Spark returns.
The spec says it in words, and the comparison with Spark checks it.

**How a change goes, once the switch is made:**

1. The spec changes in a pull request of its own, or in the first commit. Its new rules have no
   check yet, and a new form does not compile yet. Both are marked **open**: shown as not yet
   supported, left out of the check that every documented expression compiles, and counted.
2. The tests are written from the rules, and fail.
3. The code is written until they pass. The marks go. No rule of the change may
   stay open.
4. The records are made again.

A task's plan file keeps its place. It says how and why a change is made, and is history once
merged; the spec says what holds now.

**What exists already** (read on 31 December 2026, by the owner's wish; documents only, nothing was
installed or tried):

| | [Spec Kit](https://github.com/github/spec-kit) 1.5.1 | [OpenSpec](https://github.com/Fission-AI/OpenSpec) 2.5.0 | [Kiro](https://kiro.dev/docs/specs/) |
| :--- | :--- | :--- | :--- |
| what it is | templates and commands for a coding agent, MIT | the same, with a command-line tool, MIT | an IDE and a command-line tool of AWS, proprietary |
| a feature is | `spec.md`, `plan.md`, `tasks.md`, under a "constitution" | a proposal, changed requirements, a design, tasks | requirements, a design, tasks |
| after the feature | the team chooses whether its files stay | its changes are merged into specs of the whole system, and the folder is archived | the files stay and may be refined |
| code against spec | an agent reads both and adds tasks for what is missing | an agent reads both; its own text calls this advisory | tests of properties, in the IDE; the page that describes them was missing |

They solve the step before the code: a person and an agent agree on what to build. In none of them
did the documents show a check that fails a build by itself when the code stops matching the spec.
For Varka that check is the point, and it has the parts: tests against Spark, proofs and pins.

So the plan **borrows the form and keeps its own checks**:

- **From OpenSpec**, the two folders: the specs, which say how the system is now, and a change,
  which says what it adds, modifies or removes and is merged into them at the end. A requirement
  has scenarios under it (`WHEN`, `THEN`), and a scenario is what a test names.
- **From Kiro**, the sentence of a requirement, in the EARS notation: "WHEN the product leaves INT
  under ANSI, the kernel SHALL decline the batch."
- **From Spec Kit**, the last step: after the code, a fresh agent reads the spec and lists what is
  missing. It comes on top of the checks and replaces none.

**The owner's decision (31 December 2026):** files of our own in this form, from the start. None of
the three tools is installed.

### 2.7 Pictures

At levels 1 to 3 the picture carries the page, and the text explains the picture:

| level | pictures |
| :--- | :--- |
| 1. Overview | one map of Varka, whose parts are links to their pages; one row at a time beside eight at once, animated |
| 2. A query's path | the query travels through the map; the reader chooses where it declines and sees it go to Spark |
| 3. Parts | one figure for each part, showing how it works: the cache finding a kernel, a batch losing its nulls, a zone's table being read |
| 4. Expression | the lanes of one step, a number line of the domain with what is declined, a chart of the timings |
| 5 to 7 | the IR as a tree, with the same part marked in the code and the assembly (2.5) |

- **One visual language.** A lane, a mask, a null, a batch and a decline look the same on every
  page. A key on the first page shows them. Row A draws them, and the owner approves them before
  others use them.
- **Drawn from data where there is data.** The tree, the lanes and the charts are made by the
  generator, so they are records (2.6). A chart names the commit its timings were measured at. A
  domain that is one range is a number line; any other is shown as its condition.
- **Drawn by hand elsewhere**, as SVG in the repository: the map and the figures of the parts. Each
  lists the classes it shows, and a change to one of them fails a check until the figure is changed
  or marked as looked at.
- **For everyone.** Colour never carries a meaning alone, every figure has a text that says the
  same, dark mode works, and an animation has a still form and can be stopped.

### 2.8 The service behind the playground

*New on 1 January 2027, from the owner's answer (b) to question 4. This is a design at the plan's
level; row O writes its own before any code. What costs money or needs an account is the owner's and
is marked **open** at the end.*

**What a visitor gets.** The same page as for a documented expression, made at that moment for one
machine: Spark's tree, the IR, the class, the assembly with its marks, or the reason why the
expression declines. It names the CPU, the vector width, the JDK and the commit, as every listing
does (2.4). It shows no timing, since the machine is shared. Values are fed by the interpreter in
the browser (2.5) where it knows the nodes.

**What runs: the local tool of row G, and nothing else.** The service puts a front before it. So
there is one piece of code that turns an expression into a page, and the tool shows a fault first.

**An expression, not a query.** The input is one SQL expression over a fixed table: a column of each
type that Varka has, with fixed names. It passes four gates, each of which can only refuse:

1. *Size*: 1,000 characters, before anything reads it.
2. *The parser*: Spark's parser for one expression. No subquery, no window, no star. *Corrected on
   1 January 2027*: the parser is not free of work. It builds the value of each literal, and
   `1E500000000BD` makes it write out 500 million digits. So the tokens are checked first, and the
   parser has a limit of time (`VARKA-886.md` 2.1). The time zone that a visitor picks must be a
   name on the JDK's list.
3. *The allowed list*, **before names are resolved**: every node of the parsed tree must be of a
   kind on a list, and every function name one that `coverage.json` documents. So nothing that runs
   code or reads the system can be named, such as `reflect` or `java_method`, and nothing is found
   by name in a catalog. *A list of names alone would not do*: Spark's grammar lets an expression
   name the function, `IDENTIFIER('ref' || 'lect')(...)`, and the parsed tree then has no name to
   look at. So an `IDENTIFIER` clause and a parameter marker are refused as kinds. It has to be
   here and not later, because the analysis itself loads the class that `reflect` names. After the
   analysis every class of the tree is held against the list once more, and the count of nodes
   against a limit.
4. *Varka's own limits*: a kernel too large declines, as it does today.

*Constant folding computes parts of the expression while it compiles.* That is the one place where a
visitor's values run before a kernel does. The list of gate 3 is what keeps this harmless; the time
limit is what bounds it.

**Isolation.** Every request is taken to be hostile. The gates above are the first wall and not the
one to rely on, since a compiler and a JVM have faults.

- Each request runs in a machine or a sandbox **of its own that is thrown away afterwards**, with a
  JVM that was started before and has served nobody. No request can see another.
- **No network**, in or out, but for the one answer. No credential of any kind is in it: no token
  of GitHub, no key of the provider. The disk is read-only but for a small scratch in memory. The
  process has no rights and a fixed count of threads and processes together. *Corrected on 1
  January 2027*: this said that it starts no other process. The program in the sandbox starts the
  JVM, so that cannot be held; what is there to start, and how many, is limited (`VARKA-894.md`
  3.4).
- The service lives in an account that holds nothing else of the project. Whoever takes it over
  finds a public program and a public page.
- **The answer is data**: JSON of a fixed shape. The page writes it as text and never as HTML, so
  an expression with a tag in it is shown and not run. The page's content policy allows no other
  script.
- The image is built by a public workflow from a commit, has no tool that the job does not need,
  and is built again each week for the fixes of others. The base image is named by digest, so each
  week the digest is raised too (`VARKA-894.md` 3.3).

**Limits** (first values, to be set by row O's measurement):

| what | limit | what the visitor sees |
| :--- | :--- | :--- |
| time | 20 seconds, then the sandbox is killed from outside | "this took too long", and the local tool |
| the visitor's wait | 75 seconds at most; each layer inside waits less (`VARKA-894.md` 3.5) | "off" |
| memory | 2 GB for the sandbox, 1 GB for the JVM's heap | the same |
| answer | 1 MB; the program cuts its listing to fit (`VARKA-886.md` 3.3) | the answer with a shorter listing, and a note |
| at once | a fixed count of sandboxes, a short queue behind | "busy, try again in a minute" |
| one address | one question in flight, 10 requests a minute, 100 a day | "busy", or when it may go on |
| a day | 1,000 requests; part 894d sets it from the bytes of an answer (`VARKA-894.md` 6) | "off until tomorrow" |
| a month | a cap on traffic, held by the machine itself | "off" |

**The hot loop.** C2 compiles a kernel only after it has run warm, so the tool runs it over its own
rows until the listing is there. This is most of the 20 seconds, and why the time limit is not two.

**Abuse.** The service sends nothing to third parties and stores no text of a visitor for others to
read, so it is of no use for sending mail, for hosting or for attacks on others. What is left is
computing on our machine, which the time limit and the caps bound, and the front refuses an address
that goes on. *A link to a typed expression carries the text in the address itself*, behind the
`#`, which browsers do not send. So nothing is kept to make a link work. What is logged: time,
size, how it ended, and a count by address that is dropped after a day; never the text beside the
address. The page says so under its field; `VARKA-894.md` 3.6 has the text.

**Kept answers.** Answers are kept by the text and the commit, so a link that many people open
costs once. A new commit empties them, and after an hour each goes, since an expression may use
today's date. They are kept without an address and are not listed anywhere.

**When it is down**, or switched off, or over its cap:

- **Every documented expression works as before**, since its page never asks the service. A test
  loads the whole book with the service's address blocked.
- The field for a typed expression says that the service is off, and shows the command of the local
  tool. If the text is one that the book has recorded, it leads there, service or not.
- **Two ways to be off.** By hand: one setting of the static site, a commit of one line. By itself:
  over a cap the front refuses, and the page shows that it is off. And over its cap on traffic the
  machine falls silent, which the page shows in the same way. **A visitor must not be able to add
  to the bill.** *Changed on 1 January 2027*: this asked for a provider whose own limit on money
  stops the service. A machine at a fixed price, with a cap on its outgoing traffic below what the
  price includes, meets the same rule and is simpler. A provider that bills by use and has no such
  limit is not chosen.

Nobody is woken at night for it. It is a convenience, and the book promises nothing about it.

**What it costs, and who pays.** Two things cost: the machine, at a fixed price a month, and
somebody's hours each month for updates and for mail from the abuse address. The machine's size
follows from the sandboxes that wait ready, since a warm JVM of 1 GB waits whether anybody comes or
not. *No sum is given here*: row O brings the measured seconds and memory of a request, and with
them the offers of two providers. The owner of the project pays, or says who does.

**Open, for the owner. The first six before row P starts; the seventh is made from row P's own
report, before its last part:**

1. Which provider, and in whose name the account is.
2. The price a month of the machine, which is fixed, and who pays.
3. Which address the service has: one from the provider, or a name of ours. It needs a certificate.
4. Which address gets mail about abuse, and who reads it.
5. Which CPU it runs on. AVX-512 is what the project leads with, and costs more at some providers.
6. Who keeps it: updates, certificates, mail. Without a person it is not opened.
7. The day it opens, after the owner has read the report on security of rows O and P.

## 3. Rows

The table is one file a row under `rows/`, named by the row's number; `dev/varka_plan_rows.py table
m13` prints it and `row <n>` prints one row. A row file says what the row is done with. This
document names a row by its letter. *The sizes were set from the task plans on 1 January 2027*:
small is under 1,000 counted lines, medium under 2,000, large is more. Row H has a part that runs
early: its questions are written down before the pages of rows E and F (G7). The letters and the
numbers are:

| row | number | what | after | size |
| :--- | ---: | :--- | :--- | :--- |
| A | 880 | **One example through all levels**, the `hour(t)` of `WALKTHROUGH.md`, over a `TIME`. It measures 2.3 and shows the format, with the steps of 2.5 and the visual language of 2.7. Levels 5 to 7 of it are made again after milestone 11 | milestone 9 | medium |
| B | 881 | The generator: levels 4 and 5 from the spec files, the emit dump, the proofs and the results; step 1 of item 159 | A, L | large |
| C | 882 | Levels 6 and 7: the emitted class, links to source lines, assembly from three hosts | B, N | medium |
| D | 883 | The checks of G3: links, stale pages, a moved kernel, a figure whose class changed | B, C | medium |
| E | 884 | The overview, a query's path and the parts, with the map and the figures of 2.7 | A, B, H's first part, milestone 11 | medium |
| F | 885 | The texts of the deep set | C, D, E, H's first part | large |
| G | 886 | A local tool: any expression in, its pages out; step 2 of item 159. It is the engine of row O too, so it takes the gates of 2.8 and gives the answer in their fixed shape | J, N | large |
| H | 887 | The readers' test and the agents' test, and the fixes | first part: milestone 11; the rest: D, E, F, J, K, M | medium |
| I | 888 | The post, and the close. It does not wait for P, nor for O's last part: if the service is not open then, the book says "off", and G9 stays with the owner's choices | H, O but for its last part | small |
| J | 889 | The interactive page of 2.5: the steps, the marks across forms, the comparison | B, C, N | medium |
| K | 890 | Values in the browser: the interpreter of the IR and its check | B, J | large |
| L | 891 | The spec's form: a file for each class or family, ids on rules, the check that each id is named by a test, proof or pin; the coverage rows moved into it. | A, milestone 11 | large |
| M | 892 | The trial of G8: a new expression and a new lowering, spec first | D, L | medium |
| N | 893 | The links of 2.3: from a node to its SQL and to the line that emits it, and Spark's forms beside Varka's | A, milestone 11 | large |
| O | 894 | **The service of 2.8, built and attacked, and open to nobody.** The front with its queue, limits and kept answers; the sandbox image; the page's field and what it says when the service is off; a test for each limit and each wall, with an input made to break it, a function named by `IDENTIFIER` and a request that tries to switch the gates off among them; the seconds and the memory of a request; a security review by a fresh agent that built none of it; two offers of a machine at a fixed price, with the measured load. It runs on the builder's machine and on GitHub's runners, so it needs no account | G | large |
| P | 895 | **The service opened.** The account, the caps, the address, the log's rules, the abuse address and the person who keeps it, as the owner chose them. **Row O's tests of the walls and limits run again on the provider**, since the sandbox, the kernel, Docker and the network are the provider's there; both caps, on requests a day and on traffic a month, are tried with a low value; the agent's security review reads the provider's settings as the person who keeps the service copies them out. Then a week for invited readers, then the public; the switch tried in both ways | O; the owner's choices 1 to 6 of 2.8, and for its last part the seventh; its last parts: I | medium |

<!-- varka-task-table -->

### 3.1 What the task plans add up to

Counted lines as `dev/varka_msg_check.py size` counts them, estimated in each plan's section 8 or 9
on 1 January 2027; no part is over 1,000. Which row shows which goal is the table in `VARKA-888.md`
3.1.

| row | parts | lines | what blocks it, by its plan |
| :--- | ---: | ---: | :--- |
| A 880 | 3 | 1,990 | the close of milestone 9 |
| B 881 | 5 | 2,950 | 880, 891d; part b: row 653, part B |
| C 882 | 3 | 1,850 | 881c2, 893c |
| D 883 | 2 | 1,400 | 881, 882 |
| E 884 | 3 | 1,650 | 880, 881c2, 887a; milestone 11 |
| F 885 | 4 | 2,150 | 882c, 883b, 884a, 887a |
| G 886 | 3 | 2,540 | 889b, 893c |
| H 887 | 3 | 1,350 | part a: the close of milestone 11; parts b and c: 883, 884, 885, 889, 890, 892d |
| I 888 | 3 | 1,010 | 887c, 894c; part a only 883b, 884c, 885c |
| J 889 | 3 | 1,930 | 882c, 893c |
| K 890 | 4 | 3,100 | 881b, 882a, 889b |
| L 891 | 10 | 6,920 | 880; milestone 11; row 653, parts B and E |
| M 892 | 4 | 1,700 | 883a, 891e; 892a also the owner's word on G8 |
| N 893 | 3 | 2,100 | 880; milestone 11; part c: 881a |
| O 894 | 6 | 4,330 | 886c; parts a1, a2 and a3 only 886b |
| P 895 | 5 | 1,550 | 894d and the owner's choices 1 to 6; parts b and d: 888; part d: the seventh choice |
| **all** | **64** | **38,520** | |

## 4. Risks

- **It makes no query faster**, and may lose to rows that do. The milestone has no such rows.
- **The generated pages are many** and may slow the build. They are built apart from the tests, and
  a pull request makes only the pages it moved.
- **Milestones 11 and 12 change what is described.** So nothing but row A may start before
  milestone 11 closes. Row A is one page, and is made again in part after it.
- **The service is attacked.** It runs a compiler on text from strangers. The walls of 2.8 assume
  that every one before the last one falls. What is left to lose is one sandbox, thrown away. If
  row O's review finds a way out of the sandbox that cannot be closed, the service is not opened,
  and the owner decides again about question 4. *The review is an agent's alone*, by the owner's
  choice, so nobody with experience of attacks has looked; `VARKA-894.md` 5.5 says what stays
  unproven. And Docker comes from the part of Ubuntu's archive where no security updates are
  promised (`VARKA-895.md` 3.2).
- **The service costs money for as long as it runs**, after the milestone too. The price is fixed,
  and the switch is one line. If nobody uses it for three months, the owner is asked whether to
  stop it.
- **Somebody has to keep it.** A server gets old faster than a book: the machine's kernel first,
  then certificates and mail. The machine installs its updates by itself and goes off if they stop
  (`VARKA-895.md` 3.2). The owner names the person before row P (2.8), and without one it is not
  opened.
- **The interpreter of the IR is new code to keep.** It is built if the set uses 35 kinds of nodes
  or fewer. Else, or if row K costs too much, the page shows the lanes of recorded rows, and G6
  loses the reader's own values.
- **G2 may be out of reach** where C2 loses positions (2.3). Row A says so before anything is built
  on it.
- **A spec that nobody checks is worse than none**, because it is believed. A rule without a check
  is shown as open on its page and counted.
- **Figures by hand get old** as prose does. The check of 2.7 asks for a look, and cannot tell a
  good look from a quick one.
- **Moving over 1,500 rows into spec files** touches what every branch in flight edits. Many
  are made by functions, and some by hand in Scala, so it is no mechanical change. It is made when
  no other expression work is open.

## 5. Questions for the owner

**The owner answered all of them on 1 January 2027.** The answer stands under each; the options are
left as they were written.

1. **May row A start when milestone 9 closes?** (a) *Yes, as a trial of one page.* Recommended: it
   shows early whether the format works, and it is small enough to redo after milestone 11. (b) No,
   all of it after milestone 11.
   **Answer (1 January 2027): (a).** Row A may start when milestone 9 closes. The other rows wait
   for milestone 11.
2. **Where are the pages published?** (a) *On `vecbricks.github.io`, beside the posts.* Recommended:
   nothing new to run. (b) A site and a domain of its own.
   **Answer (1 January 2027): (a).** The pages are static files there. The service of 2.8 is a
   server and no page, so the two answers do not meet.
3. **Which language level?**
   (a) *Someone who has written Spark SQL and some Java; no SIMD knowledge assumed.* Recommended.
   (b) Engineers who know compilers.
   **Answer (1 January 2027): (a).** Spark SQL and some Java; no SIMD knowledge.
4. **May strangers type any expression into the public book?**
   (a) *No: the recorded expressions are public, and the local tool takes any other.* Recommended:
   no server, no cost and no risk. (b) Yes, by a hosted service: item 159's step 3 of
   `m10/SCOPE.md`, with limits on time and memory and someone to pay for it.
   **Answer (1 January 2027): (b).** 2.8 has the service, rows O and P build and open it, and G9 is
   the goal. The recorded book stays whole without it. What costs money or needs an account is open.
5. **When the code and the spec disagree, which one is wrong?**
   (a) *The code, unless vanilla Spark's answer sides with it; then the spec is fixed first, by a
   change of its own.* Recommended. (b) It is decided case by case, and the spec is then a guide
   and no source of truth.
   **Answer (1 January 2027): (a).** The code is wrong, unless vanilla Spark's answer sides with it.

### 5.1 Questions from the task plans

Asked on 1 January 2027.

**Answered by the owner on 1 January 2027, and the model's key on 2 January.** The answer also
stands under each question in its plan.

| question | where | answer |
| :--- | :--- | :--- |
| May CI install the package `markdown`? | 881, 10 | **yes**, against the recommendation: one version, named with its digest; the pages' rules are checked by test |
| May the book load fonts from Google? | 880, 10.2 | no: the fonts of the posts, Literata, Source Sans 3 and JetBrains Mono, **kept on our own site** |
| May a row of the deep set stay under G2's number? | 882, 10 | yes, each with a written reason |
| May a listing be marked old, in place of a new capture at once? | 883, 10 | yes, and none in a release |
| Is the interpreter worth its keep? | 890, 10 | built if the set uses 35 kinds of nodes or fewer |
| May G8 say "seen to fail" in two ways? | 892, 10.1 | yes: a planted fault counts for a rule that already holds |
| Does every later change go spec first? | 892, 10.2 | only one that adds or changes a promise |
| May the lead cut the fonts to the letters we need with `fonttools`? | 880, 10.3 | yes; the cut Source Sans 3 is renamed, as its licence asks |
| Is a plain container enough? | 894, 10.1 | no: gVisor, tried first in 894a1 |
| Where does gVisor's `runsc` come from? | 894, 10.3 | gVisor's own source, pinned to a release and raised each week |
| Who reviews the security? | 894, 10.2 | **a fresh agent only, no person**, against the recommendation |
| May the machine run nginx, certbot and Docker? | 895, 10.8 | yes, **all three from Ubuntu's own archive**, against the recommendation |
| Whose key pays for the questions to a model, and up to what? | 887, 10.2 | **a new key for this alone, with a limit of 20 dollars** (2 January 2027); deleted after its last use in 888b, which row 888 owns |

**Still open.** Each plan assumes the recommended answer until the owner gives one.

| question | where | needed before | recommended |
| :--- | :--- | :--- | :--- |
| Which drawing style has the book? | 880, 10.1 | 880c goes on | straight lines, seen on a sheet with two candidates |
| Which of two maps? | 884, 3.2 | 884a goes on | none yet: seen on a sheet |
| Who are the three readers? | 887, 10.1 | a month before 887b | three people whom the owner knows from Spark |
| The seven choices of 2.8 | 895, 10 | 895a1; the last, the day, 895d | there, one by one |
