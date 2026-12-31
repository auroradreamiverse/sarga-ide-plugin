package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeclaredProjectTargets
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkLanguageAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

internal class SdkProjectProvider(
    private val channel: SdkConnection,
) : SdkProjectAccess,
    SdkLanguageAccess {
    override fun declaredTargets(
        workspace: WorkspaceRef,
        dialect: SourceDialect,
    ): Result<DeclaredProjectTargets> =
        if (workspace == channel.workspace) {
            SdkDeclaredTargets(channel).read(dialect)
        } else {
            sdkFailure("sdk.workspace", "Select the active IDE workspace revision.")
        }

    override fun capabilities(target: TargetRef): Result<CapabilitySet> =
        SdkTargetCapabilities(channel).describe(target)

    override fun analyse(
        source: SourceSnapshot,
        editDocuments: List<SourceSnapshot>?,
    ): Result<AnalysisResult> =
        if ("ide" in channel.commands) {
            SdkEditorAnalysis(channel).analyse(source, editDocuments)
        } else {
            channel.unsupported("live source analysis")
        }

    override fun symbols(
        source: SourceSnapshot,
        offset: Int,
        catalogueModules: Map<String, String>,
    ): Result<SemanticContext> =
        if ("ide" in channel.commands) {
            SdkEditorCompletion(channel).symbols(source, offset, catalogueModules)
        } else {
            channel.unsupported("contextual symbol lookup")
        }

    override fun navigate(query: SourceQuery): Result<Page<SourceMatch>> =
        if ("ide" in
            channel.commands
        ) {
            SdkEditorNavigation(channel).navigate(query)
        } else {
            channel.unsupported("source navigation")
        }

    override fun edit(query: SourceQuery): Result<EditPlan> =
        if ("ide" in
            channel.commands
        ) {
            SdkEditorEdits(channel).preview(query)
        } else {
            channel.unsupported("source refactoring")
        }
}
