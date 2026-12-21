package io.mszymanski.orknux.server.issue

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.IdClass
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.io.Serializable
import java.time.OffsetDateTime

/** What happened to an issue, in the three kinds worth interrupting somebody for. */
enum class IssueNewsKind {
    /** It was filed, and you are one of the people it concerns. */
    OPENED,

    /** It was given to you, or taken away from you. */
    ASSIGNED,

    /** It was closed or reopened. */
    STATUS,

    /** Somebody said something on it. */
    COMMENT,

    /** Somebody wrote your name in a comment. */
    MENTIONED,

    /**
     * You are now hearing about this one.
     *
     * Its own kind rather than silence, because being made an observer is the
     * moment the issue first concerns you and everything after it arrives
     * without explanation otherwise. It covers both ways it happens - an issue
     * filed naming you, and somebody adding you to one that already existed -
     * since what the reader needs to know is the same either way: this exists,
     * and from here on you will hear about it.
     */
    OBSERVING,

    /**
     * It was linked to another issue.
     *
     * Labels and attachments are not news and this is, which is a line drawn
     * where the change stops being bookkeeping and starts changing what to do
     * next. "Blocked by #4" says do not start; "duplicates #4" says stop, the
     * answer is over there. Somebody reading the page can see it either way -
     * an agent working the queue through the tools cannot see anything it is
     * not told, and it is exactly the reader most likely to pick up work that
     * has just been declared unstartable.
     */
    LINKED,

    /**
     * A task stopped and is waiting for a person.
     *
     * The one kind that is not about an issue. A task that has parked for
     * permission or for an answer does nothing at all until somebody looks at
     * it, so it is the one thing in this application where a notification is
     * not a courtesy - it is the mechanism.
     */
    TASK_WAITING,

    /**
     * A task reached an end, whichever end.
     *
     * One kind rather than three. What the reader wants to know is that it is
     * over and how it went, and how it went is in the words beside it.
     */
    TASK_FINISHED,

    /**
     * Something an agent told a person with `notify_person`: a reminder they
     * asked for, or news from work it is doing for them. [IssueNewsItem.link]
     * is the conversation it came from.
     */
    NOTE,
}

/**
 * One thing that happened on one issue, addressed to one audience.
 *
 * The tracker records everything in the issue itself; this is the same
 * happening written down again for somebody who is not looking at the page. An
 * assistant working a queue cannot learn that a comment arrived except by being
 * told, and being told is what a person should not have to do by hand.
 *
 * Who it was for is settled when it happens and never recomputed. An issue
 * reassigned tomorrow does not rewrite who should have heard about it today.
 */
@Entity
@Table(name = "issue_news")
class IssueNewsItem(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    /**
     * The issue it is about, and null when it is about a task instead.
     *
     * The subject of a news item used to be an issue and only an issue. It
     * widened when a task learnt to stop and ask somebody for permission: that
     * has to reach the person who started it, and there is one desk where an
     * event becomes news, so the subject widened rather than a second desk
     * appearing beside this one. Exactly one of the two is set on every row.
     */
    @Column(name = "issue_id")
    val issueId: Long? = null,

    @Column(name = "issue_number")
    val issueNumber: Int? = null,

    @Column(name = "issue_title", length = 200)
    val issueTitle: String? = null,

    /** The task it is about, and null when it is about an issue. */
    @Column(name = "task_id")
    val taskId: Long? = null,

    /** Copied for the reason the issue's number is: a bell draws a line of text
     * and must not need a second query to do it. */
    @Column(name = "task_title", length = 200)
    val taskTitle: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    val kind: IssueNewsKind,

    /** Who did it, as a name — never the audience, or this would be an echo. */
    @Column(nullable = false, length = 120)
    val actor: String,

    /** The new status, or what was said. Nothing to add for an assignment. */
    @Column(columnDefinition = "text")
    val says: String? = null,

    /**
     * Which comment this is about, for the two kinds that are about one.
     *
     * Here for one reason, and it is a reason nothing else in this table has:
     * [says] holds the comment in full, once per person told, so a comment
     * removed from the tracker and not from here has not been removed. The
     * whole point of being able to take a comment off an issue is the one
     * carrying something that should not exist, and a copy of it sitting in
     * somebody's bell is that thing still existing.
     *
     * A plain column and not a foreign key. What happens to this news when the
     * comment goes is a decision - the rows are deleted, by
     * [IssueNewsDesk.forgetComment] - and an `ON DELETE` clause would be a
     * second path doing the same job with no code behind it, on a pair of
     * schemas where nothing compares the two files' cascades. The issue's own
     * cascade still takes every row here with it.
     */
    @Column(name = "comment_id")
    val commentId: Long? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "audience_kind", nullable = false, length = 16)
    val audienceKind: AssigneeKind,

    @Column(name = "audience_id", length = 120)
    val audienceId: String? = null,

    @Column(name = "audience_name", nullable = false, length = 120)
    val audienceName: String,

    /** What pressing it opens, where the news is about neither an issue nor a task: a NOTE's conversation. */
    @Column(length = 500)
    val link: String? = null,

    @Column(nullable = false)
    val at: OffsetDateTime = OffsetDateTime.now(),

    /**
     * Opened by whoever it is for, on its own. V784. How far they have read is one mark for everything up to it, and
     * opening the newest of ten is not reading the nine before it.
     */
    @Column(nullable = false)
    var opened: Boolean = false,
)

