package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.server.usage.Prompter
import io.mszymanski.orknux.server.usage.Prompting
import java.time.Duration
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.server.chat.AgentBriefing
import io.mszymanski.orknux.server.chat.AgentConversation
import io.mszymanski.orknux.server.llm.LlmSessionKeyTooLongException
import io.mszymanski.orknux.connector.connection.SlackFile
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.SessionThinking
import io.mszymanski.orknux.server.llm.SessionMemoryBudgets
import io.mszymanski.orknux.server.workflow.NodeExpressions
import io.mszymanski.orknux.workflow.execution.ExecutionStep
import io.mszymanski.orknux.workflow.execution.KIND_RUNNER_ORDER
import io.mszymanski.orknux.workflow.execution.NodeBinding
import io.mszymanski.orknux.workflow.execution.NodeKind
import io.mszymanski.orknux.workflow.execution.NodeRunner
import io.mszymanski.orknux.workflow.execution.LogLevel
import io.mszymanski.orknux.workflow.execution.RunLogger
import io.mszymanski.orknux.workflow.execution.StepFailedException
import io.mszymanski.orknux.workflow.execution.StepInterrupts
import io.mszymanski.orknux.workflow.execution.StepResult
import io.mszymanski.orknux.workflow.execution.StepStatus
import io.mszymanski.orknux.server.obj.ObjectShapes
import org.springframework.data.repository.findByIdOrNull
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * Runs an agent node: asks the agent what it makes of what reached it.
 *
 * The same runtime a chat with an agent uses, and deliberately so. An agent is
 * one configuration — a model, instructions, granted catalogs — and it should
 * behave the same whether somebody is talking to it or a workflow is. Anything
 * else means two agents with one name, and a difference nobody can see until it
 * matters.
 *
 * What the node is handed becomes the question, and what the agent says becomes
 * the step's output, so the node after it is handed an answer the way it would
 * be handed a function's return value.
 *
 * A model is the one thing a node here talks to that can fail for reasons that
 * are nothing to do with the graph, so every failure leaving this runner says
 * whether it is settled. That word is what the node's retry policy spends
 * attempts on and what Temporal reads before retrying an activity: a request the
 * provider refused for what it said is asked once, and a provider that timed out
 * or said not now is asked again.
 */
