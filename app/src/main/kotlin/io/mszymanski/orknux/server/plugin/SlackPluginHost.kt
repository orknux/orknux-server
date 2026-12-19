package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.Delivery
import io.mszymanski.orknux.connector.connection.LinkedMessage
import io.mszymanski.orknux.connector.connection.Mention
import io.mszymanski.orknux.connector.connection.OutgoingMessages
import io.mszymanski.orknux.connector.connection.Reaction
import io.mszymanski.orknux.connector.connection.SlackMentions
import io.mszymanski.orknux.connector.connection.SlackMessages
import io.mszymanski.orknux.connector.connection.SlackReactions
import io.mszymanski.orknux.connector.connection.SlackSearch
import io.mszymanski.orknux.connector.connection.SlackDirectory
import io.mszymanski.orknux.connector.connection.SlackSearched
import io.mszymanski.orknux.connector.connection.SlackTargetKind
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionService
import io.mszymanski.orknux.connector.connection.SlackThreads
import io.mszymanski.orknux.connector.connection.SlackUser
import io.mszymanski.orknux.connector.connection.SlackUsers
import io.mszymanski.orknux.connector.connection.Thread
import io.mszymanski.orknux.connector.connection.SlackUploads
import io.mszymanski.orknux.connector.connection.Upload
import io.mszymanski.orknux.connector.connection.SlackDownload
import io.mszymanski.orknux.connector.connection.SlackRead
import io.mszymanski.orknux.connector.connection.SlackWebApi
import io.mszymanski.orknux.server.attachment.ChatAttachmentShelf
import io.mszymanski.orknux.workflow.script.PluginCapability
import io.mszymanski.orknux.workflow.script.PluginHost
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * What the server does on a plugin's behalf.
 *
 * The far side of the one door a plugin has out of its sandbox. It is here
 * rather than in the execution module because this is where the connections and
 * their credentials are, and the execution module goes on knowing nothing about
 * Slack — it knows only that a capability was granted and that something answers
 * it.
 *
 * **Everything crosses as JSON, both ways.** A plugin handed a live object could
 * walk from it to a class loader; a plugin handed a string can read the string.
 * That is what keeps this a door rather than a hole, and it is why nothing here
 * returns anything richer than text.
 *
 * A refusal is data rather than an exception. A plugin asking about a connection
 * that has been deleted needs to be able to say so — "that connection is gone"
 * is a sentence a workflow can act on, and an exception here would come out as a
 * plugin that failed for reasons nobody can read. Issue #316.
 */
