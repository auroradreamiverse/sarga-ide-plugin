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
        val requests = channel.ideAt(scope.root).buildCatalogueRequests(scope.target)
        val receipt = query.build?.receiptId
        val filter = if (receipt == null) emptyMap() else mapOf("buildReceiptId" to receipt)
        val options = mutableListOf<RunDestination>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val payload = filter + listOfNotNull(cursor?.let { "cursor" to it })
            when (val page = requests.query("run.destinations.list", payload)) {
                is Result.Failure -> {
                    return page
                }

                is Result.Success -> {
                    options += page.value.items("items").map(::destination)
                    cursor = page.value.path("nextCursor").textValue()
                    require(cursor == null || cursors.add(cursor)) { "Sarga repeated a run destination cursor." }
                }
            }
        } while (cursor != null)
        return Result.success(options)
    }

    fun preview(request: LaunchRequest): Result<SdkReviewedRun> {
        val build = requireNotNull(request.build) { "Select the exact SDK build before reviewing the launch." }
        val receipt = requireNotNull(build.receiptId) { "Select a launchable SDK build receipt." }
        require(build.target == request.target && !request.debug && request.map == null && request.roles.size <= 1) {
            "Select a supported launch entry and one role for the SDK build."
        }
        val scope = SdkBuildScope.resolve(request.target)
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (
            val opened =
                requests.query(
                    "receipts.open",
                    mapOf(
                        "receiptId" to receipt,
                        "expectedDigest" to build.identity,
                    ),
                )
        ) {
            is Result.Failure -> opened
            is Result.Success -> review(requests, scope, request, build, opened.value)
        }
    }

    private fun review(
        requests: SdkIdeRequests,
        scope: SdkBuildScope,
        request: LaunchRequest,
        build: ArtefactRef,
        opened: JsonNode,
    ): Result<SdkReviewedRun> {
        val record = opened.required("receipt")
        require(
            sdkIdeText(opened, "availability") == "current" && sdkIdeText(record, "digest") == build.identity &&
                sdkIdeText(record, "receiptId") == build.receiptId && sdkIdeText(record, "format") == build.format &&
                sdkIdeText(record, "targetId") == scope.target.sdkTargetId() &&
                java.net.URI(sdkIdeText(record, "uri")) == build.uri,
        ) { "Select the current SDK receipt for the exact build." }
        val launch = requireNotNull(record.get("launch")) { "The selected SDK receipt is not a launchable archive." }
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
            )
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
        val destination = destination(response.required("destination"))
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
        val prerequisites =
            if (install.booleanValue()) {
                diagnostics +
                    sdkDiagnostic("sdk.run-install-required", "The selected launch requires an SDK install receipt.")
            } else {
                diagnostics.distinct()
            }
        val plan = LaunchPlan(request, destination, request.build, prerequisites)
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

    private fun destination(record: JsonNode): RunDestination {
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
            CapabilitySet(setOf("run", "stop"), emptyMap(), version),
            record.strings("launchFormats"),
            record.strings("readiness"),
            arguments.booleanValue(),
            prereqs,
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
