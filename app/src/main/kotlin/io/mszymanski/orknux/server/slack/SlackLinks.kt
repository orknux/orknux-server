package io.mszymanski.orknux.server.slack

import io.mszymanski.orknux.connector.connection.IncomingAction
import io.mszymanski.orknux.connector.connection.IncomingEvent
import io.mszymanski.orknux.connector.connection.OutgoingMessages
import io.mszymanski.orknux.connector.connection.SlackUser
import io.mszymanski.orknux.connector.connection.SlackUsers
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.OffsetDateTime

/*
 * A person's Slack account, linked to their Orknux account.
 *
 * What it is for: an agent answering somebody in a Slack direct message can
 * drive *their* Chrome - the browser tools need to know whose browser a
 * conversation means, and a Slack message names a Slack user, not anybody
 * here. The link is that answer, and it is proven from both ends: the code is
 * made by somebody signed in to Orknux, and it is sent from the Slack account
 * itself, in a direct message to the bot. Neither half alone can claim another
 * person's browser.
 */

@Entity
@Table(name = "slack_link")
class SlackLink(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    /** The Orknux username, as a chat's owner is held. */
    @Column(name = "user_id", nullable = false, length = 255)
    var userId: String = "",

    /** Which Slack the account is in; empty where the message did not say. */
    @Column(name = "slack_team_id", nullable = false, length = 40)
    val slackTeamId: String = "",

    @Column(name = "slack_user_id", nullable = false, length = 40)
    val slackUserId: String = "",

    /** How Slack named the person when they linked, for the Preferences list. */
    @Column(name = "slack_name", length = 255)
    var slackName: String? = null,

    /** The connection the code arrived on. */
    @Column(name = "connection_id")
    var connectionId: Long? = null,

    @Column(name = "linked_at", nullable = false)
    var linkedAt: OffsetDateTime = OffsetDateTime.now(),
)

interface SlackLinkRepository : JpaRepository<SlackLink, Long> {
    fun findByUserIdOrderByLinkedAtDesc(userId: String): List<SlackLink>
    fun findBySlackTeamIdAndSlackUserId(slackTeamId: String, slackUserId: String): SlackLink?
    fun findBySlackUserId(slackUserId: String): List<SlackLink>
}

@Entity
@Table(name = "slack_link_code")
class SlackLinkCode(
    /** SHA-256 of the code, hex: the code itself is shown once and never stored. */
    @Id
    @Column(name = "code_hash", nullable = false, length = 64)
    val codeHash: String = "",

    @Column(name = "user_id", nullable = false, length = 255)
    val userId: String = "",

    @Column(name = "expires_at", nullable = false)
    val expiresAt: OffsetDateTime = OffsetDateTime.now(),
)

interface SlackLinkCodeRepository : JpaRepository<SlackLinkCode, String> {
    fun findByUserId(userId: String): List<SlackLinkCode>
}

/**
 * A Link button's one-time link: made for the Slack user it was posted to, in
 * a direct message only they read, and spent by the Orknux account that opens
 * it and confirms. The other way round from [SlackLinkCode], which is made by
 * the Orknux account and sent from Slack.
 */
@Entity
@Table(name = "slack_link_offer")
class SlackLinkOffer(
    /** SHA-256 of the token, hex: the token is in the button's address and nowhere else. */
    @Id
    @Column(name = "token_hash", nullable = false, length = 64)
    val tokenHash: String = "",

    @Column(name = "slack_team_id", nullable = false, length = 40)
    val slackTeamId: String = "",

    @Column(name = "slack_user_id", nullable = false, length = 40)
    val slackUserId: String = "",

    /** How Slack names them, so the page can say whom it links. */
    @Column(name = "slack_name", length = 255)
    val slackName: String? = null,

    @Column(name = "connection_id")
    val connectionId: Long? = null,

    @Column(name = "workspace_id")
    val workspaceId: Long? = null,

    /** The direct message it was posted in, which hears that it worked. */
    @Column(name = "channel", length = 40)
    val channel: String? = null,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "expires_at", nullable = false)
    val expiresAt: OffsetDateTime = OffsetDateTime.now(),
)

interface SlackLinkOfferRepository : JpaRepository<SlackLinkOffer, String> {
    fun findBySlackUserId(slackUserId: String): List<SlackLinkOffer>

