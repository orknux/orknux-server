package io.mszymanski.orknux.server.tuning

import io.mszymanski.orknux.connector.ConnectionKnob
import io.mszymanski.orknux.server.plugin.SvgRenderer
import io.mszymanski.orknux.workflow.ExecutionKnob

/**
 * Where on Admin -> Settings a [Tunable] is drawn, in the order the page draws them.
 */
enum class TuningSection(val title: String) {
    MODELS("Model calls"),
    AGENTS("Agents"),
    CODE("Functions and HTTP"),
    COMMANDS("Commands from the chat"),
    MEDIA("Pictures and speech"),
    WORKFLOWS("Workflows and triggers"),
    PLUGINS("Plugins and libraries"),
    FILES("Temporary files"),
    MCP("MCP clients"),
    FEEDS("Feeds"),
}

/** What a [Tunable]'s number counts, as the box beside it says. */
enum class TuningUnit(val said: String) {
    SECONDS("seconds"),
    MINUTES("minutes"),
    HOURS("hours"),
    TIMES("times"),
    ITEMS("items"),
    CHARACTERS("characters"),
    LINES("lines"),
    MB("MB"),
    PIXELS("pixels"),
    PERCENT("percent"),
    TOKENS("tokens"),
    HERTZ("Hz"),
    KILOBITS_PER_SECOND("kbit/s"),
    MILLISECONDS("ms"),
    DAYS("days"),
    MILLION_STATEMENTS("million statements"),
    STATEMENTS("statements"),
}

/**
 * Every behavioural number the server has that is not already a setting of its
 * own, as one list. Issue #453.
 *
 * ---------------------------------------------------------------------------
 * Why one list and not a setting each
 *
 * Every setting before this one was written out by hand: a name in
 * `SettingNames`, a getter and a setter in `InstallationSettings`, two fields
 * and a mutation in the API, two fields in the schema, a box on the page, an
 * exception for out of range and a line in its resolver. Nine places for one
 * number, which is why numbers kept being written into the code instead - the
 * cost of doing it right was a morning, and the cost of `const val` was a line.
 *
 * Here it is one entry. The key is what the row in `installation_setting` is
 * called; [fallback] is where a fresh installation starts, which the
 * environment variable named in `application.yml` may move; [least] and [most]
 * are what an administrator may choose; and the label and hint are what the
 * page says. `TunablesTest` holds the list to its other halves: an
 * `application.yml` line per entry, a README row per variable, and every knob a
 * module declares appearing here exactly once.
 *
 * A number that is a format rather than a behaviour - a column's length, a
 * protocol's constant, how many bytes a key is - is not a tunable, and is left
 * in the code where it belongs.
 *
 * ---------------------------------------------------------------------------
 * No ceiling unless the number is a share of something
 *
 * [most] is null - no upper bound - for every setting whose ceiling would only
 * be a guess at what is sensible: how long somebody's installation may wait, or
 * how much it may read, is theirs to decide. A ceiling is kept only where going
 * past it means nothing or breaks something outside this server's say: a
 * percentage of a whole (an opacity, a share of the model's window), a range a
 * provider or a format takes (a speech speed, an MP3's bitrate and sample rate,
 * a GIF's frame rate, the stack blur's radius, the SVG renderer's widest
 * picture), and the research retry policy, which is written onto workflow nodes
 * whose own editor holds attempts and waits to the same numbers.
 *
 * With no ceiling a setting may be [Int.MAX_VALUE], so every place that reads
 * one does its arithmetic in Long or saturates (`TunableArithmetic`), and
 * anything sized from a setting is held at the point of use to what can be held
 * at all. That is not a limit an administrator meets; it is not crashing.
 *
 * ---------------------------------------------------------------------------
 * Labels are one line
 *
 * The page draws [label] beside the box and [hint] behind the question mark,
 * and both are English: the same sentence reaches the audit log, which stays
 * English for ever.
 */
