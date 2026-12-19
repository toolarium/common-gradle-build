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
# Tests gradle/build-element/quarkus/migration/4.0/QuarkusMigration.java against the fixture
# services in test/quarkus-migration/4.0/fixture:
#
#   - dry run: reports the changes, writes nothing
#   - apply:   the result equals test/quarkus-migration/4.0/expected
#              (charset, CRLF line endings and the .gradle cache
#              directory included)
#   - rerun:   a migrated service (4.0 or newer) is skipped
#   - rules:   applied to a service already migrated by hand only
#              the version changes (idempotent)
#   - report:  the expected manual actions and checks are reported
#   - warning: a service older than 3.40 is migrated with a warning
#   - skip:    a service on 4.0 and a service with uncommitted git
#              changes are skipped
#
# Usage: test/quarkus-migration/4.0/quarkus-migration-test.sh
#
#########################################################################


set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../../.." && pwd)"
TOOL="$ROOT_DIR/gradle/build-element/quarkus/migration/4.0/QuarkusMigration.java"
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
    mkdir -p "$WORK_DIR/services/service-b/.gradle/9.7"
}

echo "quarkus-migration-test 4.0"

# dry run
copy_fixture
if migrate "$WORK_DIR/services"; then pass "dry run exits with 0"; else fail "dry run exits with 0"; fi
if diff -r -x .gradle "$FIXTURE" "$WORK_DIR/services" > /dev/null; then pass "dry run writes nothing"; else fail "dry run writes nothing"; fi
assert_contains "$WORK_DIR/report.md" "# Quarkus migration 3.40.x → 4.0.2.1" "dry run names the target version"
assert_contains "$WORK_DIR/report.md" "Mode: **dry run**" "dry run is reported"
assert_contains "$WORK_DIR/report.md" "| service-b | 3.40.1.2 | 28 | 27 | 21 | manual action required |" "dry run reports the changes"

# apply
copy_fixture
if migrate --apply "$WORK_DIR/services"; then pass "apply exits with 0"; else fail "apply exits with 0"; fi
if diff -r -x .gradle "$EXPECTED" "$WORK_DIR/services"; then pass "apply produces the expected result"; else fail "apply produces the expected result"; fi
[ -d "$WORK_DIR/services/service-b/.gradle/9.7" ] && pass ".gradle directory untouched" || fail ".gradle directory untouched"
cp "$WORK_DIR/report.md" "$WORK_DIR/apply-report.md"

