package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path

class SdkTestSelectionTest {
    @TempDir
    lateinit var root: Path

    private lateinit var scope: SdkBuildScope
    private lateinit var target: TargetRef
    private lateinit var page: ObjectNode
    private lateinit var cases: List<TestCaseRef>
    private lateinit var build: ArtefactRef
    private lateinit var request: TestRunRequest

    @BeforeEach
    fun loadTheRecordedCourseAutomationChoices() {
        val project = root.toRealPath()
        val sdk = project.resolve("sarga")
        val workspace = WorkspaceRef("course", project.toUri(), 1)
        target = TargetRef(workspace, ":", "course", sdk.toString(), "course-graph", SourceDialect.KOTLIN)
        scope = SdkBuildScope(project, target)
        page =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-test-catalogue.json"))
                .use { sdkIdeJson.readTree(it) as ObjectNode }
        SdkConnection(sdk, workspace, "course-sdk", emptySet(), emptySet()).use { channel ->
            val catalogue = SdkTestCatalogue(channel)
            cases = page.items("items").map { catalogue.decodeCase(scope, target, sdkIdeText(page, "revision"), it) }
        }
        val selection = checkNotNull(cases.first().native)
        val choice = selection.cellChoices.single()
        build =
            ArtefactRef(
                project.resolve("Course.uproject").toUri(),
                choice.build.format,
                checkNotNull(choice.build.digest),
                target,
                null,
                null,
                choice.build.receiptId,
            )
        request =
            TestRunRequest(
                cases,
                build,
                selection.destinations,
                ActionGrant(workspace, "testing.run", true, target.graphFingerprint, "Review Course automation"),
                choiceIds = cases.flatMap { checkNotNull(it.native).cellChoices }.map { it.choiceId },
            )
    }

