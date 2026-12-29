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
"""The admission checks of VARKA-671.md: the end date of timestampdiff, and the changes of offset
that a batch of one year spans under each operand, from the system's TZif files.
Run: python3 sql/varka/plans/m9/results/VARKA-671-spans.py
"""

import datetime
import random
import zoneinfo

DAY = 86400


def days_between():
    """The end's date, moved a day toward the start where its time of day is short of the start's,
    is the start's date plus the truncated whole days between the two."""
    r = random.Random(1)
    for _ in range(1_000_000):
        a, b = (r.randrange(-4000 * DAY, 4000 * DAY) for _ in range(2))
        if r.random() < 0.3:
            b = a + r.choice((-1, 0, 1)) + r.randrange(-3, 4) * DAY
        d1, d2, t1, t2 = a // DAY, b // DAY, a % DAY, b % DAY
        moved = d2 - 1 if d2 > d1 and t2 < t1 else d2 + 1 if d2 < d1 and t2 > t1 else d2
        whole = abs(b - a) // DAY * (1 if b >= a else -1)
        assert moved == d1 + whole, (a, b)
    print("timestampdiff: the moved end date is the start's plus the whole days, 1000000 pairs")


def spans():
    zone = zoneinfo.ZoneInfo("America/Los_Angeles")

    def offsets(day, end):
        while day < end:
            yield datetime.datetime(day.year, day.month, day.day, 12, tzinfo=zone).utcoffset()
            day += datetime.timedelta(days=1)

    forms = (
        ("ts", 0, 0),
        ("ts + INTERVAL '1' MONTH", 0, 31),
        ("ts + dt, dt within 500 days", 501, 501),
        ("timestampadd(DAY, q, ts), q within 1000", 1001, 1001),
        ("timestampadd(MONTH, q, ts), q within 1000", 30437, 30437),
    )
    for form, before, after in forms:
        first = datetime.date(2023, 1, 1) - datetime.timedelta(days=before)
        last = datetime.date(2024, 1, 1) + datetime.timedelta(days=after)
        seen = list(offsets(first, last))
        count = sum(a != b for a, b in zip(seen, seen[1:]))
        print(f"changes in a year of Los Angeles: {form}: {count}")


if __name__ == "__main__":
    days_between()
    spans()
