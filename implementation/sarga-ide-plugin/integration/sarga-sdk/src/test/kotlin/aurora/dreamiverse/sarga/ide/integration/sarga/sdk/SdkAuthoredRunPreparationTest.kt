package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoredRunOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoredRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunItemScope
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SdkAuthoredRunPreparationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun preparesWarmAndColdCliArgumentsForTheExactProducer() {
        SdkRequestReplay(root, "band", commands = setOf("run")).use { provider ->
            val owner = provider.scope.root
            val source = Files.writeString(owner.resolve("RingBand.sarga"), "class RingBand")
            channel(provider, advertisesRefresh = true).use { sdk ->
                val preparation = SdkAuthoredRun(sdk, SdkResultMapper())
                val producers =
                    listOf(
                        Producer(BuildHierarchyKind.COMPONENT, ":band", "--component"),
                        Producer(BuildHierarchyKind.ASSEMBLY, ":cup", "--assembly"),
                        Producer(BuildHierarchyKind.PIPELINE, ":lotus-m1-ring", "-pipeline"),
                    )
                for (producer in producers) {
                    val review = review(provider, source, producer)
                    val selected = listOf("run", producer.option, producer.selector)
                    assertEquals(
                        listOf("-C", owner.toString()) + selected,
                        (preparation.prepare(approve(review, null)) as Result.Success).value,
                    )
                    assertEquals(
                        listOf("-C", owner.toString(), "--refresh") + selected,
                        (preparation.prepare(approve(review, owner.toUri())) as Result.Success).value,
                    )
                }
            }
        }
    }

    @Test
    fun rejectsColdForAnUnadvertisedScopeAndRejectsChangedSource() {
        SdkRequestReplay(root, "band", commands = setOf("run")).use { provider ->
            val source = Files.writeString(provider.scope.root.resolve("RingBand.sarga"), "class RingBand")
            val review = review(provider, source, Producer(BuildHierarchyKind.COMPONENT, ":band", "--component"))
            val cold = approve(review, provider.scope.root.toUri())
            val noRefresh = SdkAuthoredRun(provider.channel, SdkResultMapper())
            assertEquals("run.refresh-scope", (noRefresh.prepare(cold) as Result.Failure).diagnostics.single().code)

            channel(provider, advertisesRefresh = true).use { sdk ->
                Files.writeString(source, "class RevisedBand")
                val stale = SdkAuthoredRun(sdk, SdkResultMapper()).prepare(cold) as Result.Failure
                assertEquals("run.item-stale", stale.diagnostics.single().code)
            }
        }
    }

    @Test
    fun keepsConcurrentChildStatusAndSavedLogsWithTheirOwnOperations() {
        SdkRequestReplay(root, "band", commands = setOf("run")).use { provider ->
            val owner = provider.scope.root
            val program =
                Files.writeString(
                    owner.resolve("cli-process"),
                    """
                    #!/bin/sh
                    for arg in "${'$'}@"; do selector="${'$'}arg"; done
                    printf 'Prepare %s\n' "${'$'}selector" >&2
                    printf 'Reuse %s\n' "${'$'}selector" >&2
                    printf '%s/output%s.blend\n' "${'$'}PWD" "${'$'}selector"
                    """.trimIndent(),
                )
            assertTrue(program.toFile().setExecutable(true))
            val source = Files.writeString(owner.resolve("RingBand.sarga"), "class RingBand")
            channel(provider, advertisesRefresh = true, launcher = program).use { sdk ->
                val providerRun = SdkAuthoredRun(sdk, SdkResultMapper())
                val band = review(provider, source, Producer(BuildHierarchyKind.COMPONENT, ":band", "--component"))
                val cup = review(provider, source, Producer(BuildHierarchyKind.ASSEMBLY, ":cup", "--assembly"))
                val first = providerRun.run(approve(band, null))
                val second = providerRun.run(approve(cup, owner.toUri()))
                assertNotEquals(first.id, second.id)
                assertOperation(first, ":band", null)
                assertOperation(second, ":cup", owner.toUri())
            }
        }
    }

    private fun assertOperation(
        operation: Operation<AuthoredRunOutcome>,
        selector: String,
        scope: Uri?,
    ) {
        val events = operation.events().use { it.toList() }
        assertTrue(events.all { it.operationId == operation.id })
        assertEquals(events.indices.map(Int::toLong), events.map { it.sequence })
        assertEquals(listOf("Prepare $selector", "Reuse $selector"), events.mapNotNull { it.detail })
        assertEquals(OperationPhase.COMPLETED, events.last().phase)
        val outcome = (events.last().terminal as Result.Success).value
        assertEquals(scope, outcome.refreshScope)
        assertEquals(listOf(root.toRealPath().resolve("output$selector.blend").toUri()), outcome.outputPaths)
        assertTrue(Files.readString(Path.of(outcome.log.uri)).contains("Reuse $selector"))
        assertEquals(operation.id, outcome.log.producer)
    }

    private fun channel(
        provider: SdkRequestReplay,
        advertisesRefresh: Boolean,
        launcher: Path = Path.of(provider.channel.handle),
    ) = SdkConnection(
        launcher,
        provider.target.workspace,
        provider.channel.revision,
        setOf("run"),
        emptySet(),
        advertisesRefresh,
    )

    private fun review(
        provider: SdkRequestReplay,
        source: Path,
        producer: Producer,
    ): BuildItemReview {
        val subject = producer.selector
        val item =
            BuildHierarchyItem(
                subject,
                subject,
                producer.kind,
                ":band",
                source.toUri(),
                null,
                listOf("main"),
                emptyList(),
                emptyList(),
            )
        val query = BuildItemReviewQuery(provider.target, item.id, runScope = RunItemScope())
        val origin = SourceSpan(source.toUri(), null, Range(0, 14), artefactDigest(source))
        return BuildItemReview(
            query,
            item,
            origin,
            emptyList(),
            "reviewed-band",
            refreshScope = provider.scope.root.toUri(),
            publicRun = true,
        )
    }

    private fun approve(
        review: BuildItemReview,
        scope: Uri?,
    ): AuthoredRunRequest {
        val draft =
            AuthoredRunRequest(
                review,
                ActionGrant(
                    review.query.target.workspace,
                    "run.authored",
                    true,
                    "",
                    "Approved the exact LotusRing selection.",
                ),
                scope,
            )
        return draft.copy(grant = draft.grant.copy(selectionFingerprint = draft.approvalFingerprint))
    }

    private data class Producer(
        val kind: BuildHierarchyKind,
        val selector: String,
        val option: String,
    )
}