    /** One statement, so two at once - the Home tab opened twice - delete what is there rather than failing over each other's rows. */
    @Modifying
    @Query("DELETE FROM SlackLinkOffer o WHERE o.slackUserId = :slackUserId AND o.expiresAt < :now")
    fun deleteRunOut(slackUserId: String, now: OffsetDateTime): Int

    /** The name learnt after the offer was made; nothing where the offer has been spent since. */
    @Modifying
    @Query("UPDATE SlackLinkOffer o SET o.slackName = :name WHERE o.tokenHash = :tokenHash")
    fun name(tokenHash: String, name: String): Int
}

/** That an unlinked Slack user was offered the button unasked, by one bot - once, not on every message. */
@Entity
@Table(name = "slack_link_greeting")
@jakarta.persistence.IdClass(SlackLinkGreeting.Key::class)
class SlackLinkGreeting(
    @Id
    @Column(name = "slack_team_id", nullable = false, length = 40)
    val slackTeamId: String = "",

    @Id
    @Column(name = "slack_user_id", nullable = false, length = 40)
    val slackUserId: String = "",

    @Id
    @Column(name = "connection_id", nullable = false)
    val connectionId: Long = 0,

    @Column(name = "greeted_at", nullable = false)
    val greetedAt: OffsetDateTime = OffsetDateTime.now(),
) {
    data class Key(val slackTeamId: String = "", val slackUserId: String = "", val connectionId: Long = 0) : java.io.Serializable
}

interface SlackLinkGreetingRepository : JpaRepository<SlackLinkGreeting, SlackLinkGreeting.Key> {
    /** Whether [slackUserId] of [slackTeamId] was greeted on any connection: several can share one Slack app. */
    fun existsBySlackTeamIdAndSlackUserId(slackTeamId: String, slackUserId: String): Boolean
}

/**
 * The message that links: `link K7QM4XPA`, with or without `!` or `/` in
 * front, alone in a direct message to the bot. One predicate, read by both the
 * listener that links and the trigger listener that must leave such a message
 * alone - a code is not something a workflow should be started with.
 */
object SlackLinkMessages {
    private val LINK = Regex("""^\s*[!/]?link\s+([A-Za-z0-9-]{6,20})\s*$""", RegexOption.IGNORE_CASE)
    private val PAIR = Regex("""^\s*[!/]?pair(\s+(my\s+)?(chrome|browser|extension))?\s*[.!]?\s*$""", RegexOption.IGNORE_CASE)
    private val ASK = Regex("""^\s*[!/]?link(\s+(my\s+)?(slack\s+)?account)?\s*[.!]?\s*$""", RegexOption.IGNORE_CASE)

    /** Whether a Slack message's context is a one-to-one direct message with the bot. */
    fun isDirect(context: Map<String, String>): Boolean =
        context["source"] == null && (context["channelType"] == "im" || context["channel"]?.startsWith("D") == true)

    /** The code in [event], where it is a link message in a direct message; null otherwise. */
    fun codeIn(event: IncomingEvent): String? {
        if (!isDirect(event.context)) return null
        return LINK.find(event.text.orEmpty())?.groupValues?.get(1)?.let(::normalised)
    }

    /**
     * Whether [event] reads as asking to link, in other words than `link` -
     * "let's link my account in Orknux". Short, and naming an account, Slack
     * or Orknux beside the word: the button is posted, and the message still
     * goes to the agent, which is told the button is there.
     */
    fun mentionsLinking(event: IncomingEvent): Boolean {
        val text = event.text.orEmpty().lowercase()
        return isDirect(event.context) && text.length <= 120 && Regex("""\b(link|connect|pair)\w*\b""").containsMatchIn(text) &&
            Regex("""\b(account|slack|orknux|me)\b""").containsMatchIn(text)
    }

    /** Whether [event] asks for a Link button: `link` alone, in a direct message. */
    fun asksForButton(event: IncomingEvent): Boolean = isDirect(event.context) && ASK.matches(event.text.orEmpty())

    /** Whether [event] asks for the Chrome pairing buttons: `pair` alone, in a direct message. */
    fun asksForPairing(event: IncomingEvent): Boolean = isDirect(event.context) && PAIR.matches(event.text.orEmpty())

