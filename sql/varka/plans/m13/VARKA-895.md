# VARKA-895: The service opened

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was built or run for this
plan.* `SERVICE` is `sql/varka/service`. The front, the keeper, the sandbox and the attacks are
those of `VARKA-894.md`; its 3.1 is the threat model.

## 1. Where this came from

Row P of `PLAN.md`: the last step of its 2.8, for goal G9.

**Done when** the owner's seven choices of 2.8 are in place, row 894's tests passed again on the
provider, both caps (requests a day, traffic a month) and both switches were tried, and the service
is open to the public after a week for invited readers. It closes with milestone 13 or after it;
row 888 does not wait for it.

## 2. The admission check, done

1. **What row 894 proves, it proves on GitHub's runner.** On the provider the kernel, the network,
   Docker and the proxy for https are others. So its tests run there again (3.3), and a pass on the
   runner counts for nothing here.
2. **A container's tests look from inside. Some faults are outside of it**: a port of the machine
   that is open, a page for credentials that the *front* can reach, a role of the account with too
   many rights. 3.4 is a list for those.
3. **The page is off by one line.** `BOOK/service.txt` (`VARKA-894.md` 3.6) is `off` until 895d. So
   invited readers need a page of their own before (3.5). The site is published by the lead, by a
   copy into its repository, so "off" needs minutes and a person. The front's own switch, `--off`,
   acts at once.
4. **Most of this row is not code.** An account, money, mail and a person. Those steps are the
   owner's, and no agent can do them: none gets a password, a key or a card.
5. **A machine at a fixed price brings no https.** The book's site is https, and a browser does not
   let its page ask a plain http address. So the machine needs a certificate, and for that a name
   and a program that renews it: questions 3 and 8.

## 3. The design

### 3.1 The seven choices, and what hangs on each

The owner answers the first six before 895a1 (section 10 has them with a recommendation). If one of
these is open, this row stands still, and the book says "off". **The seventh, the day, comes before
895d**: it is made from the results of 3.3, 3.4 and 3.5, which do not exist before.

### 3.2 The deployment

`SERVICE/RUNBOOK.md` and `SERVICE/deploy/`, which holds the machine as text: packages, the two
users, the two services that start the keeper and the front, their arguments, the proxy, the
firewall, the AppArmor profile, no swap (so that a kept text is never on the disk), and the setting
`kernel.core_pattern=core` with `apport` switched off (`VARKA-894.md` 3.4), and the journal with
`MaxRetentionSec=30day`, since it keeps by size alone unless told; no other log file has a line of
ours. The front's service restarts as the keeper's does: three times in ten minutes, then it stays
off. What depends on the provider is in one file, and **no name of an account, address of a machine
or secret is committed**: the runbook says where the person who keeps it has them.

- **Nothing in GitHub can deploy.** No key of the provider is a secret of the repository. So
  whoever gets into the repository does not get the machine at once.
- **The images are built on the machine**, from a named commit. The machine checks out that commit,
  since the repository is public and the image takes files from `dev` and `BOOK` too. The person
  downloads the jars that the run of `varka-playground.yml` for this commit uploaded, and copies
  them there. `SERVICE/build_image.sh <commit>` stops unless the checkout is clean and at that
  commit and the jars name the same one; it compares their SHA-256 with the ones typed in from the
  run's log, and builds the service's image and the attack image with Docker alone, by `--pull
  --no-cache`, since a kept layer would hold last week's packages. It writes down the commit, the
  base's digest and both images' digests. They are not those of the runner's images, as files get
  new dates; so the machine's own images are the ones that 3.3 tests. *Spark is not built there*:
  that needs sbt and more memory than the machine has. GitHub drops uploads after 90 days at most,
  so the person keeps the jars.
- **The proxy**: nginx ends https on port 443 and hands requests to the front on the loopback
  address, with the visitor's address in `X-Real-IP`, written over whatever came. **Every value
  below is set by name**, since nginx's own are others.
- **What the proxy holds, and what it cannot.** `client_header_timeout 5s` is for the whole header.
  `client_body_timeout` is only for the time between two reads, so a body of 4 KB could take hours.
  So the proxy does not wait for the body: with `proxy_request_buffering off` and
  `proxy_http_version 1.1` the front gets it as it comes, also one without a length, and measures
  the 5 seconds itself. The front also counts the connections of an address (`VARKA-894.md` 3.5).
  `limit_conn` is not used: it counts a connection only when its header is whole, and an IPv6
  address by all of its bits. Each connection has one request (`keepalive_timeout 0`, no HTTP/2).
