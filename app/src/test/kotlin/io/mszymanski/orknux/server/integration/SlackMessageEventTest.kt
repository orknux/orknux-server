package io.mszymanski.orknux.server.integration

import com.slack.api.bolt.request.RequestHeaders
import com.slack.api.bolt.request.builtin.EventRequest
import com.slack.api.bolt.util.EventsApiPayloadParser
import com.slack.api.model.event.AppMentionEvent
import com.slack.api.model.event.MessageEvent
import com.slack.api.model.event.MessageFileShareEvent
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.IncomingAction
import io.mszymanski.orknux.connector.connection.IncomingEvent
import io.mszymanski.orknux.connector.connection.SlackBotUsers
import io.mszymanski.orknux.connector.connection.SlackClients
import io.mszymanski.orknux.connector.connection.SlackListener
import io.mszymanski.orknux.connector.connection.SlackProperties
import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.connector.proxy.ProxyRuleSource
import io.mszymanski.orknux.server.security.plainCredentials
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.context.ApplicationEventPublisher
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What a Slack message becomes on its way to a trigger.
 *
 * **`parent_user_id` is the thing being pinned here.** The whole of a reply
 * trigger rests on it: Slack puts the author of a thread's parent message on
 * every reply, and a bot token is a Slack user, so "a reply to something we
 * wrote" is that id against our own. If the SDK did not surface it there would
 * be no feature, so the first test takes a payload in the shape Slack sends and
 * runs it through the SDK's own parser — `EventRequest` and
 * `EventsApiPayloadParser`, which is exactly what Bolt hands a handler — rather
 * than constructing a `MessageEvent` by hand and proving only that Kotlin can
 * set a field.
 *
 * The rest is the listener itself, called the way a socket calls it. Nothing
 * here opens one and nothing reaches the network: `auth.test` is answered by a
 * stand-in on the loopback address, the way every other Slack test here answers
 * it.
 */
class SlackMessageEventTest {

    private lateinit var api: HttpServer

    /** Keyed by method name and answered verbatim. */
    private val answers = ConcurrentHashMap<String, String>()

    /** What the listener published, in order. */
    private val raised = CopyOnWriteArrayList<IncomingEvent>()
    /** The thread lines said to whoever shows the working mark. */
    private val spoken = java.util.concurrent.CopyOnWriteArrayList<io.mszymanski.orknux.connector.connection.SlackThreadSpoken>()

    @BeforeEach
    fun start() {
        answers.clear()
        raised.clear()
        answers["auth.test"] = ourselves(OUR_BOT)

        // The SDK works out which class a `message` payload is by looking up a
        // table that registering a handler fills in. `App.event(MessageEvent)`
        // is what fills it in the application; here nothing has opened an app,
        // so the same registration is made by hand and the parse below is the
        // one Bolt would do.
        EventsApiPayloadParser.getEventTypeAndSubtype(MessageEvent::class.java)
        EventsApiPayloadParser.getEventTypeAndSubtype(AppMentionEvent::class.java)
        EventsApiPayloadParser.getEventTypeAndSubtype(MessageFileShareEvent::class.java)

        api = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        api.createContext("/") { exchange ->
            respond(exchange, answers[exchange.requestURI.path.substringAfterLast('/')] ?: """{"ok":true}""")
        }
        api.start()
    }

    @AfterEach
    fun stop() = api.stop(0)

    /**
     * The one that had to be checked before any of this was worth building.
     *
     * The body is a `message` event as Slack sends one over Socket Mode, and it
     * is parsed by the SDK rather than by the test. `parentUserId` coming out of
     * the far end holding `parent_user_id` is what the reply trigger is built
     * on.
     */
    @Test
    fun `a thread reply arrives carrying the parent's author`() {
        val request = EventRequest(threadReplyPayload(), RequestHeaders(emptyMap()))

        val message = EventsApiPayloadParser.buildEventPayload<MessageEvent>(request).event

        assertThat(message.parentUserId).isEqualTo(OUR_BOT)
        assertThat(message.threadTs).isEqualTo("1700000000.000100")
        assertThat(message.ts).isEqualTo("1700000000.000200")
        assertThat(message.user).isEqualTo("U0000ALICE")
        assertThat(message.channel).isEqualTo("C0000000001")
    }

    /** And a message that is not in a thread has neither, which is how they are told apart. */
    @Test
    fun `a message outside a thread carries no parent and no thread`() {
        val request = EventRequest(plainMessagePayload(), RequestHeaders(emptyMap()))

        val message = EventsApiPayloadParser.buildEventPayload<MessageEvent>(request).event

        assertThat(message.parentUserId).isNull()
        assertThat(message.threadTs).isNull()
    }

