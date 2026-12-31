package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/** Serializes registration edits across the editors' independent language-server processes. */
internal class ScaffoldModuleLock(
    private val project: Path,
) {
    fun <T> use(action: () -> T): T {
        val user = scaffoldDigest(System.getProperty("user.home").encodeToByteArray())
        val locks = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "sarga-module-locks-$user"))
        val key = scaffoldDigest(project.toUri().toASCIIString().encodeToByteArray())
        FileChannel.open(locks.resolve(key), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            val lock =
                try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
            return checkNotNull(lock) { "A module is already being created in this project. Review the files again." }
                .use { action() }
        }
    }
}
