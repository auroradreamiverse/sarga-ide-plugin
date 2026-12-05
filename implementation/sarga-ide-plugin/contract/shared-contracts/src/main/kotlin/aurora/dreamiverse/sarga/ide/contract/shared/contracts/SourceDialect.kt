package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** The one authoring syntax configured for a Sarga project. */
enum class SourceDialect(val id: String) {
    KOTLIN("kotlin"),
    JAVA("java"),
}
