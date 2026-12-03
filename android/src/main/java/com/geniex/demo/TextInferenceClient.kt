package com.geniex.demo

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal class TextInferenceClient(private val context: Context, private val onLost: () -> Unit) {
    private var remote: Messenger? = null
    private var binding = false
    private var connected = CompletableDeferred<Messenger>()
    private var nextId = 0
    private var generationId: Int? = null
    private val pending = mutableMapOf<Int, Channel<Bundle>>()
    private val receiver = Messenger(Handler(Looper.getMainLooper()) { msg ->
        pending[msg.arg1]?.trySend(Bundle(msg.data))
        true
    })
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!binding) return
            val messenger = Messenger(binder)
            remote = messenger
            connected.complete(messenger)
        }
        override fun onServiceDisconnected(name: ComponentName) = lost()
        override fun onBindingDied(name: ComponentName) = lost()
        override fun onNullBinding(name: ComponentName) = lost()
    }
    private fun lost() {
        val wasBound = binding
        close()
        if (wasBound) onLost()
    }
    // All state accessed only on the main dispatcher, including Binder callbacks.
    fun close() {
        val failure = IllegalStateException("Inference process disconnected")
        remote = null
        generationId = null
        connected.completeExceptionally(failure)
        pending.values.forEach { it.close(failure) }
        pending.clear()
        if (binding) {
            binding = false
            runCatching { context.unbindService(connection) }
        }
    }
    private suspend fun connect(): Messenger {
        remote?.let { return it }
        if (!binding) {
            connected = CompletableDeferred()
            binding = context.bindService(Intent(context, TextInferenceService::class.java),
                connection, Context.BIND_AUTO_CREATE)
            check(binding) { "Cannot bind inference process" }
        }
        return withTimeout(15_000) { connected.await() }
    }
    suspend fun call(op: Int, args: Bundle = Bundle(), event: (Bundle) -> Unit = {}) =
        withContext(Dispatchers.Main.immediate) {
            val stopping = if (op == InferenceProtocol.STOP) generationId ?: return@withContext else null
            val target = try {
                if (op == InferenceProtocol.LOAD) connect()
                else checkNotNull(remote) { "Inference process not connected" }
            } catch (e: Exception) {
                lost()
                throw e
            }
            val id = ++nextId
            if (op == InferenceProtocol.GENERATE) {
                check(generationId == null) { "A generation request is already in progress" }
                generationId = id
            }
            val responses = Channel<Bundle>(Channel.UNLIMITED)
            pending[id] = responses
            try {
                val request = Message.obtain(null, op)
                request.arg1 = id
                if (stopping != null) request.arg2 = stopping
                request.replyTo = receiver
                request.data = args
                target.send(request)
                withTimeout(if (op == InferenceProtocol.GENERATE) 300_000 else 120_000) {
                    while (true) {
                        val result = responses.receive()
                        when (result.getString("kind")) {
                            "done" -> break
                            "error" -> error(result.getString("text").orEmpty())
                            else -> event(result)
                        }
                    }
                }
            } catch (e: Exception) {
                // Do not reuse an uncertain native session after timeouts or Binder failures.
                if (e is TimeoutCancellationException || e is android.os.RemoteException) lost()
                throw e
            } finally {
                if (generationId == id) generationId = null
                pending.remove(id)
                responses.close()
            }
        }
}
