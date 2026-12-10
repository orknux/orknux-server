package io.mszymanski.orknux.server.transfer

import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.nio.charset.StandardCharsets

/**
 * Models carried between workspaces as a file: the ones chosen, under their
 * providers, with no key - and read in without making a second copy of what is
 * already there.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ModelTransferTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val api: ModelTransferAPI,
) {

    @Test
    fun `the chosen models travel under their providers without a key, and read in once`() {
        val from = requireNotNull(workspaces.save(Workspace(name = "models from ${System.nanoTime()}")).id)
        val into = requireNotNull(workspaces.save(Workspace(name = "models into ${System.nanoTime()}")).id)
        val provider = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $from, name: "Lab", type: OPENAI, endpoint: "http://lab.invalid/v1", secret: "sk-secret"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        fun model(name: String, kind: String) = graphQlTester.document(
            """mutation { createModel(input: { providerId: $provider, name: "$name", modelId: "$name-id", kind: $kind }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
        val chat = model("Talker", "CHAT")
        val image = model("Drawer", "IMAGE")
        model("Left behind", "CHAT")

        val file = String(requireNotNull(api.export(from, "$chat,$image", null).body), StandardCharsets.UTF_8)
        assertThat(file).contains("orknux-models", "Talker", "Drawer", "http://lab.invalid/v1").doesNotContain("sk-secret", "Left behind")

        fun import() = graphQlTester.document("mutation(\$w: ID!, \$c: String!) { importModels(workspaceId: \$w, content: \$c) { providers needsKey models skipped } }")
            .variable("w", into).variable("c", file).execute()
        import()
            .path("importModels.providers").entityList(String::class.java).containsExactly("Lab")
            .path("importModels.needsKey").entityList(String::class.java).containsExactly("Lab")
            .path("importModels.models").entityList(String::class.java).containsExactly("Lab / Drawer", "Lab / Talker")
        val arrived = requireNotNull(providers.findByWorkspaceIdAndName(into, "Lab"))
        assertThat(arrived.secret).isNull()
        assertThat(models.findByProviderId(requireNotNull(arrived.id)).map { it.name to it.kind.name })
            .containsExactlyInAnyOrder("Talker" to "CHAT", "Drawer" to "IMAGE")

        // Read again: the provider here is used, and its models are left as they are.
        import()
            .path("importModels.providers").entityList(String::class.java).hasSize(0)
            .path("importModels.skipped").entityList(String::class.java).containsExactly("Lab / Drawer", "Lab / Talker")
        assertThat(providers.findByWorkspaceId(into, org.springframework.data.domain.Sort.unsorted())).hasSize(1)

        graphQlTester.document("""mutation { importModels(workspaceId: $into, content: "{\"format\":\"orknux-workspace\"}") { models } }""")
            .execute().errors().satisfy {
                assertThat(it.single().message).isEqualTo("That is not a models file.")
                assertThat(it.single().extensions["code"]).isEqualTo("ModelFileRefused")
            }
    }

    /** One provider from its row: every model it has, a provider with none still travels, and nobody else's comes along. */
    @Test
    fun `a provider exported from its row carries all its models, or none, and reads in elsewhere`() {
        val from = requireNotNull(workspaces.save(Workspace(name = "provider from ${System.nanoTime()}")).id)
        val into = requireNotNull(workspaces.save(Workspace(name = "provider into ${System.nanoTime()}")).id)
        fun provider(name: String) = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $from, name: "$name", type: OPENAI, endpoint: "http://$name.invalid/v1", secret: "sk-$name"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        val lab = provider("lab")
        val empty = provider("empty")
        val other = provider("other")
        fun model(on: Long, name: String) = graphQlTester.document(
            """mutation { createModel(input: { providerId: $on, name: "$name", modelId: "$name-id", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
        model(lab, "One")
        model(lab, "Two")
        model(other, "Elsewhere")

        val file = String(requireNotNull(api.export(from, null, "$lab").body), StandardCharsets.UTF_8)
        assertThat(file).contains("http://lab.invalid/v1", "\"One\"", "\"Two\"").doesNotContain("sk-lab", "Elsewhere", "empty.invalid")

        val bare = String(requireNotNull(api.export(from, null, "$empty").body), StandardCharsets.UTF_8)
        assertThat(bare).contains("http://empty.invalid/v1").doesNotContain("sk-empty")
        graphQlTester.document("mutation(\$w: ID!, \$c: String!) { importModels(workspaceId: \$w, content: \$c) { providers models } }")
            .variable("w", into).variable("c", bare).execute()
            .path("importModels.providers").entityList(String::class.java).containsExactly("empty")
            .path("importModels.models").entityList(String::class.java).hasSize(0)
        assertThat(providers.findByWorkspaceIdAndName(into, "empty")).isNotNull

        val stranger = requireNotNull(workspaces.save(Workspace(name = "stranger ${System.nanoTime()}")).id)
        val refused = runCatching { api.export(stranger, null, "$lab") }.exceptionOrNull()
        assertThat(refused).isInstanceOf(ModelFileRefusedException::class.java)
            .hasMessage("There are no such model providers in this workspace to export.")
    }

    /** Asked for, the keys go in sealed with a password: unreadable in the file, opened by the right password and by nothing else. */
    @Test
    fun `a provider exported with its key carries it sealed, and the right password brings it in`() {
        val stamp = System.nanoTime()
        val from = requireNotNull(workspaces.save(Workspace(name = "keys from $stamp")).id)
        val lab = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $from, name: "Keyed", type: OPENAI, endpoint: "http://keyed.invalid/v1", secret: "sk-very-secret"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { createModel(input: { providerId: $lab, name: "Talker", modelId: "t", kind: CHAT }) { id } }""").execute()

        val file = String(
            requireNotNull(api.exportWithKeys(from, ModelTransferAPI.ExportAsked(null, listOf("$lab"), "open sesame")).body),
            StandardCharsets.UTF_8,
        )
        assertThat(file).contains("\"credentials\"", SealedCredentials.ALGORITHM, "Talker").doesNotContain("sk-very-secret")
        assertThat(runCatching { api.exportWithKeys(from, ModelTransferAPI.ExportAsked(null, listOf("$lab"), "")) }.exceptionOrNull())
            .isInstanceOf(ModelFileRefusedException::class.java)

        fun import(into: Long, password: String?) = graphQlTester
            .document("mutation(\$w: ID!, \$c: String!, \$p: String) { importModels(workspaceId: \$w, content: \$c, password: \$p) { providers needsKey keyed keysLeftSealed } }")
            .variable("w", into).variable("c", file).variable("p", password).execute()

        // A wrong password refuses the file whole: nothing is made.
        val wrong = requireNotNull(workspaces.save(Workspace(name = "keys wrong $stamp")).id)
        import(wrong, "nope").errors().satisfy { assertThat(it.single().message).contains("That password does not open") }
        assertThat(providers.findByWorkspaceIdAndName(wrong, "Keyed")).isNull()

        // No password: it reads in as a file without keys did, and says the keys stayed sealed.
        val bare = requireNotNull(workspaces.save(Workspace(name = "keys bare $stamp")).id)
        import(bare, null)
            .path("importModels.needsKey").entityList(String::class.java).containsExactly("Keyed")
            .path("importModels.keysLeftSealed").entity(Boolean::class.java).isEqualTo(true)
        assertThat(providers.findByWorkspaceIdAndName(bare, "Keyed")?.secret).isNull()

        // The right one: the provider arrives with its key, and needs nothing.
        val into = requireNotNull(workspaces.save(Workspace(name = "keys into $stamp")).id)
        import(into, "open sesame")
            .path("importModels.keyed").entityList(String::class.java).containsExactly("Keyed")
            .path("importModels.needsKey").entityList(String::class.java).hasSize(0)
            .path("importModels.keysLeftSealed").entity(Boolean::class.java).isEqualTo(false)
        assertThat(providers.findByWorkspaceIdAndName(into, "Keyed")?.secret).isEqualTo("sk-very-secret")
    }

    /** Published as a template and offered on the Models page only; used, it reads in as its file would. */
    @Test
    fun `models published as a template are offered to the Models page and read in when used`() {
        val stamp = System.nanoTime()
        val from = requireNotNull(workspaces.save(Workspace(name = "tpl models from $stamp")).id)
        val into = requireNotNull(workspaces.save(Workspace(name = "tpl models into $stamp")).id)
        val provider = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $from, name: "Lab", type: OPENAI, endpoint: "http://lab.invalid/v1", secret: "sk-secret"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        val chat = graphQlTester.document(
            """mutation { createModel(input: { providerId: $provider, name: "Talker", modelId: "talker-id", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()

        val name = "Lab models $stamp"
        val template = graphQlTester.document(
            """mutation { publishModelTemplate(workspaceId: $from, modelIds: [$chat], name: "$name") { id ofModels models componentCount } }""",
        ).execute()
        template.path("publishModelTemplate.ofModels").entity(Boolean::class.java).isEqualTo(true)
            .path("publishModelTemplate.models").entityList(String::class.java).containsExactly("Talker (Lab)")
        val id = template.path("publishModelTemplate.id").entity(Long::class.java).get()

        graphQlTester.document("""query { modelTemplates { name } }""").execute()
            .path("modelTemplates[*].name").entityList(String::class.java).contains(name)
        // Not a component: no page of components offers it.
        graphQlTester.document("""query { componentTemplates(holding: AGENT) { name } }""").execute()
            .path("componentTemplates[*].name").entityList(String::class.java).doesNotContain(name)

        graphQlTester.document("""mutation { useModelTemplate(workspaceId: $into, id: $id) { providers needsKey models } }""").execute()
            .path("useModelTemplate.needsKey").entityList(String::class.java).containsExactly("Lab")
            .path("useModelTemplate.models").entityList(String::class.java).containsExactly("Lab / Talker")
        val arrived = requireNotNull(providers.findByWorkspaceIdAndName(into, "Lab"))
        assertThat(arrived.secret).isNull()
    }
}
