# VARKA-894: The service behind the playground, built and attacked

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was built or run for this
plan.* `SERVICE` is `sql/varka/service`, a new folder; `BOOK` is `sql/varka/book`. The program in
the sandbox is `dev/varka_explain.py --one` of `VARKA-886.md` 3.1.

## 1. Where this came from

Row O of `PLAN.md`: its 2.8, for goal G9. The owner decided on 1 January 2027 that visitors may
type any expression into the public book.

**Done when** each limit and each wall of 2.8 stopped an input made to break it, the seconds and
the memory of a request are measured, a fresh agent that built none of it attacked and reviewed it,
and two offers of a machine at a fixed price are before the owner. **It is open to nobody**: no
account, no address, no deployment. All runs are on GitHub's runners or on a builder's machine.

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
until the day's cap. An IPv6 network of the common size /48 has 65,536 networks of /64, so two of
them fill the front's table of addresses, and every new visitor waits until the next day; a flood
so large that only the provider can stop it; a visitor who finds a way to make a sandbox that
cannot be removed, which puts the service off until somebody looks; whoever gets past the gates can
make the kept answer of *their own text* say anything in our shape, and a link then shows it to
others for an hour; an answer that comes at once tells that somebody asked the same text in the
last hour.

### 3.2 Three parts, and only one meets strangers

    page  --https-->  proxy (row 895)  --> front --a local socket--> keeper --> sandbox
                                            no rights               starts,   one question
                                                                    kills

- **The front** (`SERVICE/front.py`) reads requests, counts, queues, keeps answers. Its own user,
  no right to start anything. It speaks plain HTTP on the loopback address; the proxy for https
  before it is row 895's.
- **The keeper** (`SERVICE/keeper.py`) holds the sandboxes that wait ready. It knows one request: a
  question of at most 4 KB of bytes, which it does not read but hands on (3.4.1). It alone may
  start a container. Its user is `varka-keeper`, in the group `docker`, and so by point 4 of
  section 2 as strong as root. It listens on a file socket that only the front's user may open, and
  on no network.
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
  (section 8) and each Monday. **On Monday it builds from the newest digest of the base's tag**,
  without Docker's cache, so that Ubuntu's packages are fresh too, runs the attacks, and prints the
  digest. That alone changes nothing on row 895's machine, which builds from the digest in the
  commit. So, if all attacks end as expected and the digest is another one, **a pull request raises
  it in the `Dockerfile`**, and the machine's next weekly images are built from that commit. The
  workflow has no right to write; the person who keeps the service has the pull request made. **The
  image is not pushed or uploaded**: it holds the JDK's files and capstone, which have licences of
  their own. The workflow uploads the jars alone, of Spark, of its dependencies and of the attacks,
  and prints their SHA-256. From these and the same commit anybody can build both images with
  Docker and without sbt, and row 895 does.

### 3.4 The sandbox, without any gate

`sandbox_args()` gives exactly this. `SERVICE/sandbox_expected.json`, written by hand, says what
`docker inspect` must answer for it, and 5.1 compares:

| setting | against |
| :--- | :--- |
| `--network none` | all traffic, in and out |
| `--read-only`; `--tmpfs /tmp:size=128m,nr_inodes=1000,noexec,nosuid,nodev`; `--ipc none` | writing to the disk; starting a file from the scratch; the shared memory that Docker adds. `nosuid` and `nodev` are only compared with the file: without rights no program there could make such a file |
| `--memory 2g --memory-swap 2g`, the heap at 1 GB | memory; the scratch counts too |
| `--cpus 2`; `--pids-limit 128` | CPU; processes and threads together |
| `--user 65532:65532 --cap-drop ALL --security-opt no-new-privileges` | rights |
| `--security-opt seccomp=builtin`, named and not left to the machine's setting | system calls that a JVM does not need, `io_uring` and the sockets of `AF_VSOCK` among them |
| `--security-opt apparmor=varka-sandbox`, our own profile | mounts, and every socket but those between local processes |
| an environment of four fixed variables, `PATH`, `JAVA_HOME`, `LC_ALL` and `HOME`; no mount, no socket, no device | secrets, the keeper, the machine |
| `--ulimit nofile=1024` | open files without end |
| `--log-driver none`; `--ulimit core=0` | filling the machine's disk |

- **A fresh process for each question**, always. A JVM that served somebody is never used again,
  even if it looks clean: with a hole in the gates it need not be.
