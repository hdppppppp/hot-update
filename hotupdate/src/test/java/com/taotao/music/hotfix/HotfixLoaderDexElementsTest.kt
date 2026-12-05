package com.taotao.music.hotfix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class HotfixLoaderDexElementsTest {
    @Test
    fun patchElementsArePrependedAndTheHostArrayTypeIsPreserved() {
        val base = arrayOf(Element("base-1"), Element("base-2"))
        val patch = arrayOf(Element("patch"))

        val combined = prependDexElements(base, patch)

        assertEquals(base.javaClass, combined.javaClass)
        assertArrayEquals(arrayOf(Element("patch"), Element("base-1"), Element("base-2")), combined as Array<*>)
    }

    @Test(expected = IllegalArgumentException::class)
    fun incompatibleElementArrayTypesAreRejectedBeforeMutation() {
        prependDexElements(arrayOf("base"), arrayOf(Any()))
    }

    private data class Element(val name: String)
}
