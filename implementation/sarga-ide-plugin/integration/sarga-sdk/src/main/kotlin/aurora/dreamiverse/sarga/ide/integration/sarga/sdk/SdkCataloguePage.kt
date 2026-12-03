package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper

/**
 * Validates the pagination envelope shared by the SDK's public catalogues.
 *
 * @property rows The native records for the requested page.
 * @property pageCount The number of pages in the selected catalogue.
 * @property totalCount The number of records across those pages.
 */
internal data class SdkCataloguePage(
    val rows: List<JsonNode>,
    val pageCount: Int,
    val totalCount: Long,
) {
    companion object {
        const val PAGE_SIZE = 25
        private val json = ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

        fun read(
            output: String,
            page: Int,
            message: String,
        ): SdkCataloguePage {
            val document =
                try {
                    json.readTree(output)
                } catch (failure: JsonProcessingException) {
                    throw IllegalArgumentException(message, failure)
                }
            require(document?.isObject == true) { message }
            val total = document.path("totalCount")
            require(total.isIntegralNumber && total.canConvertToLong() && total.longValue() >= 0L) { message }
            val totalCount = total.longValue()
            val pages = if (totalCount == 0L) 0L else (totalCount - 1L) / PAGE_SIZE + 1L
            val rows = document.path("rows")
            val offset = (page - 1L) * PAGE_SIZE
            val expectedRows = (totalCount - offset).coerceIn(0L, PAGE_SIZE.toLong())
            require(
                document.path("page").matches(page.toLong()) &&
                    document.path("pageSize").matches(PAGE_SIZE.toLong()) &&
                    pages <= Int.MAX_VALUE && document.path("pageCount").matches(pages) &&
                    rows.isArray && rows.size().toLong() == expectedRows,
            ) { message }
            return SdkCataloguePage(rows.toList(), pages.toInt(), totalCount)
        }

        private fun JsonNode.matches(expected: Long): Boolean =
            isIntegralNumber && canConvertToLong() && longValue() == expected
    }
}
