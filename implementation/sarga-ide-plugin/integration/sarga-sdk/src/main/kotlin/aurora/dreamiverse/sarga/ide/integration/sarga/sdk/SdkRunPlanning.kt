package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import com.fasterxml.jackson.databind.JsonNode

/** Reads the SDK's destination and plan records without starting a launch. */
internal class SdkRunPlanning(
    private val channel: SdkConnection,
) {
    fun destinations(query: RunDestinationQuery): Result<List<RunDestination>> {
        val scope = SdkBuildScope.resolve(query.target)
        val requests = channel.ideAt(scope.root).discoveryRequests(scope.target)
        val build = query.build ?: return listDestinations(requests, query)
        return when (val opened = currentReceipt(requests, scope, build)) {
            is Result.Failure -> {
                opened
            }

            is Result.Success -> {
                val launch = opened.value.get("launch")?.takeUnless(JsonNode::isNull)
                val entryMatches = query.entry == null || query.entry in launch?.strings("entryIds").orEmpty()
                if (launch != null && entryMatches) listDestinations(requests, query) else Result.success(emptyList())
            }
        }
    }

    fun recheckDestination(retained: SdkReviewedRun): Result<Unit> {
        val plan = retained.plan
        val query =
            RunDestinationQuery(
                plan.request.target,
                plan.resolvedBuild,
                entry = retained.entry,
                role = retained.role,
            )
        return when (val options = destinations(query)) {
            is Result.Failure -> {
                options
            }

            is Result.Success -> {
                val current = options.value.singleOrNull { it.id == plan.destination.id }
                if (current == plan.destination) {
                    Result.success(Unit)
                } else {
                    sdkFailure(
                        "sdk.run-destination-stale",
                        "The reviewed run destination changed. Select and review a current destination.",
                    )
                }
            }
        }
    }

    private fun listDestinations(
        requests: SdkIdeRequests,
        query: RunDestinationQuery,
    ): Result<List<RunDestination>> {
        val filter =
            listOfNotNull(
                query.build?.receiptId?.let { "buildReceiptId" to it },
                query.role?.let { "roleId" to it },
            ).toMap()
        val options = linkedMapOf<String, RunDestination>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        var revision: String? = null
        do {
            val payload = filter + listOfNotNull(cursor?.let { "cursor" to it })
            when (val page = requests.query("run.destinations.list", payload)) {
                is Result.Failure -> {
                    return page
                }

                is Result.Success -> {
                    val current = sdkIdeText(page.value, "revision")
                    require(revision == null || revision == current) { "Sarga changed the destinations during paging." }
                    revision = current
                    for (record in page.value.items("items")) {
                        val destination = sdkDestination(record)
                        require(options.putIfAbsent(destination.id, destination) == null) {
                            "Sarga repeated a run destination."
                        }
                    }
                    cursor = if (page.value.hasNonNull("nextCursor")) sdkIdeText(page.value, "nextCursor") else null
                    require(cursor == null || cursors.add(cursor)) { "Sarga repeated a run destination cursor." }
                }
            }
        } while (cursor != null)
        return Result.success(options.values.toList())
    }

    fun preview(
        request: LaunchRequest,
        debugMode: String? = null,
    ): Result<SdkReviewedRun> {
        val build = requireNotNull(request.build) { "Select the exact SDK build before reviewing the launch." }
        val reviewedSelection = build.target == request.target && request.debug == (debugMode != null)
        require(reviewedSelection && request.map == null && request.roles.size <= 1) {
            "Select a supported launch entry and one role for the SDK build."
        }
        val scope = SdkBuildScope.resolve(request.target)
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (val opened = currentReceipt(requests, scope, build)) {
            is Result.Failure -> opened
            is Result.Success -> review(requests, scope, request, build, opened.value, debugMode)
        }
    }

    private fun currentReceipt(
        requests: SdkIdeRequests,
        scope: SdkBuildScope,
        build: ArtefactRef,
    ): Result<JsonNode> {
        val id = requireNotNull(build.receiptId) { "Select a launchable SDK build receipt." }
        val selection = mapOf("receiptId" to id, "expectedDigest" to build.identity)
        return when (val opened = requests.query("receipts.open", selection)) {
            is Result.Failure -> {
                opened
            }

            is Result.Success -> {
                val record = opened.value.required("receipt")
                val verified =
                    sdkIdeText(opened.value, "availability") == "current" &&
                        sdkIdeText(record, "digest") == build.identity && sdkIdeText(record, "receiptId") == id
                val selected =
                    sdkIdeText(record, "format") == build.format &&
                        sdkIdeText(record, "targetId") == scope.target.sdkTargetId() &&
                        java.net.URI(sdkIdeText(record, "uri")) == build.uri
                require(verified && selected) { "Select the current SDK receipt for the exact build." }
                Result.success(record)
            }
        }
    }

    private fun review(
        requests: SdkIdeRequests,
        scope: SdkBuildScope,
        request: LaunchRequest,
        build: ArtefactRef,
        record: JsonNode,
        debugMode: String?,
    ): Result<SdkReviewedRun> {
        val launch =
            requireNotNull(record.get("launch")?.takeUnless(JsonNode::isNull)) {
                "The selected SDK receipt is not a launchable archive."
            }
        val entries = launch.strings("entryIds")
        val roles = launch.strings("roleIds")
        val entry =
            request.entry
                ?: requireNotNull(entries.singleOrNull()) { "Choose an entry from ${entries.joinToString()}." }
        val role =
            request.roles.singleOrNull()
                ?: requireNotNull(roles.singleOrNull()) { "Choose a role from ${roles.joinToString()}." }
        require(entry in entries && role in roles && request.variant == sdkIdeText(launch, "variantId")) {
            "The entry, role or variant does not match the reviewed SDK build."
        }
        val selection =
            mapOf(
                "buildReceiptId" to checkNotNull(build.receiptId),
                "digest" to build.identity,
                "entryId" to entry,
                "roleId" to role,
                "variantId" to request.variant,
                "destinationId" to request.destinationId,
                "profileId" to sdkIdeText(record, "profileId"),
                "arguments" to request.arguments,
            ) + listOfNotNull(debugMode?.let { "debugMode" to it })
        return when (val response = requests.query("run.plan", selection)) {
            is Result.Failure -> response
            is Result.Success -> plan(requests, scope, request, selection, response.value)
        }
    }

    private fun plan(
        requests: SdkIdeRequests,
        scope: SdkBuildScope,
        request: LaunchRequest,
        selection: Map<String, Any>,
        response: JsonNode,
    ): Result<SdkReviewedRun> {
        val destination = sdkDestination(response.required("destination"))
        require(
            destination.id == request.destinationId &&
                response.required("selection") == sdkIdeJson.valueToTree<JsonNode>(selection),
        ) { "Sarga returned a different launch selection." }
        val receipt = response.required("launchReceipt")
        require(
            sdkIdeText(receipt, "receiptId") == selection["buildReceiptId"] &&
                sdkIdeText(receipt, "digest") == selection["digest"],
        ) { "Sarga reviewed a different launch receipt." }
        val install = response.required("installRequired")
        require(install.isBoolean) { "Sarga did not report whether this launch needs installation." }
        val diagnostics = sdkIdeDiagnostics(response, "prerequisites") + destination.prerequisites
        val plan = LaunchPlan(request, destination, request.build, diagnostics.distinct(), install.booleanValue())
        return Result.success(
            SdkReviewedRun(
                requests,
                scope,
                plan,
                requests.runReview(
                    sdkIdeText(response, "planId"),
                    sdkIdeText(response, "planRevision"),
                    sdkIdeText(receipt, "buildFingerprint"),
                ),
                sdkIdeText(response.required("selection"), "entryId"),
                sdkIdeText(response.required("selection"), "roleId"),
            ),
        )
    }
}

internal data class SdkReviewedRun(
    val requests: SdkIdeRequests,
    val scope: SdkBuildScope,
    val plan: LaunchPlan,
    val review: SdkRunReview,
    val entry: String,
    val role: String,
)

internal fun sdkDestination(
    record: JsonNode,
    actions: Set<String> = setOf("run", "stop"),
): RunDestination {
    val version = sdkIdeText(record, "sdkVersion")
    val prereqs = sdkIdeDiagnostics(record, "prerequisites")
    val arguments = record.required("acceptsArguments")
    require(arguments.isBoolean) { "Sarga returned an invalid destination argument policy." }
    return RunDestination(
        sdkIdeText(record, "destinationId"),
        sdkIdeText(record, "platform"),
        sdkIdeText(record, "kind"),
        version,
        sdkIdeText(record, "abi"),
        CapabilitySet(actions, emptyMap(), version),
        record.strings("launchFormats"),
        record.strings("readiness"),
        arguments.booleanValue(),
        prereqs,
    )
}
