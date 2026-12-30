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
"""Figure of the TIMESTAMP post (row 869): a year of Los Angeles as a bar of its three stretches of
offset, and three timestamps that each need two yes-or-no questions to get theirs, as the BLEND
step of VarkaZoneLowering picks it. The changes and the hours are Python's zoneinfo's; the three
timestamps are made up: a diagram, no timing."""

from datetime import datetime, timezone
from zoneinfo import ZoneInfo

from rough import Rough, finish

GREY, WINTER, SUMMER, INK = "#5c5f66", "#d9480f", "#1864ab", "#1e1e1e"
WINTER_FILL, SUMMER_FILL = "#ffd8a8", "#a5d8ff"
ZONE = ZoneInfo("America/Los_Angeles")
START = datetime(2024, 1, 1, tzinfo=timezone.utc)
END = datetime(2025, 1, 1, tzinfo=timezone.utc)
CHANGES = [
    datetime(2024, 3, 10, 10, tzinfo=timezone.utc),
    datetime(2024, 11, 3, 9, tzinfo=timezone.utc),
]
ROWS = [
    datetime(2024, 11, 25, 20, 15, tzinfo=timezone.utc),
    datetime(2024, 1, 20, 20, 15, tzinfo=timezone.utc),
    datetime(2024, 7, 4, 20, 15, tzinfo=timezone.utc),
]


def offset(at):
    return int(at.astimezone(ZONE).utcoffset().total_seconds() // 3600)


# The two changes are the zone's own, to the second, and the only ones of the year.
for change in CHANGES:
    before = datetime.fromtimestamp(change.timestamp() - 1, timezone.utc)
    assert offset(before) != offset(change), change
year = range(int(START.timestamp()), int(END.timestamp()), 3600)
hours = [offset(datetime.fromtimestamp(s, timezone.utc)) for s in year]
assert sum(a != b for a, b in zip(hours, hours[1:])) == 2

X0, X1, TOP, HIGH = 40, 960, 120, 74


def x(at):
    return X0 + (X1 - X0) * (at - START) / (END - START)


r = Rough(1000, 560, seed=9701)
r.text(40, 44, "Two changes of the clocks answer a whole year of rows", size=30)
r.text(40, 80, "Los Angeles, 2024: hours to add to UTC", size=20, color=GREY)
edges = [START] + CHANGES + [END]
for a, b in zip(edges, edges[1:]):
    summer = offset(a) == -7
    fill, color = (SUMMER_FILL, SUMMER) if summer else (WINTER_FILL, WINTER)
    r.rect(x(a), TOP, x(b) - x(a), HIGH, fill=fill, color=color, width=2, solid=True)
    r.text((x(a) + x(b)) / 2, TOP + 26, str(offset(a)), size=28, anchor="middle", color=color)
    words = "summer" if summer else "winter"
    r.text((x(a) + x(b)) / 2, TOP + 54, words, size=18, anchor="middle", color=color)
for change, words in zip(CHANGES, ("first change: 10 March", "second change: 3 November")):
    r.line(x(change), TOP - 14, x(change), TOP + HIGH + 14, width=3)
    r.text(x(change), TOP + HIGH + 34, words, size=19, anchor="middle")

C = [40, 330, 520, 735, 870]
y = 292
for at, words in zip(
    C, ("a row, in UTC", "after the first?", "after the second?", "add", "hour(ts)")
):
    r.text(at, y, words, size=20, color=GREY)
r.line(40, y + 22, 960, y + 22, color=GREY, width=1.4)
for row in ROWS:
    y += 62
    add = offset(row)
    fill, color = (SUMMER_FILL, SUMMER) if add == -7 else (WINTER_FILL, WINTER)
    r.text(C[0], y, row.strftime("%-d %B, %H:%M"), size=22)
    for at, change in zip(C[1:3], CHANGES):
        r.text(at, y, "yes" if row >= change else "no", size=22)
    r.rect(C[3] - 12, y - 22, 66, 40, fill=fill, color=color, width=2, solid=True)
    r.text(C[3] + 21, y, str(add), size=23, anchor="middle", color=color)
    r.text(C[4], y, str(row.astimezone(ZONE).hour), size=23)
y += 58
r.text(
    40,
    y,
    "Varka finds the two changes once for a batch. A row costs two comparisons and an addition.",
    size=20,
)
r.h = y + 34
finish(r, "fig97-one-year-of-offsets")
