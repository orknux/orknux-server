package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.server.action.ScriptTimeouts
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.workflow.script.DeclaredPage
import io.mszymanski.orknux.workflow.script.PluginRunner
import io.mszymanski.orknux.workflow.script.ScriptResult
import org.slf4j.LoggerFactory
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseBody
import tools.jackson.databind.ObjectMapper

/**
 * The pages plugins add to the interface.
 *
 * A plugin declares a page - a name, a title, the line under it, and the top
 * section it is listed under, or Admin - and the interface draws it as every
 * other page is drawn: the section's menu, the card, the heading. What is inside
 * the card is the plugin's, and that is the part to be careful with, because it
 * is HTML with scripts in it written by somebody else.
 *
 * So the plugin's HTML is never put into the interface's own document. It is
 * served at an address of its own ([frame]) under a policy that makes it a
 * sandbox: the frame has no origin, so it holds no cookie and can call no API;
 * it may run its own inline script and nothing it fetches; and it may only be
 * framed by this server. The one way out is a message to the page around it,
 * which the interface turns into [callPluginPage] - answered by the plugin's
 * `handle` in the plugin sandbox, on behalf of the person looking, after the
 * same access check opening the page took.
 *
 * An Admin page belongs to the installation rather than to a workspace: only an
 * administrator may open it, and the plugin is handed no workspace and no
 * settings. Any other page is opened inside a workspace the person can see, and
 * gets that workspace's answers to the plugin's parameters.
 */
