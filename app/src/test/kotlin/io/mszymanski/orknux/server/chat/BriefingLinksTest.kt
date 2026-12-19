package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

/**
 * An agent sending somebody to a page of Orknux links it.
 *
 * Asked how to load a plugin, one answered "Open Administration -> Plugins"
 * in words. The briefing now carries this installation's address and its
 * pages as links, on the address an administrator set rather than the one the
 * server was started with - the same one app_link and mails use - and the
 * Slack link paragraph builds on it too.
 */
@SpringBootTest
class BriefingLinksTest(
    @Autowired val briefing: AgentBriefing,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val address: InstallationAddress,
    @Autowired val boxRows: io.mszymanski.orknux.server.box.BoxRepository,
) {
    @AfterEach
    fun forget() = address.set(null, "test")

    @Test
    fun `the briefing gives the installation's address and its pages as links, on the address an administrator set`() {
        val workspaceId = requireNotNull(workspaces.save(Workspace(name = "links-${System.nanoTime()}")).id)
        val agent = agents.save(Agent(workspaceId = workspaceId, name = "Linker", type = AgentType.LLM))
        address.set("https://orknux.example.com", "test")

        val said = requireNotNull(briefing.grants(agent))

        assertThat(said)
            .contains("This Orknux is at https://orknux.example.com.")
            .contains("give the page as a Markdown link")
            .contains("[Plugins](https://orknux.example.com/admin/plugins)")
            .contains("[Integrations](https://orknux.example.com/workspace/$workspaceId/integrations)")
            .contains("[your own settings](https://orknux.example.com/workspace/$workspaceId/agents/${agent.id}/settings)")
            .contains("[Preferences](https://orknux.example.com/preferences)")
    }

    /**
     * An agent with no box is told which it could have and how to ask. One
     * answered "this session has no shell, git or build tools" in a workspace
     * with boxes it could have asked for; nothing had told it they exist.
     */
    @Test
    fun `an agent with no box is told the boxes it could ask for, and one that may not ask is told who adds one`() {
        val workspaceId = requireNotNull(workspaces.save(Workspace(name = "boxes-${System.nanoTime()}")).id)
        val box = boxRows.save(io.mszymanski.orknux.server.box.Box(name = "builder-${System.nanoTime()}", label = "builders", address = "http://builder.invalid"))
        try {
            val asking = agents.save(Agent(workspaceId = workspaceId, name = "Asker", type = AgentType.LLM).apply { mayAskForTools = true })
            val said = requireNotNull(briefing.grants(asking))
            assertThat(said).contains("You have no box yet").contains("box:builders").contains("tools_request")

            val quiet = agents.save(Agent(workspaceId = workspaceId, name = "Quiet", type = AgentType.LLM).apply { mayAskForTools = false })
            assertThat(requireNotNull(briefing.grants(quiet))).contains("box:builders").contains("/agents/${quiet.id}/settings").doesNotContain("ask for it with tools_request")

            val holding = agents.save(Agent(workspaceId = workspaceId, name = "Holder", type = AgentType.LLM).apply { boxLabels = mutableListOf("builders") })
            assertThat(requireNotNull(briefing.grants(holding))).doesNotContain("You have no box yet")
        } finally {
            boxRows.delete(box)
        }
    }
}
