package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery

internal class IntellijContextProtocolTest : IntellijSdkPlatformTestCase() {
    fun testProjectPagesAndContextKeepTheExactArrivalTargetAndShot() {
        environmentPath("SARGA_SDK_EXECUTABLE")
        val fixture = environmentPath("SARGA_UNREAL_STORYBOARD_PROJECT")
        interact {
            val project = requests.read { it.openProject(OpenProject(fixture.toUri())) }
            val target = project.targets.single { it.ref.target == "boards" }.ref
            val query = IntellijProjectViewQuery(project.workspace, target)
            val boards = requests.projectStoryboards(query)
            val arrival = boards.items.single { it.title == "Arrival" }
            assertEquals(target, arrival.board.target)
            assertTrue(boards.revision.isNotBlank())
            assertTrue(boards.targetDiagnostics.isEmpty())

            val shot = StoryboardActionQuery(arrival.board, "arrival")
            val subject = IntellijActionSubject(evidence = IntellijEvidenceSelection(storyboard = shot))
            val context = requests.actionContext(IntellijActionSelection(subject, project.workspace))
            assertEquals(project.workspace, context.scope.workspace)
            assertEquals(target, context.scope.preferredTarget)
            assertEquals(shot, context.scope.evidence?.storyboard)
            val selection =
                context.actions
                    .single { it.id == "storyboard.open-shot" }
                    .candidates
                    .single()
            assertEquals(target, selection.target)
            assertEquals(arrival.board, selection.evidence?.ref)
            assertEquals("arrival", selection.evidence?.shotId)

            var results = requests.projectResults(query)
            val revision = results.revision
            val saved = results.items.toMutableList()
            val visited = mutableSetOf<String>()
            while (true) {
                val next = results.next ?: break
                assertTrue(visited.add(next))
                results = requests.projectResults(query.copy(cursor = next))
                assertEquals(revision, results.revision)
                assertTrue(results.targetDiagnostics.isEmpty())
                saved += results.items
            }
            val previews = saved.filter { it.ref.format == "unreal.storyboard.media" }
            assertTrue(previews.mapNotNull { it.ref.receiptId }.distinct().size >= 2)
            assertTrue(previews.all { it.ref.target == target })

            val unset = project.workspace.copy(revision = project.workspace.revision + 1)
            val stale = runCatching { requests.projectStoryboards(query.copy(workspace = unset, target = null)) }
            assertTrue(stale.isFailure)
            assertTrue(stale.exceptionOrNull()?.message?.contains("current workspace revision") == true)
        }
    }
}
