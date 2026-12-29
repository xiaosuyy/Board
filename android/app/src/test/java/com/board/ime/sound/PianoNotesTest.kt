package com.board.ime.sound

import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import com.board.ime.settings.AppearanceConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 拟物琴键音高映射与开关默认值回归 */
class PianoNotesTest {

    private fun ch(c: String) = KeySpec(KeyType.CHARACTER, text = c)

    @Test
    fun `white rows are natural scale black row is chromatic`() {
        // Q 行白键：C D E F G A B C D E（自然音，无半音台阶 1/3/6/8/10 的重复跳变）
        assertEquals(72, PianoNotes.midiFor(ch("q")))
        assertEquals(74, PianoNotes.midiFor(ch("w")))
        assertEquals(76, PianoNotes.midiFor(ch("e")))
        assertEquals(77, PianoNotes.midiFor(ch("r")))
        assertEquals(88, PianoNotes.midiFor(ch("p")))
        // A 行黑键：半音上行
        assertEquals(73, PianoNotes.midiFor(ch("a")))
        assertEquals(74, PianoNotes.midiFor(ch("s")))
        assertEquals(81, PianoNotes.midiFor(ch("l")))
        // Z 行白键低一八度
        assertEquals(60, PianoNotes.midiFor(ch("z")))
        assertEquals(71, PianoNotes.midiFor(ch("m")))
    }

    @Test
    fun `digits symbols and function keys map to distinct notes`() {
        assertEquals(72, PianoNotes.midiFor(ch("1")))
        assertTrue(PianoNotes.midiFor(KeySpec(KeyType.SYMBOL, text = "/")) in 61..72)
        assertEquals(48, PianoNotes.midiFor(KeySpec(KeyType.SPACE)))
        assertTrue(
            PianoNotes.midiFor(KeySpec(KeyType.ENTER)) !=
                PianoNotes.midiFor(KeySpec(KeyType.BACKSPACE)),
        )
    }

    @Test
    fun `piano switch defaults off and is orthogonal to floating capsule`() {
        assertFalse(AppearanceConfig.DEFAULT.pianoKeys)
        assertFalse(AppearanceConfig.DEFAULT.floatingCapsule)
        val both = AppearanceConfig(floatingCapsule = true, pianoKeys = true)
        assertTrue(both.floatingCapsule && both.pianoKeys)
    }

    @Test
    fun `synth params have sane ranges`() {
        PianoSynth.Param.entries.forEach { param ->
            assertTrue(param.default in param.min..param.max)
        }
        assertEquals(88, PianoSynth.Param.TEMPO.default)
        assertEquals(80, PianoSynth.Param.TONE.default)
    }
}
