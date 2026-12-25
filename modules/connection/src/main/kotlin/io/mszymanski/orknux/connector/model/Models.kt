package io.mszymanski.orknux.connector.model

import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import io.mszymanski.orknux.connector.security.SECRET_COLUMN_LENGTH
import io.mszymanski.orknux.connector.security.SecretConverter
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime

/** What a model is for, which is what decides whether an agent may use it. */
enum class ModelKind {
    CHAT,
    EMBEDDING,
    COMPLETION,

    /** Speech in, text out: what the microphone in a chat is handed to. */
    TRANSCRIPTION,

    /** Text in, speech out: what reads an answer aloud. */
    SPEECH,

    /**
     * Text in, a picture out: what the picture button in a chat draws with.
     *
     * The fourth kind beyond the ordinary one, and the odd one of the four in
     * one respect: it is not the chat completions API under another path. Image
     * generation is its own endpoint with its own body, which is why
     * [ModelImageClient] exists beside the chat, speech and transcription
     * clients rather than inside one of them, and why a provider type that has
     * no such endpoint is refused in a sentence rather than called and left to
     * answer 404.
     */
    IMAGE,

    /**
     * A state and typed questions in, calibrated probabilities out: any server
     * speaking the Jev format, hosted or on the installation's own hardware. Not a language model at
     * all - it writes nothing - which is why it lives only under a
     * [ProviderType.SYSTEM_ONE] provider and is asked by [DecisionModelClient]
     * and by nothing else. Issue #577.
     */
    DECISION,

    /**
     * A picture in, the same picture larger out, by an algorithm the server
     * names - ESRGAN, SwinIR, Lanczos. Not a drawing: there is no prompt and
     * nothing new is meant to appear. There is no standard interface for it, so
     * only a [ProviderType.STABLE_DIFFUSION_WEBUI] provider holds one, asked by
     * [ModelUpscaleClient].
     */
    UPSCALE,

    /**
     * Text in - and a picture to start from, where the model takes one - a
     * video out: what Design's Videos page makes with. Issue #658.
     *
     * A kind of its own rather than a switch on an image model, because it
     * answers nothing an image model is asked: a video is a job the backend
     * runs for minutes and is asked about until it is done, through
     * stable-diffusion.cpp's `/sdcpp/v1/vid_gen` or OpenAI's `/videos`. See
     * [ModelVideoClient].
     */
    VIDEO,
}

/** How often a token quota starts again. */
enum class ResetInterval {
    DAILY,
    WEEKLY,
    MONTHLY,

    /** The quota is a total, not a rate. */
    NEVER,
}

/**
 * The services a provider can be. Each brings its own settings and its own way in.
 *
 * A type is here because something branches on it. OPENAI is the shape the rest
 * are measured against; ANTHROPIC has its own body, its own streaming events and
 * its own `/messages` path; AZURE_OPENAI puts the deployment and the API version
 * in the URL and can authenticate through Entra ID; OLLAMA serves the OpenAI
 * shape under `/v1` of an address of your own, which is what [ModelProvider.openAiBase]
 * is for. GOOGLE_AI was removed in V170 because it branched on nothing except
 * the name of its auth header - see the migration.
 *
 * CUSTOM went in V224 for a smaller reason and a worse one. The smaller reason
 * is that it branched on nothing whatsoever: the one place in the codebase that
 * ever named it put it in the same arm as OPENAI, and every other decision made
 * about a provider - the auth header, the URL, the request body, the streaming
 * events - let it fall through to the OpenAI default. The worse reason is what
 * its name told people. Every other value here answers "what does this endpoint
 * speak"; CUSTOM answered "we have not heard of this one", which reads as a
 * promise that whatever the server speaks will be handled, and was delivered as
 * an OpenAI request every single time. A provider whose wire format we cannot
 * name is not a provider we can call, so there was nothing behind the promise to
 * keep.
 *
 * OPENAI is therefore the honest home for anything OpenAI-shaped at an address
 * of its own - a local llama.cpp, an inference gateway - because that is what
 * was already being sent to it. The part of such a provider that is genuinely
 * custom is its endpoint, and the endpoint field carries that untouched.
 *
 * Google came back as GEMINI in V759, and not as GOOGLE_AI's header with a new
 * name: see [ProviderType.GEMINI] for what it branches on.
 */
/**
 * Where a picture edit's mask says the change goes.
 *
 * The standard edit interface marks the change with transparent pixels, and
 * that is what OpenAI reads. stable-diffusion.cpp's server takes the same
 * request and reads the mask as greyscale, white for the change, with the
 * transparency thrown away - so a standard mask reads as "change nothing" and
 * the picture comes back as it went. Which a server wants is a property of the
 * server, so it is the provider's to say.
 */
enum class EditMask {
    /** Transparent marks the change: the standard, and OpenAI's. */
    TRANSPARENT,

    /** White marks the change on opaque black: stable-diffusion.cpp's server. */
    WHITE,
}

enum class ProviderType {
    OPENAI,
    ANTHROPIC,
    AZURE_OPENAI,
    OLLAMA,

    /**
     * An endpoint speaking TypeSafe's `POST /v1/systemone`: its hosted Jev with
     * a key, or a self-hosted Laya, whose `laya-serve` exposes the same API,
     * with or without one. It answers questions rather than writing, so the
     * only models under it are [ModelKind.DECISION] ones and nothing that
     * talks to a chat model is ever pointed at it. Issue #577.
     */
    SYSTEM_ONE,

    /**
     * A llama.cpp server. Spoken to exactly as [OPENAI] is - its
     * `/v1/chat/completions` is the OpenAI shape - and kept apart for what only
     * it does: asked to, it reports how far it has got reading a prompt, which
     * on a long session after a cache miss is minutes of nothing on the screen.
     * Issue #627.
     */
    LLAMA_CPP,

    /**
     * stable-diffusion.cpp's server. Spoken to exactly as [OPENAI] is - its
     * `/v1/images/generations` and `/v1/images/edits` are the OpenAI shape - and
     * kept apart for how it reads a picture edit's mask: white for the change,
     * where the standard marks it transparent. See [EditMask].
     */
    STABLE_DIFFUSION_CPP,