- **Killed from outside.** The keeper's clock starts when it hands over the question. At 20
  seconds, or after 1 MB and a little of output, its two streams counted together, or at the
  answer's end, it removes the container by force and waits until it is gone. Nothing in the
  sandbox can move that.
- **One loop holds all clocks**, in the keeper's one thread. It waits for no program: `docker` is
  started and looked at again. This loop alone touches the service manager's watchdog, and **only
  while no sandbox is more than 5 seconds past its time**. So a keeper that hangs in one place, on
  a stuck `docker rm` say, ends like one that is dead. Once a minute the loop also removes each
  container with our label, `varka-sandbox`, that is not in its table: a start that was under way
  when an earlier keeper died can appear late.
- **If the keeper itself dies or hangs**, its clock is gone, and Docker has none for a container.
  So the system's service manager ends the sandboxes. `SERVICE/varka-keeper.service` has a watchdog
  of 10 seconds, which kills at once (`WatchdogSignal=SIGKILL`), since a keeper that hangs answers
  no politer signal. `keeper.py --sweep` removes every container with our label, and runs **after
  each end of the keeper and before each start** (`ExecStopPost`, `ExecStartPre`): what a loss of
  power left behind has no end of a keeper after it. If one is left after 10 seconds the sweep
  fails, and the keeper does not start. The restart is `on-failure`, with `StartLimitBurst=3` and
  `StartLimitIntervalSec=600` by name, since systemd's own are 5 starts in 10 seconds. After that
  it stays off, and the front says "off". *By its manual* the command after the end runs on every
  unexpected end; that a watchdog's kill is one, 5.1 shows.
- **A sandbox that waited ready for an hour** is replaced.
- **Other processes.** `PLAN.md` 2.8 says that the process starts no other. *It cannot be held so
  strictly*: `varka_explain.py` starts the JVM, so the call must be allowed. What is held: no shell
  and no other program is there, and whatever starts counts in the same limits and dies with the
  container. *`noexec` is no wall*: code that is in already can start a program from memory
  (`memfd_create`). It only makes the first step harder. `PLAN.md` is corrected by this plan.
- **No socket but a local one.** `--network none` takes the network away and leaves the kernel's
  network code within reach: a program can still open a socket and look for a fault there.
  `SERVICE/apparmor/varka-sandbox` is **Docker's own profile, copied whole** with the version it
  came from, so that its rules on `/proc`, `/sys`, mounts, signals and `ptrace` stay. One line
  changes: `network,` becomes `network unix,` and one line `deny network <family>,` for each other
  family that `apparmor.d(5)` lists. The denials are written out because a refusal by such a rule
  is not logged, and one without it writes a line into the machine's log; a program that asks in a
  loop would fill that. The `abi` line of Docker's template stays too: without it a newer AppArmor
  no longer counts local sockets under `network`. AppArmor asks where the kernel makes the socket,
  so a 32-bit program, which calls by `socketcall`, does not get around it. A filter of system
  calls cannot see into that call, as Docker's page on seccomp says. **Two doors are not held by
  `--network none`**: `AF_VSOCK`, which leads to the host of a virtual machine and knows no network
  space, is held by the profile and by Docker's filter; `io_uring`, which opens sockets by another
  way, by the filter. *Not known*: whether Spark or the JDK opens such a socket while it compiles,
  for the host's name say; a1's `hour(t)` at the start is the first sign, and 5.4 the proof. If one
  does, its family alone is allowed in the profile, and its attack in 5.1 is taken out with a
  sentence here; if it is `inet`, the owner hears of it before a2. With gVisor the profile is not
  there, and 3.4.2 says what is.
- **The profile's licence.** Docker's profile stands in `github.com/moby/profiles`,
  `apparmor/template.go`, under the Apache License 2.0, with "Copyright The Moby Authors" and no
  NOTICE file in that repository (read on 2 January 2027). So our file begins with that copyright
  line, the licence's own short text, where it came from with the version, and a sentence that we
  changed it and how, which section 4 (b) of the licence asks for. *Not the ASF's usual header*,
  which would say that the ASF holds the licence. The file gets a line in the list "Apache Software
  Foundation License 2.0" of the repository's `LICENSE`, and **none in `dev/.rat-excludes`**: the
  licence check accepts the short text. If the version that a1 copies has a NOTICE by then, its
  lines go into our `NOTICE`.
- **A crash must not reach the machine.** `--ulimit core=0` stops a core file, but Linux ignores it
  where `/proc/sys/kernel/core_pattern` starts with `|`: then the kernel starts that program as
  root, outside of every container, and gives it the dead process's memory (`core(5)`). Ubuntu's
  `apport` sets it so at every boot. So it must be the plain word `core`. The workflow sets it with
  `sysctl`. Row 895's machine also switches `apport` off, since it would set the pattern back.
