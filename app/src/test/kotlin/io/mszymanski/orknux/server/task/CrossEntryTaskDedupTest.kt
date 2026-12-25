package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.connector.model.LlmModel
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.ProviderType
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.issue.Assignee
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.Issue
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Simultaneous cross-entry task starts on the same issue (e.g. an agent woken by a
 * channel `@`-mention calling `orknux_start_task` at the exact same moment as
 * "Start by AI" / `IssueTaskStarter.start`, or two concurrent `orknux_start_task`
 * calls) must start at most one task and cleanly deduplicate the second caller.
 * Issue #59 / #110.
 */
@SpringBootTest
class CrossEntryTaskDedupTest(
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val issues: IssueRepository,
    @Autowired val tasks: TaskRepository,
    @Autowired val taskApi: TaskAPI,
    @Autowired val tools: OrknuxTools,
    @Autowired val mapper: ObjectMapper,
) {

    private fun seedIssue(): Triple<Long, Agent, Issue> {
        val ws = workspaces.save(Workspace(name = "dedup-${System.nanoTime()}"))
        val wsId = requireNotNull(ws.id)
        val provider = providers.save(
            ModelProvider(
                workspaceId = wsId,
                name = "Stub",
                type = ProviderType.OPENAI,
                endpoint = "http://stub.invalid",
                secret = "sk-test",
            ),
        )
        val model = models.save(
            LlmModel(
                providerId = requireNotNull(provider.id),
                name = "Stub",
                modelId = "stub",
            ),
        )
        val agent = agents.save(
            Agent(
                workspaceId = wsId,
                name = "Worker-${System.nanoTime()}",
                type = AgentType.LLM,
                modelId = model.id,
            ),
        )
        val issue = issues.save(
            Issue(
                workspaceId = wsId,
                number = 1,
                title = "Fix duplicate task race",
                reporter = "alice",
                assignee = Assignee(kind = AssigneeKind.AGENT, id = agent.id.toString()),
            ),
        )
        return Triple(wsId, agent, issue)
    }

    private fun <T> asAdmin(block: () -> T): T {
        val ctx = SecurityContextHolder.createEmptyContext()
        ctx.authentication = UsernamePasswordAuthenticationToken(
            "alice",
            "n/a",
            listOf(SimpleGrantedAuthority("ROLE_ADMINS")),
        )
        SecurityContextHolder.setContext(ctx)
        return try {
            block()
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    @Test
    fun `simultaneous startIssueTask mutation and orknux_start_task start exactly one task`() {
        val (wsId, agent, issue) = seedIssue()
        val issueId = requireNotNull(issue.id)
        val scope = OrknuxScope(workspaceId = wsId, mayWrite = true, actor = "alice")
        val args = mapper.writeValueAsString(
            mapOf(
                "agent" to agent.name,
                "thinking" to "default",
                "issue" to issue.number.toString(),
                "title" to "Handle #${issue.number}",
                "prompt" to "Investigate and fix issue #${issue.number}",
            ),
        )

        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fromIssueButton = pool.submit(
                Callable {
                    asAdmin {
                        ready.countDown()
                        go.await(5, TimeUnit.SECONDS)
                        runCatching { taskApi.startIssueTask(issueId) }
                    }
                },
            )
            val fromMcpTool = pool.submit(
                Callable {
                    asAdmin {
                        ready.countDown()
                        go.await(5, TimeUnit.SECONDS)
                        tools.run(scope, "orknux_start_task", args)
                    }
                },
            )

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue()
            go.countDown()

            val buttonResult = fromIssueButton.get(20, TimeUnit.SECONDS)
            val mcpJson = mapper.readTree(fromMcpTool.get(20, TimeUnit.SECONDS))

            val created = tasks.findByIssueIdOrderByCreatedAtDescIdDesc(requireNotNull(issue.id))
            assertThat(created).describedAs("exactly one task started for the issue").hasSize(1)
            val soleId = requireNotNull(created.single().id)

            if (buttonResult.isSuccess) {
                assertThat(buttonResult.getOrThrow().id).isEqualTo(soleId)
                assertThat(mcpJson.path("alreadyRunning").asBoolean()).isTrue()
                assertThat(mcpJson.path("task").asLong()).isEqualTo(soleId)
            } else {
                assertThat(buttonResult.exceptionOrNull()).isInstanceOf(TaskNotRunnableException::class.java)
                assertThat(mcpJson.path("started").asLong()).isEqualTo(soleId)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `simultaneous orknux_start_task calls on the same issue start exactly one task`() {
        val (wsId, agent, issue) = seedIssue()
        val scope = OrknuxScope(workspaceId = wsId, mayWrite = true, actor = "alice")
        val args = mapper.writeValueAsString(
            mapOf(
                "agent" to agent.name,
                "thinking" to "default",
                "issue" to issue.number.toString(),
                "title" to "Handle #${issue.number}",
                "prompt" to "Investigate and fix issue #${issue.number}",
            ),
        )

        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = (1..2).map {
                pool.submit(
                    Callable {
                        asAdmin {
                            ready.countDown()
                            go.await(5, TimeUnit.SECONDS)
                            mapper.readTree(tools.run(scope, "orknux_start_task", args))
                        }
                    },
                )
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue()
            go.countDown()

            val results = futures.map { it.get(20, TimeUnit.SECONDS) }
            val created = tasks.findByIssueIdOrderByCreatedAtDescIdDesc(requireNotNull(issue.id))
            assertThat(created).describedAs("exactly one task started for the issue").hasSize(1)
            val soleId = requireNotNull(created.single().id)

            val started = results.filter { !it.path("started").isNull && it.path("started").asLong() == soleId }
            val deduped = results.filter { it.path("alreadyRunning").asBoolean() && it.path("task").asLong() == soleId }
            assertThat(started).hasSize(1)
            assertThat(deduped).hasSize(1)
        } finally {
            pool.shutdownNow()
        }
    }
}
