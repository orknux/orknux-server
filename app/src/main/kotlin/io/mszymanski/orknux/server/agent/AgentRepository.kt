package io.mszymanski.orknux.server.agent

import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface AgentRepository : JpaRepository<Agent, Long> {

    /** The agents of a workspace that think with this model. */
    fun findByWorkspaceIdAndModelId(workspaceId: Long, modelId: Long): List<Agent>

    /**
     * The boxes an agent is granted now, read from the row rather than from an
     * entity: a query for a column goes to the database, where a lookup by id
     * hands back whatever copy the persistence context already holds.
     */
    @Query("select a.boxLabelsText from Agent a where a.id = :id")
    fun boxLabelsTextOf(@Param("id") id: Long): String?

    /** The secret catalogs an agent holds now, read from the rows; see [boxLabelsTextOf] for why not the entity. */
    @Query("select c from Agent a join a.secretCatalogs c where a.id = :id")
    fun secretCatalogsOf(@Param("id") id: Long): List<String>

    /** And the variable catalogs, the same way. */
    @Query("select c from Agent a join a.variableCatalogs c where a.id = :id")
    fun variableCatalogsOf(@Param("id") id: Long): List<String>

    /** Every agent marking a recipe on [boxRef] its own way; for a box that is gone. */
    @Query("select distinct a from Agent a join a.recipeMarks m where m.boxRef = :boxRef")
    fun findByRecipeMarkOnBox(@Param("boxRef") boxRef: String): List<Agent>

    /** Every agent marking any of [recipeIds] its own way; for recipes that are gone. */
    @Query("select distinct a from Agent a join a.recipeMarks m where m.recipeId in :recipeIds")
    fun findByRecipeMarkOn(@Param("recipeIds") recipeIds: Collection<Long>): List<Agent>

    /** The workspace's agents whose recipe slots read a variable of this catalog. */
    @Query("select distinct a from Agent a join a.recipeVariables r where a.workspaceId = :workspaceId and a.temporary = false and r.catalog = :catalog")
    fun findReadingRecipeCatalog(@Param("workspaceId") workspaceId: Long, @Param("catalog") catalog: String): List<Agent>

    /** The workspace's agents granted the secrets of this catalog, exactly as spelled. */
    @Query("select a from Agent a join a.secretCatalogs c where a.workspaceId = :workspaceId and a.temporary = false and c = :name")
    fun findGrantedSecretCatalog(@Param("workspaceId") workspaceId: Long, @Param("name") name: String): List<Agent>

    /** And the values of this catalog. */
    @Query("select a from Agent a join a.variableCatalogs c where a.workspaceId = :workspaceId and a.temporary = false and c = :name")
    fun findGrantedVariableCatalog(@Param("workspaceId") workspaceId: Long, @Param("name") name: String): List<Agent>

    /**
     * The workspace an agent is in, without the agent.
     *
     * What an access check needs, asked before anything else on every screen
     * about one agent. Loading the agent for it reads its ten lists. Issue #616.
     */
    @Query("SELECT a.workspaceId FROM Agent a WHERE a.id = :id")
    fun workspaceIdOf(@Param("id") id: Long): Long?

    /**
     * A workspace's agents, less the temporary ones an agent made inside a
     * conversation: those belong to that conversation and are in no list, no
     * picker, no listing and no copy of the workspace. Every list reads one of
     * these two, so the rule is kept here once rather than at each of them.
     */
    @Query("SELECT a FROM Agent a WHERE a.workspaceId = :workspaceId AND a.temporary = false")
    fun findByWorkspaceId(@Param("workspaceId") workspaceId: Long, pageable: Pageable): Page<Agent>

    /** The temporary agents one conversation created, oldest first. */
    @Query("SELECT a FROM Agent a WHERE a.temporary = true AND a.createdBySessionId = :session ORDER BY a.id")
    fun findTemporaryBySession(@Param("session") session: Long): List<Agent>

    /** Every temporary agent, for the sweep that removes the ones whose conversation went quiet. */
    @Query("SELECT a FROM Agent a WHERE a.temporary = true")
    fun findTemporary(): List<Agent>

    /**
     * The same, narrowed to what a word appears in.
     *
     * The name and the description, which are the two things a row shows that
     * somebody could be remembering. Case-insensitive and a substring rather
     * than a prefix: what people recall of a description is a phrase from the
     * middle of it, not how it opened.
     *
     * Asked of the database rather than sieved in the browser because the list
     * is paged - narrowing what arrived on page one would hide matches sitting
     * on page four and quietly call that "no results".
     */
    @Query(
        """
        SELECT a FROM Agent a
        WHERE a.workspaceId = :workspaceId AND a.temporary = false
          AND (LOWER(a.name) LIKE LOWER(CONCAT('%', :looking, '%'))
            OR LOWER(COALESCE(a.description, '')) LIKE LOWER(CONCAT('%', :looking, '%')))
        """,
    )
    fun searching(
        @Param("workspaceId") workspaceId: Long,
        @Param("looking") looking: String,
        pageable: Pageable,
    ): Page<Agent>

    /**
     * All of them, in an order somebody would recognise.
     *
     * Beside the paged one because two callers want the whole list rather than a
     * screenful of it: the chat that has to open on *some* agent when nobody has
     * chatted here yet, and the name a new agent is given when the one derived
     * from a model is taken. Neither is drawing a page, and asking for one of
     * unbounded size to get a list reads as a page that forgot its size.
     */
    @Query("SELECT a FROM Agent a WHERE a.workspaceId = :workspaceId AND a.temporary = false")
    fun findByWorkspaceId(@Param("workspaceId") workspaceId: Long, sort: Sort): List<Agent>

    /**
     * The workspace's agent of this name. Not a temporary one: their names are
     * their conversation's (V678), so one may share a name with an agent of the
     * workspace, or with another conversation's.
     */
    @Query("select a from Agent a where a.workspaceId = :workspaceId and a.temporary = false and a.name = :name")
    fun findByWorkspaceIdAndName(@Param("workspaceId") workspaceId: Long, @Param("name") name: String): Agent?

    /** A conversation's own temporary agent of this name. */
    @Query("select a from Agent a where a.createdBySessionId = :session and a.temporary = true and a.name = :name")
    fun findTemporaryNamed(@Param("session") session: Long, @Param("name") name: String): Agent?

    /** However the name was typed: a model asking for an agent has read it, not copied it. */
    @Query("select a from Agent a where a.workspaceId = :workspaceId and a.temporary = false and lower(a.name) = lower(:name)")
    fun findNamed(@Param("workspaceId") workspaceId: Long, @Param("name") name: String): Agent?

    /**
     * Which of the workspace's agents were granted this tool.
     *
     * Exactly as spelled, not however it was typed, because that is how the
     * grant is read: [WorkspaceToolCaller] looks the name up with
     * `findByWorkspaceIdAndName`, so a grant that differs by a letter's case is
     * already a grant that resolves to nothing and there is nothing here to
     * protect.
     */
    @Query("select a from Agent a join a.tools t where a.workspaceId = :workspaceId and a.temporary = false and t = :name")
    fun findGrantedTool(@Param("workspaceId") workspaceId: Long, @Param("name") name: String): List<Agent>

    /** Which of the workspace's agents were granted this skill catalog, spelled the same way. */
    @Query("select a from Agent a join a.skillCatalogs c where a.workspaceId = :workspaceId and a.temporary = false and c = :name")
    fun findGrantedSkillCatalog(@Param("workspaceId") workspaceId: Long, @Param("name") name: String): List<Agent>

    /**
     * Which of the workspace's agents were granted this memory catalog, spelled
     * the same way.
     *
     * Exactly as spelled for the reason the tool grant is: `MemoryTool` keeps
     * the catalogs whose `name` is `in` the granted set, so a grant differing by
     * a letter's case already reads nothing and there is nothing here to protect.
     */
    @Query("select a from Agent a join a.memoryCatalogs c where a.workspaceId = :workspaceId and a.temporary = false and c = :name")
    fun findGrantedMemoryCatalog(@Param("workspaceId") workspaceId: Long, @Param("name") name: String): List<Agent>

    /**
     * Which of the workspace's agents were granted this MCP server, spelled the
     * same way.
     *
     * Exactly as spelled for the reason the other three are: `McpToolCaller`
     * intersects the granted names with the servers the workspace has, so a
     * grant differing by a letter's case already resolves to nothing.
     *
     * Unlike the other three this is not read to refuse a delete but to undo
     * the grant — see `McpServerAPI.removeMcpServer` — so the agents are what
     * the caller wants, not a sentence naming them.
     */
    @Query("select a from Agent a join a.mcpServers s where a.workspaceId = :workspaceId and a.temporary = false and s = :name")
    fun findGrantedMcpServer(@Param("workspaceId") workspaceId: Long, @Param("name") name: String): List<Agent>

    /** The workspace's agents granted this connection, a conversation's own temporary ones among them. */
    @Query("select distinct a from Agent a join a.connections c where a.workspaceId = :workspaceId and c = :id")
    fun findGrantedConnection(@Param("workspaceId") workspaceId: Long, @Param("id") id: Long): List<Agent>

    /**
     * The workspace's agents that may ask this one, as their ids and names.
     *
     * Only the two columns: an agent row brings its eager lists with it, a
     * select each, so reading the rows would cost the settings page a handful
     * of statements per agent that asks.
     */
    @Query(
        "select new io.mszymanski.orknux.server.agent.AgentNamed(a.id, a.name) from Agent a join a.agents g " +
            "where a.workspaceId = :workspaceId and a.temporary = false and g = :id order by a.name",
    )
    fun findAsking(@Param("workspaceId") workspaceId: Long, @Param("id") id: Long): List<AgentNamed>

    /** The same, for the agents that have this one as an advisor. */
    @Query(
        "select new io.mszymanski.orknux.server.agent.AgentNamed(a.id, a.name) from Agent a join a.advisors g " +
            "where a.workspaceId = :workspaceId and a.temporary = false and g.advisorId = :id order by a.name",
    )
    fun findAdvised(@Param("workspaceId") workspaceId: Long, @Param("id") id: Long): List<AgentNamed>
}

/** An agent by its id and name, and nothing else read. */
data class AgentNamed(val id: Long, val name: String)

