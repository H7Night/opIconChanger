package com.opiconchanger.iconpack

import org.junit.Assert.assertEquals
import org.junit.Test

class IconPackSearchTest {

    @Test
    fun normalizeSearchTextRemovesSeparatorsAndLowercasesOnce() {
        assertEquals("telegram123", normalizeSearchText("Tele_gram-123"))
    }
}
