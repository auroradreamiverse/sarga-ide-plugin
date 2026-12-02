package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.lang.Language
import com.intellij.openapi.fileTypes.LanguageFileType

internal object SargaLanguage : Language("Sarga")

internal object SargaFileType : LanguageFileType(SargaLanguage) {
    override fun getName() = "Sarga"
    override fun getDescription() = "Sarga source"
    override fun getDefaultExtension() = "sarga"
    override fun getIcon() = null
}
