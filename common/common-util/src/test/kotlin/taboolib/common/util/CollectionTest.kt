package taboolib.common.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CollectionTest {

    @Test
    fun `reverse iteration keeps the original indices within bounds`() {
        val visited = mutableListOf<Pair<Int, String>>()
        listOf("a", "b", "c", "d").each(start = 2, end = 0, reversed = true) { index, item ->
            visited += index to item
        }
        assertEquals(listOf(2 to "c", 1 to "b"), visited)
    }

    @Test
    fun `reverse iteration reads a one shot iterable once`() {
        val values = sequenceOf("a", "b", "c").constrainOnce().asIterable()
        val visited = mutableListOf<Pair<Int, String>>()
        values.each(reversed = true) { index, item ->
            visited += index to item
            if (index == 1) close()
        }
        assertEquals(listOf(2 to "c", 1 to "b"), visited)
    }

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