    /**
     * AUTOMATIC1111's Stable Diffusion WebUI, or Forge or SD.Next, which serve
     * its API unchanged: `/sdapi/v1`. Not the OpenAI shape at all. What it is
     * here for is the one thing no standard interface offers - upscaling, by
     * `/sdapi/v1/extra-single-image` with the algorithms its
     * `/sdapi/v1/upscalers` lists - so its models are [ModelKind.UPSCALE] ones.
     * A key, when the server was started with `--api-auth`, is `user:password`.
     */
    STABLE_DIFFUSION_WEBUI,

    /**
     * Google's Gemini API, through the OpenAI-compatible surface Google itself
     * serves at `https://generativelanguage.googleapis.com/v1beta/openai/`,
     * with the API key as a bearer token.
     *
     * **Why the OpenAI SDK and not Google's.** That surface is Google's own,
     * documented and maintained by the people who change the API - chat
     * completions, streaming, function calls, `reasoning_effort` and the model
     * listing all in the shape openai-java already speaks for every other
     * provider here. Riding it keeps one tested client, one retry and timeout
     * policy and one proxy road ([ModelClients]) rather than a second SDK
     * whose requests, streaming events and tool-call shapes would all have to
     * be mapped and tested again for the same result. AGENTS.md's rule is to
     * use the vendor's library rather than hand-roll the protocol; this is the
     * vendor's documented surface through a vendor library, with nothing
     * spelled by hand.
     *
     * **Why a type of its own, when GOOGLE_AI went in V170 for branching on
     * nothing.** GEMINI branches on what is Google's: the address is known, so
     * nobody types it; the listing answers `models/gemini-2.5-flash`, and the
     * prefix is taken off so the id shown is the one Google's examples call
     * ([ModelProviderProbe]); Gemini 3's function calls carry a thought
     * signature that has to go back with the call, which [ToolCall.extra]
     * keeps; its reasoning efforts are its own list ([ChatParameters]); and
     * what that surface does not serve - speech, transcription, pictures and
     * video under this product's clients - is refused in a sentence rather
     * than sent to answer 404. It is never a key-optional type: Google takes
     * no call without one.
     */
    GEMINI,
    ;

    /** How this type's server reads an edit mask, when the provider has not said. */
    val editMask: EditMask
        get() = if (this == STABLE_DIFFUSION_CPP) EditMask.WHITE else EditMask.TRANSPARENT

    /**
     * Whether this type's server draws with a negative prompt - what the
     * picture must not contain - beside the prompt. Issue #657.
     *
     * stable-diffusion.cpp's server reads one on its OpenAI-shaped routes only
     * inside the prompt, as `<sd_cpp_extra_args>{"negative_prompt": ...}`, which
     * it takes out before drawing; a WebUI's `/sdapi/v1/img2img` takes
     * `negative_prompt` in its body. OpenAI's image API has no such field, and
     * neither does anything imitating it, so a negative prompt is never offered
     * there rather than sent to be ignored.
     */
    val takesNegativePrompt: Boolean
        get() = this == STABLE_DIFFUSION_CPP || this == STABLE_DIFFUSION_WEBUI

    /**
     * Whether a tool loaded mid-conversation joins the tool array at the next
     * turn where the provider has not said - see [ModelProvider.joinLoadedTools].
     *
     * Off for llama.cpp alone. Its tool-call grammar admits only the names the
     * array declares, which is the reason to join; but its chat templates write
     * the tools at the head of the prompt, so the turn after every load reads
     * the whole conversation again, and that is the larger cost there. A hosted
     * provider pays a cache miss in money rather than minutes, and Ollama and
     * an OpenAI-compatible server are left as they were.
     */
    val joinsLoadedTools: Boolean
        get() = this != LLAMA_CPP

    /**
     * The most tools this provider will accept on one request.
     *
     * Asked of the provider rather than written at the call site, because the
     * number is the provider's and they do not agree. OpenAI and Azure refuse
     * the whole request over 128 - "Invalid 'tools': array too long" - and an
     * agent granted more than that could not answer at all, with the provider's
     * own sentence reaching whoever asked it. Anthropic bounds a request by its
     * size rather than by a count, so the number here is a ceiling this product
     * keeps rather than one it is given: a model handed three hundred tools
     * chooses badly long before any provider objects.
     *
     * What happens above it is [io.mszymanski.orknux.connector.model.ToolSpec]s
     * being found rather than carried - see the app's tool search - so this is
     * the number that decides when that starts, not a number anything fails on.
     */
    val toolLimit: Int
        get() = when (this) {
            // Azure refuses a request over 128 tools.
            AZURE_OPENAI -> 128
            /*
             * The local servers refuse no number of tools, and they render the
             * list at the head of the prompt: a tool found and loaded
             * mid-conversation changes that head, and the server reads the
             * whole prompt again. So enough to carry a large agent's every tool
             * up front. OpenAI's type is also every OpenAI-compatible server;
             * OpenAI's own API is held to its 128 by [ModelProvider.toolCap].
             */
            OPENAI -> 200
            /*
             * Google documents no count for the OpenAI surface; 128 is the
             * number the hosted OpenAI-shaped APIs hold to, and past it tools
             * are found rather than carried, which costs nothing.
             */
            GEMINI -> 128
            OLLAMA, LLAMA_CPP -> 300
            ANTHROPIC -> 256
            // Takes no tools at all; nothing offers it any. An image server is not a chat.
            SYSTEM_ONE, STABLE_DIFFUSION_CPP, STABLE_DIFFUSION_WEBUI -> 0
        }
}

/** How a provider is authenticated. */
/**
 * Which of the two OpenAI chat APIs an Azure OpenAI or OpenAI provider's chats
 * are asked through. See [OpenAiResponses].
 *
 * Responses is the default on Azure because it is the one that takes a
 * reasoning model with its tools: chat completions refuse that combination
 * outright. Chat completions stays so an installation can go back to the road
 * it was on, from the provider's page, the day the new one misbehaves.
 *
 * An OpenAI provider holds none until somebody chooses, and then decides per
 * request - see [OpenAiResponses.speaks].
 */
