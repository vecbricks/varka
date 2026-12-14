#!/usr/bin/env python3
#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
"""Mirror the milestone plans' task tables as GitHub issues (VARKA-183, scope item 38).

    dev/varka_issues.py                  # dry run: print the rule and what would change
    dev/varka_issues.py --apply          # open, update and close issues through gh
    dev/varka_issues.py --plan sql/varka/plans/m6/PLAN.md --repo vecbricks/varka

The task table in a milestone's plan (sql/varka/plans/m<n>/PLAN.md, section 3) is the source of
truth for what the project is doing. "The current plan" below is the newest one, the highest
<n>, which is the next milestone's while the milestone in flight still runs
(sql/varka/plans/README.md names that one);
the issues are the view GitHub shows a newcomer. Each open row is one issue titled
"[VARKA-<n>] <the row's title>", carrying the row's text, its origin and size, and links to
the plan and to the task's own plan file when it has one. When a row turns done or
withdrawn, its issue is closed with the row's outcome quoted. Nothing flows the other way:
edit the row, and this script brings the issue to it.

Every plan is read, not only the current one, because a milestone's last rows can still be
open when the next plan merges. The current plan's rows open new issues, and so do the rows of
the plan before it: the next milestone's plan is opened while the current milestone still runs
and adds rows. An earlier plan's rows keep the issues they already have in step - one still
open there stays open, one done, withdrawn or moved is closed - and get none new, so a
milestone mirrored before this script existed opens nothing. A task number in two plans is
the later plan's row: the earlier row's "Moved" marker is the record of the move, and the issue
follows the row to its new milestone.

The rule, since the tables' status vocabulary is not uniform: a row's state is its first
bold marker. A marker beginning with "Done" (Done, DONE, "Done, negative") closes the issue
as completed; "Withdrawn" or "Moved" closes it as not planned; any other marker (Scoped,
Planned, Built, "Step 1 done", "Census drafted") is in progress and the issue stays open with
the marker in its body; a row with no marker is open and not started. So no row is left
unclassified, and the dry run prints each row's state next to the marker it read.

Labels: "task", "milestone-<n>" for the plan the row is in, and "good first issue" for the
rows listed in
dev/varka_good_first_tasks.txt, a hand-kept list of at most five rows a newcomer can
finish in a day. .github/workflows/varka-issues.yml runs this with --apply on every push to master
that touches a milestone plan, so the mirror follows the table without anyone remembering.
"""

import argparse
import glob
import json
import os
import re
import subprocess
import sys
from dataclasses import dataclass

import varka_plan_rows

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PLANS_DIR = os.path.join(REPO_ROOT, "sql", "varka", "plans")
GOOD_FIRST_FILE = os.path.join(REPO_ROOT, "dev", "varka_good_first_tasks.txt")
MIRROR_LINE = (
    "*Mirrored from the task table by `dev/varka_issues.py`; edit the row, not this issue.*"
)


@dataclass
class Row:
    number: int
    text: str
    origin: str
    size: str
    plan: str = ""  # the m<n>/PLAN.md the row is in, below sql/varka/plans
    milestone: int = 0


@dataclass
class State:
    kind: str  # "open", "done" or "withdrawn"
    marker: str  # the bold marker read, or "not started"


def all_plans(plans_dir=PLANS_DIR):
    """Every m<n>/PLAN.md with its milestone number, the highest first. A milestone folder that
    holds only a scope catalogue (m<n>/SCOPE.md) has no plan yet and is not listed.

    >>> import tempfile
    >>> d = tempfile.mkdtemp()
    >>> for n in (5, 12, 6):
    ...     os.makedirs(os.path.join(d, f"m{n}"))
    ...     open(os.path.join(d, f"m{n}", "PLAN.md"), "w").close()
    >>> [(os.path.relpath(path, d), n) for path, n in all_plans(d)]
    [('m12/PLAN.md', 12), ('m6/PLAN.md', 6), ('m5/PLAN.md', 5)]
    """
    plans = {}
    for path in glob.glob(os.path.join(plans_dir, "m*", "PLAN.md")):
        m = re.fullmatch(r"m(\d+)", os.path.basename(os.path.dirname(path)))
        if m:
            plans[int(m.group(1))] = path
    if not plans:
        sys.exit(f"no m<n>/PLAN.md under {plans_dir}")
    return [(plans[n], n) for n in sorted(plans, reverse=True)]


