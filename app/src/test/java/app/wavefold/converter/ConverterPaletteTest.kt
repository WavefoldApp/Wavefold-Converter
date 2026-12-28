package app.wavefold.converter

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class ConverterPaletteTest {
    private fun luminance(color: Long): Double {
        fun channel(shift: Int): Double {
            val c = ((color shr shift) and 255).toDouble() / 255
            return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }
    private fun contrast(a: Long, b: Long): Double {
        val x = luminance(a); val y = luminance(b)
        return (maxOf(x,y)+0.05)/(minOf(x,y)+0.05)
    }
    @Test fun appearancePreferenceResolvesAndFallsBackSafely() {
        org.junit.Assert.assertEquals(ConverterTheme.SYSTEM, ConverterTheme.parse(null))
        org.junit.Assert.assertEquals(ConverterTheme.SYSTEM, ConverterTheme.parse("obsolete"))
        org.junit.Assert.assertEquals(ConverterTheme.DARK, ConverterTheme.parse("DARK"))
        assertTrue(ConverterTheme.SYSTEM.isDark(true))
        org.junit.Assert.assertFalse(ConverterTheme.SYSTEM.isDark(false))
        assertTrue(ConverterTheme.DARK.isDark(false))
        org.junit.Assert.assertFalse(ConverterTheme.LIGHT.isDark(true))
    }
    @Test fun textHasMinimumContrastInBothThemes() {
        for (p in listOf(ConverterPalette.Dark, ConverterPalette.Light)) {
            for ((foreground, background) in listOf(p.onSurface to p.surface, p.onSurface to p.background,
                p.onSurfaceVariant to p.surface, p.onSurfaceVariant to p.surfaceVariant,
                p.onSurfaceVariant to p.background, p.onPrimary to p.primary, p.primary to p.surface, p.primary to p.surfaceVariant, p.primary to p.background, p.onSurface to p.surfaceVariant)) {
                assertTrue("Contrast ${contrast(foreground, background)}", contrast(foreground, background) >= 4.5)
            }
        }
    }
}
