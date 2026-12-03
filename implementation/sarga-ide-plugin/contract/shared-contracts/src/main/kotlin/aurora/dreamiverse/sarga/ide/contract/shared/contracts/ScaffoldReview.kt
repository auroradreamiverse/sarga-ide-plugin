package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * The native plan manifest shown before the SDK is approved to write project files.
 *
 * @property files The reviewed file paths and digests.
 * @property registrations The reviewed module and target registrations.
 */
data class ScaffoldReview(
    val files: List<ScaffoldFileReview>,
    val registrations: List<ScaffoldRegistration>,
)
