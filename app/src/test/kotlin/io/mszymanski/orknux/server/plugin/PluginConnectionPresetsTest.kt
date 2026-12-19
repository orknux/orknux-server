package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.MailSecurity
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.test.context.support.WithMockUser

/**
 * A plugin declaring a preset of a built-in kind of connection - Gmail's SMTP
 * and IMAP servers - rather than a kind of HTTP host of its own.
 *
 * Before, a Gmail plugin could only say in its README which host, port and
 * security to type into an Email (SMTP) connection. Now it declares them; Add
 * Connection offers "Gmail (send)", and what is saved is an ordinary SMTP
 * connection carrying the preset's id, with the preset's host however the form
 * was filled in. A preset that is not one - of a kind that takes none, holding a
 * credential, naming a field the kind has not got - is refused at load.
 *
 * Makes its own workspace; loads its own plugin.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class PluginConnectionPresetsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val upload: PluginUploadAPI,
    @Autowired val plugins: PluginRepository,
    @Autowired val declarations: PluginDeclarations,
    @Autowired val kinds: PluginConnectionTypes,
    @Autowired val workspaceConnections: WorkspaceConnectionRepository,
    @Autowired val workspaces: WorkspaceRepository,
) {

    private var workspaceId: Long = 0

    @BeforeEach
    fun reset() {
        workspaceConnections.deleteAll()
        plugins.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "mail")).id)
    }

    private val presets = """
        {
          name: 'gmail_smtp',
          label: 'Gmail (send)',
          description: 'Send as a Google account.',
          basedOn: 'SMTP',
          preset: { url: 'smtp.gmail.com', smtpPort: 587, smtpSecurity: 'STARTTLS' },
          guide: 'Make an **app password** first.',
        },
        {
          name: 'gmail_imap',
          label: 'Gmail (inbox)',
          basedOn: 'imap',
          preset: { url: 'imap.gmail.com', smtpPort: 993, smtpSecurity: 'tls', mailFolder: 'INBOX' },
        },
    """.trimIndent()

    private fun plugin(declared: String = presets, extra: String = "") = """
        export default class Gmail extends OrknuxPlugin {
          id() { return 'gmail'; }
          apiVersion() { return 1; }
          connectionTypes() {
            return [
              $declared
            ];
          }
          $extra
        }
    """.trimIndent()

    private fun load(text: String = plugin()) =
        upload.upload(MockMultipartFile("file", "gmail.js", "text/javascript", text.toByteArray()), null, null)

    private fun refusalOf(declared: String): String? = runCatching { load(plugin(declared)) }.exceptionOrNull()?.message

    /* ------------------------------------------------- what is declared ---- */

    @Test
    fun `a preset is read, kept, and offered apart from the plugin's kinds of host`() {
        load()

        val stored = plugins.findByKey("gmail")!!
        // Not a kind of HTTP host: nothing that offers those offers a preset.
        assertThat(declarations.readConnectionTypes(stored.declaredConnectionTypes, stored.key, stored.name)).isEmpty()
        assertThat(kinds.all()).isEmpty()
        assertThat(kinds.known("gmail/gmail_smtp")).isFalse()

        val held = kinds.presets()
        assertThat(held.map { it.id }).containsExactly("gmail/gmail_smtp", "gmail/gmail_imap")
        val smtp = held.first()
        assertThat(smtp.basedOn).isEqualTo(ConnectionType.SMTP)
        assertThat(smtp.url).isEqualTo("smtp.gmail.com")
        assertThat(smtp.smtpPort).isEqualTo(587)
        assertThat(smtp.smtpSecurity).isEqualTo(MailSecurity.STARTTLS)
        assertThat(smtp.guide).isEqualTo("Make an **app password** first.")
        // Spelt as the plugin liked, kept as the server spells it.
        assertThat(held.last().basedOn).isEqualTo(ConnectionType.IMAP)
        assertThat(held.last().smtpSecurity).isEqualTo(MailSecurity.TLS)
        assertThat(held.last().mailFolder).isEqualTo("INBOX")

        graphQlTester.document(
            "query { pluginConnectionPresets { id label basedOn url smtpPort smtpSecurity mailFolder pluginKey pluginName guide } pluginConnectionTypes { id } }",
        ).execute()
            .path("pluginConnectionPresets[*].id").entityList(String::class.java).containsExactly("gmail/gmail_smtp", "gmail/gmail_imap")
            .path("pluginConnectionPresets[0].label").entity(String::class.java).isEqualTo("Gmail (send)")
            .path("pluginConnectionPresets[0].basedOn").entity(String::class.java).isEqualTo("SMTP")
            .path("pluginConnectionPresets[0].smtpSecurity").entity(String::class.java).isEqualTo("STARTTLS")
            .path("pluginConnectionPresets[1].mailFolder").entity(String::class.java).isEqualTo("INBOX")
            .path("pluginConnectionPresets[1].pluginKey").entity(String::class.java).isEqualTo("gmail")
            .path("pluginConnectionTypes").entityList(Any::class.java).hasSize(0)

        graphQlTester.document("query { plugins { key connectionPresets { id basedOn } connectionTypes { id } } }").execute()
            .path("plugins[0].connectionPresets[*].id").entityList(String::class.java).containsExactly("gmail/gmail_smtp", "gmail/gmail_imap")
            .path("plugins[0].connectionTypes").entityList(Any::class.java).hasSize(0)
    }

    @Test
    fun `a plugin switched off offers no preset`() {
        load()
        val stored = plugins.findByKey("gmail")!!
        stored.enabled = false
        plugins.save(stored)

        assertThat(kinds.presets()).isEmpty()
    }

    /* ------------------------------------------------- what a connection made from one is */

    @Test
    fun `a connection made from a preset is an ordinary SMTP connection with the preset's server`() {
        load()

        val id = graphQlTester.document(
            """mutation { createWorkspaceConnection(input: {
                 workspaceId: $workspaceId, name: "Gmail", type: SMTP, preset: "gmail/gmail_smtp",
                 smtpUsername: "me@gmail.com", smtpFrom: "me@gmail.com", secret: "abcd efgh ijkl mnop"
               }) { id type preset url smtpPort smtpSecurity pluginType } }""",
        ).execute()
            .path("createWorkspaceConnection.type").entity(String::class.java).isEqualTo("SMTP")
            .path("createWorkspaceConnection.preset").entity(String::class.java).isEqualTo("gmail/gmail_smtp")
            // Filled in from the preset, the form having sent none of them.
            .path("createWorkspaceConnection.url").entity(String::class.java).isEqualTo("smtp.gmail.com")
            .path("createWorkspaceConnection.smtpPort").entity(Int::class.java).isEqualTo(587)
            .path("createWorkspaceConnection.smtpSecurity").entity(String::class.java).isEqualTo("STARTTLS")
            // A preset is not a plugin kind of host.
            .path("createWorkspaceConnection.pluginType").valueIsNull()
            .path("createWorkspaceConnection.id").entity(Long::class.java).get()

        val stored = workspaceConnections.findById(id).orElseThrow()
        assertThat(stored.type).isEqualTo(ConnectionType.SMTP)
        assertThat(stored.preset).isEqualTo("gmail/gmail_smtp")
        assertThat(stored.secret).isEqualTo("abcd efgh ijkl mnop")
        assertThat(stored.configured).isTrue()
    }

    @Test
    fun `the host is the preset's, and the port and security are where the form starts`() {
        load()

        graphQlTester.document(
            """mutation { createWorkspaceConnection(input: {
                 workspaceId: $workspaceId, name: "Gmail", type: SMTP, preset: "gmail/gmail_smtp",
                 url: "smtp.elsewhere.example", smtpPort: 465, smtpSecurity: TLS,
                 smtpFrom: "me@gmail.com"
               }) { url smtpPort smtpSecurity } }""",
        ).execute()
            // Choosing Gmail means Gmail's server, whatever else was typed.
            .path("createWorkspaceConnection.url").entity(String::class.java).isEqualTo("smtp.gmail.com")
            // A firewall that lets only 465 out is the deployment's to answer.
            .path("createWorkspaceConnection.smtpPort").entity(Int::class.java).isEqualTo(465)
            .path("createWorkspaceConnection.smtpSecurity").entity(String::class.java).isEqualTo("TLS")
    }

    @Test
    fun `a mailbox preset fills in its folder, which may be another`() {
        load()

        graphQlTester.document(
            """mutation { createWorkspaceConnection(input: {
                 workspaceId: $workspaceId, name: "Inbox", type: IMAP, preset: "gmail/gmail_imap",
                 smtpUsername: "me@gmail.com", secret: "pw"
               }) { url smtpPort smtpSecurity mailFolder preset } }""",
        ).execute()
            .path("createWorkspaceConnection.url").entity(String::class.java).isEqualTo("imap.gmail.com")
            .path("createWorkspaceConnection.smtpPort").entity(Int::class.java).isEqualTo(993)
            .path("createWorkspaceConnection.smtpSecurity").entity(String::class.java).isEqualTo("TLS")
            .path("createWorkspaceConnection.mailFolder").entity(String::class.java).isEqualTo("INBOX")
            .path("createWorkspaceConnection.preset").entity(String::class.java).isEqualTo("gmail/gmail_imap")

        graphQlTester.document(
            """mutation { createWorkspaceConnection(input: {
                 workspaceId: $workspaceId, name: "All mail", type: IMAP, preset: "gmail/gmail_imap",
                 smtpUsername: "me@gmail.com", secret: "pw", mailFolder: "[Gmail]/All Mail"
               }) { mailFolder } }""",
        ).execute().path("createWorkspaceConnection.mailFolder").entity(String::class.java).isEqualTo("[Gmail]/All Mail")
    }

    @Test
    fun `an edit keeps the preset's host until the preset is taken off`() {
        load()
        val id = graphQlTester.document(
            """mutation { createWorkspaceConnection(input: {
                 workspaceId: $workspaceId, name: "Gmail", type: SMTP, preset: "gmail/gmail_smtp", smtpFrom: "me@gmail.com"
               }) { id } }""",
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()

        graphQlTester.document(
            """mutation { updateWorkspaceConnection(id: $id, input: { url: "smtp.typo.example", smtpPort: 465 }) { url smtpPort preset } }""",
        ).execute()
            .path("updateWorkspaceConnection.url").entity(String::class.java).isEqualTo("smtp.gmail.com")
            .path("updateWorkspaceConnection.smtpPort").entity(Int::class.java).isEqualTo(465)
            .path("updateWorkspaceConnection.preset").entity(String::class.java).isEqualTo("gmail/gmail_smtp")

        // Taken off, it is a hand-typed SMTP connection, and the host is anybody's.
        graphQlTester.document(
            """mutation { updateWorkspaceConnection(id: $id, input: { preset: "", url: "smtp.relay.example" }) { url preset } }""",
        ).execute()
            .path("updateWorkspaceConnection.url").entity(String::class.java).isEqualTo("smtp.relay.example")
            .path("updateWorkspaceConnection.preset").valueIsNull()
    }

    @Test
    fun `a connection whose preset's plugin has gone goes on as an ordinary one`() {
        load()
        val id = graphQlTester.document(
            """mutation { createWorkspaceConnection(input: {
                 workspaceId: $workspaceId, name: "Gmail", type: SMTP, preset: "gmail/gmail_smtp", smtpFrom: "me@gmail.com"
               }) { id } }""",
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()
        plugins.deleteAll()

        graphQlTester.document(
            """mutation { updateWorkspaceConnection(id: $id, input: { description: "the team's account" }) { url preset description } }""",
        ).execute()
            .path("updateWorkspaceConnection.url").entity(String::class.java).isEqualTo("smtp.gmail.com")
            .path("updateWorkspaceConnection.preset").entity(String::class.java).isEqualTo("gmail/gmail_smtp")
    }

    /* ------------------------------------------------- what is refused ----- */

    @Test
    fun `a preset nothing declares, or of another kind, is refused in words`() {
        load()

        graphQlTester.document(
            """mutation { createWorkspaceConnection(input: {
                 workspaceId: $workspaceId, name: "Mystery", type: SMTP, preset: "nobody/knows", url: "smtp.example.com", smtpFrom: "a@example.com"
               }) { id } }""",
        ).execute().errors().satisfy { errors ->
            assertThat(errors.single().message).contains("nobody/knows")
            assertThat(errors.single().extensions["code"]).isEqualTo("ConnectionPresetInvalid")
        }

        graphQlTester.document(
            """mutation { createWorkspaceConnection(input: {
                 workspaceId: $workspaceId, name: "Crossed", type: IMAP, preset: "gmail/gmail_smtp", smtpUsername: "a", secret: "b"
               }) { id } }""",
        ).execute().errors().satisfy { errors ->
            assertThat(errors.single().message).isEqualTo("The preset gmail/gmail_smtp makes SMTP connections, and this one is IMAP")
        }
        assertThat(workspaceConnections.findAll()).isEmpty()
    }

    @Test
    fun `a preset of a kind that takes none is refused at load`() {
        assertThat(refusalOf("{ name: 'hook', label: 'Hook', basedOn: 'HTTP', preset: { url: 'https://x.example' } }"))
            .contains("the connection type hook is based on HTTP, and a preset can be based on SMTP or IMAP")
        assertThat(refusalOf("{ name: 'chat', label: 'Chat', basedOn: 'SLACK' }"))
            .contains("is based on SLACK")
        assertThat(refusalOf("{ name: 'fax', label: 'Fax', basedOn: 'FAX' }"))
            .contains("is based on FAX")
        assertThat(plugins.findByKey("gmail")).isNull()
    }

    @Test
    fun `a preset holding a credential, or a field its kind has not got, is refused at load`() {
        assertThat(refusalOf("{ name: 'g', label: 'G', basedOn: 'SMTP', preset: { url: 'smtp.gmail.com', secret: 'hunter2' } }"))
            .contains("the connection type g presets secret, and a preset may not hold a credential")
        assertThat(refusalOf("{ name: 'g', label: 'G', basedOn: 'SMTP', preset: { smtpUsername: 'me@gmail.com' } }"))
            .contains("presets smtpUsername, which is not a field of SMTP a preset may fill in; it may fill in url, smtpPort, smtpSecurity")
        // A folder is a mailbox's, not a sender's.
        assertThat(refusalOf("{ name: 'g', label: 'G', basedOn: 'SMTP', preset: { mailFolder: 'INBOX' } }"))
            .contains("presets mailFolder")
        assertThat(refusalOf("{ name: 'g', label: 'G', basedOn: 'SMTP', preset: { smtpSecurity: 'SSL' } }"))
            .contains("presets smtpSecurity to SSL, and it is one of NONE, STARTTLS, TLS")
        assertThat(refusalOf("{ name: 'g', label: 'G', basedOn: 'SMTP', preset: { smtpPort: 70000 } }"))
            .contains("presets smtpPort to 70000, which is not a port")
        assertThat(refusalOf("{ name: 'g', label: 'G', basedOn: 'SMTP', preset: { url: 'smtp gmail com' } }"))
            .contains("presets url to something that is not usable")
    }

    @Test
    fun `a preset is not a kind of HTTP host, and says so`() {
        assertThat(refusalOf("{ name: 'g', label: 'G', preset: { url: 'smtp.gmail.com' } }"))
            .contains("has a preset but no basedOn")
        assertThat(refusalOf("{ name: 'g', label: 'G', basedOn: 'SMTP', defaultUrl: 'https://x.example', fields: [{ name: 'a', label: 'A' }] }"))
            .contains("the connection type g is a preset of SMTP, which has no defaultUrl, fields")
        assertThat(refusalOf("{ name: 'g', label: 'G', basedOn: 'SMTP', preset: ['smtp.gmail.com'] }"))
            .contains("has a preset that is not an object")
    }

    @Test
    fun `a parameter names the built-in kind, not the preset`() {
        val refused = runCatching {
            load(
                plugin(
                    extra = """
                        parameters() {
                          return [new OrknuxParameter({ name: 'gmail', type: 'connection', connectionType: 'gmail_smtp' })];
                        }
                    """.trimIndent(),
                ),
            )
        }.exceptionOrNull()
        // Refused as a kind nothing declares, and the list it is told to choose from has no preset in it.
        assertThat(refused?.message).contains("the parameter gmail is a connection").contains("SLACK, SMTP, IMAP, REDDIT, HTTP, SMPP, TEAMS.")

        // SMTP is what it asks for, and a connection made from the preset is one.
        load(
            plugin(
                extra = """
                    parameters() {
                      return [new OrknuxParameter({ name: 'gmail', type: 'connection', connectionType: 'SMTP' })];
                    }
                """.trimIndent(),
            ),
        )
        assertThat(plugins.findByKey("gmail")).isNotNull()
    }
}
