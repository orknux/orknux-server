package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * A person's lists of feed sources: the default one, made when it is first
 * wanted and named after them, and whatever others they make; which list
 * each source they see sits in; and the lists they share with the workspace.
 *
 * Visibility lives on the list. A source sits in its adder's list for it -
 * the one they put it in, else their default - and is seen by the workspace
 * exactly when that list is shared ([settle]); sharing a list, or making it
 * private, takes its adder's sources in it along ([setShared]). The answer is
 * kept on the source as [FeedSource.shared] so every reader asks one column,
 * and written here, in one place, whenever it can change. Somebody filing a
 * source they did not add, in a list of their own, changes only their view.
 *
 * The audit log is read by the whole workspace, so a private list's changes
 * are logged without its name; a shared list's, as a source's, name it.
 */
@Component
class FeedListService(
    private val lists: FeedListRepository,
    private val placements: FeedListSourceRepository,
    private val sources: FeedSourceRepository,
    private val users: AppUserRepository,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    transactions: PlatformTransactionManager,
) {

    private val writing = TransactionTemplate(transactions)

    /**
     * [user]'s lists in [workspaceId], the default first and the rest by
     * name; the default is made here the first time, named after them.
     */
    fun of(workspaceId: Long, user: String): List<FeedList> {
        val held = lists.findByWorkspaceIdAndUserName(workspaceId, user)
        val all = if (held.any { it.isDefault }) {
            held
        } else {
            try {
                writing.execute { lists.save(FeedList(workspaceId = workspaceId, userName = user, name = nameOf(user).take(FeedList.NAME_LENGTH), isDefault = true)) }
            } catch (_: DataIntegrityViolationException) {
                // Made by another request of theirs a moment ago; uq_feed_list_default keeps it to one.
            }
            lists.findByWorkspaceIdAndUserName(workspaceId, user)
        }
        return all.sortedWith(compareBy<FeedList> { !it.isDefault }.thenBy { it.name.lowercase() }.thenBy { it.id })
    }

    fun defaultOf(workspaceId: Long, user: String): FeedList = of(workspaceId, user).first { it.isDefault }

    /** The lists other people of [workspaceId] share, by owner and name. */
    fun sharedByOthers(workspaceId: Long, user: String?): List<FeedList> =
        lists.findByWorkspaceIdAndSharedTrue(workspaceId).filter { it.userName != user }
            .sortedWith(compareBy<FeedList> { nameOf(it.userName).lowercase() }.thenBy { it.name.lowercase() })

    /** How a person is called: their display name, or how they sign in where none was written down. */
    fun nameOf(user: String): String = users.findByUsername(user)?.displayName?.trim()?.ifEmpty { null } ?: user

    /**
     * Which of [user]'s lists each of [held] sits in: where they put it, else
     * their default list for a source they added, and null - Shared in this
     * workspace - for somebody else's they have not placed.
     */
    fun placed(workspaceId: Long, user: String?, held: List<FeedSource>): Map<Long, Long?> {
        if (user == null || held.isEmpty()) return held.associate { requireNotNull(it.id) to null }
        val owned = of(workspaceId, user)
        val mine = owned.map { requireNotNull(it.id) }.toSet()
        val fallback = owned.first { it.isDefault }.id
        val put = held.mapNotNull { it.id }.chunked(CHUNK)
            .flatMap { placements.findByIdUserNameAndIdSourceIdIn(user, it) }
            .filter { it.listId in mine }
            .associate { it.id.sourceId to it.listId }
        return held.associate { source ->
            val id = requireNotNull(source.id)
            id to (put[id] ?: if (source.createdBy == user) fallback else null)
        }
    }

    /** The sources in [list], as its owner files them: those they see and put there, and, in their default list, their own they put nowhere. */
    fun contents(list: FeedList): List<FeedSource> {
        val theirs = sources.findByWorkspaceIdOrderByNameAsc(list.workspaceId).filter { it.shared || it.createdBy == list.userName }
        val at = placed(list.workspaceId, list.userName, theirs)
        return theirs.filter { at[it.id] == list.id }
    }

    /**
     * The list [listId] as somewhere [user] may put a source: one of their
     * own. A list is filled by its owner alone - what is in it decides what
     * of theirs the workspace sees - so anybody else's answers as not there,
     * or, shared, as not theirs to change.
     */
    fun target(workspaceId: Long, user: String, listId: Long): FeedList {
        val held = lists.findByIdOrNull(listId)?.takeIf { it.workspaceId == workspaceId } ?: throw FeedListNotFoundException(listId)
        if (held.userName == user) return held
        if (held.shared) throw FeedListReadOnlyException(held.name)
        throw FeedListNotFoundException(listId)
    }

    /** The list [source] sits in for whoever added it: where they put it, else their default list. */
    fun home(source: FeedSource): FeedList {
        val at = placed(source.workspaceId, source.createdBy, listOf(source))[source.id]
        return at?.let { lists.findByIdOrNull(it) } ?: defaultOf(source.workspaceId, source.createdBy)
    }

    /** [source] made as visible as the list it sits in for its adder: shared there, private elsewhere; the change said in the log. */
    fun settle(source: FeedSource) {
        val wanted = home(source).shared
        if (source.shared == wanted) return
        writing.executeWithoutResult {
            val held = sources.findByIdOrNull(requireNotNull(source.id)) ?: return@executeWithoutResult
            mark(held, wanted)
        }
    }

    /** [list] shared or made private, and its adder's sources in it with it. */
    fun setShared(list: FeedList, shared: Boolean) {
        contents(list).filter { it.createdBy == list.userName && it.shared != shared }.forEach { mark(it, shared) }
        list.shared = shared
    }

    private fun mark(source: FeedSource, shared: Boolean) {
        source.shared = shared
        sources.save(source)
        // Named either way: shared, it is the workspace's now; made private, it was the workspace's until now.
        audit.record(source.workspaceId, WorkspaceAuditCategory.WORKSPACE, if (shared) "Feed source ${source.name} shared with the workspace" else "Feed source ${source.name} made private")
    }

    /** Puts [sourceId] in [listId] for [user], or back where it sits unplaced where [listId] is null. */
    fun move(user: String, sourceId: Long, listId: Long?) {
        writing.executeWithoutResult {
            val key = FeedListSourceId(user, sourceId)
            if (listId == null) {
                placements.findByIdOrNull(key)?.let(placements::delete)
            } else {
                val held = placements.findByIdOrNull(key)
                if (held == null) placements.save(FeedListSource(key, listId)) else if (held.listId != listId) placements.save(held.also { it.listId = listId })
            }
        }
    }


    private companion object {
        const val CHUNK = 500
    }
}

