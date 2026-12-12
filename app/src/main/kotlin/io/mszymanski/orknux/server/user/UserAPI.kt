package io.mszymanski.orknux.server.user

import io.mszymanski.orknux.server.security.RoleRepository
import org.springframework.security.crypto.password.PasswordEncoder
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * The people this installation knows.
 *
 * Administrators only, like the roles beside it: the list is who exists and
 * what they may do, and that is not something to hand to everybody who can
 * sign in.
 *
 * Only INTERNAL users can be made, or renamed. An external user is the identity
 * provider's to define — recorded here at sign-in, their name read-only after,
 * because an edit here would hold exactly until they next arrive and then
 * silently lose to what the provider says. Roles are the exception: those given
 * here are added to what the provider gives, and no sign-in touches them.
 */
@Controller
class UserAPI(
    private val users: AppUserRepository,
    private val roles: RoleRepository,
    private val tokens: AppUserTokenRepository,
    private val internal: InternalAuthentication,
    private val encoder: PasswordEncoder,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    /**
     * Where sessions are, so a changed password can end the ones it was
     * changed against. Issue #588.
     */
    private val sessions: org.springframework.session.jdbc.JdbcIndexedSessionRepository,
    /** Whether a workspace a token is to be held to is one there is. */
    private val workspaceRows: io.mszymanski.orknux.server.workspace.WorkspaceRepository,
) {

    @QueryMapping
    fun users(@Argument search: String?): List<UserView> {
        access.requireAdmin()
        val found = if (search.isNullOrBlank()) {
            users.findAll().sortedBy { it.displayName.lowercase() }
        } else {
            users.search(search.trim())
        }
        return found.map(::describe)
    }

    @QueryMapping
    fun user(@Argument id: Long): UserView? {
        access.requireAdmin()
        return users.findByIdOrNull(id)?.let(::describe)
    }

    @MutationMapping
    @Transactional
    fun createUser(@Argument input: UserInput): UserView {
        access.requireAdmin()
        val username = input.username?.trim().orEmpty()
        if (username.isEmpty()) throw UserNameInvalidException()
        users.findByUsername(username)?.let { throw UserNameTakenException(username) }

        val made = users.save(
            AppUser(
                username = username,
                displayName = input.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: username,
                type = UserType.INTERNAL,
                roles = assigned(input.roleIds),
                lastModifiedBy = editor(),
            ),
        )
        return describe(made)
    }

    @MutationMapping
    @Transactional
    fun updateUser(@Argument id: Long, @Argument input: UserInput): UserView {
        access.requireAdmin()
        val held = users.findByIdOrNull(id) ?: throw UserNotFoundException(id)
        val named = input.displayName?.trim()?.takeIf { it.isNotEmpty() }
        /*
         * An external user's name is the provider's, and the next sign-in would
         * overwrite it. Their roles here are not: they are given on top of what
         * the directory's groups give, sign-in never touches them, and
         * [io.mszymanski.orknux.server.security.WorkspaceAccess.heldRoles] counts
         * both - so a role is the one thing an administrator may add for them.
         */
        if (!held.editable && named != null && named != held.displayName) {
            throw UserExternallyManagedException(held.username)
        }

        if (held.editable) named?.let { held.displayName = it }
        val before = held.roles.map { it.name }.toSet()
        input.roleIds?.let { held.roles = assigned(it) }
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = editor()
        val saved = users.save(held)
        val after = held.roles.map { it.name }.toSet()
        if (!held.editable && before != after) {
            val added = (after - before).sorted()
            val taken = (before - after).sorted()
            val said = listOfNotNull(
                added.takeIf { it.isNotEmpty() }?.let { "given ${it.joinToString(", ")}" },
                taken.takeIf { it.isNotEmpty() }?.let { "no longer given ${it.joinToString(", ")}" },
            ).joinToString("; ")
            audit.record(null, WorkspaceAuditCategory.WORKSPACE, "User ${held.username} $said on top of their directory groups")
        }
        return describe(saved)
    }

    /**
     * An administrator giving somebody a password.
     *
     * Only for an internal user: an external one signs in through the provider,
     * and a password here would be a second one to forget. The old password is
     * not asked for - an administrator setting one is the answer to somebody
     * having lost theirs, and asking for what they lost would defeat it.
     */
    @MutationMapping
    @Transactional
    fun setUserPassword(@Argument id: Long, @Argument password: String): UserView {
        access.requireAdmin()
        val held = users.findByIdOrNull(id) ?: throw UserNotFoundException(id)
        if (held.type != UserType.INTERNAL) throw PasswordNotSettableException(held.username)
        if (password.length < SHORTEST_PASSWORD) throw PasswordTooShortException(SHORTEST_PASSWORD)

        held.passwordHash = encoder.encode(password)
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = editor()
        val saved = users.save(held)
        // An administrator resets a password because the old one may be known;
        // that is worth nothing while whoever knows it stays signed in. #588.
        endSessions(held.username, keep = null)
        return describe(saved)
    }

    /**
     * Ends [username]'s sessions, all but [keep]: the one the person changing
     * their own password is sitting in. A password reset by mail already did
     * this; a password changed on the screen did not. Issue #588.
     */
    private fun endSessions(username: String, keep: String?) {
        sessions.findByPrincipalName(username).keys.filter { it != keep }.forEach(sessions::deleteById)
    }

    /**
     * Somebody changing their own.
     *
     * The current one is asked for, because a session left open on a shared
     * screen should not be enough to lock its owner out of their own account.
     */
    @MutationMapping
    @Transactional
    fun changeMyPassword(@Argument currentPassword: String, @Argument newPassword: String): Boolean {
        val held = users.findByUsername(editor()) ?: throw UserNotFoundException(-1)
        if (held.type != UserType.INTERNAL) throw PasswordNotSettableException(held.username)
        if (newPassword.length < SHORTEST_PASSWORD) throw PasswordTooShortException(SHORTEST_PASSWORD)

        val hash = held.passwordHash
        if (hash == null || !encoder.matches(currentPassword, hash)) throw PasswordWrongException()

        held.passwordHash = encoder.encode(newPassword)
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = editor()
        users.save(held)
        val current = (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
            as? org.springframework.web.context.request.ServletRequestAttributes)?.request?.getSession(false)?.id
        endSessions(held.username, keep = current)
        return true
    }

    /**
     * An address, set by whoever it belongs to or by an administrator.
     *
     * One mutation for both, the way [createUserToken] beside it already does
     * it: an absent id means yourself, and a present one is somebody else and
     * needs the administrator role. Two mutations would be the same two rules
     * written twice, and the second one is where they would drift apart.
     *
     * Allowed for an external user, unlike everything else on this controller.
     * The rest of what the provider says about somebody is refused here because
     * the next sign-in would overwrite it - this is the one field that survives
     * it, which is the whole point of [AppUser.emailChosen].
     *
     * An empty address clears it and hands the field back to the provider,
     * rather than pinning an empty string that sign-in would then refuse to
     * fill.
     */
    @MutationMapping
    @Transactional
    fun setUserEmail(@Argument id: Long?, @Argument email: String?): UserView {
        val held = mineOr(id)

        val wanted = email?.trim().orEmpty()
        if (wanted.isEmpty()) {
            held.email = null
            held.emailChosen = false
        } else {
            if (wanted.length > LONGEST_EMAIL || !EMAIL.matches(wanted)) throw EmailInvalidException(wanted)
            held.email = wanted
            held.emailChosen = true
        }
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = editor()
        return describe(users.save(held))
    }

    /**
     * Whether the news that rings somebody's bell is posted to them as well.
     *
     * Theirs to decide, which is why it is here beside the address rather than in
     * an administrator's screen: what the tracker tells somebody is not something
     * to be arranged for them. An administrator can still set it - the same rule
     * as the address, and for the same reason, since somebody who has left is
     * still receiving mail until somebody can turn it off.
     *
     * Allowed for an external user too. Nothing about it comes from the identity
     * provider, so there is nothing here for the next sign-in to overwrite.
     */
    @MutationMapping
    @Transactional
    fun setUserEmailNotifications(@Argument id: Long?, @Argument enabled: Boolean): UserView {
        val held = mineOr(id)
        held.emailNotifications = enabled
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = editor()
        return describe(users.save(held))
    }

    /**
     * Whether a chat prints what an answer cost beside how long it took.
     *
     * Mine only, and deliberately without the `id` the two above take. Those set
     * an address and where mail goes, which an administrator has a reason to
     * reach: somebody who has left is still receiving it until they can. This
     * settles what is drawn on one person's own screen, on a chat nobody else can
     * open, and nothing about it needs arranging on their behalf. The narrower
     * door is the honest one - an argument nobody should pass is better not
     * offered.
     *
     * Allowed for an external user for the same reason the two above are: the
     * column is this installation's record of a preference, and no sign-in has
     * anything to overwrite it with.
     */
    @MutationMapping
    @Transactional
    fun setChatCostShown(@Argument shown: Boolean): UserView {
        val held = users.findByUsername(editor()) ?: throw UserNotFoundException(-1)
        held.chatCostShown = shown
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = editor()
        return describe(users.save(held))
    }

    /** Whether their own chats draw their avatar beside what they said; theirs alone, as the cost line is. */
    @MutationMapping
    @Transactional
    fun setChatAvatarShown(@Argument shown: Boolean): UserView {
        val held = users.findByUsername(editor()) ?: throw UserNotFoundException(-1)
        held.chatAvatarShown = shown
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = editor()
        return describe(users.save(held))
    }

    /** Whether their own chats show how fast the model is writing; theirs alone, as the cost line is. */
    @MutationMapping
    @Transactional
    fun setChatSpeedShown(@Argument shown: Boolean): UserView {
        val held = users.findByUsername(editor()) ?: throw UserNotFoundException(-1)
        held.chatSpeedShown = shown
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = editor()
        return describe(users.save(held))
    }

    /** How many group chats their Chat sidebar lists before "Show all"; theirs alone, as the cost line is. */
    @MutationMapping
    @Transactional
    fun setGroupChatsShown(@Argument count: Int): UserView {
        if (count !in io.mszymanski.orknux.server.groupchat.GROUP_CHATS_SHOWN_RANGE) throw io.mszymanski.orknux.server.groupchat.GroupChatsShownInvalidException(io.mszymanski.orknux.server.groupchat.GROUP_CHATS_SHOWN_RANGE.first, io.mszymanski.orknux.server.groupchat.GROUP_CHATS_SHOWN_RANGE.last)
        val held = users.findByUsername(editor()) ?: throw UserNotFoundException(-1)
        held.groupChatsShown = count
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = editor()
        return describe(users.save(held))
    }

    /**
     * Which language somebody reads the product in.
     *
     * Theirs alone, and the only door to it - there is deliberately no
     * administrator's screen for setting it on somebody else. An address is
     * arranged for a person who has left; a language is not something anybody
     * else is in a position to decide.
     *
     * A tag or null, and null is a real answer: it puts them back to having
     * chosen nothing, so their browser's own locale decides again. What is not
     * validated here is whether the tag is one the interface has words for. The
     * catalogue lives in the bundle and the server has no list of what shipped
     * in it, so a server-side whitelist would be a second list to keep in step
     * and would refuse a language the day it was added. An unknown tag reads as
     * English, which is what an interface with no catalogue for it does anyway.
     */
    @MutationMapping
    @Transactional
    fun setMyLanguage(@Argument language: String?): UserView {
        val held = mineOr(null)
        held.language = language?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = editor()
        return describe(users.save(held))
    }

    /**
     * Which time zone somebody reads times in. Theirs alone, like the language.
     * An IANA name such as `Europe/Warsaw`, checked against the zones Java
     * knows so a typo is refused rather than silently read as UTC; null puts
     * them back to their browser's own zone.
     */
    @MutationMapping
    @Transactional
    fun setMyTimeZone(@Argument timeZone: String?): UserView {
        val wanted = timeZone?.trim()?.takeIf(String::isNotEmpty)
        if (wanted != null && runCatching { java.time.ZoneId.of(wanted) }.isFailure) throw UnknownTimeZoneException(wanted)
        val held = mineOr(null)
        held.timeZone = wanted
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = editor()
        return describe(users.save(held))
    }

    /**
     * The account this call is allowed to change: mine when no id was given,
     * anybody's for an administrator.
     *
     * One helper rather than the same six lines beside each field somebody may
     * set on themselves. Note what it does not do: it never asks whether the user
     * is INTERNAL. Both fields it guards are this installation's own record of
     * somebody rather than the provider's, so an external user may set them and
     * the next sign-in has nothing to overwrite them with.
     */
    private fun mineOr(id: Long?): AppUser = if (id == null) {
        users.findByUsername(editor()) ?: throw UserNotFoundException(-1)
    } else {
        val found = users.findByIdOrNull(id) ?: throw UserNotFoundException(id)
        if (!found.username.equals(editor(), ignoreCase = true)) access.requireAdmin()
        found
    }

    /** The tokens somebody has, which never includes the secrets themselves. */
    @QueryMapping
    fun myTokens(): List<TokenView> {
        val held = users.findByUsername(editor()) ?: return emptyList()
        return tokens.findByUserId(requireNotNull(held.id)).map(::describe)
    }

    @QueryMapping
    fun userTokens(@Argument id: Long): List<TokenView> {
        access.requireAdmin()
        return tokens.findByUserId(id).map(::describe)
    }

    /**
     * A new token, and the only time its secret is ever returned.
     *
     * Made for an internal user - an external one signs in with the provider
     * and a token here would outlive whatever the provider decides about them,
     * which is the one thing an installation must not let a token do.
     */
    @MutationMapping
    @Transactional
    fun createUserToken(
        @Argument id: Long?,
        @Argument name: String,
        @Argument readOnly: Boolean?,
        @Argument tools: List<String>? = null,
        @Argument workspaces: List<Long>? = null,
    ): NewTokenView {
        /*
         * Not with a token. A token that can mint tokens is one that, once
         * leaked, makes itself a replacement nobody revoking the first knows
         * about; making one is a person's act, in a session. Issue #588.
         */
        if (calledByToken()) throw TokenMintedByTokenException()
        val held = if (id == null) {
            users.findByUsername(editor()) ?: throw UserNotFoundException(-1)
        } else {
            access.requireAdmin()
            users.findByIdOrNull(id) ?: throw UserNotFoundException(id)
        }
        if (held.type != UserType.INTERNAL) throw TokenNotIssuableException(held.username)

        // Custom: a list of tool names, kept as given; one that names nothing is simply never offered.
        val chosen = tools?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()?.sorted()
        /*
         * The workspaces it may reach. Each must be one there is: an id that is
         * not a workspace is a mistake, and kept it would be a token held to
         * nothing that nobody could tell from one held to something. Whether the
         * owner can see it is asked on every call, not here, so a role given
         * them later opens it and one taken away closes it.
         */
        val reach = workspaces?.distinct()?.sorted()
        if (reach != null) {
            if (reach.isEmpty()) throw TokenWorkspacesEmptyException()
            reach.firstOrNull { !workspaceRows.existsById(it) }?.let { throw io.mszymanski.orknux.server.workspace.WorkspaceNotFoundException(it) }
        }
        val (stored, secret) = internal.mint(
            held, name.trim().ifEmpty { "Token" },
            readOnly = readOnly == true && chosen == null,
            tools = chosen?.let { TOKEN_JSON.writeValueAsString(it) },
            workspaces = reach?.let { TOKEN_JSON.writeValueAsString(it) },
        )
        val access = when {
            chosen != null -> " (custom: ${chosen.size} tools)"
            stored.readOnly -> " (read-only)"
            else -> ""
        } + (reach?.let { held -> " in ${held.size} workspace${if (held.size == 1) "" else "s"}" } ?: "")
        audit.record(null, WorkspaceAuditCategory.WORKSPACE, "Access token ${stored.name}$access created for ${held.username}")
        return NewTokenView(describe(stored), secret)
    }

    /**
     * Yours to revoke, or an administrator's.
     *
     * Somebody else's token answers as though it did not exist rather than as
     * forbidden, so the ids of other people's tokens cannot be found by trying
     * them from Preferences.
     */
    @MutationMapping
    @Transactional
    fun deleteUserToken(@Argument id: Long): Boolean {
        val held = tokens.findByIdOrNull(id) ?: throw TokenNotFoundException(id)
        val owner = users.findByIdOrNull(held.userId)
        val yours = owner != null && owner.username.equals(editor(), ignoreCase = true)
        if (!yours && !access.isAdmin()) throw TokenNotFoundException(id)
        tokens.delete(held)
        audit.record(
            null,
            WorkspaceAuditCategory.WORKSPACE,
            "Access token ${held.name} revoked for ${owner?.username ?: "a removed user"}",
        )
        return true
    }

    private fun describe(token: AppUserToken) = TokenView(
        id = requireNotNull(token.id),
        name = token.name,
        createdAt = token.createdAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        lastUsedAt = token.lastUsedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        readOnly = token.readOnly,
        tools = token.tools?.let { held -> runCatching { TOKEN_JSON.readValue(held, Array<String>::class.java).toList() }.getOrNull() },
        workspaces = workspaceIdsOf(token.workspaces)?.sorted(),
    )

    /** Resolved now rather than trusted: a role id that is not a role is a typo, not a grant. */
    private fun assigned(roleIds: List<Long>?): MutableSet<io.mszymanski.orknux.server.security.Role> =
        roleIds.orEmpty().mapNotNull { roles.findByIdOrNull(it) }.toMutableSet()

    private fun editor(): String = SecurityContextHolder.getContext().authentication?.name ?: "system"

    /** Internal so the installation's mail settings check a from address by the same rule. */
    internal companion object {
        /** As long as an address is allowed to be, and the column that holds it. */
        const val LONGEST_EMAIL = 320

        /**
         * A name, an at sign, and a domain with a dot in it, and nothing else
         * asked. The elaborate patterns refuse addresses that work - a plus in
         * the name, a long suffix, a host somebody's employer invented - and
         * refusing somebody's real address is a worse failure than accepting an
         * odd-looking one. This catches the typo that matters: no at sign.
         */
        val EMAIL = Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")
    }

    private fun describe(user: AppUser) = UserView(
        id = requireNotNull(user.id),
        username = user.username,
        displayName = user.displayName,
        email = user.email,
        emailChosen = user.emailChosen,
        emailNotifications = user.emailNotifications,
        chatCostShown = user.chatCostShown,
        chatAvatarShown = user.chatAvatarShown,
        chatSpeedShown = user.chatSpeedShown,
        groupChatsShown = user.groupChatsShown,
        language = user.language,
        timeZone = user.timeZone,
        type = user.type,
        roles = user.roles.map { RoleRef(requireNotNull(it.id), it.name) }.sortedBy { it.name.lowercase() },
        providerRoles = user.resolvedRoleIds().let { ids -> roles.findAllById(ids) }
            .map { RoleRef(requireNotNull(it.id), it.name) }.sortedBy { it.name.lowercase() },
        editable = user.editable,
        hasPassword = user.hasPassword,
        lastSignedInAt = user.lastSignedInAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        lastModifiedAt = user.lastModifiedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        lastModifiedBy = user.lastModifiedBy,
    )
}