enum class Tunable(
    val key: String,
    val fallback: Int,
    val least: Int,
    /** The highest an administrator may choose, or null for no upper bound. */
    val most: Int?,
    val section: TuningSection,
    val unit: TuningUnit,
    val label: String,
    val hint: String,
) {

    /* ---- Model calls (the connection module's knobs) ---- */

    MODEL_RETRY_AFTER_LONGEST_SECONDS(
        ConnectionKnob.RETRY_AFTER_LONGEST_SECONDS, TuningSection.MODELS, TuningUnit.SECONDS,
        "The longest Retry-After a model call waits out",
        "A provider answering 429 with a Retry-After is waited out on the spot, below any node's own retry policy, when the model accepts it. A longer wait than this is handed back to the node instead of holding a worker. Zero never waits.",
    ),
    MODEL_RETRY_AFTER_ATTEMPTS(
        ConnectionKnob.RETRY_AFTER_ATTEMPTS, TuningSection.MODELS, TuningUnit.TIMES,
        "How many Retry-Afters one model call waits out",
        "After this many, the call fails and the node's retry policy decides what happens next.",
    ),
    MODEL_THROTTLE_LONGEST_DELAY_SECONDS(
        ConnectionKnob.THROTTLE_LONGEST_DELAY_SECONDS, TuningSection.MODELS, TuningUnit.SECONDS,
        "The longest a throttled model call is held",
        "A model or provider with a token rate holds calls that would overshoot it. The hold grows with how far over the rate the window is, and stops growing here, so an overshoot is a delay and not an outage.",
    ),
    MODEL_IMAGE_FETCH_SECONDS(
        ConnectionKnob.IMAGE_FETCH_SECONDS, TuningSection.MODELS, TuningUnit.SECONDS,
        "How long fetching a drawn picture may take",
        "Some image models answer with a link rather than the picture; this is how long collecting it from that link may take.",
    ),
    MODEL_SPEED_CALLS(
        "model.speed.calls", 50, 1, null, TuningSection.MODELS, TuningUnit.ITEMS,
        "How many recent calls a model's speed is averaged over",
        "A model's page averages the speeds its provider reported over this many of its newest calls, and a session's page lists this many of its newest calls with theirs. Only providers that report timings, such as llama.cpp, have any.",
    ),
    MODEL_SPEED_POINTS(
        "model.speed.points", 1000, 10, null, TuningSection.MODELS, TuningUnit.ITEMS,
        "How many points a model's speed chart draws",
        "A model's speed chart averages its calls per minute, hour, day, month or year over the dates chosen. Past this many periods that had calls, it draws the newest this many and says so; minutes over thirty days are 43,200.",
    ),

    /* ---- Agents ---- */

    AGENT_WAIT_DEFAULT_SECONDS(
        "agent.wait.default.seconds", 30, 1, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long agent_wait waits when not told",
        "An agent that has asked other agents may wait for them with agent_wait; this is how long, when it does not say. It returns as soon as one of them finishes.",
    ),
    AGENT_WAIT_LONGEST_SECONDS(
        "agent.wait.longest.seconds", 300, 1, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "The longest agent_wait may wait",
        "A model that may sleep for an hour will. An agent asking for longer is given this.",
    ),
    AGENT_ANSWER_DATED_AFTER_SECONDS(
        "agent.answer.dated.after.seconds", 120, 0, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How old an asked agent's answer is before it says when it was asked",
        "An answer that comes back long after its question is told to the agent with the time it was asked and how long ago, so it is not read as the reply to whatever the person wrote last. Quicker answers are left as they are.",
    ),
    TOOLS_LOADED_AT_ONCE(
        "tools.loaded.at.once", 20, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many findable tools one search loads",
        "An agent with more tools than its briefing names finds the rest with tool_find. This is how many of the matches one search hands it at once; the rest are counted and a narrower search finds them.",
    ),
    ADMIN_WORKSPACE_ROWS_DEFAULT(
        "admin.workspace.rows.default", 20, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many rows an admin workspace's read answers when not told",
        "An admin workspace's agent listing another workspace's sessions, chats, agents and the like gets this many when it does not ask for a number.",
    ),
    ADMIN_WORKSPACE_PAGE_ROWS_DEFAULT(
        "admin.workspace.page.rows.default", 50, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many rows an admin page read answers when not told",
        "Reports, audit, users and the other admin pages an admin workspace's agent reads answer this many rows when it does not ask for a number.",
    ),
    ADMIN_WORKSPACE_ROWS_MOST(
        "admin.workspace.rows.most", 100, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "The most rows one admin workspace read answers",
        "An agent asking for more is given this many; the two defaults above are held to it too.",
    ),
    TEMPORARY_AGENTS_PER_CONVERSATION(
        "agent.temporary.per.conversation", 5, 0, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many agents one conversation may create",
        "An agent allowed to create agents makes temporary ones with agent_create, for the conversation it is in. Past this many, another is refused until one is dismissed. Zero lets none be created.",
    ),
    TEMPORARY_AGENTS_IDLE_HOURS(
        "agent.temporary.idle.hours", 24, 1, null, TuningSection.AGENTS, TuningUnit.HOURS,
        "How long a temporary agent outlives a quiet conversation",
        "A temporary agent belongs to the conversation that created it. Once that conversation has had nothing happen in it for this long, the agent is removed.",
    ),
    GOAL_ITERATIONS_DEFAULT(
        "goal.iterations.default", 5, 1, null, TuningSection.AGENTS, TuningUnit.TIMES,
        "How many turns a goal gets when not told",
        "A goal - /goal in a chat, or goal_start - has the agent work until a reviewer judges its condition met. This is how many of its turns are judged before it stops, when nobody says.",
    ),
    GOAL_ITERATIONS_MOST(
        "goal.iterations.most", 20, 1, null, TuningSection.AGENTS, TuningUnit.TIMES,
        "The most turns one goal may take",
        "Every turn of a goal is a full turn of the agent and a call to its reviewer, paid for like any other. A goal asking for more is refused.",
    ),
    GOAL_REVIEW_CHARS(
        "goal.review.chars", 20000, 1000, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much of a goal's work its reviewer reads",
        "The reviewer of a goal is handed the agent's answer and the conversation's scratchpads, each cut to this many characters.",
    ),
    /*
     * An Embedded skill is a page in the system turn of every request the
     * agent makes, so the total is held to a number rather than to whoever
     * marked the tenth one. Past it, the rest are cut and the agent is told to
     * load them, which is the Always arrangement and still works.
     */
    EMBEDDED_SKILLS_CHARACTERS(
        "embedded.skills.characters", 20000, 0, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much of the skills marked Embedded one agent's system turn holds",
        "An Embedded skill is written out in full in the agent's instructions. Past this many characters in all, the rest are cut, and the agent is told to load them with skill_load.",
    ),
    /*
     * A group chat's agents may @-mention each other, and two that each answer
     * the other would talk for ever on somebody's bill. Only a person's message
     * refills this; an agent answering an agent spends it.
     */
    GROUP_CHAT_AGENT_REPLIES(
        "group.chat.agent.replies", 3, 0, null, TuningSection.AGENTS, TuningUnit.TIMES,
        "How many times agents in a group chat may answer each other",
        "In a group chat an agent named with @ by another agent answers it. After a person's message, this is how many such answers may follow before the agents are left to wait for a person again. Zero lets an agent answer only people.",
    ),
    /*
     * The server saying "On it" for an agent that has not said so itself. Off until somebody asks for it: "is working"
     * beside the agent says the same thing already, and a line quoting every request was clutter in the channel (#120).
     */
    GROUP_CHAT_ACK_SECONDS(
        "group.chat.ack.seconds", 0, 0, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long an agent works in a group chat before it is said to be on it",
        "A turn that has posted nothing in the channel this long after it started gets a one-line acknowledgement from the server, as a reply to the message it is answering, naming the task where the agent started one. Zero, the default, posts nothing: the page shows that the agent is working.",
    ),
    GROUP_CHAT_CONTEXT_MESSAGES(
        "group.chat.context.messages", 60, 2, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How much of a group chat an agent reads",
        "An agent answering in a group chat is handed this many of the latest messages, and an agent deciding whether to answer a fifth of them.",
    ),
    GROUP_CHAT_FOLLOW_WAITING(
        "group.chat.follow.waiting", 5_000, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How far a page following a group chat may fall behind",
        "A page open on a group chat is handed everything that happens there. One that has not read this many is taken for gone and dropped; it reads the chat again when it reconnects.",
    ),
    SESSION_FLAGS_MOST(
        "session.flags.most", 10, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "The most flags one conversation may hold open",
        "An agent flags the conversation it is in with flag_session for Admin > Reports > Flags. Past this many open flags, another is refused until one is cleared.",
    ),
    /*
     * Generous: a clipboard takes tens of megabytes, and what keeps the copy
     * readable is the per-field limit below, not this. This is the last resort.
     */
    SESSION_TRANSCRIPT_COPY_CHARACTERS(
        "session.transcript.copy.characters", 20_000_000, 10_000, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much of a transcript Copy to clipboard copies",
        "A session's Export offers its transcript as text to copy. Past this many characters the copy stops at a whole line and says how many were left out; the download is never cut.",
    ),
    SESSION_TRANSCRIPT_COPY_FIELD_CHARACTERS(
        "session.transcript.copy.field.characters", 4_000, 200, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much of one tool call or answer Copy to clipboard keeps",
        "A tool's arguments or what it gave back that is longer is shortened in the copied transcript, saying how many characters were left out, so a file dump does not push the rest of the conversation out. The download keeps everything.",
    ),
    TOOL_SEARCHES_AT_ONCE(
        "tools.searches.at.once", 8, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many names or searches one tool_find call may carry",
        "What an agent asks for beyond this in one call is ignored.",
    ),
    /*
     * A share of the model's window rather than a size, because the windows an
     * installation runs differ by an order of magnitude. Chat 981: one svg_read
     * answer of 523,768 characters against a 262,144-token window. TurnWindow.
     */
    TOOL_RESULT_WINDOW_PERCENT(
        "tool.result.window.percent", 10, 1, 90, TuningSection.AGENTS, TuningUnit.PERCENT,
        "How much of the model's window one tool result may take",
        "A longer answer is cut to this share of the model's context window, counted at the characters a token below, and the model is told how long it was and how to read the rest. Applies to models whose window is known.",
    ),
    TURN_WINDOW_CHARS_PER_TOKEN(
        "turn.window.chars.per.token", 1, 1, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How many characters a token is counted as against the window",
        "What turns a share of the model's window into a length to cut at. One never lets a result past its share; markup and numbers come to barely more than one a token, prose to about four.",
    ),
    TURN_WINDOW_RESERVE_PERCENT(
        "turn.window.reserve.percent", 25, 5, 75, TuningSection.AGENTS, TuningUnit.PERCENT,
        "How much of the model's window a shrunk turn leaves free",
        "A turn the provider refuses as too long is summarised and cut until it fits the window less this share, which is left for the tool list, the instructions and the answer.",
    ),
    SCRATCHPADS_MOST(
        "scratchpad.pads", 50, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many scratchpads one session may open",
        "Scratchpads are an agent's working files; what they may hold in bytes is set under Scratchpads.",
    ),
    SHEET_ROWS_MOST(
        "sheet.rows.most", 200, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many rows one read of a CSV or a workbook answers",
        "An agent reading an attached sheet is handed this many rows at a time and told where the rest begin, so a large file is read in pages rather than all at once.",
    ),
    SHEET_ANSWER_CHARACTERS(
        "sheet.answer.characters", 60_000, 1_000, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much of a sheet one read hands a model",
        "A page of rows stops early once its cells come to this many characters. A model pays for every character it is handed.",
    ),
    SHEET_UNPACKED_MB(
        "sheet.unpacked.mb", 100, 1, null, TuningSection.AGENTS, TuningUnit.MB,
        "The most one part of a workbook may unpack to",
        "An .xlsx or an .ods is a zip, and a small one can unpack to gigabytes. A workbook with a part larger than this is refused rather than read.",
    ),
    /*
     * xml_query and svg_measure: questions about a large XML or SVG file whose
     * answers go into the turn instead of the file. Chat 981, a KiCad copper
     * layer read whole. See XmlCapability and SvgGeometry.
     */
    XML_MATCHES_MOST(
        "xml.matches.most", 50, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many matches one XML or SVG question lists",
        "An agent querying an XML file or measuring an SVG is handed this many nodes or rows at a time, with the total counted, and pages through the rest.",
    ),
    ZIP_MB(
        "zip.mb", 25, 1, null, TuningSection.AGENTS, TuningUnit.MB,
        "ZIP archives: the most their files may come to",
        "Unpacked with zip_extract or pdf_fromHtmlZip, or packed with zip_files. The files are held in memory while it is done, and unpacked into scratchpads, which have a budget of their own.",
    ),
    ZIP_FILES_MOST(
        "zip.files.most", 50, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "ZIP archives: how many files one may hold",
        "Unpacked with zip_extract or pdf_fromHtmlZip, or packed with zip_files; each unpacked file becomes a scratchpad.",
    ),
    MEMORY_IMPORT_MB(
        "memory.import.mb", 25, 1, null, TuningSection.AGENTS, TuningUnit.MB,
        "Memory imports: the most a file may hold",
        "A .zip or .csv imported into a memory catalog, from the Memory page or a workflow; a zip is counted as it unpacks. It is held in memory while it is read.",
    ),
    SKILL_IMPORT_MB(
        "skill.import.mb", 25, 1, null, TuningSection.AGENTS, TuningUnit.MB,
        "Skill imports: the most a file may hold",
        "A .zip, .md or .csv imported into a skill catalog from the Skills page; a zip is counted as it unpacks. It is held in memory while it is read.",
    ),
    SQLITE_ROWS_MOST(
        "sqlite.rows.most", 100, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many rows one SQLite query answers",
        "An agent querying an attached SQLite database is handed this many rows at a time and pages through the rest.",
    ),
    SQLITE_ANSWER_CHARACTERS(
        "sqlite.answer.characters", 60000, 1000, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much of a SQLite query's result one answer hands a model",
        "Rows stop being added once the answer would pass this; the agent is told to page on or to let the query count.",
    ),
    SQLITE_VALUE_CHARACTERS(
        "sqlite.value.characters", 500, 20, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much of one long value a SQLite query shows",
        "A longer text in one cell is cut to this with its length said.",
    ),
    SQLITE_QUERY_SECONDS(
        "sqlite.query.seconds", 30, 1, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long one SQLite query may run",
        "A query still running then is stopped and the agent told to let it do less.",
    ),
    XML_FILE_MB(
        "xml.file.mb", 20, 1, null, TuningSection.AGENTS, TuningUnit.MB,
        "The largest XML or SVG file an agent may query or measure",
        "A larger file is refused rather than parsed. Parsing holds the whole document in memory, several times its size.",
    ),
    XML_ATTRIBUTE_CHARACTERS(
        "xml.attribute.characters", 200, 20, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much of a long attribute or text an XML query shows",
        "A longer value, such as an SVG path's d, is cut to this with its length said, unless the agent asks for it in full.",
    ),
    SVG_GROUP_GAP_PERCENT(
        "svg.group.gap.percent", 100, 1, null, TuningSection.AGENTS, TuningUnit.PERCENT,
        "How close SVG shapes must be to be grouped, when the agent gives no gap",
        "Grouping shapes by proximity, such as pads into footprints, joins two whose edges are within this share of the shapes' median nearest-neighbour pitch.",
    ),
    PDF_SNIPPET_CHARACTERS(
        "pdf.snippet.characters", 200, 20, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much text around each PDF search match is shown",
        "A search of a PDF answers the page of each match and this much of the text around it.",
    ),
    PDF_MATCHES_MOST(
        "pdf.matches.most", 20, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many matches one PDF search lists",
        "The total is always counted; past this the agent is told how many more there are.",
    ),
    /*
     * What one pdf_read hands back before it stops at a page boundary and says
     * which page to read on from. Issue #664: it used to refuse the whole read.
     */
    PDF_READ_CHARACTERS(
        "pdf.read.characters", 200_000, 1_000, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much text one PDF read answers",
        "A read stops at the last whole page under this and says which page to read on from.",
    ),
    PDF_TEXT_DOCUMENTS(
        "pdf.text.documents", 16, 0, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many PDFs' text is kept for searching again",
        "The text of a searched PDF is kept in memory by its content, per session, so a second search does not read the file again. The least recently searched goes first; 0 keeps none.",
    ),
    PDF_LONG_PAGES(
        "pdf.long.pages", 20, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "Pages from which an attached PDF is read a part at a time",
        "An agent handed a PDF of at least this many pages is told to read it a few pages at a time and summarise each part before going on, rather than reading it whole.",
    ),
    PDF_STEP_PAGES(
        "pdf.step.pages", 5, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "Pages in one part of a long attached PDF",
        "How many pages the agent is told to read at a time from a PDF long enough to be read in parts.",
    ),
    /*
     * A time and not a length, because the patterns that never finish are
     * short: (a|a?){60}b is eleven characters. See AuthoredRegex.
     */
    REGEX_MATCH_SECONDS(
        "regex.match.seconds", 2, 1, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long one regular expression somebody wrote may take to match",
        "Watcher conditions, scratchpad searches, workflow conditions and HTTP tool rules run patterns this server did not write. One still matching after this is stopped and counts as no match; a watcher it belongs to ends and tells its agent why.",
    ),
    WATCHER_MATCH_CHARACTERS(
        "watcher.match.characters", 1_000_000, 10_000, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "The longest result a watcher's regular expression is held against",
        "A watcher whose tool answers with more than this ends, and tells its agent to point tool_result_path at the part that matters.",
    ),
    WATCHER_RESULT_CHARACTERS(
        "watcher.result.characters", 10_000, 500, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much of a watcher's result is kept and shown to its agent",
        "Each check keeps the beginning of what the tool returned, and the message that wakes the agent carries the same; the rest is cut, and the message says how much. The condition is still held against all of it.",
    ),

    CODE_RUN_SECONDS(
        "code.run.seconds", 300, 5, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long a program an agent runs with code_run may take",
        "Longer than a function's limit, because such a program may call the agent's own tools in a loop - a status per hundred orders - and every call is waited for. Past this it is stopped, and the agent is told so.",
    ),
    CODE_RUN_STATEMENTS(
        "code.run.statements", 0, 0, null, TuningSection.AGENTS, TuningUnit.MILLION_STATEMENTS,
        "How many statements a program an agent runs with code_run may execute",
        "In millions. 0 is no count at all, and the time limit above is what stops it: a program reading a large CSV runs several statements a row, and the five million functions are held to stopped one a few hundred thousand rows in, far inside its time.",
    ),
    CODE_RUN_TOOL_CALLS(
        "code.run.tool.calls", 500, 0, null, TuningSection.AGENTS, TuningUnit.TIMES,
        "How many of its tools one code_run program may call",
        "Each call past this is refused in words rather than run, so a loop that never ends stops spending somebody's API. 0 lets a program call none.",
    ),

    /* ---- Functions and HTTP ---- */

    HTTP_TIMEOUT_SECONDS(
        "http.timeout.seconds", 30, 1, null, TuningSection.CODE, TuningUnit.SECONDS,
        "How long one HTTP request from a tool may take",
        "The http_request and download tools an agent calls. A function's own orknux.http is bounded by the function's timeout instead.",
    ),
    HTTP_BODY_CHARACTERS(
        "http.body.characters", 200_000, 1_000, null, TuningSection.CODE, TuningUnit.CHARACTERS,
        "How much of an HTTP answer a tool hands a model",
        "The rest is cut. A model pays for every character it is handed, so this is a cost as much as a size.",
    ),
    HTTP_DOWNLOAD_MB(
        "http.download.mb", 5, 1, null, TuningSection.CODE, TuningUnit.MB,
        "The largest file a tool may download",
        "What the download tool fetches is kept in the session's store; anything larger is refused before it is kept.",
    ),
    PICTURE_URL_MB(
        "picture.url.mb", 5, 1, null, TuningSection.CODE, TuningUnit.MB,
        "The largest picture an agent may fetch from an address to look at",
        "picture_view given an image's address fetches it into the session's store and shows it; a larger answer is refused as it is read, and nothing of it is kept.",
    ),
    SEARCH_RESULTS_MOST(
        "search.results.most", 20, 1, null, TuningSection.CODE, TuningUnit.ITEMS,
        "The most results one web search may ask for",
        "An agent asking for more is given this many.",
    ),
    SEARCH_TIMEOUT_SECONDS(
        "search.timeout.seconds", 20, 1, null, TuningSection.CODE, TuningUnit.SECONDS,
        "How long one web search may take",
        "Counted for the search provider's answer, not for reading the pages it names.",
    ),
    // A share of the heap, and the rest of the server has to live in what is left: 90 leaves it a tenth.
    LARGE_FILES_HEAP_PERCENT(
        ExecutionKnob.LARGE_FILES_HEAP_PERCENT, TuningSection.CODE, TuningUnit.PERCENT,
        "Large files' share of the heap",
        "How much of the server's memory large files may use at once. A file that code_run or a plugin reads, or that orkbox_import puts into a box, takes several times its size in memory while it is in use. When the next one would go past this share, it waits for room and is then refused with a message - instead of the server running out of memory and stopping every chat and run. Raise it to let bigger files through; lower it to keep more memory for everything else.",
    ),
    LARGE_FILES_WAIT_SECONDS(
        ExecutionKnob.LARGE_FILES_WAIT_SECONDS, TuningSection.CODE, TuningUnit.SECONDS,
        "How long a large file waits for room in memory",
        "When other large files are using the share above, the next one waits this long for them to finish. After that it is refused, saying the server is busy with other large files; asking again later can work.",
    ),
    SCRIPT_TIMEOUT_MILLIS(
        ExecutionKnob.SCRIPT_TIMEOUT_MILLIS, TuningSection.CODE, TuningUnit.MILLISECONDS,
        "How long a function or tool may run",
        "A workspace's function or tool, written in JavaScript or Python, is stopped after this long and the run says so. A function or tool with a timeout of its own, or a workspace default, uses that instead. Starts from ORKNUX_SCRIPT_TIMEOUT_MILLIS.",
    ),
    SCRIPT_STATEMENT_LIMIT(
        ExecutionKnob.SCRIPT_STATEMENT_LIMIT, TuningSection.CODE, TuningUnit.STATEMENTS,
        "How many statements a function or tool may execute",
        "What catches a loop that never ends. A program that walks a large file runs several statements per row, so a big file can reach this long before it is slow. code_run has its own setting. Starts from ORKNUX_SCRIPT_STATEMENT_LIMIT.",
    ),
    PLUGIN_STATEMENT_LIMIT(
        ExecutionKnob.PLUGIN_STATEMENT_LIMIT, TuningSection.CODE, TuningUnit.STATEMENTS,
        "How many statements a plugin call may execute",
        "Larger than a function's: a plugin is a whole bundle, and loading it is more work than calling one function. Starts from ORKNUX_PLUGIN_STATEMENT_LIMIT.",
    ),
    SCRIPT_LOG_LINES(
        ExecutionKnob.SCRIPT_LOG_LINES, TuningSection.CODE, TuningUnit.LINES,
        "How many lines one function call may log back",
        "The lines are handed back with the answer and shown on the run; past this many they still reach the server's log but no longer travel with the result.",
    ),

    /* ---- Commands from the chat ---- */

    COMMAND_TIMEOUT_SECONDS(
        "command.timeout.seconds", 600, 1, null, TuningSection.COMMANDS, TuningUnit.SECONDS,
        "How long a command run from the chat may take",
        "A command run with the Run button on a chat answer is stopped after this long. An elevated one counts the time the administrator prompt waits for an answer. Its output stays readable for as long again after it ends.",
    ),
    COMMAND_OUTPUT_CHARACTERS(
        "command.output.characters", 200_000, 1_000, null, TuningSection.COMMANDS, TuningUnit.CHARACTERS,
        "How much of a command's output is kept",
        "What a command run from the chat prints past this is dropped, and the page says it was cut. The command runs on regardless.",
    ),
    /* ---- Pictures and speech ---- */

    STEP_PICTURES_MOST(
        "pictures.per.run", 20, 0, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many pictures one workflow run or task may draw",
        "Drawing is the most expensive call there is. Zero refuses every drawing.",
    ),
    STEP_SPEECHES_MOST(
        "speeches.per.run", 20, 0, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many times one workflow run may speak",
        "Each is a call to a speech model. Zero refuses every one.",
    ),
    /*
     * The pace for somebody who has not picked one in voice mode, which is
     * kept in their browser. A hundred is the reader's ordinary pace and is
     * not sent at all, so a reader that knows no speed is asked as before.
     * 25 to 400 is the range the speech endpoint takes (SpeechAPI holds every
     * speed to it), so a ceiling here is the provider's and not a guess.
     */
    SPEECH_SPEED_PERCENT(
        "speech.speed.percent", 100, 25, 400, TuningSection.MEDIA, TuningUnit.PERCENT,
        "How fast answers are read aloud",
        "For whoever has not chosen a speed in voice mode; 100 is the speech model's own pace.",
    ),
    /*
     * Its own limit beside the attachment cap because the attachment is kept
     * once and this is sent: as base64, a third larger, on every round of the
     * turn it came with. Twenty is under the attachment cap's default of
     * twenty-five, so a fresh installation refuses no sound it accepted as a
     * file for any reason but this one.
     */
    CHAT_AUDIO_MAX_MB(
        "chat.audio.max.mb", 20, 1, null, TuningSection.MEDIA, TuningUnit.MB,
        "The largest sound a chat message may send to a model",
        "An mp3, wav or flac goes to a model that takes audio as itself, in base64 on every round of its turn; a larger one is refused before the model is asked.",
    ),
    /*
     * Counted in notes rather than bytes because the notes are what the answer
     * is made of: a minute of piano is a thousand of them, and a model pays for
     * every line.
     */
    MIDI_READ_NOTES(
        "midi.read.notes", 2000, 10, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many notes midi_read lists from one file",
        "Past this many the answer stops listing them and says how many more there were; the tracks, tempo and time signature are still given whole.",
    ),
    /*
     * Counted in the length of the music rather than the time it takes,
     * because the length is known before anything is synthesised: a file
     * longer than this is refused up front, not after a minute of CPU.
     */
    MIDI_RENDER_LONGEST_SECONDS(
        "midi.render.longest.seconds", 300, 1, null, TuningSection.MEDIA, TuningUnit.SECONDS,
        "The longest piece midi_render turns into sound",
        "A MIDI file that plays for longer is refused before anything is synthesised; the sound it would make is kept whole in the session, so this also bounds its size.",
    ),
    /*
     * At most 48 kHz because the MP3 the same render may be asked for carries
     * nothing higher, and a rate one format refuses is a setting that works
     * for FLAC and fails for MP3.
     */
    MIDI_RENDER_SAMPLE_RATE(
        "midi.render.sample.rate", 44100, 8000, 48000, TuningSection.MEDIA, TuningUnit.HERTZ,
        "The sample rate midi_render synthesises at",
        "Every format is rendered at this rate, in stereo: 44100 is a CD's, 48000 a video's, and lower makes smaller files that sound duller.",
    ),
    /* 320 kbit/s is the highest bitrate an MP3 has. */
    MIDI_RENDER_MP3_KBITS(
        "midi.render.mp3.kbits", 192, 32, 320, TuningSection.MEDIA, TuningUnit.KILOBITS_PER_SECOND,
        "The bitrate of an MP3 midi_render encodes",
        "Higher is closer to the FLAC and larger; FLAC and WAV are lossless and take no bitrate.",
    ),
    /*
     * Counted in elements because that is what a model drawing one adds, and
     * what the editor draws one by one: a wireframe the browser can no longer
     * move around in is lost work, however few bytes it is.
     */
    WIREFRAME_ELEMENTS_MOST(
        "wireframe.elements.most", 2000, 10, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many elements one wireframe may hold",
        "A save, from the editor or from a model drawing in it, that would leave more is refused and says how many there were.",
    ),
    /*
     * Counted in characters because that is what a model pays for: the page
     * orknux_wireframe_html hands back is read in full, and a drawing of
     * thousands of elements is a page of hundreds of thousands. Past this the
     * answer carries the link to the page and not the page.
     */
    WIREFRAME_HTML_INLINE_CHARACTERS(
        "wireframe.html.inline.characters", 100_000, 1_000, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How long a wireframe's HTML may be and still be handed to a model",
        "A longer page is answered with the link to download it instead of the page itself.",
    ),
    /*
     * Counted in pixels because that is what a chat has room for: the picture
     * of a wireframe an agent drew is put in the conversation beside its link,
     * drawn at twice its own size for sharpness and never wider than this.
     * Its ceiling, and the diagram's and the document's below, is the
     * renderer's own widest picture: past it the renderer refuses, and the
     * picture would silently not be drawn.
     */
    WIREFRAME_PICTURE_PIXELS(
        "wireframe.picture.pixels", 1600, 200, SvgRenderer.MOST_WIDTH, TuningSection.MEDIA, TuningUnit.PIXELS,
        "How wide the picture of a wireframe an agent drew may be",
        "The picture put in a chat beside the wireframe's link; a wider drawing is scaled down to this.",
    ),
    /*
     * Counted in filled cells because that is what the server works out on
     * every edit: each one is a cell POI builds and, for a formula, evaluates,
     * and the editor waits on that answer to draw its values. Empty cells are
     * not kept, so a sparse sheet reaching far across costs nothing.
     */
    SHEET_CELLS_MOST(
        "sheet.cells.most", 50_000, 100, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many filled cells one sheet may hold",
        "A save or an import, from the editor or from a model writing in it, that would leave more is refused and says how many there were.",
    ),
    SHEET_IMPORT_MB(
        "sheet.import.mb", 25, 1, null, TuningSection.MEDIA, TuningUnit.MB,
        "How large a file a sheet is made from",
        "A larger .xlsx, .xls, .ods or .csv is refused by Import, which says how large it was.",
    ),
    /*
     * Diagrams, in Explore. The notes are where a diagram keeps what its boxes
     * cannot say, and are what an agent reads a node for - long enough for a
     * paragraph or two by default, held to a number so one node cannot hold a
     * manual. Checked on every save, from the editor and the tools alike.
     */
    DIAGRAM_NOTE_CHARACTERS(
        "diagram.note.characters", 5_000, 100, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How long a diagram node's notes may be",
        "A save, from the editor or from an agent, with longer notes on a node is refused and names the node.",
    ),
    /*
     * A label trims rather than refuses: a note shape keeps its text in its
     * label, and a save refused while somebody types loses more than a tail.
     */
    DIAGRAM_LABEL_CHARACTERS(
        "diagram.label.characters", 5_000, 100, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How long a diagram shape's or line's text may be",
        "A save, from the editor or from an agent, keeps this much of a longer one and drops the rest.",
    ),
    /*
     * What a code or a Jira shape keeps of what it read - the lines of a file,
     * an issue as JSON. A diagram draws a stretch of a file, not a file.
     */
    DIAGRAM_SOURCE_CHARACTERS(
        "diagram.source.characters", 20_000, 1_000, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How much a diagram's code or Jira shape keeps of what it read",
        "Code past this is cut off at the end of the shape; read fewer lines with #L10-L40 on its address.",
    ),
    DIAGRAM_DESCRIPTION_CHARACTERS(
        "diagram.description.characters", 2_000, 100, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How long a diagram's description may be",
        "A longer one is refused, from the editor and from an agent alike.",
    ),
    DIAGRAM_ITEMS_MOST(
        "diagram.items.most", 2_000, 10, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many nodes and connections one diagram may hold",
        "A save that would leave more is refused and says how many there were.",
    ),
    DIAGRAM_SEARCH_HITS(
        "diagram.search.hits", 20, 1, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many hits a diagram search answers with",
        "The best matches first; an agent searching for more narrows its words.",
    ),
    /*
     * What orknux_diagram shows of each node's notes. The whole diagram is read
     * at once, and a hundred nodes with full notes is a book; the node tool
     * gives one node's notes whole.
     */
    DIAGRAM_NOTES_SHOWN_CHARACTERS(
        "diagram.notes.shown.characters", 200, 0, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How much of each node's notes a whole diagram read shows",
        "Notes past this are cut and marked; reading one node gives its notes whole.",
    ),
    DIAGRAM_PICTURE_PIXELS(
        "diagram.picture.pixels", 1600, 200, SvgRenderer.MOST_WIDTH, TuningSection.MEDIA, TuningUnit.PIXELS,
        "How wide the picture of a diagram may be",
        "The picture put in a chat beside the diagram's link, and the PNG and PDF an agent exports; a wider drawing is scaled down to this.",
    ),
    /*
     * A diagram's history, kept by count as a document's is and for the same
     * reason: the editor saves as it is drawn in, and each version is a whole
     * copy of the drawing.
     */
    /*
     * How often an editor's visit keeps a version while it goes on. The editor
     * saves as it is drawn in, so a version per save would be a version per
     * keystroke, and one per visit left an hour's work one step deep: a person
     * could not go back to where they were twenty minutes ago.
     */
    DIAGRAM_VERSION_MINUTES(
        "diagram.version.minutes", 5, 1, null, TuningSection.MEDIA, TuningUnit.MINUTES,
        "How often a diagram being edited keeps a version",
        "While somebody edits a diagram, a version is kept at most this often, so their work can be rolled back to any point in it; each chat turn and each agent's change keeps one of its own.",
    ),
    DIAGRAM_VERSIONS_KEPT(
        "diagram.versions.kept", 50, 0, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many versions of each diagram are kept",
        "The oldest go first as a save adds one; 0 keeps them all. The days component history is kept for do not apply to diagrams.",
    ),

    /*
     * Design's Documents page. Counted in the characters of the stored content
     * because that is what is sent whole on every save and read whole by every
     * export: a document past this is one the editor and a PDF take too long over.
     */
    DOCUMENT_CHARACTERS_MOST(
        "document.characters.most", 2_000_000, 10_000, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How long one document's stored content may be",
        "A save, from the editor or from a model writing in it, that would make it longer is refused and says how long it was.",
    ),
    /*
     * Counted in characters because that is what a model pays for: the
     * Markdown orknux_document hands back is read in full. Past this the
     * answer carries the first part and says the rest is there.
     */
    DOCUMENT_MARKDOWN_INLINE_CHARACTERS(
        "document.markdown.inline.characters", 100_000, 1_000, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How much of a document's Markdown is handed to a model",
        "A longer document is handed over cut at this length, with a note saying how long it is.",
    ),
    /*
     * Counted in characters because that is what the diff compares, word by
     * word, on every rewrite of blocks holding a colour or a highlight: the
     * text replaced, and the text replacing it, each held to this.
     */
    DOCUMENT_MARKS_CARRY_CHARACTERS(
        "document.marks.carry.characters", 20_000, 0, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How much rewritten text keeps its colours and highlights",
        "When a model rewrites more than this, colours and highlights it did not write back are not carried over, and the highlights lost are named in its answer.",
    ),
    /*
     * Counted in pixels because a drawing in SVG has no size of its own worth
     * keeping: it is laid out as pixels this wide to be a picture in a page.
     */
    DOCUMENT_SVG_PIXELS(
        "document.svg.pixels", 1600, 200, SvgRenderer.MOST_WIDTH, TuningSection.MEDIA, TuningUnit.PIXELS,
        "How wide an SVG put in a document is drawn",
        "A drawing an agent hands over as SVG is kept as a picture this many pixels wide.",
    ),
    /*
     * The editor's Import. Counted in megabytes because what arrives is a
     * file, read whole into memory to be converted; a picture it carries is
     * then held to the installation's attachment size as a pasted one is.
     */
    DOCUMENT_IMPORT_MB(
        "document.import.mb", 25, 1, null, TuningSection.MEDIA, TuningUnit.MB,
        "How large a file a document imports",
        "A larger file is refused by the editor's Import, which says how large it was.",
    ),
    DOCUMENT_IMPORT_PICTURES_MOST(
        "document.import.pictures.most", 200, 0, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many pictures one import keeps",
        "Past it the file's other pictures are left out and counted; its words still come in.",
    ),
    /*
     * A table in a PDF is a guess: ruling lines or words lined up in columns.
     * These say how sure the guess has to be before the words become a table
     * rather than the paragraphs they were before, and the safe side is the
     * paragraphs - a table invented out of prose is worse than one missed.
     */
    DOCUMENT_IMPORT_TABLE_ROWS_LEAST(
        "document.import.table.rows.least", 2, 2, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many rows a table read from a PDF has at least",
        "Fewer, and its words come in as paragraphs.",
    ),
    DOCUMENT_IMPORT_TABLE_COLUMNS_LEAST(
        "document.import.table.columns.least", 2, 2, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many columns a table read from a PDF has at least",
        "Fewer, and its words come in as paragraphs.",
    ),
    DOCUMENT_IMPORT_TABLE_COLUMN_GAP_PERCENT(
        "document.import.table.column.gap.percent", 150, 50, null, TuningSection.MEDIA, TuningUnit.PERCENT,
        "How wide a gap between words in a PDF, against their type size, starts a column",
        "Only for a table with no ruling lines; a narrower gap is a space between words.",
    ),
    DOCUMENT_IMPORT_TABLE_ROWS_FULL_PERCENT(
        "document.import.table.rows.full.percent", 75, 1, 100, TuningSection.MEDIA, TuningUnit.PERCENT,
        "How many rows of an unruled table in a PDF have a word in every column",
        "Fewer, and the lines come in as paragraphs.",
    ),
    DOCUMENT_IMPORT_TABLE_CELL_CHARACTERS(
        "document.import.table.cell.characters", 30, 1, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How long the cells of an unruled table in a PDF are on average, at most",
        "Longer, and the lines are read as columns of prose, not as a table.",
    ),
    /*
     * A list in a PDF is lines opening with a bullet or a number, and a line
     * of prose may open with either; one such line is a list only when its
     * lines hang at its words or its bullet is drawn, and otherwise when
     * there are this many in a row.
     */
    DOCUMENT_IMPORT_LIST_ITEMS_LEAST(
        "document.import.list.items.least", 2, 1, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many items in a row a list read from a PDF has at least",
        "Fewer, and a line opening with a dash or a number stays in its paragraph.",
    ),
    /*
     * Counted in characters because that is what the completion model reads on
     * every pause in the typing: the text before the caret, cut to this, and a
     * quarter as much after it.
     */
    GRAMMAR_SERVER_TIMEOUT_SECONDS(
        "grammar.server.timeout.seconds", 15, 1, null, TuningSection.MEDIA, TuningUnit.SECONDS,
        "How long a LanguageTool server has to check a paragraph",
        "Only where Admin Settings names a LanguageTool server; the checker built into the server has no wait. Past it the editor says the server did not answer.",
    ),
    DOCUMENT_COMPLETION_CONTEXT_CHARACTERS(
        "document.completion.context.characters", 2_000, 100, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How much of a document the inline suggestion reads",
        "The text before the caret is cut to this many characters, and the text after it to a quarter as many.",
    ),
    /*
     * The chats down the right of the document, wireframe and diagram
     * editors take files as well as words: a text file, a PDF or a sheet is
     * handed to the model as its text, which is counted against this.
     */
    EDITOR_CHAT_FILE_CHARACTERS(
        "editor.chat.file.characters", 100_000, 1_000, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How much of the files on one editor chat message a model reads",
        "Counted across every file sent with one message in the document, wireframe or diagram chat; the text past it is left out and the model is told so.",
    ),
    /*
     * The document editor's grammar check. Asked of the paragraphs changed
     * once the typing has paused this long, and never of more text than the
     * second at once: LanguageTool's time grows with the text.
     */
    GRAMMAR_PAUSE_MILLIS(
        "grammar.pause.millis", 800, 100, null, TuningSection.MEDIA, TuningUnit.MILLISECONDS,
        "How long the typing pauses before grammar is checked",
        "Only the paragraphs changed since the last check are sent.",
    ),
    GRAMMAR_TEXT_MOST(
        "grammar.text.most", 20_000, 1_000, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How much text one grammar check takes",
        "A longer paragraph is not checked; the editor sends paragraphs one request each.",
    ),
    DOCUMENT_SEARCH_RESULTS(
        "document.search.results", 20, 1, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many documents a search answers",
        "Quick actions and orknux_search_documents list at most this many, names that match first.",
    ),
    /*
     * The editor's Translate. Counted in characters because that is what the
     * chat model is sent and paid for: the selection whole - refused past the
     * first - and the text either side of it cut to the second.
     */
    DOCUMENT_SELECTION_CHARACTERS(
        "document.selection.characters", 8_000, 100, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How much selected text Translate sends a model",
        "A longer selection is refused and says how long it was.",
    ),
    DOCUMENT_SELECTION_CONTEXT_CHARACTERS(
        "document.selection.context.characters", 600, 0, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How much text around a selection Translate sends",
        "The text before the selection and the text after it are each cut to this, so a word is translated as the document means it.",
    ),
    DOCUMENT_SNIPPET_CHARACTERS(
        "document.snippet.characters", 160, 40, null, TuningSection.MEDIA, TuningUnit.CHARACTERS,
        "How much of a document a search shows around a match",
        "Also how much of a document's start the Documents list shows under its name.",
    ),
    /*
     * A document's history. Counted in versions rather than days, because a
     * document is saved far more often than a function and is still worth
     * going back on long after: each version is a whole copy of its content,
     * so this is what decides how large a document's history gets.
     */
    DOCUMENT_VERSIONS_KEPT(
        "document.versions.kept", 50, 0, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many versions of each document are kept",
        "The oldest go first as a save adds one; 0 keeps them all. The days component history is kept for do not apply to documents.",
    ),

    /*
     * Design's Videos page. Issue #658. A video is a job its backend runs for
     * minutes, so how many run at once, how often each is asked about, how
     * long it may take and how large a file is kept are the four numbers that
     * decide what it costs.
     */
    VIDEOS_AT_ONCE(
        "videos.at.once", 1, 1, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many videos are made at once",
        "Videos asked for in Design wait their turn past this many. A local video server makes one at a time however many it is sent.",
    ),
    VIDEO_POLL_SECONDS(
        "video.poll.seconds", 5, 1, null, TuningSection.MEDIA, TuningUnit.SECONDS,
        "How often a video being made is asked about",
        "Each ask is one request to the video's server; the page's progress moves this often.",
    ),
    VIDEO_LONGEST_MINUTES(
        "video.longest.minutes", 120, 1, null, TuningSection.MEDIA, TuningUnit.MINUTES,
        "How long one video may take",
        "A video still not made after this is given up on, and said to have failed.",
    ),
    VIDEO_MAX_MB(
        "video.max.mb", 200, 1, null, TuningSection.MEDIA, TuningUnit.MB,
        "The largest video kept",
        "A video larger than this is not collected from its server, and is said to have failed.",
    ),

    /*
     * A video made larger: its frames go to an upscale model's WebUI a batch at
     * a time, and the result may be no larger than this on its longer side -
     * four times a 1280-wide video is 5120, which no browser plays smoothly and
     * H.264 as written here does not take.
     */
    VIDEO_UPSCALE_BATCH_FRAMES(
        "video.upscale.batch.frames", 8, 1, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "Most frames sent in one upscale call",
        "A video's frames go to the upscale model's server this many at a time. More is fewer calls and a larger request each; the progress moves once a batch.",
    ),
    VIDEO_UPSCALE_MAX_PIXELS(
        "video.upscale.max.pixels", 3840, 64, null, TuningSection.MEDIA, TuningUnit.PIXELS,
        "The longest side of an upscaled video",
        "An upscale that would make a video longer than this on either side is refused before it starts.",
    ),

    /*
     * A video exported as a GIF, an MP4 or an MKV from the video editor: the
     * conversion runs while the person waits, so it has a time limit and a
     * size limit, and a GIF - a picture per frame, 256 colours each - has a
     * rate and a width of its own, because at a video's it is tens of
     * megabytes for a few seconds. Fifty a second is a GIF's own ceiling: a
     * frame's delay is counted in hundredths, and browsers slow anything
     * shorter than two of them to a tenth of a second.
     */
    VIDEO_EXPORT_GIF_FPS(
        "video.export.gif.fps", 15, 1, 50, TuningSection.MEDIA, TuningUnit.ITEMS,
        "Most frames a second in a GIF export",
        "A video at a faster rate is exported as a GIF at this one; a slower one keeps its own.",
    ),
    VIDEO_EXPORT_GIF_WIDTH(
        "video.export.gif.width", 480, 16, null, TuningSection.MEDIA, TuningUnit.PIXELS,
        "The widest a GIF export is",
        "A wider video is made this wide as a GIF, at the same shape; a narrower one keeps its own size.",
    ),
    VIDEO_EXPORT_MAX_MB(
        "video.export.max.mb", 200, 1, null, TuningSection.MEDIA, TuningUnit.MB,
        "The largest video export",
        "An export that comes to more than this is stopped and refused.",
    ),
    VIDEO_EXPORT_SECONDS(
        "video.export.seconds", 300, 5, null, TuningSection.MEDIA, TuningUnit.SECONDS,
        "How long one video export may take",
        "An export still converting after this is stopped and refused.",
    ),
    VIDEO_EXPORT_KEPT(
        "video.export.kept", 8, 0, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many video exports are kept to hand out again",
        "The newest exports are kept in the server's temporary directory, so the same video asked for again in the same format is not converted twice. Zero keeps none.",
    ),

    /*
     * Where the image editor's brush starts, in the picture's own pixels -
     * somebody painting chooses their own. Issue #637.
     */
    IMAGE_BRUSH_PIXELS(
        "images.brush.pixels", 12, 1, null, TuningSection.MEDIA, TuningUnit.PIXELS,
        "How wide the image editor's brush starts",
        "In the picture's own pixels, so zooming does not change it. Whoever paints can choose another width.",
    ),
    /*
     * Where the image editor's brush's opacity starts, and how hard a soft
     * tip's edge is - whoever paints moves both on the brush's bar. The marker
     * starts at an opacity of its own, since a marker is see-through by what
     * it is: at the brush's 100 it would be a square tip by another name.
     */
    IMAGE_BRUSH_OPACITY_PERCENT(
        "images.brush.opacity.percent", 100, 1, 100, TuningSection.MEDIA, TuningUnit.PERCENT,
        "How opaque the image editor's brush starts",
        "Every tip but the marker starts here. Whoever paints can choose another.",
    ),
    IMAGE_BRUSH_HARDNESS_PERCENT(
        "images.brush.hardness.percent", 50, 0, 100, TuningSection.MEDIA, TuningUnit.PERCENT,
        "How hard the soft brush's edge starts",
        "The soft tip and the eraser fade across what is left of their width; zero fades across half of it. Whoever paints can choose another.",
    ),
    IMAGE_MARKER_OPACITY_PERCENT(
        "images.marker.opacity.percent", 50, 1, 100, TuningSection.MEDIA, TuningUnit.PERCENT,
        "How opaque the image editor's marker starts",
        "A marker's strokes are see-through, and darken what they cross. Whoever paints can choose another.",
    ),
    /*
     * Where the image editor's selective blur starts, in the picture's own
     * pixels; whoever blurs chooses their own up to the most here. 254 is the
     * most the stack blur it draws with takes. Issue #636.
     */
    IMAGE_BLUR_PIXELS(
        "images.blur.pixels", 12, 1, 254, TuningSection.MEDIA, TuningUnit.PIXELS,
        "How strongly the image editor's blur starts",
        "The blur's radius in the picture's own pixels. Whoever blurs can choose another, up to the most this may be set to.",
    ),
    /*
     * How far a selective blur fades out inside its selection's edge, in the
     * picture's own pixels, to start with: 0 stops the blur hard at the edge,
     * as it always did, so an installation that changes nothing blurs as before.
     */
    IMAGE_BLUR_FALLOFF_PIXELS(
        "images.blur.falloff.pixels", 0, 0, null, TuningSection.MEDIA, TuningUnit.PIXELS,
        "How far the image editor's blur fades at its edge",
        "Inside a rectangle or lasso, the blur weakens towards the edge across this many of the picture's own pixels. Zero is a hard edge. Whoever blurs can choose another.",
    ),
    /*
     * How far the edge of a Magic edit's selection is softened when the change
     * is laid over the picture, in its own pixels. The right width depends on
     * the picture and the change, so this is where the form starts and not a
     * rule. Issue #638.
     */
    IMAGE_FEATHER_PIXELS(
        "images.feather.pixels", 8, 0, null, TuningSection.MEDIA, TuningUnit.PIXELS,
        "How far a Magic edit's edge is feathered",
        "The redrawn part blends into the picture across about this many of its own pixels either side of the selection's edge. Zero is a hard edge. Whoever edits can choose another.",
    ),
    /*
     * How many layers a picture keeps over it in the image editor. Each is a
     * PNG the picture's size, kept with every version of it until Save or
     * Discard, so this is what bounds the disk one picture can take.
     */
    IMAGE_LAYERS_MOST(
        "images.layers.most", 32, 1, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many layers a picture may keep",
        "Over the picture itself, in the image editor. Each is a picture the same size, kept with every unsaved version, so more layers take more disk.",
    ),
    /*
     * How long a picture being drawn has left, in the image editor. A Stable
     * Diffusion WebUI says how far it is and how long it reckons is left, and is
     * asked this often while it draws; every other server says nothing, and the
     * time left is then measured off the same model's newest pictures of the
     * same kind - or not said at all, where there are too few of them.
     */
    IMAGE_PROGRESS_POLL_SECONDS(
        "images.progress.poll.seconds", 2, 1, null, TuningSection.MEDIA, TuningUnit.SECONDS,
        "How often a picture being drawn is asked about",
        "Only a Stable Diffusion WebUI says how far it is. Each ask is one request to it, and the image editor's time left moves this often.",
    ),
    IMAGE_ESTIMATE_JOBS(
        "images.estimate.jobs", 10, 1, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many of a model's newest pictures a time left looks at",
        "Where a model's server says nothing of its progress, the time left is the middle of how long these took, less the time taken so far.",
    ),
    IMAGE_ESTIMATE_LEAST(
        "images.estimate.least", 3, 1, null, TuningSection.MEDIA, TuningUnit.ITEMS,
        "How many timed pictures a time left needs",
        "Fewer drawn by the same model in the same way, and the image editor says only how long it has taken.",
    ),

    /* ---- Workflows and triggers ---- */

    ACTION_RETRY_SECONDS(
        "action.retry.seconds", 30, 1, null, TuningSection.WORKFLOWS, TuningUnit.SECONDS,
        "How often a waiting action asks again",
        "An action that waits for something - a reply, a condition - asks again this often when it does not say for itself.",
    ),
    ACTION_WAIT_SECONDS(
        "action.wait.seconds", 3600, 1, null, TuningSection.WORKFLOWS, TuningUnit.SECONDS,
        "How long a waiting action waits when it does not say",
        "Written onto a condition action when it is saved without a timeout of its own; an action saved earlier keeps what it was given.",
    ),
    TRIGGER_REMEMBER_MINUTES(
        "trigger.remember.minutes", 10, 1, null, TuningSection.WORKFLOWS, TuningUnit.MINUTES,
        "How long a trigger remembers an event it ran on",
        "The same message arriving twice - a retry, a second listener - starts one run, not two, within this time.",
    ),
    TRIGGER_REMEMBERED(
        "trigger.remembered", 5_000, 100, null, TuningSection.WORKFLOWS, TuningUnit.ITEMS,
        "How many events a trigger remembers",
        "The oldest is forgotten first once this many are held.",
    ),
    AUTOMATION_CHAIN_MOST(
        "automation.chain.most", 3, 1, null, TuningSection.WORKFLOWS, TuningUnit.TIMES,
        "How many automations may fire one after another",
        "A change made by an automation's own run can fire other rules, never the same one again; past this many in a chain nothing more fires and the history says so.",
    ),
    AUTOMATION_SAME_ISSUE_PER_MINUTE(
        "automation.same.issue.per.minute", 10, 1, null, TuningSection.WORKFLOWS, TuningUnit.TIMES,
        "How often one rule may fire for one issue in a minute",
        "A run on another thread cannot be marked as the rule's own, so a rule that keeps firing for the same issue is stopped here and the history says so.",
    ),
    NODE_REPEATS_MOST(
        ExecutionKnob.NODE_REPEATS_MOST, TuningSection.WORKFLOWS, TuningUnit.TIMES,
        "The most times one node may repeat in a run",
        "A node set to repeat more often is saved at this many, and a run already holding a higher number stops here.",
    ),
    NODE_TIMEOUT_MOST_SECONDS(
        ExecutionKnob.NODE_TIMEOUT_MOST_SECONDS, TuningSection.WORKFLOWS, TuningUnit.SECONDS,
        "The longest timeout a node may be given",
        "A node given a longer one is saved at this, and a run already holding a longer one is held to it.",
    ),
    SCHEDULES_PER_TICK(
        "schedules.per.tick", 60, 1, null, TuningSection.WORKFLOWS, TuningUnit.ITEMS,
        "How many runs one schedule may start in one tick",
        "A schedule finer than the tick starts every occurrence that came due since the last one; past this many in one round the rest are dropped and a warning is logged.",
    ),
    RESEARCH_DOCUMENT_CHARACTERS(
        "research.document.characters", 200_000, 1_000, null, TuningSection.WORKFLOWS, TuningUnit.CHARACTERS,
        "How much of the chosen documents a research is handed",
        "Counted across every document included in one research; the text past it is left out and the research is told so.",
    ),
    RESEARCH_SOURCES_MOST(
        "research.sources.most", 100, 1, null, TuningSection.WORKFLOWS, TuningUnit.ITEMS,
        "The most sources one research may read",
        "Whatever a mode's workflow asks for; each source read is a model call, so this bounds what one research costs.",
    ),
    RESEARCH_PAGE_CHARACTERS(
        "research.page.characters", 20_000, 1_000, null, TuningSection.WORKFLOWS, TuningUnit.CHARACTERS,
        "How much of one page a research reads",
        "One web page, or one page of a document; the rest is not read. The research's own pages-per-source decides how many.",
    ),
    /*
     * Written onto workflow nodes, whose own retry policy is ten attempts and an
     * hour's wait at most (WorkflowGraphAPI's MAX_ATTEMPTS and
     * MAX_BACKOFF_SECONDS): a higher number here would be cut the first time the
     * workflow is saved, so these two keep that ceiling.
     */
    RESEARCH_STEP_RETRIES(
        "research.step.retries", 2, 0, 9, TuningSection.WORKFLOWS, TuningUnit.TIMES,
        "How many times a research mode's step is tried again",
        "Written on every step of the research modes' workflows when they are made, as each node's retry policy; a step that failed in a way that could come out differently is tried again this many times. A workflow already made keeps what its nodes say.",
    ),
    RESEARCH_STEP_RETRY_SECONDS(
        "research.step.retry.seconds", 10, 0, 3600, TuningSection.WORKFLOWS, TuningUnit.SECONDS,
        "How long a research mode's step waits before trying again",
        "Written on the research modes' steps with the number of tries, as the wait before each one.",
    ),
    RESEARCH_IMAGES_MOST(
        "research.images.most", 6, 1, null, TuningSection.WORKFLOWS, TuningUnit.ITEMS,
        "The most images one research keeps",
        "Only for a research started with Include images; it stops looking once it has this many, and each one is kept on the Artifacts page.",
    ),
    RESEARCH_IMAGE_MB(
        "research.image.mb", 2, 1, null, TuningSection.WORKFLOWS, TuningUnit.MB,
        "The largest image a research keeps",
        "An image larger than this is skipped rather than kept or laid out in the report; never more than the largest file a tool may download.",
    ),
    RESEARCH_RESUME_AFTER_RESTART(
        "research.resume.after.restart", 2, 0, null, TuningSection.WORKFLOWS, TuningUnit.TIMES,
        "How many times a research step a restart cut short is run again",
        "Plan, Gather, Deepen and Write change nothing outside the research, so one a server restart cut short is run again when the server is back; 0 fails it, to be restarted from its page. Save is never run again.",
    ),
    RESEARCH_REVIEW_ROUNDS(
        "research.review.rounds", 1, 1, null, TuningSection.WORKFLOWS, TuningUnit.TIMES,
        "How many rounds of review a research gets",
        "For a research started with Review: the reviewer reads the report and the writer revises it where asked, at most this many times, before it is saved. A workspace may set its own number.",
    ),
    RESEARCH_FOLLOW_UPS(
        "research.followups", 5, 0, null, TuningSection.WORKFLOWS, TuningUnit.ITEMS,
        "How many follow-up questions a finished research suggests",
        "Each one starts a research of its own when clicked; 0 suggests none and asks the model nothing. A workspace, and the start form, may say otherwise.",
    ),
    RESEARCH_FOLLOW_UPS_TOKENS(
        "research.followups.tokens", 400, 50, null, TuningSection.WORKFLOWS, TuningUnit.TOKENS,
        "How long a research's follow-up questions may be in all",
        "The most the model may write when it is asked for them, with its thinking off.",
    ),
    RESEARCH_ESTIMATE_RUNS(
        "research.estimate.runs", 3, 1, null, TuningSection.WORKFLOWS, TuningUnit.ITEMS,
        "How many finished research a time left is measured from",
        "A running research says about how long it has left once the workspace has finished this many in the same mode; fewer, and it says nothing.",
    ),
    RESEARCH_ESTIMATE_LOOKBACK(
        "research.estimate.lookback", 20, 1, null, TuningSection.WORKFLOWS, TuningUnit.ITEMS,
        "How many of the newest finished research a time left looks at",
        "The newest in the same mode; older ones ran on whatever the models and the workflow were then.",
    ),
    RESEARCH_IMAGE_PIXELS(
        "research.image.pixels", 120, 0, null, TuningSection.WORKFLOWS, TuningUnit.PIXELS,
        "The shortest side an image a research keeps may have",
        "Icons, logos and spacers are smaller than a picture worth placing in a report; 0 keeps images of any size.",
    ),

    /* ---- Plugins and libraries ---- */

    PLUGIN_HTTP_BODY_MB(
        "plugin.http.body.mb", 2, 1, null, TuningSection.PLUGINS, TuningUnit.MB,
        "The largest text answer a plugin's request may read",
        "What a plugin reads as text through orknux.http; a larger answer is refused.",
    ),
    PLUGIN_DOWNLOAD_MB(
        "plugin.download.mb", 5, 1, null, TuningSection.PLUGINS, TuningUnit.MB,
        "The largest binary answer a plugin's request may read",
        "Counted on the bytes rather than the base64 the sandbox is handed, which is a third again larger.",
    ),
    PLUGIN_UPLOAD_MB(
        "plugin.upload.mb", 10, 1, null, TuningSection.PLUGINS, TuningUnit.MB,
        "The largest file a plugin may upload",
        "A file a plugin sends on from the session's store, as a picture to Slack.",
    ),
    TASK_PROGRESS_STEP(
        "task.progress.step", 25, 1, 100, TuningSection.AGENTS, TuningUnit.PERCENT,
        "How far a task's progress moves before it publishes again",
        "A task publishes its first estimate with its plan, and again after this many percentage points of progress.",
    ),
    TASK_FAILURE_RETRY_SECONDS(
        "task.failure.retry.seconds", 30, 1, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long a task whose turn failed unexpectedly waits before it is tried again",
        "A turn that threw something the loop did not expect is tried again after this pause rather than at once, so a turn that fails every time does not spin a thread.",
    ),
    TASK_MODEL_RETRIES(
        "task.model.retries", 6, 0, null, TuningSection.AGENTS, TuningUnit.TIMES,
        "How many times a task tries its model again after it could not be reached",
        "A rate limit or an outage parks the task and tries again, waiting longer each time; 0 ends the task at the first.",
    ),
    TASK_REPEAT_LIMIT(
        "task.repeat.limit", 3, 0, null, TuningSection.AGENTS, TuningUnit.TIMES,
        "How many identical turns without tool use pause a task",
        "A task whose agent repeats the same plain-text answer this many turns in a row without calling a tool, writing a note or hearing from a person pauses and asks for instructions; 0 disables the guard.",
    ),
    RATE_LIMIT_RETRIES(
        "model.rate.limit.retries", 5, 0, null, TuningSection.AGENTS, TuningUnit.TIMES,
        "How many times an agent's turn waits out a rate limit",
        "A model call the provider rate limits is waited out and the same round asked again, keeping the work done so far - for every agent, asked or asking, in a chat, a step or a task. 0 ends the turn at the first.",
    ),
    RATE_LIMIT_LONGEST_SECONDS(
        "model.rate.limit.longest.seconds", 120, 5, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "The longest an agent waits out a rate limit before asking again",
        "The wait starts at fifteen seconds and doubles each time, up to this.",
    ),
    ASK_MODEL_RETRIES(
        "ask.model.retries", 4, 0, null, TuningSection.AGENTS, TuningUnit.TIMES,
        "How many times an asked agent is tried again after its model could not be reached",
        "A rate limit or an outage in a subagent's turn is waited out and the turn asked again, where the workflow node it was asked from sets no retries of its own - always, from a chat or a task. 0 hands the failure straight back to the agent that asked.",
    ),
    ASK_MODEL_RETRY_LONGEST_SECONDS(
        "ask.model.retry.longest.seconds", 120, 5, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "The longest an asked agent waits before its model is tried again",
        "The wait starts at fifteen seconds and doubles each time, up to this.",
    ),
    TASKS_AT_ONCE(
        "tasks.at.once", 0, 0, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many tasks may be taking a turn at once, 0 for no limit of their own",
        "Below Agent turns at once under Admin, Settings, Bulkheads, so tasks cannot take every place and leave chats waiting. A task past this waits as Queued and takes its turn when one of them ends. 0 leaves tasks limited only by Agent turns at once.",
    ),
    TASK_MODEL_RETRY_LONGEST_SECONDS(
        "task.model.retry.longest.seconds", 300, 10, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "The longest a task waits before trying its model again",
        "The wait starts at half a minute and doubles each time, up to this.",
    ),
    TASK_TURN_HANDOVER_SECONDS(
        "task.turn.handover.seconds", 60, 5, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long a task's turn taken again waits for the one it replaces to stop",
        "A turn written off at the step timeout is hung up, and the turn taken again waits for it to stop before it begins, so one task never runs twice. One that has not stopped by then fails, and is tried again.",
    ),
    BOX_OPEN_WAIT_SECONDS(
        "box.open.wait.seconds", 1200, 0, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long opening a box session waits for a full box",
        "A box holding as many sessions as it takes makes the agent that asks for another wait in line, in order, and says so in the conversation's log; past this the agent is told to carry on and try later, not to ask a person. 0 never waits. Keep it under the workflow step timeout, which a task's turn on Temporal is held to.",
    ),
    BOX_OPEN_RETRY_SECONDS(
        "box.open.retry.seconds", 5, 1, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How often a full box is asked again for a session",
        "Whoever is first in line for a full box asks it again this often, and at once when the caller in front of it leaves.",
    ),
    BOX_UNPUSHED_KEPT_SECONDS(
        "box.unpushed.kept.seconds", 3600, 0, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long a box session holding unpushed work outlives its task",
        "A task that ends closes its box sessions. One whose clone holds commits no remote has, or changes not committed - or that could not be looked at - is left open this much longer, so the work can still be fetched, and then stops by itself; a session that already ends sooner is left alone. 0 closes it with the task, and the work with it.",
    ),
    CHAT_RESUME_AFTER_SECONDS(
        "chat.resume.after.seconds", 60, 20, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long a chat answer may go unheard from before it is answered again",
        "The server answering a chat or the quick chat says every few seconds that it is still at it. One cut off by a restart or a crash goes quiet, and is picked up again once it has been quiet this long; a server that stops on purpose hands its answers over at once.",
    ),
    CHAT_RESUMES(
        "chat.resumes", 3, 0, null, TuningSection.AGENTS, TuningUnit.TIMES,
        "How many times a cut-off chat answer is picked up again",
        "An answer that keeps being cut off may be what is taking the server down; past this it is given up on. 0 never picks one up.",
    ),
    DEVICE_CALL_SECONDS(
        "device.call.seconds", 60, 5, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long an agent waits for the person's browser or computer to answer one tool",
        "Their own Chrome or Windows desktop, reached through an Orknux client they run. A call it has not answered by then is told to the agent as unanswered; what it shows may still have changed.",
    ),
    SHELL_COMMAND_SECONDS(
        "shell.command.seconds", 900, 30, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long an agent waits for a command it ran in Orknux Shell",
        "The command running on the person's computer and, where their rules ask for it, the person approving it first. Past this the agent is told it was not answered; the command may still be running.",
    ),
    DEVICE_SNAPSHOT_CHARACTERS(
        "device.snapshot.characters", 20_000, 1_000, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much of a page or a window a snapshot hands a model",
        "browser_snapshot and desktop_snapshot read what is shown as a list of its controls and text; the rest is cut, and the agent is told to look for a part instead. A model pays for every character.",
    ),
    QUICK_CHAT_SUBJECT_CHARACTERS(
        "quick.chat.subject.characters", 20_000, 1_000, null, TuningSection.AGENTS, TuningUnit.CHARACTERS,
        "How much of what a page has open the quick chat hands its model",
        "An article open in the reading pane of Explore -> Feeds goes to the model with the question, so it can be asked about; the rest is cut, and the model told so. A model pays for every character.",
    ),
    DEVICE_CONNECTED_SECONDS(
        "device.connected.seconds", 45, 10, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long since it last asked for work a browser or computer still counts as connected",
        "A client asks again the moment an answer ends, and an ask waits up to 25 seconds, so one silent for longer than this has been closed or lost its network.",
    ),
    CLAUDE_CODE_TURN_SECONDS(
        "claude.code.turn.seconds", 300, 10, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long a chat with My Claude Code waits for its reply with nothing heard",
        "Counted from the last thing Claude Code reported - its message taken, a tool begun or ended - so long work that keeps reporting is waited for. Silent for longer, the turn ends saying so, and the reply arrives in the chat as a message of its own when it comes.",
    ),
    GRANT_WATCH_EVERY_MINUTES(
        "grant.watch.every.minutes", 5, 1, null, TuningSection.AGENTS, TuningUnit.MINUTES,
        "How often an agent that asked for a grant is told to look whether it was given",
        "An agent that asks for a tool, a connection or a box is told to set a watcher on what it still lacks, looking this often, so the work goes on as soon as somebody grants it - and not only if the answer reaches it.",
    ),
    GRANT_WATCH_HOURS(
        "grant.watch.hours", 4, 1, null, TuningSection.AGENTS, TuningUnit.HOURS,
        "How long an agent that asked for a grant keeps looking whether it was given",
        "Past this the watcher gives up, and the agent is told to say in the conversation that nobody granted it and who can.",
    ),
    ISSUE_DUPLICATE_DAYS(
        "issue.duplicate.days", 7, 1, null, TuningSection.AGENTS, TuningUnit.DAYS,
        "How many days back a new issue is compared with the open ones to see whether it is a duplicate",
        "Filing an issue first looks at the open issues of this many days for ones with a similar title or text, and shows them instead of filing, unless it is filed anyway.",
    ),
    CHANNEL_PUSH_BATCH_SECONDS(
        "channel.push.batch.seconds", 20, 1, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long channel messages that do not name a person are held before they are pushed to their client",
        "A Claude Code session or the desktop app of a person in a channel is handed a message that names them at once, and the rest of what was said there in one delivery after this long.",
    ),
    CHANNEL_WAIT_SECONDS(
        "channel.wait.seconds", 25, 1, null, TuningSection.MCP, TuningUnit.SECONDS,
        "How long orknux_channel_wait waits for a channel's next message",
        "A client that cannot be pushed to - Codex, say - asks a channel for its next message and is answered when one comes, or with nothing after this long, and asks again.",
    ),
    CLAUDE_CODE_UNREAD_SECONDS(
        "claude.code.unread.seconds", 4, 1, null, TuningSection.AGENTS, TuningUnit.SECONDS,
        "How long a message to My Claude Code sits untaken before the chat says it is waiting for it",
        "The plugin takes a message the moment it is free to; one still waiting after this is a Claude Code that is busy elsewhere or no longer listening, and the chat says so until it is taken.",
    ),
    CLAUDE_CODE_FILE_MINUTES(
        "claude.code.file.minutes", 30, 1, null, TuningSection.AGENTS, TuningUnit.MINUTES,
        "How long a file sent to My Claude Code can be downloaded by it",
        "A message's files are fetched by the person's own Claude Code plugin, once each and only with that person's credential. A link it has not used by then stops working; sending the message again makes new ones.",
    ),
    CLAUDE_CODE_HISTORY_MESSAGES(
        "claude.code.history.messages", 50, 1, null, TuningSection.AGENTS, TuningUnit.ITEMS,
        "How many messages of a chat My Claude Code reads back at once",
        "A Claude Code session started again sees only the newest message of a chat, and reads what came before through the plugin's history tool, a page at a time. This is the page it gets unless it asks for fewer, and the most it can ask for; Claude Code pays for every message in its context.",
    ),
    CLIENT_PAIRING_CODE_MINUTES(
        "client.pairing.code.minutes", 5, 1, null, TuningSection.AGENTS, TuningUnit.MINUTES,
        "How long a pairing code for an Orknux client stays valid",
        "The code a person types into the Chrome extension, Orknux for Windows or the Claude Code plugin to connect it. It works once.",
    ),
    CLIENT_CREDENTIAL_IDLE_DAYS(
        "client.credential.idle.days", 30, 1, null, TuningSection.AGENTS, TuningUnit.DAYS,
        "How long a directory account's connected client may go unused",
        "A client connected with a pairing code by somebody from the directory stops working once unused this long, so a person the directory removed does not keep it. Accounts made here are not affected.",
    ),
    PLUGIN_RATE_LIMIT_WAIT_SECONDS(
        "plugin.rate.limit.wait.seconds", 90, 0, null, TuningSection.PLUGINS, TuningUnit.SECONDS,
        "The longest an agent's plugin tool waits out a service's rate limit",
        "When a service such as GitHub says when its limit lifts, the tool is run again then; a longer wait is told to the agent instead. 0 never waits.",
    ),
    KAFKA_TIMEOUT_SECONDS(
        ConnectionKnob.KAFKA_TIMEOUT_SECONDS, TuningSection.PLUGINS, TuningUnit.SECONDS,
        "How long a Kafka metadata read waits for the cluster",
        "A plugin reading a Kafka cluster's topics or consumer groups gives up on a broker that has not answered within this long, and says so. Each step of a read - finding the brokers, describing, listing offsets - has this long.",
    ),
    VAULT_SYNC_MINUTES(
        "vault.sync.minutes", 15, 1, null, TuningSection.CODE, TuningUnit.MINUTES,
        "How often a catalog synced from Vault is synced again",
        "Each catalog linked to a Vault secret reads it again this long after it last tried; Sync now on the catalog does it at once.",
    ),
    FILE_SECRETS_SYNC_MINUTES(
        "file.secrets.sync.minutes", 1, 1, null, TuningSection.CODE, TuningUnit.MINUTES,
        "How often the secrets mounted as files are read again",
        "Kubernetes changes a mounted Secret within about a minute of it being changed; Sync now on Admin -> External Secrets reads them at once.",
    ),
    ISSUE_MERGE_WATCH_MINUTES(
        "issue.merge.watch.minutes", 10, 1, null, TuningSection.AGENTS, TuningUnit.MINUTES,
        "How often an issue in Review is checked for merged pull requests",
        "An issue in Review whose pull requests have all merged on GitHub moves to Closed by itself. The pull requests are read through the GitHub plugin's connection this often; a GitHub webhook for pull requests checks the issue at once.",
    ),
    PLUGIN_RATE_LIMIT_ATTEMPTS(
        "plugin.rate.limit.attempts", 2, 0, null, TuningSection.PLUGINS, TuningUnit.TIMES,
        "How many times a rate-limited plugin tool is run again",
        "Each after waiting for the limit to lift; 0 never runs one again.",
    ),
    LIBRARY_MB(
        "library.mb", 4, 1, null, TuningSection.PLUGINS, TuningUnit.MB,
        "The largest script library a workspace may add",
        "A library is JavaScript every function in the workspace may import.",
    ),
    NPM_ARCHIVE_MB(
        "npm.archive.mb", 32, 1, null, TuningSection.PLUGINS, TuningUnit.MB,
        "The largest npm package fetched for a library",
        "Counted for one package's archive, as the registry serves it.",
    ),
    NPM_PACKAGES_MOST(
        "npm.packages.most", 60, 1, null, TuningSection.PLUGINS, TuningUnit.ITEMS,
        "The most npm packages one library may pull in",
        "A package and everything it depends on, counted together.",
    ),
    LIVE_LET_GO_SECONDS(
        "live.let.go.seconds", 30, 5, null, TuningSection.WORKFLOWS, TuningUnit.SECONDS,
        "How long a browser tab is out of sight before it lets go of its live connection",
        "An editor, a chat or a task open in a tab nobody is looking at closes its live stream after this, and takes it up again when looked at. A browser keeps six connections to a server over plain HTTP, so tabs holding streams in the background left the rest of Orknux waiting. Shorter frees them sooner; longer keeps a quick look at another tab from closing and reopening one. Its person shows as inactive to the others in an editor from then.",
    ),
    LIVE_AWAY_HOURS(
        "live.away.hours", 8, 1, null, TuningSection.WORKFLOWS, TuningUnit.HOURS,
        "How long a person whose editor tab is in the background is still shown in it",
        "A tab out of sight lets go of its connection and its person is shown as inactive to the others in the editor. Past this they are no longer listed, as a tab left open and forgotten.",
    ),
    WORKSPACE_ONLINE_SECONDS(
        "workspace.online.seconds", 90, 15, null, TuningSection.WORKFLOWS, TuningUnit.SECONDS,
        "How long since a person was last heard from they still count as online in a workspace",
        "What @online in a channel reaches: a person whose page of the workspace was in view, whose channel stream was open or whose MCP client spoke in it within this long. A page says it is there every half minute while it is looked at.",
    ),
    MARKETPLACE_ICON_HOURS(
        "marketplace.icon.hours", 6, 1, null, TuningSection.PLUGINS, TuningUnit.HOURS,
        "How long a marketplace icon is kept before it is fetched again",
        "Icons are fetched once and kept, so the plugin list does not reach the marketplace on every view.",
    ),

    /* ---- Temporary files ---- */

    TEMPORARY_FILE_MB(
        "temporary.file.mb", 100, 1, null, TuningSection.FILES, TuningUnit.MB,
        "The largest temporary file",
        "An MCP client or an agent keeps a file for a few minutes under a key, to hand to a tool such as jira_attach. A larger one is refused before it is kept. They are kept in the database.",
    ),
    TEMPORARY_FILES_PER_SESSION(
        "temporary.files.per.session", 3, 1, null, TuningSection.FILES, TuningUnit.ITEMS,
        "How many temporary files one session holds at once",
        "An MCP client has a session of its own in each workspace, and an agent's conversation is one. Past this, a new file is refused until one is forgotten or expires.",
    ),
    TEMPORARY_FILES_MOST(
        "temporary.files.most", 50, 1, null, TuningSection.FILES, TuningUnit.ITEMS,
        "How many temporary files the installation holds at once",
        "Counted across every workspace and session. Past this, a new file is refused until one expires.",
    ),
    TEMPORARY_FILE_SECONDS(
        "temporary.file.seconds", 300, 1, null, TuningSection.FILES, TuningUnit.SECONDS,
        "How long a temporary file is kept",
        "The longest anybody may keep one, and how long it is kept when they do not say. A caller may ask for less, never for more.",
    ),

    /* ---- MCP clients ---- */

    MCP_CONNECTED_MINUTES(
        "mcp.connected.minutes", 10, 1, null, TuningSection.MCP, TuningUnit.MINUTES,
        "How long since its last request an MCP client still counts as connected",
        "MCP is a request at a time, so a client that has gone quiet has not said so. Past this it is listed as idle rather than connected, on Admin -> MCP and on a workspace's MCP page.",
    ),
    MCP_HISTORY_DAYS(
        "mcp.history.days", 30, 1, null, TuningSection.MCP, TuningUnit.DAYS,
        "How long MCP clients' sessions and calls are kept",
        "Who reached a workspace over MCP, from where, and every call they made. Older than this, it is let go of.",
    ),

    /* ---- Temporary files ---- */

    RECYCLE_BIN_RETENTION_DAYS(
        "recycle.bin.retention.days", 7, 1, null, TuningSection.FILES, TuningUnit.DAYS,
        "How long a deleted object is kept in the recycle bin",
        "A deleted agent, tool, function, skill, document or diagram waits in its workspace's recycle bin, where it can be restored. Older than this, it is purged for good.",
    ),

    /*
     * Explore's Feeds page. The interval is how stale an RSS source may get on
     * its own - Refresh reads it at once whatever this says - and the cap is per
     * source, oldest first, so one busy feed cannot crowd the others out.
     */
    FEED_FETCH_MINUTES(
        "feed.fetch.minutes", 30, 1, null, TuningSection.FEEDS, TuningUnit.MINUTES,
        "How often an RSS feed is read again",
        "Each RSS or Atom source is fetched again once this long has passed since it was last read. Refresh on the feeds page reads it at once whatever this says; a workflow source is read when a run of its workflow finishes.",
    ),
    FEED_FETCH_SECONDS(
        "feed.fetch.seconds", 20, 1, null, TuningSection.FEEDS, TuningUnit.SECONDS,
        "How long fetching a feed or an article may take",
        "A feed or an article page that has not answered in this long is given up on, and the source shows why.",
    ),
    FEED_PAGE_MB(
        // 30, not 5: a podcast's feed lists every episode it ever made, and a long-running show's is 20 MB and more.
        "feed.page.mb", 30, 1, null, TuningSection.FEEDS, TuningUnit.MB,
        "The largest feed or article page read",
        "A feed or an article page larger than this is not read; the source or the preview says so. A podcast's feed lists every episode it has made, so a long-running show's can be tens of MB.",
    ),
    FEED_ITEMS_KEPT(
        "feed.items.kept", 500, 10, null, TuningSection.FEEDS, TuningUnit.ITEMS,
        "How many items each feed source keeps",
        "The oldest items of a source go first, with what anybody had read or bookmarked of them, once it holds more than this.",
    ),
    FEED_SUMMARY_CHARACTERS(
        "feed.summary.characters", 12000, 500, null, TuningSection.FEEDS, TuningUnit.CHARACTERS,
        "How much of an article a summary is asked about",
        "Summarize sends the article's readable text to the chosen model or agent, cut to this many characters, so a long page does not outgrow a small model's window.",
    ),
    /*
     * Discover's directory of known feeds is asked of orknux.ai and kept this
     * long, so opening the dialog does not reach it every time. Only an answer
     * is kept: a failure is asked again, so Try again means it.
     */
    FEED_CATALOG_HOURS(
        "feed.catalog.hours", 24, 1, null, TuningSection.FEEDS, TuningUnit.HOURS,
        "How long the Discover list is kept",
        "The directory of known feeds the Add a source dialog offers is asked of orknux.ai and kept this long before it is asked again. Where orknux.ai cannot be reached nothing is kept, and Discover offers Try again.",
    ),
    /*
     * An OPML file is read whole into memory and every feed it lists becomes a
     * row, so both are bounded; a reader's export of a few hundred feeds is
     * well inside either.
     */
    FEED_OPML_FEEDS(
        "feed.opml.feeds", 500, 1, null, TuningSection.FEEDS, TuningUnit.ITEMS,
        "The most feeds one OPML file may import",
        "An OPML file listing more feeds than this is refused as a whole, before anything is added; the person can split it or an administrator can raise this.",
    ),
    FEED_OPML_MB(
        "feed.opml.mb", 2, 1, null, TuningSection.FEEDS, TuningUnit.MB,
        "The largest OPML file read",
        "An OPML file larger than this is refused before it is parsed.",
    ),
    /*
     * Mastodon and Lemmy servers are somebody else's, read without an account.
     * One read asks for this many posts - Mastodon gives at most 40 a page and
     * Lemmy 50, so more is asked as their most rather than refused here - and a server that answers 429 without saying for how long is
     * left alone this long before any source on it is read again.
     */
    FEED_FEDIVERSE_POSTS(
        "feed.fediverse.posts", 40, 1, null, TuningSection.FEEDS, TuningUnit.ITEMS,
        "How many posts a Mastodon, Lemmy, Pixelfed or PeerTube source reads at a time",
        "Each read of a Mastodon, Lemmy, Pixelfed or PeerTube source asks its server for this many of the newest posts or videos. Mastodon gives at most 40 at a time, Lemmy 50, a Pixelfed account 24 and PeerTube 100; more is asked as their most.",
    ),
    FEED_FEDIVERSE_WAIT_SECONDS(
        "feed.fediverse.wait.seconds", 60, 1, null, TuningSection.FEEDS, TuningUnit.SECONDS,
        "How long a Mastodon or Lemmy server that said too many requests is left alone",
        "A server that answers 429 is not asked again until the time it names; where it names none, for this long. The sources on it say so meanwhile.",
    ),
    /*
     * What the Add a source dialog offers under a community, hashtag or account
     * field as somebody types: each keystroke's pause is one request to
     * somebody else's server, and this is how many rows it asks for. Mastodon
     * gives at most 40 at a time, so more is asked as 40.
     */
    FEED_FEDIVERSE_SUGGESTIONS(
        "feed.fediverse.suggestions", 8, 1, null, TuningSection.FEEDS, TuningUnit.ITEMS,
        "How many suggestions a Mastodon or Lemmy field offers",
        "Typing a Lemmy community, a hashtag or an account in the Add a source dialog asks the server for this many matches. Mastodon gives at most 40 at a time; more is asked as 40.",
    ),
    /*
     * A Pixelfed hashtag is read through the page its own web interface reads,
     * the only one it shows without an account, and that gives about nine
     * posts at a time: each read of a hashtag source asks this many pages, one
     * request each, stopping early at an empty page or at feed.fediverse.posts.
     */
    FEED_PIXELFED_TAG_PAGES(
        "feed.pixelfed.tag.pages", 3, 1, null, TuningSection.FEEDS, TuningUnit.ITEMS,
        "How many pages of a Pixelfed hashtag one read asks for",
        "A Pixelfed server gives a hashtag's posts about nine at a time; each read of a Pixelfed hashtag source asks for this many pages, one request each.",
    ),
    /*
     * Neither Pixelfed nor PeerTube lets anybody without an account search its
     * tags, so a tag field gathers them from what the server does show - a
     * Pixelfed server's trending posts, a PeerTube server's trending and newest
     * videos - and keeps what it gathered this long, per server, rather than
     * asking again at every keystroke's pause.
     */
    FEED_FEDIVERSE_TAGS_MINUTES(
        "feed.fediverse.tags.minutes", 30, 1, null, TuningSection.FEEDS, TuningUnit.MINUTES,
        "How long a Pixelfed or PeerTube server's gathered tags are kept",
        "The tag fields of the Add a source dialog offer the tags a Pixelfed server's trending posts or a PeerTube server's videos carry; what was gathered from a server is kept this long before it is asked again.",
    ),
    /*
     * PeerTube lists videos without their tags; each video's own page has
     * them, one request a video. This is how many videos are read - half from
     * the trending list, half from the newest - and as many again matching
     * what was typed.
     */
    FEED_PEERTUBE_TAG_VIDEOS(
        "feed.peertube.tag.videos", 40, 1, null, TuningSection.FEEDS, TuningUnit.ITEMS,
        "How many PeerTube videos are read for the tags a tag field offers",
        "A PeerTube server lists its videos without their tags, so a tag field reads this many videos, one request each - half trending, half newest - and counts the tags they carry. Kept for feed.fediverse.tags.minutes.",
    ),
    ;

    constructor(
        knob: ConnectionKnob,
        section: TuningSection,
        unit: TuningUnit,
        label: String,
        hint: String,
    ) : this(knob.key, knob.fallback, knob.least, knob.most, section, unit, label, hint)

    constructor(
        knob: ExecutionKnob,
        section: TuningSection,
        unit: TuningUnit,
        label: String,
        hint: String,
    ) : this(knob.key, knob.fallback, knob.least, knob.most, section, unit, label, hint)

    /** Whether [value] is one an administrator may choose: at least [least], and at most [most] where there is one. */
    fun accepts(value: Int): Boolean = value >= least && (most == null || value <= most)

    /** What `application.yml` calls it: `orknux.tuning.<key>`. */
    val property: String get() = "orknux.tuning.$key"

    /** The environment variable that moves where a fresh installation starts. */
    val variable: String get() = "ORKNUX_TUNING_" + key.uppercase().replace('.', '_')

    companion object {
        fun byKey(key: String): Tunable? = entries.firstOrNull { it.key == key }
    }
}

/**
 * What the installation says each [Tunable] is.
 *
 * [Tunables] is the one implementation that reads Admin -> Settings; a class
 * takes this rather than that so a test building it by hand gets [DEFAULTS],
 * which answers every number's fallback, without a database behind it.
 */
fun interface Tuning {

    operator fun get(tunable: Tunable): Int

    companion object {
        val DEFAULTS = Tuning { it.fallback }
    }
}
