package aurora.dreamiverse.sarga.ide.service.execution.build

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkBuildAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

/** Routes approved Sarga builds to the selected SDK or declared Gradle task. */
class BuildService(
    private val gradle: GradleAccess,
    private val sdk: SdkBuildAccess,
) : BuildPort {
    private val route = BuildRoute()

    override fun actions(
        target: TargetRef,
        destinationId: String?,
    ) = sdk.actions(target, destinationId)

    override fun validate(request: BuildRequest): Result<List<Diagnostic>> =
        when (val choice = route.gradleRequest(request)) {
            is Result.Failure -> {
                choice
            }

            is Result.Success -> {
                val task = choice.value
                if (task == null) {
                    sdk.check(request)
                } else {
                    when (val result = gradle.validateTask(task)) {
                        is Result.Failure -> result
                        is Result.Success -> Result.success(emptyList())
                    }
                }
            }
        }

    override fun build(request: BuildRequest): Operation<BuildOutput> =
        when (val choice = route.gradleRequest(request)) {
            is Result.Failure -> {
                BuildOperation.rejected(request.action, choice)
            }

            is Result.Success -> {
                val task = choice.value
                if (task == null) {
                    BuildOperation(request, sdk.build(request), route)
                } else {
                    when (val publication = sdk.prepareGradlePublication(task.target)) {
                        is Result.Failure -> BuildOperation.rejected(request.action, publication)
                        is Result.Success -> BuildOperation(request, gradle.invoke(task), route)
                    }
                }
            }
        }
}