- **Nothing that a visitor typed reaches the disk.** An answer of up to 1 MB holds the text, and
  nginx writes what does not fit its buffers, 8 of 4 or 8 KB, to a temporary file. So
  `proxy_max_temp_file_size 0`, and `proxy_buffers 20 64k`, which hold a whole answer, so that a
  slow reader does not hold the front. `client_max_body_size 4k` with `client_body_buffer_size 8k`
  is for the question.
- **It waits 65 seconds for the front's answer**, as its own value is 60; `VARKA-894.md` 3.5 has
  the order. It opens a new connection to the front for each request (`Connection: close`), and
  closes it when the visitor goes; the front learns from that who has gone.
- **It logs nothing.** The access log is off, and the error log goes to `/dev/null`: lines at every
  level can hold an address, and logs that others have published show a failed start of https at
  `crit`, with one. That nginx does not run is seen from the service manager.
- **The firewall** (`nftables`, a table of our own). In: 443 and 80, and the person's way in, which
  answers the person's own addresses alone; the provider's console is there if those change.
  Packets to other ports get no answer. An IPv4 address or an IPv6 /64 may have **8 connections
  open** to 80 and 443 together, in whatever state (`ct count`): this is what holds connections
  that never send a header. Out: no user but root reaches `169.254.169.254`, so neither the front
  nor nginx does. Docker's page on Ubuntu says that it does not support rules made by `nft` beside
  its own. No sandbox has a network, so Docker is told to make none (`iptables` and `ip6tables`
  off), and 3.3 tests ours after Docker has started.
- **The certificate** is got over port 80, which certbot's way without a key for the name server
  needs. Certbot is Ubuntu's package, and a timer runs its renewal; 3.3 sees one renewal. Port 80
  serves the challenge's folder and refuses everything else. The certificate's own key and
  certbot's account are then on the machine, which is made new each month and gets a new one.
- **The cap on traffic** is a quota of the same firewall. It counts **everything that the machine
  sends**, by IPv4 and IPv6, but for the person's own way in, so a full quota does not lock them
  out. After N GB in a month nothing more leaves ports 443 and 80. N is half of what the price
  includes, which leaves room for the machine's own updates. The count is saved every five minutes
  and read back at the start. A timer sets it to zero on the first of the month, by the month that
  is saved beside it, so that a machine that was off on that day does it at its start. A machine
  made new in the middle of a month gets the old one's count. With a fixed price and this cap
  **nothing that a visitor does can add to the bill**, and that meets the rule of 2.8.
- **The machine updates itself, its kernel first**, since every sandbox uses that kernel. Ubuntu's
  `unattended-upgrades` installs the security updates each night, and reads the part `-security` of
  the archive by itself, for `main` and `universe` alike. **nginx, certbot and Docker are Ubuntu's
  packages**, as the owner chose (question 8), and so is containerd; the next point says what that
  is worth. **gVisor's `runsc` comes from gVisor's own source, and is not updated by itself**: it
  stays at the release that `SERVICE/gvisor.txt` names, which the attacks have passed, and the
  person raises it each week with the images (`VARKA-894.md` 3.4.2). So that source is left out of
  `Origins-Pattern`, and `unattended-upgrade --dry-run --debug` shows that it is. If an update asks
  for a restart, the machine restarts at a fixed hour of the night, which Ubuntu does not do unless
  told. The weekly images and the monthly machine are no replacement: the same text may bring the
  same kernel. *Compiler Explorer switches these updates off*, and can: a job looks for new kernels
  each day, and then all machines are replaced.
- **How long Ubuntu mends them.** By its own pages `main` is maintained by Canonical, and a release
  with long support gets security updates there for five years. `universe` is maintained by the
  community, and the pages promise no time for it; Ubuntu Pro, a contract with Canonical, covers
  both for ten years. In the archive of Ubuntu 26.04, read on 1 January 2027:

  | package | component | security updates |
  | :--- | :--- | :--- |
  | `nginx` 1.28.3, `containerd` 2.2.2, `runc` 1.4.0, the kernel | `main` | five years, to 2031 |
  | `docker.io` 29.1.3, `certbot` 4.0.0 | `universe` | none promised; each had at least one |
  | `runsc`, a build of 29 July 2024, **not used** | `universe` | none promised; none seen |

  So the program that builds the sandbox's walls is in the part without a promise, while what runs
  below it, containerd and runc, is in the other. Certbot's page calls such packages those of
  others, often out of date; certbot opens no port, and its failure is seen in the days left of the
  certificate.
