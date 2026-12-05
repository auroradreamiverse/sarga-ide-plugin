package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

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

internal fun authoredConverter(root: Path): Path =
    writeSdkLauncher(root, "/sdk-file-handoff.sh").also {
        Files.createFile(it.resolveSibling("authored-inspection-only"))
    }

internal fun awaitSdkDigestRead(
    thread: Thread,
    caller: String,
    method: String,
) {
    // Observe the actual file read so an editor save can overlap the digest without a production test hook.
    assertTimeoutPreemptively(Duration.ofSeconds(SDK_CONCURRENT_TEST_TIMEOUT_SECONDS)) {
        while (true) {
            val stack = thread.stackTrace
            check(thread.isAlive) { "The SDK request finished before its file read was observed." }
            if (stack.any { it.className == DigestInputStream::class.java.name } &&
                stack.any {
                    it.className == "${InstalledSdkProject::class.java.packageName}.$caller" &&
                        it.methodName == method
                }
            ) {
                break
            }
            Thread.sleep(SDK_FILE_POLL_MILLIS)
        }
    }
}

internal fun sdkFixtureDigest(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(Files.newInputStream(file), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
    return HexFormat.of().formatHex(digest.digest())
}

internal const val SDK_CONCURRENT_TEST_TIMEOUT_SECONDS = 15L
internal const val SDK_FILE_POLL_MILLIS = 2L
