package io.mszymanski.orknux.server.browser

import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceTools
import io.mszymanski.orknux.server.device.DeviceTools.Companion.flag
import io.mszymanski.orknux.server.device.DeviceTools.Companion.number
import io.mszymanski.orknux.server.device.DeviceTools.Companion.text
import io.mszymanski.orknux.server.device.DeviceToolsParts
import io.mszymanski.orknux.server.tuning.Tunable
import org.springframework.stereotype.Service
import tools.jackson.databind.node.ObjectNode

/**
 * The person's own Chrome, as tools: open a page, read it, click, type, press a
 * key, scroll, look at it.
 *
 * Reached through the Orknux extension, which the person installs and connects
 * from its side panel; the agent works in a window of its own there, so the
 * person's tabs are left alone and they can watch it work. A page is read as an
 * accessibility snapshot - its controls and text, each control with a ref like
 * `e42` - so a model that cannot see pictures can still use it, and a click
 * names a ref rather than a position. Who may use it and how a call reaches it
 * is [DeviceTools]'.
 */
@Service
class BrowserTools(parts: DeviceToolsParts) : DeviceTools(parts, DeviceKind.BROWSER) {

    override val specs: List<ToolSpec> get() = SPECS
    override val briefing: String get() = BRIEFING
    override val snapshotTool: String get() = SNAPSHOT
    override val textTools: Set<String> get() = setOf(SNAPSHOT, QUERY)
    override val screenshotTool: String get() = SCREENSHOT
    override val prefix: String get() = "browser_"

    /** The person who wrote to the bot in a Slack direct message, once their Slack account is linked. */
    override val reachableFromSlackDm: Boolean get() = true

    /**
     * browser_scroll is three actions on the extension's side. The plain call -
     * a screen up or down - stays `scroll`, which every extension knows. One
     * that asks for more goes to an action the extension added after 1.0.4: `scroll_to`
     * for `to`, `scroll_by` for an amount, a direction across or `within`. An
     * older extension would take those arguments to `scroll` and scroll a
     * screen down whatever was asked; given an action it does not know, it
     * says so instead.
     */
    override fun actionOf(name: String, arguments: ObjectNode): String {
        fun given(key: String) = arguments.get(key)?.let { !it.isNull && it.asString("").isNotBlank() } == true
        if (name == QUERY) return queryActionOf(arguments, ::given)
        if (name != SCROLL) return super.actionOf(name, arguments)
        if (given("to")) {
            arguments.put("ref", arguments.remove("to").asString(""))
            return "scroll_to"
        }
        val across = arguments.path("direction").asString("").trim().lowercase().let { it == "left" || it == "right" }
        return if (given("amount") || given("within") || across) "scroll_by" else "scroll"
    }

    /**
     * browser_query grew the same way in 1.0.8. `collect` goes to `query_collect`, and whole texts or a part of
     * a script's JSON to `query_read`: an older extension would run either as a plain query - one look, texts
     * cut at 300 characters - and answer as if that were what was asked. A collect is told how long it may
     * scroll, well inside the time this server waits for the answer.
     */
    private fun queryActionOf(arguments: ObjectNode, given: (String) -> Boolean): String {
        val collect = arguments.path("collect").let { it.asBoolean(false) || it.asString("") == "true" }
        if (collect) {
            val wait = parts.tuning[Tunable.DEVICE_CALL_SECONDS]
            arguments.put("seconds", (wait - COLLECT_MARGIN_SECONDS).coerceIn(MIN_COLLECT_SECONDS, MOST_COLLECT_SECONDS))
            return "query_collect"
        }
        return if (given("textLength") || given("json")) "query_read" else "query"
    }

