package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.test.context.support.WithMockUser

/**
 * A plugin's `sessionEvent` decorator: declared in its code, kept on its row,
 * and run over the transcript on its way to the page - changing what is drawn
 * and saying which plugin did, never what is stored.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SessionEventDecoratorsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val upload: PluginUploadAPI,
    @Autowired val plugins: PluginRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val events: io.mszymanski.orknux.server.llm.LlmSessionEventRepository,
) {

    private var workspaceId = 0L

    @BeforeEach
    fun reset() {
        plugins.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "decorated-${System.nanoTime()}")).id)
    }

    /** Names a member's id the way the Slack plugin's decorator does, from a list instead of Slack. */
    private fun source(run: String = DIRECTORY, target: String = "sessionEvent") = """
        export default class Names extends OrknuxPlugin {
          id() { return 'names'; }
          apiVersion() { return 1; }
          decorators() {
            return [{ name: 'memberNames', target: '$target', description: 'Members by name.', run: $run }];
          }
        }
    """.trimIndent()

    private fun load(text: String) = upload.upload(MockMultipartFile("file", "names.js", "text/javascript", text.toByteArray()), null, null)

    private fun transcript(session: Long) = graphQlTester.document(
        "{ llmSessionEvents(sessionId: $session, ascending: true) { content { actor content decoratedBy } } }",
    ).execute()

    @Test
    fun `a decorator changes what the transcript draws, says it did, and stores nothing`() {
        load(source())
        val session = recorder.open(workspaceId, "chat:", "decorated-${System.nanoTime()}")
        recorder.userSaid(session, "U012ABCDEF", "ping <@U012ABCDEF> about the deploy")
        recorder.agentSaid(session, "helper", "nothing to name here")

        val shown = transcript(session)
        shown.path("llmSessionEvents.content[0].actor").entity(String::class.java).isEqualTo("Ada Lovelace (U012ABCDEF)")
        shown.path("llmSessionEvents.content[0].content").entity(String::class.java).isEqualTo("ping Ada Lovelace (U012ABCDEF) about the deploy")
        shown.path("llmSessionEvents.content[0].decoratedBy").entityList(String::class.java).containsExactly("names")
        shown.path("llmSessionEvents.content[1].content").entity(String::class.java).isEqualTo("nothing to name here")
        shown.path("llmSessionEvents.content[1].decoratedBy").entityList(String::class.java).hasSize(0)

        // What is kept is what was written.
        assertThat(events.findAll().filter { it.sessionId == session }.map { it.actor }).contains("U012ABCDEF")
    }

    @Test
    fun `a decorator that fails leaves the lines as they were`() {
        load(source(run = "() => { throw new Error('Slack is down'); }"))
        val session = recorder.open(workspaceId, "chat:", "failing-${System.nanoTime()}")
        recorder.userSaid(session, "U012ABCDEF", "ping <@U012ABCDEF>")

        val shown = transcript(session)
        shown.path("llmSessionEvents.content[0].actor").entity(String::class.java).isEqualTo("U012ABCDEF")
        shown.path("llmSessionEvents.content[0].decoratedBy").entityList(String::class.java).hasSize(0)
    }

    @Test
    fun `a decorator of something this server does not draw is refused at upload`() {
        assertThatThrownBy { load(source(target = "workflowNode")) }.hasMessageContaining("decorates workflowNode, which is nothing this server draws")
    }

    private companion object {
        const val DIRECTORY = """(events) => {
              const names = { U012ABCDEF: 'Ada Lovelace' };
              const named = (text) => text == null ? null : text.replace(/<@(U[A-Z0-9]+)>|\b(U[A-Z0-9]{8,})\b/g, (whole, a, b) => {
                const id = a || b; return names[id] ? names[id] + ' (' + id + ')' : whole;
              });
              return events.map((one) => {
                const actor = named(one.actor), content = named(one.content);
                return actor === one.actor && content === one.content ? null : { actor, content };
              });
            }"""
    }
}
