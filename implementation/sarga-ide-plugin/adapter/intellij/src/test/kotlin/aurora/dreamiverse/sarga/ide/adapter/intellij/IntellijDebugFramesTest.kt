package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import org.eclipse.lsp4j.debug.EvaluateArguments
import org.eclipse.lsp4j.debug.EvaluateResponse
import org.eclipse.lsp4j.debug.Scope
import org.eclipse.lsp4j.debug.ScopesArguments
import org.eclipse.lsp4j.debug.ScopesResponse
import org.eclipse.lsp4j.debug.Source
import org.eclipse.lsp4j.debug.StackFrame
import org.eclipse.lsp4j.debug.StackTraceArguments
import org.eclipse.lsp4j.debug.StackTraceResponse
import org.eclipse.lsp4j.debug.Variable
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.VariablesResponse
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import javax.swing.Icon

class IntellijDebugFramesTest : BasePlatformTestCase() {
    fun testStackLoadsOneTopFrameAndPagesTheRemainingFramesForTheSameThread() {
        val dap = PausedDebugger()
        val authored = myFixture.addFileToProject("Beacon.sarga", "fun update() {\n    pulse()\n}\n").virtualFile
        val top = frame(17, "update", authored.url)
        val next = frame(18, "tick", null)
        dap.stack.complete(StackTraceResponse().apply { stackFrames = arrayOf(top) })
        val stack = SargaExecutionStack(4, "Game thread", dap)
        stack.loadTopFrame().join()

        assertEquals(17, stack.getTopFrame()?.equalityObject)
        val position = checkNotNull(stack.getTopFrame()?.sourcePosition)
        assertEquals(authored, position.file)
        assertEquals(1, position.line)
        dap.stack = CompletableFuture.completedFuture(StackTraceResponse().apply { stackFrames = arrayOf(next) })
        val remaining = StackPresentation()
        stack.computeStackFrames(1, remaining)
        assertEquals(listOf(Triple(4, 0, 1), Triple(4, 1, 0)), dap.stackRequests)
        assertEquals(listOf(18), remaining.frames.map { it.equalityObject })
        assertNull(remaining.frames.single().sourcePosition)
    }

    fun testEmptyStackAndUnavailableSourceDoNotInventSourceLocations() {
        val dap = PausedDebugger()
        val stack = SargaExecutionStack(4, "Game thread", dap)
        dap.stack.complete(StackTraceResponse().apply { stackFrames = emptyArray() })
        stack.loadTopFrame().join()
        assertNull(stack.getTopFrame())
        val missing = SargaStackFrame(4, frame(17, "update", "file:///missing/Beacon.sarga"), dap)
        assertNull(missing.getSourcePosition())
    }

    fun testClosingTheStackBeforeResponseDoesNotShowOldFramesOrError() {
        val dap = PausedDebugger()
        val stack = SargaExecutionStack(4, "Game thread", dap)
        val closed = StackPresentation()
        stack.computeStackFrames(0, closed)
        closed.closed = true
        dap.stack.complete(StackTraceResponse().apply { stackFrames = arrayOf(frame(17, "update", null)) })
        assertTrue(closed.frames.isEmpty())
        assertNull(closed.problem)

        dap.stack = CompletableFuture()
        val live = StackPresentation()
        stack.computeStackFrames(0, live)
        dap.stack.completeExceptionally(IllegalStateException("Frame unavailable after resume"))
        assertEquals("Frame unavailable after resume", live.problem)
        assertTrue(live.frames.isEmpty())
    }

