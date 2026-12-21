package io.mszymanski.orknux.connector.connection

import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.ElementCollection
import jakarta.persistence.Embeddable
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.OrderColumn
import jakarta.persistence.Table
import io.mszymanski.orknux.connector.security.SECRET_COLUMN_LENGTH
import io.mszymanski.orknux.connector.security.SecretCipher
import io.mszymanski.orknux.connector.security.SecretConverter
import java.time.OffsetDateTime

/**
 * Where Slack's Web API lives.
 *
 * A constant rather than something the form asks for: there is one Slack, it has
 * one API base, and a person setting up a connection has no useful other answer.
 * It is only ever used by [ConnectionProbe], which calls `auth.test` under it -
 * [OutgoingMessages] posts through the Slack SDK, which carries its own endpoint
 * and never reads a connection's URL at all.
 */
const val SLACK_API_URL = "https://slack.com/api"

/**
 * What a Reddit connection's address reads: Reddit's OAuth API. A constant for
 * the reason [SLACK_API_URL] is one - there is one Reddit. Where the calls
 * actually go is the installation's `orknux.reddit.*` ([RedditApi]), so an
 * operator who puts a gateway in front of Reddit changes it once, not on every
 * connection.
 */
const val REDDIT_API_URL = "https://oauth.reddit.com"

/** A Teams bot's row holds the Bot Framework's address; where a reply goes is the address each message names. */
const val TEAMS_API_URL = "https://api.botframework.com"

/** The methods an agent's call through a connection may use, in the order they are listed and stored. */
val AGENT_HTTP_METHODS: List<String> = listOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")

/** What a connection allows until somebody says otherwise: reading. */
const val DEFAULT_AGENT_HTTP_METHODS = "GET,HEAD"

/** [given] as stored: upper-cased, known, once each, in [AGENT_HTTP_METHODS]' order; null where one is not a method. */
fun agentHttpMethodsOf(given: Collection<String>): String? {
    val asked = given.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
    if (asked.any { it !in AGENT_HTTP_METHODS }) return null
    return AGENT_HTTP_METHODS.filter { it in asked }.joinToString(",")
}

/** The stored methods as a list. */
fun agentHttpMethodList(stored: String): List<String> = stored.split(',').map { it.trim() }.filter { it.isNotEmpty() }

/** The external services a connection can point at. */
enum class ConnectionType {
    /**
     * Slack: a bot token to call the API with, and optionally an app-level
     * token to open a websocket with.
     *
     * One type rather than two, because there was only ever one thing. The
     * app-level token is not a different kind of connection, it is the extra
     * credential that makes orknux listen as well as send - which is exactly
     * what [SlackListener] has always decided by looking at the token rather
     * than at the type.
     */
    SLACK,

    /**
     * A mail server to send through. The only type that is not an HTTP endpoint,
     * so [WorkspaceConnection.url] holds a host name rather than a URL and the
     * settings beside it - port, user, from-address, how the session is secured -
     * are the ones a mail server actually asks for.
     */
    SMTP,

    /**
     * A mailbox to read: an IMAP server, logged into as one person, read and
     * never written. The other half of [SMTP] - a host name in
     * [WorkspaceConnection.url] rather than a URL, and the same port, user and
     * security columns, because those describe a mail server whichever way the
     * mail goes - plus the folder it reads, [WorkspaceConnection.mailFolder].
     *
     * Generic IMAP rather than one provider's API: Gmail, Outlook.com, Fastmail
     * and every company mail server answer it, with an app password where the
     * provider asks for one, and nobody has to register an OAuth client to read
     * their own inbox. What an agent does with it is [IncomingMail]'s.
     */
    IMAP,

    /**
     * Reddit's API, read as an app: a client id, in [WorkspaceConnection.clientId],
     * and its secret, in [WorkspaceConnection.secret] like every credential -
     * an app somebody made at reddit.com/prefs/apps. It was what a Reddit feed
     * source read with until feeds stopped reading Reddit; it stays a kind of
     * connection, with its Test, because a plugin's preset may ask for one and
     * a workspace may hold one. What is asked of it is [RedditApi]'s.
     */
    REDDIT,

