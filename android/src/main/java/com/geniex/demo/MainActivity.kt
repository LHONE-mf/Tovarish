// ---------------------------------------------------------------------
// Copyright (c) 2026 Qualcomm Technologies, Inc. and/or its subsidiaries.
// SPDX-License-Identifier: BSD-3-Clause
// ---------------------------------------------------------------------
package com.geniex.demo

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.SimpleAdapter
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.RecyclerView
import com.geniex.demo.bean.ModelData
import com.geniex.demo.bean.getSupportPluginIds
import com.geniex.demo.bean.isNpuModel
import com.geniex.demo.databinding.ActivityMainBinding
import com.geniex.demo.databinding.DialogSelectPluginIdBinding
import com.geniex.demo.listeners.CustomDialogInterface
import com.geniex.demo.utils.ExecShell
import com.geniex.demo.utils.GgufVisionConfig
import com.geniex.demo.utils.GgufVisionReader
import com.geniex.demo.utils.ImgUtil
import com.geniex.demo.utils.inflate
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.ModelManagerWrapper
import com.geniex.sdk.VlmWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.ComputeUnitValue
import com.geniex.sdk.bean.HubSource
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.ModelPullInput
import com.geniex.sdk.bean.VlmChatMessage
import com.geniex.sdk.bean.VlmContent
import com.geniex.sdk.bean.VlmCreateInput
import com.gyf.immersionbar.ktx.immersionBar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.Locale

class MainActivity : FragmentActivity() {
    private val binding: ActivityMainBinding by inflate()
    private var downloadObserver: Job? = null
    private var ramObserver: Job? = null
    @Volatile private var requestedBackend = "No model loaded"
    private var peakPssKiB = 0L
    private var memorySample = 0
    private var processMemory = "Sampling process memory..."
    @Volatile private var workerMemory = ""
    private var benchmarkRunning = false
    private var energyBenchmarkJob: Job? = null

    private val changingDownload: Boolean get() = ModelDownloadService.state.value.stopping
    private var managingModels = false
    private val downloadingModelData: ModelData? get() = ModelDownloadService.selected
    private lateinit var llDownloading: LinearLayout
    private lateinit var tvDownloadProgress: TextView
    private lateinit var pbDownloading: ProgressBar
    private lateinit var spModelList: Spinner
    private lateinit var btnDownload: Button
    private lateinit var btnLoadModel: Button
    private lateinit var btnUnloadModel: Button
    private lateinit var btnStop: Button
    private lateinit var etInput: EditText
    private lateinit var btnSend: Button
    private lateinit var btnClearHistory: Button
    private lateinit var btnAddImage: Button

    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: ChatAdapter

    private lateinit var scrollImages: HorizontalScrollView
    private lateinit var topScrollContainer: LinearLayout
    private lateinit var llLoading: LinearLayout
    private lateinit var vTip: View

    private val textInference by lazy {
        TextInferenceClient(this) {
            if (!isDestroyed && !isFinishing) {
                resetLoadState()
                isGenerating = false
                removeLoadingIndicator()
                vTip.visibility = View.GONE
                llLoading.visibility = View.GONE
                btnUnloadModel.visibility = View.GONE
                btnStop.visibility = View.GONE
                btnAddImage.visibility = View.INVISIBLE
                requestedBackend = "Inference worker disconnected"
                messages.add(Message("Inference worker stopped. No automatic restart.", MessageType.PROFILE))
                reloadRecycleView()
                refreshSendButtonState()
            }
        }
    }
    private lateinit var vlmWrapper: VlmWrapper
    private val modelScope = CoroutineScope(Dispatchers.IO)

    private val chatList = arrayListOf<ChatMessage>()
    private val vlmChatList = arrayListOf<VlmChatMessage>()
    private lateinit var modelList: List<ModelData>
    private var selectModelId = ""

    private var isLoadLlmModel = false
    private var isLoadVlmModel = false

    /**
     * Vision geometry of the currently loaded VLM, read from its mmproj GGUF.
     * Null for LLM-only models, and when the mmproj declares nothing usable —
     * image preprocessing then falls back to [FALLBACK_VLM_IMAGE_SIZE].
     */
    private var vlmVisionConfig: GgufVisionConfig? = null

    private var enableThinking = false
    private var isGenerating = false

