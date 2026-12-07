package com.hacrubin.hacbox.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces

@Immutable
internal data class MarkdownListItem(
    val text: String,
    val level: Int = 0,
)

@Immutable
internal data class MarkdownOrderedItem(
    val number: Int,
    val text: String,
)

internal sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class BulletList(val items: List<MarkdownListItem>) : MarkdownBlock
    data class OrderedList(val items: List<MarkdownOrderedItem>) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock
    data object Divider : MarkdownBlock
}

@Immutable
private data class MarkdownInlinePalette(
    val primary: Color,
    val strongColor: Color,
    val mutedColor: Color,
    val codeColor: Color,
    val codeBackground: Color,
)

/**
 * Native Jetpack Compose Markdown renderer tailored to HacBox's Prism UI design language:
 * crisp heading hierarchy, primary accent section markers, soft surface code chips/blocks,
 * selectable copyable text, and safe clickable http(s) links without WebView or TextView.
 */
@Composable
fun MarkdownReleaseNotes(
    markdown: String,
    modifier: Modifier = Modifier,
) {
    val surfaces = LocalPrismSurfaces.current
    val colors = MaterialTheme.colorScheme
    val uriHandler = LocalUriHandler.current

    val blocks = remember(markdown) { stripRedundantReleaseNotesHeading(parseMarkdownBlocks(markdown)) }
    val palette = remember(colors.primary, colors.onSurface, colors.onSurfaceVariant, surfaces.block, surfaces.isDark) {
        MarkdownInlinePalette(
            primary = colors.primary,
            strongColor = colors.onSurface,
            mutedColor = colors.onSurfaceVariant,
            codeColor = if (surfaces.isDark) colors.onSurface else colors.onSurface.copy(alpha = 0.90f),
            codeBackground = surfaces.block,
        )
    }
    val openSafeUrl = remember(uriHandler) {
        { url: String ->
            if (isSafeHttpUrl(url)) {
                runCatching { uriHandler.openUri(url) }
            }
        }
    }
    val bodyTextColor = colors.onSurface.copy(alpha = if (surfaces.isDark) 0.88f else 0.84f)
    val bodyStyle = MaterialTheme.typography.bodyMedium.copy(
        fontSize = 13.5.sp,
        lineHeight = 21.sp,
    )

    SelectionContainer(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            blocks.forEachIndexed { index, block ->
                when (block) {
                    is MarkdownBlock.Heading -> {
                        if (index > 0 && block.level <= 2) {
                            Spacer(Modifier.height(2.dp))
                            PrismHairlineDivider()
                            Spacer(Modifier.height(2.dp))
                        } else if (index > 0) {
                            Spacer(Modifier.height(2.dp))
                        }
                        val headingText = remember(block.text, palette) {
                            buildMarkdownInlineText(block.text, palette, openSafeUrl)
                        }
                        when {
                            block.level == 1 -> {
                                Text(
                                    text = headingText,
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        fontSize = 16.sp,
                                        lineHeight = 22.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = colors.onSurface,
                                )
                            }
                            block.level == 2 -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(width = 3.dp, height = 14.dp)
                                            .clip(CircleShape)
                                            .background(colors.primary),
                                    )
                                    Text(
                                        text = headingText,
                                        style = MaterialTheme.typography.titleSmall.copy(
                                            fontSize = 14.5.sp,
                                            lineHeight = 20.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = colors.onSurface,
                                    )
                                }
                            }
                            else -> {
                                Text(
                                    text = headingText,
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontSize = 13.5.sp,
                                        lineHeight = 19.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = colors.onSurface,
                                )
                            }
                        }
                    }

                    is MarkdownBlock.Paragraph -> {
                        val annotated = remember(block.text, palette) {
                            buildMarkdownInlineText(block.text, palette, openSafeUrl)
                        }
                        Text(
                            text = annotated,
                            style = bodyStyle,
                            color = bodyTextColor,
                        )
                    }

                    is MarkdownBlock.BulletList -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            block.items.forEach { item ->
                                val annotated = remember(item.text, palette) {
                                    buildMarkdownInlineText(item.text, palette, openSafeUrl)
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = (item.level * 14).dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .padding(top = 8.dp)
                                            .size(if (item.level == 0) 5.dp else 4.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (item.level == 0) {
                                                    colors.primary.copy(alpha = 0.78f)
                                                } else {
                                                    colors.onSurfaceVariant.copy(alpha = 0.55f)
                                                },
                                            ),
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        text = annotated,
                                        style = bodyStyle,
                                        color = bodyTextColor,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }

                    is MarkdownBlock.OrderedList -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            block.items.forEach { item ->
                                val annotated = remember(item.text, palette) {
                                    buildMarkdownInlineText(item.text, palette, openSafeUrl)
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Text(
                                        text = "${item.number}.",
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontSize = 12.5.sp,
                                            lineHeight = 21.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        color = colors.primary,
                                        modifier = Modifier.widthIn(min = 20.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = annotated,
                                        style = bodyStyle,
                                        color = bodyTextColor,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }

                    is MarkdownBlock.Quote -> {
                        val annotated = remember(block.text, palette) {
                            buildMarkdownInlineText(block.text, palette, openSafeUrl)
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = surfaces.block,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(IntrinsicSize.Min)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(2.5.dp)
                                        .fillMaxHeight()
                                        .clip(CircleShape)
                                        .background(colors.primary.copy(alpha = 0.62f)),
                                )
                                Text(
                                    text = annotated,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontSize = 13.sp,
                                        lineHeight = 20.sp,
                                    ),
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    is MarkdownBlock.CodeBlock -> {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = surfaces.block,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = block.code,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                ),
                                color = colors.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(12.dp),
                            )
                        }
                    }

                    MarkdownBlock.Divider -> {
                        Box(modifier = Modifier.padding(vertical = 2.dp)) {
                            PrismHairlineDivider()
                        }
                    }
                }
            }
        }
    }
}

