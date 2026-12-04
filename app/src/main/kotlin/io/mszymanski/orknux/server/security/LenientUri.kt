package io.mszymanski.orknux.server.security

import java.net.URI
import java.nio.charset.StandardCharsets

/**
 * An address as a browser or curl takes it, rather than as [URI] does.
 *
 * Jenkins's own API documents `?tree=jobs[name,url]{0,100}`, and every client
 * people use sends it: the brackets and braces are escaped on the way out. The
 * JDK's parser refuses them outright, so a plugin calling Jenkins was told its
 * address "is not a url" - an address it had copied from Jenkins's docs.
 *
 * Tried strictly first, so an address that already parses is used exactly as
 * given. Otherwise every character past the host that a URI may not hold is
 * percent-encoded as UTF-8; a `%` already starting an escape is left alone, so
 * nothing is encoded twice. The host is not touched: brackets there are an
 * IPv6 literal, and a malformed host should stay refused.
 */
object LenientUri {

    fun parse(address: String): URI? {
        runCatching { URI.create(address) }.getOrNull()?.let { return it }
        val afterScheme = address.indexOf("://").takeIf { it > 0 }?.plus(3) ?: return null
        val authorityEnd = address.indexOfAny(charArrayOf('/', '?', '#'), afterScheme).takeIf { it >= 0 } ?: return null
        val rest = buildString {
            var at = authorityEnd
            while (at < address.length) {
                val c = address[at]
                when {
                    c == '%' && at + 2 < address.length && address[at + 1].isHex() && address[at + 2].isHex() -> append(c)
                    c.code < 128 && c in KEPT -> append(c)
                    else -> String(Character.toChars(address.codePointAt(at))).toByteArray(StandardCharsets.UTF_8)
                        .forEach { append('%').append("%02X".format(it.toInt() and 0xFF)) }
                }
                at += Character.charCount(address.codePointAt(at))
            }
        }
        return runCatching { URI.create(address.substring(0, authorityEnd) + rest) }.getOrNull()
    }

    private fun Char.isHex() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /** What a URI's path, query and fragment may hold as they are: unreserved, sub-delims, and `:@/?#`. */
    private val KEPT: Set<Char> =
        (('a'..'z') + ('A'..'Z') + ('0'..'9') + "-._~!$&'()*+,;=:@/?#".toList()).toSet()
}