    private val savedImageFiles = mutableListOf<File>()
    private val messages = arrayListOf<Message>()
    private var loadingMessageIndex: Int = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        immersionBar {
            statusBarColorInt(Color.BLACK)
            statusBarDarkFont(false)
        }
        initData()
        initView()
        setListeners()
        observeDownloads()
        binding.btnBenchmarkHistory.setOnClickListener { showBenchmarkHistory() }
        binding.btnBenchmark.setOnClickListener {
        if (benchmarkRunning) energyBenchmarkJob?.cancel() else offerBenchmark()
    }
        val interrupted = getSharedPreferences("native_load", MODE_PRIVATE).getString("pending", null)
        if (interrupted != null) {
            val report = buildString {
                append(interrupted)
                append("\n\nAndroid process exit history:")
                val manager = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                try {
                    manager.getHistoricalProcessExitReasons(packageName, 0, 5).forEach { exit ->
                        val reason = when (exit.reason) {
                            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                            android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                            android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH"
                            android.app.ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                            android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
                            else -> "reason=" + exit.reason
                        }
                        append("\n" + java.util.Date(exit.timestamp) + " | " + reason + " | status=" + exit.status + " | PSS=" + exit.pss + " KiB | RSS=" + exit.rss + " KiB")
                        append("\n" + (exit.description ?: "No description").take(400))
                    }
                } catch (e: Exception) {
                    append("\nExit history unavailable: " + e.javaClass.simpleName)
                }
            }
            AlertDialog.Builder(this)
                .setTitle("Previous native load interrupted")
                .setMessage(report + "\n\nNPU loading blocked pending diagnosis. CPU/GPU models remain available.")
                .setNeutralButton("Copy diagnostics") { _, _ ->
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Tovarish NPU diagnostics", report))
                }
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun showBenchmarkHistory() {
        if (benchmarkRunning) return
        val history = BenchmarkHistory(this)
        val records = history.records()
        if (records.isEmpty()) {
            Toast.makeText(this, "No saved benchmarks yet.", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = listOf("Compare latest configurations") + records.map {
            it.optString("model") + " | " + java.util.Date(it.optLong("timestamp"))
        }
        AlertDialog.Builder(this).setTitle("Benchmark history").setItems(labels.toTypedArray()) { _, index ->
            val report = if (index == 0) history.comparison(records) else records[index-1].optString("report")
            AlertDialog.Builder(this).setTitle(labels[index]).setMessage(report)
                .setNeutralButton("Copy") { _, _ ->
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Benchmark", report))
                }.setPositiveButton("Close", null).show()
        }.show()
    }

    private fun offerBenchmark() {
        if (benchmarkRunning || managingModels || hasLoadedModel() || isGenerating ||
            ModelDownloadService.state.value.busy || llLoading.visibility == View.VISIBLE) {
            Toast.makeText(this, "Unload the model and finish downloads first.", Toast.LENGTH_SHORT).show()
            return
        }
        val model = modelList.firstOrNull { it.id == selectModelId }
        if (model == null || model.type !in setOf("chat", "llm") || model.runtime !in setOf("llama_cpp", "qairt")) {
            Toast.makeText(this, "Select a supported text model. Vision models are not benchmarked yet.", Toast.LENGTH_LONG).show()
            return
        }
        val options = if (model.runtime == "qairt") listOf("NPU") else listOf("CPU", "GPU", "NPU")
        val checked = BooleanArray(options.size) { true }
        val energy = android.widget.CheckBox(this).apply {
            text = "Attempt optional 60-second battery calibration"
            isChecked = false
            setPadding(24, 8, 24, 8)
        }
        AlertDialog.Builder(this)
            .setTitle("Benchmark " + model.displayName)
            .setMultiChoiceItems(options.toTypedArray(), checked) { _, index, value -> checked[index] = value }
            .setView(energy)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Run") { _, _ ->
                val selected = options.filterIndexed { index, _ -> checked[index] }
                if (selected.isNotEmpty()) runBackendBenchmark(model, selected, energy.isChecked)
            }.show()
    }

    private fun runBackendBenchmark(model: ModelData, selected: List<String>, energyEnabled: Boolean) {
        if (benchmarkRunning || managingModels || hasLoadedModel() || isGenerating ||
            ModelDownloadService.state.value.busy || llLoading.visibility == View.VISIBLE) return
        benchmarkRunning = true
        spModelList.isEnabled = false
        binding.btnBenchmark.text = "Cancel benchmark"
        val results = StringBuilder()
        energyBenchmarkJob = modelScope.launch(Dispatchers.Main) {
            val probe = BatteryEnergyProbe(this@MainActivity)
            val manager = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val choices = listOf("CPU" to ComputeUnitValue.CPU.value, "GPU" to ComputeUnitValue.GPU.value, "NPU" to ComputeUnitValue.NPU.value).filter { it.first in selected }
            val native = model.runtime == "qairt"
            val rows = org.json.JSONArray()
            val timestamp = System.currentTimeMillis()
            val prefs = getSharedPreferences("native_load", MODE_PRIVATE)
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
                check(kotlinx.coroutines.withContext(Dispatchers.IO) { isModelDownloaded(model) }) { "Download the model first." }
                var currentScale: Double? = null
                if (energyEnabled) {
                    val baseline = EnergyWindow()
                    requestedBackend = "Energy benchmark: idle baseline"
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
                        requestedBackend = "Energy benchmark " + (round + 1) + "/3: " + label + " requested"
                        binding.btnBenchmark.text = "Cancel " + label + " " + (round + 1) + "/3"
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
                                }) { if (it.getString("kind") == "memory") workerMemory = it.getString("text").orEmpty() }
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
                                        "memory" -> workerMemory = it.getString("text").orEmpty()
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
                benchmarkRunning = false
                energyBenchmarkJob = null
                binding.btnBenchmark.text = "Benchmark selected model"
                spModelList.isEnabled = true
                resetLoadState()
                val report = model.displayName + " | runtime " + model.runtime +
                        " | context " + (if (native) "compiled" else "1024") +
                        " | output cap 64 | requested devices only\\nLoad excluded from generation window.\\n\\n" + results
                    val saved = runCatching {
                        BenchmarkHistory(this@MainActivity).save(org.json.JSONObject().apply {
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
                    if (!isFinishing && !isDestroyed && hasWindowFocus()) {
                        val displayReport = report + if (saved) "\\nSaved to local history." else "\\nHistory save failed."

                    AlertDialog.Builder(this@MainActivity).setTitle("Energy benchmark results").setMessage(displayReport)
                        .setNeutralButton("Copy") { _, _ ->
                            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Tovarish benchmark", displayReport))
                        }.setPositiveButton("Close", null).show()
                }
            }
        }
    }

    private fun resetLoadState() {
        requestedBackend = "No model loaded"
        workerMemory = ""
        isLoadLlmModel = false
        isLoadVlmModel = false
        // Stale geometry would size preprocessing for the previous model.
        vlmVisionConfig = null
    }

    private fun initView() {
        adapter = ChatAdapter(messages)
        binding.rvChat.adapter = adapter

        llDownloading = findViewById(R.id.ll_downloading)
        tvDownloadProgress = findViewById(R.id.tv_download_progress)
        pbDownloading = findViewById(R.id.pb_downloading)
        spModelList = findViewById(R.id.sp_model_list)
        spModelList.adapter =
            object : SimpleAdapter(
                this,
                modelList.map {
                    val map = mutableMapOf<String, String>()
                    map["displayName"] = it.displayName
                    map
                },
                R.layout.item_model,
                arrayOf("displayName"),
                intArrayOf(R.id.tv_model_id),
            ) {
            }
        spModelList.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long,
                ) {
                    selectModelId = modelList[position].id

                    messages.clear()
                    adapter.notifyDataSetChanged()
                    binding.rvChat.scrollTo(0, 0)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {
                    selectModelId = ""
                }
            }
        btnDownload = findViewById(R.id.btn_download)
        btnLoadModel = findViewById(R.id.btn_load_model)
        btnUnloadModel = findViewById(R.id.btn_unload_model)
        btnStop = findViewById(R.id.btn_stop)
        etInput = findViewById(R.id.et_input)
        btnAddImage = findViewById(R.id.btn_add_image)

        btnSend = findViewById(R.id.btn_send)
        btnSend.isEnabled = false
        etInput.doAfterTextChanged { refreshSendButtonState() }
        btnClearHistory = findViewById(R.id.btn_clear_history)
        scrollImages = findViewById(R.id.scroll_images)
        topScrollContainer = findViewById(R.id.ll_images_container)
        llLoading = findViewById(R.id.ll_loading)
        vTip = findViewById<View>(R.id.v_tip)

        findViewById<Button>(R.id.btn_test).setOnClickListener {
            Thread {
                val exeFile = File(filesDir, "geniex_test_llm")
                val chmodProcess = Runtime.getRuntime().exec("chmod 755 " + exeFile.absolutePath)
                chmodProcess.waitFor()
                Log.d(TAG, "exeFile exe? ${exeFile.canExecute()}")
                Log.d(TAG, "Exe Thread:${Thread.currentThread().name}")
                ExecShell()
                    .executeCommand(
                        arrayOf(
                            "cat",
                            "/sys/devices/soc0/sku",
                        ),
                    ).forEach {
                        Log.d(TAG, "cmd:$it")
                    }
            }.start()
        }

        findViewById<View>(R.id.v_tip).setOnClickListener {
            Toast.makeText(this, "please unload model first", Toast.LENGTH_SHORT).show()
        }
    }

    private fun parseModelList() {
        try {
            val baseJson = assets.open("model_list.json").bufferedReader().use { it.readText() }
            val json = Json { ignoreUnknownKeys = true }
            val chipset = android.os.Build.SOC_MODEL.trim().uppercase(Locale.US)
    val supportedChipsets = setOf("SM8750", "SM8850")
    val verifiedNpuModels = setOf("Qwen3-4B", "Qwen3-4B-Instruct-2507")
    modelList = json.decodeFromString<List<ModelData>>(baseJson).mapNotNull { model ->
        when {
            model.runtime != "qairt" -> model
            chipset !in supportedChipsets -> null
            model.id !in verifiedNpuModels -> null
            else -> model.copy(chipset = chipset, modelName = "tovarish-" + chipset.lowercase(Locale.US) + "/" + model.id, displayName = model.displayName + " · " + chipset)
        }
    }
    Log.i(TAG, "SoC="+chipset+" model="+android.os.Build.MODEL+" NPU catalog="+modelList.count { it.runtime == "qairt" })
        } catch (e: Exception) {
            Log.e(TAG, "parseModelList: $e")
        }
    }

    /**
     * Step 0. Parse the model list and initialise the SDK. Model presence
     * is queried from the Rust model manager, not tracked client-side.
     */
    private fun initData() {
        parseModelList()
        initGenieXSdk()
    }

    /**
     * Step 1. initGenieXSdk environment
     */
    private fun initGenieXSdk() {
        GenieXSdk.getInstance().init(
            this,
            object : GenieXSdk.InitCallback {
                override fun onSuccess() {
                }

                override fun onFailure(reason: String) {
                    Log.e(TAG, "GenieXSdk init failed: $reason")
                }
            },
        )
    }

    private fun onLoadModelSuccess(tip: String) {
        runOnUiThread {
            Toast
                .makeText(
                    this@MainActivity,
                    tip,
                    Toast.LENGTH_SHORT,
                ).show()
            // change UI
            btnAddImage.visibility = View.INVISIBLE
            if (isLoadVlmModel) {
                btnAddImage.visibility = View.VISIBLE
            }
            btnUnloadModel.visibility = View.VISIBLE
            llLoading.visibility = View.INVISIBLE
            btnStop.visibility = View.VISIBLE
            refreshSendButtonState()
        }
    }

    private fun onLoadModelFailed(tip: String) {
        requestedBackend = "Load failed"
        runOnUiThread {
            vTip.visibility = View.GONE
            Toast.makeText(this@MainActivity, tip, Toast.LENGTH_SHORT).show()
            // change UI
            btnAddImage.visibility = View.INVISIBLE
            btnUnloadModel.visibility = View.GONE
            llLoading.visibility = View.INVISIBLE
        }
    }

    private fun hasLoadedModel(): Boolean = isLoadLlmModel || isLoadVlmModel

    /**
     * Send is enabled only when (a) a model is loaded, (b) no inference
     * is in flight, and (c) there is something to send — text or an
     * attached image (VLM only).
     */
    private fun refreshSendButtonState() {
        runOnUiThread {
            val hasText = etInput.text?.isNotBlank() == true
            val hasAttachment = savedImageFiles.isNotEmpty()
            btnSend.isEnabled = hasLoadedModel() && !isGenerating && (hasText || hasAttachment)
        }
    }

    /**
     * Checks the Rust model manager's cache for [modelData]. Uses
     * `getPaths`, which canonicalises the name (so `ai-hub-models/<repo>`
     * and `qualcomm/<repo>` map to the same on-disk entry) and returns
     * null while the pull is still in `.inflight/`.
     */
    private suspend fun isModelDownloaded(modelData: ModelData): Boolean = ModelManagerWrapper.getPaths(modelData.modelName) != null

    private fun loadModel(
        selectModelData: ModelData,
        modelDataPluginId: String,
        nGpuLayers: Int,
        deviceId: String? = null,
        contextTokens: Int = 1024,
    ) {
        modelScope.launch {
            resetLoadState()
            val paths = ModelManagerWrapper.getPaths(selectModelData.modelName)
            if (paths == null) {
                onLoadModelFailed("model paths unavailable — pull it first")
                return@launch
            }
            // Manifest-written runtime_id wins when present; fall back to
            // the user's UI selection for GGUF models that skip the manifest.
            val pluginId = paths.runtime_id.ifEmpty { modelDataPluginId }
            val isNativeNpu = pluginId == "qairt" || selectModelData.runtime == "qairt"
            val loadPrefs = getSharedPreferences("native_load", MODE_PRIVATE)
            if (isNativeNpu) {
                val chip = android.os.Build.SOC_MODEL.trim().uppercase(Locale.US)
                if (chip != selectModelData.chipset || chip !in setOf("SM8750", "SM8850")) {
                    onLoadModelFailed("NPU chipset mismatch: "+chip)
                    return@launch
                }
                if (loadPrefs.getString("pending_id", null) != null) {
                    onLoadModelFailed("A previous native NPU load was interrupted. NPU loading blocked pending diagnosis.")
                    return@launch
                }
                val manager = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                val memory = android.app.ActivityManager.MemoryInfo()
                manager.getMemoryInfo(memory)
                val details = selectModelData.displayName + " | SoC=" + chip + " | Android=" + android.os.Build.VERSION.SDK_INT + " | runtime=" + pluginId + " | available RAM=" + (memory.availMem / 1048576) + " MiB | total RAM=" + (memory.totalMem / 1048576) + " MiB"
                Log.i(TAG, "Native load preflight: "+details)
                val modelFile = File(paths.model_path)
                val modelFolder = if (modelFile.isDirectory) modelFile else modelFile.parentFile
                val weights = modelFolder?.listFiles()?.filter { it.isFile && it.name.endsWith(".bin", true) }?.sumOf { it.length() } ?: 0L
                val minimum = maxOf(5L * 1073741824L, weights + 1610612736L, memory.threshold + 1073741824L)
                if (memory.availMem < minimum) {
                    onLoadModelFailed(String.format(Locale.US, "NPU load blocked: %.2f GiB available; provisional minimum %.2f GiB. Actual runtime requirement is not yet verified.", memory.availMem / 1073741824.0, minimum / 1073741824.0))
                    return@launch
                }
                if (memory.lowMemory) {
                    onLoadModelFailed("Android reports low memory; native load not started.")
                    return@launch
                }
                if (!loadPrefs.edit().putString("pending_id", selectModelData.id).putString("pending", details + " | start=" + java.util.Date()).commit()) {
                    onLoadModelFailed("Cannot save native load diagnostic.")
                    return@launch
                }
            }
            val resolvedDeviceId = deviceId
            val requested = when (resolvedDeviceId) {
                ComputeUnitValue.CPU.value -> "CPU"
                ComputeUnitValue.GPU.value -> "GPU"
                ComputeUnitValue.NPU.value -> "NPU"
                else -> if (pluginId == "qairt") "NPU" else "default"
            }
            requestedBackend = "Requested: " + requested + " | runtime: " + pluginId + " | actual placement unverified"
            when (selectModelData.type) {
                "chat", "llm" -> {
                    // QAIRT rejects non-zero n_ctx / n_gpu_layers (both fixed at compile
                    // time in the AI Hub bundle) — and the Kotlin ModelConfig defaults
                    // are non-zero, so zero them explicitly for the qairt path.
                    try {
                    val request = Bundle().apply {
                        putString("model", selectModelData.modelName)
                        putString("runtime", pluginId)
                        putString("device", resolvedDeviceId ?: ComputeUnitValue.NPU.value)
                        putInt("context", contextTokens)
                        putInt("layers", nGpuLayers)
                        putBoolean("thinking", enableThinking)
                    }
                    textInference.call(InferenceProtocol.LOAD, request) { result ->
                        if (result.getString("kind") == "loaded") {
                            requestedBackend += " | " + result.getString("text").orEmpty()
                        } else if (result.getString("kind") == "memory") { workerMemory = result.getString("text").orEmpty() }
                    }
                    if (isNativeNpu) loadPrefs.edit().remove("pending_id").remove("pending").commit()
                    isLoadLlmModel = true
                    onLoadModelSuccess("Text model loaded in inference worker")
                } catch (e: Exception) {
                    kotlinx.coroutines.withContext(Dispatchers.Main) { textInference.close() }
                    onLoadModelFailed(e.message ?: "Inference worker load failed")
                }
            }

                "multimodal", "vlm" -> {
                    val isNpuVlm = pluginId == "qairt"
                    // Size image preprocessing from the tower this model actually
                    // ships, not from a constant: Qwen3.5-VL is 768/16 (576
                    // tokens) but Qwen2.5-VL is 560/14 (1600), so one hardcoded
                    // number mis-sizes every other model in the catalog.
                    vlmVisionConfig =
                        paths.mmproj_path?.takeIf { it.isNotEmpty() }?.let { GgufVisionReader.read(File(it)) }
                    vlmVisionConfig?.let {
                        Log.d(
                            TAG,
                            "vision tower: ${it.imageSize}px, patch ${it.patchSize}, " +
                                "merge ${it.spatialMergeSize} -> ${it.tokenCount} image tokens",
                        )
                    } ?: Log.w(TAG, "no vision config from mmproj; preprocessing at $FALLBACK_VLM_IMAGE_SIZE")
                    val config =
                        if (isNpuVlm) {
                            // QAIRT rejects non-zero n_ctx / n_gpu_layers for VLM too.
                            ModelConfig(nCtx = 0, nGpuLayers = 0, nThreads = 8, enable_thinking = enableThinking)
                        } else {
                            ModelConfig(
                                // One image costs tokenCount tokens (576 on
                                // Qwen3.5-VL, 1600 on Qwen2.5-VL). nCtx = 1024
                                // left too little room for the prompt plus a
                                // reply, and a second image turn died inside
                                // mtmd_tokenize with "failed to initialize
                                // batch". Leave room for an image, its answer and
                                // a follow-up turn.
                                nCtx = vlmContextSize(vlmVisionConfig),
                                nThreads = 4,
                                nBatch = 1,
                                nUBatch = 1,
                                nGpuLayers = nGpuLayers,
                                enable_thinking = enableThinking,
                            )
                        }
                    VlmWrapper
                        .builder()
                        .vlmCreateInput(
                            VlmCreateInput(
                                model_name = paths.model_name,
                                model_path = paths.model_path,
                                mmproj_path = paths.mmproj_path,
                                config = config,
                                runtime_id = pluginId,
                                compute_unit = resolvedDeviceId ?: "HTP0",
                            ),
                        ).build()
                        .onSuccess {
                            if (isNativeNpu) loadPrefs.edit().remove("pending_id").remove("pending").commit()
                            isLoadVlmModel = true
                            vlmWrapper = it
                            onLoadModelSuccess("vlm model loaded")
                        }.onFailure { error ->
                            if (isNativeNpu) loadPrefs.edit().remove("pending_id").remove("pending").commit()
                            onLoadModelFailed(error.message.toString())
                        }
                }

                else -> {
                    onLoadModelFailed("model type error")
                }
            }
        }
    }

    private fun downloadModel(selectModelData: ModelData) {
        if (managingModels || hasLoadedModel() || isGenerating || llLoading.visibility == View.VISIBLE) return
        if (ModelDownloadService.state.value.busy) return
        ModelDownloadService.begin(this, selectModelData)
    }

    private fun finishDownload(retry: Boolean) {
        if (ModelDownloadService.state.value.busy) {
            ModelDownloadService.pause(this)
        } else if (retry) {
            downloadingModelData?.let { downloadModel(it) }
        }
    }

    private fun observeDownloads() {
        downloadObserver = modelScope.launch(Dispatchers.Main) {
            var previousBusy = false
            var warned = false
            ModelDownloadService.state.collect { state ->
                if (isFinishing || isDestroyed) return@collect
                llDownloading.visibility = if (state.busy && !state.timedOut || state.error) View.VISIBLE else View.GONE
                tvDownloadProgress.text = state.name + "\n" + state.text
                pbDownloading.isIndeterminate = state.percent == null
                state.percent?.let { pbDownloading.progress = it }
                binding.btnCancelDownload.isEnabled = state.busy && !state.stopping
                binding.btnRetryDownload.isEnabled = !state.stopping
                if (state.timedOut && !warned) {
                    warned = true
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Download stop pending")
                        .setMessage("The native downloader has not stopped. You can reopen Android app settings and force stop Tovarish if needed.")
                        .setNegativeButton("Close", null)
                        .setPositiveButton("App settings") { _, _ ->
                            startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:"+packageName)))
                        }.show()
                }
                if (!state.busy) {
                    warned = false
                    if (previousBusy && state.text.isNotBlank())
                        Toast.makeText(this@MainActivity, state.text, Toast.LENGTH_LONG).show()
                }
                previousBusy = state.busy
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ramObserver?.cancel()
        ramObserver = modelScope.launch(Dispatchers.Main) {
            val manager = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            while (true) {
                val memory = android.app.ActivityManager.MemoryInfo()
                manager.getMemoryInfo(memory)
                val available = memory.availMem / 1073741824.0
                val total = memory.totalMem / 1073741824.0
                val selected = modelList.firstOrNull { it.id == selectModelId }
                val npu = selected?.runtime == "qairt"
                val suffix = if (npu) " | NPU preflight floor: 5 GiB (provisional)" else ""
                binding.tvRamStatus.text = String.format(Locale.US, "RAM: %.2f / %.2f GiB available", available, total) + suffix
                binding.tvRamStatus.setTextColor(android.graphics.Color.parseColor(
                    if (memory.lowMemory || (npu && available < 5.0)) "#FFB86C" else "#F2F2F3"))
                                          if (memorySample++ % 2 == 0) {
                        processMemory = kotlinx.coroutines.withContext(Dispatchers.IO) {
                            val info = android.os.Debug.MemoryInfo()
                            android.os.Debug.getMemoryInfo(info)
                            val pss = info.totalPss.toLong()
                            val values = runCatching {
                                File("/proc/self/status").readLines().mapNotNull { line ->
                                    val key = line.substringBefore(':')
                                    if (key == "VmRSS" || key == "VmHWM")
                                        key to line.substringAfter(':').trim().substringBefore(' ').toLongOrNull()
                                    else null
                                }.toMap()
                            }.getOrDefault(emptyMap())
                            peakPssKiB = maxOf(peakPssKiB, pss)
                            fun mib(value: Long?): String = value?.let { String.format(Locale.US, "%.0f", it / 1024.0) } ?: "?"
                            "Process PSS " + mib(pss) + " MiB (sampled peak " + mib(peakPssKiB) + ") | RSS " + mib(values["VmRSS"]) + " MiB (peak " + mib(values["VmHWM"]) + ")"
                        }
                    }
                    binding.tvEngineStatus.text = requestedBackend + "\nUI " + processMemory + if (workerMemory.isNotEmpty()) "\n" + workerMemory else ""
                    kotlinx.coroutines.delay(2000)
            }
        }
    }

    override fun onStop() {
        energyBenchmarkJob?.cancel()
        ramObserver?.cancel()
        ramObserver = null
        super.onStop()
    }

    override fun onDestroy() {
        textInference.close()
        downloadObserver?.cancel()
        super.onDestroy()
    }

    private fun showModelInventory() {
        if (benchmarkRunning) return
        if (managingModels || changingDownload || ModelDownloadService.state.value.busy || hasLoadedModel() || isGenerating || llLoading.visibility == View.VISIBLE) {
  Toast.makeText(this, "Pause downloads and unload the model first.", Toast.LENGTH_SHORT).show()
  return
        }
        managingModels = true
        val button = binding.btnManageModels
        button.isEnabled = false
        modelScope.launch(Dispatchers.Main) {
  try {
      val installed = kotlinx.coroutines.withContext(Dispatchers.IO) {
          modelList.filter { ModelManagerWrapper.getPaths(it.modelName) != null }
              .distinctBy { it.modelName }
      }
      val free = android.os.StatFs(filesDir.absolutePath).availableBytes / 1e9
      val title = String.format(Locale.US, "Installed models · %.1f GB free", free)
      if (isFinishing || isDestroyed) {
          managingModels = false
          button.isEnabled = true
          return@launch
      }
      val dialog = AlertDialog.Builder(this@MainActivity).setTitle(title)
      if (installed.isEmpty()) {
          dialog.setMessage("No complete catalog models downloaded.")
      } else {
          dialog.setItems(installed.map { it.displayName }.toTypedArray()) { _, index ->
              val selected = installed[index]
              AlertDialog.Builder(this@MainActivity)
                  .setTitle("Remove model?")
                  .setMessage(selected.displayName + "\nOnly this downloaded model will be removed. You can download it again.")
                  .setNegativeButton("Keep", null)
                  .setPositiveButton("Remove") { _, _ ->
                      if (managingModels || changingDownload || ModelDownloadService.state.value.busy || hasLoadedModel() || isGenerating || llLoading.visibility == View.VISIBLE) {
                          Toast.makeText(this@MainActivity, "Model is busy.", Toast.LENGTH_SHORT).show()
                          return@setPositiveButton
                      }
                      managingModels = true
                      button.isEnabled = false
                      modelScope.launch(Dispatchers.Main) {
                          try {
                              val rc = ModelManagerWrapper.remove(selected.modelName)
                              Toast.makeText(this@MainActivity, if (rc == 0) "Model removed" else "Remove failed: " + rc, Toast.LENGTH_LONG).show()
                          } catch (e: Exception) {
                              Toast.makeText(this@MainActivity, "Remove failed: " + e.javaClass.simpleName, Toast.LENGTH_LONG).show()
                          } finally {
                              managingModels = false
                              button.isEnabled = true
                          }
                      }
                  }
                  .show()
          }
      }
      dialog.setNegativeButton("Close", null).setOnDismissListener {
          managingModels = false
          button.isEnabled = true
      }.show()
  } catch (e: Exception) {
      managingModels = false
      button.isEnabled = true
      Toast.makeText(this@MainActivity, "Model list unavailable", Toast.LENGTH_LONG).show()
  }
        }
    }

    private fun setListeners() {
        btnAddImage.setOnClickListener {
            openGallery()
        }

        btnClearHistory.setOnClickListener {
            clearHistory()
        }
        /*
         * Step 3. download model. Cancelling the coroutine triggers the
         * flow's awaitClose which flips the Rust progress callback to
         * return false — partial files stay on disk for a resumed pull.
         * Use the Retry button to kick off a fresh pull that resumes.
         */
        binding.btnCancelDownload.setOnClickListener { finishDownload(false) }
        binding.btnRetryDownload.setOnClickListener { finishDownload(true) }
        binding.btnManageModels.setOnClickListener { showModelInventory() }
        btnDownload.setOnClickListener {
            if (benchmarkRunning) return@setOnClickListener
            if (changingDownload) {
                Toast.makeText(this@MainActivity, "Previous download is still stopping. Open Android app settings if stuck.", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (changingDownload || ModelDownloadService.state.value.busy) {
                if (downloadingModelData?.id == selectModelId) {
                    binding.llDownloading.visibility = View.VISIBLE
                } else {
                    Toast
                        .makeText(
                            this@MainActivity,
                            "${downloadingModelData?.displayName} is currently downloading.",
                            Toast.LENGTH_SHORT,
                        ).show()
                }
                return@setOnClickListener
            }
            val selectModelData = modelList.first { it.id == selectModelId }
            downloadModel(selectModelData)
        }
        /*
         * Step 4. load model
         */
        btnLoadModel.setOnClickListener {
            if (benchmarkRunning) return@setOnClickListener
  if (managingModels || changingDownload || ModelDownloadService.state.value.busy) {
      Toast.makeText(this@MainActivity, "Finish or pause the current download first.", Toast.LENGTH_SHORT).show()
      return@setOnClickListener
  }
            val selectModelData = modelList.first { it.id == selectModelId }
            Log.d(TAG, "current select model data:$selectModelData")
            if (hasLoadedModel()) {
                Toast.makeText(this@MainActivity, "please unload first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            // Availability is checked against the manager's cache — a pull
            // that was cancelled mid-flight is not listed until it completes.
            modelScope.launch {
                if (!isModelDownloaded(selectModelData)) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Model not downloaded — tap Download first.", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                runOnUiThread { startLoadModel(selectModelData) }
            }
        }

        /*
         * Step 5. send message
         */
        btnSend.setOnClickListener {
            if (!hasLoadedModel()) {
                Toast
                    .makeText(this@MainActivity, "please load model first", Toast.LENGTH_SHORT)
                    .show()
                return@setOnClickListener
            }
            // Guard against re-entry: a second click while a previous
            // generate() is still running would race on the native handle
            // and crash the app.
            if (isGenerating) return@setOnClickListener
            isGenerating = true
            refreshSendButtonState()

            if (savedImageFiles.isNotEmpty()) {
                messages.add(Message("", MessageType.IMAGES, savedImageFiles.map { it }))
                reloadRecycleView()
            }

            val inputString = etInput.text.trim().toString()
            etInput.setText("")
            etInput.clearFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(etInput.windowToken, 0)

            if (inputString.isNotEmpty()) {
                messages.add(Message(inputString, MessageType.USER))
                reloadRecycleView()
            }

            showLoadingIndicator()

            val supportFunctionCall = false
            var tools: String? = null
            if (supportFunctionCall) {
                // if this model support 'function call'
                tools =
                    "[{\"type\":\"function\",\"function\":{\"name\": \"campaign_investigation\",\"description\": \"Check campaign limits and determine appropriate action. If customer has reached limit, return a message (hardcoded or generated by model). If limit not reached, contact support.\",\"parameters\": {\"type\": \"object\", \"properties\":{\"campaign_name\":{\"type\": \"string\",\"description\": \"The name of the campaign to investigate\"}}, \"required\":[\"campaign_name\"]}}}]"
            }

            if (!hasLoadedModel()) {
                Toast.makeText(this@MainActivity, "model not loaded", Toast.LENGTH_SHORT).show()
                isGenerating = false
                refreshSendButtonState()
                return@setOnClickListener
            }

            modelScope.launch(if (isLoadLlmModel) Dispatchers.Main.immediate else Dispatchers.IO) {
                try {
                    val sb = StringBuilder()
                    if (isLoadVlmModel) {
                        val selectModelData = modelList.first { it.id == selectModelId }
                        val isNpu = ModelManagerWrapper.getPaths(selectModelData.modelName)?.runtime_id == "qairt"
                        Log.d(TAG, "isNpu: $isNpu")
                        val contents =
                            savedImageFiles
                                .map {
                                    VlmContent("image", it.absolutePath)
                                }.toMutableList()
                        contents.add(VlmContent("text", inputString))
                        clearImages()
                        val sendMsg = VlmChatMessage(role = "user", contents = contents)
                        vlmChatList.add(sendMsg)

                        Log.d(TAG, "before apply chat template:$vlmChatList")
                        vlmWrapper
                            .applyChatTemplate(vlmChatList.toTypedArray(), tools, enableThinking)
                            .onSuccess { result ->
                                Log.d(TAG, "vlm chat template:${result.formattedText}")
                                val baseConfig =
                                    GenerationConfigSample().toGenerationConfig()
                                // Only inject the current turn's media: SDK tokenizes
                                // incrementally, so re-passing history bitmaps breaks
                                // mtmd_tokenize (markers/bitmaps mismatch).
                                val configWithMedia =
                                    vlmWrapper.injectMediaPathsToConfig(
                                        arrayOf(sendMsg),
                                        baseConfig,
                                    )

                                Log.d(TAG, "Config has ${configWithMedia.imageCount} images")

                                vlmWrapper
                                    .generateStreamFlow(
                                        result.formattedText,
                                        configWithMedia,
                                    ).collect { handleResult(sb, it) }
                            }.onFailure {
                                runOnUiThread {
                                    Toast
                                        .makeText(
                                            this@MainActivity,
                                            it.message,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                }
                            }
                    } else {
                        try {
                        textInference.call(InferenceProtocol.GENERATE, Bundle().apply {
                            putString("prompt", inputString)
                            putBoolean("thinking", enableThinking)
                        }) { result ->
                            when (result.getString("kind")) {
                                "token" -> {
                                    removeLoadingIndicator()
                                    sb.append(result.getString("text").orEmpty())
                                    val msg = Message(sb.toString(), MessageType.ASSISTANT)
                                    if (messages.lastOrNull()?.type == MessageType.ASSISTANT)
                                        messages[messages.lastIndex] = msg
                                    else messages.add(msg)
                                    adapter.notifyDataSetChanged()
                                }
                                "memory" -> workerMemory = result.getString("text").orEmpty()
                                          "profile" -> {
                                    messages.add(Message(result.getString("text").orEmpty(), MessageType.PROFILE))
                                    reloadRecycleView()
                                }
                            }
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            removeLoadingIndicator()
                            messages.add(Message("Inference: " + (e.message ?: "failed"), MessageType.PROFILE))
                            reloadRecycleView()
                        }
                    }
                    }

                    clearImages()
                } finally {
                    removeLoadingIndicator()
                    isGenerating = false
                    refreshSendButtonState()
                }
            }
        }

        /*
         * Step 6. others
         */
        btnUnloadModel.setOnClickListener {
            if (isGenerating) {
                Toast.makeText(this, "Stop generation before unloading.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!hasLoadedModel()) {
                Toast.makeText(this@MainActivity, "model not loaded", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // Unload model and cleanup
            val handleUnloadResult = fun(result: Int) {
                resetLoadState()
                chatList.clear()
                vlmChatList.clear()
                runOnUiThread {
                    vTip.visibility = View.GONE
                    btnUnloadModel.visibility = View.GONE
                    btnStop.visibility = View.GONE
                    btnAddImage.visibility = View.INVISIBLE
                    messages.clear()
                    clearImages()
                    reloadRecycleView()
                    Toast
                        .makeText(
                            this@MainActivity,
                            if (result == 0) {
                                "unload success"
                            } else {
                                "unload failed and error code: $result"
                            },
                            Toast.LENGTH_SHORT,
                        ).show()
                    refreshSendButtonState()
                }
            }
            modelScope.launch {
                if (isLoadVlmModel) {
                    vlmWrapper.stopStream()
                    vlmWrapper.destroy()
                    vlmChatList.clear()
                    handleUnloadResult(0)
                } else if (isLoadLlmModel) {
                                        try {
                        textInference.call(InferenceProtocol.UNLOAD)
                        handleUnloadResult(0)
                    } catch (e: Exception) {
                        kotlinx.coroutines.withContext(Dispatchers.Main) { textInference.close() }
                        handleUnloadResult(-1)
                    }
                } else {
                    handleUnloadResult(0)
                }
            }
        }
        btnStop.setOnClickListener {
            if (!hasLoadedModel()) {
                Toast
                    .makeText(
                        this@MainActivity,
                        "model not loaded",
                        Toast.LENGTH_SHORT,
                    ).show()
                return@setOnClickListener
            }
            // Send text STOP in the same main-thread order as GENERATE.
            modelScope.launch(if (isLoadLlmModel) Dispatchers.Main.immediate else Dispatchers.IO) {
                if (isLoadVlmModel) {
                    vlmWrapper.stopStream()
                } else if (isLoadLlmModel) {
                                        try { textInference.call(InferenceProtocol.STOP) }
                    catch (e: Exception) { runOnUiThread { Toast.makeText(this@MainActivity, "Stop failed", Toast.LENGTH_SHORT).show() } }
                }
            }
        }
    }

    private fun startLoadModel(selectModelData: ModelData) {
        vTip.visibility = View.VISIBLE
        llLoading.visibility = View.VISIBLE

        val supportPluginIds = selectModelData.getSupportPluginIds()
        Log.d(TAG, "support plugin_id:$supportPluginIds")
        var modelDataPluginId = "llama_cpp"
        var nGpuLayers = 0
        if (supportPluginIds.size > 1) {
            val dialogBinding = DialogSelectPluginIdBinding.inflate(layoutInflater)
            val isGgufLlmModel =
                !selectModelData.isNpuModel() &&
                    (selectModelData.type == "chat" || selectModelData.type == "llm")
            val contextOptions = listOf(512, 1024, 2048)
            dialogBinding.llContext.visibility = if (isGgufLlmModel) View.VISIBLE else View.GONE
            dialogBinding.spContext.adapter = android.widget.ArrayAdapter(
                this, android.R.layout.simple_spinner_dropdown_item, contextOptions.map { it.toString() })
            dialogBinding.spContext.setSelection(1)
            supportPluginIds.forEach {
                when (it) {
                    "cpu" -> {
                        dialogBinding.rbCpu.visibility = View.VISIBLE
                        dialogBinding.rbCpu.isChecked = true
                    }

                    "gpu" -> {
                        dialogBinding.rbGpu.visibility = View.VISIBLE
                    }

                    "npu" -> {
                        dialogBinding.rbNpu.visibility = View.VISIBLE
                        dialogBinding.rbNpu.isChecked = true
                    }
                }
            }
            if (isGgufLlmModel) {
                dialogBinding.rbNpu.visibility = View.VISIBLE
            }
            dialogBinding.rgSelectPluginId.setOnCheckedChangeListener { _, checkedId ->
                dialogBinding.llGpuLayers.visibility =
                    if (checkedId == R.id.rb_gpu) View.VISIBLE else View.GONE
            }

            val dialogOnClickListener =
                object : CustomDialogInterface.OnClickListener() {
                    override fun onClick(
                        dialog: DialogInterface?,
                        which: Int,
                    ) {
                        nGpuLayers = 0
                        var ggufLlmDeviceId: String? = null
                        val checkedId = dialogBinding.rgSelectPluginId.checkedRadioButtonId
                        if (checkedId == R.id.rb_gpu) {
                            if (dialogBinding.llGpuLayers.visibility == View.VISIBLE) {
                                nGpuLayers =
                                    dialogBinding.etGpuLayers.text
                                        .toString()
                                        .toInt()
                                if (nGpuLayers == 0) {
                                    Toast
                                        .makeText(
                                            this@MainActivity,
                                            "nGpuLayers min value is 1",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    return
                                }
                            }
                            ggufLlmDeviceId = ComputeUnitValue.GPU.value
                        } else if (checkedId == R.id.rb_npu) {
                            nGpuLayers = 999
                            ggufLlmDeviceId = ComputeUnitValue.NPU.value
                        } else if (checkedId == R.id.rb_cpu) {
                            ggufLlmDeviceId = ComputeUnitValue.CPU.value
                        }
                        when (which) {
                            DialogInterface.BUTTON_POSITIVE -> {
                                dialog?.dismiss()
                                val context = if (isGgufLlmModel) contextOptions[dialogBinding.spContext.selectedItemPosition.coerceIn(0, 2)] else 1024
                                loadModel(selectModelData, modelDataPluginId, nGpuLayers, ggufLlmDeviceId, context)
                            }

                            DialogInterface.BUTTON_NEGATIVE -> {
                                llLoading.visibility = View.INVISIBLE
                                vTip.visibility = View.GONE
                            }
                        }
                    }
                }
            val alertDialog =
                AlertDialog
                    .Builder(this)
                    .setView(dialogBinding.root)
                    .setNegativeButton("Cancel", dialogOnClickListener)
                    .setPositiveButton("OK", dialogOnClickListener)
                    .setCancelable(false)
                    .create()
            alertDialog.show()
            dialogOnClickListener.resetPositiveButton(alertDialog)
        } else {
            if ("npu" == supportPluginIds[0]) {
                modelDataPluginId = "npu"
            }
            loadModel(selectModelData, modelDataPluginId, nGpuLayers)
        }
    }

    fun handleResult(
        sb: StringBuilder,
        streamResult: LlmStreamResult,
    ) {
        when (streamResult) {
            is LlmStreamResult.Token -> {
                removeLoadingIndicator()
                runOnUiThread {
                    sb.append(streamResult.text)
                    Message(sb.toString(), MessageType.ASSISTANT).let { lastMsg ->
                        val size = messages.size
                        messages[size - 1].let { msg ->
                            if (msg.type != MessageType.ASSISTANT) {
                                messages.add(lastMsg)
                            } else {
                                messages[size - 1] = lastMsg
                            }
                        }
                    }
                    adapter.notifyDataSetChanged()
                }
                Log.d(TAG, "Token: ${streamResult.text}")
            }

            is LlmStreamResult.Completed -> {
                removeLoadingIndicator()
                if (isLoadVlmModel) {
                    vlmChatList.add(
                        VlmChatMessage(
                            "assistant",
                            listOf(VlmContent("text", sb.toString())),
                        ),
                    )
                } else {
                    chatList.add(ChatMessage("assistant", sb.toString()))
                }

                runOnUiThread {
                    val content = sb.toString()
                    val size = messages.size
                    messages[size - 1] = Message(content, MessageType.ASSISTANT)

                    val ttft = String.format(Locale.US, "%.2f", streamResult.profile.ttftMs)
                    val promptTokens = streamResult.profile.promptTokens
                    val prefillSpeed =
                        String.format(Locale.US, "%.2f", streamResult.profile.prefillSpeed)

                    val generatedTokens = streamResult.profile.generatedTokens
                    val decodingSpeed =
                        String.format(Locale.US, "%.2f", streamResult.profile.decodingSpeed)

                    val profileData =
                        "TTFT: $ttft ms; Prompt Tokens: $promptTokens; \nPrefilling Speed: $prefillSpeed tok/s\nGenerated Tokens: $generatedTokens; Decoding Speed: $decodingSpeed tok/s"
                    messages.add(
                        Message(
                            profileData,
                            MessageType.PROFILE,
                        ),
                    )
                    reloadRecycleView()
                }
                Log.d(TAG, "Completed: ${streamResult.profile}")
            }

            is LlmStreamResult.Error -> {
                removeLoadingIndicator()
                runOnUiThread {
                    val reason = streamResult.throwable.message ?: streamResult.throwable.toString()
                    messages.add(Message("Error: $reason", MessageType.PROFILE))
                    reloadRecycleView()
                }
                Log.d(TAG, "Error: $streamResult")
            }
        }
    }

    private fun openGallery() {
        val intent = Intent(Intent.ACTION_PICK, null)
        intent.setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
        startActivityForResult(intent, 1)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == 0) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                openGallery()
            } else {
                Toast.makeText(this, "Not allow", Toast.LENGTH_SHORT).show()
            }
        } else if (requestCode == 2001) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                openCamera()
            } else {
                Toast.makeText(this, "Camera not allow", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        var bitmap: Bitmap? = null
        if (requestCode == 1) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                val inputStream = contentResolver.openInputStream(data.data!!)
                bitmap = BitmapFactory.decodeStream(inputStream)
            }
        } else if (requestCode == 1001 && resultCode == Activity.RESULT_OK) {
            photoFile?.let {
                bitmap = BitmapFactory.decodeFile(it.absolutePath)
            }
        }

        bitmap?.let {
            try {
                val file = File(filesDir, "chat_${System.currentTimeMillis()}.jpg")
                val success = saveBitmapToFile(it, file)
                if (success) {
                    Log.d(TAG, "Save success: ${file.absolutePath}")
                    savedImageFiles.add(file)
                    refreshTopScrollContainer()
                } else {
                    Toast.makeText(this, "Save Image failed", Toast.LENGTH_SHORT).show()
                }
            } catch (e: FileNotFoundException) {
                Log.e(TAG, "save image failed", e)
            }
        }
    }

    private fun saveBitmapToFile(
        bitmap: Bitmap,
        file: File,
    ): Boolean =
        try {
            val tempDir = File(this.filesDir, "tmp").apply { if (!exists()) mkdirs() }

            val tempFile =
                File(
                    tempDir,
                    "tmp_${System.currentTimeMillis()}.jpg",
                )
            FileOutputStream(tempFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 100, out)
            }

            // Crop straight from the full-size temp file. Pre-downscaling on the
            // *longest* edge first would leave the shorter edge under the target
            // (e.g. 448x355), forcing squareCrop to upscale it back — two lossy
            // resamples for a softer result. squareCrop samples down internally.
            ImgUtil.squareCrop(
                imageFile = tempFile,
                outFile = file,
                size = vlmVisionConfig?.imageSize ?: FALLBACK_VLM_IMAGE_SIZE,
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "saveBitmapToFile failed", e)
            false
        }

    private fun clearHistory() {
        if (benchmarkRunning) return
        if (isGenerating || llLoading.visibility == View.VISIBLE) return
        if (isLoadLlmModel) { isGenerating = true; refreshSendButtonState() }
        if (isLoadLlmModel) {
            chatList.clear()
            modelScope.launch {
                                try { textInference.call(InferenceProtocol.RESET) }
                catch (e: Exception) {
                    kotlinx.coroutines.withContext(Dispatchers.Main) { textInference.close() }
                    onLoadModelFailed("History reset failed; reload model")
                } finally {
                    isGenerating = false
                    refreshSendButtonState()
                }
            }
        }
        if (isLoadVlmModel) {
            vlmChatList.clear()
            modelScope.launch {
                vlmWrapper.reset()
            }
        }
        messages.clear()
        clearImages()
        reloadRecycleView()
    }

    private var popupWindow: PopupWindow? = null

    private fun showPopupMenu(anchorView: View) {
        if (popupWindow?.isShowing == true) {
            popupWindow?.dismiss()
            return
        }

        val popupView = LayoutInflater.from(this).inflate(R.layout.menu_layout, null)

        popupWindow =
            PopupWindow(
                popupView,
                anchorView.width * 2,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                true,
            )

        popupWindow?.isOutsideTouchable = true
        popupWindow?.elevation = 10f

        val btnCamera = popupView.findViewById<Button>(R.id.btn_camera)
        val btnPhoto = popupView.findViewById<Button>(R.id.btn_photo)

        btnCamera.setOnClickListener {
            popupWindow?.dismiss()
            checkAndOpenCamera()
        }
        btnPhoto.setOnClickListener {
            popupWindow?.dismiss()
            openGallery()
        }

        popupView.measure(
            View.MeasureSpec.UNSPECIFIED,
            View.MeasureSpec.UNSPECIFIED,
        )
        val popupHeight = popupView.measuredHeight
        popupWindow?.showAsDropDown(anchorView, 0, -anchorView.height - popupHeight)
    }

    private var photoUri: Uri? = null
    private var photoFile: File? = null

    private fun checkAndOpenCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                2001,
            )
        } else {
            openCamera()
        }
    }

    private fun openCamera() {
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        photoFile =
            File(
                getExternalFilesDir(Environment.DIRECTORY_PICTURES),
                "photo_${System.currentTimeMillis()}.jpg",
            )
        photoUri =
            FileProvider.getUriForFile(
                this,
                "${applicationContext.packageName}.fileprovider",
                photoFile!!,
            )

        intent.putExtra(MediaStore.EXTRA_OUTPUT, photoUri)
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        startActivityForResult(intent, 1001)
    }

    private fun clearImages() {
        savedImageFiles.clear()
        refreshTopScrollContainer()
    }

    private fun refreshTopScrollContainer() {
        refreshSendButtonState()
        runOnUiThread {
            topScrollContainer.removeAllViews()
            if (savedImageFiles.isEmpty()) {
                scrollImages.visibility = View.GONE
                return@runOnUiThread
            }

            scrollImages.visibility = View.VISIBLE

            for (file in savedImageFiles) {
                val itemView =
                    LayoutInflater
                        .from(this)
                        .inflate(R.layout.item_image_scroll, topScrollContainer, false)
                val ivImage = itemView.findViewById<ImageView>(R.id.iv_image)
                val btnRemove = itemView.findViewById<ImageButton>(R.id.btn_remove)

                ivImage.setImageURI(Uri.fromFile(file))

                btnRemove.setOnClickListener {
                    savedImageFiles.remove(file)
                    refreshTopScrollContainer()
                }
                topScrollContainer.addView(itemView)
            }
        }
    }

    private fun reloadRecycleView() {
        adapter.notifyDataSetChanged()
        binding.rvChat.scrollToPosition(messages.size - 1)
    }

    private fun showLoadingIndicator() {
        runOnUiThread {
            if (loadingMessageIndex >= 0) return@runOnUiThread
            messages.add(Message("", MessageType.LOADING))
            loadingMessageIndex = messages.size - 1
            reloadRecycleView()
        }
    }

    private fun removeLoadingIndicator() {
        runOnUiThread {
            val idx = loadingMessageIndex
            if (idx < 0 || idx >= messages.size) {
                loadingMessageIndex = -1
                return@runOnUiThread
            }
            if (messages[idx].type == MessageType.LOADING) {
                messages.removeAt(idx)
                adapter.notifyItemRemoved(idx)
            }
            loadingMessageIndex = -1
        }
    }

    companion object {
        private const val TAG = "GenieXDemo"

        /**
         * Square edge length used for image preprocessing when the mmproj GGUF
         * does not declare one. Only a fallback — the real value is read per
         * model by [GgufVisionReader], since feeding a tower a smaller square
         * than it was trained on silently discards detail.
         */
        private const val FALLBACK_VLM_IMAGE_SIZE = 448

        /** Room for an image, its answer, and a follow-up turn, over the image cost. */
        private const val VLM_CTX_HEADROOM = 2048

        /** nCtx must be at least this regardless of image cost. */
        private const val VLM_MIN_CTX = 4096

        /**
         * Context size that fits one image of [vision]'s token cost plus room to
         * answer and ask again. Rounded up to a power of two, which is what
         * llama.cpp KV-cache allocation prefers.
         */
        private fun vlmContextSize(vision: GgufVisionConfig?): Int {
            val needed = (vision?.tokenCount ?: 0) + VLM_CTX_HEADROOM
            var ctx = VLM_MIN_CTX
            while (ctx < needed) ctx *= 2
            return ctx
        }
    }
}