    @Test
    fun bindsBothReviewedControlRigCasesToTheExactCourseBuildAndToolchain() {
        val reviewed = checkNotNull(reviewedTests(request, build, cases))
        assertEquals(build, reviewed.build)
        assertEquals("unreal-automation", reviewed.mode)
        assertEquals(listOf("editor"), reviewed.roles)
        assertEquals(request.choiceIds, reviewed.choices.map(NativeTestChoice::choiceId))
        assertEquals(setOf("unreal-editor"), reviewed.choices.map(NativeTestChoice::toolchainId).toSet())
        val payload = reviewed.start(request)
        assertEquals(build.identity, payload["buildDigest"])
        assertEquals(build.receiptId, payload["buildReceiptId"])
        assertEquals(cases.map(TestCaseRef::id), payload["caseIds"])
        assertEquals(listOf("desktop-editor-play"), payload["destinationIds"])
        assertEquals(reviewed, reviewedTests(request.copy(choiceIds = emptyList()), build, cases))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "empty cases",
            "repeated case",
            "empty destinations",
            "repeated destination",
            "repeated role",
            "repeated choice",
        ],
    )
    fun refusesAmbiguousEditorSelection(dimension: String) {
        val rejected =
            when (dimension) {
                "empty cases" -> {
                    request.copy(cases = emptyList())
                }

                "repeated case" -> {
                    request.copy(cases = cases + cases.first())
                }

                "empty destinations" -> {
                    request.copy(destinations = emptyList())
                }

                "repeated destination" -> {
                    request.copy(
                        destinations =
                            request.destinations + request.destinations.single(),
                    )
                }

                "repeated role" -> {
                    request.copy(roleIds = listOf("editor", "editor"))
                }

                else -> {
                    request.copy(choiceIds = request.choiceIds + request.choiceIds.first())
                }
            }
        assertNull(reviewedTests(rejected, build, cases))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "mode",
            "role",
            "id",
            "kind",
            "platform",
            "abi",
            "single choice",
            "unreviewed choice",
            "case target",
            "suite",
        ],
    )
    fun refusesASelectionOutsideTheRecordedCourseCell(dimension: String) {
        val destination = request.destinations.single()
        val rejected =
            when (dimension) {
                "mode" -> {
                    request.copy(mode = "jvm")
                }

                "role" -> {
                    request.copy(roleIds = listOf("server"))
                }

                "id" -> {
                    request.copy(destinations = listOf(destination.copy(id = "desktop-standalone")))
                }

                "kind" -> {
                    request.copy(destinations = listOf(destination.copy(kind = "simulator")))
                }

                "platform" -> {
                    request.copy(destinations = listOf(destination.copy(platform = "iOS")))
                }

                "abi" -> {
                    request.copy(destinations = listOf(destination.copy(architecture = "x64")))
                }

                "single choice" -> {
                    request.copy(choiceIds = listOf(request.choiceIds.first()))
                }

                "unreviewed choice" -> {
                    request.copy(choiceIds = listOf(request.choiceIds.first(), "another-query"))
                }

                "case target" -> {
                    request.copy(
                        cases = listOf(cases.first().copy(target = target.copy(target = "other"))),
                    )
                }

                else -> {
                    request.copy(cases = listOf(cases.first().copy(suite = "unreal.other")))
                }
            }
        assertNull(reviewedTests(rejected, build, cases))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "stale revision",
            "empty role",
            "unknown build",
            "different digest",
            "different format",
            "different toolchain",
        ],
    )
    fun refusesStaleOrIncompatibleNativeFacts(dimension: String) {
        val first = cases.first()
        val native = checkNotNull(first.native)
        val choice = native.cellChoices.single()
        val different =
            when (dimension) {
                "stale revision" -> {
                    first.copy(native = native.copy(catalogueRevision = "stale"))
                }

                "empty role" -> {
                    first.copy(roles = emptyList())
                }

                "unknown build" -> {
                    first.copy(native = native.copy(eligibleBuildIds = emptyList()))
                }

                "different digest" -> {
                    first.copy(
                        native =
                            native.copy(
                                cellChoices = listOf(choice.copy(build = choice.build.copy(digest = "0".repeat(64)))),
                            ),
                    )
                }

                "different format" -> {
                    first.copy(
                        native =
                            native.copy(
                                cellChoices =
                                    listOf(
                                        choice.copy(build = choice.build.copy(format = "sarga-plan-archive")),
                                    ),
                            ),
                    )
                }

                else -> {
                    first.copy(native = native.copy(cellChoices = listOf(choice.copy(toolchainRevision = "other"))))
                }
            }
        assertNull(reviewedTests(request, build, listOf(different, cases.last())))
        assertNotNull(reviewedTests(request, build, cases))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "unavailable choice", "choice prerequisite", "choice mode", "choice role", "choice destination",
            "choice collision", "duplicate matrix cell", "stale selected revision",
        ],
    )
    fun requiresOneCurrentUniqueAdmittedChoiceForEachCourseCell(dimension: String) {
        val first = cases.first()
        val native = checkNotNull(first.native)
        val choice = native.cellChoices.single()
        val later = checkNotNull(cases.last().native).cellChoices.single()
        val selected =
            if (dimension == "stale selected revision") {
                request.copy(
                    cases =
                        listOf(first.copy(native = native.copy(catalogueRevision = "previous"))) + cases.drop(1),
                )
            } else {
                request.copy(choiceIds = emptyList())
            }
        val choices =
            when (dimension) {
                "unavailable choice" -> {
                    listOf(choice.copy(availability = "unsupported"))
                }

                "choice prerequisite" -> {
                    listOf(
                        choice.copy(
                            prerequisites =
                                listOf(
                                    sdkDiagnostic("COURSE_NOT_READY", "The Course editor profile is unavailable."),
                                ),
                        ),
                    )
                }

                "choice mode" -> {
                    listOf(choice.copy(evidenceMode = "runtime"))
                }

                "choice role" -> {
                    listOf(choice.copy(roleIds = listOf("server")))
                }

                "choice destination" -> {
                    listOf(choice.copy(destinationId = "desktop-standalone"))
                }

                "choice collision" -> {
                    listOf(choice.copy(choiceId = later.choiceId))
                }

                "duplicate matrix cell" -> {
                    listOf(choice, choice.copy(choiceId = "another-choice-for-the-same-cell"))
                }

                else -> {
                    listOf(choice)
                }
            }
        val current = listOf(first.copy(native = native.copy(cellChoices = choices))) + cases.drop(1)

        assertNull(reviewedTests(selected, build, current))
        assertEquals(request.choiceIds, reviewedTests(request, build, cases)?.choices?.map(NativeTestChoice::choiceId))
    }

    @Test
    fun keepsLegacyMatrixDiscoveryUsableWithoutInventingAnExplicitChoice() {
        val legacy =
            cases.map { case ->
                case.copy(native = checkNotNull(case.native).copy(cellChoices = emptyList()))
            }

        val selection = checkNotNull(reviewedTests(request.copy(choiceIds = emptyList()), build, legacy))
        assertEquals(build, selection.build)
        assertEquals(listOf("editor"), selection.roles)
        assertEquals("unreal-automation", selection.mode)
        assertEquals(emptyList<NativeTestChoice>(), selection.choices)
        assertNull(reviewedTests(request, build, legacy))
    }

    @Test
    fun requiresAnExplicitModeWhenTheCatalogueOffersMultipleModes() {
        val reviewed =
            cases.map { case ->
                case.copy(native = checkNotNull(case.native).copy(modes = listOf("unreal-automation", "runtime")))
            }
        assertNull(reviewedTests(request, build, reviewed))
        assertEquals(
            "unreal-automation",
            reviewedTests(request.copy(mode = "unreal-automation"), build, reviewed)?.mode,
        )
    }

    @Test
    fun doesNotInferANativeTestModeFromACaseWithoutSdkSelectionMetadata() {
        val incomplete = listOf(cases.first().copy(native = null)) + cases.drop(1)
        val selection = request.copy(cases = incomplete, choiceIds = emptyList())

        assertNull(reviewedTests(selection, build, incomplete))
        assertNull(reviewedTests(selection.copy(mode = "unreal-automation"), build, incomplete))
        assertNotNull(reviewedTests(request, build, cases))
    }

    @Test
    fun rejectsForeignAndRepeatedChoicesInTheSdkCatalogue() {
        val row = page.items("items").first() as ObjectNode
        val sdk = root.resolve("sarga")
        SdkConnection(sdk, target.workspace, "course-sdk", emptySet(), emptySet()).use { channel ->
            val decoder = SdkTestCatalogue(channel)
            val revision = sdkIdeText(page, "revision")
            val foreign = row.deepCopy().put("targetId", ":other")
            val scopeError =
                assertThrows(IllegalArgumentException::class.java) {
                    decoder.decodeCase(scope, target, revision, foreign)
                }
            assertEquals("Sarga returned a test for another target.", scopeError.message)
            val repeated = row.deepCopy()
            repeated.withArray("cellChoices").add(row.items("cellChoices").first())
            val repeatedError =
                assertThrows(IllegalArgumentException::class.java) {
                    decoder.decodeCase(scope, target, revision, repeated)
                }
            assertEquals("Sarga returned an unrelated or repeated test cell choice.", repeatedError.message)
        }
    }
}
