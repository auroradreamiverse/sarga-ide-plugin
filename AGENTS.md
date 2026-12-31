# Sarga IDE plugin repository instructions

## 1. Start with the requirements and design

Locate the requirement, then read the architecture, owning layer, and module design. Use the Gradle settings to map the design's module name to its source directory. Inspect the current code and tests before choosing what to extend. When a requested change alters a documented contract or responsibility, update the corresponding design and implementation together.

| Path | What it contains |
| --- | --- |
| `docs/requirements/sarga-ide-plugin-requirements.adoc` | User-facing requirements for both editors and the supported project workflows |
| [Sarga Design IDE architecture](https://github.com/auroradreamiverse/sarga-design/blob/33dca488a4dcd8be4ab0c47f2860b1fb667d2e0f/ide-plugin-design/docs/architecture/index.adoc) | IDE plugin architecture, layers, module responsibilities, and class designs |
| [Sarga Design catalogue generator](https://github.com/auroradreamiverse/sarga-design/blob/33dca488a4dcd8be4ab0c47f2860b1fb667d2e0f/ide-plugin-design/docs/catalogue-generator/index.adoc) | Catalogue inputs, generation, validation, and bundle format |
| [Sarga Design IDE CI and release](https://github.com/auroradreamiverse/sarga-design/blob/33dca488a4dcd8be4ab0c47f2860b1fb667d2e0f/ide-plugin-design/docs/ci-and-release/index.adoc) | CI and automatic release design, stages, and required evidence |
| `implementation/settings.gradle.kts` | Gradle project registration and the mapping from module IDs to physical folders |
| `implementation/sarga-ide-plugin/` | IDE plugin implementation, grouped by layer and responsibility |
| `implementation/sarga-catalogue-generator/generation/` | Independent catalogue generator implementation |
| `implementation/build-logic/` | Gradle's included build for the shared Kotlin/JVM, JUnit, and JaCoCo conventions |
| `.github/workflows/` | Workflow YAML, pinned CI tool inputs, and the `sarga_ci` Python packages |

In the Vinyasa workspace, the reviewed design is in the sibling checkout `../sarga-design/ide-plugin-design`. [Sarga Design PR #21](https://github.com/auroradreamiverse/sarga-design/pull/21) records the reviewed revision. Use an installed SDK and the exact read-only Sarga checkout selected for generation. Keep implementation changes in the plugin repository.

## 2. Respect module and dependency boundaries

Start with the layer that owns the change. The plugin's design is ordered from shared definitions to editor bindings.

1. **Contract** owns the interfaces and data that cross a module boundary. Place feature-private types in their owning module.
2. **Integration** implements the Gradle and Sarga SDK provider interfaces. Preserve source identities, operation results, output references, and diagnostics when crossing a tool boundary.
3. **Service** implements one feature, such as project scaffolding, completion, run, debugging, assets, pipelines, or storyboards. Bind providers through contract interfaces and keep workflow coordination in the client.
4. **Client** coordinates the services required for an IDE workflow and exposes the calls, results, and events used by the adapters.
5. **Adapter** owns the Kotlin Eclipse LSP4J server, the LSP4J Debug binding, and native editor hosts. Both editors use the same clients and services. VS Code uses `vscode-languageclient` in a thin TypeScript host. IntelliJ uses the IntelliJ Platform LSP API and PSI where the native editor needs it. Render using each editor's active theme and interaction conventions.

In the shared JVM application, supply Integration implementations to services and bind them to clients. Expose client calls through the standard LSP and DAP bindings. Use typed Sarga extensions for workflows beyond those protocols. Clients and services depend on the interfaces they need. Services keep independent ownership of their implementations.

For example, completion filtering belongs in `authoring.completion`. Its `CompletionService` uses `CatalogueReader` and `TemplateFilter` to implement the shared `CompletionPort`. The clients coordinate editor actions. LSP4J maps suggestions to protocol completion items, and native editor clients present them and apply the resolved edits. Start with the module design in [the authoring completion design](https://github.com/auroradreamiverse/sarga-design/blob/33dca488a4dcd8be4ab0c47f2860b1fb667d2e0f/ide-plugin-design/docs/architecture/layers/03_service/modules/04_authoring-completion/authoring-completion.adoc).

## 3. Implement in the owning module

- Write shared plugin behavior, IntelliJ bindings, and catalogue generator code in Kotlin. Keep TypeScript in the VS Code host binding. Use `src/main/kotlin` for production code and the existing Gradle convention for the module. JDK 21 runs the Kotlin JVM build. Kotlin-style and Java-style describe Sarga authoring dialects. Available catalogue entries come from the public declarations for each dialect in the selected Sarga source.
- Use the selected **Sarga SDK CLI** for IDE runtime operations. Check the actual SDK command surface, arguments, result formats, capability reporting, and error behavior before integrating. Keep compiler semantics, plan evaluation, cache decisions, native generation, and tool execution with Sarga. The plugin uses public SDK CLI results through the Integration layer.
- Use the existing contract and Gradle adapter when importing a project or running Gradle tasks. Preserve the active workspace, target, source revision, and destination as required by the owning design. Apply editor edits only to the matching document revision.
- Apply SOLID principles with focused classes, narrow typed interfaces, and dependency inversion at module boundaries. Reuse existing types and operations. Keep feature-private implementation details local and add dependencies for the behavior the module owns.
- Handle supported inputs, missing capabilities, tool errors, and cancellation through the documented behavior. Preserve native diagnostics and report the prerequisite when a capability is unavailable. Follow the design's confirmation and workspace trust rules before actions that modify projects or invoke tools.
- Keep module IDs and directory mappings in `implementation/settings.gradle.kts`. Manage shared build versions in `implementation/gradle/libs.versions.toml`. Keep common Gradle conventions in `implementation/build-logic/` and feature code in the product modules.

### Catalogue generation and consumption

Keep the generator in `implementation/sarga-catalogue-generator/generation/`. The `update-catalogue` job checks out Sarga separately at the selected full commit and runs the generator with that checkout path, expected revision, template inputs, and output directory. Read public declarations from entries marked `authorApi` in the pinned Sarga `gradle/product-modules.json`. The workspace YAML pipeline definition and graph belong to the separate pipeline view. Bind templates to identifiable declarations, including builder receivers and overloads. Reuse existing language frontend libraries for extraction. Treat the Sarga checkout as read-only. Keep extraction, tests, and generated outputs in the plugin workspace. Validate dialect, imports, applicability, placeholders, and duplicate identities. Write deterministic UTF-8 data to `catalogue-kotlin.json` and `catalogue-java.json`. Each dialect file includes completion and a highlighting grammar generated from pinned TextMate inputs. Record source and grammar input digests in `catalogue-manifest.json` and verify both payloads.

The shared server reads the bundle for the active Sarga dialect and filters templates against the resolved target, visible exports, receiver, expected type, and revision as required by the completion design. Treat completion templates and highlighting rules as data. Package generated grammar resources for the hosts and select both completion and highlighting using the dialect in the owning Sarga project's settings. Every module, target and `.sarga` file inherits the project dialect. For an incompatible bundle, report the diagnostic and retain valid source suggestions. The pipeline owns the checkout, source pin, and release handoff. Generation owns source extraction, template validation, and bundle creation. For local verification, use the same generator against the existing read-only Sarga reference.

## 4. Test behavior and meet the coverage threshold

- Require **at least 90% in each applicable JaCoCo metric per owned JVM module** for this pass. Measure line, branch, instruction, complexity, method, and class coverage. Keep the existing behavioral tests and coverage above the minimum. Run the unit and integration suites independently and keep their JUnit and JaCoCo evidence. Combine coverage against the same compiled classes. A missing test result or missing execution data for owned production code fails the coverage requirement.
- Test observable behavior through the feature's normal entry point. Assert actual outputs, errors, edits, state transitions, or interactions that are part of the contract. Cover relevant success, boundary, and failure cases. Tests that merely invoke code, assert unrelated constants, or fabricate coverage are unacceptable.
- Use real inputs, project fixtures, files, components, and tool interfaces. **Mocking is prohibited wherever the real boundary can be exercised.** The only exception is a boundary that cannot be exercised in the test. Document the reason, keep the test double limited to that boundary, and retain real integration coverage wherever available.
- Put focused JUnit behavioral tests in `src/test/kotlin` and real integration fixtures in `src/integrationTest/kotlin`. Use Gradle TestKit for build-logic behavior and the actual SDK CLI or editor host for their interface and packaging tests. For workflow Python packages, exercise behavior with real inputs such as a temporary Git repository or Gradle fixture.
- Run the VS Code adapter's `test` and `integrationTest` tasks locally with Node.js. The integration task talks to the local language server over stdio. Validate VSIX installation and LotusRing separately under Delivery. Obtain explicit approval before running local qualification on a remote machine or in a VM.
- Report when a scaffold has no sources. Gradle's `NO-SOURCE` status describes an empty source set and provides no evidence of implemented behavior or coverage.

## 5. Build and verify locally

Use the repository wrapper with JDK 21. Run the Gradle commands from `implementation/`.

```sh
./gradlew projects
./gradlew :sarga-ide-plugin:authoring.completion:check
./gradlew :sarga-catalogue-generator:generation:check
./gradlew build
```

Select the module relevant to the change. Use `test` for its unit suite and `integrationTest` for its integration suite. Run `build` for changes that affect the shared conventions, project graph, or both products. Read the actual task outcomes and test reports before reporting verification.

For workflow changes, run the matching entry points from the repository root and validate the YAML.

```sh
actionlint .github/workflows/*.yml
PYTHONPATH=.github/workflows python3 -m sarga_ci verify-wrapper
PYTHONPATH=.github/workflows python3 -m sarga_ci gradle compile
```

## 6. Maintain CI and release boundaries

Keep the normal CI sequence `check-commit → compile → tests → quality → security → build`. The unit and integration jobs run in parallel. Keep orchestration and dependencies in workflow YAML. Put CI behavior in focused Python packages under `.github/workflows/sarga_ci/` and reuse the Gradle workflow for shared build setup.

Use the pipeline design for the full quality, security, and coverage requirements. Kotlin quality uses ktlint, Detekt, and Konsist, with ArchUnit for JVM boundaries. Security covers secrets, static analysis, dependencies, and supply-chain inputs. Keep tools and actions pinned and verify the evidence each implemented check produces. Use `.github/workflows/README.md` to distinguish active checks from planned gates. Editor packaging, combined coverage, the remaining checks, and automated release require implementation and verification before they can be reported as complete.

Run CI on `main` for pushes and manual dispatch. The commit check uses a GitHub-hosted runner and subsequent jobs use the `sarga-ide-plugin` runnerctl pool. Preserve the runner selector and its automatic route. Keep the release workflow separate from build-only CI.

## 7. Update design and requirements

Maintain IDE, catalogue generator and IDE delivery designs in Sarga Design under `ide-plugin-design/docs` and `ide-plugin-design/diagrams`. Keep source references, classes, dependencies and request flows aligned with the corresponding plugin changes. Update the design through its own review.

Capture user-facing requirements in `docs/requirements/`. Link design references to their corresponding Sarga Design pages.

## 8. Git workflow

Follow `skills.md` for branch, staging, commit, push, and release authorization procedures.
