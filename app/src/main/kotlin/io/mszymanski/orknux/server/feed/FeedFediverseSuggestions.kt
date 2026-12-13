package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.URLEncoder
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/** What a field of the Add a source dialog is asking a server to suggest (`FeedFediverseSuggestionWhat`). */
enum class FeedFediverseSuggestionWhat {
    /** A Lemmy or PieFed community. */
    COMMUNITY,

    /** A Mastodon or Pixelfed hashtag, or a PeerTube tag. */
    HASHTAG,

    /** A Mastodon, Pixelfed or PeerTube account. */
    ACCOUNT,

    /** A PeerTube channel. */
    CHANNEL,

    /** A PieFed feed, which gathers communities under a name. */
    FEED,

    /** A PieFed topic. */
    TOPIC,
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
    /** How many videos carry a PeerTube tag, as the server counts them. */
    val videos: Int? = null,
    /**
     * The server this row was found on, where that is not the one asked: a
     * hashtag the hashtag server knows and the Pixelfed server could not be
     * asked about. Null for the server's own.
     */
    val elsewhere: String? = null,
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
 *  - PieFed: Lemmy's two, under `/api/alpha`.
 *  - Pixelfed and PeerTube: see [pixelfedHashtags], [pixelfedAccounts],
 *    [peertubeChannels], [peertubeAccounts] and [peertubeTags] - each says
 *    what the server answers without an account, which is less than Mastodon.
 *
 * NSFW communities are left out, as their posts are when a source is read.
 */
@Component
class FeedFediverseSuggestions(
    private val api: FediverseApi,
    private val tuning: Tuning = Tuning.DEFAULTS,
    /** A Mastodon server whose public hashtag search a Pixelfed hashtag field also asks; empty, none. */
    @Value("\${orknux.feed.hashtag-server:}") private val hashtagServer: String = "",
) {

    /** The tags gathered from each server, by kind and server, and when they were gathered. */
    private val gathered = ConcurrentHashMap<String, Pair<Instant, Map<String, Int>>>()

    /**
     * What [instance] suggests for [what], typed as far as [prefix]. [kind] says
     * which kind of server it is - PIXELFED or PEERTUBE - where the same field
     * is asked differently; left out, a community is Lemmy's and a hashtag or
     * an account Mastodon's, as before the two were added.
     */
    fun suggest(what: FeedFediverseSuggestionWhat, instance: String, prefix: String?, kind: FeedSourceKind? = null, sensitive: Boolean = false): List<FeedFediverseSuggestionView> {
        val server = runCatching { FediverseApi.instanceOf(instance) }.getOrNull() ?: return emptyList()
        val typed = prefix?.trim().orEmpty()
        val most = tuning[Tunable.FEED_FEDIVERSE_SUGGESTIONS].coerceIn(1, MOST_ASKED)
        return try {
            when {
                kind == FeedSourceKind.PIEFED -> when (what) {
                    FeedFediverseSuggestionWhat.COMMUNITY -> communities(server, typed, most, FeedSourceKind.PIEFED, sensitive)
                    FeedFediverseSuggestionWhat.FEED -> piefedGroups(server, typed, "feed", sensitive)
                    FeedFediverseSuggestionWhat.TOPIC -> piefedGroups(server, typed, "topic", sensitive)
                    else -> emptyList()
                }
                kind == FeedSourceKind.PIXELFED -> when (what) {
                    FeedFediverseSuggestionWhat.HASHTAG -> pixelfedHashtags(server, typed, most)
                    FeedFediverseSuggestionWhat.ACCOUNT -> pixelfedAccounts(server, typed)
                    else -> emptyList()
                }
                kind == FeedSourceKind.PEERTUBE -> when (what) {
                    FeedFediverseSuggestionWhat.CHANNEL -> peertubeChannels(server, typed, most)
                    FeedFediverseSuggestionWhat.ACCOUNT -> peertubeAccounts(server, typed, most)
                    FeedFediverseSuggestionWhat.HASHTAG -> peertubeTags(server, typed, most)
                    else -> emptyList()
                }
                what == FeedFediverseSuggestionWhat.COMMUNITY -> communities(server, typed, most, FeedSourceKind.LEMMY, sensitive)
                what == FeedFediverseSuggestionWhat.HASHTAG -> hashtags(server, typed, most)
                what == FeedFediverseSuggestionWhat.ACCOUNT -> accounts(server, typed, most)
                else -> emptyList()
            }.distinctBy { it.value.lowercase() }.take(most)
        } catch (_: FediverseRefusedException) {
            emptyList()
        }
    }

    /** A Lemmy or PieFed server's communities; PieFed asks the same two things under its own API and counts subscribers in its own words. */
    private fun communities(server: String, typed: String, most: Int, kind: FeedSourceKind, sensitive: Boolean = false): List<FeedFediverseSuggestionView> {
        val base = FeedLemmy.apiOf(kind)
        val here = FediverseApi.hostOf(server).lowercase()
        // `!technology@lemmy.ml` is searched for as technology, and narrowed to lemmy.ml's afterwards.
        val said = typed.removePrefix("!").removePrefix("/c/").removePrefix("c/")
        val name = said.substringBefore('@').trim()
        val far = said.substringAfter('@', "").trim().lowercase()
        // A source that reads posts marked NSFW is offered the communities marked so too, asked for by name as the posts are.
        // Both spellings: PieFed's community list reads show_nsfw (as Lemmy does) but its search reads nsfw=Include,
        // and answered by name a sensitive community was left out of what was searched for.
        val shown = if (sensitive) "&show_nsfw=true&nsfw=Include" else ""
        val answer = if (name.isEmpty()) {
            api.get(server, "$base/community/list?type_=All&sort=TopAll&limit=$most$shown")
        } else {
            api.get(server, "$base/search?q=${encode(name)}&type_=Communities&listing_type=All&sort=TopAll&limit=$most$shown")
        }
        return answer.path("communities").values().mapNotNull { view ->
            val community = view.path("community")
            if ((community.path("nsfw").asBoolean(false) && !sensitive) || community.path("removed").asBoolean(false) || community.path("deleted").asBoolean(false)) return@mapNotNull null
            val called = community.path("name").stringValue(null)?.ifBlank { null } ?: return@mapNotNull null
            val home = community.path("actor_id").stringValue(null)?.let { runCatching { URI(it).host?.lowercase() }.getOrNull() }
            val local = community.path("local").asBoolean(false) || home == null || home == here
            if (far.isNotEmpty() && !(if (local) here else home).orEmpty().startsWith(far)) return@mapNotNull null
            FeedFediverseSuggestionView(
                value = if (local) called else "$called@$home",
                title = community.path("title").stringValue(null)?.trim()?.takeIf { it.isNotEmpty() && it != called },
                // Lemmy says subscribers; PieFed total_subscriptions_count across the fediverse, and subscriptions_count for its own.
                followers = listOf("subscribers", "total_subscriptions_count", "subscriptions_count")
                    .firstNotNullOfOrNull { field -> view.path("counts").path(field).takeIf { it.isNumber }?.asInt() },
                uses = null,
            )
        }
    }

    /**
     * A PieFed server's feeds or topics whose name or title holds what is
     * typed, nested ones among them: `/feed/list` and `/topic/list` answer
     * every one at once, so the matching is done here. A feed another server
     * holds is offered as `name@server`, as a community is; its communities'
     * count stands where a community's subscribers would.
     */
    private fun piefedGroups(server: String, typed: String, called: String, sensitive: Boolean): List<FeedFediverseSuggestionView> {
        val here = FediverseApi.hostOf(server).lowercase()
        val said = typed.removePrefix("~").trim().lowercase()
        val answer = api.get(server, "${FeedLemmy.apiOf(FeedSourceKind.PIEFED)}/$called/list?include_communities=false")
        val all = generateSequence(answer.path("${called}s").values().toList()) { level -> level.flatMap { it.path("children").values() }.ifEmpty { null } }.flatten()
        return all.mapNotNull { group ->
            if (group.path("nsfw").asBoolean(false) && !sensitive) return@mapNotNull null
            val name = group.path("name").stringValue(null)?.ifBlank { null } ?: return@mapNotNull null
            val title = group.path("title").stringValue(null)?.trim()?.takeIf { it.isNotEmpty() && it != name }
            if (said.isNotEmpty() && !name.lowercase().contains(said) && title?.lowercase()?.contains(said) != true) return@mapNotNull null
            val home = (group.path("ap_domain").stringValue(null) ?: group.path("actor_id").stringValue(null)?.let { runCatching { URI(it).host }.getOrNull() })?.lowercase()
            val local = group.path("local").asBoolean(true) || home == null || home == here
            FeedFediverseSuggestionView(
                value = if (local) name else "$name@$home",
                title = title,
                followers = group.path("subscriptions_count").takeIf { it.isNumber }?.asInt(),
                uses = null,
            )
        }.sortedByDescending { it.followers ?: 0 }.toList()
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

    /**
     * Pixelfed searches only for its members and keeps its trending hashtags
     * to them too, so a hashtag field is offered what can be read without an
     * account, from three places:
     *  - a hashtag's own page (`/api/v2/discover/tag`), for what is typed, and
     *    the hashtags its posts also carry that begin with it - `cat` finding
     *    #cat, and #catsofpixelfed beside it on a cat's post;
     *  - the server's trending posts (`/api/pixelfed/v2/discover/posts/trending`,
     *    a day's and a month's), whose hashtags are gathered once for a while
     *    ([gatheredTags]) - and are what an empty field is offered;
     *  - past those, the hashtags [hashtagServer] - a Mastodon server, whose
     *    hashtag search answers anybody - knows that begin with what is typed.
     *    A hashtag is one word across the fediverse, but whether this Pixelfed
     *    server has seen it is another matter, so each is asked of the
     *    server's own hashtag page: one it has never heard of is left out, and
     *    one it could not be asked about is offered saying where it was found.
     * No row carries a count: Pixelfed says none, and another server's would
     * be a number about somewhere else.
     */
    private fun pixelfedHashtags(server: String, typed: String, most: Int): List<FeedFediverseSuggestionView> {
        val tag = typed.removePrefix("#").trim()
        val trending = gatheredTags(FeedSourceKind.PIXELFED, server) { pixelfedTrendingTags(server) }
        if (tag.isEmpty()) return trending.entries.sortedByDescending { it.value }.take(most).map { FeedFediverseSuggestionView(it.key, null, null, null) }
        val far = hashtagServer.trim().ifEmpty { null }?.let { runCatching { FediverseApi.instanceOf(it) }.getOrNull() }
            ?.takeUnless { FediverseApi.hostOf(it).equals(FediverseApi.hostOf(server), ignoreCase = true) }
        val (page, elsewhere) = together(
            { pixelfedTagPage(server, tag) },
            { far?.let { farHashtags(it, tag, most) }.orEmpty() },
        )
        // A server that shows its hashtags only to its members has nothing a source could read; the preview says why.
        if (page == TagPage.Closed) return emptyList()
        val own = buildList {
            if (page is TagPage.Shown) addAll(page.names)
            addAll(trending.entries.filter { it.key.startsWith(tag, ignoreCase = true) }.sortedByDescending { it.value }.map { it.key })
        }.distinctBy { it.lowercase() }
        val known = own.map { it.lowercase() }.toSet()
        val others = elsewhere.filter { it.lowercase() !in known }.distinctBy { it.lowercase() }.take((most - own.size).coerceAtLeast(0))
        val checked = parallel(others) { name -> name to pixelfedTagPage(server, name) }
        val farHost = far?.let(FediverseApi::hostOf)
        return own.map { FeedFediverseSuggestionView(it, null, null, null) } + checked.mapNotNull { (name, seen) ->
            when (seen) {
                is TagPage.Shown -> FeedFediverseSuggestionView(name, null, null, null)
                TagPage.Unknown -> null
                TagPage.Closed, TagPage.Unasked -> FeedFediverseSuggestionView(name, null, null, null, elsewhere = farHost)
            }
        }
    }

    /** What a Pixelfed server's page for a hashtag said: the hashtag and those beside it, never heard of, members only, or no answer. */
    private sealed interface TagPage {
        data class Shown(val names: List<String>) : TagPage
        data object Unknown : TagPage
        data object Closed : TagPage
        data object Unasked : TagPage
    }

    private fun pixelfedTagPage(server: String, tag: String): TagPage {
        val answer = try {
            api.get(server, "/api/v2/discover/tag?hashtag=${encode(tag)}")
        } catch (refused: FediverseRefusedException) {
            val said = refused.message.orEmpty()
            return when {
                said.contains(" answered 404") -> TagPage.Unknown
                said.contains(" answered 401") || said.contains(" answered 403") -> TagPage.Closed
                else -> TagPage.Unasked
            }
        }
        val named = answer.path("hashtag").path("name").stringValue(null)?.ifBlank { null } ?: return TagPage.Unknown
        val beside = answer.path("tags").values().flatMap { it.path("status").path("tags").values() }
            .mapNotNull { it.path("name").stringValue(null)?.ifBlank { null } }
            .filter { it.startsWith(tag, ignoreCase = true) && !it.equals(named, ignoreCase = true) }
            .groupingBy { it.lowercase() }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
        return TagPage.Shown(listOf(named) + beside)
    }

    /** The hashtags on a Pixelfed server's trending posts, a day's and a month's, by how many posts carry each; a sensitive post's are left out. */
    private fun pixelfedTrendingTags(server: String): Map<String, Int> {
        val posts = listOf("daily", "monthly").flatMap { range ->
            runCatching { api.get(server, "/api/pixelfed/v2/discover/posts/trending?range=$range") }.getOrNull()
                ?.takeIf { it.isArray }?.values()?.toList().orEmpty()
        }.distinctBy { it.path("id").asString("") }
        return tagCounts(posts.filterNot { it.path("sensitive").asBoolean(false) }.map { post -> post.path("tags").values().mapNotNull { it.path("name").stringValue(null) } })
    }

    /** What [far]'s public hashtag search finds for [tag], beginning with it. */
    private fun farHashtags(far: String, tag: String, most: Int): List<String> =
        runCatching { api.get(far, "/api/v2/search?q=${encode(tag)}&type=hashtags&limit=$most") }.getOrNull()
            ?.path("hashtags")?.values()?.mapNotNull { it.path("name").stringValue(null)?.ifBlank { null } }
            ?.filter { it.startsWith(tag, ignoreCase = true) }.orEmpty()

    /**
     * A Pixelfed account typed whole, as `name` or `name@server`: the lookup is
     * the one account search Pixelfed answers without an account, and it
     * matches a whole name only.
     */
    private fun pixelfedAccounts(server: String, typed: String): List<FeedFediverseSuggestionView> {
        val name = typed.removePrefix("@").trim()
        if (name.isEmpty()) return emptyList()
        val account = try {
            api.get(server, "/api/v1/accounts/lookup?acct=${encode(name)}")
        } catch (_: FediverseRefusedException) {
            return emptyList()
        }
        val acct = account.path("acct").stringValue(null)?.ifBlank { null } ?: return emptyList()
        val shown = account.path("display_name").stringValue(null)?.trim()?.takeIf { it.isNotEmpty() && it != acct && it != "undefined" }
        return listOf(FeedFediverseSuggestionView(acct, shown, account.path("followers_count").takeIf { it.isNumber }?.asInt(), null))
    }

    /** PeerTube's channel search, its own and those it federates, as `name` or `name@host`. */
    private fun peertubeChannels(server: String, typed: String, most: Int): List<FeedFediverseSuggestionView> =
        channelsMatching(server, typed, most).mapNotNull { channel ->
            val value = handleOf(server, channel) ?: return@mapNotNull null
            val title = channel.path("displayName").stringValue(null)?.trim()?.takeIf { it.isNotEmpty() && it != value }
            FeedFediverseSuggestionView(value, title, channel.path("followersCount").takeIf { it.isNumber }?.asInt(), null)
        }

    /**
     * PeerTube searches channels and not accounts, so an account is offered as
     * the owner of a channel that matches - which is how somebody looking for
     * Framasoft's videos finds the account `framasoft` - and as itself where
     * what is typed is an account's whole name.
     */
    private fun peertubeAccounts(server: String, typed: String, most: Int): List<FeedFediverseSuggestionView> {
        val name = typed.removePrefix("@").trim()
        if (name.isEmpty()) return emptyList()
        val exact = runCatching { api.get(server, "/api/v1/accounts/${encode(name).replace("%40", "@")}") }.getOrNull()
        val owners = channelsMatching(server, name, most).map { it.path("ownerAccount") }
        return (listOfNotNull(exact) + owners).mapNotNull { account ->
            val value = handleOf(server, account) ?: return@mapNotNull null
            val title = account.path("displayName").stringValue(null)?.trim()?.takeIf { it.isNotEmpty() && it != value }
            FeedFediverseSuggestionView(value, title, account.path("followersCount").takeIf { it.isNumber }?.asInt(), null)
        }
    }

    /**
     * PeerTube has no search of tags, and lists its videos without them, so
     * the tags offered are gathered from the videos themselves, each read on
     * its own page: the server's trending and newest videos, kept for a while
     * ([gatheredTags]), and the videos its search finds for what is typed. The
     * ones beginning with what is typed are offered - and what is typed itself
     * - each with how many videos the server holds carrying it, asked as the
     * one count PeerTube gives (`tagsOneOf` with `count=0`); a tag it holds no
     * video of is left out.
     */
    private fun peertubeTags(server: String, typed: String, most: Int): List<FeedFediverseSuggestionView> {
        val tag = typed.removePrefix("#").trim()
        // PeerTube gives at most 100 a page; more is asked as that.
        val half = (tuning[Tunable.FEED_PEERTUBE_TAG_VIDEOS] / 2).coerceIn(1, MOST_PEERTUBE)
        val pool = gatheredTags(FeedSourceKind.PEERTUBE, server) {
            val listed = listOf("-trending", "-publishedAt").flatMap { sort ->
                runCatching { api.get(server, "/api/v1/videos?sort=$sort&count=$half&nsfw=false") }.getOrNull()?.path("data")?.values()?.toList().orEmpty()
            }
            peertubeVideoTags(server, listed)
        }
        val searched = if (tag.isEmpty()) {
            emptyMap()
        } else {
            val found = runCatching { api.get(server, "/api/v1/search/videos?search=${encode(tag)}&count=$half&nsfw=false") }.getOrNull()
            peertubeVideoTags(server, found?.path("data")?.values()?.toList().orEmpty())
        }
        val counted = (pool.keys + searched.keys).groupBy { it.lowercase() }
            .map { (_, names) -> names.first() to names.sumOf { (pool[it] ?: 0) + (searched[it] ?: 0) } }
            .filter { it.first.startsWith(tag, ignoreCase = true) && !it.first.equals(tag, ignoreCase = true) }
            .sortedByDescending { it.second }.map { it.first }
        val candidates = (listOfNotNull(tag.ifEmpty { null }) + counted).take(most)
        return parallel(candidates) { name ->
            val total = runCatching {
                api.get(server, "/api/v1/search/videos?tagsOneOf=${encode(name)}&nsfw=false&count=0").path("total").takeIf { it.isNumber }?.asInt()
            }.getOrNull()
            name to total
        }.filter { (_, total) -> total != null && total > 0 }
            .sortedWith(compareByDescending<Pair<String, Int?>> { it.first.equals(tag, ignoreCase = true) }.thenByDescending { it.second })
            .map { (name, total) -> FeedFediverseSuggestionView(name, null, null, null, total) }
    }

    /** The tags [videos] carry, each read on its own page, by how many carry each; a video marked NSFW is left out. */
    private fun peertubeVideoTags(server: String, videos: List<JsonNode>): Map<String, Int> {
        val ids = videos.filterNot { it.path("nsfw").asBoolean(false) }
            .mapNotNull { it.path("uuid").stringValue(null)?.takeIf { id -> Regex("^[0-9A-Za-z-]{1,64}$").matches(id) } }.distinct()
        return tagCounts(
            parallel(ids) { id ->
                runCatching { api.get(server, "/api/v1/videos/$id") }.getOrNull()?.path("tags")?.values()?.mapNotNull { it.stringValue(null) }.orEmpty()
            },
        )
    }

    /** Each tag, without a `#` and blank ones left out, by how many of [carried] carry it; the spelling seen first is kept. */
    private fun tagCounts(carried: List<List<String>>): Map<String, Int> {
        val spelled = LinkedHashMap<String, String>()
        val counts = HashMap<String, Int>()
        carried.forEach { tags ->
            tags.map { it.trim().removePrefix("#").trim() }.filter { it.isNotEmpty() && it.length <= MOST_TAG }.distinctBy { it.lowercase() }.forEach {
                spelled.putIfAbsent(it.lowercase(), it)
                counts.merge(it.lowercase(), 1, Int::plus)
            }
        }
        return spelled.entries.associate { (key, name) -> name to (counts[key] ?: 0) }
    }

    /** What [gather] finds on [server], kept for `feed.fediverse.tags.minutes`; nothing found is not kept, so a server that was down is asked again. */
    private fun gatheredTags(kind: FeedSourceKind, server: String, gather: () -> Map<String, Int>): Map<String, Int> {
        val key = "${kind.name}:$server"
        val now = Instant.now()
        val keep = Duration.ofMinutes(tuning[Tunable.FEED_FEDIVERSE_TAGS_MINUTES].toLong())
        gathered.entries.removeIf { it.value.first.plus(keep).isBefore(now) }
        gathered[key]?.let { return it.second }
        return gather().also { if (it.isNotEmpty()) gathered[key] = now to it }
    }

    /**
     * [each] of [items] at once, a few at a time: a tag field's checks are
     * many small requests to one server, and one after another they took
     * longer than a pause between keystrokes.
     */
    private fun <T, R> parallel(items: List<T>, each: (T) -> R): List<R> {
        if (items.size <= 1) return items.map(each)
        val gate = Semaphore(AT_ONCE)
        return Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            items.map { item ->
                pool.submit<R> {
                    gate.acquire()
                    try {
                        each(item)
                    } finally {
                        gate.release()
                    }
                }
            }.map { it.get() }
        }
    }

    private fun <A, B> together(first: () -> A, second: () -> B): Pair<A, B> =
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val b = pool.submit<B> { second() }
            first() to b.get()
        }