enum class ChatApi {
    RESPONSES,
    CHAT_COMPLETIONS,
}

class ProviderChatApiNotTakenException(type: ProviderType) : RuntimeException(
    "A $type provider speaks chat completions only; the chat API is chosen on Azure OpenAI and OpenAI providers. Leave it unset",
)

class ModelProviderToolCapInvalidException(count: Int) : RuntimeException(
    "$count is not a number of tools a request can carry. Choose between ${ModelProviderToolCaps.FEWEST} and ${ModelProviderToolCaps.MOST}, or leave it unset",
)

class ModelAnswerLimitInvalidException(minutes: Int) : RuntimeException(
    "$minutes is not a number of minutes a model may take to answer. " +
        "Choose between ${ModelCallLimits.FEWEST_MINUTES} and ${ModelCallLimits.MOST_MINUTES}, or leave it empty for the installation's",
)

/** The range a provider's own cap on tools per request is held to. */
object ModelProviderToolCaps {
    /** Fewer than this leaves no room beside the tools every turn carries. */
    const val FEWEST = 8

    /** Past this no provider takes them, and no model chooses well among them. */
    const val MOST = 1024
}

enum class ProviderAuthMethod {
    /** A key sent on every request, in whichever header the type wants it. */
    API_KEY,

    /**
     * Microsoft Entra ID: a token fetched with a tenant, a client and a secret,
     * for the scope the resource asks for. Azure OpenAI only.
     */
    ENTRA_ID,
}

/**
 * What the Models screen says about a provider.
 *
 * CONNECTED only once a check reached the provider and it answered, which is
 * the same rule a workspace connection follows: a stored credential is not a working
 * one, and saying otherwise would be a guess dressed up as a fact.
 */
enum class ProviderStatus {
    /** Nothing to check with yet. */
    NOT_CONFIGURED,

    /** Configured, but no check has reached it. */
    NOT_CHECKED,
    CONNECTED,
    FAILED,
}

/**
 * An LLM provider a workspace reaches models through.
 *
 * It holds a key, which is why it lives in this module: credentials are read in
 * one place. Every provider authenticates the same way, so there is no auth
 * type to choose — a bearer key, or nothing configured yet.
 */