    companion object {
        const val TABS = "browser_tabs"
        const val OPEN = "browser_open"
        const val SNAPSHOT = "browser_snapshot"
        const val QUERY = "browser_query"
        const val CLICK = "browser_click"
        const val TYPE = "browser_type"
        const val PRESS = "browser_press"
        const val SCROLL = "browser_scroll"
        const val BACK = "browser_back"
        const val SCREENSHOT = "browser_screenshot"
        const val CLOSE = "browser_close"

        /** What a collect leaves of the server's wait for an answer to the round trip and the reading of refs. */
        private const val COLLECT_MARGIN_SECONDS = 20
        private const val MIN_COLLECT_SECONDS = 3

        /** Under what the extension lets one command take, so the collect is what stops first and says why. */
        private const val MOST_COLLECT_SECONDS = 30

        private val TAB = number("tab", "The tab's id from browser_tabs or browser_open. Leave it out for the tab you used last.")

        /** Every browser tool, in the order they are offered. */
        val SPECS: List<ToolSpec> = listOf(
            ToolSpec(
                name = TABS,
                description = "Lists the tabs you have open in the person's browser - your own window, not theirs - " +
                    "with each one's id, title and address, and which you used last.",
                summary = "list your tabs in the person's browser",
                readOnly = true,
            ),
            ToolSpec(
                name = OPEN,
                description = "Opens an address in the person's own Chrome, where they are signed in as themselves, " +
                    "and waits for it to load. In a new tab of your window unless you give a tab to load it in. " +
                    "Answers the tab's id, title and address; read the page with browser_snapshot.",
                parameters = listOf(
                    text("url", "The address to open, with its https://.", required = true),
                    TAB,
                ),
                summary = "open an address in the person's browser",
            ),
            ToolSpec(
                name = SNAPSHOT,
                description = "Reads the page in a tab as a list of its controls and text, in order. Each control " +
                    "has a ref like e42 that browser_click and browser_type take. Take a fresh one after anything " +
                    "that changes the page: refs from an old snapshot may point at nothing." + DeviceTools.HOSTILE,
                parameters = listOf(
                    TAB,
                    flag("interactiveOnly", "Only the controls - links, buttons, fields - without the text around them."),
                    text("find", "Only lines containing this text, ignoring case, for finding one thing on a long page."),
                    number("maxCharacters", "How much of the page to answer at most; the installation sets the ceiling."),
                ),
                summary = "read a page's controls and text, with refs",
                readOnly = true,
            ),
            ToolSpec(
                name = QUERY,
                description = "Finds elements in a tab by a CSS selector - the standard syntax, as " +
                    "document.querySelectorAll takes it: a.product, table.nutrition td, [data-sku], li > a - and " +
                    "answers each one's text, the attributes you ask for, and a ref browser_click and browser_type " +
                    "take. For what a snapshot leaves out: the address behind a link (href), a table's cells, an " +
                    "attribute. CSS cannot match by text, so text narrows the matches to those containing it. " +
                    "Addresses come back whole, with https://. A list that loads or redraws as it scrolls - a shop's " +
                    "products - is read whole with collect, in one call rather than a scroll and a query per screen. " +
                    "Many pages keep their data as JSON in a script: script[type*=json] with json reads a part of it." +
                    DeviceTools.HOSTILE,
                parameters = listOf(
                    text("selector", "A CSS selector, like a[href*=\"/product/\"] or table tr.", required = true),
                    text("text", "Only elements whose text contains this, ignoring case."),
                    text("attributes", "Which attributes to answer, comma-separated, like href,data-sku; * for all. " +
                        "href and src where it is left out."),
                    number("limit", "How many matches to answer at most; 50 where it is left out, 200 at most."),
                    flag("collect", "Scroll from the top to the end - the page, or the box the matches sit in - and " +
                        "gather every match once, for a list that keeps only what is near the view."),
                    text("within", "With collect: a ref inside the box to scroll, where it is not the one the matches sit in."),
                    text("key", "What makes two matches one: href, text or an attribute's name. With collect, href " +
                        "where the matches have one, else text; without it, every element counts."),
                    number("textLength", "How much of each match's text to answer; 300 where it is left out, up to " +
                        "maxCharacters for one whole text, such as a script's JSON."),
                    text("json", "Read each match's text as JSON - or as name = JSON, as pages embed it - and answer " +
                        "the part at this path: a.b.0, * for every item, {name,price} for some fields, like " +
                        "itemListElement.*.name or products.*.{name,price}."),
                    TAB,
                    number("maxCharacters", "How much to answer at most; the installation sets the ceiling."),
                ),
                summary = "find elements by a CSS selector",
                readOnly = true,
            ),
            ToolSpec(
                name = CLICK,
                description = "Clicks a control by its ref from browser_snapshot, as the person would, and waits for " +
                    "the page to settle. Clicking acts as the person: never confirm a purchase, a payment, a deletion " +
                    "or a message sent in their name unless they asked for exactly that.",
                parameters = listOf(text("ref", "The control's ref, like e42.", required = true), TAB),
                summary = "click a control on the page",
            ),
            ToolSpec(
                name = TYPE,
                description = "Types text into a field by its ref from browser_snapshot. Replaces what the field " +
                    "held unless append is true; submit presses Enter after it.",
                parameters = listOf(
                    text("ref", "The field's ref, like e42.", required = true),
                    text("text", "What to type.", required = true),
                    flag("append", "Keep what the field already holds and type after it."),
                    flag("submit", "Press Enter after typing, as a search box or a one-line form wants."),
                    TAB,
                ),
                summary = "type into a field on the page",
            ),
            ToolSpec(
                name = PRESS,
                description = "Presses one key in a tab, on whatever has the focus: Enter, Tab, Escape, Backspace, " +
                    "Delete, ArrowUp, ArrowDown, ArrowLeft, ArrowRight, PageUp, PageDown, Home, End, Space, or a " +
                    "single character.",
                parameters = listOf(text("key", "The key's name, like Enter.", required = true), TAB),
                summary = "press a key in the page",
            ),
            ToolSpec(
                name = SCROLL,
                description = "Scrolls a tab: the page, or a box inside it that scrolls on its own - a list, a " +
                    "side pane, a table - by most of a screen or by an amount, or until an element is in view. " +
                    "Answers where it got to and whether anything moved; take a snapshot after it to read what " +
                    "came into view.",
                parameters = listOf(
                    text("direction", "down, up, left or right; down where it is left out."),
                    number("amount", "How far, in pixels; most of a screen where it is left out."),
                    text("within", "A ref inside a box that scrolls on its own, to scroll that box rather than the page."),
                    text("to", "A ref to bring into the middle of the view, scrolling the page and any box it sits in; " +
                        "direction and amount are not needed with it."),
                    TAB,
                ),
                summary = "scroll the page or a box in it",
            ),
            ToolSpec(
                name = BACK,
                description = "Goes back one page in a tab's history, as the browser's back button does.",
                parameters = listOf(TAB),
                summary = "go back a page",
            ),
            ToolSpec(
                name = SCREENSHOT,
                description = "Takes a picture of what a tab shows and keeps it under a contentKey, which " +
                    "picture_view shows you and any uploading tool takes. For a model that can see pictures, or " +
                    "for something to send the person; a snapshot is cheaper for finding and using controls.",
                parameters = listOf(TAB),
                summary = "take a picture of a tab",
                readOnly = true,
            ),
            ToolSpec(
                name = CLOSE,
                description = "Closes one of your tabs in the person's browser.",
                parameters = listOf(TAB),
                summary = "close a tab",
            ),
        )

        val NAMES: List<String> = SPECS.map { it.name }

        private val NAME_SET = NAMES.toSet()

        /** Whether this is one of the browser tools. */
        fun browser(name: String): Boolean = name in NAME_SET

        /** Said in the briefing of an agent holding them. */
        val BRIEFING: String =
            "You can use the person's own Chrome through the browser_* tools, while they have the Orknux extension " +
                "connected: open a page with $OPEN, read it with $SNAPSHOT, then $CLICK and $TYPE by the refs it " +
                "gives. $QUERY finds elements by a CSS selector, for what a snapshot leaves out, such as the " +
                "address behind a link; with collect it scrolls a whole list and gathers it in one call. Prefer doing a step on a web page yourself to describing it to them. You act as them, " +
                "signed in as them, so ask before anything that spends money, deletes, or sends something in their " +
                "name. When a browser tool says no browser is connected, tell them to open the Orknux side panel " +
                "in Chrome and connect it. The browser is reachable only from Orknux's own chat and from a Slack " +
                "direct message with this bot - never from a Slack channel, a private one included; when a browser " +
                "tool refuses, pass on what it says, including any link it gives. Asked from a Slack direct message " +
                "to connect the browser, call $TABS: where it is not connected, the answer carries a pairing link " +
                "made for them to paste into the extension."
    }
}
