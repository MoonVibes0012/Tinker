package com.tinker.app.feature.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeUiStateTest {
    @Test
    fun `home has four feature cards with mod menu last`() {
        val features = HomeUiState().features
        assertEquals(4, features.size)
        assertEquals(listOf("rustify", "fastlog", "submodule", "modmenu"), features.map { it.id })
        val mod = features.last()
        assertEquals("Mod Menu", mod.title)
        assertEquals("Overlay debug app sendiri · 3 mode", mod.description)
        assertTrue(features.take(3).none { it.id == "modmenu" })
    }
}