# report content
R="$WORK_DIR/apply-report.md"
assert_contains "$R" "| service-new | 4.0.1 | 0 | 0 | 0 | skipped: already on Quarkus 4.0.1 (4.0 or newer), nothing to migrate |" "service on 4.0 is skipped"
assert_contains "$R" "| service-old | 3.20.6.2 | 2 | 0 | 0 | ok (see warning) |" "service older than 3.40 is migrated"
assert_contains "$R" "Quarkus 3.20.6.2 is older than 3.40: the rules cover the changes from 3.40 on" "older service gets a warning"
assert_contains "$R" "\`gradle.properties:3\` \`sourceCompatibility      = 17\`" "java version older than 21"
assert_contains "$R" "\`build.gradle:15\` \`implementation \"com.fasterxml.jackson.datatype:jackson-datatype-jsr310\"\`" "jsr310 module merged into databind"
assert_contains "$R" "\`src/main/java/example/JacksonConfig.java:29\` \`public class JacksonConfig implements ObjectMapperCustomizer {\`" "ObjectMapperCustomizer removed"
assert_contains "$R" "\`src/main/java/example/OrderJson.java:33\` \`mapper.registerModule(new JavaTimeModule());\`" "immutable ObjectMapper"
assert_contains "$R" "\`src/main/java/example/OrderService.java:44\` \`session.lock(order, LockOptions.UPGRADE);\`" "LockOptions removed"
assert_contains "$R" "\`src/main/java/example/OrderService.java:42\` \`@Blocking\`" "@Blocking on a guarded method"
if grep -qF "OrderService.java:48" "$R"; then fail "@Blocking on an unguarded method is fine"; else pass "@Blocking on an unguarded method is fine"; fi
assert_contains "$R" "\`src/main/resources/application.properties:1\` \`quarkus.package.type = uber-jar\`" "quarkus.package.type removed"
assert_contains "$R" "\`src/main/resources/application.properties:21\` \`quarkus.grpc.server.port = 9000\`" "gRPC server port removed"
assert_contains "$R" "\`src/main/resources/application.properties:22\` \`quarkus.grpc.server.use-separate-server = true\`" "separate gRPC server removed"
assert_contains "$R" "\`build.gradle:18\` \`implementation \"io.quarkus:quarkus-grpc\"\`" "gRPC on the HTTP server"
assert_contains "$R" "\`build.gradle:19\` \`implementation \"io.quarkus:quarkus-avro\"\`" "Avro trusted classes"
assert_contains "$R" "\`src/main/resources/application.properties:13\` \`quarkus.rest-client.proxy-address = proxy:8080\`" "REST client proxy removed"
assert_contains "$R" "\`src/main/resources/application.properties:23\` \`quarkus.oidc.proxy.host = proxy\`" "OIDC proxy removed"
assert_contains "$R" "\`src/main/resources/application.properties:24\` \`quarkus.rest-client.\"orders\".proxy-address = proxy:8080\`" "named REST client proxy removed"
assert_contains "$R" "\`src/main/resources/application.properties:25\` \`orders/mp-rest/proxyAddress = proxy:8080\`" "MicroProfile REST client proxy removed"
assert_contains "$R" "\`src/main/resources/application.properties:26\` \`quarkus.redis.tcp.proxy-options.host = proxy\`" "Redis proxy removed"
assert_contains "$R" "\`src/main/resources/application.properties:27\` \`quarkus.smallrye-graphql-client.catalog.proxy-host = proxy\`" "GraphQL client proxy removed"
assert_contains "$R" "upgrade it or set \`quarkus.datasource.db-version\` to the real version" "database minimum versions"
assert_contains "$R" "\`build.gradle:17\` \`implementation \"com.example.platform:example-client:\${exampleClientVersion}\"\`" "organization library of the projectGroupId"
assert_contains "$R" "Organization library (projectGroupId \`com.example\`)" "organization library names the projectGroupId"
if grep -qF "other-client" "$R"; then fail "a group with the same prefix is no organization library"; else pass "a group with the same prefix is no organization library"; fi
# rules of the newest releases (migration guide 4.0, security release 4.0.2.1)
assert_contains "$R" "+ \`runtimeOnly \"io.netty:netty-transport-native-io_uring:0.0.26.Final:linux-x86_64\"\`" "io_uring artifact rewritten"
assert_contains "$R" "Path-based HTTP security (4.0)" "path-based security: ambiguous paths"
assert_contains "$R" "\`build.gradle:20\` \`implementation \"io.quarkus:quarkus-keycloak-authorization\"\`" "keycloak policy enforcer"
assert_contains "$R" "\`src/main/resources/application.properties:33\` \`quarkus.http.auth.permission.public.paths = /api/public/*\`" "path permission"
assert_contains "$R" "\`src/main/resources/application.properties:28\` \`quarkus.vertx.prefer-native-transport = true\`" "native transport property removed"
assert_contains "$R" "\`src/main/resources/application.properties:29\` \`quarkus.vertx.resolver.cache-max-time-to-live = 30\`" "DNS cache TTL is a duration"
assert_contains "$R" "\`src/main/resources/application.properties:30\` \`quarkus.vertx.resolver.host-refresh-period = 500\`" "DNS host refresh period is a duration"
assert_contains "$R" "\`src/main/resources/application.properties:31\` \`quarkus.http.compressors = gzip,br\`" "Brotli is opt-in"
assert_contains "$R" "\`src/main/resources/application.properties:32\` \`app.hosts = \${HOST_A}\\,\${HOST_B}\`" "escaped comma with an expression"
assert_contains "$R" "\`src/main/java/example/InfrastructureConfig.java:23\` \`import io.fabric8.kubernetes.client.KubernetesClientObjectMapperCustomizer;\`" "Kubernetes Client customizer"
assert_contains "$R" "\`src/main/java/example/InfrastructureConfig.java:24\` \`import io.quarkus.redis.client.RedisHostsProvider;\`" "RedisHostsProvider"
assert_contains "$R" "\`src/main/java/example/InfrastructureConfig.java:25\` \`import org.yaml.snakeyaml.Yaml;\`" "SnakeYAML not transitive"
assert_contains "$R" "\`src/test/java/example/OrderDatabaseTest.java:23\` \`import io.quarkus.test.h2.H2DatabaseTestResource;\`" "H2DatabaseTestResource deprecated"
assert_contains "$R" "Quarkus 4 needs Gradle 9.6 or newer" "Gradle minimum"
assert_contains "$R" "Jackson 3 defaults (4.0)" "Jackson 3 defaults"
assert_contains "$R" "\`;\` is no longer a query parameter delimiter" "semicolon query delimiter"
assert_contains "$R" "\`README.md:3\` \`Built with Quarkus 3.40.1.2.\`" "documentation version"
assert_contains "$R" "real database(s): postgresql." "declared database driver"
if grep -qF "com.fasterxml.jackson.annotation" "$EXPECTED/service-b/src/main/java/example/OrderJson.java"; then pass "jackson annotations package kept"; else fail "jackson annotations package kept"; fi

