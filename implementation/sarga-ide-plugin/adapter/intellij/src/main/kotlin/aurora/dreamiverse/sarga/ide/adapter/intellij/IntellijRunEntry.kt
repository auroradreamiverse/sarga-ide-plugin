package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonParser
import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat

internal enum class IntellijEntryFamily(
    val runAction: String,
    val debugAction: String?,
) {
    GAME("game.run", "game.debug"),
    PLAN("source.build-run-entry", "source.debug-entry"),
    OPERATION("source.run-declared-operation", null),
    ;

    fun supports(
        action: String,
        debug: Boolean,
    ): Boolean = action == if (debug) debugAction else runAction

    companion object {
        fun forAction(action: String): IntellijEntryFamily? =
            entries.firstOrNull {
                it.runAction == action ||
                    it.debugAction == action
            }
    }
}

internal data class IntellijRunEntry(
    val root: URI,
    val module: String,
    val target: String,
    val entry: String,
    val family: IntellijEntryFamily,
    val role: String?,
    val build: IntellijEntryBuild?,
    val source: IntellijRunSourcePin?,
    val debugEligible: Boolean = false,
) {
    fun matches(
        candidate: IntellijRunEntry,
        selectedRole: String?,
    ): Boolean =
        root == candidate.root && module == candidate.module && target == candidate.target &&
            entry == candidate.entry && family == candidate.family &&
            (selectedRole == null || candidate.role == null || selectedRole == candidate.role) &&
            (build == null || candidate.build == null || build.sameSelection(candidate.build))

    val label: String
        get() = listOfNotNull(entry, "$module · $target", role, build?.variant).joinToString(" · ")

    companion object {
        fun from(
            candidate: IntellijActionCandidate,
            action: String,
            source: IntellijRunSourcePin?,
        ): IntellijRunEntry? {
            val target = candidate.target ?: return null
            val entry = candidate.entryId ?: return null
            val family = IntellijEntryFamily.forAction(action) ?: return null
            if (candidate.diagnostic != null) return null
            return IntellijRunEntry(
                target.workspace.root,
                target.module,
                target.target,
                entry,
                family,
                candidate.role,
                candidate.buildAction?.let(IntellijEntryBuild::from),
                source,
                debugEligible = family.debugAction == action,
            )
        }
    }
}

internal data class IntellijEntryBuild(
    val id: String,
    val variant: String,
    val platform: String,
    val architecture: String,
    val profile: String,
    val toolchain: String,
) {
    fun sameSelection(other: IntellijEntryBuild): Boolean =
        id == other.id && variant == other.variant && platform == other.platform &&
            architecture == other.architecture && profile == other.profile

    companion object {
        fun from(action: BuildAction) =
            IntellijEntryBuild(
                action.id,
                action.variant,
                action.platform,
                action.architecture,
                action.profile,
                action.toolchain,
            )
    }
}

/** Reopens the same authored selection after unrelated saved lines move. */
internal data class IntellijRunSourcePin(
    val uri: URI,
    val range: Range,
    val digest: String,
    val lineDigest: String,
    val column: Int,
    val selectedDigest: String,
) {
    fun restore(text: String): Range? {
        if (range.end <= text.length && digest == runSourceDigest(text)) return range
        val length = range.end - range.start
        var lineStart = 0
        var located: Range? = null
        for (line in text.split('\n')) {
            val start = lineStart + column
            val end = start + length
            if (column in 0..line.length && end <= text.length && runSourceDigest(line) == lineDigest &&
                runSourceDigest(text.substring(start, end)) == selectedDigest
            ) {
                if (located != null) return null
                located = Range(start, end)
            }
            lineStart += line.length + 1
        }
        return located
    }

    companion object {
        fun from(
            uri: URI,
            text: String,
            range: Range,
        ): IntellijRunSourcePin {
            require(range.end <= text.length) { "Select a current Sarga source range." }
            val start = if (range.start == 0) 0 else text.lastIndexOf('\n', range.start - 1) + 1
            val end = text.indexOf('\n', range.start).takeUnless { it < 0 } ?: text.length
            return IntellijRunSourcePin(
                uri,
                range,
                runSourceDigest(text),
                runSourceDigest(text.substring(start, end)),
                range.start - start,
                runSourceDigest(text.substring(range.start, range.end)),
            )
        }
    }
}

internal data class IntellijEntryRevision(
    val sdk: String,
    val graph: String,
    val source: String?,
    val build: String,
    val destination: String,
) {
    fun changes(latest: IntellijEntryRevision): List<String> =
        listOfNotNull(
            "Project or SDK".takeIf { sdk != latest.sdk || graph != latest.graph },
            "Source".takeIf { source != latest.source },
            "Build".takeIf { build != latest.build },
            "Destination".takeIf { destination != latest.destination },
        )

    companion object {
        fun from(
            prepared: IntellijPreparedEntry,
            source: IntellijRunSourcePin?,
        ) = IntellijEntryRevision(
            prepared.target.sdk,
            prepared.target.graphFingerprint,
            source?.digest,
            runSourceDigest(wireJson.toJson(prepared.action)),
            runSourceDigest(wireJson.toJson(prepared.destination)),
        )
    }
}

internal fun runSourceDigest(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()))

internal fun parseRunArguments(value: String): List<String>? =
    runCatching {
        JsonParser.parseString(value).asJsonArray.map { argument ->
            require(argument.isJsonPrimitive && argument.asJsonPrimitive.isString)
            argument.asString
        }
    }.getOrNull()
