package io.mszymanski.orknux.server.personal

import io.mszymanski.orknux.connector.connection.AuthType
import io.mszymanski.orknux.connector.connection.McpClient
import io.mszymanski.orknux.connector.connection.McpListing
import io.mszymanski.orknux.connector.connection.McpServer
import io.mszymanski.orknux.connector.security.SecretConverter
import io.mszymanski.orknux.server.attachment.InstallationSetting
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.attachment.InstallationSettingsAPI
import io.mszymanski.orknux.server.attachment.InstallationSettingsView
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.net.URI
import java.time.OffsetDateTime

/*
 * Orknux Personal: MCP servers a person adds for themselves.
 *
 * A workspace's MCP servers carry one credential, the workspace's. Many of the
 * servers people want - their mail, their calendar, their own GitHub - are
 * theirs alone, and a workspace credential for them would be everybody's. So a
 * person adds a server with their own credential, and only their own
 * conversations - their Orknux chats and their Slack direct messages with the
 * bot - use it, in whichever workspace they are talking in.
 *
 * What they may add is an administrator's to say: the servers on the approved
 * list, by name, each with an address and an auth kind fixed by the list - and
 * any address at all only where Admin Settings allow it. A server the list no
 * longer holds goes with it; one added by address while that was allowed is
 * kept but not used once it is not.
 */

/** A server an administrator approves for people to add with their own credential. */
@Entity
@Table(name = "mcp_server_approved")
class ApprovedMcpServer(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false, length = 120)
    var name: String = "",

    @Column(nullable = false, length = 2000)
    var address: String = "",

    @Column(length = 1000)
    var description: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "auth_type", nullable = false, length = 20)
    var authType: AuthType = AuthType.NONE,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "created_by", nullable = false, length = 255)
    val createdBy: String = "",
)

interface ApprovedMcpServerRepository : JpaRepository<ApprovedMcpServer, Long> {
    fun findAllByOrderByNameAsc(): List<ApprovedMcpServer>
    fun findByNameIgnoreCase(name: String): ApprovedMcpServer?
}

/** A server a person added for their own conversations. */
@Entity
@Table(name = "personal_mcp_server")
class PersonalMcpServer(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "user_id", nullable = false, length = 255)
    val userId: String = "",

    /** The approved server it is, or null for one added by address. */
    @Column(name = "approved_id")
    val approvedId: Long? = null,

    @Column(nullable = false, length = 120)
    var name: String = "",

    @Column(nullable = false, length = 2000)
    var address: String = "",

    @Enumerated(EnumType.STRING)
    @Column(name = "auth_type", nullable = false, length = 20)
    var authType: AuthType = AuthType.NONE,

    /** The person's own credential for it, encrypted as every credential is. */
    @Convert(converter = SecretConverter::class)
    @Column(columnDefinition = "TEXT")
    var secret: String? = null,

    @Column(nullable = false)
    var enabled: Boolean = true,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),
)

interface PersonalMcpServerRepository : JpaRepository<PersonalMcpServer, Long> {
    fun findByUserIdOrderByNameAsc(userId: String): List<PersonalMcpServer>
    fun findByUserIdAndNameIgnoreCase(userId: String, name: String): PersonalMcpServer?
}

