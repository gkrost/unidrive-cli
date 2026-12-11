package org.krost.unidrive.cli

import kotlin.test.Test
import kotlin.test.assertEquals

class StatusCellWidthTest {
    @Test
    fun `cellWidth does not count the variation selector that follows a glyph`() {
        assertEquals(1, cellWidth("☁︎"))
        assertEquals(9, cellWidth("[⚠︎ STALE]"))
    }

    @Test
    fun `truncateToCells keeps a glyph together with its variation selector`() {
        assertEquals("☁︎", truncateToCells("☁︎ abc", 1))
        assertEquals("[⚠︎ STALE]", truncateToCells("[⚠︎ STALE]", 9))
        assertEquals("[⚠︎ STAL", truncateToCells("[⚠︎ STALE]", 7))
    }
}
