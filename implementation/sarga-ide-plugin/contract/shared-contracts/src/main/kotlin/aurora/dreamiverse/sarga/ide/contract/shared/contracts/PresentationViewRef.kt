package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** A loopback view grant issued for the exact board in the current Presentation host. */
data class PresentationViewRef(
    val viewUri: Uri,
    val board: PresentationBoardRef,
    val playback: PresentationPlaybackSnapshot? = null,
) {
    init {
        requirePresentationViewUri(viewUri)
        require(board.boardRevision != null)
        require(playback == null || playback.ref.board == board)
    }
}

/** Ties controls to the same host, board and timeline that issued the playback session. */
data class PresentationPlaybackRef(
    val board: PresentationBoardRef,
    val timelineDigest: String,
    val playbackId: String,
) {
    init {
        require(board.boardRevision != null && isPresentationDigest(timelineDigest) && playbackId.isNotBlank())
    }
}

data class PresentationPlaybackSnapshot(
    val ref: PresentationPlaybackRef,
    val stateRevision: String,
    val state: PresentationPlaybackState,
    val clock: StoryboardClock,
    val range: StoryboardTickRange,
    val tick: Long,
    val loop: StoryboardTickRange?,
    val audioEpoch: Long,
    val activeCues: List<PresentationActiveCue>,
) {
    init {
        require(stateRevision.isNotBlank() && audioEpoch >= 0)
    }
}

data class PresentationActiveCue(
    val cueId: String,
    val trackId: String,
    val sourceTick: Long,
    val effectiveGain: Double,
)

enum class PresentationPlaybackState {
    PAUSED,
    WAITING_FOR_OUTPUT,
    BUFFERING,
    PLAYING,
    ENDED,
    CLOSED,
}

/** Controls supported by the Presentation host. Mutations carry the observed state revision. */
sealed interface PresentationPlaybackCommand {
    data object Snapshot : PresentationPlaybackCommand
    data object Play : PresentationPlaybackCommand
    data object Pause : PresentationPlaybackCommand
    data object Close : PresentationPlaybackCommand
    data object ClearLoop : PresentationPlaybackCommand
    data class Seek(val tick: Long) : PresentationPlaybackCommand
    data class Step(val next: Boolean) : PresentationPlaybackCommand
    data class SetLoop(val range: StoryboardTickRange) : PresentationPlaybackCommand
}

data class PresentationPlaybackRequest(
    val ref: PresentationPlaybackRef,
    val command: PresentationPlaybackCommand,
    val expectedStateRevision: String? = null,
) {
    init {
        require(expectedStateRevision == null || expectedStateRevision.isNotBlank())
        require(command == PresentationPlaybackCommand.Snapshot || expectedStateRevision != null)
    }
}

internal fun requirePresentationViewUri(uri: Uri) {
    require(uri.scheme == "http" && uri.host in setOf("127.0.0.1", "[::1]") &&
        uri.port in 1..65535 && uri.userInfo == null && uri.fragment == null) {
        "A Presentation view requires a literal loopback origin and an allocated port."
    }
}
