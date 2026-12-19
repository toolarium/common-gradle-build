#!/usr/bin/env bash

#########################################################################
#
# quarkus-migration-launcher-test.sh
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
# Tests gradle/build-element/quarkus/migration/QuarkusMigrationLauncher.java against stub
# migrations (3.40, 4.0, 4.1, 4.10), and the launcher with the real
# migrations end to end, called as the build does (validateQuarkusVersion):
#
#   - target:   none -> 3.40, a line, a major (newest line, numeric
#               4.10 > 4.9), an exact version (--target), unknown
#               targets like 5 stop the run
#   - version:  each service's gradle.properties is read first, a
#               service on the target line or newer is not migrated
#   - chain:    an older service runs every migration up to the target;
#               a dry run applies the earlier steps to a temporary copy,
#               --apply writes step by step
#   - dirty:    uncommitted changes are checked once before the first step
#   - failure:  a failing step stops the later ones
#
# The migrations themselves are tested by <line>/quarkus-migration-test.sh.
#
# Usage: test/quarkus-migration/quarkus-migration-launcher-test.sh
#
#########################################################################


set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
LAUNCHER="$ROOT_DIR/gradle/build-element/quarkus/migration/QuarkusMigrationLauncher.java"
MIGRATION_HOME="$ROOT_DIR/gradle/build-element/quarkus/migration"

JAVA="java"
[ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ] && JAVA="$JAVA_HOME/bin/java"
# the reports contain UTF-8 characters, independent of the platform encoding (e.g. cp1252 on Windows)
JAVA_ENCODING="-Dstdout.encoding=UTF-8"

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT

FAILURES=0
TESTS=0

pass() { TESTS=$((TESTS + 1)); echo "  ok    $1"; }
fail() { TESTS=$((TESTS + 1)); FAILURES=$((FAILURES + 1)); echo "  FAIL  $1"; }

# stub migration: prints the services and versions it sees, --apply raises the version to <line>.0 (or --target),
# a service named svc-fail makes it exit with 3
HOME_DIR="$WORK_DIR/home"
for line in 3.40 4.0 4.1 4.10; do
    mkdir -p "$HOME_DIR/$line"
    cat > "$HOME_DIR/$line/QuarkusMigration.java" <<EOF
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

public final class QuarkusMigration {
    public static void main(String[] args) throws Exception {
        boolean apply = false;
        String version = "$line.0";
        List<String> seen = new ArrayList<>();
        List<Path> services = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--apply")) {
                apply = true;
            } else if (args[i].equals("--allow-dirty")) {
                seen.add("allow-dirty");
            } else if (args[i].equals("--target")) {
                version = args[++i];
                seen.add("target=" + version);
            } else {
                services.add(Paths.get(args[i]));
            }
        }
        for (Path service : services) {
            Path properties = service.resolve("gradle.properties");
            String current = Files.readAllLines(properties).get(0).split("=")[1].trim();
            seen.add(service.getFileName() + "@" + current);
            if (service.getFileName().toString().equals("svc-fail")) {
                System.out.println("step $line failed");
                System.exit(3);
            }
            if (apply) {
                Files.writeString(properties, "quarkusPluginVersion = " + version + "\n");
            }
        }
        System.out.println("step $line apply=" + apply + " " + String.join(" ", seen));
    }
}
EOF
done
mkdir -p "$HOME_DIR/5.0" "$HOME_DIR/notes"   # no migration file / no line name: ignored

# $1 directory, $2 service name, $3 version
service() {
    mkdir -p "$1/$2"
    echo "quarkusPluginVersion = $3" > "$1/$2/gradle.properties"
}

# a fresh workspace: 3.6.9, 3.20, 3.40 and 4.0 services and one with an unreadable version
workspace() {
    rm -rf "$WORK_DIR/ws"
    service "$WORK_DIR/ws" svc-old 3.6.9
    service "$WORK_DIR/ws" svc-320 3.20.6.2
    service "$WORK_DIR/ws" svc-340 3.40.1.2
    service "$WORK_DIR/ws" svc-401 4.0.1
    service "$WORK_DIR/ws" svc-bad abc
}

