package io.mszymanski.orknux.server.security

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.security.core.AuthenticationException
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.web.util.UriComponentsBuilder

/**
 * What somebody signed out is answered: a 401 for a call, and the sign-in page
 * for a person.
 *
 * A call from the interface, a client or a script reads the 401 and knows what
 * to do. A person who opened an address the server answers itself - a hosted
 * page at `/api/artifacts/18/preview`, an attachment from a mail - got the
 * browser's own "This page isn't working, HTTP ERROR 401", which tells them
 * nothing and gives them nowhere to sign in. So a page the browser is
 * navigating to is sent to `/login` instead, carrying where it was going, and
 * signing in takes them back there.
 *
 * A navigation is what the browser says it is (`Sec-Fetch-Mode: navigate`,
 * sent by every current browser), or, from one too old to say, a GET asking
 * for HTML first. Neither is ever true of a `fetch`, so the interface's own
 * calls still see their 401.
 */
class SignInEntryPoint : AuthenticationEntryPoint {

    override fun commence(request: HttpServletRequest, response: HttpServletResponse, failure: AuthenticationException) {
        if (!isNavigation(request)) {
            response.status = HttpStatus.UNAUTHORIZED.value()
            return
        }
        val going = request.requestURI.removePrefix(request.contextPath) +
            (request.queryString?.let { "?$it" } ?: "")
        val login = UriComponentsBuilder.fromPath("${request.contextPath}/login")
            .queryParam("from", going).encode().build().toUriString()
        response.sendRedirect(login)
    }

    companion object {
        fun isNavigation(request: HttpServletRequest): Boolean {
            if (request.method != "GET") return false
            request.getHeader("Sec-Fetch-Mode")?.let { return it.equals("navigate", ignoreCase = true) }
            return request.getHeader("Accept").orEmpty().trimStart().startsWith("text/html")
        }
    }
}