def current_plan(plans_dir=PLANS_DIR):
    """The highest-numbered m<n>/PLAN.md, and its milestone number.

    >>> import tempfile
    >>> d = tempfile.mkdtemp()
    >>> for n in (5, 12, 6):
    ...     os.makedirs(os.path.join(d, f"m{n}"))
    ...     open(os.path.join(d, f"m{n}", "PLAN.md"), "w").close()
    >>> os.path.relpath(current_plan(d)[0], d), current_plan(d)[1]
    ('m12/PLAN.md', 12)
    """
    return all_plans(plans_dir)[0]


def rows_of_plans(plans):
    """The rows of every plan's task table, given as (plan name, milestone, rows) with the highest
    milestone first, each task number taken from the highest plan that has it as a live row: a row
    moved to a later milestone is that milestone's, and its earlier "Moved" marker is the record of
    the move; a row moved back is the earlier milestone's, and the later plan's "Moved back" marker
    is the record. A number every plan holds as a "Moved" row is the highest plan's.

    >>> rows = rows_of_plans([
    ...     ("P7.md", 7, [Row(214, "Port the time family", "item 81", "small")]),
    ...     ("P6.md", 6, [Row(214, "Port. **Moved to milestone 7**: as item 81", "o", "s"),
    ...                   Row(236, "Plan the size. **Planned** (x)", "o", "s")])])
    >>> [(r.number, r.plan, r.milestone, classify(r.text).kind) for r in rows]
    [(214, 'P7.md', 7, 'open'), (236, 'P6.md', 6, 'open')]
    >>> rows = rows_of_plans([
    ...     ("P9.md", 9, [Row(646, "**Moved back to milestone 8** (x). Files", "o", "s")]),
    ...     ("P8.md", 8, [Row(646, "**Started** (x). Files", "o", "s")])])
    >>> [(r.number, r.plan, r.milestone, classify(r.text).kind) for r in rows]
    [(646, 'P8.md', 8, 'open')]
    """
    found = {}
    for plan_name, milestone, plan_rows in plans:
        for row in plan_rows:
            row.plan, row.milestone = plan_name, milestone
            found.setdefault(row.number, []).append(row)
    rows = []
    for candidates in found.values():
        live = [r for r in candidates if not BOLD_MOVED.match(classify(r.text).marker)]
        rows.append((live or candidates)[0])
    return rows


def split_cells(line):
    """The cells of a Markdown table row, a pipe inside backticks or escaped left alone.

    >>> split_cells("| 12 | a `x|y` cell \\\\| kept | b | c |")
    ['12', 'a `x|y` cell \\\\| kept', 'b', 'c']
    """
    cells, cell, in_code, i = [], [], False, 0
    body = line.strip()
    if body.startswith("|"):
        body = body[1:]
    if body.endswith("|") and not body.endswith("\\|"):
        body = body[:-1]
    while i < len(body):
        ch = body[i]
        if ch == "`":
            in_code = not in_code
        if ch == "\\" and i + 1 < len(body) and body[i + 1] == "|":
            cell.append("\\|")
            i += 2
            continue
        if ch == "|" and not in_code:
            cells.append("".join(cell).strip())
            cell = []
        else:
            cell.append(ch)
        i += 1
    cells.append("".join(cell).strip())
    return cells


def parse_rows(text):
    """The rows of the plan's task table: the first table whose header starts with "task".

    >>> plan = '''## 3. Task breakdown
    ... | task | what it is | where it came from | size |
    ... | ---: | :--- | :--- | :--- |
    ... | 87 | The epilogue. **Done** (`VARKA-87.md`): one method per group | 2.18 | medium |
    ... | 173 | A disjointness test | item 41 | small |
    ...
    ... ## 4. Ordering
    ... | wave | tasks | why they wait |
    ... | ---: | :--- | :--- |
    ... | 0 | 87 | opens |
    ... '''
    >>> [(r.number, r.origin, r.size) for r in parse_rows(plan)]
    [(87, '2.18', 'medium'), (173, 'item 41', 'small')]
    """
    rows, in_table = [], False
    for line in text.splitlines():
        if not line.startswith("|"):
            if in_table:
                break
            continue
        cells = split_cells(line)
        if not in_table:
            if cells and cells[0].lower() == "task":
                in_table = True
            continue
        if cells[0].startswith("---") or cells[0].startswith(":--"):
            continue
        if len(cells) != 4 or not cells[0].isdigit():
            continue
        rows.append(Row(int(cells[0]), cells[1], cells[2], cells[3]))
    return rows


