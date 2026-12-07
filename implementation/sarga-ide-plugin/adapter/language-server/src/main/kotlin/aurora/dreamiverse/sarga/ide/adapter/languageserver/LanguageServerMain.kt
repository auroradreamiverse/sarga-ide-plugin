package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParseException
import com.google.gson.TypeAdapter
import com.google.gson.TypeAdapterFactory
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import org.eclipse.lsp4j.jsonrpc.Launcher
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.system.exitProcess

object LanguageServerMain {
    @JvmStatic
    fun main(args: Array<String>) {
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            SargaClientComposition().use { clients ->
                SargaLanguageServer(clients, executor, ::exitProcess).use { server ->
                    launch(server, System.`in`, System.out, executor).startListening().get()
                }
            }
        }
    }

    internal fun launch(
        server: SargaLanguageServer,
        input: InputStream,
        output: OutputStream,
        executor: ExecutorService,
    ): Launcher<SargaProtocolClient> =
        Launcher
            .Builder<SargaProtocolClient>()
            .setLocalServices(
                listOf(
                    server,
                    server.workflows,
                    server.mediaReviews,
                    server.testBuilds,
                    server.delivery,
                    server.authoring,
                ),
            ).setRemoteInterface(SargaProtocolClient::class.java)
            .setClassLoader(SargaProtocolClient::class.java.classLoader)
            .setInput(input)
            .setOutput(output)
            .setExecutorService(executor)
            .configureGson(::configureSargaJson)
            .create().also { server.connect(it.remoteProxy) }
}

internal fun configureSargaJson(builder: GsonBuilder) {
    builder.registerTypeAdapterFactory(LaunchArtefactWireDefaults)
    builder.registerTypeAdapter(
        SourceDialect::class.java,
        object : TypeAdapter<SourceDialect>() {
            override fun write(
                output: JsonWriter,
                value: SourceDialect,
            ) {
                output.value(value.name)
            }

            override fun read(input: JsonReader): SourceDialect {
                val value = input.nextString()
                val dialect =
                    value.toIntOrNull()?.let { SourceDialect.entries.getOrNull(it) }
                        ?: SourceDialect.entries.firstOrNull { it.name == value }
                return dialect ?: throw JsonParseException("Unknown Sarga project dialect.")
            }
        }.nullSafe(),
    )
    builder.registerTypeAdapter(
        Duration::class.java,
        object : TypeAdapter<Duration>() {
            override fun write(
                output: JsonWriter,
                value: Duration,
            ) {
                output.value(value.toString())
            }

            override fun read(input: JsonReader): Duration = Duration.parse(input.nextString())
        }.nullSafe(),
    )
}

/** Restores the empty destination list on launch receipts saved before the field was added. */
private object LaunchArtefactWireDefaults : TypeAdapterFactory {
    override fun <T> create(
        gson: Gson,
        type: TypeToken<T>,
    ): TypeAdapter<T>? {
        if (type.rawType != LaunchArtefact::class.java) return null
        val delegate = gson.getDelegateAdapter(this, type)
        val elements = gson.getAdapter(JsonElement::class.java)
        return object : TypeAdapter<T>() {
            override fun read(input: JsonReader): T {
                val artefact = elements.read(input).asJsonObject
                val destinations = artefact.get("destinationKinds")
                if (destinations == null || destinations.isJsonNull) {
                    artefact.add("destinationKinds", JsonArray())
                }
                return delegate.fromJsonTree(artefact)
            }

            override fun write(
                output: JsonWriter,
                value: T,
            ) = delegate.write(output, value)
        }.nullSafe()
    }
}