    /**
     * The thread an answer to [context]'s message belongs in: the one it was
     * written in, or null for a message at the top of the conversation, which
     * is answered there - a direct message's answer is not tucked under it.
     * The listener sets `threadTs` to the message's own `ts` when there is no
     * thread, so only a different one says the message is a reply.
     */
    fun threadOf(context: Map<String, String>): String? =
        context["threadTs"]?.takeIf { it != context["ts"] }

    fun claims(event: IncomingEvent): Boolean = codeIn(event) != null || asksForButton(event) || asksForPairing(event)

    /** As typed or as shown: case and dashes do not matter. */
    fun normalised(code: String): String = code.uppercase().replace("-", "")
}

/** Codes, links, and the answer to "who is this Slack user here". */
@Service
class SlackLinks(
    private val links: SlackLinkRepository,
    private val codes: SlackLinkCodeRepository,
    private val offers: SlackLinkOfferRepository,
    private val events: org.springframework.context.ApplicationEventPublisher,
) {

    /**
     * A one-time link's token for [slackUserId], valid [OFFER_MINUTES]
     * minutes. Kept only as its hash; the token is handed back once, for the
     * button's address.
     */
    @Transactional
    fun offer(teamId: String?, slackUserId: String, name: String?, connectionId: Long?, workspaceId: Long?, channel: String?): String {
        val now = OffsetDateTime.now()
        // Spent and run-out offers of this person go as a new one is made: nothing else sweeps them.
        offers.deleteRunOut(slackUserId, now)
        val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        val token = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        offers.save(SlackLinkOffer(hash(token), teamId.orEmpty(), slackUserId, name, connectionId, workspaceId, channel, now, now.plusMinutes(OFFER_MINUTES)))
        return token
    }

    /** Says how Slack names the person [token] was offered to, where that was asked after the button was shown. */
    @Transactional
    fun nameOffer(token: String, name: String) {
        offers.name(hash(token), name)
    }

    /** Takes back an offer whose button never reached Slack, so it is not counted as shown. */
    @Transactional
    fun withdraw(token: String) {
        offers.deleteById(hash(token))
    }

    /** The still-valid offer [token] is, or null. */
    fun offerOf(token: String): SlackLinkOffer? =
        offers.findByIdOrNull(hash(token.trim()))?.takeIf { it.expiresAt.isAfter(OffsetDateTime.now()) }

    /** Whether an offer was made [slackUserId] within the last [seconds], which a second button would only repeat. */
    fun offeredLately(slackUserId: String, seconds: Long): Boolean {
        val since = OffsetDateTime.now().minusSeconds(seconds)
        return offers.findBySlackUserId(slackUserId).any { it.createdAt.isAfter(since) }
    }

    /** Links [token]'s Slack account to [userId], spending the token; null where it is unknown, spent or run out. */
    @Transactional
    fun accept(token: String, userId: String): Pair<SlackLink, SlackLinkOffer>? {
        val held = offerOf(token) ?: return null
        offers.delete(held)
        return link(userId, held.slackTeamId, held.slackUserId, held.slackName, held.connectionId) to held
    }

    /** A fresh code for [userId], replacing any it had: one at a time, valid [CODE_MINUTES] minutes. */
    @Transactional
    fun start(userId: String): Pair<String, OffsetDateTime> {
        codes.deleteAll(codes.findByUserId(userId))
        val code = (1..CODE_LENGTH).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")
        val expires = OffsetDateTime.now().plusMinutes(CODE_MINUTES)
        codes.save(SlackLinkCode(hash(code), userId, expires))
        return code to expires
    }

    /** The Orknux user a still-valid [code] was made for, spending it; null where there is none. */
    @Transactional
    fun spend(code: String): String? {
        val held = codes.findByIdOrNull(hash(SlackLinkMessages.normalised(code))) ?: return null
        codes.delete(held)
        return held.userId.takeIf { held.expiresAt.isAfter(OffsetDateTime.now()) }
    }

    /**
     * Links the Slack account to [userId]. An account linked before - to
     * somebody else, too - is moved: whoever can send from the Slack account
     * and is signed in here is who it belongs to now.
     */
    @Transactional
    fun link(userId: String, teamId: String?, slackUserId: String, name: String?, connectionId: Long?): SlackLink {
        val team = teamId.orEmpty()
        val held = links.findBySlackTeamIdAndSlackUserId(team, slackUserId)
            ?: SlackLink(slackTeamId = team, slackUserId = slackUserId)
        held.userId = userId
        held.slackName = name
        held.connectionId = connectionId
        held.linkedAt = OffsetDateTime.now()
        return links.save(held).also { events.publishEvent(SlackLinkChanged(it.slackTeamId, it.slackUserId, it.connectionId)) }
    }

    /** Every Slack account linked to the Orknux user [userId]. */
    fun linksOf(userId: String): List<SlackLink> = links.findByUserIdOrderByLinkedAtDesc(userId)

    /** The Orknux user the Slack account is linked to, or null. Matched on the team where both know it. */
    fun userFor(teamId: String?, slackUserId: String): String? = linkFor(teamId, slackUserId)?.userId

    /** The link the Slack account has, or null: the one on its team where both know it, else its only one. */
    fun linkFor(teamId: String?, slackUserId: String): SlackLink? {
        teamId?.takeIf { it.isNotEmpty() }?.let { team -> links.findBySlackTeamIdAndSlackUserId(team, slackUserId)?.let { return it } }
        return links.findBySlackUserId(slackUserId).singleOrNull()
    }

    /**
     * Whether [userId] holds a link to the Slack account - the team matching
     * where both say one, as the session privacy query compares them.
     */
    fun isLinked(userId: String, teamId: String?, slackUserId: String): Boolean =
        links.findBySlackUserId(slackUserId).any { it.userId == userId && (it.slackTeamId.isEmpty() || teamId == null || it.slackTeamId == teamId) }

    private fun hash(code: String): String =
        MessageDigest.getInstance("SHA-256").digest(code.toByteArray()).joinToString("") { "%02x".format(it) }

    private val random = SecureRandom()

    companion object {
        /** No 0/O, 1/I/L: read off a screen and typed. */
        const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        const val CODE_LENGTH = 8
        const val CODE_MINUTES = 10L
        /** Long enough to sign in first, short enough that a forwarded one is soon worthless. */
        const val OFFER_MINUTES = 15L
        const val TOKEN_BYTES = 24
    }
}

