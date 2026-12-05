package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** An exact retained build to use for native test discovery.
 *
 * @property target Target that owns the build.
 * @property build Retained build receipt and digest to verify before discovery.
 */
data class TestBuildSelection(
    val target: TargetRef,
    val build: ArtefactRef,
)
