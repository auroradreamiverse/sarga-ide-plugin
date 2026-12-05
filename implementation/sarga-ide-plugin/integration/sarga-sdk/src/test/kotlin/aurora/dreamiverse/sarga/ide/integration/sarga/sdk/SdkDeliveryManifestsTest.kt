package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPackage
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SdkDeliveryManifestsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun preservesApplicationPatchAndOptionalContentEvidenceFromTheSdkReview() {
        val chunk = packagedCourseChunk()
        val base = digest("course-release-1".toByteArray())
        val release = manifest(chunk, "application", "1.0", null)
        val patch = manifest(chunk, "platformPatch", "1.1", base)
        val content = manifest(chunk, "optionalContent", "1.2", base)
        val packages = listOf(chunk) + listOf(release, patch, content).map(::packageOf)
        val reviewed = reply(release, patch, content).deliveryManifests(":course", packages)

        assertEquals(listOf("application", "platformPatch", "optionalContent"), reviewed.map { it.kind })
        assertEquals(listOf("1.0", "1.1", "1.2"), reviewed.map { it.identity.version })
        assertEquals(listOf(null, "course-release", "course-release"), reviewed.map { it.base?.receiptId })
        assertEquals(listOf(null, base, base), reviewed.map { it.baseDigest })
        assertEquals(listOf("1.0", "1.0"), reviewed.mapNotNull { it.base?.identity?.version })
        assertEquals(setOf(chunk.digest), reviewed.flatMap { it.content }.map { it.digest }.toSet())
        assertEquals(
            Files.size(root.resolve(chunk.artifactName)),
            reviewed
                .last()
                .content
                .single()
                .byteSize,
        )
        assertEquals(
            listOf("course-map-base"),
            reviewed
                .last()
                .content
                .single()
                .dependencies,
        )
    }

    @Test
    fun refusesManifestOrChunkEvidenceThatDiffersFromTheSelectedReceipts() {
        val chunk = packagedCourseChunk()
        val release = manifest(chunk, "application", "1.0", null)
        val selection = listOf(chunk, packageOf(release))
        val wrongChunk = chunk.copy(digest = digest("different map".toByteArray()))

        assertThrows(IllegalArgumentException::class.java) {
            reply(release).deliveryManifests(":course", listOf(wrongChunk, packageOf(release)))
        }
        assertThrows(
            IllegalArgumentException::class.java,
        ) { reply(release).deliveryManifests(":different-game", selection) }
        assertThrows(
            IllegalArgumentException::class.java,
        ) { reply(release, release).deliveryManifests(":course", selection) }
        assertThrows(IllegalArgumentException::class.java) {
            reply(release.deepCopy().put("digest", wrongChunk.digest)).deliveryManifests(":course", selection)
        }
        assertEquals(emptyList<Any>(), mapper.createObjectNode().deliveryManifests(":course", listOf(chunk)))
    }

    @Test
    fun refusesUnsupportedOrIncompleteEvidenceBeforeApproval() {
        val chunk = packagedCourseChunk()
        val release = manifest(chunk, "application", "1.0", null)
        val patch = manifest(chunk, "platformPatch", "1.1", digest("course-1.0".toByteArray()))
        val rejected =
            listOf(
                release.deepCopy().put("schemaVersion", 2),
                release.deepCopy().apply { set<ObjectNode>("schemaVersion", mapper.readTree("18446744073709551617")) },
                release.deepCopy().put("kind", "unrecognized"),
                release.deepCopy().apply { putArray("content") },
                patch.deepCopy().apply { remove("baseDigest") },
                patch.deepCopy().apply {
                    (path("content").first() as ObjectNode).put("byteSize", -1)
                },
                patch.deepCopy().apply {
                    (path("content").first() as ObjectNode).put("digest", "unknown")
                },
            )
        for (invalid in rejected) {
            assertThrows(IllegalArgumentException::class.java) {
                reply(invalid).deliveryManifests(":course", listOf(chunk, packageOf(invalid)))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["1.5", "9223372036854775808", "9007199254740992"])
    fun rejectsByteSizesThatCannotBeReadExactlyAcrossEditors(size: String) {
        val chunk = packagedCourseChunk()
        val release = manifest(chunk, "application", "1.0", null)
        val content = release.path("content").single() as ObjectNode
        content.set<ObjectNode>("byteSize", mapper.readTree(size))

        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                reply(release).deliveryManifests(":course", listOf(chunk, packageOf(release)))
            }

        assertEquals("Sarga returned an invalid content byte size.", failure.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["chunkId", "receiptId"])
    fun refusesManifestContentWithAnAmbiguousChunkOrReceipt(field: String) {
        val chunk = packagedCourseChunk()
        val release = manifest(chunk, "application", "1.0", null)
        val content = release.withArray("content")
        val second = (content.single() as ObjectNode).deepCopy()
        val other = if (field == "chunkId") "receiptId" else "chunkId"
        second.put(other, "another-course-map")
        content.add(second)

        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                reply(release).deliveryManifests(":course", listOf(chunk, packageOf(release)))
            }

        assertEquals("Sarga returned an empty or ambiguous delivery content list.", failure.message)
    }

    private fun packagedCourseChunk(): DeliveryPackage {
        val file = root.resolve("course-map-content.zip")
        ZipOutputStream(Files.newOutputStream(file)).use {
            it.putNextEntry(ZipEntry("Content/Maps/course-map.json"))
            it.write("""{"map":"Course","spawn":"StarterGate","checkpoints":["Tee","Fairway","Green"]}""".toByteArray())
            it.closeEntry()
        }
        return DeliveryPackage("course-map", digest(Files.readAllBytes(file)), "zip", file.fileName.toString())
    }

    private fun manifest(
        chunk: DeliveryPackage,
        kind: String,
        version: String,
        baseDigest: String?,
    ): ObjectNode {
        val record =
            mapper
                .createObjectNode()
                .put("schemaVersion", 1)
                .put("receiptId", "course-$kind")
                .put("kind", kind)
                .put("targetId", ":course")
        identity(record.putObject("identity"), "course-$version", version)
        if (baseDigest != null) {
            identity(record.putObject("base").put("receiptId", "course-release"), "course-1.0", "1.0")
            record.put("baseDigest", baseDigest)
        }
        record
            .putArray("content")
            .addObject()
            .put("chunkId", "maps")
            .put("receiptId", chunk.receiptId)
            .put("digest", chunk.digest)
            .put("byteSize", Files.size(root.resolve(chunk.artifactName)))
            .putArray("dependencies")
            .add("course-map-base")
        return record.put("digest", digest(mapper.writeValueAsBytes(record)))
    }

    private fun identity(
        node: ObjectNode,
        build: String,
        version: String,
    ) {
        node.put("clientId", "course").put("buildId", build).put("version", version)
    }

    private fun reply(vararg manifests: ObjectNode) =
        mapper.createObjectNode().apply {
            putArray("packageManifests").addAll(manifests.toList())
        }

    private fun packageOf(record: ObjectNode): DeliveryPackage {
        val receipt = record.path("receiptId").asText()
        return DeliveryPackage(receipt, record.path("digest").asText(), DELIVERY_MANIFEST_FORMAT, "$receipt.json")
    }

    private fun digest(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private companion object {
        val mapper = ObjectMapper()
    }
}