version_of() {
    sed -n 's/^quarkusPluginVersion = //p' "$WORK_DIR/ws/$1/gradle.properties"
}

launch() {
    "$JAVA" "$JAVA_ENCODING" "-Dquarkus.migration.home=$HOME_DIR" "$LAUNCHER" "$@" > "$WORK_DIR/out.txt" 2> "$WORK_DIR/err.txt"
}

# $1 expected text in stdout, $2 test name
assert_out() {
    if grep -qF -- "$1" "$WORK_DIR/out.txt"; then pass "$2"; else fail "$2 (missing: $1)"; fi
}

# $1 text not expected in stdout, $2 test name
assert_not_out() {
    if grep -qF -- "$1" "$WORK_DIR/out.txt"; then fail "$2 (found: $1)"; else pass "$2"; fi
}

# $1 expected text on stderr, $2 test name, $3... launcher arguments
assert_rejected() {
    local expected="$1" name="$2"
    shift 2
    launch "$@"
    local rc=$?
    if [ "$rc" -eq 2 ] && grep -qF -- "$expected" "$WORK_DIR/err.txt"; then
        pass "$name"
    else
        fail "$name (exit $rc: $(cat "$WORK_DIR/err.txt"))"
    fi
}

echo "quarkus-migration-launcher-test"

# no version: 3.40
workspace
launch "$WORK_DIR/ws"
assert_out "# Quarkus migration to 3.40" "no version: target 3.40"
assert_out "| svc-320 | 3.20.6.2 | 3.20.6.2 → 3.40 | migrate |" "3.20 service migrates to 3.40"
assert_out "| svc-old | 3.6.9 | 3.6.9 → 3.40 | migrate |" "3.6.9 service migrates to 3.40"
assert_out "| svc-340 | 3.40.1.2 | – | already on Quarkus 3.40.1.2 (target 3.40), nothing to migrate |" "service on the target line is not migrated"
assert_out "| svc-401 | 4.0.1 | – | already on Quarkus 4.0.1 (target 3.40), nothing to migrate |" "newer service is not migrated"
assert_out "| svc-bad | abc | – | skipped: the Quarkus version abc can not be read |" "unreadable version is skipped"
assert_out "step 3.40 apply=false allow-dirty svc-320@3.20.6.2 svc-old@3.6.9" "3.40 migration gets the older services only"
assert_not_out "step 4." "no 4.x migration for target 3.40"

# major 4: the newest 4.x line, chained dry run on copies
launch 4 "$WORK_DIR/ws"
assert_out "# Quarkus migration to 4.10" "major 4: the newest 4.x line, numeric order"
assert_out "| svc-320 | 3.20.6.2 | 3.20.6.2 → 3.40 → 4.0 → 4.1 → 4.10 | migrate |" "chain from 3.20"
assert_out "| svc-340 | 3.40.1.2 | 3.40.1.2 → 4.0 → 4.1 → 4.10 | migrate |" "chain from 3.40"
assert_out "| svc-401 | 4.0.1 | 4.0.1 → 4.1 → 4.10 | migrate |" "chain from 4.0"
assert_out "step 4.0 apply=false allow-dirty svc-320@3.40.0 svc-340@3.40.1.2" "dry run: a later step sees the earlier step on a copy"
assert_out "step 4.10 apply=false allow-dirty svc-320@4.1.0 svc-340@4.1.0 svc-401@4.1.0" "dry run: the last step sees the whole chain"
if [ "$(version_of svc-320)" = "3.20.6.2" ] && [ "$(version_of svc-401)" = "4.0.1" ]; then pass "dry run writes nothing"; else fail "dry run writes nothing"; fi

