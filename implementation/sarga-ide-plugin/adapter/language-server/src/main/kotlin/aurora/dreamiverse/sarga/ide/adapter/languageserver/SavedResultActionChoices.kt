package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CreativeClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.IdeClients
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame

/** Reads choices for a verified result before the editor starts any reviewed workflow. */
internal class SavedResultActionChoices {
    fun resolve(
        editor: IdeClients,
        view: ArtefactView,
        frame: SavedMediaFrame?,
        candidate: ContextualActionCandidate,
    ): List<ContextualAction> =
        buildList {
            val ref = view.ref
            val target = checkNotNull(ref.target)
            val request = MediaRequest(target, ref, null, null, null, null, null, savedFrame = frame)
            val found = editor.creative.preview(request)
            val media = (found as? Result.Success)?.value
            val evidence = checkNotNull(candidate.evidence)
            val playable =
                media?.takeIf {
                    it.resource != null || it.availableRanges.isNotEmpty() ||
                        it.variants.isNotEmpty()
                }
            if (playable != null) {
                val choice = candidate.copy(evidence = evidence.copy(media = request, mediaView = playable))
                add(action("results.preview", "Preview Saved Media", listOf(choice)))
                nativeHandoff(editor.creative, request, playable, choice)?.let(::add)
            } else if (frame != null) {
                val issue =
                    (found as? Result.Failure)?.diagnostics?.firstOrNull()
                        ?: media?.diagnostics?.firstOrNull()
                        ?: noSelection("a verified saved frame")
                add(action("results.preview", "Preview Saved Media", emptyList(), issue))
            }
            if (frame == null && ref.receiptId != null && "workflowGraphRevision" in view.metadata) {
                renderOptions(editor.creative, request, candidate)?.let(::add)
            }
            delivery(editor.delivery, view, candidate)?.let(::add)
        }

    fun blenderScene(
        creative: CreativeClientApi,
        view: ArtefactView,
        candidate: ContextualActionCandidate,
    ): ContextualAction? {
        val ref = view.ref
        val path = ref.uri.path.orEmpty()
        val scene = ref.format == "sarga.blender.workspace-blend" || path.endsWith(".blend", true)
        if (!scene || ref.receiptId == null) return null
        val selection = MediaHandoffSelection(ref)
        val evidence = checkNotNull(candidate.evidence).copy(nativeMedia = selection)
        val scoped = candidate.copy(evidence = evidence)
        val reply = creative.mediaHandoff(selection)
        val choice =
            handoffChoice(reply, scoped)
                ?: scoped.copy(
                    diagnostic = noSelection("a qualified Blender handoff for this saved scene"),
                )
        val tool = choice.evidence?.nativeTool
        val verified = tool == null || tool.id.equals("blender", ignoreCase = true)
        val exact = if (verified) choice else scoped.copy(diagnostic = noSelection("the qualified Blender application"))
        return action("results.open-blender", "Open in Blender", listOf(exact))
    }

    private fun nativeHandoff(
        creative: CreativeClientApi,
        request: MediaRequest,
        media: MediaView,
        candidate: ContextualActionCandidate,
    ): ContextualAction? {
        val frame = request.savedFrame
        val preview = media.preview ?: media.variants.singleOrNull() ?: request.source
        val source = if (frame == null) preview else request.source
        if (source.receiptId == null) return null
        val selection = MediaHandoffSelection(source, frame)
        val evidence = checkNotNull(candidate.evidence).copy(nativeMedia = selection)
        val scoped = candidate.copy(evidence = evidence)
        val choice =
            if (media.preview != null) {
                handoffChoice(creative.mediaHandoff(selection), scoped)
            } else {
                scoped.takeIf { media.availableRanges.isNotEmpty() && media.timebase?.unit == "frames" }
            }
        return choice?.let { action("results.open-native", "Open in Native Tool", listOf(it)) }
    }

