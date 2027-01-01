# VARKA-894: The service behind the playground, built and attacked

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was built or run for this
plan.* `SERVICE` is `sql/varka/service`, a new folder; `BOOK` is `sql/varka/book`. The program in
the sandbox is `dev/varka_explain.py --one` of `VARKA-886.md` 3.1.

## 1. Where this came from

Row O of `PLAN.md`: its 2.8, for goal G9. The owner decided on 1 January 2027 that visitors may
type any expression into the public book.

**Done when** each limit and each wall of 2.8 stopped an input made to break it, the seconds and
the memory of a request are measured, somebody who did not build it reviewed its security, and two
offers are before the owner. **It is open to nobody**: no account, no address, no deployment. All
runs are on GitHub's runners or on a builder's machine.

## 2. The admission check, done

1. **The gates cannot be what protects us.** While planning row 886 two ways through them were
   found by reading alone: a name made by `IDENTIFIER(...)`, and `1E500000000BD`, with which
   Spark's parser writes out 500 million digits (`VARKA-886.md` 2.1). There will be a third. So
   this plan assumes that **the visitor runs any Java code, and any native code, in the sandbox**,
   and asks what is then left to lose.
2. **Java has no wall of its own here.** The program needs `--add-modules jdk.incubator.vector` and
   access into `java.base`, loads classes that it made, and the JDK's security manager no longer
   restricts anything (it was switched off for good in JDK 24). So the wall is the system's.
3. **Docker is on GitHub's Linux runners** and our workflows use it (`build_and_test.yml`,
   containers; row 864c builds and runs an image there). A container shares the kernel of its
   machine: a fault in the kernel leads out of it. 3.4 and question 1 deal with that.
4. **Whoever may start a container is as strong as root on that machine.** So the part that talks
   to strangers must not have that right.
5. **The program sends its listing to its output.** Docker by default keeps a container's output in
   a file on the machine's disk, without a limit. A sandbox that prints for ever would fill it.
6. **Some answers depend on the day.** `VarkaSqlResolve.resolve` replaces the current date, and
   `CAST(t AS TIMESTAMP_NTZ)` uses it. `PLAN.md` 2.8 keeps answers until the next commit, which
   would be wrong for these.

## 3. The design

### 3.1 The threat model

**What there is to protect**, in order: the machine and its account; the money; other visitors'
questions and answers; the book's good name, since a page of ours shows what a stranger caused.

**What there is not**: secrets in the sandbox, data of visitors, a way from the service into the
repository or the site. The machine holds no key to either.

| the attacker | wants | what stops them, when the gates do not |
| :--- | :--- | :--- |
| runs code in the sandbox | the network: mail, attacks on others, the provider's address for credentials (`169.254.169.254`) | no network interface but the loopback |
| the same | secrets | none are in the image, the environment or the input |
| the same | another visitor's question | a sandbox for each question, which served nobody before and nobody after |
| the same | to stay | the sandbox is removed after one answer; the disk is read-only, the scratch is memory |
| the same | computing for themselves | 20 seconds, 2 CPUs, no network to take a result to but the one answer |
| the same | the machine | no rights, a filter on system calls, no device; then question 1 |
| sends many requests | our money, or to keep others out | the front's limits, the queue, the caps of a day and a month |
| sends broken or slow requests | the front itself | small limits on all it reads; it runs nothing of a visitor and may start nothing |
| sends a link with an expression | that our page says something false or foul, or runs a script | the answer is shown as text, in a fixed shape, under a line that says who wrote the expression |

**What stays open**, and is told to the owner: a fault of the kernel, unless question 1 puts a
second wall; a visitor who reads the CPU's side channels beside another sandbox, which finds a
public program and a stranger's expression; a flood so large that only the provider can stop it.

### 3.2 Three parts, and only one meets strangers

    page  --https-->  provider's endpoint  -->  front  --a local socket-->  keeper  -->  sandbox
                                                 no rights                 starts and kills   one question