    /**
     * An HTTP endpoint this installation sends requests to.
     *
     * The generic outbound target, and the type every connection that is not
     * Slack or a mail server already was: the connector opens the URL, sends the
     * request with whatever [AuthType] and headers the connection carries, and
     * reads the response back. Nothing here asks what the far end calls itself.
     *
     * It was called WEBHOOK, which named the wrong end of the wire. A webhook is
     * something *this* installation exposes and somebody else calls - which is
     * what a webhook trigger still means, and now means on its own. Whether the
     * endpoint on the other side of an outgoing request is a webhook, an API or
     * a form handler is the receiver's business and was never visible from here.
     */
    HTTP,

    /**
     * An SMS gateway or a carrier's SMSC, spoken to over SMPP: agents granted
     * it send text messages with sms_send. Its url is a host name, its port
     * and system id are the smtp* fields - they describe a server whichever
     * protocol it speaks - its password the secret, and smtpFrom the sender a
     * phone shows: a number, or a name of up to eleven letters.
     */
    SMPP,

    /**
     * A Microsoft Teams bot: an Azure Bot - or a custom engine agent, which is
     * one underneath - that Teams delivers messages to at
     * `/api/teams/{connection}/messages`, and that answers back. Its app id is
     * [WorkspaceConnection.clientId], its client secret [WorkspaceConnection.secret]
     * like every credential, and its directory [WorkspaceConnection.tenantId],
     * since a bot is single-tenant and its tokens come from its own tenant.
     *
     * The listening half is the server's and not a plugin's, as Slack's is: a
     * message is proven to be from Microsoft by a signed token checked against
     * Microsoft's published keys, and a reply needs a token of its own, both of
     * which want a network a plugin does not have. What arrives is [TeamsActivities]'s,
     * what goes back [TeamsReplies]'.
     */
    TEAMS,
}

/**
 * How the connection to a mail server is secured.
 *
 * Two ways, because mail has two: a session that starts in the clear and is
 * upgraded once the server offers it, and one that is encrypted from the first
 * byte. Which one applies is decided by the port the server listens on, not by
 * anything that can be negotiated, so it has to be configured.
 *
 * [NONE] is here for a relay inside a network that does not offer TLS at all -
 * refusing to speak to one would leave those deployments unable to send - and
 * is not what a new connection starts as.
 */
enum class MailSecurity {
    NONE,

    /** Port 587: plain to begin with, encrypted before the credentials are sent. */
    STARTTLS,

    /** Port 465: TLS before anything else, the way HTTPS is. */
    TLS,
}

/** What the workspace screen reports about a connection. */
enum class ConnectionStatus {
    /** No credentials stored, so there is nothing to check. */
    NOT_CONFIGURED,

    /** Configured, but no probe has reached the other end yet. */
    NOT_CHECKED,
    CONNECTED,
    FAILED,
}

/** How a request to the service is authenticated. */
enum class AuthType {
    NONE,
    API_KEY,
    BEARER_TOKEN,
    BASIC,

    /**
     * A GitHub App, acting as itself on the repositories it is installed on.
     * Issue #79.
     *
     * The credential is not a token but what makes one: the App's id in
     * [WorkspaceConnection.clientId], the installation's id in
     * [WorkspaceConnection.installationId], and the App's private key (PEM) in
     * [WorkspaceConnection.secret] like every credential - encrypted, or read
     * from a workspace secret. Each request is sent with an installation access
     * token minted from those by [GithubAppTokens], which lives an hour and
     * reaches only what the installation was given; nothing a static header
     * could hold, which is why this is an auth type and not a PAT pasted into
     * [BEARER_TOKEN].
     */
    GITHUB_APP,
}

/**
 * A value a plugin's kind of connection asks for beyond the address and the
 * credential - GitHub's default organization. Plain text, shown on the form and
 * handed to the plugin with the connection; a secret belongs in the credential.
 */
@Embeddable
class ConnectionField(
    @Column(name = "name", nullable = false, length = 64)
    var name: String = "",

    @Column(name = "value", nullable = false, length = 1000)
    var value: String = "",
)

/**
 * An extra HTTP header sent with every request.
 *
 * Its value is typed, or read from one of the workspace's variables at the
 * moment a request is sent - [variableId], with [value] left empty - so a
 * tenant key or a second token need not sit in this column, which is neither
 * encrypted nor hidden from whoever opens the form. By id, as every reference
 * to a variable is, so renaming or moving the variable does not break it.
 * A connection's headers and an MCP server's alike.
 */
