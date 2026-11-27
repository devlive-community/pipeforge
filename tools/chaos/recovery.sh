#!/usr/bin/env bash
#
# Copyright (c) 2026 devlive-community/pipeforge
#
# Licensed under the MIT License. See the LICENSE file in the
# project root for full license text.
#
# The chaos recovery scenario: builds the distribution, then copies a million rows from MySQL to
# PostgreSQL twice on two masters and three workers while faults go on, and reconciles the
# targets row for row. MySQL and PostgreSQL run in Docker. See development/testing.
#
#   tools/chaos/recovery.sh [--minutes N] [--seed N] [--skip-build]
#
# On a failure the logs, the checkpoints and the record of the faults are kept in
# pipeforge-e2e/target/chaos/; --seed with the seed the failure names replays the same faults.
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
properties=()
build=true

usage() {
  sed -n '8,15p' "$0" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
  case "$1" in
    --minutes)
      [ $# -ge 2 ] || { echo "$1 needs a value" >&2; exit 2; }
      case "$2" in
        ''|*[!0-9]*) echo "$1 needs a whole number, not '$2'" >&2; exit 2 ;;
      esac
      properties+=("-Dpipeforge.chaos.minutes=$2")
      shift 2
      ;;
    --seed)
      [ $# -ge 2 ] || { echo "$1 needs a value" >&2; exit 2; }
      case "$2" in
        ''|-|*[!0-9-]*) echo "$1 needs a whole number, not '$2'" >&2; exit 2 ;;
      esac
      properties+=("-Dpipeforge.chaos.seed=$2")
      shift 2
      ;;
    --skip-build) build=false; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

cd "$root"
if [ "$build" = true ]; then
  ./mvnw -B -ntp install -pl pipeforge-dist -am -DskipTests -Djacoco.skip=true
fi
./mvnw -B -ntp verify -pl pipeforge-e2e -Pchaos -Djacoco.skip=true ${properties[@]+"${properties[@]}"}
