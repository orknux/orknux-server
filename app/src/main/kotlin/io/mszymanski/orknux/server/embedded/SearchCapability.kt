package io.mszymanski.orknux.server.embedded

import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.connector.security.HeldCredential
import io.mszymanski.orknux.server.action.ValueType
import io.mszymanski.orknux.workflow.script.ScriptResult
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Looking something up. Issue #510.
 *
 * A model asked about anything after its training cut-off has two honest moves:
 * say it does not know, or look. Looking is not an integration with somebody
 * else's system - it is a thing the product should be able to do - so it is
 * here rather than in a plugin.
 *
 * **Which index is the workspace's choice**, with tavily as the default,
 * because the point of the results is a model reading them and tavily returns
 * cleaned, quotable content where a search page returns its marketing fragment.
 * Brave is the independent index, cheaper per query, for a workspace that wants
 * it. See [SearchSettings].
 *
 * **The key never passes through the model.** The server makes the call and the
 * key is read on the way out - from its encrypted column, or from the workspace
 * variable secret it points at; nothing above this holds
 * it, nothing logs it, and the screen that sets it is told only that one is set.
 *
 * **A picture's address goes straight to whatever uploads it.** `searchImages`
 * answers the url rather than the bytes, so a picture reaches a channel without
 * a megabyte of base64 travelling through a model on the way. Looking at one is
 * the viewer's, given the url: see [PictureAddresses].
 */
