#!/usr/bin/env bash
#
# Copyright (c) 2026 devlive-community/pipeforge
#
# Licensed under the MIT License. See the LICENSE file in the
# project root for full license text.
#
# Unit tests for the CI scripts in .ci/. Each case feeds a changed-file list (or a commit
# history) to a script and compares the output with the expected value.
#
# Usage: .ci/tests/run.sh

set -euo pipefail

CI_DIR="$(cd "$(dirname "$0")/.." && pwd)"
ROOT="$(cd "$CI_DIR/.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

passed=0
failed=0

check() { # <name> <expected> <actual>
    if [ "$2" = "$3" ]; then
        passed=$((passed + 1))
        echo "  ok    $1"
    else
        failed=$((failed + 1))
        echo "  FAIL  $1"
        echo "        expected: $2"
        echo "        actual:   $3"
    fi
}

# ------------------------------------------------------------------ maven-modules.sh

make_reactor() {
    local r="$WORK/reactor"
    mkdir -p "$r/pipeforge-api/src/main/java" "$r/pipeforge-engine/engine-api/src" \
        "$r/pipeforge-engine/engine-worker/src" "$r/pipeforge-connectors/connector-fake/src" \
        "$r/tools/build-checks/fixtures/good" "$r/docs" "$r/.mvn"
    cat >"$r/pom.xml" <<'EOF'
<project>
    <modules>
        <module>pipeforge-api</module>
        <module>pipeforge-engine</module>
        <module>pipeforge-connectors</module>
    </modules>
</project>
EOF
    echo '<project/>' >"$r/pipeforge-api/pom.xml"
    cat >"$r/pipeforge-engine/pom.xml" <<'EOF'
<project>
    <modules>
        <module>engine-api</module>
        <module>engine-worker</module>
    </modules>
</project>
EOF
    echo '<project/>' >"$r/pipeforge-engine/engine-api/pom.xml"
    echo '<project/>' >"$r/pipeforge-engine/engine-worker/pom.xml"
    printf '<project><modules><module>connector-fake</module></modules></project>\n' \
        >"$r/pipeforge-connectors/pom.xml"
    echo '<project/>' >"$r/pipeforge-connectors/connector-fake/pom.xml"
    echo '<project/>' >"$r/tools/build-checks/fixtures/good/pom.xml"
    echo "$r"
}

modules_for() { # <reactor> <files...>
    local r="$1"
    shift
    printf '%s\n' "$@" | bash "$CI_DIR/maven-modules.sh" --root "$r"
}

echo "maven-modules.sh:"
R="$(make_reactor)"
check "single module" "maven_modules=pipeforge-api" \
    "$(modules_for "$R" pipeforge-api/src/main/java/A.java)"
check "nested module wins over its parent" "maven_modules=pipeforge-engine/engine-worker" \
    "$(modules_for "$R" pipeforge-engine/engine-worker/src/Task.java)"
check "parent POM selects the aggregator module" "maven_modules=pipeforge-engine" \
    "$(modules_for "$R" pipeforge-engine/pom.xml)"
check "several modules are sorted and de-duplicated" \
    "maven_modules=pipeforge-api,pipeforge-connectors/connector-fake" \
    "$(modules_for "$R" pipeforge-connectors/connector-fake/src/F.java pipeforge-api/pom.xml \
        pipeforge-api/src/main/java/B.java)"
check "root POM selects the full reactor" "maven_modules=:all" \
    "$(modules_for "$R" pipeforge-api/pom.xml pom.xml)"
check "wrapper config selects the full reactor" "maven_modules=:all" \
    "$(modules_for "$R" .mvn/jvm.config)"
check "shared SpotBugs filter selects the full reactor" "maven_modules=:all" \
    "$(modules_for "$R" tools/spotbugs/exclude.xml)"
check "docs-only change selects nothing" "maven_modules=" \
    "$(modules_for "$R" docs/index.mdx README.md)"
check "fixture POM outside the reactor selects nothing" "maven_modules=" \
    "$(modules_for "$R" tools/build-checks/fixtures/good/pom.xml)"
check "deleted file in a module still maps to the module" "maven_modules=pipeforge-api" \
    "$(modules_for "$R" pipeforge-api/src/main/java/Removed.java)"
