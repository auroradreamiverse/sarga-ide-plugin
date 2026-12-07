package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.RunConfigurationProducer
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiElement

/** Lets the platform create a temporary native configuration for the current eligible Sarga source. */
internal class SargaRunConfigurationProducer :
    RunConfigurationProducer<SargaRunConfiguration>(SargaRunConfigurationType::class.java) {
    override fun setupConfigurationFromContext(
        configuration: SargaRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        val entry = entryAt(context) ?: return false
        configuration.options.bind(entry)
        configuration.name = "Sarga ${entry.label}"
        context.psiLocation?.let(sourceElement::set)
        return true
    }

    override fun isConfigurationFromContext(
        configuration: SargaRunConfiguration,
        context: ConfigurationContext,
    ): Boolean {
        val entry = entryAt(context) ?: return false
        val saved = configuration.options.selection()
        val binding = saved.binding ?: return false
        return binding.source?.uri == entry.source?.uri && binding.source?.range == entry.source?.range &&
            binding.matches(entry, saved.role.takeIf(String::isNotBlank))
    }

    private fun entryAt(context: ConfigurationContext): IntellijRunEntry? {
        val element = context.psiLocation ?: return null
        val psi = element.containingFile as? SargaPsiFile ?: return null
        val file = psi.virtualFile ?: return null
        val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: return null
        val offered = psi.project.service<IntellijEntryGutter>().entries(file, document)
        val choices =
            offered
                .filterNot(IntellijGutterEntry::debug)
                .map { run ->
                    val entry = run.entry
                    val supportsDebug =
                        offered.any {
                            it.debug && it.entry.source?.range == entry.source?.range &&
                                entry.matches(it.entry, entry.role)
                        }
                    entry.copy(debugEligible = supportsDebug)
                }.distinct()
        val editor = CommonDataKeys.EDITOR.getData(context.dataContext)
        if (editor == null || editor.document !== document) return choices.singleOrNull()
        val line = editor.caretModel.logicalPosition.line
        return choices.singleOrNull {
            it.source
                ?.range
                ?.start
                ?.let(document::getLineNumber) == line
        }
            ?: choices.singleOrNull()
    }
}
