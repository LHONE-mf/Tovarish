package com.geniex.demo

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.ModelManagerWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

// Same UID, separate process: model files remain in the existing app sandbox.
// Messenger messages contain only strings/numbers, never native handles.
internal object InferenceProtocol {
    const val LOAD = 1
    const val GENERATE = 2
    const val RESET = 3
    const val UNLOAD = 4
    const val STOP = 5
}

class TextInferenceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serial = Mutex()
    private val ready = CompletableDeferred<Unit>()
    private var engine: LlmWrapper? = null
    private val requests = InferenceRequests()
    private val history = arrayListOf<ChatMessage>()
    private fun memoryReport(): String {
        val info = android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(info)
        val values = runCatching {
            java.io.File("/proc/self/status").readLines().filter {
                it.startsWith("VmRSS:") || it.startsWith("VmHWM:")
            }.associate { it.substringBefore(':') to it.substringAfter(':').trim().substringBefore(' ').toLong() }
        }.getOrDefault(emptyMap())
        return "Worker PSS ${info.totalPss / 1024} MiB | RSS ${values["VmRSS"]?.div(1024) ?: "?"} MiB | RSS lifetime peak ${values["VmHWM"]?.div(1024) ?: "?"} MiB"
    }
    private val receiver = Messenger(Handler(Looper.getMainLooper()) { msg ->
        val op = msg.what
        val id = msg.arg1
        val args = Bundle(msg.data)
        val reply = msg.replyTo
        if (reply == null) return@Handler true
        if (op == InferenceProtocol.STOP) requests.stop(msg.arg2)
        val generation = if (op == InferenceProtocol.GENERATE) requests.begin(id) else null
        scope.launch {
            fun send(kind: String, text: String = "") {
                val response = Message.obtain(null, 0)
                response.arg1 = id
                response.data = Bundle().apply {
                    putString("kind", kind)
                    putString("text", text)
                }
                reply.send(response)
            }
            try {
                if (op == InferenceProtocol.STOP) {
                    send("done")
                } else serial.withLock {
                    withTimeout(30_000) { ready.await() }
                    when (op) {
                        InferenceProtocol.LOAD -> {
                            check(engine == null) { "Unload the current model first" }
                            val paths = ModelManagerWrapper.getPaths(requireNotNull(args.getString("model")))
                                ?: error("Model paths unavailable in inference process")
                            val runtime = paths.runtime_id.ifEmpty { requireNotNull(args.getString("runtime")) }
                            val qairt = runtime == "qairt"
                            val conf = ModelConfig(
                                nCtx = if (qairt) 0 else args.getInt("context", 1024),
                                nGpuLayers = if (qairt) 0 else args.getInt("layers"),
                                enable_thinking = args.getBoolean("thinking"))
                            engine = LlmWrapper.builder().llmCreateInput(LlmCreateInput(
                                model_name = paths.model_name, model_path = paths.model_path,
                                tokenizer_path = paths.tokenizer_path, config = conf, runtime_id = runtime,
                                compute_unit = requireNotNull(args.getString("device")))).build().getOrThrow()
                            history.clear()
                            send("loaded", runtime + " | worker PID " + android.os.Process.myPid())
                            send("memory", memoryReport())
                        }
                        InferenceProtocol.GENERATE -> {
                            val request = checkNotNull(generation) { "A generation request is already in progress" }
                            val current = checkNotNull(engine) { "No model loaded" }
                            val user = requireNotNull(args.getString("prompt"))
                            check(user.length <= 32768) { "Prompt too long" }
                            val previousSize = history.size
                            val output = StringBuilder()
                            var profile: String? = null
                            var completed = false
                            try {
                                val finished = request.run(stopNative = { current.stopStream() }) {
                                    history.add(ChatMessage("user", user))
                                    val formatted = current.applyChatTemplate(history.toTypedArray(), null,
                                        args.getBoolean("thinking")).getOrThrow()
                                    current.generateStreamFlow(formatted.formattedText,
                                        GenerationConfigSample(maxTokens = args.getInt("maxTokens", 2048).coerceIn(1, 2048)).toGenerationConfig()).collect { event ->
                                        when (event) {
                                            is LlmStreamResult.Token -> request.publish {
                                                output.append(event.text)
                                                send("token", event.text)
                                            }
                                            is LlmStreamResult.Completed -> {
                                                val p = event.profile
                                                profile = String.format(Locale.US,
                                                    "TTFT: %.2f ms; Prompt Tokens: %s; Prefilling Speed: %.2f tok/s\nGenerated Tokens: %s; Decoding Speed: %.2f tok/s",
                                                    p.ttftMs, p.promptTokens, p.prefillSpeed, p.generatedTokens, p.decodingSpeed)
                                            }
                                            is LlmStreamResult.Error -> throw event.throwable
                                        }
                                    }
                                }
                                if (finished) {
                                    val stats = checkNotNull(profile) { "Generation stopped before completion" }
                                    history.add(ChatMessage("assistant", output.toString()))
                                    completed = true
                                    send("profile", stats)
                                    send("memory", memoryReport())
                                }
                            } finally {
                                if (!completed && history.size > previousSize) {
                                    history.removeAt(history.lastIndex)
                                    // Wait for this worker before touching its native conversation state.
                                    withContext(NonCancellable) { current.reset() }
                                }
                            }
                        }
                        InferenceProtocol.RESET -> {
                            checkNotNull(engine).reset()
                            history.clear()
                        }
                        InferenceProtocol.UNLOAD -> {
                            engine?.destroy()
                            engine = null
                            history.clear()
                        }
                        else -> error("Unknown inference operation")
                    }
                }
                generation?.let(requests::finish)
                if (op != InferenceProtocol.STOP) send("done")
            } catch (e: Exception) {
                generation?.let(requests::finish)
                runCatching { send("error", e.message ?: e.javaClass.simpleName) }
            }
        }
        true
    })

    override fun onCreate() {
        super.onCreate()
        GenieXSdk.getInstance().init(this, object : GenieXSdk.InitCallback {
            override fun onSuccess() { ready.complete(Unit) }
            override fun onFailure(reason: String) { ready.completeExceptionally(IllegalStateException(reason)) }
        })
    }
    override fun onBind(intent: Intent?): IBinder = receiver.binder
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
        // A blocked native operation cannot safely be destroyed on another thread.
        // Terminate only the dedicated worker when its final binding is removed.
        if (android.app.Application.getProcessName() == packageName + ":inference")
            android.os.Process.killProcess(android.os.Process.myPid())
    }
}