@Entity
@Table(name = "model_provider")
class ModelProvider(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    /** The display name, which is the workspace's to choose: "Azure OpenAI Production". */
    @Column(nullable = false, length = 120)
    var name: String,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    var type: ProviderType = ProviderType.OPENAI,

    @Column(nullable = false, length = 1000)
    var endpoint: String,

    @Enumerated(EnumType.STRING)
    @Column(name = "auth_method", nullable = false, length = 16)
    var authMethod: ProviderAuthMethod = ProviderAuthMethod.API_KEY,

    /**
     * The API key, or the Entra client secret: one column, one place to read.
     *
     * Encrypted in the database. The column is wider than the value it holds
     * because the envelope is base64 and carries an initialisation vector.
     *
     * Null when the credential is [secretVariableId]'s instead. The two are
     * exclusive, in the entity and in a CHECK constraint: a provider told to
     * read a variable and still holding an old copy of a key would be a
     * credential kept past the moment somebody decided to stop keeping it.
     */
    @Convert(converter = SecretConverter::class)
    @Column(length = SECRET_COLUMN_LENGTH)
    var secret: String? = null,

    /**
     * The workspace variable this provider reads its credential from, if it does.
     *
     * By id rather than by name, which is the opposite of how an agent's MCP
     * server grants work and deliberately so. A grant by name is what made #170
     * and #228 - a variable renamed, or moved to another catalog, would leave
     * the provider holding a name that matches nothing, and the loss would be
     * silent until the next call. An id survives both, so the only tidying
     * operation left to guard is the destructive one, and `VariableAPI` refuses
     * to delete a variable a provider is reading.
     *
     * Not a foreign key: `workspace_variable` is the application's table and this
     * is the connection module's, and module tables carry no keys across that
     * boundary. The guard is therefore in code, and the reference is still
     * reported as broken rather than assumed sound - a restore, a hand-edited
     * database or a workspace removed out from under it can all leave one
     * dangling, and a provider that cannot say why it has no key is the failure
     * this whole arrangement exists to avoid.
     */
    @Column(name = "secret_variable_id")
    var secretVariableId: Long? = null,

    @Column(name = "api_version", length = 32)
    var apiVersion: String? = null,

    @Column(name = "deployment_name", length = 120)
    var deploymentName: String? = null,

    @Column(length = 64)
    var region: String? = null,

    @Column(name = "tenant_id", length = 120)
    var tenantId: String? = null,

    @Column(name = "client_id", length = 120)
    var clientId: String? = null,

    @Column(length = 300)
    var scope: String? = null,

    /**
     * Whether the sweep is allowed to ask this provider anything.
     *
     * On for everything, which is what an installation wants for a provider it
     * pays for and relies on. Off is for the one somebody keeps configured
     * against a box that is not always running - a laptop's llama.cpp, a model
     * server started for an afternoon - where every sweep is a connection
     * refused, and the only thing it produces is a warning in the log for a
     * state nobody thinks is wrong.
     *
     * It stops the timer, not the button. Test Connection goes through
     * [ModelService.testProvider] whatever this says, because a check somebody
     * asked for is a check they want the answer to; what is turned off here is
     * asking on their behalf. The provider goes on being used for chats and
     * tasks either way - this decides who is *polled*, never who is called.
     */
    @Column(name = "check_enabled", nullable = false)
    var checkEnabled: Boolean = true,

    /**
     * The default rate this provider's models hold themselves to, so a run
     * stays under the provider's limit rather than being turned away with a
     * 429. The tokens and the requests each second, either or both; a model may
     * override them on its own page. Null is no default throttle. Issue #426.
     */
    @Column(name = "throttle_tokens_per_second")
    var throttleTokensPerSecond: Long? = null,

    @Column(name = "throttle_requests_per_second")
    var throttleRequestsPerSecond: Double? = null,

    /**
     * Whether a 429's Retry-After is obeyed: waiting exactly what it says, and
     * ahead of any node's own retry policy - retry-after wins. On by default;
     * turned off for a provider whose Retry-After is not to be trusted. A model
     * may override it. Issue #426.
     */
    @Column(name = "accept_retry_after", nullable = false)
    var acceptRetryAfter: Boolean = true,

    /**
     * Whether the model's own earlier thinking is sent back to this provider.
     *
     * Off by default, and off for every provider that predates it. When off,
     * no request carries reasoning - no `reasoning_content` on an assistant
     * turn, no Responses reasoning item - whichever path built the turns; the
     * thinking is still captured, stored and shown. [ModelChatClient] is the
     * one place that reads it, on the way to the wire, so a session prompt
     * keeps its reasoning and switching this later applies to it too.
     *
     * Off suits a model whose chat template drops old thinking - Gemma on
     * llama.cpp renders earlier turns without it, so echoing it changes only
     * the text of the prompt. On is for a provider that reasons from it.
     */
    @Column(name = "send_reasoning", nullable = false)
    var sendsReasoning: Boolean = false,

    /**
     * Whether an agent on this provider carries every tool it holds from its
     * first request - its Offer marks and its own ceiling set aside, up to the
     * provider's cap ([toolCap]) - so nothing needs `tool_load`. Null is off;
     * see [offersAllTools].
     *
     * The price is a larger first prompt: an agent with a ceiling of 75 sent
     * 59k tokens of tools on its first request, which is why 1.2.0 took it
     * away and why it came back off. What it buys is a tool array that never
     * has to grow, on a server where growing it re-reads the whole
     * conversation - see [joinLoadedTools]. Rows made before it came back were
     * set to false by V605, whatever they held, so no provider starts carrying
     * everything on an upgrade.
     */
    @Column(name = "offer_all_tools")
    var offerAllTools: Boolean? = null,

    /**
     * Whether a tool the agent loads with `tool_load` joins the conversation's
     * tool array at its next turn, to be called by its own name from then on.
     * Null is the type's default, [ProviderType.joinsLoadedTools]: off for
     * llama.cpp, on for the rest; see [joinsLoadedTools].
     *
     * Off, a loaded tool is called through `tool_run` until the array is made
     * again anyway - a new session, a compaction. On, the turn after a load
     * sends a different array, and a local server whose chat template writes
     * the tools at the top of the prompt reads the whole conversation again:
     * a minute and more on llama.cpp at 60k tokens.
     */
    @Column(name = "join_loaded_tools")
    var joinLoadedTools: Boolean? = null,

    /**
     * How the mask of a picture edit is drawn for this provider's server; null
     * is what its type's server reads. See [EditMask].
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "edit_mask", length = 20)
    var editMask: EditMask? = null,

    /**
     * The most tools one request to this provider may carry; null is what the
     * type takes - see [ProviderType.toolLimit]. Set where a server refuses
     * fewer than its type is known for, or to keep a small model's list short.
     */
    @Column(name = "max_tools")
    var maxTools: Int? = null,

    /**
     * Which API an Azure OpenAI or OpenAI provider's chats go through; null on
     * every other type, which speaks chat completions. Null on an Azure
     * provider is read as Responses, the default; null on an OpenAI one as
     * "whichever works" - see [OpenAiResponses.speaks].
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "chat_api", length = 24)
    var chatApi: ChatApi? = null,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    var status: ProviderStatus = ProviderStatus.NOT_CONFIGURED,

    @Column(name = "last_check_message", length = 500)
    var lastCheckMessage: String? = null,

    @Column(name = "last_checked_at")
    var lastCheckedAt: OffsetDateTime? = null,
) {

    /**
     * Whether there is enough here to try the provider at all.
     *
     * A key is enough on its own; Entra ID needs the three things the token
     * request is made of, and no amount of one of them substitutes for another.
     *
     * A reference counts as a credential without the variable being read. What
     * this decides is whether the provider is worth checking, and a provider
     * pointed at a variable is - if the variable has gone or is still empty, the
     * check is where that gets said, in words about the variable. Reporting it
     * as "Not configured" instead would describe a provider nobody had finished
     * setting up, which is not what happened.
     */
    fun configured(): Boolean = when (authMethod) {
        ProviderAuthMethod.API_KEY -> credentialSet() || keyOptional()
        ProviderAuthMethod.ENTRA_ID -> credentialSet() && !tenantId.isNullOrBlank() && !clientId.isNullOrBlank()
    }

    /**
     * Whether this provider may be called with no key at all.
     *
     * The types a server on somebody's own machine speaks - the OpenAI shape,
     * Ollama, and a self-hosted Laya - because those servers mostly check no
     * key, and making somebody type a placeholder to call one is a form that
     * lies about what it needs. Anthropic and Azure are only ever hosted, and a
     * key is the whole of the arrangement there.
     */
    fun keyOptional(): Boolean =
        type == ProviderType.OPENAI || type == ProviderType.OLLAMA || type == ProviderType.LLAMA_CPP ||
            type == ProviderType.STABLE_DIFFUSION_CPP || type == ProviderType.STABLE_DIFFUSION_WEBUI ||
            type == ProviderType.SYSTEM_ONE

    /** A copy of its own, or a variable to read one from. Never both. */
    private fun credentialSet(): Boolean = secretVariableId != null || !secret.isNullOrBlank()

    /**
     * Where this provider's OpenAI-compatible surface begins.
     *
     * Every path this application builds for a provider that is not Anthropic or
     * Azure is an OpenAI-shaped one - `/models`, `/chat/completions`,
     * `/audio/speech` - hung off whatever endpoint somebody typed. That is right
     * for every type but one. Ollama listens on `http://host:11434`, which is
     * where an operator naturally points it, and serves none of those paths
     * there: its OpenAI surface is under `/v1`, and its own listing is
     * `/api/tags`.
     *
     * So the type supplies the segment rather than the operator. `/v1/models` is
     * chosen over the native `/api/tags` because the check has to prove the
     * surface the chat will actually use: `/api/tags` answering says the Ollama
     * daemon is up and says nothing about `/v1/chat/completions` being there,
     * which is 7876cdd's failure exactly - a check that reports Connected while
     * every message 404s. It also answers in the `data[].id` shape the rest of
     * the providers do, so a discovered id is the string the chat call is given.
     *
     * An endpoint already written `.../v1` - the workaround people have been
     * using - is left as it is rather than doubled.
     */
    fun openAiBase(): String {
        val base = endpoint.trimEnd('/')
        if (type != ProviderType.OLLAMA) return base
        return if (base.endsWith(OLLAMA_OPENAI_PATH)) base else "$base$OLLAMA_OPENAI_PATH"
    }

    /**
     * Where a [ProviderType.SYSTEM_ONE] provider's API begins: the host, with
     * no `/v1` after it.
     *
     * TypeSafe documents `https://api.typesafe.ai/v1/systemone` and Laya serves
     * the same path, so what somebody pastes may be the host, the host and
     * `/v1`, or the whole call. All three mean the same provider, and the
     * paths are put back on by whoever calls it - `/v1/systemone`,
     * `/v1/models`, Laya's `/health` - rather than doubled.
     */
    fun systemOneBase(): String {
        var base = endpoint.trim().trimEnd('/')
        if (base.endsWith(SYSTEM_ONE_CALL)) base = base.removeSuffix(SYSTEM_ONE_CALL)
        if (base.endsWith(SYSTEM_ONE_VERSION)) base = base.removeSuffix(SYSTEM_ONE_VERSION)
        return base.trimEnd('/')
    }

    /** Whether every tool goes out from the first request: as set, and off where nobody set it. */
    fun offersAllTools(): Boolean = offerAllTools ?: false

    /** Whether a loaded tool joins the tool array at the next turn: as set, or the type's default. */
    fun joinsLoadedTools(): Boolean = joinLoadedTools ?: type.joinsLoadedTools

    /** The most tools one request may carry: as set, or what the type takes. */
    fun toolCap(): Int = maxTools ?: if (isOpenAiItself()) OPENAI_API_TOOL_LIMIT else type.toolLimit

    /** Whether this is OpenAI's own API rather than a server that speaks it, which refuses past 128 tools. */
    private fun isOpenAiItself(): Boolean =
        type == ProviderType.OPENAI && runCatching { java.net.URI(endpoint.trim()).host }.getOrNull()?.lowercase()?.endsWith("api.openai.com") == true

        /** Called after anything that could change whether it is worth checking. */
    fun forgetCheck() {
        status = if (configured()) ProviderStatus.NOT_CHECKED else ProviderStatus.NOT_CONFIGURED
        lastCheckMessage = null
        lastCheckedAt = null
    }

    private companion object {
        /** Ollama's OpenAI-compatible surface, which is not where it listens. */
        const val OLLAMA_OPENAI_PATH = "/v1"

        /** The most tools OpenAI's own API takes in one request. */
        const val OPENAI_API_TOOL_LIMIT = 128

        /** The decision call, and the version segment in front of it. */
        const val SYSTEM_ONE_CALL = "/systemone"
        const val SYSTEM_ONE_VERSION = "/v1"
    }
}

