package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import java.nio.file.Files
import java.nio.file.Path

internal fun writeSdkLauncher(
    root: Path,
    resource: String,
): Path {
    val directory = Files.createDirectory(root.resolve("sdk-launcher"))
    val installed = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
    Files.writeString(directory.resolve("installed-sdk"), Path.of(installed).toRealPath().toString())
    val launcher = directory.resolve("sarga")
    val script = checkNotNull(InstalledSdkProject::class.java.getResourceAsStream(resource))
    script.use { Files.copy(it, launcher) }
    check(launcher.toFile().setExecutable(true))
    return launcher
}
