package io.mszymanski.orknux.connector.connection

import io.mszymanski.orknux.connector.proxy.OutboundTrust
import io.mszymanski.orknux.connector.proxy.ProxyChoice
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import org.jsmpp.bean.Alphabet
import org.jsmpp.bean.BindType
import org.jsmpp.bean.ESMClass
import org.jsmpp.bean.GeneralDataCoding
import org.jsmpp.bean.NumberingPlanIndicator
import org.jsmpp.bean.OptionalParameter
import org.jsmpp.bean.RegisteredDelivery
import org.jsmpp.bean.SMSCDeliveryReceipt
import org.jsmpp.bean.TypeOfNumber
import org.jsmpp.session.BindParameter
import org.jsmpp.session.SMPPSession
import org.jsmpp.session.connection.Connection
import org.jsmpp.session.connection.ConnectionFactory
import org.jsmpp.session.connection.socket.SocketConnection
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Where a proxy rule looks for an SMS gateway: `smpp://host:port`, as a mail
 * server is `smtp://` - a rule written against a URL needs one spelled, and
 * `^smpp://` then matches every gateway and nothing else.
 */
fun smppAddress(host: String, port: Int): String = "smpp://$host:$port"

/**
 * Text messages, sent through a connection of [ConnectionType.SMPP]: an SMS
 * gateway or a carrier's SMSC.
 *
 * SMPP is spoken by jSMPP - a library, per the rule against hand-rolling
 * protocol. A bind is made for each send and closed after it: a message an
 * agent sends now and then is not worth a session held open all day, and one
 * that is not held cannot go stale.
 *
 * Outbound like everything else, so the proxy rules apply: a rule matching
 * [smppAddress] puts the session through that proxy with HTTP `CONNECT`, as
 * the mail clients do. jSMPP has no proxy of its own, so the tunnel is opened
 * here - the request line, the account the rule holds, the status read back -
 * and SMPP, and TLS where the connection asks for it, run inside it. TLS trusts
 * what the installation trusts ([OutboundTrust]), on top of the JVM's own.
 */