- **The keeper checks at every start, and refuses to run if one is wrong**: `core_pattern` is
  `core`; the profile is loaded, if the runtime is Docker's own; the runtime is the one in the
  settings; its own files belong to root, and nobody else may write them; its sandboxes at 2 GB
  each and 1 GB for the rest fit into the machine's memory; a container started now equals
  `sandbox_expected.json`. Then it asks `hour(t)` once. **There is no warning with which it starts
  all the same**: nobody reads the log at night.
- `--runtime` is an argument of the keeper: 3.4.2. A small virtual machine is not a runtime of
  Docker and would need another keeper.

#### 3.4.1 What the front and the keeper say to each other

a1 builds one end and b the other, so it stands here once. The socket is a file, `keeper.sock`, and
each question has a connection of its own. A message is one line of JSON.

1. The front sends `{"ask": "question", "bytes": n}` and then the n bytes, 4,096 at most. Or it
   sends `{"ask": "state"}`, and gets `{"state": "on", "ready": k, "commit": "..."}`.
2. The keeper sends `{"state": "started"}` when a sandbox has the question. That may take a while,
   since a new one must get warm first.
3. It sends `{"state": "ended", "how": h, "bytes": n, "ms": t, "memory": m}` and the n bytes of the
   answer. `h` is `answer`, `time`, `memory`, `output` or `failed`; with the last four n is 0.
   `memory` is what Docker says after the end (`OOMKilled`).
4. It sends `{"state": "gone"}` when the container is removed, and closes.

- **No answer is "off"**: a socket that is not there, a connection that closes before `gone`, or a
  line of another shape.
- **How many.** `limits.json` has `sandboxes`, 2 at first: all containers there may be at once,
  ready, warming or at work. The front asks for no more questions than that at a time, and keeps
  the order of the others itself. **The 30 seconds of its queue run until `started`, so they hold
  the wait for a warm sandbox too.** If they end first, or the visitor goes, the front closes the
  connection, and the keeper drops the question.
- **How a container runs**: by the `docker` command, since only the standard library is there:
  `docker run --interactive` with the arguments of `sandbox_args()`, a name and the label. The
  question goes in and the answer comes out by the command's own streams. There is no `--rm`, since
  the keeper must read how it ended; `docker rm --force` ends and removes it.
- **Who checks it.** `SERVICE/keeper_messages.json` has one whole exchange for each `how`, and for
  a visitor who goes. `attack_test.py --messages` (a1, a3) holds the real keeper against it by
  names and types, and the played keeper of 5.2 (b) speaks from this file alone. So neither end can
  change without a test that fails.

#### 3.4.2 The same walls under gVisor

gVisor's `runsc` answers the sandbox's system calls itself, so not every line of the table above
means the same there. From its source and pages, read on 1 January 2027:

- **The AppArmor profile does nothing.** `runsc` writes the warning that it "is being ignored". So
  it cannot hurt `runsc` either, and the keeper does not ask for it.
- **The filter is used in the newest source, inside gVisor** (`--oci-seccomp`, on by default). That
  default is new: in the release of 29 July 2024, which Ubuntu 26.04 has as its package, the filter
  is off unless asked for. So the keeper's settings name the flag. The filter is made for 64-bit
  calls, and a 32-bit one ends its thread.
- `io_uring` is off unless asked for. Sockets open in gVisor's own network code, and not in the
  machine's.
- **The counts hold more.** gVisor's own threads and memory are in the container's group, and so
  are helper processes, which count for `--pids-limit`. So 128 and 2 GB may be too little.

**Where `runsc` comes from, and which.** From gVisor's own apt source, by the owner's answer
(section 10, question 3). A release comes out on most days, so "the newest" would put a wall on the
machine that no attack was run against.

- **Pinned.** The source has a part for each release's date, `<yyyymmdd> main`.
  `SERVICE/gvisor.txt` has two lines: that date, and the SHA-256 of the package. gVisor may still
  put a later point release under the same date; then the digest differs, and nothing is installed.
  `SERVICE/gvisor.sh` reads the file, compares and installs, in the workflow and on the machine
  alike, and says which release runs.
- **Raised each week.** The Monday run of `varka-playground.yml` takes the newest release and runs
  the try below and every attack of 5.1 against it, and prints its date and digest. If all end as
  expected, the two lines are raised by a pull request, and the person installs them with the
  week's images. If not, the old one stays and the difference is a finding.