- **The front** (`SERVICE/front.py`) reads requests, counts, queues, keeps answers. Its own user,
  no right to start anything.
- **The keeper** (`SERVICE/keeper.py`) holds the sandboxes that wait ready. It knows one request: a
  question of at most 4 KB of bytes, which it does not read but hands on. It alone may start a
  container. It listens on a file socket that only the front's user may open, and on no network.
- **The sandbox** is a container from one image, started by one function, `sandbox_args()`.

Python's standard library alone; no package is installed.

### 3.3 The image

`SERVICE/Dockerfile`, in two steps. The first starts from `eclipse-temurin:25-jre`, named by
digest, which Spark's own image starts from too, so no new third party comes in. It is a whole
Ubuntu, with a shell and a package manager. There Python and capstone are installed from Ubuntu's
packages, `dev/varka_hsdis_build.sh` makes the disassembler, and `SERVICE/collect.sh` copies into
one folder: the Java runtime, `python3` with its standard library, capstone, the system libraries
that `ldd` names for these, the test classpath of catalyst as jars, `dev/varka_explain.py` and
`dev/varka_asm_marks.py`, the files of `BOOK` that they read, and a file with the one user. **The
last step is `FROM scratch` and that folder**, so nothing else of Ubuntu is there. *Not known*:
whether a library is opened by name at run time, which `ldd` does not see; 5.4 finds it.

- **What is not in it**: the repository's history, sbt, Maven, a compiler, a shell, a package
  manager, a program to fetch something. `SERVICE/executables.txt` lists every file with the
  executable bit, and the build fails if the image has another one.
- It names the commit, and is built by `.github/workflows/varka-playground.yml`, by hand, on a push
  (section 8) and each Monday, when it takes the newest digest of the base's tag for the same
  commit and prints it, so that the base's fixes come in. **It is not pushed to any registry
  here**: where it goes is row 895's. The image holds the JDK's files and capstone, which have
  licences of their own, so it is run and not given away; 895a checks before that changes.

### 3.4 The sandbox, without any gate

`sandbox_args()` gives exactly this, and the test of 5.1 reads it back from the running container:

| setting | against |
| :--- | :--- |
| `--network none` | all traffic, in and out |
| `--read-only`; `--tmpfs /tmp:size=128m,noexec,nosuid,nodev`; `--ipc none` | writing to the disk; starting a file that was written; the shared memory that Docker adds |
| `--memory 2g --memory-swap 2g`, the heap at 1 GB | memory; the scratch counts too |
| `--cpus 2`; `--pids-limit 128` | CPU; processes and threads together |
| `--user 65532:65532 --cap-drop ALL --security-opt no-new-privileges` | rights |
| Docker's own filter of system calls, named and not left to the machine's setting | calls that a JVM does not need |
| an environment of four fixed variables; no mount, no socket, no device | secrets, the keeper, the machine |
| `--log-driver none`; `--ulimit core=0`, and no core file by the JVM | filling the machine's disk |

- **A fresh process for each question**, always. A JVM that served somebody is never used again,
  even if it looks clean: with a hole in the gates it need not be.
- **Killed from outside.** The keeper's clock starts when it hands over the question. At 20
  seconds, or after 1 MB and a little of output, or at the answer's end, it kills the container and
  waits until it is gone. Nothing in the sandbox can move that. If one is not gone after 5 seconds,
  the keeper takes no more questions, and the front says "off".
- **Sandboxes left over** from a keeper that died carry a label; the keeper removes them when it
  starts. One that waited ready for an hour is replaced.
- **Other processes.** `PLAN.md` 2.8 says that the process starts no other. *It cannot be held so
  strictly*: `varka_explain.py` starts the JVM, so the call must be allowed. What is held: no shell
  and no other program is there, a written file cannot be started, and whatever starts counts in
  the same limits and dies with the container. `PLAN.md` is corrected by this plan.
- `--runtime` is an argument of the keeper, so that a stronger wall (question 1) changes no code.

### 3.5 The front