    fun testLocalsAndWatchKeepTheExactFrameAndNativeVariablesReference() {
        val dap = PausedDebugger()
        val stack = SargaStackFrame(4, frame(17, "update", null), dap)
        val scope = ChildPresentation()
        stack.computeChildren(scope)
        assertEquals(listOf(17), dap.scopeRequests)
        dap.scopes.complete(
            ScopesResponse().apply {
                scopes =
                    arrayOf(
                        Scope().apply {
                            name = "Locals"
                            variablesReference = 24
                        },
                    )
            },
        )
        assertEquals("Locals", scope.children.getName(0))
        val locals = ChildPresentation()
        scope.children.getValue(0).computeChildren(locals)
        assertEquals(listOf(24), dap.variableRequests)
        dap.variables.complete(
            VariablesResponse().apply {
                variables =
                    arrayOf(
                        Variable().apply {
                            name = "intensity"
                            value = "0.5"
                            type = "Float"
                            variablesReference = 0
                        },
                    )
            },
        )
        assertEquals("intensity", locals.children.getName(0))
        val scalar = ChildPresentation()
        locals.children.getValue(0).computeChildren(scalar)
        assertEquals(listOf(24), dap.variableRequests)
        assertEquals(0, scalar.children.size())

        val watch = Evaluation()
        stack.getEvaluator().evaluate("beacon", watch, null)
        dap.watch.complete(
            EvaluateResponse().apply {
                result = "Beacon"
                type = "Light"
                variablesReference = 105
            },
        )
        assertEquals(listOf(Triple(17, "watch", "beacon")), dap.watchRequests)
        dap.variables = CompletableFuture()
        val expandedWatch = ChildPresentation()
        checkNotNull(watch.value).computeChildren(expandedWatch)
        assertEquals(listOf(24, 105), dap.variableRequests)
        dap.variables.completeExceptionally(IllegalArgumentException("Object no longer available"))
        assertEquals("Object no longer available", expandedWatch.problem)
    }

    fun testObsoleteScopeCallbackIsIgnoredAndActiveWatchReportsSdkError() {
        val dap = PausedDebugger()
        val stack = SargaStackFrame(4, frame(17, "update", null), dap)
        val closed = ChildPresentation()
        stack.computeChildren(closed)
        closed.closed = true
        dap.scopes.completeExceptionally(IllegalArgumentException("Previous stack frame"))
        assertNull(closed.problem)
        assertEquals(0, closed.children.size())

        dap.scopes = CompletableFuture()
        val current = ChildPresentation()
        stack.computeChildren(current)
        dap.scopes.completeExceptionally(IllegalArgumentException("Runtime did not report locals"))
        assertEquals("Runtime did not report locals", current.problem)

        val watch = Evaluation()
        stack.getEvaluator().evaluate("missingProperty", watch, null)
        dap.watch.completeExceptionally(IllegalArgumentException("Unknown property"))
        assertEquals("Unknown property", watch.problem)
        assertNull(watch.value)
    }

    fun testNativeLineZeroStillOpensTheFirstAuthoredLineAndKeepsTheFrameName() {
        val source = myFixture.addFileToProject("Course.sarga", "fun drawBeacon() = Unit\n").virtualFile
        val sdkFrame = frame(17, "drawBeacon", source.url).apply { line = 0 }
        val frame = SargaStackFrame(2, sdkFrame, PausedDebugger())
        val presentation = SimpleColoredComponent()
        frame.customizePresentation(presentation)

        assertEquals("drawBeacon", presentation.getCharSequence(false).toString())
        assertEquals(source, frame.sourcePosition?.file)
        assertEquals(0, frame.sourcePosition?.line)
    }

    fun testWatchPresentationDistinguishesAReadableScalarFromAnExpandableObject() {
        val dap = PausedDebugger()
        val scalar = ValuePresentation()
        val objectValue = ValuePresentation()

        SargaDebugValue("Float", "0.5", 0, dap).computePresentation(scalar, XValuePlace.TREE)
        SargaDebugValue("Beacon", "Light", 369, dap).computePresentation(objectValue, XValuePlace.TREE)

        assertEquals("Float" to false, scalar.result)
        assertEquals("Beacon" to true, objectValue.result)
        assertTrue(dap.variableRequests.isEmpty())
    }

    fun testAClosedVariablesNodeDiscardsTheOldNativeValueAndItsFailure() {
        val dap = PausedDebugger()
        val objectValue = SargaDebugValue("Beacon", "Light", 369, dap)
        val closed = ChildPresentation()
        objectValue.computeChildren(closed)
        closed.closed = true
        dap.variables.complete(
            VariablesResponse().apply {
                variables =
                    arrayOf(
                        Variable().apply {
                            name = "intensity"
                            value = "0.5"
                            variablesReference = 0
                        },
                    )
            },
        )
        assertEquals(0, closed.children.size())
        assertNull(closed.problem)

        dap.variables = CompletableFuture()
        val stillOpen = ChildPresentation()
        objectValue.computeChildren(stillOpen)
        dap.variables.completeExceptionally(
            CompletionException(IllegalStateException("Frame resumed while reading Beacon.")),
        )
        assertEquals("Frame resumed while reading Beacon.", stillOpen.problem)
        assertEquals(listOf(369, 369), dap.variableRequests)
    }

