package io.mszymanski.orknux.server.modules

/**
 * Orknux Modular: the registry of what this installation is made of.
 *
 * Every perspective across the top of the interface is a module, and so is
 * every page under one. An entry here is the whole description of a module
 * that both halves read: its id (what is stored, and what the interface keys
 * its routes and their lazy chunks by - `navigation.ts` carries the same id on
 * each page), the perspective it is under, the GraphQL doors it owns (the
 * controllers marked [ModuleDoor], found when the schema is built - see
 * [ModuleDoors]), the agent and MCP tools that serve it (OrknuxTools answers
 * which, by family), the background jobs it runs, and the setting its switch
 * is held under. The `modules` query hands all of it to the interface, and to
 * whoever decides later which doors a separately deployed module takes with it.
 *
 * Switches only, for now: a module switched off is hidden, refused and idle,
 * not unloaded, so turning it back on needs no restart. The registry is the
 * foundation a module added later - or one run on its own - is one more entry
 * on; it is not a plugin system yet.
 */
enum class Perspective(val label: String) {
    AI("AI"),
    CHAT("Chat"),
    DESIGN("Design"),
    EXPLORE("Explore"),
    FLOW("Flow"),
    WORKSPACE("Workspace"),
    ;

    /** The module id of the perspective itself: `design`. */
    val id: String get() = name.lowercase()
}

/**
 * The pages of each perspective, as modules, in the order its menu draws them.
 *
 * Not modules, on purpose: the admin pages, Preferences, sign-in and a
 * workspace's own Settings - each is how a switch is put back or how a
 * workspace is run, and a switch that could hide them is one that locks
 * somebody out of undoing it. The manual belongs to no perspective.
 *
 * [enforced] says whether the server refuses the module's own doors to
 * somebody who is not an administrator while it is off; the rest are hidden
 * by the interface alone, because their doors are shared with modules that
 * stay on - the workflows a trigger picks from, the issues a board draws - and
 * refusing them would break those. [jobs] names the background work the
 * module runs, which does not run while it is off.
 */
enum class OrknuxModule(
    val perspective: Perspective,
    val slug: String,
    val label: String,
    val enforced: Boolean = false,
    val jobs: List<String> = emptyList(),
) {
    AGENTS(Perspective.AI, "agents", "Agents"),
    MODELS(Perspective.AI, "models", "Models"),
    TOOLS(Perspective.AI, "tools", "Tools"),
    SKILLS(Perspective.AI, "skills", "Skills"),
    MEMORY(Perspective.AI, "memory", "Memory"),
    BOXES(Perspective.AI, "boxes", "Boxes"),
    TASKS(Perspective.AI, "tasks", "Tasks"),
    SESSIONS(Perspective.AI, "sessions", "Sessions"),
    WATCHERS(Perspective.AI, "watchers", "Watchers"),
    SCHEDULES(Perspective.AI, "schedules", "Schedules"),

    CHATS(Perspective.CHAT, "chats", "Chats", enforced = true),
    GROUP_CHATS(Perspective.CHAT, "groups", "Channels", enforced = true),

    WIREFRAMES(Perspective.DESIGN, "wireframes", "Wireframes", enforced = true),
    DOCUMENTS(Perspective.DESIGN, "documents", "Documents", enforced = true),
    SHEETS(Perspective.DESIGN, "sheets", "Sheets", enforced = true),
    IMAGES(Perspective.DESIGN, "images", "Images", enforced = true),
    VIDEOS(Perspective.DESIGN, "videos", "Videos", enforced = true),

    RESEARCH(Perspective.EXPLORE, "research", "Research", enforced = true, jobs = listOf("research-mode-seeding")),
    DIAGRAMS(Perspective.EXPLORE, "diagrams", "Diagrams", enforced = true),
    FEEDS(Perspective.EXPLORE, "feeds", "Feeds", enforced = true, jobs = listOf("feed-fetch")),

    EXECUTIONS(Perspective.FLOW, "executions", "Executions"),
    WORKFLOWS(Perspective.FLOW, "workflows", "Workflows"),
    ACTIONS(Perspective.FLOW, "actions", "Actions"),
    FUNCTIONS(Perspective.FLOW, "functions", "Functions"),
    TRIGGERS(Perspective.FLOW, "triggers", "Triggers"),
    CONDITIONS(Perspective.FLOW, "conditions", "Conditions"),
    OBJECTS(Perspective.FLOW, "objects", "Objects"),

    ARTIFACTS(Perspective.WORKSPACE, "artifacts", "Artifacts"),
    VARIABLES(Perspective.WORKSPACE, "variables", "Variables"),
    PLUGINS(Perspective.WORKSPACE, "plugins", "Plugins"),
    ISSUES(Perspective.WORKSPACE, "issues", "Issues"),
    BOARDS(Perspective.WORKSPACE, "boards", "Boards"),
    AUDIT(Perspective.WORKSPACE, "audit", "Audit Log"),
    RECYCLE_BIN(Perspective.WORKSPACE, "recycle-bin", "Recycle Bin"),
    MCP(Perspective.WORKSPACE, "mcp", "MCP"),
    INTEGRATIONS(Perspective.WORKSPACE, "integrations", "Integrations"),
    ;

    /** `explore.feeds`: the perspective's id, then the page's. */
    val id: String get() = "${perspective.id}.$slug"

    companion object {
        fun byId(id: String): OrknuxModule? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Put on a GraphQL controller whose queries and mutations are the doors of one
 * module: while it or its perspective is switched off, every one of them
 * refuses somebody who is not an administrator, with
 * [ModuleSwitchedOffException]. Read once, when the schema is built, by
 * [ModuleDoors] - so a controller is put behind a switch by this line and
 * nothing else, a method added to it later is behind it too, and the registry
 * can say which doors are the module's.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class ModuleDoor(val module: OrknuxModule)
