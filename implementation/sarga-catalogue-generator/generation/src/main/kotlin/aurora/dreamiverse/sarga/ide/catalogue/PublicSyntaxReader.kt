package aurora.dreamiverse.sarga.ide.catalogue

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Path

/** Reads authoring sources admitted by the Sarga product module manifest. */
class PublicSyntaxReader {
    private val json = ObjectMapper()

    fun read(checkout: SargaCheckout): List<PublicDeclaration> {
        val metadata = checkout.readSource(Path.of("gradle", "product-modules.json"))
        val product = json.readTree(metadata)
        require(product.path("schemaVersion").intValue() == 1) { "Unsupported Sarga product module schema." }
        val modules = product.path("modules")
        require(modules.isArray) { "Sarga product metadata must list its modules." }
        val sources = checkout.trackedPaths()

        return KotlinAuthoringReader().use { kotlin ->
            modules.filter { it.path("authorApi").asBoolean() }.flatMap { module ->
                val project = module.string("project")
                val directory = Path.of(module.string("directory"))
                require(project.startsWith(":") && !directory.isAbsolute && directory.normalize() == directory &&
                    !directory.startsWith("..")) { "Invalid Sarga author module: $module" }

                val kotlinRoot = directory.resolve("src/main/kotlin")
                val javaRoot = directory.resolve("src/main/java")
                val kotlinDeclarations = sources
                    .filter { it.startsWith(kotlinRoot) && it.toString().endsWith(".kt") }
                    .flatMap { kotlin.read(project, it, checkout.readSource(it)) }
                val javaFiles = sources.filter { it.startsWith(javaRoot) && it.toString().endsWith(".java") }
                kotlinDeclarations + JavaAuthoringReader.read(project, javaFiles.associateWith(checkout::readSource))
            }.sortedBy(PublicDeclaration::id)
        }
    }

    private fun JsonNode.string(key: String): String {
        val field = path(key)
        require(field.isTextual && field.asText().isNotBlank()) { "Missing $key in Sarga product module: $this" }
        return field.asText()
    }
}
