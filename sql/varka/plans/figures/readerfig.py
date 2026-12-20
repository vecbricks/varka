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

"""Drawing helpers the reader figures 88 to 92 share: a labelled box, an empty dashed box, and
the two colours the owner fixed (blue for vector work, orange for Math calls)."""

from haversine import AFTER, BEFORE, STOCK

VECTOR = AFTER  # blue: vector work
CALL = BEFORE  # orange: Math calls
SPARK = STOCK  # grey: Spark's own code


def box(r, x, y, w, h, color, label=None, size=22, dash=None):
    """A box whose outline and label take one colour; dash makes it an empty placeholder."""
    if dash:
        for x1, y1, x2, y2 in [
            (x, y, x + w, y),
            (x + w, y, x + w, y + h),
            (x + w, y + h, x, y + h),
            (x, y + h, x, y),
        ]:
            r.line(x1, y1, x2, y2, color=color, width=2.4, dash=dash)
    else:
        r.rect(x, y, w, h, color=color, width=2.4)
    if label:
        r.text(x + w / 2, y + h / 2, label, size=size, anchor="middle", color=color)
