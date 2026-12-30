#!/usr/bin/env python3

# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Prints a summary of the JUnit plain-formatter reports in output/build/logs:
# per-connector totals, every failed test, and every skipped test grouped by
# its skip reason (one line per reason). antTest.sh sends the Ant output to a
# file, so without this the Travis log carries no test counts.

import collections
import glob
import os
import re
import sys

LOGS = "output/build/logs"
SUITE_RE = re.compile(r"^Testsuite: (\S+)")
COUNT_RE = re.compile(
    r"^Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)")
CASE_RE = re.compile(r"^Testcase: (\S+) took")
SKIP_RE = re.compile(r"^\tSKIPPED(?:: ?(.*))?$")
FAIL_RE = re.compile(r"^\t(FAILED|Caused an ERROR)")


def ignore_reason(suite, method):
    """Read the @Ignore text from the test source when JUnit gave none."""
    path = os.path.join("test", suite.replace(".", "/") + ".java")
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            src = f.read()
    except OSError:
        return None
    lines = src.splitlines()
    if method == suite:
        decl = re.compile(r"^\s*public\s+(?:abstract\s+)?class\s")
    else:
        decl = re.compile(r"\bvoid\s+" + re.escape(method) + r"\s*\(")
    for i, line in enumerate(lines):
        if not decl.search(line):
            continue
        # Walk back over the annotations and comments above the declaration.
        j = i - 1
        while j >= 0 and re.match(r"^\s*(@|//|/\*|\*|$)", lines[j]):
            m = re.match(r'^\s*@Ignore\s*(?:\(\s*"?(.*?)"?\s*\))?\s*(?://\s*(.*))?$',
                         lines[j])
            if m:
                text = m.group(1) or m.group(2) or "no message given upstream"
                where = "on class" if method == suite else "on test"
                return "upstream @Ignore %s: %s" % (where, text.strip())
            j -= 1
        break
    return None


def main():
    totals = collections.Counter()
    per_conn = collections.defaultdict(collections.Counter)
    skipped = collections.defaultdict(list)
    failed = []
    files = sorted(glob.glob(os.path.join(LOGS, "TEST-*.txt")))
    for path in files:
        conn = os.path.basename(path).rsplit(".", 2)[-2]
        suite = case = None
        with open(path, encoding="utf-8", errors="replace") as f:
            for line in f:
                line = line.rstrip("\n")
                m = SUITE_RE.match(line)
                if m:
                    suite = m.group(1)
                    continue
                m = COUNT_RE.match(line)
                if m:
                    run, fail, err, skip = map(int, m.groups())
                    for k, v in (("suites", 1), ("run", run), ("failures", fail),
                                 ("errors", err), ("skipped", skip)):
                        totals[k] += v
                        per_conn[conn][k] += v
                    continue
                m = CASE_RE.match(line)
                if m:
                    case = m.group(1)
                    continue
                m = SKIP_RE.match(line)
                if m and case:
                    reason = (m.group(1) or "").strip()
                    if not reason:
                        reason = ignore_reason(suite, case) or \
                            "JUnit assumption not met (no message)"
                    skipped[reason].append("%s.%s[%s]" % (suite, case, conn))
                    continue
                if FAIL_RE.match(line) and case:
                    failed.append("%s.%s[%s]" % (suite, case, conn))

    print("=" * 72)
    print("TEST SUMMARY (%d report files in %s)" % (len(files), LOGS))
    if failed:
        print("Failed tests:")
        for t in failed:
            print("  FAILED " + t)
    print("Skipped tests by reason:")
    for reason, tests in sorted(skipped.items()):
        print("  SKIPPED (%d) reason=%s: %s" % (len(tests), reason, ", ".join(tests)))
    for conn, c in sorted(per_conn.items()):
        passed = c["run"] - c["failures"] - c["errors"] - c["skipped"]
        print("Connector %s: %d suites, Tests run: %d, Passed: %d, Failures: %d, "
              "Errors: %d, Skipped: %d" % (conn, c["suites"], c["run"], passed,
                                           c["failures"], c["errors"], c["skipped"]))
    passed = totals["run"] - totals["failures"] - totals["errors"] - totals["skipped"]
    print("TOTAL: %d suites, Tests run: %d, Passed: %d, Failures: %d, Errors: %d, "
          "Skipped: %d" % (totals["suites"], totals["run"], passed,
                           totals["failures"], totals["errors"], totals["skipped"]))
    print("=" * 72)
    return 0 if files else 1


if __name__ == "__main__":
    sys.exit(main())
