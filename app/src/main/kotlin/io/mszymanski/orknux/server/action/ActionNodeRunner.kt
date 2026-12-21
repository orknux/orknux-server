package io.mszymanski.orknux.server.action

import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.workflow.execution.WorkflowExecutionRepository
import io.mszymanski.orknux.workflow.script.ScriptOrigin
import io.mszymanski.orknux.server.condition.ConditionEvaluator
import io.mszymanski.orknux.connector.connection.Delivery
import io.mszymanski.orknux.connector.connection.HttpAnswer
import io.mszymanski.orknux.connector.connection.MailDelivery
import io.mszymanski.orknux.connector.connection.MailMessage
import io.mszymanski.orknux.connector.connection.OutgoingHttp
import io.mszymanski.orknux.connector.connection.OutgoingMail
import io.mszymanski.orknux.connector.connection.OutgoingMessages
import io.mszymanski.orknux.server.plugin.PluginActionView
import io.mszymanski.orknux.server.plugin.PluginActions
import io.mszymanski.orknux.server.plugin.PluginRepository
import io.mszymanski.orknux.server.workflow.NodeExpressions
import io.mszymanski.orknux.server.workflow.StepSpeech
import io.mszymanski.orknux.server.workflow.StepSpoken
import io.mszymanski.orknux.server.condition.ConditionNotDecidableException
import io.mszymanski.orknux.server.condition.WorkflowConditionRepository
import io.mszymanski.orknux.workflow.execution.ExecutionStep
import io.mszymanski.orknux.workflow.execution.KIND_RUNNER_ORDER
import io.mszymanski.orknux.workflow.execution.LogLevel
import io.mszymanski.orknux.workflow.execution.NodeKind
import io.mszymanski.orknux.workflow.execution.NodeRunner
import io.mszymanski.orknux.workflow.execution.PermanentFailure
import io.mszymanski.orknux.workflow.execution.RunLogger
import io.mszymanski.orknux.workflow.execution.StepResult
import io.mszymanski.orknux.workflow.execution.StepStatus
import io.mszymanski.orknux.workflow.script.ScriptResult
import io.mszymanski.orknux.workflow.script.ScriptRunner
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.time.OffsetDateTime

/**
 * Runs an action node.
 *
 * What it does is the action's business: a function call runs the workspace's
 * JavaScript in the sandbox, a send goes out through one of its connections, a
 * request calls an endpoint, a mail leaves through its SMTP server. A wait holds
 * the run until its condition holds or its time passes.
 *
 * A wait holds nothing while it waits. It answers the question it was given,
 * and if the answer is not yet it parks the step and says when to come back;
 * the delay belongs to whatever is carrying the run. So a wait costs no thread,
 * survives a restart, and may be as long as the run itself is allowed to be.
 *
 * This lives in `app` because it needs the catalogue, and it is a `NodeRunner`
 * because that is the seam the execution module leaves for exactly this.
 */
