package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.agent.GrantedSkill
import io.mszymanski.orknux.server.agent.SkillTool
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceNotFoundException
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture

/**
 * Orknux as an MCP server, for agents that live outside it.
 *
 * The same tools the quick chat and a granted agent use — [OrknuxTools] — behind
 * the protocol an outside client speaks. One surface, three doors, and this is
 * the door for something running on somebody's laptop.
 *
 * **One server per workspace**, addressed as `/mcp/{workspaceId}`. The
 * alternative is a single endpoint with a workspace argument on every tool,
 * which makes every call carry a parameter the caller already decided once, and
 * makes it possible to get wrong per call. A client configures the workspace in
 * its URL and the tools are then exactly the tools.
 *
 * **Authentication is the application's own**, which is the whole of what
 * "respects the auth rules" means here: the request goes through the same
 * security chain as everything else, so it needs a session — `POST /api/session`
 * for a directory installation, or a bearer token where OIDC is configured —
 * and then [WorkspaceAccess] decides whether this caller may see this workspace
 * at all. Nothing here grants anything the caller could not already do through
 * the API by hand; it only makes it reachable by an agent.
 *
 * Writing is allowed for the same reason. A person with a session can start a
 * workflow from the interface, so a tool that refused would be protecting
 * nothing while pretending to.
 *
 * JSON-RPC 2.0 over plain HTTP POST. No SSE and no session resumption: this
 * server has no long-lived state to resume and never sends an unsolicited
 * message, so a request and its answer is the whole of the transport.
 *
 * **The answer is a promise**, because one tool waits. `orknux_news` holds its
 * call open until something happens on an issue, for as long as five minutes,
 * and anybody who can sign in can ask for it. Answering on the thread that took
 * the request would have meant a couple of hundred such calls holding every
 * thread Tomcat has and taking the server off the air - through the one tool
 * whose whole purpose is to wait. Everything else here completes before it
 * returns, so nothing is slower for it.
 *
 * A wait this long outlives the container's default timeout for an unanswered
 * request, so `spring.mvc.async.request-timeout` is set past it in
 * `application.yml`; the two belong together and moving one means moving both.
 */
