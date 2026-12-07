package aurora.dreamiverse.sarga.ide.adapter.intellij

internal enum class IntellijCreativeAction(
    val id: String,
) {
    PIPELINE_INSPECT("pipeline.open-definition"),
    PIPELINE_VALIDATE("pipeline.validate"),
    PIPELINE_CONVERT("pipeline.convert"),
    PIPELINE_VIEW("pipeline.view"),
    PIPELINE_RUN("pipeline.run"),
    PIPELINE_STAGE("pipeline.run-stage"),
    PIPELINE_SOURCE_USES("pipeline.source-uses"),
    ASSET_BROWSE("asset.browse"),
    ASSET_INSPECT("asset.inspect"),
    ASSET_PREVIEW("asset.preview"),
    ASSET_DEPENDENCIES("asset.dependencies"),
    ASSET_SOURCE("asset.source"),
    ASSET_NATIVE("asset.open-native"),
    ASSET_IMPORT("asset.import"),
    ASSET_REIMPORT("asset.reimport"),
    ASSET_CONVERT("asset.convert"),
    ;

    companion object {
        fun forId(id: String): IntellijCreativeAction? = entries.firstOrNull { it.id == id }
    }
}
