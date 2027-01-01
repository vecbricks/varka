# VARKA-895: The service opened

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was built or run for this
plan.* `SERVICE` is `sql/varka/service`. The front, the keeper, the sandbox and the attacks are
those of `VARKA-894.md`; its section 3 is the threat model.

## 1. Where this came from

Row P of `PLAN.md`: the last step of its 2.8, for goal G9.

**Done when** the owner's seven choices of 2.8 are in place, row 894's tests passed again on the
provider, both caps and both switches were tried, and the service is open to the public after a
week for invited readers. It closes with milestone 13 or after it; row 888 does not wait for it.

## 2. The admission check, done

1. **What row 894 proves, it proves on GitHub's runner.** On the provider the kernel, the network,
   the endpoint and the kill from outside are others. So its tests run there again (3.3), and a
   pass on the runner counts for nothing here.
2. **A container's tests look from inside. Some faults are outside of it**: a port of the machine
   that is open, a page for credentials that the *front* can reach, a role of the account with too
   many rights. 3.4 is a list for those.
3. **The page is off by one line.** `BOOK/service.txt` (`VARKA-894.md` 4.5) is `off` until 895c.
   The site is published by the lead, by a copy into its repository, so "off" needs minutes and a
   person. The front's own switch, `--off`, acts at once.
4. **Most of this row is not code.** An account, money, mail and a person. Those steps are the
   owner's, and no agent can do them: none gets a password, a key or a card.

## 3. The design

### 3.1 The seven choices, and what hangs on each

The owner answers them before 895a (section 10 has them with a recommendation). If one is open,
this row stands still, and the book says "off".

### 3.2 The deployment

`SERVICE/RUNBOOK.md` and `SERVICE/deploy/`, which holds the machine as text: packages, the two
users, the two services that start the keeper and the front, their arguments, the firewall. What
depends on the provider is in one file, and **no name of an account, address of a machine or secret
is committed**: the runbook says where the person who keeps it has them.

- **Nothing in GitHub can deploy.** No key of the provider is a secret of the repository. The
  person takes the image that a run of `varka-playground.yml` built, checks its digest against the
  run's log, and starts it. So whoever gets into the repository does not get the machine at once.
- **The machine holds nothing else**, by 2.8, and is made new from the text every month, which also
  proves that the text is whole. The image is made new every week.
- **The second wall** that the owner chose (`VARKA-894.md` section 11, question 1) is switched on
  by the keeper's `--runtime`.

### 3.3 The tests again, on the provider

Before any address is known to anybody, with the same image:

1. **All attacks of `VARKA-894.md` 6.1**, both runs of each, by `attack_test.py` on the machine
   itself. The list `SERVICE/attack_expected.tsv` says how each must end; one that ends otherwise,
   **or that did not run**, fails. The second runs, with a wall taken away, are made on a machine
   that is thrown away after them.
2. **From outside**, `SERVICE/remote_test.py --address <a>`, from a runner that somebody starts by
   hand: one question; the 11th in a minute; a forged address header; a slow request; a foreign
   `Origin`; a scan of the machine's ports, where only the one of the endpoint may answer; the age
   of the certificate; the headers of the reply.
3. **The caps, with a low value.** The requests of a day at 5: the sixth is refused, and the page
   says "off until tomorrow". The seconds of a month at 60: the same with its own sentence. **The
   provider's limit on money, set to its lowest**: the service must stop. *A mail alone is a
   failure, and then this provider is not the one.* If the provider counts with a delay, the delay
   and what it can cost at the front's cap go to the owner.
4. **The switches**: `--off`, and the line of the site; each off and on again, with the seconds
   until the page shows it. And the machine stopped: the page reads "off".
5. **Killed from outside**: the keeper is stopped while a question runs. The sandbox ends within a
   minute and is gone after the restart.

### 3.4 What a second pair of eyes reads

The person of question 2 of `VARKA-894.md` gets the threat model, the results of 3.3 and the
provider's settings read with them: who may enter the account, and that it asks for a second
factor; what the machine's role may do, and it should be nothing; whether the front can reach
`169.254.169.254`, and it must not; open ports; where logs go and for how long; who gets the bills.
Each finding is closed or the owner accepts it by name. **An open way out of the sandbox cannot be
accepted**: then the service stays off.

### 3.5 The week with invited readers

The front starts with `--invite <word>`, and the page sends the word if its address has it behind
the `#`. The owner invites, five to twenty people; the three of row 887 may be among them. The word
is changed at the end, and thrown away. Each evening the person who keeps it reads: questions, the
share of `ok`, `fallback`, `refused`, `stopped` and `failed`, seconds, cost.

**It opens when** in that week no question ended as `failed` by a fault of ours that is not fixed,
under 5 in 100 honest ones were `stopped`, the cost of the week times five is under the month's
cap, and the owner says the day. Else another week after the fix.

