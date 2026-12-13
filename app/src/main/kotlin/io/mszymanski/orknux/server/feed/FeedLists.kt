package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.security.WorkspaceAccess
import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.EmbeddedId
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import java.io.Serializable
import java.time.OffsetDateTime

/**
 * One person's grouping of the feed sources they see, in one workspace: a
 * folder in the Feed Sources sidebar.
 *
 * A list is its owner's view and nobody else's - two people can file the same
 * shared source differently - so it is held per [userName], and what is in it
 * is held per person too ([FeedListSource]). Every person has one [isDefault]
 * list, named after them when it is first wanted and renamed as they like,
 * which holds every source of theirs they have not put anywhere else; a list
 * removed hands its sources back to it.
 */
@Entity
@Table(name = "feed_list")
class FeedList(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    @Column(name = "user_name", nullable = false, length = 255)
    val userName: String,

    @Column(nullable = false, length = NAME_LENGTH)
    var name: String,

    @Column(name = "is_default", nullable = false)
    val isDefault: Boolean = false,

    /**
     * Whether everybody who sees the workspace sees it, with its owner's name,
     * and reads its sources' entries; only its owner, or an administrator of
     * the workspace, changes it. [FeedListService.share] keeps it from showing
     * a source a reader could not otherwise see.
     */
    @Column(nullable = false)
    var shared: Boolean = false,

    /** Whether its owner folded it in the sidebar; kept here so every browser they use shows it the same. */
    @Column(nullable = false)
    var collapsed: Boolean = false,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),
) {
    companion object {
        const val NAME_LENGTH = 200
    }
}

@Embeddable
data class FeedListSourceId(
    @Column(name = "user_name", nullable = false, length = 255)
    val userName: String = "",

    @Column(name = "source_id", nullable = false)
    val sourceId: Long = 0,
) : Serializable

/** Where one person keeps one source: in [listId], one of their own lists. At most one place per person per source. */
@Entity
@Table(name = "feed_list_source")
class FeedListSource(
    @EmbeddedId
    val id: FeedListSourceId,

    @Column(name = "list_id", nullable = false)
    var listId: Long,
)

interface FeedListRepository : JpaRepository<FeedList, Long> {
    fun findByWorkspaceIdAndUserName(workspaceId: Long, userName: String): List<FeedList>

    /** Every person's lists, for a workspace export or copy. */
    fun findByWorkspaceId(workspaceId: Long): List<FeedList>

    fun findByWorkspaceIdAndSharedTrue(workspaceId: Long): List<FeedList>
}

interface FeedListSourceRepository : JpaRepository<FeedListSource, FeedListSourceId> {
    fun findByIdUserNameAndIdSourceIdIn(userName: String, sourceIds: Collection<Long>): List<FeedListSource>
    fun findByListId(listId: Long): List<FeedListSource>

    /** Everybody's places for these sources, for a workspace export or copy. */
    fun findByIdSourceIdIn(sourceIds: Collection<Long>): List<FeedListSource>

    @Modifying
    @Query("DELETE FROM FeedListSource p WHERE p.id.sourceId = :sourceId")
    fun deleteBySourceId(@Param("sourceId") sourceId: Long): Int

    @Modifying
    @Query("DELETE FROM FeedListSource p WHERE p.listId = :listId")
    fun deleteByListId(@Param("listId") listId: Long): Int
}

/**
 * Who sees which feed source, and who may change one - the one rule every
 * door asks: the page's queries, the agents' tools, Quick Chat's reading pane
 * and the exports.
 *
 * A source that is [FeedSource.shared] is seen by everybody who sees its
 * workspace; one that is not is seen by whoever added it ([FeedSource.createdBy])
 * and by nobody else - not an administrator either, since a private source is
 * a person's reading, as their chats are. Changing or removing a source is its
 * adder's, or, for a shared one, an administrator's of the workspace as well.
 *
 * The viewer is the person signed in, never a name an agent acts under: an
 * agent's tool call has nobody behind it whose private reading it could be
 * shown, so it reads the shared sources and no others.
 */
@Component
class FeedVisibility(
    private val sources: FeedSourceRepository,
    private val access: WorkspaceAccess,
) {

    /** The person asking, where somebody is signed in. */
    fun viewer(): String? = SecurityContextHolder.getContext().authentication
        ?.takeIf { it.isAuthenticated && it !is AnonymousAuthenticationToken }?.name

    fun canRead(source: FeedSource, viewer: String? = viewer()): Boolean =
        source.shared || (viewer != null && source.createdBy == viewer)

    /** What [viewer] sees of [workspaceId]'s sources, by name. */
    fun readable(workspaceId: Long, viewer: String? = viewer()): List<FeedSource> =
        sources.findByWorkspaceIdOrderByNameAsc(workspaceId).filter { canRead(it, viewer) }

    /** Whether the person asking may change or remove [source]: its adder, or an administrator of the workspace where it is shared. */
    fun canEdit(source: FeedSource, viewer: String? = viewer()): Boolean =
        (viewer != null && source.createdBy == viewer) || (source.shared && access.canAdminister(source.workspaceId))
}

/** A source somebody may see but not change: added by somebody else. */
class FeedSourceReadOnlyException(val name: String) :
    RuntimeException("Only the person who added the feed source $name, or an administrator of the workspace, may change it"),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("name" to name)
}

/** A shared list somebody may read but not change: somebody else's. */
class FeedListReadOnlyException(val name: String) :
    RuntimeException("Only the person who made the feed list $name, or an administrator of the workspace, may change it"),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("name" to name)
}

class FeedListNotFoundException(val id: Long) : RuntimeException("Feed list $id not found"), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("id" to id)
}

/** The default list is where every unplaced source sits, so it cannot go. */
class FeedListDefaultException : RuntimeException("Your default list holds every source not placed in another, so it cannot be removed; rename it instead")

class FeedListInvalidException(reason: String) : RuntimeException(reason)
