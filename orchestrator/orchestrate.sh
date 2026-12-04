#!/usr/bin/env sh
# Builds (if needed) and runs the SDLC orchestrator. Requires JDK 17+ (JAVA_HOME or PATH).
# Usage: orchestrator/orchestrate.sh run --requirement orchestrator/requirements/02-brownfield.md --approvals my-approvals.properties
#        orchestrator/orchestrate.sh test        # run the orchestrator's own test suite
set -eu
here=$(cd "$(dirname "$0")" && pwd)
if [ -n "${JAVA_HOME:-}" ]; then bin="$JAVA_HOME/bin/"; else bin=""; fi
classes="$here/build/classes"
stamp="$classes/.stamp"

if [ ! -f "$stamp" ] || [ -n "$(find "$here/src" -name '*.java' -newer "$stamp" | head -n 1)" ]; then
  mkdir -p "$classes"
  # shellcheck disable=SC2046
  "${bin}javac" -encoding UTF-8 --release 17 -d "$classes" $(find "$here/src" -name '*.java')
  date > "$stamp"
fi

if [ "${1:-}" = "test" ]; then
  exec "${bin}java" -cp "$classes" com.url.orchestrator.OrchestratorTest
fi
exec "${bin}java" -cp "$classes" com.url.orchestrator.Main "$@"
