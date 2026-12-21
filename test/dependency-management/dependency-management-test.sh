#!/usr/bin/env bash

#########################################################################
#
# dependency-management-test.sh
#
# Copyright by toolarium, all rights reserved.
#
# This file is part of the toolarium common-gradle-build.
#
# The common-gradle-build is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# The common-gradle-build is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with Foobar. If not, see <http://www.gnu.org/licenses/>.
#
#########################################################################
#
# Tests gradle/build-element/base/dependency-management.gradle against
# Maven Central: a scratch project applies the local file, resolves the
# requested versions and compares the selected version.
#
#   - pinning:  every eachDependency rule (jackson, logback), each request
#               in its own configuration (no conflict resolution)
#   - exists:   every pinned version must resolve; a version that does not
#               exist on Maven Central fails (e.g. jackson-annotations 2.21.7)
#   - forces:   for each quarkusPluginVersion block, every force line of the
#               file is requested and must resolve to the forced version
#
# Needs Gradle (GRADLE, else gradle on the PATH), Java 17+ for Gradle 9
# (JAVA_HOME) and access to Maven Central.
#
# Usage: test/dependency-management/dependency-management-test.sh
#
#########################################################################


set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
RULE_FILE="$ROOT_DIR/gradle/build-element/base/dependency-management.gradle"
# native path for Gradle (Git Bash on Windows: C:/...)
RULE_FILE_NATIVE="$(cd "$(dirname "$RULE_FILE")" && (pwd -W 2>/dev/null || pwd))/$(basename "$RULE_FILE")"

GRADLE_CMD="${GRADLE:-gradle}"
if ! command -v "$GRADLE_CMD" >/dev/null 2>&1; then
    echo "Gradle not found: set GRADLE to the gradle executable or put gradle on the PATH."
    exit 2
fi

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT

FAILURES=0
TESTS=0

pass() { TESTS=$((TESTS + 1)); echo "  ok    $1"; }
fail() { TESTS=$((TESTS + 1)); FAILURES=$((FAILURES + 1)); echo "  FAIL  $1"; }

# eachDependency rules: <group:name:requested-version> <expected selected version>
PIN_CASES="
com.fasterxml.jackson.core:jackson-core:2.18.5 2.18.11
com.fasterxml.jackson.core:jackson-core:2.19.4 2.21.7
com.fasterxml.jackson.core:jackson-core:2.21.3 2.21.7
com.fasterxml.jackson.core:jackson-core:2.22.1 2.22.3
com.fasterxml.jackson.core:jackson-annotations:2.18.5 2.18.11
com.fasterxml.jackson.core:jackson-annotations:2.19.4 2.21
com.fasterxml.jackson.core:jackson-annotations:2.21.3 2.21
com.fasterxml.jackson.core:jackson-annotations:2.22.1 2.22
com.fasterxml.jackson.core:jackson-annotations:2.21 2.21
com.fasterxml.jackson.core:jackson-annotations:2.22 2.22
com.fasterxml.jackson.core:jackson-databind:2.18.5 2.18.11
com.fasterxml.jackson.core:jackson-databind:2.19.4 2.21.7
com.fasterxml.jackson.core:jackson-databind:2.21.3 2.21.7
com.fasterxml.jackson.core:jackson-databind:2.22.1 2.22.3
com.fasterxml.jackson.core:jackson-databind:2.21 2.21.7
com.fasterxml.jackson.core:jackson-databind:2.22 2.22.3
com.fasterxml.jackson.core:jackson-databind:2.20 2.20.0
com.fasterxml.jackson.core:jackson-databind:2.23 2.23.0
ch.qos.logback:logback-classic:1.2.3 1.2.13
ch.qos.logback:logback-classic:1.3.0 1.3.14
ch.qos.logback:logback-classic:1.4.0 1.4.14
ch.qos.logback:logback-classic:1.5.0 1.5.38
ch.qos.logback:logback-core:1.2.3 1.2.13
ch.qos.logback:logback-core:1.3.0 1.3.14
ch.qos.logback:logback-core:1.4.0 1.4.14
ch.qos.logback:logback-core:1.5.0 1.5.38
"

# writes a scratch project into $1 for quarkusPluginVersion $2 with the requests of the case list $3,
# runs it and writes "<conf> <requested> <selected|UNRESOLVED>" lines into $1/result.txt
run_project() {
    dir="$1"
    quarkus_version="$2"
    cases="$3"
    mkdir -p "$dir"
    echo "rootProject.name = 'dependency-management-test'" > "$dir/settings.gradle"
    {
        echo "plugins {"
        echo "    id 'java'"
        echo "}"
        echo "repositories {"
        echo "    mavenCentral()"
        echo "}"
        echo "ext.quarkusPluginVersion = \"$quarkus_version\""
        echo "apply from: '$RULE_FILE_NATIVE'"
        n=0
        echo "$cases" | while read -r requested expected; do
            [ -z "$requested" ] && continue
            n=$((n + 1))
            echo "configurations.create('c$n')"
            echo "dependencies.add('c$n', '$requested')"
        done
        cat <<'EOF'
tasks.register('printResolution') {
    def confs = configurations.matching { c ->
        c.name ==~ /c\d+/
    }
    doLast {
        confs.each { c ->
            c.incoming.resolutionResult.root.dependencies.each { d ->
                if (d instanceof org.gradle.api.artifacts.result.UnresolvedDependencyResult) {
                    println "RESULT ${c.name} ${d.requested.displayName} UNRESOLVED"
                } else {
                    println "RESULT ${c.name} ${d.requested.displayName} ${d.selected.moduleVersion.version}"
                }
            }
            // a rule may also rewrite a transitive request to a version that does not exist
            c.incoming.resolutionResult.allDependencies.each { d ->
                if (d instanceof org.gradle.api.artifacts.result.UnresolvedDependencyResult) {
                    println "UNRESOLVED ${c.name} ${d.requested.displayName}"
                }
            }
        }
    }
}
EOF
    } > "$dir/build.gradle"
    (cd "$dir" && "$GRADLE_CMD" -q --no-daemon --no-configuration-cache printResolution > "$dir/gradle.log" 2>&1)
    grep '^RESULT ' "$dir/gradle.log" | while read -r tag conf requested selected; do
        echo "$conf $requested $selected"
    done > "$dir/result.txt"
    grep '^UNRESOLVED ' "$dir/gradle.log" > "$dir/unresolved.txt"
}

