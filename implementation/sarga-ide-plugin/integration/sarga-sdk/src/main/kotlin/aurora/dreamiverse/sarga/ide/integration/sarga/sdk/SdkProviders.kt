package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkArtefactAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkAssetAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkBuildAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDebugAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDeliveryAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkInspectionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkLanguageAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkMediaAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkTestAccess

data class SdkProviders(
    val project: SdkProjectAccess,
    val language: SdkLanguageAccess,
    val build: SdkBuildAccess,
    val run: SdkRunAccess,
    val debug: SdkDebugAccess,
    val inspection: SdkInspectionAccess,
    val artefacts: SdkArtefactAccess,
    val pipelines: SdkPipelineAccess,
    val assets: SdkAssetAccess,
    val storyboards: SdkStoryboardAccess,
    val media: SdkMediaAccess,
    val testing: SdkTestAccess,
    val delivery: SdkDeliveryAccess,
)
