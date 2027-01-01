# VARKA-894: The service behind the playground, built and attacked

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was built or run for this
plan.* `SERVICE` is `sql/varka/service`, a new folder; `BOOK` is `sql/varka/book`. The program in
the sandbox is `dev/varka_explain.py --one` of `VARKA-886.md` 3.1.

## 1. Where this came from

Row O of `PLAN.md`: its 2.8, for goal G9. The owner decided on 1 January 2027 that visitors may
type any expression into the public book.

**Done when** each limit and each wall of 2.8 stopped an input made to break it, the seconds and
the memory of a request are measured, somebody who did not build it reviewed its security, and two
offers of a machine at a fixed price are before the owner. **It is open to nobody**: no account, no
address, no deployment. All runs are on GitHub's runners or on a builder's machine.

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
   `CAST(t AS TIMESTAMP_NTZ)` uses it. An answer that is kept until the next commit would be wrong
   for these.

7. **There is a working example.** Compiler Explorer (godbolt.org, BSD-2-Clause) runs strangers'
   code for the same purpose. I read its settings at `d6b4f2b` and those of its machines at
   `b4699c4`, and took no code. Its sandbox for compilers (`etc/nsjail/compilers-and-tools.cfg`)
   has the same limits by kind as 3.4: no network, 1.25 GB, 72 processes, one CPU, a scratch in
   memory with `noexec`. It has no filter of system calls, which we have. It lets no program open
   an IPv4 or IPv6 socket, which we take over (3.4). `lib/exec.ts` cuts the output at 1 MB unless
   told otherwise. **Its machines switch `apport` off and set `core_pattern` to `core`**, and
   refuse to start with a pattern that pipes (`setup-common.sh:90`, `start-support.sh:283`), for
   the reason in 3.4. On money it has alarms (`terraform/cloudwatch.tf`) and no stop that I found;
   we want a fixed price.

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
| sends many requests | to keep others out, or traffic that we pay for | one question in flight and a few connections for an address, the queue, the cap of a day; row 895's cap on traffic. The machine has a fixed price |
| sends broken or slow requests | the front itself | small limits on all it reads; it runs nothing of a visitor and may start nothing |
| sends a link with an expression | that our page says something false or foul, or runs a script | the answer is shown as text, in a fixed shape, under a line that says who wrote the expression |

**What stays open**, and is told to the owner: a fault of the kernel, unless question 1 puts a
second wall; a visitor who reads the CPU's side channels beside another sandbox, which finds a
public program and a stranger's expression; somebody with many addresses, who can fill the queue
until the day's cap; a flood so large that only the provider can stop it.

### 3.2 Three parts, and only one meets strangers

    page  --https-->  proxy (row 895)  --> front --a local socket--> keeper --> sandbox
                                            no rights               starts,   one question
                                                                    kills

- **The front** (`SERVICE/front.py`) reads requests, counts, queues, keeps answers. Its own user,
  no right to start anything. It speaks plain HTTP on the loopback address; the proxy for https
  before it is row 895's.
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
  commit and prints it, so that the base's fixes come in. **The image is not pushed or uploaded**:
  it holds the JDK's files and capstone, which have licences of their own. The workflow uploads the
  jars alone, of Spark, of its dependencies and of the attacks, and prints their SHA-256. From
  these and the same commit anybody can build both images with Docker and without sbt, and row 895
  does.

### 3.4 The sandbox, without any gate

`sandbox_args()` gives exactly this. `SERVICE/sandbox_expected.json`, written by hand, says what
`docker inspect` must answer for it, and 5.1 compares:

| setting | against |
| :--- | :--- |
| `--network none` | all traffic, in and out |
| `--read-only`; `--tmpfs /tmp:size=128m,nr_inodes=1000,noexec,nosuid,nodev`; `--ipc none` | writing to the disk; starting a file from the scratch; the shared memory that Docker adds |
| `--memory 2g --memory-swap 2g`, the heap at 1 GB | memory; the scratch counts too |
| `--cpus 2`; `--pids-limit 128` | CPU; processes and threads together |
| `--user 65532:65532 --cap-drop ALL --security-opt no-new-privileges` | rights |
| `--security-opt seccomp=builtin`, named and not left to the machine's setting | system calls that a JVM does not need |
| `--security-opt apparmor=varka-sandbox`, our own profile | mounts, and every socket but those between local processes |
| an environment of four fixed variables; no mount, no socket, no device | secrets, the keeper, the machine |
| `--ulimit nofile=1024` | open files without end |
| `--log-driver none`; `--ulimit core=0` | filling the machine's disk |