private val HEADING_REGEX = Regex("^(#{1,6})\\s+(.+?)\\s*#*\\s*$")
private val REDUNDANT_NOTES_HEADING_REGEX = Regex(
    "^(更新内容|更新说明|版本更新|更新日誌|更新日志|Release\\s+Notes|What['’]s\\s+New|What['’]s\\s+Changed|Changelog)$",
    RegexOption.IGNORE_CASE,
)

internal fun stripRedundantReleaseNotesHeading(blocks: List<MarkdownBlock>): List<MarkdownBlock> {
    val first = blocks.firstOrNull() as? MarkdownBlock.Heading ?: return blocks
    return if (first.level <= 3 && REDUNDANT_NOTES_HEADING_REGEX.matches(first.text.trim())) {
        blocks.drop(1)
    } else {
        blocks
    }
}
private val BULLET_REGEX = Regex("^(\\s*)[-*+]\\s+(.*)$")
private val ORDERED_REGEX = Regex("^\\s*(\\d+)[.)]\\s+(.*)$")
private val DIVIDER_REGEX = Regex("^\\s*(?:[-*_]\\s*){3,}$")
private val FENCE_REGEX = Regex("^\\s*```(.*)$")

internal fun parseMarkdownBlocks(raw: String): List<MarkdownBlock> {
    val lines = raw.replace("\r\n", "\n").replace('\r', '\n').lines()
    val blocks = mutableListOf<MarkdownBlock>()
    var i = 0

    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()

        if (trimmed.isEmpty()) {
            i++
            continue
        }

        val fenceMatch = FENCE_REGEX.matchEntire(line)
        if (fenceMatch != null) {
            val lang = fenceMatch.groupValues[1].trim()
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                codeLines += lines[i]
                i++
            }
            if (i < lines.size) i++
            blocks += MarkdownBlock.CodeBlock(lang, codeLines.joinToString("\n").trimEnd())
            continue
        }

        if (DIVIDER_REGEX.matches(trimmed)) {
            blocks += MarkdownBlock.Divider
            i++
            continue
        }

        val headingMatch = HEADING_REGEX.matchEntire(trimmed)
        if (headingMatch != null) {
            blocks += MarkdownBlock.Heading(
                level = headingMatch.groupValues[1].length,
                text = headingMatch.groupValues[2].trim(),
            )
            i++
            continue
        }

        if (trimmed.startsWith(">")) {
            val quoteLines = mutableListOf<String>()
            while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                quoteLines += lines[i].trimStart().removePrefix(">").trimStart()
                i++
            }
            val joined = quoteLines.joinToString("\n").trim()
            if (joined.isNotEmpty()) {
                blocks += MarkdownBlock.Quote(joined)
            }
            continue
        }

        if (BULLET_REGEX.matches(line)) {
            val items = mutableListOf<MarkdownListItem>()
            while (i < lines.size) {
                val m = BULLET_REGEX.matchEntire(lines[i]) ?: break
                val indent = m.groupValues[1].replace("\t", "  ").length
                val level = (indent / 2).coerceAtMost(2)
                val itemBuf = StringBuilder(m.groupValues[2].trim())
                i++
                while (i < lines.size) {
                    val next = lines[i]
                    val nextTrimmed = next.trim()
                    if (nextTrimmed.isEmpty() ||
                        BULLET_REGEX.matches(next) ||
                        ORDERED_REGEX.matches(next) ||
                        HEADING_REGEX.matches(nextTrimmed) ||
                        DIVIDER_REGEX.matches(nextTrimmed) ||
                        FENCE_REGEX.matches(next) ||
                        nextTrimmed.startsWith(">")
                    ) {
                        break
                    }
                    if (next.startsWith("  ") || next.startsWith("\t")) {
                        itemBuf.append(' ').append(nextTrimmed)
                        i++
                    } else {
                        break
                    }
                }
                items += MarkdownListItem(text = itemBuf.toString(), level = level)
            }
            if (items.isNotEmpty()) {
                blocks += MarkdownBlock.BulletList(items)
            }
            continue
        }

        if (ORDERED_REGEX.matches(line)) {
            val items = mutableListOf<MarkdownOrderedItem>()
            while (i < lines.size) {
                val m = ORDERED_REGEX.matchEntire(lines[i]) ?: break
                val number = m.groupValues[1].toIntOrNull() ?: (items.size + 1)
                items += MarkdownOrderedItem(number = number, text = m.groupValues[2].trim())
                i++
            }
            if (items.isNotEmpty()) {
                blocks += MarkdownBlock.OrderedList(items)
            }
            continue
        }

        val paragraphLines = mutableListOf<String>()
        while (i < lines.size) {
            val cur = lines[i]
            val curTrimmed = cur.trim()
            if (curTrimmed.isEmpty() ||
                HEADING_REGEX.matches(curTrimmed) ||
                BULLET_REGEX.matches(cur) ||
                ORDERED_REGEX.matches(cur) ||
                DIVIDER_REGEX.matches(curTrimmed) ||
                FENCE_REGEX.matches(cur) ||
                curTrimmed.startsWith(">")
            ) {
                break
            }
            paragraphLines += curTrimmed
            i++
        }
        if (paragraphLines.isNotEmpty()) {
            blocks += MarkdownBlock.Paragraph(paragraphLines.joinToString("\n"))
        }
    }

    return blocks
}

