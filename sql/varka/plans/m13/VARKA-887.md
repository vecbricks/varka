# VARKA-887: The readers' test and the agents' test

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was run for this plan.* `BOOK`
is `sql/varka/book`. The deep set is the table of `VARKA-882.md` 3.1.

## 1. Where this came from

Row H of `PLAN.md`, goals G4, G5 and G7: does anybody understand it?

**Done when** the counts of G4, G5 and G7 are reached with questions and points written down
beforehand, and what nobody found is fixed or listed.

## 2. The admission check, done

1. **The questions come before the pages, and the row comes after them.** G7 wants its 20 questions
   "written down before the pages are". The table of `PLAN.md` has row H last. So this row has a
   part that runs early, 887a, before 884a and 885a are written; `PLAN.md` section 3 now says so.
   Questions by somebody who knows the page ask what the page says, and not what a reader needs.
2. **The points of the figures have a home**: `BOOK/figures.tsv` (`VARKA-884.md` 3.4) holds each
   figure's point, written before it is drawn. G5 uses it as it is.
3. **There were rehearsals by agents** (884, 885): one agent reads, another compares. They found
   faults and prove nothing here: this row's readers are people. And an agent that is started in
   this project gets `CLAUDE.md` and the project's memory, so it knows Varka before it opens a
   page.
4. **An agent may know Varka already**, from the public repository. So a right answer does not show
   that the pages gave it. 3.4 asks the model directly, without any program of ours or of others
   around it, and has a run without the pages.

## 3. The design

### 3.1 What is written first (887a)

`sql/varka/plans/m13/results/VARKA-887-questions.md`:

- **20 questions for G7**, each with the answer that counts, in one or two sentences, and where the
  truth of it is today (code, spec or proof). Four for each of: what Varka is and when it helps; a
  query's path and when a batch goes back to Spark; what a kernel does; how we know that it is
  right; finding and reading a page, such as "how many divisions has the loop of `hour(t)` on
  AVX2?". Five have "no" or "Varka does not do that" as the answer. At least eight need two pages
  together. None can be answered by a word of the question.
- **The sheet for G4**: what an explanation must hold, in six points. Three on how the chosen
  expression runs: several rows in one step; nulls held apart from values; the one trick of this
  kernel. Three on when it declines: what the domain is; that the whole batch goes to Spark; that
  the answer, or the error, is then Spark's own. **It counts if five of six are there, in the
  reader's words, and nothing is said that is wrong about when it declines.**

Written by an agent that gets `PLAN.md`, the specs and the code, and none of the drafts for levels
1 to 4. The lead reads them; the owner may change them. **After 887a is merged they change only for
an error of fact**, with a note; not because a page lacks the answer.

### 3.2 The readers (G4 and G5)

Three people who have written Spark SQL and some Java and have never read about Varka. The owner
finds them (section 10). Each alone, an hour, by a call or in a room, with somebody who helps with
nothing but the browser:

1. **Figures first, 15 minutes.** Each figure of levels 1 to 3, without text or title, in an order
   made anew for each reader. "What does this want to tell you?" The answer is written down word
   for word.
2. **The book, 30 minutes**, from the overview, on a clock. Each reader gets one expression: `i +
   1`, `year(d)` and `CAST(i AS TINYINT)`. **Each of them can decline**: `coverage.json` has a
   `domain` for each. For one without, such as `coalesce(d, d2)` or `hour(t)`, half of the sheet
   would have nothing to ask. They may go anywhere in the book and nowhere else.
3. **The explanation, 10 minutes**, without the book: how does it run, and when does it decline?
4. "What did you look for and not find?" This list is the second result.

**Who judges**: two who did not write the pages, each alone, by the points of `figures.tsv` and the
sheet. Where they differ, the point counts as missed. *The helper does not judge.*

**What is kept**: the answers as text, under "reader 1" to "reader 3", without name, voice or
picture, and only what the reader allowed. The readers see it before it is committed.

### 3.3 When a goal is missed

- **A figure** whose point fewer than two stated is drawn anew. A figure's second test needs a
  reader who has not seen the first.
- **G4**: the points that were missed say which page failed. It is repaired, and a new set of three
  reads. After a second miss the lead stops and brings both results to the owner: more rounds, or a
  goal that says less. *No goal is lowered here.*

### 3.4 The agents (G7)

**Bare calls to a model's interface, and no agent of this project.** `dev/varka_book_ask.py`, in
Python's standard library, sends one fixed sentence, a question, and two tools that the script
itself answers: the list of pages and the text of one page, from the folder that `varka_book.py
build` wrote. A name outside of that folder is refused. So what the model knows from us is what the
script sent, and the script writes every request and answer into a file, which is the proof. Each
question is a conversation of its own, and the answer names the page it used. Another such call,
which gets the right answers and not the pages, marks right or wrong; the lead looks at every one
marked wrong, and at five marked right.

- **Three runs, by the models that builders use then.** G7 holds if **two of three** have 18 or
  more. One run could be luck, and the best of many is not a result. All three are reported.
- **One run without the two tools**, for section 2, point 4. Questions that it answers are marked.
  If it has more than 12 right, the questions are too easy: the lead is told, and the result says
  so.
- **Where it runs.** By hand, by the lead, in an empty folder on a machine without this repository.
  The script reads the key from a file that the lead names, never prints it, and it is no secret of
  the repository, so no workflow can spend it.
