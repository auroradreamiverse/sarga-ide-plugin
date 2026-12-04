package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.client.execution.DebugAttachFlow
import aurora.dreamiverse.sarga.ide.client.execution.ExecutionClient
import aurora.dreamiverse.sarga.ide.client.execution.GameLaunchFlow
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDebugAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.creative.artefacts.ArtefactService
import aurora.dreamiverse.sarga.ide.service.execution.build.BuildService
import aurora.dreamiverse.sarga.ide.service.execution.debugger.DebuggerService
import aurora.dreamiverse.sarga.ide.service.execution.run.RunService
import aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection.RuntimeInspectionService
import org.eclipse.lsp4j.debug.launch.DSPLauncher
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient
import org.eclipse.lsp4j.jsonrpc.Launcher
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.system.exitProcess

object DebugAdapterMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val configuration = runCatching { DapConfiguration.fromArgs(args) }.getOrElse { failure ->
            System.err.println("Sarga debug configuration: ${failure.message ?: "invalid target"}")
            exitProcess(2)
        }
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            GradleAdapter().use { gradle ->
                SargaSdkAdapter().use { sdk ->
                    create(configuration, sdk, gradle, executor).use { server ->
                        launch(server, System.`in`, System.out, executor).startListening().get()
                    }
                }
            }
        }
    }

    internal fun create(
        configuration: DapConfiguration,
        sdk: SargaSdkAdapter,
        gradle: GradleAdapter,
        executor: ExecutorService,
        debugging: SdkDebugAccess = sdk,
    ): SargaDebugServer {
        val build = BuildService(gradle, sdk)
        val runs = RunService(sdk)
        val artefacts = object : ArtefactPort {
            override fun browse(query: ArtefactQuery) = bind(query.target) { it.browse(query) }

            override fun open(ref: ArtefactRef): Result<ArtefactView> {
                val target = ref.target ?: return Result.Failure(listOf(
                    Diagnostic("artefact.scope", "error", "Choose a target for this artefact.", null, null, null),
                ))
                return bind(target) { it.open(ref) }
            }

            private fun <T> bind(target: TargetRef, use: (ArtefactService) -> Result<T>): Result<T> =
                when (val providers = sdk.bind(target)) {
                    is Result.Failure -> providers
                    is Result.Success -> use(ArtefactService(providers.value.artefacts))
                }
        }
        val launch = GameLaunchFlow(artefacts, build, runs)
        val debug = DebugAttachFlow(launch, DebuggerService(debugging))
        val execution = ExecutionClient(build, runs, launch, debug, RuntimeInspectionService(sdk))
        return SargaDebugServer(configuration, execution, debug, sdk.capabilities(configuration.target), executor)
    }

    internal fun launch(
        server: SargaDebugServer,
        input: InputStream,
        output: OutputStream,
        executor: ExecutorService,
    ): Launcher<IDebugProtocolClient> =
        DSPLauncher.createServerLauncher(server, input, output, executor, server::requestSequence)
            .also { server.connect(it.remoteProxy) }
}
