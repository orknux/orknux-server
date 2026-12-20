package io.mszymanski.orknux.server.box

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Where a box session's git pushes land: `/api/box-git/{nonce}/{owner}/{repo}/...`.
 *
 * Open to the network, because git in a box has no way to sign in; what stands
 * in for that is the nonce, which names one live session and nothing else. All
 * of what is checked, and why the token never reaches the box, is [BoxGitProxy]'s.
 */
@RestController
@RequestMapping(BoxGitProxy.PATH)
class BoxGitAPI(private val proxy: BoxGitProxy) {

    @RequestMapping("/{nonce}/**")
    fun serve(@PathVariable nonce: String, request: HttpServletRequest, response: HttpServletResponse) =
        proxy.serve(nonce, request, response)
}