data class UserView(
    val id: Long,
    val username: String,
    val displayName: String,
    /** Where to write to them, or null where nobody has said. */
    val email: String?,
    /** True where the address was typed rather than inherited from the provider. */
    val emailChosen: Boolean,
    /** Whether the news that rings their bell is posted to them as well. */
    val emailNotifications: Boolean,
    /** Whether their chats say what an answer cost as well as how long it took. */
    val chatCostShown: Boolean,
    /** Whether their chats draw their avatar beside what they said. */
    val chatAvatarShown: Boolean,
    val chatSpeedShown: Boolean,
    /** How many group chats their Chat sidebar lists before "Show all". */
    val groupChatsShown: Int,
    /** The language they read the product in, or null where they have not said. */
    val language: String?,
    /** The time zone they read times in, or null where their browser's is used. */
    val timeZone: String?,
    val type: UserType,
    val roles: List<RoleRef>,
    /** What their directory groups or provider claims gave them at their last sign-in; empty for an internal user. */
    val providerRoles: List<RoleRef> = emptyList(),
    /** False for anybody the identity provider defines. */
    val editable: Boolean,
    /** Whether they can sign in, which is not the same as existing. */
    val hasPassword: Boolean,
    /** When they last signed in, or null while they have not since it was recorded. */
    val lastSignedInAt: String?,
    val lastModifiedAt: String,
    val lastModifiedBy: String,
)

/** A role as a user's row names it: enough to show, enough to link. */
data class RoleRef(val id: Long, val name: String)

data class TokenView(
    val id: Long,
    val name: String,
    val createdAt: String,
    /** Null until something uses it. */
    val lastUsedAt: String?,
    /** Whether it may only read. */
    val readOnly: Boolean = false,
    /** Custom: the MCP tools it may call, and no others; null for a token that is not Custom. */
    val tools: List<String>? = null,
    /** The workspaces it may reach, by id, and no others; null for every one its owner sees. */
    val workspaces: List<Long>? = null,
)

/** A token and its secret, which is returned exactly once. */
data class NewTokenView(val token: TokenView, val secret: String)

data class UserInput(
    /** Only read when creating; a username is who somebody is, not a field to edit. */
    val username: String?,
    val displayName: String?,
    val roleIds: List<Long>?,
)

/** How a Custom token's list of tools is written and read: a JSON array of names. */
private val TOKEN_JSON = tools.jackson.databind.json.JsonMapper.builder().build()
