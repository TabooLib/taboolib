package taboolib.module.incision.api

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** 通配描述符匹配规则：织入、Site、伴生方法体与 dispatcher 共用，必须精确区分重载。 */
@DisplayName("DescriptorCodec 通配描述符匹配")
class DescriptorCodecPatternTest {

    @Test
    fun `exact descriptor only matches itself`() {
        assertTrue(DescriptorCodec.matchesPattern("(I)I", "(I)I"))
        assertFalse(DescriptorCodec.matchesPattern("(I)I", "(Ljava/lang/String;)Ljava/lang/String;"))
    }

    @Test
    fun `any args any return`() {
        val parsed = DescriptorCodec.parseMethod("a.B#m(*)")!!.descriptor
        for (pattern in listOf("(*)", "(*)*", parsed)) {
            assertTrue(DescriptorCodec.matchesPattern(pattern, "(I)I"), pattern)
            assertTrue(DescriptorCodec.matchesPattern(pattern, "(Ljava/lang/String;)V"), pattern)
            assertTrue(DescriptorCodec.matchesPattern(pattern, "()V"), pattern)
        }
    }

    @Test
    fun `wildcard args keeps return constraint`() {
        assertTrue(DescriptorCodec.matchesPattern("(*)V", "(I)V"))
        assertFalse(DescriptorCodec.matchesPattern("(*)V", "(I)I"), "(*)V 不应命中非 void 重载")
    }

    @Test
    fun `wildcard return keeps args constraint`() {
        assertTrue(DescriptorCodec.matchesPattern("()*", "()I"))
        assertFalse(DescriptorCodec.matchesPattern("()*", "(I)I"), "()* 不应命中有参重载")
        assertTrue(DescriptorCodec.matchesPattern("(I)*", "(I)J"))
        assertFalse(DescriptorCodec.matchesPattern("(I)*", "(J)J"))
    }
}
