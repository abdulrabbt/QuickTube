package com.edureminder.quicktube.core.downloadsheet

import org.junit.Assert.assertEquals
import org.junit.Test

class SelectAllTest {
    private val ids = listOf("photo0", "photo1", "photo2")

    @Test
    fun ticksEveryItemWhenSomeAreUnticked() {
        // A post's items arrive all ticked; after the user leaves nothing or only one ticked, "Select all" re-ticks all.
        assertEquals(ids.toSet(), toggleAll(emptySet(), ids))
        assertEquals(ids.toSet(), toggleAll(setOf("photo1"), ids))
    }

    @Test
    fun unticksEveryItemWhenAllAreTicked() {
        assertEquals(emptySet<String>(), toggleAll(ids.toSet(), ids))
    }

    @Test
    fun emptyListStaysEmpty() {
        assertEquals(emptySet<String>(), toggleAll(emptySet(), emptyList()))
    }
}
