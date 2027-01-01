package aurora.dreamiverse.sarga.ide.service.project.model

import com.google.gson.JsonParser

private val structure = Regex(""""(?:[^"\\]|\\.)*"|[{}\[\]:,]""")

/** Finds the top-level tools array in an already validated JSON object. */
internal fun authoredToolArray(text: String): IntRange? {
    val tokens = structure.findAll(text).toList()
    var depth = 0
    var start: Int? = null
    var span: IntRange? = null
    for ((index, token) in tokens.withIndex()) {
        when (token.value) {
            "{", "[" -> {
                depth++
            }

            "}", "]" -> {
                depth--
                if (depth == 1 && start != null && token.value == "]") {
                    span = start..token.range.last
                    start = null
                }
            }

            else -> {
                val property = depth == 1 && token.value.startsWith('"') && tokens.getOrNull(index + 1)?.value == ":"
                if (property && JsonParser.parseString(token.value).asString == "tools") {
                    check(span == null && start == null) { "The project has duplicate tools declarations." }
                    val array = tokens.getOrNull(index + 2)
                    check(array?.value == "[") { "Tool settings must be an array." }
                    start = array.range.first
                }
            }
        }
    }
    return span
}