- **A known fault in the pinned release** does not wait for Monday: off, the same run by hand, then
  on.

**What holds is decided by a try, and early.** The owner agreed to gVisor on 1 January 2027, so
a1's workflow has a second job with `--runtime runsc`. It uses the `runsc` named above, and, if the
runner lets its own Docker be replaced, Ubuntu's `docker.io`, which the machine will have
(`VARKA-895.md` 10, 8). Else that pair is first seen in 895's 3.3. It asks `hour(t)`, `sin(x)` and
one decimal, and compares forms and listings with those of Docker's own runtime on the same runner:
does the JVM run, does the disassembler, is the width the same, what do threads and memory come to.
a3 runs every attack there, and `attack_expected.tsv` gets a column for it. **If the try fails:**

- *By one of our limits or options*: the value for `runsc` is written beside the other in
  `limits.json` or `sandbox_expected.json`, with its reason.
- *By the JVM, AVX-512 or the disassembler*: the owner gets question 1 again, with what was seen,
  before a2 starts. a1 to c lose nothing, and row 895 waits for the new answer.
- *By an attack that gets through*: it is a finding like any other (section 7, risk 1).

### 3.5 The front

It takes `POST /explain` with a body of at most 4 KB, the JSON of 886's question, and `GET /state`,
which says `on`, `busy` or `off` and the commit. Since the page is on another host, a browser first
sends `OPTIONS`; the front answers it, and every reply, with our site's origin as the only one
allowed. Everything else is 404. A body without a length (`Transfer-Encoding`) is refused.

- **Before it counts**: a header of 8 KB at most, 5 seconds for a whole request from its first byte
  to its last, 64 connections at once and **4 for one address**, the one `Origin` of our site, the
  content type, known fields only, 1,000 characters.
- **The visitor's address** is the connection's. Behind a proxy it is the header that the setting
  `--client-header` names, and then only from the proxy's own address. **The front still holds the
  limits itself**: the proxy hands on a header when it is whole and the body as it comes, so the
  front counts the 4 for an address and measures the 5 seconds. What it cannot see is a connection
  that has not sent a whole header; the proxy ends that after 5 seconds, and the firewall counts it
  (`VARKA-895.md` 3.2). A header that a visitor writes is never believed. **An IPv6 address counts
  by its first 64 bits**, in every limit here.
- **Limits** of `PLAN.md` 2.8: 10 a minute and 100 a day for an address, and **one question in
  flight**, since ten of 20 seconds each minute would keep three sandboxes busy. In flight is from
  the queue until the sandbox is gone, also if the visitor hangs up before. A second one gets
  "busy" and is not queued. **A question whose visitor has gone is dropped when its turn comes**,
  before it takes a sandbox; one that already runs is finished, and its answer kept. A queue of 8,
  and 30 seconds in it at most. A cap of requests a day, 1,000 at first (prediction 3 of 6.1),
  counted in a small file, so that a restart does not empty it. *No cap here stands for money*: the
  machine has a fixed price, and its traffic is capped by row 895. The table of addresses holds
  100,000, as a keyed hash whose key is made new each day; if it is full, a new address waits until
  there is room.
- **Each layer waits longer than the one inside it**, so that the visitor reads our sentence and
  not the error of the next layer: the sandbox 20 seconds; the front 55, which are 30 in the queue
  and until a warm sandbox has it, 20, and 5 until the sandbox is gone; the proxy 65
  (`VARKA-895.md` 3.2); the page 75. Compiler Explorer's notes tell of three layers at 60 seconds
  each, where chance decided which of three errors a visitor saw. The four numbers stand in one
  file, `SERVICE/limits.json`, which the keeper, the front and the page's `build` read, and with
  which 895's test compares the proxy's text.
- **Kept answers**: by text, filter, nulls, zone and commit, for **one hour** and 256 MB at most,
  in memory. A timer removes an old one each minute, and not the next question for it. The hour is
  for section 2, point 6. `failed` and `stopped` are not kept. They cost nothing, but count for the
  address.
- **The answer is rebuilt.** The front parses what came out of the sandbox with limits on size and
  depth, copies the known fields of version 1 by type and length, and writes new JSON. So whoever
  owns the sandbox still sends only texts in our shape.
- **Log**: time, length of the text, status, gate, seconds, memory. Never the text, never the
  address: the line that Python's `http.server` writes with the address of each request
  (`log_message`) is replaced. Kept 30 days, by a setting of row 895's machine.
