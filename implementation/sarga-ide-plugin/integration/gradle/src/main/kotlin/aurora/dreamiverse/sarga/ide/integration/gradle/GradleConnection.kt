package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

interface GradleConnection : AutoCloseable {
    fun model(workspace: WorkspaceRef): Operation<GradleBuildModel>
    fun validate(request: GradleTaskRequest): Result<Unit>
    fun invoke(request: GradleTaskRequest): Operation<BuildOutput>
}
