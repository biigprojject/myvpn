#!/usr/bin/env python3
"""Surface Android CI test/compile failures as concise GitHub annotations."""
import glob
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

log = Path(sys.argv[1]).read_text(errors="replace")
for line in log.splitlines():
    if line.startswith("e: ") or " FAILED" in line or "Execution failed for task" in line:
        print("::error::" + line[:500].replace("%", "%25"))
for path in glob.glob("app/build/test-results/testDebugUnitTest/TEST-*.xml"):
    root = ET.parse(path).getroot()
    for case in root.findall("testcase"):
        for failure in case.findall("failure"):
            msg = failure.get("message", "test failed").replace("%", "%25").replace("\n", "%0A")
            print(f"::error::{case.get('classname')}.{case.get('name')}: {msg[:700]}")