check "similar prefix does not match another module" "maven_modules=" \
    "$(modules_for "$R" pipeforge-api-extra/src/X.java)"
check "example jobs select the CLI" "maven_modules=pipeforge-cli" \
    "$(modules_for "$R" examples/fake-to-console.yaml)"
check "the dev compose file selects the CLI, the scripts nothing" "maven_modules=pipeforge-cli" \
    "$(modules_for "$R" dev/docker-compose.yaml dev/up.sh)"
check "the design tokens select the CLI, their theme nothing" "maven_modules=pipeforge-cli" \
    "$(modules_for "$R" pipeforge-design-tokens/src/tokens.css pipeforge-design-tokens/src/theme.css)"
check "empty change list selects nothing" "maven_modules=" "$(modules_for "$R" "")"

GITHUB_OUTPUT="$WORK/gh-output"
export GITHUB_OUTPUT
printf 'pipeforge-api/x\n' | bash "$CI_DIR/maven-modules.sh" --root "$R" --github-output >/dev/null
check "--github-output appends the result" "maven_modules=pipeforge-api" "$(cat "$GITHUB_OUTPUT")"
unset GITHUB_OUTPUT

# ------------------------------------------------------------------ components.conf

components_for() { # <files...> -> "name=value ..." for the components that are true
    printf '%s\n' "$@" | (cd "$ROOT" && bash .ci/changed-components.sh --files - 2>/dev/null) |
        grep -E '=true$' | grep -v '^any=' | sed 's/=true$//' | paste -sd' ' -
}

echo "components.conf:"
check "Java source runs java and docs" "java docs" "$(components_for pipeforge-api/src/main/java/A.java)"
check "design tokens run java (the run reports inline them), web and docs" "java web docs" "$(components_for pipeforge-design-tokens/src/tokens.css)"
check "the theme of the design tokens runs web and docs" "web docs" "$(components_for pipeforge-design-tokens/src/theme.css)"
check "the token tests run web and docs" "web docs" "$(components_for pipeforge-design-tokens/test/tokens.test.js)"
check "Web UI runs web and docs" "web docs" "$(components_for pipeforge-ui/src/app/Shell.tsx)"
check "TypeScript client runs web and docs" "web docs" "$(components_for pipeforge-client-ts/src/index.ts)"
check "OpenAPI document runs java, web and docs" "java web docs" "$(components_for pipeforge-server/openapi.json)"
check "docs content runs docs only" "docs" "$(components_for docs/content/en-US/getting-started/overview.mdx)"
check "docs-map runs docs only" "docs" "$(components_for docs-map.yaml)"
check "pnpm lockfile runs web and docs" "web docs" "$(components_for pnpm-lock.yaml)"
check "root POM runs java and build-checks" "java build-checks" "$(components_for pom.xml)"
check "docs workflow runs everything" "java build-checks dev-env web docs" "$(components_for .github/workflows/docs.yml)"
check "build-check fixture runs build-checks only" "build-checks" \
    "$(components_for tools/build-checks/fixtures/good/pom.xml)"
check "license header script runs build-checks" "build-checks" \
    "$(components_for tools/license-header/check.sh)"
check "Markdown only runs nothing" "" "$(components_for README.md CONTRIBUTING.zh-CN.md)"
check "CI workflow runs everything" "java build-checks dev-env web docs" "$(components_for .github/workflows/ci.yml)"
check "CI scripts run everything" "java build-checks dev-env web docs" "$(components_for .ci/maven-modules.sh)"
check "Dependabot config runs nothing" "" "$(components_for .github/dependabot.yml)"
check "dev compose file runs java and dev-env" "java dev-env" "$(components_for dev/docker-compose.yaml)"
check "dev scripts run dev-env only" "dev-env" "$(components_for dev/up.sh)"
check "example jobs run java" "java" "$(components_for examples/fake-to-console.yaml)"
check "engine runs java, dev-env and docs" "java dev-env docs" \
    "$(components_for pipeforge-engine/engine-master/src/main/java/org/devlive/pipeforge/engine/master/JobMaster.java)"