@Controller
class PluginPagesAPI(
    private val plugins: PluginRepository,
    private val declarations: PluginDeclarations,
    private val parameters: PluginParameters,
    private val permissions: PluginPermissions,
    private val capabilities: PluginCapabilities,
    private val sources: PluginSources,
    private val runner: PluginRunner,
    private val timeouts: ScriptTimeouts,
    private val access: WorkspaceAccess,
    private val auditRecorder: WorkspaceAuditRecorder,
    private val mapper: ObjectMapper,
    private val workspaces: io.mszymanski.orknux.server.workspace.WorkspaceRepository,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** Every page of every enabled plugin this person may open, in the plugins' order. */
    @QueryMapping
    fun pluginPages(): List<PluginPageView> {
        val admin = access.isAdmin()
        return plugins.findAllByOrderByNameAsc().filter { it.enabled }.flatMap { plugin ->
            declarations.readPages(plugin.declaredPages)
                .filter { it.perspective != ADMIN || admin }
                .map { PluginPageView(plugin.key, plugin.name, it.name, it.title, it.description, it.perspective.uppercase()) }
        }
    }

    /**
     * Answers `orknux.call(action, data)` from inside a page: the plugin's
     * `handle`, handed the call and the page's context. JSON in and JSON out,
     * both as text, because what a page passes is the plugin's shape and not
     * the schema's.
     */
    @MutationMapping
    fun callPluginPage(
        @Argument plugin: String,
        @Argument page: String,
        @Argument workspaceId: Long?,
        @Argument action: String,
        @Argument data: String?,
    ): String {
        val (owner, declared, opened) = opened(plugin, page, workspaceId)
        if (!declared.handles) throw PluginPageRefusedException("The page ${declared.title} answers nothing")
        val given = data?.let { runCatching { mapper.readTree(it) }.getOrNull() ?: throw PluginPageRefusedException("What the page sent is not JSON") }
        /*
         * An Admin page belongs to no workspace, but what a plugin keeps - its
         * store, its settings - is kept per workspace. So an Admin page may act
         * in one by naming it, `workspaceId` in what it sends: an administrator
         * opened it, and an administrator may see every workspace. The list it
         * chooses from is in its context.
         */
        val workspace = opened ?: given?.get("workspaceId")?.takeIf { declared.perspective == ADMIN && (it.isNumber || it.isString) }
            ?.let { named ->
                val id = named.asString().toLongOrNull() ?: throw PluginPageRefusedException("workspaceId is not a workspace's id")
                id.takeIf { workspaces.existsById(it) } ?: throw PluginPageRefusedException("There is no workspace $id")
            }
        val call = mapper.createObjectNode().put("action", action).also { it.set("data", given ?: mapper.nullNode()) }
        val answer = run(owner, declared, workspace, SURFACE_HANDLE, listOf(mapper.writeValueAsString(call), context(declared, workspace)))
        /*
         * A page is a door onto the plugin, and what it does through that door
         * is the plugin's business - so what is recorded is that it was used,
         * and by whom, in the workspace it was used in. An Admin page has no
         * workspace's log to write to.
         */
        // An Admin page reading a workspace is an administrator looking, as the Admin pages of the interface itself are; not logged per workspace.
        if (workspace != null && declared.perspective != ADMIN) {
            auditRecorder.record(workspace, WorkspaceAuditCategory.INTEGRATION, "Plugin ${owner.key}: page ${declared.title} used ($action)")
        }
        return when (answer) {
            is ScriptResult.Returned -> answer.json ?: "null"
            is ScriptResult.Failed -> throw PluginPageRefusedException("The page ${declared.title} could not answer: ${answer.reason}")
        }
    }

    /**
     * The page's body, as the document its frame loads.
     *
     * Its own policy: scripts written into it run,
     * nothing is fetched, nothing is submitted anywhere, and it is a sandbox
     * without `allow-same-origin`, so it is an origin of its own that can read
     * no cookie and reach no API. Only this server may frame it.
     */
    @GetMapping("/api/plugin-pages/{plugin}/{page}/frame")
    @ResponseBody
    fun frame(
        @PathVariable plugin: String,
        @PathVariable page: String,
        @RequestParam(required = false) workspaceId: Long?,
    ): ResponseEntity<String> {
        // Refused in words rather than with an error page: it is drawn inside a card, where a status code says nothing.
        val open = runCatching { opened(plugin, page, workspaceId) }
        val body = open.fold(
            onSuccess = { opened ->
                runCatching { drawn(opened) }.getOrElse { failure ->
                    log.warn("Plugin page {}/{} could not be drawn", plugin, page, failure)
                    trouble("The plugin could not draw this page.")
                }
            },
            onFailure = { refused -> trouble(refused.message ?: "This page cannot be opened.") },
        )
        return ResponseEntity.ok()
            .contentType(MediaType("text", "html", Charsets.UTF_8))
            .header("Content-Security-Policy", FRAME_POLICY)
            .header("X-Frame-Options", "SAMEORIGIN")
            .header("Cache-Control", "no-store")
            .header("X-Content-Type-Options", "nosniff")
            .body(document(body))
    }

    private fun drawn(open: Opened): String =
        when (val answer = run(open.plugin, open.page, open.workspace, SURFACE_RENDER, listOf(context(open.page, open.workspace)))) {
            is ScriptResult.Returned -> {
                val html = answer.json?.let { runCatching { mapper.readTree(it) }.getOrNull() }?.takeIf { it.isTextual }?.asString()
                when {
                    html == null -> trouble("The page did not answer with HTML.")
                    html.length > PluginRunner.MAX_PAGE_HTML_CHARS -> trouble("The page answered ${html.length} characters, and a page is at most ${PluginRunner.MAX_PAGE_HTML_CHARS}.")
                    else -> html
                }
            }
            is ScriptResult.Failed -> trouble("The plugin could not draw this page: ${answer.reason}")
        }

    private data class Opened(val plugin: Plugin, val page: DeclaredPage, val workspace: Long?)

    /** The plugin and its page, after the check opening it takes: an administrator for Admin, and a workspace one can see for the rest. */
    private fun opened(key: String, name: String, workspaceId: Long?): Opened {
        val plugin = plugins.findByKey(key)?.takeIf { it.enabled }
            ?: throw PluginPageRefusedException("There is no plugin $key, or it is switched off")
        val page = declarations.readPages(plugin.declaredPages).firstOrNull { it.name == name }
            ?: throw PluginPageRefusedException("The plugin $key has no page $name")
        if (page.perspective == ADMIN) {
            access.requireAdmin()
            return Opened(plugin, page, null)
        }
        val workspace = workspaceId ?: throw PluginPageRefusedException("The page ${page.title} is opened inside a workspace")
        access.requireVisible(workspace)
        return Opened(plugin, page, workspace)
    }

    /** What a page is told about where it is; an Admin page also gets every workspace, to choose one to act in. */
    private fun context(page: DeclaredPage, workspace: Long?): String {
        val told = linkedMapOf<String, Any?>("workspaceId" to workspace, "perspective" to page.perspective, "page" to page.name)
        if (page.perspective == ADMIN) {
            told["workspaces"] = workspaces.findAll().sortedBy { it.name.lowercase() }.map { mapOf("id" to it.id, "name" to it.name) }
        }
        return mapper.writeValueAsString(told)
    }

    private fun run(plugin: Plugin, page: DeclaredPage, workspace: Long?, surface: String, arguments: List<String>): ScriptResult =
        runner.call(
            sources.sourceOf(plugin), page.name, arguments,
            if (workspace == null) "{}" else parameters.settingsFor(plugin, workspace),
            permissions.grantedTo(plugin), capabilities.grantedTo(plugin),
            on = workspace, surface = surface,
            libraries = sources.librariesOf(plugin),
            owner = plugin.key,
            timeoutMillis = minOf(timeouts.forFunction(null, workspace) ?: MOST_MILLIS, MOST_MILLIS),
        )

    private fun trouble(said: String): String =
        "<p class=\"orknux-trouble\">${said.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")}</p>"

    /** The plugin's HTML in a document of the server's: its policy, the interface's look, and the bridge. */
    private fun document(body: String): String = """<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<style>$BASE_STYLE</style>
<script>$BRIDGE</script>
</head><body>
$body
</body></html>"""

    companion object {
        const val ADMIN = "Admin"
        const val SURFACE_RENDER = "pages:render"
        const val SURFACE_HANDLE = "pages:handle"

        /** A page is drawn while somebody waits for it, and a handle is a button they pressed. */
        const val MOST_MILLIS = 30_000L

        /**
         * Inline script and style, pictures as data, nothing fetched, nothing
         * submitted, and a sandbox with no origin. `allow-forms` lets a form's
         * submit reach the page's own script; `form-action 'none'` stops it
         * going anywhere else.
         */
        const val FRAME_POLICY =
            "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; " +
                "font-src data:; connect-src 'none'; form-action 'none'; base-uri 'none'; frame-ancestors 'self'; " +
                "sandbox allow-scripts allow-forms"

        /**
         * The interface's look, as far as a frame can have it: the colours are
         * the interface's own tokens, sent in by the page around the frame once
         * it has loaded (`orknuxPage: 'theme'`), with the dark ones until then.
         */
        private val BASE_STYLE = """
:root{color-scheme:dark;--color-bg:#09090b;--color-surface:#121214;--color-surface-raised:#18181b;--color-border:#27272a;--color-surface-hover:#27272a;--color-text-primary:#fafafa;--color-text-body:#e4e4e7;--color-text-secondary:#a1a1aa;--color-text-muted:#71717a;--color-accent:#fafafa;--color-accent-foreground:#09090b;--color-accent-brand:#5f8467;--color-danger:#f87171;--font-sans:ui-sans-serif,system-ui,-apple-system,'Segoe UI',sans-serif;--font-mono:ui-monospace,'SFMono-Regular','Cascadia Mono',monospace}
*{box-sizing:border-box}
html,body{margin:0;padding:0;background:transparent;color:var(--color-text-body);font:14px/1.5 var(--font-sans)}
h1,h2,h3,h4{color:var(--color-text-primary);margin:0 0 8px;font-weight:600}
h2{font-size:16px}h3{font-size:14px}
p{margin:0 0 12px}
a{color:var(--color-accent-brand)}
small,.muted{color:var(--color-text-secondary)}
label{display:block;color:var(--color-text-primary);font-size:13px;font-weight:500;margin:0 0 4px}
input,select,textarea{width:100%;font:inherit;color:var(--color-text-primary);background:var(--color-surface);border:1px solid var(--color-border);border-radius:6px;padding:6px 10px;outline:none}
input:focus,select:focus,textarea:focus{border-color:var(--color-text-secondary)}
input[type=checkbox],input[type=radio]{width:auto}
input[type=file]{padding:4px}
textarea{min-height:72px;resize:vertical}
button{font:inherit;font-size:13px;font-weight:500;border-radius:6px;padding:6px 14px;cursor:pointer;border:1px solid var(--color-border);background:var(--color-surface);color:var(--color-text-primary)}
button:hover{background:var(--color-surface-hover)}
button.primary,button[type=submit]{background:var(--color-accent-brand);border-color:var(--color-accent-brand);color:#fff}
button:disabled{opacity:.5;cursor:default}
table{width:100%;border-collapse:collapse}
th{text-align:left;font:500 11px var(--font-mono);text-transform:uppercase;letter-spacing:.04em;color:var(--color-text-muted);padding:8px;border-bottom:1px solid var(--color-border)}
td{padding:8px;border-bottom:1px solid var(--color-border)}
code,pre{font-family:var(--font-mono);font-size:12px}
pre{background:var(--color-surface);border:1px solid var(--color-border);border-radius:6px;padding:10px;overflow:auto}
.field{margin:0 0 16px}
.error,.orknux-trouble{color:var(--color-danger)}
""".trimIndent().replace("\n", "")

        /**
         * `orknux` inside the frame: `call(action, data)` answered by the
         * plugin's `handle`, `download({ filename, base64, contentType })`
         * saved by the page around it, which is the one with a document to
         * download into, and its height reported as it changes, so the card
         * grows with what is in it rather than scrolling inside itself.
         */
        private val BRIDGE = """
(function(){var next=0,waiting={};
function up(m){parent.postMessage(m,'*');}
window.orknux={theme:'dark',
call:function(action,data){return new Promise(function(ok,no){var id=++next;waiting[id]={ok:ok,no:no};up({orknuxPage:'call',id:id,action:String(action),data:data===undefined?null:data});});},
download:function(f){up({orknuxPage:'download',filename:String(f.filename),base64:String(f.base64),contentType:String(f.contentType||'application/octet-stream')});}};
addEventListener('message',function(e){if(e.source!==parent)return;var m=e.data;if(!m)return;
if(m.orknuxPage==='answer'){var w=waiting[m.id];if(!w)return;delete waiting[m.id];if(m.error)w.no(new Error(m.error));else w.ok(m.value);}
else if(m.orknuxPage==='theme'){var r=document.documentElement;window.orknux.theme=m.theme;r.style.colorScheme=m.theme;for(var k in m.tokens){if(k.indexOf('--')===0)r.style.setProperty(k,m.tokens[k]);}}});
var last=0;function size(){var h=Math.ceil(document.documentElement.scrollHeight);if(h!==last){last=h;up({orknuxPage:'height',height:h});}}
addEventListener('load',function(){size();if(window.ResizeObserver)new ResizeObserver(size).observe(document.body);});
up({orknuxPage:'ready'});})();
""".trimIndent().replace("\n", "")
    }
}

/** A page a plugin adds, as the interface lists it. */
data class PluginPageView(
    val plugin: String,
    val pluginName: String,
    val name: String,
    val title: String,
    val description: String?,
    val perspective: String,
)

/** Why a plugin's page cannot be opened or answered, in words. */
class PluginPageRefusedException(message: String) : RuntimeException(message)
