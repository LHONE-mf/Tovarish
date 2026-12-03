package com.geniex.demo

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class InferenceRequestsTest {
    @Test fun stopBeforeWorkerStartsDoesNotEnterNativeCode() = runBlocking {
        val requests = InferenceRequests()
        val request = checkNotNull(requests.begin(1))
        requests.stop(1)
        requests.stop(1)

        assertFalse(request.run({ fail("STOP reached an inactive native engine") }) {
            fail("A stopped request started")
        })
        assertFalse(request.publish { fail("A stopped request emitted a callback") })

        requests.finish(request)
        val next = checkNotNull(requests.begin(2))
        requests.stop(1)
        assertTrue(next.run({ fail("A stale STOP reached the new request") }) {})
        requests.finish(next)
    }

    @Test fun activeStopUnblocksTheWorkerAndDropsItsLateCallback() = runBlocking {
        withTimeout(2000) {
            val requests = InferenceRequests()
            val request = checkNotNull(requests.begin(10))
            val started = CompletableDeferred<Unit>()
            val nativeReleased = CompletableDeferred<Unit>()
            var tokens = 0
            val generating = async {
                request.run({ nativeReleased.complete(Unit) }) {
                    withContext(NonCancellable) {
                        request.publish { tokens++ }
                        started.complete(Unit)
                        nativeReleased.await()
                        request.publish { tokens++ }
                    }
                }
            }

            started.await()
            assertNull(requests.begin(11))
            requests.stop(10)
            assertFalse(generating.await())
            assertEquals(1, tokens)

            requests.finish(request)
            assertNotNull(requests.begin(11))
        }
    }

    @Test fun nativeFailureReleasesTheRequestForRetry() = runBlocking {
        val requests = InferenceRequests()
        val failed = checkNotNull(requests.begin(1))
        val error = runCatching { failed.run({}) { error("native failed") } }.exceptionOrNull()
        assertEquals("native failed", error?.message)
        requests.finish(failed)
        assertTrue(checkNotNull(requests.begin(2)).run({}) {})
    }
}