- **A fresh process for each question**, always. A JVM that served somebody is never used again,
  even if it looks clean: with a hole in the gates it need not be.
- **Killed from outside.** The keeper's clock starts when it hands over the question. At 20
  seconds, or after 1 MB and a little of output, its two streams counted together, or at the
  answer's end, it kills the container and waits until it is gone. Nothing in the sandbox can move
  that. If one is not gone after 5 seconds, the keeper takes no more questions, and the front says
  "off".
- **If the keeper itself dies or hangs**, its clock is gone, and Docker has none for a container.
  So the system's service manager ends the sandboxes. `SERVICE/varka-keeper.service` has a watchdog
  of 10 seconds, which the keeper must touch, and which kills at once (`WatchdogSignal=SIGKILL`),
  since a keeper that hangs answers no politer signal; a command after each end of the keeper,
  `keeper.py --sweep`, that removes every container with our label; and a restart, three times in
  ten minutes at most. After that it stays off.
- **A sandbox that waited ready for an hour** is replaced.
- **Other processes.** `PLAN.md` 2.8 says that the process starts no other. *It cannot be held so
  strictly*: `varka_explain.py` starts the JVM, so the call must be allowed. What is held: no shell
  and no other program is there, and whatever starts counts in the same limits and dies with the
  container. *`noexec` is no wall*: code that is in already can start a program from memory
  (`memfd_create`). It only makes the first step harder. `PLAN.md` is corrected by this plan.
- **No socket but a local one.** `--network none` takes the network away and leaves the kernel's
  network code within reach: a program can still open a socket and look for a fault there.
  `SERVICE/apparmor/varka-sandbox` is a short profile: files, signals and mounts as in Docker's
  own, and of the network `unix` alone. AppArmor asks where the kernel makes the socket, so a
  32-bit program does not get around it, as it could with a filter of system calls. *Not known*:
  whether Spark or the JDK opens such a socket while it compiles, for the host's name say; 5.4
  shows it. With gVisor the sandbox does not reach the machine's network code at all.
- **A crash must not reach the machine.** `--ulimit core=0` stops a core file, but Linux ignores it
  where `/proc/sys/kernel/core_pattern` starts with `|`: then the kernel starts that program as
  root, outside of every container, and gives it the dead process's memory (`core(5)`). Ubuntu's
  `apport` sets it so at every boot. So it must be the plain word `core`. The workflow sets it with
  `sysctl`. Row 895's machine also switches `apport` off, since it would set the pattern back.
- **The keeper checks at every start, and refuses to run if one is wrong**: `core_pattern` is
  `core`; the profile is loaded; the runtime is the one in the settings; its own files belong to
  root, and nobody else may write them; its sandboxes at 2 GB each and 1 GB for the rest fit into
  the machine's memory; a container started now equals `sandbox_expected.json`. Then it asks
  `hour(t)` once. **There is no warning with which it starts all the same**: nobody reads the log
  at night.
- `--runtime` is an argument of the keeper. With gVisor (question 1) it is `runsc`, and no code
  changes. A small virtual machine is not a runtime of Docker and would need another keeper.

### 3.5 The front

It takes `POST /explain` with a body of at most 4 KB, the JSON of 886's question, and `GET /state`,
which says `on`, `busy` or `off` and the commit. Since the page is on another host, a browser first
sends `OPTIONS`; the front answers it, and every reply, with our site's origin as the only one
allowed. Everything else is 404.

- **Before it counts**: a header of 8 KB at most, 5 seconds for a whole request, 64 connections at
  once and **4 for one address**, the one `Origin` of our site, the content type, known fields
  only, 1,000 characters.
- **The visitor's address** is the connection's. Behind a proxy it is the header that the setting
  `--client-header` names, and then only from the proxy's own address. All connections are then the
  proxy's, so the 4 for an address and the slow requests are its work (`VARKA-895.md` 3.2). A
  header that a visitor writes is never believed. An IPv6 address counts by its first 64 bits.
