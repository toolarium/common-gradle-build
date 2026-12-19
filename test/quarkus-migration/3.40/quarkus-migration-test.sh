#!/usr/bin/env bash

#########################################################################
#
# quarkus-migration-test.sh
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
# Tests gradle/build-element/quarkus/migration/3.40/QuarkusMigration.java against the fixture
# services in test/quarkus-migration/3.40/fixture:
#
#   - dry run: reports the changes, writes nothing
#   - apply:   the result equals test/quarkus-migration/3.40/expected
#              (charset, CRLF line endings and the .gradle cache
#              directory included)
#   - rerun:   a migrated service (3.40 or newer) is skipped
#   - rules:   applied to a service already migrated by hand only
#              the version changes (idempotent)
#   - report:  the expected manual actions and checks are reported
#   - warning: a service older than 3.20 is migrated with a warning
#   - skip:    a service with uncommitted git changes is skipped
#
# Usage: test/quarkus-migration/3.40/quarkus-migration-test.sh
#
#########################################################################


set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../../.." && pwd)"
TOOL="$ROOT_DIR/gradle/build-element/quarkus/migration/3.40/QuarkusMigration.java"
FIXTURE="$SCRIPT_DIR/fixture"
EXPECTED="$SCRIPT_DIR/expected"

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

assert_contains() {
    if grep -qF -- "$2" "$1"; then pass "$3"; else fail "$3 (missing: $2)"; fi
}

migrate() {
    "$JAVA" "$JAVA_ENCODING" "$TOOL" "$@" > "$WORK_DIR/report.md" 2>&1
}

# the .gradle cache directory is git-ignored, it is created for the test: it ends with .gradle and must be skipped
copy_fixture() {
    rm -rf "$WORK_DIR/services"
    cp -r "$FIXTURE" "$WORK_DIR/services"
    mkdir -p "$WORK_DIR/services/service-a/.gradle/8.13"
}

echo "quarkus-migration-test 3.40"

# dry run
copy_fixture
if migrate "$WORK_DIR/services"; then pass "dry run exits with 0"; else fail "dry run exits with 0"; fi
if diff -r -x .gradle "$FIXTURE" "$WORK_DIR/services" > /dev/null; then pass "dry run writes nothing"; else fail "dry run writes nothing"; fi
assert_contains "$WORK_DIR/report.md" "Mode: **dry run**" "dry run is reported"
assert_contains "$WORK_DIR/report.md" "| service-a | 3.20.6.2 | 27 |" "dry run reports the changes"

# apply
copy_fixture
if migrate --apply "$WORK_DIR/services"; then pass "apply exits with 0"; else fail "apply exits with 0"; fi
if diff -r -x .gradle "$EXPECTED" "$WORK_DIR/services"; then pass "apply produces the expected result"; else fail "apply produces the expected result"; fi
[ -d "$WORK_DIR/services/service-a/.gradle/8.13" ] && pass ".gradle directory untouched" || fail ".gradle directory untouched"
cp "$WORK_DIR/report.md" "$WORK_DIR/apply-report.md"

# report content
R="$WORK_DIR/apply-report.md"
assert_contains "$R" "| service-old | 3.6.9 | 1 | 0 | 0 | ok (see warning) |" "service older than 3.20 is migrated"
assert_contains "$R" "Quarkus 3.6.9 is older than 3.20: the rules cover the changes from 3.20 on" "older service gets a warning"
assert_contains "$R" "Meter \`orders\` is registered with different tag keys" "meter tag key conflict"
assert_contains "$R" "OrderRepository.java:42" "meter conflict location"
if grep -qF "Meter \`delivered\`" "$R"; then fail "same tag keys are no conflict"; else pass "same tag keys are no conflict"; fi
assert_contains "$R" "The default pool \`max-size\` rose from 20 to 50" "missing max-size"
assert_contains "$R" "JSON column with a customized REST \`ObjectMapper\`" "JSON column with ObjectMapper customizer"
assert_contains "$R" "\`src/main/java/example/OrderRepository.java:41\` \`session.save(order);\`" "removed Session API"
assert_contains "$R" "Hibernate 7 rejects a query with a join but without \`select\`" "ambiguous HQL join"
assert_contains "$R" "\`src/main/java/example/OrderApi.java:27\` \`@Transactional\`" "interceptor binding on default method"
assert_contains "$R" "adapt the exclude" "lz4 exclude"
assert_contains "$R" "\`System.getProperty(\"quarkus.http.port\");\`" "system property in test"
assert_contains "$R" "minimum PostgreSQL 14" "db-version"
assert_contains "$R" "\`README.md:3\`" "documentation version"
assert_contains "$R" "real database(s): postgresql." "declared database driver"

