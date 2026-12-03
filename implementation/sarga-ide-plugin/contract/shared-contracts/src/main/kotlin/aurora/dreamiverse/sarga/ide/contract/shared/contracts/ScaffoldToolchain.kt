package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * The release and compiler information supplied for an SDK starter's selected toolchain.
 *
 * @property sdkRevision The source revision that supplied the toolchain.
 * @property releaseDigest The SHA-256 digest of the toolchain release.
 * @property gradleVersion The Gradle version used by the starter.
 * @property compilerVersion The compiler version used by the starter.
 * @property jvmTarget The JVM target declared by the starter toolchain.
 */
data class ScaffoldToolchain(
    val sdkRevision: String,
    val releaseDigest: String,
    val gradleVersion: String,
    val compilerVersion: String,
    val jvmTarget: Int,
)
