#!/usr/bin/env bash
# The one command that proves the tree is healthy. Testers run this, not their own ad-hoc commands.
set -uo pipefail
cd "$(dirname "$0")/.."
echo "=== assembleDebug ==="
${SIGHTLINE_GRADLE:-./gradlew} --no-daemon --console=plain assembleDebug 2>&1 | tail -25
ASSEMBLE=${PIPESTATUS[0]}
echo "=== unit tests ==="
${SIGHTLINE_GRADLE:-./gradlew} --no-daemon --console=plain testDebugUnitTest 2>&1 | tail -25
TESTS=${PIPESTATUS[0]}
echo
echo "assembleDebug exit : $ASSEMBLE"
echo "unit tests exit    : $TESTS"
if [ "$ASSEMBLE" -eq 0 ] && [ "$TESTS" -eq 0 ]; then echo "RESULT: GREEN"; exit 0; else echo "RESULT: RED"; exit 1; fi