BOLD = re.compile(r"\*\*([^*]+)\*\*")
BOLD_MOVED = re.compile(r"moved\b", re.IGNORECASE)


def classify(text):
    """A row's state from its first bold marker; see the module's docstring for the rule.

    >>> classify("The epilogue. **Done** (`VARKA-87.md`): per group").kind
    'done'
    >>> classify("A ladder. **Done, negative** (9.2): no").kind
    'done'
    >>> classify("Old idea. **Withdrawn** (9): superseded").kind
    'withdrawn'
    >>> classify("A port. **Moved to milestone 7** (2 October 2026, item 81): the rest").kind
    'withdrawn'
    >>> s = classify("The cliff. **Laptop ladder done** (9.1): vanilla steps"); s.kind, s.marker
    ('open', 'Laptop ladder done')
    >>> s = classify("A disjointness test for the compiler's family chain"); s.kind, s.marker
    ('open', 'not started')
    """
    m = BOLD.search(text)
    if not m:
        return State("open", "not started")
    marker = m.group(1).strip()
    if marker.lower().startswith("done"):
        return State("done", marker)
    if re.match(r"(withdrawn|moved)\b", marker.lower()):
        return State("withdrawn", marker)
    return State("open", marker)


def title_of(text):
    """The row's title: its text up to the first status marker or note, else its first sentence;
    a leading italic note such as "*Research, optional.*" becomes the title's prefix. A row that
    opens on its status (see `skip_status`) is titled from the text after it.

    >>> title_of("The epilogue is the one method no budget bounds. **Done** (`VARKA-87.md`)")
    'The epilogue is the one method no budget bounds'
    >>> title_of("Eight thousand, not sixty-five thousand: the JIT cliff. *Narrowed by VARKA-87*")
    'Eight thousand, not sixty-five thousand: the JIT cliff'
    >>> title_of("A disjointness test for the compiler's family chain")
    "A disjointness test for the compiler's family chain"
    >>> title_of("*Research, optional.* What Varka costs on the first query. Every ladder number")
    'Research, optional: What Varka costs on the first query'
    >>> title_of("Can vanilla Spark tune its way off the cliff? **Laptop runs done** (9.1): no")
    'Can vanilla Spark tune its way off the cliff?'
    >>> title_of("Whether the ladder is fair to stock Spark's input path, and to its codegen: "
    ...          "stock Spark 4.2.0 crosses 8000 bytes between 48 and 52 entries, the fork later")
    "Whether the ladder is fair to stock Spark's input path, and to its codegen"
    >>> title_of("**Started** (step 1, #12 (merged)). Interval division. **Done when** it fuses")
    'Interval division'
    >>> title_of("**Started** (step 1, #1261). **Planned** (`VARKA-340.md`; a baseline first). "
    ...          "*25 October 2026 (`VARKA-338.md` 0):* 338 builds the floor division, and this "
    ...          "row reuses it. `TIMESTAMP_NTZ` decomposition. **Done when** the fields fuse")
    '`TIMESTAMP_NTZ` decomposition'
    >>> title_of("**Started** (built). **Negation as `NEG` on the int lanes.** (started) Found by")
    'Negation as `NEG` on the int lanes'
    >>> title_of("**Planned** (5 November 2026, from #1348: a width is set twice; done when one)")
    'A width is set twice'
    """
    body = skip_status(text.strip())
    skipped = body != text.strip()
    if not body:
        return classify(text).marker
    prefix = ""
    m = re.match(r"\*([^*]+)\.\*\s+", body)
    if m:
        prefix = m.group(1).strip() + ": "
        body = body[m.end() :]
    cut = len(body)
    for end in ".?!":
        for stop in (end + " **", end + " *"):
            i = body.find(stop)
            if i != -1:
                cut = min(cut, i + 1)
    if cut == len(body) or skipped:
        i = first_sentence_end(body)
        if i != -1:
            cut = min(cut, i + 1)
    title = body[:cut].rstrip(" .")
    if len(title) > 100 and ": " in title:
        title = title[: title.index(": ")]
    return prefix + title


