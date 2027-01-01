package app.collab.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class GlassSpecTest {
    @Test
    fun darkAndLightCardsUseOpaqueThemeSurfaces() {
        val dark = GlassSpec.card(true)
        assertEquals(Color(0xFF171A22), dark.surfaceColor)
        assertEquals(1f, dark.surfaceColor.alpha)
        assertEquals(Color(0xFF2E3342), dark.borderColor)

        val light = GlassSpec.card(false)
        assertEquals(Color.White, light.surfaceColor)
        assertEquals(1f, light.surfaceColor.alpha)
        assertEquals(Color(0xFFDDE0EA), light.borderColor)
    }

    @Test
    fun userBubbleIsOpaqueBrandFillWithoutBorder() {
        val base = Color(0xFF5B55E7)
        val lightBubble = GlassSpec.userBubble(false, base)
        assertEquals(base, lightBubble.surfaceColor)
        assertEquals(1f, lightBubble.surfaceColor.alpha)
        assertEquals(Color.Transparent, lightBubble.borderColor)

        val darkBubble = GlassSpec.userBubble(true, base)
        assertEquals(base, darkBubble.surfaceColor)
        assertEquals(1f, darkBubble.surfaceColor.alpha)
        assertEquals(Color.Transparent, darkBubble.borderColor)

        val faded = GlassSpec.userBubble(false, base.copy(alpha = 0.5f))
        assertEquals(1f, faded.surfaceColor.alpha)
        assertEquals(base, faded.surfaceColor)
    }

    @Test
    fun errorCardUsesOpaqueErrorContainerAndCardBorder() {
        val container = Color(0xFF4B1B1F)
        val error = GlassSpec.error(true, container)
        assertEquals(container, error.surfaceColor)
        assertEquals(1f, error.surfaceColor.alpha)
        assertEquals(Color(0xFF2E3342), error.borderColor)

        val faded = GlassSpec.error(false, container.copy(alpha = 0.6f))
        assertEquals(1f, faded.surfaceColor.alpha)
        assertEquals(container, faded.surfaceColor)
    }
}
