package aurora.dreamiverse.sarga.ide.service.delivery.distribution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.MapperFeature
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.util.HexFormat

internal class DeliveryPreflight {
    private val files = DeliveryPackageFiles()
    private val json = JsonMapper.builder().enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build()

    fun review(
        request: DeliveryRequest,
        plan: DeliveryPlan,
    ): Result<DeliveryPlan> {
        val matchesRequest = plan.request == request && plan.channel.id == request.channelId
        val validSelection = selection(request) && channel(plan.channel, request.target)
        return when {
            !matchesRequest || !validSelection || plan.fingerprint.isBlank() -> {
                wrongPlan()
            }

            plan.channel.formats.isNotEmpty() && request.outputs.any { it.format !in plan.channel.formats } -> {
                deliveryFailure(
                    "delivery.package-format",
                    "The selected channel does not accept a package format in this plan.",
                )
            }

            else -> {
                freeze(request, plan)
            }
        }
    }

    private fun freeze(
        request: DeliveryRequest,
        plan: DeliveryPlan,
    ): Result<DeliveryPlan> {
        val channel = plan.channel
        val reviewed =
            plan.copy(
                request = request.copy(outputs = request.outputs.toList()),
                channel =
                    channel.copy(
                        formats = channel.formats.toSet(),
                        actions = channel.actions.toList(),
                        prerequisites = channel.prerequisites.toList(),
                        capabilities =
                            channel.capabilities.copy(
                                available = channel.capabilities.available.toSet(),
                                unavailable = channel.capabilities.unavailable.toMap(),
                            ),
                    ),
                diagnostics = plan.diagnostics.toList(),
                native =
                    plan.native?.let {
                        it.copy(
                            packages = it.packages.toList(),
                            packageManifests =
                                it.packageManifests.map { manifest ->
                                    manifest.copy(
                                        content =
                                            manifest.content.map { entry ->
                                                entry.copy(dependencies = entry.dependencies.toList())
                                            },
                                    )
                                },
                        )
                    },
            )
        return Result.success(reviewed.copy(approvalFingerprint = reviewFingerprint(reviewed)))
    }

    fun approve(
        plan: DeliveryPlan,
        grant: ActionGrant,
    ): Result<Unit> =
        when (val review = review(plan.request, plan)) {
            is Result.Failure -> review
            is Result.Success -> admit(plan, grant, review.value)
        }

    private fun admit(
        plan: DeliveryPlan,
        grant: ActionGrant,
        reviewed: DeliveryPlan,
    ): Result<Unit> =
        when {
            plan != reviewed || !matchesGrant(plan, grant) -> {
                deliveryFailure("delivery.unapproved", "Approve this exact delivery plan before submitting it.")
            }

            "submit" !in plan.channel.capabilities.available -> {
                deliveryFailure("delivery.read-only", "The selected channel only reviews saved packages.")
            }

            plan.channel.destination == null -> {
                deliveryFailure(
                    "delivery.destination",
                    "Resolve the exact provider destination before submitting a delivery.",
                )
            }

            plan.diagnostics.any { it.severity.equals("error", ignoreCase = true) } -> {
                Result.failure(plan.diagnostics)
            }

            plan.native == null -> {
                verifyLocalOutputs(plan.request)
            }

            else -> {
                Result.success(Unit)
            }
        }

    private fun matchesGrant(
        plan: DeliveryPlan,
        grant: ActionGrant,
    ): Boolean {
        val authorized = grant.trusted && grant.action == "delivery.submit" && grant.confirmation.isNotBlank()
        return authorized && grant.workspace == plan.request.target.workspace &&
            grant.selectionFingerprint == plan.approvalFingerprint
    }

    fun identify(plan: DeliveryPlan, receipt: DeliveryReceipt): Result<DeliveryReceipt> {
        val outputs = listOfNotNull(receipt.receipt) + receipt.evidence
        return if (receipt.plan == plan && receipt.status.isNotBlank() && outputs.all {
            it.target == plan.request.target && validOutput(it)
        }) Result.success(receipt) else wrongPlan()
    }

    fun channel(channel: DeliveryChannel, target: TargetRef): Boolean =
        channel.target == target && listOf(channel.id, channel.kind, channel.label, channel.capabilities.revision).none(String::isBlank) &&
            channel.formats.none(String::isBlank) && channel.destination?.isAbsolute != false

    fun selection(request: DeliveryRequest): Boolean =
        request.channelId.isNotBlank() && request.outputs.isNotEmpty() &&
            request.outputs.distinctBy { it.uri }.size == request.outputs.size &&
            request.outputs.all { it.target == request.target && validOutput(it) && !it.producer.isNullOrBlank() }

    fun verifyLocalOutputs(request: DeliveryRequest): Result<Unit> {
        for (ref in request.outputs.filter { it.uri.scheme == "file" }) {
            val check = files.verify(ref)
            if (check is Result.Failure) return check
        }
        return Result.success(Unit)
    }

    private fun reviewFingerprint(plan: DeliveryPlan): String {
        val channel = plan.channel
        val stable = channel.copy(
            formats = channel.formats.toSortedSet(),
            capabilities = channel.capabilities.copy(available = channel.capabilities.available.toSortedSet()),
        )
        val bytes = json.writeValueAsBytes(plan.copy(channel = stable, approvalFingerprint = ""))
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    private fun wrongPlan() = deliveryFailure("delivery.plan-mismatch", "The plan or receipt differs from the selected target, channel or packages.")
}

internal fun validOutput(ref: ArtefactRef): Boolean =
    ref.uri.isAbsolute && ref.identity.isNotBlank() && ref.format.isNotBlank()

internal fun deliveryDiagnostic(code: String, message: String, severity: String = "error") =
    Diagnostic(code, severity, message, null, null, null)

internal fun deliveryFailure(code: String, message: String) = Result.Failure(listOf(deliveryDiagnostic(code, message)))
