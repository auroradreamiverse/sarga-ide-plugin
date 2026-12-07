package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.net.URI

class IntellijReviewIdentityMatrixTest {
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "installed", "course-r9", SourceDialect.KOTLIN)
    private val descriptor = artefact("Course.uproject", "sarga.unreal.project", "project-9")
    private val packageReceipt = artefact("Course.app", "unreal.game.archive", "package-9")
    private val camera = artefact("Arrival.frames", "unreal.storyboard.media", "arrival-9")
    private val warning = Diagnostic("RUN_READINESS", "warning", "Wait for the selected role.", null, null, null)
    private val destination =
        RunDestination(
            "desktop-packaged",
            "macos",
            "desktop",
            "15.0",
            "arm64",
            CapabilitySet(emptySet(), emptyMap(), "registered-desktop"),
        )
    private val action =
        BuildAction(
            "unreal-package-course",
            "development",
            listOf("editor", "client"),
            "Mac",
            "arm64",
            "unreal-editor",
            "xcode",
            "course-input-r9",
            listOf("package"),
            emptyList(),
            "course-build-r9",
        )
    private val run =
        RunRef(
            "course-run",
            packageReceipt,
            destination.id,
            "editor",
            "540",
            nativeRunId = "native-course-run",
            nativeOperationId = "operation-9",
            entryId = ":course-play",
            sdkReview =
                SdkRunReview(
                    "owner",
                    "session-9",
                    target.sdk,
                    target.graphFingerprint,
                    "launch-9",
                    "review-r9",
                    packageReceipt.identity,
                ),
        )
    private val source =
        SourceSpan(
            workspace.root.resolve("src/main/sarga/example/Course.sarga"),
            14,
            Range(23, 31),
            runSourceDigest("entry(\"course-play\")"),
        )
    private val anchor =
        IntellijActionCandidate(
            "Run Course",
            target,
            action,
            destination,
            ":course-play",
            null,
            "editor",
            false,
            "course-preparation-9",
            null,
            null,
            null,
            source,
        )

    @TestFactory
    fun authoredBuildSelectionRequiresReviewWhenItsScopeChanges(): List<DynamicTest> =
        cases(
            anchor,
            listOf(
                changed(
                    "workspace root",
                    anchor.copy(target = target.copy(workspace = workspace.copy(root = URI("file:///other/")))),
                ),
                changed(
                    "published project revision",
                    anchor.copy(target = target.copy(workspace = workspace.copy(revision = 10))),
                ),
                changed("Gradle module", anchor.copy(target = target.copy(module = ":tools"))),
                changed("owning target", anchor.copy(target = target.copy(target = "server"))),
                changed("source dialect", anchor.copy(target = target.copy(dialect = SourceDialect.JAVA))),
                changed("SDK launcher", anchor.copy(target = target.copy(sdk = "another-install"))),
                changed("target graph", anchor.copy(target = target.copy(graphFingerprint = "course-r10"))),
                changed("runtime role", anchor.copy(role = "client")),
                changed("authored entry", anchor.copy(entryId = ":course-menu")),
                changed(
                    "source resource",
                    anchor.copy(nativeEntryLocation = source.copy(uri = source.uri.resolve("Other.sarga"))),
                ),
                changed("source revision", anchor.copy(nativeEntryLocation = source.copy(revision = 15))),
                changed("authored entry range", anchor.copy(nativeEntryLocation = source.copy(range = Range(24, 31)))),
                changed(
                    "saved source digest",
                    anchor.copy(nativeEntryLocation = source.copy(contentDigest = "other-source")),
                ),
                changed("build action", anchor.copy(buildAction = action.copy(id = "unreal-generate-course"))),
                changed(
                    "build input revision",
                    anchor.copy(buildAction = action.copy(inputRevision = "course-input-r10")),
                ),
                changed("build variant", anchor.copy(buildAction = action.copy(variant = "shipping"))),
                changed("selected build profile", anchor.copy(buildAction = action.copy(profile = "another-profile"))),
                changed("destination id", anchor.copy(destination = destination.copy(id = "android:sarga-phone"))),
                changed("destination revision", anchor.copy(destination = destination.copy(version = "15.1"))),
                changed("required Gradle preparation", anchor.copy(requiresGradlePreparation = true)),
                changed("preparation fingerprint", anchor.copy(preparationFingerprint = "course-preparation-10")),
                same("updated diagnostic text outside selection identity", anchor.copy(diagnostic = warning)),
            ),
        )

    @TestFactory
    fun runningRoleKeepsItsReviewedIdentityWhileSdkObservationsAdvance(): List<DynamicTest> {
        val observation =
            RuntimeObservation(run, "BeaconCourse", "live", 42, emptyList(), revision = "checkpoint-42")
        val evidence =
            IntellijContextRunResults(
                "operation-9",
                OperationPhase.RUNNING,
                emptyList(),
                emptyList(),
                emptyList(),
                false,
            )
        val runtime = workflow(run = run, observation = observation, results = evidence)
        val base = anchor.copy(workflow = runtime)
        val phase = IntellijActiveProgress(8, "running", OperationPhase.RUNNING, null, listOf(descriptor), emptyList())
        val active = IntellijActiveWorkflow("operation-9", workspace, phase)
        val inspect = anchor.copy(workflow = workflow(active = active))
        return cases(
            base,
            listOf(
                same(
                    "checkpoint number",
                    base.copy(workflow = runtime.copy(runtime = observation.copy(sequence = 43))),
                ),
                same(
                    "reported phase",
                    base.copy(workflow = runtime.copy(runResults = evidence.copy(phase = OperationPhase.COMPLETED))),
                ),
                same(
                    "current log packet",
                    base.copy(workflow = runtime.copy(logUris = listOf(workspace.root.resolve("new.log")))),
                ),
                same("additional exact output", base.copy(workflow = runtime.copy(artefacts = listOf(descriptor)))),
                same(
                    "SDK marked logs as shared",
                    base.copy(workflow = runtime.copy(runResults = evidence.copy(sharedLogs = true))),
                ),
                changed("run identity", base.copy(workflow = runtime.copy(run = run.copy(id = "earlier-course-run")))),
                changed("owning process", base.copy(workflow = runtime.copy(run = run.copy(processId = "541")))),
                changed(
                    "approved package digest",
                    base.copy(
                        workflow = runtime.copy(run = run.copy(build = packageReceipt.copy(identity = "changed"))),
                    ),
                ),
                changed(
                    "native run binding",
                    base.copy(workflow = runtime.copy(run = run.copy(nativeRunId = "other-game"))),
                ),
                changed(
                    "SDK operation",
                    base.copy(workflow = runtime.copy(run = run.copy(nativeOperationId = "other-operation"))),
                ),
                changed("native runtime role", base.copy(workflow = runtime.copy(run = run.copy(role = "server")))),
                changed(
                    "runtime destination",
                    base.copy(workflow = runtime.copy(run = run.copy(destinationId = "desktop-editor-play"))),
                ),
                changed(
                    "capture selection",
                    base.copy(
                        workflow =
                            runtime.copy(
                                capture =
                                    RuntimeCaptureOption(
                                        "unreal-frame",
                                        "png",
                                        "live",
                                        "supported",
                                        "frame-7",
                                        emptyList(),
                                        frame = 7,
                                    ),
                            ),
                    ),
                ),
            ),
        ) +
            cases(
                inspect,
                listOf(
                    same(
                        "progress advances",
                        inspect.copy(
                            workflow =
                                workflow(
                                    active = active.copy(progress = phase.copy(sequence = 9, percent = 91)),
                                ),
                        ),
                    ),
                    same(
                        "progress disappears after completion",
                        inspect.copy(workflow = workflow(active = active.copy(progress = null))),
                    ),
                    changed(
                        "different active operation",
                        inspect.copy(workflow = workflow(active = active.copy(id = "operation-10"))),
                    ),
                    changed(
                        "different workspace owns active operation",
                        inspect.copy(
                            workflow = workflow(active = active.copy(workspace = workspace.copy(revision = 10))),
                        ),
                    ),
                ),
            )
    }

    @TestFactory
    fun savedEvidenceCannotSubstituteMediaFramesOrRegisteredDeliveryChannels(): List<DynamicTest> {
        val frame = SavedMediaFrame("beauty", "unreal-sequence-png", 8, "main")
        val media = MediaRequest(target, camera, "beauty", 8, 8, null, null, savedFrame = frame)
        val channel =
            DeliveryChannel(
                "local-export",
                "local",
                "Local Release",
                target,
                destination.capabilities,
                setOf(packageReceipt.format),
                workspace.root.resolve("exports/"),
                listOf("export"),
                requirementsRevision = "local-r9",
            )
        val delivery = DeliveryRequest(target, channel.id, listOf(packageReceipt), "export")
        val selection =
            IntellijEvidenceChoice(
                camera,
                "arrival",
                null,
                null,
                media,
                null,
                MediaHandoffSelection(camera, frame),
                null,
                delivery,
                channel,
            )
        val base = anchor.copy(evidence = selection)
        val evidenceQuery = ArtefactQuery(target, camera.format, null, null, source = source)
        val lineage = anchor.copy(workflow = workflow().copy(sourceReceipts = evidenceQuery))
        return cases(
            base,
            listOf(
                changed(
                    "saved member digest",
                    base.copy(evidence = selection.copy(ref = camera.copy(identity = "another-build"))),
                ),
                changed(
                    "saved receipt id",
                    base.copy(evidence = selection.copy(ref = camera.copy(receiptId = "departure"))),
                ),
                changed("saved shot", base.copy(evidence = selection.copy(shotId = "arrival-pickup"))),
                changed(
                    "frame ordinal",
                    base.copy(evidence = selection.copy(media = media.copy(savedFrame = frame.copy(ordinal = 9)))),
                ),
                changed(
                    "frame product",
                    base.copy(
                        evidence = selection.copy(media = media.copy(savedFrame = frame.copy(product = "depth"))),
                    ),
                ),
                changed("viewed plane", base.copy(evidence = selection.copy(media = media.copy(variant = "normals")))),
                changed(
                    "native handoff member",
                    base.copy(
                        evidence = selection.copy(nativeMedia = MediaHandoffSelection(camera, frame.copy(ordinal = 9))),
                    ),
                ),
                changed(
                    "delivery action",
                    base.copy(evidence = selection.copy(delivery = delivery.copy(actionId = "upload"))),
                ),
                changed(
                    "delivery outputs",
                    base.copy(evidence = selection.copy(delivery = delivery.copy(outputs = listOf(descriptor)))),
                ),
                changed(
                    "delivery channel ID",
                    base.copy(evidence = selection.copy(deliveryChannel = channel.copy(id = "other-local-channel"))),
                ),
                changed(
                    "delivery requirements revision",
                    base.copy(
                        evidence = selection.copy(deliveryChannel = channel.copy(requirementsRevision = "local-r10")),
                    ),
                ),
                changed(
                    "delivery output folder",
                    base.copy(
                        evidence =
                            selection.copy(
                                deliveryChannel =
                                    channel.copy(
                                        destination = workspace.root.resolve("alternate-export/"),
                                    ),
                            ),
                    ),
                ),
            ),
        ) +
            cases(
                lineage,
                listOf(
                    changed(
                        "source filter restores an older snapshot",
                        lineage.copy(
                            workflow =
                                workflow().copy(
                                    sourceReceipts = evidenceQuery.copy(source = source.copy(revision = 13)),
                                ),
                        ),
                    ),
                    changed(
                        "invented receipt in a static provider choice",
                        lineage.copy(
                            workflow = workflow().copy(sourceReceipts = evidenceQuery, artefacts = listOf(descriptor)),
                        ),
                    ),
                ),
            )
    }

    private fun cases(
        expected: IntellijActionCandidate,
        checks: List<SelectionCase>,
    ): List<DynamicTest> =
        checks.map { case ->
            DynamicTest.dynamicTest(case.label) {
                assertEquals(case.same, expected.sameSelection(case.candidate))
                assertEquals(case.same, case.candidate.sameSelection(expected))
            }
        }

    private fun workflow(
        run: RunRef? = null,
        results: IntellijContextRunResults? = null,
        observation: RuntimeObservation? = null,
        active: IntellijActiveWorkflow? = null,
    ) = IntellijWorkflowChoice(
        null,
        null,
        null,
        null,
        null,
        null,
        run,
        results,
        null,
        active,
        emptyList(),
        emptyList(),
        observation,
        null,
        null,
        null,
    )

    private fun artefact(
        name: String,
        kind: String,
        receipt: String,
    ): ArtefactRef =
        ArtefactRef(
            workspace.root.resolve("build/$name"),
            kind,
            "digest-$receipt",
            target,
            "Course",
            null,
            receiptId = receipt,
        )

    private fun changed(
        label: String,
        candidate: IntellijActionCandidate,
    ) = SelectionCase(label, candidate, false)

    private fun same(
        label: String,
        candidate: IntellijActionCandidate,
    ) = SelectionCase(label, candidate, true)

    private data class SelectionCase(
        val label: String,
        val candidate: IntellijActionCandidate,
        val same: Boolean,
    )
}
