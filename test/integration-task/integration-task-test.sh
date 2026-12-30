#!/usr/bin/env bash

#########################################################################
#
# integration-task-test.sh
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
# Tests the task integration (gradle/build-element/java/integration.gradle)
# with scratch java-library projects, which apply the local files:
#
#   - no folder:  the task does not exist, cb integration creates the folder
#   - build:      compiles the integration tests, does not run them
#   - task:       runs only the integration tests, common coverage report
#   - CB_INTEGRATION_ENABLED: true runs them in the build, false never
#   - failure:    a failing integration test fails the build
#   - own task:   a project's own task integrationTest keeps working
#   - sonar, vulnerability scanner and eclipse know the integration tests
#
# Needs Gradle (GRADLE, else gradle on the PATH), Java 17+ (JAVA_HOME) and
# access to Maven Central. No container engine required.
#
# Usage: test/integration-task/integration-task-test.sh
#
#########################################################################


set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# native path for Gradle (Git Bash on Windows: C:/...)
ROOT_DIR_NATIVE="$(cd "$SCRIPT_DIR/../.." && (pwd -W 2>/dev/null || pwd))"

GRADLE_CMD="${GRADLE:-gradle}"
if ! command -v "$GRADLE_CMD" >/dev/null 2>&1; then
    echo "Gradle not found: set GRADLE to the gradle executable or put gradle on the PATH."
    exit 2
fi

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
WORK_DIR_NATIVE="$(cd "$WORK_DIR" && (pwd -W 2>/dev/null || pwd))"

export COMMON_GRADLE_BUILD_URL="file:/${ROOT_DIR_NATIVE#/}/gradle"
export COMMON_GRADLE_BUILD_HOME="$WORK_DIR_NATIVE/home"
export CB_DISABLE_GIT_CLEANUP=true
unset CB_INTEGRATION_ENABLED
mkdir -p "$WORK_DIR/home"

pass() { echo "  ok    $1"; }
fail() { echo "  FAIL  $1"; }

# check <label> <command...>: ok if the command succeeds
check() {
    label="$1"
    shift
    if "$@"; then
        pass "$label"
    else
        fail "$label"
    fi
}

# check_not <label> <command...>: ok if the command fails
check_not() {
    label="$1"
    shift
    if "$@"; then
        fail "$label"
    else
        pass "$label"
    fi
}

# java_file <dir> <class> <content>
java_file() {
    mkdir -p "$1/com/acme"
    {
        printf '/*\n * %s.java\n *\n * Copyright by %s, all rights reserved.\n * MIT License: https://mit-license.org\n */\npackage com.acme;\n\n' "$2" "$PROJECT"
        printf '%s\n' "$3"
    } > "$1/com/acme/$2.java"
}

# test_class <dir> <class> <expected> <method>: a test which compares a method of Main
test_class() {
    java_file "$1" "$2" "import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;


/**
 * Test.
 */
public class $2 {

    /**
     * Test
     */
    @Test
    public void value() {
        assertEquals($3, new Main().$4());
    }
}"
}

# create_project <name>: a library with one unit test; Main.externalValue is only covered by the integration test
create_project() {
    PROJECT="$1" # checkstyle expects the project name in the file header
    dir="$WORK_DIR/$1"
    mkdir -p "$dir"
    echo "rootProject.name = '$1'" > "$dir/settings.gradle"
    printf 'projectType = java-library\nprojectRootPackageName = com.acme\nprojectGroupId = com.acme\nprojectComponentId = %s\nprojectDescription = Test project\norg.gradle.jvmargs = -Xmx1g\n' "$1" > "$dir/gradle.properties"
    echo "apply from: '$COMMON_GRADLE_BUILD_URL/common.gradle'" > "$dir/build.gradle"
    java_file "$dir/src/main/java" Main "
/**
 * Main.
 */
public class Main {

    /**
     * Used by the unit test
     *
     * @return the value
     */
    public int unitValue() {
        return 1;
    }


    /**
     * Used by the integration test
     *
     * @return the value
     */
    public int externalValue() {
        return 2;
    }
}"
    test_class "$dir/src/test/java" UnitTest 1 unitValue
}