- **Ubuntu's Docker can start `runsc`, by the documentation.** Docker's page on other runtimes names
  gVisor and registers it in `/etc/docker/daemon.json`, which is a setting of Docker and not of who
  packed it; gVisor's page names no oldest Docker. Nobody has tried this pair for us: 894a1 does,
  or 3.3 here.
- **A machine that is not updated goes off by itself.** Each hour a timer of the machine
  (`SERVICE/deploy/stale.sh`) looks: if a restart is owed for more than two days, if the last run
  of `unattended-upgrades` that ended without an error is more than three days old, or if the
  archive has had a newer nginx, Docker, containerd, runc or certbot for three days, or if the
  pinned gVisor is more than 14 days old, which is one weekly raise left out, it stops the keeper,
  and the page says "off". It also runs before each start of the keeper, so a restart does not
  bring back what is stale. The person finds the cause, and starts the keeper by hand. **The images
  are watched in the same way**: the keeper also stops if they were built more than 14 days ago, or
  if the base's tag has had another digest than theirs for 14 days. The script asks the registry
  for that digest and keeps the day on which it first saw the new one; if the registry did not
  answer for three days, that counts as stale too. *It cannot see a fix that Ubuntu has not made
  yet.* So the runbook has one look each week: Docker's and gVisor's own lists of faults against
  the versions on the machine. A way out of the sandbox that is known and not fixed here means off.
  *The age of the kernel is not shown in public*: it would tell an attacker when to try.
- **The machine holds nothing else**, by 2.8, and is made new from the text every month, which also
  proves that the text is whole. The images are built anew every week, from a commit that has that
  week's digest of the base (`VARKA-894.md` 3.3).
- **The second wall** that the owner chose (`VARKA-894.md` section 10, question 1) is switched on
  by the keeper's `--runtime`.

### 3.3 The tests again, on the provider

With the images that the machine built. **Point 1 comes first, on a machine that is thrown away**:
nginx and the front are not started there, and it holds no certificate, no key, no count of a
quota. Everything after it is on the machine made anew. An address is no secret even then, since
Let's Encrypt puts every certificate into public lists with its name. So from point 2 until the
opening the front runs with `--invite` (3.5).

1. **All attacks of `VARKA-894.md` 5.1**, both runs of each, by `attack_test.py` on the machine
   itself, against `attack_expected.tsv`, and the settings against `sandbox_expected.json`. The
   second runs take walls away, and one of them lets a script run as root.
2. **From outside**, `SERVICE/remote_test.py --address <a>`, from a runner that somebody starts by
   hand, by `.github/workflows/varka-service-remote.yml` (`workflow_dispatch`, with the address and
   the word of 3.5 as its inputs). GitHub offers such a button only for a file on the default
   branch, so 895a2 and 895b are merged before the tests run. The log is public: the program reads
   the word from the event's file, and masks it before anything is printed. It asks: one question;
   a second one while the first runs; the 11th in a minute; the 5th connection with a whole header
   and a body that does not end; the 9th that sends nothing; a header that comes byte by byte, a
   body that does, and one without a length: each ends after 5 seconds; the same over IPv6, if the
   runner has it; a forged `X-Real-IP`; a foreign `Origin`; a broken start of https; a scan of the
   machine's ports, IPv4 and IPv6, where 443 and 80 answer and no other; port 80 gives nothing but
   a challenge; the days left of the certificate, and on the machine `certbot renew --dry-run`
   passes; the headers of the reply. Then all logs of the machine are searched for the runner's
   address, also after a broken and a refused request: it is in none. And after an answer of 900 KB
   to a slow reader, nginx's folders for temporary files are empty, and were at every look during
   it.
3. **The caps, with a low value.** The requests of a day at 5: the sixth is refused, and the page
   says "off until tomorrow". The quota of traffic at 10 MB: ports 443 and 80 fall silent, over
   IPv6 too, the page reads "off", the person can still log in, and after a restart of the machine
   they are silent still. With the saved month set back by one, they answer after the next start.
   And the provider's price page is read again: nothing but outgoing traffic adds to the price.
