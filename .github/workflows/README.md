# Sarga IDE workflows

`ci.yml` runs on pushes to `main` and accepts manual runs on `main`. Its Gradle jobs share the pinned setup in the reusable `gradle.yml` workflow. The jobs run in this order.

1. `check-commit` validates the landed head commit on `main`. Commitlint loads the locked configuration from `commitlint/`. The `release-version` step records the planned version or deferral in the job summary.
2. `compile` validates the wrapper and compiles the Kotlin production and test sources.
3. `tests` runs the unit and integration suites in parallel. The combined coverage job checks their JUnit and JaCoCo results against SHA-256 inventories of the same compiled production classes. It requires at least 90% in each applicable JaCoCo metric for every owned JVM module, covering lines, branches, instructions, complexity, methods, and classes.
4. `quality` validates the workflows with actionlint, rejects ktlint and Detekt regressions, checks source ownership with Konsist, and verifies compiled dependencies with ArchUnit. It retains the raw analyzer output and the findings for each gate.
5. `security` runs the secrets, static analysis, dependency and supply-chain jobs in parallel. Each job retains its evidence. The resolved inputs use Gradle lockfiles, strict artifact verification and the pinned npm and Python inputs.
6. `build` uploads the Gradle JARs, VS Code extension, and IntelliJ plugin for the checked revision. It records both archive checksums, the catalogue digest, and the planned version. Its final step dispatches a separate release workflow when the version decision is still valid for the current `main`.

`release.yml` accepts automatic dispatch from CI. Preflight waits for the recorded CI attempt, checks its successful conclusion for the exact revision and recalculates the version before any release work. The `update-catalogue` job uses the private stable Sarga distribution in GHCR, or the approved bootstrap SHA before a stable release is available. It checks out Sarga separately, generates both dialects, and validates the bundle before recording catalogue updates on the checked `main` base. A catalogue-only release ends here if the canonical bundle matches the published one. The release `build` job reuses the successful CI attempt's packages when their receipt matches the release commit, version, catalogue and digests. It packages the recorded catalogue commit when refresh changed `main`. The release `verify` jobs require a successful CI attempt for the archived revision, verify both editor archives and inventory their actual runtime dependencies. They install the VSIX in an isolated extension host and run IntelliJ Plugin Verifier and load the recorded plugin archive in the platform test sandbox. The VS Code test command starts its own Xvfb display on Linux and needs Xvfb, xauth, and the editor runtime libraries. IntelliJ platform and packaged-server tests run with headless AWT. The `publish` job stages the verified archives, release manifest and checksums under one immutable Actions artifact per release run. The `tag` job binds that stage to the exact verified commit. The `release` job uploads to a GitHub Release draft, checks the remote asset digests, and publishes it. A retry in the same workflow run reuses the saved stage and matching uploads.

The release job reads Sarga code and package metadata through the `SARGA_READ_TOKEN` Actions secret. On the current personal account it needs repository read access and `read:packages` for the private distribution. The plugin's workflow token records catalogues in the plugin repository.

Workflow orchestration lives in YAML. The Python entry point owns argument parsing, and the packages own commit checks, Gradle execution, tool verification and release inputs.

## Runner selection

The commit check uses GitHub-hosted Ubuntu. After the commit check on `main`, CI uses `Linux Docker (auto)` by default. A manual CI run on `main` can select Kutumba or the Mac explicitly. The automatic route matches any running controller with a `sarga-ide-plugin` pool. Each host keeps its existing shared fleet limits.

Run a bootstrap build locally from the repository root with JDK 21.

```sh
export PYTHONPATH=.github/workflows
python3 -m sarga_ci verify-wrapper
python3 -m sarga_ci gradle compile
python3 -m sarga_ci gradle unit
python3 -m sarga_ci gradle integration
python3 -m sarga_ci gradle build
```

## Private editor candidate

An explicitly authorized landed `Release: release-candidate` footer selects the
plugin’s next candidate and dispatches `candidate.yml` after the ordinary CI
gates. The job starts from the exact successful attempt and records its UTC
start. It uses a verified stable Sarga distribution or the Sarga candidate pinned
by `Sarga-SDK-Digest: sha256:<digest>`, generates the matching catalogue in the
job workspace, and qualifies both editor archives. VS Code uses the numeric
core in its manifest. IntelliJ, both filenames, and the receipt carry the full
candidate version. Qualification runs on macOS ARM64 and installs the VSIX via
the VS Code CLI. IntelliJ uses Plugin Verifier and the headless platform fixture.

Both archives require the same approved signed Presentation input from the
private `ghcr.io/auroradreamiverse/sarga-presentation` package. Set
`SARGA_PRESENTATION_BUNDLE_DIGEST` to its immutable OCI manifest digest and
`SARGA_PRESENTATION_PUBLISHER_FINGERPRINT` to the approved primary fingerprint.
The artifact type is `application/vnd.aurora.sarga.presentation.bundle.v1`.
Its single gzip tar layer contains the signed bundle files directly, including
the publisher public key. The candidate token needs read access to that package.
Gradle verifies the bundle before inserting it into either archive and builds a
pinned macOS ARM64 Java runtime for the VSIX. The candidate receipt records the
bundle digest, version, manifest checksum and fingerprint.

The public plugin repository requires a pre-provisioned private
`ghcr.io/auroradreamiverse/sarga-ide-plugin-candidates` package and its scoped
`SARGA_IDE_CANDIDATE_TOKEN`. The workflow returns an immutable OCI digest to
testers who have package read access. Verify `candidate.json`, the SDK and
catalogue pins, and both archive SHA-256 values. A retry recovers the recorded
stage and verifies its original CI evidence. The job ends after private staging.