    private fun handoffChoice(
        reply: Result<MediaHandoffPlan>,
        scoped: ContextualActionCandidate,
    ): ContextualActionCandidate? =
        when (reply) {
            is Result.Failure -> {
                reply.diagnostics
                    .firstOrNull()
                    ?.takeUnless { it.code == "MEDIA_FORMAT_UNAVAILABLE" }
                    ?.let { scoped.copy(diagnostic = it) }
            }

            is Result.Success -> {
                val plan = reply.value
                val tool = plan.tools.singleOrNull()
                val issue =
                    plan.prerequisites.firstOrNull()
                        ?: if (tool == null || plan.review == null) {
                            noSelection("a qualified native media application")
                        } else {
                            null
                        }
                val label = tool?.let { "${it.id} · ${it.profile}" } ?: scoped.label
                scoped.copy(
                    label = label,
                    diagnostic = issue,
                    evidence = checkNotNull(scoped.evidence).copy(nativeTool = tool),
                )
            }
        }

    private fun renderOptions(
        creative: CreativeClientApi,
        request: MediaRequest,
        candidate: ContextualActionCandidate,
    ): ContextualAction? =
        when (val options = creative.renderOptions(request)) {
            is Result.Failure -> {
                options.diagnostics.firstOrNull()?.let {
                    action("results.render", "Render Selected Frames", emptyList(), it)
                }
            }

            is Result.Success -> {
                val evidence = checkNotNull(candidate.evidence)
                val choices =
                    options.value.map { option ->
                        val issue =
                            option.prerequisites.firstOrNull()
                                ?: if (option.ranges.isEmpty()) noSelection("a renderable interval") else null
                        candidate.copy(
                            label = "${option.product ?: option.pass} · ${option.profile}",
                            diagnostic = issue,
                            evidence = evidence.copy(media = request.copy(renderChoice = option.copy(review = null))),
                        )
                    }
                if (choices.isEmpty()) null else action("results.render", "Render Selected Frames", choices)
            }
        }

    private fun delivery(
        delivery: DeliveryClientApi,
        view: ArtefactView,
        candidate: ContextualActionCandidate,
    ): ContextualAction? {
        val ref = view.ref
        val target = checkNotNull(ref.target)
        val variant = view.metadata["variantId"] ?: ref.launch?.variant
        if (variant == null || ref.receiptId == null || ref.uri.scheme != "file") return null
        return when (val result = delivery.channels(target)) {
            is Result.Failure -> {
                result.diagnostics.firstOrNull()?.let {
                    action("results.delivery", "Review Delivery", emptyList(), it)
                }
            }

            is Result.Success -> {
                val matching = deliveryChannels(result.value, view, variant)
                val choices = matching.flatMap { channel -> deliveryChoices(view, channel, candidate) }
                if (choices.isEmpty()) null else action("results.delivery", "Review Delivery", choices)
            }
        }
    }

    private fun deliveryChannels(
        channels: List<DeliveryChannel>,
        view: ArtefactView,
        variant: String,
    ): List<DeliveryChannel> {
        val ref = view.ref
        val matching =
            channels.filter { channel ->
                channel.target == ref.target && ref.format in channel.formats &&
                    (channel.variantId == null || channel.variantId == variant)
            }
        val packageFormat = matching.isNotEmpty() || ref.launch != null
        val local = channels.singleOrNull { it.target == ref.target && it.kind == "local-review" }
        val manual = local.takeIf { packageFormat && view.metadata["directory"] != "true" }
        return matching + listOfNotNull(manual)
    }

    private fun deliveryChoices(
        view: ArtefactView,
        channel: DeliveryChannel,
        candidate: ContextualActionCandidate,
    ): List<ContextualActionCandidate> {
        val evidence = checkNotNull(candidate.evidence)
        val issue =
            channel.prerequisites.firstOrNull { it.severity == "error" }
                ?: when {
                    view.metadata["availability"] != "current" -> {
                        noSelection("a current saved package")
                    }

                    channel.actions.isEmpty() && channel.kind != "local-review" -> {
                        noSelection("a delivery action admitted by this channel")
                    }

                    else -> {
                        null
                    }
                }
        val actions = channel.actions.ifEmpty { listOf(null) }
        return actions.map { selected ->
            val companions =
                view.entries.filter { it.format == "sarga-delivery-manifest" && it.target == channel.target }
            val files = if (channel.kind == "local-review") listOf(view.ref) + companions else listOf(view.ref)
            val review = DeliveryRequest(channel.target, channel.id, files.distinct(), selected)
            candidate.copy(
                label = listOfNotNull(channel.label, selected).joinToString(" · "),
                diagnostic = issue,
                evidence = evidence.copy(delivery = review, deliveryChannel = channel),
            )
        }
    }
}