4. **The switches**: `--off`, and the line of the site; each off and on again, with the seconds
   until the page shows it. And the machine stopped: the page reads "off".
5. **Killed from outside**: the keeper is stopped, and then killed, while a question runs. Both
   times the sandbox is gone within 30 seconds (`VARKA-894.md` 5.1).
6. **After a restart of the machine** all services are back without a hand, and a service that was
   off by `--off` stays off. With the date of the last update set back by four days, it goes off,
   and stays off after one more restart. The same with the day of the images' build, and then the
   day on which a newer base was first seen, each set back by 15 days. No container of ours is left
   from before.
7. **Load**: `load_test.py` of `VARKA-894.md` 5.4, on the machine, through the proxy's door to the
   front, with `--invite <word>`. *Without the word the front says "off" to each question, and the
   test would pass over a service that did nothing*: so it fails if no answer is `ok`. The same
   holds for every question of points 2 to 6: the page that asks is `invited.html`, and each
   program takes the word.
8. **Who reaches what**: as the user of the front and of nginx, `169.254.169.254` gives nothing;
   the journal's setting reads 30 days; the firewall's rules are all there after Docker was
   restarted.

### 3.4 What the review reads on the provider

No person reviews it, by the owner's answer (`VARKA-894.md` 10, question 2). A fresh agent that
built none of it does, by the rules of `VARKA-894.md` 5.5. **It gets no way into the account or the
machine**: no agent holds a password or a key here. So the person who keeps the service gives it the
results of 3.3, and the output of the runbook's command `SERVICE/deploy/show_state.sh`, which prints
the settings of the machine and no secret, and copies the provider's settings out by hand.

It reads in them: who may enter the account, and that it asks for a second factor; what the
machine's role may do, and it should be nothing; that point 8 of 3.3 holds; that `core_pattern` is
`core`, also after a restart; that the running kernel is the newest installed one; the versions
against their published faults; open ports; where logs go and for how long; who gets the bills. And
it attacks from outside: `VARKA-894.md` 5.5, points 3, 4 and 6, against the address, with the word,
in the limits that the provider's terms allow. Each finding is closed or the owner accepts it by
name. **An open way out of the sandbox cannot be accepted**: then the service stays off.

*Weaker than a person beside the screen*: the agent sees what it is given, and a setting that nobody
copied out is not seen. Its report lists what it did not get.

### 3.5 The week with invited readers

The book's own page stays off until 895d. **The invited get a page of their own**, made by 895b:
`varka_book.py build --invited <address>` writes `play/invited.html`, which is `typed.html` with
the service's address. Nothing links to it, it asks search engines to stay away, and `build` writes
it in no other case. It takes a word from behind the `#` and sends it in the field `invite` of the
question. The lead copies this one file into the site before the week and removes it after. The
front starts with `--invite <word>` and answers "off" to a question without it. The address is
readable in that page; the word is what keeps others out. The owner invites, five to twenty people;
the three of row 887 may be among them. Each evening the person who keeps it reads: questions, the
share of `ok`, `fallback`, `refused`, `stopped` and `failed`, seconds, traffic.

**It opens when** in that week no question ended as `failed` by a fault of ours that is not fixed,
under 5 in 100 honest ones were `stopped`, the traffic of the week times five is under the quota,
and the owner says the day. Else another week after the fix.

**On the day it opens, and before 895d is merged, the person starts the front again without
`--invite`.** Then `remote_test.py --daily --address <a>`, by hand, asks as the public page does,
without a word, and must get an answer. Without this step every visitor would read "off" behind a
page that says "on".

### 3.6 After it is open

`RUNBOOK.md` has one page for each: switch it off; the weekly image; the monthly machine; a mail on
abuse, and how to shut out an address by one line of the firewall; **a fault in the kernel is in
the news**: off first, then update, restart, 3.3 again, and on; a certificate that ends; a quota
that is used up; taking it down for good. Each was done once by the person who keeps it, from the
text alone, before the day.

- **A look from outside each day.** `.github/workflows/varka-service-daily.yml` runs
  `remote_test.py --daily`: one question, the days left of the certificate, whether the commit is
  the book's. It fails loudly, and GitHub mails that. It needs no key, since the address is public
  by then, and the workflow does nothing while `BOOK/service.txt` says `off`. The program itself,
  with `--address`, always asks. Nobody is woken. `--daily` comes with 895b, since the step of 3.5
  needs it; the workflow comes with 895d, and its first run is by hand, right after the merge.
