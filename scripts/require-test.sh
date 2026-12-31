#!/usr/bin/env bash
# Checks JUnit result files: the given class ran, and nothing failed or was skipped.
# Usage: scripts/require-test.sh <results folder> <test class>
set -euo pipefail

results="${1:?Usage: scripts/require-test.sh <results folder> <test class>}"
class="${2:?Usage: scripts/require-test.sh <results folder> <test class>}"

python3 -I - "$results" "$class" << 'PY'
import pathlib
import sys
import xml.etree.ElementTree as ET

folder, wanted = sys.argv[1:]
cases = [c for f in sorted(pathlib.Path(folder).rglob("*.xml")) for c in ET.parse(f).iter("testcase")]
bad = [c for c in cases if any(c.find(tag) is not None for tag in ("failure", "error", "skipped"))]
for case in cases:
    print("not passed:" if case in bad else "passed:", f"{case.get('classname')}.{case.get('name')}")
for case in bad:
    for problem in case:
        if problem.tag in ("failure", "error"):
            print(f"\n{case.get('name')}:", *(problem.text or "").splitlines()[:20], sep="\n")
if bad or not any(c.get("classname") == wanted for c in cases):
    sys.exit(f"FAIL: {wanted} did not run, or a test did not pass")
print(f"PASS: {len(cases)} test(s)")
PY
