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