    @Test
    fun `a plain message is one event, and says where it came from`() {
        listener().receive(CONNECTION_ID, WORKSPACE_ID, parsed(plainMessagePayload()), "T00000001")

        val published = await1()
        assertThat(published.map { it.action }).containsExactly(IncomingAction.MESSAGE)
        assertThat(published.single().text).isEqualTo("the build is red again")
        assertThat(published.single().context)
            .containsEntry("channel", "C0000000001")
            .containsEntry("user", "U0000ALICE")
            .containsEntry("ts", "1700000000.000300")
            // No thread, so a reply to this one starts a thread on the message.
            .containsEntry("threadTs", "1700000000.000300")
            .containsEntry("channelType", "channel")
            .containsEntry("slackWorkspaceId", "T00000001")
            .doesNotContainKey("parentUserId")
    }

    /**
     * A direct message to the bot is a mention as well: Slack sends no
     * `app_mention` in a DM, so a mention trigger never heard one. Asked for as
     * "make sure the Slack trigger also works for direct messages".
     */
    @Test
    fun `a direct message is a message and a mention`() {
        listener().receive(
            CONNECTION_ID, WORKSPACE_ID,
            parsed(plainMessagePayload().replace("\"channel_type\": \"channel\"", "\"channel_type\": \"im\"").replace("\"channel_type\":\"channel\"", "\"channel_type\":\"im\"")),
            "T00000001",
        )

        val published = await(2)
        assertThat(published.map { it.action }).containsExactlyInAnyOrder(IncomingAction.MESSAGE, IncomingAction.MENTION)
        val mention = published.single { it.action == IncomingAction.MENTION }
        assertThat(mention.text).isEqualTo("the build is red again")
        assertThat(mention.context).containsEntry("channelType", "im").containsEntry("threadTs", "1700000000.000300")
    }

    /**
     * Two events from one message, on purpose.
     *
     * A reply is a message, and a definition waiting on messages in a channel
     * should not stop hearing them because somebody used a thread. Which of the
     * two a trigger wants is the trigger's business.
     */
    @Test
    fun `a thread reply is both a message and a reply, and carries the parent through`() {
        listener().receive(CONNECTION_ID, WORKSPACE_ID, parsed(threadReplyPayload()), "T00000001")

        val published = await(2)
        assertThat(published.map { it.action })
            .containsExactlyInAnyOrder(IncomingAction.MESSAGE, IncomingAction.REPLY)
        assertThat(published.map { it.context["parentUserId"] }).containsOnly(OUR_BOT)
        // Where an answer goes: into the thread, not beside it.
        assertThat(published.map { it.context["threadTs"] }).containsOnly("1700000000.000100")
        // And said to the working mark, which Slack took off with this line, whether or not a trigger watches for it.
        assertThat(spoken).singleElement().satisfies({
            assertThat(it.channel).isEqualTo(published.first().context["channel"])
            assertThat(it.threadTs).isEqualTo("1700000000.000100")
        })
    }

    /**
     * The loop guard, which is not optional.
     *
     * A workflow that answers in a thread it watches sees its own answer come
     * back as a reply to a message one of our bots wrote — which is precisely
     * what a reply trigger looks for — and would start itself again, and again.
     */
    @Test
    fun `a message from a bot raises nothing at all`() {
        listener().receive(CONNECTION_ID, WORKSPACE_ID, parsed(botReplyPayload()), "T00000001")

        assertThat(nothingArrives()).isEmpty()
        assertThat(spoken).describedAs("a bot's post is SlackPosted's, from where it was sent").isEmpty()
    }

    /** And the other half of it: our own bot user, where Slack sent no `bot_id`. */
    @Test
    fun `a message from this connection's own bot user raises nothing`() {
        listener().receive(CONNECTION_ID, WORKSPACE_ID, parsed(ourOwnMessagePayload()), "T00000001")

        assertThat(nothingArrives()).isEmpty()
    }