# The bold words a row's status opens with: "Done", "Started", "Planned", "Built",
# "Moved to milestone 7", "Step 1 done", "From milestone 7" and the like, but not "Done when",
# which opens the row's done-when clause. Any other bold at the row's start is its own title.
STATUS_WORD = re.compile(
    r"(?i)(done|started|planned|built|scoped|moved|withdrawn|step|from milestone)(?=$|[\s,;:.])"
)
# "Filed" is a status only as the whole bold: "**Filed reports keep their number**" is a title.
FILED = re.compile(r"(?i)filed$")
DONE_WHEN = re.compile(r"(?i)done when\b")

# An italic label ending in a colon, such as "*Earlier:*" before a row's earlier text, or a
# dated note such as "*25 October 2026 (`VARKA-338.md` 0):*", which opens a sentence recording
# what a later reading changed; that sentence belongs to the note, not to the title.
LABEL = re.compile(r"\*([^*]+):\*\s*")
DATED = re.compile(r"\d{1,2} [A-Z][a-z]+ \d{4}\b")


def skip_status(body):
    """The row's text after the status it opens with, which is where its task is named.

    A row that is updated as its work goes on often opens on its state rather than its task:
    one or more status markers, each with its parenthetical (which can run for a paragraph)
    and an outcome after a colon, then dated italic notes. All of that is skipped. A bold
    sentence that is not a status is the row's title and is returned unbolded. When nothing
    but status is left (the row is one marker and its parenthetical, or the text after it is
    the done-when), the title falls back on the first parenthetical's own words, after a
    short "<date>, from <source>:" lead-in. After a status, a bold that carries a date is a
    note and is skipped to the next bold, and a bold that ends in a colon is a label whose own
    text names the task.

    >>> skip_status("**Done** (`VARKA-28.md` 9): both lanes fit. A kernel per lane")
    'A kernel per lane'
    >>> skip_status("A row that opens on its task. **Done**")
    'A row that opens on its task. **Done**'
    >>> skip_status("**Node properties as a descriptor**: one record per node")
    'Node properties as a descriptor'
    >>> skip_status("**Done** (x): a registry. *Earlier:* **Planned** (y). One registry. More")
    'One registry. More'
    >>> skip_status("**Built-in functions over decimals**: one kernel each")
    'Built-in functions over decimals'
    >>> skip_status("**Started** (x); left: y. The real task")
    'left: y. The real task'
    >>> skip_status("**Started**. **Done when** it fuses"), title_of("**Started**")
    ('', 'Started')
    >>> skip_status("**Filed** (x) **Each row in its own file.** Section 3's rows move")
    'Each row in its own file.'
    >>> skip_status("**Filed reports keep their number**: one record a report")
    'Filed reports keep their number'
    >>> skip_status("**Filed** (x) **Cause, read on 21 November 2026 (`f.txt`)**: a note. More. "
    ...             "**What to do:** make the decline cover it. **Done when** it does")
    'Make the decline cover it. **Done when** it does'
    """
    first_paren = None
    after_status = False
    while True:
        m = BOLD.match(body)
        marker = m.group(1).strip() if m else ""
        if m and DONE_WHEN.match(marker):
            break
        if m and (STATUS_WORD.match(marker) or FILED.match(marker)):
            after_status = True
            body = body[m.end() :].lstrip()
            if body.startswith("("):
                end = paren_end(body)
                if first_paren is None:
                    first_paren = body[1:end]
                body = body[end + 1 :].lstrip()
            if body.startswith(":"):
                i = first_sentence_end(body)
                body = body[i + 1 :] if i != -1 else ""
            body = body.lstrip(" .;,")
            continue
        if m and after_status and marker.endswith(":"):
            task = body[m.end() :].lstrip()
            return task[:1].upper() + task[1:]
        if m and after_status and DATED.search(marker):
            following = body.find("**", m.end())
            body = body[following:] if following != -1 else ""
            continue
        if m:
            return marker
        m = LABEL.match(body)
        if m:
            body = body[m.end() :]
            if DATED.match(m.group(1)):
                i = first_sentence_end(body)
                body = body[i + 1 :].lstrip() if i != -1 else ""
            continue
        if body:
            return body
        break
    if not first_paren:
        return ""
    lead = re.match(r"[^:;]{1,80}?: ", first_paren)
    words = first_paren[lead.end() :] if lead else first_paren
    words = cut_outside_code(words, "; ")
    return words[:1].upper() + words[1:]