@Component
@Order(KIND_RUNNER_ORDER)
class ActionNodeRunner(
    private val actions: WorkflowActionRepository,
    private val headers: ActionHeaders,
    private val functions: WorkflowFunctionRepository,
    private val scripts: ScriptRunner,
    private val caller: FunctionCaller,
    private val conditions: WorkflowConditionRepository,
    private val evaluator: ConditionEvaluator,
    private val mapper: ObjectMapper,
    private val expressions: NodeExpressions,
    private val messages: OutgoingMessages,
    private val http: OutgoingHttp,
    private val mail: OutgoingMail,
    /**
     * Only to name the workflow in a line a function writes.
     *
     * One indexed read by id, against a sandbox call that is milliseconds of
     * JavaScript, and it turns "which run said this" into something a person
     * can answer without matching on the clock.
     */
    private val executions: WorkflowExecutionRepository,
    /** What lets a node say something out loud; see [StepSpeech]. */
    private val speech: StepSpeech,
    /** The plugin a PLUGIN_ACTION names, and what that plugin declares. Issue #438. */
    private val plugins: PluginRepository,
    private val pluginActions: PluginActions,
    /** Orknux's own action that fills a memory catalog from a file; see [PluginActions.BUILT_IN_KEY]. */
    private val memoryImport: io.mszymanski.orknux.server.memory.MemoryImportAction,
    /** Where what a function said on its way is written, under its step; see [logged]. */
    private val runLog: RunLogger,
    /** The numbers this reads from Admin -> Settings. Issue #453. */
    private val tuning: Tuning = Tuning.DEFAULTS,
) : NodeRunner {

    override fun supports(kind: NodeKind): Boolean = kind == NodeKind.ACTION

    /**
     * A research's own step, cut short by a restart, is run again.
     *
     * The rule is #448's: a function's step that died is failed, because
     * nothing says how far it got. A research step is the exception that rule
     * leaves room for - Plan, Gather, Follow up and Write read and ask a model
     * and write on the research, nothing outside it, so running one again
     * costs the model's time and repeats nothing anybody would see twice.
     * Failing it left a research stopped at "interrupted by a restart" every
     * time the server was restarted under one. Save is not among them: it
     * files the report on the Artifacts page, and a second go files a second.
     *
     * Only the release's own functions, unedited - an edited copy is the
     * workspace's code, which this knows nothing about - and only as many
     * times as [Tunable.RESEARCH_RESUME_AFTER_RESTART] says, the dead
     * attempt counted, so a step that is itself what kills the server is not
     * run for ever.
     */
    override fun asksAgainAfterRestart(step: ExecutionStep): Boolean {
        if (step.attempts > tuning[Tunable.RESEARCH_RESUME_AFTER_RESTART]) return false
        val action = step.actionId?.let { actions.findByIdOrNull(it) }?.takeIf { it.subtype == ActionSubtype.FUNCTION } ?: return false
        val function = action.functionId?.let { functions.findByIdOrNull(it) } ?: return false
        return function.scope == FunctionScope.EMBEDDED && function.editedAt == null && function.name in RESEARCH_RESUMABLE
    }

    /** Which run a line belongs to: the execution, and the workflow it is of. */
    private fun originOf(step: ExecutionStep) = ScriptOrigin(
        workflowId = executions.findByIdOrNull(step.executionId)?.workflowId,
        executionId = step.executionId,
    )

    override fun run(step: ExecutionStep, input: String?, trigger: String?): StepResult {
        val actionId = step.actionId
            ?: return StepResult(StepStatus.SKIPPED, "${step.name} names no action, so there was nothing to run.")
        val action = actions.findByIdOrNull(actionId)
            ?: return StepResult(StepStatus.SKIPPED, "The action ${step.name} ran has been deleted.")

        return when (action.subtype) {
            ActionSubtype.FUNCTION -> callFunction(action, step, input, trigger)
            ActionSubtype.PLUGIN_ACTION -> callPluginAction(action, step, input, trigger)
            ActionSubtype.INLINE_CONDITION -> waitFor(step, action, input) { holds(action, input) }
            ActionSubtype.CONDITION -> waitForSavedCondition(step, action, input)
            ActionSubtype.TIME -> waitForTime(step, action, input)
            ActionSubtype.OUTGOING_CONNECTION -> send(action, step, input, trigger)
            ActionSubtype.SEND_EMAIL -> sendMail(action, step, input, trigger)

            ActionSubtype.HTTP_REQUEST -> request(action, step, input, trigger)
            ActionSubtype.SPEAK -> speak(action, step, input, trigger)
        }
    }

    /**
     * Says what the node says, and leaves the audio with the run.
     *
     * Issue #264. What it hands on is where the file is rather than the file:
     * the next node sends it through a connection the way it would send anything
     * else, and the bytes are on the run for anybody who wants to listen.
     *
     * A refusal is a skipped step rather than a failed one, which is the rule
     * the waiting actions keep: a workspace with no speech model chosen is a
     * thing somebody has not set up, not a run that went wrong.
     */
    private fun speak(action: WorkflowAction, step: ExecutionStep, input: String?, trigger: String?): StepResult {
        val given = expressions.parse(input)
        val started = expressions.parse(trigger)
        val byName = expressions.mappingsOf(step)

        /*
         * The node's words where it has its own, and the action's otherwise -
         * the same precedence every other action here keeps. "Read this out" is
         * the action; which summary is the node's.
         */
        val said = byName[ActionParameters.SPEECH]
            ?.let { expressions.textOf(it, given, started) }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: action.speechText.orEmpty()

        return when (
            val spoken = speech.speak(
                executionId = step.executionId,
                nodeKey = step.nodeKey,
                workspaceId = action.workspaceId,
                text = said,
                modelId = action.speechModelId,
                voice = action.speechVoice,
            )
        ) {
            is StepSpoken.Refused -> StepResult(StepStatus.SKIPPED, "${step.name} said nothing: ${spoken.reason}")
            is StepSpoken.Spoke -> StepResult(
                StepStatus.COMPLETED,
                // Beside what reached this step, the way every other action here
                // hands its answer on.
                expressions.alongsideJson(
                    step.outputName ?: DEFAULT_OUTPUT,
                    mapper.writeValueAsString(
                        mapOf(
                            "url" to "/api/executions/speech/${spoken.speech.id}",
                            "filename" to spoken.speech.filename,
                            // How long it runs for, which is the one thing about
                            // a sound file a later condition might branch on.
                            "seconds" to (spoken.millis / 1000.0),
                        ),
                    ),
                    input,
                ),
            )
        }
    }

    /**
     * Sends what the node says, through the connection the action points at.
     *
     * The node's own parameters decide where it goes and what it says, so two
     * nodes running the same action can answer two different people. Nothing
     * here touches a credential: [OutgoingMessages] holds the connection and
     * reports what happened.
     */
    private fun send(action: WorkflowAction, step: ExecutionStep, input: String?, trigger: String?): StepResult {
        val connectionId = action.connectionId
            ?: return StepResult(StepStatus.SKIPPED, "${action.name} names no connection to send through.")

        val given = expressions.parse(input)
        val started = expressions.parse(trigger)
        val byName = expressions.mappingsOf(step)
        fun resolved(name: String) = byName[name]?.let { expressions.textOf(it, given, started) }?.trim().orEmpty()

        val target = resolved(ActionParameters.TARGET).ifEmpty { action.targetName.orEmpty() }
        val content = resolved(ActionParameters.CONTENT).ifEmpty { action.content.orEmpty() }

        // Neither is a failure worth stopping a run over: a node still being
        // drawn has blanks, and saying what is missing beats a Slack error.
        if (target.isEmpty()) return StepResult(StepStatus.SKIPPED, "${step.name} has nobody to send to.")
        if (content.isEmpty()) return StepResult(StepStatus.SKIPPED, "${step.name} has nothing to say.")

        // Replying in a thread needs the message being replied to. Blank sends
        // to the channel instead, which is what a plain send has always meant.
        val threadTs = resolved(ActionParameters.THREAD_TS).takeIf { it.isNotEmpty() }

        // Only through this workspace's own connections, whatever id was saved. #588.
        return when (val delivery = messages.send(connectionId, target, content, threadTs, on = action.workspaceId)) {
            is Delivery.Sent -> StepResult(
                StepStatus.COMPLETED,
                expressions.namedJson(
                    step.outputName,
                    mapper.writeValueAsString(mapOf("channel" to delivery.channel, "ts" to delivery.ts)),
                ),
            )

            is Delivery.NotPossible -> StepResult(StepStatus.SKIPPED, "${step.name} sent nothing: ${delivery.reason}.")

            // Somebody meant this to send, and it did not.
            // What it tried, not only what went wrong. `channel_not_found` says
            // nothing about the fact that `target` was wired to the message text
            // rather than to a channel — and that is the mistake it usually is.
            is Delivery.Refused -> throw ActionFailedException(
                "${step.name} could not send to \"${target.take(TARGET_IN_ERROR)}\": ${delivery.reason}",
                // Slack answering is an answer: a channel that does not exist
                // will not exist on the third attempt either.
                permanent = true,
            )
        }
    }

    /**
     * Sends a mail, through the SMTP connection the action points at.
     *
     * The node's parameters decide all of it - who it goes to, what it is about,
     * what it says - so one "Notify by mail" action serves every node that needs
     * to tell somebody something. Nothing here touches the password:
     * [OutgoingMail] holds the connection and reports what happened.
     *
     * What is missing is reported rather than sent: a node still being drawn has
     * blanks, and a mail with no subject and no body is not one anybody meant.
     */
    private fun sendMail(action: WorkflowAction, step: ExecutionStep, input: String?, trigger: String?): StepResult {
        val connectionId = action.connectionId
            ?: return StepResult(StepStatus.SKIPPED, "${action.name} names no mail server to send through.")

        val given = expressions.parse(input)
        val started = expressions.parse(trigger)
        val byName = expressions.mappingsOf(step)
        fun resolved(name: String) = byName[name]?.let { expressions.textOf(it, given, started) }?.trim().orEmpty()

        val to = addresses(resolved(ActionParameters.TO).ifEmpty { action.emailTo.orEmpty() })
        val subject = resolved(ActionParameters.SUBJECT).ifEmpty { action.emailSubject.orEmpty() }
        val body = resolved(ActionParameters.BODY).ifEmpty { action.content.orEmpty() }

        if (to.isEmpty()) return StepResult(StepStatus.SKIPPED, "${step.name} has nobody to send to.")
        if (subject.isEmpty() && body.isEmpty()) {
            return StepResult(StepStatus.SKIPPED, "${step.name} has nothing to say.")
        }

        val message = MailMessage(
            to = to,
            subject = subject,
            body = body,
            cc = addresses(resolved(ActionParameters.CC).ifEmpty { action.emailCc.orEmpty() }),
            replyTo = resolved(ActionParameters.REPLY_TO).ifEmpty { action.emailReplyTo.orEmpty() }.ifEmpty { null },
        )

        return when (val delivery = mail.send(connectionId, message, on = action.workspaceId)) {
            is MailDelivery.Sent -> StepResult(
                StepStatus.COMPLETED,
                expressions.namedJson(
                    step.outputName,
                    mapper.writeValueAsString(mapOf("messageId" to delivery.messageId, "recipients" to delivery.to)),
                ),
            )

            is MailDelivery.NotPossible ->
                StepResult(StepStatus.SKIPPED, "${step.name} sent no mail: ${delivery.reason}.")

            /*
             * Somebody meant this to send, and it did not. Which recipients it
             * tried, because a rejected address is nearly always the one that was
             * wired to the wrong field, and that is not something the server's
             * reply on its own would say.
             */
            is MailDelivery.Refused -> throw ActionFailedException(
                "${step.name} could not send to \"${to.joinToString(", ").take(TARGET_IN_ERROR)}\": ${delivery.reason}",
                permanent = delivery.permanent,
            )
        }
    }

    /**
     * A written list of addresses as the ones it names.
     *
     * Commas and semicolons both, because a mail client accepts either and
     * somebody pasting a list from Outlook gets semicolons. Blanks are dropped
     * rather than sent, so a trailing comma is not an empty recipient the server
     * rejects the whole message over.
     */
    private fun addresses(written: String): List<String> =
        written.split(',', ';').map(String::trim).filter { it.isNotEmpty() }

    /**
     * Calls whatever the node points at, and hands the answer on.
     *
     * The URL and the body are the node's to vary, the same way a send's target and
     * content are: two nodes running one action can call two addresses. Method and
     * headers stay the definition's — they say what kind of call this is, which is a
     * property of the action rather than of one use of it.
     *
     * What comes back is a map: status, whether it was in the 200s, and the body —
     * parsed when it is JSON, so a later node reads fields off it rather than a
     * string it has to parse itself.
     */
    private fun request(action: WorkflowAction, step: ExecutionStep, input: String?, trigger: String?): StepResult {
        val given = expressions.parse(input)
        val started = expressions.parse(trigger)
        val byName = expressions.mappingsOf(step)
        fun resolved(name: String) = byName[name]?.let { expressions.textOf(it, given, started) }?.trim().orEmpty()

        val url = resolved(ActionParameters.URL).ifEmpty { action.url.orEmpty() }
        if (url.isEmpty()) return StepResult(StepStatus.SKIPPED, "${step.name} has no URL to call.")

        val body = resolved(ActionParameters.BODY).ifEmpty { action.content.orEmpty() }
        val method = action.method?.trim()?.ifEmpty { null } ?: "GET"

        /*
         * The headers are read now, not when the action was saved, so a header
         * pointing at a variable sends what the variable holds today. A reference
         * that comes to nothing stops the step here: the alternative is a request
         * that quietly went out without its authorization and a 401 that explains
         * none of it. Permanent, because a variable does not appear because
         * something was tried a second time.
         */
        val sent = try {
            headers.sentBy(action)
        } catch (unresolved: ActionHeaderUnresolvedException) {
            throw ActionFailedException("${step.name} did not call \"${url.take(URL_IN_ERROR)}\": " +
                "${unresolved.message}", permanent = true)
        }

        return when (val answer = http.call(url, method, sent, body)) {
            is HttpAnswer.Answered -> answered(action, step, answer, method, url, input)

            /*
             * The call was not made and would not be worth making again — a URL that
             * is not one, or a host this must not reach. Permanent, so the run stops
             * here instead of trying twice more at something that has to be edited.
             */
            is HttpAnswer.Refused -> throw ActionFailedException(
                "${step.name} did not call \"${url.take(URL_IN_ERROR)}\": ${answer.reason}",
                permanent = true,
            )

            // Nothing came back. That is the kind of thing that works on the retry.
            is HttpAnswer.Unreachable -> throw ActionFailedException(
                "${step.name} could not reach \"${url.take(URL_IN_ERROR)}\": ${answer.reason}",
                permanent = false,
            )
        }
    }

    /**
     * What to make of an answer.
     *
     * A 2xx is the step's result. Anything else is a failure, and which kind matters:
     * a 4xx is the request being wrong — the same request will be just as wrong in
     * thirty seconds — while a 5xx is the other end having a bad moment, which is
     * exactly what retrying is for.
     */
    private fun answered(
        action: WorkflowAction,
        step: ExecutionStep,
        answer: HttpAnswer.Answered,
        method: String,
        url: String,
        input: String?,
    ): StepResult {
        val summary = "$method ${url.take(URL_IN_ERROR)} answered ${answer.status}"

        return when (answer.status) {
            in 200..299 -> StepResult(
                StepStatus.COMPLETED,
                // Beside what reached this step; see the note in callFunction.
                expressions.alongsideJson(
                    step.outputName ?: DEFAULT_OUTPUT,
                    mapper.writeValueAsString(shapeOf(answer)),
                    input,
                ),
            )

            in 400..499 -> throw ActionFailedException("${step.name}: $summary. ${detail(answer)}", permanent = true)
            else -> throw ActionFailedException("${step.name}: $summary. ${detail(answer)}", permanent = false)
        }
    }

    /** The answer as the rest of the run sees it. */
    private fun shapeOf(answer: HttpAnswer.Answered): Map<String, Any?> = mapOf(
        "status" to answer.status,
        "ok" to (answer.status in 200..299),
        /*
         * Parsed where it is JSON, and left as text where it is not. A workflow that
         * asked for JSON should be able to point at a field; one that fetched a CSV
         * should still get its CSV rather than an error about it not being JSON.
         */
        "body" to jsonOrText(answer),
    )

    private fun jsonOrText(answer: HttpAnswer.Answered): Any? {
        val looksJson = answer.contentType?.contains("json", ignoreCase = true) == true
        if (!looksJson) return answer.body
        return runCatching { mapper.readTree(answer.body) }.getOrDefault(answer.body)
    }

    /** Enough of a failing body to see what was wrong, without pasting a web page into a log. */
    private fun detail(answer: HttpAnswer.Answered): String =
        answer.body.trim().replace(WHITESPACE, " ").take(BODY_IN_ERROR).ifEmpty { "It said nothing." }

    /**
     * Calls the workspace's function with the arguments the node passes it.
     *
     * Everything crossing into the script is JSON: an argument is either the
     * value the node holds, quoted as the string it is, or the field it refers
     * to, taken from what the run is carrying with its own shape intact. What
     * comes back is the JSON the script returned, which is what the next node
     * is handed.
     */
    private fun callFunction(action: WorkflowAction, step: ExecutionStep, input: String?, trigger: String?): StepResult {
        val function = action.functionId?.let { functions.findByIdOrNull(it) }
            // Another workspace's own function is not one this action may call,
            // with that workspace's variables behind it; a plugin's or a
            // built-in one belongs to none. Issue #588.
            ?.takeIf { it.scope != FunctionScope.WORKSPACE || it.workspaceId == action.workspaceId }
            ?: return StepResult(StepStatus.SKIPPED, "The function ${action.name} calls has been deleted.")

        val given = expressions.parse(input)
        val started = expressions.parse(trigger)
        // The node's mappings, carried onto the step when the run started. The
        // action's own are only ever a seed for a node, so reading them here
        // would run a binding nobody chose.
        val byName = expressions.mappingsOf(step).mapValues { (_, binding) -> expressions.jsonOf(binding, given, started) }
        // The order the function takes them, not the order they were mapped. Only
        // the declared ones: an external parameter is not the caller's to fill, so
        // [FunctionCaller] appends the workspace's rather than looking for them
        // among the mappings.
        // A parameter left unset takes its default, where it has one. Before
        // this there was nothing to take and every gap was null, which is why
        // a plugin spelled "unset" as a value and explained it in a sentence.
        val arguments = function.params.map { byName[it.name] ?: it.defaultJson ?: "null" }

        // The same call the editor's Run makes, through the same class, because a
        // test run that took another path would be testing another thing.
        // Which run this belongs to, so a line a function writes can be found
        // against the execution that produced it rather than by the clock.
        val result = caller.call(
            function,
            arguments,
            contextFor(action),
            action.workspaceId,
            origin = originOf(step),
        )
        logged(step, result)

        return when (result) {
            is ScriptResult.Returned -> StepResult(
                StepStatus.COMPLETED,
                /*
                 * Under the name the node gave it, beside what reached this
                 * step rather than instead of it.
                 *
                 * The same correction the image node needed (#333), and the
                 * same symptom: a function that turns an agent's answer into
                 * Slack markup returned a bare string, that string became the
                 * whole payload, and the reply after it lost the channel, the
                 * thread and every field it was going to read - so it said it
                 * had nothing to say. A step's result is something a run gains
                 * on its way past.
                 *
                 * Unnamed, it joins under `result`, which is the port the
                 * action already declares and shows on the node. Handing the
                 * bare value on instead is what did the damage, and "give the
                 * node an output name or it eats the payload" is not a rule
                 * anybody should have to know.
                 */
                expressions.alongsideJson(step.outputName ?: DEFAULT_OUTPUT, result.json ?: "null", input),
            )

            /*
             * Whether this is worth trying again travels with the answer. A
             * script that threw will throw again - it can reach nothing that
             * might have changed in between - so retrying it only reaches the
             * same conclusion three times and writes the same line in the run's
             * history three times. The same is true of the two failures that
             * happen before any script runs: an import that no longer resolves,
             * and a plugin nobody has configured. A script stopped by its clock
             * or refused the memory it asked for is the other case: that was
             * about how busy the machine was, and a quieter one may answer.
             */
            is ScriptResult.Failed -> throw ActionFailedException(
                "${function.name} ${result.reason}",
                permanent = result.settled,
            )
        }
    }

    /**
     * Runs the workflow action a plugin declares, with the node's inputs as one
     * object. Issue #438.
     *
     * The difference from [callFunction] is the shape of the call, and it is
     * the reason this subtype exists. A function takes its arguments in the
     * order its row declares them; an action takes one object keyed by the
     * parameters the plugin declared, each read from the node's binding with
     * its own JSON shape intact - so a trigger's `commands` arrives as the
     * array it is rather than as its string, and a parameter nobody wired is
     * absent rather than null, which is what lets a plugin tell "not told"
     * from "told nothing". Beside it goes the same context a function is told,
     * and the sandbox adds the plugin's settings to it.
     *
     * A plugin that is no longer loaded, or no longer declares the name, fails
     * the step permanently, in a sentence naming both: nothing about trying
     * again would load a plugin somebody unloaded, and the alternative - a
     * skipped step - would let a run that was meant to answer somebody walk
     * quietly past the place it was going to.
     */
    private fun callPluginAction(action: WorkflowAction, step: ExecutionStep, input: String?, trigger: String?): StepResult {
        val key = action.pluginKey?.takeIf { it.isNotBlank() }
        val name = action.pluginAction?.takeIf { it.isNotBlank() }
        if (key == null || name == null) {
            return StepResult(StepStatus.SKIPPED, "${action.name} names no plugin action, so there was nothing to run.")
        }
        if (key == PluginActions.BUILT_IN_KEY) return callBuiltIn(action, step, input, trigger, name)
        val plugin = plugins.findByKey(key)
            ?: throw ActionFailedException(
                "${step.name} runs $name of the $key plugin, which is not loaded",
                permanent = true,
            )
        val declared = pluginActions.declared(plugin, name)
            ?: throw ActionFailedException(
                "${step.name} runs $name, which the $key plugin no longer declares",
                permanent = true,
            )

        val handed = handedTo(declared, step, input, trigger)
        val result = caller.callPluginAction(
            plugin,
            name,
            mapper.writeValueAsString(handed),
            contextFor(action),
            action.workspaceId,
            origin = originOf(step),
        )
        logged(step, result)

        return when (result) {
            is ScriptResult.Returned -> StepResult(StepStatus.COMPLETED, handedOn(step, declared, result.json, input))

            // Whether this is worth trying again travels with the answer; see
            // the note on the same arm in callFunction.
            is ScriptResult.Failed -> throw ActionFailedException(
                "${step.name}: ${action.name} ${result.reason}",
                permanent = result.settled,
            )
        }
    }

    /** What a plugin action is handed: one object keyed by the parameters it declares, from the node's mappings. */
    private fun handedTo(declared: PluginActionView, step: ExecutionStep, input: String?, trigger: String?): ObjectNode {
        val given = expressions.parse(input)
        val started = expressions.parse(trigger)
        // The node's mappings, for the reason callFunction reads them: the
        // action's own are only ever a seed for a node.
        val byName = expressions.mappingsOf(step)
        val handed = mapper.createObjectNode()
        declared.parameters.forEach { parameter ->
            val binding = byName[parameter.name] ?: return@forEach
            val json = expressions.jsonOf(binding, given, started)
            /*
             * A reference that reached nothing is left out rather than sent as
             * null: the field it named is not there, and "absent" is the
             * answer that says so. A value somebody typed is always sent, null
             * included, because typing it was saying something.
             */
            if (binding.reference && json == "null") return@forEach
            handed.set(parameter.name, runCatching { mapper.readTree(json) }.getOrElse { mapper.nodeFactory.textNode(json) })
        }
        return handed
    }

    /**
     * One of Orknux's own actions, named under [PluginActions.BUILT_IN_KEY]:
     * handed what its declaration asks for, as a plugin's is, and answering
     * the same way. A refusal is permanent - the file will not read better on
     * a second try.
     */
    private fun callBuiltIn(action: WorkflowAction, step: ExecutionStep, input: String?, trigger: String?, name: String): StepResult {
        val declared = pluginActions.declared(PluginActions.BUILT_IN_KEY, name)
            ?: throw ActionFailedException("${step.name} runs $name, which Orknux does not have", permanent = true)
        val handed = handedTo(declared, step, input, trigger)
        val answer = when (name) {
            io.mszymanski.orknux.server.memory.MemoryImportAction.NAME -> try {
                memoryImport.run(action.workspaceId, handed)
            } catch (refused: io.mszymanski.orknux.server.memory.MemoryImportAction.Refused) {
                throw ActionFailedException("${step.name}: ${action.name} ${refused.why}", permanent = true)
            }
            else -> throw ActionFailedException("${step.name} runs $name, which Orknux does not have", permanent = true)
        }
        tell(step, LogLevel.INFO, "${step.name}: $answer")
        return StepResult(StepStatus.COMPLETED, handedOn(step, declared, mapper.writeValueAsString(answer), input))
    }

    /** A line in the run's log, where there is a run: a step a project automation runs by itself has none ([NO_RUN]). */
    private fun tell(step: ExecutionStep, level: LogLevel, words: String) {
        if (step.executionId != NO_RUN) runLog.write(step.executionId, step.nodeKey, level, words)
    }

    /**
     * What a function or a plugin action said on its way - its `orknux.log`
     * lines, or an embedded step's account of what it did - written to the
     * run's log under this step, so the run page shows it beside the step it
     * belongs to, in the order it was said and before the line the step ends
     * on. Written whether the call answered or threw: a call that stopped
     * halfway is the one whose lines are most worth reading.
     *
     * Each line is `level words`, as the sandbox keeps it. An error is an
     * error in the run's log; a warning keeps its word, because the run's log
     * has no level for it; the rest is information. How many there are was
     * already bounded where they were said, by `script.log.lines`.
     */
    private fun logged(step: ExecutionStep, result: ScriptResult) {
        val said = when (result) {
            is ScriptResult.Returned -> result.logs
            is ScriptResult.Failed -> result.logs
        }
        said.forEach { line ->
            val level = line.substringBefore(' ')
            val words = line.substringAfter(' ', line).trim().ifEmpty { return@forEach }
            when (level) {
                "error" -> tell(step, LogLevel.ERROR, words)
                "warn" -> tell(step, LogLevel.INFO, "Warning: $words")
                else -> tell(step, LogLevel.INFO, words)
            }
        }
    }

    /**
     * What a plugin action's answer becomes on its way to the next node.
     *
     * Under the node's output name where it gave one, which is the node asking
     * for a namespace. Otherwise an object's fields go beside what reached the
     * step under their own names, because those are the names the plugin
     * declared as outputs and the ports the node shows - a later node reading
     * `ts` should find `ts`, not `result.ts`. Anything that is not an object
     * of declared fields joins under `result`, the way a function's answer
     * does, so the payload is never replaced: a step's result is something a
     * run gains on its way past (#333).
     */
    private fun handedOn(step: ExecutionStep, declared: PluginActionView, json: String?, input: String?): String {
        val answered = json ?: "null"
        val named = step.outputName?.trim()?.takeIf { it.isNotEmpty() }
        if (named != null) return expressions.alongsideJson(named, answered, input)

        val parsed = runCatching { mapper.readTree(answered) }.getOrNull()
        if (declared.outputs.isEmpty() || parsed == null || !parsed.isObject) {
            return expressions.alongsideJson(DEFAULT_OUTPUT, answered, input)
        }
        val before = expressions.parse(input)
        val merged = if (before != null && before.isObject) before.deepCopy() as ObjectNode else mapper.createObjectNode()
        parsed.properties().forEach { (field, value) -> merged.set(field, value) }
        return mapper.writeValueAsString(merged)
    }

    /** What this step was told to pass, as the planner wrote it down. */
    private fun mappingsOf(step: ExecutionStep): Map<String, String> = step.mappings
        ?.let { runCatching { mapper.readValue(it, Map::class.java) }.getOrNull() }
        ?.entries
        ?.associate { (name, expression) -> name.toString() to expression.toString() }
        .orEmpty()

    /**
     * What a script is told about where it is running.
     *
     * The clock is the reason this exists: a sandbox with no host and no I/O
     * still has `Date`, but a run should agree with the server about when it
     * started rather than each script asking separately.
     */
    private fun contextFor(action: WorkflowAction): String = mapper.writeValueAsString(
        mapOf(
            "now" to OffsetDateTime.now().toString(),
            "timestamp" to System.currentTimeMillis(),
            "workspaceId" to action.workspaceId,
            "action" to action.name,
        ),
    )

    /**
     * Holds the run until the condition holds, without holding anything to do it.
     *
     * The condition is asked once per visit, and one of three things is true:
     * it holds and the run carries on, it has run out of time and the step
     * fails, or neither, and the step parks until the retry interval is up.
     * Since it is the engine that waits, asking every thirty seconds for a day
     * costs a day of timers rather than a day of thread.
     */
    private fun waitFor(
        step: ExecutionStep,
        action: WorkflowAction,
        input: String?,
        answer: () -> Boolean,
    ): StepResult {
        if (answer()) return StepResult(StepStatus.COMPLETED, input ?: "null")

        val until = deadline(step, action.timeoutSeconds)
        val left = Duration.between(OffsetDateTime.now(), until)
        if (left <= Duration.ZERO) {
            throw ActionFailedException("${action.name} was still waiting when it ran out of time")
        }

        val retry = Duration.ofSeconds((action.retryIntervalSeconds ?: tuning[Tunable.ACTION_RETRY_SECONDS]).toLong())
        val after = minOf(retry, left)
        return park(step, until, after, "${action.name} is waiting; asked again in ${after.toSeconds()}s")
    }

    /** Waits on one of the workspace's conditions, asked again on every retry. */
    private fun waitForSavedCondition(step: ExecutionStep, action: WorkflowAction, input: String?): StepResult {
        val condition = action.conditionId?.let { conditions.findByIdOrNull(it) }
            ?: return StepResult(StepStatus.SKIPPED, "The condition ${action.name} waits on has been deleted.")

        return waitFor(step, action, input) {
            try {
                evaluator.holds(condition, input)
            } catch (failure: ConditionNotDecidableException) {
                // Not yet: the run may still be given what the condition asks
                // about, and the timeout is what decides when to give up.
                log.debug("{} is not decidable yet: {}", condition.name, failure.message)
                false
            }
        }
    }

    /**
     * Waits for a fixed time: the step parks once and is asked again when the
     * time is up, so the duration is bounded by what the run itself may take
     * rather than by anything being held while it passes.
     */
    private fun waitForTime(step: ExecutionStep, action: WorkflowAction, input: String?): StepResult {
        val until = deadline(step, action.durationSeconds)
        val left = Duration.between(OffsetDateTime.now(), until)

        if (left <= Duration.ZERO) {
            log.info("{} waited its {}s", action.name, action.durationSeconds ?: 0)
            return StepResult(StepStatus.COMPLETED, input ?: "null")
        }
        return park(step, until, left, "${action.name} is waiting ${left.toSeconds()}s")
    }

    /**
     * The moment this wait gives up, taken from the step if it has parked before.
     *
     * A resumed wait is the same wait: it counts from when it first parked, not
     * from when whatever is carrying the run came back to it.
     */
    private fun deadline(step: ExecutionStep, seconds: Int?): OffsetDateTime =
        step.waitUntil ?: OffsetDateTime.now().plusSeconds((seconds ?: 0).toLong())

    /** Parks the step, writing down the deadline so the next visit knows it. */
    private fun park(step: ExecutionStep, until: OffsetDateTime, after: Duration, note: String): StepResult {
        step.waitUntil = until
        return StepResult.waiting(after, note)
    }

    /** Evaluates an inline expression in the sandbox, with the step's input as `input`. */
    private fun holds(action: WorkflowAction, input: String?): Boolean {
        val expression = action.conditionExpression ?: return false
        return evaluate(expression, input)
    }

    private fun evaluate(expression: String, input: String?): Boolean {
        val source = """
            export default function condition(input) {
              return Boolean($expression);
            }
        """.trimIndent()

        return when (val result = scripts.call(source, "condition", listOf(input ?: "null"))) {
            is ScriptResult.Returned -> result.json == "true"
            is ScriptResult.Failed -> throw ActionFailedException(
                "the condition ${result.reason}",
                permanent = result.settled,
            )
        }
    }

    companion object {
        /** The run of a step that belongs to none: one a project automation runs by itself. */
        const val NO_RUN = 0L

        /** The research functions a restart may run again; see [asksAgainAfterRestart]. */
        val RESEARCH_RESUMABLE = listOf(
            io.mszymanski.orknux.server.research.ResearchCapability.PLAN,
            io.mszymanski.orknux.server.research.ResearchCapability.GATHER,
            io.mszymanski.orknux.server.research.ResearchCapability.FOLLOW_UP,
            io.mszymanski.orknux.server.research.ResearchCapability.WRITE,
            io.mszymanski.orknux.server.research.ResearchCapability.REVIEW,
            io.mszymanski.orknux.server.research.ResearchCapability.RUN,
        ).map { io.mszymanski.orknux.server.research.ResearchCapability.functionName(it) }.toSet()

        /**
         * What an unnamed action's result is called on its way out.
         *
         * The port the action already declares, so a later node reading
         * `result` reads what the node said it produces. A name is a thing to
         * choose, not a thing to remember: without one this used to hand the
         * bare value on as the whole payload, and the step after it lost the
         * channel, the thread and everything else that arrived.
         */
        const val DEFAULT_OUTPUT = "result"

        val log = LoggerFactory.getLogger(ActionNodeRunner::class.java)

        // How often a wait asks again, when the action does not say, is
        // Tunable.ACTION_RETRY_SECONDS. Issue #453.

        /** Enough of the target to recognise what was wired into it, not a message. */
        const val TARGET_IN_ERROR = 60

        /** Enough of a URL to recognise it in a failure, without a query string filling the log. */
        const val URL_IN_ERROR = 80

        /** Enough of a failing body to see what was wrong, without pasting a web page into it. */
        const val BODY_IN_ERROR = 200

        val WHITESPACE = Regex("""\s+""")
    }
}

/**
 * Raised when an action could not do its work; the step fails with this message.
 *
 *  permanent set when trying again could not give a different answer — a
 *   channel that does not exist, a credential the service rejected. Retrying
 *   those only takes longer to reach the same conclusion.
 */
class ActionFailedException(message: String, override val permanent: Boolean = false) :
    RuntimeException(message), PermanentFailure
