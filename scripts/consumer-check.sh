#!/bin/sh
# Checks that a project outside this build can use the published libraries: copies examples/http-agent into a
# fresh Gradle project that depends only on com.goodspb:piji-agent:<version>, then runs its tests.
#
# Usage: scripts/consumer-check.sh <version> [staging|central]
#   staging  (default) resolves piji from build/staging-deploy, the repository JReleaser uploads; build it first
#            with ./gradlew -Pversion=<version> publishMavenPublicationToStagingRepository
#   central  resolves piji from Maven Central, after a release
set -eu

[ $# -ge 1 ] || { echo "Usage: $0 <version> [staging|central]" >&2; exit 2; }
version=$1
source=${2:-staging}
root=$(cd "$(dirname "$0")/.." && pwd)
staging="$root/build/staging-deploy"

case "$source" in
    staging)
        [ -f "$staging/com/goodspb/piji-agent/$version/piji-agent-$version.pom" ] ||
            { echo "No piji-agent $version in $staging; publish to the staging repository first" >&2; exit 1; }
        repository="maven { url = uri(\"$staging\") }"
        ;;
    central)
        repository=""
        ;;
    *)
        echo "Unknown source '$source': use staging or central" >&2
        exit 2
        ;;
esac

# The test stack comes from this build's version catalog, so the copied tests run as they do here.
catalog() {
    sed -n "s/^$1 = \"\(.*\)\"$/\1/p" "$root/gradle/libs.versions.toml"
}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cp -R "$root/examples/http-agent/src" "$work/src"

cat >"$work/settings.gradle.kts" <<EOF
rootProject.name = "piji-consumer-check"
EOF

cat >"$work/build.gradle.kts" <<EOF
plugins {
    java
}

repositories {
    $repository
    mavenCentral()
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of($(catalog java))
    }
}

dependencies {
    // The only piji dependency: piji-ai and Jackson come with it.
    implementation("com.goodspb:piji-agent:$version")
    // The example's package-info uses @NullMarked; annotations only, as in piji's own build.
    compileOnly("org.jspecify:jspecify:$(catalog jspecify)")

    testImplementation(platform("org.junit:junit-bom:$(catalog junit)"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core:$(catalog assertj)")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
EOF

"$root/gradlew" -p "$work" --quiet test
# A build that ran no tests would pass too, so count them.
tests=$(cat "$work"/build/test-results/test/*.xml 2>/dev/null | sed -n 's/.*<testsuite [^>]*tests="\([0-9]*\)".*/\1/p' |
    awk '{ sum += $1 } END { print sum + 0 }')
[ "$tests" -gt 0 ] || { echo "No tests ran in the consumer project" >&2; exit 1; }
echo "consumer check passed: $tests tests with com.goodspb:piji-agent:$version from $source"
