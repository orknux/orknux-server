package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.URLEncoder

/** What a field of the Add a source dialog is asking a server to suggest (`FeedFediverseSuggestionWhat`). */
enum class FeedFediverseSuggestionWhat {
    /** A Lemmy community. */
    COMMUNITY,

    /** A Mastodon hashtag. */
    HASHTAG,

    /** A Mastodon account. */
    ACCOUNT,
}

/**
 * One row a field offers: [value] is exactly what picking it puts in the field -
 * `technology`, `linux@lemmy.ml`, `rust`, `Gargron` or `name@server` - and the
 * rest is what helps somebody choose between rows.
 */
data class FeedFediverseSuggestionView(
    val value: String,
    /** A community's title, an account's display name; null where it would only repeat [value]. */
    val title: String?,
    /** A community's subscribers, an account's followers. */
    val followers: Int?,
    /** How many posts carried a hashtag over the past week, as the server counts them. */
    val uses: Int?,
)

/**
 * What a Lemmy or Mastodon server suggests for what somebody has typed so far:
 * communities, hashtags and accounts, asked through [FediverseApi] - so the
 * proxy rules, the timeout and a server's request to wait all hold here as they
 * do for reading a source.
 *
 * **An offer, never a refusal.** This answers a field being typed into, a pause
 * after each keystroke, and a server that cannot be reached, says no, asks to
 * wait or is not a server yet - `mastodon.soc` on the way to `mastodon.social` -
 * answers no suggestions rather than an error. The field is still a text field,
 * and what is typed into it is checked where it always was, by the preview
 * under it and by Add.
 *
 * The public, unauthenticated part of each API:
 *  - Lemmy: `/api/v3/search?type_=Communities` for what is typed, and
 *    `/api/v3/community/list?sort=TopAll` - the server's biggest communities,
 *    its own and those it federates - for an empty field.
 *  - Mastodon: `/api/v2/search?type=hashtags` and `type=accounts`. A server
 *    that keeps search to its members still shows its trending hashtags
 *    (`/api/v1/trends/tags`), which are offered narrowed by what is typed.
 *    Asked without an account, Mastodon matches an account by a whole word of
 *    its name and not by a prefix - `gargron` finds it, `gargr` finds nothing -
 *    and `/api/v1/accounts/search`, which would, needs a token. So accounts
 *    are offered once a name is typed whole, and nothing before. An
 *    empty account field offers nothing: a server's directory, the only list
 *    there is to ask, is whoever posted last, which is no suggestion.
 *
 * NSFW communities are left out, as their posts are when a source is read.
 */
