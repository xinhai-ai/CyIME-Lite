package com.kingzcheung.xime.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DynamicKeyHitboxTest {

    private lateinit var qwertyKeys: Map<Char, LetterKeyRect>

    @Before
    fun setUp() {
        TouchOffsetCalibrator.resetForTest()
        val rows = listOf(
            "qwertyuiop" to 0f,
            "asdfghjkl" to 50f,
            "zxcvbnm" to 150f,
        )
        val map = mutableMapOf<Char, LetterKeyRect>()
        val w = 100f
        val h = 120f
        rows.forEachIndexed { rIdx, (letters, startX) ->
            letters.forEachIndexed { cIdx, ch ->
                map[ch] = LetterKeyRect(
                    x = startX + cIdx * w,
                    y = rIdx * h,
                    width = w,
                    height = h,
                )
            }
        }
        qwertyKeys = map
    }

    @Test
    fun `border slip onto invalid consonant snaps to valid pinyin vowel`() {
        // After "zh", 'y' is impossible while 'u' continues "zhu".
        // Tap lands just on 'y' side of the y|u boundary (y center=550, u center=650, border=600, tap=588).
        val yRect = qwertyKeys['y']!!
        val tapX = yRect.x + yRect.width * 0.88f // 12px inside y from y|u edge
        val tapY = yRect.y + yRect.height * 0.50f
        val resolved = DynamicKeyHitbox.resolve(
            rawKey = 'y',
            touchX = tapX,
            touchY = tapY,
            currentInput = "zh",
            keys = qwertyKeys,
        )
        assertEquals('u', resolved)
    }

    @Test
    fun `border slip after x onto o snaps to valid vowel i`() {
        // After "x", only 'i' and 'u' can form pinyin syllables ("xi", "xu"); "xo" is impossible.
        // Tap lands on left edge of 'o' near 'i|o' border.
        val oRect = qwertyKeys['o']!!
        val resolved = DynamicKeyHitbox.resolve(
            rawKey = 'o',
            touchX = oRect.x + oRect.width * 0.12f,
            touchY = oRect.y + oRect.height * 0.50f,
            currentInput = "x",
            keys = qwertyKeys,
        )
        assertEquals('i', resolved)
    }

    @Test
    fun `border slip after zhon onto f snaps to g`() {
        // After "zhon", only 'g' continues to "zhong"; 'f' cannot continue or start cleanly.
        val fRect = qwertyKeys['f']!!
        val resolved = DynamicKeyHitbox.resolve(
            rawKey = 'f',
            touchX = fRect.x + fRect.width * 0.88f,
            touchY = fRect.y + fRect.height * 0.50f,
            currentInput = "zhon",
            keys = qwertyKeys,
        )
        assertEquals('g', resolved)
    }

    @Test
    fun `center tap always preserves raw key including jianpin`() {
        // User intentionally types jianpin "zg" (中国) by hitting the center of 'g' (next to 'h' which would make "zh").
        val gRect = qwertyKeys['g']!!
        val resolved = DynamicKeyHitbox.resolve(
            rawKey = 'g',
            touchX = gRect.x + gRect.width * 0.52f,
            touchY = gRect.y + gRect.height * 0.48f,
            currentInput = "z",
            keys = qwertyKeys,
        )
        assertEquals('g', resolved)
    }

    @Test
    fun `touch offset calibrator learns confirmed bias and drops backspaced taps`() {
        // Simulate 10 confirmed taps on 'a' that consistently land +0.18 key-width to the right
        repeat(10) {
            TouchOffsetCalibrator.recordPendingTap('a', 0.18f, 0.05f)
            TouchOffsetCalibrator.onCompositionCommitted(null)
        }
        val (bx, by) = TouchOffsetCalibrator.biasFor('a')
        assertTrue("Expected positive learned X bias, got $bx", bx > 0.12f && bx <= 0.20f)
        assertTrue("Expected slight positive Y bias, got $by", by > 0.02f)

        // Backspaced bad tap must be dropped before commit and NOT poison calibration
        TouchOffsetCalibrator.recordPendingTap('a', -0.45f, -0.45f)
        TouchOffsetCalibrator.onComposingBackspace()
        TouchOffsetCalibrator.onCompositionCommitted(null)
        val (bxAfter, _) = TouchOffsetCalibrator.biasFor('a')
        assertEquals(bx, bxAfter, 0.0001f)
    }
}