# run_gradle <name> <log> [tasks and options]: returns the exit code of Gradle
run_gradle() {
    dir="$WORK_DIR/$1"
    log="$WORK_DIR/$1-$2.log"
    shift 2
    (cd "$dir" && "$GRADLE_CMD" --console=plain "$@" > "$log" 2>&1)
}

# task_run <log>  <task>: the task was executed (not skipped or up to date)
task_run() { grep -qE "^> Task :$2( FAILED)?[[:space:]]*\$" "$WORK_DIR/$1.log"; }
in_log() { grep -qF -- "$2" "$WORK_DIR/$1.log"; }
has_results() { ls "$WORK_DIR/$1/build/reports/$2/"*.xml >/dev/null 2>&1; }

# covered <name>: Main.externalValue is covered in the coverage report
covered() {
    tr '>' '\n' < "$(coverage_report "$1")" \
        | awk '/<method name="externalValue"/ { i = 1 } i && /type="METHOD"/ { ok = ($0 ~ /covered="1"/); exit } END { exit ok ? 0 : 1 }'
}
coverage_report() { echo "$WORK_DIR/$1/build/reports/testcoverage/jacocoTestReport.xml"; }

# runs_after <log> <task> <other>: the first task comes after the other one in a dry run
runs_after() {
    awk -v a=":$2" -v b=":$3" '$1 == a { x = NR } $1 == b { y = NR } END { exit (x && y && x > y) ? 0 : 1 }' "$WORK_DIR/$1.log"
}

show_log() { echo "        gradle output (last 15 lines) of $1:"; tail -n 15 "$WORK_DIR/$1.log" | sed 's/^/        /'; }

# project without src/integration/java
suite_no_folder() {
    echo "project without integration tests"
    create_project nofolder
    check "projectValidation is green" run_gradle nofolder init projectValidation
    check "the eclipse file is created" test -f "$WORK_DIR/nofolder/.classpath"
    check_not "eclipse has no integration tests" grep -q integration "$WORK_DIR/nofolder/.classpath"
    check "the list of tasks is green" run_gradle nofolder tasks tasks --all
    check_not "the task integration does not exist" grep -qE '^integration( |$)' "$WORK_DIR/nofolder-tasks.log"
    check_not "the folder is not created" test -d "$WORK_DIR/nofolder/src/integration"

    check "integration without the folder is green" run_gradle nofolder create integration
    check "integration creates the folder" test -d "$WORK_DIR/nofolder/src/integration/java"
}

# project with its own task integrationTest
suite_own_task() {
    echo "project with its own task integrationTest"
    create_project own
    echo "tasks.register('integrationTest') { doLast { println 'OWN TASK' } }" >> "$WORK_DIR/own/build.gradle"
    check "integrationTest is green" run_gradle own own integrationTest
    check "the own task was run" in_log own-own "OWN TASK"
    check "the build prints a hint" in_log own-own "The project has its own task"
}

