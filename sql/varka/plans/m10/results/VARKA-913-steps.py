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
"""How many remainders the greatest common divisor of two drawn integers takes, for row 913: the
mean over the rows, and the mean of the slowest row of a vector of 2, 4, 8 and 16 lanes, which is
how often a loop over that vector turns.

Run: python3 sql/varka/plans/m10/results/VARKA-913-steps.py
"""

import random

ROWS = 1 << 17


def steps(x, y):
    count = 0
    while y:
        x, y = y, x % y
        count += 1
    return count


def most(bits):
    """The steps of two neighbouring Fibonacci numbers of at most `bits` bits, the worst pair.
    The smaller comes first: Spark's loop does not order its operands, so that costs a turn more.
    """
    a, b = 1, 2
    while a + b < 1 << bits:
        a, b = b, a + b
    return steps(a, b)


def main():
    r = random.Random(913)
    print("bits  mean  of 2  of 4  of 8  of 16  most")
    for bits in (7, 15, 31, 63):
        rows = [steps(r.getrandbits(bits), r.getrandbits(bits)) for _ in range(ROWS)]
        means = [
            sum(max(rows[i : i + n]) for i in range(0, ROWS, n)) * n / ROWS
            for n in (1, 2, 4, 8, 16)
        ]
        print("%4d  %4.1f  %4.1f  %4.1f  %4.1f  %5.1f  %4d" % (bits, *means, most(bits)))


if __name__ == "__main__":
    main()
