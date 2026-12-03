package com.geniex.demo

import android.content.Context
import android.os.Bundle
import com.geniex.demo.bean.ModelData
import com.geniex.sdk.ModelManagerWrapper
import com.geniex.sdk.bean.ComputeUnitValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/** Runs the same text workload for each requested backend and persists completed windows. */
internal suspend fun runTextBenchmark(
    context: Context,
    textInference: TextInferenceClient,
    model: ModelData,
    selected: List<String>,
    energyEnabled: Boolean,
    updateMemory: (String) -> Unit,
    progress: (status: String, cancelLabel: String?) -> Unit,
): String {
    val results = StringBuilder()
    val probe = BatteryEnergyProbe(context)
    val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
    val choices = listOf("CPU" to ComputeUnitValue.CPU.value, "GPU" to ComputeUnitValue.GPU.value, "NPU" to ComputeUnitValue.NPU.value).filter { it.first in selected }
    val native = model.runtime == "qairt"
    var workerMemory = ""
    fun reportMemory(result: Bundle) {
        workerMemory = result.getString("text").orEmpty()
        updateMemory(workerMemory)
    }
    val rows = org.json.JSONArray()
    val timestamp = System.currentTimeMillis()
    val prefs = context.getSharedPreferences("native_load", Context.MODE_PRIVATE)
    var nativePending = false
    fun checkConditions(sample: EnergySample) {
        probe.stopReason(sample)?.let { error(it) }
        val mem = android.app.ActivityManager.MemoryInfo()
        manager.getMemoryInfo(mem)
        check(!mem.lowMemory && mem.availMem >= (if (native) 5L else 2L) * 1073741824L) { "Insufficient available RAM (conservative preflight)" }
    }
    suspend fun sample() = kotlinx.coroutines.withContext(Dispatchers.IO) { probe.sample() }
    suspend fun measured(window: EnergyWindow, operation: suspend () -> Unit) = kotlinx.coroutines.coroutineScope {
        val initial = sample()
        checkConditions(initial)
        window.add(initial)
        val monitor = launch {
            while (true) {
                kotlinx.coroutines.delay(500)
                val reading = sample()
                checkConditions(reading)
                window.add(reading)
            }
        }
        try { operation() } finally {
            monitor.cancel()
            monitor.join()
        }
        val final = sample()
        checkConditions(final)
        window.add(final)
    }
    try {
        check(kotlinx.coroutines.withContext(Dispatchers.IO) { ModelManagerWrapper.getPaths(model.modelName) != null }) { "Download the model first." }
        var currentScale: Double? = null
        if (energyEnabled) {
            val baseline = EnergyWindow()
            progress("Energy benchmark: idle baseline", null)
            measured(baseline) { kotlinx.coroutines.delay(60000) }
            currentScale = baseline.inferredScale()
            results.append("60-second idle calibration:\n").append(baseline.report(scale = currentScale)).append("\n\n")
            if (currentScale == null) results.append("Energy unavailable; performance test continues.\n\n")
        }
        if (native) {
            check(model.chipset == android.os.Build.SOC_MODEL.trim().uppercase(Locale.US)) { "Chipset mismatch" }
            check(prefs.getString("pending_id", null) == null) { "Previous native load interrupted; diagnosis required" }
            val paths = kotlinx.coroutines.withContext(Dispatchers.IO) { ModelManagerWrapper.getPaths(model.modelName) }
                ?: error("Model not downloaded")
            check(paths.runtime_id == "qairt") { "Unexpected runtime in cache" }
            val file = File(paths.model_path)
            val dir = if (file.isDirectory) file else file.parentFile
            val weights = dir?.listFiles()?.filter { it.isFile && it.name.endsWith(".bin", true) }?.sumOf { it.length() } ?: 0L
            val mem = android.app.ActivityManager.MemoryInfo()
            manager.getMemoryInfo(mem)
            val minimum = maxOf(5L * 1073741824L, weights + 1610612736L, mem.threshold + 1073741824L)
            check(mem.availMem >= minimum && !mem.lowMemory) { "QAIRT RAM preflight blocked: available " + (mem.availMem / 1048576) + " MiB; required " + (minimum / 1048576) + " MiB (provisional)" }
        }
        for (round in 0..2) {
            for (index in choices.indices) {
                val (label, device) = choices[(round + index) % choices.size]
                progress("Energy benchmark " + (round + 1) + "/3: " + label + " requested",
                    "Cancel " + label + " " + (round + 1) + "/3")
                checkConditions(sample())
                if (native) {
                    check(prefs.edit().putString("pending_id", model.id)
                        .putString("pending", model.displayName + " | benchmark | " + java.util.Date()).commit())
                    nativePending = true
                }
                val startLoad = android.os.SystemClock.elapsedRealtime()
                val loadWindow = EnergyWindow()
                measured(loadWindow) {
                    kotlinx.coroutines.withTimeout(60_000) {
                        textInference.call(InferenceProtocol.LOAD, Bundle().apply {
                            putString("model", model.modelName)
                            putString("runtime", model.runtime ?: "llama_cpp")
                            putString("device", device)
                            putInt("layers", if (native || label == "CPU") 0 else 999)
                            putInt("context", if (native) 0 else 1024)
                            putBoolean("thinking", false)
                        }) { if (it.getString("kind") == "memory") reportMemory(it) }
                    }
                }
                val loadMs = android.os.SystemClock.elapsedRealtime() - startLoad
                val window = EnergyWindow()
                var tokens = 0
                var passes = 0
                val speeds = mutableListOf<Double>()
                val prompt = "List ten common fruits, each with its color and one short fact."
                measured(window) {
                    val begin = android.os.SystemClock.elapsedRealtime()
                    do {
                        checkConditions(sample())
                        textInference.call(InferenceProtocol.RESET)
                        var profile = ""
                        kotlinx.coroutines.withTimeout(30_000) {
                        textInference.call(InferenceProtocol.GENERATE, Bundle().apply {
                            putString("prompt", prompt)
                            putBoolean("thinking", false)
                            putInt("maxTokens", 64)
                        }) {
                            when (it.getString("kind")) {
                                "profile" -> profile = it.getString("text").orEmpty()
                                "memory" -> reportMemory(it)
                            }
                        }
                        }
                        val generated = Regex("Generated Tokens: ([0-9]+)").find(profile)?.groupValues?.get(1)?.toIntOrNull()
                        check(generated != null && generated > 0) { "No valid token count from SDK" }
                        tokens += generated
                        Regex("Decoding Speed: ([0-9.]+)").find(profile)?.groupValues?.get(1)?.toDoubleOrNull()?.let { speeds.add(it) }
                        passes++
                    } while (android.os.SystemClock.elapsedRealtime() - begin < 8000 && passes < 40)
                }
                results.append("Round ").append(round + 1).append(" | ").append(label).append(" requested | load ").append(loadMs).append(" ms\n")
                    .append("Requests: ").append(passes).append(" | generated tokens: ").append(tokens)
                    .append(" | mean SDK decode tok/s: ").append(if (speeds.isEmpty()) "unavailable" else String.format(Locale.US, "%.2f", speeds.average()))
                    .append("\n").append(window.report(tokens, currentScale)).append("\n").append(workerMemory).append("\n\n")
                rows.put(org.json.JSONObject().apply {
                    put("round", round + 1)
                    put("device", label)
                    put("load_ms", loadMs)
                    put("tokens", tokens)
                    put("seconds", window.seconds)
                    if (speeds.isNotEmpty()) put("decode", speeds.average())
                    Regex("Worker PSS ([0-9]+)").find(workerMemory)?.groupValues?.get(1)?.toLongOrNull()?.let { put("pss", it) }
                    put("memory_report", workerMemory)
                    put("energy_report", window.report(tokens, currentScale))
                })
                textInference.call(InferenceProtocol.UNLOAD)
                if (nativePending) {
                    check(prefs.edit().remove("pending_id").remove("pending").commit())
                    nativePending = false
                }
                textInference.close()
                kotlinx.coroutines.delay(5000)
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        results.append("Cancelled. Only completed windows are reported.")
    } catch (e: Exception) {
        results.append("Stopped: ").append(e.message ?: e.javaClass.simpleName)
    } finally {
        textInference.close()
    }
    val report = model.displayName + " | runtime " + model.runtime +
            " | context " + (if (native) "compiled" else "1024") +
            " | output cap 64 | requested devices only\\nLoad excluded from generation window.\\n\\n" + results
    val saved = runCatching {
        BenchmarkHistory(context).save(org.json.JSONObject().apply {
            put("timestamp", timestamp)
            put("model", model.id)
            put("runtime", model.runtime)
            put("quant", model.quant ?: "bundle-selected")
            put("context", if (native) "compiled" else "1024")
            put("sdk", "0.3.5")
            put("protocol", "1.5-repeated-64")
            put("soc", android.os.Build.SOC_MODEL)
            put("runs", rows)
            put("report", report)
        })
    }.isSuccess
    return report + if (saved) "\nSaved to local history." else "\nHistory save failed."
}
