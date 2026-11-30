package org.krost.unidrive.cli

import kotlinx.coroutines.cancel
import kotlinx.coroutines.slf4j.MDCContext
import kotlin.test.Test
import kotlin.test.assertNull

class HydrationUploadScopeMdcTest {
    // gkrost/unidrive-cli#1121: the build and profile of the daemon are logback properties, so the scope's lines carry them
    // on any thread; an MDCContext on the scope would copy the MDC on every resume of every upload coroutine.
    @Test
    fun `hydration_upload_scope_carries_no_mdc_context_element`() {
        val scope = hydrationUploadScope()
        try {
            assertNull(scope.coroutineContext[MDCContext])
        } finally {
            scope.cancel()
        }
    }
}
