package taboolib.library.xseries

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class XMaterialTest {

    @Test
    fun `matches poplar materials without breaking legacy names`() {
        assertEquals(XMaterial.POPLAR_PLANKS, XMaterial.matchXMaterial("poplar planks").get())
        assertEquals(XMaterial.SPRUCE_PLANKS, XMaterial.matchXMaterial("WOOD:1").get())
        assertFalse(XMaterial.matchXMaterial("nonexistent poplar item").isPresent)
    }
}