    /**
     * The upload, which was dropped on the floor for as long as this existed.
     *
     * Slack delivers a message carrying a file as its own event - `message`
     * with a `file_share` subtype, which the SDK models as its own class - and
     * nothing was registered for it. Bolt answered every one with `no handler
     * found`, so the message never reached a trigger: no text, no thread, and
     * no sign that a file had been attached at all.
     *
     * What that looked like from a channel is somebody attaching a PDF, asking
     * the bot about it, and the bot answering that it has no PDF. The mention
     * arrived; the upload did not; the agent was telling the truth about what
     * it had been handed.
     */
    @Test
    fun `an uploaded file arrives as a message, and says what was attached`() {
        listener().receive(CONNECTION_ID, WORKSPACE_ID, shared(fileSharePayload()), "T00000001")

        val published = await(2)
        assertThat(published.map { it.action })
            .describedAs("a file shared in a thread is a message and a reply, like any other")
            .containsExactlyInAnyOrder(IncomingAction.MESSAGE, IncomingAction.REPLY)
        assertThat(published.first().text).isEqualTo("here is the invoice")

        /*
         * Enough to decide with, and not the bytes. A file is fetched through
         * the plugin, with the token, when something decides it wants it - what
         * this carries is the id that fetch takes, and what the file is.
         */
        val files = published.first().context["files"]
        assertThat(files)
            .contains("\"id\":\"F0000000001\"")
            .contains("\"name\":\"invoice.pdf\"")
            .contains("\"mimetype\":\"application/pdf\"")
            .contains("\"size\":18452")
    }

    /**
     * A mention with nothing attached is still a mention.
     *
     * The regression this exists for, and it took every Slack trigger down for
     * a quarter of an hour: Slack leaves `files` out of an event that has
     * none, the SDK's getter is a platform type, and reading it into a
     * non-null `List<File>` compiles to a check that throws. One
     * NullPointerException per mention, inside the dispatcher where nobody was
     * left to tell, and not a single trigger fired.
     *
     * So the path with no files is asserted rather than assumed - which is the
     * path every ordinary message takes.
     */
    @Test
    fun `a mention carrying no files is published like any other`() {
        listener().publish(CONNECTION_ID, WORKSPACE_ID, mentioned(mentionPayload()), "T00000001")

        val published = await1()
        assertThat(published.single().action).isEqualTo(IncomingAction.MENTION)
        assertThat(published.single().text).isEqualTo("<@U0000OURBOT> what broke")
        assertThat(published.single().context).doesNotContainKey("files")
    }

    /** And one carrying a file says what came with it. */
    @Test
    fun `a mention carrying a file says what was attached`() {
        listener().publish(CONNECTION_ID, WORKSPACE_ID, mentioned(mentionWithFilePayload()), "T00000001")

        val files = await1().single().context["files"]
        assertThat(files).contains("\"id\":\"F0000000003\"").contains("\"name\":\"notes.txt\"")
    }

    /** An ordinary message says nothing about files, rather than saying none. */
    @Test
    fun `a message with nothing attached carries no files key`() {
        listener().receive(CONNECTION_ID, WORKSPACE_ID, parsed(plainMessagePayload()), "T00000001")

        assertThat(await1().single().context).doesNotContainKey("files")
    }

    /**
     * And the loop guard still holds on an upload.
     *
     * Slack puts no `bot_id` on a file share, so what catches this
     * installation's own upload is the author: a file posted through the plugin
     * was posted as the connection's own bot user. Without this an agent that
     * uploads into a thread it watches hands itself its own file, for ever.
     */
    @Test
    fun `an upload by this connection's own bot user raises nothing`() {
        listener().receive(CONNECTION_ID, WORKSPACE_ID, shared(ourOwnFileSharePayload()), "T00000001")

        assertThat(nothingArrives()).isEmpty()
    }

    /**
     * The same event twice is one event.
     *
     * Slack resends anything it does not see acknowledged within three
     * seconds, and everything that arrived while a process was down lands when
     * it comes back - so a copy is ordinary rather than exceptional. Ungarded,
     * each copy was another workflow run: another answer in the thread,
     * another turn billed, and a bot that reads as repeating itself. This
     * installation's history had three runs off one message in it before
     * anybody went looking.
     */
    @Test
    fun `a mention delivered twice is raised once`() {
        val same = mentionPayload()
        listener().let { one ->
            one.publish(CONNECTION_ID, WORKSPACE_ID, mentioned(same), "T00000001")
            one.publish(CONNECTION_ID, WORKSPACE_ID, mentioned(same), "T00000001")
        }

        assertThat(nothingArrives()).hasSize(1)
    }

