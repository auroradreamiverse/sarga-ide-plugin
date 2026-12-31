package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects a declared measurement input for one build item.
 * @property workspace The current workspace revision.
 * @property itemSelector Exact operation registration that consumes the input.
 * @property input Workspace-relative path declared by that operation.
 */
data class BuildMeasurementQuery(
    val workspace: WorkspaceRef,
    val itemSelector: String,
    val input: String,
)

/**
 * The measurement binding selected for a build item.
 * @property query The declared input and its owner.
 * @property variant Exact canonical file selected for that input.
 * @property digest The selected file's SHA-256 at review time.
 */
data class BuildMeasurementBinding(
    val query: BuildMeasurementQuery,
    val variant: Uri,
    val digest: FileHash,
)

/**
 * A linked measurement set with its selectable file identities.
 * @property title Measurement group shown to the user.
 * @property variants Available variants with the declared input first.
 */
data class BuildMeasurementSet(
    val title: String,
    val variants: List<BuildMeasurementVariant>,
)

/**
 * A single variant and its labelled groups of values.
 * @property label Display label for the variant.
 * @property binding Exact input file selection carried into action review.
 * @property sections Ordered groups for the measurement view.
 */
data class BuildMeasurementVariant(
    val label: String,
    val binding: BuildMeasurementBinding,
    val sections: List<BuildMeasurementSection>,
)

/**
 * A labelled group of measurement values displayed as one page.
 * @property title Section label.
 * @property values The authored parameters in this group.
 */
data class BuildMeasurementSection(
    val title: String,
    val values: List<BuildMeasurementValue>,
)

/**
 * One displayed measurement parameter.
 * @property name Label identifying the parameter.
 * @property value Authored value formatted without its unit.
 * @property unit Unit declared by the parameter name when applicable.
 */
data class BuildMeasurementValue(
    val name: String,
    val value: String,
    val unit: String? = null,
)
