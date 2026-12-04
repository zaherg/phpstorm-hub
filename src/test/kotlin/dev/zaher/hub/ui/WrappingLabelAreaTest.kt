package dev.zaher.hub.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JPanel

class WrappingLabelAreaTest {

    @Test
    fun `wrapping label area keeps zero minimum width and wraps tall when narrow`() {
        val longSummary = "Summary: ### Code Review Summary Read-only review of the uncommitted changes in " +
            "/Users/zaher/Code/wp-plugins/redis-cache/includes/class-plugin.php and " +
            "/Users/zaher/Code/wp-plugins/redis-cache/includes/class-rest-endpoints.php with zero findings."

        val area = WrappingLabelArea().apply {
            text = longSummary
        }
        val box = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createEmptyBorder(4, 8, 4, 8)
            add(area)
        }
        val host = JPanel(BorderLayout()).apply {
            add(box, BorderLayout.NORTH)
        }

        // Before layout, minimum width must be 0 so JBSplitter is never forced wider
        assertEquals(0, area.minimumSize.width)
        assertEquals(true, area.getClientProperty("html.disable"))

        // Wide layout
        host.size = Dimension(1400, 600)
        host.doLayout()
        box.doLayout()
        val widePref = area.preferredSize

        // Narrow layout: preferred height must increase and width must stay within container
        host.size = Dimension(320, 600)
        host.doLayout()
        box.doLayout()
        val narrowPref = area.preferredSize

        assertTrue(narrowPref.width <= 320, "Expected wrapped width <= 320, got ${narrowPref.width}")
        assertTrue(
            narrowPref.height > widePref.height,
            "Expected wrapped height at 320px (${narrowPref.height}) > height at 1400px (${widePref.height})",
        )
        assertEquals(0, area.minimumSize.width)
    }
}
