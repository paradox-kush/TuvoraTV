package com.nuvio.tv.core.contracts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/**
 * Stands in for a [HomeSectionContributor] whose graph is too heavy to build on Main at first UI (B322: building
 * the calendar contributor there could block Main in Dagger's DoubleCheck lock behind a background start-up task).
 * Registering it builds nothing; [build] runs at once on [scope] (off Main). Until it lands it declares and owns
 * nothing; on landing its [changes] fire once so a Home that is already collecting picks the rows up, then forward
 * the real changes. A contributor that fails to build contributes nothing, like a failing one does in the registry.
 */
class LazyHomeSectionContributor(
    override val name: String,
    scope: CoroutineScope,
    build: () -> HomeSectionContributor,
) : HomeSectionContributor {
    @Volatile
    private var ready: HomeSectionContributor? = null
    private val landed = CompletableDeferred<HomeSectionContributor>()

    init {
        scope.launch {
            val real = runCatching(build).getOrElse { Inert }
            ready = real
            landed.complete(real)
        }
    }

    override fun declaredRows(): List<ContributedRowDeclaration> = ready?.declaredRows() ?: emptyList()

    override suspend fun sections(forceRefresh: Boolean): List<ContributedHomeRow> = landed.await().sections(forceRefresh)

    override fun ownsSource(sourceKey: String): Boolean = ready?.ownsSource(sourceKey) ?: false

    override suspend fun loadSourcePage(sourceKey: String, listId: String, skip: Int?): ContributedPage =
        landed.await().loadSourcePage(sourceKey, listId, skip)

    override val changes: Flow<Unit>
        get() = flow {
            val now = ready
            if (now != null) {
                emitAll(now.changes)
            } else {
                val real = landed.await()
                emit(Unit)
                emitAll(real.changes)
            }
        }

    private object Inert : HomeSectionContributor {
        override val name = "inert"
        override suspend fun sections(forceRefresh: Boolean) = emptyList<ContributedHomeRow>()
        override fun ownsSource(sourceKey: String) = false
        override suspend fun loadSourcePage(sourceKey: String, listId: String, skip: Int?) = ContributedPage(emptyList(), null)
        override val changes: Flow<Unit> get() = emptyFlow()
    }
}