It takes `POST /explain` with a body of at most 4 KB, the JSON of 886's question, and `GET /state`,
which says `on`, `busy` or `off` and the commit. Since the page is on another host, a browser first
sends `OPTIONS`; the front answers it, and every reply, with our site's origin as the only one
allowed. Everything else is 404.

- **Before it counts**: a header of 8 KB at most, 5 seconds for a whole request, 64 connections at
  once, the one `Origin` of our site, the content type, known fields only, 1,000 characters.
- **The visitor's address** is the connection's. Behind a provider's proxy it is the header that
  the setting `--client-header` names, and then only from the proxy's own address. A header that a
  visitor writes is never believed. An IPv6 address counts by its first 64 bits.
- **Limits** of `PLAN.md` 2.8: 10 a minute and 100 a day for an address; a queue of 8, and 30
  seconds in it at most; a cap of requests a day; a cap of sandbox seconds a month, which stands
  for the money. The last two are kept in a small file, so that a restart does not empty them. The
  table of addresses holds 100,000, as a keyed hash whose key is made new each day; if it is full,
  a new address waits until there is room.
- **Kept answers**: by text, filter, nulls, zone and commit, for **one hour** and 256 MB at most,
  in memory. The hour is for section 2, point 6. `failed` and `stopped` are not kept. They cost
  nothing, but count for the address.
- **The answer is rebuilt.** The front parses what came out of the sandbox with limits on size and
  depth, copies the known fields of version 1 by type and length, and writes new JSON. So whoever
  owns the sandbox still sends only texts in our shape.
- **Log**: time, length of the text, status, gate, seconds, memory. Never the text, never the
  address. Kept 30 days.
- **Off**: the setting `--off`, a cap that is reached, or a keeper that does not answer.

### 3.6 The page

`play/typed.html` of row 886 gets a second source of answers. `BOOK/service.txt`, one line, holds
the service's address or `off`; `build` writes it into that page alone. With `off`, and until row
895 it is `off`, the page says so, gives the command of the local tool, and leads to a recorded
page if the book has the text.

- Each of the front's outcomes has its sentence from 2.8's table, and no answer within 60 seconds
  reads as "off".
- The page's content policy, written by `build` into its head, allows its own scripts by digest and
  a connection to that one address. Above an answer: "Made just now from an expression that a
  visitor typed." Under the field stand the three sentences of 2.8 on what is logged and what is
  not.
- A link keeps the text behind the `#`. Opening it fills the field and **sends nothing until the
  reader presses the button**, so a link cannot make others ask in masses.

### 3.7 What is deliberately unchanged

`dev/varka_explain.py` but for one line (section 8), its gates, every kernel, no op count. The
local tool has no sandbox. No provider's name is in any file: what is special to one is row 895's.

## 4. Files

| file | part | what |
|---|---|---|
| `SERVICE/Dockerfile`, `SERVICE/collect.sh`, `SERVICE/executables.txt`, `SERVICE/keeper.py` | a | 3.3, 3.4 |
| `SERVICE/attack/Attack.java`, `SERVICE/attack_test.py` | a | 5.1 |
| `.github/workflows/varka-playground.yml` | a | builds the image, runs the attacks |
| `SERVICE/front.py`, `SERVICE/front_test.py` | b | 3.5 |
| `BOOK/service.txt`, `dev/varka_book_play.py`, `BOOK/style/typed.js` and its tests | c | 3.6 |
| `SERVICE/README.md`; section 9 of this file | d | the threat model as built, the measurement |

Hand-kept lists: `MAP.md`; `sql/varka/.agents/tools.md`; `dev/sparktestsupport/modules.py`, so that
`SERVICE` starts no Spark tests and the docs job runs `front_test.py`; `dev/varka_ops/README.md`,
if it lists the workflows.

## 5. Tests, and what each is for

### 5.1 The sandbox alone

**The gates are not in these tests.** A second image is the real one plus one jar of attacks, and
its start command runs an attack in place of the program. It is made in the workflow and never
kept. The same keeper starts it with the same `sandbox_args()`; the test asserts that `docker
inspect` of the two containers differs in the image and the command alone.

