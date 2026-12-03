package com.geniex.demo

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class InferenceRequests {
    private var current: Request? = null

    @Synchronized fun begin(id: Int): Request? {
        if (current != null) return null
        return Request(id).also { current = it }
    }

    @Synchronized fun stop(id: Int) {
        current?.takeIf { it.id == id }?.stop()
    }

    @Synchronized fun finish(request: Request) {
        if (current === request) current = null
    }

    internal class Request(val id: Int) {
        private val stopped = CompletableDeferred<Unit>()
        private var completed = false

        @Synchronized fun stop() {
            if (!completed) stopped.complete(Unit)
        }

        @Synchronized fun publish(send: () -> Unit): Boolean {
            if (completed || stopped.isCompleted) return false
            send()
            return true
        }

        @Synchronized private fun complete(): Boolean {
            completed = true
            return !stopped.isCompleted
        }

        suspend fun run(stopNative: suspend () -> Unit, generate: suspend () -> Unit): Boolean = coroutineScope {
            if (stopped.isCompleted) return@coroutineScope false
            val worker = launch(start = CoroutineStart.LAZY) { generate() }
            val stopper = launch(start = CoroutineStart.UNDISPATCHED) {
                stopped.await()
                worker.cancel()
                // The SDK can still be entering JNI when the first stop arrives.
                // Keep the stop scoped to this worker until its native call returns.
                while (!worker.isCompleted) {
                    stopNative()
                    delay(20)
                }
            }
            try {
                worker.join()
                complete()
            } finally {
                stopper.cancelAndJoin()
            }
        }
    }
}
