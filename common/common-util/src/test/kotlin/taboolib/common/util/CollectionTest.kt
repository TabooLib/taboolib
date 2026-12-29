package taboolib.common.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CollectionTest {

    @Test
    fun `addSafely appends without leaving a trailing default`() {
        val list = mutableListOf("a")
        list.addSafely(list.size, "b", "-")
        assertEquals(listOf("a", "b"), list)
    }

    @Test
    fun `addSafely fills only the gap before the insertion index`() {
        val list = mutableListOf("a")
        list.addSafely(3, "d", "-")
        assertEquals(listOf("a", "-", "-", "d"), list)

        list.addSafely(1, "b", "-")
        assertEquals(listOf("a", "b", "-", "-", "d"), list)
    }
}