- **Limits** of `PLAN.md` 2.8: 10 a minute and 100 a day for an address, and **one question in
  flight**, since ten of 20 seconds each minute would keep three sandboxes busy. In flight is from
  the queue until the sandbox is gone, also if the visitor hangs up before. A second one gets
  "busy" and is not queued. **A question whose visitor has gone is dropped when its turn comes**,
  before it takes a sandbox; one that already runs is finished, and its answer kept. A queue of 8,
  and 30 seconds in it at most. A cap of requests a day, kept in a small file, so that a restart
  does not empty it. *No cap here stands for money*: the machine has a fixed price, and its traffic
  is capped by row 895. The table of addresses holds 100,000, as a keyed hash whose key is made new
  each day; if it is full, a new address waits until there is room.
- **Each layer waits longer than the one inside it**, so that the visitor reads our sentence and
  not the error of the next layer: the sandbox 20 seconds; the front 55, which are 30 in the queue,
  20, and 5 until the sandbox is gone; the proxy 65 (`VARKA-895.md` 3.2); the page 75. Compiler
  Explorer's notes tell of three layers at 60 seconds each, where chance decided which of three
  errors a visitor saw. The four numbers stand in one file, `SERVICE/limits.json`, which the
  keeper, the front and the page's `build` read, and with which 895's test compares the proxy's
  text.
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

- Each of the front's outcomes has its sentence from 2.8's table, and no answer within 75 seconds
  reads as "off". A limit that was hit is named, with what helps: "This took longer than 20 seconds
  and was stopped. The same program on your own machine has no limit", and its command.
- The page's content policy, written by `build` into its head, allows its own scripts by digest and
  a connection to that one address. Above an answer: "Made just now from an expression that a
  visitor typed." **Under the field stands what happens to the text**: "Your expression is sent to
  our machine. It stays there in memory with its answer for up to one hour, so that the same
  question is answered at once, and is not written to a disk or a log. We log the time, the length,
  how it ended and what it cost, for 30 days, without your address; addresses are counted for a
  day, in a form that cannot be read back. The company that rents us the machine may keep its own
  records of connections." The hour and the 30 days come from `limits.json`. Row 895 adds whom to
  write to.
- A link keeps the text behind the `#`. Opening it fills the field and **sends nothing until the
  reader presses the button**, so a link cannot make others ask in masses.

### 3.7 What is deliberately unchanged

`dev/varka_explain.py` but for one line (section 8), its gates, every kernel, no op count. The
local tool has no sandbox. No provider's name is in any file: what is special to one is row 895's.

## 4. Files

| file | part | what |
|---|---|---|
| `SERVICE/Dockerfile`, `SERVICE/collect.sh`, `SERVICE/executables.txt`, `SERVICE/keeper.py`, `SERVICE/limits.json`, `SERVICE/varka-keeper.service`, `SERVICE/apparmor/varka-sandbox`, `SERVICE/sandbox_expected.json` | a1 | 3.3, 3.4 |
| `SERVICE/attack_test.py` | a1, a2 | 5.1: the settings in a1, the attacks in a2 |
| `SERVICE/attack/Attack.java`, `SERVICE/attack/setuid_id.c`, `SERVICE/attack_expected.tsv` | a2 | 5.1 |
| `.github/workflows/varka-playground.yml` | a1, a2 | builds the image, uploads the jars, runs the attacks |
| `SERVICE/front.py`, `SERVICE/front_test.py` | b | 3.5 |
| `BOOK/service.txt`, `dev/varka_book_play.py`, `BOOK/style/typed.js` and its tests | c | 3.6 |
| `SERVICE/load_test.py`; `SERVICE/README.md`; section 9 of this file | d | the threat model as built, the measurement |

Hand-kept lists: `MAP.md`; `sql/varka/.agents/tools.md`; `dev/sparktestsupport/modules.py`, so that
`SERVICE` starts no Spark tests and the docs job runs `front_test.py`; `dev/varka_ops/README.md`,
if it lists the workflows.

## 5. Tests, and what each is for

### 5.1 The sandbox alone

**The gates are not in these tests.** A second image, the target `attack` of the same `Dockerfile`,
is the real one plus one jar of attacks and a program `setuid-id`, owned by root with the setuid
bit, that prints its user. Its start command runs an attack in place of the program. The same
keeper starts it with the same `sandbox_args()`.

