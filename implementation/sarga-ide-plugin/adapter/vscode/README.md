# Sarga for VS Code

Open a Sarga workspace with a JDK 21 available or use the macOS ARM64 package with its bundled Java runtime. The extension selects the Kotlin or Java syntax for each project from its Sarga settings. SDK capabilities determine which live editor and runtime actions are available.

## Signed Presentation in the macOS ARM64 VSIX

The platform VSIX includes a signed standalone Presentation bundle and a compatible
macOS ARM64 Java runtime. Package the approved local bundle with the existing
`packageVsix` task from the Gradle implementation directory.

```sh
./gradlew :sarga-ide-plugin:adapter.vscode:packageVsix \
  -PsargaPresentationBundleDirectory=/absolute/path/to/signed-bundle \
  -PsargaPresentationPublisherKey=/absolute/path/to/approved-publisher.asc \
  -PsargaPresentationPublisherFingerprint=APPROVED_FINGERPRINT \
  -PsargaPresentationJavaHome=/absolute/path/to/macos-arm64-java
```

Authorize the public key and fingerprint independently of the payload input.
Packaging verifies the detached signature and complete inventory, then places the
trust record alongside the runtime. An internal publisher key is suitable for the
internal VSIX built for that publisher.
The Java image must include `jdk.httpserver` for the local viewer and the modules
used by the packaged language and debug servers.

On activation in a trusted local workspace with `src/main/storyboards/`, the
extension verifies the exact release and provisions it in the current user's
Presentation store. With no project lock and no current installation, it selects
the bundled release. A lock selects only its exact version and signed manifest
digest. The existing storyboard host opens the gallery after provisioning.

For the local delivery check, compile the adapter and run
`node out/test/runPresentationVsix.js <vsix> <VS Code executable> <LotusRing Kotlin directory> <new evidence directory>`
with network access limited to loopback. The check installs the archive in an
isolated profile and uses a separate empty Presentation store.
