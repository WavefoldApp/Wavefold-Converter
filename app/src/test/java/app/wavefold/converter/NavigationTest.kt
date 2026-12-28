package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class NavigationTest {
    @Test fun onlyTopLevelRoutesAppearInFloatingNav() {
        assertEquals(listOf(Page.CONVERTER, Page.QUEUE, Page.SETTINGS), Page.tabs)
        assertTrue(Page.tabs.all { it.tab == it && !it.isSettingsDetail })
    }

    @Test fun settingsDetailsKeepSettingsSelectedAndHideConversionActions() {
        for (detail in listOf(Page.ABOUT, Page.UPDATES)) {
            assertEquals(Page.SETTINGS, detail.tab)
            assertTrue(detail.isSettingsDetail)
            assertFalse(detail.showsConversionActions)
        }
        assertFalse(Page.SETTINGS.showsConversionActions)
        assertTrue(Page.CONVERTER.showsConversionActions)
        assertTrue(Page.QUEUE.showsConversionActions)
    }
}
