package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** A snapshot of the exact bytes in a file edit or native result. */
class Bytes(content: ByteArray) {
    private val content = content.copyOf()

    fun toByteArray(): ByteArray = content.copyOf()

    override fun equals(other: Any?): Boolean = other is Bytes && content.contentEquals(other.content)

    override fun hashCode(): Int = content.contentHashCode()
}
