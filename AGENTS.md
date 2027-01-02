# piji: Development Rules

piji is a library-first agent toolkit in Java, modeled on Pi (https://pi.dev). The design lives in `SPEC.md`,
a local design document kept out of this repository. The reference implementation is Pi's source
(https://github.com/earendil-works/pi); keep a local clone next to this repository and, when in doubt about a
behavior, check how Pi does it there.

1. **Few dependencies.** Only the dependencies in `gradle/libs.versions.toml` (SPEC section 2) are allowed.
   Adding one needs a written reason in the PR description.
2. **No Spring, no Lombok, no DI framework.** Lower modules never depend on higher ones:
   `piji-ai <- piji-agent <- piji-session <- piji-coding-agent <- piji-cli` (and `piji-evals`, a sibling of `piji-cli`).
3. **Data types are records and sealed interfaces.** Branch with pattern-matching `switch`, not visitors.
4. **Null contract:** every package has JSpecify `@NullMarked` in `package-info.java`; nullable spots are
   marked `@Nullable` explicitly.
5. **No reflection.** The only exception is Jackson (de)serializing records, which is covered by GraalVM
   reachability metadata. Registries are explicit lists, never classpath scanning. The one other exception is
   `ServiceLoader` over extension jars the user installed (JVM distribution only).
6. **Every public API has Javadoc.** The build enforces it (`-Xdoclint:all/protected` with `-Werror`).
   Types in `internal` packages are not exported (JPMS `module-info.java`).
7. **Run `./gradlew check` before finishing any task.** After changing `piji-ai` or `piji-cli`, also run
   `./gradlew :piji-cli:nativeCompile` and `scripts/native-smoke.sh`.
8. **Tests never call real LLMs by default.** Tests that need a real API are enabled with
   `PIJI_LIVE_TESTS=1`.
9. **Work milestone by milestone** (SPEC section 11). Do not start the next milestone's features before the
   current one's acceptance criteria are all met. Evals may start any time after M2.
10. **English only** in code comments, Javadoc, log and error messages, README, `docs/`, and this file.
    Text the model sees (system prompts, tool descriptions, tool error messages) is English too.
    `SPEC.md` is the only exception and may stay in Chinese.

## Build

- Java 21 (`--release 21`) via Gradle toolchains; Gradle itself may run on a newer JDK.
- Gradle Kotlin DSL, version catalog in `gradle/libs.versions.toml`, convention plugins in `build-logic/`:
  - `piji.java-conventions`: toolchain, `-Xlint:all -Werror`, JUnit 6 + AssertJ.
  - `piji.java-library`: the above plus required Javadoc; `check` also runs `javadoc`.
- Native builds need a GraalVM JDK 21 installation (detected through toolchains).