    fun testAnUnspecifiedDebuggerFailureHasASafeVisibleMessage() {
        val dap = PausedDebugger()
        val display = StackPresentation()
        SargaExecutionStack(4, "Game thread", dap).computeStackFrames(0, display)
        dap.stack.completeExceptionally(IllegalStateException())
        assertEquals("Sarga debugger request failed.", display.problem)
    }

    private fun frame(
        identity: Int,
        method: String,
        uri: String?,
    ): StackFrame =
        StackFrame().apply {
            id = identity
            name = method
            line = 2
            source = uri?.let { Source().apply { path = it } }
        }

    // Only the paused runtime's responses are controlled. Its late replies and frame
    // invalidation cannot be timed reliably through a native project run.
    private class PausedDebugger : IDebugProtocolServer {
        var stack = CompletableFuture<StackTraceResponse>()
        var scopes = CompletableFuture<ScopesResponse>()
        var variables = CompletableFuture<VariablesResponse>()
        val watch = CompletableFuture<EvaluateResponse>()
        val stackRequests = mutableListOf<Triple<Int, Int?, Int?>>()
        val scopeRequests = mutableListOf<Int>()
        val variableRequests = mutableListOf<Int>()
        val watchRequests = mutableListOf<Triple<Int?, String?, String>>()

        override fun stackTrace(args: StackTraceArguments) =
            stack.also { stackRequests += Triple(args.threadId, args.startFrame, args.levels) }

        override fun scopes(args: ScopesArguments) = scopes.also { scopeRequests += args.frameId }

        override fun variables(args: VariablesArguments) =
            variables.also { variableRequests += args.variablesReference }

        override fun evaluate(args: EvaluateArguments) =
            watch.also { watchRequests += Triple(args.frameId, args.context, args.expression) }
    }

    private class StackPresentation : XExecutionStack.XStackFrameContainer {
        var closed = false
        var problem: String? = null
        var frames: List<XStackFrame> = emptyList()

        override fun isObsolete() = closed

        override fun addStackFrames(
            stackFrames: List<XStackFrame>,
            last: Boolean,
        ) {
            assertTrue(last)
            frames = stackFrames
        }

        override fun errorOccurred(errorMessage: String) {
            problem = errorMessage
        }
    }

    private class ChildPresentation : XCompositeNode {
        var closed = false
        var problem: String? = null
        var children: XValueChildrenList = XValueChildrenList.EMPTY

        override fun isObsolete() = closed

        override fun addChildren(
            children: XValueChildrenList,
            last: Boolean,
        ) {
            assertTrue(last)
            this.children = children
        }

        override fun setErrorMessage(errorMessage: String) {
            problem = errorMessage
        }

        override fun setErrorMessage(
            errorMessage: String,
            link: XDebuggerTreeNodeHyperlink?,
        ) {
            problem = errorMessage
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun tooManyChildren(remaining: Int) = error("Unexpected truncated variables: $remaining")

        override fun setAlreadySorted(alreadySorted: Boolean) = Unit

        override fun setMessage(
            message: String,
            icon: Icon?,
            attributes: SimpleTextAttributes,
            link: XDebuggerTreeNodeHyperlink?,
        ) = error("Unexpected debugger message: $message")
    }

    private class Evaluation : XDebuggerEvaluator.XEvaluationCallback {
        var value: XValue? = null
        var problem: String? = null

        override fun evaluated(result: XValue) {
            value = result
        }

        override fun errorOccurred(errorMessage: String) {
            problem = errorMessage
        }
    }

    private class ValuePresentation : XValueNode {
        var result: Pair<String?, Boolean>? = null

        override fun setPresentation(
            icon: Icon?,
            type: String?,
            value: String,
            hasChildren: Boolean,
        ) {
            result = type to hasChildren
        }

        override fun setPresentation(
            icon: Icon?,
            presentation: XValuePresentation,
            hasChildren: Boolean,
        ) {
            result = presentation.type to hasChildren
        }

        override fun setFullValueEvaluator(fullValueEvaluator: com.intellij.xdebugger.frame.XFullValueEvaluator) =
            error("Native variables should use their DAP children reference.")

        override fun isObsolete() = false
    }
}