/** Who may add what, and what a person's own conversation is handed. */
@Service
class PersonalMcpServers(
    private val approved: ApprovedMcpServerRepository,
    private val personal: PersonalMcpServerRepository,
    private val settings: InstallationSettingRepository,
    private val client: McpClient,
) {

    /** Whether people may add a server by any address, beside the approved ones. Off by default. */
    fun anyAllowed(): Boolean = settings.findByIdOrNull(ANY_SERVER)?.value?.trim()?.toBooleanStrictOrNull() ?: false

    @Transactional
    fun setAnyAllowed(allowed: Boolean, by: String) {
        val held = settings.findByIdOrNull(ANY_SERVER) ?: InstallationSetting(name = ANY_SERVER)
        held.value = allowed.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    /** Whether [server] may be used now: on, and approved or added while any address is allowed and still is. */
    fun usable(server: PersonalMcpServer): Boolean = server.enabled && (server.approvedId != null || anyAllowed())

    /**
     * The servers [person]'s own conversation in [workspaceId] is handed, as
     * MCP servers the client can call - never saved, and named `my-<name>`, so
     * their tools (`my-github__search`) can never be mistaken for a workspace
     * server's of the same name.
     */
    fun serversFor(person: String, workspaceId: Long): List<McpServer> =
        personal.findByUserIdOrderByNameAsc(person).filter(::usable).map { transient(it, workspaceId) }

    /** What [server] answers when asked for its tools, with the person's credential. */
    fun check(server: PersonalMcpServer, workspaceId: Long = 0): McpListing = client.tools(transient(server, workspaceId))

    private fun transient(server: PersonalMcpServer, workspaceId: Long) = McpServer(
        workspaceId = workspaceId,
        name = PREFIX + server.name,
        address = server.address,
        authType = server.authType,
        secret = server.secret,
    )

    companion object {
        const val ANY_SERVER = "personal.mcp.any"
        const val PREFIX = "my-"

        /** A name a tool can be prefixed with: letters, digits, spaces, `-` and `_`, up to 60. */
        val NAME = Regex("[A-Za-z0-9][A-Za-z0-9 _-]{0,59}")

        fun validAddress(address: String): Boolean =
            runCatching { URI(address) }.getOrNull()?.let { (it.scheme == "https" || it.scheme == "http") && !it.host.isNullOrBlank() } == true
    }
}

data class ApprovedMcpServerView(val id: Long, val name: String, val address: String, val description: String?, val authType: AuthType)

data class PersonalMcpServerView(
    val id: Long,
    val name: String,
    val address: String,
    val authType: AuthType,
    val approvedId: Long?,
    val enabled: Boolean,
    /** Whether a credential is held; the credential itself is only ever revealed by asking. */
    val secretSet: Boolean,
    /** Whether it is used now: on, and approved or added while any address is allowed. */
    val usable: Boolean,
)

data class PersonalMcpCheckView(val reachable: Boolean, val detail: String, val toolCount: Int?)

class ApprovedMcpServerInput(
    val name: String = "",
    val address: String = "",
    val description: String? = null,
    val authType: AuthType = AuthType.NONE,
)

class PersonalMcpServerInput(
    /** An approved server, whose address and auth kind it takes; or leave it out and give them. */
    val approvedId: Long? = null,
    val name: String? = null,
    val address: String? = null,
    val authType: AuthType? = null,
    /** The credential; left out on an update, the one held is kept. */
    val secret: String? = null,
    val clearSecret: Boolean? = null,
    val enabled: Boolean? = null,
)

/** The approved list, an administrator's; people's own servers, each person's; and the setting between them. */
@Controller
class PersonalMcpServerAPI(
    private val approved: ApprovedMcpServerRepository,
    private val personal: PersonalMcpServerRepository,
    private val servers: PersonalMcpServers,
    private val installation: InstallationSettingsAPI,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
) {

    /** The approved servers: an administrator edits them, and anybody signed in reads them to choose one. */
    @QueryMapping
    fun approvedMcpServers(): List<ApprovedMcpServerView> {
        access.requireSignedIn()
        return approved.findAllByOrderByNameAsc().map(::view)
    }

    @MutationMapping
    @Transactional
    fun createApprovedMcpServer(@Argument input: ApprovedMcpServerInput): ApprovedMcpServerView {
        access.requireAdmin()
        val name = checkedName(input.name)
        approved.findByNameIgnoreCase(name)?.let { throw PersonalMcpServerRefusedException("An approved MCP server is already called $name") }
        val made = approved.save(ApprovedMcpServer(name = name, address = checkedAddress(input.address), description = input.description?.trim()?.ifEmpty { null }?.take(1000), authType = mcpAuthOf(input.authType), createdBy = me()))
        audit.record(null, WorkspaceAuditCategory.INTEGRATION, "MCP server $name approved for people's own use")
        return view(made)
    }

    @MutationMapping
    @Transactional
    fun updateApprovedMcpServer(@Argument id: Long, @Argument input: ApprovedMcpServerInput): ApprovedMcpServerView {
        access.requireAdmin()
        val held = approved.findByIdOrNull(id) ?: throw PersonalMcpServerRefusedException("There is no approved MCP server $id")
        val name = checkedName(input.name)
        approved.findByNameIgnoreCase(name)?.takeIf { it.id != id }?.let { throw PersonalMcpServerRefusedException("An approved MCP server is already called $name") }
        held.name = name
        held.address = checkedAddress(input.address)
        held.description = input.description?.trim()?.ifEmpty { null }?.take(1000)
        held.authType = mcpAuthOf(input.authType)
        // What people added from it follows: an approved server's address and auth kind are the list's to say.
        personal.findAll().filter { it.approvedId == id }.forEach { one ->
            one.address = held.address
            one.authType = held.authType
            personal.save(one)
        }
        audit.record(null, WorkspaceAuditCategory.INTEGRATION, "Approved MCP server $name changed")
        return view(approved.save(held))
    }

    /** Takes it off the list, and with it every person's server added from it. */
    @MutationMapping
    @Transactional
    fun deleteApprovedMcpServer(@Argument id: Long): Boolean {
        access.requireAdmin()
        val held = approved.findByIdOrNull(id) ?: return false
        personal.deleteAll(personal.findAll().filter { it.approvedId == id })
        approved.delete(held)
        audit.record(null, WorkspaceAuditCategory.INTEGRATION, "MCP server ${held.name} no longer approved for people's own use")
        return true
    }

    @SchemaMapping(typeName = "InstallationSettings", field = "personalMcpAnyServer")
    fun personalMcpAnyServer(source: InstallationSettingsView): Boolean = servers.anyAllowed()

    @MutationMapping
    fun setPersonalMcpAnyServer(@Argument allowed: Boolean): InstallationSettingsView {
        access.requireAdmin()
        servers.setAnyAllowed(allowed, me())
        audit.record(
            null,
            WorkspaceAuditCategory.INTEGRATION,
            if (allowed) "People may add any MCP server for their own use" else "People may add only approved MCP servers for their own use",
        )
        return installation.installationSettings()
    }

    /** Whether the signed-in person may add a server by address, beside the approved ones. */
    @QueryMapping
    fun personalMcpAnyServerAllowed(): Boolean {
        access.requireSignedIn()
        return servers.anyAllowed()
    }

    @QueryMapping
    fun myMcpServers(): List<PersonalMcpServerView> {
        access.requireSignedIn()
        return personal.findByUserIdOrderByNameAsc(me()).map(::view)
    }

    @MutationMapping
    @Transactional
    fun addMyMcpServer(@Argument input: PersonalMcpServerInput): PersonalMcpServerView {
        access.requireSignedIn()
        val from = input.approvedId?.let { approved.findByIdOrNull(it) ?: throw PersonalMcpServerRefusedException("There is no approved MCP server $it") }
        if (from == null && !servers.anyAllowed()) {
            throw PersonalMcpServerRefusedException("Only the approved MCP servers can be added here; an administrator decides which those are")
        }
        val name = checkedName(input.name?.takeIf { it.isNotBlank() } ?: from?.name.orEmpty())
        personal.findByUserIdAndNameIgnoreCase(me(), name)?.let { throw PersonalMcpServerRefusedException("You already have an MCP server called $name") }
        val made = personal.save(
            PersonalMcpServer(
                userId = me(),
                approvedId = from?.id,
                name = name,
                address = from?.address ?: checkedAddress(input.address.orEmpty()),
                authType = from?.authType ?: mcpAuthOf(input.authType ?: AuthType.NONE),
                secret = input.secret?.takeIf { it.isNotEmpty() },
                enabled = input.enabled ?: true,
            ),
        )
        audit.record(null, WorkspaceAuditCategory.INTEGRATION, "MCP server $name added for ${me()}'s own use")
        return view(made)
    }

    @MutationMapping
    @Transactional
    fun updateMyMcpServer(@Argument id: Long, @Argument input: PersonalMcpServerInput): PersonalMcpServerView {
        access.requireSignedIn()
        val held = mine(id)
        input.name?.takeIf { it.isNotBlank() }?.let { asked ->
            val name = checkedName(asked)
            personal.findByUserIdAndNameIgnoreCase(me(), name)?.takeIf { it.id != id }?.let { throw PersonalMcpServerRefusedException("You already have an MCP server called $name") }
            held.name = name
        }
        // An approved server's address and auth kind are the list's; one added by address is its own.
        if (held.approvedId == null) {
            input.address?.let { held.address = checkedAddress(it) }
            input.authType?.let { held.authType = mcpAuthOf(it) }
        }
        when {
            !input.secret.isNullOrEmpty() -> held.secret = input.secret
            input.clearSecret == true -> held.secret = null
        }
        input.enabled?.let { held.enabled = it }
        audit.record(null, WorkspaceAuditCategory.INTEGRATION, "MCP server ${held.name} changed for ${me()}'s own use")
        return view(personal.save(held))
    }

    @MutationMapping
    @Transactional
    fun removeMyMcpServer(@Argument id: Long): Boolean {
        access.requireSignedIn()
        val held = personal.findByIdOrNull(id)?.takeIf { it.userId == me() } ?: return false
        personal.delete(held)
        audit.record(null, WorkspaceAuditCategory.INTEGRATION, "MCP server ${held.name} removed from ${me()}'s own use")
        return true
    }

    /** The credential held for one of the caller's own servers, to show it in its field. Audited. */
    @MutationMapping
    fun revealMyMcpServerSecret(@Argument id: Long): String? {
        access.requireSignedIn()
        val held = mine(id)
        audit.record(null, WorkspaceAuditCategory.INTEGRATION, "MCP server ${held.name}: ${me()}'s credential revealed")
        return held.secret
    }

    @MutationMapping
    fun checkMyMcpServer(@Argument id: Long): PersonalMcpCheckView {
        access.requireSignedIn()
        return when (val listed = servers.check(mine(id))) {
            is McpListing.Tools -> PersonalMcpCheckView(true, "Reached it: ${listed.tools.size} tools.", listed.tools.size)
            is McpListing.Failed -> PersonalMcpCheckView(false, listed.reason, null)
        }
    }

    private fun mine(id: Long): PersonalMcpServer =
        personal.findByIdOrNull(id)?.takeIf { it.userId == me() } ?: throw PersonalMcpServerRefusedException("You have no MCP server $id")

    private fun me(): String = SecurityContextHolder.getContext().authentication?.name ?: throw io.mszymanski.orknux.server.security.SignInRequiredException()

    private fun checkedName(asked: String): String {
        val name = asked.trim()
        if (!PersonalMcpServers.NAME.matches(name)) {
            throw PersonalMcpServerRefusedException("\"$name\" is not a name an MCP server can have here: letters, digits, spaces, - and _, up to 60")
        }
        return name
    }

    private fun checkedAddress(asked: String): String {
        val address = asked.trim()
        if (!PersonalMcpServers.validAddress(address)) throw PersonalMcpServerRefusedException("\"$address\" is not an MCP server's address: it is an http or https URL")
        return address
    }

    private fun view(server: ApprovedMcpServer) =
        ApprovedMcpServerView(requireNotNull(server.id), server.name, server.address, server.description, server.authType)

    private fun view(server: PersonalMcpServer) = PersonalMcpServerView(
        id = requireNotNull(server.id),
        name = server.name,
        address = server.address,
        authType = server.authType,
        approvedId = server.approvedId,
        enabled = server.enabled,
        secretSet = !server.secret.isNullOrEmpty(),
        usable = servers.usable(server),
    )
}

/** Why a personal MCP server, or an approved one, could not be saved - in words a screen shows as they are. */
/** A GitHub App mints a token for a connection (#79); an MCP server is sent the one it is given, so the choice is refused in words. */
private fun mcpAuthOf(given: AuthType): AuthType {
    if (given == AuthType.GITHUB_APP) throw PersonalMcpServerRefusedException("An MCP server signs in with an API key, a bearer token or Basic, not as a GitHub App")
    return given
}

class PersonalMcpServerRefusedException(val why: String) : RuntimeException(why), Refusal {
    override val arguments get() = mapOf("why" to why)
}
