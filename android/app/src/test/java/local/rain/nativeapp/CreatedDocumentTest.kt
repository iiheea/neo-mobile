package local.rain.nativeapp

import org.junit.Test
import org.junit.Assert.*

class CreatedDocumentTest {
    @Test fun onlyIncompleteFilesAreRemoved() {
        repeat(20) {
            var calls=0
            val saved=CreatedDocument{calls++;true}
            assertTrue(saved.publish())
            assertTrue(saved.discard())
            assertFalse(saved.publish())
            assertEquals(0,calls)
            val partial=CreatedDocument{calls++;true}
            assertTrue(partial.discard())
            assertTrue(partial.discard())
            assertFalse(partial.publish())
            assertEquals(1,calls)
            val denied=CreatedDocument{throw SecurityException()}
            assertFalse(denied.discard())
            assertFalse(denied.publish())
        }
    }
}
