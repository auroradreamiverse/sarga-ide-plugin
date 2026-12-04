package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** SDK-published package and cook evidence from a verified build report receipt. */
data class NativeBuildReport(
    /** Native output digest reported by Unreal. */
    val buildDigest: String,
    /** Packaging destination or channel when reported. */
    val packagingChannel: String?,
    /** Owned directory under which Unreal published outputs. */
    val outputRoot: Uri?,
    /** Cooked products and any reported chunk identities. */
    val files: List<NativeCookedFile>,
    /** Owned native debug symbol references. */
    val symbols: List<Uri>,
    /** Owned staged Apple application bundles. */
    val appleApplications: List<Uri>,
    /** Native console family when reported. */
    val consoleFamily: String?,
)

/** An owned cooked output with optional container and chunk information supplied by Unreal. */
data class NativeCookedFile(
    /** Verified location of the cooked output. */
    val uri: Uri,
    /** Container kind supplied by Unreal. */
    val container: String?,
    /** Optional chunk identity supplied by Unreal. */
    val chunkId: String?,
)