check "distribution runs java, dev-env and docs" "java dev-env docs" \
    "$(components_for pipeforge-dist/src/main/dist/conf/worker.yaml)"
check "dev command runs java, dev-env and docs" "java dev-env docs" \
    "$(components_for pipeforge-cli/src/main/java/org/devlive/pipeforge/cli/command/DevCommand.java)"
check "community files run nothing" "" \
    "$(components_for .github/CODEOWNERS .github/ISSUE_TEMPLATE/bug_report.yml .github/labels.yml)"

# ------------------------------------------------------------------ check-community-files.sh

echo "check-community-files.sh:"

community_copy() { # -> fresh copy of the real community files
    local c="$WORK/community-$1"
    mkdir -p "$c/.github"
    cp "$ROOT"/CONTRIBUTING.md "$ROOT"/CONTRIBUTING.zh-CN.md "$ROOT"/CODE_OF_CONDUCT.md \
        "$ROOT"/SECURITY.md "$ROOT"/GOVERNANCE.md "$ROOT"/MAINTAINERS.md "$ROOT"/docs-map.yaml "$c/"
    cp -R "$ROOT"/.github/ISSUE_TEMPLATE "$c/.github/"
    cp "$ROOT"/.github/CODEOWNERS "$ROOT"/.github/PULL_REQUEST_TEMPLATE.md \
        "$ROOT"/.github/labels.yml "$ROOT"/.github/labeler.yml "$c/.github/"
    echo "$c"
}

community_status() { # <dir> -> exit status of the checker
    bash "$CI_DIR/check-community-files.sh" --root "$1" >/dev/null 2>&1
    echo $?
}

C="$(community_copy ok)"
check "repository files pass" "0" "$(community_status "$C")"

C="$(community_copy missing)"
rm "$C/SECURITY.md"
check "missing SECURITY.md fails" "1" "$(community_status "$C")"

C="$(community_copy owner)"
echo "/pipeforge-api/ @someone-unknown" >>"$C/.github/CODEOWNERS"
check "CODEOWNERS owner not in MAINTAINERS fails" "1" "$(community_status "$C")"

C="$(community_copy noowner)"
echo "/pipeforge-api/" >>"$C/.github/CODEOWNERS"
check "CODEOWNERS rule without owner fails" "1" "$(community_status "$C")"

C="$(community_copy badowner)"
echo "/dev/ qianmoQ" >>"$C/.github/CODEOWNERS"
check "CODEOWNERS owner without @ fails" "1" "$(community_status "$C")"

C="$(community_copy label)"
sed -i.bak 's/labels: \["type\/bug"\]/labels: ["type\/defect"]/' "$C/.github/ISSUE_TEMPLATE/bug_report.yml"
check "issue form with undefined label fails" "1" "$(community_status "$C")"

C="$(community_copy dupid)"
printf '  - type: input\n    id: version\n    attributes:\n      label: Again\n' \
    >>"$C/.github/ISSUE_TEMPLATE/bug_report.yml"
check "issue form with duplicate id fails" "1" "$(community_status "$C")"

C="$(community_copy noname)"
sed -i.bak '/^name:/d' "$C/.github/ISSUE_TEMPLATE/docs_issue.yml"
check "issue form without name fails" "1" "$(community_status "$C")"

C="$(community_copy labeler)"
printf 'area/unknown:\n  - changed-files:\n      - any-glob-to-any-file: x/**\n' >>"$C/.github/labeler.yml"
check "labeler with undefined label fails" "1" "$(community_status "$C")"

C="$(community_copy color)"
printf -- '- name: extra\n  color: zzzzzz\n  description: bad color\n' >>"$C/.github/labels.yml"
check "label with invalid color fails" "1" "$(community_status "$C")"

C="$(community_copy guides)"
printf '\n## 10. Extra\n' >>"$C/CONTRIBUTING.md"
check "contribution guides with different sections fail" "1" "$(community_status "$C")"

C="$(community_copy docsmap)"
printf -- '- paths: ["pipeforge-cli/**"]\n' >"$C/docs-map.yaml"
check "docs-map entry without docs fails" "1" "$(community_status "$C")"

# ------------------------------------------------------------------ summary

echo "$passed passed, $failed failed"
[ "$failed" -eq 0 ]