/** The levels somebody listed for this model, least thinking first; empty where nobody did. See [LlmModel.reasoningLevelsText]. */
val LlmModel.reasoningLevels: List<String>
    get() = reasoningLevelsText?.split(',')?.filter(String::isNotBlank).orEmpty()

/**
 * A copy of this model under a provider and a name: every setting it carries,
 * nothing it has recorded. Shared by a workspace copy and a single model's
 * duplicate, so the two cannot come to carry different things.
 */
fun LlmModel.copied(providerId: Long, name: String): LlmModel = LlmModel(
        providerId = providerId,
        name = name,
        modelId = modelId,
        kind = kind,
        contextWindow = contextWindow,
        maxOutput = maxOutput,
        parallelToolCalls = parallelToolCalls,
        reasoningEffort = reasoningEffort,
        reasoningLevelsText = reasoningLevelsText,
        temperature = temperature,
        topP = topP,
        topK = topK,
        minP = minP,
        repeatPenalty = repeatPenalty,
        enabled = enabled,
        tokenLimit = tokenLimit,
        resetInterval = resetInterval,
        requestsPerMinute = requestsPerMinute,
        throttleTokensPerSecond = throttleTokensPerSecond,
        throttleRequestsPerSecond = throttleRequestsPerSecond,
        acceptRetryAfter = acceptRetryAfter,
        answerLimitMinutes = answerLimitMinutes,
        inputCostPerMillion = inputCostPerMillion,
        outputCostPerMillion = outputCostPerMillion,
        cachedInputCostPerMillion = cachedInputCostPerMillion,
        cacheWriteCostPerMillion = cacheWriteCostPerMillion,
        voice = voice,
        skipEmptyLines = skipEmptyLines,
        imageCostPerImage = imageCostPerImage,
        takesVideo = takesVideo,
        takesAudio = takesAudio,
        negativePrompt = negativePrompt,
)

/**
 * A provider's settings under a new name in [workspaceId], and none of its
 * credentials or what it has recorded. Shared by a workspace copy and a single
 * provider's duplicate, so the two cannot come to carry different things; a
 * copy within the same workspace may then point at the same variable, which is
 * the caller's decision and not this one's.
 */
fun ModelProvider.copied(workspaceId: Long, name: String): ModelProvider = ModelProvider(
        workspaceId = workspaceId,
        name = name,
        type = type,
        endpoint = endpoint,
        authMethod = authMethod,
        apiVersion = apiVersion,
        deploymentName = deploymentName,
        region = region,
        tenantId = tenantId,
        clientId = clientId,
        scope = scope,
        checkEnabled = checkEnabled,
        throttleTokensPerSecond = throttleTokensPerSecond,
        throttleRequestsPerSecond = throttleRequestsPerSecond,
        acceptRetryAfter = acceptRetryAfter,
        chatApi = chatApi,
        sendsReasoning = sendsReasoning,
        editMask = editMask,
        offerAllTools = offerAllTools,
        joinLoadedTools = joinLoadedTools,
        maxTools = maxTools,
)

