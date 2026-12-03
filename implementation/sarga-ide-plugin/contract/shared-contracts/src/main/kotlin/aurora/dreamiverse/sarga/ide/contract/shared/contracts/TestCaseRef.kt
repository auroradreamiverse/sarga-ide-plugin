package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies a discoverable case, suite, target and native role requirements. */
data class TestCaseRef(
    val id: String,
    val suite: String,
    val target: TargetRef,
    val roles: List<String>,
    val source: SourceSpan?,
    val gradleTask: String? = null,
    /** Native catalogue constraints for this case when it was discovered through the SDK. */
    val native: NativeTestCase? = null,
)