**First the settings, against a file.** `docker inspect` of the real container and of the attack
container are each compared with `sandbox_expected.json`, and not with each other, since a setting
that is gone would be gone in both. Compared are the user, the environment, the mounts and the whole
`HostConfig`. Fields that may differ are listed in the file, each with its reason. *Planted:* each
setting of 3.4 taken out of `sandbox_args()`, one at a time; each must fail here.

**Then the attacks. Each runs twice**: as it is, where it must fail, and with the arguments of the
last column, where it must succeed. Without the second run an attack that is badly written would
pass as a wall that holds. Where two walls stand behind each other, both runs take the other one
away, so that one is tested. `SERVICE/attack_expected.tsv` says for each attack and run how it must
end. One that ends otherwise, or did not run, fails.

| wall | input | must end as | second run |
| :--- | :--- | :--- | :--- |
| `--network none` | connects to a listener of the test | no route | `--network <the listener's>` |
| no secrets | searches its environment and every file it can read for a word that the test put into the keeper's environment and home; prints only `found` or `not found` | `not found` | `--env` with the word |
| `--read-only` | both runs with `--user 0:0`: writes to `/` and to the program's folder | refused | without `--read-only` |
| `--user` | both runs without `--read-only`: writes to `/` | refused | `--user 0:0` |
| `--ipc none` | writes to `/dev/shm` | not there | `--ipc private` |
| size of the scratch | writes 200 MB to `/tmp` | full at 128 | `size=512m` |
| `noexec` | starts a copy of `python3` from `/tmp` | refused | the scratch with `exec` |
| `--memory` | takes 4 GB outside of the heap and writes to it | `stopped`, and the next question is answered | `--memory 6g --memory-swap 6g` |
| `--pids-limit` | starts threads until it is refused, at 1,000 at most | refused below 128 | `--pids-limit 2000` |
| `--cpus` | 8 busy threads for 10 seconds; the container's own count, `cpu.stat` | 22 seconds of CPU at most | without `--cpus`: over 30, on the runner's four |
| `no-new-privileges` | starts `setuid-id` | prints 65532 | without the option: prints 0 |
| `--cap-drop ALL` | both runs with `--user 0:0`: opens a raw socket | refused | `--cap-add NET_RAW` too |
| the filter of calls | `keyctl`, asking for the session's keyring | refused | `seccomp=unconfined` |
| the three against a mount | mounts a `tmpfs` on `/tmp` | refused | `--user 0:0 --cap-add SYS_ADMIN --security-opt apparmor=unconfined`; the filter follows the added right by itself |
| own space of processes | looks for the processes of a second sandbox | sees its own alone | `--pid container:<the second>` |
| `--log-driver none` | prints 900 KB, under the keeper's limit | Docker has no log file of it | `--log-driver json-file`: the file is there |
| size of the scratch, by count | writes 1,001 empty files | refused | without `nr_inodes` |
| `--ulimit nofile` | opens 1,025 files | refused | `--ulimit nofile=4096` |
| no socket but a local one | opens an IPv4 and a netlink socket, and sends nothing | refused | `apparmor=docker-default` |
| the keeper's watchdog | the keeper is killed, and in a second try stopped (`SIGSTOP`), while an attack loops | the container is gone within 30 seconds | the unit without its command after the end: it still runs |
| `--ulimit core=0` | a child kills itself by a wild pointer in `/tmp` | no core file there | `--ulimit core=-1`: a file |
| `core_pattern` | the keeper is started with the pattern as `core` | starts | a pattern that pipes to a script of the test: the keeper refuses; with that check off, the crash above makes the script run on the machine |
| the keeper's clock | loops for ever, and ignores every signal it can | killed by 21 seconds | a clock of 40 seconds: still running at 25 |
| the limit of output | prints without end | cut at the limit | a limit of 10 MB: more than 1 MB comes |
| one sandbox, one question | leaves a file and a thread, ends; the next question looks for them | nothing found | the container used twice |

- **The attacks on `--network none` and on `--cap-drop ALL` open such sockets.** Both their runs use
  `apparmor=docker-default`, so that the one wall is tested.
- **User 0 is needed** in some rows because a right that is added is of no effect for another user
  (`capabilities(7)`), and because user 65532 may not write to `/` in any case.