interface IssueNewsRepository : JpaRepository<IssueNewsItem, Long> {

    /**
     * What one audience has not read yet, oldest first.
     *
     * By name rather than by id, and case-insensitively, because the two ends
     * of this know a person differently: a token knows the username it was
     * minted for, an issue knows the row it points at. The name is the thing
     * both can say.
     */
    @Query(
        "select n from IssueNewsItem n where n.workspaceId = :workspaceId " +
            "and n.audienceKind = :kind and lower(n.audienceName) = lower(:name) " +
            "and n.id > :after and n.opened = false order by n.id asc",
    )
    fun since(
        @Param("workspaceId") workspaceId: Long,
        @Param("kind") kind: AssigneeKind,
        @Param("name") name: String,
        @Param("after") after: Long,
    ): List<IssueNewsItem>

    /**
     * The same audience's news whether or not they have read it, newest first.
     *
     * [since] answers "what is new", which is what a number on a bell is. This
     * answers "what happened", which is what the panel behind the bell is - and
     * they are not the same question. Reading with [since] alone meant the panel
     * emptied itself the moment it was opened, because opening it is what marks
     * the news read, so it could only ever show something to somebody who had
     * not looked yet.
     */
    @Query(
        "select n from IssueNewsItem n where n.workspaceId = :workspaceId " +
            "and n.audienceKind = :kind and lower(n.audienceName) = lower(:name) " +
            "order by n.id desc",
    )
    fun latest(
        @Param("workspaceId") workspaceId: Long,
        @Param("kind") kind: AssigneeKind,
        @Param("name") name: String,
    ): List<IssueNewsItem>

    /**
     * Every row about one comment, however many people were told.
     *
     * One event is written per audience, so forgetting a comment is a delete
     * over a set rather than over a row.
     */
    fun deleteByCommentId(commentId: Long)

    /** The same rows, for a test that wants to see them go. */
    fun findByCommentId(commentId: Long): List<IssueNewsItem>
}

/** Who has read how far. */
class IssueNewsReadKey(
    val workspaceId: Long = 0,
    val readerKind: AssigneeKind? = null,
    val readerName: String = "",
) : Serializable

/**
 * How far through the news one reader has got.
 *
 * Kept here rather than handed back for the caller to remember: an assistant
 * restarted between sessions remembers nothing, and a cursor it forgets means
 * either a week of events repeated or a day of them silently skipped.
 */
@Entity
@Table(name = "issue_news_read")
@IdClass(IssueNewsReadKey::class)
class IssueNewsRead(
    @Id
    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    @Id
    @Enumerated(EnumType.STRING)
    @Column(name = "reader_kind", nullable = false, length = 16)
    val readerKind: AssigneeKind,

    @Id
    @Column(name = "reader_name", nullable = false, length = 120)
    val readerName: String,

    @Column(name = "last_id", nullable = false)
    var lastId: Long,

    @Column(nullable = false)
    var at: OffsetDateTime = OffsetDateTime.now(),
)

interface IssueNewsReadRepository : JpaRepository<IssueNewsRead, IssueNewsReadKey> {

    @Query(
        "select r from IssueNewsRead r where r.workspaceId = :workspaceId " +
            "and r.readerKind = :kind and lower(r.readerName) = lower(:name)",
    )
    fun forReader(
        @Param("workspaceId") workspaceId: Long,
        @Param("kind") kind: AssigneeKind,
        @Param("name") name: String,
    ): IssueNewsRead?
}
