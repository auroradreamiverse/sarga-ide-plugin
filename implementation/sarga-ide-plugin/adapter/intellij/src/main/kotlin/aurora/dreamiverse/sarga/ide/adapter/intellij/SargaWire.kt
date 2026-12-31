package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.TypeAdapter
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import org.eclipse.lsp4j.jsonrpc.json.adapters.EnumTypeAdapter
import java.time.Duration

internal val wireJson =
    GsonBuilder()
        .registerTypeAdapterFactory(EnumTypeAdapter.Factory())
        .registerTypeAdapter(
            Duration::class.java,
            object : TypeAdapter<Duration>() {
                override fun write(
                    writer: JsonWriter,
                    value: Duration,
                ) {
                    writer.value(value.toString())
                }

                override fun read(reader: JsonReader): Duration = Duration.parse(reader.nextString())
            }.nullSafe(),
        ).create()

internal inline fun <reified T> decode(json: JsonElement): T = wireJson.fromJson(json, object : TypeToken<T>() {}.type)

internal data class SargaProgress(
    val stage: String,
    val progress: Int?,
    val outputs: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
    val snapshot: JsonElement?,
    val phase: OperationPhase? = null,
    val operationId: String? = null,
    val sequence: Long? = null,
    val detail: String? = null,
    val elapsed: Duration? = null,
)
