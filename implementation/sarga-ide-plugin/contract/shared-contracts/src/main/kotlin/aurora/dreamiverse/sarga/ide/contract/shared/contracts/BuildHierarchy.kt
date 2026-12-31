package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * The declared build items and their dependency relations for a single project.
 * @property items Items registered in this project and their links.
 * @property diagnostics Problems reading authored declarations.
 */
data class BuildHierarchy(
    val items: List<BuildHierarchyItem>,
    val diagnostics: List<Diagnostic> = emptyList(),
)

/**
 * The authored selection and its known relationships.
 * @property id Unique ID within this hierarchy, including the registration kind.
 * @property selector Exact Sarga registration selector.
 * @property kind Kind of build item reported by the declaration.
 * @property targetId Declared model target where the item has one.
 * @property source Source file published by the registration where available.
 * @property sourceType Qualified source class published by an operation where available.
 * @property outputs Declared output names.
 * @property uses IDs of related items this item consumes.
 * @property usedBy IDs of consumers of this item.
 * @property stages Authored step placements when this is a pipeline.
 * @property measurementInputs Workspace-relative measurement files declared by the operation.
 * @property libraryTargets Project targets declared as pipeline libraries.
 * @property inputProducers Producers referenced directly by this operation's inputs.
 */
data class BuildHierarchyItem(
    val id: String,
    val selector: String,
    val kind: BuildHierarchyKind,
    val targetId: String?,
    val source: Uri?,
    val sourceType: String?,
    val outputs: List<String>,
    val uses: List<String>,
    val usedBy: List<String>,
    val stages: List<BuildHierarchyStage> = emptyList(),
    val measurementInputs: List<String> = emptyList(),
    val libraryTargets: List<String> = emptyList(),
    val inputProducers: List<String> = emptyList(),
)

/**
 * Exact containment of one registered item in an authored pipeline step.
 * @property id Step identifier within the pipeline.
 * @property selector Selector including any authored version.
 * @property itemId Item selected by the step.
 * @property dependencies IDs of declared producer steps.
 */
data class BuildHierarchyStage(
    val id: String,
    val selector: String,
    val itemId: String,
    val dependencies: List<String>,
)

/** The kind of declaration represented by a hierarchy item. */
enum class BuildHierarchyKind {
    PIPELINE,
    ASSEMBLY,
    COMPONENT,
    OPERATION,
    GAME_TARGET,
}

/**
 * Locates the authored source of one current build item or its selected measurement.
 * @property workspace Project revision containing the selection.
 * @property itemId Exact item identity in the declared build hierarchy.
 * @property measurement Declared input when the selected node is a measurement set.
 * @property variant Exact reviewed measurement file, when the user selected a variant.
 * @property gameTarget Current model target when the selected item is a native target.
 */
data class BuildItemSourceQuery(
    val workspace: WorkspaceRef,
    val itemId: String? = null,
    val measurement: BuildMeasurementQuery? = null,
    val variant: Uri? = null,
    val gameTarget: TargetRef? = null,
)