def paren_end(body):
    """The index of the parenthesis closing the one `body` opens with, skipping parentheses
    inside backticks; the end of `body` when it is never closed.

    >>> paren_end("(a (b) `c)`) d")
    11
    >>> paren_end("(never closed")
    13
    """
    depth, in_code = 0, False
    for i, ch in enumerate(body):
        if ch == "`":
            in_code = not in_code
        elif in_code:
            continue
        elif ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0:
                return i
    return len(body)


def cut_outside_code(body, stop):
    """`body` up to the first `stop` outside backticks.

    >>> cut_outside_code("a `b; c`; d", "; ")
    'a `b; c`'
    """
    in_code = False
    for i, ch in enumerate(body):
        if ch == "`":
            in_code = not in_code
        elif not in_code and body.startswith(stop, i):
            return body[:i]
    return body


def first_sentence_end(body):
    """The index of the first sentence-ending mark followed by a space outside backticks, or -1.

    >>> first_sentence_end("See `VARKA-1.md` first. Then this. And that")
    22
    >>> first_sentence_end("Is it? Yes")
    5
    """
    in_code = False
    for i, ch in enumerate(body):
        if ch == "`":
            in_code = not in_code
        elif ch in ".?!" and not in_code and i + 1 < len(body) and body[i + 1] == " ":
            return i
    return -1


def outcome_of(text):
    """The row's text from its first bold marker on, which is what a closing comment quotes.

    >>> outcome_of("The epilogue. **Done** (`VARKA-87.md`): one method per group")
    '**Done** (`VARKA-87.md`): one method per group'
    """
    m = BOLD.search(text)
    return text[m.start() :].strip() if m else text.strip()


# GitHub refuses an issue title longer than this many characters.
MAX_TITLE = 256


def task_plan_title(number, plans_dir=PLANS_DIR):
    """The title in the first line of the task's own plan, "# VARKA-<n>: <title>", or None.

    >>> import tempfile
    >>> d = tempfile.mkdtemp(); os.mkdir(os.path.join(d, "m8"))
    >>> with open(os.path.join(d, "m8", "VARKA-383.md"), "w") as f:
    ...     _ = f.write("# VARKA-383: long-lane kernels released after a history")
    >>> task_plan_title(383, d), task_plan_title(384, d)
    ('Long-lane kernels released after a history', None)
    """
    for path in sorted(glob.glob(os.path.join(plans_dir, "m*", f"VARKA-{number}.md"))):
        with open(path, encoding="utf-8") as handle:
            m = re.match(rf"# VARKA-{number}: (.+)", handle.readline().strip())
        if m:
            title = m.group(1).strip()
            return title[:1].upper() + title[1:]
    return None


def issue_title(row):
    """The issue's title, "[VARKA-<n>] <the row's title>", cut at a word to GitHub's limit.
    A row that opens on its status names its task far from its start, if at all, so its title
    is the one in the task's own plan file when that file has one.

    >>> t = issue_title(Row(99999, "Long " + "word " * 100, "o", "s", "P.md", 8))
    >>> len(t) <= MAX_TITLE, t[:20], t[-12:]
    (True, '[VARKA-99999] Long w', 'word word...')
    """
    head = f"[VARKA-{row.number}] "
    title = None
    if skip_status(row.text.strip()) != row.text.strip():
        title = task_plan_title(row.number)
    title = title or title_of(row.text)
    room = MAX_TITLE - len(head)
    if len(title) > room:
        cut = title.rfind(" ", 0, room - 2)
        title = title[: cut if cut > 0 else room - 3].rstrip(" ,;:.") + "..."
    return head + title


