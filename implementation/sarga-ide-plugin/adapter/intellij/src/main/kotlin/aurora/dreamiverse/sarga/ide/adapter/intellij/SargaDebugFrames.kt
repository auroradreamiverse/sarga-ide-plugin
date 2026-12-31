package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.ui.ColoredTextContainer
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import org.eclipse.lsp4j.debug.EvaluateArguments
import org.eclipse.lsp4j.debug.ScopesArguments
import org.eclipse.lsp4j.debug.StackFrame
import org.eclipse.lsp4j.debug.StackTraceArguments
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

internal class SargaExecutionStack(
    val threadId: Int, name: String, private val dap: IDebugProtocolServer,
) : XExecutionStack(name) {
    @Volatile private var top: XStackFrame? = null

    fun loadTopFrame(): CompletableFuture<Void> = requestFrames(0, 1).thenAccept { top = it.firstOrNull() }

    override fun getTopFrame(): XStackFrame? = top

    override fun computeStackFrames(firstFrameIndex: Int, container: XStackFrameContainer) {
        requestFrames(firstFrameIndex, 0).whenComplete { frames, failure ->
            if (!container.isObsolete) {
                if (failure != null) container.errorOccurred(errorText(failure))
                else container.addStackFrames(frames, true)
            }
        }
    }

    private fun requestFrames(first: Int, limit: Int): CompletableFuture<List<SargaStackFrame>> =
        dap.stackTrace(StackTraceArguments().apply { this.threadId = this@SargaExecutionStack.threadId; startFrame = first; levels = limit })
            .thenApply { reply -> reply.stackFrames.map { SargaStackFrame(threadId, it, dap) } }
}

internal class SargaStackFrame(val threadId: Int, private val frame: StackFrame, private val dap: IDebugProtocolServer) : XStackFrame() {
    override fun getEqualityObject() = frame.id

    override fun customizePresentation(component: ColoredTextContainer) {
        component.append(frame.name, com.intellij.ui.SimpleTextAttributes.REGULAR_ATTRIBUTES)
    }

    override fun getSourcePosition(): XSourcePosition? {
        val uri = frame.source?.path ?: return null
        val file = VirtualFileManager.getInstance().findFileByUrl(uri) ?: return null
        return XDebuggerUtil.getInstance().createPosition(file, (frame.line - 1).coerceAtLeast(0))
    }

    val authoredSource: VirtualFile? get() =
        sourcePosition?.file?.takeIf { frame.source?.origin == "Authored Sarga source" }

    fun locationLabel(): String =
        listOfNotNull(
            frame.source?.origin,
            frame.name,
            frame.source?.path?.let { "$it:${frame.line}" },
        ).joinToString(" · ")

    override fun computeChildren(node: XCompositeNode) {
        dap.scopes(ScopesArguments().apply { frameId = frame.id }).whenComplete { reply, failure ->
            if (node.isObsolete) return@whenComplete
            if (failure != null) {
                node.setErrorMessage(errorText(failure))
                return@whenComplete
            }
            val children = XValueChildrenList()
            reply.scopes.forEach { children.add(it.name, SargaDebugValue(null, "", it.variablesReference, dap)) }
            node.addChildren(children, true)
        }
    }

    override fun getEvaluator() = object : XDebuggerEvaluator() {
        override fun evaluate(expression: String, callback: XEvaluationCallback, position: XSourcePosition?) {
            dap.evaluate(EvaluateArguments().apply {
                this.expression = expression
                frameId = frame.id
                context = "watch"
            }).whenComplete { result, failure ->
                if (failure != null) callback.errorOccurred(errorText(failure))
                else callback.evaluated(SargaDebugValue(result.type, result.result, result.variablesReference, dap))
            }
        }
    }
}

internal class SargaDebugValue(
    private val type: String?, private val value: String, private val reference: Int, private val dap: IDebugProtocolServer,
) : XValue() {
    override fun computePresentation(node: XValueNode, place: XValuePlace) = node.setPresentation(null, type, value, reference != 0)

    override fun computeChildren(node: XCompositeNode) {
        if (reference == 0) return
        dap.variables(VariablesArguments().apply { variablesReference = reference }).whenComplete { reply, failure ->
            if (node.isObsolete) return@whenComplete
            if (failure != null) {
                node.setErrorMessage(errorText(failure))
                return@whenComplete
            }
            val children = XValueChildrenList()
            reply.variables.forEach { children.add(it.name, SargaDebugValue(it.type, it.value, it.variablesReference, dap)) }
            node.addChildren(children, true)
        }
    }
}

private fun errorText(failure: Throwable): String {
    val problem = if (failure is CompletionException) failure.cause ?: failure else failure
    return problem.cause?.message ?: problem.message ?: "Sarga debugger request failed."
}