@Component
class SearchCapability(
    private val settings: SearchSettings,
    private val router: ProxyRouter,
    private val mapper: ObjectMapper,
    /** The numbers this reads from Admin -> Settings. Issue #453. */
    private val tuning: Tuning = Tuning.DEFAULTS,
    /** Where the addresses a picture search answered are recorded, so the viewer may fetch them. */
    private val pictures: PictureAddresses? = null,
    /**
     * Where each index is asked: their public APIs unless an operator says
     * otherwise - a gateway in front of Tavily, or a stand-in for a test.
     * ORKNUX_SEARCH_TAVILY_URL and ORKNUX_SEARCH_BRAVE_URL.
     */
    @Value("\${orknux.search.tavily-url:https://api.tavily.com/search}") private val tavilyUrl: String = TAVILY_URL,
    @Value("\${orknux.search.brave-url:https://api.search.brave.com/res/v1}") private val braveUrl: String = BRAVE_URL,
) : EmbeddedCapability {

    private val log = LoggerFactory.getLogger(javaClass)

    override val key = "web"
    override val name = "Web search"

    override fun tools(): List<EmbeddedTool> = listOf(
        EmbeddedTool(
            name = SEARCH,
            readOnly = true,
            summary = "Searches the web and answers readable results.",
            description = "Searches the web and answers title, url and a readable snippet per result. Use it " +
                "for anything that happened after you were trained, anything that changes - a price, a " +
                "version, who holds an office - and anything you would otherwise be guessing at. Saying you " +
                "do not know is the only honest alternative.",
            params = listOf(
                EmbeddedParam(QUERY, ValueType.STRING, "What to search for.", required = true),
                EmbeddedParam(LIMIT, ValueType.NUMBER, "How many results, up to ${tuning[Tunable.SEARCH_RESULTS_MOST]}."),
            ),
        ),
        EmbeddedTool(
            name = SEARCH_IMAGES,
            readOnly = true,
            summary = "Searches for pictures and answers their addresses.",
            description = "Searches for pictures and answers the image url, what it is, and the page it came " +
                "from. The url goes straight to whatever uploads a picture from an address, so the bytes " +
                "never travel through you; to look at one yourself, pass its url to " +
                "${AgentTools.VIEW_TOOL.name} as ${AgentTools.VIEW_URL}.",
            params = listOf(
                EmbeddedParam(QUERY, ValueType.STRING, "What to search for.", required = true),
                EmbeddedParam(LIMIT, ValueType.NUMBER, "How many pictures, up to ${tuning[Tunable.SEARCH_RESULTS_MOST]}."),
            ),
        ),
    )

    override fun functions(): List<EmbeddedFunction> = tools().map { tool ->
        EmbeddedFunction(tool.name, tool.description, ValueType.MAP, tool.params)
    }

    override fun run(name: String, arguments: String, workspaceId: Long, sessionId: Long?): String {
        val asked = runCatching { mapper.readTree(arguments) }.getOrNull()
            ?: return refusal("That is not valid JSON.")
        val query = asked.path(QUERY).takeIf { it.isTextual }?.stringValue()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return refusal("Give the $QUERY to search for.")
        val most = tuning[Tunable.SEARCH_RESULTS_MOST]
        val limit = wholeNumber(asked.path(LIMIT))?.coerceIn(1, most) ?: minOf(SOME_RESULTS, most)

        val engine = settings.engineOf(workspaceId)
        val key = keyOrWhy(workspaceId).getOrElse { return refusal(it.message.orEmpty()) }

        val pictures = when (name) {
            SEARCH -> false
            SEARCH_IMAGES -> true
            else -> return refusal("There is no tool called web_$name.")
        }

        return try {
            when (engine) {
                SearchEngine.TAVILY -> tavily(query, limit, key, pictures, settings.of(workspaceId).composeAnswer, sessionId)
                SearchEngine.BRAVE -> brave(query, limit, key, pictures, sessionId)
            }
        } catch (failure: Exception) {
            log.warn("A search did not finish: {}", failure.message)
            refusal("that search did not finish: " + (failure.message ?: "the index could not be reached"))
        }
    }

    /**
     * The key, read at the moment of the call so a variable's new value is the
     * one sent - or, failing, why there is none, in the sentence a person
     * reads: the ways there is none are told apart so it can say which.
     */
    private fun keyOrWhy(workspaceId: Long): Result<String> = when (val held = settings.keyOf(workspaceId)) {
        is HeldCredential.Held -> Result.success(held.value)
        HeldCredential.Absent -> Result.failure(SearchUnavailableException(
            "This workspace has no search key set. An administrator sets the engine and its key under " +
                "the workspace's Search settings.",
        ))
        is HeldCredential.Missing -> Result.failure(SearchUnavailableException(
            "This workspace's search key reads a workspace variable that no longer exists. An administrator " +
                "chooses another under the workspace's Search settings.",
        ))
        is HeldCredential.Empty -> Result.failure(SearchUnavailableException(
            "This workspace's search key reads the variable ${held.name}, which has no value yet.",
        ))
        is HeldCredential.Sealed -> Result.failure(SearchUnavailableException(
            "This workspace's search key cannot be read with this installation's secret key; " +
                "an administrator sets it again under the workspace's Search settings.",
        ))
    }

    /** Whether [workspaceId] can search at all: an engine and a key that can be read. */
    fun configured(workspaceId: Long): Boolean = keyOrWhy(workspaceId).isSuccess

    /**
     * A search for code rather than for a model: the results as values, for a
     * feed that runs a query on a schedule. The same key, engine, proxy rules
     * and result cap as the tool; [news] asks for recent news only - Tavily's
     * news topic over the last [days] days, Brave's news index over the past
     * week. Throws [SearchUnavailableException] where the workspace cannot
     * search, and anything else where the index failed.
     *
     * Every field is read with a default: Jackson 3 throws on a missing one, and
     * Tavily gives `published_date` only on its news topic, so an ordinary
     * search used to fail whole.
     */
    fun hits(workspaceId: Long, query: String, limit: Int, news: Boolean, days: Int = NEWS_DAYS): List<SearchHit> {
        val key = keyOrWhy(workspaceId).getOrThrow()
        val most = limit.coerceIn(1, tuning[Tunable.SEARCH_RESULTS_MOST])
        return when (settings.engineOf(workspaceId)) {
            SearchEngine.TAVILY -> {
                val asked = linkedMapOf<String, Any>("query" to query, "max_results" to most, "include_answer" to false)
                if (news) {
                    asked["topic"] = "news"
                    asked["days"] = days
                }
                val read = mapper.readTree(post(tavilyUrl, mapper.writeValueAsString(asked), mapOf(
                    "authorization" to "Bearer $key",
                    "content-type" to "application/json",
                )))
                read.path("results").take(most).mapNotNull { one ->
                    val url = one.path("url").stringValue(null) ?: return@mapNotNull null
                    SearchHit(
                        title = one.path("title").stringValue(null) ?: url,
                        url = url,
                        snippet = one.path("content").stringValue(null),
                        published = one.path("published_date").stringValue(null),
                    )
                }
            }
            SearchEngine.BRAVE -> {
                val where = if (news) "news" else "web"
                val url = "$braveUrl/$where/search?q=" + java.net.URLEncoder.encode(query, Charsets.UTF_8) + "&count=" + most +
                    (if (news) "&freshness=pw" else "")
                val read = mapper.readTree(get(url, mapOf("x-subscription-token" to key, "accept" to "application/json")))
                val results = if (news) read.path("results") else read.path("web").path("results")
                results.take(most).mapNotNull { one ->
                    val address = one.path("url").stringValue(null) ?: return@mapNotNull null
                    SearchHit(
                        title = one.path("title").stringValue(null) ?: address,
                        url = address,
                        snippet = one.path("description").stringValue(null),
                        published = one.path("page_age").stringValue(null),
                    )
                }
            }
        }
    }

    override fun call(name: String, arguments: List<String>, workspaceId: Long, sessionId: Long?): ScriptResult? {
        val declared = functions().firstOrNull { it.name == name } ?: return null
        val named = linkedMapOf<String, Any?>()
        declared.params.forEachIndexed { at, param ->
            val given = arguments.getOrNull(at)?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return@forEachIndexed
            val read = runCatching { mapper.readTree(given) }.getOrNull()
            named[param.name] = when {
                read != null && read.isNumber -> read.intValue()
                read != null && read.isTextual -> read.stringValue()
                else -> given
            }
        }
        val said = run(name, mapper.writeValueAsString(named), workspaceId, sessionId)
        runCatching { mapper.readTree(said) }.getOrNull()?.path("error")?.takeIf { it.isTextual }?.let {
            return ScriptResult.Failed(it.stringValue(), 0)
        }
        return ScriptResult.Returned(said, 0)
    }

    /* --------------------------------------------------------------- tavily */

    private fun tavily(query: String, limit: Int, key: String, pictures: Boolean, compose: Boolean, sessionId: Long?): String {
        val asked = linkedMapOf<String, Any>(
            "query" to query,
            "max_results" to limit,
            "include_answer" to (compose && !pictures),
            "include_images" to pictures,
        )
        val answered = post(tavilyUrl, mapper.writeValueAsString(asked), mapOf(
            "authorization" to "Bearer $key",
            "content-type" to "application/json",
        ))
        val read = mapper.readTree(answered)

        if (pictures) {
            val images = read.path("images").take(limit).map { one ->
                linkedMapOf(
                    "url" to (one.takeIf { it.isTextual }?.stringValue() ?: one.path("url").takeIf { it.isTextual }?.stringValue()),
                    "title" to one.path("description").takeIf { it.isTextual }?.stringValue(),
                    "source" to null,
                )
            }
            return pictureAnswer(images, sessionId)
        }

        val results = read.path("results").take(limit).map { one ->
            linkedMapOf(
                "title" to one.path("title").takeIf { it.isTextual }?.stringValue(),
                "url" to one.path("url").takeIf { it.isTextual }?.stringValue(),
                "snippet" to one.path("content").takeIf { it.isTextual }?.stringValue(),
            )
        }
        val answer = read.path("answer").takeIf { it.isTextual }?.stringValue()?.ifEmpty { null }
        return mapper.writeValueAsString(
            linkedMapOf("results" to results, "answer" to answer, "engine" to SearchEngine.TAVILY.asked),
        )
    }

    /* ---------------------------------------------------------------- brave */

    private fun brave(query: String, limit: Int, key: String, pictures: Boolean, sessionId: Long?): String {
        val where = if (pictures) "images" else "web"
        val url = "$braveUrl/$where/search?q=" +
            java.net.URLEncoder.encode(query, Charsets.UTF_8) + "&count=" + limit
        val answered = get(url, mapOf("x-subscription-token" to key, "accept" to "application/json"))
        val read = mapper.readTree(answered)

        if (pictures) {
            val images = read.path("results").take(limit).map { one ->
                linkedMapOf(
                    "url" to one.path("properties").path("url").stringValue(),
                    "title" to one.path("title").takeIf { it.isTextual }?.stringValue(),
                    "source" to one.path("url").takeIf { it.isTextual }?.stringValue(),
                    "thumbnail" to one.path("thumbnail").path("src").stringValue(),
                )
            }
            return pictureAnswer(images, sessionId)
        }

        val results = read.path("web").path("results").take(limit).map { one ->
            linkedMapOf(
                "title" to one.path("title").takeIf { it.isTextual }?.stringValue(),
                "url" to one.path("url").takeIf { it.isTextual }?.stringValue(),
                "snippet" to one.path("description").takeIf { it.isTextual }?.stringValue(),
            )
        }
        return mapper.writeValueAsString(
            linkedMapOf("results" to results, "answer" to null, "engine" to SearchEngine.BRAVE.asked),
        )
    }

    /* ---------------------------------------------------------------- shared */

    /**
     * The pictures found, with how to look at one.
     *
     * An agent handed these addresses passed one to the picture viewer as a key,
     * was told nothing was kept under it, and concluded it could not see
     * pictures. So the answer says how, with the viewer's name and parameter
     * read off its declaration, and the addresses are recorded as this
     * session's - which is what lets the viewer fetch them for an agent that
     * holds no HTTP tool. See [PictureAddresses].
     */
    private fun pictureAnswer(images: List<Map<String, String?>>, sessionId: Long?): String {
        val answer = linkedMapOf<String, Any?>("images" to images)
        if (sessionId != null && pictures != null && images.isNotEmpty()) {
            pictures.record(sessionId, images.flatMap { listOfNotNull(it["url"], it["thumbnail"]) })
            answer["note"] = "To look at one, pass its url to ${AgentTools.VIEW_TOOL.name} as ${AgentTools.VIEW_URL}: " +
                "it is shown to you and kept under a key, which is what a tool that attaches or uploads a file takes."
        }
        return mapper.writeValueAsString(answer)
    }

    private fun get(url: String, headers: Map<String, String>): String = sent(
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(tuning[Tunable.SEARCH_TIMEOUT_SECONDS].toLong()))
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .GET()
            .build(),
    )

    private fun post(url: String, body: String, headers: Map<String, String>): String = sent(
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(tuning[Tunable.SEARCH_TIMEOUT_SECONDS].toLong()))
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
    )

    /**
     * Through the installation's own router, so a search obeys the proxy rules
     * and trusted certificates like every other outbound call here.
     */
    private fun sent(request: HttpRequest): String {
        val answered = router.client()
            .send(router.authorized(request), HttpResponse.BodyHandlers.ofString())
        if (answered.statusCode() >= 400) {
            /*
             * The index's own complaint, not ours - a key that is wrong and a
             * quota that is spent say different things, and both are worth
             * passing on. The body is capped because a failure page is
             * sometimes an HTML document.
             */
            throw IllegalStateException(
                "the index answered " + answered.statusCode() + ": " + answered.body().orEmpty().take(MOST_REASON),
            )
        }
        return answered.body().orEmpty()
    }

    private fun JsonNode.stringValue(): String? = takeIf { it.isTextual }?.asText()

    private fun refusal(said: String): String = mapper.writeValueAsString(mapOf("error" to said))

    private companion object {
        const val TAVILY_URL = "https://api.tavily.com/search"
        const val BRAVE_URL = "https://api.search.brave.com/res/v1"

        /** How far back "news only" reaches, in days: a week, as Brave's freshness=pw does. */
        const val NEWS_DAYS = 7

        const val SEARCH = "search"
        const val SEARCH_IMAGES = "searchImages"
        const val QUERY = "query"
        const val LIMIT = "limit"

        // The most results and how long a search may take are
        // Tunable.SEARCH_RESULTS_MOST and SEARCH_TIMEOUT_SECONDS. Issue #453.
        const val SOME_RESULTS = 5
        const val MOST_REASON = 300
    }
}

/** One result of [SearchCapability.hits]; [published] as the index wrote it, which differs by index. */
data class SearchHit(val title: String, val url: String, val snippet: String?, val published: String?)

/** The workspace cannot search: no key, or one that cannot be read. The sentence says which, and where to fix it. */
class SearchUnavailableException(reason: String) : RuntimeException(reason)
