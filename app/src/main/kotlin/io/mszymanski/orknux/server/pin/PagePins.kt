package io.mszymanski.orknux.server.pin

import graphql.GraphQLError
import graphql.schema.DataFetchingEnvironment
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.graphql.refused
import io.mszymanski.orknux.server.security.WorkspaceAccess
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * One page somebody pinned to the left end of their footer.
 *
 * Held per [userName] on the server rather than in a browser's storage, so the
 * same pins are there on every browser and device the person signs in on.
 * [address] is the whole address inside the application - path, query and
 * fragment - because what is worth pinning is often something open inside a
 * page: a feed source, a document, a run.
 */
@Entity
@Table(name = "page_pin")
class PagePin(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "user_name", nullable = false, length = 255)
    val userName: String,

    @Column(nullable = false, length = PagePins.ADDRESS_LENGTH)
    val address: String,

    @Column(nullable = false, length = PagePins.TITLE_LENGTH)
    var title: String,

    @Column(nullable = false)
    var position: Int = 0,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),
)

interface PagePinRepository : JpaRepository<PagePin, Long> {
    fun findByUserNameOrderByPositionAscIdAsc(userName: String): List<PagePin>
}

/** A pin as the footer draws it. */
data class PagePinView(val id: Long, val address: String, val title: String, val position: Int)

/**
 * The footer's pins: each person's own, and nobody else's.
 *
 * No audit entry: a pin is a preference of the person who made it, like the
 * number of group chats their sidebar lists, and changes nothing anybody else
 * sees or any workspace holds.
 */
@Controller
class PagePins(
    private val pins: PagePinRepository,
    private val access: WorkspaceAccess,
) {

    @QueryMapping
    fun pagePins(): List<PagePinView> {
        access.requireSignedIn()
        return views(owner())
    }

    /**
     * Pins an address at the end of the row. An address already pinned is not
     * pinned twice: the row comes back as it was, so a second press of the
     * button is harmless.
     */
    @MutationMapping
    @Transactional
    fun pinPage(@Argument address: String, @Argument title: String): List<PagePinView> {
        access.requireSignedIn()
        val owner = owner()
        val where = addressOf(address)
        val held = pins.findByUserNameOrderByPositionAscIdAsc(owner)
        if (held.any { it.address == where }) return views(owner)
        if (held.size >= LIMIT) throw PagePinLimitException(LIMIT)
        pins.save(PagePin(userName = owner, address = where, title = titleOf(title), position = (held.maxOfOrNull { it.position } ?: -1) + 1))
        return views(owner)
    }

    @MutationMapping
    @Transactional
    fun renamePagePin(@Argument id: Long, @Argument title: String): List<PagePinView> {
        access.requireSignedIn()
        val pin = mine(id)
        pin.title = titleOf(title)
        pins.save(pin)
        return views(pin.userName)
    }

    /**
     * Puts the person's pins in the order given. Every pin they hold has to be
     * named, once: an order that left one out would have to guess where it goes.
     */
    @MutationMapping
    @Transactional
    fun reorderPagePins(@Argument ids: List<Long>): List<PagePinView> {
        access.requireSignedIn()
        val owner = owner()
        val held = pins.findByUserNameOrderByPositionAscIdAsc(owner)
        if (ids.size != held.size || ids.toSet() != held.mapNotNull { it.id }.toSet()) throw PagePinOrderInvalidException()
        val byId = held.associateBy { it.id }
        ids.forEachIndexed { index, id -> requireNotNull(byId[id]).position = index }
        pins.saveAll(held)
        return views(owner)
    }

    @MutationMapping
    @Transactional
    fun unpinPage(@Argument id: Long): List<PagePinView> {
        access.requireSignedIn()
        val pin = mine(id)
        pins.delete(pin)
        return views(pin.userName)
    }

    /** Somebody else's pin answers as not there, the same as one that never was. */
    private fun mine(id: Long): PagePin =
        pins.findById(id).orElse(null)?.takeIf { it.userName == owner() } ?: throw PagePinNotFoundException(id)

    private fun views(owner: String): List<PagePinView> =
        pins.findByUserNameOrderByPositionAscIdAsc(owner).mapIndexed { index, pin ->
            PagePinView(requireNotNull(pin.id), pin.address, pin.title, index)
        }

    private fun owner(): String = requireNotNull(SecurityContextHolder.getContext().authentication?.name)

    companion object {
        /** How many pins one person keeps. A row along the footer, and what does not fit goes in a menu - not a bookmark store. */
        const val LIMIT = 30
        const val ADDRESS_LENGTH = 2000
        const val TITLE_LENGTH = 120

        /**
         * An address inside this application, and only that: it starts with a
         * single slash. A host, a scheme or `//elsewhere` would make a pin a
         * link out of the product, and `javascript:` a link that runs.
         */
        fun addressOf(address: String): String {
            val trimmed = address.trim()
            if (trimmed.isEmpty() || trimmed.length > ADDRESS_LENGTH || !trimmed.startsWith("/") || trimmed.startsWith("//") ||
                trimmed.startsWith("/\\") || trimmed.any { it.isISOControl() || it.isWhitespace() }
            ) {
                throw PagePinAddressInvalidException(ADDRESS_LENGTH)
            }
            return trimmed
        }

        fun titleOf(title: String): String {
            val trimmed = title.trim()
            if (trimmed.isEmpty() || trimmed.length > TITLE_LENGTH) throw PagePinTitleInvalidException(TITLE_LENGTH)
            return trimmed
        }
    }
}

class PagePinLimitException(val limit: Int) :
    RuntimeException("You can pin at most $limit pages; unpin one first"), Refusal {
    override val arguments get() = mapOf("limit" to limit)
}

class PagePinAddressInvalidException(val most: Int) :
    RuntimeException("A pin has to be an address inside Orknux, starting with / and at most $most characters long"), Refusal {
    override val arguments get() = mapOf("most" to most)
}

class PagePinTitleInvalidException(val most: Int) :
    RuntimeException("A pin's title has to be between 1 and $most characters long"), Refusal {
    override val arguments get() = mapOf("most" to most)
}

class PagePinOrderInvalidException :
    RuntimeException("The new order has to name each of your pins once")

class PagePinNotFoundException(val id: Long) :
    RuntimeException("Pin $id not found"), Refusal {
    override val arguments get() = mapOf("id" to id)
}

@Component
class PagePinExceptionResolver : DataFetcherExceptionResolverAdapter() {
    override fun resolveToSingleError(exception: Throwable, environment: DataFetchingEnvironment): GraphQLError? {
        val type = when (exception) {
            is PagePinNotFoundException -> ErrorType.NOT_FOUND
            is PagePinLimitException, is PagePinAddressInvalidException, is PagePinTitleInvalidException,
            is PagePinOrderInvalidException -> ErrorType.BAD_REQUEST
            else -> return null
        }
        return refused(exception, type, environment)
    }
}
