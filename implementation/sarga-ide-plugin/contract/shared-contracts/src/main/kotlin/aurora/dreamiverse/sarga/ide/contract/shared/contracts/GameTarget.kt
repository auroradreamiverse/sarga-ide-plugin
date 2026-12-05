package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Keeps the native target facts independently of its Gradle target kind.
 *
 * @property targetId Canonical Sarga target selector.
 * @property role Declared editor, client, dedicated server or content role.
 * @property platform Native target platform.
 * @property abi Target platform ABI.
 * @property toolProfileId Selected SDK tool profile.
 * @property toolProfileRevision Exact revision of the declared tool profile.
 */
data class GameTarget(
    val targetId: String,
    val role: String,
    val platform: String,
    val abi: String,
    val toolProfileId: String,
    val toolProfileRevision: String,
)

/**
 * Binds the declared engine to its native target.
 *
 * @property engine Engine identity published by the SDK.
 * @property engineBaseline Engine baseline against which the target was declared.
 * @property target Native role and platform facts for the selected target.
 */
data class PublishedGameTarget(
    val engine: String,
    val engineBaseline: String,
    val target: GameTarget,
)

/**
 * Carries a registered game combination through review.
 *
 * @property combinationId Exact combination offered by the SDK.
 * @property engine Selected engine identity.
 * @property engineBaseline Declared engine baseline for the selection.
 * @property moduleIds Canonical Gradle modules to create.
 * @property targets Exact native target registrations included in the choice.
 */
data class GameStarterSelection(
    val combinationId: String,
    val engine: String,
    val engineBaseline: String,
    val moduleIds: List<String>,
    val targets: List<GameTarget>,
)

/**
 * Presents a registered game combination and its availability.
 *
 * @property selection Exact values to send back when the combination is selected.
 * @property dialects Authoring dialects supported for the choice.
 * @property prerequisites SDK diagnostics for choosing the combination.
 */
data class StarterGameCombination(
    val selection: GameStarterSelection,
    val dialects: List<SourceDialect>,
    val prerequisites: List<Diagnostic>,
)