- **Once only, without a second run**: `169.254.169.254` and a name are asked for, and there is no
  answer; `/bin/sh` is not there; a new user space is refused; the JVM halts, which is `failed`
  within a second. They show what is wanted, and no second run shows that the attack is well made.
- **`ptrace` is no attack here.** Docker's filter allows it since Linux 4.8, and its AppArmor
  profile among a container's own processes. It reaches nothing but the one question.
- An answer nested 100,000 deep, and one of 5 MB, are the front's work: 5.2, point 3.

**And the real program with `--no-gates` in the sandbox**, by a start command of the test image:
`1E500000000BD`, `reflect('java.lang.System', 'exit', 1)`, `repeat('a', 2000000000)`. Each ends as
`failed`, `stopped` or an answer, and the next question is answered. The service's own start has no
such argument: the test greps `sandbox_args()` and sends a question with a field `no_gates`.

### 5.2 The front, in Python, with a keeper that is played

1. Each limit by one request too many, with a clock that the test sets: the 11th in a minute, the
   101st in a day, the 9th in the queue, the cap of a day, and the same again after a restart. Each
   reply has its own status, and the keeper was not asked. A visitor who hangs up in the queue
   costs no sandbox. The four times of `limits.json` are in order, with 5 seconds between two at
   least, and the front's is the sum of its parts. **One address alone**: a second question while
   the first runs, and one after the visitor hung up and the sandbox still runs, are "busy"; the
   5th connection is refused; meanwhile another address is answered.
2. A header without end, a body slower than 5 seconds, 65 connections, 4,097 bytes, a foreign
   `Origin`, `OPTIONS` from our origin and from a foreign one, an unknown field, a forged address
   header with and without `--client-header`.
3. A keeper's answer with an unknown field, a wrong type, a tag in a text, 5 MB, a depth of
   100,000: none of it leaves the front.
4. One text asked twice costs one sandbox; after an hour, and with another commit or zone, two.
5. The log of all this holds neither a text nor an address: the test searches it for both. 5.4
   searches the same in what the keeper, Docker and the service manager wrote, also after a
   question that was stopped.

### 5.3 The page

In Node, each outcome gives its sentence, and an unknown one gives "off"; the sentences on what is
kept have the numbers of `limits.json`. In Chrome without a window: **the whole book loads with the
service's address blocked**, and no page but `play/typed.html` holds that address; a link with a
text behind the `#` sends nothing by itself; an answer with a tag in every field adds no element.

### 5.4 All together

In the workflow, front, keeper and sandbox: ten expressions of the deep set and ten that the book
does not have give what `varka_explain.py` gives without the service.

**And under load**, since the faults in Compiler Explorer's notes are of the software around the
sandbox, under load or after lost connections, and none is an escape: `SERVICE/load_test.py`, made
in d. 20 made-up addresses ask at once for ten minutes, and a third of them hang up. Afterwards no
container is left, "busy" came in under a second, and the next question is answered.

## 6. The measurement

On a runner, 100 questions, 20 of them twice: seconds to ready, seconds of an answer, peak memory
by the container's own count (`memory.peak`), size of an answer; the image's size. Also the answers
a minute with one, two and four sandboxes ready. The limits of 3.4 are then set: the time to three
times the slowest honest answer, but 20 seconds at most; the memory to the peak and a half. And
bytes sent for an answer, for row 895's cap on traffic.

**The two offers.** Two machines **at a fixed price a month**, from the public price pages of two
providers, with the date: cores and memory for two sandboxes ready, the price, the CPU and whether
it has AVX-512, the traffic that is included, and what more of it costs. *An offer fits if nothing
but outgoing traffic can add to the bill*; row 895 caps that on the machine. Terms of fair use of a
shared CPU are quoted. gVisor must run there, and by its documentation its default way needs no
virtualization of the machine. *Nobody is written to and no account is opened.* The offers go to
the owner through the lead, and not into the repository.

### 6.1 Predictions, registered before the run

1. An answer takes 8 to 15 seconds, most of it the hot loop, and no honest one passes 20.
2. At least one attack gets through at the first run.
3. A machine of 4 cores and 8 GB is enough for 1,000 questions a day.

## 7. Risks

1. *A way out through the kernel.* Question 1. If the review finds a way out that cannot be closed,
   the service is not opened, and the owner decides again (`PLAN.md` section 4).