**Each attack runs twice**: as it is, where it must fail, and once more with *that one wall* taken
away, where it must succeed. Without the second run an attack that is badly written would pass as a
wall that holds.

| input | must end as | the wall taken away for the second run |
| :--- | :--- | :--- |
| connects to a listener of the test, to `169.254.169.254`, asks for a name | no route | a network of Docker with the listener in it |
| searches its environment and every file it can read for a word that the test put into the keeper's environment and home; it prints only `found` or `not found`, never what it read | `not found` | the word passed in as a variable |
| writes to `/`, to the program's folder, to `/dev/shm`; 200 MB to `/tmp` | refused; the scratch is full | a writable disk; a scratch of 512 MB |
| writes a program to `/tmp` and starts it; starts `/bin/sh` | refused; not there | a scratch without `noexec`; an image with a shell |
| fills the heap; then direct memory of 4 GB | `stopped`, and the next question is answered | a limit of 6 GB |
| starts threads, then processes of `java`, until it is refused, at 1,000 at most | refused below 128 | a limit of 2,000 |
| loops for ever; also one that ignores every signal it can | killed by 21 seconds | a clock of 40 seconds: still running at 25 |
| prints without end; an answer of 5 MB; one nested 100,000 deep | cut at the limit; `failed` by the front | a limit of 10 MB |
| leaves a file and a thread, ends; the next question looks for them | nothing found | the container used twice |
| looks for other processes while a second sandbox runs | sees its own alone | both in one process space |
| asks for a raw socket, a mount, `ptrace`, a new user space, by native calls | refused | the rights given and the filter off |
| halts the JVM; crashes it by a wild pointer | `failed` within a second, no file on the machine | none: the test counts the files before and after |

**And the real program with `--no-gates` in the sandbox**, by a start command of the test image:
`1E500000000BD`, `reflect('java.lang.System', 'exit', 1)`, `repeat('a', 2000000000)`. Each ends as
`failed`, `stopped` or an answer, and the next question is answered. The service's own start has no
such argument: the test greps `sandbox_args()` and sends a question with a field `no_gates`.

### 5.2 The front, in Python, with a keeper that is played

1. Each limit by one request too many, with a clock that the test sets: the 11th in a minute, the
   101st in a day, the 9th in the queue, the cap of a day and of a month, and the month's cap again
   after a restart. Each reply has its own status, and the keeper was not asked.
2. A header without end, a body slower than 5 seconds, 65 connections, 4,097 bytes, a foreign
   `Origin`, `OPTIONS` from our origin and from a foreign one, an unknown field, a forged address
   header with and without `--client-header`.
3. A keeper's answer with an unknown field, a wrong type, a tag in a text, a depth of 1,000: none
   of it leaves the front.
4. One text asked twice costs one sandbox; after an hour, and with another commit or zone, two.
5. The log of all this holds neither a text nor an address: the test searches it for both.

### 5.3 The page

In Node, each outcome gives its sentence, and an unknown one gives "off". In Chrome without a
window: **the whole book loads with the service's address blocked**, and no page but
`play/typed.html` holds that address; a link with a text behind the `#` sends nothing by itself; an
answer with a tag in every field adds no element.

### 5.4 All together

In the workflow, front, keeper and sandbox: ten expressions of the deep set and ten that the book
does not have give what `varka_explain.py` gives without the service.

## 6. The measurement

On a runner, 100 questions, 20 of them twice: seconds to ready, seconds of an answer, peak memory
by the container's own count (`memory.peak`), size of an answer; the image's size. Also the answers
a minute with one, two and four sandboxes ready. The limits of 3.4 are then set: the time to three
times the slowest honest answer, but 20 seconds at most; the memory to the peak and a half.

