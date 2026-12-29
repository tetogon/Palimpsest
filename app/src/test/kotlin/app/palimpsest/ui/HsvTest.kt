package app.palimpsest.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class HsvTest {
    @Test
    fun `colours survive the picker`() {
        for (r in 0..255 step 15) for (g in 0..255 step 15) for (b in 0..255 step 15) {
            val c = Color(r, g, b)
            assertEquals(ThemeCss.hex(c), ThemeCss.hex(hsvOf(c).color()))
        }
        assertEquals(Hsv(120f, 1f, 1f), hsvOf(Color.Green))
        assertEquals(Hsv(0f, 0f, 0f), hsvOf(Color.Black))
    }
}
