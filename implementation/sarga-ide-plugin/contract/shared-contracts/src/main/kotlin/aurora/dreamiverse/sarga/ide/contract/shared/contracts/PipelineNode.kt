package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies one stage, its typed slots and parameters, output destination and source.
 *
 * @property parameterTypes Known types of the stage's authored parameter bindings.
 * @property sdkStage Resolved SDK detail when the stage came from the native graph.
 * @property authoredInputs Named YAML input ports with a declared path when present.
 * @property authoredOutputs Named YAML output ports with their declared destinations.
 * @property authoredTarget Authored build-item selector and kind when available.
 */
data class PipelineNode(
    val id: String,
    val label: String,
    val inputTypes: Map<String, String>,
    val outputTypes: Map<String, String>,
    val destination: Uri?,
    val source: SourceSpan?,
    val parameterTypes: Map<String, String> = emptyMap(),
    val sdkStage: PipelineStageDetails? = null,
    val authoredInputs: List<PipelineAuthoredPort> = emptyList(),
    val authoredOutputs: List<PipelineAuthoredPort> = emptyList(),
    val authoredTarget: PipelineAuthoredTarget? = null,
)

/**
 * The kind and exact selector written on an authored pipeline step.
 * @property kind Type of build item selected by the step.
 * @property selector Exact authored reference including its version when given.
 */
data class PipelineAuthoredTarget(
    val kind: BuildHierarchyKind,
    val selector: String,
)

/**
 * A named port in the saved YAML, before Sarga resolves its contract.
 *
 * @property id Port name authored in YAML.
 * @property path Optional path explicitly declared for the port.
 */
data class PipelineAuthoredPort(
    val id: String,
    val path: String?,
)

/**
 * The installed SDK's resolved stage and versioned input and output contracts.
 *
 * @property task SDK task identity.
 * @property operation Registered action identity.
 * @property operationVersion Action contract version.
 * @property executor SDK executor identity.
 * @property tool Selected tool identity when reported.
 * @property toolContractVersion Version of the selected tool contract when reported.
 * @property profile Effective tool profile for this stage.
 * @property modelTarget Target supplying the stage model when reported.
 * @property inputs Resolved SDK input bindings.
 * @property outputs Declared SDK outputs.
 * @property location Authored source location.
 */
data class PipelineStageDetails(
    val task: String,
    val operation: String,
    val operationVersion: Int,
    val executor: String,
    val tool: String?,
    val toolContractVersion: Int?,
    val profile: String?,
    val modelTarget: String?,
    val inputs: List<PipelineSlot>,
    val outputs: List<PipelineSlot>,
    val location: PipelineSource?,
)

/**
 * A versioned input or output slot.
 *
 * @property id Declared slot address, including any repeated input index.
 * @property type SDK contract identity.
 * @property version SDK contract version when reported.
 * @property shape Native value or artefact shape.
 * @property producer Resolved upstream producer for an input.
 */
data class PipelineSlot(
    val id: String,
    val type: String,
    val version: Int?,
    val shape: String,
    val producer: PipelineProducer?,
)

/**
 * The upstream value or output selected by a binding.
 *
 * @property kind SDK producer category.
 * @property identity Producer address within that category.
 * @property outputId Specific output selected from the producer when applicable.
 */
data class PipelineProducer(
    val kind: String,
    val identity: String,
    val outputId: String?,
)

/**
 * Original authored location in the SDK's coordinate system.
 *
 * @property file Source path reported by the SDK.
 * @property line SDK source line when available.
 * @property column SDK source column when available.
 */
data class PipelineSource(
    val file: String,
    val line: Int?,
    val column: Int?,
)
