package com.sms2sheets.app.data.db

import org.junit.Assert.assertEquals
import org.junit.Test

class ConvertersTest {

    private val converters = Converters()

    @Test
    fun `round-trips InsertPosition values and falls back to BOTTOM`() {
        assertEquals("TOP", converters.fromInsertPosition(InsertPosition.TOP))
        assertEquals("BOTTOM", converters.fromInsertPosition(InsertPosition.BOTTOM))
        assertEquals(InsertPosition.TOP, converters.toInsertPosition("TOP"))
        assertEquals(InsertPosition.BOTTOM, converters.toInsertPosition("BOTTOM"))
        assertEquals(InsertPosition.BOTTOM, converters.toInsertPosition("UNKNOWN"))
    }
}