/**
 * One model the workspace may use, and the quotas the workspace puts on it.
 *
 * [name] is what a person calls it and [modelId] is what the provider's API is
 * given; they differ often enough — "Claude 3.5 Sonnet" against
 * `claude-3-5-sonnet-20241022` — that keeping one would lose the other.
 */
@Entity
@Table(name = "llm_model")
class LlmModel(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    /** A var because a model can be moved to another provider in its workspace, from its own page. */
    @Column(name = "provider_id", nullable = false)
    var providerId: Long,

    @Column(nullable = false, length = 120)
    var name: String,

    @Column(name = "model_id", nullable = false, length = 200)
    var modelId: String,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    var kind: ModelKind = ModelKind.CHAT,

    @Column(name = "context_window")
    var contextWindow: Int? = null,

    @Column(name = "max_output")
    var maxOutput: Int? = null,

    /**
     * Whether one reply may ask for several tools at once. Issue #530.
     *
     * Null sends nothing and the provider decides, which is what every model
     * did until now. False is one call per reply: llama.cpp's Gemma grammar
     * allows unlimited calls whenever the request does not say otherwise, and
     * a model that has written A, B, C at temperature 1.0 finds repeating them
     * the likeliest thing to write next - one reply held 151 copies of the same
     * call before the output limit cut it off. With one call per reply that
     * reply cannot be written. True asks for several explicitly.
     *
     * Per model rather than per installation because it is a fact about a
     * model and the server running it: a hosted model that asks for three
     * things at once and stops is doing something useful.
     */
    @Column(name = "parallel_tool_calls")
    var parallelToolCalls: Boolean? = null,

    /**
     * How hard a reasoning model thinks before it answers: `minimal`, `low`,
     * `medium` or `high`, sent as `reasoning_effort`. Null sends nothing and the
     * deployment's default applies. Only a provider type that declares it in
     * [ChatParameters] may hold one - Azure OpenAI - and the save refuses it
     * anywhere else.
     */
    @Column(name = "reasoning_effort", length = 16)
    var reasoningEffort: String? = null,

    /**
     * The levels this model has, as somebody listed them on its page - from the
     * least thinking to the most, separated by commas - or null where nobody
     * did and its provider's own list stands. Read it as [reasoningLevels].
     * Issue #149.
     *
     * A model server does not say which it knows, and one it does not is not
     * always refused: GLM 5.3 Flash knows low, high and max, and takes every
     * other word, `medium` and `none` too, as max. Listed here, they are the
     * only ones offered or sent, wherever a level is chosen.
     */
    @Column(name = "reasoning_levels", length = 255)
    var reasoningLevelsText: String? = null,

    /*
     * How the model picks its words. Issue #533.
     *
     * Each is null until somebody sets it, and null sends nothing, so the
     * server's own default applies - which is what every model had until now,
     * and how a local Gemma came to run at the temperature 1.0 stored in its
     * model file without anybody choosing it. Temperature and top-p are part of
     * the OpenAI shape and every provider takes them; top-k, min-p and the
     * repeat penalty are what llama.cpp, Ollama and vLLM add, and a hosted
     * OpenAI model refuses a request carrying them - which is why each is sent
     * only when set.
     */
    @Column(name = "temperature")
    var temperature: Double? = null,

    @Column(name = "top_p")
    var topP: Double? = null,

    @Column(name = "top_k")
    var topK: Int? = null,

    @Column(name = "min_p")
    var minP: Double? = null,

    @Column(name = "repeat_penalty")
    var repeatPenalty: Double? = null,

    @Column(nullable = false)
    var enabled: Boolean = true,

    /** Null is no limit. */
    @Column(name = "token_limit")
    var tokenLimit: Long? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "reset_interval", nullable = false, length = 16)
    var resetInterval: ResetInterval = ResetInterval.MONTHLY,

    @Column(name = "requests_per_minute")
    var requestsPerMinute: Int? = null,

    /**
     * This model's own throttle, overriding the provider's default where set.
     *
     * Limits differ per model, so the rate is the model's: every run using this
     * model shares one budget and one growing delay, and a different model of
     * the same provider shares none of it. Null on either field inherits the
     * provider's default for it; a 0 turns that dimension off though the
     * provider sets one. Distinct from [tokenLimit] and [requestsPerMinute],
     * which are a spending cap that resets, not a rate to stay under. Issue #426.
     */
    @Column(name = "throttle_tokens_per_second")
    var throttleTokensPerSecond: Long? = null,

    @Column(name = "throttle_requests_per_second")
    var throttleRequestsPerSecond: Double? = null,

    /** Null inherits the provider's choice on obeying a 429's Retry-After. Issue #426. */
    @Column(name = "accept_retry_after")
    var acceptRetryAfter: Boolean? = null,

    /**
     * How long one call to this model may take, in minutes; null takes the
     * installation's Model Answer Time Limit. A model's own because it is the
     * hardware behind it that decides how slow it is. Issue #644.
     */
    @Column(name = "answer_limit_minutes")
    var answerLimitMinutes: Int? = null,

    @Column(name = "input_cost_per_million", precision = 12, scale = 4)
    var inputCostPerMillion: BigDecimal? = null,

    @Column(name = "output_cost_per_million", precision = 12, scale = 4)
    var outputCostPerMillion: BigDecimal? = null,

    /**
     * What input served from the provider's prompt cache costs, per million.
     * Null charges it at [inputCostPerMillion], which is what it cost before
     * this existed - and an overcharge on any model that caches, where the
     * cached share is billed at a tenth of the input price or less.
     */
    @Column(name = "cached_input_cost_per_million", precision = 12, scale = 4)
    var cachedInputCostPerMillion: BigDecimal? = null,

    /**
     * What input the provider writes into its prompt cache costs, per million.
     * Anthropic bills it above the input price; OpenAI does not bill it and
     * does not report it. Null charges it at [inputCostPerMillion].
     */
    @Column(name = "cache_write_cost_per_million", precision = 12, scale = 4)
    var cacheWriteCostPerMillion: BigDecimal? = null,

    /**
     * Which voice a [ModelKind.SPEECH] model reads in.
     *
     * Null falls back to the installation's `speech-default-voice` rather than
     * sending no voice at all: the OpenAI SDK requires the field, so there is no
     * longer a way to leave the choice to the server.
     *
     * The names belong to the provider — OpenAI knows `alloy`, a local server
     * knows its own — so this is text rather than a list of options this would
     * have to keep correct for every provider that exists.
     */
    @Column(length = 80)
    var voice: String? = null,

    /**
     * Whether a [ModelKind.SPEECH] model is handed text with its empty lines
     * taken out.
     *
     * A blank line is a thing the eye reads and the ear cannot. Readers differ
     * on what to do with one - some pause for an uncomfortably long time, some
     * treat it as the end of the utterance and clip what follows, and some read
     * the answer's shape as hesitation that was never in the words. Which of
     * those happens is the reader's business and not something worth detecting,
     * so this is a switch rather than a rule.
     *
     * On the model rather than on the workspace because it is a fact about the
     * reader: the same answer sent to two speech models wants this on for one
     * and off for the other, and a workspace setting would make somebody choose
     * for both.
     *
     * False, so an installation that has not been asked reads exactly what it
     * read before. What it changes is the text handed over, never where an
     * answer is cut - the cuts are made before this, and under paragraph
     * chunking they are made *on* these lines.
     */
    @Column(name = "speech_skip_empty_lines", nullable = false)
    var skipEmptyLines: Boolean = false,

    /**
     * What one picture costs on a [ModelKind.IMAGE] model; null is not recorded.
     *
     * Its own price rather than the two beside it because these models are not
     * billed per token — they are billed per image, at a size — and an image
     * call reports no tokens at all. Costing one with [inputCostPerMillion]
     * would multiply a price by nought and report a month of drawing as free,
     * which is the one number this must never print.
     *
     * Null rather than zero for the reason [ModelPricing] gives throughout: no
     * price recorded is not a price of nothing, and a caller shows nothing where
     * it gets null.
     */
    @Column(name = "image_cost_per_image", precision = 12, scale = 4)
    var imageCostPerImage: BigDecimal? = null,

    /**
     * Whether a video attached to a chat message is sent to this model as
     * itself, as a `video_url` part of the turn.
     *
     * A switch rather than something detected, because nothing in the OpenAI
     * shape says whether a model watches video: Qwen-VL behind vLLM does, the
     * same server running a text model refuses the part, and a picture model
     * that ignores an image part it cannot read does not ignore a video it
     * cannot decode - it fails the request. Off, so a model nobody has said
     * this about is refused a video in a sentence before the provider is
     * called, rather than being sent megabytes it answers with an error or an
     * apology. Only a provider [ChatParameters] declares
     * [ChatParameters.TAKES_VIDEO] for may hold it on.
     */
    @Column(name = "takes_video", nullable = false)
    var takesVideo: Boolean = false,

    /**
     * Whether a sound attached to a chat message - mp3, wav, flac - is sent to
     * this model as itself, as an `input_audio` part of the turn.
     *
     * A switch for the reason [takesVideo] is one: OpenAI's audio models and a
     * llama.cpp server with an audio projector hear it, the same endpoints'
     * other models answer the part with a 400. Off, so a model nobody has said
     * this about is refused audio in a sentence before the provider is called.
     * Only a provider [ChatParameters] declares [ChatParameters.TAKES_AUDIO]
     * for may hold it on; [AudioInput] says which formats each one reads.
     */
    @Column(name = "takes_audio", nullable = false)
    var takesAudio: Boolean = false,

    /**
     * What this model's pictures must not contain, sent as the negative prompt
     * of a drawing that names none of its own. Null is none. Only a provider
     * whose type [ProviderType.takesNegativePrompt] may hold one. Issue #657.
     */
    @Column(name = "negative_prompt", columnDefinition = "text")
    var negativePrompt: String? = null,

    // prices_from, prices_filled and prices_checked (V762, SQLite V441) are
    // left unmapped on purpose: they held a price list's fill that was taken
    // out before any release, the migrations had already run on databases
    // that exist, and ddl-auto validate does not mind a column nobody maps.
)

