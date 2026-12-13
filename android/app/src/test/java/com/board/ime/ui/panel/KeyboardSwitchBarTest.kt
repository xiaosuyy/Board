package com.board.ime.ui.panel

import com.board.ime.settings.KeyboardKind
import org.junit.Assert.assertEquals
import org.junit.Test

class KeyboardSwitchBarTest {

    @Test
    fun `26键时显示九键和日语`() {
        assertEquals(
            listOf(KeyboardKind.T9, KeyboardKind.JAPANESE),
            KeyboardSwitchBar.optionsFor(KeyboardKind.QWERTY),
        )
    }

    @Test
    fun `九键时显示26键和日语`() {
        assertEquals(
            listOf(KeyboardKind.QWERTY, KeyboardKind.JAPANESE),
            KeyboardSwitchBar.optionsFor(KeyboardKind.T9),
        )
    }

    @Test
    fun `日语时显示26键和九键`() {
        assertEquals(
            listOf(KeyboardKind.QWERTY, KeyboardKind.T9),
            KeyboardSwitchBar.optionsFor(KeyboardKind.JAPANESE),
        )
    }

    @Test
    fun `选项文案`() {
        assertEquals("26键输入法", KeyboardSwitchBar.labelOf(KeyboardKind.QWERTY))
        assertEquals("九键输入法", KeyboardSwitchBar.labelOf(KeyboardKind.T9))
        assertEquals("日语输入法", KeyboardSwitchBar.labelOf(KeyboardKind.JAPANESE))
    }
}
