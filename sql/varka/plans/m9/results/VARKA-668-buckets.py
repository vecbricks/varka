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
"""The admission check of VARKA-668.md, part i: time_bucket of a TIMESTAMP by whole days.

It models Spark's DateTimeUtils.timeBucketFromTimestampDTInterval from its text, and counts how far
the bucket found on the local line is from Spark's, near every change of offset, 1880 to 2037. Then
it checks part i's lowering, the last of three starts not past the row, near every change from 1800.
It reads the system's TZif files at whole seconds, not Java's rules: the part's suite holds those.
Run: python3 sql/varka/plans/m9/results/VARKA-668-buckets.py
"""

import bisect
import datetime
import zoneinfo

DAY = 86400
UTC = datetime.timezone.utc
EPOCH = datetime.datetime(1970, 1, 1, tzinfo=UTC)
FIRST, LAST = -90 * 365 * DAY, 67 * 365 * DAY


class Zone:
    def __init__(self, name, first=FIRST):
        info = zoneinfo.ZoneInfo(name)

        def offset(t):
            at = EPOCH + datetime.timedelta(seconds=t)
            return int(at.astimezone(info).utcoffset().total_seconds())

        self.at, self.offsets = [], [offset(first)]
        step, t, now = 5 * DAY, first, self.offsets[0]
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


def buckets(zones):
    """time_bucket by whole days: the index by local division is off by how many buckets."""
    off = {}
    for name, z in zones.items():
        for width in (1, 7):
            for origin_local in (0, 9000):
                origin = z.earlier(origin_local)
                own = z.offset(origin)

                def start(k):
                    return z.kept(origin + own + k * width * DAY, own)

                for c in z.at:
                    for by in range(-2 * DAY, 2 * DAY, 1800):
                        t = c + by
                        if not FIRST + 40 * DAY < t < LAST - 40 * DAY:
                            continue
                        k = (z.local(t) - origin - own) // (width * DAY)
                        d = 0
                        while start(k + d) > t:
                            d -= 1
                        while start(k + d + 1) <= t:
                            d += 1
                        off.setdefault(d, set()).add(name)
                        off.setdefault((d, "rows"), []).append(t)
    for d in sorted(k for k in off if isinstance(k, int)):
        rows, seen = len(off[(d, "rows")]), len(off[d])
        print(f"time_bucket by days: index off by {d}: {rows} rows, {seen} zones")


def nearby(zones):
    """The most that two offsets differ by where they hold within five days of each other."""
    most = 0
    for z in zones:
        for i in range(len(z.at)):
            for j in range(i, len(z.at)):
                if z.at[j] - z.at[i] > 5 * DAY:
                    break
                most = max(most, abs(z.offsets[j + 1] - z.offsets[i]))
    print(f"the most two offsets within five days differ by: {most} s")


def three_starts(zones):
    """The last of the starts of the bucket on the clock and its two neighbours not past the row."""
    rows, wrong = 0, 0
    for z in zones:
        for first in (0, 37230):
            origin = z.earlier(first)
            own = z.offset(origin)
            for width in (DAY, 7 * DAY):

                def start(k):
                    return z.kept(first + k * width, own)

                for c in z.at:
                    for by in range(-2 * DAY, 2 * DAY + 1, 21600):
                        for t in (c + by - 1, c + by):
                            k = (t - origin) // width
                            while start(k) > t:
                                k -= 1
                            while start(k + 1) <= t:
                                k += 1
                            clock = (z.local(t) - first) // width
                            found = [s for s in map(start, (clock + 1, clock)) if s <= t]
                            answer = found[0] if found else start(clock - 1)
                            rows, wrong = rows + 1, wrong + (answer != start(k))
    print(f"the last of three starts: {rows} rows, {wrong} wrong")


def main():
    names = [
        name
        for name in sorted(zoneinfo.available_timezones())
        if not name.startswith(("Etc/", "posix", "right", "SystemV")) and "/" in name
    ]
    zones = {name: Zone(name) for name in names}
    buckets(zones)
    spread = max(max(z.offsets) - min(z.offsets) for z in zones.values())
    print(f"the most two offsets of one zone differ by: {spread} s")
    # From 1800, and each set of changes once.
    early = {}
    for name in names:
        z = Zone(name, -170 * 365 * DAY)
        early.setdefault((tuple(z.at), tuple(z.offsets)), z)
    nearby(early.values())
    three_starts(early.values())


if __name__ == "__main__":
    main()
