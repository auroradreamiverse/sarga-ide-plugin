package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Preserves the SDK selection that produced a native scaffold plan.
 *
 * @property kind The SDK creation mode for a project, module or submodule.
 * @property dialect Sarga syntax used for the created project or inherited from the current project.
 * @property starter The SDK offer used for the plan, including its toolchain and wrapper.
 * @property parentModuleId The reviewed SDK parent when creating a module or submodule.
 * @property gameSelection Exact native combination carried through the SDK plan.
 */
data class ScaffoldSelection(
    val kind: String,
    val dialect: SourceDialect,
    val starter: ScaffoldStarter,
    val parentModuleId: String?,
    val gameSelection: GameStarterSelection? = null,
)