private fun isSafeHttpUrl(url: String): Boolean {
    val lower = url.trim().lowercase()
    return lower.startsWith("https://") || lower.startsWith("http://")
}

private fun buildMarkdownInlineText(
    source: String,
    palette: MarkdownInlinePalette,
    onOpenUrl: (String) -> Unit,
): AnnotatedString = buildAnnotatedString {
    appendMarkdownInline(this, source, palette, onOpenUrl)
}

private fun appendMarkdownInline(
    builder: AnnotatedString.Builder,
    source: String,
    palette: MarkdownInlinePalette,
    onOpenUrl: (String) -> Unit,
) {
    var i = 0
    val n = source.length
    val linkStyles = TextLinkStyles(
        style = SpanStyle(
            color = palette.primary,
            fontWeight = FontWeight.Medium,
            textDecoration = TextDecoration.Underline,
        ),
    )

    while (i < n) {
        val ch = source[i]

        // Escaped punctuation
        if (ch == '\\' && i + 1 < n && source[i + 1] in "\\`*_{}[]()#+-.!~") {
            builder.append(source[i + 1])
            i += 2
            continue
        }

        // Inline code: `code` or ``code``
        if (ch == '`') {
            var tickCount = 1
            while (i + tickCount < n && source[i + tickCount] == '`') tickCount++
            val delimiter = source.substring(i, i + tickCount)
            val end = source.indexOf(delimiter, i + tickCount)
            if (end > i + tickCount) {
                val codeText = source.substring(i + tickCount, end).trim()
                val startOffset = builder.length
                builder.append('\u2009')
                builder.append(codeText)
                builder.append('\u2009')
                builder.addStyle(
                    style = SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.5.sp,
                        color = palette.codeColor,
                        background = palette.codeBackground,
                    ),
                    start = startOffset,
                    end = builder.length,
                )
                i = end + tickCount
                continue
            }
        }

        // Markdown link: [label](url)
        if (ch == '[') {
            val closeBracket = findClosingBracket(source, i)
            if (closeBracket > i + 1 && closeBracket + 1 < n && source[closeBracket + 1] == '(') {
                val closeParen = source.indexOf(')', closeBracket + 2)
                if (closeParen > closeBracket + 2) {
                    val label = source.substring(i + 1, closeBracket)
                    val url = source.substring(closeBracket + 2, closeParen).trim()
                    if (isSafeHttpUrl(url)) {
                        val startOffset = builder.length
                        appendMarkdownInline(builder, label, palette, onOpenUrl)
                        builder.addLink(
                            url = LinkAnnotation.Url(
                                url = url,
                                styles = linkStyles,
                                linkInteractionListener = { onOpenUrl(url) },
                            ),
                            start = startOffset,
                            end = builder.length,
                        )
                        i = closeParen + 1
                        continue
                    }
                }
            }
        }

        // Bare auto-link: https://... or http://...
        if ((source.startsWith("https://", i) || source.startsWith("http://", i)) &&
            (i == 0 || !source[i - 1].isLetterOrDigit())
        ) {
            var end = i
            while (end < n && !source[end].isWhitespace() && source[end] !in "<>\"'") {
                end++
            }
            val rawUrl = source.substring(i, end)
            val cleanedUrl = trimTrailingUrlPunctuation(rawUrl)
            if (cleanedUrl.length > 8) {
                val startOffset = builder.length
                builder.append(cleanedUrl)
                builder.addLink(
                    url = LinkAnnotation.Url(
                        url = cleanedUrl,
                        styles = linkStyles,
                        linkInteractionListener = { onOpenUrl(cleanedUrl) },
                    ),
                    start = startOffset,
                    end = builder.length,
                )
                i += cleanedUrl.length
                continue
            }
        }

        // Bold: **text** or __text__
        if ((ch == '*' && i + 1 < n && source[i + 1] == '*') ||
            (ch == '_' && i + 1 < n && source[i + 1] == '_' && (i == 0 || !source[i - 1].isLetterOrDigit()))
        ) {
            val marker = source.substring(i, i + 2)
            val end = source.indexOf(marker, i + 2)
            if (end > i + 2) {
                val inner = source.substring(i + 2, end)
                val startOffset = builder.length
                appendMarkdownInline(builder, inner, palette, onOpenUrl)
                builder.addStyle(
                    style = SpanStyle(
                        fontWeight = FontWeight.SemiBold,
                        color = palette.strongColor,
                    ),
                    start = startOffset,
                    end = builder.length,
                )
                i = end + 2
                continue
            }
        }

        // Strikethrough: ~~text~~
        if (ch == '~' && i + 1 < n && source[i + 1] == '~') {
            val end = source.indexOf("~~", i + 2)
            if (end > i + 2) {
                val inner = source.substring(i + 2, end)
                val startOffset = builder.length
                appendMarkdownInline(builder, inner, palette, onOpenUrl)
                builder.addStyle(
                    style = SpanStyle(
                        textDecoration = TextDecoration.LineThrough,
                        color = palette.mutedColor,
                    ),
                    start = startOffset,
                    end = builder.length,
                )
                i = end + 2
                continue
            }
        }

        // Italic: *text*
        if (ch == '*' && i + 1 < n && !source[i + 1].isWhitespace()) {
            val end = source.indexOf('*', i + 1)
            if (end > i + 1 && !source[end - 1].isWhitespace()) {
                val inner = source.substring(i + 1, end)
                val startOffset = builder.length
                appendMarkdownInline(builder, inner, palette, onOpenUrl)
                builder.addStyle(
                    style = SpanStyle(fontStyle = FontStyle.Italic),
                    start = startOffset,
                    end = builder.length,
                )
                i = end + 1
                continue
            }
        }

        builder.append(ch)
        i++
    }
}

private fun findClosingBracket(source: String, openIndex: Int): Int {
    var depth = 0
    var i = openIndex
    while (i < source.length) {
        when (source[i]) {
            '\\' -> i += 2
            '[' -> {
                depth++
                i++
            }
            ']' -> {
                depth--
                if (depth == 0) return i
                i++
            }
            else -> i++
        }
    }
    return -1
}

private fun trimTrailingUrlPunctuation(url: String): String {
    var end = url.length
    while (end > 0) {
        val last = url[end - 1]
        when {
            last in ".,;:!?。，、；：！？" -> end--
            last == ')' && url.substring(0, end).count { it == ')' } > url.substring(0, end).count { it == '(' } -> end--
            last == ']' && url.substring(0, end).count { it == ']' } > url.substring(0, end).count { it == '[' } -> end--
            else -> break
        }
    }
    return url.substring(0, end)
}
