package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.llm.SessionFrames
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** What the agent is told when the tools it holds have moved since its list of tools was written. */
class ConversationFrameTest {

    /**
     * A tool that grew an argument after the conversation began is called through tool_run, never by name: by
     * name the call carries only what the frozen list declares, and on llama.cpp the new argument is lost.
     */
    @Test
    fun `a tool that changed since the list was written is to be called through tool_run`() {
        val old = ToolSpec(name = "browser_query", description = "Finds elements.", parameters = listOf(ToolParameterSpec("selector", "A selector.", required = true)))
        val grown = old.copy(parameters = old.parameters + ToolParameterSpec("collect", "Scroll and gather.", required = false))
        val frame = SessionFrames.Frame(
            agentId = 1, modelId = 1, agentStamp = 0, system = null, tools = listOf(old), hunting = false,
            seenSystem = null, seenTools = mapOf(old.name to SessionFrames.shapeOf(old)),
        )

        val (said, _) = ConversationFrame.changes(frame, null, listOf(grown), emptySet(), 5)

        assertThat(said).contains("have changed since your list of tools was written")
            .contains("only with ${ToolRun.NAME}").contains("\"${ToolRun.TOOL}\": \"browser_query\"")
            .contains("collect").doesNotContain("or by name")
    }
}
