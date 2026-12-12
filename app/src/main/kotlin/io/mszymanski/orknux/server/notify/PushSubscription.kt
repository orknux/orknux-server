package io.mszymanski.orknux.server.notify

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import java.time.OffsetDateTime

/**
 * One browser a person switched on for push - a phone's, a desktop's - as its
 * push service handed it over: where to post, and the two keys a message is
 * encrypted for. Whoever holds the browser can read what is sent here, which
 * is why only its own person can add or remove it.
 */
@Entity
@Table(name = "push_subscription")
class PushSubscription(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "user_name", nullable = false, length = 120)
    val userName: String,

    @Column(nullable = false, length = 1000)
    val endpoint: String,

    @Column(nullable = false, length = 200)
    var p256dh: String,

    @Column(nullable = false, length = 100)
    var auth: String,

    /** What the person called it, or what the browser said it was: "Pixel 8, Chrome". */
    @Column(length = 200)
    var label: String? = null,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "last_sent_at")
    var lastSentAt: OffsetDateTime? = null,
)

interface PushSubscriptionRepository : JpaRepository<PushSubscription, Long> {
    fun findByUserNameIgnoreCase(userName: String): List<PushSubscription>

    fun findByEndpoint(endpoint: String): PushSubscription?
}

/**
 * A notification asked for later - "in two hours" - held until it is due and
 * then written to the bell like one sent at once; see [PersonNotifications].
 */
@Entity
@Table(name = "person_notification")
class PersonNotification(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    @Column(name = "user_name", nullable = false, length = 120)
    val userName: String,

    @Column(name = "agent_name", nullable = false, length = 120)
    val agentName: String,

    @Column(nullable = false, columnDefinition = "text")
    val body: String,

    @Column(length = 500)
    val link: String? = null,

    @Column(name = "session_id")
    val sessionId: Long? = null,

    @Column(name = "due_at", nullable = false)
    val dueAt: OffsetDateTime,

    @Column(name = "sent_at")
    var sentAt: OffsetDateTime? = null,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),
)

interface PersonNotificationRepository : JpaRepository<PersonNotification, Long> {
    fun findBySentAtIsNullAndDueAtLessThanEqualOrderByDueAtAsc(now: OffsetDateTime): List<PersonNotification>

    fun findByWorkspaceIdAndSentAtIsNullOrderByDueAtAsc(workspaceId: Long): List<PersonNotification>
}