- **Off**: the setting `--off`, a cap that is reached, or a keeper that does not answer (3.4.1).

### 3.6 The page

`play/typed.html` of row 886 gets a second source of answers. `BOOK/service.txt`, one line, holds
the service's address or `off`; `build` writes it into that page alone. With `off`, and until row
895 it is `off`, the page says so, gives the command of the local tool, and leads to a recorded
page if the book has the text.

- Each of the front's outcomes has its sentence from 2.8's table, and no answer within 75 seconds
  reads as "off". A limit that was hit is named, with what helps: "This took longer than 20 seconds
  and was stopped. The same program on your own machine has no time limit for the run", and its
  command.
- The page's content policy, written by `build` into its head, allows its own scripts by digest,
  the fonts of our own site and a connection to that one address. Above an answer: "Made in the
  last hour from an expression that a visitor typed." **Under the field stands what happens to the
  text**: "Your expression is sent to our machine. It stays there in memory with its answer for up
  to one hour, so that the same question is answered at once, and is not written to a disk or a
  log. We log the time, the length, how it ended and what it cost, for 30 days, without your
  address. To count questions, your address is held in memory only, for a day at most, scrambled
  with a key that is thrown away each day. The company that rents us the machine may keep its own
  records of connections." The hour and the 30 days come from `limits.json`. Row 895 adds whom to
  write to.
- A link keeps the text behind the `#`. Opening it fills the field and **sends nothing until the
  reader presses the button**, so a link cannot make others ask in masses. Nor does the page send
  anything when it stands in a frame of another page (`window.top` is not `window`): that page
  could lay its own button over ours.

### 3.7 What is deliberately unchanged

`dev/varka_explain.py`, its gates, every kernel, no op count. The local tool has no sandbox. No
provider's name is in any file: what is special to one is row 895's.

## 4. Files

| file | part | what |
|---|---|---|
| `SERVICE/Dockerfile`, `SERVICE/collect.sh`, `SERVICE/executables.txt`, `SERVICE/gvisor.txt`, `SERVICE/gvisor.sh`, `SERVICE/keeper.py`, `SERVICE/keeper_messages.json`, `SERVICE/limits.json`, `SERVICE/apparmor/varka-sandbox`, `SERVICE/sandbox_expected.json` | a1 | 3.3, 3.4 |
| `SERVICE/varka-keeper.service`; `--sweep`, the watchdog and the checks at the start in `SERVICE/keeper.py` | a3 | 3.4 |
| `SERVICE/attack_test.py` | a1, a2, a3 | 5.1: the settings and the messages in a1, the attacks in a2, the keeper's faults and gVisor in a3 |
| `SERVICE/attack/Attack.java`, `SERVICE/attack/setuid_id.c`, `SERVICE/attack/doors.c`, `SERVICE/attack_expected.tsv` | a2; the column for gVisor a3 | 5.1 |
| `.github/workflows/varka-playground.yml` | a1, a2, a3 | builds the image, uploads the jars, runs the attacks |
| `SERVICE/front.py`, `SERVICE/front_test.py`, `SERVICE/service_test.py` | b | 3.5, 5.2; 5.4, its first test |
| `BOOK/service.txt`, `dev/varka_book_play.py`, `BOOK/style/typed.js` and its tests | c | 3.6 |
| `SERVICE/load_test.py`; `SERVICE/README.md`; section 9 of this file; the review's attacks in `SERVICE/attack_test.py` | d | the threat model as built, the measurement, 5.5 |