/**
 * What one model did on one day.
 *
 * Latency is summed rather than averaged, because an average of averages is not
 * an average: the mean over a window is the total time over the total requests.
 */
@Entity
@Table(name = "model_usage_day")
class ModelUsageDay(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "model_id", nullable = false)
    val modelId: Long,

    @Column(nullable = false)
    val day: LocalDate,

    @Column(nullable = false)
    var requests: Int = 0,

    @Column(name = "input_tokens", nullable = false)
    var inputTokens: Long = 0,

    @Column(name = "output_tokens", nullable = false)
    var outputTokens: Long = 0,

    /** Of [inputTokens], how many the provider served from its prompt cache. */
    @Column(name = "cached_tokens", nullable = false)
    var cachedTokens: Long = 0,

    /** Of [inputTokens], how many the provider wrote into its prompt cache. */
    @Column(name = "cache_write_tokens", nullable = false)
    var cacheWriteTokens: Long = 0,

    @Column(name = "latency_millis_total", nullable = false)
    var latencyMillisTotal: Long = 0,
)

interface ModelProviderRepository : JpaRepository<ModelProvider, Long> {

    fun findByWorkspaceId(workspaceId: Long, sort: Sort): List<ModelProvider>

    fun findByWorkspaceIdAndName(workspaceId: Long, name: String): ModelProvider?

    /** Who is reading a variable, which is what stands between it and a delete. */
    fun findByWorkspaceIdAndSecretVariableId(workspaceId: Long, secretVariableId: Long): List<ModelProvider>
}

interface LlmModelRepository : JpaRepository<LlmModel, Long> {

    fun findByProviderIdIn(providerIds: Collection<Long>, sort: Sort): List<LlmModel>