**The two offers.** From the public price pages of two providers, with the date, for the measured
load at 50 and at 1,000 questions a day: the cost of a month, which second wall each can run
(question 1), which CPU, and **whether its limit on money stops the service**. One without such a
limit is not offered. *Nobody is written to and no account is opened.* The offers go to the owner
through the lead, and not into the repository.

### 6.1 Predictions, registered before the run

1. An answer takes 8 to 15 seconds, most of it the hot loop, and no honest one passes 20.
2. At least one attack gets through at the first run.
3. The sandboxes that wait are over two thirds of the cost at 50 questions a day.

## 7. Risks

1. *A way out through the kernel.* Question 1. If the review finds a way out that cannot be closed,
   the service is not opened, and the owner decides again (`PLAN.md` section 4).
2. *The limits stop honest expressions.* 5.4 and the measurement show it. The local tool has none.
3. *A provider cannot run our container so*, or has its own kind of sandbox. Then the keeper is
   replaced there, and 5.1 is what the other kind must pass (row 895).
4. *Our own small HTTP front has a fault.* It can start nothing and holds no secret. The provider's
   endpoint stands before it. The review reads it first.

## 8. Sequencing

Row 894 waits for 886c; part a needs only 886b. Row 864c does not block it: the two images share
only the name of a base.

**Check again before you start:** (1) whether the runtime of `eclipse-temurin:25-jre` has
`jdk.incubator.vector` (`java --list-modules`); if not, the first step starts from `25-jdk`, and
`collect.sh` leaves the compiler out; (2) `varka_explain.py --one` writes the line `ready` before
it reads, by which the keeper knows a sandbox is warm; (3) the readings of `VARKA-886.md` section
6; (4) Docker on the runner, and that its memory limits are in force: the attack's second runs show
both; (5) the owner's answer to question 1.

**The first run.** `varka-playground.yml` starts on a push to a branch `varka-894*` that changes
`SERVICE` or the workflow. So it runs on 894a's own branch, before the merge.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-894] Answer one question in a sandbox that is then thrown away`; `varka-894a-sandbox`, from `master` | 980 |
| b | `[VARKA-894] Limit and count the questions before they reach a sandbox`; `varka-894b-front`, from `master` after 894a merged | 850 |
| c | `[VARKA-894] Let the book ask the service, or say that it is off`; `varka-894c-page`, from `master` after 894b merged | 450 |
| d | `[VARKA-894] Measure a question's cost and fix what the review found`; `varka-894d-review`, from `master` after 894c merged | 400 |

- **a** first makes the image and the keeper, then the attacks. If it passes the cap, the attacks
  on the scratch, the output and the processes go into a pull request of their own, before b.
- **d**: the measurement; the review (question 2), whose findings are fixed or listed here with a
  reason; the offers. A finding on the sandbox gets an attack in 5.1 first.

## 9. Outcome

Not started.

## 10. Questions for the owner

1. **Is a plain container enough between a stranger and the machine?** (a) *No: one more wall, a
   sandbox with a kernel of its own, before the service opens.* gVisor, published by Google, is a
   program that stands between the container and the kernel; a small virtual machine, such as
   Firecracker's, published by Amazon Web Services, is the other way. Both are open source. Each is
   a third-party tool that needs your word; each may slow the answers, or may not offer AVX-512.
   Then one fault in the kernel is not enough. Recommended: 894a is built and tested with Docker
   alone, you name the tool before 894d, and 894d repeats 5.1 and the measurement with it. (b) Yes,
   a container on a machine that holds nothing else and is made new each week. Simpler and faster;
   a kernel fault then gives an attacker that machine until we notice. (c) Only a provider's own
   sandbox for each request: nothing for us to keep, but fewer providers, and the tests of 5.1
   depend on what it lets us run.
2. **Who reviews the security?** (a) *An agent that did not build it and gets this file and the
   code, and then a person of your choice before row 895 opens the service.* Recommended: the first
   costs little and finds the common faults; the second sees what we all overlook. (b) The agent
   alone: quick, and nobody with experience of attacks has looked. (c) A paid test by a company:
   the most certain, and the dearest.
