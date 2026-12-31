package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DiagnosticLocation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DiagnosticResolution
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.UUID

/** Sends requests to the original CLI host with the scope captured at selection time. */
internal class SdkIdeRequests(
    private val channel: SdkConnection,
    private val session: String,
    private val generation: String,
    private val scope: Map<String, String>,
) {
    private val arguments = listOf("ide", "request", "--session", session)
    val exportScope: Pair<String, Map<String, String>> get() = generation to scope

    fun query(
        operation: String,
        payload: Map<String, Any>,
    ): Result<JsonNode> = exchange(operation, payload, expected = "ok")

    fun matchesScope(reported: JsonNode): Boolean =
        scope.all { (field, value) -> reported.path(field).textValue() == value }

    fun capabilities(operations: Set<String>): Result<SdkCapabilitySnapshot> {
        val pages = mutableListOf<JsonNode>()
        val seen = mutableSetOf<String>()
        val selection = if (operations.isEmpty()) emptyMap() else mapOf("operationIds" to operations)
        var cursor: String? = null
        do {
            val payload = selection + listOfNotNull(cursor?.let { "cursor" to it })
            when (val reply = query("capabilities.list", payload)) {
                is Result.Failure -> {
                    return reply
                }

                is Result.Success -> {
                    pages.add(reply.value)
                    cursor = if (reply.value.hasNonNull("nextCursor")) sdkIdeText(reply.value, "nextCursor") else null
                    require(cursor == null || seen.add(cursor)) { "Sarga repeated a capability catalogue cursor." }
                }
            }
        } while (cursor != null)
        return Result.success(SdkCapabilityPage(scope, operations).decode(pages))
    }

    fun start(
        operation: String,
        payload: Map<String, Any>,
    ): Result<SdkIdeOperation> =
        when (val accepted = exchange(operation, payload, expected = "accepted")) {
            is Result.Failure -> {
                accepted
            }

            is Result.Success -> {
                Result.success(bindOperation(accepted.value))
            }
        }

    fun bindOperation(reference: JsonNode): SdkIdeOperation {
        val id = sdkIdeText(reference, "operationId")
        require(sdkIdeText(reference, "hostGeneration") == generation) {
            "Sarga admitted the operation in a different host generation."
        }
        return SdkIdeOperation(this, id, generation, sdkIdeText(reference, "admittedRevision"))
    }

    fun runReview(
        planId: String,
        planRevision: String,
        buildFingerprint: String,
    ): SdkRunReview =
        SdkRunReview(
            session,
            generation,
            scope.getValue("sdkRevision"),
            scope.getValue("graphRevision"),
            planId,
            planRevision,
            buildFingerprint,
        )

    fun observe(
        payload: Map<String, Any>,
        onRecord: (JsonNode) -> Unit,
    ): SdkReply = stream("operation.observe", payload, onRecord = onRecord)

    fun stream(
        operation: String,
        payload: Map<String, Any>,
        onStart: (Process) -> Unit = {},
        onRecord: (JsonNode) -> Unit,
    ): SdkReply {
        val id = UUID.randomUUID().toString()
        val input = encode(id, operation, payload)
        return channel.request(arguments + "--events", input, onStart) { line -> onRecord(decode(line, id)) }
    }

    private fun exchange(
        operation: String,
        payload: Map<String, Any>,
        expected: String,
    ): Result<JsonNode> {
        val id = UUID.randomUUID().toString()
        val reply = channel.request(arguments, encode(id, operation, payload))
        require(reply.output.isNotBlank()) { reply.problem() }
        val envelope = decode(reply.output, id)
        val status = sdkIdeText(envelope, "status")
        if (status != expected) {
            require(
                reply.exitCode == sdkIdeFailureExit(status),
            ) { "Sarga returned an inconsistent IDE request exit status." }
            return Result.failure(sdkIdeDiagnostics(envelope).also { require(it.isNotEmpty()) })
        }
        require(reply.exitCode == 0) { "Sarga returned success with a nonzero IDE request exit status." }
        val result = envelope.required("result")
        if (status == "accepted") {
            require(sdkIdeText(envelope, "operationId") == sdkIdeText(result, "operationId")) {
                "Sarga returned inconsistent operation identities."
            }
        }
        return Result.success(result)
    }

    private fun encode(
        requestId: String,
        operation: String,
        payload: Map<String, Any>,
    ): ByteArray =
        sdkIdeJson.writeValueAsBytes(
            mapOf(
                "schemaVersion" to SDK_IDE_SCHEMA,
                "requestId" to requestId,
                "operation" to operation,
                "scope" to scope,
                "payload" to payload,
            ),
        )

    private fun decode(
        output: String,
        requestId: String,
    ): JsonNode {
        val envelope = sdkIdeJson.readTree(output)
        val version = envelope.path("schemaVersion")
        require(
            version.isInt && version.intValue() == SDK_IDE_SCHEMA && sdkIdeText(envelope, "requestId") == requestId,
        ) {
            "Sarga returned an incompatible or unrelated IDE response."
        }
        return envelope
    }
}