- **A new release of the book and the service move together**: the page shows the service's commit,
  and a sentence if it is another one than the book's.
- **After three months** the lead brings the counts to the owner: if nobody uses it, it ends
  (`PLAN.md` section 4). The date stands in the runbook.

### 3.7 What is deliberately unchanged

The sandbox's settings and the gates: a change there is a change of row 894's code, with its tests.
No kernel, no op count.

## 4. Files

| file | part | what |
|---|---|---|
| `SERVICE/RUNBOOK.md`, `SERVICE/deploy/`: the proxy, the firewall with its quota, the updates, `stale.sh` | a1 | 3.2, 3.6 |
| `SERVICE/build_image.sh` | a1 | 3.2 |
| `SERVICE/remote_test.py` | a2; the word and `--daily` b | 3.3, 3.5 |
| `.github/workflows/varka-service-remote.yml` | a2; the word as its input b | 3.3, point 2: started by hand |
| `SERVICE/load_test.py`: `--invite <word>` | b | 3.3, point 7 |
| `SERVICE/front.py`, `dev/varka_book_play.py`, `dev/varka_book.py`, `BOOK/style/typed.js` and their tests | b | 3.5 |
| section 9 of this file | c | results, without names and addresses |
| `.github/workflows/varka-service-daily.yml` | d | 3.6 |
| `BOOK/service.txt`, `docs/sql-varka.md` | d | the one line; a sentence on the service |

Hand-kept lists: `sql/varka/.agents/tools.md`; `MAP.md`; the docs job for `remote_test.py
--self-test`.

## 5. Tests, and what each is for

1. 3.3, whole, with its output kept by the lead and its result in section 9.
2. `remote_test.py --self-test`, in the docs job, against a front on the loopback address with one
   limit taken out at a time: the test must see each. *Else "all passed" from outside means
   little.*
3. `--invite`: no word, a wrong word and the word, in `front_test.py`. A wrong one reads as "off",
   so that it does not tell that there is a word. In Node: `invited.html` sends the word from
   behind the `#`, and nothing until the button is pressed; `typed.html` sends no such field. In
   the self-test of `varka_book.py`: a `build` without `--invited` writes no such page, and no page
   links to it.
4. The runbook, by the person who keeps it, who did not write it. Each place where they had to ask
   is a fault of the text.
5. After 895d: the book with the service on, by hand, from a phone and with scripts off.
6. `build_image.sh` with one byte of a jar changed: it stops before it builds.
7. The proxy's text has the 65 seconds of `limits.json` and each value of 3.2 that is set by name:
   a comparison in `remote_test.py --self-test`.
8. `remote_test.py --daily` against a front with `--invite` must fail, and against one without must
   pass, in the same self-test. *This is the step that is easily forgotten on the day.*
9. `load_test.py` and `remote_test.py` against a front with `--invite`, in the same self-test:
   without the word both must fail, with it both must pass.

## 6. The measurement

Section 9 gets the seconds and the memory of `VARKA-894.md` section 6 again on the provider, 100
questions; the counts of the week; the traffic of the week, and what it makes in a month.

### 6.1 Predictions, registered before the run

1. One test that passed on the runner fails on the provider: the address of the visitor behind the
   proxy, or a limit of memory.
2. In the week under 200 questions come, and over half of them are ones that the book has recorded.
3. The most frequent outcome but `ok` is `refused` for a function that Varka does not have.

## 7. Risks

1. *No person is found who keeps it.* Then it is not opened (2.8), and G9 stays open.
2. *The bill.* The price is fixed, and the quota of traffic was seen to stop. What is left is a
   provider that changes its prices; the person reads its mail.
3. *Abuse that we did not think of.* The switch is one argument, and the book loses nothing by it.
   When in doubt it is switched off first and understood then.
4. *The provider changes its terms or its machine.* 3.3 is run again after each change of the
   machine's kind, and once in three months.

## 8. Sequencing

Row 895 waits for 894d and for the owner's choices 1 to 6, its part d for the seventh, and its
parts b and d for 888, so that the book is public first.

