package aurora.dreamiverse.sarga.ide.adapter.intellij

internal enum class IntellijExecutionAction(
    val id: String,
    val kind: Kind,
) {
    BUILD("build.target", Kind.BUILD),
    BUILD_OWNER("build.owning-target", Kind.BUILD),
    CHOOSE_BUILD("build.choose-action", Kind.BUILD),
    BUILD_GAME("game.build", Kind.BUILD),
    PACKAGE_GAME("game.package", Kind.BUILD),
    DESTINATION("game.destination", Kind.DESTINATION),
    RUN_GAME("game.run", Kind.START),
    BUILD_RUN_ENTRY("source.build-run-entry", Kind.START),
    RUN_DECLARED_OPERATION("source.run-declared-operation", Kind.START),
    DEBUG_GAME("game.debug", Kind.DEBUG),
    DEBUG_ENTRY("source.debug-entry", Kind.DEBUG),
    RUN_SAVED_BUILD("run.saved-build", Kind.SAVED),
    RUN_SOURCE_BUILD("source.run-saved-build", Kind.SAVED),
    RUN_ENTRY("source.run-entry", Kind.SAVED),
    ATTACH("run.attach", Kind.CONTROL),
    DETACH("run.detach", Kind.CONTROL),
    STOP("run.stop", Kind.CONTROL),
    RESTART("run.restart", Kind.CONTROL),
    LOGS("run.logs", Kind.LOGS),
    OPERATION_LOGS("operation.logs", Kind.LOGS),
    PROGRESS("operation.progress", Kind.PROGRESS),
    CANCEL("operation.cancel", Kind.CANCEL),
    ;

    enum class Kind { BUILD, DESTINATION, START, DEBUG, SAVED, CONTROL, LOGS, PROGRESS, CANCEL }

    companion object {
        fun forId(id: String): IntellijExecutionAction? = entries.firstOrNull { it.id == id }
    }
}
