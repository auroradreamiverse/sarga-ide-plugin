package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Pins a debugger's native-to-authored location mapping to the exact built artefact. */
data class DebugSourceMapping(val buildIdentity: String, val native: SourceSpan, val authored: SourceSpan)