@Component
class FeedFediverseSuggestions(
    private val api: FediverseApi,
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    fun suggest(what: FeedFediverseSuggestionWhat, instance: String, prefix: String?): List<FeedFediverseSuggestionView> {
        val server = runCatching { FediverseApi.instanceOf(instance) }.getOrNull() ?: return emptyList()
        val typed = prefix?.trim().orEmpty()
        val most = tuning[Tunable.FEED_FEDIVERSE_SUGGESTIONS].coerceIn(1, MOST_ASKED)
        return try {
            when (what) {
                FeedFediverseSuggestionWhat.COMMUNITY -> communities(server, typed, most)
                FeedFediverseSuggestionWhat.HASHTAG -> hashtags(server, typed, most)
                FeedFediverseSuggestionWhat.ACCOUNT -> accounts(server, typed, most)
            }.distinctBy { it.value.lowercase() }.take(most)
        } catch (_: FediverseRefusedException) {
            emptyList()
        }
    }

    private fun communities(server: String, typed: String, most: Int): List<FeedFediverseSuggestionView> {
        val here = FediverseApi.hostOf(server).lowercase()
        // `!technology@lemmy.ml` is searched for as technology, and narrowed to lemmy.ml's afterwards.
        val said = typed.removePrefix("!").removePrefix("/c/").removePrefix("c/")
        val name = said.substringBefore('@').trim()
        val far = said.substringAfter('@', "").trim().lowercase()
        val answer = if (name.isEmpty()) {
            api.get(server, "/api/v3/community/list?type_=All&sort=TopAll&limit=$most")
        } else {
            api.get(server, "/api/v3/search?q=${encode(name)}&type_=Communities&listing_type=All&sort=TopAll&limit=$most")
        }
        return answer.path("communities").values().mapNotNull { view ->
            val community = view.path("community")
            if (community.path("nsfw").asBoolean(false) || community.path("removed").asBoolean(false) || community.path("deleted").asBoolean(false)) return@mapNotNull null
            val called = community.path("name").stringValue(null)?.ifBlank { null } ?: return@mapNotNull null
            val home = community.path("actor_id").stringValue(null)?.let { runCatching { URI(it).host?.lowercase() }.getOrNull() }
            val local = community.path("local").asBoolean(false) || home == null || home == here
            if (far.isNotEmpty() && !(if (local) here else home).orEmpty().startsWith(far)) return@mapNotNull null
            FeedFediverseSuggestionView(
                value = if (local) called else "$called@$home",
                title = community.path("title").stringValue(null)?.trim()?.takeIf { it.isNotEmpty() && it != called },
                followers = view.path("counts").path("subscribers").takeIf { it.isNumber }?.asInt(),
                uses = null,
            )
        }
    }

    private fun hashtags(server: String, typed: String, most: Int): List<FeedFediverseSuggestionView> {
        val tag = typed.removePrefix("#").trim()
        if (tag.isNotEmpty()) {
            val searched = try {
                api.get(server, "/api/v2/search?q=${encode(tag)}&type=hashtags&limit=$most").path("hashtags").values().mapNotNull(::hashtagOf)
            } catch (refused: FediverseRefusedException) {
                // A server that keeps search to its members still shows what is trending; anything else is no list.
                if (!membersOnly(refused)) throw refused
                null
            }
            if (searched != null) return searched
        }
        val trending = api.get(server, "/api/v1/trends/tags?limit=$MOST_TRENDS").values().mapNotNull(::hashtagOf)
        return trending.filter { it.value.startsWith(tag, ignoreCase = true) }
    }

    private fun hashtagOf(tag: JsonNode): FeedFediverseSuggestionView? {
        val name = tag.path("name").stringValue(null)?.ifBlank { null } ?: return null
        // Mastodon counts a day at a time, as strings: the week is their sum.
        val days = tag.path("history").values().mapNotNull { day ->
            val uses = day.path("uses")
            if (uses.isNumber) uses.asInt() else uses.stringValue(null)?.toIntOrNull()
        }
        return FeedFediverseSuggestionView(name, null, null, days.takeIf { it.isNotEmpty() }?.sum())
    }

    private fun accounts(server: String, typed: String, most: Int): List<FeedFediverseSuggestionView> {
        val name = typed.removePrefix("@").trim()
        if (name.isEmpty()) return emptyList()
        val answer = api.get(server, "/api/v2/search?q=${encode(name)}&type=accounts&limit=$most").path("accounts")
        return answer.values().mapNotNull { account ->
            val acct = account.path("acct").stringValue(null)?.ifBlank { null } ?: return@mapNotNull null
            val shown = account.path("display_name").stringValue(null)?.trim()?.takeIf { it.isNotEmpty() && it != acct }
            FeedFediverseSuggestionView(acct, shown, account.path("followers_count").takeIf { it.isNumber }?.asInt(), null)
        }
    }

    private fun membersOnly(refused: FediverseRefusedException): Boolean =
        refused.message.orEmpty().let { it.contains(" answered 401") || it.contains(" answered 403") || it.contains(" answered 422") }

    private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    companion object {
        /** The most either kind gives in one page: Mastodon's 40. */
        private const val MOST_ASKED = 40

        /** Mastodon's own most for trending hashtags, asked whole since they are narrowed here rather than by the server. */
        private const val MOST_TRENDS = 20
    }
}
