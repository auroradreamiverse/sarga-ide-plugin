package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Finds and opens versioned documentation and resolves examples for clients. */
interface DocumentationPort {
    fun search(query: DocQuery): Result<Page<DocumentationEntry>>
    fun open(query: DocQuery): Result<DocumentationEntry>
    fun example(query: DocQuery, id: String): Result<ExampleRef>
    fun browse(request: DocumentationViewRequest): Operation<DocumentationView>
    fun closeView(view: DocumentationView): Result<Unit>
    fun invalidate(target: TargetRef)
}
