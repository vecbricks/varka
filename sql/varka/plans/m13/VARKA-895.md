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

The owner answers them, and question 8, before 895a (section 10 has them with a recommendation). If
one is open, this row stands still, and the book says "off".

### 3.2 The deployment

`SERVICE/RUNBOOK.md` and `SERVICE/deploy/`, which holds the machine as text: packages, the two
users, the two services that start the keeper and the front, their arguments, the proxy, the
firewall, the AppArmor profile, no swap (so that a kept text is never on the disk), and the setting
`kernel.core_pattern=core` with `apport` switched off (`VARKA-894.md` 3.4). The front's service
restarts as the keeper's does: three times in ten minutes, then it stays off. What depends on the
provider is in one file, and **no name of an account, address of a machine or secret is
committed**: the runbook says where the person who keeps it has them.

- **Nothing in GitHub can deploy.** No key of the provider is a secret of the repository. So
  whoever gets into the repository does not get the machine at once.
- **The images are built on the machine**, from a named commit. The person downloads the jars that
  the run of `varka-playground.yml` for this commit uploaded, and copies them to the machine with
  `SERVICE`. `SERVICE/build_image.sh <commit>` compares their SHA-256 with the ones typed in from
  the run's log, and builds the service's image and the attack image with Docker alone. It writes
  down the commit, the base's digest and both images' digests. They are not those of the runner's
  images, as files get new dates; so the machine's own images are the ones that 3.3 tests. *Spark
  is not built there*: that needs sbt and more memory than the machine has. GitHub drops uploads
  after 90 days at most, so the person keeps the jars.
- **The proxy**, if the owner agrees (question 8): nginx ends https on port 443 and hands requests
  to the front on the loopback address, with the visitor's address in `X-Real-IP`, written over
  whatever came. It holds 4 connections for an address and 5 seconds to *receive* a request, which
  the front cannot see behind it. **It waits 65 seconds for the front's answer**, set by name,
  since its own value is 60; `VARKA-894.md` 3.5 has the order. It opens a new connection to the
  front for each request, and closes it when the visitor goes, which are its defaults; the front
  learns from that who has gone. Its access log is off, and its error log takes only what stops the
  program (`crit`), since the other lines hold addresses.
- **The cap on traffic** is a quota of the machine's own firewall (`nftables`): after N GB a month
  sent from port 443, nothing more leaves that port. N is half of what the price includes. The
  count is saved every five minutes and read back at the start. The person's own way in does not
  count, so a full quota does not lock them out. With a fixed price and this cap **nothing that a
  visitor does can add to the bill**, and that meets the rule of 2.8.
- **The machine updates itself, its kernel first**, since every sandbox uses that kernel. Ubuntu's
  `unattended-upgrades` installs the security updates each night; Docker, nginx and certbot come
  from Ubuntu's packages too, and gVisor from Google's, which is added to its list of sources. If
  an update asks for a restart, the machine restarts at a fixed hour of the night, which Ubuntu
  does not do unless told. The weekly images and the monthly machine are no replacement: the same
  text may bring the same kernel. *Compiler Explorer switches these updates off*, and can: a job
  looks for new kernels each day, and then all machines are replaced.
- **A machine that is not updated goes off by itself.** Each hour a timer of the machine
  (`SERVICE/deploy/stale.sh`) looks: if a restart is owed for more than two days, or the last good
  update is more than three days old, it stops the keeper, and the page says "off". *The age of the
  kernel is not shown in public*: it would tell an attacker when to try.
- **The machine holds nothing else**, by 2.8, and is made new from the text every month, which also
  proves that the text is whole. The images are built anew every week.
- **The second wall** that the owner chose (`VARKA-894.md` section 10, question 1) is switched on
  by the keeper's `--runtime`.

### 3.3 The tests again, on the provider

Before any address is known to anybody, with the images that the machine built:

1. **All attacks of `VARKA-894.md` 5.1**, both runs of each, by `attack_test.py` on the machine
   itself, against `attack_expected.tsv`, and the settings against `sandbox_expected.json`. The
   second runs take walls away, so this is done on a machine that is thrown away afterwards and
   made anew from the text.
2. **From outside**, `SERVICE/remote_test.py --address <a>`, from a runner that somebody starts by
   hand: one question; a second one while the first runs; the 11th in a minute; the 5th connection;
   a forged `X-Real-IP`; a slow request; a foreign `Origin`; a scan of the machine's ports, where
   only the one of the endpoint may answer; the days left of the certificate; the headers of the
   reply. Then all logs of the machine are searched for the runner's address, also after a broken
   and a refused request: it is in none.
3. **The caps, with a low value.** The requests of a day at 5: the sixth is refused, and the page
   says "off until tomorrow". The quota of traffic at 10 MB: port 443 falls silent, the page reads
   "off", the person can still log in, and after a restart of the machine it is silent still. And
   the provider's price page is read again: nothing but outgoing traffic adds to the price.
4. **The switches**: `--off`, and the line of the site; each off and on again, with the seconds
   until the page shows it. And the machine stopped: the page reads "off".
5. **Killed from outside**: the keeper is stopped, and then killed, while a question runs. Both
   times the sandbox is gone within 30 seconds (`VARKA-894.md` 5.1).