# line 4.0
launch 4.0 "$WORK_DIR/ws"
assert_out "| svc-401 | 4.0.1 | – | already on Quarkus 4.0.1 (target 4.0), nothing to migrate |" "line 4.0: a 4.0 service is not migrated"
assert_out "step 4.0 apply=false allow-dirty svc-320@3.40.0 svc-340@3.40.1.2 svc-old@3.40.0" "line 4.0: chain up to 4.0"
assert_not_out "step 4.1" "line 4.0: no later migration"

# exact version
launch 3.40.1.1 "$WORK_DIR/ws"
assert_out "# Quarkus migration to 3.40.1.1" "exact version is the target"
assert_out "step 3.40 apply=false allow-dirty target=3.40.1.1 svc-320@3.20.6.2 svc-old@3.6.9" "exact version passed as --target"
launch 4.0 --target 4.0.0 "$WORK_DIR/ws"
assert_out "step 3.40 apply=false allow-dirty svc-320@3.20.6.2 svc-old@3.6.9" "--target only for the target line"
assert_out "step 4.0 apply=false allow-dirty target=4.0.0" "--target for the target line"

# apply: step by step on the services
launch 4.0 --apply "$WORK_DIR/ws"
assert_out "step 4.0 apply=true allow-dirty svc-320@3.40.0 svc-340@3.40.1.2 svc-old@3.40.0" "apply: the later step sees the written earlier step"
if [ "$(version_of svc-320)" = "4.0.0" ] && [ "$(version_of svc-old)" = "4.0.0" ] && [ "$(version_of svc-401)" = "4.0.1" ]; then
    pass "apply writes the chain, the 4.0 service is untouched"
else
    fail "apply writes the chain, the 4.0 service is untouched"
fi
launch 4.0 --apply "$WORK_DIR/ws"
assert_out "Nothing to migrate." "rerun: nothing to migrate"
assert_not_out "step " "rerun: no migration started"

# uncommitted changes, checked once before the first step
if command -v git > /dev/null; then
    workspace
    git -C "$WORK_DIR/ws/svc-320" init -q
    git -C "$WORK_DIR/ws/svc-320" add -A
    git -C "$WORK_DIR/ws/svc-320" -c user.name=test -c user.email=test@example.com commit -q -m fixture
    echo "# local change" >> "$WORK_DIR/ws/svc-320/gradle.properties"
    launch 4.0 --apply "$WORK_DIR/ws/svc-320"
    assert_out "| svc-320 | 3.20.6.2 | – | skipped: uncommitted changes, commit or stash them first (or use --allow-dirty) |" "dirty service is skipped"
    if [ "$(version_of svc-320)" = "3.20.6.2" ]; then pass "dirty service is not written"; else fail "dirty service is not written"; fi
    launch 4.0 --apply --allow-dirty "$WORK_DIR/ws/svc-320"
    if [ "$(version_of svc-320)" = "4.0.0" ]; then pass "--allow-dirty runs the whole chain"; else fail "--allow-dirty runs the whole chain"; fi
fi

# a failing step stops the later ones
workspace
service "$WORK_DIR/ws" svc-fail 3.20.6.2
launch 4.0 "$WORK_DIR/ws"
rc=$?
if [ "$rc" -eq 3 ] && grep -qF "step 3.40 failed" "$WORK_DIR/out.txt" && ! grep -qF "step 4.0" "$WORK_DIR/out.txt"; then
    pass "failing step stops the chain with its exit code"
else
    fail "failing step stops the chain with its exit code (exit $rc)"
fi

# report file and a directory named like a version
workspace
mkdir -p "$WORK_DIR/cwd/4"
echo "quarkusPluginVersion = 3.20.6.2" > "$WORK_DIR/cwd/4/gradle.properties"
(cd "$WORK_DIR/cwd" && launch 3.40 --report "$WORK_DIR/report.md" ./4)
assert_out "| 4 | 3.20.6.2 | 3.20.6.2 → 3.40 | migrate |" "a directory named like a version as ./<name>"
if grep -qF "# Quarkus migration to 3.40" "$WORK_DIR/report.md" && grep -qF "step 3.40 apply=false" "$WORK_DIR/report.md"; then
    pass "--report writes the summary and the reports of the steps"