    /**
     * And the two an ordinary message raises are still two.
     *
     * A message in a thread is a MESSAGE and a REPLY - different events about
     * the same words, and a definition waiting on either is entitled to its
     * one. What the guard drops is the same event again, not the other one.
     */
    @Test
    fun `a thread reply delivered twice is still one message and one reply`() {
        val same = threadReplyPayload()
        val one = listener()
        one.receive(CONNECTION_ID, WORKSPACE_ID, parsed(same), "T00000001")
        one.receive(CONNECTION_ID, WORKSPACE_ID, parsed(same), "T00000001")

        val published = nothingArrives()
        assertThat(published.map { it.action })
            .containsExactlyInAnyOrder(IncomingAction.MESSAGE, IncomingAction.REPLY)
    }

    /** Somebody sending the same words again is a different message, and runs. */
    @Test
    fun `the same words sent again are a different event`() {
        val one = listener()
        one.publish(CONNECTION_ID, WORKSPACE_ID, mentioned(mentionPayload()), "T00000001")
        one.publish(
            CONNECTION_ID,
            WORKSPACE_ID,
            mentioned(mentionPayload().replace("1700000000.000600", "1700000000.000601")),
            "T00000001",
        )

        assertThat(nothingArrives()).hasSize(2)
    }

    /** [SlackListener] as the application builds it, with Slack on the loopback address. */
    private fun listener(): SlackListener {
        val clients = SlackClients(ProxyRouter(ProxyRuleSource { emptyList() }))
        clients.webApi.config.methodsEndpointUrlPrefix = "http://${api.address.hostString}:${api.address.port}/api/"
        val repository = connections()
        return SlackListener(
            repository,
            ApplicationEventPublisher { published ->
                when (published) {
                    is io.mszymanski.orknux.connector.connection.SlackThreadSpoken -> spoken += published
                    else -> raised += published as IncomingEvent
                }
            },
            SlackProperties(),
            plainCredentials(),
            clients,
            SlackBotUsers(repository, plainCredentials(), clients),
        )
    }

    private fun connections(): WorkspaceConnectionRepository {
        val connection = WorkspaceConnection(
            id = CONNECTION_ID,
            workspaceId = WORKSPACE_ID,
            name = "Support Slack",
            type = ConnectionType.SLACK,
            url = "https://slack.com/api",
            secret = "xoxb-not-a-real-token",
        )
        val repository = mock(WorkspaceConnectionRepository::class.java)
        `when`(repository.findById(CONNECTION_ID)).thenReturn(Optional.of(connection))
        return repository
    }

    /** The SDK's own parse, so the test never sets a field the wire has to fill. */
    private fun parsed(body: String): MessageEvent =
        EventsApiPayloadParser.buildEventPayload<MessageEvent>(EventRequest(body, RequestHeaders(emptyMap()))).event

    /** The mention, parsed the way Bolt parses one. */
    private fun mentioned(body: String): AppMentionEvent =
        EventsApiPayloadParser.buildEventPayload<AppMentionEvent>(EventRequest(body, RequestHeaders(emptyMap()))).event

    /** The same, for the event Slack delivers an upload as. */
    private fun shared(body: String): MessageFileShareEvent =
        EventsApiPayloadParser.buildEventPayload<MessageFileShareEvent>(
            EventRequest(body, RequestHeaders(emptyMap())),
        ).event

    /** Publishing is handed to a virtual thread, so what arrives is waited for. */
    private fun await(count: Int): List<IncomingEvent> {
        await().atMost(FIVE_SECONDS).untilAsserted { assertThat(raised).hasSize(count) }
        return raised.toList()
    }

    private fun await1(): List<IncomingEvent> = await(1)

    /**
     * Nothing, proved by waiting rather than by looking straight away — a
     * dropped event and an event still on its way look identical for a moment.
     */
    private fun nothingArrives(): List<IncomingEvent> {
        Thread.sleep(SETTLE.toMillis())
        return raised.toList()
    }

    private fun ourselves(userId: String) =
        """{"ok":true,"team":"Acme","team_id":"T00000001","user":"orknux","user_id":"$userId","bot_id":"B0000000001"}"""

    /** A reply in a thread our bot started, in the shape Slack sends it. */
    private fun threadReplyPayload() = envelope(
        """
        {
          "type": "message",
          "channel": "C0000000001",
          "user": "U0000ALICE",
          "text": "on it",
          "ts": "1700000000.000200",
          "thread_ts": "1700000000.000100",
          "parent_user_id": "$OUR_BOT",
          "event_ts": "1700000000.000200",
          "channel_type": "channel"
        }
        """,
    )