6. **After a restart of the machine** all services are back without a hand, and a service that was
   off by `--off` stays off. With the date of the last update set back by four days, it goes off.
7. **Load**: `load_test.py` of `VARKA-894.md` 5.4, on the machine, through the proxy's door to the
   front.

### 3.4 What a second pair of eyes reads

The person of question 2 of `VARKA-894.md` gets the threat model, the results of 3.3 and the
provider's settings read with them: who may enter the account, and that it asks for a second
factor; what the machine's role may do, and it should be nothing; whether the front can reach
`169.254.169.254`, and it must not; that `core_pattern` is `core`, also after a restart; that the
running kernel is the newest installed one; open ports; where logs go and for how long; who gets
the bills. Each finding is closed or the owner accepts it by name. **An open way out of the sandbox
cannot be accepted**: then the service stays off.

### 3.5 The week with invited readers

The book's own page stays off until 895d. **The invited get a page of their own**, made by 895b:
`varka_book.py build --invited <address>` writes `play/invited.html`, which is `typed.html` with
the service's address. Nothing links to it, it asks search engines to stay away, and `build` writes
it in no other case. It takes a word from behind the `#` and sends it in the field `invite` of the
question. The lead copies this one file into the site before the week and removes it after. The
front starts with `--invite <word>` and answers "off" to a question without it. The address is
readable in that page; the word is what keeps others out. The owner invites, five to twenty people;
the three of row 887 may be among them. The word is changed at the end, and thrown away. Each
evening the person who keeps it reads: questions, the share of `ok`, `fallback`, `refused`,
`stopped` and `failed`, seconds, traffic.

**It opens when** in that week no question ended as `failed` by a fault of ours that is not fixed,
under 5 in 100 honest ones were `stopped`, the traffic of the week times five is under the quota,
and the owner says the day. Else another week after the fix.

### 3.6 After it is open

`RUNBOOK.md` has one page for each: switch it off; the weekly image; the monthly machine; a mail on
abuse, and how to shut out an address by one line of nginx; **a fault in the kernel is in the
news**: off first, then update, restart, 3.3 again, and on; a certificate that ends; a quota that
is used up; taking it down for good. Each was done once by the person who keeps it, from the text
alone, before the day.

- **A look from outside each day.** `.github/workflows/varka-service-daily.yml` runs
  `remote_test.py --daily`: one question, the days left of the certificate, whether the commit is
  the book's. It fails loudly, and GitHub mails that. It needs no key, since the address is public
  by then, and does nothing while `BOOK/service.txt` says `off`. Nobody is woken. It comes with
  895d; its first run is by hand, right after the merge.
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
| `SERVICE/RUNBOOK.md`, `SERVICE/deploy/` | a | 3.2, 3.6 |
| `SERVICE/build_image.sh` | a | 3.2 |
| `SERVICE/remote_test.py` | a | 3.3 |
| `SERVICE/front.py`, `dev/varka_book_play.py`, `dev/varka_book.py`, `BOOK/style/typed.js` and their tests | b | 3.5 |
| section 9 of this file | c | results, without names and addresses |
| `.github/workflows/varka-service-daily.yml`, `SERVICE/remote_test.py --daily` | d | 3.6 |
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
7. The proxy's text has the 65 seconds of `limits.json`, and its error log `crit`: a comparison in
   `remote_test.py --self-test`.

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

Row 895 waits for 894d and for the owner's seven choices, and its parts b and d for 888, so that
the book is public first.

**Check again before you start:** (1) the owner's answers, in writing; (2) what 894d's review left
open; (3) the second wall, and that it runs on this provider; (4) the JDK and the commit of the
image; (5) that the run of this commit still has its jars; (6) that Docker, nginx and certbot are
in the part of Ubuntu that gets security updates without a contract. One that is not is taken from
its publisher, and its source is added as gVisor's is.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-895] Describe the service's machine and test it from outside`; `varka-895a-deploy`, from `master` | 860 |
| b | `[VARKA-895] Give invited readers a page that asks the service`; `varka-895b-invited`, from `master` after 895a merged | 250 |
| c | `[VARKA-895] Plan: results of the service's tests and its invited week`; `varka-895c-results`, from `master` after 895b merged | 100 |
| d | `[VARKA-895] Let visitors type any expression into the public book`; `varka-895d-open`, from `master` after 895c merged | 100 |

- **a** and **b** are an agent's. Then the person who keeps the service runs the commands of 3.3,
  and after them the week; **c** is the agent's record of both. **d** is merged on the day that the
  owner named.

## 9. Outcome

Not started.

## 10. Questions for the owner: the seven choices of `PLAN.md` 2.8, and one more

Needed before 895a. The offers of 894d come with them.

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
7. **The day.** (a) *After the week of 3.5 and after you have read the two reports on security.*
   Recommended. (b) Together with the book: one announcement, and the book then waits.
8. **May the machine run nginx and certbot?** Both are open source and come as Ubuntu packages;
   nginx is published by F5, certbot by the Electronic Frontier Foundation. Certbot gets the
   certificate from Let's Encrypt and renews it. (a) *Yes, both.* Recommended: old, well known, and
   nginx also holds off slow requests. (b) Caddy: one program for both jobs, also open source, but
   not in every Ubuntu and less used. (c) Our own front ends https: one program less, but then our
   small server meets the network directly, and the certificate still needs a tool.