# compares $1/result.txt with the case list $2
check_project() {
    dir="$1"
    cases="$2"
    label="$3"
    n=0
    failures_before="$FAILURES"
    if [ ! -s "$dir/result.txt" ]; then
        fail "$label: no result, gradle output:"
        sed 's/^/        /' "$dir/gradle.log"
        return
    fi
    while read -r tag conf requested; do
        fail "$label: $conf: unresolved dependency $requested"
    done < "$dir/unresolved.txt"
    echo "$cases" > "$dir/cases.txt"
    while read -r requested expected; do
        [ -z "$requested" ] && continue
        n=$((n + 1))
        selected=""
        while read -r conf req sel; do
            if [ "$conf" = "c$n" ]; then
                selected="$sel"
            fi
        done < "$dir/result.txt"
        if [ "$selected" = "$expected" ]; then
            pass "$label: $requested -> $expected"
        else
            fail "$label: $requested -> expected $expected, got ${selected:-nothing}"
        fi
    done < "$dir/cases.txt"
    # show the cause (e.g. Maven Central not reachable)
    if [ "$FAILURES" -ne "$failures_before" ]; then
        echo "        gradle output (last 20 lines):"
        tail -n 20 "$dir/gradle.log" | sed 's/^/        /'
    fi
}

# every useVersion value of the rule file must be an expected version of a pin case, so a new pin is not left untested
echo "dependency-management.gradle: pin cases cover every useVersion"
for version in $(sed -n "s/.*useVersion *['\"]\([^'\"\$]*\)['\"].*/\1/p" "$RULE_FILE" | sort -u); do
    covered=""
    for expected in $(echo "$PIN_CASES" | while read -r requested exp; do echo "$exp"; done); do
        if [ "$expected" = "$version" ]; then
            covered="yes"
        fi
    done
    if [ -n "$covered" ]; then
        pass "useVersion $version has a pin case"
    else
        fail "useVersion $version has no pin case in PIN_CASES"
    fi
done

echo "dependency-management.gradle: eachDependency rules"
run_project "$WORK_DIR/pin" "none" "$PIN_CASES"
check_project "$WORK_DIR/pin" "$PIN_CASES" "pin"

# force blocks: one run per quarkusPluginVersion, every force line of its block requested with version 0.0.1 (matches no eachDependency rule)
QUARKUS_VERSIONS="$(sed -n 's/.*"\$quarkusPluginVersion"\.toString()\.equals("\([^"]*\)").*/\1/p' "$RULE_FILE")"
# a quarkusPluginVersion block in another form would be skipped without notice
echo "dependency-management.gradle: quarkusPluginVersion blocks"
block_count="$(grep -c '^if .*quarkusPluginVersion' "$RULE_FILE")"
version_count="$(echo "$QUARKUS_VERSIONS" | grep -c .)"
if [ "$block_count" -eq "$version_count" ]; then
    pass "all $block_count quarkusPluginVersion blocks found"
else
    fail "$block_count quarkusPluginVersion blocks, but only $version_count in the form \"\$quarkusPluginVersion\".toString().equals(\"x\")"
fi

for quarkus_version in $QUARKUS_VERSIONS; do
    # block ends at the closing } in the first column; commented lines are skipped
    force_cases="$(awk -v v="$quarkus_version" '
        index($0, "equals(\"" v "\")") > 0 { inblock = 1; next }
        inblock && /^}/ { inblock = 0 }
        inblock && /^[ \t]*\/\// { next }
        inblock && /force/ {
            line = $0
            sub(/\r$/, "", line)
            orig = line
            sub(/.*force[ \t(]*["\047]/, "", line)
            sub(/["\047].*/, "", line)
            k = split(line, part, ":")
            if (k == 3 && index(line, "$") == 0) {
                print part[1] ":" part[2] ":0.0.1 " part[3]
            } else {
                print "INVALID " orig
            }
        }' "$RULE_FILE")"
    echo "dependency-management.gradle: forces for quarkusPluginVersion $quarkus_version"
    if [ -z "$force_cases" ]; then
        fail "quarkus $quarkus_version: no force lines found"
        continue
    fi
    invalid="$(echo "$force_cases" | grep '^INVALID ')"
    if [ -n "$invalid" ]; then
        fail "quarkus $quarkus_version: force line not in the form force 'group:name:version':"
        echo "$invalid" | sed 's/^INVALID */        /'
        force_cases="$(echo "$force_cases" | grep -v '^INVALID ')"
    fi
    run_project "$WORK_DIR/quarkus-$quarkus_version" "$quarkus_version" "$force_cases"
    check_project "$WORK_DIR/quarkus-$quarkus_version" "$force_cases" "quarkus $quarkus_version"
done

echo ""
echo "$TESTS tests, $FAILURES failures"
[ "$FAILURES" -eq 0 ]