else
    fail "--report writes the summary and the reports of the steps"
fi

# rejected
assert_rejected "No migration to Quarkus 5.x available (available: 3.40, 4.0, 4.1, 4.10)." "newer target 5 stops" 5 "$WORK_DIR/ws"
assert_rejected "No migration to Quarkus 3.33 available" "unknown line stops" 3.33 "$WORK_DIR/ws"
assert_rejected "No migration to Quarkus 3.41 available" "exact version of an unknown line stops" 3.41.0 "$WORK_DIR/ws"
assert_rejected "Only one target version can be given: 3.40, 4" "two versions" 3.40 4
assert_rejected "contradicts --target 3.40.1.1" "exact version contradicts --target" 3.40.1.2 --target 3.40.1.1
assert_rejected "--target 3.40.1.1 is not on the target line 4.0" "--target on another line" 4.0 --target 3.40.1.1
assert_rejected "Unknown option: --force" "unknown option" --force

launch --help
rc=$?
if [ "$rc" -eq 2 ] && grep -qF "Available migrations: 3.40, 4.0, 4.1, 4.10" "$WORK_DIR/out.txt" && grep -qF "(default: 3.40;" "$WORK_DIR/out.txt"; then
    pass "--help lists the migrations and the default"
else
    fail "--help lists the migrations and the default (exit $rc)"
fi

"$JAVA" "$JAVA_ENCODING" "$LAUNCHER" > /dev/null 2> "$WORK_DIR/err.txt"
rc=$?
if [ "$rc" -eq 2 ] && grep -qF "quarkus.migration.home is not set" "$WORK_DIR/err.txt"; then pass "missing home property"; else fail "missing home property (exit $rc)"; fi

# end to end: the launcher with the real migrations, called as the build does, a 3.20 service migrated to 4
run_real() { "$JAVA" "$JAVA_ENCODING" "-Dquarkus.migration.home=$MIGRATION_HOME" "$LAUNCHER" "$@"; }
E2E="$WORK_DIR/e2e"
mkdir -p "$E2E"
cp -r "$SCRIPT_DIR/3.40/fixture/service-a" "$SCRIPT_DIR/4.0/fixture/service-new" "$E2E/"
run_real 4 "$E2E" > "$WORK_DIR/out.txt" 2> "$WORK_DIR/err.txt"
assert_out "| service-a | 3.20.6.2 | 3.20.6.2 → 3.40 → 4.0 | migrate |" "end to end: 3.20 service chained to 4.0"
assert_out "| service-a | 3.40.2.1 | 1 |" "end to end: dry run of 4.0 reports on the 3.40 result"
run_real 4 --apply "$E2E" > "$WORK_DIR/out.txt" 2> "$WORK_DIR/err.txt"
if diff -r -x gradle.properties -x .gradle "$SCRIPT_DIR/3.40/expected/service-a" "$E2E/service-a" > /dev/null && grep -qF "quarkusPluginVersion     = 4.0.2.1" "$E2E/service-a/gradle.properties"; then
    pass "end to end: --apply writes 3.40 and 4.0"
else
    fail "end to end: --apply writes 3.40 and 4.0"
fi
run_real "$E2E" > "$WORK_DIR/out.txt" 2> "$WORK_DIR/err.txt"
assert_out "| service-a | 4.0.2.1 | – | already on Quarkus 4.0.2.1 (target 3.40), nothing to migrate |" "end to end: no version on a 4.0 service stops with a message"

echo
if [ "$FAILURES" -eq 0 ]; then
    echo "All $TESTS tests passed."
    exit 0
fi
echo "$FAILURES of $TESTS tests failed."
exit 1