@Embeddable
class HttpHeader(
    @Column(name = "name", nullable = false)
    var name: String = "",

    @Column(name = "value", nullable = false, length = 1000)
    var value: String = "",

    @Column(name = "variable_id")
    var variableId: Long? = null,
)

/**
 * An admin-level default connection. New workspaces are provisioned with a copy
 * of every default; the credentials are always the workspace's own.
 */
@Entity
@Table(name = "connection")
class Connection(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false)
    var name: String,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    var type: ConnectionType,

    @Column(nullable = false, length = 1000)
    var url: String,

    /** What it is for, in a sentence; carried to the copies like the name. */
    @Column(length = 500)
    var description: String? = null,
)

/**
 * A connection as one workspace holds it, with that workspace's credentials.
 *
 * [workspaceId] names a workspace in orknux-server; there is no foreign key to enforce it
 * and no cascade to clean it up, so a deleted workspace is forgotten only when the
 * server tells the connector about it.
 */
@Entity
@Table(name = "workspace_connection")
class WorkspaceConnection(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false)
    val workspaceId: Long,

    /** The admin default this was provisioned from; null when workspace-owned. */
    @Column(name = "connection_id")
    var connectionId: Long? = null,

    @Column(nullable = false)
    var name: String,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    var type: ConnectionType,

    @Column(nullable = false, length = 1000)
    var url: String,

    /**
     * What this connection is for, in a sentence: "production Jira, the
     * support project". Shown under its name in the list and on hover, and
     * told to an agent beside its name, because two connections to the same
     * system are told apart by what they are for. Follows the admin default
     * on an inherited copy, like the name.
     */
    @Column(length = 500)
    var description: String? = null,

    /** Used instead of [url] when the workspace points at its own endpoint. */
    @Column(name = "url_override", length = 1000)
    var urlOverride: String? = null,

    /**
     * Whether a new agent starts with this connection granted. A default and
     * nothing more: the agent's own list is what is read, so unticking it there
     * holds, and turning this on grants nothing to the agents already made.
     */
    @Column(name = "grant_new_agents", nullable = false)
    var grantNewAgents: Boolean = false,

    /**
     * Whether an agent granted this connection may call it through the HTTP
     * tools, at a path of its own choosing, with this connection's credential
     * added on the server. Off unless somebody ticks it: a grant otherwise lets
     * an agent use the connection only through the plugin tools written for
     * its kind, and a path of the agent's choosing is a wider promise - any
     * endpoint under the address, with this credential.
     */
    @Column(name = "agent_http_paths", nullable = false)
    var agentHttpPaths: Boolean = false,

    /**
     * Which HTTP methods such a call may use, comma-separated in the order of
     * [AGENT_HTTP_METHODS]. Reading only unless somebody says otherwise: an
     * agent allowed to look at an API is not thereby allowed to change it.
     * Read only while [agentHttpPaths] is on.
     */
    @Column(name = "agent_http_methods", nullable = false, length = 64)
    var agentHttpMethods: String = DEFAULT_AGENT_HTTP_METHODS,

    /**
     * Which plugin-declared kind of host this is, where it is one. Issue #363.
     *
     * The plugin key and its declared name, joined - `prometheus/server` - so
     * two plugins declaring the same name cannot collide. Set only on an
     * [ConnectionType.HTTP] connection: the wire shape is the generic one, a
     * URL with an auth kind and a secret, and this is the label over it that
     * lets a plugin's picker offer only its own hosts, and a list say
     * "Prometheus" rather than "HTTP". Null for every core type and for a
     * plain HTTP endpoint nobody has typed.
     */
    @Column(name = "plugin_type", length = 120)
    var pluginType: String? = null,

    /**
     * Which plugin's preset this connection was made from, where it was made
     * from one - `gmail/gmail_smtp`, the plugin key and the declared name
     * joined, as [pluginType] is.
     *
     * The other way round from [pluginType]: that is a label over the generic
     * HTTP wire, and this sits on a built-in kind - an [ConnectionType.SMTP]
     * connection to Gmail is an SMTP connection in every respect, sent through,
     * tested and copied as one, and the preset only says which provider's
     * settings it started from, so a list can say "Gmail (send)". Null for a
     * connection somebody typed in by hand.
     */
    @Column(name = "preset", length = 120)
    var preset: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "auth_type", nullable = false, length = 16)
    var authType: AuthType = AuthType.NONE,

    /**
     * The bot token, the API credential or the mail password, depending on the
     * type. Encrypted in the database; see [SecretCipher].
     *
     * Null when this field reads [secretVariableId]'s value instead. The two are
     * exclusive, in the entity and in a CHECK constraint.
     */
    @Convert(converter = SecretConverter::class)
    @Column(length = SECRET_COLUMN_LENGTH)
    var secret: String? = null,

    /**
     * The workspace variable [secret] reads its value from, if it reads one.
     *
     * Beside the field it answers for, rather than one switch for the connection
     * - which is the whole of #244. A Slack connection holds two credentials and
     * "this connection uses a workspace secret" cannot mean one of them without
     * meaning the other, so each has a reference column of its own.
     *
     * By id, and not a foreign key: `workspace_variable` is the application's
     * table and this is the module's. See [io.mszymanski.orknux.connector.security.SecretReferences].
     */
    @Column(name = "secret_variable_id")
    var secretVariableId: Long? = null,

    /**
     * A second credential, for services that need one to open a listening
     * socket: Slack's Socket Mode wants an app-level token (`xapp-...`) as well
     * as the bot token that [secret] holds.
     *
     * Optional. A Slack connection without one sends and never listens, which is
     * a whole integration on its own; with one, [SlackListener] opens a socket.
     */
    @Convert(converter = SecretConverter::class)
    @Column(name = "app_token", length = SECRET_COLUMN_LENGTH)
    var appToken: String? = null,

    /** The workspace variable [appToken] reads its value from; its own choice. */
    @Column(name = "app_token_variable_id")
    var appTokenVariableId: Long? = null,

    /**
     * A third credential, for the one Slack call a bot cannot make: search.
     * `search.messages` answers only for a user token (`xoxp-...`, with
     * `search:read`), so a workspace that wants search stores one here and
     * everything else keeps using the bot token in [secret].
     */
    @Convert(converter = SecretConverter::class)
    @Column(name = "user_token", length = SECRET_COLUMN_LENGTH)
    var userToken: String? = null,

    /** The workspace variable [userToken] reads its value from; its own choice. */
    @Column(name = "user_token_variable_id")
    var userTokenVariableId: Long? = null,

    /**
     * The certificate this connection shows when the far end asks the client
     * who it is - mutual TLS, as a Kafka cluster with TLS client authentication
     * asks. PEM, the client's certificate first and any intermediates after.
     *
     * Public, so kept as typed and shown on the form: it is [clientKey] that
     * proves the certificate is this connection's.
     */
    @Column(name = "client_certificate", columnDefinition = "TEXT")
    var clientCertificate: String? = null,

    /**
     * The workspace variable [clientCertificate] is read from, if it is read
     * from one: renewing a certificate used by several connections is then one
     * edit. Its own choice, as every credential's is.
     */
    @Column(name = "client_certificate_variable_id")
    var clientCertificateVariableId: Long? = null,

    /**
     * The private key of [clientCertificate], PEM. A credential like [secret]:
     * encrypted, and a copy of its own or a workspace variable, never both.
     * Unbounded, because a 4096-bit key in its envelope is longer than
     * [SECRET_COLUMN_LENGTH].
     */
    @Convert(converter = SecretConverter::class)
    @Column(name = "client_key", columnDefinition = "TEXT")
    var clientKey: String? = null,

    /** The workspace variable [clientKey] reads its value from; its own choice. */
    @Column(name = "client_key_variable_id")
    var clientKeyVariableId: Long? = null,

    /** The passphrase [clientKey] is protected with, where it is; a credential like the key. */
    @Convert(converter = SecretConverter::class)
    @Column(name = "client_key_password", length = SECRET_COLUMN_LENGTH)
    var clientKeyPassword: String? = null,

    /** The workspace variable [clientKeyPassword] reads its value from; its own choice. */
    @Column(name = "client_key_password_variable_id")
    var clientKeyPasswordVariableId: Long? = null,

    /**
     * Which port the mail server listens on. Null uses the one that goes with
     * [smtpSecurity], since a workspace that picked STARTTLS almost never means
     * anything other than 587.
     */
    @Column(name = "smtp_port")
    var smtpPort: Int? = null,

    /**
     * Who to log in as. Null sends without authenticating, which is what an
     * internal relay that trusts the network expects; the password is [secret],
     * so a mail credential is encrypted by the same converter as every other.
     */
    @Column(name = "smtp_username", length = 320)
    var smtpUsername: String? = null,

    /**
     * The address the mail is from.
     *
     * Stored rather than taken from [smtpUsername], because the two differ
     * whenever a service account sends as a team - and a provider that refuses a
     * From it has not authorised refuses it on the address, not on the login.
     */
    @Column(name = "smtp_from", length = 320)
    var smtpFrom: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "smtp_security", nullable = false, length = 16)
    var smtpSecurity: MailSecurity = MailSecurity.STARTTLS,

    /**
     * The folder an [ConnectionType.IMAP] connection reads, where it is not
     * `INBOX`. Null reads the inbox, which is what nearly everybody means; a
     * name here is the server's own spelling - `[Gmail]/All Mail`, `Archive`.
     */
    @Column(name = "mail_folder", length = 255)
    var mailFolder: String? = null,

    /**
     * The OAuth client id of a [ConnectionType.REDDIT] connection's app. Not a
     * secret - Reddit shows it on the app's page under its name - so a plain
     * column; the app's secret is [secret].
     */
    @Column(name = "client_id", length = 200)
    var clientId: String? = null,

    /**
     * The directory a [ConnectionType.TEAMS] bot belongs to, as Azure shows it:
     * its tokens are asked of this tenant. Not a secret.
     */
    @Column(name = "tenant_id", length = 64)
    var tenantId: String? = null,

    /**
     * Which installation of a [AuthType.GITHUB_APP] connection's App it acts
     * as: the number at the end of the installation's settings address. Not a
     * secret. Null on any other kind.
     */
    @Column(name = "installation_id", length = 32)
    var installationId: String? = null,

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(
        name = "workspace_connection_header",
        joinColumns = [JoinColumn(name = "workspace_connection_id")],
    )
    @OrderColumn(name = "position")
    var headers: MutableList<HttpHeader> = mutableListOf(),

    /**
     * The values its plugin's kind declares fields for, by the field's name.
     * Only on a connection of a plugin's kind; what the plugin no longer
     * declares is kept and ignored, so reloading an older version loses nothing.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(
        name = "workspace_connection_field",
        joinColumns = [JoinColumn(name = "workspace_connection_id")],
    )
    @OrderColumn(name = "position")
    var pluginFields: MutableList<ConnectionField> = mutableListOf(),

    /** What the last probe found; null until one has run against this configuration. */
    @Enumerated(EnumType.STRING)
    @Column(name = "last_check_status", length = 16)
    var lastCheckStatus: CheckOutcome? = null,

    @Column(name = "last_check_message", length = 500)
    var lastCheckMessage: String? = null,

    @Column(name = "last_checked_at")
    var lastCheckedAt: OffsetDateTime? = null,
) {

    /** Inherited connections take their name, type and URL from the default. */
    val inherited: Boolean get() = connectionId != null

    val effectiveUrl: String get() = urlOverride?.takeIf { it.isNotBlank() } ?: url

    /**
     * Whether there is a credential to authenticate with - a copy of its own,
     * or a variable to read one from.
     *
     * Named apart from the view's `secretSet`, which is the narrower question a
     * screen asks: that one is "does this connection hold a copy", and is false
     * for one reading a variable. Two things called the same and meaning
     * different halves of this is exactly the trap worth not setting.
     *
     * A reference counts without the variable being read. What this decides is
     * whether the connection is worth checking, and one pointed at a variable
     * is: if the variable has gone or is still empty, the check is where that
     * gets said, in words about the variable. Reporting "Not configured" instead
     * would describe a connection nobody had finished setting up, which is not
     * what happened.
     */
    val credentialSet: Boolean get() = secretVariableId != null || !secret.isNullOrBlank()

    /** Whether anything has been configured to authenticate with. */
    val configured: Boolean
        get() = when (type) {
            /*
             * The bot token alone. [appToken] is what makes the connection
             * listen, not what makes it work, so a Slack connection that only
             * ever posts is configured and must not be reported otherwise.
             */
            ConnectionType.SLACK -> credentialSet

            /*
             * A mail server needs somewhere to send from before it needs a
             * password: a relay on an internal network authenticates nobody, and
             * calling that "not configured" would leave it unchecked forever. A
             * user name without a password is the half-filled form it looks like.
             */
            ConnectionType.SMTP -> !smtpFrom.isNullOrBlank() && (smtpUsername.isNullOrBlank() || credentialSet)

            /*
             * A mailbox is somebody's, so there is always somebody to log in
             * as: a user name and a password, or there is nothing to read.
             */
            ConnectionType.IMAP -> url.isNotBlank() && !smtpUsername.isNullOrBlank() && credentialSet
            ConnectionType.SMPP -> url.isNotBlank() && !smtpUsername.isNullOrBlank() && credentialSet && !smtpFrom.isNullOrBlank()

            // An app is its id and its secret; either alone asks Reddit for nothing.
            ConnectionType.REDDIT -> !clientId.isNullOrBlank() && credentialSet

            // A bot is its app id, its directory and its secret: a token is asked for with all three.
            ConnectionType.TEAMS -> !clientId.isNullOrBlank() && !tenantId.isNullOrBlank() && credentialSet

            // An App needs all three: its id, the installation, and the key a token is minted with.
            else -> if (authType == AuthType.GITHUB_APP) {
                !clientId.isNullOrBlank() && !installationId.isNullOrBlank() && credentialSet
            } else {
                authType == AuthType.NONE || credentialSet
            }
        }

    /**
     * What the workspace screen reports. A connection is only [ConnectionStatus.CONNECTED]
     * once a probe has reached the other end with this configuration.
     */
    val status: ConnectionStatus
        get() = when {
            !configured -> ConnectionStatus.NOT_CONFIGURED
            lastCheckStatus == CheckOutcome.CONNECTED -> ConnectionStatus.CONNECTED
            lastCheckStatus == CheckOutcome.FAILED -> ConnectionStatus.FAILED
            else -> ConnectionStatus.NOT_CHECKED
        }

    /** Called whenever the configuration changes, since the old result no longer describes it. */
    fun forgetLastCheck() {
        lastCheckStatus = null
        lastCheckMessage = null
        lastCheckedAt = null
    }
}