def issue_body(row, state):
    plan_name, milestone = row.plan, row.milestone
    found = glob.glob(os.path.join(PLANS_DIR, "m*", f"VARKA-{row.number}.md"))
    links = [f"the milestone plan, [`{plan_name}`](sql/varka/plans/{plan_name}) section 3"]
    if found:
        task_plan = os.path.relpath(found[0], PLANS_DIR)
        links.append(f"the task's own plan, [`VARKA-{row.number}.md`](sql/varka/plans/{task_plan})")
    return "\n".join(
        [
            f"**VARKA-{row.number}** of milestone {milestone}. State: {state.marker}.",
            "",
            row.text,
            "",
            f"*Where it came from:* {row.origin}. *Size:* {row.size}.",
            "",
            "Read " + " and ".join(links) + ". To take it, open an issue with the",
            '"Varka: take a task" template, or say so here; `CONTRIBUTING.md` has the rest.',
            "",
            MIRROR_LINE,
        ]
    )


def good_first_tasks(path=GOOD_FIRST_FILE):
    """The hand-kept list: one task number per line, then a tab and the reason. At most five.

    >>> import tempfile
    >>> f = tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False)
    >>> _ = f.write("# a comment\\n173\\ta test, one file\\n\\n")
    >>> _ = f.write("174\\tconstants out of the facade\\n")
    >>> f.close()
    >>> good_first_tasks(f.name)
    {173: 'a test, one file', 174: 'constants out of the facade'}
    """
    tasks = {}
    if not os.path.exists(path):
        return tasks
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.rstrip("\n")
            if not line.strip() or line.startswith("#"):
                continue
            number, _, reason = line.partition("\t")
            tasks[int(number.strip())] = reason.strip()
    if len(tasks) > 5:
        sys.exit(f"{path} lists {len(tasks)} tasks; a good-first list is at most five")
    return tasks


def gh(args, repo, capture=True):
    """Runs `gh <args> --repo <repo>` and returns its stdout; exits with gh's message on failure."""
    command = ["gh", *args, "--repo", repo]
    try:
        result = subprocess.run(command, capture_output=capture, text=True, check=False)
    except FileNotFoundError:
        sys.exit("gh is not installed; see https://cli.github.com/")
    if result.returncode != 0:
        sys.exit(f"{' '.join(command)} failed:\n{result.stderr if capture else ''}")
    return result.stdout if capture else ""


# "[Task <n>]" is the title the mirror wrote before 4 October 2026; such an issue is still the
# row's, and its next update retitles it.
TITLE_NUMBER = re.compile(r"^\[(?:VARKA-|Task )(\d+)\]")


def existing_issues(repo):
    """The mirrored issues by task number: those whose title starts with "[VARKA-<n>]"."""
    found = []
    for query in ("VARKA in:title", "[Task in:title"):
        out = gh(
            [
                "issue",
                "list",
                "--state",
                "all",
                "--limit",
                "1000",
                "--search",
                query,
                "--json",
                "number,title,state,body,labels",
            ],
            repo,
        )
        found.extend(json.loads(out or "[]"))
    issues = {}
    for issue in found:
        m = TITLE_NUMBER.match(issue["title"])
        if m and MIRROR_LINE in (issue.get("body") or ""):
            issues[int(m.group(1))] = issue
    return issues


MILESTONE_LABEL = re.compile(r"milestone-\d+")


def stale_milestone_labels(issue, row):
    """The issue's milestone labels other than the row's own milestone, which an update removes.

    >>> issue = {"labels": [{"name": "task"}, {"name": "milestone-6"}]}
    >>> stale_milestone_labels(issue, Row(214, "t", "o", "s", "P7.md", 7))
    ['milestone-6']
    >>> stale_milestone_labels({}, Row(214, "t", "o", "s", "P7.md", 7))
    []
    """
    names = [label["name"] for label in issue.get("labels") or []]
    own = f"milestone-{row.milestone}"
    return [n for n in names if MILESTONE_LABEL.fullmatch(n) and n != own]


