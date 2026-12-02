# Sarga IDE workflows

`ci.yml` runs for pull requests to `main` and pushes to `main`. Its Gradle jobs share the pinned setup in the reusable `gradle.yml` workflow. The jobs run in this order.

1. `check-commit` validates the proposed head commit on a pull request and the landed head commit on `main`. Commitlint loads the locked configuration from `commitlint/`.
2. `compile` validates the wrapper and compiles the Kotlin production and test sources.
3. `tests` runs the unit and integration suites in parallel and retains JUnit and JaCoCo evidence when the suites execute.
4. `quality` validates the workflow definitions with actionlint.
5. `security` runs the Gitleaks history scan and Gradle wrapper validation in parallel.
6. `build` uploads the Gradle JARs for the checked revision.

`release.yml` is a callable preflight for a commit and stable version on `main`. Automatic version calculation and dispatch, catalogue refresh through the Sarga SDK CLI, editor packaging, verification, publishing, tagging and release are pending. CI also needs the combined coverage gate, Kotlin quality checks, SAST and dependency scans.

Workflow orchestration lives in YAML. The Python entry point owns argument parsing, and the packages own commit checks, Gradle execution, tool verification and release inputs.

## Runner selection

Pull-request jobs and the commit check use GitHub-hosted Ubuntu. After the commit check on `main`, CI uses `Linux Docker (auto)` by default. A manual CI run on `main` can select Kutumba or the Mac explicitly. The automatic route matches any running controller with a `sarga-ide-plugin` pool. Each host keeps its existing shared fleet limits.

Run a bootstrap build locally from the repository root with JDK 21.

```sh
export PYTHONPATH=.github/workflows
python3 -m sarga_ci verify-wrapper
python3 -m sarga_ci gradle compile
python3 -m sarga_ci gradle unit
python3 -m sarga_ci gradle integration
python3 -m sarga_ci gradle build
```
