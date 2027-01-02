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
"""The arithmetic of vechrono's ParseForms.epochDay(head, tail), again in Python (VARKA-899.md 2).

  VARKA-899-date-text-sweep.py days     # all 10^8 texts dddd-dd-dd against a calendar that counts days
  VARKA-899-date-text-sweep.py layout   # good texts with one or two of their ten bytes changed

`days` prints the texts tried, the texts accepted and the differences; `layout` prints the texts
tried and the differences. Read at vechrono b0df0f2. It uses every core for under a minute.
"""

import random
import re
import sys
from multiprocessing import Pool

ALL = (1 << 64) - 1
HEAD = int.from_bytes(b"0000-00-", "little")
TAIL = int.from_bytes(b"00-00-00", "little")
HEAD_ROOM = 0x7F76_767F_7676_7676
TAIL_ROOM = 0x7676_7F76_767F_7676
HIGH_BITS = 0x8080_8080_8080_8080
NUMBERS = 0x00FF_0000_FF00_00FF
NOT_ZERO = 0x0080_0000_8000_007F
MONTH_ROOM = (127 - 12) << 24
MONTHS = 0xB_ABAB_BABA_B430
EPOCH = 719_528
DAYS = [31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31]


def epoch_day(text):
    """What the kernel gives for ten bytes: the epoch day, or None for a text it reports."""
    h = int.from_bytes(text[:8], "little") ^ HEAD
    x = int.from_bytes(text[2:], "little") ^ TAIL
    numbers = (10 * x + (x >> 8)) & NUMBERS
    year = (10 * h + (h >> 8)) & ALL
    century, low = year & 0xFF, year >> 16 & 0xFF
    if_zero = (low - 1) & ALL
    leap = ((((low | (century & (if_zero >> 62))) & 3) - 1) & ALL) >> 63
    month = MONTHS >> (numbers >> 22 & 0x3C)
    day = numbers >> 48
    odd = h | (h + HEAD_ROOM) | x | (x + TAIL_ROOM) | (NOT_ZERO - numbers)
    odd |= (numbers + MONTH_ROOM) | (28 + (month & 3) + ((month >> 2) & leap) - day)
    if odd & HIGH_BITS:
        return None
    centuries = century + 1 - (if_zero >> 63)
    late = month >> 3 & 1
    before = 36_525 * century + 365 * low + (low + 3 >> 2) - centuries + (centuries + 3 >> 2)
    before += (489 * (numbers >> 24 & 0xFF) - 480 >> 4) - 2 * late + (late & leap)
    return before + day - 1 - EPOCH


def month_length(year, month):
    leap = year % 4 == 0 and (year % 100 != 0 or year % 400 == 0)
    return DAYS[month - 1] + (leap and month == 2)


def calendar(first, last):
    """(year, month, day) -> epoch day for the years first to last - 1, by counting from year 0."""
    table, epoch = {}, -EPOCH
    for year in range(last):
        for month in range(1, 13):
            for day in range(1, month_length(year, month) + 1):
                if year >= first:
                    table[year, month, day] = epoch
                epoch += 1
    return table


def days(years):
    table = calendar(*years)
    tried = accepted = wrong = 0
    for year in range(*years):
        for month in range(100):
            for day in range(100):
                got = epoch_day(b"%04d-%02d-%02d" % (year, month, day))
                tried += 1
                accepted += got is not None
                wrong += got != table.get((year, month, day))
    return tried, accepted, wrong


def is_date(text):
    if not re.fullmatch(rb"[0-9]{4}-[0-9]{2}-[0-9]{2}", text):
        return False
    year, month, day = int(text[:4]), int(text[5:7]), int(text[8:])
    return 1 <= month <= 12 and 1 <= day <= month_length(year, month)


def layout(seed):
    draw = random.Random(seed)
    tried = wrong = 0
    for _ in range(60):
        good = b"%04d-%02d-%02d" % (
            draw.randrange(10000),
            draw.randrange(1, 13),
            draw.randrange(1, 29),
        )
        for p in range(10):
            # Mostly one byte; three times in ten a second one after it, drawn at random.
            for q in range(p + 1, 10) if draw.random() < 0.3 else [p]:
                for value in range(256):
                    text = bytearray(good)
                    text[p] = value
                    if q != p:
                        text[q] = draw.randrange(256)
                    tried += 1
                    wrong += (epoch_day(bytes(text)) is not None) != is_date(bytes(text))
    return tried, wrong


if __name__ == "__main__":
    with Pool() as pool:
        if sys.argv[1] == "days":
            parts = pool.map(days, [(y, y + 25) for y in range(0, 10000, 25)], chunksize=1)
        else:
            parts = pool.map(layout, range(48))
    print(*[sum(column) for column in zip(*parts)])
