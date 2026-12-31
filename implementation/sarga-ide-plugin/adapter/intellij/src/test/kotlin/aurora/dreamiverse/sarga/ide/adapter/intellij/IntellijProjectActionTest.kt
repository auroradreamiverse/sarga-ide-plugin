package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.actionSystem.ActionManager

internal class IntellijProjectActionTest : IntellijSdkPlatformTestCase() {
    fun testObsoleteProjectActionsAreAbsentFromTheEditorRegistry() {
        val actions = ActionManager.getInstance()
        assertNull(actions.getAction("Sarga.ImportProject"))
        assertNull(actions.getAction("Sarga.Refresh"))
        assertNull(actions.getAction("Sarga.NewProject"))
        assertNull(actions.getAction("Sarga.NewModule"))
        assertNull(actions.getAction("Sarga.NewSubmodule"))
    }
}
