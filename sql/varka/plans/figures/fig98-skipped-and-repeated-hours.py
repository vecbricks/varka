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
"""Figure 98: the post on TIMESTAMP in a kernel. The clock of America/Los_Angeles at its two changes
of 2024, and what Spark's three rules answer for a local time that is skipped or happens twice. The
answers of the first rule are checked with Python's zoneinfo; the others are the rules of java.time
as VARKA-657.md 2.4 states them. A diagram: no timing."""

from datetime import datetime, timezone
from zoneinfo import ZoneInfo

from rough import Rough, finish

GREY, WINTER, SUMMER, BAD = "#5c5f66", "#e8590c", "#1c7ed6", "#c92a2a"
ZONE = ZoneInfo("America/Los_Angeles")


def earlier(local):
    """The local time shown for `local` under the offset before the change."""
    at = local.replace(tzinfo=ZONE, fold=0).astimezone(timezone.utc).astimezone(ZONE)
    return at.strftime("%H:%M %Z")


assert earlier(datetime(2024, 3, 10, 2, 30)) == "03:30 PDT"
assert earlier(datetime(2024, 11, 3, 1, 30)) == "01:30 PDT"

HOUR = 120
r = Rough(1000, 650, seed=9801)
r.text(40, 44, "One hour is skipped, another happens twice", size=30)

# 10 March: 01:00 to 02:00 standard time, the hour that is not there, 03:00 to 04:00.
X, Y = 50, 160
r.text(X, 96, "10 March: 02:00 to 03:00 is skipped", size=22)
r.rect(X, Y, HOUR, 50, color=WINTER, width=2.4)
r.text(X + HOUR / 2, Y + 25, "winter", size=20, anchor="middle", color=WINTER)
for x1, y1, x2, y2 in [
    (X + HOUR, Y, X + 2 * HOUR, Y),
    (X + HOUR, Y + 50, X + 2 * HOUR, Y + 50),
]:
    r.line(x1, y1, x2, y2, color=BAD, width=1.8, dash="6 6")
r.text(X + 1.5 * HOUR, Y + 25, "02:30 ?", size=20, anchor="middle", color=BAD)
r.rect(X + 2 * HOUR, Y, HOUR, 50, color=SUMMER, width=2.4)
r.text(X + 2.5 * HOUR, Y + 25, "summer", size=20, anchor="middle", color=SUMMER)
for i, words in enumerate(("01:00", "02:00", "03:00", "04:00")):
    r.text(X + i * HOUR, Y + 72, words, size=17, anchor="middle", color=GREY)

# 3 November: the hour from 01:00 to 02:00 in summer time, then again in winter time.
X = 570
r.text(X, 96, "3 November: 01:00 to 02:00 happens twice", size=22)
r.rect(X, Y - 32, 2 * HOUR, 44, color=SUMMER, width=2.4)
r.text(X + HOUR / 2, Y - 10, "summer", size=20, anchor="middle", color=SUMMER)
r.rect(X + HOUR, Y + 20, 2 * HOUR, 44, color=WINTER, width=2.4)
r.text(X + 2.5 * HOUR, Y + 42, "winter", size=20, anchor="middle", color=WINTER)
r.text(X + 1.5 * HOUR, Y - 10, "01:30", size=20, anchor="middle", color=SUMMER)
r.text(X + 1.5 * HOUR, Y + 42, "01:30", size=20, anchor="middle", color=WINTER)
for i, words in enumerate(("00:00", "01:00", "02:00", "03:00")):
    r.text(X + i * HOUR, Y + 86, words, size=17, anchor="middle", color=GREY)

# The three rules.
C1, C2, C3 = 40, 400, 660
TOP, ROW = 320, 86
r.text(C1, TOP, "what Spark answers for", size=20, color=GREY)
r.text(C2, TOP, "02:30 on 10 March", size=20, color=GREY)
r.text(C3, TOP, "01:30 on 3 November", size=20, color=GREY)
r.line(40, TOP + 22, 960, TOP + 22, color=GREY, width=1.2)
rows = [
    ("CAST(ntz AS TIMESTAMP)", "03:30, summer", "the first one, summer"),
    ("ts + INTERVAL '1' DAY", "03:30, summer", "the one with the offset\nthat ts had"),
]
for i, (rule, gap, twice) in enumerate(rows):
    y = TOP + 60 + i * ROW
    r.text(C1, y, rule, size=22)
    r.text(C2, y, gap, size=21, color=SUMMER)
    r.text(C3, y, twice, size=21, color=SUMMER if i == 0 else "#1e1e1e")
    r.line(40, y + 42, 960, y + 42, color="#ced4da", width=1.0)
y = TOP + 60 + 2 * ROW
r.text(C1, y, "CAST(d AS TIMESTAMP)", size=22)
r.text(C2, y, "asks only for midnight, which is never skipped here;", size=21)
r.text(C2, y + 28, "where midnight is skipped, the day starts after the gap", size=21)
r.h = y + 60
finish(r, "fig98-skipped-and-repeated-hours")
