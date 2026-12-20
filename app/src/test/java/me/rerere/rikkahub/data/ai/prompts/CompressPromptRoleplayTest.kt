package me.rerere.rikkahub.data.ai.prompts

import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class CompressPromptRoleplayTest {

    @Test
    fun `roleplay mode uses the story prompt even when a custom one is set`() {
        val prompt = buildCompressPrompt(
            additionalPrompt = "",
            locale = "中文",
            customPrompt = "把上面的话缩成三句。",
            roleplay = true,
        )
        // 开关最高：全局自定义不能盖掉剧情版
        assertFalse(prompt.contains("把上面的话缩成三句"))
        assertTrue(prompt.contains("## 经过"))
        assertTrue(prompt.contains("## 此刻"))
        assertFalse(prompt.contains("Current State"))
    }

    @Test
    fun `the story prompt keeps the no-tools guard and stays Chinese`() {
        val prompt = buildCompressPrompt(additionalPrompt = "", locale = "中文", roleplay = true)
        assertTrue(prompt.contains("不要调用任何工具"))
        // 整份提示词不留英文指令：中文对话里插结构化英文容易被当成提示词注入
        assertFalse(prompt.contains("Requirements:"))
        assertFalse(prompt.contains("Omit a section"))
    }

    @Test
    fun `without roleplay the custom prompt still wins over the built-in one`() {
        val custom = buildCompressPrompt(
            additionalPrompt = "",
            locale = "中文",
            customPrompt = "把上面的话缩成三句。",
            roleplay = false,
        )
        assertTrue(custom.contains("把上面的话缩成三句"))
        assertFalse(custom.contains("## 经过"))

        val builtIn = buildCompressPrompt(additionalPrompt = "", locale = "中文", roleplay = false)
        assertTrue(builtIn.contains("## Current State"))
        assertFalse(builtIn.contains("## 经过"))
    }

    @Test
    fun `the user note follows the language of the prompt`() {
        val roleplay = buildCompressPrompt(additionalPrompt = "控制在八百字", locale = "中文", roleplay = true)
        assertTrue(roleplay.contains("用户补充要求：控制在八百字"))

        val builtIn = buildCompressPrompt(additionalPrompt = "控制在八百字", locale = "中文")
        assertTrue(builtIn.contains("Additional instructions from user: 控制在八百字"))
    }

    @Test
    fun `roleplay compression only covers what happened since the last compression`() {
        val prompt = buildCompressPrompt(additionalPrompt = "", locale = "中文", roleplay = true)
        // 提示词上方还带着前情提要、梗概和最新总结，必须划清「这次只写新发生的」
        assertTrue(prompt.contains("从上一次压缩之后到现在的剧情"))
        assertTrue(prompt.contains("从它之后开始写"))
        assertTrue(prompt.contains("不是这次要重写的内容"))
        assertTrue(prompt.contains("不要把它们复述进「经过」"))
        assertTrue(prompt.contains("不要复述上面旧总结里的人物状态"))
    }

    @Test
    fun `mid-turn compression points at the last scene beat`() {
        val prompt = buildCompressPrompt(additionalPrompt = "", locale = "中文", roleplay = true, midTurn = true)
        assertTrue(prompt.contains("「经过」的最后一段必须写清这场戏停在哪"))
    }

    @Test
    fun `the storyline section asks for event units with emotional turns`() {
        val prompt = buildCompressPrompt(additionalPrompt = "", locale = "中文", roleplay = true)
        assertTrue(prompt.contains("按事件分段"))
        assertTrue(prompt.contains("段与段之间空一行"))
        // 情绪和态度变化必须写进经过，不能因为「平实」就把情绪删掉
        assertTrue(prompt.contains("不要省略情绪和态度的事实"))
        assertTrue(prompt.contains("情绪转向"))
        // 文风交给世界书，压缩不再记
        assertFalse(prompt.contains("文风："))
    }
}
