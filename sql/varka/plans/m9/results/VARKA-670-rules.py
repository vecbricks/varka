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
"""The admission checks of VARKA-670.md, near every change of offset from 1880 to 2037.

It models the three rules of a local time and Spark's DateTimeUtils.truncTimestamp from their
text, and compares the plan's trees with them; and the rounding of months_between, in doubles.
It reads the system's TZif files at whole seconds, not Java's rules: the parts' suites hold those.
Run: python3 sql/varka/plans/m9/results/VARKA-670-rules.py
"""

import bisect
import datetime
import math
import random
import zoneinfo
from fractions import Fraction

DAY = 86400
UTC = datetime.timezone.utc
EPOCH = datetime.datetime(1970, 1, 1, tzinfo=UTC)
FIRST, LAST = -90 * 365 * DAY, 67 * 365 * DAY


class Zone:
    def __init__(self, name):
        info = zoneinfo.ZoneInfo(name)

        def offset(t):
            at = EPOCH + datetime.timedelta(seconds=t)
            return int(at.astimezone(info).utcoffset().total_seconds())

        self.at, self.offsets = [], [offset(FIRST)]
        step, t, now = 5 * DAY, FIRST, self.offsets[0]
        while t < LAST:
            after = offset(t + step)
            if after != now:
                lo, hi = t, t + step
                while hi - lo > 1:
                    mid = (lo + hi) // 2
                    lo, hi = (mid, hi) if offset(mid) == now else (lo, mid)
                self.at.append(hi)
                now = offset(hi)
                self.offsets.append(now)
                t = hi
            else:
                t += step

    def offset(self, t):
        return self.offsets[bisect.bisect_right(self.at, t)]

    def valid(self, local):
        near = range(
            bisect.bisect_right(self.at, local - DAY - 1),
            bisect.bisect_right(self.at, local + DAY + 1) + 1,
        )
        tried = dict.fromkeys(self.offsets[i] for i in near)
        return [o for o in tried if self.offset(local - o) == o]

    def gap(self, local):
        """(the change, the offset before it) for a local time that a gap skips."""
        for i in range(bisect.bisect_right(self.at, local - DAY - 1), len(self.at)):
            before, after = self.offsets[i], self.offsets[i + 1]
            if self.at[i] + before <= local < self.at[i] + after:
                return self.at[i], before
        raise ValueError(local)

    def earlier(self, local):
        valid = self.valid(local)
        return local - (valid[0] if valid else self.gap(local)[1])

    def gap_end(self, local):
        valid = self.valid(local)
        return local - valid[0] if valid else self.gap(local)[0]

    def kept(self, local, own):
        return local - own if own in self.valid(local) else self.earlier(local)

    def local(self, t):
        return t + self.offset(t)


def civil(day):
    return datetime.date(1970, 1, 1) + datetime.timedelta(days=day)


def number(date):
    return (date - datetime.date(1970, 1, 1)).days


def trunc_date(day, level):
    d = civil(day)
    if level == "WEEK":
        return day - d.weekday()
    month = {"MONTH": d.month, "QUARTER": (d.month - 1) // 3 * 3 + 1, "YEAR": 1}[level]
    return number(datetime.date(d.year, month, 1))


UNITS = {"MINUTE": 60, "HOUR": 3600, "DAY": DAY}


def spark_trunc(z, t, level):
    """DateTimeUtils.truncTimestamp: the fast path, and truncTimestampSlow where it is left."""
    own = z.offset(t)
    local = t + own
    if level in UNITS:
        cut = local - local % UNITS[level]
    else:
        cut = trunc_date(local // DAY, level) * DAY
    if z.offset(cut - own) == own:
        return cut - own, cut, own
    return (z.kept(cut, own) if level in UNITS else z.gap_end(cut)), cut, own


def truncations(zones):
    wrong = {}
    rows = 0
    for name, z in zones.items():
        points = set()
        for c in z.at:
            for days in (0, 1, 2, 6, 7, 20, 31, 80, 200, 365):
                for by in (-3600, -1, 0, 1, 1800, 3599, 3600, 7200, 43200, 80000):
                    points.add(c + days * DAY + by)
        for t in points:
            if not FIRST + 800 * DAY < t < LAST - 800 * DAY:
                continue
            for level in ("MINUTE", "HOUR", "DAY", "WEEK", "MONTH", "QUARTER", "YEAR"):
                want, cut, own = spark_trunc(z, t, level)
                rows += 1
                trees = {
                    "kept": z.kept(cut, own),
                    "gap's end": z.gap_end(cut),
                    "kept over the gap's end": z.kept(z.local(z.gap_end(cut)), own),
                }
                for tree, got in trees.items():
                    if got != want:
                        wrong.setdefault((level, tree), []).append((name, t))
    print(f"date_trunc: {rows} rows of {len(zones)} zones")
    for key in sorted(wrong):
        name, t = min(wrong[key])
        zone_count = len({n for n, _ in wrong[key]})
        seen = f"{len(wrong[key])} wrong, {zone_count} zones, first {name} {t}"
        print(f"  {key[0]} by {key[1]}: {seen}")


def seconds_of_day(zones):
    least, most, differ = DAY, 0, 0
    for z in zones.values():
        for c in z.at:
            for by in range(-DAY, 2 * DAY, 1800):
                t = c + by
                if FIRST + 9 * DAY < t < LAST - 9 * DAY:
                    s = t - z.gap_end(z.local(t) // DAY * DAY)
                    least, most = min(least, s), max(most, s)
                    differ += s != z.local(t) % DAY
    print(f"months_between: the seconds since the day began are {least} to {most}")
    print(f"months_between: {differ} rows whose clock shows another second of the day")


def rounding(seed=2):
    """Math.round(y) as floor(y) plus one where the rest is a half or more, in doubles."""
    r = random.Random(seed)
    cases = [0.49999999999999994, -0.49999999999999994, 0.5, -0.5, 1.5, -1.5, 2.5, -2.5, -0.0]
    for _ in range(1_000_000):
        months = r.randrange(-3_700_000, 3_700_000)
        diff = months + r.randrange(-31 * DAY, 31 * DAY) / 2678400.0
        cases.append(diff * 1e8)
        half = r.randrange(-(1 << 40), 1 << 40) + 0.5
        cases.append(half * r.choice((1, 1 + 2**-52, 1 - 2**-53)))
    for y in cases:
        low = float(math.floor(y))
        got = low + (1.0 if y - low >= 0.5 else 0.0)
        assert got == math.floor(Fraction(y) + Fraction(1, 2)), y
        assert math.copysign(1.0, got) == 1.0 or got < 0, y
    print(f"months_between: the rounding equals floor(y + 1/2) at {len(cases)} doubles")


def main():
    zones = {}
    for name in sorted(zoneinfo.available_timezones()):
        if not name.startswith(("Etc/", "posix", "right", "SystemV")) and "/" in name:
            zones[name] = Zone(name)
    truncations(zones)
    seconds_of_day(zones)
    rounding()


if __name__ == "__main__":
    main()