@RestController
class McpAPI(
    private val workspaces: WorkspaceRepository,
    private val tools: OrknuxTools,
    /** An admin workspace's own readers, offered on its endpoint as to its agents. Lazy: they reach the controllers that run agents. */
    @param:org.springframework.context.annotation.Lazy private val adminTools: io.mszymanski.orknux.server.workspace.AdminWorkspaceTools,
    private val access: WorkspaceAccess,
    private val mapper: ObjectMapper,
    private val skills: SkillTool,
    /** Where a Custom token's own list of tools is read from. */
    private val userTokens: io.mszymanski.orknux.server.user.AppUserTokenRepository,
    /** The agents' tools offered here too: the ones a workspace alone can run. */
    private val lent: McpLentTools,
    /** Each caller's store for the files they upload, which the lent tools are run in. */
    private val files: McpFiles,
    /** Where this installation is reached from, so the upload door is said as an address a client can use. */
    private val web: io.mszymanski.orknux.server.security.WebProperties,
    /** Who connects, from where, and what they call - what Admin -> MCP and a workspace's MCP page show. */
    private val sessions: McpSessions,
    /** How to connect Orknux the other way round, to the Claude Code reading this: offered as a resource and a prompt. */
    private val claudeCode: ClaudeCodeGuide,
) {

    /**
     * The tools a Custom token may call, or null for any other caller.
     *
     * Read and write were the only two answers a token could give, and a
     * client wanted for one job - filing issues, say - was either kept from
     * writing at all or handed every tool that writes. A Custom token names its
     * tools; it is offered those and nothing else, and a call to another is
     * refused as though the tool were not there.
     */
    /** Whether a Custom token chose [name]: by name, or by `<server>__*` for every tool one MCP server offers. */
    private fun chosen(custom: Set<String>, name: String): Boolean =
        name in custom || custom.any { it.endsWith("__*") && name.startsWith(it.removeSuffix("*")) }

    /** Who is signed in, by the name a memory they save is then by. */
    private fun signedIn(): String =
        org.springframework.security.core.context.SecurityContextHolder.getContext().authentication?.name.orEmpty()

    private fun customTools(): Set<String>? {
        val details = org.springframework.security.core.context.SecurityContextHolder.getContext().authentication?.details
        val tokenId = (details as? io.mszymanski.orknux.server.user.ByToken)?.tokenId ?: return null
        val held = userTokens.findByIdOrNull(tokenId)?.tools ?: return null
        return runCatching { mapper.readValue(held, Array<String>::class.java).toSet() }.getOrDefault(emptySet())
    }

    @PostMapping("/mcp/{workspaceId}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun rpc(
        @PathVariable workspaceId: Long,
        @RequestBody body: JsonNode,
        request: jakarta.servlet.http.HttpServletRequest,
    ): CompletableFuture<ResponseEntity<Any>> {
        val method = body.path("method").stringValue().orEmpty()
        val requestId = body.path("id").takeUnless { it.isMissingNode || it.isNull }

        /*
         * A workspace this caller may not have is answered in the protocol
         * rather than as an HTTP fault.
         *
         * A JSON-RPC client is reading JSON-RPC. Handing it a Spring error page
         * — or worse, the 401 the error dispatch used to produce — tells an
         * agent to go and authenticate when the real answer is that the
         * workspace in its URL is wrong. Nothing distinguishes "not there" from
         * "not yours", the way it does not anywhere else here.
         */
        val workspace = workspaces.findByIdOrNull(workspaceId)?.takeIf { access.canSee(it) }
            ?: return done(
                ResponseEntity.ok(
                    error(requestId, INVALID_PARAMS, "There is no workspace $workspaceId that you can see"),
                ),
            )

        // A read-only access token is offered only the tools that read. See TokenAccess.
        // A Custom one may write, but only with the tools it names.
        val custom = customTools()
        val scope = OrknuxScope(workspaceId = workspaceId, mayWrite = custom != null || !io.mszymanski.orknux.server.security.TokenAccess.readOnly())
        val id = requestId

        /*
         * A notification has no id and takes no answer — `initialized` is the
         * one every client sends. Answering it with a result is a protocol
         * error on our side, so it gets an empty 202 instead.
         */
        if (id == null) {
            log.debug("MCP notification {} for workspace {}", method, workspaceId)
            sessions.seen(workspaceId, request)
            return done(ResponseEntity.accepted().build())
        }

        /*
         * A session begins at initialize, which hands the client the id it
         * carries from then on; every other request is counted under the
         * session it carries, or the one it looks like.
         */
        if (method == "initialize") {
            val opened = sessions.open(workspaceId, request, body.path("params"))
            return done(ResponseEntity.ok().header(McpSessions.HEADER, opened.key).body(ok(id, initialize(workspaceId)).body))
        }
        val session = sessions.seen(workspaceId, request)
        val started = System.nanoTime()
        fun took() = (System.nanoTime() - started) / 1_000_000
        /** A prompt or a resource read, recorded with what it asked for and whether it was there. */
        fun read(asked: String?, answer: ResponseEntity<Any>): ResponseEntity<Any> {
            val refused = (answer.body as? Map<*, *>)?.get("error") as? Map<*, *>
            sessions.record(session, workspaceId, method, asked, body.path("params").path("arguments").takeIf { it.isObject }, refused != null, refused?.get("message")?.toString(), took())
            return answer
        }

        return when (method) {
            "tools/list" -> done(ok(id, mapOf("tools" to (tools.specs(scope) + adminTools.specsFor(workspaceId) + lent.specs(workspaceId, signedIn(), scope.mayWrite)).distinctBy { it.name }.filter { custom == null || chosen(custom, it.name) }.map(::described))))
            "tools/call" -> call(scope, body.path("params"), custom).thenApply { answered ->
                val failed = answered["isError"] == true
                val said = ((answered["content"] as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("text")?.toString()
                sessions.record(
                    session, workspaceId, method,
                    body.path("params").path("name").stringValue(null),
                    body.path("params").path("arguments").takeIf { it.isObject },
                    failed, if (failed) said else null, took(),
                )
                ok(id, answered)
            }
            "ping" -> done(ok(id, emptyMap<String, Any>()))
            "prompts/list" -> done(ok(id, mapOf("prompts" to offered(workspaceId).map { (name, skill) -> prompt(name, skill) } + guidePrompt(workspaceId))))
            "prompts/get" -> done(read(body.path("params").path("name").stringValue(null), promptGot(id, workspaceId, body.path("params"))))
            "resources/list" -> done(ok(id, mapOf("resources" to offered(workspaceId).map { (_, skill) -> resource(skill) } + guideResource())))
            // No templates: every skill is listed by its own address.
            "resources/templates/list" -> done(ok(id, mapOf("resourceTemplates" to emptyList<Any>())))
            "resources/read" -> done(read(body.path("params").path("uri").stringValue(null), resourceRead(id, workspaceId, body.path("params"))))
            else -> done(ResponseEntity.ok(error(id, METHOD_NOT_FOUND, "This server does not do $method")))
        }
    }

    /**
     * A client saying it is done with its session, as the protocol has it: a
     * DELETE carrying its Mcp-Session-Id. Its session is then shown as ended
     * rather than idle.
     */
    @org.springframework.web.bind.annotation.DeleteMapping("/mcp/{workspaceId}")
    fun close(@PathVariable workspaceId: Long, request: jakarta.servlet.http.HttpServletRequest): ResponseEntity<Void> {
        if (!access.canSee(workspaceId)) return ResponseEntity.notFound().build()
        return if (sessions.end(workspaceId, request)) ResponseEntity.noContent().build() else ResponseEntity.notFound().build()
    }

    /**
     * The workspace's skills, each under the name a client asks for it by.
     * Issue #617.
     *
     * A skill is what both a prompt and a resource are here: a page of
     * instructions a client picks by name - as a slash command, or as a
     * document to attach. The name is the skill's id; where two catalogs hold
     * one id, the first keeps the bare id and the rest are `catalog:id`, which
     * is the spelling `skill_load` already reads.
     */
    private fun offered(workspaceId: Long): List<Pair<String, GrantedSkill>> {
        val taken = mutableSetOf<String>()
        return skills.offeredOutside(workspaceId).map { skill ->
            val bare = skill.key.lowercase()
            val name = if (taken.add(bare)) skill.key else "${skill.catalog}:${skill.key}"
            name to skill
        }
    }

    private fun prompt(name: String, skill: GrantedSkill): Map<String, Any> = buildMap {
        put("name", name)
        put("title", skill.name)
        skill.description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
        put("arguments", emptyList<Any>())
    }

    private fun resource(skill: GrantedSkill): Map<String, Any> = buildMap {
        put("uri", uriOf(skill))
        put("name", skill.key)
        put("title", skill.name)
        skill.description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
        put("mimeType", MARKDOWN)
    }

    /**
     * The My Claude Code guide as a prompt, a slash command in Claude Code -
     * unless a skill of the workspace already took its name, which keeps it.
     */
    private fun guidePrompt(workspaceId: Long): List<Map<String, Any>> =
        if (guideNamedBySkill(workspaceId)) {
            emptyList()
        } else {
            listOf(
                mapOf(
                    "name" to ClaudeCodeGuide.NAME,
                    "title" to ClaudeCodeGuide.TITLE,
                    "description" to ClaudeCodeGuide.DESCRIPTION,
                    "arguments" to emptyList<Any>(),
                ),
            )
        }

    private fun guideNamedBySkill(workspaceId: Long): Boolean =
        offered(workspaceId).any { it.first.equals(ClaudeCodeGuide.NAME, ignoreCase = true) }

    private fun guideResource(): Map<String, Any> = mapOf(
        "uri" to ClaudeCodeGuide.URI,
        "name" to ClaudeCodeGuide.NAME,
        "title" to ClaudeCodeGuide.TITLE,
        "description" to ClaudeCodeGuide.DESCRIPTION,
        "mimeType" to MARKDOWN,
    )

    private fun promptGot(id: JsonNode, workspaceId: Long, params: JsonNode): ResponseEntity<Any> {
        val asked = params.path("name").stringValue(null).orEmpty()
        if (asked.equals(ClaudeCodeGuide.NAME, ignoreCase = true) && !guideNamedBySkill(workspaceId)) {
            return ok(
                id,
                mapOf(
                    "description" to ClaudeCodeGuide.DESCRIPTION,
                    "messages" to listOf(mapOf("role" to "user", "content" to mapOf("type" to "text", "text" to claudeCode.page()))),
                ),
            )
        }
        val skill = offered(workspaceId).firstOrNull { it.first.equals(asked, ignoreCase = true) }?.second
            ?: return ResponseEntity.ok(error(id, INVALID_PARAMS, "There is no prompt called $asked"))
        return ok(
            id,
            buildMap {
                skill.description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
                put(
                    "messages",
                    listOf(mapOf("role" to "user", "content" to mapOf("type" to "text", "text" to skill.content))),
                )
            },
        )
    }

    private fun resourceRead(id: JsonNode, workspaceId: Long, params: JsonNode): ResponseEntity<Any> {
        val asked = params.path("uri").stringValue(null).orEmpty()
        if (asked == ClaudeCodeGuide.URI) {
            return ok(id, mapOf("contents" to listOf(mapOf("uri" to asked, "mimeType" to MARKDOWN, "text" to claudeCode.page()))))
        }
        val skill = offered(workspaceId).firstOrNull { uriOf(it.second) == asked }?.second
            ?: return ResponseEntity.ok(error(id, RESOURCE_NOT_FOUND, "There is no resource at $asked"))
        return ok(id, mapOf("contents" to listOf(mapOf("uri" to asked, "mimeType" to MARKDOWN, "text" to skill.content))))
    }

    /** `orknux://skills/<catalog>/<id>`, each part encoded, since a catalog is whatever somebody named a folder. */
    private fun uriOf(skill: GrantedSkill): String =
        "orknux://skills/" + encode(skill.catalog) + "/" + encode(skill.key)

    private fun encode(part: String): String = URLEncoder.encode(part, StandardCharsets.UTF_8).replace("+", "%20")

    /** An answer that was ready before the method returned, which is most of them. */
    private fun done(answer: ResponseEntity<Any>): CompletableFuture<ResponseEntity<Any>> =
        CompletableFuture.completedFuture(answer)

    private fun error(id: JsonNode?, code: Int, says: String): Map<String, Any?> =
        mapOf("jsonrpc" to "2.0", "id" to id, "error" to mapOf("code" to code, "message" to says))

    private fun initialize(workspaceId: Long): Map<String, Any> = mapOf(
        // Answered with the version this was written against. A client asking
        // for a newer one is told what it is talking to and decides for itself.
        "protocolVersion" to PROTOCOL,
        "capabilities" to mapOf(
            "tools" to mapOf("listChanged" to false),
            // The workspace's skills, both ways a client may want them. Issue #617.
            "prompts" to mapOf("listChanged" to false),
            "resources" to mapOf("listChanged" to false, "subscribe" to false),
        ),
        "serverInfo" to mapOf("name" to "orknux", "version" to VERSION),
        "instructions" to
            "Orknux, a workflow and agent platform. These tools read and operate one workspace: its " +
            "workflows, its runs and its agents. Everything that has a page comes back with a `url`; " +
            "use it when you refer to something, and never invent one. The workspace's skills - how it " +
            "goes about things - are offered as prompts and as resources. " +
            // The other direction, for the client this most often is.
            "If you are Claude Code, the resource ${ClaudeCodeGuide.URI} (also the prompt ${ClaudeCodeGuide.NAME}) " +
            "says how to connect Orknux back to this session, so an Orknux chat is answered by you (My Claude Code). " +
            // How a file reaches a tool that sends one: by key, the bytes uploaded rather than typed.
            "A tool that sends a file takes a contentKey, never the file's content: upload the file's " +
            "bytes as they are - curl --data-binary @report.pdf -H \"Authorization: Bearer <your token>\" " +
            "\"${web.baseUrl.trimEnd('/')}${McpFiles.path(workspaceId)}?filename=report.pdf&seconds=120\" - and pass the " +
            "contentKey it answers. Prefer that to any tool that takes the content as base64. The file is " +
            "temporary: kept for `seconds`, or the longest allowed, and then gone; ${FileTools.KEEP} keeps text " +
            "or base64 the same way, ${FileTools.KEPT} lists what you hold and ${FileTools.FORGET} lets one go.",
    )

    /**
     * One call, run and wrapped as MCP expects.
     *
     * A tool that failed answers `isError` with the reason as text rather than a
     * JSON-RPC error: the protocol reserves those for the call not happening at
     * all, and a model needs to read what went wrong to try something else.
     */
    private fun call(scope: OrknuxScope, params: JsonNode, custom: Set<String>?): CompletableFuture<Map<String, Any>> {
        val name = params.path("name").stringValue(null).orEmpty()
        if (custom != null && !chosen(custom, name)) {
            return CompletableFuture.completedFuture(content("There is no tool called $name", failed = true))
        }
        /*
         * An admin workspace's own tools, where this is one: reading other
         * workspaces and the admin pages, decided at the call from the
         * workspace's row exactly as for its agents. Anywhere else the name is
         * refused by the tool itself, as one there is not.
         */
        if (adminTools.handles(name)) {
            val arguments = params.path("arguments").takeUnless { it.isMissingNode || it.isNull }
            val answer = adminTools.run(scope.workspaceId, signedIn().ifEmpty { "mcp" }, name, arguments?.let(mapper::writeValueAsString) ?: "{}")
            return CompletableFuture.completedFuture(content(answer, failed = runCatching { mapper.readTree(answer).has("error") }.getOrDefault(false)))
        }
        if (!tools.handles(name)) {
            val arguments = params.path("arguments").takeUnless { it.isMissingNode || it.isNull }
            val answer = lent.run(
                scope.workspaceId, name, arguments?.let(mapper::writeValueAsString) ?: "{}", signedIn(), scope.mayWrite,
                sessionId = files.sessionOf(scope.workspaceId, signedIn(), create = false),
            )
            return CompletableFuture.completedFuture(answered(answer))
        }
        if (!tools.handles(name)) {
            return CompletableFuture.completedFuture(content("There is no tool called $name", failed = true))
        }

        val arguments = params.path("arguments").takeUnless { it.isMissingNode || it.isNull }
        return tools.runAsync(scope, name, arguments?.let(mapper::writeValueAsString) ?: "{}").thenApply { answer ->
            // The surface reports its own refusals as `{"error": ...}`; those
            // are the tool's answer, not a transport failure, but the client
            // should still see them as an error rather than as a result to act
            // on.
            answered(answer)
        }
    }

    /**
     * A tool's answer as MCP content. A picture comes back as a picture a client
     * can show, not as base64 inside text: with no conversation to keep it in,
     * the tool answers the bytes themselves - a drawing, a screenshot, a picture
     * sent in a channel - which a client would otherwise paste as a page of
     * letters. A refusal is `{"error": ...}`: the tool's answer, not a transport
     * failure, but one the client should still see as an error.
     */
    private fun answered(answer: String): Map<String, Any> {
        val read = runCatching { mapper.readTree(answer) }.getOrNull()
        val refused = read?.has("error") == true
        val picture = read?.path("picture")?.takeIf { it.isTextual }?.stringValue()
        if (!refused && picture != null && read is tools.jackson.databind.node.ObjectNode) {
            val rest = read.deepCopy().apply { remove("picture") }
            return mapOf(
                "content" to listOf(
                    mapOf("type" to "image", "data" to picture, "mimeType" to (read.path("contentType").stringValue(null) ?: "image/png")),
                    mapOf("type" to "text", "text" to mapper.writeValueAsString(rest)),
                ),
                "isError" to false,
            )
        }
        return content(answer, failed = refused)
    }

    private fun content(text: String, failed: Boolean): Map<String, Any> = mapOf(
        "content" to listOf(mapOf("type" to "text", "text" to text)),
        "isError" to failed,
    )

    /**
     * A tool as MCP wants it: a name, a description, and a JSON Schema.
     *
     * Everything is a string, which is what [ToolSpec] carries and what these
     * tools actually take — an id is as happily read from `"19"` as from `19`,
     * and a schema claiming otherwise would make clients refuse calls that work.
     */
    private fun described(spec: ToolSpec): Map<String, Any> = mapOf(
        "name" to spec.name,
        "description" to spec.description,
        "inputSchema" to mapOf(
            "type" to "object",
            "properties" to spec.parameters.associate { parameter ->
                parameter.name to mapOf("type" to "string", "description" to parameter.description)
            },
            "required" to spec.parameters.filter { it.required }.map { it.name },
        ),
    )

    private fun ok(id: JsonNode, result: Any): ResponseEntity<Any> =
        ResponseEntity.status(HttpStatus.OK).body(mapOf("jsonrpc" to "2.0", "id" to id, "result" to result))

    private companion object {
        val log = LoggerFactory.getLogger(McpAPI::class.java)

        /** The revision of the protocol these shapes were written against. */
        const val PROTOCOL = "2025-06-18"
        const val VERSION = "1.0"

        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602

        /** What the protocol answers a `resources/read` for an address nothing is at. */
        const val RESOURCE_NOT_FOUND = -32002

        const val MARKDOWN = "text/markdown"
    }
}