/**
 * Hears `link CODE` in a direct message to the bot, links the account, and
 * answers in the same conversation. Only the MESSAGE event: a direct message
 * is raised as a mention too, and linking twice would answer twice.
 */
@Service
class SlackLinkListener(
    private val links: SlackLinks,
    private val users: SlackUsers,
    private val outgoing: OutgoingMessages,
    private val audit: WorkspaceAuditRecorder,
    private val buttons: SlackLinkButtons,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener
    fun onIncomingEvent(event: IncomingEvent) {
        if (event.action != IncomingAction.MESSAGE) return
        if (SlackLinkMessages.asksForButton(event)) {
            buttons.offerTo(event, SlackLinkButtons.ASKED)
            return
        }
        if (SlackLinkMessages.asksForPairing(event)) {
            buttons.pairingTo(event)
            return
        }
        val code = SlackLinkMessages.codeIn(event)
        if (code == null) {
            if (!SlackLinkMessages.isDirect(event.context)) return
            // `!claude` is answered by SlackClaudeListener, which offers the button itself where nobody is linked.
            if (SlackClaudeMessages.command(event.text) != null) return
            // Asked in their own words: the button now, beside the agent's answer.
            if (SlackLinkMessages.mentionsLinking(event) && buttons.unlinked(event)) {
                buttons.offerTo(event, SlackLinkButtons.ASKED, unlessRecent = true)
                return
            }
            // Anything else said to the bot directly: offered the button once, unasked, where nobody linked them yet.
            buttons.greet(event)
            return
        }
        val slackUser = event.context["user"] ?: return
        val channel = event.context["channel"] ?: return
        val owner = links.spend(code)
        val answer = if (owner == null) {
            "That code is not one Orknux knows, or it has run out. Open the link again for a new one."
        } else {
            val named = (users.info(event.connectionId, slackUser, event.workspaceId) as? SlackUser.Found)
                ?.let { it.displayName ?: it.realName ?: it.name }
            links.link(owner, event.context["slackWorkspaceId"], slackUser, named, event.connectionId)
            audit.recordAutomated(null, WorkspaceAuditCategory.INTEGRATION, "Slack account ${named ?: slackUser} linked to $owner", owner)
            "Linked to the Orknux account $owner. When you ask me for something in your browser here, I use your Chrome extension."
        }
        runCatching { outgoing.send(event.connectionId, channel, answer, SlackLinkMessages.threadOf(event.context), event.workspaceId) }
            .onFailure { log.warn("Could not answer a Slack link message on connection {}", event.connectionId, it) }
    }
}

