package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.URLEncoder

/**
 * Pixelfed as a feed: a hashtag's photo posts, or an account's, read through a
 * server's public API with no account ([FediverseApi]). Pixelfed's API is
 * Mastodon's, so a source is a [MastodonListing] of TAG or ACCOUNT and each
 * post is read by [FeedMastodon.postOf] - with its photos as the point of it.
 *
 * What a server answers without an account was found by asking real ones
 * (pixelfed.social, pixelfed.de, pxlmo.com, pixey.org on 0.15): Mastodon's own
 * timelines - `/api/v1/timelines/tag`, `public`, `public?local=true` - answer
 * 401 everywhere, as do `/api/v1/accounts/{id}/statuses` and every search. What
 * does answer is what Pixelfed's own web pages read:
 *  - a hashtag: `/api/v2/discover/tag?hashtag=`, about nine posts a page,
 *    asked `feed.pixelfed.tag.pages` pages deep. A server may keep it to its
 *    members (pxlmo.com answers 403), which is said as
 *    [FediverseHashtagMembersOnlyException];
 *  - an account: `/api/v1/accounts/lookup?acct=` for its id, which Mastodon's
 *    API still answers, then `/api/pixelfed/v1/accounts/{id}/statuses`, at most
 *    24 a page.
 * The local and federated timelines are not offered, since no server shows
 * them to a reader who is not signed in.
 */
@Component
class FeedPixelfed(
    private val api: FediverseApi,
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    /** The entries [listing] finds now, newest first. Throws [FediverseRefusedException] where the server says no. */
    fun entries(listing: MastodonListing): List<FeedEntry> {
        val base = listing.instance
        val host = FediverseApi.hostOf(base)
        val target = requireNotNull(listing.target)
        val statuses: List<JsonNode> = when (listing.timeline) {
            FeedMastodonTimeline.TAG -> {
                val pages = tuning[Tunable.FEED_PIXELFED_TAG_PAGES].coerceAtLeast(1)
                val found = mutableListOf<JsonNode>()
                for (page in 1..pages) {
                    val answer = try {
                        api.get(base, "/api/v2/discover/tag?hashtag=${encode(target)}" + if (page > 1) "&page=$page" else "")
                    } catch (refused: FediverseRefusedException) {
                        val said = refused.message.orEmpty()
                        when {
                            page > 1 -> break
                            said.contains(" answered 404") -> throw FediverseRefusedException(base, "$host knows no hashtag #$target")
                            said.contains(" answered 401") || said.contains(" answered 403") -> throw FediverseHashtagMembersOnlyException(base, said)
                            else -> throw refused
                        }
                    }
                    val posts = answer.path("tags").takeIf { it.isArray }
                        ?: throw FediverseRefusedException(base, "$host answered something that is not a list of posts")
                    val read = posts.values().map { it.path("status") }.filter { it.isObject }
                    found += read
                    if (read.isEmpty() || found.size >= tuning[Tunable.FEED_FEDIVERSE_POSTS]) break
                }
                found
            }
            FeedMastodonTimeline.ACCOUNT -> {
                val found = try {
                    api.get(base, "/api/v1/accounts/lookup?acct=${encode(target)}")
                } catch (refused: FediverseRefusedException) {
                    // Pixelfed says an unknown name with 400 "Record not found", Mastodon with a 404.
                    val said = refused.message.orEmpty()
                    if (said.contains(" answered 404") || said.contains(" answered 400")) throw FediverseRefusedException(base, "$host knows no account @$target")
                    throw refused
                }
                val id = found.path("id").stringValue(null) ?: throw FediverseRefusedException(base, "$host knows no account @$target")
                val limit = tuning[Tunable.FEED_FEDIVERSE_POSTS].coerceIn(1, MOST_POSTS)
                val answer = api.get(base, "/api/pixelfed/v1/accounts/${encode(id)}/statuses?limit=$limit")
                if (!answer.isArray) throw FediverseRefusedException(base, "$host answered something that is not a list of posts")
                answer.values().toList()
            }
            else -> throw FeedSourceInvalidException(TIMELINES_SIGNED_IN)
        }
        return statuses.mapNotNull { FeedMastodon.postOf(it, photos = true) }.distinctBy { it.guid }
    }

    private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    companion object {
        /** The most posts Pixelfed gives of an account in one page; it refuses a larger limit. */
        private const val MOST_POSTS = 24

        private const val TIMELINES_SIGNED_IN =
            "A Pixelfed server shows its timelines only to accounts signed in to it: read a hashtag or an account's posts instead"

        /**
         * What a person typed or pasted, as a source's listing: a server, TAG
         * or ACCOUNT, and a hashtag as `#cats`, `cats` or its address
         * (`https://pixelfed.social/discover/tags/cats`), an account as
         * `@name`, `name@server`, `@name@server` or its profile's address
         * (`https://pixelfed.social/name` or `.../@name`).
         */
        fun listingOf(instance: String?, timeline: FeedMastodonTimeline?, target: String?): MastodonListing {
            val chosen = timeline ?: throw FeedSourceInvalidException("A Pixelfed source needs a hashtag or an account")
            if (chosen != FeedMastodonTimeline.TAG && chosen != FeedMastodonTimeline.ACCOUNT) throw FeedSourceInvalidException(TIMELINES_SIGNED_IN)
            val said = target?.trim()?.ifEmpty { null }
                ?: throw FeedSourceInvalidException(if (chosen == FeedMastodonTimeline.TAG) "A hashtag source needs the hashtag: #photography" else "An account source needs the account: @name or @name@server")
            // Pixelfed's own addresses, as Mastodon's reading of the rest expects them.
            val given = if (said.startsWith("http://") || said.startsWith("https://")) {
                val uri = runCatching { URI(said) }.getOrNull()
                val parts = uri?.path?.trim('/')?.split('/').orEmpty().filter { it.isNotEmpty() }
                when {
                    chosen == FeedMastodonTimeline.TAG -> parts.getOrNull(parts.indexOf("tags") + 1)?.takeIf { "tags" in parts } ?: said
                    parts.isEmpty() -> said
                    else -> {
                        val name = parts.firstOrNull { it.startsWith("@") }?.removePrefix("@") ?: parts.first()
                        if (name.contains('@')) name else "$name@${uri?.host}"
                    }
                }
            } else {
                said
            }
            return FeedMastodon.listingOf(instance, chosen, given)
        }

        /** What a Pixelfed source is called when nobody names it: as a Mastodon one is. */
        fun nameOf(listing: MastodonListing): String = FeedMastodon.nameOf(listing)

        fun listingOf(source: FeedSource): MastodonListing =
            MastodonListing(source.fediverseInstance.orEmpty(), source.mastodonTimeline ?: FeedMastodonTimeline.TAG, source.fediverseTarget)
    }
}
