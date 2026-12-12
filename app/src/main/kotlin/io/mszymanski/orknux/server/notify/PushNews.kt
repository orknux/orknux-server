package io.mszymanski.orknux.server.notify

import com.interaso.webpush.VapidKeys
import com.interaso.webpush.WebPush
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.connector.security.SecretCipher
import io.mszymanski.orknux.server.attachment.InstallationSetting
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.IssueNewsItem
import io.mszymanski.orknux.server.issue.IssueNewsKind
import io.mszymanski.orknux.server.security.InstallationAddress
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.OffsetDateTime
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The bell's third delivery: what it rings, pushed to every browser its person
 * switched on - a phone's, so a reminder arrives in a pocket and not only on a
 * page nobody has open.
 *
 * Web Push: the browser's push service (Google's, Mozilla's, Apple's) is
 * handed a message encrypted for that one browser and signed with this
 * installation's VAPID key; it carries it to the device, whose service worker
 * shows it. The encryption and signing are [WebPush]'s - a library, per the
 * rule against hand-rolling protocol - and the request goes out through
 * [ProxyRouter], like every other outbound call.
 *
 * Like the mail it decides nothing about audience: it is handed the rows the
 * news desk wrote. Off the committing thread, bounded, and a push service that
 * fails costs a log line; one that says the subscription is gone loses it.
 */
@Service
class PushNews(
    private val subscriptions: PushSubscriptionRepository,
    private val settings: InstallationSettingRepository,
    private val cipher: SecretCipher,
    private val proxy: ProxyRouter,
    private val address: InstallationAddress,
    private val mapper: ObjectMapper,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    private val sending = ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(QUEUED),
        { Thread(it, "push-news").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy(),
    )

    @Volatile private var held: VapidKeys? = null

    /** The key a browser subscribes with, base64url: what `pushManager.subscribe` takes as `applicationServerKey`. */
    fun publicKey(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(keys().applicationServerKey)

    /** The rows the desk wrote, pushed to each person's devices. */
    fun post(items: List<IssueNewsItem>) {
        val people = items.filter { it.audienceKind == AssigneeKind.USER }
        if (people.isEmpty()) return
        sending.execute {
            people.forEach { item ->
                runCatching { send(item.audienceName, said(item)) }
                    .onFailure { log.warn("Could not push news to {}: {}", item.audienceName, it.message) }
            }
        }
    }

    /** Sends [message] to every device [user] switched on; answers how many took it. */
    fun send(user: String, message: Message): Int {
        val devices = subscriptions.findByUserNameIgnoreCase(user)
        if (devices.isEmpty()) return 0
        val push = WebPush(subject(), keys())
        val body = mapper.writeValueAsBytes(mapOf("title" to message.title, "body" to message.body, "url" to message.url, "tag" to message.tag))
        var delivered = 0
        devices.forEach { device ->
            val encrypted = push.getBody(body, decoded(device.p256dh), decoded(device.auth))
            val headers = push.getHeaders(device.endpoint, TTL_SECONDS, null, WebPush.Urgency.High)
            val request = HttpRequest.newBuilder(URI.create(device.endpoint))
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .POST(HttpRequest.BodyPublishers.ofByteArray(encrypted))
                .also { builder -> headers.forEach { (name, value) -> builder.header(name, value) } }
                .build()
            val answer = proxy.client().send(proxy.authorized(request), HttpResponse.BodyHandlers.ofString())
            when (push.getSubscriptionState(answer.statusCode(), answer.body())) {
                WebPush.SubscriptionState.ACTIVE -> {
                    delivered += 1
                    device.lastSentAt = OffsetDateTime.now()
                    subscriptions.save(device)
                }
                WebPush.SubscriptionState.EXPIRED -> {
                    log.info("A push subscription of {} is gone, and was removed", user)
                    subscriptions.delete(device)
                }
            }
        }
        return delivered
    }

    /** What a notification says, as a lock screen shows it. */
    data class Message(val title: String, val body: String, val url: String?, val tag: String? = null)

    private fun said(item: IssueNewsItem): Message {
        val base = address.base().trimEnd('/')
        val url = item.link?.let { if (it.startsWith("/")) base + it else it }
            ?: item.taskId?.let { "$base/workspace/${item.workspaceId}/tasks/$it" }
            ?: item.issueNumber?.let { "$base/workspace/${item.workspaceId}/issues/$it" }
        val title = when (item.kind) {
            IssueNewsKind.NOTE -> item.actor
            IssueNewsKind.TASK_WAITING -> "A task is waiting for you"
            IssueNewsKind.TASK_FINISHED -> "A task has finished"
            else -> "#${item.issueNumber} ${item.issueTitle.orEmpty()}".trim()
        }
        // Like the mail's subject: what a lock screen shows without anybody choosing to look. A note is
        // what the person asked to be told; anything else is said by what happened, never by what was written.
        val body = when (item.kind) {
            IssueNewsKind.NOTE -> item.says.orEmpty()
            IssueNewsKind.TASK_WAITING, IssueNewsKind.TASK_FINISHED -> item.taskTitle.orEmpty()
            IssueNewsKind.ASSIGNED -> "${item.actor} assigned it to you"
            IssueNewsKind.COMMENT -> "${item.actor} commented"
            IssueNewsKind.MENTIONED -> "${item.actor} mentioned you"
            IssueNewsKind.OPENED -> "${item.actor} opened it"
            IssueNewsKind.OBSERVING -> "${item.actor} added you"
            IssueNewsKind.STATUS -> "${item.actor} changed its status"
            IssueNewsKind.LINKED -> "${item.actor} linked it"
        }
        return Message(title.take(TITLE_MOST), body.take(BODY_MOST), url, "news-${item.id}")
    }

    /**
     * Who the push services are told sent it: the installation's address
     * where it is https, else a mailbox - the standard asks for one or the
     * other, so a service can write to somebody about a sender misbehaving.
     */
    private fun subject(): String {
        val base = address.base().trim()
        return if (base.startsWith("https://")) base else "mailto:push@orknux.invalid"
    }

    /** This installation's VAPID key pair: made once, the private half kept encrypted. */
    @Synchronized
    private fun keys(): VapidKeys {
        held?.let { return it }
        val public = settings.findByIdOrNull(PUBLIC_KEY)?.value
        val private = settings.findByIdOrNull(PRIVATE_KEY)?.value?.let(cipher::decrypt)
        val keys = if (public != null && private != null) {
            VapidKeys.create(public, private)
        } else {
            VapidKeys.generate().also { made ->
                settings.save(InstallationSetting(name = PUBLIC_KEY, value = made.x509PublicKey, lastModifiedBy = "Orknux"))
                settings.save(InstallationSetting(name = PRIVATE_KEY, value = requireNotNull(cipher.encrypt(made.pkcs8PrivateKey)), lastModifiedBy = "Orknux"))
            }
        }
        held = keys
        return keys
    }

    private fun decoded(text: String): ByteArray =
        Base64.getUrlDecoder().decode(text.trim().replace('+', '-').replace('/', '_').trimEnd('='))

    private companion object {
        const val PUBLIC_KEY = "push.vapid.public"
        const val PRIVATE_KEY = "push.vapid.private"
        const val QUEUED = 500
        const val TIMEOUT_SECONDS = 15L
        /** How long a push service holds one for a device that is off: a day, after which the news is in the bell anyway. */
        const val TTL_SECONDS = 86_400
        const val TITLE_MOST = 120
        const val BODY_MOST = 400
    }
}
