package io.mszymanski.orknux.server.usage

import io.mszymanski.orknux.connector.model.LlmModel
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.ProviderType
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId

/**
 * Admin > Reports > Models: the usage ledger by the model each call went to,
 * narrowed by a regular expression over the model's name and its model id.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ModelUsageReportTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val ledger: PersonUsageRepository,
) {

    private val stamp = System.nanoTime()
    private var workspaceId: Long = 0
    private var first: Long = 0
    private var second: Long = 0
    private var writer: Long = 0
    private var openAiId: Long = 0
    private var reader: Long = 0
    private val today: LocalDate = LocalDate.now()

    @BeforeEach
    fun make() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "model-usage-$stamp")).id)
        first = recorder.open(workspaceId, "test", "model-usage-a-$stamp")
        second = recorder.open(workspaceId, "test", "model-usage-b-$stamp")
        val openAi = requireNotNull(
            providers.save(ModelProvider(workspaceId = workspaceId, name = "Main $stamp", type = ProviderType.OPENAI, endpoint = "https://api.openai.invalid")).id,
        )
        openAiId = openAi
        val anthropic = requireNotNull(
            providers.save(ModelProvider(workspaceId = workspaceId, name = "Other $stamp", type = ProviderType.ANTHROPIC, endpoint = "https://api.anthropic.invalid")).id,
        )
        writer = requireNotNull(models.save(LlmModel(providerId = openAi, name = "Alpha Writer $stamp", modelId = "gpt-4o-$stamp")).id)
        reader = requireNotNull(models.save(LlmModel(providerId = anthropic, name = "Beta Reader $stamp", modelId = "claude-x-$stamp")).id)

        // The writer: three priced calls, two people, two sessions.
        booked(writer, first, PromptSource.ORKNUX, "alice", 1_000, 200, 100, "0.5")
        booked(writer, first, PromptSource.ORKNUX, "alice", 2_000, 0, 200, "1.25")
        booked(writer, second, PromptSource.SLACK, "U123", 500, 0, 50, "0.25")
        // The reader: one call nobody prompted, on no price.
        booked(reader, second, PromptSource.NONE, "", 300, 0, 30, null)
    }

    private fun booked(model: Long, session: Long, source: PromptSource, who: String, input: Long, cached: Long, output: Long, cost: String?) =
        ledger.save(
            PersonUsage(
                at = today.atTime(12, 0).atZone(ZoneId.systemDefault()).toOffsetDateTime(),
                workspaceId = workspaceId,
                sessionId = session,
                modelId = model,
                source = source,
                connectionId = null,
                personKey = who,
                personName = null,
                inputTokens = input,
                cachedInputTokens = cached,
                outputTokens = output,
                cost = cost?.let(::BigDecimal) ?: BigDecimal.ZERO,
                unpriced = cost == null,
            ),
        )

    private fun report(pattern: String? = null, order: String? = null, ascending: Boolean? = null) = graphQlTester.document(
        """query(${'$'}filter: UsageReportFilter, ${'$'}order: String, ${'$'}ascending: Boolean) {
             modelUsageReport(filter: ${'$'}filter, order: ${'$'}order, ascending: ${'$'}ascending) {
               inputTokens cachedInputTokens outputTokens cost partlyUnpriced calls sessions people total
               rows {
                 id name modelId providerId providerWorkspaceId providerName providerType workspaceId workspaceName calls
                 inputTokens cachedInputTokens outputTokens cost partlyUnpriced sessions people lastUsedAt
               }
             } }""",
    )
        .variable("filter", buildMap { put("workspaceId", workspaceId); pattern?.let { put("modelPattern", it) } })
        .variable("order", order)
        .variable("ascending", ascending)
        .execute()

    @Test
    fun `one row per model, with its provider, workspace, calls, tokens, cost, sessions and people`() {
        val read = report()
        read.path("modelUsageReport.total").entity(Int::class.java).isEqualTo(2)
        read.path("modelUsageReport.calls").entity(Int::class.java).isEqualTo(4)
        read.path("modelUsageReport.sessions").entity(Int::class.java).isEqualTo(2)
        read.path("modelUsageReport.people").entity(Int::class.java).isEqualTo(2)
        read.path("modelUsageReport.inputTokens").entity(Double::class.java).isEqualTo(3_800.0)
        read.path("modelUsageReport.cost").entity(String::class.java).isEqualTo("2")
        read.path("modelUsageReport.partlyUnpriced").entity(Boolean::class.java).isEqualTo(true)
        // Tokens, biggest first, where no heading was pressed.
        read.path("modelUsageReport.rows[*].name").entityList(String::class.java)
            .containsExactly("Alpha Writer $stamp", "Beta Reader $stamp")

        read.path("modelUsageReport.rows[0].id").entity(String::class.java).isEqualTo(writer.toString())
        read.path("modelUsageReport.rows[0].modelId").entity(String::class.java).isEqualTo("gpt-4o-$stamp")
        read.path("modelUsageReport.rows[0].providerId").entity(String::class.java).isEqualTo(openAiId.toString())
        read.path("modelUsageReport.rows[0].providerWorkspaceId").entity(String::class.java).isEqualTo(workspaceId.toString())
        read.path("modelUsageReport.rows[0].providerName").entity(String::class.java).isEqualTo("Main $stamp")
        read.path("modelUsageReport.rows[0].providerType").entity(String::class.java).isEqualTo("OPENAI")
        read.path("modelUsageReport.rows[0].workspaceName").entity(String::class.java).isEqualTo("model-usage-$stamp")
        read.path("modelUsageReport.rows[0].calls").entity(Int::class.java).isEqualTo(3)
        read.path("modelUsageReport.rows[0].inputTokens").entity(Double::class.java).isEqualTo(3_500.0)
        read.path("modelUsageReport.rows[0].cachedInputTokens").entity(Double::class.java).isEqualTo(200.0)
        read.path("modelUsageReport.rows[0].outputTokens").entity(Double::class.java).isEqualTo(350.0)
        read.path("modelUsageReport.rows[0].cost").entity(String::class.java).isEqualTo("2")
        read.path("modelUsageReport.rows[0].partlyUnpriced").entity(Boolean::class.java).isEqualTo(false)
        read.path("modelUsageReport.rows[0].sessions").entity(Int::class.java).isEqualTo(2)
        read.path("modelUsageReport.rows[0].people").entity(Int::class.java).isEqualTo(2)

        read.path("modelUsageReport.rows[1].providerType").entity(String::class.java).isEqualTo("ANTHROPIC")
        read.path("modelUsageReport.rows[1].cost").valueIsNull()
        read.path("modelUsageReport.rows[1].partlyUnpriced").entity(Boolean::class.java).isEqualTo(true)
        // A call nobody prompted is nobody's: no people.
        read.path("modelUsageReport.rows[1].people").entity(Int::class.java).isEqualTo(0)
    }

    @Test
    fun `the rows are put in a column's order`() {
        report(order = "MODEL", ascending = false).path("modelUsageReport.rows[*].name").entityList(String::class.java)
            .containsExactly("Beta Reader $stamp", "Alpha Writer $stamp")
        report(order = "PROVIDER").path("modelUsageReport.rows[*].providerName").entityList(String::class.java)
            .containsExactly("Main $stamp", "Other $stamp")
        report(order = "CALLS", ascending = true).path("modelUsageReport.rows[*].calls").entityList(Int::class.java)
            .containsExactly(1, 3)
    }

    @Test
    fun `the pattern is found in the name, ignoring case, and the totals follow it`() {
        val read = report(pattern = "^ALPHA writer")
        read.path("modelUsageReport.rows[*].name").entityList(String::class.java).containsExactly("Alpha Writer $stamp")
        read.path("modelUsageReport.total").entity(Int::class.java).isEqualTo(1)
        read.path("modelUsageReport.calls").entity(Int::class.java).isEqualTo(3)
        read.path("modelUsageReport.partlyUnpriced").entity(Boolean::class.java).isEqualTo(false)
    }

    @Test
    fun `the pattern is found in the model id`() {
        report(pattern = "claude-x-\\d+$").path("modelUsageReport.rows[*].modelId").entityList(String::class.java)
            .containsExactly("claude-x-$stamp")
        report(pattern = "gpt|claude").path("modelUsageReport.total").entity(Int::class.java).isEqualTo(2)
        report(pattern = "no-model-is-called-this-$stamp").path("modelUsageReport.total").entity(Int::class.java).isEqualTo(0)
    }

    /** The chart over the table reads the same filter, so it follows the pattern too. */
    @Test
    fun `the series follows the pattern`() {
        graphQlTester.document(
            """query(${'$'}filter: UsageReportFilter) { usageSeries(filter: ${'$'}filter) { inputTokens calls } }""",
        )
            .variable("filter", mapOf("workspaceId" to workspaceId, "from" to today.toString(), "to" to today.toString(), "modelPattern" to "beta"))
            .execute()
            .path("usageSeries[0].inputTokens").entity(Double::class.java).isEqualTo(300.0)
            .path("usageSeries[0].calls").entity(Int::class.java).isEqualTo(1)
    }

    @Test
    fun `a pattern that is not a regular expression is refused in words`() {
        report(pattern = "gpt-(4o").errors().expect {
            it.extensions["code"] == "ModelPatternInvalid" &&
                it.message.orEmpty().startsWith("The model filter is not a regular expression") &&
                (it.extensions["arguments"] as Map<*, *>)["pattern"] == "gpt-(4o"
        }.verify()
        report(pattern = "x".repeat(501)).errors().expect { it.extensions["code"] == "ModelPatternInvalid" }.verify()
    }

    /** The eleven characters that never finish, against a model named for them: stopped by the clock, and said so. */
    @Test
    fun `a pattern that would never finish is stopped`() {
        val slow = models.save(LlmModel(providerId = models.findById(writer).get().providerId, name = "a".repeat(40), modelId = "slow-$stamp"))
        try {
            val started = System.nanoTime()
            report(pattern = "(a|a?){60}b").errors().expect { it.extensions["code"] == "ModelPatternTooSlow" }.verify()
            assertThat((System.nanoTime() - started) / 1_000_000_000).isLessThan(10)
        } finally {
            // Every model in the installation is matched, so this one is not left for another test's pattern.
            models.delete(slow)
        }
    }

    @Test
    @WithMockUser(username = "bob", roles = ["USERS"])
    fun `nobody but an administrator reads it`() {
        report().errors().expect { it.extensions["code"] == "AdminRequired" }.verify()
    }
}
