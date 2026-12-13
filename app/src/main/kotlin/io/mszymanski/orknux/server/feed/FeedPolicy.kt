package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.attachment.InstallationSetting
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.graphql.Refusal
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.time.OffsetDateTime

/** What the installation's feed policy does with its rules (`FeedPolicyMode`). */
enum class FeedPolicyMode {
    /** Every source may be read; the rules are kept and do nothing. */
    OFF,

    /** Every source but those a rule matches. */
    BLOCK,

    /** Only the sources a rule matches. */
    ALLOW,
}

/** What a rule of the feed policy is matched against (`FeedPolicyMatch`). */
enum class FeedPolicyMatch {
    /** A domain and every name under it: `example.com` is `news.example.com` too; `*` is every host. */
    HOST,

    /** A fediverse server exactly - the one a source reads, or the one an account or community it names lives on. */
    SERVER,

    /** Every address that starts so, scheme and `www.` aside: `example.com/feeds/` is every feed there, `example.com/feed.xml` that one. */
    ADDRESS,
}

/** One rule: what it matches, of which kind of source (every governed kind where null), and why, in the administrator's words. */
data class FeedPolicyRule(
    val match: FeedPolicyMatch,
    val value: String,
    val kind: FeedSourceKind? = null,
    val note: String? = null,
)

/** The policy as stored or as a screen holds it before saving. */
data class FeedPolicyDraft(val mode: FeedPolicyMode, val rules: List<FeedPolicyRule>)

/**
 * What a source reads, as the policy sees it: the address of an RSS source,
 * the server and the account, community, channel or tag of a fediverse one.
 */
data class FeedPolicySubject(
    val kind: FeedSourceKind,
    val url: String? = null,
    val instance: String? = null,
    val target: String? = null,
) {
    companion object {
        fun of(source: FeedSource) = FeedPolicySubject(source.kind, source.url, source.fediverseInstance, source.fediverseTarget)
    }
}

/** How a source came out (`FeedPolicyOutcome`). */
enum class FeedPolicyOutcome(val allowed: Boolean) {
    /** The policy is off. */
    OFF(true),

    /** A workflow or a web search source, which reads no server somebody names. */
    NOT_GOVERNED(true),

    /** Block list, and no rule matches. */
    NOT_BLOCKED(true),

    /** Allow list, and a rule matches. */
    ALLOWED(true),

    /** Block list, and a rule matches. */
    BLOCKED(false),

    /** Allow list, and no rule matches. */
    NOT_LISTED(false),
}

/**
 * The policy's answer about one source: whether it may be read, which rule
 * decided - by its place in the list from 1 - and what it is called in a
 * sentence ([what]: the host or address the rule names, or the source's own
 * server where no rule matched).
 */
data class FeedPolicyVerdict(
    val outcome: FeedPolicyOutcome,
    val position: Int? = null,
    val rule: FeedPolicyRule? = null,
    val what: String = "",
) {
    val allowed: Boolean get() = outcome.allowed

    /** The refusal a person meets adding or reading it; null where it is allowed. */
    fun refusal(): RuntimeException? = when (outcome) {
        FeedPolicyOutcome.BLOCKED -> rule?.note?.takeIf { it.isNotBlank() }?.let { FeedSourceBlockedException(what, it) } ?: FeedSourceBlockListedException(what)
        FeedPolicyOutcome.NOT_LISTED -> FeedSourceNotAllowedException(what)
        else -> null
    }

    /** The refusal's sentence, in English; null where it is allowed. */
    val message: String? get() = refusal()?.message
}

/**
 * Admin -> Settings -> Feed sources: an installation-wide block list or allow
 * list of where the Feeds page may read from.
 *
 * **Feeds only, and beside the proxy rules rather than in them.** The proxy
 * rules decide how this server reaches an address; this decides which sources
 * somebody may follow, and it is narrower in both directions: it knows a
 * fediverse server from the account on it and an RSS source from a Mastodon
 * one, which a URL pattern cannot, and it says nothing about anything else the
 * server fetches - a function's `orknux.http`, an agent's `feed_read`, which
 * Admin Settings -> HTTP tools fences, or the pictures and audio inside an
 * entry, which the reader's browser loads. A source the policy allows still
 * goes through the proxy rules; nothing here widens them.
 *
 * **What it governs.** A source that reads a server somebody names: RSS and
 * Atom, Mastodon, Lemmy, Pixelfed, PeerTube and PieFed. A workflow source
 * reads the workspace's own workflow and a web search source its own search
 * engine, so neither has an address to match and both are always allowed.
 *
 * **One matcher.** [verdict] is what every door asks - adding, editing,
 * previews, suggestions, the directory, imports, the clock - and what the
 * tester on the settings page asks, so the screen cannot be confident about
 * an answer a door would give differently.
 *
 * Stored as installation settings, as the HTTP tools' policy is: the mode one
 * row, and a rule per row under [RULE_PREFIX], its value the rule as JSON. A
 * row holds 500 characters, which is why a rule's value and note are capped.
 */
