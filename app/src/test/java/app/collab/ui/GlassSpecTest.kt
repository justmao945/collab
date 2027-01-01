package app.collab.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassSpecTest {
    @Test
    fun darkAndLightCardSpecsMatchApprovedTokens() {
        val dark = GlassSpec.card(true)
        assertEquals(16.dp, dark.blurRadius)
        assertEquals(Color(0xFF171A22).copy(alpha = 0.55f), dark.backgroundColor)
        assertEquals(Color.White.copy(alpha = 0.06f), dark.tint)
        assertEquals(Color(0xFF2E3342), dark.borderColor)

        val light = GlassSpec.card(false)
        assertEquals(14.dp, light.blurRadius)
        assertEquals(Color.White.copy(alpha = 0.62f), light.backgroundColor)
        assertEquals(Color.White.copy(alpha = 0.20f), light.tint)
        assertEquals(Color(0xFFDDE0EA), light.borderColor)
    }

    @Test
    fun userBubbleAndErrorMessageOverrideAlphaWithOpaqueFallback() {
        val base = Color(0xFF5B55E7)
        val lightBubble = GlassSpec.userBubble(false, base)
        assertEquals(base.copy(alpha = 0.90f), lightBubble.backgroundColor)
        assertEquals(base.copy(alpha = 0.94f), lightBubble.fallbackColor)
        val darkBubble = GlassSpec.userBubble(true, base)
        assertEquals(base.copy(alpha = 0.86f), darkBubble.backgroundColor)
        assertEquals(base.copy(alpha = 0.94f), darkBubble.fallbackColor)

        val error = GlassSpec.error(true, Color(0xFF4B1B1F))
        assertEquals(Color(0xFF4B1B1F).copy(alpha = 0.78f), error.backgroundColor)
        assertEquals(Color(0xFF4B1B1F).copy(alpha = 0.94f), error.fallbackColor)
        assertEquals(12.dp, error.blurRadius)
    }

    @Test
    fun streamingReducesBlurToTwelveDpOnlyWhileDirectorActive() {
        val spec = GlassSpec.card(true)
        assertEquals(12.dp, GlassSpec.forStreaming(spec, directorActive = true).blurRadius)
        assertEquals(16.dp, GlassSpec.forStreaming(spec, directorActive = false).blurRadius)
    }

    @Test
    fun blurIsGatedToApi31AndBelowFallsBackToFlatTint() {
        assertFalse(GlassSpec.supportsBlur(30))
        assertTrue(GlassSpec.supportsBlur(31))
        assertEquals(0.dp, GlassSpec.effectiveBlur(16.dp, 30))
        assertEquals(16.dp, GlassSpec.effectiveBlur(16.dp, 31))
        val spec = GlassSpec.card(false)
        assertEquals(spec.fallbackColor, GlassSpec.forStreaming(spec, true).fallbackColor)
    }
}