    fun findByProviderIdAndName(providerId: Long, name: String): LlmModel?

    fun findByProviderId(providerId: Long): List<LlmModel>
}

interface ModelUsageRepository : JpaRepository<ModelUsageDay, Long> {

    fun findByModelIdAndDayBetweenOrderByDayAsc(
        modelId: Long,
        from: LocalDate,
        to: LocalDate,
    ): List<ModelUsageDay>

    /** The row a call adds itself to; there is one per model per day. */
    fun findByModelIdAndDay(modelId: Long, day: LocalDate): ModelUsageDay?

    /**
     * Adds one call to the day's row, creating it if this is the first, in
     * one statement. Issue #599.
     *
     * Read-then-write raced twice over: two first calls both inserted, and the
     * loser's retry ran in a transaction Postgres had already aborted, so its
     * usage was lost; and two calls that both read the row both wrote back the
     * old count plus one. `ON CONFLICT ... DO UPDATE` is atomic on both
     * engines and adds to whatever the row holds at that moment. The
     * conflict target is `uk_model_usage_day`, which both schemas carry.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
        nativeQuery = true,
        value = """
            INSERT INTO model_usage_day (model_id, day, requests, input_tokens, output_tokens, cached_tokens, cache_write_tokens, latency_millis_total)
            VALUES (:modelId, :day, 1, :inputTokens, :outputTokens, :cachedTokens, :cacheWriteTokens, :millis)
            ON CONFLICT (model_id, day) DO UPDATE SET
                requests = model_usage_day.requests + 1,
                input_tokens = model_usage_day.input_tokens + excluded.input_tokens,
                output_tokens = model_usage_day.output_tokens + excluded.output_tokens,
                cached_tokens = model_usage_day.cached_tokens + excluded.cached_tokens,
                cache_write_tokens = model_usage_day.cache_write_tokens + excluded.cache_write_tokens,
                latency_millis_total = model_usage_day.latency_millis_total + excluded.latency_millis_total
        """,
    )
    fun addCall(
        @Param("modelId") modelId: Long,
        @Param("day") day: LocalDate,
        @Param("inputTokens") inputTokens: Long,
        @Param("outputTokens") outputTokens: Long,
        @Param("millis") millis: Long,
        @Param("cachedTokens") cachedTokens: Long = 0,
        @Param("cacheWriteTokens") cacheWriteTokens: Long = 0,
    ): Int
}

class ModelProviderNotFoundException(id: Long) : RuntimeException("No model provider with id $id")

class ModelProviderNameTakenException(name: String) :
    RuntimeException("A provider named \"$name\" already exists in this workspace")

class ModelProviderNameInvalidException : RuntimeException("A provider name is required")

class ModelProviderEndpointInvalidException : RuntimeException("A provider API endpoint is required")

class ModelNotFoundException(id: Long) : RuntimeException("No model with id $id")

class ModelNameTakenException(name: String) :
    RuntimeException("A model named \"$name\" already exists on this provider")

class ModelNameInvalidException : RuntimeException("A model name is required")

/**
 * A decision model under a provider that is not one, or anything else under a
 * provider that is. The two speak different APIs entirely - a chat model sent
 * `/v1/systemone` answers 404, and a decision model handed a conversation has
 * nothing to say - so the pairing is refused where it is made. Issue #577.
 */
class ModelKindNotOfferedException(provider: String, kind: ModelKind, type: ProviderType) : RuntimeException(
    when {
        kind == ModelKind.DECISION -> "$provider is not a decision model provider, so it has no decision models"
        type == ProviderType.SYSTEM_ONE -> "$provider is a decision model provider, so its models are decision models"
        kind == ModelKind.UPSCALE -> "$provider is not a Stable Diffusion WebUI, so it has no upscale models"
        type == ProviderType.GEMINI ->
            "$provider is Gemini, whose OpenAI-compatible surface serves chat models only; add a ${kind.name.lowercase()} model under a provider that offers one"
        else -> "$provider is a Stable Diffusion WebUI, so its models are upscale models"
    },
)

/**
 * The pairings of provider and model kind that can be called: see
 * [ModelKindNotOfferedException]. A Stable Diffusion WebUI holds upscale models
 * and only those, for the same reason: upscaling is its own API, and nothing
 * else speaks it. A Gemini provider holds none of the kinds that are a path
 * of their own on the OpenAI shape - speech, transcription, pictures, video -
 * because Google's OpenAI-compatible surface serves none of them to the
 * clients here; a model of one would be saved only to be refused at every call.
 */
fun requireKindOffered(provider: ModelProvider, kind: ModelKind) {
    val pairs = (provider.type == ProviderType.SYSTEM_ONE) == (kind == ModelKind.DECISION) &&
        (provider.type == ProviderType.STABLE_DIFFUSION_WEBUI) == (kind == ModelKind.UPSCALE) &&
        !(provider.type == ProviderType.GEMINI && kind in GEMINI_WITHHELD)
    if (!pairs) throw ModelKindNotOfferedException(provider.name, kind, provider.type)
}

class ModelIdInvalidException : RuntimeException("A model id is required")

/**
 * A model asked to move to a provider in another workspace.
 *
 * Refused rather than carried across: a model belongs to its workspace through
 * its provider, and every agent and setting pointing at it is that workspace's,
 * so a move across would hand one workspace's choices another's key.
 */
class ModelProviderInAnotherWorkspaceException(name: String) :
    RuntimeException("A model can only move to a provider in its own workspace, and \"$name\" is in another")

/**
 * Asking a provider what it offers did not get an answer.
 *
 * Carries the provider's own words, because "could not discover models" tells
 * nobody whether the key is wrong, the endpoint is wrong, or the box is off.
 */
class ModelDiscoveryFailedException(name: String, reason: String) :
    RuntimeException("Could not ask $name what it offers: $reason")

/** The kinds a Gemini provider does not hold: see [requireKindOffered]. */
private val GEMINI_WITHHELD = setOf(ModelKind.TRANSCRIPTION, ModelKind.SPEECH, ModelKind.IMAGE, ModelKind.VIDEO)
