package io.mszymanski.orknux.server.modules

import graphql.GraphQLError
import graphql.schema.DataFetchingEnvironment
import io.mszymanski.orknux.server.graphql.codeOf
import io.mszymanski.orknux.server.graphql.refused
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.beans.factory.ObjectProvider
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/**
 * One entry of the module registry, as Admin -> Settings -> Modules draws it
 * and as anything deciding where a module runs would read it.
 */
data class ModuleView(
    /** `design` for a perspective, `explore.feeds` for a page under one; what the interface keys its routes by. */
    val id: String,
    /** The perspective's id a page is under; null for a perspective itself. */
    val perspective: String?,
    val label: String,
    val enabled: Boolean,
    /** Whether an administrator may press it: not under Chat where the configuration file turned chat off. */
    val configurable: Boolean,
    /** Whether the server refuses the module's own doors while it is off, or the interface only hides it. */
    val enforced: Boolean,
    /** The GraphQL fields it owns, `Query.feedSources`. */
    val doors: List<String>,
    /** The orknux_* tools that serve it. */
    val tools: List<String>,
    /** The background work it runs, which does not run while it is off. */
    val jobs: List<String>,
    /** The installation setting its switch is held under. */
    val setting: String,
)

/**
 * Admin -> Settings -> Modules: which perspectives and pages the people using
 * this installation are offered. See [ModuleSwitches] and [OrknuxModule].
 */
@Controller
class ModuleAPI(
    private val switches: ModuleSwitches,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    private val doors: ModuleDoorBook,
    /** Late, for the tool families: the tools reach most of the application. */
    private val tools: ObjectProvider<OrknuxTools>,
) {

    /** What is switched off, for anyone signed in: the interface hides it from everybody's navigation. */
    @QueryMapping
    fun modulesSwitchedOff(): List<String> {
        access.requireSignedIn()
        return switches.off().sorted()
    }

    /** The registry: every perspective followed by its pages, with what each owns. Administrators only. */
    @QueryMapping
    fun modules(): List<ModuleView> {
        access.requireAdmin()
        return views()
    }

    @MutationMapping
    fun setModuleEnabled(@Argument id: String, @Argument enabled: Boolean): List<ModuleView> {
        access.requireAdmin()
        switches.set(id, enabled, currentUser())
        val said = Perspective.entries.firstOrNull { it.id == id }?.let { "Perspective ${it.label}" }
            ?: "Module ${OrknuxModule.byId(id)?.label ?: id}"
        audit.record(null, WorkspaceAuditCategory.WORKSPACE, "$said switched ${if (enabled) "on" else "off"} for users")
        return views()
    }

    @MutationMapping
    fun resetModules(): List<ModuleView> {
        access.requireAdmin()
        switches.reset()
        audit.record(null, WorkspaceAuditCategory.WORKSPACE, "Every module switched back on for users")
        return views()
    }

    private fun views(): List<ModuleView> {
        val off = switches.off()
        val toolsOf = tools.getObject().toolsByModule()
        return Perspective.entries.flatMap { perspective ->
            val pages = OrknuxModule.entries.filter { it.perspective == perspective }
            listOf(
                ModuleView(
                    id = perspective.id,
                    perspective = null,
                    label = perspective.label,
                    enabled = perspective.id !in off,
                    configurable = switches.configurable(perspective.id),
                    enforced = pages.any { it.enforced },
                    doors = emptyList(),
                    tools = emptyList(),
                    jobs = emptyList(),
                    setting = ModuleSwitches.settingOf(perspective.id),
                ),
            ) + pages.map { module ->
                ModuleView(
                    id = module.id,
                    perspective = perspective.id,
                    label = module.label,
                    enabled = module.id !in off,
                    configurable = switches.configurable(module.id),
                    enforced = module.enforced,
                    doors = doors.of(module),
                    tools = toolsOf[module].orEmpty().sorted(),
                    jobs = module.jobs,
                    setting = ModuleSwitches.settingOf(module.id),
                )
            }
        }
    }

    private fun currentUser(): String = SecurityContextHolder.getContext().authentication?.name ?: "system"
}

@Component
class ModuleExceptionResolver : DataFetcherExceptionResolverAdapter() {
    override fun resolveToSingleError(exception: Throwable, environment: DataFetchingEnvironment): GraphQLError? {
        val type = when (exception) {
            is ModuleSwitchedOffException -> ErrorType.FORBIDDEN
            is UnknownModuleException -> ErrorType.BAD_REQUEST
            else -> return null
        }
        return refused(exception, type, environment)
    }
}

/**
 * The same refusal at a door that is not GraphQL - a chat's stream, a group
 * chat's - in the shape the chat's own stream handler answers in: the English
 * in `detail`, the code and arguments beside it.
 */
@RestControllerAdvice
class ModuleSwitchedOffHandler {
    @ExceptionHandler(ModuleSwitchedOffException::class)
    fun switchedOff(exception: ModuleSwitchedOffException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, exception.message ?: "Switched off").apply {
            setProperty("code", codeOf(exception))
            setProperty("arguments", exception.arguments)
        }
}
