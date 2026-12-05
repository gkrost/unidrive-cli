# CLI extension SPI

An extension declares this module alone as its dependency; it brings the provider and sync types, coroutines and picocli at the versions the CLI runs. The extension implements `CliExtension` and annotates each command class with picocli's `@Command`. It lists the implementation in `META-INF/services/org.krost.unidrive.cli.ext.CliExtension` so the CLI finds it. Keep the extension jar thin: the engine arrives from the CLI at runtime, so do not bundle `:app:core`, `:app:sync` or their dependencies.