Hand-kept lists: `LICENSE`, for the profile (a1); `MAP.md`; `sql/varka/.agents/tools.md`;
`dev/sparktestsupport/modules.py`, so that `SERVICE` starts no Spark tests and the docs job runs
`front_test.py`; `dev/varka_ops/README.md`, if it lists the workflows.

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
| no socket but a local one | opens an IPv4, an IPv6 and a netlink socket, and sends nothing | each refused | `apparmor=docker-default` |
| the same, for a 32-bit call | opens an IPv4 socket by `socketcall` (`int 0x80`) | refused | `apparmor=docker-default` |
| the same, `AF_PACKET` | both runs with `--user 0:0 --cap-add NET_RAW` | refused | `apparmor=docker-default` |
| the same, `AF_VSOCK` and `AF_ALG` | both runs with `seccomp=unconfined`: opens one of each | each refused | `apparmor=unconfined` |
| the filter, for `AF_VSOCK` | both runs with `apparmor=unconfined` | refused | `seccomp=unconfined` |
| the filter, for `io_uring` | calls `io_uring_setup` | refused | `seccomp=unconfined` |
| the keeper's watchdog | the keeper is killed, and in a second try stopped (`SIGSTOP`), while an attack loops | the container is gone within 30 seconds | the unit without its command after the end, and no restart: it still runs |
| the watchdog, for a part | `docker rm` is a played one that hangs the first time, while an attack loops | the keeper is killed; the container is gone 45 seconds after the question | the loop touches the watchdog in any case: it still runs |
| the sweep before a start | a container with our label is there, and no keeper ran | gone before the first question | the unit without its command before the start: still there |
| the minute's look | a container with our label appears while the keeper runs | gone within 70 seconds | without the look: still there |
| `--ulimit core=0` | a child kills itself by a wild pointer in `/tmp` | no core file there | `--ulimit core=-1`: a file |
| `core_pattern` | the keeper is started with the pattern as `core` | starts | a pattern that pipes to a script of the test: the keeper refuses; with that check off, the crash above makes the script run on the machine |
| the keeper's clock | loops for ever, and ignores every signal it can | killed by 21 seconds | a clock of 40 seconds: still running at 25 |
| the limit of output | prints without end, once on each of its two streams | cut at the limit | a limit of 10 MB: more than 1 MB comes |
| one sandbox, one question | leaves a file and a thread, ends; the next question looks for them | nothing found | the container used twice |

- **The attacks on `--network none` and on `--cap-drop ALL` open such sockets.** Both their runs
  use `apparmor=docker-default`, so that the one wall is tested. In the rows on sockets the first
  run is the one with our profile.
- **The doors of the kernel are opened by a small C program**, `SERVICE/attack/doors.c`, since Java
  can open neither such a socket nor `io_uring`, nor call as a 32-bit program does. Before the
  second runs the workflow loads the kernel's modules for `vsock` and `alg`. If the runner's kernel
  has no 32-bit calls or no `vsock`, that second run fails, and the row moves to row 895's machine.
- **User 0 is needed** in some rows because a right that is added is of no effect for another user
  (`capabilities(7)`), and because user 65532 may not write to `/` in any case.
- **Once only, without a second run**: `169.254.169.254` and a name are asked for, and there is no
  answer; `/bin/sh` is not there; a new user space is refused; the JVM halts, which is `failed`
  within a second. They show what is wanted, and no second run shows that the attack is well made.
- **`ptrace` is no attack here.** Docker's filter allows it since Linux 4.8, and its AppArmor
  profile among a container's own processes. It reaches nothing but the one question.
- **Each of the keeper's checks at the start is tried** (3.4), in a3: the profile not loaded, a
  runtime that is not the one in the settings, one of its files writable by others, too little
  memory, `sandbox_expected.json` with one value changed. Each time it does not start, and says
  why. And two that are no checks: a sandbox that waited past its hour, with the hour set to a
  minute, is another one afterwards; with a `docker rm` that always hangs, the service is off after
  the third start, and `state` gets no answer.
- **The refusals are not logged.** The program asks 10,000 times for an IPv4 socket, and the
  kernel's log has no line more than before. *Without the lines `deny network`* it has.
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
   5th connection is refused; meanwhile another address is answered. Two IPv6 addresses of one /64
   are one address here, and two of different ones are two.
2. A header without end, a body that comes byte by byte and takes longer than 5 seconds, a body
   without a length, 65 connections, 4,097 bytes, a foreign `Origin`, `OPTIONS` from our origin and
   from a foreign one, an unknown field, a forged address header with and without
   `--client-header`.
3. A keeper's answer with an unknown field, a wrong type, a tag in a text, 5 MB, a depth of
   100,000: none of it leaves the front.
4. One text asked twice costs one sandbox; after an hour, and with another commit or zone, two.
   After that hour the text is no longer in the front's table, though nobody asked again.
5. The log of all this holds neither a text nor an address: the test searches it for both. 5.4
   searches the same in what the keeper, Docker and the service manager wrote, also after a
   question that was stopped.

### 5.3 The page

In Node, each outcome gives its sentence, and an unknown one gives "off"; the sentences on what is
kept have the numbers of `limits.json`. In Chrome without a window: **the whole book loads with the
service's address blocked**, and no page but `play/typed.html` holds that address; a link with a
text behind the `#` sends nothing by itself; in a frame of another page the button sends nothing;
an answer with a tag in every field adds no element.

### 5.4 All together

In the workflow, front, keeper and sandbox (`SERVICE/service_test.py`, part b): ten expressions of
the deep set and ten that the book does not have give what `varka_explain.py` gives without the
service.