@io.mszymanski.orknux.server.modules.ModuleDoor(io.mszymanski.orknux.server.modules.OrknuxModule.FEEDS)
@Controller
class FeedListAPI(
    private val lists: FeedListRepository,
    private val placements: FeedListSourceRepository,
    private val service: FeedListService,
    private val visibility: FeedVisibility,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    transactions: PlatformTransactionManager,
) {

    private val writing = TransactionTemplate(transactions)

    /** The person's own lists, then the lists other people share, each with the sources in it they may read. */
    @QueryMapping
    fun feedLists(@Argument workspaceId: Long): List<FeedListView> {
        access.requireVisible(workspaceId)
        val user = visibility.viewer() ?: return emptyList()
        val administers = access.canAdminister(workspaceId)
        return (service.of(workspaceId, user) + service.sharedByOthers(workspaceId, user)).map { list -> view(list, user, administers) }
    }

    @MutationMapping
    fun createFeedList(@Argument workspaceId: Long, @Argument name: String): FeedListView {
        access.requireVisible(workspaceId)
        val user = person()
        // The default first, so a person's first list is never the only one they have.
        service.of(workspaceId, user)
        val made = writing.execute {
            val made = lists.save(FeedList(workspaceId = workspaceId, userName = user, name = nameOf(name)))
            audit.record(workspaceId, WorkspaceAuditCategory.WORKSPACE, "A private feed list was added")
            made
        }!!
        return view(made, user, access.canAdminister(workspaceId))
    }

    /**
     * Renames a list, folds or unfolds it, shares it or makes it private;
     * what is left out stays. Its owner's sources in it go with it either way.
     */
    @MutationMapping
    fun updateFeedList(@Argument id: Long, @Argument name: String?, @Argument collapsed: Boolean?, @Argument shared: Boolean?): FeedListView {
        val user = person()
        val changed = writing.execute {
            val held = editable(id, user)
            name?.let(::nameOf)?.takeIf { it != held.name }?.let { wanted ->
                val was = held.name
                held.name = wanted
                audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, if (held.shared) "Feed list $was renamed to $wanted" else "A private feed list was renamed")
            }
            // Folding is its owner's view of it; somebody else's fold of a shared list is kept in their browser.
            if (collapsed != null && held.userName == user) held.collapsed = collapsed
            if (shared != null && shared != held.shared) {
                service.setShared(held, shared)
                audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, if (shared) "Feed list ${held.name} shared with the workspace" else "Feed list ${held.name} made private")
            }
            lists.save(held)
        }!!
        return view(changed, user, access.canAdminister(changed.workspaceId))
    }

    /**
     * Removes a list; the sources in it go back where they sit unplaced - its
     * owner's to their default list, as visible as that is. The default list
     * cannot go.
     */
    @MutationMapping
    fun deleteFeedList(@Argument id: Long): Boolean {
        val user = person()
        writing.executeWithoutResult {
            val held = editable(id, user)
            if (held.isDefault) throw FeedListDefaultException()
            val theirs = service.contents(held).filter { it.createdBy == held.userName }
            placements.deleteByListId(id)
            lists.delete(held)
            lists.flush()
            theirs.forEach(service::settle)
            audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, if (held.shared) "Feed list ${held.name} removed" else "A private feed list was removed")
        }
        return true
    }

    private fun view(list: FeedList, user: String, administers: Boolean): FeedListView {
        val mine = list.userName == user
        return FeedListView(
            id = requireNotNull(list.id),
            name = list.name,
            isDefault = list.isDefault,
            collapsed = list.collapsed,
            shared = list.shared,
            owner = list.userName,
            ownerName = service.nameOf(list.userName),
            mine = mine,
            canEdit = mine || (list.shared && administers),
            // Never a source the person asking could not read anyway.
            sourceIds = service.contents(list).filter { visibility.canRead(it, user) }.mapNotNull { it.id },
        )
    }

    /** A list the person asking may change: theirs, or a shared one in a workspace they administer; another's private one is not there. */
    private fun editable(id: Long, user: String): FeedList {
        val held = lists.findByIdOrNull(id) ?: throw FeedListNotFoundException(id)
        if (!access.canSee(held.workspaceId)) throw FeedListNotFoundException(id)
        if (held.userName == user) return held
        if (!held.shared) throw FeedListNotFoundException(id)
        if (!access.canAdminister(held.workspaceId)) throw FeedListReadOnlyException(held.name)
        return held
    }

    private fun person(): String = visibility.viewer() ?: throw FeedListInvalidException("Lists are a signed-in person's own")

    private fun nameOf(name: String): String =
        name.trim().replace(Regex("\\s+"), " ").take(FeedList.NAME_LENGTH).ifEmpty { throw FeedListInvalidException("A list needs a name") }
}

data class FeedListView(
    val id: Long,
    val name: String,
    val isDefault: Boolean,
    val collapsed: Boolean,
    /** Whether everybody in the workspace sees it, and whose it is. */
    val shared: Boolean = false,
    val owner: String = "",
    val ownerName: String = "",
    /** Whether it is the asking person's own. */
    val mine: Boolean = true,
    /** Whether the person asking may rename, share or remove it; only its owner fills it. */
    val canEdit: Boolean = true,
    /** The sources in it the person asking may read. */
    val sourceIds: List<Long> = emptyList(),
)