- **The key is a new one, made by the owner for these tests alone, with a limit of 20 dollars**
  (section 10, question 2). The limit is for everything: the runs here, their marking, runs again
  after 887c, and the reading of the post in 888b. The script counts what the calls used and stops
  at a number given at the start; the lead gives it what is left of the 20 dollars by the records
  of the runs before. So the count holds also where a provider's limit starts again each month.
- **This row does not delete the key**, since 888b still needs it. Row 888 owns that
  (`VARKA-888.md` 3.4). No file, record or pull request names the key, the account or the
  provider's address of it.
- **A cited page must hold the answer.** An answer that is right while its page is silent counts as
  not found, and the page is a finding.

### 3.5 What is fixed

Every finding gets one line in section 9: what was missed, by whom, and **fixed** with the page, or
**left** with the reason. What needs new pages or tools becomes a row of a later milestone, and the
lead files it. A fact that a page lacks is added to the page and never to the question.

### 3.6 What is deliberately unchanged

Code, specs, records, op counts. The typed-expression page is read if it is there, and is no part
of any goal here. Row 895's week with visitors is another thing.

## 4. Files

| file | part | what |
|---|---|---|
| `results/VARKA-887-questions.md` | a | 3.1 |
| `dev/varka_book_figures_sheet.py` | b | prints the figures alone, in an order by a seed |
| `dev/varka_book_ask.py` | b | 3.4 |
| `results/VARKA-887-readers.md`, `results/VARKA-887-agents.md` | b | answers and marks |
| pages, figures, texts of `BOOK` and their `.looked.json` | c | the fixes |

Hand-kept lists: `sql/varka/.agents/tools.md` for both tools; the docs job for their self-tests.

## 5. Tests, and what each is for

1. The sheet's self-test: every line of `figures.tsv` is on it, and no title, `<desc>` or point.
2. **The key is right**: in 887b, before any reader, an agent that did not write the questions
   checks each answer against the code of that day, since a year may lie between. An answer that is
   wrong by then is corrected, with a note.
3. **The asking**, by `varka_book_ask.py --self-test` against a server that is played: the first
   request holds the sentence, the question and the two tools, and nothing else; `../PLAN.md` is
   refused; the run without tools sends none; the stop at the given number works; the key is in no
   file and no output.
4. **The marking can fail**: the marker also gets three sets of answers made by hand, with 20, 17
   and 0 right, without being told. If it marks one of them otherwise, its marks are not used.
5. The checks of row 883 after each fix.

## 6. The measurement

The results of 3.2 and 3.4 are the measurement. Section 9 has one table: goal, count wanted, count
reached, round.

### 6.1 Predictions, registered before the run

1. G7 is reached at the first try. The questions with "no" as the answer are missed most.
2. G5 misses one figure or two, `cache` or `guards` among them.
3. All three readers explain how the expression runs. One does not say that the whole batch goes
   back.

## 7. Risks

1. *No three readers are found.* Two are no test of "two of three". Then 887b waits, 888 waits, and
   the owner is asked; an agent is not counted as a reader.
2. *Readers are kind* and say that all is clear. That is why they explain, and are not asked
   whether they understood.
3. *The pages are written toward the questions.* The questions are public in the repository. The
   builders of 884 and 885 are told not to open the file, and 884's and 885's reviews ask.

## 8. Sequencing

**887a** waits for the close of milestone 11 alone, since the deep set is a table of `VARKA-882.md`
already, and is merged before 884a and 885a start. **887b and c** wait for 883, 884, 885, 889 and
890 (or the owner's word that 890's parts b to d are dropped), and for 892d, since a trial that
changes the specs' form changes the pages.

**Check again before you start:** (1) for a: no text of levels 1 to 4 has been written; (2) for b:
`varka_book.py check` is clean, so the readers do not see a page marked old; (3) who the readers
are, and that none has read the posts on Varka.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-887] Plan: what a reader of the book must be able to answer`; `varka-887a-questions`, from `master` | 200 |
| b | `[VARKA-887] Test the book on three readers and on a model`; `varka-887b-readers`, from `master` after 887a merged | 550 |
| c | `[VARKA-887] Fix what the book's first readers could not find`; `varka-887c-fixes`, from `master` after 887b merged | 600 |

c may become two pull requests, figures and texts.

## 9. Outcome

Not started.

## 10. Questions for the owner

1. **Who are the three readers?** Needed about a month before 887b. (a) *Three people whom you know
   from work with Spark and who have not followed Varka*, asked by you, an hour each. Recommended:
   you can judge that they fit, and nobody is asked in public. (b) A public call, on the site or a
   list: readers without any tie to you, but they will have seen what it is about, and it announces
   a book that is not out. (c) Students of a course on databases: easy to find three, but they may
   not have written Spark SQL for work.
2. **Whose key pays for the questions to the model, and how much may it spend?** Needed before
   887b: 80 questions and their marking. (a) *A key that you make for this alone, with a limit set
   at the provider, and that you delete when row 888 has used it for the post (`VARKA-888.md` 5,
   point 3).* Recommended: a mistake costs the limit at most. (b) A key that you have already:
   nothing to set up, but its limit is not for this. (c) No key: fresh agents of this project
   answer. Free, but they know Varka before they read, and G7 would not be shown.
   **Answer (2 January 2027): (a), with a limit of 20 dollars.** A new key for this alone, deleted
   after its last use, which is in 888b. The script's first five questions give the cost of the
   whole; if that is more than the limit, the lead stops and asks before the rest.