    private fun channelsMatching(server: String, typed: String, most: Int): List<JsonNode> {
        val name = typed.removePrefix("@").substringBefore('@').trim()
        if (name.isEmpty()) return emptyList()
        return api.get(server, "/api/v1/search/video-channels?search=${encode(name)}&count=${most.coerceAtMost(MOST_PEERTUBE)}").path("data").values().toList()
    }

    /** A PeerTube channel or account as a field takes it: `name` on [server], `name@host` from elsewhere. */
    private fun handleOf(server: String, actor: JsonNode): String? {
        val name = actor.path("name").stringValue(null)?.ifBlank { null } ?: return null
        val host = actor.path("host").stringValue(null)?.lowercase()
        return if (host == null || host == FediverseApi.hostOf(server).lowercase()) name else "$name@$host"
    }

    private fun membersOnly(refused: FediverseRefusedException): Boolean =
        refused.message.orEmpty().let { it.contains(" answered 401") || it.contains(" answered 403") || it.contains(" answered 422") }

    private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    companion object {
        /** The most either kind gives in one page: Mastodon's 40. */
        private const val MOST_ASKED = 40

        /** The most PeerTube gives in one page. */
        private const val MOST_PEERTUBE = 100

        /** How many requests a tag field sends one server at once. */
        private const val AT_ONCE = 8

        /** A tag longer than this is no tag anybody types. */
        private const val MOST_TAG = 100

        /** Mastodon's own most for trending hashtags, asked whole since they are narrowed here rather than by the server. */
        private const val MOST_TRENDS = 20
    }
}
