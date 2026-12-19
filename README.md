# Jarhead

A federated Maven repository: a central metadata/index plane plus publisher-run storage nodes. See [docs/jarhead-architecture.md](docs/jarhead-architecture.md) for the design and phased plan, and [docs/phase-0-options.md](docs/phase-0-options.md) for the options under consideration for Phase 0.

Phase 0 (spec and conformance harness) is in progress: the protocol spec is in [docs/spec/](docs/spec) and the conformance suite in [conformance/](conformance).

## Requirements

- JDK 27 (Gradle's Java toolchain support will fetch one automatically if it is not installed).

## Build

```sh
./gradlew build   # compile and test
./gradlew run     # run the sample main
./gradlew :conformance:test   # conformance suite only (needs network)
```

## Layout

- `app/` – the main module (Kotlin, built with Gradle's Groovy DSL).
- `conformance/` – the conformance suite (real `mvn` and `gradle` against a repository); see its README.
- `docs/spec/` – the written protocol spec.
- `gradle/libs.versions.toml` – version catalog.

## Toolchain notes

- Gradle 9.9.4 (wrapper), which supports running on JDK 27 since 9.8.0.
- Kotlin 2.5.0, which can emit JDK 27 bytecode (class file major version 71), so the toolchain and bytecode target are both 27 with no downgrade.
- CI installs Temurin 27 via `actions/setup-java` and caches Gradle via `gradle/actions/setup-gradle`.

## License

Apache 2.0, see [LICENSE](LICENSE).
