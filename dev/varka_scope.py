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

"""
Classify a change by the files it touches, for the build's precondition (VARKA-160).

Reads repository-relative paths, one per line, on stdin and prints one word:
``spark`` (a file outside Varka's own changed, so Spark's module matrix runs), ``scoped``
(every file is Varka's and at least one is code: the Varka suites run, the matrix does not),
``docs`` (only Varka's documents changed, or files that no suite reads: tools, benchmark
results) or ``none``. The rule lives in
``sparktestsupport.modules.varka_change_scope`` with its doctests; this is its command line.

    git diff --name-only BASE HEAD | dev/varka_scope.py

With VARKA_DIFF_BASE and VARKA_DIFF_HEAD set, as in the build, an edit of build_and_test.yml that
stays inside its ``varka-docs`` job counts as a tool's, not as Spark's.
"""

import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__))))
from sparktestsupport.modules import varka_change_scope
from sparktestsupport.utils import name_docs_job_edit

if __name__ == "__main__":
    if "-h" in sys.argv[1:] or "--help" in sys.argv[1:]:
        print(__doc__)
        sys.exit(0)
    files = sys.stdin.read().split()
    base, head = os.environ.get("VARKA_DIFF_BASE"), os.environ.get("VARKA_DIFF_HEAD")
    if base and head:
        files = name_docs_job_edit(files, base, head)
    print(varka_change_scope(files))