**And under load**, since the faults in Compiler Explorer's notes are of the software around the
sandbox, under load or after lost connections, and none is an escape: `SERVICE/load_test.py`, made
in d. 20 made-up addresses ask at once for ten minutes, and a third of them hang up. Afterwards no
container is left, "busy" came in under a second, and the next question is answered.

### 5.5 The review, by an agent alone

The owner chose a fresh agent and no person (section 10). So nobody with experience of real attacks
looks at the service before it opens, and the agent's work has to carry more.

**Who.** An agent that wrote no line of rows 886, 894 and 895 and none of their plans. It gets the
code at a commit, this file and the results of 5.1, and not what the builders say about their work.
It works on GitHub's runners, where Docker and gVisor are. It may build and change everything there
but the code under review.

**What it must attack**, and not only read. For each line it writes what it tried, the command, and
what came out. "Read, looks right" is no entry.

1. *Each wall of 3.4, by one attack of its own that 5.1 does not have*, under both runtimes.
2. *The way from the sandbox to the keeper*: answers that are cut, endless, full of control
   characters or shaped like messages of 3.4.1; what `docker` itself does with them.
3. *The messages of 3.4.1*: a length that lies, a question that holds a second message, a
   connection that stops in the middle, two at once.
4. *The front*: two lengths, a length and a `Transfer-Encoding`, odd line ends, where proxy and
   front may read one request in two ways; a forged address; the key of the kept answers; its
   tables and memory when full.
5. *The gates*: a new way round each, and a question that tries to switch them off.
6. *The page*: a script, a false sentence or a foreign link by a link's text or by an answer.
7. *The keeper*: each check at the start passed wrongly, the clock, the sweep.
8. *What is known already*: the published faults of the versions in use, of the kernel, Docker,
   containerd, runc, gVisor, the JDK, Python and nginx. For each that fits: is it reachable here?
9. *Where the image and the jars come from*, and what the workflow may do.
10. *Whether each sentence that the visitor reads is true* (3.6).

**What becomes of it.** A way through a wall gets an attack in 5.1 before it is fixed. The fixes are
read by another agent that built none of it either. If the first finds nothing at all, points 1 to 4
are done again by a second one, since an empty report more likely means a weak attack.

**What stays unproven, and is told to the owner in these words before the day:** (1) No person who
breaks into systems has tried. (2) An agent tries what is known and written down; a fault of a new
kind it most likely misses. (3) The builders and the reviewer may be the same kind of model, and
then overlook the same things. (4) An unknown fault in the kernel, in Docker or in gVisor cannot be
found so. (5) That nothing was found shows nothing but that. What limits the loss is not the review:
the machine holds nothing, the price is fixed, and the switch is one line.

## 6. The measurement

On a runner, 100 questions, 20 of them twice: seconds to ready, seconds of an answer, peak memory
by the container's own count (`memory.peak`), size of an answer; the image's size. Also the answers
a minute with one, two and four sandboxes ready. The limits of 3.4 are then set: the time to three
times the slowest honest answer, but 20 seconds at most; the memory to the peak and a half. With
gVisor the count of threads and the memory are measured and set apart. And bytes sent for an
answer, for row 895's cap on traffic. **The cap of requests a day is set from these**, in
`limits.json` by part d: 1,000, or less if 31 such days of answers of the mean size would send more
than half of the traffic that the cheaper offer includes. So the day's cap is reached before the
month's.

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

Row 894 waits for 886c; parts a1, a2 and a3 need only 886b. Row 864c does not block it: the two
images share only the name of a base.

**Check again before you start:** (1) whether the runtime of `eclipse-temurin:25-jre` has
`jdk.incubator.vector` (`java --list-modules`); if not, the first step starts from `25-jdk`, and
`collect.sh` leaves the compiler out; (2) `varka_explain.py --one` writes the line `ready` before
it reads, by which the keeper knows a sandbox is warm; (3) the readings of `VARKA-886.md` section
6; (4) Docker on the runner: its version, that AppArmor is on, and the lists of 5.1 against
Docker's pages on seccomp and AppArmor, read on 1 January 2027. They describe the newest Docker.
Ubuntu's `docker.io` is 29.1.3 in 26.04, and its filter and profile may lack a family that the
pages name; (5) that gVisor's source still has a part for each date; (6) that Docker passes
`nr_inodes` on, and that 1,024 open files are enough for the jars of the classpath; (7) that
Docker's own profile, of the version on the runner, still has the line `network,`; (8) the release
of gVisor, and its flag `--oci-seccomp`.