@Service
class FeedPolicy(
    private val settings: InstallationSettingRepository,
    private val mapper: ObjectMapper,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** The policy as stored. */
    fun current(): FeedPolicyDraft {
        val held = settings.findAll()
        val mode = held.firstOrNull { it.name == MODE }?.value?.trim()
            ?.let { said -> FeedPolicyMode.entries.firstOrNull { it.name == said } } ?: FeedPolicyMode.OFF
        val rules = held.filter { it.name.startsWith(RULE_PREFIX) }.sortedBy { it.name }.mapNotNull { row ->
            runCatching {
                val node = mapper.readTree(row.value)
                FeedPolicyRule(
                    match = FeedPolicyMatch.valueOf(node.path("match").stringValue("")),
                    value = node.path("value").stringValue(""),
                    kind = node.path("kind").stringValue(null)?.let { FeedSourceKind.valueOf(it) },
                    note = node.path("note").stringValue(null),
                )
            }.onFailure { log.warn("Feed policy rule {} could not be read and is left out: {}", row.name, it.message) }.getOrNull()
        }
        return FeedPolicyDraft(mode, rules)
    }

    /**
     * The mode and its rules, replacing what was there. Checked whole before
     * anything is written, so a refused save leaves the stored policy as it was.
     */
    @Transactional
    fun save(draft: FeedPolicyDraft, by: String): FeedPolicyDraft {
        val checked = checked(draft)
        write(MODE, checked.mode.name, by)
        val held = settings.findAll().filter { it.name.startsWith(RULE_PREFIX) }
        checked.rules.forEachIndexed { at, rule -> write(ruleKey(at), json(rule), by) }
        val kept = checked.rules.indices.map(::ruleKey).toSet()
        settings.deleteAll(held.filter { it.name !in kept })
        settings.flush()
        return current()
    }

    /** What [subject] meets under the stored policy, or under [draft] where a screen asks about one it has not saved. */
    fun verdict(subject: FeedPolicySubject, draft: FeedPolicyDraft? = null): FeedPolicyVerdict =
        judge(draft?.let(::checked) ?: current(), subject)

    /** Refuses [subject] in words where the stored policy does not let it be read. */
    fun require(subject: FeedPolicySubject) {
        verdict(subject).refusal()?.let { throw it }
    }

    /** What [FeedReader.read] is handed for an RSS address somebody asked for: each address on the way is refused where the policy says no. */
    fun rssGuard(): (String) -> Unit {
        val judge = judge()
        return { url -> judge(FeedPolicySubject(FeedSourceKind.RSS, url = url)).refusal()?.let { throw it } }
    }

    /** A judge holding the stored policy, for a door that asks about many sources at once. */
    fun judge(draft: FeedPolicyDraft? = null): (FeedPolicySubject) -> FeedPolicyVerdict {
        val policy = draft?.let(::checked) ?: current()
        return { judge(policy, it) }
    }

    /** Every rule made what would be stored, or the refusal for the first that cannot be. */
    fun checked(draft: FeedPolicyDraft): FeedPolicyDraft = draft.copy(
        rules = draft.rules.mapIndexed { at, rule ->
            val position = at + 1
            val value = when (rule.match) {
                FeedPolicyMatch.HOST -> hostRule(rule.value)
                FeedPolicyMatch.SERVER -> hostRule(rule.value).takeIf { it != ANY }
                FeedPolicyMatch.ADDRESS -> addressOf(rule.value)
            }?.takeIf { it.isNotEmpty() } ?: throw FeedPolicyRuleInvalidException(position, rule.value.trim())
            if (value.length > MAX_VALUE) throw FeedPolicyRuleTooLongException(position, MAX_VALUE)
            val note = rule.note?.trim()?.replace(Regex("\\s+"), " ")?.ifEmpty { null }
            if ((note?.length ?: 0) > MAX_NOTE) throw FeedPolicyNoteTooLongException(position, MAX_NOTE)
            if (rule.kind != null && rule.kind !in GOVERNED) throw FeedPolicyRuleKindException(position, rule.kind.name)
            if (rule.match == FeedPolicyMatch.SERVER && rule.kind != null && rule.kind !in FEDIVERSE) throw FeedPolicyRuleKindException(position, rule.kind.name)
            FeedPolicyRule(rule.match, value, rule.kind, note)
        },
    )

    private fun judge(policy: FeedPolicyDraft, subject: FeedPolicySubject): FeedPolicyVerdict {
        if (policy.mode == FeedPolicyMode.OFF) return FeedPolicyVerdict(FeedPolicyOutcome.OFF)
        if (subject.kind !in GOVERNED) return FeedPolicyVerdict(FeedPolicyOutcome.NOT_GOVERNED)
        val hosts = hostsOf(subject)
        val address = addressOfSubject(subject)
        val matching = policy.rules.withIndex().firstOrNull { (_, rule) -> matches(rule, subject.kind, hosts, address) }
        val own = hosts.firstOrNull() ?: address ?: subject.kind.name
        return when (policy.mode) {
            FeedPolicyMode.BLOCK -> if (matching == null) {
                FeedPolicyVerdict(FeedPolicyOutcome.NOT_BLOCKED, what = own)
            } else {
                FeedPolicyVerdict(FeedPolicyOutcome.BLOCKED, matching.index + 1, matching.value, said(matching.value))
            }
            FeedPolicyMode.ALLOW -> if (matching == null) {
                FeedPolicyVerdict(FeedPolicyOutcome.NOT_LISTED, what = own)
            } else {
                FeedPolicyVerdict(FeedPolicyOutcome.ALLOWED, matching.index + 1, matching.value, said(matching.value))
            }
            FeedPolicyMode.OFF -> FeedPolicyVerdict(FeedPolicyOutcome.OFF)
        }
    }

    private fun matches(rule: FeedPolicyRule, kind: FeedSourceKind, hosts: List<String>, address: String?): Boolean {
        if (rule.kind != null && rule.kind != kind) return false
        return when (rule.match) {
            FeedPolicyMatch.HOST -> rule.value == ANY || hosts.any { it == rule.value || it.endsWith("." + rule.value) }
            FeedPolicyMatch.SERVER -> kind in FEDIVERSE && hosts.any { it == rule.value }
            FeedPolicyMatch.ADDRESS -> address != null && address.startsWith(rule.value)
        }
    }

    /** How a rule is named in a sentence: a kind-wide `*` by its kind. */
    private fun said(rule: FeedPolicyRule): String = when {
        rule.value == ANY && rule.kind != null -> "every ${KIND_NAMES[rule.kind] ?: rule.kind.name} source"
        rule.value == ANY -> "every source"
        rule.kind != null -> "${KIND_NAMES[rule.kind] ?: rule.kind.name} on ${rule.value}"
        else -> rule.value
    }

    private fun write(name: String, value: String, by: String) {
        val held = settings.findByIdOrNull(name) ?: InstallationSetting(name = name)
        held.value = value
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    private fun json(rule: FeedPolicyRule): String = mapper.writeValueAsString(
        linkedMapOf("match" to rule.match.name, "value" to rule.value, "kind" to rule.kind?.name, "note" to rule.note),
    ).also { if (it.length > ROW) throw FeedPolicyNoteTooLongException(0, MAX_NOTE) }

    companion object {
        const val MODE = "feed.policy.mode"
        const val RULE_PREFIX = "feed.policy.rule."

        /** A HOST rule matching every host: with a kind, every source of that kind. */
        const val ANY = "*"

        /** A rule's value and note at their longest: together, as JSON, they fit the 500 characters a setting row holds. */
        const val MAX_VALUE = 250
        const val MAX_NOTE = 160
        private const val ROW = 500

        /** The kinds that read a server somebody names, and so the kinds the policy decides about. */
        val GOVERNED: Set<FeedSourceKind> = setOf(
            FeedSourceKind.RSS,
            FeedSourceKind.MASTODON,
            FeedSourceKind.LEMMY,
            FeedSourceKind.PIXELFED,
            FeedSourceKind.PEERTUBE,
            FeedSourceKind.PIEFED,
        )

        val FEDIVERSE: Set<FeedSourceKind> = GOVERNED - FeedSourceKind.RSS

        /** A kind as a sentence names it: Mastodon, PeerTube. */
        fun kindName(kind: FeedSourceKind): String = KIND_NAMES[kind] ?: kind.name

        private val KIND_NAMES = mapOf(
            FeedSourceKind.RSS to "RSS",
            FeedSourceKind.MASTODON to "Mastodon",
            FeedSourceKind.LEMMY to "Lemmy",
            FeedSourceKind.PIXELFED to "Pixelfed",
            FeedSourceKind.PEERTUBE to "PeerTube",
            FeedSourceKind.PIEFED to "PieFed",
        )

        private fun ruleKey(at: Int) = RULE_PREFIX + at.toString().padStart(3, '0')

        private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

        /** A host as typed - `Example.com`, `https://example.com/x`, `*.example.com`, `@name@server` - as a rule keeps it; null where it is none. */
        fun hostRule(said: String): String? {
            val text = said.trim().lowercase().removePrefix("@").substringAfterLast('@').ifEmpty { return null }
            if (text == ANY) return ANY
            val bare = text.replace(SCHEME, "").removePrefix("*.").removePrefix(".").substringBefore('/').substringBefore('?').substringBefore(':').trimEnd('.')
            return bare.takeIf { HOST.matches(it) }
        }

        /** The host of an address or a server, lower case; null where it has none. */
        fun hostOf(said: String?): String? {
            val text = said?.trim()?.ifEmpty { null } ?: return null
            val given = if (SCHEME.containsMatchIn(text)) text else "https://$text"
            return runCatching { URI(given).host }.getOrNull()?.lowercase()?.trimEnd('.')?.ifEmpty { null }
        }

        /** An address as a rule and a source are compared: no scheme, no `www.`, the host in lower case, no trailing slash. */
        fun addressOf(said: String?): String? {
            val text = said?.trim()?.replace(SCHEME, "")?.removePrefix("www.")?.removePrefix("WWW.")?.ifEmpty { null } ?: return null
            val slash = text.indexOf('/')
            val host = (if (slash < 0) text else text.substring(0, slash)).lowercase()
            if (!HOST.matches(host.substringBefore(':'))) return null
            val path = if (slash < 0) "" else text.substring(slash)
            return (host + path).trimEnd('/').ifEmpty { null }
        }

        /** The hosts [subject] reads: an RSS address's; a fediverse server's, and the server an account or community it names lives on. */
        fun hostsOf(subject: FeedPolicySubject): List<String> = when (subject.kind) {
            FeedSourceKind.RSS -> listOfNotNull(hostOf(subject.url))
            in FEDIVERSE -> listOfNotNull(
                hostOf(subject.instance),
                subject.target?.trim()?.removePrefix("@")?.removePrefix("!")?.takeIf { it.contains('@') }?.substringAfterLast('@')?.let(::hostRule)?.takeIf { it != ANY },
            ).distinct()
            else -> emptyList()
        }

        private fun addressOfSubject(subject: FeedPolicySubject): String? = when (subject.kind) {
            FeedSourceKind.RSS -> addressOf(subject.url)
            in FEDIVERSE -> addressOf(subject.instance)
            else -> null
        }

        private val HOST = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$")
    }
}

/** Why an existing source is not read any more, as its row shows it; null on a source the policy lets be read. */
data class FeedSourceBlockView(val outcome: FeedPolicyOutcome, val what: String, val note: String?, val message: String) {
    companion object {
        fun of(verdict: FeedPolicyVerdict): FeedSourceBlockView? =
            if (verdict.allowed) null else FeedSourceBlockView(verdict.outcome, verdict.what, verdict.rule?.note, verdict.message.orEmpty())
    }
}

/** A source the block list names, refused with the administrator's reason. */
class FeedSourceBlockedException(val what: String, val note: String) :
    RuntimeException("Blocked by the installation's feed policy: $note"), Refusal {
    override val arguments get() = mapOf("what" to what, "note" to note)
}

/** A source the block list names, where the rule gives no reason. */
class FeedSourceBlockListedException(val what: String) :
    RuntimeException("Blocked by the installation's feed policy: $what is on its block list"), Refusal {
    override val arguments get() = mapOf("what" to what)
}

/** A source the allow list does not name. */
class FeedSourceNotAllowedException(val what: String) :
    RuntimeException("Blocked by the installation's feed policy: only the sources on its allow list may be read, and $what is not on it"), Refusal {
    override val arguments get() = mapOf("what" to what)
}

class FeedPolicyRuleInvalidException(val position: Int, val value: String) :
    RuntimeException("Rule $position: \"$value\" is not a host, a server or an address"), Refusal {
    override val arguments get() = mapOf("position" to position, "value" to value)
}

class FeedPolicyRuleTooLongException(val position: Int, val most: Int) :
    RuntimeException("Rule $position is longer than $most characters"), Refusal {
    override val arguments get() = mapOf("position" to position, "most" to most)
}

class FeedPolicyNoteTooLongException(val position: Int, val most: Int) :
    RuntimeException("The note of rule $position is longer than $most characters"), Refusal {
    override val arguments get() = mapOf("position" to position, "most" to most)
}

class FeedPolicyRuleKindException(val position: Int, val kind: String) :
    RuntimeException("Rule $position cannot be about $kind sources: the feed policy decides about RSS and fediverse sources, and a server rule about fediverse ones"), Refusal {
    override val arguments get() = mapOf("position" to position, "kind" to kind)
}