@Component
class SmppMessages(
    private val connections: WorkspaceConnectionRepository,
    private val reach: ConnectionReach,
    private val credentials: ConnectionCredentials,
    private val proxies: ProxyRouter,
    private val trust: OutboundTrust,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Sends [text] to [to] - a number, with its country code - through
     * [connectionId]. [Delivery.Sent.ts] is the gateway's message id.
     */
    fun send(connectionId: Long, to: String, text: String, on: Long? = null): Delivery {
        val connection = connections.findByIdOrNull(connectionId)?.takeIf { reach.allows(on, it) }
            ?: return Delivery.NotPossible("the connection it sends through has been deleted")
        if (connection.type != ConnectionType.SMPP) return Delivery.NotPossible("${connection.name} is not an SMS connection")
        val number = to.trim().removePrefix("+").filter { it.isDigit() }
        if (number.length < MIN_DIGITS) return Delivery.Refused("$to is not a phone number; write it with its country code, like +48600123456")
        if (text.isBlank()) return Delivery.Refused("There is nothing to send")
        if (text.length > MOST_CHARACTERS) return Delivery.Refused("A text message here is at most $MOST_CHARACTERS characters")
        return try {
            bound(connection) { session ->
                val ascii = text.all { it.code in 0x20..0x7E || it == '\n' || it == '\r' }
                val bytes = if (ascii) text.toByteArray(StandardCharsets.US_ASCII) else text.toByteArray(StandardCharsets.UTF_16BE)
                val coding = if (ascii) GeneralDataCoding(Alphabet.ALPHA_DEFAULT) else GeneralDataCoding(Alphabet.ALPHA_UCS2)
                // One message where it fits; past that, the whole text as message_payload, which the gateway splits.
                val single = bytes.size <= if (ascii) SINGLE_ASCII else SINGLE_UCS2
                val from = sender(connection)
                val result = session.submitShortMessage(
                    "", from.first, NumberingPlanIndicator.UNKNOWN.takeIf { from.first == TypeOfNumber.ALPHANUMERIC } ?: NumberingPlanIndicator.ISDN,
                    from.second, TypeOfNumber.INTERNATIONAL, NumberingPlanIndicator.ISDN, number,
                    ESMClass(), 0, 1, null, null, RegisteredDelivery(SMSCDeliveryReceipt.DEFAULT), 0,
                    coding, 0, if (single) bytes else ByteArray(0),
                    *(if (single) emptyArray() else arrayOf<OptionalParameter>(OptionalParameter.Message_payload(bytes))),
                )
                Delivery.Sent(number, result.messageId)
            }
        } catch (failure: Exception) {
            log.warn("Could not send a text through {}: {}", connection.name, failure.message)
            Delivery.Refused(said(failure))
        }
    }

    /** Test Connection: a bind and an unbind, and what the gateway said. */
    fun probe(connection: WorkspaceConnection): Pair<Boolean, String> = try {
        bound(connection) { session -> true to "Logged in to ${connection.url} as ${connection.smtpUsername} (${session.sessionId})" }
    } catch (failure: Exception) {
        false to said(failure)
    }

    private fun <T> bound(connection: WorkspaceConnection, work: (SMPPSession) -> T): T {
        val host = connection.url.trim()
        val port = connection.smtpPort ?: DEFAULT_PORT
        val tls = connection.smtpSecurity == MailSecurity.TLS
        val password = credentials.secretOf(connection).credential.orEmpty()
        val session = SMPPSession(Opening(proxies.resolve(smppAddress(host, port)), tls, trust.context()))
        session.transactionTimer = TIMEOUT_MS
        try {
            session.connectAndBind(
                host, port,
                BindParameter(BindType.BIND_TX, connection.smtpUsername.orEmpty(), password, "", TypeOfNumber.UNKNOWN, NumberingPlanIndicator.UNKNOWN, null),
                TIMEOUT_MS,
            )
            return work(session)
        } finally {
            runCatching { session.unbindAndClose() }
        }
    }

    /** Who a phone shows it is from: a number as one, a short name as letters. */
    private fun sender(connection: WorkspaceConnection): Pair<TypeOfNumber, String> {
        val from = connection.smtpFrom?.trim().orEmpty()
        val digits = from.removePrefix("+")
        return if (digits.isNotEmpty() && digits.all { it.isDigit() }) TypeOfNumber.INTERNATIONAL to digits else TypeOfNumber.ALPHANUMERIC to from.take(ALPHANUMERIC_MOST)
    }

    private fun said(failure: Exception): String = when (failure) {
        is org.jsmpp.extra.NegativeResponseException -> "The gateway refused it (command status ${failure.commandStatus})"
        is org.jsmpp.extra.ResponseTimeoutException -> "The gateway did not answer in time"
        is IOException -> "The gateway could not be reached: ${failure.message ?: failure.javaClass.simpleName}"
        else -> failure.message ?: failure.javaClass.simpleName
    }

    /** How jSMPP's socket is opened: straight, or through a proxy's `CONNECT`, and in TLS where asked. */
    private class Opening(private val proxy: ProxyChoice?, private val tls: Boolean, private val context: SSLContext?) : ConnectionFactory {
        override fun createConnection(host: String, port: Int): Connection {
            val raw = if (proxy == null) {
                Socket().apply { connect(InetSocketAddress(host, port), TIMEOUT_MS.toInt()) }
            } else {
                tunnel(proxy, host, port)
            }
            val socket = if (tls) {
                ((context ?: SSLContext.getDefault()).socketFactory.createSocket(raw, host, port, true) as SSLSocket).also { it.startHandshake() }
            } else {
                raw
            }
            return SocketConnection(socket)
        }

        private fun tunnel(proxy: ProxyChoice, host: String, port: Int): Socket {
            val socket = Socket().apply { connect(InetSocketAddress(proxy.host, proxy.port), TIMEOUT_MS.toInt()); soTimeout = TIMEOUT_MS.toInt() }
            val account = proxy.username?.let { user ->
                "Proxy-Authorization: Basic " +
                    Base64.getEncoder().encodeToString("$user:${proxy.password.orEmpty()}".toByteArray(StandardCharsets.ISO_8859_1)) + "\r\n"
            }.orEmpty()
            socket.getOutputStream().apply {
                write("CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n$account\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                flush()
            }
            // The status line and headers, read a byte at a time so nothing past them is taken from SMPP.
            val input = socket.getInputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val next = input.read()
                if (next < 0 || head.length > HEAD_MOST) throw IOException("the proxy ${proxy.ruleName} closed the tunnel")
                head.append(next.toChar())
            }
            val status = head.lineSequence().first().split(' ').getOrNull(1)
            if (status != "200") throw IOException("the proxy ${proxy.ruleName} refused the tunnel: ${head.lineSequence().first()}")
            socket.soTimeout = 0
            return socket
        }
    }

    private companion object {
        const val DEFAULT_PORT = 2775
        const val TIMEOUT_MS = 15_000L
        const val MIN_DIGITS = 7
        const val MOST_CHARACTERS = 1000
        const val SINGLE_ASCII = 160
        const val SINGLE_UCS2 = 140
        const val ALPHANUMERIC_MOST = 11
        const val HEAD_MOST = 8192
    }
}