**The first run.** `varka-playground.yml` starts on a push to a branch `varka-894*` that changes
`SERVICE` or the workflow. So it runs on 894a1's own branch, before the merge.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a1 | `[VARKA-894] Answer one question in a sandbox that is then thrown away`; `varka-894a1-sandbox`, from `master` | 990 |
| a2 | `[VARKA-894] Attack each wall of the sandbox, with it and without it`; `varka-894a2-attacks`, from `master` after 894a1 merged | 860 |
| a3 | `[VARKA-894] End every sandbox when its keeper dies, hangs or may not start`; `varka-894a3-keeper`, from `master` after 894a2 merged | 440 |
| b | `[VARKA-894] Limit and count the questions before they reach a sandbox`; `varka-894b-front`, from `master` after 894a3 merged | 960 |
| c | `[VARKA-894] Let the book ask the service, or say that it is off`; `varka-894c-page`, from `master` after 894b merged | 480 |
| d | `[VARKA-894] Measure a question's cost and fix what the review found`; `varka-894d-review`, from `master` after 894c merged | 600 |

- **a1** makes the image, the keeper with its clocks and messages, the comparison with the file,
  one attack, the clock's, and the try of 3.4.2. **a2** makes the attacks from inside. **a3** makes
  what happens when the keeper fails, its checks at the start, and the column for gVisor. Until a3
  is merged nobody may say that the sandbox holds.
- **d**: the measurement; the review of 5.5, whose findings are fixed or listed here with a reason;
  the offers. d measures once with Docker alone and once with gVisor.

## 9. Outcome

Not started.

## 10. Questions for the owner

1. **Is a plain container enough between a stranger and the machine?** (a) *No: one more wall, a
   sandbox with a kernel of its own, before the service opens.* gVisor, open source, begun by
   Google and now a project of the CNCF, is a program that stands between the container and the
   kernel. It is a runtime of Docker, so the keeper starts it by one argument, and it runs on a
   rented machine. It is a third-party tool that needs your word. Two of Docker's walls mean
   something else under it (3.4.2), so which walls hold is shown by running every attack there.
   *Not known*: how much it slows an answer, and whether AVX-512 and the disassembler work in it.
   Recommended: you agree **before 894a1**, whose first run then tries it on GitHub's runner; if it
   cannot run our JVM, you hear so at the start and not at the end. a3 repeats 5.1 with it, and
   894d the measurement. *Firecracker*, by Amazon Web Services, is the stronger way, but it needs
   `/dev/kvm`, which many rented machines do not give, and another keeper, so it is not proposed.
   (b) Yes, a container on a machine that holds nothing else and is made new each week. Simpler and
   faster; a kernel fault then gives an attacker that machine until we notice. *And "new each week"
   may bring the same kernel.* Compiler Explorer does run strangers' code on a shared kernel, with
   a team and a daily watch for new kernels. On 31 December 2026 its settings said that the kernel
   waits for a fix, and closed sockets by hand meanwhile. One person cannot follow that. (c) Only a
   provider's own sandbox for each request: nothing for us to keep, but fewer providers, and the
   tests of 5.1 depend on what it lets us run.
   **Answer (1 January 2027): (a).** gVisor, tried first in 894a1.
2. **Who reviews the security?** (a) *An agent that did not build it and gets this file and the
   code, and then a person of your choice before row 895 opens the service.* Recommended: the first
   costs little and finds the common faults; the second sees what we all overlook. (b) The agent
   alone: quick, and nobody with experience of attacks has looked. (c) A paid test by a company:
   the most certain, and the dearest.
   **Answer (1 January 2027): (b), against the recommendation.** A fresh agent, and no person. 5.5
   says what it must attack and what stays unproven.
3. **Where does gVisor's `runsc` come from?** The answer to `VARKA-895.md` 10, question 8, takes
   nginx, certbot and Docker from Ubuntu's archive and does not name this fourth program. (a)
   *gVisor's own apt source*, which its page calls the preferred way. Always the newest, with the
   filter on by itself; one source that is not Ubuntu's, with its key, on the machine. Recommended.
   (b) Ubuntu's own package `runsc`, in `universe`: the same rule for all four. But in Ubuntu 26.04
   it is a build of 29 July 2024, and no later one was in the archive on 1 January 2027: the wall
   against a fault in the kernel would itself lack two years of fixes.
   **Answer (1 January 2027): (a).** gVisor's own source. 3.4.2 says how its version is pinned and
   raised.