# rerun on the migrated services
if migrate --apply "$WORK_DIR/services"; then pass "rerun exits with 0"; else fail "rerun exits with 0"; fi
assert_contains "$WORK_DIR/report.md" "| service-b | 4.0.2.1 | 0 | 0 | 0 | skipped: already on Quarkus 4.0.2.1 (4.0 or newer), nothing to migrate |" "rerun skips a migrated service"
if diff -r -x .gradle "$EXPECTED" "$WORK_DIR/services" > /dev/null; then pass "rerun keeps the expected result"; else fail "rerun keeps the expected result"; fi

# idempotent rules: the migrated service set back to 3.40 changes only the version
sed -i 's/^quarkusPluginVersion     = 4.0.2.1/quarkusPluginVersion     = 3.40.1.2/' "$WORK_DIR/services/service-b/gradle.properties"
if migrate --apply "$WORK_DIR/services/service-b"; then pass "migrated service on 3.40 exits with 0"; else fail "migrated service on 3.40 exits with 0"; fi
assert_contains "$WORK_DIR/report.md" "| service-b | 3.40.1.2 | 1 |" "rules change nothing but the version (idempotent)"
if diff -r -x .gradle "$EXPECTED" "$WORK_DIR/services" > /dev/null; then pass "idempotent run keeps the expected result"; else fail "idempotent run keeps the expected result"; fi

# uncommitted git changes
if command -v git > /dev/null; then
    copy_fixture
    git -C "$WORK_DIR/services/service-b" init -q
    git -C "$WORK_DIR/services/service-b" add -A
    git -C "$WORK_DIR/services/service-b" -c user.name=test -c user.email=test@example.com commit -q -m fixture
    echo "# local change" >> "$WORK_DIR/services/service-b/build.gradle"
    migrate --apply "$WORK_DIR/services/service-b"
    assert_contains "$WORK_DIR/report.md" "skipped: uncommitted changes" "dirty service is skipped"
    if grep -qF "3.40.1.2" "$WORK_DIR/services/service-b/gradle.properties"; then pass "dirty service is not written"; else fail "dirty service is not written"; fi
fi

# organization libraries: a service without projectGroupId reports none, a name prefix is no group
copy_fixture
sed -i '/^projectGroupId/d' "$WORK_DIR/services/service-b/gradle.properties"
"$JAVA" "$JAVA_ENCODING" "$TOOL" "$WORK_DIR/services/service-b" > "$WORK_DIR/no-group.md" 2>&1
if grep -qF "Organization library" "$WORK_DIR/no-group.md"; then fail "no projectGroupId, no check"; else pass "no projectGroupId, no check"; fi
echo 'projectGroupId = com.exam' >> "$WORK_DIR/services/service-b/gradle.properties"
"$JAVA" "$JAVA_ENCODING" "$TOOL" "$WORK_DIR/services/service-b" > "$WORK_DIR/prefix.md" 2>&1
if grep -qF "Organization library" "$WORK_DIR/prefix.md"; then fail "a name prefix is no group"; else pass "a name prefix is no group"; fi

# usage
"$JAVA" "$JAVA_ENCODING" "$TOOL" --help > "$WORK_DIR/usage.txt" 2>&1
[ $? -eq 2 ] && pass "--help exits with 2" || fail "--help exits with 2"
assert_contains "$WORK_DIR/usage.txt" "Migrates Quarkus services older than 4.0 to 4.0.2.1" "usage is printed"

echo
if [ "$FAILURES" -eq 0 ]; then
    echo "All $TESTS tests passed."
    exit 0
fi
echo "$FAILURES of $TESTS tests failed."
exit 1
