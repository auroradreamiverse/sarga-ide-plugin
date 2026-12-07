package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** The portable version 1 BoardCutBinding sent from Presentation to an SDK-native production review. */
data class BoardCutBinding(
    val boardKey: BoardCutKey,
    val boardRevision: String,
    val catalogue: BoardCutFile,
    val document: BoardCutFile,
    val entries: List<BoardCutEntry>,
    val media: Map<String, BoardCutPin>,
    val retained: BoardCutReceipt? = null,
) {
    val schemaVersion: Int get() = 1

    init {
        require(isPresentationDigest(boardRevision))
        require(catalogue.path == "src/main/storyboards/library.yaml")
        require(entries.distinctBy(BoardCutEntry::entryId).size == entries.size)
        require(media.keys.all { it.startsWith("media/") && isBoardCutPath(it) })
    }
}

data class BoardCutKey(
    val libraryId: String,
    val moduleId: String,
    val id: String,
    val version: String,
) {
    init {
        require(listOf(libraryId, moduleId, id, version).all { it.isNotBlank() && it.none(Char::isISOControl) })
    }
}

data class BoardCutFile(val path: String, val pin: BoardCutPin) {
    init {
        require(isBoardCutPath(path))
    }
}

data class BoardCutPin(val sha256: String, val byteLength: Long) {
    init {
        require(isPresentationDigest(sha256) && byteLength >= 0)
    }
}

data class BoardCutEntry(val entryId: String, val entryRevision: String, val shotId: String? = null) {
    init {
        require(entryId.isNotBlank() && isPresentationDigest(entryRevision))
        require(shotId == null || shotId.isNotBlank())
    }
}

data class BoardCutReceipt(val receiptId: String, val digest: String) {
    init {
        require(receiptId.isNotBlank() && isPresentationDigest(digest))
    }
}

private fun isBoardCutPath(value: String): Boolean =
    '\\' !in value && ':' !in value &&
        value.split('/').all { it.isNotEmpty() && it !in setOf(".", "..") && it.none(Char::isISOControl) }