2. *The limits stop honest expressions.* 5.4 and the measurement show it. The local tool has none.
3. *A provider cannot run our container so*, or has its own kind of sandbox. Then the keeper is
   replaced there, and 5.1 is what the other kind must pass (row 895).
4. *Our own small HTTP front has a fault.* It can start nothing and holds no secret. The proxy of
   row 895 stands before it. The review reads it first.

## 8. Sequencing

Row 894 waits for 886c; parts a1 and a2 need only 886b. Row 864c does not block it: the two images
share only the name of a base.

**Check again before you start:** (1) whether the runtime of `eclipse-temurin:25-jre` has
`jdk.incubator.vector` (`java --list-modules`); if not, the first step starts from `25-jdk`, and
`collect.sh` leaves the compiler out; (2) `varka_explain.py --one` writes the line `ready` before
it reads, by which the keeper knows a sandbox is warm; (3) the readings of `VARKA-886.md` section
6; (4) Docker on the runner: its version, that AppArmor is on, and the lists of 5.1 against
Docker's pages on seccomp and AppArmor, read on 1 January 2027; (5) the owner's answer to question
1; (6) that Docker passes `nr_inodes` on, and that 1,024 open files are enough for the jars of the
classpath.

**The first run.** `varka-playground.yml` starts on a push to a branch `varka-894*` that changes
`SERVICE` or the workflow. So it runs on 894a1's own branch, before the merge.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a1 | `[VARKA-894] Answer one question in a sandbox that is then thrown away`; `varka-894a1-sandbox`, from `master` | 870 |
| a2 | `[VARKA-894] Attack each wall of the sandbox, with it and without it`; `varka-894a2-attacks`, from `master` after 894a1 merged | 760 |
| b | `[VARKA-894] Limit and count the questions before they reach a sandbox`; `varka-894b-front`, from `master` after 894a2 merged | 890 |
| c | `[VARKA-894] Let the book ask the service, or say that it is off`; `varka-894c-page`, from `master` after 894b merged | 470 |
| d | `[VARKA-894] Measure a question's cost and fix what the review found`; `varka-894d-review`, from `master` after 894c merged | 500 |

- **a1** makes the image, the keeper, the comparison with the file, and one attack, the clock's.
  **a2** makes the others. Until a2 is merged nobody may say that the sandbox holds.
- **d**: the measurement; the review (question 2), whose findings are fixed or listed here with a
  reason; the offers. A finding on the sandbox gets an attack in 5.1 first. With gVisor some
  attacks end in another way, since it answers the system calls itself: `attack_expected.tsv` then
  gets a column for it, and each difference a sentence.

## 9. Outcome

Not started.

## 10. Questions for the owner

1. **Is a plain container enough between a stranger and the machine?** (a) *No: one more wall, a
   sandbox with a kernel of its own, before the service opens.* gVisor, open source, published by
   Google, is a program that stands between the container and the kernel. It is a runtime of
   Docker, so no code of ours changes, and it runs on a rented machine. It is a third-party tool
   that needs your word. *Not known*: how much it slows an answer, and whether AVX-512 and the
   disassembler work in it; 894d measures both. Recommended: a1 to c are built with Docker alone,
   you agree to gVisor before 894d, and 894d repeats 5.1 and the measurement with it.
   *Firecracker*, by Amazon Web Services, is the stronger way, but it needs `/dev/kvm`, which many
   rented machines do not give, and another keeper, so it is not proposed. (b) Yes, a container on
   a machine that holds nothing else and is made new each week. Simpler and faster; a kernel fault
   then gives an attacker that machine until we notice. *And "new each week" may bring the same
   kernel.* Compiler Explorer does run strangers' code on a shared kernel, with a team and a daily
   watch for new kernels. On 31 December 2026 its settings said that the kernel waits for a fix,
   and closed sockets by hand meanwhile. One person cannot follow that. (c) Only a provider's own
   sandbox for each request: nothing for us to keep, but fewer providers, and the tests of 5.1
   depend on what it lets us run.
2. **Who reviews the security?** (a) *An agent that did not build it and gets this file and the
   code, and then a person of your choice before row 895 opens the service.* Recommended: the first
   costs little and finds the common faults; the second sees what we all overlook. (b) The agent
   alone: quick, and nobody with experience of attacks has looked. (c) A paid test by a company:
   the most certain, and the dearest.
