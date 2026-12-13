package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Assume.assumeTrue
import java.awt.Container
import javax.swing.JComponent
import java.awt.GraphicsEnvironment
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import org.junit.Assert.assertThrows as expectFailure

/** Loads the installed ZIP in the IntelliJ platform fixture with an empty standalone store. */
internal class IntellijPresentationStartupTest : IntellijSdkPlatformTestCase() {
    fun testCandidateZipProvisionsPresentation() {
        val selected = System.getenv("SARGA_INTELLIJ_PRESENTATION_CANDIDATE_STORE")
        assumeTrue("Requires the packaged macOS candidate and an empty store", !selected.isNullOrBlank())
        val store = Path.of(checkNotNull(selected))
        val assets = checkNotNull(sargaPluginDirectory()).resolve("presentation")
        assertTrue(GraphicsEnvironment.isHeadless())
        assertTrue(Files.notExists(store))
        val scratch = Files.createTempDirectory("sarga-intellij-candidate").toRealPath()
        try {
            Files.createDirectories(scratch.resolve("src/main/storyboards"))
            val installer = IntellijPresentationProvisioner(assets, store)
            val installed = checkNotNull(installer.ensure(scratch))
            val release = store.resolve("releases").resolve(installed.version).resolve(installed.manifestSha256)
            assertTrue(Files.isExecutable(release.resolve("application/bin/sarga-presentation")))
            val receipt = release.resolve(PRESENTATION_RECEIPT)
            val original = Files.readAttributes(receipt, BasicFileAttributes::class.java).fileKey()
            assertEquals(installed, installer.ensure(scratch))
            assertEquals(original, Files.readAttributes(receipt, BasicFileAttributes::class.java).fileKey())
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    fun testInstalledZipProvisionsAndReadsLotusRingWithoutAnSdk() {
        val source = System.getenv("SARGA_INTELLIJ_PRESENTATION_PROJECT") ?: ""
        val store = System.getenv("SARGA_PRESENTATION_HOME") ?: ""
        assumeTrue(
            "Requires the signed macOS ZIP and a disposable empty store",
            source.isNotBlank() && store.isNotBlank(),
        )
        val assets = checkNotNull(sargaPluginDirectory()).resolve("presentation")
        assertTrue(GraphicsEnvironment.isHeadless())
        assertTrue(TrustedProjects.isProjectTrusted(project))
        assertTrue(Files.isRegularFile(assets.resolve("trust.json")))
        assertNull(System.getenv("SARGA_HOME"))
        assertNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val scratch = Files.createTempDirectory("sarga-presentation-zip-").toRealPath()
        val authored = Path.of(source).toRealPath().resolve("src/main/storyboards")
        val workspace = scratch.resolve("LotusRing")
        copy(authored, workspace.resolve("src/main/storyboards"))
        val virtualRoot = checkNotNull(VfsUtil.findFile(workspace, true))
        ModuleRootModificationUtil.addContentRoot(module, virtualRoot)
        val active = Path.of(store, "active.json")
        assertFalse(Files.exists(active))
        val gallery = IntellijPresentationGallery(project)
        val windows = ToolWindowManager.getInstance(project)
        val previous = windows.getToolWindow("Sarga")
        if (previous == null) windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            interact { SargaProjectStartup().execute(project) }
            val pin = IntellijPresentationPin.read(readPresentationJson(active))
            val release = Path.of(store, "releases", pin.version, pin.manifestSha256)
            val receipt = release.resolve(PRESENTATION_RECEIPT)
            val launcher = release.resolve("application/bin/sarga-presentation")
            assertTrue(Files.isExecutable(launcher))
            val before = Files.readAttributes(receipt, BasicFileAttributes::class.java).fileKey()

            interact {
                val snapshot = checkNotNull(gallery.workspace(virtualRoot))
                assertEquals(pin.manifestSha256, snapshot.installation?.manifestDigest)
                assertEquals(true, snapshot.installation?.available)
                gallery.gallery(snapshot.workspace)
                assertTrue(FileEditorManager.getInstance(project).openFiles.any { it.name == "Storyboard Player" })
                val page =
                    requests.projectStoryboards(
                        IntellijProjectViewQuery(snapshot.workspace, target = null, cursor = null),
                    )
                assertEquals(2, page.items.size)
                val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
                val proof =
                    page.items.associate { summary ->
                        val ref = checkNotNull(summary.presentationBoard)
                        val board = requests.query<StoryboardView>(ref, SargaWorkflowServer::presentationBoard)
                        val shots = board.shots.filter { it.media.isNotEmpty() }
                        for (shot in shots) {
                            val view =
                                requests.query<PresentationViewRef>(
                                    mapOf("board" to ref, "entryId" to shot.id, "playback" to false),
                                    SargaWorkflowServer::presentationView,
                                )
                            val response =
                                http.send(
                                    HttpRequest
                                        .newBuilder(view.viewUri)
                                        .timeout(Duration.ofSeconds(5))
                                        .GET()
                                        .build(),
                                    HttpResponse.BodyHandlers.ofByteArray(),
                                )
                            assertEquals(200, response.statusCode())
                            assertTrue(
                                response
                                    .headers()
                                    .firstValue("Content-Type")
                                    .orElse("")
                                    .startsWith("image/"),
                            )
                            assertTrue(response.body().isNotEmpty())
                        }
                        ref.boardId to shots.size
                    }
                assertEquals(
                    mapOf(
                        "lotus/lotus/art-a01-lotus-ring-design/1.0.0" to 12,
                        "lotus/lotus/lotus-ring-production/1.0.0" to 14,
                    ),
                    proof,
                )
                assertEquals(pin, IntellijPresentationActivation(project).provision(workspace))
            }
            assertEquals(before, Files.readAttributes(receipt, BasicFileAttributes::class.java).fileKey())
            verifyRejections(scratch, workspace, assets, pin)
        } finally {
            if (previous == null) windows.unregisterToolWindow("Sarga")
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == virtualRoot }?.let(model::removeContentEntry)
            }
            scratch.toFile().deleteRecursively()
        }
    }

    fun testInstalledZipOpensTenaliGalleryAndExactPlayers() {
        val source = System.getenv("SARGA_INTELLIJ_TENALI")
        assumeTrue("Requires the signed macOS ZIP and the local Tenali workspace", !source.isNullOrBlank())
        val workspace = Path.of(checkNotNull(source)).toRealPath()
        val virtualRoot = checkNotNull(VfsUtil.findFile(workspace, true))
        ModuleRootModificationUtil.addContentRoot(module, virtualRoot)
        val gallery = project.service<IntellijPresentationGallery>()
        val editors = FileEditorManager.getInstance(project)
        try {
            interact {
                gallery.openWorkspace(workspace.toUri())
                gallery.openWorkspace(workspace.toUri())
                assertEquals(1, editors.openFiles.count { it.name == "Storyboard Player" })
                val snapshot = checkNotNull(gallery.workspace(virtualRoot))
                val boards = gallery.catalogue(snapshot.workspace)
                assertEquals(510, boards.size)
                val still = boards.single { it.title.contains("Box Recovery and Stone-Reveal Contacts") }
                val timed = boards.single { it.title.endsWith("— City Movement") }
                val player = editors.openFiles.single { it.name == "Storyboard Player" }
                gallery.openPlayer(checkNotNull(still.presentationBoard))
                assertSame(player, editors.openFiles.single { it.name == "Storyboard Player" })
                withContext(Dispatchers.EDT) {
                    val view = (player as SargaEditorFile).view
                    fun descendants(root: Container): Sequence<JComponent> =
                        root.components.asSequence().filterIsInstance<JComponent>().flatMap { sequenceOf(it) + descendants(it) }

                    val controls = descendants(view).first { it.actionMap.get("ArrowRight") != null }
                    fun position() = descendants(controls).filterIsInstance<JBLabel>().first { it.text.matches(Regex("[1-2] / 2")) }.text
                    assertEquals("1 / 2", position())
                    controls.actionMap.get("ArrowRight").actionPerformed(null)
                    assertEquals("2 / 2", position())
                    controls.actionMap.get("ArrowLeft").actionPerformed(null)
                    assertEquals("1 / 2", position())
                }
                gallery.openPlayer(checkNotNull(timed.presentationBoard))
                assertSame(player, editors.openFiles.single { it.name == "Storyboard Player" })
                assertFalse(editors.openFiles.any { it.name == still.title || it.name == timed.title })
            }
        } finally {
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == virtualRoot }?.let(model::removeContentEntry)
            }
        }
    }

    private fun verifyRejections(
        scratch: Path,
        workspace: Path,
        assets: Path,
        pin: IntellijPresentationPin,
    ) {
        val rejected = scratch.resolve("rejected-store")
        val installer = IntellijPresentationProvisioner(assets, rejected)
        val lock = Files.createDirectories(workspace.resolve("gradle")).resolve("presentation.lock.json")
        val unavailable = pin.copy(manifestSha256 = "f".repeat(64))
        Files.write(lock, presentationJson.writeValueAsBytes(unavailable.record()))
        val missing = expectFailure(IllegalStateException::class.java) { installer.ensure(workspace) }
        assertTrue(missing.message.orEmpty().startsWith("PRESENTATION_PIN_NOT_INSTALLED:"))
        assertTrue(missing.message.orEmpty().contains(unavailable.manifestSha256))
        assertTrue(Files.notExists(rejected))
        Files.delete(lock)

        val altered = scratch.resolve("tampered")
        copy(assets, altered)
        val codec = altered.resolve("bundle/hosts/macos-arm64/application/libexec/media/ffmpeg")
        java.io.RandomAccessFile(codec.toFile(), "rw").use { file ->
            val initial = file.readUnsignedByte()
            file.seek(0)
            file.writeByte(initial xor 1)
        }
        val invalid =
            expectFailure(IllegalStateException::class.java) {
                IntellijPresentationProvisioner(altered, rejected).ensure(workspace)
            }
        assertTrue(invalid.message.orEmpty().startsWith("PRESENTATION_BUNDLE_INVALID:"))
        assertTrue(invalid.message.orEmpty().contains("ffmpeg"))
        assertTrue(Files.notExists(rejected.resolve("active.json")))
    }

    private fun copy(
        source: Path,
        destination: Path,
    ) {
        Files.walk(source).use { paths ->
            paths.forEach { path ->
                val target = destination.resolve(source.relativize(path))
                if (Files.isDirectory(path)) Files.createDirectories(target) else Files.copy(path, target)
            }
        }
    }
}
