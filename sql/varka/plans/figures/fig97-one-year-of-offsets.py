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
"""Figure 97: the post on TIMESTAMP in a kernel. The offset of America/Los_Angeles over 2024 as a
step line, the values of one batch under it in no order, and the offset each value takes, as the
BLEND step of VarkaZoneLowering picks it. The changes are
read from Python's zoneinfo and the values are made up by a fixed seed: a diagram, no timing."""

import random
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo

from rough import Rough, finish

GREY, WINTER, SUMMER = "#5c5f66", "#e8590c", "#1c7ed6"
ZONE = ZoneInfo("America/Los_Angeles")
START = datetime(2024, 1, 1, tzinfo=timezone.utc)
HOURS = 366 * 24


def offset(hour):
    at = (START + timedelta(hours=hour)).astimezone(ZONE)
    return int(at.utcoffset().total_seconds() // 3600)


changes = [h for h in range(1, HOURS) if offset(h) != offset(h - 1)]
assert [offset(0)] + [offset(h) for h in changes] == [-8, -7, -8], changes
assert [START + timedelta(hours=h) for h in changes] == [
    datetime(2024, 3, 10, 10, tzinfo=timezone.utc),
    datetime(2024, 11, 3, 9, tzinfo=timezone.utc),
]

X0, X1 = 150, 960
HIGH, LOW = 150, 210
ROWS, STEP = 300, 20


def x(hour):
    return X0 + (X1 - X0) * hour / HOURS


r = Rough(1000, 550, seed=9701)
r.text(40, 44, "One year has two changes of offset", size=30)
r.text(40, 80, "Los Angeles, 2024; the line is what to add to UTC", size=20, color=GREY)
r.text(X0 - 16, HIGH, "-7 hours", size=20, anchor="end", color=SUMMER)
r.text(X0 - 16, LOW, "-8 hours", size=20, anchor="end", color=WINTER)
edges = [0] + changes + [HOURS]
for i in range(3):
    y, color = (HIGH, SUMMER) if i == 1 else (LOW, WINTER)
    r.line(x(edges[i]), y, x(edges[i + 1]), y, color=color, width=3.2)
bottom = ROWS + 7 * STEP + 6
for h, words in zip(changes, ("10 March, 10:00 UTC", "3 November, 09:00 UTC")):
    r.line(x(h), HIGH, x(h), LOW, width=2.4)
    r.line(x(h), LOW + 8, x(h), bottom, color=GREY, width=1.4, dash="6 6")
    r.text(x(h), HIGH - 24, words, size=18, anchor="middle")
r.text(X0 - 16, ROWS - 24, "a batch,", size=20, anchor="end")
r.text(X0 - 16, ROWS + 2, "row by row", size=20, anchor="end")
r.arrow(X0 - 30, ROWS + 24, X0 - 30, bottom - 6, color=GREY)
draw = random.Random(12)
for i in range(8):
    h = draw.randrange(120, HOURS - 120)
    color = SUMMER if changes[0] <= h < changes[1] else WINTER
    r.ellipse(x(h), ROWS + i * STEP, 6, 6, color=color, width=2.2)
for i, (words, color) in enumerate([("-8", WINTER), ("-7", SUMMER), ("-8", WINTER)]):
    mid = (x(edges[i]) + x(edges[i + 1])) / 2
    r.text(mid, bottom + 28, words, size=24, anchor="middle", color=color)
r.text(
    40,
    bottom + 76,
    "start with -8;  at or after 10 March take -7;  at or after 3 November take -8;  add once",
    size=21,
)
finish(r, "fig97-one-year-of-offsets")