# project with integration tests: the normal order of the commands
suite_folder() {
    echo "project with integration tests"
    create_project folder
    test_class "$WORK_DIR/folder/src/integration/java" ExternalTest 2 externalValue

    run_gradle folder init projectValidation # the first build creates the project files
    if ! run_gradle folder build; then
        fail "build is green"
        show_log folder-build
        return
    fi
    pass "build is green"
    check "build compiles the integration tests" task_run folder-build compileIntegrationJava
    check "build runs checkstyle on the integration tests" task_run folder-build checkstyleIntegration
    check_not "build does not run the integration tests" has_results folder junit-integration
    check "the build creates the coverage report" test -f "$(coverage_report folder)"
    check_not "coverage without the integration tests" covered folder
    check "eclipse knows the integration tests once" test "$(grep -cE 'path="[^"]*src/integration/java"' "$WORK_DIR/folder/.classpath")" = 1

    check "integration is green" run_gradle folder task integration
    check "integration runs the integration tests" has_results folder junit-integration
    check_not "integration does not run the unit tests" task_run folder-task test
    check_not "integration does not compile again" task_run folder-task compileIntegrationJava
    check "coverage with the integration tests" covered folder

    test_class "$WORK_DIR/folder/src/integration/java" ExternalTest 3 externalValue
    check_not "a failing integration test fails the build" run_gradle folder failing integration
    check "the test itself failed" grep -q '<failure' "$WORK_DIR/folder/build/reports/junit-integration/TEST-com.acme.ExternalTest.xml"
}

# CB_INTEGRATION_ENABLED, sonar and vulnerability scanner
suite_settings() {
    echo "settings"
    create_project settings
    test_class "$WORK_DIR/settings/src/integration/java" ExternalTest 2 externalValue
    cat >> "$WORK_DIR/settings/build.gradle" <<'EOF'
dependencies {
    integrationImplementation 'org.apache.commons:commons-lang3:3.18.0'
}
tasks.register('printSettings') {
    doLast {
        println "BLACKLIST " + collectBlacklistedDependencies()
        println "TOPLEVEL " + findTopLevelDependencies('org.apache.commons:commons-lang3')
        println "SONAR " + tasks.named('sonar').get().properties.get().findAll { it.key in ['sonar.tests', 'sonar.junit.reportPaths'] }
    }
}
EOF
    run_gradle settings init projectValidation
    mkdir -p "$WORK_DIR/home/conf/conf" # commonGradleBuildHome is home/conf, its configuration files are in conf
    echo '[integrationImplementation]org.apache.commons:commons-lang3=3.18.0' > "$WORK_DIR/home/conf/conf/integration-task-blacklist.properties"
    run_gradle settings print printSettings -PsonarEnabled=true -PcommonGradleConfigBlacklistDependenciesName=integration-task-blacklist.properties -x sonar || show_log settings-print
    check "sonar knows the results" grep -qE '^SONAR .*junit-integration' "$WORK_DIR/settings-print.log"
    check "sonar knows the sources" grep -qE '^SONAR .*src.integration.java' "$WORK_DIR/settings-print.log"
    check "the blacklist check covers the dependencies" grep -qE '^BLACKLIST .*commons-lang3' "$WORK_DIR/settings-print.log"
    check "vulnerability scanner knows the dependencies" grep -qE '^TOPLEVEL .*integrationImplementation' "$WORK_DIR/settings-print.log"
    check "dry run with sonar is green" run_gradle settings order projectValidation integration -PsonarEnabled=true --dry-run
    check "sonar runs after the integration tests" runs_after settings-order sonar integration
    check "sonar runs after the coverage report" runs_after settings-order sonar jacocoIntegrationReport

    export CB_INTEGRATION_ENABLED=false
    check "CB_INTEGRATION_ENABLED=false: integration is green" run_gradle settings false integration
    check_not "CB_INTEGRATION_ENABLED=false: does not run the tests" has_results settings junit-integration

    export CB_INTEGRATION_ENABLED=true
    check "CB_INTEGRATION_ENABLED=true: build is green" run_gradle settings true
    check "CB_INTEGRATION_ENABLED=true: runs the unit tests" has_results settings junit
    check "CB_INTEGRATION_ENABLED=true: runs the integration tests" has_results settings junit-integration
}

# run_suite <number> <function>: a suite which stops early is a failure
run_suite() {
    (
        "$2"
        echo done > "$WORK_DIR/$1.done"
    ) > "$WORK_DIR/$1.out" 2>&1
    if [ ! -f "$WORK_DIR/$1.done" ]; then
        fail "$2 stopped early" >> "$WORK_DIR/$1.out"
    fi
}

# the projects are independent of each other: run them at the same time, the first one alone fills the caches
run_suite 1 suite_no_folder
run_suite 2 suite_own_task &
run_suite 3 suite_folder &
run_suite 4 suite_settings &
wait
cat "$WORK_DIR"/[1-4].out

TESTS="$(cat "$WORK_DIR"/[1-4].out | grep -cE '^  (ok|FAIL)  ')"
FAILURES="$(cat "$WORK_DIR"/[1-4].out | grep -c '^  FAIL  ')"
echo ""
echo "$TESTS tests, $FAILURES failures"
if [ "$FAILURES" -ne 0 ] && [ -n "${KEEP_LOGS:-}" ]; then
    cp "$WORK_DIR"/*.log "$KEEP_LOGS"
fi
[ "$FAILURES" -eq 0 ]
