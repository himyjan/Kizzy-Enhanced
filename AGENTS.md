# Agent Guidelines for Kizzy-Enhanced

- Build & test via Gradle in Fish: \`./gradlew :data:testGithubDebugUnitTest --tests "com.himyjan.kizzy.data.get_current_data.media.MetadataResolverTest"\`
- Keep changes isolated to relevant modules and avoid editing generated build/report files.
- Use offline \`MockEngine\`, explicit null stubs for unset \`MediaMetadata\` keys, \`runBlocking\` for \`CancellationException\` assertions, and \`unmockkAll()\` + client cleanup in \`@After\`.
