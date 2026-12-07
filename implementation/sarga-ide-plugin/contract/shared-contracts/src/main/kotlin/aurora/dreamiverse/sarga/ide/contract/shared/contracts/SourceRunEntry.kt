package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Binds a published operation selector to the declaration resolved by the SDK.
 *
 * @property selector SDK task identity used by the compiled plan archive.
 * @property className Qualified class verified by the SDK navigation result.
 * @property declaration Exact source and range of the matching declaration.
 * @property planEntry Whether this declaration is the operation's executable plan entry.
 * @property operationSource Whether this declaration is the operation's authored component, assembly or class.
 * @property launchable Whether the published operation has a plan entry the SDK can package.
 * @property instanceId Authored model instance selected by the published operation.
 */
data class SourceRunEntry(
    val selector: String,
    val className: String,
    val declaration: SourceSpan,
    val planEntry: Boolean,
    val operationSource: Boolean,
    val launchable: Boolean,
    val instanceId: String? = null,
)