@Component
class SlackPluginHost(
    private val threads: SlackThreads,
    private val messages: OutgoingMessages,
    private val reactions: SlackReactions,
    private val linked: SlackMessages,
    private val users: SlackUsers,
    private val mentions: SlackMentions,
    private val searches: SlackSearch,
    /** The editor's own ranking of members and channels for a partial name. Issue #377. */
    private val directory: SlackDirectory,
    /** Files put on Slack with the connection's own token, not a copy of it. */
    private val uploads: SlackUploads,
    /** Slack's read methods and file downloads, with the connection's own tokens. Issue #647. */
    private val webApi: SlackWebApi,
    private val connections: WorkspaceConnectionService,
    /** Which connections other workspaces lend the caller's, for a Slack named rather than numbered. */
    @param:org.springframework.context.annotation.Lazy private val sharing: io.mszymanski.orknux.server.sharing.WorkspaceSharing,
    private val mapper: ObjectMapper,
    /**
     * The other thing the server does on a caller's behalf; see
     * [NetworkPluginHost].
     *
     * One host object answers every capability, so this is where the second one
     * is reached from. A host per capability would mean the runner holding a
     * list and deciding which to ask, which is a decision with nothing in it.
     */
    private val network: NetworkPluginHost,
    /**
     * The third thing the server does on a caller's behalf, and the only one
     * that reaches nothing at all: see [SvgRenderer].
     */
    private val renderer: SvgRenderer,
    /**
     * And the fourth, which reaches nothing either: a page of a document,
     * drawn - see [PdfRenderer] for why something that writes a PDF needs it.
     */
    private val pdfs: PdfRenderer,
    /**
     * And the fifth: which connections the run's workspace holds, with no
     * credential among them. See [ConnectionsPluginHost]. Issue #597.
     */
    private val connectionList: ConnectionsPluginHost,
    /** And the sixth: a Kafka cluster's metadata, never a record. See [KafkaPluginHost]. */
    private val kafka: KafkaPluginHost,
    /** And the seventh: a mail, through an SMTP connection whose password stays here. See [MailPluginHost]. */
    private val mail: MailPluginHost,
) : PluginHost {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun ask(capability: PluginCapability, argument: String, on: Long?): String = when (capability) {
        PluginCapability.SLACK_READ_THREAD -> readThread(argument, on)
        PluginCapability.SLACK_POST_MESSAGE -> postMessage(argument, on)
        PluginCapability.SLACK_ADD_REACTION -> addReaction(argument, on)
        PluginCapability.SLACK_READ_MESSAGE -> readMessage(argument, on)
        PluginCapability.SLACK_READ_USER -> readUser(argument, on)
        PluginCapability.SLACK_MENTION -> mention(argument, on)
        PluginCapability.SLACK_SEARCH -> search(argument, on)
        PluginCapability.SLACK_SUGGEST -> suggest(argument, on)
        PluginCapability.SLACK_UPLOAD_FILE -> uploadFile(argument, on)
        PluginCapability.SLACK_WEB_API_READ -> webApiRead(argument, on)
        /*
         * No workspace scoping, and the reason is not that it was forgotten: a
         * request names an address rather than one of the workspace's own
         * things, so there is nothing here for a workspace to be the boundary
         * of. What bounds this is the proxy rules - and, for a plugin, the
         * grant as well; a workspace's own function has it without asking,
         * which is said at length on the capability and on NetworkPluginHost.
         */
        PluginCapability.NETWORK_REQUEST -> network.request(argument)

        /*
         * No workspace scoping either, and for a plainer reason than a
         * request's: what goes in is a string the caller already had and what
         * comes back is computed from it. There is no connection, no address
         * and no credential anywhere in it, so there is nothing for a
         * workspace to be the boundary of.
         */
        PluginCapability.RENDER_PNG -> renderPng(argument)

        /*
         * Its own door and its own grant. The reach is the same as the SVG
         * one's - nothing at all - but the parser is not, and an operator may
         * reasonably draw markup without handing documents to PDFBox. See the
         * note on the capability.
         */
        PluginCapability.RENDER_PDF -> renderPdf(argument)

        /*
         * Scoped like the Slack doors, and more strictly: there is no
         * connection id in the call at all, so the run's workspace is the
         * whole of what decides what is answered.
         */
        PluginCapability.CONNECTIONS_QUERY -> connectionList.query(argument, on)

        // Scoped like the Slack doors: a connection of another workspace reads as deleted.
        PluginCapability.KAFKA_READ_METADATA -> kafka.metadata(argument, on)
        PluginCapability.KAFKA_PRODUCE -> kafka.produce(argument, on)

        // Scoped like the Slack doors: a connection of another workspace reads as deleted.
        PluginCapability.MAIL_SEND -> mail.send(argument, on)
        // Its own door, bound by the runner with the plugin's key: never asked through here.
        PluginCapability.PLUGIN_STORE -> """{"error":"orknux.store is its own door"}"""
    }

    /**
     * `[base64, page, width]`, as the contract's helper sends it.
     *
     * The document arrives as base64 for the reason the picture leaves as
     * base64: what crosses this door is JSON, and bytes are not JSON. A plugin
     * that has just made a PDF already holds it in that shape.
     *
     * The answer carries more than the SVG door's does - the picture's size,
     * and the document's page count. `RENDERING.md` proposed reusing
     * `OrknuxDrawnPng` unchanged; what that misses is that the caller here is
     * checking a layout, and "how wide did it come out" and "is there a page
     * two" are the two questions it has. A refusal can carry the page count
     * for the caller that asked past the end, but not for the one that asked
     * correctly and now wants to look at the rest.
     */
    private fun renderPdf(argument: String): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")

        /*
         * Two calls through one door, told apart by the shape of what arrives.
         *
         * `pngFromPdf` has always sent an array; `htmlFromPdf` sends an object
         * saying so. They share a grant because they share the thing the grant
         * is about - handing an untrusted document to PDFBox - and a second
         * capability would ask an administrator to weigh a distinction that is
         * not there.
         */
        if (given.isObject && given.path("op").takeIf { it.isTextual }?.asString() == "html") {
            return readPdf(given)
        }

        if (!given.isArray || given.isEmpty) return refusal("that call takes a pdf")

        val base64 = given.get(0)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the pdf has to be base64 text")
        val pdf = runCatching { java.util.Base64.getDecoder().decode(base64.trim()) }.getOrNull()
            ?: return refusal("that is not a pdf: the bytes are not valid base64")

        // Absent and null mean the first page; a number out of range is
        // refused by name rather than rounded into one, as the contract asks.
        val asked = given.get(1)
        val page = when {
            asked == null || asked.isNull -> 1
            asked.isNumber -> asked.asInt()
            asked.isTextual -> asked.asString().trim().toIntOrNull() ?: 1
            else -> 1
        }

        val wide = given.get(2)
        val width = when {
            wide == null || wide.isNull -> null
            wide.isNumber -> wide.asInt().takeIf { it > 0 }
            wide.isTextual -> wide.asString().trim().toIntOrNull()?.takeIf { it > 0 }
            else -> null
        }

        return when (val drawn = pdfs.png(pdf, page, width)) {
            is PdfRenderer.Drawing.Refused -> refusal(drawn.reason)
            is PdfRenderer.Drawing.Drawn -> mapper.writeValueAsString(
                mapOf(
                    "base64" to java.util.Base64.getEncoder().encodeToString(drawn.png),
                    "bytes" to drawn.png.size,
                    // What a caller checking a layout wants next: how large the
                    // picture came out, and whether there is a page two.
                    "width" to drawn.width,
                    "height" to drawn.height,
                    "pages" to drawn.pages,
                ),
            )
        }
    }

    /**
     * `{op, pdf, from, to}`, as the contract's helper sends it.
     *
     * The document as base64 for the reason every door here takes it that way:
     * what crosses is JSON, and bytes are not JSON.
     *
     * The answer carries the range that was read as well as the document's own
     * page count, because the caller that asked for "the beginning" needs to
     * know where the beginning ended - a long document is refused by size, and
     * the way out of that refusal is to ask for a range.
     */
    private fun readPdf(given: tools.jackson.databind.JsonNode): String {
        val base64 = given.path("pdf").takeIf { it.isTextual }?.asString()
            ?: return refusal("the pdf has to be base64 text")
        val pdf = runCatching { java.util.Base64.getDecoder().decode(base64.trim()) }.getOrNull()
            ?: return refusal("that is not a pdf: the bytes are not valid base64")

        fun page(field: String): Int? = given.path(field).let { asked ->
            when {
                asked.isNumber -> asked.asInt()
                asked.isTextual -> asked.asString().trim().toIntOrNull()
                else -> null
            }
        }

        return when (val read = pdfs.html(pdf, page("from"), page("to"))) {
            is PdfRenderer.Reading.Refused -> refusal(read.reason)
            is PdfRenderer.Reading.Read -> mapper.writeValueAsString(
                mapOf(
                    "html" to read.html,
                    "pages" to read.pages,
                    "from" to read.from,
                    "to" to read.to,
                    "characters" to read.characters,
                ) + listOfNotNull(read.next?.let { "next" to it }),
            )
        }
    }

    /**
     * `[svg, width]`, as the contract's helper sends it.
     *
     * Answered as base64, because what crosses this door is JSON and bytes are
     * not JSON. That is the one place the caller has to encode - and it does
     * not have to *retype* it: a plugin hands the answer straight to whatever
     * takes bytes, and the model never sees it.
     */
    private fun renderPng(argument: String): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")

        if (!given.isArray || given.isEmpty) return refusal("that call takes an svg")

        val svg = given.get(0)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the svg has to be text")

        // Absent, null and 0 all mean "the size the document declares".
        val asked = given.get(1)
        val width = when {
            asked == null || asked.isNull -> null
            asked.isNumber -> asked.asInt().takeIf { it > 0 }
            asked.isTextual -> asked.asString().trim().toIntOrNull()?.takeIf { it > 0 }
            else -> null
        }

        return when (val drawn = renderer.png(svg, width)) {
            is SvgRenderer.Drawing.Refused -> refusal(drawn.reason)
            is SvgRenderer.Drawing.Drawn -> mapper.writeValueAsString(
                // The size as well as the bytes, so a plugin holding a blank
                // or a giant can tell which it is holding. `pngFromPdf`
                // answers this way and there was no reason these differed.
                mapOf(
                    "base64" to java.util.Base64.getEncoder().encodeToString(drawn.png),
                    "bytes" to drawn.png.size,
                    "width" to drawn.width,
                    "height" to drawn.height,
                ),
            )
        }
    }

    /**
     * `[connectionId, channel, threadTs, limit]`, as the contract's helper sends
     * it.
     *
     * Read defensively and refused in words. This is the boundary a plugin
     * writes to, so what arrives is whatever somebody's JavaScript passed, and
     * every shape of wrong has to come back as something they can act on.
     */
    private fun readThread(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 3) {
            return refusal("that call takes a connection, a channel and a thread")
        }

        /*
         * A number or a string of one, because both are what actually arrive.
         *
         * A trigger publishes its connection as `"7"` - everything on a payload
         * is text, since that is what a payload is - so a function handed
         * `trigger.connection` and passing it straight on was refused for giving
         * the very thing the product told it to give. Accepting only the shape
         * the plugin template happens to declare would have made the documented
         * path the one that does not work.
         */
        val connectionId = connectionOf(given.get(0), on)
            ?: return refusal(noConnection(given.get(0)))
        val channel = given.get(1)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the second argument has to be a channel")
        val threadTs = given.get(2)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the third argument has to be a thread")
        val limit = given.get(3)?.takeIf { it.isNumber }?.asInt()

        return when (val read = threads.read(connectionId, channel, threadTs, limit ?: DEFAULT_LIMIT, on)) {
            is Thread.Read -> {
                val answer = mapper.createObjectNode()
                val messages = answer.putArray("messages")
                read.messages.forEach { held ->
                    val line = messages.addObject()
                        .put("ts", held.ts)
                        .put("user", held.user)
                        .put("text", held.text)
                        .put("parent", held.parent)
                    /*
                     * What came with it, so an agent reading a thread can see
                     * that a file is in it - and has the id that fetches one.
                     * Always an array, empty where nothing was attached: a
                     * script iterating this needs no branch for "has no files".
                     */
                    val files = line.putArray("files")
                    held.files.forEach { file ->
                        files.addObject()
                            .put("id", file.id)
                            .put("name", file.name)
                            .put("mimetype", file.mimetype)
                            .put("size", file.size)
                    }
                }
                answer.put("replies", read.replies)
                mapper.writeValueAsString(answer)
            }

            // Both refusals, said in the words they came with. A plugin deciding
            // what to do about "not_in_channel" needs to be told that and not a
            // sentence somebody rewrote.
            is Thread.NotPossible -> refusal(read.reason)
            is Thread.Refused -> refusal(read.reason)
        }.also { log.debug("A plugin read thread {} in {} on connection {}", threadTs, channel, connectionId) }
    }

    /**
     * `[connectionId, channel, text, threadTs?]`, and answers `{ ts }` where it
     * sent or `{ error }` where it did not.
     *
     * `ts` is the message's own timestamp, which is what a reply threads onto and
     * what a reaction hangs on - so a function that posts and then reacts has the
     * one value it needs from the first call.
     */
    private fun postMessage(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 3) {
            return refusal("that call takes a connection, a channel and some text")
        }
        val connectionId = connectionOf(given.get(0), on)
            ?: return refusal(noConnection(given.get(0)))
        val channel = given.get(1)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the second argument has to be a channel")
        val text = given.get(2)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the third argument has to be the message text")
        val threadTs = given.get(3)?.takeIf { it.isTextual }?.asString()

        return when (val sent = messages.send(connectionId, channel, text, threadTs, on)) {
            is Delivery.Sent -> mapper.writeValueAsString(
                mapper.createObjectNode().put("channel", sent.channel).put("ts", sent.ts),
            )
            is Delivery.NotPossible -> refusal(sent.reason)
            is Delivery.Refused -> refusal(sent.reason)
        }.also { log.debug("A script posted to {} on connection {}", channel, connectionId) }
    }

    /**
     * `[connectionId, channel, ts, emoji]`, and answers `{ ok: true }` where it
     * reacted or `{ error }` where it did not.
     */
    private fun addReaction(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 4) {
            return refusal("that call takes a connection, a channel, a message and an emoji")
        }
        val connectionId = connectionOf(given.get(0), on)
            ?: return refusal(noConnection(given.get(0)))
        val channel = given.get(1)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the second argument has to be a channel")
        val ts = given.get(2)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the third argument has to be a message timestamp")
        val emoji = given.get(3)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the fourth argument has to be an emoji name")

        return when (val reacted = reactions.add(connectionId, channel, ts, emoji, on)) {
            is Reaction.Added -> mapper.writeValueAsString(mapper.createObjectNode().put("ok", true))
            is Reaction.NotPossible -> refusal(reacted.reason)
            is Reaction.Refused -> refusal(reacted.reason)
        }.also { log.debug("A script reacted on {} on connection {}", channel, connectionId) }
    }

    /**
     * `[connectionId, link]`, and answers the message the permalink points at,
     * or `{ error }` where it could not be read.
     */
    private fun readMessage(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 2) {
            return refusal("that call takes a connection and a message link")
        }
        val connectionId = connectionOf(given.get(0), on)
            ?: return refusal(noConnection(given.get(0)))
        val link = given.get(1)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the second argument has to be a message link")

        return when (val read = linked.read(connectionId, link, on)) {
            is LinkedMessage.Found -> mapper.writeValueAsString(
                mapper.createObjectNode()
                    .put("channel", read.channel)
                    .put("ts", read.ts)
                    .put("user", read.user)
                    .put("text", read.text)
                    .put("threadTs", read.threadTs),
            )
            is LinkedMessage.NotPossible -> refusal(read.reason)
            is LinkedMessage.Refused -> refusal(read.reason)
        }.also { log.debug("A script followed a message link on connection {}", connectionId) }
    }

    /**
     * `[connectionId, userId]`, and answers who that is, or `{ error }`. The id
     * may arrive wrapped as the mention notation it came from.
     */
    private fun readUser(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 2) {
            return refusal("that call takes a connection and a user id")
        }
        val connectionId = connectionOf(given.get(0), on)
            ?: return refusal(noConnection(given.get(0)))
        val userId = given.get(1)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the second argument has to be a user id")

        return when (val found = users.info(connectionId, userId, on)) {
            is SlackUser.Found -> mapper.writeValueAsString(
                mapper.createObjectNode()
                    .put("id", found.id)
                    .put("name", found.name)
                    .put("realName", found.realName)
                    .put("displayName", found.displayName)
                    .put("bot", found.bot),
            )
            is SlackUser.NotPossible -> refusal(found.reason)
            is SlackUser.Refused -> refusal(found.reason)
        }.also { log.debug("A script looked up a user on connection {}", connectionId) }
    }

    /**
     * `[connectionId, name]`, and answers `{ mention, id, label }` - the text to
     * put in a message - or `{ error }`. A name nothing answers to is an error in
     * words rather than a guess, because a mention that pings the wrong person is
     * worse than one that asks again.
     */
    private fun mention(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 2) {
            return refusal("that call takes a connection and a name")
        }
        val connectionId = connectionOf(given.get(0), on)
            ?: return refusal(noConnection(given.get(0)))
        val name = given.get(1)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the second argument has to be a name")

        return when (val resolved = mentions.of(connectionId, name, on)) {
            is Mention.Resolved -> mapper.writeValueAsString(
                mapper.createObjectNode()
                    .put("mention", resolved.mention)
                    .put("id", resolved.id)
                    .put("label", resolved.label),
            )
            is Mention.NobodyCalled -> refusal("nobody in that Slack answers to \"${resolved.name}\"")
            is Mention.NotPossible -> refusal(resolved.reason)
            is Mention.Refused -> refusal(resolved.reason)
        }.also { log.debug("A script resolved a mention on connection {}", connectionId) }
    }

    /** `[connectionId, query, limit]` - searched in Slack's own syntax. */
    private fun search(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 2) {
            return refusal("that call takes a connection and a query")
        }
        val connectionId = connectionOf(given.get(0), on)
            ?: return refusal(noConnection(given.get(0)))
        val query = given.get(1)?.takeIf { it.isTextual }?.asString()
            ?: return refusal("the second argument has to be a query")
        val limit = given.get(2)?.takeIf { it.isNumber }?.asInt()

        return when (val found = searches.search(connectionId, query, limit ?: DEFAULT_LIMIT, on)) {
            is SlackSearched.Found -> {
                val answer = mapper.createObjectNode()
                answer.put("total", found.total)
                val matches = answer.putArray("matches")
                found.matches.forEach { match ->
                    matches.addObject()
                        .put("channel", match.channel)
                        .put("channelName", match.channelName)
                        .put("ts", match.ts)
                        .put("user", match.user)
                        .put("text", match.text)
                        .put("permalink", match.permalink)
                }
                mapper.writeValueAsString(answer)
            }
            is SlackSearched.NotPossible -> refusal(found.reason)
            is SlackSearched.Refused -> refusal(found.reason)
        }.also { log.debug("A script searched Slack on connection {}", connectionId) }
    }

    /**
     * A number or a string of one, because both are what actually arrive: a
     * trigger publishes its connection as `"7"`, since everything on a payload is
     * text, and a plugin declares it as a number. See [readThread].
     */
    /**
     * `[connectionId, typed, kind?, limit?]`, and answers what the workflow
     * editor's target box would: `{ outcome, message, complete, matches: [{ id,
     * name, kind, realName }] }`. Issue #377.
     *
     * Through the directory the editor uses, so a plugin's `SlackUser` type
     * offers exactly what the Slack target box offers - one ranking, one idea
     * of what a partial handle matches. The connection has to be the asking
     * workspace's own, checked here because the directory does not take a
     * workspace: a variable cannot be pointed at another workspace's Slack.
     */
    private fun suggest(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 2) {
            return refusal("that call takes a connection and what was typed")
        }
        val connectionId = connectionOf(given.get(0), on)
            ?: return refusal(noConnection(given.get(0)))
        val typed = given.get(1)?.takeIf { it.isTextual }?.asString() ?: ""
        val kind = given.get(2)?.takeIf { it.isTextual }?.asString()?.let { asked ->
            SlackTargetKind.entries.firstOrNull { it.name.equals(asked, ignoreCase = true) }
                ?: return refusal("the kind has to be CHANNEL or USER")
        }
        val limit = given.get(3)?.takeIf { it.isNumber }?.asInt()?.coerceIn(1, MOST_SUGGESTED) ?: MOST_SUGGESTED

        val connection = connections.workspaceConnection(connectionId)
        if (connection == null || (on != null && connection.workspaceId != on)) {
            return refusal("the connection it would ask through has been deleted")
        }

        val offered = directory.suggest(connectionId, kind, typed)
        val answer = mapper.createObjectNode()
        answer.put("outcome", offered.outcome.name)
        answer.put("message", offered.message)
        answer.put("complete", offered.complete && offered.matches.size <= limit)
        val matches = answer.putArray("matches")
        offered.matches.take(limit).forEach { one ->
            matches.addObject()
                .put("id", one.id)
                .put("name", one.name)
                .put("kind", one.kind.name)
                .put("realName", one.realName)
        }
        return mapper.writeValueAsString(answer)
            .also { log.debug("A script asked for Slack suggestions on connection {}", connectionId) }
    }

    /**
     * `[connectionId, { op, ... }]`, as the contract's two helpers send it, and
     * answers `{ id, permalink }` or `{ error }`.
     *
     * One door for both, told apart by `op`, because they share the thing the
     * grant is about - putting a file on Slack through a connection - and a
     * second capability would ask an administrator to weigh a distinction that
     * is not there. `upload` carries the file as `content` (text, sent as its
     * UTF-8) or `base64` (bytes), since what crosses this door is JSON and
     * bytes are not JSON; `remote` carries the url Slack keeps a pointer to.
     */
    private fun uploadFile(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 2 || !given.get(1).isObject) {
            return refusal("that call takes a connection and a file")
        }
        val connectionId = connectionOf(given.get(0), on)
            ?: return refusal(noConnection(given.get(0)))
        val file = given.get(1)
        fun text(field: String): String? =
            file.path(field).takeIf { it.isTextual }?.asString()?.takeIf { it.isNotEmpty() }

        val done = when (text("op")) {
            "remote" -> {
                val url = text("url") ?: return refusal("a remote file needs the http(s) url it lives at")
                uploads.remote(connectionId, url, text("title"), text("filetype"), text("channel"), on)
            }
            "upload" -> {
                val filename = text("filename") ?: return refusal("an upload needs a filename")
                val packed = text("base64")
                val bytes = if (packed != null) {
                    // Line breaks forgiven, anything else not: a MIME decoder
                    // would skip a stray character and upload different bytes.
                    runCatching { java.util.Base64.getDecoder().decode(packed.filterNot { it.isWhitespace() }) }.getOrNull()
                        ?: return refusal("the bytes to upload are not valid base64")
                } else {
                    text("content")?.toByteArray(Charsets.UTF_8)
                        ?: return refusal("there is nothing to upload: pass content or base64")
                }
                val mostUploaded = network.mostUploadedBytes()
                if (bytes.size > mostUploaded) {
                    return refusal("the file is larger than ${mostUploaded / (1024L * 1024L)} MB")
                }
                uploads.upload(
                    connectionId, filename, bytes,
                    title = text("title"),
                    channel = text("channel"),
                    comment = text("comment"),
                    threadTs = text("threadTs"),
                    on = on,
                )
            }
            else -> return refusal("the file has to say whether it is an upload or a remote file")
        }

        return when (done) {
            is Upload.Hosted -> mapper.writeValueAsString(
                mapper.createObjectNode().put("id", done.id).put("permalink", done.permalink),
            )
            is Upload.NotPossible -> refusal(done.reason)
            is Upload.Refused -> refusal(done.reason)
        }.also { log.debug("A script put a file on Slack on connection {}", connectionId) }
    }

    /**
     * `[connectionId, { op, ... }]`, as the contract's two helpers send it.
     *
     * `api` carries a `method`, its `args` as strings and `as` - `bot` or
     * `user` - and answers `{ json }` with Slack's answer, or `{ error }`, with
     * Slack's `json` beside it where Slack was the one that refused. `download`
     * carries a `file` id and answers `{ text }` for a text type or
     * `{ base64 }` for the rest, each with `size`, `contentType` and `file`.
     *
     * One door for both, as uploading and a remote file are one: a download is
     * `files.info` and then the bytes it points at, so a grant to read the one
     * and not the other would be a distinction an administrator cannot use.
     */
    private fun webApiRead(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 2 || !given.get(1).isObject) {
            return refusal("that call takes a connection and what to read")
        }
        val connectionId = connectionOf(given.get(0), on)
            ?: return refusal(noConnection(given.get(0)))
        val asked = given.get(1)
        fun text(field: String): String? =
            asked.path(field).takeIf { it.isTextual }?.asString()?.takeIf { it.isNotEmpty() }

        return when (text("op")) {
            "api" -> {
                val method = text("method") ?: return refusal("slack.api needs the method to call")
                val args = asked.path("args")
                val sent = if (args.isObject) {
                    args.propertyNames().associateWith { name ->
                        val value = args.path(name)
                        if (!value.isValueNode || value.isNull) return refusal("slack.api sends strings, and $name is not one")
                        value.asString()
                    }
                } else {
                    emptyMap()
                }
                when (val read = webApi.read(connectionId, method, sent, asUser = text("as") == "user", on = on)) {
                    is SlackRead.Answered -> {
                        val answer = mapper.createObjectNode()
                        answer.set("json", read.json)
                        // Beside Slack's answer, not in it: the header is the token's, not the method's.
                        read.scopes?.let { scopes -> answer.set("scopes", mapper.valueToTree<JsonNode>(scopes)) }
                        mapper.writeValueAsString(answer)
                    }
                    is SlackRead.NotPossible -> refusal(read.reason)
                    is SlackRead.Refused -> {
                        val answer = mapper.createObjectNode().put("error", read.reason)
                        read.json?.let { answer.set("json", it) }
                        mapper.writeValueAsString(answer)
                    }
                }.also { log.debug("A script read Slack's {} on connection {}", method, connectionId) }
            }
            "download" -> {
                val file = text("file") ?: return refusal("slack.download needs the file's id")
                when (val got = webApi.download(connectionId, file, network.mostDownloadedBytes(), on)) {
                    is SlackDownload.Fetched -> {
                        val answer = mapper.createObjectNode()
                        if (got.contentType?.let(ChatAttachmentShelf::isText) == true) {
                            answer.put("text", got.bytes.decodeToString())
                        } else {
                            answer.put("base64", java.util.Base64.getEncoder().encodeToString(got.bytes))
                        }
                        answer.put("size", got.bytes.size)
                        answer.put("contentType", got.contentType)
                        answer.set("file", got.file)
                        mapper.writeValueAsString(answer)
                    }
                    is SlackDownload.NotPossible -> refusal(got.reason)
                    is SlackDownload.Refused -> refusal(got.reason)
                }.also { log.debug("A script downloaded a Slack file on connection {}", connectionId) }
            }
            else -> refusal("say whether it is an api call or a download")
        }
    }

    /*
     * A connection's id, or its name in the calling workspace.
     *
     * The id is what the tools ask for, but an agent is shown its grants by
     * name and writes the name - "Slack" - as often as the id; refusing it
     * failed a scheduled post that had nothing else wrong with it, and the
     * task was told not to try twice. A name is looked up only among the
     * workspace's own Slack connections, so it reaches nothing an id from
     * the same workspace would not, and goes through the same checks after.
     * An exact name wins over one differing only in case; two that differ
     * only in case answer nothing rather than a guess.
     */
    internal fun connectionOf(node: tools.jackson.databind.JsonNode?, on: Long?): Long? = node?.let { held ->
        when {
            held.isNumber -> held.asLong()
            held.isTextual -> held.asString().trim().let { said ->
                said.toLongOrNull() ?: slackNamed(said, on)
            }
            // A handle, which is what a `connection` argument and the plugin's own setting arrive as.
            held.isObject && held.has("id") -> held.path("id").asLong(0).takeIf { it > 0 }
            else -> null
        }
    }
        // An agent's call reaches what it was granted and the plugin's own Slack, by id or by name alike.
        ?.takeIf { CallerConnections.mayReach(it) }

    private fun slackNamed(name: String, on: Long?): Long? {
        if (name.isEmpty() || on == null) return null
        // Its own and the ones lent to it, which the doors below accept as well.
        val slacks = (connections.workspaceConnections(on) + sharing.connectionsLentTo(on).mapNotNull { connections.workspaceConnection(it) })
            .filter { it.type == ConnectionType.SLACK && CallerConnections.mayReach(it.id) }
        slacks.singleOrNull { it.name == name }?.let { return it.id }
        return slacks.filter { it.name.equals(name, ignoreCase = true) }.singleOrNull()?.id
    }

    /*
     * Why the first argument names no Slack, said so that the next call can
     * be right. "The first argument has to be a Slack connection" was all a
     * model was told when it had written "id1", or when it left the
     * connection out on a plugin with no Slack of its own: neither said what
     * to pass instead, and the agent searched elsewhere and gave up. Said
     * here rather than in the plugin, so every installed version of it says it.
     */
    private fun noConnection(given: tools.jackson.databind.JsonNode?): String {
        val said = given?.takeUnless { it.isNull || it.isMissingNode }
            ?.let { if (it.isTextual) it.asString().trim() else it.toString() }
            .orEmpty()
        return if (said.isEmpty()) {
            "no Slack connection was given, and the Slack plugin has none set up: pass the id of one of the " +
                "Slack connections you have been granted, or set the Slack plugin's own Slack on this " +
                "workspace's Plugins page"
        } else {
            "${said.take(40)} is not a Slack connection: pass the id or exact name of one of the Slack connections " +
                "you have been granted, or leave it out to use the one set up on the Slack plugin"
        }
    }

    private fun refusal(why: String): String =
        mapper.writeValueAsString(mapper.createObjectNode().put("error", why))

    private companion object {
        /** A picker is a picker, not a directory. */
        const val MOST_SUGGESTED = 50

        /** What the connector uses when nothing says otherwise; repeated so the door has its own answer. */
        const val DEFAULT_LIMIT = 50

        // The largest file the upload door carries is the request door's own
        // upload ceiling, Tunable.PLUGIN_UPLOAD_MB, so a plugin moving its
        // uploads from one door to the other finds the same files fit (#453).
    }
}
