#!/bin/bash
# Measures everything that docs/RFQ.md asks for under "Feature 31 is done when", against a pipeline it starts and stops itself.
#   ./measure-rfq.sh               all parts. About 25 minutes if every rate holds, 35 if the limit is found, up to an hour if
#                                  minutes fail. Nothing else should run on the machine
#   ./measure-rfq.sh clients kill  only these. ./measure-rfq.sh --help lists them
#   ./measure-rfq.sh --quick       seconds instead of minutes, to see that it works. Not a measurement
# Results are in build/measure-rfq/<time>/: summary.md for people, results.jsonl for scripts. It works with Python's standard
# library alone. On a Mac some figures are missing, such as drops in UDP buffers, and the results say so.
set -euo pipefail
cd "$(dirname "$0")"
command -v python3 >/dev/null || { echo "python3 is needed" >&2; exit 1; }
[[ " $* " == *" --help "* || " $* " == *" -h "* ]] || ./gradlew --no-daemon -q shadowJar
# It takes this process's place, so that Ctrl-C reaches it and it can stop what it started.
exec python3 -B measure/main.py "$@"