### 3.6 After it is open

`RUNBOOK.md` has one page for each: switch it off; the weekly image; the monthly machine; a mail on
abuse; a certificate that ends; a cap that is reached; taking it down for good. Each was done once
by the person who keeps it, from the text alone, before the day.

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
| `SERVICE/attack_expected.tsv`, `SERVICE/remote_test.py` | a | 3.3 |
| `SERVICE/front.py` | a | `--invite` |
| section 9 of this file | b | results, without names and addresses |
| `BOOK/service.txt`, `docs/sql-varka.md` | c | the one line; a sentence on the service |

Hand-kept lists: `sql/varka/.agents/tools.md`; `MAP.md`; the docs job for `remote_test.py
--self-test`.

## 5. Tests, and what each is for

1. 3.3, whole, with its output kept by the lead and its result in section 9.
2. `remote_test.py --self-test`, in the docs job, against a front on the loopback address with one
   limit taken out at a time: the test must see each. *Else "all passed" from outside means
   little.*
3. `--invite`: no word, a wrong word and the word, in `front_test.py`. A wrong one reads as "off",
   so that it does not tell that there is a word.
4. The runbook, by the person who keeps it, who did not write it. Each place where they had to ask
   is a fault of the text.
5. After 895c: the book with the service on, by hand, from a phone and with scripts off.

## 6. The measurement

Section 9 gets the seconds and the memory of `VARKA-894.md` section 7 again on the provider, 100
questions; the counts of the week; the cost of the week, and what it makes in a month.

### 6.1 Predictions, registered before the run

1. One test that passed on the runner fails on the provider: the address of the visitor behind the
   endpoint, or a limit of memory.
2. In the week under 200 questions come, and over half of them are ones that the book has recorded.
3. The most frequent outcome but `ok` is `refused` for a function that Varka does not have.

## 7. Risks

1. *No person is found who keeps it.* Then it is not opened (2.8), and G9 stays open.
2. *The bill.* The front's cap stops first, the provider's limit second. Both were seen to stop.
3. *Abuse that we did not think of.* The switch is one argument, and the book loses nothing by it.
   When in doubt it is switched off first and understood then.
4. *The provider changes its terms or its machine.* 3.3 is run again after each change of the
   machine's kind, and once in three months.

## 8. Sequencing

Row 895 waits for 894d and for the owner's seven choices, and its part c for 888, so that the book
is public first.

**Check again before you start:** (1) the owner's answers, in writing; (2) what 894d's review left
open; (3) the second wall, and that it runs on this provider; (4) the JDK and the commit of the
image.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-895] Describe the service's machine and test it from outside`; `varka-895a-deploy`, from `master` | 750 |
| b | `[VARKA-895] Plan: results of the service's tests on its provider`; `varka-895b-results`, from `master` after 895a merged | 100 |
| c | `[VARKA-895] Let visitors type any expression into the public book`; `varka-895c-open`, from `master` after 895b merged | 50 |

- **a** is an agent's. **b** needs the account: the person who keeps the service runs the commands,
  the agent reads the output and writes the results. **c** is merged on the day that the owner
  named, after the week.

## 9. Outcome

Not started.

## 10. Questions for the owner: the seven choices of `PLAN.md` 2.8

Needed before 895a. The offers of 894d come with them.

1. **Which provider, and in whose name?** (a) *The one of 894d's two offers whose limit on money
   stops the service and that runs the second wall; the account is yours or your organisation's.*
   Recommended. (b) A machine that you have already. No new contract, but 2.8 wants one that holds
   nothing else.
2. **The cap a month, and who pays?** (a) *Twice the measured cost at 50 questions a day.*
   Recommended: room for a good day, and a bad one is stopped. (b) A sum that you name first; the
   count of sandboxes then follows from it.
3. **Which address?** (a) *The provider's own.* Nothing to renew; it looks foreign, and changes
   with the provider. Recommended for the first months, since the page alone uses it. (b) A name of
   ours: it stays, and costs a domain and its care.
4. **Who gets mail about abuse?** (a) *A new address for this alone, read by the person of question
   6.* Recommended. (b) Your own: no new mailbox, and it is public from then on.
5. **Which CPU?** (a) *One with AVX-512, if the offer's price is under twice the other's.* It is
   what the project leads with. Recommended. (b) AVX2: cheaper and everywhere; the page says so,
   and some kernels have another form there.
6. **Who keeps it?** A person by name, and one who stands in. About what the week shows in hours a
   month. There is no recommendation but this: without both it is not opened.
7. **The day.** (a) *After the week of 3.5 and after you have read the two reports on security.*
   Recommended. (b) Together with the book: one announcement, and the book then waits.
