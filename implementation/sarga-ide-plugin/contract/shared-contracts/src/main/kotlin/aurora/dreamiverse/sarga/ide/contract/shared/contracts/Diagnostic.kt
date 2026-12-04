package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Preserves the original error and its authored and native references. */
data class Diagnostic(
    val code: String,
    val severity: String,
    val message: String,
    val authored: SourceSpan?,
    val native: SourceSpan?,
    val log: ArtefactRef?,
    /** SDK diagnostic category, when the provider supplies one. */
    val category: String? = null,
    /** Explicit SDK or Gradle recovery offered by the provider. */
    val resolution: DiagnosticResolution? = null,
    /** Compiler-issued identity for this diagnostic in the exact editor snapshot. */
    val diagnosticId: String? = null,
    /** Reviewed quick fixes offered for this diagnostic. */
    val fixIds: List<String> = emptyList(),
    /** Original provider evidence when it does not supply a versioned editor source span. */
    val sourceLocation: DiagnosticLocation? = null,
    /** Native log references returned alongside the diagnostic. */
    val logReferences: List<String> = emptyList(),
)

/**
 * Preserves the provider's recovery instructions for explicit IDE review.
 *
 * @property ownerId Provider that owns the recovery action.
 * @property actionId Exact recovery action identity.
 * @property requiredSelection Inputs the provider requires before review.
 * @property sdkArguments CLI arguments offered by the SDK, when available.
 * @property gradleTask Declared Gradle task path, when available.
 * @property sdkOperation Reviewed IDE protocol operation, when available.
 */
data class DiagnosticResolution(
    val ownerId: String,
    val actionId: String,
    val requiredSelection: Map<String, String>,
    val sdkArguments: List<String>? = null,
    val gradleTask: String? = null,
    val sdkOperation: String? = null,
)