def opening_milestones(plans_read, issues):
    """The milestones whose rows open issues: the current plan's, and the one before it while it
    still runs, which is while one of its open rows has an issue. A finished milestone has
    none, so an edit to one of its rows opens nothing.

    >>> running = Row(5, "Still in work. **Started** (x)", "o", "s")
    >>> done = Row(6, "Finished. **Done** (y)", "o", "s")
    >>> plans = [("P9.md", 9, []), ("P8.md", 8, [running]), ("P7.md", 7, [done])]
    >>> sorted(opening_milestones(plans, {5: {"number": 11}}))
    [8, 9]
    >>> sorted(opening_milestones(plans, {}))
    [9]
    >>> sorted(opening_milestones(plans[1:], {5: {"number": 11}}))
    [8]
    """
    opening = {plans_read[0][1]}
    for _, milestone, plan_rows in plans_read[1:2]:
        if any(r.number in issues and classify(r.text).kind == "open" for r in plan_rows):
            opening.add(milestone)
    return opening


def plan_actions(rows, issues, opening, good_first):
    """What to do for each row, as (row, action, detail) with action in create, update, close,
    reopen, keep or skip; pure, so the dry run and --apply agree by construction. Only a row of
    a milestone in `opening` (see `opening_milestones`) opens an issue; an earlier plan's row
    keeps the one it has.

    >>> rows = [Row(1, "Open one", "o", "small", "P.md", 6),
    ...         Row(2, "Closed one. **Done** (x): won", "o", "s", "P.md", 6),
    ...         Row(3, "Never mirrored. **Withdrawn**: no", "o", "s", "P.md", 6),
    ...         Row(4, "Open in the plan before", "o", "s", "Q.md", 5),
    ...         Row(5, "Moved. **Moved to milestone 6**: as row 9", "o", "s", "Q.md", 5),
    ...         Row(6, "Open in an earlier plan", "o", "s", "R.md", 4)]
    >>> issues = {1: {"number": 11, "state": "OPEN", "title": "[VARKA-1] Open one",
    ...                "body": issue_body(rows[0], classify(rows[0].text))},
    ...           2: {"number": 12, "state": "OPEN", "title": "[VARKA-2] Closed one", "body": ""},
    ...           5: {"number": 15, "state": "OPEN", "title": "[VARKA-5] Moved", "body": ""}}
    >>> [(r.number, a) for r, a, _ in plan_actions(rows, issues, {5, 6}, {})]
    [(1, 'keep'), (2, 'close'), (3, 'skip'), (4, 'create'), (5, 'close'), (6, 'skip')]
    """
    actions = []
    for row in rows:
        state = classify(row.text)
        issue = issues.get(row.number)
        title = issue_title(row)
        body = issue_body(row, state)
        if state.kind == "open":
            if issue is None:
                if row.milestone in opening:
                    actions.append((row, "create", (title, body, state)))
                else:
                    actions.append((row, "skip", f"milestone {row.milestone}, never mirrored"))
            elif issue["state"] != "OPEN":
                actions.append((row, "reopen", (title, body, state)))
            elif (
                issue["title"] != title
                or issue.get("body") != body
                or stale_milestone_labels(issue, row)
            ):
                actions.append((row, "update", (title, body, state)))
            else:
                actions.append((row, "keep", (title, body, state)))
        elif issue is None:
            actions.append((row, "skip", f"{state.kind}, never mirrored"))
        elif issue["state"] == "OPEN":
            actions.append((row, "close", (state, outcome_of(row.text))))
        else:
            actions.append((row, "keep", f"{state.kind}, already closed"))
    return actions


def labels_for(row, good_first):
    labels = ["task", f"milestone-{row.milestone}"]
    if row.number in good_first:
        labels.append("good first issue")
    return labels


def ensure_labels(repo, milestones):
    wanted = [("task", "0E8A16", "A row of a milestone plan's task table")] + [
        (f"milestone-{m}", "1D76DB", f"Milestone {m}'s task table") for m in sorted(milestones)
    ]
    for name, color, description in wanted:
        command = ["label", "create", name, "--color", color, "--description", description]
        result = subprocess.run(
            ["gh", *command, "--repo", repo], capture_output=True, text=True, check=False
        )
        if result.returncode != 0 and "already exists" not in result.stderr:
            sys.exit(f"gh label create {name} failed:\n{result.stderr}")


