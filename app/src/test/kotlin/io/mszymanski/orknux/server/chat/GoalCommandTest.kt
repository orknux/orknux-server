package io.mszymanski.orknux.server.chat

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** `/goal` read out of a Slack message, with the grammar the chat's composer uses. */
class GoalCommandTest {

    @Test
    fun `slash goal is read with the grammar the chat uses, and the workspace's marker`() {
        val parse = GoalCommand::parse
        assertThat(parse("<@U1> /goal fix it until green max 3 reviewer Big", "!"))
            .isEqualTo(GoalCommand.Set("fix it", "green", 3, "Big"))
        assertThat(parse("<@U1> !goal fix it until green", "!"))
            .isEqualTo(GoalCommand.Set("fix it", "green", null, null))
        assertThat(parse("<@U1> /goal", "!")).isEqualTo(GoalCommand.Show)
        assertThat(parse("<@U1> /goal stop", "!")).isEqualTo(GoalCommand.Stop)
        // Without until, the goal is its own condition.
        assertThat(parse("<@U1> /goal news for today presented", "!"))
            .isEqualTo(GoalCommand.Set("news for today presented", "news for today presented", null, null))
        assertThat(parse("<@U1> /goal fix it max 2", "!")).isEqualTo(GoalCommand.Set("fix it", "fix it", 2, null))
        assertThat(parse("<@U1> /goal until green", "!")).isInstanceOf(GoalCommand.Unclear::class.java)
        assertThat(parse("our goal is uptime /goalkeeper", "!")).isNull()
        assertThat(parse("http://x/goal until y", "!")).isNull()
    }

}