# security release 3.40.2.1: path-based HTTP security
assert_contains "$R" "Path-based HTTP security (3.40)" "path-based security: ambiguous paths"
assert_contains "$R" "quarkus.http.auth.permission.public.paths = /api/public/*" "path permission"

# rerun on the migrated services
if migrate --apply "$WORK_DIR/services"; then pass "rerun exits with 0"; else fail "rerun exits with 0"; fi
assert_contains "$WORK_DIR/report.md" "| service-a | 3.40.2.1 | 0 | 0 | 0 | skipped: already on Quarkus 3.40.2.1 (3.40 or newer), nothing to migrate |" "rerun skips a migrated service"
if diff -r -x .gradle "$EXPECTED" "$WORK_DIR/services" > /dev/null; then pass "rerun keeps the expected result"; else fail "rerun keeps the expected result"; fi

# idempotent rules: the migrated service set back to a version between 3.20 and 3.40 changes only the version
sed -i 's/^quarkusPluginVersion     = 3.40.2.1/quarkusPluginVersion     = 3.33.4.2/' "$WORK_DIR/services/service-a/gradle.properties"
if migrate --apply "$WORK_DIR/services/service-a"; then pass "migrated service on 3.33 exits with 0"; else fail "migrated service on 3.33 exits with 0"; fi
assert_contains "$WORK_DIR/report.md" "| service-a | 3.33.4.2 | 1 |" "rules change nothing but the version (idempotent)"
assert_contains "$WORK_DIR/report.md" "Quarkus 3.33.4.2 is newer than 3.20: parts migrated already are left as they are" "newer than the source line is noted"
if diff -r -x .gradle "$EXPECTED" "$WORK_DIR/services" > /dev/null; then pass "idempotent run keeps the expected result"; else fail "idempotent run keeps the expected result"; fi

# uncommitted git changes
if command -v git > /dev/null; then
    copy_fixture
    git -C "$WORK_DIR/services/service-a" init -q
    git -C "$WORK_DIR/services/service-a" add -A
    git -C "$WORK_DIR/services/service-a" -c user.name=test -c user.email=test@example.com commit -q -m fixture
    echo "# local change" >> "$WORK_DIR/services/service-a/build.gradle"
    migrate --apply "$WORK_DIR/services/service-a"
    assert_contains "$WORK_DIR/report.md" "skipped: uncommitted changes" "dirty service is skipped"
    if grep -qF "3.20.6.2" "$WORK_DIR/services/service-a/gradle.properties"; then pass "dirty service is not written"; else fail "dirty service is not written"; fi
    migrate --apply --allow-dirty "$WORK_DIR/services/service-a"
    assert_contains "$WORK_DIR/report.md" "| service-a | 3.20.6.2 | 27 |" "--allow-dirty migrates the dirty service"
fi

# usage
"$JAVA" "$JAVA_ENCODING" "$TOOL" --help > "$WORK_DIR/usage.txt" 2>&1
[ $? -eq 2 ] && pass "--help exits with 2" || fail "--help exits with 2"
assert_contains "$WORK_DIR/usage.txt" "Usage: java QuarkusMigration.java" "usage is printed"

echo
if [ "$FAILURES" -eq 0 ]; then
    echo "All $TESTS tests passed."
    exit 0
fi
echo "$FAILURES of $TESTS tests failed."
exit 1