internal const val SDK_IDE_SCHEMA = 1
internal val sdkIdeJson: ObjectMapper = ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

internal fun JsonNode.items(field: String): JsonNode =
    required(field).also { require(it.isArray) { "Sarga did not return a valid $field list." } }

internal fun JsonNode.strings(field: String): List<String> =
    items(field).map { checkNotNull(it.textValue()) { "Sarga returned a non-text value in $field." } }

internal fun sdkIdeText(
    node: JsonNode,
    field: String,
): String = requireNotNull(node.path(field).textValue()?.takeUnless(String::isBlank)) { "Sarga did not return $field." }

internal fun sdkIdeDiagnostics(
    envelope: JsonNode,
    field: String = "diagnostics",
): List<Diagnostic> {
    val records = envelope.required(field)
    require(records.isArray) { "Sarga returned an invalid diagnostic list." }
    return records.map(::sdkIdeDiagnostic)
}

internal fun sdkIdeDiagnostic(node: JsonNode): Diagnostic {
    val diagnostic = sdkDiagnostic(sdkIdeText(node, "code"), sdkIdeText(node, "message"))
    return diagnostic.copy(
        severity = node.path("severity").textValue() ?: diagnostic.severity,
        category = node.path("category").textValue(),
        resolution = node.get("resolution")?.let(::sdkDiagnosticResolution),
        diagnosticId = node.path("diagnosticId").textValue(),
        fixIds = if (node.has("fixIds")) node.strings("fixIds") else emptyList(),
        sourceLocation =
            node.path("source").path("file").textValue()?.let { file ->
                val source = node.path("source")
                DiagnosticLocation(file, source.path("line").integralInt(), source.path("column").integralInt())
            },
        logReferences =
            node.get("logRefs")?.let { node.strings("logRefs") }
                ?: listOfNotNull(node.path("logRef").textValue()),
    )
}

private fun JsonNode.integralInt(): Int? = intValue().takeIf { isIntegralNumber && canConvertToInt() }

private fun sdkDiagnosticResolution(node: JsonNode): DiagnosticResolution {
    val selection = node.required("requiredSelection")
    require(selection.isObject) { "Sarga returned an invalid diagnostic recovery selection." }
    return DiagnosticResolution(
        sdkIdeText(node, "ownerId"),
        sdkIdeText(node, "actionId"),
        selection.properties().associate { it.key to sdkIdeText(selection, it.key) },
        node.get("sdkArguments")?.let { node.strings("sdkArguments") },
        node.path("gradleTask").textValue(),
        node.path("sdkOperation").textValue(),
    )
}

internal fun sdkIdeFailureExit(status: String): Int =
    when (status) {
        "failed" -> 1
        "rejected" -> 2
        "cancelled" -> SDK_IDE_CANCELLED_EXIT
        else -> error("Sarga returned unexpected IDE status $status.")
    }

internal fun SdkReply.problem(): String =
    errors.trim().ifEmpty { "The Sarga IDE request exited with code $exitCode without a response." }

private const val SDK_IDE_CANCELLED_EXIT = 130