def apply(actions, issues, repo, good_first):
    ensure_labels(
        repo,
        {row.milestone for row, action, _ in actions if action in ("create", "update", "reopen")},
    )
    for row, action, detail in actions:
        if action == "create":
            title, body, _ = detail
            args = ["issue", "create", "--title", title, "--body", body]
            for label in labels_for(row, good_first):
                args += ["--label", label]
            print(f"task {row.number}: opened {gh(args, repo).strip()}")
        elif action in ("update", "reopen"):
            title, body, _ = detail
            issue = issues[row.number]
            number = str(issue["number"])
            if action == "reopen":
                gh(["issue", "reopen", number], repo)
            args = ["issue", "edit", number, "--title", title, "--body", body]
            for label in labels_for(row, good_first):
                args += ["--add-label", label]
            for label in stale_milestone_labels(issue, row):
                args += ["--remove-label", label]
            gh(args, repo)
            print(f"task {row.number}: {action} #{number}")
        elif action == "close":
            state, outcome = detail
            number = str(issues[row.number]["number"])
            reason = "completed" if state.kind == "done" else "not planned"
            comment = f"The row is now {state.kind}:\n\n{outcome}\n\n{MIRROR_LINE}"
            gh(["issue", "close", number, "--reason", reason, "--comment", comment], repo)
            print(f"task {row.number}: closed #{number} as {reason}")


def report(actions, plans_read, current, opening, good_first):
    names = ", ".join(f"{name} ({len(rows)} rows)" for name, _, rows in plans_read)
    print(f"Plans read: {names}; milestone {current}'s is the current, newest, plan.")
    print('The rule: a row\'s state is its first bold marker; "Done..." closes as completed,')
    print('"Withdrawn"/"Moved..." as not planned, any other marker is in progress and stays open,')
    print("no marker is open and not started. The current plan and the one before it open")
    print("issues.\n")
    counts = {}
    for row, action, detail in actions:
        if action == "skip" and row.milestone not in opening:
            counts["skip, earlier plan"] = counts.get("skip, earlier plan", 0) + 1
            continue
        state = classify(row.text)
        counts[action] = counts.get(action, 0) + 1
        extra = ""
        if row.number in good_first:
            extra = f"  [good first issue: {good_first[row.number]}]"
        print(
            f"  {row.number:>4}  m{row.milestone:<3} {action:<7} {state.kind:<9} ({state.marker})"
            f"{extra}"
        )
        if action in ("create", "update", "reopen"):
            print(f"        {issue_title(row)}")
    print("\n" + ", ".join(f"{k}: {v}" for k, v in sorted(counts.items())))
    open_rows = {
        r.number
        for _, m, rows in plans_read
        if m in opening
        for r in rows
        if classify(r.text).kind == "open"
    }
    unknown = [n for n in good_first if n not in open_rows]
    if unknown:
        print(f"good-first list names rows not open in a table that opens issues: {unknown}")


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[1])
    parser.add_argument("--plan", help="one m<n>/PLAN.md alone; every plan by default")
    parser.add_argument("--repo", default="vecbricks/varka", help="owner/name for gh")
    parser.add_argument("--apply", action="store_true", help="change the issues; dry run otherwise")
    args = parser.parse_args()
    if args.plan:
        m = re.search(r"m(\d+)/PLAN\.md$", args.plan)
        if not m:
            sys.exit(f"{args.plan} is not a m<n>/PLAN.md")
        plans = [(args.plan, int(m.group(1)))]
    else:
        plans = all_plans()
    plans_read = []
    for plan_path, milestone in plans:
        plans_read.append(
            (
                os.path.relpath(plan_path, PLANS_DIR),
                milestone,
                parse_rows(varka_plan_rows.expanded_text(plan_path)),
            )
        )
    if not any(plan_rows for _, _, plan_rows in plans_read):
        sys.exit("no plan has a task table")
    if not plans_read[0][2]:
        print(f"{plans_read[0][0]} has no task row yet; the earlier plans are mirrored")
    current = plans_read[0][1]
    rows = rows_of_plans(plans_read)
    good_first = good_first_tasks()
    issues = existing_issues(args.repo)
    opening = opening_milestones(plans_read, issues)
    actions = plan_actions(rows, issues, opening, good_first)
    report(actions, plans_read, current, opening, good_first)
    if args.apply:
        apply(actions, issues, args.repo, good_first)
    else:
        print("\ndry run; pass --apply to change the issues")


if __name__ == "__main__":
    main()