    private fun plainMessagePayload() = envelope(
        """
        {
          "type": "message",
          "channel": "C0000000001",
          "user": "U0000ALICE",
          "text": "the build is red again",
          "ts": "1700000000.000300",
          "event_ts": "1700000000.000300",
          "channel_type": "channel"
        }
        """,
    )

    /** Somebody talking to the bot, with nothing attached. */
    private fun mentionPayload() = envelope(
        """
        {
          "type": "app_mention",
          "channel": "C0000000001",
          "user": "U0000ALICE",
          "text": "<@U0000OURBOT> what broke",
          "ts": "1700000000.000600",
          "event_ts": "1700000000.000600"
        }
        """,
    )

    /** And the same with a file on it. */
    private fun mentionWithFilePayload() = envelope(
        """
        {
          "type": "app_mention",
          "channel": "C0000000001",
          "user": "U0000ALICE",
          "text": "<@U0000OURBOT> what do you make of this",
          "ts": "1700000000.000700",
          "event_ts": "1700000000.000700",
          "files": [
            { "id": "F0000000003", "name": "notes.txt", "mimetype": "text/plain", "size": 12 }
          ]
        }
        """,
    )

    /**
     * Somebody attaching a file in a thread, as Slack sends it.
     *
     * The subtype is what makes this a different class in the SDK, and the
     * `files` array is the half that never reached anything.
     */
    private fun fileSharePayload() = envelope(
        """
        {
          "type": "message",
          "subtype": "file_share",
          "channel": "C0000000001",
          "user": "U0000ALICE",
          "text": "here is the invoice",
          "ts": "1700000000.000400",
          "thread_ts": "1700000000.000100",
          "parent_user_id": "U0000ALICE",
          "event_ts": "1700000000.000400",
          "channel_type": "channel",
          "files": [
            {
              "id": "F0000000001",
              "name": "invoice.pdf",
              "title": "invoice",
              "mimetype": "application/pdf",
              "filetype": "pdf",
              "size": 18452,
              "url_private": "https://files.slack.com/files-pri/T1-F0000000001/invoice.pdf"
            }
          ]
        }
        """,
    )

    /** The same shape, uploaded by this connection's own bot user. */
    private fun ourOwnFileSharePayload() = envelope(
        """
        {
          "type": "message",
          "subtype": "file_share",
          "channel": "C0000000001",
          "user": "$OUR_BOT",
          "text": "here is the report you asked for",
          "ts": "1700000000.000500",
          "thread_ts": "1700000000.000100",
          "event_ts": "1700000000.000500",
          "channel_type": "channel",
          "files": [
            { "id": "F0000000002", "name": "report.csv", "mimetype": "text/csv", "size": 91 }
          ]
        }
        """,
    )

    /** Somebody else's bot, answering in the same thread. */
    private fun botReplyPayload() = envelope(
        """
        {
          "type": "message",
          "channel": "C0000000001",
          "user": "U0000OTHER",
          "bot_id": "B0000000009",
          "text": "acknowledged",
          "ts": "1700000000.000400",
          "thread_ts": "1700000000.000100",
          "parent_user_id": "$OUR_BOT",
          "event_ts": "1700000000.000400",
          "channel_type": "channel"
        }
        """,
    )

    /** Our own bot, with no `bot_id` on it: the half `bot_id` alone would miss. */
    private fun ourOwnMessagePayload() = envelope(
        """
        {
          "type": "message",
          "channel": "C0000000001",
          "user": "$OUR_BOT",
          "text": "deploying now",
          "ts": "1700000000.000500",
          "thread_ts": "1700000000.000100",
          "parent_user_id": "$OUR_BOT",
          "event_ts": "1700000000.000500",
          "channel_type": "channel"
        }
        """,
    )

    private fun envelope(event: String) = """
        {
          "token": "not-a-real-token",
          "team_id": "T00000001",
          "api_app_id": "A00000001",
          "type": "event_callback",
          "event_id": "Ev00000001",
          "event_time": 1700000000,
          "event": $event
        }
    """.trimIndent()

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
        exchange.close()
    }

    private companion object {
        const val CONNECTION_ID = 7L
        const val WORKSPACE_ID = 3L

        /** The Slack user the connection's own bot token posts as. */
        const val OUR_BOT = "U0000ORKNU"

        val FIVE_SECONDS: Duration = Duration.ofSeconds(5)

        /** Long enough for a virtual thread to have run, short enough to be a test. */
        val SETTLE: Duration = Duration.ofMillis(750)
    }
}