@Component
// Ordered like its siblings. Without this it sat where an unannotated bean sits
// — the same place as UnimplementedNodeRunner — so which of the two claimed an
// AGENT node was down to the order the beans happened to be registered in, and
// losing that race means the node is skipped and the run reports success.
@Order(KIND_RUNNER_ORDER)
class AgentNodeRunner(
    /** Who wrote the Slack message this step answers, for the browser tools; see [io.mszymanski.orknux.server.device.SlackRequesters]. */
    private val slackRequesters: io.mszymanski.orknux.server.device.SlackRequesters,
    private val agents: AgentRepository,
    private val briefing: AgentBriefing,
    private val conversation: AgentConversation,
    private val expressions: NodeExpressions,
    private val runLog: RunLogger,
    private val sessions: LlmSessionRecorder,
    /** For the pictures on a message; see [picturesFor]. */
    private val slackFiles: io.mszymanski.orknux.connector.connection.SlackFiles,
    /** Whether the heap can take reading a session back at all; see [Bulkheads]. Issue #616. */
    private val bulkheads: Bulkheads,
    /** What lets an agent inside a run draw; see [io.mszymanski.orknux.server.workflow.StepPictureTools]. */
    private val drawings: io.mszymanski.orknux.server.workflow.StepPictureTools,
    /** What lets it stop when the work is already delivered; see [FinishAnswerTools]. */
    private val finishing: FinishAnswerTools,
    /** The tools every turn in a session is lent - notes, scratchpads, to-dos, the clock, timers, watchers; see [io.mszymanski.orknux.server.chat.SessionSheds]. */
    private val sessionSheds: io.mszymanski.orknux.server.chat.SessionSheds,
    /** The agent's setup, written into the log where it changes; see [AgentDetails]. Issues #391, #441. */
    private val agentDetails: AgentDetails,
    /**
     * Where the step is written down the moment it has a session, rather than
     * when it ends. Issue #464: the engine saves a step when it completes or
     * parks, so a run part-way through a two-minute answer had recorded no
     * session yet - and the session's page, which reads the runs back off
     * exactly that column, showed every run that had finished and not the one
     * talking to it as somebody watched.
     */
    private val steps: io.mszymanski.orknux.workflow.execution.ExecutionStepRepository,
    private val budgets: SessionMemoryBudgets,
    private val shapes: ObjectShapes,
    private val mapper: ObjectMapper,
    /** Where a streaming node hands each message on as it is written; see [StepHandOn]. */
    private val handing: io.mszymanski.orknux.server.workflow.StepHandOn,
    /** What bounds an agent's waiting; see [FinishAnswerTools.Sleeping]. */
    private val settings: io.mszymanski.orknux.server.attachment.InstallationSettings,
    /** The skills a node names by id, loaded before the model starts. Issue #381. */
    private val skills: SkillTool,
    /** Shortens a session that has outgrown its model, rather than dropping its beginning. Issue #523. */
    private val compaction: io.mszymanski.orknux.server.llm.SessionCompaction,
    private val workspaces: io.mszymanski.orknux.server.workspace.WorkspaceRepository,
    /** What arrived for the step's session while it was away; see [SessionInbox]. */
    private val inbox: io.mszymanski.orknux.server.llm.SessionInbox,
    /** Asks the step's agent made that are still running; through a provider for the usual cycle. */
    private val asks: org.springframework.beans.factory.ObjectProvider<io.mszymanski.orknux.server.chat.AgentRunTools>,
    /** What the session's model was sent, sent again as it was; see [io.mszymanski.orknux.server.llm.SessionPrompt]. */
    private val prompts: io.mszymanski.orknux.server.llm.SessionPrompt,
    /** Whether a model a node names is one its workspace may talk to; see [MODEL]. */
    private val chatModels: WorkspaceChatModels,
    /** Whatever shows a step's answer while it is written; see [AgentStepDrafts]. */
    private val drafts: org.springframework.beans.factory.ObjectProvider<AgentStepDrafts>,
    /** The run's workspace, which an agent the node names at run time must belong to; see [AGENT]. */
    private val executions: io.mszymanski.orknux.workflow.execution.WorkflowExecutionRepository,
    /** Web search lent for one step where the run asks for it; see [WEB_SEARCH]. */
    private val lentSearch: LentWebSearch,
    /** One turn at a time in a session; a second run's message joins the turn going. */
    private val turns: SessionTurns,
    /** Which reasoning efforts the step's model takes; see [REASONING_EFFORT]. Issue #674. */
    private val catalogue: io.mszymanski.orknux.connector.model.ModelService,
    /** `/goal` in the message that started the step - a Slack thread's goal; see [goalNoteFor]. */
    private val goals: org.springframework.beans.factory.ObjectProvider<io.mszymanski.orknux.server.chat.ChatGoals>,
) : NodeRunner {

    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)

    override fun supports(kind: NodeKind): Boolean = kind == NodeKind.AGENT

    /**
     * An agent cut short by a restart is asked again. Issue #601.
     *
     * Its work is answering what reached it, and failing the step leaves the
     * message unanswered until somebody reruns the whole run. What it had
     * already done is in its session, which it is handed again - the question
     * is not recorded twice, see [run] - so asked again it reads where it got
     * to rather than starting blind. Temporal has always retried this step
     * after a dead worker; this is the inline engine doing the same.
     */
    override fun asksAgainAfterRestart(step: ExecutionStep): Boolean = true

    /*
     * The place among the turns the server runs at once is taken here, before
     * anything is read, rather than where the model is asked: the pictures on
     * the message and the session are read first, and a step waiting for a
     * place with three screenshots already in hand was holding the memory the
     * wall exists to protect. Unsettled when refused, so the node's retry asks
     * again later. Issue #616.
     */
    override fun run(step: ExecutionStep, input: String?, trigger: String?): StepResult {
        /*
         * Outside the place among the turns, because a run whose message joins
         * another's turn waits for that turn to end and should not hold a place
         * while it does. See [SessionTurns].
         */
        val ahead = sessionAhead(step, input, trigger)
        val outcome = turns.oneAtATime(
            ahead,
            step.executionId,
            { questionOf(step, input, trigger) },
            delivered = { ahead != null && triedBefore(step) && sessions.heard(ahead, questionOf(step, input, trigger), runStart(step)) },
            step = step.nodeKey,
        ) {
            bulkheads.turn({ why ->
                throw StepFailedException(step.nodeKey, "${step.name} could not start: $why", permanent = false)
            }) { held(step, input, trigger) }
        }
        return when (outcome) {
            is SessionTurns.Outcome.Ran -> outcome.result
            is SessionTurns.Outcome.Joined -> {
                runLog.write(
                    step.executionId,
                    step.nodeKey,
                    LogLevel.INFO,
                    "Run #${outcome.executionId} was still answering in this session, so this message was handed to " +
                        "its turn and answered there",
                )
                /*
                 * Nothing of its own to hand on, the way an agent that finished
                 * with nothing to add has none - except what it said before it
                 * parked, where it is a step woken from its own wait. That was
                 * kept to go out with its answer on waking, and a step that
                 * woke into another run's turn completed with an empty answer,
                 * so it never reached the Slack thread at all.
                 */
                StepResult(StepStatus.COMPLETED, expressions.named(step.outputName, allSaid(step, emptyList(), "")))
            }
        }
    }

    /**
     * Whether this pass is not the step's first go at its question: a retry
     * after a failure or a restart, or a step woken after it waited.
     */
    private fun triedBefore(step: ExecutionStep): Boolean = step.attempts > 1 || step.agentSleeps > 0

    /**
     * When this step's run began: what [io.mszymanski.orknux.server.llm.LlmSessionRecorder.heard]
     * counts from, so an earlier run's identical prompt is not this one's. The
     * step's own start moves with every attempt; the run's does not.
     */
    private fun runStart(step: ExecutionStep): java.time.OffsetDateTime? =
        executions.findByIdOrNull(step.executionId)?.startedAt

    /** The session a step will talk in, worked out before its turn so a second run can join the first. */
    private fun sessionAhead(step: ExecutionStep, input: String?, trigger: String?): Long? {
        val agent = step.agentId?.let { agents.findByIdOrNull(it) }?.takeIf { it.enabled } ?: return null
        return sessionFor(step, agent, expressions.mappingsOf(step), expressions.parse(input), expressions.parse(trigger))
    }

    /** What the step asks: the node's prompt where it has one, what reached it otherwise; see [held]. */
    private fun questionOf(step: ExecutionStep, input: String?, trigger: String?): String =
        expressions.mappingsOf(step)[PROMPT]
            ?.let { expressions.textOf(it, expressions.parse(input), expressions.parse(trigger)) }
            ?.takeIf { it.isNotBlank() }
            ?: input
            ?: "There is no input for this step."

    private fun held(step: ExecutionStep, input: String?, trigger: String?): StepResult {
        // A node pointing at nothing is not configured, which is not a failure:
        // a graph is drawn before it is finished, and a run should say what it
        // found rather than stopping the workflow over it.
        val payload = expressions.parse(input)
        val started = expressions.parse(trigger)
        val mappings = expressions.mappingsOf(step)

        /*
         * Which agent answers: the one its `agent` parameter names, where it
         * names one, and the node's own otherwise. A parameter for the reason
         * [MODEL] is one - a research names its Planner and its Writer when it
         * starts, and its Plan and Write nodes are the same two nodes whichever
         * those are. Issue #678. Held to the run's workspace, because a value
         * read off a run is somebody's input, and refused rather than replaced
         * by the node's own: the run asked for that agent and no other.
         */
        val named = mappings[AGENT]
            ?.let { expressions.textOf(it, payload, started) }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val agent = if (named != null) {
            val workspaceId = executions.findByIdOrNull(step.executionId)?.workspaceId
            named.toLongOrNull()?.let { agents.findByIdOrNull(it) }?.takeIf { it.workspaceId == workspaceId }
                ?: throw StepFailedException(
                    step.nodeKey,
                    "${step.name} names the agent \"$named\", which is no agent of this workspace",
                    // The same parameter names the same agent on the next attempt.
                    permanent = true,
                )
        } else {
            val agentId = step.agentId
                ?: return StepResult(StepStatus.SKIPPED, "${step.name} names no agent, so there was nothing to ask.")
            agents.findByIdOrNull(agentId)
                ?: return StepResult(StepStatus.SKIPPED, "The agent ${step.name} runs has been deleted.")
        }
        if (!agent.enabled) {
            return StepResult(StepStatus.SKIPPED, "${agent.name} is not active, so it was not asked.")
        }

        /*
         * The model this node thinks with: its own `model` parameter where it
         * names one, and the agent's otherwise. A parameter rather than a
         * second agent per model, so a workflow can hand one agent the model
         * whoever started the run chose - a research names its model when it
         * starts, and its planner and writer are the same two agents whichever
         * that is. Checked as an agent's own model is: a chat model this
         * workspace may use, or the step refuses rather than asking another.
         */
        val namedModel = mappings[MODEL]
            ?.let { expressions.textOf(it, payload, started) }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val modelId = if (namedModel != null) {
            namedModel.toLongOrNull()?.let { chatModels.usable(agent.workspaceId, it)?.id }
                ?: throw StepFailedException(
                    step.nodeKey,
                    "${step.name} names the model \"$namedModel\", which is no chat model this workspace can use",
                    // The same parameter names the same model on the next attempt.
                    permanent = true,
                )
        } else {
            // A model is the one thing it cannot do without, and being told so is
            // more useful than an empty answer.
            agent.modelId
                ?: throw StepFailedException(
                    step.nodeKey,
                    "${agent.name} has no model chosen, so it cannot answer",
                    // An agent nobody has finished configuring is the same agent on
                    // the second attempt. This is a form to fill in, not a wait.
                    permanent = true,
                )
        }

        /*
         * The node's own wording, if it was given any.
         *
         * Without this the agent is asked whatever arrived along the edge,
         * verbatim — which for a Slack trigger means being handed the raw event
         * JSON and left to work out what the question was. A prompt mapping is
         * where the question gets asked — either wording of your own, or the
         * field carrying what came in.
         *
         * Both fall back to what they did before, so a node drawn before this
         * existed runs exactly as it did.
         */

        val prompt = mappings[PROMPT]
            ?.let { expressions.textOf(it, payload, started) }
            ?.takeIf { it.isNotBlank() }

        // A node may replace the agent's own prose with its own. When it does,
        // the skills and commands the agent was granted are still appended: a
        // command is a fact about the agent, not part of a persona, and a Slack
        // bot with a bespoke voice that dropped its commands would deny having
        // any when asked. Issue #381.
        val override = mappings[SYSTEM_PROMPT]
            ?.let { expressions.textOf(it, payload, started) }
            ?.takeIf { it.isNotBlank() }
        // The node's own level for how much the agent says while it works, where it names one.
        val chattiness = mappings[CHATTINESS]
            ?.let { expressions.textOf(it, payload, started) }
            ?.let(Chattiness::of)
            ?: agent.chattiness
        // And its own level of initiative, the same way.
        val initiative = mappings[INITIATIVE]
            ?.let { expressions.textOf(it, payload, started) }
            ?.let(Initiative::of)
            ?: agent.initiative
        val effort = effortFor(mappings, payload, started, modelId, step)

        /*
         * The session this node writes into, if it names one.
         *
         * Opened before the turns are built, because what is already in it goes
         * into them: a session that is only written to is a transcript, and what
         * this feature is for is an agent that remembers. The second workflow to
         * compute this key asks its question of a model that has heard the first
         * one's exchange.
         *
         * And before the briefing, whose list of tools is what this
         * conversation is offered: agent_wait is not offered in a step that
         * streams, and that is read off the step's session (see
         * [io.mszymanski.orknux.server.chat.AgentRunTools.waits]). Written
         * without it, the briefing named agent_wait to a streaming step whose
         * round withheld it, and tool_load answered that no such tool exists.
         */
        val session = sessionFor(step, agent, mappings, payload, started)
        // Who this turn answers, where a Slack message started it: whose Chrome a direct message may use.
        session?.let { runCatching { slackRequesters.heard(it, started) } }
        // On the step, so the run's page can link this step to the conversation
        // it produced. The engine saves the step whether this round completes or
        // parks, so a still-talking agent is reachable too. Issue #387.
        step.sessionId = session
        // Written now rather than at the end of the step: while this agent is
        // talking, the session's page should name the run that is talking.
        step.id?.let { steps.save(step) }

        val briefed = if (override != null) {
            listOfNotNull(override, briefing.grants(agent, chattiness, session, initiative)).joinToString("\n\n")
        } else {
            briefing.of(agent, chattiness, session, initiative)
        }

        /*
         * The skills this node names, loaded whether or not the model would
         * have asked. Named on the graph - written out, or read from what
         * started the run, which is how a Slack message saying `!review` lands
         * the agent with the review skill already in front of it. An id that
         * names nothing is said in the run log and costs nothing else: a word
         * out of a message is not a reason to stop. Issue #381.
         */
        val skillWords = mappings[SKILL_IDS]?.let { skillIdsOf(it, payload, started) }.orEmpty()
        /*
         * A progress command is a setting, not a skill: read off the words this
         * node was handed and off the message's own commands, and kept out of
         * the skills it loads. See [ProgressCommands].
         */
        val commanded = io.mszymanski.orknux.server.trigger.ProgressCommands.levelIn(skillWords + commandsOf(started))
        val forced = skillWords.filterNot { io.mszymanski.orknux.server.trigger.ProgressCommands.isOne(it) }
        val loaded = if (forced.isEmpty()) null else skills.byKeys(agent.workspaceId, forced)
        if (loaded != null && loaded.missing.isNotEmpty()) {
            runLog.write(
                step.executionId,
                step.nodeKey,
                LogLevel.INFO,
                "No skill in this workspace has the id ${loaded.missing.joinToString(", ")}; " +
                    "the rest were loaded",
            )
        }
        /*
         * Named, never spelled out. Issue #521.
         *
         * A command used to put the whole of each skill it named into the
         * system prompt, which is the same mistake the Always list made: one
         * Slack skill came to seventeen thousand characters, and a prompt that
         * is mostly one document produces a model that behaves like a filing
         * clerk. Posted to the model directly, five of six runs went off
         * loading skills until the context died; with the pages loaded on
         * demand instead, six of six answered in one round.
         *
         * So the command says which skills and says to read them. That costs a
         * round-trip the inlining did not, and buys a system prompt that stays
         * the same size however many skills a message names - which is the
         * trade the whole of #521 is about.
         */
        val system = if (loaded == null || loaded.found.isEmpty()) {
            briefed
        } else {
            (briefed?.plus("\n\n") ?: "") + buildString {
                append("This task names ")
                append(if (loaded.found.size == 1) "a skill" else "these skills")
                appendLine(". Load each one with skill_load before anything else, and follow it:")
                loaded.found.forEach { skill ->
                    append("\n- ").append(skill.name).append(" (skill_load ").append(skill.key).append(")")
                    skill.description?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
                }
            }.trimEnd()
        }

        /*
         * The shape the answer is held to, said in the system prompt.
         *
         * Told rather than hoped for, and checked below rather than trusted:
         * the shape travels on the step, so a published workflow keeps meaning
         * what it meant, and a shape that has been deleted since is a failure
         * the run reports rather than a node that quietly answers prose again.
         */
        val held = step.outputObjectId?.let { objectId ->
            shapes.described(objectId)
                ?: throw StepFailedException(
                    step.nodeKey,
                    "the shape ${step.name}'s answer is held to has been deleted",
                    permanent = true,
                )
        }
        val instructed = if (held == null) {
            system
        } else {
            (system?.plus("\n\n") ?: "") +
                "Answer with a single JSON object matching this shape, and nothing else - " +
                "no prose around it and no code fence:\n$held"
        }

        val goalNote = goalNoteFor(agent, session, started, payload)
        val asked = (prompt ?: input ?: "There is no input for this step. Say what you would do.").let { base ->
            commanded?.let { base + "\n\n" + io.mszymanski.orknux.server.trigger.ProgressCommands.note(it) } ?: base
        }.let { base -> goalNote?.let { base + "\n\n" + it } ?: base }
        // What the server holds the turn to: the level the message asked for, over the node's and the agent's.
        val speaking = commanded ?: chattiness

        /*
         * And what it left itself, where this is a step waking up.
         *
         * A woken node is handed the same input it had the first time and
         * nothing else - the run does not keep a turn's working - so without
         * this the agent wakes, reads the question it has already worked on, and
         * starts again from the top. A session would carry more, but most nodes
         * keep none and the ones that do are not the only ones that may wait.
         *
         * Left where it is rather than cleared as it is read. A wait that is
         * taken again writes over it, so what is there is always the last thing
         * the agent said to itself - and a step that failed after waking is
         * handed it again on the attempt after that, which is the behaviour the
         * note exists for. Nothing reads it once the step has finished.
         */
        val question = step.agentSleepNote?.let { note ->
            WakeNote.wokenQuestion(asked, note, step.agentSleeps, settings.agentSleepTimes())
        } ?: asked

        /*
         * A picture is something an agent decides on while it is working, so
         * the tool that draws one is lent for this step rather than granted on
         * the agent.
         *
         * Whether it is offered at all is a grant like any other tool's - it
         * is ticked in the agent's Tools list, which is where somebody looks
         * to see what an agent may do. Where the picture goes is not on the
         * agent and cannot be: filing needs the run and the step to file
         * against, and only this knows which those are. So the grant says
         * *may it*, and the shed says *where*.
         *
         * Null where the agent was not granted it, or the installation keeps
         * no attachments, or the workspace has chosen no image model - and
         * then the round is exactly the round it was before this existed.
         *
         * Built here, before the turns, because the account of the agent's
         * setup written into the log below names what was lent as well as what
         * was granted (#446), and that account goes in before the question so
         * the log opens with the setup its words were said under.
         */
        val drawing = drawings.shed(
            step.executionId,
            step.nodeKey,
            agent.workspaceId,
            granted = io.mszymanski.orknux.server.chat.BuiltInTools
                .granted(agent, io.mszymanski.orknux.server.workflow.StepPictureTools.DRAW),
            // The session this round is written into, which is also the only
            // place a drawn picture's bytes can be left for something else to
            // send. A node that keeps no session gets no key; see the shed.
            sessionId = session,
            // Drawing and linking are two decisions: an agent may be trusted to
            // draw and still have no business writing an address into an answer
            // that is read somewhere this installation is not.
            mayLink = agent.pictureLinkAccess,
        )

        /*
         * And the ending, lent beside the drawing.
         *
         * A round ends when the model writes prose, which assumes the answer
         * is the prose. An agent that posted its reply to Slack itself has
         * nothing left to write, and being asked for an answer anyway is what
         * made it either repeat the message or answer with nothing - an empty
         * message, which reads as a failure, which is retried, which posts the
         * whole thing twice. See [FinishAnswerTools].
         */
        val shed = io.mszymanski.orknux.server.chat.sheds(
            drawing,
            /*
             * Web search, where the run asks for it and the agent does not
             * hold it: a research that searches the web lends it to the agents
             * it runs with, for that research only. Issue #678.
             */
            lentSearch.shed(agent, session).takeIf { lendsWebSearch(mappings, payload, started) },
            /*
             * The tools every turn in a session is lent, taken whole so a step
             * cannot come to have different ones from a chat or a task. Most
             * of them need the session this node keeps; a node that keeps none
             * gets the clock alone. See [io.mszymanski.orknux.server.chat.SessionSheds].
             */
            sessionSheds.of(agent, session),
            finishing.shed(
                granted = agent.finishAccess,
                shaped = step.outputObjectId != null,
                /*
                 * And what is left of its waiting, which is a fact about this
                 * step rather than about the agent: the count is on the row
                 * because the wake-up may be carried by another worker
                 * entirely. Both numbers are the installation's, read now
                 * rather than when the run started - an operator who shortens
                 * the ceiling means it for the wait being asked for next, not
                 * for runs that start tomorrow.
                 */
                sleeping = FinishAnswerTools.Sleeping(
                    longest = java.time.Duration.ofSeconds(settings.agentSleepSeconds().toLong()),
                    left = (settings.agentSleepTimes() - step.agentSleeps).coerceAtLeast(0),
                    spent = step.agentSleeps,
                ),
            ),
        )

        /*
         * The agent's setup, written into the log where this agent starts
         * responding - if it differs from the last setup logged there. A
         * session is not this node's alone: a Slack thread's session is
         * answered by whichever agent node a run points at it, and an agent is
         * edited between turns, so the log says which setup each stretch of it
         * was answered under rather than the one that opened it. On every pass,
         * a wake included: the recorder compares and writes nothing for the
         * same setup, and an agent edited while its step slept is a change
         * worth a line. Issues #391, #441. With the shed, so the account names
         * every tool the model is about to be handed, lent ones included. #446.
         *
         * And with the instructions this turn is answered under - `instructed`,
         * the same string the system turn below is built from, rather than
         * `agent.systemPrompt`. Issue #454: a node that replaced the prompt, the
         * grants briefing appended after it, the skills this node forced and the
         * shape the answer is held to were all absent from the record, which
         * read as complete; a lent shed's paragraph goes on the end of it by the
         * rule the round uses.
         */
        sessions.describeAgent(session, agentDetails.snapshot(agent, shed, instructed, modelId = modelId))

        /*
         * How much of it this agent is allowed to bring back.
         *
         * Its own share of its own model's window - or, where it has none of
         * its own, its workspace's default - resolved fresh on every run rather
         * than carried in the published graph: everything it is made of is a
         * live row, and a run that used yesterday's window would be spending
         * against a number that no longer exists.
         */
        val budget = budgets.budget(agent.memoryShare, agent.workspaceId, modelId)

        /*
         * Read before this turn's question is recorded, not after - otherwise
         * the question would come back as part of its own history and the model
         * would be shown it twice.
         */
        /*
         * Shortened first, if it has grown too long to carry. Issue #523.
         *
         * Before the tail is read rather than after, so this turn is the one
         * that fits: the summary replaces the older turns in the table, and
         * everything below reads what is carried rather than what was written.
         *
         * A session that outgrew its budget used to lose its beginning in
         * silence - the oldest turns fell past the allowance and simply did not
         * come, so an agent asked on Friday about something settled on Monday
         * answered as though Monday had not happened. This reads them once and
         * keeps a summary of them instead.
         */
        /*
         * Before a session is read back, not only before the model is asked: a
         * long session is the largest thing this step reads, and reading it into
         * a heap already near full is how the run that was meant to be refused
         * became the one that brought the server down. Unsettled, so the node's
         * retry asks again once the server is less busy. Issue #616.
         */
        bulkheads.heapRefusal()?.let { why ->
            throw StepFailedException(step.nodeKey, "${step.name} could not start: $why", permanent = false)
        }
        session?.let { held ->
            runCatching {
                compaction.compactIfNeeded(held, workspaces.findByIdOrNull(agent.workspaceId), modelId)
            }.onFailure { log.warn("Session {} could not be compacted", held, it) }
                .getOrNull()
                ?.let { done ->
                    sessions.note(
                        held,
                        "This conversation had grown too long to carry, so its first " + done.replaced +
                            " turns were replaced by a summary of them.",
                    )
                    // And what the model was sent goes with them: the summary
                    // is where the next request starts.
                    prompts.reset(held)
                }
        }

        /*
         * What this session's model has already been sent, to send again
         * exactly and add to - or null, and the turns are built from the log
         * below as they always were. See [SessionPrompt]: a provider caching
         * the prompt by its prefix then reads only what is new.
         */
        val sent = session?.let {
            prompts.history(it, budgets.promptCeiling(agent.memoryShare, agent.workspaceId, modelId))
        }

        /*
         * Less the question itself, where an earlier attempt of this step asked
         * it - a restart that cut the model call short, or a retry. That
         * attempt recorded the question before asking, so the session already
         * ends with it, and the turns below add it again. Issue #601.
         */
        val remembered = if (sent != null) emptyList() else session?.let { sessions.remembered(it, budget) }.orEmpty().let { turns ->
            val last = turns.lastOrNull()
            if (step.attempts > 1 && last?.role == "user" && last.content == question) turns.dropLast(1) else turns
        }

        /*
         * And what its tools returned, which is not the same thing.
         *
         * What was said is the agent's account of the data; this is the data.
         * An agent that looked something up in the last run and is asked about
         * it in this one would otherwise be working from its own summary, and a
         * summary cannot be checked against anything.
         *
         * Last, so the freshest thing in the prompt is the thing most likely to
         * be what the question is about.
         */
        val recalled = if (sent != null) emptyList() else session?.let { sessions.recalled(it, budget) }.orEmpty()

        /*
         * Pictures somebody attached to what is being answered.
         *
         * A model that can see reads an image part; everything else here is
         * text, so a screenshot in Slack used to reach an agent as the word
         * "screenshot.png" and nothing else. It would then answer questions
         * about a picture it had never been shown, which is the worst of the
         * three possible behaviours.
         *
         * Read off the payload this step was handed rather than fetched by the
         * listener: an upload is cheap to announce and expensive to carry, and
         * most messages are answered by a workflow that never looks at one.
         * See [picturesFor] for what is fetched and what is left alone.
         */
        val pictures = picturesFor(payload, agent.workspaceId)

        /*
         * And what it wrote down for itself, put back whole. Issue #371.
         *
         * Where a conversation is started from the log, at its head - not in
         * the system turn, where it was, because a note written changed the
         * system turn and with it every message after it, which a provider
         * caching the prompt by its prefix then read again. A note written in
         * a turn is already in what was sent, as the call that wrote it; this
         * puts them all back where what was sent had to be started again,
         * which is where the turns that held them were dropped. Null where
         * nothing was written, which is most turns.
         */
        val standing = if (sent != null) null else sessionSheds.standing(session)

        /*
         * Not asked twice: another attempt at a step whose first attempt sent
         * the question and got no further. Issue #601.
         */
        val askedAlready = step.attempts > 1 &&
            sent?.lastOrNull()?.let { it.role == "user" && it.respondingTo == null && it.content == question } == true

        /*
         * Or asked, and the conversation has moved on since: another run's turn
         * came in between, so the question is somewhere above rather than last.
         * Added again at the end it read as the person writing it again - an
         * hour-old Slack message, back as though new. What it is told instead
         * is that this is another try at something above.
         */
        val askedEarlier = !askedAlready && session != null && triedBefore(step) &&
            /*
             * Above in what is about to be sent, not merely somewhere in the
             * session: an attempt cut short by a restart recorded the question
             * and the conversation started again from the log may not carry it,
             * and told "another try at the question above" with nothing above,
             * the model was never asked anything at all.
             */
            (sent.orEmpty() + remembered + recalled).any { it.role == "user" && it.content == question }

        val turns = buildList {
            instructed?.let { add(ChatTurn("system", it)) }
            standing?.let { add(ChatTurn("user", it)) }
            sent?.let { addAll(it) }
            addAll(remembered)
            addAll(recalled)
            when {
                askedAlready -> Unit
                askedEarlier -> add(ChatTurn("user", RETRIED))
                else -> add(ChatTurn("user", question, images = pictures))
            }
        }

        /*
         * Written before the model is asked, not after: a run that dies waiting
         * on a model should still leave the question in the transcript, since a
         * session with an answer and no question is worse than one with a
         * question and no answer.
         */
        /*
         * Only the first time through, not when the step wakes. A woken node
         * re-runs run() from the top (see the note above), so recording here
         * unguarded wrote the user's message into the session again on every
         * wake - the thread read as the person repeating themselves. agentSleeps
         * is 0 until the first wait and nonzero after, so it is the signal that
         * this pass is a resume. Issue #396.
         */
        /*
         * Nor on a second attempt at the step, for the same reason: the first
         * recorded the question before the model was asked, so a restart that
         * killed the call, or a retry after it failed, would otherwise write
         * it twice. Issue #601.
         */
        /*
         * Said by whoever said it, where the run knows: a Slack message's
         * author, by the member id the trigger carries - which the Slack
         * plugin's decorator draws as their name. The node's name stands in
         * where nobody in particular asked. The channel goes beside them in
         * Slack's own mention form, which the decorator draws as #its-name: a
         * transcript otherwise never said where the message was posted.
         */
        val asker = started?.takeIf { it.path("channel").isTextual && it.path("ts").isTextual }
            ?.let { slack ->
                slack.path("user").asString("").trim().ifEmpty { null }?.let { member ->
                    val channel = slack.path("channel").asString("").trim()
                    if (channel.isEmpty() || channel.startsWith("D")) member else "$member in <#$channel>"
                }
            }
            ?: step.name
        if (step.agentSleeps == 0 && step.attempts <= 1) session?.let { sessions.userSaid(it, asker, question) }

        /*
         * Said before the model is asked, not after.
         *
         * A model can take a minute, and until it answers the run's log showed
         * nothing at all for this node — indistinguishable from a step that had
         * stalled. This is the line that says the wait is the model thinking.
         */
        runLog.write(
            step.executionId,
            step.nodeKey,
            LogLevel.INFO,
            "${agent.name} is thinking — waiting on the model",
        )

        /*
         * What the model is thinking, written down as it thinks it.
         *
         * Handing over a watcher is also what makes the round stream - see
         * [AgentConversation.answer] - and that is the point rather than a side
         * effect: a reasoning model can spend a minute before it says a word,
         * and until this the session had a question, then nothing, then an
         * answer. The page showing the run had nothing to draw for the part of
         * the turn there was most to see.
         *
         * A watcher that writes rather than relays, for the reason a task's
         * does: a node runs where nobody is necessarily looking, and whoever
         * opens the session tomorrow must be given the same account as whoever
         * is watching now. `SessionTail` follows the table, so the live view
         * costs nothing extra.
         *
         * Only where there is a session to write into. A node that keeps no
         * session keeps nothing, and a watcher would have nowhere to put this -
         * it would also quietly switch that node to a streamed call, which is a
         * change nobody asked for in return for nothing kept.
         *
         * A provider that sends no reasoning opens no line: the watcher is fed
         * only what the model actually thought, and blank thinking is not
         * written. So a model without thinking, or a provider that keeps it to
         * itself, leaves the transcript exactly as it was.
         */
        val thinking = session?.let { SessionThinking(it, agent.name, sessions) }
        /*
         * And the answer as it is written, where something shows it: a step
         * that keeps no session is then streamed all the same, because there
         * is somebody to show the words to. See [AgentStepDrafts].
         */
        val drafting = drafts.orderedStream().toList().firstNotNullOfOrNull { it.follow(step) }
        val watching = if (drafting == null) thinking else DraftWatch(thinking, drafting)

        /*
         * And the way to end the call early, handed to the step's interrupt.
         *
         * Stop on the run used to be read between steps only, so an agent in
         * the middle of a two-minute model call carried on for the two minutes
         * and the run noticed afterwards. The hangup is what a chat's Stop
         * button pulls, and it does the same here: the stream is closed, or
         * the blocking request cancelled, and the round comes back a failure
         * nobody is left to read - which the engine records as a stopped step
         * rather than a failed one, because it asked. Issue #440.
         */
        val hangup = Hangup()
        /*
         * Everything the agent writes on the way, besides its last answer: what
         * it said beside its tool calls, round by round. The next node is handed
         * all of it, joined, because a step whose output goes to a Slack thread
         * is one whose agent is talking to that thread - and "I've opened the
         * ticket, now checking the build" written beside a call reached nobody,
         * while only the last message went on. Not its thinking, its calls or
         * the notes the session keeps about it.
         */
        val spoken = mutableListOf<String>()
        val answer = try {
            stoppable(hangup) {
                // gated = false: this step took its place in [run], before it read anything.
                // Booked to the Slack member whose message started the run, if one did.
                Prompting.by(Prompter.ofTrigger(trigger, mapper)) {
                    conversation.answer(
                        modelId, agent, turns, session, shed = shed, watch = watching, hangup = hangup, gated = false,
                        quiet = speaking == Chattiness.NONE,
                        reasoningEffort = effort,
                        /*
                         * Handed on as it is written, where the node streams:
                         * what an agent says beside its tool calls reached the
                         * reply after it only when the step ended, so "I'm
                         * checking this" arrived with the answer, minutes later.
                         * Each message goes to the nodes after this one now, and
                         * the step's own output is what is left - the last answer.
                         * One that cannot go on - nothing follows the node, or it
                         * answers in a fixed shape - stays with that answer.
                         */
                        spoke = { said ->
                            if (!(step.streamOutput && handing.handOn(session, step, said, partial = true))) spoken += said
                        },
                    )
                }
            }
        } catch (finished: AnswerFinished) {
            val wake = finished.wake
            if (wake != null) {
                /*
                 * Not finished: waiting.
                 *
                 * The step parks and the run comes back to this node when the
                 * time is up, which is the same mechanism a waiting action uses
                 * - and the point of it is that nothing is held while it runs
                 * down. The deadline goes on the row because the wait outlives
                 * the worker that started it, and the count with it, because the
                 * installation's ceiling is counted against runs rather than
                 * against processes.
                 */
                step.agentSleeps += 1
                step.agentSleepNote = finished.answer.takeIf { it.isNotEmpty() }
                val parked = step.waitUntil != null
                step.waitUntil = java.time.OffsetDateTime.now().plus(wake)
                // What it wrote before sleeping is kept for the answer it gives on waking.
                keepSaid(step, spoken)

                val note = "${agent.name} is waiting ${wake.toSeconds()}s" +
                    (if (finished.clipped) ", shortened to what this installation allows" else "") +
                    "; asked again then (${step.agentSleeps} of ${settings.agentSleepTimes()})"
                /*
                 * Written here only on a park after the first. `StepRunner`
                 * writes a parking step's note itself unless the step is
                 * resuming a wait - which it reads off `waitUntil` - so writing
                 * it here as well put every first park in the log twice.
                 */
                if (parked) runLog.write(step.executionId, step.nodeKey, LogLevel.INFO, note)
                return StepResult.waiting(wake, note)
            }

            /*
             * The agent said that was the work.
             *
             * Completed rather than failed, and with whatever it passed -
             * usually nothing, because the thing it made went somewhere the
             * graph is not. Named the same way an ordinary answer is, so a
             * node after this one reads it in the place it would have read
             * prose. No shape to satisfy: the tool is not offered where the
             * node is held to one.
             */
            stillOwed(step, agent, session, finished.answer)?.let {
                keepSaid(step, spoken + unsent(step, session, finished.answer))
                return it
            }
            runLog.write(
                step.executionId,
                step.nodeKey,
                LogLevel.INFO,
                "${agent.name} finished: the work was delivered, so there was nothing left to answer",
            )
            return StepResult(StepStatus.COMPLETED, expressions.named(step.outputName, allSaid(step, spoken, finished.answer)))
        } finally {
            // Whatever the turn did, and before anything else reads the
            // session: a line left open is one a page reads as still being
            // thought, and on a turn that threw there is nothing left to close
            // it later.
            thinking?.settle()
        }

        if (answer is ChatCompletion.Answered) {
            stillOwed(step, agent, session, answer.content)?.let {
                keepSaid(step, spoken + unsent(step, session, answer.content))
                return it
            }
        }

        return when (answer) {
            // Named, the answer is handed on as an object holding it, so the next
            // node can refer to it by that name. Prose has no fields, and a
            // node cannot refer to something that has no name.
            is ChatCompletion.Answered ->
                if (step.outputObjectId == null) {
                    val said = allSaid(step, spoken, answer.content)
                    /*
                     * Nothing at all, which only a turn that asked the person
                     * and ended as it was told to comes to (see
                     * `AwaitingPerson`): the step is done and the run ends
                     * here, without failing. Handed on, the nothing reached the
                     * node after this one as its text - and a Slack reply
                     * handed no text throws, so the run went red for an agent
                     * that was right. When the person answers, the agent is
                     * woken in this session and what it says then is carried
                     * on past this step, in a run of its own; see `StepHandOn`.
                     */
                    if (said.isBlank()) {
                        runLog.write(
                            step.executionId,
                            step.nodeKey,
                            LogLevel.INFO,
                            "${agent.name} ended its turn without an answer, so nothing was handed on; " +
                                "what it says once it is answered goes on from here",
                        )
                    }
                    StepResult(StepStatus.COMPLETED, expressions.named(step.outputName, said), halt = said.isBlank())
                } else {
                    // Held to a shape, the last answer is the object; prose beside it is not JSON.
                    shaped(step, agent.name, answer.content)
                }

            /*
             * Whether this is worth asking again is not the node's to guess.
             *
             * The layer that made the call is the only one that saw the status
             * and the exception, so it is the one that decides, and the node
             * carries that decision through unchanged. Deciding here would mean
             * reading it back out of the sentence — and a node that matched on
             * the words would start retrying a 400 the day a provider reworded
             * its errors.
             */
            is ChatCompletion.Failed -> throw StepFailedException(
                step.nodeKey,
                "${agent.name} could not answer: ${answer.reason}",
                permanent = answer.permanent,
            )

            // The loop runs tools to a conclusion, so nothing here is still
            // asking for one. A round that ended this way ends it the same way
            // next time: it is the agent's tools, not the moment.
            is ChatCompletion.CalledTools -> throw StepFailedException(
                step.nodeKey,
                "${agent.name} asked for a tool that could not be run",
                permanent = true,
            )
        }
    }

    /**
     * Runs [body] with [hangup] pulled if the run is asked to stop meanwhile.
     *
     * Only where this thread is carrying a workflow step, which is where the
     * interrupt is registered; a chat or a task reaching this runner some other
     * way has nothing to register with and simply runs. Issue #440.
     */
    private fun <T> stoppable(hangup: Hangup, body: () -> T): T {
        val interrupt = StepInterrupts.current() ?: return body()
        return interrupt.holding({ hangup.hangUp() }, body)
    }

    /**
     * The pictures on the message this step is answering, as data URLs.
     *
     * Empty for everything that is not a picture, which is most of what people
     * attach: a PDF is not an image, and a model handed one as an image part
     * is a request a provider refuses in its own words. Those stay where they
     * were - named on the payload, fetched by `slack_readAttachment` when an
     * agent decides it wants one.
     *
     * Bounded at [MOST_PICTURES], because a thread where somebody pasted
     * fifteen screenshots is a context window spent on fifteen screenshots. The
     * first few are what the question is about; the rest are still in the
     * thread, and still fetchable by name.
     *
     * A picture that cannot be read is left out rather than failing the step.
     * The question was asked and can be answered without it, and a run that
     * died because Slack was slow would be the worse outcome by a distance.
     */
    private fun picturesFor(payload: JsonNode?, workspaceId: Long): List<String> {
        val files = payload?.path("files")?.takeIf { it.isTextual }?.asString()?.ifBlank { null }
            ?: return emptyList()
        val connectionId = payload.path("connection").let {
            when {
                it.isNumber -> it.asLong()
                it.isTextual -> it.asString().trim().toLongOrNull()
                else -> null
            }
        } ?: return emptyList()

        /*
         * The payload carries the files as the text of a JSON array, because a
         * trigger's context is a map of strings - see `SlackListener.describe`.
         * A shape that is not that is not an error: something else put a
         * `files` on this payload and it is not ours to read.
         */
        val described = runCatching { mapper.readTree(files) }.getOrNull()?.takeIf { it.isArray }
            ?: return emptyList()

        return described.values()
            .filter { it.path("mimetype").asString("").startsWith("image/") }
            .take(MOST_PICTURES)
            .mapNotNull { file ->
                val url = file.path("url").asString("").ifEmpty { null } ?: return@mapNotNull null
                when (val got = slackFiles.read(connectionId, url, workspaceId)) {
                    is SlackFile.Fetched -> got.asDataUrl()
                    is SlackFile.NotRead -> {
                        // The name and the reason, never the bytes: a picture
                        // nobody could fetch is a line in the log rather than a
                        // failed turn.
                        log.info("A picture on a Slack message was not shown to the agent: {}", got.reason)
                        null
                    }
                }
            }
    }

    /**
     * The answer, held to the node's shape.
     *
     * The model was told the shape in its system turn; this is where being told
     * becomes being held. A code fence is stripped rather than counted against
     * it - a model that fenced valid JSON did what was asked, in the one way
     * models keep doing it - but an answer that does not parse, or parses into
     * the wrong shape, fails the step *unsettled*: the node's own retry policy
     * decides how many times the model is worth re-asking, exactly as it does
     * for a provider that timed out. The problems are in the failure, so the
     * transcript says what was wrong rather than only that something was.
     */
    /**
     * What the step hands on: everything the agent wrote across every pass of
     * it - earlier passes kept on the row when it slept - then [last], the
     * answer that ended it. Blank pieces are left out, so an agent that said
     * nothing beside its calls hands on exactly its answer, as it always did.
     */
    private fun allSaid(step: ExecutionStep, spoken: List<String>, last: String): String =
        (listOfNotNull(step.agentSaid) + spoken + last).filter { it.isNotBlank() }.joinToString("\n\n") { it.trim() }

    /**
     * What a turn that parks on something still owed to it said last, handed
     * on now where the step streams; the empty list where it went, the text
     * where it did not, for the pass that ends the step.
     *
     * It was always kept: "Looking into it - asked the code searcher" written
     * as the turn ended reached the Slack thread only with the answer after
     * the ask came back, minutes later, which is what streaming is for.
     */
    private fun unsent(step: ExecutionStep, session: Long?, said: String): List<String> =
        if (said.isBlank() || (step.streamOutput && handing.handOn(session, step, said, partial = true))) emptyList()
        else listOf(said)

    /** Keeps what this pass wrote on the row, for the pass that ends the step. */
    private fun keepSaid(step: ExecutionStep, spoken: List<String>) {
        val kept = (listOfNotNull(step.agentSaid) + spoken).filter { it.isNotBlank() }.joinToString("\n\n") { it.trim() }
        step.agentSaid = kept.takeIf { it.isNotEmpty() }
    }

    /**
     * A park instead of an ending, where the turn ended with something still
     * owed to it - an agent it asked still working, or its answer not yet read -
     * or null where nothing is.
     *
     * The backup to the briefing. An agent that asked, said it would check back,
     * and finished with nothing to bring it back used to drop the answer; now
     * the step waits, and the answer arriving wakes it (see [SessionInbox] and
     * `SessionWake`). Bounded by the same two numbers a wait the agent asked for
     * is, and counted against them, so a step owed things for ever still ends.
     * What it had said so far goes into the note it is woken with.
     *
     * Owed means asked for to answer *this* turn. An ask is that: the agent put
     * a question to somebody so as to answer with what comes back. A reminder
     * from `timer_set` is not - the tool says so, "not a wait", and the turn
     * that sets one has already written its answer. Parking on it held that
     * answer back from the node after this one until the reminder came up: a
     * Slack reply written in the evening, posted the next morning with a timer
     * set for nine. The step completes, and the reminder coming up wakes the
     * agent in this session for a turn of its own, whose answer is carried on
     * past this step - see `WatcherFollowUp`. A turn that does mean to wait asks
     * for it with `finish_answer` and a wake-up, which parks above.
     */
    private fun stillOwed(step: ExecutionStep, agent: Agent, session: Long?, said: String): StepResult? {
        if (session == null) return null
        val running = asks.getObject().stillWorking(session)
        /*
         * Not a watcher. #606 parked the step for one as for an ask, and a
         * watcher may run for a week: the run sat suspended and the node after
         * this one never got the answer. The step completes; when the watcher
         * ends, `WatcherFollowUp` wakes the agent in this session for a turn of
         * its own. Its own unread events are left to that too. #618. Nor a
         * timer, for the same reason - see above.
         */
        val coming = inbox.pending(session, io.mszymanski.orknux.server.llm.SessionEventKind.ANSWER)
        if (running == 0 && !coming) return null
        if (step.agentSleeps >= settings.agentSleepTimes()) return null

        // An answer wakes the step when it lands, so the wait is only the bound.
        val wake = Duration.ofSeconds(settings.agentSleepSeconds().toLong())
        val parked = step.waitUntil != null

        step.agentSleeps += 1
        step.agentSleepNote = buildString {
            append("You ended your turn while something you started had not come back yet. ")
            append("It has arrived or is still on its way; read what came and carry on.")
            if (said.isNotBlank()) append(" What you had said before stopping: ").append(said)
        }
        step.waitUntil = java.time.OffsetDateTime.now().plus(wake)
        val owed = when {
            running > 0 -> "$running ask(s) still running"
            else -> "an answer not yet read"
        }
        val note = "${agent.name} ended its turn with $owed; " +
            "waiting up to ${wake.toSeconds()}s for it (${step.agentSleeps} of ${settings.agentSleepTimes()})"
        if (parked) runLog.write(step.executionId, step.nodeKey, LogLevel.INFO, note)
        return StepResult.waiting(wake, note)
    }

    private fun shaped(step: ExecutionStep, agent: String, content: String): StepResult {
        val bare = unfenced(content)
        val parsed = runCatching { mapper.readTree(bare) }.getOrNull()
            ?: throw StepFailedException(
                step.nodeKey,
                "$agent was asked for a JSON object and answered prose",
                permanent = false,
            )

        val problems = shapes.problems(requireNotNull(step.outputObjectId), parsed)
        if (problems.isNotEmpty()) {
            throw StepFailedException(
                step.nodeKey,
                "$agent's answer does not match the shape it is held to: " + problems.joinToString("; "),
                permanent = false,
            )
        }

        return StepResult(StepStatus.COMPLETED, expressions.namedJson(step.outputName, mapper.writeValueAsString(parsed)))
    }

    /** The JSON inside a ```fence```, where the model wrapped it in one. */
    private fun unfenced(content: String): String {
        val trimmed = content.trim()
        if (!trimmed.startsWith("```")) return trimmed
        return trimmed
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```")
            .trim()
    }

    /**
     * The LLM session this node was told to talk into, or null for a node that
     * names none.
     *
     * The two halves are not the agent node's own. They belong to the session
     * node an edge leads from, and `AppWorkflowGraphSource` folds them onto this
     * step when the graph is read for the run — so what arrives here is the
     * session that was wired to this agent at the moment the run started, and
     * redrawing the canvas afterwards cannot change it. Two agents wired to one
     * session node are handed the same two halves, which is how they end up in
     * one conversation without either of them naming it.
     *
     * Two parameters rather than one, because the halves come from different
     * places: the prefix is nearly always something the author typed — the name
     * of the conversation this workflow has — while the key is nearly always
     * read off what arrived, a thread, a ticket, a customer. They are resolved
     * here, against what *this* step was handed, which is what keeps a
     * referenced key reading the run rather than the session node's own view of
     * it. Joining them here is what makes two workflows land in one session on
     * purpose: the same halves, however each of them arrived at them, are the
     * same session.
     *
     * A node with no key records nothing and asks nothing of the database. That
     * is every agent node with no session wired to it, and — because a node that
     * still carries these names from before session nodes existed is left alone
     * unless a session overrides it — every agent node drawn before either
     * existed still behaves exactly as it did.
     */
    private fun sessionFor(
        step: ExecutionStep,
        agent: Agent,
        mappings: Map<String, NodeBinding>,
        payload: JsonNode?,
        started: JsonNode?,
    ): Long? {
        fun resolved(name: String) = mappings[name]
            ?.let { expressions.textOf(it, payload, started) }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val key = resolved(SESSION_KEY) ?: return null

        return try {
            sessions.open(agent.workspaceId, resolved(SESSION_KEY_PREFIX), key)
        } catch (refused: LlmSessionKeyTooLongException) {
            /*
             * Refused rather than trimmed to fit. Two long keys cut to the same
             * length would be one session, and quietly pouring two
             * conversations into one is worse than stopping to say the key
             * cannot be stored — which is a mapping to fix, not a run to retry.
             */
            throw StepFailedException(
                step.nodeKey,
                "${step.name} cannot record its session: ${refused.message}",
                permanent = true,
            )
        }
    }

    /**
     * The node's [REASONING_EFFORT] for [modelId], or null for the model's own.
     * The model may be read off the run, so a word it does not take is found
     * here rather than on save: said in the run log, and the model's own
     * setting is used rather than the step failing over how hard it thinks.
     */
    private fun effortFor(
        mappings: Map<String, NodeBinding>,
        payload: JsonNode?,
        started: JsonNode?,
        modelId: Long,
        step: ExecutionStep,
    ): String? {
        val asked = mappings[REASONING_EFFORT]
            ?.let { expressions.textOf(it, payload, started) }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return runCatching { catalogue.heldReasoningEffort(modelId, asked) }.getOrElse { refused ->
            runLog.write(
                step.executionId,
                step.nodeKey,
                LogLevel.INFO,
                "Reasoning effort \"$asked\" was not used: ${refused.message}; the model's own setting was",
            )
            null
        }
    }

    /** Whether the node's [WEB_SEARCH] parameter says yes. */
    private fun lendsWebSearch(mappings: Map<String, NodeBinding>, payload: JsonNode?, started: JsonNode?): Boolean =
        mappings[WEB_SEARCH]
            ?.let { expressions.textOf(it, payload, started) }
            ?.trim()
            ?.lowercase()
            ?.toBooleanStrictOrNull() == true

    /** The commands the message that started the run carried, where a trigger read any. */
    /**
     * `/goal` in the message that started this step - a Slack mention, where
     * there is no composer to read it - acted on before the turn, and what the
     * agent is told about it: the goal's briefing where one was set (this turn
     * is its first iteration), or how it stands, or that it stopped, or why it
     * could not be set. Null where the message has no goal command.
     */
    private fun goalNoteFor(agent: Agent, session: Long?, started: JsonNode?, payload: JsonNode?): String? {
        if (session == null || agent.temporary) return null
        // The trigger's message, or - where the run was started by hand - what reached the node.
        val from = listOfNotNull(started, payload).firstOrNull { it.path("text").isString } ?: return null
        val text = from.path("text").stringValue()
        val marker = workspaces.findById(agent.workspaceId).map { it.commandMarker }.orElse(null) ?: settings.commandMarker()
        val command = io.mszymanski.orknux.server.chat.GoalCommand.parse(text, marker) ?: return null
        val by = from.path("userName").takeIf { it.isString }?.stringValue()
            ?: from.path("user").takeIf { it.isString }?.stringValue()
            ?: "Slack"
        val held = goals.getObject()
        return when (command) {
            io.mszymanski.orknux.server.chat.GoalCommand.Show ->
                "The person asked how the goal stands. ${held.said(held.currentOnSession(session))} Tell them."
            io.mszymanski.orknux.server.chat.GoalCommand.Stop -> {
                val was = held.stopOnSession(session, by)
                if (was == null) "The person asked to stop the goal, but there is none here. Say so." else "The person stopped the goal \"${was.goal}\". Say so, and stop working on it."
            }
            is io.mszymanski.orknux.server.chat.GoalCommand.Unclear ->
                "The person tried to set a goal with /goal, and it could not be read: ${command.why} Tell them how to write it."
            is io.mszymanski.orknux.server.chat.GoalCommand.Set -> try {
                held.briefing(held.startOnSession(agent.workspaceId, session, agent, command, by), null)
            } catch (refused: io.mszymanski.orknux.server.chat.ChatGoalRefusedException) {
                "The person tried to set a goal with /goal, and it was refused: ${refused.message} Tell them."
            }
        }
    }

    private fun commandsOf(started: JsonNode?): List<String> =
        started?.path("commands")?.takeIf { it.isArray }?.values()?.mapNotNull { it.asString()?.takeIf { word -> word.isNotBlank() } }.orEmpty()

    /**
     * The ids a `skillIds` mapping names: a list where the value is one - a
     * reference to the trigger's `commands`, say - and otherwise the words of
     * the text it holds, split on commas and spaces.
     */
    private fun skillIdsOf(binding: NodeBinding, payload: JsonNode?, started: JsonNode?): List<String> {
        val raw = expressions.jsonOf(binding, payload, started)
        val node = runCatching { mapper.readTree(raw) }.getOrNull()
        val words = when {
            node != null && node.isArray -> node.values().map { it.asString() }
            node != null && node.isTextual -> node.stringValue().split(SEPARATORS)
            else -> raw.split(SEPARATORS)
        }
        return words.map { it.trim() }.filter { it.isNotEmpty() }
    }

    companion object {
        /**
         * What a step tried again is told in place of its question, where the
         * question is already above in the conversation. Not the question
         * again, which reads as the person writing it again.
         */
        const val RETRIED = "Your answer to a message earlier in this conversation was cut short - a failure or a " +
            "restart - and this is another try at it. The message is above; it is not new and nobody has written " +
            "it again. Carry on with it from where you stopped. If it has been answered since, do not answer it again."
        /** What a written list of skill ids is split on. */
        val SEPARATORS = Regex("[,\\s]+")

        /**
         * Which skills are loaded for this node before the model starts, by
         * id. Written out, or read from another node - the trigger's
         * `commands`, say. Issue #381.
         */
        const val SKILL_IDS = "skillIds"

        /**
         * How many pictures one message is worth showing.
         *
         * A thread where somebody pasted fifteen screenshots is a context
         * window spent on fifteen screenshots - and the first few are what the
         * question is about. The rest stay in the thread, named, and fetchable
         * by name.
         */
        const val MOST_PICTURES = 3

        /** What the node asks. Blank or absent leaves the edge's value as the question. */
        const val PROMPT = "prompt"

        /** Replaces the agent's own briefing for this node only. */
        const val SYSTEM_PROMPT = "systemPrompt"

        /**
         * The id of the chat model this node thinks with, written or read off
         * the run. Blank or absent is the agent's own model.
         */
        const val MODEL = "model"

        /**
         * The id of the agent that answers, written or read off the run, for
         * this node's run only: blank or absent is the node's own. One of the
         * run's workspace or the step fails. Issue #678.
         */
        const val AGENT = "agent"

        /**
         * True lends the agent web search for this node's run, where it does
         * not hold it: what a research that searches the web hands the agents
         * it runs with. Blank, absent or false lends nothing. Issue #678.
         */
        const val WEB_SEARCH = "webSearch"

        /**
         * How hard the model thinks for this node only, as its provider spells
         * it (`low`, `high`, ...): sent in place of the model's own
         * reasoningEffort. Blank or absent is the model's. Issue #674.
         */
        const val REASONING_EFFORT = "reasoningEffort"

        /** NONE, LOW, MEDIUM or HIGH: how much the agent says while it works, for this node only. */
        const val CHATTINESS = "chattiness"

        /** A node's own [Initiative] for its agent, overriding the agent's. */
        const val INITIATIVE = "initiative"

        /**
         * Which conversation this node's turn belongs to, put here by the
         * session node wired to this one. Blank or absent means the turn is not
         * kept anywhere, which is what an agent node with no session does.
         */
        const val SESSION_KEY = "sessionKey"

        /** What the key is namespaced under. Optional; see LlmSessionKey. */
        const val SESSION_KEY_PREFIX = "sessionKeyPrefix"
    }
}
