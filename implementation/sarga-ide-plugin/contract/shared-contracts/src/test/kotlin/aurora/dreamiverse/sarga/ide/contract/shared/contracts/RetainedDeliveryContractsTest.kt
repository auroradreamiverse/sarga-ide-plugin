package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RetainedDeliveryContractsTest {
    @TempDir
    lateinit var root: Path
    private val wire = Gson()

    @Test
    fun reopensTheLocalCoursePublicationWithItsReviewedPackageIdentity() {
        val plan = courseExportPlan()
        val journal =
            NativeDeliveryReceipt(
                "delivery.a2779bcccb6315f6fe8113a1b49a329df77d232a209e85461eeacd7cc9e2ba8f",
                "vinyasa-delivery-896774990dcc",
                "3490aefe9d12462b0aec16b92160a6969392408f42eb0c16cd4f1c830321cb30",
                root
                    .resolve(
                        "local-export/delivery.a2779bcccb6315f6fe8113a1b49a329df77d232a209e85461eeacd7cc9e2ba8f",
                    ).toUri(),
            )
        val published = DeliveryReceipt(plan, "published", null, emptyList(), emptyList(), journal)
        val result = wire.fromJson(wire.toJson(published), DeliveryReceipt::class.java)
        val selected = checkNotNull(result.plan.native)
        val exact = selected.packages.single()
        val receipt = checkNotNull(result.native)
        assertEquals("published", result.status)
        assertEquals(plan.request.actionId, selected.actionId)
        assertEquals("jvm", selected.variantId)
        assertEquals(plan.native?.id, selected.id)
        assertEquals(plan.approvalFingerprint, result.plan.approvalFingerprint)
        assertEquals(plan.request.channelId, result.plan.channel.id)
        assertEquals("local", result.plan.channel.kind)
        assertEquals(plan.channel.requirementsRevision, result.plan.channel.requirementsRevision)
        assertTrue(exact.format in result.plan.channel.formats)
        assertEquals("plan.jar", exact.artifactName)
        val input =
            result.plan.request.outputs
                .single()
        assertEquals(input.receiptId, exact.receiptId)
        assertEquals(input.identity, exact.digest)
        assertEquals(journal.id, receipt.id)
        assertEquals(journal.idempotencyKey, receipt.idempotencyKey)
        assertEquals(journal.providerReceiptId, receipt.providerReceiptId)
        assertEquals(receipt.id, Path.of(checkNotNull(receipt.destination)).fileName.toString())
    }

    @Test
    fun keepsTheCoursePatchBaseSeparateFromTheVerifiedContentBytes() {
        val content = root.resolve("course-map-content.zip")
        ZipOutputStream(Files.newOutputStream(content)).use { zip ->
            zip.putNextEntry(ZipEntry("Content/Maps/course-map.json"))
            zip.write(
                """{"map":"Course","spawn":"StarterGate","checkpoints":["Tee","Fairway","Green"]}""".toByteArray(),
            )
            zip.closeEntry()
        }
        val baseFile = Files.writeString(root.resolve("course-release.json"), """{"client":"course","version":"1.0"}""")
        val patchFile = Files.writeString(root.resolve("course-patch.json"), """{"client":"course","version":"1.1"}""")
        val expectedBase = DeliveryBaseBuild("course-release", DeliveryBuildIdentity("course", "course-1.0", "1.0"))
        val installableChunk =
            DeliveryContentEntry("maps", "course-map", digest(content), Files.size(content), listOf("course-map-base"))
        val patch =
            DeliveryPackageManifest(
                1,
                "course-patch",
                digest(patchFile),
                "platformPatch",
                ":course",
                DeliveryBuildIdentity("course", "course-1.1", "1.1"),
                expectedBase,
                listOf(installableChunk),
                digest(baseFile),
            )
        val restored = wire.fromJson(wire.toJson(patch), DeliveryPackageManifest::class.java)
        val base = checkNotNull(restored.base)
        val chunk = restored.content.single()
        assertEquals(1, restored.schemaVersion)
        assertEquals("course-patch", restored.receiptId)
        assertEquals("platformPatch", restored.kind)
        assertEquals(":course", restored.targetId)
        assertEquals(digest(patchFile), restored.digest)
        assertEquals(digest(baseFile), restored.baseDigest)
        assertEquals("course-release", base.receiptId)
        assertEquals(restored.identity.clientId, base.identity.clientId)
        assertEquals("course-1.0", base.identity.buildId)
        assertEquals("1.0", base.identity.version)
        assertEquals("1.1", restored.identity.version)
        assertNotEquals(restored.identity.buildId, base.identity.buildId)
        assertEquals("maps", chunk.chunkId)
        assertEquals("course-map", chunk.receiptId)
        assertEquals(digest(content), chunk.digest)
        assertEquals(Files.size(content), chunk.byteSize)
        assertEquals(listOf("course-map-base"), chunk.dependencies)
        assertNotEquals(chunk.digest, restored.baseDigest)
    }

    @Test
    fun preservesTheSdkRecoveryOperationAndInputs() {
        val resolution =
            DiagnosticResolution(
                "sarga.project-initializer",
                "project.declarations.publish",
                mapOf(
                    "kind" to "publishDeclarations",
                    "sourcePath" to "<workspace-relative declaration file>",
                    "expectedDigest" to "<SHA-256 of the declaration file>",
                ),
                sdkOperation = "project.plan",
            )
        val response =
            Diagnostic(
                "PROJECT_DECLARATIONS_REQUIRED",
                "error",
                "Publish an authored project declaration using project.plan (publishDeclarations) and reviewed project.apply.",
                null,
                null,
                null,
                category = "missingPrerequisite",
                resolution = resolution,
            )
        val restored = wire.fromJson(wire.toJson(response), Diagnostic::class.java)
        val next = checkNotNull(restored.resolution)
        assertEquals("PROJECT_DECLARATIONS_REQUIRED", restored.code)
        assertEquals("missingPrerequisite", restored.category)
        assertEquals("sarga.project-initializer", next.ownerId)
        assertEquals("project.declarations.publish", next.actionId)
        assertEquals("project.plan", next.sdkOperation)
        assertEquals("publishDeclarations", next.requiredSelection["kind"])
        assertEquals(setOf("sourcePath", "kind", "expectedDigest"), next.requiredSelection.keys)
        assertNull(next.gradleTask)
        assertNull(next.sdkArguments)
    }

    private fun courseExportPlan(): DeliveryPlan {
        val target =
            TargetRef(
                WorkspaceRef("Course", root.toUri(), 1),
                ":",
                "course",
                "sarga",
                "13e64c5c7eb82cfdcb0666b750923a0f9f8b4e8afb6246edd08139952170f58b",
                SourceDialect.KOTLIN,
            )
        val archive =
            ArtefactRef(
                root.resolve("plan.jar").toUri(),
                "sarga-plan-archive",
                "cfc7a8a05f3b368048463c87fc9401c760018145d6e27687e4d836827664ddd4",
                target,
                null,
                null,
                receiptId = "6ebcadaa-c5cc-4c22-b526-427e4ab87e29.package",
            )
        val channel =
            DeliveryChannel(
                "course-local",
                "local",
                "Course local export",
                target,
                CapabilitySet(
                    setOf("export"),
                    emptyMap(),
                    "9552138bff514a1a25f160261048a643ad9c43bbe164dc3f8a698969d2c89215",
                ),
                setOf(archive.format),
                root.resolve("local-export").toUri(),
                listOf("export"),
                requirementsRevision = "6cb763d3341a8ae7fac15cd8a6da5c5b15306a90fc23893bea0dee83f863402a",
            )
        val revision = "c04a297842372a1e7b5fa99820f2eb0b1ea702bc57c051df275e17954c670304"
        return DeliveryPlan(
            DeliveryRequest(target, channel.id, listOf(archive), "export"),
            channel,
            revision,
            emptyList(),
            revision,
            NativeDeliveryPlan(
                "2054f6782d56629e87bfceb3fc091a673eca45f91e6aefef654e07115e95339a",
                "export",
                "jvm",
                listOf(DeliveryPackage(checkNotNull(archive.receiptId), archive.identity, archive.format, "plan.jar")),
            ),
        )
    }

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
}
