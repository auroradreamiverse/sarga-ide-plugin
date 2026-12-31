package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

private val artefactActions =
    mapOf(
        "results.preview" to "Preview",
        "results.open-blender" to "Open in Blender",
        "results.open-unreal" to "Open in Unreal Editor",
        "asset.import" to "Import",
        "asset.reimport" to "Reimport",
        "run.saved-build" to "Run Saved Build",
        "results.open" to "Open Result",
        "results.delivery" to "Review Delivery",
    )

internal fun showArtefactContextMenu(
    project: Project,
    component: JComponent,
    event: MouseEvent,
    ref: ArtefactRef,
) {
    val workspace = ref.target?.workspace ?: return
    val requests = project.service<IntellijRequests>()
    val subject = IntellijActionSubject(evidence = IntellijEvidenceSelection(result = ref))
    val anchor = IntellijActionAnchor(null, null, workspace, sidebarSubject = subject)
    val point = event.point
    requests.action {
        val context = requests.actionContext(IntellijActionSelection(subject, workspace))
        withContext(Dispatchers.EDT) {
            val menu =
                artefactContextMenu(context, ref) { id ->
                    requests.action {
                        project.service<IntellijMenuContext>().invoke(anchor, id) { candidate ->
                            candidate.evidence?.ref == ref && candidate.diagnostic == null
                        }
                    }
                }
            val delivery = project.service<IntellijDelivery>()
            if (delivery.hasStatus(ref)) {
                menu.add(
                    JMenuItem("Delivery Status").apply {
                        addActionListener { requests.action { delivery.statusForPackage(ref) } }
                    },
                )
            }
            if (component.isShowing && menu.componentCount > 0) menu.show(component, point.x, point.y)
        }
    }
}

internal fun artefactContextMenu(
    context: IntellijActionContext,
    ref: ArtefactRef,
    invoke: (String) -> Unit,
): JPopupMenu =
    JPopupMenu().apply {
        for (offer in context.actions) {
            val title = artefactActions[offer.id]
            val candidates = offer.candidates.filter { it.evidence?.ref == ref }
            val blocked = candidates.takeUnless { choices -> choices.any { it.diagnostic == null } }
            val problem = offer.diagnostic ?: blocked?.firstOrNull()?.diagnostic
            if (title == null || (candidates.isEmpty() && problem == null)) continue
            add(
                JMenuItem(title).apply {
                    isEnabled = problem == null
                    toolTipText = problem?.description()
                    addActionListener { if (isEnabled) invoke(offer.id) }
                },
            )
        }
    }