/** An MCP server a workspace's agents may connect to. */
@Entity
@Table(name = "mcp_server")
class McpServer(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false)
    val workspaceId: Long,

    @Column(nullable = false)
    var name: String,

    @Column(nullable = false, length = 1000)
    var address: String,

    /**
     * What this server is for, in a sentence: "the team's Confluence, read
     * only". Shown under its name on the list, and told to an agent beside the
     * server whose tools it holds - a tool named `wiki__search` says little
     * about which wiki, or when to reach for it.
     */
    @Column(length = 500)
    var description: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "auth_type", nullable = false, length = 16)
    var authType: AuthType = AuthType.NONE,

    /**
     * Encrypted in the database; see [SecretCipher]. Null when this field reads
     * [secretVariableId]'s value instead - the two are exclusive.
     */
    @Convert(converter = SecretConverter::class)
    @Column(length = SECRET_COLUMN_LENGTH)
    var secret: String? = null,

    /** The workspace variable [secret] reads its value from, if it reads one. */
    @Column(name = "secret_variable_id")
    var secretVariableId: Long? = null,

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "mcp_server_header", joinColumns = [JoinColumn(name = "mcp_server_id")])
    @OrderColumn(name = "position")
    var headers: MutableList<HttpHeader> = mutableListOf(),

    /**
     * What the last check found, kept so the list can show reachability without
     * anybody pressing Check. Null until the first check, which reads as "not
     * checked yet" rather than as a failure. Issue #329.
     */
    @Column(name = "last_checked_at")
    var lastCheckedAt: java.time.OffsetDateTime? = null,

    /** Whether that check reached the server. Null before the first one. */
    @Column(name = "reachable")
    var reachable: Boolean? = null,

    /** The one sentence that check came back with, the same the button shows. */
    @Column(name = "check_detail", length = 1000)
    var checkDetail: String? = null,

    /** How many tools it offered, on a check that got that far. */
    @Column(name = "tool_count")
    var toolCount: Int? = null,

)