**Check again before you start:** (1) the owner's answers, in writing; (2) what 894d's review left
open, and the five sentences on what stays unproven; (3) the second wall, and that it runs on this
provider; (4) the JDK and the commit of the image; (5) that the run of this commit still has its
jars; (6) where nginx, certbot, Docker, containerd and runc stand in the archive of the release
that the machine gets, and that `SERVICE/gvisor.txt` names a release of the last 14 days; (7) that
Docker makes no rules of its own with the setting of 3.2, and how `ct count` and the quota read on
the machine's `nft`.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a1 | `[VARKA-895] Describe the service's machine as text`; `varka-895a1-deploy`, from `master` | 660 |
| a2 | `[VARKA-895] Test the service's machine from outside`; `varka-895a2-remote`, from `master` after 895a1 merged | 410 |
| b | `[VARKA-895] Give invited readers a page that asks the service`; `varka-895b-invited`, from `master` after 895a2 merged | 310 |
| c | `[VARKA-895] Plan: results of the service's tests and its invited week`; `varka-895c-results`, from `master` after 895b merged | 100 |
| d | `[VARKA-895] Let visitors type any expression into the public book`; `varka-895d-open`, from `master` after 895c merged | 70 |

- **a1**, **a2** and **b** are an agent's. Then the person who keeps the service runs the commands
  of 3.3, and after them the week; **c** is the agent's record of both. **d** is merged on the day
  that the owner named, after the step of 3.5: the front without `--invite`, and an answer to a
  question without a word.

## 9. Outcome

Not started.

## 10. Questions for the owner: the seven choices of `PLAN.md` 2.8, and one more

Needed before 895a1, but for the seventh, which is needed before 895d. The offers of 894d come with
them. Question 8 is answered; the seven are open.

1. **Which provider, and in whose name?** (a) *The cheaper of 894d's two machines at a fixed price
   that runs the second wall; the account is yours or your organisation's.* Recommended. (b) A
   machine that you have already. No new contract, but 2.8 wants one that holds nothing else.
2. **The price a month, and who pays?** The price is fixed, so this is the cap too. (a) *The
   smallest machine that holds two sandboxes ready*, and half of its included traffic as the quota.
   Recommended: 894d measures what that takes. (b) A sum that you name first; the count of
   sandboxes then follows from it.
3. **Which address?** It needs a certificate, and a certificate needs a name. (a) *A name of ours,
   under a domain that you have or buy.* It stays when the provider changes. Recommended. (b) The
   name that the provider gives to the machine: no domain to pay for, but whether a certificate can
   be had for it depends on the provider, and it changes with the machine, which is made new each
   month.
4. **Who gets mail about abuse?** (a) *A new address for this alone, read by the person who keeps
   the service.* It takes mail on privacy too, and stands under the page's field. Recommended. (b)
   Your own: no new mailbox, and it is public from then on.
5. **Which CPU?** (a) *One with AVX-512, if the offer's price is under twice the other's.* It is
   what the project leads with. Recommended. (b) AVX2: cheaper and everywhere; the page says so,
   and some kernels have another form there.
6. **Who keeps it?** A person by name, and one who stands in. The week of 3.5 is the first measure
   of the hours: Compiler Explorer's report on cost counts none. There is no recommendation but
   this: without both it is not opened.
7. **The day.** (a) *After the week of 3.5 and after you have read the agents' two reports on
   security (`VARKA-894.md` 5.5, 3.4 here) and what they leave unproven.* Recommended. (b) Together
   with the book: one announcement, and the book then waits.
8. **May the machine run nginx, certbot and Docker, each from where it is kept up to date?** All
   are open source. nginx is published by F5 and comes as Ubuntu's package. Certbot is published by
   the Electronic Frontier Foundation, which recommends its snap; it gets the certificate from
   Let's Encrypt and renews it. Docker comes from the source of Docker, Inc., since Ubuntu's
   package is in the part without promised fixes. (a) *Yes, all three.* Recommended: old and well
   known. (b) Caddy: one program for both jobs, also open source, but not in every Ubuntu and less
   used. (c) Our own front ends https: one program less, but then our small server meets the
   network directly, and the certificate still needs a tool.
   **Answer (1 January 2027): nginx, certbot and Docker, all three from Ubuntu's own archive,
   against the recommendation.** One source, one key and one way of updating. 3.2 says which part
   of the archive holds each and for how long it is mended. gVisor's `runsc` is the one exception,
   by the answer to `VARKA-894.md` 10, question 3: it comes from its own source. Ubuntu Pro is not
   part of it either.
