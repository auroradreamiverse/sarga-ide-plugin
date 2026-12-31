package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result

/** Finds verified companion receipts for the same native package operation and stage. */
internal class SdkPackageCompanions(
    private val receipts: SdkSavedReceipts,
) {
    fun include(
        scope: SdkBuildScope,
        packageView: ArtefactView,
    ): Result<ArtefactView> {
        val parent = packageView.ref
        val operation = parent.nativeOperationId
        val stage = packageView.metadata["stageId"]
        if (packageView.metadata["nativeKind"] != "Unreal build receipt" || operation == null || stage == null) {
            return Result.success(packageView)
        }
        val query =
            ArtefactQuery(checkNotNull(parent.target), null, null, null, operationId = operation, stageId = stage)
        return when (val children = companions(scope, query, checkNotNull(parent.receiptId))) {
            is Result.Failure -> {
                children
            }

            is Result.Success -> {
                Result.success(
                    packageView.copy(entries = (packageView.entries + children.value).distinct()),
                )
            }
        }
    }

    private fun companions(
        scope: SdkBuildScope,
        query: ArtefactQuery,
        parent: String,
    ): Result<List<ArtefactRef>> {
        val found = mutableListOf<ArtefactRef>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        var revision: String? = null
        do {
            when (val page = receipts.list(scope, query.copy(cursor = cursor), emptyList())) {
                is Result.Failure -> {
                    return page
                }

                is Result.Success -> {
                    val current = page.value.revision
                    require(revision == null || revision == current) {
                        "Sarga changed the package inventory during discovery."
                    }
                    revision = current
                    found +=
                        page.value.items
                            .filter { related(it, query, parent) }
                            .map { it.ref }
                    cursor = page.value.next
                }
            }
            require(cursor == null || seen.add(cursor)) { "The SDK repeated its package inventory cursor." }
        } while (cursor != null)
        return Result.success(found)
    }

    private fun related(
        view: ArtefactView,
        query: ArtefactQuery,
        parent: String,
    ): Boolean {
        val sameOperation = view.ref.nativeOperationId == query.operationId && view.metadata["stageId"] == query.stageId
        val packageOutput = view.ref.format in contentFormats && parent in view.dependencyReceiptIds
        return sameOperation && view.metadata["availability"] == "current" &&
            (packageOutput || view.ref.format == BUILD_LOG)
    }

    private companion object {
        val contentFormats = setOf("unreal-cooked-file", "unreal-symbols", DELIVERY_MANIFEST_FORMAT)
        const val BUILD_LOG = "unreal-build-log"
    }
}