/** A linked Slack account, as Preferences lists it. */
data class SlackLinkView(val id: Long, val slackTeamId: String, val slackUserId: String, val slackName: String?, val linkedAt: String)

data class SlackLinkCodeView(val code: String, val expiresAt: String, val message: String)

/** What a Link button's page asks to be confirmed: which Slack user, and whom they are linked to now. */
data class SlackLinkOfferView(val slackTeamId: String, val slackUserId: String, val slackName: String?, val expiresAt: String, val linkedTo: String?)

/** The signed-in person's own Slack links: start one, list them, take one away. */
@Controller
class SlackLinkAPI(
    private val links: SlackLinks,
    private val rows: SlackLinkRepository,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    private val outgoing: OutgoingMessages,
    private val events: org.springframework.context.ApplicationEventPublisher,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * A Link button's link, for the page to say whom it would link before
     * anything is done; null where it is unknown, spent or run out. Signed-in
     * only, as accepting it is.
     */
    @QueryMapping
    fun slackLinkOffer(@Argument token: String): SlackLinkOfferView? {
        access.requireSignedIn()
        val offer = links.offerOf(token) ?: return null
        return SlackLinkOfferView(offer.slackTeamId, offer.slackUserId, offer.slackName, offer.expiresAt.toString(), links.userFor(offer.slackTeamId, offer.slackUserId))
    }

    /**
     * Links the Slack account a Link button was posted to, to the signed-in
     * person, and says so in the direct message it came from. Only after the
     * page asked them to confirm whom it links: somebody could hand them a link
     * made for their own Slack account, and confirming that is what stops it.
     */
    @MutationMapping
    fun acceptSlackLinkOffer(@Argument token: String): SlackLinkView? {
        access.requireSignedIn()
        val (linked, offer) = links.accept(token, me()) ?: return null
        audit.record(null, WorkspaceAuditCategory.INTEGRATION, "Slack account ${linked.slackName ?: linked.slackUserId} linked to ${linked.userId} from a Link button")
        val connection = offer.connectionId
        val channel = offer.channel
        if (connection != null && channel != null) {
            runCatching {
                outgoing.send(connection, channel, "Linked to the Orknux account ${linked.userId}. What you write to me here is yours now: your private memories, your MCP servers and your browser.", null, offer.workspaceId)
            }.onFailure { log.warn("Could not say a Slack link worked on connection {}", connection, it) }
        }
        return view(linked)
    }

    @QueryMapping
    fun mySlackLinks(): List<SlackLinkView> {
        access.requireSignedIn()
        return rows.findByUserIdOrderByLinkedAtDesc(me()).map(::view)
    }

    /** A code to send the bot, and the whole message to send, ready to copy. */
    @MutationMapping
    fun startSlackLink(): SlackLinkCodeView {
        access.requireSignedIn()
        val (code, expires) = links.start(me())
        return SlackLinkCodeView(code, expires.toString(), "link $code")
    }

    @MutationMapping
    @Transactional
    fun unlinkSlack(@Argument id: Long): Boolean {
        access.requireSignedIn()
        val held = rows.findByIdOrNull(id)?.takeIf { it.userId == me() } ?: return false
        rows.delete(held)
        events.publishEvent(SlackLinkChanged(held.slackTeamId, held.slackUserId, held.connectionId))
        audit.record(null, WorkspaceAuditCategory.INTEGRATION, "Slack account ${held.slackName ?: held.slackUserId} unlinked from ${held.userId}")
        return true
    }

    private fun me(): String = SecurityContextHolder.getContext().authentication?.name ?: throw io.mszymanski.orknux.server.security.SignInRequiredException()

    private fun view(link: SlackLink) =
        SlackLinkView(requireNotNull(link.id), link.slackTeamId, link.slackUserId, link.slackName, link.linkedAt.toString())
}

/** A Slack account was linked or unlinked: what is drawn for it in Slack - its Home tab - is drawn again. */
data class SlackLinkChanged(val slackTeamId: String, val slackUserId: String, val connectionId: Long?)
