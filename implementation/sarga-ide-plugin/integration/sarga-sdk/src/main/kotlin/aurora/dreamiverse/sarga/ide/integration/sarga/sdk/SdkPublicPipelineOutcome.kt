package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PublicPipelineOutcome
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** The public CLI writes one filesystem path per stdout line and its status on stderr. */
internal fun publicPipelineOutcome(
    reply: SdkReply,
    log: ArtefactRef,
): PublicPipelineOutcome {
    val paths =
        reply.output
            .lineSequence()
            .mapNotNull { line ->
                try {
                    Path.of(line).takeIf(Path::isAbsolute)?.toUri()
                } catch (_: InvalidPathException) {
                    null
                }
            }.toList()
    return PublicPipelineOutcome(reply.exitCode, paths, log)
}
