package com.hacrubin.hacbox.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownReleaseNotesTest {

    @Test
    fun parsesReleaseNotesHeadingsAndBulletList() {
        val md = """
            ## 软件更新体验

            - 改为手动检查更新，保存上次检查结果。
            - 精简版本状态展示，支持 `Markdown` 排版和 [链接](https://example.com)。
              续行说明会合并到同一条目。
              - 嵌套子条目
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(2, blocks.size)
        assertEquals(MarkdownBlock.Heading(2, "软件更新体验"), blocks[0])
        val list = blocks[1] as MarkdownBlock.BulletList
        assertEquals(3, list.items.size)
        assertEquals(0, list.items[0].level)
        assertTrue(list.items[1].text.contains("续行说明会合并到同一条目。"))
        assertEquals(1, list.items[2].level)
        assertEquals("嵌套子条目", list.items[2].text)
    }

    @Test
    fun parsesOrderedListQuoteCodeBlockAndDivider() {
        val md = """
            # HacBox v0.1.4

            1. 第一步
            2. 第二步

            > 引用提示内容
            > 第二行引用

            ---

            ```bash
            adb install -r app.apk
            ```

            **Full Changelog**: https://github.com/hacrubin/HacBox/compare/v0.1.3...v0.1.4
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(6, blocks.size)
        assertEquals(MarkdownBlock.Heading(1, "HacBox v0.1.4"), blocks[0])
        val ordered = blocks[1] as MarkdownBlock.OrderedList
        assertEquals(listOf(MarkdownOrderedItem(1, "第一步"), MarkdownOrderedItem(2, "第二步")), ordered.items)
        assertEquals(MarkdownBlock.Quote("引用提示内容\n第二行引用"), blocks[2])
        assertEquals(MarkdownBlock.Divider, blocks[3])
        assertEquals(MarkdownBlock.CodeBlock("bash", "adb install -r app.apk"), blocks[4])
        assertTrue(blocks[5] is MarkdownBlock.Paragraph)
    }

    @Test
    fun stripsRedundantLeadingReleaseNotesHeadingOnly() {
        val redundant = """
            ## 更新内容

            ### 策略组与分流
            - 支持策略组。
        """.trimIndent()
        val blocks = stripRedundantReleaseNotesHeading(parseMarkdownBlocks(redundant))
        assertEquals(2, blocks.size)
        assertEquals(MarkdownBlock.Heading(3, "策略组与分流"), blocks[0])

        val realHeading = """
            ### 新功能亮点
            - 保留真实标题。
        """.trimIndent()
        val realBlocks = parseMarkdownBlocks(realHeading)
        assertEquals(realBlocks, stripRedundantReleaseNotesHeading(realBlocks))
    }
}
