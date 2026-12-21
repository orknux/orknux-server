package io.mszymanski.orknux.server.automation

import io.mszymanski.orknux.server.issue.IssueQuery
import io.mszymanski.orknux.server.issue.IssueQueryInvalidException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** The conditions as one stored query and as the builder's groups: they read and write each other through the board's parser. */
class AutomationConditionsTest {

    private val example = "type in (feature, bug) AND labels = release AND (assignee = currentUser() OR labels = p1)"

    @Test
    fun `the wireframe's query reads as an All group holding an Any group`() {
        val group = AutomationConditions.groups(example)!!
        assertThat(group.mode).isEqualTo(ConditionGroup.Mode.ALL)
        assertThat(group.rows).containsExactly(
            ConditionRow("type", "in", listOf("feature", "bug")),
            ConditionRow("labels", "=", listOf("release")),
        )
        assertThat(group.groups.single().mode).isEqualTo(ConditionGroup.Mode.ANY)
        assertThat(group.groups.single().rows).containsExactly(
            ConditionRow("assignee", "=", listOf("currentUser()")),
            ConditionRow("labels", "=", listOf("p1")),
        )
    }

    @Test
    fun `groups written as a query read back as the same groups`() {
        val group = AutomationConditions.groups(example)!!
        val written = AutomationConditions.query(group)
        assertThat(written).isEqualTo(example)
        assertThat(AutomationConditions.groups(written)).isEqualTo(group)
    }

    @Test
    fun `values with spaces are quoted and read back`() {
        val group = ConditionGroup(ConditionGroup.Mode.ALL, rows = listOf(ConditionRow("status", "=", listOf("In progress")), ConditionRow("actor", "!=", listOf("bot"))))
        val written = AutomationConditions.query(group)
        assertThat(written).isEqualTo("""status = "In progress" AND actor != bot""")
        assertThat(AutomationConditions.groups(written)).isEqualTo(group)
    }

    @Test
    fun `blank conditions are an empty All group, and an empty group writes nothing`() {
        assertThat(AutomationConditions.groups("")).isEqualTo(ConditionGroup(ConditionGroup.Mode.ALL))
        assertThat(AutomationConditions.query(ConditionGroup(ConditionGroup.Mode.ANY, groups = listOf(ConditionGroup(ConditionGroup.Mode.ALL))))).isEmpty()
    }

    @Test
    fun `a query the builder cannot show gives no groups, and still parses`() {
        assertThat(AutomationConditions.groups("NOT type = bug")).isNull()
        assertThat(AutomationConditions.groups("type = bug ORDER BY updated")).isNull()
        assertThat(AutomationConditions.parse("NOT type = bug").where).isNotNull()
    }

    @Test
    fun `a query that does not read is refused with where`() {
        assertThatThrownBy { AutomationConditions.groups("type = ") }.isInstanceOf(IssueQueryInvalidException::class.java)
        assertThatThrownBy { AutomationConditions.query(ConditionGroup(ConditionGroup.Mode.ALL, rows = listOf(ConditionRow("type", "like", listOf("x"))))) }
            .isInstanceOf(IssueQueryInvalidException::class.java)
    }

    @Test
    fun `who acted is decided from the event, by name or by kind`() {
        val parsed = AutomationConditions.parse("actor = person AND (actor != alice OR type = bug)")
        fun decided(who: String, kind: ActorKind) = AutomationConditions.decideActor(parsed.where, who, kind)
        assertThat(AutomationConditions.mentionsActor(parsed.where)).isTrue()
        // A person called alice: the first holds, the second does not, so only the type is left to ask.
        val alice = decided("alice", ActorKind.PERSON) as IssueQuery.And
        assertThat(alice.left).isEqualTo(IssueQuery.Const(true))
        assertThat((alice.right as IssueQuery.Or).left).isEqualTo(IssueQuery.Const(false))
        assertThat(decided("bot", ActorKind.AGENT).let { (it as IssueQuery.And).left }).isEqualTo(IssueQuery.Const(false))
        assertThat(AutomationConditions.mentionsActor(AutomationConditions.decideActor(parsed.where, "x", ActorKind.PERSON))).isFalse()
    }

    @Test
    fun `a trigger matches its own kind and what it was told to wait for`() {
        fun rule(trigger: AutomationTrigger, from: String? = null, to: String? = null, by: AutomationActor = AutomationActor.ANY) =
            IssueAutomation(workspaceId = 1, projectId = 1, name = "r", trigger = trigger, triggerFrom = from, triggerTo = to, triggerBy = by, createdBy = "t")
        fun event(kind: AutomationTrigger, from: String? = null, to: String? = null, by: ActorKind = ActorKind.PERSON) =
            AutomationEvent(kind, 1, 1, from, to, null, "x", by)

        val created = rule(AutomationTrigger.ISSUE_CREATED)
        assertThat(created.trigger.matches(created, event(AutomationTrigger.ISSUE_CREATED))).isTrue()
        assertThat(created.trigger.matches(created, event(AutomationTrigger.COMMENT_ADDED))).isFalse()

        val toDone = rule(AutomationTrigger.STATUS_CHANGED, to = "CLOSED")
        assertThat(toDone.trigger.matches(toDone, event(AutomationTrigger.STATUS_CHANGED, "OPEN", "CLOSED"))).isTrue()
        assertThat(toDone.trigger.matches(toDone, event(AutomationTrigger.STATUS_CHANGED, "OPEN", "REVIEW"))).isFalse()
        val fromOpen = rule(AutomationTrigger.STATUS_CHANGED, from = "OPEN")
        assertThat(fromOpen.trigger.matches(fromOpen, event(AutomationTrigger.STATUS_CHANGED, "OPEN", "REVIEW"))).isTrue()
        assertThat(fromOpen.trigger.matches(fromOpen, event(AutomationTrigger.STATUS_CHANGED, "REVIEW", "CLOSED"))).isFalse()
        val anyChange = rule(AutomationTrigger.STATUS_CHANGED)
        assertThat(anyChange.trigger.matches(anyChange, event(AutomationTrigger.STATUS_CHANGED, "REVIEW", "CLOSED"))).isTrue()

        val byAgent = rule(AutomationTrigger.COMMENT_ADDED, by = AutomationActor.AGENT)
        assertThat(byAgent.trigger.matches(byAgent, event(AutomationTrigger.COMMENT_ADDED, by = ActorKind.AGENT))).isTrue()
        assertThat(byAgent.trigger.matches(byAgent, event(AutomationTrigger.COMMENT_ADDED, by = ActorKind.PERSON))).isFalse()
        val byPerson = rule(AutomationTrigger.COMMENT_ADDED, by = AutomationActor.PERSON)
        assertThat(byPerson.trigger.matches(byPerson, event(AutomationTrigger.COMMENT_ADDED, by = ActorKind.AGENT))).isFalse()
    }
}
