package app.wavefold.converter

/** Explicit foreground/background pairs avoid inherited black labels on dark custom cards. */
internal data class ConverterPalette(
    val primary: Long, val onPrimary: Long, val background: Long, val surface: Long,
    val surfaceVariant: Long, val onSurface: Long, val onSurfaceVariant: Long, val outline: Long,
) {
    companion object {
        val Dark = ConverterPalette(0xFFFF7184, 0xFF161014, 0xFF101012, 0xFF19191D,
            0xFF303039, 0xFFF5F4F7, 0xFFC8C4CC, 0xFF77717E)
        val Light = ConverterPalette(0xFFB91D3B, 0xFFFFFFFF, 0xFFF4F3F6, 0xFFFFFFFF,
            0xFFECEBF0, 0xFF16161A, 0xFF55515D, 0xFF77717E)
    }
}

internal enum class ConverterTheme {
    SYSTEM, LIGHT, DARK;
    fun isDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }
    companion object {
        fun parse(value: String?): ConverterTheme = entries.firstOrNull { it.name == value } ?: SYSTEM
    }
}
