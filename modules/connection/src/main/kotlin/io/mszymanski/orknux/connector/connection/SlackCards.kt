package io.mszymanski.orknux.connector.connection

import com.slack.api.model.Attachment
import com.slack.api.model.block.ActionsBlock
import com.slack.api.model.block.ContextBlock
import com.slack.api.model.block.HeaderBlock
import com.slack.api.model.block.ImageBlock
import com.slack.api.model.block.LayoutBlock
import com.slack.api.model.block.SectionBlock
import com.slack.api.model.block.composition.MarkdownTextObject
import com.slack.api.model.block.composition.OptionObject
import com.slack.api.model.block.composition.PlainTextObject
import com.slack.api.model.block.composition.TextObject
import com.slack.api.model.block.element.BlockElement
import com.slack.api.model.block.element.ButtonElement
import com.slack.api.model.block.element.CheckboxesElement
import com.slack.api.model.block.element.OverflowMenuElement
import com.slack.api.model.block.element.RadioButtonsElement
import com.slack.api.model.block.element.StaticSelectElement

/**
 * Everything a message says, and not only its `text`.
 *
 * An app's message - an Opsgenie alert, a CI result, a poll - carries its words
 * in attachments and blocks, and its `text` is a one-line notification or
 * nothing at all. Read as `text` alone, an alert reached an agent as an empty
 * message and a poll as a question with no options. So every reader here says
 * the card too: the text first, then each block and attachment as lines.
 *
 * Buttons and menus are said as what they offer, `Buttons: [Acknowledge]
 * [Close]`, so a model can see that a poll is voted on by button. It cannot
 * press one: Slack delivers a press only to the app that posted the message,
 * as a request signed with that app's secret, and no API lets a bot make one.
 *
 * `rich_text` blocks are left out on purpose. They are what a person's own
 * message is written in, and `text` already says it word for word.
 *
 * The plugin keeps a JavaScript copy for what it reads through the Web API
 * door (`cardOf` in the Slack plugin); a change here is a change there.
 */
object SlackCards {

    /** The message's text followed by what its blocks and attachments say, or "" where it says nothing. */
    fun said(text: String?, attachments: List<Attachment>?, blocks: List<LayoutBlock>?): String {
        val card = mutableListOf<String>()
        blocks.orEmpty().forEach { card += linesOf(it) }
        attachments.orEmpty().forEach { card += linesOf(it) }

        val own = text?.trim().orEmpty()
        // An app's text is often its first section said again; once is enough.
        val seen = mutableSetOf(own)
        val fresh = card.map { it.trim() }.filter { it.isNotEmpty() && seen.add(it) }
        return when {
            fresh.isEmpty() -> own
            own.isEmpty() -> fresh.joinToString("\n")
            else -> own + "\n\n" + fresh.joinToString("\n")
        }
    }

    private fun linesOf(attachment: Attachment): List<String> {
        val lines = mutableListOf<String>()
        attachment.pretext?.let { lines += it }
        attachment.authorName?.let { lines += it }
        attachment.title?.let { title ->
            lines += attachment.titleLink?.takeIf { it.isNotBlank() }?.let { "*$title* ($it)" } ?: "*$title*"
        }
        attachment.text?.let { lines += it }
        attachment.fields.orEmpty().forEach { field ->
            val title = field.title?.trim().orEmpty()
            val value = field.value?.trim().orEmpty()
            lines += if (title.isEmpty()) value else "$title: $value"
        }
        attachment.blocks.orEmpty().forEach { lines += linesOf(it) }
        attachment.footer?.let { lines += it }
        // The fallback is the whole attachment in one line; said only where nothing else was.
        if (lines.none { it.isNotBlank() }) attachment.fallback?.let { lines += it }
        return lines
    }

    private fun linesOf(block: LayoutBlock): List<String> = when (block) {
        is HeaderBlock -> listOfNotNull(block.text?.text?.let { "*$it*" })
        is SectionBlock -> buildList {
            wordsOf(block.text)?.let { add(it) }
            block.fields.orEmpty().forEach { field -> wordsOf(field)?.let { add(it) } }
            block.accessory?.let { offered(listOf(it)) }?.let { add(it) }
        }
        is ContextBlock -> listOfNotNull(
            block.elements.orEmpty()
                .mapNotNull { (it as? TextObject)?.let(::wordsOf) }
                .takeIf { it.isNotEmpty() }
                ?.joinToString(" · "),
        )
        is ActionsBlock -> listOfNotNull(offered(block.elements.orEmpty()))
        is ImageBlock -> listOfNotNull((block.title?.text ?: block.altText)?.takeIf { it.isNotBlank() }?.let { "(image: $it)" })
        else -> emptyList()
    }

    /** What a row of buttons and menus offers, as one line, or null where it offers nothing said in words. */
    private fun offered(elements: List<BlockElement>): String? {
        val buttons = elements.filterIsInstance<ButtonElement>().mapNotNull { it.text?.text }.map { "[$it]" }
        val options = elements.flatMap { element ->
            when (element) {
                is StaticSelectElement -> element.options.orEmpty()
                is RadioButtonsElement -> element.options.orEmpty()
                is CheckboxesElement -> element.options.orEmpty()
                is OverflowMenuElement -> element.options.orEmpty()
                else -> emptyList<OptionObject>()
            }
        }.mapNotNull { wordsOf(it.text) }
        val parts = listOfNotNull(
            buttons.takeIf { it.isNotEmpty() }?.joinToString(" ", prefix = "Buttons: "),
            options.takeIf { it.isNotEmpty() }?.joinToString(" · ", prefix = "Options: "),
        )
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun wordsOf(said: TextObject?): String? = when (said) {
        is MarkdownTextObject -> said.text
        is PlainTextObject -> said.text
        else -> null
    }?.takeIf { it.isNotBlank() }
}
