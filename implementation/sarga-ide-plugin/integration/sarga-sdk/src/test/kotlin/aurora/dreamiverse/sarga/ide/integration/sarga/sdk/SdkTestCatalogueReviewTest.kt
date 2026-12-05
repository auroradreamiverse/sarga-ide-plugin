package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkTestCatalogueReviewTest {
    @TempDir
    lateinit var root: Path

    private lateinit var fixture: SdkDistanceTestEvidence
    private val wire get() = fixture.replay

    @BeforeEach
    fun loadTheBuildBoundCatalogue() {
        fixture = SdkDistanceTestEvidence(root)
    }

    @AfterEach
    fun closeWorkspaceBinding() = fixture.close()

    @Test
    fun pagesAcrossTheRealDistanceCasesAndKeepsTheAuthoredSourceAndBuild() {
        val records = fixture.catalogue.items("items")
        val first = fixture.catalogue.deepCopy().put("nextCursor", "after-correct-distance")
        first.putArray("items").add(records.first())
        val next = fixture.catalogue.deepCopy()
        next.putArray("items").add(records.last())
        wire.respond("receipts.open", fixture.buildReply)
        wire.respond("tests.discover", first)
        wire.respond("tests.discover", next)
        val cases = (fixture.testing.discover(wire.target, fixture.build) as Result.Success).value
        assertEquals(listOf("correct-distance", "incorrect-distance"), cases.map { it.id })
        assertEquals(fixture.request.cases, cases)
        val native = checkNotNull(cases.last().native)
        assertEquals(
            fixture.build.receiptId,
            native.cellChoices
                .single()
                .build.receiptId,
        )
        assertEquals(
            fixture.build.identity,
            native.cellChoices
                .single()
                .build.digest,
        )
        assertTrueSourceExists(cases.last())
        assertFalse(wire.payload(1).has("cursor"))
        assertEquals("after-correct-distance", sdkIdeText(wire.payload(2), "cursor"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "bad cursor",
            "repeated cursor",
            "different revision",
            "foreign target",
            "duplicate case",
            "duplicate choice",
            "foreign choice",
        ],
    )
    fun rejectsAnInconsistentNativeCatalogue(dimension: String) {
        val all = fixture.catalogue.items("items")
        val first = fixture.catalogue.deepCopy().put("nextCursor", "after-correct-distance")
        first.putArray("items").add(all.first().deepCopy<ObjectNode>())
        val next = fixture.catalogue.deepCopy()
        next.putArray("items").add(all.last().deepCopy<ObjectNode>())
        val row = next.items("items").single() as ObjectNode
        when (dimension) {
            "bad cursor" -> {
                first.put("nextCursor", 4)
            }

            "repeated cursor" -> {
                next.put("nextCursor", "after-correct-distance")
            }

            "different revision" -> {
                next.put("revision", "other")
            }

            "foreign target" -> {
                row.put("targetId", ":other")
            }

            "duplicate case" -> {
                next.putArray("items").add(all.first())
            }

            "duplicate choice" -> {
                row
                    .withArray(
                        "cellChoices",
                    ).add(row.items("cellChoices").single().deepCopy<ObjectNode>())
            }

            else -> {
                (row.items("cellChoices").single() as ObjectNode).put("caseId", "other")
            }
        }
        wire.respond("tests.discover", first)
        wire.respond("tests.discover", next)
        val failure = fixture.testing.discover(wire.target) as Result.Failure
        assertEquals("sdk.tests-discover", failure.diagnostics.single().code)
    }

    @ParameterizedTest
    @ValueSource(strings = ["unreported", "missing file", "outside workspace", "alias"])
    fun keepsTheOriginalDistanceTestWithoutAnUnsafeSourceLink(location: String) {
        val row = fixture.catalogue.items("items").first() as ObjectNode
        val source = row.required("source") as ObjectNode
        val project = wire.scope.root
        val relative = sdkIdeText(source, "file")
        val original = project.resolve(relative)
        when (location) {
            "unreported" -> {
                row.remove("source")
            }

            "missing file" -> {
                source.put("file", "src/main/sarga/example/DeletedAssertions.sarga")
            }

            "outside workspace" -> {
                source.put("file", project.parent.resolve("DistanceAssertions.sarga").toString())
            }

            else -> {
                val alias = Files.createSymbolicLink(original.resolveSibling("LinkedAssertions.sarga"), original)
                source.put("file", project.relativize(alias).toString())
            }
        }
        fixture.currentBuild()

        val cases = (fixture.testing.discover(wire.target, fixture.build) as Result.Success).value

        assertEquals(
            fixture.request.cases
                .first()
                .id,
            cases.first().id,
        )
        assertNull(cases.first().native?.source)
        assertTrueSourceExists(cases.last())
    }

    @ParameterizedTest
    @ValueSource(strings = ["receipt absent", "another target", "receipt changed", "native denial"])
    fun preservesTheBuildAndNativeCatalogueErrors(dimension: String) {
        val build =
            when (dimension) {
                "receipt absent" -> {
                    fixture.build.copy(receiptId = null)
                }

                "another target" -> {
                    fixture.build.copy(target = wire.target.copy(target = "other"))
                }

                "receipt changed" -> {
                    wire.fail("receipts.open", "RECEIPT_DIGEST_MISMATCH")
                    fixture.build
                }

                else -> {
                    wire.respond("receipts.open", fixture.buildReply)
                    wire.fail("tests.discover", "TEST_CATALOGUE_UNAVAILABLE")
                    fixture.build
                }
            }
        val actual = fixture.testing.discover(wire.target, build) as Result.Failure
        val expected =
            when (dimension) {
                "receipt changed" -> "RECEIPT_DIGEST_MISMATCH"
                "native denial" -> "TEST_CATALOGUE_UNAVAILABLE"
                else -> "testing.build"
            }
        assertEquals(expected, actual.diagnostics.single().code)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "foreign case",
            "choice revision",
            "role",
            "evidence mode",
            "build pin",
            "destination ABI",
            "unavailable choice",
            "inconsistent toolchains",
            "repeated matches",
        ],
    )
    fun refusesApprovalForAnotherCatalogueChoiceOrBuild(dimension: String) {
        val saved = fixture.request
        val current = saved.cases
        val first = current.first()
        val native = checkNotNull(first.native)
        val choice = native.cellChoices.single()
        val altered =
            when (dimension) {
                "build pin" -> choice.copy(build = choice.build.copy(digest = "f".repeat(64)))
                "unavailable choice" -> choice.copy(availability = "missingPrerequisites")
                "inconsistent toolchains" -> choice.copy(toolchainRevision = "other-toolchain")
                else -> choice
            }
        val currentRows =
            if (dimension == "repeated matches") {
                listOf(first.copy(native = native.copy(cellChoices = listOf(choice, choice)))) + current.drop(1)
            } else {
                listOf(first.copy(native = native.copy(cellChoices = listOf(altered)))) + current.drop(1)
            }
        val reviewed =
            when (dimension) {
                "foreign case" -> {
                    saved.copy(cases = listOf(first.copy(id = "foreign")))
                }

                "choice revision" -> {
                    saved.copy(cases = listOf(first.copy(native = native.copy(catalogueRevision = "old"))))
                }

                "role" -> {
                    saved.copy(roleIds = listOf("server"))
                }

                "evidence mode" -> {
                    saved.copy(mode = "desktop-tool")
                }

                "destination ABI" -> {
                    saved.copy(
                        destinations = listOf(saved.destinations.single().copy(architecture = "x86_64")),
                    )
                }

                "repeated matches" -> {
                    saved.copy(choiceIds = emptyList())
                }

                else -> {
                    saved
                }
            }
        assertNull(reviewedTests(reviewed, fixture.build, currentRows))
    }

    @Test
    fun resolvesAnImplicitReviewOnlyWhenEveryActualCaseSharesOneMatchingChoice() {
        val saved = fixture.request
        val current = saved.cases
        val selected =
            reviewedTests(
                saved.copy(roleIds = emptyList(), choiceIds = emptyList(), mode = null),
                fixture.build,
                current,
            )
        assertNotNull(selected)
        assertEquals(saved.choiceIds, checkNotNull(selected).choices.map { it.choiceId })
        assertEquals(saved.roleIds, selected.roles)
        assertEquals(saved.mode, selected.mode)
    }

    private fun assertTrueSourceExists(case: TestCaseRef) {
        val source = checkNotNull(checkNotNull(case.native).source)
        assertEquals(
            "sarga",
            Path
                .of(source)
                .fileName
                .toString()
                .substringAfterLast('.'),
        )
        assertNotNull(Path.of(source).takeIf(Files::isRegularFile))
    }
}
