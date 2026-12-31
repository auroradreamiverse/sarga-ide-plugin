package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectType
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat

private const val SCHEMA_VERSION = 1
private const val MAX_RESOURCE_BYTES = 256 * 1024

internal class ScaffoldCatalogue private constructor(
    private val types: List<ScaffoldProjectType>,
    private val layouts: Map<Pair<String, String>, ScaffoldLayoutDefinition>,
    private val shared: List<ScaffoldLayoutDefinition>,
    private val revision: String,
    private val resources: Map<String, ByteArray>,
) {
    fun resource(path: String): ByteArray = resources.getValue(path).copyOf()

    fun projectTypes() = ScaffoldProjectCatalogue(revision, types, shared.map { it.option() })

    fun resolve(
        type: String,
        layout: String,
    ): ScaffoldLayoutDefinition =
        checkNotNull(layouts[type to layout]) { "Layout '$layout' is not registered for project type '$type'." }

    fun sharedLayout(id: String): ScaffoldLayoutDefinition =
        checkNotNull(shared.firstOrNull { it.id == id }) { "Shared module layout '$id' is unavailable." }

    companion object {
        fun bundled(): ScaffoldCatalogue =
            read { name ->
                ScaffoldCatalogue::class.java
                    .getResourceAsStream("/scaffolding/$name")
                    ?.use { it.readNBytes(MAX_RESOURCE_BYTES + 1) }
            }

        fun read(resource: (String) -> ByteArray?): ScaffoldCatalogue {
            val files = CatalogueResources(resource)
            val index = files.yaml("catalogue.yaml")
            index.enforce("schemaVersion", "projectTypes", "sharedModuleLayouts")
            require(index.revision("schemaVersion") == SCHEMA_VERSION) { "Unsupported scaffold catalogue schema." }
            val layouts = linkedMapOf<Pair<String, String>, ScaffoldLayoutDefinition>()
            val types =
                index
                    .entries("projectTypes")
                    .map { type ->
                        type.enforce("id", "label", "layouts")
                        val id = scaffoldId(type.text("id"))
                        val options =
                            type.entries("layouts").map { entry ->
                                entry.enforce("id", "label", "definition")
                                val layout = files.layout(entry.text("definition"))
                                require(
                                    layout.id == scaffoldId(entry.text("id")),
                                ) { "Scaffold layout ID differs from its definition." }
                                require(
                                    layouts.putIfAbsent(id to layout.id, layout) == null,
                                ) { "Duplicate layout '${layout.id}' in '$id'." }
                                layout.option(entry.text("label"))
                            }
                        require(options.isNotEmpty()) { "Project type '$id' has no layouts." }
                        ScaffoldProjectType(id, type.text("label"), options)
                    }.unique("project type IDs", ScaffoldProjectType::id)
            require(types.isNotEmpty()) { "The scaffold catalogue has no project types." }
            val shared =
                index
                    .texts(
                        "sharedModuleLayouts",
                    ).map(files::layout)
                    .unique("shared layouts", ScaffoldLayoutDefinition::id)
            val resources = files.snapshot()
            return ScaffoldCatalogue(types, layouts, shared, files.revision(), resources)
        }
    }
}

private class CatalogueResources(
    private val read: (String) -> ByteArray?,
) {
    private val loaded = sortedMapOf<String, ByteArray>()

    fun yaml(name: String): ScaffoldYaml = ScaffoldYaml.parse(name, bytes(name))

    fun layout(path: String): ScaffoldLayoutDefinition {
        val name = scaffoldRelative(path)
        require(name.startsWith("layouts/") && name.endsWith(".yaml")) {
            "A scaffold layout must reference bundled layout YAML."
        }
        return readLayout(yaml(name), ::checkTemplate)
    }

    private fun checkTemplate(path: String): String {
        val name = scaffoldRelative(path)
        require(name.startsWith("templates/")) { "A scaffold template must reference the bundled template directory." }
        bytes(name)
        return name
    }

    private fun bytes(name: String): ByteArray =
        loaded.getOrPut(name) {
            val data = checkNotNull(read(name)) { "Scaffold resource '$name' is missing." }
            require(
                data.isNotEmpty() && data.size <= MAX_RESOURCE_BYTES,
            ) { "Scaffold resource '$name' has an invalid size." }
            data.copyOf()
        }

    fun snapshot(): Map<String, ByteArray> {
        (scaffoldWrapperFiles + "gradle/wrapper/gradle-wrapper.jar.sha256").forEach { bytes("wrapper/$it") }
        for (dialect in listOf("java", "kotlin")) {
            for (name in listOf("StarterModel", "StarterCheck")) bytes("templates/$name-$dialect.sarga.template")
        }
        return loaded.toMap()
    }

    fun revision(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for ((path, bytes) in loaded) {
            for (field in listOf(path.encodeToByteArray(), bytes)) {
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(field.size).array())
                digest.update(field)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }
}
