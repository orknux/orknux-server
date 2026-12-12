package io.mszymanski.orknux.server.notify

import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller

/**
 * Preferences -> Notifications: switching this browser on for push, and the
 * ones already on. Only ever the person signed in: a subscription is a way to
 * read what is sent to somebody, so nobody adds one for anybody else.
 */
@Controller
class PushAPI(
    private val devices: PushSubscriptionRepository,
    private val push: PushNews,
) {

    @QueryMapping
    fun pushPublicKey(): String = push.publicKey()

    @QueryMapping
    fun myPushDevices(): List<PushDeviceView> = devices.findByUserNameIgnoreCase(me()).map(::PushDeviceView)

    @MutationMapping
    fun addPushDevice(@Argument endpoint: String, @Argument p256dh: String, @Argument auth: String, @Argument label: String?): PushDeviceView {
        val user = me()
        val address = endpoint.trim()
        require(address.startsWith("https://")) { "A push endpoint is an https address" }
        // The same browser subscribing again - new keys, or a new person on a shared machine - replaces what was there.
        devices.findByEndpoint(address)?.let { devices.delete(it) }
        val saved = devices.save(
            PushSubscription(userName = user, endpoint = address, p256dh = p256dh.trim(), auth = auth.trim(), label = label?.trim()?.take(LABEL_MOST)?.ifEmpty { null }),
        )
        return PushDeviceView(saved)
    }

    @MutationMapping
    fun removePushDevice(@Argument id: Long): Boolean {
        val device = devices.findByIdOrNull(id)?.takeIf { it.userName.equals(me(), ignoreCase = true) } ?: return false
        devices.delete(device)
        return true
    }

    @MutationMapping
    fun testPush(): Int = push.send(me(), PushNews.Message("Orknux", "Notifications reach this device.", null, "test"))

    private fun me(): String = SecurityContextHolder.getContext().authentication?.name ?: error("Nobody is signed in")

    private companion object {
        const val LABEL_MOST = 200
    }
}

class PushDeviceView(device: PushSubscription) {
    val id: Long = device.id ?: 0
    val endpoint: String = device.endpoint
    val label: String? = device.label
    val createdAt: String = device.createdAt.toString()
    val lastSentAt: String? = device.lastSentAt?.toString()
}
