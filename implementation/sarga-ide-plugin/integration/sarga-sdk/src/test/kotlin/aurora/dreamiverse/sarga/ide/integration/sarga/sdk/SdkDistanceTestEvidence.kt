package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path

/** Supplies the installed SDK replies for the authored distance assertions and actual saved build. */
internal class SdkDistanceTestEvidence(
    root: Path,
) : AutoCloseable {
    val replay = SdkRequestReplay(root, "smoke")
    val testing = SdkTesting(replay.channel)
    val buildReply = sdkTestFixture("distance-build-receipt.json")
    val matrixReply = sdkTestFixture("distance-matrix-receipt.json")
    val catalogue = sdkTestFixture("distance-test-catalogue.json")
    val first = sdkTestFixture("distance-matrix-first.json")
    val next = sdkTestFixture("distance-matrix-next.json")
    val build: ArtefactRef
    val matrix: ArtefactRef
    val request: TestRunRequest

    init {
        replay.announceSession(GENERATION)
        val project = replay.scope.root
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":smoke"}]}""")
        val classes = copy("distance-classes.jar", project.resolve("classes.jar"))
        val archive = Files.createDirectory(project.resolve("retained-matrix"))
        copy("distance-archive.json", archive.resolve("matrix.json"))
        for (row in catalogue.items("items")) {
            val relative = sdkIdeText(row.required("source"), "file")
            val target = project.resolve(relative)
            if (Files.notExists(target)) copy("distance-assertions.sarga", target)
        }
        build = localReceipt(buildReply, classes)
        matrix = localReceipt(matrixReply, archive)
        check(build.identity == artefactDigest(classes))
        val reader = SdkTestCatalogue(replay.channel)
        val revision = sdkIdeText(catalogue, "revision")
        val cases = catalogue.items("items").map { reader.decodeCase(replay.scope, replay.target, revision, it) }
        val destination = checkNotNull(cases.first().native).destinations.single()
        val choices = cases.map { checkNotNull(it.native).cellChoices.single() }
        val target = replay.target
        val grant =
            ActionGrant(target.workspace, "testing.run", true, target.graphFingerprint, "review-distance-matrix")
        request =
            TestRunRequest(
                cases,
                build,
                listOf(destination),
                grant,
                "local-jvm",
                listOf("main"),
                choices.map { it.choiceId },
            )
    }

    override fun close() = replay.close()

    fun currentBuild() {
        replay.respond("receipts.open", buildReply)
        replay.respond("tests.discover", catalogue)
    }

    fun archived() {
        replay.respond("receipts.open", matrixReply)
        replay.respond("tests.matrices.open", first)
        replay.respond("tests.matrices.open", next)
    }

    fun reopenFailedCell(): TestCaseResult {
        archived()
        replay.respond("receipts.open", buildReply)
        currentBuild()
        return (testing.retained(matrix) as Result.Success).value.single()
    }

    fun retryRequest(cell: TestCaseResult): TestRunRequest =
        request.copy(
            cases = listOf(cell.test),
            destinations = listOf(cell.destination),
            choiceIds = listOf(checkNotNull(cell.native?.choice).choiceId),
        )

    fun operation(
        action: String,
        admission: ObjectNode,
        rows: List<ObjectNode>,
    ) {
        (admission.required("result") as ObjectNode).put("hostGeneration", GENERATION)
        replay.records(action, listOf(admission), 0)
        val status = sdkIdeText(rows.last(), "status")
        replay.records("operation.observe", rows, if (status == "ok") 0 else sdkIdeFailureExit(status))
    }

    fun replyRef(row: JsonNode): ArtefactRef =
        SdkReceiptRecord(row, replay.scope, "current").summary(replay.target, emptyList()).ref

    private fun localReceipt(
        row: ObjectNode,
        file: Path,
    ): ArtefactRef {
        val record = row.required("receipt") as ObjectNode
        val uri = file.toUri().toASCIIString()
        row.put("contentUri", uri)
        record.put("uri", uri)
        return replyRef(record)
    }

    private fun copy(
        name: String,
        target: Path,
    ): Path {
        Files.createDirectories(target.parent)
        checkNotNull(javaClass.getResourceAsStream("/sdk-test-matrices/$name")).use { Files.copy(it, target) }
        return target
    }

    private companion object {
        const val GENERATION = "distance-evidence-replay"
    }
}

internal fun sdkTestFixture(name: String): ObjectNode =
    checkNotNull(SdkDistanceTestEvidence::class.java.getResourceAsStream("/sdk-test-matrices/$name"))
        .use { sdkIdeJson.readTree(it) as ObjectNode }

internal fun sdkTestEvents(name: String): List<ObjectNode> =
    checkNotNull(
        SdkDistanceTestEvidence::class.java.getResourceAsStream("/sdk-test-matrices/distance-$name-observe.json"),
    ).use { sdkIdeJson.readTree(it).map { record -> record as ObjectNode } }
