package com.board.ime.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自动空格合并开关：半开状态显示与说明必须与实际行为一致 */
class AutoSpaceSwitchTest {

    @Test
    fun `half open shows on with honest subtitle`() {
        assertTrue(AutoSpaceSwitch.checked(letters = true, digits = false))
        assertTrue(AutoSpaceSwitch.checked(letters = false, digits = true))
        assertTrue(
            AutoSpaceSwitch.subtitle(letters = true, digits = false)!!.contains("仅汉字与字母"),
        )
        assertTrue(
            AutoSpaceSwitch.subtitle(letters = false, digits = true)!!.contains("仅汉字与数字"),
        )
    }

    @Test
    fun `fully on or off needs no subtitle`() {
        assertTrue(AutoSpaceSwitch.checked(letters = true, digits = true))
        assertFalse(AutoSpaceSwitch.checked(letters = false, digits = false))
        assertNull(AutoSpaceSwitch.subtitle(letters = true, digits = true))
        assertNull(AutoSpaceSwitch.subtitle(letters = false, digits = false))
        assertEquals(true, AutoSpaceSwitch.checked(letters = true, digits = true))
    }
}
